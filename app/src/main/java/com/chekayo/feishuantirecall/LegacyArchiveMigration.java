package com.chekayo.feishuantirecall;

import java.io.File;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** 旧档案只作为历史证据；按成员 ID 和企业/本账号归属去重，不改变当前 SDK 身份。 */
public final class LegacyArchiveMigration {
    private static final String[] TEXT = {"name", "en_us_name", "alias", "another_name", "tenant_id", "department",
            "position", "employee_id", "leader", "leader_id", "email", "phone", "nickname", "company"};
    private LegacyArchiveMigration() { }

    public static JSONObject scan(File files, String tenant) throws Exception {
        return scan(files, tenant, "", false);
    }

    /**
     * 扫描旧目录（全局 resign_tracker 与 accounts/<uid>/resign_tracker）。
     * 当 allowMissingTenantInAccountDir=true 时，当前账号自己的旧隔离目录（兼容数字 UID 与 8.x MD5 哈希目录）
     * 中缺少 tenant_id 且未标记为其他企业的历史离职/档案记录，允许归入当前企业；
     * 其他账号目录与全局目录仍强制要求明确的 tenant_id 匹配，防止多账号/多企业串号。
     */
    public static JSONObject scan(File files, String tenant, String account,
                                  boolean allowMissingTenantInAccountDir) throws Exception {
        if (!ArchiveScope.validId(tenant)) throw new IllegalArgumentException("Missing tenant");
        JSONObject result = new JSONObject();
        Set<String> ownDirNames = ownAccountDirNames(account);
        ArrayList<File> directories = new ArrayList<File>();
        ArrayList<Boolean> ownFlags = new ArrayList<Boolean>();
        directories.add(new File(files, "resign_tracker"));
        ownFlags.add(Boolean.FALSE);
        File[] accounts = new File(files, "accounts").listFiles();
        if (accounts != null) for (File accountDir : accounts) {
            if (accountDir.isDirectory() && accountDir.getName().matches("[A-Za-z0-9_-]{1,64}")) {
                directories.add(new File(accountDir, "resign_tracker"));
                ownFlags.add(Boolean.valueOf(allowMissingTenantInAccountDir && ownDirNames.contains(accountDir.getName())));
            }
        }
        if (directories.size() > 1000) throw new java.io.IOException("Too many legacy directories");
        for (int i = 0; i < directories.size(); i++) {
            File dir = directories.get(i);
            boolean allowMissingTenant = ownFlags.get(i).booleanValue();
            JSONObject paired = new JSONObject();
            Map<String, String> knownTenants = new HashMap<String, String>();
            File profilesFile = new File(dir, "profiles.json");
            File resignedAllFile = new File(dir, "resigned_all.json");
            File resignedLatestFile = new File(dir, "resigned_latest.json");
            collectKnownTenants(profilesFile, knownTenants);
            collectKnownTenants(resignedAllFile, knownTenants);
            collectKnownTenants(resignedLatestFile, knownTenants);
            readInto(profilesFile, paired, tenant, false, knownTenants, allowMissingTenant);
            for (String uid : keys(paired)) merge(result, paired.getJSONObject(uid));
            // 旧累计名单常不含 tenant_id，优先由同目录同 ID 的显式企业信息核验；本账号专属目录无冲突时允许补归属。
            readInto(resignedAllFile, result, tenant, true, knownTenants, allowMissingTenant);
            readInto(resignedLatestFile, result, tenant, true, knownTenants, allowMissingTenant);
        }
        return result;
    }

    /** 在范围就绪时即可幂等执行的本宿主历史迁移，不依赖组织部门遍历成功。 */
    public static int migrateScope(File files, ArchiveScope scope) throws Exception {
        if (files == null || scope == null) return 0;
        ArchiveScopeStore.ensure(files, scope);
        JSONObject local = scan(files, scope.tenant, scope.account, true);
        if (local.length() == 0) return 0;
        File profiles = new File(scope.directory(files), "profiles.json");
        return importRows(profiles, local, scope.tenant,
                Collections.<String>emptySet(), Collections.<String>emptySet(), true);
    }

    static Set<String> ownAccountDirNames(String account) {
        Set<String> names = new HashSet<String>();
        if (!ArchiveScope.validId(account)) return names;
        String normalized = Long.toString(Long.parseLong(account));
        names.add(normalized);
        String md5 = md5Hex(normalized);
        if (!md5.isEmpty()) names.add(md5);
        return names;
    }

