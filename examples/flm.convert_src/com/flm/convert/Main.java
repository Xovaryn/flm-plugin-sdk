package com.flm.convert;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;

import com.imageline.FLM.FlmPanel;
import com.imageline.FLM.FlmPicker;
import com.imageline.FLM.FlmSheet;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;

/**
 * 插件入口（`dex` 运行时契约：public 无参构造 + handle/onLoad/onUnload）。
 *
 * <p>这个包把汉化版 4.0.0 的两个功能搬过来：
 * <ul>
 *   <li><b>音频转换</b> —— 选一批音频 → 转成 MP3/WAV/FLAC/OGG/OPUS/M4A</li>
 *   <li><b>视频音频提取</b> —— 选视频 → 只取音轨，落成同样的格式</li>
 * </ul>
 * 两者共用一条流水线（ffmpeg 的 {@code -vn}），和 4.0.0 完全一致。
 *
 * <h3>页面只有两个按钮</h3>
 * 用户口径 2026-11-04：「文件转换面板只有 2 个按钮（一个选择音频，一个选择视频）。
 * 点击后选择好（支持多选）进入转换面板。选择格式/输出目录都在转换面板里」。
 * 所以格式、目录、自检全部搬进 {@link Panel}；这一页只留"选音频 / 从视频提取"。
 *
 * <h3>没有前置就整页不显示</h3>
 * `ui/main.json` 用一个 {@code when} 容器按 `data.codec` 分支：没装前置插件
 * `flm.codec` 时那两个按钮**根本不建**，只显示一段"去装前置"的说明 + 一个「重新检测」。
 * 这是全项目唯一"重建页面"的正当理由（控件集合真的变了），由 {@code refresh} 返回
 * {@code {"reload":true}} 触发。
 */
public final class Main {

    private static final String TAG = "FlmConvert";
    public static final String VER = "1.0.0";

    /** 输出目录默认落在 files/ 下的这一层（4.0.0 的 `My Samples`）。 */
    private static final String DEF_SUB = "My Samples";

    private static Main sInst;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private String packId = "";
    private String dir = "";
    private String dataDir = "";

    public Main() {
    }

    /* ================================================================ 生命周期 */

    public void onLoad(String ctxJson) {
        sInst = this;
        try {
            JSONObject o = new JSONObject(ctxJson == null ? "{}" : ctxJson);
            packId = o.optString("packId", "");
            dir = o.optString("dir", "");
            dataDir = o.optString("dataDir", "");
        } catch (Throwable t) {
            android.util.Log.w(TAG, "ctx 解析失败", t);
        }
        Store.load(dataDir.length() == 0 ? null : new File(dataDir), defOut());
        /* 老设置可能指向 /sdcard 别处（这一版把输出目录收窄到 files/ 之下）：对不上就回默认 */
        File root = filesRoot();
        if (root != null && checkDirStatic(new File(Store.outDir)) != null) {
            Store.outDir = defOut();
            Store.save();
        }
        /* 存的格式现在引擎不支持（前置被停用/卸载）：落到能用的那个，别让界面说谎 */
        if (!Engines.pick().supports(Store.fmt)) {
            Store.fmt = fallbackFmt();
            Store.save();
        }
    }

    public void onUnload() {
        try {
            /* 转换线程不能留着继续跑（安全 M3）：请求它在当前文件后收手 */
            Panel.requestStop();
            Panel.closeIfOpen();
        } catch (Throwable ignored) {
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
            if ("engine".equals(o)) return engine();
            if ("formats".equals(o)) return formats();
            if ("dirs".equals(o)) return dirs();
            if ("set.fmt".equals(o)) return setFmt(a);
            if ("set.outdir".equals(o)) return setOutDir();
            if ("pick.audio".equals(o)) return pick(false);
            if ("pick.video".equals(o)) return pick(true);
            if ("selftest".equals(o)) return selftest();
            if ("refresh".equals(o)) return refresh();
            if ("close".equals(o)) {
                ui.post(new Runnable() {
                    public void run() {
                        Panel.closeIfOpen();
                    }
                });
                return okToast("已关闭");
            }
            return err("没有这个 op：" + o);
        } catch (Throwable t) {
            android.util.Log.e(TAG, "op " + o + " 抛异常", t);
            return err(String.valueOf(t));
        }
    }

