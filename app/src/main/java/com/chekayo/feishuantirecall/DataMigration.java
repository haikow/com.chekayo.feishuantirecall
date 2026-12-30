package com.chekayo.feishuantirecall;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Exports and restores module-owned configuration and persistent archives through Android SAF. */
public final class DataMigration {
    private static final int REQ_EXPORT = 0x6F31;
    private static final int REQ_IMPORT = 0x6F32;
    private static final long MAX_BACKUP_BYTES = 32L * 1024L * 1024L;
    private static final int BUF_SIZE = 32 * 1024;
    private static final Pattern UID_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern LEGACY_KICKED_PATTERN = Pattern.compile("kicked_[A-Za-z0-9_-]+\\.txt");
    private static final Pattern ACCOUNT_KICKED_PATTERN = Pattern.compile("kicked_[0-9]+\\.txt");
    private static final Pattern RECALL_MARKS_FILE_PATTERN = Pattern.compile("[0-9]+\\.marks");
    private static final Pattern RECALL_MARKS_PATH_PATTERN = Pattern.compile("recall_marks/[0-9]+\\.marks");
    private static final Pattern ACCOUNT_PATH_PATTERN = Pattern.compile(
            "accounts/[A-Za-z0-9_-]+/(resign_tracker/(profiles|resigned_all|resigned_latest)\\.json|notif_archive\\.txt|leave_log\\.txt|kicked_[0-9]+\\.txt)");

    private static volatile boolean installed;
    private static final AtomicInteger pendingRequest = new AtomicInteger(0);

    private DataMigration() {}

    public static synchronized void install() {
        if (installed) return;
        installed = true;
        try {
            HookBridge.hookAllMethods(Activity.class, "onActivityResult",
                    "migration.Activity.onActivityResult", new HookBridge.Callback() {
                @Override protected void after(HookBridge.CallFrame p) {
                    int request = (Integer) p.args[0];
                    int result = (Integer) p.args[1];
                    Intent data = (Intent) p.args[2];
                    Activity activity = (Activity) p.thisObject;
                    handleActivityResult(activity, request, result, data);
                }
            });
        } catch (Throwable t) {
            installed = false;
            logWarn("migration result hook failed", t);
        }
    }

