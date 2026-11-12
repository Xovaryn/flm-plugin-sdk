package com.flm.convert;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 插件自己的设置（输出格式 / 输出目录）。
 *
 * <p>落在 `dataDir/settings.json` —— 按插件硬规矩，升级只保留 `data/`，
 * 所以放这儿的东西不会被下一次装包冲掉。
 */
final class Store {

    private static final String FILE = "settings.json";

    static String fmt = Fmt.def();
    static String outDir = "";

    private static File sFile;

    private Store() {
    }

    static void load(File dataDir, String defOut) {
        if (outDir == null || outDir.length() == 0) outDir = defOut;
        if (dataDir == null) return;
        try {
            if (!dataDir.isDirectory()) dataDir.mkdirs();
            sFile = new File(dataDir, FILE);
            if (!sFile.isFile()) return;
            byte[] buf = new byte[(int) Math.min(sFile.length(), 64 * 1024)];
            FileInputStream in = new FileInputStream(sFile);
            int n = 0;
            while (n < buf.length) {
                int r = in.read(buf, n, buf.length - n);
                if (r <= 0) break;
                n += r;
            }
            in.close();
            JSONObject o = new JSONObject(new String(buf, 0, n, "UTF-8"));
            String f = o.optString("fmt", "");
            if (Fmt.valid(f)) fmt = Fmt.norm(f);
            String d = o.optString("outDir", "");
            /* 这里只做**形状**过滤（绝对路径、不许 ..）；"必须落在 files/ 之下"
               由 Main.onLoad 调 checkDirStatic 再核一次（安全 L7：坏设置不许持久化成行为） */
            if (d != null && d.length() > 0 && d.length() < 4096
                    && d.charAt(0) == '/' && d.indexOf("..") < 0) {
                outDir = new File(d).getAbsolutePath();
            }
        } catch (Throwable t) {
            android.util.Log.w("FlmConvert", "读设置失败（用默认值）", t);
        }
    }

    static void save() {
        if (sFile == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("fmt", fmt);
            o.put("outDir", outDir);
            FileOutputStream out = new FileOutputStream(sFile);
            out.write(o.toString().getBytes("UTF-8"));
            out.close();
        } catch (Throwable t) {
            android.util.Log.w("FlmConvert", "存设置失败", t);
        }
    }
}
