package com.flm.splash;

import org.json.JSONObject;

/**
 * 「启动页工坊」—— 自定义 FLM 启动页的管理入口（导入 / 恢复默认）。
 *
 * <p>真正的启动页读取与渲染在宿主：启动页要在 hook / 插件加载之前就画出来，
 * 插件这时候还没起来。这个插件只提供管理页（预览框由宿主渲染 + 导入按钮 + 恢复默认）。
 *
 * <p>宿主类在父加载器里，直接反射调用 —— 宿主 API 更新了插件也不用重编。
 */
public final class Main {

    public void onLoad(String ctxJson) {
    }

    public void onUnload() {
    }

    /** 自定义启动页写法文档（GitHub 公开仓库）。 */
    private static final String DOC_URL = "https://github.com/Xovaryn/flm-splash";

    public String handle(String op, String argsJson) throws Exception {
        try {
            if ("import".equals(op)) return host("pickAndImport");
            if ("reset".equals(op)) return host("reset");
            if ("doc".equals(op)) return openDoc();
            if ("data".equals(op)) return "{}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"toast\":\"操作失败：" + brief(t) + "\"}";
        }
        return "{\"ok\":false,\"toast\":\"未知动作：" + op + "\"}";
    }

    /** 「查看自定义文档」：用系统默认浏览器打开仓库（不指定浏览器，ACTION_VIEW 交给系统）。 */
    private static String openDoc() {
        try {
            Class<?> fp = Class.forName("com.imageline.FLM.FlmPanel");
            final Object act = fp.getMethod("act").invoke(null);
            if (act == null) return "{\"ok\":false,\"toast\":\"面板没挂上\"}";
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                public void run() {
                    try {
                        android.content.Context ctx = (android.content.Context) act;
                        android.content.Intent i = new android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(DOC_URL));
                        i.addCategory(android.content.Intent.CATEGORY_BROWSABLE);
                        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        /* 用"系统默认浏览器"：拿一个普通 https 地址问系统默认浏览器是谁（这里是 Chrome），
                           再把仓库链接指定给它 —— 否则 github.com 的链接可能被 GitHub App 之类接走。 */
                        try {
                            android.content.Intent probe = new android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse("https://example.com/"));
                            probe.addCategory(android.content.Intent.CATEGORY_BROWSABLE);
                            android.content.pm.ResolveInfo ri = ctx.getPackageManager()
                                    .resolveActivity(probe, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
                            String pkg = (ri != null && ri.activityInfo != null)
                                    ? ri.activityInfo.packageName : null;
                            if (pkg != null && pkg.length() > 0) i.setPackage(pkg);
                        } catch (Throwable t) { }
                        ctx.startActivity(i);
                    } catch (Throwable t) { }
                }
            });
            return "{\"ok\":true}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"toast\":\"打不开浏览器：" + brief(t) + "\"}";
        }
    }

    private static String host(String method) throws Exception {
        Class<?> c = Class.forName("com.imageline.FLM.FlmSplashStore");
        Object r = c.getMethod(method).invoke(null);
        JSONObject o;
        if (r instanceof JSONObject) o = (JSONObject) r;
        else o = new JSONObject(r == null ? "{}" : String.valueOf(r));
        if (o.optString("toast", "").length() == 0) {
            String m = o.optString("msg", "");
            /* "请选择文件" 是打开选择器时的提示，弹个气泡没意义（选择器自己就是反馈） */
            if (m.length() > 0 && !"请选择文件".equals(m)) o.put("toast", m);
        }
        return o.toString();
    }

    private static String brief(Throwable t) {
        String s = String.valueOf(t);
        if (s.length() > 80) s = s.substring(0, 80);
        return s.replace('"', '\'').replace('\n', ' ');
    }
}
