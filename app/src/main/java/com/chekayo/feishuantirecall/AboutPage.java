package com.chekayo.feishuantirecall;

import static com.chekayo.feishuantirecall.DataViews.*;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class AboutPage {
    private AboutPage() { }

    static void build(final Context ctx, LinearLayout box, boolean tampered) {
        LinearLayout intro = Ui.card(ctx);
        intro.setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 16));
        TextView title = new TextView(ctx);
        title.setText("FeishuKit"); title.setTextSize(22); title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setTextColor(Ui.titleColor(ctx));
        intro.addView(title);
        TextView summary = new TextView(ctx);
        summary.setText("飞书 / Lark 增强工具集\n开源免费 · GPL-3.0\n当前版本：" + DataViews.moduleVersion());
        summary.setTextSize(13); summary.setTextColor(Ui.subColor(ctx));
        summary.setPadding(0, Ui.dp(ctx, 6), 0, 0); intro.addView(summary);
        box.addView(intro);

        box.addView(Ui.section(ctx, "项目链接"));
        LinearLayout links = Ui.card(ctx);
        links.addView(Ui.navRow(ctx, "项目主页", "github.com/haikow/com.chekayo.feishuantirecall", Ui.ACCENT,
                new View.OnClickListener() { @Override public void onClick(View v) {
                    DataViews.openUrl(ctx, "https://github.com/haikow/com.chekayo.feishuantirecall");
                }}));
        links.addView(Ui.dividerRow(ctx));
        links.addView(Ui.navRow(ctx, "讨论群（Telegram）", "t.me/fucklark", Ui.ACCENT,
                new View.OnClickListener() { @Override public void onClick(View v) {
                    DataViews.openUrl(ctx, "https://t.me/fucklark");
                }}));
        if (!tampered) {
            links.addView(Ui.dividerRow(ctx));
            links.addView(Ui.navRow(ctx, "赞赏 FeishuKit", "微信扫码 · 纯属鼓励，与功能无关", 0xFFFF6B6B,
                    new View.OnClickListener() { @Override public void onClick(View v) { showReward(ctx, v); }}));
        }
        box.addView(links);

        box.addView(Ui.section(ctx, "贡献者"));
        LinearLayout contributors = Ui.card(ctx);
        addContributor(ctx, contributors, "SonderZhong", "项目维护者 · 界面、功能数据与双 API 版本维护", "S");
        contributors.addView(Ui.dividerRow(ctx));
        addContributor(ctx, contributors, "haikow", "项目发起与社区维护者", "H");
        contributors.addView(Ui.dividerRow(ctx));
        addContributor(ctx, contributors, "naiheSH", "修复消息速览搜索页闪退问题", "N");
        contributors.addView(Ui.dividerRow(ctx));
        addContributor(ctx, contributors, "HansYeoh", "飞书 8.x 适配与双 provider hook", "H");
        contributors.addView(Ui.dividerRow(ctx));
        addContributor(ctx, contributors, "a251231", "旧档案迁移与企业隔离修复、架构与 CI 门禁优化", "A");
        contributors.addView(Ui.dividerRow(ctx));
        contributors.addView(Ui.navRow(ctx, "在 GitHub 查看贡献者", null, Ui.ACCENT,
                new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        DataViews.openUrl(ctx, "https://github.com/haikow/com.chekayo.feishuantirecall/graphs/contributors");
                    }
                }));
        box.addView(contributors);
        box.addView(Ui.footer(ctx, "感谢所有参与适配、测试和反馈的贡献者"));
    }

    private static void addContributor(final Context ctx, LinearLayout parent, final String user,
                                       String contribution, String initial) {
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(ctx, 12), Ui.dp(ctx, 10), Ui.dp(ctx, 12), Ui.dp(ctx, 10));
        row.addView(ContributorAvatar.create(ctx, user, initial, 44));
        LinearLayout text = new LinearLayout(ctx); text.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(ctx); name.setText("@" + user); name.setTextSize(15);
        name.setTypeface(null, android.graphics.Typeface.BOLD); name.setTextColor(Ui.titleColor(ctx)); text.addView(name);
        TextView role = new TextView(ctx); role.setText(contribution); role.setTextSize(12); role.setTextColor(Ui.subColor(ctx));
        role.setPadding(0, Ui.dp(ctx, 3), 0, 0); text.addView(role);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f); lp.leftMargin = Ui.dp(ctx, 12);
        row.addView(text, lp); parent.addView(row);
    }

    private static volatile Bitmap rewardCache;

    /**
     * 加载 assets/reward.png：
     * - 模块进程：直接读本 APK assets（不依赖 MODULE_PATH）；
     * - 飞书进程：从 MODULE_PATH / 模块包 sourceDir 的 APK zip 内读 entry。
     */
    static Bitmap loadReward(Context ctx) {
        Bitmap hit = rewardCache;
        if (hit != null && !hit.isRecycled()) return hit;
        try {
            if (ctx != null && "com.chekayo.feishuantirecall".equals(ctx.getPackageName())) {
                InputStream is = ctx.getAssets().open("reward.png");
                try {
                    Bitmap bm = decodeRewardStream(is);
                    if (bm != null) { rewardCache = bm; return bm; }
                } finally { is.close(); }
            }
            String mp = moduleApkPath();
            if (mp == null && ctx != null) {
                try {
                    mp = ctx.getPackageManager().getApplicationInfo("com.chekayo.feishuantirecall", 0).sourceDir;
                } catch (Throwable ignored) { }
            }
            if (mp != null) {
                ZipFile zf = new ZipFile(mp);
                try {
                    ZipEntry e = zf.getEntry("assets/reward.png");
                    if (e == null) e = zf.getEntry("reward.png");
                    if (e != null) {
                        InputStream is = zf.getInputStream(e);
                        try {
                            Bitmap bm = decodeRewardStream(is);
                            if (bm != null) { rewardCache = bm; return bm; }
                        } finally { is.close(); }
                    }
                } finally { zf.close(); }
            }
        } catch (Throwable t) {
            android.util.Log.w("FeishuKit", "reward load err " + t);
        }
        return null;
    }

    private static Bitmap decodeRewardStream(InputStream is) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int r;
        while ((r = is.read(buf)) != -1) bo.write(buf, 0, r);
        byte[] b = bo.toByteArray();
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        o.inSampleSize = 2;
        return BitmapFactory.decodeByteArray(b, 0, b.length, o);
    }

    private static void showReward(final Context ctx, final View source) {
        IO.execute(new Runnable() {
            @Override public void run() {
                final Bitmap bitmap = loadReward(ctx.getApplicationContext());
                MAIN.post(new Runnable() {
                    @Override public void run() {
                        if (!source.isAttachedToWindow()) return;
                        if (bitmap != null) showReward(ctx, bitmap);
                        else Ui.showDialog(new AlertDialog.Builder(ctx).setTitle("赞赏 FeishuKit")
                                .setMessage("赞赏码资源缺失，可打开项目主页支持作者。")
                                .setPositiveButton("关闭", null));
                    }
                });
            }
        });
    }

    /** 放大赞赏码(便于扫码/长按识别)。 */
    static void showReward(final Context ctx, Bitmap bmp) {
        ImageView iv = new ImageView(ctx);
        int sz = Ui.dp(ctx, 300);
        iv.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        iv.setImageBitmap(bmp);
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.CENTER);
        int p = Ui.dp(ctx, 16);
        wrap.setPadding(p, p, p, p);
        wrap.addView(iv);
        Ui.showDialog(new AlertDialog.Builder(ctx)
                .setTitle("赞赏 FeishuKit")
                .setMessage("感谢支持维护与版本适配。\n微信「扫一扫 → 相册」或长按识别二维码。\n赞助纯属鼓励，与功能解锁无关。")
                .setView(wrap)
                .setPositiveButton("关闭", null));
    }

    static String moduleApkPath() {
        try {
            Class<?> c = Class.forName("com.chekayo.feishuantirecall.AntiRecall");
            Object v = c.getField("MODULE_PATH").get(null);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) { return null; }
    }
}
