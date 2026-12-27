package com.magpie.android;

import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.widget.TextView;

/**
 * 圆角小方块勾选框（替代系统默认的方框 CheckBox，视觉统一）。
 * 选中：主色填充 + 白色「✓」；未选：透明底 + 浅灰描边。
 * 文字颜色直接用 TextView.setTextColor，绝不把 ARGB 传给 Ui.text 的角色参数。
 */
final class RoundCheck extends TextView {

    private final Ui ui;
    private boolean checked;

    private RoundCheck(Context ctx, Ui ui, boolean on, int sizeDp) {
        super(ctx);
        this.ui = ui;
        setGravity(Gravity.CENTER);
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(sizeDp * 0.62f));
        setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        setIncludeFontPadding(false);
        this.checked = on;
        applyStyle();
    }

    static RoundCheck make(Context ctx, Ui ui, boolean on) {
        return new RoundCheck(ctx, ui, on, 20);
    }

    static RoundCheck make(Context ctx, Ui ui, boolean on, int sizeDp) {
        return new RoundCheck(ctx, ui, on, sizeDp);
    }

    boolean isChecked() {
        return checked;
    }

    void setChecked(boolean on) {
        this.checked = on;
        applyStyle();
    }

    private void applyStyle() {
        setText(checked ? "✓" : "");
        if (checked) {
            setTextColor(Color.WHITE);
            setBackground(ui.round(ui.col(M3.PRIMARY), 6f));
        } else {
            setTextColor(Color.TRANSPARENT);
            setBackground(ui.roundStroke(Color.TRANSPARENT, 6f, ui.col(M3.OUTLINE), 1.4f));
        }
    }
}
