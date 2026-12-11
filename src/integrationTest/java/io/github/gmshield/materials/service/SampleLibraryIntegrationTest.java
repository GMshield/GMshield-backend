package io.github.gmshield.materials.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.accounts.service.ReservedAccount;
import io.github.gmshield.library.data.CampaignRow;
import io.github.gmshield.library.data.LibraryStore;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.service.TestLibraries;
import io.github.gmshield.materials.data.MaterialRow;
import io.github.gmshield.materials.data.MaterialStore;
import io.github.gmshield.materials.data.MaterialSystemRow;
import io.github.gmshield.materials.data.PassageRow;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.scope.service.CampaignScopes;
import io.github.gmshield.scope.service.MaterialPlace;
import io.github.gmshield.scope.service.ResolvedScope;
import io.github.gmshield.scope.service.SampleLibraries;
import io.github.gmshield.scope.service.ScopeSettings;
import io.github.gmshield.scope.service.ScopedPassage;
import io.github.gmshield.scope.service.ScopedRecord;
import io.github.gmshield.scope.service.Scopes;
import io.github.gmshield.scope.service.SourcePage;
import io.github.gmshield.scope.service.Tier;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.FileStore;
import io.github.gmshield.vault.service.Vault;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Story 10.4 against a real PostgreSQL (test mode). The reserved owner's library and an ordinary owner's each hold data;
 * the ordinary owner's sample campaign resolves its system tier from the reserved system's ready version, and its
 * passages, records and a cited page are read from inside a transaction bound to the asker: each read under the
 * reserved owner runs in a read-only transaction of its own (REQUIRES_NEW), whose Hibernate session takes the reserved
 * owner as its tenant, and the asker's work goes on under the asker afterwards. Also the store's sample queries in SQL
 * and V71's constraints on the reserved account.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false",
    "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-sample-it"})
@ActiveProfiles("test-mode")
class SampleLibraryIntegrationTest {

    private static final List<Double> BOX = List.of(0.1, 0.2, 0.9, 0.3);

    @Autowired
    private Library library;
    @Autowired
    private LibraryStore libraryStore;
    @Autowired
    private MaterialStore store;
    @Autowired
    private ExtractedRecords extracted;
    @Autowired
    private ReservedAccount reservedAccount;
    @Autowired
    private SampleLibraries samples;
    @Autowired
    private Scopes scopes;
    @Autowired
    private CampaignScopes campaignScopes;
    @Autowired
    private AccountStore accountStore;
    @Autowired
    private FileStore files;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private Vault vault;
    @Autowired
    private PlatformTransactionManager transactions;

    private Instant clock = Instant.now().truncatedTo(ChronoUnit.MICROS);

    /**
     * The database is shared by every test: the reserved account, the sample library's row and its file marks go, so
     * the account counts and mailings of the other tests find only their own accounts. The reserved owner's rows stay,
     * owner-scoped and out of every other owner's reach.
     */
    @AfterEach
    void removeTheReservedAccount() {
        jdbc.sql("delete from sample_library_file").update();
        jdbc.sql("delete from sample_library").update();
        jdbc.sql("delete from account where tier = 'reserved'").update();
    }

    /** The reserved library as set up: its owner, system, ready version, its passage on page 2 and its spell. */
    private record Reserved(UUID owner, UUID system, UUID materialId, UUID versionId, UUID passage) {
    }

