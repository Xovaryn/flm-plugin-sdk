package com.flm.vocal;

import android.content.Context;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.os.SystemClock;
import android.view.View;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

/** 人声分离：选音频 → 选档位 → 后台分离 → 保存 → 询问是否导入当前工程。 */
public class Main {

    private static final String OUT_DIR = "人声分离";

    /* ---- 状态 ---- */
    private static String st = "idle";       // idle | ready | run | done | fail
    private static String tier = "mid";
    private static String srcPath = "";
    private static String outV = "", outI = "";
    private static String errMsg = "";
    private static String stage = "";
    private static int pct = 0;
    private static boolean needReload = false;
    private static String dlTier = "";       // 正在下载的档位
    private static int dlPct = 0;
    private static String dlErr = "";
    private static Thread worker;
    private static Store store;
    private static MediaPlayer player;
    private static String playing = "";
    /* 人声回收（掩码校正 gamma）：0 = 跟随档位默认，用户拖过滑杆就是手动值 */
    private static float gammaOv = 0f;
    private static boolean stale = false;    // 参数改过但结果还是旧参数算的
    private static boolean canceling = false; // 已经点了取消，等 native 在块边界退出

    /* ---- 试听（播放页那套）---- */
    /** 展开的是哪一条："" / "vocal" / "instr"。同一时刻只展开一条。 */
    private static String openWhich = "";
    /* 两条各自的展开量 0..1，用"起点 + 起点时刻 + 目标"推进 —— 收起也要有过渡，
       否则点一下就是硬跳。由 data 轮询驱动（页面 pollMs=100）。 */
    private static float vaFrom = 0f, vbFrom = 0f;
    private static long vaAt = 0L, vbAt = 0L;
    private static float vaTo = 0f, vbTo = 0f;
    /** 导入遮罩（贴在 FLM 可见区上）。 */
    private static volatile View dim;
    /** 源文件内嵌专辑图抽出来的 png（空 = 没有图，画占位方块）。 */
    private static String coverPath = "";
    private static String coverFor = "";     // 上面那张图对应哪个源文件（换歌要重抽）
    private static long coverTryAt = 0L;     // 上次尝试抠封面的时刻（失败后节流重试）
    private static String coverTryFor = "";  // 这个源文件试了几次
    private static int coverTries = 0;

    /* ---- 波形拖动 ---- */
    private static final Object SEEK_LOCK = new Object();
    private static Thread seekWatch;
    private static long seekAt = 0L;
    private static String seekWhich = "";
    private static float seekTarget = 0f;
    /** 两条波形在画布里的纵向位置（dp）：aY,aH,bY,bH；收起态 h=0。 */
    private static final float[] BANDS = new float[]{52f, 0f, 108f, 0f};
    private static View guardView;
    private static long guardAt = 0L;
    private static boolean guardHold = false;
    /** 正在拖波形（松手落地后清掉）。 */
    private static volatile boolean dragging = false;

    public void attach(Context c, String ctx) { sMe = this; Host.attach(c, ctx); }

    public String onLoad(String ctx) { return "{\"ok\":true}"; }

    public void onUnload() {
        stopPlay();
        hideDim();
    }

    /* ================================ ops ================================ */

    public String handle(String op, String argsJson) {
        sMe = this;
        JSONObject a;
        try { a = new JSONObject(argsJson == null ? "{}" : argsJson); } catch (Throwable t) { a = new JSONObject(); }
        try {
            if ("data".equals(op)) return data(a.optString("page", "main.grab"));
            if ("boot".equals(op)) { init(); return ok(); }
            if ("pick".equals(op)) return pick();
            if ("file.chosen".equals(op)) return fileChosen(a);
            if ("tier".equals(op)) return setTier(a.optString("tier", "mid"));
            if ("tier.pick".equals(op)) {
                /* ★ chips 的选项 key 在 **args.event.key** 里（宿主的派发包是
                   {action, page, node, event}），以前在这里读顶层 "key" 永远是空、
                   于是每次都退到默认 "mid" —— 表现就是"点哪个都提示当前模式"。
                   三处都读一遍：event 优先（真机），其次顶层（文件桥/调试），最后扫 node。 */
                String k = pickKey(a);
                return setTier(k.length() == 0 ? "mid" : k);
            }
            if ("play.vocal".equals(op)) return play("vocal");
            if ("play.instr".equals(op)) return play("instr");
            if (op.startsWith("tier.")) return setTier(op.substring(5));
            if ("gamma.set".equals(op)) return setGamma(numOf(a));
            if ("gamma.reset".equals(op)) return clearGamma();
            if ("sep".equals(op)) return start();
            if ("cancel".equals(op)) return cancelSep();
            if ("import".equals(op)) return doImport();
            if ("row.vocal".equals(op)) return rowTap("vocal");
            if ("row.instr".equals(op)) return rowTap("instr");
            if ("seek.vocal".equals(op)) return seekTo("vocal", seekValue(a));
            if ("seek.instr".equals(op)) return seekTo("instr", seekValue(a));
            if ("play".equals(op)) return play(a.optString("which", ""));
            if ("reset".equals(op)) return reset();
            if (op.startsWith("dl.")) return download(op.substring(3));
            if ("selfcheck".equals(op)) return selfcheck();
            return ok();
        } catch (Throwable t) {
            return err("出错了：" + t.getClass().getSimpleName());
        }
    }

    private static void init() {
        if (store != null) return;
        store = Store.load(new File(dataRoot(), OUT_DIR));
        tier = store.s("tier", "mid");
        gammaOv = (float) parseD(store.s("gamma", "0"), 0);
        if (gammaOv < 0.5f || gammaOv > 1.2f) gammaOv = 0f;
        stage = "";
    }

