package com.flm.midiart;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/* MIDI 艺术生成器：黑白像素网格 → SMF 标准 MIDI 文件
 *
 * ★ 逐字移植自 工程/存档/水果娘面板_归档_20261101/java/PetMidiGenerator.java（197 行）。
 *   只改了两处：包名、PetLog → android.util.Log。算法、常量、注释全部原样保留 ——
 *   这个类是纯字节流拼装，任何"顺手重构"都可能改出 FLM 读不进去的文件。
 *
 * 黑像素 = 音符；**每个黑格一个音符**；
 * 行 0（顶部）→ noteHigh，行 rows-1（底部）→ noteLow */
public final class Gen {

    /** 像素块 [startRow, endRow] —— 现在恒为单行（见 alphaCap 上面的说明）。 */
    private static final class Block {
        int start, end;
        Block(int s, int e) { start = s; end = e; }
    }

    /**
     * 最多出多少个音符（= 多少个墨格）。超了就按"先丢最淡的"削。
     *
     * <p>★ 2026-11-11 修正：每个墨格都要有自己的音符，所以音符数 = 墨格数。
     * 2400 列 × 116 行全满会是 27 万个，必须封顶。
     */
    public static final int MAX_CELLS = 24000;

    /**
     * 算"留到哪一档 alpha"。返回值 = 阈值：只有 {@code 0 < alpha < 阈值} 的格子才出音符。
     *
     * <p>alpha 越小越实心（见 {@link Grid#toAlphaGrid}），所以从最淡的一档往回收，
     * 先丢抗锯齿边缘 —— 字形的骨干永远留着。两个入口（.mid 与导入）走同一个函数，
     * 保证"导出的 .mid"和"导进工程"逐音符一致。
     */
    static int alphaCap(int[][] alphaGrid, int cols, int rows) {
        int total = 0;
        int[] hist = new int[102];
        for (int c = 0; c < cols; c++) {
            int[] col = alphaGrid[c];
            if (col == null) continue;
            for (int r = 0; r < rows; r++) {
                int v = col[r];
                if (v > 0 && v <= 100) { hist[v]++; total++; }
            }
        }
        if (total <= MAX_CELLS) return 101;          /* 101 = 全收 */
        int acc = 0;
        for (int v = 1; v <= 100; v++) {
            acc += hist[v];
            if (acc > MAX_CELLS) return v;           /* 只留 alpha < v */
        }
        return 101;
    }

    /** 这一格要不要出音符。 */
    private static boolean ink(int alpha, int cap) {
        return alpha > 0 && alpha < cap;
    }

