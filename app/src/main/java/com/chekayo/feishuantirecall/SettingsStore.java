package com.chekayo.feishuantirecall;

import java.io.File;
import org.json.JSONObject;

final class SettingsStore {
    private SettingsStore() { }

    static JSONObject read(File file) throws Exception {
        if (file == null || !file.exists()) return null;
        JSONObject settings = new JSONObject(Config.read(file));
        if (settings.optLong("updatedAt", 0) <= 0) settings.put("updatedAt", file.lastModified());
        return settings;
    }

    static boolean save(File cfgFile, String data) {
        try {
            if (cfgFile == null) return false;
            if ("{}".equals(data)) return false;
            Config.write(cfgFile, data);
            return true;
        } catch (Exception failure) {
            android.util.Log.w("FeishuKit", "配置写入失败", failure);
            return false;
        }
    }
}
