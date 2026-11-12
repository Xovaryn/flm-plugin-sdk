package com.flm.vocal;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

/**
 * 导入遮罩：把 **FLM 那块画面**压暗，面板自己照常显示。
 *
 * <h3>为什么是"一块贴在 FLM 可见区上的 View"，而不是全屏对话框</h3>
 * 用户口径：导入时 FLM 暗下去、我们的面板保持正常，只是不允许缩放/换边/收放。
 * 所以这块 View 由宿主 {@code attachToFlm} 绑到 FLM 的可见矩形上（面板在另一半屏，
 * 天然不被压暗），面板由 {@code Host.lockPanel()} 锁住 —— 两件事各管一半。
 *
 * <h3>为什么自己画</h3>
 * 导入期间引擎/主线程都在忙，{@code onDraw} 里**一行分配都不许有**：
 * Paint / RectF / 字符串全部字段缓存，文字宽度在 setText 时算好。
 * 动画按**绝对时间**推进（{@code SystemClock.uptimeMillis}），进程卡顿也不会"淡入走一半"。
 */
final class Dim extends View {

    static final String TAG = "flm_vocal_dim";

    private static final long IN_MS = 180L;
    private static final long OUT_MS = 200L;

    private final float d;
    private final Paint pScrim = new Paint();
    private final Paint pTitle = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pSub = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rf = new RectF();

    private final float titleSize;
    private final float subSize;
    private final float barW;
    private final float barH;

    private String title = "正在导入到工程";
    private String sub = "两条音频轨正在写进去，几秒钟就好";
    private float titleW;
    private float subW;

    private long inAt;
    private boolean fading;
    private long outAt;
    private Runnable onGone;
    private boolean gone;

    Dim(Context c) {
        super(c);
        d = getResources().getDisplayMetrics().density;
        titleSize = 15f * d;
        subSize = 11f * d;
        barW = 132f * d;
        barH = 2.2f * d;
        setWillNotDraw(false);
        setClickable(true);              /* 吃掉点击：导入期间点不到下面的 FLM */
        setFocusable(false);
        setTag(TAG);
        Typeface base = Host.typeface();
        pTitle.setTypeface(base == null ? Typeface.DEFAULT_BOLD : Typeface.create(base, Typeface.BOLD));
        pSub.setTypeface(base == null ? Typeface.DEFAULT : base);
        pTitle.setTextSize(titleSize);
        pSub.setTextSize(subSize);
        pTitle.setColor(0xFFF0F1F5);
        pSub.setColor(0x9AF0F1F5);
        pTrack.setColor(0x2EF0F1F5);
        pBar.setColor(0xFF5B8DEF);
        measure();
        inAt = SystemClock.uptimeMillis();
    }

    /** 文案可以换（现在只有"导入"一处用，留着给以后的长流程）。 */
    void setText(String t, String s) {
        title = t == null ? "" : t;
        sub = s == null ? "" : s;
        measure();
        invalidate();
    }

    private void measure() {
        titleW = pTitle.measureText(title);
        subW = pSub.measureText(sub);
    }

    /** 开始淡出；动画走完回调（在主线程）。 */
    void fadeOut(Runnable done) {
        if (fading) return;
        onGone = done;
        fading = true;
        outAt = SystemClock.uptimeMillis();
        invalidate();
    }

    private static float ease(float t) {
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;
        float u = 1f - t;
        return 1f - u * u * u;
    }

    @Override
    protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        float appear;
        if (!fading) {
            appear = ease((now - inAt) / (float) IN_MS);
        } else {
            float t = (now - outAt) / (float) OUT_MS;
            appear = 1f - ease(t);
            if (t >= 1f) { finish(); return; }
        }
        if (appear <= 0f) { scheduleNext(); return; }

        final int w = getWidth(), h = getHeight();
        pScrim.setColor(((int) (0.62f * appear * 255f)) << 24);
        c.drawRect(0, 0, w, h, pScrim);

        float cx = w * 0.5f;
        float cy = h * 0.5f;
        pTitle.setAlpha((int) (255f * appear));
        pSub.setAlpha((int) (0x9A * appear));
        c.drawText(title, cx - titleW * 0.5f, cy - 6f * d, pTitle);
        c.drawText(sub, cx - subW * 0.5f, cy + 14f * d, pSub);

        /* 不定长进度：一段 36dp 的光带在轨道上来回走，告诉用户"还在动" */
        float trackX = cx - barW * 0.5f;
        float trackY = cy + 30f * d;
        pTrack.setAlpha((int) (0x2E * appear));
        rf.set(trackX, trackY, trackX + barW, trackY + barH);
        c.drawRoundRect(rf, barH, barH, pTrack);
        float cycle = 1100f;
        float ph = (now % (long) cycle) / cycle;
        float pos = ph < 0.5f ? (ph * 2f) : (2f - ph * 2f);
        float segW = 38f * d;
        float segX = trackX + (barW - segW) * pos;
        pBar.setAlpha((int) (0.95f * appear));
        rf.set(segX, trackY, segX + segW, trackY + barH);
        c.drawRoundRect(rf, barH, barH, pBar);

        scheduleNext();
    }

    private void scheduleNext() {
        if (gone) return;
        /* 30fps 够看：导入期间主线程本来就不闲，没必要按 60fps 抢 */
        postInvalidateDelayed(33);
    }

    private void finish() {
        if (gone) return;
        gone = true;
        final Runnable r = onGone;
        onGone = null;
        if (r != null) post(r);
    }

    @Override
    protected void onDetachedFromWindow() {
        gone = true;
        super.onDetachedFromWindow();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        return true;                     /* 全都吃掉，别漏给下面的 GL 表面 */
    }
}
