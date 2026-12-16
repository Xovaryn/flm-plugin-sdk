package com.flm.pet;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;

/**
 * 桌宠插件（{@code flm.pet}）的入口 —— 契约就是面板 dex 运行时那四个方法。
 *
 * <p>运行时选择：**dex**。桌宠要一个能盖在面板之上、全屏移动、每 16ms 自己画一帧的 View，
 * 还要放挣脱音效；`ui`（纯 JSON 页面）和 `exec`（外部进程）都做不到，`js` 拿不到 View。
 *
 * <p>线程：`handle` 由面板在**后台线程**调用，所以凡是碰 View 的都 post 到主线程；
 * 方法本身立刻返回（超时 8 秒会被停用，不能在 handle 里等 UI）。
 *
 * <h3>Q10：每个 op 都要带一句人话</h3>
 * 以前返回 {@code {"ok":true,"active":"水果娘"}}，面板把整个 JSON 弹给用户看。
 * 现在面板优先读返回值里的 {@code toast} 字段，所以**每个动作都要写一句中文**，
 * 简短、不带 JSON、不堆参数。失败时写 {@code err}（面板在 ok=false 时会读它）。
 */
public final class Main {

    private static Main sInst;

    private Store store;
    private PetLayer layer;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private String dataDirPath = "";
    private String packDirPath = "";
    private String err = "";

    /* ============================================================ 契约 */

    public void onLoad(String ctxJson) {
        sInst = this;
        try {
            JSONObject ctx = new JSONObject(ctxJson == null ? "{}" : ctxJson);
            packDirPath = ctx.optString("dir", "");
            dataDirPath = ctx.optString("dataDir", "");
            /* ★ 走带数据自己读（契约 §四）：hook 照旧把 32 字节写进 <files>/flm_transport.bin，
               桌宠不再 import 宿主里的 FlmTransport。放在 new Store 之前，
               这样即使 Store/图层那边出问题，跟拍这条链也已经起来了。 */
            startTransport();
            store = new Store(new File(packDirPath), new File(dataDirPath));
            store.loadSettings();
            layer = new PetLayer(store);
            /* 旧面板导过桌宠的用户：第一次装载时把那些包搬过来（只读旧目录、只拷图片/音频） */
            try {
                int n = store.migrateLegacy();
                if (n > 0) android.util.Log.i(Store.TAG, "从旧面板迁移了 " + n + " 个桌宠");
            } catch (Throwable t) { }
        } catch (Throwable t) {
            err = "onLoad: " + t;
            android.util.Log.e(Store.TAG, "桌宠插件装载失败", t);
        }
        startWatchdog();
    }

    /**
     * 起读走带的那条后台线程（{@link Transport}）。
     *
     * <p>锚点优先用 {@code ctx.dataDir}（{@code <files>/flm_packs/<包id>/data}）；
     * **老宿主不给 dataDir 时退回包根 {@code ctx.dir}** —— {@code Transport} 自己会往上找
     * {@code files/}，两条路都能到 {@code flm_transport.bin}，所以这里不用判断层级。
     * 两个都没有就什么都不起：桌宠照常显示，只是不跟拍（绝不因为读不到走带数据就不显示）。
     */
    private void startTransport() {
        try {
            File anchor = null;
            if (dataDirPath != null && dataDirPath.length() > 0) anchor = new File(dataDirPath);
            else if (packDirPath != null && packDirPath.length() > 0) anchor = new File(packDirPath);
            if (anchor != null) Transport.start(anchor);
        } catch (Throwable t) { }
    }

    /**
     * 看门狗：每 1.2 秒确认一次「该在的桌宠在不在」，不在就自己挂回去。
     *
     * <p>为什么需要它（这是实测踩到的，不是防御性编程）：
     * 桌宠挂在面板的全屏浮层（{@code FlmPanel.rootLayer()}）上，而面板**会重建那个浮层**
     * —— 换主题、换边、面板收起再展开、插件重载（`packReload`）、系统 insets 变化，都会。
     * 浮层一换，我们那条 layer 就跟着它的旧父容器一起被摘掉，但 {@code PetLayer} 这边
     * 还以为自己挂着（{@code root != null}），于是：**画面上的桌宠没了，而且再也不会自己回来**，
     * 用户必须打开面板点一次「显示」。
     *
     * <p>判据用 {@code root.isAttachedToWindow()} 而不是"父容器是谁"：面板重建后旧 root
     * 可能还留着 parent 引用，但它已经不在窗口上了 —— 只有这个条件能同时覆盖
     * "被摘掉"和"父容器被换掉"两种情况。
     */
    private void startWatchdog() {
        ui.postDelayed(new Runnable() {
            public void run() {
                try {
                    if (sInst == Main.this && store != null && store.enabled && layer != null
                            && !layer.attachedDeep()) {
                        android.util.Log.i(Store.TAG, "看门狗：桌宠不在窗口上，重新挂载");
                        layer.attach();
                    }
                } catch (Throwable t) { }
                if (sInst == Main.this) ui.postDelayed(this, 1200);
            }
        }, 1500);
    }

    public void onUnload() {
        try { Transport.stop(); } catch (Throwable t) { }
        try {
            ui.post(new Runnable() {
                public void run() { if (layer != null) layer.detach(); }
            });
        } catch (Throwable t) { }
        sInst = null;
    }

