package com.flm.vocal;

import com.imageline.FLM.FlmPanel;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 离线桩测试：验证插件侧「宿主代下（B）」的消费逻辑。
 *
 * <p>为什么要在设备上单独跑一遍：这部分逻辑（轮询、超时、复核字节数/sha、旧宿主兜底）
 * 平时只有点 FLM 里的按钮才会走到，靠人眼看界面没法确认每个失败分支。这里用
 * {@link FlmPanel} 测试桩把宿主的每种返回都喂一遍，跑的是**插件自己的真代码**。
 *
 * <p>用法（设备上，每个场景一个进程，避免静态缓存串味）：
 * <pre>dalvikvm -cp test.dex com.flm.vocal.TestModelsB &lt;场景号&gt;</pre>
 */
public final class TestModelsB {

    private static final String REAL = "/storage/emulated/0/Download/人声分离模型/umxhq_vocals.onnx";
    private static final long BYTES = 35623512L;
    private static final String SHA = "f27742bb52b24cb039614dc76d0764e279df3eb2a9d6daa82c6daee3369ec747";

    private static StringBuilder pctBuf = new StringBuilder();
    private static int fails = 0;
    private static int checks = 0;

    public static void main(String[] args) {
        int sc = args.length > 0 ? Integer.parseInt(args[0]) : 0;
        File root = new File("/data/local/tmp/flm_vocal_test/root");
        root.mkdirs();
        pctBuf = new StringBuilder();
        Models.Progress cb = new Models.Progress() {
            public void p(int percent) { pctBuf.append(percent).append(' '); }
        };
        try {
            switch (sc) {
                case 1: scenarioDone(root, cb); break;
                case 2: scenarioHostError(root); break;
                case 3: scenarioBadFile(root); break;
                case 4: scenarioOldHostFallback(root); break;
                case 5: scenarioMissingPath(root); break;
                default: System.out.println("用法: TestModelsB <1..5>"); System.exit(2);
            }
        } catch (Throwable t) {
            System.out.println("EXC " + t);
            t.printStackTrace(System.out);
            fails++;
        }
        System.out.println("progress_seen=" + pctBuf);
        System.out.println(fails == 0 ? ("ALL PASS (" + checks + " checks)") : ("FAILED " + fails + "/" + checks));
        System.exit(fails == 0 ? 0 : 1);
    }

    /* 场景 1：宿主代下成功 —— 插件要拿到 done+path、复核通过、installed 变 true、进度有推进 */
    private static void scenarioDone(File root, Models.Progress cb) {
        FlmPanel.fetchResult = "{\"ok\":true,\"state\":\"running\",\"percent\":0,\"downloaded\":0,\"total\":" + BYTES + "}";
        FlmPanel.progressResults = new String[]{
                /* 第 0 条会被 Models.installed() 的“宿主缓存有没有”探针消费 */
                "{\"ok\":true,\"state\":\"idle\",\"percent\":0}",
                "{\"ok\":true,\"state\":\"running\",\"percent\":42,\"downloaded\":14000000,\"total\":" + BYTES + "}",
                "{\"ok\":true,\"state\":\"running\",\"percent\":77,\"downloaded\":27000000,\"total\":" + BYTES + "}",
                "{\"ok\":true,\"state\":\"done\",\"percent\":100,\"path\":\"" + REAL + "\",\"fileSizeBytes\":"
                        + BYTES + ",\"sha256\":\"" + SHA + "\"}",
        };
        String r = Models.download(root, Models.byId("mid"), cb);
        check("sc1 download 返回空串", "".equals(r), r);
        check("sc1 packId 报的是自己", "flm.vocal".equals(FlmPanel.lastPack), FlmPanel.lastPack);
        check("sc1 installed(mid)", Models.installed(root, Models.byId("mid")), "");
        check("sc1 三档共用同一份", Models.installed(root, Models.byId("fine")), "");
        check("sc1 fileFor 指向宿主缓存", REAL.equals(Models.fileFor(root, Models.byId("mid")).getAbsolutePath()), "");
        check("sc1 已下好再调 download 直接返回", "".equals(Models.download(root, Models.byId("mid"), cb)), "");
        String seen = pctBuf.toString();
        check("sc1 进度有推进 0→42→77→100", seen.indexOf("42") >= 0 && seen.indexOf("77") >= 0 && seen.indexOf("100") >= 0, seen);
    }

