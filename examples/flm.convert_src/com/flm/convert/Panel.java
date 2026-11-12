package com.flm.convert;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.imageline.FLM.FlmPanel;
import com.imageline.FLM.FlmTheme;
import com.imageline.FLM.FlmUi;

import java.io.File;
import java.util.ArrayList;

/**
 * 转换面板 —— 移植自汉化版 4.0.0 的 `PetConvertPanel`（455 行）。
 *
 * <h3>它是「面板里的一页」，不是弹窗</h3>
 * 旧版把它画成「半透明黑遮罩 + 一张 0.92 屏宽 × 0.80 屏高的浮卡」，于是面板窄的时候
 * 那张卡会顶到面板外面被裁掉，用户看到的就是「一个全屏弹窗」。现在：
 * <ul>
 *   <li>根视图铺满宿主给的那块区域（{@link FlmPanel#overlayShow} 把 host 挂在 sPanel 里，
 *       所以面板多宽它就多宽），**不画遮罩、不摆浮卡**；底色直接用宿主给 host 刷的那个主题色，
 *       自己不再刷一层（少一层 overdraw）；</li>
 *   <li>顶部一条自绘返回箭头 + 标题；</li>
 *   <li>入场/退场都交给宿主（抽屉推入 / 抽屉滑出），不再自己 {@code removeView} 硬消失
 *       —— 「UI 不能立即消失，必须做淡出」。</li>
 * </ul>
 *
 * <h3>为什么不许在本面板里弹宿主抽屉（2026-11-04 审查 S1）</h3>
 * {@code FlmSheet.input/form} 内部固定走 {@link FlmPanel#overlayShowModal}，而它的第一句就是
 * {@code overlayHide()} —— 会把**本面板自己那个宿主**摘掉。摘完 {@code sOpen} 还指着这个
 * 死面板，之后 {@link #show} 只会把文件并进去、再也不 {@code overlayShow}，
 * 于是「转换面板」永久打不开（直到插件被卸载或 FLM 重启）。
 * 所以「新建文件夹」做成**面板内联的输入行**，一个宿主抽屉都不碰。
 *
 * <h3>宿主随时会摘掉我们这块 View（审查 S1 的根，2026-11-04 第二次复核）</h3>
 * 收起面板 / 切页 / 换主题·改界面大小·导入字体（都走 {@code buildShell} 的
 * {@code removeView(sPanel)}）/ 任何 {@code overlayShow} / {@code overlayShowFull} ——
 * 这 5 条路都不通知插件。所以 {@code sOpen} 非 null **不等于**面板还活着：
 * 必须存 {@code overlayShow()} 的返回值，用 {@code host.getParent() != null} 验活，
 * 僵尸就丢掉重建。光堵 {@code FlmSheet} 那一个调用点是不够的。
 *
 * <h3>动画先播，后填内容</h3>
 * {@link #build()} 只建十几个固定控件就立刻 {@code overlayShow()}（抽屉动画这时就起来了），
 * 两条胶囊栏（含目录扫盘）和文件列表都排到后面：目录在**后台线程**扫，列表按帧分批补。
 */
final class Panel {

    /** 一屏最多画多少行：再多就只计数不建 View（性能审查 P2：200 行 ≈ 90–240 ms 主线程）。 */
    private static final int MAX_ROWS = 200;

    /** 列表每帧补多少行。40 行 ≈ 4–6 ms，够小，动画不掉帧。 */
    private static final int CHUNK = 40;

    /** 「+ 新建文件夹」这个假项用的键（真的目录键都是绝对路径）。 */
    private static final String KEY_NEW = "\u0001new";

    private static Panel sOpen;

    /** 有没有转换在跑（自检要问它，别去撞那把全局锁）。 */
    static boolean isRunning() {
        Panel p = sOpen;
        return p != null && p.alive() && p.running;
    }

    /** 插件被卸载/停用时调用：让当前这批转完就收手（ffmpeg 中途打断不了，如实说）。 */
    static void requestStop() {
        Panel p = sOpen;
        if (p != null) p.stopAfterCurrent = true;
    }

