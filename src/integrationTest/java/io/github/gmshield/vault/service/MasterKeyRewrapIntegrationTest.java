package io.github.gmshield.vault.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.vault.data.DataKeyStore;
import io.github.gmshield.vault.data.WrappedDataKey;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/**
 * F6 part A against a real PostgreSQL (test mode): the store's pages over {@code vault_data_key} and its compare-and-set,
 * and the spec's acceptance: rows all under key A, a start with master B and previous A, then one with B alone, and every
 * account's content reads back unchanged while no row opens under A. Other contexts of the suite leave rows under their
 * own random keys in the same table, and other classes may write it meanwhile: every check below is on this test's own
 * owners only, never on the table's counts.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {"GMSHIELD_MODE=test",
    "gmshield.jobs.sweep.enabled=false", "gmshield.materials.upload-sweep.enabled=false",
    "gmshield.materials.version-removal-sweep.enabled=false", "gmshield.library.deletion-sweep.enabled=false",
    "gmshield.exports.sweep.enabled=false", "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false",
    "gmshield.accounts.ledger-dir=${java.io.tmpdir}/gmshield-rewrap-it-ledger/${random.uuid}"})
@ActiveProfiles("test-mode")
class MasterKeyRewrapIntegrationTest {

    @Autowired
    private DataKeyStore store;

    @Autowired
    private JdbcClient jdbc;

    private final byte[] keyA = VaultCrypto.randomBytes(32);
    private final byte[] keyB = VaultCrypto.randomBytes(32);
    private final byte[] index = VaultCrypto.randomBytes(32);

    @Test
    void underAThenBWithPreviousAThenBAloneEveryAccountReadsBackAndNoRowOpensUnderA() {
        Vault underA = new Vault(new DataKeys(store, new VaultKeys(keyA, index)), new VaultKeys(keyA, index));
        Map<UUID, Binding> bindings = new HashMap<>();
        Map<UUID, byte[]> stored = new HashMap<>();
        for (int i = 0; i < 3; i++) {
            UUID owner = Ids.newId();
            Binding binding = new Binding("note", "body", Ids.newId(), owner);
            bindings.put(owner, binding);
            stored.put(owner, underA.encryptText(binding, "content " + i));
        }
        Map<UUID, byte[]> wrapsBefore = wraps(stored);

        new DataKeys(store, new VaultKeys(keyB, index, keyA)).rewrapAll(true);
        Map<UUID, byte[]> wrapsAfter = wraps(stored);
        VaultKeys bAlone = new VaultKeys(keyB, index);
        new DataKeys(store, bAlone).rewrapAll(true);

        // Each own row was re-wrapped by the first start (a new wrap that B alone opens), and the second left it as it was.
        wrapsBefore.forEach((owner, wrap) -> assertThat(wrapsAfter.get(owner)).isNotEqualTo(wrap).hasSameSizeAs(wrap));
        assertThat(wraps(stored)).allSatisfy((owner, wrap) -> assertThat(wrap).isEqualTo(wrapsAfter.get(owner)));
        Vault vault = new Vault(new DataKeys(store, bAlone), bAlone);
        stored.forEach((owner, value) -> assertThat(vault.decryptText(bindings.get(owner), value))
                .isEqualTo(new String(underA.decrypt(bindings.get(owner), value), StandardCharsets.UTF_8)));
        DataKeys aAlone = new DataKeys(store, new VaultKeys(keyA, index));
        for (UUID owner : stored.keySet()) {
            assertThatThrownBy(() -> aAlone.byVersion(owner, 1)).isInstanceOf(IntegrityException.class);
        }
    }

    @Test
    void theCompareAndSetReplacesOnlyTheWrapThatWasReadAndNeverARowThatIsGone() {
        UUID owner = Ids.newId();
        new DataKeys(store, new VaultKeys(keyA, index)).current(owner);
        WrappedDataKey read = store.find(owner, 1).orElseThrow();
        byte[] first = Arrays.copyOf(read.wrapped(), read.wrapped().length);
        first[first.length - 1] ^= 1;
        byte[] second = Arrays.copyOf(read.wrapped(), read.wrapped().length);
        second[second.length - 2] ^= 1;

        assertThat(store.replaceWrapped(read, first)).isTrue();
        assertThat(store.replaceWrapped(read, second)).isFalse();          // the row no longer holds what was read
        assertThat(store.find(owner, 1).orElseThrow().wrapped()).isEqualTo(first);

        store.deleteAll(owner);
        assertThat(store.replaceWrapped(new WrappedDataKey(owner, 1, first), second)).isFalse();
        assertThat(jdbc.sql("select count(*) from vault_data_key where owner_id = ?").param(owner)
                .query(Long.class).single()).isZero();
    }

    @Test
    void pagesWalkThePrimaryKeyInOrderWithoutRepeats() {
        DataKeys underA = new DataKeys(store, new VaultKeys(keyA, index));
        List<String> own = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID owner = Ids.newId();
            underA.current(owner);
            own.add(owner + "/1");
        }

        List<String> seen = new ArrayList<>();
        UUID afterOwner = DataKeyStore.START;
        int afterVersion = 0;
        while (true) {
            List<WrappedDataKey> page = store.page(afterOwner, afterVersion, 2);
            page.forEach(row -> seen.add(row.ownerId() + "/" + row.version()));
            if (page.size() < 2) {
                break;
            }
            afterOwner = page.getLast().ownerId();
            afterVersion = page.getLast().version();
        }

        // A uuid's order in PostgreSQL is its lowercase text's: this test's rows come once each, in that order.
        List<String> ownSeen = seen.stream().filter(own::contains).toList();
        assertThat(ownSeen).isEqualTo(own.stream().sorted().toList());
    }

    private Map<UUID, byte[]> wraps(Map<UUID, byte[]> owners) {
        Map<UUID, byte[]> wraps = new HashMap<>();
        owners.keySet().forEach(owner -> wraps.put(owner, store.find(owner, 1).orElseThrow().wrapped()));
        return wraps;
    }
}
