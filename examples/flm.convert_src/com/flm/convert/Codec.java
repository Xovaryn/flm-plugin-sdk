package com.flm.convert;

import com.imageline.FLM.FlmPackRuntime;

import org.json.JSONObject;

import java.io.File;

/**
 * 引擎来自**前置插件** `flm.codec`（它自己带 ffmpeg，没有任何界面）。
 *
 * <p>协议：
 * <pre>
 *   engine.begin {in,out,fmt} → {ok,id}      立刻返回，后台转
 *   engine.poll  {id}         → {ok,state,size,err,ms}   state ∈ run/ok/err/cancel
 *   engine.cancel{id}         → {ok,cancel}
 *   engine.info  {}           → {ok,ready,why,formats}
 *   engine.selftest {fmt}     → {ok,size,ms,err}
 * </pre>
 * 为什么用"起任务 + 轮询"而不是一次阻塞调用：插件运行时一次调用有超时，
 * 长转换（几十分钟的视频）会把两边一起拖死；轮询让面板能拿到逐文件进度，也不占超时。
 *
 * <h3>★ 跨插件调用的两个坑（都是踩出来的）</h3>
 * <ol>
 *   <li><b>{@code callJson()} 的返回是包装层，不是插件回包。</b>
 *       <pre>{@code {"ok":true,"runtime":"dex","err":"","data":{…插件真正的回包…}}}</pre>
 *       2026-11-04 用户实测一整批文件全报「失败：没拿到任务 id」，就是因为直接在这个包装层上
 *       取 {@code id} —— 那个 {@code ok} 是包装层的（恒 true），{@code id} 永远拿不到。
 *       插件自己的回包在 {@code data}（或纯文本运行时的 {@code text}）里，见 {@link #call}。</li>
 *   <li><b>不能用 {@code FlmPackRuntime.call()} + {@code FlmPackRuntime.Reply}。</b>
 *       proguard 只 keep 了外层 {@code FlmPackRuntime}，内部类 {@code Reply} 在生产包里被 R8
 *       改名了（实测 {@code classes3.dex} 里只剩 {@code FlmPackRuntime} 和
 *       {@code FlmPackRuntime$a}）。插件一引用就是 {@code NoClassDefFoundError}。
 *       所以只能走 {@code callJson()} 这条**只碰外层类**的路。</li>
 * </ol>
 */
final class Codec implements Eng {

    static final String PID = "flm.codec";

    /** 单个文件最多等这么久（真卡死就报错，别让面板永远转圈）。 */
    private static final long CEIL_MS = 90L * 60L * 1000L;

    /**
     * 跨插件调用的**内层**超时上限。
     *
     * <p>宿主给一次 dex {@code handle()} 的默认预算只有 8000ms（{@code FlmPackDex.DEFAULT_TIMEOUT}），
     * 一超它就 {@code markWedged} —— 把我们这个包标成「停用」，还留一条僵尸线程。
     * 内层超时必须**明显小于**外层预算，留出装载 + 解析 + 回包的时间。
     * （{@code engine.begin}/{@code poll} 本来就不占超时：它们立刻返回，长转换靠轮询。）
     */
    private static final long IO_MS = 4000L;

    /** 最近一次跨插件调用失败的原因（static：`loaded()` / `statusDeep()` 也要用）。 */
    private static volatile String sLastErr = "";

    private String err = "";

