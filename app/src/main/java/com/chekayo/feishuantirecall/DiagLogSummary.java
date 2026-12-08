package com.chekayo.feishuantirecall;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 只把已知事件转换为中文，原始快照另行保留；摘要不显示账号、正文、路径或地址。 */
final class DiagLogSummary {
    static final String ALL = "全部", ERRORS = "异常", TIME = "消息时间", RECALL = "防撤回",
            READ = "已读控制", ARCHIVE = "成员档案", SYSTEM = "运行状态";
    static final String[] FILTERS = {ALL, ERRORS, TIME, RECALL, READ, ARCHIVE, SYSTEM};
    private static final int MAX_GROUPS = 180;
    private static final Pattern STAMP = Pattern.compile("(?:\\d{4}[-/])?\\d{2}[-/]\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?");

    static final class Entry {
        final String key, category, title, description;
        final boolean error;
        String firstTime, lastTime;
        int count = 1;
        Entry(String key, String category, String title, String description, boolean error, String time) {
            this.key = key; this.category = category; this.title = title; this.description = description;
            this.error = error; firstTime = lastTime = time;
        }
        String times() { return lastTime.isEmpty() ? "时间未记录" : lastTime; }
    }

    static final class Report {
        final List<Entry> entries;
        private final List<Entry> allEntries;
        final int records, groups, duplicates, errors, omitted;
        Report(List<Entry> entries, int records, int groups, int errors) {
            this.allEntries = entries;
            this.entries = entries.size() > MAX_GROUPS ? new ArrayList<Entry>(entries.subList(0, MAX_GROUPS)) : entries;
            this.records = records; this.groups = groups; this.errors = errors;
            duplicates = Math.max(0, records - groups); omitted = Math.max(0, groups - this.entries.size());
        }
        List<Entry> select(String filter) {
            List<Entry> selected = new ArrayList<Entry>();
            for (Entry entry : allEntries) {
                if (ALL.equals(filter) || ERRORS.equals(filter) && entry.error || entry.category.equals(filter)) selected.add(entry);
                if (selected.size() >= MAX_GROUPS) break;
            }
            return selected;
        }
        String text(String filter) {
            StringBuilder out = new StringBuilder();
            for (Entry entry : select(filter)) {
                out.append(entry.times()).append(" · ").append(entry.category).append(" · ")
                        .append(entry.error ? "需关注" : "记录").append('\n')
                        .append(entry.title).append(entry.count > 1 ? "（共 " + entry.count + " 次）" : "")
                        .append('\n').append(entry.description).append("\n\n");
            }
            return out.length() == 0 ? "当前筛选下没有记录" : out.toString();
        }
    }

    static Report parse(String raw) {
        LinkedHashMap<String, Entry> map = new LinkedHashMap<String, Entry>(32, .75f, true);
        int records = 0, errors = 0;
        if (raw == null) raw = "";
        // 文件本身有大小上限；仅逐行解析，不执行任何日志里的内容。
        for (String source : raw.split("\\r?\\n")) {
            String line = source.trim();
            if (line.isEmpty() || "(暂无日志)".equals(line)) continue;
            if (line.startsWith("at ") || line.startsWith("Caused by:") || line.startsWith("... ")) continue;
            String time = "";
            Matcher stamp = STAMP.matcher(line);
            if (stamp.find() && stamp.start() < 24) {
                time = stamp.group(); line = line.substring(stamp.end()).replaceFirst("^[\\] :]+", "");
            }
            Entry entry = classify(line, time);
            records++; if (entry.error) errors++;
            Entry previous = map.get(entry.key);
            if (previous == null) map.put(entry.key, entry);
            else { previous.count++; previous.lastTime = time; }
        }
        List<Entry> entries = new ArrayList<Entry>(map.values());
        Collections.reverse(entries);
        int groups = entries.size();
        return new Report(entries, records, groups, errors);
    }

    private static Entry event(String code, String category, String title, String explanation, boolean error, String time) {
        return new Entry(code, category, title, explanation, error, time);
    }

    private static boolean contains(String line, String... words) {
        for (String word : words) if (line.contains(word)) return true;
        return false;
    }

