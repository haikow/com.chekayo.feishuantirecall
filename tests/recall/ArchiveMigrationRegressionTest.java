package com.chekayo.feishuantirecall;

import android.content.Context;
import android.content.ContextWrapper;
import com.chekayo.larkresign.OrganizationApiCompat;
import com.chekayo.larkresign.OrganizationApiCompat.RequestBuilder;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Regression suite for PR #17:
 * - Immediate scope-ready legacy archive migration without department traversal
 * - 7.x numeric UID & 8.x MD5 account directory tenantless migration + chatter_type preservation
 * - Strict multi-account / multi-tenant isolation & cross-file tenant conflict rejection
 * - Idempotent re-runs, derived resigned_all.json self-healing, and corrupted file resilience
 * - Historical baseline isolation in EmploymentEvents (no false resignation alerts on first live observation)
 * - Standalone module remote legacy candidate verification gates
 * - Passport identity reader nested tenant fallbacks, fail-closed login errors, torn-read rejection, and desensitized Diag logs
 * - OrganizationApiCollector checkpoint restoration preserving early migration counts
 */
public final class ArchiveMigrationRegressionTest {
    static int checks;

    static void check(boolean ok, String label) {
        checks++;
        if (!ok) throw new AssertionError(label);
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }

    static File newTempDir(String prefix) {
        File dir = new File("build/archive-regression-" + prefix + "-" + System.nanoTime());
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IllegalStateException("Cannot create temp dir: " + dir);
        }
        return dir;
    }

    static void writeText(File file, String content) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        Config.write(file, content);
    }

    static String findMd5DirName(String account) {
        for (String name : LegacyArchiveMigration.ownAccountDirNames(account)) {
            if (!name.equals(account)) return name;
        }
        throw new AssertionError("MD5 directory alias missing for account " + account);
    }

    static void immediateScopeMigrationAndAccountDirFormats() throws Exception {
        File files = newTempDir("immediate");
        try {
            String account = "70001";
            String tenant = "90001";
            String md5Dir = findMd5DirName("0070001");
            check(LegacyArchiveMigration.ownAccountDirNames("0070001").contains("70001"),
                    "leading-zero account normalizes to canonical numeric directory");
            check(md5Dir.length() == 32 && md5Dir.equals(findMd5DirName(account)),
                    "8.x MD5 directory alias computed from normalized UID");

            // 1. 7.x numeric account directory: profiles.json without tenant_id
            File numericDir = new File(files, "accounts/" + account + "/resign_tracker");
            JSONObject legacyProfiles = new JSONObject()
                    .put("101", new JSONObject()
                            .put("id", "101")
                            .put("name", "王小明")
                            .put("department", "研发中心/客户端")
                            .put("employee_id", "E101")
                            .put("chatter_type", 1)
                            .put("is_resigned", false)
                            .put("first_seen", 1700000000000L))
                    .put("102", new JSONObject()
                            .put("id", "102")
                            .put("name", "告警机器人")
                            .put("chatter_type", 2)
                            .put("is_resigned", true))
                    .put("109", new JSONObject()
                            .put("id", "109"));
            writeText(new File(numericDir, "profiles.json"), legacyProfiles.toString(1));

            // 2. 8.x MD5 account directory: resigned_all.json (object) + resigned_latest.json (array) without tenant_id
            File hashDir = new File(files, "accounts/" + md5Dir + "/resign_tracker");
            JSONObject legacyResignedAll = new JSONObject()
                    .put("103", new JSONObject()
                            .put("id", "103")
                            .put("name", "李前辈")
                            .put("position", "资深工程师")
                            .put("resigned_at", 1705000000000L));
            writeText(new File(hashDir, "resigned_all.json"), legacyResignedAll.toString(1));

            JSONArray legacyResignedLatest = new JSONArray()
                    .put(new JSONObject()
                            .put("chatter_id", "104")
                            .put("name", "赵同事")
                            .put("chatter_type", 1)
                            .put("is_resigned", "true")
                            .put("update_time", 1706000000L));
            writeText(new File(hashDir, "resigned_latest.json"), legacyResignedLatest.toString(1));

            // Execute immediate scope-ready migration with zero department traversal
            ArchiveScope scope = new ArchiveScope("com.ss.android.lark", account, tenant, 1L);
            int migrated = LegacyArchiveMigration.migrateScope(files, scope);
            check(migrated == 4, "all 4 eligible own-account legacy records migrated immediately: got " + migrated);

            File scopedProfilesFile = new File(scope.directory(files), "profiles.json");
            File scopedResignedFile = new File(scope.directory(files), "resigned_all.json");
            JSONObject profiles = ArchiveScopeStore.read(scopedProfilesFile);
            JSONObject resigned = ArchiveScopeStore.read(scopedResignedFile);

            JSONObject p101 = profiles.optJSONObject("101");
            check(p101 != null && tenant.equals(p101.optString("tenant_id"))
                            && "王小明".equals(p101.optString("name"))
                            && "研发中心/客户端".equals(p101.optString("department"))
                            && p101.optInt("chatter_type", 0) == 1
                            && !p101.optBoolean("is_resigned", true)
                            && "在职".equals(p101.optString("employment_status"))
                            && p101.optLong("legacy_imported_at", 0) > 0,
                    "active non-roster historical profile migrated with chatter_type and legacy_imported_at");

            JSONObject p109 = profiles.optJSONObject("109");
            check(p109 != null && p109.optLong("legacy_imported_at", 0) > 0,
                    "minimal ID-only legacy record still stamped with legacy_imported_at");

            check(!profiles.has("102") && !resigned.has("102"), "bot excluded from legacy migration");

            JSONObject r103 = resigned.optJSONObject("103");
            JSONObject r104 = resigned.optJSONObject("104");
            check(r103 != null && "李前辈".equals(r103.optString("name"))
                            && r103.optBoolean("legacy_imported", false)
                            && r103.optLong("resigned_at", 0) == 1705000000000L,
                    "8.x MD5 tenantless resigned_all record migrated into derived resigned_all.json");
            check(r104 != null && "赵同事".equals(r104.optString("name"))
                            && profiles.getJSONObject("104").optInt("chatter_type", 0) == 1
                            && r104.optLong("resigned_at", 0) == 1706000000L,
                    "8.x MD5 tenantless array resigned_latest record migrated with chatter_id");

            check(new File(numericDir, "profiles.json").isFile()
                            && new File(hashDir, "resigned_all.json").isFile()
                            && new File(hashDir, "resigned_latest.json").isFile(),
                    "legacy source files preserved untouched");
        } finally {
            deleteTree(
                    files);
        }
    }

    static void tenantAndAccountIsolationAndCrossFileConflicts() throws Exception {
        File files = newTempDir("isolation");
        try {
            String account = "70001";
            String tenant = "90001";

            // 1. Global resign_tracker: tenantless rejected, explicit+paired accepted
            File globalDir = new File(files, "resign_tracker");
            writeText(new File(globalDir, "profiles.json"), new JSONObject()
                    .put("201", new JSONObject().put("id", "201").put("name", "GlobalTenantless"))
                    .put("203", new JSONObject().put("id", "203").put("tenant_id", tenant).put("name", "GlobalMatched"))
                    .toString(1));
            writeText(new File(globalDir, "resigned_all.json"), new JSONObject()
                    .put("202", new JSONObject().put("id", "202").put("name", "GlobalResignedNoTenant"))
                    .put("203", new JSONObject().put("id", "203").put("resigned_at", 1701000000000L))
                    .toString(1));

            // 2. Another account's directory (numeric + MD5): tenantless strictly rejected
            File otherNumeric = new File(files, "accounts/88888/resign_tracker");
            writeText(new File(otherNumeric, "profiles.json"), new JSONObject()
                    .put("204", new JSONObject().put("id", "204").put("name", "OtherAccountProfile"))
                    .toString(1));
            File otherHash = new File(files, "accounts/" + findMd5DirName("88888") + "/resign_tracker");
            writeText(new File(otherHash, "resigned_all.json"), new JSONObject()
                    .put("205", new JSONObject().put("id", "205").put("name", "OtherAccountResigned"))
                    .toString(1));

            // 3. Own account directory with foreign/conflicting tenant markers across all 3 files
            File ownDir = new File(files, "accounts/" + account + "/resign_tracker");
            writeText(new File(ownDir, "profiles.json"), new JSONObject()
                    // 206: marked external in profiles.json
                    .put("206", new JSONObject().put("id", "206").put("tenant_id", "99999").put("name", "ExternalClient"))
                    // 208: marked home tenant in profiles.json, conflicts with resigned_all.json below
                    .put("208", new JSONObject().put("id", "208").put("tenant_id", tenant).put("name", "ConflictMember"))
                    // 209: corrupted key != id mismatch
                    .put("209", new JSONObject().put("id", "210").put("name", "TamperedKey"))
                    .toString(1));
            writeText(new File(ownDir, "resigned_all.json"), new JSONObject()
                    // 206: tenantless duplicate in resigned_all must still be blocked by profiles.json foreign tenant
                    .put("206", new JSONObject().put("id", "206").put("name", "ExternalClient"))
                    // 207: ONLY marked foreign in resigned_all.json (absent from profiles.json!)
                    .put("207", new JSONObject().put("id", "207").put("tenant_id", "99999").put("name", "ForeignInResignedAll"))
                    // 208: conflicting foreign tenant in resigned_all.json
                    .put("208", new JSONObject().put("id", "208").put("tenant_id", "99999").put("name", "ForeignConflict"))
                    .toString(1));
            writeText(new File(ownDir, "resigned_latest.json"), new JSONArray()
                    // 207: tenantless duplicate in resigned_latest must be blocked by resigned_all foreign tenant!
                    .put(new JSONObject().put("id", "207").put("name", "SneakyTenantlessDuplicate"))
                    // 208: tenantless duplicate must NOT bypass __CONFLICT__ to inject fields!
                    .put(new JSONObject().put("id", "208").put("position", "InjectedFromAmbiguousRow"))
                    .toString(1));

            ArchiveScope scope = new ArchiveScope("com.ss.android.lark", account, tenant, 1L);
            LegacyArchiveMigration.migrateScope(files, scope);

            JSONObject profiles = ArchiveScopeStore.read(new File(scope.directory(files), "profiles.json"));
            JSONObject resigned = ArchiveScopeStore.read(new File(scope.directory(files), "resigned_all.json"));

            check(!profiles.has("201") && !profiles.has("202"),
                    "global directory tenantless records strictly rejected");
            check(profiles.has("203") && resigned.has("203"),
                    "global directory record with explicit matching tenant and paired resignation accepted");
            check(!profiles.has("204") && !profiles.has("205"),
                    "other account numeric and MD5 directories tenantless records strictly rejected");
            check(!profiles.has("206") && !resigned.has("206"),
                    "external contact in own profiles.json cannot sneak in via tenantless resigned_all entry");
            check(!profiles.has("207") && !resigned.has("207"),
                    "foreign tenant in resigned_all.json blocks tenantless duplicate in resigned_latest.json");
            check(profiles.has("208") && "".equals(profiles.getJSONObject("208").optString("position")),
                    "conflicting explicit tenants across files block tenantless row from injecting data");
            check(!profiles.has("209") && !profiles.has("210"),
                    "mismatched object key and member id rejected");
        } finally {
            deleteTree(
                    files);
        }
    }

    static void idempotencyDerivedSelfHealAndCorruptedLegacyFile() throws Exception {
        File files = newTempDir("idempotent");
        boolean prevDiag = Config.diaglog;
        try {
            String account = "70002";
            String tenant = "90002";
            File ownDir = new File(files, "accounts/" + account + "/resign_tracker");
            writeText(new File(ownDir, "resigned_all.json"), new JSONObject()
                    .put("250", new JSONObject().put("id", "250").put("name", "陈离职").put("resigned_at", 1708000000000L))
                    .toString(1));

            ArchiveScope scope = new ArchiveScope("com.ss.android.lark", account, tenant, 1L);
            int first = LegacyArchiveMigration.migrateScope(files, scope);
            int second = LegacyArchiveMigration.migrateScope(files, scope);
            check(first == 1 && second == 0,
                    "migrateScope is idempotent on repeat execution: first=" + first + ", second=" + second);

            // Simulate interrupted/lost derived resigned_all.json while profiles.json already has the migrated row
            File resignedFile = new File(scope.directory(files), "resigned_all.json");
            writeText(resignedFile, "{}");
            check(ArchiveScopeStore.read(resignedFile).length() == 0, "derived resigned_all cleared for self-heal test");

            int retryChanged = LegacyArchiveMigration.migrateScope(files, scope);
            JSONObject repaired = ArchiveScopeStore.read(resignedFile);
            check(retryChanged == 0 && repaired.has("250") && "陈离职".equals(repaired.getJSONObject("250").optString("name")),
                    "migrateScope self-heals derived resigned_all.json even when profiles.json has 0 new changes");

            // Corrupted legacy file does not abort valid migration and writes desensitized Diag log
            Diag.setFilesDir(files);
            Diag.clear();
            Config.diaglog = true;
            writeText(new File(ownDir, "resigned_latest.json"), "{corrupted-json-payload");
            int afterCorrupt = LegacyArchiveMigration.migrateScope(files, scope);
            String diagText = Diag.read();
            check(afterCorrupt == 0 && ArchiveScopeStore.read(resignedFile).has("250"),
                    "corrupted legacy file skipped without harming migrated archive");
            check(diagText.contains("旧档案文件格式损坏")
                            && !diagText.contains(account)
                            && !diagText.contains(tenant)
                            && !diagText.contains("陈离职"),
                    "corrupted legacy file warning logged to Diag without PII");
        } finally {
            Config.diaglog = prevDiag;
            Diag.clear();
            deleteTree(
                    files);
        }
    }

    static void historicalBaselineDoesNotTriggerFalseResignationAlerts() throws Exception {
        File files = newTempDir("events");
        try {
            String account = "70003";
            String tenant = "90003";
            File ownDir = new File(files, "accounts/" + account + "/resign_tracker");
            // Both 301 and 302 were saved months ago while still employed (is_resigned=false)
            writeText(new File(ownDir, "profiles.json"), new JSONObject()
                    .put("301", new JSONObject().put("id", "301").put("name", "半年前离职同事").put("is_resigned", false))
                    .put("302", new JSONObject().put("id", "302").put("name", "仍在职同事").put("is_resigned", false))
                    .toString(1));

            ArchiveScope scope = new ArchiveScope("com.ss.android.lark", account, tenant, 1L);
            ArchiveScopeStore.ensure(files, scope);
            File profilesFile = new File(scope.directory(files), "profiles.json");
            // Simulate an upgraded 1.8.17 installation that already completed an empty/partial baseline
            EmploymentEvents.completed(profilesFile, true);

            // Step 1: Early legacy migration imports 301 & 302 with historical is_resigned=false
            int migrated = LegacyArchiveMigration.migrateScope(files, scope);
            check(migrated == 2, "imported 2 historical active profiles into baseline-complete scope");
            check(EmploymentEvents.pending(scope.directory(files)).isEmpty(),
                    "legacy migration itself never emits resignation events");

            // Step 2: Unrelated department flush runs BEFORE 301/302 are queried by MGET_CHATTERS
            JSONArray unrelatedBatch = new JSONArray().put(new JSONObject()
                    .put("id", "300")
                    .put("name", "同部门同事")
                    .put("tenant_id", tenant)
                    .put("chatter_type", "1")
                    .put("is_resigned", false)
                    .put("update_time", "1710000000"));
            ProfileBulk.mergeApiRoster(unrelatedBatch, profilesFile);

            JSONObject eventLedgerAfterUnrelated = ArchiveScopeStore.read(
                    new File(scope.directory(files), "employment_events.json"));
            JSONObject statesAfterUnrelated = eventLedgerAfterUnrelated.optJSONObject("last_states");
            check(statesAfterUnrelated != null
                            && statesAfterUnrelated.has("300")
                            && !statesAfterUnrelated.has("301")
                            && !statesAfterUnrelated.has("302"),
                    "intermediate flush skips legacy-only records so stale is_resigned=false never enters last_states");

            // Step 3: First live observation discovers 301 is already resigned, while 302 is still active
            JSONArray firstLiveBatch = new JSONArray()
                    .put(new JSONObject()
                            .put("id", "301")
                            .put("name", "半年前离职同事")
                            .put("tenant_id", tenant)
                            .put("chatter_type", "1")
                            .put("is_resigned", true)
                            .put("update_time", "1709000000"))
                    .put(new JSONObject()
                            .put("id", "302")
                            .put("name", "仍在职同事")
                            .put("tenant_id", tenant)
                            .put("chatter_type", "1")
                            .put("is_resigned", false)
                            .put("update_time", "1710000100"));
            ProfileBulk.mergeApiRoster(firstLiveBatch, profilesFile);

            check(EmploymentEvents.pending(scope.directory(files)).isEmpty(),
                    "first live discovery of historical resignation (301) must NOT fire false resignation alert");
            JSONObject resignedArchive = ArchiveScopeStore.read(new File(scope.directory(files), "resigned_all.json"));
            check(resignedArchive.has("301"),
                    "historical resignation discovered live is still archived into resigned_all.json");

            // Step 4: Later live observation sees 302 genuinely resign after live baseline was established
            JSONArray genuineResignBatch = new JSONArray()
                    .put(new JSONObject()
                            .put("id", "302")
                            .put("name", "仍在职同事")
                            .put("tenant_id", tenant)
                            .put("chatter_type", "1")
                            .put("is_resigned", true)
                            .put("update_time", "1715000000"));
            ProfileBulk.mergeApiRoster(genuineResignBatch, profilesFile);

            List<Long> pending = EmploymentEvents.pending(scope.directory(files));
            JSONArray events = ArchiveScopeStore.read(new File(scope.directory(files), "employment_events.json"))
                    .optJSONArray("events");
            check(pending.size() == 1 && events != null && events.length() == 1
                            && "302".equals(events.getJSONObject(0).optString("member_id")),
                    "subsequent real live false->true transition still fires resignation reminder");
        } finally {
            deleteTree(
                    files);
        }
    }

    static void remoteLegacyCandidatesRequireLiveOrLocalProof() throws Exception {
        File files = newTempDir("remote");
        try {
            String tenant = "90004";
            ArchiveScope scope = new ArchiveScope("com.ss.android.lark", "70004", tenant, 1L);
            ArchiveScopeStore.ensure(files, scope);
            File profilesFile = new File(scope.directory(files), "profiles.json");

            JSONObject remoteCandidates = new JSONObject()
                    .put("401", new JSONObject().put("id", "401").put("tenant_id", tenant).put("name", "UnprovenActive"))
                    .put("402", new JSONObject().put("id", "402").put("tenant_id", tenant).put("name", "RosterProven"))
                    .put("403", new JSONObject().put("id", "403").put("tenant_id", tenant).put("name", "SdkProvenResigned")
                            .put("is_resigned", true).put("legacy_was_resigned", true))
                    .put("404", new JSONObject().put("id", "404").put("tenant_id", tenant).put("name", "VerifiedButNotResigned")
                            .put("is_resigned", false));

            Set<String> rosterIds = new HashSet<String>(Collections.singletonList("402"));
            Set<String> verifiedIds = new HashSet<String>(Arrays.asList("403", "404"));
            int imported = LegacyArchiveMigration.importRows(
                    profilesFile, remoteCandidates, tenant, rosterIds, verifiedIds, false);

            JSONObject profiles = ArchiveScopeStore.read(profilesFile);
            check(imported == 2 && !profiles.has("401") && !profiles.has("404")
                            && profiles.has("402") && profiles.has("403"),
                    "standalone app remote candidates require roster membership or verified resignation proof");
        } finally {
            deleteTree(
                    files);
        }
    }

    static final class FakeContext extends ContextWrapper {
        FakeContext() { super(null); }
        @Override public String getPackageName() { return "com.ss.android.lark"; }
    }

    static Context allocateFakeContext() throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocate = unsafeClass.getMethod("allocateInstance", Class.class);
        return (Context) allocate.invoke(unsafe, FakeContext.class);
    }

    public static final class NestedHolder {
        private final String tenantId;
        public NestedHolder(String tenantId) { this.tenantId = tenantId; }
        public String getTenantId() { return tenantId; }
    }

    public interface FullPassport {
        boolean isLogin();
        String getUserId();
        String getTenantId();
        NestedHolder getUser();
        NestedHolder getAccount();
        NestedHolder getCurrentUser();
    }

    public interface NoLoginMethodPassport {
        String getUserId();
        NestedHolder getCurrentUser();
    }

    static volatile Object activePassportApi;

    public static final class PassportApiUtils {
        public static Object getApi(Class<?> ignored) {
            return activePassportApi;
        }
    }

    static ClassLoader passportLoader(final Class<?> passportInterface) {
        return new ClassLoader(ArchiveMigrationRegressionTest.class.getClassLoader()) {
            @Override public Class<?> loadClass(String name) throws ClassNotFoundException {
                if ("com.ss.android.lark.passport_api.IPassportApi".equals(name)) return passportInterface;
                if ("com.ss.android.lark.utils.ApiUtils".equals(name)) return PassportApiUtils.class;
                return super.loadClass(name);
            }
        };
    }

    static void passportReadOwnerFallbacksTornReadAndDiagnostics() throws Exception {
        File diagDir = newTempDir("passport-diag");
        boolean prevDiag = Config.diaglog;
        try {
            Context ctx = allocateFakeContext();
            Diag.setFilesDir(diagDir);
            Diag.clear();
            Config.diaglog = true;

            // 1. Null service -> returns null + desensitized Diag
            activePassportApi = null;
            check(ArchiveRuntime.readOwner(ctx, passportLoader(FullPassport.class)) == null,
                    "null Passport API returns null scope");

            // 2. Direct getUserId + getTenantId
            activePassportApi = new FullPassport() {
                public boolean isLogin() { return true; }
                public String getUserId() { return " 71001 "; }
                public String getTenantId() { return " 91001 "; }
                public NestedHolder getUser() { return null; }
                public NestedHolder getAccount() { return null; }
                public NestedHolder getCurrentUser() { return null; }
            };
            ArchiveScope direct = ArchiveRuntime.readOwner(ctx, passportLoader(FullPassport.class));
            check(direct != null && "71001".equals(direct.account) && "91001".equals(direct.tenant),
                    "direct Passport getters trimmed and resolved");

            // 3. Nested getAccount().getTenantId() fallback when top-level getTenantId() is empty
            activePassportApi = new FullPassport() {
                public boolean isLogin() { return true; }
                public String getUserId() { return "71002"; }
                public String getTenantId() { return ""; }
                public NestedHolder getUser() { return new NestedHolder(""); }
                public NestedHolder getAccount() { return new NestedHolder("91002"); }
                public NestedHolder getCurrentUser() { return null; }
            };
            ArchiveScope nested = ArchiveRuntime.readOwner(ctx, passportLoader(FullPassport.class));
            check(nested != null && "71002".equals(nested.account) && "91002".equals(nested.tenant),
                    "nested getAccount().getTenantId() fallback resolves tenant when direct getter is empty");

            // 4. Obfuscated/newer interface without isLogin() + getCurrentUser().getTenantId() fallback
            activePassportApi = new NoLoginMethodPassport() {
                public String getUserId() { return "71003"; }
                public NestedHolder getCurrentUser() { return new NestedHolder("91003"); }
            };
            ArchiveScope noLoginMethod = ArchiveRuntime.readOwner(ctx, passportLoader(NoLoginMethodPassport.class));
            check(noLoginMethod != null && "71003".equals(noLoginMethod.account) && "91003".equals(noLoginMethod.tenant),
                    "missing isLogin() method falls back cleanly when account and nested tenant IDs are valid");

            // 5. Existing isLogin() returning false or throwing exception must fail closed
            activePassportApi = new FullPassport() {
                public boolean isLogin() { throw new IllegalStateException("passport resetting"); }
                public String getUserId() { return "71004"; }
                public String getTenantId() { return "91004"; }
                public NestedHolder getUser() { return null; }
                public NestedHolder getAccount() { return null; }
                public NestedHolder getCurrentUser() { return null; }
            };
            check(ArchiveRuntime.readOwner(ctx, passportLoader(FullPassport.class)) == null,
                    "throwing isLogin() fails closed even if stale userId/tenantId remain");

            // 6. Mid-switch torn read between first and second check rejected
            activePassportApi = new FullPassport() {
                int tenantCalls = 0;
                public boolean isLogin() { return true; }
                public String getUserId() { return "71005"; }
                public String getTenantId() { return (++tenantCalls == 1) ? "91005" : "91006"; }
                public NestedHolder getUser() { return null; }
                public NestedHolder getAccount() { return null; }
                public NestedHolder getCurrentUser() { return null; }
            };
            check(ArchiveRuntime.readOwner(ctx, passportLoader(FullPassport.class)) == null,
                    "mid-switch torn read between account and tenant rejected");

            String logs = Diag.read();
            check(logs.contains("Passport 服务尚未就绪")
                            && !logs.contains("71004")
                            && !logs.contains("91004")
                            && !logs.contains("71005"),
                    "Passport diagnostic logs recorded and completely free of account/tenant IDs");
        } finally {
            activePassportApi = null;
            Config.diaglog = prevDiag;
            Diag.clear();
            deleteTree(diagDir);
        }
    }

    static void collectorCheckpointPreservesEarlyMigrationCount() throws Exception {
        File files = newTempDir("checkpoint");
        try {
            ArchiveScope scope = new ArchiveScope("com.ss.android.lark", "70009", "90009", 1L);
            ArchiveScopeStore.ensure(files, scope);
            File profilesFile = new File(scope.directory(files), "profiles.json");

            Class<?> runClass = Class.forName("com.chekayo.larkresign.OrganizationApiCollector$Run");
            Constructor<?> ctor = runClass.getDeclaredConstructor(
                    long.class, File.class, String.class, ClassLoader.class);
            ctor.setAccessible(true);
            Field scopeField = runClass.getDeclaredField("scope");
            scopeField.setAccessible(true);
            Field importedField = runClass.getDeclaredField("importedLegacy");
            importedField.setAccessible(true);
            Method snapshotMethod = runClass.getDeclaredMethod("snapshot");
            snapshotMethod.setAccessible(true);
            Method restoreCheckoutMethod = runClass.getDeclaredMethod("restoreCheckpoint");
            restoreCheckoutMethod.setAccessible(true);
            Method checkpointFileMethod = runClass.getDeclaredMethod("checkpointFile");
            checkpointFileMethod.setAccessible(true);

            // Previous run saved checkpoint with legacy_merged = 3
            Object previousRun = ctor.newInstance(1L, profilesFile, scope.account,
                    ArchiveMigrationRegressionTest.class.getClassLoader());
            scopeField.set(previousRun, scope);
            importedField.set(previousRun, 3);
            JSONObject savedState = (JSONObject) snapshotMethod.invoke(previousRun);
            File cpFile = (File) checkpointFileMethod.invoke(previousRun);
            writeText(cpFile, savedState.toString());

            // Resumed run performs early migration (delta = 5), restores checkpoint (3), then adds delta -> 8
            Object resumedRun = ctor.newInstance(2L, profilesFile, scope.account,
                    ArchiveMigrationRegressionTest.class.getClassLoader());
            scopeField.set(resumedRun, scope);
            int earlyMigrated = 5;
            boolean restored = ((Boolean) restoreCheckoutMethod.invoke(resumedRun)).booleanValue();
            int combined = ((Integer) importedField.get(resumedRun)).intValue() + earlyMigrated;
            importedField.set(resumedRun, combined);

            check(restored && ((Integer) importedField.get(resumedRun)).intValue() == 8,
                    "checkpoint restore preserves prior legacy_merged (3) + earlyMigrated delta (5) = 8");
        } finally {
            deleteTree(
                    files);
        }
    }

    static void multiAccountHistoricalAggregationScopeSwitchingAndReplicaSync() throws Exception {
        File hostFiles = newTempDir("multi-host");
        File moduleFiles = newTempDir("multi-module");
        try {
            String prevAccount = "610001";
            String prevTenant = "910001";
            String curAccount = "620002";
            String curTenant = "920002";
            String thirdAccount = "630003";
            String thirdTenant = "930003";
            String extTenant = "940004";

            // 1. Pre-1.8.2 global resign_tracker: tenantless resigned_all (as written by 1.8.14 mergeInto) + profiles
            File globalDir = new File(hostFiles, "resign_tracker");
            writeText(new File(globalDir, "resigned_all.json"), new JSONObject()
                    .put("5001", new JSONObject().put("id", "5001").put("name", "早期无租户前同事").put("update_time", "1690000000"))
                    .put("5002", new JSONObject().put("id", "5002").put("name", "前同事甲").put("update_time", "1700000000"))
                    .toString(1));
            writeText(new File(globalDir, "profiles.json"), new JSONObject()
                    .put("5002", new JSONObject().put("id", "5002").put("name", "前同事甲")
                            .put("tenant_id", prevTenant).put("company", "示例甲科技")
                            .put("department", "研发一部").put("is_home", true).put("is_resigned", false)
                            .put("bulk_at", 1695000000000L))
                    .toString(1));

            // 2. Former employer MD5 account directory (user can no longer log back into former enterprise)
            File prevAccDir = new File(hostFiles, "accounts/" + findMd5DirName(prevAccount) + "/resign_tracker");
            writeText(new File(prevAccDir, "profiles.json"), new JSONObject()
                    .put("5002", new JSONObject().put("id", "5002").put("name", "前同事甲")
                            .put("tenant_id", prevTenant).put("company", "示例甲科技")
                            .put("department", "研发一部").put("email", "member.a@example.test").put("is_home", true)
                            .put("chatter_type", 1).put("bulk_at", 1701000000000L))
                    // 5003: same tenant_id, missing individual company field -> should infer "示例甲科技"
                    .put("5003", new JSONObject().put("id", "5003").put("name", "前同事乙")
                            .put("tenant_id", prevTenant).put("position", "后端工程师").put("is_home", true)
                            .put("is_resigned", true).put("chatter_type", 1).put("roster_at", 1702000000000L))
                    .put("5004", new JSONObject().put("id", "5004").put("name", "在职同事丙")
                            .put("tenant_id", prevTenant).put("company", "示例甲科技")
                            .put("is_home", true).put("is_resigned", false).put("chatter_type", 1))
                    // 5005: bot must never appear in resigned list
                    .put("5005", new JSONObject().put("id", "5005").put("name", "通知机器人")
                            .put("tenant_id", prevTenant).put("chatter_type", 2).put("is_resigned", true))
                    // 5006: external partner contact who resigned
                    .put("5006", new JSONObject().put("id", "5006").put("name", "外部协作联系人")
                            .put("tenant_id", extTenant).put("company", "外部合作企业")
                            .put("is_home", false).put("is_resigned", true).put("chatter_type", 1))
                    .put("5011", new JSONObject().put("id", "5011").put("name", "旧版通知账号")
                            .put("tenant_id", prevTenant).put("is_home", true))
                    .toString(1));
            writeText(new File(prevAccDir, "resigned_latest.json"), new JSONArray()
                    .put(new JSONObject().put("id", "5007").put("name", "仅快照离职丁")
                            .put("tenant_id", prevTenant).put("update_time", 1703000000L).put("is_frozen", true))
                    .put(new JSONObject().put("id", "5005").put("name", "通知机器人"))
                    .put(new JSONObject().put("id", "5006").put("name", "外部协作联系人"))
                    .toString(1));

            // 3. Special legacy dirs seen on real installations: unknown & vc_static_cache
            writeText(new File(hostFiles, "accounts/unknown/resign_tracker/resigned_all.json"), new JSONObject()
                    .put("5008", new JSONObject().put("id", "5008").put("name", "未归属历史离职戊").put("update_time", 1689000000L))
                    .toString(1));
            writeText(new File(hostFiles, "accounts/vc_static_cache/resign_tracker/profiles.json"), new JSONObject()
                    .put("5009", new JSONObject().put("id", "5009").put("name", "缓存捕获联系人").put("department", "技术支持"))
                    .toString(1));

            // 4. Another archive_v2 historical login bucket
            ArchiveScope thirdScope = new ArchiveScope("com.ss.android.lark", thirdAccount, thirdTenant, 5L);
            ArchiveScopeStore.ensure(hostFiles, thirdScope);
            writeText(new File(thirdScope.directory(hostFiles), "profiles.json"), new JSONObject()
                    .put("5010", new JSONObject().put("id", "5010").put("name", "历史账号离职己")
                            .put("tenant_id", thirdTenant).put("company", "示例丙信息")
                            .put("is_home", true).put("is_resigned", true).put("chatter_type", 1)
                            .put("resigned_at", 1710000000L))
                    .toString(1));
            ResignedArchive.update(new File(thirdScope.directory(hostFiles), "profiles.json"),
                    ArchiveScopeStore.read(new File(thirdScope.directory(hostFiles), "profiles.json")));

            // 5. Current active archive_v2 scope
            ArchiveScope currentScope = new ArchiveScope("com.ss.android.lark", curAccount, curTenant, 10L);
            ArchiveScopeStore.ensure(hostFiles, currentScope);
            writeText(new File(currentScope.directory(hostFiles), "profiles.json"), new JSONObject()
                    .put("6001", new JSONObject().put("id", "6001").put("name", "当前企业离职庚")
                            .put("tenant_id", curTenant).put("company", "示例乙网络")
                            .put("department", "产品部").put("is_home", true).put("is_resigned", true)
                            .put("chatter_type", 1).put("api_at", 1720000000000L).put("resigned_at", 1719000000L))
                    .put("6002", new JSONObject().put("id", "6002").put("name", "当前企业在职辛")
                            .put("tenant_id", curTenant).put("company", "示例乙网络")
                            .put("is_home", true).put("is_resigned", false).put("chatter_type", 1)
                            .put("api_at", 1720000000000L))
                    // Simulate unverified tenantless fallback import of 5002 into currentScope:
                    // scanner must still preserve 5002's real verified prevTenant from prevAccDir!
                    .put("5002", new JSONObject().put("id", "5002").put("name", "前同事甲")
                            .put("tenant_id", curTenant).put("is_resigned", true)
                            .put("legacy_was_resigned", true).put("legacy_imported_at", 1720000001000L))
                    .toString(1));
            ResignedArchive.update(new File(currentScope.directory(hostFiles), "profiles.json"),
                    ArchiveScopeStore.read(new File(currentScope.directory(hostFiles), "profiles.json")));

            String curProfilesBefore = Config.read(new File(currentScope.directory(hostFiles), "profiles.json"));

            // A) Default SCOPE_ALL returns 7 historical and current resigned colleagues.
            HistoricalArchiveScanner.ScopedData allData =
                    HistoricalArchiveScanner.load(hostFiles, currentScope, HistoricalArchiveScanner.SCOPE_ALL);
            check(allData.resigned.length() == 7 && allData.totalResignedCount == 7,
                    "SCOPE_ALL aggregates 7 historical and current resigned colleagues: got " + allData.resigned.length());
            check(!allData.resigned.has("5005") && !allData.profiles.has("5005")
                            && !allData.resigned.has("5006") && !allData.profiles.has("5006"),
                    "bot and external profiles cannot reappear through matching legacy resignation rows");
            check(!allData.profiles.has("5011") && allData.profiles.has("5009") && allData.profiles.has("5004"),
                    "unconfirmed legacy records are hidden without hiding confirmed or detailed historical colleagues");
            check(prevTenant.equals(allData.profiles.getJSONObject("5002").optString("tenant_id"))
                            && prevTenant.equals(allData.resigned.getJSONObject("5002").optString("tenant_id"))
                            && "member.a@example.test".equals(allData.profiles.getJSONObject("5002").optString("email"))
                            && allData.profiles.getJSONObject("5002").optBoolean("is_resigned", false),
                    "real captured tenant_id wins over unverified legacy fallback and pre-resignation profile is marked resigned");
            check("示例甲科技".equals(allData.resigned.getJSONObject("5003").optString("company"))
                            && "示例甲科技".equals(allData.resigned.getJSONObject("5007").optString("company")),
                    "dominant company name inferred and backfilled onto same-tenant resigned entries");
            check(allData.profiles.has("5001") && allData.profiles.has("5007") && allData.profiles.has("5008"),
                    "resigned-only legacy records synthesized into allProfiles so 全员档案->离职 matches 离职名单");

            // B) SCOPE_CURRENT stays strictly isolated to currentScope and scanner never mutates disk or events
            HistoricalArchiveScanner.ScopedData curData =
                    HistoricalArchiveScanner.load(hostFiles, currentScope, HistoricalArchiveScanner.SCOPE_CURRENT);
            check(curData.resigned.has("6001") && !curData.resigned.has("5001")
                            && !curData.resigned.has("5003") && !curData.resigned.has("5007")
                            && !curData.resigned.has("5008") && !curData.resigned.has("5010"),
                    "SCOPE_CURRENT strictly isolates current login directory without leaking other buckets");
            check(curProfilesBefore.equals(Config.read(new File(currentScope.directory(hostFiles), "profiles.json")))
                            && EmploymentEvents.pending(currentScope.directory(hostFiles)).isEmpty(),
                    "read-only historical aggregation never mutates current scope files or triggers EmploymentEvents");

            // C) Scope switching by former enterprise, historical v2 account, and other_tenants
            HistoricalArchiveScanner.ScopedData prevCompanyData =
                    HistoricalArchiveScanner.load(hostFiles, currentScope, HistoricalArchiveScanner.PREFIX_TENANT + prevTenant);
            check(prevCompanyData.resigned.length() == 3
                            && prevCompanyData.resigned.has("5002")
                            && prevCompanyData.resigned.has("5003")
                            && prevCompanyData.resigned.has("5007")
                            && prevCompanyData.title.contains("示例甲科技"),
                    "switching to former company tenant filters strictly its 3 resigned colleagues with company title");

            HistoricalArchiveScanner.ScopedData thirdV2Data =
                    HistoricalArchiveScanner.load(hostFiles, currentScope, HistoricalArchiveScanner.PREFIX_V2 + thirdScope.key());
            check(thirdV2Data.resigned.length() == 1 && thirdV2Data.resigned.has("5010"),
                    "switching to historical archive_v2 bucket returns strictly that account/tenant's archive");

            HistoricalArchiveScanner.ScopedData otherData =
                    HistoricalArchiveScanner.load(hostFiles, currentScope, HistoricalArchiveScanner.SCOPE_OTHER_TENANTS);
            check(otherData.resigned.length() == 2
                            && otherData.resigned.has("5001")
                            && otherData.resigned.has("5008"),
                    "other_tenants bucket preserves tenantless pre-1.8.2 colleagues");

            File legacyProfilesFile = new File(prevAccDir, "profiles.json");
            File legacyResignedFile = new File(prevAccDir, "resigned_latest.json");
            long beforeBytes = legacyProfilesFile.length() + legacyResignedFile.length();
            HistoricalArchiveScanner.compactStoredArchives(hostFiles);
            JSONObject compacted = ArchiveScopeStore.read(legacyProfilesFile);
            JSONArray compactedResigned = new JSONArray(Config.read(legacyResignedFile));
            check(compacted.has("5002") && compacted.has("5004") && compacted.has("5011")
                            && !compacted.has("5005") && !compacted.has("5006")
                            && compactedResigned.length() == 1
                            && "5007".equals(compactedResigned.getJSONObject(0).getString("id"))
                            && legacyProfilesFile.length() + legacyResignedFile.length() < beforeBytes,
                    "compaction shrinks on-disk archives, preserves colleagues and retains the legacy array format");

            // D) Cross-process sync to standalone desktop module app (ArchiveReplicaStore + DataMigration)
            writeText(new File(moduleFiles, "resign_tracker/resigned_all.json"), new JSONObject()
                    .put("5099", new JSONObject().put("id", "5099").put("name", "模块本地旧副本离职").put("update_time", 1680000000L))
                    .toString(1));
            ArchiveScopeStore.activate(moduleFiles, currentScope.source, currentScope, currentScope.revision);
            ArchiveReplicaStore.save(moduleFiles, currentScope, "profiles.json",
                    Config.read(new File(currentScope.directory(hostFiles), "profiles.json")).getBytes("UTF-8"));
            ArchiveReplicaStore.save(moduleFiles, currentScope, "resigned_all.json",
                    Config.read(new File(currentScope.directory(hostFiles), "resigned_all.json")).getBytes("UTF-8"));

            HistoricalArchiveScanner.HostExport export =
                    HistoricalArchiveScanner.exportForHostSync(hostFiles, currentScope);
            ArchiveReplicaStore.save(moduleFiles, currentScope,
                    HistoricalArchiveScanner.SNAPSHOT_RESIGNED, export.resignedBytes);
            ArchiveReplicaStore.save(moduleFiles, currentScope,
                    HistoricalArchiveScanner.SNAPSHOT_PROFILES, export.profilesBytes);

            HistoricalArchiveScanner.ScopedData moduleAll =
                    HistoricalArchiveScanner.load(moduleFiles, currentScope, HistoricalArchiveScanner.SCOPE_ALL);
            HistoricalArchiveScanner.ScopedData moduleCur =
                    HistoricalArchiveScanner.load(moduleFiles, currentScope, HistoricalArchiveScanner.SCOPE_CURRENT);
            HistoricalArchiveScanner.ScopedData moduleLoggedOut =
                    HistoricalArchiveScanner.load(moduleFiles, null, HistoricalArchiveScanner.SCOPE_ALL);
            check(moduleAll.resigned.length() == 8 && moduleAll.resigned.has("5099") && moduleAll.resigned.has("5003"),
                    "standalone module app merges synced host history with its local legacy replica");
            check(!moduleCur.resigned.has("5099") && !moduleCur.resigned.has("5003"),
                    "standalone module app SCOPE_CURRENT stays unpolluted by history_snapshot");
            check(moduleLoggedOut.resigned.length() == 8 && moduleLoggedOut.currentResignedCount == -1,
                    "standalone module app and customized Feishu without active Passport still display all historical records");
            check("120 人（当前账号 15 人）".equals(HistoricalArchiveScanner.formatCountSubtitle(120, 15))
                            && "15 人".equals(HistoricalArchiveScanner.formatCountSubtitle(15, 15))
                            && "120 人".equals(HistoricalArchiveScanner.formatCountSubtitle(120, -1)),
                    "Settings records subtitle clearly shows total + current account breakdown");
            check(DataMigration.allowed("archive_v2/com.ss.android.lark/history_snapshot/history_resigned.json")
                            && DataMigration.allowed("archive_v2/com.ss.android.lark/history_snapshot/history_profiles.json")
                            && !DataMigration.collect(moduleFiles).isEmpty(),
                    "DataMigration backup/restore whitelist includes synced history_snapshot files");
        } finally {
            deleteTree(hostFiles);
            deleteTree(moduleFiles);
        }
    }

    public interface DummyKnCallback {}

    public static final class RepackagedKnService {
        // Simulates R8 repackaging parameter 0 (JSONObject in org.json.*, outside com.chekayo.feishuantirecall.*)
        public void sendReadA(JSONObject packet, DummyKnCallback cb) {}
        public void sendReadB(JSONArray otherPacket, DummyKnCallback cb) {}
        public void ignoredJavaString(String text, DummyKnCallback cb) {}
    }

    static void issue16WhiteLabelAntiReadManifestOpenProfileAndContributors() throws Exception {
        // 1. Android 11+ package visibility for customized/white-label Feishu packages (Issue #16 Unknown authority)
        String manifest = Config.read(new File("app/src/main/AndroidManifest.xml"));
        check(manifest.contains("android:forceQueryable=\"true\""),
                "Legacy AndroidManifest declares android:forceQueryable=true so customized Feishu can resolve ConfigProvider");
        File api102ManifestFile = new File("app/src/api102/AndroidManifest.xml");
        if (api102ManifestFile.isFile()) {
            String api102Manifest = Config.read(api102ManifestFile);
            check(api102Manifest.contains("android:forceQueryable=\"true\""),
                    "API 102 AndroidManifest declares android:forceQueryable=true");
        }

        // 2. Issue #16 anti-read reply replay: R8-repackaged discoverKn fallback + direct Method slot confirmation
        //    (does NOT rely on StackTraceElement class names, which LSPlant / libxposed API 102 rewrites!)
        List<Method> discovered = AntiRecall.discoverKn(RepackagedKnService.class, DummyKnCallback.class);
        check(discovered.size() == 2,
                "discoverKn falls back to non-java.* repackaged request types when same-package hits are 0: got "
                        + discovered.size());

        Method prevKnMethod = AntiRecall.knMethod;
        boolean prevLearnPending = AntiRecall.knLearnPending;
        boolean prevKnReady = AntiRecall.KN_READY;
        List<Method> prevCandidates = AntiRecall.knCandidates;
        try {
            Method targetSend = RepackagedKnService.class.getDeclaredMethod(
                    "sendReadA", JSONObject.class, DummyKnCallback.class);
            AntiRecall.knMethod = null;
            AntiRecall.knCandidates = discovered;
            AntiRecall.knLearnPending = true;
            AntiRecall.KN_READY = true;
            // Call confirmKnFromSlot from this test stack (RepackagedKnService is NOT on the call stack,
            // reproducing LSPlant synthetic backup frames where learnKnMethodFromStack() alone would fail!)
            AntiRecall.confirmKnFromSlot(new Object[]{ new RepackagedKnService(), new JSONObject(), null, targetSend });
            check(targetSend.equals(AntiRecall.knMethod) && !AntiRecall.knLearnPending && AntiRecall.KN_READY,
                    "confirmKnFromSlot deterministically binds knMethod from slot[3] without matching stack frames");
        } finally {
            AntiRecall.knMethod = prevKnMethod;
            AntiRecall.knLearnPending = prevLearnPending;
            AntiRecall.KN_READY = prevKnReady;
            AntiRecall.knCandidates = prevCandidates;
        }

        // 3. Past/current colleague profile card UID resolution & cross-process open-profile token auth
        check("5002".equals(HistoricalArchiveScanner.resolveProfileCardUid(" 5002 ", null, null))
                        && "5007".equals(HistoricalArchiveScanner.resolveProfileCardUid(
                                "name:前同事", new JSONObject().put("id", "5007"), null))
                        && "5008".equals(HistoricalArchiveScanner.resolveProfileCardUid(
                                "", null, new JSONObject().put("id", "5008")))
                        && "".equals(HistoricalArchiveScanner.resolveProfileCardUid("name:无ID条目", null, null)),
                "resolveProfileCardUid extracts valid numeric UID across direct keys, profile records, and resigned entries");

        String token = ProfileCardSyncHelper.stageOpenProfileRequest("com.enterprise.customlark", "5002");
        check(!token.isEmpty(), "stageOpenProfileRequest issues one-time token for valid numeric UID");
        check("".equals(ProfileCardSyncHelper.consumeOpenProfileRequest("com.other.pkg", token)),
                "wrong host package cannot consume staged open-profile token");
        String token2 = ProfileCardSyncHelper.stageOpenProfileRequest("com.enterprise.customlark", "5003");
        check("5003".equals(ProfileCardSyncHelper.consumeOpenProfileRequest("com.enterprise.customlark", token2))
                        && "".equals(ProfileCardSyncHelper.consumeOpenProfileRequest("com.enterprise.customlark", token2)),
                "authorized host consumes open-profile token exactly once");
        String tokenCold = ProfileCardSyncHelper.stageOpenProfileRequest("com.enterprise.customlark", "5007");
        check(!tokenCold.isEmpty()
                        && "5007".equals(ProfileCardSyncHelper.consumeOpenProfileRequest("com.enterprise.customlark", "")),
                "cold-started host consumes pending open-profile request cleanly");

        // 4. Contributor acknowledgment check
        String aboutSrc = Config.read(new File("app/src/main/java/com/chekayo/feishuantirecall/AboutPage.java"));
        String readme = Config.read(new File("README.md"));
        check(aboutSrc.contains("\"a251231\"") && readme.contains("[@a251231](https://github.com/a251231)"),
                "today's merged contributor @a251231 is credited in both AboutPage and README");
    }

    public static final class FakePbChatter {
        public final String id;
        public final String name;
        public final String tenant_id;
        public final String type;
        public final Boolean is_resigned;
        public final Boolean is_frozen;
        public final Long update_time;
        FakePbChatter(String id, String name, String tenantId, String type,
                      boolean resigned, boolean frozen, long updateTime) {
            this.id = id;
            this.name = name;
            this.tenant_id = tenantId;
            this.type = type;
            this.is_resigned = Boolean.valueOf(resigned);
            this.is_frozen = Boolean.valueOf(frozen);
            this.update_time = Long.valueOf(updateTime);
        }
    }

    public static final class FakePbI18nVal {
        public final String default_val;
        public final java.util.Map<String, String> i18n_vals;
        FakePbI18nVal(String def, String zhCn) {
            this.default_val = def;
            java.util.Map<String, String> m = new java.util.HashMap<String, String>();
            if (zhCn != null) m.put("zh_cn", zhCn);
            this.i18n_vals = m;
        }
    }

    public static final class FakePbUserInfo {
        public final String user_id;
        public final String user_name;
        public final String tenant_id;
        public final Object tenant_name;
        public final Boolean is_resigned;
        public final Boolean is_frozen;
        FakePbUserInfo(String uid, String name, String tenantId, Object tenantName,
                       boolean resigned, boolean frozen) {
            this.user_id = uid;
            this.user_name = name;
            this.tenant_id = tenantId;
            this.tenant_name = tenantName;
            this.is_resigned = Boolean.valueOf(resigned);
            this.is_frozen = Boolean.valueOf(frozen);
        }
    }

    public static final class FakePbUserProfileResponse {
        public final FakePbUserInfo user_info;
        public final List<Object> field_orders = Collections.emptyList();
        FakePbUserProfileResponse(FakePbUserInfo info) { this.user_info = info; }
    }

    static void profileCardResignationSyncUpdatesCurrentAndFormerColleagues() throws Exception {
        File files = newTempDir("profile-card-resign");
        try {
            // 1. UI badge detection & clean department scraping (no "备注" / "加载失败" tail pollution)
            check(ProfileCardSyncHelper.isResignedBadgeText("已离职")
                            && ProfileCardSyncHelper.isResignedBadgeText("（已离职）")
                            && ProfileCardSyncHelper.isResignedBadgeText("Resigned")
                            && ProfileCardSyncHelper.isResignedBadgeText("Account deactivated")
                            && !ProfileCardSyncHelper.isResignedBadgeText("离职交接组"),
                    "isResignedBadgeText accurately matches resigned badges without false-matching department names");

            // Verify Wire PB I18nVal extraction for tenant_name and rejection of ClassName@hex strings
            String bogusToString = "com.bytedance.lark.pb.contact.v2.GetUserProfileResponse$I18nVal@2606cbc";
            check(!ProfileBulk.isValidCompany(bogusToString),
                    "isValidCompany rejects Java Object.toString() PB wrapper strings");
            JSONObject i18nParsed = ProfileCardSyncHelper.parseUserProfileResponseObject("7199",
                    new FakePbUserProfileResponse(new FakePbUserInfo(
                            "7199", "测试员工", "9001", new FakePbI18nVal("SampleCorpEN", "示例企业甲"), false, false)));
            check(i18nParsed != null && "示例企业甲".equals(i18nParsed.optString("company")),
                    "parseUserProfileResponseObject unwraps I18nVal tenant_name to localized string");

            JSONObject uiActive = ProfileCardSyncHelper.parseUiTexts(
                    Arrays.asList("张三", "部门", "平台研发", "基础架构", "备注", "加载失败，请稍后重试"),
                    "7101", "");
            check(uiActive != null
                            && "平台研发 / 基础架构".equals(uiActive.optString("department"))
                            && !uiActive.optBoolean("is_resigned", false),
                    "parseUiTexts stops department concatenation at chrome remarks/load-error labels");

            // Resigned profile card where Feishu wiped all detail labels, leaving only name + 已离职 + 消息
            JSONObject uiResigned = ProfileCardSyncHelper.parseUiTexts(
                    Arrays.asList("同事甲", "已离职", "消息"),
                    "7101", "");
            check(uiResigned != null
                            && uiResigned.optBoolean("is_resigned", false)
                            && "离职".equals(uiResigned.optString("employment_status"))
                            && "7101".equals(uiResigned.optString("id"))
                            && "同事甲".equals(uiResigned.optString("name")),
                    "parseUiTexts captures resigned state even when Feishu cleared all department/email detail fields");

            String prevAcc = "610009";
            String prevTenant = "910009";
            String curAcc = "620009";
            String curTenant = "920009";
            ArchiveScope curScope = new ArchiveScope("com.ss.android.lark", curAcc, curTenant, 1L);
            ArchiveScopeStore.ensure(files, curScope);

            // 2. Current-enterprise colleague 7101 previously saved as active, later viewed on profile card as resigned
            writeText(new File(curScope.directory(files), "profiles.json"), new JSONObject()
                    .put("7101", new JSONObject()
                            .put("id", "7101")
                            .put("name", "同事甲")
                            .put("tenant_id", curTenant)
                            .put("company", "示例乙网络")
                            .put("department", "平台研发部")
                            .put("email", "c7101@example.test")
                            .put("position", "高级工程师")
                            .put("is_home", true)
                            .put("is_resigned", false)
                            .put("chatter_type", 1))
                    .toString(1));

            boolean updatedCur = ProfileCardSyncHelper.persistCapturedRecord(
                    files, curScope, "7101", "7101", "同事甲", uiResigned, false);
            HistoricalArchiveScanner.ScopedData afterCurCard =
                    HistoricalArchiveScanner.load(files, curScope, HistoricalArchiveScanner.SCOPE_CURRENT);
            check(updatedCur && afterCurCard.resigned.has("7101")
                            && "平台研发部".equals(afterCurCard.profiles.getJSONObject("7101").optString("department"))
                            && "c7101@example.test".equals(afterCurCard.profiles.getJSONObject("7101").optString("email"))
                            && "高级工程师".equals(afterCurCard.profiles.getJSONObject("7101").optString("position")),
                    "re-opening current colleague's profile card after resignation syncs resigned list and preserves archived details");

            // 3. Former-enterprise colleague 7102 (in historical MD5 dir, active when last seen) -> viewed via profile card
            File prevDir = new File(files, "accounts/" + findMd5DirName(prevAcc) + "/resign_tracker");
            writeText(new File(prevDir, "profiles.json"), new JSONObject()
                    .put("7102", new JSONObject()
                            .put("id", "7102")
                            .put("name", "前同事乙")
                            .put("tenant_id", prevTenant)
                            .put("company", "示例甲科技")
                            .put("department", "核心架构部")
                            .put("position", "架构师")
                            .put("is_home", true)
                            .put("is_resigned", false)
                            .put("chatter_type", 1))
                    .put("7103", new JSONObject()
                            .put("id", "7103")
                            .put("name", "前同事丙")
                            .put("tenant_id", prevTenant)
                            .put("company", "示例甲科技")
                            .put("is_home", true)
                            .put("is_resigned", true)
                            .put("chatter_type", 1))
                    .put("7104", new JSONObject()
                            .put("id", "7104")
                            .put("name", "前同事丁")
                            .put("tenant_id", prevTenant)
                            .put("company", "示例甲科技")
                            .put("is_home", true)
                            .put("is_resigned", true)
                            .put("chatter_type", 1))
                    .toString(1));

            // Simulate MGET_CHATTERS / GetUserProfileResponse returning is_resigned=true for 7102
            JSONObject fromChatter = ProfileCardSyncHelper.parseChatterObject(
                    "7102", new FakePbChatter("7102", "前同事乙", prevTenant, "1", true, true, 1726000000L));
            JSONObject fromProfileResp = ProfileCardSyncHelper.parseUserProfileResponseObject(
                    "7102", new FakePbUserProfileResponse(
                            new FakePbUserInfo("7102", "前同事乙", prevTenant, "示例甲科技", true, true)));
            check(fromChatter != null && fromChatter.optBoolean("is_resigned", false)
                            && fromProfileResp != null && fromProfileResp.optBoolean("is_resigned", false)
                            && "示例甲科技".equals(fromProfileResp.optString("company")),
                    "parseChatterObject and parseUserProfileResponseObject extract server resignation & company");

            boolean updatedFormer = ProfileCardSyncHelper.persistCapturedRecord(
                    files, curScope, "7102", "7102", "前同事乙", fromChatter, true);
            HistoricalArchiveScanner.ScopedData allAfterFormer =
                    HistoricalArchiveScanner.load(files, curScope, HistoricalArchiveScanner.SCOPE_ALL);
            HistoricalArchiveScanner.ScopedData curAfterFormer =
                    HistoricalArchiveScanner.load(files, curScope, HistoricalArchiveScanner.SCOPE_CURRENT);
            check(updatedFormer
                            && allAfterFormer.resigned.has("7102")
                            && "核心架构部".equals(allAfterFormer.profiles.getJSONObject("7102").optString("department"))
                            && "架构师".equals(allAfterFormer.profiles.getJSONObject("7102").optString("position"))
                            && 1726000000L == allAfterFormer.resigned.getJSONObject("7102").optLong("resigned_at")
                            && !curAfterFormer.resigned.has("7102")
                            && !curAfterFormer.profiles.has("7102"),
                    "re-opening former-company colleague's profile card updates global/former resigned list without polluting current scope");
        } finally {
            deleteTree(files);
        }
    }

    public static final class RenamedRequest {
        public final String user_id;
        public final String chat_id;
        public final boolean need_audit;
        public final boolean other_flag;

        RenamedRequest(String user, String chat, boolean audit, boolean flag) {
            user_id = user;
            chat_id = chat;
            need_audit = audit;
            other_flag = flag;
        }

        public RenamedBuilder newBuilder() { return new RenamedBuilder(); }
    }

    public static final class RenamedBuilder {
        public String p;
        public String q;
        public boolean r;
        public boolean s;

        public RenamedRequest build() {
            if (q == null) throw new IllegalStateException("Required field not set: user_id");
            return new RenamedRequest(q, p, s, r);
        }
    }

    public static final class NamedRequest {
        public NamedBuilder newBuilder() { return new NamedBuilder(); }
    }

    public static final class NamedBuilder {
        String assigned;
        public NamedBuilder user_id(String value) { assigned = value; return this; }
        public NamedRequest build() { return new NamedRequest(); }
    }

    static void obfuscatedSdkRequestBuilders() throws Exception {
        ClassLoader loader = ArchiveMigrationRegressionTest.class.getClassLoader();
        RequestBuilder modern = OrganizationApiCompat.newRequest(loader, RenamedRequest.class.getName());
        modern.set("user_id", "7201");
        modern.set("chat_id", "7202");
        modern.set("need_audit", false);
        modern.set("other_flag", true);
        RenamedRequest row = ((RenamedBuilder) modern.sdkBuilder()).build();
        check("7201".equals(row.user_id) && "7202".equals(row.chat_id),
                "same-type obfuscated SDK fields are resolved by protocol field, independent of field order");
        check(!row.need_audit && row.other_flag, "default-valued SDK fields can be matched without writing the wrong flag");
        RequestBuilder next = OrganizationApiCompat.newRequest(loader, RenamedRequest.class.getName());
        next.set("user_id", "1");
        next.set("need_audit", true);
        check("1".equals(((RenamedBuilder) next.sdkBuilder()).build().user_id)
                        && ((RenamedBuilder) next.sdkBuilder()).build().need_audit,
                "verified field cache works across fresh SDK builders");
        RequestBuilder legacy = OrganizationApiCompat.newRequest(loader, NamedRequest.class.getName());
        legacy.set("user_id", "7203");
        check("7203".equals(((NamedBuilder) legacy.sdkBuilder()).assigned), "named SDK setters continue to work");
    }

    static void groupedProfilesUseDepartmentIdsAndDeduplicate() throws Exception {
        File files = newTempDir("department-groups");
        try {
            ArchiveScope scope = new ArchiveScope("com.ss.android.lark", "70001", "90001", 1L);
            ArchiveScopeStore.ensure(files, scope);
            File bucket = scope.directory(files);
            JSONObject nodes = new JSONObject()
                    .put("10", new JSONObject().put("name", "总部").put("path", "总部"))
                    .put("11", new JSONObject().put("name", "研发").put("parent_id", "10").put("path", "总部/研发"))
                    .put("12", new JSONObject().put("name", "平台").put("parent_id", "11").put("path", "总部/研发/平台"))
                    .put("13", new JSONObject().put("name", "平台").put("parent_id", "10").put("path", "总部/平台"));
            writeText(new File(bucket, "organization_tree.json"),
                    new JSONObject().put("member_count", 3).put("captured_at", 123L).put("departments", nodes).toString());
            JSONObject profiles = new JSONObject()
                    .put("1001", new JSONObject().put("name", "同名成员").put("company", "示例科技")
                            .put("tenant_id", scope.tenant).put("chatter_type", 1)
                            .put("department_ids", new JSONArray().put("13").put("12")))
                    .put("name:旧缓存", new JSONObject().put("id", "1001").put("employee_id", "E01"))
                    .put("1002", new JSONObject().put("name", "同名成员").put("company", "示例科技")
                            .put("tenant_id", scope.tenant).put("chatter_type", 1).put("department", "总部/平台"))
                    .put("1003", new JSONObject().put("name", "无部门成员").put("tenant_id", scope.tenant)
                            .put("chatter_type", 1));
            writeText(new File(bucket, "profiles.json"), profiles.toString());
            HistoricalArchiveScanner.ScopedData view = HistoricalArchiveScanner.load(files, scope,
                    HistoricalArchiveScanner.SCOPE_CURRENT);
            check(view.profiles.length() == 3 && !view.profiles.has("name:旧缓存")
                            && "E01".equals(view.profiles.getJSONObject("1001").optString("employee_id")),
                    "an alias with a confirmed UID merges once without removing a different member with the same name");

            ProfileDepartmentPaths grouping = new ProfileDepartmentPaths(view.departmentsByTenant);
            List<ProfileDepartmentPaths.Segment> first = grouping.forProfile(view.profiles.getJSONObject("1001"));
            List<ProfileDepartmentPaths.Segment> second = grouping.forProfile(view.profiles.getJSONObject("1002"));
            List<ProfileDepartmentPaths.Segment> third = grouping.forProfile(view.profiles.getJSONObject("1003"));
            check(first.size() == 4 && "id:12".equals(first.get(3).key),
                    "a multi-department member is assigned once to the deepest department");
            check(second.size() == 3 && "id:13".equals(second.get(2).key),
                    "an old text path resolves to the correct department when two departments have the same name");
            check("unassigned".equals(third.get(third.size() - 1).key),
                    "members with no department remain visible in a separate group");
            JSONObject historical = new JSONObject().put("tenant_id", scope.tenant)
                    .put("department", "总部/平台");
            List<ProfileDepartmentPaths.Segment> former = grouping.forResigned(
                    view.profiles.getJSONObject("1001"), historical);
            check("id:13".equals(former.get(former.size() - 1).key),
                    "a departure with a historical department is grouped there even when a newer profile moved");
            List<ProfileDepartmentPaths.Segment> standalone = grouping.forResigned(null, historical);
            check("id:13".equals(standalone.get(standalone.size() - 1).key),
                    "a resignation-only archive can be grouped without a member profile");
        } finally {
            deleteTree(files);
        }
    }

    public interface RenamedSdkCallback {
        void a(Object result);
        void b(RenamedSdkError error);
    }

    public interface RenamedSdkParser {
        Object c(byte[] value);
    }

    public static final class RenamedSdkError {
        public int getErrorCode() { return 100055; }
    }

    public enum RenamedSdkCommand { READ }

    public static final class RenamedSdkSender {
        public static void a(RenamedSdkCommand command, NamedBuilder request,
                             RenamedSdkCallback callback, RenamedSdkParser parser) { }
    }

    public static final class AmbiguousSdkSender {
        public static void a(RenamedSdkCommand command, NamedBuilder request,
                             RenamedSdkCallback callback, RenamedSdkParser parser) { }
        public static void b(RenamedSdkCommand command, NamedBuilder request,
                             RenamedSdkCallback callback, RenamedSdkParser parser) { }
    }

    static void dynamicSdkAndProfileRoutes() throws Exception {
        OrganizationApiCompat.SdkBinding sdk = OrganizationApiCompat.resolveSdk(
                RenamedSdkSender.class, RenamedSdkCommand.class, NamedBuilder.class);
        check(sdk.callbackType() == RenamedSdkCallback.class
                        && sdk.isSuccess(RenamedSdkCallback.class.getMethod("a", Object.class))
                        && sdk.isError(RenamedSdkCallback.class.getMethod("b", RenamedSdkError.class)),
                "SDK entry and callback roles are inferred from their signatures");
        boolean ambiguous = false;
        try {
            OrganizationApiCompat.resolveSdk(AmbiguousSdkSender.class, RenamedSdkCommand.class, NamedBuilder.class);
        } catch (NoSuchMethodException expected) { ambiguous = true; }
        check(ambiguous, "ambiguous obfuscated SDK sender is refused");
        check(ProfileActivityRoutes.version("com.example.profile.UserProfileActivityV12") == 12
                        && ProfileActivityRoutes.version("com.example.profile.BotProfileActivityV4") == -1
                        && ProfileActivityRoutes.version("com.example.chat.UserProfileActivityV4") == -1,
                "profile route accepts new user-profile generations without selecting bot or unrelated pages");
    }

    static void organizationDynamicsAndTwoPhaseSyncMeta() throws Exception {
        File files = newTempDir("org-dynamics");
        try {
            ArchiveScope scope = new ArchiveScope("com.ss.android.lark", "70055", "90055", 1L);
            ArchiveScopeStore.ensure(files, scope);
            File dir = scope.directory(files);
            File profilesFile = new File(dir, "profiles.json");

            // 1. Initial baseline fast path: seeds 2 active members + 1 historical resigned -> 0 events emitted
            JSONObject initial = new JSONObject()
                    .put("501", new JSONObject().put("id", "501").put("name", "甲同事").put("tenant_id", scope.tenant)
                            .put("chatter_type", 1).put("is_resigned", false).put("department", "研发一部")
                            .put("position", "工程师").put("api_at", 1710000000000L))
                    .put("502", new JSONObject().put("id", "502").put("name", "乙同事").put("tenant_id", scope.tenant)
                            .put("chatter_type", 1).put("is_resigned", false).put("api_at", 1710000000000L))
                    .put("503", new JSONObject().put("id", "503").put("name", "丙前辈").put("tenant_id", scope.tenant)
                            .put("chatter_type", 1).put("is_resigned", true).put("api_at", 1710000000000L));
            writeText(profilesFile, initial.toString());
            Set<String> r1 = new HashSet<String>(Arrays.asList("501", "502"));
            EmploymentEvents.completedFastPath(profilesFile, initial, r1, true);
            check(EmploymentEvents.pendingSummary(dir).isEmpty(),
                    "initial fast-path baseline must emit zero events");
            check(ArchiveScopeStore.read(new File(dir, "archive_sync_meta.json")).optBoolean("baselineComplete", false),
                    "completedFastPath marks baselineComplete=true immediately without slow-path details");

            // 2. Slow-path fills empty department & position for 502 -> must NOT trigger false dept/position change
            JSONArray slowFill = new JSONArray().put(new JSONObject()
                    .put("id", "502").put("name", "乙同事").put("tenant_id", scope.tenant)
                    .put("chatter_type", "1").put("is_resigned", false)
                    .put("department", "平台部").put("position", "产品经理")
                    .put("update_time", "1710000100"));
            ProfileBulk.mergeApiRoster(slowFill, profilesFile, false);
            check(EmploymentEvents.pendingSummary(dir).isEmpty(),
                    "filling empty department/position during slow-path must not emit false change events");

            // 3. Subsequent fast path: 501 transfers dept + changes title, 502 resigns, 504 joins!
            JSONArray nextBatch = new JSONArray()
                    .put(new JSONObject().put("id", "501").put("name", "甲同事").put("tenant_id", scope.tenant)
                            .put("chatter_type", "1").put("is_resigned", false)
                            .put("department", "研发二部").put("position", "高级工程师")
                            .put("update_time", "1710000200"))
                    .put(new JSONObject().put("id", "502").put("name", "乙同事").put("tenant_id", scope.tenant)
                            .put("chatter_type", "1").put("is_resigned", true)
                            .put("update_time", "1710000300"))
                    .put(new JSONObject().put("id", "504").put("name", "丁新同事").put("tenant_id", scope.tenant)
                            .put("chatter_type", "1").put("is_resigned", false)
                            .put("department", "研发一部").put("position", "测试工程师")
                            .put("update_time", "1710000400"));
            ProfileBulk.mergeApiRoster(nextBatch, profilesFile, false);
            JSONObject allAfter = ArchiveScopeStore.read(profilesFile);
            Set<String> r2 = new HashSet<String>(Arrays.asList("501", "504"));
            EmploymentEvents.completedFastPath(profilesFile, allAfter, r2, true);

            EmploymentEvents.PendingSummary summary = EmploymentEvents.pendingSummary(dir);
            check(summary.total == 4
                            && summary.resigned == 1
                            && summary.joined == 1
                            && summary.deptChanged == 1
                            && summary.positionChanged == 1,
                    "subsequent fast path records resigned(1), joined(1), dept_changed(1), position_changed(1): got "
                            + summary.total + "/" + summary.resigned + "/" + summary.joined + "/"
                            + summary.deptChanged + "/" + summary.positionChanged);
            String banner = summary.bannerText();
            check(banner.contains("1 离职") && banner.contains("2 调岗") && banner.contains("1 入职"),
                    "bannerText summarizes all unread dynamics cleanly: " + banner);

            List<JSONObject> history501 = EmploymentEvents.loadEventsForMember(dir, "501");
            check(history501.size() == 2, "member 501 personal change history has dept + position events");

            EmploymentEvents.acknowledgeAll(dir);
            check(EmploymentEvents.pendingSummary(dir).isEmpty()
                            && EmploymentEvents.loadEvents(dir).size() == 4,
                    "acknowledgeAll clears unread badge while retaining event timeline");

            // 4. Sync status formatting & ArchiveOptions defaults
            check(new ArchiveOptions(ArchiveOptions.DEFAULT_MINUTES).formatInterval().equals("每 6 小时")
                            && new ArchiveOptions(ArchiveOptions.MANUAL_ONLY).formatInterval().equals("仅手动刷新")
                            && !new ArchiveOptions(ArchiveOptions.MANUAL_ONLY).isAutoEnabled(),
                    "ArchiveOptions formats 6h default and manual-only mode");
            JSONObject progMeta = new JSONObject().put("phase", "fast_departments")
                    .put("departments_done", 300).put("departments_total", 641).put("roster_count", 692);
            check(ArchiveSettings.formatSyncSubtitle(scope, progMeta, false, true).contains("300/641"),
                    "sync subtitle reports live department progress");
            check(ArchiveSettings.formatArchiveSummary(692, 692, 42, 3).contains("3 条未读动态"),
                    "archive summary surfaces unread dynamics count");

            // 5. Profile field mapping (B-POSITION/B-EMPLOYEEID/B-CITY/B-STATION/B-PHONE + i18n_names) & flat()
            check("position".equals(ProfileBulk.resolveProfileFieldTarget("B-POSITION", ""))
                            && "position".equals(ProfileBulk.resolveProfileFieldTarget("C-999", "岗位"))
                            && "leader".equals(ProfileBulk.resolveProfileFieldTarget("C-888", "汇报对象"))
                            && "employee_id".equals(ProfileBulk.resolveProfileFieldTarget("B-EMPLOYEEID", ""))
                            && "city".equals(ProfileBulk.resolveProfileFieldTarget("B-CITY", ""))
                            && "station".equals(ProfileBulk.resolveProfileFieldTarget("B-STATION", ""))
                            && "phone".equals(ProfileBulk.resolveProfileFieldTarget("B-PHONE", "")),
                    "resolveProfileFieldTarget supports Feishu 8.x standard keys and i18n_names semantic fallback");

            check("高级工艺师".equals(ProfileBulk.flat("{\"text\":{\"i18n_vals\":{\"zh_cn\":\"高级工艺师\"}}}"))
                            && "张三 / 李四".equals(ProfileBulk.flat("{\"href_list\":[{\"title\":{\"default_val\":\"张三\"}},{\"title\":{\"i18n_vals\":{\"zh_cn\":\"李四\"}}}]}"))
                            && "研发中心 / 平台组".equals(ProfileBulk.flat("{\"text_list\":[{\"text\":{\"default_val\":\"研发中心\"}},{\"text\":{\"default_val\":\"平台组\"}}]}"))
                            && "+86 13800000000".equals(ProfileBulk.flat("{\"country_code\":\"+86\",\"number\":\"13800000000\"}")),
                    "ProfileBulk.flat parses i18n_vals, href_list, text_list, and country_code phone values");

            check("集团/事业部/研发中心/平台组".equals(
                            ProfileBulk.preferDeeperDepartment("集团/事业部/研发中心/平台组", "平台组"))
                            && "集团/事业部/研发中心/平台组".equals(
                            ProfileBulk.preferDeeperDepartment("平台组", "集团/事业部/研发中心/平台组")),
                    "preferDeeperDepartment forbids shallow single-level department from overwriting deeper path");

            // 6. Strict unique leaf-department enrichment (no guessing for duplicate leaf names)
            JSONObject treeNodes = new JSONObject()
                    .put("10", new JSONObject().put("name", "集团").put("path", "集团"))
                    .put("11", new JSONObject().put("name", "事业部甲").put("parent_id", "10").put("path", "集团/事业部甲"))
                    .put("12", new JSONObject().put("name", "唯一工艺组").put("parent_id", "11").put("path", "集团/事业部甲/唯一工艺组"))
                    .put("13", new JSONObject().put("name", "质量科").put("parent_id", "11").put("path", "集团/事业部甲/质量科"))
                    .put("14", new JSONObject().put("name", "事业部乙").put("parent_id", "10").put("path", "集团/事业部乙"))
                    .put("15", new JSONObject().put("name", "质量科").put("parent_id", "14").put("path", "集团/事业部乙/质量科"));
            java.util.Map<String, JSONObject> deptMap = new java.util.HashMap<String, JSONObject>();
            deptMap.put(scope.tenant, treeNodes);
            ProfileDepartmentPaths paths = new ProfileDepartmentPaths(deptMap);
            check("集团/事业部甲/唯一工艺组".equals(paths.resolveDisplayDepartment("唯一工艺组", scope.tenant))
                            && "质量科".equals(paths.resolveDisplayDepartment("质量科", scope.tenant)),
                    "resolveDisplayDepartment enriches strictly unique leaf names and leaves ambiguous names untouched");
        } finally {
            deleteTree(files);
        }
    }

    public static void main(String[] args) throws Throwable {
        dynamicSdkAndProfileRoutes();
        groupedProfilesUseDepartmentIdsAndDeduplicate();
        obfuscatedSdkRequestBuilders();
        immediateScopeMigrationAndAccountDirFormats();
        tenantAndAccountIsolationAndCrossFileConflicts();
        idempotencyDerivedSelfHealAndCorruptedLegacyFile();
        historicalBaselineDoesNotTriggerFalseResignationAlerts();
        organizationDynamicsAndTwoPhaseSyncMeta();
        remoteLegacyCandidatesRequireLiveOrLocalProof();
        passportReadOwnerFallbacksTornReadAndDiagnostics();
        collectorCheckpointPreservesEarlyMigrationCount();
        multiAccountHistoricalAggregationScopeSwitchingAndReplicaSync();
        issue16WhiteLabelAntiReadManifestOpenProfileAndContributors();
        profileCardResignationSyncUpdatesCurrentAndFormerColleagues();
        System.out.println("PASS: " + checks + " archive migration regression checks");
    }
}
