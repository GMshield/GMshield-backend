package io.github.gmshield.library.service;

import java.util.Objects;
import java.util.UUID;

/**
 * A system of {@code ownerId} was just created (Story 4.1): published by {@link Library} inside the transaction that
 * inserts it, on every path (the GM's new system and the sample library's; a first sign-in's starter system until Story
 * 10.5). A synchronous listener runs
 * in that transaction, so what it stores exists with the system or not at all ({@code knowledge} seeds the core record
 * types this way, and {@code library} depends on no module that listens). Ids only.
 */
public record SystemCreated(UUID ownerId, UUID systemId) {

    public SystemCreated {
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(systemId, "systemId");
    }
}
