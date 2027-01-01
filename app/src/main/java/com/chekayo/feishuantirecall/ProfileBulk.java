package com.chekayo.feishuantirecall;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * FeishuKit「V3 富资料批量归档」——替代 ProfileCapture 的「点谁存谁」。
 *
 * 数据源: contact.db 的 chatter_profiles_v3.profile(protobuf BLOB), 由 native doProfileDump 就地掏出,
 *         按行落成 JSONL(每行 {chatter_id,tenant_id,name,is_resigned,hex})。本类负责:
 *   1) 解 protobuf: 顶层 field 3 是重复 section, 每段 3.1=段标识(B-DEPARTMENT/B-ENTERPRISE-EMAIL/...)、
 *      3.7=值(JSON字符串); field 1→3→1 = 公司名(外部人也能标)。
 *   2) 化简值 -> 部门/邮箱/工号/职务/上级/手机/群昵称。
 *   3) 按 tenant_id 分类(本地 chatters 里人数最多的 tenant = 本公司, 其余=外部客户)。
 *   4) append-only 并入 profiles.json(保留已有非空字段 -> 人离职后飞书清了 blob, 存档仍在)。
 *
 * 注: 飞书对离职者会清空 blob 明细, 故只能趁在职时抓; 外部人只给姓名/群昵称/公司名, 无部门/邮箱/工号。
 */
public class ProfileBulk {

    // section 标识 -> profiles.json 字段名 (与 ProfileCapture / 离职名单 UI 对齐)
    public static final String SEC_DEPT     = "B-DEPARTMENT";
    public static final String SEC_EMAIL    = "B-ENTERPRISE-EMAIL";
    public static final String SEC_EMAIL_2  = "B-EMAIL";
    public static final String SEC_JOBNO    = "B-JOBNUMBER";
    public static final String SEC_EMPID    = "B-EMPLOYEEID";
    public static final String SEC_TITLE    = "B-JOB-TITLE";
    public static final String SEC_POSITION = "B-POSITION";
    public static final String SEC_LEADER   = "B-LEADER";
    public static final String SEC_PHONE    = "B-PHONE";
    public static final String SEC_NICK     = "B-CHATGROUPNICKNAME";
    public static final String SEC_CITY     = "B-CITY";
    public static final String SEC_STATION  = "B-STATION";

    /** 统一识别飞书标准字段键与企业自定义字段 i18n 展示名，返回 profiles.json 目标字段名。 */
    public static String resolveProfileFieldTarget(String pbKey, String i18nLabel) {
        if (pbKey != null && !pbKey.isEmpty()) {
            if (SEC_DEPT.equals(pbKey)) return "department";
            if (SEC_TITLE.equals(pbKey) || SEC_POSITION.equals(pbKey)) return "position";
            if (SEC_JOBNO.equals(pbKey) || SEC_EMPID.equals(pbKey)) return "employee_id";
            if (SEC_LEADER.equals(pbKey)) return "leader";
            if (SEC_EMAIL.equals(pbKey) || SEC_EMAIL_2.equals(pbKey)) return "email";
            if (SEC_PHONE.equals(pbKey)) return "phone";
            if (SEC_NICK.equals(pbKey)) return "nickname";
            if (SEC_CITY.equals(pbKey)) return "city";
            if (SEC_STATION.equals(pbKey)) return "station";
        }
        if (i18nLabel != null && !i18nLabel.isEmpty()) {
            String t = clean(i18nLabel);
            String lower = t.toLowerCase(java.util.Locale.ROOT);
            if ("职务".equals(t) || "岗位".equals(t) || "职位".equals(t) || "岗位名称".equals(t)
                    || "职级".equals(t) || "职务名称".equals(t)
                    || "job title".equals(lower) || "title".equals(lower) || "position".equals(lower)) {
                return "position";
            }
            if ("直属上级".equals(t) || "上级".equals(t) || "汇报对象".equals(t) || "直接主管".equals(t)
                    || "direct manager".equals(lower) || "manager".equals(lower) || "leader".equals(lower)) {
                return "leader";
            }
            if ("工号".equals(t) || "员工编号".equals(t) || "员工id".equals(lower) || "员工 id".equals(lower)
                    || "employee id".equals(lower) || "job number".equals(lower)) {
                return "employee_id";
            }
            if ("部门".equals(t) || "所属部门".equals(t) || "组织架构".equals(t) || "department".equals(lower)) {
                return "department";
            }
            if ("企业邮箱".equals(t) || "邮箱".equals(t) || "工作邮箱".equals(t)
                    || "email".equals(lower) || "enterprise email".equals(lower)) {
                return "email";
            }
            if ("手机号".equals(t) || "手机".equals(t) || "联系电话".equals(t) || "电话".equals(t)
                    || "phone".equals(lower) || "mobile".equals(lower)) {
                return "phone";
            }
            if ("城市".equals(t) || "所在城市".equals(t) || "工作城市".equals(t) || "工作地点".equals(t)
                    || "办公地点".equals(t) || "city".equals(lower) || "work location".equals(lower)) {
                return "city";
            }
            if ("工位".equals(t) || "座位".equals(t) || "座位号".equals(t)
                    || "station".equals(lower) || "seat".equals(lower) || "desk".equals(lower)) {
                return "station";
            }
        }
        return "";
    }

