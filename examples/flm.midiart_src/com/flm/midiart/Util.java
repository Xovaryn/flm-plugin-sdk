package com.flm.midiart;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;

/** 小工具：读小文件、夹数值、清文件名、缩路径。 */
final class Util {

    private Util() {
    }

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** 读 UTF-8 文本（只给配置这种小文件用，超过 max 字节就截断）。 */
    static String readText(File f, int max) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() >= max) break;
            }
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /**
     * 文件名净化：把走不出文件系统的字符换掉。
     *
     * <p>艺术字是**用户输入的任意文本**，原版直接拿它当文件名（{@code new File(dir, text + ".mid")}）——
     * 输入 {@code a/b} 会落到子目录、{@code ..} 会跳出目录，Windows 系非法字符会让文件名变成问号。
     * 这里换成下划线并把长度收到 60（FUSE 单段上限 255 字节，中文一个字 3 字节）。
     */
    static String safeName(String raw, String fallback) {
        String s = raw == null ? "" : raw.trim();
        if (s.length() == 0) return fallback;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean bad = c == '/' || c == '\\' || c == ':' || c == '*' || c == '?'
                    || c == '"' || c == '<' || c == '>' || c == '|' || c == 0
                    || c < 0x20 || c == 0x7F;
            sb.append(bad ? '_' : c);
        }
        String out = sb.toString();
        /* "." / ".." 以及首尾的点都要挡住：以点开头的文件在系统文件管理里默认隐藏 */
        while (out.startsWith(".")) out = "_" + out.substring(1);
        while (out.endsWith(".")) out = out.substring(0, out.length() - 1);
        if (out.length() > 60) out = out.substring(0, 60);
        if (out.length() == 0) return fallback;
        return out;
    }

    /** 去掉 /storage/emulated/0 前缀，页面上短一点。 */
    static String shortPath(String p) {
        if (p == null) return "";
        String s = p;
        String pre = "/storage/emulated/0";
        if (s.startsWith(pre)) s = s.substring(pre.length());
        if (s.startsWith("/")) s = s.substring(1);
        return s;
    }

    /** 只留文件名。 */
    static String baseName(String p) {
        if (p == null) return "";
        int i = p.lastIndexOf('/');
        return i >= 0 ? p.substring(i + 1) : p;
    }

    /** 去掉扩展名。 */
    static String stripExt(String n) {
        if (n == null) return "";
        int d = n.lastIndexOf('.');
        return d > 0 ? n.substring(0, d) : n;
    }
}
