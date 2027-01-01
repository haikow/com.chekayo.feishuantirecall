package com.chekayo.feishuantirecall;

import java.io.File;
import org.json.JSONObject;

/** 组织档案自动刷新调度配置；minutes = 0 表示仅手动刷新，1..10080 表示自动快路径间隔（默认 360 分钟 / 6 小时）。 */
public final class ArchiveOptions {
    public static final int MANUAL_ONLY = 0;
    public static final int DEFAULT_MINUTES = 360;
    public static final int MAX_MINUTES = 10080;

    public final int minutes;

    public ArchiveOptions(int minutes) {
        if (minutes < MANUAL_ONLY || minutes > MAX_MINUTES) {
            throw new IllegalArgumentException("频率必须为 0（仅手动）或 1 至 10080 分钟");
        }
        this.minutes = minutes;
    }

    public boolean isAutoEnabled() {
        return minutes > MANUAL_ONLY;
    }

    static ArchiveOptions read(File files) {
        try {
            File file = new File(files, "archive_options.json");
            if (!file.exists()) return new ArchiveOptions(DEFAULT_MINUTES);
            JSONObject value = ArchiveScopeStore.read(file);
            if (!value.has("minutes")) return new ArchiveOptions(DEFAULT_MINUTES);
            int mins = value.optInt("minutes", DEFAULT_MINUTES);
            if (mins < MANUAL_ONLY || mins > MAX_MINUTES) return new ArchiveOptions(DEFAULT_MINUTES);
            return new ArchiveOptions(mins);
        } catch (Exception ignored) {
            return new ArchiveOptions(DEFAULT_MINUTES);
        }
    }

    static void save(File files, ArchiveOptions options) throws Exception {
        ArchiveScopeStore.write(new File(files, "archive_options.json"),
                new JSONObject().put("minutes", options.minutes).toString());
    }

    public long intervalMillis() {
        return minutes * 60_000L;
    }

    public boolean due(String owner, String previousOwner, long now, long previousStart) {
        return isAutoEnabled()
                && (!owner.equals(previousOwner) || previousStart <= 0 || now < previousStart
                || now - previousStart >= intervalMillis());
    }

    public String formatInterval() {
        if (minutes == MANUAL_ONLY) return "仅手动刷新";
        if (minutes % 1440 == 0) return "每 " + (minutes / 1440) + " 天";
        if (minutes % 60 == 0) return "每 " + (minutes / 60) + " 小时";
        return "每 " + minutes + " 分钟";
    }

    public String formatSummary() {
        return formatInterval() + " · 默认 6 小时";
    }
}
