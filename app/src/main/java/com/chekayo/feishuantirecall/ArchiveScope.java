package com.chekayo.feishuantirecall;

import java.io.File;
import org.json.JSONObject;

/** 档案所有者是来源应用、SDK 账号和当前企业；修订用于拒绝切号前的迟到任务。 */
public final class ArchiveScope {
    public final String source, account, tenant;
    public final long revision;
    public ArchiveScope(String source, String account, String tenant, long revision) {
        if (source == null || !source.matches("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")
                || !validId(account) || !validId(tenant) || revision < 0) throw new IllegalArgumentException("Invalid archive scope");
        this.source = source; this.account = account; this.tenant = tenant; this.revision = revision;
    }
    public static boolean validId(String id) {
        if (id == null || !id.matches("[0-9]{1,19}")) return false;
        try { return Long.parseLong(id) > 0; } catch (NumberFormatException ignored) { return false; }
    }
    public String key() { return source + ":" + account + ":" + tenant; }
    public boolean sameOwner(ArchiveScope other) { return other != null && key().equals(other.key()); }
    public boolean sameSession(ArchiveScope other) { return sameOwner(other) && revision == other.revision; }
    public File directory(File files) {
        return new File(files, "archive_v2/" + source + "/accounts/" + account + "/tenants/" + tenant);
    }
    JSONObject json() throws Exception {
        return new JSONObject().put("source", source).put("account", account).put("tenant", tenant).put("revision", revision);
    }
    static ArchiveScope from(JSONObject value) {
        try { return value == null ? null : new ArchiveScope(value.getString("source"), value.getString("account"),
                value.getString("tenant"), value.getLong("revision")); } catch (Exception ignored) { return null; }
    }
}
