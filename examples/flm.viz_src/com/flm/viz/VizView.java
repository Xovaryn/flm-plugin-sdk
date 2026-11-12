package com.flm.viz;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

@SuppressLint("ViewConstructor")
final class VizView extends View {

    private static final float K_ATTACK = 0.9f;
    private static final float K_DECAY = 0.35f;
    private static final float EPS_DISP = 0.003f;
    private static final float DB_FLOOR = 88f;
    private static final float DB_SPAN = 70f;
    private static final float DB_FULL = 1024f;
    private static final float FADE_IN = 0.12f;
    private static final float FADE_OUT = 0.035f;
    private static final long HOLD_MS = 6000L;
    private static final float PULSE_DECAY = 0.82f;
    private static final float PULSE_EPS = 0.004f;
    private static final int TICK_MS = 33;

    private final Cfg cfg;
    private final Spec spec;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private final float[] disp;
    private final float[] dbPrev;
    private float alpha;
    private float pulse;
    private float baseline;
    private long lastActive;
    private long lastSerial = -1;
    private int lastSig = 0;
    private int bars;
    private int autoColor = 0xE25822;

    private Handler handler;
    private Runnable ticker;
    private boolean running;

    VizView(Context ctx, Cfg cfg, Spec spec) {
        super(ctx);
        this.cfg = cfg;
        this.spec = spec;
        this.bars = cfg.bars;
        this.disp = new float[Cfg.BARS_MAX];
        this.dbPrev = new float[Cfg.BARS_MAX];
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
        setBackgroundColor(Color.TRANSPARENT);
    }

    void start() {
        if (running) return;
        running = true;
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        if (ticker == null) ticker = new Runnable() {
            @Override public void run() {
                if (!running) return;
                long t0 = SystemClock.uptimeMillis();
                try { tickInner(); } catch (Throwable t) { android.util.Log.w(Main.TAG, "tick", t); }

                long used = SystemClock.uptimeMillis() - t0;
                long delay = TICK_MS - used;
                if (delay < 8) delay = 8;
                if (running) handler.postDelayed(this, delay);
            }
        };
        handler.post(ticker);
    }

    void stop() {
        running = false;
        if (handler != null && ticker != null) handler.removeCallbacks(ticker);
        alpha = 0f;
        setAlpha(0f);
        setVisibility(GONE);
    }

    boolean isRunning() { return running; }

    void setAutoColor(int c) { if (c != 0) autoColor = c; }

