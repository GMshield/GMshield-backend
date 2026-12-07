package io.github.gmshield.shared.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Mode and settings at start (I/O matrix of Story 1.1: missing setting, mixed mode). */
class StartupSettingsTest {

    /** The mounted certificates folder of a production start: the backend's leaf (L9). */
    @TempDir
    static Path mounted;

    private static final String SECRET_VALUE = "s3cr3t-value-never-printed";
    /** 32 bytes of 5 and of 6, in Base64. */
    private static final String MASTER_KEY = "BQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQU=";
    private static final String INDEX_KEY = "BgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgY=";
    /** 64 hex characters, as the pipeline writes the frontend's service credential. */
    private static final String CREDENTIAL_VALUE = "c0ffee".repeat(10) + "beef";
    /** 64 hex characters, as the pipeline writes the worker's credential. */
    private static final String WORKER_CREDENTIAL_VALUE = "facade".repeat(10) + "d00d";

    @Test
    void testModeNeedsNoSetting() {
        StartupSettings settings = check(Map.of("GMSHIELD_MODE", "test"));

        assertThat(settings.refused()).isFalse();
        assertThat(settings.testMode()).isTrue();
    }

    @Test
    void outsideTestModeEverySettingPresentIsAllowed() {
        StartupSettings settings = check(production());

        assertThat(settings.refused()).isFalse();
        assertThat(settings.testMode()).isFalse();
    }

    @Test
    void theFirstAdministratorIsOptionalAndAMalformedAddressIsRefusedInBothModesWithoutBeingPrinted() {
        for (Map<String, String> mode : java.util.List.of(production(), Map.of("GMSHIELD_MODE", "test"))) {
            Map<String, String> environment = new HashMap<>(mode);
            for (String accepted : new String[] {"", "  ", "dona@example.test", " Dona.Mesa+gm@Example.test "}) {
                environment.put("GMSHIELD_FIRST_ADMINISTRATOR", accepted);
                assertThat(check(environment).refused()).as(accepted).isFalse();
            }
            for (String malformed : new String[] {"dona", "dona@", "@example.test", "dona@example", "a b@example.test",
                "Dona <dona@example.test>", "dona@example.test,outra@example.test", "a".repeat(65) + "@example.test"}) {
                environment.put("GMSHIELD_FIRST_ADMINISTRATOR", malformed);
                StartupSettings settings = check(environment);
                assertThat(settings.refusedSettings()).as(malformed).containsExactly("GMSHIELD_FIRST_ADMINISTRATOR");
                assertThat(settings.refusalReason()).isEqualTo("setting.invalid");
                assertThat(settings.refusalLine()).doesNotContain(malformed);
            }
        }
    }

    @Test
    void outsideTestModeAMissingDatabasePasswordIsRefusedAndNamed() {
        Map<String, String> environment = production();
        environment.remove("GMSHIELD_DB_PASSWORD");

        StartupSettings settings = check(environment);

        assertThat(settings.refused()).isTrue();
        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_DB_PASSWORD");
        assertRefusalLine(settings, "setting.missing");
    }

    @Test
    void withoutAnySettingEveryRequiredOneIsNamed() {
        StartupSettings settings = check(Map.of());

        List<String> required = new java.util.ArrayList<>(StartupSettings.REQUIRED);
        required.add(StartupSettings.HTTPS_PORT);
        assertThat(settings.refusedSettings()).containsExactlyElementsOf(required);
    }

    @Test
    void aBlankSettingIsMissing() {
        Map<String, String> environment = production();
        environment.put("GMSHIELD_REDIS_PASSWORD", " ");

        assertThat(check(environment).refusedSettings()).containsExactly("GMSHIELD_REDIS_PASSWORD");
    }

    @Test
    void testModeWithAProductionSecretIsRefusedNamingTheConflict() {
        for (String secret : StartupSettings.SECRETS) {
            StartupSettings settings = check(Map.of("GMSHIELD_MODE", "test", secret, SECRET_VALUE));

            assertThat(settings.refused()).isTrue();
            assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_MODE", secret);
            assertRefusalLine(settings, "mode.test_with_production_secret");
        }
    }

