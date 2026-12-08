package com.chekayo.feishuantirecall;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Iterator;
import org.json.JSONObject;

/** 接收端先接受有序的范围变更，再接受完全匹配范围的文件；文件传输不能切换当前账号。 */
final class ArchiveScopeStore {
    static final String[] JSON_FILES = {"profiles.json", "resigned_all.json", "employment_events.json", "organization_tree.json"};

    static synchronized boolean activate(File files, String source, ArchiveScope scope, long revision) throws Exception {
        if (source == null || !source.matches("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")) throw new IllegalArgumentException();
        if (scope != null && (!source.equals(scope.source) || revision != scope.revision)) throw new IllegalArgumentException();
        JSONObject state = read(new File(files, "archive_scope_state.json"));
        JSONObject hosts = state.optJSONObject("hosts"); if (hosts == null) hosts = new JSONObject();
        JSONObject previous = hosts.optJSONObject(source);
        long oldRevision = previous == null ? -1 : previous.optLong("revision", -1);
        ArchiveScope old = previous == null ? null : ArchiveScope.from(previous.optJSONObject("scope"));
        if (revision < oldRevision || revision == oldRevision && !(scope == null ? old == null : scope.sameSession(old))) return false;
        if (scope != null) ensure(files, scope);
        if (revision == oldRevision) return true;
        hosts.put(source, new JSONObject().put("revision", revision).put("scope", scope == null ? JSONObject.NULL : scope.json()));
        state.put("hosts", hosts);
        String selected = state.optString("selected", "");
        if (selected.isEmpty() || selected.equals(source)) state.put("selected", source);
        write(new File(files, "archive_scope_state.json"), state.toString());
        return true;
    }

    static synchronized ArchiveScope active(File files) {
        try {
            JSONObject state = read(new File(files, "archive_scope_state.json"));
            return active(files, state.optString("selected", ""));
        } catch (Exception ignored) { return null; }
    }

    static synchronized ArchiveScope active(File files, String source) {
        try {
            JSONObject hosts = read(new File(files, "archive_scope_state.json")).optJSONObject("hosts");
            JSONObject host = hosts == null ? null : hosts.optJSONObject(source);
            return host == null ? null : ArchiveScope.from(host.optJSONObject("scope"));
        } catch (Exception ignored) { return null; }
    }

    static synchronized boolean accepts(File files, ArchiveScope scope) {
        return scope != null && scope.sameSession(active(files, scope.source));
    }

    static synchronized void select(File files, String source) throws Exception {
        JSONObject state = read(new File(files, "archive_scope_state.json"));
        JSONObject hosts = state.optJSONObject("hosts");
        if (hosts == null || !hosts.has(source)) throw new IllegalArgumentException("Unknown source");
        state.put("selected", source); write(new File(files, "archive_scope_state.json"), state.toString());
    }

    static synchronized String[] sources(File files) {
        try {
            JSONObject hosts = read(new File(files, "archive_scope_state.json")).optJSONObject("hosts");
            java.util.ArrayList<String> result = new java.util.ArrayList<String>();
            if (hosts != null) { Iterator<String> it = hosts.keys(); while (it.hasNext()) result.add(it.next()); }
            return result.toArray(new String[0]);
        } catch (Exception ignored) { return new String[0]; }
    }

    static synchronized void ensure(File files, ArchiveScope scope) throws Exception {
        File directory = scope.directory(files);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create isolated archive");
        for (String name : JSON_FILES) {
            File file = new File(directory, name);
            if (!file.exists()) write(file, "{}");
        }
    }

    static JSONObject read(File file) throws Exception {
        if (!file.exists()) return new JSONObject();
        if (file.length() > 16 * 1024 * 1024) throw new IOException("Archive too large");
        try (FileInputStream input = new FileInputStream(file); java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            byte[] bytes = new byte[8192]; int count;
            while ((count = input.read(bytes)) != -1) {
                if (output.size() + count > 16 * 1024 * 1024) throw new IOException("Archive too large");
                output.write(bytes, 0, count);
            }
            return new JSONObject(new String(output.toByteArray(), "UTF-8"));
        }
    }

    static void write(File file, String value) throws Exception { writeBytes(file, value.getBytes("UTF-8")); }
    static void writeBytes(File file, byte[] value) throws Exception {
        File parent = file.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot create archive directory");
        File temp = new File(parent, file.getName() + ".scope.tmp");
        try (FileOutputStream output = new FileOutputStream(temp)) {
            output.write(value); output.flush(); output.getFD().sync();
        }
        if (!temp.renameTo(file)) {
            try { Replace26.move(temp, file); }
            catch (Exception | LinkageError error) { temp.delete(); throw new IOException("Atomic archive replacement failed", error); }
        }
    }
    private static final class Replace26 {
        static void move(File temp, File target) throws IOException {
            java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }
    private ArchiveScopeStore() { }
}
