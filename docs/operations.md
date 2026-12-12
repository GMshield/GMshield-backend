# Operations: production, delivery and the restore check

How the backend runs on the server and how it gets there: the production image, the branches and what the pipeline does on each, the pipeline contract (`.gmshield/pipeline.toml`) with the networks, volumes and secrets it sets up, the NFR-1 release gate, and the restore check that the nightly restore test runs against a restored backup. The pipeline itself is [GMshield-pipeline](https://github.com/GMshield/GMshield-pipeline).

## Production image

The production image runs as user 10001, writes only to `/tmp`, `/var/lib/gmshield/files` and `/var/lib/gmshield/ledger` (both created
owned by 10001, mode 700, so that a new named volume mounted there gets that owner), and works with a
read-only root filesystem (`docker run --read-only`).

## Branches and delivery

| Branch | What happens on push |
|---|---|
| `develop` | roberto-server runs unit tests, secret scan, SAST, SCA/SBOM/IaC, image scan and an active DAST scan; the quality gate decides whether this code may go to `main`. |
| `main` | Only code that already passed on `develop` is accepted. roberto-server builds and publishes the production image, deploys it, runs a passive DAST scan, and rolls back on failure. |

Work on feature branches, merge into `develop`, then open a pull request from `develop` to `main`.
Reports for every run are kept by the pipeline; see [GMshield-pipeline](https://github.com/GMshield/GMshield-pipeline).

## Pipeline contract

In production the backend publishes no host port and joins `gmshield-app`,
`gmshield-data` (PostgreSQL), `gmshield-work` (Redis) and `gmshield-outbound`, runs as 10001 with a
read-only root filesystem and every capability dropped, and finds the private authority's
certificate at `/run/gmshield/certs/ca.crt` and its own leaf beside it (`tls.crt`, `tls.key`), which
the contract's `GMSHIELD_HTTPS_PORT = "8443"` needs: issue it on the server (`deploy/certs.sh issue`) before the first
release that carries the setting, or that deploy is refused and rolls back. Its settings, written once by GMshield-pipeline's
`deploy/data-credentials.sh`, live in `~/gmshield-ci/secrets/backend.env` on the server: its own
PostgreSQL role `gmshield_backend` (database `gmshield`, `sslmode=verify-full`), its own Redis
account `backend` (keys `gmshield:*` only), the two vault keys, the frontend's service credential
(the same value as in `frontend.env`), the worker's credential (the same value as in `worker.env`), and the Google OAuth client id and secret, which the owner enters by hand (the script writes empty placeholders and never replaces a value;
without them the backend refuses to start, `setting.missing`). `GMSHIELD_PUBLIC_URL` is a plain
setting in the contract's `[deploy].env`: `https://gmshield.app`, the public address through Cloudflare Tunnel
(since 2026-12-11). The contract mounts the named volume
`gmshield-backend-files` at `/var/lib/gmshield/files` (the encrypted file store) and the named volume
`gmshield-backend-ledger` at `/var/lib/gmshield/ledger` (the list of deleted accounts; the backups must leave it out).

`[nfr1]` in the contract turns on the NFR-1 release gate on `develop`: inside the staging session the
pipeline stores a random text through the test-mode probe route (which also stores it as an account's
Google id and email address), reads it back, and searches `pg_dump`, the file-store volume, a Redis
RDB and every log for it, plain and encoded.

The pipeline reads [`.gmshield/pipeline.toml`](../.gmshield/pipeline.toml) and builds the multi-stage
[`Dockerfile`](../Dockerfile): the `test` stage runs the unit tests, `test-reports` exports the test
results, the coverage report and the compiled classes (read by SonarQube through
[`sonar-project.properties`](../sonar-project.properties)), `integration` runs the integration tests
(`[test]`: the pipeline's integration stage runs it on `develop` beside a throwaway PostgreSQL and
Redis), and the production image is the last stage.

## Restore check

GMshield-pipeline's nightly restore test restores the newest backup into a
throwaway Postgres and file store, and starts this image there with production's vault keys and
`GMSHIELD_RESTORE_CHECK=<manifest path>`; the other settings are the throwaway's or dummies (Google, the public
URL, the two credentials). One setting selects the mode (AD-30, NFR-13):

