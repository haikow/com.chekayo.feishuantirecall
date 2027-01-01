package com.chekayo.feishuantirecall;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 仅在测试包中复现已确认的容器层次。详情与关闭使用独立的点击计数器。 */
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

    static int run(Activity activity) {
        checks = 0;
        check(AiPeekBlock.isPeekText(" 消息速览：模拟") && AiPeekBlock.isPeekText("消息预览: 模拟")
                && !AiPeekBlock.isPeekText("消息速览设置") && !AiPeekBlock.isPeekText("豆包总结"),
                "title boundaries");
        int saved = Config.aiPeekMode;
        ViewGroup root = activity.findViewById(android.R.id.content);
        LinearLayout input = new LinearLayout(activity);
        input.setOrientation(LinearLayout.VERTICAL);
        input.setId(id(activity, "input_shrink"));
        FrameLayout shell = new FrameLayout(activity);
        input.addView(shell);
        LinearLayout card = new LinearLayout(activity);
        FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(-1, -2);
        layout.topMargin = 3;
        shell.addView(card, layout);
        LinearLayout body = new LinearLayout(activity);
        card.addView(body);
        TextView text = new TextView(activity);
        body.addView(text);
        View close = new View(activity);
        close.setId(id(activity, "ai_smart_reply_close_layout"));
        card.addView(close);
        int[] clicks = {0, 0};
        body.setOnClickListener(v -> clicks[0]++);
        close.setOnClickListener(v -> clicks[1]++);
        root.addView(input);
        try {
            Config.aiPeekMode = Config.PEEK_FOLDED;
            text.setText("消息速览：模拟内容");
            AiPeekBlock.bind(text);
            check(shell.getChildCount() == 1 && card.isShown(), "unrelated container untouched");
            shell.setId(id(activity, "ai_smart_reply_container"));
            AiPeekBlock.bind(text);
            AiPeekBlock.bind(text);
            check(shell.getChildCount() == 2 && !card.isShown(), "exactly one folded header");
            ViewGroup bar = (ViewGroup) shell.getChildAt(1);
            View toggle = bar.getChildAt(0);
            View detail = bar.getChildAt(1);
            check("查看详情".contentEquals(((TextView) detail).getText())
                    && "展开消息速览".contentEquals(toggle.getContentDescription()), "action labels");
            detail.performClick();
            check(clicks[0] == 1 && clicks[1] == 0 && !card.isShown(), "detail opens original target only");
            toggle.performClick();
            check(card.isShown() && layout.topMargin > 3 && close.isShown(), "expanded body clears header");
            int width = View.MeasureSpec.makeMeasureSpec(Ui.dp(activity, 320), View.MeasureSpec.EXACTLY);
            shell.measure(width, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            shell.layout(0, 0, shell.getMeasuredWidth(), shell.getMeasuredHeight());
            check(bar.getBottom() <= card.getTop() && card.getHeight() > 0 && bar.getHeight() > 0,
                    "header and expanded body do not overlap");
            check("收起消息速览".contentEquals(toggle.getContentDescription()), "expanded accessibility action");
            text.setText("消息速览：更新内容");
            AiPeekBlock.bind(text);
            check(card.isShown() && shell.getChildCount() == 2, "streaming update preserves expansion");
            body.performClick();
            close.performClick();
            check(clicks[0] == 2 && clicks[1] == 1, "native listeners preserved");
            toggle.performClick();
            check(!card.isShown() && layout.topMargin == 3, "refold resets margin");
            card.setVisibility(AiPeekBlock.beforeVisibility(card, View.GONE));
            check(!bar.isShown(), "native dismissal hides header");
            card.setVisibility(AiPeekBlock.beforeVisibility(card, View.VISIBLE));
            check(bar.isShown() && !card.isShown(), "newly visible host card resets expansion");
            card.setVisibility(AiPeekBlock.beforeVisibility(card, View.GONE));
            Config.aiPeekMode = Config.PEEK_NATIVE;
            AiPeekBlock.bind(text);
            check(!card.isShown() && !bar.isShown(), "dismissed card stays dismissed");
            card.setVisibility(AiPeekBlock.beforeVisibility(card, View.VISIBLE));
            check(card.isShown() && layout.topMargin == 3, "native mode renders original");
            Config.aiPeekMode = Config.PEEK_HIDDEN;
            AiPeekBlock.bind(text);
            check(!card.isShown() && !bar.isShown() && "消息速览：更新内容".contentEquals(text.getText()),
                    "hide retains original text");
            Config.aiPeekMode = Config.PEEK_FOLDED;
            AiPeekBlock.bind(text);
            check(bar.isShown() && !card.isShown(), "switch from hidden to folded");
            text.setText("豆包总结：独立卡片");
            AiPeekBlock.bind(text);
            check(card.isShown() && !bar.isShown() && layout.topMargin == 3, "reuse restores original");
            detail.performClick();
            check(clicks[0] == 2, "removed header cannot open stale detail");
            text.setText("消息速览设置");
            AiPeekBlock.bind(text);
            check(card.isShown() && !bar.isShown(), "unrelated title untouched");
            return checks;
        } finally {
            Config.aiPeekMode = saved;
            root.removeView(input);
        }
    }
}