    public String handle(String op, String argsJson) {
        JSONObject args;
        try { args = new JSONObject(argsJson == null || argsJson.length() == 0 ? "{}" : argsJson); }
        catch (Throwable t) { args = new JSONObject(); }
        JSONObject ev = args.optJSONObject("event");
        if (ev == null) ev = new JSONObject();
        if (op == null) op = "";
        /* ★ 允许 `pet.xxx` 和 `xxx` 两种写法：文件桥/面板里有些通用 op（state、show、hide、toggle…）
           已经被面板自己占了，插件必须能用一个不撞车的名字 —— 前缀在这里统一剥掉，实现里只有一份。 */
        if (op.startsWith("pet.")) op = op.substring(4);

        try {
            if (store == null) return errJson("启动失败：" + err);
            if (op.equals("ping")) return okT("就绪").put("pong", 1).put("ver", Ver.VERSION).toString();
            if (op.equals("boot")) return boot();
            if (op.equals("state")) return state().toString();
            if (op.equals("data")) return data(args).toString();
            if (op.equals("doc")) return openDoc();
            if (op.equals("show")) return setVisible(true);
            if (op.equals("hide")) return setVisible(false);
            if (op.equals("toggle")) return setVisible(!layer.isVisible());
            /* ---- Q3：大小（live = 拖动中，只有落定才换档 + 存盘） ---- */
            if (op.equals("setSize")) return setSize(intOf(ev, args, "size"), ev.optBoolean("live", false));
            /* ---- 2026-11-02：屏幕上放几只（1..8）+ 这个包换另一套动画 ---- */
            if (op.equals("setCount")) return setCount(intOf(ev, args, "count"),
                    ev.optBoolean("live", false) || args.optBoolean("live", false));
            if (op.equals("setCountLive")) return setCount(intOf(ev, args, "count"), true);
            if (op.equals("useClip")) {
                String cid = strAny(ev, args, "id");
                if (cid.length() == 0) cid = strAny(ev, args, "file");  /* gallery 派 file */
                if (cid.length() == 0) cid = strAny(ev, args, "key");   /* chips 派 key */
                return useClip(cid);
            }
            if (op.equals("setSizeLive")) return setSizeLive(intOf(ev, args, "size"));
            /* ---- Q4 / Q6：速度倍数、模式、手动 BPM ---- */
            if (op.equals("setShown")) return setVisible(boolOf(ev, args));
            if (op.equals("setAutoBpm")) return setAutoBpm(boolOf(ev, args));
            if (op.equals("setAutoPlay")) return setAutoPlay(boolOf(ev, args));
            if (op.equals("setBpmMul")) return setBpmMulEvt(ev, args);
            if (op.equals("setMode")) return setModeEvt(ev, args);
            if (op.equals("setManualBpm")) return setManualBpm(intOf(ev, args, "bpm"));
            /* ---- 老 op（面板不再用，但文件桥/老页面还在调） ---- */
            if (op.equals("setFollow")) return setMode(boolOf(ev, args) ? Store.MODE_AUTO : Store.MODE_MANUAL);
            if (op.equals("toggleFollow")) return setMode(store.isManual() ? Store.MODE_AUTO : Store.MODE_MANUAL);
            if (op.equals("setOffset")) return setOffset(intOf(ev, args, "ms"));
            if (op.equals("usePack")) return usePack(pickId(ev, args));
            if (op.equals("delPack")) return delPack(pickId(ev, args));
            if (op.equals("importPack")) return importPack(pickFile(ev, args));
            /* ---- Q9：长按菜单 / 描述 / 所有帧 / 导出 ---- */
            if (op.equals("petMenu")) return petMenu(pickId(ev, args));
            if (op.equals("packInfo")) return packInfo(pickId(ev, args));
            if (op.equals("frames")) return frames(pickId(ev, args));
            if (op.equals("exportPack")) return exportPack(pickId(ev, args));
            if (op.equals("scanPacks")) {
                JSONArray a = store.scanDownload();
                foundCache = a;
                foundAt = SystemClock.uptimeMillis();
                return okT("扫描完成 · " + a.length() + " 个包").put("found", a).toString();
            }
            if (op.equals("migrate")) {
                int n = store.migrateLegacy();
                return okT(n > 0 ? "迁移 " + n + " 只" : "无待迁移").put("migrated", n).toString();
            }
            if (op.equals("saveExpr")) return saveExpr(strAny(ev, args, "text"));
            if (op.equals("clearExpr")) return saveExpr("");
            if (op.equals("checkExpr")) return checkExpr(strAny(ev, args, "text"));
            if (op.equals("beatmap")) return beatmap();
            if (op.equals("reload")) {
                ui.post(new Runnable() { public void run() { layer.reload(); } });
                return okT("已刷新").put("reloaded", 1).toString();
            }
            if (op.equals("selftest")) return selftest();
            if (op.equals("dev")) return dev(strAny(ev, args, "cmd"), args);
            return errJson("未知操作");
        } catch (Throwable t) {
            return errJson("操作失败：" + t);
        }
    }

    /* ============================================================ 各 op */

    /** 插件自启动：进 App 就把桌宠摆出来（受设置里的开关约束）。 */
    private String boot() throws Exception {
        /* ★ 先把页面描述按当前包现生成一份（有几套动画就有几个胶囊）。
           放在 enabled 判断**之前**：就算桌宠是关着的，用户点进面板也该看到正确的控件。 */
        PetPack ap = null;
        try { ap = store.active(); } catch (Throwable t) { }
        try { UiGen.ensure(store, ap); } catch (Throwable t) { }
        /* 把当前包的实际解析结果打进日志。
           ★ 为什么要这一行：单动画包走的是 buildClips() 的"合成一套"回落分支，多动画包走
           clips[] 解析分支 —— 两条路都在主线程、失败只表现成"帧不对/不播"，光看界面分不出
           是哪儿错了（前几轮就是这么连猜四版的）。这里一次性把 包/动画/帧数/拍/循环/表达式/
           帧目录 全摊开，以后任何"动画不对"的反馈先看这一行。 */
        try { logPack(ap); } catch (Throwable t) { }
        if (!store.enabled) return okT("已停用").put("skipped", "disabled").toString();
        ui.post(new Runnable() {
            public void run() {
                if (!layer.attach()) {
                    /* 面板壳可能还没建好：自己退避重试（最多 20 秒） */
                    ui.postDelayed(new Runnable() {
                        public void run() { if (store.enabled) layer.attach(); }
                    }, 400);
                    return;
                }
                layer.setVisible(true);
            }
        });
        return okT("已启动").put("boot", 1).toString();
    }

    /** 把当前包解析出来的动画参数写一行日志（诊断用，见 boot() 里的说明）。 */
    private static void logPack(PetPack p) {
        if (p == null) { android.util.Log.i(Store.TAG, "包=空"); return; }
        PetPack.Clip c = p.clip();
        android.util.Log.i(Store.TAG, "包=" + p.name + " id=" + p.id
                + " 动画=" + p.clips.length + " 当前=「" + (c == null ? "-" : c.name) + "」"
                + " 帧=" + p.frames.length + "(播 " + p.playCount() + ")"
                + " 拍/轮=" + p.beatsPerLoop + " 循环=" + p.loopMode
                + " 表达式=" + (p.expr != null ? "有" : "无")
                + " 帧目录=" + (p.frameDir == null ? "-" : p.frameDir.getName()));
    }

    private String setVisible(final boolean on) throws Exception {
        ui.post(new Runnable() {
            public void run() { layer.setVisible(on); }
        });
        return okT(on ? "已显示" : "已隐藏").put("visible", on).toString();
    }

    /**
     * 大小。
     *
     * @param live 拖动中的实时回调（面板若把 liveAction 也派发到 setSize，这里兜住）
     */
    private String setSize(int s, boolean live) throws Exception {
        if (s <= 0) return errJson("参数缺失");
        if (live) return setSizeLive(s);
        final int v = Store.clampSize(s);
        ui.post(new Runnable() { public void run() { layer.setSize(v); } });
        store.size = v;
        store.saveSettings();
        return okT("尺寸 " + v).put("size", v).toString();
    }

    /**
     * Q3：拖动中的实时大小。**只改大小 + 立刻重绘**（契约 §2.1）：
     * 不动缓存、不换解码档位、不重算帧表、不存盘 —— 存盘和换档都留给松手那一次。
     */
    private String setSizeLive(int s) throws Exception {
        if (s <= 0) return errJson("参数缺失");
        final int v = Store.clampSize(s);
        ui.post(new Runnable() { public void run() { layer.setSizeLive(v); } });
        return okT("尺寸 " + v).put("size", v).put("live", true).toString();
    }