- It starts as any start does, Flyway and the ledger's replay at ready included (`AccountDeletion.replay`, with a
  copy of production's ledger file), but with no HTTP listener (`GmshieldApplication` sets no web server) and with
  every schedule and fill at start off (`application-restore-check.yaml`; `RestoreCheckProfileTest` fails when a new
  `gmshield.*.enabled` switch is missing there). Test mode refuses it: its vault keys are random.
- Then `administration.service.RestoreCheck` runs once and the process exits. The checks do not stop at the first
  failure, and the first failing one, in this order, gives the exit status. Two are skipped when what they need is
  missing: with an unreadable manifest (71), the sample and count checks (the read-back and its decryption still run);
  when the read-back throws (73), the sample and count checks. The ledger check always runs. An exception or error
  anywhere after the start (the check itself, the context's close) also ends in 70 with its line:

| Exit | Code | Fails when |
|---|---|---|
| 0 | | every check passed: line `restore_check.passed` |
| 70 | `start_failed` | the application did not start (a Flyway error among others), or anything threw after the start; `errorType` names the exception's or error's class |
| 71 | `manifest_invalid` | the manifest is missing, larger than 64 KiB, or not `{"version": 1, "sample": ...}` |
| 72 | `sample_missing` | the manifest's `sample` is null (the backup was taken before the sample library was set up), the manifest counts no passage and no file piece (an empty library proves nothing), or the copy has no sample library |
| 73 | `decrypt_failed` | a passage (text or place) or a piece of a stored file of the sample library does not decrypt, or is missing; also when the library cannot be read at all (a database or query error: `errorTypes` names its class) |
| 74 | `count_mismatch` | the passages, the file pieces or the reserved owner (and system, when given) differ from the manifest's |
| 75 | `replay_missing` | an account the ledger confirms is neither `deleting` nor gone after the replay, or the ledger cannot be read |
| 78 | | the settings refused the start, as any start (`startup.refused`) |

- **The read** (`SampleLibraryReadBack`, a port of `administration` that `materials` implements as
  `SampleLibraryDecryption`): as the reserved owner, every passage of the owner by id, 500 at a time, its text and its
  place decrypted under their bindings; then every piece of every stored file: each `version_file` and each `complete`
  `upload` of the owner (`OwnerContents`), read and decrypted by `FileStore.readPiece`. Each plaintext is dropped at
  once; a failure is counted, never thrown. GMshield-pipeline's backup writes the manifest's counts with the same
  definitions: `count(*)` of `passage` and the sum of `piece_count` over those two tables, for the owner of
  `sample_library` (`RestoreCheckIntegrationTest.PIPELINE_SAMPLE_SQL` holds the pipeline's exact query and checks it
  against the read-back's counts).
- **The manifest** (written by the backup, restored with the files): `{"version": 1, "createdAt": ..., "backendImage":
  ..., "sample": {"ownerId", "systemId", "passages", "filePieces"} | null}`; other keys are ignored.
- **The line**: one `restore_check.passed` (info) or `restore_check.failed` (error) with `code` and `codes`, the
  manifest's and the copy's owner, system and counts, the failures' counts, `firstFailedId` (a passage or file id),
  `ledgerConfirmed`, `replayMissing` and at most 10 `replayMissingIds`, `errorTypes`, and `seconds`: ids, counts and
  codes only, never a name, an address or any content. The vault logs each failed decryption as
  `vault.integrity_failed` with ids.
- Tests: `RestoreCheckTest` (every row with stand-ins, the manifest's forms), `StartupSettingsTest` and
  `GmshieldApplicationTest` (the setting, its profile, no web server, the start-failed status), and on PostgreSQL
  `RestoreCheckIntegrationTest` (the profile without web server or schedule, the read-back that matches the
  pipeline's count query, pages of 2 passages, a moved passage text and a missing piece, no sample library) and `AccountDeletionIntegrationTest` (the ledger check before and
  after the replay).
