package io.github.gmshield.vault.service;

import java.util.Optional;
import javax.crypto.SecretKey;

/**
 * The secrets of the vault, held in memory only: the master key, which wraps every data key, the index key, from which
 * the fingerprint and token-hash subkeys are derived, and, while the master key is being replaced (F6), the previous
 * master key, under which a data key is still opened until a start wraps it again. Its {@code toString} never shows a
 * key.
 */
final class VaultKeys {

    private final SecretKey master;
    private final byte[] index;
    private final SecretKey previousMaster;

    VaultKeys(byte[] master, byte[] index) {
        this(master, index, null);
    }

    /** With the previous master key, or {@code null} for none. */
    VaultKeys(byte[] master, byte[] index, byte[] previousMaster) {
        this.master = VaultCrypto.aesKey(master);
        this.index = index.clone();
        if (this.index.length != VaultCrypto.KEY_BYTES) {
            throw new IllegalArgumentException("a vault key is 32 bytes");
        }
        this.previousMaster = previousMaster == null ? null : VaultCrypto.aesKey(previousMaster);
    }

    /** Two new random keys and no previous one: test mode, a new pair at each start. */
    static VaultKeys random() {
        return new VaultKeys(VaultCrypto.randomBytes(VaultCrypto.KEY_BYTES), VaultCrypto.randomBytes(VaultCrypto.KEY_BYTES));
    }

    SecretKey master() {
        return master;
    }

    /** The master key being replaced, when one is set. */
    Optional<SecretKey> previousMaster() {
        return Optional.ofNullable(previousMaster);
    }

    byte[] index() {
        return index.clone();
    }

    @Override
    public String toString() {
        return "VaultKeys[hidden]";
    }
}
