package io.github.gmshield.materials.service;

import io.github.gmshield.administration.service.SampleLibraryReadBack;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.materials.data.OwnerContents;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.FileStore;
import io.github.gmshield.vault.service.Vault;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * {@link SampleLibraryReadBack} (Story 10.6 part B): as the reserved owner, every passage of its library, by id,
 * {@value #BATCH} at a time, its text and its place decrypted under their bindings ({@link Passages}); then every piece of
 * every stored file ({@link OwnerContents#storedFiles}) read and decrypted ({@link FileStore#readPiece}). Each plaintext
 * is dropped at once. A failure (a changed, moved or missing value, an unknown data key) is counted, never thrown, so one
 * pass counts them all; the caller logs the outcome.
 */
@Service
class SampleLibraryDecryption implements SampleLibraryReadBack {

    static final int BATCH = 500;

    private final Library library;
    private final OwnerContents contents;
    private final Vault vault;
    private final FileStore files;

    SampleLibraryDecryption(Library library, OwnerContents contents, Vault vault, FileStore files) {
        this.library = library;
        this.contents = contents;
        this.vault = vault;
        this.files = files;
    }

    @Override
    public Optional<ReadBack> readBack() {
        return readBack(BATCH);
    }

    /** {@link #readBack()} with {@code pageSize} passages a page (tests: several pages on a few passages). */
    Optional<ReadBack> readBack(int pageSize) {
        // The sample library's row names no owner's library: read as a random owner that holds nothing, as the warm-ups.
        Optional<Library.SampleSource> source = OwnerContext.callAs(Ids.newId(), library::sampleSource);
        if (source.isEmpty()) {
            return Optional.empty();
        }
        UUID owner = source.get().ownerId();
        return Optional.of(OwnerContext.callAs(owner, () -> read(owner, source.get().systemId(), pageSize)));
    }

    private ReadBack read(UUID owner, UUID systemId, int pageSize) {
        long passages = 0;
        long passageFailures = 0;
        UUID firstFailed = null;
        UUID after = null;
        List<OwnerContents.SealedPassage> batch;
        do {
            batch = contents.passagesAfter(owner, after, pageSize);
            for (OwnerContents.SealedPassage passage : batch) {
                passages++;
                if (!decrypts(passage, owner)) {
                    passageFailures++;
                    firstFailed = firstFailed == null ? passage.id() : firstFailed;
                }
                after = passage.id();
            }
        } while (batch.size() == pageSize);
        long pieces = 0;
        long pieceFailures = 0;
        for (OwnerContents.StoredFile file : contents.storedFiles(owner)) {
            for (int index = 0; index < file.pieceCount(); index++) {
                pieces++;
                if (!reads(owner, file.fileId(), index)) {
                    pieceFailures++;
                    firstFailed = firstFailed == null ? file.fileId() : firstFailed;
                }
            }
        }
        return new ReadBack(owner, systemId, passages, pieces, passageFailures, pieceFailures, firstFailed);
    }

    private boolean decrypts(OwnerContents.SealedPassage passage, UUID owner) {
        try {
            vault.decrypt(Passages.text(passage.id(), owner), passage.text());
            vault.decrypt(Passages.place(passage.id(), owner), passage.place());
            return true;
        } catch (RuntimeException failed) {
            return false;
        }
    }

    private boolean reads(UUID owner, UUID fileId, int index) {
        try {
            files.readPiece(owner, fileId, index);
            return true;
        } catch (RuntimeException failed) {
            // Missing (UncheckedIOException) or not decrypted (IntegrityException, which the vault logs with ids).
            return false;
        }
    }
}
