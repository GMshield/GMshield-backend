package io.github.gmshield.administration.service;

import io.github.gmshield.accounts.service.ReservedAccount;
import io.github.gmshield.audit.service.AuditLog;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The administrator's setup of the sample library (Story 10.4): the reserved account, created when missing
 * ({@link ReservedAccount}), then the file handed on to {@link SampleLibrarySetUp} as that account's, then one audit
 * entry {@value #AUDIT_SET_UP} by the administrator, with ids, a state, whether the file was new and its size in bytes:
 * never a name or any content (AD-30). Idempotent, as the port is.
 */
@Service
public class SampleLibrarySetUps {

    /** The audit action of a setup, run again included. */
    public static final String AUDIT_SET_UP = "sample_library.set_up";
    /** The name the file is stored under in the reserved account's library. */
    static final String FILE_NAME = "SRD_CC_v5.2.1.pdf";
    private static final Logger log = LoggerFactory.getLogger(SampleLibrarySetUps.class);

    private final ReservedAccount reserved;
    private final SampleLibrarySetUp setUp;
    private final AuditLog audit;

    SampleLibrarySetUps(ReservedAccount reserved, SampleLibrarySetUp setUp, AuditLog audit) {
        this.reserved = reserved;
        this.setUp = setUp;
        this.audit = audit;
    }

    /** Sets the sample library up with this PDF for the administrator {@code actorId}, as the class says. */
    public SampleLibrarySetUp.Outcome setUp(UUID actorId, byte[] pdf) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(pdf, "pdf");
        UUID owner = reserved.ensure();
        SampleLibrarySetUp.Outcome outcome = setUp.setUp(owner, FILE_NAME, pdf);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("systemId", outcome.systemId().toString());
        details.put("materialId", outcome.materialId().toString());
        details.put("versionId", outcome.versionId() == null ? null : outcome.versionId().toString());
        details.put("state", outcome.state());
        details.put("created", outcome.created());
        details.put("bytes", pdf.length);
        audit.appendBy(actorId, AUDIT_SET_UP, owner, details);
        log.atInfo().addKeyValue("actorId", actorId).addKeyValue("ownerId", owner)
                .addKeyValue("materialId", outcome.materialId()).addKeyValue("created", outcome.created())
                .log(AUDIT_SET_UP);
        return outcome;
    }
}
