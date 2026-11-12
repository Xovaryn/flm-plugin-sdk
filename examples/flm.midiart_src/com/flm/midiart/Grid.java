package com.flm.midiart;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;

/**
 * 位图 ↔ 音符网格。
 *
 * <h3>这一版改了什么（2026-11-11）</h3>
 * 用户反馈：生成出来的字"只能大概看出字形，像只显示了背光的那一面"。
 * 用 JVM 复现（工程/_scratch/glyphtest）量出来的原因有两个，都在采样这一侧：
 *
 * <ol>
 *   <li><b>最近邻 + 单点采样</b>。原来先把位图 {@code createScaledBitmap(..., false)}
 *       缩到网格大小，再每格取**一个**像素。音域窄的时候（24 个半音 → 24 行）
 *       一个格子要盖住源图 2~3 个像素，采样点正好落在笔画之间的空白上，
 *       笔画就断成一节一节 —— 24 行时同一段文字只出 77 个音符，
 *       而字形的真实笔画要 110+ 个格子才连得起来。</li>
 *   <li><b>字太细</b>。{@code size = rows*0.95} 出来的笔画只有 2~3 像素宽，
 *       缩下去正好在"采样得到/采样不到"的边缘上反复横跳。</li>
 * </ol>
 *
 * <p>现在的做法（用户提的那套判据）：把字渲染成**黑字 + 透明/白底**，
 * 然后按"像素是不是墨"来判有没有音符 —— 透明通道=没音符、黑像素=有音符；
 * 关键区别是**按覆盖率（面积平均）落到格子里**，不是抽一个点：
 * 一个格子盖住的源像素里有多少比例是墨，就是这一格的浓度。
 * 笔画再细也不会漏，因为它占的那部分面积一定被算进去。
 *
 * <p>再加两点：渲染时把笔画描粗一点点（{@code FILL_AND_STROKE}，线宽 size/18），
 * 低音域行数下才能连成实心块；网格比行数矮时**垂直居中**，不再顶在上沿。
 *
 * <h3>方向约定（没变）</h3>
 * {@code grid[col][row]}，{@code row=0} 是**最高音**（{@code Gen} 里
 * {@code pitch = noteHigh - start}），所以位图是从上往下读的 —— 字是正的。
 */
final class Grid {

    /** 低于这个覆盖率就当没墨（抗锯齿边缘的残渣不要）。 */
    private static final double INK_MIN = 0.05;

    /** 判"白"的亮度阈值：≥ 它就是背景。 */
    private static final int LUM_MAX = 208;

    private Grid() {
    }

