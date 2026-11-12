package com.flm.codec;

/** JNI 中转层的 Java 侧（名字必须与 flmcodec.c 里的符号名一致）。 */
public final class Native {
    public static native int load(String absPath);
    public static native int ready();
    public static native int run(String[] argv);

    private Native() {
    }
}
