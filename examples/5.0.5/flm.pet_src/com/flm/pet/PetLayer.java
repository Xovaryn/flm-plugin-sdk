package com.flm.pet;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.imageline.FLM.FlmPanel;

import java.io.File;
import java.util.ArrayList;

/**
 * 桌宠的浮层本体：挂载、拖动、按拍取帧、挣脱动画、淡入淡出。
 *
 * <h3>层级</h3>
 * 挂在 {@link FlmPanel#addTopLayer} 上（面板根浮层里 Z=1000 的那一层），所以：
 * <ul>
 *   <li>**在面板之上**，可以在整个屏幕上被拖来拖去，包括拖到展开的面板上面；</li>
 *   <li>**不需要悬浮窗权限**：它就是本应用窗口里的一个子 View，不是系统悬浮窗
 *       （旧实现挂在 Activity 的 contentView 上，所以一直被面板压住、也被内容区裁掉）；</li>
 *   <li>全屏容器自己**不点不聚焦**，只有桌宠那一小块吃触摸 —— 于是键盘焦点、鼠标焦点都还在 FLM 那边。</li>
 * </ul>
 *
 * <h3>为什么不用 ValueAnimator / AnimationDrawable / ViewPropertyAnimator</h3>
 * 旧实现三个都踩过：<br>
 * ① `AnimationDrawable` 只能"整段循环播放"，没法指定"现在该第几帧"，所以永远对不上拍；<br>
 * ② `ValueAnimator` 在 FLM 这种重 GL 负载下 **Choreographer 回调被饿死**（开发日志 · 坑66），
 *    动画完全不跑 —— 而且不报错，看起来就是"我写了动画但没动"；<br>
 * ③ `ViewPropertyAnimator` 走的是同一条 Choreographer 回调，一样死。<br>
 * 现在**所有时间相关的效果（帧、呼吸、弹跳、淡入淡出）都在这一个 Handler 循环里按时间算**：
 * 没有第二条"动画时钟"，也就没有第二个会被饿死的回调。
 *
 * <h3>一帧是怎么算出来的（Q1 之后）</h3>
 * <pre>
 *   tickMs   = clamp(当前帧间隔ms, 8, 33)      // 不是固定 16：8 帧的包没必要 60fps 空转
 *   播放位   = floor(phase * N)                 // phase 由拍位现算，**不累积误差**
 *   实际帧号 = pack.seq[播放位]                 // 映射表在 load() 里一次算好（forward/reverse/pingpong/random）
 * </pre>
 * 丢帧不会累积误差，主线程忙一下也只是晚几毫秒，下一拍自己就追回来。
 *
 * <h3>Q1：为什么以前"丢帧、插帧"</h3>
 * 缓存上限只有 14 帧、解码在后台慢慢来，没解出来的帧 `applyFrame` 只能继续显示上一张 →
 * 看起来就是丢帧。现在：① 映射表预计算；② 换包 / 落定大小 / 开始播放时**整批预解码**；
 * ③ 缓存预算 min(帧数+4, 96)；④ 解码档位跟着 size 走（下一档 2 的幂，夹 256..1024）。
 */
public final class PetLayer {

    private static final String TAG = Store.TAG;

    /* ============================================================ 时间常数 */
    /** 切桌宠 / 显隐的 alpha 过渡时长（Q7）。 */
    private static final int FADE_MS = 150;
    /**
     * playing 去抖窗口（Q2）：翻转后**稳定这么久**才认。
     * 为什么要去抖：引擎在 Play/Stop 的一瞬间会连着抖几次（走带那边的延迟 Lead 在修），
     * 以前宠物会"抽一下"再开始动。80ms 是"人看不出来"和"反应够快"之间的折中。
     */
    private static final int PLAYING_DEBOUNCE_MS = 80;
    /** 定位之后强制回 idle 的时间（Q2）。 */
    private static final int SEEK_HOLD_MS = 320;
    /** 单次拍位跳变超过这么多拍 = 定位 / 换工程 / 循环跳回开头（Q2）。 */
    private static final double SEEK_BEATS = 8;
    /** tick 间隔的上下夹取（契约 §2.3）。 */
    private static final int TICK_MIN = 8, TICK_MAX = 33;
    /** 静止 / 不可见时的 tick 间隔（省电，画面本来就不变）。 */
    private static final int TICK_IDLE = 100, TICK_HIDDEN = 200;
    /** 待机但包带了动画表达式时的一拍：让它的小动作跑得顺（30fps），又不至于像跟拍那样满载。 */
    private static final int TICK_EXPR_IDLE = 33;
    /** 缓存预算上限（张）。≈ 96 × 512² × 4B ≈ 100MB 上限的天花板，实际按帧数走。 */
    private static final int CACHE_CAP = 96;
    /** 双击判定窗口（Q6：手动模式下双击播一轮）。 */
    private static final int DOUBLE_TAP_MS = 320;

    private final Store store;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private ViewGroup host;            /* FlmPanel 的根浮层 */
    private FrameLayout root;          /* 我们的全屏容器（不点不聚焦） */
    private PetView view;              /* 真正画桌宠的 View */
    private FrameCache cache;

    private PetPack pack;
    private Expr.Stmt expr;
    private boolean visible;

    /* 大小（所有只共用同一个大小 —— 用户要的"大小同步"） */
    private int size = 300;            /* 有效尺寸（px）：已经按可用区夹过，画图/命中都用它 */
    private int screenW, screenH;      /* 当前生效的根层尺寸（px），等价于"新屏幕" */

    /* ============================================================
     * 横竖屏热重载（2026-11-03）
     * ------------------------------------------------------------
     * 5.0.3 的横/竖屏不是"同一个窗口换方向"那么简单：面板的轴向变了
     * （横屏占左边一条、竖屏占上/下一条），FLM 的可用区也跟着变。
     * 桌宠挂在 rootLayer 上（全屏），所以**必须自己**跟着重排：
     *   ① 根层尺寸变了（layout 回调 / tick 兜底）→ 重算屏幕与可用区；
     *   ② 尺寸按 dp 口径重新换算（密度不变时 px 不变，但换设备/改显示大小要跟手）；
     *   ③ 位置从**归一化比例**迁到新屏幕，再夹进可用区；
     *   ④ 解码档位变了才重建帧缓存（软重建：旧图继续顶着，不闪）；
     *   ⑤ 只 invalidate 新旧包围盒，不整屏刷。
     *
     * 下面这一组字段就是这套流程的全部状态。全部只在主线程读写。
     * ============================================================ */
    /** 上一次真正应用过的根层尺寸；和真实尺寸不同 = 需要重排。 */
    private int layoutW, layoutH;
    /** 当前轴向：按根层宽高判断（不直接信 Configuration —— 分屏/折叠屏下它未必变）。 */
    private boolean portrait;
    /** 屏幕密度：dp↔px 的唯一换算依据（面板/系统改显示大小时会变）。 */
    private float density = 3.5f;
    /** density 是否已经从真实 Context 拿到过。没拿到之前不许把"猜的 3.5"写进 dp 口径。 */
    private boolean densityReady;
    /** 用户要的**物理**大小（dp）。size 是它的 px 投影；换密度/换屏都从这里重算。 */
    private float sizeDp = 300f / 3.5f;
    /** 当前密度下"用户要的 px"（面板滑块显示的就是它；不等于有效尺寸）。 */
    private int requestedSize = 300;
    /** 可用区（px）：竖屏时已经扣掉面板占的那一条边 + 安全边距。 */
    private int safeL, safeT, safeR, safeB;
    /** 有一次重排排队中（还没应用）。这期间 onDraw 不画，避免拿旧 px 闪一帧。 */
    private boolean pendingRelayout;
    private long pendingSince;
    /** 等宿主轴向跟上来的重试次数（见 relayoutRunnable：宿主 syncAxis 比我们晚一拍）。 */
    private int relayoutRetry;
    private long lastRelayoutAt;
    private int relayoutCount;
    private String lastRelayoutReason = "none";
    private String lastPendingReason = "";
    /** 延迟落盘（重排发生在 layout 回调里，别在布局阶段做文件 IO）。 */
    private boolean saveQueued;
    /** tick 兜底检查配置/密度的节流。 */
    private long lastLayoutCheck;
    private int lastCfgOrient = -1;
    private int lastDensityDpi = -1;
    /** 宿主轴向落后于我们的次数（最多补 3 次，防止 500ms 一次的死循环）。 */
    private int hostMismatchStreak;

    /** 重排的合并执行体：多次 size 回调 / tick 兜底只在下一帧跑一次。 */
    private final Runnable relayoutRunnable = new Runnable() {
        public void run() { runRelayout(); }
    };
    /** 延迟落盘（只写最后一份，重排期间不反复写盘）。 */
    private final Runnable saveRunnable = new Runnable() {
        public void run() {
            saveQueued = false;
            try { store.saveSettings(); } catch (Throwable t) { }
        }
    };

    /* ---- ★ 2026-11-02：屏幕上有几只（1..8），以及"当前正在处理的那一只" ---- */
    /** 每一只自己的状态；[0, unitCount) 有效。 */
    private Unit[] units = new Unit[Store.COUNT_MAX];
    private int unitCount = 1;
    /**
     * 指向**正在处理的那一只**。
     *
     * <p>为什么用这种"当前指针"的写法，而不是把每个方法都加一个 Unit 参数：
     * 这套逻辑（tick / 触摸 / 呼吸 / 挣脱 / 拖动替换）在单只时代已经调好了，
     * 加参数要动几百处调用；用一个字段指过去，方法体里只多一个 `u.` 前缀，
     * 逻辑一行没变，多只的时候把它指向另一只就行。只在主线程用，不存在竞态。
     */
    private Unit u;
    /** 当前正被拖/被点的那一只（tick 会改 {@link #u}，所以触摸要自己记住目标）。 */
    private Unit touchUnit;
    /**
     * 转屏时我们把正在进行的拖动取消了（原因见 applyPositions）。取消之后手指还按在屏幕上，
     * 接下来的 UP/CANCEL 必须由我们**吃掉**，否则会漏给下面的面板 —— 手指抬起的位置
     * 恰好压着面板按钮时，用户会看到"转了个屏，面板按钮自己被点了"。
     */
    private boolean swallowNextUp;

    /**
     * 屏幕上的一只桌宠。
     *
     * <p>★ 为什么把"每只自己的状态"抽成一个类：用户要屏幕同时有 1~8 只（滑块调）。
     * 8 只共享的东西很多（帧图、BPM、拍位、大小、缓存、淡入淡出、一条 tick 循环），
     * 但"我在哪、我第几帧、我有没有被拖、我刚刚弹了一下没有"必须各管各的。
     * 抽出来之后原来那套逻辑一行没改，只是字段前面多了个 {@code u.}。
     */
    private static final class Unit {
        /* 位置（左上角）。-1 = 还没摆过，交给 autoPlace() 错开 */
        int px = -1, py = -1;
        int curFrame = -1;         /* 当前**实际帧下标**（-1 = 待机图） */
        String curKey = "";        /* 当前上屏那张图的绝对路径（判重用） */
        Bitmap bmp;                /* 当前上屏的位图（所有只指向缓存里的同一张，不额外占内存） */

        /* 变换（表达式 / 呼吸 / 浮动 / 摇摆的输出） */
        float outDx, outDy, outRot = 0, outScale = 1, outAlpha = 1;
        float bounceScale = 1f;    /* 点一下的弹跳，单独一个系数 */

        /**
         * 手动模式下的**拍位偏移**（拍）。自动模式恒为 0 —— 所有只锁同一个引擎拍位，
         * 于是 8 只的动作完全同步（用户原话："自动模式 大小，动画播放，bpm，都是同步的"）。
         * 手动模式没有引擎时间原点，就按序号错开一点，看起来像一群而不是一个重影。
         */
        double beatBias;

        /* 拖拽 */
        boolean dragging;
        float downRawX, downRawY;
        int dragBaseX, dragBaseY;
        boolean moved;
        long dragT0;

        /* 点按 */
        long lastTapAt;
        long bounceT0;

        /**
         * 手动模式下**这一只**在不在播（双击自己切换）。
         *
         * <p>为什么要 per-unit：用户原话「桌面上四只，我双击其中一只，只有我双击的那只播动画，
         * 其他三只是默认状态」。以前这是一个全局开关（`Store.manualPlaying`），双击任何一只
         * 四只一起动。
         *
         * <p>自动模式下这个字段不用（播放由工程状态统一决定，8 只必须同步）。
         */
        boolean manualPlay;

        /* 挣脱（拖久了会挣扎） */
        boolean escaping;
        long escapeT0;
        int escapeIdx = -1;
    }


    /* 帧（u.curFrame / u.curKey 是"每只自己的"，见 Unit） */
    private long bornAt = SystemClock.uptimeMillis();   /* t 的原点（呼吸/浮动用） */
    private long freeStart = 0;        /* 自由钟原点（frameMs 模式 / 手动模式一轮） */
    /** 当前这拍的间隔（ms）。动起来按帧率走，静止 100ms，不可见 200ms。 */
    private int tickMs = 33;
    /** 上一帧的"需要重绘的矩形"，用来只失效桌宠那一小块（别整屏重绘）。 */
    private int dirtyL, dirtyT, dirtyR, dirtyB;

    /* 变换（u.outDx/u.outDy/u.outRot/u.outScale/u.outAlpha）与点一下的弹跳（u.bounceScale）
       都是"每只自己的"，见 Unit —— 这样 8 只可以各自呼吸、各自被弹一下。 */

    /* ---- ★ 淡入淡出（Q7）：自己在 tick 里按时间算，不用 ValueAnimator（坑66） ---- */
    private boolean fadeOn;
    private long fadeT0;
    private float fadeFrom = 1f, fadeTo = 1f;
    /** 当前 alpha 系数（0..1），最后乘到画笔上。 */
    private float fadeA = 1f;
    private Runnable fadeDone;
    /** 换包后"等第一张图解出来再淡入"，否则会先空白再突然蹦出来。 */
    private boolean fadeInWhenReady;
    /** 从什么时候开始等的（超时就别等了，见 tick ④）。 */
    private long fadeWaitAt;

    /* ---- ★ 走带（Q2） ---- */
    private int rawPlaying;            /* 最近一次读到的原始 playing（未去抖） */
    private long rawPlayingAt;         /* 它是什么时候变的 */
    private boolean playing;           /* 去抖之后的 playing */
    private double lastBeat = -1;      /* 上一次的拍位（判跳变用） */
    private long seekAt;               /* 最近一次"定位"的时刻 */
    private double bpmNow = 120;       /* 这一轮用的 BPM（已乘 bpmMul） */

    /* ---- 平滑相位（2026-11-03）----------------------------------------------------
       跟拍模式下帧号不再直接由引擎拍位算，而是由一个本地相位自己积分，
       每帧和"拍位目标相位"比差、用 ±16% 的速度偏置慢慢追（见 updateSmoothPhase）。
       -1 = 还没锁定（换包/定位/开播时要重新对齐）。 */
    private double localPhase = -1;
    private long phaseAtMs = 0;
    private double phaseBias = 0;      /* 当前速度偏置（-1..1，诊断用） */
    private Object phasePack = null;
    /* ★ 2026-11-03 第二轮返工（用户报「前两秒来回跳、两秒后直接卡住」）：
       上一版是"2 秒内用 ±16% 速度偏置去追拍位"的锁相环 —— 两个致命后果：
         ① 拍位目标每帧都在跳（引擎离散更新），err 一超阈值就硬对齐 → 视觉上"来回跳"；
         ② 窗口外那段自由跑用 while 归一化相位，bpm 一旦读到垃圾值（Infinity）就是死循环，
            tick 线程被卡死 → 动画彻底不动。
       现在：**开播/定位时 snap 一次**，之后完全靠"实测拍速"自由跑 —— 不做任何速率修正，
       所以没有跳的来源；归一化改成 O(1) 的 floor 减法，NaN/Inf 都不会卡。 */
    private boolean snapPending = true;
    /* 实测拍速（拍/秒）：用 200ms 窗口的拍位差分 + EMA。比直接信 Transport.bpm 稳得多 ——
       bpm 读不到/读错时，上一版会"速度不对 → 反复对齐 → 来回跳"。 */
    private double beatRate = 0;
    private double rateBeat = Double.NaN;
    private long rateAt = 0;
    private double beatNow;            /* 引擎真实拍位（已加对齐微调） */
    /**
     * **动画拍位** = beatNow × bpmMul。跟拍取帧只认它，不认 beatNow。
     *
     * <p>★ 这是「BPM ×2 点了没反应」的根因修复（2026-11-01 用户报）：
     * 以前 bpmMul 只乘进 `bpmNow`，而 `bpmNow` 只用来算时长/自由钟/表达式里的 bpm 变量 ——
     * **跟拍模式的帧号是直接由引擎拍位 beat 算的，乘倍数对它没有任何影响**，
     * 所以按钮点了有 toast、数字也变了，桌宠却纹丝不动。
     * 现在把倍数乘到"用来取帧的那个拍位"上：×2 → 同一拍里跑两轮动画 → 动画快一倍。
     * 引擎原始拍位 `beatNow` 保持不动（跳变检测、对齐微调、调试输出都还要用它）。 */
    private double animBeat;