    @Test
    void outsideTestModeRedisTlsIsOnUnlessSwitchedOff() {
        assertThat(check(production()).redisTls()).isTrue();
        assertThat(check(production()).profiles()).containsExactly("redis-tls");

        Map<String, String> environment = production();
        environment.put("GMSHIELD_REDIS_TLS", "true");
        assertThat(check(environment).profiles()).containsExactly("redis-tls");

        environment.put("GMSHIELD_REDIS_TLS", "false");
        assertThat(check(environment).redisTls()).isFalse();
        assertThat(check(environment).profiles()).isEmpty();
    }

    @Test
    void anUnclearRedisTlsValueIsRefused() {
        Map<String, String> environment = production();
        environment.put("GMSHIELD_REDIS_TLS", "no");

        StartupSettings settings = check(environment);

        assertThat(settings.refused()).isTrue();
        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_REDIS_TLS");
        assertRefusalLine(settings, "setting.invalid");
    }

    @Test
    void testModeUsesPlainConnections() {
        StartupSettings settings = check(Map.of("GMSHIELD_MODE", "test"));

        assertThat(settings.redisTls()).isFalse();
        assertThat(settings.profiles()).containsExactly("test-mode");
    }

    @Test
    void anUnknownModeIsRefused() {
        Map<String, String> environment = production();
        environment.put("GMSHIELD_MODE", "Test");

        StartupSettings settings = check(environment);

        assertThat(settings.refused()).isTrue();
        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_MODE");
        assertRefusalLine(settings, "mode.unknown");
    }

    @Test
    void outsideTestModeMissingVaultKeysAreRefusedAndNamed() {
        Map<String, String> environment = production();
        environment.remove("GMSHIELD_VAULT_MASTER_KEY");
        environment.remove("GMSHIELD_VAULT_INDEX_KEY");

        StartupSettings settings = check(environment);

        assertThat(settings.refused()).isTrue();
        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_VAULT_MASTER_KEY", "GMSHIELD_VAULT_INDEX_KEY");
        assertRefusalLine(settings, "setting.missing");
    }

    @Test
    void aVaultKeyThatIsNot32BytesOfBase64IsInvalidAndNeverPrinted() {
        String notBase64 = "not base64 at all: " + SECRET_VALUE;
        String shortKey = "c2hvcnQta2V5LXZhbHVl";                       // 15 bytes
        String longKey = "BQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUF";   // 33 bytes
        for (String bad : new String[] {notBase64, shortKey, longKey}) {
            Map<String, String> environment = production();
            environment.put("GMSHIELD_VAULT_INDEX_KEY", bad);

            StartupSettings settings = check(environment);

            assertThat(settings.refused()).isTrue();
            assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_VAULT_INDEX_KEY");
            assertRefusalLine(settings, "setting.invalid");
            assertThat(settings.refusalLine()).doesNotContain(bad);
        }
    }

    @Test
    void theSameKeyForBothVaultKeysIsInvalid() {
        Map<String, String> environment = production();
        environment.put("GMSHIELD_VAULT_INDEX_KEY", MASTER_KEY);

        StartupSettings settings = check(environment);

        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_VAULT_MASTER_KEY", "GMSHIELD_VAULT_INDEX_KEY");
        assertRefusalLine(settings, "setting.invalid");
    }

    @Test
    void vaultKeysAreProductionSecretsThatTestModeRefuses() {
        assertThat(StartupSettings.SECRETS).contains("GMSHIELD_VAULT_MASTER_KEY", "GMSHIELD_VAULT_INDEX_KEY");
        StartupSettings settings = check(Map.of("GMSHIELD_MODE", "test", "GMSHIELD_VAULT_MASTER_KEY", MASTER_KEY));

        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_MODE", "GMSHIELD_VAULT_MASTER_KEY");
        assertThat(settings.refusalLine()).doesNotContain(MASTER_KEY);
    }

    /** 32 bytes of 7, in Base64: the master key being replaced (F6). */
    private static final String PREVIOUS_KEY = "BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc=";

    @Test
    void thePreviousMasterKeyIsOptionalAndAcceptedWhenValid() {
        Map<String, String> environment = production();
        environment.put("GMSHIELD_VAULT_PREVIOUS_MASTER_KEY", PREVIOUS_KEY);

        assertThat(check(environment).refused()).isFalse();
        environment.put("GMSHIELD_VAULT_PREVIOUS_MASTER_KEY", "  ");   // an emptied line once the key is removed
        assertThat(check(environment).refused()).isFalse();
        assertThat(StartupSettings.REQUIRED).doesNotContain("GMSHIELD_VAULT_PREVIOUS_MASTER_KEY");
    }

