package io.github.gmshield.jobs.data;

import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@link IndexCountStore} through {@link JdbcClient}, joined to the caller's transaction as {@code JdbcJobStorage}'s
 * joined store is. The client is looked up on first use, so the unit tests, which start without a database, can still
 * create the application.
 */
@Repository
class JdbcIndexCountStore implements IndexCountStore {

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcIndexCountStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(List<IndexCountSourceRow> rows) {
        for (IndexCountSourceRow row : rows) {
            jdbc.getObject().sql("insert into index_count_source (job_id, owner_id, position, kind, source_id)"
                            + " values (:job, :owner, :position, :kind, :source)")
                    .param("job", row.jobId()).param("owner", row.ownerId()).param("position", row.position())
                    .param("kind", row.kind()).param("source", row.sourceId()).update();
        }
    }

    @Override
    public List<IndexCountSourceRow> of(UUID jobId, UUID owner) {
        return jdbc.getObject().sql("select job_id, owner_id, position, kind, source_id from index_count_source"
                        + " where job_id = :job and owner_id = :owner order by position")
                .param("job", jobId).param("owner", owner)
                .query((rs, n) -> new IndexCountSourceRow(rs.getObject("job_id", UUID.class),
                        rs.getObject("owner_id", UUID.class), rs.getInt("position"), rs.getString("kind"),
                        rs.getObject("source_id", UUID.class)))
                .list();
    }

    @Override
    public int deleteOf(UUID jobId, UUID owner) {
        return jdbc.getObject().sql("delete from index_count_source where job_id = :job and owner_id = :owner")
                .param("job", jobId).param("owner", owner).update();
    }
}
