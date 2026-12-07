package io.github.gmshield.library.service;

import io.github.gmshield.library.data.CampaignRow;
import io.github.gmshield.library.data.DeletionRow;
import io.github.gmshield.library.data.DeletionStore;
import io.github.gmshield.library.data.LibraryOwnerRows;
import io.github.gmshield.library.data.LibraryStore;
import io.github.gmshield.library.data.RollRow;
import io.github.gmshield.library.data.SystemRow;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.FileStore;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deleting one of the owner's systems (Story 3.1 part B, AD-22): a recorded process that resumes after a restart.
 * What goes: the system, its campaigns, their conversations and every material attached to one of its campaigns or to
 * this system and no other; a material also attached to another system stays and only loses this attachment. Each
 * module removes its own part through its {@link SystemDeletionHandler}; {@code library} removes the campaigns and the
 * system last.
 *
 * <ul>
 *   <li>{@link #preview}: what the confirmation dialog names, {@link Counts}; each module counts its own part.</li>
 *   <li>{@link #delete}: in one transaction the system becomes {@code deleting} (from the commit it and its campaigns
 *       are "not found" to every read and write), each handler prepares (its jobs cancelled, its items hidden), and a
 *       {@code deletion} row records it with {@code not_before}: the latest claim lapse of what was cancelled, or now.
 *       After the commit a one-shot pass is scheduled at {@code not_before} ({@link SystemDeletionSweepSchedule}).</li>
 *   <li>{@link #sweep}: at the start and every {@code gmshield.library.deletion-sweep-every}, a pass of every deletion
 *       that is due, as its owner ({@link OwnerContext#callAs}).</li>
 * </ul>
 *
 * A pass collects again what goes and prepares it again, so whatever arrived during the wait (an upload that
 * completed, a question asked as the system went) goes too; when that cancelled a running job, the deletion waits for
 * its claim to lapse ({@code not_before} moves) and the pass stops. Otherwise each handler removes its part, then one
 * transaction deletes the campaigns and the system and marks the deletion done. Every step is safe to repeat; a pass
 * that fails leaves the deletion for the next one. Two passes of one deletion never run at once in this backend.
 * Logs carry ids, counts and times only.
 *
 * <p>Story 3.2 part B: deleting one of the owner's campaigns is the same process with no system part, a
 * {@code deletion} row of kind {@code campaign}. What goes: the campaign, its conversation and every material attached
 * to it; nothing of its system or of the other campaigns. {@link #previewCampaign} and {@link #deleteCampaign} start
 * it; each handler is given {@code Going(null, [campaign])}; the same sweep and one-shot passes run it, the row's kind
 * picking what is collected and what {@code library} removes last (the campaign row). A system deleted while one of its
 * campaigns is deleting takes that campaign too; the campaign's own deletion then finds it gone and is marked done.
 *
 * <p>Story 3.4 part B: deleting one of the owner's materials ({@link #deleteMaterial}) and removing one superseded
 * version of one ({@link #removeVersion}) are the same process again, of kinds {@code material} and {@code version}.
 * {@code library} knows neither: the {@code materials} module checks the target first, and each handler is given
 * {@code Going.ofMaterial} or {@code Going.ofVersion} with the id alone. There is no system or campaign to mark or
 * delete: the record is written (once per target: a second delete changes nothing) in one transaction with every
 * handler's prepare, and a pass is done once the handlers' removal ends. The same sweep, one-shot passes, claim wait
 * and preparing again run it.
 *
 * <p>Story 3.10 part B: deleting one of the owner's conversations ({@link #deleteConversation}) is the same process
 * again, of kind {@code conversation}, recorded as a material's is. {@code library} keeps the id opaque: the
 * {@code conversations} module checks the target first, and its handler, given {@code Going.ofConversation}, marks the
 * conversation {@code deleting} and cancels its answer jobs in the GM's transaction, then removes its rows; every other
 * handler ignores it. A campaign's or a system's deletion meanwhile takes the conversation too: its own deletion then
 * finds nothing left and is marked done.
 *
 * <p>Story 5.2 part B: deleting one of the owner's artifacts ({@link #deleteArtifact}) is the same process again, of
 * kind {@code artifact}, recorded as a conversation's is. {@code library} keeps the id opaque: the {@code artifacts}
 * module finds the artifact, locks it and marks it deleting in the GM's transaction, then records the deletion in that
 * same transaction; its handler, given {@code Going.ofArtifact}, cancels the artifact's index jobs and waits for their
 * claims, then removes its rows. Every other handler ignores it. A campaign's or a system's deletion meanwhile takes
 * the artifact too: its own deletion then finds nothing left and is marked done.
 *
 * <p>Story 6.1: a campaign's Shields go with it. {@code library} removes them itself, in the transaction that removes
 * the campaign rows (a campaign's or a system's deletion) and just before them, because their key names the campaign.
 *
 * <p>Story 6.2 part B: deleting one of the owner's Shields ({@link #deleteShield}) is the same process again, of kind
 * {@code shield}, recorded as an artifact's is, in the GM's transaction: {@link Shields} locks the campaign, finds the
 * Shield live and not the last, and marks it deleting first. Each handler is given {@code Going.ofShield} with the id
 * alone: only {@code artifacts} acts on it, marking the Shield's live notes deleting at its prepare and removing every
 * note the Shield holds at its removal, as it removes one artifact. Then {@code library} deletes the Shield's row and
 * ends the record, in one transaction ({@link #endShield}). {@link #previewShield} counts its live notes through the
 * handlers. A campaign's or a system's deletion meanwhile takes the Shield too: its own deletion then finds it gone and
 * is marked done.
 *
 * <p>Story 8.7: deleting a whole account ({@link #deleteAccount}) is the same process again, of kind {@code account},
 * whose target is the owner itself. {@code accounts} starts it in the transaction that makes the account
 * {@code deleting}: the record is written (or a done one reopened), every other pending deletion of the owner is marked
 * done (this one takes over what they would remove), and every handler prepares {@code Going.ofAccount}: {@code jobs}
 * cancels every job of the owner and {@code exports} stops its export, so the pass waits for their claims or the
 * export's running pass. A pass ({@link #accountPass}) then, in this order: prepares again and waits as needed (also
 * while another deletion of the owner is still running here); lets every handler remove all of the owner's rows and
 * files in its module; lets every handler finish (the owner's index points, through one {@code index.owner_removal}
 * job that must be done), waiting and looking again until each has; removes {@code library}'s own rows (rolls, Shields,
 * campaigns, systems, the fingerprint backfill's row and every other deletion row); deletes the owner's folder of the
 * file store; destroys the owner's data key; and last, in one transaction, the account's row ({@link AccountRemoval})
 * and this deletion's row. Nothing writes for the owner after the key is gone: a pass that finds no key left goes
 * straight to that last transaction. {@link #previewAccount} counts what goes for the dialog, as {@link AccountCounts}.
 */
@Service
public class SystemDeletion {

    /** The parts a handler counts ({@link SystemDeletionHandler#part}). */
    public static final String CONVERSATIONS = "conversations";
    public static final String MATERIALS = "materials";
    /** Story 5.1: the artifacts of the campaigns going ({@code artifacts.service.ArtifactsDeletion}). */
    public static final String ARTIFACTS = "artifacts";
    /**
     * Story 8.7: the kind of the one job an account's deletion runs after every other job of the owner was cancelled and
     * removed: the removal of all the owner's index points ({@code materials} sends it, {@code jobs} spares it).
     */
    public static final String ACCOUNT_INDEX_REMOVAL = "index.owner_removal";
    static final int BATCH = 50;
    /** Story 8.7: how long an account's deletion waits before it looks again at what it waits for. */
    static final Duration ACCOUNT_WAIT = Duration.ofMinutes(1);
    private static final int PAGE = 500;
    private static final Logger log = LoggerFactory.getLogger(SystemDeletion.class);

    private final LibraryStore store;
    private final DeletionStore deletions;
    private final ObjectProvider<SystemDeletionHandler> handlers;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final ObjectProvider<SystemDeletionSweepSchedule> schedule;
    private final Clock clock;
    /** Story 8.7: the parts an account's deletion removes after its handlers. */
    private final AccountParts account;
    /** The deletions whose pass runs here now, each with its owner. */
    private final Map<UUID, UUID> running = new ConcurrentHashMap<>();

    @SuppressWarnings("java:S107") // the collaborators of one process, each used by it
    SystemDeletion(LibraryStore store, DeletionStore deletions, ObjectProvider<SystemDeletionHandler> handlers,
                   ObjectProvider<PlatformTransactionManager> transactions,
                   ObjectProvider<SystemDeletionSweepSchedule> schedule, ObjectProvider<Clock> clock,
                   LibraryOwnerRows ownerRows, FileStore files, Vault vault, ObjectProvider<AccountRemoval> removal) {
        this.store = store;
        this.deletions = deletions;
        this.handlers = handlers;
        this.transactions = transactions;
        this.schedule = schedule;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        this.account = new AccountParts(ownerRows, files, vault, removal);
    }

    /** What an account's deletion removes itself, after its handlers (Story 8.7). */
    private record AccountParts(LibraryOwnerRows ownerRows, FileStore files, Vault vault,
                                ObjectProvider<AccountRemoval> removal) {
    }

    /**
     * What goes with an account (Story 8.7), as its confirmation dialog names it: the owner's live systems, their
     * campaigns (archived ones included), the materials that show, the campaigns' live artifacts and conversations, and
     * every stored roll.
     */
    public record AccountCounts(long systems, long campaigns, long materials, long artifacts, long conversations,
                                long rolls) {
    }

    /** What goes with a system, as the confirmation dialog names it; from Story 5.1 its campaigns' artifacts too. */
    public record Counts(long campaigns, long conversations, long materials, long artifacts) {

        /** What goes with a system that holds no artifact. */
        public Counts(long campaigns, long conversations, long materials) {
            this(campaigns, conversations, materials, 0);
        }
    }

    /**
     * What goes with a campaign, as the confirmation dialog names it (Story 3.2 part B); from Story 5.1 its artifacts
     * too.
     */
    public record CampaignCounts(long conversations, long materials, long artifacts) {

        /** What goes with a campaign that holds no artifact. */
        public CampaignCounts(long conversations, long materials) {
            this(conversations, materials, 0);
        }
    }

    /** What goes with the owner's system {@code systemId}; empty for an unknown system, another owner's or a deleting one. */
    public Optional<Counts> preview(UUID systemId) {
        return reading(() -> store.findSystem(systemId).map(system -> {
            SystemDeletionHandler.Going going = new SystemDeletionHandler.Going(system.id(),
                    store.campaignIdsOf(system.id()));
            Map<String, Long> parts = new HashMap<>();
            for (SystemDeletionHandler handler : handlers()) {
                parts.merge(handler.part(), handler.count(going), Long::sum);
            }
            return new Counts(going.campaignIds().size(), parts.getOrDefault(CONVERSATIONS, 0L),
                    parts.getOrDefault(MATERIALS, 0L), parts.getOrDefault(ARTIFACTS, 0L));
        }));
    }

    /** What goes with the bound owner's account (Story 8.7), counted by the handlers and {@code library} itself. */
    public AccountCounts previewAccount() {
        UUID owner = OwnerContext.require();
        return reading(() -> {
            List<UUID> campaigns = liveCampaigns();
            SystemDeletionHandler.Going going = SystemDeletionHandler.Going.ofAccount(owner, campaigns);
            Map<String, Long> parts = new HashMap<>();
            for (SystemDeletionHandler handler : handlers()) {
                parts.merge(handler.part(), handler.count(going), Long::sum);
            }
            return new AccountCounts(store.systemCount(), campaigns.size(), parts.getOrDefault(MATERIALS, 0L),
                    parts.getOrDefault(ARTIFACTS, 0L), parts.getOrDefault(CONVERSATIONS, 0L), rollCount());
        });
    }

    /** The ids of the owner's live campaigns, archived ones included, of every live system. */
    private List<UUID> liveCampaigns() {
        List<UUID> campaigns = new ArrayList<>();
        UUID before = null;
        while (true) {
            List<SystemRow> systems = store.systems(before, PAGE);
            for (SystemRow system : systems) {
                campaigns.addAll(store.campaignIdsOf(system.id()));
            }
            if (systems.size() < PAGE) {
                return campaigns;
            }
            before = systems.getLast().id();
        }
    }

    /** How many rolls the owner stored, in every Shield. */
    private long rollCount() {
        long rolls = 0;
        UUID after = null;
        while (true) {
            List<RollRow> page = store.ownerRolls(after, PAGE);
            rolls += page.size();
            if (page.size() < PAGE) {
                return rolls;
            }
            after = page.getLast().id();
        }
    }

    /**
     * Starts the deletion of the bound owner's account (Story 8.7), as the class says, in the caller's transaction,
     * which must exist ({@code accounts} has made the account {@code deleting} in it). False (nothing changes) when the
     * owner's account deletion is pending already. A done one (an account deleted again after a restore) is reopened.
     */
    public boolean deleteAccount() {
        UUID owner = OwnerContext.require();
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("library.transaction_required");
        }
        Instant now = now();
        Optional<DeletionRow> found = deletions.findTarget(owner, DeletionRow.ACCOUNT, owner);
        if (found.isPresent() && found.get().doneAt() == null) {
            return false;
        }
        DeletionRow recorded;
        if (found.isPresent()) {
            deletions.reopen(owner, found.get().id(), now);
            recorded = found.get();
        } else {
            recorded = new DeletionRow(Ids.newId(), owner, DeletionRow.ACCOUNT, owner, now, now, null);
            deletions.insert(recorded);
        }
        int ended = deletions.endPending(owner, recorded.id(), now);
        Instant notBefore = prepare(SystemDeletionHandler.Going.ofAccount(owner, List.of()), now);
        if (notBefore.isAfter(now)) {
            deletions.postpone(owner, recorded.id(), notBefore);
        }
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("deletionId", recorded.id())
                .addKeyValue("reopened", found.isPresent()).addKeyValue("ended", ended)
                .addKeyValue("notBefore", notBefore).log("library.account_deleting");
        later(owner, recorded.id(), notBefore);
        return true;
    }

    /**
     * What goes with the owner's campaign {@code campaignId} (Story 3.2 part B); empty for an unknown campaign, another
     * owner's, a deleting one or one of a deleting system.
     */
    public Optional<CampaignCounts> previewCampaign(UUID campaignId) {
        return reading(() -> store.findCampaign(campaignId).map(campaign -> {
            SystemDeletionHandler.Going going = new SystemDeletionHandler.Going(null, List.of(campaign.id()));
            Map<String, Long> parts = new HashMap<>();
            for (SystemDeletionHandler handler : handlers()) {
                parts.merge(handler.part(), handler.count(going), Long::sum);
            }
            return new CampaignCounts(parts.getOrDefault(CONVERSATIONS, 0L), parts.getOrDefault(MATERIALS, 0L),
                    parts.getOrDefault(ARTIFACTS, 0L));
        }));
    }

    /**
     * How many notes go with the owner's Shield {@code shieldId} (Story 6.2 part B), counted by the handlers (the
     * {@value #ARTIFACTS} part): its live notes. {@link Shields} has found the Shield live; in the caller's transaction
     * when there is one.
     */
    public long previewShield(UUID shieldId) {
        return reading(() -> {
            SystemDeletionHandler.Going going = SystemDeletionHandler.Going.ofShield(shieldId);
            long notes = 0;
            for (SystemDeletionHandler handler : handlers()) {
                if (ARTIFACTS.equals(handler.part())) {
                    notes += handler.count(going);
                }
            }
            return notes;
        });
    }

    /**
     * Starts the deletion of the owner's campaign {@code campaignId} (Story 3.2 part B), as the class says: archived,
     * current or last, it goes; the current campaign then falls back by itself. False (nothing changes) for an unknown
     * campaign, another owner's, one already deleting or one of a deleting system. From Story 10.4 a sample campaign's
     * delete is its stand-in system's ({@link #delete}): only the owner's conversations and that system go.
     */
    public boolean deleteCampaign(UUID campaignId) {
        UUID owner = OwnerContext.require();
        // Story 10.4: a sample campaign goes with its stand-in system, which holds nothing else of the owner's.
        Optional<UUID> sampleSystem = reading(() -> store.findCampaign(campaignId).filter(CampaignRow::sample)
                .map(CampaignRow::systemId));
        if (sampleSystem.isPresent()) {
            return delete(sampleSystem.get());
        }
        Instant now = now();
        Optional<DeletionRow> started = writing(() -> {
            if (!store.markCampaignDeleting(campaignId, now)) {
                return Optional.<DeletionRow>empty();
            }
            DeletionRow row = new DeletionRow(Ids.newId(), owner, DeletionRow.CAMPAIGN, campaignId,
                    prepare(goingOfCampaign(campaignId), now), now, null);
            deletions.insert(row);
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                    .addKeyValue("deletionId", row.id()).addKeyValue("notBefore", row.notBefore())
                    .log("library.campaign_deleting");
            return Optional.of(row);
        });
        started.ifPresent(row -> later(row.ownerId(), row.id(), row.notBefore()));
        return started.isPresent();
    }

    /**
     * Starts the deletion of the owner's system {@code systemId}, as the class says; false (nothing changes) for an
     * unknown system, another owner's or one already deleting.
     */
    public boolean delete(UUID systemId) {
        UUID owner = OwnerContext.require();
        Instant now = now();
        Optional<DeletionRow> started = writing(() -> {
            if (!store.markDeleting(systemId, now)) {
                return Optional.<DeletionRow>empty();
            }
            SystemDeletionHandler.Going going = new SystemDeletionHandler.Going(systemId,
                    store.campaignIdsOfDeleting(systemId));
            DeletionRow row = new DeletionRow(Ids.newId(), owner, DeletionRow.SYSTEM, systemId, prepare(going, now), now,
                    null);
            deletions.insert(row);
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("systemId", systemId)
                    .addKeyValue("deletionId", row.id()).addKeyValue("campaigns", going.campaignIds().size())
                    .addKeyValue("notBefore", row.notBefore()).log("library.system_deleting");
            return Optional.of(row);
        });
        started.ifPresent(row -> later(row.ownerId(), row.id(), row.notBefore()));
        return started.isPresent();
    }

    /**
     * Records the deletion of the owner's material {@code materialId} (Story 3.4 part B), as the class says; the
     * {@code materials} module has found it the owner's and deletable. Answers whether it was recorded now: false when
     * its deletion was recorded already (nothing changes then).
     */
    public boolean deleteMaterial(UUID materialId) {
        return recordDeletion(DeletionRow.MATERIAL, materialId, SystemDeletionHandler.Going.ofMaterial(materialId));
    }

    /**
     * Records the removal of the owner's version {@code versionId} of a material (Story 3.4 part B), as the class says;
     * the {@code materials} module has found it the owner's and superseded. Answers whether it was recorded now: false
     * when its removal was recorded already (nothing changes then).
     */
    public boolean removeVersion(UUID versionId) {
        return recordDeletion(DeletionRow.VERSION, versionId, SystemDeletionHandler.Going.ofVersion(versionId));
    }

    /**
     * Records the deletion of the owner's conversation {@code conversationId} (Story 3.10 part B), as the class says;
     * the {@code conversations} module has found it the owner's and {@code ready}. Answers whether it was recorded now:
     * false when its deletion was recorded already (nothing changes then).
     */
    public boolean deleteConversation(UUID conversationId) {
        return recordDeletion(DeletionRow.CONVERSATION, conversationId,
                SystemDeletionHandler.Going.ofConversation(conversationId));
    }

    /**
     * Records the deletion of the owner's artifact {@code artifactId} (Story 5.2 part B), as the class says, in the
     * caller's transaction when there is one: the {@code artifacts} module has found it the owner's and live, and
     * marked it deleting. Answers whether it was recorded now: false when its deletion was recorded already (nothing
     * changes then).
     */
    public boolean deleteArtifact(UUID artifactId) {
        return recordDeletion(DeletionRow.ARTIFACT, artifactId, SystemDeletionHandler.Going.ofArtifact(artifactId));
    }

    /**
     * Records the deletion of the owner's Shield {@code shieldId} (Story 6.2 part B), as the class says, in the caller's
     * transaction, which holds its campaign's lock: {@link Shields} has found it live and not the campaign's last, and
     * marked it deleting. The handlers' prepare marks its live notes deleting in that same transaction. Answers whether
     * it was recorded now: false when its deletion was recorded already (nothing changes then).
     */
    public boolean deleteShield(UUID shieldId) {
        return recordDeletion(DeletionRow.SHIELD, shieldId, SystemDeletionHandler.Going.ofShield(shieldId));
    }

    /**
     * Whether the deletion of the owner's material {@code materialId} is recorded, pending or done (Story 3.4 part B:
     * from then on its count and its versions are not found).
     */
    public boolean materialDeletionRecorded(UUID materialId) {
        UUID owner = OwnerContext.require();
        return deletions.findTarget(owner, DeletionRow.MATERIAL, materialId).isPresent();
    }

    /**
     * Which of these ids name an artifact of the owner whose deletion is recorded, pending or done (Story 5.2 part B:
     * an answer still running leaves such an artifact out instead of failing, also once its rows are gone).
     */
    public Set<UUID> artifactDeletionsRecorded(Collection<UUID> artifactIds) {
        UUID owner = OwnerContext.require();
        Set<UUID> recorded = new HashSet<>();
        for (UUID id : Set.copyOf(artifactIds)) {
            if (deletions.findTarget(owner, DeletionRow.ARTIFACT, id).isPresent()) {
                recorded.add(id);
            }
        }
        return Set.copyOf(recorded);
    }

    /**
     * Whether the removal of the owner's version {@code versionId} is recorded, pending or done (Story 3.4 part B: a
     * second removal of it is answered as the first).
     */
    public boolean versionRemovalRecorded(UUID versionId) {
        UUID owner = OwnerContext.require();
        return deletions.findTarget(owner, DeletionRow.VERSION, versionId).isPresent();
    }

    /**
     * One transaction: the deletion row of {@code kind} unless the owner has one for this target already, then every
     * handler's prepare, and {@code not_before} moved to the latest claim lapse; after the commit, the one-shot pass.
     */
    private boolean recordDeletion(String kind, UUID targetId, SystemDeletionHandler.Going going) {
        UUID owner = OwnerContext.require();
        Instant now = now();
        Optional<DeletionRow> started = writing(() -> {
            DeletionRow recorded = new DeletionRow(Ids.newId(), owner, kind, targetId, now, now, null);
            if (!deletions.insertIfAbsent(recorded)) {
                return Optional.<DeletionRow>empty();
            }
            Instant notBefore = prepare(going, now);
            if (notBefore.isAfter(now)) {
                deletions.postpone(owner, recorded.id(), notBefore);
            }
            DeletionRow row = new DeletionRow(recorded.id(), owner, kind, targetId, notBefore, now, null);
            going.about(log.atInfo().addKeyValue("ownerId", owner)).addKeyValue("deletionId", row.id())
                    .addKeyValue("notBefore", row.notBefore()).log("library." + kind + "_deleting");
            return Optional.of(row);
        });
        started.ifPresent(row -> later(row.ownerId(), row.id(), row.notBefore()));
        return started.isPresent();
    }

    /** One sweep: a pass of every deletion that is due, as its owner. Answers how many it finished. Never throws. */
    public int sweep() {
        int finished = 0;
        try {
            for (DeletionRow row : deletions.due(now(), BATCH)) {
                finished += run(row.ownerId(), row.id()) ? 1 : 0;
            }
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("errorType", failure.getClass().getName()).log("library.deletion_sweep_failed");
        }
        return finished;
    }

    /**
     * One pass of the owner's deletion {@code deletionId}, as that owner: whether it finished now. Never throws: a
     * failure is logged by its type and left for the next pass.
     */
    public boolean run(UUID ownerId, UUID deletionId) {
        if (running.putIfAbsent(deletionId, ownerId) != null) {
            return false;
        }
        try {
            return OwnerContext.callAs(ownerId, () -> pass(deletionId));
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("ownerId", ownerId).addKeyValue("deletionId", deletionId)
                    .addKeyValue("errorType", failure.getClass().getName()).log("library.deletion_deferred");
            return false;
        } finally {
            running.remove(deletionId);
        }
    }

    /** Where a pass stands after it prepared again. */
    private record Prepared(SystemDeletionHandler.Going going, Instant postponedTo, boolean gone) {
    }

    private boolean pass(UUID deletionId) {
        UUID owner = OwnerContext.require();
        Optional<DeletionRow> pending = deletions.find(owner, deletionId).filter(row -> row.doneAt() == null);
        if (pending.isEmpty() || now().isBefore(pending.get().notBefore())) {
            return false;
        }
        DeletionRow row = pending.get();
        if (DeletionRow.ACCOUNT.equals(row.kind())) {
            return accountPass(owner, row);
        }
        Prepared prepared = writing(() -> {
            Instant now = now();
            if (!targetDeleting(row)) {
                // Nothing of the target is left (it goes with the record's end, in one transaction, or, for a
                // campaign, with its system's deletion): end the record.
                deletions.done(owner, row.id(), now);
                return new Prepared(null, null, true);
            }
            SystemDeletionHandler.Going going = goingOf(row);
            Instant notBefore = prepare(going, now);
            if (notBefore.isAfter(now)) {
                deletions.postpone(owner, row.id(), notBefore);
                return new Prepared(going, notBefore, false);
            }
            return new Prepared(going, null, false);
        });
        if (prepared.gone()) {
            return true;
        }
        if (prepared.postponedTo() != null) {
            log.atInfo().addKeyValue("deletionId", row.id()).addKeyValue("notBefore", prepared.postponedTo())
                    .log("library.deletion_postponed");
            later(owner, row.id(), prepared.postponedTo());
            return false;
        }
        for (SystemDeletionHandler handler : handlers()) {
            handler.remove(prepared.going());
        }
        if (prepared.going().ofOneItem()) {
            // A material, a version, a conversation or an artifact: nothing of library's own goes; the handlers'
            // removal ended, so the record does.
            writing(() -> deletions.done(owner, row.id(), now()));
            prepared.going().about(log.atInfo().addKeyValue("ownerId", owner)).addKeyValue("deletionId", row.id())
                    .log("library." + row.kind() + "_deleted");
            return true;
        }
        if (prepared.going().ofOneShield()) {
            endShield(owner, row);
            return true;
        }
        if (DeletionRow.CAMPAIGN.equals(row.kind())) {
            endCampaign(owner, row);
            return true;
        }
        writing(() -> {
            // Story 6.1: the campaigns' Shields first, which the campaign rows' key would otherwise refuse.
            store.deleteShieldsOf(store.campaignIdsOfDeleting(row.targetId()));
            if (!store.deleteDeleting(row.targetId())) {
                throw new IllegalStateException("library.deleting_system_missing");
            }
            deletions.done(owner, row.id(), now());
            return null;
        });
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("systemId", row.targetId())
                .addKeyValue("deletionId", row.id()).addKeyValue("campaigns", prepared.going().campaignIds().size())
                .log("library.system_deleted");
        return true;
    }

    /**
     * One pass of the owner's account deletion (Story 8.7), as the class says: whether it finished now. A failure
     * (thrown) leaves it for the next pass.
     */
    private boolean accountPass(UUID owner, DeletionRow row) {
        if (!account.vault().hasDataKey(owner)) {
            // The key went last but one: everything before it is done, and nothing may write for the owner any more.
            endAccount(owner, row);
            return true;
        }
        boolean busy = running.entrySet().stream()
                .anyMatch(other -> other.getValue().equals(owner) && !other.getKey().equals(row.id()));
        if (busy) {
            // Another deletion of the owner is still in its pass here: it ends before this one removes anything.
            return waitFor(owner, row, now().plus(ACCOUNT_WAIT), "deletion_running");
        }
        SystemDeletionHandler.Going going = SystemDeletionHandler.Going.ofAccount(owner, List.of());
        Instant notBefore = writing(() -> {
            Instant now = now();
            deletions.endPending(owner, row.id(), now);
            return prepare(going, now);
        });
        if (notBefore.isAfter(now())) {
            return waitFor(owner, row, notBefore, "claims");
        }
        for (SystemDeletionHandler handler : handlers()) {
            handler.remove(going);
        }
        Instant unfinished = null;
        for (SystemDeletionHandler handler : handlers()) {
            Optional<Instant> again = handler.finish(going);
            if (again.isPresent() && (unfinished == null || again.get().isAfter(unfinished))) {
                unfinished = again.get();
            }
        }
        if (unfinished != null) {
            return waitFor(owner, row, unfinished.truncatedTo(ChronoUnit.MICROS), "finish");
        }
        Integer removed = writing(() -> account.ownerRows().deleteAll(owner, row.id()));
        account.files().deleteOwner(owner);
        account.vault().destroyDataKeys(owner);
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("deletionId", row.id())
                .addKeyValue("libraryRows", removed).log("library.account_data_removed");
        endAccount(owner, row);
        return true;
    }

    /** The account's deletion waits until {@code until} (its record moves, and a one-shot pass looks again then). */
    private boolean waitFor(UUID owner, DeletionRow row, Instant until, String reason) {
        writing(() -> deletions.postpone(owner, row.id(), until));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("deletionId", row.id())
                .addKeyValue("notBefore", until).addKeyValue("reason", reason).log("library.deletion_postponed");
        later(owner, row.id(), until);
        return false;
    }

    /** The end of an account's deletion: its account row and this deletion's row go, in one transaction. */
    private void endAccount(UUID owner, DeletionRow row) {
        writing(() -> {
            AccountRemoval removal = account.removal().getIfAvailable();
            if (removal != null) {
                removal.removeAccount(owner);
            }
            deletions.delete(owner, row.id());
            return null;
        });
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("deletionId", row.id()).log("library.account_deleted");
    }

    /**
     * Whether the deletion's target is still there, deleting: its system, or (kind {@code campaign}) its campaign, or
     * (kind {@code shield}, Story 6.2 part B) its Shield. A material or a version (Story 3.4 part B), a conversation
     * (Story 3.10 part B) or an artifact (Story 5.2 part B) is not library's to find: the handlers find what is left of
     * it, and nothing when it is gone.
     */
    private boolean targetDeleting(DeletionRow row) {
        return switch (row.kind()) {
            case DeletionRow.CAMPAIGN -> store.campaignDeleting(row.targetId());
            case DeletionRow.SHIELD -> store.shieldDeleting(row.targetId());
            case DeletionRow.MATERIAL, DeletionRow.VERSION, DeletionRow.CONVERSATION, DeletionRow.ARTIFACT -> true;
            default -> store.deleting(row.targetId());
        };
    }

    /**
     * What goes, collected again: the system and all its campaigns, or (kind {@code campaign}) the campaign alone, or
     * (kinds {@code material}, {@code version}, {@code conversation}, {@code artifact} and {@code shield}) that one id.
     */
    private SystemDeletionHandler.Going goingOf(DeletionRow row) {
        return switch (row.kind()) {
            case DeletionRow.CAMPAIGN -> goingOfCampaign(row.targetId());
            case DeletionRow.MATERIAL -> SystemDeletionHandler.Going.ofMaterial(row.targetId());
            case DeletionRow.VERSION -> SystemDeletionHandler.Going.ofVersion(row.targetId());
            case DeletionRow.CONVERSATION -> SystemDeletionHandler.Going.ofConversation(row.targetId());
            case DeletionRow.ARTIFACT -> SystemDeletionHandler.Going.ofArtifact(row.targetId());
            case DeletionRow.SHIELD -> SystemDeletionHandler.Going.ofShield(row.targetId());
            default -> new SystemDeletionHandler.Going(row.targetId(), store.campaignIdsOfDeleting(row.targetId()));
        };
    }

    /**
     * The end of a campaign's deletion, once its handlers removed their parts: its Shields (Story 6.1) and the campaign
     * row go and the record is done, in one transaction. A system's deletion that took the campaign meanwhile removed the row already; the record
     * ends all the same, logged {@code removed=false}.
     */
    private void endCampaign(UUID owner, DeletionRow row) {
        boolean removed = Boolean.TRUE.equals(writing(() -> {
            // Story 6.1: its Shields first, which the campaign row's key would otherwise refuse.
            if (store.campaignDeleting(row.targetId())) {
                store.deleteShieldsOf(List.of(row.targetId()));
            }
            boolean deleted = store.deleteDeletingCampaign(row.targetId());
            deletions.done(owner, row.id(), now());
            return deleted;
        }));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", row.targetId())
                .addKeyValue("deletionId", row.id()).addKeyValue("removed", removed).log("library.campaign_deleted");
    }

    /**
     * The end of a Shield's deletion (Story 6.2 part B), once the handlers removed its notes: its row goes and the record
     * is done, in one transaction. A campaign's or a system's deletion that took the Shield meanwhile removed the row
     * already; the record ends all the same, logged {@code removed=false}.
     */
    private void endShield(UUID owner, DeletionRow row) {
        boolean removed = Boolean.TRUE.equals(writing(() -> {
            boolean deleted = store.deleteDeletingShield(row.targetId());
            deletions.done(owner, row.id(), now());
            return deleted;
        }));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("shieldId", row.targetId())
                .addKeyValue("deletionId", row.id()).addKeyValue("removed", removed).log("library.shield_deleted");
    }

    /** What goes with a campaign: the campaign alone, with no system part. */
    private static SystemDeletionHandler.Going goingOfCampaign(UUID campaignId) {
        return new SystemDeletionHandler.Going(null, List.of(campaignId));
    }

    /** Each handler prepares, in the caller's transaction: the latest claim lapse of what they cancelled, or now. */
    private Instant prepare(SystemDeletionHandler.Going going, Instant now) {
        Instant notBefore = now;
        for (SystemDeletionHandler handler : handlers()) {
            Optional<Instant> lapse = handler.prepare(going);
            if (lapse.isPresent() && lapse.get().isAfter(notBefore)) {
                notBefore = lapse.get().truncatedTo(ChronoUnit.MICROS);
            }
        }
        return notBefore;
    }

    /**
     * The one-shot pass at {@code at}, when a scheduler runs here; otherwise the sweep finds it. Inside a caller's
     * transaction (Story 5.2 part B: an artifact's deletion is recorded in the GM's), it is scheduled once that
     * transaction commits, so the pass finds the record; never after a rollback.
     */
    private void later(UUID ownerId, UUID deletionId, Instant at) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    schedule(ownerId, deletionId, at);
                }
            });
            return;
        }
        schedule(ownerId, deletionId, at);
    }

    private void schedule(UUID ownerId, UUID deletionId, Instant at) {
        try {
            SystemDeletionSweepSchedule later = schedule.getIfAvailable();
            if (later != null) {
                later.once(() -> run(ownerId, deletionId), at);
            }
        } catch (RuntimeException failure) {
            // Never the GM's failure: the sweep runs every deletion that is due.
            log.atWarn().addKeyValue("deletionId", deletionId).addKeyValue("errorType", failure.getClass().getName())
                    .log("library.deletion_not_scheduled");
        }
    }

    private List<SystemDeletionHandler> handlers() {
        return handlers.orderedStream().toList();
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** One read-only transaction for the reads of one answer, so they come from one session. */
    private <T> T reading(Supplier<T> read) {
        OwnerContext.require();
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setReadOnly(true);
        return template.execute(status -> read.get());
    }

    /** One transaction for a write and its checks: a problem thrown inside rolls everything back. */
    private <T> T writing(Supplier<T> write) {
        OwnerContext.require();
        return new TransactionTemplate(transactions.getObject()).execute(status -> write.get());
    }
}
