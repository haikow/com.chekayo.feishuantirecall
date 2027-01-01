package com.chekayo.feishuantirecall;

import static com.chekayo.feishuantirecall.DataViews.*;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import org.json.JSONObject;

final class ProfileDetailPage {
    private ProfileDetailPage() { }

    /** 同事详情弹窗：展示所有已归档字段 + 个人变动履历 + 复制全部 + 打开资料卡。 */
    static void showProfileDetail(final Context ctx, final String uid,
                                  JSONObject pr, JSONObject resignedEntry) {
        showProfileDetail(ctx, uid, pr, resignedEntry, false, null);
    }

    static void showProfileDetail(final Context ctx, final String uid,
                                  JSONObject pr, JSONObject resignedEntry,
                                  final boolean watchCurrentScopeOnly) {
        showProfileDetail(ctx, uid, pr, resignedEntry, watchCurrentScopeOnly, null);
    }

    static void showProfileDetail(final Context ctx, final String uid,
                                  JSONObject pr, JSONObject resignedEntry,
                                  final boolean watchCurrentScopeOnly,
                                  List<JSONObject> preloadedEvents) {
        showProfileDetail(ctx, uid, pr, resignedEntry, watchCurrentScopeOnly, preloadedEvents, null);
    }

    static void showProfileDetail(final Context ctx, final String uid,
                                  JSONObject pr, JSONObject resignedEntry,
                                  final boolean watchCurrentScopeOnly,
                                  List<JSONObject> preloadedEvents,
                                  String resolvedDepartment) {
        final String detailScope = ArchiveRuntime.key(ctx);
        String name = firstNonEmptyField(pr, resignedEntry, "name");
        if (isEmpty(name)) name = uid != null ? uid : "";

        String enName = firstNonEmptyField(pr, resignedEntry, "en_us_name");

        boolean isResigned = resignedEntry != null
                || (pr != null && (pr.optBoolean("is_resigned", false) || pr.optBoolean("legacy_was_resigned", false)));
        boolean isFrozen = (resignedEntry != null && resignedEntry.optBoolean("is_frozen", false))
                || (pr != null && pr.optBoolean("is_frozen", false));
        String status;
        if (isResigned) {
            status = isFrozen ? "已离职 · 已冻结" : "已离职";
        } else if (pr != null) {
            status = kindLabel(classifyProfile(pr));
        } else {
            status = "未知";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("姓名：").append(name);
        if (!isEmpty(enName) && !enName.equals(name)) sb.append(" (").append(enName).append(")");
        sb.append("\n状态：").append(status);
        if (pr != null && pr.optLong("legacy_imported_at") > 0) {
            sb.append("\n资料来源：旧版档案迁入");
            sb.append(pr.optLong("basic_verified_at") > 0 ? "（基础信息已接口核验）" : "（保留历史记录）");
        }

        String detailCompany = firstNonEmptyField(pr, resignedEntry, "company");
        appendDetailField(sb, "公司", ProfileBulk.isValidCompany(detailCompany) ? detailCompany : "");
        String rawDept = firstNonEmptyField(resignedEntry, pr, "department");
        appendDetailField(sb, "部门", !isEmpty(resolvedDepartment) ? resolvedDepartment : rawDept);
        appendDetailField(sb, "职务", firstNonEmptyField(pr, resignedEntry, "position"));
        appendDetailField(sb, "工号", firstNonEmptyField(pr, resignedEntry, "employee_id"));
        appendDetailField(sb, "邮箱", firstNonEmptyField(pr, resignedEntry, "email"));
        appendDetailField(sb, "手机", firstNonEmptyField(pr, resignedEntry, "phone"));
        appendDetailField(sb, "上级", firstNonEmptyField(pr, resignedEntry, "leader"));
        appendDetailField(sb, "城市", firstNonEmptyField(pr, resignedEntry, "city"));
        appendDetailField(sb, "工位", firstNonEmptyField(pr, resignedEntry, "station"));
        if (pr != null) {
            appendDetailField(sb, "群昵称", pr.optString("nickname", ""));
        }
        String tenantId = firstNonEmptyField(pr, resignedEntry, "tenant_id");
        if (!isEmpty(tenantId) && !"1".equals(tenantId)) {
            appendDetailField(sb, "企业 ID", tenantId);
        }
        appendDetailField(sb, "UID", uid);

        long ut = 0;
        if (resignedEntry != null) ut = optLong(resignedEntry, "resigned_at", optLong(resignedEntry, "update_time"));
        if (ut <= 0 && pr != null) ut = optLong(pr, "resigned_at", optLong(pr, "update_time"));
        ut = normalizeEpochSec(ut);
        if (isResigned && ut > 0) sb.append("\n离职时间：").append(fmtDate(ut));
        if (pr == null) sb.append("\n\n（仅保留历史离职名单，无详细通讯录资料）");

        final String cardUid = resolveProfileCardUid(uid, pr, resignedEntry);
        List<JSONObject> events = preloadedEvents != null ? preloadedEvents : loadMemberEventsSafe(ctx, cardUid);
        if (events != null && !events.isEmpty()) {
            sb.append("\n\n── 个人变动履历 ──");
            for (JSONObject ev : events) {
                sb.append("\n• ").append(formatEventLine(ev));
            }
        }

        final String detailText = sb.toString();

        TextView tv = new TextView(ctx);
        tv.setText(detailText);
        tv.setTextSize(14);
        tv.setLineSpacing(0f, 1.3f);
        tv.setTextColor(Ui.titleColor(ctx));
        tv.setTextIsSelectable(true);
        int p = Ui.dp(ctx, 16);
        tv.setPadding(p, p, p, p);

        ScrollView sv = new ScrollView(ctx);
        sv.addView(tv);

        AlertDialog.Builder builder = new AlertDialog.Builder(ctx)
                .setTitle(name)
                .setView(sv)
                .setPositiveButton("复制全部", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        try {
                            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                    ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("FeishuKit_profile", detailText));
                            Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show();
                        } catch (Throwable t) {
                            Toast.makeText(ctx, "复制失败: " + t, Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("关闭", null);
        if (!cardUid.isEmpty()) {
            builder.setNeutralButton("打开资料卡", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    if (!watchCurrentScopeOnly || detailScope.equals(ArchiveRuntime.key(ctx))) {
                        openProfileCard(ctx, cardUid);
                    }
                }
            });
        }
        final AlertDialog detailDialog = Ui.showDialog(builder);
        if (watchCurrentScopeOnly) {
            final Runnable scopeWatch = new Runnable() {
                public void run() {
                    if (!detailDialog.isShowing()) return;
                    if (!detailScope.equals(ArchiveRuntime.key(ctx))) { detailDialog.dismiss(); return; }
                    MAIN.postDelayed(this, 500);
                }
            };
            detailDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
                public void onDismiss(DialogInterface ignored) { MAIN.removeCallbacks(scopeWatch); }
            });
            MAIN.post(scopeWatch);
        }
    }

    private static List<JSONObject> loadMemberEventsSafe(Context ctx, String memberId) {
        if (ctx == null || isEmpty(memberId)) return Collections.emptyList();
        try {
            ArchiveScope scope = ArchiveRuntime.current(ctx);
            if (scope == null) return Collections.emptyList();
            File root = HistoricalArchiveScanner.resolveFilesDir(ctx);
            synchronized (Config.PROFILES_LOCK) {
                return EmploymentEvents.loadEventsForMember(scope.directory(root), memberId);
            }
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    static String formatEventLine(JSONObject ev) {
        long at = ev.optLong("at", 0);
        String time = at > 0 ? new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(at)) : "?";
        String type = EmploymentEvents.eventTypeLabel(ev.optString("type", EmploymentEvents.TYPE_RESIGNED));
        String before = ev.optString("before", "").trim();
        String after = ev.optString("after", "").trim();
        StringBuilder line = new StringBuilder(time).append("  ").append(type);
        if (!before.isEmpty() && !after.isEmpty() && !before.equals(after)) {
            line.append("  ").append(before).append(" → ").append(after);
        } else if (!after.isEmpty()) {
            line.append("  ").append(after);
        } else if (!before.isEmpty()) {
            line.append("  ").append(before);
        }
        return line.toString();
    }

    static String resolveProfileCardUid(String uid, JSONObject pr, JSONObject resignedEntry) {
        return HistoricalArchiveScanner.resolveProfileCardUid(uid, pr, resignedEntry);
    }

    private static void appendDetailField(StringBuilder sb, String label, String value) {
        if (!isEmpty(value)) sb.append("\n").append(label).append("：").append(value);
    }

    /**
     * 打开同事飞书资料卡（飞书进程内直接拉起 UserProfileActivityV3/V4；
     * 桌面模块进程经鉴权一次性令牌通知目标飞书宿主并切到前台打开资料卡）。
     */
    static void openProfileCard(Context ctx, String uid) {
        if (ctx == null || !ProfileBulk.isValidNumericUid(uid)) return;
        if (!Config.MODULE_PKG.equals(ctx.getPackageName())) {
            openChat(ctx, uid);
            return;
        }
        try {
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            String targetHost = null;
            Intent launchIntent = null;
            ArchiveScope cur = ArchiveRuntime.current(ctx);
            if (cur != null && !Config.MODULE_PKG.equals(cur.source)) {
                Intent cand = pm.getLaunchIntentForPackage(cur.source);
                if (cand != null) {
                    targetHost = cur.source;
                    launchIntent = cand;
                }
            }
            if (targetHost == null) {
                for (String pkg : Config.knownHostPackages()) {
                    Intent cand = pm.getLaunchIntentForPackage(pkg);
                    if (cand != null) {
                        targetHost = pkg;
                        launchIntent = cand;
                        break;
                    }
                }
            }
            if (targetHost == null || launchIntent == null) {
                Toast.makeText(ctx, "未检测到已安装的飞书客户端", Toast.LENGTH_SHORT).show();
                return;
            }
            String token = ConfigProvider.stageOpenProfileRequest(targetHost, uid);
            Intent req = new Intent(ArchiveSync.ACTION_OPEN_PROFILE);
            req.setPackage(targetHost);
            req.putExtra("token", token);
            ctx.sendBroadcast(req);
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(launchIntent);
        } catch (Throwable t) {
            Toast.makeText(ctx, "打开飞书资料卡失败: " + t.getClass().getSimpleName(), Toast.LENGTH_SHORT).show();
        }
    }
}
