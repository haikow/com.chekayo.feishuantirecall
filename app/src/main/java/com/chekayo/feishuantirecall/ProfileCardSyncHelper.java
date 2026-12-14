package com.chekayo.feishuantirecall;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 个人资料卡状态同步与归档辅助类（无 Xposed API 依赖，双分支完全共用）：
 * 1) 兼容飞书 8.x UserProfileActivityV4 与 7.x UserProfileActivityV3；
 * 2) 打开任意同事（含当前企业、过往企业、外部企业）资料卡时，主动走 MGET_CHATTERS(FORCE_SERVER)
 *    + GetUserProfileResponse + 页面「已离职 / Resigned」徽标三重识别；
 * 3) 一旦发现之前归档的在职同事已离职，立即保留原有部门/职务/邮箱等明细、同步标记离职态并写回对应
 *    resigned_all.json 与跨进程历史快照，使「离职名单」即时更新且绝不向当前登录范围混入跨企业脏数据。
 */
public final class ProfileCardSyncHelper {
    public static final String[] PROFILE_ACTIVITIES = {
            "com.ss.android.lark.profile.func.v3.userprofile.UserProfileActivityV4",
            "com.ss.android.lark.profile.func.v3.userprofile.UserProfileActivityV3"
    };
    public static final String GET_USER_PROFILE_RESPONSE =
            "com.bytedance.lark.pb.contact.v2.GetUserProfileResponse";

    private static final String COMMAND_CLASS = "com.bytedance.lark.pb.basic.v1.Command";
    private static final String STRATEGY_CLASS = "com.bytedance.lark.pb.basic.v1.SyncDataStrategy";
    private static final String CHATTERS_REQUEST = "com.bytedance.lark.pb.contact.v1.MGetChattersRequest";
    private static final String CHATTERS_RESPONSE = "com.bytedance.lark.pb.contact.v1.MGetChattersResponse";
    private static final String CALLBACK_CLASS = "com.larksuite.framework.callback.IGetDataCallback";
    private static final String SENDER_CLASS = "com.ss.android.lark.sdk.SdkSender";
    private static final String PARSER_CLASS = "com.ss.android.lark.sdk.SdkSender$IParser";

    private static final long OPEN_WINDOW_MS = 45_000L;
    private static final long OPEN_PROFILE_TOKEN_TTL_MS = 15_000L;
    private static final ConcurrentHashMap<String, Long> RECENT_OPENED_UIDS =
            new ConcurrentHashMap<String, Long>();
    private static final ConcurrentHashMap<String, PendingProfileOpen> PENDING_PROFILE_OPENS =
            new ConcurrentHashMap<String, PendingProfileOpen>();

    private static final class PendingProfileOpen {
        final String hostPkg;
        final String uid;
        final long expiresAt;
        PendingProfileOpen(String hostPkg, String uid, long expiresAt) {
            this.hostPkg = hostPkg;
            this.uid = uid;
            this.expiresAt = expiresAt;
        }
    }

    /** 桌面模块发起打开资料卡请求：签发一次性短效令牌，仅目标飞书宿主经 Provider 鉴权后可消费。 */
    public static String stageOpenProfileRequest(String hostPkg, String uid) {
        if (hostPkg == null || hostPkg.isEmpty() || !ProfileBulk.isValidNumericUid(uid)) return "";
        long now = System.currentTimeMillis();
        for (Map.Entry<String, PendingProfileOpen> e : PENDING_PROFILE_OPENS.entrySet()) {
            if (e.getValue().expiresAt < now) PENDING_PROFILE_OPENS.remove(e.getKey());
        }
        String token = java.util.UUID.randomUUID().toString().replace("-", "");
        PENDING_PROFILE_OPENS.put(token, new PendingProfileOpen(hostPkg, uid.trim(), now + OPEN_PROFILE_TOKEN_TTL_MS));
        return token;
    }

    public static String consumeOpenProfileRequest(String callerPkg, String token) {
        if (callerPkg == null || callerPkg.isEmpty() || Config.MODULE_PKG.equals(callerPkg)) return "";
        long now = System.currentTimeMillis();
        if (token != null && !token.isEmpty()) {
            PendingProfileOpen req = PENDING_PROFILE_OPENS.remove(token);
            if (req != null && req.expiresAt >= now && callerPkg.equals(req.hostPkg)) {
                return req.uid;
            }
            return "";
        }
        String bestKey = null;
        PendingProfileOpen bestReq = null;
        for (Map.Entry<String, PendingProfileOpen> e : PENDING_PROFILE_OPENS.entrySet()) {
            PendingProfileOpen r = e.getValue();
            if (r.expiresAt < now) {
                PENDING_PROFILE_OPENS.remove(e.getKey());
            } else if (callerPkg.equals(r.hostPkg) && (bestReq == null || r.expiresAt > bestReq.expiresAt)) {
                bestKey = e.getKey();
                bestReq = r;
            }
        }
        if (bestKey != null && PENDING_PROFILE_OPENS.remove(bestKey) != null && bestReq != null) {
            return bestReq.uid;
        }
        return "";
    }

