package io.github.gmshield.exports.service;

import io.github.gmshield.library.service.SystemDeletionHandler;
import java.time.Instant;
import java.util.Optional;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * The data export's part of an account's deletion (Story 8.7, AD-22), as the owner of the work; every other deletion
 * takes nothing here. Its prepare stops the owner's export ({@link DataExports#stopForDeletion}) and waits while a pass
 * of it still runs; its removal deletes the export's file, then its {@code data_export} row
 * ({@link DataExports#removeForDeletion}). It counts nothing.
 */
@Service
@Order(SystemDeletionHandler.ORDER_EXPORTS)
class ExportsDeletion implements SystemDeletionHandler {

    /** The part this handler names; no dialog shows it, so it always counts 0. */
    static final String PART = "exports";

    private final DataExports exports;

    ExportsDeletion(DataExports exports) {
        this.exports = exports;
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
        return going.ofAccount() ? exports.stopForDeletion() : Optional.empty();
    }

    @Override
    public void remove(Going going) {
        if (going.ofAccount()) {
            exports.removeForDeletion();
        }
    }
}
