package com.chekayo.feishuantirecall;

import android.content.Context;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.WeakHashMap;

/** 消息速览只在聊天输入区内处理。保留宿主卡片、正文和点击事件。 */
public final class AiPeekBlock implements View.OnAttachStateChangeListener, Runnable {
    private static final int TAG = 0x70e0b10c;
    private static final String[] TITLES = {"消息速览", "消息预览"};
    private static final WeakHashMap<TextView, Boolean> ACTIVE = new WeakHashMap<>();
    private static volatile boolean installed;

    private final TextView text;
    private ViewGroup body;
    private ViewGroup card;
    private FrameLayout container;
    private LinearLayout bar;
    private TextView toggle;
    private int requestedVisibility;
    private int originalMargin;
    private int mode = -1;
    private boolean expanded;
    private boolean applying;
    private boolean queued;

    private AiPeekBlock(TextView text) {
        this.text = text;
        text.setTag(TAG, this);
        text.addOnAttachStateChangeListener(this);
    }

    public static synchronized void install() {
        if (installed) return;
        installed = true;
        ViewHookHub.addSetTextListener(new ViewHookHub.SetTextListener() {
            @Override public void afterSetText(TextView view, CharSequence value) {
                if (Looper.myLooper() != Looper.getMainLooper()) return;
                AiPeekBlock binding = binding(view);
                if (binding == null) {
                    if (!isPeekText(value)) return;
                    binding = new AiPeekBlock(view);
                }
                if (view.isAttachedToWindow()) binding.schedule();
            }
        });
        ViewHookHub.addSetVisibilityListener(new ViewHookHub.SetVisibilityListener() {
            @Override public int beforeSetVisibility(View view, int visibility) {
                return beforeVisibility(view, visibility);
            }
        });
    }

    private static AiPeekBlock binding(View view) {
        Object tag = view.getTag(TAG);
        return tag instanceof AiPeekBlock ? (AiPeekBlock) tag : null;
    }

    static boolean isPeekText(CharSequence value) {
        if (value == null || value.length() < 4) return false;
        int start = 0;
        while (start < value.length() && Character.isWhitespace(value.charAt(start))) start++;
        if (start == value.length() || value.charAt(start) != '消') return false;
        for (String title : TITLES) {
            int end = start + title.length();
            if (end > value.length() || !android.text.TextUtils.regionMatches(value, start, title, 0, title.length()))
                continue;
            if (end == value.length()) return true;
            char next = value.charAt(end);
            return next == ':' || next == '：' || Character.isWhitespace(next);
        }
        return false;
    }

    static void onConfigChanged() {
        if (!installed) return;
        DataViews.MAIN.post(new Runnable() {
            @Override public void run() {
                for (TextView view : ACTIVE.keySet()) {
                    AiPeekBlock binding = binding(view);
                    if (binding != null && binding.mode != Config.aiPeekMode) binding.schedule();
                }
            }
        });
    }

    private void schedule() {
        if (queued) return;
        queued = true;
        DataViews.MAIN.post(this);
    }

    @Override public void onViewAttachedToWindow(View view) { schedule(); }

    @Override public void onViewDetachedFromWindow(View view) {
        // 等父容器完成 detach，避免在遍历子节点时移除标题栏。
        schedule();
    }

    @Override public void run() {
        queued = false;
        if (binding(text) != this) return;
        try {
            if (!text.isAttachedToWindow()) releaseCard();
            else bind(text);
        } catch (RuntimeException failure) {
            releaseCard();
        }
    }

    static void bind(TextView text) {
        AiPeekBlock current = binding(text);
        ViewGroup body = text.getParent() instanceof ViewGroup ? (ViewGroup) text.getParent() : null;
        ViewGroup card = body != null && body.getParent() instanceof ViewGroup
                ? (ViewGroup) body.getParent() : null;
        FrameLayout frame = card != null && card.getParent() instanceof FrameLayout
                ? (FrameLayout) card.getParent() : null;
        if (current != null && current.card != null && (current.card != card || current.container != frame))
            current.releaseCard();
        if (!isPeekText(text.getText()) || frame == null || !body.isClickable()
                || !(card.getLayoutParams() instanceof FrameLayout.LayoutParams)
                || !"ai_smart_reply_container".equals(RelatedKnowledgeBlock.resourceName(frame))
                || !(frame.getParent() instanceof View)
                || !"input_shrink".equals(RelatedKnowledgeBlock.resourceName((View) frame.getParent()))) {
            if (current != null) current.dispose();
            return;
        }
        if (current == null) current = new AiPeekBlock(text);
        if (current.card == null) {
            AiPeekBlock previous = binding(card);
            if (previous != null) previous.dispose();
            current.container = frame;
            current.card = card;
            current.requestedVisibility = card.getVisibility();
            current.originalMargin = ((FrameLayout.LayoutParams) card.getLayoutParams()).topMargin;
            card.setTag(TAG, current);
            ACTIVE.put(text, true);
        }
        current.body = body;
        if (current.mode != Config.aiPeekMode) {
            current.mode = Config.aiPeekMode;
            current.expanded = false;
            if (installed && current.mode == Config.PEEK_HIDDEN)
                BlockLog.record("消息速览", card, "完全隐藏", "");
        }
        current.render();
    }

