package com.chekayo.feishuantirecall;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 组织动态引擎（严格按账号/企业隔离）：
 * - 首次完整快路径建立基线（baselineComplete），只记录当前快照不刷屏；
 * - 基线建立后追踪 4 类真实变动：离职（resigned）、新入职（joined）、调岗（dept_changed）、职务变动（position_changed）；
 * - 部门/职务从空值首次补齐不计为变动，防止慢路径补全或旧档导入产生误报。
 */
public final class EmploymentEvents {
    public static final String TYPE_RESIGNED = "resigned";
    public static final String TYPE_JOINED = "joined";
    public static final String TYPE_DEPT_CHANGED = "dept_changed";
    public static final String TYPE_POSITION_CHANGED = "position_changed";

    static final int MAX_EVENTS = 500;

    public static final class PendingSummary {
        public final List<Long> ids;
        public final int total;
        public final int resigned;
        public final int joined;
        public final int deptChanged;
        public final int positionChanged;

        PendingSummary(List<Long> ids, int resigned, int joined, int deptChanged, int positionChanged) {
            this.ids = ids;
            this.total = ids.size();
            this.resigned = resigned;
            this.joined = joined;
            this.deptChanged = deptChanged;
            this.positionChanged = positionChanged;
        }

        public boolean isEmpty() { return total == 0; }

        public String bannerText() {
            if (total <= 0) return "";
            int changeCount = deptChanged + positionChanged;
            int kinds = (resigned > 0 ? 1 : 0) + (joined > 0 ? 1 : 0) + (changeCount > 0 ? 1 : 0);
            if (kinds == 1) {
                if (resigned > 0) return "检测到 " + resigned + " 位新增离职成员 · 点击查看";
                if (joined > 0) return "检测到 " + joined + " 位新入职成员 · 点击查看";
                return "检测到 " + changeCount + " 条调岗/职务变动 · 点击查看";
            }
            StringBuilder sb = new StringBuilder("检测到 ");
            if (resigned > 0) sb.append(resigned).append(" 离职");
            if (changeCount > 0) {
                if (sb.length() > 4) sb.append(" · ");
                sb.append(changeCount).append(" 调岗");
            }
            if (joined > 0) {
                if (sb.length() > 4) sb.append(" · ");
                sb.append(joined).append(" 入职");
            }
            sb.append(" · 点击查看");
            return sb.toString();
        }
    }

