package com.flm.midiart;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 插件入口（{@code dex} 运行时契约：public 无参构造 + handle / onLoad / onUnload）。
 *
 * <h3>这个包是什么</h3>
 * 把水果娘旧面板里那一块「MIDI 艺术」搬到插件里 —— 原版是
 * {@code 存档/水果娘面板_归档_20261101/java/PetMidiArtPanel.java}（661 行）+
 * {@code PetMidiGenerator.java}（197 行），一个窗口两个 tab：
 * <b>艺术字</b>（打字 → 音符图案）和 <b>艺术画</b>（黑白图 → 音符图案）。
 *
 * <h3>移植口径（用户 2026-11-05：「做移植，而不是重新写」）</h3>
 * <ul>
 *   <li><b>纯搬</b>：{@link Gen}（SMF 字节流拼装）与 {@link Grid}（文字渲染 / 位图→网格）
 *       是逐字搬过来的，算法与常量一行没动。</li>
 *   <li><b>换壳</b>：原版整块 UI 是手搓 View，且依赖 {@code PetPanel}/{@code PetTheme}/
 *       {@code PetGlass}/{@code PetSpring}/{@code PetLiquidSlider}/{@code PetFontPicker}/
 *       {@code PetImagePicker}/{@code PetFileBrowser} —— 这些类 2026-11-01 已经随旧面板
 *       一起从 APK 里删掉，编译不过。所以界面按新面板的能力重画成 JSON 页
 *       （{@code ui/main.text.json} / {@code ui/main.image.json}），控件换成
 *       {@code input}/{@code slider}/{@code row}/{@code button}。</li>
 *   <li><b>等价替换</b>：
 *       {@code PetFontPicker} → 宿主文件管理器（{@link Host#openPicker}，按 ttf/otf/ttc 过滤、可多选），
 *       选完后台拷进插件自己的 {@code 字体/} 目录；
 *       {@code PetImagePicker} → 宿主文件管理器（{@link Host#openPicker}，反射 + 可缺省）；
 *       {@code PetImageCache.execute()} 那个后台线程池 → 本类的单线程池；
 *       {@code PetPanel.dp()} → 不用了（页面由面板排版）。</li>
 *   <li><b>不依赖宿主（2026-11-05 口径）</b>：这个包的字节码里**没有一个**
 *       {@code com.imageline.FLM.*} 类型引用 —— 所有宿主接触点都在 {@link Host} 里走
 *       反射字符串。原因不是洁癖，是命：宿主的发布 dex 过 R8，只被内部调用的小方法会被
 *       内联掉并从 dex 里删除，插件里对它的静态链接当场 {@code NoSuchMethodError} 闪退
 *       （2026-11-05 21:38 的 {@code softReloadKeepSub} 事故）。页面刷新也改成走动作
 *       回包的 {@code reload:"soft"}，插件不再主动调宿主的刷新方法。</li>
 * </ul>
 *
 * <h3>行为与原版一致的地方</h3>
 * <ul>
 *   <li>音高：{@code noteLow} 固定 12，{@code noteHigh = min(127, 12 + span - 1)}，
 *       行数 = {@code noteHigh - noteLow + 1}，一个像素行 = 一个半音。</li>
 *   <li>时长：每个像素列 = 1/16 音符（{@code secPerPixel = 0.125} @ 120 BPM）——
 *       所以图案越宽曲子越长，和原版一样是"自动时长"。</li>
 *   <li>力度：由灰度反比换算（{@code (100-alpha)*127/100}，下限 10）。</li>
 *   <li>落盘：{@code files/MID艺术字/<文字>.mid} 与 {@code files/MID艺术画/<图片名>.mid}。</li>
 *   <li>内置字体：APK {@code assets/方正小标宋_GBK.TTF}。</li>
 * </ul>
 *
 * <h3>故意不一样的三处</h3>
 * <ol>
 *   <li><b>文件名净化</b>：原版直接 {@code new File(dir, text + ".mid")}，
 *       输入 {@code a/b} 或 {@code ..} 会跑出目录。现在过 {@link Util#safeName}。</li>
 *   <li><b>解码降采样</b>：原版 {@code BitmapFactory.decodeFile} 全尺寸解码再缩放，
 *       一张 8000×6000 的照片要先吃 192 MB。现在先探尺寸、超大就 {@code inSampleSize}
 *       降到 ≤4800 宽再缩放（目标只有 2400 宽，视觉上一致）。</li>
 *   <li><b>生成放后台线程 + 状态轮询</b>：原版也在后台线程，但直接改静态 TextView；
 *       这里结果写进 {@code status} 字段，页面每 1.2 秒取一次 —— 面板的 handle 8 秒超时
 *       会把慢插件标成"停用"，所以生成必须立刻返回。</li>
 * </ol>
 */
public final class Main {

    private static final String TAG = "FlmMidiArt";
    static final String VER = "1.0.0";

    /** 输出子目录（与原版同名，一个字都没改）。 */
    static final String DIR_TEXT = "MID艺术字";
    static final String DIR_IMAGE = "MID艺术画";
    /* ★ 2026-11-06（UI 审查 M12）：落盘目录名和"给人看的名字"必须分开。
       一个 kind 字符串同时当目录名、抽屉副标题、遮罩标题、轨道名用的时候，
       用户在 playlist 上看到的轨道就叫「MID艺术字」—— 那是个说不通的词（MID + 艺术字）。
       目录名保持不变，免得影响已经存过的文件。 */
    static final String KIND_TEXT = "艺术字";
    static final String KIND_IMAGE = "艺术画";

    /** 音高下限固定 12（原版 sNoteLow 是 final 语义，界面上没有可调入口）。 */
    static final int NOTE_LOW = 12;
    /** 网格最宽多少列（原版 toAlphaGrid 的 maxCols = 2400）。 */
    static final int MAX_COLS = 2400;
    /** 每个像素列的时长（秒）—— 1/16 @ 120 BPM。 */
    static final double SEC_PER_PX = 0.125;
    static final int BPM = 120;

    private static Main sInst;

    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    private String packId = "";
    private String dataDir = "";
    private Store store = new Store();
    /** 宿主注入的 Context（可空：老宿主不调 attach）。 */
    private static android.content.Context sCtx;
    /** 宿主给的包目录 / 外部 files 目录（可空：老宿主 ctx 里没有这两项）。 */
    private static String sPackDir = "";
    private static String sExtDir = "";

    /** 当前选中的艺术画（绝对路径）。原版 sPickedImage，这里存路径，用时才解码。 */
    private volatile String imgPath = "";

    /** 最近一次生成的说明，页面用 {status} 显示。 */
    private volatile String status = "";
    /** 生成进行中（防止连点排队）。 */
    private volatile boolean busy = false;

    /* ---- 最近一次生成的音符表（「导入到当前工程」直接用它，不再解析 .mid） ---- */
    /** 扁平 {beat, note, len, vel} × N。探针的 importall 正好认这个写法。 */
    private volatile double[] lastNotes = null;
    /** 轨道名：艺术字 / 艺术画。 */
    private volatile String lastKind = KIND_TEXT;
    /** 音符个数（lastNotes.length / 4，缓存下来免得每次除）。 */
    private volatile int lastCount = 0;

    /** 导入进行中 —— 遮罩在的时候不许再点一次。 */
    /** ★ 必须 CAS：handle() 在工作线程、置位在主线程，ui() 的 post 之间有窗口，
        两次 import.confirm 会一起通过 → 两块遮罩 + 被覆盖的 sFullHost + 前一块变孤儿。 */
    private final java.util.concurrent.atomic.AtomicBoolean importing =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 当前遮罩。重试要复用同一个 View（否则旧的那个还挂在屏上）。 */
    private volatile Curtain curtain = null;

    public Main() {
    }

    /* ================================================================ 生命周期 */

    /** 解析宿主给的 ctx（attach 与 onLoad 都会给一份，字段重叠没关系，后者覆盖前者）。 */
    private void applyCtx(String ctxJson) {
        try {
            JSONObject o = new JSONObject(ctxJson == null ? "{}" : ctxJson);
            packId = o.optString("packId", packId);
            dataDir = o.optString("dataDir", dataDir);
            if (o.has("dir")) sPackDir = o.optString("dir", sPackDir);
            if (o.has("extDir")) sExtDir = o.optString("extDir", sExtDir);
            Host.bind(sCtx, sPackDir, sExtDir);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "ctx 解析失败", t);
        }
    }

    /**
     * 宿主注入的真 Context（契约 2026-11-05 §2.11，{@code api>=2} 才有）。
     *
     * <p>拿到它之后这个插件**一个宿主类都不用反射**了：气泡走系统 Toast、
     * 目录用 ctx 里给的 {@code extDir} / {@code dir}。老宿主不调这个方法也照旧能跑
     * （见 {@link Host#toast} 的兜底链）。
     */
    public void attach(android.content.Context c, String ctxJson) {
        sCtx = (c == null) ? null : c.getApplicationContext();
        Host.bind(sCtx, sPackDir, sExtDir);
        applyCtx(ctxJson);
    }

    public void onLoad(String ctxJson) {
        sInst = this;
        applyCtx(ctxJson);
        store = Store.load(dataDir.length() == 0 ? null : new File(dataDir));
        /* 存的字体文件被删了（用户清过 Download）：退回内置，别让页面写着"某某.ttf"却用不上 */
        if (!Fonts.usable(store.fontPath)) {
            store.fontPath = "";
            store.save();
        }
        imgPath = store.lastImg == null ? "" : store.lastImg;
        status = "";
    }

    public void onUnload() {
        try {
            pool.shutdownNow();
        } catch (Throwable ignored) {
        }
        /* ★ 必须在这里收尾。
           用户可以在导入进行中去插件页把本插件禁用 —— 宿主会卸载 ClassLoader，
           但**宿主那边的东西不会自己回去**：整屏遮罩还挂在 sRoot 上，
           `FlmPanel.sPanelLocked` 还是 true（全局静态、没有超时）。
           不在 onUnload 里收掉，用户就再也换不了边、关不掉面板，只能杀进程。 */
        final Curtain c0 = curtain;
        Runnable clean = new Runnable() {
            public void run() {
                /* ★ 必须 stop()：Choreographer 的队列强引用着这个 View，
                   光 removeView 的话主线程会永久每帧空转一次，这个 ClassLoader 也回收不掉。 */
                try { if (c0 != null) c0.stop(); } catch (Throwable ignored) { }
                try {
                    Host.overlayCloseFull();
                    Host.unlockPanel();
                } catch (Throwable ignored) {
                }
                curtain = null;
                importing.set(false);
            }
        };
        try {
            Activity a = Host.act();
            if (a != null) a.runOnUiThread(clean); else clean.run();
        } catch (Throwable t) {
            android.util.Log.w(TAG, "卸载清理失败", t);
        }
        if (sInst == this) sInst = null;
    }

    /* ================================================================ 路由 */

    public String handle(String op, String argsJson) {
        String o = op == null ? "" : op;
        JSONObject a;
        try {
            a = new JSONObject(argsJson == null || argsJson.length() == 0 ? "{}" : argsJson);
        } catch (Throwable t) {
            a = new JSONObject();
        }
        try {
            if ("ping".equals(o)) return ping();
            if ("data".equals(o)) return data();
            if ("set.alpha".equals(o)) return setAlpha(a);
            if ("set.span".equals(o)) return setSpan(a);
            if ("text.gen".equals(o)) return textGen(a);
            if ("img.pick".equals(o)) return imgPick(a);
            if ("img.gen".equals(o)) return imgGen();
            if ("font.use".equals(o)) return fontUse(a);
                if ("font.reset".equals(o)) return fontReset();
            if ("import.confirm".equals(o)) return importConfirm(a);
            if ("import.state".equals(o)) return importState();
            if ("selftest".equals(o)) return selftest();
            return err("没有这个 op：" + o);
        } catch (Throwable t) {
            android.util.Log.e(TAG, "op " + o + " 抛异常", t);
            return err(String.valueOf(t));
        }
    }

    /* ================================================================ 各个 op */

    private String ping() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("pong", true);
            o.put("ver", VER);
            o.put("runtime", "dex");
            o.put("font", Fonts.label(store.fontPath));
            o.put("alpha", store.alpha);
            o.put("span", store.span);
            o.put("outText", outDir(DIR_TEXT) == null ? "" : outDir(DIR_TEXT).getAbsolutePath());
            o.put("outImage", outDir(DIR_IMAGE) == null ? "" : outDir(DIR_IMAGE).getAbsolutePath());
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /** 导出目录的短路径（去掉 /storage/emulated/0 前缀）；拿不到就给空串。 */
    private static String shortDir(String dirName) {
        try {
            File d = outDir(dirName);
            return (d == null) ? "" : Util.shortPath(d.getAbsolutePath());
        } catch (Throwable t) {
            return "";
        }
    }

    /** 页面数据源。被面板每 1.2 秒轮询一次，**必须便宜**（只读字段，不碰磁盘/位图）。 */
    private String data() {
        JSONObject o = new JSONObject();
        try {
            int hi = noteHigh();
            int rows = hi - NOTE_LOW + 1;
            o.put("alpha", String.valueOf(store.alpha));
            o.put("span", String.valueOf(store.span));
            /* ★ 原来写「MIDI 12–127 · C0–G9 · 116 行」，三个问题：
               ①「行」是内部栅格单位，钢琴卷帘里没有这个单位；
               ② C0–G9 用科学音高记法（MIDI 60 = C4），而 FL 卷帘默认把 60 标成 C5，
                  同一条信息在两个界面差一个八度，用户按 C0 去找会找到 C1；
               ③ 插件不该替宿主决定八度编号。
               所以只报 MIDI 号 + 半音个数，两个界面都不会读错。 */
            o.put("rangeTxt", "MIDI " + NOTE_LOW + "–" + hi + "（" + rows + " 个半音）");
            /* 先列字体：它可能会把"指向一个已经不存在的文件"的 fontPath 清成空串，
               所以要排在读 fontPath 之前。 */
            JSONArray fs = fontItems();
            o.put("fonts", fs);
            o.put("fontPath", store.fontPath == null ? "" : store.fontPath);
            o.put("fontName", Fonts.label(store.fontPath));
            o.put("lastText", (store.lastText == null || store.lastText.length() == 0)
                    ? "—" : store.lastText);
            /* ★ 导出目录：ping 里早就算好了（outText / outImage），data() 却从来没带出去，
               页面也就无从显示 —— 这正是客服 FAQ「生成的文件存哪了，找不到」的根因。 */
            o.put("outDirText", shortDir(DIR_TEXT));
            o.put("outDirImage", shortDir(DIR_IMAGE));
            o.put("imgName", imgPath == null || imgPath.length() == 0
                    ? "未选择" : Util.baseName(imgPath));
            o.put("hasImg", (imgPath != null && imgPath.length() > 0) ? "1" : "0");
            o.put("status", status == null ? "" : status);
            o.put("busy", busy ? "1" : "0");
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    private String setAlpha(JSONObject a) {
        store.alpha = Util.clamp((int) Math.round(argValue(a, store.alpha)), 0, 100);
        store.save();
        return okToast("力度上限：" + store.alpha + "%");
    }

    private String setSpan(JSONObject a) {
        store.span = Util.clamp((int) Math.round(argValue(a, store.span)), 12, 116);
        store.save();
        return okToast("音域：" + store.span + " 半音");
    }

    /** 艺术字：生成。文字从 {@code event.text} 来（input 节点带 button 时按钮会带它）。 */
    private String textGen(JSONObject a) {
        String text = eventText(a).trim();
        if (text.length() == 0) return err("先在上面的输入框里打字");
        store.lastText = text;
        store.save();
        return kick(true, text);
    }

    /** 艺术画：选图。选完不立刻生成 —— 原版也是"选完再点生成"。 */
    /**
     * 选图片：**图片由宿主的 {@code picker} 节点去选**，这里只收结果。
     *
     * <p>为什么改：以前这里反射调宿主的 {@code FlmPicker}/
     * {@code FlmPanel.overlayShow} 去开选择器，实测在 5.0.3 上直接
     * {@code InvocationTargetException}（2026-11-05 22:16 日志），点了没反应。
     * 宿主的契约里本来就有 {@code picker} 节点（{@code FlmPackUi} → {@code PickerHook}），
     * 选中后它把 {@code ev.file} 派发给节点的 action —— 插件这边只要读这一个字段，
     * 全程不碰宿主类，也就不会再被 R8 改名/删除坑到。
     */
    private String imgPick(JSONObject a) {
        String p = eventFile(a);
        if (p.length() == 0) return err("没拿到文件路径");
        File f = new File(p);
        if (!f.isFile()) return err("所选项目不是文件：" + Util.baseName(p));
        if (!acceptImg(f)) return err("这个格式读不了。换 png / jpg / webp / bmp 其中一种。");
        imgPath = p;
        store.lastImg = p;
        store.save();
        status = "已选择：" + Util.baseName(p);
        return okToast("已选择：" + Util.baseName(p));
    }

    /** 从动作参数里取事件给的文件路径：picker 节点给 {@code event.file}，也兼容顶层。 */
    static String eventFile(JSONObject a) {
        if (a == null) return "";
        JSONObject ev = a.optJSONObject("event");
        String v = (ev == null) ? "" : ev.optString("file", "");
        if (v == null || v.length() == 0) v = a.optString("file", "");
        return (v == null) ? "" : v;
    }

    /** 扩展名白名单（图片）。 */
    static boolean acceptImg(File f) {
        String n = f.getName().toLowerCase(java.util.Locale.ROOT);
        for (int i = 0; i < IMG_EXT.length; i++) {
            if (n.endsWith("." + IMG_EXT[i])) return true;
        }
        return false;
    }

    private String imgGen() {
        String p = imgPath;
        if (p == null || p.length() == 0) return err("先选一张图片");
        if (!new File(p).isFile()) return err("图片不在了：" + Util.baseName(p));
        return kick(false, p);
    }

    /* ==================================================== 字体（插件自己的，一格不用宿主） */

    /**
     * 字体清单 = 默认 + 已导入（{@code files/MID艺术字/字体/}）+ 手机上找到的候选。
     *
     * <p>★ 2026-11-05 用户口径：「艺术字插件，它与汉化的字体不挂钩，是独立的导入。」
     * 所以这里只认插件自己的 {@code 字体/} 目录，跟「翻译 → 字体」那份
     * （{@code files/汉化/字体/}）没有任何关系：那边导入的不会出现在这里，
     * 这里导入的也不会跑到那边。
     *
     * <p>★ 2026-11-05 21:38 闪退之后换了交互：**不再开文件选择器**。
     * 旧写法是"选完文件 → 后台拷 → 回主线程刷页"，刷页那一步调的是宿主的
     * {@code softReloadKeepSub()}，而那个方法被 R8 内联掉并从 dex 里删了 →
     * {@code NoSuchMethodError} → 整个 FLM 闪退。现在候选字体直接列在清单里，
     * 点一下就是"导入并选用"，走普通动作回包的 {@code reload:"soft"}
     * （宿主自己重建这一页）—— 不需要任何宿主方法，也不会在已经拆掉的页面上回调。
     *
     * <p>带 2 秒缓存：data() 每 1.2 秒被问一次，每次都 listFiles 不划算。
     */
    private static JSONArray sFonts;
    private static long sFontsAt;

    private JSONArray fontItems() {
        long now = android.os.SystemClock.uptimeMillis();
        if (sFonts != null && now - sFontsAt < 2000) return sFonts;
        JSONArray a = new JSONArray();
        File dir = fontDir();
        String cur = store.fontPath == null ? "" : store.fontPath;
        int accent = Host.uiColor("accent", 0xFFFB8B3F);
        try {
            JSONObject builtin = new JSONObject();
            builtin.put("name", Fonts.BUILTIN_LABEL);
            builtin.put("file", "");
            styleItem(builtin, accent, cur.length() == 0);
            a.put(builtin);
            if (dir != null) {
                File[] fs = dir.listFiles();
                if (fs != null) {
                    java.util.Arrays.sort(fs, new java.util.Comparator<File>() {
                        public int compare(File x, File y) {
                            return x.getName().compareToIgnoreCase(y.getName());
                        }
                    });
                    for (int i = 0; i < fs.length && a.length() < 56; i++) {
                        File f = fs[i];
                        if (!isFontFile(f)) continue;
                        String p = f.getAbsolutePath();
                        JSONObject it = new JSONObject();
                        it.put("name", Util.stripExt(f.getName()));
                        it.put("file", p);
                        styleItem(it, accent, p.equals(cur));
                        a.put(it);
                    }
                }
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "列字体失败", t);
        }
        /* 存的字体被删了：清掉，回到默认（否则界面会一直亮着一个不存在的项） */
        if (cur.length() > 0 && !new File(cur).isFile()) {
            store.fontPath = "";
            store.save();
        }
        sFonts = a;
        sFontsAt = now;
        return a;
    }

    /**
     * 给 presets 的一条加"选中"配色。
     *
     * <p>为什么用颜色表示选中：{@code presets} 没有"选中态"这个概念，它每次数据刷新都
     * 整条重铺（`fillPresets`），所以**只有配色是能跟着数据走的**。选中 = 主色底 + 深色字，
     * 未选中 = 留空（`fillPresets` 会退回面板自己的 cardBg 并按亮度自动定字色）。
     */
    private static void styleItem(JSONObject it, int accent, boolean selected) {
        try {
            String name = it.optString("name", "");
            if (selected) {
                /* ★ 高亮要"一眼看出来"：**加 ✓ 前缀 + 主色底 + 深字**。
                   只换底色在深色面板上反差不够（用户原话「选择的字体没有高亮不直观」）。 */
                it.put("name", "✓ " + name);
                it.put("bg", hexColor(accent));
                /* 字色按底色亮度自动黑/白：主题换浅色强调色（米黄）时深字才看得清 */
                it.put("fg", lum(accent) > 0.55f ? "#141414" : "#FFFFFF");
            } else {
                /* 未选中给一个**比面板底略亮**的中性色：既有"可点"的板感，又不会和选中项混淆 */
                it.put("bg", lum(accent) > 0.55f ? "#E7E7EC" : "#3A3A42");
                it.put("fg", lum(accent) > 0.55f ? "#2A2A30" : "#E4E4EA");
            }
        } catch (Throwable ignored) {
        }
    }

    private static String hexColor(int c) {
        return String.format("#%06X", Integer.valueOf(0xFFFFFF & c));
    }

    /** 感知亮度 0~1（和 FlmTheme.lumOf 同口径：线性化后的相对亮度）。 */
    private static float lum(int c) {
        float r = ((c >> 16) & 0xFF) / 255f;
        float g = ((c >> 8) & 0xFF) / 255f;
        float b = (c & 0xFF) / 255f;
        return 0.299f * r + 0.587f * g + 0.114f * b;
    }

    /** 一个字体文件拷进插件目录后会叫什么名字（和 {@link #copyIntoFontDir} 同一套规则）。 */
    private static String fontFileName(File src) {
        String raw = src.getName();
        int dot = raw.lastIndexOf('.');
        String ext = (dot > 0) ? raw.substring(dot).toLowerCase() : ".ttf";
        String stem = (dot > 0) ? raw.substring(0, dot) : raw;
        return Util.safeName(stem, "font") + ext;
    }

    /** 字体文件大小的人话（十几 MB 的字体直接显示 MB，免得一串数字）。 */
    private static String kbText(long n) {
        if (n >= 1024L * 1024L) return (n / (1024L * 1024L)) + " MB";
        return Math.max(1L, n / 1024L) + " KB";
    }

    private static boolean isFontFile(File f) {
        if (f == null || !f.isFile() || f.length() < 4096) return false;
        String n = f.getName().toLowerCase();
        return n.endsWith(".ttf") || n.endsWith(".otf") || n.endsWith(".ttc");
    }

    /** {@code f} 是不是在 {@code dir} 里面（都用规范路径，避开 ../ 和软链）。 */
    private static boolean isInside(File dir, File f) {
        try {
            String d = dir.getCanonicalPath();
            String p = f.getCanonicalPath();
            if (!d.endsWith("/")) d = d + "/";
            return p.startsWith(d);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 插件自己的字体目录：{@code files/MID艺术字/字体/}。跟「翻译 → 字体」那份**没有任何关系**。 */
    private File fontDir() {
        File root = Host.extDir(DIR_TEXT);
        if (root == null) return null;
        File d = new File(root, "字体");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    /**
     * 选中一个字体。
     *
     * <p>事件来源有三种写法（面板的列表控件各给一套）：chips 给 {@code event.key}、
     * presets 给 {@code event.file}、selectList 给 {@code event.value}，这里全认。
     * 空串 = 默认字形。
     *
     * <p>★ 不回 {@code reload}：字体那条用的是 {@code presets}，它**每次数据刷新都整条重铺**
     * （`fillPresets`），所以"选中哪一项"只要写进数据里的配色就够了 —— 新导入的字体也能
     * 立刻出现在条上。这正是异步选完文件之后唯一能自己更新过来的列表控件
     * （`selectList` 的子项和选中态都只在建页时算一次）。
     */
    private String fontUse(JSONObject a) {
        String v = "";
        JSONObject ev = a.optJSONObject("event");
        if (ev != null) {
            if (ev.has("file")) v = ev.optString("file", "");
            else if (ev.has("key")) v = ev.optString("key", "");
            else if (ev.has("value")) v = ev.optString("value", "");
        }
        if (v == null) v = "";
        if (v.length() == 0) v = a.optString("value", "");
        if (v.length() == 0) {
            store.fontPath = "";
            store.save();
            sFonts = null;
            return okToast("字体：" + Fonts.BUILTIN_LABEL);
        }
        File f = new File(v);
        if (!f.isFile()) {
            sFonts = null;
            return err("字体文件不在了：" + Util.baseName(v));
        }
        File dir = fontDir();
        if (dir != null && !isInside(dir, f)) {
            try {
                File dst = copyIntoFontDir(f);
                store.fontPath = dst.getAbsolutePath();
                store.save();
                sFonts = null;
                return okToast("字体：" + Util.stripExt(dst.getName()));
            } catch (Throwable t) {
                return err("导入失败：" + msgOf(t));
            }
        }
        store.fontPath = v;
        store.save();
        sFonts = null;
        return okToast("字形：" + f.getName());
    }

    /**
     * 拷一份到插件自己的 字体/ 目录（同名就覆盖），返回落地的文件。
     * 字体动辄十几 MB，所以只搬字节、不解析。
     */
    private File copyIntoFontDir(File src) throws Exception {
        if (src == null || !src.isFile()) throw new Exception("不是文件");
        String low = src.getName().toLowerCase();
        if (!low.endsWith(".ttf") && !low.endsWith(".otf") && !low.endsWith(".ttc")) {
            throw new Exception("不是字体文件：" + src.getName());
        }
        if (src.length() < 4096) throw new Exception("文件太小，不像字体：" + src.getName());
        File dir = fontDir();
        if (dir == null) throw new Exception("拿不到字体目录");
        /* 名字要洗一遍，但**扩展名必须留住** —— safeName 会截到 60 字，
           直接拿整名去洗会把 "長い名前.ttf" 截成 "...tt"，字体就认不出来了。 */
        File dst = new File(dir, fontFileName(src));
        if (src.getCanonicalPath().equals(dst.getCanonicalPath())) return dst;
        java.io.FileInputStream in = new java.io.FileInputStream(src);
        java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
        try {
            byte[] buf = new byte[64 * 1024];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            out.flush();
        } finally {
            try { out.close(); } catch (Throwable ignored) { }
            try { in.close(); } catch (Throwable ignored) { }
        }
        return dst;
    }

    private static String msgOf(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        return (m == null || m.length() == 0) ? String.valueOf(t) : m;
    }

    private String fontReset() {
        store.fontPath = "";
        store.save();
        sFonts = null;
        return okReload("字体：" + Fonts.BUILTIN_LABEL);
    }

    /** ok + 一句人话 + reload:"soft"（让宿主**不铺骨架**地把这一页重建一次，勾选才会跟着动）。 */
    private String okReload(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("toast", msg);
            o.put("reload", "soft");
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /**
     * 自检：拿一个字在最小音域上跑完整条链（渲染 → 网格 → SMF），落到插件自己的 data/ 里再删掉。
     * 不碰用户的 MID艺术字/画 目录，探针可以随便调。
     */
    private String selftest() {
        long t0 = android.os.SystemClock.uptimeMillis();
        JSONObject o = new JSONObject();
        File tmp = null;
        try {
            final Context act = Host.ctx();
            if (act == null) {
                o.put("ok", false);
                o.put("err", "面板未就绪");
                return o.toString();
            }
            final int hi = NOTE_LOW + 12 - 1;   /* 12 行，够验证又不慢 */
            final int rows = hi - NOTE_LOW + 1;
            final Typeface tf = Fonts.of(act, store.fontPath);
            Bitmap bmp = Grid.renderText("测", tf, rows, MAX_COLS, true);
            if (bmp == null) {
                o.put("ok", false);
                o.put("err", "文字渲染失败");
                return o.toString();
            }
            int[][] grid = Grid.toAlphaGrid(bmp, rows, MAX_COLS, store.alpha);
            bmp.recycle();
            if (grid == null || grid.length == 0) {
                o.put("ok", false);
                o.put("err", "网格化为空");
                return o.toString();
            }
            File dir = new File(dataDir.length() == 0 ? "." : dataDir);
            if (!dir.isDirectory()) dir.mkdirs();
            tmp = new File(dir, "_selftest.mid");
            boolean ok = Gen.generate(tmp, grid, grid.length, rows, NOTE_LOW, hi, 0, SEC_PER_PX, BPM);
            o.put("ok", ok);
            o.put("cols", grid.length);
            o.put("rows", rows);
            o.put("size", ok ? tmp.length() : 0);
            o.put("ms", android.os.SystemClock.uptimeMillis() - t0);
            if (!ok) o.put("err", "SMF 写入失败");
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("err", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        } finally {
            if (tmp != null) {
                try { tmp.delete(); } catch (Throwable ignored) { }
            }
        }
        return o.toString();
    }

    /* ================================================================ 生成链 */

    /** 起后台生成，立刻返回。真正的活在 {@link #runGen}。 */
    private String kick(final boolean textMode, final String payload) {
        if (busy) return err("上一次还在生成，稍等");
        busy = true;
        status = "正在生成…";
        long t0 = android.os.SystemClock.uptimeMillis();
        String msg;
        try {
            msg = runGen(textMode, payload);
        } catch (OutOfMemoryError e) {
            msg = "内存不够：图太大了，换一张小一点的";
        } catch (Throwable t) {
            msg = "生成异常：" + t;
            android.util.Log.e(TAG, "生成异常", t);
        } finally {
            busy = false;
        }
        status = msg;
        android.util.Log.i(TAG, msg + "（" + (android.os.SystemClock.uptimeMillis() - t0) + "ms）");
        /* 生成成功就把「导入到当前工程」这张抽屉一起送出去。
           失败时 lastNotes 会是空的（runGen 没走到那一步），那就只回气泡。 */
        if (lastNotes != null && lastCount > 0) {
            return okToastSheet(msg, buildImportSheet());
        }
        Host.toast(msg);
        return okToast(msg);
    }

    /** 生成后的那张抽屉：一项「导入到当前工程」。 */
    private JSONObject buildImportSheet() {
        JSONObject sh = new JSONObject();
        try {
            JSONArray items = new JSONArray();
            JSONObject it = new JSONObject();
            it.put("text", "导入到当前工程");
            it.put("action", "import.confirm");
            it.put("args", new JSONObject());
            items.put(it);
            sh.put("title", "MIDI 艺术");
            sh.put("sub", lastKind + " · " + fmtNum(lastCount) + " 个音符");
            sh.put("items", items);
        } catch (Throwable ignored) {
        }
        return sh;
    }

    private static String okToastSheet(String t, JSONObject sheet) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("toast", t == null ? "" : t);
            if (sheet != null) o.put("sheet", sheet);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /** 1284 → "1,284"。 */
    static String fmtNum(int n) {
        if (n < 1000) return String.valueOf(n);
        StringBuilder b = new StringBuilder(12);
        String s = String.valueOf(n);
        int lead = s.length() % 3;
        for (int i = 0; i < s.length(); i++) {
            if (i > 0 && (i - lead) % 3 == 0 && i >= lead) b.append(',');
            b.append(s.charAt(i));
        }
        return b.toString();
    }

    /** 完整生成链（原版 doGenerate 的搬迁，逻辑同构）。 */
    private String runGen(boolean textMode, String payload) {
        final Context act = Host.ctx();
        if (act == null) return "面板还没准备好";

        final int hi = noteHigh();
        final int rows = hi - NOTE_LOW + 1;

        Bitmap src;
        String dirName;
        String fileBase;

        if (textMode) {
            Typeface tf = Fonts.of(act, store.fontPath);
            src = Grid.renderText(payload, tf, rows, MAX_COLS, true);
            if (src == null) return "渲染失败：这个字体画不出这几个字";
            dirName = DIR_TEXT;
            fileBase = Util.safeName(payload, "未命名");
        } else {
            src = decodeScaled(payload, MAX_COLS * 2);
            if (src == null) return "读不出这张图：" + Util.baseName(payload);
            dirName = DIR_IMAGE;
            fileBase = Util.safeName(Util.stripExt(Util.baseName(payload)), "未命名");
        }

        int[][] grid;
        try {
            grid = Grid.toAlphaGrid(src, rows, MAX_COLS, store.alpha);
        } finally {
            if (src != null) src.recycle();
        }
        if (grid == null || grid.length == 0) return "转换失败：整张图都是白的";

        int cols = grid.length;
        File dir = outDir(dirName);
        if (dir == null) return "拿不到输出目录";
        if (!dir.isDirectory() && !dir.mkdirs()) return "建不了目录：" + dir.getName();

        File out = new File(dir, fileBase + ".mid");
        /* ★ 2026-11-06（UI 审查 S8）：同名文件原来静默覆盖，状态行还照说"已保存" ——
           连续生成两次同一行字，第一次的 .mid 就没了，用户以为历史都在。
           这里先记下"是不是覆盖"，状态行照实说。 */
        final boolean replaced = out.isFile();
        boolean ok = Gen.generate(out, grid, cols, rows, NOTE_LOW, hi, 0, SEC_PER_PX, BPM);
        if (!ok) {
            lastNotes = null;
            lastCount = 0;
            return "生成失败";
        }
        /* 同一张网格再算一份音符表：导入走的是它，不是那个 .mid 文件 ——
           省掉"写文件 → 再解析回来"这一圈，也保证导入的图案和导出的一模一样
           （Gen.notes 与 Gen.generate 是同一套映射，见那边的注释）。 */
        try {
            double[] flat = Gen.notes(grid, cols, rows, NOTE_LOW, hi, SEC_PER_PX, BPM);
            lastNotes = flat;
            lastCount = flat.length / 4;
            lastKind = textMode ? KIND_TEXT : KIND_IMAGE;
            android.util.Log.i(TAG, "音符表：" + lastCount + " 个（" + lastKind + "）");
        } catch (Throwable t) {
            lastNotes = null;
            lastCount = 0;
            android.util.Log.w(TAG, "算音符表失败", t);
        }
        /* ★ 原来是「（2400 列 × 116 行，12 KB）」—— 列/行是内部栅格单位，音乐人读不懂。
           换成小节数 + 时长 + 音符数：列数 ÷ 16 = 小节（4/4），× SEC_PER_PX = 秒。 */
        int bars = Math.max(1, (cols + 15) / 16);
        int totalSec = (int) Math.round(cols * SEC_PER_PX);
        String dur = (totalSec / 60) + ":" + (totalSec % 60 < 10 ? "0" : "") + (totalSec % 60);
        return (replaced ? "已覆盖：" : "已保存：") + dirName + "/" + fileBase + ".mid · "
                + bars + " 小节（" + dur + "）· " + fmtNum(lastCount) + " 个音符 · "
                + Math.max(1, out.length() / 1024) + " KB";
    }

    /**
     * 解码图片。超大图先降采样，避免一张手机照片吃满内存。
     * 原尺寸 ≤ {@code maxW} 时 {@code inSampleSize} 保持 1，**和原版完全一致**。
     */
    private static Bitmap decodeScaled(String path, int maxW) {
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, probe);
            int w = probe.outWidth;
            int sample = 1;
            if (w > 0) {
                while (w / sample > maxW) sample *= 2;
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(path, o);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "解码失败 " + path, t);
            return null;
        }
    }

    /* ================================================================ 选择器 */

    /** 图片：与原版 PetImagePicker 的扫盘范围同口径（常见位图格式）。 */
    static final String[] IMG_EXT = {"png", "jpg", "jpeg", "webp", "bmp"};

    /** 字体：与原版 PetFontPicker 同口径。 */
    static final String[] FONT_EXT = {"ttf", "otf", "ttc"};

    /* ================================================================ 目录 / 参数 */

    private int noteHigh() {
        return Math.min(127, NOTE_LOW + Util.clamp(store.span, 12, 116) - 1);
    }

    /**
     * 输出目录 {@code files/<name>}。
     * 和原版一样落在 App 的私有外部目录（{@code getExternalFilesDir}），
     * 因为 FLM 自己的文件浏览器能直接看到这里。
     */
    private static File outDir(String name) {
        return Host.extDir(name);
    }

    /** 动作事件里取数值：滑块给 {@code event.value}，顺手认 {@code value/raw}。 */
    private static double argValue(JSONObject a, int def) {
        try {
            JSONObject ev = a.optJSONObject("event");
            if (ev != null) {
                if (ev.has("value")) return ev.optDouble("value", def);
                if (ev.has("raw")) return ev.optDouble("raw", def);
            }
            if (a.has("value")) return a.optDouble("value", def);
        } catch (Throwable ignored) {
        }
        return def;
    }

    /** 动作事件里取文字：input 带 button 时是 {@code event.text}。 */
    private static String eventText(JSONObject a) {
        try {
            JSONObject ev = a.optJSONObject("event");
            if (ev != null && ev.has("text")) return ev.optString("text", "");
            if (a.has("text")) return a.optString("text", "");
        } catch (Throwable ignored) {
        }
        return "";
    }

    /* ================================================================ 回包 */

    /** 面板的动作回包：必须带 {@code toast}，否则宿主会用兜底文案「完成」弹一个气泡。 */
    /* ================================================================ 导入到当前工程 */

    /**
     * 「导入到当前工程」：把最近一次生成的音符写成工程里的一条新轨道。
     *
     * <h3>整条链</h3>
     * <pre>
     *   抽屉「导入到当前工程」
     *     → 压暗 + 警戒条纹遮罩（{@link Curtain}）
     *     → 后台线程发一条 importall 给探针（引擎在同一进程里）
     *     → 探针建通道 / 换 DW 采样器 / 改名 / 写音符，并按批把进度写进文件
     *     → 这里每 90 ms 读一次那个进度文件，推动进度条
     *     → 成功：「已导入：轨道 MID艺术字（1,284 个音符）」；失败：红色 + 重试
     * </pre>
     *
     * <h3>为什么要保底与保持</h3>
     * 几百个音符的导入不到 900 ms 就完了 —— 遮罩闪一下反而像出错。所以最短 900 ms，
     * 成功后停 400 ms 再收，让"已导入"那行字有机会被看见。
     */
    private String importConfirm(JSONObject a) {
        /* ★ 先 CAS 抢"这一轮归我"，但**任何提前返回都必须把位子放回去** ——
           否则一次"先生成一次再导入"就把 importing 永久留在 true，
           之后所有导入都会被挡成"上一次导入还没完"。 */
        if (!importing.compareAndSet(false, true)) return err("上一次导入还没完");
        boolean handedOff = false;
        try {
            final double[] flat = lastNotes;
            final int count = lastCount;
            final String kind = lastKind;
            if (flat == null || count <= 0) return err("先生成一次再导入");
            if (!Engine.installed()) {
                /* ★ 原来把两个绝对路径 + 内部文件名直接甩给用户（…/flm_ai_tool.js 或 …/flm_ai_on）。
                   用户既改不了也不该知道。说清"还能怎么走"就够了。 */
                return err("这个版本的 FLM 没带导入通道。图案还是会存成 .mid，可以从文件管理器拖进工程。");
            }
            final Activity act = Host.act();
            if (act == null) return err("面板还没准备好");
            ui(act, new Runnable() {
                public void run() {
                    startImport(act, flat, kind, count);
                }
            });
            handedOff = true;          /* 交给 startImport/closeCurtain 收尾，这里不再动位子 */
            return okToast("正在导入 " + fmtNum(count) + " 个音符…");
        } finally {
            if (!handedOff) importing.set(false);
        }
    }

    /** 数据页顺带能看到的导入状态（调试用；不参与界面）。 */
    private String importState() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("toast", "");
            o.put("importing", importing.get() ? "1" : "0");
            o.put("count", lastCount);
            o.put("kind", lastKind);
            o.put("engine", Engine.installed() ? "1" : "0");
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /** 挂遮罩 + 起后台导入。**必须在主线程调用。** */
    private void startImport(final Activity act, final double[] flat,
                             final String kind, final int count) {
        importing.set(true);
        if (curtain != null) {
            /* 上一次的遮罩没收干净（正常路径不会走到，走到就是有 bug）—— 先清场 */
            try { curtain.stop(); } catch (Throwable ignored) { }
            Host.overlayCloseFull();
            curtain = null;
        }
        final Curtain curt = new Curtain(act);
        /* 字体跟着面板档位走：用户把"字体档位"调到全部时，遮罩上的字也是他的字体 */
        curt.setTypeface(Host.typeface());
        if (!Host.attachToFlm(curt)) {
            importing.set(false);
            /* 保底解锁：从 retryImport 进来时锁还是开着的（那条路径靠这里重新上锁），
               这里直接失败就必须把它放掉，否则面板永远锁死。 */
            Host.unlockPanel();
            Host.toast("铺不了遮罩（宿主没给出 FLM 可见区）");
            return;
        }
        /* 绑定之后遮罩会跟着 FLM 区走，锁只是 UX 上的"别在导入时把面板搞乱"。
           锁不上也不影响正确性，所以 lockPanel() 的返回值不当作失败条件。 */
        Host.lockPanel();
        curtain = curt;
        curt.setPhase(Curtain.WORK, "正在导入 " + kind, fmtNum(count) + " 个音符");
        curt.setRetry(new Runnable() {
            public void run() {
                retryImport(act, flat, kind, count);
            }
        });
        curt.setDismiss(new Runnable() {
            public void run() {
                closeCurtain(false);
            }
        });
        curt.start();
        try {
            pool.execute(new Runnable() {
                public void run() {
                    /* ★ 导入是 CPU 密任务（拼 JSON + 等引擎回包）。降到 BACKGROUND(10)，
                       遮罩那条渲染线程（DISPLAY = -4）才不会被它挤掉帧 ——
                       这就是"导入期间淡入/淡出要顺"的另一半。 */
                    try {
                        android.os.Process.setThreadPriority(
                                android.os.Process.THREAD_PRIORITY_BACKGROUND);
                    } catch (Throwable ignored) {
                    }
                    doImport(act, curt, flat, kind, count);
                }
            });
        } catch (Throwable t) {
            /* onUnload 里 shutdownNow 之后线程池不再收任务 —— 那时必须自己收尾，
               不然后台什么都没跑，遮罩却停在"正在导入 0%"上，面板也锁着 */
            android.util.Log.w(TAG, "起不了导入线程", t);
            closeCurtain(false);
        }
    }

    /** 遮罩上的「重试」。**UI 线程。** */
    private void retryImport(Activity act, double[] flat, String kind, int count) {
        Curtain c = curtain;
        if (c != null) c.stop();
        Host.overlayCloseFull();
        curtain = null;
        importing.set(false);
        /* 不在这里解锁 —— startImport 会重新锁上，中间那一瞬用户点不到那么快 */
        startImport(act, flat, kind, count);
    }

    /**
     * 收遮罩。**UI 线程**（或自己 post）。
     *
     * <p>★ 先淡出再摘。原来是 stop() + removeView，遮罩"啪"一下跳回 FLM ——
     * 淡入做了、淡出没做，收尾那一下反而最刺眼。
     *
     * <p>兜底：淡出是靠渲染线程推进的，万一那个线程没跑起来（surface 异常），
     * 遮罩就会赖着不走。所以挂一个 900ms 的强制摘除，两条路谁先到都行。
     */
    private void closeCurtain(boolean done) {
        final Curtain c = curtain;
        curtain = null;
        importing.set(false);
        if (c == null) {
            Host.overlayCloseFull();
            Host.unlockPanel();
            return;
        }
        final boolean[] gone = {false};
        final Runnable tearDown = new Runnable() {
            public void run() {
                if (gone[0]) return;
                gone[0] = true;
                android.util.Log.i(TAG, "遮罩开始拆除");
                try { c.stop(); } catch (Throwable ignored) { }
                Host.overlayCloseFull();
                Host.unlockPanel();
            }
        };
        c.fadeOut(tearDown);
        c.postDelayed(tearDown, 600);
    }

    /** 后台：真正发命令、跟进度、播结果。 */
    private void doImport(final Activity act, final Curtain curt,
                          final double[] flat, final String kind, final int count) {
        final long t0 = android.os.SystemClock.uptimeMillis();
        Engine.clearProgress();

        /* 进度线程：读文件，不占命令通道 —— 导入期间那条通道正被 importall 占着 */
        final boolean[] live = {true};
        Thread tick = new Thread(new Runnable() {
            public void run() {
                while (live[0]) {
                    final JSONObject p = Engine.progress();
                    if (p != null) {
                        final int dn = p.optInt("done", -1);
                        final int tt = p.optInt("total", 0);
                        if (dn >= 0 && tt > 0) {
                            ui(act, new Runnable() {
                                public void run() {
                                    curt.setProgress(dn, tt);
                                }
                            });
                        }
                    }
                    try {
                        Thread.sleep(90);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "midiart-progress");
        tick.setDaemon(true);
        tick.start();

        final int[] got = {0};
        final String[] renamed = new String[1];
        String errText = null;
        try {
            JSONObject args = new JSONObject();
            args.put("name", kind);
            JSONArray arr = new JSONArray();
            for (int i = 0; i < flat.length; i++) arr.put(flat[i]);
            args.put("notes", arr);
            JSONObject res = Engine.send("importall", args.toString(), 240000);
            if (res == null) {
                errText = "导入通道没有响应，超时了。再试一次；还不行就用导出的 .mid。";
            } else {
                got[0] = res.optInt("done", 0);
                /* 引擎会把重名通道改成「MID艺术字 2」「MID艺术字 3」…
                   提示里必须用它回报的名字，不然用户看到"已导入 MID艺术字"
                   却在 playlist 里找不到刚建的那一条。 */
                String rn = res.optString("renamed", "");
                if (rn != null && rn.length() > 0) renamed[0] = rn;
                if (!res.optBoolean("ok", false)) {
                    String e = res.optString("err", "");
                    if (e == null || e.length() == 0) {
                        JSONArray f = res.optJSONArray("failed");
                        e = "写入 " + got[0] + "/" + count + "，失败 " + (f == null ? 0 : f.length());
                    }
                    errText = e;
                    android.util.Log.w(TAG, "导入失败：" + e);
                }
            }
        } catch (Throwable t) {
            errText = String.valueOf(t);
            android.util.Log.e(TAG, "导入异常", t);
        } finally {
            live[0] = false;
        }

        /* ★ 2026-11-06：保底从 900ms 收到 420ms。
           原来就算导入 100ms 就跑完，也要硬等满 900ms 才报完成 —— 用户那边看到的现象就是
           「运行完之后不会立马淡出」。420ms 够盖住进场动画（200ms）再加一瞬完成态，
           既不会"闪一下就走"，也不用白等半秒。 */
        long el = android.os.SystemClock.uptimeMillis() - t0;
        if (el < 420) sleep(420 - el);

        if (errText == null) {
            final int done = got[0];
            /* ★★ 2026-11-06（用户口径：「运行完之后不会立马淡出，运行完全结束之后才慢慢淡出」）。
               原来是：置完成态 → sleep(400) 停一下 → 再淡出（220ms）→ 一共 600ms+ 才收干净。
               现在：完成态和淡出在**同一帧**开始 —— 文字跟着 alpha 一起淡下去，
               既看得到「已导入 · 1,284 个音符」，又不用额外等那 400ms。 */
            ui(act, new Runnable() {
                public void run() {
                    String nm = (renamed[0] != null) ? renamed[0] : kind;
                    curt.setPhase(Curtain.DONE, "已导入",
                            "轨道 " + nm + "（" + fmtNum(done) + " 个音符）");
                    closeCurtain(true);
                }
            });
        } else {
            final String eF = errText;
            ui(act, new Runnable() {
                public void run() {
                    curt.setPhase(Curtain.FAIL, "导入中断", eF);
                }
            });
            /* 失败**不自动关**：等点「重试」，或点空白处退出（Curtain 的 dismiss） */
        }
    }

    /** 在主线程跑（已经在了就直接跑）。 */
    private static void ui(Activity act, Runnable r) {
        if (act == null) return;
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            r.run();
        } else {
            act.runOnUiThread(r);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String okToast(String t) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("toast", t == null ? "" : t);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    private static String err(String m) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("err", m == null ? "" : m);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }
}
