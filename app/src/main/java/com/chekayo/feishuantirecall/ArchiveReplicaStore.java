package com.chekayo.feishuantirecall;

import java.io.File;
import java.io.IOException;

/** 推送的账号由发送方提供，接收进程不以自己缓存的账号猜测归属。 */
final class ArchiveReplicaStore {
    private static final int MAX_BYTES = 16 * 1024 * 1024;

    static synchronized void save(File files, String uid, String name, byte[] bytes) throws Exception {
        throw new SecurityException("旧同步协议未提供企业和当前会话修订，拒绝写入");
    }

    static synchronized void save(File files, ArchiveScope scope, String name, byte[] bytes) throws Exception {
        if (files == null || scope == null || !ArchiveScopeStore.accepts(files, scope))
            throw new SecurityException("档案范围已变化，拒绝旧任务");
        if (name == null || !name.matches("[A-Za-z0-9_]+\\.(json|txt)"))
            throw new IllegalArgumentException("invalid archive name");
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) throw new IllegalArgumentException("invalid payload");
        if (name.endsWith(".json")) new org.json.JSONObject(new String(bytes, "UTF-8"));
        // 控制范围、文件写入共用同一锁，提交不能与账号切换交错。
        synchronized (ArchiveScopeStore.class) {
            if (!ArchiveScopeStore.accepts(files, scope)) throw new SecurityException("Stale archive scope");
            if (HistoricalArchiveScanner.isSnapshotFileName(name)) {
                File snapDir = HistoricalArchiveScanner.hostSnapshotDir(files, scope.source);
                ArchiveScopeStore.writeBytes(new File(snapDir, name), bytes);
                return;
            }
            ArchiveScopeStore.ensure(files, scope);
            if ("employment_events.json".equals(name)) {
                synchronized (EmploymentEvents.class) {
                org.json.JSONObject incoming = new org.json.JSONObject(new String(bytes, "UTF-8"));
                File destination = new File(scope.directory(files), name);
                org.json.JSONObject current = ArchiveScopeStore.read(destination);
                ArchiveScopeStore.write(destination, EmploymentEvents.mergeReplica(current, incoming).toString());
                return;
                }
            }
            ArchiveScopeStore.writeBytes(new File(scope.directory(files), name), bytes);
        }
    }

    private ArchiveReplicaStore() {}
}
