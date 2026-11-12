package com.flm.convert;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 降级引擎：只用 Android 框架（MediaExtractor 解容器 + MediaCodec 解码）把**任意音视频里的音轨**
 * 解成 PCM，自己写成 WAV。
 *
 * <p>能覆盖的场景：视频提音轨（mp4/mkv/webm/ts…系统能解的都能解）、把 mp3/flac/ogg/m4a 转成 WAV。
 * 不能覆盖的：MP3/FLAC/OGG/OPUS/M4A 的**编码** —— 框架里没有这些编码器，那是宿主引擎的活。
 *
 * <p>4.0.0 的注释里写过"MediaCodec 只有 13~15 倍速"，那是相对 ffmpeg 的软解；够用，
 * 而且这条路不依赖任何原生库。
 */
final class Fw implements Eng {

    /** 单个文件最多解这么久（防止畸形文件把线程钉死；ffmpeg 那边没有这道闸，这边要有）。 */
    private static final long DEADLINE_MS = 20 * 60 * 1000L;

    private String err = "";

    @Override
    public boolean ok() {
        return true;
    }

    @Override
    public boolean supports(String fmt) {
        return "wav".equals(Fmt.norm(fmt));
    }

    @Override
    public String label() {
        return "系统解码器（只能出 WAV）";
    }

    @Override
    public String err() {
        return err;
    }

    @Override
    public boolean convert(File in, File out, String fmt) {
        err = "";
        if (!supports(fmt)) {
            err = "没有转码引擎时只能输出 WAV";
            return false;
        }
        if (in == null || out == null || !in.isFile() || !in.canRead()) {
            err = "源文件读不到";
            return false;
        }
        /* ★ 同文件闸（安全审查 H1）：降级路径以前没有这道闸，而 Wav 构造会 setLength(0)，
           于是"源=目标"时先把源截断、再在 finally 里把源删掉 —— 用户的原始文件直接没了。
           引擎那条路（flm.codec）本来就有这道闸，这里补齐。 */
        try {
            if (in.getCanonicalPath().equals(out.getCanonicalPath())) {
                err = "源与目标同一个文件，拒绝转换";
                return false;
            }
        } catch (Throwable t) {
            err = "路径解析失败：" + t;
            return false;
        }
        boolean existedBefore = out.exists();     /* 失败时只删"我新建的"，不删用户原有的成果（H2） */
        try {
            return toWav(in, out, existedBefore);
        } catch (Throwable t) {
            err = "解码失败：" + t;
            return false;
        }
    }

    /* ------------------------------------------------------------------ 核心 */

    private boolean toWav(File in, File out, boolean existedBefore) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        Wav w = null;
        boolean ok = false;
        try {
            ex.setDataSource(in.getAbsolutePath());
            int track = -1;
            MediaFormat tf = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f == null ? null : f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    tf = f;
                    break;
                }
            }
            if (track < 0) {
                err = "这个文件里没有音轨";
                return false;
            }
            ex.selectTrack(track);
            String mime = tf.getString(MediaFormat.KEY_MIME);
            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(tf, null, null, 0);
            dec.start();

            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            boolean inDone = false;
            boolean outDone = false;
            long t0 = System.currentTimeMillis();
            int rate = tf.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? tf.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int ch = tf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? tf.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            boolean f32 = false;

            while (!outDone) {
                if (System.currentTimeMillis() - t0 > DEADLINE_MS) {
                    err = "解码超时（20 分钟）";
                    return false;
                }
                if (!inDone) {
                    int ii = dec.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(ii);
                        int sz = ib == null ? -1 : ex.readSampleData(ib, 0);
                        if (sz < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, sz, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int oi = dec.dequeueOutputBuffer(bi, 10000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    /* ★ 只认第一次：重复收到时绝不能重建 Wav（那会把已写的 PCM 清空） */
                    if (w == null) {
                        MediaFormat of = dec.getOutputFormat();
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        }
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        }
                        f32 = isFloat(of);
                        w = new Wav(out, rate, ch, 16);
                    }
                } else if (oi >= 0) {
                    ByteBuffer ob = dec.getOutputBuffer(oi);
                    if (w == null) w = new Wav(out, rate, ch, 16);
                    if (ob != null && bi.size > 0) {
                        byte[] tmp = new byte[bi.size];
                        ob.position(bi.offset);
                        ob.get(tmp, 0, bi.size);
                        if (f32) {
                            w.write(f32to16(tmp), 0, (tmp.length / 4) * 2);
                        } else {
                            w.write(tmp, 0, tmp.length);
                        }
                    }
                    dec.releaseOutputBuffer(oi, false);
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                }
            }
            ok = (w != null && w.bytes() > 0);
            if (!ok) err = "解出来是空的（这个文件的音轨可能不被系统支持）";
            /* 显式收尾：close() 现在会回填 WAV 头并 fsync，失败要算失败（安全 M4） */
            if (w != null && !w.close()) {
                err = w.error();
                ok = false;
            }
            w = null;
            return ok;
        } finally {
            if (w != null) {
                if (!w.close() && ok) {
                    err = w.error();
                    ok = false;
                }
            }
            if (dec != null) {
                try {
                    dec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    dec.release();
                } catch (Throwable ignored) {
                }
            }
            try {
                ex.release();
            } catch (Throwable ignored) {
            }
            /* 只删"本次新建的"半成品；用户上一次的成果（同名）不动它 */
            if (!ok && !existedBefore) {
                try {
                    if (out != null && out.isFile()) out.delete();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean isFloat(MediaFormat of) {
        try {
            if (!of.containsKey("pcm-encoding")) return false;
            return of.getInteger("pcm-encoding") == AudioFormat.ENCODING_PCM_FLOAT;
        } catch (Throwable t) {
            return false;
        }
    }

    private static byte[] f32to16(byte[] src) {
        int n = src.length / 4;
        byte[] dst = new byte[n * 2];
        ByteBuffer in = ByteBuffer.wrap(src).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer outb = ByteBuffer.wrap(dst).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < n; i++) {
            float v = in.getFloat();
            if (v > 1f) v = 1f;
            if (v < -1f) v = -1f;
            outb.putShort((short) (v * 32767f));
        }
        return dst;
    }
}