    private static String md5Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(value.getBytes("UTF-8"));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format(Locale.US, "%02x", b & 255));
            return hex.toString();
        } catch (Throwable ignored) { return ""; }
    }

    private static String readFileText(File file) throws Exception {
        if (!file.isFile() || file.length() == 0) return "";
        if (file.length() > 16 * 1024 * 1024) throw new java.io.IOException("Legacy archive too large");
        try (java.io.FileInputStream input = new java.io.FileInputStream(file);
             java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int size;
            while ((size = input.read(buffer)) != -1) {
                if (bytes.size() + size > 16 * 1024 * 1024) throw new java.io.IOException("Legacy archive grew");
                bytes.write(buffer, 0, size);
            }
            return new String(bytes.toByteArray(), "UTF-8").trim();
        }
    }

    /** 先收集同目录 profiles.json 中显式标记的企业 ID，避免外部联系人借缺失 tenant_id 的离职条目混入。 */
    private static void collectKnownTenants(File file, Map<String, String> knownTenants) {
        try {
            String text = readFileText(file);
            if (text.isEmpty()) return;
            if (text.startsWith("[")) {
                JSONArray list = new JSONArray(text);
                for (int i = 0; i < list.length(); i++) recordKnownTenant("", list.optJSONObject(i), knownTenants);
            } else {
                JSONObject object = new JSONObject(text);
                for (String key : keys(object)) recordKnownTenant(key, object.optJSONObject(key), knownTenants);
            }
        } catch (Throwable ignored) { }
    }

    private static void recordKnownTenant(String key, JSONObject input, Map<String, String> knownTenants) {
        if (input == null) return;
        String id = uid(input.optString("id", input.optString("chatter_id", key)));
        if (id.isEmpty() || !key.isEmpty() && !id.equals(uid(key))) return;
        if (ProfileBulk.isExcludedFromArchive(input, "")) {
            knownTenants.put(id, "__EXCLUDED__");
            return;
        }
        String owner = normalizeTenant(input.optString("tenant_id", ""));
        if (owner.isEmpty()) return;
        String existing = knownTenants.get(id);
        if (existing == null) knownTenants.put(id, owner);
        else if (!"__EXCLUDED__".equals(existing) && !existing.equals(owner)) knownTenants.put(id, "__CONFLICT__");
    }

    private static String normalizeTenant(String value) {
        if (value == null) return "";
        String t = value.trim();
        if (t.isEmpty() || "0".equals(t) || "null".equalsIgnoreCase(t)) return "";
        return t;
    }

    private static void readInto(File file, JSONObject out, String tenant, boolean retired,
                                 Map<String, String> knownTenants, boolean allowMissingTenant) throws Exception {
        String text = readFileText(file);
        if (text.isEmpty()) return;
        try {
            if (text.startsWith("[")) {
                JSONArray list = new JSONArray(text);
                for (int i = 0; i < list.length(); i++)
                    accept(out, "", list.optJSONObject(i), tenant, retired, knownTenants, allowMissingTenant);
            } else {
                JSONObject object = new JSONObject(text);
                for (String key : keys(object))
                    accept(out, key, object.optJSONObject(key), tenant, retired, knownTenants, allowMissingTenant);
            }
        } catch (org.json.JSONException invalid) {
            android.util.Log.w("LarkOrgApi", "旧档案格式损坏，保留原文件并跳过");
            Diag.once("旧档案文件格式损坏，已保留原文件并跳过");
        }
    }

    private static String uid(String value) {
        if (!ArchiveScope.validId(value)) return "";
        return Long.toString(Long.parseLong(value));
    }

    private static void accept(JSONObject out, String key, JSONObject input, String tenant,
                               boolean retired, Map<String, String> knownTenants,
                               boolean allowMissingTenant) throws Exception {
        if (input == null || ProfileBulk.isExcludedFromArchive(input, "")) return;
        String id = uid(input.optString("id", input.optString("chatter_id", key)));
        if (id.isEmpty() || !key.isEmpty() && !id.equals(uid(key))) return;
        if ("__EXCLUDED__".equals(knownTenants.get(id))) return;
        String owner = normalizeTenant(input.optString("tenant_id", ""));
        if (owner.isEmpty() && knownTenants != null) owner = normalizeTenant(knownTenants.get(id));
        if (!owner.isEmpty()) {
            if (!tenant.equals(owner)) return;
        } else if (!allowMissingTenant) {
            return;
        }
        JSONObject row = new JSONObject().put("id", id).put("tenant_id", tenant);
        for (String field : TEXT) {
            if ("tenant_id".equals(field)) continue;
            String value = input.optString(field, "").trim();
            if (!value.isEmpty() && value.length() <= 8192 && !"null".equals(value)) row.put(field, value);
        }
        int chatterType = ProfileBulk.parseChatterType(input.optString("chatter_type", ""));
        if (chatterType > 0) row.put("chatter_type", chatterType);
        for (String field : new String[] {"is_resigned", "is_frozen", "is_registered"}) {
            Object value = input.opt(field);
            if (value instanceof Boolean || "true".equalsIgnoreCase(String.valueOf(value)) || "false".equalsIgnoreCase(String.valueOf(value)))
                row.put(field, Boolean.parseBoolean(String.valueOf(value)));
        }
        for (String field : new String[] {"update_time", "resigned_at", "first_seen", "last_seen", "captured_at", "bulk_at", "roster_at"}) {
            long value = input.optLong(field, 0);
            if (value > 0) row.put(field, value);
        }
        boolean gone = retired || row.optBoolean("is_resigned", false);
        if (gone) {
            row.put("legacy_was_resigned", true);
            if (!row.has("is_resigned")) row.put("is_resigned", true);
            long at = row.optLong("resigned_at", row.optLong("update_time", 0));
            if (at > 0) row.put("legacy_resigned_at", at);
        }
        merge(out, row);
    }

    public static void merge(JSONObject all, JSONObject row) throws Exception {
        String id = uid(row.optString("id"));
        if (id.isEmpty()) return;
        JSONObject old = all.optJSONObject(id);
        if (old == null) { all.put(id, new JSONObject(row.toString()).put("id", id)); return; }
        if (!old.optString("tenant_id").equals(row.optString("tenant_id"))) return;
        boolean newer = timestamp(row.optLong("update_time")) > timestamp(old.optLong("update_time"));
        for (String key : keys(row)) {
            if ("first_seen".equals(key)) {
                long value = row.optLong(key), previous = old.optLong(key);
                if (value > 0 && (previous <= 0 || value < previous)) old.put(key, value);
            } else if ("last_seen".equals(key) || "legacy_resigned_at".equals(key)) {
                if (timestamp(row.optLong(key)) > timestamp(old.optLong(key))) old.put(key, row.get(key));
            } else if ("legacy_was_resigned".equals(key)) {
                if (row.optBoolean(key)) old.put(key, true);
            } else if (!old.has(key) || newer) old.put(key, row.get(key));
        }
    }

    /** localHistory=true 仅限当前宿主自己的旧目录，独立 App 的候选须经 SDK 或宿主历史同 ID 佐证。 */
    public static int importRows(File profiles, JSONObject candidates, String tenant, Set<String> rosterIds,
                                 Set<String> verifiedIds, boolean localHistory) throws Exception {
        synchronized (Config.PROFILES_LOCK) {
            JSONObject current = ArchiveScopeStore.read(profiles);
            int changed = 0;
            for (String id : keys(candidates)) {
                JSONObject row = candidates.optJSONObject(id);
                if (row == null || ProfileBulk.isExcludedFromArchive(row, tenant)
                        || !id.equals(uid(id)) || !tenant.equals(row.optString("tenant_id"))) continue;
                JSONObject record = current.optJSONObject(id);
                boolean gone = row.optBoolean("legacy_was_resigned", false);
                if (record == null && !localHistory && !rosterIds.contains(id) && !(gone && verifiedIds.contains(id))) continue;
                String before = record == null ? "" : record.toString();
                if (record == null) record = new JSONObject().put("id", id).put("tenant_id", tenant).put("is_home", true);
                for (String key : TEXT) {
                    String value = row.optString(key);
                    if (record.optString(key).isEmpty() && !value.isEmpty()) record.put(key, value);
                }
                if (!record.has("chatter_type") && row.optInt("chatter_type", 0) > 0)
                    record.put("chatter_type", row.optInt("chatter_type"));
                for (String key : new String[] {"is_resigned", "is_frozen", "is_registered", "update_time", "resigned_at", "first_seen", "last_seen"})
                    if (!record.has(key) && row.has(key)) record.put(key, row.get(key));
                if (gone) {
                    record.put("legacy_was_resigned", true);
                    if (row.optLong("legacy_resigned_at") > 0 && !record.has("legacy_resigned_at"))
                        record.put("legacy_resigned_at", row.optLong("legacy_resigned_at"));
                }
                if (record.has("is_resigned")) record.put("employment_status", record.optBoolean("is_resigned") ? "离职" : "在职");
                if (!before.equals(record.toString())) {
                    record.put("legacy_imported_at", System.currentTimeMillis()); changed++;
                }
                current.put(id, record);
            }
            if (changed > 0) {
                // 历史导入不进入 EmploymentEvents.observe，不触发新离职提醒。
                ArchiveScopeStore.write(profiles, current.toString(1));
            }
            // 即使 profiles.json 未新增字段，也核验派生离职名单以便异常重试时自愈。
            ResignedArchive.update(profiles, current);
            return changed;
        }
    }

    static long timestamp(long time) { return time > 0 && time < 100000000000L ? time * 1000 : time; }
    public static ArrayList<String> keys(JSONObject object) {
        ArrayList<String> result = new ArrayList<String>();
        java.util.Iterator<String> it = object.keys(); while (it.hasNext()) result.add(it.next()); return result;
    }
}
