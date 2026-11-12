package com.flm.midiart;

import android.content.Context;
import android.graphics.Typeface;

import java.io.File;

/**
 * 字体：默认字形 + 用户导入的 .ttf/.ttc/.otf。
 *
 * <p>默认字形取自 {@code assets/方正小标宋_GBK.TTF}（5.0.3 的包里自带这一个，
 * 也是原版 {@code PetMidiArtPanel.loadBuiltinFont()} 用的那一个）。读不到就退到系统
 * 衬线体（Android 的 serif 有完整的 CJK 回退，笔画形态比无衬线更接近小标宋），
 * 再退到粗体 —— **不抛**，字永远画得出来。
 *
 * <p>2026-11-05 用户口径：「艺术字插件，它与汉化的字体不挂钩，是独立的导入。」
 * 所以这里**只认两个来源**：APK 自带的那一个 + 插件自己目录里的那些。
 * 汉化那份（{@code files/汉化/字体/}）在代码里根本没有引用。
 */
final class Fonts {

    static final String BUILTIN_ASSET = "方正小标宋_GBK.TTF";
    /* ★ 2026-11-06（UI 审查 S3）：字体条上已经用 ✓ 标出当前项，名字里再写"默认"是
       第二次说同一件事；而且「默认 · 方正小标宋」在 46dp 高的横向条里会被压成省略。 */
    static final String BUILTIN_LABEL = "方正小标宋";

    private static Typeface sBuiltin;
    private static boolean sBuiltinTried;
    private static String sLoadedPath = "";
    private static Typeface sLoaded;

    private Fonts() {
    }

    /**
     * 插件包自带的默认字体：{@code <app files>/flm_packs/<id>/字体/方正小标宋_GBK.TTF}。
     *
     * <p>不硬编码包 id —— 宿主换目录 / 改 id 都还能找到：先试标准位置，
     * 再按 {@code flm_packs/&#42;/字体/} 扫一遍（只扫两层，包最多几十个，成本可忽略）。
     */
    static File packFont(Context c) {
        /* ① 宿主直接把包目录告诉我们了（api>=2）—— 最准，不用猜 id */
        try {
            String pd = Host.packDir();
            if (pd.length() > 0) {
                File f = new File(new File(pd, "字体"), BUILTIN_ASSET);
                if (f.isFile()) return f;
            }
        } catch (Throwable ignored) {
        }
        if (c == null) return null;
        try {
            File packs = new File(c.getFilesDir(), "flm_packs");
            File exact = new File(new File(packs, "flm.midiart"), "字体/" + BUILTIN_ASSET);
            if (exact.isFile()) return exact;
            File[] ds = packs.listFiles();
            if (ds != null) {
                for (int i = 0; i < ds.length; i++) {
                    File f = new File(new File(ds[i], "字体"), BUILTIN_ASSET);
                    if (f.isFile()) return f;
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "找包内字体失败", t);
        }
        return null;
    }

    /** 默认字形（懒加载 + 只解一次）。十几 MB 的 TTF 首次解析要几十毫秒，别反复调。 */
    static synchronized Typeface builtin(Context c) {
        if (sBuiltinTried) return sBuiltin;
        sBuiltinTried = true;
        /* ① 插件包自带（字体/方正小标宋_GBK.TTF）—— 这是唯一"归插件所有"的来源，
              2026-11-05 口径：核心资源必须在这个 7z 里，不许蹭宿主 APK 的 assets。 */
        File own = packFont(c);
        if (own != null) {
            try {
                sBuiltin = Typeface.createFromFile(own);
            } catch (Throwable t) {
                android.util.Log.w("FlmMidiArt", "包内字体解析失败：" + own, t);
            }
        }
        /* ② 老包 / 手工装的目录里没有：退宿主 assets（仅兜底，不再当作正式来源） */
        if (sBuiltin == null) {
            try {
                if (c != null) sBuiltin = Typeface.createFromAsset(c.getAssets(), BUILTIN_ASSET);
            } catch (Throwable t) {
                android.util.Log.w("FlmMidiArt", "assets 里也没有 " + BUILTIN_ASSET, t);
            }
        }
        if (sBuiltin == null) {
            try {
                sBuiltin = Typeface.create("serif", Typeface.BOLD);
            } catch (Throwable ignored) {
            }
        }
        if (sBuiltin == null) sBuiltin = Typeface.DEFAULT_BOLD;
        return sBuiltin;
    }

    /**
     * 按设置取字体：{@code path} 为空 → 默认；否则从文件加载。
     * 文件读不了（被删了 / 不是字体）就退回默认，不抛 ——
     * 用户不该因为选错过一次字体就再也生成不了。
     */
    static synchronized Typeface of(Context c, String path) {
        if (path == null || path.length() == 0) return builtin(c);
        if (path.equals(sLoadedPath) && sLoaded != null) return sLoaded;
        try {
            Typeface tf = Typeface.createFromFile(path);
            if (tf != null) {
                sLoaded = tf;
                sLoadedPath = path;
                return tf;
            }
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "字体加载失败：" + path, t);
        }
        sLoaded = null;
        sLoadedPath = "";
        return builtin(c);
    }

    /** 页面上显示的名字。 */
    static String label(String path) {
        if (path == null || path.length() == 0) return BUILTIN_LABEL;
        return Util.baseName(path);
    }

    /** 自定义字体是否真的还在（设置里存的是绝对路径，用户随时可能删掉）。 */
    static boolean usable(String path) {
        if (path == null || path.length() == 0) return true;
        try {
            return new java.io.File(path).isFile();
        } catch (Throwable t) {
            return false;
        }
    }
}
