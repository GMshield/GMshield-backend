package io.github.gmshield.artifacts.data;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.stereotype.Repository;

/**
 * {@code artifact_system_scope} through JPA (contract 1.99.0), as {@link JpaArtifactShareStore}: every read is JPQL,
 * which Hibernate filters by the owner of the work ({@code @TenantId}), and a delete loads the rows and removes them.
 * The entity manager is looked up on first use, so the unit tests, which start without a database, can still create
 * the application.
 */
@Repository
class JpaArtifactSystemScopeStore implements ArtifactSystemScopeStore {

    private static final String ALL = "select s.artifactId from ArtifactSystemScope s";
    private static final String AMONG = "select s.artifactId from ArtifactSystemScope s"
            + " where s.artifactId in :artifacts";
    private static final String ROWS_OF = "select s from ArtifactSystemScope s where s.artifactId in :artifacts";

    private final ObjectProvider<EntityManagerFactory> factory;
    private volatile EntityManager shared;

    JpaArtifactSystemScopeStore(ObjectProvider<EntityManagerFactory> factory) {
        this.factory = factory;
    }

    @Override
    public void insert(ArtifactSystemScopeRow row) {
        EntityManager em = em();
        em.persist(new ArtifactSystemScopeEntity(row));
        em.flush();
    }

    @Override
    public Set<UUID> all() {
        return Set.copyOf(em().createQuery(ALL, UUID.class).getResultList());
    }

    @Override
    public Set<UUID> among(Collection<UUID> artifactIds) {
        if (artifactIds.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(em().createQuery(AMONG, UUID.class).setParameter("artifacts", List.copyOf(artifactIds))
                .getResultList());
    }

    @Override
    public int deleteOf(Collection<UUID> artifactIds) {
        if (artifactIds.isEmpty()) {
            return 0;
        }
        EntityManager em = em();
        List<ArtifactSystemScopeEntity> found = em.createQuery(ROWS_OF, ArtifactSystemScopeEntity.class)
                .setParameter("artifacts", List.copyOf(artifactIds)).getResultList();
        found.forEach(em::remove);
        em.flush();
        return found.size();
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
