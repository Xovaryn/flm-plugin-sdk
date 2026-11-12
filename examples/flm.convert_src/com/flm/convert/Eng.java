package com.flm.convert;

import java.io.File;

/**
 * 转码引擎抽象。
 *
 * <p>两个实现：
 * <ul>
 *   <li>{@link Codec} —— 前置插件 `flm.codec` 里的 ffmpeg。6 种格式全支持。</li>
 *   <li>{@link Fw} —— Android 框架解码（MediaExtractor + MediaCodec）。只能出 WAV。</li>
 * </ul>
 * 有引擎用引擎，没引擎自动降级 —— 这样同一个插件包在**没装前置插件**的机器上也照样能用。
 */
interface Eng {

    /** 引擎就绪没有。 */
    boolean ok();

    /** 这个格式能不能出。 */
    boolean supports(String fmt);

    /** 同步转一个文件；成功 = 输出文件非空。 */
    boolean convert(File in, File out, String fmt);

    /** 最近一次失败原因。 */
    String err();

    /** 给用户看的一行说明。 */
    String label();
}
