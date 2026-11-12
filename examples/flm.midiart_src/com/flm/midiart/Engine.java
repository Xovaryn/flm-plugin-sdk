package com.flm.midiart;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 引擎通道 —— 给 FLM 进程里那个探针发一条命令，把它写回来的结果读走。
 *
 * <h3>为什么是文件而不是别的</h3>
 * 插件是 dex，跑在 FLM 进程里；探针是一段 Frida 脚本，也在这个进程里，由 APK 自带的
 * gadget 在启动时拉起（{@code files/flm_ai_on} 是开关）。两者之间已经有一条跑过上千音符的
 * 通道：
 * <pre>
 *   files/flm_ai_cmd.txt  ← {"id":&lt;毫秒&gt;,"op":"…","args":{…}}
 *   files/flm_ai_out.txt  → {"id":…,"ok":true,"data":{…}}
 * </pre>
 * 插件和它同 uid、同目录，读写都是普通的文件 IO，不需要绑服务、不需要 socket、
 * 也不会因为宿主重建页面而断掉。
 *
 * <h3>为什么不自己调 native</h3>
 * 能调 —— 工程里有 {@code libmidiart.so} 的雏形（dlopen libFLM.so + dlsym + RTTI 找对象）。
 * 但那条路要把「建通道 → 换模块 → 改名 → 写音符」整套用 C 重写一遍，而探针那份实现
 * 已经在真机上用 1284 个音符验过（0 失败）。**移植不是重写**：把已知正确的逻辑换一遍，
 * 换来的只有新 bug。
 *
 * <h3>进度</h3>
 * 导入是一个 1~4 秒的阻塞调用，中途没法再发命令（通道是单条的）。所以探针每写完一批音符
 * 就把进度**覆盖写**到 {@code files/flm_ai_progress.json}，插件这边直接读文件画进度条 ——
 * 不占用命令通道，也不打扰正在跑的导入。
 */
final class Engine {

    /** FLM 自己的私有目录；插件和它同 uid，直接读写。 */
    static final String DIR = "/data/data/com.imageline.FLM/files";
    static final String CMD = DIR + "/flm_ai_cmd.txt";
    static final String OUT = DIR + "/flm_ai_out.txt";
    static final String PROG = DIR + "/flm_ai_progress.json";
    static final String ON = DIR + "/flm_ai_on";
    static final String TOOL = DIR + "/flm_ai_tool.js";

    private static long sSeq = 0;

    private Engine() {
    }

    /** 探针是不是装了（开关 + 脚本都在）。真的活着还要 {@link #alive()} 才知道。 */
    static boolean installed() {
        try {
            return new File(ON).exists() && new File(TOOL).isFile();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 通一次话确认探针真的在跑。
     *
     * <p>用 {@code nopicker{on:false}}：它只做一次 {@code Interceptor.revert}（本来就没开时
     * 是空操作），不扫堆、不碰引擎，是最便宜的探活命令。
     */
    static boolean alive() {
        if (!installed()) return false;
        JSONObject r = send("nopicker", "{\"on\":false}", 1600);
        return r != null && r.optBoolean("ok", false);
    }

    /**
     * 发一条命令并等结果。
     *
     * @param timeoutMs 等多久（导入这种长命令要给足，1284 音符实测约 2~4 秒）
     * @return 回包里的 {@code data} —— 探针把业务结果放在这一层；超时/出错返回 null
     */
    static JSONObject send(String op, String argsJson, long timeoutMs) {
        JSONObject r = raw(op, argsJson, timeoutMs);
        if (r == null) return null;
        return r.optJSONObject("data");
    }

    /** 原样回包（带 id / ok / data），出错时用来拿错误信息。 */
    static JSONObject raw(String op, String argsJson, long timeoutMs) {
        String id;
        synchronized (Engine.class) {
            sSeq = (sSeq + 1) & 0xFFFFF;
            id = String.valueOf(System.currentTimeMillis()) + "-" + sSeq;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("id", id);
            body.put("op", op);
            body.put("args", new JSONObject(argsJson == null || argsJson.length() == 0
                    ? "{}" : argsJson));
            if (!write(CMD, body.toString())) return null;
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "写命令失败：" + t);
            return null;
        }
        long t0 = android.os.SystemClock.uptimeMillis();
        while (android.os.SystemClock.uptimeMillis() - t0 < timeoutMs) {
            String s = read(OUT);
            if (s != null && s.length() > 2) {
                try {
                    JSONObject o = new JSONObject(s);
                    if (id.equals(o.optString("id", ""))) {
                        o.put("_ms", android.os.SystemClock.uptimeMillis() - t0);
                        return o;
                    }
                } catch (Throwable ignored) {
                    /* 探针正在写、读到半截 JSON —— 下一轮再看 */
                }
            }
            try {
                Thread.sleep(24);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        android.util.Log.w("FlmMidiArt", "命令超时：" + op);
        return null;
    }

    /** 读探针写下的导入进度；没有就返回 null。 */
    static JSONObject progress() {
        String s = read(PROG);
        if (s == null || s.length() < 2) return null;
        try {
            return new JSONObject(s);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 把进度文件删掉（下一次导入从 0 开始画，不会闪一下上次的 100%）。 */
    static void clearProgress() {
        try {
            new File(PROG).delete();
        } catch (Throwable ignored) {
        }
    }

    /* ---------------------------------------------------------------- 文件 */

    private static boolean write(String path, String s) {
        FileOutputStream fo = null;
        try {
            fo = new FileOutputStream(path, false);
            fo.write(s.getBytes("UTF-8"));
            fo.flush();
            return true;
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "写 " + path + " 失败：" + t);
            return false;
        } finally {
            if (fo != null) try {
                fo.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String read(String path) {
        FileInputStream fi = null;
        try {
            File f = new File(path);
            if (!f.isFile() || f.length() <= 0 || f.length() > 8 * 1024 * 1024) return null;
            fi = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream((int) f.length());
            byte[] buf = new byte[8192];
            int n;
            while ((n = fi.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (fi != null) try {
                fi.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