    static boolean hasBaseline(File directory) {
        if (directory == null) return false;
        try {
            return ArchiveScopeStore.read(new File(directory, "archive_sync_meta.json"))
                    .optBoolean("baselineComplete", false);
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 实时写入 profiles.json 时观察离职与职务变化（部门变化与新入职在完整快路径结束后判定，避免中途多部门拼接误报）。 */
    static synchronized void observe(File profiles, JSONObject before, JSONObject after) throws Exception {
        File directory = profiles.getParentFile();
        JSONObject meta = ArchiveScopeStore.read(new File(directory, "archive_sync_meta.json"));
        if (!meta.optBoolean("baselineComplete", false)) return;
        JSONObject state = ArchiveScopeStore.read(new File(directory, "employment_events.json"));
        JSONArray events = ensureEvents(state);
        JSONObject states = ensureStates(state);
        boolean changed = false;
        long now = System.currentTimeMillis();
        Iterator<String> ids = after.keys();
        while (ids.hasNext()) {
            String id = ids.next();
            JSONObject row = after.optJSONObject(id);
            JSONObject old = before == null ? null : before.optJSONObject(id);
            if (!isLiveHuman(row)) continue;

            JSONObject prevState = readMemberState(states, id, old);
            boolean knownBefore = prevState != null;
            boolean prevResigned = knownBefore && prevState.optBoolean("resigned", false);
            boolean curResigned = row.optBoolean("is_resigned", false);
            String prevPos = knownBefore ? normalizeText(prevState.optString("position", "")) : "";
            String curPos = normalizeText(row.optString("position", ""));
            String prevDept = knownBefore ? normalizeDept(prevState.optString("dept", "")) : "";
            String curDept = normalizeDept(row.optString("department", ""));
            String name = displayName(row, old);

            if (knownBefore && !prevResigned && curResigned) {
                String beforeInfo = joinNonEmpty(prevDept.isEmpty() ? curDept : prevDept,
                        prevPos.isEmpty() ? curPos : prevPos);
                appendEvent(state, events, TYPE_RESIGNED, id, name, beforeInfo, "已离职", now);
                changed = true;
            } else if (knownBefore && !prevResigned && !curResigned
                    && !prevPos.isEmpty() && !curPos.isEmpty() && !prevPos.equals(curPos)) {
                appendEvent(state, events, TYPE_POSITION_CHANGED, id, name, prevPos, curPos, now);
                changed = true;
            }

            JSONObject nextState = new JSONObject();
            nextState.put("resigned", curResigned);
            String keptDept = !prevDept.isEmpty() ? prevDept : curDept;
            if (!keptDept.isEmpty()) nextState.put("dept", keptDept);
            String keptPos = !curPos.isEmpty() ? curPos : prevPos;
            if (!keptPos.isEmpty()) nextState.put("position", keptPos);
            if (prevState != null && prevState.optBoolean("roster_seen", false)) {
                nextState.put("roster_seen", true);
            }
            if (!sameState(states.opt(id), nextState)) {
                states.put(id, nextState);
                changed = true;
            }
        }
        if (changed) writeLedger(directory, state, events, states, now);
    }

    /**
     * 快路径（完整部门树 + 批量 MGET_CHATTERS）完成时调用：
     * - 首次建立基线：写入所有实时成员快照并置 baselineComplete=true，不触发任何历史刷屏事件；
     * - 后续快路径：在完整部门路径就绪后对比生成「新入职」与「调岗（部门变动）」事件，并刷新快照。
     */
    public static synchronized void completedFastPath(File profiles, JSONObject allProfiles,
                                                      Set<String> rosterIds, boolean cleanRoster) throws Exception {
        if (profiles == null) return;
        File directory = profiles.getParentFile();
        File metaFile = new File(directory, "archive_sync_meta.json");
        JSONObject meta = ArchiveScopeStore.read(metaFile);
        boolean hadBaseline = meta.optBoolean("baselineComplete", false);
        JSONObject snapshot = allProfiles != null ? allProfiles
                : (profiles.isFile() ? ArchiveScopeStore.read(profiles) : new JSONObject());
        JSONObject state = ArchiveScopeStore.read(new File(directory, "employment_events.json"));
        JSONArray events = ensureEvents(state);
        JSONObject states = ensureStates(state);
        long now = System.currentTimeMillis();
        boolean changed = false;

        Iterator<String> ids = snapshot.keys();
        while (ids.hasNext()) {
            String id = ids.next();
            JSONObject row = snapshot.optJSONObject(id);
            if (!isLiveHuman(row)) continue;

            boolean inRoster = rosterIds != null && rosterIds.contains(id);
            boolean curResigned = row.optBoolean("is_resigned", false);
            String curDept = normalizeDept(row.optString("department", ""));
            String curPos = normalizeText(row.optString("position", ""));
            String name = displayName(row, null);

            JSONObject prevState = readMemberState(states, id, null);
            boolean knownBefore = prevState != null;
            boolean seenInRosterBefore = knownBefore && prevState.optBoolean("roster_seen", false);
            boolean prevResigned = knownBefore && prevState.optBoolean("resigned", false);
            String prevDept = knownBefore ? normalizeDept(prevState.optString("dept", "")) : "";
            String prevPos = knownBefore ? normalizeText(prevState.optString("position", "")) : "";

            if (hadBaseline && cleanRoster) {
                if (!seenInRosterBefore && inRoster && !curResigned) {
                    String afterInfo = joinNonEmpty(curDept, curPos);
                    appendEvent(state, events, TYPE_JOINED, id, name, "", afterInfo, now);
                    changed = true;
                } else if (seenInRosterBefore && !prevResigned && !curResigned
                        && inRoster && !prevDept.isEmpty() && !curDept.isEmpty() && !prevDept.equals(curDept)) {
                    appendEvent(state, events, TYPE_DEPT_CHANGED, id, name, prevDept, curDept, now);
                    changed = true;
                }
            }

            JSONObject nextState = new JSONObject();
            nextState.put("resigned", curResigned);
            String finalDept = !curDept.isEmpty() ? curDept : prevDept;
            if (!finalDept.isEmpty()) nextState.put("dept", finalDept);
            String finalPos = !curPos.isEmpty() ? curPos : prevPos;
            if (!finalPos.isEmpty()) nextState.put("position", finalPos);
            nextState.put("roster_seen", seenInRosterBefore || inRoster || !hadBaseline);
            if (!sameState(states.opt(id), nextState)) {
                states.put(id, nextState);
                changed = true;
            }
        }

        if (changed) writeLedger(directory, state, events, states, now);

        if (cleanRoster || !hadBaseline) {
            if (cleanRoster) {
                meta.put("baselineComplete", true);
                meta.put("lastSuccess", now);
                meta.put("lastFastPathAt", now);
                meta.put("fastPathComplete", true);
            } else {
                meta.put("lastFastPathAt", now);
            }
            ArchiveScopeStore.write(metaFile, meta.toString());
        }
    }

    /** 兼容单测及简化调用：直接标记基线完成并建立初始快照。 */
    public static synchronized void completed(File profiles, boolean success) throws Exception {
        if (!success || profiles == null) return;
        File directory = profiles.getParentFile();
        File metaFile = new File(directory, "archive_sync_meta.json");
        JSONObject meta = ArchiveScopeStore.read(metaFile);
        boolean hadBaseline = meta.optBoolean("baselineComplete", false);
        long now = System.currentTimeMillis();
        if (!hadBaseline && profiles.isFile()) {
            JSONObject snapshot = ArchiveScopeStore.read(profiles);
            JSONObject state = ArchiveScopeStore.read(new File(directory, "employment_events.json"));
            JSONArray events = ensureEvents(state);
            JSONObject states = ensureStates(state);
            boolean changed = false;
            Iterator<String> ids = snapshot.keys();
            while (ids.hasNext()) {
                String id = ids.next();
                JSONObject row = snapshot.optJSONObject(id);
                if (!isLiveHuman(row)) continue;
                JSONObject nextState = new JSONObject();
                nextState.put("resigned", row.optBoolean("is_resigned", false));
                String dept = normalizeDept(row.optString("department", ""));
                if (!dept.isEmpty()) nextState.put("dept", dept);
                String pos = normalizeText(row.optString("position", ""));
                if (!pos.isEmpty()) nextState.put("position", pos);
                nextState.put("roster_seen", true);
                if (!sameState(states.opt(id), nextState)) {
                    states.put(id, nextState);
                    changed = true;
                }
            }
            if (changed) writeLedger(directory, state, events, states, now);
        }
        meta.put("baselineComplete", true);
        meta.put("lastSuccess", now);
        meta.put("lastFastPathAt", now);
        meta.put("fastPathComplete", true);
        ArchiveScopeStore.write(metaFile, meta.toString());
    }

    static synchronized List<Long> pending(File directory) throws Exception {
        return pendingSummary(directory).ids;
    }

    public static synchronized PendingSummary pendingSummary(File directory) throws Exception {
        List<Long> ids = new ArrayList<Long>();
        int resigned = 0, joined = 0, dept = 0, position = 0;
        if (directory != null) {
            JSONArray events = ArchiveScopeStore.read(new File(directory, "employment_events.json")).optJSONArray("events");
            if (events != null) {
                for (int i = 0; i < events.length(); i++) {
                    JSONObject event = events.optJSONObject(i);
                    if (event == null || event.optBoolean("acknowledged", false)) continue;
                    ids.add(event.optLong("event_id"));
                    String type = normalizeEventType(event.optString("type", TYPE_RESIGNED));
                    if (TYPE_JOINED.equals(type)) joined++;
                    else if (TYPE_DEPT_CHANGED.equals(type)) dept++;
                    else if (TYPE_POSITION_CHANGED.equals(type)) position++;
                    else resigned++;
                }
            }
        }
        return new PendingSummary(ids, resigned, joined, dept, position);
    }

    /** 按时间倒序读取某目录下的组织动态事件。 */
    public static synchronized List<JSONObject> loadEvents(File directory) {
        List<JSONObject> list = new ArrayList<JSONObject>();
        if (directory == null) return list;
        try {
            JSONArray events = ArchiveScopeStore.read(new File(directory, "employment_events.json")).optJSONArray("events");
            if (events == null) return list;
            for (int i = events.length() - 1; i >= 0; i--) {
                JSONObject e = events.optJSONObject(i);
                if (e != null) list.add(new JSONObject(e.toString()));
            }
        } catch (Exception ignored) { }
        return list;
    }

    /** 按时间倒序读取指定成员的个人变动履历。 */
    public static synchronized List<JSONObject> loadEventsForMember(File directory, String memberId) {
        if (directory == null || memberId == null || memberId.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String target = memberId.trim();
        List<JSONObject> all = loadEvents(directory);
        List<JSONObject> matched = new ArrayList<JSONObject>();
        for (JSONObject e : all) {
            if (target.equals(e.optString("member_id", ""))) matched.add(e);
        }
        return matched;
    }

    static synchronized void acknowledge(File directory, List<Long> ids) throws Exception {
        if (directory == null || ids == null || ids.isEmpty()) return;
        File file = new File(directory, "employment_events.json");
        JSONObject state = ArchiveScopeStore.read(file);
        JSONArray events = state.optJSONArray("events");
        if (events == null) return;
        boolean changed = false;
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event != null && ids.contains(event.optLong("event_id")) && !event.optBoolean("acknowledged")) {
                event.put("acknowledged", true);
                changed = true;
            }
        }
        if (changed) ArchiveScopeStore.write(file, state.toString());
    }

    public static synchronized void acknowledgeAll(File directory) throws Exception {
        if (directory == null) return;
        File file = new File(directory, "employment_events.json");
        JSONObject state = ArchiveScopeStore.read(file);
        JSONArray events = state.optJSONArray("events");
        if (events == null) return;
        boolean changed = false;
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event != null && !event.optBoolean("acknowledged")) {
                event.put("acknowledged", true);
                changed = true;
            }
        }
        if (changed) ArchiveScopeStore.write(file, state.toString());
    }

    static synchronized long[] acknowledged(File directory) throws Exception {
        JSONArray events = ArchiveScopeStore.read(new File(directory, "employment_events.json")).optJSONArray("events");
        List<Long> ids = new ArrayList<Long>();
        if (events != null) {
            for (int i = 0; i < events.length(); i++) {
                JSONObject event = events.optJSONObject(i);
                if (event != null && event.optBoolean("acknowledged")) ids.add(event.optLong("event_id"));
            }
        }
        long[] result = new long[ids.size()];
        for (int i = 0; i < result.length; i++) result[i] = ids.get(i);
        return result;
    }

    static JSONObject mergeReplica(JSONObject current, JSONObject incoming) throws Exception {
        java.util.TreeMap<Long, JSONObject> merged = new java.util.TreeMap<Long, JSONObject>();
        for (JSONObject state : new JSONObject[] {current, incoming}) {
            JSONArray events = state.optJSONArray("events");
            if (events == null) continue;
            for (int i = 0; i < events.length(); i++) {
                JSONObject event = events.optJSONObject(i);
                if (event == null) continue;
                long id = event.optLong("event_id");
                JSONObject old = merged.get(id);
                if (old != null && old.optBoolean("acknowledged")) event.put("acknowledged", true);
                merged.put(id, event);
            }
        }
        JSONObject result = incoming.optLong("modified_at") >= current.optLong("modified_at") ? incoming : current;
        JSONArray bounded = new JSONArray();
        int skip = Math.max(0, merged.size() - MAX_EVENTS);
        for (JSONObject event : merged.values()) {
            if (skip > 0) { skip--; continue; }
            bounded.put(event);
        }
        result.put("events", bounded);
        result.put("sequence", Math.max(current.optLong("sequence"), incoming.optLong("sequence")));
        return result;
    }

    public static String normalizeEventType(String raw) {
        if (TYPE_JOINED.equals(raw) || TYPE_DEPT_CHANGED.equals(raw) || TYPE_POSITION_CHANGED.equals(raw)) {
            return raw;
        }
        return TYPE_RESIGNED;
    }

    public static String eventTypeLabel(String type) {
        String norm = normalizeEventType(type);
        if (TYPE_JOINED.equals(norm)) return "入职";
        if (TYPE_DEPT_CHANGED.equals(norm)) return "调岗";
        if (TYPE_POSITION_CHANGED.equals(norm)) return "职务";
        return "离职";
    }

    private static JSONArray ensureEvents(JSONObject state) {
        JSONArray events = state.optJSONArray("events");
        return events != null ? events : new JSONArray();
    }

    private static JSONObject ensureStates(JSONObject state) {
        JSONObject states = state.optJSONObject("last_states");
        return states != null ? states : new JSONObject();
    }

    private static boolean isLiveHuman(JSONObject row) {
        return row != null && row.has("is_resigned") && row.optInt("chatter_type", 0) != 2 && !isLegacyOnly(row);
    }

    private static JSONObject readMemberState(JSONObject states, String id, JSONObject fallbackOld) {
        if (states.has(id)) {
            Object raw = states.opt(id);
            if (raw instanceof JSONObject) return (JSONObject) raw;
            if (raw instanceof Boolean) {
                try {
                    JSONObject obj = new JSONObject().put("resigned", ((Boolean) raw).booleanValue())
                            .put("roster_seen", true);
                    if (fallbackOld != null && !isLegacyOnly(fallbackOld)) {
                        String dept = normalizeDept(fallbackOld.optString("department", ""));
                        if (!dept.isEmpty()) obj.put("dept", dept);
                        String pos = normalizeText(fallbackOld.optString("position", ""));
                        if (!pos.isEmpty()) obj.put("position", pos);
                    }
                    return obj;
                } catch (Exception ignored) { }
            }
        }
        if (fallbackOld != null && isLiveHuman(fallbackOld)) {
            try {
                JSONObject obj = new JSONObject().put("resigned", fallbackOld.optBoolean("is_resigned", false));
                String dept = normalizeDept(fallbackOld.optString("department", ""));
                if (!dept.isEmpty()) obj.put("dept", dept);
                String pos = normalizeText(fallbackOld.optString("position", ""));
                if (!pos.isEmpty()) obj.put("position", pos);
                return obj;
            } catch (Exception ignored) { }
        }
        return null;
    }

    private static void appendEvent(JSONObject state, JSONArray events, String type, String memberId,
                                    String memberName, String before, String after, long now) throws Exception {
        long sequence = state.optLong("sequence", 0) + 1;
        state.put("sequence", sequence);
        JSONObject ev = new JSONObject();
        ev.put("event_id", sequence);
        ev.put("type", type);
        ev.put("member_id", memberId);
        if (memberName != null && !memberName.isEmpty()) ev.put("member_name", memberName);
        if (before != null && !before.isEmpty()) ev.put("before", before);
        if (after != null && !after.isEmpty()) ev.put("after", after);
        ev.put("at", now);
        ev.put("acknowledged", false);
        events.put(ev);
    }

    private static void writeLedger(File directory, JSONObject state, JSONArray events,
                                    JSONObject states, long now) throws Exception {
        JSONArray bounded = new JSONArray();
        for (int i = Math.max(0, events.length() - MAX_EVENTS); i < events.length(); i++) {
            bounded.put(events.get(i));
        }
        state.put("events", bounded);
        state.put("last_states", states);
        state.put("modified_at", now);
        ArchiveScopeStore.write(new File(directory, "employment_events.json"), state.toString());
    }

    private static boolean sameState(Object existing, JSONObject next) {
        return existing instanceof JSONObject && existing.toString().equals(next.toString());
    }

    private static String normalizeText(String raw) {
        return raw == null ? "" : raw.trim().replaceAll("\\s+", " ");
    }

    private static String normalizeDept(String raw) {
        String s = normalizeText(raw);
        if (s.isEmpty()) return "";
        String[] parts = s.split("\\s*;\\s*");
        if (parts.length <= 1) return s;
        List<String> sorted = new ArrayList<String>();
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty() && !sorted.contains(t)) sorted.add(t);
        }
        Collections.sort(sorted);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) sb.append(" ; ");
            sb.append(sorted.get(i));
        }
        return sb.toString();
    }

    private static String displayName(JSONObject row, JSONObject old) {
        String n = row == null ? "" : row.optString("name", "").trim();
        if (n.isEmpty() && old != null) n = old.optString("name", "").trim();
        return n;
    }

    private static String joinNonEmpty(String a, String b) {
        if (a == null || a.isEmpty()) return b == null ? "" : b;
        if (b == null || b.isEmpty()) return a;
        return a + " · " + b;
    }

    /** 仅来自旧档案导入且尚未经实时接口核验的记录，不作为实时组织动态基线。 */
    private static boolean isLegacyOnly(JSONObject row) {
        return row != null && row.optLong("legacy_imported_at", 0) > 0
                && row.optLong("api_at", 0) <= 0 && row.optLong("basic_verified_at", 0) <= 0;
    }

    private EmploymentEvents() { }
}
