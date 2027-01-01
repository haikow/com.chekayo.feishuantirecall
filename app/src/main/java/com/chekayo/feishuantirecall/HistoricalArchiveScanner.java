package com.chekayo.feishuantirecall;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 多账号与历史存档只读聚合扫描器：
 * 1) 汇总本机所有 archive_v2 账号/企业目录、旧版 accounts/<uid>/resign_tracker、全局 resign_tracker
 *    以及模块侧同步的宿主历史快照（history_snapshot），恢复 1.8.14 默认可查看全部过往账号离职名单的能力；
 * 2) 纯只读聚合，绝不向当前登录 ArchiveScope 回写跨企业数据，也不触发 EmploymentEvents 新离职提醒；
 * 3) 同时支持按「全部账号（含过往存档）」「仅当前账号」「指定历史账号 / 历史企业」自由切换查看范围。
 */
public final class HistoricalArchiveScanner {
    public static final String SCOPE_ALL = "all";
    public static final String SCOPE_CURRENT = "current";
    public static final String SCOPE_OTHER_TENANTS = "other_tenants";
    public static final String PREFIX_V2 = "v2:";
    public static final String PREFIX_TENANT = "tenant:";

    public static final String SNAPSHOT_DIR_NAME = "history_snapshot";
    public static final String SNAPSHOT_PROFILES = "history_profiles.json";
    public static final String SNAPSHOT_RESIGNED = "history_resigned.json";

    private static final int MAX_FILE_BYTES = 16 * 1024 * 1024;
    private static final String INTERNAL_TENANT_FALLBACK = "_fk_tenant_fallback";

    private static final String[] PROFILE_TEXT_FIELDS = {
            "name", "en_us_name", "alias", "another_name", "department",
            "position", "employee_id", "leader", "leader_id", "email",
            "phone", "nickname", "company", "city", "station"
    };

    private static final String[] RESIGNED_TEXT_FIELDS = {
            "name", "en_us_name", "tenant_id", "company", "department",
            "position", "employee_id", "leader", "leader_id", "email", "phone",
            "city", "station"
    };

    public static final class ScopeOption {
        public final String id;
        public final String title;
        public final String shortLabel;
        public final int resignedCount;
        public final int profileCount;

        ScopeOption(String id, String title, String shortLabel, int resignedCount, int profileCount) {
            this.id = id;
            this.title = title;
            this.shortLabel = shortLabel;
            this.resignedCount = resignedCount;
            this.profileCount = profileCount;
        }
    }

    public static final class ScopedData {
        public final String scopeId;
        public final String title;
        public final String shortLabel;
        public final String revision;
        public final JSONObject profiles;
        public final JSONObject resigned;
        public final int rosterCount;
        public final int totalResignedCount;
        public final int currentResignedCount;
        public final int totalProfileCount;
        public final int currentProfileCount;
        public final List<ScopeOption> options;
        final Map<String, JSONObject> departmentsByTenant;

        ScopedData(String scopeId, String title, String shortLabel, String revision,
                   JSONObject profiles, JSONObject resigned, int rosterCount,
                   int totalResignedCount, int currentResignedCount,
                   int totalProfileCount, int currentProfileCount,
                   List<ScopeOption> options, Map<String, JSONObject> departmentsByTenant) {
            this.scopeId = scopeId;
            this.title = title;
            this.shortLabel = shortLabel;
            this.revision = revision;
            this.profiles = profiles;
            this.resigned = resigned;
            this.rosterCount = rosterCount;
            this.totalResignedCount = totalResignedCount;
            this.currentResignedCount = currentResignedCount;
            this.totalProfileCount = totalProfileCount;
            this.currentProfileCount = currentProfileCount;
            this.options = options;
            this.departmentsByTenant = departmentsByTenant;
        }
    }

    public static final class HostExport {
        public final byte[] profilesBytes;
        public final byte[] resignedBytes;

        HostExport(byte[] profilesBytes, byte[] resignedBytes) {
            this.profilesBytes = profilesBytes;
            this.resignedBytes = resignedBytes;
        }
    }

    private static final class V2Bucket {
        final String source;
        final String account;
        final String tenant;
        final File dir;
        JSONObject profiles;
        JSONObject resigned;
        JSONObject departments;
        long organizationCapturedAt;
        int rosterCount = -1;

        V2Bucket(String source, String account, String tenant, File dir) {
            this.source = source;
            this.account = account;
            this.tenant = tenant;
            this.dir = dir;
        }

        String key() { return source + ":" + account + ":" + tenant; }

        boolean matches(ArchiveScope scope) {
            return scope != null
                    && source.equals(scope.source)
                    && account.equals(scope.account)
                    && tenant.equals(scope.tenant);
        }
    }

    private static final class CachedSnapshot {
        final String cacheKey;
        final JSONObject allProfiles;
        final JSONObject allResigned;
        final JSONObject currentProfiles;
        final JSONObject currentResigned;
        final int currentRosterCount;
        final Map<String, V2Bucket> v2Buckets;
        final Map<String, String> tenantCompanies;
        final Set<String> dedicatedTenants;
        final List<ScopeOption> options;

        CachedSnapshot(String cacheKey,
                       JSONObject allProfiles, JSONObject allResigned,
                       JSONObject currentProfiles, JSONObject currentResigned,
                       int currentRosterCount,
                       Map<String, V2Bucket> v2Buckets,
                       Map<String, String> tenantCompanies,
                       Set<String> dedicatedTenants,
                       List<ScopeOption> options) {
            this.cacheKey = cacheKey;
            this.allProfiles = allProfiles;
            this.allResigned = allResigned;
            this.currentProfiles = currentProfiles;
            this.currentResigned = currentResigned;
            this.currentRosterCount = currentRosterCount;
            this.v2Buckets = v2Buckets;
            this.tenantCompanies = tenantCompanies;
            this.dedicatedTenants = dedicatedTenants;
            this.options = options;
        }
    }

    private static volatile CachedSnapshot sCache;
    private static String compactedFingerprint;

    private HistoricalArchiveScanner() { }

    public static boolean isSnapshotFileName(String name) {
        return SNAPSHOT_PROFILES.equals(name) || SNAPSHOT_RESIGNED.equals(name);
    }

    public static String formatCountSubtitle(int total, int currentCount) {
        if (total < 0) return "读取失败，请刷新重试";
        if (currentCount >= 0 && currentCount < total) {
            return total + " 人（当前账号 " + currentCount + " 人）";
        }
        return total + " 人";
    }

    /** 解析可打开飞书个人资料卡的合法数字 UID（兼容直接数字键与 name: 兜底条目内的 id 字段）。 */
    public static String resolveProfileCardUid(String uid, JSONObject pr, JSONObject resignedEntry) {
        if (uid != null && ProfileBulk.isValidNumericUid(uid.trim())) return uid.trim();
        if (pr != null) {
            String fromPr = pr.optString("id", "").trim();
            if (ProfileBulk.isValidNumericUid(fromPr)) return fromPr;
        }
        if (resignedEntry != null) {
            String fromRes = resignedEntry.optString("id", "").trim();
            if (ProfileBulk.isValidNumericUid(fromRes)) return fromRes;
        }
        return "";
    }

    public static File hostSnapshotDir(File filesDir, String source) {
        return new File(filesDir, "archive_v2/" + source + "/" + SNAPSHOT_DIR_NAME);
    }

