package com.chekayo.feishuantirecall;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** 旧档案只作为历史证据；按成员 ID 和明确企业归属去重，不改变当前 SDK 身份。 */
public final class LegacyArchiveMigration {
    private static final String[] TEXT = {"name", "en_us_name", "alias", "another_name", "tenant_id", "department",
            "position", "employee_id", "leader", "leader_id", "email", "phone", "nickname", "company"};
    private LegacyArchiveMigration() { }

    public static JSONObject scan(File files, String tenant) throws Exception {
        if (!ArchiveScope.validId(tenant)) throw new IllegalArgumentException("Missing tenant");
        JSONObject result = new JSONObject();
        ArrayList<File> directories = new ArrayList<File>();
        directories.add(new File(files, "resign_tracker"));
        File[] accounts = new File(files, "accounts").listFiles();
        if (accounts != null) for (File account : accounts) {
            if (account.isDirectory() && account.getName().matches("[A-Za-z0-9_-]{1,64}"))
                directories.add(new File(account, "resign_tracker"));
        }
        if (directories.size() > 1000) throw new java.io.IOException("Too many legacy directories");
        for (File dir : directories) {
            JSONObject paired = new JSONObject();
            readInto(new File(dir, "profiles.json"), paired, tenant, false, null);
            for (String uid : keys(paired)) merge(result, paired.getJSONObject(uid));
            // 旧累计名单常不含 tenant_id，仅由同目录同 ID 的资料证明归属，不按姓名猜测。
            readInto(new File(dir, "resigned_all.json"), result, tenant, true, paired);
            readInto(new File(dir, "resigned_latest.json"), result, tenant, true, paired);
        }
        return result;
    }

    private static void readInto(File file, JSONObject out, String tenant, boolean retired, JSONObject paired) throws Exception {
        if (!file.isFile() || file.length() == 0) return;
        if (file.length() > 16 * 1024 * 1024) throw new java.io.IOException("Legacy archive too large");
        String text;
        try (java.io.FileInputStream input = new java.io.FileInputStream(file);
             java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int size;
            while ((size = input.read(buffer)) != -1) {
                if (bytes.size() + size > 16 * 1024 * 1024) throw new java.io.IOException("Legacy archive grew");
                bytes.write(buffer, 0, size);
            }
            text = new String(bytes.toByteArray(), "UTF-8").trim();
        }
        try {
            if (text.startsWith("[")) {
                JSONArray list = new JSONArray(text);
                for (int i = 0; i < list.length(); i++) accept(out, "", list.optJSONObject(i), tenant, retired, paired);
            } else {
                JSONObject object = new JSONObject(text);
                for (String key : keys(object)) accept(out, key, object.optJSONObject(key), tenant, retired, paired);
            }
        } catch (org.json.JSONException invalid) {
            android.util.Log.w("LarkOrgApi", "旧档案格式损坏，保留原文件并跳过");
        }
    }

    private static String uid(String value) {
        if (!ArchiveScope.validId(value)) return "";
        return Long.toString(Long.parseLong(value));
    }

    private static void accept(JSONObject out, String key, JSONObject input, String tenant,
                               boolean retired, JSONObject paired) throws Exception {
        if (input == null) return;
        String id = uid(input.optString("id", input.optString("chatter_id", key)));
        if (id.isEmpty() || !key.isEmpty() && !id.equals(uid(key))) return;
        String owner = input.optString("tenant_id", "");
        JSONObject match = paired == null ? null : paired.optJSONObject(id);
        if (owner.isEmpty() && match != null) owner = match.optString("tenant_id");
        if (!tenant.equals(owner)) return;
        JSONObject row = new JSONObject().put("id", id).put("tenant_id", tenant);
        for (String field : TEXT) {
            String value = input.optString(field, "").trim();
            if (!value.isEmpty() && value.length() <= 8192 && !"null".equals(value)) row.put(field, value);
        }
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
                if (row == null || !id.equals(uid(id)) || !tenant.equals(row.optString("tenant_id"))) continue;
                JSONObject record = current.optJSONObject(id);
                boolean gone = row.optBoolean("legacy_was_resigned", false);
                if (record == null && !rosterIds.contains(id) && !(gone && (localHistory || verifiedIds.contains(id)))) continue;
                if (record == null) record = new JSONObject().put("id", id).put("tenant_id", tenant).put("is_home", true);
                String before = record.toString();
                for (String key : TEXT) {
                    String value = row.optString(key);
                    if (record.optString(key).isEmpty() && !value.isEmpty()) record.put(key, value);
                }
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
                ResignedArchive.update(profiles, current);
            }
            return changed;
        }
    }

    static long timestamp(long time) { return time > 0 && time < 100000000000L ? time * 1000 : time; }
    public static ArrayList<String> keys(JSONObject object) {
        ArrayList<String> result = new ArrayList<String>();
        java.util.Iterator<String> it = object.keys(); while (it.hasNext()) result.add(it.next()); return result;
    }
}
