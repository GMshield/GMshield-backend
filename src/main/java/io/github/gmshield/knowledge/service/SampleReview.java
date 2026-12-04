package io.github.gmshield.knowledge.service;

import io.github.gmshield.materials.service.SampleReviewReached;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.OwnerContext;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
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
 * The sample library's review (Story 10.4): once a version of a file the setup took in reached review
 * ({@link SampleReviewReached}, after its transaction committed, or at once when the setup publishes it outside one),
 * every pending proposal of its material is approved as proposed ({@link Proposals#approve}), on the reserved owner's
 * behalf, each in a transaction of its own; the {@code materials} module accepts the version itself. A proposal whose
 * approval is refused (its name taken meanwhile) stays pending. A failure is logged and changes nothing more: the setup,
 * run again, asks for the review again. Lines carry ids and counts only.
 */
@Component
class SampleReview {

    /** The proposals read a page at a time. */
    static final int PAGE = 50;
    private static final Logger log = LoggerFactory.getLogger(SampleReview.class);

    private final Proposals proposals;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    SampleReview(Proposals proposals, ObjectProvider<PlatformTransactionManager> transactions) {
        this.proposals = proposals;
        this.transactions = transactions;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void reviewReached(SampleReviewReached event) {
        try {
            Optional<UUID> bound = OwnerContext.current();
            if (bound.isPresent() && !bound.get().equals(event.ownerId())) {
                throw new IllegalStateException("sample_library.owner_mismatch");
            }
            if (bound.isPresent()) {
                review(event);
            } else {
                OwnerContext.runAs(event.ownerId(), () -> review(event));
            }
        } catch (RuntimeException failure) {
            log.atError().addKeyValue("materialId", event.materialId()).addKeyValue("versionId", event.versionId())
                    .addKeyValue("errorType", failure.getClass().getName()).log("sample_library.review_failed");
        }
    }

    private void review(SampleReviewReached event) {
        int[] counts = approveAll(event.materialId());
        int approved = counts[0];
        int refused = counts[1];
        log.atInfo().addKeyValue("materialId", event.materialId()).addKeyValue("versionId", event.versionId())
                .addKeyValue("approved", approved).addKeyValue("refused", refused)
                .log("sample_library.reviewed");
    }

    /** Approves every pending proposal of the material as proposed; answers how many were approved and refused. */
    private int[] approveAll(UUID materialId) {
        int approved = 0;
        int refused = 0;
        while (true) {
            int skip = refused;
            Optional<Proposals.ProposalPage> page = separately(() -> proposals.ofMaterial(materialId, skip, PAGE));
            if (page.isEmpty() || page.get().items().isEmpty()) {
                return new int[] {approved, refused};
            }
            for (Proposals.Proposal proposal : page.get().items()) {
                try {
                    if (separately(() -> proposals.approve(proposal.id(), proposal.version(), null)).isPresent()) {
                        approved++;
                    } else {
                        refused++;
                    }
                } catch (ApiException taken) {
                    refused++;
                }
            }
        }
    }

    /** {@code work} in a transaction of its own: after a commit, the finished one's resources are never joined. */
    private <T> T separately(Supplier<T> work) {
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template.execute(status -> work.get());
    }
}
