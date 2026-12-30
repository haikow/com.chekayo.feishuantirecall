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
    private static volatile ArchiveOptions options = new ArchiveOptions(false, ArchiveOptions.DEFAULT_MINUTES);
    private static boolean installed;
    private static java.util.concurrent.ScheduledExecutorService workerExecutor;
    private static long revision;
    private static String sentFingerprint = "";
    private static long lastPushAttempt = -10000L;

    public static synchronized void install(Context app, ClassLoader hostLoader) {
        if (installed) return;
        installed = true; context = app.getApplicationContext(); loader = hostLoader;
        java.util.concurrent.ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            public Thread newThread(Runnable run) { Thread thread = new Thread(run, "archive-scope-watch"); thread.setDaemon(true); return thread; }
        });
        workerExecutor = worker;
        worker.execute(new Runnable() {
            public void run() { HistoricalArchiveScanner.compactStoredArchives(context.getFilesDir()); }
        });
        worker.scheduleWithFixedDelay(new Runnable() {
            public void run() { try { tick(); } catch (Throwable ignored) { Diag.once("档案范围同步暂不可用，将自动重试"); } }
        }, 0, 2, TimeUnit.SECONDS);
        if (app.getApplicationContext() instanceof Application) DepartureBanner.install((Application) app.getApplicationContext());
    }

    /** 桌面模块打开请求拉取时：在后台先激活当前范围（规避 ColorOS 等拦截后台拉起导致尚未 activate），再立即推送全量副本与历史快照。 */
    public static void onPullRequested() {
        Runnable task = new Runnable() {
            @Override public void run() {
                try {
                    synchronized (ArchiveRuntime.class) {
                        sentFingerprint = "";
                        lastPushAttempt = -10000L;
                    }
                    ArchiveSync.invalidateHistoryPushCache();
                    tick();
                } catch (Throwable ignored) { }
            }
        };
        java.util.concurrent.ScheduledExecutorService exec = workerExecutor;
        if (exec != null) {
            exec.execute(task);
        } else {
            Thread t = new Thread(task, "archive-pull-now");
            t.setDaemon(true);
            t.start();
        }
    }

    public static ArchiveScope readOwner(Context ctx, ClassLoader hostLoader) {
        if (ctx == null || hostLoader == null) return null;
        try {
            Class<?> type = hostLoader.loadClass("com.ss.android.lark.passport_api.IPassportApi");
            Method apiGetter = hostLoader.loadClass("com.ss.android.lark.utils.ApiUtils").getMethod("getApi", Class.class);
            Object api = apiGetter.invoke(null, type);
            if (api == null) {
                Diag.once("档案身份读取: Passport 服务尚未就绪");
                return null;
            }
            Boolean login = invokeBooleanIfPresent(type, api, "isLogin");
            if (Boolean.FALSE.equals(login)) {
                Diag.once("档案身份读取: 当前宿主未登录");
                return null;
            }
            String account = readPassportField(type, api, "getUserId");
            String tenant = readPassportTenant(type, api);
            if (!ArchiveScope.validId(account) || !ArchiveScope.validId(tenant)) {
                Diag.once("档案身份读取: 账号或企业标识暂未就绪");
                return null;
            }
            // 切换发生在两个 getter 之间时拒绝拼接旧账号和新企业。
            String account2 = readPassportField(type, api, "getUserId");
            String tenant2 = readPassportTenant(type, api);
            if (!account.equals(account2) || !tenant.equals(tenant2)) return null;
            return new ArchiveScope(ctx.getPackageName(), account, tenant, 0);
        } catch (Throwable error) {
            Diag.once("档案身份读取失败: " + error.getClass().getSimpleName());
            return null;
        }
    }

    private static Boolean invokeBooleanIfPresent(Class<?> type, Object target, String methodName) {
        try {
            Object value = type.getMethod(methodName).invoke(target);
            return value instanceof Boolean ? (Boolean) value : null;
        } catch (NoSuchMethodException ignored) {
            return null;
        } catch (Throwable ignored) {
            return Boolean.FALSE;
        }
    }

    private static String readPassportField(Class<?> type, Object target, String methodName) {
        try {
            Object value = type.getMethod(methodName).invoke(target);
            return value instanceof String ? ((String) value).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String readPassportTenant(Class<?> type, Object api) {
        String tenant = readPassportField(type, api, "getTenantId");
        if (ArchiveScope.validId(tenant)) return tenant;
        for (String holderMethod : new String[] {"getUser", "getAccount", "getCurrentUser"}) {
            try {
                Object holder = type.getMethod(holderMethod).invoke(api);
                if (holder == null) continue;
                String nested = readPassportField(holder.getClass(), holder, "getTenantId");
                if (ArchiveScope.validId(nested)) return nested;
            } catch (Throwable ignored) { }
        }
        return "";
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
                try {
                    int migrated = LegacyArchiveMigration.migrateScope(ctx.getFilesDir(), session);
                    if (migrated > 0) Diag.w("档案范围就绪，已迁入本宿主旧档案 " + migrated + " 条");
                } catch (Throwable error) {
                    android.util.Log.w("LarkOrgApi", "范围就绪时迁移旧档案失败: " + error.getClass().getSimpleName());
                    Diag.once("档案范围就绪迁移失败: " + error.getClass().getSimpleName());
                }
            } else ArchiveScopeStore.activate(ctx.getFilesDir(), ctx.getPackageName(), null, revision);
            DepartureBanner.scopeChanged();
            Diag.w(session == null ? "档案当前范围未确认，等待登录就绪" : "档案当前范围已切换，旧数据保持隔离");
        }
        Bundle state = bundle(session); state.putLong("revision", revision);
        Bundle response = ctx.getContentResolver().call(ConfigProvider.URI, "archiveActivate", null, state);
        if (response == null || !response.getBoolean("ok")) {
            Diag.once("档案范围同步至模块进程未获确认，将自动重试");
            return;
        }
        options = new ArchiveOptions(response.getBoolean("enabled", false), response.getInt("minutes", ArchiveOptions.DEFAULT_MINUTES));
        ArchiveScope expected = session;
        if (expected != null && isCurrent(expected)) {
            long[] acknowledged = response.getLongArray("acknowledged");
            if (acknowledged != null && acknowledged.length > 0) {
                java.util.List<Long> ids = new java.util.ArrayList<Long>();
                for (long id : acknowledged) ids.add(id);
                synchronized (Config.PROFILES_LOCK) { EmploymentEvents.acknowledge(expected.directory(ctx.getFilesDir()), ids); }
            }
            String fingerprint = expected.key() + ":" + expected.revision
                    + "|" + HistoricalArchiveScanner.hostRawFingerprint(ctx.getFilesDir());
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