    /* ---- 2026-11-01 重构：速度来源 / 播放来源拆成两个正交开关 ----
       `engineBpm` / `enginePlaying` 是**引擎那边的事实**（不管用户怎么设置都如实读进来）；
       `bpmNow` / `playing` 才是"这一拍实际用什么"（由 autoBpm / autoPlay 决定）。
       以前只有一个 playing，被两路互相覆盖 —— "手动播放中"和"引擎在播"根本分不开。 */
    private double engineBpm = 120;
    private boolean enginePlaying = false;
    /**
     * 手动播放用的**累积拍位**（autoPlay 关着时）。
     *
     * <p>为什么要有它：关掉"自动检测播放"后，桌宠的播放跟工程没关系了，工程可能是停的、
     * 也就没有引擎拍位可用。这时只能自己按 BPM 积分出一个拍位 —— 帧号依然是"按拍算"的
     * （跟 beatsPerLoop 对齐），而不是自由钟那种纯毫秒。
     */
    private double freeBeat;
    private long freeBeatAt;

    /* ---- ★ 手动模式（Q6）：双击播一轮 ---- */
    private boolean oneShot;
    private long oneShotT0;

    /* ---- ★ 拖动替换图（Q5）：u.dragT0 是每只自己的，见 Unit ---- */

    /* ---- ★ 预解码（Q1） ---- */
    /** 解码档位（最长边）。拖动中**不换档**，只有 setSize 落定才换。 */
    private int decodeDim = 512;
    /** 批次代号：换了包/档位就 ++，旧批次的排队解码立刻作废。 */
    private volatile int decodeGen;
    /** 上一次预解码是什么时候 —— 防止"播放/暂停抖几下"就重排一整批解码。 */
    private long lastPredecodeAt;

    /* 挣脱（u.escaping / u.escapeT0 / u.escapeIdx 是每只自己的，见 Unit；
       音效是全宠物共用的一个播放器） */
    private MediaPlayer escapePlayer;
    private final Runnable holdEscape = new Runnable() {
        public void run() { startEscape(); }
    };

    /* 拖拽状态（u.dragging / downRaw* / dragBase* / u.moved）是每只自己的，见 Unit */

    private boolean loopRunning;
    private long lastWarn;


    public PetLayer(Store store) {
        this.store = store;
        this.size = store.size;
        /* 密度要等 attach 才拿得到（构造时没有 Context）；这里先按默认密度记一个 dp 镜像，
           attach 里会立刻用真实 density 覆盖。之所以不在这里存盘，是为了不把"猜的密度"写进去。 */
        this.requestedSize = store.size;
        this.sizeDp = store.sizeDp > 0 ? (float) store.sizeDp : (store.size / 3.5f);
        for (int i = 0; i < units.length; i++) units[i] = new Unit();
        u = units[0];
        /* 第 1 只的位置用老的 posX/posY（老设置直接继承，升级不会"跑位"）；
           第 2..8 只用各自存的位置，没存过就是 -1（等着 autoPlace 错开摆位）。 */
        units[0].px = store.posX;
        units[0].py = store.posY;
        for (int i = 1; i < units.length; i++) {
            units[i].px = store.petX[i];
            units[i].py = store.petY[i];
        }
        unitCount = Store.clampCount(store.petCount);
        applyBeatBias();
    }

    /* ============================================================ 数量（1..8） */

    /** 现在屏幕上有几只。 */
    public int count() { return unitCount; }

    /**
     * 改数量。**拖动中**（live=true）只增删视图 + 重画，不落盘；
     * 松手落定才存盘并重新摆位。
     *
     * <p>为什么加只也要错开摆位：新加的那只如果沿用它上次的位置（-1）会跟第 1 只
     * 完全重叠，用户看到的是"数量加了但画面没变"，会以为功能坏了。
     */
    public void setCount(int n, boolean live) {
        int v = Store.clampCount(n);
        int oldCount = unitCount;
        boolean grew = v > unitCount;
        unitCount = v;
        store.petCount = v;
        applyBeatBias();
        if (grew) {
            /* 新加的那几只有归一化位置就按比例摆（换个朝向也还在原来的相对位置）；
               没有就清成 -1 交给 autoPlace —— 否则会沿用老版本存下的、另一个朝向的 px。 */
            for (int i = oldCount; i < unitCount && i < Store.COUNT_MAX; i++) {
                if (!(store.normX[i] >= 0f && store.normY[i] >= 0f)) {
                    units[i].px = -1;
                    units[i].py = -1;
                }
            }
            autoPlace();
        }
        for (int i = 0; i < unitCount; i++) {
            Unit un = units[i];
            clampPos(un);
        }
        if (!live) {
            savePos();
            store.saveSettings();
        }
        invalidateAll();
        startLoop();                    /* 从 1 只加到 8 只时循环可能根本没在跑 */
    }

    /**
     * 给"还没位置"的几只摆位 —— **随机散布**。
     *
     * <p>★ 2026-11-03 用户口径：「调数量的时候，画面上增加的宠物都会在同一个位置。
     * 用随机位置，这样才能让用户直观感受到宠物数量变动」。
     * 以前是贴左边缘竖排（当初为了避免压住 FLM 底部走带栏），但连着加几只时新的一只只
     * 沿着一条线往上长，看起来就像"数量没变"。现在：
     * <ol>
     *   <li>在可用区里**随机取点**，与其他宠物保持最小中心距（不会叠成一坨）；</li>
     *   <li>**尽量避开底部中间那条走带栏**（播放/停止/录音就在那儿；桌宠是顶层浮层，
     *       压上去会吃掉点击，用户会觉得"播放点不动"）；</li>
     *   <li>抽 32 次都不满意就退回"右边缘竖排"兜底 —— 宁可整齐，也不允许原地重叠。</li>
     * </ol>
     *
     * <p>另外：**已经叠在一起的**（老版本遗留，两只 px/py 完全相同）也当"没位置"重排，
     * 否则随机只对新加的那只生效，旧的仍叠着看不到变化。
     */
    private void autoPlace() {
        /* ★ 可用区还没算出来（切包发生在 ui.post 里，可能早于第一次 onSizeChanged）：
           拿**整屏**兜底，绝不能直接 return。以前这里 `if (R-L<8) return;` ——
           于是 units 的 px 一直是 -1，屏幕上什么都没有，要等播放工程触发一次重排才算出来
           （用户 2026-11-03 报的「切桌宠后圆桌宠消失、新桌宠不出现」就是这个）。 */
        int L = safeL, T = safeT, R = safeR, B = safeB;
        if (R - L < 8 || B - T < 8) {
            L = 0; T = 0;
            R = screenW > 0 ? screenW : 1080;
            B = screenH > 0 ? screenH : 1920;
        }
        int maxX = Math.max(L, R - size);
        int maxY = Math.max(T, B - size);
        int half = size / 2;
        int minGap = Math.max(10, size / 2);            /* 两只中心的最小距离 */
        long minGap2 = (long) minGap * (long) minGap;

        /* 走带栏危险带：可用区底部中间（宽取中间一半，高不超过半个宠物） */
        int bandH = Math.min(size / 2, Math.max(28, (B - T) / 6));
        int bandT = B - bandH;
        int bandL = L + (R - L) / 4;
        int bandR = L + (R - L) * 3 / 4;

        /* ① 先挑出"位置是好的、不用动"的（用户拖过的、以及彼此不重叠的） */
        boolean[] keep = new boolean[unitCount];
        for (int i = 0; i < unitCount; i++) {
            Unit un = units[i];
            if (un.px < 0 || un.py < 0) continue;
            boolean overlap = false;
            for (int j = 0; j < i; j++) {
                Unit o = units[j];
                if (o.px < 0 || o.py < 0) continue;
                if (Math.abs(o.px - un.px) < size / 3 && Math.abs(o.py - un.py) < size / 3) {
                    overlap = true;
                    break;
                }
            }
            keep[i] = !overlap;
        }
        /* 要重排的先清成"无位置"，这样下面的障碍判断只看真占用的 */
        for (int i = 0; i < unitCount; i++) {
            if (!keep[i]) { units[i].px = -1; units[i].py = -1; }
        }

        java.util.Random rnd = new java.util.Random(System.nanoTime());
        int gap = Math.max(12, size / 8);
        int step = size + gap;
        int perCol = Math.max(1, (Math.max(1, B - T) - gap) / Math.max(1, step));
        int spill = 0;

        /* ② 逐只随机撒点 */
        for (int i = 0; i < unitCount; i++) {
            Unit un = units[i];
            if (un.px >= 0 && un.py >= 0) continue;      /* 已经摆好（或保留的） */
            int bx = -1, by = -1;
            for (int tryN = 0; tryN < 32; tryN++) {
                int x = (maxX > L) ? L + rnd.nextInt(maxX - L + 1) : L;
                int y = (maxY > T) ? T + rnd.nextInt(maxY - T + 1) : T;
                if (y + size > bandT && x + size > bandL && x < bandR) continue;   /* 压着走带栏 */
                boolean bad = false;
                for (int j = 0; j < unitCount && !bad; j++) {
                    if (j == i) continue;
                    Unit o = units[j];
                    if (o.px < 0 || o.py < 0) continue;
                    long dx = (x + half) - (o.px + half);
                    long dy = (y + half) - (o.py + half);
                    if (dx * dx + dy * dy < minGap2) bad = true;
                }
                if (!bad) { bx = x; by = y; break; }
            }
            if (bx < 0) {
                /* ③ 兜底：右边缘竖排（从下往上），绝不与原位重叠 */
                by = B - size - gap - (spill % perCol) * step;
                bx = Math.max(L, R - size - gap);
                spill++;
            }
            un.px = bx;
            un.py = by;
        }
        for (int i = 0; i < unitCount; i++) { clampPos(units[i]); }
    }

    /** 手动模式下按序号错开相位；自动模式全部归零（= 完全同步）。 */
    private void applyBeatBias() {
        boolean manual = !(store.autoBpm && store.autoPlay);
        double bpl = pack != null && pack.beatsPerLoop > 0 ? pack.beatsPerLoop : 2;
        for (int i = 0; i < units.length; i++) {
            units[i].beatBias = (manual && i > 0) ? (bpl * i / Math.max(1.0, unitCount)) : 0;
        }
    }

    /** 把一只的"当前图"清掉，让它下一拍重新从缓存取（换包 / 重新解码之后）。 */
    private static void clearUnit(Unit un) {
        un.curFrame = -1;
        un.curKey = "";
        un.bmp = null;
    }

    /**
     * 把**当前显示着的那几只**的位置写回设置。
     *
     * <p>★ 只写 {@code [1, unitCount)}，别写满 8 个槽位：那几个槽位里可能是"上次放到 8 只时"
     * 的位置，也可能是 `Unit` 初始的 -1。无条件全写会把 -1 变成 0（左上角），
     * 下次加到那个数量时桌宠会莫名其妙贴在屏幕角上（真机上踩到过）。
     *
     * <p>反过来也**不清空**多出来的槽位：从 5 只减到 2 只再调回 5 只时，
     * 后三只应该回到原来待的地方，而不是重新排队。
     */
    private void savePos() {
        if (units[0] != null) { store.posX = units[0].px; store.posY = units[0].py; }
        for (int i = 1; i < unitCount && i < Store.COUNT_MAX; i++) {
            store.petX[i] = units[i].px;
            store.petY[i] = units[i].py;
        }
        /* ★ 同时记下"中心点比例"：这是横竖屏迁移与重启恢复的唯一依据。
           px 仍然写（老版本/排查要读），但新逻辑不再从 px 反推位置。 */
        syncNormFromUnits();
    }

    /**
     * 把当前各只的中心点换算成 0..1 的比例写进 store。
     *
     * <p>为什么用**中心点**而不是左上角：桌宠大小会变（面板滑块 / 密度换算），
     * 左上角比例在"变大"之后会往右下溢出；中心点比例才是视觉上的"它还在这儿"。
     */
    private void syncNormFromUnits() {
        if (screenW < 8 || screenH < 8) return;
        float half = size / 2f;
        for (int i = 0; i < unitCount && i < Store.COUNT_MAX; i++) {
            Unit un = units[i];
            if (un.px < 0 || un.py < 0) continue;       /* 还没摆过的别写比例（否则会被算成贴左边缘） */
            store.normX[i] = clamp01((un.px + half) / screenW);
            store.normY[i] = clamp01((un.py + half) / screenH);
        }
        /* 屏幕外那几只不动：它们的 norm 是上次的用户摆放，等数量调回来时还要用。
           只有从没摆过的才是 -1（autoPlace 负责）。 */
        store.posNorm = true;
    }

    /* ============================================================ 挂载 */

    /**
     * 挂上去。面板还没建好（rootLayer 为 null）就等 —— 插件可能在面板建壳之前被 boot。
     * 最多等 20 秒，之后放弃并记日志（不弹 toast，开机时弹 toast 很讨厌）。
     */
    public boolean attach() {
        /* ★ 守卫不能只看 root != null：面板重建浮层之后，旧 root 还指着它的旧父容器，
           但在窗口上已经不存在了。这时候直接 return true 会让桌宠**永远消失**
           （看门狗也救不了，因为它调进来的就是这里）。所以必须先验"真的在窗口上"。 */
        if (root != null && attachedDeep()) return true;
        if (root != null) {
            try { detach(); } catch (Throwable t) { }
        }
        ViewGroup rl = null;
        try { rl = FlmPanel.rootLayer(); } catch (Throwable t) { }
        if (rl == null) { android.util.Log.w(Store.TAG, "attach 失败：rootLayer 是 null（面板壳还没建）"); return false; }
        Activity act = null;
        try { act = FlmPanel.act(); } catch (Throwable t) { }
        if (act == null) { android.util.Log.w(Store.TAG, "attach 失败：act 是 null"); return false; }
        host = rl;
        Context ctx = act;

        root = new FrameLayout(ctx);
        root.setLayoutParams(new FrameLayout.LayoutParams(-1, -1));
        /* ★ 不抢焦点：容器本身不可点、不可聚焦，子视图也不许抢 */
        root.setClickable(false);
        root.setFocusable(false);
        root.setFocusableInTouchMode(false);
        root.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        root.setClipChildren(false);
        root.setBackgroundColor(Color.TRANSPARENT);

        view = new PetView(ctx);
        root.addView(view, new FrameLayout.LayoutParams(-1, -1));

        try {
            FlmPanel.addTopLayer(root);
        } catch (Throwable t) {
            android.util.Log.w(Store.TAG, "attach 失败：addTopLayer 抛异常", t);
            root = null; view = null;
            return false;
        }
        android.util.Log.i(Store.TAG, "attach 成功（层已加到 rootLayer 上）");

        /* ---- 密度 / dp 口径：旧设置只存 px，这里按当前 density 迁移一次 ---- */
        try {
            DisplayMetrics dm0 = ctx.getResources().getDisplayMetrics();
            density = dm0.density;
            lastDensityDpi = dm0.densityDpi;
            /* 记下"当前配置"：不初始化的话，tick 第一次比对会以为配置刚变过，
               多排一次重排（启动时桌宠会白闪一帧）。 */
            lastCfgOrient = ctx.getResources().getConfiguration().orientation;
        } catch (Throwable t) { }
        if (!(density > 0.1f)) density = 3.5f;
        densityReady = true;
        if (store.sizeDp > 0) {
            sizeDp = (float) store.sizeDp;
        } else {
            /* 老设置：px → dp。只迁移一次（写完 settings 之后就有 sizeDp 了），
               之后横竖屏切换都用同一个 dp，不会因为反复换算越变越大/越小。 */
            sizeDp = store.size / density;
            store.sizeDp = sizeDp;
        }
        requestedSize = Store.clampSize(Math.round(sizeDp * density));
        size = requestedSize;

        /* ---- 先按显示尺寸摆一个"临时位置"，真实尺寸等第一次 layout 回调再校准 ---- */
        screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        screenH = ctx.getResources().getDisplayMetrics().heightPixels;
        portrait = screenH > screenW;
        layoutW = screenW;
        layoutH = screenH;
        computeSafeRect(screenW, screenH, portrait);
        size = fitSize(requestedSize);
        if (units[0].px < 0) units[0].px = (safeL + safeR - size) / 2;
        if (units[0].py < 0) units[0].py = (safeT + safeB - size) / 2;
        applyBeatBias();
        autoPlace();
        clampPosAll();

        /* 真正的重排：等 layout 给出真实宽高（自由窗口/分屏/转屏时 displayMetrics 会慢一拍）。
           用 post 而不是直接调：attach 发生在 boot 线程转到 UI 线程的瞬间，View 还没测量。 */
        pendingRelayout = true;
        pendingSince = SystemClock.uptimeMillis();
        lastPendingReason = "attach";
        ui.post(relayoutRunnable);

        visible = true;
        reload();
        startLoop();
        return true;
    }

