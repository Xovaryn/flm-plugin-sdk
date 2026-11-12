package com.flm.vocal;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;

/** 和宿主打交道只走反射（理由同 flm.netease：宿主 dex 过 R8，静态链接会被删掉）。 */
final class Host {

    private static final String PANEL = "com.imageline.FLM.FlmPanel";

    private static Context sCtx;
    private static String sFiles = "";
    private static String sExt = "";
    private static String sPack = "";

    private Host() { }

    static void attach(Context c, String ctxJson) {
        if (c != null) sCtx = c;
        try {
            JSONObject o = new JSONObject(ctxJson == null ? "{}" : ctxJson);
            sFiles = o.optString("filesDir", "");
            sExt = o.optString("extDir", "");
            sPack = o.optString("dir", "");
        } catch (Throwable ignored) {
        }
    }

    static Context ctx() {
        if (sCtx != null) return sCtx;
        Object a = call(method("act"), null);
        if (a instanceof Context) { sCtx = (Context) a; return sCtx; }
        return sCtx;
    }

    static String packDir() { return sPack == null ? "" : sPack; }

    static File filesDir() {
        if (sFiles != null && sFiles.length() > 0) return new File(sFiles);
        Context c = ctx();
        if (c != null) {
            try {
                File f = c.getFilesDir();
                if (f != null) { sFiles = f.getAbsolutePath(); return f; }
            } catch (Throwable ignored) {
            }
        }
        return new File("/data/data/com.imageline.FLM/files");
    }

    /** 临时文件目录：优先 cache（一定属于本 app，不会被历史 root 操作留下只读目录坑到）。 */
    static File cacheDir() {
        Context c = ctx();
        if (c != null) {
            try {
                File f = c.getCacheDir();
                if (f != null) {
                    File d = new File(f, "人声分离");
                    d.mkdirs();
                    return d;
                }
            } catch (Throwable ignored) {
            }
        }
        File d = new File(new File("/data/data/com.imageline.FLM/cache"), "人声分离");
        d.mkdirs();
        return d;
    }

    static File extDir() {
        if (sExt != null && sExt.length() > 0) return new File(sExt);
        Context c = ctx();
        if (c != null) {
            try {
                File f = c.getExternalFilesDir(null);
                if (f != null) { sExt = f.getAbsolutePath(); return f; }
            } catch (Throwable ignored) {
            }
        }
        return new File("/sdcard/Android/data/com.imageline.FLM/files");
    }

    /* ------------------------------------------------------------ 反射底座 */

    /* ★ 2026-11-12 审查修复：下载线程 + UI 线程会并发读写，HashMap 会丢条目（丢了就当"旧宿主"退回 A）。 */
    private static final java.util.Map<String, Object> CACHE = new ConcurrentHashMap<String, Object>();
    private static final Object NONE = new Object();

    private static Class<?> cls(String name) {
        String k = "c:" + name;
        Object v = CACHE.get(k);
        if (v == NONE) return null;
        if (v != null) return (Class<?>) v;
        Class<?> c;
        try { c = Class.forName(name); } catch (Throwable t) { c = null; }
        CACHE.put(k, c == null ? NONE : c);
        return c;
    }

    private static Method method(String name, Class<?>... ps) {
        StringBuilder k = new StringBuilder("m:").append(name).append('(');
        for (int i = 0; ps != null && i < ps.length; i++) {
            if (i > 0) k.append(',');
            k.append(ps[i] == null ? "?" : ps[i].getName());
        }
        String key = k.append(')').toString();
        Object v = CACHE.get(key);
        if (v == NONE) return null;
        if (v != null) return (Method) v;
        Method m = null;
        Class<?> c = cls(PANEL);
        if (c != null) {
            try { m = c.getMethod(name, ps == null ? new Class<?>[0] : ps); } catch (Throwable t) { m = null; }
        }
        CACHE.put(key, m == null ? NONE : m);
        return m;
    }

    private static Object call(Method m, Object target, Object... args) {
        if (m == null) return null;
        try { return m.invoke(target, args); } catch (Throwable t) { return null; }
    }

    /* ------------------------------------------------------------ 宿主素材接口 */

    /** 本插件的包 id（宿主用它核对你是不是官方包）。 */
    static final String PACK_ID = "flm.vocal";

    /**
     * 【A · 兼容保留】向宿主要一份素材的签名直链（宿主内部再去资产接口解析，300 秒有效）。
     *
     * <p>新代码不要再用这条：签名 URL 会落到插件里。改用 {@link #assetFetch(String)} +
     * {@link #assetProgress(String)} —— 宿主自己下、自己校验、自己缓存，插件只拿本地路径。
     *
     * @return 成功 {"ok":true,"url":...,"fileSizeBytes":...,"sha256":...,"ttlSeconds":...}；失败 {"ok":false,"err":...}
     */
    static JSONObject assetResolve(String key) {
        return hostAsset("assetResolve", key);
    }

    /**
     * 【B · 主口径】让宿主代下这份素材（已经有缓存就立刻返回 done）。**不阻塞**，下载在宿主后台线程。
     *
     * @return {"ok":true,"state":"done|running|idle","path":"…","percent":…} 或 {"ok":false,"err":…}
     */
    static JSONObject assetFetch(String key) {
        return hostAsset("assetFetch", key);
    }

    /** 【B】查代下进度（纯本地读，可频繁调）。state=done 时 path 就是可用的本地文件。 */
    static JSONObject assetProgress(String key) {
        return hostAsset("assetProgress", key);
    }

