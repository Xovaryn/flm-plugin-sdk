package com.flm.pet;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 桌宠包的存放、导入、设置。
 *
 * <h3>目录</h3>
 * <pre>
 *  &lt;插件包&gt;/pets/&lt;id&gt;/        插件自带的桌宠（只读，跟着插件走，签名保护）
 *  &lt;插件 data&gt;/pets/&lt;id&gt;/     用户导入的（升级插件不丢）
 *  &lt;插件 data&gt;/settings.json  开关/大小/跟随/偏移/当前桌宠/表达式覆盖
 * </pre>
 *
 * <h3>安全（这条是硬要求）</h3>
 * 桌宠包是**外人做的文件**，所以导入只认这几种扩展名：
 * <code>.png .jpg .jpeg .webp</code>（图片）与 <code>.mp3 .ogg .m4a</code>（挣脱音效），
 * 外加包根的一个 <code>pet.json</code>。别的（.dex/.so/.sh/.js/.py…）**一律跳过、不落盘**，
 * 于是"桌宠包"在结构上就不可能变成代码容器。解包时还挡了 <code>../</code> 与绝对路径
 * （zip-slip），单文件 16 MB / 总量 96 MB / 条目 3000 上限（防压缩炸弹）。
 */
public final class Store {

    public static final String TAG = "FlmPet";
    private static final long MAX_FILE = 16L * 1024 * 1024;
    private static final long MAX_TOTAL = 96L * 1024 * 1024;
    private static final int MAX_ENTRIES = 3000;

    public final File packDir;
    public final File dataDir;
    public final File builtinRoot;
    public final File userRoot;
    public final File settingsFile;

    /* ---- 设置（内存镜像 + 落盘） ---- */
    public boolean enabled = true;
    public int size = 300;
    /**
     * 大小的**物理口径**（dp）。{@link #size} 是它在当前屏幕密度下的 px 值。
     *
     * <p>★ 为什么必须有这一份（2026-11-03 横竖屏热重载）：
     * 旧设置只存 px，而 px 的"物理含义"跟着屏幕密度走。5.0.3 有了竖屏模式之后，
     * 同一份 px 在横屏/竖屏下视觉占比完全不同（2800 宽 vs 1260 宽），
     * 换设备/改显示大小（密度变）时更会直接变形。dp 才是"用户想要多大"的正确单位。
     *
     * <p>旧 settings 没有这个字段（-1）：加载后由 PetLayer 用当时的 density 反推一次，
     * 之后一律以 dp 为准 —— 只迁移一次，不会每轮重算导致大小漂移。
     */
    public double sizeDp = -1;
    public boolean autoFollow = true;
    public int offsetMs = 0;
    public String activeId = "";
    public String exprOverride = "";
    public int posX = -1, posY = -1;      /* 上次位置；-1 = 居中 */

    /* ---- 2026-11-02：桌宠数量（1..8）+ 每只自己的位置 + 每个包记住的动画 ---- */

    /** 屏幕上同时出现几只（1..8）。所有只共享 BPM / 大小 / 时钟，位置各管各的。 */
    public int petCount = 1;
    public static final int COUNT_MIN = 1, COUNT_MAX = 8;

    /**
     * 第 2..8 只的位置（下标 0 不用，第 1 只用 {@link #posX}/{@link #posY}）。
     * -1 = "还没被拖过" → 由 {@code PetLayer} 按当前数量自动错开摆位。
     *
     * <p>为什么要分开存：用户把 3 只拖到三个角落，重启后应该还在那三个角落。
     * 只存一个位置的话每次重启都是一堆叠在正中间。
     */
    public final int[] petX = new int[COUNT_MAX];
    public final int[] petY = new int[COUNT_MAX];

    /**
     * 位置归一化（中心点 / 屏幕宽高，0..1）。横竖屏切换、换设备分辨率都靠它迁移。
     *
     * <p>★ 为什么不能只存 px（2026-11-03）：px 是"某一次屏幕尺寸下的绝对值"。
     * 横屏 2800×1260 里放在右下角（2700,1000）的桌宠，切到竖屏 1260×2800 之后
     * 这个坐标既不在右下角、还会被夹到屏幕边缘 —— 用户看到的就是"桌宠跑位了"。
     * 存中心点比例之后，横→竖→横 能原样回去（只受可用区夹取影响）。
     *
     * <p>{@link #posNorm}=false 表示这是老设置，还没迁移；迁移由 PetLayer 在第一次
     * 拿到真实布局时做一次，之后不再从 px 反推。
     */
    public boolean posNorm = false;
    public final float[] normX = new float[COUNT_MAX];
    public final float[] normY = new float[COUNT_MAX];

    /**
     * 每个桌宠包**各自**记住选了哪套动画：包 id → clip id。
     *
     * <p>为什么不只存一个当前 clip：A 包有 3 套动作、B 包只有 1 套，
     * 切回 A 的时候用户期望还是上次那套，而不是被 B 冲掉。
     */
    public final java.util.HashMap<String, String> clipSel = new java.util.HashMap<String, String>();
    /**
     * 抽屉页（描述 / 所有帧）正在看的那一个包。**不落盘**：
     * 它是"这一次点点看"的上下文，重启后回落到 {@link #active()} 才是对的行为。
     */
    public String viewId = "";

