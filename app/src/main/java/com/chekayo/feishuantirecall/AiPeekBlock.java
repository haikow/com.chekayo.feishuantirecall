package com.chekayo.feishuantirecall;

import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;

/**
 * 聊天输入框上方 AI 预览与速览（AtKnowledgeAiContentView / AISmartReplyContentView）：
 * - 原生显示（PEEK_NATIVE）：保持飞书原有 2 行预览及点击进详情页行为
 * - 原地展开收起（PEEK_FOLDED，默认）：折叠态保留紧凑 2 行预览并在 × 左侧加 ▾ 箭头；
 *   点预览正文或 ▾ 直接原地展开完整富文本（含 [1][2] 引用跳转、底部参考资料清单、长按选字复制），
 *   不跳原生详情也不触发额度校验；点 ▴ 或空白正文收起，点 × 走宿主原生关闭
 * - 完全隐藏（PEEK_HIDDEN）：隐藏整个预览卡片
 */
public final class AiPeekBlock implements View.OnAttachStateChangeListener, Runnable {
    private static final int TAG = 0x70e0b10c;
    private static final String[] TITLES = {"消息速览", "消息预览", "相关知识", "豆包工作", "智能回复"};
    private static final WeakHashMap<View, Boolean> ACTIVE = new WeakHashMap<View, Boolean>();
    private static volatile boolean installed;
    private static volatile boolean hostHooksInstalled;