    /** 摘掉（插件卸载/停用）。 */
    public void detach() {
        stopLoop();
        stopEscapeSound();
        /* 重排/落盘的挂起任务一起撤掉：不撤的话，下一次 attach 之前它们会对着 null 的 view 跑；
           而且旧 root 的尺寸回调会把"上一块屏"的尺寸带进新会话（真机上表现为"一装就偏"）。 */
        ui.removeCallbacks(relayoutRunnable);
        ui.removeCallbacks(saveRunnable);
        ui.removeCallbacks(holdEscape);
        pendingRelayout = false;
        saveQueued = false;
        relayoutRetry = 0;
        touchUnit = null;
        swallowNextUp = false;
        for (int i = 0; i < units.length; i++) units[i].dragging = false;
        try { if (root != null) FlmPanel.removeTopLayer(root); } catch (Throwable t) { }
        root = null;
        view = null;
        host = null;
        visible = false;
        layoutW = layoutH = 0;
        for (int i = 0; i < units.length; i++) clearUnit(units[i]);
        if (cache != null) { try { cache.shutdown(); } catch (Throwable t) { } cache = null; }
    }

    public boolean attached() { return root != null; }

    /**
     * 是不是**真的**在窗口上（而不是"我以为我挂着"）。
     *
     * <p>和 {@link #attached()} 的区别很重要：面板换浮层（换主题/换边/收起再展开/插件重载）之后，
     * 我们那条 layer 会跟着旧父容器一起从窗口上消失，但 {@code root} 字段还非空 ——
     * 只看 {@code root != null} 就以为一切正常，桌宠却已经不在屏幕上了，而且再也不会回来。
     */
    public boolean attachedDeep() {
        View r = root;
        if (r == null) return false;
        try { return r.isAttachedToWindow() && r.getWindowToken() != null; } catch (Throwable t) { return false; }
    }

    /* ============================================================
     * 横竖屏热重载（2026-11-03）
     * ------------------------------------------------------------
     * 入口有三条，全部汇总到 {@link #requestRelayout(String)}（合并执行，一帧最多一次）：
     *   ① PetView.onSizeChanged —— 根层尺寸真的变了（旋转、分屏、状态栏进出）；
     *   ② tick 里每 500ms 兜底比对 —— Configuration / densityDpi / View 宽高；
     *   ③ dev 命令 relayout —— 验收用，强制跑一次幂等重排。
     *
     * 为什么不在 attach 时读一次 getDisplayMetrics 就完事：
     * FLM 的 configChanges 带 orientation，Activity 不重建，decor 也不重建 —— 
     * 没有 onConfigurationChanged 给我们，只有布局会变。旧代码只在 attach 读一次，
     * 于是转屏后 screenW/H 永远是旧值：clamp 用旧边界、autoPlace 按旧屏高算，
     * 桌宠就会停在旧坐标（看起来"卡在屏幕外/被夹到边上"）。
     * ============================================================ */

    /**
     * 可用区 = 整屏 − 面板占的那条边（**仅竖屏**）− 安全边距。
     *
     * <p>为什么横屏不扣：横屏面板是左侧/右侧一条竖带，桌宠本来就允许浮在面板上面
     * （老版本用户已经这么摆过位置，升级后不能把人家的桌宠全挪走）。
     * 竖屏则不同：面板占的是底部/顶部**整宽**一条，桌宠落进去会挡住面板操作 ——
     * 这正是用户这轮点名要的"竖屏不要把桌宠放在面板那一条里"。
     */
    private void computeSafeRect(int w, int h, boolean isPortrait) {
        int l = 0, t = 0, r = w, b = h;
        int span = 0;
        boolean open = false, first = false, hostVert = false;
        try {
            span = hostPanelSpanPx();
            open = FlmPanel.isOpen();
            first = hostPanelFirst();
            hostVert = hostPanelVertical();
        } catch (Throwable th) { }
        /* hostVert != isPortrait 说明宿主的轴向还没跟上（syncAxis 在 sRoot 的 layout 回调里，
           比子 View 的 onSizeChanged 晚一拍）。这时 span 是旧轴向的值，用它扣边会扣错方向 ——
           宁可这一帧先按整屏算，等 runRelayout 的重试把宿主等上来。 */
        if (open && isPortrait && hostVert == isPortrait && span > 0 && span < (int) (h * 0.92f)) {
            if (first) t = span; else b = h - span;
        }
        int m = Math.round(6f * density);       /* 安全边距：别让桌宠贴着屏幕边/面板边 */
        l += m; t += m; r -= m; b -= m;
        if (r - l < 80) { l = 0; r = w; }
        if (b - t < 80) { t = 0; b = h; }
        safeL = l; safeT = t; safeR = r; safeB = b;
    }

    /**
     * 有效尺寸：用户要的 px 夹进"整屏能放下"的上限。
     *
     * <p>为什么上限用整屏而不是可用区：竖屏面板可能占 85% 屏高，若按可用区收尺寸，
     * 用户一转屏桌宠就会被压成指甲盖大，而且面板收起后没有事件再触发一次重排。
     * 尺寸按整屏收、位置按可用区夹 —— 两者分开才稳定。
     */
    private int fitSize(int req) {
        int cap = Math.min(screenW, screenH);
        if (cap < 8) return req;
        int v = Math.min(req, cap);
        return v < 1 ? 1 : v;
    }

    private static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    /* ---------------- 宿主面板几何（反射，带降级） ----------------
     * 5.0.3 才在 FlmPanel 上补了 panelSpanPx() / verticalAxis() / onFirstSide() 三个公开口子；
     * 但插件编译用的 SDK jar 是随宿主版本走的，不一定已经包含它们（用这里的编译环境实测就是没有）。
     * 为了"插件源码不用跟着 SDK 一起升级"、也为了在老宿主上不崩，这里用反射拿：
     *   · 新宿主：拿到真实面板厚度/轴向/贴哪边 → 竖屏能把面板那条边扣掉；
     *   · 老宿主/拿不到：全部降级为 0/false → 只按 rootLayer 尺寸 + 安全边距，不会崩。 */
    private static boolean sReflectTried;
    private static java.lang.reflect.Method sMthSpan, sMthVert, sMthFirst;

    private static void initHostReflect() {
        if (sReflectTried) return;
        sReflectTried = true;
        try { sMthSpan = FlmPanel.class.getMethod("panelSpanPx"); } catch (Throwable t) { }
        try { sMthVert = FlmPanel.class.getMethod("verticalAxis"); } catch (Throwable t) { }
        try { sMthFirst = FlmPanel.class.getMethod("onFirstSide"); } catch (Throwable t) { }
    }

    private static int hostPanelSpanPx() {
        initHostReflect();
        if (sMthSpan == null) return 0;
        try { return ((Integer) sMthSpan.invoke(null)).intValue(); } catch (Throwable t) { return 0; }
    }

    private static boolean hostPanelVertical() {
        initHostReflect();
        if (sMthVert == null) return false;
        try { return ((Boolean) sMthVert.invoke(null)).booleanValue(); } catch (Throwable t) { return false; }
    }

    /** 宿主有没有 panelSpanPx/verticalAxis 这套 5.0.3 才有的几何口子。
     *  没有的话（老宿主）就别做"等轴向/补重排"——那只会白排几次、白闪几下。 */
    private static boolean hostPanelKnown() {
        initHostReflect();
        return sMthVert != null && sMthSpan != null && sMthFirst != null;
    }

    private static boolean hostPanelFirst() {
        initHostReflect();
        if (sMthFirst == null) return false;
        try { return ((Boolean) sMthFirst.invoke(null)).booleanValue(); } catch (Throwable t) { return false; }
    }

    /** 请求一次重排（可重入：连续尺寸变化只在下一帧真正跑一次）。 */
    private void requestRelayout(String why) {
        if (root == null || view == null) return;
        long now = SystemClock.uptimeMillis();
        if (!pendingRelayout) {
            pendingRelayout = true;
            pendingSince = now;
            relayoutRetry = 0;
        }
        lastPendingReason = why;
        ui.removeCallbacks(relayoutRunnable);
        int w = view.getWidth(), h = view.getHeight();
        /* 还没布局（宽高 0）：等下一拍。这期间 onDraw 不画，避免拿旧 px 闪一帧。 */
        ui.postDelayed(relayoutRunnable, (w < 8 || h < 8) ? 32 : 0);
    }

    /** 合并后的执行体：必要时等宿主轴向一拍，然后交给 {@link #relayoutNow}。 */
    private void runRelayout() {
        if (!pendingRelayout) return;
        if (root == null || view == null) { pendingRelayout = false; return; }
        int w = view.getWidth(), h = view.getHeight();
        long now = SystemClock.uptimeMillis();
        if (w < 8 || h < 8) {
            if (now - pendingSince < 600) { ui.postDelayed(relayoutRunnable, 32); return; }
            pendingRelayout = false;                 /* 一直没布局：放弃，等下一次尺寸回调 */
            return;
        }
        boolean p = h > w;
        boolean hostOpen = false, hostVert = false;
        try { hostOpen = FlmPanel.isOpen(); hostVert = hostPanelVertical(); } catch (Throwable t) { }
        if (hostOpen && hostPanelKnown() && hostVert != p && relayoutRetry < 5 && now - pendingSince < 240) {
            relayoutRetry++;
            ui.postDelayed(relayoutRunnable, 16);
            return;
        }
        relayoutNow(w, h, lastPendingReason + (relayoutRetry > 0 ? " hostWait=" + relayoutRetry : ""));
    }

    /**
     * 真正的一次幂等重排。
     *
     * <p>"幂等"的判据：同样的 (w,h,密度,dp 尺寸,面板状态) 连跑两次，结果完全一样、
     * 不产生任何可见变化（位置从比例算，不是从上一轮的 px 再算一次，所以不会漂移）。
     */
    private void relayoutNow(int w, int h, String why) {
        pendingRelayout = false;
        relayoutRetry = 0;
        if (root == null || view == null) return;

        boolean p = h > w;
        int oldW = layoutW, oldH = layoutH, oldSize = size;
        boolean hadLayout = oldW >= 8 && oldH >= 8;
        /* 真的换了一屏：宿主轴向的"补重排"次数重新计数（否则转两次就把额度用完了） */
        if (w != oldW || h != oldH) hostMismatchStreak = 0;
        /* 旧位置快照：重排后要把"旧画过的地方"也擦掉（否则旧像素留在屏幕上 = 残影） */
        int[] ox = new int[Store.COUNT_MAX];
        int[] oy = new int[Store.COUNT_MAX];
        for (int i = 0; i < Store.COUNT_MAX; i++) { ox[i] = units[i].px; oy[i] = units[i].py; }

        /* 密度可能变（系统显示大小 / 折叠屏切形态）：dp 才是物理口径 */
        float den = density;
        int dpi = lastDensityDpi;
        try {
            DisplayMetrics dm = view.getContext().getResources().getDisplayMetrics();
            if (dm.density > 0.1f) den = dm.density;
            dpi = dm.densityDpi;
            /* 顺手把"上次已知的配置"也更新掉：否则 tick 兜底会在同一次转屏里
               再看到一次 cfg 变化、又排一次（幂等但会多闪一帧）。 */
            lastCfgOrient = view.getContext().getResources().getConfiguration().orientation;
        } catch (Throwable t) { }
        density = den;
        lastDensityDpi = dpi;
        lastLayoutCheck = SystemClock.uptimeMillis();

        screenW = w;
        screenH = h;
        portrait = p;
        int req = Store.clampSize(Math.round(sizeDp * density));
        requestedSize = req;
        /* 密度变化会让"用户要的 px"跟着变（dp 不变）—— 这一条也算一次需要落盘的改动 */
        boolean sizeReqChanged = (store.size != req);
        if (sizeReqChanged) store.size = req;
        computeSafeRect(w, h, p);
        size = fitSize(req);

        boolean normBefore = store.posNorm;
        applyPositions(hadLayout, oldW, oldH, oldSize, w, h);

        layoutW = w;
        layoutH = h;

        /* 帧缓存：只有解码档位跨档才重建（绝大多数转屏 size 不变 → 完全不重解，切换零延迟）。
           重建走"软重建"：旧位图继续顶着，等新帧解出来再换 —— 不闪、不消失。 */
        int want = decodeDimFor(size);
        if (cache == null || want != decodeDim) {
            decodeDim = want;
            rebuildCache(true);
            predecodeAsync();
        }

        /* 只刷新旧包围盒，绝不整屏 invalidate */
        for (int i = 0; i < unitCount; i++) {
            addUnitBox(units[i], ox[i], oy[i], oldSize);
            addUnitBox(units[i], units[i].px, units[i].py, size);
        }
        flushDirty();

        relayoutCount++;
        lastRelayoutAt = SystemClock.uptimeMillis();
        lastRelayoutReason = why + " " + w + "x" + h + (p ? " portrait" : " landscape")
                + " size=" + oldSize + "->" + size;
        store.sizeDp = sizeDp;
        /* 只有真的改了东西才落盘：dev relayout / 宿主轴向补排这类"幂等空跑"不该反复写文件 */
        boolean needSave = !hadLayout || normBefore != store.posNorm
                || sizeReqChanged || w != oldW || h != oldH || size != oldSize;
        if (!hadLayout || normBefore != store.posNorm) {
            /* 首次布局 / 位置口径迁移：这两件事**必须立刻落盘**。
               排队 120ms 的话，用户转完屏马上杀进程/停用插件，迁移结果就丢了，
               下次启动又要按 px 猜一遍（位置会再偏一次）。 */
            try { store.saveSettings(); } catch (Throwable t) { }
            saveQueued = false;
        } else if (needSave) {
            queueSave();
        }
        android.util.Log.i(Store.TAG, "热重排：" + lastRelayoutReason
                + " safe=[" + safeL + "," + safeT + "," + safeR + "," + safeB + "]"
                + " requested=" + requestedSize);
    }

