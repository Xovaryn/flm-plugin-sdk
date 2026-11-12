package com.flm.codec;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Locale;

/**
 * `flm.codec` —— **前置插件**：只装引擎，没有界面。
 *
 * <p>它自己带两样原生东西（都在包里的 `assets/`，安装时被解到插件目录）：
 * <ul>
 *   <li>`libffmpegjni.so`（13.4 MB，4.0.0 用的同一个二进制）</li>
 *   <li>`libflmcodec.so`（6.5 KB，JNI 中转层：dlopen 前者并按符号名转发调用）</li>
 * </ul>
 * 运行期 `System.load(<绝对路径>)` 把中转层装进来，再由它 dlopen ffmpeg ——
 * 实测（探针 App，targetSdk 36 / untrusted_app）：**插件包里的 .so 可以加载**，
 * 但**不能当可执行文件 exec**（那条是 WPS 式的 SELinux 拒绝，与本插件无关）。
 *
 * <p>给别的插件用的操作（全部可被 `FlmPackRuntime.call` / `api.packCall` 调）：
 * <pre>
 *   ping                                  → {pong, ready, formats}
 *   engine.info                           → {ready, loaded, why, formats}
 *   engine.begin {in,out,fmt}             → {ok, id}          立刻返回，后台转
 *   engine.poll  {id}                     → {state, size, err}
 *   engine.cancel{id}                     → {ok}              当前文件转完就停
 *   engine.run   {argv:[...]}             → {ok, rc}          同步跑一条（自检用）
 *   engine.selftest {fmt}                 → {ok, size, ms, err}
 * </pre>
 */
public final class Main {

    static final String TAG = "FlmCodec";
    static final String VER = "1.0.0";

    /** 支持的输出格式（与 4.0.0 的 argsForFormat 一致）。 */
    static final String[] FMT = {"mp3", "wav", "flac", "ogg", "opus", "m4a", "aiff"};

    private static Main sInst;

    /** 引擎状态：0 = 没试过，1 = 就绪，<0 = 失败（-1 dlopen 失败，-2 符号缺失）。 */
    private static volatile int sReady = 0;
    private static volatile String sWhy = "";

    private static final Object sLock = new Object();
    private static final ArrayList<Job> sJobs = new ArrayList<Job>();
    private static int sSeq = 0;

