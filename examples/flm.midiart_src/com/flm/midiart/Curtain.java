package com.flm.midiart;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.SurfaceTexture;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.TextureView;

/**
 * 导入遮罩：压暗 FLM，播一条会变色的警戒条纹，画真实进度。
 *
 * <h3>为什么自己画而不用宿主控件</h3>
 * 三条硬要求把它逼到自绘：
 * <ol>
 *   <li><b>一帧都不能抖</b>。宿主的 animate() 是 ValueAnimator + 每帧 invalidate，
 *       而这里同时还在写音符（引擎线程忙）。所以 {@link #onDraw} 里**一行分配都不许有**：
 *       Paint / RectF / 字符串全部字段缓存，条纹用旋转坐标画矩形（不建 Path）。</li>
 *   <li><b>必须吃掉所有输入</b>。{@code overlayShowFull} 给的宿主是全屏 FrameLayout，
 *       这一层 clickable + {@link #dispatchKeyEvent} 拦 BACK，导入期间点不到下面的面板。</li>
 *   <li><b>配色要能一眼分出"在干 / 成了 / 黄了"</b>。工作中是黄黑⇄红白来回推的斜纹
 *       （和工地警戒条一个意思），成功转绿，失败整块转红并给出「重试」。</li>
 * </ol>
 *
 * <h3>帧驱动：独立渲染线程，不跟导入抢主线程</h3>
 * ★ 原来是 {@code View} + {@code Choreographer}，一切都在主线程画。
 * 但导入时**主线程是被占着的**：探针在引擎里建通道、写几百个音符，
 * FLM 自己的轨道视图还要重新布局重绘 —— 那时主线程的每一帧都是挤出来的，
 * 遮罩再轻也会跟着掉帧，看起来就是"进度条一卡一卡"。
 *
 * <p>改成 {@link TextureView} + 自己的渲染线程（{@code lockCanvas/unlockCanvasAndPost}）：
 * 主线程再忙，遮罩这一层照样按自己的节奏走。代价是软件画布（CPU 绘制），
 * 所以条纹也从"每帧几百次 drawRect"改成了 BitmapShader 平铺（见 {@link #strip}）。
 *
 * <p>触摸/焦点/BACK 仍然走主线程（{@link #onTouchEvent}），这是对的 ——
 * 它们本来就是事件线程的事，和绘制分家互不影响。
 */
final class Curtain extends TextureView implements TextureView.SurfaceTextureListener {

    static final int WORK = 0;
    static final int DONE = 1;
    static final int FAIL = 2;

    private final float d;                  /* dp → px */
    private final Paint pDim = new Paint();
    private final Paint pCard = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStripeA = new Paint();
    private final Paint pStripeB = new Paint();
    /* 条纹贴图 + 平铺矩阵（渲染线程独占，见 strip()） */
    private final android.graphics.Matrix shM = new android.graphics.Matrix();
    private android.graphics.BitmapShader shWorkA, shWorkB, shDone, shFail;
    private float tileBand = -1f;
    private int nullLog;
    private final Paint pTitle = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** 紧凑档的小号标题（FLM 区被面板挤窄时用）。 */
    private final Paint pTitleS = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pSub = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBarBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBtn = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBtnTx = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rCard = new RectF();
    private final RectF rBar = new RectF();
    private final RectF rBtn = new RectF();