    /**
     * 桌宠数量（1..8）。
     *
     * @param live 拖动中：只改屏上数量 + 重绘，**不落盘**（松手才存）
     */
    private String setCount(int n, boolean live) throws Exception {
        final int v = Store.clampCount(n);
        ui.post(new Runnable() { public void run() { layer.setCount(v, live); } });
        if (!live) store.saveSettings();
        /* ★ 不返回 reload：改数量只是屏幕上多几只，页面上的东西一个都不用变。
           （最早为了刷顶部那行"N 只"加过 reload，结果松手时整页重建、手感断掉 —— 用户直接反馈了。
           那行文字现在也去掉了，包里不再有"数字要跟着变"的地方。） */
        return okT(v + " 只").put("count", v).toString();
    }

    /**
     * 换这个包的另一套动画（"播放工程"）。
     *
     * <p>参数 `id` 可以是 clip 的 id，也可以是它的下标（0 起）—— 面板的 gallery 派发的是 id，
     * 文件桥/脚本习惯给数字，两种都认。
     */
    private String useClip(String id) throws Exception {
        PetPack act = store.active();
        if (act == null) return errJson("无桌宠");
        if (act.clips.length <= 1) return errJson("仅一套动画");
        int i = -1;
        String hold = id == null ? "" : id.trim();
        try { if (hold.length() > 0) i = Integer.parseInt(hold); } catch (Throwable t) { }
        if (i < 0 || i >= act.clips.length) i = act.clipIndexById(hold);
        if (i < 0) return errJson("无此动画");
        final int fi = i;
        ui.post(new Runnable() { public void run() { layer.setClip(fi); } });
        store.setClipOf(act.id, act.clips[fi].id);
        store.saveSettings();
        /* ★ 2026-11-03 用户口径：「插件面板有个问题 —— 切换动画的时候面板会重载，
           但重载时 UI 又没消失，就在播放骨架动画……我认为并不用重载呀，只是切换桌宠动画」。
           换成 `reload:"soft"`：宿主会**保留旧页面淡出、新页面直接淡入**，
           不铺骨架、也不动滚动位置（胶囊高亮该更新还是更新，只是不再整壳重建）。 */
        /* ★ 2026-11-03 接口补齐（S14-1）之后：chips 的选中态**可 rebind** 了，
           所以切动画**一个字都不需要 reload** —— 宿主动作完会自动重取 data，
           rebind 把高亮就地改掉（不重建视图、不播骨架、旧页面一直在）。
           这条正是"插件接口做好了，插件就不用求宿主重建"的样子。 */
        return okT("切换到 " + act.clips[fi].name)
                .put("clip", act.clips[fi].id).put("clipIdx", fi).toString();
    }

    /** Q6：自动跟随 / 手动。 */
    /* 倍数滑块的 5 个档位（÷4 / ÷2 / ×1 / ×2 / ×4）与吸附逻辑只有一份，在
       Store.MUL_STEPS / Store.snapMul / Store.mulToStep —— 写入路径和读取路径必须同源，
       否则「拖到两端又弹回中间」会重演。 */
    private static double[] mulSteps() {
        return Store.MUL_STEPS;
    }

    private static int mulToStep(double mul) {
        return Store.mulToStep(mul);
    }

    /**
     * 倍数滑块派发。滑块给的是 **档位 0..4**（不是倍数本身），这里换成 0.25/0.5/1/2/4。
     *
     * <p>为什么用档位而不是直接给倍数：用户要的是「固定几档，÷4 / ÷2 / ×1 / ×2 / ×4」，
     * 而面板的 slider 只有 min/max/整数步进，没有"档位吸附"。给它 0..4 这五个整数，
     * 到手再查表 —— 显示上是"2 档"，实际含义是 ×2，两边都不别扭。
     * 同时保留老的 `{"mul":2}` 写法（文件桥 / 脚本还在用）。
     */
    private String setBpmMulEvt(JSONObject ev, JSONObject args) throws Exception {
        double mul;
        if (ev != null && ev.has("value")) {
            int st = (int) Math.round(ev.optDouble("value", 2));
            if (st < 0) st = 0;
            if (st > 4) st = 4;
            mul = mulSteps()[st];
        } else if (ev != null && ev.has("step")) {
            int st = ev.optInt("step", 2);
            if (st < 0) st = 0;
            if (st > 4) st = 4;
            mul = mulSteps()[st];
        } else {
            mul = numOf(ev, args, "mul", 1);
        }
        return setBpmMul(mul);
    }

    /** 「自动对齐 BPM」开关（toggle 派发 {on:bool}）。 */
    private String setAutoBpm(boolean on) throws Exception {
        store.autoBpm = on;
        store.saveSettings();
        /* ★ 两种模式下下面是两套不同的控件（倍数滑块 / BPM 滑块），
           不 reload 的话页面上会留着一套没用的。 */
        return okT(on ? "跟随 BPM" : "手动 BPM")
                .put("autoBpm", on).put("reload", true).toString();
    }

    /** 「自动检测播放」开关（toggle 派发 {on:bool}）。 */
    private String setAutoPlay(boolean on) throws Exception {
        store.autoPlay = on;
        if (on) {
            /* 切回自动：把所有只的手动播放状态清掉，免得下次切回手动时还在动 */
            store.manualPlaying = false;
            ui.post(new Runnable() { public void run() { if (layer != null) layer.clearManualPlay(); } });
        }
        store.saveSettings();
        /* 这条**不用 reload**：控件集合没变，变的只是下面那行说明和一个提示文字。 */
        return okT(on ? "跟随播放" : "手动播放")
                .put("autoPlay", on).toString();
    }

    /**
     * 切换自动/手动。两种入口都走这里：
     * <ul>
     *   <li>页面上那个**开关**（toggle 节点）派发 {@code event.on = true/false}；</li>
     *   <li>文件桥 / 老页面派发 {@code mode = "auto"|"manual"}。</li>
     * </ul>
     * 为什么开关用 on 而不是 mode：`FlmPackUi` 的 toggle 节点对所有插件都是同一个形状
     * （统一派发 `{on:bool}`），改它要动面板；在插件这边多认一种入参更省事。
     */
    private String setModeEvt(JSONObject ev, JSONObject args) throws Exception {
        String mode = strAny(ev, args, "mode");
        if (mode.length() == 0 && ev != null && ev.has("on")) {
            mode = ev.optBoolean("on", false) ? Store.MODE_AUTO : Store.MODE_MANUAL;
        }
        return setMode(mode);
    }

    private String setMode(String mode) throws Exception {
        boolean manual;
        if (Store.MODE_MANUAL.equals(mode)) manual = true;
        else if (Store.MODE_AUTO.equals(mode)) manual = false;
        else return errJson("模式非法");
        store.mode = manual ? Store.MODE_MANUAL : Store.MODE_AUTO;
        /* 老字段跟着走：别的地方（老页面 / 文件桥）还在读 autoFollow */
        store.autoFollow = !manual;
        store.saveSettings();
        /* ★ 必须让面板**重建页面**，不能只刷数据：
           自动模式和手动模式显示的是两套控件（when 节点按 isManual 求值），
           只刷新数据的话页面上还留着另一套的控件。 */
        return okT(manual ? "手动模式" : "自动模式")
                .put("mode", store.mode).put("reload", true).toString();
    }

