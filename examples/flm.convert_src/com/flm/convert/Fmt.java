package com.flm.convert;

import java.util.Locale;

/** 目标格式表 —— 与汉化版 4.0.0 的 `PetFileBrowser.FORMATS` 完全一致（AIFF 只在代码里，UI 不露）。 */
final class Fmt {

    static final String[] KEYS = {"mp3", "wav", "flac", "ogg", "opus", "m4a"};
    static final String[] NAMES = {"MP3", "WAV", "FLAC", "OGG", "OPUS", "M4A"};

    private Fmt() {
    }

    /** 4.0.0 的 UI 顺序：MP3 排第一，默认也是它。 */
    static String def() {
        return "mp3";
    }

    static boolean valid(String k) {
        if (k == null) return false;
        String s = k.trim().toLowerCase(Locale.US);
        for (int i = 0; i < KEYS.length; i++) {
            if (KEYS[i].equals(s)) return true;
        }
        return false;
    }

    static String norm(String k) {
        return valid(k) ? k.trim().toLowerCase(Locale.US) : def();
    }

    static String name(String k) {
        String s = norm(k);
        for (int i = 0; i < KEYS.length; i++) {
            if (KEYS[i].equals(s)) return NAMES[i];
        }
        return s.toUpperCase(Locale.US);
    }

    /** 系统框架（无 ffmpeg）能编码的只有 PCM/WAV —— 其余必须靠宿主引擎。 */
    static boolean needEngine(String k) {
        return !"wav".equals(norm(k));
    }

    /** 「MP3/WAV/…」这种给 note 用的一行串。 */
    static String allNames() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < NAMES.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(NAMES[i]);
        }
        return sb.toString();
    }
}