    private static String packId = "";
    private static String dir = "";
    private static String dataDir = "";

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
        ensureAssets();
    }

    public void onUnload() {
        synchronized (sLock) {
            for (int i = 0; i < sJobs.size(); i++) sJobs.get(i).cancel = true;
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
            if ("engine.info".equals(o)) return info();
            if ("engine.begin".equals(o)) return begin(a);
            if ("engine.poll".equals(o)) return poll(a);
            if ("engine.cancel".equals(o)) return cancel(a);
            if ("engine.run".equals(o)) return run(a);
            if ("engine.selftest".equals(o)) return selftest(a);
            return err("没有这个 op：" + o);
        } catch (Throwable t) {
            android.util.Log.e(TAG, "op " + o + " 抛异常", t);
            return err(String.valueOf(t));
        }
    }

    /* ================================================================ 引擎装载 */

    /**
     * 把包里的两个 .so 落到插件目录，并装载。
     * 只做一次；失败把原因留在 {@link #sWhy} 里（`engine.info` / `ping` 会带出去）。
     */
    private static int ensureEngine() {
        if (sReady != 0) return sReady;
        synchronized (sLock) {
            if (sReady != 0) return sReady;
            try {
                File codec = find("libflmcodec.so");
                File ff = find("libffmpegjni.so");
                if (!codec.isFile() || codec.length() < 1024) {
                    sWhy = "包里缺 libflmcodec.so（" + codec.getAbsolutePath() + "）";
                    sReady = -1;
                    return sReady;
                }
                if (!ff.isFile() || ff.length() < 1024) {
                    sWhy = "包里缺 libffmpegjni.so（" + ff.getAbsolutePath() + "）";
                    sReady = -1;
                    return sReady;
                }
                System.load(codec.getAbsolutePath());
                int r = Native.load(ff.getAbsolutePath());
                if (r != 0) {
                    sWhy = (r == 1 ? "dlopen libffmpegjni.so 失败"
                            : r == 2 ? "libffmpegjni.so 里找不到 PetFFmpeg_run 符号"
                            : "装载失败 code=" + r);
                    sReady = -r;
                    return sReady;
                }
                if (Native.ready() != 0) {
                    sWhy = "中转层没就绪";
                    sReady = -2;
                    return sReady;
                }
                sReady = 1;
                sWhy = "";
                android.util.Log.i(TAG, "引擎就绪：" + ff.getAbsolutePath());
            } catch (Throwable t) {
                sWhy = "装载异常：" + t;
                sReady = -1;
                android.util.Log.e(TAG, sWhy, t);
            }
            return sReady;
        }
    }

    /* ================================================================ 各 op */

    private String ping() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("pong", true);
            o.put("ver", VER);
            o.put("ready", sReady == 1);
            o.put("loaded", sReady);
            o.put("formats", FMT.length);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    private String info() {
        JSONObject o = new JSONObject();
        int r = ensureEngine();
        try {
            o.put("ok", true);
            o.put("loaded", r);
            o.put("ready", r == 1);
            o.put("why", sWhy);
            JSONArray arr = new JSONArray();
            for (int i = 0; i < FMT.length; i++) arr.put(FMT[i]);
            o.put("formats", arr);
            o.put("dir", dir);
            o.put("ver", VER);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /** 起一个后台转换任务，立刻返回 id。 */
    private String begin(JSONObject a) {
        String in = a.optString("in", "");
        String out = a.optString("out", "");
        String fmt = norm(a.optString("fmt", "mp3"));
        if (in.length() == 0 || out.length() == 0) return err("in/out 不能为空");
        if (argsOf(fmt) == null) return err("不支持的格式：" + fmt);
        File fi = new File(in);
        File fo = new File(out);
        if (!fi.isFile() || !fi.canRead()) return err("源文件读不到：" + in);
        if (fi.length() <= 0) return err("源文件是空的");
        try {
            if (fi.getCanonicalPath().equals(fo.getCanonicalPath())) return err("源与目标同一个文件");
        } catch (Throwable ignored) {
        }
        int r = ensureEngine();
        if (r != 1) return err("引擎没就绪：" + sWhy);
        Job j;
        synchronized (sLock) {
            j = new Job(++sSeq, fi, fo, fmt);
            sJobs.add(j);
            /* 只留最近 32 条，防止长时间使用后列表无限长 */
            while (sJobs.size() > 32) sJobs.remove(0);
        }
        j.start();
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("id", j.id);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    private String poll(JSONObject a) {
        int id = a.optInt("id", -1);
        Job j = find(id);
        if (j == null) return err("没有这个任务：" + id);
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("id", j.id);
            o.put("state", j.state);
            o.put("size", j.out.isFile() ? j.out.length() : 0);
            o.put("err", j.err);
            o.put("ms", j.ms);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    private String cancel(JSONObject a) {
        int id = a.optInt("id", -1);
        Job j = find(id);
        if (j != null) j.cancel = true;
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("cancel", j != null);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /** 同步跑一条 argv（自检 / 高级用法）。 */
    private String run(JSONObject a) {
        int r = ensureEngine();
        if (r != 1) return err("引擎没就绪：" + sWhy);
        JSONArray arr = a.optJSONArray("argv");
        if (arr == null || arr.length() < 2) return err("argv 太短");
        String[] argv = new String[arr.length()];
        for (int i = 0; i < arr.length(); i++) argv[i] = arr.optString(i, "");
        argv[0] = "ffmpeg";
        int rc;
        synchronized (sRun) {
            rc = Native.run(argv);
        }
        JSONObject o = new JSONObject();
        try {
            o.put("ok", rc == 0);
            o.put("rc", rc);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /** 现场生成 1 秒 440Hz 测试音并转一遍 —— 不选文件也能验引擎。 */
    private String selftest(JSONObject a) {
        String fmt = norm(a.optString("fmt", "mp3"));
        JSONObject o = new JSONObject();
        int r = ensureEngine();
        if (r != 1) {
            try {
                o.put("ok", false);
                o.put("err", "引擎没就绪：" + sWhy);
            } catch (Throwable ignored) {
            }
            return o.toString();
        }
        File d = tmpDir();
        if (d == null) return err("拿不到临时目录");
        File in = new File(d, "selftest_in.wav");
        File out = new File(d, "selftest_out." + fmt);
        try {
            writeSine(in, 1.0);
            if (out.exists()) out.delete();
            long t0 = System.currentTimeMillis();
            boolean ok = convertBlocking(in, out, fmt);
            long ms = System.currentTimeMillis() - t0;
            o.put("ok", ok);
            o.put("fmt", fmt);
            o.put("ms", ms);
            o.put("size", out.isFile() ? out.length() : 0);
            o.put("out", out.getAbsolutePath());
            if (!ok) o.put("err", "ffmpeg 返回失败");
            else o.put("msg", "自检通过：" + fmt.toUpperCase(Locale.US) + " "
                    + ((out.length() + 1023) / 1024) + " KB / " + ms + " ms");
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("err", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /* ================================================================ 转换核心 */

    private static final Object sRun = new Object();

    /** 同步转一个文件（4.0.0 那条命令，逐字一致：-vn + 格式参数）。 */
    static boolean convertBlocking(File in, File out, String fmt) {
        String opt = argsOf(fmt);
        if (opt == null) return false;
        File dir = out.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return false;
        ArrayList<String> cmd = new ArrayList<String>(12);
        cmd.add("ffmpeg");
        cmd.add("-hide_banner");
        cmd.add("-y");
        cmd.add("-i");
        cmd.add(in.getAbsolutePath());
        cmd.add("-vn");
        String[] parts = opt.split(" ");
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].length() > 0) cmd.add(parts[i]);
        }
        cmd.add(out.getAbsolutePath());
        int rc;
        synchronized (sRun) {
            rc = Native.run(cmd.toArray(new String[0]));
        }
        return rc == 0 && out.isFile() && out.length() > 0;
    }

    private static String argsOf(String fmt) {
        String f = norm(fmt);
        if (f.equals("mp3")) return "-codec:a libmp3lame -b:a 320k -ar 44100";
        if (f.equals("wav")) return "-codec:a pcm_s16le -ar 44100";
        if (f.equals("flac")) return "-codec:a flac -ar 44100";
        if (f.equals("ogg")) return "-codec:a libvorbis -q:a 5 -ar 44100";
        if (f.equals("opus")) return "-codec:a libopus -b:a 192k -ar 48000";
        if (f.equals("m4a")) return "-codec:a aac -b:a 320k -ar 44100";
        if (f.equals("aiff")) return "-codec:a pcm_s16be -ar 44100";
        return null;
    }

    static String norm(String f) {
        return f == null ? "" : f.trim().toLowerCase(Locale.US);
    }

    static String[] formats() {
        return FMT.clone();
    }

    private Job find(int id) {
        synchronized (sLock) {
            for (int i = 0; i < sJobs.size(); i++) {
                if (sJobs.get(i).id == id) return sJobs.get(i);
            }
        }
        return null;
    }

    private File tmpDir() {
        try {
            if (dataDir != null && dataDir.length() > 0) {
                File d = new File(dataDir, "tmp");
                if (!d.isDirectory()) d.mkdirs();
                return d;
            }
            File d = new File(dir, "tmp");
            if (!d.isDirectory()) d.mkdirs();
            return d;
        } catch (Throwable t) {
            return null;
        }
    }

    /* ================================================================ 资产落地 */

    /**
     * .so 究竟在哪：包根 或 包里的 `assets/` —— 两个位置都认，不做拷贝
     * （拷一份等于磁盘上多 13 MB，没必要）。
     */
    static File find(String name) {
        File a = new File(dir, name);
        if (a.isFile() && a.length() > 1024) return a;
        File b = new File(new File(dir, "assets"), name);
        if (b.isFile() && b.length() > 1024) return b;
        return a;
    }

    private void ensureAssets() {
        /* 只在日志里说一句它到底在哪，真正装载在 ensureEngine() 里做（懒加载） */
        try {
            android.util.Log.i(TAG, "codec=" + find("libflmcodec.so") + " ff=" + find("libffmpegjni.so"));
        } catch (Throwable ignored) {
        }
    }

    private static void writeSine(File out, double seconds) throws Exception {
        int rate = 44100;
        int n = (int) (rate * seconds);
        int data = n * 4;
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44 + data)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes("US-ASCII")).putInt(36 + data)
                .put("WAVE".getBytes("US-ASCII")).put("fmt ".getBytes("US-ASCII"))
                .putInt(16).putShort((short) 1).putShort((short) 2).putInt(rate)
                .putInt(rate * 4).putShort((short) 4).putShort((short) 16)
                .put("data".getBytes("US-ASCII")).putInt(data);
        for (int i = 0; i < n; i++) {
            short v = (short) (Math.sin(2 * Math.PI * 440.0 * i / rate) * 8000);
            b.putShort(v).putShort(v);
        }
        java.io.FileOutputStream fo = new java.io.FileOutputStream(out);
        fo.write(b.array());
        fo.close();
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

    /* ================================================================ 任务 */

    static final class Job implements Runnable {
        final int id;
        final File in;
        final File out;
        final String fmt;
        volatile String state = "run";
        volatile String err = "";
        volatile long ms = 0;
        volatile boolean cancel = false;

        Job(int id, File in, File out, String fmt) {
            this.id = id;
            this.in = in;
            this.out = out;
            this.fmt = fmt;
        }

        void start() {
            Thread t = new Thread(this, "flm-codec-" + id);
            t.setPriority(Thread.MIN_PRIORITY);
            t.start();
        }

        public void run() {
            long t0 = System.currentTimeMillis();
            try {
                if (cancel) {
                    state = "cancel";
                    return;
                }
                boolean ok = convertBlocking(in, out, fmt);
                ms = System.currentTimeMillis() - t0;
                if (ok) {
                    state = "ok";
                } else {
                    state = "err";
                    err = "ffmpeg 返回失败或输出为空";
                }
            } catch (Throwable t) {
                state = "err";
                err = String.valueOf(t);
            }
        }
    }
}
