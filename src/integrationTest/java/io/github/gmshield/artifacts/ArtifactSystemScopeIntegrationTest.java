package io.github.gmshield.artifacts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.artifacts.data.ArtifactSystemScopeStore;
import io.github.gmshield.artifacts.service.Artifacts;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.service.SystemDeletion;
import io.github.gmshield.library.service.TestLibraries;
import io.github.gmshield.scope.service.CampaignArtifacts;
import io.github.gmshield.scope.service.ScopeSettings;
import io.github.gmshield.scope.service.ScopedRecordContent;
import io.github.gmshield.scope.service.Scopes;
import io.github.gmshield.scope.service.Tier;
import io.github.gmshield.shared.service.OwnerContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The system scope of an artifact on PostgreSQL (contract 1.99.0, V78): one {@code artifact_system_scope} row, of the
 * owner, makes it a source and a read of every other readable campaign of its system, one created later included, never
 * of another system's or another owner's, and only while that campaign's system tier is on; a share beside it leaves it
 * listed once and is what it goes back to; a new artifact is stored with it in one transaction; two changes at once
 * store one row; the keys hold the row within its owner; and nothing is left once the artifact, its campaign or its
 * system is deleted, the artifact's row alone included (the cascade a previous release's deletion relies on).
 *
 * <p>The properties are {@code ArtifactsIntegrationTest}'s, so the classes share one application context.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false",
    "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-deletion-it"})
@ActiveProfiles("test-mode")
class ArtifactSystemScopeIntegrationTest {

    private static final String KAEL = "Espada de Kael";

    @Autowired
    private Accounts accounts;
    @Autowired
    private Library library;
    @Autowired
    private Artifacts artifacts;
    @Autowired
    private ArtifactSystemScopeStore systemScopes;
    @Autowired
    private CampaignArtifacts campaignArtifacts;
    @Autowired
    private Scopes scopes;
    @Autowired
    private SystemDeletion deletion;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PlatformTransactionManager transactions;

    /** An owner with the starter system and campaign, as a first sign-in makes them. */
    private record Owner(UUID id, UUID system, UUID campaign) {
    }

    @BeforeEach
    @AfterEach
    void freeTheIngestionLane() {
        jdbc.sql("update job set state = 'cancelled', grant_hash = null, claim_renew_at = null, claim_lapses_at = null"
                + " where lane = 'ingestion' and state in ('waiting', 'offered', 'running')").update();
    }