    /* ---- 2026-11-01 重构：把"自动/手动"拆成**两个正交的开关** ----
       用户的原话：「自动跟手动是有两个滑块开关（自动 bpm 还有一个是自动检测播放）」。
       以前一个 mode 同时管"速度从哪来"和"播放由谁触发"，所以才会出现
       「自动 BPM 开着、下面还有手动滑块」这种自相矛盾的界面。 */

    /**
     * **自动对齐 BPM**：速度从哪来。
     * 开 = 读引擎 BPM（再乘 {@link #bpmMul} 做整倍/减半对齐）；
     * 关 = 用 {@link #manualBpm} 自己调。
     */
    public boolean autoBpm = true;

    /**
     * **自动检测播放**：播放由谁触发。
     * 开 = 工程一播桌宠就动、一停就回待机，**双击被完全屏蔽**；
     * 关 = 双击桌宠切换播放/暂停（{@link #manualPlaying}），完全不看工程状态。
     */
    public boolean autoPlay = true;

    /** 手动模式的 BPM（20..300）。{@link #autoBpm} 开着时这个值只是"关掉后的记忆"。 */
    public int manualBpm = 120;

    /**
     * BPM 倍数（0.25 ~ 4.0，连续）。面板上是一个 25%~400% 的滑块 ——
     * 拖到 200% 就是"乘二"、拖到 50% 就是"除二"。用户明确要求用**滑块**而不是几个按钮。
     */
    public double bpmMul = 1;

    /**
     * 手动播放状态（{@link #autoPlay} 关着时，双击切换的那个）。
     * **不落盘**：重启 App 之后桌宠应该是静止的，不该一进来就自己动。
     */
    public boolean manualPlaying = false;

    /** 老设置的兼容字段（v1.1.0 及以前只存 mode）。只在 loadSettings 里读一次。 */
    public String mode = MODE_AUTO;
    public static final String MODE_AUTO = "auto";
    public static final String MODE_MANUAL = "manual";

    /**
     * 表达式覆盖值**是否本次会话里显式设过**（不落盘）。
     *
     * <p>为什么需要这个标记：Q8 之后面板不再是创作器，动画表达式只能由压缩包自带。
     * 但 `pet.saveExpr` 这个 op 按契约还要保留（文件桥/其他工具可能用），所以留一条
     * "本次会话里显式写过才生效"的口子：老版本面板存进 settings.json 的 exprOverride
     * 不会在升级后继续偷偷覆盖压缩包里的表达式（那会变成"用户改不了的怪行为"）。
     */
    public boolean exprOverrideLive = false;

    /** 速度是不是自己调的（= 自动对齐 BPM 关）。老调用点用它就够了。 */
    public boolean isManual() { return !autoBpm; }

    /** 倍数是否处于"原速"。 */
    public boolean mulIsOne() { return Math.abs(bpmMul - 1.0) < 0.005; }

    /**
     * 倍数的五个固定档位（面板滑块就是这五格）。**÷4 和 ×4 是端档，不是装饰**。
     *
     * <p>2026-11-04 用户报「四倍和除以四调不上」：滑块拖到两端，实际落回 ÷2 / ×2，
     * 松手后又弹回中间档。原因是写入路径（{@code Main.setBpmMul}）和读取路径
     * （{@link #loadSettings}）各写了一套"只认 0.5 / 1 / 2"的夹取 —— 两处都把 0.25 和 4.0
     * 推回 0.5 / 2。现在只留这一份档位表，两条路径都必须走 {@link #snapMul}。
     */
    public static final double[] MUL_STEPS = {0.25, 0.5, 1.0, 2.0, 4.0};

    /** 倍数夹到 0.25 .. 4.0。 */
    public static double clampMul(double v) {
        if (!(v > 0)) return 1;           /* 挡 0 / NaN */
        if (v < 0.25) return 0.25;
        if (v > 4.0) return 4.0;
        return v;
    }

    /** 把任意值吸附到最近的档位（0.25 / 0.5 / 1 / 2 / 4）。写入和读取都走它。 */
    public static double snapMul(double v) {
        double c = clampMul(v);
        int best = 2;
        double bd = 1e9;
        for (int i = 0; i < MUL_STEPS.length; i++) {
            double d = Math.abs(MUL_STEPS[i] - c);
            if (d < bd) { bd = d; best = i; }
        }
        return MUL_STEPS[best];
    }

    /** 倍数 → 档位下标（0..4），滑块回填用。 */
    public static int mulToStep(double v) {
        double m = snapMul(v);
        for (int i = 0; i < MUL_STEPS.length; i++) {
            if (MUL_STEPS[i] == m) return i;
        }
        return 2;
    }

