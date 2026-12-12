# Vault and encryption at rest

The `vault` module is the only place where the backend encrypts, hashes or signs anything. Every other module stores content, personal data and file pieces through `vault.service`. This file describes its operations, the stored formats, how the master key is replaced, and the build rule that keeps cryptography out of the other modules. The settings it reads are in [configuration.md](configuration.md).

## Encryption at rest

_`vault`, AD-19_

Every module stores content, personal data and file
pieces through `vault.service`:

- `Vault.encrypt(binding, bytes)` / `decrypt`: AES-256-GCM with a random 96-bit nonce under the
  owner's data key. The `Binding` is entity, field, row id and owner id; they go, length-prefixed,
  into the AAD, so a value read under another row, field, entity or owner fails. A stored value is
  `format(1) ‖ dataKeyVersion(4) ‖ nonce(12) ‖ ciphertext ‖ tag(16)`.
- One data key per owner, created on first use, kept in `vault_data_key` wrapped by the master key
  (AAD: owner and version); unwrapped keys live in a bounded in-memory map and are never logged.
- **Replacing the master key.** `GMSHIELD_VAULT_PREVIOUS_MASTER_KEY` holds the key being
  replaced: a data key that the master key does not open is opened under it, and every start outside test mode
  (`vault.service.MasterKeyRewrap`, on `ApplicationReadyEvent`; off in test mode, whose keys are random) walks `vault_data_key` in pages of 500 and wraps each
  such key again under the master key: same owner, version and data key, a fresh nonce, the same AAD and the same
  wrap format, so the previous release reads every row with the same env file (AD-27). A row is replaced only if it
  still holds the wrap that was read (compare-and-set), so a deletion meanwhile or a second backend never loses a
  key; no content is touched, and a new account's key is always wrapped under the master key. Each start logs one
  line, `vault.master_rewrapped`, with counts only: `rewrapped`, `current` (already under the master key), `left`
  (still under the previous key only), `unreadable` (under no key held; the first 20 of a pass are also logged as
  `vault.data_key_failed` with their owner), `gone` (deleted meanwhile), `previousKey`, `write` and
  `failedLinesOmitted` (the `vault.data_key_failed` lines left out past those 20). When `unreadable` is not 0, one more line,
  `vault.master_key_mismatch`, gives the count: the start goes on, the other accounts work, and those accounts fail
  with `vault.data_key_failed` until the right key is put back; nothing is written to their rows. A failing pass logs
  `vault.master_rewrap_failed` (the error's type) and never fails the start; the next start finishes it. The restore
  check writes nothing: there a key under the previous master key counts as readable (`left`). The steps: set the new
  key as `GMSHIELD_VAULT_MASTER_KEY` and the old one as `GMSHIELD_VAULT_PREVIOUS_MASTER_KEY`, redeploy, wait for
  `vault.master_rewrapped` with `left=0` and `unreadable=0`, then remove the previous key and redeploy again (the
  commands are GMshield-pipeline's). Until a start has reported `left=0`, never roll back to a release
  without previous-key support: it cannot open the rows still under the old key, nor those already re-wrapped if its
  env file holds the old master key; roll forward instead. Backups made before the rotation still hold data keys
  wrapped under the old master key: keep the old key's off-server copy until the last backup made before the rotation
  has expired (30 days), and restore such a backup with that key as `GMSHIELD_VAULT_PREVIOUS_MASTER_KEY`. The index key
  cannot be replaced this way.
- `Vault.fingerprint(entity, field, value)` for exact lookups (no SQL text search) and
  `Vault.tokenHash(purpose, token)` for stored tokens: HMAC-SHA256 under subkeys derived by HKDF
  from the index key, separated by purpose and by entity and field.
- `FileStore.writePiece` / `readPiece`: one encrypted file per piece under `GMSHIELD_FILES_DIR`,
  `<owner>/<file>/<index>.piece`, bound to owner, file id and index, written under a temporary name
  and renamed; writing an index again replaces the piece. `FileStore.deleteFile(owner, file)` removes
  every piece and the file's folder, and is safe to repeat.
- `Vault.sha256()`: an incremental SHA-256 (`update`, `digest`, `matches` in constant time) for content
  that streams through, such as an upload's part and whole file.
- Any failed check (changed byte, moved value, unknown version, wrong master key) throws
  `IntegrityException`: the problem `integrity.failed` (500, no params) and no content. It logs ids
  and the entity and field names only: `vault.integrity_failed` when a stored value fails, and
  `vault.data_key_failed` when an owner's data key cannot be unwrapped (a wrong master key). When
  writing, only the second line appears; when reading, both do.
- `ModuleBoundaryTest` fails the build when a class outside `vault` uses `javax.crypto`,
  `java.security.spec`, `MessageDigest`, `Mac`, `Signature`, `KeyPairGenerator`, `KeyFactory`,
  `KeyStore`, BouncyCastle, Tink, Spring Security crypto, Spring's `DigestUtils`, Guava hashing or
  commons-codec digests (fixtures prove the rule fails). A checksum, such as an upload's SHA-256,
  goes through a `vault` method too.
- `Vault.seal(entity, rowId, values...)` / `verifySeal`: the keyed signature (HMAC-SHA256 under a
  subkey of the entity) over the row id and the sealed values, compared in constant time; a mismatch
  logs `vault.seal_failed` (entity and row id) and throws `IntegrityException`.
  `Vault.pkceChallenge(verifier)` gives the PKCE S256 challenge.
- Test mode only: `POST /internal/v1/test-mode/nfr1-probe` and `GET .../{id}` (left out of the
  OpenAPI documents) store and read back the pipeline's NFR-1 text as one `vault_probe` row and
  one file piece, then announce `Nfr1ProbeSeeded`: `accounts` also stores the text as a real
  account's Google id and email address, and reads it back. The table comes from
  `db/test-mode-migration`, a location only test mode adds.