    @Test
    void aSystemWideArtifactIsASourceOfACampaignCreatedLaterAndNeverOfAnotherSystemOrOwner() throws Exception {
        Owner a = owner();
        Owner b = owner();
        UUID farSystem = as(a.id(), () -> library.createSystem(new Library.SystemFields("Outro sistema", null, null)))
                .id();
        UUID far = campaign(a, farSystem, "Mesa distante");
        UUID kael = artifact(a, a.campaign(), KAEL);
        assertThat(as(a.id(), () -> artifacts.get(a.campaign(), kael)).orElseThrow().systemWide()).isFalse();

        Artifacts.Artifact wide = scope(a, a.campaign(), kael, true).orElseThrow();
        assertThat(wide.systemWide()).isTrue();
        assertThat(wide.sharedWith()).isEmpty();
        assertThat(jdbc.sql("select owner_id from artifact_system_scope where artifact_id = ?").param(kael)
                .query(UUID.class).single()).isEqualTo(a.id());
        assertThat(count("artifact_share", "artifact_id = ?", kael)).isZero();
        assertThat(count("artifact_index", "record_id = ?", kael)).isOne();
        assertThat(count("record_version", "record_id = ?", kael)).isOne();

        // A campaign created after it: a source of its system tier, read there, with no row stored for it.
        UUID later = campaign(a, a.system(), "Mesa de sexta");
        assertThat(as(a.id(), () -> campaignArtifacts.shared(later))).containsExactly(kael);
        assertThat(as(a.id(), () -> campaignArtifacts.ids(later))).isEmpty();
        assertThat(as(a.id(), () -> campaignArtifacts.readShared(later, List.of(kael))))
                .extracting(CampaignArtifacts.Artifact::name).containsExactly(KAEL);
        assertThat(as(a.id(), () -> scopes.resolve(later, ScopeSettings.STARTING)).shared()).containsExactly(kael);
        List<ScopedRecordContent> read = as(a.id(), () -> scopes.citedRecords(scopes.resolve(later,
                ScopeSettings.STARTING), List.of(kael)));
        assertThat(read).singleElement().satisfies(one -> assertThat(one.record().tier()).isEqualTo(Tier.SYSTEM));
        Artifacts.Artifact there = as(a.id(), () -> artifacts.get(later, kael)).orElseThrow();
        assertThat(there.sharedFrom().campaignId()).isEqualTo(a.campaign());
        assertThat(there.systemWide()).isTrue();
        Artifacts.Page page = as(a.id(), () -> artifacts.list(later, null, null, 0, 20)).orElseThrow();
        assertThat(page.total()).isOne();
        assertThat(page.items()).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo(kael);
            assertThat(item.systemWide()).isTrue();
            assertThat(item.sharedFrom().campaignId()).isEqualTo(a.campaign());
        });
        assertThat(as(a.id(), () -> artifacts.items(later, null, 0, 20)).orElseThrow().items()).singleElement()
                .satisfies(entry -> assertThat(entry.sharedFrom().campaignId()).isEqualTo(a.campaign()));
        assertThat(as(a.id(), () -> scopes.removedArtifacts(later, Set.of(kael)))).isEmpty();
        // Its own campaign reads it as before.
        assertThat(as(a.id(), () -> campaignArtifacts.shared(a.campaign()))).isEmpty();
        assertThat(as(a.id(), () -> scopes.resolve(a.campaign(), ScopeSettings.STARTING)).artifacts())
                .containsExactly(kael);

        // Another system of the same owner, and another owner: nothing of it, whichever campaign they name.
        assertReadsNothing(a, far, kael);
        assertReadsNothing(b, b.campaign(), kael);
        assertReadsNothing(b, later, kael);
        assertThat(scope(b, a.campaign(), kael, false)).isEmpty();
        assertThat(scope(a, later, kael, false)).isEmpty();
        as(b.id(), () -> new TransactionTemplate(transactions).execute(status -> {
            assertThat(systemScopes.all()).isEmpty();
            assertThat(systemScopes.among(List.of(kael))).isEmpty();
            assertThat(systemScopes.deleteOf(List.of(kael))).isZero();
            return null;
        }));
        assertThat(count("artifact_system_scope", "artifact_id = ?", kael)).isOne();
    }

    @Test
    void withTheSystemTierOffItIsNoSourceWhateverTheCampaignTier() throws Exception {
        Owner a = owner();
        UUID quinta = campaign(a, a.system(), "Mesa de quinta");
        UUID kael = artifact(a, a.campaign(), KAEL);
        scope(a, a.campaign(), kael, true).orElseThrow();

        ScopeSettings off = new ScopeSettings(true, false, false, false, Set.of());
        assertThat(as(a.id(), () -> scopes.resolve(quinta, off)).shared()).isEmpty();
        assertThat(as(a.id(), () -> scopes.status(quinta, off)).hasSources()).isFalse();
        assertThat(as(a.id(), () -> scopes.citedRecords(scopes.resolve(quinta, off), List.of(kael)))).isEmpty();
        ScopeSettings systemOnly = new ScopeSettings(false, true, false, false, Set.of());
        assertThat(as(a.id(), () -> scopes.resolve(quinta, systemOnly)).shared()).containsExactly(kael);
        assertThat(as(a.id(), () -> scopes.status(quinta, systemOnly)).hasSources()).isTrue();
        // Still opened from an old citation.
        assertThat(as(a.id(), () -> artifacts.get(quinta, kael))).isPresent();
        assertThat(as(a.id(), () -> scopes.removedArtifacts(quinta, Set.of(kael)))).isEmpty();
    }

    @Test
    void sharedAndSystemWideItAppearsOnceAndBackInItsCampaignOnlyItsSharesAreLeft() throws Exception {
        Owner a = owner();
        UUID quinta = campaign(a, a.system(), "Mesa de quinta");
        UUID domingo = campaign(a, a.system(), "Mesa de domingo");
        UUID kael = artifact(a, a.campaign(), KAEL);
        as(a.id(), () -> artifacts.share(a.campaign(), kael, List.of(quinta))).orElseThrow();

        Artifacts.Artifact both = scope(a, a.campaign(), kael, true).orElseThrow();
        assertThat(both.sharedWith()).extracting(Artifacts.SharedWith::campaignId).containsExactly(quinta);
        Artifacts.Page page = as(a.id(), () -> artifacts.list(quinta, null, null, 0, 20)).orElseThrow();
        assertThat(page.items()).extracting(Artifacts.Summary::id).containsExactly(kael);
        assertThat(page.total()).isOne();
        assertThat(page.types()).containsExactly(new Artifacts.TypeCount("item", 1));
        assertThat(as(a.id(), () -> artifacts.items(quinta, null, 0, 20)).orElseThrow().total()).isOne();
        assertThat(as(a.id(), () -> campaignArtifacts.readShared(quinta, List.of(kael)))).hasSize(1);
        assertThat(as(a.id(), () -> campaignArtifacts.shared(domingo))).containsExactly(kael);
        // Again: one row.
        scope(a, a.campaign(), kael, true).orElseThrow();
        assertThat(count("artifact_system_scope", "artifact_id = ?", kael)).isOne();

        Artifacts.Artifact back = scope(a, a.campaign(), kael, false).orElseThrow();
        assertThat(back.systemWide()).isFalse();
        assertThat(back.sharedWith()).extracting(Artifacts.SharedWith::campaignId).containsExactly(quinta);
        assertThat(as(a.id(), () -> artifacts.get(quinta, kael)).orElseThrow().systemWide()).isFalse();
        assertThat(as(a.id(), () -> campaignArtifacts.shared(quinta))).containsExactly(kael);
        assertReadsNothing(a, domingo, kael);
        assertThat(as(a.id(), () -> scopes.removedArtifacts(domingo, Set.of(kael)))).containsExactly(kael);
        assertThat(count("artifact_system_scope", "artifact_id = ?", kael)).isZero();
        assertThat(scope(a, a.campaign(), kael, false)).isPresent();
    }

    @Test
    void aNewArtifactIsStoredWithItsScopeAndARefusedSaveStoresNeither() throws Exception {
        Owner a = owner();
        Artifacts.AtSave wide = new Artifacts.AtSave(null, false, null, null, true);
        Artifacts.Artifact created = as(a.id(), () -> artifacts.create(a.campaign(), written(KAEL), wide))
                .orElseThrow();
        assertThat(created.systemWide()).isTrue();
        assertThat(as(a.id(), () -> artifacts.get(a.campaign(), created.id())).orElseThrow()).isEqualTo(created);

        // An override that is no target refuses the whole save.
        assertThatThrownBy(() -> as(a.id(), () -> artifacts.create(a.campaign(), written("Arco"),
                new Artifacts.AtSave(null, true, UUID.randomUUID(), null, true)))).isInstanceOf(RuntimeException.class);
        assertThat(count("artifact_system_scope", "owner_id = ?", a.id())).isOne();
        assertThat(count("record", "campaign_id = ?", a.campaign())).isOne();
    }

    @Test
    void theKeysHoldOneRowPerArtifactWithinItsOwnerAndTwoChangesAtOnceStoreOne() throws Exception {
        Owner a = owner();
        Owner b = owner();
        UUID kael = artifact(a, a.campaign(), KAEL);
        ExecutorService threads = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Optional<Artifacts.Artifact>>> changes = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                changes.add(threads.submit(() -> {
                    go.await();
                    return scope(a, a.campaign(), kael, true);
                }));
            }
            go.countDown();
            for (Future<Optional<Artifacts.Artifact>> change : changes) {
                assertThat(change.get(30, TimeUnit.SECONDS).orElseThrow().systemWide()).isTrue();
            }
        } finally {
            threads.shutdownNow();
        }
        assertThat(count("artifact_system_scope", "artifact_id = ?", kael)).isOne();

        String insert = "insert into artifact_system_scope (artifact_id, owner_id, created_at) values (?, ?, now())";
        assertThatThrownBy(() -> jdbc.sql(insert).params(kael, a.id()).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        UUID arco = artifact(a, a.campaign(), "Arco");
        assertThatThrownBy(() -> jdbc.sql(insert).params(arco, b.id()).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void deletingTheArtifactItsCampaignOrItsSystemLeavesNoRowAndNoRead() throws Exception {
        Owner a = owner();
        UUID quinta = campaign(a, a.system(), "Mesa de quinta");
        UUID domingo = campaign(a, a.system(), "Mesa de domingo");
        UUID kael = artifact(a, a.campaign(), KAEL);
        UUID arco = artifact(a, domingo, "Arco");
        UUID faca = artifact(a, a.campaign(), "Faca");
        for (UUID one : List.of(kael, faca)) {
            scope(a, a.campaign(), one, true).orElseThrow();
        }
        scope(a, domingo, arco, true).orElseThrow();
        assertThat(as(a.id(), () -> campaignArtifacts.shared(quinta))).containsExactlyInAnyOrder(kael, arco, faca);

        // The artifact: gone from the mark on, its row with the pass.
        assertThat(as(a.id(), () -> artifacts.delete(a.campaign(), kael))).isTrue();
        assertThat(as(a.id(), () -> campaignArtifacts.shared(quinta))).containsExactlyInAnyOrder(arco, faca);
        assertThat(scope(a, a.campaign(), kael, false)).isEmpty();
        deletion.sweep();
        assertThat(count("record", "id = ?", kael)).isZero();
        assertThat(count("artifact_system_scope", "artifact_id = ?", kael)).isZero();

        // Its own campaign: never read from one being deleted.
        assertThat(as(a.id(), () -> deletion.deleteCampaign(domingo))).isTrue();
        assertThat(as(a.id(), () -> campaignArtifacts.shared(quinta))).containsExactly(faca);
        assertReadsNothing(a, quinta, arco);
        assertReadsNothing(a, domingo, faca);
        deletion.sweep();
        assertThat(count("campaign", "id = ?", domingo)).isZero();
        assertThat(count("artifact_system_scope", "artifact_id = ?", arco)).isZero();
        assertThat(count("artifact_system_scope", "artifact_id = ?", faca)).isOne();

        // The artifact's row alone, as a release that does not know the table removes it: the key cascades.
        UUID clava = artifact(a, a.campaign(), "Clava");
        scope(a, a.campaign(), clava, true).orElseThrow();
        jdbc.sql("delete from artifact_index where record_id = ?").param(clava).update();
        jdbc.sql("delete from record_version where record_id = ?").param(clava).update();
        jdbc.sql("delete from record where id = ?").param(clava).update();
        assertThat(count("artifact_system_scope", "artifact_id = ?", clava)).isZero();

        // The whole system.
        assertThat(as(a.id(), () -> deletion.delete(a.system()))).isTrue();
        assertReadsNothing(a, quinta, faca);
        deletion.sweep();
        assertThat(count("system", "id = ?", a.system())).isZero();
        assertThat(count("artifact_system_scope", "owner_id = ?", a.id())).isZero();
        assertThat(count("record", "owner_id = ?", a.id())).isZero();
    }

    /** The campaign neither lists, reads, opens nor has as a source the artifact, for this owner. */
    private void assertReadsNothing(Owner reader, UUID campaign, UUID artifact) throws Exception {
        assertThat(as(reader.id(), () -> campaignArtifacts.shared(campaign))).doesNotContain(artifact);
        assertThat(as(reader.id(), () -> campaignArtifacts.readShared(campaign, List.of(artifact)))).isEmpty();
        assertThat(as(reader.id(), () -> artifacts.get(campaign, artifact))).isEmpty();
        Optional<Artifacts.Page> page = as(reader.id(), () -> artifacts.list(campaign, null, null, 0, 50));
        assertThat(page.map(Artifacts.Page::items).orElse(List.of())).extracting(Artifacts.Summary::id)
                .doesNotContain(artifact);
    }

    private Optional<Artifacts.Artifact> scope(Owner owner, UUID campaign, UUID artifact, boolean systemWide)
            throws Exception {
        return as(owner.id(), () -> artifacts.setSystemWide(campaign, artifact, systemWide));
    }

    private UUID artifact(Owner owner, UUID campaign, String name) throws Exception {
        return as(owner.id(), () -> artifacts.create(campaign, written(name))).orElseThrow().id();
    }

    private static Artifacts.Written written(String name) {
        return new Artifacts.Written("item", name, List.of(new Artifacts.Field("Dano", "1d8 cortante")), "Antiga.");
    }

    private UUID campaign(Owner owner, UUID system, String name) throws Exception {
        return as(owner.id(), () -> library.createCampaign(system, name)).orElseThrow().id();
    }

    private long count(String table, String where, Object param) {
        return jdbc.sql("select count(*) from " + table + " where " + where).param(param).query(Long.class).single();
    }

    private Owner owner() throws Exception {
        UUID id = TestAccounts.ordinary(accounts);
        return as(id, () -> {
            new TransactionTemplate(transactions)
                    .executeWithoutResult(status -> TestLibraries.starter(library, Language.PT_BR));
            Library.Campaign campaign = library.currentCampaign().orElseThrow();
            return new Owner(id, campaign.system().id(), campaign.id());
        });
    }

    private static <T> T as(UUID owner, Callable<T> work) throws Exception {
        return OwnerContext.callAs(owner, work::call);
    }
}
