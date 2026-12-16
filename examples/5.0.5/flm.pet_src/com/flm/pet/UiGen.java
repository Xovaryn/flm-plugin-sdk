package com.flm.pet;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

/**
 * 生成插件自己的页面描述（`ui/main.json`）。
 *
 * <h3>为什么要在运行时生成，而不是在包里写死</h3>
 * 一个桌宠包有几套动画是**压缩包决定的**（2~8 套不定），而页面 JSON 里的节点数是死的。
 * 「动画」那一排胶囊必须按当前包的套数现算。
 *
 * <p>★ 这件事**必须在插件这边做，不能要求宿主配合**（用户定的调子：软件里不改任何东西，
 * 全靠加载压缩包插件完成功能）。好在插件包里的 `ui/` 目录本来就不参与签名
 * （见 `工具/签名插件.py` 的 `SKIP_PREFIXES`），就是留给插件自己写的。
 *
 * <h3>怎么做的</h3>
 * 包里带一份 `ui/main.tpl.json`（模板，**不**在 `manifest.ui` 里声明，所以面板不会把它当页面读），
 * 里面有一个 `__CLIPS__` 占位符。插件按当前包把占位符换成真正的胶囊节点，写到 `ui/main.json`。
 *
 * <p>只在"套数变了"或者"当前包变了"时才重写文件 —— 每次 boot 都写盘既没必要，
 * 也会让面板的 mtime 检查白刷新一次。
 */
final class UiGen {

    private UiGen() { }

    /** 上次生成的"包 id + 套数"，用来判断要不要重写。 */
    private static String sLast = "";

    /**
     * 按当前桌宠包重新生成 `ui/main.json`。
     *
     * <p>失败一律静默：生成不出来就用包里原有的那份（只是没有动画选择条），
     * 其他控件照样能用 —— 不能因为一个可选的 UI 增强把整个面板搞挂。
     */
    static void ensure(Store store, PetPack p) {
        if (store == null) return;
        try {
            File tpl = new File(store.packDir, "ui/main.tpl.json");
            File out = new File(store.packDir, "ui/main.json");
            String t = Store.readText(tpl, 65536);
            if (t == null || t.indexOf("__CLIPS__") < 0) return;

            String id = p == null ? "" : p.id;
            int n = p == null ? 0 : p.clips.length;
            String sig = id + "#" + n;
            if (sig.equals(sLast) && out.isFile()) return;

            /* 拼胶囊节点。用**写死的字面量**（不带模板），这样连宿主的模板插值都不依赖，
               老版本宿主也能正确渲染。 */
            String chips;
            if (n <= 1) {
                chips = "{ \"type\": \"label\", \"text\": \"\" }";
            } else {
                StringBuilder sb = new StringBuilder(200);
                sb.append("{ \"type\": \"chips\", \"items\": [");
                for (int i = 0; i < n; i++) {
                    PetPack.Clip c = p.clips[i];
                    if (i > 0) sb.append(", ");
                    sb.append("[\"").append(js(c.id)).append("\",\"")
                      .append(js(c.name == null || c.name.length() == 0 ? c.id : c.name)).append("\"]");
                }
                sb.append("], \"value\": \"{clipNow}\", \"action\": \"pet.useClip\", \"top\": 4 }");
                chips = sb.toString();
            }
            String page = t.replace("__CLIPS__", chips);
            /* 写完自检一次：拼坏了就宁可不写（保留包里的原版页面）。 */
            new JSONObject(page);
            if (!Store.writeText(out, page)) return;
            sLast = sig;
            android.util.Log.i(Store.TAG, "页面已生成：动画 " + n + " 套");
        } catch (Throwable t) {
            android.util.Log.w(Store.TAG, "生成页面失败（保留包内原版）", t);
        }
    }

    /** JSON 字符串转义（名字里有引号/反斜杠/换行也不会把页面拼坏）。 */
    private static String js(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length() && sb.length() < 120; i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else if (c < 0x20) sb.append(' ');
            else sb.append(c);
        }
        return sb.toString();
    }
}
