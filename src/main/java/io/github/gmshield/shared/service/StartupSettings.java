package io.github.gmshield.shared.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.stream.Collectors;

/**
 * Decides, before anything starts, whether the mode and the settings allow a start.
 *
 * <ul>
 *   <li>{@code GMSHIELD_MODE=test} (set only by the pipeline): built-in throwaway connection
 *       settings. Refused when a production secret is present.</li>
 *   <li>No mode: every required setting must be present, each vault key must be 32 bytes in
 *       Base64, the frontend's and the worker's credentials 32 to 512 header-safe characters other than their
 *       public test-mode values and other than each other, and the public URL an
 *       https origin (http only on localhost). Redis is reached over TLS verified against the private authority (the
 *       {@code redis-tls} profile) unless {@code GMSHIELD_REDIS_TLS=false}, which only the
 *       development setup sets.</li>
 * </ul>
 *
 * The password sign-up switch {@code GMSHIELD_PASSWORD_SIGN_UP} (Story 8.1) is {@code true}, {@code false} or unset
 * (off outside test mode, on in test mode). Outside test mode it turns on only beside the Gmail app password
 * {@code GMSHIELD_MAIL_APP_PASSWORD}, which is then required; the app password is a production secret in any case.
 *
 * In both modes the first administrator's address (Story 9.1), when set, must be an email address, and the session
 * timings, when set, must be positive durations with
 * overlap &lt; renew-after &lt; idle &le; absolute ({@code setting.invalid} otherwise).
 *
 * The restore check {@code GMSHIELD_RESTORE_CHECK} (Story 10.6 part B), the absolute path of a backup's manifest, is
 * accepted outside test mode only (test mode's vault keys are random, so nothing restored could be read): the backend
 * then starts with the {@code restore-check} profile, runs the check once and exits.
 *
 * The HTTPS listener {@code GMSHIELD_HTTPS_PORT} (L9). Outside test mode it is required ({@code setting.missing}
 * without it) and is the only listener (part B): the backend serves HTTPS only. In test mode it is optional: unset,
 * only HTTP 8080 listens; set, HTTPS listens beside it (part A). Set, it must be a port from 1024 to 65535 other than
 * the HTTP one, and the leaf ({@code tls.crt} and {@code tls.key} in {@code /run/gmshield/certs}) must be there to
 * read, or the start is refused ({@code setting.invalid}): the backend never starts without a listener it was asked
 * for. What the two files hold is the server's to read (a file that is no certificate or no key stops its start). The
 * restore check starts no listener: it needs neither the port nor the leaf.
 *
 * The previous master key {@code GMSHIELD_VAULT_PREVIOUS_MASTER_KEY} (security report F6), outside test mode only and
 * optional: when set (not blank), it must be 32 bytes in Base64 like the other two and differ from both, or the start is
 * refused naming it. With it the backend still reads a data key wrapped under it and, at every start, wraps it again
 * under the master key ({@code vault.service.MasterKeyRewrap}).
 *
 * Every production secret ({@link #SECRETS}) may also come as a file (security report F17 part A, {@link SecretFiles}):
 * {@code GmshieldApplication} merges the files' values into the environment it checks here, so a value from a file meets
 * the same checks as one from the environment, test mode's refusal included.
 *
 * A refusal names settings and never prints a value.
 */
