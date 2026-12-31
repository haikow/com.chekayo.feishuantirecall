package com.chekayo.feishuantirecall;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 当前应用本地模块文件的只读统计、安全分类清理与保留期执行器。 */
final class LocalDataStore {
    public static final String DIAG_LOG_PATH = "fucklark_log.txt";
    public static final String RETENTION_CONFIG_PATH = "data_retention.json";
    public static final int RETENTION_FOREVER = 0;
    public static final int RETENTION_7_DAYS = 7;
    public static final int RETENTION_30_DAYS = 30;
    public static final int RETENTION_90_DAYS = 90;
    public static final int[] RETENTION_OPTIONS = {
        RETENTION_FOREVER, RETENTION_7_DAYS, RETENTION_30_DAYS, RETENTION_90_DAYS
    };

    private static final long DAY_MILLIS = 86_400_000L;
    private static final long MAX_RETENTION_FILE_BYTES = 4096L;

    public enum Category {
        CONFIG("配置", false, "模块开关、归档选项与保留期设置"),
        RECORDS("记录", true, "后台消息存档、被踢群记录、退群记录、屏蔽日志与撤回标记"),
        ARCHIVES("档案", true, "组织成员档案、离职记录与历史快照"),
        DIAGNOSTICS("诊断", true, "本地诊断日志（fucklark_log.txt）");

        public final String label;
        public final boolean clearable;
        public final String scope;

        Category(String label, boolean clearable, String scope) {
            this.label = label;
            this.clearable = clearable;
            this.scope = scope;
        }
    }

    public static final class ManagedFile {
        public final File file;
        public final String path;
        public final Category category;
        public final long bytes;
        public final long lastModified;

        ManagedFile(File file, String path, Category category, long bytes, long lastModified) {
            this.file = file;
            this.path = path;
            this.category = category;
            this.bytes = bytes;
            this.lastModified = lastModified;
        }
    }

    public static final class CategorySummary {
        public final Category category;
        public final int fileCount;
        public final long totalBytes;
        public final List<ManagedFile> files;

        CategorySummary(Category category, int fileCount, long totalBytes, List<ManagedFile> files) {
            this.category = category;
            this.fileCount = fileCount;
            this.totalBytes = totalBytes;
            this.files = Collections.unmodifiableList(files);
        }
    }

    public static final class StorageSummary {
        public final int totalFiles;
        public final long totalBytes;
        public final Map<Category, CategorySummary> categories;
        public final int retentionDays;

        StorageSummary(int totalFiles, long totalBytes, Map<Category, CategorySummary> categories, int retentionDays) {
            this.totalFiles = totalFiles;
            this.totalBytes = totalBytes;
            this.categories = Collections.unmodifiableMap(categories);
            this.retentionDays = retentionDays;
        }

        public CategorySummary get(Category category) {
            return categories.get(category);
        }

        public int clearableFiles() {
            int count = 0;
            for (Category c : Category.values()) {
                if (c.clearable) count += get(c).fileCount;
            }
            return count;
        }

        public long clearableBytes() {
            long bytes = 0L;
            for (Category c : Category.values()) {
                if (c.clearable) bytes += get(c).totalBytes;
            }
            return bytes;
        }
    }

    public static final class CleanupResult {
        public final int deletedFiles;
        public final int failedFiles;
        public final long freedBytes;

        CleanupResult(int deletedFiles, int failedFiles, long freedBytes) {
            this.deletedFiles = deletedFiles;
            this.failedFiles = failedFiles;
            this.freedBytes = freedBytes;
        }

        static CleanupResult empty() {
            return new CleanupResult(0, 0, 0L);
        }
    }

    private LocalDataStore() {}

    public static boolean isValidRetentionDays(int days) {
        return days == RETENTION_FOREVER
                || days == RETENTION_7_DAYS
                || days == RETENTION_30_DAYS
                || days == RETENTION_90_DAYS;
    }

    public static String formatRetention(int days) {
        if (days == RETENTION_7_DAYS) return "7 天";
        if (days == RETENTION_30_DAYS) return "30 天";
        if (days == RETENTION_90_DAYS) return "90 天";
        return "永久（默认）";
    }