    // 分开记录宿主的关闭请求和模块的折叠动作，恢复模式时不能重新打开已关闭的卡片。
    static int beforeVisibility(View view, int visibility) {
        if (!(view instanceof ViewGroup)) return visibility;
        AiPeekBlock current = binding(view);
        if (current == null || current.applying || current.card != view) return visibility;
        current.requestedVisibility = visibility;
        if (visibility != View.VISIBLE) current.expanded = false;
        if (current.bar != null) current.bar.setVisibility(current.showHeader() ? View.VISIBLE : View.GONE);
        current.schedule();
        return current.cardVisibility();
    }

    private boolean showHeader() {
        return mode == Config.PEEK_FOLDED && requestedVisibility == View.VISIBLE;
    }

    private int cardVisibility() {
        if (requestedVisibility != View.VISIBLE) return requestedVisibility;
        return mode == Config.PEEK_HIDDEN || (mode == Config.PEEK_FOLDED && !expanded)
                ? View.GONE : View.VISIBLE;
    }

    private void render() {
        boolean show = showHeader();
        if (show && bar == null) createHeader();
        if (bar != null) {
            bar.setVisibility(show ? View.VISIBLE : View.GONE);
            Ui.textIfChanged(toggle, expanded ? "消息速览  ▴" : "消息速览  ▾");
            toggle.setContentDescription(expanded ? "收起消息速览" : "展开消息速览");
        }
        int offset = show && expanded ? bar.getLayoutParams().height : 0;
        setMargin(originalMargin + offset);
        applying = true;
        try {
            int visibility = cardVisibility();
            if (card.getVisibility() != visibility) card.setVisibility(visibility);
        } finally {
            applying = false;
        }
    }

    private void setMargin(int margin) {
        if (!(card.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        if (lp.topMargin == margin) return;
        lp.topMargin = margin;
        card.setLayoutParams(lp);
    }

    private void createHeader() {
        Context context = container.getContext();
        bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        toggle = button(context, Ui.titleColor(context));
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!showHeader() || card == null) return;
                expanded = !expanded;
                render();
            }
        });
        bar.addView(toggle, new LinearLayout.LayoutParams(0, -1, 1f));
        TextView detail = button(context, Ui.accent(context));
        detail.setText("查看详情");
        detail.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!showHeader() || body == null || !body.isEnabled() || !v.isShown()) return;
                if (text.getParent() == body && body.getParent() == card && card.getParent() == container
                        && isPeekText(text.getText())) body.performClick();
            }
        });
        bar.addView(detail, new LinearLayout.LayoutParams(-2, -1));
        container.addView(bar, new FrameLayout.LayoutParams(-1, Ui.dp(context, 40), Gravity.TOP));
    }

    private static TextView button(Context context, int color) {
        TextView view = new TextView(context);
        view.setTextColor(color);
        view.setTextSize(14);
        view.setSingleLine(true);
        view.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        int pad = Ui.dp(context, 14);
        view.setPadding(pad, 0, pad, 0);
        android.util.TypedValue background = new android.util.TypedValue();
        if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, background, true))
            view.setBackgroundResource(background.resourceId);
        return view;
    }

    private void releaseCard() {
        if (card == null) return;
        ACTIVE.remove(text);
        card.setTag(TAG, null);
        if (bar != null) container.removeView(bar);
        setMargin(originalMargin);
        card.setVisibility(requestedVisibility);
        bar = null;
        toggle = null;
        body = card = null;
        container = null;
        mode = -1;
    }

    private void dispose() {
        releaseCard();
        text.removeOnAttachStateChangeListener(this);
        text.setTag(TAG, null);
    }
}
