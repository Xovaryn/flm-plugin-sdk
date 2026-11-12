package com.imageline.FLM;

/**
 * 测试桩：假装自己是宿主面板（只在离线桩测试里用）。
 *
 * <p>插件是通过反射调 {@code com.imageline.FLM.FlmPanel.assetFetch/assetProgress} 的，
 * 所以只要在测试 dex 里放一个同名同签名的类，就能把「宿主代下」的每种返回都喂给真的
 * {@code Models.download()} —— 不需要 FLM 跑起来，也不需要网络。
 */
public class FlmPanel {

    /** assetFetch 的返回值（JSON 字符串）。 */
    public static String fetchResult = "{\"ok\":false,\"state\":\"error\",\"err\":\"host_unavailable\",\"msg\":\"旧宿主\"}";

    /** assetProgress 依次返回的 JSON 序列（最后一个会一直被返回）。 */
    public static String[] progressResults = new String[0];

    /** assetResolve（A 兜底）的返回值。 */
    public static String resolveResult = "{\"ok\":false,\"err\":\"host_unavailable\",\"msg\":\"旧宿主\"}";

    /** 记录插件传进来的 packId —— 用来断言插件报的是自己。 */
    public static String lastPack = "";

    private static int pi = 0;

    public static void reset() {
        pi = 0;
        lastPack = "";
        progressResults = new String[0];
        fetchResult = "{\"ok\":false,\"state\":\"error\",\"err\":\"host_unavailable\",\"msg\":\"旧宿主\"}";
        resolveResult = "{\"ok\":false,\"err\":\"host_unavailable\",\"msg\":\"旧宿主\"}";
    }

    public static String assetFetch(String key, String packId) {
        lastPack = packId;
        return fetchResult;
    }

    public static String assetProgress(String key, String packId) {
        lastPack = packId;
        if (progressResults == null || progressResults.length == 0) {
            return "{\"ok\":false,\"state\":\"error\",\"err\":\"host_unavailable\",\"msg\":\"旧宿主\"}";
        }
        int i = pi;
        if (i > progressResults.length - 1) i = progressResults.length - 1;
        if (pi < progressResults.length - 1) pi++;
        return progressResults[i];
    }

    public static String assetResolve(String key, String packId) {
        lastPack = packId;
        return resolveResult;
    }
}