    /**
     * Q4：BPM 倍率。吸附到 0.25 / 0.5 / 1 / 2 / 4 五档（其它值夹到最近的）。
     *
     * <p>★ 2026-11-04 修「四倍和除以四调不上」：这里以前是三段夹取
     * {@code <0.75→0.5, >1.5→2, 其余→1} —— 滑块给了 0.25 落到 0.5、给了 4.0 落到 2.0，
     * 于是两端永远调不到，松手后 {@code mulToStep} 又把滑块弹回中间档。
     * 现在统一走 {@link Store#snapMul}（和 loadSettings 同源）。
     */
    private String setBpmMul(double mul) throws Exception {
        if (!(mul > 0)) return errJson("倍率非法");
        double v = Store.snapMul(mul);
        store.bpmMul = v;
        store.saveSettings();
        return okT("倍率 " + store.bpmMulTxt())
                .put("bpmMul", v).put("txt", store.bpmMulTxt()).toString();
    }

    /** 手动模式 BPM（20..300）。 */
    private String setManualBpm(int bpm) throws Exception {
        if (bpm <= 0) return errJson("BPM 非法");
        int v = (int) Store.clamp(bpm, 20, 300);
        store.manualBpm = v;
        store.saveSettings();
        return okT("手动 BPM " + v).put("manualBpm", v).toString();
    }

    private String setOffset(int ms) throws Exception {
        int v = (int) Store.clamp(ms, -500, 500);
        store.offsetMs = v;
        store.saveSettings();
        return okT("偏移 " + (v > 0 ? "+" : "") + v + " ms").put("offsetMs", v).toString();
    }

    private String usePack(String id) throws Exception {
        /* 换包之后套数可能不一样，页面描述要跟着变（写在下面那行之前，重建页面时就读到新的） */
        try {
            PetPack np = store.find(id);
            if (np != null) { store.applySavedClip(np); UiGen.ensure(store, np); }
        } catch (Throwable t) { }
        if (id == null || id.length() == 0) return errJson("缺少 id");
        PetPack p = store.find(id);
        if (p == null) return errJson("未找到");
        final String fid = p.id;
        store.activeId = fid;
        store.saveSettings();
        ui.post(new Runnable() { public void run() { layer.setPackById(fid); } });
        /* ★ 2026-11-03 用户口径：「如果原来的桌宠没有多个动画，切到有多套动画的新桌宠，
           不刷新页面就找不到切换按钮」—— 因为页面是 `when hasClips` 条件渲染的，
           换包后必须重新求值。这里回 `reload:"soft"`（宿主走交叉淡入、不铺骨架），
           而不是 `true`（整壳重建会播骨架，用户明确反对）。 */
        return okT("切换到 " + nameOf(p)).put("active", fid).put("name", nameOf(p))
                .put("reload", "soft").toString();
    }

    private String delPack(String id) throws Exception {
        if (id == null || id.length() == 0) return errJson("缺少 id");
        PetPack p = store.find(id);
        if (p == null) return errJson("未找到");
        if (p.origin == 'b') return errJson("内置，不可删除");
        String nm = nameOf(p);
        Store.deleteDir(p.dir);
        if (id.equals(store.activeId)) {
            store.activeId = "";
            store.saveSettings();
            ui.post(new Runnable() { public void run() { layer.reload(); } });
        }
        return okT("已删除 " + nm).put("deleted", id).toString();
    }

    /** Q11：文件选择器给的就是绝对路径（ev.file），这里不用改协议。 */
    private String importPack(String path) throws Exception {
        if (path == null || path.length() == 0) return errJson("未选择文件");
        String name = "桌宠包";
        try {
            String id = store.importZip(new File(path));
            PetPack p = store.find(id);
            final String fid = id;
            ui.post(new Runnable() { public void run() { layer.setPackById(fid); } });
            JSONObject o = ok();
            o.put("id", id);
            if (p != null) {
                name = nameOf(p);
                o.put("name", p.name).put("frames", p.frameCount());
            }
            o.put("toast", p == null ? "已导入" : ("已导入 " + name + " · " + p.frameCount() + " 帧"));
            return o.toString();
        } catch (Throwable t) {
            String m = t.getMessage();
            return errJson("导入失败：" + (m == null || m.length() == 0 ? String.valueOf(t) : m));
        }
    }

    /* ---- Q9：长按抽屉 / 描述 / 所有帧 / 导出 ---- */

    /**
     * 长按桌宠格子 → 弹出菜单（面板的 showPackSheet 负责画，最多 6 项）。
     *
     * @return {@code {"ok":true,"toast":"…","sheet":{"title","sub","items":[{"text","action","args"}]}}}
     */
    private String petMenu(String id) throws Exception {
        PetPack p = (id == null || id.length() == 0) ? store.active() : store.find(id);
        if (p == null) return errJson("未找到");
        String au = authorOf(p);
        JSONArray items = new JSONArray();
        /* ★ 每一项都带一行小字（抽屉里的行，光有标题用户不知道会发生什么） */
        items.put(menuItem2("导出", "导出 zip", "pet.exportPack", p.id));
        items.put(menuItem2("详情", "作者 · 帧数 · 同步", "pet.packInfo", p.id));
        items.put(menuItem2("帧列表", p.frameCount() + " 帧", "pet.frames", p.id));
        /* 自带桌宠删不掉（跟着插件包签名走的），就别给一个点了报错的菜单项 */
        if (p.origin != 'b') items.put(menuItem2("删除", "不可恢复", "pet.delPack", p.id));

        JSONObject sheet = new JSONObject();
        sheet.put("title", nameOf(p));
        sheet.put("sub", (au.length() == 0 ? "" : "作者 " + au + " · ") + p.frameCount() + " 帧"
                + (p.origin == 'b' ? " · 内置" : " · 导入"));
        sheet.put("items", items);
        return ok().put("toast", "菜单：" + nameOf(p)).put("sheet", sheet).toString();
    }

    private static JSONObject menuItem(String text, String action, String id) {
        JSONObject it = new JSONObject();
        try {
            it.put("text", text);
            it.put("action", action);
            JSONObject a = new JSONObject();
            a.put("file", id);
            it.put("args", a);
        } catch (Throwable t) { }
        return it;
    }

    /** 同上，多一行小字副标题（抽屉里那种"标题 + 说明"的行）。 */
    private static JSONObject menuItem2(String text, String sub, String action, String id) throws Exception {
        JSONObject it = menuItem(text, action, id);
        it.put("sub", sub);
        return it;
    }

    /**
     * 「查看描述」：打开抽屉页 {@code ui/info.json}（比塞进 toast 强得多 —— 描述可以很长）。
     * 抽屉页的数据由 {@link #data(JSONObject)} 在 page=info 时给。
     */
    private String packInfo(String id) throws Exception {
        PetPack p = (id == null || id.length() == 0) ? store.active() : store.find(id);
        if (p == null) return errJson("未找到");
        store.viewId = p.id;
        String au = authorOf(p);
        return ok().put("toast", "作者 " + au + " · " + p.frameCount() + " 帧")
                .put("drawer", "info").toString();
    }

