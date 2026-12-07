package io.github.gmshield.jobs.service;

import io.github.gmshield.library.service.SystemDeletion;
import io.github.gmshield.library.service.SystemDeletionHandler;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The jobs' part of an account's deletion (Story 8.7, AD-22), as the owner of the work; every other deletion takes
 * nothing here (each module cancels the jobs of what goes itself). Its prepare, in the transaction that makes the
 * account {@code deleting} and again at each pass, locks and cancels every unended job of the owner but the account's
 * own index removal ({@value SystemDeletion#ACCOUNT_INDEX_REMOVAL}) and answers the latest lapse of their claims, so no
 * worker writes for the owner once the removal starts. Its removal and its finish delete every job of the owner but
 * that one, with their outputs' rows (their files go with the owner's folder); {@code materials} deletes that one once
 * it is done. It counts nothing.
 */
@Service
@Order(SystemDeletionHandler.ORDER_JOBS)
class JobsDeletion implements SystemDeletionHandler {

    /** The part this handler names; no dialog shows it, so it always counts 0. */
    static final String PART = "jobs";
    private static final Logger log = LoggerFactory.getLogger(JobsDeletion.class);

    private final Jobs jobs;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    JobsDeletion(Jobs jobs, ObjectProvider<PlatformTransactionManager> transactions) {
        this.jobs = jobs;
        this.transactions = transactions;
    }

    @Override
    public String part() {
        return PART;
    }

    @Override
    public long count(Going going) {
        return 0;
    }

    @Override
    public Optional<Instant> prepare(Going going) {
        if (!going.ofAccount()) {
            return Optional.empty();
        }
        return jobs.cancelAllOfOwner(SystemDeletion.ACCOUNT_INDEX_REMOVAL);
    }

    @Override
    public void remove(Going going) {
        if (going.ofAccount()) {
            deleteJobs(going, "jobs.deletion_removed");
        }
    }

    @Override
    public Optional<Instant> finish(Going going) {
        if (going.ofAccount()) {
            // Whatever a sweep created for the owner after the removal goes too.
            deleteJobs(going, "jobs.deletion_finished");
        }
        return Optional.empty();
    }

    private void deleteJobs(Going going, String event) {
        UUID owner = OwnerContext.require();
        Integer deleted = new TransactionTemplate(transactions.getObject())
                .execute(status -> jobs.deleteAllOfOwner(SystemDeletion.ACCOUNT_INDEX_REMOVAL));
        going.about(log.atInfo().addKeyValue("ownerId", owner)).addKeyValue("jobs", deleted).log(event);
    }
}
