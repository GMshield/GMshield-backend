package io.github.gmshield.library.data;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import jakarta.persistence.OptimisticLockException;
import jakarta.persistence.TypedQuery;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.hibernate.StaleStateException;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.stereotype.Repository;

/**
 * The library tables through JPA. Every read is JPQL, which Hibernate filters by the owner of the work
 * ({@code @TenantId}); a read by id is JPQL too, never {@code find}. The entity manager is looked up on first
 * use, so the unit tests, which start without a database, can still create the application.
 *
 * <p>Story 3.1: a write that the key on {@code (owner_id, name_fingerprint)} refuses, or an update of a row whose
 * version moved, is a {@link LibraryConflict}, never the database's message; from Story 3.2 the campaign's key on
 * {@code (owner_id, system_id, name_fingerprint)} as well. Part B: every read takes ready systems, and
 * the campaigns of ready systems, only; the deletion's methods alone reach a deleting one. Story 3.2 part B: likewise
 * every read takes ready campaigns only; a deleting campaign is reached by its deletion's methods, and by a system's
 * deletion, which takes all the system's campaigns.
 *
 * <p>Story 6.1: a campaign's Shields ({@code shield}, V53), read by campaign and id, oldest first; a write that the key on
 * {@code (campaign_id, name_fingerprint)} or the one unnamed Shield's partial index refuses is a {@link LibraryConflict}.
 * Part B: a Shield's deletion first locks its campaign's row ({@code PESSIMISTIC_WRITE}), so two deletions cannot both
 * count two Shields and leave none.
 *
 * <p>Story 6.2 part B: every Shield read and count takes live Shields only ({@code deleting_at} null, V55); a deleting
 * Shield is reached by its deletion's methods and by the campaigns' deletions ({@link #deleteShieldsOf}).
 *
 * <p>Story 6.4: a Shield's stored rolls ({@code roll}, V56), read by Shield newest first and by key. A roll's insert is
 * the one native statement here ({@code on conflict do nothing} on the owner's key, as
 * {@code JdbcDeletionStore.insertIfAbsent}), so a concurrent repeat of a key waits for the other insert and then finds
 * its row instead of failing the transaction; it names the owner of the row, which the service set from the owner of the
 * work. Every roll read is JPQL. The Shields' deletions remove their rolls first, which {@code roll_shield_fkey} needs.
 */
@Repository
class JpaLibraryStore implements LibraryStore {