    /**
     * 位置迁移：比例 → 新屏幕 → 夹进可用区。
     *
     * <p>三条规则：
     * ① 老设置第一次跑：把 px 反推成中心比例（只做一次，之后 posNorm=true）；
     * ② 可见只从 norm 直接算新 px（不是"旧 px × 屏幕比"—— 那样来回转两次会累积漂移）；
     * ③ 正在拖的那只：**结束这次拖动并保持当前 px**（旋转后 raw 坐标系变了，续算必跳），
     *    不重排、不做 autoPlace —— 所以不会"弹回默认位"。
     */
    private void applyPositions(boolean hadLayout, int oldW, int oldH, int oldSize, int newW, int newH) {
        if (!store.posNorm) {
            /* ★ 老设置的坐标系是**横屏**：5.0.3 之前没有竖屏模式，settings 里的 posX/posY
               一定是在"长边×短边"那块屏上量的。如果这次启动恰好是竖屏（oldH>oldW），
               直接拿当前宽高当分母会把右下角的桌宠算成"右边缘偏上"。
               这里统一换算成横屏坐标系（长边为宽、短边为高）再取比例。 */
            int migW = oldW, migH = oldH;
            if (oldH > oldW) { migW = oldH; migH = oldW; }
            float half = oldSize / 2f;
            for (int i = 0; i < Store.COUNT_MAX; i++) {
                /* 优先用**运行时位置**：attach 时第 1 只已经被居中过（老版本的默认位），
                   而 store.posX 还是 -1 —— 用 store 的话会把"默认居中"误判成"没摆过"，
                   重排后第一只就从中间跳到左边缘了（用户会以为设置丢了）。
                   运行时也是 -1 时才回退到 store（理论上两者一致，回退只为防御）。 */
                int x = units[i].px;
                int y = units[i].py;
                if (x < 0 || y < 0) {
                    x = (i == 0) ? store.posX : store.petX[i];
                    y = (i == 0) ? store.posY : store.petY[i];
                }
                if (x >= 0 && y >= 0 && migW >= 8 && migH >= 8) {
                    store.normX[i] = clamp01((x + half) / migW);
                    store.normY[i] = clamp01((y + half) / migH);
                }
            }
            store.posNorm = true;
            android.util.Log.i(Store.TAG, "位置口径迁移：px → 归一化（旧坐标系视为 "
                    + migW + "x" + migH + "，当前 " + oldW + "x" + oldH + "）");
        }
        float half = size / 2f;
        for (int i = 0; i < Store.COUNT_MAX; i++) {
            Unit un = units[i];
            int nx = -1, ny = -1;
            if (store.normX[i] >= 0f && store.normY[i] >= 0f) {
                nx = Math.round(store.normX[i] * newW - half);
                ny = Math.round(store.normY[i] * newH - half);
            }
            if (un.dragging) {
                /* 拖动中遇到转屏：**结束这次拖动**，保持当前位置（已夹进新边界）。
                   为什么不是"继续拖"：旋转后 MotionEvent 的 raw 坐标系换了（宽高互换），
                   手指的 downRaw 还停在旧坐标系里，硬按 delta 续算会把桌宠甩出去一大截。
                   结束拖动是唯一不会产生跳变的做法；用户松开后再按一下就能继续拖。
                   不清 px、不做 autoPlace —— 所以不会"弹回默认位"。 */
                un.dragging = false;
                un.moved = false;
                ui.removeCallbacks(holdEscape);
                if (touchUnit == un) touchUnit = null;
                swallowNextUp = true;
                clampPos(un);
                android.util.Log.i(Store.TAG, "转屏时正在拖动：已结束本次拖动，位置保持（" + un.px + "," + un.py + "）");
                continue;
            }
            if (nx >= 0) {
                un.px = nx;
                un.py = ny;
            }
            /* norm 为 -1（从没摆过 / 老数据迁移失败）：**不动 px**，只按新边界夹。
               为什么不再重置成 -1：那会让 autoPlace 把它重新排到左边缘 ——
               用户看到的就是"转个屏，桌宠自己跑回默认位了"。真正没摆过的（px<0）
               仍然会被下面的 autoPlace 接住。 */
            clampPos(un);
        }
        autoPlace();                    /* 只处理 px<0 的可见只 */
        clampPosAll();
    }

    /** 把某只桌宠在 (x,y,尺寸) 下的包围盒并进脏区（重排用，含变换余量）。 */
    private void addUnitBox(Unit un, int x, int y, int s) {
        if (un == null || x < 0 || y < 0 || s <= 0) return;
        float sc = Math.max(0.2f, un.outScale * un.bounceScale);
        int half = s / 2 + 8;
        int cx = x + s / 2 + (int) un.outDx;
        int cy = y + s / 2 + (int) un.outDy;
        int r = (int) (half * sc * 1.6f) + 12;
        invalidateBox(cx - r, cy - r, cx + r, cy + r);
    }

    /** 延迟落盘：重排可能发生在 layout 回调里，别在布局阶段做文件 IO。 */
    private void queueSave() {
        if (saveQueued) return;
        saveQueued = true;
        ui.removeCallbacks(saveRunnable);
        ui.postDelayed(saveRunnable, 120);
    }

    /**
     * tick 兜底：每 500ms 比一次 View 宽高 / Configuration.orientation / densityDpi。
     *
     * <p>为什么有了 onSizeChanged 还要它：某些厂商 ROM 在分屏拖拽 / 折叠屏形态切换时
     * 只发 configuration 变化而不改当前 View 的宽高（或宽高变但 onSizeChanged 被跳过）；
     * 另外"密度变了但尺寸没变"的情况只有 orientation/densityDpi 能看出来。
     * 500ms 节流：两个 getter 很便宜，但没必要 60fps 都问。
     */
    private void checkLayout(long now) {
        if (view == null) return;
        if (pendingRelayout) {
            if (now - pendingSince > 800) {
                /* 兜底：宿主轴向一直没跟上 / 尺寸回调丢了 —— 直接按当前尺寸强排一次，
                   宁可这一帧不扣面板边，也不能让桌宠停在旧坐标。
                   宽高还是 0（真的没布局）时不能排：那会把 screenW/H 写成 0，
                   之后所有 clamp 都变成"钉在左上角"。 */
                int w = view.getWidth(), h = view.getHeight();
                if (w >= 8 && h >= 8) relayoutNow(w, h, "timeout");
                else pendingRelayout = false;
            }
            return;
        }
        if (now - lastLayoutCheck < 500) return;
        lastLayoutCheck = now;
        int w = view.getWidth(), h = view.getHeight();
        if (w < 8 || h < 8) return;
        boolean changed = false;
        StringBuilder why = new StringBuilder("tick");
        if (w != layoutW || h != layoutH) {
            changed = true;
            why.append(" view=").append(w).append('x').append(h);
        }
        try {
            Configuration cfg = view.getContext().getResources().getConfiguration();
            if (cfg.orientation != lastCfgOrient) {
                lastCfgOrient = cfg.orientation;
                changed = true;
                why.append(" cfg=").append(cfg.orientation == Configuration.ORIENTATION_PORTRAIT ? "P" : "L");
            }
            DisplayMetrics dm = view.getContext().getResources().getDisplayMetrics();
            if (dm.densityDpi != lastDensityDpi) {
                lastDensityDpi = dm.densityDpi;
                changed = true;
                why.append(" dpi=").append(dm.densityDpi);
            }
            /* 宿主轴向落后：runRelayout 只在 pending 期间等它；已经落地的重排如果赶在
               syncAxis 之前，会把面板那条边扣错/不扣。这里最多补 3 次（约 1.5 秒），
               之后接受现状 —— 不能变成"每 500ms 重排一次"的死循环。 */
            boolean hostOpen = FlmPanel.isOpen();
            boolean hv = hostPanelVertical();
            if (hostOpen && hostPanelKnown() && hv != portrait) {
                if (hostMismatchStreak < 3) {
                    hostMismatchStreak++;
                    changed = true;
                    why.append(" hostAxis=").append(hostMismatchStreak);
                }
            } else {
                hostMismatchStreak = 0;
            }
        } catch (Throwable t) { }
        if (changed) requestRelayout(why.toString());
    }

    /** 自身 View 尺寸变化（它是 MATCH_PARENT，等价于"根浮层尺寸变了"）。 */
    private void onViewSizeChanged(int w, int h) {
        if (w < 8 || h < 8) return;
        requestRelayout("view " + w + "x" + h);
    }

    /** 验收/排查用：强制跑一次幂等重排；返回 false = 当前没有可用的 View。 */
    public boolean forceRelayout(String why) {
        if (root == null || view == null) return false;
        requestRelayout(why == null || why.length() == 0 ? "force" : why);
        return true;
    }

    public boolean isPortrait() { return portrait; }
    public int screenWidthPx() { return screenW; }
    public int screenHeightPx() { return screenH; }
    public int requestedSizePx() { return requestedSize; }
    public int effectiveSizePx() { return size; }
    public String lastRelayoutReason() { return lastRelayoutReason; }
    public int relayoutCount() { return relayoutCount; }

    /* ============================================================ 显示/隐藏（Q7 淡入淡出） */

    public void setVisible(boolean on) {
        if (on) {
            if (root == null && !attach()) { scheduleAttachRetry(); return; }
            boolean wasHidden = !visible || (root != null && root.getVisibility() != View.VISIBLE);
            visible = true;
            store.enabled = true;
            store.saveSettings();
            if (root != null) root.setVisibility(View.VISIBLE);
            startLoop();
            android.util.Log.i(Store.TAG, "setVisible(true)：fadeA=" + fadeA
                    + " attachedDeep=" + attachedDeep() + " pack=" + (pack == null ? "null" : pack.name));
            if (wasHidden) {
                /* 从全透明淡进来。先置 0，再交给"第一张图解出来"那条路起淡入（见 tick ④）：
                   如果 idle 已经在缓存里，下一拍就淡入；没解好就先别亮，免得闪一下空白。

                   ★ 2026-11-01 修：**只有"确实已经挂在窗口上"才走淡入**。
                   淡入要靠 tick 推进，而 tick 开头有一条 `if (!root.isShown()) return;`
                   —— 刚 attach、rootLayer 还没真正上屏的那一小段时间里，tick 是空转的，
                   于是 fadeA 永远停在 0 = **完全透明**，屏幕上什么都没有，看门狗却认为"挂着"。
                   真机上表现为"装完插件重启 FLM，桌宠不出现"。
                   这种情况直接给 1，不做淡入（本来就是从无到有，没有"闪"的问题）。 */
                if (pack != null && attachedDeep()) {
                    fadeA = 0f;
                    fadeInWhenReady = true;
                    fadeWaitAt = SystemClock.uptimeMillis();
                } else {
                    fadeA = 1f;
                    fadeInWhenReady = false;
                }
            }
            invalidateAll();
        } else {
            visible = false;
            store.enabled = false;
            store.saveSettings();
            if (root == null) { stopLoop(); return; }
            /* 淡出完了再真正 GONE + 停循环 —— 过渡本身要靠 tick 推进，不能先停。 */
            startFade(0f, new Runnable() {
                public void run() {
                    stopEscapeSound();
                    if (root != null) root.setVisibility(View.GONE);
                    stopLoop();
                }
            });
        }
    }

    public boolean isVisible() { return visible && root != null; }

    /* ============================================================ 大小（Q3） */

    /**
     * 拖动中（20Hz）：**只改大小 + 立刻重绘**。
     *
     * <p>不许做的事（契约 §2.1）：不清缓存、不换解码档位、不重算帧表、不存盘。
     * 位图本来就是 Canvas 拉伸画的，所以"用当前已有的 bitmap 缩放"是零成本的 ——
     * 反过来，每拖一格就重新解码一轮会让拖动直接卡成幻灯片。
     */
    public void setSizeLive(int s) {
        int v = Store.clampSize(s);
        if (v == requestedSize && v == size) return;
        int old = size;
        requestedSize = v;
        if (densityReady) sizeDp = v / density;   /* 用户这次要的物理大小；落定时才写盘 */
        store.size = v;
        size = fitSize(v);                  /* 可用区放不下时按可用区收，别让桌宠溢出屏幕 */
        clampPosAll();
        invalidateAllUnion(old);
    }

    /**
     * 松手落定：改大小 + 按新尺寸重算解码档位 + 重新预解码 + 存盘。
     *
     * <p>档位没变就**不重建缓存**（只补一次预解码），否则"拖到 300 再松手"会白扔全部已解好的帧。
     */
    public void setSize(int s) {
        int v = Store.clampSize(s);
        int old = size;
        requestedSize = v;
        if (densityReady) sizeDp = v / density;
        store.size = v;
        if (densityReady) store.sizeDp = sizeDp;
        size = fitSize(v);
        clampPosAll();
        store.saveSettings();
        int want = decodeDimFor(size);
        if (cache == null || want != decodeDim) {
            decodeDim = want;
            /* 软重建：旧位图继续顶着画，等新档位的帧解出来再换（否则改大小会"消失一下"） */
            rebuildCache(true);
        }
        predecodeAsync();
        invalidateAllUnion(old);
    }

    public int getSize() { return size; }

    /**
     * 解码档位：**显示边长 + 32**，夹在 256..900。
     *
     * <p>为什么不是"下一个 2 的幂"（上一版这么写，改掉了）：2 的幂在 256↔512↔1024
     * 之间跨度太大 —— size=300 会被抬到 512（多 2.9 倍像素），size=513 直接抬到 1024
     * （多 4 倍像素）。位图内存是 边长²×4，一抬就是几倍，而显示尺寸根本用不到那么多。
     * 现在按"实际需要 + 32 像素余量"取档，再配 {@code FrameCache} 的 36 MB 内存上限，
     * 同样一台机器能装下的帧数从 9 张变成 30~80 张。
     *
     * <p>为什么还要 +32：位图比显示尺寸小会被放大（发虚）。32 像素的余量足够让
     * 双线性采样不露怯，又不至于把内存翻倍。900 的上限是给 1200 u.px 的巨型桌宠兜底的
     * （再大也是往上拉，不如省内存）。
     */
    static int decodeDimFor(int size) {
        int d = size + 32;
        if (d < 256) d = 256;
        if (d > 900) d = 900;
        return d;
    }

    /* ============================================================ 桌宠/设置变更 */

    /**
     * 换桌宠：淡出 → 换包 → 淡入（Q7）。
     *
     * <p>为什么不在同一个 tick 里直接换：换包要清缓存、重算档位、重解第一帧，
     * 全是十几毫秒的活；如果直接从旧图跳到新图，用户看到的就是"闪一下"。
     */
    public void setPackById(String id) {
        String fid = id == null ? "" : id;
        store.activeId = fid;
        store.saveSettings();
        if (root == null) { reload(); return; }
        startFade(0f, new Runnable() {
            public void run() { reload(); }
        });
    }

    /**
     * 换这套包的**另一套动画**（一个包可以带多套，"播放工程"）。
     *
     * <p>为什么整块重建缓存而不是只换个指针：不同动画是**完全不同的帧图目录**，
     * 旧缓存里的位图一张都用不上，留着只会占内存、还会让 LRU 淘汰掉刚解出来的新帧。
     */
    public void setClip(int i) {
        if (pack == null) return;
        if (i < 0 || i >= pack.clips.length) return;
        if (i == pack.activeClip) return;
        pack.setClip(i);
        android.util.Log.i(Store.TAG, "切到 clip #" + i + "「" + pack.clips[i].name + "」 帧数="
                + pack.frames.length + " 目录=" + (pack.frameDir == null ? "?" : pack.frameDir.getName())
                + " idle=" + (pack.idle == null ? "null" : pack.idle.getParentFile().getName() + "/" + pack.idle.getName()));
        store.setClipOf(pack.id, pack.clipId());
        store.saveSettings();
        /* 表达式跟着这套动画走（setClip 里已经编译好），这里只要重新挂上 */
        expr = pack.expr;
        for (int k = 0; k < units.length; k++) clearUnit(units[k]);
        decodeDim = decodeDimFor(size);
        rebuildCache(false);
        predecodeAsync();
        applyBeatBias();
        invalidateAll();
        startLoop();
    }

    /** 当前这个包一共有几套动画（1 = 老单动画包，面板不用显示选择条）。 */
    public int clipCount() { return pack == null ? 0 : pack.clips.length; }

    public int activeClip() { return pack == null ? 0 : pack.activeClip; }