    public static File resolveFilesDir(Context ctx) {
        if (ctx != null && ctx.getFilesDir() != null) return ctx.getFilesDir();
        Context syncCtx = Config.appContextForSync();
        if (syncCtx != null && syncCtx.getFilesDir() != null) return syncCtx.getFilesDir();
        if (Config.cfgFile != null && Config.cfgFile.getParentFile() != null) {
            return Config.cfgFile.getParentFile();
        }
        return ProfilePaths.filesDir(DataViews.PKG);
    }

    /** 计算所有可见存档文件的轻量指纹（仅 stat 元数据，0 字节读取）。 */
    public static String fingerprint(File filesDir, ArchiveScope currentScope) {
        return collectFingerprint(filesDir, true)
                + "|cur=" + (currentScope == null ? "none" : currentScope.key());
    }

    /** 宿主侧原始存档指纹（排除 history_snapshot，供 ArchiveSync 判断是否需要重新推送历史快照）。 */
    public static String hostRawFingerprint(File filesDir) {
        return collectFingerprint(filesDir, false);
    }

    public static HostExport exportForHostSync(File filesDir, ArchiveScope currentScope) throws Exception {
        CachedSnapshot snap = buildSnapshot(filesDir, currentScope, false);
        byte[] pBytes = snap.allProfiles.toString().getBytes("UTF-8");
        byte[] rBytes = snap.allResigned.toString().getBytes("UTF-8");
        return new HostExport(pBytes, rBytes);
    }

    public static ScopedData load(Context ctx, String requestedScopeId) throws Exception {
        File filesDir = resolveFilesDir(ctx);
        compactStoredArchives(filesDir);
        ArchiveScope currentScope = ArchiveRuntime.current(ctx != null ? ctx : Config.appContextForSync());
        return load(filesDir, currentScope, requestedScopeId);
    }

    public static ScopedData load(File filesDir, ArchiveScope currentScope, String requestedScopeId) throws Exception {
        CachedSnapshot snap = getOrBuildSnapshot(filesDir, currentScope);
        String scopeId = normalizeRequestedScope(requestedScopeId, snap);
        ScopeOption matched = findOption(snap.options, scopeId);
        if (matched == null) {
            scopeId = SCOPE_ALL;
            matched = snap.options.get(0);
        }

        JSONObject profiles;
        JSONObject resigned;
        int rosterCount = -1;
        V2Bucket selectedBucket = null;

        if (SCOPE_ALL.equals(scopeId)) {
            profiles = snap.allProfiles;
            resigned = snap.allResigned;
        } else if (SCOPE_CURRENT.equals(scopeId)) {
            profiles = snap.currentProfiles;
            resigned = snap.currentResigned;
            rosterCount = snap.currentRosterCount;
            if (currentScope != null) selectedBucket = snap.v2Buckets.get(currentScope.key());
        } else if (scopeId.startsWith(PREFIX_V2)) {
            String v2Key = scopeId.substring(PREFIX_V2.length());
            V2Bucket bucket = snap.v2Buckets.get(v2Key);
            if (bucket != null) {
                selectedBucket = bucket;
                profiles = bucket.profiles;
                resigned = bucket.resigned;
                rosterCount = bucket.rosterCount;
            } else {
                profiles = new JSONObject();
                resigned = new JSONObject();
            }
        } else if (scopeId.startsWith(PREFIX_TENANT)) {
            String targetTenant = scopeId.substring(PREFIX_TENANT.length());
            profiles = filterByTenant(snap.allProfiles, targetTenant, snap.dedicatedTenants, false);
            resigned = filterByTenant(snap.allResigned, targetTenant, snap.dedicatedTenants, false);
        } else if (SCOPE_OTHER_TENANTS.equals(scopeId)) {
            profiles = filterByTenant(snap.allProfiles, "", snap.dedicatedTenants, true);
            resigned = filterByTenant(snap.allResigned, "", snap.dedicatedTenants, true);
        } else {
            profiles = snap.allProfiles;
            resigned = snap.allResigned;
        }

        return new ScopedData(
                scopeId,
                matched.title,
                matched.shortLabel,
                snap.cacheKey + "|view=" + scopeId,
                profiles,
                resigned,
                rosterCount,
                snap.allResigned.length(),
                currentScope == null ? -1 : snap.currentResigned.length(),
                countValidProfiles(snap.allProfiles),
                currentScope == null ? -1 : countValidProfiles(snap.currentProfiles),
                snap.options,
                departmentsByTenant(snap.v2Buckets.values(), selectedBucket)
        );
    }

    private static Map<String, JSONObject> departmentsByTenant(Iterable<V2Bucket> buckets, V2Bucket selected) {
        Map<String, V2Bucket> newest = new LinkedHashMap<String, V2Bucket>();
        for (V2Bucket bucket : buckets) {
            if (bucket.departments == null || bucket.departments.length() == 0) continue;
            V2Bucket previous = newest.get(bucket.tenant);
            if (previous == null || bucket.organizationCapturedAt > previous.organizationCapturedAt) {
                newest.put(bucket.tenant, bucket);
            }
        }
        if (selected != null && selected.departments != null && selected.departments.length() > 0) {
            newest.put(selected.tenant, selected);
        }
        Map<String, JSONObject> result = new LinkedHashMap<String, JSONObject>();
        for (V2Bucket bucket : newest.values()) result.put(bucket.tenant, bucket.departments);
        return result;
    }

    private static CachedSnapshot getOrBuildSnapshot(File filesDir, ArchiveScope currentScope) throws Exception {
        String key = fingerprint(filesDir, currentScope);
        CachedSnapshot hit = sCache;
        if (hit != null && key.equals(hit.cacheKey)) return hit;
        CachedSnapshot built = buildSnapshot(filesDir, currentScope, true);
        sCache = built;
        return built;
    }