    /**
     * 「查看所有帧」：打开抽屉页 {@code ui/frames.json}。
     * 帧清单不在这里回（会很大），由抽屉页的 data(page=frames) 拿。
     */
    private String frames(String id) throws Exception {
        PetPack p = (id == null || id.length() == 0) ? store.active() : store.find(id);
        if (p == null) return errJson("未找到");
        store.viewId = p.id;
        return ok().put("toast", nameOf(p) + " · " + p.frameCount() + " 帧")
                .put("drawer", "frames").toString();
    }

    /** 导出：把桌宠目录重新打成 zip 放进 Download（用户能再导入回去 / 发给别人）。 */
    private String exportPack(String id) throws Exception {
        PetPack p = (id == null || id.length() == 0) ? store.active() : store.find(id);
        if (p == null) return errJson("未找到");
        try {
            File out = store.exportZip(p);
            return okT("已导出 " + out.getName())
                    .put("path", out.getAbsolutePath())
                    .put("size", out.length()).toString();
        } catch (Throwable t) {
            String m = t.getMessage();
            return errJson("导出失败：" + (m == null || m.length() == 0 ? String.valueOf(t) : m));
        }
    }

    /* ---- 表达式：面板不再调用（Q8：面板是加载器，不是创作器），实现保留给文件桥 ---- */

    private String saveExpr(String text) throws Exception {
        if (text == null) text = "";
        text = text.trim();
        if (text.length() > 0) {
            String e = Expr.check(text);
            if (e != null) return errJson("表达式错误：" + e);
        }
        store.exprOverride = text;
        /* ★ 只有**本次会话显式写过**才让它生效：老面板存进 settings.json 的值不会
           在升级后继续覆盖压缩包自带的表达式（Q8）。 */
        store.exprOverrideLive = text.length() > 0;
        store.saveSettings();
        ui.post(new Runnable() { public void run() { layer.reload(); } });
        return okT(text.length() == 0 ? "已恢复内置表达式" : "临时表达式已应用")
                .put("saved", text.length()).toString();
    }

    private String checkExpr(String text) throws Exception {
        String e = Expr.check(text == null ? "" : text);
        JSONObject o = ok();
        try {
            o.put("ok", e == null);
            o.put("err", e == null ? "" : e);
            o.put("toast", e == null ? "表达式有效" : ("表达式错误：" + e));
        } catch (Throwable t) { }
        return o.toString();
    }

    private String beatmap() throws Exception {
        PetPack p = store.active();
        if (p == null) return errJson("无桌宠");
        JSONObject o = okT("拍位就绪");
        o.put("pack", p.id);
        o.put("table", p.beatTable(store.effBpm(FlmBpm())));
        return o.toString();
    }

    private double FlmBpm() {
        try { return Transport.bpm > 0 ? Transport.bpm : 120; }
        catch (Throwable t) { return 120; }
    }

    private boolean FlmPlaying() {
        try { return Transport.live()
                && Transport.playing != 0; }
        catch (Throwable t) { return false; }
    }

    private String selftest() throws Exception {
        JSONObject o = okT("自检完成");
        try {
            o.put("ver", Ver.VERSION);
            o.put("dataDir", dataDirPath);
            o.put("packDir", packDirPath);
            o.put("packs", store.listAll().size());
            o.put("transport", new JSONObject(Transport.json()));
            o.put("exprOk", Expr.check("frame = floor(beat * 4) % 8") == null);
        } catch (Throwable t) {
            return errJson("自检失败：" + t);
        }
        return o.toString();
    }

    /**
     * 开发/验收用的小命令（不是给用户的功能）。只做两件无害的事：
     *   `panel` = 把侧栏面板展开（这样虚拟机/截图通道才拍得到面板与插件页）
     *   `page N` = 切到第 N 个 tab
     * 为什么放插件里：面板没展开时 `devSnapshot` 会回"面板建不起来"，
     * 而展开面板要长按半圆把手 —— 在自动化验收里很难稳定点到。
     */
    private String dev(String cmd, JSONObject args) throws Exception {
        final String c = cmd == null ? "" : cmd.trim();
        if (c.equals("panel")) {
            ui.post(new Runnable() {
                public void run() {
                    try { com.imageline.FLM.FlmPanel.expand(); } catch (Throwable t) { }
                }
            });
            return okT("面板已展开").put("dev", "panel").toString();
        }
        if (c.equals("escape")) {
            ui.post(new Runnable() {
                public void run() { if (layer != null) layer.triggerEscapeNow(); }
            });
            return okT("放了一次挣脱").put("dev", "escape").toString();
        }
        if (c.equals("hidepanel")) {
            ui.post(new Runnable() {
                public void run() {
                    try { com.imageline.FLM.FlmPanel.hide(); } catch (Throwable t) { }
                }
            });
            return okT("面板已收起").put("dev", "hidepanel").toString();
        }
        /* ★ 横竖屏热重载的验收入口（2026-11-03）：
           relayout = 强制跑一次幂等重排（不重启、不重载包，只按当前真实尺寸重算）；
           orient   = 只回当前几何/重排状态，不动任何东西。
           两个都不需要模拟转屏 —— 真机转屏会自己触发同一条代码路径（onSizeChanged / tick 兜底）。 */
        if (c.equals("relayout")) {
            ui.post(new Runnable() {
                public void run() {
                    if (layer != null) layer.forceRelayout("dev-relayout");
                }
            });
            /* 返回值只代表"请求已排队"：真正的完成看下一次 state() 里的 relayout.count/reason
               （重排必须在 UI 线程、等一次 layout，不能在这个后台 handle 里同步等）。 */
            return okT("已重排")
                    .put("dev", "relayout")
                    .put("reason", layer == null ? "" : layer.lastRelayoutReason())
                    .toString();
        }
        if (c.equals("orient") || c.equals("layout")) {
            JSONObject o = okT("当前布局");
            try { if (layer != null) o.put("layer", new JSONObject(layer.statusJson())); } catch (Throwable t) { }
            o.put("dev", c);
            return o.toString();
        }
        return errJson("未知命令");
    }

    /* ============================================================ data */

    /** 插件页数据（`data` op）。按 `page` 分三种：main / frames（抽屉）/ info（抽屉）。 */
    private JSONObject data(JSONObject args) {
        JSONObject o = new JSONObject();
        String page = args == null ? "" : args.optString("page", "");
        try {
            if ("frames".equals(page)) return dataFrames(o);
            if ("info".equals(page)) return dataInfo(o);
            return dataMain(o);
        } catch (Throwable t) {
            try { o.put("err", String.valueOf(t)); } catch (Throwable t2) { }
        }
        return o;
    }