    public static String formatBytes(long bytes) {
        if (bytes < 0L) bytes = 0L;
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    static Category classify(String relPath) {
        if (relPath == null || relPath.isEmpty() || "manifest.json".equals(relPath)) return null;
        if (DIAG_LOG_PATH.equals(relPath)) return Category.DIAGNOSTICS;
        if (RETENTION_CONFIG_PATH.equals(relPath)) return Category.CONFIG;
        if (!DataMigration.allowed(relPath)) return null;
        if ("fucklark_cfg.json".equals(relPath)
                || "archive_options.json".equals(relPath)) {
            return Category.CONFIG;
        }
        if (relPath.startsWith("archive_v2/")
                || relPath.startsWith("resign_tracker/")
                || (relPath.startsWith("accounts/") && relPath.contains("/resign_tracker/"))) {
            return Category.ARCHIVES;
        }
        return Category.RECORDS;
    }

    public static StorageSummary inspect(File root) {
        Map<Category, List<ManagedFile>> buckets = new EnumMap<Category, List<ManagedFile>>(Category.class);
        for (Category c : Category.values()) {
            buckets.put(c, new ArrayList<ManagedFile>());
        }
        int retentionDays = getRetentionDays(root);
        File rootCanonical = canonicalSafeRoot(root);
        if (rootCanonical == null) {
            return buildSummary(buckets, retentionDays);
        }
        List<ManagedFile> files = collectManagedFiles(root, rootCanonical);
        for (ManagedFile item : files) {
            buckets.get(item.category).add(item);
        }
        return buildSummary(buckets, retentionDays);
    }

    public static int getRetentionDays(File root) {
        File rootCanonical = canonicalSafeRoot(root);
        if (rootCanonical == null) return RETENTION_FOREVER;
        File file = new File(root, RETENTION_CONFIG_PATH);
        if (!isSafeFile(rootCanonical, file)) return RETENTION_FOREVER;
        long len = file.length();
        if (len <= 0L || len > MAX_RETENTION_FILE_BYTES) return RETENTION_FOREVER;
        try {
            JSONObject obj = new JSONObject(readSmallUtf8(file));
            if (!obj.has("days")) return RETENTION_FOREVER;
            Object raw = obj.get("days");
            if (!(raw instanceof Number)) return RETENTION_FOREVER;
            double d = ((Number) raw).doubleValue();
            int days = ((Number) raw).intValue();
            if (d != days || !isValidRetentionDays(days)) return RETENTION_FOREVER;
            return days;
        } catch (Throwable ignored) {
            return RETENTION_FOREVER;
        }
    }

    public static synchronized void setRetentionDays(File root, int days) throws IOException {
        if (!isValidRetentionDays(days)) {
            throw new IllegalArgumentException("不支持的保留期天数: " + days);
        }
        if (root == null) throw new IOException("存储目录无效");
        if (root.exists() && isSymbolicLink(root)) throw new IOException("拒绝访问符号链接目录");
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("无法创建存储目录");
        File rootCanonical = canonicalSafeRoot(root);
        if (rootCanonical == null) throw new IOException("存储目录不可用");
        File target = new File(root, RETENTION_CONFIG_PATH);
        if (target.exists() && isSymbolicLink(target)) throw new IOException("拒绝覆盖符号链接文件");
        try {
            String json = new JSONObject().put("days", days).toString();
            AtomicFiles.write(target, json.getBytes("UTF-8"));
        } catch (IOException io) {
            throw io;
        } catch (Exception failure) {
            throw new IOException("保留期配置写入失败", failure);
        }
    }

    public static CleanupResult enforceRetention(File root) {
        return enforceRetention(root, System.currentTimeMillis());
    }

    static synchronized CleanupResult enforceRetention(File root, long nowMillis) {
        int days = getRetentionDays(root);
        if (days <= 0) return CleanupResult.empty();
        File rootCanonical = canonicalSafeRoot(root);
        if (rootCanonical == null) return CleanupResult.empty();
        long cutoff = nowMillis - days * DAY_MILLIS;
        List<ManagedFile> all = collectManagedFiles(root, rootCanonical);
        List<ManagedFile> expired = new ArrayList<ManagedFile>();
        for (ManagedFile item : all) {
            if (item.category != Category.RECORDS && item.category != Category.DIAGNOSTICS) continue;
            if (item.lastModified > 0L && item.lastModified < cutoff) {
                expired.add(item);
            }
        }
        return deleteManagedFiles(rootCanonical, expired);
    }

    static synchronized CleanupResult clearConfirmed(File root, StorageSummary summary, Category category) {
        if (category != null && !category.clearable) throw new IllegalArgumentException("配置受保护");
        File canonical = canonicalSafeRoot(root);
        if (canonical == null || summary == null) throw new IllegalArgumentException("清理范围已失效");
        List<ManagedFile> selected = new ArrayList<>();
        for (Category group : Category.values()) {
            if (group.clearable && (category == null || category == group)) selected.addAll(summary.get(group).files);
        }
        return deleteManagedFiles(canonical, selected);
    }

    private static CleanupResult deleteManagedFiles(File rootCanonical, List<ManagedFile> files) {
        if (files.isEmpty()) return CleanupResult.empty();
        int deleted = 0;
        int failed = 0;
        long freed = 0L;
        for (ManagedFile item : files) {
            Category category = classify(item.path);
            if (category == null || !category.clearable || !isSafeFile(rootCanonical, item.file)
                    || item.bytes != item.file.length() || item.lastModified != item.file.lastModified()) {
                failed++;
                continue;
            }
            long size = item.file.length();
            if (item.file.delete()) {
                deleted++;
                freed += Math.max(0L, size);
            } else {
                failed++;
            }
        }
        return new CleanupResult(deleted, failed, freed);
    }

    private static List<ManagedFile> collectManagedFiles(File root, File rootCanonical) {
        List<ManagedFile> out = new ArrayList<ManagedFile>();
        Set<String> seen = new HashSet<String>();
        for (DataMigration.FileItem item : DataMigration.collect(root)) {
            addManagedIfSafe(out, seen, rootCanonical, item.file, item.path);
        }
        addManagedIfSafe(out, seen, rootCanonical, new File(root, RETENTION_CONFIG_PATH), RETENTION_CONFIG_PATH);
        File diag = new File(root, DIAG_LOG_PATH);
        addManagedIfSafe(out, seen, rootCanonical, diag, DIAG_LOG_PATH);
        return out;
    }

    private static void addManagedIfSafe(List<ManagedFile> out, Set<String> seen,
                                         File rootCanonical, File file, String relPath) {
        Category category = classify(relPath);
        if (category == null || !seen.add(relPath)) return;
        if (!isSafeFile(rootCanonical, file)) return;
        out.add(new ManagedFile(file, relPath, category, Math.max(0L, file.length()), file.lastModified()));
    }

    private static StorageSummary buildSummary(Map<Category, List<ManagedFile>> buckets, int retentionDays) {
        Map<Category, CategorySummary> map = new EnumMap<Category, CategorySummary>(Category.class);
        int totalFiles = 0;
        long totalBytes = 0L;
        for (Category c : Category.values()) {
            List<ManagedFile> list = buckets.get(c);
            long bytes = 0L;
            for (ManagedFile item : list) bytes += item.bytes;
            map.put(c, new CategorySummary(c, list.size(), bytes, list));
            totalFiles += list.size();
            totalBytes += bytes;
        }
        return new StorageSummary(totalFiles, totalBytes, map, retentionDays);
    }

    static File canonicalSafeRoot(File root) {
        if (root == null || !root.isDirectory() || isSymbolicLink(root)) return null;
        try {
            return root.getCanonicalFile();
        } catch (IOException ignored) {
            return null;
        }
    }

    static boolean isSafeDirectory(File rootCanonical, File dir) {
        if (rootCanonical == null || dir == null || !dir.isDirectory() || isSymbolicLink(dir)) return false;
        try {
            File canonical = dir.getCanonicalFile();
            if (!isSameOrDescendant(rootCanonical, canonical)) return false;
            return !hasSymlinkBetween(rootCanonical, dir);
        } catch (IOException ignored) {
            return false;
        }
    }

    static boolean isSafeFile(File rootCanonical, File file) {
        if (rootCanonical == null || file == null || !file.isFile() || isSymbolicLink(file)) return false;
        try {
            File canonical = file.getCanonicalFile();
            if (canonical.equals(rootCanonical) || !isSameOrDescendant(rootCanonical, canonical)) return false;
            return !hasSymlinkBetween(rootCanonical, file);
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean hasSymlinkBetween(File rootCanonical, File target) throws IOException {
        File cursor = target.getAbsoluteFile();
        for (int depth = 0; depth < 32 && cursor != null; depth++) {
            if (isSymbolicLink(cursor)) return true;
            if (cursor.getCanonicalFile().equals(rootCanonical)) return false;
            cursor = cursor.getParentFile();
        }
        return true;
    }

    private static boolean isSameOrDescendant(File rootCanonical, File candidateCanonical) {
        if (candidateCanonical.equals(rootCanonical)) return true;
        String rootPath = rootCanonical.getPath();
        String prefix = rootPath.endsWith(File.separator) ? rootPath : rootPath + File.separator;
        return candidateCanonical.getPath().startsWith(prefix);
    }

    static boolean isSymbolicLink(File file) {
        if (file == null) return false;
        try {
            return Symlink26.isSymbolicLink(file);
        } catch (LinkageError unavailable) {
            Boolean osResult = SymlinkOs.isSymbolicLink(file);
            if (osResult != null) return osResult.booleanValue();
            return isCanonicalMismatch(file);
        } catch (Throwable ignored) {
            return isCanonicalMismatch(file);
        }
    }

    private static boolean isCanonicalMismatch(File file) {
        try {
            File parent = file.getAbsoluteFile().getParentFile();
            File resolved = parent == null
                    ? file.getAbsoluteFile()
                    : new File(parent.getCanonicalFile(), file.getName());
            return !resolved.getCanonicalFile().equals(resolved.getAbsoluteFile());
        } catch (IOException ignored) {
            return true;
        }
    }

    private static String readSmallUtf8(File file) throws IOException {
        try (FileInputStream input = new FileInputStream(file);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int count;
            while ((count = input.read(buf)) != -1) {
                if (output.size() + count > MAX_RETENTION_FILE_BYTES) {
                    throw new IOException("配置文件超出大小限制");
                }
                output.write(buf, 0, count);
            }
            return output.toString("UTF-8");
        }
    }

    private static final class Symlink26 {
        static boolean isSymbolicLink(File file) {
            return java.nio.file.Files.isSymbolicLink(file.toPath());
        }
    }

    private static final class SymlinkOs {
        static Boolean isSymbolicLink(File file) {
            try {
                android.system.StructStat stat = android.system.Os.lstat(file.getPath());
                return Boolean.valueOf(android.system.OsConstants.S_ISLNK(stat.st_mode));
            } catch (Throwable ignored) {
                return null;
            }
        }
    }
}