    /** 重新读当前桌宠（换包、改素材之后）。 */
    public void reload() {
        PetPack p = null;
        try { p = store.active(); } catch (Throwable t) { }
        pack = p;
        expr = null;
        if (p != null) {
            /* ★ 一个包可以带多套动画：进来先把它上次选的那套切上（没选过就第 1 套）。
               必须在读 expr 之前切 —— setClip 会把那套动画自己的 expression 编译进 pack.exprSrc。 */
            int ci = p.clipIndexById(store.clipOf(p.id));
            p.setClip(ci < 0 ? 0 : ci);
            /* ★ Q8：表达式**只从压缩包自带**的 pet.json（animation.expr）读。
               exprOverride 只有在本次会话里被 pet.saveExpr 显式写过才生效
               （老版本面板存下来的值不会偷偷覆盖包里的表达式，见 Store.exprOverrideLive）。 */
            String src = "";
            if (store.exprOverrideLive && store.exprOverride != null) src = store.exprOverride;
            if (src.trim().length() == 0 && p.exprSrc != null) src = p.exprSrc;
            if (src.trim().length() > 0) {
                try { expr = Expr.compile(src); } catch (Throwable t) { expr = null; }
            }
        }
        for (int i = 0; i < units.length; i++) { clearUnit(units[i]); units[i].manualPlay = false; }
        freeStart = SystemClock.uptimeMillis();
        oneShot = false;
        /* 档位按当前 size 重算；预算按新包帧数重算（帧数可能从 8 变到 300） */
        decodeDim = decodeDimFor(size);
        rebuildCache(false);
        predecodeAsync();
        applyBeatBias();
        autoPlace();
        /* 等第一张图出来再淡入：宁可晚 30ms，也不要"先空一块再蹦出来" */
        fadeInWhenReady = true;
        fadeWaitAt = SystemClock.uptimeMillis();
        /* ★ 双保险：换包时若可用区还没就绪，autoPlace 会用整屏兜底给个位置；
           万一仍有一只没位置（-1），排一次布局后的重排把它补上 ——
           不补的话它就永远不出现，直到别的事件触发 relayout。 */
        boolean needPos = false;
        for (int i = 0; i < unitCount; i++) {
            if (units[i].px < 0 || units[i].py < 0) needPos = true;
        }
        if (needPos) requestRelayout("reload 后还有没位置的");
        invalidateAll();
        startLoop();
    }

    public String currentPackId() { return pack == null ? "" : pack.id; }

    /** 开发/验收用：立刻播一次挣脱彩蛋（不用真的按住 6 秒）。 */
    public void triggerEscapeNow() {
        Unit keep = u;
        u = units[0];
        u.escaping = false;
        startEscape();
        u = keep;
    }

    /* ============================================================ 预解码（Q1） */

    /**
     * 缓存预算 = min(帧数+4, 96, 内存上限能装几张)。+4 是给待机图 / 拖动图 / 挣脱图留的余量。
     *
     * <p>★ 第三条（按字节折算张数）是这一轮补的，别删：{@code decodeList} 会照着
     * {@code cache.capacity()} 去排队解码。如果预算给到 96、而实际只能装 11 张，
     * 那么每解一张就挤掉一张**更早**解出来的 —— LRU 淘汰的正是第 1、2、3 帧。
     * 结果是"解了 96 张，第一轮播放仍然缺帧"，白烧十几秒 CPU 和几十兆内存。
     * 预算压到装得下的数量，第一轮才是顺的。
     */
    private static int budgetFor(PetPack p, int dim) {
        int n = 0;
        if (p != null) {
            n = Math.max(p.frameCount(), p.playCount());
            n += p.dragFrames.length + p.escapeFrames.length;
        }
        int byCount = Math.min(n + 4, CACHE_CAP);
        /* 一张位图最坏 dim²×4 字节（ARGB_8888）。按上限的 2/3 折算，留出素材尺寸不一的余量 */
        long per = (long) dim * dim * 4L;
        int byBytes = (int) ((FrameCache.DEFAULT_MAX_BYTES * 2 / 3) / (per <= 0 ? 1 : per));
        int b = Math.min(byCount, byBytes);
        return b < 6 ? 6 : b;
    }

    /** 按当前档位 + 当前包的帧数重建缓存（换包、换档位时用）。 */
    /**
     * 按当前档位重建缓存（换包 / 松手改大小）。
     *
     * <p>★ 2026-11-01 改：**不再立刻把画面清掉**。用户原话：「播放动画的时候调节大小，
     * 调节到位之后他不是会热重载吗？但这个过程中宠物会突然消失，又突然出现。」
     * 原因就是这里以前先把每只的 `bmp` 清成 null 再 `shutdown()` 旧缓存：
     * 新档位要重新解 8 张图（几十毫秒到几百毫秒），这段时间屏幕上什么都没有 —— 凭空消失。
     *
     * <p>现在的做法：**新缓存先建好，旧缓存和旧位图继续服役 1.5 秒**。
     * 新图一解出来，{@link #show} 就会换上去（画面无缝），1.5 秒后才回收旧的。
     * 代价是这 1.5 秒里新旧两套位图同时在内存（8 帧约 3~6 MB），换来的是不闪。
     */
    private void rebuildCache(boolean keepBitmap) {
        final FrameCache old = cache;
        for (int i = 0; i < units.length; i++) {
            Unit un = units[i];
            if (keepBitmap) {
                /* ★ 软重建（改大小 / 重排导致档位变化）：**保留当前位图**，只清 key 让它下一拍重新取。
                   为什么：clearUnit 会把 bmp 置 null，onDraw 直接跳过这只 —— 新档位还没解好之前，
                   屏幕上就是"桌宠消失一下"。保留旧图（Canvas 本来就按新尺寸拉伸画）就完全无缝；
                   新图解好后 show() 会自然替换。 */
                un.curKey = "";
            } else {
                clearUnit(un);              /* 换包/换动画：旧包帧图完全不适用，必须清 */
            }
        }
        cache = new FrameCache(budgetFor(pack, decodeDim), decodeDim);
        cache.setSink(new FrameCache.Sink() {
            public void onFrameReady(String key) {
                /* 解码好了：下一拍自然会取到（tick 一直在跑），这里不主动 invalidate ——
                   否则后台解一张就刷一屏，纯属白烧 CPU。 */
            }
        });
        if (old != null) {
            final boolean soft = keepBitmap;
            ui.postDelayed(new Runnable() {
                public void run() {
                    try {
                        if (soft) old.abandon();   /* 软重建：留着位图给 Unit 顶画面，只清索引 */
                        else old.shutdown();       /* 换包：旧图完全不适用，正常回收 */
                    } catch (Throwable t) { }
                }
            }, 1500);
        }
    }

    /**
     * 后台把**全部帧**按当前档位、按播放顺序解出来（契约 §2.3）。
     *
     * <p>什么时候调：换包（reload）、大小落定（setSize）、播放开始（playing 0→1）。
     * 为什么是"整批"而不是"预取下一两张"：用户点开一个工程时，第一轮动画必须**立刻**是对的 ——
     * 预取两张的老策略在 8 帧的包上还能糊过去，24 帧以上第一轮一定缺帧。
     */
    private void predecodeAsync() {
        final PetPack p = pack;
        final FrameCache c = cache;
        if (p == null || c == null) return;
        /* ★ 过渡动画期间**不排整批解码**（用户报「淡入淡出会跟后台处理东西抢，动画卡顿」）。
           为什么这招有效：解码本来就在后台线程，但它解一张 512² 的 PNG 要烧几十毫秒 CPU，
           而淡入淡出只有 150ms、主线程每 16ms 就要算一帧 alpha —— 四五个核也不够它抢的，
           表现就是"过渡一顿一顿"。整批预解码**晚 200ms 开始，用户完全感知不到**
           （那时动画还没开始跟拍），但淡入淡出就顺了。
           注意：{@link #show} 里"缺哪张解哪张"那条路**不走这个闸**——淡入本来就要等第一张图，
           全挡住会变成"永远淡不进来"。 */
        if (fadeOn || fadeInWhenReady) {
            ui.removeCallbacks(predecodeRetry);
            ui.postDelayed(predecodeRetry, 220);
            return;
        }
        final File[] fs = decodeList(p);
        final int gen = ++decodeGen;
        lastPredecodeAt = SystemClock.uptimeMillis();
        c.bumpEpoch();                     /* 之前排队的旧任务作废（换包/换档时别白解） */
        if (fs.length == 0) return;
        Thread th = new Thread(new Runnable() {
            public void run() {
                for (int i = 0; i < fs.length; i++) {
                    if (gen != decodeGen || c != cache) return;   /* 期间又换了包：立刻停 */
                    try { c.prefetch(fs[i]); } catch (Throwable t) { }
                }
            }
        }, "flm-pet-predecode");
        th.setDaemon(true);
        try { th.start(); } catch (Throwable t) { }
    }

    /** 过渡结束之后补排的那次预解码（见 {@link #predecodeAsync} 里的闸）。 */
    private final Runnable predecodeRetry = new Runnable() {
        public void run() {
            if (fadeOn || fadeInWhenReady) { ui.postDelayed(this, 220); return; }
            predecodeAsync();
        }
    };

    /**
     * 要预解码的文件清单，**顺序就是优先级**：
     * 待机图 → 拖动替换帧 → 挣脱帧 → 播放顺序的帧（seq 已经把 loopMode 展平）。
     *
     * <p>为什么要给上限：缓存只有 min(帧数+4, 96) 张。一个 300 帧的包如果老老实实解 300 张，
     * ① 后台要连着烧十几秒 CPU（一张大 PNG 30–80ms），② LRU 会把最早解好的帧全部挤出去，
     * 于是"第一轮播放"还是从缺帧开始 —— 白干。所以只补到缓存容量为止：
     * 剩下的帧在播放中按需解（跟改这一轮之前一样），但**第一轮一定是顺的**。
     */
    private File[] decodeList(PetPack p) {
        ArrayList<File> out = new ArrayList<File>();
        int cap = cache == null ? CACHE_CAP : cache.capacity();
        try {
            if (p.idle != null) out.add(p.idle);
            /* 拖动/挣脱图数量少，而且"一动手就要用"，排在动画帧前面 */
            for (int i = 0; i < p.dragFrames.length && out.size() < cap; i++) {
                File f = new File(p.imagesDir, p.dragFrames[i]);
                if (f.isFile()) out.add(f);
            }
            if (p.dragFrames.length == 0 && p.drag != null) out.add(p.drag);
            for (int i = 0; i < p.escapeFrames.length && out.size() < cap; i++) {
                File f = p.escapeFile(i);
                if (f != null) out.add(f);
            }
            int actual = p.frameCount();
            boolean[] seen = new boolean[actual];
            int n = p.playCount();
            for (int i = 0; i < n && out.size() < cap; i++) {
                int idx = p.seqAt(i);
                if (idx < 0 || idx >= actual || seen[idx]) continue;
                seen[idx] = true;
                File f = p.frameFile(idx);
                if (f != null) out.add(f);
            }
            /* 映射表没覆盖到的帧（比如 playFrames < 帧数）也补上，直到装满 */
            for (int i = 0; i < actual && out.size() < cap; i++) {
                if (seen[i]) continue;
                File f = p.frameFile(i);
                if (f != null) out.add(f);
            }
        } catch (Throwable t) { }
        return out.toArray(new File[out.size()]);
    }

    /* ============================================================ 动画循环 */

    /**
     * 起循环。**带守卫**：已经在跑就直接返回。
     *
     * <p>★ 为什么全项目只准从这里起循环：以前挣脱那边直接 {@code ui.post(tickRunnable)}，
     * 循环已经在跑时会开出**第二条链**，两条链各自 postDelayed 自己 → 双倍 60fps 重绘
     * （自己给自己加负载，CPU 顶到 170% 就是这么来的）。
     */
    private void startLoop() {
        if (loopRunning) return;
        loopRunning = true;
        ui.removeCallbacks(tickRunnable);   /* 清掉可能残留的旧链（防御，正常不该有） */
        ui.post(tickRunnable);
    }

    private void stopLoop() {
        loopRunning = false;
        ui.removeCallbacks(tickRunnable);
    }

    private final Runnable tickRunnable = new Runnable() {
        public void run() {
            if (!loopRunning) return;
            try { tick(); } catch (Throwable t) {
                long now = SystemClock.uptimeMillis();
                if (now - lastWarn > 5000) {
                    lastWarn = now;
                    android.util.Log.w(TAG, "桌宠 tick 出错", t);
                }
            }
            /* ★ 只在自己还是"在跑"的时候续下一拍：tick 内部可能已经 stopLoop()（淡出结束），
               无条件续的话会留一条没人管的链，下次 startLoop 就变成两条。 */
            if (loopRunning) ui.postDelayed(this, tickMs);
        }
    };

    /** 一帧：算出该画哪张图、什么变换，然后交给 View。 */
    private void tick() {
        if (view == null || pack == null || unitCount <= 0) { tickMs = TICK_IDLE; return; }
        /* ★ 2026-11-01 第二次修（坑 134 没修干净）：
           以前这里是 `if (!root.isShown()) return;` —— 而 `isShown()` 要求**所有祖先都可见**，
           App 刚起来、面板浮层还没真正上屏的那段时间它一直是 false，于是 tick 每 200ms 早退一次，
           **既不推进淡入淡出、也不发重绘**。表现就是：
             · 启动后桌宠不出现，要等别的事（播放音频）让浮层重新布局；
             · 开了自动隐藏，停止播放也不消失，**点一下才瞬间没**（点击那条路自己发了 invalidate）。
           现在不再早退：只是把节拍拉到 TICK_HIDDEN（200ms，很轻），
           淡入淡出/自动隐藏照常推进、脏区照常发。invalidate 在不可见时会被系统跳过，
           但**View 一旦变可见，系统重绘的就是我们已经准备好的内容**，不会再空一屏。 */
        boolean onScreen = (root == null) || root.isShown();
        if (!onScreen) tickMs = TICK_HIDDEN;
        long now = SystemClock.uptimeMillis();

        /* ★ 横竖屏兜底：尺寸/配置变了就排一次重排（500ms 节流，见 checkLayout）。
           放在 fadeTick 之前：重排可能换解码档位，必须先于"这一帧取图"完成。
           旧代码这里只有一段"screenW<8 就拿 View 宽高补"的兜底 —— 它只在尺寸**未知**时生效，
           转屏时 screenW 是旧值（非 0），所以永远补不上，这才是转屏后错位的根因。 */
        checkLayout(now);

        /* ① 先推进淡入淡出：它可能在回调里换包/隐藏（换包会重建缓存，必须在本帧取图之前做完） */
        fadeTick(now);

        /* 重排还没落地（等布局 / 等宿主轴向）：这一帧不取图、不算位置。
           为什么宁可少画一帧：切屏瞬间 root 已经是新尺寸，而 px 还是旧坐标 ——
           硬画就是"拿旧位置画在新屏幕上"，用户看到的就是闪一下 / 错位一帧。
           PetView.onDraw 里还有同一道闸（View 可能被别的原因单独重绘）。 */
        if (pendingRelayout) {
            tickMs = 16;
            return;
        }

        /* ② 走带 → 这一轮用什么 BPM / 拍位 / 在不在播
              —— 两个开关在这里合流（用户要的"两个独立开关，4 种组合都允许"）：
                autoBpm  = 速度从哪来（引擎 BPM×倍数 / 手动 BPM）
                autoPlay = 播放由谁触发（工程状态 / 双击切换）
              只有"两个都开"才直接把引擎拍位拿来用；其余三种组合都得自己积分拍位
              （因为引擎拍位可能压根不走，或者速度和引擎对不上）。
              ★ 2026-11-02：这一段**每帧只算一次**，1~8 只共用同一份 bpmNow / animBeat /
              playing —— 这正是用户要的"自动模式 BPM 和动画播放都同步"。 */
        readTransport(now);                       /* 引擎事实，永远如实读（很便宜） */
        bpmNow = store.effBpm(engineBpm);          /* 含 autoBpm 与 bpmMul */
        /* ★ 2026-11-01：手动模式下"在不在播"是**每只自己的事**（双击哪只哪只动），
           所以这里只维护"自动模式的全局播放"，另外算一个"任意一只在播"给拍位积分用。 */
        playing = store.autoPlay && enginePlaying;
        boolean anyPlaying = playing;
        if (!store.autoPlay) {
            for (int i = 0; i < unitCount; i++) if (units[i].manualPlay) { anyPlaying = true; break; }
        }

        if (store.autoBpm && store.autoPlay) {
            /* 跟工程：拍位直接锁引擎，定位/停顿都不会累积误差 */
            animBeat = beatNow * (store.bpmMul > 0 ? store.bpmMul : 1.0);
            freeBeat = animBeat;                  /* 同步一下，切到手动时不会跳帧 */
            freeBeatAt = now;
        } else {
            /* 自己积分：只在"在播"时累加，于是暂停就停在当前帧，恢复接着走 */
            long dtBeat = now - freeBeatAt;
            if (anyPlaying && dtBeat > 0 && dtBeat < 500) {
                freeBeat += dtBeat * bpmNow / 60000.0;
            }
            freeBeatAt = now;
            animBeat = freeBeat;
        }

        /* ★ 2026-11-03：跟拍模式下把"离散的引擎拍位"磨成连续相位（见 updateSmoothPhase） */
        updateSmoothPhase(now);

        boolean anim = animating(playing);
        boolean followPlaying = playing;

        /* ③ 这一帧要画哪个"播放位"。
              **自动模式**：所有只共用同一个（用户要的"动作完全同步"）。
              **手动模式**：每只自己一份（双击了的那只在播、其余待机），传 -2 表示"逐只算"。 */
        u = units[0];                 /* resolvePlayPos → runExpr 会读 u.curFrame，先归位 */
        int basePos;
        if (store.autoPlay) {
            basePos = (u0dragging() && !followPlaying) ? -1 : resolvePlayPos(now, playing);
        } else {
            basePos = -2;
        }

        /* ④ 逐只算：位置/变换/上屏。真正画到 canvas 是 PetView.onDraw 的事。 */
        int next = TICK_IDLE;
        u = units[0];
        boolean anyShown = false;
        for (int i = 0; i < unitCount; i++) {
            u = units[i];
            int want = tickOne(now, i, basePos, anim, followPlaying);
            if (want < next) next = want;
            if (u.curKey.length() > 0) anyShown = true;
        }

        /* ⑤ 换包后第一次成功上屏 → 淡入（Q7）。整层一个 alpha，所以看"有没有任意一只上图了" */
        if (fadeInWhenReady) {
            if (anyShown) {
                fadeInWhenReady = false;
                fadeA = 0f;
                startFade(1f, null);
                invalidateAll();
            } else if (now - fadeWaitAt > 1500) {
                /* 1.5 秒还没解出第一张（图坏了 / 文件被删了）：别再等了，
                   否则会一直 16ms 空转、还一直看不见桌宠。 */
                fadeInWhenReady = false;
                fadeA = 1f;
            }
        }

        /* ⑥ 下一拍的间隔（契约 §2.3：clamp(帧间隔ms, 8, 33)）—— 取最快那一只 */
        if (fadeOn || fadeInWhenReady) tickMs = 16;          /* 过渡中：按屏幕刷新走 */
        else tickMs = next < TICK_MAX ? next : TICK_MAX;
        /* 不在屏幕上就别按动画节拍空转（**放在最后**，否则会被上面两行覆盖掉） */
        if (!onScreen) tickMs = TICK_HIDDEN;

        /* ⑦ 统一刷一次合并后的脏区（见 invalidateBox 的注释：多只时必须合并不许逐个刷） */
        flushDirty();
    }

