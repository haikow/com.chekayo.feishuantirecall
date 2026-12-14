package com.chekayo.larkresign;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;

import com.chekayo.feishuantirecall.Config;
import com.chekayo.feishuantirecall.ProfileBulk;
import com.chekayo.feishuantirecall.LegacyArchiveMigration;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 通过飞书 SDK 的通讯录命令读取组织树和成员资料，不依赖组织页控件、滚动或点击。
 * 命令及 protobuf 类型在版本间不存在时会安全跳过，不使用无法确认企业归属的数据库句柄。
 */
final class OrganizationApiCollector {
    private static final String TAG = "LarkOrgApi";
    private static final String COMMAND_CLASS = "com.bytedance.lark.pb.basic.v1.Command";
    private static final String STRATEGY_CLASS = "com.bytedance.lark.pb.basic.v1.SyncDataStrategy";
    private static final String DEPT_REQUEST = "com.bytedance.lark.pb.contact.v1.GetSubordinateDepartmentsRequest";
    private static final String DEPT_RESPONSE = "com.bytedance.lark.pb.contact.v1.GetSubordinateDepartmentsRequestResponse";
    private static final String COMBINED_REQUEST = "com.bytedance.lark.pb.contact.v1.GetDepartmentCombineChatRequest";
    private static final String COMBINED_RESPONSE = "com.bytedance.lark.pb.contact.v1.GetDepartmentCombineChatResponse";
    private static final String PROFILE_REQUEST = "com.bytedance.lark.pb.contact.v2.GetUserProfileRequest";
    private static final String PROFILE_RESPONSE = "com.bytedance.lark.pb.contact.v2.GetUserProfileResponse";
    private static final String CHATTERS_REQUEST = "com.bytedance.lark.pb.contact.v1.MGetChattersRequest";
    private static final String CHATTERS_RESPONSE = "com.bytedance.lark.pb.contact.v1.MGetChattersResponse";
    private static final String CALLBACK = "com.larksuite.framework.callback.IGetDataCallback";
    private static final String SENDER = "com.ss.android.lark.sdk.SdkSender";
    private static final String PARSER = "com.ss.android.lark.sdk.SdkSender$IParser";
    private static final int PAGE_SIZE = 100;
    // 防止畸形响应无限扩张；正常大组织通过分段断点继续，不在 2000 人处截断。
    private static final int MAX_DEPARTMENTS = 100000;
    private static final int MAX_MEMBERS = 100000;
    private static final long REQUEST_TIMEOUT_MS = 20_000L;
    private static final long RUN_TIMEOUT_MS = 9 * 60_000L;
    private static final long PROFILE_DELAY_MS = 750L;
    private static final long PROFILE_CACHE_MS = 30 * 60_000L;

    private static HandlerThread thread;
    private static Handler handler;
    private static Context appContext;
    private static ClassLoader hostLoader;
    private static File profilesFile;
    private static volatile long generation;
    private static long lastPeriodicStart;
    private static String lastPeriodicAccount = "";
    private static Run activeRun;
    private static boolean installed;

    private OrganizationApiCollector() { }

    static synchronized void install(Context context, ClassLoader loader) {
        if (installed) return;
        installed = true;
        appContext = context.getApplicationContext();
        hostLoader = loader;
        ensureWorker();
        handler.post(new Runnable() {
            @Override public void run() {
                requestRefresh(false);
                handler.postDelayed(this, 15_000L);
            }
        });
    }

    static void requestRefresh(final boolean force) {
        final Handler worker = handler;
        if (worker == null) return;
        worker.post(new Runnable() {
            @Override public void run() {
                Config.load();
                if (!Config.resign) {
                    if (force) com.chekayo.feishuantirecall.Diag.w("组织采集刷新已跳过：离职同事统计开关未开启");
                    return;
                }
                com.chekayo.feishuantirecall.ArchiveScope scope = com.chekayo.feishuantirecall.ArchiveRuntime.current(appContext);
                if (scope == null || !com.chekayo.feishuantirecall.ArchiveRuntime.isCurrent(scope)) {
                    if (force) com.chekayo.feishuantirecall.Diag.w("组织采集刷新已跳过：当前账号或企业范围尚未确认");
                    return;
                }
                String uid = scope.account;
                if (!force && !com.chekayo.feishuantirecall.ArchiveRuntime.options(appContext).enabled) return;
                File destination = new File(com.chekayo.feishuantirecall.AccountPaths.resignDir(
                        appContext, appContext.getPackageName(), uid), "profiles.json");
                refresh(appContext, hostLoader, destination, force);
            }
        });
    }

