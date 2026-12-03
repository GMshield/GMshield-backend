package io.github.gmshield.limits.service;

import java.util.UUID;

/** How much material an owner stores (Story 9.3). The {@code materials} module implements it. */
public interface StoredBytes {

    /**
     * The bytes of the owner's materials, an upload in progress counted with its full size; as the owner of the work,
     * in the caller's transaction.
     */
    long of(UUID ownerId);
}