    /**
     * 生效 BPM = (自动 ? FLM 的 bpm : manualBpm) * bpmMul。
     *
     * @param flmBpm 自动模式下读到的引擎 BPM（读不到就传 120）
     */
    public double effBpm(double flmBpm) {
        /* ★ 倍数只在"自动对齐 BPM"时参与（用户：倍数滑块只出现在自动那一档；
           关掉自动之后滑块直接变成调 BPM，没有"再乘个倍数"这回事）。 */
        double v;
        if (autoBpm) {
            double b = flmBpm;
            if (!(b > 0)) b = 120;        /* 挡 0 / NaN：否则整个动画循环会算出 NaN 帧号 */
            v = b * (bpmMul > 0 ? bpmMul : 1);
        } else {
            v = manualBpm;
            if (v < 20) v = 20;
        }
        if (!(v > 0)) v = 120;
        if (v < 10) v = 10;               /* 防呆：倍数写错成 0 时别把循环算成无穷 */
        if (v > 900) v = 900;
        return v;
    }

    /** BPM 倍数显示成中文（面板 / 提示用）。倍数是连续的，所以按"整倍 / 整分之一"来说。 */
    public String bpmMulTxt() {
        double m = bpmMul > 0 ? bpmMul : 1;
        if (Math.abs(m - 1.0) < 0.005) return "原速（×1）";
        if (m >= 2.0 && Math.abs(m - Math.round(m)) < 0.05) return "×" + (int) Math.round(m);
        if (m < 1.0 && Math.abs(1.0 / m - Math.round(1.0 / m)) < 0.05) {
            return "÷" + (int) Math.round(1.0 / m);      /* 0.5 → ÷2，用户就是这么说的 */
        }
        return "×" + (Math.round(m * 100) / 100.0);
    }

    public Store(File packDir, File dataDir) {
        this.packDir = packDir;
        this.dataDir = dataDir;
        this.builtinRoot = new File(packDir, "pets");
        this.userRoot = new File(dataDir, "pets");
        this.settingsFile = new File(dataDir, "settings.json");
        try { userRoot.mkdirs(); } catch (Throwable t) { }
        /* -1 = 还没有归一化位置（老设置 / 新建）。没有这一步，数组默认 0 会被当成
           "用户把桌宠放在左上角"，升级后第一只就从角落里蹦出来。 */
        for (int i = 0; i < COUNT_MAX; i++) {
            normX[i] = -1f;
            normY[i] = -1f;
        }
    }

    /* ============================================================ 设置 */

