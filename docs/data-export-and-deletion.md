# Data export and account deletion

The two rights a person has over their data (LGPD): taking a copy of it and deleting it. The `exports` module prepares the archive of an account's data; `accounts` drives the deletion of an account through every module and keeps the ledger of deleted accounts outside the backups. This file gives the routes, the archive's content, the deletion's steps and its rollback rules.

## Export my data

_`exports`, public contract 1.76.0, migration V62_

LGPD's right to data
portability: on the Account page the user asks for one ZIP archive of what they put in. A module of its own, because
it reads four modules at once (`artifacts` already uses `conversations`, so neither `accounts` nor `artifacts` could
hold it without a cycle): `exports` may use `shared`, `vault`, `library`, `artifacts`, `conversations`, `materials`,
`accounts`, `knowledge` and `scope` (each `:: service`), and nothing uses it, so there is no
cycle.

- **Routes** (under `LibraryOwnerFilter`, so the owner is the session's account; every answer `no-store`):
  `POST /api/v1/account/export` (body optional `{language: pt-BR|en}`, the README's; 202 with the export),
  `GET /api/v1/account/export` (the export, or `request.not_found` when there is none) and
  `GET /api/v1/account/exports/{id}/file` (the archive). The export is `DataExport` `{id, state, requestedAt,
  readyAt, expiresAt, sizeBytes}`, `state` `preparing`, `ready` or `failed`, `readyAt` and `sizeBytes` null until
  ready. A language not offered is `request.invalid` (400).
- **Lifecycle** (`DataExports`, table `data_export`: at most one row per owner, ids, a state, sizes and times only,
  through JDBC). A request with no export starts one `preparing`; while one is `preparing` it is answered as it is;
  a `ready` or `failed` one is replaced, its file and row removed first. After the commit a one-shot pass runs at
  once on the export's own thread (`DataExportSweepSchedule`, never the shared task scheduler: a large archive takes a
  while), and the sweep runs at the start and every `GMSHIELD_EXPORT_SWEEP_EVERY` (1 min): it passes every export still
  `preparing` (a restart, a failure) and removes, file then row, every export `GMSHIELD_EXPORT_KEEP_FOR` (24 h) after
  it was asked for, whatever its state. A pass records a new file id, removes the file of an earlier pass (the partial
  archive of a backend that stopped in it), writes the archive, then marks the export `ready` with its size; a read
  that fails marks it `failed` and keeps no file. Two passes of one export never run at once in this backend.
- **Writing and reading** (`ExportArchive`, `PieceOutputStream`): the ZIP is written into a stream that stores
  encrypted 4 MiB pieces through `FileStore` as it fills, so memory holds one piece plus the deflater, whatever the
  library's size; every list is read a page at a time. While it writes it keeps the system list and ids, nothing else
  (the systems' and campaigns' fields, each artifact's folder and the version numbers written there, the ids of the
  corrected records written, and an account's Shield names when it has rolls); the system list and the record ids
  grow with the library. The archive is read
  back piece by piece as a material's original is ([materials.md](materials.md)) (`DataExportIntegrationTest` writes and serves 320 MiB in the 512 MiB
  test heap). The download is an attachment `gmshield-export-<date it was asked for>.zip` with `Content-Length`,
  `application/zip`, `no-store` and `nosniff`; no `Range`. Once the whole archive was written to the client, the file
  and then the row go: a second download is `request.not_found`. A download cut part-way removes nothing.
- **What the archive holds**, all read as the owner: `LEIA-ME.md` (`README.md` in English) describing each file and
  naming every material with whether its original can be downloaded ("Baixar original": originals are never
  in the archive); `artifacts/<campaign>/<artifact>/v<n>.md`, each version of each artifact as the Markdown export of
  one artifact writes it (`artifacts.service.ArtifactMarkdown`, not `ArtifactExports` and its gate), the folder names
  made safe (NFC, no character a file system refuses, at most 60 code points, no Windows device name) and unique
  (`Name (2)`); `artifacts.json` (every artifact the account owns, Shield notes included and none shared into a
  campaign, with every version oldest first: fields, content, date and file; its campaign, system, Shield,
  references and `overrides`, the record it overrides `{id, name}` or null, through
  `RecordRelations.overrides` and `mark`), `conversations.json` (every conversation of every campaign, archived ones
  too, with all its turns oldest first through `Conversations.turnPage`, dismissed ones marked: question, answer text,
  references as stored, quotes from books included, `bookmarked` for a saved answer and `savedAt`, when it
  was saved (the turn's `bookmarked_at`) or null),
  `materials.json` (`MaterialExports`: name, state, kind, format, size, systems and
  campaign, and the original's format and size or null) and `rolls.json` (`Rolls.everyRoll`: every stored roll of a
  live Shield, with its Shield, campaign and system). UTF-8 JSON, each one list (empty for none), ids, ISO 8601 dates,
  systems and campaigns named. Never extracted page text, passages, index data or another account's item.
- **What the user typed in** (`ExportLibraryFiles`, for LGPD portability; no contract change, no
  migration): `account.json`, one object from `Accounts.byId` (an owner with no account fails the pass; username,
  email, `signInMethods` `password` and/or `google`, tier, the stored language and theme or null; never a password
  hash, a Google id, a seal or a key); `systems.json` (every system with name, edition and description, its record
  types approved from a proposal, never a core type, through `Ontology.recordTypes`: id, name, key and
  `origin.material` `{id, name}` or null once the material is gone; its terms through `Terms.terms`: name, definition,
  aliases and origin); `campaigns.json` (every campaign, archived ones included: system, `archived`, `partySize`,
  `partyLevel`, and `scope` from `CampaignScopes.settings`: the three tiers, `modelKnowledge` and `materialsOff`
  `[{id, name}]`); `records.json` (`Records.corrected`, a page by id of the system's live records whose `corrected_at`
  is set: name, type and fields as corrected, `extractedType` (the type first read), `correctedAt` and where it was
  read from; a record of a material two systems share goes once, under the first in the systems list, newest first).
- **Not in the archive** (the README says so too): sessions, sign-in history, the security log (audit entries), the
  acceptance of the terms, ontology proposals still pending and the model's advice on them, rule and balance check results, search history, extracted
  page text and passages, records read from books and never corrected, and the originals (downloaded from each
  material's page). A conversation's running summary (`conversation.summary`, V77,
  [conversations.md](conversations.md#a-running-summary-of-a-chats-older-turns)) is not in it either, as rule check
  results are not: it is a model's text derived from the turns, and every turn it was made from is in
  `conversations.json`.
- Lines `export.requested`, `export.ready` (sizes, piece count and counts by kind, systems, campaigns
  and records included), `export.failed`,
  `export.failure_not_recorded`, `export.partial_removed`, `export.pass_deferred`, `export.not_scheduled`,
  `export.sweep_failed`, `export.delivered`, `export.removal_deferred`, `export.download_aborted`,
  `export.download_cut`, `export.expired` carry ids, counts and sizes only. No mail is sent when an export is ready.
  A `HEAD` on the file route answers the headers only and removes nothing.
- `CrossOwnerAuditFlowTest` has a row for `GET /api/v1/account/exports/{id}/file`: B gets A's ready export as a
  random id; A's one download at the end proves it was live (the route is `CONSUMED`: the owner never reads it
  before).
- The account deletion's handler (`ExportsDeletion`) removes the account's export, its file
  (`FileStore.deleteFile`, idempotent) and then its `data_export` row.
- Rolling back past V62: `drop table data_export;` with the backend stopped (an export's file then stays under its
  owner in the file store until removed by hand). Deploy order: the backend first, then the frontend (its minimum
  public contract becomes 1.76.0). The worker does not change.

## Delete my account

_`accounts` with every module, public contract 1.77.0, internal contract 1.31.0, migration V63_

LGPD's right to erasure: no grace period, no undo, no mail.

- **Routes** (every answer `no-store`, problem details). `GET /api/v1/account/deletion` (under `LibraryOwnerFilter`)
  answers `AccountDeletionCounts` `{systems, campaigns, materials, artifacts, conversations, rolls}` for the dialog:
  the live systems, their campaigns (archived ones included), the materials that show (current version not
  `discarded`), the live artifacts and the conversations of those campaigns, and every stored roll
  (`SystemDeletion.previewAccount`, each module counting its part). `DELETE /api/v1/account` answers 204, or 403
  `session.reauthentication_required` when the session was signed in longer ago than `GMSHIELD_REAUTHENTICATION_WITHIN`
  (10 min; `Sessions.freshAccount` reads the session's `createdAt`, which a renewal keeps), and nothing changes then:
  the frontend signs the user in again, by password or Google. `CrossOwnerAuditFlowTest` checks that B's counts name
  none of A's items and that B's deletion leaves A's rows and counts as they were.
- **Confirmation** (`AccountDeletion.delete`), in one transaction as the account: it becomes `deleting` at the next
  seal version, its username, email and Google-id fingerprints replaced by its own id (16 bytes, as V22 frees a
  deleting system's name), so the username and the address are free at once and no lookup finds it; the deletion of
  kind `account` (target: the owner itself) is recorded, every other pending deletion of the owner marked done, and
  every handler prepares (`jobs` cancels every job of the owner, `exports` marks the export `failed` and waits for a
  pass of it still running); `account.deletion_requested` (`{sealVersion}`) is audited; and last the ledger's
  `pending` line is written and forced to disk. After the commit every session ends (`session.ended`, reason
  `account_deleted`) and the ledger's `confirmed` line is written. Sign-in and every session check already refuse a
  `deleting` account. Audit entries stay: they hold ids only.
- **The pass** (`SystemDeletion`, the AD-22 engine: the sweep at the start and every 10 min, one-shot passes, as the
  owner, every step safe to repeat). It prepares again (waiting for the claims of what it cancelled, and while another
  deletion of the owner is still in its pass here); then every handler removes all of the owner's rows of its module
  by JPQL bulk statements that name the owner (`shared.service.OwnedRows`, each module's own `*OwnerRows` store, a
  row's children first): `artifacts` (index rows and removals, copied references, shares, system scopes, versions),
  `conversations` (rule and balance checks, turns with their parts, searches, conversations, each with its running
  summary, which is a column of its row), `exports` (the export's
  file, then its row), `jobs` (every job but the account's index removal, with their outputs' rows), `knowledge`
  (records of every kind, tombstones included, relations, passage links, terms, record types, proposals and their advices), `limits`
  (`model_call_usage`), `materials` (every part of every version, uploads, index and record removals, versions,
  attachments, materials) and `scope` (settings and switches). Then every handler finishes (`finish`): `materials`
  creates one `index.owner_removal` job (`OwnerIndexRemovals`, ingestion lane, input `{owner}`), and the deletion waits
  and looks again every 30 s until a job of that kind is done (a job that failed after its attempts gets a new one at
  the next pass), then deletes those jobs. Then `library` deletes its own rows (rolls, Shields, campaigns, systems, the
  backfill's row and every other deletion row), the owner's folder of the file store goes (`FileStore.deleteOwner`),
  the data key is destroyed (`Vault.destroyDataKeys`, deleted in its own transaction and dropped from the cache), and
  last, in one transaction, the account row (`AccountRemoval`, which `accounts` implements; its confirmation link
  cascades) and the deletion row. Nothing writes for the owner after the key is gone: a pass that finds no key goes
  straight to that last transaction (`DataKeys.current` would silently make a new key). Everything ends within the
  24 hours, the index removal permitting.
- **The ledger** (`DeletionLedger`): `account-deletions.log` in `GMSHIELD_LEDGER_DIR`, the named volume
  `gmshield-backend-ledger` that the backups leave out. One line per step: the account's id, an ISO time and
  `pending` or `confirmed`; no name, no address. At each start `AccountDeletion.replay` makes each confirmed account
  that still exists and is not `deleting` (a restore brought it back) `deleting` again with its deletion recorded, as
  at a confirmation (`account.deletion_replayed`). A pending line alone is skipped while its account is `active` (its
  confirmation never committed) and completed with its `confirmed` line once the account is found `deleting` or gone.
  Outside test mode the backend refuses to start when the folder cannot be written; test mode writes it under
  `/var/lib/gmshield/ledger` too (`application-test-mode.yaml`), where the pipeline mounts the staging copy's volume.
- **Worker**: `index.owner_removal` deletes every point whose `owner` matches (worker README); the worker ships first.
- Lines `account.deleting`, `account.deletion_requested`, `account.deletion_refused`, `account.removed`,
  `account.ledger_appended`, `account.ledger_replayed`, `account.ledger_pending_skipped`,
  `account.deletion_replayed`, `library.account_deleting`, `library.deletion_postponed` (`reason`),
  `library.account_data_removed`, `library.account_deleted`, `vault.data_keys_destroyed`, `job.owner_cancelled`,
  `index.owner_removal_created` and each module's `*.deletion_removed` carry ids and counts only.
- `AccountDeletionIntegrationTest` runs a full account (a material with a running ingestion job and files, a
  conversation, an artifact, a roll, a ready export, a usage row) to zero rows in every table with an `owner_id`, no
  file, session, key or account, with a sign-up of the same username and address right after the confirmation, a pass
  stopped and run again, a failed index job, and the replay of a restored account; another account stays untouched.
- Rolling back past V63: let every pending `account` deletion finish first (V63's comment has the statement). Deploy
  order: the worker first, then the backend (its pipeline contract adds the `ledger` mount), then the frontend.