public record StartupSettings(boolean testMode, boolean redisTls, boolean restoreCheck, String refusalReason,
                              List<String> refusedSettings) {

    public static final String MODE = "GMSHIELD_MODE";
    public static final String TEST_MODE = "test";
    public static final String TEST_MODE_PROFILE = "test-mode";
    /** Outside test mode, unless switched off: Redis over TLS with the private authority's certificate. */
    public static final String REDIS_TLS_PROFILE = "redis-tls";
    public static final String REDIS_TLS = "GMSHIELD_REDIS_TLS";
    /**
     * The restore check (Story 10.6 part B): the absolute path of the restored backup's manifest. Set, the backend
     * starts without an HTTP listener or a schedule, checks the restored data once and exits (see
     * {@code administration.service.RestoreCheck}). Outside test mode only.
     */
    public static final String RESTORE_CHECK = "GMSHIELD_RESTORE_CHECK";
    /** The profile of the restore check: every schedule and fill at start switched off. */
    public static final String RESTORE_CHECK_PROFILE = "restore-check";

    /**
     * The port of the HTTPS listener (L9): TLS 1.3 with the leaf of the private authority in {@link #CERTS_DIR}. Set by
     * the pipeline contract ({@code .gmshield/pipeline.toml}). Outside test mode it is required and the only listener
     * (part B); in test mode it is optional and listens beside HTTP {@link #HTTP_PORT} (part A).
     */
    public static final String HTTPS_PORT = "GMSHIELD_HTTPS_PORT";
    /** Where the pipeline mounts the service's certificates folder (read-only). */
    public static final String CERTS_DIR = "/run/gmshield/certs";
    /** The backend's leaf certificate and its key, in PEM, inside {@link #CERTS_DIR}. */
    public static final String LEAF_CERTIFICATE = "tls.crt";
    public static final String LEAF_KEY = "tls.key";
    /** The HTTP listener's port of test mode ({@code server.port}): the HTTPS one cannot take it. */
    public static final int HTTP_PORT = 8080;
    private static final int LOWEST_HTTPS_PORT = 1024;
    private static final int HIGHEST_PORT = 65535;

    /** Wraps every owner's data key (AD-19). */
    public static final String VAULT_MASTER_KEY = "GMSHIELD_VAULT_MASTER_KEY";
    /** Source of the fingerprint and token-hash subkeys (AD-19). */
    public static final String VAULT_INDEX_KEY = "GMSHIELD_VAULT_INDEX_KEY";
    /**
     * The master key being replaced (F6), optional: a data key that opens only under it is still read, and each start
     * wraps it again under {@link #VAULT_MASTER_KEY}. Removed once a start reports none left under it.
     */
    public static final String VAULT_PREVIOUS_MASTER_KEY = "GMSHIELD_VAULT_PREVIOUS_MASTER_KEY";
    /** Length of each vault key once decoded from Base64. */
    public static final int VAULT_KEY_BYTES = 32;
    /** The Google OAuth client of the sign-in (Story 1.9), entered by hand in the server's secrets. */
    public static final String GOOGLE_CLIENT_ID = "GMSHIELD_GOOGLE_CLIENT_ID";
    public static final String GOOGLE_CLIENT_SECRET = "GMSHIELD_GOOGLE_CLIENT_SECRET";
    /** The origin the browser sees for the frontend; Google's redirect goes to {@code <it>/auth/google/callback}. */
    public static final String PUBLIC_URL = "GMSHIELD_PUBLIC_URL";
    /**
     * The frontend's service credential (Story 1.10): every {@code /api/v1} call carries it as
     * {@code Authorization: Bearer <it>}. Written by GMshield-pipeline's {@code deploy/data-credentials.sh} into
     * both {@code backend.env} and {@code frontend.env}. Test mode uses {@link #TEST_MODE_FRONTEND_CREDENTIAL}.
     */
    public static final String FRONTEND_CREDENTIAL = "GMSHIELD_FRONTEND_CREDENTIAL";
    /** The fixed, public credential of test mode, known to the frontend's test mode. Never a secret. */
    public static final String TEST_MODE_FRONTEND_CREDENTIAL = "gmshield-test-mode-frontend-credential-not-a-secret";
    /**
     * The worker's credential (Story 1.12): every {@code /internal/v1} call carries it as
     * {@code Authorization: Bearer <it>}, except test mode's own {@code /internal/v1/test-mode/**} routes. Written by
     * GMshield-pipeline's {@code deploy/data-credentials.sh} into both {@code backend.env} and {@code worker.env}.
     * Test mode uses {@link #TEST_MODE_WORKER_CREDENTIAL}.
     */
    public static final String WORKER_CREDENTIAL = "GMSHIELD_WORKER_CREDENTIAL";
    /** The fixed, public worker credential of test mode, known to the worker's test mode. Never a secret. */
    public static final String TEST_MODE_WORKER_CREDENTIAL = "gmshield-test-mode-worker-credential-not-a-secret";
    /** 32 to 512 visible characters that a header can carry (the pipeline writes 64 hex characters). */
    private static final java.util.regex.Pattern CREDENTIAL = java.util.regex.Pattern.compile("[A-Za-z0-9._~+/=-]{32,512}");

    /** Password sign-up (Story 8.1): {@code true} or {@code false}; off when unset, outside test mode. */
    public static final String PASSWORD_SIGN_UP = "GMSHIELD_PASSWORD_SIGN_UP";
    /** The Gmail app password of the sender address, entered by hand in the server's {@code backend.env}. */
    public static final String MAIL_APP_PASSWORD = "GMSHIELD_MAIL_APP_PASSWORD";

    /**
     * The email address of the first administrator (Story 9.1), optional, in both modes; never printed. An address an
     * account could not have is refused.
     */
    public static final String FIRST_ADMINISTRATOR = "GMSHIELD_FIRST_ADMINISTRATOR";

    /** Session timings (Story 1.10), Spring durations ({@code 15m}, {@code PT15M}, {@code 60s}...), in both modes. */
    public static final String SESSION_RENEW_AFTER = "GMSHIELD_SESSION_RENEW_AFTER";
    public static final String SESSION_OVERLAP = "GMSHIELD_SESSION_OVERLAP";
    public static final String SESSION_IDLE_TIMEOUT = "GMSHIELD_SESSION_IDLE_TIMEOUT";
    public static final String SESSION_ABSOLUTE_TIMEOUT = "GMSHIELD_SESSION_ABSOLUTE_TIMEOUT";
    /** The defaults, the same as in {@code application.yaml}. */
    public static final java.time.Duration DEFAULT_RENEW_AFTER = java.time.Duration.ofMinutes(15);
    public static final java.time.Duration DEFAULT_OVERLAP = java.time.Duration.ofSeconds(60);
    public static final java.time.Duration DEFAULT_IDLE_TIMEOUT = java.time.Duration.ofHours(24);
    public static final java.time.Duration DEFAULT_ABSOLUTE_TIMEOUT = java.time.Duration.ofDays(7);
    private static final List<String> SESSION_TIMINGS =
            List.of(SESSION_OVERLAP, SESSION_RENEW_AFTER, SESSION_IDLE_TIMEOUT, SESSION_ABSOLUTE_TIMEOUT);

    /** The only hosts a plain-http public URL may name: the browser treats them as secure for cookies. */
    private static final java.util.Set<String> LOOPBACK_HOSTS = java.util.Set.of("localhost", "127.0.0.1", "[::1]");

    /** Required outside test mode. */
    public static final List<String> REQUIRED = List.of(
            "GMSHIELD_DB_URL", "GMSHIELD_DB_USER", "GMSHIELD_DB_PASSWORD", "GMSHIELD_REDIS_HOST",
            "GMSHIELD_REDIS_USERNAME", "GMSHIELD_REDIS_PASSWORD", VAULT_MASTER_KEY, VAULT_INDEX_KEY,
            GOOGLE_CLIENT_ID, GOOGLE_CLIENT_SECRET, PUBLIC_URL, FRONTEND_CREDENTIAL, WORKER_CREDENTIAL);

    /** Required outside test mode as well when {@link #PASSWORD_SIGN_UP} is on. */
    public static final List<String> PASSWORD_SIGN_UP_REQUIRED = List.of(MAIL_APP_PASSWORD);

    /** Production secrets: test mode refuses to start beside any of them. */
    public static final List<String> SECRETS = List.of(
            "GMSHIELD_DB_PASSWORD", "GMSHIELD_REDIS_PASSWORD", VAULT_MASTER_KEY, VAULT_INDEX_KEY,
            GOOGLE_CLIENT_ID, GOOGLE_CLIENT_SECRET, FRONTEND_CREDENTIAL, WORKER_CREDENTIAL, MAIL_APP_PASSWORD,
            VAULT_PREVIOUS_MASTER_KEY);

    public static final String REASON_UNKNOWN_MODE = "mode.unknown";
    public static final String REASON_MISSING = "setting.missing";
    public static final String REASON_SECRET_IN_TEST_MODE = "mode.test_with_production_secret";
    public static final String REASON_INVALID = "setting.invalid";

    public StartupSettings {
        refusedSettings = List.copyOf(refusedSettings);
    }

    public static StartupSettings check(Map<String, String> environment) {
        return check(environment, Path.of(CERTS_DIR));
    }

    /** As {@link #check(Map)}, with the folder the leaf of the HTTPS listener is read from (the tests give theirs). */
    public static StartupSettings check(Map<String, String> environment, Path certificates) {
        String mode = environment.get(MODE);
        if (isBlank(mode)) {
            String signUp = environment.get(PASSWORD_SIGN_UP);
            if (!validSwitch(signUp)) {
                return refuse(false, REASON_INVALID, List.of(PASSWORD_SIGN_UP));
            }
            List<String> required = new ArrayList<>(REQUIRED);
            if (!isBlank(signUp) && "true".equals(signUp.strip())) {
                required.addAll(PASSWORD_SIGN_UP_REQUIRED);
            }
            // L9 part B: outside test mode the backend serves HTTPS only, so it needs the port; the restore check
            // starts no listener.
            if (isBlank(environment.get(RESTORE_CHECK))) {
                required.add(HTTPS_PORT);
            }
            List<String> missing = required.stream().filter(name -> isBlank(environment.get(name))).toList();
            if (!missing.isEmpty()) {
                return refuse(false, REASON_MISSING, missing);
            }
            List<String> badKeys = invalidVaultKeys(environment);
            if (!badKeys.isEmpty()) {
                return refuse(false, REASON_INVALID, badKeys);
            }
            if (publicUrl(environment.get(PUBLIC_URL)) == null) {
                return refuse(false, REASON_INVALID, List.of(PUBLIC_URL));
            }
            String credential = environment.get(FRONTEND_CREDENTIAL);
            // The public test-mode value would let anyone call the backend: never a real credential.
            if (!frontendCredential(credential) || TEST_MODE_FRONTEND_CREDENTIAL.equals(credential.strip())) {
                return refuse(false, REASON_INVALID, List.of(FRONTEND_CREDENTIAL));
            }
            String workerCredential = environment.get(WORKER_CREDENTIAL);
            // Likewise for the worker's; and the two must differ, so that neither caller can act as the other.
            if (!credential(workerCredential) || TEST_MODE_WORKER_CREDENTIAL.equals(workerCredential.strip())
                    || workerCredential.strip().equals(credential.strip())) {
                return refuse(false, REASON_INVALID, List.of(WORKER_CREDENTIAL));
            }
            List<String> badTimings = invalidSessionTimings(environment);
            if (!badTimings.isEmpty()) {
                return refuse(false, REASON_INVALID, badTimings);
            }
            if (!validFirstAdministrator(environment)) {
                return refuse(false, REASON_INVALID, List.of(FIRST_ADMINISTRATOR));
            }
            String restoreCheck = environment.get(RESTORE_CHECK);
            if (!isBlank(restoreCheck) && !restoreCheck.strip().startsWith("/")) {
                return refuse(false, REASON_INVALID, List.of(RESTORE_CHECK));
            }
            if (!validHttpsListener(environment.get(HTTPS_PORT), certificates, !isBlank(restoreCheck))) {
                return refuse(false, REASON_INVALID, List.of(HTTPS_PORT));
            }
            String tls = environment.get(REDIS_TLS);
            if (isBlank(tls) || "true".equals(tls)) {
                return allowed(false, true, !isBlank(restoreCheck));
            }
            return "false".equals(tls) ? allowed(false, false, !isBlank(restoreCheck))
                    : refuse(false, REASON_INVALID, List.of(REDIS_TLS));
        }
        if (!TEST_MODE.equals(mode)) {
            return refuse(false, REASON_UNKNOWN_MODE, List.of(MODE));
        }
        if (!isBlank(environment.get(RESTORE_CHECK))) {
            // Test mode's vault keys are random: a restored backup could never be read under them.
            return refuse(true, REASON_INVALID, List.of(MODE, RESTORE_CHECK));
        }
        List<String> secrets = SECRETS.stream().filter(name -> !isBlank(environment.get(name))).toList();
        if (!secrets.isEmpty()) {
            List<String> conflict = new ArrayList<>();
            conflict.add(MODE);
            conflict.addAll(secrets);
            return refuse(true, REASON_SECRET_IN_TEST_MODE, conflict);
        }
        String testSignUp = environment.get(PASSWORD_SIGN_UP);
        if (!validSwitch(testSignUp)) {
            return refuse(true, REASON_INVALID, List.of(PASSWORD_SIGN_UP));
        }
        List<String> badTimings = invalidSessionTimings(environment);
        if (!badTimings.isEmpty()) {
            return refuse(true, REASON_INVALID, badTimings);
        }
        if (!validFirstAdministrator(environment)) {
            return refuse(true, REASON_INVALID, List.of(FIRST_ADMINISTRATOR));
        }
        if (!validHttpsListener(environment.get(HTTPS_PORT), certificates, false)) {
            return refuse(true, REASON_INVALID, List.of(HTTPS_PORT));
        }
        return allowed(true, false, false);
    }

    public boolean refused() {
        return refusalReason != null;
    }

    /** One JSON log line that names the reason and the settings. Names are constants: no escaping needed. */
    public String refusalLine() {
        String names = refusedSettings.stream().map(name -> "\"" + name + "\"").collect(Collectors.joining(","));
        return "{\"timestamp\":\"" + Instant.now() + "\",\"level\":\"ERROR\",\"traceId\":\"" + TraceContext.NONE
                + "\",\"unit\":\"application\",\"event\":\"startup.refused\",\"reason\":\"" + refusalReason
                + "\",\"settings\":[" + names + "]}";
    }

    /**
     * The Spring profiles this start adds: {@code test-mode}, or {@code redis-tls} and {@code restore-check} when they
     * apply, or none.
     */
    public List<String> profiles() {
        if (testMode) {
            return List.of(TEST_MODE_PROFILE);
        }
        List<String> profiles = new ArrayList<>();
        if (redisTls) {
            profiles.add(REDIS_TLS_PROFILE);
        }
        if (restoreCheck) {
            profiles.add(RESTORE_CHECK_PROFILE);
        }
        return List.copyOf(profiles);
    }

    /** A refusal decided before the settings' own checks (a secret file's, {@link SecretFiles}): names only. */
    public static StartupSettings refusedBy(String reason, List<String> settings) {
        return refuse(false, reason, settings);
    }

    private static StartupSettings allowed(boolean testMode, boolean redisTls, boolean restoreCheck) {
        return new StartupSettings(testMode, redisTls, restoreCheck, null, List.of());
    }

    private static StartupSettings refuse(boolean testMode, String reason, List<String> settings) {
        return new StartupSettings(testMode, false, false, reason, settings);
    }

    /**
     * The vault keys that are not 32 bytes in standard Base64, or both when they are the same key; then the previous
     * master key, when set, if it is not 32 bytes in Base64 or is the master or the index key (named with the one it
     * equals). The values are only decoded and compared: never kept, printed or put in an exception.
     */
    private static List<String> invalidVaultKeys(Map<String, String> environment) {
        byte[] master = vaultKey(environment.get(VAULT_MASTER_KEY));
        byte[] index = vaultKey(environment.get(VAULT_INDEX_KEY));
        List<String> invalid = new ArrayList<>();
        if (master == null) {
            invalid.add(VAULT_MASTER_KEY);
        }
        if (index == null) {
            invalid.add(VAULT_INDEX_KEY);
        }
        if (invalid.isEmpty() && java.util.Arrays.equals(master, index)) {
            invalid.add(VAULT_MASTER_KEY);
            invalid.add(VAULT_INDEX_KEY);
        }
        String previousValue = environment.get(VAULT_PREVIOUS_MASTER_KEY);
        if (!isBlank(previousValue)) {
            byte[] previous = vaultKey(previousValue);
            if (previous == null) {
                invalid.add(VAULT_PREVIOUS_MASTER_KEY);
            } else if (master != null && java.util.Arrays.equals(previous, master)) {
                addOnce(invalid, VAULT_MASTER_KEY);
                invalid.add(VAULT_PREVIOUS_MASTER_KEY);
            } else if (index != null && java.util.Arrays.equals(previous, index)) {
                addOnce(invalid, VAULT_INDEX_KEY);
                invalid.add(VAULT_PREVIOUS_MASTER_KEY);
            }
        }
        return invalid;
    }

    private static void addOnce(List<String> names, String name) {
        if (!names.contains(name)) {
            names.add(name);
        }
    }

    /** The decoded key, or null when the value is not exactly {@link #VAULT_KEY_BYTES} bytes in Base64. */
    public static byte[] vaultKey(String value) {
        if (value == null) {
            return null;
        }
        try {
            byte[] key = Base64.getDecoder().decode(value.strip());
            return key.length == VAULT_KEY_BYTES ? key : null;
        } catch (IllegalArgumentException notBase64) {
            return null;
        }
    }

    /**
     * The public URL as an origin without a trailing slash ({@code https://app.example} or
     * {@code http://localhost:3000}), or null when it is not an https URL with a host and nothing else
     * (no user, path, query or fragment). Plain http is accepted only for {@code localhost},
     * {@code 127.0.0.1} and {@code [::1]}: elsewhere browsers drop the {@code __Host-} cookies and every
     * sign-in would silently expire.
     */
    public static String publicUrl(String value) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        while (stripped.endsWith("/")) {
            stripped = stripped.substring(0, stripped.length() - 1);
        }
        try {
            java.net.URI uri = new java.net.URI(stripped);
            boolean web = "https".equals(uri.getScheme())
                    || ("http".equals(uri.getScheme()) && LOOPBACK_HOSTS.contains(uri.getHost()));
            boolean originOnly = uri.getHost() != null && uri.getRawUserInfo() == null
                    && (uri.getRawPath() == null || uri.getRawPath().isEmpty())
                    && uri.getRawQuery() == null && uri.getRawFragment() == null;
            return web && originOnly ? stripped : null;
        } catch (java.net.URISyntaxException notAUrl) {
            return null;
        }
    }

    /**
     * The port of the HTTPS listener: empty when the setting is unset or blank. Anything that is not a port from 1024
     * to 65535 other than {@link #HTTP_PORT} throws, with the setting's name and never its value.
     */
    public static OptionalInt httpsPort(String value) {
        if (isBlank(value)) {
            return OptionalInt.empty();
        }
        String digits = value.strip();
        if (digits.length() < 4 || digits.length() > 5 || !digits.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new IllegalArgumentException(HTTPS_PORT);
        }
        int port = Integer.parseInt(digits);
        if (port < LOWEST_HTTPS_PORT || port > HIGHEST_PORT || port == HTTP_PORT) {
            throw new IllegalArgumentException(HTTPS_PORT);
        }
        return OptionalInt.of(port);
    }

    /**
     * Whether the HTTPS listener can start as asked: no port set, or a valid one beside a leaf certificate and key that
     * can be read. The files are only looked at, never read here. Without a web server (the restore check) no leaf is
     * needed.
     */
    private static boolean validHttpsListener(String port, Path certificates, boolean noListener) {
        try {
            return httpsPort(port).isEmpty() || noListener
                    || (readable(certificates.resolve(LEAF_CERTIFICATE)) && readable(certificates.resolve(LEAF_KEY)));
        } catch (IllegalArgumentException notAPort) {
            return false;
        }
    }

    /** A file that is there, not empty, and open to this process. */
    private static boolean readable(Path file) {
        try {
            return Files.isRegularFile(file) && Files.isReadable(file) && Files.size(file) > 0;
        } catch (IOException | SecurityException unreadable) {
            return false;
        }
    }

    /** Whether a value can be the frontend's service credential (see {@link #FRONTEND_CREDENTIAL}). */
    public static boolean frontendCredential(String value) {
        return credential(value);
    }

    /** Whether a value can be a service credential: the frontend's or the worker's ({@link #WORKER_CREDENTIAL}). */
    public static boolean credential(String value) {
        return value != null && CREDENTIAL.matcher(value.strip()).matches();
    }

    /**
     * The session timings, from the environment or their defaults, or empty when one is not a positive
     * duration or they are not in the order overlap &lt; renew-after &lt; idle &le; absolute.
     */
    public static java.util.Optional<SessionTimings> sessionTimings(Map<String, String> environment) {
        java.time.Duration overlap = duration(environment.get(SESSION_OVERLAP), DEFAULT_OVERLAP);
        java.time.Duration renewAfter = duration(environment.get(SESSION_RENEW_AFTER), DEFAULT_RENEW_AFTER);
        java.time.Duration idle = duration(environment.get(SESSION_IDLE_TIMEOUT), DEFAULT_IDLE_TIMEOUT);
        java.time.Duration absolute = duration(environment.get(SESSION_ABSOLUTE_TIMEOUT), DEFAULT_ABSOLUTE_TIMEOUT);
        if (overlap == null || renewAfter == null || idle == null || absolute == null) {
            return java.util.Optional.empty();
        }
        return SessionTimings.ordered(renewAfter, overlap, idle, absolute);
    }

    /** The session timings that are refused: the unreadable ones, or all four when only their order is wrong. */
    private static List<String> invalidSessionTimings(Map<String, String> environment) {
        List<String> unreadable = new ArrayList<>();
        java.time.Duration[] defaults = {DEFAULT_OVERLAP, DEFAULT_RENEW_AFTER, DEFAULT_IDLE_TIMEOUT, DEFAULT_ABSOLUTE_TIMEOUT};
        for (int i = 0; i < SESSION_TIMINGS.size(); i++) {
            if (duration(environment.get(SESSION_TIMINGS.get(i)), defaults[i]) == null) {
                unreadable.add(SESSION_TIMINGS.get(i));
            }
        }
        if (!unreadable.isEmpty()) {
            return unreadable;
        }
        return sessionTimings(environment).isPresent() ? List.of() : SESSION_TIMINGS;
    }

    /** A positive duration in Spring's forms, the default when unset, or null when unreadable or not positive. */
    private static java.time.Duration duration(String value, java.time.Duration fallback) {
        if (isBlank(value)) {
            return fallback;
        }
        try {
            java.time.Duration parsed = org.springframework.boot.convert.DurationStyle.detectAndParse(value.strip());
            return parsed.isNegative() || parsed.isZero() ? null : parsed;
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }

    /** The four session timings, in the only order a start accepts. */
    public record SessionTimings(java.time.Duration renewAfter, java.time.Duration overlap, java.time.Duration idleTimeout,
                                 java.time.Duration absoluteTimeout) {

        /** The timings when overlap &lt; renew-after &lt; idle &le; absolute and all are positive, else empty. */
        public static java.util.Optional<SessionTimings> ordered(java.time.Duration renewAfter, java.time.Duration overlap,
                                                                 java.time.Duration idleTimeout,
                                                                 java.time.Duration absoluteTimeout) {
            if (renewAfter == null || overlap == null || idleTimeout == null || absoluteTimeout == null
                    || overlap.isNegative() || overlap.isZero()
                    || overlap.compareTo(renewAfter) >= 0 || renewAfter.compareTo(idleTimeout) >= 0
                    || idleTimeout.compareTo(absoluteTimeout) > 0) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(new SessionTimings(renewAfter, overlap, idleTimeout, absoluteTimeout));
        }
    }

    /** Unset, {@code true} or {@code false}. */
    private static boolean validSwitch(String value) {
        return isBlank(value) || "true".equals(value.strip()) || "false".equals(value.strip());
    }

    /** Unset, blank or an email address. */
    private static boolean validFirstAdministrator(Map<String, String> environment) {
        String address = environment.get(FIRST_ADMINISTRATOR);
        return isBlank(address) || EmailAddresses.valid(address.strip());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