    static final Set<String> CHROME = new HashSet<String>(Arrays.asList(
            "消息", "语音", "视频", "编辑内容", "显示", "备注与描述", "备注", "添加描述", "更多", "复制",
            "加载失败，请稍后重试", "暂无个人信息", "添加好友", "发消息",
            "Message", "Voice", "Video", "More", "Copy", "Remarks"));

    private static final Set<String> RESIGNED_BADGES = new HashSet<String>(Arrays.asList(
            "已离职", "账号已停用", "已停用", "账号已注销",
            "resigned", "deactivated", "account deactivated"));

    private static final String[] DETAIL_TEXT_FIELDS = {
            "department", "email", "employee_id", "position", "leader", "leader_id",
            "phone", "nickname", "company", "city"
    };

    private static final ExecutorService IO_EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "feishukit-profile-card-sync");
            t.setDaemon(true);
            return t;
        }
    });

    private ProfileCardSyncHelper() { }

    /** Activity.onCreate 时提取目标 uid 并发起一次服务端 MGET_CHATTERS 状态核验。 */
    public static void onProfileActivityCreated(final Activity act, final ClassLoader hostLoader,
                                                final ArchiveScope pageOwner) {
        if (act == null || !Config.resign) return;
        final String uid = extractUidFromIntent(act.getIntent());
        if (!ProfileBulk.isValidNumericUid(uid)) return;
        markRecentlyOpened(uid);
        final Context appCtx = act.getApplicationContext();
        if (appCtx == null || hostLoader == null) return;
        IO_EXEC.execute(new Runnable() {
            @Override public void run() {
                probeSingleChatterViaSdk(appCtx, hostLoader, uid, pageOwner);
            }
        });
    }

    public static void markRecentlyOpened(String uid) {
        if (!ProfileBulk.isValidNumericUid(uid)) return;
        long now = System.currentTimeMillis();
        RECENT_OPENED_UIDS.put(uid, Long.valueOf(now + OPEN_WINDOW_MS));
        if (RECENT_OPENED_UIDS.size() > 64) {
            for (Map.Entry<String, Long> e : RECENT_OPENED_UIDS.entrySet()) {
                if (e.getValue().longValue() < now) RECENT_OPENED_UIDS.remove(e.getKey());
            }
        }
    }

    public static boolean isRecentlyOpened(String uid) {
        if (!ProfileBulk.isValidNumericUid(uid)) return false;
        Long exp = RECENT_OPENED_UIDS.get(uid);
        if (exp == null) return false;
        if (exp.longValue() < System.currentTimeMillis()) {
            RECENT_OPENED_UIDS.remove(uid);
            return false;
        }
        return true;
    }

    /** 拦截 GetUserProfileResponse 构造完成事件：仅对近期打开过资料卡的成员归档最新在职/离职态与资料明细。 */
    public static void onUserProfileResponseConstructed(final Object response) {
        if (response == null || !Config.resign) return;
        try {
            Object info = getFieldValue(response, "user_info");
            if (info == null) return;
            final String uid = asTrimmedString(getFieldValue(info, "user_id"));
            if (!isRecentlyOpened(uid)) return;
            final JSONObject parsed = parseUserProfileResponseObject(uid, response);
            if (parsed == null) return;
            final Context appCtx = Config.appContextForSync();
            if (appCtx == null || appCtx.getFilesDir() == null) return;
            final ArchiveScope curScope = ArchiveRuntime.current(appCtx);
            IO_EXEC.execute(new Runnable() {
                @Override public void run() {
                    persistCapturedRecord(appCtx.getFilesDir(), curScope, uid, uid,
                            parsed.optString("name", ""), parsed, true);
                }
            });
        } catch (Throwable ignored) { }
    }

    /** 从资料卡 Activity 视图树抓取字段与「已离职」徽标并异步落盘。 */
    public static void scrapeActivity(final Activity act, final ArchiveScope pageOwner) {
        if (!Config.resign || act == null || act.isFinishing() || act.isDestroyed()) return;
        Window w = act.getWindow();
        if (w == null) return;
        List<String> texts = new ArrayList<String>();
        collectViewTexts(w.getDecorView(), texts);
        if (texts.isEmpty()) return;

        Intent it = act.getIntent();
        String uid = extractUidFromIntent(it);
        String intentName = extractNameFromIntent(it);
        final JSONObject parsed = parseUiTexts(texts, uid, intentName);
        if (parsed == null) return;

        final String finalUid = parsed.optString("id", uid);
        final String finalName = parsed.optString("name", intentName);
        final String keyId = ProfileBulk.isValidNumericUid(finalUid)
                ? finalUid
                : (!isEmpty(finalName) ? "name:" + finalName : "");
        if (keyId.isEmpty() || !ProfileBulk.isValidStoredKey(keyId)) return;

        final Context appCtx = act.getApplicationContext();
        if (appCtx == null || appCtx.getFilesDir() == null) return;
        final ArchiveScope effectiveScope = pageOwner != null ? pageOwner : ArchiveRuntime.current(appCtx);
        IO_EXEC.execute(new Runnable() {
            @Override public void run() {
                persistCapturedRecord(appCtx.getFilesDir(), effectiveScope, keyId, finalUid,
                        finalName, parsed, false);
            }
        });
    }

    /** 纯函数：解析资料卡视图文本列表（供真机与单测直接复用验证）。 */
    public static JSONObject parseUiTexts(List<String> texts, String intentUid, String intentName) {
        if (texts == null || texts.isEmpty()) return null;
        JSONObject rec = new JSONObject();
        boolean detectedResigned = false;

        for (int i = 0; i < texts.size(); i++) {
            String raw = cleanInvisible(texts.get(i));
            if (raw.isEmpty()) continue;
            if (isResignedBadgeText(raw)) {
                detectedResigned = true;
                continue;
            }
            String key = labelKey(raw);
            if (key == null) continue;
            StringBuilder val = new StringBuilder();
            for (int j = i + 1; j < texts.size(); j++) {
                String t = cleanInvisible(texts.get(j));
                if (t.isEmpty()) continue;
                if (labelKey(t) != null || isResignedBadgeText(t)) break;
                if (CHROME.contains(t)) {
                    if ("department".equals(key) && ("备注".equals(t) || t.startsWith("加载失败"))) break;
                    continue;
                }
                if (val.length() > 0) val.append(" / ");
                val.append(t);
                if (!"department".equals(key)) break;
            }
            if (val.length() > 0) safePut(rec, key, val.toString());
        }

        if (detectedResigned) {
            try {
                rec.put("is_resigned", true);
                rec.put("employment_status", "离职");
            } catch (Throwable ignored) { }
        }

        if (rec.length() == 0) return null;

        String name = !isEmpty(intentName) ? cleanInvisible(intentName) : "";
        if (name.isEmpty()) {
            for (int i = 0; i < texts.size(); i++) {
                String tt = cleanInvisible(texts.get(i));
                if (tt.isEmpty() || CHROME.contains(tt) || labelKey(tt) != null || isResignedBadgeText(tt)) continue;
                if (tt.length() <= 20 && tt.indexOf('@') < 0 && !tt.startsWith("+")) {
                    name = tt;
                    break;
                }
            }
        }
        if (ProfileBulk.isValidNumericUid(intentUid)) safePut(rec, "id", intentUid.trim());
        if (!name.isEmpty()) safePut(rec, "name", name);
        return rec;
    }

    public static boolean isResignedBadgeText(String raw) {
        if (raw == null) return false;
        String s = cleanInvisible(raw);
        while (s.length() > 0) {
            char first = s.charAt(0);
            if (first == '(' || first == '（' || first == '[' || first == '【' || first == '·' || first == ' ') {
                s = s.substring(1).trim();
            } else {
                break;
            }
        }
        while (s.length() > 0) {
            char last = s.charAt(s.length() - 1);
            if (last == ')' || last == '）' || last == ']' || last == '】' || last == '·' || last == ' ') {
                s = s.substring(0, s.length() - 1).trim();
            } else {
                break;
            }
        }
        if (s.isEmpty()) return false;
        return RESIGNED_BADGES.contains(s) || RESIGNED_BADGES.contains(s.toLowerCase(Locale.ROOT));
    }

    static String labelKey(String t) {
        if (t == null) return null;
        t = t.trim();
        if (t.equals("部门") || t.equalsIgnoreCase("Department")) return "department";
        if (t.equals("企业邮箱") || t.equals("邮箱")
                || t.equalsIgnoreCase("Email") || t.equalsIgnoreCase("Enterprise Email")) return "email";
        if (t.equals("直属上级") || t.equals("上级")
                || t.equalsIgnoreCase("Direct Manager") || t.equalsIgnoreCase("Manager")) return "leader";
        if (t.equals("职务") || t.equalsIgnoreCase("Job Title") || t.equalsIgnoreCase("Title")) return "position";
        if (t.equals("工号") || t.equals("员工编号") || t.equals("员工 ID") || t.equals("员工ID")
                || t.equalsIgnoreCase("Employee ID")) return "employee_id";
        if (t.equals("手机号") || t.equals("手机") || t.equalsIgnoreCase("Phone")) return "phone";
        if (t.equals("城市") || t.equals("所在城市") || t.equalsIgnoreCase("City")) return "city";
        return null;
    }

    static String profileFieldKey(String pbKey) {
        if (ProfileBulk.SEC_DEPT.equals(pbKey)) return "department";
        if (ProfileBulk.SEC_EMAIL.equals(pbKey)) return "email";
        if (ProfileBulk.SEC_JOBNO.equals(pbKey)) return "employee_id";
        if (ProfileBulk.SEC_TITLE.equals(pbKey)) return "position";
        if (ProfileBulk.SEC_LEADER.equals(pbKey)) return "leader";
        if (ProfileBulk.SEC_PHONE.equals(pbKey)) return "phone";
        if (ProfileBulk.SEC_NICK.equals(pbKey)) return "nickname";
        return "";
    }

    public static JSONObject parseUserProfileResponseObject(String expectedUid, Object response) {
        try {
            Object info = getFieldValue(response, "user_info");
            if (info == null) return null;
            String uid = asTrimmedString(getFieldValue(info, "user_id"));
            if (uid.isEmpty()) uid = expectedUid;
            if (!ProfileBulk.isValidNumericUid(uid)) return null;
            if (!isEmpty(expectedUid) && !expectedUid.equals(uid)) return null;

            JSONObject row = new JSONObject();
            row.put("id", uid);
            safePut(row, "name", asTrimmedString(getFieldValue(info, "user_name")));
            safePut(row, "alias", asTrimmedString(getFieldValue(info, "alias")));
            safePut(row, "another_name", asTrimmedString(getFieldValue(info, "another_name")));
            String tenantId = normalizeTenant(asTrimmedString(getFieldValue(info, "tenant_id")));
            if (!tenantId.isEmpty()) row.put("tenant_id", tenantId);
            String tenantName = asTrimmedString(getFieldValue(info, "tenant_name"));
            if (ProfileBulk.isValidCompany(tenantName)) row.put("company", tenantName);
            safePut(row, "leader_id", asTrimmedString(getFieldValue(info, "leader_id")));

            Object reg = getFieldValue(info, "is_registered");
            if (reg != null) row.put("is_registered", asBoolean(reg));
            Object resigned = getFieldValue(info, "is_resigned");
            if (resigned != null) {
                boolean isRes = asBoolean(resigned);
                row.put("is_resigned", isRes);
                row.put("employment_status", isRes ? "离职" : "在职");
            }
            Object frozen = getFieldValue(info, "is_frozen");
            if (frozen != null) row.put("is_frozen", asBoolean(frozen));

            Object orders = getFieldValue(response, "field_orders");
            if (orders instanceof List) {
                List<?> list = (List<?>) orders;
                for (int i = 0; i < list.size(); i++) {
                    Object pf = list.get(i);
                    String k = asTrimmedString(getFieldValue(pf, "key"));
                    String target = profileFieldKey(k);
                    if (target.isEmpty()) continue;
                    String flatVal = ProfileBulk.flat(asTrimmedString(getFieldValue(pf, "json_field_val")));
                    if (!flatVal.isEmpty()) row.put(target, flatVal);
                }
            }
            return row;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static JSONObject parseChatterObject(String expectedUid, Object chatter) {
        try {
            if (chatter == null) return null;
            String uid = asTrimmedString(getFieldValue(chatter, "id"));
            if (!ProfileBulk.isValidNumericUid(uid)) return null;
            if (!isEmpty(expectedUid) && !expectedUid.equals(uid)) return null;
            int chatterType = ProfileBulk.parseChatterType(asTrimmedString(getFieldValue(chatter, "type")));
            if (chatterType == DataViews.CHATTER_TYPE_BOT) return null;

            JSONObject row = new JSONObject();
            row.put("id", uid);
            if (chatterType > 0) row.put("chatter_type", chatterType);
            safePut(row, "name", asTrimmedString(getFieldValue(chatter, "name")));
            safePut(row, "en_us_name", asTrimmedString(getFieldValue(chatter, "en_us_name")));
            safePut(row, "alias", asTrimmedString(getFieldValue(chatter, "alias")));
            safePut(row, "another_name", asTrimmedString(getFieldValue(chatter, "another_name")));
            String tenantId = normalizeTenant(asTrimmedString(getFieldValue(chatter, "tenant_id")));
            if (!tenantId.isEmpty()) row.put("tenant_id", tenantId);

            Object reg = getFieldValue(chatter, "is_registered");
            if (reg != null) row.put("is_registered", asBoolean(reg));
            Object resigned = getFieldValue(chatter, "is_resigned");
            if (resigned != null) {
                boolean isRes = asBoolean(resigned);
                row.put("is_resigned", isRes);
                row.put("employment_status", isRes ? "离职" : "在职");
            }
            Object frozen = getFieldValue(chatter, "is_frozen");
            if (frozen != null) row.put("is_frozen", asBoolean(frozen));

            long ut = asLong(getFieldValue(chatter, "update_time"));
            if (ut > 0) {
                row.put("update_time", ut);
                if (row.optBoolean("is_resigned", false)) row.put("resigned_at", ut);
            }
            row.put("basic_verified_at", System.currentTimeMillis());
            return row;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 将单人资料/离职状态按企业归属安全写盘并同步更新 resigned_all.json：
     * - 本企业同事：更新当前 ArchiveScope 的 profiles.json + resigned_all.json；
     * - 过往企业 / 外部企业同事：原地更新已存有该成员的历史/其它分桶（保留原部门/职务等明细），
     *   若尚未落盘则写入 accounts/<account>/resign_tracker/（带显式外企业 tenant_id），绝不污染当前登录企业目录。
     */
    public static boolean persistCapturedRecord(File filesDir, ArchiveScope activeScope,
                                                String keyId, String uid, String name,
                                                JSONObject incoming, boolean serverVerified) {
        if (filesDir == null || incoming == null || !ProfileBulk.isValidStoredKey(keyId)) return false;
        boolean anyUpdated = false;
        long now = System.currentTimeMillis();

        synchronized (Config.PROFILES_LOCK) {
            try {
                String canonicalUid = ProfileBulk.isValidNumericUid(uid) ? uid.trim()
                        : (ProfileBulk.isValidNumericUid(keyId) ? keyId : "");
                String lookupKey = !canonicalUid.isEmpty() ? canonicalUid : keyId;

                List<File> existingBucketsWithMember = findExistingProfileFilesContaining(filesDir, lookupKey);
                String incomingTenant = normalizeTenant(incoming.optString("tenant_id", ""));
                if (incomingTenant.isEmpty() && !canonicalUid.isEmpty()) {
                    incomingTenant = findKnownTenantInFiles(existingBucketsWithMember, canonicalUid);
                }

                boolean belongsToActiveTenant = activeScope != null
                        && (incomingTenant.isEmpty() || incomingTenant.equals(activeScope.tenant));

                Set<String> updatedPaths = new HashSet<String>();

                // 1) 归属当前活跃企业：更新当前隔离目录（保留已有明细 + 同步 resigned_all.json）
                if (belongsToActiveTenant) {
                    ArchiveScopeStore.ensure(filesDir, activeScope);
                    File curProfilesFile = new File(activeScope.directory(filesDir), "profiles.json");
                    if (mergeIntoProfilesFile(curProfilesFile, lookupKey, canonicalUid, name,
                            activeScope.tenant, Boolean.TRUE, incoming, now,
                            serverVerified && incomingTenant.equals(activeScope.tenant))) {
                        anyUpdated = true;
                    }
                    updatedPaths.add(curProfilesFile.getAbsolutePath());
                }

                // 2) 同步更新磁盘上所有已包含该成员的历史/其他分桶（防止旧分桶残留 is_resigned=false 遮蔽状态）
                for (int i = 0; i < existingBucketsWithMember.size(); i++) {
                    File pf = existingBucketsWithMember.get(i);
                    if (updatedPaths.contains(pf.getAbsolutePath())) continue;
                    Boolean isHomeHint = null;
                    if (!incomingTenant.isEmpty() && activeScope != null && incomingTenant.equals(activeScope.tenant)) {
                        isHomeHint = Boolean.TRUE;
                    }
                    if (mergeIntoProfilesFile(pf, lookupKey, canonicalUid, name,
                            incomingTenant, isHomeHint, incoming, now, false)) {
                        anyUpdated = true;
                    }
                    updatedPaths.add(pf.getAbsolutePath());
                }

                // 3) 外企业/无活跃范围的新捕获成员且磁盘任何分桶均未收录：存入账号级历史桶（带显式 tenant_id，不污染当前企业）
                if (!belongsToActiveTenant && existingBucketsWithMember.isEmpty()) {
                    String bucketAcc = activeScope != null ? activeScope.account
                            : (AccountPaths.currentUid == null || AccountPaths.currentUid.isEmpty()
                                    ? AccountPaths.FALLBACK_UID : AccountPaths.currentUid);
                    File extProfilesFile = new File(filesDir,
                            "accounts/" + AccountPaths.safeUid(bucketAcc) + "/resign_tracker/profiles.json");
                    Boolean isHomeHint = incomingTenant.isEmpty() ? null : Boolean.FALSE;
                    if (mergeIntoProfilesFile(extProfilesFile, lookupKey, canonicalUid, name,
                            incomingTenant, isHomeHint, incoming, now, false)) {
                        anyUpdated = true;
                    }
                }
            } catch (Throwable ignored) {
                return false;
            }
        }

        if (anyUpdated) {
            try {
                ArchiveSync.pushProfiles();
                ArchiveSync.pushResigned();
                ArchiveSync.pushHistorySnapshot(true);
            } catch (Throwable ignored) { }
        }
        return anyUpdated;
    }

    private static boolean mergeIntoProfilesFile(File profilesFile, String lookupKey, String canonicalUid,
                                                 String fallbackName, String resolvedTenant,
                                                 Boolean isHomeHint, JSONObject incoming,
                                                 long now, boolean observeEvents) throws Exception {
        File parent = profilesFile.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();

        JSONObject all = profilesFile.isFile() && profilesFile.length() > 0
                ? new JSONObject(readFileText(profilesFile)) : new JSONObject();
        JSONObject before = observeEvents ? new JSONObject(all.toString()) : null;

        JSONObject rec = all.optJSONObject(lookupKey);
        if (rec == null) rec = new JSONObject();
        String beforeRec = rec.toString();

        if (!canonicalUid.isEmpty()) rec.put("id", canonicalUid);
        String nm = incoming.optString("name", fallbackName).trim();
        if (!nm.isEmpty() && ProfileBulk.isPrintableText(nm)) rec.put("name", nm);
        for (String basicKey : new String[] {"en_us_name", "alias", "another_name"}) {
            String v = incoming.optString(basicKey, "").trim();
            if (!v.isEmpty() && ProfileBulk.isPrintableText(v)) rec.put(basicKey, v);
        }
        if (!resolvedTenant.isEmpty() && normalizeTenant(rec.optString("tenant_id", "")).isEmpty()) {
            rec.put("tenant_id", resolvedTenant);
        }
        if (isHomeHint != null && !rec.has("is_home")) {
            rec.put("is_home", isHomeHint.booleanValue());
        }
        int ct = incoming.optInt("chatter_type", 0);
        if (ct > 0) rec.put("chatter_type", ct);

        // 明细字段：只补空或用有效新值更新，绝不用离职后的空值覆盖在职时归档的部门/职务/邮箱/工号/上级/公司
        for (String field : DETAIL_TEXT_FIELDS) {
            String v = incoming.optString(field, "").trim();
            if (v.isEmpty() || !ProfileBulk.isPrintableText(v)) continue;
            if ("company".equals(field) && !ProfileBulk.isValidCompany(v)) continue;
            rec.put(field, v);
        }

        if (incoming.has("is_registered")) {
            rec.put("is_registered", incoming.optBoolean("is_registered", false));
        }
        if (incoming.has("is_frozen")) {
            rec.put("is_frozen", incoming.optBoolean("is_frozen", false));
        }
        if (incoming.has("is_resigned")) {
            boolean isRes = incoming.optBoolean("is_resigned", false);
            rec.put("is_resigned", isRes);
            rec.put("employment_status", isRes ? "离职" : "在职");
            if (isRes) {
                long ut = incoming.optLong("update_time", incoming.optLong("resigned_at", 0));
                if (ut > 0) {
                    rec.put("update_time", ut);
                    rec.put("resigned_at", ut);
                } else if (rec.optLong("resigned_at", 0) <= 0 && rec.optLong("update_time", 0) <= 0) {
                    rec.put("update_time", now);
                    rec.put("resigned_at", now);
                }
            }
        } else if (incoming.optLong("update_time", 0) > 0) {
            rec.put("update_time", incoming.optLong("update_time"));
        }
        if (incoming.optLong("basic_verified_at", 0) > 0) {
            rec.put("basic_verified_at", incoming.optLong("basic_verified_at"));
        }

        boolean changed = !beforeRec.equals(rec.toString());
        rec.put("captured_at", now);
        all.put(lookupKey, rec);

        if (observeEvents && before != null) {
            EmploymentEvents.observe(profilesFile, before, all);
        }
        ProfileBulk.writeAtomic(profilesFile, all.toString(1));
        ResignedArchive.update(profilesFile, all);
        return changed || rec.optBoolean("is_resigned", false);
    }

    private static List<File> findExistingProfileFilesContaining(File filesDir, String keyId) {
        List<File> hits = new ArrayList<File>();
        List<File> candidates = new ArrayList<File>();
        candidates.add(new File(filesDir, "resign_tracker/profiles.json"));

        File accountsRoot = new File(filesDir, "accounts");
        File[] accDirs = accountsRoot.isDirectory() ? accountsRoot.listFiles() : null;
        if (accDirs != null) {
            for (int i = 0; i < accDirs.length; i++) {
                File d = accDirs[i];
                if (d.isDirectory() && d.getName().matches("[A-Za-z0-9_-]{1,64}")) {
                    candidates.add(new File(d, "resign_tracker/profiles.json"));
                }
            }
        }

        File v2Root = new File(filesDir, "archive_v2");
        File[] srcDirs = v2Root.isDirectory() ? v2Root.listFiles() : null;
        if (srcDirs != null) {
            for (int i = 0; i < srcDirs.length; i++) {
                File accSub = new File(srcDirs[i], "accounts");
                File[] v2Accs = accSub.isDirectory() ? accSub.listFiles() : null;
                if (v2Accs == null) continue;
                for (int j = 0; j < v2Accs.length; j++) {
                    File tenSub = new File(v2Accs[j], "tenants");
                    File[] v2Tens = tenSub.isDirectory() ? tenSub.listFiles() : null;
                    if (v2Tens == null) continue;
                    for (int k = 0; k < v2Tens.length; k++) {
                        candidates.add(new File(v2Tens[k], "profiles.json"));
                    }
                }
            }
        }

        for (int i = 0; i < candidates.size(); i++) {
            File f = candidates.get(i);
            if (!f.isFile() || f.length() <= 2) continue;
            try {
                JSONObject obj = new JSONObject(readFileText(f));
                if (obj.optJSONObject(keyId) != null) hits.add(f);
            } catch (Throwable ignored) { }
        }
        return hits;
    }

    private static String findKnownTenantInFiles(List<File> profileFiles, String uid) {
        for (int i = 0; i < profileFiles.size(); i++) {
            File pf = profileFiles.get(i);
            try {
                JSONObject obj = new JSONObject(readFileText(pf));
                JSONObject row = obj.optJSONObject(uid);
                if (row == null) continue;
                boolean fallback = row.optLong("legacy_imported_at", 0) > 0
                        && row.optLong("basic_verified_at", 0) <= 0
                        && row.optLong("api_at", 0) <= 0
                        && row.optLong("bulk_at", 0) <= 0
                        && row.optLong("roster_at", 0) <= 0;
                if (fallback) continue;
                String t = normalizeTenant(row.optString("tenant_id", ""));
                if (!t.isEmpty() && !"1".equals(t)) return t;
            } catch (Throwable ignored) { }
        }
        return "";
    }

    private static void probeSingleChatterViaSdk(final Context appCtx, final ClassLoader loader,
                                                 final String uid, final ArchiveScope pageOwner) {
        try {
            Class<?> cmdClass = loader.loadClass(COMMAND_CLASS);
            Object command = Enum.valueOf((Class<Enum>) cmdClass.asSubclass(Enum.class), "MGET_CHATTERS");
            final Class<?> responseClass = loader.loadClass(CHATTERS_RESPONSE);
            Object builder = loader.loadClass(CHATTERS_REQUEST + "$Builder").newInstance();
            invokeSetter(builder, "chatter_ids", Collections.singletonList(uid));
            invokeSetterIfPresent(builder, "is_from_server", Boolean.TRUE);
            Class<?> stratClass = loader.loadClass(STRATEGY_CLASS);
            Object forceServer = Enum.valueOf((Class<Enum>) stratClass.asSubclass(Enum.class), "FORCE_SERVER");
            invokeSetterIfPresent(builder, "sync_data_strategy", forceServer);

            Class<?> cbIface = loader.loadClass(CALLBACK_CLASS);
            Object callback = Proxy.newProxyInstance(loader, new Class<?>[]{cbIface}, new InvocationHandler() {
                @Override public Object invoke(Object proxy, Method method, Object[] args) {
                    if (method.getDeclaringClass() == Object.class) return handleObjectMethod(proxy, method, args);
                    if ("onSuccess".equals(method.getName()) && args != null && args.length > 0
                            && responseClass.isInstance(args[0])) {
                        final Object resp = args[0];
                        IO_EXEC.execute(new Runnable() {
                            @Override public void run() {
                                try {
                                    Object chatters = getFieldValue(getFieldValue(resp, "entity"), "chatters");
                                    if (!(chatters instanceof Map)) return;
                                    Object chatter = ((Map<?, ?>) chatters).get(uid);
                                    if (chatter == null) {
                                        for (Object cand : ((Map<?, ?>) chatters).values()) {
                                            if (uid.equals(asTrimmedString(getFieldValue(cand, "id")))) {
                                                chatter = cand;
                                                break;
                                            }
                                        }
                                    }
                                    JSONObject parsed = parseChatterObject(uid, chatter);
                                    if (parsed == null) return;
                                    ArchiveScope cur = pageOwner != null ? pageOwner : ArchiveRuntime.current(appCtx);
                                    persistCapturedRecord(appCtx.getFilesDir(), cur, uid, uid,
                                            parsed.optString("name", ""), parsed, true);
                                } catch (Throwable ignored) { }
                            }
                        });
                    }
                    return defaultReturn(method.getReturnType());
                }
            });

            Class<?> parserIface = loader.loadClass(PARSER_CLASS);
            Object parser = Proxy.newProxyInstance(loader, new Class<?>[]{parserIface}, new InvocationHandler() {
                @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                    if (method.getDeclaringClass() == Object.class) return handleObjectMethod(proxy, method, args);
                    if ("parse".equals(method.getName()) && args != null && args.length == 1
                            && args[0] instanceof byte[]) {
                        Object adapter = responseClass.getField("ADAPTER").get(null);
                        return adapter.getClass().getMethod("decode", byte[].class).invoke(adapter, args[0]);
                    }
                    return defaultReturn(method.getReturnType());
                }
            });

            Method sender = findSdkSenderMethod(loader.loadClass(SENDER_CLASS));
            if (sender != null) {
                sender.setAccessible(true);
                sender.invoke(null, new Object[]{command, builder, callback, parser});
            }
        } catch (Throwable ignored) { }
    }

    private static Method findSdkSenderMethod(Class<?> senderClass) {
        for (Method m : senderClass.getDeclaredMethods()) {
            if (!"asynSendRequestNonWrap".equals(m.getName()) || !Modifier.isStatic(m.getModifiers())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 4 && p[0].getName().endsWith(".Command")
                    && "com.squareup.wire.Message$Builder".equals(p[1].getName())
                    && CALLBACK_CLASS.equals(p[2].getName())
                    && PARSER_CLASS.equals(p[3].getName())) {
                return m;
            }
        }
        return null;
    }

    private static void invokeSetter(Object target, String name, Object arg) throws Exception {
        for (Method m : target.getClass().getMethods()) {
            if (name.equals(m.getName()) && m.getParameterTypes().length == 1) {
                m.invoke(target, arg);
                return;
            }
        }
    }

    private static void invokeSetterIfPresent(Object target, String name, Object arg) {
        try { invokeSetter(target, name, arg); } catch (Throwable ignored) { }
    }

    public static String extractUidFromIntent(Intent it) {
        if (it == null) return "";
        try {
            Bundle ex = it.getExtras();
            if (ex == null) return "";
            for (String preferred : new String[] {"param_key_user_id", "user_id", "chatter_id", "uid"}) {
                Object v = ex.get(preferred);
                if (v != null) {
                    String s = String.valueOf(v).trim();
                    if (ProfileBulk.isValidNumericUid(s) && s.length() >= 5) return s;
                }
            }
            for (String k : ex.keySet()) {
                Object v = ex.get(k);
                String s = v == null ? "" : String.valueOf(v).trim();
                if (s.matches("\\d{15,20}")) return s;
            }
        } catch (Throwable ignored) { }
        return "";
    }

    public static String extractNameFromIntent(Intent it) {
        if (it == null) return "";
        try {
            Bundle ex = it.getExtras();
            if (ex == null) return "";
            for (String k : ex.keySet()) {
                if (k != null && k.toLowerCase(Locale.ROOT).contains("name")) {
                    Object v = ex.get(k);
                    String s = v == null ? "" : cleanInvisible(String.valueOf(v));
                    if (!s.isEmpty() && s.length() < 40) return s;
                }
            }
        } catch (Throwable ignored) { }
        return "";
    }

    public static void collectViewTexts(View v, List<String> out) {
        if (v == null || v.getVisibility() != View.VISIBLE) return;
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            String s = cs == null ? "" : cleanInvisible(cs.toString());
            if (!s.isEmpty()) out.add(s);
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) collectViewTexts(vg.getChildAt(i), out);
        }
    }

    private static String cleanInvisible(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]", "").trim();
    }

    private static Object getFieldValue(Object target, String fieldName) {
        if (target == null) return null;
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable err) {
                return null;
            }
        }
        return null;
    }

    private static String asTrimmedString(Object v) {
        if (v == null) return "";
        if (v instanceof CharSequence || v instanceof Number || v instanceof Boolean || v instanceof Enum) {
            return String.valueOf(v).trim();
        }
        // 兼容飞书 Wire PB I18nVal 包装对象（如 UserInfo.tenant_name: {default_val, i18n_vals}）
        Object i18nMapObj = getFieldValue(v, "i18n_vals");
        if (i18nMapObj instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) i18nMapObj;
            for (String lang : new String[]{"zh_cn", "zh_CN", "zh_hk", "en_us"}) {
                Object hit = m.get(lang);
                if (hit instanceof CharSequence && ((CharSequence) hit).length() > 0) {
                    return hit.toString().trim();
                }
            }
            for (Object val : m.values()) {
                if (val instanceof CharSequence && ((CharSequence) val).length() > 0) {
                    String s = val.toString().trim();
                    if (!s.isEmpty()) return s;
                }
            }
        }
        Object defVal = getFieldValue(v, "default_val");
        if (defVal instanceof CharSequence) {
            String s = defVal.toString().trim();
            if (!s.isEmpty()) return s;
        }
        String raw = String.valueOf(v).trim();
        return ProfileBulk.isJavaObjectToString(raw) ? "" : raw;
    }

    private static boolean asBoolean(Object v) {
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        return "true".equalsIgnoreCase(String.valueOf(v).trim());
    }

    private static long asLong(Object v) {
        if (v instanceof Number) return ((Number) v).longValue();
        if (v != null) {
            try { return Long.parseLong(String.valueOf(v).trim()); } catch (Throwable ignored) { }
        }
        return 0L;
    }

    private static String normalizeTenant(String v) {
        if (v == null) return "";
        String t = v.trim();
        if (t.isEmpty() || "0".equals(t) || "null".equalsIgnoreCase(t) || "__CONFLICT__".equals(t)) return "";
        return t;
    }

    private static void safePut(JSONObject o, String k, String val) {
        if (val == null || val.isEmpty() || !ProfileBulk.isPrintableText(val)) return;
        try { o.put(k, val); } catch (Throwable ignored) { }
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    private static String readFileText(File file) throws Exception {
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(file.length(), 65536L));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

    private static Object handleObjectMethod(Object proxy, Method method, Object[] args) {
        String n = method.getName();
        if ("equals".equals(n)) return Boolean.valueOf(args != null && args.length == 1 && proxy == args[0]);
        if ("hashCode".equals(n)) return Integer.valueOf(System.identityHashCode(proxy));
        return "ProfileCardSyncProxy";
    }

    private static Object defaultReturn(Class<?> rt) {
        if (rt == boolean.class) return Boolean.FALSE;
        if (rt == int.class) return Integer.valueOf(0);
        if (rt == long.class) return Long.valueOf(0L);
        return null;
    }
}
