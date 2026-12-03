package io.github.gmshield.accounts.service;

import io.github.gmshield.vault.service.Vault;
import java.util.HexFormat;
import org.springframework.stereotype.Service;

/** Keyed hashes of a visitor's address for other modules (Story 9.4): they can count an address without seeing it. */
@Service
public class ClientAddressHashes {

    /** Not the guard's purpose, so a rate key never matches a guard key of the same address. */
    static final String RATE_PURPOSE = "rate-address";

    private final Vault vault;

    ClientAddressHashes(Vault vault) {
        this.vault = vault;
    }

    /** The hash the request rates count by, in hex. */
    public String forRates(ClientAddress client) {
        return HexFormat.of().formatHex(vault.tokenHash(RATE_PURPOSE, client.counted()));
    }
}
