package io.github.gmshield.vault.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import io.github.gmshield.vault.data.InMemoryDataKeyStore;
import io.github.gmshield.vault.data.WrappedDataKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * F6 part A: a data key under the previous master key is still read, and the pass at start wraps it again under the
 * master key (the spec's I/O matrix: rotation, rerun, a new account meanwhile, a row deleted or re-wrapped meanwhile, an
 * unreadable row, the previous key removed too early, the restore check), with counts and ids only in the log.
 */
class MasterKeyRewrapTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final InMemoryDataKeyStore store = new InMemoryDataKeyStore();
    private final byte[] keyA = VaultCrypto.randomBytes(32);
    private final byte[] keyB = VaultCrypto.randomBytes(32);
    private final byte[] index = VaultCrypto.randomBytes(32);

    private VaultKeys only(byte[] master) {
        return new VaultKeys(master, index);
    }

    private VaultKeys rotating() {
        return new VaultKeys(keyB, index, keyA);
    }

    /** Owners whose data keys are stored under {@code master}, each with one value encrypted under it. */
    private Map<UUID, byte[]> ownersUnder(byte[] master, int count, Map<UUID, Binding> bindings) {
        Vault vault = VaultFixtures.vault(store, only(master));
        Map<UUID, byte[]> stored = new HashMap<>();
        for (int i = 0; i < count; i++) {
            UUID owner = Ids.newId();
            Binding binding = new Binding("note", "body", Ids.newId(), owner);
            bindings.put(owner, binding);
            stored.put(owner, vault.encryptText(binding, "content of " + owner));
        }
        return stored;
    }

    private MasterKeyRewrap rewrap(VaultKeys keys, String... profiles) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        return new MasterKeyRewrap(new DataKeys(store, keys), environment);
    }

    @Test
    void rotationRewrapsEveryRowAndTheContentReadsBackUnderTheNewKeyAlone() {
        Map<UUID, Binding> bindings = new HashMap<>();
        Map<UUID, byte[]> stored = ownersUnder(keyA, 3, bindings);
        Map<String, WrappedDataKey> before = new HashMap<>(store.rows);

        // During the rotation, before the pass: reads work under master B with A as the previous key.
        Vault during = VaultFixtures.vault(store, rotating());
        stored.forEach((owner, value) -> assertThat(during.decryptText(bindings.get(owner), value))
                .isEqualTo("content of " + owner));

        DataKeys.RewrapCounts counts = rewrap(rotating()).run();

        assertThat(counts).isEqualTo(new DataKeys.RewrapCounts(3, 0, 0, 0, 0));
        // Only the wrap changed: same owner and version, a fresh nonce, the same format and length.
        assertThat(store.rows.keySet()).isEqualTo(before.keySet());
        before.forEach((key, old) -> {
            WrappedDataKey now = store.rows.get(key);
            assertThat(now.ownerId()).isEqualTo(old.ownerId());
            assertThat(now.version()).isEqualTo(old.version());
            assertThat(now.wrapped()).hasSameSizeAs(old.wrapped()).startsWith(1).isNotEqualTo(old.wrapped());
            assertThat(Arrays.copyOfRange(now.wrapped(), 1, 13))
                    .isNotEqualTo(Arrays.copyOfRange(old.wrapped(), 1, 13));
        });
        // After it: B alone reads everything (a cold cache), and A opens no row any more.
        Vault after = VaultFixtures.vault(store, only(keyB));
        stored.forEach((owner, value) -> assertThat(after.decryptText(bindings.get(owner), value))
                .isEqualTo("content of " + owner));
        DataKeys underA = new DataKeys(store, only(keyA));
        for (UUID owner : stored.keySet()) {
            assertThatThrownBy(() -> underA.byVersion(owner, 1)).isInstanceOf(IntegrityException.class);
        }
        // A cache filled during the rotation stays right: the data key itself never changed.
        stored.forEach((owner, value) -> assertThat(during.decryptText(bindings.get(owner), value))
                .isEqualTo("content of " + owner));
    }

    @Test
    void aRerunWritesNothing() {
        ownersUnder(keyA, 2, new HashMap<>());
        rewrap(rotating()).run();
        Map<String, WrappedDataKey> afterFirst = new HashMap<>(store.rows);

        DataKeys.RewrapCounts again = rewrap(rotating()).run();
        DataKeys.RewrapCounts withoutPrevious = rewrap(only(keyB)).run();

        assertThat(again).isEqualTo(new DataKeys.RewrapCounts(0, 2, 0, 0, 0));
        assertThat(withoutPrevious).isEqualTo(new DataKeys.RewrapCounts(0, 2, 0, 0, 0));
        assertThat(store.rows).isEqualTo(afterFirst);
    }

    @Test
    void aNewAccountDuringTheRotationGetsItsKeyUnderTheCurrentMasterKey() {
        UUID owner = Ids.newId();

        new DataKeys(store, rotating()).current(owner);

        assertThat(new DataKeys(store, only(keyB)).byVersion(owner, 1)).isNotNull();
        assertThatThrownBy(() -> new DataKeys(store, only(keyA)).byVersion(owner, 1))
                .isInstanceOf(IntegrityException.class);
    }

    @Test
    void aRowDeletedBetweenTheReadAndTheWriteIsSkippedAndNotCountedAsFailed() {
        ownersUnder(keyA, 2, new HashMap<>());
        InMemoryDataKeyStore deleting = new InMemoryDataKeyStore() {
            @Override
            public boolean replaceWrapped(WrappedDataKey read, byte[] wrapped) {
                deleteAll(read.ownerId());          // the account's deletion won the race
                return super.replaceWrapped(read, wrapped);
            }
        };
        deleting.rows.putAll(store.rows);

        MasterKeyRewrap rewrap = new MasterKeyRewrap(new DataKeys(deleting, rotating()), new MockEnvironment());

        List<JsonNode> lines = logged(() -> assertThat(rewrap.run()).isEqualTo(new DataKeys.RewrapCounts(0, 0, 0, 0, 2)));

        assertThat(deleting.rows).isEmpty();
        JsonNode line = event(lines, "vault.master_rewrapped");
        assertThat(line.path("gone").asInt()).isEqualTo(2);
        assertThat(line.path("unreadable").asInt()).isZero();
        assertThat(lines).noneMatch(json -> json.path("event").asString().equals("vault.data_key_failed"));
    }

    @Test
    void aRowAnotherBackendRewrappedFirstIsLeftAsItIs() {
        ownersUnder(keyA, 1, new HashMap<>());
        DataKeys other = new DataKeys(store, rotating());
        Map<String, WrappedDataKey> writtenByOther = new HashMap<>();
        InMemoryDataKeyStore racing = new InMemoryDataKeyStore() {
            @Override
            public boolean replaceWrapped(WrappedDataKey read, byte[] wrapped) {
                other.rewrapAll(true);              // the second backend wrote first
                writtenByOther.putAll(store.rows);
                return store.replaceWrapped(read, wrapped);
            }

            @Override
            public Optional<WrappedDataKey> find(UUID ownerId, int version) {
                return store.find(ownerId, version);
            }
        };
        racing.rows.putAll(store.rows);

        DataKeys.RewrapCounts counts = new DataKeys(racing, rotating()).rewrapAll(true);

        assertThat(counts).isEqualTo(new DataKeys.RewrapCounts(0, 1, 0, 0, 0));
        assertThat(store.rows).isEqualTo(writtenByOther);
        DataKeys underB = new DataKeys(store, only(keyB));
        store.rows.values().forEach(row -> assertThat(underB.byVersion(row.ownerId(), row.version())).isNotNull());
    }

    @Test
    void aRowUnderNeitherKeyIsCountedUnreadableLoggedAndNeverWritten() {
        ownersUnder(keyA, 1, new HashMap<>());
        UUID ownerC = ownersUnder(VaultCrypto.randomBytes(32), 1, new HashMap<>()).keySet().iterator().next();
        WrappedDataKey underC = store.rows.get(ownerC + "/1");

        List<JsonNode> lines = logged(() -> rewrap(rotating()).run());

        assertThat(store.rows.get(ownerC + "/1")).isEqualTo(underC);
        assertThat(event(lines, "vault.master_rewrapped").path("rewrapped").asInt()).isEqualTo(1);
        assertThat(event(lines, "vault.master_rewrapped").path("unreadable").asInt()).isEqualTo(1);
        assertThat(event(lines, "vault.data_key_failed").path("ownerId").asString()).isEqualTo(ownerC.toString());
        assertThat(event(lines, "vault.master_key_mismatch").path("unreadable").asInt()).isEqualTo(1);
    }

    @Test
    void thePreviousKeyRemovedTooEarlyStartsReportsAndWritesNothing() {
        Map<UUID, Binding> oldBindings = new HashMap<>();
        Map<UUID, byte[]> old = ownersUnder(keyA, 2, oldBindings);
        Map<UUID, Binding> newBindings = new HashMap<>();
        Map<UUID, byte[]> fresh = ownersUnder(keyB, 1, newBindings);
        Map<String, WrappedDataKey> before = new HashMap<>(store.rows);

        List<JsonNode> lines = logged(() -> assertThat(rewrap(only(keyB)).run())
                .isEqualTo(new DataKeys.RewrapCounts(0, 1, 0, 2, 0)));

        assertThat(store.rows).isEqualTo(before);
        JsonNode mismatch = event(lines, "vault.master_key_mismatch");
        assertThat(mismatch.path("unreadable").asInt()).isEqualTo(2);
        assertThat(mismatch.path("previousKey").asBoolean()).isFalse();
        Vault vault = VaultFixtures.vault(store, only(keyB));
        fresh.forEach((owner, value) -> assertThat(vault.decryptText(newBindings.get(owner), value))
                .isEqualTo("content of " + owner));
        old.forEach((owner, value) -> assertThatThrownBy(() -> vault.decryptText(oldBindings.get(owner), value))
                .isInstanceOf(IntegrityException.class));
        // The key put back: the next start finishes the job.
        assertThat(rewrap(rotating()).run()).isEqualTo(new DataKeys.RewrapCounts(2, 1, 0, 0, 0));
    }

    @Test
    void theRestoreCheckWritesNothingAndCountsARowUnderThePreviousKeyAsReadable() {
        Map<UUID, Binding> bindings = new HashMap<>();
        Map<UUID, byte[]> stored = ownersUnder(keyA, 2, bindings);
        Map<String, WrappedDataKey> before = new HashMap<>(store.rows);

        List<JsonNode> lines = logged(() -> assertThat(rewrap(rotating(), "restore-check").run())
                .isEqualTo(new DataKeys.RewrapCounts(0, 0, 2, 0, 0)));

        assertThat(store.rows).isEqualTo(before);
        assertThat(event(lines, "vault.master_rewrapped").path("write").asBoolean()).isFalse();
        assertThat(event(lines, "vault.master_rewrapped").path("left").asInt()).isEqualTo(2);
        assertThat(lines).noneMatch(line -> line.path("event").asString().equals("vault.master_key_mismatch"));
        Vault vault = VaultFixtures.vault(store, rotating());
        stored.forEach((owner, value) -> assertThat(vault.decryptText(bindings.get(owner), value))
                .isEqualTo("content of " + owner));
    }

    @Test
    void everyPageIsWalked() {
        int rows = DataKeys.REWRAP_PAGE * 2 + 1;
        DataKeys underA = new DataKeys(store, only(keyA));
        for (int i = 0; i < rows; i++) {
            underA.current(Ids.newId());
        }

        assertThat(new DataKeys(store, rotating()).rewrapAll(true).rewrapped()).isEqualTo(rows);
        assertThat(new DataKeys(store, only(keyB)).rewrapAll(true).current()).isEqualTo(rows);
    }

    @Test
    void aTableOfWholePagesEndsOnAnEmptyPage() {
        int rows = DataKeys.REWRAP_PAGE * 2;
        DataKeys underA = new DataKeys(store, only(keyA));
        for (int i = 0; i < rows; i++) {
            underA.current(Ids.newId());
        }
        AtomicInteger pages = new AtomicInteger();
        InMemoryDataKeyStore counting = new InMemoryDataKeyStore() {
            @Override
            public List<WrappedDataKey> page(UUID afterOwner, int afterVersion, int limit) {
                pages.incrementAndGet();
                return super.page(afterOwner, afterVersion, limit);
            }
        };
        counting.rows.putAll(store.rows);

        assertThat(new DataKeys(counting, rotating()).rewrapAll(true).rewrapped()).isEqualTo(rows);
        assertThat(pages.get()).isEqualTo(3);
        assertThat(new DataKeys(counting, only(keyB)).rewrapAll(false).current()).isEqualTo(rows);
    }

    @Test
    void everyVersionOfAnOwnerIsRewrapped() {
        UUID owner = Ids.newId();
        DataKeys underA = new DataKeys(store, only(keyA));
        underA.current(owner);
        byte[] second = VaultCrypto.randomBytes(32);
        store.insertIfAbsent(new WrappedDataKey(owner, 2, underA.wrap(owner, 2, second)));
        byte[] first = underA.byVersion(owner, 1).getEncoded();

        assertThat(new DataKeys(store, rotating()).rewrapAll(true)).isEqualTo(new DataKeys.RewrapCounts(2, 0, 0, 0, 0));

        DataKeys underB = new DataKeys(store, only(keyB));
        assertThat(underB.byVersion(owner, 1).getEncoded()).isEqualTo(first);
        assertThat(underB.byVersion(owner, 2).getEncoded()).isEqualTo(second);
        assertThat(underB.current(owner).version()).isEqualTo(2);
    }

    @Test
    void onlyTheFirstFailureLinesOfAPassAreLoggedAndTheCountStaysExact() {
        int unreadable = DataKeys.FAILED_LINES + 5;
        ownersUnder(VaultCrypto.randomBytes(32), unreadable, new HashMap<>());

        List<JsonNode> lines = logged(() -> rewrap(rotating()).run());

        assertThat(lines).filteredOn(json -> json.path("event").asString().equals("vault.data_key_failed"))
                .hasSize(DataKeys.FAILED_LINES);
        JsonNode line = event(lines, "vault.master_rewrapped");
        assertThat(line.path("unreadable").asInt()).isEqualTo(unreadable);
        assertThat(line.path("failedLinesOmitted").asInt()).isEqualTo(5);
        assertThat(event(lines, "vault.master_key_mismatch").path("unreadable").asInt()).isEqualTo(unreadable);
    }

    @Test
    void noKeyValueReachesALogLine() {
        Map<UUID, Binding> bindings = new HashMap<>();
        Map<UUID, byte[]> stored = ownersUnder(keyA, 2, bindings);
        ownersUnder(VaultCrypto.randomBytes(32), 1, new HashMap<>());
        List<String> secrets = new ArrayList<>();
        for (byte[] key : List.of(keyA, keyB, index)) {
            secrets.add(Base64.getEncoder().encodeToString(key));
            secrets.add(HexFormat.of().formatHex(key));
        }
        DataKeys rotation = new DataKeys(store, rotating());
        stored.keySet().forEach(owner -> {
            byte[] dataKey = rotation.byVersion(owner, 1).getEncoded();
            secrets.add(Base64.getEncoder().encodeToString(dataKey));
            secrets.add(HexFormat.of().formatHex(dataKey));
        });
        store.rows.values().forEach(row -> {
            secrets.add(Base64.getEncoder().encodeToString(row.wrapped()));
            secrets.add(HexFormat.of().formatHex(row.wrapped()));
        });

        List<String> raw = new ArrayList<>();
        List<JsonNode> lines = logged(() -> {
            rewrap(rotating()).run();
            rewrap(only(keyB)).run();
            rewrap(only(keyA)).run();
        }, raw);

        assertThat(lines).isNotEmpty();
        assertThat(String.join("\n", raw)).doesNotContain(secrets.toArray(String[]::new));
        assertThat(rotating().toString()).isEqualTo("VaultKeys[hidden]");
    }

    @Test
    void aFailingPassNeverFailsTheStart() {
        InMemoryDataKeyStore broken = new InMemoryDataKeyStore() {
            @Override
            public List<WrappedDataKey> page(UUID afterOwner, int afterVersion, int limit) {
                throw new IllegalStateException("database down");
            }
        };
        MasterKeyRewrap rewrap = new MasterKeyRewrap(new DataKeys(broken, rotating()), new MockEnvironment());

        List<JsonNode> lines = logged(rewrap::atStart);

        assertThat(event(lines, "vault.master_rewrap_failed").path("errorType").asString())
                .isEqualTo(IllegalStateException.class.getName());
    }

    private static JsonNode event(List<JsonNode> lines, String name) {
        return lines.stream().filter(line -> line.path("event").asString().equals(name)).findFirst().orElseThrow();
    }

    private static List<JsonNode> logged(Runnable action) {
        return logged(action, new ArrayList<>());
    }

    private static List<JsonNode> logged(Runnable action, List<String> raw) {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        root.addAppender(appender);
        try {
            action.run();
        } finally {
            root.detachAppender(appender);
            appender.stop();
        }
        JsonLineLogFormatter formatter = new JsonLineLogFormatter();
        List<JsonNode> lines = new ArrayList<>();
        for (ILoggingEvent loggingEvent : appender.list) {
            String line = formatter.format(loggingEvent);
            raw.add(line);
            lines.add(JSON.readTree(line));
        }
        return lines;
    }
}
