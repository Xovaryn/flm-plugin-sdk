package com.flm.viz;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.imageline.FLM.FlmPanel;

import org.json.JSONObject;

import java.io.File;

public final class Main {

    static final String TAG = "flm.viz";

    private static Main sInst;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private Cfg cfg;
    private Spec spec;
    private VizView view;
    private ViewGroup host;
    private File dataDir;

    private String lastErr = "";

    public void onLoad(String ctxJson) {
        sInst = this;
        try {
            JSONObject ctx = new JSONObject(ctxJson == null ? "{}" : ctxJson);
            String dd = ctx.optString("dataDir", "");
            if (dd == null || dd.length() == 0) {

                String dir = ctx.optString("dir", "");
                dd = dir.length() > 0 ? (dir + "/data") : "";
            }
            dataDir = new File(dd);
            if (!dataDir.exists()) dataDir.mkdirs();

            cfg = new Cfg(dataDir);
            cfg.load();
            spec = new Spec(dataDir);
            android.util.Log.i(TAG, "装载完成 dataDir=" + dataDir + " enabled=" + cfg.enabled
                    + " bars=" + cfg.bars);
            ui.postDelayed(watchdog, 600);
            ui.postDelayed(colorGuard, 900);
        } catch (Throwable t) {
            lastErr = "onLoad: " + t;
            android.util.Log.e(TAG, "装载失败", t);
        }
    }

    public void onUnload() {
        ui.post(new Runnable() {
            @Override public void run() {
                ui.removeCallbacks(watchdog);
                ui.removeCallbacks(colorGuard);
                detach();
            }
        });
    }

    private static JSONObject ev(JSONObject a) {
        if (a == null) return new JSONObject();
        JSONObject e = a.optJSONObject("event");
        return (e != null) ? e : a;
    }

    public String handle(String op, String argsJson) {
        try {
            JSONObject a = new JSONObject(argsJson == null || argsJson.length() == 0 ? "{}" : argsJson);
            JSONObject e = ev(a);

            final boolean live = e.optBoolean("live", false);
            if ("boot".equals(op)) {
                ui.post(new Runnable() { @Override public void run() { apply(); } });
                return ok("已启动");
            }
            if ("data".equals(op)) return data();

            if ("viz.toggle".equals(op)) {
                cfg.enabled = e.optBoolean("on", !cfg.enabled);
                cfg.save();
                ui.post(new Runnable() { @Override public void run() { apply(); } });
                return ok(cfg.enabled ? "可视化已启用" : "可视化已关闭");
            }
            if ("viz.setBars".equals(op)) {
                cfg.bars = Cfg.clamp((int) Math.round(e.optDouble("value", cfg.bars)), Cfg.BARS_MIN, Cfg.BARS_MAX);
                if (!live) cfg.save();
                return ok("柱数 " + cfg.bars);
            }
            if ("viz.setAlpha".equals(op)) {
                cfg.alpha = Cfg.clamp((int) Math.round(e.optDouble("value", cfg.alpha)), Cfg.ALPHA_MIN, Cfg.ALPHA_MAX);
                if (!live) cfg.save();
                return ok("不透明度 " + cfg.alpha + "%");
            }
            if ("viz.setHeight".equals(op)) {
                cfg.height = Cfg.clamp((int) Math.round(e.optDouble("value", cfg.height)), Cfg.HEIGHT_MIN, Cfg.HEIGHT_MAX);
                if (!live) cfg.save();
                return ok("高度 " + cfg.height + "%");
            }
            if ("viz.setPulse".equals(op)) {
                cfg.pulse = e.optBoolean("on", cfg.pulse);
                cfg.save();
                return ok(cfg.pulse ? "脉冲已开" : "脉冲已关");
            }
            if ("viz.setRound".equals(op)) {
                cfg.round = e.optBoolean("on", cfg.round);
                cfg.save();
                return ok(cfg.round ? "圆角已开" : "圆角已关");
            }
            if ("viz.setColor".equals(op)) {
                int now = e.optInt("color", 0);
                boolean committed = e.optBoolean("committed", !live);
                if (!committed) {

                    if (!colorPending) { colorFrom = cfg.color; colorPending = true; }
                    cfg.color = now;
                } else {
                    cfg.color = now;
                    colorPending = false;
                    cfg.save();
                }
                ui.post(new Runnable() { @Override public void run() { apply(); } });
                return ok(cfg.color == 0 ? "颜色跟随主题" : ("颜色 " + e.optString("value", "")));
            }
            if ("viz.setColorKey".equals(op)) {

                String k = e.optString("key", "theme");
                cfg.color = "theme".equalsIgnoreCase(k) ? 0 : parseHex(k, cfg.color);
                cfg.save();
                ui.post(new Runnable() { @Override public void run() { apply(); } });
                return ok("theme".equalsIgnoreCase(k) ? "跟随主题" : ("颜色 " + k));
            }
            if ("viz.status".equals(op) || "viz.selftest".equals(op)) return data();

            return "{\"ok\":false,\"err\":\"未知动作 " + op + "\"}";
        } catch (Throwable t) {
            lastErr = op + ": " + t;
            android.util.Log.w(TAG, "handle " + op, t);
            return "{\"ok\":false,\"err\":" + JSONObject.quote(String.valueOf(t)) + "}";
        }
    }