    /** Handles SAF export/import results from either LauncherActivity or the hooked host Activity. */
    public static boolean handleActivityResult(Activity activity, int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_EXPORT && requestCode != REQ_IMPORT) return false;
        if (!pendingRequest.compareAndSet(requestCode, 0)) return false;
        if (activity == null || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return true;
        }
        if (requestCode == REQ_EXPORT) exportAsync(activity, data.getData());
        else importAsync(activity, data.getData());
        return true;
    }

    public static void chooseExport(Context context) {
        Activity activity = activityOf(context);
        if (activity == null) { toast(context, "无法取得当前页面，不能打开文件选择器"); return; }
        try {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/zip");
            String day = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            i.putExtra(Intent.EXTRA_TITLE, "FeishuKit-backup-" + day + ".zip");
            pendingRequest.set(REQ_EXPORT);
            activity.startActivityForResult(i, REQ_EXPORT);
        } catch (Throwable t) {
            pendingRequest.compareAndSet(REQ_EXPORT, 0);
            toast(context, "打开导出位置失败: " + safeMessage(t));
        }
    }

    public static void chooseImport(Context context) {
        Activity activity = activityOf(context);
        if (activity == null) { toast(context, "无法取得当前页面，不能打开文件选择器"); return; }
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/zip");
            pendingRequest.set(REQ_IMPORT);
            activity.startActivityForResult(i, REQ_IMPORT);
        } catch (Throwable t) {
            pendingRequest.compareAndSet(REQ_IMPORT, 0);
            toast(context, "打开备份文件失败: " + safeMessage(t));
        }
    }

    private static void exportAsync(final Activity activity, final Uri uri) {
        new Thread(new Runnable() {
            @Override public void run() {
                File temporary = null;
                try {
                    List<FileItem> files = collect(activity.getFilesDir());
                    temporary = File.createTempFile("backup-", ".zip", activity.getCacheDir());
                    writeBackup(new FileOutputStream(temporary), files, activity.getPackageName());
                    try (InputStream input = new BufferedInputStream(new FileInputStream(temporary));
                         OutputStream output = activity.getContentResolver().openOutputStream(uri, "wt")) {
                        if (output == null) throw new java.io.IOException("目标文件不可写");
                        transfer(input, output, Long.MAX_VALUE);
                    }
                    done(activity, "备份完成，共 " + files.size() + " 个数据文件");
                } catch (Throwable t) {
                    logWarn("export backup failed", t);
                    done(activity, "备份失败: " + safeMessage(t));
                } finally {
                    if (temporary != null) temporary.delete();
                }
            }
        }, "fucklark-backup-export").start();
    }

    private static void importAsync(final Activity activity, final Uri uri) {
        new Thread(new Runnable() {
            @Override public void run() {
                File stage = null;
                boolean committed = false;
                try {
                    File root = activity.getFilesDir();
                    stage = File.createTempFile("restore-", ".tmp", root);
                    if (!stage.delete() || !stage.mkdir()) throw new java.io.IOException("无法创建临时目录");
                    InputStream raw = activity.getContentResolver().openInputStream(uri);
                    if (raw == null) throw new Exception("备份文件不可读");
                    Set<String> extracted = extractValidated(raw, stage);
                    if (!extracted.contains("manifest.json")) throw new Exception("不是有效的 FeishuKit 备份");
                    JSONObject manifest = new JSONObject(readText(new File(stage, "manifest.json")));
                    int format = manifest.optInt("format", 0);
                    if (format != 1 && format != 2) throw new Exception("不支持的备份格式");
                    validateJsonFiles(stage, extracted);
                    int restored = restoreFiles(stage, root, extracted);
                    committed = true;
                    if (extracted.contains("fucklark_cfg.json")) {
                        Config.setFilesDir(root);
                        Config.load();
                        Config.syncAfterRestore(activity);
                    }
                    boolean synced = Config.MODULE_PKG.equals(activity.getPackageName()) || ArchiveSync.pushAll();
                    done(activity, "本地已恢复 " + restored + " 个数据文件" +
                            (synced ? "，建议重启飞书" : "，档案尚未同步"));
                } catch (Throwable t) {
                    logWarn("import backup failed", t);
                    done(activity, (committed ? "本地已恢复，同步失败：" : "恢复失败：") + safeMessage(t));
                } finally { deleteTree(stage); }
            }
        }, "fucklark-backup-import").start();
    }

    static List<FileItem> collect(File root) {
        List<FileItem> out = new ArrayList<FileItem>();
        if (root == null || !root.isDirectory()) return out;
        addIfFile(out, root, "fucklark_cfg.json");
        addIfFile(out, root, "block_log.json");
        addIfFile(out, root, "archive_options.json");
        collectScoped(out, root, new File(root, "archive_v2"), 0);
        addIfFile(out, root, "notif_archive.txt");
        addIfFile(out, root, "leave_log.txt");
        File[] top = root.listFiles();
        if (top != null) {
            for (File f : top) {
                if (f.isFile() && LEGACY_KICKED_PATTERN.matcher(f.getName()).matches()) {
                    out.add(new FileItem(f, f.getName()));
                }
            }
        }
        addIfFile(out, root, "resign_tracker/resigned_all.json");
        addIfFile(out, root, "resign_tracker/resigned_latest.json");
        addIfFile(out, root, "resign_tracker/profiles.json");

        File accountsDir = new File(root, "accounts");
        File[] accountDirs = accountsDir.isDirectory() ? accountsDir.listFiles() : null;
        if (accountDirs != null) {
            for (File accDir : accountDirs) {
                if (!accDir.isDirectory()) continue;
                String uid = accDir.getName();
                if (!UID_PATTERN.matcher(uid).matches()) continue;
                String prefix = "accounts/" + uid + "/";
                addIfFile(out, root, prefix + "resign_tracker/profiles.json");
                addIfFile(out, root, prefix + "resign_tracker/resigned_all.json");
                addIfFile(out, root, prefix + "resign_tracker/resigned_latest.json");
                addIfFile(out, root, prefix + "notif_archive.txt");
                addIfFile(out, root, prefix + "leave_log.txt");
                File[] accFiles = accDir.listFiles();
                if (accFiles != null) {
                    for (File f : accFiles) {
                        if (f.isFile() && ACCOUNT_KICKED_PATTERN.matcher(f.getName()).matches()) {
                            out.add(new FileItem(f, prefix + f.getName()));
                        }
                    }
                }
            }
        }

        File marksDir = new File(root, "recall_marks");
        File[] markFiles = marksDir.isDirectory() ? marksDir.listFiles() : null;
        if (markFiles != null) {
            for (File f : markFiles) {
                if (f.isFile() && RECALL_MARKS_FILE_PATTERN.matcher(f.getName()).matches()) {
                    out.add(new FileItem(f, "recall_marks/" + f.getName()));
                }
            }
        }
        return out;
    }

    private static void addIfFile(List<FileItem> out, File root, String path) {
        File f = new File(root, path);
        if (f.isFile()) out.add(new FileItem(f, path));
    }

    private static void collectScoped(List<FileItem> out, File root, File directory, int depth) {
        if (depth > 7 || !directory.isDirectory()) return;
        File[] files = directory.listFiles(); if (files == null) return;
        for (File file : files) {
            if (file.isDirectory()) collectScoped(out, root, file, depth + 1);
            else {
                String path = root.toURI().relativize(file.toURI()).getPath();
                if (allowedScoped(path)) out.add(new FileItem(file, path));
            }
        }
    }
    private static boolean allowedScoped(String path) {
        return path.matches("archive_v2/[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+/accounts/[1-9][0-9]{0,23}/tenants/[1-9][0-9]{0,23}/(profiles|resigned_all|employment_events|archive_sync_meta|organization_tree)\\.json")
                || path.matches("archive_v2/[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+/history_snapshot/(history_profiles|history_resigned)\\.json");
    }
    static boolean allowed(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/")
                || path.indexOf('\\') >= 0 || path.contains("..")) {
            return false;
        }
        if ("manifest.json".equals(path)
                || "fucklark_cfg.json".equals(path)
                || "block_log.json".equals(path)
                || "notif_archive.txt".equals(path)
                || "leave_log.txt".equals(path)
                || "resign_tracker/resigned_all.json".equals(path)
                || "resign_tracker/resigned_latest.json".equals(path)
                || "resign_tracker/profiles.json".equals(path)) {
            return true;
        }
        if ("archive_options.json".equals(path) || allowedScoped(path)) return true;
        if (LEGACY_KICKED_PATTERN.matcher(path).matches()) return true;
        if (RECALL_MARKS_PATH_PATTERN.matcher(path).matches()) return true;
        if (ACCOUNT_PATH_PATTERN.matcher(path).matches()) return true;
        return false;
    }

    static Set<String> extractValidated(InputStream raw, File stage) throws Exception {
        Set<String> names = new HashSet<String>();
        String stageCanonical = stage.getCanonicalPath();
        if (!stageCanonical.endsWith(File.separator)) stageCanonical += File.separator;
        ZipInputStream zip = new ZipInputStream(new BufferedInputStream(raw));
        long total = 0;
        try {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                String name = e.getName().replace('\\', '/');
                if (e.isDirectory()) continue;
                if (!allowed(name) || name.startsWith("/") || name.contains("..") || !names.add(name))
                    throw new Exception("备份包含非法文件: " + name);
                File dst = new File(stage, name);
                if (!dst.getCanonicalPath().startsWith(stageCanonical))
                    throw new Exception("备份包含非法路径: " + name);
                File parent = dst.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new Exception("无法创建临时目录");
                OutputStream out = new BufferedOutputStream(new FileOutputStream(dst));
                try {
                    total += transfer(zip, out, MAX_BACKUP_BYTES - total);
                } finally { out.close(); }
                zip.closeEntry();
            }
        } finally { zip.close(); }
        return names;
    }

    private static void validateJsonFiles(File stage, Set<String> names) throws Exception {
        for (String name : names) {
            if (name.endsWith(".json")) validateJson(name, readText(new File(stage, name)));
        }
    }

    private static void validateJson(String name, String text) throws Exception {
        try {
            String json = text.trim();
            if ("fucklark_cfg.json".equals(name)) Config.validateBackup(new JSONObject(json));
            else if (json.startsWith("{")) new JSONObject(json);
            else if (json.startsWith("[")) new JSONArray(json);
            else throw new IllegalArgumentException();
        } catch (Exception invalid) {
            throw new java.io.IOException("数据无效：" + name, invalid);
        }
    }

    static synchronized int restoreFiles(File stage, File root, Set<String> paths) throws java.io.IOException {
        if (!root.isDirectory() && !root.mkdirs()) throw new java.io.IOException("无法创建目标目录");
        File rollback = File.createTempFile("rollback-", ".tmp", root);
        if (!rollback.delete() || !rollback.mkdir()) throw new java.io.IOException("无法创建回滚目录");
        List<String> replaced = new ArrayList<String>();
        boolean keepOriginals = false;
        try {
            for (String path : paths) {
                if ("manifest.json".equals(path)) continue;
                File source = new File(stage, path);
                File target = new File(root, path);
                File original = new File(rollback, path);
                ensureParent(target);
                if (target.exists()) {
                    ensureParent(original);
                    if (!target.isFile() || !target.renameTo(original))
                        throw new java.io.IOException("无法暂存原文件：" + target.getName());
                }
                replaced.add(path);
                if (!source.renameTo(target)) throw new java.io.IOException("无法恢复：" + target.getName());
            }
            return replaced.size();
        } catch (Exception failure) {
            for (int index = replaced.size() - 1; index >= 0; index--) {
                String path = replaced.get(index);
                File target = new File(root, path);
                File original = new File(rollback, path);
                if (target.exists() && !target.delete()) keepOriginals = true;
                if (original.exists() && !original.renameTo(target)) keepOriginals = true;
            }
            if (keepOriginals) throw new java.io.IOException("回滚未完成，原件保留在 " + rollback.getName(), failure);
            throw new java.io.IOException("已撤销本次写入，" + safeMessage(failure), failure);
        } finally {
            if (!keepOriginals) deleteTree(rollback);
        }
    }

    private static void ensureParent(File file) throws java.io.IOException {
        File parent = file.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new java.io.IOException("无法创建目标目录");
    }

    static void writeBackup(OutputStream output, List<FileItem> files, String sourcePackage) throws Exception {
        try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(output))) {
            JSONObject manifest = new JSONObject();
            manifest.put("format", 2);
            manifest.put("moduleVersion", ModuleBuild.VERSION);
            manifest.put("createdAt", System.currentTimeMillis());
            manifest.put("sourcePackage", sourcePackage);
            byte[] header = manifest.toString().getBytes("UTF-8");
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(header);
            zip.closeEntry();
            long remaining = MAX_BACKUP_BYTES - header.length;
            for (FileItem item : files) {
                if (!allowed(item.path)) throw new java.io.IOException("无法备份：" + item.path);
                zip.putNextEntry(new ZipEntry(item.path));
                try (InputStream input = new BufferedInputStream(new FileInputStream(item.file))) {
                    if (item.path.endsWith(".json")) {
                        ByteArrayOutputStream data = new ByteArrayOutputStream();
                        remaining -= transfer(input, data, remaining);
                        validateJson(item.path, data.toString("UTF-8"));
                        data.writeTo(zip);
                    } else {
                        remaining -= transfer(input, zip, remaining);
                    }
                }
                zip.closeEntry();
            }
        }
    }

    private static long transfer(InputStream input, OutputStream output, long limit) throws java.io.IOException {
        byte[] buffer = new byte[BUF_SIZE];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > limit) throw new java.io.IOException("备份解压后超过 32 MiB");
            output.write(buffer, 0, count);
        }
        return total;
    }

    private static String readText(File file) throws Exception {
        try (InputStream input = new FileInputStream(file)) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            transfer(input, data, MAX_BACKUP_BYTES);
            return data.toString("UTF-8");
        }
    }

    private static Activity activityOf(Context context) {
        Context c = context;
        for (int i = 0; i < 10 && c != null; i++) {
            if (c instanceof Activity) return (Activity) c;
            if (!(c instanceof ContextWrapper)) break;
            Context next = ((ContextWrapper) c).getBaseContext();
            if (next == c) break;
            c = next;
        }
        return null;
    }

    private static void done(final Activity a, final String text) {
        a.runOnUiThread(new Runnable() { @Override public void run() { toast(a, text); } });
    }

    private static void logWarn(String msg, Throwable t) {
        try { android.util.Log.w("fucklark", msg, t); } catch (Throwable ignored) {}
        try { HookBridge.log("[fucklark] " + msg + ": " + t); } catch (Throwable ignored) {}
    }

    private static void toast(Context c, String text) { Toast.makeText(c, text, Toast.LENGTH_LONG).show(); }
    private static String safeMessage(Throwable t) { return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage(); }
    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteTree(c);
        f.delete();
    }

    static final class FileItem {
        final File file; final String path;
        FileItem(File file, String path) { this.file = file; this.path = path; }
    }
}