    /* alphaGrid[col][row]：0=无音符，1~100=透明度（力度 = (100-alpha)*127/100）。
     *
     * ★ 2026-11-11 修正（用户第 2 次验收："还是只有一点点描边"）：
     *   原来是**同列连续非 0 像素合并成一个块、块只出一个音符、音高取块顶那一行**。
     *   于是"笔画有多粗（竖着几个格子）"被整个丢掉，每个横向笔画塌成 1 个音高的一条线 ——
     *   画出来是字的骨架，看着就是"只显示了背光那一面 / 只有描边"。
     *   现在**每个墨格一个音符**：笔画几格厚就有几个音高，字才是实心的。
     *   生成 .mid 到 out */
    public static boolean generate(File out, int[][] alphaGrid, int cols, int rows,
                                   int noteLow, int noteHigh, int velocityBase,
                                   double secPerPixel, int bpm) {
        try {
            int ppq = 480;
            int tickPerPixel = (int) Math.round(secPerPixel * ppq * bpm / 60.0);
            if (tickPerPixel < 1) tickPerPixel = 1;

            /* 每列找墨格（alpha>0 且没被上限削掉），一格 = 一个 Block（单行） */
            final int cap = alphaCap(alphaGrid, cols, rows);
            List<List<Block>> colBlocks = new ArrayList<List<Block>>();
            int[][] blockAlpha = new int[cols][];
            for (int c = 0; c < cols; c++) {
                List<Block> blocks = new ArrayList<Block>();
                List<Integer> alphas = new ArrayList<Integer>();
                int[] colA = alphaGrid[c];
                for (int r = 0; r < rows; r++) {
                    int v = (colA == null) ? 0 : colA[r];
                    if (!ink(v, cap)) continue;
                    blocks.add(new Block(r, r));
                    alphas.add(v);
                }
                colBlocks.add(blocks);
                int[] ba = new int[alphas.size()];
                for (int i = 0; i < ba.length; i++) ba[i] = alphas.get(i);
                blockAlpha[c] = ba;
            }

            ByteArrayOutputStream events = new ByteArrayOutputStream();

            /* 事件生成：每列 = tickPerPixel；空白列推进时间；
             * 关键：每个事件前都必须有 delta（同刻事件 delta=0），否则格式无效 */
            int lastEventCol = -1;
            for (int c = 0; c < cols; c++) {
                List<Block> onBlocks = colBlocks.get(c);
                List<Block> offBlocks = (c > 0) ? colBlocks.get(c - 1) : null;
                boolean hasOff = offBlocks != null && !offBlocks.isEmpty();
                boolean hasOn = !onBlocks.isEmpty();
                if (hasOff || hasOn) {
                    int delta = (lastEventCol < 0) ? 0 : (c - lastEventCol) * tickPerPixel;
                    boolean first = true;
                    if (hasOff) {
                        for (int bi = 0; bi < offBlocks.size(); bi++) {
                            Block b = offBlocks.get(bi);
                            writeDelta(events, first ? delta : 0);
                            writeEvent(events, noteHigh - b.start, 0x80, 0);
                            first = false;
                        }
                    }
                    if (hasOn) {
                        for (int bi = 0; bi < onBlocks.size(); bi++) {
                            Block b = onBlocks.get(bi);
                            int alpha = (blockAlpha[c] != null && bi < blockAlpha[c].length)
                                    ? blockAlpha[c][bi] : 0;
                            int vel = Math.max(10, Math.min(127, (100 - alpha) * 127 / 100));
                            writeDelta(events, first ? delta : 0);
                            writeEvent(events, noteHigh - b.start, 0x90, vel);
                            first = false;
                        }
                    }
                    lastEventCol = c;
                }
            }
            /* 尾部：最后一列音符收尾（每个事件前 delta） */
            if (cols > 0) {
                List<Block> last = colBlocks.get(cols - 1);
                if (!last.isEmpty()) {
                    int delta = (cols - (lastEventCol < 0 ? 0 : lastEventCol)) * tickPerPixel;
                    if (delta < tickPerPixel) delta = tickPerPixel;
                    boolean first = true;
                    for (Block b : last) {
                        writeDelta(events, first ? delta : 0);
                        writeEvent(events, noteHigh - b.start, 0x80, 0);
                        first = false;
                    }
                }
            }
            /* End of Track（原版这里连写两条 EOT，第二条落在 EOT 之后。解析器读到第一条就停，
               所以行为正确；原样保留，别"顺手修"成一条 —— 那是重新发明，不是移植。） */
            writeDelta(events, 0);
            events.write(0xFF);
            events.write(0x2F);
            events.write(0x00);

            /* End of Track（音符轨） */
            writeDelta(events, 0);
            events.write(0xFF);
            events.write(0x2F);
            events.write(0x00);

            /* Track 0：轨道名 + tempo（120 BPM = 500000 微秒）+ 轨尾 */
            ByteArrayOutputStream track0 = new ByteArrayOutputStream();
            track0.write(0x00); track0.write(0xFF); track0.write(0x03); track0.write(0x07);
            track0.write('P'); track0.write('e'); track0.write('t'); track0.write('M');
            track0.write('I'); track0.write('D'); track0.write('I');
            track0.write(0x00); track0.write(0xFF); track0.write(0x51); track0.write(0x03);
            track0.write(0x07); track0.write(0xA1); track0.write(0x20);   /* 500000 */
            track0.write(0x00); track0.write(0xFF); track0.write(0x2F); track0.write(0x00);

            /* Track 1：轨道名 + program change + 音符事件 */
            ByteArrayOutputStream track1 = new ByteArrayOutputStream();
            ByteArrayOutputStream notes = new ByteArrayOutputStream();
            notes.write(0x00); notes.write(0xFF); notes.write(0x03); notes.write(0x05);
            notes.write('N'); notes.write('o'); notes.write('t'); notes.write('e'); notes.write('s');
            notes.write(0x00); notes.write(0xC0); notes.write(0x00);   /* program change 钢琴 */
            notes.write(events.toByteArray());
            writeChunkHeader(track1, "MTrk", notes.size());
            track1.write(notes.toByteArray());

            /* MThd（format 1, 2 轨）+ Track0 + Track1 */
            ByteArrayOutputStream outAll = new ByteArrayOutputStream();
            writeChunkHeader(outAll, "MThd", 6);
            outAll.write(0); outAll.write(1);                 /* format 1 */
            outAll.write(0); outAll.write(2);                 /* ntrks 2 */
            outAll.write((ppq >> 8) & 0xFF); outAll.write(ppq & 0xFF);
            writeChunkHeader(outAll, "MTrk", track0.size());
            outAll.write(track0.toByteArray());
            outAll.write(track1.toByteArray());

            FileOutputStream fos = new FileOutputStream(out);
            fos.write(outAll.toByteArray());
            fos.close();
            return out.exists() && out.length() > 0;
        } catch (Throwable t) {
            android.util.Log.w("FlmMidiArt", "generate err: " + t);
            return false;
        }
    }

