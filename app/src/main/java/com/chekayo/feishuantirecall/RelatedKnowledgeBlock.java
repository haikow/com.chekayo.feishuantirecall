package com.chekayo.feishuantirecall;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.ReplacementSpan;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 消息下方 AI 预览条（「相关知识 / 豆包工作 / 已采纳相关知识」，reply_layout → ai_smart_reply_stub → ai_smart_reply_tip）：
 * 统一受 Config.aiPeekMode 控制：
 * - PEEK_NATIVE (0)：原生显示，点击走飞书原详情页
 * - PEEK_FOLDED (1，默认)：折叠态保留原生紧凑预览条，去掉冗余「查看/展开」蓝字并在 × 左侧加 ▾ 箭头；
 *   点击预览条原地展开完整富文本（含 [1][2] 引用跳转、底部参考资料清单、长按选字复制），不走额度校验；
 *   点 ▴ 或空白正文收起，点 × 走宿主原生关闭
 * - PEEK_HIDDEN (2)：整块隐藏推荐区域（reply_layout 无其他可见子节点时一并折叠）
 */
public final class RelatedKnowledgeBlock {
    private RelatedKnowledgeBlock() { }

    private static final int TAG_TIP_STATE = 0x70e0b20d;
    private static final int MAX_EXPANDED_KEYS = 128;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<View, Boolean> PENDING =
            Collections.synchronizedMap(new WeakHashMap<View, Boolean>());
    private static final Map<View, Boolean> CANDIDATES = new WeakHashMap<View, Boolean>();
    private static final Map<View, State> HIDDEN = new WeakHashMap<View, State>();
    private static final Map<View, Boolean> ACTIVE_TIPS = new WeakHashMap<View, Boolean>();
    private static final Set<String> EXPANDED_KEYS = Collections.synchronizedSet(new LinkedHashSet<String>());
    private static final Map<android.content.res.Resources, Map<Integer, String>> RESOURCE_NAMES =
            Collections.synchronizedMap(new WeakHashMap<android.content.res.Resources, Map<Integer, String>>());

    private static volatile boolean installed;
    private static volatile boolean hostHooksInstalled;
    private static boolean changingVisibility;
    private static boolean reapplyingText;
    private static long lastLogAt;
    private static volatile Method ellipsizeSetTextMethod;

    private static final class State {
        int visibility;
        State(int visibility) { this.visibility = visibility; }
    }

    private static final class TipState {
        String itemKey = "";
        String msgKey = "";
        String replyKey = "";
        CharSequence originalBody;
        CharSequence originalSuffix;
        int originalMaxLines = 2;
        ClickableSpan nativeCloseSpan;
        AiRichContent.Payload directPayload;
        AiRichContent.ExpandedPanel expandedPanel;
    }

    public static synchronized void install() {
        install(null);
    }

