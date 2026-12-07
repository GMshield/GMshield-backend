package io.github.gmshieldfixtures.administrators.administration.service;

import io.github.gmshieldfixtures.administrators.vault.service.Vault;

/** Fixture: forbidden (Story 9.1). */
public class ReadsVault {

    public String read(Vault source) {
        return source.read();
    }
}
