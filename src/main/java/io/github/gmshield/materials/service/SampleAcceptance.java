package io.github.gmshield.materials.service;

import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.OwnerContext;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The sample library's acceptance (Story 10.4): once a version of a file the setup took in reached review
 * ({@link SampleReviewReached}, after its transaction committed, or at once when the setup publishes it outside one), its
 * material is accepted ({@link MaterialActions}, {@value Materials#ACCEPT}) on the reserved owner's behalf, in a
 * transaction of its own. A version that is no longer in review (accepted already, or discarded) is left as it is; a
 * failure is logged and changes nothing more: the setup, run again, asks again. Lines carry ids only.
 */
@Component
class SampleAcceptance {

    private static final Logger log = LoggerFactory.getLogger(SampleAcceptance.class);

    private final MaterialActions actions;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    SampleAcceptance(MaterialActions actions, ObjectProvider<PlatformTransactionManager> transactions) {
        this.actions = actions;
        this.transactions = transactions;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void reviewReached(SampleReviewReached event) {
        try {
            Optional<UUID> bound = OwnerContext.current();
            if (bound.isPresent() && !bound.get().equals(event.ownerId())) {
                throw new IllegalStateException("sample_library.owner_mismatch");
            }
            boolean accepted = bound.isPresent() ? accept(event)
                    : OwnerContext.callAs(event.ownerId(), () -> accept(event));
            log.atInfo().addKeyValue("materialId", event.materialId()).addKeyValue("versionId", event.versionId())
                    .addKeyValue("accepted", accepted).log("sample_library.accepted");
        } catch (RuntimeException failure) {
            log.atError().addKeyValue("materialId", event.materialId()).addKeyValue("versionId", event.versionId())
                    .addKeyValue("errorType", failure.getClass().getName()).log("sample_library.accept_failed");
        }
    }

    private boolean accept(SampleReviewReached event) {
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            return Boolean.TRUE.equals(template.execute(status -> actions.act(event.materialId(), Materials.ACCEPT)
                    .isPresent()));
        } catch (ApiException notInReview) {
            // No longer in review (accepted already, or discarded): nothing to do.
            return false;
        }
    }
}