    /** 主页面（ui/main.json）的键。 */
    private JSONObject dataMain(JSONObject o) throws Exception {
        PetPack act = store.active();
        double flmBpm = FlmBpm();
        double eff = store.effBpm(flmBpm);
        boolean live = false;
        double beat = 0;
        int playing = 0;
        try {
            live = Transport.live();
            beat = Transport.beat;
            playing = Transport.playing;
        } catch (Throwable t) { }

        o.put("bpm", live ? one(flmBpm) : "未读到");
        o.put("beat", live ? two(beat) : "—");
        o.put("playing", playing != 0 ? "播放" : "停止");
        o.put("follow", store.isManual() ? "手动" : "跟随");
        o.put("shown", layer != null && layer.isVisible() ? "显示中" : "已隐藏");
        o.put("sizeTxt", store.size + " px");
        o.put("offsetTxt", (store.offsetMs > 0 ? "+" : "") + store.offsetMs + " ms");
        o.put("packName", act == null ? "无桌宠" : act.name);
        o.put("frames", act == null ? "0" : String.valueOf(act.frameCount()));
        /* ★ 2026-11-01：表达式**彻底不进面板**。用户原话：「表达式你不要放在这个里面。
           而是固定写在压缩包里的，给开发者用的 —— 我们这个面板只是一个选择和调节，并不是开发。」
           所以 data 里也不再吐 exprTxt/exprSrc（页面根本不引用，吐了只会让人以为还有入口）。
           表达式照旧从 pet.json 的 animation.expr 读，逻辑在 PetPack/Expr，跟面板无关。 */
        o.put("packsN", String.valueOf(store.listAll().size()));
        o.put("ver", Ver.VERSION);
        o.put("fps", "60");

        /* ---- 契约 §2.2 新增的键 ---- */
        o.put("mode", store.isManual() ? "手动" : "自动跟随音乐");
        o.put("bpmTxt", one(eff) + " BPM");
        o.put("bpmMulTxt", store.bpmMulTxt());
        o.put("manualBpm", String.valueOf(store.manualBpm));
        /* ★ 滑块回填用**纯数字**（不是 "300 px"）：slider 节点的 value 写成 `{sizeVal}` 时，
           面板会把它当数字解析并回刷。没有这三个，用户把桌宠拖到 700 再关掉面板重开，
           滑块会显示回页面里写死的 300 —— 看起来像"我的设置丢了"。 */
        o.put("sizeVal", store.size);
        o.put("bpmVal", store.manualBpm);
        o.put("offsetVal", store.offsetMs);
        /* ★ `when` 条件节点用的键（见 ui/main.json）：自动模式只显示跟拍那一组，
           手动模式只显示手动 BPM 那一组。用 "0"/"1" 而不是 true/false —— 契约里
           `eq` 是字符串比较，两边都写字符串最不容易错。 */
        /* `when` 条件节点用：两个开关各自决定下面显示哪一组控件 */
        o.put("isManual", store.isManual() ? "1" : "0");
        o.put("isAutoBpm", store.autoBpm ? "1" : "0");
        o.put("autoOn", store.autoBpm ? "true" : "false");
        o.put("autoBpmOn", store.autoBpm ? "true" : "false");
        o.put("autoPlayOn", store.autoPlay ? "true" : "false");
        /* 倍数滑块（0..4 档）的回填值与文字 */
        o.put("shownOn", (layer != null && layer.isVisible()) ? "true" : "false");
        o.put("mulStep", mulToStep(store.bpmMul));
        o.put("mulLabel", store.bpmMulTxt());
        /* 「自动检测播放」下面那行说明，随开关变 */
        /* 面向用户的一句话（不要写"双击已屏蔽"这种开发术语） */
        /* 一句话，别超过一行的量（用户：UI 文字要简写，别像 AI 写的） */
        o.put("playHint", store.autoPlay
                ? "随工程播放"
                : "双击某一只，只有那只播");
        /* 引擎原始 BPM（不含倍数）—— 让用户一眼看出"引擎说是 256、我乘了 ÷2 才对"。 */
        o.put("flmBpmTxt", live ? (one(flmBpm) + " BPM") : "未读到");
        o.put("beatsPerLoop", act == null ? "2" : nice(act.beatsPerLoop));
        o.put("framesOfPack", act == null ? "0" : String.valueOf(act.frameCount()));

        /* ---- 2026-11-02：数量（1..8）与"这个包有几套动画" ---- */
        o.put("countVal", store.petCount);
        o.put("countTxt", store.petCount + " 只");
        int clipN = act == null ? 0 : act.clips.length;
        o.put("clipN", String.valueOf(clipN));
        /* `when` 条件节点用：0/1 字符串（契约里 eq 是字符串比较，两边都写字符串最不容易错） */
        o.put("hasClips", clipN > 1 ? "1" : "0");
        o.put("clipName", act == null || act.clip() == null ? "—" : act.clip().name);
        /* chips 的高亮靠它（配 clip id，不是下标 —— 下标会随套数变化错位） */
        o.put("clipNow", act == null ? "" : act.clipId());
        o.put("clipIdxTxt", act == null ? "0" : String.valueOf(act.activeClip + 1));
        /* 动画选择条（gallery 用，跟桌宠大板同一种结构） */
        JSONArray clips = new JSONArray();
        if (act != null) {
            for (int ci = 0; ci < act.clips.length; ci++) {
                PetPack.Clip c = act.clips[ci];
                JSONObject it = new JSONObject();
                it.put("name", c.name == null || c.name.length() == 0 ? ("动画 " + (ci + 1)) : c.name);
                it.put("sub", c.playCount() + " 帧 · " + nice(c.beatsPerLoop) + " 拍"
                        + ("forward".equals(c.loopMode) ? "" : " · " + c.loopMode));
                it.put("img", c.thumbPath());
                it.put("file", c.id);
                it.put("n", c.frames.length);
                it.put("active", ci == act.activeClip);
                clips.put(it);
            }
        }
        o.put("clips", clips);

        /* ---- Q9：桌宠大板（gallery 用）。img 是待机图的**绝对路径** ---- */
        JSONArray pets = new JSONArray();
        ArrayList<PetPack> all = store.listAll();
        for (int i = 0; i < all.size(); i++) {
            PetPack p = all.get(i);
            JSONObject it = new JSONObject();
            it.put("name", p.name == null || p.name.length() == 0 ? p.id : p.name);
            String au = p.author != null && p.author.trim().length() > 0 ? p.author.trim() : "未知";
            it.put("sub", "作者：" + au + (p.clips.length > 1 ? " · " + p.clips.length + " 套动画" : ""));
            /* 绝对路径；没有待机图就给空串（面板画"首字 + 描边框"的占位） */
            it.put("img", p.idle == null ? "" : p.idle.getAbsolutePath());
            it.put("file", p.id);
            it.put("n", p.frameCount());
            it.put("active", p.id.equals(store.activeId));
            pets.put(it);
        }
        o.put("pets", pets);
        /* found：扫到但还没导入的 zip（picker 用不到，留给"从 Download 直接选"的老页面） */
        o.put("found", foundCached());
        return o;
    }

