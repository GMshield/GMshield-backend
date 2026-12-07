package io.github.gmshield.materials.service;

import io.github.gmshield.administration.service.SampleLibrarySetUp;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.materials.data.MaterialStore;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Sha256;
import io.github.gmshield.vault.service.Vault;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The sample library's setup (Story 10.4, {@link SampleLibrarySetUp}), as the reserved owner: the sample library's system
 * ({@value #SYSTEM_NAME}, {@link Library#setUpSampleSystem}), then the PDF as one upload of a single part to that system
 * (kind {@code rulebook}, language {@code en}), verified by its SHA-256 as any upload is, and marked as the setup's
 * ({@link Library#markSampleFile}) as soon as its material exists, so its version is accepted and its proposals approved
 * when it reaches review ({@link IngestionSteps}, {@link SampleReviewReached}). A file whose SHA-256 was taken in already
 * is not stored again: its review is asked for again (a no-op once it is ready); when its newest version failed, it is
 * retried ({@link MaterialActions}, {@value Materials#RETRY}) on the reserved owner's behalf in a transaction of its own,
 * so the setup run again can always recover it. Lines carry ids only.
 */
@Service
class SampleLibraryIntake implements SampleLibrarySetUp {

    static final String SYSTEM_NAME = "D&D SRD 5.2.1";
    static final String SYSTEM_EDITION = "5.2.1";
    private static final Logger log = LoggerFactory.getLogger(SampleLibraryIntake.class);

    private final Library library;
    private final Uploads uploads;
    private final MaterialStore materials;
    private final Vault vault;
    private final ApplicationEventPublisher publisher;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final MaterialActions actions;

    SampleLibraryIntake(Library library, Uploads uploads, MaterialStore materials, Vault vault,
                        ApplicationEventPublisher publisher, ObjectProvider<PlatformTransactionManager> transactions,
                        MaterialActions actions) {
        this.actions = actions;
        this.library = library;
        this.uploads = uploads;
        this.materials = materials;
        this.vault = vault;
        this.publisher = publisher;
        this.transactions = transactions;
    }

    @Override
    public Outcome setUp(UUID ownerId, String fileName, byte[] pdf) {
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(pdf, "pdf");
        return OwnerContext.callAs(ownerId, () -> intake(ownerId, fileName, pdf));
    }

    private Outcome intake(UUID ownerId, String fileName, byte[] pdf) {
        Library.SampleSource source = library.setUpSampleSystem(SYSTEM_NAME, SYSTEM_EDITION);
        Sha256 digest = vault.sha256();
        digest.update(pdf, 0, pdf.length);
        byte[] sha256 = digest.digest();
        Optional<UUID> taken = library.sampleFile(sha256);
        if (taken.isPresent()) {
            Optional<VersionRow> newest = newest(taken.get());
            if (newest.isPresent() && Materials.FAILED.equals(newest.get().state())) {
                retry(taken.get(), newest.get().id());
                newest = newest(taken.get());
            }
            UUID versionId = newest.map(VersionRow::id).orElse(null);
            publisher.publishEvent(new SampleReviewReached(ownerId, taken.get(), versionId));
            log.atInfo().addKeyValue("systemId", source.systemId()).addKeyValue("materialId", taken.get())
                    .log("sample_library.file_known");
            return new Outcome(source.systemId(), taken.get(), versionId,
                    newest.map(VersionRow::state).orElse("unknown"), false);
        }
        Uploads.Created created = uploads.create(pdf.length, fileName, new Uploads.Details("rulebook", "en", null,
                List.of(source.systemId().toString())));
        uploads.patch(created.uploadId(), 0, pdf.length, sha256, new ByteArrayInputStream(pdf));
        Uploads.Completed completed = uploads.complete(created.uploadId(), sha256);
        library.markSampleFile(sha256, completed.materialId());
        // Should the version have reached review before the mark, its review is asked for now (a no-op otherwise).
        if (IngestionSteps.NEEDS_REVIEW.equals(newest(completed.materialId()).map(VersionRow::state).orElse(null))) {
            publisher.publishEvent(new SampleReviewReached(ownerId, completed.materialId(), completed.versionId()));
        }
        log.atInfo().addKeyValue("systemId", source.systemId()).addKeyValue("materialId", completed.materialId())
                .addKeyValue("versionId", completed.versionId()).log("sample_library.file_taken_in");
        return new Outcome(source.systemId(), completed.materialId(), completed.versionId(), completed.state(), true);
    }

    /** Retries the failed file's material as its owner, in a transaction of its own; a refusal is logged only. */
    private void retry(UUID materialId, UUID versionId) {
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            template.execute(status -> actions.act(materialId, Materials.RETRY));
            log.atInfo().addKeyValue("materialId", materialId).addKeyValue("versionId", versionId)
                    .log("sample_library.retried");
        } catch (ApiException refused) {
            log.atWarn().addKeyValue("materialId", materialId).addKeyValue("versionId", versionId)
                    .addKeyValue("code", refused.problem().code()).log("sample_library.retry_refused");
        }
    }

    private Optional<VersionRow> newest(UUID materialId) {
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setReadOnly(true);
        List<VersionRow> versions = Objects.requireNonNull(template.execute(status -> materials.versionsOf(materialId)));
        return versions.isEmpty() ? Optional.empty() : Optional.of(versions.getLast());
    }
}
