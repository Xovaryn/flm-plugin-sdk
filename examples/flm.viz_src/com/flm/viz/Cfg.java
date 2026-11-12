package com.flm.viz;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;

public final class Cfg {

    public static final int BARS_MIN = 24, BARS_MAX = 64;
    public static final int ALPHA_MIN = 0, ALPHA_MAX = 100;
    public static final int HEIGHT_MIN = 80, HEIGHT_MAX = 150;

    public boolean enabled = false;
    public int bars = 48;
    public boolean pulse = true;

    public int color = 0;
    public int alpha = 90;
    public int height = 120;
    public boolean round = true;

    private File file;

    public Cfg(File dataDir) {
        if (dataDir != null) file = new File(dataDir, "viz_config.json");
    }

    public void load() {
        if (file == null || !file.exists()) return;
        try {
            RandomAccessFile raf = new RandomAccessFile(file, "r");
            byte[] b = new byte[(int) raf.length()];
            raf.readFully(b);
            raf.close();
            JSONObject o = new JSONObject(new String(b, "UTF-8"));
            enabled = o.optBoolean("enabled", enabled);
            bars = clamp(o.optInt("bars", bars), BARS_MIN, BARS_MAX);
            pulse = o.optBoolean("pulse", pulse);
            color = o.optInt("color", color);
            alpha = clamp(o.optInt("alpha", alpha), ALPHA_MIN, ALPHA_MAX);
            height = clamp(o.optInt("height", height), HEIGHT_MIN, HEIGHT_MAX);
            round = o.optBoolean("round", round);
        } catch (Throwable t) {
            android.util.Log.w(Main.TAG, "读配置失败（用默认值）", t);
        }
    }

    public void save() {
        if (file == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("enabled", enabled);
            o.put("bars", bars);
            o.put("pulse", pulse);
            o.put("color", color);
            o.put("alpha", alpha);
            o.put("height", height);
            o.put("round", round);
            File p = file.getParentFile();
            if (p != null && !p.exists()) p.mkdirs();
            FileOutputStream fo = new FileOutputStream(file);
            fo.write(o.toString().getBytes("UTF-8"));
            fo.flush();
            fo.close();
        } catch (Throwable t) {
            android.util.Log.w(Main.TAG, "写配置失败", t);
        }
    }

    public static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