    /** The unique key on a system's name fingerprint within its owner (V4). */
    static final String NAME_KEY = "system_owner_name_fingerprint_key";
    /** Story 3.1 part B: only a ready system, and only the campaigns of one, are read. */
    private static final String READY = SystemEntity.READY;
    private static final String OF_READY_SYSTEM = " exists (select r.id from LibrarySystem r where r.id = c.systemId"
            + " and r.state = 'ready')";
    /** Story 3.2 part B: only a ready campaign of a ready system is read; the deletion's methods alone reach the others. */
    private static final String READY_CAMPAIGN = " c.state = 'ready' and" + OF_READY_SYSTEM;
    private static final String SYSTEMS = "select s from LibrarySystem s where s.state = 'ready' order by s.id desc";
    private static final String SYSTEMS_BEFORE = "select s from LibrarySystem s where s.state = 'ready' and s.id < :before"
            + " order by s.id desc";
    /** The unique key on a campaign's name fingerprint within its owner and system (V23, Story 3.2). */
    static final String CAMPAIGN_NAME_KEY = "campaign_owner_system_name_fingerprint_key";
    /** Story 3.2: a list page's cursor when there is none, above every id. */
    private static final UUID TOP = new UUID(-1L, -1L);
    private static final String CAMPAIGNS = "select c from LibraryCampaign c where c.archivedAt is null"
            + " and c.id < :before and" + READY_CAMPAIGN + " order by c.id desc";
    private static final String ARCHIVED_CAMPAIGNS = "select c from LibraryCampaign c where c.archivedAt is not null"
            + " and c.id < :before and" + READY_CAMPAIGN + " order by c.id desc";
    private static final String CAMPAIGNS_OF = "select c from LibraryCampaign c where c.systemId = :system"
            + " and c.archivedAt is null and c.id < :before and" + READY_CAMPAIGN + " order by c.id desc";
    private static final String ARCHIVED_CAMPAIGNS_OF = "select c from LibraryCampaign c where c.systemId = :system"
            + " and c.archivedAt is not null and c.id < :before and" + READY_CAMPAIGN + " order by c.id desc";
    /** The totals of the lists above: the same rows, counted. Constant texts, one per list. */
    private static final String SYSTEM_COUNT = "select count(s) from LibrarySystem s where s.state = 'ready'";
    private static final String CAMPAIGN_COUNT = "select count(c) from LibraryCampaign c where c.archivedAt is null and"
            + READY_CAMPAIGN;
    private static final String ARCHIVED_CAMPAIGN_COUNT = "select count(c) from LibraryCampaign c"
            + " where c.archivedAt is not null and" + READY_CAMPAIGN;
    private static final String CAMPAIGN_COUNT_OF = "select count(c) from LibraryCampaign c where c.systemId = :system"
            + " and c.archivedAt is null and" + READY_CAMPAIGN;
    private static final String ARCHIVED_CAMPAIGN_COUNT_OF = "select count(c) from LibraryCampaign c"
            + " where c.systemId = :system and c.archivedAt is not null and" + READY_CAMPAIGN;
    private static final String CAMPAIGN_IDS_OF = "select c.id from LibraryCampaign c where c.systemId = :system and"
            + READY_CAMPAIGN + " order by c.id desc";
    private static final String CAMPAIGN_BY_ID = "select c from LibraryCampaign c where c.id = :id and" + READY_CAMPAIGN;
    /** Story 3.3: the places of a page of materials, in one read. */
    private static final String CAMPAIGNS_BY_IDS = "select c from LibraryCampaign c where c.id in :ids and"
            + READY_CAMPAIGN;
    /** Story 3.2: the ready, not archived campaign chosen last, else the oldest. */
    private static final String CURRENT_CAMPAIGN = "select c from LibraryCampaign c where c.archivedAt is null and"
            + READY_CAMPAIGN + " order by c.chosenAt desc nulls last, c.createdAt, c.id";
    private static final String CAMPAIGN_NAME_TAKEN = "select c.id from LibraryCampaign c where c.systemId = :system"
            + " and c.nameFingerprint = :fingerprint and c.id <> :except";
    private static final String WITHOUT_FINGERPRINT = "select c from LibraryCampaign c where c.nameFingerprint is null"
            + " and" + READY_CAMPAIGN + " order by c.id";
    private static final String WITHOUT_FINGERPRINT_OF = "select c from LibraryCampaign c where c.systemId = :system"
            + " and c.nameFingerprint is null and" + READY_CAMPAIGN + " order by c.id";

    /** Story 6.1: the unique key on a Shield's name fingerprint within its campaign, and the one unnamed Shield (V53). */
    static final String SHIELD_NAME_KEY = "shield_campaign_name_fingerprint_key";
    static final String UNNAMED_SHIELD_KEY = "shield_campaign_unnamed_key";
    /** Story 6.2 part B: only a live Shield is read and counted; the deletion's methods alone reach a deleting one. */
    private static final String LIVE_SHIELD = " and s.deletingAt is null";
    private static final String SHIELD_BY_ID = "select s from LibraryShield s where s.id = :id and s.campaignId = :campaign"
            + LIVE_SHIELD;
    private static final String SHIELDS = "select s from LibraryShield s where s.campaignId = :campaign" + LIVE_SHIELD
            + " order by s.id";
    private static final String SHIELDS_AFTER = "select s from LibraryShield s where s.campaignId = :campaign"
            + " and s.id > :after" + LIVE_SHIELD + " order by s.id";
    private static final String SHIELD_COUNT = "select count(s) from LibraryShield s where s.campaignId = :campaign"
            + LIVE_SHIELD;
    private static final String SHIELD_NAME_TAKEN = "select s.id from LibraryShield s where s.campaignId = :campaign"
            + " and s.nameFingerprint = :fingerprint and s.id <> :except";
    /** Every Shield of the campaigns, deleting ones too (a campaign's or a system's deletion). */
    private static final String SHIELDS_OF = "select s from LibraryShield s where s.campaignId in :campaigns";
    private static final String DELETING_SHIELD = "select s from LibraryShield s where s.id = :id"
            + " and s.deletingAt is not null";