    @SuppressWarnings("unused")
    private void tickInner() {
        if (!cfg.enabled) {

            if (alpha > 0.001f) {
                alpha -= 33f / 280f;
                if (alpha <= 0.001f) {
                    alpha = 0f;
                    setAlpha(0f);
                    setVisibility(GONE);
                } else {
                    setAlpha(alpha);
                }
                invalidate();
            }
            return;
        }

        boolean fresh = spec.poll();
        if (fresh) lastSerial = spec.serial;

        if (cfg.bars != bars) {
            bars = Cfg.clamp(cfg.bars, Cfg.BARS_MIN, Cfg.BARS_MAX);
        }

        float[] target = null;
        if (fresh) {
            target = new float[bars];
            int n = Spec.BANDS;
            float lox = bars * 0.3f;
            for (int i = 0; i < bars; i++) {
                int a = (int) ((long) i * n / bars);
                int b = (int) ((long) (i + 1) * n / bars);
                if (b <= a) b = a + 1;
                if (b > n) b = n;
                float p = 0f;
                for (int k = a; k < b; k++) p += spec.bands[k];
                p /= (float) (b - a);

                float db = (float) (20.0 * Math.log10(Math.sqrt(p) / DB_FULL + 1e-18));
                float prev = dbPrev[i];
                prev += (db - prev) * ((db > prev) ? K_ATTACK : K_DECAY);
                dbPrev[i] = prev;

                float lv = (prev + DB_FLOOR) / DB_SPAN;
                if (i < lox) lv *= 0.85f;
                target[i] = clamp01(lv);
            }
            if (spec.playing) lastActive = System.currentTimeMillis();
        }

        int sig = (((cfg.bars * 31 + cfg.alpha) * 31 + cfg.height) * 31
                   + (cfg.round ? 1 : 0)) * 31 + (cfg.pulse ? 1 : 0);
        sig = sig * 31 + cfg.color;
        boolean cfgChanged = (sig != lastSig);
        if (cfgChanged) lastSig = sig;

        boolean dirty = cfgChanged;
        for (int i = 0; i < bars; i++) {
            float tgt = (target != null && i < target.length) ? target[i] : disp[i];
            float prev = disp[i];
            float k = (tgt > prev) ? K_ATTACK : K_DECAY;
            float v = prev + (tgt - prev) * k;
            if (Math.abs(v - prev) > EPS_DISP) dirty = true;
            disp[i] = v;
        }

        if (cfg.pulse) {
            int lowN = Math.max(1, bars / 4);
            float curLow = 0f, dispLow = 0f;
            for (int i = 0; i < lowN; i++) {
                curLow += (target != null && i < target.length) ? target[i] : 0f;
                dispLow += disp[i];
            }
            curLow /= lowN;
            dispLow /= lowN;

            if (curLow > baseline) baseline = baseline * 0.94f + 0.06f * curLow;
            else baseline *= 0.8f;

            if (curLow > 0.04f && curLow > baseline * 1.3f && (curLow - baseline) > 0.05f
                    && pulse < 0.25f) {
                pulse = 0.35f + 0.65f * Math.min(1f, dispLow);
                dirty = true;
            }
        }
        if (pulse > PULSE_EPS) { pulse *= PULSE_DECAY; dirty = true; }
        else pulse = 0f;

        boolean active = spec.playing || (System.currentTimeMillis() - lastActive) < HOLD_MS;
        float want = active ? 1f : 0f;
        if (want > alpha) { alpha = Math.min(1f, alpha + FADE_IN); dirty = true; }
        else if (want < alpha) { alpha = Math.max(0f, alpha - FADE_OUT); dirty = true; }

        if (alpha > 0.02f) {
            if (getVisibility() != VISIBLE) setVisibility(VISIBLE);
            setAlpha(alpha);
        } else if (getVisibility() != GONE) {
            setVisibility(GONE);
        }

        if (dirty && getVisibility() == VISIBLE) invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        int fw = getWidth(), fh = getHeight();
        if (fw <= 0 || fh <= 0) return;

        float density = getResources().getDisplayMetrics().density;
        float bandW = fw / 3f * 1.5f;
        float bandH = 140f * density;
        if (bandH > fh) bandH = fh;
        float bandL = (fw - bandW) / 2f;

        c.save();
        c.translate(bandL, fh - bandH);

        int w = (int) bandW, h = (int) bandH;

        boolean scale = pulse > PULSE_EPS;
        if (scale) {
            float s2 = 1f + pulse * 0.5f;
            c.save();
            c.scale(s2, s2, w / 2f, h);
        }

        int color = cfg.color != 0 ? cfg.color : autoColor;
        if (Color.alpha(color) < 8) color = autoColor;

        float barW = w * 0.33333334f * 0.5f;
        float bottomInset = h * 0.05f;
        float bottom = h - bottomInset;
        float step = (w - barW * 2f - (bars - 1) * 2f) / (float) Math.max(1, bars);
        if (step < 1f) step = 1f;

        float r = 0f;
        if (cfg.round) r = Math.min(step * 0.5f, 8f * density);

        float maxBar = 0.45f * bottom * (cfg.height / 100f);
        if (maxBar > bottom) maxBar = bottom;

        float a = Cfg.clamp(cfg.alpha, 0, 100) / 100f;
        int aBottom, aTop;
        if (a >= 0.999f) { aBottom = 255; aTop = 255; }
        else { aBottom = (int) (a * 255f); aTop = (int) (a * 255f * 0.72f); }
        int cr = Color.red(color), cg = Color.green(color), cb = Color.blue(color);
        int cTop = Color.argb(aTop, cr, cg, cb);
        int cBot = Color.argb(aBottom, cr, cg, cb);

        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new LinearGradient(0, 0, 0, h, cTop, cBot, Shader.TileMode.CLAMP));
        paint.setAlpha(255);

        float minH = density * 2f;
        for (int i = 0; i < bars; i++) {
            float v = clamp01(disp[i]) * maxBar;
            if (v < minH) v = minH;
            float left = barW + i * (step + 2f);
            rect.set(left, bottom - v, left + step, bottom);
            if (cfg.round) c.drawRoundRect(rect, r, r, paint);
            else c.drawRect(rect, paint);
        }

        paint.setShader(null);
        if (scale) c.restore();
        c.restore();
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    long ageMs() {
        return spec.at == 0 ? -1 : (SystemClock.elapsedRealtime() - spec.at);
    }
}
