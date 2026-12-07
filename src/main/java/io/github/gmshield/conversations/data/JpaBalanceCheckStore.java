package io.github.gmshield.conversations.data;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.stereotype.Repository;

/**
 * {@code balance_check}, {@code balance_check_record} and {@code balance_check_value} through JPA (Story 7.6 part A), as
 * {@link JpaRuleCheckStore}: every read is JPQL, which Hibernate filters by the owner of the work; nothing is read by
 * {@code find} or written by a bulk statement. The entity manager is looked up on first use.
 */
@Repository
class JpaBalanceCheckStore implements BalanceCheckStore {

    private static final String BY_ID = "select c from BalanceCheck c where c.id = :id";

    private final ObjectProvider<EntityManagerFactory> factory;
    private volatile EntityManager shared;

    JpaBalanceCheckStore(ObjectProvider<EntityManagerFactory> factory) {
        this.factory = factory;
    }

    @Override
    public void insertCheck(BalanceCheckRow row) {
        EntityManager em = em();
        em.persist(new BalanceCheckEntity(row));
        em.flush();
    }

    @Override
    public Optional<BalanceCheckRow> checkById(UUID id) {
        return entity(id).map(BalanceCheckEntity::row);
    }

    @Override
    public boolean link(UUID id, UUID campaignId, UUID artifactId, int version) {
        EntityManager em = em();
        // The row locked, then read again under the lock: an instance loaded earlier in this transaction is refreshed,
        // so a job's end or a link committed meanwhile is seen, never overwritten.
        Optional<BalanceCheckEntity> found = em.createQuery(BY_ID, BalanceCheckEntity.class).setParameter("id", id)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList().stream().findFirst()
                .map(entity -> {
                    em.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
                    return entity;
                })
                .filter(entity -> entity.unlinkedOf(campaignId));
        found.ifPresent(entity -> {
            entity.link(artifactId, version);
            em.flush();
        });
        return found.isPresent();
    }

    @Override
    public Optional<BalanceCheckRow> checkOfJob(UUID jobId) {
        return em().createQuery("select c from BalanceCheck c where c.jobId = :job", BalanceCheckEntity.class)
                .setParameter("job", jobId).getResultList().stream().findFirst().map(BalanceCheckEntity::row);
    }

    @Override
    public List<BalanceCheckRow> checksOf(UUID artifactId) {
        return em().createQuery("select c from BalanceCheck c where c.artifactId = :artifact"
                        + " order by c.createdAt desc, c.id desc", BalanceCheckEntity.class)
                .setParameter("artifact", artifactId).getResultList().stream().map(BalanceCheckEntity::row).toList();
    }

    @Override
    public List<BalanceCheckRow> checksOfArtifacts(Collection<UUID> artifactIds) {
        if (artifactIds.isEmpty()) {
            return List.of();
        }
        return em().createQuery("select c from BalanceCheck c where c.artifactId in :artifacts",
                        BalanceCheckEntity.class)
                .setParameter("artifacts", artifactIds).getResultList().stream().map(BalanceCheckEntity::row).toList();
    }

    @Override
    public List<BalanceCheckRow> checksOfCampaigns(Collection<UUID> campaignIds) {
        if (campaignIds.isEmpty()) {
            return List.of();
        }
        return em().createQuery("select c from BalanceCheck c where c.campaignId in :campaigns",
                        BalanceCheckEntity.class)
                .setParameter("campaigns", campaignIds).getResultList().stream().map(BalanceCheckEntity::row).toList();
    }

    @Override
    public boolean endCheck(UUID id, String state, String code, String outcome, byte[] level) {
        Optional<BalanceCheckEntity> found = entity(id);
        found.ifPresent(entity -> {
            entity.end(state, code, outcome, level);
            em().flush();
        });
        return found.isPresent();
    }

    @Override
    public void insertRecords(List<BalanceCheckRecordRow> rows) {
        EntityManager em = em();
        rows.forEach(row -> em.persist(new BalanceCheckRecordEntity(row)));
        em.flush();
    }

    @Override
    public void insertValues(List<BalanceCheckValueRow> rows) {
        EntityManager em = em();
        rows.forEach(row -> em.persist(new BalanceCheckValueEntity(row)));
        em.flush();
    }

    @Override
    public List<BalanceCheckRecordRow> records(UUID checkId) {
        return em().createQuery("select r from BalanceCheckRecord r where r.checkId = :check order by r.number",
                BalanceCheckRecordEntity.class).setParameter("check", checkId).getResultList().stream()
                .map(BalanceCheckRecordEntity::row).toList();
    }

    @Override
    public List<BalanceCheckValueRow> values(UUID checkId) {
        return em().createQuery("select v from BalanceCheckValue v where v.checkId = :check order by v.number",
                BalanceCheckValueEntity.class).setParameter("check", checkId).getResultList().stream()
                .map(BalanceCheckValueEntity::row).toList();
    }

    @Override
    public boolean deleteCheck(UUID id) {
        EntityManager em = em();
        Optional<BalanceCheckEntity> found = entity(id);
        found.ifPresent(check -> {
            em.createQuery("select r from BalanceCheckRecord r where r.checkId = :check",
                    BalanceCheckRecordEntity.class).setParameter("check", id).getResultList().forEach(em::remove);
            em.createQuery("select v from BalanceCheckValue v where v.checkId = :check",
                    BalanceCheckValueEntity.class).setParameter("check", id).getResultList().forEach(em::remove);
            em.flush();
            em.remove(check);
            em.flush();
        });
        return found.isPresent();
    }

    private Optional<BalanceCheckEntity> entity(UUID id) {
        return em().createQuery(BY_ID, BalanceCheckEntity.class).setParameter("id", id).getResultList().stream()
                .findFirst();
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
}