    /** 计算部门路径最大层级深度，防止单级末级名覆盖已有的完整多级路径。 */
    public static int departmentDepth(String dept) {
        if (dept == null) return 0;
        String s = clean(dept);
        if (s.isEmpty()) return 0;
        int best = 0;
        for (String path : s.split("[;；]")) {
            String trimmed = path.trim();
            if (trimmed.isEmpty()) continue;
            int depth = 0;
            for (String part : trimmed.split("/")) {
                if (!part.trim().isEmpty()) depth++;
            }
            if (depth > best) best = depth;
        }
        return best;
    }

    /** 非权威来源（如单人资料卡 B-DEPARTMENT）禁止用更浅的部门路径覆盖已有更深路径。 */
    public static String preferDeeperDepartment(String existing, String incoming) {
        String cur = clean(existing);
        String next = clean(incoming);
        if (next.isEmpty()) return cur;
        if (cur.isEmpty()) return next;
        return departmentDepth(next) >= departmentDepth(cur) ? next : cur;
    }

    /** 解析 JSONL, 批量并入 profiles.json。返回本次处理的行数。 */
    public static int merge(File jsonl, File profilesJson) throws Exception {
        return mergeInternal(jsonl, profilesJson, true, "bulk_at");
    }

    /**
     * 解析全量花名册 JSONL(每行同 merge 的格式: {chatter_id,tenant_id,name,is_resigned,hex}),
     * append-only 并入 profiles.json。无 hex 时仅补姓名/租户/离职态，不解 protobuf。
     */
    public static int mergeRoster(File jsonl, File profilesJson) throws Exception {
        return mergeInternal(jsonl, profilesJson, false, "roster_at");
    }

    /** 合并 SDK 通讯录响应，保留成员状态与聊天者更新时刻；离职者以 update_time 作为离职时间。 */
    public static int mergeApiRoster(JSONArray rows, File profilesJson) throws Exception {
        return mergeApiRoster(rows, profilesJson, true);
    }

