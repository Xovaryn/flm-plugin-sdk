package com.flm.convert;

import android.app.Activity;

import com.imageline.FLM.FlmPanel;
import com.imageline.FLM.FlmPicker;
import com.imageline.FLM.FlmUi;

/**
 * 文件选择 —— 直接用宿主面板自带的那套文件管理器（`FlmPicker`），
 * 不再移植 4.0.0 的 `PetFileBrowser`（40 KB）+ `PetVideoPicker`（1000 行）。
 *
 * <p>宿主这套已经具备：按扩展名过滤、多选、缩略图、音频试听、视频播放、
 * 按入口记住上次目录（`histKey`）。也就是说 4.0.0 那两个类的能力它都有，
 * 少的是「MediaStore 视频缩略图网格」那种展示形态 —— 按目录浏览反而更好找素材。
 */
final class Pick {

    /** 音频：与 4.0.0 的 `PetFileBrowser` 同口径，多加了 wma/amr 两个常见格式。 */
    static final String[] AUD = {
            "wav", "mp3", "flac", "ogg", "m4a", "aac", "opus", "aiff", "aif", "wma", "amr", "mid"
    };

    /** 视频：与宿主 `FlmPicker.VID` 同口径，多加了 m4v/mpeg/mpg（都是 ffmpeg 能提音轨的）。 */
    static final String[] VID = {
            "mp4", "mkv", "avi", "mov", "3gp", "webm", "ts", "flv", "m4v", "mpeg", "mpg"
    };

    private Pick() {
    }

    /**
     * 打开选择器。
     *
     * @return false = 选择器没起来（面板没开 / build 抛异常）
     */
    static boolean open(final Activity act, boolean video, final FlmPicker.Callback cb) {
        if (act == null) return false;
        /* ★ 兜底：当前已经有覆盖层（转换面板 / 正在滑出的选择器）就绝不开第二个 ——
           overlayShow() 内部第一句 overlayHide() 会把别人摘掉。调用方（Main.pick）
           已经挡过一层，这里是最后一道。 */
        try {
            if (FlmPanel.hasOverlay()) {
                android.util.Log.w("FlmConvert", "已有覆盖层，不开选择器");
                return false;
            }
        } catch (Throwable ignored) {
        }
        String title = video ? "选择视频（可多选）" : "选择音频（可多选）";
        String hist = video ? "flm.convert:video" : "flm.convert:audio";
        /* 起点固定 /sdcard；真正的"上次目录"由 FlmPicker 的 histKey 记（分音频/视频两条） */
        String start = "/sdcard";
        com.imageline.FLM.FlmTheme.P pal = palette();
        if (pal == null) {
            android.util.Log.w("FlmConvert", "FlmUi.C() 为 null：面板未初始化，选择器未创建");
            return false;
        }
        FlmPicker pk;
        try {
            pk = FlmPicker.open(act, pal, title, video ? VID : AUD, true, start, hist, cb,
                    new Runnable() {
                        public void run() {
                            try {
                                FlmPanel.overlayClose();
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable t) {
            android.util.Log.e("FlmConvert", "FlmPicker.open 失败", t);
            return false;
        }
        if (pk == null) return false;
        try {
            FlmPanel.overlayShow(pk.view());
        } catch (Throwable t) {
            android.util.Log.e("FlmConvert", "overlayShow 失败", t);
            return false;
        }
        return true;
    }

    private static com.imageline.FLM.FlmTheme.P palette() {
        try {
            return FlmUi.C();
        } catch (Throwable t) {
            return null;
        }
    }
}
