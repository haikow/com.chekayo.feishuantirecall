package com.chekayo.feishuantirecall;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class RecallBehaviorTest {
    static int checks;
    static String uid = "1001";

    static void check(boolean value, String label) {
        checks++;
        if (!value) throw new AssertionError(label);
    }

    static final class HookCall {
        HookBridge.CallFrame frame;
        int proceedCount;
        Object result;
    }

    static HookCall runHook(HookBridge.Callback hook, Object receiver, Object[] args, Object originalResult) throws Throwable {
        HookCall call = new HookCall();
        call.frame = new HookBridge.CallFrame(null, receiver, args == null ? new Object[0] : args);
        hook.invokeBefore(call.frame);
        if (!call.frame.isReturnEarly()) {
            call.proceedCount = 1;
            call.frame.setNormalResult(originalResult);
            hook.invokeAfter(call.frame);
        }
        call.result = call.frame.getResult();
        return call;
    }

    static void deleteTree(File f) {
        if (f == null) return;
        if (Files.isSymbolicLink(f.toPath())) { f.delete(); return; }
        if (!f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }

    private static RecallMarkStore newDiskStore(File dir) {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.US);
        if (!os.contains("win")) return new RecallMarkStore(dir);
        final RecallMarkStore.FileDisk fileDisk = new RecallMarkStore.FileDisk();
        return new RecallMarkStore(dir, new RecallMarkStore.Disk() {
            public String[] accounts(File d) { return fileDisk.accounts(d); }
            public Set<String> read(File d, String u) throws java.io.IOException { return fileDisk.read(d, u); }
            public void write(File d, String u, Set<String> marks) throws java.io.IOException {
                File target = new File(d, u + ".marks");
                if (target.exists()) target.delete();
                fileDisk.write(d, u, marks);
            }
        });
    }

    enum Status { NORMAL, RECALL }

    public static final class Message {
        String id = "1", chat = "50", sender = "2002";
        boolean self;
        Object content = new Object();
        Status status = Status.NORMAL;
        public String getId() { return id; }
        public String getChatId() { return chat; }
        public String getFromId() { return sender; }
        public boolean isFromMe() { return self; }
        public boolean isRecalled() { return status == Status.RECALL; }
        public Object getContent() { return content; }
        public Status getStatus() { return status; }
        public void setStatus(Status value) { status = value; }
        public void setMessageContent(Object value) { content = value; }
        void recall() { status = Status.RECALL; content = null; }
    }

    public static class Holder {}

    public static class Model {
        public String getId() { return "1"; }
        public String getChatId() { return "50"; }
    }

    public static class Block {
        private void helper(Holder h, Model m) {}
        protected void changedObfuscatedName(Holder h, Model m) {}
        public void unrelated(Holder h, Object m) {}
    }

    public static class AmbiguousBlock {
        public void a(Holder h, Model m) {}
        public void b(Holder h, Model m) {}
    }

    public interface AuditService {
        void auditImageDownload(String value);
        void auditMediaDownload(String value);
    }

    public static class GoodAccessor { public static AuditService a() { return null; } }
    public static class OldNameReused { public String a(int value) { return ""; } }
    public static class AmbiguousAccessor {
        public static AuditService a() { return null; }
        public static AuditService b() { return null; }
    }

    public static class OutlineShape {
        private android.graphics.Path renamed(float l, float t, float r, float b) { return null; }
        public Object unrelated(float l, float t, float r, float b) { return null; }
    }

    public static class AmbiguousOutline extends OutlineShape {
        private android.graphics.Path a(float l, float t, float r, float b) { return null; }
        private android.graphics.Path b(float l, float t, float r, float b) { return null; }
    }

    public interface ActionContext { Message renamedMessageGetter(); Object unrelated(); }
    enum ActionType { COPY, COPY_URL_LINK, SAVE_TO, MUTE_PLAY_VIDEO, REPLY_IN_THREAD, FORWARD, PIN, ADD_REACTION, UNKNOWN }

    public static class Action {
        final ActionType type;
        Action(ActionType type) { this.type = type; }
        public ActionType getType() { return type; }
    }

    public static class TranslationInfo {
        final Message message;
        TranslationInfo(String id) { message = new Message(); message.id = id; }
        public Message getMessage() { return message; }
    }

    public static class TranslationModel {
        public TranslationInfo getMessageInfoById(String id) { return new TranslationInfo(id); }
    }

    public static class TranslationHandler { public TranslationModel model = new TranslationModel(); }

    private static byte[] buildZip(String... nameAndBodyPairs) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(out);
        try {
            for (int i = 0; i < nameAndBodyPairs.length; i += 2) {
                zip.putNextEntry(new ZipEntry(nameAndBodyPairs[i]));
                zip.write(nameAndBodyPairs[i + 1].getBytes("UTF-8"));
                zip.closeEntry();
            }
        } finally {
            zip.close();
        }
        return out.toByteArray();
    }

    private static void testDataMigrationAllowlistAndZipSlip() throws Exception {
        Method allowed = DataMigration.class.getDeclaredMethod("allowed", String.class);
        allowed.setAccessible(true);
        String[] accepted = {
            "manifest.json",
            "fucklark_cfg.json",
            "block_log.json",
            "notif_archive.txt",
            "leave_log.txt",
            "kicked_12345.txt",
            "resign_tracker/profiles.json",
            "resign_tracker/resigned_all.json",
            "resign_tracker/resigned_latest.json",
            "accounts/1001/resign_tracker/profiles.json",
            "accounts/1001/resign_tracker/resigned_all.json",
            "accounts/1001/resign_tracker/resigned_latest.json",
            "accounts/1001/notif_archive.txt",
            "accounts/1001/leave_log.txt",
            "accounts/1001/kicked_50001.txt",
            "recall_marks/1001.marks"
        };
        for (String path : accepted) {
            check(Boolean.TRUE.equals(allowed.invoke(null, path)), "DataMigration allows " + path);
        }
        String[] rejected = {
            "../fucklark_cfg.json",
            "/etc/passwd",
            "accounts/../fucklark_cfg.json",
            "accounts/1001/../../evil.txt",
            "accounts/a/b/notif_archive.txt",
            "accounts/1001/evil.json",
            "recall_marks/../1001.marks",
            "recall_marks/evil.txt",
            "shared_prefs/secret.xml"
        };
        for (String path : rejected) {
            check(Boolean.FALSE.equals(allowed.invoke(null, path)), "DataMigration rejects " + path);
        }

        Method extractValidated = DataMigration.class.getDeclaredMethod(
                "extractValidated", java.io.InputStream.class, File.class);
        extractValidated.setAccessible(true);
        File root = Files.createTempDirectory("feishukit-migration-test-").toFile();
        File stage = new File(root, "stage");
        stage.mkdirs();
        try {
            byte[] validZip = buildZip(
                    "manifest.json", "{\"format\":2}",
                    "accounts/1001/notif_archive.txt", "hello\n",
                    "recall_marks/1001.marks", "50:1\n");
            @SuppressWarnings("unchecked")
            Set<String> extracted = (Set<String>) extractValidated.invoke(
                    null, new ByteArrayInputStream(validZip), stage);
            check(extracted.contains("accounts/1001/notif_archive.txt")
                    && extracted.contains("recall_marks/1001.marks"),
                    "DataMigration extracts format 2 account-scoped entries");

            File badStage = new File(root, "bad-stage");
            badStage.mkdirs();
            byte[] zipSlip = buildZip("../escape.txt", "pwned");
            boolean blocked = false;
            try {
                extractValidated.invoke(null, new ByteArrayInputStream(zipSlip), badStage);
            } catch (InvocationTargetException expected) {
                blocked = true;
            }
            check(blocked && !new File(root, "escape.txt").exists(),
                    "DataMigration rejects Zip-Slip traversal entry");
        } finally {
            deleteTree(root);
        }
    }

    private static void testBackupRoundTrip() throws Exception {
        File root = Files.createTempDirectory("feishukit-backup-test-").toFile();
        File source = new File(root, "source");
        File stage = new File(root, "stage");
        File target = new File(root, "target");
        try {
            Config.write(new File(source, "leave_log.txt"), "新记录");
            Config.write(new File(source, "notif_archive.txt"), "通知");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataMigration.writeBackup(bytes, DataMigration.collect(source), "local.test");
            Set<String> paths = DataMigration.extractValidated(new ByteArrayInputStream(bytes.toByteArray()), stage);
            DataMigration.restoreFiles(stage, target, paths);
            check("新记录".equals(Config.read(new File(target, "leave_log.txt")))
                    && !new File(target, "manifest.json").exists(), "backup round trip");
            Config.write(new File(stage, "leave_log.txt"), "覆盖");
            Config.write(new File(stage, "kicked_1.txt"), "新增");
            boolean failed = false;
            try {
                DataMigration.restoreFiles(stage, target, new LinkedHashSet<String>(Arrays.asList(
                        "leave_log.txt", "kicked_1.txt", "missing.txt")));
            } catch (java.io.IOException expected) { failed = true; }
            check(failed && "新记录".equals(Config.read(new File(target, "leave_log.txt")))
                    && !new File(target, "kicked_1.txt").exists(), "restore rolls back overwrites and additions");
            try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(new File(source, "leave_log.txt"), "rw")) {
                file.setLength(32L * 1024 * 1024);
            }
            boolean refused = false;
            try {
                DataMigration.writeBackup(new ByteArrayOutputStream(), DataMigration.collect(source), "local.test");
            } catch (java.io.IOException expected) { refused = true; }
            check(refused, "export counts manifest and all uncompressed bytes");
            Config.write(new File(source, "leave_log.txt"), "正常");
            Config.write(new File(source, "fucklark_cfg.json"), "{\"schema\":1}");
            boolean invalid = false;
            try {
                DataMigration.writeBackup(new ByteArrayOutputStream(), DataMigration.collect(source), "local.test");
            } catch (Exception expected) { invalid = true; }
            check(invalid, "export refuses an incomplete settings snapshot");
        } finally {
            deleteTree(root);
        }
    }

    private static void testSettingsImport() throws Exception {
        File root = Files.createTempDirectory("feishukit-settings-test-").toFile();
        File previousFile = Config.cfgFile;
        try {
            Config.setFilesDir(root);
            Config.messageTimeAlways = true;
            Config.resign = false;
            check(Config.applyImportedSnapshot("{\"diaglog\":true}") && Config.diaglog
                    && Config.messageTimeAlways && !Config.resign, "partial import preserves other settings");
            String before = Config.snapshot();
            check(!Config.applyImportedSnapshot("{\"schema\":1}"), "metadata is not a settings change");
            check(!Config.applyImportedSnapshot("{\"diaglog\":\"false\"}"), "reject wrong option type");
            check(before.equals(Config.snapshot()), "invalid import does not mutate settings");
            ArchiveOptions defaultOpt = ArchiveOptions.read(root);
            check(defaultOpt.isAutoEnabled() && defaultOpt.minutes == ArchiveOptions.DEFAULT_MINUTES,
                    "archive auto-sync defaults to 360 minutes");
            check(!new ArchiveOptions(ArchiveOptions.MANUAL_ONLY).isAutoEnabled(),
                    "minutes=0 selects manual-only mode");
            Config.setFilesDir(Config.cfgFile);
            check(!Config.applyImportedSnapshot("{\"diaglog\":false}") && before.equals(Config.snapshot()),
                    "failed write must not change active settings");
            boolean rejected = false;
            try { Config.set("diaglog", false); }
            catch (IllegalStateException expected) { rejected = true; }
            check(rejected && before.equals(Config.snapshot()), "failed switch write leaves state unchanged");
        } finally {
            Config.cfgFile = previousFile;
            deleteTree(root);
        }
    }

    private static void testDiagTruncateUtf8Safety() throws Exception {
        File dir = Files.createTempDirectory("feishukit-diag-utf8-test-").toFile();
        dir.mkdirs();
        File prevFile = Diag.FILE;
        try {
            Diag.setFilesDir(dir);
            String line = "01-01 00:00:00 撤回测试日志内容\n";
            // 15 ASCII + 8*3 UTF-8 + 1 newline = 40 bytes per line.
            // 101 lines = 4040 bytes -> half = 2020 (offset 20 inside line 50, inside a 3-byte Chinese char).
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 101; i++) sb.append(line);
            FileOutputStream os = new FileOutputStream(Diag.FILE, false);
            try {
                os.write(sb.toString().getBytes("UTF-8"));
            } finally {
                os.close();
            }
            Diag.truncate();
            String truncated = Diag.read();
            check(truncated.indexOf('\uFFFD') < 0, "Diag.truncate preserves valid UTF-8 without replacement chars");
            String[] lines = truncated.split("\n");
            check(lines.length > 2 && lines[0].contains("旧日志已截断"), "Diag.truncate retains header and tail lines");
            for (int i = 1; i < lines.length; i++) {
                check(lines[i].startsWith("01-01 00:00:00 "), "Diag.truncate aligns tail on newline boundary: " + lines[i]);
            }
        } finally {
            Diag.FILE = prevFile;
            deleteTree(dir);
        }
    }

    private static void testArchiveDateAcrossYears() {
        java.util.TimeZone previous = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
            check("2024-12-31 23:59:59".equals(DataViews.fmtDate(1735689599L)),
                    "archived departure at end of year shows calendar year and seconds");
            check("2025-01-01 00:00:01".equals(DataViews.fmtDate(1735689601L)),
                    "archived departure after midnight shows next calendar year");
        } finally {
            java.util.TimeZone.setDefault(previous);
        }
        DiagLogSummary.Report summary = DiagLogSummary.parse("12-31 23:59:59 组织采集完成\n"
                + "2025-01-01 00:00:01 组织采集完成\n");
        check(summary.records == 2 && summary.groups == 1
                        && "12-31 23:59:59".equals(summary.entries.get(0).firstTime)
                        && "2025-01-01 00:00:01".equals(summary.entries.get(0).lastTime),
                "diagnostics keep years in new timestamps and still read legacy lines");
    }

    private static void testPeekMode() throws Exception {
        org.json.JSONObject original = SettingsCodec.values(1);
        try {
            check(original.optInt("aiPeekMode", -1) == 1, "ai peek defaults to inline expand/collapse");
            check(!original.optBoolean("suppressAiQuotaToast", true), "quota toast suppression defaults off");
            check(!original.has("blockrelatedknowledge"), "legacy blockrelatedknowledge removed");
            for (int mode : new int[] { 0, 2, 1 }) {
                org.json.JSONObject patch = new org.json.JSONObject()
                        .put("aiPeekMode", mode)
                        .put("suppressAiQuotaToast", mode == 2);
                SettingsCodec.applyFields(SettingsCodec.merge(patch, 1));
                org.json.JSONObject saved = SettingsCodec.values(2);
                check(saved.getInt("aiPeekMode") == mode, "ai peek mode round trip " + mode);
                check(saved.getBoolean("suppressAiQuotaToast") == (mode == 2), "quota toast round trip " + mode);
                SettingsCodec.validateBackup(saved, 2);
            }
            org.json.JSONObject noPreference = SettingsCodec.values(3);
            noPreference.remove("aiPeekMode");
            noPreference.remove("suppressAiQuotaToast");
            SettingsCodec.validateBackup(noPreference, 3);
            SettingsCodec.applyFields(noPreference);
            check(SettingsCodec.values(4).getInt("aiPeekMode") == 1, "optional peek preference defaults to folded");
            check(!SettingsCodec.values(4).getBoolean("suppressAiQuotaToast"), "optional quota toggle defaults off");
            noPreference.remove("antirecall");
            try {
                SettingsCodec.validateBackup(noPreference, 4);
                throw new AssertionError("missing required settings accepted");
            } catch (IllegalArgumentException expected) {
                check(expected.getMessage().contains("antirecall"), "required backup fields stay mandatory");
            }
            SettingsCodec.applyFields(new org.json.JSONObject().put("aiPeekMode", 30));
            check(SettingsCodec.values(3).getInt("aiPeekMode") == 1, "invalid mode folds safely");
        } finally {
            SettingsCodec.applyFields(original);
        }
    }

    public static void main(String[] args) throws Throwable {
        testPeekMode();
        testArchiveDateAcrossYears();
        File markerDirectory = Files.createTempDirectory("feishukit-recall-mark-test-").toFile();
        try {
            RecallMessages.markerStore = newDiskStore(markerDirectory);
            final int[] accountReads = {0};
            RecallMessages.accountReader = new RecallMessages.AccountReader() {
                public String read() {
                    accountReads[0]++;
                    return uid;
                }
            };
            RecallMessages.applicationReady = false;
            check(RecallMessages.account().isEmpty() && accountReads[0] == 0,
                    "startup does not initialize Passport before Application");
            RecallMessages.applicationReady = true;
            Config.antirecall = true;
            AntiRecall.TAMPER = 1;

            Message other = new Message();
            Object original = other.content;
            RecallMessages.prepare(other);
            other.recall();
            RecallMessages.prepare(other);
            check(other.content == original && other.status == Status.NORMAL, "restore exact other message");
            check(RecallMessages.marked("1001", "50", "1"), "other marked");

            Message self = new Message(); self.id = "2"; self.sender = "1001"; self.self = true;
            RecallMessages.prepare(self); self.recall(); RecallMessages.prepare(self);
            check(self.content == null && self.status == Status.RECALL, "self never restored");
            check(!RecallMessages.marked("1001", "50", "2"), "self not marked");

            Message contradictory = new Message(); contradictory.id = "3"; contradictory.sender = "1001";
            RecallMessages.prepare(contradictory); contradictory.recall(); RecallMessages.prepare(contradictory);
            check(contradictory.content == null, "sender match also excludes self");

            Message noOriginal = new Message(); noOriginal.id = "4"; noOriginal.recall();
            RecallMessages.prepare(noOriginal);
            check(noOriginal.content == null, "missing original does not use another message");

            Message anotherChat = new Message(); anotherChat.chat = "51"; anotherChat.recall();
            RecallMessages.prepare(anotherChat);
            check(anotherChat.content == null, "chat isolation");

            uid = "3003";
            Message switched = new Message(); switched.recall(); RecallMessages.prepare(switched);
            check(switched.content == null, "account switch isolates content");

            uid = "";
            Message unknown = new Message(); RecallMessages.prepare(unknown); unknown.recall(); RecallMessages.prepare(unknown);
            check(unknown.content == null, "unknown login passes through");

            uid = "1001";
            Config.antirecall = false;
            Message disabled = new Message(); disabled.recall(); RecallMessages.prepare(disabled);
            check(disabled.content == null, "disabled passes through even with cache");

            Config.antirecall = true;
            AntiRecall.TAMPER = 2;
            RecallMessages.prepare(disabled);
            check(disabled.content == original && disabled.status == Status.NORMAL,
                    "non-blocking signature check keeps recall restoration active when TAMPER=2");
            check(RecallActionGuard.blockedMessage(other) && RecallActionGuard.blockedId("1", null),
                    "non-blocking signature check keeps action guard active when TAMPER=2");
            AntiRecall.TAMPER = 1;

            Message ordinaryEmpty = new Message();
            ordinaryEmpty.content = null;
            RecallMessages.prepare(ordinaryEmpty);
            check(ordinaryEmpty.content == null, "ordinary empty message is not a recall");

            check(RecallMessages.positive("9223372036854775808") == 0, "overflow rejected");
            check(RecallMessages.key("1001", "", "1") == null, "incomplete identity rejected");
            check(RecallBubbleUi.findBind(Block.class, Holder.class).getName().equals("changedObfuscatedName"),
                    "bind discovered by shape, not short name");

            boolean rejected = false;
            try { RecallBubbleUi.findBind(AmbiguousBlock.class, Holder.class); }
            catch (IllegalStateException expected) { rejected = true; }
            check(rejected, "ambiguous bind rejected");

            check(FileDownloadUnlock.auditAccessor(GoodAccessor.class) != null, "verified audit interface accepted");
            check(FileDownloadUnlock.auditAccessor(OldNameReused.class) == null, "reused short class name rejected");
            check(FileDownloadUnlock.auditAccessor(AmbiguousAccessor.class) == null, "ambiguous audit accessor rejected");

            check(AntiRecall.isOwnRecallNotice("你撤回了一条消息"), "own notice left native");
            check(AntiRecall.isOwnRecallNotice("You recalled a message"), "English own notice");
            check(!AntiRecall.isOwnRecallNotice("测试用户撤回了一条消息"), "other notice");

            RecallMessages.clear();
            RecallMessages.markerStore.closeForTest();
            RecallMessages.markerStore = newDiskStore(markerDirectory);
            RecallMessages.markerStore.awaitIdle();
            check(RecallMessages.marked("1001", "50", "1"), "marker survives process/cache restart before native snapshot");
            check(!RecallMessages.markerStore.contains("3003", "50", "1"), "persisted markers isolated by account");
            check(!RecallMessages.markerStore.contains("1001", "51", "1"), "persisted markers isolated by chat");
            RecallMessages.markerStore.add("1001", "50", "8");
            RecallMessages.markerStore.closeForTest();
            RecallMessages.markerStore = newDiskStore(markerDirectory);
            RecallMessages.markerStore.awaitIdle();
            check(RecallMessages.markerStore.contains("1001", "50", "1")
                    && RecallMessages.markerStore.contains("1001", "50", "8"),
                    "atomic replacement preserves earlier marks");
            RecallMessages.markerStore.add("../outside", "50", "9");
            check(!Arrays.asList(RecallMessages.markerStore.knownAccounts()).contains("../outside"),
                    "invalid account paths rejected");

            check(RecallBubbleUi.findOutline(OutlineShape.class).getName().equals("renamed"),
                    "host outline resolved by exact path signature");
            rejected = false;
            try { RecallBubbleUi.findOutline(AmbiguousOutline.class); }
            catch (NoSuchMethodException expected) { rejected = true; }
            check(rejected, "ambiguous outline rejected instead of drawing a guessed shape");

            check(RecallActionGuard.findMessageGetter(ActionContext.class, Message.class).getName().equals("renamedMessageGetter"),
                    "menu context message resolved by type");
            Config.showRecallHint = false;
            check(RecallActionGuard.blockedMessage(other), "retained target stays read-only when border hidden");
            check(RecallActionGuard.blockedId("1", null), "reaction id found after restart without read-receipt mapping");
            check(!RecallActionGuard.blockedId("11", null), "message id lookup uses exact suffix boundary");
            uid = "3003";
            check(!RecallActionGuard.blockedMessage(other) && !RecallActionGuard.blockedId("1", null),
                    "action guard isolates switched accounts");
            uid = "1001";

            final Message target = new Message(); target.id = "10";
            RecallActionGuard.Target resolver = new RecallActionGuard.Target() {
                public boolean blocked(Object receiver, List<Object> args) {
                    return RecallActionGuard.blockedMessage(target);
                }
            };
            RecallActionGuard.Guard clickGuard = new RecallActionGuard.Guard(resolver, false);
            HookCall allowedCall = runHook(clickGuard, null, new Object[0], "native-result");
            check("native-result".equals(allowedCall.result) && allowedCall.proceedCount == 1,
                    "ordinary message action executes exactly once");
            RecallMessages.prepare(target); target.recall(); RecallMessages.prepare(target);
            HookCall stale = runHook(clickGuard, null, new Object[0], null);
            check(stale.result == null && stale.proceedCount == 0,
                    "already-open action blocked when target recalled before click");
            HookCall visibility = runHook(new RecallActionGuard.Guard(resolver, true), null, new Object[0], true);
            check(Boolean.FALSE.equals(visibility.result) && visibility.proceedCount == 0,
                    "recalled reply/reaction entries hidden without invoking host");

            Config.antiread = true;
            AntiRecall.KN_READY = false;
            AntiRecall.READ_WINDOWS.clear();
            AntiRecall.MSG2CH.put("1", "50");
            LinkedHashSet<String> pending = new LinkedHashSet<String>(); pending.add("1");
            AntiRecall.PENDING_READ.put("50", pending);
            HookCall request = runHook(new AntiRecall.ReactionHook(), null, new Object[]{"1", "OK"}, null);
            check(!AntiRecall.READ_WINDOWS.containsKey("50") && AntiRecall.PENDING_READ.get("50") == pending,
                    "recalled reaction constructor cannot open read window or consume pending receipts");
            check(request.proceedCount == 1, "defensive read guard keeps request construction valid");
            AntiRecall.MSG2CH.put("20", "50");
            runHook(new AntiRecall.ReactionHook(), null, new Object[]{"20", "OK"}, null);
            check(AntiRecall.READ_WINDOWS.containsKey("50"), "ordinary reaction preserves read receipt behavior");

            for (ActionType type : new ActionType[]{ActionType.COPY, ActionType.COPY_URL_LINK, ActionType.SAVE_TO, ActionType.MUTE_PLAY_VIDEO}) {
                check(!RecallActionGuard.blockedAction(new Action(type), other),
                        "retained message permits content action " + type);
            }
            Message ordinary = new Message(); ordinary.id = "99";
            for (ActionType type : new ActionType[]{ActionType.REPLY_IN_THREAD, ActionType.FORWARD, ActionType.PIN, ActionType.ADD_REACTION, ActionType.UNKNOWN}) {
                final Action action = new Action(type);
                check(RecallActionGuard.blockedAction(action, other), "retained message denies interaction " + type);
                check(!RecallActionGuard.blockedAction(action, ordinary), "ordinary message preserves action " + type);
                HookCall staleMenu = runHook(new RecallActionGuard.Guard(new RecallActionGuard.Target() {
                    public boolean blocked(Object receiver, List<Object> args) {
                        return RecallActionGuard.blockedAction(receiver, other);
                    }
                }, false), action, new Object[0], null);
                check(staleMenu.proceedCount == 0, "stale menu cannot execute " + type);
            }

            check(RecallActionGuard.blockedMessage(new Model()),
                    "swipe model identity detects persisted recall without status field");
            uid = "3003";
            check(!RecallActionGuard.blockedAction(new Action(ActionType.FORWARD), other)
                    && !RecallActionGuard.blockedMessage(new Model()),
                    "menu and swipe policies isolated by active account");
            uid = "1001";

            TranslationHandler dialog = new TranslationHandler();
            RecallTranslationUi.handlerAccounts.put(dialog, uid);
            RecallTranslationUi.DialogTarget dialogTarget = new RecallTranslationUi.DialogTarget(
                    TranslationHandler.class.getField("model"),
                    TranslationModel.class.getMethod("getMessageInfoById", String.class),
                    TranslationInfo.class.getMethod("getMessage"));
            RecallActionGuard.Guard submission = new RecallActionGuard.Guard(dialogTarget, false);
            HookCall ordinaryDialog = runHook(submission, dialog, new Object[]{null, "en", "30"}, null);
            check(ordinaryDialog.proceedCount == 1, "ordinary translation dialog submits exactly once");
            RecallMessages.markerStore.add("1001", "50", "30");
            HookCall staleDialog = runHook(submission, dialog, new Object[]{new Model(), "en", "30"}, null);
            check(staleDialog.proceedCount == 0,
                    "open translation picker blocked by captured id even after anchor recycled");
            uid = "3003";
            check(dialogTarget.blocked(dialog, Arrays.<Object>asList(null, "en", "30")),
                    "old picker keeps its owning account across a login switch");
            TranslationHandler newDialog = new TranslationHandler();
            RecallTranslationUi.handlerAccounts.put(newDialog, uid);
            check(!dialogTarget.blocked(newDialog, Arrays.<Object>asList(null, "en", "30")),
                    "new account picker does not inherit old account recall marker");
            uid = "1001";

            testDataMigrationAllowlistAndZipSlip();
            testDiagTruncateUtf8Safety();
            testProfileSanitizationAndClassification();
            testSettingsImport();
            testBackupRoundTrip();
            testLocalDataStoreSummaryAndClear();
            testLocalDataStoreRetention();
            testStagedRestorePreviewCommitAndDiscard();

            System.out.println("PASS: " + checks + " Java recall checks");
        } finally {
            if (RecallMessages.markerStore != null) {
                RecallMessages.markerStore.closeForTest();
            }
            deleteTree(markerDirectory);
        }
    }

    private static void testProfileSanitizationAndClassification() {
        String hexTail = "010a15432d37363031333935383830333635313136333637123c0a06e8818ce58aa1"
                + "18010a0d542d434f4d4d4f4e5f494e464f";
        check(ProfileBulk.isValidNumericUid("7123456789012345678"), "valid 19-digit numeric uid accepted");
        check(!ProfileBulk.isValidNumericUid(""), "empty uid rejected");
        check(!ProfileBulk.isValidNumericUid(hexTail), "corrupted hex protobuf tail rejected as numeric uid");
        check(!ProfileBulk.isValidNumericUid("1234567890123456789012345"), "overlong numeric uid rejected");
        check(ProfileBulk.isValidStoredKey("7123456789012345678"), "numeric stored key valid");
        check(ProfileBulk.isValidStoredKey("name:张三"), "ProfileCapture name fallback key valid");
        check(!ProfileBulk.isValidStoredKey(hexTail), "hex tail stored key rejected");
        check(!ProfileBulk.isValidStoredKey("name:"), "empty name fallback key rejected");
        check(!ProfileBulk.isValidStoredKey("name:bad\u0007name"), "control char name key rejected");

        org.json.JSONObject all = new org.json.JSONObject();
        org.json.JSONObject validEmp = new org.json.JSONObject()
                .put("id", "7123456789012345678")
                .put("name", "张三")
                .put("is_home", true)
                .put("chatter_type", 1)
                .put("company", "坏公司\uFFFD\u0001");
        org.json.JSONObject validFallback = new org.json.JSONObject()
                .put("name", "李四")
                .put("is_home", true);
        org.json.JSONObject corruptHex = new org.json.JSONObject()
                .put("id", hexTail)
                .put("is_resigned", false);
        all.put("7123456789012345678", validEmp);
        all.put("name:李四", validFallback);
        all.put(hexTail, corruptHex);

        int cleaned = ProfileBulk.pruneCorruptedEntries(all);
        check(cleaned == 2, "prune removes hex garbage key and invalid company");
        check(!all.has(hexTail), "corrupted hex key removed from profiles.json");
        check(all.has("7123456789012345678") && all.has("name:李四"), "valid entries preserved after prune");
        check(validEmp.optString("company", "").isEmpty(), "garbled company cleared");

        // protobuf field 1 -> field 3 -> field 1: binary bytes rejected, valid UTF-8 accepted
        byte[] badCompanyBlob = new byte[]{
                0x0a, 0x0a, 0x1a, 0x08, 0x0a, 0x06, 0x08, 0x01, 0x12, 0x02, 0x00, 0x01
        };
        check(ProfileBulk.companyName(badCompanyBlob) == null, "binary protobuf in companyName rejected");
        byte[] okCompanyBlob = new byte[]{
                0x0a, 0x08, 0x1a, 0x06, 0x0a, 0x04, 'A', 'c', 'm', 'e'
        };
        check("Acme".equals(ProfileBulk.companyName(okCompanyBlob)), "valid UTF-8 companyName extracted");

        // classifyProfile: real human without V3 dept/email stays employee, not bot
        org.json.JSONObject humanNoV3 = new org.json.JSONObject()
                .put("is_home", true).put("is_resigned", false).put("chatter_type", 1);
        check(DataViews.KIND_EMPLOYEE.equals(DataViews.classifyProfile(humanNoV3)),
                "real human colleague without V3 profile classified as employee");

        org.json.JSONObject homeBot = new org.json.JSONObject()
                .put("is_home", true).put("is_resigned", false).put("chatter_type", 2);
        check(ProfileBulk.isExcludedFromArchive(homeBot, "9000"),
                "home chatter_type=2 excluded from archives");

        org.json.JSONObject extBot = new org.json.JSONObject()
                .put("is_home", false).put("is_resigned", false).put("chatter_type", 2);
        check(ProfileBulk.isExcludedFromArchive(extBot, "9000"),
                "untagged-tenant chatter_type=2 excluded from archives");

        org.json.JSONObject resignedBot = new org.json.JSONObject()
                .put("is_home", true).put("is_resigned", true).put("chatter_type", 2);
        check(ProfileBulk.isExcludedFromArchive(resignedBot, "9000"),
                "resigned bot excluded from archives");

        org.json.JSONObject extHuman = new org.json.JSONObject()
                .put("tenant_id", "9001").put("is_home", false).put("is_resigned", false).put("chatter_type", 1);
        check(ProfileBulk.isExcludedFromArchive(extHuman, ""), "explicit external record excluded from legacy archive");
        extHuman.remove("is_home");
        check(ProfileBulk.isExcludedFromArchive(extHuman, "9000"), "tenant mismatch excluded from scoped archive");

        org.json.JSONObject resignedHuman = new org.json.JSONObject()
                .put("is_home", true).put("is_resigned", true).put("chatter_type", 1);
        check(DataViews.KIND_RESIGNED.equals(DataViews.classifyProfile(resignedHuman)),
                "resigned human classified as resigned");

        org.json.JSONObject legacyEmpId = new org.json.JSONObject()
                .put("is_home", true).put("is_resigned", false).put("employee_id", "E1001");
        check(DataViews.KIND_EMPLOYEE.equals(DataViews.classifyProfile(legacyEmpId)),
                "legacy entry with employee_id but no dept/email classified as employee");

        org.json.JSONObject legacyEmpty = new org.json.JSONObject()
                .put("is_home", true).put("is_resigned", false);
        check(!ProfileBulk.isExcludedFromArchive(legacyEmpty, "") && !ProfileBulk.hasColleagueEvidence(legacyEmpty),
                "legacy entry without chatter_type or detail stays on disk and out of colleague views");
        check(ProfileBulk.hasColleagueEvidence(humanNoV3) && ProfileBulk.hasColleagueEvidence(legacyEmpId),
                "verified human and legacy records with work details remain visible");
    }

    private static boolean hasTempRestoreDir(File dir) {
        File[] children = dir.listFiles();
        if (children == null) return false;
        for (File child : children) {
            if (child.getName().startsWith("restore-")) return true;
        }
        return false;
    }

    private static void populateManagedFixture(File root) throws Exception {
        Config.write(new File(root, "fucklark_cfg.json"), Config.snapshot());
        Config.write(new File(root, "archive_options.json"), "{\"enabled\":false,\"minutes\":60}");
        Config.write(new File(root, "block_log.json"), "[]");
        Config.write(new File(root, "notif_archive.txt"), "notif-legacy\n");
        Config.write(new File(root, "leave_log.txt"), "leave-legacy\n");
        Config.write(new File(root, "kicked_100.txt"), "kicked-legacy\n");
        Config.write(new File(root, "accounts/1001/notif_archive.txt"), "notif-acc\n");
        Config.write(new File(root, "accounts/1001/leave_log.txt"), "leave-acc\n");
        Config.write(new File(root, "accounts/1001/kicked_200.txt"), "kicked-acc\n");
        Config.write(new File(root, "recall_marks/1001.marks"), "50:1\n");
        Config.write(new File(root, "resign_tracker/profiles.json"), "{}");
        Config.write(new File(root, "accounts/1001/resign_tracker/resigned_all.json"), "{}");
        Config.write(new File(root, "archive_v2/com.ss.android.lark/accounts/1001/tenants/9001/profiles.json"), "{}");
        Config.write(new File(root, "archive_v2/com.ss.android.lark/history_snapshot/history_resigned.json"), "{}");
        Config.write(new File(root, "fucklark_log.txt"), "diag-line\n");
        Config.write(new File(root, "host_secret.db"), "keep-host-file");
        Config.write(new File(root, "accounts/1001/unknown.txt"), "keep-unknown-acc");
        Config.write(new File(root, "random_dir/keep.txt"), "keep-random");
    }

    private static void testLocalDataStoreSummaryAndClear() throws Exception {
        File base = Files.createTempDirectory("feishukit-local-store-test-").toFile();
        File root = new File(base, "files");
        File outside = new File(base, "outside");
        try {
            populateManagedFixture(root);
            Config.write(new File(outside, "target.txt"), "outside-secret");
            File outsideDir = new File(outside, "ext_acc");
            Config.write(new File(outsideDir, "notif_archive.txt"), "outside-notif");
            boolean fileLinkCreated = false;
            boolean dirLinkCreated = false;
            try {
                Files.createSymbolicLink(new File(root, "kicked_link.txt").toPath(), new File(outside, "target.txt").toPath().toAbsolutePath());
                fileLinkCreated = true;
            } catch (Throwable ignored) {}
            try {
                Files.createSymbolicLink(new File(root, "accounts/2002").toPath(), outsideDir.toPath().toAbsolutePath());
                dirLinkCreated = true;
            } catch (Throwable ignored) {}

            LocalDataStore.StorageSummary summary = LocalDataStore.inspect(root);
            check(summary.get(LocalDataStore.Category.CONFIG).fileCount == 2, "config count matches");
            check(summary.get(LocalDataStore.Category.RECORDS).fileCount == 8, "records count matches");
            check(summary.get(LocalDataStore.Category.ARCHIVES).fileCount == 4, "archives count matches");
            check(summary.get(LocalDataStore.Category.DIAGNOSTICS).fileCount == 1, "diagnostics count matches");
            check(summary.totalFiles == 15, "summary excludes unknown files and symlinks");
            check(summary.retentionDays == LocalDataStore.RETENTION_FOREVER, "default retention is forever");

            boolean configProtected = false;
            try {
                LocalDataStore.clearConfirmed(root, summary, LocalDataStore.Category.CONFIG);
            } catch (IllegalArgumentException expected) {
                configProtected = true;
            }
            check(configProtected && new File(root, "fucklark_cfg.json").isFile(), "config category cannot be cleared");

            LocalDataStore.CleanupResult diagRes = LocalDataStore.clearConfirmed(root, summary, LocalDataStore.Category.DIAGNOSTICS);
            check(diagRes.deletedFiles == 1 && diagRes.failedFiles == 0 && !new File(root, "fucklark_log.txt").exists(),
                    "diagnostics category cleared");

            LocalDataStore.CleanupResult recRes = LocalDataStore.clearConfirmed(root, summary, LocalDataStore.Category.RECORDS);
            check(recRes.deletedFiles == 8 && recRes.failedFiles == 0
                    && !new File(root, "accounts/1001/notif_archive.txt").exists()
                    && !new File(root, "recall_marks/1001.marks").exists(), "records category cleared");
            check(new File(root, "accounts/1001/resign_tracker/resigned_all.json").isFile(),
                    "clearing records preserves archives");

            LocalDataStore.CleanupResult archRes = LocalDataStore.clearConfirmed(root, summary, LocalDataStore.Category.ARCHIVES);
            check(archRes.deletedFiles == 4 && archRes.failedFiles == 0
                    && !new File(root, "archive_v2/com.ss.android.lark/accounts/1001/tenants/9001/profiles.json").exists(),
                    "archives category cleared");

            check(new File(root, "fucklark_cfg.json").isFile()
                    && new File(root, "archive_options.json").isFile()
                    && new File(root, "host_secret.db").isFile()
                    && new File(root, "accounts/1001/unknown.txt").isFile()
                    && new File(root, "random_dir/keep.txt").isFile(),
                    "category clears preserve config and unknown files");

            File bulk = new File(base, "bulk");
            populateManagedFixture(bulk);
            LocalDataStore.CleanupResult allRes = LocalDataStore.clearConfirmed(bulk, LocalDataStore.inspect(bulk), null);
            check(allRes.deletedFiles == 13 && allRes.failedFiles == 0, "bulk cleanup deletes records, archives, diagnostics");
            check(new File(bulk, "fucklark_cfg.json").isFile()
                    && new File(bulk, "archive_options.json").isFile()
                    && new File(bulk, "host_secret.db").isFile()
                    && new File(bulk, "accounts/1001/unknown.txt").isFile()
                    && new File(bulk, "random_dir/keep.txt").isFile(),
                    "bulk cleanup preserves config and unknown files");
            if (fileLinkCreated) {
                check(new File(outside, "target.txt").isFile(), "symlink file target untouched");
            }
            if (dirLinkCreated) {
                check(new File(outsideDir, "notif_archive.txt").isFile(), "symlink directory target untouched");
                byte[] archive = buildZip("manifest.json", "{\"format\":2}", "accounts/2002/leave_log.txt", "test");
                boolean refused = false;
                try { DataMigration.prepareRestore(new ByteArrayInputStream(archive), root); }
                catch (IOException expected) { refused = true; }
                check(refused && !hasTempRestoreDir(root), "restore rejects a symlink in target parents");
            }
        } finally {
            deleteTree(base);
        }
    }

    private static void testLocalDataStoreRetention() throws Exception {
        File root = Files.createTempDirectory("feishukit-retention-test-").toFile();
        try {
            long now = System.currentTimeMillis();
            long oldTime = now - 40L * 86_400_000L;
            long freshTime = now - 2L * 86_400_000L;

            File cfg = new File(root, "fucklark_cfg.json");
            File oldLeave = new File(root, "leave_log.txt");
            File oldNotif = new File(root, "accounts/1001/notif_archive.txt");
            File oldMarks = new File(root, "recall_marks/1001.marks");
            File oldDiag = new File(root, "fucklark_log.txt");
            File oldArchive = new File(root, "resign_tracker/profiles.json");
            File oldScopedArchive = new File(root, "archive_v2/com.ss.android.lark/accounts/1001/tenants/9001/profiles.json");
            File oldUnknown = new File(root, "host_old.db");
            File freshBlock = new File(root, "block_log.json");

            Config.write(cfg, Config.snapshot());
            Config.write(oldLeave, "old-leave");
            Config.write(oldNotif, "old-notif");
            Config.write(oldMarks, "50:1\n");
            Config.write(oldDiag, "old-diag");
            Config.write(oldArchive, "{}");
            Config.write(oldScopedArchive, "{}");
            Config.write(oldUnknown, "old-unknown");
            Config.write(freshBlock, "[]");

            for (File f : new File[]{cfg, oldLeave, oldNotif, oldMarks, oldDiag, oldArchive, oldScopedArchive, oldUnknown}) {
                check(f.setLastModified(oldTime), "set old mtime " + f.getName());
            }
            check(freshBlock.setLastModified(freshTime), "set fresh mtime");

            LocalDataStore.CleanupResult foreverRes = LocalDataStore.enforceRetention(root);
            check(foreverRes.deletedFiles == 0 && oldLeave.isFile() && oldDiag.isFile(),
                    "forever retention deletes nothing");

            boolean invalidRejected = false;
            try {
                LocalDataStore.setRetentionDays(root, 15);
            } catch (IllegalArgumentException expected) {
                invalidRejected = true;
            }
            check(invalidRejected && LocalDataStore.getRetentionDays(root) == LocalDataStore.RETENTION_FOREVER,
                    "invalid retention days rejected");

            LocalDataStore.setRetentionDays(root, LocalDataStore.RETENTION_30_DAYS);
            check(!DataMigration.allowed(LocalDataStore.RETENTION_CONFIG_PATH),
                    "backup cannot change this device's deletion policy");
            check(LocalDataStore.getRetentionDays(root) == LocalDataStore.RETENTION_30_DAYS, "retention days persisted");

            LocalDataStore.CleanupResult enforced = LocalDataStore.enforceRetention(root);
            check(enforced.deletedFiles == 4 && enforced.failedFiles == 0, "retention deletes expired records and diagnostics");
            check(!oldLeave.exists() && !oldNotif.exists() && !oldMarks.exists() && !oldDiag.exists(),
                    "expired records and diagnostics deleted");
            check(freshBlock.isFile(), "fresh record preserved");
            check(oldArchive.isFile() && oldScopedArchive.isFile(), "archives never auto deleted by retention");
            check(cfg.isFile() && new File(root, LocalDataStore.RETENTION_CONFIG_PATH).isFile() && oldUnknown.isFile(),
                    "config, retention setting, and unknown file preserved");

            Config.write(new File(root, LocalDataStore.RETENTION_CONFIG_PATH), "{broken");
            check(LocalDataStore.getRetentionDays(root) == LocalDataStore.RETENTION_FOREVER,
                    "corrupted retention file falls back to forever");
        } finally {
            deleteTree(root);
        }
    }

    private static void testStagedRestorePreviewCommitAndDiscard() throws Exception {
        File base = Files.createTempDirectory("feishukit-staged-restore-test-").toFile();
        File source = new File(base, "source");
        File target = new File(base, "target");
        try {
            Config.write(new File(source, "fucklark_cfg.json"), Config.snapshot());
            Config.write(new File(source, "leave_log.txt"), "backup-leave");
            Config.write(new File(source, "notif_archive.txt"), "backup-notif");
            Config.write(new File(source, "resign_tracker/profiles.json"), "{\"1001\":{\"name\":\"测试\"}}");

            ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
            DataMigration.writeBackup(zipBytes, DataMigration.collect(source), "com.ss.android.lark");
            byte[] archive = zipBytes.toByteArray();

            Config.write(new File(target, "leave_log.txt"), "existing-leave");
            Config.write(new File(target, "host_keep.txt"), "keep-me");

            DataMigration.StagedRestore preview = DataMigration.prepareRestore(new ByteArrayInputStream(archive), target);
            check(preview.format == 2 && ModuleBuild.VERSION.equals(preview.moduleVersion), "staged preview reports version");
            check("com.ss.android.lark".equals(preview.sourcePackage) && preview.createdAt > 0, "staged preview reports source and date");
            check(preview.dataFileCount == 4 && preview.totalBytes > 0, "staged preview reports count and size");
            check(preview.overwriteCount == 1 && preview.newFileCount == 3, "staged preview reports overwrite scope");
            check(preview.stageDir.isDirectory() && "existing-leave".equals(Config.read(new File(target, "leave_log.txt"))),
                    "prepareRestore stages without touching target");

            DataMigration.discardRestore(preview);
            check(!preview.stageDir.exists() && !hasTempRestoreDir(target), "discard cleans temporary stage directory");
            check("existing-leave".equals(Config.read(new File(target, "leave_log.txt"))), "discard preserves target");

            boolean commitAfterDiscardBlocked = false;
            try {
                DataMigration.commitRestore(preview);
            } catch (IOException expected) {
                commitAfterDiscardBlocked = true;
            }
            check(commitAfterDiscardBlocked, "cannot commit after discard");

            DataMigration.StagedRestore stale = DataMigration.prepareRestore(new ByteArrayInputStream(archive), target);
            File arrived = new File(target, "notif_archive.txt");
            Config.write(arrived, "arrived after preview");
            boolean staleRejected = false;
            try { DataMigration.commitRestore(stale); }
            catch (IOException changed) { staleRejected = true; }
            check(staleRejected && "arrived after preview".equals(Config.read(arrived))
                    && !hasTempRestoreDir(target), "restore refuses new overwrites after preview");

            DataMigration.StagedRestore toCommit = DataMigration.prepareRestore(new ByteArrayInputStream(archive), target);
            int restored = DataMigration.commitRestore(toCommit);
            check(restored == 4 && !toCommit.stageDir.exists() && !hasTempRestoreDir(target),
                    "commitRestore applies staged files and cleans temp directory");
            check("backup-leave".equals(Config.read(new File(target, "leave_log.txt")))
                    && "backup-notif".equals(Config.read(new File(target, "notif_archive.txt")))
                    && "keep-me".equals(Config.read(new File(target, "host_keep.txt")))
                    && !new File(target, "manifest.json").exists(),
                    "commitRestore overwrites target files without touching unknown files");

            boolean doubleCommitBlocked = false;
            try {
                DataMigration.commitRestore(toCommit);
            } catch (IOException expected) {
                doubleCommitBlocked = true;
            }
            check(doubleCommitBlocked, "cannot commit twice");

            LocalDataStore.StorageSummary before = LocalDataStore.inspect(target);
            Config.write(arrived, "a much longer record added after the cleanup confirmation was opened");
            File added = new File(target, "kicked_1234.txt");
            Config.write(added, "new");
            LocalDataStore.clearConfirmed(target, before, LocalDataStore.Category.RECORDS);
            check(added.isFile() && arrived.isFile() && !new File(target, "leave_log.txt").exists(),
                    "cleanup skips new and modified files outside the confirmed snapshot");

            byte[][] invalidZips = new byte[][]{
                buildZip("../escape.txt", "evil"),
                buildZip("leave_log.txt", "no-manifest"),
                buildZip("manifest.json", "{\"format\":99}", "leave_log.txt", "bad-format"),
                buildZip("manifest.json", "{\"format\":2}", "resign_tracker/profiles.json", "{bad-json"),
                buildZip("manifest.json", "{\"format\":2}")
            };
            for (int i = 0; i < invalidZips.length; i++) {
                boolean failed = false;
                try {
                    DataMigration.prepareRestore(new ByteArrayInputStream(invalidZips[i]), target);
                } catch (Exception expected) {
                    failed = true;
                }
                check(failed && !hasTempRestoreDir(target), "invalid backup cleans temp stage #" + i);
            }
        } finally {
            deleteTree(base);
        }
    }
}