    private volatile int phase = WORK;
    private volatile float target = 0f;              /* 目标进度 0..1 */
    private float shown = 0f;               /* 平滑后的进度 */
    private volatile float appear = 0f;     /* 入场 0..1（主线程 fadeOut 会读它打日志） */
    /* ★★ 2026-11-06：appear 改成**绝对时间**推进，不再按帧间隔累加。
       原因（用户口径）：「确保淡入和淡出的动画不会因为进程卡顿」——
       原来是 `appear += dt * 5.0f`，dt 还被 clamp 到 0.05。导入是 CPU 密的
       （拼 JSON + 引擎侧处理），渲染线程一旦被抢占 200ms，进场动画就只走了一半，
       用户看到的是"淡入一顿一顿、比预期慢"。改成记起点时间戳、每帧按
       `(now - appearAt) / appearDurNs` 直接算，掉多少帧都能准点到位。 */
    /* 这四个字段会被**两个线程**碰：主线程在 fadeOut() 里起收场，渲染线程在 stepAppear()
       里每帧读。非 volatile 的话渲染线程可能一直读到旧的 appearAt —— 表现是"淡出点了没反应"
       或者"淡出从头开始重放"。 */
    private volatile long appearAt = 0L;    /* 这一段动画的起点（System.nanoTime） */
    private volatile float appearFrom = 0f; /* 起点 alpha */
    private volatile float appearTo = 1f;   /* 终点 alpha */
    private volatile long appearDurNs = 1L;
    /** 线程还没起来时先挂着，等 loop() 真正开跑那一刻才起算（否则进场会被"提前消耗"完）。 */
    private boolean wantIn = false;
    private float t = 0f;                   /* 动画时间（秒） */
    private Thread renderThread;
    private boolean looping = false;
    /** 正在淡出。淡出期间不再推进进度，只把整块 alpha 压到 0 然后交回调。 */
    private volatile boolean fading = false;
    private Runnable onGone;

    /** 进场 200ms（原来的 5.0/s ≈ 200ms，保持不变）。 */
    private static final long IN_MS = 200L;
    /** 收场 220ms —— 比进场略慢，收得从容（原 3.8/s ≈ 263ms）。 */
    private static final long OUT_MS = 220L;

    private volatile String title = "正在导入";
    /**
     * 跟随面板的字体档位（宿主 {@code flmTypeface()}）。
     *
     * <p>null 表示"用户没把档位调到全部"或者字体文件不可用 —— 那就用系统默认，
     * 和面板本身的行为完全一致（{@code FlmUi.panelTypeface()} 的口径）。
     */
    void setTypeface(Typeface tf) {
        Typeface base = (tf == null) ? Typeface.DEFAULT : tf;
        Typeface bold = (tf == null) ? Typeface.DEFAULT_BOLD : Typeface.create(tf, Typeface.BOLD);
        pTitle.setTypeface(bold);
        pTitleS.setTypeface(bold);
        pSub.setTypeface(base);
        pBtnTx.setTypeface(bold);
        /* 百分比是按上标量出宽度再右对齐的，换了字体就得重量一次 */
        pctW = pSub.measureText(pct);
        recomputeFit();
        invalidate();
    }

    /** 紧凑档用的短标题（FLM 区被面板挤得很窄时，长标题会被裁成中间几个字）。 */
    private volatile String titleShort = "导入中";
    /** 大号标题是否放得下。宋体这类字面宽的字体会放不下 —— 那时自动降级成紧凑档。 */
    private boolean titleFits = true;
    private volatile String sub = "";
    private volatile String pct = "";
    private float pctW = 0f;                /* pct 的实测宽度：onDraw 里量文字会分配，缓存住 */
    private volatile String btnText = "重试";

    private Runnable onRetry;
    private Runnable onDismiss;

    Curtain(Context c) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
        setClickable(true);
        setFocusable(true);
        setFocusableInTouchMode(true);
        /* ★ 绝对不能 setBackgroundColor / setBackground：
           TextureView.setBackgroundDrawable 直接抛 UnsupportedOperationException
           （它没有 View 的背景层，内容全在 SurfaceTexture 里）。 */
        /* 遮罩是半透明的（暗底 72%），必须让合成器按 alpha 混合；
           SurfaceTextureListener 负责"surface 就绪了才起渲染线程"。 */
        setOpaque(false);
        setSurfaceTextureListener(this);

        pDim.setColor(0x00000000);
        pCard.setColor(0xFF16161C);
        pStripeA.setStyle(Paint.Style.FILL);
        pStripeB.setStyle(Paint.Style.FILL);

        pTitle.setColor(0xFFF2F2F5);
        pTitle.setTextSize(21f * d);
        pTitle.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        pTitle.setTextAlign(Paint.Align.CENTER);
        pTitleS.setColor(0xFFF2F2F5);
        pTitleS.setTextSize(15f * d);
        pTitleS.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        pTitleS.setTextAlign(Paint.Align.CENTER);

        pSub.setColor(0xFF9C9CA8);
        pSub.setTextSize(14f * d);
        pSub.setTextAlign(Paint.Align.CENTER);

        pBarBg.setColor(0xFF2A2A33);
        pBar.setColor(0xFFFFC53D);

