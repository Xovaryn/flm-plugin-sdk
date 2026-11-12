package com.flm.vocal;

/** native 内核入口 —— 只有加载成功才说 ok，失败把异常原文留给自检。 */
final class Native {

    static boolean ok = false;
    static String err = "";
    static String path = "";

    private Native() { }

    static synchronized boolean load(String packDir) {
        if (ok) return true;
        String p = (packDir == null ? "" : packDir) + "/lib/arm64-v8a/libvocal.so";
        path = p;
        try {
            System.load(p);
            ok = true;
            err = "";
            return true;
        } catch (Throwable t) {
            err = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        /* ★ 第二次加载的坑：同一个 .so 已经被**另一个 classloader** 装载过时，Android 会拒绝
           （"already loaded in another classloader"）。面板软重载 / 插件热更新都会走到这里。
           绕法：把 .so 复制成一个新路径再 load —— 同一个文件不同路径属于不同库，互不冲突。
           33 KB 一份，副本放 cache，多了就清掉旧的。 */
        try {
            java.io.File dir = Host.cacheDir();
            java.io.File[] old = dir.listFiles();
            if (old != null) {
                for (java.io.File f : old) {
                    if (f.getName().startsWith("libvocal_") && f.getName().endsWith(".so")) f.delete();
                }
            }
            java.io.File dst = new java.io.File(dir, "libvocal_" + System.nanoTime() + ".so");
            java.io.FileInputStream in = new java.io.FileInputStream(p);
            java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
            byte[] b = new byte[32 * 1024];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            in.close();
            out.close();
            dst.setReadable(true, false);
            System.load(dst.getAbsolutePath());
            ok = true;
            err = "";
        } catch (Throwable t2) {
            ok = false;
            err = err + " / 副本 " + t2.getClass().getSimpleName() + ": " + t2.getMessage();
        }
        return ok;
    }

    static native String version();

    static native String lastError();

    static native double bench(int iters);

    static native long open(String onnxPath);

    /** tier：fast / mid / fine —— 三档共用一份权重，差别在 native 里的推理量。
     *  gamma <= 0 表示用档位默认的人声回收量，> 0 表示用户在页面上手动设的值。 */
    static native int run(long h, String inWav, String outVocals, String outInstr,
                          String tier, float gamma, Progress cb);

    /** 让正在跑的分离在下一个块边界停下（块 ≈ 几百毫秒）。run 会返回 -4。
     *  只置一个标志，不碰 native 里的任何缓冲 —— 所以可以在任意线程调用。 */
    static native void cancel();

    /** 档位默认的人声回收量（UI 显示"跟随档位"时用） */
    static native float tierGamma(String tier);

    /** 档位对应的算法说明，给 UI 显示用 */
    static native String cfg(String tier);

    static native void close(long h);

    interface Progress { void p(int percent); }
}