    /** Story 6.4: a roll is stored once per owner and key (V56's roll_owner_key_key); a held key writes nothing. */
    private static final String INSERT_ROLL = "insert into roll (id, owner_id, shield_id, roll_key, content, rolled_at,"
            + " created_at) values (:id, :owner, :shield, :rollKey, :content, :rolledAt, :createdAt)"
            + " on conflict (owner_id, roll_key) do nothing";
    private static final String ROLL_BY_KEY = "select r from LibraryRoll r where r.rollKey = :rollKey";
    private static final String ROLLS = "select r from LibraryRoll r where r.shieldId = :shield"
            + " order by r.rolledAt desc, r.id desc";
    private static final String ROLLS_BEFORE = "select r from LibraryRoll r where r.shieldId = :shield"
            + " and (r.rolledAt < :at or (r.rolledAt = :at and r.id < :before)) order by r.rolledAt desc, r.id desc";
    private static final String ROLL_TIME = "select r.rolledAt from LibraryRoll r where r.id = :id"
            + " and r.shieldId = :shield";
    private static final String ROLL_COUNT = "select count(r) from LibraryRoll r where r.shieldId = :shield";
    private static final String ROLLS_OF = "select r from LibraryRoll r where r.shieldId in :shields";
    private static final String OWNER_ROLLS = "select r from LibraryRoll r order by r.id";
    private static final String OWNER_ROLLS_AFTER = "select r from LibraryRoll r where r.id > :after order by r.id";

    private final ObjectProvider<EntityManagerFactory> factory;
    private volatile EntityManager shared;

    JpaLibraryStore(ObjectProvider<EntityManagerFactory> factory) {
        this.factory = factory;
    }

    @Override
    public void insertSystem(SystemRow row) {
        EntityManager em = em();
        em.persist(new SystemEntity(row));
        flushChecked(em);
    }

    @Override
    public Optional<SystemRow> updateSystem(SystemChange change) {
        Optional<SystemEntity> found = system(change.id());
        if (found.isEmpty()) {
            return Optional.empty();
        }
        SystemEntity entity = found.get();
        if (entity.version() != change.version()) {
            throw new LibraryConflict(LibraryConflict.Reason.STALE_VERSION);
        }
        entity.change(change);
        flushChecked(em());
        return Optional.of(entity.row());
    }

    @Override
    public boolean systemNameTaken(byte[] nameFingerprint, UUID except) {
        return !em().createQuery("select s.id from LibrarySystem s where s.nameFingerprint = :fingerprint"
                        + " and s.id <> :except", UUID.class)
                .setParameter("fingerprint", nameFingerprint).setParameter("except", except)
                .setMaxResults(1).getResultList().isEmpty();
    }

    @Override
    public List<SystemRow> systems(UUID before, int limit) {
        if (limit < 1) {
            return List.of();
        }
        TypedQuery<SystemEntity> query = em().createQuery(before == null ? SYSTEMS : SYSTEMS_BEFORE, SystemEntity.class)
                .setMaxResults(limit);
        if (before != null) {
            query.setParameter("before", before);
        }
        return query.getResultList().stream().map(SystemEntity::row).toList();
    }

    @Override
    public List<CampaignRow> campaigns(UUID systemId, boolean archived, UUID before, int limit) {
        if (limit < 1) {
            return List.of();
        }
        String text;
        if (systemId == null) {
            text = archived ? ARCHIVED_CAMPAIGNS : CAMPAIGNS;
        } else {
            text = archived ? ARCHIVED_CAMPAIGNS_OF : CAMPAIGNS_OF;
        }
        TypedQuery<CampaignEntity> query = em().createQuery(text, CampaignEntity.class)
                .setParameter("before", before == null ? TOP : before).setMaxResults(limit);
        if (systemId != null) {
            query.setParameter("system", systemId);
        }
        return query.getResultList().stream().map(CampaignEntity::row).toList();
    }

