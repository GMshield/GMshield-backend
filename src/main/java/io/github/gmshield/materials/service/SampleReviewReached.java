package io.github.gmshield.materials.service;

import java.util.UUID;
import org.springframework.modulith.NamedInterface;

/**
 * A version of a material the sample library's setup took in reached review (Story 10.4): published in the transaction
 * that makes it {@code needs_review}, as its owner (the reserved account), or by the setup run again. After the commit,
 * this module accepts the version ({@link SampleAcceptance}) and the {@code knowledge} module approves its proposals, on
 * the reserved owner's behalf.
 */
@NamedInterface("service")
public record SampleReviewReached(UUID ownerId, UUID materialId, UUID versionId) {
}