    static String packDirGuess() {
        String p = Host.packDir();
        if (p != null && p.length() > 0) return p;
        return Host.filesDir().getAbsolutePath() + "/flm_packs/flm.vocal";
    }

    /**
     * 作品的根目录 = **FLM 引擎看得见的那一份**。
     *
     * <p>为什么不用内部 filesDir：引擎只认自己存储根（探针 2026-10 实测 —— 同一段音频放
     * /sdcard 直接建片段：长度对、没波形、不发声；拷进 FLM 存储根再建就正常）。
     * 插件把结果直接写在外置根下，导入时不用再拷一遍，用户也能在 FLM 的文件管理里看到。
     */
    static File dataRoot() {
        File ext = null;
        try {
            File e = Host.extDir();
            if (e != null) {
                if (!e.isDirectory()) e.mkdirs();
                if (e.isDirectory() && e.canWrite()) ext = e;
            }
        } catch (Throwable ignored) {
        }
        return ext != null ? ext : Host.filesDir();
    }

    private static File outDir() {
        File d = new File(dataRoot(), OUT_DIR);
        d.mkdirs();
        return d;
    }

    /**
     * 给页面看的短路径：去掉 {@code /storage/emulated/0/} 前缀。
     * 面板的 row 里 value 不换行也不省略，绝对路径会直接顶出卡片右边被切掉；
     * 去掉前缀后是 {@code Android/data/com.imageline.FLM/files/人声分离}，够认也放得下。
     */
    private static String shortDir(File d) {
        String p = d.getAbsolutePath();
        String pre = "/storage/emulated/0/";
        if (p.startsWith(pre)) p = p.substring(pre.length());
        return p;
    }

    /* ================================ 页面数据 ================================ */

    private String data(String page) {
        sMe = this;
        init();
        JSONObject o = new JSONObject();
        try {
            boolean nativeOk = Native.load(packDirGuess());
            o.put("nativeOk", nativeOk ? "1" : "0");
            if (page.endsWith("models")) return modelsData(o);

            o.put("state", st);
            o.put("fileName", srcPath.length() == 0 ? "还没选音频" : new File(srcPath).getName());
            o.put("pickLabel", srcPath.length() == 0 ? "选择音频" : "重新选择");
            o.put("tierName", Models.byId(tier).label);
            o.put("tierKey", tier);
            o.put("tierHint", Models.byId(tier).hint);
            o.put("pct", pct);
            o.put("progW", Math.max(1, pct) + "%");
            o.put("progTxt", pct + "%");
            /* 只有真的在跑的时候才兜底"准备中"：失败/空闲时把 stage 留空，避免报错页上挂着"准备中" */
            o.put("stage", stage.length() == 0 ? (("run".equals(st) || "prep".equals(st)) ? "准备中" : "") : stage);
            o.put("outName", outV.length() == 0 ? "" : new File(outV).getParentFile().getName());
            o.put("errText", errMsg);
            o.put("saveDir", shortDir(outDir()));
            o.put("hasResult", outV.length() > 0 ? "1" : "0");
            o.put("playV", "vocal".equals(playing) ? "停止" : "试听人声");
            o.put("playI", "instr".equals(playing) ? "停止" : "试听伴奏");
            float gm = effectiveGamma();
            o.put("gammaVal100", String.valueOf(Math.round(gm * 100f)));
            o.put("gammaTxt", (gammaOv > 0 ? "手动 " : "跟随档位 ") + fmt2(gm));
            o.put("gammaOn", gammaOv > 0 ? "1" : "0");
            o.put("canceling", canceling ? "1" : "0");
            o.put("stale", stale ? "1" : "0");
            o.put("probeOk", Probe.alive() ? "1" : "0");
            o.put("modelOk", Models.installed(dataRoot(), Models.byId(tier)) ? "1" : "0");
            listenFields(o);
            if (needReload) { needReload = false; o.put("__reload", "1"); }
        } catch (Throwable ignored) {
        }
        kickGuard();
        return o.toString();
    }