    @Test
    void theSampleCampaignsScopeReadsTheReservedLibraryUnderItsOwnTenantFromTheAskersTransaction() {
        Reserved reserved = setUpReserved();
        // An ordinary owner with a library of their own, and their sample campaign.
        UUID asker = Ids.newId();
        Library.Campaign starter = as(asker, () -> {
            TestLibraries.starter(library, Language.EN);
            return library.currentCampaign().orElseThrow();
        });
        UUID ownVersion = material(asker, starter.id(), null, "Notas");
        UUID ownPassage = passage(asker, ownVersion, 1, "Minha nota", null);
        Library.Campaign sample = as(asker, () -> samples.open(Language.PT_BR));
        assertThat(sample.sample()).isTrue();
        assertThat(sample.system().sample()).isTrue();
        UUID sampleRecord = as(asker, () -> samples.records(sample.system().id(), "spell", 0, 10).orElseThrow())
                .items().getFirst().id();

        // One transaction bound to the asker: every sample read inside it, then the asker's own work.
        record Read(UUID before, ResolvedScope scope, List<ScopedPassage> passages, List<ScopedRecord> records,
                    SourcePage page, int ownPassages, UUID after) {
        }
        Read read = as(asker, () -> {
            UUID before = OwnerContext.require();
            ResolvedScope scope = scopes.resolve(sample.id(), new ScopeSettings(true, true, true, false));
            List<ScopedPassage> passages = scopes.passages(scope, List.of(reserved.passage(), ownPassage));
            List<ScopedRecord> records = scopes.records(scope, List.of(sampleRecord));
            SourcePage page = scopes.referencePage(sample.id(), reserved.materialId(), reserved.versionId(), 2)
                    .orElseThrow();
            // The asker's own rows are still read under the asker in the outer transaction.
            int own = store.findPassages(List.of(ownPassage, reserved.passage())).size();
            return new Read(before, scope, passages, records, page, own, OwnerContext.require());
        });

        assertThat(read.before()).isEqualTo(asker);
        assertThat(read.after()).isEqualTo(asker);
        assertThat(read.scope().sources(Tier.SYSTEM)).contains(reserved.versionId());
        assertThat(read.scope().ownerOf(Tier.SYSTEM)).isEqualTo(reserved.owner());
        assertThat(read.scope().ownerOf(Tier.OTHER)).isEqualTo(asker);
        assertThat(read.scope().sources(Tier.OTHER)).contains(ownVersion);
        assertThat(read.passages()).extracting(ScopedPassage::id, ScopedPassage::tier)
                .containsExactly(tuple(reserved.passage(), Tier.SYSTEM),
                        tuple(ownPassage, Tier.OTHER));
        assertThat(read.passages().getFirst().text()).isEqualTo("Fire Bolt causa 1d10");
        assertThat(read.records()).extracting(ScopedRecord::recordId, ScopedRecord::tier, ScopedRecord::name)
                .containsExactly(tuple(sampleRecord, Tier.SYSTEM, "Fire Bolt"));
        assertThat(read.page().page()).isEqualTo(2);
        assertThat(read.page().pageTotal()).isEqualTo(3);
        assertThat(read.page().pictureWidth()).isEqualTo(1545);
        assertThat(read.page().passages()).extracting(SourcePage.Place::id).containsExactly(reserved.passage());
        assertThat(read.page().passages().getFirst().boxes()).containsExactly(BOX);
        // Only the asker's own passage: the reserved one is another tenant's row.
        assertThat(read.ownPassages()).isEqualTo(1);
        // The sample record page as the asker's sample system shows it.
        assertThat(as(asker, () -> samples.record(sample.system().id(), sampleRecord)).orElseThrow().name())
                .isEqualTo("Fire Bolt");
        // Another owner without a sample campaign reads nothing of it; a third owner's passage is refused.
        UUID third = Ids.newId();
        assertThat(as(third, () -> store.findPassages(List.of(reserved.passage())))).isEmpty();
        assertThatThrownBy(() -> as(third, () -> scopes.resolve(sample.id(), ScopeSettings.STARTING)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.problem().status()).isEqualTo(404));
    }