    private static int parseHex(String s0, int def) {
        if (s0 == null) return def;
        String t = s0.trim();
        if (t.startsWith("#")) t = t.substring(1);
        try {
            if (t.length() == 6) return 0xFF000000 | (int) Long.parseLong(t, 16);
            if (t.length() == 8) return (int) Long.parseLong(t, 16);
        } catch (Throwable t2) { }
        return def;
    }

    private final Runnable colorGuard = new Runnable() {
        public void run() {
            try {
                if (colorPending && !FlmPanel.hasOverlay()) {
                    cfg.color = colorFrom;
                    colorPending = false;
                    cfg.save();
                    lastErr = "";
                }
            } catch (Throwable t) { }
            ui.postDelayed(this, 250);
        }
    };

    private String data() {
        try {
            if (spec != null) spec.poll();
            if (spec != null) lastSerial = spec.serial;
            JSONObject o = new JSONObject();
            boolean eng = lastSerial > 0;

            o.put("enabled", cfg != null && cfg.enabled ? "true" : "false");
            if (cfg != null) {
                o.put("bars", cfg.bars);
                o.put("alpha", cfg.alpha);
                o.put("height", cfg.height);
                o.put("pulse", cfg.pulse ? "true" : "false");
                o.put("round", cfg.round ? "true" : "false");
                o.put("colorHex", cfg.color == 0 ? "" : String.format("#%06X", 0xFFFFFF & cfg.color));
                o.put("colorKey", cfg.color == 0 ? "theme" : String.format("#%06X", 0xFFFFFF & cfg.color));
            }
            o.put("state", lastErr.length() > 0 ? "运行异常"
                    : (eng ? "采集中" : (cfg != null && cfg.enabled ? "等待后端" : "已关闭")));
            String who = "—";
            if (lastErr.length() > 0) {
                who = lastErr;
            } else if (spec != null && spec.hookKind >= 0) {
                switch (spec.hookKind) {
                    case 4: who = "主输出（实时）"; break;
                    case 1: who = "Oboe（原生）"; break;
                    case 2: who = "AudioTrack（快速）"; break;
                    case 3: who = "OpenSL（稳定）"; break;
                    default: who = "等待回调"; break;
                }
            }
            o.put("backend", who);
            o.put("rate", spec != null && spec.rate > 0
                    ? String.format(java.util.Locale.US, "%.1f kHz", spec.rate / 1000.0) : "—");
            o.put("fft", "1024 点 · Hann 窗");
            o.put("div", "30 Hz – 16 kHz · 对数 256 段");
            o.put("rateHz", "25 Hz · 静音 10 Hz");
            o.put("peak", peakDb());
            o.put("age", view != null ? (view.ageMs() >= 0 ? view.ageMs() + " ms" : "—") : "未挂载");
            o.put("serial", spec == null ? "—" : String.valueOf(spec.serial));
            o.put("tip", tip());
            return o.toString();
        } catch (Throwable t) {
            return "{\"state\":\"异常\",\"sym\":\"\",\"level\":\"\",\"writes\":\"\",\"tip\":" + JSONObject.quote(String.valueOf(t)) + "}";
        }
    }