    /** 前置插件装没装（便宜：只问运行时登记表，不触发装载）。 */
    static boolean installed() {
        try {
            return FlmPackRuntime.runtimeOf(PID) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 调前置插件，**剥掉包装层**，拿它自己的回包。
     *
     * @return 插件自己的 JSON；失败返回 null，原因在 {@link #sLastErr}
     */
    private static JSONObject call(String op, JSONObject args, long timeoutMs) {
        sLastErr = "";
        try {
            JSONObject w = FlmPackRuntime.callJson(PID, op,
                    args == null ? new JSONObject() : args, timeoutMs);
            if (w == null) {
                sLastErr = "flm.codec 没响应";
                return null;
            }
            JSONObject o = w.optJSONObject("data");
            if (o != null) return o;
            String e = w.optString("err", "");
            if (e.length() > 0) {
                sLastErr = "flm.codec：" + e;
                return null;
            }
            String txt = w.optString("text", "");
            if (txt.length() > 0) {
                try {
                    return new JSONObject(txt);
                } catch (Throwable t) {
                    sLastErr = "flm.codec 回包不是 JSON：" + txt;
                    return null;
                }
            }
            sLastErr = "flm.codec 回包是空的";
            return null;
        } catch (Throwable t) {
            sLastErr = "调 flm.codec 失败：" + t;
            return null;
        }
    }

    /** 引擎真就绪没有（会触发 codec 装载 ffmpeg，约 150–1500 ms）。 */
    static boolean loaded() {
        JSONObject o = call("engine.info", null, IO_MS);
        return o != null && o.optBoolean("ready");
    }

    /** 前置插件的引擎自检（它自己造 1 秒 440Hz 再转一遍）。给 {@code Main.selftest} 用。 */
    static JSONObject selftest(String fmt) {
        JSONObject a = new JSONObject();
        try {
            a.put("fmt", Fmt.norm(fmt));
        } catch (Throwable ignored) {
        }
        return call("engine.selftest", a, IO_MS);
    }

    /** 给 UI 的一句话（便宜：不触发装载）。 */
    static String why() {
        if (!installed()) return "缺少 flm.codec";
        if (sLastErr != null && sLastErr.length() > 0) return sLastErr;
        return "";
    }

    static String statusDeep() {
        if (!installed()) return "缺少 flm.codec";
        JSONObject o = call("engine.info", null, IO_MS);
        if (o == null) return "flm.codec 没响应：" + sLastErr;
        if (o.optBoolean("ready")) return "ffmpeg 就绪 · 6 种格式";
        return "引擎未就绪：" + o.optString("why", "未知原因");
    }

    @Override
    public boolean ok() {
        return installed();
    }

    @Override
    public boolean supports(String fmt) {
        /* 格式表是 codec 的静态事实；引擎真坏没坏由 engine.info / 自检 / 第一次转换暴露 */
        return installed() && Fmt.valid(fmt);
    }

    @Override
    public String label() {
        return "ffmpeg";
    }

    @Override
    public String err() {
        return err;
    }

    @Override
    public boolean convert(File in, File out, String fmt) {
        err = "";
        if (!installed()) {
            err = "缺少 flm.codec";
            return false;
        }
        int id;
        try {
            JSONObject a = new JSONObject();
            a.put("in", in.getAbsolutePath());
            a.put("out", out.getAbsolutePath());
            a.put("fmt", Fmt.norm(fmt));
            JSONObject r = call("engine.begin", a, 8000);
            if (r == null) {
                err = (sLastErr.length() > 0) ? sLastErr : "任务提交失败";
                return false;
            }
            if (!r.optBoolean("ok", true)) {
                err = r.optString("err", "任务提交失败");
                return false;
            }
            id = r.optInt("id", -1);
            if (id < 0) {
                err = "回包缺少任务 id：" + r;
                return false;
            }
        } catch (Throwable t) {
            err = "调 flm.codec 失败：" + t;
            return false;
        }

        long t0 = System.currentTimeMillis();
        JSONObject q = new JSONObject();
        while (true) {
            try {
                q.put("id", id);
                JSONObject p = call("engine.poll", q, 6000);
                if (p == null) {
                    err = (sLastErr.length() > 0) ? sLastErr : "轮询无响应";
                    return false;
                }
                String st = p.optString("state", "");
                if ("ok".equals(st)) {
                    if (out.isFile() && out.length() > 0) return true;
                    err = "返回成功，但输出文件为空";
                    return false;
                }
                if ("err".equals(st)) {
                    err = p.optString("err", "ffmpeg 失败");
                    return false;
                }
                if ("cancel".equals(st)) {
                    err = "已取消";
                    return false;
                }
            } catch (Throwable t) {
                err = "轮询失败：" + t;
                return false;
            }
            if (System.currentTimeMillis() - t0 > CEIL_MS) {
                err = "转码超时（90 分钟）";
                return false;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                err = "已中断";
                return false;
            }
        }
    }

    /** 让面板「停止」能传到 codec（当前这个文件转完就不再有下一个）。 */
    static void cancelAll() {
        /* v1 不逐个取消：面板停止后不再 begin 新任务即可；当前文件跑完自然结束。 */
    }
}
