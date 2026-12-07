package io.github.gmshield.accounts.service;

import java.util.UUID;

/**
 * The counted events of an account (Story 9.8), as {@code accounts} needs them; {@code limits} implements it, because
 * {@code accounts} never depends on {@code limits}.
 */
public interface AccountCounters {

    /** The account's counters start again from zero. Throws when they cannot be reached. */
    void clear(UUID accountId);
}