    @Test
    void aBadPreviousMasterKeyIsRefusedByNameAndNeverPrinted() {
        String notBase64 = "not base64 at all: " + SECRET_VALUE;
        String shortKey = "BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBw==";   // 31 bytes
        Map<String, List<String>> expected = new java.util.LinkedHashMap<>();
        expected.put(notBase64, List.of("GMSHIELD_VAULT_PREVIOUS_MASTER_KEY"));
        expected.put(shortKey, List.of("GMSHIELD_VAULT_PREVIOUS_MASTER_KEY"));
        expected.put(MASTER_KEY, List.of("GMSHIELD_VAULT_MASTER_KEY", "GMSHIELD_VAULT_PREVIOUS_MASTER_KEY"));
        expected.put(INDEX_KEY, List.of("GMSHIELD_VAULT_INDEX_KEY", "GMSHIELD_VAULT_PREVIOUS_MASTER_KEY"));
        expected.forEach((bad, names) -> {
            Map<String, String> environment = production();
            environment.put("GMSHIELD_VAULT_PREVIOUS_MASTER_KEY", bad);

            StartupSettings settings = check(environment);

            assertThat(settings.refused()).isTrue();
            assertThat(settings.refusedSettings()).containsExactlyElementsOf(names);
            assertRefusalLine(settings, "setting.invalid");
            assertThat(settings.refusalLine()).doesNotContain(bad);
        });
    }

    @Test
    void thePreviousMasterKeyIsAProductionSecretThatTestModeRefuses() {
        StartupSettings settings = check(
                Map.of("GMSHIELD_MODE", "test", "GMSHIELD_VAULT_PREVIOUS_MASTER_KEY", PREVIOUS_KEY));

        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_MODE", "GMSHIELD_VAULT_PREVIOUS_MASTER_KEY");
        assertThat(settings.refusalLine()).doesNotContain(PREVIOUS_KEY);
    }

    @Test
    void vaultKeyDecodesExactly32Bytes() {
        assertThat(StartupSettings.vaultKey(MASTER_KEY)).hasSize(32).containsOnly(5);
        assertThat(StartupSettings.vaultKey(" " + MASTER_KEY + "\n")).hasSize(32);
        assertThat(StartupSettings.vaultKey(null)).isNull();
        assertThat(StartupSettings.vaultKey("")).isNull();
    }

    @Test
    void outsideTestModeTheGoogleSettingsAreRequiredAndNamed() {
        Map<String, String> environment = production();
        environment.remove("GMSHIELD_GOOGLE_CLIENT_ID");
        environment.remove("GMSHIELD_GOOGLE_CLIENT_SECRET");
        environment.remove("GMSHIELD_PUBLIC_URL");

        StartupSettings settings = check(environment);

        assertThat(settings.refused()).isTrue();
        assertThat(settings.refusedSettings())
                .containsExactly("GMSHIELD_GOOGLE_CLIENT_ID", "GMSHIELD_GOOGLE_CLIENT_SECRET", "GMSHIELD_PUBLIC_URL");
        assertRefusalLine(settings, "setting.missing");
    }

    @Test
    void theGoogleClientIsAProductionSecretThatTestModeRefuses() {
        for (String secret : new String[] {"GMSHIELD_GOOGLE_CLIENT_ID", "GMSHIELD_GOOGLE_CLIENT_SECRET"}) {
            assertThat(StartupSettings.SECRETS).contains(secret);
            StartupSettings settings = check(Map.of("GMSHIELD_MODE", "test", secret, SECRET_VALUE));

            assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_MODE", secret);
            assertRefusalLine(settings, "mode.test_with_production_secret");
        }
        // The public URL is a plain setting: the pipeline's staging copy has it, and test mode ignores it.
        assertThat(check(Map.of("GMSHIELD_MODE", "test", "GMSHIELD_PUBLIC_URL", "http://localhost:3000"))
                .refused()).isFalse();
    }

