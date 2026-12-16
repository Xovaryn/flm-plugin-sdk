package com.flm.pet;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

/**
 * 一个桌宠包（pet.json 解析出来的运行期模型）。
 *
 * <p>格式**照抄旧面板那套**（`桌宠包创作指南.md`），扩展了两处：
 * <ul>
 *   <li><b>帧数不设上限</b>：旧实现把 8 帧写死在好几处（`playFrames` 上限、`for i&lt;8`、
 *       `AnimationDrawable` 一次性建 8 个 BitmapDrawable）。现在帧数从盘上数个出来，
 *       想要 24 / 60 / 300 帧都行 —— 内存靠 {@link FrameCache} 按需解码 + LRU 压住。</li>
 *   <li><b>动画表达式</b>：`animation.expr`（见 {@link Expr}）。写了表达式就以它为准，
 *       没写才用"拍位 → 帧"的映射。</li>
 * </ul>
 *
 * <h3>拍位 ↔ 帧 的明确规则（用户点名要的"哪一拍是哪一帧"）</h3>
 * <pre>
 *   beatsPerLoop  B  每轮动画占几拍（默认 2）
 *   playFrames    N  一轮播几帧（默认 = 实际帧数）
 *   第 n 帧（0 基）从拍位   B * n / N   开始，持续 B / N 拍
 *   取帧：phase = (beat mod B) / B;  idx = floor(phase * N);  再按 loopMode 映射成实际帧号
 * </pre>
 * 所以"第 0 帧在第一拍、第 4 帧在第二拍"这种关系是**可算的、确定的**：
 * 插件设置页的「拍位表」就是把这张表按当前包打印出来。
 */
public final class PetPack {

    public String id = "";
    /** 来源：b = 插件包自带，u = 用户导入，m = 从旧面板迁移。 */
    public char origin = 'u';
    public String name = "桌宠";
    public String author = "";
    /** static / frames / auto */
    public String type = "frames";

    /** 素材根目录（含 pet.json 与 images/）。 */
    public File dir;
    /** 待机图 / 拖动图 / 挣脱图 / 挣脱音效 所在目录（宠物根，**与 clip 无关**）。 */
    public File imagesDir;
    /**
     * 当前 clip 的帧图目录。
     *
     * <p>★ 为什么和 {@link #imagesDir} 分开：一个包现在可以带**多套动画**（{@link Clip}），
     * 每套动画在各自的子目录里（`clips/&lt;id&gt;/frame_1..N.png`），而待机图、拖动图、
     * 挣脱图是**整个宠物共用**的（放在宠物根 `images/`）。以前两者是同一个目录，
     * 加多 clip 之后必须拆开，否则换 clip 会把待机图也一起换掉。
     */
    public File frameDir;
    /** 待机图（可能为 null）。每套动画可以有自己的，没有就回落到宠物根的。 */
    public File idle;
    /** 宠物根的待机图（切 clip 时的回落目标）。 */
    public File rootIdle;
    public File drag;
    public File escapeAudio;

    /** 普通动画帧（磁盘顺序）；可能为空（static）。 */
    public String[] frames = new String[0];
    /** 挣脱帧。 */
    public String[] escapeFrames = new String[0];
    /**
     * 拖动时的替换帧 <code>drag_1..N</code>（Q5）。有它就按固定速度循环播，
     * 没有才退回 {@link #drag} 那张静态图。
     */
    public String[] dragFrames = new String[0];
    /** 拖动替换帧的每帧毫秒 —— **不跟 BPM**（用户原话：拖动时用固定速度）。 */
    public int dragFrameMs = 110;

    /**
     * 播放位 → 实际帧下标 的**预计算映射表**（Q1）。
     *
     * <p>为什么要有这张表：以前每一帧都要走 {@link #mapFrame(int)} 里的
     * forward/reverse/pingpong/random 分支（还有一次 64 位乘法取模），60fps 下就是每帧
     * 几十条无用指令，而且**一旦 loopMode 写错，表现是"动画丢帧/跳帧"极难查**。
     * 现在映射在 {@code load()} 里一次算完，播放路径只剩一次数组取值。
     */
    public int[] seq = new int[0];