    private final Activity act;
    private final ArrayList<Job> jobs = new ArrayList<Job>();
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());

    /**
     * {@code overlayShow()} 返回的宿主。
     *
     * <p><b>为什么非要存它</b>：宿主有 5 条路会**无声**摘掉我们这块 View ——
     * 收起面板（{@code hide()}）、切页（{@code switchPage}）、换壳重建（换主题 / 改界面大小 /
     * 导入字体都走 {@code buildShell} 的 removeView(sPanel)）、任何 {@code overlayShow}、
     * {@code overlayShowFull}。摘完 View 还在、jobs 还在、{@code sOpen} 还指着它，
     * 但它已经不在任何窗口里 —— 用户再选文件就"什么都不出现"，而且是**永久**的。
     */
    private FrameLayout host;
    private FrameLayout root;
    private LinearLayout page;
    private LinearLayout listHost;
    private TextView statusView;
    private Spin spin;
    private TextView startBtn;
    private TextView stopBtn;
    private Bar barFmt;
    private Bar barDir;

    /* 内联「新建文件夹」行（GONE，点 + 新建 才展开） */
    private LinearLayout newDirBox;
    private EditText newDirInput;
    private TextView newDirOk;

    private String fmt;
    private final Eng eng;

    /** 目录扫描代际（晚到的旧结果直接丢）。 */
    private int dirGen;

    private volatile boolean running;
    private volatile boolean stopAfterCurrent;
    private boolean closed;

    /* 主题色（拿不到面板调色板时用深色兜底） */
    private int cPanel = 0xFF17171C, cText = 0xFFEDEDED, cDim = 0xFF9A9AA0,
            cFaint = 0xFF6E6E76, cAccent = 0xFFE2A63A, cNavLine = 0x1FFFFFFF;

    /** 状态色：每次改主题重算一次（ensureContrast 要迭代，200 行 × 每行都算太浪费）。 */
    private int cOk, cErr;

    /** 面板字体：**实例字段**（换字体档后面板会重建，静态缓存会让新面板继续用旧字体）。 */
    private Typeface tf;
    private boolean tfTried;

    private Panel(Activity a, String fmt, Eng eng) {
        this.act = a;
        this.fmt = Fmt.norm(fmt);
        this.eng = eng;
    }

    /* ================================================================== 入口 */

    /**
     * 开面板。**没有前置插件 flm.codec 就直接不开**（用户口径 2026-11-04：
     * 「如果没有安装前置，整个文件转换面板不会显示。提示没有装前置」）。
     */
    static void show(Activity act, ArrayList<File> files, Eng eng) {
        if (act == null || files == null || files.isEmpty()) return;
        if (!Codec.installed()) {
            toast("缺少转码引擎 flm.codec");
            return;
        }
        /* ★ 复用旧面板的前提是**它还在界面上**。sOpen 非 null 不等于活着（见 host 字段的注释）。 */
        if (sOpen != null) {
            if (sOpen.alive()) {
                sOpen.addFiles(files);
                return;
            }
            sOpen = null;              /* 僵尸：宿主早被摘了，丢掉重建 */
        }
        Panel p = new Panel(act, Store.fmt, eng);
        for (int i = 0; i < files.size(); i++) p.jobs.add(new Job(files.get(i)));
        try {
            p.build();
        } catch (Throwable t) {
            Logx.e("面板建不起来", t);
            return;
        }
        sOpen = p;
    }

    /**
     * 面板**真的还在界面上**吗。
     *
     * <p>僵尸面板不算"开着"：否则 {@code set.outdir} / {@code pick.audio} 会被永久拒绝，
     * 而用户眼前什么都没有。
     */
    static boolean isOpen() {
        Panel p = sOpen;
        return p != null && p.alive();
    }

    /**
     * 宿主还挂在这个窗口里吗。
     *
     * <p>判据只用「有没有父节点」：宿主摘 View 走 {@code removeView}，一摘 {@code getParent()}
     * 立刻变 null；而**退场动画期间**宿主还在树上（宿主是先动画、后 removeView），
     * 所以这里不会把"正在滑出的自己"误判成僵尸。
     */
    private boolean alive() {
        FrameLayout h = host;
        if (h == null) return false;
        try {
            return h.getParent() != null;
        } catch (Throwable t) {
            return false;
        }
    }

    static void closeIfOpen() {
        Panel p = sOpen;
        if (p != null && !p.running) p.dismiss();
    }

    private void addFiles(ArrayList<File> files) {
        /* ★ H3：转换线程持有的是 jobs 的快照，但这里改的是同一个 ArrayList —— 正在跑的时候
           往里加会被 worker 的迭代器逮到（并发修改），线程直接死，finish() 不执行，
           面板就永远"运行中"且关不掉。所以跑着就拒绝，让它转完再选。 */
        if (running) {
            toast("转换进行中，完成后可添加文件");
            return;
        }
        for (int i = 0; i < files.size(); i++) jobs.add(new Job(files.get(i)));
        fillListFrom(0, true);
        refreshAll();
    }

    /* ================================================================== 建界面 */

    /** 面板里的尺寸一律这样算：先乘 uiScale（和 {@code FlmUi.pm()} 同一套），再乘 density。 */
    private static int dp(float v) {
        try {
            return FlmUi.dpI(v * FlmUi.scale());
        } catch (Throwable t) {
            return Math.round(v * 3.5f);
        }
    }

    private void build() {
        palette();

        /* 根 = 面板内的整块区域。**不画遮罩、不摆浮卡、也不自己刷底色** ——
           overlayShow() 已经给 host 刷了 C.panel，再刷一层就是白白的 overdraw。
           于是它看起来就是"翻到了面板里的下一页"，宽度天然等于面板宽。 */
        root = new FrameLayout(act);
        root.setClickable(true);              /* 吃掉触摸，别漏到下面那一页 */

        page = new LinearLayout(act);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(14), dp(10), dp(14), dp(12));
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));

        /* ---- 标题栏（最窄面板下标题也不会被挤成 0 宽：ellipsize + 计数不在这里） ---- */
        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        /* 返回箭头**自己画**，不打 '‹' 字形 —— 宿主口径同此（FlmHandle.java:19：
           「箭头：自己画，不是打一个 '‹' 字形进去」）。面板自定义字体没有箭头，
           而系统字体的箭头和小字号中文混排时粗细对不上。 */
        Arrow back = new Arrow(act, cText);
        FlmUi.attachRipple(back);
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                onCloseClick();
            }
        });
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(34), dp(40));
        backLp.rightMargin = dp(4);
        head.addView(back, backLp);

        TextView title = FlmUi.tv("转换队列", 15, cText, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        page.addView(head, new LinearLayout.LayoutParams(-1, -2));

        /* ---- 一根发丝线，和面板其它分区一致 ---- */
        View line = new View(act);
        line.setBackgroundColor(cNavLine);
        LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(1)));
        lineLp.topMargin = dp(8);
        page.addView(line, lineLp);

        /* ---- 两根横栏（内容等动画起来之后再填，见 fillBars） ---- */
        page.addView(caption("输出格式"), blockLp(10));
        barFmt = new Bar(act, paletteOr());
        barFmt.set(new String[0], new String[0], null, -1, null);
        page.addView(barFmt.view(), blockLp(2));

        page.addView(caption("输出目录"), blockLp(8));
        barDir = new Bar(act, paletteOr());
        barDir.set(new String[0], new String[0], null, -1, null);
        page.addView(barDir.view(), blockLp(2));

        /* ---- 内联「新建文件夹」行（默认 GONE；**不弹宿主抽屉**，见类注释 S1） ---- */
        newDirBox = new LinearLayout(act);
        newDirBox.setOrientation(LinearLayout.HORIZONTAL);
        newDirBox.setGravity(Gravity.CENTER_VERTICAL);
        newDirBox.setVisibility(View.GONE);

        newDirInput = new EditText(act);
        newDirInput.setSingleLine(true);
        newDirInput.setHint("目录名");
        newDirInput.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, FlmUi.spOf(12));
        newDirInput.setTextColor(cText);
        newDirInput.setHintTextColor(cFaint);
        newDirInput.setInputType(InputType.TYPE_CLASS_TEXT);
        newDirInput.setPadding(dp(8), 0, dp(8), 0);
        newDirInput.setBackground(FlmUi.rounded(0x14FFFFFF, 8, 1, cNavLine));
        if (tf != null) newDirInput.setTypeface(tf);
        newDirBox.addView(newDirInput, new LinearLayout.LayoutParams(0, dp(38), 1f));

        newDirOk = miniBtn("创建", true);
        newDirOk.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                commitNewDir();
            }
        });
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(-2, dp(38));
        okLp.leftMargin = dp(6);
        newDirBox.addView(newDirOk, okLp);

        TextView newDirCancel = miniBtn("取消", false);
        newDirCancel.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                hideNewDir();
            }
        });
        LinearLayout.LayoutParams ccLp = new LinearLayout.LayoutParams(-2, dp(38));
        ccLp.leftMargin = dp(6);
        newDirBox.addView(newDirCancel, ccLp);

        page.addView(newDirBox, blockLp(6));

        /* ---- 列表 ---- */
        ScrollView sv = new ScrollView(act);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setClipToPadding(false);
        listHost = new LinearLayout(act);
        listHost.setOrientation(LinearLayout.VERTICAL);
        sv.addView(listHost, new ScrollView.LayoutParams(-1, -2));
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(-1, 0, 1f);
        svLp.topMargin = dp(10);
        page.addView(sv, svLp);

        /* ---- 状态行（自绘转圈 + 一行字） ---- */
        LinearLayout statusRow = new LinearLayout(act);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        spin = new Spin(act, cAccent, dp(16));
        spin.setVisibility(View.GONE);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(dp(16), dp(16));
        spLp.rightMargin = dp(6);
        statusRow.addView(spin, spLp);

        statusView = FlmUi.tv("准备就绪", 11, cDim, false);
        statusView.setSingleLine(true);
        statusView.setEllipsize(TextUtils.TruncateAt.END);
        statusRow.addView(statusView, new LinearLayout.LayoutParams(0, -2, 1f));

        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(-1, -2);
        stLp.topMargin = dp(10);
        stLp.bottomMargin = dp(8);
        page.addView(statusRow, stLp);

        /* ---- 底部按钮 ---- */
        LinearLayout footRow = new LinearLayout(act);
        footRow.setOrientation(LinearLayout.HORIZONTAL);

        startBtn = FlmUi.button(footRow, "开始转换", true, 0, 40, new Runnable() {
            public void run() {
                start();
            }
        });
        /* FlmUi.button 给的宽是 -1（纵向布局里=铺满）；这里横排，改成等分 */
        LinearLayout.LayoutParams blp = (LinearLayout.LayoutParams) startBtn.getLayoutParams();
        blp.width = 0;
        blp.weight = 1f;
        startBtn.setLayoutParams(blp);

        stopBtn = FlmUi.button(footRow, "停止", false, 0, 40, new Runnable() {
            public void run() {
                stopAfterCurrent = true;
                stopBtn.setEnabled(false);
                stopBtn.setAlpha(0.5f);
                setStatus("当前文件完成后停止…", false);
            }
        });
        stopBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams slp2 = (LinearLayout.LayoutParams) stopBtn.getLayoutParams();
        slp2.leftMargin = dp(8);
        slp2.weight = 1f;
        slp2.width = 0;
        stopBtn.setLayoutParams(slp2);

        page.addView(footRow, new LinearLayout.LayoutParams(-1, -2));

        /* ★★ 到这里只有十几个控件 —— 立刻挂上去，抽屉入场动画马上开始。内容随后补。 */
        host = FlmPanel.overlayShow(root);
        if (host == null) {
            toast("面板未就绪");
            root = null;
            page = null;
            sOpen = null;
            throw new IllegalStateException("面板未就绪（overlay 不可用）");
        }

        ui.post(new Runnable() {
            public void run() {
                fillBars();
            }
        });
        /* 首批列表用 postOnAnimation：让入场动画的**第一帧**先画出来，再开始建 View */
        postOnAnim(new Runnable() {
            public void run() {
                fillListFrom(0, true);
            }
        });
        refreshAll();
    }

    /** 小标题（「输出格式」「输出目录」）：字距放大一点，和插件页的 label 同一档。 */
    private TextView caption(String s) {
        TextView t = FlmUi.tv(s, 11, cFaint, false);
        try {
            t.setLetterSpacing(0.08f);
        } catch (Throwable ignored) {
        }
        return t;
    }

    private TextView miniBtn(String s, boolean primary) {
        TextView v = FlmUi.tv(s, 12, primary ? 0xFF1B1206 : cAccent, true);
        v.setGravity(Gravity.CENTER);
        int hp = dp(12);
        v.setPadding(hp, 0, hp, 0);
        if (primary) {
            FlmUi.attachRipple(v, cAccent, 8);
        } else {
            FlmUi.attachRipple(v, FlmTheme.withA(cAccent, 0x2E), 8);
        }
        return v;
    }

    private static LinearLayout.LayoutParams blockLp(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(topDp);
        return lp;
    }

    /**
     * 下一个动画帧再执行（不是"下一轮消息队列"）。
     *
     * <p>为什么这样就够：{@code FlmMotion} 的抽屉用的是 {@code ValueAnimator}，它的帧回调
     * 和这里的 {@code postFrameCallback} **同在 CALLBACK_ANIMATION 阶段**，按注册顺序跑
     * （不是"排在所有动画之前"）。我们的回调注册在 {@code overlayShow} 之后，所以那一帧
     * 先跑动画 update、再跑本回调；真正起作用的是回调里的 {@code ui.post(r)} —— 它一定排在
     * **本条帧消息之后**，于是至少一帧（含动画 update）已经画完。
     */
    private void postOnAnim(final Runnable r) {
        try {
            android.view.Choreographer.getInstance().postFrameCallback(
                    new android.view.Choreographer.FrameCallback() {
                        public void doFrame(long t) {
                            ui.post(r);
                        }
                    });
        } catch (Throwable e) {
            ui.post(r);
        }
    }

    /* ------------------------------------------------------------------ 内容填充 */

    private void fillBars() {
        if (root == null) return;
        final Eng e = (eng == null) ? Engines.pick() : eng;

        /* 格式栏：纯内存判断，立刻做 */
        boolean[] can = new boolean[Fmt.KEYS.length];
        int act = 0;
        for (int i = 0; i < Fmt.KEYS.length; i++) {
            can[i] = (e == null) ? "wav".equals(Fmt.KEYS[i]) : e.supports(Fmt.KEYS[i]);
            if (Fmt.KEYS[i].equals(fmt)) act = i;
        }
        if (!can[act]) {
            /* 存的格式现在引擎不支持（前置被停用了？）：落到第一个能用的，别让界面说谎 */
            for (int i = 0; i < can.length; i++) {
                if (can[i]) {
                    fmt = Fmt.KEYS[i];
                    act = i;
                    Store.fmt = fmt;
                    Store.save();
                    break;
                }
            }
        }
        barFmt.set(Fmt.KEYS, Fmt.NAMES, can, act, new Bar.OnPick() {
            public void onPick(int i, String key) {
                onFmt(key);
            }
        });
        barFmt.setLocked(running);

        /* 目录栏：**扫盘一律在后台线程**（mkdirs + listFiles + 每项 isDirectory +
           canonicalPath 是同步 I/O，压在入场动画的第一帧上就是掉帧） */
        reloadDirs(true);
    }

    /** 后台扫一遍 `files/`，算好选中位置再回 UI 建胶囊。 */
    private void reloadDirs(final boolean selectCurrent) {
        if (root == null) return;
        /* ★ 代际闸（照宿主 sDataGen 的写法）：先后两次扫描反序回来时，旧结果不许覆盖新的，
           也不许把 Store.outDir 改回去 —— 否则横栏说的目录和真正写入的目录会不一致。 */
        final int myGen = ++dirGen;
        final File rootDir = Main.filesRoot();
        if (rootDir == null) {
            barDir.set(new String[]{KEY_NEW}, new String[]{"+ 新建"}, null, 0, dirPick());
            return;
        }
        Thread th = new Thread(new Runnable() {
            public void run() {
                final ArrayList<File> ds = Main.listDirs(rootDir);
                final File cur = new File(Store.outDir);
                int at = -1;
                for (int i = 0; i < ds.size(); i++) {
                    if (samePath(ds.get(i), cur)) {
                        at = i;
                        break;
                    }
                }
                /* 目录不在了（用户删了 / 换了设备）：能用就建回来，不能用就落到第一个 */
                final File mk = (at < 0 && Main.checkDirStatic(cur) == null) ? cur : null;
                if (mk != null) {
                    ds.add(0, mk);
                    at = 0;
                }
                final int at0 = at;
                ui.post(new Runnable() {
                    public void run() {
                        if (myGen != dirGen) return;       /* 迟到的旧扫描：丢掉 */
                        if (root == null) return;
                        String fallback = (at0 < 0 && !ds.isEmpty()) ? ds.get(0).getAbsolutePath() : null;
                        if (fallback != null) {
                            Store.outDir = fallback;
                            Store.save();
                        }
                        applyDirs(ds, selectCurrent ? Math.max(0, at0) : barDir.active());
                    }
                });
            }
        }, "flm-convert-dirs");
        th.setPriority(Thread.MIN_PRIORITY);
        th.start();
    }

    /** UI 线程：把目录候选摆成胶囊。`+ 新建` 放**第一位**（否则要滑到最右才找得到）。 */
    private void applyDirs(ArrayList<File> ds, int selected) {
        int n = ds.size();
        String[] keys = new String[n + 1];
        String[] names = new String[n + 1];
        keys[0] = KEY_NEW;
        names[0] = "+ 新建";
        for (int i = 0; i < n; i++) {
            keys[i + 1] = ds.get(i).getAbsolutePath();
            names[i + 1] = ds.get(i).getName();
        }
        int at = selected + 1;             /* 前面插了一格 `+ 新建` */
        if (at < 1 || at > n) at = (n > 0) ? 1 : 0;
        barDir.set(keys, names, null, at, dirPick());
        barDir.setLocked(running);
    }

    private Bar.OnPick dirPick() {
        return new Bar.OnPick() {
            public void onPick(int i, String key) {
                onDir(i, key);
            }
        };
    }

    private void onFmt(String key) {
        if (running) {
            toast("转换进行中，完成后可改格式");
            return;
        }
        Eng e = (eng == null) ? Engines.pick() : eng;
        boolean can = (e == null) ? "wav".equals(key) : e.supports(key);
        if (!can) {
            setStatus("「" + Fmt.name(key) + "」需要 flm.codec", true);
            return;
        }
        fmt = Fmt.norm(key);
        Store.fmt = fmt;              /* 用户的选择，写回设置（下一次打开就是它） */
        Store.save();
        for (int i = 0; i < Fmt.KEYS.length; i++) {
            if (Fmt.KEYS[i].equals(fmt)) {
                barFmt.setActive(i);
                break;
            }
        }
        setStatus(readyText(), false);
    }

    private void onDir(int i, String key) {
        if (running) {
            toast("转换进行中，完成后可改目录");
            return;
        }
        if (KEY_NEW.equals(key)) {
            showNewDir();
            return;
        }
        if (key == null || key.length() == 0) return;
        /* ★ 选中反馈必须**当场**给：Bar 的点击回调只通知、不改色，高亮是这里点亮的。
           （上一版写成 setActive(barDir.active()) —— 传的是它自己的当前值，
           Bar 里 `i == active` 第一句就 return，于是点哪个都不变色，
           横栏高亮和真正写入的目录互相说谎。） */
        barDir.setActive(i);
        final File f = new File(key);
        /* checkDirStatic 会 mkdirs + getCanonicalPath + canWrite，全在 /sdcard 上，可能几十 ms。
           **ui.post 不算"下一帧之后"**（宿主自己在 FlmPanel 3006-3014 写下这条教训：
           Handler.post 是下一轮消息，仍赶在下一帧 measure/layout/draw 之前）。
           所以扔后台线程，结果再回 UI。 */
        Thread th = new Thread(new Runnable() {
            public void run() {
                final String bad = Main.checkDirStatic(f);
                if (bad == null) {
                    Store.outDir = f.getAbsolutePath();
                    Store.save();                 /* 顺带把写盘也挪出 UI 线程 */
                }
                ui.post(new Runnable() {
                    public void run() {
                        if (bad != null) {
                            setStatus("目录不可用：" + bad, true);
                            return;
                        }
                        setStatus(readyText(), false);
                    }
                });
            }
        }, "flm-convert-dir");
        th.setPriority(Thread.MIN_PRIORITY);
        th.start();
    }

    /* ------------------------------------------------------------------ 内联新建 */

    private void showNewDir() {
        if (running) {
            toast("转换进行中，完成后可新建目录");
            return;
        }
        newDirBox.setVisibility(View.VISIBLE);
        newDirInput.setText("");
        newDirInput.requestFocus();
        try {
            InputMethodManager imm =
                    (InputMethodManager) act.getSystemService(Activity.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(newDirInput, InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) {
        }
    }

    private void hideNewDir() {
        newDirBox.setVisibility(View.GONE);
        try {
            InputMethodManager imm =
                    (InputMethodManager) act.getSystemService(Activity.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(newDirInput.getWindowToken(), 0);
        } catch (Throwable ignored) {
        }
        newDirInput.clearFocus();
    }

    /** 「创建」：在 `files/` 下建一个子目录，成功后立刻出现在横栏里并被选中。 */
    private void commitNewDir() {
        final File rootDir = Main.filesRoot();
        if (rootDir == null) {
            setStatus("输出根目录不可用", true);
            return;
        }
        String v = (newDirInput.getText() == null) ? "" : newDirInput.getText().toString().trim();
        if (v.length() == 0) {
            setStatus("目录名不可为空", true);
            return;
        }
        if (v.indexOf('/') >= 0 || v.indexOf('\0') >= 0) {
            setStatus("目录名不可含 /", true);
            return;
        }
        if (v.equals(".") || v.equals("..")) {
            setStatus("目录名不可为 . 或 ..", true);
            return;
        }
        final File f = new File(rootDir, v);
        /* ★ 先给即时反馈，再干活：mkdirs + canonicalPath + canWrite 在 /sdcard 上可能几十 ms，
           压在「创建」按钮的 460ms 波纹里就是可见掉帧（§20 同型）。立刻收起输入行，
           后台线程建，建完再回 UI 报结果。 */
        hideNewDir();
        setStatus("正在创建「" + v + "」…", false);
        Thread th = new Thread(new Runnable() {
            public void run() {
                final String bad = Main.checkDirStatic(f);
                if (bad == null) {
                    Store.outDir = f.getAbsolutePath();
                    Store.save();
                }
                ui.post(new Runnable() {
                    public void run() {
                        if (root == null) return;
                        if (bad != null) {
                            setStatus("创建失败：" + bad, true);
                            return;
                        }
                        setStatus(readyText(), false);
                        reloadDirs(true);
                    }
                });
            }
        }, "flm-convert-newdir");
        th.setPriority(Thread.MIN_PRIORITY);
        th.start();
    }

    /** 分批把列表画出来。first=true 表示从头重建（清空已有行）。 */
    private void fillListFrom(final int from, final boolean first) {
        if (root == null) return;
        if (first) listHost.removeAllViews();
        final int total = Math.min(jobs.size(), MAX_ROWS);
        int to = Math.min(from + CHUNK, total);
        for (int i = from; i < to; i++) {
            Job j = jobs.get(i);
            listHost.addView(row(i, j), new LinearLayout.LayoutParams(-1, -2));
        }
        if (to < total) {
            postOnAnim(new Runnable() {
                public void run() {
                    fillListFrom(to, false);
                }
            });
        } else if (jobs.size() > MAX_ROWS) {
            TextView more = tvFast("另有 " + (jobs.size() - MAX_ROWS) + " 个文件未显示，仍会处理",
                    10, cFaint, false);
            more.setPadding(0, dp(8), 0, 0);
            listHost.addView(more, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private LinearLayout row(int i, Job j) {
        LinearLayout r = new LinearLayout(act);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(0, dp(5), 0, dp(5));

        TextView name = tvFast((i + 1) + ". " + j.name, 12, cText, false);   /* 4.0.0 的序号位 */
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        r.addView(name, new LinearLayout.LayoutParams(-1, -2));

        TextView st = tvFast(statusOf(j), 10, statusColor(j), false);
        st.setSingleLine(true);
        st.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(-1, -2);
        stLp.topMargin = dp(1);
        r.addView(st, stLp);
        j.statusView = st;
        return r;
    }

    private String statusOf(Job j) {
        if (j.st == Job.OK) return j.msg.length() > 0 ? j.msg : "\u2713 完成";
        if (j.st == Job.ERR) return j.msg.length() > 0 ? j.msg : "\u2717 失败";
        if (j.st == Job.RUN) return "转换中…";
        return "等待中";
    }

    private int statusColor(Job j) {
        if (j.st == Job.OK) return cOk;
        if (j.st == Job.ERR) return cErr;
        return cDim;
    }

    /** 状态行的"空闲"文案：文件数并进来，标题行就不用再挤一个计数控件了（最窄面板会崩）。 */
    private String readyText() {
        return jobs.size() + " 个文件 · " + Fmt.name(fmt) + " · " + shortName(Store.outDir);
    }

    /* ================================================================== 转换 */

    private void start() {
        if (running) return;
        if (jobs.isEmpty()) return;
        Eng e = (eng == null) ? Engines.pick() : eng;
        boolean can = (e == null) ? "wav".equals(fmt) : e.supports(fmt);
        if (!can) {
            setStatus("「" + Fmt.name(fmt) + "」不可用：" + why(), true);
            return;
        }
        running = true;
        stopAfterCurrent = false;
        hideNewDir();
        /* user 口径：转换中不许改格式/目录 */
        barFmt.setLocked(true);
        barDir.setLocked(true);
        /* 「再转一次」要把上一轮的结果清掉，否则失败项会被当成"已完成"跳过 */
        for (int i = 0; i < jobs.size(); i++) {
            Job j = jobs.get(i);
            if (j.st != Job.RUN) {
                j.st = Job.WAIT;
                j.msg = "";
            }
        }
        /* ★ 列表重建（最多 200 行）**不能压在按钮的波纹里**（§20 同型问题：
           回调同步干重活 = 动画掉帧）。延后 120ms，让波纹先播完。 */
        ui.postDelayed(new Runnable() {
            public void run() {
                /* 僵尸态（宿主已被摘、root 还在）：别再点亮任何东西 —— Spin 一旦 VISIBLE 就会
                   anim.start()，而 onDetachedFromWindow 早就跑过了，没人 cancel 它，
                   整批转换期间每帧空唤醒主线程。 */
                if (root == null || !root.isAttachedToWindow()) {
                    /* 只收手，**不能动 running**：后台 loop 已经在跑了，这里置 false 会让
                       finish() 的收尾判断失效（面板永远"运行中"且关不掉）。 */
                    return;
                }
                fillListFrom(0, true);
                startBtn.setEnabled(false);
                startBtn.setAlpha(0.5f);
                stopBtn.setVisibility(View.VISIBLE);
                stopBtn.setEnabled(true);
                stopBtn.setAlpha(1f);
                spin.setVisibility(View.VISIBLE);
            }
        }, 120);
        setStatus("队列 " + jobs.size() + " 个文件 → " + Fmt.name(fmt), false);

        final String useFmt = fmt;
        final ArrayList<Job> work = new ArrayList<Job>(jobs);   /* 快照：worker 只读自己的副本 */
        Thread th = new Thread(new Runnable() {
            public void run() {
                loop(work, useFmt);
            }
        }, "flm-convert");
        th.setPriority(Thread.MIN_PRIORITY);
        th.start();
    }

    private void loop(ArrayList<Job> work, String useFmt) {
        int[] r = new int[]{0, 0};
        try {
            r = loopInner(work, useFmt);
        } catch (Throwable t) {
            android.util.Log.e("FlmConvert", "转换循环炸了", t);
            setStatus("转换中断：" + t, true);
        } finally {
            /* ★ 无论怎么退出都要收尾：running 不复位 → 面板永远关不掉（H3） */
            finish(r[0], r[1]);
        }
    }

    private int[] loopInner(ArrayList<Job> work, String useFmt) {
        int ok = 0, fail = 0;
        File dir = new File(Store.outDir);
        /* 输出目录白名单（安全 L8）：设置可能来自旧版本或被手改，落盘前再核一次 */
        String bad = Main.checkDirStatic(dir);
        if (bad != null) {
            setStatus("输出目录不可用：" + bad, true);
            return new int[]{0, 0};
        }
        for (int i = 0; i < work.size(); i++) {
            if (stopAfterCurrent) break;
            Job j = work.get(i);
            if (j.st == Job.OK) {
                ok++;
                continue;
            }
            j.out = new File(dir, baseName(j.name) + "." + useFmt);
            j.st = Job.RUN;
            postJob(j);
            final int idx = i + 1;
            setStatus("正在转换 " + idx + "/" + work.size() + " · " + j.name, false);
            boolean good;
            try {
                if (j.in == null || !j.in.isFile() || j.in.length() <= 0) {
                    throw new IllegalStateException("源文件为空");
                }
                good = eng != null && eng.convert(j.in, j.out, useFmt);
            } catch (Throwable t) {
                good = false;
                j.msg = String.valueOf(t);
            }
            if (good) {
                j.st = Job.OK;
                ok++;
                j.msg = "\u2713 完成  " + readSize(j.out);
            } else {
                j.st = Job.ERR;
                fail++;
                String why = j.msg;
                if (why == null || why.length() == 0) {
                    why = (eng == null) ? "引擎未就绪" : eng.err();
                }
                j.msg = "\u2717 失败" + ((why == null || why.length() == 0) ? "" : ("：" + why));
            }
            postJob(j);
        }
        return new int[]{ok, fail};
    }

    private void finish(final int ok, final int fail) {
        running = false;
        ui.post(new Runnable() {
            public void run() {
                if (root == null) return;
                spin.setVisibility(View.GONE);
                String msg = stopAfterCurrent
                        ? ("已停止 · 成功 " + ok + " · 失败 " + fail)
                        : ("全部转换完成 · 成功 " + ok + " · 失败 " + fail);
                setStatus(msg, fail > 0);
                startBtn.setEnabled(true);
                startBtn.setAlpha(1f);
                startBtn.setText("再转一次");
                stopBtn.setVisibility(View.GONE);
                barFmt.setLocked(false);
                barDir.setLocked(false);
                /* 转完把已画出来的行一次性刷完（msg 里带体积） */
                int n = Math.min(jobs.size(), MAX_ROWS);
                for (int i = 0; i < n; i++) {
                    Job j = jobs.get(i);
                    if (j.statusView == null) continue;
                    j.statusView.setText(statusOf(j));
                    j.statusView.setTextColor(statusColor(j));
                }
            }
        });
    }

    private void setStatus(final String s, final boolean warn) {
        ui.post(new Runnable() {
            public void run() {
                if (statusView == null) return;
                statusView.setText(s);
                statusView.setTextColor(warn ? cErr : cDim);
            }
        });
    }

    private void postJob(final Job j) {
        ui.post(new Runnable() {
            public void run() {
                if (j.statusView == null) return;
                j.statusView.setText(statusOf(j));
                j.statusView.setTextColor(statusColor(j));
            }
        });
    }

    private void refreshAll() {
        /* 合成一次 post：N 个 Runnable 会在同一轮 Looper 里连着 drain（性能审查 Q2） */
        ui.post(new Runnable() {
            public void run() {
                if (root == null) return;
                for (int i = 0; i < jobs.size(); i++) {
                    Job j = jobs.get(i);
                    if (j.st == Job.WAIT && j.statusView != null) {
                        j.statusView.setText("等待中");
                        j.statusView.setTextColor(cDim);
                    }
                }
                if (!running) setStatus(readyText(), false);
            }
        });
    }

    /* ================================================================== 收摊 */

    private void onCloseClick() {
        if (running) {
            stopAfterCurrent = true;
            setStatus("当前文件完成后停止…", false);
            return;
        }
        dismiss();
    }

    private void dismiss() {
        if (running || closed) return;
        closed = true;
        sOpen = null;
        /* 僵尸（宿主早被摘了）就别再 overlayClose：那一发会把**当前真正的**覆盖层
           （比如正在滑出的文件选择器）关掉，按下葫芦起了瓢。 */
        final boolean live = alive();
        host = null;
        hideNewDir();
        root = null;
        page = null;
        statusView = null;
        spin = null;
        startBtn = null;
        stopBtn = null;
        listHost = null;
        newDirBox = null;
        newDirInput = null;
        barFmt = null;
        barDir = null;
        /* ★ 退场交给宿主：它按面板的贴边方向做抽屉滑出（300 ms × animSpeed）再摘掉。
           以前这里自己 removeView，等于"啪一下没了"—— 违反「UI 不能立即消失，必须做淡出」。 */
        if (!live) return;
        try {
            FlmPanel.overlayClose();
        } catch (Throwable ignored) {
        }
    }

    /* ================================================================== 小工具 */

    private FlmTheme.P paletteOr() {
        try {
            FlmTheme.P p = FlmUi.C();
            if (p != null) return p;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void palette() {
        FlmTheme.P p = paletteOr();
        if (p == null) {
            cOk = 0xFF7FCF8A;
            cErr = 0xFFE2685A;
            return;
        }
        cPanel = p.panel;
        cText = p.text;
        cDim = p.textDim;
        cFaint = p.textFaint;
        cAccent = p.accent;
        cNavLine = p.navLine;
        try {
            cOk = FlmTheme.ensureContrast(0xFF58A06A, cPanel, 3.2f);
            cErr = FlmTheme.ensureContrast(0xFFD0503E, cPanel, 3.2f);
        } catch (Throwable t) {
            cOk = 0xFF7FCF8A;
            cErr = 0xFFE2685A;
        }
    }

    /**
     * 列表行专用的 TextView：和 {@code FlmUi.tv} 视觉完全一致，但**不吃每次 3 次 stat**。
     * {@code FlmUi.panelTypeface()} 每调一次要 stat 两个 json（没装自定义字体时走 fallback 分支），
     * 200 行 × 2 个 TextView 就是上千次 stat，会直接压进滚动帧里（性能审查 P2）。
     * 字体在这里缓存成**实例字段**：面板重建时跟着重建，换字体档不会继续用旧字体。
     */
    private TextView tvFast(String text, float sp, int color, boolean bold) {
        if (!tfTried) {
            tfTried = true;
            try {
                tf = FlmUi.panelTypeface();
            } catch (Throwable ignored) {
            }
        }
        TextView v = new TextView(act);
        v.setText(text);
        v.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, FlmUi.spOf(sp));
        v.setTextColor(color);
        if (tf != null) v.setTypeface(tf, bold ? Typeface.BOLD : Typeface.NORMAL);
        else if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        return v;
    }

    private static boolean samePath(File a, File b) {
        if (a == null || b == null) return false;
        try {
            return a.getCanonicalPath().equals(b.getCanonicalPath());
        } catch (Throwable t) {
            return a.getAbsolutePath().equals(b.getAbsolutePath());
        }
    }

    private static String why() {
        String s = Codec.why();
        return (s == null || s.length() == 0) ? "引擎就绪" : s;
    }

    /** 目录名（给状态行用；比全路径短，面板窄也放得下）。 */
    private static String shortName(String p) {
        if (p == null || p.length() == 0) return "";
        int i = p.lastIndexOf('/');
        String n = (i >= 0 && i < p.length() - 1) ? p.substring(i + 1) : p;
        return n.length() == 0 ? p : n;
    }

    private static String baseName(String name) {
        int i = name.lastIndexOf('.');
        String b = i > 0 ? name.substring(0, i) : name;
        /* .hidden → 输出不能也叫 .hidden.wav（会在文件管理器里隐身），补个前缀 */
        if (b.length() > 0 && b.charAt(0) == '.') b = "f" + b;
        return b;
    }

    private static String readSize(File f) {
        try {
            long n = f.length();
            if (n < 1024) return n + " B";
            if (n < 1024 * 1024) return (n / 1024) + " KB";
            return String.format(java.util.Locale.US, "%.1f MB", n / 1048576.0);
        } catch (Throwable t) {
            return "";
        }
    }

    private static void toast(String s) {
        try {
            FlmPanel.toast(s);
        } catch (Throwable ignored) {
        }
    }

    /* ================================================================== 自绘小件 */

    /**
     * 自绘返回箭头（‹）。宿主的面板字体不带箭头字形，系统字体的箭头又和 12–15sp 的中文
     * 粗细对不上，所以自己画两笔：线宽 2dp、圆头、颜色跟着主题文字色。
     */
    private static final class Arrow extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float w;

        Arrow(Activity a, int color) {
            super(a);
            w = dp(2f);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(w);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setColor(color);
        }

        protected void onDraw(Canvas c) {
            float cx = getWidth() * 0.42f, cy = getHeight() * 0.5f;
            float h = Math.min(getHeight() * 0.28f, dp(7.5f));
            float s = h * 0.72f;
            c.drawLine(cx + s, cy - h, cx - s, cy, p);
            c.drawLine(cx - s, cy, cx + s, cy + h, p);
        }
    }

    /**
     * 自绘转圈。**不用平台 {@code ProgressBar}**：它读系统的 indeterminate 动画，
     * 既不吃面板的「动画速度」档，也不吃「关闭动画」—— 用户在设置里关了动画，
     * 系统那个小圈还在转，就是"面板里唯一还在动的东东"。这里自己判
     * {@code ANIMATOR_DURATION_SCALE == 0}，关了动画就画一段静止的弧。
     */
    private static final class Spin extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float stroke;
        private final boolean still;
        private android.animation.ValueAnimator anim;
        private float deg;

        Spin(Activity a, int color, int size) {
            super(a);
            stroke = Math.max(1.5f, FlmUi.dp(1.8f));
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(stroke);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(color);
            still = animOff(a);
            if (!still) {
                anim = android.animation.ValueAnimator.ofFloat(0f, 360f);
                anim.setDuration(900);
                anim.setRepeatCount(android.animation.ValueAnimator.INFINITE);
                anim.setInterpolator(new LinearInterpolator());
                anim.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
                    public void onAnimationUpdate(android.animation.ValueAnimator va) {
                        deg = ((Float) va.getAnimatedValue()).floatValue();
                        invalidate();
                    }
                });
            }
            setVisibility(GONE);
        }

        private static boolean animOff(Activity a) {
            try {
                return Settings.Global.getFloat(a.getContentResolver(),
                        Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f;
            } catch (Throwable t) {
                return false;
            }
        }

        protected void onVisibilityChanged(View v, int vis) {
            super.onVisibilityChanged(v, vis);
            if (anim == null) return;
            if (vis == VISIBLE) {
                if (!anim.isStarted()) anim.start();
            } else {
                anim.cancel();
            }
        }

        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            /* 构造时 setVisibility(GONE) 那次 onVisibilityChanged 发生在 attach 之前；
               VISIBLE 也可能是 attach 之前设的 —— attach 之后再补一次判定。 */
            if (anim != null && getVisibility() == VISIBLE && !anim.isStarted()) anim.start();
        }

        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (anim != null) anim.cancel();
        }

        protected void onDraw(Canvas c) {
            float r = Math.min(getWidth(), getHeight()) * 0.5f - stroke;
            if (r <= 0) return;
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            /* 弧长 280°，留一道缺口才看得出在转；关掉系统动画时固定画在 0° */
            c.drawArc(cx - r, cy - r, cx + r, cy + r, still ? 0f : deg, 280f, false, p);
        }
    }

    /* 让 Job 有个名字别撞 Color */
    private static final class Logx {
        static void e(String m, Throwable t) {
            android.util.Log.e("FlmConvert", m, t);
        }
    }
}
