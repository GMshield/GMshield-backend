package io.github.gmshield.scope.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.library.data.InMemoryLibraryStore;
import io.github.gmshield.library.data.LibraryStore;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.service.TestLibraries;
import io.github.gmshield.materials.data.InMemoryIndexStore;
import io.github.gmshield.materials.data.InMemoryMaterialStore;
import io.github.gmshield.materials.service.TestMaterials;
import io.github.gmshield.shared.data.InMemoryTransactionManager;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.TestVaults;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;

/**
 * Story 10.4 without a database: a user's sample campaign takes the sample library's ready sources as its system tier,
 * read under the reserved owner, and never a third owner's. The passages, references and removed versions read across
 * the two owners; the worker input names the reserved owner and its token key on the system tier only; the asker's
 * owner stays bound after every read; a library that is not set up gives the tier no source.
 */
class SampleScopeTest {

    private final InMemoryMaterialStore materials = new InMemoryMaterialStore();
    private final InMemoryIndexStore index = new InMemoryIndexStore(materials);
    private final InMemoryLibraryStore libraryStore = new InMemoryLibraryStore();
    private final InMemoryTransactionManager transactions = new InMemoryTransactionManager();
    private final List<byte[]> handedKeys = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Vault vault = TestVaults.handingOutTokenKeys(handedKeys);
    private final StaticListableBeanFactory beans = new StaticListableBeanFactory();
    private ScopeFixture fixture;
    private Library library;
    private Scopes scopes;

    @BeforeEach
    void wire() {
        beans.addBean("transactions", transactions);
        beans.addBean("clock", new MutableClock(Instant.parse("2026-12-04T12:00:00Z")));
        library = TestLibraries.library(libraryStore, vault, beans.getBeanProvider(PlatformTransactionManager.class),
                beans.getBeanProvider(Clock.class));
        scopes = new Scopes(library, TestMaterials.scopeReads(materials, index, vault, ids -> Set.of(),
                ids -> Set.of(), beans.getBeanProvider(PlatformTransactionManager.class), library), TestMaterials.NO_RECORDS,
                TestMaterials.CORE_KEYS, TestMaterials.NO_TERMS, new StubCampaignArtifacts(),
                new StubCampaignOverrides(), vault, beans.getBeanProvider(PlatformTransactionManager.class));
        fixture = new ScopeFixture(library, libraryStore, materials, index, vault, transactions);
    }

    /** The reserved owner and its system's ready version, a user's sample campaign, and a third owner's version. */
    private record World(UUID reserved, UUID sampleVersion, UUID samplePassage, ScopeFixture.Starter user,
                         UUID sampleCampaign, UUID ownVersion, UUID ownPassage, ScopeFixture.Starter third,
                         UUID thirdVersion, UUID thirdPassage) {
    }

    private World world(boolean setUp) {
        UUID reserved = Ids.newId();
        UUID reservedSystem = fixture.system(reserved, "D&D SRD 5.2.1");
        UUID sampleVersion = fixture.material(reserved, null, reservedSystem, "ready").getFirst();
        UUID samplePassage = fixture.passages(reserved, sampleVersion, "SRD", 2).getFirst();
        if (setUp) {
            libraryStore.saveSampleLibrary(new LibraryStore.SampleLibraryRow(reserved, reservedSystem));
        }
        ScopeFixture.Starter user = fixture.starter();
        UUID sampleCampaign = as(user.owner(), () -> library.openSample(Language.PT_BR).id());
        // The user's own material of another campaign: the other tier, off by default.
        UUID ownVersion = fixture.material(user.owner(), user.campaign(), null, "ready").getFirst();
        UUID ownPassage = fixture.passages(user.owner(), ownVersion, "Meu", 1).getFirst();
        ScopeFixture.Starter third = fixture.starter();
        UUID thirdVersion = fixture.material(third.owner(), null, third.system(), "ready").getFirst();
        UUID thirdPassage = fixture.passages(third.owner(), thirdVersion, "Outro", 1).getFirst();
        return new World(reserved, sampleVersion, samplePassage, user, sampleCampaign, ownVersion, ownPassage, third,
                thirdVersion, thirdPassage);
    }

    private ResolvedScope resolve(World w, ScopeSettings settings) {
        return as(w.user().owner(), () -> scopes.resolve(w.sampleCampaign(), settings));
    }

