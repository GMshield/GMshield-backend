package io.github.gmshield.shared.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.orm.jpa.SharedEntityManagerCreator;

/**
 * Removes every row of one owner from a module's JPA entities (Story 8.7: an account's deletion), in the caller's
 * transaction, which must exist: the module's own JPQL bulk statements, each a constant
 * {@code delete from <Entity> e where e.ownerId = :owner}, run in the order given (a row's children before it). They
 * are the one bulk statements of the library modules, and each names the owner itself, whatever Hibernate's
 * {@code @TenantId} adds. The entity manager is looked up on first use, so the unit tests, which start without a
 * database, can still create the application. Each module keeps its own instance and statements: this class knows no
 * entity.
 */
public final class OwnedRows {

    private static final Pattern STATEMENT =
            Pattern.compile("delete from [A-Z][A-Za-z]{0,63} e where e\\.ownerId = :owner");

    private final ObjectProvider<EntityManagerFactory> factory;
    private volatile EntityManager shared;

    public OwnedRows(ObjectProvider<EntityManagerFactory> factory) {
        this.factory = Objects.requireNonNull(factory, "factory");
    }

    /**
     * Runs each statement in turn for the owner; answers how many rows each removed, by statement. Each statement must
     * be exactly {@code delete from <Entity> e where e.ownerId = :owner}.
     */
    public Map<String, Integer> delete(UUID ownerId, List<String> statements) {
        Objects.requireNonNull(ownerId, "ownerId");
        for (String statement : statements) {
            if (!STATEMENT.matcher(statement).matches()) {
                throw new IllegalArgumentException("not an owner's bulk delete");
            }
        }
        EntityManager em = em();
        Map<String, Integer> deleted = new LinkedHashMap<>();
        for (String statement : statements) {
            deleted.put(statement, em.createQuery(statement).setParameter("owner", ownerId).executeUpdate());
        }
        em.flush();
        em.clear();
        return deleted;
    }

    /** The sum of a {@link #delete} answer. */
    public static int total(Map<String, Integer> deleted) {
        return deleted.values().stream().mapToInt(Integer::intValue).sum();
    }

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