    private static CachedSnapshot buildSnapshot(File filesDir, ArchiveScope currentScope,
                                                boolean includeHostSnapshots) throws Exception {
        String cacheKey = (includeHostSnapshots ? fingerprint(filesDir, currentScope) : hostRawFingerprint(filesDir));
        JSONObject allProfiles = new JSONObject();
        JSONObject rawResigned = new JSONObject();
        long now = System.currentTimeMillis();

        // 1) 模块侧接收到的宿主历史快照（最先合入，若同目录存在更新的本地文件可继续覆盖补齐）
        if (includeHostSnapshots && filesDir != null) {
            for (File snapDir : listHostSnapshotDirs(filesDir)) {
                mergeArchiveDirectory(snapDir, "", allProfiles, rawResigned, SNAPSHOT_PROFILES, SNAPSHOT_RESIGNED);
            }
        }

        // 2) Pre-1.8.2 全局旧目录 files/resign_tracker/
        if (filesDir != null) {
            File globalLegacy = new File(filesDir, "resign_tracker");
            scanLegacyTrackerDir(globalLegacy, allProfiles, rawResigned);
        }

        // 3) 1.8.2 ~ 1.8.14 账号隔离目录 files/accounts/*/resign_tracker/（本账号专属旧目录排在后面）
        if (filesDir != null) {
            Set<String> ownDirs = currentScope != null
                    ? LegacyArchiveMigration.ownAccountDirNames(currentScope.account)
                    : Collections.<String>emptySet();
            List<File> otherLegacyDirs = new ArrayList<File>();
            List<File> ownLegacyDirs = new ArrayList<File>();
            for (File accDir : listLegacyAccountDirs(filesDir)) {
                File tracker = new File(accDir, "resign_tracker");
                if (ownDirs.contains(accDir.getName())) ownLegacyDirs.add(tracker);
                else otherLegacyDirs.add(tracker);
            }
            for (File tracker : otherLegacyDirs) scanLegacyTrackerDir(tracker, allProfiles, rawResigned);
            for (File tracker : ownLegacyDirs) scanLegacyTrackerDir(tracker, allProfiles, rawResigned);
        }

        // 4) 1.8.15+ archive_v2/<source>/accounts/<account>/tenants/<tenant>/（当前活跃范围排在最后）
        Map<String, V2Bucket> v2Buckets = new LinkedHashMap<String, V2Bucket>();
        List<V2Bucket> discoveredV2 = listV2Buckets(filesDir);
        V2Bucket currentV2 = null;
        for (V2Bucket b : discoveredV2) {
            loadSingleV2Bucket(b, now);
            v2Buckets.put(b.key(), b);
            if (b.matches(currentScope)) {
                currentV2 = b;
            } else {
                mergeProfilesObject(b.profiles, allProfiles);
                mergeResignedObject(b.resigned, rawResigned);
            }
        }
        if (currentV2 != null) {
            mergeProfilesObject(currentV2.profiles, allProfiles);
            mergeResignedObject(currentV2.resigned, rawResigned);
        }

        // 剥离内部合并辅助标记
        stripInternalFlags(allProfiles);

        // 5) 互相补齐离职名单与成员档案的资料明细及企业名称
        JSONObject allResigned = combineAndEnrichAll(rawResigned, allProfiles, now);
        hideUnconfirmedProfiles(allProfiles, allResigned);
        Map<String, String> tenantCompanies = inferTenantCompanies(allProfiles);
        backfillCompany(allProfiles, tenantCompanies);
        backfillCompany(allResigned, tenantCompanies);
        for (V2Bucket b : v2Buckets.values()) {
            hideUnconfirmedProfiles(b.profiles, b.resigned);
            backfillCompany(b.profiles, tenantCompanies);
            backfillCompany(b.resigned, tenantCompanies);
        }

        // 当前活跃范围数据（严格隔离，绝不混入其他桶）
        JSONObject currentProfiles;
        JSONObject currentResigned;
        int currentRosterCount = -1;
        if (currentScope != null) {
            if (currentV2 != null) {
                currentProfiles = currentV2.profiles;
                currentResigned = currentV2.resigned;
                currentRosterCount = currentV2.rosterCount;
            } else {
                File curDir = currentScope.directory(filesDir);
                V2Bucket temp = new V2Bucket(currentScope.source, currentScope.account, currentScope.tenant, curDir);
                loadSingleV2Bucket(temp, now);
                hideUnconfirmedProfiles(temp.profiles, temp.resigned);
                backfillCompany(temp.profiles, tenantCompanies);
                backfillCompany(temp.resigned, tenantCompanies);
                currentProfiles = temp.profiles;
                currentResigned = temp.resigned;
                currentRosterCount = temp.rosterCount;
            }
        } else {
            currentProfiles = new JSONObject();
            currentResigned = new JSONObject();
        }

        // 6) 构建范围切换选项
        Set<String> dedicatedTenants = new LinkedHashSet<String>();
        List<ScopeOption> options = buildScopeOptions(
                currentScope, allProfiles, allResigned,
                currentProfiles, currentResigned,
                v2Buckets, tenantCompanies, dedicatedTenants);

        return new CachedSnapshot(
                cacheKey, allProfiles, allResigned,
                currentProfiles, currentResigned, currentRosterCount,
                v2Buckets, tenantCompanies, dedicatedTenants, options);
    }

    private static void loadSingleV2Bucket(V2Bucket b, long now) {
        File tf = new File(b.dir, "organization_tree.json");
        JSONObject p = readJsonObjectSafe(new File(b.dir, "profiles.json"));
        JSONObject rRaw = readJsonObjectSafe(new File(b.dir, "resigned_all.json"));
        Set<String> excluded = excludedArchiveKeys(b.tenant, p);
        pruneArchive(p, b.tenant, excluded);
        pruneArchive(rRaw, b.tenant, excluded);
        ProfileBulk.pruneCorruptedEntries(p);
        normalizeProfileKeys(p);
        JSONObject rCombined;
        try {
            rCombined = ResignedArchive.combine(rRaw, p, now);
        } catch (Throwable ignored) {
            rCombined = rRaw;
        }
        pruneResigned(rCombined, p);
        b.profiles = p;
        b.resigned = rCombined;
        if (tf.isFile()) {
            JSONObject tree = readJsonObjectSafe(tf);
            b.rosterCount = tree.optInt("member_count", -1);
            b.departments = tree.optJSONObject("departments");
            b.organizationCapturedAt = tree.optLong("captured_at", 0);
        }
    }

    private static void scanLegacyTrackerDir(File dir, JSONObject allProfiles, JSONObject rawResigned) {
        mergeArchiveDirectory(dir, "", allProfiles, rawResigned,
                "profiles.json", "resigned_all.json", "resigned_latest.json");
    }

    private static void hideUnconfirmedProfiles(JSONObject profiles, JSONObject resigned) {
        for (String key : sortedKeys(profiles)) {
            if (!resigned.has(key) && !ProfileBulk.hasColleagueEvidence(profiles.optJSONObject(key))) {
                profiles.remove(key);
            }
        }
    }

    private static void mergeArchiveDirectory(File dir, String tenant, JSONObject profiles,
                                              JSONObject resigned, String... names) {
        Object[] archives = readArchiveDirectory(dir, names);
        Set<String> excluded = excludedArchiveKeys(tenant, archives[0]);
        for (int i = 0; i < archives.length; i++) {
            Object archive = archives[i];
            if (archive == null) continue;
            pruneArchive(archive, tenant, excluded);
            if (archive instanceof JSONObject) {
                if (i == 0) mergeProfilesObject((JSONObject) archive, profiles);
                else mergeResignedObject((JSONObject) archive, resigned);
                continue;
            }
            JSONArray rows = (JSONArray) archive;
            for (int j = 0; j < rows.length(); j++) {
                JSONObject row = rows.optJSONObject(j);
                String key = archiveRowKey("", row);
                if (i == 0 && !key.isEmpty()) mergeSingleProfile(profiles, key, row);
                else if (i != 0 && ProfileBulk.isValidNumericUid(key)) mergeSingleResigned(resigned, key, row);
            }
        }
    }

    /** 在读取界面或宿主启动时回收旧档案空间，聚合读取本身仍可单独执行。 */
    static void compactStoredArchives(File filesDir) {
        if (filesDir == null) return;
        synchronized (Config.PROFILES_LOCK) {
            synchronized (ArchiveScopeStore.class) {
                String fingerprint = collectFingerprint(filesDir, true);
                if (fingerprint.equals(compactedFingerprint)) return;
                boolean complete = compactArchiveDirectory(new File(filesDir, "resign_tracker"), "",
                        "profiles.json", "resigned_all.json", "resigned_latest.json");
                for (File account : listLegacyAccountDirs(filesDir)) {
                    complete &= compactArchiveDirectory(new File(account, "resign_tracker"), "",
                            "profiles.json", "resigned_all.json", "resigned_latest.json");
                }
                for (V2Bucket bucket : listV2Buckets(filesDir)) {
                    complete &= compactArchiveDirectory(bucket.dir, bucket.tenant, "profiles.json", "resigned_all.json");
                }
                for (File snapshot : listHostSnapshotDirs(filesDir)) {
                    complete &= compactArchiveDirectory(snapshot, "", SNAPSHOT_PROFILES, SNAPSHOT_RESIGNED);
                }
                if (complete) compactedFingerprint = collectFingerprint(filesDir, true);
            }
        }
    }