    @Test
    void thePublicUrlMustBeAnHttpsOriginOrLocalhost() {
        for (String good : new String[] {"http://localhost:3000", "http://127.0.0.1:3000", "http://[::1]:3000",
                "https://app.example", "https://app.example/"}) {
            Map<String, String> environment = production();
            environment.put("GMSHIELD_PUBLIC_URL", good);
            assertThat(check(environment).refused()).as(good).isFalse();
        }
        assertThat(StartupSettings.publicUrl(" https://app.example/ ")).isEqualTo("https://app.example");
        for (String bad : new String[] {"http://app.example", "http://192.168.15.8:3000", "localhost:3000", "ftp://app.example", "https://app.example/path",
                "https://user@app.example", "https://app.example?x=1", "https://app.example#x", "https://", "not a url"}) {
            Map<String, String> environment = production();
            environment.put("GMSHIELD_PUBLIC_URL", bad);

            StartupSettings settings = check(environment);

            assertThat(settings.refusedSettings()).as(bad).containsExactly("GMSHIELD_PUBLIC_URL");
            assertRefusalLine(settings, "setting.invalid");
        }
    }

    @Test
    void outsideTestModeTheFrontendCredentialIsRequiredAndNamed() {
        Map<String, String> environment = production();
        environment.remove("GMSHIELD_FRONTEND_CREDENTIAL");

        StartupSettings settings = check(environment);

        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_FRONTEND_CREDENTIAL");
        assertRefusalLine(settings, "setting.missing");
    }

    @Test
    void aFrontendCredentialThatIsShortOrCannotBeAHeaderIsInvalidAndNeverPrinted() {
        for (String bad : new String[] {"short", "a".repeat(31), "has space " + "a".repeat(32), "a".repeat(513),
                "line\nbreak" + "a".repeat(32), "ação" + "a".repeat(32)}) {
            Map<String, String> environment = production();
            environment.put("GMSHIELD_FRONTEND_CREDENTIAL", bad);

            StartupSettings settings = check(environment);

            assertThat(settings.refusedSettings()).as(bad).containsExactly("GMSHIELD_FRONTEND_CREDENTIAL");
            assertThat(settings.refusalLine()).doesNotContain(bad);
            assertRefusalLine(settings, "setting.invalid");
        }
        assertThat(StartupSettings.frontendCredential(CREDENTIAL_VALUE)).isTrue();
        assertThat(StartupSettings.frontendCredential(StartupSettings.TEST_MODE_FRONTEND_CREDENTIAL)).isTrue();
    }

    @Test
    void thePublicTestModeCredentialIsRefusedOutsideTestMode() {
        Map<String, String> environment = production();
        environment.put("GMSHIELD_FRONTEND_CREDENTIAL", StartupSettings.TEST_MODE_FRONTEND_CREDENTIAL);

        StartupSettings settings = check(environment);

        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_FRONTEND_CREDENTIAL");
        assertThat(settings.refusalLine()).doesNotContain(StartupSettings.TEST_MODE_FRONTEND_CREDENTIAL);
        assertRefusalLine(settings, "setting.invalid");
    }

    @Test
    void theFrontendCredentialIsAProductionSecretThatTestModeRefuses() {
        assertThat(StartupSettings.SECRETS).contains("GMSHIELD_FRONTEND_CREDENTIAL");
        StartupSettings settings = check(Map.of("GMSHIELD_MODE", "test",
                "GMSHIELD_FRONTEND_CREDENTIAL", CREDENTIAL_VALUE));

        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_MODE", "GMSHIELD_FRONTEND_CREDENTIAL");
        assertRefusalLine(settings, "mode.test_with_production_secret");
    }

    @Test
    void outsideTestModeTheWorkerCredentialIsRequiredAndNamed() {
        Map<String, String> environment = production();
        environment.remove("GMSHIELD_WORKER_CREDENTIAL");

        StartupSettings settings = check(environment);

        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_WORKER_CREDENTIAL");
        assertRefusalLine(settings, "setting.missing");
    }

    @Test
    void aWorkerCredentialThatCannotBeOneIsTheTestModeValueOrTheFrontendsIsInvalidAndNeverPrinted() {
        for (String bad : new String[] {"short", "a".repeat(31), "has space " + "a".repeat(32), "a".repeat(513),
                StartupSettings.TEST_MODE_WORKER_CREDENTIAL, CREDENTIAL_VALUE}) {
            Map<String, String> environment = production();
            environment.put("GMSHIELD_WORKER_CREDENTIAL", bad);

            StartupSettings settings = check(environment);

            assertThat(settings.refusedSettings()).as(bad).containsExactly("GMSHIELD_WORKER_CREDENTIAL");
            assertThat(settings.refusalLine()).doesNotContain(bad);
            assertRefusalLine(settings, "setting.invalid");
        }
    }