    private static void ensureWorker() {
        if (thread == null || !thread.isAlive()) {
            thread = new HandlerThread("feishukit-org-api");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
    }

    static void refresh(Context context, ClassLoader loader, File destination, boolean force) {
        if (context == null || loader == null || destination == null) return;
        synchronized (OrganizationApiCollector.class) {
            appContext = context.getApplicationContext();
            hostLoader = loader;
            profilesFile = destination;
            com.chekayo.feishuantirecall.ArchiveScope scope = com.chekayo.feishuantirecall.ArchiveRuntime.current(context);
            if (scope == null || !com.chekayo.feishuantirecall.ArchiveRuntime.isCurrent(scope)) return;
            String account = scope.account;
            if (!force && !com.chekayo.feishuantirecall.ArchiveRuntime.options(context).due(scope.key(), lastPeriodicAccount,
                    android.os.SystemClock.elapsedRealtime(), lastPeriodicStart)) return;
            if (activeRun != null && current(activeRun.id)) {
                if (force) android.util.Log.i(TAG, "组织采集正在进行，继续当前进度");
                return;
            }
            lastPeriodicStart = android.os.SystemClock.elapsedRealtime();
            lastPeriodicAccount = scope.key();
            ensureWorker();
            final long runGeneration = ++generation;
            handler.post(new Runnable() {
                @Override public void run() { begin(runGeneration); }
            });
        }
    }

    private static void begin(long runGeneration) {
        if (runGeneration != generation) return;
        activeRun = null;
        try {
            Config.load();
            if (!Config.resign) return;
            String account = readAccount(hostLoader);
            if (!OrganizationApiCompat.validId(account)) return;
            File expected = new File(com.chekayo.feishuantirecall.AccountPaths.resignDir(appContext,
                    appContext.getPackageName(), account), "profiles.json");
            if (!expected.getCanonicalFile().equals(profilesFile.getCanonicalFile())) return;
            File parent = expected.getParentFile();
            if (!parent.isDirectory() && !parent.mkdirs()) throw new java.io.IOException("Archive directory unavailable");
            Run run = new Run(runGeneration, profilesFile, account, hostLoader);
            run.scope = com.chekayo.feishuantirecall.ArchiveRuntime.current(appContext);
            if (!com.chekayo.feishuantirecall.ArchiveRuntime.isCurrent(run.scope)) return;
            activeRun = run;
            run.segmentStarted = android.os.SystemClock.elapsedRealtime();
            // 部门遍历可能耗时或因接口受限提前结束，先幂等迁入本宿主已有旧档案并同步。
            int earlyMigrated = 0;
            try {
                earlyMigrated = LegacyArchiveMigration.migrateScope(appContext.getFilesDir(), run.scope);
                if (earlyMigrated > 0) {
                    com.chekayo.feishuantirecall.ArchiveSync.pushAll();
                    com.chekayo.feishuantirecall.Diag.w("组织采集启动前已迁入旧档案 " + earlyMigrated + " 条");
                }
            } catch (Throwable error) {
                android.util.Log.w(TAG, "采集前迁移旧档案失败: " + error.getClass().getSimpleName());
                com.chekayo.feishuantirecall.Diag.w("组织采集启动前迁移旧档案失败: " + error.getClass().getSimpleName());
            }
            if (run.restoreCheckpoint()) {
                run.importedLegacy += earlyMigrated;
                android.util.Log.i(TAG, "组织采集已恢复断点：部门页=" + run.departmentCount + "，成员=" + run.members.size());
                com.chekayo.feishuantirecall.Diag.w("组织采集已恢复断点：部门页=" + run.departmentCount + "，成员=" + run.members.size());
                run.nextDepartment();
                return;
            }
            run.importedLegacy += earlyMigrated;
            Class<?> builder = hostLoader.loadClass(DEPT_REQUEST + "$Builder");
            Object requestBuilder = builder.newInstance();
            setEnum(requestBuilder, "sync_data_strategy", STRATEGY_CLASS, "FORCE_SERVER");
            send("GET_SUBORDINATE_DEPARTMENTS", requestBuilder, DEPT_RESPONSE,
                    new ResponseHandler() {
                @Override public void onResponse(Object response) {
                    Object roots = field(response, "departments");
                    if (!(roots instanceof List)) { run.errors++; run.finish(); return; }
                    List<?> departments = (List<?>) roots;
                    Object count = field(response, "member_count");
                    if (count instanceof Number && ((Number) count).intValue() >= 0) run.expectedMemberCount = ((Number) count).intValue();
                    for (Object department : departments) run.enqueueDepartment(department, 0, 0);
                    if (departments.isEmpty()) run.errors++;
                    run.saveCheckpoint();
                    run.nextDepartment();
                }
            }, run);
            android.util.Log.i(TAG, "已请求所属部门，将回溯祖先并遍历可见组织分支");
            com.chekayo.feishuantirecall.Diag.w("组织采集已启动：正在请求所属部门");
        } catch (Throwable e) {
            fail(runGeneration, "启动通讯录请求", e);
        }
    }

    private static final class Run {
        final long id;
        final File destination;
        final String account;
        com.chekayo.feishuantirecall.ArchiveScope scope;
        final ClassLoader loader;
        boolean finished;
        int profilesSinceFlush;
        final ArrayDeque<DepartmentPage> departments = new ArrayDeque<DepartmentPage>();
        final HashSet<String> seenDepartmentPages = new HashSet<String>();
        final LinkedHashMap<String, JSONObject> members = new LinkedHashMap<String, JSONObject>();
        final ArrayList<String> profileIds = new ArrayList<String>();
        boolean departmentRequest;
        boolean profileRequest;
        int departmentCount;
        int profileIndex;
        int errors;
        int consecutiveProfileErrors;
        long segmentStarted;
        int pagesSinceCheckpoint;
        final LinkedHashMap<String, JSONObject> departmentNodes = new LinkedHashMap<String, JSONObject>();
        final LinkedHashMap<String, Integer> fieldCounts = new LinkedHashMap<String, Integer>();
        final HashSet<String> dirtyMembers = new HashSet<String>();
        final LinkedHashMap<String, Integer> commandFailures = new LinkedHashMap<String, Integer>();
        Number lastErrorCode;
        final HashSet<String> rosterIds = new HashSet<String>();
        final HashSet<String> verifiedIds = new HashSet<String>();
        final ArrayList<String> basicIds = new ArrayList<String>();
        JSONObject localLegacy = new JSONObject(), remoteLegacy = new JSONObject();
        int basicIndex, importedLegacy, cachedProfiles, skippedSmsProfiles;
        boolean basicPrepared, basicComplete, basicRequest;
        int expectedMemberCount = -1;

        Run(long generation, File destination, String account, ClassLoader loader) {
            id = generation; this.destination = destination; this.account = account; this.loader = loader;
        }

        void enqueueDepartment(Object department, int departmentOffset, int chatterOffset) {
            if (department == null) return;
            String id = string(field(department, "id"));
            if (!validDepartmentId(id)) { errors++; return; }
            rememberDepartment(department);
            enqueueId(id, string(field(department, "name")), string(field(department, "parent_id")), departmentOffset, chatterOffset);
        }

        void enqueueId(String id, String name, String parent, int departmentOffset, int chatterOffset) {
            if (!validDepartmentId(id)) return;
            String pageKey = id + ':' + departmentOffset + ':' + chatterOffset;
            if (seenDepartmentPages.contains(pageKey)) return;
            if (departmentCount >= MAX_DEPARTMENTS) { errors++; return; }
            seenDepartmentPages.add(pageKey);
            departments.addLast(new DepartmentPage(id, name, parent, departmentOffset, chatterOffset));
            departmentCount++;
        }

        void rememberDepartment(Object department) {
            String depId = string(field(department, "id"));
            if (!validDepartmentId(depId)) return;
            try {
                JSONObject node = departmentNodes.get(depId);
                if (node == null) node = new JSONObject().put("id", depId);
                putString(node, "name", field(department, "name"));
                putString(node, "parent_id", field(department, "parent_id"));
                putString(node, "ref_parent_id", field(department, "ref_parent_id"));
                putString(node, "leader_id", field(department, "leader_id"));
                for (String key : new String[] {"member_count", "member_count_by_display_rule", "has_sub_departments"}) {
                    Object value = field(department, key);
                    if (value instanceof Number || value instanceof Boolean) node.put(key, value);
                }
                departmentNodes.put(depId, node);
            } catch (Exception ignored) { errors++; }
        }

        void discoverAncestors(Object department) {
            if (department == null) return;
            rememberDepartment(department);
            String depId = string(field(department, "id"));
            for (String key : new String[] {"parent_id", "ref_parent_id"}) {
                String parent = string(field(department, key));
                // 0 只允许作为服务端提供的部门标识，不用于账号或成员身份。
                if (!parent.equals(depId)) enqueueId(parent, "", "", 0, 0);
            }
        }

        void enqueuePage(DepartmentPage page, int departmentOffset, int chatterOffset) {
            if (departmentCount >= MAX_DEPARTMENTS || departmentOffset < 0 || chatterOffset < 0) { errors++; return; }
            String key = page.departmentId + ':' + departmentOffset + ':' + chatterOffset;
            if (!seenDepartmentPages.add(key)) return;
            departments.addLast(new DepartmentPage(page.departmentId, page.name, page.parentId,
                    departmentOffset, chatterOffset));
            departmentCount++;
        }

        void nextDepartment() {
            if (!current(id) || departmentRequest || profileRequest || basicRequest) return;
            if (pauseIfNeeded()) return;
            DepartmentPage page = departments.pollFirst();
            if (page == null) {
                startProfiles();
                return;
            }
            departmentRequest = true;
            try {
                Object b = hostLoader.loadClass(COMBINED_REQUEST + "$Builder").newInstance();
                set(b, "department_id", page.departmentId);
                set(b, "offset", Integer.valueOf(page.departmentOffset));
                set(b, "count", Integer.valueOf(PAGE_SIZE));
                set(b, "chatter_offset", Integer.valueOf(page.chatterOffset));
                set(b, "chatter_count", Integer.valueOf(PAGE_SIZE));
                set(b, "need_path", Boolean.TRUE);
                set(b, "sub_department_paging", Boolean.TRUE);
                set(b, "use_display_order", Boolean.TRUE);
                send("GET_DEPARTMENT_COMBINE_CHAT", b, COMBINED_RESPONSE,
                        new ResponseHandler() {
                    @Override public void onResponse(Object response) {
                        try {
                            consumeDepartment(page, response);
                        } catch (Throwable e) {
                            errors++;
                            android.util.Log.w(TAG, "解析部门响应失败: " + e.getClass().getSimpleName());
                        }
                        departmentRequest = false;
                        if (++pagesSinceCheckpoint >= 25) { flush(); saveCheckpoint(); }
                        handler.postDelayed(new Runnable() {
                            @Override public void run() { nextDepartment(); }
                        }, 100L);
                    }
                }, this);
            } catch (Throwable e) {
                departmentRequest = false;
                errors++;
                android.util.Log.w(TAG, "部门请求不可用: " + e.getClass().getSimpleName());
                handler.post(new Runnable() {
                    @Override public void run() { nextDepartment(); }
                });
            }
        }

        void consumeDepartment(DepartmentPage page, Object response) {
            for (Object ancestor : list(field(response, "parent_departments"))) {
                enqueueDepartment(ancestor, 0, 0);
                discoverAncestors(ancestor);
            }
            Object structure = field(response, "department_structure");
            if (structure == null) { errors++; return; }
            Object department = field(structure, "department");
            discoverAncestors(department);
            if (page.chatterOffset == 0) {
                for (Object child : list(field(structure, "sub_departments"))) enqueueDepartment(child, 0, 0);
            }
            String depId = string(field(department, "id"));
            if (!validDepartmentId(depId)) depId = page.departmentId;
            String name = string(field(department, "name"));
            for (Object chatter : list(field(structure, "chatters"))) {
                mergeDepartmentMember(chatter, "", depId, name.isEmpty() ? page.name : name);
            }
            // 负责人不一定包含在 chatters；管理员有时仅返回 ID，统一补取基础资料并按 ID 去重。
            mergeDepartmentMember(field(structure, "leader"), "", depId, name);
            for (Object leader : list(field(structure, "deptLeaders")))
                mergeDepartmentMember(field(leader, "leader"), string(field(leader, "leaderID")), depId, name);
            for (String key : new String[] {"administrator", "super_administrator"})
                for (Object administrator : list(field(structure, key)))
                    mergeDepartmentMember(null, string(administrator), depId, name);
            if (bool(field(structure, "is_user_exceed_limit"))) {
                errors++;
                android.util.Log.w(TAG, "部门成员受到服务端可见数量限制，本轮标记为部分完成");
            }
            // 成员分页始终以部门偏移 0 为基准，避免两个游标构成笛卡尔积。
            if (page.departmentOffset == 0 && bool(field(structure, "has_more")))
                enqueuePage(page, 0, page.chatterOffset + PAGE_SIZE);
            if (page.chatterOffset == 0 && bool(field(structure, "has_more_department")))
                enqueuePage(page, page.departmentOffset + PAGE_SIZE, 0);
        }

        void mergeDepartmentMember(Object chatter, String fallbackId, String depId, String departmentName) {
            String uid = string(field(chatter, "id"));
            if (uid.isEmpty()) uid = fallbackId;
            if (!OrganizationApiCompat.validId(uid)) return;
            String tenant = string(field(chatter, "tenant_id"));
            if (!tenant.isEmpty() && scope != null && !scope.tenant.equals(tenant)) return;
            if (isBot(chatter)) return;
            if (!members.containsKey(uid) && members.size() >= MAX_MEMBERS) { errors++; return; }
            mergeChatter(chatter, departmentName);
            try {
                JSONObject row = members.get(uid);
                if (row == null) { row = new JSONObject().put("id", uid); members.put(uid, row); }
                JSONArray ids = row.optJSONArray("department_ids");
                if (ids == null) { ids = new JSONArray(); row.put("department_ids", ids); }
                addUnique(ids, depId);
                rosterIds.add(uid); dirtyMembers.add(uid);
            } catch (Exception ignored) { errors++; }
        }

        void prepareBasicProfiles() {
            if (basicPrepared) return;
            basicPrepared = true;
            try {
                localLegacy = LegacyArchiveMigration.scan(appContext.getFilesDir(), scope.tenant, scope.account, true);
                int offset = 0;
                for (int page = 0; page < 10000 && current(id); page++) {
                    android.os.Bundle request = new android.os.Bundle();
                    request.putString("uid", scope.account); request.putString("tenant", scope.tenant);
                    request.putString("source", scope.source); request.putLong("revision", scope.revision); request.putInt("offset", offset);
                    android.os.Bundle reply = appContext.getContentResolver().call(
                            android.net.Uri.parse("content://com.chekayo.feishuantirecall.config"), "archiveLegacyCandidates", null, request);
                    if (reply == null) break;
                    JSONArray rows = new JSONArray(reply.getString("json", "[]"));
                    for (int i = 0; i < rows.length(); i++) LegacyArchiveMigration.merge(remoteLegacy, rows.getJSONObject(i));
                    if (!reply.getBoolean("more")) break;
                    int next = reply.getInt("next", offset);
                    if (next <= offset) throw new IllegalStateException("Legacy cursor stalled");
                    offset = next;
                }
                // 只有当前宿主自己的企业证据可直接迁入历史；模块旧副本必须再由 SDK 或宿主同 ID 佐证。
                if (current(id)) importedLegacy += LegacyArchiveMigration.importRows(destination, localLegacy,
                        scope.tenant, rosterIds, verifiedIds, true);
            } catch (Throwable ignored) { errors++; android.util.Log.w(TAG, "读取旧版档案失败，保留原文件并继续组织采集"); }
            HashSet<String> unique = new HashSet<String>(members.keySet());
            unique.addAll(LegacyArchiveMigration.keys(localLegacy)); unique.addAll(LegacyArchiveMigration.keys(remoteLegacy));
            try {
                JSONObject archived = new JSONObject(readSnapshot(destination));
                for (String key : keys(archived)) if (OrganizationApiCompat.validId(key)) unique.add(key);
            } catch (Exception ignored) { errors++; }
            for (String uid : unique) {
                if (basicIds.size() >= MAX_MEMBERS) { errors++; break; }
                basicIds.add(uid);
            }
        }

        void nextBasicProfiles() {
            if (!current(id) || basicRequest) return;
            prepareBasicProfiles();
            if (pauseIfNeeded()) return;
            if (basicIndex >= basicIds.size()) {
                basicComplete = true;
                try {
                    HashSet<String> proven = new HashSet<String>(verifiedIds);
                    proven.addAll(LegacyArchiveMigration.keys(localLegacy));
                    if (current(id)) importedLegacy += LegacyArchiveMigration.importRows(destination, remoteLegacy,
                            scope.tenant, rosterIds, proven, false);
                } catch (Exception ignored) { errors++; }
                flush(); saveCheckpoint(); startProfiles(); return;
            }
            final ArrayList<String> batch = new ArrayList<String>(basicIds.subList(basicIndex, Math.min(basicIds.size(), basicIndex + 100)));
            basicIndex += batch.size(); basicRequest = true;
            try {
                Object b = loader.loadClass(CHATTERS_REQUEST + "$Builder").newInstance();
                set(b, "chatter_ids", batch); setIfPresent(b, "is_from_server", Boolean.TRUE);
                setEnum(b, "sync_data_strategy", STRATEGY_CLASS, "FORCE_SERVER");
                send("MGET_CHATTERS", b, CHATTERS_RESPONSE, new ResponseHandler() {
                    @Override public void onResponse(Object response) {
                        consumeBasicProfiles(batch, response);
                        basicRequest = false; flush(); saveCheckpoint();
                        handler.postDelayed(new Runnable() { @Override public void run() { nextBasicProfiles(); } }, PROFILE_DELAY_MS);
                    }
                }, this);
            } catch (Exception ignored) {
                errors++; basicRequest = false;
                handler.postDelayed(new Runnable() { @Override public void run() { nextBasicProfiles(); } }, PROFILE_DELAY_MS);
            }
        }

        void consumeBasicProfiles(List<String> requested, Object response) {
            Object values = field(field(response, "entity"), "chatters");
            if (!(values instanceof java.util.Map)) { errors++; return; }
            for (Object chatter : ((java.util.Map<?, ?>) values).values()) {
                String uid = string(field(chatter, "id"));
                if (!requested.contains(uid) || !scope.tenant.equals(string(field(chatter, "tenant_id"))) || isBot(chatter)) continue;
                verifiedIds.add(uid);
                // 当前可见组织与历史 ID 分开计数；已知离职成员可通过此命令取得姓名、状态和 update_time。
                mergeChatter(chatter, "");
                JSONObject row = members.get(uid);
                if (row != null) try { row.put("basic_verified_at", System.currentTimeMillis()); }
                catch (Exception ignored) { errors++; }
            }
        }

        void mergeChatter(Object chatter, String departmentName) {
            if (chatter == null) return;
            String userId = string(field(chatter, "id"));
            if (isBot(chatter)) return;
            if (!OrganizationApiCompat.validId(userId) || (!members.containsKey(userId) && members.size() >= MAX_MEMBERS)) { errors++; return; }
            JSONObject row = members.get(userId);
            try {
                // 同一成员可能出现在多个部门，基础字段按首次发现计数。
                if (row == null) countFields("chatter.", chatter, new String[] {"id", "name", "en_us_name", "alias",
                        "another_name", "tenant_id", "is_resigned", "is_frozen", "is_registered", "update_time", "email"});
                if (row == null) row = new JSONObject();
                row.put("id", userId);
                putString(row, "name", field(chatter, "name"));
                putString(row, "en_us_name", field(chatter, "en_us_name"));
                putString(row, "alias", field(chatter, "alias"));
                putString(row, "another_name", field(chatter, "another_name"));
                putString(row, "tenant_id", field(chatter, "tenant_id"));
                if (scope != null && row.has("tenant_id")) row.put("is_home", scope.tenant.equals(row.optString("tenant_id")));
                putString(row, "chatter_type", field(chatter, "type"));
                if (field(chatter, "is_registered") != null) row.put("is_registered", bool(field(chatter, "is_registered")));
                Object resigned = field(chatter, "is_resigned");
                if (resigned != null) row.put("is_resigned", bool(resigned));
                Object frozen = field(chatter, "is_frozen");
                if (frozen != null) row.put("is_frozen", bool(frozen));
                Object updateTime = field(chatter, "update_time");
                long timestamp = longValue(updateTime);
                if (timestamp > 0) {
                    row.put("update_time", timestamp);
                    if (row.optBoolean("is_resigned", false)) row.put("resigned_at", timestamp);
                }
                if (!departmentName.isEmpty()) {
                    String old = row.optString("department", "");
                    if (old.isEmpty()) row.put("department", departmentName);
                    else if (!containsPath(old, departmentName)) row.put("department", old + " ; " + departmentName);
                }
                members.put(userId, row);
                dirtyMembers.add(userId);
            } catch (Throwable ignored) { errors++; }
        }

        void startProfiles() {
            if (!current(id) || profileRequest) return;
            if (!basicComplete) { nextBasicProfiles(); return; }
            if (pauseIfNeeded()) return;
            if (profileIds.isEmpty()) {
                addHistoricalMembers();
                JSONObject cached = new JSONObject();
                try { if (destination.isFile()) cached = new JSONObject(readSnapshot(destination)); }
                catch (Exception ignored) { errors++; }
                for (String uid : members.keySet()) {
                    // 离职详情常被服务端拒绝，已有基础信息和历史资料即可，无需逐个撞不可用的资料页。
                    JSONObject member = members.get(uid);
                    if (!member.optBoolean("is_resigned", false) && (rosterIds.contains(uid) || verifiedIds.contains(uid))) {
                        if (reusableProfile(cached.optJSONObject(uid), member, System.currentTimeMillis())) cachedProfiles++;
                        else profileIds.add(uid);
                    }
                }
            }
            if (profileIndex >= profileIds.size()) { finish(); return; }
            final String userId = profileIds.get(profileIndex++);
            profileRequest = true;
            try {
                Object b = hostLoader.loadClass(PROFILE_REQUEST + "$Builder").newInstance();
                set(b, "user_id", userId);
                setEnum(b, "sync_data_strategy", STRATEGY_CLASS, "FORCE_SERVER");
                setEnumIfPresent(b, "scene", PROFILE_REQUEST + "$Scene", "BY_USER_ID");
                setEnumIfPresent(b, "source", "com.bytedance.lark.pb.basic.v1.ContactSource", "UNKNOWN_SOURCE");
                setIfPresent(b, "need_audit", Boolean.TRUE);
                setIfPresent(b, "is_support_one_way_relation", Boolean.TRUE);
                setIfPresent(b, "is_support_memo_richtext", Boolean.TRUE);
                setIfPresent(b, "use_new_layout", Boolean.TRUE);
                send("GET_USER_PROFILE_V2", b, PROFILE_RESPONSE,
                        new ResponseHandler() {
                    @Override public void onResponse(Object response) {
                        try { mergeProfile(userId, response); }
                        catch (Throwable e) {
                            errors++;
                            android.util.Log.w(TAG, "解析成员资料失败: " + e.getClass().getSimpleName());
                        }
                        profileRequest = false;
                        consecutiveProfileErrors = 0;
                        if (++profilesSinceFlush >= 25) { flush(); saveCheckpoint(); }
                        handler.postDelayed(new Runnable() {
                            @Override public void run() { startProfiles(); }
                        }, PROFILE_DELAY_MS);
                    }
                }, this);
            } catch (Throwable e) {
                profileRequest = false;
                errors++;
                if (++consecutiveProfileErrors >= 20) { finish(); return; }
                handler.postDelayed(new Runnable() {
                    @Override public void run() { startProfiles(); }
                }, PROFILE_DELAY_MS);
            }
        }

        void mergeProfile(String userId, Object response) throws Exception {
            JSONObject row = members.get(userId);
            if (row == null) row = new JSONObject().put("id", userId);
            Object info = field(response, "user_info");
            if (info == null) throw new IllegalStateException("Missing profile information");
            if (info != null) {
                String responseId = string(field(info, "user_id"));
                if (!responseId.isEmpty() && !userId.equals(responseId)) throw new IllegalStateException("Profile identity mismatch");
                countFields("profile.", info, new String[] {"user_id", "user_name", "alias", "another_name", "tenant_id",
                        "tenant_name", "leader_id", "is_resigned", "is_frozen", "is_registered", "gender", "work_status"});
                putString(row, "name", field(info, "user_name"));
                putString(row, "alias", field(info, "alias"));
                putString(row, "another_name", field(info, "another_name"));
                putString(row, "tenant_id", field(info, "tenant_id"));
                putString(row, "leader_id", field(info, "leader_id"));
                if (field(info, "is_registered") != null) row.put("is_registered", bool(field(info, "is_registered")));
                Object resigned = field(info, "is_resigned");
                if (resigned != null) row.put("is_resigned", bool(resigned));
                Object frozen = field(info, "is_frozen");
                if (frozen != null) row.put("is_frozen", bool(frozen));
            }
            for (Object profileField : list(field(response, "field_orders"))) {
                String key = string(field(profileField, "key"));
                String raw = string(field(profileField, "json_field_val"));
                // 只记录标准字段名与非空计数，不记录字段值、通讯令牌或任意自定义字段名。
                if (key.matches("B-[A-Z0-9-]{1,64}") && meaningfulField(raw)) {
                    Integer count = fieldCounts.get(key);
                    fieldCounts.put(key, count == null ? 1 : count + 1);
                }
                String target = profileKey(key);
                if (target.isEmpty()) continue;
                String value = ProfileBulk.flat(string(field(profileField, "json_field_val")));
                if (!value.isEmpty()) row.put(target, value);
            }
            if (row.optBoolean("is_resigned", false) && row.optLong("update_time", 0) > 0
                    && row.optLong("resigned_at", 0) <= 0)
                row.put("resigned_at", row.optLong("update_time"));
            members.put(userId, row);
            row.put("profile_verified_at", System.currentTimeMillis());
            row.put("profile_update_time", row.optLong("update_time", 0));
            dirtyMembers.add(userId);
        }

        void addHistoricalMembers() {
            try {
                if (!destination.isFile()) return;
                if (destination.length() > 16 * 1024 * 1024) { errors++; return; }
                JSONObject old = new JSONObject(readSnapshot(destination));
                java.util.Iterator<String> ids = old.keys();
                while (ids.hasNext()) {
                    String userId = ids.next();
                    if (OrganizationApiCompat.validId(userId) && !members.containsKey(userId)) {
                        if (members.size() >= MAX_MEMBERS) { errors++; break; }
                        JSONObject row = old.optJSONObject(userId);
                        if (row != null) members.put(userId, new JSONObject(row.toString()).put("id", userId));
                    }
                }
            } catch (Throwable ignored) { errors++; }
        }

        void flush() {
            if (!current(id)) return;
            try {
                JSONArray rows = new JSONArray();
                for (String uid : new ArrayList<String>(dirtyMembers)) {
                    JSONObject row = members.get(uid);
                    if (row == null) continue;
                    addDepartmentPaths(row);
                    // 没有成功响应的历史 ID 不生成新记录或刷新其采集时间。
                    if (row.length() > 1) rows.put(row);
                }
                ProfileBulk.mergeApiRoster(rows, destination);
                dirtyMembers.clear();
                profilesSinceFlush = 0;
                writeOrganizationReport(false);
            } catch (Throwable ignored) {
                errors++;
                android.util.Log.w(TAG, "写入 API 档案失败");
            }
        }

        void finish() {
            if (!current(id)) return;
            if (expectedMemberCount >= 0 && rosterIds.size() != expectedMemberCount) {
                errors++;
                android.util.Log.w(TAG, "组织人数未对齐：接口报告=" + expectedMemberCount + "，去重组织成员=" + rosterIds.size());
            }
            for (JSONObject member : members.values()) if (!member.has("is_resigned")) errors++;
            // 祖先可能晚于子部门发现，最终按完整部门索引重新生成所有归属路径。
            dirtyMembers.addAll(rosterIds);
            flush();
            try { com.chekayo.feishuantirecall.EmploymentEvents.completed(destination, errors == 0); }
            catch (Exception ignored) { errors++; }
            writeOrganizationReport(true);
            com.chekayo.feishuantirecall.ArchiveSync.pushAll();
            checkpointFile().delete();
            finished = true;
            String summary = "组织采集" + (errors == 0 ? "完成" : "部分完成") + "：部门=" + departmentNodes.size()
                    + "，部门页=" + departmentCount + "，当前组织成员=" + rosterIds.size() + "，档案成员=" + members.size()
                    + "，旧档案合并=" + importedLegacy + "，详情跳过=" + skippedSmsProfiles + "，异常=" + errors;
            android.util.Log.i(TAG, summary);
            com.chekayo.feishuantirecall.Diag.w(summary);
            android.util.Log.i(TAG, "资料字段非空计数（仅字段名）=" + fieldCounts.toString());
            if (activeRun == this) activeRun = null;
        }

        String departmentPath(String depId) {
            ArrayList<String> names = new ArrayList<String>();
            HashSet<String> visited = new HashSet<String>();
            while (validDepartmentId(depId) && visited.add(depId)) {
                JSONObject node = departmentNodes.get(depId);
                if (node == null) break;
                String name = node.optString("name");
                if (!name.isEmpty()) names.add(0, name);
                depId = node.optString("parent_id");
            }
            StringBuilder path = new StringBuilder();
            for (String name : names) { if (path.length() > 0) path.append('/'); path.append(name); }
            return path.toString();
        }

        void addDepartmentPaths(JSONObject row) throws Exception {
            JSONArray ids = row.optJSONArray("department_ids");
            if (ids == null) return;
            JSONArray paths = new JSONArray();
            for (int i = 0; i < ids.length(); i++) {
                String path = departmentPath(ids.optString(i));
                if (!path.isEmpty()) addUnique(paths, path);
            }
            if (paths.length() > 0) {
                row.put("department_paths", paths);
                StringBuilder text = new StringBuilder();
                for (int i = 0; i < paths.length(); i++) { if (text.length() > 0) text.append(" ; "); text.append(paths.optString(i)); }
                row.put("department", text.toString());
            }
        }

        File checkpointFile() { return new File(destination.getParentFile(), "organization_checkpoint.json"); }

        void writeOrganizationReport(boolean done) {
            if (!current(id)) return;
            try {
                JSONObject nodes = new JSONObject();
                for (String key : departmentNodes.keySet()) {
                    JSONObject node = new JSONObject(departmentNodes.get(key).toString());
                    node.put("path", departmentPath(key)); nodes.put(key, node);
                }
                JSONObject report = new JSONObject().put("version", 2).put("captured_at", System.currentTimeMillis())
                        .put("finished", done).put("complete", done && errors == 0).put("errors", errors)
                        .put("department_count", departmentNodes.size()).put("department_pages", departmentCount)
                        .put("member_count", rosterIds.size()).put("archive_member_count", members.size())
                        .put("roster_member_ids", new JSONArray(rosterIds)).put("expected_member_count", expectedMemberCount)
                        .put("legacy_merged", importedLegacy).put("basic_requested", basicIndex).put("basic_verified", verifiedIds.size())
                        .put("profiles_cached", cachedProfiles)
                        .put("profiles_skipped_100055", skippedSmsProfiles).put("details_complete", done && errors == 0 && skippedSmsProfiles == 0)
                        .put("profiles_requested", profileIndex).put("profiles_total", profileIds.size())
                        .put("remaining_department_pages", departments.size()).put("departments", nodes)
                        .put("field_counts", new JSONObject(fieldCounts));
                File file = new File(destination.getParentFile(), "organization_tree.json");
                atomicJson(file, report, 16 * 1024 * 1024);
                com.chekayo.feishuantirecall.ArchiveSync.pushToModule("organization_tree.json");
            } catch (Exception ignored) { errors++; android.util.Log.w(TAG, "写入组织结构报告失败"); }
        }

        void countFields(String prefix, Object object, String[] names) {
            for (String name : names) {
                Object value = field(object, name);
                if (value == null || (value instanceof String && !meaningfulField((String) value))) continue;
                String key = prefix + name;
                Integer count = fieldCounts.get(key);
                fieldCounts.put(key, count == null ? 1 : count + 1);
            }
        }

        JSONObject snapshot() throws Exception {
            JSONArray queue = new JSONArray();
            for (DepartmentPage p : departments) queue.put(new JSONObject().put("id", p.departmentId).put("name", p.name)
                    .put("parent", p.parentId).put("offset", p.departmentOffset).put("chatter", p.chatterOffset));
            return new JSONObject().put("version", 2).put("owner", scope.key()).put("saved_at", System.currentTimeMillis())
                    .put("queue", queue).put("seen", new JSONArray(seenDepartmentPages)).put("nodes", new JSONObject(departmentNodes))
                    .put("members", new JSONObject(members)).put("profile_ids", new JSONArray(profileIds))
                    .put("profile_index", profileIndex).put("department_count", departmentCount).put("errors", errors)
                    .put("field_counts", new JSONObject(fieldCounts)).put("roster_ids", new JSONArray(rosterIds))
                    .put("verified_ids", new JSONArray(verifiedIds)).put("basic_ids", new JSONArray(basicIds))
                    .put("local_legacy", localLegacy).put("remote_legacy", remoteLegacy).put("basic_index", basicIndex)
                    .put("basic_prepared", basicPrepared).put("basic_complete", basicComplete).put("legacy_merged", importedLegacy)
                    .put("profiles_cached", cachedProfiles)
                    .put("profiles_skipped_100055", skippedSmsProfiles)
                    .put("dirty_ids", new JSONArray(dirtyMembers))
                    .put("expected_member_count", expectedMemberCount);
        }

        boolean restore(JSONObject state) throws Exception {
            if (scope == null || state.optInt("version") != 2 || !scope.key().equals(state.optString("owner"))
                    || System.currentTimeMillis() - state.optLong("saved_at") > 24 * 60 * 60_000L) return false;
            JSONArray queue = state.getJSONArray("queue"), seen = state.getJSONArray("seen"), ids = state.getJSONArray("profile_ids");
            JSONObject nodes = state.getJSONObject("nodes"), rows = state.getJSONObject("members");
            int index = state.getInt("profile_index");
            if (queue.length() > MAX_DEPARTMENTS || seen.length() > MAX_DEPARTMENTS || rows.length() > MAX_MEMBERS
                    || index < 0 || index > ids.length()) return false;
            for (int i = 0; i < queue.length(); i++) {
                JSONObject p = queue.getJSONObject(i);
                if (!validDepartmentId(p.getString("id")) || p.getInt("offset") < 0 || p.getInt("chatter") < 0) return false;
            }
            for (String uid : keys(rows)) if (!OrganizationApiCompat.validId(uid)) return false;
            for (int i = 0; i < ids.length(); i++) if (!OrganizationApiCompat.validId(ids.getString(i))) return false;
            for (String key : keys(nodes)) { if (!validDepartmentId(key)) return false; nodes.getJSONObject(key); }
            for (String key : keys(rows)) rows.getJSONObject(key);
            JSONObject counts = state.optJSONObject("field_counts");
            if (counts != null) for (String key : keys(counts)) counts.getInt(key);
            JSONArray roster = state.getJSONArray("roster_ids"), verified = state.getJSONArray("verified_ids"), basics = state.getJSONArray("basic_ids"), dirty = state.getJSONArray("dirty_ids");
            for (JSONArray values : new JSONArray[] {roster, verified, basics, dirty}) {
                if (values.length() > MAX_MEMBERS) return false;
                for (int i = 0; i < values.length(); i++) if (!OrganizationApiCompat.validId(values.getString(i))) return false;
            }
            JSONObject locals = state.getJSONObject("local_legacy"), remotes = state.getJSONObject("remote_legacy");
            if (state.getInt("basic_index") < 0 || state.getInt("basic_index") > basics.length()) return false;
            for (int i = 0; i < queue.length(); i++) {
                JSONObject p = queue.getJSONObject(i);
                departments.add(new DepartmentPage(p.getString("id"), p.optString("name"), p.optString("parent"), p.getInt("offset"), p.getInt("chatter")));
            }
            for (int i = 0; i < seen.length(); i++) seenDepartmentPages.add(seen.getString(i));
            for (String key : keys(nodes)) departmentNodes.put(key, nodes.getJSONObject(key));
            for (String key : keys(rows)) members.put(key, rows.getJSONObject(key));
            for (int i = 0; i < dirty.length(); i++) if (members.containsKey(dirty.optString(i))) dirtyMembers.add(dirty.optString(i));
            for (int i = 0; i < ids.length(); i++) profileIds.add(ids.getString(i));
            profileIndex = index; departmentCount = state.getInt("department_count"); errors = state.optInt("errors");
            if (counts != null) for (String key : keys(counts)) fieldCounts.put(key, counts.getInt(key));
            for (int i = 0; i < roster.length(); i++) rosterIds.add(roster.getString(i));
            for (int i = 0; i < verified.length(); i++) verifiedIds.add(verified.getString(i));
            for (int i = 0; i < basics.length(); i++) basicIds.add(basics.getString(i));
            localLegacy = locals; remoteLegacy = remotes; basicIndex = state.getInt("basic_index");
            basicPrepared = state.optBoolean("basic_prepared"); basicComplete = state.optBoolean("basic_complete");
            importedLegacy = state.optInt("legacy_merged"); expectedMemberCount = state.optInt("expected_member_count", -1);
            cachedProfiles = state.optInt("profiles_cached");
            skippedSmsProfiles = state.optInt("profiles_skipped_100055");
            return true;
        }

        void saveCheckpoint() {
            if (!current(id)) return;
            try {
                File file = checkpointFile();
                atomicJson(file, snapshot(), 32 * 1024 * 1024);
                pagesSinceCheckpoint = 0;
                android.util.Log.i(TAG, "组织采集进度：部门=" + departmentNodes.size() + "，成员=" + members.size()
                        + "，已请求资料=" + profileIndex + "，剩余部门页=" + departments.size());
            } catch (Exception ignored) { android.util.Log.w(TAG, "保存组织断点失败，当前采集继续"); }
        }

        boolean restoreCheckpoint() {
            File file = checkpointFile();
            if (!file.isFile()) return false;
            try { return restore(new JSONObject(readSnapshot(file))); }
            catch (Exception ignored) { android.util.Log.w(TAG, "组织断点无效，重新获取所属部门"); return false; }
        }

        boolean pauseIfNeeded() {
            if (android.os.SystemClock.elapsedRealtime() - segmentStarted < RUN_TIMEOUT_MS) return false;
            flush(); saveCheckpoint();
            // 队列未完成时不建立离职基线；保留本轮 Run，下一段从同一游标继续。
            segmentStarted = android.os.SystemClock.elapsedRealtime();
            android.util.Log.i(TAG, "组织采集分段继续：剩余部门页=" + departments.size() + "，已发现成员=" + members.size()
                    + "，已读取资料=" + profileIndex);
            handler.postDelayed(new Runnable() { @Override public void run() { nextDepartment(); } }, 2000L);
            return true;
        }
    }

    private static final class DepartmentPage {
        final String departmentId, name, parentId;
        final int departmentOffset, chatterOffset;
        DepartmentPage(String id, String name, String parentId, int departmentOffset, int chatterOffset) {
            this.departmentId=id; this.name=name; this.parentId=parentId;
            this.departmentOffset=departmentOffset; this.chatterOffset=chatterOffset;
        }
    }

    private interface ResponseHandler { void onResponse(Object response); }

    private static void send(final String commandName, final Object requestBuilder,
                             final String responseName, final ResponseHandler responseHandler,
                             final Run run) throws Exception {
        if (!current(run.id)) return;
        final ClassLoader loader = run.loader;
        final Object command = OrganizationApiCompat.constant(loader.loadClass(COMMAND_CLASS), commandName);
        final Class<?> responseClass = loader.loadClass(responseName);
        final OrganizationApiCompat.RequestGate gate = new OrganizationApiCompat.RequestGate();
        final Runnable failure = new Runnable() {
            @Override public void run() {
                if (!current(run.id)) return;
                if (skipSmsProfile(commandName, run.lastErrorCode)) {
                    // 100055：需要发短信但没有 mobile。按用户要求跳过，不补传手机号，不重试此成员详情。
                    run.lastErrorCode = null; run.profileRequest = false; run.consecutiveProfileErrors = 0;
                    int count = ++run.skippedSmsProfiles;
                    if (count == 1 || count % 20 == 0)
                        android.util.Log.i(TAG, "成员详情需要短信但未设置手机号（100055），已跳过，累计=" + count);
                    handler.postDelayed(new Runnable() { @Override public void run() { run.startProfiles(); } }, PROFILE_DELAY_MS);
                    return;
                }
                run.errors++;
                Integer previous = run.commandFailures.get(commandName);
                int count = previous == null ? 1 : previous + 1;
                run.commandFailures.put(commandName, count);
                if (count == 1 || count % 20 == 0) {
                    String warn = ("GET_USER_PROFILE_V2".equals(commandName) ? "成员详情" : "部门目录")
                            + "请求失败或超时，累计=" + count + (run.lastErrorCode == null ? "" : "，服务端错误码=" + run.lastErrorCode);
                    android.util.Log.w(TAG, warn);
                    com.chekayo.feishuantirecall.Diag.w("组织采集: " + warn);
                }
                run.lastErrorCode = null;
                if ("GET_SUBORDINATE_DEPARTMENTS".equals(commandName)) run.finish();
                else if ("GET_DEPARTMENT_COMBINE_CHAT".equals(commandName)) {
                    run.departmentRequest = false;
                    run.nextDepartment();
                } else if ("MGET_CHATTERS".equals(commandName)) {
                    run.basicRequest = false;
                    handler.postDelayed(new Runnable() { @Override public void run() { run.nextBasicProfiles(); } }, PROFILE_DELAY_MS);
                } else {
                    run.profileRequest = false;
                    // 某些部门成员只有基础信息可见，单人资料拒绝不能截断后面的成员。
                    run.consecutiveProfileErrors++;
                    handler.postDelayed(new Runnable() {
                        @Override public void run() { run.startProfiles(); }
                    }, run.consecutiveProfileErrors % 20 == 0 ? 5000L : PROFILE_DELAY_MS);
                }
            }
        };
        final Runnable timeout = new Runnable() {
            @Override public void run() { if (gate.claim()) failure.run(); }
        };
        final Object callback = proxy(loader.loadClass(CALLBACK), new InvocationHandler() {
            @Override public Object invoke(Object proxy, Method method, final Object[] args) {
                String name = method.getName();
                if (!"onSuccess".equals(name) && !"onError".equals(name)) return defaultValue(method.getReturnType());
                if (!gate.claim()) return defaultValue(method.getReturnType());
                handler.removeCallbacks(timeout);
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (!current(run.id)) return;
                        if (!"onSuccess".equals(name) || args == null || args.length == 0
                                || !responseClass.isInstance(args[0])) {
                            if (args != null && args.length > 0) {
                                try {
                                    Object code = args[0].getClass().getMethod("getErrorCode").invoke(args[0]);
                                    if (code instanceof Number) run.lastErrorCode = (Number) code;
                                } catch (Exception ignored) { }
                            }
                            failure.run(); return;
                        }
                        try { responseHandler.onResponse(args[0]); }
                        catch (Throwable ignored) { failure.run(); }
                    }
                });
                return defaultValue(method.getReturnType());
            }
        });
        final Object parser = proxy(loader.loadClass(PARSER), new InvocationHandler() {
            @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                if (!"parse".equals(method.getName()) || args == null || args.length != 1
                        || !(args[0] instanceof byte[])) return defaultValue(method.getReturnType());
                Object adapter = responseClass.getField("ADAPTER").get(null);
                return adapter.getClass().getMethod("decode", byte[].class).invoke(adapter, args[0]);
            }
        });
        Method sender = findSenderMethod(loader.loadClass(SENDER));
        sender.setAccessible(true);
        handler.postDelayed(timeout, REQUEST_TIMEOUT_MS);
        try {
            if (!current(run.id)) { gate.claim(); handler.removeCallbacks(timeout); return; }
            sender.invoke(null, new Object[] {command, requestBuilder, callback, parser});
        } catch (Throwable error) {
            handler.removeCallbacks(timeout);
            if (gate.claim()) handler.post(failure);
        }
    }

    private static Method findSenderMethod(Class<?> senderClass) throws NoSuchMethodException {
        Method hit = null;
        for (Method method : senderClass.getDeclaredMethods()) {
            if (!"asynSendRequestNonWrap".equals(method.getName()) || !Modifier.isStatic(method.getModifiers())) continue;
            Class<?>[] p = method.getParameterTypes();
            if (p.length == 4 && p[0].getName().endsWith(".Command")
                    && p[1].getName().equals("com.squareup.wire.Message$Builder")
                    && p[2].getName().equals(CALLBACK) && p[3].getName().equals(PARSER)) {
                if (hit != null) throw new NoSuchMethodException("Ambiguous SDK sender");
                hit = method;
            }
        }
        if (hit == null) throw new NoSuchMethodException("SDK sender unavailable");
        return hit;
    }

    private static Object proxy(Class<?> iface, InvocationHandler handler) {
        return Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface}, new InvocationHandler() {
            @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                if (method.getDeclaringClass() == Object.class) {
                    if ("equals".equals(method.getName())) return args != null && args.length == 1 && proxy == args[0];
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("toString".equals(method.getName())) return "OrganizationApiCallback";
                }
                return handler.invoke(proxy, method, args);
            }
        });
    }

    private static void setEnum(Object builder, String method, String enumClass, String value) throws Exception {
        Class<?> type = hostLoader.loadClass(enumClass);
        set(builder, method, OrganizationApiCompat.constant(type, value));
    }

    private static void setEnumIfPresent(Object builder, String method, String enumClass, String value) {
        try { setEnum(builder, method, enumClass, value); } catch (Throwable ignored) { }
    }

    private static void setIfPresent(Object builder, String method, Object value) {
        try { set(builder, method, value); } catch (Throwable ignored) { }
    }

    private static void set(Object builder, String methodName, Object value) throws Exception {
        OrganizationApiCompat.setter(builder.getClass(), methodName, value).invoke(builder, value);
    }

    private static String readSnapshot(File file) throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            int size;
            while ((size = input.read(buffer)) >= 0) {
                if (bytes.size() + size > 32 * 1024 * 1024) throw new java.io.IOException("Archive size limit");
                bytes.write(buffer, 0, size);
            }
        }
        return new String(bytes.toByteArray(), "UTF-8");
    }

    private static Object field(Object object, String name) {
        if (object == null) return null;
        Class<?> type = object.getClass();
        while (type != null) {
            try {
                Field f = type.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(object);
            } catch (NoSuchFieldException ignored) { type = type.getSuperclass(); }
            catch (Throwable ignored) { return null; }
        }
        return null;
    }

    private static List<?> list(Object o) { return o instanceof List ? (List<?>) o : java.util.Collections.emptyList(); }
    private static String string(Object o) { return o == null ? "" : String.valueOf(o); }
    private static long longValue(Object o) {
        if (o instanceof Number) return ((Number) o).longValue();
        try { return Long.parseLong(string(o)); } catch (Throwable ignored) { return 0; }
    }
    private static boolean bool(Object o) {
        if (o instanceof Boolean) return ((Boolean) o).booleanValue();
        if (o instanceof Number) return ((Number) o).intValue() != 0;
        return Boolean.parseBoolean(string(o));
    }
    private static void putString(JSONObject row, String key, Object value) throws Exception {
        String text = string(value).trim();
        if (!text.isEmpty()) row.put(key, text);
    }
    private static boolean containsPath(String list, String path) {
        for (String item : list.split("\\s*;\\s*")) if (item.equals(path)) return true;
        return false;
    }
    private static String profileKey(String key) {
        if (ProfileBulk.SEC_DEPT.equals(key)) return "department";
        if (ProfileBulk.SEC_JOBNO.equals(key)) return "employee_id";
        if (ProfileBulk.SEC_TITLE.equals(key)) return "position";
        if (ProfileBulk.SEC_LEADER.equals(key)) return "leader";
        return "";
    }
    private static boolean validDepartmentId(String id) { return "0".equals(id) || OrganizationApiCompat.validId(id); }
    private static boolean isBot(Object chatter) {
        String type = string(field(chatter, "type"));
        return "BOT".equals(type) || "2".equals(type);
    }
    private static boolean reusableProfile(JSONObject cached, JSONObject current, long now) {
        if (cached == null) return false;
        long at = cached.optLong("profile_verified_at");
        if (at <= 0 || now < at || now - at >= PROFILE_CACHE_MS) return false;
        long latest = current.optLong("update_time"), previous = cached.optLong("profile_update_time");
        if (latest > 0 && previous <= 0) return false;
        return epochMillis(latest) <= epochMillis(previous);
    }
    private static boolean skipSmsProfile(String command, Number error) {
        return "GET_USER_PROFILE_V2".equals(command) && error != null && error.longValue() == 100055L;
    }
    private static long epochMillis(long time) { return time > 0 && time < 100000000000L ? time * 1000 : time; }
    private static void addUnique(JSONArray values, String value) {
        for (int i = 0; i < values.length(); i++) if (value.equals(values.optString(i))) return;
        values.put(value);
    }
    private static ArrayList<String> keys(JSONObject value) {
        ArrayList<String> result = new ArrayList<String>();
        java.util.Iterator<String> it = value.keys();
        while (it.hasNext()) result.add(it.next());
        return result;
    }
    private static boolean meaningfulField(String value) {
        String text = value.trim();
        return !text.isEmpty() && !"null".equals(text) && !"{}".equals(text) && !"[]".equals(text) && !"\"\"".equals(text);
    }
    private static void atomicJson(File file, JSONObject value, int maxBytes) throws Exception {
        byte[] bytes = value.toString().getBytes("UTF-8");
        if (bytes.length > maxBytes) throw new java.io.IOException("Organization file size limit");
        File temp = new File(file.getPath() + ".tmp");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(temp)) { out.write(bytes); out.getFD().sync(); }
        if (!temp.renameTo(file)) throw new java.io.IOException("Organization file rename failed");
    }
    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return Integer.valueOf(0);
        if (type == long.class) return Long.valueOf(0);
        return null;
    }
    static String readAccount(ClassLoader loader) {
        try {
            Class<?> apiType = loader.loadClass("com.ss.android.lark.passport_api.IPassportApi");
            Object api = loader.loadClass("com.ss.android.lark.utils.ApiUtils")
                    .getMethod("getApi", Class.class).invoke(null, apiType);
            Object value = apiType.getMethod("getUserId").invoke(api);
            String uid = value instanceof String ? (String) value : "";
            return OrganizationApiCompat.validId(uid) ? uid : "";
        } catch (Throwable ignored) { return ""; }
    }

    private static boolean current(long id) {
        Run run = activeRun;
        if (id != generation || run == null || run.id != id || run.finished) return false;
        if (!Config.resign || !com.chekayo.feishuantirecall.ArchiveRuntime.isCurrent(run.scope)) {
            run.finished = true;
            activeRun = null;
            android.util.Log.i(TAG, "组织采集已停止：开关或账号变化");
            return false;
        }
        return true;
    }
    private static void fail(long id, String stage, Throwable error) {
        if (id != generation) return;
        String msg = stage + "失败: " + error.getClass().getSimpleName();
        android.util.Log.w(TAG, msg);
        com.chekayo.feishuantirecall.Diag.w("组织采集: " + msg);
        if (activeRun != null && activeRun.id == id) { activeRun.errors++; activeRun.finish(); }
    }
}