    /** 反射调宿主 {@code FlmPanel.<method>(String key, String packId)}，返回解析后的 JSON。 */
    private static JSONObject hostAsset(String m, String key) {
        Object o = call(method(m, String.class, String.class), null, key, PACK_ID);
        if (!(o instanceof String)) {
            try {
                JSONObject e = new JSONObject();
                e.put("ok", false);
                e.put("state", "error");
                e.put("err", "host_unavailable");
                e.put("msg", "宿主没有这个接口（旧版宿主）");
                return e;
            } catch (Throwable ignored) {
                return null;
            }
        }
        try {
            return new JSONObject((String) o);
        } catch (Throwable t) {
            return null;
        }
    }


    /* ------------------------------------------------------------ 覆盖层 + 面板锁 */

    /**
     * 把一块 View **绑到 FLM 的可见区**（宿主的 {@code FlmPanel.attachToFlm}）。
     *
     * <p>为什么必须走宿主：FLM 主界面是一块 GL 表面，自己 addView 会被那块表面盖住；
     * 而且用户拖宽度滑块 / 转屏 / 换 Activity 之后遮罩要跟着重排，这些只有宿主知道。
     *
     * <p>绑不上就**明确不贴**——宁可没有遮罩、导入照跑，也不能贴一块盖住面板又摘不掉的东西。
     */
    static boolean attachToFlm(View v) {
        if (v == null) return false;
        sweepStale(null);
        return Boolean.TRUE.equals(call(method("attachToFlm", View.class), null, v));
    }

    static void detachFromFlm(View v) {
        if (v == null) return;
        call(method("detachFromFlm", View.class), null, v);
    }

    /** 按 tag 把上一实例（插件被重载过）留下的遮罩清干净。 */
    static void sweepStale(View keep) {
        Object root = call(method("rootLayer"), null);
        if (!(root instanceof ViewGroup)) return;
        try {
            View stale = ((ViewGroup) root).findViewWithTag(Dim.TAG);
            if (stale != null && stale != keep) detachFromFlm(stale);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 锁面板：导入期间不允许缩放 / 换边 / 收放。
     *
     * <p>回读校验（{@code isPanelLocked}）：宿主要是没这个方法、或者以后被 R8 改名，
     * "锁失败"必须在这里露出来，否则就是静默失效。
     */
    static boolean lockPanel() {
        if (sLockedByMe) { call(method("setPanelLocked", boolean.class), null, Boolean.TRUE); return true; }
        call(method("setPanelLocked", boolean.class), null, Boolean.TRUE);
        sLockedByMe = Boolean.TRUE.equals(call(method("isPanelLocked"), null));
        return sLockedByMe;
    }

    static void unlockPanel() {
        if (!sLockedByMe) return;
        sLockedByMe = false;
        call(method("setPanelLocked", boolean.class), null, Boolean.FALSE);
    }

    private static boolean sLockedByMe = false;

    /** 面板当前档位的字体（"全部"档才有自定义字体，其余返回 null = 系统默认）。 */
    static android.graphics.Typeface typeface() {
        Object o = call(method("flmTypeface"), null);
        return (o instanceof android.graphics.Typeface) ? (android.graphics.Typeface) o : null;
    }

    /**
     * 拿当前插件页里某个 {@code id} 对应的 View（宿主的 {@code FlmPackUi.Built#ids}）。
     *
     * <p>为什么要这个口子：canvas 的波形当探条用时，手指上下动一下页面 ScrollView 就会把
     * 手势抢走（宿主没调 {@code requestDisallowInterceptTouchEvent}），拖到一半就断。
     * 插件只能拿到那块 View 才能替它把拦截关掉。
     *
     * <p>走反射是因为插件 dex **不许引用宿主类**（校验脚本会拦），而且
     * {@code sPackBuilt} 是私有静态字段 —— 拿不到就返回 null，调用方按"没有这个能力"处理。
     */
    static View packView(String id) {
        Class<?> c = cls(PANEL);
        if (c == null) return null;
        Object built = null;
        try {
            java.lang.reflect.Field f = c.getDeclaredField("sPackBuilt");
            f.setAccessible(true);
            built = f.get(null);
        } catch (Throwable t) {
            return null;
        }
        if (built == null) return null;
        try {
            java.lang.reflect.Field ids = built.getClass().getField("ids");
            Object o = ids.get(built);
            if (o instanceof java.util.Map) {
                Object v = ((java.util.Map<?, ?>) o).get(id);
                if (v instanceof View) return (View) v;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 退路：按类名在宿主视图树里找那块画布（{@code FlmPackUi$CanvasView}）。
     *
     * <p>为什么要有退路：主路径靠反射私有字段 {@code sPackBuilt}，万一以后宿主改名/换实现，
     * 拖动守卫就会静默失效 —— 而"用户拖到一半手势被抢"这种毛病最难自己发现。
     * 走 {@code rootLayer()}（公开静态）扫一遍树，代价几毫秒，只在主路径失手时才跑。
     */
    static View findCanvas() {
        Object root = call(method("rootLayer"), null);
        if (!(root instanceof ViewGroup)) return null;
        return scanCanvas((ViewGroup) root, 0);
    }

    private static View scanCanvas(ViewGroup g, int depth) {
        if (g == null || depth > 24) return null;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c == null) continue;
            String cn = c.getClass().getName();
            if (cn.endsWith("$CanvasView") && c.getHeight() > 0) return c;
            if (c instanceof ViewGroup) {
                View r = scanCanvas((ViewGroup) c, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    static android.app.Activity act() {
        Object o = call(method("act"), null);
        return (o instanceof android.app.Activity) ? (android.app.Activity) o : null;
    }
}