    @Test
    void theWorkerCredentialIsAProductionSecretThatTestModeRefuses() {
        assertThat(StartupSettings.SECRETS).contains("GMSHIELD_WORKER_CREDENTIAL");
        StartupSettings settings = check(Map.of("GMSHIELD_MODE", "test",
                "GMSHIELD_WORKER_CREDENTIAL", WORKER_CREDENTIAL_VALUE));

        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_MODE", "GMSHIELD_WORKER_CREDENTIAL");
        assertRefusalLine(settings, "mode.test_with_production_secret");
    }

    @Test
    void sessionTimingsDefaultTo15Minutes60Seconds24HoursAnd7Days() {
        StartupSettings.SessionTimings timings = StartupSettings.sessionTimings(Map.of()).orElseThrow();

        assertThat(timings.renewAfter()).isEqualTo(java.time.Duration.ofMinutes(15));
        assertThat(timings.overlap()).isEqualTo(java.time.Duration.ofSeconds(60));
        assertThat(timings.idleTimeout()).isEqualTo(java.time.Duration.ofHours(24));
        assertThat(timings.absoluteTimeout()).isEqualTo(java.time.Duration.ofDays(7));
    }

    @Test
    void sessionTimingsInOrderAreAllowedInBothModes() {
        Map<String, String> shortened = Map.of("GMSHIELD_SESSION_RENEW_AFTER", "20s", "GMSHIELD_SESSION_OVERLAP", "5s",
                "GMSHIELD_SESSION_IDLE_TIMEOUT", "2m", "GMSHIELD_SESSION_ABSOLUTE_TIMEOUT", "PT1H");
        Map<String, String> environment = production();
        environment.putAll(shortened);
        Map<String, String> testMode = new HashMap<>(shortened);
        testMode.put("GMSHIELD_MODE", "test");

        assertThat(check(environment).refused()).isFalse();
        assertThat(check(testMode).refused()).isFalse();
        assertThat(StartupSettings.sessionTimings(shortened).orElseThrow().idleTimeout()).isEqualTo(java.time.Duration.ofMinutes(2));
        // idle == absolute is allowed.
        Map<String, String> equal = Map.of("GMSHIELD_SESSION_IDLE_TIMEOUT", "7d");
        assertThat(StartupSettings.sessionTimings(equal)).isPresent();
    }

    @Test
    void sessionTimingsOutOfOrderAreInvalidAndAllFourNamed() {
        String[][] cases = {
                {"GMSHIELD_SESSION_RENEW_AFTER", "24h"},          // renew-after = idle
                {"GMSHIELD_SESSION_RENEW_AFTER", "2d"},           // renew-after > idle
                {"GMSHIELD_SESSION_OVERLAP", "15m"},              // overlap = renew-after
                {"GMSHIELD_SESSION_IDLE_TIMEOUT", "8d"},          // idle > absolute
                {"GMSHIELD_SESSION_ABSOLUTE_TIMEOUT", "1h"},      // absolute < idle
        };
        for (String[] bad : cases) {
            for (boolean testMode : new boolean[] {false, true}) {
                Map<String, String> environment = testMode ? new HashMap<>(Map.of("GMSHIELD_MODE", "test")) : production();
                environment.put(bad[0], bad[1]);

                StartupSettings settings = check(environment);

                assertThat(settings.refusedSettings()).as(bad[0] + "=" + bad[1]).containsExactly(
                        "GMSHIELD_SESSION_OVERLAP", "GMSHIELD_SESSION_RENEW_AFTER", "GMSHIELD_SESSION_IDLE_TIMEOUT",
                        "GMSHIELD_SESSION_ABSOLUTE_TIMEOUT");
                assertRefusalLine(settings, "setting.invalid");
            }
        }
    }

    @Test
    void anUnreadableOrNonPositiveSessionTimingIsInvalidAndNamedAlone() {
        for (String bad : new String[] {"soon", "15", "-5m", "0s", "PT0S", "15 minutes"}) {
            Map<String, String> environment = production();
            environment.put("GMSHIELD_SESSION_IDLE_TIMEOUT", bad);

            StartupSettings settings = check(environment);

            // "15" is 15 ms in Spring's simple form: positive, but then idle < renew-after.
            if (bad.equals("15")) {
                assertThat(settings.refusalReason()).isEqualTo("setting.invalid");
                continue;
            }
            assertThat(settings.refusedSettings()).as(bad).containsExactly("GMSHIELD_SESSION_IDLE_TIMEOUT");
            assertRefusalLine(settings, "setting.invalid");
        }
    }