    private String peakDb() {
        if (spec == null) return "—";
        float mx = 0f;
        for (int i = 0; i < Spec.BANDS; i++) if (spec.bands[i] > mx) mx = spec.bands[i];
        if (mx <= 0f) return "-∞ dBFS";
        double db = 20.0 * Math.log10(Math.sqrt(mx) / 1024.0 + 1e-18);
        if (db < -99.0) return "-∞ dBFS";
        return String.format(java.util.Locale.US, "%.1f dBFS", db);
    }

    private String tip() {
        if (cfg == null) return "插件未装载：重载面板或重开 FLM。";
        if (!cfg.enabled) return "总开关关闭时停止绘制，音频采集仍在运行（便于快速对画面）。";
        if (!(lastSerial > 0)) return "采集泵还没有输出：确认后端已加载（重载面板或重开 FLM）。";
        if (spec != null && spec.playing && view == null) return "有输出但图层未挂载：关闭总开关再打开一次。";
        if (spec != null && !spec.playing) return "当前主输出无信号；播放工程即可看到频段随电平起伏。";
        return "采集中：频段随主输出电平实时刷新。";
    }

    private long lastSerial = 0;

    private int colorFrom;
    private boolean colorPending;

    private void apply() {
        if (cfg == null) return;
        if (!cfg.enabled) { detach(); return; }
        if (view != null && view.getParent() != null) {
            view.setAutoColor(themeAccent());
            return;
        }
        detach();
        ViewGroup rl;
        Activity act;
        try { rl = FlmPanel.rootLayer(); } catch (Throwable t) { rl = null; }
        try { act = FlmPanel.act(); } catch (Throwable t) { act = null; }
        if (rl == null || act == null) {

            retry(20);
            return;
        }
        host = rl;
        VizView v = new VizView(act, cfg, spec);
        v.setAutoColor(themeAccent());
        try {
            FlmPanel.addTopLayer(v);
            view = v;
            v.start();
            android.util.Log.i(TAG, "已挂上层");
        } catch (Throwable t) {
            android.util.Log.w(TAG, "addTopLayer 失败", t);
            view = null;
        }
    }

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            try {
                if (cfg != null) {
                    boolean want = cfg.enabled;
                    boolean attached = view != null && view.getParent() != null;
                    if (want && !attached) apply();
                    else if (!want && view != null) detach();
                    else if (attached) view.setAutoColor(themeAccent());
                }
            } catch (Throwable t) {
                android.util.Log.w(TAG, "watchdog", t);
            }
            ui.postDelayed(this, 1200);
        }
    };

    private int retries = 0;
    private void retry(final int left) {
        if (left <= 0) return;
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (cfg != null && cfg.enabled && (view == null || view.getParent() == null)) {
                    retries++;
                    apply();
                }
            }
        }, 1000);
    }

    private void detach() {
        if (view != null) {
            try { view.stop(); } catch (Throwable t) { }
            try { FlmPanel.removeTopLayer(view); } catch (Throwable t) { }
            view = null;
        }
    }

    private int themeAccent() {
        Object p = null;
        try {
            Class<?> ui = Class.forName("com.imageline.FLM.FlmUi");
            java.lang.reflect.Method m = ui.getMethod("C");
            p = m.invoke(null);
        } catch (Throwable t) { p = null; }
        if (p != null) {
            try {
                java.lang.reflect.Field f = p.getClass().getField("accent");
                Object v = f.get(p);
                if (v instanceof Integer && ((Integer) v) != 0) return (Integer) v;
            } catch (Throwable t) { }
        }
        return 0xE25822;
    }

    private static String ok(String toast) {
        return "{\"ok\":true,\"toast\":" + JSONObject.quote(toast) + "}";
    }
}
