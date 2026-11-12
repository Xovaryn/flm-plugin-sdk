package com.flm.vocal;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 三档模型。
 *
 * <p>模型不再由插件自己联网下 —— 那样 123 云盘的签名直链必须交到插件手里。现在走
 * <b>宿主代下（B 路径）</b>：插件只报「我要哪份素材」（{@code vocals-umxhq}），宿主去资产接口
 * 解析、下载、按字节数 + SHA-256 校验、缓存到自己的私有目录，插件最后只拿到**本地路径**，
 * 再自己复核一遍 sha（两边互校，谁都不完全信谁）。
 *
 * <p>两条兼容路径：
 * <ol>
 *   <li>已经用老版本下好的模型（{@code <存储根>/人声分离/models/umxhq_vocals.onnx}）继续认，不重下；</li>
 *   <li>宿主是老版本（只有 A 的 {@code assetResolve}）时退回「插件自己下签名直链」，保证插件能单独升级。</li>
 * </ol>
 */
final class Models {

    static final class Spec {
        final String id, label, hint, file, path, size;
        Spec(String id, String label, String hint, String file, String path, String size) {
            this.id = id; this.label = label; this.hint = hint;
            this.file = file; this.path = path; this.size = size;
        }
    }

    /* size 是给用户看的体感提示，不是精确字节 */
    /* 三档共用同一份权重（34 MB，只下一次），差别全在 native 的推理量（实测 30 秒素材）：
     *   快速 = 网络隔帧推理                   3.0 秒（9.9× 实时）
     *   均衡 = 每帧都推理                     5.4 秒（5.5× 实时）
     *   精细 = 全速 + 半速各推一遍再平均       7.8 秒（3.8× 实时），伴奏里残留人声最少
     * 这样用户不用为三个档位下三遍。 */
    static final Spec[] ALL = {
        new Spec("fast", "快速", "速度优先，分离略粗", "umxhq_vocals.onnx",
                 "MixDirective/open-unmix-umxhq-vocals-onnx/resolve/main/model.onnx", "34 MB"),
        new Spec("mid", "均衡", "推荐，速度与质量兼顾", "umxhq_vocals.onnx",
                 "MixDirective/open-unmix-umxhq-vocals-onnx/resolve/main/model.onnx", "34 MB"),
        new Spec("fine", "精细", "质量优先，伴奏最干净", "umxhq_vocals.onnx",
                 "MixDirective/open-unmix-umxhq-vocals-onnx/resolve/main/model.onnx", "34 MB"),
    };

    /* 素材 key：宿主向资产接口解析的是这份（人声分离三档共用同一份权重）。
       链接不再写死在插件里 —— 123 云盘开了 URL 鉴权后，没有服务器签发的 auth_key 一律 403。 */
    static final String ASSET_KEY = "vocals-umxhq";

    /* 期望的 sha256：只有这 28 个张量、35,623,512 字节那一份是验证过的 */
    static final String SHA256 = "f27742bb52b24cb039614dc76d0764e279df3eb2a9d6daa82c6daee3369ec747";
    static final long BYTES = 35623512L;

    /** 判定"已下好"的最小体积：比这个还小一定是坏文件。 */
    private static final long MIN_BYTES = 1024 * 1024;
    /** 等宿主下完的上限（毫秒）。34 MB 在 100 KB/s 的烂网下约 6 分钟，给 300 秒是"卡死就别等了"。 */
    private static final long HOST_WAIT_MS = 300000L;
    /** 问宿主"缓存里有没有"的最小间隔：UI 建页时会连着问几次，别每次都反射。 */
    private static final long PROBE_MS = 3000L;

    private static volatile File sHostFile;
    private static volatile long sProbeAt;