    /**
     * 文字 → 位图（getTextBounds 精确测量 + 少量余量，防止右侧被裁）。
     *
     * <p>{@code targetH} 就是音高行数：一个像素行 = 一个半音。所以字号是"行数约 0.95"，
     * 出来的图案纵向正好铺满音域。
     *
     * <p>宽度余量从 1.3 收到 1.06：那 30% 的空白会变成网格里的空列，
     * 白白压缩字形；留 6% 只是防不同字体的度量误差。
     */
    static Bitmap renderText(String text, Typeface tf, int targetH, int maxW, boolean whiteBg) {
        try {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTypeface(tf != null ? tf : Typeface.DEFAULT);
            p.setColor(0xFF000000);
            float size = Math.max(4f, targetH * 0.95f);
            p.setTextSize(size);
            /* ★ 描粗一点：细笔画在低音域行数下会整段消失（见类注释） */
            p.setStyle(Paint.Style.FILL_AND_STROKE);
            p.setStrokeWidth(size / 18f);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeCap(Paint.Cap.ROUND);

            Rect bounds = new Rect();
            p.getTextBounds(text, 0, text.length(), bounds);
            float tw = bounds.width() * 1.06f;
            if (maxW > 0 && tw > maxW) {
                size = size * maxW / tw;
                p.setTextSize(size);
                p.setStrokeWidth(size / 18f);
                p.getTextBounds(text, 0, text.length(), bounds);
                tw = bounds.width() * 1.06f;
            }
            int pad = 8;
            int w = (int) Math.ceil(tw) + pad * 2;
            int h = (int) Math.ceil(bounds.height()) + pad * 2;
            if (w <= 0 || h <= 0) return null;
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            if (whiteBg) c.drawColor(0xFFFFFFFF);
            /* 渲染：偏移 bounds 保证完整显示 */
            c.drawText(text, pad - bounds.left, pad - bounds.top, p);
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 位图 → 浓度网格（按**覆盖率**降到 rows 行）。
     *
     * <p>判据（用户口径）：透明 / 白 = 没音符，黑像素 = 有音符。
     * 每一格的值 = 100 ×（1 − 墨覆盖率），也就是**越实心数字越小**；
     * {@code Gen} 那边 {@code vel = (100-alpha)*127/100}，所以实心笔画 → 力度 125，
     * 边缘抗锯齿 → 力度很低，正好是"实心=强、虚边=弱"。
     *
     * <p>{@code minAlpha}（用户的手动透明度）仍然作为下限叠加。
     */
    static int[][] toAlphaGrid(Bitmap src, int rows, int maxCols, int minAlpha) {
        if (src == null || rows <= 0) return null;
        int W = src.getWidth(), H = src.getHeight();
        if (W <= 0 || H <= 0) return null;

        int sh = rows;
        int sw = Math.max(1, (int) Math.round(W * (double) sh / H));
        if (maxCols > 0 && sw > maxCols) {
            sw = maxCols;
            sh = Math.max(1, (int) Math.round(H * (double) sw / W));
        }

        /* 长文字时按步长抽样，避免一次 getPixels 占几十 MB（覆盖率是面积平均，
           抽样只要均匀，结果几乎不变）。 */
        int step = 1;
        while ((long) (W / step) * (H / step) > 3_000_000L && step < 8) step++;
        int gw = Math.max(1, W / step), gh = Math.max(1, H / step);

        int[] px = new int[gw * gh];
        if (step == 1) {
            src.getPixels(px, 0, W, 0, 0, W, H);
        } else {
            for (int y = 0, gy = 0; gy < gh; gy++, y += step) {
                for (int x = 0, gx = 0; gx < gw; gx++, x += step) {
                    px[gy * gw + gx] = src.getPixel(x, y);
                }
            }
        }

        double[] sum = new double[sw * sh];
        int[] cnt = new int[sw * sh];
        for (int y = 0; y < gh; y++) {
            int cy = (int) ((long) y * sh / gh);
            if (cy >= sh) cy = sh - 1;
            int rowOff = y * gw;
            int cellOff = cy * sw;
            for (int x = 0; x < gw; x++) {
                int cx = (int) ((long) x * sw / gw);
                if (cx >= sw) cx = sw - 1;
                int idx = cellOff + cx;
                cnt[idx]++;
                int p = px[rowOff + x];
                int a = (p >>> 24) & 0xFF;
                if (a <= 24) continue;
                int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
                int lum = (r * 299 + g * 587 + b * 114) / 1000;
                if (lum >= LUM_MAX) continue;            /* 白底 / 浅灰 → 不算墨 */
                sum[idx] += (a / 255.0) * (1.0 - lum / (double) LUM_MAX);
            }
        }

        /* 网格比行数矮（被 maxCols 压过）时垂直居中，别让字贴在音域上沿 */
        int off = (rows - sh) / 2;
        int[][] grid = new int[sw][rows];
        for (int r = 0; r < sh; r++) {
            int dst = r + off;
            if (dst < 0 || dst >= rows) continue;
            for (int c = 0; c < sw; c++) {
                int idx = r * sw + c;
                if (cnt[idx] <= 0) continue;
                double cov = sum[idx] / cnt[idx];
                if (cov < INK_MIN) continue;
                int alpha = (int) Math.round(100.0 * (1.0 - cov));
                if (alpha < 1) alpha = 1;
                if (alpha > 100) alpha = 100;
                grid[c][dst] = Math.max(alpha, minAlpha);
            }
        }
        return grid;
    }
}
