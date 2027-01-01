package com.chekayo.feishuantirecall;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.text.style.ReplacementSpan;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Arrays;
import java.util.Collections;

/**
 * 复现飞书 8.1.12 聊天输入区速览卡片及消息下方预览后缀逻辑。
 * 验证折叠态保留原生摘要 + ▾ 箭头、点击正文或箭头原地展开全文（不触发宿主详情页）、
 * 引用链接与参考资料清单展示、收起/原生关闭、流式刷新及三态切换。
 */
final class MessagePeekTest {
    private static int checks;

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }

    private static int id(Activity activity, String name) {
        int id = activity.getResources().getIdentifier(name, "id", activity.getPackageName());
        if (id == 0) throw new AssertionError("missing test resource " + name);
        return id;
    }

    private static void tap(View view) {
        long down = SystemClock.uptimeMillis();
        MotionEvent evDown = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, 12f, 12f, 0);
        MotionEvent evUp = MotionEvent.obtain(down, down + 40, MotionEvent.ACTION_UP, 12f, 12f, 0);
        try {
            view.dispatchTouchEvent(evDown);
            view.dispatchTouchEvent(evUp);
        } finally {
            evDown.recycle();
            evUp.recycle();
        }
    }

    static int run(Activity activity) {
        checks = 0;
        check(AiPeekBlock.isPeekText(" 消息速览：模拟")
                && AiPeekBlock.isPeekText("消息预览: 模拟")
                && AiPeekBlock.isPeekText("豆包工作：模拟")
                && AiPeekBlock.isPeekText("相关知识：模拟")
                && !AiPeekBlock.isPeekText("消息速览设置")
                && !AiPeekBlock.isPeekText("豆包总结"),
                "title boundaries");

        // 1) 验证消息下方 EllipsizeAddSuffixView 折叠态后缀：去掉「查看」，保留 ▾ 与原生 × ClickableSpan
        final int[] suffixCloseClicks = {0};
        SpannableStringBuilder nativeSuffix = new SpannableStringBuilder("查看$");
        ClickableSpan nativeCloseSpan = new ClickableSpan() {
            @Override public void onClick(View widget) { suffixCloseClicks[0]++; }
        };
        ReplacementSpan closeIconSpan = new ReplacementSpan() {
            @Override public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
                return 24;
            }
            @Override public void draw(Canvas canvas, CharSequence text, int start, int end,
                                       float x, int top, int y, int bottom, Paint paint) { }
        };
        nativeSuffix.setSpan(closeIconSpan, 2, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        nativeSuffix.setSpan(nativeCloseSpan, 2, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        CharSequence compact = RelatedKnowledgeBlock.buildCompactFoldedSuffix(activity, nativeSuffix);
        String compactText = compact.toString();
        check(!compactText.contains("查看") && compactText.contains("▾"), "folded suffix strips 查看 and shows arrow");
        check(compact instanceof Spanned, "folded suffix remains spanned");
        ClickableSpan[] preserved = ((Spanned) compact).getSpans(0, compact.length(), ClickableSpan.class);
        check(preserved != null && preserved.length == 1 && preserved[0] == nativeCloseSpan, "native close span preserved");
        preserved[0].onClick(new View(activity));
        check(suffixCloseClicks[0] == 1, "preserved close span still fires native close");

        // 2) 验证输入框上方预览：折叠态保留紧凑原生卡片 + ▾，原地展开富文本 + 引用清单，不触发宿主详情
        int saved = Config.aiPeekMode;
        ViewGroup root = activity.findViewById(android.R.id.content);
        LinearLayout input = new LinearLayout(activity);
        input.setOrientation(LinearLayout.VERTICAL);
        input.setId(id(activity, "input_shrink"));
        FrameLayout shell = new FrameLayout(activity);
        input.addView(shell);
        LinearLayout card = new LinearLayout(activity);
        FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(-1, -2);
        shell.addView(card, layout);
        LinearLayout body = new LinearLayout(activity);
        card.addView(body);
        TextView text = new TextView(activity);
        body.addView(text);
        View close = new View(activity);
        close.setId(id(activity, "ai_smart_reply_close_layout"));
        card.addView(close);

        final int[] clicks = {0, 0};
        body.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { clicks[0]++; }
        });
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { clicks[1]++; }
        });
        root.addView(input);

        AiRichContent.Payload samplePayload = new AiRichContent.Payload(
                "完整总结正文第一段 [1]\n第二段关键结论 [2]",
                Arrays.asList(
                        new AiRichContent.LinkSpan(10, 13, "lark://client/chat/open?id=1", true),
                        new AiRichContent.LinkSpan(22, 25, "lark://client/chat/open?id=2", true)
                ),
                Collections.<AiRichContent.StyleRange>emptyList(),
                Arrays.asList(
                        new AiRichContent.RefItem("参考消息一", "lark://client/chat/open?id=1"),
                        new AiRichContent.RefItem("参考文档二", "lark://client/chat/open?id=2")
                ));

        try {
            Config.aiPeekMode = Config.PEEK_FOLDED;
            text.setText("消息速览：模拟截断预览");
            AiPeekBlock.bind(text, samplePayload);
            check(shell.getChildCount() == 1 && card.isShown(), "unrelated container untouched");

            shell.setId(id(activity, "ai_smart_reply_container"));
            AiPeekBlock.bind(text, samplePayload);
            AiPeekBlock.bind(text, samplePayload);
            TextView arrow = AiPeekBlock.expandArrowFor(text);
            check(arrow != null && arrow.isShown() && card.isShown() && close.isShown(),
                    "folded state keeps compact native preview + arrow + native close");
            check("展开预览".contentEquals(arrow.getContentDescription()), "arrow accessibility label");

            // 点击正文原地展开，不触发宿主详情页点击
            tap(body);
            AiRichContent.ExpandedPanel panel = AiPeekBlock.expandedPanelFor(text);
            check(panel != null && panel.isShown() && !card.isShown() && !arrow.isShown(),
                    "body tap expands in-place without triggering native detail");
            check(clicks[0] == 0 && clicks[1] == 0, "native detail and close not triggered on expand");
            check(panel.bodyView().getText().toString().contains("第二段关键结论"), "expanded shows full text");
            ClickableSpan[] bodySpans = ((Spanned) panel.bodyView().getText()).getSpans(
                    0, panel.bodyView().getText().length(), ClickableSpan.class);
            check(bodySpans != null && bodySpans.length == 2, "citation links [1][2] clickable in body");
            check(panel.referenceSection().isShown() && panel.referenceListBox().getChildCount() == 2,
                    "reference list rendered at bottom");

            // 窄屏测量无崩溃且高度正常
            int width = View.MeasureSpec.makeMeasureSpec(Ui.dp(activity, 320), View.MeasureSpec.EXACTLY);
            shell.measure(width, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            shell.layout(0, 0, shell.getMeasuredWidth(), shell.getMeasuredHeight());
            check(panel.getHeight() > 0 && panel.getWidth() > 0, "expanded panel lays out cleanly");

            // 流式更新保持展开态且刷新全文
            AiRichContent.Payload updatedPayload = new AiRichContent.Payload(
                    "流式更新后的完整正文", null, null, null);
            text.setText("消息速览：流式更新中");
            AiPeekBlock.bind(text, updatedPayload);
            check(panel.isShown() && panel.bodyView().getText().toString().contains("流式更新后的完整正文"),
                    "streaming update preserves expansion and refreshes text");

            // 点击 ▴ 收起回紧凑预览
            panel.collapseButton().performClick();
            check(!panel.isShown() && card.isShown() && arrow.isShown(), "collapse returns to compact native preview");

            // 点击 ▾ 再次展开，再点面板内 × 触发宿主原生关闭
            arrow.performClick();
            check(panel.isShown(), "arrow re-expands");
            panel.closeButton().performClick();
            check(clicks[1] == 1 && !panel.isShown(), "expanded close delegates to native close");

            // 宿主关闭后再恢复时重置为折叠态
            card.setVisibility(AiPeekBlock.beforeVisibility(card, View.GONE));
            check(!arrow.isShown() && !panel.isShown(), "native dismissal hides overlays");
            card.setVisibility(AiPeekBlock.beforeVisibility(card, View.VISIBLE));
            check(card.isShown() && arrow.isShown() && !panel.isShown(), "host re-show starts folded");

            // 切换为原生显示：不再拦截点击，恢复原生行为
            Config.aiPeekMode = Config.PEEK_NATIVE;
            AiPeekBlock.bind(text, updatedPayload);
            check(card.isShown() && !arrow.isShown() && !panel.isShown(), "native mode renders original");
            body.performClick();
            check(clicks[0] == 1, "native mode keeps original click listener");

            // 切换为完全隐藏
            Config.aiPeekMode = Config.PEEK_HIDDEN;
            AiPeekBlock.bind(text, updatedPayload);
            check(!card.isShown() && !arrow.isShown() && !panel.isShown(), "hidden mode hides card and overlays");

            // 复用为无关文案时彻底释放
            Config.aiPeekMode = Config.PEEK_FOLDED;
            text.setText("消息速览设置");
            AiPeekBlock.bind(text, null);
            check(card.isShown() && AiPeekBlock.expandArrowFor(text) == null, "unrelated title untouched");
            return checks;
        } finally {
            Config.aiPeekMode = saved;
            root.removeView(input);
        }
    }
}
