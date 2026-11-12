package com.flm.convert;

/**
 * 引擎挑选：装了前置插件 flm.codec 就用它（6 格式全）。
 *
 * <p>★ 现状（2026-11-04 用户口径）：**没装前置时转换面板根本不打开**
 * （{@link Panel#show} 与 {@link Main#pick} 两处硬闸），所以 {@link Fw} 这条框架降级链
 * 现在只在"装了 flm.codec、但它的引擎起不来"的诊断路径上被读到，不参与真正的转换。
 * 留着它是为了不改动 {@link Codec} 之外的那条链（将来若要放开"没前置也能转 WAV"，
 * 把两处硬闸去掉即可，不用重写解码器）。
 */
final class Engines {

    private Engines() {
    }

    static Eng pick() {
        return Codec.installed() ? new Codec() : new Fw();
    }

    /** 给 UI 的一行引擎状态。**不触发 ffmpeg 装载**（页面渲染会调它）。 */
    static String status(Eng e) {
        if (e instanceof Codec) return "ffmpeg · 首次转换时加载";
        return "降级：仅 WAV";
    }

    /** 真查一次（`engine` op / 自检用，会触发 svm装载，别在页面渲染里调）。 */
    static String statusDeep() {
        return Codec.statusDeep();
    }
}
