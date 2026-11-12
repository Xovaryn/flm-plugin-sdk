package com.flm.convert;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.imageline.FLM.FlmTheme;
import com.imageline.FLM.FlmUi;

/**
 * 一条**横向可滑动**的胶囊条 —— 转换面板里的「输出格式」「输出目录」两根横栏共用它。
 *
 * <p>为什么不用宿主的 {@code FlmUi.chips()}：那是**网格**（6 个键排 3×2），
 * 而这两条横栏的项数是不定的（目录可能十几个），网格会越排越高把列表挤没。
 * 这里统一成"一行，放不下就横向滑"，规格照抄宿主 {@code chips}/{@code chipsSelect}：
 * 高 30dp、字号 11、圆角 8、选中 = accentDim 底 + accentText 粗字、未选 = idle 底 + textDim 常字。
 *
 * <h3>改选中项时**不重建**胶囊</h3>
 * 用户口径：「点击不管加载没加载好，动画必须先播出来」。宿主 {@code chipsSelect} 的做法是
 * 就地改字色/字重/底色（一次 {@code removeAllViews} 都不要）—— 这里照做：
 * {@link #setActive} / {@link #setLocked} 只走 {@link #apply()} 逐个改属性；
 * 只有**项集合真的变了**（换格式表、目录列表刷新）才 {@link #rebuild()}。
 * 重建会换掉所有 View 和波纹 drawable（被点那颗的 460ms 波纹当场销毁），手感差一截。
 *
 * <h3>深浅色不要靠猜</h3>
 * 用调色板自带的权威字段 {@link FlmTheme.P#light}，而不是宿主 chips 里那句
 * {@code C.panel == 0xFF17171C} —— 主题工坊的自定义深色主题色值不是这个魔数，
 * 落到"黑 6%"的底在深色面板上根本看不见。
 */
final class Bar {

    /** 改选某一项。index 是这一栏里第几个，key 是调用方给的键。 */
    interface OnPick {
        void onPick(int index, String key);
    }

    private static final int CHIP_H = 30;
    private static final int CHIP_GAP = 6;

    private final Activity act;
    private final FlmTheme.P C;
    private final HorizontalScrollView sv;
    private final LinearLayout row;
    /** 和宿主 chips 一样，"选中/未选"共用同一个未加粗的基础字体，否则取消选中回不到常规。 */
    private final Typeface baseTf;
    /** 强调色文字档：{@code accentText()} 内部要走 ensureContrast 迭代，别每次 apply 都算一遍。 */
    private final int accentFg;

    private String[] keys = new String[0];
    private String[] names = new String[0];
    private boolean[] canUse = new boolean[0];
    private TextView[] chips = new TextView[0];
    private int active = -1;
    private int maxChipW;
    private boolean widthMeasured;
    private OnPick cb;

    /** 转换进行中：整条锁住（点了只提示，不改设置）。 */
    private boolean locked;