    /* ================================================================ 音符表
     *
     * 给「导入到当前工程」用的：同一张网格，**同一套映射**，只是不写 .mid 而是给出一串
     * 可以直接喂给引擎的音符。映射必须和 {@link #generate} 完全一致，否则"导出的 .mid"
     * 和"导进工程的图案"会长得不一样。
     *
     * 规则（照抄 generate 的 on/off 逻辑）：
     *   · 每列 = 一个时间步，步长 = secPerPixel 像素；
     *   · **每个 alpha>0 的格子出一个音符**，音高 = noteHigh - 行号
     *     （2026-11-11 修正：原来同列连续格子合并成一个块、只出块顶那一个音符，
     *      笔画粗细全丢，画出来只剩骨架 —— 用户说的"只有描边"就是这个）；
     *   · 力度 = (100 - 该格 alpha) * 127 / 100，夹到 [10,127] —— 和 SMF 里那条一样；
     *   · 时值 = 1 个时间步（generate 里的 off 永远落在下一列，所以音符不会超过一列长）。
     *
     * @return 扁平的 {beat, note, len, vel} × N；探针的 importall 正好认这个最省字节的写法
     */
    public static double[] notes(int[][] alphaGrid, int cols, int rows,
                                 int noteLow, int noteHigh, double secPerPixel, int bpm) {
        if (alphaGrid == null || cols <= 0) return new double[0];
        /* 一拍 = 多少像素：secPerPixel 是"一像素多少秒"，120 BPM 下一拍 0.5 秒 */
        double secPerBeat = 60.0 / Math.max(1, bpm);
        double beatPerPx = secPerPixel / secPerBeat;
        if (beatPerPx <= 0) beatPerPx = 0.25;
        java.util.ArrayList<double[]> acc = new java.util.ArrayList<double[]>(cols * 2);
        final int cap = alphaCap(alphaGrid, cols, rows);
        for (int c = 0; c < cols; c++) {
            int[] colG = alphaGrid[c];
            if (colG == null) continue;
            for (int r = 0; r < rows; r++) {
                int alpha = colG[r];
                if (!ink(alpha, cap)) continue;
                int vel = Math.max(10, Math.min(127, (100 - alpha) * 127 / 100));
                acc.add(new double[]{c * beatPerPx, noteHigh - r, beatPerPx, vel});
            }
        }
        double[] flat = new double[acc.size() * 4];
        for (int i = 0; i < acc.size(); i++) {
            double[] n = acc.get(i);
            flat[i * 4] = n[0];
            flat[i * 4 + 1] = n[1];
            flat[i * 4 + 2] = n[2];
            flat[i * 4 + 3] = n[3];
        }
        return flat;
    }

    /* 写 delta-time（VLQ 变长） */
    private static void writeDelta(ByteArrayOutputStream o, int v) {
        int buffer = v & 0x7F;
        while ((v >>= 7) > 0) {
            buffer <<= 8;
            buffer |= ((v & 0x7F) | 0x80);
        }
        while (true) {
            o.write(buffer & 0xFF);
            if ((buffer & 0x80) == 0) break;
            buffer >>= 8;
        }
    }

    /* 写事件：note on/off（status + pitch + vel） */
    private static void writeEvent(ByteArrayOutputStream o, int pitch, int status, int vel) {
        o.write(status);
        o.write(pitch & 0xFF);
        o.write(vel & 0xFF);
    }

    /* 写块头：id + 长度 */
    private static void writeChunkHeader(ByteArrayOutputStream o, String id, int len) {
        for (int i = 0; i < 4; i++) o.write(id.charAt(i));
        o.write((len >> 24) & 0xFF);
        o.write((len >> 16) & 0xFF);
        o.write((len >> 8) & 0xFF);
        o.write(len & 0xFF);
    }

    /* MIDI 号 → 音符名（C0=12） */
    public static String noteName(int midi) {
        String[] names = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};
        int octave = midi / 12 - 1;
        int n = midi % 12;
        if (midi < 0) return "?";
        return names[n] + octave;
    }

    private Gen() {
    }
}