    private static boolean compactArchiveDirectory(File dir, String tenant, String... names) {
        Object[] archives = readArchiveDirectory(dir, names);
        Set<String> excluded = excludedArchiveKeys(tenant, archives[0]);
        try {
            // 先清理离职记录，再移除档案中的分类依据。中途失败时重试仍可识别同一成员。
            for (int i = archives.length - 1; i >= 0; i--) {
                File file = new File(dir, names[i]);
                if (archives[i] == null && file.isFile() && file.length() > 0) return false;
            }
            for (int i = archives.length - 1; i >= 0; i--) {
                Object archive = archives[i];
                if (archive != null && pruneArchive(archive, tenant, excluded)) {
                    ArchiveScopeStore.write(new File(dir, names[i]), archive.toString());
                }
            }
            return true;
        } catch (Exception error) {
            Diag.once("历史档案清理写入失败，将在下次读取时重试");
            return false;
        }
    }

    private static Object[] readArchiveDirectory(File dir, String[] names) {
        Object[] archives = new Object[names.length];
        for (int i = 0; i < names.length; i++) {
            String text = readFileTextSafe(new File(dir, names[i]));
            try {
                if (text.startsWith("{")) archives[i] = new JSONObject(text);
                else if (text.startsWith("[")) archives[i] = new JSONArray(text);
            } catch (org.json.JSONException ignored) { }
        }
        return archives;
    }