    static String sha256(File f) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] b = new byte[64 * 1024];
            int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
            in.close();
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    static Spec byId(String id) {
        for (Spec s : ALL) if (s.id.equals(id)) return s;
        return ALL[1];
    }

    static File modelsDir(File filesDir) {
        File d = new File(new File(filesDir, "人声分离"), "models");
        d.mkdirs();
        return d;
    }

    /** 老版本自己下的那份（插件目录下的副本）。 */
    static File legacyFile(File filesDir, Spec s) {
        return new File(modelsDir(filesDir), s.file);
    }

    /**
     * 宿主缓存里的模型文件（没有就 null）。纯本地读，但会反射调宿主，所以带 3 秒节流。
     *
     * <p>为什么不自己缓存路径到磁盘：宿主缓存的失效/重建由宿主管，插件记死了反而会指向一个
     * 已经被清掉的文件 —— 每次问一次的代价只是几次文件 stat。
     */
    static File hostFile() {
        File f = sHostFile;
        if (f != null && f.isFile() && f.length() > MIN_BYTES) return f;
        long now = System.currentTimeMillis();
        if (now - sProbeAt < PROBE_MS) return null;
        sProbeAt = now;
        JSONObject r = Host.assetProgress(ASSET_KEY);
        if (r == null || !"done".equals(r.optString("state", ""))) return null;
        String p = r.optString("path", "");
        if (p.length() == 0) return null;
        File h = new File(p);
        if (!h.isFile() || h.length() <= MIN_BYTES) return null;
        sHostFile = h;
        return h;
    }

    /**
     * 模型实际用哪个文件：**老版本下好的优先**（别让用户白下 34 MB），否则用宿主缓存；
     * 都没有时返回老路径（下载/展示都按它算，但 B 路径下这个文件不会被创建）。
     */
    static File fileFor(File filesDir, Spec s) {
        File legacy = legacyFile(filesDir, s);
        if (legacy.isFile() && legacy.length() > MIN_BYTES) return legacy;
        File h = hostFile();
        return h != null ? h : legacy;
    }

    static boolean installed(File filesDir, Spec s) {
        File f = fileFor(filesDir, s);
        return f.isFile() && f.length() > MIN_BYTES;
    }

    /**
     * 下载模型。成功返回空串，失败返回人话原因。
     *
     * <p>顺序：宿主代下（B）→ 旧宿主时退回自己下签名直链（A）。判据始终是**字节数 + SHA-256**，
     * 且这两条常量写死在插件里，还要跟宿主/服务器报的值互相对得上 —— 谁报错了都装不进来。
     */
    static String download(File filesDir, Spec s, Progress cb) {
        if (installed(filesDir, s)) return "";
        String e = downloadByHost(cb);
        if (e == null) return "";          /* 宿主下好并校验通过 */
        if (e.length() > 0) return e;      /* 宿主明确报错 */
        return downloadDirect(filesDir, s, cb);   /* 空串 = 宿主没有这个接口，退回 A */
    }

    /* ------------------------------------------------------------ B：宿主代下 */

    /** null = 成功；"" = 宿主没有 B 接口（调用方退回 A）；其它 = 失败原因。 */
    private static String downloadByHost(Progress cb) {
        JSONObject r = Host.assetFetch(ASSET_KEY);
        if (r == null) return "";
        if ("host_unavailable".equals(r.optString("err", ""))) return "";

        long deadline = System.currentTimeMillis() + HOST_WAIT_MS;
        int lastPct = -1;
        int idleTries = 0;
        while (true) {
            String st = r.optString("state", "");
            if ("done".equals(st)) {
                String p = r.optString("path", "");
                if (p.length() == 0) return "宿主没给出文件路径";
                File f = new File(p);
                if (!f.isFile() || f.length() <= 0) return "宿主说下好了，但文件不在";
                /* 复核（互校）：宿主已经校验过一次，插件不因此免检 */
                if (f.length() != BYTES) return "文件大小不符（" + f.length() + " 字节）";
                String h = sha256(f);
                if (!SHA256.equalsIgnoreCase(h)) return "文件校验失败（摘要不符）";
                sHostFile = f;
                sProbeAt = System.currentTimeMillis();
                if (cb != null) cb.p(100);
                return null;
            }
            if (!r.optBoolean("ok", true) || "error".equals(st)) {
                String msg = r.optString("msg", "");
                return msg.length() > 0 ? msg : "宿主下载失败";
            }
            int pct = r.optInt("percent", -1);
            if (pct >= 0 && pct != lastPct) {
                lastPct = pct;
                if (cb != null) cb.p(Math.min(99, Math.max(0, pct)));
            }
            if ("idle".equals(st) && ++idleTries > 3) return "宿主没有开始下载";
            if (System.currentTimeMillis() > deadline) return "下载超时（宿主没能在 5 分钟内下完）";
            try {
                Thread.sleep(250L);
            } catch (Throwable t) {
                return "下载被中断";
            }
            r = Host.assetProgress(ASSET_KEY);
            if (r == null) return "";
        }
    }

    /* ------------------------------------------------------------ A：兼容兜底 */

    /**
     * 老宿主（只有 assetResolve）时插件自己下：拿 300 秒签名直链 → 下载 → 字节数 + SHA-256 校验。
     * 这段是 A 阶段发出去的行为，留着是因为插件包和宿主 APK 是分开升级的。
     */
    private static String downloadDirect(File filesDir, Spec s, Progress cb) {
        File dst = legacyFile(filesDir, s);
        File part = new File(dst.getAbsolutePath() + ".part");

        JSONObject got = Host.assetResolve(ASSET_KEY);
        String url = got == null ? "" : got.optString("url", "");
        if (url.length() == 0) {
            String why = got == null ? "拿不到素材地址"
                    : got.optString("msg", got.optString("err", "拿不到素材地址"));
            return "模型地址解析失败：" + why;
        }
        long wantBytes = got.optLong("fileSizeBytes", BYTES);
        String wantSha = got.optString("sha256", "");
        if (wantBytes != BYTES) return "素材大小不符（" + wantBytes + "）";
        if (wantSha.length() > 0 && !wantSha.equalsIgnoreCase(SHA256)) return "素材摘要不符";

        HttpURLConnection c = null;
        InputStream in = null;
        FileOutputStream out = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "flm-vocal/1.1");
            int code = c.getResponseCode();
            if (code != 200 && code != 206) return "服务器返回 " + code;
            long total = c.getContentLength();
            if (total <= 0) total = BYTES;
            in = c.getInputStream();
            out = new FileOutputStream(part);
            byte[] buf = new byte[128 * 1024];
            long done = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (cb != null) cb.p((int) Math.min(99, 100 * done / total));
            }
            out.flush();
            out.close();
            out = null;
            in.close();
            in = null;

            if (part.length() != BYTES) { part.delete(); return "下载不完整（" + part.length() + " 字节）"; }
            String h = sha256(part);
            if (!SHA256.equalsIgnoreCase(h)) { part.delete(); return "文件不完整"; }
            if (part.renameTo(dst)) return "";
            return "保存失败";
        } catch (Throwable t2) {
            return "下载失败：" + t2.getClass().getSimpleName();
        } finally {
            try { if (out != null) out.close(); } catch (Throwable ignored) { }
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
            if (c != null) c.disconnect();
            if (part.isFile() && !dst.isFile()) part.delete();
        }
    }

    interface Progress { void p(int percent); }

    /** 给 UI 的一行：名字 / 状态 / 体积。 */
    static JSONObject row(File filesDir, Spec s, boolean isLast) {
        JSONObject o = new JSONObject();
        boolean ok = installed(filesDir, s);
        try {
            o.put("name", s.label);
            o.put("hint", s.hint + " · " + s.size);
            o.put("state", ok ? "已下载" : "未下载");
            o.put("act", ok ? "" : ("dl." + s.id));
            o.put("id", s.id);
            o.put("on", isLast);
        } catch (Throwable ignored) {
        }
        return o;
    }
}