    @Override
    public List<SystemRow> systemsFrom(int offset, int limit) {
        if (limit < 1 || offset < 0) {
            return List.of();
        }
        return em().createQuery(SYSTEMS, SystemEntity.class).setFirstResult(offset).setMaxResults(limit)
                .getResultList().stream().map(SystemEntity::row).toList();
    }

    @Override
    public long systemCount() {
        return em().createQuery(SYSTEM_COUNT, Long.class).getSingleResult();
    }

    @Override
    public List<CampaignRow> campaignsFrom(UUID systemId, boolean archived, int offset, int limit) {
        if (limit < 1 || offset < 0) {
            return List.of();
        }
        String text;
        if (systemId == null) {
            text = archived ? ARCHIVED_CAMPAIGNS : CAMPAIGNS;
        } else {
            text = archived ? ARCHIVED_CAMPAIGNS_OF : CAMPAIGNS_OF;
        }
        TypedQuery<CampaignEntity> query = em().createQuery(text, CampaignEntity.class).setParameter("before", TOP)
                .setFirstResult(offset).setMaxResults(limit);
        if (systemId != null) {
            query.setParameter("system", systemId);
        }
        return query.getResultList().stream().map(CampaignEntity::row).toList();
    }

    @Override
    public long campaignCount(UUID systemId, boolean archived) {
        String text;
        if (systemId == null) {
            text = archived ? ARCHIVED_CAMPAIGN_COUNT : CAMPAIGN_COUNT;
        } else {
            text = archived ? ARCHIVED_CAMPAIGN_COUNT_OF : CAMPAIGN_COUNT_OF;
        }
        TypedQuery<Long> query = em().createQuery(text, Long.class);
        if (systemId != null) {
            query.setParameter("system", systemId);
        }
        return query.getSingleResult();
    }

    @Override
    public List<UUID> campaignIdsOf(UUID systemId) {
        return em().createQuery(CAMPAIGN_IDS_OF, UUID.class).setParameter("system", systemId).getResultList();
    }

    @Override
    public void insertCampaign(CampaignRow row) {
        EntityManager em = em();
        em.persist(new CampaignEntity(row));
        flushChecked(em);
    }

    @Override
    public Optional<CampaignRow> updateCampaign(CampaignChange change) {
        Optional<CampaignEntity> found = campaign(change.id());
        if (found.isEmpty()) {
            return Optional.empty();
        }
        CampaignEntity entity = found.get();
        if (entity.version() != change.version()) {
            throw new LibraryConflict(LibraryConflict.Reason.STALE_VERSION);
        }
        entity.change(change);
        flushChecked(em());
        return Optional.of(entity.row());
    }

    @Override
    public Optional<CampaignRow> updateCampaignParty(CampaignPartyChange change) {
        Optional<CampaignEntity> found = campaign(change.id());
        if (found.isEmpty()) {
            return Optional.empty();
        }
        CampaignEntity entity = found.get();
        if (entity.version() != change.version()) {
            throw new LibraryConflict(LibraryConflict.Reason.STALE_VERSION);
        }
        entity.changeParty(change);
        flushChecked(em());
        return Optional.of(entity.row());
    }

    @Override
    public boolean chooseCampaign(UUID id, Instant at) {
        Optional<CampaignEntity> found = campaign(id).filter(entity -> !entity.archived());
        found.ifPresent(entity -> {
            entity.choose(at);
            em().flush();
        });
        return found.isPresent();
    }

    @Override
    public boolean campaignNameTaken(UUID systemId, byte[] nameFingerprint, UUID except) {
        return !em().createQuery(CAMPAIGN_NAME_TAKEN, UUID.class).setParameter("system", systemId)
                .setParameter("fingerprint", nameFingerprint).setParameter("except", except)
                .setMaxResults(1).getResultList().isEmpty();
    }

    @Override
    public List<CampaignRow> campaignsWithoutFingerprint(UUID systemId) {
        TypedQuery<CampaignEntity> query = em().createQuery(systemId == null ? WITHOUT_FINGERPRINT : WITHOUT_FINGERPRINT_OF,
                CampaignEntity.class);
        if (systemId != null) {
            query.setParameter("system", systemId);
        }
        return query.getResultList().stream().map(CampaignEntity::row).toList();
    }

