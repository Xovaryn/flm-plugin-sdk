package com.flm.convert;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * 最小 WAV 写入器：先占 44 字节头，边写边记账，关闭时回填长度。
 *
 * <p>4.0.0 那一版把 WAV 也交给 ffmpeg 写；降级路径里没有 ffmpeg，就自己写 ——
 * WAV 头是纯字节活，比引一个库更省事。
 *
 * <p>三个来自审查的修正：
 * <ul>
 *   <li>**64 KB 内部缓冲**（性能 P3）：/sdcard 是 FUSE，一小时输出 635 MB 时直接写会有
 *       3.8–15.5 万次 syscall；缓冲后降到约 9.7 千次。</li>
 *   <li>**close() 返回成败**（安全 M4）：以前吞掉异常，磁盘满也会显示「✓ 完成」。</li>
 *   <li>**构造失败要关句柄**（安全 M5）：以前 new 抛异常时 fd 泄漏。</li>
 * </ul>
 */
final class Wav {

    private static final int BUF = 64 * 1024;

    private final RandomAccessFile f;
    private final String path;
    private final int rate;
    private final int ch;
    private final int bits;

    private final byte[] buf = new byte[BUF];
    private int bufLen = 0;
    private long data = 0;
    private boolean closed = false;
    private String fail = "";

    Wav(File out, int rate, int ch, int bits) throws Exception {
        this.rate = rate > 0 ? rate : 44100;
        this.ch = ch > 0 ? ch : 2;
        this.bits = bits > 0 ? bits : 16;
        this.path = out.getAbsolutePath();
        File dir = out.getParentFile();
        if (dir != null && !dir.isDirectory()) dir.mkdirs();
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(out, "rw");
            raf.setLength(0);
            raf.write(new byte[44]);
        } catch (Throwable t) {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
            throw (t instanceof Exception) ? (Exception) t : new Exception(t);
        }
        f = raf;
    }

    void write(byte[] src, int off, int len) throws Exception {
        if (closed || len <= 0) return;
        while (len > 0) {
            int room = BUF - bufLen;
            int n = Math.min(room, len);
            System.arraycopy(src, off, buf, bufLen, n);
            bufLen += n;
            off += n;
            len -= n;
            data += n;
            if (bufLen == BUF) flushBuf();
        }
    }

    private void flushBuf() throws Exception {
        if (bufLen <= 0) return;
        f.write(buf, 0, bufLen);
        bufLen = 0;
    }

    /** 已写入的 PCM 字节数（不含 44 字节头）。 */
    long bytes() {
        return data;
    }

    /** 关闭并回填头。@return true = 数据完整落盘 */
    boolean close() {
        if (closed) return fail.length() == 0;
        closed = true;
        try {
            flushBuf();
            int blockAlign = ch * (bits / 8);
            long byteRate = (long) rate * blockAlign;
            f.seek(0);
            f.write("RIFF".getBytes("US-ASCII"));
            f.write(le32(36 + data));
            f.write("WAVE".getBytes("US-ASCII"));
            f.write("fmt ".getBytes("US-ASCII"));
            f.write(le32(16));
            f.write(le16(1));                 /* PCM */
            f.write(le16(ch));
            f.write(le32(rate));
            f.write(le32(byteRate));
            f.write(le16(blockAlign));
            f.write(le16(bits));
            f.write("data".getBytes("US-ASCII"));
            f.write(le32(data));
            f.getFD().sync();
        } catch (Throwable t) {
            fail = "写 WAV 头失败：" + t + "（" + path + "）";
            android.util.Log.e("FlmConvert", fail);
        } finally {
            try {
                f.close();
            } catch (Throwable t2) {
                if (fail.length() == 0) fail = "关文件失败：" + t2;
            }
        }
        return fail.length() == 0;
    }

    String error() {
        return fail;
    }

    private static byte[] le32(long v) {
        return new byte[]{(byte) (v & 0xff), (byte) ((v >> 8) & 0xff),
                (byte) ((v >> 16) & 0xff), (byte) ((v >> 24) & 0xff)};
    }

    private static byte[] le16(int v) {
        return new byte[]{(byte) (v & 0xff), (byte) ((v >> 8) & 0xff)};
    }
}