    private final TextView text;
    private ViewGroup body;
    private ViewGroup card;
    private FrameLayout container;
    private View closeLayout;
    private ImageView iconView;
    private TextView expandArrow;
    private AiRichContent.ExpandedPanel expandedPanel;
    private View touchBoundTarget;
    private View layoutBoundClose;
    private final View.OnLayoutChangeListener closeLayoutWatcher = new View.OnLayoutChangeListener() {
        @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                             int ol, int ot, int or, int ob) {
            if (expandArrow != null && expandArrow.getVisibility() == View.VISIBLE) {
                positionExpandArrow();
            }
        }
    };

    private AiRichContent.Payload richPayload;
    private String prefixHint = "";
    private boolean hostStructuredCard;

    private int requestedVisibility = View.VISIBLE;
    private int savedBodyPaddingEnd = -1;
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
        install(null);
    }

    public static synchronized void install(ClassLoader cl) {
        AiRichContent.setHostClassLoader(cl);
        if (!installed) {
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
        if (cl != null && !hostHooksInstalled) {
            hostHooksInstalled = true;
            installAtKnowledgeHooks(cl);
            installSmartReplyContentHooks(cl);
        }
    }

    private static void installAtKnowledgeHooks(ClassLoader cl) {
        try {
            Class<?> viewCls = Reflect.findClass("com.ss.android.lark.atknowledgeai.AtKnowledgeAiContentView", cl);
            Class<?> stateCls = Reflect.findClass(
                    "com.ss.android.lark.chat.entity.message.content.AtKnowledgeReplyQueryState", cl);
            for (String mName : new String[]{"setContentWhenOver", "setContentWhenTransmitting"}) {
                try {
                    Method m = Reflect.findMethodExact(viewCls, mName, stateCls);
                    HookBridge.hook(m, "aipeek.AtKnowledge." + mName, new HookBridge.Callback() {
                        @Override protected void after(HookBridge.CallFrame p) {
                            if (p.thisObject instanceof ViewGroup && p.args.length > 0 && p.args[0] != null) {
                                onAtKnowledgeState((ViewGroup) p.thisObject, p.args[0]);
                            }
                        }
                    });
                } catch (Throwable ignored) { }
            }
            // 拦住宿主点击打开详情/校验额度的 listener（在原地展开模式下转为原地展开）
            for (String listenerClsName : new String[]{
                    "com.ss.android.lark.atknowledgeai.AtKnowledgeAiContentView$contentClickListener$2$a",
                    "com.ss.android.lark.atknowledgeai.AtKnowledgeAiContentView$c",
                    "com.ss.android.lark.atknowledgeai.AtKnowledgeAiContentView$d",
                    "com.ss.android.lark.atknowledgeai.AtKnowledgeAiContentView$e"
            }) {
                hookCardClickListener(cl, listenerClsName, "aipeek.AtKnowledge.click.");
            }
        } catch (Throwable ignored) { }
    }

    private static void installSmartReplyContentHooks(ClassLoader cl) {
        try {
            Class<?> viewCls = Reflect.findClass("com.ss.android.lark.aismartreply.AISmartReplyContentView", cl);
            Class<?> resultCls = Reflect.findClass("com.ss.android.lark.aismartreply.ContentAISmartReplyResult", cl);
            Method setContent = Reflect.findMethodExact(viewCls, "setContent", resultCls);
            HookBridge.hook(setContent, "aipeek.SmartReplyView.setContent", new HookBridge.Callback() {
                @Override protected void after(HookBridge.CallFrame p) {
                    if (p.thisObject instanceof ViewGroup && p.args.length > 0 && p.args[0] != null) {
                        onSmartReplyResult((ViewGroup) p.thisObject, p.args[0]);
                    }
                }
            });
            hookCardClickListener(cl,
                    "com.ss.android.lark.aismartreply.AISmartReplyContentView$contentClickListener$2$a",
                    "aipeek.SmartReplyView.click.");
        } catch (Throwable ignored) { }
    }

    private static void hookCardClickListener(ClassLoader cl, String clsName, String idPrefix) {
        try {
            Class<?> lCls = Reflect.findClass(clsName, cl);
            for (Method m : lCls.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                if (!"onSingleClick".equals(m.getName()) && !"onClick".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 1 || ps[0] != View.class) continue;
                HookBridge.hook(m, idPrefix + lCls.getSimpleName() + "." + m.getName(), new HookBridge.Callback() {
                    @Override protected void before(HookBridge.CallFrame p) {
                        if (Config.aiPeekMode != Config.PEEK_FOLDED) return;
                        ViewGroup hostCard = readOuterCard(p.thisObject);
                        if (hostCard == null) return;
                        AiPeekBlock current = binding(hostCard);
                        if (current != null && current.card == hostCard) {
                            p.setResult(null);
                            current.toggleExpanded();
                        }
                    }
                });
            }
        } catch (Throwable ignored) { }
    }

    private static ViewGroup readOuterCard(Object listener) {
        if (listener == null) return null;
        try {
            for (java.lang.reflect.Field f : listener.getClass().getDeclaredFields()) {
                if (!ViewGroup.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                Object v = f.get(listener);
                if (v instanceof ViewGroup) return (ViewGroup) v;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static void onAtKnowledgeState(ViewGroup cardView, Object state) {
        try {
            Object contentRt = callOptional(state, "getContent");
            Object refRt = callOptional(state, "getReference");
            Object refList = callOptional(state, "getReferenceList");
            AiRichContent.Payload payload = AiRichContent.extract(contentRt, refRt, refList);
            TextView tv = findPrimaryTextView(cardView);
            if (tv == null) return;
            AiPeekBlock current = ensureStructuredBinding(cardView, tv);
            if (current == null) return;
            if (payload.hasContent()) current.richPayload = payload;
            current.prefixHint = extractPrefix(tv.getText());
            current.schedule();
        } catch (Throwable ignored) { }
    }

    private static void onSmartReplyResult(ViewGroup cardView, Object result) {
        try {
            Object contentRt = callOptional(result, "getContent");
            Object refRt = callOptional(result, "getReference");
            Object refList = callOptional(result, "getReferenceList");
            AiRichContent.Payload payload = AiRichContent.extract(contentRt, refRt, refList);
            TextView tv = findPrimaryTextView(cardView);
            if (tv == null) return;
            AiPeekBlock current = ensureStructuredBinding(cardView, tv);
            if (current == null) return;
            if (payload.hasContent()) current.richPayload = payload;
            current.prefixHint = extractPrefix(tv.getText());
            current.schedule();
        } catch (Throwable ignored) { }
    }

    private static AiPeekBlock ensureStructuredBinding(ViewGroup cardView, TextView tv) {
        AiPeekBlock current = binding(tv);
        if (current == null) current = new AiPeekBlock(tv);
        current.hostStructuredCard = true;
        return current;
    }

    private static Object callOptional(Object target, String methodName) {
        if (target == null) return null;
        try { return Reflect.callMethod(target, methodName); }
        catch (Throwable ignored) { return null; }
    }

    private static AiPeekBlock binding(View view) {
        if (view == null) return null;
        Object tag = view.getTag(TAG);
        return tag instanceof AiPeekBlock ? (AiPeekBlock) tag : null;
    }

    static boolean isPeekText(CharSequence value) {
        if (value == null || value.length() < 4) return false;
        int start = 0;
        while (start < value.length() && Character.isWhitespace(value.charAt(start))) start++;
        if (start >= value.length()) return false;
        for (String title : TITLES) {
            int end = start + title.length();
            if (end > value.length()
                    || !android.text.TextUtils.regionMatches(value, start, title, 0, title.length())) {
                continue;
            }
            if (end == value.length()) return true;
            char next = value.charAt(end);
            return next == ':' || next == '：' || Character.isWhitespace(next);
        }
        return false;
    }

    static void onConfigChanged() {
        DataViews.MAIN.post(new Runnable() {
            @Override public void run() {
                List<View> snapshot = new ArrayList<View>(ACTIVE.keySet());
                for (View view : snapshot) {
                    AiPeekBlock binding = binding(view);
                    if (binding != null) binding.schedule();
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

    /** 供真实运行和单测/真机验收共同调用的绑定入口。 */
    static void bind(TextView text) {
        bind(text, null);
    }

    static void bind(TextView text, AiRichContent.Payload explicitPayload) {
        AiPeekBlock current = binding(text);
        ResolvedCard resolved = resolveCard(text);
        if (current != null && current.card != null
                && (resolved == null || current.card != resolved.card || current.container != resolved.container)) {
            current.releaseCard();
        }
        boolean matchedText = isPeekText(text.getText());
        boolean structured = current != null && current.hostStructuredCard;
        if (resolved == null || (!matchedText && !structured && explicitPayload == null)) {
            if (current != null) current.dispose();
            return;
        }
        if (current == null) current = new AiPeekBlock(text);
        if (explicitPayload != null && explicitPayload.hasContent()) {
            current.richPayload = explicitPayload;
        }
        if (current.card == null) {
            AiPeekBlock previous = binding(resolved.card);
            if (previous != null && previous != current) previous.dispose();
            current.container = resolved.container;
            current.card = resolved.card;
            current.closeLayout = resolved.closeLayout;
            current.iconView = resolved.iconView;
            current.requestedVisibility = resolved.card.getVisibility();
            resolved.card.setTag(TAG, current);
            ACTIVE.put(text, Boolean.TRUE);
        }
        current.body = resolved.body;
        current.bindCloseLayoutWatcher(resolved.closeLayout);
        current.iconView = resolved.iconView;
        String detectedPrefix = extractPrefix(text.getText());
        if (!detectedPrefix.isEmpty()) current.prefixHint = detectedPrefix;

        if (current.mode != Config.aiPeekMode) {
            current.mode = Config.aiPeekMode;
            current.expanded = false;
            if (installed && current.mode == Config.PEEK_HIDDEN) {
                BlockLog.record("AI预览与速览", resolved.card, "完全隐藏", "");
            }
        }
        current.bindBodyTouchInterceptor();
        current.render();
    }

    private static final class ResolvedCard {
        final FrameLayout container;
        final ViewGroup card;
        final ViewGroup body;
        final View closeLayout;
        final ImageView iconView;

        ResolvedCard(FrameLayout container, ViewGroup card, ViewGroup body, View closeLayout, ImageView iconView) {
            this.container = container;
            this.card = card;
            this.body = body;
            this.closeLayout = closeLayout;
            this.iconView = iconView;
        }
    }

    private static ResolvedCard resolveCard(TextView text) {
        if (text == null) return null;
        View parent1 = text.getParent() instanceof View ? (View) text.getParent() : null;
        if (!(parent1 instanceof ViewGroup)) return null;
        View parent2 = parent1.getParent() instanceof View ? (View) parent1.getParent() : null;

        ViewGroup card;
        ViewGroup body;
        FrameLayout container;

        // 形态 1（AISmartReplyContentView）：text 直接在 card 内，card 在 ai_smart_reply_container 内
        if (parent2 instanceof FrameLayout && isInputSmartReplyContainer((FrameLayout) parent2)) {
            container = (FrameLayout) parent2;
            card = (ViewGroup) parent1;
            body = card;
        } else if (parent2 instanceof ViewGroup) {
            // 形态 2（AtKnowledgeAiContentView / MessagePeekTest）：text -> body -> card -> ai_smart_reply_container
            View parent3 = parent2.getParent() instanceof View ? (View) parent2.getParent() : null;
            if (!(parent3 instanceof FrameLayout) || !isInputSmartReplyContainer((FrameLayout) parent3)) {
                return null;
            }
            container = (FrameLayout) parent3;
            card = (ViewGroup) parent2;
            body = (ViewGroup) parent1;
        } else {
            return null;
        }

        if (!(card.getLayoutParams() instanceof FrameLayout.LayoutParams)) return null;
        View close = findChildByResName(card, "ai_smart_reply_close_layout");
        View icon = findChildByResName(card, "ai_smart_reply_icon");
        return new ResolvedCard(container, card, body, close, icon instanceof ImageView ? (ImageView) icon : null);
    }

    private static boolean isInputSmartReplyContainer(FrameLayout frame) {
        if (!"ai_smart_reply_container".equals(RelatedKnowledgeBlock.resourceName(frame))) return false;
        return frame.getParent() instanceof View
                && "input_shrink".equals(RelatedKnowledgeBlock.resourceName((View) frame.getParent()));
    }

    private static View findChildByResName(ViewGroup root, String name) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (name.equals(RelatedKnowledgeBlock.resourceName(child))) return child;
            if (child instanceof ViewGroup) {
                View nested = findChildByResName((ViewGroup) child, name);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    private static TextView findPrimaryTextView(ViewGroup root) {
        View byId = findChildByResName(root, "ai_smart_reply_tv");
        if (byId instanceof TextView) return (TextView) byId;
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child instanceof TextView) return (TextView) child;
            if (child instanceof ViewGroup) {
                TextView nested = findPrimaryTextView((ViewGroup) child);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    private static String extractPrefix(CharSequence text) {
        if (text == null) return "";
        String s = text.toString().trim();
        int colon = AiRichContent.indexOfPrefixColon(s);
        if (colon > 0) return s.substring(0, colon + 1).trim();
        return "";
    }

    private static String stripPrefix(CharSequence text, String prefix) {
        if (text == null) return "";
        String s = text.toString().trim();
        if (prefix != null && !prefix.isEmpty() && s.startsWith(prefix)) {
            return s.substring(prefix.length()).trim();
        }
        int colon = AiRichContent.indexOfPrefixColon(s);
        if (colon > 0 && colon + 1 < s.length()) {
            return s.substring(colon + 1).trim();
        }
        return s;
    }

    // 分开记录宿主的关闭请求和模块的展开/隐藏动作，恢复模式时不能重新打开已关闭的卡片。
    static int beforeVisibility(View view, int visibility) {
        if (!(view instanceof ViewGroup)) return visibility;
        AiPeekBlock current = binding(view);
        if (current == null || current.applying || current.card != view) return visibility;
        current.requestedVisibility = visibility;
        if (visibility != View.VISIBLE) current.expanded = false;
        current.syncOverlayVisibilityImmediate();
        current.schedule();
        return current.cardVisibility();
    }

    private void syncOverlayVisibilityImmediate() {
        boolean foldedActive = mode == Config.PEEK_FOLDED && requestedVisibility == View.VISIBLE;
        if (expandArrow != null) {
            expandArrow.setVisibility(foldedActive && !expanded ? View.VISIBLE : View.GONE);
        }
        if (expandedPanel != null) {
            expandedPanel.setVisibility(foldedActive && expanded ? View.VISIBLE : View.GONE);
        }
    }

    private int cardVisibility() {
        if (requestedVisibility != View.VISIBLE) return requestedVisibility;
        if (mode == Config.PEEK_HIDDEN) return View.GONE;
        if (mode == Config.PEEK_FOLDED && expanded) return View.GONE;
        return View.VISIBLE;
    }

    private void toggleExpanded() {
        if (mode != Config.PEEK_FOLDED || requestedVisibility != View.VISIBLE || card == null) return;
        expanded = !expanded;
        render();
    }

    private void render() {
        if (card == null || container == null) return;
        boolean foldedActive = mode == Config.PEEK_FOLDED && requestedVisibility == View.VISIBLE;
        boolean showCompactArrow = foldedActive && !expanded;
        boolean showExpanded = foldedActive && expanded;

        applyBodyArrowPadding(showCompactArrow);

        if (showCompactArrow && expandArrow == null) createExpandArrow();
        if (expandArrow != null) {
            expandArrow.setVisibility(showCompactArrow ? View.VISIBLE : View.GONE);
            if (showCompactArrow) positionExpandArrow();
        }

        if (showExpanded) {
            if (expandedPanel == null) createExpandedPanel();
            syncExpandedContent();
            expandedPanel.setVisibility(View.VISIBLE);
        } else if (expandedPanel != null) {
            expandedPanel.setVisibility(View.GONE);
        }

        applying = true;
        try {
            int vis = cardVisibility();
            if (card.getVisibility() != vis) card.setVisibility(vis);
        } finally {
            applying = false;
        }
    }

    private void applyBodyArrowPadding(boolean reserveForArrow) {
        View target = body != null ? body : text;
        if (target == null) return;
        if (reserveForArrow) {
            if (savedBodyPaddingEnd < 0) savedBodyPaddingEnd = target.getPaddingEnd();
            int wanted = savedBodyPaddingEnd + Ui.dp(target.getContext(), 28);
            if (target.getPaddingEnd() != wanted) {
                target.setPaddingRelative(target.getPaddingStart(), target.getPaddingTop(),
                        wanted, target.getPaddingBottom());
            }
        } else if (savedBodyPaddingEnd >= 0) {
            if (target.getPaddingEnd() != savedBodyPaddingEnd) {
                target.setPaddingRelative(target.getPaddingStart(), target.getPaddingTop(),
                        savedBodyPaddingEnd, target.getPaddingBottom());
            }
            savedBodyPaddingEnd = -1;
        }
    }

    private void createExpandArrow() {
        Context ctx = container.getContext();
        expandArrow = AiRichContent.actionIcon(ctx, "▾", "展开预览");
        expandArrow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                toggleExpanded();
            }
        });
        int size = Ui.dp(ctx, 28);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size, Gravity.TOP | Gravity.END);
        lp.topMargin = Ui.dp(ctx, 6);
        lp.setMarginEnd(closeButtonInset(ctx));
        container.addView(expandArrow, lp);
    }

    private void positionExpandArrow() {
        if (expandArrow == null || !(expandArrow.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
        Context ctx = container.getContext();
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) expandArrow.getLayoutParams();
        int marginEnd = closeButtonInset(ctx);
        int top = Ui.dp(ctx, 6);
        if (closeLayout != null && closeLayout.getHeight() > 0) {
            int centerTop = closeLayout.getTop() + (closeLayout.getHeight() - lp.height) / 2;
            if (centerTop >= 0) top = centerTop;
        }
        if (lp.getMarginEnd() != marginEnd || lp.topMargin != top) {
            lp.setMarginEnd(marginEnd);
            lp.topMargin = top;
            expandArrow.setLayoutParams(lp);
        }
    }

    private int closeButtonInset(Context ctx) {
        if (closeLayout != null) {
            if (card != null && card.getWidth() > 0 && closeLayout.getLeft() > 0) {
                int rightSpan = card.getWidth() - closeLayout.getLeft();
                if (rightSpan > 0) return rightSpan;
            }
            int w = closeLayout.getWidth();
            if (w > 0) return w + Ui.dp(ctx, 12);
        }
        return Ui.dp(ctx, 38);
    }

    private void createExpandedPanel() {
        Context ctx = container.getContext();
        expandedPanel = new AiRichContent.ExpandedPanel(ctx, 300, true);
        Drawable bg = card.getBackground();
        if (bg instanceof ColorDrawable) {
            expandedPanel.setBackgroundColor(((ColorDrawable) bg).getColor());
        } else {
            expandedPanel.setBackgroundColor(Ui.cardBg(ctx));
        }
        expandedPanel.setActions(
                new Runnable() {
                    @Override public void run() {
                        if (!expanded) return;
                        expanded = false;
                        render();
                    }
                },
                new Runnable() {
                    @Override public void run() {
                        triggerNativeClose();
                    }
                });
        container.addView(expandedPanel, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
    }

    private void syncExpandedContent() {
        if (expandedPanel == null) return;
        if (iconView != null) {
            expandedPanel.setIconDrawable(iconView.getDrawable());
        } else {
            expandedPanel.setIconDrawable(null);
        }
        AiRichContent.Payload payload = richPayload;
        if (payload == null || !payload.hasContent()) {
            payload = AiRichContent.fromPlainText(stripPrefix(text.getText(), prefixHint));
        }
        expandedPanel.setContent(prefixHint, payload);
    }

    private void triggerNativeClose() {
        expanded = false;
        render();
        if (closeLayout != null && closeLayout.isEnabled()) {
            closeLayout.performClick();
        }
    }

    private void bindCloseLayoutWatcher(View close) {
        this.closeLayout = close;
        if (layoutBoundClose == close) return;
        if (layoutBoundClose != null) layoutBoundClose.removeOnLayoutChangeListener(closeLayoutWatcher);
        layoutBoundClose = close;
        if (layoutBoundClose != null) layoutBoundClose.addOnLayoutChangeListener(closeLayoutWatcher);
    }

    private void bindBodyTouchInterceptor() {
        final View target = body != null ? body : card;
        if (target == null || target == touchBoundTarget) return;
        if (touchBoundTarget != null) {
            touchBoundTarget.setOnTouchListener(null);
        }
        touchBoundTarget = target;
        final int slop = ViewConfiguration.get(target.getContext()).getScaledTouchSlop();
        target.setOnTouchListener(new View.OnTouchListener() {
            private float downX;
            private float downY;
            private boolean moved;

            @Override public boolean onTouch(View v, MotionEvent event) {
                if (mode != Config.PEEK_FOLDED || requestedVisibility != View.VISIBLE || expanded) {
                    return false;
                }
                if (isInsideCloseLayout(v, event)) return false;
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    downX = event.getX();
                    downY = event.getY();
                    moved = false;
                    return true;
                } else if (action == MotionEvent.ACTION_MOVE) {
                    if (Math.abs(event.getX() - downX) > slop || Math.abs(event.getY() - downY) > slop) {
                        moved = true;
                    }
                    return true;
                } else if (action == MotionEvent.ACTION_UP) {
                    if (!moved) toggleExpanded();
                    return true;
                }
                return false;
            }
        });
    }

    private boolean isInsideCloseLayout(View touchView, MotionEvent event) {
        if (closeLayout == null || closeLayout.getVisibility() != View.VISIBLE) return false;
        if (touchView != card) return false;
        float x = event.getX();
        float y = event.getY();
        return x >= closeLayout.getLeft() && x <= closeLayout.getRight()
                && y >= closeLayout.getTop() && y <= closeLayout.getBottom();
    }

    private void releaseCard() {
        if (card == null) return;
        ACTIVE.remove(text);
        if (touchBoundTarget != null) {
            touchBoundTarget.setOnTouchListener(null);
            touchBoundTarget = null;
        }
        if (layoutBoundClose != null) {
            layoutBoundClose.removeOnLayoutChangeListener(closeLayoutWatcher);
            layoutBoundClose = null;
        }
        applyBodyArrowPadding(false);
        card.setTag(TAG, null);
        if (expandArrow != null && container != null) container.removeView(expandArrow);
        if (expandedPanel != null && container != null) container.removeView(expandedPanel);
        applying = true;
        try {
            card.setVisibility(requestedVisibility);
        } finally {
            applying = false;
        }
        expandArrow = null;
        expandedPanel = null;
        closeLayout = null;
        iconView = null;
        body = card = null;
        container = null;
        mode = -1;
        expanded = false;
    }

    private void dispose() {
        releaseCard();
        text.removeOnAttachStateChangeListener(this);
        text.setTag(TAG, null);
    }

    /** 仅供单测/真机验收读取当前展开面板。 */
    static AiRichContent.ExpandedPanel expandedPanelFor(View cardOrText) {
        AiPeekBlock b = binding(cardOrText);
        return b != null ? b.expandedPanel : null;
    }

    /** 仅供单测/真机验收读取折叠态右侧展开箭头。 */
    static TextView expandArrowFor(View cardOrText) {
        AiPeekBlock b = binding(cardOrText);
        return b != null ? b.expandArrow : null;
    }
}
