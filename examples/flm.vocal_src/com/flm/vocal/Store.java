package com.flm.vocal;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/** 一点持久状态：上次用的档位、上次选文件的目录、模型安装标记。 */
final class Store {

    private static final String FILE = "store.json";
    private JSONObject o = new JSONObject();

    static Store load(File dir) {
        Store s = new Store();
        File f = new File(dir, FILE);
        if (f.isFile()) {
            try {
                byte[] b = new byte[(int) f.length()];
                FileInputStream in = new FileInputStream(f);
                int n = in.read(b);
                in.close();
                s.o = new JSONObject(new String(b, 0, Math.max(0, n), "UTF-8"));
            } catch (Throwable ignored) {
            }
        }
        return s;
    }

    void save(File dir) {
        try {
            dir.mkdirs();
            FileOutputStream fo = new FileOutputStream(new File(dir, FILE));
            fo.write(o.toString().getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) {
        }
    }

    String s(String k, String def) {
        String v = o.optString(k, def);
        return v == null ? def : v;
    }

    void put(String k, Object v) {
        try {
            o.put(k, v);
        } catch (Throwable ignored) {
        }
    }
}