    /* ================================================================ 各个 op */

    private String ping() {
        /* 便宜版：只报"前置插件在不在"，不装载 ffmpeg（ping 会被探针/面板页反复调） */
        boolean api = Codec.installed();
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("pong", true);
            o.put("ver", VER);
            o.put("runtime", "dex");
            o.put("api", api);
            o.put("codec", api);
            o.put("engine", api ? "flm.codec" : "none");
            o.put("formats", api ? Fmt.KEYS.length : 0);
            o.put("outDir", Store.outDir);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /** 页面数据源（`ui/main.json` 里的 {key} 模板从这里取）。 */
    private String data() {
        boolean has = Codec.installed();
        JSONObject o = new JSONObject();
        try {
            /* when 容器的判据：没前置 → 两个按钮整组不建，只留提示 */
            o.put("codec", has ? "1" : "0");
            o.put("desc", has ? "输出 MP3 / WAV / FLAC / OGG / OPUS / M4A" : "");
            o.put("fmt", Store.fmt);
            o.put("fmtTxt", Fmt.name(Store.fmt));
            o.put("outTxt", shortPath(Store.outDir));
            o.put("outDir", Store.outDir);
            o.put("note", has ? "可多选；视频只取音轨。" : "");
            o.put("needCodec", has ? "" : needCodecText());
            o.put("fmt5", has ? "1" : "0");
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    private static String needCodecText() {
        return "缺少转码引擎 flm.codec。\n"
                + "在「面板 → 插件」导入 flm.codec.7z，然后点下方「重新检测」。";
    }

    private String engine() {
        Eng e = Engines.pick();
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("label", e.label());
            o.put("status", Engines.statusDeep());   /* 显式查询：这里才真加载引擎 */
            o.put("codecInstalled", Codec.installed());
            o.put("ready", Codec.loaded());
            o.put("why", Codec.why());
            o.put("fmt", Store.fmt);
            o.put("outDir", Store.outDir);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    private String formats() {
        Eng e = Engines.pick();
        JSONObject o = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < Fmt.KEYS.length; i++) {
                JSONObject f = new JSONObject();
                f.put("k", Fmt.KEYS[i]);
                f.put("name", Fmt.NAMES[i]);
                f.put("ok", e.supports(Fmt.KEYS[i]));
                arr.put(f);
            }
            o.put("ok", true);
            o.put("fmt", Store.fmt);
            o.put("formats", arr);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /** 输出目录候选：`files/` 下的子目录（转换面板那根横栏的数据源，也方便探针核对）。 */
    private String dirs() {
        JSONObject o = new JSONObject();
        try {
            File root = filesRoot();
            o.put("ok", root != null);
            o.put("root", root == null ? "" : root.getAbsolutePath());
            o.put("cur", Store.outDir);
            JSONArray arr = new JSONArray();
            if (root != null) {
                ArrayList<File> ds = listDirs(root);
                for (int i = 0; i < ds.size(); i++) {
                    JSONObject d = new JSONObject();
                    d.put("name", ds.get(i).getName());
                    d.put("path", ds.get(i).getAbsolutePath());
                    arr.put(d);
                }
            }
            o.put("items", arr);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("err", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    private String setFmt(JSONObject a) {
        /* chips 派发的是 {"key":…}，按钮派发可能给 {"value":…}，两个都认 */
        String f = a.optString("key", a.optString("fmt", a.optString("value", "")));
        if (!Fmt.valid(f)) return err("不支持的格式：" + f);
        /* 引擎不支持就别让它选上（logic #7：老宿主上主页 chips 不能骗人） */
        Eng e = Engines.pick();
        if (!e.supports(f)) {
            return err("缺少转码引擎，「" + Fmt.name(f) + "」不可用");
        }
        Store.fmt = Fmt.norm(f);
        Store.save();
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("fmt", Store.fmt);
            o.put("toast", "输出格式：" + Fmt.name(Store.fmt));
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /**
     * 改输出目录（页面已经不提供这个入口，保留给探针/兼容）。
     * 规则和转换面板里的「＋ 新建」一致：只能落在 `files/` 之下。
     */
    private String setOutDir() {
        final Activity act = act();
        if (act == null) return err("面板未就绪");
        /* ★ 转换面板自己也挂在 overlayShow 上，而 FlmSheet 内部走 overlayShowModal —
           它的第一句 overlayHide() 会把转换面板的宿主摘掉，面板就此变成僵尸（审查 S1）。
           目录在转换面板里直接点胶囊改，这个 op 只给探针/无面板场景用。

           ★ 守卫必须在 run() **里面**再判一次：插件已经验活（Panel.isOpen 问的是
           「宿主还挂在树上吗」），但从这里 post 到真正弹框之间还隔着一轮消息。 */
        if (Panel.isOpen()) {
            return err("转换面板开着，请在面板内切换目录");
        }
        ui.post(new Runnable() {
            public void run() {
                if (Panel.isOpen()) {
                    toast("转换面板开着，请在面板内切换目录");
                    return;
                }
                try {
                    final File root = filesRoot();
                    if (root == null) {
                        toast("输出根目录不可用");
                        return;
                    }
                    final android.widget.EditText in =
                            FlmSheet.input("例如 " + DEF_SUB, DEF_SUB, true);
                    FlmSheet.form("新建输出目录", in, "创建", new FlmSheet.FormCheck() {
                        public String check() {
                            String v = in.getText() == null ? "" : in.getText().toString().trim();
                            if (v.length() == 0) return "目录名不可为空";
                            if (v.indexOf('/') >= 0) return "目录名不可含 /";
                            File f = new File(root, v);
                            String bad = checkDirStatic(f);
                            if (bad != null) return bad;
                            Store.outDir = f.getAbsolutePath();
                            Store.save();
                            return null;
                        }
                    }, new Runnable() {
                        public void run() {
                            toast("输出目录：" + shortPath(Store.outDir));
                        }
                    });
                } catch (Throwable t) {
                    toast("打开输入框失败：" + t);
                }
            }
        });
        return okToast("打开输出目录选择…");
    }

    /** 选文件 → 选完开转换面板。整段扔主线程，handle 立刻返回。 */
    private String pick(final boolean video) {
        final Activity act = act();
        if (act == null) return err("面板未就绪");
        /* 用户口径：没装前置就整个别开（面板也不显示），直接说缺什么 */
        if (!Codec.installed()) {
            return err("缺少转码引擎 flm.codec");
        }
        /* ★ 面板开着时不许再起选择器：FlmPicker 内部也是 overlayShow，它的第一句
           overlayHide() 会把转换面板的宿主摘掉（同 S1 那类病）。僵尸面板不算开着
           —— Panel.isOpen() 已经验活，所以这里不会把用户永久挡在外面。 */
        if (Panel.isOpen()) {
            return err("转换面板开着，请在面板内选择文件");
        }
        ui.post(new Runnable() {
            public void run() {
                if (Panel.isOpen()) {
                    toast("转换面板开着，请在面板内选择文件");
                    return;
                }
                boolean opened = Pick.open(act, video, new FlmPicker.Callback() {
                    public void onPicked(ArrayList<String> paths) {
                        if (paths == null || paths.isEmpty()) return;
                        final ArrayList<File> fs = new ArrayList<File>();
                        for (int i = 0; i < paths.size(); i++) {
                            String p = paths.get(i);
                            if (p == null) continue;
                            File f = new File(p);
                            if (f.isFile()) fs.add(f);
                        }
                        if (fs.isEmpty()) {
                            toast("所选项目不是文件");
                            return;
                        }
                        /* 选择器自己会关（onClose → overlayClose）；**等它真的退场**再铺我们的面板，
                           否则 overlayShow 第一句 overlayHide() 会把还在滑出的选择器瞬间摘掉。 */
                        openPanelWhenFree(act, fs, 30);
                    }
                });
                if (!opened) toast("文件选择器打开失败");
            }
        });
        return okToast(video ? "选择视频…" : "选择音频…");
    }

    /**
     * 等选择器**真的退场完**再铺转换面板。
     *
     * ★ 不能用固定延迟（上一版写死 320ms）：退场是 {@code drawerOut(300)}，而那个 300 会被
     * 「动画速度」档缩放（70% 档 = 428ms）。固定值一跨过边界，{@code overlayShow()} 就会把
     * 还在滑出的选择器 {@code removeView} 掉 —— 用户看到的是「选择器啪一下没了」。
     *
     * 判据用**已保名的** {@code FlmPanel.hasOverlay()}：它内部还会 {@code findViewWithTag}，
     * 所以退场动画期间（host 还在树上）依然返回 true，动画收尾 removeView 之后才变 false。
     * 上限 30 次 × 50ms = 1.5s，超时就硬开，别把用户卡死。
     */
    private void openPanelWhenFree(final Activity act, final ArrayList<File> fs, final int tries) {
        boolean busy;
        try {
            busy = FlmPanel.hasOverlay();
        } catch (Throwable t) {
            busy = false;
        }
        if (!busy || tries <= 0) {
            Panel.show(act, fs, Engines.pick());
            return;
        }
        ui.postDelayed(new Runnable() {
            public void run() {
                openPanelWhenFree(act, fs, tries - 1);
            }
        }, 50);
    }

    /**
     * 引擎自检：替前置插件跑一次 `engine.selftest`（它自己会造 1 秒 440Hz 测试音再转）。
     * 页面已经不提供这个按钮了，留着给探针和排障用。
     */
    private String selftest() {
        if (Panel.isRunning()) {
            return "{\"ok\":false,\"err\":\"转换进行中，完成后可自检\"}";
        }
        if (!Codec.installed()) {
            return "{\"ok\":false,\"err\":\"缺少转码引擎 flm.codec\"}";
        }
        JSONObject o = new JSONObject();
        try {
            /* ★ 别再手搓 callJson（它回的是包装层，插件回包在 data/text 里，
               见 Codec.call 的注释）。统一走 Codec.selftest。 */
            JSONObject r = Codec.selftest(Store.fmt);
            if (r == null) {
                o.put("ok", false);
                o.put("err", "flm.codec 没响应：" + Codec.why());
            } else {
                o.put("ok", r.optBoolean("ok"));
                o.put("fmt", Store.fmt);
                o.put("size", r.optLong("size", 0));
                o.put("ms", r.optLong("ms", 0));
                if (!r.optBoolean("ok")) o.put("err", r.optString("err", "未知原因"));
                else o.put("toast", "自检通过：" + Fmt.name(Store.fmt) + " "
                        + (r.optLong("size", 0) / 1024) + " KB / " + r.optLong("ms", 0) + " ms");
            }
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("err", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /**
     * 「重新检测」：装完前置回来点它。
     * `reload:true` 让宿主重建这一页 —— 这样 `when` 容器会按新的 codec 值重新求值，
     * 两个按钮才真的出现在控件树里（不是 setVisibility 那种假显示）。
     */
    private String refresh() {
        boolean has = Codec.installed();
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("reload", true);
            o.put("codec", has);
            /* ★ 必须用 "toast"：面板只认这个键，没有它就会用兜底文案「完成」弹一个气泡，
               把真正的提示顶掉（契约 §1.4）。 */
            o.put("toast", has ? "引擎就绪" : "未检测到 flm.codec");
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /* ================================================================ 目录 */

    /** `files/` 目录（= /storage/emulated/0/Android/data/com.imageline.FLM/files）。 */
    static File filesRoot() {
        try {
            Activity a = act();
            if (a == null) return null;
            File d = a.getExternalFilesDir(null);
            if (d != null) return d;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 输出目录候选：`files/` 下的子目录。
     * `My Samples` 永远排第一（4.0.0 的默认输出目录，不存在就建出来），其余按名字排。
     */
    static ArrayList<File> listDirs(File root) {
        ArrayList<File> out = new ArrayList<File>();
        if (root == null) return out;
        File def = new File(root, DEF_SUB);
        try {
            if (!def.isDirectory()) def.mkdirs();
        } catch (Throwable ignored) {
        }
        if (def.isDirectory()) out.add(def);
        File[] ch = null;
        try {
            ch = root.listFiles();
        } catch (Throwable ignored) {
        }
        if (ch == null) return out;
        ArrayList<File> rest = new ArrayList<File>();
        for (int i = 0; i < ch.length; i++) {
            File f = ch[i];
            if (f == null || !f.isDirectory()) continue;
            String n = f.getName();
            if (n == null || n.length() == 0 || n.startsWith(".")) continue;
            if (n.equals(DEF_SUB)) continue;
            rest.add(f);
        }
        Collections.sort(rest, new Comparator<File>() {
            public int compare(File a, File b) {
                String x = a.getName(), y = b.getName();
                return x == null ? -1 : (y == null ? 1 : x.compareToIgnoreCase(y));
            }
        });
        out.addAll(rest);
        return out;
    }

    /**
     * 输出目录的白名单校验（安全审查 M6 + 2026-11-04 用户口径）：
     * **只允许 `files/` 之下**（`/storage/emulated/0/Android/data/com.imageline.FLM/files/**`），
     * 而且真的可写。以前收整个 `/sdcard`，填 `..`、填只读路径都能存进设置。
     *
     * @return null = 通过；否则是给用户看的原因
     */
    static String checkDirStatic(File f) {
        if (f == null) return "目录为空";
        File root = filesRoot();
        if (root == null) return "输出根目录不可用";
        if (f.exists() && !f.isDirectory()) return "路径指向文件，不是目录";
        String can, rcan;
        try {
            can = f.getCanonicalPath();
            rcan = root.getCanonicalPath();
        } catch (Throwable t) {
            return "路径解析失败：" + t;
        }
        if (!can.equals(rcan) && !can.startsWith(rcan + File.separator)) {
            return "须位于 " + rcan + " 之下";
        }
        if (!f.exists() && !f.mkdirs()) return "创建目录失败：" + can;
        if (!f.canWrite()) return "目录不可写：" + can;
        return null;
    }

    /* ================================================================ 小工具 */

    private static Activity act() {
        try {
            return FlmPanel.act();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 默认输出目录：`files/My Samples`（和 4.0.0 一致）。 */
    private static String defOut() {
        File root = filesRoot();
        if (root != null) return new File(root, DEF_SUB).getAbsolutePath();
        return "/storage/emulated/0/Android/data/com.imageline.FLM/files/" + DEF_SUB;
    }

    /** 引擎不支持当前格式时落到哪个：没前置就只有 WAV 这一条路。 */
    private static String fallbackFmt() {
        Eng e = Engines.pick();
        for (int i = 0; i < Fmt.KEYS.length; i++) {
            if (e.supports(Fmt.KEYS[i])) return Fmt.KEYS[i];
        }
        return "wav";
    }

    private static String shortPath(String p) {
        if (p == null) return "";
        String s = p;
        String pre = "/storage/emulated/0";
        if (s.startsWith(pre)) s = s.substring(pre.length());
        if (s.startsWith("/")) s = s.substring(1);
        return s;
    }

    private static void toast(String s) {
        try {
            FlmPanel.toast(s);
        } catch (Throwable ignored) {
        }
    }

    /** 面板的动作回包：必须带 {@code toast}，否则宿主会用兜底文案「完成」弹一个气泡。 */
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
