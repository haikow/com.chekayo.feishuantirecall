package com.chekayo.feishuantirecall;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/**
 * 统一视觉规范：深浅色自适应配色 + 设置行/分组/卡片构件。
 * 所有设置面板共用，避免各处硬编码颜色与间距。
 */
final class Ui {
    private Ui() { }

    static final int ACCENT = 0xFF245BDB;
    static final int ACCENT_DIM = 0xFF2A7FD4;
    static final int DANGER = 0xFFFF3B30;
    static final int SUCCESS = 0xFF34C759;
    static final int WARNING = 0xFFFF9500;

    static boolean isNight(Context ctx) {
        try {
            int m = ctx.getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            return m == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) { return true; }
    }

    static int bg(Context context)        { return isNight(context) ? 0xFF111214 : 0xFFF5F6F7; }
    static int cardBg(Context context)    { return isNight(context) ? 0xFF1C1D20 : 0xFFFFFFFF; }
    static int titleColor(Context context){ return isNight(context) ? 0xFFF0F1F2 : 0xFF1F2329; }
    static int subColor(Context context)  { return isNight(context) ? 0xFFA6ABB3 : 0xFF646A73; }
    static int muteColor(Context context) { return subColor(context); }
    static int divider(Context context)   { return isNight(context) ? 0xFF34363A : 0xFFE5E6EB; }
    static int accent(Context context)    { return isNight(context) ? 0xFF8CB4FF : ACCENT; }
    static int sectionColor(Context context) { return subColor(context); }

    static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    // ── 容器 ────────────────────────────────────────────────────────

    /** 整页根容器：垂直列表 + 页面背景色。 */
    static LinearLayout page(Context c) {
        LinearLayout v = new LinearLayout(c);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setBackgroundColor(bg(c));
        return v;
    }

    /** 圆角卡片：包住一组设置行。 */
    static LinearLayout card(Context c) {
        LinearLayout v = new LinearLayout(c);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setBackground(surface(c, 14));
        v.setClipToOutline(true);
        int p = dp(c, 4);
        v.setPadding(p, dp(c, 2), p, dp(c, 2));
        return v;
    }

    private static GradientDrawable surface(Context context, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(cardBg(context));
        background.setCornerRadius(dp(context, radius));
        return background;
    }

    static AlertDialog showDialog(AlertDialog.Builder builder) {
        AlertDialog dialog = builder.show();
        styleDialog(dialog);
        return dialog;
    }

    static AlertDialog showDialog(AlertDialog dialog) {
        dialog.show();
        styleDialog(dialog);
        return dialog;
    }

    static void styleDialog(final AlertDialog dialog) {
        final android.view.Window window = dialog.getWindow();
        if (window == null) return;
        final Context c = dialog.getContext();
        window.setBackgroundDrawable(surface(c, 16));
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(0.24f);
    }

    /** 分组小标题（卡片上方留白）。 */
    static View section(Context c, String text) {
        TextView h = new TextView(c);
        h.setText(text);
        h.setTextSize(13);
        h.setTextColor(sectionColor(c));
        h.setPadding(dp(c, 16), dp(c, 18), dp(c, 16), dp(c, 8));
        return h;
    }

    /** 1px 分隔线。 */
    static View dividerRow(Context c) {
        View v = new View(c);
        v.setBackgroundColor(divider(c));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.leftMargin = dp(c, 16);
        return setParams(v, lp);
    }

    private static View setParams(View v, ViewGroup.LayoutParams lp) {
        v.setLayoutParams(lp);
        return v;
    }

    // ── 设置行 ──────────────────────────────────────────────────────

    interface OnToggle { void on(boolean enabled) throws Exception; }

    static final class ToggleRow extends LinearLayout {
        final Switch control;
        TextView subtitle;
        boolean binding;
        boolean saving;

        ToggleRow(Context context) {
            super(context);
            control = new Switch(context);
        }

        void bind(boolean value) {
            if (saving || control.isChecked() == value) return;
            binding = true;
            try { control.setChecked(value); }
            finally { binding = false; }
        }

        void saving(boolean active) {
            saving = active;
            control.setEnabled(!active && isEnabled());
        }
    }

    static void textIfChanged(TextView view, String text) {
        if (!android.text.TextUtils.equals(view.getText(), text)) view.setText(text);
    }

    static ToggleRow switchRow(Context c, String title, String sub, boolean checked, final OnToggle cb) {
        return switchRow(c, title, sub, checked, accent(c), cb);
    }