    /** 合并 SDK 通讯录响应；pushReplica=false 用于大组织中间分批落盘，避免每次 flush 重复跨进程推送大文件。 */
    public static int mergeApiRoster(JSONArray rows, File profilesJson, boolean pushReplica) throws Exception {
        if (rows == null || rows.length() == 0) return 0;
        HashMap<String, Integer> tenantCounts = new HashMap<String, Integer>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || isExcludedFromArchive(row, "")) continue;
            String tenant = row.optString("tenant_id", "").trim();
            if (tenant.isEmpty() || "0".equals(tenant)) continue;
            Integer count = tenantCounts.get(tenant);
            tenantCounts.put(tenant, count == null ? 1 : count + 1);
        }
        String homeTenant = null;
        int homeCount = -1;
        for (Map.Entry<String, Integer> entry : tenantCounts.entrySet()) {
            if (entry.getValue() > homeCount) {
                homeTenant = entry.getKey();
                homeCount = entry.getValue();
            }
        }
        long now = System.currentTimeMillis();
        int saved = 0;
        synchronized (Config.PROFILES_LOCK) {
            JSONObject all = profilesJson.exists() && profilesJson.length() > 0
                    ? new JSONObject(readFile(profilesJson)) : new JSONObject();
            pruneCorruptedEntries(all);
            boolean needObserve = EmploymentEvents.hasBaseline(profilesJson.getParentFile());
            JSONObject before = needObserve ? new JSONObject(all.toString()) : null;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null || isExcludedFromArchive(row, homeTenant)) continue;
                String uid = row.optString("id", "").trim();
                if (!isValidNumericUid(uid)) continue;
                JSONObject rec = all.optJSONObject(uid);
                if (rec == null) rec = new JSONObject();
                rec.put("id", uid);
                boolean hasAuthoritativeDeptPaths = row.optJSONArray("department_paths") != null
                        && row.optJSONArray("department_paths").length() > 0;
                for (String key : new String[] {"name", "en_us_name", "alias", "another_name", "tenant_id",
                        "email", "employee_id", "position", "leader", "leader_id",
                        "phone", "nickname", "city", "station"}) {
                    String value = clean(row.optString(key, ""));
                    if (isPrintableText(value)) rec.put(key, value);
                }
                String incomingDept = clean(row.optString("department", ""));
                if (isPrintableText(incomingDept)) {
                    if (hasAuthoritativeDeptPaths) {
                        rec.put("department", incomingDept);
                    } else {
                        rec.put("department", preferDeeperDepartment(rec.optString("department", ""), incomingDept));
                    }
                }
                for (String key : new String[] {"department_ids", "department_paths"}) {
                    JSONArray values = row.optJSONArray(key);
                    if (values != null && values.length() > 0) rec.put(key, new JSONArray(values.toString()));
                }
                if (row.has("is_registered")) rec.put("is_registered", row.optBoolean("is_registered"));
                if (row.optLong("basic_verified_at") > 0) rec.put("basic_verified_at", row.optLong("basic_verified_at"));
                if (row.optLong("profile_verified_at") > 0) {
                    rec.put("profile_verified_at", row.optLong("profile_verified_at"));
                    rec.put("profile_update_time", row.optLong("profile_update_time"));
                }
                if (row.optInt("profile_schema_version", 0) > rec.optInt("profile_schema_version", 0)) {
                    rec.put("profile_schema_version", row.optInt("profile_schema_version"));
                }
                if (row.optLong("profile_sms_skipped_at") > 0) {
                    rec.put("profile_sms_skipped_at", row.optLong("profile_sms_skipped_at"));
                    rec.put("profile_update_time", row.optLong("profile_update_time"));
                }
                String tenant = row.optString("tenant_id", "").trim();
                if (ArchiveScope.validId(tenant)) rec.put("is_home", true);
                long incomingUpdate = parseTimestamp(row.optString("update_time", ""));
                long storedUpdate = rec.optLong("update_time", 0);
                boolean older = incomingUpdate > 0 && storedUpdate > incomingUpdate;
                if (!older && row.has("is_resigned")) {
                    boolean resigned = row.optBoolean("is_resigned");
                    rec.put("is_resigned", resigned);
                    rec.put("employment_status", resigned ? "离职" : "在职");
                    if (!resigned) rec.remove("resigned_at");
                }
                if (!older && row.has("is_frozen")) rec.put("is_frozen", row.optBoolean("is_frozen"));
                int type = parseChatterType(row.optString("chatter_type", ""));
                if (type > 0) rec.put("chatter_type", type);
                String update = row.optString("update_time", "");
                long updateTime = parseTimestamp(update);
                if (updateTime > 0 && !older) rec.put("update_time", updateTime);
                if (rec.optBoolean("is_resigned", false) && rec.optLong("update_time", 0) > 0)
                    rec.put("resigned_at", rec.optLong("update_time"));
                rec.put("api_at", now);
                rec.put("roster_at", now);
                all.put(uid, rec);
                saved++;
            }
            if (needObserve) EmploymentEvents.observe(profilesJson, before, all);
            writeAtomic(profilesJson, all.toString());
            ResignedArchive.update(profilesJson, all);
        }
        if (pushReplica) {
            ArchiveSync.pushProfiles();
            ArchiveSync.pushResigned();
        }
        return saved;
    }

    private static long parseTimestamp(String value) {
        if (value == null) return 0;
        try { return Long.parseLong(value.trim()); } catch (Throwable ignored) { return 0; }
    }

    private static int mergeInternal(File jsonl, File profilesJson, boolean requireBlob, String tsField) throws Exception {
        if (!jsonl.exists()) return 0;

        // pass 1: 统计 tenant 分布，优先按真人(chatter_type=1)投票，忽略空与 "0"，人数最多者 = 本公司
        HashMap<String, Integer> userTcount = new HashMap<String, Integer>();
        HashMap<String, Integer> allTcount = new HashMap<String, Integer>();
        BufferedReader br = reader(jsonl);
        try {
            String line;
            while ((line = br.readLine()) != null) {
                String t = quickField(line, "tenant_id");
                int chatterType = parseChatterType(quickField(line, "chatter_type"));
                if (!ArchiveScope.validId(t) || chatterType == 2) continue;
                Integer c = allTcount.get(t);
                allTcount.put(t, c == null ? 1 : c + 1);
                if (chatterType == 1) {
                    Integer uc = userTcount.get(t);
                    userTcount.put(t, uc == null ? 1 : uc + 1);
                }
            }
        } finally {
            br.close();
        }
        HashMap<String, Integer> pick = userTcount.isEmpty() ? allTcount : userTcount;
        String home = null; int best = -1;
        for (Map.Entry<String, Integer> e : pick.entrySet()) {
            if (e.getValue() > best) { best = e.getValue(); home = e.getKey(); }
        }

        // pass 2: 解每行, 攒 updates(不碰 profiles.json, 缩短持锁时间)
        List<JSONObject> updates = new ArrayList<JSONObject>();
        br = reader(jsonl);
        try {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                JSONObject row;
                try { row = new JSONObject(line); } catch (Throwable t) { continue; }
                String uid = row.optString("chatter_id", "").trim();
                // 严防异常/拼串 hex 残片混入成为伪 UID
                if (!isValidNumericUid(uid)) continue;

                String hexStr = row.optString("hex", "");
                byte[] blob = null;
                if (!hexStr.isEmpty()) {
                    try {
                        blob = hex(hexStr);
                    } catch (Throwable t) {
                        if (requireBlob) continue;
                        blob = null;
                    }
                }
                if (requireBlob && (blob == null || blob.length == 0)) continue;

                JSONObject u = new JSONObject();
                u.put("id", uid);
                String name = clean(row.optString("name", ""));
                if (isPrintableText(name) && name.length() <= 128) u.put("name", name);
                String tid = row.optString("tenant_id", "").trim();
                boolean validTid = !tid.isEmpty() && !"0".equals(tid);
                u.put("tenant_id", validTid ? tid : "");
                if (validTid && home != null) u.put("is_home", home.equals(tid));
                u.put("is_resigned", "1".equals(row.optString("is_resigned", "")));
                int chatterType = parseChatterType(row.optString("chatter_type", ""));
                if (chatterType > 0) u.put("chatter_type", chatterType);
                if (isExcludedFromArchive(u, home)) continue;

                if (blob != null && blob.length > 0) {
                    HashMap<String, String> sec = new HashMap<String, String>();
                    collectSections(blob, sec);
                    String company = companyName(blob);
                    u.put("department",  flat(sec.get(SEC_DEPT)));
                    u.put("email",       flat(sec.get(SEC_EMAIL)));
                    u.put("employee_id", flat(sec.get(SEC_JOBNO)));
                    u.put("position",    flat(sec.get(SEC_TITLE)));
                    u.put("leader",      flat(sec.get(SEC_LEADER)));
                    u.put("phone",       flat(sec.get(SEC_PHONE)));
                    u.put("nickname",    flat(sec.get(SEC_NICK)));
                    if (company != null && !company.isEmpty()) u.put("company", company);
                }
                updates.add(u);
            }
        } finally {
            br.close();
        }

        long now = System.currentTimeMillis();
        synchronized (Config.PROFILES_LOCK) {
            JSONObject all = (profilesJson.exists() && profilesJson.length() > 0)
                    ? new JSONObject(readFile(profilesJson)) : new JSONObject();
            pruneCorruptedEntries(all);
            for (JSONObject u : updates) {
                String uid = u.getString("id");
                JSONObject rec = all.optJSONObject(uid);
                if (rec == null) rec = new JSONObject();
                rec.put("id", uid);
                // 刷新: 名字/租户/分类/真实成员类型/离职态/时间
                if (u.optString("name", "").length() > 0) rec.put("name", u.getString("name"));
                if (u.optString("tenant_id", "").length() > 0) {
                    rec.put("tenant_id", u.getString("tenant_id"));
                    rec.put("is_home", u.optBoolean("is_home"));
                }
                int ct = u.optInt("chatter_type", 0);
                if (ct > 0) rec.put("chatter_type", ct);
                rec.put("is_resigned", u.optBoolean("is_resigned"));
                // append-only: 明细字段只补空或替换脏值, 不覆盖已有有效值(离职清空后旧值得以保留)
                putIfEmpty(rec, "department",  u.optString("department", ""));
                putIfEmpty(rec, "email",       u.optString("email", ""));
                putIfEmpty(rec, "employee_id", u.optString("employee_id", ""));
                putIfEmpty(rec, "position",    u.optString("position", ""));
                putIfEmpty(rec, "leader",      u.optString("leader", ""));
                putIfEmpty(rec, "phone",       u.optString("phone", ""));
                putIfEmpty(rec, "nickname",    u.optString("nickname", ""));
                putIfEmpty(rec, "company",     u.optString("company", ""));
                rec.put(tsField, now);
                all.put(uid, rec);
            }
            writeAtomic(profilesJson, all.toString(1));
            ResignedArchive.update(profilesJson, all);
        }
        // 归档后推副本到模块进程，桌面「同事记录」才能读到
        ArchiveSync.pushProfiles();
        ArchiveSync.pushResigned();
        return updates.size();
    }

    /** 飞书 chatters.id 恒为 1~24 位十进制数字；过滤并发脏写产生的超长 hex 残片。 */
    public static boolean isValidNumericUid(String uid) {
        if (uid == null) return false;
        int len = uid.length();
        if (len == 0 || len > 24) return false;
        for (int i = 0; i < len; i++) {
            char c = uid.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /** profiles.json 顶层键校验：接受合法数字 UID 及 ProfileCapture 兜底的 name:<短姓名>。 */
    public static boolean isValidStoredKey(String key) {
        if (isValidNumericUid(key)) return true;
        if (key != null && key.startsWith("name:") && key.length() > 5 && key.length() <= 64) {
            return isPrintableText(key.substring(5));
        }
        return false;
    }

    /** 校验可打印文本（拒绝 UTF-8 替换符 \uFFFD 及 ASCII 控制字符）。 */
    static boolean isPrintableText(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\uFFFD' || c < 0x20 || c == 0x7F) return false;
        }
        return true;
    }

    /** 识别 Java 默认 Object.toString() 类名@哈希（如 GetUserProfileResponse$I18nVal@2606cbc）。 */
    static boolean isJavaObjectToString(String s) {
        if (s == null || s.indexOf('@') <= 0 || s.indexOf('.') <= 0) return false;
        return s.matches("^[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_$]+)+@[0-9a-fA-F]{4,}$");
    }

    static boolean isValidCompany(String s) {
        return isPrintableText(s) && s.length() <= 128 && !isJavaObjectToString(s);
    }

    static int parseChatterType(String raw) {
        if (raw == null) return 0;
        String t = raw.trim();
        if ("1".equals(t) || "USER".equalsIgnoreCase(t)) return 1;
        if ("2".equals(t) || "BOT".equalsIgnoreCase(t)) return 2;
        return 0;
    }

    static boolean isExcludedFromArchive(JSONObject row, String bucketTenant) {
        if (row == null) return false;
        if (parseChatterType(row.optString("chatter_type", "")) == 2) return true;
        String tenant = row.optString("tenant_id", "").trim();
        if (!ArchiveScope.validId(tenant)) return false;
        return !row.optBoolean("is_home", true) || (ArchiveScope.validId(bucketTenant) && !bucketTenant.equals(tenant));
    }

    static boolean hasColleagueEvidence(JSONObject row) {
        if (row == null || isExcludedFromArchive(row, "")) return false;
        if (row.optBoolean("is_resigned") || row.optBoolean("legacy_was_resigned")) return true;
        if (!row.optBoolean("is_home", true)) return false;
        if (parseChatterType(row.optString("chatter_type", "")) == 1
                || row.optLong("basic_verified_at", 0) > 0 || row.optLong("profile_verified_at", 0) > 0) return true;
        for (String field : new String[] {"department", "email", "employee_id", "position", "leader", "phone"}) {
            String value = row.optString(field, "").trim();
            if (isPrintableText(value) && !"null".equalsIgnoreCase(value)) return true;
        }
        return false;
    }

    /** 清理历史 profiles.json 中非法/拼串垃圾键及损坏的公司名字段，返回清理条目数。 */
    public static int pruneCorruptedEntries(JSONObject all) {
        if (all == null) return 0;
        List<String> badKeys = new ArrayList<String>();
        int cleaned = 0;
        Iterator<String> it = all.keys();
        while (it.hasNext()) {
            String k = it.next();
            JSONObject rec = all.optJSONObject(k);
            if (!isValidStoredKey(k) || rec == null) {
                badKeys.add(k);
                continue;
            }
            String comp = rec.optString("company", "");
            if (!comp.isEmpty() && !isValidCompany(comp)) {
                rec.remove("company");
                cleaned++;
            }
        }
        for (int i = 0; i < badKeys.size(); i++) {
            all.remove(badKeys.get(i));
            cleaned++;
        }
        return cleaned;
    }

    // ── 只补空(或覆盖历史乱码值), 保留已有有效非空 ──
    static void putIfEmpty(JSONObject o, String k, String v) {
        if (v == null || v.isEmpty() || !isPrintableText(v)) return;
        String cur = o.optString(k, "");
        if (cur != null && !cur.isEmpty() && isPrintableText(cur)) return;
        try { o.put(k, v); } catch (Throwable ignored) {}
    }

    // ── protobuf wire-format(仅需的部分) ─────────────────────────────
    // varint: 返回 {value, newPos}
    static long[] varint(byte[] b, int pos) {
        long r = 0; int shift = 0;
        while (pos < b.length) {
            int x = b[pos++] & 0xff;
            r |= ((long) (x & 0x7f)) << shift;
            if ((x & 0x80) == 0) break;
            shift += 7;
        }
        return new long[]{ r, pos };
    }

    // 顶层遍历: 收集所有 field 3(section)的 3.1=标识 -> 3.7=值JSON
    static void collectSections(byte[] b, HashMap<String, String> out) {
        int i = 0, n = b.length;
        while (i < n) {
            long[] kv = varint(b, i); int key = (int) kv[0]; i = (int) kv[1];
            int fn = key >>> 3, wt = key & 7;
            if (wt == 0) { i = (int) varint(b, i)[1]; }
            else if (wt == 2) {
                long[] l = varint(b, i); i = (int) l[1]; int len = (int) l[0];
                if (len < 0 || i + len > n) break;
                if (fn == 3) {
                    String sid = subStr(b, i, i + len, 1);
                    String val = subStr(b, i, i + len, 7);
                    if (sid != null && val != null && !out.containsKey(sid)) out.put(sid, val);
                }
                i += len;
            }
            else if (wt == 5) i += 4;
            else if (wt == 1) i += 8;
            else break;
        }
    }

    // 公司名: field 1 -> field 3 -> field 1 (string)，校验合法可打印文本防止误解嵌套 protobuf
    static String companyName(byte[] b) {
        int[] f1 = subRange(b, 0, b.length, 1);
        if (f1 == null) return null;
        int[] f13 = subRange(b, f1[0], f1[0] + f1[1], 3);
        if (f13 == null) return null;
        String cn = subStr(b, f13[0], f13[0] + f13[1], 1);
        if (cn == null) return null;
        String cleaned = clean(cn);
        return isValidCompany(cleaned) ? cleaned : null;
    }

    // 在 [start,end) 内找 field 号为 field 的 wt2 字段, 返回其字符串值; 无则 null
    static String subStr(byte[] b, int start, int end, int field) {
        int[] r = subRange(b, start, end, field);
        if (r == null) return null;
        try { return new String(b, r[0], r[1], "UTF-8"); } catch (Throwable t) { return null; }
    }
    // 在 [start,end) 内找 field 号为 field 的 wt2 字段, 返回 {payloadOffset, payloadLen}; 无则 null
    static int[] subRange(byte[] b, int start, int end, int field) {
        int i = start;
        while (i < end) {
            long[] kv = varint(b, i); int key = (int) kv[0]; i = (int) kv[1];
            int fn = key >>> 3, wt = key & 7;
            if (wt == 0) { i = (int) varint(b, i)[1]; }
            else if (wt == 2) {
                long[] l = varint(b, i); i = (int) l[1]; int len = (int) l[0];
                if (len < 0 || i + len > end) return null;
                if (fn == field) return new int[]{ i, len };
                i += len;
            }
            else if (wt == 5) i += 4;
            else if (wt == 1) i += 8;
            else break;
        }
        return null;
    }

    // 去掉双向排版控制符(‎/‏/‪-‮ 等不可见字符), 与 ProfileCapture 一致
    static String clean(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]", "").trim();
    }

    // ── 值化简: 3.7 / field_orders 的 JSON 值 -> 可读文本 ──
    public static String flat(String js) {
        if (js == null || js.isEmpty()) return "";
        String out = "";
        try {
            JSONObject o = new JSONObject(js);
            if (o.has("department_paths")) {         // 部门: 多路径 -> "总部/研发中心/软件组 ; ..."
                JSONArray ps = o.optJSONArray("department_paths");
                StringBuilder all = new StringBuilder();
                if (ps != null) {
                    for (int i = 0; i < ps.length(); i++) {
                        JSONObject pathObj = ps.optJSONObject(i);
                        JSONArray nodes = pathObj == null ? null : pathObj.optJSONArray("department_nodes");
                        StringBuilder one = new StringBuilder();
                        if (nodes != null) {
                            for (int j = 0; j < nodes.length(); j++) {
                                JSONObject node = nodes.optJSONObject(j);
                                String nm = node == null ? null : dv(node.optJSONObject("department_name"));
                                if (nm == null || nm.isEmpty()) nm = node == null ? null : clean(node.optString("department_name", ""));
                                if (nm != null && !nm.isEmpty()) {
                                    if (one.length() > 0) one.append('/');
                                    one.append(nm);
                                }
                            }
                        }
                        if (one.length() > 0) {
                            if (all.length() > 0) all.append(" ; ");
                            all.append(one);
                        }
                    }
                }
                out = clean(all.toString());
            } else if (o.has("text_list")) {
                out = joinJsonArrayText(o.optJSONArray("text_list"), "text");
            } else if (o.has("href_list")) {
                out = joinJsonArrayText(o.optJSONArray("href_list"), "title");
            } else if (o.has("title")) {
                out = clean(dv(o.optJSONObject("title")));
                if (out.isEmpty()) out = clean(o.optString("title", ""));
            } else if (o.has("text")) {
                out = clean(dv(o.optJSONObject("text")));
                if (out.isEmpty()) out = clean(o.optString("text", ""));
            } else if (o.has("number")) {
                String num = clean(o.optString("number", ""));
                String cc = clean(o.optString("country_code", ""));
                if (!num.isEmpty()) {
                    out = (!cc.isEmpty() && !num.startsWith("+") && !num.startsWith(cc))
                            ? (cc + " " + num) : num;
                }
            } else if (o.has("phone_number")) {
                out = clean(o.optString("phone_number", ""));
            } else if (o.has("default_val") || o.has("i18n_vals")) {
                out = clean(dv(o));
            } else {
                out = "";
            }
        } catch (Throwable t) {
            out = clean(js);
        }
        return isPrintableText(out) ? out : "";
    }

    private static String joinJsonArrayText(JSONArray arr, String nestedKey) {
        if (arr == null || arr.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            Object item = arr.opt(i);
            String val = "";
            if (item instanceof JSONObject) {
                JSONObject jo = (JSONObject) item;
                JSONObject nested = jo.optJSONObject(nestedKey);
                if (nested != null) val = clean(dv(nested));
                if (val.isEmpty()) val = clean(dv(jo));
                if (val.isEmpty()) val = clean(jo.optString(nestedKey, ""));
            } else if (item instanceof String) {
                val = clean((String) item);
            }
            if (!val.isEmpty()) {
                if (sb.length() > 0) sb.append(" / ");
                sb.append(val);
            }
        }
        return sb.toString();
    }

    static String dv(JSONObject x) {
        if (x == null) return null;
        JSONObject i18n = x.optJSONObject("i18n_vals");
        if (i18n != null) {
            for (String lang : new String[] {"zh_cn", "zh-cn", "zh_CN", "zh_hk", "zh_tw"}) {
                String v = clean(i18n.optString(lang, ""));
                if (!v.isEmpty()) return v;
            }
        }
        String def = clean(x.optString("default_val", ""));
        if (!def.isEmpty()) return def;
        if (i18n != null) {
            Iterator<String> it = i18n.keys();
            while (it.hasNext()) {
                String v = clean(i18n.optString(it.next(), ""));
                if (!v.isEmpty()) return v;
            }
        }
        return null;
    }

    // ── 工具 ──
    static byte[] hex(String s) {
        if (s == null || (s.length() & 1) != 0) return null;
        int n = s.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16);
            int lo = Character.digit(s.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            b[i] = (byte) ((hi << 4) | lo);
        }
        return b;
    }

    // 从一行 JSONL 里廉价抠出 "key":"value" 的 value(避免 pass1 全量解析 hex)
    static String quickField(String line, String key) {
        String pat = "\"" + key + "\":\"";
        int i = line.indexOf(pat);
        if (i < 0) return null;
        i += pat.length();
        int j = line.indexOf('"', i);
        if (j < 0) return null;
        return line.substring(i, j);
    }

    static BufferedReader reader(File f) throws Exception {
        return new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
    }
    static String readFile(File f) throws Exception {
        FileInputStream is = new FileInputStream(f);
        byte[] b = new byte[(int) f.length()];
        int off = 0, r; while (off < b.length && (r = is.read(b, off, b.length - off)) > 0) off += r;
        is.close(); return new String(b, 0, off, "UTF-8");
    }
    // 原子写: 先写 .tmp 再 rename, 防写一半崩溃留下坏 JSON
    static void writeAtomic(File f, String s) throws Exception {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        FileOutputStream os = new FileOutputStream(tmp);
        os.write(s.getBytes("UTF-8")); os.flush();
        os.getFD().sync(); os.close();
        if (!tmp.renameTo(f)) { // rename 失败兜底直接写
            FileOutputStream o2 = new FileOutputStream(f);
            o2.write(s.getBytes("UTF-8")); o2.flush(); o2.close();
            tmp.delete();
        }
        f.setReadable(true, false);
    }
}
