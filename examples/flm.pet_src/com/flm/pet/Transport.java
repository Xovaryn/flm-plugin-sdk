package com.flm.pet;

import android.os.SystemClock;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 走带（transport）数据：**桌宠自己读 hook 写的那个小文件**，不再依赖宿主里的任何类。
 *
 * <h3>为什么这个类在插件里，不在宿主里</h3>
 * 以前走带是宿主的 {@code FlmTransport}（289 行）在轮询，桌宠通过 import 拿数据 ——
 * 于是"桌宠要用"这件事直接变成了"宿主里必须留着这段代码"，用户点名不许这样：
 * <b>插件的东西全在 7z 里，宿主里不许有只服务它的代码</b>。
 * 现在 hook 写的 {@code files/flm_transport.bin} 被当成**通用地基**（任何插件都能读），
 * 解析它的活跟着桌宠一起搬进 dex。
 *
 * <h3>数据格式（小端，32 字节；hook 侧已经在写，格式别改）</h3>
 * <pre>
 *  0  : "FLMT"（4 字节魔数）
 *  4  : u32 serial（单调递增；不涨 = hook 没在写）
 *  8  : double bpm
 *  16 : double beat
 *  24 : u32 flags（bit0 = 在播）
 *  28 : u32 pad
 * </pre>
 * Android 是小端，但 {@code DataInputStream} 默认大端 —— 这里一律走
 * {@link ByteBuffer#order(ByteOrder)} 显式按小端解，别用 DataInputStream。
 *
 * <h3>读法：一条后台线程，40ms 一次</h3>
 * <ul>
 *   <li><b>绝不每帧读文件</b>。tick 是 8~33ms，每次 tick 读盘等于自己给自己加 IO；
 *       这里 40ms 读 {@code 32} 字节（app 私有目录、页缓存命中，实测可忽略）。</li>
 *   <li>只读 32 字节：{@code RandomAccessFile.seek(0)+readFully}，读完就睡。</li>
 *   <li>{@code serial} 没变化 = 没有新记录 = 不更新 {@link #ts}，于是 {@link #live()} 自己会变假。</li>
 * </ul>
 *
 * <h3>判停</h3>
 * <ol>
 *   <li>{@code flags} bit0 = 0 → <b>立刻</b> {@code playing = 0}（hook 的 Play/Stop 钩子是硬事实）；</li>
 *   <li>bit0 = 1 但拍位 {@value #STOP_AFTER_HOOK_MS}ms 没动 → 也不信（引擎卡住/到末尾）；</li>
 *   <li>老 hook 写的是 24 字节、没有 {@code flags} → 只能靠"拍位在动"推，
 *       窗口放宽到 {@value #STOP_AFTER_GUESS_MS}ms。</li>
 * </ol>
 *
 * <h3>跳变（治"刚打开工程宠物乱播一轮"）</h3>
 * 两次记录之间拍位跳超过 {@link #JUMP_BEATS} 拍 = 拖播放头 / 换工程 / 刚载入，
 * <b>不更新"最后一次移动"时间</b>、也不计入"在动"，于是紧随其后的判定走"没在动"→ 回待机。
 * （依据：60ms 内 240 BPM 才走 0.24 拍，要跳 1.5 拍需要 1500 BPM 以上，正常播放不可能触发。）
 *
 * <h3>异常：全部吞掉</h3>
 * 文件不存在 / 权限不对 / 被删 / 被截断 / 魔数不对 —— 一律当"没有走带数据"（{@code bpm = 0}、{@code live() == false}），
 * <b>绝不抛给调用方</b>。桌宠绝不能因为读不到走带数据就不显示。
 */
public final class Transport {

    /* ============================================================ 对外字段（签名与旧的 FlmTransport 一致） */

    /** BPM；0 = 没有数据。 */
    public static volatile double bpm = 0;
    /** 当前拍位（拍，不是毫秒）。 */
    public static volatile double beat = 0;
    /** 1 = 在播，0 = 停。用 int 而不是 boolean：调用方到处都是 `!= 0` 的判断。 */
    public static volatile int playing = 0;
    /** 最后一次**成功读到新记录**的时刻（{@link SystemClock#uptimeMillis()}）；0 = 一次都没读到。 */
    public static volatile long ts = 0;

    /** 单次记录之间拍位跳变超过这么多拍 → 判为"定位/换工程"，不当作播放。 */
    public static final double JUMP_BEATS = 1.5;

    /* ============================================================ 内部常数 */

    /** hook 侧写的小文件名（位置由 {@link #resolvePipe(File)} 现算，不硬编码包名）。 */
    private static final String PIPE_NAME = "flm_transport.bin";
    /** 轮询间隔（ms）。40ms 是 v3 定的：hook 播放中 60ms 一条，40ms 读能把延迟压在"人看不出来"以内。 */
    private static final int POLL_MS = 40;
    /** 多久没读到新记录就 {@code live() == false}。和旧宿主一致（1.5 秒）。 */
    private static final long LIVE_MS = 1500;
    /** flags 说在播、拍位却这么久没动 → 判停。 */
    private static final int STOP_AFTER_HOOK_MS = 180;
    /** 老 hook（没有 flags）时的兜底窗口。 */
    private static final int STOP_AFTER_GUESS_MS = 400;
    /** 读不到/读坏了持续这么久才把对外字段清零（躲开 hook 写文件那一瞬的 0 长度）。 */
    private static final long VANISH_MS = 600;
    /** 完整记录长度。 */
    private static final int REC_LEN = 32;
    /** 老 hook 的记录长度（没有 flags）。 */
    private static final int REC_LEN_V2 = 24;

    /* ============================================================ 线程状态 */

    private static volatile boolean sRun = false;
    private static volatile Thread sThread = null;
    /**
     * 代数：每起一次 +1，读线程带着自己的代数跑，代数一变就退出。
     * 为什么不只用一个 boolean：{@code stop()} 之后立刻 {@code start()} 时，旧线程可能还没醒，
     * boolean 会被新 start 重新置真，于是**两条线程同时读同一个文件** —— 数据不会坏（都是 volatile 写），
     * 但那是白白多一倍 IO，而且这种"看起来没问题"的并发最难查。
     */
    private static volatile int sGen = 0;
    private static volatile File sFile = null;
    /** 路径解析出来了没有（排障用；false 时恒"没有数据"）。 */
    private static volatile boolean sResolved = false;

    /* ============================================================ 判定状态（只由读线程改） */

    private static volatile double sPrevBeat = -1;
    private static volatile long sPrevMove = 0;
    private static volatile long sMissAt = 0;

    /* ============================================================ 排障计数（只读给 json 用） */

    private static volatile long sReads = 0;
    private static volatile long sPushes = 0;
    private static volatile long sJumps = 0;
    private static volatile long sSerial = -1;

    private Transport() { }

    /* ============================================================ 起 / 停 */

    /**
     * 起一条后台线程读走带文件（**幂等**：重复调用只起一条）。
     *
     * <p>{@code dir} 是"搜索锚点"，不是精确路径 —— 传插件的数据目录
     * （{@code <files>/flm_packs/<包id>/data}）、包根（{@code <files>/flm_packs/<包id>}）、
     * 甚至 {@code <files>} 本身都能找到，因为 {@link #resolvePipe(File)} 会往上走。
     * 传 {@code null} / 找不到 → 不起线程，所有读口就是"没有数据"，桌宠照常显示。
     */
    public static void start(File dir) {
        synchronized (Transport.class) {
            try {
                if (sRun) return;                       /* 幂等 */
                File f = resolvePipe(dir);
                sFile = f;
                sResolved = (f != null);
                if (f == null) {
                    /* 连锚点都拿不到（老宿主 / 目录结构不认识）：安静地当"没数据" */
                    clearData();
                    return;
                }
                clearData();
                sRun = true;
                int gen = ++sGen;
                Thread t = new Thread(new Reader(gen), "flm-pet-transport");
                t.setDaemon(true);
                sThread = t;
                t.start();
            } catch (Throwable t) {
                /* 起不来就当没数据，绝不往外抛 */
                sRun = false;
                sThread = null;
                clearData();
            }
        }
    }

    /** 停掉后台线程并把数据清成"没有"（卸载插件 / 重载时用）。 */
    public static void stop() {
        synchronized (Transport.class) {
            try {
                sRun = false;
                sGen++;                                 /* 让现存线程（哪怕还睡着）当场作废 */
                Thread t = sThread;
                sThread = null;
                if (t != null) t.interrupt();           /* 打断 sleep，别让它再撑 1 秒 */
            } catch (Throwable t) { }
            try { clearData(); } catch (Throwable t) { }
        }
    }

    /* ============================================================ 读口 */

    /**
     * 数据新鲜 = 真的在喂。
     *
     * <p>"新鲜"的判据是**读到过新的 serial**（不是"文件存在"）：hook 停了、引擎关了、
     * 文件还在那里不动 —— 那都不算 live，调用方别拿它算动画，会越算越偏。
     */
    public static boolean live() {
        long t = ts;
        return t > 0 && (SystemClock.uptimeMillis() - t) < LIVE_MS;
    }

    /** 距今多久（毫秒）；一次都没读到返回 -1。 */
    public static long ageMs() {
        long t = ts;
        return t <= 0 ? -1 : (SystemClock.uptimeMillis() - t);
    }

    /**
     * 推算某一时刻的拍位。
     *
     * <p>不 live / 没在播 / 时间戳拿不到时返回 {@link #beat} 原值（不外推）——
     * 这条和老实现一模一样：停下以后还接着外推，拍位会自己往前爬，一恢复播放就成大跳变。
     *
     * @param nowMs {@link SystemClock#uptimeMillis()} 口径的时刻
     */
    public static double beatAt(long nowMs) {
        double b = beat;
        if (!live()) return b;
        if (playing == 0) return b;
        long t = ts;
        if (t <= 0) return b;
        double dt = nowMs - t;
        if (dt < 0) dt = 0;
        return b + dt * bpm / 60000.0;
    }

    /** 此刻的拍位（{@link SystemClock#uptimeMillis()} 口径）。 */
    public static double beatNow() {
        return beatAt(SystemClock.uptimeMillis());
    }

    /**
     * 排障快照（`pet.state` 的 {@code transport} 字段、自检页用）。
     *
     * <p>字段名沿用旧的那一份（面板和调试脚本认它），只是把"推送"换成了"读取"。
     * <b>不放完整路径</b>：这份 JSON 有可能被面板原样显示出来，路径里带的那种字样不该露给用户。
     */
    public static String json() {
        long age = ageMs();
        StringBuilder sb = new StringBuilder(200);
        sb.append("{\"bpm\":").append(num(bpm))
          .append(",\"beat\":").append(num(beat))
          .append(",\"playing\":").append(playing)
          .append(",\"live\":").append(live())
          .append(",\"age\":").append(age)
          .append(",\"ageMs\":").append(age)
          .append(",\"serial\":").append(sSerial)
          .append(",\"reads\":").append(sReads)
          .append(",\"pushes\":").append(sPushes)
          .append(",\"jumps\":").append(sJumps)
          .append(",\"pipe\":").append(sResolved)
          .append('}');
        return sb.toString();
    }

    /** 读到过几条新记录（排障用：不涨 = 没在喂）。 */
    public static long reads() { return sReads; }

    /** 定下的走带文件（可能是 null；排障用）。 */
    public static File pipeFile() { return sFile; }

    /* ============================================================ 路径：不硬编码包名 */

    /**
     * 从锚点往上找 hook 写的那个文件。**整段不出现任何包名**，靠结构认。
     *
     * <p>插件目录的形状是 {@code <…>/files/flm_packs/<包id>/data}：
     * 从数据目录往上要**三级**才到 {@code files/}，从包根往上要两级 —— 层级数写成常数就会错，
     * 所以这里不数层级，改成"往上找"：
     * <ol>
     *   <li>文件已经存在（hook 在写）→ 直接用它，最可靠；</li>
     *   <li>往上找 {@code files} 目录（里面装着 {@code flm_packs}）；</li>
     *   <li>往上找 {@code flm_packs} 目录，它的父级就是 {@code files}；</li>
     *   <li>实在没有 {@code flm_packs}（还没装过任何插件包）→ 见到名为 {@code files} 的祖先就用它。</li>
     * </ol>
     * 都不成立返回 {@code null}（= 没数据），不去猜一个可能写坏别处的路径。
     */
    private static File resolvePipe(File anchor) {
        if (anchor == null) return null;
        File a = anchor.getAbsoluteFile();

        /* ⓪ 插件自己的泵（backend/transport.js）：写在 data 目录里，优先级最高。
           为什么先认它：宿主那段泵把 libFLM.so 的函数地址写死成 4.10.19 的常数，
           5.0.3 上永久失效（文件根本不生成）；采样器搬进插件以后，这份才是活的。
           老宿主（没有 backend 能力）时它不会出现，①②③ 那条老路照旧兜底。 */
        File own = new File(a, PIPE_NAME);
        if (own.isFile()) return own;

        /* ① 已经在写：从锚点一路往上找同名文件 */
        File d = a;
        for (int i = 0; i < 8 && d != null; i++) {
            File c = new File(d, PIPE_NAME);
            if (c.isFile()) return c;
            d = d.getParentFile();
        }

        /* ② / ③ / ④ 结构识别：只认目录名，不认包名 */
        boolean sawFiles = false;
        File files = null;
        d = a;
        for (int i = 0; i < 8 && d != null; i++) {
            String n = d.getName();
            if ("flm_packs".equals(n)) {
                File up = d.getParentFile();
                if (up != null) return prefer(up, own);
            }
            if ("files".equals(n)) {
                if (new File(d, "flm_packs").isDirectory()) return prefer(d, own);
                if (!sawFiles) { sawFiles = true; files = d; }
            }
            d = d.getParentFile();
        }
        if (sawFiles && files != null) return prefer(files, own);
        /* 连 files/ 都认不出来（包被搬到别的目录结构里）：盯插件自己那份 ——
           它由 backend 现造，比"猜一个可能写坏别处的路径"安全。 */
        return own;
    }

    /**
     * 两条路径都认时的取舍：**谁现在真的有文件就用谁**，两个都没有就盯插件自己那份。
     *
     * <p>为什么不能直接优先老位置：5.0.3 上宿主那段泵永久失效，{@code files/flm_transport.bin}
     * 永远不会出现；盯死它 = 插件自己写的记录一条也读不到（这正是这次要修的 bug）。
     * 反过来也不能无条件优先自己的：老宿主上没有 backend，自己那份永远不出现，
     * 那就得回到宿主写的老位置去读。
     */
    private static File prefer(File legacyDir, File own) {
        File legacy = new File(legacyDir, PIPE_NAME);
        if (legacy.isFile()) return legacy;
        return own;
    }

    /* ============================================================ 后台读线程 */

    /** 单线程、40ms 一轮。整轮包在 try/catch 里：**任何异常都只让它退避重试**。 */
    private static final class Reader implements Runnable {
        private final int gen;

        Reader(int gen) { this.gen = gen; }

        public void run() {
            byte[] buf = new byte[REC_LEN];
            ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
            RandomAccessFile raf = null;
            long lastSerial = -1;
            long sleep = POLL_MS;
            while (gen == sGen) {
                try {
                    File f = sFile;
                    if (f == null) break;
                    if (raf == null) raf = new RandomAccessFile(f, "r");
                    long len = raf.length();
                    if (len >= REC_LEN) {
                        raf.seek(0);
                        raf.readFully(buf, 0, REC_LEN);
                        if (isMagic(buf)) {
                            int serial = bb.getInt(4);
                            if (serial != lastSerial) {
                                lastSerial = serial;
                                sSerial = serial;
                                sMissAt = 0;
                                accept(bb.getDouble(8), bb.getDouble(16), bb.getInt(24));
                                sReads++;
                            }
                            /* serial 没变 = hook 没写新记录：什么都不做（ts 不更新 → live 自己变假） */
                        } else {
                            /* 魔数不对：不是我们的文件（或被覆盖了）→ 当没数据 */
                            lastSerial = -1;
                            miss();
                        }
                    } else if (len >= REC_LEN_V2) {
                        /* 老 hook（v2）写 24 字节，没有 flags —— 只能靠"拍位在动"推 */
                        raf.seek(0);
                        raf.readFully(buf, 0, REC_LEN_V2);
                        if (isMagic(buf)) {
                            int serial = bb.getInt(4);
                            if (serial != lastSerial) {
                                lastSerial = serial;
                                sSerial = serial;
                                sMissAt = 0;
                                accept(bb.getDouble(8), bb.getDouble(16), -1);
                                sReads++;
                            }
                        } else {
                            lastSerial = -1;
                            miss();
                        }
                    } else {
                        /* 0..23：hook 刚 O_TRUNC 完还没写完 32 字节的那一瞬，跳过这一轮就好 */
                        miss();
                    }
                    sleep = POLL_MS;
                } catch (Throwable e) {
                    /* 文件还没被 hook 创建 / 被删 / 权限不对：**退避重试**。
                       别每 40ms 抛一次 FileNotFoundException —— ART 里造异常比读文件贵得多，
                       而"hook 没接上"是常态（旧 APK / 没装插件的机器）。 */
                    closeQuietly(raf);
                    raf = null;
                    sleep = Math.min(1000, sleep + 100);
                    miss();
                }
                sleepQuietly(sleep);
            }
            closeQuietly(raf);
        }
    }

    /**
     * 一条记录的处理（**唯一**改对外字段的地方）。
     *
     * @param flagsIn {@code flags} 原值；{@code < 0} = 老 hook，没有这个字段
     */
    private static void accept(double bpmIn, double beatIn, int flagsIn) {
        long now = SystemClock.uptimeMillis();
        try {
            /* 合理性检查：换工程/切 BPM 的一瞬间引擎会给 NaN 或 0，收进来会污染后面所有换算
               （拍位一旦变 NaN，取模全是 NaN，桌宠就定格了 —— 这种"看起来只是不动了"最难查） */
            if (Double.isNaN(bpmIn) || Double.isInfinite(bpmIn) || bpmIn <= 0.5 || bpmIn > 1000.0) return;
            if (Double.isNaN(beatIn) || Double.isInfinite(beatIn) || beatIn < 0 || beatIn > 1.0e9) return;

            boolean first = sPrevBeat < 0;
            double ad = first ? 0 : Math.abs(beatIn - sPrevBeat);
            boolean jump = !first && ad > JUMP_BEATS;
            boolean moved = !first && ad > 1e-9 && !jump;
            if (moved) sPrevMove = now;
            if (jump) sJumps++;
            sPrevBeat = beatIn;

            int hook = (flagsIn < 0) ? -1 : (flagsIn & 1);
            int pl;
            if (jump && hook != 1) {
                pl = 0;                                  /* 定位/换工程：就算"刚动过"也不当播放 */
            } else if (hook == 1) {
                pl = (now - sPrevMove > STOP_AFTER_HOOK_MS) ? 0 : 1;
            } else if (hook == 0) {
                pl = 0;                                  /* 钩子说停 → 立刻停 */
            } else {
                pl = (now - sPrevMove > STOP_AFTER_GUESS_MS) ? 0 : 1;
            }

            bpm = bpmIn;
            beat = beatIn;
            playing = pl;
            ts = now;
            sPushes++;
        } catch (Throwable t) {
            /* 单条记录坏了就丢掉，别影响下一轮 */
        }
    }

    /** 这一轮没读到有效记录：短暂的（写文件中/被截断）不动数据，持续久了才真的清空。 */
    private static void miss() {
        long now = SystemClock.uptimeMillis();
        long at = sMissAt;
        if (at == 0) { sMissAt = now; return; }
        if (now - at >= VANISH_MS) {
            sSerial = -1;
            clearData();
            sMissAt = now;
        }
    }

    /** 把数据清成"没有"：调用方看到的就是 {@code bpm = 0} / {@code live() == false}。 */
    private static void clearData() {
        bpm = 0;
        beat = 0;
        playing = 0;
        ts = 0;
        sPrevBeat = -1;
        sPrevMove = 0;
        sSerial = -1;
    }

    /* ============================================================ 小工具 */

    private static boolean isMagic(byte[] b) {
        return b[0] == 'F' && b[1] == 'L' && b[2] == 'M' && b[3] == 'T';
    }

    /** JSON 里的数：NaN / Infinity 写 0（JSON 没有这两种值，写了就整段解析失败）。 */
    private static String num(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "0";
        return String.valueOf(v);
    }

    private static void closeQuietly(RandomAccessFile f) {
        if (f == null) return;
        try { f.close(); } catch (Throwable t) { }
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (Throwable t) { }
    }
}