    @Test
    void passwordSignUpOutsideTestModeNeedsTheMailAppPasswordAndIsOffWhenUnset() {
        Map<String, String> off = production();
        off.put("GMSHIELD_PASSWORD_SIGN_UP", "false");
        assertThat(check(off).refused()).isFalse();
        assertThat(check(production()).refused()).isFalse();

        Map<String, String> on = production();
        on.put("GMSHIELD_PASSWORD_SIGN_UP", "true");
        StartupSettings missing = check(on);
        assertThat(missing.refusedSettings()).containsExactly("GMSHIELD_MAIL_APP_PASSWORD");
        assertRefusalLine(missing, "setting.missing");

        on.put("GMSHIELD_MAIL_APP_PASSWORD", SECRET_VALUE);
        assertThat(check(on).refused()).isFalse();
    }

    @Test
    void anUnclearPasswordSignUpSwitchIsRefusedInBothModes() {
        Map<String, String> production = production();
        production.put("GMSHIELD_PASSWORD_SIGN_UP", "yes");
        StartupSettings refused = check(production);
        assertThat(refused.refusedSettings()).containsExactly("GMSHIELD_PASSWORD_SIGN_UP");
        assertRefusalLine(refused, "setting.invalid");

        StartupSettings testMode = check(Map.of("GMSHIELD_MODE", "test", "GMSHIELD_PASSWORD_SIGN_UP", "1"));
        assertThat(testMode.refusedSettings()).containsExactly("GMSHIELD_PASSWORD_SIGN_UP");
        assertThat(check(Map.of("GMSHIELD_MODE", "test", "GMSHIELD_PASSWORD_SIGN_UP", "false")).refused())
                .isFalse();
    }

    @Test
    void theMailAppPasswordIsAProductionSecretThatTestModeRefuses() {
        assertThat(StartupSettings.SECRETS).contains("GMSHIELD_MAIL_APP_PASSWORD");
        StartupSettings settings = check(Map.of("GMSHIELD_MODE", "test",
                "GMSHIELD_MAIL_APP_PASSWORD", SECRET_VALUE));

        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_MODE", "GMSHIELD_MAIL_APP_PASSWORD");
        assertRefusalLine(settings, "mode.test_with_production_secret");
    }

    private static void assertRefusalLine(StartupSettings settings, String reason) {
        String line = settings.refusalLine();
        assertThat(line).doesNotContain(SECRET_VALUE).doesNotContain(CREDENTIAL_VALUE).doesNotContain("\n");
        JsonNode parsed = JsonMapper.builder().build().readTree(line);
        assertThat(parsed.path("event").asString()).isEqualTo("startup.refused");
        assertThat(parsed.path("unit").asString()).isEqualTo("application");
        assertThat(parsed.path("traceId").asString()).isEqualTo(TraceContext.NONE);
        assertThat(parsed.path("reason").asString()).isEqualTo(reason);
        assertThat(parsed.path("settings").valueStream().map(JsonNode::asString))
                .containsExactlyElementsOf(settings.refusedSettings());
    }

    @Test
    void theRestoreCheckNeedsProductionSettingsAndAnAbsoluteManifestPathAndAddsItsProfile() {
        Map<String, String> environment = production();
        environment.put("GMSHIELD_RESTORE_CHECK", "/var/lib/gmshield/restore/backup/manifest.json");

        StartupSettings settings = check(environment);
        assertThat(settings.refused()).isFalse();
        assertThat(settings.restoreCheck()).isTrue();
        assertThat(settings.profiles()).containsExactly("redis-tls", "restore-check");

        environment.put("GMSHIELD_REDIS_TLS", "false");
        assertThat(check(environment).profiles()).containsExactly("restore-check");

        environment.put("GMSHIELD_RESTORE_CHECK", "manifest.json");
        StartupSettings relative = check(environment);
        assertThat(relative.refusalReason()).isEqualTo("setting.invalid");
        assertThat(relative.refusedSettings()).containsExactly("GMSHIELD_RESTORE_CHECK");

        environment.put("GMSHIELD_RESTORE_CHECK", "  ");
        assertThat(check(environment).restoreCheck()).isFalse();
        assertThat(check(production()).restoreCheck()).isFalse();
    }

