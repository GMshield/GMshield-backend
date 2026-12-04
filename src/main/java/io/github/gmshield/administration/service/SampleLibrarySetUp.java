package io.github.gmshield.administration.service;

import java.util.UUID;

/**
 * The sample library's setup (Story 10.4), a port the module that holds materials implements, so the administration
 * hands a file on without reading any library content (AD-30): as the reserved owner {@code ownerId}, the sample
 * library's system is created when missing, and the PDF taken in as that owner's upload of it, marked to be accepted and
 * its proposals approved when it reaches review, unless a file with the same SHA-256 was taken in already (then nothing
 * new is stored, and the review is asked for again). The answer carries ids and a state only.
 */
public interface SampleLibrarySetUp {

    /** What the setup did: the system, the material and its newest version, and whether the file was new. */
    record Outcome(UUID systemId, UUID materialId, UUID versionId, String state, boolean created) {
    }

    /** Sets the sample library up with this PDF, as the interface says. */
    Outcome setUp(UUID ownerId, String fileName, byte[] pdf);
}