    public static synchronized void install(ClassLoader cl) {
        AiRichContent.setHostClassLoader(cl);
        if (!installed) {
            installed = true;
            ViewHookHub.addAddViewListener(new ViewHookHub.AddViewListener() {
                @Override public boolean beforeAddView(ViewGroup parent, View child) { return false; }
                @Override public void afterAddView(ViewGroup parent, View child) {
                    if (isAiNode(child) || isReplyLayout(parent)) schedule(parent);
                }
            });
            hook(View.class, "setId", new Class<?>[]{int.class}, new HookBridge.Callback() {
                @Override protected void after(HookBridge.CallFrame p) {
                    try {
                        View v = (View) p.thisObject;
                        if (onMainThread() && HIDDEN.containsKey(v) && !isAiNode(v) && !isReplyLayout(v)) restore(v);
                        if (isAiNode(v) || isReplyLayout(v) || (onMainThread() && HIDDEN.containsKey(v))) schedule(v);
                    } catch (Throwable ignored) { }
                }
            });
            hook(View.class, "onAttachedToWindow", new Class<?>[0], new HookBridge.Callback() {
                @Override protected void after(HookBridge.CallFrame p) {
                    try {
                        View v = (View) p.thisObject;
                        if (isAiNode(v) || isReplyLayout(v)) schedule(v);
                    } catch (Throwable ignored) { }
                }
            });
            hook(View.class, "onDetachedFromWindow", new Class<?>[0], new HookBridge.Callback() {
                @Override protected void after(HookBridge.CallFrame p) {
                    try {
                        if (onMainThread()) restore((View) p.thisObject);
                    } catch (Throwable ignored) { }
                }
            });
            ViewHookHub.addSetVisibilityListener(new ViewHookHub.SetVisibilityListener() {
                @Override public int beforeSetVisibility(View v, int visibility) {
                    if (!onMainThread() || changingVisibility) return visibility;
                    int out = visibility;
                    if (shouldBlock(v)) {
                        CANDIDATES.put(v, Boolean.TRUE);
                        if (Config.aiPeekMode == Config.PEEK_HIDDEN) {
                            if (visibility == View.VISIBLE) record(v, "完全隐藏");
                            State state = HIDDEN.get(v);
                            if (state == null) HIDDEN.put(v, new State(visibility));
                            else state.visibility = visibility;
                            out = View.GONE;
                        } else {
                            HIDDEN.remove(v);
                            TipState ts = tipState(v);
                            if (ts != null && Config.aiPeekMode == Config.PEEK_FOLDED && isExpanded(ts.itemKey)
                                    && visibility == View.VISIBLE) {
                                out = View.GONE;
                            }
                        }
                        schedule(v);
                    } else if (HIDDEN.containsKey(v)) {
                        HIDDEN.remove(v);
                    }
                    Object parent = v.getParent();
                    if (parent instanceof View && isReplyLayout((View) parent)) schedule((View) parent);
                    return out;
                }
            });
            HookBridge.log("[fucklark] 消息下方AI预览: ai_smart_reply 资源 hooks 已安装");
        }
        if (cl != null && !hostHooksInstalled) {
            hostHooksInstalled = true;
            installHostMessagePreviewHooks(cl);
        }
    }

    private static void installHostMessagePreviewHooks(ClassLoader cl) {
        hookPushRecommendSources(cl);
        hookSmartReplyEntity(cl);
        hookBlockBinders(cl);
        hookEllipsizeAddSuffixView(cl);
    }