    public void loadSettings() {
        try {
            String t = readText(settingsFile, 65536);
            if (t == null) return;
            JSONObject o = new JSONObject(t);
            enabled = o.optBoolean("enabled", true);
            size = clampSize(o.optInt("size", 300));
            sizeDp = o.optDouble("sizeDp", -1);
            if (!(sizeDp > 0) || sizeDp > 2000) sizeDp = -1;   /* 挡 NaN / 坏值；-1 = 待迁移 */
            autoFollow = o.optBoolean("autoFollow", true);
            offsetMs = (int) clamp(o.optInt("offsetMs", 0), -500, 500);
            activeId = o.optString("activeId", "");
            exprOverride = o.optString("exprOverride", "");
            posX = o.optInt("posX", -1);
            posY = o.optInt("posY", -1);
            petCount = clampCount(o.optInt("petCount", 1));
            JSONArray px = o.optJSONArray("petX");
            JSONArray py = o.optJSONArray("petY");
            for (int i = 0; i < COUNT_MAX; i++) {
                petX[i] = px == null ? -1 : px.optInt(i, -1);
                petY[i] = py == null ? -1 : py.optInt(i, -1);
            }
            /* 归一化位置（新字段）：缺字段 = 老设置，posNorm 保持 false，交给 PetLayer 迁移一次 */
            posNorm = o.optBoolean("posNorm", false);
            JSONArray nx = o.optJSONArray("normX");
            JSONArray ny = o.optJSONArray("normY");
            for (int i = 0; i < COUNT_MAX; i++) {
                normX[i] = nx == null ? -1f : (float) nx.optDouble(i, -1);
                normY[i] = ny == null ? -1f : (float) ny.optDouble(i, -1);
                if (!(normX[i] >= 0f && normX[i] <= 1f)) normX[i] = -1f;
                if (!(normY[i] >= 0f && normY[i] <= 1f)) normY[i] = -1f;
            }
            if (!posNorm) { for (int i = 0; i < COUNT_MAX; i++) { normX[i] = -1f; normY[i] = -1f; } }
            JSONObject cs = o.optJSONObject("clipSel");
            if (cs != null) {
                java.util.Iterator<String> it = cs.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = cs.optString(k, "");
                    if (k != null && k.length() > 0 && v != null && v.length() > 0) clipSel.put(k, v);
                }
            }
            /* 缺字段的老 settings.json 全部有默认值，升级不会把用户设置弄丢 */
            String md = o.optString("mode", "");
            if (md.length() == 0) {
                /* 老版本只有 autoFollow 这个布尔：升级时按它推出 mode，
                   否则老用户设的"自己跑"会在升级后变回"跟随音乐"。 */
                md = o.optBoolean("autoFollow", true) ? MODE_AUTO : MODE_MANUAL;
            }
            mode = MODE_MANUAL.equals(md) ? MODE_MANUAL : MODE_AUTO;
            autoFollow = !MODE_MANUAL.equals(mode);
            manualBpm = (int) clamp(o.optInt("manualBpm", 120), 20, 300);
            /* ★ 2026-11-01：这两个开关以前**没落盘** —— 用户把「自动检测播放」关掉、
               重启 FLM 之后它又自己开了（"我明明关过"）。补上。
               老 settings.json 没有这两个键 → 用默认值 true，行为不变。 */
            autoBpm = o.optBoolean("autoBpm", true);
            autoPlay = o.optBoolean("autoPlay", true);
            if (manualBpm < 20 || manualBpm > 300) manualBpm = 120;         /* 挡 NaN / 坏值 */
            /* ★ 这里以前是 clamp(…, 0.5, 2) + "只认这三档" —— 存进去的 ÷4 / ×4 一重启就变回
               ÷2 / ×2。现在统一走 snapMul（顺带挡 NaN）。 */
            bpmMul = snapMul(o.optDouble("bpmMul", 1));
        } catch (Throwable t) { }
    }

    public void saveSettings() {
        try {
            JSONObject o = new JSONObject();
            o.put("enabled", enabled);
            o.put("size", size);
            /* 落盘也存 dp：以后换设备/改显示密度时，大小才不会跟着密度一起"变形" */
            if (sizeDp > 0) o.put("sizeDp", sizeDp);
            o.put("autoFollow", autoFollow);
            o.put("offsetMs", offsetMs);
            o.put("activeId", activeId == null ? "" : activeId);
            o.put("exprOverride", exprOverride == null ? "" : exprOverride);
            o.put("posX", posX);
            o.put("posY", posY);
            o.put("petCount", petCount);
            JSONArray px = new JSONArray();
            JSONArray py = new JSONArray();
            for (int i = 0; i < COUNT_MAX; i++) { px.put(petX[i]); py.put(petY[i]); }
            o.put("petX", px);
            o.put("petY", py);
            /* 归一化位置：横竖屏迁移的唯一依据，必须跟 px 一起落盘（px 只用来兼容老版本/排查） */
            o.put("posNorm", posNorm);
            JSONArray nx = new JSONArray();
            JSONArray ny = new JSONArray();
            for (int i = 0; i < COUNT_MAX; i++) { nx.put((double) normX[i]); ny.put((double) normY[i]); }
            o.put("normX", nx);
            o.put("normY", ny);
            JSONObject cs = new JSONObject();
            java.util.Iterator<java.util.Map.Entry<String, String>> itc = clipSel.entrySet().iterator();
            while (itc.hasNext()) {
                java.util.Map.Entry<String, String> e = itc.next();
                if (e.getKey() != null && e.getValue() != null) cs.put(e.getKey(), e.getValue());
            }
            o.put("clipSel", cs);
            o.put("mode", mode);
            o.put("manualBpm", manualBpm);
            o.put("autoBpm", autoBpm);
            o.put("autoPlay", autoPlay);
            o.put("bpmMul", bpmMul);
            writeText(settingsFile, o.toString());
        } catch (Throwable t) { }
    }

    public static int clampSize(int v) {
        if (v < 80) return 80;
        if (v > 1200) return 1200;
        return v;
    }

    /** 数量夹在 1..8（用户点名的上限）。 */
    public static int clampCount(int v) {
        if (v < COUNT_MIN) return COUNT_MIN;
        if (v > COUNT_MAX) return COUNT_MAX;
        return v;
    }

    /** 这个包上次选的是哪套动画（没选过返回空串）。 */
    public String clipOf(String petId) {
        if (petId == null) return "";
        String v = clipSel.get(petId);
        return v == null ? "" : v;
    }

    public void setClipOf(String petId, String clipId) {
        if (petId == null || petId.length() == 0) return;
        clipSel.put(petId, clipId == null ? "" : clipId);
    }

    static double clamp(double v, double a, double b) { return v < a ? a : (v > b ? b : v); }

    /* ============================================================ 列表 */

    /** 全部桌宠（自带在前，导入在后）。 */
    public ArrayList<PetPack> listAll() {
        ArrayList<PetPack> out = new ArrayList<PetPack>();
        addFrom(out, builtinRoot, 'b');
        addFrom(out, userRoot, 'u');
        return out;
    }

    private void addFrom(ArrayList<PetPack> out, File root, char origin) {
        try {
            File[] ds = root.listFiles();
            if (ds == null) return;
            java.util.Arrays.sort(ds);
            for (int i = 0; i < ds.length; i++) {
                if (!ds[i].isDirectory()) continue;
                if (new File(ds[i], ".broken").isFile()) continue;
                PetPack p = PetPack.load(ds[i], origin);
                if (p.idle == null && p.frames.length == 0) continue;   /* 空目录不算 */
                out.add(p);
            }
        } catch (Throwable t) { }
    }

    public PetPack find(String id) {
        ArrayList<PetPack> all = listAll();
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).id.equals(id)) return all.get(i);
        }
        return null;
    }

    /**
     * 当前要显示的桌宠：设置里那条还在就用它，否则用第一个。
     *
     * <p>★ 2026-11-01：返回前**要把这个包上次选的那套动画切上**。
     * 以前只有 {@code PetLayer.reload()} 里做这一步，于是面板 `data` 拿到的是
     * {@code PetPack.load()} 的原始状态（永远 clip 0）—— 胶囊条上永远亮着第一套，
     * 而屏幕上早就换成别的了（真机上就是这么发现的）。
     */
    public PetPack active() {
        ArrayList<PetPack> all = listAll();
        if (all.isEmpty()) return null;
        PetPack hit = all.get(0);
        if (activeId != null && activeId.length() > 0) {
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).id.equals(activeId)) { hit = all.get(i); break; }
            }
        }
        applySavedClip(hit);
        return hit;
    }

    /** 把"这个包上次选的那套动画"切上（没选过 / 只有一套就什么都不做）。 */
    public void applySavedClip(PetPack p) {
        if (p == null || p.clips.length <= 1) return;
        int ci = p.clipIndexById(clipOf(p.id));
        if (ci > 0) p.setClip(ci);
    }

    /* ============================================================ 导入 */

    /** 导入一个 zip 桌宠包。返回新 id；失败抛异常（消息直接给用户看）。 */
    /**
     * 导入一个 zip 桌宠包。返回新 id；失败抛异常（消息直接给用户看）。
     *
     * <p>★ 2026-11-02 改：**保留压缩包里的子目录结构**。
     * 以前是"所有图片一律拍平进 images/"，在"一个包带多套动画"（clips/&lt;id&gt;/frame_1..N.png）
     * 之后就必然出事：三套动画各有一张 frame_1.png，拍平后互相覆盖，导进来只剩一套能用。
     * 现在按 zip 里的相对路径原样落盘，但仍然守住三条底线：
     * <ol>
     *   <li>路径必须能过 {@link #safeRel}（没有 <code>..</code>、没有盘符、没有前导 <code>/</code>）；</li>
     *   <li>扩展名白名单不变（图片 / 音频），<code>pet.json</code> 单独读；</li>
     *   <li>用户把整个宠物目录压进去（<code>水果娘/images/…</code>）时自动剥掉共同的那一层；
     *       而"图片直接扔在 zip 根"的老包，仍然归到 images/ 下（老包一个都不用改）。</li>
     * </ol>
     */
    public String importZip(File zip) throws Exception {
        if (zip == null || !zip.isFile()) throw new Exception("文件不存在");
        String id = "u" + System.currentTimeMillis();
        File dir = new File(userRoot, id);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("建不了目录：" + dir);
        String json = null;
        long total = 0;

        java.util.zip.ZipFile zf;
        try { zf = new java.util.zip.ZipFile(zip); }
        catch (Throwable t) { throw new Exception("打不开这个压缩包（不是 zip？）"); }
        try {
            /* --- 第一遍：收条目 + 算共同的顶层目录（用户常把整个宠物目录压进去） --- */
            ArrayList<java.util.zip.ZipEntry> ents = new ArrayList<java.util.zip.ZipEntry>();
            ArrayList<String> rels = new ArrayList<String>();
            String common = null;
            int n = 0;
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                java.util.zip.ZipEntry e = en.nextElement();
                if (e == null || e.isDirectory()) continue;
                if (++n > MAX_ENTRIES) throw new Exception("条目太多（上限 " + MAX_ENTRIES + "）");
                String rel = safeRel(e.getName());
                if (rel == null) continue;
                ents.add(e);
                rels.add(rel);
                int slash = rel.indexOf('/');
                String top = slash > 0 ? rel.substring(0, slash) : "";
                if (common == null) common = top;
                else if (!common.equals(top)) common = "";
            }
            if (common != null && common.length() > 0) {
                String pre = common + "/";
                for (int i = 0; i < rels.size(); i++) {
                    String v = rels.get(i);
                    if (v.startsWith(pre)) rels.set(i, v.substring(pre.length()));
                }
            }

            /* --- 第二遍：按相对路径落盘 --- */
            for (int i = 0; i < ents.size(); i++) {
                String rel = rels.get(i);
                String lower = rel.toLowerCase();
                if (lower.endsWith("pet.json") || lower.endsWith("profile.json")) {
                    String txt = readEntryText(zf, ents.get(i), MAX_FILE);
                    if (txt != null) {
                        if (lower.endsWith("pet.json")) json = txt;
                        writeText(new File(dir, new File(rel).getName()), txt);
                    }
                    continue;
                }
                boolean isImg = lower.endsWith(".png") || lower.endsWith(".jpg")
                        || lower.endsWith(".jpeg") || lower.endsWith(".webp");
                boolean isAud = lower.endsWith(".mp3") || lower.endsWith(".ogg") || lower.endsWith(".m4a");
                if (!isImg && !isAud) continue;      /* ★ 其余扩展名一律不落盘（安全底线） */
                /* 老包：图片/音频直接扔在 zip 根 → 按老规矩归到 images/ 与 audio/ */
                if (rel.indexOf('/') < 0) rel = (isImg ? "images/" : "audio/") + rel;
                File out = new File(dir, rel);
                File par = out.getParentFile();
                if (par != null && !par.isDirectory() && !par.mkdirs()) continue;
                long got = copyEntry(zf, ents.get(i), out, Math.min(MAX_FILE, MAX_TOTAL - total));
                total += got;
                if (total > MAX_TOTAL) throw new Exception("解出来太大了（上限 " + (MAX_TOTAL >> 20) + " MB）");
            }
        } finally {
            try { zf.close(); } catch (Throwable t) { }
        }
        if (json == null) { deleteDir(dir); throw new Exception("压缩包里没有 pet.json"); }
        if (!new File(dir, "pet.json").isFile()) writeText(new File(dir, "pet.json"), json);
        PetPack p = PetPack.load(dir, 'u');
        if (p.idle == null) {
            deleteDir(dir);
            throw new Exception("缺少待机图（images/idle.png 或 images/frame_1.*）");
        }
        /* 同名自动替换：重新导入同名桌宠算"更新"，不留两份（旧面板踩过：用户点到旧的没效果） */
        ArrayList<PetPack> all = listAll();
        for (int i = 0; i < all.size(); i++) {
            PetPack old = all.get(i);
            if (old.origin == 'u' && old.id != null && !old.id.equals(id)
                    && old.name != null && old.name.equals(p.name)) {
                deleteDir(old.dir);
            }
        }
        activeId = id;
        saveSettings();
        return id;
    }

    /**
     * 保留层级的 zip-slip 防护。返回 null = 这个条目丢掉。
     *
     * <p>三条都挡：绝对路径、盘符、任何一段是 <code>..</code> 或空。
     * 和 {@link #safeName}（会拍平、会跳过 .. 继续拼）不同 —— 拍平就丢了 clips/ 结构，
     * 所以这里必须"整条丢"而不是"洗干净继续"。
     */
    static String safeRel(String raw) {
        if (raw == null) return null;
        String s = raw.replace('\\', '/').trim();
        while (s.startsWith("./")) s = s.substring(2);
        if (s.length() == 0 || s.startsWith("/")) return null;
        if (s.indexOf(':') >= 0) return null;
        String[] parts = s.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.length() == 0 || p.equals(".") || p.equals("..")) return null;
            if (p.length() > 96) return null;
            if (sb.length() > 0) sb.append('/');
            sb.append(p);
        }
        return sb.length() == 0 || sb.length() > 240 ? null : sb.toString();
    }

    private static String readEntryText(java.util.zip.ZipFile zf, java.util.zip.ZipEntry e, long max)
            throws Exception {
        InputStream in = null;
        try {
            in = zf.getInputStream(e);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > max) throw new Exception("pet.json 太大");
                bo.write(buf, 0, n);
            }
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            if (in != null) { try { in.close(); } catch (Throwable t) { } }
        }
    }

    private static long copyEntry(java.util.zip.ZipFile zf, java.util.zip.ZipEntry e, File out, long max)
            throws Exception {
        if (max <= 0) throw new Exception("解出来太大了（上限 " + (MAX_TOTAL >> 20) + " MB）");
        InputStream in = null;
        FileOutputStream fo = null;
        try {
            in = zf.getInputStream(e);
            fo = new FileOutputStream(out);
            byte[] buf = new byte[16384];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > max) throw new Exception("单个文件太大（上限 " + (MAX_FILE >> 20) + " MB）");
                fo.write(buf, 0, n);
            }
            return total;
        } finally {
            if (in != null) { try { in.close(); } catch (Throwable t) { } }
            if (fo != null) { try { fo.flush(); fo.close(); } catch (Throwable t) { } }
        }
    }

    /** zip-slip 防护：去掉盘符/前导斜杠，含 ".." 的段直接丢。 */
    static String safeName(String raw) {
        if (raw == null) return null;
        String n = raw.replace('\\', '/').trim();
        while (n.startsWith("/")) n = n.substring(1);
        if (n.length() == 0) return null;
        String[] parts = n.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String s = parts[i];
            if (s.length() == 0 || s.equals(".") || s.equals("..")) continue;
            if (s.indexOf(':') >= 0) continue;
            if (sb.length() > 0) sb.append('/');
            sb.append(s);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /* ============================================================ 导出 */

    /**
     * 把一个桌宠目录重新打成 zip，写到 <code>/sdcard/Download/&lt;名字&gt;.zip</code>（Q9 菜单的「导出」）。
     *
     * <p>为什么重新打包而不是拷目录：用户拿到一个 zip 就能再导入回去（也是发给别人最方便的形状）。
     * 收文件的口径**跟导入完全一致**（只收 pet.json / profile.json + images / audio 里的
     * 白名单扩展名）—— 这样导出物里不可能混进 .dex/.so 这类东西，"桌宠包不可能变成代码容器"
     * 这条结构性保证在导出侧也成立。
     */
    public File exportZip(PetPack p) throws Exception {
        if (p == null || p.dir == null || !p.dir.isDirectory()) throw new Exception("桌宠目录不见了");
        File dl = new File("/sdcard/Download");
        if (!dl.isDirectory() && !dl.mkdirs()) throw new Exception("找不到 /sdcard/Download");
        String base = safeFileName(p.name != null && p.name.trim().length() > 0 ? p.name.trim() : p.id);
        File out = new File(dl, base + ".zip");
        int k = 1;
        while (out.isFile() && k < 99) { out = new File(dl, base + "(" + k + ").zip"); k++; }

        java.util.zip.ZipOutputStream zos = null;
        try {
            zos = new java.util.zip.ZipOutputStream(
                    new java.io.BufferedOutputStream(new FileOutputStream(out)));
            addEntry(zos, new File(p.dir, "pet.json"), "pet.json");
            addEntry(zos, new File(p.dir, "profile.json"), "profile.json");
            addDir(zos, new File(p.dir, "images"), "images/");
            addDir(zos, new File(p.dir, "audio"), "audio/");
            /* ★ 多套动画（clips/&lt;id&gt;/frame_*.png + 缩略图）也要一起打包 ——
               少了这一行，"导出 → 发给别人 → 他导入"就只剩第一套动作。 */
            addDir(zos, new File(p.dir, "clips"), "clips/");
        } catch (Throwable t) {
            try { if (zos != null) zos.close(); } catch (Throwable t2) { }
            zos = null;
            try { out.delete(); } catch (Throwable t2) { }
            throw new Exception("导出失败：" + t.getMessage());
        } finally {
            if (zos != null) { try { zos.close(); } catch (Throwable t) { } }
        }
        if (!out.isFile() || out.length() <= 0) throw new Exception("导出的文件是空的");
        return out;
    }

    private static void addEntry(java.util.zip.ZipOutputStream zos, File f, String entry) {
        if (f == null || !f.isFile()) return;
        try {
            zos.putNextEntry(new ZipEntry(entry));
            FileInputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[8192];
                int k;
                while ((k = in.read(buf)) > 0) zos.write(buf, 0, k);
            } finally {
                try { in.close(); } catch (Throwable t) { }
            }
            zos.closeEntry();
        } catch (Throwable t) {
            try { zos.closeEntry(); } catch (Throwable t2) { }
        }
    }

    /** 只下一层（跟导入的 safeName 一样不递归，防 zip-slip 也防打包炸弹）。 */
    /**
     * 把一个目录收进 zip。**递归**（clips/ 下面还有一层套一层）。
     *
     * @param depth 防环：素材目录不可能嵌套更深，超过 4 层直接不看了
     */
    private static void addDir(java.util.zip.ZipOutputStream zos, File d, String prefix) {
        addDir(zos, d, prefix, 0);
    }

    private static void addDir(java.util.zip.ZipOutputStream zos, File d, String prefix, int depth) {
        if (d == null || !d.isDirectory() || depth > 4) return;
        File[] fs;
        try { fs = d.listFiles(); } catch (Throwable t) { return; }
        if (fs == null) return;
        java.util.Arrays.sort(fs);
        for (int i = 0; i < fs.length; i++) {
            File f = fs[i];
            if (f == null) continue;
            String n = f.getName();
            if (n == null || n.length() == 0) continue;
            if (f.isDirectory()) {
                addDir(zos, f, prefix + n + "/", depth + 1);
                continue;
            }
            if (!f.isFile()) continue;
            String low = n.toLowerCase();
            boolean ok = low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg")
                    || low.endsWith(".webp") || low.endsWith(".mp3") || low.endsWith(".ogg")
                    || low.endsWith(".m4a");
            if (!ok) continue;
            addEntry(zos, f, prefix + n);
        }
    }

    /** 文件名消毒：桌宠名字里可能有 / : * 之类不能进文件名的字符。 */
    static String safeFileName(String s) {
        if (s == null) return "pet";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length() && sb.length() < 48; i++) {
            char c = s.charAt(i);
            if (c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"'
                    || c == '<' || c == '>' || c == '|' || c < 0x20) sb.append('_');
            else sb.append(c);
        }
        String r = sb.toString().trim();
        return r.length() == 0 ? "pet" : r;
    }

    /* ============================================================ 旧面板数据迁移 */

    /**
     * 把旧面板导入过的桌宠搬到插件里（一次性）。
     * 旧位置：<code>/data/data/com.imageline.FLM/files/pets/&lt;id&gt;/profile.json + images/ + audio/</code>。
     * 只读旧目录、只拷贝白名单目录里的图片/音频，拷完打一个 {@code .migrated} 标记不再重复。
     */
    public int migrateLegacy() {
        int n = 0;
        try {
            File old = new File(dataDir.getParentFile() == null ? "/" : "/data/data/com.imageline.FLM/files", "pets");
            /* dataDir 是 <...>/files/flm_packs/<id>/data，往上找回 files/ */
            old = new File("/data/data/com.imageline.FLM/files/pets");
            if (!old.isDirectory()) return 0;
            File mark = new File(dataDir, ".migrated_from_old_panel");
            if (mark.isFile()) return 0;
            File[] ds = old.listFiles();
            if (ds != null) {
                for (int i = 0; i < ds.length; i++) {
                    File src = ds[i];
                    if (!src.isDirectory()) continue;
                    File pf = new File(src, "profile.json");
                    if (!pf.isFile()) continue;
                    String id = "m" + src.getName();
                    File dst = new File(userRoot, id);
                    File img = new File(dst, "images");
                    File aud = new File(dst, "audio");
                    img.mkdirs();
                    aud.mkdirs();
                    copyDir(new File(src, "images"), img);
                    copyDir(new File(src, "audio"), aud);
                    String prof = readText(pf, 65536);
                    if (prof != null) writeText(new File(dst, "profile.json"), prof);
                    if (PetPack.load(dst, 'u').idle != null) n++;
                    else deleteDir(dst);
                }
            }
            writeText(mark, "ok " + System.currentTimeMillis());
        } catch (Throwable t) { }
        return n;
    }

    private void copyDir(File from, File to) {
        try {
            File[] fs = from.listFiles();
            if (fs == null) return;
            for (int i = 0; i < fs.length; i++) {
                File f = fs[i];
                if (!f.isFile()) continue;
                String n = f.getName().toLowerCase();
                if (!(n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")
                        || n.endsWith(".webp") || n.endsWith(".mp3") || n.endsWith(".ogg")
                        || n.endsWith(".m4a"))) continue;
                FileInputStream in = new FileInputStream(f);
                FileOutputStream out = new FileOutputStream(new File(to, f.getName()));
                try {
                    byte[] buf = new byte[8192];
                    int k;
                    while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
                } finally {
                    try { in.close(); } catch (Throwable t) { }
                    try { out.close(); } catch (Throwable t) { }
                }
            }
        } catch (Throwable t) { }
    }

    /* ============================================================ 扫描外部桌宠包 */

    /**
     * 在 /sdcard/Download 里找 .zip 桌宠包。
     *
     * <p>★ 为什么不敢"递归整个 Download"：这台设备的 /sdcard 是 FUSE，一次 stat/readdir 就要
     * 毫秒级，实测 Download 下 700 多个条目、三层就 2400+ 个文件 —— 全扫一遍要 2~3 秒，
     * 而插件 `data` op 的预算只有 1.5 秒（文件桥）/ 8 秒（面板），扫描直接把 op 拖超时，
     * 插件还会被标成"停用"（本轮踩到过）。所以：**只看 Download 第一层 + 几个约定目录，
     * 最多看 600 个条目**，结果由调用方缓存。
     */
    public static final int SCAN_MAX = 600;

    public JSONArray scanDownload() {
        JSONArray arr = new JSONArray();
        try {
            ArrayList<File> found = new ArrayList<File>();
            /* 只看这一层：不 stat、不递归。名字以 .zip 结尾就当候选，后面 pet.importPack
               解包时再校验（没有 pet.json 会明确报错），比"先扫盘再筛"快几十倍。 */
            pickZips(new File("/sdcard/Download"), found);
            String[] named = {"桌宠测试", "桌宠", "FLM插件", "插件"};
            for (int i = 0; i < named.length; i++) {
                pickZips(new File(new File("/sdcard/Download"), named[i]), found);
            }
            for (int i = 0; i < found.size() && i < 30; i++) {
                JSONObject o = new JSONObject();
                o.put("name", found.get(i).getName());
                o.put("file", found.get(i).getAbsolutePath());
                arr.put(o);
            }
        } catch (Throwable t) { }
        return arr;
    }

    private void pickZips(File d, ArrayList<File> out) {
        File[] fs;
        try { fs = d.listFiles(); } catch (Throwable t) { return; }
        if (fs == null) return;
        int n = 0;
        for (int i = 0; i < fs.length && n < SCAN_MAX; i++) {
            n++;
            String nm = fs[i].getName();
            if (nm == null || nm.length() < 5) continue;
            if (nm.charAt(0) == '.') continue;
            if (!nm.toLowerCase().endsWith(".zip")) continue;
            out.add(fs[i]);
            if (out.size() >= 30) return;
        }
    }

    /* ============================================================ 文件小工具 */

    public static String readText(File f, int max) {
        try {
            if (f == null || !f.isFile()) return null;
            long len = f.length();
            if (len <= 0 || len > max) return null;
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) len);
            try {
                byte[] buf = new byte[8192];
                int k;
                while ((k = in.read(buf)) > 0) bos.write(buf, 0, k);
            } finally {
                try { in.close(); } catch (Throwable t) { }
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean writeText(File f, String s) {
        try {
            File p = f.getParentFile();
            if (p != null && !p.isDirectory()) p.mkdirs();
            FileOutputStream out = new FileOutputStream(f);
            try { out.write(s.getBytes("UTF-8")); } finally { try { out.close(); } catch (Throwable t) { } }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static byte[] readAll(InputStream in, long max) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long n = 0;
        int k;
        while ((k = in.read(buf)) > 0) {
            n += k;
            if (n > max) throw new Exception("单个文件太大");
            bos.write(buf, 0, k);
        }
        return bos.toByteArray();
    }

    private static long copy(InputStream in, File out, long max) throws Exception {
        long n = 0;
        FileOutputStream o = new FileOutputStream(out);
        try {
            byte[] buf = new byte[8192];
            int k;
            while ((k = in.read(buf)) > 0) {
                n += k;
                if (n > max) throw new Exception("单个文件太大");
                o.write(buf, 0, k);
            }
        } finally {
            try { o.close(); } catch (Throwable t) { }
        }
        return n;
    }

    public static void deleteDir(File d) {
        try {
            File[] fs = d.listFiles();
            if (fs != null) for (int i = 0; i < fs.length; i++) {
                if (fs[i].isDirectory()) deleteDir(fs[i]);
                else fs[i].delete();
            }
            d.delete();
        } catch (Throwable t) { }
    }
}