    public int playFrames = 0;          /* 0 = 用 frames.length */
    public double beatsPerLoop = 2.0;
    public int frameMs = 0;             /* >0 = 不跟 BPM，固定毫秒 */
    public String loopMode = "forward";
    public String exprSrc = "";
    public Expr.Stmt expr;              /* 编译产物，可能为 null */

    public double breatheAmp = 0, breatheMs = 800;
    public double floatAmp = 0, floatMs = 1000;
    public double swayAmp = 0, swayMs = 1200;
    public boolean bpmSync = false;

    public int escapeLoopMs = 0;        /* 0 = 用 frames*perFrame */
    public boolean escapeAuto = false;
    public double escapeDragSec = 6;
    public int escapeLoops = 1;
    public double escapeShakeAmp = 0, escapeShakeMs = 300;

    /** 解析失败原因（给设置页显示）。 */
    public String err = "";

    /* ============================================================ 多套动画（clip） */

    /**
     * 一个包里的一套动画（"播放工程"）。
     *
     * <p>为什么要有它：以前一个桌宠包 = 一套 8 帧循环，想换动作只能换包。用户要的是
     * 「一个包带多套动作，在面板里挑着播」，所以把"用哪些帧 / 几拍一轮 / 循环方式 /
     * 表达式"这组参数抽出来变成 clip；宠物本身（待机图、拖动图、挣脱图、作者）仍然共用。
     *
     * <p>兼容性：`pet.json` 里**没有** `clips` 字段时，`buildClips()` 会用老的
     * `images/frame_1..N` 自动合成一个 clip（id 为空）—— 老包一个字节都不用改。
     */
    public static final class Clip {
        /** 稳定 id（存设置用）；老单动画包为空串。 */
        public String id = "";
        public String name = "";
        /** 帧图目录。 */
        public File imagesDir;
        /** 这套动画自己的待机图（没有就沿用宠物根的）。 */
        public File idle;
        /** 缩略图（没有就用第一帧）。 */
        public File thumb;
        public String[] frames = new String[0];
        public int playFrames = 0;
        public double beatsPerLoop = 2;
        public int frameMs = 0;
        public String loopMode = "forward";
        public String exprSrc = "";
        /** 播放位 → 实际帧下标（同 {@link PetPack#seq}，每套动画各一份）。 */
        public int[] seq = new int[0];

        public int playCount() {
            int n = playFrames > 0 ? playFrames : frames.length;
            return n <= 0 ? 0 : n;
        }