    Bar(Activity a, final FlmTheme.P palette) {
        act = a;
        C = palette;
        Typeface tf = null;
        try {
            tf = FlmUi.panelTypeface();
        } catch (Throwable ignored) {
        }
        baseTf = (tf != null) ? tf : Typeface.DEFAULT;
        int af;
        try {
            af = FlmUi.accentText();
        } catch (Throwable t) {
            af = (palette != null) ? palette.accent : 0xFFE2A63A;
        }
        accentFg = af;

        row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        sv = new HorizontalScrollView(a);
        /* 面板里不放滚动条（和宿主的其它横栏一致），边缘留一点给波纹，不然第一个胶囊
           按下时那圈白会被裁掉半边 */
        sv.setHorizontalScrollBarEnabled(false);
        sv.setClipToPadding(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        int v = dp(3);
        sv.setPadding(0, v, 0, v);
        sv.addView(row, new HorizontalScrollView.LayoutParams(-2, -2));

        /* 单胶囊宽度上限先给个保守值；真实宽度等横栏自己量出来再收紧
           （按屏宽算会在窄面板上让一颗胶囊比整条横栏还宽）。 */
        maxChipW = Math.max(dp(96), (int) (screenW() * 0.72f));
        sv.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            public void onLayoutChange(View vv, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                if (widthMeasured) return;
                int w = r - l - sv.getPaddingLeft() - sv.getPaddingRight();
                if (w <= 0) return;
                widthMeasured = true;
                int cap = Math.max(dp(72), w - dp(20));
                if (cap == maxChipW) return;
                maxChipW = cap;
                for (int i = 0; i < chips.length; i++) {
                    if (chips[i] != null) chips[i].setMaxWidth(maxChipW);
                }
            }
        });
    }

    View view() {
        return sv;
    }

    /** 换一整组项（会重建）。canUse 传 null = 全部可用。 */
    void set(String[] k, String[] n, boolean[] en, int act0, OnPick pick) {
        keys = (k == null) ? new String[0] : k;
        names = (n == null) ? keys : n;
        canUse = (en == null || en.length != keys.length) ? allTrue(keys.length) : en;
        active = act0;
        cb = pick;
        rebuild();
    }

    /** 改选中项：**就地变色**，不重建。 */
    void setActive(int i) {
        if (i == active) return;
        active = i;
        apply();
    }

    int active() {
        return active;
    }

    /** 锁/解锁（转换中）：只改透明度，不重建。 */
    void setLocked(boolean on) {
        if (locked == on) return;
        locked = on;
        apply();
    }

    /* ------------------------------------------------------------------ 内部 */

    private void rebuild() {
        row.removeAllViews();
        chips = new TextView[keys.length];
        for (int i = 0; i < keys.length; i++) {
            final int idx = i;
            final String key = keys[i];
            TextView chip = new TextView(act);
            chip.setText(names[i]);
            chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, FlmUi.spOf(11));
            chip.setSingleLine(true);
            chip.setGravity(Gravity.CENTER);
            chip.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            chip.setMaxWidth(maxChipW);
            int hp = dp(12);
            chip.setPadding(hp, 0, hp, 0);
            chip.setTypeface(baseTf, Typeface.NORMAL);
            /* 底色/字色/透明度的"最终值"由 apply() 统一给，这里先铺一层 idle，避免首帧闪一下 */
            FlmUi.attachRipple(chip, idleColor(), 8);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(CHIP_H));
            if (i > 0) lp.leftMargin = dp(CHIP_GAP);
            chip.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (cb != null) cb.onPick(idx, key);
                }
            });
            row.addView(chip, lp);
            chips[i] = chip;
        }
        apply();
    }

    /** 只改属性，不动视图树 —— 这就是"点击的即时反馈"。 */
    private void apply() {
        if (C == null) return;   /* 面板还没 init 时 paletteOr() 可能给 null，别让 build() 抛错 */
        for (int i = 0; i < chips.length; i++) {
            TextView chip = chips[i];
            if (chip == null) continue;
            boolean on = (i == active);
            boolean can = (i < canUse.length) && canUse[i];
            chip.setTextColor(on ? accentFg : (can ? C.textDim : C.textFaint));
            chip.setTypeface(baseTf, on ? Typeface.BOLD : Typeface.NORMAL);
            Drawable bg = chip.getBackground();
            if (bg instanceof FlmUi.FlmRippleDrawable) {
                ((FlmUi.FlmRippleDrawable) bg).setColor(on ? C.accentDim : idleColor());
            } else {
                chip.setBackground(FlmUi.rounded(on ? C.accentDim : idleColor(), 8, 0, 0));
            }
            /* 三档：可用 1.0 / 转换中锁住 0.55（还能点，点了给提示）/ 引擎不支持 0.4 */
            chip.setAlpha(!can ? 0.4f : (locked ? 0.55f : 1f));
        }
    }

    /** 未选中的底色：跟着调色板的明暗走（不是靠面板色值猜）。 */
    private int idleColor() {
        return (C != null && C.light) ? 0x0F000000 : 0x10FFFFFF;
    }

    private static int dp(float v) {
        try {
            return FlmUi.dpI(v * FlmUi.scale());
        } catch (Throwable t) {
            return Math.round(v * 3.5f);
        }
    }

    private static boolean[] allTrue(int n) {
        boolean[] b = new boolean[n];
        for (int i = 0; i < n; i++) b[i] = true;
        return b;
    }

    private int screenW() {
        try {
            return act.getResources().getDisplayMetrics().widthPixels;
        } catch (Throwable t) {
            return 1080;
        }
    }
}
