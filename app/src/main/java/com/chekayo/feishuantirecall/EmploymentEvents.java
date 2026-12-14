package com.chekayo.feishuantirecall;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** 仅明确的状态变化产生事件。首次完整基线不把历史离职批量当作新增。 */
public final class EmploymentEvents {
    static final int MAX_EVENTS = 500;
    static synchronized void observe(File profiles, JSONObject before, JSONObject after) throws Exception {
        File directory = profiles.getParentFile();
        JSONObject meta = ArchiveScopeStore.read(new File(directory, "archive_sync_meta.json"));
        if (!meta.optBoolean("baselineComplete", false)) return;
        JSONObject state = ArchiveScopeStore.read(new File(directory, "employment_events.json"));
        JSONArray events = state.optJSONArray("events"); if (events == null) events = new JSONArray();
        JSONObject states = state.optJSONObject("last_states"); if (states == null) states = new JSONObject();
        boolean changed = false;
        java.util.Iterator<String> ids = after.keys();
        while (ids.hasNext()) {
            String id = ids.next(); JSONObject row = after.optJSONObject(id), old = before.optJSONObject(id);
            if (row == null || !row.has("is_resigned") || row.optInt("chatter_type", 0) == 2) continue;
            if (isLegacyOnly(row)) continue;
            boolean resigned = row.optBoolean("is_resigned");
            boolean liveOld = old != null && old.has("is_resigned") && !isLegacyOnly(old);
            boolean knownBefore = states.has(id) || liveOld;
            boolean previous = states.has(id) ? states.optBoolean(id) : liveOld && old.optBoolean("is_resigned", false);
            if (!states.has(id) || states.optBoolean(id) != resigned) { states.put(id, resigned); changed = true; }
            // The event ledger is persisted first. Retrying a failed profile write cannot duplicate an event.
            // 扩大组织遍历范围后首次发现的历史离职成员也只建档，不能冒充新离职。
            if (!knownBefore || !resigned || previous) continue;
            long sequence = state.optLong("sequence", 0) + 1;
            state.put("sequence", sequence);
            events.put(new JSONObject().put("event_id", sequence).put("member_id", id)
                    .put("at", System.currentTimeMillis()).put("acknowledged", false));
            changed = true;
        }
        if (changed) {
            JSONArray bounded = new JSONArray();
            for (int i = Math.max(0, events.length() - MAX_EVENTS); i < events.length(); i++) bounded.put(events.get(i));
            state.put("events", bounded).put("last_states", states).put("modified_at", System.currentTimeMillis());
            ArchiveScopeStore.write(new File(directory, "employment_events.json"), state.toString());
        }
    }
    public static void completed(File profiles, boolean success) throws Exception {
        if (!success) return;
        File file = new File(profiles.getParentFile(), "archive_sync_meta.json");
        JSONObject meta = ArchiveScopeStore.read(file);
        meta.put("baselineComplete", true).put("lastSuccess", System.currentTimeMillis());
        ArchiveScopeStore.write(file, meta.toString());
    }
    static synchronized List<Long> pending(File directory) throws Exception {
        JSONArray events = ArchiveScopeStore.read(new File(directory, "employment_events.json")).optJSONArray("events");
        List<Long> result = new ArrayList<Long>();
        if (events != null) for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event != null && !event.optBoolean("acknowledged", false)) result.add(event.optLong("event_id"));
        }
        return result;
    }
    static synchronized void acknowledge(File directory, List<Long> ids) throws Exception {
        File file = new File(directory, "employment_events.json");
        JSONObject state = ArchiveScopeStore.read(file); JSONArray events = state.optJSONArray("events");
        if (events == null) return;
        boolean changed = false;
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event != null && ids.contains(event.optLong("event_id")) && !event.optBoolean("acknowledged")) {
                event.put("acknowledged", true); changed = true;
            }
        }
        if (changed) ArchiveScopeStore.write(file, state.toString());
    }
    static synchronized long[] acknowledged(File directory) throws Exception {
        JSONArray events = ArchiveScopeStore.read(new File(directory, "employment_events.json")).optJSONArray("events");
        List<Long> ids = new ArrayList<Long>();
        if (events != null) for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event != null && event.optBoolean("acknowledged")) ids.add(event.optLong("event_id"));
        }
        long[] result = new long[ids.size()]; for (int i = 0; i < result.length; i++) result[i] = ids.get(i);
        return result;
    }
    static JSONObject mergeReplica(JSONObject current, JSONObject incoming) throws Exception {
        java.util.TreeMap<Long, JSONObject> merged = new java.util.TreeMap<Long, JSONObject>();
        for (JSONObject state : new JSONObject[] {current, incoming}) {
            JSONArray events = state.optJSONArray("events"); if (events == null) continue;
            for (int i = 0; i < events.length(); i++) {
                JSONObject event = events.optJSONObject(i); if (event == null) continue;
                long id = event.optLong("event_id"); JSONObject old = merged.get(id);
                if (old != null && old.optBoolean("acknowledged")) event.put("acknowledged", true);
                merged.put(id, event);
            }
        }
        JSONObject result = incoming.optLong("modified_at") >= current.optLong("modified_at") ? incoming : current;
        JSONArray bounded = new JSONArray(); int skip = Math.max(0, merged.size() - MAX_EVENTS);
        for (JSONObject event : merged.values()) { if (skip > 0) { skip--; continue; } bounded.put(event); }
        result.put("events", bounded).put("sequence", Math.max(current.optLong("sequence"), incoming.optLong("sequence")));
        return result;
    }
    /** 仅来自旧档案导入且尚未经实时接口核验的记录，不作为新离职提醒的实时基线。 */
    private static boolean isLegacyOnly(JSONObject row) {
        return row != null && row.optLong("legacy_imported_at", 0) > 0
                && row.optLong("api_at", 0) <= 0 && row.optLong("basic_verified_at", 0) <= 0;
    }
    private EmploymentEvents() { }
}
