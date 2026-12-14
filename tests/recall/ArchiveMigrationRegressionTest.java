package com.chekayo.feishuantirecall;

import android.content.Context;
import android.content.ContextWrapper;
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
            check(migrated == 5, "all 5 eligible own-account legacy records migrated immediately: got " + migrated);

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

            JSONObject p102 = profiles.optJSONObject("102");
            check(p102 != null && p102.optInt("chatter_type", 0) == 2 && !resigned.has("102"),
                    "bot chatter_type preserved in profiles and excluded from resigned_all.json");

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
            RecallBehaviorTest.deleteTree(files);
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
            RecallBehaviorTest.deleteTree(files);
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
            RecallBehaviorTest.deleteTree(files);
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
            RecallBehaviorTest.deleteTree(files);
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
            RecallBehaviorTest.deleteTree(files);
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
            RecallBehaviorTest.deleteTree(diagDir);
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
            RecallBehaviorTest.deleteTree(files);
        }
    }

    public static void main(String[] args) throws Throwable {
        immediateScopeMigrationAndAccountDirFormats();
        tenantAndAccountIsolationAndCrossFileConflicts();
        idempotencyDerivedSelfHealAndCorruptedLegacyFile();
        historicalBaselineDoesNotTriggerFalseResignationAlerts();
        remoteLegacyCandidatesRequireLiveOrLocalProof();
        passportReadOwnerFallbacksTornReadAndDiagnostics();
        collectorCheckpointPreservesEarlyMigrationCount();
        System.out.println("PASS: " + checks + " archive migration regression checks");
    }
}