    /** 抽屉页 ui/frames.json：所有帧的缩略清单。 */
    private JSONObject dataFrames(JSONObject o) throws Exception {
        PetPack p = viewPack();
        JSONArray arr = new JSONArray();
        o.put("packName", p == null ? "无桌宠" : p.name);
        if (p != null) {
            if (p.idle != null) arr.put(frameItem("待机", p.idle));
            for (int i = 0; i < p.frames.length && arr.length() < 240; i++) {
                arr.put(frameItem("帧 " + (i + 1), p.frameFile(i)));
            }
            for (int i = 0; i < p.dragFrames.length && arr.length() < 250; i++) {
                arr.put(frameItem("拖动 " + (i + 1), new File(p.imagesDir, p.dragFrames[i])));
            }
            if (p.dragFrames.length == 0 && p.drag != null && arr.length() < 250) {
                arr.put(frameItem("拖动", p.drag));
            }
            for (int i = 0; i < p.escapeFrames.length && arr.length() < 260; i++) {
                arr.put(frameItem("挣脱 " + (i + 1), p.escapeFile(i)));
            }
        }
        o.put("frames", arr);
        o.put("framesN", String.valueOf(arr.length()));
        return o;
    }

    private static JSONObject frameItem(String name, File f) {
        JSONObject it = new JSONObject();
        try {
            it.put("name", name);
            it.put("img", f == null ? "" : f.getAbsolutePath());
            it.put("file", f == null ? "" : f.getName());
        } catch (Throwable t) { }
        return it;
    }

    /** 抽屉页 ui/info.json：一个包的参数说明。 */
    private JSONObject dataInfo(JSONObject o) throws Exception {
        PetPack p = viewPack();
        if (p == null) {
            o.put("infoName", "无桌宠");
            return o;
        }
        o.put("infoName", p.name == null ? p.id : p.name);
        o.put("infoAuthor", p.author != null && p.author.trim().length() > 0 ? p.author : "未知");
        o.put("infoType", p.type == null ? "" : p.type);
        o.put("infoFrames", String.valueOf(p.frameCount()));
        o.put("infoPlay", String.valueOf(p.playCount()));
        o.put("infoLoop", "每 " + nice(p.beatsPerLoop) + " 拍走一轮");
        o.put("infoMode", p.frameMs > 0 ? ("固定 " + p.frameMs + " ms/帧") : "跟随");
        o.put("infoLoopMode", loopModeTxt(p.loopMode));
        o.put("infoDrag", p.dragFrames.length > 0
                ? (p.dragFrames.length + " 帧")
                : (p.drag != null ? "静帧" : "无"));
        o.put("infoEscape", p.escapeFrames.length + " 帧"
                + (p.escapeDragSec > 0 ? "（拖 " + (int) p.escapeDragSec + " s）" : ""));
        String src = p.exprSrc == null ? "" : p.exprSrc.trim();
        o.put("infoExpr", src.length() == 0 ? "（无，按拍取帧）" : src);
        o.put("infoOrigin", p.origin == 'b' ? "内置" : (p.origin == 'm' ? "旧版迁移" : "导入"));
        o.put("infoPath", p.dir == null ? "" : p.dir.getAbsolutePath());
        o.put("infoErr", p.err == null || p.err.length() == 0 ? "（无）" : p.err);
        o.put("infoSizeN", String.valueOf(p.frames.length + p.escapeFrames.length + p.dragFrames.length + 1));
        return o;
    }

    private static String loopModeTxt(String m) {
        if ("reverse".equals(m)) return "倒放";
        if ("pingpong".equals(m)) return "来回";
        if ("random".equals(m)) return "随机";
        return "正放";
    }

    /** 抽屉页在看的那个包：优先 viewId，回落到当前桌宠。 */
    private PetPack viewPack() {
        String v = store.viewId;
        if (v != null && v.length() > 0) {
            PetPack p = store.find(v);
            if (p != null) return p;
        }
        return store.active();
    }

    /* ---- 扫描结果缓存：/sdcard 是 FUSE，扫一次要几十到几百毫秒，而 data op 只有 1.5 秒预算。
       所以这里"先给缓存、后台再刷新"，第一次调用返回空数组，半秒后第二次就有内容了。 ---- */
    private JSONArray foundCache;
    private long foundAt;
    private volatile boolean scanning;

    private JSONArray foundCached() {
        long now = SystemClock.uptimeMillis();
        if (foundCache == null || now - foundAt > 30000) {
            if (foundCache == null) foundCache = new JSONArray();
            refreshFoundAsync();
        }
        return foundCache;
    }

    private void refreshFoundAsync() {
        if (scanning) return;
        scanning = true;
        new Thread(new Runnable() {
            public void run() {
                try {
                    JSONArray a = store.scanDownload();
                    foundCache = a;
                    foundAt = SystemClock.uptimeMillis();
                } catch (Throwable t) { }
                scanning = false;
            }
        }, "flm-pet-scan").start();
    }

    private JSONObject state() throws Exception {
        JSONObject o = okT("状态");
        o.put("ver", Ver.VERSION);
        o.put("enabled", store.enabled);
        o.put("size", store.size);
        o.put("sizeDp", Math.round(store.sizeDp * 10) / 10.0);
        o.put("autoFollow", store.autoFollow);
        o.put("offsetMs", store.offsetMs);
        o.put("active", store.activeId);
        o.put("expr", store.exprOverride);
        o.put("mode", store.mode);
        o.put("manualBpm", store.manualBpm);
        o.put("bpmMul", store.bpmMul);
        o.put("effBpm", Math.round(store.effBpm(FlmBpm()) * 10) / 10.0);
        o.put("playing", FlmPlaying());
        o.put("packs", store.listAll().size());
        /* 横竖屏热重载的核心排查字段（layer 里还有完整的每只坐标 / 可用区 / 重排原因）：
           验收只要看 orientation、screenW/H、sizeRequested/Effective、relayout.reason 四个就够。 */
        try {
            o.put("orientation", layer.isPortrait() ? "portrait" : "landscape");
            o.put("screenW", layer.screenWidthPx());
            o.put("screenH", layer.screenHeightPx());
            o.put("sizeRequested", layer.requestedSizePx());
            o.put("sizeEffective", layer.effectiveSizePx());
            o.put("lastRelayoutReason", layer.lastRelayoutReason());
            o.put("relayoutCount", layer.relayoutCount());
        } catch (Throwable t) { }
        o.put("layer", new JSONObject(layer.statusJson()));
        o.put("transport", new JSONObject(Transport.json()));
        return o;
    }

    /* ============================================================ 小工具 */

    private static JSONObject ok() {
        JSONObject o = new JSONObject();
        try { o.put("ok", true); } catch (Throwable t) { }
        return o;
    }

    /** ok + 一句给用户看的中文（Q10：面板优先读 toast，绝不把 JSON 弹给用户）。 */
    /** 自定义桌宠的写法文档（GitHub 公开仓库）。 */
    private static final String DOC_URL = "https://github.com/Xovaryn/flm-pet";