    /** 第一只是不是正在被拖（"拖动替换图"要整体切换到拖动图，因为帧是共用的）。 */
    private boolean u0dragging() {
        for (int i = 0; i < unitCount; i++) if (units[i].dragging) return true;
        return false;
    }

    /**
     * 算一只这一帧要显示什么、放在哪、什么变换。
     *
     * @param basePos 共用的"播放位"（-1 = 待机/拖动）
     * @return 这一只希望的下一拍间隔（ms）
     */
    private int tickOne(long now, int idx, int basePos, boolean anim, boolean followPlaying) {
        /* 这一只在不在播：自动模式看工程（全局），手动模式看它自己的开关。 */
        boolean myPlaying;
        int myPos = basePos;
        if (basePos == -2) {
            myPlaying = u.manualPlay;
            myPos = myPlaying ? resolvePlayPos(now, true) : -1;
        } else {
            myPlaying = followPlaying;
        }
        boolean myAnim = anim || (myPlaying && pack.frameMs > 0);

        int want = myAnim ? clampI(pack.frameIntervalMs(bpmNow), TICK_MIN, TICK_MAX) : TICK_IDLE;

        if (u.escaping) { tickEscape(now); invalidatePet(); return 16; }

        /* 拖动替换图（Q5）：只有"没在跟拍播放"时才顶上去 */
        boolean dragReplace = u.dragging && !myPlaying
                && (pack.dragFrames.length > 0 || pack.drag != null);

        /* 这一帧到底要不要重绘：换图了、或者变换变了才刷（见下面"待机时别白刷"那段） */
        String keyBefore = u.curKey;
        float dx0 = u.outDx, dy0 = u.outDy, sc0 = u.outScale;

        if (dragReplace) {
            /* 拖动图不跟呼吸/摇摆：它是"被抓起来"的姿态，抖起来很怪。
               所以这里把变换归零，而不是沿用上一帧的 effects 输出。 */
            u.outDx = 0; u.outDy = 0; u.outScale = 1;
            show(dragFileAt(now), -1);        /* 没解出来就保持上一张 */
            int ms = pack.dragFrames.length > 0 ? pack.dragFrameMs : TICK_IDLE;
            want = clampI(ms, TICK_MIN, TICK_MAX);
        } else if (myPos < 0) {
            show(pack.idle, -1);
            if (expr == null) {
                u.outDx = 0; u.outDy = 0; u.outScale = 1;
            } else {
                /* ★ 暂停时**也**跑表达式：`t` 是"桌宠自己跑的秒数、不受播放状态影响"，
                   本来就是留给"待机小动作"的（见 Expr 的文档）。以前这里直接跳过，
                   于是包作者写的待机小动作永远不会出现 —— 面板上看着像"表达式没生效"。
                   这时喂进去的 playing 是 0、phase 是 0，表达式可以据此区分待机与跟拍
                   （自带包「呼吸」就是这么写的：待机只跑 30% 幅度）。 */
                double bpl = pack.beatsPerLoop > 0 ? pack.beatsPerLoop : 2;
                runExpr((now - bornAt) / 1000.0, animBeat, bpmNow, 0, 0, bpl);
                want = TICK_EXPR_IDLE;
            }
        } else {
            int playPos = playPosFor(idx, myPos);
            show(pack.playFile(playPos), pack.seqAt(playPos));
            /* 效果动画（呼吸/浮动/摇摆）：表达式里没写就不覆盖表达式输出 */
            if (expr == null) {
                float[] tr = effects(now, bpmNow, anim);
                u.outDx = tr[0]; u.outDy = tr[1]; u.outScale = tr[2];
            }
        }

        /* ★ 待机时别白刷：暂停 + 有表达式时，如果这一帧既没换图、变换也没变，
           就什么都不用重绘（不然一个"待机小动作很轻"的包也会 30fps 一直在刷）。
           跟拍播放那条路每帧都换图，keyChanged 恒为真，行为跟以前一样。 */
        boolean keyChanged = !keyBefore.equals(u.curKey);
        boolean moved = Math.abs(u.outDx - dx0) > 0.05f
                || Math.abs(u.outDy - dy0) > 0.05f
                || Math.abs(u.outScale - sc0) > 0.0005f;
        if (keyChanged || moved) invalidatePet();
        return want;
    }

    /**
     * 把共用的播放位偏移成"这一只"的播放位。
     *
     * <p>自动模式下 {@link Unit#beatBias} 恒为 0 → 原样返回，8 只动作完全同步；
     * 手动模式下按序号错开（用户只要求"手动模式下 bpm 和大小同步"，没说动作也要同步）。
     * 写了动画表达式的包不加偏移 —— 表达式自己会决定帧号，硬加偏移会把它打乱。
     */
    private int playPosFor(int idx, int basePos) {
        double bias = units[idx].beatBias;
        if (bias == 0 || expr != null) return basePos;
        int n = pack.playCount();
        if (n <= 0) return basePos;
        double bpl = pack.beatsPerLoop > 0 ? pack.beatsPerLoop : 2;
        int off = (int) Math.round(bias / bpl * n);
        int p = (basePos + off) % n;
        if (p < 0) p += n;
        return p;
    }

    /* ============================================================ 走带读取（Q2） */

    /**
     * 读 FLM 的走带，并做两件"抗抖"的事：
     * <ol>
     *   <li><b>playing 去抖</b>：翻转后稳定 {@link #PLAYING_DEBOUNCE_MS} 才认；</li>
     *   <li><b>跳变检测</b>：单次拍位跳 >8 拍 = 定位 / 换工程 → 立刻回 idle、重置帧锚点，
     *       **不跟着播一轮**（用户看到的"刚打开工程宠物来回播一下"就是没做这件事）。</li>
     * </ol>
     * 为什么不在 Lead 那条线上修：那边修的是"什么时候读到新数据"，这里修的是
     * "读到的数据在跳的时候不要把它当音乐"。两件事，都得做。
     */
    private void readTransport(long now) {
        int raw = 0;
        double tb = beatNow;            /* 读不到就沿用上一次的拍位，别归零（归零会让画面倒着跳） */
        double bpm = 120;
        try {
            if (Transport.live()) {
                raw = Transport.playing != 0 ? 1 : 0;
                tb = Transport.beatAt(now);
                if (Transport.bpm > 0) bpm = Transport.bpm;
            }
        } catch (Throwable t) { }

        /* ---- 跳变检测 ---- */
        if (lastBeat >= 0 && Math.abs(tb - lastBeat) > SEEK_BEATS) {
            seekAt = now;                       /* 这一段先当"没在播" */
            localPhase = -1;                    /* 定位：相位重新锁定（别拿旧进度硬追） */
            snapPending = true;                 /* 定位后对齐一次就够 */
            freeStart = now;                    /* 自由钟也归零，别接着刚才那轮跑 */
        }
        if (tb == tb) lastBeat = tb;            /* 顺手挡 NaN（NaN != NaN） */

        /* ---- playing 去抖（只更新 enginePlaying，要不要用它由 autoPlay 决定） ---- */
        if (raw != rawPlaying) { rawPlaying = raw; rawPlayingAt = now; }
        boolean want = raw != 0;
        if (now - rawPlayingAt >= PLAYING_DEBOUNCE_MS && enginePlaying != want) {
            enginePlaying = want;
            if (want) {
                /* Q1 ④：播放开始（0→1）时整批预解码，这样第一轮就是对的动作。
                   800ms 内刚解过就不再排一遍：走路带抖两下就重排一整批，
                   既浪费 CPU，又会把上一批还没解完的帧作废掉（bumpEpoch）。 */
                freeStart = now;
                localPhase = -1;                /* 开播：从拍位重新锁定，别追上一轮的相位 */
                snapPending = true;             /* 开播对齐一次，之后按实测拍速自由跑 */
                if (now - lastPredecodeAt > 800) predecodeAsync();
            }
        }
        /* ---- 刚定位过：压制成"没在播"，等走带稳定 ---- */
        if (now - seekAt < SEEK_HOLD_MS) enginePlaying = false;

        beatNow = tb;
        engineBpm = bpm;
        /* ★ 对齐微调：正 = 动画晚一点（声音比拍位晚了多少毫秒，用户自己调） */
        if (store.offsetMs != 0 && bpmNow > 0) {
            beatNow += (store.offsetMs / 60000.0) * bpmNow;
        }
    }

    /** 现在有没有动画在走（决定"拖动要不要换成拖动图"和 tick 间隔）。 */
    private boolean animating(boolean playingFlag) {
        if (pack == null) return false;
        if (pack.frameMs > 0) return true;      /* 包自己说不跟 BPM：那就一直跑（旧语义） */
        return playingFlag;
    }

    /**
     * 把离散的引擎拍位磨成**连续相位**，帧号从它来 —— 不再抽帧跳帧。
     *
     * <p>★ 2026-11-03 用户口径：「全自动模式下宠物动画是强制对拍的，所以部分时候会抽帧跳帧。
     * 不要这样处理 —— 让它的动画加一点点速赶上拍子进度，再回归原来的样子，
     * 做成无缝衔接、肉眼完全分辨不出来」。
     *
     * <p>以前 `phase` 是 `((animBeat mod bpl)/bpl)` 直接算的，而 `animBeat` 来自引擎拍位，
     * 引擎那边是**离散更新**的（一次可能跳 0.02~0.05 拍）→ 帧号跟着跳 = 肉眼抽帧。
     * 现在改成一个小锁相环：
     * <ol>
     *   <li>本地相位按 BPM 折算的基准速度自己积分（平滑推进，永远是连续的）；</li>
     *   <li>每帧和"拍位目标相位"比较，误差取最短环绕路径；</li>
     *   <li>误差用**最多 ±16% 的速度偏置**去追（12% 的循环相位以内线性拉满），
     *       追上后偏置回 0，看起来就是"稍微快一点点，然后回到原样"；</li>
     *   <li>只有误差大到肉眼必看（>35% 循环 ≈ 半只动作，说明是定位/刚开播）才硬对齐一次。</li>
     * </ol>
     * 自由钟包（`frameMs>0`）和表达式包不走这条路（它们各自决定帧号）。
     */
    private void updateSmoothPhase(long now) {
        if (pack == null) { localPhase = -1; phasePack = null; return; }
        if (pack != phasePack) {                       /* 换包：节奏基准变了，重新锁定 */
            phasePack = pack;
            localPhase = -1;
            phaseAtMs = 0;
            snapPending = true;
            beatRate = 0;
            rateBeat = Double.NaN;
            rateAt = 0;
        }
        if (pack.frameMs > 0 || expr != null) { localPhase = -1; return; }
        double bpl = pack.beatsPerLoop > 0 ? pack.beatsPerLoop : 2;

        double target = animBeat - Math.floor(animBeat / bpl) * bpl;
        target = target / bpl;
        if (!(target == target)) {                     /* NaN：引擎拍位坏了，别把 NaN 传下去 */
            if (!(localPhase >= 0)) localPhase = 0;
            return;
        }
        if (target < 0) target += 1.0;
        if (target >= 1.0) target -= 1.0;

        /* 锁定：只在开播/定位/换包那一刻对齐一次（用户口径"开头对一下"），之后不再对 */
        if (localPhase < 0 || phaseAtMs <= 0 || snapPending) {
            localPhase = target;
            phaseAtMs = now;
            phaseBias = 0;
            snapPending = false;
            rateAt = now;
            rateBeat = animBeat;
            return;
        }

        double dt = (now - phaseAtMs) / 1000.0;
        phaseAtMs = now;
        if (!(dt > 0)) return;
        if (dt > 0.5) dt = 0.5;                        /* 掉帧/息屏回来：别一口气积分半分钟 */

        /* ① 实测拍速（200ms 窗口差分 + EMA）：不依赖 Transport.bpm 的读数质量 */
        if (rateAt <= 0) { rateAt = now; rateBeat = animBeat; }
        if (now - rateAt >= 200) {
            double db = animBeat - rateBeat;
            double dts = (now - rateAt) / 1000.0;
            if (dts > 0.05 && db > 0.02 && db < 64) {
                double inst = db / dts;                /* 拍/秒 */
                if (inst > 0.2 && inst < 40) {
                    beatRate = (beatRate <= 0) ? inst : (beatRate * 0.7 + inst * 0.3);
                }
            }
            rateBeat = animBeat;
            rateAt = now;
        }
        double bps = beatRate > 0 ? beatRate : (bpmNow > 0 ? bpmNow / 60.0 : 2.0);
        if (!(bps > 0.05) || bps > 60) bps = 2.0;      /* 垃圾值兜底：2 拍/秒 = 120 BPM */
        double base = bps / bpl;                       /* 每秒走多少个循环 */

        /* ② 纯自由跑：**不做任何速率修正** —— 修正就是"来回跳"的来源 */
        localPhase += base * dt;
        localPhase -= Math.floor(localPhase);          /* O(1) 归一化；NaN/Inf 也不会死循环 */
        if (!(localPhase >= 0.0) || !(localPhase < 1.0)) localPhase = target;
        phaseBias = 0;
    }

    /**
     * 这一帧该播第几个"播放位"。返回 -1 = 画待机图。
     *
     * <p>不再有两种模式分支了（2026-11-01 重构）：不管速度是引擎来的还是手调的、
     * 播放是工程触发的还是双击的，到了这一步都归结成两个量 ——「在不在播」和「现在第几拍」。
     * 于是这个函数只剩：不在播 → 待机；在播 → 按 `animBeat`（或自由钟）取帧。
     */
    private int resolvePlayPos(long now, boolean playingFlag) {
        if (pack == null) return -1;
        int n = pack.playCount();
        if (n <= 0) return -1;
        if (!playingFlag) return -1;             /* 暂停 → 待机图 */
        double bpl = pack.beatsPerLoop > 0 ? pack.beatsPerLoop : 2;

        double phase;
        if (pack.frameMs > 0) {
            /* 自由钟：包自己写了毫秒间隔，完全跟 BPM 无关 */
            long span = pack.loopMs(bpmNow);
            long el = (now - freeStart) % Math.max(1, span);
            phase = (double) el / Math.max(1, span);
        } else if (localPhase >= 0) {
            /* 平滑相位：引擎拍位是离散更新的，直接拿它算帧号会"抽帧"。
               这里改用本地积分出来的相位（速度被微调去追拍位，肉眼看不出来）。 */
            phase = localPhase;
        } else {
            double inLoop = animBeat - Math.floor(animBeat / bpl) * bpl;   /* 0..bpl */
            phase = inLoop / bpl;
        }

        if (expr != null) {
            int idx = runExpr((now - bornAt) / 1000.0, animBeat, bpmNow, 1, phase, bpl);
            if (idx >= 0) return idx;            /* 表达式说要哪一帧就哪一帧 */
        }

        int i = (int) Math.floor(phase * n);
        return clampI(i, 0, n - 1);
    }

