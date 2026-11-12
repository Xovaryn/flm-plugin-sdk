package com.flm.vocal;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;

/**
 * 前置插件 {@code flm.codec} 的调用端 —— 它自带 ffmpeg、没有界面，只对外开 {@code engine.*}。
 *
 * <h3>用途</h3>
 * 抠内嵌封面。我们自己会解 FLAC 的 PICTURE 块，但封面还可能藏在
 * ID3 前缀 / ogg 封装的 flac / m4a 的 covr 里 —— 这些让 ffmpeg 一条命令全解决：
 * <pre>ffmpeg -i SRC -map 0:v:0 -frames:v 1 -c:v mjpeg OUT.jpg</pre>
 *
 * <h3>为什么全程反射</h3>
 * 插件 dex 不许引用宿主类（{@code 工具/校验插件dex.py} 会拦），而且
 * {@code FlmPackRuntime$Reply} 在生产包里被 R8 改过名。这里只碰**外层类**的
 * {@code callJson(String,String,JSONObject,long)}（public static，flm.convert 也在用），
 * 用字符串 + 反射，改签名也只会退化成"没有这个能力"，不会连类加载都炸。
 *
 * <h3>回包是包装层</h3>
 * {@code callJson} 返回 {@code {ok,runtime,err,data|text}}，**插件真正的回包在 data（或 text）里**。
 * 直接在外层取字段会拿到恒为 true 的 ok 和空的 id —— flm.convert 在这上面踩过一次。
 */
final class Codec {

    static final String PID = "flm.codec";

    /** 内层超时：要明显小于宿主给一次 handle() 的 8000ms 预算，否则会把本包标成停用。 */
    private static final long IO_MS = 4000L;

    private static Method sCallJson;
    private static Method sRuntimeOf;
    private static boolean sLooked = false;

    private Codec() { }

    private static void look() {
        if (sLooked) return;
        sLooked = true;
        try {
            Class<?> c = Class.forName("com.imageline.FLM.FlmPackRuntime");
            try {
                sCallJson = c.getMethod("callJson", String.class, String.class, JSONObject.class, long.class);
            } catch (Throwable ignored) {
            }
            try {
                sRuntimeOf = c.getMethod("runtimeOf", String.class);
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    /** 前置插件在不在（只问运行时登记表，不触发装载）。 */
    static boolean installed() {
        look();
        if (sRuntimeOf == null) return false;
        try {
            return sRuntimeOf.invoke(null, PID) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 调前置插件，剥掉包装层拿它自己的回包；失败返回 null。 */
    static JSONObject call(String op, JSONObject args) {
        look();
        if (sCallJson == null) return null;
        try {
            Object w = sCallJson.invoke(null, PID, op,
                    args == null ? new JSONObject() : args, IO_MS);
            if (!(w instanceof JSONObject)) return null;
            JSONObject o = (JSONObject) w;
            Object data = o.opt("data");
            if (data instanceof JSONObject) return (JSONObject) data;
            String txt = o.optString("text", "");
            if (txt.length() > 0) {
                try {
                    return new JSONObject(txt);
                } catch (Throwable ignored) {
                }
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 同步跑一条 ffmpeg（argv[0] 由前置插件强制成 "ffmpeg"）。 */
    static boolean run(JSONArray argv) {
        JSONObject a = new JSONObject();
        try {
            a.put("argv", argv);
        } catch (Throwable ignored) {
        }
        JSONObject r = call("engine.run", a);
        return r != null && r.optBoolean("ok");
    }
}
