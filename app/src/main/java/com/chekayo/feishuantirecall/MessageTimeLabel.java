package com.chekayo.feishuantirecall;

import android.view.View;
import android.widget.TextView;

/** 单条消息的时间显示状态，不保存消息正文，也不替换宿主点击监听。 */
class MessageTimeLabel {
    final long seconds;
    final CharSequence original;
    final boolean originalClickable;
    int visibility;
    boolean expanded;
    private CharSequence applied;
    private String appliedValue;
    private int appliedVisibility;
    private boolean madeClickable;

    MessageTimeLabel(long seconds, TextView view) {
        this.seconds = seconds;
        original = view.getText();
        visibility = view.getVisibility();
        originalClickable = view.isClickable();
    }

    void apply(TextView view, boolean always, boolean formatting, String pattern) {
        if (!always && !formatting) { restore(view); return; }
        if (seconds <= 0 || seconds > Long.MAX_VALUE / 1000) { restore(view); return; }
        String compact = formatting ? MessageTimeFormat.format(seconds, pattern)
                : original != null && original.length() > 0 ? original.toString()
                : MessageTimeFormat.format(seconds, "{relative} HH:mm:ss");
        String value = expanded ? MessageTimeFormat.format(seconds, MessageTimeFormat.DEFAULT) : compact;
        view.setText(value);
        view.setVisibility(always ? View.VISIBLE : visibility);
        if (!view.isClickable()) { view.setClickable(true); madeClickable = true; }
        applied = view.getText();
        appliedValue = applied.toString();
        appliedVisibility = view.getVisibility();
    }

    Click beforeClick(TextView view) {
        if (view.getVisibility() != View.VISIBLE || !ownsText(view)) return null;
        return new Click(this, view.getText(), view.getText().toString(), view.getVisibility());
    }

    boolean afterClick(TextView view, Click before, boolean always, boolean formatting, String pattern) {
        if (before == null || before.owner != this || !always && !formatting
                || view.getText() != before.text || !before.value.contentEquals(view.getText())
                || view.getVisibility() != before.visibility) return false;
        expanded = !expanded;
        apply(view, always, formatting, pattern);
        return true;
    }

    boolean ownsText(TextView view) {
        return applied != null && view.getText() == applied && appliedValue.contentEquals(view.getText());
    }

    void restore(TextView view) {
        if (ownsText(view)) view.setText(original);
        if (applied != null && view.getVisibility() == appliedVisibility) view.setVisibility(visibility);
        if (madeClickable && !originalClickable && !view.hasOnClickListeners()) view.setClickable(false);
        applied = null;
        expanded = false;
    }

    static final class Click {
        final MessageTimeLabel owner;
        final CharSequence text;
        final String value;
        final int visibility;
        Click(MessageTimeLabel owner, CharSequence text, String value, int visibility) {
            this.owner = owner; this.text = text; this.value = value; this.visibility = visibility;
        }
    }
}
