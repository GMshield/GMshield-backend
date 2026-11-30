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
 * {@code rule_check} and {@code rule_check_conflict} through JPA (Story 7.5 part A), as {@link JpaSearchStore}: every
 * read is JPQL, which Hibernate filters by the owner of the work; nothing is read by {@code find} or written by a bulk
 * statement. The entity manager is looked up on first use.
 */
@Repository
class JpaRuleCheckStore implements RuleCheckStore {

    private static final String BY_ID = "select c from RuleCheck c where c.id = :id";

    private final ObjectProvider<EntityManagerFactory> factory;
    private volatile EntityManager shared;

    JpaRuleCheckStore(ObjectProvider<EntityManagerFactory> factory) {
        this.factory = factory;
    }

    @Override
    public void insertCheck(RuleCheckRow row) {
        EntityManager em = em();
        em.persist(new RuleCheckEntity(row));
        em.flush();
    }

    @Override
    public Optional<RuleCheckRow> checkById(UUID id) {
        return entity(id).map(RuleCheckEntity::row);
    }

    @Override
    public boolean link(UUID id, UUID campaignId, UUID artifactId, int version) {
        EntityManager em = em();
        Optional<RuleCheckEntity> found = em.createQuery(BY_ID, RuleCheckEntity.class).setParameter("id", id)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList().stream().findFirst()
                .filter(entity -> entity.unlinkedOf(campaignId));
        found.ifPresent(entity -> {
            entity.link(artifactId, version);
            em.flush();
        });
        return found.isPresent();
    }

    @Override
    public Optional<RuleCheckRow> checkOfJob(UUID jobId) {
        return em().createQuery("select c from RuleCheck c where c.jobId = :job", RuleCheckEntity.class)
                .setParameter("job", jobId).getResultList().stream().findFirst().map(RuleCheckEntity::row);
    }

    @Override
    public List<RuleCheckRow> checksOf(UUID artifactId) {
        return em().createQuery("select c from RuleCheck c where c.artifactId = :artifact"
                        + " order by c.createdAt desc, c.id desc", RuleCheckEntity.class)
                .setParameter("artifact", artifactId).getResultList().stream().map(RuleCheckEntity::row).toList();
    }

    @Override
    public List<RuleCheckRow> checksOfArtifacts(Collection<UUID> artifactIds) {
        if (artifactIds.isEmpty()) {
            return List.of();
        }
        return em().createQuery("select c from RuleCheck c where c.artifactId in :artifacts", RuleCheckEntity.class)
                .setParameter("artifacts", artifactIds).getResultList().stream().map(RuleCheckEntity::row).toList();
    }

    @Override
    public List<RuleCheckRow> checksOfCampaigns(Collection<UUID> campaignIds) {
        if (campaignIds.isEmpty()) {
            return List.of();
        }
        return em().createQuery("select c from RuleCheck c where c.campaignId in :campaigns", RuleCheckEntity.class)
                .setParameter("campaigns", campaignIds).getResultList().stream().map(RuleCheckEntity::row).toList();
    }

    @Override
    public boolean endCheck(UUID id, String state, String code) {
        Optional<RuleCheckEntity> found = entity(id);
        found.ifPresent(entity -> {
            entity.end(state, code);
            em().flush();
        });
        return found.isPresent();
    }

    @Override
    public void insertConflicts(List<RuleCheckConflictRow> rows) {
        EntityManager em = em();
        rows.forEach(row -> em.persist(new RuleCheckConflictEntity(row)));
        em.flush();
    }

    @Override
    public List<RuleCheckConflictRow> conflicts(UUID checkId) {
        return em().createQuery("select c from RuleCheckConflict c where c.checkId = :check order by c.number",
                RuleCheckConflictEntity.class).setParameter("check", checkId).getResultList().stream()
                .map(RuleCheckConflictEntity::row).toList();
    }

    @Override
    public boolean deleteCheck(UUID id) {
        EntityManager em = em();
        Optional<RuleCheckEntity> found = entity(id);
        found.ifPresent(check -> {
            em.createQuery("select c from RuleCheckConflict c where c.checkId = :check", RuleCheckConflictEntity.class)
                    .setParameter("check", id).getResultList().forEach(em::remove);
            em.flush();
            em.remove(check);
            em.flush();
        });
        return found.isPresent();
    }

    private Optional<RuleCheckEntity> entity(UUID id) {
        return em().createQuery(BY_ID, RuleCheckEntity.class).setParameter("id", id).getResultList().stream()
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