    @Test
    void theRestoreCheckIsRefusedInTestModeWhoseVaultKeysAreRandom() {
        StartupSettings settings = check(Map.of("GMSHIELD_MODE", "test",
                "GMSHIELD_RESTORE_CHECK", "/var/lib/gmshield/restore/backup/manifest.json"));

        assertThat(settings.refusalReason()).isEqualTo("setting.invalid");
        assertThat(settings.refusedSettings()).containsExactly("GMSHIELD_MODE", "GMSHIELD_RESTORE_CHECK");
        assertThat(settings.refusalLine()).doesNotContain("manifest.json");
    }

    @Test
    void theHttpsListenerIsAllowedInBothModesBesideALeafThatCanBeRead(@TempDir Path certificates) throws Exception {
        leaf(certificates);
        for (Map<String, String> mode : List.of(production(), Map.of("GMSHIELD_MODE", "test"))) {
            Map<String, String> environment = new HashMap<>(mode);
            for (String port : new String[] {"8443", " 8443 ", "1024", "65535"}) {
                environment.put("GMSHIELD_HTTPS_PORT", port);
                assertThat(check(environment, certificates).refused()).as(port).isFalse();
            }
        }
        // Unset or blank in test mode: HTTP only, so no leaf is looked for.
        Map<String, String> testMode = new HashMap<>(Map.of("GMSHIELD_MODE", "test"));
        for (String none : new String[] {"", "  "}) {
            testMode.put("GMSHIELD_HTTPS_PORT", none);
            assertThat(check(testMode, certificates.resolve("none")).refused()).isFalse();
        }
        assertThat(StartupSettings.httpsPort(" 8443 ")).hasValue(8443);
        assertThat(StartupSettings.httpsPort(null)).isEmpty();
        assertThat(StartupSettings.httpsPort(" ")).isEmpty();
    }

    @Test
    void outsideTestModeTheHttpsPortIsRequired() {
        // L9 part B: the backend serves HTTPS only outside test mode, so a start without the port is refused.
        for (String none : new String[] {null, "", "  "}) {
            Map<String, String> environment = production();
            if (none == null) {
                environment.remove("GMSHIELD_HTTPS_PORT");
            } else {
                environment.put("GMSHIELD_HTTPS_PORT", none);
            }

            StartupSettings settings = check(environment);

            assertThat(settings.refusedSettings()).as(String.valueOf(none)).containsExactly("GMSHIELD_HTTPS_PORT");
            assertRefusalLine(settings, "setting.missing");
        }
    }

    @Test
    void theHttpsListenerWithoutItsLeafIsRefusedAndNamedInBothModes(@TempDir Path certificates) throws Exception {
        Path noFolder = certificates.resolve("none");
        Path onlyTheCertificate = Files.createDirectory(certificates.resolve("certificate"));
        Files.writeString(onlyTheCertificate.resolve("tls.crt"), "certificate");
        Path onlyTheKey = Files.createDirectory(certificates.resolve("key"));
        Files.writeString(onlyTheKey.resolve("tls.key"), "key");
        Path emptyKey = Files.createDirectory(certificates.resolve("empty"));
        Files.writeString(emptyKey.resolve("tls.crt"), "certificate");
        Files.createFile(emptyKey.resolve("tls.key"));
        Path keyIsAFolder = Files.createDirectory(certificates.resolve("folder"));
        Files.writeString(keyIsAFolder.resolve("tls.crt"), "certificate");
        Files.createDirectory(keyIsAFolder.resolve("tls.key"));

        for (Map<String, String> mode : List.of(production(), Map.of("GMSHIELD_MODE", "test"))) {
            Map<String, String> environment = new HashMap<>(mode);
            environment.put("GMSHIELD_HTTPS_PORT", "8443");
            for (Path folder : List.of(noFolder, onlyTheCertificate, onlyTheKey, emptyKey, keyIsAFolder)) {
                StartupSettings settings = check(environment, folder);

                assertThat(settings.refusedSettings()).as(folder.toString()).containsExactly("GMSHIELD_HTTPS_PORT");
                assertRefusalLine(settings, "setting.invalid");
                assertThat(settings.refusalLine()).doesNotContain(folder.toString());
            }
        }
    }