    private String modelsData(JSONObject o) {
        try {
            Models.Spec[] all = Models.ALL;
            for (int i = 0; i < all.length; i++) {
                Models.Spec s = all[i];
                boolean on = Models.installed(dataRoot(), s);
                String p = "t" + s.id;
                o.put(p + "Name", s.label);
                o.put(p + "Hint", s.hint + " · " + s.size);
                o.put(p + "State", on ? "已下载" : (dlTier.equals(s.id) ? ("下载中 " + dlPct + "%") : "未下载"));
                o.put(p + "Prog", dlTier.equals(s.id) ? Math.max(1, dlPct) + "%" : "0%");
                o.put(p + "Dl", dlTier.equals(s.id) ? "1" : "0");
                o.put(p + "Act", on ? "" : ("dl." + s.id));
                o.put(p + "On", tier.equals(s.id) ? "1" : "0");
                o.put(p + "Inst", on ? "1" : "0");
            }
            o.put("dlErr", dlErr);
            /* 实际用哪份文件：老版本的副本 或 宿主代下后的缓存（见 Models.fileFor） */
            o.put("modelDir", Models.fileFor(dataRoot(), Models.byId(tier)).getParent());
            if (needReload) { needReload = false; o.put("__reload", "1"); }
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /* ================================ 选择文件 ================================ */

    private String pick() {
        init();
        JSONObject o = new JSONObject();
        try {
            JSONObject p = new JSONObject();
            p.put("title", "选择要分离的音频");
            JSONArray ext = new JSONArray();
            String[] e = { "wav", "mp3", "flac", "m4a", "aac", "ogg", "opus", "wma" };
            for (String x : e) ext.put(x);
            p.put("ext", ext);
            p.put("start", store.s("lastDir", "/sdcard/Music"));
            p.put("multi", false);
            p.put("action", "file.chosen");
            o.put("pick", p);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    private String fileChosen(JSONObject a) {
        init();
        String p = "";
        JSONObject ev = a.optJSONObject("event");
        if (ev != null) p = ev.optString("file", "");
        if (p.length() == 0) p = a.optString("file", "");
        if (p.length() == 0) return err("没选到文件，重选一次");
        File f = new File(p);
        if (!f.isFile()) return err("这个文件读不到：" + f.getName());
        srcPath = p;
        ensureCover(p, true);     /* 内嵌专辑图（没有就空串，页面不留空槽） */
        setOpen("");              /* 换歌一律收起 + 停播，别把上一条的播放头带过来 */
        stopPlay();
        pgV = 0f; pgI = 0f;
        st = "ready";
        errMsg = "";
        outV = "";
        outI = "";
        File parent = f.getParentFile();
        if (parent != null) { store.put("lastDir", parent.getAbsolutePath()); store.save(outDir()); }
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("reload", "soft");
            o.put("toast", "已选择：" + f.getName());
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /* ---------- 人声回收（gamma） ---------- */

    /** 档位默认值来自 native —— 只有一处真源，页面显示的就是真正会用的数 */
    private static float tierGammaOf(String t) {
        try {
            float g = Native.tierGamma(t);
            if (g > 0f) return g;
        } catch (Throwable ignored) { }
        return 1.0f;
    }

    private static float effectiveGamma() {
        return gammaOv > 0f ? gammaOv : tierGammaOf(tier);
    }

    private static String fmt2(float v) {
        int x = Math.round(v * 100f);
        return (x / 100) + "." + ((x % 100) < 10 ? "0" : "") + (x % 100);
    }

    private static double parseD(String s, double def) {
        try { return Double.parseDouble(s.trim()); } catch (Throwable t) { return def; }
    }

    /** 滑杆发的是 50~120（百分数）；文件桥也可以直接发 0.5~1.2 */
    private static double numOf(JSONObject a) {
        try {
            JSONObject ev = a.optJSONObject("event");
            if (ev != null && ev.has("value")) return ev.optDouble("value", Double.NaN);
            if (a.has("value")) return a.optDouble("value", Double.NaN);
            JSONObject n = a.optJSONObject("node");
            JSONObject na = n == null ? null : n.optJSONObject("args");
            if (na != null && na.has("value")) return na.optDouble("value", Double.NaN);
        } catch (Throwable ignored) { }
        return Double.NaN;
    }

    private String setGamma(double raw) {
        init();
        if (Double.isNaN(raw)) return err("滑杆没读到数值，再拖一次");
        double g = raw > 5.0 ? raw / 100.0 : raw;      /* 百分数 / 小数都接 */
        if (g < 0.5) g = 0.5;
        if (g > 1.2) g = 1.2;
        g = Math.round(g * 100.0) / 100.0;
        float def = tierGammaOf(tier);
        /* 拖回档位默认值就算"跟随档位"，省得用户以为自己定了个跟默认一样的数 */
        gammaOv = (Math.abs(g - def) < 0.005) ? 0f : (float) g;
        store.put("gamma", gammaOv == 0f ? "0" : String.valueOf(gammaOv));
        store.save(outDir());
        if (outV.length() > 0) stale = true;
        return okSoft("人声回收 " + fmt2(effectiveGamma()));
    }

    private String clearGamma() {
        init();
        gammaOv = 0f;
        store.put("gamma", "0");
        store.save(outDir());
        if (outV.length() > 0) stale = true;
        return okSoft("人声回收：跟随档位 " + fmt2(effectiveGamma()));
    }

    private String setTier(String t) {
        init();
        /* 归一化：任何来源（chips / 文件桥 / 老按钮）传进来的都只能是三档之一 */
        tier = Models.byId(t).id;
        store.put("tier", tier);
        store.save(outDir());
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("reload", "soft");
            o.put("toast", "档位：" + Models.byId(tier).label);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /* ================================ 分离 ================================ */

    private String start() {
        init();
        if (worker != null && worker.isAlive()) return err("正在分离，稍等");
        if (srcPath.length() == 0 || !new File(srcPath).isFile()) { st = "idle"; return err("先选一个音频"); }
        Models.Spec m = Models.byId(tier);
        if (!Models.installed(dataRoot(), m)) return err("先去「下载」页把「" + m.label + "」下好");
        /* ★ 一定要在这里先把内核装载好：runJob 里直接调 Native.open，
           少这一步就会 "No implementation found ... is the library loaded?" */
        if (!Native.load(packDirGuess())) return err("分离功能没启动：" + Native.err);

        st = "run";
        stale = false;
        pct = 0;
        stage = "读取音频";
        errMsg = "";
        outV = "";
        outI = "";
        canceling = false;
        needReload = true;

        final String src = srcPath;
        final Models.Spec spec = m;
        final float gm = effectiveGamma();
        worker = new Thread(new Runnable() {
            public void run() { runJob(src, spec, gm); }
        }, "vocal-sep");
        worker.setPriority(Thread.NORM_PRIORITY - 1);
        worker.start();

        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("reload", "soft");
            o.put("toast", "开始分离");
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    private void runJob(String src, Models.Spec spec, float gm) {
        File tmp = Host.cacheDir();
        tmp.mkdirs();
        File wav = new File(tmp, "in.wav");
        String base = stripExt(new File(src).getName());
        File v = new File(outDir(), base + " - 人声.wav");
        File i = new File(outDir(), base + " - 伴奏.wav");
        long h = 0;
        try {
            stage = "读取音频";
            pct = 3;
            String e = Decode.toWav(new File(src), wav);
            if (e.length() > 0) { fail(e); return; }
            if (canceling) { doneCanceled(v, i); return; }

            stage = "分离";
            pct = 15;
            final int basePct = 15, span = 80;
            h = Native.open(Models.fileFor(dataRoot(), spec).getAbsolutePath());
            if (h == 0) { fail(Native.lastError()); return; }
            int r = Native.run(h, wav.getAbsolutePath(), v.getAbsolutePath(), i.getAbsolutePath(),
                    spec.id, gm,
                    new Native.Progress() {
                        public void p(int percent) { pct = basePct + percent * span / 100; }
                    });
            if (r == -4) { doneCanceled(v, i); return; }   /* 用户取消：native 已删掉半成品 */
            if (r != 0) { fail(Native.lastError()); return; }

            stage = "完成";
            pct = 100;
            outV = v.getAbsolutePath();
            outI = i.getAbsolutePath();
            st = "done";
            needReload = true;
        } catch (Throwable t) {
            fail("分离失败：" + t.getClass().getSimpleName() + " · " + t.getMessage());
        } finally {
            if (h != 0) Native.close(h);
            wav.delete();
        }
    }

    /** 取消后的收尾：native 已经删过一遍，这里再兜一次（解码阶段取消时它还没建文件）。
     *  状态回到 idle 而不是 fail —— 用户自己的动作不算错误。 */
    private void doneCanceled(File v, File i) {
        try { v.delete(); } catch (Throwable ignored) { }
        try { i.delete(); } catch (Throwable ignored) { }
        outV = "";
        outI = "";
        st = "idle";
        pct = 0;
        stage = "";
        errMsg = "";
        canceling = false;
        needReload = true;
    }

    /** 点「取消」：只置标志，真正的停靠 native 在块边界自己发现（≤ 一块 ≈ 几百毫秒）。 */
    private String cancelSep() {
        init();
        if (!"run".equals(st) || worker == null || !worker.isAlive()) return err("现在没有在分离");
        if (canceling) return okSoft("正在取消…");
        canceling = true;
        stage = "取消中";
        needReload = true;
        try { Native.cancel(); } catch (Throwable ignored) { }
        return okSoft("正在取消…");
    }

    private void fail(String msg) {
        st = "fail";
        errMsg = msg;
        stage = "";
        needReload = true;
    }

    /* ================================ 试听 / 导入 / 其它 ================================ */

    private String play(String which) {
        if (outV.length() == 0) return err("还没有结果");
        if (which.equals(playing)) { stopPlay(); setOpen(""); return okSoft("已停止"); }
        setOpen(which);
        return startPlay(which, 0.0);
    }

    /** 真正开播（可选跳转到 0..1）。播放头位置写进 pgV/pgI，页面轮询读它画进度。 */
    private String startPlay(final String which, double t) {
        stopPlay();
        File f = new File(which.equals("vocal") ? outV : outI);
        try {
            player = new MediaPlayer();
            player.setDataSource(f.getAbsolutePath());
            player.prepare();
            int dur = player.getDuration();
            if (dur > 0 && t > 0) player.seekTo((int) Math.max(0, Math.min(dur, t * dur)));
            player.start();
            playing = which;
            setProg(which, (float) t);
            player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                public void onCompletion(MediaPlayer mp) {
                    playing = "";
                    setProg(which, 1f);
                    /* 播完自动收起：几何全是数据驱动的，下一次轮询自己滑回去，不用重建页面 */
                    setOpen("");
                }
            });
            return ok();
        } catch (Throwable e) {
            return err("播放失败 · 请重试");
        }
    }

    private static void stopPlay() {
        dragging = false;
        try { if (player != null) { player.stop(); player.release(); } } catch (Throwable ignored) { }
        player = null;
        playing = "";
    }

    /**
     * 导入到当前工程 —— **幂等**：工程里已经有同名通道的那一条就跳过。
     *
     * <p>为什么必须做这一步：探针超时只是"我们不等了"，命令文件已经写出去了，
     * 探针晚一点照样会执行。用户看到报错再点一次「导入」，就会多出一对人声/伴奏轨。
     * 另外半成功的状态（只建了一条）也能在这里补齐，而不是把另一条再加一遍。
     */
    private String doImport() {
        /* 导入时把 FLM 那块压暗、并锁住面板（不允许缩放/换边/收放）。
           遮罩贴不上就照跑 —— 它是给用户看的，不是正确性的一部分。 */
        showDim("正在导入到工程", "两条轨正在加入工程，几秒就好");
        try {
            return doImportInner();
        } finally {
            hideDim();
        }
    }

    private String doImportInner() {
        if (outV.length() == 0) return err("还没有结果");
        String nv = stripExt(new File(outV).getName());
        String ni = stripExt(new File(outI).getName());
        /* ★ 2026-11-11：按名字跳过这件事**去掉了**。
           原来拿 `chanNames().contains(文件名)` 判断"已经导入过"，
           可只要工程里存在一条同名通道（哪怕它是上次半途而废、没有音频的），
           再点导入就会直接被判成"已经在工程里了" —— 用户看到的就是"导不进去"。
           重名去交那边处理（探针会在重名时自动补序号），这里一律真的导。 */
        boolean hv = false, hi = false;
        if (!hv) {
            String e1 = Probe.audioAdd(new File(outV), OUT_DIR);
            if (e1.length() > 0) return err(e1);
        }
        if (!hi) {
            String e2 = Probe.audioAdd(new File(outI), OUT_DIR);
            if (e2.length() > 0) return err(e2);
        }
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("close", true);
            o.put("toast", (hv || hi) ? "补上了缺的那一条轨" : "已导入到当前工程");
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    private String reset() {
        stopPlay();
        setOpen("");
        pgV = 0f; pgI = 0f;
        stale = false;
        st = srcPath.length() == 0 ? "idle" : "ready";
        outV = "";
        outI = "";
        errMsg = "";
        pct = 0;
        stage = "";
        JSONObject o = new JSONObject();
        try { o.put("ok", true); o.put("reload", "soft"); } catch (Throwable ignored) { }
        return o.toString();
    }

    /* ================================ 模型下载 ================================ */

    private String download(String id) {
        init();
        Models.Spec s = Models.byId(id);
        if (Models.installed(dataRoot(), s)) return okSoft("「" + s.label + "」已经下好了，回「分离」页选它");
        if (dlTier.length() > 0) return err("正在下载「" + Models.byId(dlTier).label + "」，等它下完");
        dlTier = id;
        dlPct = 0;
        dlErr = "";
        needReload = true;
        new Thread(new Runnable() {
            public void run() {
                Models.Spec ss = Models.byId(dlTier);
                String e = Models.download(dataRoot(), ss, new Models.Progress() {
                    public void p(int percent) { dlPct = percent; }
                });
                dlTier = "";
                if (e.length() > 0) dlErr = "下载失败：" + e;
                /* 不再顺手切档位：档位只在「分离」页切（用户 2026-11-08 的口径） */
                needReload = true;
            }
        }, "vocal-dl").start();
        return okSoft("开始下载「" + s.label + "」，下完去「分离」页选它");
    }

    /* ================================ 自检 ================================ */

    private String selfcheck() {
        init();
        JSONObject o = new JSONObject();
        try {
            String pack = packDirGuess();
            boolean okLoad = Native.load(pack);
            o.put("packDir", pack);
            o.put("loaded", okLoad);
            o.put("loadErr", Native.err);
            if (okLoad) {
                o.put("version", Native.version());
                o.put("benchMs", Native.bench(2));
                o.put("filesDir", Host.filesDir().getAbsolutePath());
                o.put("probeOk", Probe.alive());
                o.put("modelDir", Models.fileFor(dataRoot(), Models.byId(tier)).getParent());
            }
        } catch (Throwable t) {
            try { o.put("fatal", t.toString()); } catch (Throwable ignored) { }
        }
        return o.toString();
    }


    /* ================================ 试听（封面 + 波形进度条） ================================ */

    /* 行的固定几何（dp）。展开只是把内容整体上移 5dp、把波形区从 0 长到 38dp。
       为什么全做成"数据驱动的绝对坐标"，而不是让页面用 when 分支换布局：
       when 只在建页时求值，切一次就要整页重建 —— 那会闪一下，也没有过渡。
       这里坐标跟着 {模板} 走，轮询 100ms 一次，滑动和淡入都是连续的。 */
    private static final float ROW_H = 56f;
    private static final float WAVE_H = 38f;
    private static final float RAMP_MS = 520f;

    private static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    /** 平滑步进（起手慢、中段快、收尾慢）：淡入/滑动的观感比线性自然。
        为什么不用三次缓出：缓出在头 30% 就把值推到 0.9，视觉上一闪就到位，像没动画。 */
    private static float ramp(float from, long at, float to, long now) {
        if (at == 0L) return to;
        float t = (now - at) / RAMP_MS;
        if (t < 0f) t = 0f;
        if (t > 1f) t = 1f;
        return from + (to - from) * (t * t * (3f - 2f * t));
    }

    /** 切换展开项：记下两条各自的"当前值"，从那儿开始往目标滑。 */
    private void setOpen(String which) {
        long now = SystemClock.uptimeMillis();
        float a = ramp(vaFrom, vaAt, vaTo, now);
        float b = ramp(vbFrom, vbAt, vbTo, now);
        vaFrom = a; vaAt = now; vaTo = "vocal".equals(which) ? 1f : 0f;
        vbFrom = b; vbAt = now; vbTo = "instr".equals(which) ? 1f : 0f;
        openWhich = which == null ? "" : which;
    }

    private static float pgV = 0f, pgI = 0f;
    private static void setProg(String which, float v) {
        if ("vocal".equals(which)) pgV = clamp01(v); else pgI = clamp01(v);
    }

    /** 播放头 0..1：正在播就问 MediaPlayer，没在播就留在上次的位置。 */
    private static float progressOf(String which) {
        /* 拖动中：画面上跟手（seekTarget），声音不动 —— 用户口径「松手才跳」。
           这里用显式标志而不是"最近 N 毫秒有包"：慢拖时手指停住就没有 MOVE 包了，
           用时间窗会把画面弹回旧位置再跳回来，很难看。 */
        if (dragging && which.equals(seekWhich)) return seekTarget;
        if (which.equals(playing) && player != null) {
            try {
                int dur = player.getDuration();
                if (dur > 0) return clamp01(player.getCurrentPosition() / (float) dur);
            } catch (Throwable ignored) {
            }
        }
        return "vocal".equals(which) ? pgV : pgI;
    }

    /** 点一行：展开并开播；再点一下收起并停播。 */
    private String rowTap(String which) {
        init();
        if (outV.length() == 0) return err("还没有结果");
        if (which.equals(openWhich)) {
            setOpen("");
            stopPlay();
            return okSoft("已收起");
        }
        setOpen(which);
        startPlay(which, 0.0);
        return okSoft(which.equals("vocal") ? "试听人声" : "试听伴奏");
    }

    /** 拖波形跳转（宿主 canvas 的 wave 指令派发，形状和 slider 一致：value 0..1）。 */
    private String seekTo(String which, double t) {
        init();
        File f = new File(which.equals("vocal") ? outV : outI);
        if (!f.isFile()) return err("还没有结果");
        if (!which.equals(openWhich)) setOpen(which);
        /* ★ 拖动过程中**不** seekTo：每次触点都跳会让声音一直"抽"。
           这里只把目标记下来（画面上的播放头立刻跟手），等手指停下抖动窗结束再落地。 */
        seekWhich = which;
        seekTarget = (float) t;
        seekAt = SystemClock.uptimeMillis();
        dragging = true;
        setProg(which, (float) t);
        startSeekWatch();
        return ok();
    }

    /** 抖动窗（毫秒）：手指停下这么久才认"松手了"。宿主拖动时 55ms 一个包，170 足够滤掉。 */
    private static final long SEEK_SETTLE_MS = 170L;

    private static void startSeekWatch() {
        synchronized (SEEK_LOCK) {
            if (seekWatch != null && seekWatch.isAlive()) return;
            seekWatch = new Thread(new Runnable() {
                public void run() {
                    try {
                        while (true) {
                            long d = SystemClock.uptimeMillis() - seekAt;
                            if (d >= SEEK_SETTLE_MS) break;
                            Thread.sleep(Math.max(20L, SEEK_SETTLE_MS - d));
                        }
                        applySeek();
                    } catch (Throwable ignored) {
                    }
                }
            }, "vocal-seek");
            seekWatch.setDaemon(true);
            seekWatch.start();
        }
    }

    /** 当前生效的实例（静态的 seek 看门狗线程要用它调实例方法）。 */
    private static Main sMe;

    /** 真正落地：把播放头挪到目标位置（没在播就开播到那儿）。 */
    private static void applySeek() {
        final String w = seekWhich;
        final float t = seekTarget;
        if (w.length() == 0) return;
        if (!w.equals(playing) || player == null) {
            Main me = sMe;
            if (me != null) me.startPlay(w, t);
            dragging = false;
            return;
        }
        try {
            int dur = player.getDuration();
            if (dur > 0) player.seekTo((int) Math.max(0, Math.min(dur, t * dur)));
            setProg(w, t);
        } catch (Throwable ignored) {
        }
        dragging = false;
    }

    /* ================================ 波形拖动守卫 ================================ */

    /** 手指是不是落在某条波形上（几何跟 listenFields 里的 BANDS 走，px→dp 用画布高度反推）。 */
    private static boolean hitWave(View v, float px, float py) {
        float h = v.getHeight();
        float k = h / 150f;                 /* 画布高度就是 150dp */
        if (h <= 0f || k <= 0f) return false;
        float ydp = py / k;
        float xdp = px / k;
        float wdp = v.getWidth() / k;
        if (xdp < 6f || xdp > wdp - 4f) return false;   /* 波形是 x=10dp 起、94% 宽 */
        for (int i = 0; i < 2; i++) {
            float y0 = BANDS[i * 2], hh = BANDS[i * 2 + 1];
            if (hh < 6f) continue;          /* 收起态没有波形，别去挡页面的上下滚动 */
            if (ydp >= y0 - 12f && ydp <= y0 + hh + 12f) return true;
        }
        return false;
    }

    /** 给画布挂一个"只旁听不拦截"的触摸监听：按在波形上就禁止页面 ScrollView 抢手势。 */
    private static void bindGuard() {
        try {
            bindGuard0();
        } catch (Throwable ignored) {
        }
    }

    private static void bindGuard0() {
        View v = Host.packView("listen");
        if (v == null) v = Host.findCanvas();     /* 主路径失手就扫树，别让守卫静默失效 */
        if (v == null || v == guardView) return;
        guardView = v;
        v.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View vv, android.view.MotionEvent e) {
                try {
                    int a = e.getActionMasked();
                    boolean up = (a == android.view.MotionEvent.ACTION_UP
                            || a == android.view.MotionEvent.ACTION_CANCEL);
                    if (a == android.view.MotionEvent.ACTION_DOWN) {
                        guardHold = hitWave(vv, e.getX(), e.getY());
                    } else if (up) {
                        if (guardHold && vv.getParent() != null) {
                            vv.getParent().requestDisallowInterceptTouchEvent(false);
                        }
                        guardHold = false;
                        return false;
                    } else {
                        return false;
                    }
                    if (guardHold && vv.getParent() != null) {
                        vv.getParent().requestDisallowInterceptTouchEvent(true);
                    }
                } catch (Throwable ignored) {
                }
                return false;               /* 不吃事件：宿主自己的 onTouchEvent 照跑 */
            }
        });
    }

    /** 页面每次重建都是一个新 View，这里节流复查（700ms 一次，够快也不折腾 UI 线程）。 */
    private static void kickGuard() {
        try {
            kickGuard0();
        } catch (Throwable ignored) {
            /* 守卫是"体验增强"，任何异常都不许影响 data 轮询 */
        }
    }

    private static void kickGuard0() {
        long now = SystemClock.uptimeMillis();
        if (guardView != null && now - guardAt < 700L) return;
        guardAt = now;
        Runnable r = new Runnable() {
            public void run() {
                bindGuard();
            }
        };
        android.app.Activity act = Host.act();
        if (act != null) act.runOnUiThread(r); else r.run();
    }

    private static double seekValue(JSONObject a) {
        double v = 0;
        JSONObject ev = a.optJSONObject("event");
        if (ev != null && ev.has("value")) v = ev.optDouble("value", 0);
        else if (a.has("value")) v = a.optDouble("value", 0);
        else if (ev != null && ev.has("raw")) v = ev.optDouble("raw", 0) / 100.0;
        if (v > 1.5) v /= 100.0;          /* 文件桥直接给 0..100 的情况 */
        return v < 0 ? 0 : (v > 1 ? 1 : v);
    }

    /** 从动作参数里取 chips 选中的 key：event.key → 顶层 key → node.value。 */
    private static String pickKey(JSONObject a) {
        JSONObject ev = a.optJSONObject("event");
        String k = ev == null ? "" : ev.optString("key", "");
        if (k.length() == 0) k = a.optString("key", "");
        if (k.length() == 0) {
            JSONObject nd = a.optJSONObject("node");
            if (nd != null) k = nd.optString("value", "");
        }
        k = k == null ? "" : k.trim();
        /* 白名单：只认这三档，别把模板残留/空串当档位写进 store */
        return Models.byId(k).id;
    }

    /* ---- 给页面用的数字/文字 ---- */

    private static String f1(float v) { return String.format(java.util.Locale.US, "%.1f", v); }

    private static String f3(float v) { return String.format(java.util.Locale.US, "%.3f", v); }

    private static String argb(int a, int rgb) {
        if (a < 0) a = 0;
        if (a > 255) a = 255;
        return String.format(java.util.Locale.US, "#%02X%06X", a, rgb & 0xFFFFFF);
    }

    private static Paint sMeasure;

    /** 名字按面板宽度截断加省略号（画布文字不会自己折行，长名字会直接顶出卡片）。 */
    private static String ellipsize(String s, float maxDp, float sizeDp) {
        if (s == null || s.length() == 0) return "";
        float dens = 1f;
        try {
            Context c = Host.ctx();
            if (c != null) dens = c.getResources().getDisplayMetrics().density;
        } catch (Throwable ignored) {
        }
        if (sMeasure == null) {
            sMeasure = new Paint(Paint.ANTI_ALIAS_FLAG);
            Typeface tf = Host.typeface();
            sMeasure.setTypeface(tf == null ? Typeface.DEFAULT_BOLD : Typeface.create(tf, Typeface.BOLD));
        }
        sMeasure.setTextSize(sizeDp * dens);
        if (sMeasure.measureText(s) <= maxDp * dens) return s;
        String ell = "…";
        int lo = 1, hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (sMeasure.measureText(s.substring(0, mid) + ell) <= maxDp * dens) lo = mid; else hi = mid - 1;
        }
        return s.substring(0, lo) + ell;
    }

    /** 结果时长（我们自己写的 WAV：44 字节头 + 立体声 16bit 44.1k）。 */
    private static String durSuffix(String p) {
        try {
            File f = new File(p);
            long n = f.length();
            if (n < 44) return "";
            int sec = (int) (((n - 44) / 4) / 44100);
            return " · " + (sec / 60) + ":" + (sec % 60 < 10 ? "0" : "") + (sec % 60);
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 源文件内嵌专辑图 → 缓存成图片文件，返回绝对路径（没有就空串）。
     *
     * <p>缓存语义：同一个源文件抠成功过就一直用；**失败不写缓存**，按 2s 节流重试 ——
     * 因为 FLAC 的 PICTURE 块在有些机型上系统接口拿不到，我们自己解析可能第二次才成，
     * 不该让用户为了封面重新选一遍文件。
     */
    private static String ensureCover(String path, boolean force) {
        if (path == null || path.length() == 0) return "";
        if (path.equals(coverFor) && coverPath.length() > 0) return coverPath;
        long now = SystemClock.uptimeMillis();
        if (!path.equals(coverTryFor)) { coverTryFor = path; coverTries = 0; }
        if (!force && (now - coverTryAt < 4000L || coverTries >= 3)) return coverPath;
        coverTryAt = now;
        coverTries++;
        try {
            File d = new File(Host.cacheDir(), "cover");
            d.mkdirs();
            File f = new File(d, Integer.toHexString(path.hashCode()) + ".img");
            if (!f.isFile() || f.length() == 0) {
                byte[] art = Cover.extract(path);
                if (art != null && art.length > 0) {
                    java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                    fo.write(art);
                    fo.close();
                } else {
                    /* 自解没拿到 → 借前置插件 flm.codec 的 ffmpeg 抠一张（没有那个插件就跳过） */
                    Cover.ffmpeg(path, f);
                }
            }
            if (!f.isFile() || f.length() == 0) return "";
            coverFor = path;
            coverPath = f.getAbsolutePath();
            return coverPath;
        } catch (Throwable t) {
            return "";
        }
    }

    /** 试听区的全部模板值（几何 + 进度 + 文案）。 */
    private void listenFields(JSONObject o) {
        try {
            long now = SystemClock.uptimeMillis();
            float a = ramp(vaFrom, vaAt, vaTo, now);
            float b = ramp(vbFrom, vbAt, vbTo, now);
            String base = srcPath.length() == 0 ? "" : stripExt(new File(srcPath).getName());
            o.put("cover", coverPath);
            /* 没有内嵌专辑图：不画占位方块，文字直接顶到左边（比留个空槽干净） */
            /* 失败后允许重试（换歌才 force；这里按 2s 节流 —— FLAC 第一次没抠出来，
               自己解一遍可能就有了，不该让用户非得重新选一次文件） */
            if (coverPath.length() == 0 && srcPath.length() > 0) ensureCover(srcPath, false);
            boolean hasArt = coverPath.length() > 0;
            o.put("phC", hasArt ? "#1E2126" : "#00000000");
            o.put("textX", hasArt ? "60.0" : "14.0");
            o.put("outV", outV);
            o.put("outI", outI);
            o.put("progV", f3(progressOf("vocal")));
            o.put("progI", f3(progressOf("instr")));
            o.put("aTitle", ellipsize(base, 232f, 13f));
            o.put("bTitle", ellipsize(base, 232f, 13f));
            o.put("aSub", "人声" + durSuffix(outV));
            o.put("bSub", "伴奏" + durSuffix(outI));

            float sa = 7f * a, sb = 7f * b;
            o.put("aCoverY", f1(8f - sa));
            o.put("aNameY", f1(31f - sa));
            o.put("aSubY", f1(48f - sa));
            o.put("aWaveY", f1(52f));
            o.put("aWaveH", f1(WAVE_H * a));
            o.put("aFrom", argb((int) (255f * a), 0x5B8DEF));
            o.put("aTo", argb((int) (0x44 * a), 0xFFFFFF));
            float by = ROW_H + WAVE_H * a;
            o.put("bCoverY", f1(by + 8f - sb));
            o.put("bNameY", f1(by + 31f - sb));
            o.put("bSubY", f1(by + 48f - sb));
            o.put("bWaveY", f1(by + 52f));
            o.put("bWaveH", f1(WAVE_H * b));
            o.put("bFrom", argb((int) (255f * b), 0x5B8DEF));
            o.put("bTo", argb((int) (0x44 * b), 0xFFFFFF));
            o.put("aRowY", "0");
            o.put("aRowH", f1(ROW_H + WAVE_H * a));
            o.put("bRowY", f1(by));
            o.put("bRowH", f1(ROW_H + WAVE_H * b));
            o.put("hintC", argb((int) (0x7A * (1f - a) * (1f - b)), 0x8A8A94));
            o.put("hintY", f1(ROW_H * 2f + 20f));
            /* 面板那边要在触摸时判"手指是不是落在波形上"，几何只有这里算得出来 */
            BANDS[0] = 52f;
            BANDS[1] = WAVE_H * a;
            BANDS[2] = by + 52f;
            BANDS[3] = WAVE_H * b;
        } catch (Throwable ignored) {
        }
    }

    /* ================================ 导入遮罩 ================================ */

    /** 把 FLM 那块压暗 + 锁面板。**贴不上就算了**：遮罩是给用户看的，不影响导入本身。 */
    private static void showDim(final String title, final String sub) {
        final Context c = Host.ctx();
        if (c == null) return;
        Runnable r = new Runnable() {
            public void run() {
                try {
                    View old = dim;
                    dim = null;
                    if (old != null) Host.detachFromFlm(old);
                    Dim v = new Dim(c);
                    v.setText(title, sub);
                    boolean att = Host.attachToFlm(v);
                    android.util.Log.i("FlmVocal", "遮罩 attachToFlm=" + att);
                    if (!att) return;      /* 宿主不给 FLM 可见区：直接放弃 */
                    boolean lk = Host.lockPanel();
                    android.util.Log.i("FlmVocal", "面板锁 lockPanel=" + lk);
                    dim = v;
                } catch (Throwable ignored) {
                }
            }
        };
        android.app.Activity act = Host.act();
        if (act != null) act.runOnUiThread(r); else r.run();
    }

    /** 淡出、解绑、解锁。**保证解锁**：解不掉的话面板会一直锁着。 */
    private static void hideDim() {
        final View v = dim;
        dim = null;
        Runnable r = new Runnable() {
            public void run() {
                Runnable done = new Runnable() {
                    public void run() {
                        Host.detachFromFlm(v);
                        Host.unlockPanel();
                        android.util.Log.i("FlmVocal", "遮罩已解绑、面板已解锁");
                    }
                };
                if (v instanceof Dim) {
                    ((Dim) v).fadeOut(done);
                    /* 兜底：动画线程没跑起来也必须解绑解锁 */
                    v.postDelayed(done, 900);
                } else {
                    Host.sweepStale(null);
                    Host.unlockPanel();
                }
            }
        };
        android.app.Activity act = Host.act();
        if (act != null) act.runOnUiThread(r); else r.run();
    }

    /* ================================ 小工具 ================================ */

    private static String stripExt(String n) {
        int d = n.lastIndexOf('.');
        return d > 0 ? n.substring(0, d) : n;
    }

    private static String ok() {
        JSONObject o = new JSONObject();
        try { o.put("ok", true); } catch (Throwable ignored) { }
        return o.toString();
    }

    private static String okSoft(String toast) {
        JSONObject o = new JSONObject();
        try { o.put("ok", true); o.put("toast", toast); o.put("reload", "soft"); } catch (Throwable ignored) { }
        return o.toString();
    }

    private static String err(String msg) {
        JSONObject o = new JSONObject();
        try { o.put("ok", true); o.put("toast", msg); } catch (Throwable ignored) { }
        return o.toString();
    }
}
