package com.chekayo.feishuantirecall;

import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.text.Layout;
import android.text.Selection;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.method.ArrowKeyMovementMethod;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.regex.Pattern;

/**
 * AI 预览与速览的富文本提取、引用链接跳转及原地展开面板。
 * 兼容飞书 widget RichText 与 protobuf RichText，无需编译期依赖宿主类。
 */
final class AiRichContent {
    private static final int MAX_CACHE_SIZE = 200;
    private static final Pattern CITATION_LABEL = Pattern.compile("^\\[\\d+\\]$");

    private static final Map<String, Payload> PAYLOAD_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, Payload>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Payload> eldest) {
                    return size() > MAX_CACHE_SIZE;
                }
            });
    private static final Map<Object, Payload> OBJECT_CACHE =
            Collections.synchronizedMap(new WeakHashMap<Object, Payload>());

    private static volatile ClassLoader hostClassLoader;
    private static volatile Method larkUrlOpener;
    private static volatile boolean larkUrlOpenerChecked;

    private AiRichContent() { }

    static void setHostClassLoader(ClassLoader cl) {
        if (cl != null) hostClassLoader = cl;
    }

    static final class LinkSpan {
        final int start;
        final int end;
        final String url;
        final boolean citation;

        LinkSpan(int start, int end, String url, boolean citation) {
            this.start = start;
            this.end = end;
            this.url = url;
            this.citation = citation;
        }
    }

    static final class StyleRange {
        final int start;
        final int end;
        final int style;

        StyleRange(int start, int end, int style) {
            this.start = start;
            this.end = end;
            this.style = style;
        }
    }

    static final class RefItem {
        final String title;
        final String url;

        RefItem(String title, String url) {
            this.title = title;
            this.url = url;
        }
    }

    static final class Payload {
        final String bodyText;
        final List<LinkSpan> links;
        final List<StyleRange> styles;
        final List<RefItem> references;

        Payload(String bodyText, List<LinkSpan> links, List<StyleRange> styles, List<RefItem> references) {
            this.bodyText = bodyText != null ? bodyText : "";
            this.links = links != null ? links : Collections.<LinkSpan>emptyList();
            this.styles = styles != null ? styles : Collections.<StyleRange>emptyList();
            this.references = references != null ? references : Collections.<RefItem>emptyList();
        }

        boolean hasContent() {
            return bodyText.trim().length() > 0 || !references.isEmpty();
        }
    }

    static void cachePayload(String key, Payload payload) {
        if (key == null || key.isEmpty() || payload == null || !payload.hasContent()) return;
        PAYLOAD_CACHE.put(key, payload);
    }

    static Payload findPayload(String key) {
        if (key == null || key.isEmpty()) return null;
        return PAYLOAD_CACHE.get(key);
    }

    static void cacheForObject(Object owner, Payload payload) {
        if (owner == null || payload == null || !payload.hasContent()) return;
        OBJECT_CACHE.put(owner, payload);
    }

    static Payload findForObject(Object owner) {
        return owner == null ? null : OBJECT_CACHE.get(owner);
    }

    static String snippetKey(CharSequence text) {
        if (text == null) return "";
        String s = text.toString().replace('\n', ' ').replaceAll("\\s+", " ").trim();
        if (s.startsWith("$")) s = s.substring(1).trim();
        int colon = indexOfPrefixColon(s);
        if (colon >= 0 && colon + 1 < s.length()) {
            s = s.substring(colon + 1).trim();
        }
        return s.length() > 48 ? s.substring(0, 48) : s;
    }

    static int indexOfPrefixColon(String s) {
        if (s == null) return -1;
        int limit = Math.min(s.length(), 16);
        for (int i = 0; i < limit; i++) {
            char c = s.charAt(i);
            if (c == '：' || c == ':') return i;
        }
        return -1;
    }

    /** 从飞书 RichText + reference RichText + referenceList 提取完整正文、可点击引用和参考资料清单。 */
    static Payload extract(Object contentRichText, Object refRichText, Object refListObj) {
        StringBuilder sb = new StringBuilder();
        List<LinkSpan> links = new ArrayList<LinkSpan>();
        List<StyleRange> styles = new ArrayList<StyleRange>();
        List<RefItem> anchorRefs = new ArrayList<RefItem>();
        Set<String> seenAnchorKeys = new LinkedHashSet<String>();

        if (contentRichText != null) {
            appendRichText(contentRichText, sb, links, styles, anchorRefs, seenAnchorKeys);
        }
        trimTrailingBlankLines(sb, links, styles);

        List<RefItem> refs = extractReferenceList(refListObj);
        if (refs.isEmpty() && refRichText != null) {
            StringBuilder refSb = new StringBuilder();
            List<LinkSpan> refLinks = new ArrayList<LinkSpan>();
            List<StyleRange> refStyles = new ArrayList<StyleRange>();
            List<RefItem> extracted = new ArrayList<RefItem>();
            Set<String> seenRef = new LinkedHashSet<String>();
            appendRichText(refRichText, refSb, refLinks, refStyles, extracted, seenRef);
            if (!extracted.isEmpty()) {
                refs = extracted;
            } else {
                String plainRef = refSb.toString().trim();
                if (!plainRef.isEmpty()) {
                    if (sb.length() > 0) sb.append("\n\n");
                    sb.append(plainRef);
                }
            }
        }
        if (refs.isEmpty() && !anchorRefs.isEmpty()) {
            refs = anchorRefs;
        }
        return new Payload(sb.toString(), links, styles, refs);
    }

    static Payload fromPlainText(CharSequence text) {
        return new Payload(text != null ? text.toString() : "", null, null, null);
    }

    private static List<RefItem> extractReferenceList(Object listObj) {
        List<RefItem> out = new ArrayList<RefItem>();
        if (!(listObj instanceof Iterable<?>)) return out;
        Set<String> seen = new LinkedHashSet<String>();
        for (Object item : (Iterable<?>) listObj) {
            if (item == null) continue;
            String title = readString(item, "title", "getTitle");
            String url = readString(item, "url", "getUrl");
            if (TextUtils.isEmpty(title) && TextUtils.isEmpty(url)) continue;
            String display = !TextUtils.isEmpty(title) ? title.trim() : url.trim();
            String href = url != null ? url.trim() : "";
            String dedup = display + "\0" + href;
            if (seen.add(dedup)) out.add(new RefItem(display, href));
        }
        return out;
    }

    private static void appendRichText(Object richText, StringBuilder sb, List<LinkSpan> links,
                                       List<StyleRange> styles, List<RefItem> anchorRefs,
                                       Set<String> seenAnchors) {
        List<?> rootIds = asList(readFieldOrMethod(richText, "elementIds", "element_ids", "getElementIds"));
        Map<?, ?> dict = extractElementDictionary(richText);
        if (rootIds != null && !rootIds.isEmpty() && dict != null && !dict.isEmpty()) {
            Set<String> visited = new LinkedHashSet<String>();
            for (Object idObj : rootIds) {
                if (idObj == null) continue;
                walkElement(String.valueOf(idObj), dict, visited, sb, links, styles, anchorRefs, seenAnchors, 0);
            }
            if (sb.length() > 0) return;
        }
        String inner = readString(richText, "innerText", "inner_text", "getInnerText");
        if (!TextUtils.isEmpty(inner)) sb.append(inner);
    }

    private static Map<?, ?> extractElementDictionary(Object richText) {
        Object elements = readFieldOrMethod(richText, "elements", "getElements");
        if (elements instanceof Map<?, ?>) return (Map<?, ?>) elements;
        if (elements != null) {
            Object dict = readFieldOrMethod(elements, "dictionary", "getDictionary");
            if (dict instanceof Map<?, ?>) return (Map<?, ?>) dict;
        }
        return null;
    }

    private static void walkElement(String id, Map<?, ?> dict, Set<String> visited,
                                    StringBuilder sb, List<LinkSpan> links, List<StyleRange> styles,
                                    List<RefItem> anchorRefs, Set<String> seenAnchors, int depth) {
        if (depth > 32 || !visited.add(id)) return;
        Object elem = dict.get(id);
        if (elem == null) return;

        Object tagObj = readFieldOrMethod(elem, "tag", "getTag");
        String tag = tagObj != null ? String.valueOf(tagObj).toUpperCase(java.util.Locale.US) : "";
        Object prop = readFieldOrMethod(elem, "property", "getProperty");
        List<?> childIds = asList(readFieldOrMethod(elem, "childIds", "child_ids", "getChildIds"));

        boolean block = "PARAGRAPH".equals(tag) || "P".equals(tag) || "DIV".equals(tag)
                || "LI".equals(tag) || "QUOTE".equals(tag) || "CODE_BLOCK".equals(tag)
                || "CODE_BLOCK_V2".equals(tag)
                || ("H1".equals(tag) || "H2".equals(tag) || "H3".equals(tag)
                || "H4".equals(tag) || "H5".equals(tag) || "H6".equals(tag));
        if (block && sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
        if ("HR".equals(tag)) {
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
            sb.append("────────\n");
            return;
        }

        int startPos = sb.length();
        boolean handledLeaf = false;

        if ("ANCHOR".equals(tag) || "LINK".equals(tag) || "DOCS".equals(tag)) {
            Object anchorProp = unwrapProperty(prop, "anchor", "link", "docs");
            String href = firstNonEmpty(
                    readString(anchorProp, "androidHref", "android_href", "getAndroidHref"),
                    readString(anchorProp, "href", "getHref"),
                    readString(anchorProp, "url", "getUrl"));
            String label = firstNonEmpty(
                    readString(anchorProp, "content", "text_content", "getContent"),
                    readString(anchorProp, "displayTitle", "getDisplayTitle"),
                    readString(anchorProp, "title", "getTitle"));
            if (childIds != null && !childIds.isEmpty()) {
                for (Object cid : childIds) {
                    if (cid != null) walkElement(String.valueOf(cid), dict, visited, sb, links, styles, anchorRefs, seenAnchors, depth + 1);
                }
            }
            if (sb.length() == startPos && !TextUtils.isEmpty(label)) {
                sb.append(label);
            } else if (sb.length() == startPos && !TextUtils.isEmpty(href)) {
                sb.append(href);
            }
            int endPos = sb.length();
            if (endPos > startPos && !TextUtils.isEmpty(href)) {
                String shown = sb.substring(startPos, endPos).trim();
                boolean isCitation = CITATION_LABEL.matcher(shown).matches();
                links.add(new LinkSpan(startPos, endPos, href.trim(), isCitation));
                String refTitle = firstNonEmpty(
                        readString(anchorProp, "displayTitle", "getDisplayTitle"),
                        !isCitation ? shown : "",
                        href.trim());
                String key = refTitle + "\0" + href.trim();
                if (seenAnchors.add(key)) {
                    anchorRefs.add(new RefItem(refTitle, href.trim()));
                }
            }
            handledLeaf = true;
        } else if ("TEXT".equals(tag)) {
            Object textProp = unwrapProperty(prop, "text");
            String content = readString(textProp, "content", "getContent");
            if (!TextUtils.isEmpty(content)) sb.append(content);
            handledLeaf = true;
        } else if ("AT".equals(tag)) {
            Object atProp = unwrapProperty(prop, "at");
            String at = firstNonEmpty(
                    readString(atProp, "getAtContent"),
                    readString(atProp, "content", "getContent"));
            if (!TextUtils.isEmpty(at)) {
                if (!at.startsWith("@")) sb.append('@');
                sb.append(at);
            }
            handledLeaf = true;
        } else if ("MENTION".equals(tag)) {
            Object mProp = unwrapProperty(prop, "mention");
            String m = firstNonEmpty(
                    readString(mProp, "content", "getContent"),
                    readString(mProp, "title", "getTitle"));
            if (!TextUtils.isEmpty(m)) sb.append(m);
            handledLeaf = true;
        } else if ("CODE".equals(tag) || "CODE_BLOCK".equals(tag) || "CODE_BLOCK_V2".equals(tag) || "MARKDOWN".equals(tag)) {
            Object cProp = unwrapProperty(prop, "code", "code_block", "code_block_v2", "markdown");
            String text = firstNonEmpty(
                    readString(cProp, "content", "getContent"),
                    readString(cProp, "markdown", "getMarkdown"));
            if (!TextUtils.isEmpty(text)) {
                sb.append(text);
                handledLeaf = true;
            }
        }

        if (!handledLeaf) {
            if (childIds != null && !childIds.isEmpty()) {
                for (Object cid : childIds) {
                    if (cid != null) walkElement(String.valueOf(cid), dict, visited, sb, links, styles, anchorRefs, seenAnchors, depth + 1);
                }
            } else {
                String fallback = readString(unwrapProperty(prop, "text", "bold", "italic"), "content", "getContent");
                if (!TextUtils.isEmpty(fallback)) sb.append(fallback);
            }
        }

        int endPos = sb.length();
        if (endPos > startPos) {
            if ("BOLD".equals(tag) || "H1".equals(tag) || "H2".equals(tag) || "H3".equals(tag)
                    || "H4".equals(tag) || "H5".equals(tag) || "H6".equals(tag)) {
                styles.add(new StyleRange(startPos, endPos, Typeface.BOLD));
            } else if ("ITALIC".equals(tag)) {
                styles.add(new StyleRange(startPos, endPos, Typeface.ITALIC));
            }
        }
        if (block && sb.length() > startPos && sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
    }

    private static Object unwrapProperty(Object prop, String... pbFieldNames) {
        if (prop == null) return null;
        String cls = prop.getClass().getName();
        if (cls.endsWith("PropertySet")) {
            for (String f : pbFieldNames) {
                Object v = readFieldOrMethod(prop, f);
                if (v != null) return v;
            }
        }
        return prop;
    }

    private static void trimTrailingBlankLines(StringBuilder sb, List<LinkSpan> links, List<StyleRange> styles) {
        int len = sb.length();
        while (len > 0 && (sb.charAt(len - 1) == '\n' || sb.charAt(len - 1) == '\r' || sb.charAt(len - 1) == ' ')) {
            len--;
        }
        if (len < sb.length()) sb.setLength(len);
        for (int i = links.size() - 1; i >= 0; i--) {
            if (links.get(i).end > len) links.remove(i);
        }
        for (int i = styles.size() - 1; i >= 0; i--) {
            if (styles.get(i).end > len) styles.remove(i);
        }
    }

    static void openUrl(Context ctx, String url) {
        if (ctx == null || TextUtils.isEmpty(url)) return;
        String trimmed = url.trim();
        if (trimmed.isEmpty()) return;
        // 1) 优先调用飞书内置链接路由，支持消息/文档/Wiki/AppLink 应用内直达
        if (tryOpenViaLarkRouter(ctx, trimmed)) return;
        // 2) 回退同包名 ACTION_VIEW
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(trimmed));
            intent.setPackage(ctx.getPackageName());
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            return;
        } catch (Throwable ignored) { }
        // 3) 最终回退系统浏览器/默认处理器
        DataViews.openUrl(ctx, trimmed);
    }

    private static boolean tryOpenViaLarkRouter(Context ctx, String url) {
        try {
            Method m = resolveLarkUrlOpener(ctx);
            if (m == null) return false;
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 3) {
                m.invoke(null, ctx, url, Integer.valueOf(0));
                return true;
            }
            if (params.length == 2) {
                m.invoke(null, ctx, url);
                return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private static Method resolveLarkUrlOpener(Context ctx) {
        if (larkUrlOpenerChecked) return larkUrlOpener;
        larkUrlOpenerChecked = true;
        ClassLoader cl = hostClassLoader;
        if (cl == null && ctx != null) cl = ctx.getClassLoader();
        if (cl == null) return null;
        try {
            Class<?> helper = Reflect.findClass("com.ss.android.lark.chat.utils.f", cl);
            for (Method m : helper.getDeclaredMethods()) {
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 3 && p[0] == Context.class && p[1] == String.class && p[2] == int.class) {
                    m.setAccessible(true);
                    larkUrlOpener = m;
                    return m;
                }
            }
            for (Method m : helper.getDeclaredMethods()) {
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 2 && p[0] == Context.class && p[1] == String.class) {
                    m.setAccessible(true);
                    larkUrlOpener = m;
                    return m;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    // ── 原地展开面板 UI ──────────────────────────────────────────────

    /** 限高且支持在 RecyclerView 内平滑滚动的 ScrollView。 */
    static final class MaxHeightScrollView extends ScrollView {
        private int maxHeightPx;

        MaxHeightScrollView(Context context, int maxHeightPx) {
            super(context);
            this.maxHeightPx = maxHeightPx;
            setFillViewport(false);
            setVerticalScrollBarEnabled(true);
            setScrollbarFadingEnabled(false);
            setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
        }

        void setMaxHeightPx(int px) {
            if (maxHeightPx != px) {
                maxHeightPx = px;
                requestLayout();
            }
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (maxHeightPx > 0) {
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                int size = MeasureSpec.getSize(heightMeasureSpec);
                int clamped = mode == MeasureSpec.UNSPECIFIED ? maxHeightPx : Math.min(size, maxHeightPx);
                heightMeasureSpec = MeasureSpec.makeMeasureSpec(clamped, MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }

        @Override public boolean dispatchTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                if (canScrollVertically(1) || canScrollVertically(-1)) {
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                }
            }
            return super.dispatchTouchEvent(ev);
        }
    }

    /**
     * 轻量原地展开视图：顶部紧凑栏（图标/标题 + 右上角 [▴ ×]），下方 100% 全宽限高可滚动正文+参考资料清单。
     * 点引用链接跳转不收起；长按选字复制不收起；单击空白正文或 ▴ 收起；点 × 触发宿主原生关闭。
     */
    static final class ExpandedPanel extends LinearLayout {
        private final ImageView iconView;
        private final TextView headerTitleView;
        private final MaxHeightScrollView scrollView;
        private final TextView bodyView;
        private final LinearLayout refSection;
        private final TextView refTitleView;
        private final LinearLayout refListBox;
        private final TextView collapseBtn;
        private final TextView closeBtn;

        private Runnable onCollapse;
        private Runnable onClose;
        private boolean linkHandledDown;

        ExpandedPanel(Context context, int maxHeightDp, boolean showIcon) {
            super(context);
            setOrientation(VERTICAL);

            if (showIcon) {
                View topDivider = new View(context);
                topDivider.setBackgroundColor(Ui.divider(context));
                addView(topDivider, new LayoutParams(-1, Math.max(1, Ui.dp(context, 1) / 2)));
            } else {
                android.graphics.drawable.GradientDrawable cardBg = new android.graphics.drawable.GradientDrawable();
                cardBg.setCornerRadius(Ui.dp(context, 10));
                cardBg.setColor(Ui.isNight(context) ? 0xFF24262B : 0xFFF7F8FA);
                cardBg.setStroke(Math.max(1, Ui.dp(context, 1) / 2),
                        Ui.isNight(context) ? 0xFF383A40 : 0xFFE5E6EB);
                setBackground(cardBg);
            }

            LinearLayout container = new LinearLayout(context);
            container.setOrientation(VERTICAL);
            int padH = Ui.dp(context, 12);
            int padTop = Ui.dp(context, showIcon ? 6 : 6);
            int padBottom = Ui.dp(context, showIcon ? 10 : 10);
            container.setPadding(padH, padTop, Ui.dp(context, 8), padBottom);

            // 顶部紧凑栏：标题靠左 + [▴ ×] 靠右，不再占用正文右侧列宽
            LinearLayout headerRow = new LinearLayout(context);
            headerRow.setOrientation(HORIZONTAL);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);

            if (showIcon) {
                iconView = new ImageView(context);
                int iconSize = Ui.dp(context, 15);
                LayoutParams iconLp = new LayoutParams(iconSize, iconSize);
                iconLp.setMarginEnd(Ui.dp(context, 6));
                headerRow.addView(iconView, iconLp);
            } else {
                iconView = null;
            }

            headerTitleView = new TextView(context);
            headerTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            headerTitleView.setTypeface(Typeface.DEFAULT_BOLD);
            headerTitleView.setTextColor(Ui.subColor(context));
            headerTitleView.setSingleLine(true);
            headerTitleView.setEllipsize(TextUtils.TruncateAt.END);
            headerRow.addView(headerTitleView, new LayoutParams(0, -2, 1f));

            collapseBtn = actionIcon(context, "▴", "收起预览");
            collapseBtn.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    if (onCollapse != null) onCollapse.run();
                }
            });
            headerRow.addView(collapseBtn, new LayoutParams(Ui.dp(context, 28), Ui.dp(context, 28)));

            closeBtn = actionIcon(context, "×", "关闭预览");
            closeBtn.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    if (onClose != null) onClose.run();
                }
            });
            headerRow.addView(closeBtn, new LayoutParams(Ui.dp(context, 28), Ui.dp(context, 28)));

            LayoutParams headerLp = new LayoutParams(-1, -2);
            headerLp.bottomMargin = Ui.dp(context, 4);
            container.addView(headerRow, headerLp);

            int screenCap = (int) (context.getResources().getDisplayMetrics().heightPixels * 0.44f);
            int maxPx = Math.min(Ui.dp(context, maxHeightDp), Math.max(Ui.dp(context, 200), screenCap));
            scrollView = new MaxHeightScrollView(context, maxPx);

            LinearLayout contentCol = new LinearLayout(context);
            contentCol.setOrientation(VERTICAL);
            contentCol.setPadding(0, 0, Ui.dp(context, 4), 0);

            bodyView = new TextView(context);
            bodyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            bodyView.setTextColor(Ui.titleColor(context));
            bodyView.setLineSpacing(Ui.dp(context, 4), 1.05f);
            bodyView.setTextIsSelectable(true);
            bodyView.setMovementMethod(ArrowKeyMovementMethod.getInstance());
            installSmartBodyTouch(bodyView);
            contentCol.addView(bodyView, new LayoutParams(-1, -2));

            refSection = new LinearLayout(context);
            refSection.setOrientation(VERTICAL);
            refSection.setVisibility(GONE);

            View divider = new View(context);
            divider.setBackgroundColor(Ui.divider(context));
            LayoutParams divLp = new LayoutParams(-1, Math.max(1, Ui.dp(context, 1) / 2));
            divLp.topMargin = Ui.dp(context, 8);
            divLp.bottomMargin = Ui.dp(context, 6);
            refSection.addView(divider, divLp);

            refTitleView = new TextView(context);
            refTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            refTitleView.setTextColor(Ui.subColor(context));
            LayoutParams rtLp = new LayoutParams(-1, -2);
            rtLp.bottomMargin = Ui.dp(context, 4);
            refSection.addView(refTitleView, rtLp);

            refListBox = new LinearLayout(context);
            refListBox.setOrientation(VERTICAL);
            refSection.addView(refListBox, new LayoutParams(-1, -2));

            contentCol.addView(refSection, new LayoutParams(-1, -2));
            scrollView.addView(contentCol, new LayoutParams(-1, -2));
            container.addView(scrollView, new LayoutParams(-1, -2));
            addView(container, new LayoutParams(-1, -2));
        }

        void setActions(Runnable collapseAction, Runnable closeAction) {
            this.onCollapse = collapseAction;
            this.onClose = closeAction;
            closeBtn.setVisibility(closeAction != null ? VISIBLE : GONE);
        }

        void setIconDrawable(Drawable drawable) {
            if (iconView == null) return;
            if (drawable != null) {
                Drawable copy = drawable.getConstantState() != null
                        ? drawable.getConstantState().newDrawable(getResources()).mutate()
                        : drawable;
                iconView.setImageDrawable(copy);
                iconView.setVisibility(VISIBLE);
            } else {
                iconView.setVisibility(GONE);
            }
        }

        void setContent(String prefix, Payload payload) {
            Context ctx = getContext();
            String safePrefix = prefix != null ? prefix.trim() : "";
            while (safePrefix.endsWith("：") || safePrefix.endsWith(":")) {
                safePrefix = safePrefix.substring(0, safePrefix.length() - 1).trim();
            }
            headerTitleView.setText(safePrefix.isEmpty() ? "✦ AI 预览" : safePrefix);

            SpannableStringBuilder ssb = new SpannableStringBuilder();
            String body = payload != null ? payload.bodyText : "";
            ssb.append(body);

            if (payload != null) {
                for (StyleRange sr : payload.styles) {
                    int s = sr.start;
                    int e = sr.end;
                    if (s >= 0 && e <= ssb.length() && e > s) {
                        ssb.setSpan(new StyleSpan(sr.style), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                }
                int accent = Ui.accent(ctx);
                for (final LinkSpan ls : payload.links) {
                    int s = ls.start;
                    int e = ls.end;
                    if (s >= 0 && e <= ssb.length() && e > s) {
                        ssb.setSpan(new ReferenceLinkSpan(ls.url, accent, !ls.citation),
                                s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                }
            }

            if (!TextUtils.equals(bodyView.getText(), ssb)) {
                bodyView.setText(ssb);
            }
            bindReferences(payload != null ? payload.references : null);
        }

        private void bindReferences(List<RefItem> refs) {
            refListBox.removeAllViews();
            if (refs == null || refs.isEmpty()) {
                refSection.setVisibility(GONE);
                return;
            }
            Context ctx = getContext();
            refTitleView.setText("为你找到 " + refs.size() + " 篇参考资料");
            int accent = Ui.accent(ctx);
            int padV = Ui.dp(ctx, 3);
            for (int i = 0; i < refs.size(); i++) {
                final RefItem item = refs.get(i);
                TextView row = new TextView(ctx);
                row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                row.setTextColor(TextUtils.isEmpty(item.url) ? Ui.subColor(ctx) : accent);
                row.setSingleLine(true);
                row.setEllipsize(TextUtils.TruncateAt.END);
                row.setPadding(0, padV, 0, padV);
                row.setText((i + 1) + ". " + item.title);
                if (!TextUtils.isEmpty(item.url)) {
                    TypedValue bg = new TypedValue();
                    if (ctx.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, bg, true)) {
                        row.setBackgroundResource(bg.resourceId);
                    }
                    row.setOnClickListener(new OnClickListener() {
                        @Override public void onClick(View v) {
                            openUrl(v.getContext(), item.url);
                        }
                    });
                }
                refListBox.addView(row, new LayoutParams(-1, -2));
            }
            refSection.setVisibility(VISIBLE);
        }

        private void installSmartBodyTouch(final TextView tv) {
            final int touchSlop = ViewConfiguration.get(tv.getContext()).getScaledTouchSlop();
            tv.setOnTouchListener(new OnTouchListener() {
                private float downX;
                private float downY;
                private long downAt;
                private boolean moved;
                private boolean hadSelectionOnDown;

                @Override public boolean onTouch(View v, MotionEvent event) {
                    int action = event.getActionMasked();
                    if (action == MotionEvent.ACTION_DOWN) {
                        downX = event.getX();
                        downY = event.getY();
                        downAt = event.getEventTime();
                        moved = false;
                        linkHandledDown = false;
                        hadSelectionOnDown = tv.hasSelection();
                    } else if (action == MotionEvent.ACTION_MOVE) {
                        if (Math.abs(event.getX() - downX) > touchSlop || Math.abs(event.getY() - downY) > touchSlop) {
                            moved = true;
                        }
                    } else if (action == MotionEvent.ACTION_UP) {
                        long duration = event.getEventTime() - downAt;
                        if (!moved && duration < ViewConfiguration.getLongPressTimeout()) {
                            ClickableSpan span = hitClickableSpan(tv, event);
                            if (span != null) {
                                linkHandledDown = true;
                                CharSequence text = tv.getText();
                                if (text instanceof Spannable) Selection.removeSelection((Spannable) text);
                                span.onClick(tv);
                                return true;
                            }
                            // 若用户刚处于选字态，本次轻点只取消选区，不误收起
                            if (!hadSelectionOnDown && !tv.hasSelection() && onCollapse != null) {
                                onCollapse.run();
                                return true;
                            }
                        }
                    }
                    return false;
                }
            });
        }

        TextView bodyView() { return bodyView; }
        TextView collapseButton() { return collapseBtn; }
        TextView closeButton() { return closeBtn; }
        LinearLayout referenceSection() { return refSection; }
        LinearLayout referenceListBox() { return refListBox; }
    }

    private static final class ReferenceLinkSpan extends ClickableSpan {
        private final String url;
        private final int color;
        private final boolean underline;

        ReferenceLinkSpan(String url, int color, boolean underline) {
            this.url = url;
            this.color = color;
            this.underline = underline;
        }

        @Override public void onClick(View widget) {
            openUrl(widget.getContext(), url);
        }

        @Override public void updateDrawState(TextPaint ds) {
            ds.setColor(color);
            ds.setUnderlineText(underline);
        }
    }

    static ClickableSpan hitClickableSpan(TextView tv, MotionEvent event) {
        CharSequence text = tv.getText();
        if (!(text instanceof Spanned)) return null;
        Layout layout = tv.getLayout();
        if (layout == null) return null;
        int x = (int) event.getX() - tv.getTotalPaddingLeft() + tv.getScrollX();
        int y = (int) event.getY() - tv.getTotalPaddingTop() + tv.getScrollY();
        if (y < 0 || y > layout.getHeight()) return null;
        int line = layout.getLineForVertical(y);
        if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) return null;
        int offset = layout.getOffsetForHorizontal(line, x);
        ClickableSpan[] spans = ((Spanned) text).getSpans(offset, offset, ClickableSpan.class);
        return spans != null && spans.length > 0 ? spans[0] : null;
    }

    static TextView actionIcon(Context context, String glyph, String contentDesc) {
        TextView view = new TextView(context);
        view.setText(glyph);
        boolean isArrow = "▾".equals(glyph) || "▴".equals(glyph);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, isArrow ? 19 : 17);
        view.setTextColor(Ui.subColor(context));
        view.setGravity(Gravity.CENTER);
        view.setContentDescription(contentDesc);
        TypedValue bg = new TypedValue();
        if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, bg, true)) {
            view.setBackgroundResource(bg.resourceId);
        }
        return view;
    }

    // ── 轻量反射辅助 ──────────────────────────────────────────────────

    private static Object readFieldOrMethod(Object obj, String... names) {
        if (obj == null) return null;
        Class<?> cls = obj.getClass();
        for (String name : names) {
            if (name.startsWith("get")) {
                Object mVal = tryCallNoArg(obj, cls, name);
                if (mVal != null) return mVal;
            }
        }
        for (String name : names) {
            if (name.startsWith("get")) continue;
            Object fVal = tryReadField(obj, cls, name);
            if (fVal != null) return fVal;
        }
        return null;
    }

    private static Object tryCallNoArg(Object obj, Class<?> start, String methodName) {
        for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(methodName);
                if (!m.isAccessible()) m.setAccessible(true);
                return m.invoke(obj);
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static Object tryReadField(Object obj, Class<?> start, String fieldName) {
        for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(fieldName);
                if (!f.isAccessible()) f.setAccessible(true);
                return f.get(obj);
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static String readString(Object obj, String... names) {
        Object v = readFieldOrMethod(obj, names);
        return v instanceof CharSequence ? v.toString() : null;
    }

    private static List<?> asList(Object obj) {
        return obj instanceof List<?> ? (List<?>) obj : null;
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && v.trim().length() > 0) return v;
        }
        return "";
    }
}