    @Test
    void theSampleCampaignsSystemTierIsTheReservedSystemsReadSourcesUnderTheReservedOwner() {
        World w = world(true);

        ResolvedScope scope = resolve(w, ScopeSettings.STARTING);

        assertThat(scope.sources(Tier.SYSTEM)).containsExactly(w.sampleVersion());
        assertThat(scope.sources(Tier.CAMPAIGN)).isEmpty();
        assertThat(scope.sampleOwner()).contains(w.reserved());
        assertThat(scope.ownerId()).isEqualTo(w.user().owner());
        assertThat(scope.ownerOf(Tier.SYSTEM)).isEqualTo(w.reserved());
        assertThat(scope.ownerOf(Tier.CAMPAIGN)).isEqualTo(w.user().owner());
        assertThat(scope.toString()).contains("sample=true").doesNotContain("SRD");
        // The asker stays bound after the read under the reserved owner.
        assertThat(as(w.user().owner(), () -> {
            scopes.resolve(w.sampleCampaign(), ScopeSettings.STARTING);
            return OwnerContext.require();
        })).isEqualTo(w.user().owner());
    }

    @Test
    void theSampleSystemsMaterialIsPlacedInTheReservedSystemReadUnderTheReservedOwner() {
        World w = world(true);

        List<Scopes.Member> members = as(w.user().owner(), () -> scopes.members(w.sampleCampaign()));

        assertThat(members).filteredOn(member -> member.tier() == Tier.SYSTEM).singleElement()
                .satisfies(member -> {
                    assertThat(member.place()).isEqualTo(new MaterialPlace(MaterialPlace.Kind.SYSTEM,
                            "D&D SRD 5.2.1"));
                    assertThat(member.addedAt()).isNotNull();
                });
        assertThat(members).filteredOn(member -> member.tier() == Tier.OTHER).singleElement()
                .extracting(Scopes.Member::place).extracting(MaterialPlace::kind)
                .isEqualTo(MaterialPlace.Kind.CAMPAIGN);
    }

    @Test
    void theSampleNeverAddsAThirdOwnersSourceWhateverTheTiers() {
        World w = world(true);

        ResolvedScope all = resolve(w, new ScopeSettings(true, true, true, false));

        assertThat(all.allowedSources()).containsExactlyInAnyOrder(w.sampleVersion(), w.ownVersion())
                .doesNotContain(w.thirdVersion());
        assertThat(all.sources(Tier.OTHER)).containsExactly(w.ownVersion());
        assertThat(all.sampleSources()).containsExactly(w.sampleVersion());
        assertThat(all.ownSources()).containsExactly(w.ownVersion());
        // A third owner's passage is refused, alone or among the sample's and the asker's own.
        assertRefused(() -> as(w.user().owner(), () -> scopes.passages(all, List.of(w.thirdPassage()))));
        assertRefused(() -> as(w.user().owner(), () -> scopes.passages(all,
                List.of(w.samplePassage(), w.ownPassage(), w.thirdPassage()))));
        assertThat(as(w.user().owner(), () -> scopes.references(all,
                List.of(w.thirdPassage(), w.samplePassage())))).extracting(CitedPlace::passageId)
                .containsExactly(w.samplePassage());
    }

    @Test
    void passagesOfTheSampleAndOfTheAskerReadTogetherInTheOrderAsked() {
        World w = world(true);
        ResolvedScope all = resolve(w, new ScopeSettings(true, true, true, false));

        List<ScopedPassage> read = as(w.user().owner(), () -> scopes.passages(all,
                List.of(w.ownPassage(), w.samplePassage())));

        assertThat(read).extracting(ScopedPassage::id).containsExactly(w.ownPassage(), w.samplePassage());
        assertThat(read).extracting(ScopedPassage::tier).containsExactly(Tier.OTHER, Tier.SYSTEM);
        assertThat(read.get(1).text()).isEqualTo("SRD 0");
        List<ScopedResult> results = as(w.user().owner(), () -> scopes.results(all,
                List.of(w.samplePassage(), w.ownPassage())));
        assertThat(results).extracting(ScopedResult::passageId).containsExactly(w.samplePassage(), w.ownPassage());
    }