    /* ============================================================ 选图/上屏 */

    /** 拖动替换图：有 drag_1..N 就按固定速度循环（不跟 BPM），否则退回 drag.png。 */
    private File dragFileAt(long now) {
        if (pack == null) return null;
        if (pack.dragFrames.length > 0) {
            int ms = pack.dragFrameMs > 0 ? pack.dragFrameMs : 110;
            int i = (int) (((now - u.dragT0) / ms) % pack.dragFrames.length);
            if (i < 0) i += pack.dragFrames.length;
            return new File(pack.imagesDir, pack.dragFrames[i]);
        }
        return pack.drag;
    }

    /**
     * 把某个文件上屏（已经解出来才换；没解出来保持上一张，别闪空）。
     *
     * @param imgIdx 实际帧下标（-1 = 待机图 / 拖动图这类非动画帧）
     * @return 真的换了没有
     */
    private boolean show(File f, int imgIdx) {
        if (f == null || view == null) return false;
        String key = f.getAbsolutePath();
        if (key.equals(u.curKey)) return true;
        Bitmap b = cache == null ? null : cache.get(f);
        if (b == null) {
            /* 诊断：切了 clip 之后如果一直在这儿返回 false，屏幕上就会停在旧的那张 */
            long now2 = SystemClock.uptimeMillis();
            if (now2 - dbgMissAt > 2000) {
                dbgMissAt = now2;
                android.util.Log.w(Store.TAG, "show 缺图，保持上一张：want=" + key
                        + "（当前 cur=" + u.curKey + "，cache=" + (cache == null ? "null" : cache.size()) + "）");
            }
            return false;
        }
        u.curKey = key;
        u.curFrame = imgIdx;
        u.bmp = b;                                /* ★ 这里**不** invalidate：统一由 tick 按脏区刷 */
        return true;
    }

    /** 呼吸 / 浮动 / 摇摆（旧 PetEffectAnimator 的公式，改成每帧现算，不再单独跑一条循环）。 */
    private float[] effects(long now, double bpm, boolean anim) {
        float[] out = new float[]{0, 0, 1};
        if (pack == null) return out;
        if (pack.breatheAmp <= 0 && pack.floatAmp <= 0 && pack.swayAmp <= 0) return out;
        /* 停下来时别继续呼吸：静止画面本来就该完全不动（也省掉无谓重绘） */
        double k = 1.0;
        if (pack.bpmSync && bpm > 0) k = bpm / 120.0;      /* 以 120 BPM 为基准变速（旧语义） */
        long t = now - bornAt;
        if (pack.breatheAmp > 0) {
            double period = Math.max(120, pack.breatheMs) / k;
            double rad = (t % period) / period * Math.PI * 2;
            out[2] = (float) (1.0 + pack.breatheAmp / 100.0 * Math.sin(rad));
        }
        if (pack.floatAmp > 0) {
            double period = Math.max(120, pack.floatMs) / k;
            double rad = (t % period) / period * Math.PI * 2;
            out[1] = (float) (pack.floatAmp * Math.sin(rad));
        }
        if (pack.swayAmp > 0) {
            double period = Math.max(120, pack.swayMs) / k;
            double rad = (t % period) / period * Math.PI * 2 + Math.PI / 2;
            out[0] = (float) (pack.swayAmp * Math.sin(rad));
        }
        return out;
    }

    private int runExpr(double t, double beat, double bpm, int playingFlag, double phase, double bpl) {
        Expr.Env env = new Expr.Env();
        env.seed = (long) (beat * 128) ^ ((long) (t * 1000));
        env.set("beat", beat);
        env.set("bpm", bpm);
        env.set("playing", playingFlag);
        env.set("phase", phase);
        env.set("t", t);
        env.set("frames", pack.frameCount());
        env.set("size", size);
        env.set("framePrev", u.curFrame < 0 ? 0 : u.curFrame);
        env.set("bar", Math.floor(beat / 4.0));
        env.set("beatInBar", beat - Math.floor(beat / 4.0) * 4.0);
        env.set("beatsPerLoop", bpl);
        env.set("dx", u.outDx);
        env.set("dy", u.outDy);
        env.set("rot", u.outRot);
        env.set("scale", u.outScale);
        env.set("alpha", u.outAlpha);
        env.set("frame", -1);
        boolean ok = Expr.run(expr, env);
        u.outDx = (float) env.get("dx");
        u.outDy = (float) env.get("dy");
        u.outRot = (float) env.get("rot");
        u.outScale = (float) env.get("scale");
        u.outAlpha = (float) env.get("alpha");
        if (u.outAlpha < 0) u.outAlpha = 0;
        if (u.outAlpha > 1) u.outAlpha = 1;
        if (!ok) return -1;
        double f = env.get("frame");
        if (f < 0) return -1;
        return (int) Math.floor(f);
    }

    /* ============================================================ 脏区 */

    /**
     * 把一块矩形并进"本帧要重绘的区域"。**只累加、不立刻刷**。
     *
     * <p>★ 2026-11-02 多只改造时必须改这里：以前每调一次就 {@code view.invalidate()}
     * 并把累加器清零 —— 那是"一帧只有一只"才成立。现在一帧要画 1~8 只，
     * 每只各刷一次就是 8 次 invalidate、8 个分离的小框，Android 会分别重绘 8 次局部，
     * 比整屏刷还费。改成**一帧累加、最后统一刷一次合并后的大框**。
     */
    private void invalidateBox(int l, int t, int r, int b) {
        if (view == null) return;
        if (dirtyR <= dirtyL) { dirtyL = l; dirtyT = t; dirtyR = r; dirtyB = b; }
        else {
            if (l < dirtyL) dirtyL = l;
            if (t < dirtyT) dirtyT = t;
            if (r > dirtyR) dirtyR = r;
            if (b > dirtyB) dirtyB = b;
        }
    }

    /** 真的去重绘（tick 末尾 / 拖动中每帧调一次）。 */
    private void flushDirty() {
        if (view == null) { dirtyL = dirtyT = dirtyR = dirtyB = 0; return; }
        if (dirtyR > dirtyL && dirtyB > dirtyT) {
            int l = Math.max(0, dirtyL), t = Math.max(0, dirtyT);
            int r = dirtyR, b = dirtyB;
            /* ★ 用 **View 自己的宽高**夹，不用 screenW/screenH：
               后者在拿不到真实尺寸时可能是 0，`Math.min(0, dirtyR)` 会把右边界夹成 0，
               于是 l > r、这次 invalidate 变成空框**被系统直接忽略** ——
               表现出来就是"状态变了但屏幕不刷新，点一下才突然变"（用户实测的两个现象）。
               万一连 View 宽高也是 0（还没布局），就干脆不夹，宁可多刷一点也别漏刷。 */
            int vw = view.getWidth(), vh = view.getHeight();
            if (vw > 0) r = Math.min(vw, r);
            if (vh > 0) b = Math.min(vh, b);
            if (r > l && b > t) view.invalidate(l, t, r, b);
        }
        /* ★ 用完必须清空累加器。忘了清 → 脏区只增不减，几秒后又变成"整屏重绘"，
           局部刷新就白做了（本轮踩到过：加了局部刷新但忘了 reset，CPU 一点没降）。 */
        dirtyL = 0; dirtyT = 0; dirtyR = 0; dirtyB = 0;
    }

    /** 失效**当前这一只**的包围盒。 */
    private void invalidatePet() { invalidatePetUnion(size); }

    /**
     * 失效当前这一只"旧大小 ∪ 新大小"的包围盒。
     * 为什么：改大小时旧图是按旧尺寸画的，只失效新盒子会留下旧尺寸的残影。
     */
    private void invalidatePetUnion(int oldSize) {
        if (view == null) return;
        int m = Math.max(oldSize, size);
        int half = m / 2 + 8;
        float sc = Math.max(0.2f, u.outScale * u.bounceScale);
        int r = (int) (half * sc * 1.6f) + 12;
        int cx = u.px + m / 2 + (int) u.outDx;
        int cy = u.py + m / 2 + (int) u.outDy;
        invalidateBox(cx - r, cy - r, cx + r, cy + r);
    }

    /** 所有只都失效（换包 / 改大小 / 改数量）。 */
    private void invalidateAll() { invalidateAllUnion(size); }

    private void invalidateAllUnion(int oldSize) {
        Unit keep = u;
        for (int i = 0; i < unitCount; i++) { u = units[i]; invalidatePetUnion(oldSize); }
        u = keep;
        flushDirty();
    }

    /* ============================================================ 淡入淡出（Q7） */

    /**
     * 起一段 alpha 过渡。**这就是本项目唯一的"补间动画"**：
     * 不用 ValueAnimator / ViewPropertyAnimator（坑66：FLM 的 GL 负载会把 Choreographer
     * 回调饿死，动画完全不跑），改成在自己的 tick 里按流逝时间算一个系数。
     */
    private void startFade(float to, Runnable done) {
        fadeFrom = fadeA;
        fadeTo = to;
        fadeT0 = SystemClock.uptimeMillis();
        fadeOn = true;
        fadeDone = done;
        startLoop();
    }

    private void fadeTick(long now) {
        if (!fadeOn) return;
        float k = (now - fadeT0) / (float) FADE_MS;
        if (k >= 1f) {
            fadeA = fadeTo;
            fadeOn = false;
            Runnable r = fadeDone;
            fadeDone = null;
            if (r != null) r.run();          /* 回调里可能再 startFade（淡出 → 换包 → 淡入） */
            return;
        }
        if (k < 0f) k = 0f;
        /* smoothstep：比线性收尾更软，150ms 这种短过渡上差别肉眼可见 */
        float e = k * k * (3f - 2f * k);
        fadeA = fadeFrom + (fadeTo - fadeFrom) * e;
    }

    /* ============================================================ 挣脱（拖久了会挣扎） */

    private void startEscape() {
        if (pack == null || u.escaping) return;
        int n = pack.escapeFrames.length;
        if (n <= 0) {
            android.util.Log.i(Store.TAG, "挣脱彩蛋：这个桌宠没有 escape_*.png，跳过");
            return;
        }
        android.util.Log.i(Store.TAG, "挣脱彩蛋触发：" + n + " 帧"
                + (pack.escapeAudio != null ? " + 音效" : "（无音效）")
                + "，总时长 " + (pack.escapeLoopMs > 0 ? pack.escapeLoopMs + "ms(包内指定)" : "按 150ms/帧"));
        u.escaping = true;
        oneShot = false;
        u.escapeT0 = SystemClock.uptimeMillis();
        u.escapeIdx = -1;
        playEscapeSound();
        startLoop();        /* ★ 以前这里直接 ui.post(tickRunnable)：循环已经在跑时会开出**第二条**链，
                               变成双倍 60fps 重绘（自己给自己加负载）。统一走 startLoop()，它有守卫。 */
    }

    private void tickEscape(long now) {
        int n = pack.escapeFrames.length;
        if (n <= 0) { u.escaping = false; return; }
        /* 挣脱总时长：包里给了就用包里的；跟随音效（autoDuration）就是音效时长；都没给按 150ms/帧 */
        int totalMs = pack.escapeLoopMs > 0 ? pack.escapeLoopMs : 0;
        if (totalMs <= 0 && pack.escapeAuto) totalMs = audioDurationMs();
        if (totalMs <= 0) totalMs = Math.max(1, n) * 150;
        long el = now - u.escapeT0;
        int per = Math.max(40, totalMs / n);
        int i = (int) (el / per);
        if (i >= n) {
            if (el >= (long) per * n * Math.max(1, pack.escapeLoops)) {
                u.escaping = false;
                u.curKey = "";
                return;
            }
            i = i % n;
        }
        int actual = i;
        if (actual != u.escapeIdx) {
            u.escapeIdx = actual;
            File f = pack.escapeFile(actual);
            Bitmap b = cache == null ? null : cache.get(f);
            if (b != null && view != null) {
                u.curKey = f == null ? "" : f.getAbsolutePath();
                u.bmp = b;
            }
        }
    }

