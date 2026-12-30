package com.chekayo.feishuantirecall;

import java.io.File;
import org.json.JSONObject;

/** 独立于旧配置格式的定时选项；桌面权威设置经既有鉴权 Provider 同步。 */
public final class ArchiveOptions {
    public static final int DEFAULT_MINUTES = 60;
    public static final int MAX_MINUTES = 10080;
    public final boolean enabled;
    public final int minutes;
    public ArchiveOptions(boolean enabled, int minutes) {
        if (minutes < 1 || minutes > MAX_MINUTES) throw new IllegalArgumentException("频率必须为 1 至 10080 分钟");
        this.enabled = enabled; this.minutes = minutes;
    }
    static ArchiveOptions read(File files) {
        try {
            JSONObject value = ArchiveScopeStore.read(new File(files, "archive_options.json"));
            return new ArchiveOptions(value.optBoolean("enabled", false), value.optInt("minutes", DEFAULT_MINUTES));
        } catch (Exception ignored) { return new ArchiveOptions(false, DEFAULT_MINUTES); }
    }
    static void save(File files, ArchiveOptions options) throws Exception {
        ArchiveScopeStore.write(new File(files, "archive_options.json"),
                new JSONObject().put("enabled", options.enabled).put("minutes", options.minutes).toString());
    }
    public long intervalMillis() { return minutes * 60_000L; }
    public boolean due(String owner, String previousOwner, long now, long previousStart) {
        return enabled && (!owner.equals(previousOwner) || now < previousStart || now - previousStart >= intervalMillis());
    }
}