    private static Set<String> excludedArchiveKeys(String tenant, Object profiles) {
        Set<String> excluded = new LinkedHashSet<String>();
        if (profiles instanceof JSONObject) {
            JSONObject rows = (JSONObject) profiles;
            Iterator<String> keys = rows.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject row = rows.optJSONObject(key);
                if (ProfileBulk.isExcludedFromArchive(row, tenant)) excluded.add(archiveRowKey(key, row));
            }
        } else if (profiles instanceof JSONArray) {
            JSONArray rows = (JSONArray) profiles;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (ProfileBulk.isExcludedFromArchive(row, tenant)) excluded.add(archiveRowKey("", row));
            }
        }
        excluded.remove("");
        return excluded;
    }

    private static boolean pruneArchive(Object archive, String tenant, Set<String> excluded) {
        if (archive instanceof JSONObject) {
            JSONObject rows = (JSONObject) archive;
            List<String> remove = new ArrayList<String>();
            Iterator<String> keys = rows.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject row = rows.optJSONObject(key);
                if (ProfileBulk.isExcludedFromArchive(row, tenant)
                        || (!excluded.isEmpty() && excluded.contains(archiveRowKey(key, row)))) {
                    remove.add(key);
                }
            }
            for (String key : remove) rows.remove(key);
            return !remove.isEmpty();
        }
        JSONArray rows = (JSONArray) archive;
        int originalLength = rows.length();
        for (int i = originalLength - 1; i >= 0; i--) {
            JSONObject row = rows.optJSONObject(i);
            if (ProfileBulk.isExcludedFromArchive(row, tenant)
                    || (!excluded.isEmpty() && excluded.contains(archiveRowKey("", row)))) rows.remove(i);
        }
        return originalLength != rows.length();
    }

    private static String archiveRowKey(String rawKey, JSONObject row) {
        String key = canonicalProfileKey(rawKey);
        if (row == null || ProfileBulk.isValidNumericUid(key)) return key;
        String uid = canonicalProfileKey(row.optString("id", row.optString("chatter_id", "")));
        return ProfileBulk.isValidNumericUid(uid) || key.isEmpty() ? uid : key;
    }

    private static void normalizeProfileKeys(JSONObject profiles) {
        for (String rawKey : sortedKeys(profiles)) {
            JSONObject row = profiles.optJSONObject(rawKey);
            String key = archiveRowKey(rawKey, row);
            if (row == null || key.isEmpty() || key.equals(rawKey)) continue;
            try {
                if (profiles.has(key)) mergeSingleProfile(profiles, key, row);
                else profiles.put(key, row);
                profiles.remove(rawKey);
            } catch (org.json.JSONException ignored) { }
        }
        stripInternalFlags(profiles);
    }

    private static void mergeProfilesObject(JSONObject source, JSONObject target) {
        if (source == null) return;
        Iterator<String> it = source.keys();
        while (it.hasNext()) {
            String rawKey = it.next();
            JSONObject row = source.optJSONObject(rawKey);
            if (row == null) continue;
            String key = archiveRowKey(rawKey, row);
            if (key.isEmpty()) continue;
            mergeSingleProfile(target, key, row);
        }
    }

    private static void mergeSingleProfile(JSONObject target, String key, JSONObject incoming) {
        try {
            JSONObject rec = target.optJSONObject(key);
            boolean incomingFallbackTenant = isUnverifiedLegacyTenantImport(incoming);
            if (rec == null) {
                rec = new JSONObject();
                if (ProfileBulk.isValidNumericUid(key)) rec.put("id", key);
                String t = normalizeTenant(incoming.optString("tenant_id", ""));
                if (!t.isEmpty()) {
                    rec.put("tenant_id", t);
                    rec.put(INTERNAL_TENANT_FALLBACK, incomingFallbackTenant);
                }
                copyProfileFieldsInto(rec, incoming, true);
                target.put(key, rec);
                return;
            }

            long oldTs = effectiveProfileTimeMs(rec);
            long newTs = effectiveProfileTimeMs(incoming);
            boolean newer = newTs >= oldTs;

            // tenant_id：真实采集/SDK 核验过的企业 ID 优先于 migrateScope 对无租户旧记录赋予的兜底企业 ID
            String incomingTenant = normalizeTenant(incoming.optString("tenant_id", ""));
            if (!incomingTenant.isEmpty()) {
                String existingTenant = normalizeTenant(rec.optString("tenant_id", ""));
                boolean existingFallback = rec.optBoolean(INTERNAL_TENANT_FALLBACK, false);
                if (existingTenant.isEmpty()
                        || (existingFallback && !incomingFallbackTenant)
                        || (existingFallback == incomingFallbackTenant && newer)) {
                    rec.put("tenant_id", incomingTenant);
                    rec.put(INTERNAL_TENANT_FALLBACK, incomingFallbackTenant);
                }
            }

            copyProfileFieldsInto(rec, incoming, newer);
        } catch (Throwable ignored) { }
    }

    private static void copyProfileFieldsInto(JSONObject rec, JSONObject incoming, boolean preferIncoming) throws Exception {
        for (String field : PROFILE_TEXT_FIELDS) {
            String val = incoming.optString(field, "").trim();
            if (val.isEmpty() || "null".equalsIgnoreCase(val) || !ProfileBulk.isPrintableText(val)) continue;
            if ("company".equals(field) && !ProfileBulk.isValidCompany(val)) continue;
            String cur = rec.optString(field, "");
            if (cur.isEmpty() || preferIncoming) {
                rec.put(field, val);
            }
        }
        for (String arrKey : new String[] {"department_ids", "department_paths"}) {
            JSONArray arr = incoming.optJSONArray(arrKey);
            if (arr != null && arr.length() > 0 && (!rec.has(arrKey) || preferIncoming)) {
                rec.put(arrKey, new JSONArray(arr.toString()));
            }
        }
        int ct = ProfileBulk.parseChatterType(incoming.optString("chatter_type", ""));
        if (ct > 0 && (rec.optInt("chatter_type", 0) <= 0 || preferIncoming)) {
            rec.put("chatter_type", ct);
        }
        // 若曾是任一已登录企业的内部同事，全量视图保留 is_home=true
        if (incoming.has("is_home")) {
            if (incoming.optBoolean("is_home", false)) rec.put("is_home", true);
            else if (!rec.has("is_home")) rec.put("is_home", false);
        }
        if (incoming.has("is_registered") && (!rec.has("is_registered") || preferIncoming)) {
            rec.put("is_registered", incoming.optBoolean("is_registered"));
        }
        if (incoming.optBoolean("legacy_was_resigned", false)) {
            rec.put("legacy_was_resigned", true);
        }
        long incomingUpdateMs = normalizeEpochMs(optLongFlexible(incoming, "update_time"));
        long existingUpdateMs = normalizeEpochMs(optLongFlexible(rec, "update_time"));
        boolean newerStatus = incomingUpdateMs > 0 && existingUpdateMs > 0
                ? incomingUpdateMs >= existingUpdateMs
                : preferIncoming;

        if (incoming.has("is_resigned")) {
            boolean incRes = incoming.optBoolean("is_resigned", false);
            if (!rec.has("is_resigned") || incRes || (newerStatus && incoming.optLong("api_at", 0) > 0)) {
                rec.put("is_resigned", incRes);
                rec.put("employment_status", incRes ? "离职" : "在职");
            }
        }
        if (incoming.has("is_frozen") && (!rec.has("is_frozen") || incoming.optBoolean("is_frozen", false) || newerStatus)) {
            rec.put("is_frozen", incoming.optBoolean("is_frozen", false));
        }
        for (String tsField : new String[] {
                "update_time", "resigned_at", "legacy_resigned_at", "last_seen",
                "captured_at", "bulk_at", "roster_at", "api_at",
                "basic_verified_at", "profile_verified_at", "profile_update_time", "legacy_imported_at"
        }) {
            long v = optLongFlexible(incoming, tsField);
            if (v > 0) {
                long cur = optLongFlexible(rec, tsField);
                if (cur <= 0 || normalizeEpochMs(v) > normalizeEpochMs(cur)) {
                    rec.put(tsField, v);
                }
            }
        }
        long firstSeen = optLongFlexible(incoming, "first_seen");
        if (firstSeen > 0) {
            long curFirst = optLongFlexible(rec, "first_seen");
            if (curFirst <= 0 || normalizeEpochMs(firstSeen) < normalizeEpochMs(curFirst)) {
                rec.put("first_seen", firstSeen);
            }
        }
    }

    private static void mergeResignedObject(JSONObject source, JSONObject target) {
        if (source == null) return;
        Iterator<String> it = source.keys();
        while (it.hasNext()) {
            String rawKey = it.next();
            JSONObject row = source.optJSONObject(rawKey);
            if (row == null) continue;
            String uid = canonicalNumericUid(rawKey);
            if (uid.isEmpty()) {
                uid = canonicalNumericUid(row.optString("id", row.optString("chatter_id", "")));
            }
            if (uid.isEmpty()) continue;
            mergeSingleResigned(target, uid, row);
        }
    }

    private static void mergeSingleResigned(JSONObject target, String uid, JSONObject incoming) {
        try {
            JSONObject rec = target.optJSONObject(uid);
            if (rec == null) {
                rec = new JSONObject();
                rec.put("id", uid);
                target.put(uid, rec);
            }
            long oldTs = normalizeEpochMs(Math.max(optLongFlexible(rec, "resigned_at"), optLongFlexible(rec, "update_time")));
            long newTs = normalizeEpochMs(Math.max(optLongFlexible(incoming, "resigned_at"), optLongFlexible(incoming, "update_time")));
            boolean newer = newTs >= oldTs;

            for (String field : RESIGNED_TEXT_FIELDS) {
                String val = incoming.optString(field, "").trim();
                if ("tenant_id".equals(field)) val = normalizeTenant(val);
                if (val.isEmpty() || "null".equalsIgnoreCase(val) || !ProfileBulk.isPrintableText(val)) continue;
                if ("company".equals(field) && !ProfileBulk.isValidCompany(val)) continue;
                String cur = rec.optString(field, "");
                if (cur.isEmpty() || newer) rec.put(field, val);
            }
            if (incoming.has("is_frozen")) {
                boolean frozen = incoming.optBoolean("is_frozen", false);
                if (!rec.has("is_frozen") || frozen || newer) rec.put("is_frozen", frozen);
            }
            if (incoming.optBoolean("legacy_imported", false)) {
                rec.put("legacy_imported", true);
            }
            for (String tsField : new String[] {"update_time", "resigned_at", "last_seen"}) {
                long v = optLongFlexible(incoming, tsField);
                if (v > 0) {
                    long cur = optLongFlexible(rec, tsField);
                    if (cur <= 0 || normalizeEpochMs(v) > normalizeEpochMs(cur)) {
                        rec.put(tsField, v);
                    }
                }
            }
            long firstSeen = optLongFlexible(incoming, "first_seen");
            if (firstSeen > 0) {
                long curFirst = optLongFlexible(rec, "first_seen");
                if (curFirst <= 0 || normalizeEpochMs(firstSeen) < normalizeEpochMs(curFirst)) {
                    rec.put("first_seen", firstSeen);
                }
            }
        } catch (Throwable ignored) { }
    }

    private static JSONObject combineAndEnrichAll(JSONObject rawResigned, JSONObject allProfiles, long now) throws Exception {
        JSONObject combined = ResignedArchive.combine(rawResigned, allProfiles, now);
        pruneResigned(combined, allProfiles);

        List<String> rIds = sortedKeys(combined);
        for (int i = 0; i < rIds.size(); i++) {
            String uid = rIds.get(i);
            JSONObject r = combined.optJSONObject(uid);
            if (r == null) continue;
            JSONObject pr = allProfiles.optJSONObject(uid);
            if (pr != null) {
                // 用全量档案补齐离职记录缺失的租户、公司、部门、职务、邮箱、手机、上级等字段
                String prTenant = normalizeTenant(pr.optString("tenant_id", ""));
                if (!prTenant.isEmpty() && normalizeTenant(r.optString("tenant_id", "")).isEmpty()) {
                    r.put("tenant_id", prTenant);
                }
                for (String key : RESIGNED_TEXT_FIELDS) {
                    if ("tenant_id".equals(key)) continue;
                    if (r.optString(key, "").isEmpty()) {
                        String val = pr.optString(key, "");
                        if (!val.isEmpty()) r.put(key, val);
                    }
                }
                // 若档案快照早于离职快照（例如旧版 profiles.json 未及时刷新 is_resigned），同步标记离职态
                long rTimeMs = normalizeEpochMs(Math.max(optLongFlexible(r, "resigned_at"), optLongFlexible(r, "update_time")));
                long apiUpdateMs = pr.optLong("api_at", 0) > 0
                        ? normalizeEpochMs(optLongFlexible(pr, "update_time")) : 0L;
                boolean rehiredByNewerApi = apiUpdateMs > 0 && rTimeMs > 0
                        && apiUpdateMs > rTimeMs && pr.has("is_resigned") && !pr.optBoolean("is_resigned", true);
                if (!rehiredByNewerApi && !pr.optBoolean("is_resigned", false)) {
                    pr.put("is_resigned", true);
                    pr.put("employment_status", "离职");
                    long rt = optLongFlexible(r, "resigned_at");
                    if (rt <= 0) rt = optLongFlexible(r, "update_time");
                    if (rt > 0 && optLongFlexible(pr, "resigned_at") <= 0) pr.put("resigned_at", rt);
                }
                if (r.optBoolean("is_frozen", false) && !pr.has("is_frozen")) {
                    pr.put("is_frozen", true);
                }
            } else {
                // 仅在旧版 resigned_all.json 出现而无 V3 详情档案的历史离职员工，补齐基础档案以便「全员档案 → 离职」同步可见
                JSONObject synth = new JSONObject();
                synth.put("id", uid);
                synth.put("is_resigned", true);
                synth.put("employment_status", "离职");
                synth.put("legacy_was_resigned", true);
                for (String key : RESIGNED_TEXT_FIELDS) {
                    String val = r.optString(key, "");
                    if (!val.isEmpty()) synth.put(key, val);
                }
                if (r.has("is_frozen")) synth.put("is_frozen", r.optBoolean("is_frozen", false));
                long rt = optLongFlexible(r, "resigned_at");
                if (rt <= 0) rt = optLongFlexible(r, "update_time");
                if (rt > 0) {
                    synth.put("update_time", rt);
                    synth.put("resigned_at", rt);
                }
                allProfiles.put(uid, synth);
            }
        }
        return combined;
    }

    private static void pruneResigned(JSONObject resigned, JSONObject profiles) {
        if (resigned == null) return;
        List<String> removeIds = new ArrayList<String>();
        Iterator<String> it = resigned.keys();
        while (it.hasNext()) {
            String uid = it.next();
            if (!ProfileBulk.isValidNumericUid(uid)) {
                removeIds.add(uid);
                continue;
            }
            JSONObject r = resigned.optJSONObject(uid);
            JSONObject pr = profiles != null ? profiles.optJSONObject(uid) : null;
            if (ProfileBulk.isExcludedFromArchive(r, "") || ProfileBulk.isExcludedFromArchive(pr, "")) {
                removeIds.add(uid);
            }
        }
        for (int i = 0; i < removeIds.size(); i++) {
            resigned.remove(removeIds.get(i));
        }
    }

    private static Map<String, String> inferTenantCompanies(JSONObject allProfiles) {
        Map<String, Map<String, Integer>> votes = new HashMap<String, Map<String, Integer>>();
        Iterator<String> it = allProfiles.keys();
        while (it.hasNext()) {
            JSONObject pr = allProfiles.optJSONObject(it.next());
            if (pr == null) continue;
            String tenant = normalizeTenant(pr.optString("tenant_id", ""));
            if (tenant.isEmpty() || "1".equals(tenant)) continue;
            String company = pr.optString("company", "").trim();
            if (!ProfileBulk.isValidCompany(company)) company = "";
            if (!ProfileBulk.isValidCompany(company)) continue;
            Map<String, Integer> map = votes.get(tenant);
            if (map == null) {
                map = new HashMap<String, Integer>();
                votes.put(tenant, map);
            }
            Integer c = map.get(company);
            map.put(company, Integer.valueOf(c == null ? 1 : c.intValue() + 1));
        }
        Map<String, String> best = new HashMap<String, String>();
        for (Map.Entry<String, Map<String, Integer>> entry : votes.entrySet()) {
            String bestName = "";
            int bestCount = 0;
            for (Map.Entry<String, Integer> cand : entry.getValue().entrySet()) {
                int c = cand.getValue().intValue();
                if (c > bestCount || (c == bestCount && cand.getKey().compareTo(bestName) < 0)) {
                    bestCount = c;
                    bestName = cand.getKey();
                }
            }
            if (!bestName.isEmpty()) best.put(entry.getKey(), bestName);
        }
        return best;
    }

    private static void backfillCompany(JSONObject records, Map<String, String> tenantCompanies) {
        if (records == null || tenantCompanies == null || tenantCompanies.isEmpty()) return;
        Iterator<String> it = records.keys();
        while (it.hasNext()) {
            JSONObject row = records.optJSONObject(it.next());
            if (row == null) continue;
            String existingComp = row.optString("company", "");
            if (ProfileBulk.isValidCompany(existingComp)) continue;
            if (!existingComp.isEmpty()) row.remove("company");
            String tenant = normalizeTenant(row.optString("tenant_id", ""));
            String inferred = tenantCompanies.get(tenant);
            if (inferred != null && !inferred.isEmpty()) {
                try { row.put("company", inferred); } catch (Throwable ignored) { }
            }
        }
    }

    private static List<ScopeOption> buildScopeOptions(
            ArchiveScope currentScope,
            JSONObject allProfiles, JSONObject allResigned,
            JSONObject currentProfiles, JSONObject currentResigned,
            Map<String, V2Bucket> v2Buckets,
            Map<String, String> tenantCompanies,
            Set<String> dedicatedTenantsOut) {
        List<ScopeOption> options = new ArrayList<ScopeOption>();

        int totalRes = allResigned.length();
        int totalProf = countValidProfiles(allProfiles);
        options.add(new ScopeOption(
                SCOPE_ALL,
                "全部账号（含过往存档）",
                "全部账号（含历史）",
                totalRes,
                totalProf));

        int curRes = countValidResigned(currentResigned);
        int curProf = countValidProfiles(currentProfiles);
        if (currentScope != null) {
            String comp = tenantCompanies.get(currentScope.tenant);
            String accTail = tail4(currentScope.account);
            String shortLabel = !isEmpty(comp)
                    ? ("仅当前账号 · " + comp)
                    : ("仅当前账号 · 尾号 " + accTail);
            String title = !isEmpty(comp)
                    ? ("仅当前账号 · " + comp + "（尾号 " + accTail + "）")
                    : ("仅当前账号（账号 …" + accTail + " · 企业 …" + tail4(currentScope.tenant) + "）");
            options.add(new ScopeOption(SCOPE_CURRENT, title, shortLabel, curRes, curProf));
        } else {
            options.add(new ScopeOption(
                    SCOPE_CURRENT,
                    "仅当前账号（当前尚未确认登录身份）",
                    "仅当前账号（未确认）",
                    0, 0));
        }

        // 非当前活跃的 archive_v2 独立账号桶
        for (V2Bucket b : v2Buckets.values()) {
            if (b.matches(currentScope)) continue;
            int bRes = b.resigned.length();
            int bProf = countValidProfiles(b.profiles);
            if (bRes <= 0 && bProf <= 0) continue;
            String comp = tenantCompanies.get(b.tenant);
            String accTail = tail4(b.account);
            String shortLabel = !isEmpty(comp)
                    ? ("历史账号 · " + comp)
                    : ("历史账号 · 尾号 " + accTail);
            String title = !isEmpty(comp)
                    ? ("历史登录账号 · " + comp + "（尾号 " + accTail + "）")
                    : ("历史登录账号（账号 …" + accTail + " · 企业 …" + tail4(b.tenant) + "）");
            options.add(new ScopeOption(PREFIX_V2 + b.key(), title, shortLabel, bRes, bProf));
        }

        // 统计各企业租户在全量存档中的人数，识别用户过往任职企业与主要企业
        final Map<String, Integer> tenantResCounts = new HashMap<String, Integer>();
        final Map<String, Integer> tenantProfCounts = new HashMap<String, Integer>();
        final Map<String, Integer> tenantHomeCounts = new HashMap<String, Integer>();
        Set<String> v2Tenants = new HashSet<String>();
        for (V2Bucket b : v2Buckets.values()) v2Tenants.add(b.tenant);
        if (currentScope != null) v2Tenants.add(currentScope.tenant);

        Iterator<String> pit = allProfiles.keys();
        while (pit.hasNext()) {
            String k = pit.next();
            if (!ProfileBulk.isValidStoredKey(k)) continue;
            JSONObject pr = allProfiles.optJSONObject(k);
            if (pr == null) continue;
            String t = normalizeTenant(pr.optString("tenant_id", ""));
            if (t.isEmpty() || "1".equals(t)) continue;
            Integer pc = tenantProfCounts.get(t);
            tenantProfCounts.put(t, Integer.valueOf(pc == null ? 1 : pc.intValue() + 1));
            if (pr.optBoolean("is_home", false)) {
                Integer hc = tenantHomeCounts.get(t);
                tenantHomeCounts.put(t, Integer.valueOf(hc == null ? 1 : hc.intValue() + 1));
            }
        }
        Iterator<String> rit = allResigned.keys();
        while (rit.hasNext()) {
            JSONObject r = allResigned.optJSONObject(rit.next());
            if (r == null) continue;
            String t = normalizeTenant(r.optString("tenant_id", ""));
            if (t.isEmpty() || "1".equals(t)) continue;
            Integer rc = tenantResCounts.get(t);
            tenantResCounts.put(t, Integer.valueOf(rc == null ? 1 : rc.intValue() + 1));
        }

        Set<String> candidateTenants = new HashSet<String>();
        candidateTenants.addAll(tenantProfCounts.keySet());
        candidateTenants.addAll(tenantResCounts.keySet());

        List<String> majorTenants = new ArrayList<String>();
        for (String t : candidateTenants) {
            int rc = intVal(tenantResCounts.get(t));
            int hc = intVal(tenantHomeCounts.get(t));
            if (hc >= 3 || rc >= 3 || v2Tenants.contains(t)) {
                majorTenants.add(t);
            }
        }
        Collections.sort(majorTenants, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                int ra = intVal(tenantResCounts.get(a)), rb = intVal(tenantResCounts.get(b));
                if (ra != rb) return rb - ra;
                int pa = intVal(tenantProfCounts.get(a)), pb = intVal(tenantProfCounts.get(b));
                if (pa != pb) return pb - pa;
                return a.compareTo(b);
            }
        });

        for (String t : majorTenants) {
            int rc = intVal(tenantResCounts.get(t));
            int pc = intVal(tenantProfCounts.get(t));
            if (rc <= 0 && pc <= 0) continue;
            dedicatedTenantsOut.add(t);
            boolean isCurTenant = currentScope != null && t.equals(currentScope.tenant);
            if (isCurTenant && rc == curRes && pc == curProf) {
                // 当前企业全量与「仅当前账号」完全一致时不重复列出同一项
                continue;
            }
            String comp = tenantCompanies.get(t);
            String prefix = isCurTenant ? "当前企业全量 · " : "历史企业 · ";
            String shortLabel = !isEmpty(comp) ? comp : ("企业 …" + tail4(t));
            String title = !isEmpty(comp)
                    ? (prefix + comp + "（…" + tail4(t) + "）")
                    : (prefix + "企业 …" + tail4(t));
            options.add(new ScopeOption(PREFIX_TENANT + t, title, shortLabel, rc, pc));
        }

        // 早期记录可能缺少可单独展示的企业归属
        int otherRes = countOtherTenants(allResigned, dedicatedTenantsOut, false);
        int otherProf = countOtherTenants(allProfiles, dedicatedTenantsOut, true);
        if (otherRes > 0 || otherProf > 0) {
            options.add(new ScopeOption(
                    SCOPE_OTHER_TENANTS,
                    "其他历史记录",
                    "其他历史",
                    otherRes,
                    otherProf));
        }

        return options;
    }

    private static JSONObject filterByTenant(JSONObject source, String targetTenant,
                                             Set<String> dedicatedTenants, boolean otherMode) {
        JSONObject out = new JSONObject();
        if (source == null) return out;
        Iterator<String> it = source.keys();
        while (it.hasNext()) {
            String k = it.next();
            JSONObject row = source.optJSONObject(k);
            if (row == null) continue;
            String t = normalizeTenant(row.optString("tenant_id", ""));
            if ("1".equals(t)) t = "";
            boolean match = otherMode
                    ? (t.isEmpty() || !dedicatedTenants.contains(t))
                    : targetTenant.equals(t);
            if (match) {
                try { out.put(k, row); } catch (Throwable ignored) { }
            }
        }
        return out;
    }

    private static int countOtherTenants(JSONObject source, Set<String> dedicatedTenants, boolean validateProfileKey) {
        if (source == null) return 0;
        int count = 0;
        Iterator<String> it = source.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (validateProfileKey && !ProfileBulk.isValidStoredKey(k)) continue;
            JSONObject row = source.optJSONObject(k);
            if (row == null) continue;
            String t = normalizeTenant(row.optString("tenant_id", ""));
            if ("1".equals(t)) t = "";
            if (t.isEmpty() || !dedicatedTenants.contains(t)) count++;
        }
        return count;
    }

    private static String normalizeRequestedScope(String requested, CachedSnapshot snap) {
        if (requested == null || requested.isEmpty()) return SCOPE_ALL;
        if (findOption(snap.options, requested) != null) return requested;
        return SCOPE_ALL;
    }

    private static ScopeOption findOption(List<ScopeOption> options, String id) {
        for (int i = 0; i < options.size(); i++) {
            ScopeOption opt = options.get(i);
            if (opt.id.equals(id)) return opt;
        }
        return null;
    }

    private static void stripInternalFlags(JSONObject profiles) {
        Iterator<String> it = profiles.keys();
        while (it.hasNext()) {
            JSONObject row = profiles.optJSONObject(it.next());
            if (row != null) row.remove(INTERNAL_TENANT_FALLBACK);
        }
    }

    private static boolean isUnverifiedLegacyTenantImport(JSONObject row) {
        return row.optLong("legacy_imported_at", 0) > 0
                && row.optLong("basic_verified_at", 0) <= 0
                && row.optLong("api_at", 0) <= 0
                && row.optLong("bulk_at", 0) <= 0
                && row.optLong("roster_at", 0) <= 0
                && row.optLong("captured_at", 0) <= 0;
    }

    private static long effectiveProfileTimeMs(JSONObject row) {
        long best = 0;
        for (String k : new String[] {
                "api_at", "profile_verified_at", "basic_verified_at",
                "bulk_at", "roster_at", "captured_at", "update_time", "resigned_at"
        }) {
            long v = normalizeEpochMs(optLongFlexible(row, k));
            if (v > best) best = v;
        }
        return best;
    }

    private static long optLongFlexible(JSONObject o, String key) {
        if (o == null) return 0L;
        Object raw = o.opt(key);
        if (raw instanceof Number) return ((Number) raw).longValue();
        if (raw instanceof String) {
            try { return Long.parseLong(((String) raw).trim()); } catch (Throwable ignored) { }
        }
        return 0L;
    }

    private static long normalizeEpochMs(long ts) {
        if (ts <= 0) return 0L;
        return ts < 100000000000L ? ts * 1000L : ts;
    }

    private static String canonicalNumericUid(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (!ProfileBulk.isValidNumericUid(s)) return "";
        if (ArchiveScope.validId(s)) {
            return Long.toString(Long.parseLong(s));
        }
        return "";
    }

    private static String canonicalProfileKey(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        String num = canonicalNumericUid(s);
        if (!num.isEmpty()) return num;
        if (ProfileBulk.isValidStoredKey(s) && s.startsWith("name:")) return s;
        return "";
    }

    private static String normalizeTenant(String value) {
        if (value == null) return "";
        String t = value.trim();
        if (t.isEmpty() || "0".equals(t) || "null".equalsIgnoreCase(t) || "__CONFLICT__".equals(t)) return "";
        return t;
    }

    private static int countValidProfiles(JSONObject profiles) {
        if (profiles == null) return 0;
        int count = 0;
        Iterator<String> it = profiles.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (ProfileBulk.isValidStoredKey(k) && profiles.optJSONObject(k) != null) count++;
        }
        return count;
    }

    private static int countValidResigned(JSONObject resigned) {
        return resigned == null ? 0 : resigned.length();
    }

    private static String collectFingerprint(File filesDir, boolean includeHostSnapshots) {
        if (filesDir == null) return "null";
        StringBuilder sb = new StringBuilder(256);
        sb.append(filesDir.getAbsolutePath());
        if (includeHostSnapshots) {
            for (File snapDir : listHostSnapshotDirs(filesDir)) {
                appendFileStat(sb, "hs:" + snapDir.getParentFile().getName() + "/p", new File(snapDir, SNAPSHOT_PROFILES));
                appendFileStat(sb, "hs:" + snapDir.getParentFile().getName() + "/r", new File(snapDir, SNAPSHOT_RESIGNED));
            }
        }
        File globalDir = new File(filesDir, "resign_tracker");
        appendTrackerStats(sb, "g", globalDir);

        for (File accDir : listLegacyAccountDirs(filesDir)) {
            appendTrackerStats(sb, "a:" + accDir.getName(), new File(accDir, "resign_tracker"));
        }
        for (V2Bucket b : listV2Buckets(filesDir)) {
            String tag = "v2:" + b.key();
            appendFileStat(sb, tag + "/p", new File(b.dir, "profiles.json"));
            appendFileStat(sb, tag + "/r", new File(b.dir, "resigned_all.json"));
            appendFileStat(sb, tag + "/t", new File(b.dir, "organization_tree.json"));
        }
        return sb.toString();
    }

    private static void appendTrackerStats(StringBuilder sb, String prefix, File dir) {
        appendFileStat(sb, prefix + "/p", new File(dir, "profiles.json"));
        appendFileStat(sb, prefix + "/ra", new File(dir, "resigned_all.json"));
        appendFileStat(sb, prefix + "/rl", new File(dir, "resigned_latest.json"));
    }

    private static void appendFileStat(StringBuilder sb, String tag, File f) {
        if (f != null && f.isFile()) {
            sb.append('|').append(tag).append(':').append(f.length()).append(':').append(f.lastModified());
        }
    }

    private static List<File> listHostSnapshotDirs(File filesDir) {
        List<File> out = new ArrayList<File>();
        File v2Root = new File(filesDir, "archive_v2");
        File[] sources = v2Root.isDirectory() ? v2Root.listFiles() : null;
        if (sources == null) return out;
        List<String> names = new ArrayList<String>();
        for (File s : sources) {
            if (s.isDirectory() && s.getName().matches("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")) {
                names.add(s.getName());
            }
        }
        Collections.sort(names);
        for (String s : names) {
            File snap = new File(new File(v2Root, s), SNAPSHOT_DIR_NAME);
            if (snap.isDirectory()) out.add(snap);
        }
        return out;
    }

    private static List<File> listLegacyAccountDirs(File filesDir) {
        List<File> out = new ArrayList<File>();
        File accountsRoot = new File(filesDir, "accounts");
        File[] dirs = accountsRoot.isDirectory() ? accountsRoot.listFiles() : null;
        if (dirs == null) return out;
        for (File d : dirs) {
            if (d.isDirectory() && d.getName().matches("[A-Za-z0-9_-]{1,64}")) {
                out.add(d);
            }
        }
        Collections.sort(out, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        return out;
    }

    private static List<V2Bucket> listV2Buckets(File filesDir) {
        List<V2Bucket> out = new ArrayList<V2Bucket>();
        if (filesDir == null) return out;
        File v2Root = new File(filesDir, "archive_v2");
        File[] sources = v2Root.isDirectory() ? v2Root.listFiles() : null;
        if (sources == null) return out;
        for (File srcDir : sources) {
            String src = srcDir.getName();
            if (!srcDir.isDirectory() || !src.matches("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")) continue;
            File accRoot = new File(srcDir, "accounts");
            File[] accDirs = accRoot.isDirectory() ? accRoot.listFiles() : null;
            if (accDirs == null) continue;
            for (File accDir : accDirs) {
                String acc = accDir.getName();
                if (!accDir.isDirectory() || !ArchiveScope.validId(acc)) continue;
                File tenRoot = new File(accDir, "tenants");
                File[] tenDirs = tenRoot.isDirectory() ? tenRoot.listFiles() : null;
                if (tenDirs == null) continue;
                for (File tenDir : tenDirs) {
                    String ten = tenDir.getName();
                    if (!tenDir.isDirectory() || !ArchiveScope.validId(ten)) continue;
                    out.add(new V2Bucket(src, acc, ten, tenDir));
                }
            }
        }
        Collections.sort(out, new Comparator<V2Bucket>() {
            @Override public int compare(V2Bucket a, V2Bucket b) {
                return a.key().compareTo(b.key());
            }
        });
        return out;
    }

    private static JSONObject readJsonObjectSafe(File file) {
        String text = readFileTextSafe(file);
        if (text.isEmpty() || !text.startsWith("{")) return new JSONObject();
        try { return new JSONObject(text); } catch (Throwable ignored) { return new JSONObject(); }
    }

    private static String readFileTextSafe(File file) {
        if (file == null || !file.isFile() || file.length() <= 0 || file.length() > MAX_FILE_BYTES) return "";
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(file.length(), 65536L));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > MAX_FILE_BYTES) return "";
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), "UTF-8").trim();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static List<String> sortedKeys(JSONObject obj) {
        List<String> keys = new ArrayList<String>();
        Iterator<String> it = obj.keys();
        while (it.hasNext()) keys.add(it.next());
        Collections.sort(keys);
        return keys;
    }

    private static String tail4(String id) {
        if (id == null) return "";
        return id.length() <= 4 ? id : id.substring(id.length() - 4);
    }

    private static int intVal(Integer v) {
        return v == null ? 0 : v.intValue();
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }
}
