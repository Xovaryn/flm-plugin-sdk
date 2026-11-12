package com.flm.vocal;

import android.media.MediaMetadataRetriever;
import org.json.JSONArray;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * 从音频文件里抠内嵌专辑图。
 *
 * <h3>为什么不能只靠 MediaMetadataRetriever</h3>
 * mp3 / m4a 上 {@code getEmbeddedPicture()} 很好用，但**FLAC 的
 * {@code METADATA_BLOCK_PICTURE} 在不少机型上拿不到**（用户实测：内嵌图的 flac 分离完没有缩略图）。
 * 所以这里先试系统接口，拿不到就自己按容器格式解析 —— 目前自己解 FLAC。
 *
 * <p>只读文件头，不整文件读入：FLAC 的 PICTURE 块可以有几 MB，读之前先看长度上限。
 */
final class Cover {

    /** PICTURE 块的体积上限：超过就当没有（正常封面 200KB～2MB）。 */
    private static final int MAX_PIC = 12 << 20;

    private Cover() { }

    /** 返回图片字节（jpg/png 原样），没有就 null。只走"不依赖别的插件"的两条路。 */
    static byte[] extract(String path) {
        byte[] b = viaRetriever(path);
        if (b != null && b.length > 0) return b;
        return byMagic(path);
    }

    /**
     * 终极大招：让前置插件 {@code flm.codec} 里的 ffmpeg 把封面抠成一张图。
     *
     * <p>为什么还需要它：前面两条路（系统接口 / 自己解 FLAC 的 PICTURE 块）覆盖不了
     * 带 ID3 前缀的 flac、ogg 封装的 flac、以及各种千奇百怪的 tag 写法。
     * ffmpeg 一条命令通吃，代价是要多一次跨插件调用（引擎首次装载约 150–1500ms）。
     *
     * @param out 目标文件（调用方保证目录已存在）
     * @return 真的写出了非空文件才 true
     */
    static boolean ffmpeg(String src, File out) {
        if (src == null || src.length() == 0 || out == null) return false;
        if (!Codec.installed()) return false;
        File dir = out.getParentFile();
        if (dir == null) return false;
        dir.mkdirs();
        /* ★ 先试 -c:v copy：纯重封装，不解码也不编码 —— 封面原字节直接落到文件里，
           既不依赖这台机器上编进了哪些编码器，也不会把 png 重新压成 jpg。
           实测：png 封面的 flac / m4a 都能 copy 出与原图逐字节相同的 1413 B。
           失败（比如那个容器根本没有图片流）再退回 mjpeg 重编码。 */
        String[][] codec = {
                {"-c:v", "copy"},
                {"-c:v", "mjpeg", "-q:v", "2"},
        };
        for (int i = 0; i < codec.length; i++) {
            File tmp = new File(dir, out.getName() + ".t" + i);
            if (tmp.exists()) tmp.delete();
            JSONArray argv = new JSONArray();
            try {
                argv.put("ffmpeg");
                argv.put("-y");
                argv.put("-nostdin");
                argv.put("-loglevel");
                argv.put("error");
                argv.put("-i");
                argv.put(src);
                argv.put("-map");
                argv.put("0:v:0");
                argv.put("-frames:v");
                argv.put("1");
                for (int k = 0; k < codec[i].length; k++) argv.put(codec[i][k]);
                argv.put("-f");
                argv.put("image2");
                argv.put(tmp.getAbsolutePath());
            } catch (Throwable t) {
                return false;
            }
            boolean ok = Codec.run(argv);
            if (ok && tmp.isFile() && tmp.length() > 0) {
                if (out.exists()) out.delete();
                if (tmp.renameTo(out)) return true;
            }
            if (tmp.exists()) tmp.delete();
        }
        return false;
    }

    private static byte[] viaRetriever(String path) {
        MediaMetadataRetriever r = null;
        try {
            r = new MediaMetadataRetriever();
            r.setDataSource(path);
            byte[] a = r.getEmbeddedPicture();
            return (a == null || a.length == 0) ? null : a;
        } catch (Throwable t) {
            return null;
        } finally {
            try {
                if (r != null) r.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 按文件头判断容器：只认 FLAC；其它交给系统接口（mp3/m4a 已经能行）。 */
    private static byte[] byMagic(String path) {
        RandomAccessFile f = null;
        try {
            File file = new File(path);
            if (!file.isFile() || file.length() < 16) return null;
            f = new RandomAccessFile(file, "r");
            byte[] h = new byte[4];
            f.readFully(h);
            if (h[0] == 'f' && h[1] == 'L' && h[2] == 'a' && h[3] == 'C') return flac(f);
        } catch (Throwable ignored) {
        } finally {
            try {
                if (f != null) f.close();
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * 走 FLAC 的 metadata 块链（紧跟在 "fLaC" 后面）：
     * 每块 = 1 字节头（最高位 last、低 7 位 type）+ 3 字节大端长度；type 6 = PICTURE。
     */
    private static byte[] flac(RandomAccessFile f) throws Exception {
        long p = 4L;
        for (int guard = 0; guard < 64; guard++) {
            f.seek(p);
            int b0 = f.read();
            if (b0 < 0) return null;
            boolean last = (b0 & 0x80) != 0;
            int type = b0 & 0x7F;
            int l1 = f.read(), l2 = f.read(), l3 = f.read();
            if (l1 < 0 || l2 < 0 || l3 < 0) return null;
            int len = (l1 << 16) | (l2 << 8) | l3;
            if (len < 0) return null;
            if (type == 6) {
                if (len > MAX_PIC) return null;
                byte[] blk = new byte[len];
                f.readFully(blk);
                return picture(blk);
            }
            p += 4L + len;
            if (last) return null;
        }
        return null;
    }

    /**
     * PICTURE 块：type(4) mimeLen(4) mime descLen(4) desc w(4) h(4) depth(4) colors(4) dataLen(4) data。
     * 全部大端；长度字段是**无符号**的，这里用 long 收，避免高位被当负数。
     */
    private static byte[] picture(byte[] b) {
        int[] at = {0};
        if (u32(b, at) < 0) return null;              /* 图片类型（3 = 正面封面），不用 */
        long mLen = u32(b, at);
        if (mLen < 0 || at[0] + mLen > b.length) return null;
        at[0] += (int) mLen;                           /* mime */
        long dLen = u32(b, at);
        if (dLen < 0 || at[0] + dLen > b.length) return null;
        at[0] += (int) dLen;                           /* description */
        for (int i = 0; i < 4; i++) {                  /* w h depth colors */
            if (u32(b, at) < 0) return null;
        }
        long dataLen = u32(b, at);
        if (dataLen <= 0 || at[0] + dataLen > b.length) return null;
        byte[] out = new byte[(int) dataLen];
        System.arraycopy(b, at[0], out, 0, (int) dataLen);
        return out;
    }

    private static long u32(byte[] b, int[] at) {
        int i = at[0];
        if (i < 0 || i + 4 > b.length) { at[0] = -1; return -1; }
        long v = ((long) (b[i] & 0xFF) << 24) | ((b[i + 1] & 0xFF) << 16)
                | ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF);
        at[0] = i + 4;
        return v;
    }
}
