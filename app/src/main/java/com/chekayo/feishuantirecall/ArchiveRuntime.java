package com.chekayo.feishuantirecall;

import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import java.io.File;
import java.lang.reflect.Method;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/** 当前范围通知独立于文件上传；切号后先切换到空目录，再刷新该范围的数据。 */
public final class ArchiveRuntime {
    private static volatile Context context;
    private static volatile ClassLoader loader;
    private static volatile ArchiveScope session;
    private static volatile ArchiveOptions options = new ArchiveOptions(true, 60);
    private static boolean installed;
    private static long revision;
    private static String sentFingerprint = "";
    private static long lastPushAttempt;

    public static synchronized void install(Context app, ClassLoader hostLoader) {
        if (installed) return;
        installed = true; context = app.getApplicationContext(); loader = hostLoader;
        java.util.concurrent.ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            public Thread newThread(Runnable run) { Thread thread = new Thread(run, "archive-scope-watch"); thread.setDaemon(true); return thread; }
        });
        worker.scheduleWithFixedDelay(new Runnable() {
            public void run() { try { tick(); } catch (Throwable ignored) { Diag.once("档案范围同步暂不可用，将自动重试"); } }
        }, 0, 2, TimeUnit.SECONDS);
        if (app.getApplicationContext() instanceof Application) DepartureBanner.install((Application) app.getApplicationContext());
    }

    public static ArchiveScope readOwner(Context ctx, ClassLoader hostLoader) {
        try {
            Class<?> type = hostLoader.loadClass("com.ss.android.lark.passport_api.IPassportApi");
            Method apiGetter = hostLoader.loadClass("com.ss.android.lark.utils.ApiUtils").getMethod("getApi", Class.class);
            Object api = apiGetter.invoke(null, type);
            if (api == null || !Boolean.TRUE.equals(type.getMethod("isLogin").invoke(api))) return null;
            String account = (String) type.getMethod("getUserId").invoke(api);
            String tenant = (String) type.getMethod("getTenantId").invoke(api);
            // 切换发生在两个 getter 之间时拒绝拼接旧账号和新企业。
            if (!account.equals(type.getMethod("getUserId").invoke(api))
                    || !tenant.equals(type.getMethod("getTenantId").invoke(api))) return null;
            return new ArchiveScope(ctx.getPackageName(), account, tenant, 0);
        } catch (Throwable ignored) { return null; }
    }

    private static synchronized void tick() throws Exception {
        Context ctx = context; if (ctx == null) return;
        ArchiveScope owner = readOwner(ctx, loader);
        boolean changed = owner == null ? session != null : session == null || !owner.sameOwner(session);
        if (revision == 0 || changed) {
            long stored = ArchiveScopeStore.read(new File(ctx.getFilesDir(), "archive_scope_revision.json")).optLong("revision", 0);
            revision = Math.max(Math.max(stored + 1, revision + 1), System.currentTimeMillis());
            ArchiveScopeStore.write(new File(ctx.getFilesDir(), "archive_scope_revision.json"),
                    new org.json.JSONObject().put("revision", revision).toString());
            session = owner == null ? null : new ArchiveScope(owner.source, owner.account, owner.tenant, revision);
            AccountPaths.currentUid = session == null ? "" : session.account;
            if (session != null) {
                ArchiveScopeStore.ensure(ctx.getFilesDir(), session);
                ArchiveScopeStore.activate(ctx.getFilesDir(), ctx.getPackageName(), session, revision);
            } else ArchiveScopeStore.activate(ctx.getFilesDir(), ctx.getPackageName(), null, revision);
            DepartureBanner.scopeChanged();
            Diag.w("档案当前范围已切换，旧数据保持隔离");
        }
        Bundle state = bundle(session); state.putLong("revision", revision);
        Bundle response = ctx.getContentResolver().call(ConfigProvider.URI, "archiveActivate", null, state);
        if (response != null && response.getBoolean("ok")) {
            options = new ArchiveOptions(response.getBoolean("enabled", true), response.getInt("minutes", 60));
            ArchiveScope expected = session;
            if (expected != null && isCurrent(expected)) {
                long[] acknowledged = response.getLongArray("acknowledged");
                if (acknowledged != null && acknowledged.length > 0) {
                    java.util.List<Long> ids = new java.util.ArrayList<Long>();
                    for (long id : acknowledged) ids.add(id);
                    synchronized (Config.PROFILES_LOCK) { EmploymentEvents.acknowledge(expected.directory(ctx.getFilesDir()), ids); }
                }
                String fingerprint = expected.key() + ":" + expected.revision;
                for (String name : ArchiveScopeStore.JSON_FILES) {
                    File file = new File(expected.directory(ctx.getFilesDir()), name);
                    fingerprint += ":" + file.length() + ":" + file.lastModified();
                }
                // Switching back to an existing identity restores its own files even before a new API run.
                long now = android.os.SystemClock.elapsedRealtime();
                if (!fingerprint.equals(sentFingerprint) && now - lastPushAttempt >= 5000) {
                    lastPushAttempt = now;
                    if (ArchiveSync.pushAll() && isCurrent(expected)) sentFingerprint = fingerprint;
                }
            }
        }
    }

    public static ArchiveScope current(Context ctx) {
        if (ctx == null) ctx = Config.appContextForSync();
        if (ctx == null) return null;
        if (Config.MODULE_PKG.equals(ctx.getPackageName())) return ArchiveScopeStore.active(ctx.getFilesDir());
        ClassLoader cl = loader == null ? ctx.getClassLoader() : loader;
        ArchiveScope owner = readOwner(ctx, cl);
        ArchiveScope active = session;
        if (owner == null) return null;
        // 在两秒观察周期内，界面也立即转到新范围；此时还不允许写入或发送任务。
        return active != null && owner.sameOwner(active) ? active : owner;
    }

    public static ArchiveScope activeSession() { return session; }

    public static boolean isCurrent(ArchiveScope expected) {
        ArchiveScope active = current(context);
        return expected != null && expected.sameSession(active) && expected.sameSession(session);
    }
    public static ArchiveOptions options(Context ctx) {
        return Config.MODULE_PKG.equals(ctx.getPackageName()) ? ArchiveOptions.read(ctx.getFilesDir()) : options;
    }
    public static void saveOptions(Context ctx, ArchiveOptions value) throws Exception {
        if (Config.MODULE_PKG.equals(ctx.getPackageName())) ArchiveOptions.save(ctx.getFilesDir(), value);
        else {
            Bundle bundle = new Bundle(); bundle.putBoolean("enabled", value.enabled); bundle.putInt("minutes", value.minutes);
            Bundle reply = ctx.getContentResolver().call(ConfigProvider.URI, "archiveOptionsSet", null, bundle);
            if (reply == null || !reply.getBoolean("ok")) throw new java.io.IOException("设置未保存");
        }
        options = value;
    }
    static Bundle bundle(ArchiveScope scope) {
        Bundle bundle = new Bundle();
        if (scope != null) {
            bundle.putString("uid", scope.account); bundle.putString("tenant", scope.tenant);
            bundle.putString("source", scope.source); bundle.putLong("revision", scope.revision);
        }
        return bundle;
    }
    static ArchiveScope fromBundle(String source, Bundle bundle) {
        try { return bundle == null ? null : new ArchiveScope(source, bundle.getString("uid"),
                bundle.getString("tenant"), bundle.getLong("revision")); } catch (Exception ignored) { return null; }
    }
    public static String key(Context ctx) {
        ArchiveScope scope = current(ctx); return scope == null ? "unavailable" : scope.key() + ":" + scope.revision;
    }
    private ArchiveRuntime() { }
}
