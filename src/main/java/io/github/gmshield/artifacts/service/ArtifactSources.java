package io.github.gmshield.artifacts.service;

import io.github.gmshield.artifacts.data.ArtifactShareRow;
import io.github.gmshield.artifacts.data.ArtifactShareStore;
import io.github.gmshield.artifacts.data.ArtifactSystemScopeStore;
import io.github.gmshield.artifacts.data.ArtifactVersionRow;
import io.github.gmshield.artifacts.data.ArtifactVersionStore;
import io.github.gmshield.knowledge.service.ArtifactRecords;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.service.SystemDeletion;
import io.github.gmshield.scope.service.CampaignArtifacts;
import io.github.gmshield.scope.service.ScopedRecordContent;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The campaign's artifacts as the scope reads them (Story 5.1 part B): the {@code scope} module's
 * {@link CampaignArtifacts} port, so a campaign's artifacts are campaign-tier sources of its questions. It answers the
 * ids of a campaign's artifacts, and artifacts by id with their newest version decrypted, within that campaign of the
 * owner only; another campaign's, another owner's or an unknown id is left out. Each call reads in the caller's
 * transaction, or in a read-only one of its own. Nothing is logged here: the scope's lines count what it read. From
 * Story 5.2 part B a deleting artifact is left out of every answer, as one that is gone ({@link ArtifactRecords} reads
 * live artifacts only), and {@link #deleted} names the artifacts whose deletion is recorded
 * ({@link SystemDeletion#artifactDeletionsRecorded}), deleting or gone.
 *
 * <p>Story 5.6 part A: {@link #shared} and {@link #readShared} answer the artifacts shared into a campaign
 * ({@code artifact_share}): a share applies while its artifact is live and its artifact's campaign is readable
 * ({@link Library#places}: archived or not, never one being deleted), worked out when it is read.
 *
 * <p>Contract 1.99.0: an artifact whose scope is its system ({@code artifact_system_scope}) is answered by the same two
 * calls, and by every read here of what is shared into a campaign, exactly as if it were shared with each other readable
 * campaign of its system, one created since included. Which campaigns those are is worked out at each read, from the
 * systems of the two campaigns; one that is shared and system-wide is answered once.
 */
@Service
class ArtifactSources implements CampaignArtifacts {

    private final ArtifactRecords records;
    private final ArtifactVersionStore versions;
    private final ArtifactShareStore shares;
    private final ArtifactSystemScopeStore systemScopes;
    private final Library library;
    private final Vault vault;
    private final ObjectProvider<SystemDeletion> deletions;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    ArtifactSources(ArtifactRecords records, ArtifactVersionStore versions, ArtifactShareStore shares,
                    ArtifactSystemScopeStore systemScopes, Library library, Vault vault,
                    ObjectProvider<SystemDeletion> deletions,
                    ObjectProvider<PlatformTransactionManager> transactions) {
        this.records = records;
        this.versions = versions;
        this.shares = shares;
        this.systemScopes = systemScopes;
        this.library = library;
        this.vault = vault;
        this.deletions = deletions;
        this.transactions = transactions;
    }

    @Override
    public Set<UUID> ids(UUID campaignId) {
        OwnerContext.require();
        return campaignId == null ? Set.of() : reading(() -> Set.copyOf(records.idsOf(List.of(campaignId))));
    }

    @Override
    public Set<UUID> live(UUID campaignId, Collection<UUID> ids) {
        OwnerContext.require();
        if (campaignId == null || ids.isEmpty()) {
            return Set.of();
        }
        return reading(() -> records.findAll(ids).stream().filter(identity -> campaignId.equals(identity.campaignId()))
                .map(ArtifactRecords.Identity::id).collect(Collectors.toUnmodifiableSet()));
    }

    @Override
    public Set<UUID> deleted(Collection<UUID> ids) {
        OwnerContext.require();
        return ids.isEmpty() ? Set.of() : deletions.getObject().artifactDeletionsRecorded(ids);
    }

    @Override
    public List<Artifact> read(UUID campaignId, Collection<UUID> ids) {
        UUID owner = OwnerContext.require();
        if (campaignId == null || ids.isEmpty()) {
            return List.of();
        }
        return reading(() -> opened(records.findAll(ids).stream()
                .filter(identity -> campaignId.equals(identity.campaignId())).toList(), owner));
    }

    @Override
    public Set<UUID> shared(UUID campaignId) {
        OwnerContext.require();
        return campaignId == null ? Set.of() : reading(() -> sharedInto(campaignId, null).stream()
                .map(ArtifactRecords.Identity::id).collect(Collectors.toUnmodifiableSet()));
    }

    @Override
    public List<Artifact> readShared(UUID campaignId, Collection<UUID> ids) {
        UUID owner = OwnerContext.require();
        if (campaignId == null || ids.isEmpty()) {
            return List.of();
        }
        return reading(() -> opened(sharedInto(campaignId, Set.copyOf(ids)), owner));
    }

    /**
     * The owner's live artifacts shared into the campaign {@code campaignId}, or valid for its whole system (contract
     * 1.99.0), among {@code among} when it is not null: each of another campaign that is still readable. Runs in the
     * caller's transaction.
     */
    List<ArtifactRecords.Identity> sharedInto(UUID campaignId, Set<UUID> among) {
        return origins(campaignId, among).stream().map(Origin::identity).toList();
    }

    /**
     * {@link #sharedInto}, each with its own readable campaign (Story 5.6 part B: a list in the campaign it is shared
     * into names it), each once. One read finds the owner's system-wide artifacts; the campaigns and their systems come
     * from the one read of the places, the reading campaign's among them, so an artifact of another system, or a reading
     * campaign that is not readable, never matches. Runs in the caller's transaction.
     */
    List<Origin> origins(UUID campaignId, Set<UUID> among) {
        Set<UUID> shared = shares.into(campaignId).stream().map(ArtifactShareRow::artifactId)
                .filter(id -> among == null || among.contains(id)).collect(Collectors.toUnmodifiableSet());
        Set<UUID> systemWide = among == null ? systemScopes.all() : systemScopes.among(among);
        Set<UUID> ids = new HashSet<>(shared);
        ids.addAll(systemWide);
        if (ids.isEmpty()) {
            return List.of();
        }
        List<ArtifactRecords.Identity> found = records.findAll(ids).stream()
                .filter(identity -> !campaignId.equals(identity.campaignId())).toList();
        if (found.isEmpty()) {
            return List.of();
        }
        Set<UUID> places = found.stream().map(ArtifactRecords.Identity::campaignId)
                .collect(Collectors.toCollection(HashSet::new));
        places.add(campaignId);
        Map<UUID, Library.Campaign> readable = library.places(places, List.of()).campaigns();
        Library.Campaign reading = readable.get(campaignId);
        List<Origin> origins = new ArrayList<>(found.size());
        for (ArtifactRecords.Identity identity : found) {
            Library.Campaign from = readable.get(identity.campaignId());
            // One that is not shared with this campaign is here because its scope is its system: it must be this one's.
            if (from != null && (shared.contains(identity.id())
                    || reading != null && from.system().id().equals(reading.system().id()))) {
                origins.add(new Origin(identity, from));
            }
        }
        return List.copyOf(origins);
    }

    /**
     * A live artifact shared into a campaign, or valid for its whole system, and its own campaign, readable (Story 5.6
     * part B).
     */
    record Origin(ArtifactRecords.Identity identity, Library.Campaign from) {
    }

    /** These artifacts, each with its newest version, decrypted; one with no version is left out. */
    private List<Artifact> opened(List<ArtifactRecords.Identity> found, UUID owner) {
        Map<UUID, ArtifactVersionRow> latest = versions.latest(found.stream().map(ArtifactRecords.Identity::id)
                .toList());
        List<Artifact> read = new ArrayList<>(found.size());
        for (ArtifactRecords.Identity identity : found) {
            ArtifactVersionRow version = latest.get(identity.id());
            if (version == null) {
                continue;
            }
            Artifacts.Artifact artifact = Artifacts.open(vault, identity, version, owner);
            read.add(new Artifact(artifact.id(), artifact.recordType(), artifact.name(), artifact.fields().stream()
                    .map(field -> new ScopedRecordContent.Field(field.name(), field.value())).toList(),
                    artifact.content(), artifact.version()));
        }
        return List.copyOf(read);
    }

    private <T> T reading(Supplier<T> read) {
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setReadOnly(true);
        return template.execute(status -> read.get());
    }
}