    @Test
    void anHttpsPortThatIsNotAFreePortAbove1023IsRefusedInBothModesWithoutBeingPrinted(@TempDir Path certificates)
            throws Exception {
        leaf(certificates);
        for (Map<String, String> mode : List.of(production(), Map.of("GMSHIELD_MODE", "test"))) {
            Map<String, String> environment = new HashMap<>(mode);
            for (String bad : new String[] {"https", "443", "1023", "8080", " 8080 ", "65536", "99999", "123456",
                "-8443", "+8443", "8443.0", "8 443", "0x20fb", "８４４３"}) {
                environment.put("GMSHIELD_HTTPS_PORT", bad);
                StartupSettings settings = check(environment, certificates);

                assertThat(settings.refusedSettings()).as(bad).containsExactly("GMSHIELD_HTTPS_PORT");
                assertThat(settings.refusalReason()).isEqualTo("setting.invalid");
                assertThat(settings.refusalLine()).as(bad).doesNotContain("\"" + bad).doesNotContain(bad + "\"");
                assertThatThrownBy(() -> StartupSettings.httpsPort(bad)).isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("GMSHIELD_HTTPS_PORT");
            }
        }
    }

    @Test
    void theRestoreCheckStartsNoListenerAndNeedsNoLeaf(@TempDir Path certificates) {
        Map<String, String> environment = production();
        environment.put("GMSHIELD_RESTORE_CHECK", "/var/lib/gmshield/restore/backup/manifest.json");
        environment.put("GMSHIELD_HTTPS_PORT", "8443");

        assertThat(check(environment, certificates.resolve("none")).refused()).isFalse();
        // Nor the port: the restore check listens nowhere.
        environment.remove("GMSHIELD_HTTPS_PORT");
        assertThat(check(environment, certificates.resolve("none")).refused()).isFalse();

        // A port that is set is still checked.
        environment.put("GMSHIELD_HTTPS_PORT", "8080");
        assertThat(check(environment, certificates).refusedSettings())
                .containsExactly("GMSHIELD_HTTPS_PORT");
    }

    @org.junit.jupiter.api.BeforeAll
    static void mountedLeaf() throws java.io.IOException {
        leaf(mounted);
    }

    /** {@link StartupSettings#check(Map, Path)} with the mounted leaf of {@link #mounted}. */
    private static StartupSettings check(Map<String, String> environment) {
        return StartupSettings.check(environment, mounted);
    }

    private static StartupSettings check(Map<String, String> environment, Path certificates) {
        return StartupSettings.check(environment, certificates);
    }

    /** Two files that stand for the leaf: the start only looks at them, the listener reads them. */
    private static void leaf(Path certificates) throws java.io.IOException {
        Files.writeString(certificates.resolve("tls.crt"), "certificate");
        Files.writeString(certificates.resolve("tls.key"), "key");
    }

    private static Map<String, String> production() {
        Map<String, String> environment = new HashMap<>();
        environment.put("GMSHIELD_DB_URL", "jdbc:postgresql://db.example:5432/gmshield");
        environment.put("GMSHIELD_DB_USER", "gmshield");
        environment.put("GMSHIELD_DB_PASSWORD", SECRET_VALUE);
        environment.put("GMSHIELD_REDIS_HOST", "redis.example");
        environment.put("GMSHIELD_REDIS_USERNAME", "backend");
        environment.put("GMSHIELD_REDIS_PASSWORD", SECRET_VALUE);
        environment.put("GMSHIELD_VAULT_MASTER_KEY", MASTER_KEY);
        environment.put("GMSHIELD_VAULT_INDEX_KEY", INDEX_KEY);
        environment.put("GMSHIELD_GOOGLE_CLIENT_ID", "client-id.apps.example");
        environment.put("GMSHIELD_GOOGLE_CLIENT_SECRET", SECRET_VALUE);
        environment.put("GMSHIELD_HTTPS_PORT", "8443");
        environment.put("GMSHIELD_PUBLIC_URL", "http://localhost:3000");
        environment.put("GMSHIELD_FRONTEND_CREDENTIAL", CREDENTIAL_VALUE);
        environment.put("GMSHIELD_WORKER_CREDENTIAL", WORKER_CREDENTIAL_VALUE);
        return environment;
    }
}