    static ToggleRow switchRow(Context c, String title, String sub, boolean checked, int accent,
                          final OnToggle cb) {
        final ToggleRow row = new ToggleRow(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(isNight(c) ? 0x223B9EFF : 0x163B9EFF),
                null, new ColorDrawable(Color.WHITE)));
        row.setMinimumHeight(dp(c, 64));
        row.setGravity(Gravity.CENTER_VERTICAL);
        int px = dp(c, 16), py = dp(c, 12);
        row.setPadding(px, py, px, py);

        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView tv = new TextView(c);
        tv.setText(title);
        tv.setTextSize(16);
        tv.setTextColor(titleColor(c));
        texts.addView(tv);
        if (sub != null && !sub.isEmpty()) {
            TextView st = new TextView(c);
            row.subtitle = st;
            st.setText(sub);
            st.setTextSize(13);
            st.setTextColor(subColor(c));
            st.setPadding(0, dp(c, 3), 0, 0);
            texts.addView(st);
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.rightMargin = dp(c, 16);
        row.addView(texts, tlp);

        final Switch sw = row.control;
        sw.setContentDescription(title);
        sw.setChecked(checked);
        tintSwitch(sw, accent);
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean isChecked) {
                if (cb == null || row.binding) return;
                try {
                    cb.on(isChecked);
                } catch (Exception failure) {
                    b.setOnCheckedChangeListener(null);
                    b.setChecked(!isChecked);
                    b.setOnCheckedChangeListener(this);
                    android.widget.Toast.makeText(b.getContext(), "设置未保存，请重试",
                            android.widget.Toast.LENGTH_SHORT).show();
                }
            }
        });
        row.addView(sw);
        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (sw.isEnabled()) sw.toggle();
            }
        });
        return row;
    }

    /** 启用/禁用整行（含子开关与文字），用于父子配置项联动。 */
    static void setRowEnabled(View row, boolean enabled) {
        if (row == null || row.isEnabled() == enabled) return;
        row.setAlpha(enabled ? 1f : 0.45f);
        row.setEnabled(enabled);
        row.setClickable(enabled);
        setChildrenEnabled(row, enabled);
        if (row instanceof ToggleRow && ((ToggleRow) row).saving) ((ToggleRow) row).saving(true);
    }

    private static void setChildrenEnabled(View v, boolean enabled) {
        if (!(v instanceof ViewGroup)) return;
        ViewGroup vg = (ViewGroup) v;
        int count = vg.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = vg.getChildAt(i);
            child.setEnabled(enabled);
            if (child instanceof CompoundButton) {
                child.setClickable(enabled);
            }
            setChildrenEnabled(child, enabled);
        }
    }

    static final class NavRow extends LinearLayout {
        final TextView title;
        final TextView subtitle;

        NavRow(Context context) {
            super(context);
            title = new TextView(context);
            subtitle = new TextView(context);
        }
    }

    static NavRow navRow(Context c, String title, String sub, int accent, View.OnClickListener cl) {
        NavRow row = new NavRow(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(isNight(c) ? 0x223B9EFF : 0x163B9EFF),
                null, new ColorDrawable(Color.WHITE)));
        row.setMinimumHeight(dp(c, 64));
        row.setGravity(Gravity.CENTER_VERTICAL);
        int px = dp(c, 16), py = dp(c, 12);
        row.setPadding(px, py, px, py);
        row.setOnClickListener(cl);
        if (cl != null) row.setClickable(true);

        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView tv = row.title;
        tv.setText(title);
        tv.setTextSize(16);
        tv.setTextColor(titleColor(c));
        texts.addView(tv);
        if (sub != null && !sub.isEmpty()) {
            TextView st = row.subtitle;
            st.setText(sub);
            st.setTextSize(13);
            st.setTextColor(subColor(c));
            st.setPadding(0, dp(c, 3), 0, 0);
            texts.addView(st);
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.rightMargin = dp(c, 12);
        row.addView(texts, tlp);

        TextView chev = new TextView(c);
        chev.setText("›");
        chev.setTextSize(20);
        chev.setTextColor(accent == ACCENT ? subColor(c) : accent);
        chev.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(chev);
        return row;
    }

    /** 缩进子行（挂在某个开关下方的二级操作）。 */
    static void indent(View row, Context c) {
        row.setPadding(dp(c, 36), dp(c, 8), dp(c, 16), dp(c, 8));
    }

    /** 页脚版本号。 */
    static View footer(Context c, String text) {
        TextView v = new TextView(c);
        v.setText(text);
        v.setTextSize(13);
        v.setGravity(Gravity.CENTER);
        v.setTextColor(muteColor(c));
        v.setPadding(dp(c, 16), dp(c, 24), dp(c, 16), dp(c, 20));
        return v;
    }

    // ── Switch 着色（API 21+）──────────────────────────────────────
    private static void tintSwitch(Switch sw, int accent) {
        if (Build.VERSION.SDK_INT < 21) return;
        try {
            int trackOn = (accent & 0x00FFFFFF) | 0x66000000;
            int trackOff = 0x33808080;
            sw.setThumbTintList(new ColorStateList(new int[][] {
                    new int[] { android.R.attr.state_checked },
                    new int[] {}
            }, new int[] { accent, Color.GRAY }));
            sw.setTrackTintList(new ColorStateList(new int[][] {
                    new int[] { android.R.attr.state_checked },
                    new int[] {}
            }, new int[] { trackOn, trackOff }));
        } catch (Throwable ignored) { }
    }
}