    private void playEscapeSound() {
        stopEscapeSound();
        File f = pack == null ? null : pack.escapeAudio;
        if (f == null || !f.isFile()) return;
        try {
            escapePlayer = new MediaPlayer();
            escapePlayer.setDataSource(f.getAbsolutePath());
            escapePlayer.prepare();
            escapePlayer.start();
            escapePlayer.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                public void onCompletion(MediaPlayer mp) { stopEscapeSound(); }
            });
        } catch (Throwable t) {
            stopEscapeSound();
        }
    }

    /** 音效时长（毫秒）；读不到返回 0。挣脱动画"自动跟随音效"用。 */
    private int audioDurationMs() {
        if (escapeAudioMs > 0) return escapeAudioMs;
        File f = pack == null ? null : pack.escapeAudio;
        if (f == null || !f.isFile()) return 0;
        MediaPlayer p = null;
        try {
            p = new MediaPlayer();
            p.setDataSource(f.getAbsolutePath());
            p.prepare();
            escapeAudioMs = p.getDuration();
        } catch (Throwable t) {
            escapeAudioMs = 0;
        } finally {
            if (p != null) { try { p.release(); } catch (Throwable t) { } }
        }
        return escapeAudioMs;
    }

    private int escapeAudioMs;

    private void stopEscapeSound() {
        MediaPlayer p = escapePlayer;
        escapePlayer = null;
        if (p == null) return;
        try { p.stop(); } catch (Throwable t) { }
        try { p.release(); } catch (Throwable t) { }
    }

    /* ============================================================ 手动模式一轮播放（Q6） */

    /**
     * 双击桌宠：**切换播放/暂停**（只在「自动检测播放」关掉时有效）。
     *
     * <p>用户的原话：「那个滑块开关自动识别播放状态。开启之后呢，就是用户的工程播放动画也跟着播放，
     * 屏蔽掉双击播放或者暂停状态。关闭了之后呢，就是用户手动的双击就可以开始播放或者暂停。」
     *
     * <p>所以这里的语义是 **toggle**，不是以前的"播一轮"：
     * 双击开始 → 一直播；再双击 → 停在当前帧（不是回待机）。这样它才像个播放器。
     */
    private void toggleManualPlay() {
        if (store.autoPlay) return;              /* 跟着工程走的时候，双击整个屏蔽 */
        /* ★ 只切**被双击的这一只**（`u` 在 onTouchEvent 里已经指向它）。
           用户原话：「桌面上四只，我双击其中一只，只有我双击的那只播动画，其他三只是默认状态」。 */
        u.manualPlay = !u.manualPlay;
        int who = 0;
        for (int i = 0; i < unitCount; i++) if (units[i] == u) { who = i; break; }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < unitCount; i++) sb.append(units[i].manualPlay ? "1" : "0");
        android.util.Log.i(Store.TAG, "双击第 " + (who + 1) + " 只 → 手动播放状态 = " + sb);
        freeBeatAt = SystemClock.uptimeMillis(); /* 重新起算积分，别把暂停那段补进去 */
        startLoop();                             /* 确保循环在跑（暂停时循环是停的） */
        invalidateAll();
    }

    /** 把所有只的手动播放状态清掉（切回自动模式 / 换包时）。 */
    public void clearManualPlay() {
        for (int i = 0; i < units.length; i++) units[i].manualPlay = false;
        invalidateAll();
    }

    /* ============================================================ 位置 */

    private void clampPos(Unit un) {
        /* 用**可用区**而不是整屏：竖屏时面板占掉底部/顶部一条，桌宠落到那儿会挡住面板操作。
           横屏不扣（旧行为：桌宠允许浮在展开的面板上，用户已经这么摆过，不能升级后全被挪走）。 */
        int minX = safeL, minY = safeT, maxX = safeR - size, maxY = safeB - size;
        if (safeR - safeL < 8 || safeB - safeT < 8) {
            /* 还没算出可用区（attach 前改大小 / 尺寸回调还没来）：退回整屏；
               连屏幕都不知道就**先别夹** —— 夹到 0 会把桌宠钉到左上角。 */
            if (screenW < 8 || screenH < 8) return;
            minX = 0; minY = 0;
            maxX = screenW - size; maxY = screenH - size;
        }
        if (maxX < minX) maxX = minX;
        if (maxY < minY) maxY = minY;
        if (un.px < minX) un.px = minX;
        if (un.py < minY) un.py = minY;
        if (un.px > maxX) un.px = maxX;
        if (un.py > maxY) un.py = maxY;
    }

    /** 所有只都夹一遍（改大小 / 拿到真实屏幕尺寸之后）。 */
    private void clampPosAll() {
        for (int i = 0; i < unitCount; i++) clampPos(units[i]);
    }

    public void setPos(int x, int y) {
        u.px = x; u.py = y;
        clampPos(u);
        store.posX = u.px;
        store.posY = u.py;
        if (u == units[0]) { /* 第 1 只的 px 已经写进 posX/posY；比例只对它有明确归属 */ }
        syncNormFromUnits();
        invalidatePet();
    }

    /* ============================================================ 桌宠 View */

    private final class PetView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF dst = new RectF();

        PetView(Context c) {
            super(c);
            /* ★ 这三行是"不抢焦点"的核心：不可点、不可聚焦、也不参与触摸模式焦点 */
            setFocusable(false);
            setFocusableInTouchMode(false);
            setClickable(false);
            setLayerType(LAYER_TYPE_NONE, null);   /* 别开硬件层：全屏层会白吃 GPU 内存 */
            paint.setFilterBitmap(true);
        }

        /**
         * 根浮层尺寸变化（旋转 / 分屏 / insets 变化）——**这是热重载的主入口**。
         *
         * <p>为什么用 View 自己的 onSizeChanged 而不是 addOnLayoutChangeListener：
         * View 是 MATCH_PARENT 且是唯一子 View，它的尺寸就等于根浮层尺寸；而监听器要自己
         * 管注册/反注册（换宿主、detach 时漏一个就会一直拿着旧 PetLayer 的引用）。
         * 这里 override 一个回调，生命周期天然跟着 View 走，没有泄漏面。
         */
        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            onViewSizeChanged(w, h);
        }

        /**
         * 画**所有**桌宠。
         *
         * <p>★ 位图挂在每只自己的 {@link Unit#bmp} 上，这个 View 不持有"当前图"——
         * 一帧里要把 1~8 只都画出来，谁在第几格由 Unit 说了算。
         * 也正因为是全屏一个 View，{@code invalidate()} 等于整屏重绘，
         * 所以换图时**不**在这里刷，统一由 tick 末尾 {@link #flushDirty()} 按合并脏区刷一次。
         */
        @Override protected void onDraw(Canvas canvas) {
            /* ★ 重排未落地：不画。否则会用"旧屏幕坐标"画在"新尺寸的画布"上 —— 那一帧就是错位。
               系统可能因为别的原因（透明度、父容器重绘）单独触发 onDraw，所以这道闸不能只放在 tick 里。 */
            if (pendingRelayout) return;
            /* ★ Q7：淡入淡出就乘在这里。fadeA 是 tick 按时间算出来的，
               不走任何 Animator（坑66：会饿死，动画完全不跑）。
               多只的时候它是**整层**共用的一个系数（换包时一起淡出淡入才不割裂）。 */
            int layerA = (int) (fadeA * 255);
            if (layerA <= 0) return;
            float half = size / 2f;
            /* 按数组顺序画 → 后加的那只盖在前面的上面（跟"新加的摆在右边"一致） */
            for (int i = 0; i < unitCount; i++) {
                Unit un = units[i];
                Bitmap b = un.bmp;
                if (b == null || b.isRecycled()) continue;
                int a = (int) (un.outAlpha * fadeA * 255);
                if (a <= 0) continue;
                float cx = un.px + half + un.outDx;
                float cy = un.py + half + un.outDy;
                /* ★ 保宽高比：在 size×size 的方框里等比适配（contain）并居中。
                   以前这里恒用正方形 dst → 非正方形的帧图会被拉成方块：用户 2026-11-03 报
                   「整个桌宠被压扁了」就是这个。新的 Fruity Dance 素材是 220×256（不是正方形），
                   一拉就明显变形。旧素材恰好是正方形，所以这个 bug 一直没暴露。 */
                float dw = half, dh = half;
                int bw = b.getWidth(), bh = b.getHeight();
                if (bw > 0 && bh > 0) {
                    float k = Math.min(size / (float) bw, size / (float) bh);
                    dw = bw * k * 0.5f;
                    dh = bh * k * 0.5f;
                }
                dst.set(cx - dw, cy - dh, cx + dw, cy + dh);
                paint.setAlpha(a > 255 ? 255 : a);
                float sc = un.outScale * un.bounceScale;
                canvas.save();
                if (un.outRot != 0 || sc != 1f) {
                    canvas.rotate(un.outRot, cx, cy);
                    canvas.scale(sc, sc, cx, cy);
                }
                canvas.drawBitmap(b, null, dst, paint);
                canvas.restore();
            }
        }

        /* ---------------------------------------------------------- 触摸 */

        /**
         * 点到哪一只？
         *
         * <p>从后往前找 —— 后加的盖着先加的，点到的应该是看得见的那一只。
         * 找不到返回 null，事件原样让给下面（面板 / FLM）。
         */
        private Unit hitUnit(float x, float y) {
            for (int i = unitCount - 1; i >= 0; i--) {
                Unit un = units[i];
                if (x >= un.px - 8 && x <= un.px + size + 8
                        && y >= un.py - 8 && y <= un.py + size + 8) return un;
            }
            return null;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int act0 = e.getActionMasked();
            /* 转屏取消拖动后的那一次 UP/CANCEL：吃掉，别漏给下面（见 swallowNextUp 注释） */
            if (swallowNextUp && (act0 == MotionEvent.ACTION_UP || act0 == MotionEvent.ACTION_CANCEL)) {
                swallowNextUp = false;
                return true;
            }
            switch (act0) {
                case MotionEvent.ACTION_DOWN: {
                    Unit hit = hitUnit(e.getX(), e.getY());
                    if (hit == null) return false;                   /* 让给下面（面板/FLM） */
                    u = hit;
                    touchUnit = hit;
                    u.dragging = true;
                    u.moved = false;
                    u.dragT0 = SystemClock.uptimeMillis();             /* 拖动替换帧从第 0 张开始 */
                    u.downRawX = e.getRawX();
                    u.downRawY = e.getRawY();
                    u.dragBaseX = u.px;
                    u.dragBaseY = u.py;
                    /* 拖久了会挣脱（旧彩蛋：dragSec 秒，默认 6 秒） */
                    ui.removeCallbacks(holdEscape);
                    double sec = pack != null && pack.escapeDragSec > 0 ? pack.escapeDragSec : 6;
                    ui.postDelayed(holdEscape, (long) (sec * 1000));
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (touchUnit == null || !touchUnit.dragging) return false;
                    u = touchUnit;
                    float dx = e.getRawX() - u.downRawX;
                    float dy = e.getRawY() - u.downRawY;
                    if (Math.abs(dx) > 6 || Math.abs(dy) > 6) u.moved = true;
                    int oldX = u.px, oldY = u.py;
                    u.px = u.dragBaseX + (int) dx;
                    u.py = u.dragBaseY + (int) dy;
                    clampPos(u);
                    /* 位置变了要立刻刷（tick 不一定马上轮到），而且要用"旧位置 ∪ 新位置" */
                    if (u.px != oldX || u.py != oldY) {
                        invalidateBox(Math.min(u.px, oldX) - 8, Math.min(u.py, oldY) - 8,
                                Math.max(u.px, oldX) + size + 8, Math.max(u.py, oldY) + size + 8);
                        flushDirty();
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    if (touchUnit == null) return false;
                    u = touchUnit;
                    u.dragging = false;
                    ui.removeCallbacks(holdEscape);
                    if (u.moved) {
                        savePos();
                        store.saveSettings();
                        invalidatePet();
                        flushDirty();
                    } else {
                        /* 轻点：**只有手动模式**才把"两下"当双击（播一轮）。
                           自动模式里双击什么也不做 —— 用户实测「自动模式下双击，宠物会
                           突然播几帧又迅速停」，那个观感比没反应还糟。
                           但自动模式下的第二下仍然要弹一下：不然用户会以为点坏了。 */
                        long now = SystemClock.uptimeMillis();
                        boolean dbl = (now - u.lastTapAt <= DOUBLE_TAP_MS);
                        if (dbl && !store.autoPlay) {
                            u.lastTapAt = 0;
                            toggleManualPlay();
                        } else {
                            u.lastTapAt = dbl ? 0 : now;   /* 双击成对消费掉；否则重新计时 */
                            bounce();
                        }
                    }
                    touchUnit = null;
                    return true;
                }
                case MotionEvent.ACTION_CANCEL: {
                    if (touchUnit != null) {
                        u = touchUnit;
                        u.dragging = false;
                        invalidatePet();
                        flushDirty();
                    }
                    touchUnit = null;
                    ui.removeCallbacks(holdEscape);
                    return true;
                }
            }
            return false;
        }
    }

    /** 正在弹跳的那一只（tick 会改 {@link #u}，弹跳链要自己记住目标）。 */
    private Unit bounceUnit;

    private void bounce() {
        ui.removeCallbacks(bounceRunnable);
        bounceUnit = u;
        u.bounceT0 = SystemClock.uptimeMillis();
        ui.post(bounceRunnable);
    }


    /**
     * 点一下的弹跳。**在 tick 循环之外单独一条短链**，但它自己是带时间判定的
     * （220ms 后自己停），不会长驻；也不需要 ValueAnimator（坑66）。
     */
    private final Runnable bounceRunnable = new Runnable() {
        public void run() {
            Unit un = bounceUnit;
            if (view == null || un == null) return;
            long el = SystemClock.uptimeMillis() - un.bounceT0;
            float k;
            if (el < 90) k = 1f + 0.06f * (el / 90f);
            else if (el < 220) k = 1.06f - 0.06f * ((el - 90) / 130f);
            else {
                un.bounceScale = 1f;
                invalidateAll();
                bounceUnit = null;
                return;
            }
            un.bounceScale = k;
            Unit keep = u; u = un;
            invalidatePet();
            flushDirty();
            u = keep;
            ui.postDelayed(this, tickMs);
        }
    };

    /* ============================================================ 重试挂载 */

    private long dbgMissAt;
    private int attachTries;

    private void scheduleAttachRetry() {
        if (attachTries++ > 40) return;
        ui.postDelayed(new Runnable() {
            public void run() {
                if (root == null && store.enabled) attach();
            }
        }, 500);
    }

    /* ============================================================ 小工具 */

    private static int clampI(int v, int a, int b) { return v < a ? a : (v > b ? b : v); }

    public String statusJson() {
        StringBuilder sb = new StringBuilder(900);
        sb.append("{\"attached\":").append(root != null)
          .append(",\"visible\":").append(isVisible())
          .append(",\"pack\":\"").append(pack == null ? "" : pack.id).append('"')
          .append(",\"packName\":\"").append(jesc(pack == null ? "" : pack.name)).append('"')
          .append(",\"frames\":").append(pack == null ? 0 : pack.frameCount())
          .append(",\"playFrames\":").append(pack == null ? 0 : pack.playCount())
          .append(",\"dragFrames\":").append(pack == null ? 0 : pack.dragFrames.length)
          .append(",\"u.curFrame\":").append(u.curFrame)
          .append(",\"size\":").append(size)
          .append(",\"u.px\":").append(u.px).append(",\"u.py\":").append(u.py)
          .append(",\"tickMs\":").append(tickMs)
          .append(",\"mode\":\"").append(store.mode).append('"')
          .append(",\"bpm\":").append(Math.round(bpmNow * 10) / 10.0)
          .append(",\"playing\":").append(playing)
          .append(",\"oneShot\":").append(units[0].manualPlay ? 1 : 0)
          .append(",\"fade\":").append(Math.round(fadeA * 100) / 100.0)
          .append(",\"expr\":").append(expr != null)
          .append(",\"decodeDim\":").append(decodeDim)
          .append(",\"cached\":").append(cache == null ? 0 : cache.size())
          .append(",\"cacheCap\":").append(cache == null ? 0 : cache.capacity())
          .append(",\"u.escaping\":").append(u.escaping);

        /* ---- 横竖屏热重载的排查字段（验收就照这几个键看） ---- */
        sb.append(",\"orientation\":\"").append(portrait ? "portrait" : "landscape").append('"')
          .append(",\"screenW\":").append(screenW)
          .append(",\"screenH\":").append(screenH)
          .append(",\"layoutW\":").append(layoutW)
          .append(",\"layoutH\":").append(layoutH)
          .append(",\"density\":").append(Math.round(density * 1000) / 1000.0)
          .append(",\"sizeDp\":").append(Math.round(sizeDp * 10) / 10.0)
          .append(",\"sizeRequested\":").append(requestedSize)
          .append(",\"sizeEffective\":").append(size)
          .append(",\"phase\":").append(Math.round(localPhase * 1000) / 1000.0)
          .append(",\"phaseBias\":").append(Math.round(phaseBias * 1000) / 1000.0)
          .append(",\"safeRect\":[").append(safeL).append(',').append(safeT).append(',')
          .append(safeR).append(',').append(safeB).append(']')
          .append(",\"relayout\":{\"pending\":").append(pendingRelayout)
          .append(",\"count\":").append(relayoutCount)
          .append(",\"reason\":\"").append(jesc(lastRelayoutReason)).append('"')
          .append(",\"pendingReason\":\"").append(jesc(lastPendingReason)).append('"')
          .append(",\"at\":").append(lastRelayoutAt)
          .append(",\"sinceMs\":").append(pendingRelayout ? (SystemClock.uptimeMillis() - pendingSince) : 0)
          .append('}');
        sb.append(",\"panel\":{");
        boolean pOpen = false, pVert = false, pFirst = false;
        int pSpan = 0;
        boolean pOk = false;
        try {
            /* 先在 try 里把值都取出来再拼：中途抛异常时不能留下 "open": 这种半截键
               （那会让整个 statusJson 变成非法 JSON，pet.state 直接解析失败）。 */
            pOpen = FlmPanel.isOpen();
            pVert = hostPanelVertical();
            pFirst = hostPanelFirst();
            pSpan = hostPanelSpanPx();
            pOk = true;
        } catch (Throwable t) {
            pOk = false;
        }
        if (pOk) {
            sb.append("\"open\":").append(pOpen)
              .append(",\"verticalAxis\":").append(pVert)
              .append(",\"firstSide\":").append(pFirst)
              .append(",\"span\":").append(pSpan);
        } else {
            sb.append("\"err\":true");
        }
        sb.append('}');
        /* 每只的坐标/尺寸/是否在拖：8 只时验收要能一眼看出是谁跑位 */
        sb.append(",\"units\":[");
        for (int i = 0; i < unitCount; i++) {
            Unit un = units[i];
            if (i > 0) sb.append(',');
            sb.append("{\"i\":").append(i)
              .append(",\"x\":").append(un.px).append(",\"y\":").append(un.py)
              .append(",\"size\":").append(size)
              .append(",\"drag\":").append(un.dragging)
              .append(",\"frame\":").append(un.curFrame)
              .append(",\"norm\":[");
            sb.append(Math.round(store.normX[i] * 1000) / 1000f).append(',');
            sb.append(Math.round(store.normY[i] * 1000) / 1000f).append("]}");
        }
        sb.append(']');
        try { sb.append(",\"transport\":").append(Transport.json()); } catch (Throwable t) { }
        return sb.append('}').toString();
    }

    /** JSON 字符串转义（我们自己的 reason/包名里可能有反斜杠/引号）。 */
    private static String jesc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("\\r");
            else if (c < 0x20) b.append(' ');
            else b.append(c);
        }
        return b.toString();
    }
}
