package io.github.gmshield.vault.service;

import io.github.gmshield.vault.data.DataKeyStore;

/** For integration tests outside this package: a vault over the given store under the given master and index keys. */
public final class VaultUnderKeys {

    private VaultUnderKeys() {
    }

    public static Vault vault(DataKeyStore store, byte[] master, byte[] index) {
        VaultKeys keys = new VaultKeys(master, index);
        return new Vault(new DataKeys(store, keys), keys);
    }
}