        pBtn.setColor(0xFF2E2E38);
        pBtnTx.setColor(0xFFF2F2F5);
        pBtnTx.setTextSize(16f * d);
        pBtnTx.setTextAlign(Paint.Align.CENTER);
        pBtnTx.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

        pEdge.setStyle(Paint.Style.STROKE);
        pEdge.setStrokeWidth(1f * d);
        pEdge.setColor(0x22FFFFFF);
    }

    /* ------------------------------------------------------------ 外部接口 */

    /** 换阶段。DONE/FAIL 会把条纹换成常色，不再来回推。 */
    void setPhase(int ph, String t1, String t2) {
        phase = ph;
        if (t1 != null) title = t1;
        if (t2 != null) sub = t2;
        if (ph == DONE) {
            target = 1f;
        }
        invalidate();
    }

    void setProgress(int done, int total) {
        if (total <= 0) return;
        float v = (float) done / (float) total;
        if (v < 0f) v = 0f;
        if (v > 1f) v = 1f;
        target = v;
        String s = (int) (v * 100f) + "%";
        if (!s.equals(pct)) {
            pct = s;
            pctW = pSub.measureText(s);     /* 只有进度真的变了才量一次 */
        }
    }

    void setRetry(Runnable r) {
        onRetry = r;
    }

    /** 失败态下点空白处退出（不然用户被一块红色挡住，只能杀进程）。 */
    void setDismiss(Runnable r) {
        onDismiss = r;
    }

    void start() {
        if (looping) return;
        looping = true;
        /* 拿焦点才能收到 BACK —— 否则用户一按就退出这一页，导入还在后台跑，遮罩却没了。
           ★ 焦点/按键是主线程的事，和绘制线程分开，互不影响。 */
        try { requestFocus(); } catch (Throwable ignored) { }
        /* ★ 不在这里 beginAppear：surface 可能还没就绪，渲染线程要等到
           onSurfaceTextureAvailable 才起。提前起算的话，等线程真跑起来时动画已经走完了，
           用户就看不到淡入（那正是"点了导入、遮罩啪一下出现"的来源）。 */
        wantIn = true;
        if (isAvailable()) ensureThread();
        /* surface 还没就绪就等 onSurfaceTextureAvailable —— 那里会再调一次 */
    }

    void stop() {
        looping = false;
        stopThread();
    }

    /**
     * 淡出后自己收掉。
     *
     * <p>原来是 {@link #stop()} + 直接 removeView —— 遮罩"啪"一下消失，回到 FLM 很突兀。
     * 现在把整块 alpha 从当前值压到 0（约 260ms，比淡入的 200ms 稍慢一点，收得从容），
     * 归零那一刻再回调 {@code afterGone}（在主线程）去摘 View、解锁。
     */
    void fadeOut(Runnable afterGone) {
        if (fading) return;
        onGone = afterGone;
        fading = true;
        android.util.Log.i("FlmMidiArt", "遮罩淡出开始 appear=" + appear);
        wantIn = false;
        beginAppear(0f, OUT_MS);
        if (!looping) {
            /* 线程已经停了（不该发生）：直接把回调挪到主线程，别让遮罩赖着不走 */
            post(afterGone);
            onGone = null;
            fading = false;
        }
    }

    /** 只停线程，不清 {@code looping}（surface 重建时要能自己起来）。 */
    private void stopThread() {
        Thread th = renderThread;
        renderThread = null;
        if (th != null) {
            try {
                th.interrupt();
            } catch (Throwable ignored) {
            }
        }
    }

    private void ensureThread() {
        if (renderThread != null) {
            /* surface 重建（线程还活着）：把挂着的进场接上，否则 wantIn 永远为 true 而
               loop() 不会重跑 —— 表现就是"这次导入没有淡入，遮罩直接出现"。 */
            if (wantIn) {
                wantIn = false;
                beginAppear(1f, IN_MS);
            }
            return;
        }
        Thread th = new Thread(new Runnable() {
            public void run() {
                loop();
            }
        }, "midiart-curtain");
        th.setDaemon(true);
        renderThread = th;
        try {
            th.start();
        } catch (Throwable t) {
            renderThread = null;
            android.util.Log.w("FlmMidiArt", "起不了遮罩渲染线程：" + t);
        }
    }

    /* ------------------------------------------------------------ surface */

    public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        if (looping) ensureThread();
    }

    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { }

    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        stopThread();
        return true;
    }

    public void onSurfaceTextureUpdated(SurfaceTexture st) { }

    /**
     * 被摘出窗口时必须停掉帧回调。
     *
     * <p>★ {@link Choreographer} 的队列**强引用**这个 View（回调对象就是 this），
     * 只 {@code removeView} 不停的话，主线程会永久每帧空转一次 {@link #doFrame}，
     * 而且这个 View、它持有的 Activity、乃至整个插件 ClassLoader 都回收不掉。
     * 正常路径由调用方显式 {@link #stop()}，这里兜住"别人直接把我摘了"的情况。
     */
    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        recomputeFit();
    }

    /**
     * 标题放不放得下。
     *
     * <p>光看区域像素是不够的：「方正小标宋」这类字面比系统雅黑宽一截，同样 21dp
     * 的标题会顶到遮罩两边。所以量一次实际字宽，放不下就降级成紧凑档（小一号 + 短标题）。
     */
    private void recomputeFit() {
        int w = getWidth();
        if (w <= 0) { titleFits = true; return; }
        /* 留 12% 余量：刚好放得下也是"顶到两边"，观感比换小一号字更差 */
        float avail = (w - 40f * d) * 0.88f;
        titleFits = avail > 0 && pTitle.measureText(title) <= avail;
    }

    @Override
    protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    /* ------------------------------------------------------------ 帧 */

    /** 渲染循环：**在自己的线程里**跑，主线程多忙都不影响它。 */
    private void loop() {
        /* ★★ 渲染线程必须比导入线程优先。
           导入那边（pool 线程）拼 JSON、等引擎回包，是 CPU 密任务；两边同为默认优先级时
           调度器可以把遮罩线程压到 30fps 以下，用户看到的就是"动画一顿一顿"。
           DISPLAY(-4) 是"正在合成 UI"级别，BINDER/默认线程抢不过它。 */
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
        } catch (Throwable ignored) {
        }
        if (wantIn) {                      /* 线程真正开跑这一刻才起算进场 */
            wantIn = false;
            beginAppear(1f, IN_MS);
        }
        long lastNs = 0L;
        while (looping && Thread.currentThread() == renderThread) {
            long t0 = System.nanoTime();
            if (lastNs != 0L) {
                float dt = (t0 - lastNs) / 1e9f;
                if (dt > 0.05f) dt = 0.05f;      /* 掉帧时别让条纹跳一大截 */
                advance(dt);
            }
            lastNs = t0;

            Canvas cv = null;
            try {
                cv = lockCanvas();
            } catch (Throwable t) {
                android.util.Log.w("FlmMidiArt", "lockCanvas 抛了：" + t);
            }
            if (cv == null && nullLog < 3) {
                nullLog++;
                android.util.Log.w("FlmMidiArt", "lockCanvas 返回 null（surface 还没就绪？）");
            }
            if (cv != null) {
                try {
                    drawFrame(cv);
                } catch (Throwable ignored) {
                }
                try {
                    unlockCanvasAndPost(cv);
                } catch (Throwable ignored) {
                }
            }
            long spent = (System.nanoTime() - t0) / 1000000L;
            long wait = 16L - spent;
            SystemClock.sleep(wait > 0 ? wait : 1L);
        }
    }

    /** 起一段 alpha 动画（进场 / 收场共用）。只记起点，真正的插值在 {@link #stepAppear()}。 */
    private void beginAppear(float to, long durMs) {
        appearFrom = appear;
        appearTo = to;
        appearAt = System.nanoTime();
        appearDurNs = Math.max(1L, durMs * 1000000L);
    }

    /** 按绝对时间把 appear 推到当前这一帧该在的位置。 */
    private void stepAppear() {
        long ref = appearAt;
        if (ref == 0L) return;
        float p = (System.nanoTime() - ref) / (float) appearDurNs;
        if (p < 0f) p = 0f;
        if (p > 1f) p = 1f;
        appear = appearFrom + (appearTo - appearFrom) * p;
    }

    private void advance(float dt) {
        stepAppear();
        if (fading) {
            /* 淡出：整块压到透明，别的都别动（进度、条纹保持"完成"那一刻的样子） */
            if (appear <= 0.002f) {
                appear = 0f;
                fading = false;
                looping = false;               /* 这一帧画完循环就退出 */
                android.util.Log.i("FlmMidiArt", "遮罩淡出结束");
                final Runnable r = onGone;
                onGone = null;
                if (r != null) post(r);        /* 渲染线程 → 主线程 */
            }
            return;
        }
        t += dt;
        /* 进度条追目标值：追得快一点（12/s），看起来是"跑"而不是"爬" */
        float diff = target - shown;
        if (diff > 0.0005f || diff < -0.0005f) {
            shown += diff * Math.min(1f, dt * 12f);
            if (Math.abs(target - shown) < 0.002f) shown = target;
        }
    }

    /* ------------------------------------------------------------ 画 */

    private void drawFrame(Canvas cv) {
        /* ★ 用 canvas 自己的尺寸，不用 getWidth()：跨线程读 View 的宽高可能读到旧值。 */
        final int w = cv.getWidth(), h = cv.getHeight();
        if (w <= 0 || h <= 0) return;

        /* ★ 本 View 的尺寸**就是 FLM 的可见区**（由 Host.attachToFlm 按宿主的 flmVisibleRect
           摆好）。所以这里所有坐标都是"FLM 区内的相对坐标"，不用管屏幕有多大、面板在哪边。
           面板在另一半屏，和这块矩形不重叠 → 它天然不被压暗、也不被挡住。 */

        /* 0. ★ 必须自己清屏：TextureView 的 lockCanvas **不清**上一帧的内容，
           而我们第一笔是半透明的暗底 —— 不清的话每帧叠 72%，两秒就全黑了。 */
        cv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);

        /* 1. 压暗。入场从全透明推到目标暗度，别"啪"一下黑屏。
           ★ appear 现在是双向的：入场 0→1，收场 1→0（fadeOut）。所以下面所有绘制都要
           乘上它，整块才会一起淡出 —— 只压暗底而条纹不变，看着像"黑幕退了、框还在"。 */
        final int ga = (int) (appear * 255f);
        /* ga==0 就是"全透明"，上面已经 CLEAR 过，这一帧什么都不用画 */
        if (ga <= 0) return;
        int dim = (int) (0.72f * 255f * appear);
        pDim.setColor(dim << 24);
        cv.drawRect(0, 0, w, h, pDim);

        /* 每个画笔的 alpha 每帧重设一次（Paint.setAlpha 是持久的，不重置会一路带着上次的值） */
        pTitle.setAlpha(ga);
        pTitleS.setAlpha(ga);
        pSub.setAlpha(ga);
        pBarBg.setAlpha(ga);
        pBar.setAlpha(ga);
        pBtn.setAlpha(ga);
        pBtnTx.setAlpha(ga);
        pEdge.setAlpha(ga);

        /* 2. 四边警戒带 —— 贴的是 **FLM 区的边**，把整块画面"框"起来 */
        float band = 11f * d;
        strip(cv, 0, 0, w, band, true);
        strip(cv, 0, h - band, w, h, false);
        strip(cv, 0, 0, band, h, true);
        strip(cv, w - band, 0, w, h, false);

        /* 3. 文字：垂直居中略偏上，给下面的进度条留位置。
           ★ 面板可以拖到很宽（横屏最多吃 72% 屏宽），FLM 区只剩一条时标题会被裁成中间几个字。
           这时用紧凑档：小一号字 + 短标题 + 更紧的行距，宁可少说，也别让人看到半截字。 */
        final boolean compact = !titleFits || (w < 220f * d) || (h < 180f * d);
        final float cx = w * 0.5f;
        float ty = h * 0.5f - (compact ? 10f * d : 16f * d);
        cv.drawText(compact ? titleShort : title, cx, ty,
                compact ? pTitleS : pTitle);
        float subDy = compact ? 24f * d : 32f * d;
        if (sub != null && sub.length() > 0) {
            cv.drawText(sub, cx, ty + subDy, pSub);
        }

        /* 4. 进度条 */
        if (phase == WORK || phase == DONE) {
            float bw = Math.min(w * 0.66f, 640f * d);
            float by = ty + (compact ? 46f * d : 64f * d);
            rBar.set(cx - bw * 0.5f, by, cx + bw * 0.5f, by + 8f * d);
            cv.drawRoundRect(rBar, 4f * d, 4f * d, pBarBg);
            float frac = (phase == DONE) ? 1f : shown;
            if (frac > 0.001f) {
                float keepRight = rBar.right;
                rBar.right = rBar.left + rBar.width() * frac;
                /* 条纹色跟着警戒带一起走：进度条和条纹"同一条时间线" */
                pBar.setColor(barColor());
                cv.drawRoundRect(rBar, 4f * d, 4f * d, pBar);
                rBar.right = keepRight;
            }
            if (pct.length() > 0 && phase == WORK) {
                /* 右边缘贴齐进度条：pSub 是 CENTER 对齐，drawText 的 x 是**文字中心**，
                   所以减半个宽度才是"右边对齐"，减一整个会整体左移 40px 左右 */
                cv.drawText(pct, rBar.right - pctW * 0.5f, by + 30f * d, pSub);
            }
        }

        /* 5. 失败：进度条位置换成「重试」 */
        if (phase == FAIL) {
            float bw = Math.min(w * 0.42f, 200f * d);
            float by = ty + (compact ? 46f * d : 64f * d);
            rBtn.set(cx - bw * 0.5f, by, cx + bw * 0.5f, by + 40f * d);
            pBtn.setColor(0xFF4A1E22);
            cv.drawRoundRect(rBtn, 20f * d, 20f * d, pBtn);
            cv.drawText(btnText, cx, by + 27f * d, pBtnTx);
        }
    }

    /**
     * 斜纹带：裁进矩形，再整体转 -30° 画竖条。不用 Path，不产生任何对象。
     *
     * ★ 余量必须给**整个宽度**。上一版只给了 `(b-t0)*2`（十几 dp），一转 30° 就盖不住 ——
     * 条纹只出现在卡片正中一小段，两边是空的。转折坐标系里矩形的覆盖范围要按
     * `宽 × tan30°` 算，所以直接用 pad = 条带宽度最省事且永远够。
     */
    /**
     * 一条警戒带。
     *
     * <p>★ 原来是"旋转画布 + 循环 drawRect"，每条带子几十次、四条加起来两百多次 / 帧。
     * 在 GPU 上无所谓，但搬到 {@link TextureView} 之后是**软件画布**（lockCanvas 拿到的是
     * CPU canvas），两百多次填充立刻就成了渲染线程的瓶颈。
     *
     * <p>现在改成 {@link BitmapShader} 平铺：预渲染两张只有两个色块的小 Bitmap
     * （1 格黄 + 1 格黑 / 1 格红 + 1 格白），用 {@code REPEAT} 平铺 + 一个旋转平移矩阵，
     * **每条带子 1~2 次 drawRect** 就画完。走动靠更新矩阵的平移量，不重建任何东西。
     *
     * <p>黄黑 ⇄ 红白的来回推，用两层 **alpha 交叉**实现：底层画黄黑（不透明），
     * 上层画红白、alpha = k。因为底层不透明，混合结果就是 k 的线性插值 ——
     * 和原来逐像素 blend 出来的颜色完全一致，但不用每帧改颜色。
     */
    private void strip(Canvas cv, float l, float t0, float r, float b, boolean topEdge) {
        final float band = 13f * d;
        buildTiles(band);

        cv.save();
        cv.clipRect(l, t0, r, b);              /* 未旋转时设的裁切 = 屏幕上的轴对齐矩形 */

        /* 旋转 -30° 之后要盖满整个裁切区，横向得往外扩这么多 */
        final float pad = (r - l) + (b - t0);
        shM.reset();
        shM.postRotate(-30f);
        /* 走动：一个周期走过 2 个格子。DONE/FAIL 时静态（事情已经结束了，别再晃） */
        final float travel = (phase == WORK) ? (t % 1f) * band * 2f : 0f;
        shM.postTranslate(travel, 0f);
        shWorkA.setLocalMatrix(shM);
        shWorkB.setLocalMatrix(shM);
        shDone.setLocalMatrix(shM);
        shFail.setLocalMatrix(shM);

        /* 上/下带是横长条，左右带是竖长条：扩边量按"另一条边"算更省 */
        final float x0 = l - pad, y0 = t0 - pad, x1 = r + pad, y1 = b + pad;

        /* 条纹本身也跟着淡出（appear 归零时整块消失） */
        final int sa = (int) (appear * 255f);
        if (phase == DONE) {
            pStripeA.setShader(shDone);
            pStripeA.setAlpha(sa);
            cv.drawRect(x0, y0, x1, y1, pStripeA);
        } else if (phase == FAIL) {
            pStripeA.setShader(shFail);
            pStripeA.setAlpha(sa);
            cv.drawRect(x0, y0, x1, y1, pStripeA);
        } else {
            /* 黄黑打底 + 红白按 k 叠上去 = 和原来一样的逐像素插值 */
            float k = 0.5f + 0.5f * (float) Math.sin(t * 3.927f);
            pStripeA.setShader(shWorkA);
            pStripeA.setAlpha(sa);
            cv.drawRect(x0, y0, x1, y1, pStripeA);
            int a = (int) (k * sa);
            if (a > 0) {
                pStripeB.setShader(shWorkB);
                pStripeB.setAlpha(a);
                cv.drawRect(x0, y0, x1, y1, pStripeB);
            }
        }
        cv.restore();

        if (topEdge) {
            pEdge.setColor(0x33FFFFFF);
            cv.drawRect(l, b, r, b + 1f, pEdge);
        }
    }

    /** 预渲染条纹贴图。只在 dp 密度变了（几乎不会）时重建，之后一直是零分配。 */
    private void buildTiles(float band) {
        if (shWorkA != null && tileBand == band) return;
        tileBand = band;
        int bw = Math.max(2, Math.round(band * 2f));
        shWorkA = shaderOf(0xFFE8B21C, 0xFF141418, bw);
        shWorkB = shaderOf(0xFFD93A2B, 0xFFFFFFFF, bw);
        shDone = shaderOf(0xFF1F7A46, 0xFFEAF7EF, bw);
        shFail = shaderOf(0xFFB3261E, 0xFFFFFFFF, bw);
    }

    private static android.graphics.BitmapShader shaderOf(int c0, int c1, int bw) {
        android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(
                bw, 2, android.graphics.Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        Paint p = new Paint();
        p.setColor(c0);
        c.drawRect(0, 0, bw * 0.5f, 2, p);
        p.setColor(c1);
        c.drawRect(bw * 0.5f, 0, bw, 2, p);
        android.graphics.BitmapShader sh = new android.graphics.BitmapShader(
                bm, android.graphics.Shader.TileMode.REPEAT,
                android.graphics.Shader.TileMode.REPEAT);
        return sh;
    }

    private int barColor() {
        if (phase == DONE) return 0xFF2FA35C;
        if (phase == FAIL) return 0xFFD93A2B;
        float k = 0.5f + 0.5f * (float) Math.sin(t * 3.927f);
        return blend(0xFFFFC53D, 0xFFE4573F, k);
    }

    /** 两色线性插值（ARGB）。 */
    private static int blend(int a, int b, float k) {
        if (k < 0f) k = 0f;
        if (k > 1f) k = 1f;
        int aa = (a >>> 24) & 0xFF, ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        int ba = (b >>> 24) & 0xFF, br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        int ra = (int) (aa + (ba - aa) * k);
        int rr = (int) (ar + (br - ar) * k);
        int rg = (int) (ag + (bg - ag) * k);
        int rb = (int) (ab + (bb - ab) * k);
        return (ra << 24) | (rr << 16) | (rg << 8) | rb;
    }

    /* ------------------------------------------------------------ 输入 */

    /** 吃掉一切触摸，导入期间点不到下面的面板。 */
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_UP) {
            if (phase == FAIL && rBtn.contains(e.getX(), e.getY())) {
                if (onRetry != null) onRetry.run();
            } else if (phase != WORK && onDismiss != null) {
                /* DONE / FAIL 点空白处都能退 —— 自动关闭万一没生效，也不能把用户永久挡住。
                   WORK 期间点什么都不消失：那时候引擎正在写音符，退出只会让人以为失败了。 */
                onDismiss.run();
            }
        }
        return true;
    }

    /** 拦 BACK：遮罩在的时候退不出去（不然用户一按就跑到别的页面，导入还在后台跑）。 */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) return true;
        return super.dispatchKeyEvent(e);
    }
}