    @Override
    public boolean fillCampaignFingerprint(UUID id, byte[] nameFingerprint) {
        Optional<CampaignEntity> found = campaign(id).filter(entity -> !entity.fingerprinted());
        found.ifPresent(entity -> {
            entity.fingerprint(nameFingerprint);
            flushChecked(em());
        });
        return found.isPresent();
    }

    @Override
    public Optional<SystemRow> findSystem(UUID id) {
        return system(id).map(SystemEntity::row);
    }

    @Override
    public Optional<CampaignRow> findCampaign(UUID id) {
        return campaign(id).map(CampaignEntity::row);
    }

    @Override
    public List<SystemRow> findSystems(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return em().createQuery("select s from LibrarySystem s where s.id in :ids and s.state = :state",
                        SystemEntity.class)
                .setParameter("ids", ids).setParameter("state", READY).getResultList().stream()
                .map(SystemEntity::row).toList();
    }

    @Override
    public List<CampaignRow> findCampaigns(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return em().createQuery(CAMPAIGNS_BY_IDS, CampaignEntity.class).setParameter("ids", ids).getResultList()
                .stream().map(CampaignEntity::row).toList();
    }

    @Override
    public Optional<CampaignRow> currentCampaign() {
        return em().createQuery(CURRENT_CAMPAIGN, CampaignEntity.class)
                .setMaxResults(1)
                .getResultList().stream().findFirst().map(CampaignEntity::row);
    }

    @Override
    public boolean markDeleting(UUID id, Instant at) {
        Optional<SystemEntity> found = em().createQuery("select s from LibrarySystem s where s.id = :id"
                        + " and s.state = :state", SystemEntity.class)
                .setParameter("id", id).setParameter("state", READY).setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultList().stream().findFirst();
        found.ifPresent(entity -> {
            entity.markDeleting(at);
            em().flush();
        });
        return found.isPresent();
    }

    @Override
    public boolean deleting(UUID id) {
        return deletingSystem(id).isPresent();
    }

    @Override
    public List<UUID> campaignIdsOfDeleting(UUID systemId) {
        if (deletingSystem(systemId).isEmpty()) {
            return List.of();
        }
        return em().createQuery("select c.id from LibraryCampaign c where c.systemId = :system order by c.id desc",
                UUID.class).setParameter("system", systemId).getResultList();
    }

    @Override
    public boolean deleteDeleting(UUID id) {
        Optional<SystemEntity> system = deletingSystem(id);
        system.ifPresent(entity -> {
            EntityManager em = em();
            em.createQuery("select c from LibraryCampaign c where c.systemId = :system", CampaignEntity.class)
                    .setParameter("system", id).getResultList().forEach(em::remove);
            em.flush();
            em.remove(entity);
            em.flush();
        });
        return system.isPresent();
    }

    @Override
    public boolean markCampaignDeleting(UUID id, Instant at) {
        Optional<CampaignEntity> found = em().createQuery(CAMPAIGN_BY_ID, CampaignEntity.class).setParameter("id", id)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList().stream().findFirst();
        found.ifPresent(entity -> {
            entity.markDeleting(at);
            em().flush();
        });
        return found.isPresent();
    }

    @Override
    public boolean campaignDeleting(UUID id) {
        return deletingCampaign(id).isPresent();
    }

    @Override
    public boolean deleteDeletingCampaign(UUID id) {
        Optional<CampaignEntity> campaign = deletingCampaign(id);
        campaign.ifPresent(entity -> {
            EntityManager em = em();
            em.remove(entity);
            em.flush();
        });
        return campaign.isPresent();
    }

    @Override
    public void insertShield(ShieldRow row) {
        EntityManager em = em();
        em.persist(new ShieldEntity(row));
        flushChecked(em);
    }

    @Override
    public Optional<ShieldRow> findShield(UUID campaignId, UUID id) {
        return shield(campaignId, id).map(ShieldEntity::row);
    }