        /** 缩略图的绝对路径（给面板用）；没有图返回空串。 */
        public String thumbPath() {
            if (thumb != null) return thumb.getAbsolutePath();
            if (frames.length > 0 && imagesDir != null) return new File(imagesDir, frames[0]).getAbsolutePath();
            if (idle != null) return idle.getAbsolutePath();
            return "";
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("name", name);
                o.put("img", thumbPath());
                o.put("n", frames.length);
                o.put("play", playCount());
                o.put("bpl", beatsPerLoop);
                o.put("loop", loopMode);
            } catch (Throwable t) { }
            return o;
        }
    }

    public Clip[] clips = new Clip[0];
    /** 当前播第几套（0 起）。 */
    public int activeClip = 0;

    public Clip clip() {
        return (activeClip >= 0 && activeClip < clips.length) ? clips[activeClip] : null;
    }

    /** 当前 clip 的 id（老包返回空串）。 */
    public String clipId() {
        Clip c = clip();
        return c == null ? "" : c.id;
    }

    /** 按 id 找 clip 下标；找不到返回 -1。 */
    public int clipIndexById(String id) {
        if (id == null || id.length() == 0) return clips.length > 0 ? 0 : -1;
        for (int i = 0; i < clips.length; i++) if (id.equals(clips[i].id)) return i;
        return -1;
    }

    /**
     * 切到第 i 套动画：把它的参数**刷到 PetPack 自己的活动字段上**。
     *
     * <p>为什么刷到外层而不是让所有调用点都改成 `pack.clip().frames`：
     * 播放路径（`playFile` / `seqAt` / `playCount` / `frameIntervalMs`）被 PetLayer 的
     * tick 每帧调好几次，把"解引用两层"塞进那条路径纯属浪费；切 clip 是低频事件
     * （用户点一下），刷一次就够，播放路径一行都不用改。
     */
    public void setClip(int i) {
        int n = clips.length;
        if (n == 0) return;
        if (i < 0 || i >= n) i = 0;
        activeClip = i;
        Clip c = clips[i];
        frames = c.frames;
        frameDir = c.imagesDir;
        playFrames = c.playFrames;
        beatsPerLoop = c.beatsPerLoop;
        frameMs = c.frameMs;
        loopMode = c.loopMode;
        exprSrc = c.exprSrc;
        idle = c.idle != null ? c.idle : (rootIdle != null ? rootIdle : idle);
        buildSeq();
        c.seq = seq;
        expr = null;
        if (exprSrc != null && exprSrc.trim().length() > 0) {
            try { expr = Expr.compile(exprSrc); } catch (Throwable t) {
                expr = null;
                err = (err.length() > 0 ? err + "；" : "") + "表达式：" + t.getMessage();
            }
        }
    }

    public int frameCount() { return frames.length; }

    public int playCount() {
        int n = playFrames > 0 ? playFrames : frames.length;
        return n <= 0 ? 0 : n;
    }

    /** 一轮动画时长（毫秒）；bpm 未知时按 120 算。 */
    public long loopMs(double bpm) {
        if (frameMs > 0) return (long) frameMs * Math.max(1, playCount());
        double b = bpm > 0 ? bpm : 120.0;
        return (long) Math.max(1, Math.round(beatsPerLoop * 60000.0 / b));
    }

    /**
     * 当前这一轮里"每一帧应该占多少毫秒"（Q1 的 tickMs 用它）。
     *
     * <p>tick 间隔 = 这个值的 8..33ms 夹取（见 PetLayer）。为什么不是固定 16ms：
     * 8 帧 2 拍在 120BPM 下每帧 125ms，60fps 去刷一个 8fps 的动画纯属白烧 CPU；
     * 反过来 300 帧 2 拍时每帧只有 4ms，夹到 8ms 也比 16ms 更跟得上。
     */
    public int frameIntervalMs(double bpm) {
        int n = playCount();
        if (n <= 0) return 33;
        long per = loopMs(bpm) / n;
        return (int) (per <= 0 ? 1 : per);
    }

    /**
     * 播放位 → 实际帧下标。表没建出来（比如空包）时返回 0，绝不抛异常 ——
     * 这条路径在一帧里会被调好几次，任何 try/catch 都是浪费。
     */
    public int seqAt(int playPos) {
        int n = seq.length;
        if (n <= 0) return 0;
        int i = playPos % n;
        if (i < 0) i += n;
        return seq[i];
    }

    /** 播放位 → 帧文件（null = 没有这一帧）。 */
    public File playFile(int playPos) {
        return frameFile(seqAt(playPos));
    }

    /**
     * 把 loopMode 展开成映射表。**只在 load() 里调一次**。
     *
     * <p>坑63 的原样搬过来：pingpong 的 span 必须是 2N-2，否则回程帧永远取不到。
     */
    private void buildSeq() {
        int n = playCount();
        int actual = frames.length;
        if (n <= 0 || actual <= 0) { seq = new int[0]; return; }
        int[] s = new int[n];
        int span = n * 2 - 2;
        if (span < 1) span = 1;
        for (int i = 0; i < n; i++) {
            int v;
            if ("reverse".equals(loopMode)) {
                v = n - 1 - i;
            } else if ("pingpong".equals(loopMode)) {
                int pos = i % span;
                v = (pos >= n) ? (span - pos) : pos;
            } else if ("random".equals(loopMode)) {
                /* 确定性打乱：同一个播放位永远同一张图（不要每帧乱跳） */
                v = (int) ((((long) i) * 2654435761L) >>> 8) % n;
            } else {
                v = i;
            }
            int m = v % actual;
            if (m < 0) m += actual;
            s[i] = m;
        }
        seq = s;
    }

    /** 把一轮里的第 idx（0..playCount-1）个**播放位**映射成实际帧下标（0 基）。 */
    public int mapFrame(int idx) {
        return seqAt(idx);
    }

    /** 实际帧文件（可能为 null）。 */
    public File frameFile(int actualIdx) {
        if (actualIdx < 0 || actualIdx >= frames.length) return null;
        File base = frameDir != null ? frameDir : imagesDir;
        return base == null ? null : new File(base, frames[actualIdx]);
    }

    public File escapeFile(int i) {
        if (i < 0 || i >= escapeFrames.length) return null;
        return new File(imagesDir, escapeFrames[i]);
    }

    public JSONObject toBriefJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("name", name);
            o.put("author", author);
            o.put("type", type);
            o.put("frames", frames.length);
            o.put("playFrames", playCount());
            o.put("beatsPerLoop", beatsPerLoop);
            o.put("frameMs", frameMs);
            o.put("loopMode", loopMode);
            o.put("escape", escapeFrames.length);
            o.put("drag", dragFrames.length > 0 ? dragFrames.length : (drag == null ? 0 : 1));
            o.put("dragFrameMs", dragFrameMs);
            o.put("expr", exprSrc);
            o.put("origin", String.valueOf(origin));
            o.put("err", err);
            o.put("clips", clips.length);
            o.put("clip", clipId());
        } catch (Throwable t) { }
        return o;
    }

    /* ============================================================ 解析 */

    public static PetPack load(File dir, char origin) {
        PetPack p = new PetPack();
        p.dir = dir;
        p.origin = origin;
        p.id = dir.getName();
        p.imagesDir = new File(dir, "images");
        if (!p.imagesDir.isDirectory()) p.imagesDir = dir;     /* 允许不分 images/ 子目录 */
        p.frameDir = p.imagesDir;
        try {
            File jf = new File(dir, "pet.json");
            String txt = Store.readText(jf, 65536);
            if (txt == null || txt.trim().length() == 0) {
                /* 旧面板迁移过来的没有 pet.json，只有 profile.json */
                File pf = new File(dir, "profile.json");
                String pt = Store.readText(pf, 65536);
                if (pt == null) { p.err = "没有 pet.json"; return p; }
                p.fromProfileJson(new JSONObject(pt));
            } else {
                p.fromPetJson(new JSONObject(txt));
            }
        } catch (Throwable t) {
            p.err = String.valueOf(t.getMessage());
        }
        p.scanAssets();
        p.rootIdle = p.idle;
        p.buildClips();
        p.setClip(0);
        if (p.idle == null && p.frames.length > 0) p.idle = p.frameFile(0);
        if (p.idle == null && p.err.length() == 0) p.err = "缺少待机图";
        return p;
    }

    private void fromPetJson(JSONObject o) {
        name = o.optString("name", name);
        author = o.optString("author", "");
        type = o.optString("type", "frames");
        clipJson = o.optJSONArray("clips");
        /* ★ clips 里的每一条可以只写"跟默认不一样"的那几项，所以默认值在这里先读一遍；
           没写 clips 的老包就靠这一份 animation 撑起唯一的那套动画。 */
        JSONObject a = o.optJSONObject("animation");
        if (a != null) {
            playFrames = a.optInt("playFrames", a.optInt("frames", 0));
            beatsPerLoop = a.has("beatsPerLoop") ? a.optDouble("beatsPerLoop", 2)
                    : a.optDouble("barsPerLoop", 2);
            if (!(beatsPerLoop > 0)) beatsPerLoop = 2;
            frameMs = a.optInt("frameMs", 0);
            loopMode = a.optString("loopMode", "forward");
            exprSrc = a.optString("expr", "");
            /* 拖动替换帧的速度：包可以自己写，默认 110ms/帧（不跟 BPM，见 Q5） */
            dragFrameMs = (int) Math.max(40, Math.min(1000, a.optInt("dragFrameMs", 110)));
            bpmSync = a.optBoolean("bpmSync", false);
            breatheAmp = js(a, "breathe", "amp", 0);
            breatheMs = js(a, "breathe", "periodMs", 800);
            floatAmp = js(a, "float", "amp", 0);
            floatMs = js(a, "float", "periodMs", 1000);
            swayAmp = js(a, "sway", "amp", 0);
            swayMs = js(a, "sway", "periodMs", 1200);
        }
        JSONObject e = o.optJSONObject("escape");
        if (e != null) {
            escapeDragSec = e.optDouble("dragSec", 6);
            escapeAuto = e.optBoolean("autoDuration", false);
            escapeLoops = Math.max(1, e.optInt("loops", 1));
            double sec = e.optDouble("durationSec", 0);
            if (sec > 0) escapeLoopMs = (int) (sec * 1000);
            escapeShakeAmp = js(e, "shake", "amp", 0);
            escapeShakeMs = js(e, "shake", "periodMs", 300);
        }
    }

    /** 旧面板的 profile.json（迁移用）：字段名不同，语义一致。 */
    private void fromProfileJson(JSONObject o) {
        name = o.optString("name", name);
        author = o.optString("author", "");
        int typeI = o.optInt("type", 1);
        type = typeI == 0 ? "static" : (typeI == 2 ? "auto" : "frames");
        playFrames = o.optInt("playFrames", 0);
        beatsPerLoop = Math.max(1, o.optInt("animBars", 2));
        int lm = o.optInt("loopMode", 0);
        loopMode = lm == 1 ? "reverse" : (lm == 2 ? "pingpong" : (lm == 3 ? "random" : "forward"));
        breatheAmp = o.optInt("breatheAmp", 0);
        breatheMs = o.optInt("breatheMs", 800);
        floatAmp = o.optInt("floatAmp", 0);
        floatMs = o.optInt("floatMs", 1000);
        swayAmp = o.optInt("swayAmp", 0);
        swayMs = o.optInt("swayMs", 1200);
        bpmSync = o.optBoolean("bpmSync", false);
        escapeAuto = o.optBoolean("escapeAuto", false);
        escapeDragSec = o.optInt("escapeDragSec", 6);
        escapeLoops = Math.max(1, o.optInt("escapeLoops", 1));
        escapeLoopMs = o.optInt("escapeTotalMs", 0);
        escapeShakeAmp = o.optInt("escapeShakeAmp", 0);
        escapeShakeMs = o.optInt("escapeShakeMs", 300);
        /* 旧包没有 expr；给一个等价的拍位映射即可 */
        type = type.length() == 0 ? "frames" : type;
    }

    private static double js(JSONObject parent, String obj, String key, double def) {
        try {
            JSONObject o = parent.optJSONObject(obj);
            if (o == null) return def;
            return o.optDouble(key, def);
        } catch (Throwable t) { return def; }
    }

    /** 数素材：按约定名（frame_1..N / escape_1..N / drag_1..N）或 pet.json 里显式给的列表。 */
    private void scanAssets() {
        if (imagesDir == null || !imagesDir.isDirectory()) return;
        File f0 = new File(imagesDir, "idle.png");
        if (f0.isFile()) idle = f0;
        else {
            File f1 = new File(imagesDir, "idle.jpg");
            if (f1.isFile()) idle = f1;
        }
        File d0 = new File(imagesDir, "drag.png");
        if (d0.isFile()) drag = d0;
        else {
            File d1 = new File(imagesDir, "drag.jpg");
            if (d1.isFile()) drag = d1;
            else {
                File d2 = new File(imagesDir, "drag.webp");
                if (d2.isFile()) drag = d2;
            }
        }

        /* 挣脱帧（全宠物共用，跟 clip 无关） */
        String[] byEsc = numbered(imagesDir, "escape_");
        String[] byTuozheng = numbered(imagesDir, "挣脱");
        if (byEsc.length == 0) byEsc = byTuozheng;
        escapeFrames = byEsc;
        /* ★ 拖动替换帧（Q5）：老版本 pack.drag 字段一直在，但**从来没用过**。
           drag_1..N 存在就按固定速度循环播（比一张静态图生动得多），
           没有才退回 drag.png 那张静态图。 */
        dragFrames = numbered(imagesDir, "drag_");

        File a0 = new File(dir, "audio/escape.mp3");
        if (a0.isFile()) escapeAudio = a0;
        else {
            File[] list = new File(dir, "audio").listFiles();
            if (list != null) for (int i = 0; i < list.length; i++) {
                String n = list[i].getName().toLowerCase();
                if (n.endsWith(".mp3") || n.endsWith(".ogg") || n.endsWith(".m4a")) {
                    escapeAudio = list[i];
                    break;
                }
            }
        }
    }

    /** `pet.json` 里原始的 clips 数组（可能为 null）。 */
    private JSONArray clipJson;

    /**
     * 建 clips 表：有 `clips` 字段就按它读，没有就用老的 `images/frame_1..N` 合成一条。
     *
     * <p>每条 clip 支持的字段（都从顶上那个 `animation` 里继承默认值，只写不一样的就够）：
     * <pre>
     *   id           稳定标识（存设置用，改名不影响已选的动画）；缺省 = 目录名
     *   name         面板上显示的名字
     *   dir          帧图目录，相对宠物根；缺省 = clips/&lt;id&gt;
     *   playFrames   一轮播几帧         beatsPerLoop  一轮几拍
     *   frameMs      固定毫秒（不跟 BPM）  loopMode      forward/reverse/pingpong/random
     *   expr         动画表达式          thumb         缩略图，相对宠物根
     * </pre>
     */
    private void buildClips() {
        java.util.ArrayList<Clip> out = new java.util.ArrayList<Clip>();
        if (clipJson != null && clipJson.length() > 0) {
            for (int i = 0; i < clipJson.length(); i++) {
                JSONObject co = clipJson.optJSONObject(i);
                if (co == null) continue;
                Clip c = new Clip();
                String cid = co.optString("id", "");
                String rel = co.optString("dir", "");
                if (cid.length() == 0) {
                    cid = rel.length() > 0 ? new File(rel).getName() : ("c" + i);
                }
                c.id = cid;
                c.name = co.optString("name", cid);
                File d = rel.length() > 0 ? new File(dir, rel) : new File(new File(dir, "clips"), cid);
                if (!d.isDirectory()) d = new File(dir, cid);
                c.imagesDir = d.isDirectory() ? d : imagesDir;
                File ci = new File(c.imagesDir, "idle.png");
                if (ci.isFile()) c.idle = ci;
                String th = co.optString("thumb", "");
                if (th.length() > 0) {
                    File tf = new File(dir, th);
                    if (tf.isFile()) c.thumb = tf;
                }
                if (c.thumb == null) {
                    File tf = new File(c.imagesDir, "thumb.png");
                    if (!tf.isFile()) tf = new File(c.imagesDir, "thumb.jpg");
                    if (tf.isFile()) c.thumb = tf;
                }
                /* ★ 每套动画**默认播自己实际有的帧数**，不继承顶上 `animation.playFrames`。
                   继承会出事：根上写着 8、这套只有 6 张图，于是 playCount=8、
                   buildSeq 把第 7/8 个播放位折回第 1/2 张（`v % actual` 兜住了不会崩，
                   但观感是"一 Demo 有两帧卡一下"）。真机上就是这么发现的。
                   想要"8 张图只播前 5 张"这种裁剪，在那套里显式写 playFrames 就行。 */
                c.playFrames = co.optInt("playFrames", 0);
                c.beatsPerLoop = co.has("beatsPerLoop") ? co.optDouble("beatsPerLoop", beatsPerLoop)
                        : beatsPerLoop;
                if (!(c.beatsPerLoop > 0)) c.beatsPerLoop = 2;
                c.frameMs = co.optInt("frameMs", frameMs);
                c.loopMode = co.optString("loopMode", loopMode);
                c.exprSrc = co.has("expr") ? co.optString("expr", "") : exprSrc;
                c.frames = numbered(c.imagesDir, "frame_");
                if (c.frames.length == 0) c.frames = numbered(c.imagesDir, "帧");
                out.add(c);
            }
        }
        if (out.isEmpty()) {
            /* 老包 / 单动画包：就用宠物根的 images/frame_1..N */
            Clip c = new Clip();
            c.id = "";
            c.name = name;
            c.imagesDir = imagesDir;
            c.playFrames = playFrames;
            c.beatsPerLoop = beatsPerLoop;
            c.frameMs = frameMs;
            c.loopMode = loopMode;
            c.exprSrc = exprSrc;
            c.frames = numbered(imagesDir, "frame_");
            out.add(c);
        }
        clips = out.toArray(new Clip[out.size()]);
    }

    /**
     * 数 "前缀N.扩展名" 的连续序列（1 起）。允许 png/jpg/jpeg/webp。
     *
     * <p>★ 2026-11-01 改：以前是「i 从 1 数到 2000，每个 i 试 4 个扩展名」——
     * 一个前缀最多 **8000 次 `File.isFile()`**，而 `scanAssets()` 要数三个前缀
     * （frame_ / escape_ / drag_），装两个桌宠就是 48000 次 stat。这些全发生在**主线程**的
     * `reload()` 里，于是"换桌宠"那一下会明显顿住，连带把同一帧起跑的淡入淡出也拖成卡顿
     * （用户报的「淡入淡出会跟后台处理东西抢，动画卡顿」就是这个）。
     *
     * <p>现在：**只 listFiles 一次**，把匹配前缀+纯数字+图片扩展名的条目收进 TreeMap，
     * 再按 1..N 取连续段。文件系统交互从 8000 次降到 1 次。
     *
     * <p>语义没变：仍然只认**从 1 开始连续**的编号（缺 3 就只认 1、2），
     * 仍然优先 png → jpg → jpeg → webp（同名不同扩展名时按这个顺序取）。
     */
    private String[] numbered(File dir, String prefix) {
        File[] fs = null;
        try { fs = dir == null ? null : dir.listFiles(); } catch (Throwable t) { }
        if (fs == null) return new String[0];
        final int pl = prefix.length();
        /* key = 编号，value = 文件名；同编号多扩展名时按 EXTS 的优先级保留第一个 */
        java.util.TreeMap<Integer, String> hit = new java.util.TreeMap<Integer, String>();
        for (int i = 0; i < fs.length; i++) {
            String nm = fs[i].getName();
            if (nm == null) continue;
            int len = nm.length();
            if (len <= pl + 1 || !nm.startsWith(prefix)) continue;
            int pri = extPriority(nm);
            if (pri < 0) continue;
            int dot = nm.lastIndexOf('.');
            if (dot <= pl) continue;
            int n;
            try { n = Integer.parseInt(nm.substring(pl, dot)); } catch (Throwable t) { continue; }
            if (n < 1 || n > 2000) continue;
            String old = hit.get(Integer.valueOf(n));
            if (old == null || extPriority(old) > pri) hit.put(Integer.valueOf(n), nm);
        }
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        for (int i = 1; i <= 2000; i++) {
            String v = hit.get(Integer.valueOf(i));
            if (v == null) break;                 /* 断号：后面的不要（和老语义一致） */
            out.add(v);
        }
        return out.toArray(new String[out.size()]);
    }

    /** 图片扩展名的优先级（越小越优先）；不是图片返回 -1。 */
    private static int extPriority(String name) {
        String s = name.toLowerCase();
        if (s.endsWith(".png")) return 0;
        if (s.endsWith(".jpg")) return 1;
        if (s.endsWith(".jpeg")) return 2;
        if (s.endsWith(".webp")) return 3;
        return -1;
    }

    /** 拍位表（给设置页/探针看"哪一拍是哪一帧"）。 */
    public JSONArray beatTable(double bpm) {
        JSONArray arr = new JSONArray();
        int n = playCount();
        if (n <= 0) return arr;
        double b = beatsPerLoop > 0 ? beatsPerLoop : 2;
        for (int i = 0; i < n; i++) {
            try {
                JSONObject o = new JSONObject();
                o.put("n", i);
                o.put("beat", Math.round(i * b / n * 1000.0) / 1000.0);
                o.put("ms", Math.round(i * b / n * 60000.0 / (bpm > 0 ? bpm : 120)));
                o.put("file", frames.length > 0 ? frames[mapFrame(i)] : "");
                arr.put(o);
            } catch (Throwable t) { }
        }
        return arr;
    }
}