    /* 场景 2：宿主明确报错 —— 错误信息要原样透出（用户能看到原因） */
    private static void scenarioHostError(File root) {
        FlmPanel.reset();
        FlmPanel.fetchResult = "{\"ok\":true,\"state\":\"running\",\"percent\":0}";
        FlmPanel.progressResults = new String[]{
                "{\"ok\":true,\"state\":\"running\",\"percent\":10}",
                "{\"ok\":false,\"state\":\"error\",\"err\":\"download_failed\",\"msg\":\"摘要不符（拿到 abcd…）\"}",
        };
        String r = Models.download(root, Models.byId("mid"), null);
        check("sc2 透出宿主原因", "摘要不符（拿到 abcd…）".equals(r), r);
        check("sc2 没有落下一个坏文件", !Models.installed(root, Models.byId("mid")), "");
    }

    /* 场景 3：宿主说 done 但给的文件不对（伪造/截断）—— 插件必须自己拦下 */
    private static void scenarioBadFile(File root) throws Exception {
        FlmPanel.reset();
        File bad = new File("/data/local/tmp/flm_vocal_test/bad.onnx");
        FileOutputStream fo = new FileOutputStream(bad);
        fo.write(new byte[4096]);
        fo.close();
        FlmPanel.fetchResult = "{\"ok\":true,\"state\":\"running\"}";
        FlmPanel.progressResults = new String[]{
                "{\"ok\":true,\"state\":\"done\",\"path\":\"" + bad.getAbsolutePath()
                        + "\",\"fileSizeBytes\":4096,\"sha256\":\"deadbeef\",\"percent\":100}",
        };
        String r = Models.download(root, Models.byId("mid"), null);
        check("sc3 拦下坏文件", r != null && r.indexOf("文件大小不符") >= 0, r);
        check("sc3 不认这个文件", !Models.installed(root, Models.byId("mid")), "");
    }

    /* 场景 4：老宿主（没有 B 接口）→ 退回 A（要签名直链）；这里让 A 也失败，验证确实走了那条分支 */
    private static void scenarioOldHostFallback(File root) {
        FlmPanel.reset();
        FlmPanel.fetchResult = "{\"ok\":false,\"state\":\"error\",\"err\":\"host_unavailable\",\"msg\":\"宿主没有这个接口\"}";
        FlmPanel.resolveResult = "{\"ok\":false,\"err\":\"not_caller\",\"msg\":\"调用方与插件不符\"}";
        String r = Models.download(root, Models.byId("mid"), null);
        check("sc4 退回 A 分支", r != null && r.startsWith("模型地址解析失败：") && r.indexOf("调用方与插件不符") >= 0, r);
    }

    /* 场景 5：宿主说 done 但路径是空的/文件没了 —— 不能当成成功 */
    private static void scenarioMissingPath(File root) {
        FlmPanel.reset();
        FlmPanel.fetchResult = "{\"ok\":true,\"state\":\"running\"}";
        FlmPanel.progressResults = new String[]{
                "{\"ok\":true,\"state\":\"done\",\"path\":\"/data/local/tmp/flm_vocal_test/nope.onnx\",\"percent\":100}",
        };
        String r = Models.download(root, Models.byId("mid"), null);
        check("sc5 拦住不存在的文件", r != null && r.indexOf("文件不在") >= 0, r);
    }

    private static void check(String what, boolean ok, String detail) {
        checks++;
        if (ok) {
            System.out.println("PASS " + what);
        } else {
            fails++;
            System.out.println("FAIL " + what + "  → " + detail);
        }
    }
}