    private static void hookPushRecommendSources(ClassLoader cl) {
        try {
            Class<?> pluginCls = Reflect.findClass("com.ss.android.lark.aismartreply.AddSmartReplyEntryInfoPlugin", cl);
            Class<?> pushCls = Reflect.findClass("com.bytedance.lark.pb.im.v1.PushAIReplyRecommend", cl);
            for (Method m : pluginCls.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 1 || ps[0] != pushCls) continue;
                HookBridge.hook(m, "relknow.PushRecommend." + m.getName(), new HookBridge.Callback() {
                    @Override protected void after(HookBridge.CallFrame p) {
                        if (p.args.length > 0 && p.args[0] != null) capturePushRecommend(p.args[0]);
                    }
                });
            }
        } catch (Throwable ignored) { }
    }

    private static void capturePushRecommend(Object push) {
        try {
            Object richText = readField(push, "rich_text");
            Object references = readField(push, "references");
            Object refList = readField(push, "reference_list");
            AiRichContent.Payload payload = AiRichContent.extract(richText, references, refList);
            if (!payload.hasContent()) return;
            Object msgId = readField(push, "message_id");
            Object aiReplyId = readField(push, "ai_reply_id");
            if (msgId != null) AiRichContent.cachePayload("msg:" + msgId, payload);
            if (aiReplyId instanceof String && !((String) aiReplyId).isEmpty()) {
                AiRichContent.cachePayload("reply:" + aiReplyId, payload);
            }
            String snip = AiRichContent.snippetKey(payload.bodyText);
            if (!snip.isEmpty()) AiRichContent.cachePayload("snip:" + snip, payload);
        } catch (Throwable ignored) { }
    }

    private static void hookSmartReplyEntity(ClassLoader cl) {
        try {
            Class<?> entityCls = Reflect.findClass("com.ss.android.lark.chat.entity.message.AISmartReply", cl);
            Method parseToVO = Reflect.findMethodExact(entityCls, "parseToVO");
            HookBridge.hook(parseToVO, "relknow.AISmartReply.parseToVO", new HookBridge.Callback() {
                @Override protected void after(HookBridge.CallFrame p) {
                    if (p.thisObject == null) return;
                    try {
                        Object content = Reflect.callMethod(p.thisObject, "getContent");
                        Object refs = Reflect.callMethod(p.thisObject, "getReferences");
                        Object refItems = Reflect.callMethod(p.thisObject, "getReferenceItems");
                        AiRichContent.Payload payload = AiRichContent.extract(content, refs, refItems);
                        if (!payload.hasContent()) return;
                        Object msgId = Reflect.callMethod(p.thisObject, "getMessageId");
                        Object replyId = Reflect.callMethod(p.thisObject, "getAiReplyId");
                        if (msgId != null) AiRichContent.cachePayload("msg:" + msgId, payload);
                        if (replyId instanceof String && !((String) replyId).isEmpty()) {
                            AiRichContent.cachePayload("reply:" + replyId, payload);
                        }
                        String snip = AiRichContent.snippetKey(payload.bodyText);
                        if (!snip.isEmpty()) AiRichContent.cachePayload("snip:" + snip, payload);
                        if (p.getResult() != null) AiRichContent.cacheForObject(p.getResult(), payload);
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) { }
    }

    private static void hookBlockBinders(ClassLoader cl) {
        // 1) AISmartReplyBlock.B(holder, msgItem, SmartReplyEntryInfo)
        try {
            Class<?> blockCls = Reflect.findClass(
                    "com.ss.android.lark.chat.chatwindow.biz.component.messagelist.render.block.smartreply.AISmartReplyBlock", cl);
            Class<?> entryCls = Reflect.findClass("com.ss.android.lark.chat.entity.message.SmartReplyEntryInfo", cl);
            for (Method m : blockCls.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 3 || ps[2] != entryCls) continue;
                HookBridge.hook(m, "relknow.AISmartReplyBlock.bind", new HookBridge.Callback() {
                    @Override protected void before(HookBridge.CallFrame p) {
                        if (p.args.length < 3) return;
                        View tip = extractTipFromHolder(p.args[0]);
                        if (tip == null) return;
                        TipState ts = ensureTipState(tip);
                        String msgId = callString(p.args[1], "getId");
                        String replyId = callString(p.args[2], "getAiMessageId");
                        ts.msgKey = !msgId.isEmpty() ? "msg:" + msgId : "";
                        ts.replyKey = !replyId.isEmpty() ? "reply:" + replyId : "";
                        ts.directPayload = null;
                        ts.itemKey = !ts.replyKey.isEmpty() ? ts.replyKey : ts.msgKey;
                    }
                });
                break;
            }
        } catch (Throwable ignored) { }

        // 2) AISmartApplyAnswerBlock.z(holder, message.a vo, msgItem)
        try {
            Class<?> blockCls = Reflect.findClass(
                    "com.ss.android.lark.chat.chatwindow.biz.component.messagelist.render.block.smartreply.AISmartApplyAnswerBlock", cl);
            Class<?> voCls = Reflect.findClass("com.ss.android.lark.chat.entity.message.a", cl);
            for (Method m : blockCls.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 3 || ps[1] != voCls) continue;
                HookBridge.hook(m, "relknow.AISmartApplyAnswerBlock.bind", new HookBridge.Callback() {
                    @Override protected void before(HookBridge.CallFrame p) {
                        if (p.args.length < 3) return;
                        View tip = extractTipFromHolder(p.args[0]);
                        if (tip == null) return;
                        TipState ts = ensureTipState(tip);
                        String msgId = callString(p.args[2], "getId");
                        Object vo = p.args[1];
                        String replyId = readStringField(vo, "b");
                        if (msgId.isEmpty()) {
                            Object mid = readField(vo, "a");
                            if (mid != null) msgId = String.valueOf(mid);
                        }
                        ts.msgKey = !msgId.isEmpty() ? "msg:" + msgId : "";
                        ts.replyKey = !replyId.isEmpty() ? "reply:" + replyId : "";
                        ts.directPayload = AiRichContent.findForObject(vo);
                        ts.itemKey = !ts.replyKey.isEmpty() ? ts.replyKey : ts.msgKey;
                    }
                });
                break;
            }
        } catch (Throwable ignored) { }
    }

    private static void hookEllipsizeAddSuffixView(ClassLoader cl) {
        try {
            Class<?> tipCls = Reflect.findClass(
                    "com.ss.android.lark.chat.chatwindow.biz.component.messagelist.render.block.smartreply.EllipsizeAddSuffixView", cl);
            for (Method m : tipCls.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 3 && ps[0] == CharSequence.class
                        && ps[1] == CharSequence.class && ps[2] == int.class) {
                    m.setAccessible(true);
                    ellipsizeSetTextMethod = m;
                    HookBridge.hook(m, "relknow.EllipsizeAddSuffixView.setText", new HookBridge.Callback() {
                        @Override protected void before(HookBridge.CallFrame p) {
                            if (reapplyingText || !(p.thisObject instanceof View)) return;
                            View tip = (View) p.thisObject;
                            CharSequence body = p.args[0] instanceof CharSequence ? (CharSequence) p.args[0] : "";
                            CharSequence suffix = p.args[1] instanceof CharSequence ? (CharSequence) p.args[1] : "";
                            int maxLines = p.args[2] instanceof Integer ? ((Integer) p.args[2]).intValue() : 2;
                            TipState ts = ensureTipState(tip);
                            ts.originalBody = body;
                            ts.originalSuffix = suffix;
                            ts.originalMaxLines = maxLines;
                            ts.nativeCloseSpan = extractCloseSpan(suffix);
                            if (ts.itemKey.isEmpty()) {
                                String snip = AiRichContent.snippetKey(body);
                                if (!snip.isEmpty()) ts.itemKey = "snip:" + snip;
                            }
                            ACTIVE_TIPS.put(tip, Boolean.TRUE);
                            if (Config.aiPeekMode == Config.PEEK_FOLDED) {
                                p.args[1] = buildCompactFoldedSuffix(tip.getContext(), suffix);
                            }
                        }

                        @Override protected void after(HookBridge.CallFrame p) {
                            if (reapplyingText || !(p.thisObject instanceof View)) return;
                            syncTipPresentation((View) p.thisObject);
                        }
                    });
                    break;
                }
            }

            Method performClick = Reflect.findMethodExact(tipCls, "performClick");
            HookBridge.hook(performClick, "relknow.EllipsizeAddSuffixView.performClick", new HookBridge.Callback() {
                @Override protected void before(HookBridge.CallFrame p) {
                    if (Config.aiPeekMode != Config.PEEK_FOLDED || !(p.thisObject instanceof View)) return;
                    View tip = (View) p.thisObject;
                    TipState ts = tipState(tip);
                    if (ts == null || ts.originalBody == null) return;
                    p.setResult(Boolean.TRUE);
                    toggleExpanded(tip, ts);
                }
            });
        } catch (Throwable ignored) { }
    }

    /**
     * 折叠态去掉原生蓝色「查看 / 展开」文字，仅保留轻量 ▾ 箭头与原生 × 关闭 Span。
     */
    static CharSequence buildCompactFoldedSuffix(Context ctx, CharSequence originalSuffix) {
        SpannableStringBuilder ssb = new SpannableStringBuilder();
        int arrowStart = ssb.length();
        ssb.append(" ▾");
        if (ctx != null) {
            ssb.setSpan(new ForegroundColorSpan(Ui.subColor(ctx)),
                    arrowStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (originalSuffix instanceof Spanned) {
            Spanned sp = (Spanned) originalSuffix;
            ClickableSpan[] clicks = sp.getSpans(0, sp.length(), ClickableSpan.class);
            if (clicks != null && clicks.length > 0) {
                ClickableSpan closeClick = clicks[clicks.length - 1];
                int cStart = sp.getSpanStart(closeClick);
                int cEnd = sp.getSpanEnd(closeClick);
                if (cStart >= 0 && cEnd > cStart) {
                    ssb.append(' ');
                    int dstStart = ssb.length();
                    ssb.append(originalSuffix.subSequence(cStart, cEnd));
                    int dstEnd = ssb.length();
                    ReplacementSpan[] reps = sp.getSpans(cStart, cEnd, ReplacementSpan.class);
                    if (reps != null) {
                        for (ReplacementSpan rep : reps) {
                            ssb.setSpan(rep, dstStart, dstEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                    }
                    ssb.setSpan(closeClick, dstStart, dstEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
        }
        return ssb;
    }

    private static ClickableSpan extractCloseSpan(CharSequence suffix) {
        if (!(suffix instanceof Spanned)) return null;
        Spanned sp = (Spanned) suffix;
        ClickableSpan[] clicks = sp.getSpans(0, sp.length(), ClickableSpan.class);
        return clicks != null && clicks.length > 0 ? clicks[clicks.length - 1] : null;
    }

    private static void toggleExpanded(View tip, TipState ts) {
        String key = ts.itemKey;
        if (key == null || key.isEmpty()) return;
        if (EXPANDED_KEYS.contains(key)) {
            EXPANDED_KEYS.remove(key);
        } else {
            if (EXPANDED_KEYS.size() >= MAX_EXPANDED_KEYS) {
                EXPANDED_KEYS.clear();
            }
            EXPANDED_KEYS.add(key);
        }
        syncTipPresentation(tip);
    }

    private static boolean isExpanded(String key) {
        return key != null && !key.isEmpty() && EXPANDED_KEYS.contains(key);
    }

    private static void syncTipPresentation(final View tip) {
        final TipState ts = tipState(tip);
        if (ts == null) return;
        boolean showExpanded = Config.aiPeekMode == Config.PEEK_FOLDED && isExpanded(ts.itemKey);
        if (!showExpanded) {
            if (ts.expandedPanel != null) ts.expandedPanel.setVisibility(View.GONE);
            if (Config.aiPeekMode != Config.PEEK_HIDDEN && tip.getVisibility() != View.VISIBLE) {
                setVisibility(tip, View.VISIBLE);
            }
            return;
        }
        ViewGroup parent = tip.getParent() instanceof ViewGroup ? (ViewGroup) tip.getParent() : null;
        if (parent == null) return;
        if (ts.expandedPanel == null) {
            AiRichContent.ExpandedPanel panel = new AiRichContent.ExpandedPanel(parent.getContext(), 280, false);
            ViewGroup.MarginLayoutParams lp = new ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Ui.dp(parent.getContext(), 4);
            lp.bottomMargin = Ui.dp(parent.getContext(), 4);
            parent.addView(panel, lp);
            applyConstraintFillIfNeeded(panel);
            ts.expandedPanel = panel;
        }
        ts.expandedPanel.setActions(
                new Runnable() {
                    @Override public void run() {
                        EXPANDED_KEYS.remove(ts.itemKey);
                        syncTipPresentation(tip);
                    }
                },
                ts.nativeCloseSpan != null ? new Runnable() {
                    @Override public void run() {
                        EXPANDED_KEYS.remove(ts.itemKey);
                        syncTipPresentation(tip);
                        try { ts.nativeCloseSpan.onClick(tip); }
                        catch (Throwable ignored) { }
                    }
                } : null);

        AiRichContent.Payload payload = resolvePayload(ts);
        String prefix = extractTipPrefix(ts.originalBody);
        ts.expandedPanel.setContent(prefix, payload);
        ts.expandedPanel.setVisibility(View.VISIBLE);
        if (tip.getVisibility() != View.GONE) setVisibility(tip, View.GONE);
    }

    private static void applyConstraintFillIfNeeded(View panel) {
        ViewGroup.LayoutParams lp = panel.getLayoutParams();
        if (lp == null || !lp.getClass().getName().endsWith("ConstraintLayout$LayoutParams")) return;
        try {
            for (String field : new String[]{"startToStart", "endToEnd", "topToTop", "bottomToBottom"}) {
                Field f = lp.getClass().getField(field);
                f.setInt(lp, 0);
            }
            panel.setLayoutParams(lp);
        } catch (Throwable ignored) { }
    }

    private static AiRichContent.Payload resolvePayload(TipState ts) {
        if (ts.directPayload != null && ts.directPayload.hasContent()) return ts.directPayload;
        AiRichContent.Payload hit = AiRichContent.findPayload(ts.replyKey);
        if (hit != null && hit.hasContent()) return hit;
        hit = AiRichContent.findPayload(ts.msgKey);
        if (hit != null && hit.hasContent()) return hit;
        String snip = AiRichContent.snippetKey(ts.originalBody);
        if (!snip.isEmpty()) {
            hit = AiRichContent.findPayload("snip:" + snip);
            if (hit != null && hit.hasContent()) return hit;
        }
        return AiRichContent.fromPlainText(stripTipPrefix(ts.originalBody));
    }

    private static String extractTipPrefix(CharSequence body) {
        if (body == null) return "";
        String s = body.toString().trim();
        if (s.startsWith("$")) s = s.substring(1).trim();
        int colon = AiRichContent.indexOfPrefixColon(s);
        if (colon > 0) return "✦ " + s.substring(0, colon + 1).trim();
        return "";
    }

    private static String stripTipPrefix(CharSequence body) {
        if (body == null) return "";
        String s = body.toString().trim();
        if (s.startsWith("$")) s = s.substring(1).trim();
        int colon = AiRichContent.indexOfPrefixColon(s);
        if (colon > 0 && colon + 1 < s.length()) return s.substring(colon + 1).trim();
        return s;
    }

    private static TipState tipState(View v) {
        if (v == null) return null;
        Object tag = v.getTag(TAG_TIP_STATE);
        return tag instanceof TipState ? (TipState) tag : null;
    }

    private static TipState ensureTipState(View v) {
        TipState ts = tipState(v);
        if (ts == null) {
            ts = new TipState();
            v.setTag(TAG_TIP_STATE, ts);
        }
        return ts;
    }

    private static View extractTipFromHolder(Object holder) {
        if (holder == null) return null;
        try {
            for (Field f : holder.getClass().getDeclaredFields()) {
                if (!View.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                Object v = f.get(holder);
                if (v instanceof View && "ai_smart_reply_tip".equals(resourceName((View) v))) {
                    return (View) v;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static Object readField(Object obj, String name) {
        if (obj == null) return null;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static String readStringField(Object obj, String name) {
        Object v = readField(obj, name);
        return v instanceof String ? (String) v : "";
    }

    private static String callString(Object obj, String methodName) {
        if (obj == null) return "";
        try {
            Object v = Reflect.callMethod(obj, methodName);
            return v instanceof String ? (String) v : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void hook(Class<?> type, String name, Class<?>[] params, HookBridge.Callback cb) {
        try { HookBridge.hookMethod(type, name, params, "relknow." + type.getName() + "#" + name, cb); }
        catch (Throwable t) { HookBridge.log("[fucklark] related knowledge hook " + name + " failed: " + t); }
    }

    private static boolean onMainThread() { return Looper.myLooper() == Looper.getMainLooper(); }

    static boolean isAiNode(View v) {
        String name = resourceName(v);
        return "ai_smart_reply_stub".equals(name) || "ai_smart_reply_tip".equals(name);
    }

    private static boolean isReplyLayout(View v) { return "reply_layout".equals(resourceName(v)); }

    /** reply_layout 只有 AI 提示时才整块折叠，包含其它可见内容时仅隐藏 AI 子节点。 */
    static boolean shouldBlock(View v) {
        if (isAiNode(v)) return !(v instanceof android.view.ViewStub);
        if (!isReplyLayout(v) || !(v instanceof ViewGroup)) return false;
        ViewGroup group = (ViewGroup) v;
        boolean hasAi = false;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (isAiNode(child)) hasAi |= shouldBlock(child);
            else if (child.getVisibility() != View.GONE) return false;
        }
        return hasAi;
    }

    static String resourceName(View v) {
        if (v == null) return "";
        int id = v.getId();
        if (id == View.NO_ID) return "";
        android.content.res.Resources resources = v.getResources();
        if (resources == null) return "";
        synchronized (RESOURCE_NAMES) {
            Map<Integer, String> names = RESOURCE_NAMES.get(resources);
            if (names == null) {
                names = new HashMap<Integer, String>();
                RESOURCE_NAMES.put(resources, names);
            }
            String cached = names.get(id);
            if (cached != null) return cached;
            String name;
            try { name = resources.getResourceEntryName(id); }
            catch (Throwable ignored) { return ""; }
            if (name == null || name.length() == 0) return "";
            names.put(id, name);
            return name;
        }
    }

    private static void schedule(View v) {
        synchronized (PENDING) {
            if (PENDING.containsKey(v)) return;
            PENDING.put(v, Boolean.TRUE);
        }
        final WeakReference<View> ref = new WeakReference<View>(v);
        MAIN.post(new Runnable() {
            @Override public void run() {
                View view = ref.get();
                if (view == null) return;
                PENDING.remove(view);
                try {
                    updateTree(view, 0);
                    Object parent = view.getParent();
                    if (parent instanceof View && isReplyLayout((View) parent)) updateTree((View) parent, 0);
                } catch (Throwable t) {
                    HookBridge.log("[fucklark] related knowledge update failed: " + t);
                }
            }
        });
    }

    static void updateTree(View v, int depth) {
        if (depth > 4) return;
        if (isAiNode(v) || isReplyLayout(v)) {
            CANDIDATES.put(v, Boolean.TRUE);
            if (Config.aiPeekMode == Config.PEEK_HIDDEN && shouldBlock(v)) hide(v);
            else restore(v);
            if ("ai_smart_reply_tip".equals(resourceName(v))) syncTipPresentation(v);
        }
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) updateTree(group.getChildAt(i), depth + 1);
        }
    }

    private static void hide(View v) {
        TipState ts = tipState(v);
        if (ts != null && ts.expandedPanel != null) ts.expandedPanel.setVisibility(View.GONE);
        if (HIDDEN.containsKey(v)) return;
        if (v.getVisibility() == View.VISIBLE) record(v, "完全隐藏");
        HIDDEN.put(v, new State(v.getVisibility()));
        if (v.getWidth() == 0) {
            final WeakReference<View> ref = new WeakReference<View>(v);
            MAIN.postDelayed(new Runnable() {
                @Override public void run() {
                    View node = ref.get();
                    if (node != null && HIDDEN.containsKey(node)) record(node, "隐藏后补充内容");
                }
            }, 300);
        }
        setVisibility(v, View.GONE);
        long now = System.currentTimeMillis();
        if (now - lastLogAt > 800) {
            lastLogAt = now;
            HookBridge.log("[fucklark] 消息下方AI预览: 完全隐藏 id=" + resourceName(v)
                    + " class=" + v.getClass().getName());
        }
    }

    private static void record(View v, String via) {
        View identity = v;
        for (int i = 0; i < 3 && v.getParent() instanceof View; i++) {
            v = (View) v.getParent();
            if (isReplyLayout(v)) { identity = v; break; }
        }
        BlockLog.recordDeferred("AI预览与速览", identity, via);
    }

    private static void setVisibility(View v, int visibility) {
        changingVisibility = true;
        try { v.setVisibility(visibility); }
        finally { changingVisibility = false; }
    }

    private static void restore(View v) {
        State state = HIDDEN.remove(v);
        if (state != null) setVisibility(v, state.visibility);
    }

    private static void restoreInvalidViews() {
        List<View> views = new ArrayList<View>(HIDDEN.keySet());
        for (View v : views) if (Config.aiPeekMode != Config.PEEK_HIDDEN || !shouldBlock(v)) restore(v);
    }

    /** 面板切换或配置同步后，立即刷新消息下方所有预览条的模式、后缀和展开状态。 */
    public static void onConfigChanged() {
        MAIN.post(new Runnable() {
            @Override public void run() {
                if (Config.aiPeekMode != Config.PEEK_FOLDED) EXPANDED_KEYS.clear();
                restoreInvalidViews();
                List<View> views = new ArrayList<View>(CANDIDATES.keySet());
                for (View v : views) if (v != null) updateTree(v, 0);
                Method setText = ellipsizeSetTextMethod;
                List<View> tips = new ArrayList<View>(ACTIVE_TIPS.keySet());
                for (View tip : tips) {
                    if (tip == null) continue;
                    TipState ts = tipState(tip);
                    if (ts == null || ts.originalBody == null) continue;
                    if (setText != null) {
                        CharSequence suffix = Config.aiPeekMode == Config.PEEK_FOLDED
                                ? buildCompactFoldedSuffix(tip.getContext(), ts.originalSuffix)
                                : ts.originalSuffix;
                        reapplyingText = true;
                        try {
                            setText.invoke(tip, ts.originalBody, suffix, Integer.valueOf(ts.originalMaxLines));
                        } catch (Throwable ignored) {
                        } finally {
                            reapplyingText = false;
                        }
                    }
                    syncTipPresentation(tip);
                }
            }
        });
    }
}
