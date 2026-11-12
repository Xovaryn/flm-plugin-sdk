package com.flm.midiart;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 插件自己的设置（落在 {@code ctx.dataDir/settings.json}，升级插件不丢）。
 *
 * <p>原版这些值是 {@code PetMidiArtPanel} 里的一组静态字段（刷新一次页面就忘），
 * 现在落盘 —— 用户调好的透明度/音高跨度/字体不用每次重调。
 * 字段语义与原版一一对应：{@code sAlpha} → {@link #alpha}，{@code sSpan} → {@link #span}，
 * {@code sFontPath} → {@link #fontPath}（{@code null} = 内置方正小标宋）。
 */
final class Store {

    /**
     * 力度上限 0~100（0=不压上限，100=把最响的音符也压到 10）。
     *
     * <p>★ 2026-11-06（UI 审查 M8/S7）：原版默认 20，但对实心笔画来说每一列的 alpha
     * 本来就是 100，{@code max(100,20)} 仍是 100 → 力度恒为 10，整幅艺术字几乎没声。
     * 用户第一次生成、拖进工程、听不到，会直接判断"插件坏了"。所以默认改成 0：
     * 先让用户听到原始力度分布，再自己决定要不要压。
     */
    int alpha = 0;
    /**
     * 音域（半音），12~116；noteLow 固定 12。
     *
     * <p>★ 原版默认 116 = 9.7 个八度。FLM 里多数采样音色只覆盖 3~5 个八度，落在范围外的
     * 音符不发声，用户会以为"图案少了一半"；而 span 只决定图案占多高、不决定清晰度，
     * 大跨度没有收益。默认 48（4 个八度）是绝大多数钢琴/合成器都能发全的范围。
     */
    int span = 48;
    /** 自定义字体绝对路径；null / 空 = 用 APK 内置的方正小标宋。 */
    String fontPath = "";
    /** 上一次输入的艺术字（回填输入框）。 */
    String lastText = "";
    /** 上一次选的艺术画路径（可能已失效，用前要判存在）。 */
    String lastImg = "";

    private File file;

    static Store load(File dataDir) {
        Store s = new Store();
        if (dataDir == null) return s;
        s.file = new File(dataDir, "settings.json");
        try {
            if (!s.file.isFile()) return s;
            JSONObject o = new JSONObject(Util.readText(s.file, 65536));
            s.alpha = Util.clamp(o.optInt("alpha", 20), 0, 100);
            s.span = Util.clamp(o.optInt("span", 116), 12, 116);
            s.fontPath = o.optString("fontPath", "");
            s.lastText = o.optString("lastText", "");
            s.lastImg = o.optString("lastImg", "");
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "settings.json 读失败，用默认值", t);
        }
        return s;
    }

    void save() {
        if (file == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("alpha", alpha);
            o.put("span", span);
            o.put("fontPath", fontPath == null ? "" : fontPath);
            o.put("lastText", lastText == null ? "" : lastText);
            o.put("lastImg", lastImg == null ? "" : lastImg);
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            FileOutputStream fos = new FileOutputStream(file);
            fos.write(o.toString().getBytes("UTF-8"));
            fos.close();
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "settings.json 写失败", t);
        }
    }
}