    private static Entry classify(String line, String time) {
        String lower = line.toLowerCase(Locale.ROOT);
        boolean failure = contains(lower, "failed", "unavailable", "exception", "失败", "不可用", "未适配", "超时", "不唯一", "gave up");
        String reason = contains(lower, "nosuchmethod", "nosuchfield", "不唯一", "结构", "未适配") ? "接口结构与当前版本不匹配。"
                : contains(lower, "classnotfound", "linkage", "无法加载", "不可加载") ? "当前版本缺少所需组件。"
                : contains(lower, "timeout", "超时") ? "操作未在预期时间内返回。"
                : contains(lower, "securityexception", "permission", "权限") ? "调用被权限或访问限制阻止。"
                : "请切换原始日志查看具体原因；失败记录不代表整个模块失效。";
        String category = contains(lower, "时间锚点", "消息时间", "message.time", "time_tv") ? TIME
                : contains(lower, "archive", "档案", "通讯录", "组织采集", "profile", "resigned_all") ? ARCHIVE
                : contains(lower, "read_", "read-", "antiread", "已读", "会话滑动", "reaction") ? READ
                : contains(lower, "recall", "撤回", "message content", "message status", "message identity") ? RECALL : SYSTEM;

        if (contains(lower, "消息时间点击切换已命中"))
            return event("time.clicked", TIME, "时间点击切换已触发", "当前消息的时间切换入口实际收到点击。", false, time);
        if (contains(lower, "消息时间点击切换入口已安装"))
            return event("time.click.ready", TIME, "时间点击入口已安装", "已准备响应点击，实际切换仍需在消息行触发。", false, time);
        if (failure) {
            String operation = category.equals(TIME) ? "时间显示适配"
                    : category.equals(READ) ? "已读控制适配" : category.equals(ARCHIVE) ? "档案请求或同步"
                    : category.equals(RECALL) ? "防撤回适配" : "运行诊断";
            // 不合并不同失败原文；同一失败跨时间重复时合并，原因和原始证据仍保留。
            return event("error:" + line, category, operation + "遇到异常", reason, true, time);
        }
        if (TIME.equals(category)) {
            if (contains(lower, "首次绑定", "已命中", "绑定 time_tv 成功"))
                return event("time.bound", TIME, "消息时间控件已命中", "已在消息行找到时间控件并完成显示适配。", false, time);
            if (contains(lower, "hook 已安装", "候选 hook 已安装"))
                return event("time.installed", TIME, "消息时间绑定入口已安装", "入口已安装，等待真实消息行绑定。", false, time);
            if (contains(lower, "缓存: 命中", "缓存: 已保存"))
                return event("time.cache", TIME, "时间适配缓存已就绪", "已读取或保存当前宿主版本的适配信息。", false, time);
            if (contains(lower, "缓存", "扫描规则变化"))
                return event("time.cache.scan", TIME, "时间适配缓存需要更新", "将扫描当前版本的消息显示接口。", false, time);
            if (contains(lower, "扫描结束", "扫描完成"))
                return event("time.scanned", TIME, "时间接口扫描已结束", "已完成候选发现；扫描完成不等于已命中控件。", false, time);
            if (contains(lower, "候选", "getter", "工厂", "开始后台扫描"))
                return event("time.discover", TIME, "正在定位消息时间接口", "底层接口与方法签名已收起，可在原始日志查看。", false, time);
            return event("time.init", TIME, "消息时间功能初始化", "正在检查当前宿主的时间显示适配。", false, time);
        }
        if (contains(lower, "read_req")) {
            if (contains(lower, "清空(浏览", "暂存"))
                return event("read.suppressed", READ, "浏览已读回执已暂存", "观察到已读请求进入过滤路径；对端状态以实际验证为准。", false, time);
            if (contains(lower, "放行", "补报", "重放"))
                return event("read.forwarded", READ, "已读请求进入补报路径", "模块已放行或重放请求；日志不代表服务端已确认。", false, time);
            return event("read.observed", READ, "观察到已读请求", "已收起请求计数、会话标识与底层参数。", false, time);
        }
        if (READ.equals(category)) {
            if (contains(lower, "single", "manual-read", "单条已读"))
                return event("read.manual.ready", READ, "单条已读入口已准备", "已匹配菜单或请求结构，等待用户操作验证。", false, time);
            if (contains(lower, "swipe", "会话滑动", "settings"))
                return event("read.swipe.ready", READ, "侧滑已读设置已适配", "已发现原生设置或侧滑按钮入口。", false, time);
            if (contains(lower, "replay", "重放", "补报"))
                return event("read.replay.ready", READ, "已读补报通道已准备", "已找到宿主发送入口，尚不代表服务端已确认。", false, time);
            if (contains(lower, "matched", "installed", "已安装", "锚点"))
                return event("read.protocol.ready", READ, "已读协议入口已适配", "已匹配请求结构及回调，尚不代表服务端已确认；接口签名已收起。", false, time);
            return event("read.diagnostic:" + line, READ, "已读控制诊断记录", "该条细节保留在原始日志，摘要不显示底层参数。", false, time);
        }
        if (ARCHIVE.equals(category)) {
            String scope = contains(lower, "resigned") ? "离职档案" : contains(lower, "notif_archive") ? "通知存档" : "成员档案";
            if (contains(lower, "已确认", "已发送", "完成", "结束"))
                return event("archive.confirmed:" + scope, ARCHIVE, scope + "已处理", "本地写入或同步步骤已返回；接口采集结果需结合档案查看。", false, time);
            if (contains(lower, "找不到", "未就绪", "未确认", "暂不可用"))
                return event("archive.wait:" + scope, ARCHIVE, scope + "等待数据或同步", "当前步骤尚未取得文件或确认，已有档案继续保留。", false, time);
            return event("archive.activity:" + scope, ARCHIVE, scope + "处理记录", "重复同步已合并，文件路径与大小参数可在原始日志查看。", false, time);
        }
        if (contains(lower, "防撤回成功 3/3"))
            return event("recall.hit", RECALL, "已实际处理撤回写入", "日志记录了一次撤回写入处理，显示结果仍以聊天页为准。", false, time);
        if (contains(lower, "防撤回进度 2/3"))
            return event("recall.db.active", RECALL, "已观察到消息数据库活动", "等待撤回写入命中，尚未确认防撤回成功。", false, time);
        if (contains(lower, "防撤回进度 1/3", "防撤回扫描"))
            return event("recall.db.ready", RECALL, "数据库拦截正在准备", "已安装或等待数据库组件，尚未确认撤回写入命中。", false, time);
        if (RECALL.equals(category)) {
            if (contains(lower, "verified", "matched", "hooked", "锚点命中", "enabled"))
                return event("recall.model.ready", RECALL, "防撤回消息接口已适配", "已找到身份、内容或气泡接口；接口安装不等于实际保留成功。", false, time);
            return event("recall.diagnostic:" + line, RECALL, "防撤回诊断记录", "该条底层信息已收起，可在原始日志查看。", false, time);
        }
        if (contains(lower, "模块启动", "飞书版本", "动态锚点策略"))
            return event("system.start", SYSTEM, "模块启动与版本检查", "宿主已启动模块并检查当前版本，重复启动记录已合并。", false, time);
        if (contains(lower, "kick-diag", "chatter-diag", "成员变动探测", "系统消息探测", "成员重插探测"))
            return event("system.trace", SYSTEM, "底层成员变动诊断", "调试探测记录已合并，原始文本不会出现在概览中。", false, time);
        if (contains(lower, "反篡改", "已重装"))
            return event("system.reinstall", SYSTEM, "拦截入口已重新安装", "宿主更新了入口，模块记录了重新安装步骤。", false, time);
        if (contains(lower, "sqlite", "sql活动", "update ", "replace ", "select ", "insert ", "delete "))
            return event("system.sql", SYSTEM, "底层数据库诊断", "数据库语句已收起，概览不显示其中的内容。", false, time);
        // 未知事件不伪造成功，不按数字或地址粗略归并，原文只在原始页提供。
        return event("other:" + line, SYSTEM, "其他诊断记录", "这类事件暂未提供中文说明，切换原始日志可查看细节。", false, time);
    }
    private DiagLogSummary() { }
}
