package com.chekayo.feishuantirecall;

import static com.chekayo.feishuantirecall.Config.*;

import org.json.JSONObject;
import java.util.Iterator;

/** 调用方在 Config 锁内读取或应用整组字段。 */
final class SettingsCodec {
    private SettingsCodec() { }

    static JSONObject values(long updatedAt) {
        try {
            JSONObject o = new JSONObject();
            o.put("schema", 1);
            o.put("updatedAt", updatedAt);
            o.put("antirecall", antirecall); o.put("resign", resign); o.put("antiread", antiread);
            o.put("diaglog", diaglog); o.put("keepkicked", keepkicked); o.put("leavenotify", leavenotify);
            o.put("notifarchive", notifarchive); o.put("dewatermark", dewatermark);
            o.put("downloadunlock", downloadunlock); o.put("restrictunlock", restrictunlock); o.put("pubdownload", pubdownload);
            o.put("screenshotnoaudit", screenshotnoaudit); o.put("forcescreenshot", forcescreenshot); o.put("noauditall", noauditall);
            o.put("pubdownloadSubdir", pubdownloadSubdir); o.put("updatebanner", updatebanner); o.put("dismissedUpc", dismissedUpc);
            o.put("showRecallHint", showRecallHint);
            o.put("recallDisplayMode", recallDisplayMode);
            o.put("recallBorderColor", recallBorderColor);
            o.put("recallHintText", recallHintText);
            o.put("aiPeekMode", aiPeekMode);
            o.put("suppressAiQuotaToast", suppressAiQuotaToast);
            o.put("messageTimeAlways", messageTimeAlways);
            o.put("messageTimeFormatting", messageTimeFormatting);
            o.put("messageTimePattern", messageTimePattern);
            return o;
        } catch (Exception failure) { throw new IllegalStateException("无法读取配置项", failure); }
    }

    static JSONObject merge(JSONObject patch, long updatedAt) throws Exception {
        JSONObject current = values(updatedAt);
        boolean changed = false;
        Iterator<String> keys = patch.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if ("schema".equals(key) || "updatedAt".equals(key) || !current.has(key)) continue;
            Object old = current.get(key);
            Object value = patch.get(key);
            if (!(old instanceof Boolean && value instanceof Boolean)
                    && !(old instanceof String && value instanceof String)
                    && !(old instanceof Number && value instanceof Number
                    && ((Number) value).doubleValue() == ((Number) value).intValue())) {
                throw new IllegalArgumentException("配置项类型无效：" + key);
            }
            current.put(key, value);
            changed = true;
        }
        if (!changed) throw new IllegalArgumentException("没有有效配置项");
        current.put("updatedAt", Math.max(System.currentTimeMillis(), updatedAt + 1));
        return current;
    }

    static void validateBackup(JSONObject settings, long updatedAt) throws Exception {
        JSONObject merged = merge(settings, updatedAt);
        // 速览显示偏好与额度提示开关可省略。填写时仍由 merge 校验类型，缺省值由 applyFields 统一处理。
        merged.remove("aiPeekMode");
        merged.remove("suppressAiQuotaToast");
        Iterator<String> keys = merged.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!"updatedAt".equals(key) && !"schema".equals(key) && !settings.has(key))
                throw new IllegalArgumentException("备份缺少配置项：" + key);
        }
    }

    static void applyFields(JSONObject o) {
        antirecall = o.optBoolean("antirecall", true);
        resign = o.optBoolean("resign", false);
        antiread = o.optBoolean("antiread", false);
        diaglog = o.optBoolean("diaglog", false);
        keepkicked = o.optBoolean("keepkicked", false);
        leavenotify = o.optBoolean("leavenotify", false);
        notifarchive = o.optBoolean("notifarchive", false);
        dewatermark = o.optBoolean("dewatermark", false);
        downloadunlock = o.optBoolean("downloadunlock", false);
        restrictunlock = o.optBoolean("restrictunlock", false);
        pubdownload = o.optBoolean("pubdownload", false);
        screenshotnoaudit = o.optBoolean("screenshotnoaudit", false);
        forcescreenshot = o.optBoolean("forcescreenshot", false);
        noauditall = o.optBoolean("noauditall", false);
        pubdownloadSubdir = sanitizeSubdir(o.optString("pubdownloadSubdir", "Lark"));
        updatebanner = o.optBoolean("updatebanner", true);
        dismissedUpc = o.optInt("dismissedUpc", 0);
        showRecallHint = o.optBoolean("showRecallHint", true);
        recallDisplayMode = sanitizeRecallDisplayMode(o.optInt("recallDisplayMode", RECALL_MODE_COLOR));
        recallBorderColor = sanitizeRecallBorderColor(o.optString("recallBorderColor", DEFAULT_RECALL_BORDER_COLOR));
        recallHintText = sanitizeRecallHint(o.optString("recallHintText", "撤回了一条消息"));
        int peek = o.optInt("aiPeekMode", PEEK_FOLDED);
        aiPeekMode = peek == PEEK_NATIVE || peek == PEEK_HIDDEN ? peek : PEEK_FOLDED;
        suppressAiQuotaToast = o.optBoolean("suppressAiQuotaToast", false);
        messageTimeAlways = o.optBoolean("messageTimeAlways", false);
        messageTimeFormatting = o.optBoolean("messageTimeFormatting", false);
        messageTimePattern = sanitizeTimePattern(o.optString("messageTimePattern", MessageTimeFormat.DEFAULT));
    }
}