    @Test
    void sectionsOfTheSampleAndOfTheAskerReadTogetherInTheOrderAskedOrAreRefusedWhole() {
        World w = world(true);
        ResolvedScope all = resolve(w, new ScopeSettings(true, true, true, false));

        List<ScopedSection> read = as(w.user().owner(), () -> scopes.passageSections(all,
                List.of(w.ownPassage(), w.samplePassage())));

        assertThat(read).extracting(ScopedSection::id).containsExactly(w.ownPassage(), w.samplePassage());
        assertThat(read.getFirst().passages()).extracting(ScopedPassage::tier).containsExactly(Tier.OTHER);
        // The sample's two passages are one small chapter, so one section, labelled with the sample's tier.
        assertThat(read.get(1).passages()).extracting(ScopedPassage::text).containsExactly("SRD 0", "SRD 1");
        assertThat(read.get(1).passages()).extracting(ScopedPassage::tier).containsOnly(Tier.SYSTEM);
        assertRefused(() -> as(w.user().owner(), () -> scopes.passageSections(all,
                List.of(w.samplePassage(), w.ownPassage(), w.thirdPassage()))));
    }

    @Test
    void chaptersOfTheSampleAndOfTheAskerReadTogetherInTheOrderAskedOrAreRefusedWhole() {
        World w = world(true);
        ResolvedScope all = resolve(w, new ScopeSettings(true, true, true, false));

        List<ScopedSection> read = as(w.user().owner(), () -> scopes.passageChapters(all,
                List.of(w.samplePassage(), w.ownPassage())));

        assertThat(read).extracting(ScopedSection::id).containsExactly(w.samplePassage(), w.ownPassage());
        assertThat(read.getFirst().passages()).extracting(ScopedPassage::text).containsExactly("SRD 0", "SRD 1");
        assertThat(read.getFirst().passages()).extracting(ScopedPassage::tier).containsOnly(Tier.SYSTEM);
        assertThat(read.get(1).passages()).extracting(ScopedPassage::tier).containsExactly(Tier.OTHER);
        assertRefused(() -> as(w.user().owner(), () -> scopes.passageChapters(all,
                List.of(w.samplePassage(), w.ownPassage(), w.thirdPassage()))));
    }

    @Test
    void theWorkerInputNamesTheReservedOwnerAndItsKeyOnTheSystemTierOnly() {
        World w = world(true);
        ResolvedScope scope = resolve(w, ScopeSettings.STARTING);
        handedKeys.clear();

        JsonNode input = as(w.user().owner(), () -> scopes.questionInput(scope, "Bola de fogo?"));

        assertThat(input.get("owner").asString()).isEqualTo(w.user().owner().toString());
        JsonNode campaign = input.get("tiers").get(0);
        JsonNode system = input.get("tiers").get(1);
        assertThat(campaign.has("owner")).isFalse();
        assertThat(campaign.has("tokenKey")).isFalse();
        assertThat(system.get("owner").asString()).isEqualTo(w.reserved().toString());
        assertThat(Base64.getDecoder().decode(system.get("tokenKey").asString())).hasSize(32);
        assertThat(system.get("tokenKey").asString()).isNotEqualTo(input.get("tokenKey").asString());
        assertThat(system.get("sources").get(0).asString()).isEqualTo(w.sampleVersion().toString());
        // Two keys handed out, the asker's and the reserved owner's, each zeroed once encoded.
        assertThat(handedKeys).hasSize(2).allSatisfy(key -> assertThat(key).containsOnly((byte) 0));
    }

    @Test
    void aSampleVersionIsNotRemovedForTheAskerWhileItIsReady() {
        World w = world(true);
        UUID unknown = Ids.newId();

        Set<UUID> removed = as(w.user().owner(), () -> scopes.removedVersions(Set.of(w.sampleVersion(), unknown,
                w.thirdVersion())));

        assertThat(removed).containsExactlyInAnyOrder(unknown, w.thirdVersion());
    }

    @Test
    void aLibraryThatIsNotSetUpGivesTheSampleCampaignsSystemTierNoSource() {
        World w = world(false);

        ResolvedScope scope = resolve(w, ScopeSettings.STARTING);

        assertThat(scope.sources(Tier.SYSTEM)).isEmpty();
        assertThat(scope.sampleOwner()).isEmpty();
        assertThat(scope.allowedSources()).doesNotContain(w.sampleVersion(), w.thirdVersion());
    }

    @Test
    void anOrdinaryCampaignNeverReadsTheSample() {
        World w = world(true);

        ResolvedScope own = as(w.user().owner(), () -> scopes.resolve(w.user().campaign(),
                new ScopeSettings(true, true, true, false)));

        assertThat(own.sampleOwner()).isEmpty();
        assertThat(own.allowedSources()).doesNotContain(w.sampleVersion(), w.thirdVersion());
    }

    private static void assertRefused(Runnable work) {
        assertThatThrownBy(work::run).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.problem().status()).isEqualTo(403));
    }

    private static <T> T as(UUID owner, Callable<T> work) {
        try {
            return OwnerContext.callAs(owner, work::call);
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