    /** 「查看桌宠的制作」：用系统默认浏览器打开仓库（不指定浏览器，ACTION_VIEW 交给系统）。 */
    private static String openDoc() {
        try {
            Class<?> fp = Class.forName("com.imageline.FLM.FlmPanel");
            final Object act = fp.getMethod("act").invoke(null);
            if (act == null) return errJson("面板没挂上");
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                public void run() {
                    try {
                        android.content.Context ctx = (android.content.Context) act;
                        android.content.Intent i = new android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(DOC_URL));
                        i.addCategory(android.content.Intent.CATEGORY_BROWSABLE);
                        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        /* 用「系统默认浏览器」：拿一个普通 https 地址问系统默认浏览器是谁，
                           再把仓库链接指定给它 —— 否则 github.com 的链接可能被 GitHub App 之类接走。 */
                        try {
                            android.content.Intent probe = new android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse("https://example.com/"));
                            probe.addCategory(android.content.Intent.CATEGORY_BROWSABLE);
                            android.content.pm.ResolveInfo ri = ctx.getPackageManager()
                                    .resolveActivity(probe, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
                            String pkg = (ri != null && ri.activityInfo != null)
                                    ? ri.activityInfo.packageName : null;
                            if (pkg != null && pkg.length() > 0) i.setPackage(pkg);
                        } catch (Throwable t) { }
                        ctx.startActivity(i);
                    } catch (Throwable t) { }
                }
            });
            return "{\"ok\":true}";
        } catch (Throwable t) {
            return errJson("打不开浏览器：" + t.getMessage());
        }
    }

    private static JSONObject okT(String toast) {
        JSONObject o = ok();
        try { o.put("toast", toast == null ? "" : toast); } catch (Throwable t) { }
        return o;
    }

    private static String errJson(String msg) {
        JSONObject o = new JSONObject();
        try {
            String m = msg == null ? "错误" : msg;
            o.put("ok", false);
            o.put("err", m);
            /* ★ 同一句话写三个地方，是因为面板可能有三条读它的路径：
               toast（契约 §1.4 新规则）> reason（现在 dispatchPackAction 失败分支读的是它）
               > err（文件桥的老约定）。少写一个，用户就会看到"什么都没发生"。 */
            o.put("toast", m);
            o.put("reason", m);
        } catch (Throwable t) { }
        return o.toString();
    }

    /** 名字兜底：pet.json 里没写 name 时用目录 id，别把 null 写到提示语里。 */
    private static String nameOf(PetPack p) {
        if (p == null) return "";
        if (p.name != null && p.name.trim().length() > 0) return p.name.trim();
        return p.id == null ? "" : p.id;
    }

    private static String authorOf(PetPack p) {
        if (p == null || p.author == null || p.author.trim().length() == 0) return "未知";
        return p.author.trim();
    }

    private static String one(double v) { return String.valueOf(Math.round(v * 10) / 10.0); }

    /** 整数就不带小数点：2.0 拍 → 2 拍（页面上"一轮 2.0 拍"很别扭）。 */
    private static String nice(double v) {
        if (v == Math.floor(v) && Math.abs(v) < 1e6) return String.valueOf((long) v);
        return two(v);
    }

    private static String two(double v) { return String.valueOf(Math.round(v * 100) / 100.0); }

    /**
     * 取字符串：先 event，再 args 顶层，最后看**页面节点里写死的 args**。
     *
     * <p>为什么要看节点的 args：页面 JSON 里 `{"type":"button","action":"pet.setBpmMul",
     * "args":{"mul":2}}` 这种"一个按钮一个固定参数"是最自然的写法，而面板派发按钮时
     * event 是空的（只有滑块/输入框才带值），参数只能从 {@code args.node.args} 里拿。
     */
    private static String strAny(JSONObject ev, JSONObject args, String key) {
        String s = ev.optString(key, "");
        if (s.length() > 0) return s;
        s = args.optString(key, "");
        if (s.length() > 0) return s;
        if (args.has(key)) { s = args.optString(key, ""); if (s.length() > 0) return s; }
        JSONObject na = nodeArgs(args);
        if (na != null) {
            s = na.optString(key, "");
            if (s.length() > 0) return s;
        }
        /* 老页面（Q8 之前）的表达式输入框：面板把改过的输入框塞在 event.inputs 里。
           现在面板不再画那个框了，但文件桥 / 老包还可能这么发，兜一下不吃亏。 */
        JSONObject ins = ev.optJSONObject("inputs");
        if (ins != null) {
            s = ins.optString("exprInput", "");
            if (s.length() > 0) return s;
        }
        ins = args.optJSONObject("inputs");
        if (ins != null) {
            s = ins.optString("exprInput", "");
            if (s.length() > 0) return s;
        }
        return "";
    }

    private static double numOf(JSONObject ev, JSONObject args, String key, double def) {
        if (ev.has(key)) return ev.optDouble(key, def);
        if (ev.has("value")) return ev.optDouble("value", def);
        if (args.has(key)) return args.optDouble(key, def);
        JSONObject na = nodeArgs(args);
        if (na != null) {
            if (na.has(key)) return na.optDouble(key, def);
            if (na.has("value")) return na.optDouble("value", def);
        }
        return def;
    }

    private static JSONObject nodeArgs(JSONObject args) {
        try {
            JSONObject n = args.optJSONObject("node");
            return n == null ? null : n.optJSONObject("args");
        } catch (Throwable t) { return null; }
    }

    private static int intOf(JSONObject ev, JSONObject args, String key) {
        if (ev.has("value")) return ev.optInt("value", 0);
        if (ev.has(key)) return ev.optInt(key, 0);
        if (args.has(key)) return args.optInt(key, 0);
        JSONObject na = nodeArgs(args);
        if (na != null) {
            if (na.has("value")) return na.optInt("value", 0);
            if (na.has(key)) return na.optInt(key, 0);
        }
        return 0;
    }

    private static boolean boolOf(JSONObject ev, JSONObject args) {
        if (ev.has("on")) return ev.optBoolean("on", false);
        return args.optBoolean("on", false);
    }

    /**
     * 取"桌宠 id"。★ 不能回落到 args.id —— 文件桥调 op 时 args 里带的 `id` 是**插件包 id**
     * （`{"id":"flm.pet","file":"水果娘"}`），回落到它就会把插件 id 当成桌宠 id 用，
     * 表现是"换桌宠没反应/删不掉"（本轮踩过）。只认这几个明确字段。
     */
    private static String pickId(JSONObject ev, JSONObject args) {
        String[] keys = {"file", "pet", "petId", "name", "value"};
        for (int i = 0; i < keys.length; i++) {
            String s = ev.optString(keys[i], "");
            if (s.length() > 0) return s;
        }
        for (int i = 0; i < keys.length; i++) {
            String s = args.optString(keys[i], "");
            if (s.length() > 0) return s;
        }
        return "";
    }

    private static String pickFile(JSONObject ev, JSONObject args) {
        String s = ev.optString("file", "");
        if (s.length() == 0) s = args.optString("file", "");
        return s;
    }

    /** 版本号单独一个类：改版本只动这一处。 */
    static final class Ver {
        static final String VERSION = "1.1.6";
    }
}
