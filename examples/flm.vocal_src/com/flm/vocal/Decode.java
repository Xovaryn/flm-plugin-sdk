package com.flm.vocal;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 任意音频 → 44.1k / 立体声 / 16-bit WAV（喂给 native 内核的唯一格式）。
 *
 * <p>为什么解码放在 Java 侧：FLM 自带 libffmpegjni 但只有 JNI 入口，插件里没有它的 Java 门面；
 * Android 自己的 MediaExtractor/MediaCodec 能覆盖 mp3/aac/flac/ogg/wav/m4a 这些常见格式，
 * 而 native 那边只认 WAV，边界清楚。
 */
final class Decode {

    static final int SR = 44100;

    /** @return 空串=成功，否则是可读的失败原因 */
    static String toWav(File src, File dst) {
        /* 已经是 44.1k / 立体声 / 16-bit 的 WAV：直接拷，不过解码器（也省一次转换） */
        if (src.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".wav") && alreadyOk(src)) {
            try {
                java.io.FileInputStream in = new java.io.FileInputStream(src);
                FileOutputStream out = new FileOutputStream(dst);
                byte[] b = new byte[64 * 1024];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
                in.close();
                out.close();
                return "";
            } catch (Throwable ignored) {
            }
        }
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(src.getAbsolutePath());
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; fmt = f; break; }
            }
            if (track < 0 || fmt == null) return "这个文件里没有音频轨";
            ex.selectTrack(track);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            int srcSr = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : SR;
            int srcCh = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;

            MediaCodec dec = MediaCodec.createDecoderByType(mime);
            dec.configure(fmt, null, null, 0);
            dec.start();

            // 先写占位头，最后回填长度
            FileOutputStream out = new FileOutputStream(dst);
            byte[] zero = new byte[44];
            out.write(zero);

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            ByteBuffer pcm = ByteBuffer.allocate(1 << 20).order(ByteOrder.LITTLE_ENDIAN);
            boolean eos = false;
            long totalFrames = 0;
            int wrote = 0;

            while (!eos) {
                int inIdx = dec.dequeueInputBuffer(10000);
                if (inIdx >= 0) {
                    ByteBuffer ib = dec.getInputBuffer(inIdx);
                    int n = ex.readSampleData(ib, 0);
                    if (n < 0) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eos = true;
                    } else {
                        dec.queueInputBuffer(inIdx, 0, n, ex.getSampleTime(), 0);
                        ex.advance();
                    }
                }
                int outIdx = dec.dequeueOutputBuffer(info, 10000);
                if (outIdx >= 0) {
                    ByteBuffer ob = dec.getOutputBuffer(outIdx);
                    if (info.size > 0 && ob != null) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        // 统一成 16-bit
                        short[] sh = new short[info.size / 2];
                        ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(sh);
                        byte[] bytes = stereo(fixRate(sh, srcSr, srcCh), srcCh);
                        out.write(bytes);
                        wrote += bytes.length;
                        totalFrames += bytes.length / 4;
                    }
                    dec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true;
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    srcCh = dec.getOutputFormat().getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                }
            }
            dec.stop();
            dec.release();
            ex.release();

            out.close();
            return writeHeader(dst, totalFrames);
        } catch (Throwable t) {
            try { ex.release(); } catch (Throwable ignored) { }
            /* 用户看到的是"为什么放不了"；原始异常写 logcat（tag=flm.vocal）给排查用。
               系统 MediaExtractor 对非音频文件就是一句 "Failed to instantiate extractor"，
               直接摊给用户等于没说。 */
            try { android.util.Log.w("flm.vocal", "decode fail: " + src + " · " + t); } catch (Throwable ignored) { }
            String why = String.valueOf(t.getMessage());
            String cn;
            if (why.indexOf("instantiate extractor") >= 0) cn = "这个文件不是音频，或者格式系统不认识";
            else if (t instanceof java.io.IOException) cn = "文件读不出来（可能损坏，或者正被别的 App 占着）";
            else if (t instanceof java.lang.OutOfMemoryError) cn = "文件太大，内存不够了";
            else cn = "系统解码器处理不了这个文件";
            return "读取失败 · " + cn;
        }
    }

    /** 读 RIFF 头判断：PCM / 16-bit / 立体声 / 44100。 */
    private static boolean alreadyOk(File f) {
        try {
            java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r");
            byte[] h = new byte[44];
            if (r.read(h) != 44) { r.close(); return false; }
            r.close();
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
            if (b.get(0) != 'R' || b.get(8) != 'W') return false;
            int fmt = b.getShort(20) & 0xffff;
            int ch = b.getShort(22) & 0xffff;
            int sr = b.getInt(24);
            int bits = b.getShort(34) & 0xffff;
            return fmt == 1 && ch == 2 && sr == SR && bits == 16;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 变调不变速的插值重采样（线性，够用；44.1k 与 48k 之间误差可忽略）。 */
    private static short[] fixRate(short[] in, int srcSr, int srcCh) {
        if (srcSr == SR || srcSr <= 0) return in;
        int nf = in.length / srcCh;
        int onf = (int) ((long) nf * SR / srcSr);
        short[] out = new short[onf * srcCh];
        double ratio = (double) srcSr / SR;
        for (int i = 0; i < onf; i++) {
            double sp = i * ratio;
            int i0 = (int) sp;
            int i1 = Math.min(i0 + 1, nf - 1);
            double fr = sp - i0;
            for (int c = 0; c < srcCh; c++) {
                double a = in[i0 * srcCh + c], b = in[i1 * srcCh + c];
                out[i * srcCh + c] = (short) (a * (1 - fr) + b * fr);
            }
        }
        return out;
    }

    /** 任意声道数 → 立体声交错 */
    private static byte[] stereo(short[] in, int ch) {
        int nf = ch > 0 ? in.length / ch : 0;
        ByteBuffer bb = ByteBuffer.allocate(nf * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < nf; i++) {
            short l, r;
            if (ch == 1) { l = r = in[i]; }
            else { l = in[i * ch]; r = in[i * ch + 1]; }
            bb.putShort(l);
            bb.putShort(r);
        }
        return bb.array();
    }

    private static String writeHeader(File f, long frames) {
        try {
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "rw");
            int data = (int) (frames * 4);
            ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            h.put("RIFF".getBytes("US-ASCII"));
            h.putInt(36 + data);
            h.put("WAVE".getBytes("US-ASCII"));
            h.put("fmt ".getBytes("US-ASCII"));
            h.putInt(16);
            h.putShort((short) 1);
            h.putShort((short) 2);
            h.putInt(SR);
            h.putInt(SR * 4);
            h.putShort((short) 4);
            h.putShort((short) 16);
            h.put("data".getBytes("US-ASCII"));
            h.putInt(data);
            raf.seek(0);
            raf.write(h.array());
            raf.close();
            return "";
        } catch (Throwable t) {
            return "临时文件写不进去，磁盘可能是满的";
        }
    }
}