    @Override
    public List<ShieldRow> shields(UUID campaignId, UUID after, int limit) {
        if (limit < 1) {
            return List.of();
        }
        TypedQuery<ShieldEntity> query = em().createQuery(after == null ? SHIELDS : SHIELDS_AFTER, ShieldEntity.class)
                .setParameter("campaign", campaignId).setMaxResults(limit);
        if (after != null) {
            query.setParameter("after", after);
        }
        return query.getResultList().stream().map(ShieldEntity::row).toList();
    }

    @Override
    public List<ShieldRow> shieldsFrom(UUID campaignId, int offset, int limit) {
        if (limit < 1 || offset < 0) {
            return List.of();
        }
        return em().createQuery(SHIELDS, ShieldEntity.class).setParameter("campaign", campaignId).setFirstResult(offset)
                .setMaxResults(limit).getResultList().stream().map(ShieldEntity::row).toList();
    }

    @Override
    public long shieldCount(UUID campaignId) {
        return em().createQuery(SHIELD_COUNT, Long.class).setParameter("campaign", campaignId).getSingleResult();
    }

    @Override
    public boolean shieldNameTaken(UUID campaignId, byte[] nameFingerprint, UUID except) {
        return !em().createQuery(SHIELD_NAME_TAKEN, UUID.class).setParameter("campaign", campaignId)
                .setParameter("fingerprint", nameFingerprint).setParameter("except", except)
                .setMaxResults(1).getResultList().isEmpty();
    }

