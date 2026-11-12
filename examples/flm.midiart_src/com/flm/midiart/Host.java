package com.flm.midiart;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Toast;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * 唯一一处和宿主打交道的地方 —— 而且**全部走反射，编译期不 import 任何 com.imageline.FLM.***。
 *
 * <h3>为什么必须这样（真机事故，2026-11-05 21:38）</h3>
 * 宿主是插件 dex 的父加载器，插件里写 {@code FlmPanel.softReloadKeepSub()} 会编译成一条
 * 静态链接，运行时按**名字**去找。而宿主的发布 dex 过了 R8：只被自己内部调用的小方法会被
 * **内联进调用点并从 dex 里删掉**。于是宿主的类还在、方法没了，插件那一行当场
 * {@code NoSuchMethodError}，整个 FLM 闪退：
 *
 * <pre>
 * java.lang.NoSuchMethodError: No static method softReloadKeepSub()V
 *         in class Lcom/imageline/FLM/FlmPanel;
 *     at com.flm.midiart.Main$3$1$1$1.run(Main.java:415)
 * </pre>
 *
 * 实测同一个包里 {@code softReloadKeepSub} 和 {@code softReload} **两个名字都不在**
 * 字符串池里（都被内联掉了），而 {@code overlayShow / overlayClose / hasOverlay} 还在。
 * 也就是说"哪个方法明年还在"是不可预测的 —— 只有反射能兜住：调不到就抛异常、被这里吞掉、
 * 退回本插件自己的实现，而不是杀进程。
 *
 * <h3>插件包里有什么、宿主给了什么</h3>
 * 渲染（{@link Grid}）、SMF 拼装（{@link Gen}）、字体扫描（{@link FontScan}）、字体加载
 * （{@link Fonts}）、设置持久化（{@link Store}）全在这个包里，一行都不依赖宿主。
 * 宿主只提供三件"环境性"的东西，而且都是可选：
 * <ol>
 *   <li>{@linkplain #ctx() 一个 Context} —— 只为了 {@code getAssets()} 和 {@code getExternalFilesDir()}；</li>
 *   <li>{@linkplain #toast(String) 气泡} —— 没有就自己用系统 Toast；</li>
 * </ol>
 * 页面刷新不在这里：那必须走动作回包的 {@code {"reload":"soft"}}（宿主自己处理），
 * 插件主动调刷新接口是上一版闪退的直接原因，已经彻底不用了。
 */
final class Host {

    private static final String PANEL = "com.imageline.FLM.FlmPanel";
    private static final String UI = "com.imageline.FLM.FlmUi";

    /** 查找结果缓存：`None` 表示"查过、没有"，宿主换了也不会反复 Class.forName。 */
    private static final HashMap<String, Object> CACHE = new HashMap<String, Object>();
    private static final Object NONE = new Object();

    /** 宿主的 {@code attach(Context, ctxJson)} 交来的东西（api>=2）。老宿主这些全是空。 */
    private static Context sInjected;
    private static String sPackDir = "";
    private static String sExtDir = "";

    /** 宿主注入入口（{@code Main.attach} 调）。三者都可能是空 —— 那就走老路（反射兜底）。 */
    static void bind(Context c, String packDir, String extDir) {
        if (c != null) sInjected = c;
        if (packDir != null && packDir.length() > 0) sPackDir = packDir;
        if (extDir != null && extDir.length() > 0) sExtDir = extDir;
    }

    /** 当前挂着的遮罩 View，{@link #overlayCloseFull} 自己摘。 */
    private static View sFullHost;

    private static Context sApp;
    private static boolean sAppTried;
    private static Toast sToast;

    private Host() {
    }

    /* ------------------------------------------------------------ 反射底座 */

    private static Class<?> cls(String name) {
        String k = "c:" + name;
        Object v = CACHE.get(k);
        if (v == NONE) return null;
        if (v != null) return (Class<?>) v;
        Class<?> c;
        try {
            c = Class.forName(name);
        } catch (Throwable t) {
            c = null;
        }
        CACHE.put(k, c == null ? NONE : c);
        return c;
    }

    /**
     * 按名字 + 参数类型找 public 方法。{@code ps} 为 null 表示"无参"。
     * 找不到返回 null（缓存住这个 null，避免每次调用都走一遍异常路径）。
     */
    private static Method method(String clsName, String name, Class<?>... ps) {
        StringBuilder k = new StringBuilder("m:").append(clsName).append('#').append(name).append('(');
        if (ps != null) {
            for (int i = 0; i < ps.length; i++) {
                if (i > 0) k.append(',');
                Class<?> p = ps[i];
                k.append(p == null ? "?" : p.getName());
            }
        }
        String key = k.append(')').toString();
        Object v = CACHE.get(key);
        if (v == NONE) return null;
        if (v != null) return (Method) v;
        Method m = null;
        Class<?> c = cls(clsName);
        if (c != null) {
            try {
                m = c.getMethod(name, ps == null ? new Class<?>[0] : ps);
            } catch (Throwable t) {
                m = null;
            }
        }
        CACHE.put(key, m == null ? NONE : m);
        return m;
    }

    /** 调一次；异常一律吞掉（宿主内部的行为不该能把插件带崩）。 */
    private static Object call(Method m, Object target, Object... args) {
        if (m == null) return null;
        try {
            return m.invoke(target, args);
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "宿主调用失败：" + m.getName() + " → " + t);
            return null;
        }
    }

    /** 同 {@link #call}，但只关心"调没调成功"（void 方法用）。 */
    private static boolean callOk(Method m, Object target, Object... args) {
        if (m == null) return false;
        try {
            m.invoke(target, args);
            return true;
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "宿主调用失败：" + m.getName() + " → " + t);
            return false;
        }
    }

    /* ------------------------------------------------------------ 环境 */

    /** 宿主的 Activity（{@code FlmPanel.act()} 是它自己代码在调的，稳定）。拿不到返回 null。 */
    static Activity act() {
        Object o = call(method(PANEL, "act"), null);
        return (o instanceof Activity) ? (Activity) o : null;
    }

    /**
     * 一个能用的 Context：优先 Activity，其次进程级 Application。
     * Application 那条路走的是 {@code ActivityThread.currentApplication()}（隐藏 API），
     * 新系统上可能被拦 —— 拦了就返回 null，调用方各自降级。
     */
    static Context ctx() {
        if (sInjected != null) return sInjected;
        Activity a = act();
        if (a != null) return a;
        if (!sAppTried) {
            sAppTried = true;
            try {
                Object o = call(method("android.app.ActivityThread", "currentApplication"), null);
                if (o instanceof Context) sApp = (Context) o;
            } catch (Throwable t) {
                sApp = null;
            }
        }
        return sApp;
    }

    /** {@code <外部 files 目录>/sub}（不存在就建）。艺术字/画/字体的落点都在这里。 */
    /** 插件自己的包目录（宿主 {@code attach/onLoad} 给的；老宿主返回空串）。 */
    static String packDir() {
        return sPackDir;
    }

    static File extDir(String sub) {
        if (sExtDir.length() > 0) {
            File d = new File(sExtDir, sub);
            if (!d.isDirectory()) d.mkdirs();
            return d;
        }
        Context c = ctx();
        if (c == null) return null;
        try {
            File base = c.getExternalFilesDir(null);
            if (base == null) return null;
            File d = new File(base, sub);
            if (!d.isDirectory()) d.mkdirs();
            return d;
        } catch (Throwable t) {
            return null;
        }
    }

    /* ------------------------------------------------------------ 气泡 */

    /**
     * 宿主的气泡；宿主没有就用系统 Toast（Application context 够用，不需要 Activity）。
     *
     * <p>★ 必须先回主线程：宿主的 {@code FlmPanel.toast()} 里会碰 View（{@code fxLayer()}），
     * 从生成线程 / 拷字体线程直接调它等于跨线程动 UI。所以这里第一件事是判线程。
     */
    static void toast(final String s) {
        if (s == null || s.length() == 0) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            try {
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    public void run() {
                        toast(s);
                    }
                });
            } catch (Throwable ignored) {
            }
            return;
        }
        if (sInjected == null && callOk(method(PANEL, "toast", String.class), null, s)) return;
        try {
            Context c = ctx();
            if (c == null) return;
            if (sToast != null) sToast.cancel();
            sToast = Toast.makeText(c, s, Toast.LENGTH_SHORT);
            sToast.show();
        } catch (Throwable ignored) {
        }
    }

    /* ------------------------------------------------------------ 覆盖层 + 文件管理器 */

    /**
     * 把一张 View **铺满整块屏幕**（压住 FLM 的 GL 表面）。
     *
     * <p>为什么必须用宿主的 {@code overlayShowFull}：FLM 主界面是一块 GL 表面，普通 View
     * 加进 decorView 会被那块表面盖掉 —— 只有宿主自己的整屏层才知道怎么排到它上面
     * （{@code FlmPanel} 注释里把这件事写得很明白：面板内的覆盖层只盖面板那块区域，
     * 整屏层挂在 {@code sRoot} 上）。
     *
     * <p>{@code withAnim=false}：入场动画插件自己播（用户口径「弹窗动画我们自己来做」），
     * 宿主那套 {@code animate()} 会在我们同时写音符的时候抢帧。
     *
     * <p>全程反射，编译期不链接任何 {@code com.imageline.FLM.*} —— 理由见类注释：
     * 宿主 dex 过了 R8，同名方法明年不一定还在。
     *
     * @return 铺上了返回 true；宿主没有这个方法 / 返回空，返回 false（调用方降级成只有气泡）
     */
    /** 遮罩 View 的 tag：插件被重载后 {@link #sFullHost} 会丢，靠它把旧遮罩捡回来。 */
    static final String TAG_CURTAIN = "flm_midiart_curtain";

    /** 锁是不是**本实例**上的。onUnload 是延迟 post 出去的，不能让它解掉下一个实例的锁。 */
    private static boolean sLockedByMe = false;

    /**
     * 把遮罩**绑定到 FLM 的可见区**（宿主的 {@code attachToFlm}：挂上去 + 之后自动跟随重排）。
     *
     * <p>★ 不再自己算矩形。宿主的 {@code flmVisibleRect()} 只能给**快照** ——
     * 用户拖宽度滑块、转屏、整体缩放重建壳、换 Activity，任何一件事发生后快照就错了，
     * 遮罩会留在原地（以前就是靠"锁住面板"去堵这个洞）。绑定之后这些都由宿主
     * 的 layout 监听自动跟上。
     *
     * <p>挂失败了就**明确不贴**：宁可没有遮罩、导入照跑，也不能贴一块盖住面板、
     * 又解不掉的东西 —— 那会把用户锁死在里面。
     */
    static boolean attachToFlm(View v) {
        if (v == null) return false;
        /* 插件可能被重载过：先把上一实例留下的遮罩捡掉，不然会叠两层 */
        sweepStale(null);
        try { v.setTag(TAG_CURTAIN); } catch (Throwable ignored) { }
        Object ok = call(method(PANEL, "attachToFlm", View.class), null, v);
        if (Boolean.TRUE.equals(ok)) {
            sFullHost = v;
            return true;
        }
        android.util.Log.w("FlmMidiArt", "宿主没有 attachToFlm（版本太旧），不贴遮罩");
        return false;
    }

    /**
     * 面板当前生效的字体（只有"全部"档才有自定义字体，其余档宿主返回 null = 用默认）。
     *
     * <p>三态规则（扩容/界面/全部）只该有 {@code FlmUi.panelTypeface()} 那一份实现，
     * 插件不要自己去读 state.json —— 那正是宿主上一版踩过的坑。
     */
    static android.graphics.Typeface typeface() {
        Object o = call(method(PANEL, "flmTypeface"), null);
        return (o instanceof android.graphics.Typeface) ? (android.graphics.Typeface) o : null;
    }

    /** FLM 可见区此刻是否已经是终态（动画没跑完时宿主自己会说"还不是"）。 */
    static boolean flmRectStable() {
        Object r = call(method(PANEL, "flmRectStable"), null);
        return Boolean.TRUE.equals(r);
    }

    /** 锁面板的三个动作。返回 false 表示宿主没这个能力（旧版本）—— 调用方可以继续，只是锁不住。 */
    static boolean lockPanel() {
        if (sLockedByMe) return true;
        callOk(method(PANEL, "setPanelLocked", boolean.class), null, Boolean.TRUE);
        /* 回读校验：调不到 / 被 R8 改名 / 宿主版本旧，都会在这里露出来。
           不回读的话"锁失败"是静默的，遮罩就会被换边甩到半个屏幕上。 */
        sLockedByMe = Boolean.TRUE.equals(call(method(PANEL, "isPanelLocked"), null));
        if (!sLockedByMe) android.util.Log.w("FlmMidiArt", "面板锁没上（宿主不支持或者方法被改名）");
        return sLockedByMe;
    }

    static void unlockPanel() {
        if (!sLockedByMe) return;          /* 只解自己上的 */
        sLockedByMe = false;
        callOk(method(PANEL, "setPanelLocked", boolean.class), null, Boolean.FALSE);
    }

    /**
     * 收掉遮罩。
     *
     * <p>三条约束：
     * <ol>
     *   <li>先解绑再 removeView —— 宿主的 {@code detachFromFlm} 会把它从"跟随重排"名单里摘掉，
     *       否则那块 View 会一直被宿主拿着（虽然 parent 为 null 时宿主也会自清）。</li>
     *   <li>{@code sFullHost} 可能是 null（插件被重载过），这时按 **tag** 把旧遮罩扫出来。</li>
     *   <li><b>不调宿主的 {@code overlayCloseFull()}</b>：那个名字不在 R8 白名单里，
     *       dex 里根本没有（计数 0）。以前那行兜底是死代码；哪天有人把它补进白名单，
     *       它就会去关别人的整屏层（公告板挂的是同一个 TAG_FULL）。</li>
     * </ol>
     */
    static void overlayCloseFull() {
        View h = sFullHost;
        sFullHost = null;
        if (h != null) {
            detachOne(h);
        } else {
            sweepStale(null);
        }
    }

    /** 按 tag 把残留遮罩收干净（可指定"跳过这一块"）。 */
    static void sweepStale(View keep) {
        Object root = call(method(PANEL, "rootLayer"), null);
        if (!(root instanceof android.view.ViewGroup)) return;
        try {
            View stale = ((android.view.ViewGroup) root).findViewWithTag(TAG_CURTAIN);
            if (stale != null && stale != keep) {
                android.util.Log.w("FlmMidiArt", "捡到上一实例残留的遮罩，收掉");
                detachOne(stale);
            }
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "扫残留遮罩失败：" + t);
        }
    }

    private static void detachOne(View v) {
        callOk(method(PANEL, "detachFromFlm", View.class), null, v);
        try {
            android.view.ViewParent p = v.getParent();
            if (p instanceof android.view.ViewGroup) ((android.view.ViewGroup) p).removeView(v);
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "摘遮罩失败：" + t);
        }
    }

    /**
     * 读面板当前主题里的一个颜色字段（{@code FlmTheme.P} 的 public int：accent / cardBg / text …）。
     * 拿不到就返回 {@code def} —— 配色不一致总比没有配色好。
     */
    static int uiColor(String field, int def) {
        Object pal = call(method(UI, "C"), null);
        if (pal == null) return def;
        try {
            java.lang.reflect.Field f = pal.getClass().getField(field);
            Object v = f.get(pal);
            if (v instanceof Integer) return ((Integer) v).intValue();
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "读主题色失败：" + field + " → " + t);
        }
        return def;
    }

}
