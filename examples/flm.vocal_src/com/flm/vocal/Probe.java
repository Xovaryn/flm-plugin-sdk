package com.flm.vocal;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;

/**
 * 探针通道：把「建两条音频轨并导入音频」这种引擎操作交给 Frida 侧的 flm_ai_tool.js。
 *
 * <p>为什么不让插件自己调引擎：插件是 dex + 纯 Java，碰不到 C++ 对象；探针那边已经有
 * {@code audioadd}（低层四步：建通道 → 建音频轨 → 建片段 → 采样入库），是 2026-10 就验证过的路。
 * 协议是文件：写 {@code flm_ai_cmd.txt}，读 {@code flm_ai_out.txt}。
 */
final class Probe {

    static File dir() { return Host.filesDir(); }

    static boolean alive() {
        return new File(dir(), "flm_ai_on").isFile()
                && new File(dir(), "flm_ai_tool.js").isFile();
    }

    /**
     * 发一条命令给探针并等它的回包。
     *
     * @return 回包的 {@code data} 对象；超时/异常返回 null（调用方自己决定怎么兜底）
     */
    private static JSONObject send(String op, JSONObject args, int ms) {
        if (!alive()) return null;
        long id = System.currentTimeMillis();
        try {
            JSONObject cmd = new JSONObject();
            cmd.put("id", id);
            cmd.put("op", op);
            cmd.put("args", args == null ? new JSONObject() : args);

            File out = new File(dir(), "flm_ai_out.txt");
            long before = out.isFile() ? out.lastModified() : 0;
            FileOutputStream fo = new FileOutputStream(new File(dir(), "flm_ai_cmd.txt"));
            fo.write(cmd.toString().getBytes("UTF-8"));
            fo.close();

            long t0 = System.currentTimeMillis();
            while (System.currentTimeMillis() - t0 < ms) {
                Thread.sleep(150);
                if (!out.isFile()) continue;
                if (out.lastModified() == before) continue;
                String txt = tail(out);
                if (txt.length() == 0) continue;
                JSONObject r;
                try { r = new JSONObject(txt); } catch (Throwable t) { continue; }
                if (r.optLong("id", -1) != id) continue;
                if (!r.optBoolean("ok", false)) return null;
                return r.optJSONObject("data");
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 工程里现有的音频通道名（读不到就返回空表 —— 调用方按"没有"处理，宁可重复也不卡住导入）。
     *
     * <p>探针的 {@code chanlist} 回包形如
     * {@code {"seq":..,"count":3,"channels":[{"num":0,"name":"MASTER"},..]}}。
     */
    static java.util.List<String> chanNames() {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        JSONObject d = send("chanlist", null, 6000);
        if (d == null) return out;
        try {
            org.json.JSONArray a = d.optJSONArray("channels");
            if (a == null) return out;
            for (int i = 0; i < a.length(); i++) {
                JSONObject c = a.optJSONObject(i);
                if (c == null) continue;
                String n = c.optString("name", "");
                if (n.length() > 0) out.add(n);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** @return 空串=成功；否则可读原因 */
    static String audioAdd(File audio, String importDir) {
        if (!alive()) return "导入开关没开，先把导入打开";
        long id = System.currentTimeMillis();
        try {
            JSONObject cmd = new JSONObject();
            cmd.put("id", id);
            cmd.put("op", "audioadd");
            JSONObject a = new JSONObject();
            a.put("path", audio.getAbsolutePath());
            a.put("importDir", importDir);
            a.put("mark", true);
            cmd.put("args", a);

            File out = new File(dir(), "flm_ai_out.txt");
            long before = out.isFile() ? out.lastModified() : 0;
            FileOutputStream fo = new FileOutputStream(new File(dir(), "flm_ai_cmd.txt"));
            fo.write(cmd.toString().getBytes("UTF-8"));
            fo.close();

            long t0 = System.currentTimeMillis();
            while (System.currentTimeMillis() - t0 < 12000) {
                Thread.sleep(200);
                if (!out.isFile()) continue;
                if (out.lastModified() == before) continue;
                String txt = tail(out);
                if (txt.length() == 0) continue;
                JSONObject r;
                try { r = new JSONObject(txt); } catch (Throwable t) { continue; }
                if (r.optLong("id", -1) != id) continue;
                /* ★ 2026-11-11：外壳的 ok 只代表「命令跑完了」，**不代表引擎真的导进去了**。
                   实测：CreateAudioChannel 里 abort 的时候，回包是
                     {"ok":true,"data":{"ok":false,"err":"…abort was called"}}
                   只看外壳 ok 就会弹"已导入到当前工程"，而工程里什么都没有 ——
                   这正是用户看到的"显示导入成功但没导入"。所以 data.ok=false 一律当失败。 */
                if (r.optBoolean("ok", false)) {
                    JSONObject d = r.optJSONObject("data");
                    if (d != null && !d.optBoolean("ok", true)) {
                        String de = d.optString("err", "");
                        return de.length() == 0 ? "导入没成功（引擎拒绝了）" : "导入没成功：" + de;
                    }
                    return "";
                }
                String err = r.optString("err", "");
                return err.length() == 0 ? "这次导入被拒绝了" : "导入被拒绝：" + err;
            }
            /* 超时**不等于没做**：命令文件已经写出去了，探针晚一点照样会执行。
               所以这里不能只说"没回话"，得提醒用户先看机架，免得再点一次叠出重复轨。 */
            return "12 秒没回应 · 可能已经导入，先看通道机架再决定要不要重试";
        } catch (Throwable t) {
            return "导入失败：" + t.getClass().getSimpleName();
        }
    }

    /** 取文件里最后一行非空内容（探针是逐行追加写的）。 */
    private static String tail(File f) {
        try {
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            long len = raf.length();
            long from = Math.max(0, len - 4096);
            raf.seek(from);
            byte[] b = new byte[(int) (len - from)];
            raf.readFully(b);
            raf.close();
            String s = new String(b, "UTF-8");
            int nl = s.lastIndexOf('\n', s.length() - 2);
            String last = nl >= 0 ? s.substring(nl + 1) : s;
            return last.trim();
        } catch (Throwable t) {
            return "";
        }
    }
}