    @Test
    void theSampleStoreQueriesAnswerInSql() {
        Reserved reserved = setUpReserved();
        UUID user = Ids.newId();

        // sampleLibrary is one row every owner reads; saving again keeps the first.
        assertThat(as(user, () -> libraryStore.sampleLibrary())).contains(new LibraryStore.SampleLibraryRow(
                reserved.owner(), reserved.system()));
        assertThat(as(user, () -> libraryStore.saveSampleLibrary(new LibraryStore.SampleLibraryRow(Ids.newId(),
                Ids.newId())))).isEqualTo(new LibraryStore.SampleLibraryRow(reserved.owner(), reserved.system()));

        // sampleFile, saveSampleFile and sampleFileMaterial: one mark per fingerprint and per material.
        byte[] fingerprint = vault.fingerprint("sample_library_file", "sha256",
                ("file-" + Ids.newId()).getBytes(StandardCharsets.UTF_8));
        UUID materialId = Ids.newId();
        assertThat(as(user, () -> libraryStore.sampleFile(fingerprint))).isEmpty();
        assertThat(as(user, () -> libraryStore.sampleFileMaterial(materialId))).isFalse();
        assertThat(as(user, () -> libraryStore.saveSampleFile(fingerprint, materialId))).isTrue();
        assertThat(as(user, () -> libraryStore.saveSampleFile(fingerprint, Ids.newId()))).isFalse();
        assertThat(as(user, () -> libraryStore.sampleFile(fingerprint))).contains(materialId);
        assertThat(as(Ids.newId(), () -> libraryStore.sampleFileMaterial(materialId))).isTrue();

        // sampleCampaign: the owner's ready sample campaign only, never another owner's.
        assertThat(as(user, () -> libraryStore.sampleCampaign())).isEmpty();
        UUID campaign = as(user, () -> samples.open(Language.EN).id());
        assertThat(as(user, () -> libraryStore.sampleCampaign())).map(CampaignRow::id).contains(campaign);
        assertThat(as(user, () -> samples.open(Language.PT_BR).id())).isEqualTo(campaign);
        assertThat(as(Ids.newId(), () -> libraryStore.sampleCampaign())).isEmpty();
        assertThat(jdbc.sql("select count(*) from campaign where owner_id = ? and sample").param(user)
                .query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("select count(*) from system where owner_id = ? and sample").param(user)
                .query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void v71KeepsOneReservedAccountWithNoCredentialAndEveryOtherAccountWithOne() {
        UUID reserved = reservedAccount.ensure();
        assertThat(reservedAccount.ensure()).isEqualTo(reserved);
        assertThat(jdbc.sql("select google_id is null and password_hash is null from account where id = ?")
                .param(reserved).query(Boolean.class).single()).isTrue();

        assertRefused(() -> insertAccount("reserved", null, null), "account_one_reserved");
        assertRefused(() -> insertAccount("reserved", "argon2-hash", null), "account_credential_check");
        assertRefused(() -> insertAccount("reserved", null, random()), "account_credential_check");
        assertRefused(() -> insertAccount("ordinary", null, null), "account_credential_check");
        // An ordinary account with a password is still taken (and removed again: it is this test's only).
        UUID ordinary = Ids.newId();
        assertThat(insertAccount(ordinary, "ordinary", "argon2-hash", null)).isEqualTo(1);
        assertThat(jdbc.sql("delete from account where id = ?").param(ordinary).update()).isEqualTo(1);
    }

    @Test
    void theReservedAccountIsLeftOutOfEveryAccountLookUpAndTheSampleCampaignListsTheSrdOnTheSystemTier() {
        Reserved reserved = setUpReserved();
        UUID user = Ids.newId();
        java.util.Map<String, Object> stored = jdbc.sql("select email_fingerprint, username_fingerprint from account"
                + " where id = ?").param(reserved.owner()).query().singleRow();
        byte[] email = (byte[]) stored.get("email_fingerprint");
        byte[] username = (byte[]) stored.get("username_fingerprint");

        // Sign-in, recovery, sign-up and the administrators' list and mailings find no reserved account.
        assertThat(as(user, () -> accountStore.findByUsernameFingerprint(username))).isEmpty();
        assertThat(as(user, () -> accountStore.findByEmailFingerprint(email))).isEmpty();
        assertThat(as(user, () -> accountStore.page(null, null, null, 0, 1000))).extracting(row -> row.row().id())
                .doesNotContain(reserved.owner());
        assertThat(as(user, () -> accountStore.page(reserved.owner(), null, null, 0, 10))).isEmpty();
        assertThat(as(user, () -> accountStore.count(reserved.owner(), null, null))).isZero();
        UUID upTo = as(user, () -> accountStore.highestId()).orElseThrow();
        assertThat(as(user, () -> accountStore.recipientsAfter(null, upTo, 1000))).extracting(AccountRow::id)
                .doesNotContain(reserved.owner());
        long recipients = as(user, () -> accountStore.countRecipients(upTo));
        assertThat(recipients).isEqualTo(as(user, () -> accountStore.recipientsAfter(null, upTo, 1000)).size());
        // A password sign-up at its address is taken; the row goes again, as the only one of this test.
        UUID signUp = Ids.newId();
        assertThat(as(user, () -> accountStore.insert(new AccountRow(signUp, "ordinary", "active", true, null, null,
                random(), email, random(), random(), "argon2-hash", "v", next(), 1, random(), null, null))))
                .isEqualTo(AccountStore.Insert.INSERTED);
        assertThat(jdbc.sql("delete from account where id = ?").param(signUp).update()).isEqualTo(1);

        // The sample campaign's scope view lists the SRD on the system tier.
        UUID asker = Ids.newId();
        as(asker, () -> {
            TestLibraries.starter(library, Language.EN);
            return null;
        });
        Library.Campaign sample = as(asker, () -> samples.open(Language.PT_BR));
        assertThat(as(asker, () -> campaignScopes.view(sample.id())).orElseThrow().materials())
                .extracting(CampaignScopes.Material::id, CampaignScopes.Material::name, CampaignScopes.Material::tier)
                .contains(tuple(reserved.materialId(), "SRD_CC_v5.2.1.pdf", Tier.SYSTEM));
        // Its place is the reserved system, named under the reserved owner, with the date it was added.
        assertThat(as(asker, () -> campaignScopes.view(sample.id())).orElseThrow().materials())
                .filteredOn(material -> material.id().equals(reserved.materialId())).singleElement()
                .satisfies(material -> {
                    assertThat(material.place()).isEqualTo(new MaterialPlace(MaterialPlace.Kind.SYSTEM,
                            "D&D SRD 5.2.1"));
                    assertThat(material.addedAt()).isNotNull();
                });
    }

    // --- helpers

    private Reserved setUpReserved() {
        UUID owner = reservedAccount.ensure();
        UUID system = as(owner, () -> library.setUpSampleSystem("D&D SRD 5.2.1", "5.2.1").systemId());
        UUID materialId = Ids.newId();
        UUID versionId = Ids.newId();
        as(owner, () -> {
            Instant at = next();
            store.insertMaterial(new MaterialRow(materialId, owner, vault.encryptText(new Binding(Uploads.MATERIAL,
                    Uploads.FIELD_NAME, materialId, owner), "SRD_CC_v5.2.1.pdf"), at, "rulebook", "en", null));
            store.insertMaterialSystem(new MaterialSystemRow(Ids.newId(), owner, materialId, system, next()));
            store.insertVersion(new VersionRow(versionId, owner, materialId, "ready", "pdf", 1000L, at, at, 3, "2",
                    null));
            TestMaterials.picturePage(store, vault, files, owner, versionId, 2, webp(), 1545, 2000, List.of(), next());
            TestMaterials.outcome(store, owner, versionId, 1, 3, "read_directly", next());
            return null;
        });
        UUID passage = passage(owner, versionId, 2, "Fire Bolt causa 1d10", List.of(BOX));
        as(owner, () -> extracted.replaceRange(versionId, 1, 3, List.of(new ExtractedRecords.Extracted("spell",
                "Fire Bolt", List.of(new ExtractedRecords.Field("Dano", "1d10")), List.of(passage), 2))));
        return new Reserved(owner, system, materialId, versionId, passage);
    }

    private UUID material(UUID owner, UUID campaign, UUID system, String name) {
        return as(owner, () -> {
            UUID materialId = Ids.newId();
            Instant at = next();
            store.insertMaterial(new MaterialRow(materialId, owner, vault.encryptText(new Binding(Uploads.MATERIAL,
                    Uploads.FIELD_NAME, materialId, owner), name), at, "campaign_notes", null, campaign));
            if (system != null) {
                store.insertMaterialSystem(new MaterialSystemRow(Ids.newId(), owner, materialId, system, next()));
            }
            UUID versionId = Ids.newId();
            store.insertVersion(new VersionRow(versionId, owner, materialId, "ready", "pdf", 100L, at, at));
            return versionId;
        });
    }

    private UUID passage(UUID owner, UUID versionId, int page, String text, List<List<Double>> boxes) {
        return as(owner, () -> {
            UUID id = Ids.newId();
            PassageRow row = TestMaterials.passage(vault, id, owner, versionId, 0, page, text, List.of("Magias"), boxes,
                    boxes == null ? List.of(0, text.length()) : null, next());
            store.insertPassages(List.of(row));
            return id;
        });
    }

    private int insertAccount(String tier, String passwordHash, byte[] googleId) {
        return insertAccount(Ids.newId(), tier, passwordHash, googleId);
    }

    private int insertAccount(UUID id, String tier, String passwordHash, byte[] googleId) {
        return jdbc.sql("insert into account (id, tier, state, confirmed, google_id, google_id_fingerprint, email,"
                        + " email_fingerprint, username, username_fingerprint, password_hash, terms_version,"
                        + " terms_accepted_at, seal_version, seal) values (:id, :tier, 'active', true, :googleId,"
                        + " :googleIdFingerprint, :email, :emailFingerprint, :username, :usernameFingerprint,"
                        + " :passwordHash, 'v', now(), 1, :seal)")
                .param("id", id)
                .param("tier", tier)
                .param("googleId", googleId, java.sql.Types.BINARY)
                .param("googleIdFingerprint", googleId == null ? null : random(), java.sql.Types.BINARY)
                .param("email", random())
                .param("emailFingerprint", random())
                .param("username", random())
                .param("usernameFingerprint", random())
                .param("passwordHash", passwordHash, java.sql.Types.VARCHAR)
                .param("seal", random())
                .update();
    }

    private static void assertRefused(Runnable insert, String constraint) {
        assertThatThrownBy(insert::run).isInstanceOf(DataAccessException.class).hasMessageContaining(constraint);
    }

    private static byte[] random() {
        return Ids.newId().toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** Some bytes that start like a WebP file. */
    private static byte[] webp() {
        byte[] bytes = new byte[600];
        new java.util.Random(600).nextBytes(bytes);
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, bytes, 0, 4);
        return bytes;
    }

    private Instant next() {
        clock = clock.plus(1, ChronoUnit.MILLIS);
        return clock;
    }

    private <T> T as(UUID owner, Supplier<T> work) {
        return OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> work.get()));
    }
}
