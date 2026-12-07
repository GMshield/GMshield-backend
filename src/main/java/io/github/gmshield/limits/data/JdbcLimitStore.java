package io.github.gmshield.limits.data;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** {@link LimitStore} through {@link JdbcClient}, looked up on first use as in {@link JdbcUsageStore}. */
@Repository
class JdbcLimitStore implements LimitStore {

    private static final String OWNER = "owner";

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcLimitStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void lock(UUID ownerId) {
        jdbc.getObject().sql("insert into account_usage_lock (owner_id) values (:owner) on conflict do nothing")
                .param(OWNER, ownerId).update();
        jdbc.getObject().sql("select owner_id from account_usage_lock where owner_id = :owner for update")
                .param(OWNER, ownerId).query(UUID.class).single();
    }

    @Override
    public int questions(UUID ownerId, LocalDate day) {
        Integer questions = jdbc.getObject()
                .sql("select questions from account_day_questions where owner_id = :owner and day = :day")
                .param(OWNER, ownerId).param("day", day).query(Integer.class).optional().orElse(null);
        return questions == null ? 0 : questions;
    }

    @Override
    public Map<UUID, Long> questions(Collection<UUID> ownerIds, LocalDate from, LocalDate before) {
        Map<UUID, Long> questions = new HashMap<>();
        if (ownerIds.isEmpty()) {
            return questions;
        }
        jdbc.getObject().sql("select owner_id, sum(questions) as questions from account_day_questions"
                        + " where owner_id in (:owners) and day >= :from and day < :before group by owner_id")
                .param("owners", ownerIds).param("from", from).param("before", before)
                .query((rs, n) -> questions.put(rs.getObject("owner_id", UUID.class), rs.getLong("questions"))).list();
        return questions;
    }

    @Override
    public void addQuestion(UUID ownerId, LocalDate day) {
        jdbc.getObject().sql("""
                        insert into account_day_questions as counted (owner_id, day, questions) values (:owner, :day, 1)
                        on conflict (owner_id, day) do update set questions = counted.questions + 1""")
                .param(OWNER, ownerId).param("day", day).update();
    }

    @Override
    public long pages(UUID ownerId, LocalDate month) {
        Long pages = jdbc.getObject().sql("select coalesce(sum(pages), 0) from version_pages"
                        + " where owner_id = :owner and month = :month")
                .param(OWNER, ownerId).param("month", month).query(Long.class).single();
        return pages == null ? 0 : pages;
    }

    @Override
    public boolean counted(UUID versionId) {
        return Boolean.TRUE.equals(jdbc.getObject()
                .sql("select exists (select 1 from version_pages where version_id = :version)")
                .param("version", versionId).query(Boolean.class).single());
    }

    @Override
    public void addPages(UUID versionId, UUID ownerId, LocalDate month, int pages) {
        jdbc.getObject().sql("insert into version_pages (version_id, owner_id, month, pages)"
                        + " values (:version, :owner, :month, :pages)")
                .param("version", versionId).param(OWNER, ownerId).param("month", month).param("pages", pages)
                .update();
    }

    @Override
    public int deleteOwner(UUID ownerId) {
        // A count still open ends first; one that waits for this lock then finds no row, and fails.
        lock(ownerId);
        int removed = 0;
        for (String statement : new String[] {"delete from version_pages where owner_id = :owner",
            "delete from account_day_questions where owner_id = :owner",
            "delete from account_usage_lock where owner_id = :owner"}) {
            removed += jdbc.getObject().sql(statement).param(OWNER, ownerId).update();
        }
        return removed;
    }
}