    @Override
    public Optional<ShieldRow> renameShield(UUID campaignId, UUID id, long version, byte[] name, byte[] nameFingerprint) {
        Optional<ShieldEntity> found = shield(campaignId, id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        ShieldEntity entity = found.get();
        if (entity.version() != version) {
            throw new LibraryConflict(LibraryConflict.Reason.STALE_VERSION);
        }
        entity.rename(name, nameFingerprint);
        flushChecked(em());
        return Optional.of(entity.row());
    }

    @Override
    public int deleteShieldsOf(Collection<UUID> campaignIds) {
        if (campaignIds.isEmpty()) {
            return 0;
        }
        EntityManager em = em();
        List<ShieldEntity> going = em.createQuery(SHIELDS_OF, ShieldEntity.class).setParameter("campaigns", campaignIds)
                .getResultList();
        if (going.isEmpty()) {
            return 0;
        }
        // Story 6.4: their rolls first, which roll_shield_fkey would otherwise refuse.
        removeRollsOf(going.stream().map(ShieldEntity::id).toList());
        going.forEach(em::remove);
        em.flush();
        return going.size();
    }

    @Override
    public Optional<CampaignRow> lockCampaign(UUID id) {
        return em().createQuery(CAMPAIGN_BY_ID, CampaignEntity.class).setParameter("id", id)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList().stream().findFirst()
                .map(CampaignEntity::row);
    }

    @Override
    public boolean markShieldDeleting(UUID campaignId, UUID id, Instant at) {
        Optional<ShieldEntity> found = shield(campaignId, id);
        found.ifPresent(entity -> {
            entity.markDeleting(at);
            flushChecked(em());
        });
        return found.isPresent();
    }

    @Override
    public boolean shieldDeleting(UUID id) {
        return deletingShield(id).isPresent();
    }

    @Override
    public boolean deleteDeletingShield(UUID id) {
        Optional<ShieldEntity> found = deletingShield(id);
        found.ifPresent(entity -> {
            EntityManager em = em();
            // Story 6.4: its rolls first, which roll_shield_fkey would otherwise refuse.
            removeRollsOf(List.of(id));
            em.remove(entity);
            em.flush();
        });
        return found.isPresent();
    }

    @Override
    public boolean insertRoll(RollRow row) {
        return em().createNativeQuery(INSERT_ROLL).setParameter("id", row.id()).setParameter("owner", row.ownerId())
                .setParameter("shield", row.shieldId()).setParameter("rollKey", row.rollKey())
                .setParameter("content", row.content()).setParameter("rolledAt", row.rolledAt())
                .setParameter("createdAt", row.createdAt()).executeUpdate() == 1;
    }

    @Override
    public Optional<RollRow> findRollByKey(UUID rollKey) {
        return em().createQuery(ROLL_BY_KEY, RollEntity.class).setParameter("rollKey", rollKey).getResultList().stream()
                .findFirst().map(RollEntity::row);
    }

    @Override
    public List<RollRow> rolls(UUID shieldId, UUID before, int limit) {
        if (limit < 1) {
            return List.of();
        }
        EntityManager em = em();
        TypedQuery<RollEntity> query;
        if (before == null) {
            query = em.createQuery(ROLLS, RollEntity.class);
        } else {
            Optional<Instant> at = em.createQuery(ROLL_TIME, Instant.class).setParameter("id", before)
                    .setParameter("shield", shieldId).getResultList().stream().findFirst();
            if (at.isEmpty()) {
                return List.of();
            }
            query = em.createQuery(ROLLS_BEFORE, RollEntity.class).setParameter("at", at.get())
                    .setParameter("before", before);
        }
        return query.setParameter("shield", shieldId).setMaxResults(limit).getResultList().stream()
                .map(RollEntity::row).toList();
    }

    @Override
    public List<RollRow> ownerRolls(UUID after, int limit) {
        if (limit < 1) {
            return List.of();
        }
        TypedQuery<RollEntity> query = em().createQuery(after == null ? OWNER_ROLLS : OWNER_ROLLS_AFTER,
                RollEntity.class).setMaxResults(limit);
        if (after != null) {
            query.setParameter("after", after);
        }
        return query.getResultList().stream().map(RollEntity::row).toList();
    }

    @Override
    public long rollCount(UUID shieldId) {
        return em().createQuery(ROLL_COUNT, Long.class).setParameter("shield", shieldId).getSingleResult();
    }

    @Override
    public int deleteRollsOf(UUID shieldId) {
        return removeRollsOf(List.of(shieldId));
    }

    /** Removes the owner's rolls of these Shields (each read first, so only the owner's rows are reached). */
    private int removeRollsOf(Collection<UUID> shieldIds) {
        EntityManager em = em();
        List<RollEntity> going = em.createQuery(ROLLS_OF, RollEntity.class).setParameter("shields", shieldIds)
                .getResultList();
        going.forEach(em::remove);
        em.flush();
        return going.size();
    }

    private Optional<ShieldEntity> deletingShield(UUID id) {
        return em().createQuery(DELETING_SHIELD, ShieldEntity.class).setParameter("id", id).getResultList().stream()
                .findFirst();
    }

    private Optional<ShieldEntity> shield(UUID campaignId, UUID id) {
        return em().createQuery(SHIELD_BY_ID, ShieldEntity.class).setParameter("id", id)
                .setParameter("campaign", campaignId).getResultList().stream().findFirst();
    }

    private Optional<CampaignEntity> deletingCampaign(UUID id) {
        return em().createQuery("select c from LibraryCampaign c where c.id = :id and c.state = :state",
                        CampaignEntity.class)
                .setParameter("id", id).setParameter("state", CampaignEntity.DELETING)
                .getResultList().stream().findFirst();
    }

    private Optional<SystemEntity> deletingSystem(UUID id) {
        return em().createQuery("select s from LibrarySystem s where s.id = :id and s.state = :state", SystemEntity.class)
                .setParameter("id", id).setParameter("state", SystemEntity.DELETING)
                .getResultList().stream().findFirst();
    }

    private Optional<CampaignEntity> campaign(UUID id) {
        return em().createQuery(CAMPAIGN_BY_ID, CampaignEntity.class).setParameter("id", id)
                .getResultList().stream().findFirst();
    }

    private Optional<SystemEntity> system(UUID id) {
        return em().createQuery("select s from LibrarySystem s where s.id = :id and s.state = :state", SystemEntity.class)
                .setParameter("id", id).setParameter("state", READY)
                .getResultList().stream().findFirst();
    }

    /** Writes a system, a campaign or a Shield now, so that its key or its version refuses it here, as a {@link LibraryConflict}. */
    private static void flushChecked(EntityManager em) {
        try {
            em.flush();
        } catch (RuntimeException refused) {
            Optional<LibraryConflict> conflict = conflictOf(refused);
            if (conflict.isPresent()) {
                throw conflict.get();
            }
            throw refused;
        }
    }

    /** The conflict a failed write of a system stands for, if it stands for one. */
    static Optional<LibraryConflict> conflictOf(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof OptimisticLockException || cause instanceof StaleStateException) {
                return Optional.of(new LibraryConflict(LibraryConflict.Reason.STALE_VERSION));
            }
            if (cause instanceof ConstraintViolationException violation && NAME_KEY.equalsIgnoreCase(violation.getConstraintName())) {
                return Optional.of(new LibraryConflict(LibraryConflict.Reason.NAME_TAKEN));
            }
            if (cause instanceof ConstraintViolationException violation
                    && CAMPAIGN_NAME_KEY.equalsIgnoreCase(violation.getConstraintName())) {
                return Optional.of(new LibraryConflict(LibraryConflict.Reason.CAMPAIGN_NAME_TAKEN));
            }
            if (cause instanceof ConstraintViolationException violation
                    && SHIELD_NAME_KEY.equalsIgnoreCase(violation.getConstraintName())) {
                return Optional.of(new LibraryConflict(LibraryConflict.Reason.SHIELD_NAME_TAKEN));
            }
            if (cause instanceof ConstraintViolationException violation
                    && UNNAMED_SHIELD_KEY.equalsIgnoreCase(violation.getConstraintName())) {
                return Optional.of(new LibraryConflict(LibraryConflict.Reason.UNNAMED_SHIELD_TAKEN));
            }
        }
        return Optional.empty();
    }

    /** The shared, transaction-bound entity manager: each transaction (or each call outside one) has its own session. */
    private EntityManager em() {
        EntityManager current = shared;
        if (current == null) {
            synchronized (this) {
                current = shared;
                if (current == null) {
                    current = SharedEntityManagerCreator.createSharedEntityManager(factory.getObject());
                    shared = current;
                }
            }
        }
        return current;
    }

    @Override
    public Optional<SampleLibraryRow> sampleLibrary() {
        List<?> found = em().createNativeQuery("select owner_id, system_id from sample_library where id = 1")
                .getResultList();
        return found.stream().findFirst().map(row -> {
            Object[] values = (Object[]) row;
            return new SampleLibraryRow((UUID) values[0], (UUID) values[1]);
        });
    }

    @Override
    public SampleLibraryRow saveSampleLibrary(SampleLibraryRow row) {
        em().createNativeQuery("insert into sample_library (id, owner_id, system_id) values (1, :owner, :system)"
                        + " on conflict do nothing")
                .setParameter("owner", row.ownerId()).setParameter("system", row.systemId()).executeUpdate();
        return sampleLibrary().orElseThrow(() -> new IllegalStateException("library.sample_library_missing"));
    }

    @Override
    public Optional<UUID> sampleFile(byte[] fingerprint) {
        List<?> found = em().createNativeQuery("select material_id from sample_library_file"
                + " where fingerprint = :fingerprint", UUID.class).setParameter("fingerprint", fingerprint).getResultList();
        return found.stream().findFirst().map(UUID.class::cast);
    }

    @Override
    public boolean sampleFileMaterial(UUID materialId) {
        return !em().createNativeQuery("select material_id from sample_library_file where material_id = :material",
                UUID.class).setParameter("material", materialId).getResultList().isEmpty();
    }

    @Override
    public boolean saveSampleFile(byte[] fingerprint, UUID materialId) {
        return em().createNativeQuery("insert into sample_library_file (fingerprint, material_id)"
                        + " values (:fingerprint, :material) on conflict do nothing")
                .setParameter("fingerprint", fingerprint).setParameter("material", materialId).executeUpdate() == 1;
    }

    @Override
    public Optional<CampaignRow> sampleCampaign() {
        return em().createQuery("select c from LibraryCampaign c where c.sample = true and" + READY_CAMPAIGN
                        + " order by c.id", CampaignEntity.class)
                .setMaxResults(1).getResultList().stream().findFirst().map(CampaignEntity::row);
    }
}
