# Library: owners, systems, campaigns, Shields and rolls

The `library` module holds what a GM organises: systems, campaigns, each campaign's Shields and the stored dice rolls. It also sets the rule every other feature module follows: each row belongs to one owner, and no query crosses owners. This file covers owner isolation and its audits, systems and campaigns with their recorded deletions, numbered pages of lists, Shields, rolls, the party's size and level, and the sample library.

## Library and its owner

_`library`, AD-11_

The library tables `system` and `campaign`
(`V4__library.sql`) each carry `owner_id`, mapped with Hibernate `@TenantId`: Hibernate fills it on insert
and filters every query by it, so another owner's row is never read. They are read and written only through
JPA entities and JPQL (also by id), never native SQL or `JdbcClient` (one exception: a stored roll's
insert, `on conflict do nothing` on the owner's key, which names the row's owner; every read stays JPQL).

- The owner comes from `shared.service.OwnerContext`, a `ScopedValue` bound for one piece of work and
  gone afterwards. Two places bind it: `accounts.web.LibraryOwnerFilter`, for every request to
  `/api/v1/systems/**`, `/api/v1/campaigns/**`, `/api/v1/uploads/**` and `/api/v1/materials/**`, from the session's account (`X-Session-Token`; no
  session: `session.required` before any controller), and `OwnerContext.callAs`, for work run as one
  owner (a first sign-in). Binding it inside bound work is refused. It never comes from a parameter or
  a body. `shared.data.OwnerTenantResolver` hands it to Hibernate; without an owner it throws, so no
  session opens and no query runs, and no tenant is ever a root.
- **Every JPA transaction needs an owner.** The JPA transaction manager is the application's only
  `PlatformTransactionManager`, and each transaction it begins (`TransactionTemplate`,
  `@Transactional`) opens a Hibernate session first, so without a bound owner it fails with
  `OwnerContext.NoOwnerException` before it starts, whether or not it touches a library table. Work
  with no owner (for example the backend's own job writes) must bind an owner with
  `OwnerContext.callAs` or run its JDBC writes under a separate JDBC transaction manager on its own
  connection, as `vault.data.JdbcDataKeyStore` does.
- Names are `bytea`, encrypted with `Binding("system"|"campaign", "name", id, owner)`. A system's
  `name_fingerprint` (NFC lower-case, trimmed) is unique per owner; a campaign names its system by
  `(owner_id, system_id)`, so it can never point at another owner's system.
- `POST /api/v1/sign-in/complete` (optional `language`, `pt-BR` | `en`) creates the account alone, run as the new
  account; the `language` field is still checked, and no longer used. Earlier releases also created a starter system
  and campaign in the same transaction ("Sistema sem nome" / "Primeira campanha", or "Untitled system" / "First
  campaign"); the first-run guidance now offers those names ([accounts.md](accounts.md#the-first-run-guidance)). The vault's data-key insert commits in its own
  transaction (`REQUIRES_NEW`, on its own connection), because a stored key is cached at once.
- `GET /api/v1/campaigns/current` (the owner's current campaign, with its system: see "Campaigns" below), `GET
  /api/v1/campaigns/{id}` and `GET /api/v1/systems/{id}`: another owner's id, an unknown id and a
  malformed id all answer the same `request.not_found` (404). Every answer is `no-store`.
- **The cross-owner audit.** `CrossOwnerAuditFlowTest` (unit flow, in-memory stores, part of
  `./gradlew check`) gives account A one item of every library kind (system, campaign and its scope settings, an
  ingested and accepted material with a superseded version, pages and pictures, an image set and its open uploads,
  conversations with a bookmarked, a dismissed and a waiting turn and a reference, a search). Account B then calls
  every public route that names an item by id with A's ids: each answer is `request.not_found` (404) with the same
  body as a random id (the trace id aside), also with B's own campaign or material beside A's version. Each body or
  header field that names an item (`campaignId`, `systemId`, `conversationId`, a search's `materialId`,
  `materialsOff`, a material's `belonging`, upload metadata and image-set `campaign`, `system`, `systems` and
  `material`, the `?system=` filters) answers exactly what a random id gets. Afterwards no compared row, job or
  offered message has changed, A reads every item back as it was, and B's lists hold none of A's ids.
  `CrossOwnerRouteGuardTest` reads `/v3/api-docs/public`: an operation whose path has a `{…}` parameter that is
  neither a row of the audit nor in its exemption list (with a reason) fails, naming its method and path, and so
  does a path outside `LibraryOwnerFilter.LIBRARY_ROUTES` that is not in its short list of session and sign-in
  paths; each covered operation is also refused with `session.required` without a session. A new route therefore
  ships with its row in the audit. The audit runs twice: on the in-memory twins of the stores in `./gradlew check`,
  and on PostgreSQL and Redis in `CrossOwnerAuditIntegrationTest` (`./gradlew integrationTest`), which shares the
  unit test's routes, probes and worlds through the test classes on the integration classpath. There, "nothing
  changed" is a dump of A's and B's rows in the tables with an `owner_id` column (a new one is covered without
  editing the test; `account` and `audit_entry` have no such column and are not dumped) and each lane's whole work
  stream (`XRANGE`), compared before and after; a test changes one of A's rows through JDBC between two dumps to
  prove the comparison names it. A store that drops its `@TenantId` filter fails the audit; a JDBC store's
  `owner_id = :owner` filter is proved only where an audited route reaches that store before a `@TenantId` lookup
  refuses the id, which is not the case for `JdbcDeletionStore`'s reads. In memory, the compared tables are a
  hand-kept list in `InMemoryCrossOwnerAuditStores`.
- **Systems (public contract 1.17.0, migration V21).** The GM lists, creates and edits systems
  (deleting one is "Delete a system" below). A system is `{id, name, edition, description, version}`; `edition` and `description`
  are null when none was given.
  - Fields, counted in code points after trimming: name 1 to 120 (`request.system_name_invalid`, 400, params `min`
    and `max`), edition at most 60 (`request.system_edition_invalid`, params `max`), description at most 2,000
    (`request.system_description_invalid`, params `max`); a blank edition or description is none. Each is stored
    only encrypted, under its own field: `Binding("system", "name"|"edition"|"description", id, owner)`. Logs carry
    ids and the version only (`library.system_created`, `library.system_changed`).
  - Two systems of one owner are the same when name and edition match (decided by the owner, 2026-11-20): `name_fingerprint` is
    the fingerprint of the name's unique form alone when there is no edition (what every starter system already
    stores, so no row is rewritten), else of `uniqueForm(name) + U+0000 + uniqueForm(edition)`, recomputed on every
    edit. "D&D" 5.2.1 and "D&D" 2024 are two systems; "D&D" with no edition twice is not. A duplicate is
    `request.system_name_taken` (409): the service checks the fingerprint first, and a write that the key
    `system_owner_name_fingerprint_key` refuses anyway is the same 409 (the store turns it into a
    `LibraryConflict`, never the database's message).
  - `GET /api/v1/systems?cursor&limit`: `items` and `nextCursor`, newest first by id (encrypted names cannot be
    sorted in SQL), `limit` 1 to 50 (default 20); a bad limit or cursor is `request.invalid` (400). `POST
    /api/v1/systems` `{name, edition?, description?}` answers 201 with the system. `GET /api/v1/systems/{id}` answers
    every field.
  - `PATCH /api/v1/systems/{id}` `{version, name?, edition?, description?}`: an absent or null field is unchanged,
    a blank edition or description removes it. `version` is the row's (`system.version`, Hibernate `@Version`,
    starting at 0): one that is not the row's is `request.stale_version` (409) and changes nothing, as is an update
    that a concurrent edit beats at the database. It answers the system with its version raised by one. A missing or
    negative version is `request.invalid`.
  - `GET /api/v1/campaigns?system=&cursor&limit`: the system's campaigns, newest first (`system` is
    optional, see "Campaigns" below). `GET /api/v1/materials?state=...&system=` (`materials`) keeps only the materials
    attached to the system (`material_system`) or whose campaign is one of its campaigns
    (`Library.campaignIdsOf`). An unknown, foreign or malformed id answers `request.not_found` (404) on GET, PATCH
    and in `?system=` alike.
  - `V21__system_details.sql` adds `system.edition bytea`, `system.description bytea` and `system.version bigint not
    null default 0`. Additive: the previous release neither reads nor writes them, so rolling back is safe. What
    users see after a rollback: two editions of one game show as two systems with the same name, descriptions are
    not shown. (The old release has no route that creates a system, so it cannot add a same-name system without an
    edition; only a new account's starter system is created there.)
  - Deploy order: the backend first, then the frontend (its minimum public contract becomes 1.17.0). The worker does
    not change.
- **Delete a system (public contract 1.18.0, migration V22, AD-22).** A recorded process that
  resumes after a restart (`library.service.SystemDeletion`). What goes: the system, its campaigns, their
  conversations, and every material attached to one of its campaigns or to this system and no other. A material also
  attached to another system stays and only loses this attachment. Deleting the system that holds the GM's only
  campaign is allowed: there is then no current campaign (`GET /api/v1/campaigns/current` is 404). No undo.
  - `GET /api/v1/systems/{id}/deletion` answers `{campaigns, conversations, materials}`, what the confirmation
    dialog names; each module counts its own part (materials: those that go whose newest version is not discarded).
  - `DELETE /api/v1/systems/{id}` answers 202 with no body. In one transaction: `system.state` becomes `deleting`
    (and `name_fingerprint` becomes the system's id, so the name and edition are free at once); each module's
    `SystemDeletionHandler.prepare` cancels the jobs of what goes (ingestion steps and index changes of its
    materials' versions, the `question.answer` jobs of its campaigns' turns), after locking them and reading when
    their claims lapse (`Jobs.claimLapse`), and every version of a material that goes becomes `discarded`, so it
    leaves every list and scope at once; a `deletion` row records owner, kind `system`, target and `not_before`
    (the latest claim lapse, or now).
  - From that commit the system and its campaigns are `request.not_found` everywhere: the system list, GET, PATCH,
    DELETE and `/deletion`, `?system=`, `GET /api/v1/campaigns/{id}`, the current campaign and every question and
    conversation read that goes through it. Another owner's system is the same 404 on both routes.
  - Removal runs at `not_before` (an index change already running may write points until its claim lapses, at most
    `GMSHIELD_JOB_CLAIM_LAPSE` after its last renewal): a one-shot pass scheduled after the commit, and
    `SystemDeletion.sweep` at the start and every `GMSHIELD_SYSTEM_DELETION_SWEEP_EVERY` (10 min) for whatever is
    due, each pass as the owner (`OwnerContext.callAs`). A pass collects what goes again and prepares it again (an
    upload that completed during the wait, a question asked as the system went); when that cancels a running job,
    `not_before` moves and the pass stops. Then `materials` starts one `index.removal` per version unless it has one
    (the version locked, so never two), runs the discard's `VersionRemoval`, removes the pieces of its files and
    uploads, then every row of the version (page views, passages, outline, page ranges, `version_file`, `upload`,
    `ingestion_step`, `index_change`) and the version, then the material with its `material_system` rows; and
    detaches the materials that stay. `conversations` deletes each conversation's turns with their references and
    event batches, then the conversation (`model_call_usage` stays: it names jobs only). Last, one transaction
    deletes the campaigns and the system and sets `deletion.done_at`. Every step is safe to repeat; a pass that
    fails (logged `library.deletion_deferred` with its error type) leaves the row for the next one.
  - `deletion` is not a library table (AD-7): ids and times only, read and written with `JdbcClient` (joined to the
    owner's transaction), without `@TenantId`; the sweep's list alone reads across owners. The handler interface
    lives in `library.service`, so `library` still depends on `shared` and `vault` only.
  - `V22__system_deletion.sql` adds `system.state text not null default 'ready'` (check `ready|deleting`) and the
    `deletion` table. Additive: the previous release neither reads nor writes them. Rolling back while a deletion
    is pending shows the system again, with whatever its removal has not removed yet, under its id as fingerprint
    (its name can then be taken twice). Rolling forward again finishes every deletion left pending (system `deleting`,
    `deletion.done_at` null) at the first sweep, with whatever the GM added to that system meanwhile. To keep such a
    system, cancel its deletion before rolling back: `update deletion set done_at = now() where target_id = '<id>'`
    and `update system set state = 'ready' where id = '<id>'` (its `name_fingerprint` stays the system's id, so the
    same name and edition can be created again).
  - Deploy order: the backend first, then the frontend (its minimum public contract becomes 1.18.0). The worker does
    not change: `index.removal` per version already exists.
- **Campaigns (public contract 1.19.0, migration V23).** The GM lists, creates, renames, archives,
  restores and chooses campaigns (deleting one is "Delete a campaign" below). A campaign is `{id, name, system, archived, version}`;
  a list item is `{id, name, system: {id, name, edition}, archived}`.
  - Name: 1 to 120 code points after trimming (`request.campaign_name_invalid`, 400, params `min` and `max`), stored
    only encrypted (`Binding("campaign", "name", id, owner)`). Its system is set at creation and never changes. A new
    campaign starts with the starting scope (`ScopeSettings.STARTING`, which the resolver already reads for every
    campaign; a campaign's own scope is stored once the GM changes it, [scope.md](scope.md#a-closed-scope-across-three-tiers)).
  - **Unique per system** (decided by the owner, 2026-11-20): `campaign.name_fingerprint` is the fingerprint of the name's unique
    form (as a system's, under `campaign`/`name`), unique on `(owner_id, system_id, name_fingerprint)`
    (`campaign_owner_system_name_fingerprint_key`). A duplicate on POST or PATCH is `request.campaign_name_taken`
    (409); the service checks first and a write the key refuses anyway is the same 409. The same name in another
    system is fine. An archived campaign keeps its name, so its name stays taken until it is renamed or deleted. A first sign-in stores the starter campaign's fingerprint.
  - **Rows from before V23** have no fingerprint (SQL cannot compute a keyed one, and the key ignores nulls). V23
    lists their owners in `campaign_fingerprint_backfill` (owner ids only, not a library table); once the application
    is ready, `library.service.CampaignFingerprints` fills each listed owner's rows as that owner (decrypt, then
    fingerprint, through JPA), then removes the owner (`JdbcClient`). Repeatable: a start with nobody listed does
    nothing, an owner whose fill fails stays for the next start (`library.campaign_fingerprints_failed`), and a row
    whose name another campaign of its system already holds keeps none (`library.campaign_fingerprint_duplicate`).
    Until then a create or a rename also compares the name with the system's campaigns that have no fingerprint.
    Switched off by `gmshield.library.campaign-fingerprints.enabled=false` (the unit tests).
  - `GET /api/v1/campaigns?system=&archived=&cursor&limit`: every campaign of the owner's ready systems, or the
    system's only; `archived=false` (the default) leaves archived ones out, `archived=true` lists only them; newest
    first by id; a bad `archived`, limit or cursor is `request.invalid` (400). An unknown, foreign or malformed
    `system` is `request.not_found`. The system page's campaigns are this list with `system`.
  - `POST /api/v1/campaigns` `{name, systemId}` answers 201 with the campaign, which becomes the current one. An
    unknown, foreign, malformed or deleting system is 404; no `systemId` is `request.invalid`.
  - `PATCH /api/v1/campaigns/{id}` `{version, name?, archived?}`: renames, archives (`archived: true`) or restores
    (`false`) on the row's `version` (Hibernate `@Version`, from 0); a stale one is `request.stale_version` (409) and
    changes nothing, and neither `name` nor `archived` is `request.invalid` (400). Without a name the stored name and
    fingerprint stay as they are (no uniqueness check), so a row from before V23 is archived and restored as it is. Archiving keeps every row and sets `archived_at`: the campaign leaves the lists, the switcher and
    the current position, still opens by id (`GET /api/v1/campaigns/{id}`, its conversation, stored references,
    questions asked on it) and can be restored. Archive and restore are reversible, so the frontend asks no
    confirmation. Logs: `library.campaign_created`, `library.campaign_changed` (ids, version, archived).
  - **Current campaign:** `PUT /api/v1/campaigns/current` `{campaignId}` sets the campaign's `chosen_at` and answers
    it (200); an archived, foreign, unknown or malformed id is 404 `request.not_found`, and nothing changes. It does
    not raise the version (`@OptimisticLock(excluded = true)`), so a switch never makes an open rename stale. The
    current campaign is the ready, not archived campaign with the latest `chosen_at`, else the oldest (created
    first, then the smallest id); none when there is none (`GET .../current` and `GET /api/v1/conversations/current`
    are then 404, which the frontend shows as the composer disabled). Archiving clears `chosen_at`, so archiving or
    deleting the chosen campaign falls back by itself and a restored campaign does not come back as current. Nothing
    about the current campaign is kept in the browser.
  - `GET /api/v1/campaigns/{id}/conversation` (`conversations`) answers `{id, questions}`: the campaign's one
    conversation and its turn count; 404 when it has none or the campaign is not the owner's.
  - A system's deletion still counts and removes its archived campaigns (`campaignIdsOf` and the deletion's own reads
    ignore the archive).
  - `V23__campaign_management.sql` adds `campaign.version bigint not null default 0`, `archived_at`, `chosen_at`,
    `name_fingerprint bytea`, the key, and `campaign_fingerprint_backfill`. Additive: the previous release neither
    reads nor writes them. What users see after a rollback: archived campaigns show again, the current campaign is
    the oldest again, and a starter made meanwhile has no fingerprint (filled at the next roll forward only when its
    owner is listed; otherwise it is still compared by name on every create and rename).
  - Deploy order: the backend first, then the frontend (its minimum public contract becomes 1.19.0). The worker does
    not change.
- **Delete a campaign (public contract 1.20.0, migration V24, AD-22).** The recorded, resumable
  deletion of a system (above), extended to a `deletion` row of kind `campaign`: the same `SystemDeletion` process,
  sweep and one-shot passes, the row's kind choosing what is collected and what `library` removes last. What goes:
  the campaign, its conversation (turns, event batches, references) and every material attached to it
  (`material.campaign_id`); nothing of its system or of the other campaigns. An archived campaign, the current one
  and the GM's last one can all be deleted; the current campaign then falls back (the rule under "Campaigns" above), or there is none
  (the composer disabled). No undo.
  - `GET /api/v1/campaigns/{id}/deletion` answers `{conversations, materials}` (materials whose newest version is
    not discarded), what the confirmation dialog names.
  - `DELETE /api/v1/campaigns/{id}` answers 202 with no body. In one transaction: `campaign.state` becomes
    `deleting` (the row locked first; `name_fingerprint` becomes the campaign's id, so the name is free in its
    system at once); each handler's `prepare` runs with `Going(null, [campaign])` (no system part: `materials` takes
    the campaign's materials alone and detaches nothing; `conversations` cancels the campaign's answer jobs); a
    `deletion` row records owner, kind `campaign`, target and `not_before` (the latest claim lapse, or now). Logs:
    `library.campaign_deleting`, then `library.campaign_deleted` (ids and times only).
  - From that commit the campaign is `request.not_found` to every read and write that goes through `library`: the
    lists (and the switcher), GET, PATCH, DELETE and `/deletion`, `PUT .../current`, the current campaign, its
    conversation, questions asked on it, uploads naming it. A system's preview no longer counts it. Reads by turn id
    (a turn, its stop, events and references) still answer until the removal, as for a system (3.1 B, finding V4).
  - Removal at `not_before`, per owner, as for a system: materials (one `index.removal` per version, never two,
    `VersionRemoval`, files, rows), the conversation, then the campaign row and `deletion.done_at`. Each pass
    collects again, so an upload that lands during the wait goes too.
  - A system deleted while one of its campaigns is deleting takes that campaign too (a system's deletion takes all
    its campaigns, deleting ones included); the campaign's own deletion then finds it gone and is marked done.
  - `V24__campaign_deletion.sql` adds `campaign.state text not null default 'ready'` (check `ready|deleting`) and
    lets `deletion.kind` be `campaign`. Additive: the previous release neither reads nor writes `campaign.state`.
    Rolling back while a campaign deletion is pending shows the campaign again, with whatever its removal has not
    removed yet, under its id as fingerprint; that release's sweep finds no system with the row's target and marks
    the row done, so after rolling forward again the campaign stays hidden (`deleting`, no pending row) with its
    remaining data. To finish it, reopen its row: `update deletion set done_at = null where kind = 'campaign' and
    target_id = '<id>'`. To keep it instead, in one transaction: `delete from deletion where kind = 'campaign' and
    target_id = '<id>'` (else a later delete of it is refused by `deletion_owner_target_key`), `update campaign set
    state = 'ready', name_fingerprint = null where id = '<id>'` (its fingerprint is still its own id, which protects
    no name), and `insert into campaign_fingerprint_backfill (owner_id) select owner_id from campaign where id =
    '<id>' on conflict do nothing`; the next start fills its fingerprint. If another campaign of its system took its
    name meanwhile, rename that one in the app first: otherwise the fill leaves this campaign without a fingerprint
    (`library.campaign_fingerprint_duplicate`) and two campaigns share the name.
  - Deploy order: the backend first, then the frontend (its minimum public contract becomes 1.20.0). The worker does
    not change.
- JPA settings (`application.yaml`): the dialect is given and Hibernate never reads the database's
  metadata at start, `ddl-auto: none` (the schema is Flyway's), `open-in-view: false`. The unit tests
  start without a database and use in-memory stores (`@Primary`).
- Warm-up at start (2026-12-01): Hibernate prepares a query on its first use, and the first page after a start asked
  for campaigns, systems, the current conversation and materials at once and waited 3 to 4 s, past the frontend's
  2 s limit. `library.service.LibraryWarmUp`, `materials.service.MaterialsWarmUp` and
  `conversations.service.ConversationsWarmUp` run those reads once before the web server opens its port
  (`SmartInitializingSingleton`), for a random owner that holds nothing, so nothing is found or written; the
  conversations' stops at the missing campaign, so its scope reads wait for the first real request. Each logs
  `warm_up.done` with `module` and `ms`, or `warm_up.failed` with the failure's class, and never fails the start (it
  delays it, about 1.4 s in all on the temporary stack). Measured there on 2026-12-01: the first page after a start
  went from 3.0-3.8 s per library request to 0.2-0.35 s.
  `gmshield.<module>.warm-up.enabled=false` switches one off (the unit tests).

## Numbered pages

_`library`, `materials`, public contract 1.22.0_

The three lists (`GET /api/v1/materials`,
`/api/v1/systems`, `/api/v1/campaigns`) name `total`, how many items the list has in all for the same filters
(`state` and `system`; `system` and `archived`), and take `offset` (0 to 100000, default 0): how many of the newest to
skip, so a client shows page 3 with one call instead of reading two pages by cursor first.

- A page starts after a `cursor` or at an `offset`, never both: an `offset` above 0 with a `cursor`, or one outside
  its range, is `request.invalid` (400). An offset past the end is an empty page that still names the total.
- The total is a `count` of the same query the list reads, in constant JPQL texts (`JpaLibraryStore.SYSTEM_COUNT` and
  the four campaign counts; `JpaMaterialStore.NEWEST_COUNT` and the two attached counts). The materials total counts
  a material whose every place is being deleted, which a page leaves out, until that deletion is done.
- No migration, and the worker does not change. Deploy order: the backend first, then a frontend whose minimum public
  contract is 1.22.0. A frontend on 1.21.0 keeps working: it ignores `total` and never sends `offset`.

## Shields in a campaign

_`library`, public contracts 1.55.0 and 1.56.0, migration V53_

A Shield (Escudo do
Mestre) is the GM's private space in a campaign, for notes ([artifacts.md](artifacts.md#notes-in-a-shield)) and dice ([Keep the rolls](#keep-the-rolls)).

- **V53** `shield` (id, owner, campaign, `name` and `name_fingerprint` both null or both set, `version`, created).
  Keys: (owner, id); (owner, campaign) to `campaign` with no cascade; unique (campaign, name fingerprint); and the
  partial unique index `shield_campaign_unnamed_key` (one unnamed Shield per campaign). It backfills one unnamed
  Shield (`uuidv7()`) per existing campaign. The migration's header has the way back (drop the table before running
  the previous release, whose campaign deletion would fail on the key). Warning: that drop deletes every Shield of
  every account for good, the typed names with them; back the table up first if they must come back.
- **Every campaign has one.** `createCampaign` inserts the campaign's first Shield, unnamed,
  in the campaign's transaction. A campaign the previous release created after V53 gets it when its Shields are
  listed (`Shields.shields`): the insert runs in its own transaction, and when another list won the race the partial
  index refuses it (`LibraryConflict.UNNAMED_SHIELD_TAKEN`) and the list reads again. The frontend shows an unnamed
  Shield as "Escudo do Mestre" / "GM's Shield".
- **Rules** (`library.service.Shields`). A typed name is 1 to 120 code points after trimming
  (`request.shield_name_invalid`, 400), encrypted only through the vault (`Binding("shield", "name", id, owner)`) and
  unique within the campaign by the keyed fingerprint of its `uniqueForm` (`request.shield_name_taken`, 409). A
  rename names its version (`request.stale_version`, 409). Another owner's campaign or Shield, an unknown or malformed
  id, a Shield of another campaign and a campaign being deleted are all `request.not_found`.
- **API** (`ShieldController`, all `no-store`): `GET /api/v1/campaigns/{id}/shields` (oldest first, `limit`, `cursor`
  or `offset`, `total`), `POST` (201), `GET` and `PATCH .../shields/{shieldId}` (`{version, name}`). Each `Shield` is
  `{id, name or null, version}`. Each route is a row of the cross-owner audit.
- **Deletion.** A campaign's or a system's deletion removes the campaigns' Shields (`LibraryStore.deleteShieldsOf`) in
  the transaction that removes the campaign rows, before them.
- **Deleting one Shield (contract 1.56.0).** `GET .../shields/{shieldId}/deletion` answers
  `ShieldDeletion{notes, rolls, last}`: the counts are of its notes and rolls, and `last`
  is true when the campaign has exactly one Shield. `DELETE .../shields/{shieldId}` deletes it through the recorded, resumable process (202, no body; described in
  [artifacts.md](artifacts.md#move-a-note-and-delete-a-shield-with-its-notes)) and refuses the campaign's only Shield with
  `request.last_shield` (409), changing nothing.
  `Shields.deleteShield` locks the campaign's row first
  (`LibraryStore.lockCampaign`, JPQL `PESSIMISTIC_WRITE`; the in-memory store holds a lock until the transaction
  ends), then counts, so two deletions at once leave one Shield (one success, one 409). Not found is as above on both
  routes, an already deleted Shield included; both are rows of the cross-owner audit.
- Log lines (ids and versions only): `library.shield_created`, `library.shield_renamed`, `library.shield_deleted`,
  `library.first_shield_created`, `library.first_shield_raced`. Deploy order: backend, then frontend (the 1.54.0
  frontend shows no Shields; the 1.55.0 frontend cannot delete one). Internal contract and worker unchanged.

## Keep the rolls

_`library`, AD-31, public contract 1.59.0, migration V56_

The browser draws the
dice and sends every roll; the backend checks it, keeps it once by the browser's key and lists it on
every device. It never rolls and never edits a roll.

- **V56** `roll` (id, owner, Shield, `roll_key`, `content`, `rolled_at`, created). Keys: (owner, id); unique (owner,
  `roll_key`); (owner, Shield) to `shield` with no cascade (as V54's note key). The index (owner, Shield, `rolled_at`
  desc, id desc) serves the log. The migration's header has the way back (drop the table; it deletes every stored
  roll for good).
- **Rules** (`library.service.Rolls`, `DiceFormula`). A roll is stored only when its formula reads under the
  frontend's `src/dice.ts` grammar (`DiceFormula`, a Java copy with JavaScript's `\s` as white space), its results are
  its dice in order (one per die, each from 1 to its sides: `2d6-1d4` takes three), its label is at most 80 code
  points after trimming (blank for none) and `rolledAt` is at most 5 minutes ahead of the server clock; otherwise
  `request.roll_invalid` (400, `params.labelMax`). The total is computed here. The formula, the results and the label
  are one vault ciphertext (`Binding("roll", "content", id, owner)`); `rolled_at` stays plain.
- **Any die from d2 to d1000 (2026-12-10, public contract 1.94.0).** The owner asked for non-standard dice such as d2
  and d3. `DiceFormula` takes S as any whole number from 2 to 1000 (`MIN_SIDES`, `MAX_SIDES`), no longer only 4, 6,
  8, 10, 12, 20 and 100; a result may now be up to 1000 (the `Roll` and `NewRoll` schemas). The number of terms was
  never capped, so "2d12+5+4d6+1d8+1d6" was already read; a test now holds it. A term may also be a product
  ("2d6*3", "1d4*1d6": `Term(sign, factors)`, `Factor`): multiplication before addition and subtraction, no
  parentheses, a dice group worth the sum of its dice. The largest total a formula could reach is at most one
  billion (`MAX_TOTAL`), checked as each product grows, so nothing overflows. No migration: a roll's formula and
  results are inside its ciphertext. Deploy order: the backend first, then the frontend (which requires 1.94.0).
  By "Understood in one release, written in the next", this release understands the new dice and the frontend
  released after it writes them. A backend rolled back past it cannot read a stored roll of a new die or of a formula with `*`
  (`library.roll_unreadable` when the log or the data export opens it): before such a rollback, clear the rolls of
  the Shields that hold one, or roll forward again.
- **Exactly once.** A key the owner holds in that Shield answers 200 with the stored roll; in another of the owner's
  Shields, `request.roll_key_taken` (409). The insert is the library's one native statement
  (`insert ... on conflict (owner_id, roll_key) do nothing`, as `JdbcDeletionStore.insertIfAbsent`), then the row is
  read back, so a concurrent repeat is never a 500. Writes find the Shield through `Shields#lockedShield` (the
  campaign's row lock that a Shield's deletion takes).
- **API** (`RollController`, all `no-store`, every route a row of the cross-owner audit):
  `POST /api/v1/campaigns/{id}/shields/{shieldId}/rolls` `{key, formula, results, label?, rolledAt}` (201 or 200,
  `Roll{id, key, formula, results, total, label, rolledAt}`), `GET` on the same path (newest first by `rolledAt`, then
  id; `limit`, `cursor`; `RollPage{items, nextCursor, total}`; a cleared cursor gives an empty page) and `DELETE`
  (clears the Shield's rolls, 204). A malformed body (not an object, a key missing or not a UUID) is
  `request.invalid`. Another owner's, a deleting Shield and a campaign being deleted are `request.not_found`.
- **Deletion.** `ShieldDeletion.rolls` counts the Shield's stored rolls. `LibraryStore.deleteDeletingShield` and
  `deleteShieldsOf` remove the rolls before the Shield rows, so a Shield's, a campaign's and a system's deletion
  remove them. A roll never goes to the worker, the index, search, answers or a scope, and is part of the data
  export (`rolls.json`, [data-export-and-deletion.md](data-export-and-deletion.md#export-my-data)).
- Log lines (ids and counts only): `library.roll_kept` (`created`), `library.rolls_cleared` (`count`). Deploy order:
  backend, then frontend (the 1.58.0 frontend stores no roll). Internal contract and worker unchanged.

### The account id for pending rolls

_public contract 1.60.0_

`GET /api/v1/me` adds the account's `id` (required), which the browser
keys its pending rolls with (`gmshield:rolls:{accountId}:{shieldId}` in its storage, AD-31). Nothing else changes
here: the roll routes, the migrations, the internal contract and the worker stay as they are. Deploy order:
backend, then frontend (the 1.59.0 frontend ignores the extra field).

## The party's size and level

_`library`, `conversations`, public contract 1.61.0, internal contract 1.28.0, migration V57_

A campaign stores an optional party size (1 to `Library.PARTY_SIZE_MAX` = 20) and party
level (1 to `Library.PARTY_LEVEL_MAX` = 999: no system-shaped cap, since homebrew goes past 20; the ceiling only
catches garbage), each a vault ciphertext of its decimal text (`Binding("campaign", "party_size"|"party_level", id,
owner)`), null while not set. `Campaign` (read, PATCH, current, create) gains nullable `partySize` and `partyLevel`.

- `PUT /api/v1/campaigns/{id}/party` `{version, size|null, level|null}` replaces both (null or absent clears) and
  answers the `Campaign`, its version raised by one (a party change makes an open rename stale, as a rename does). A
  value that is not a whole number in its range (a fraction, a string, a boolean...) is `request.party_size_invalid`
  or `request.party_level_invalid` (400, params `min` and `max`); a stale version `request.stale_version` (409);
  another owner's, an unknown or a deleting campaign `request.not_found`. Nothing changes then. The route is a row of
  the cross-owner audit.
- A new turn freezes the campaign's values in `turn.party_size` and `turn.party_level` (`Binding("turn", same field,
  turnId, owner)`), as V17/V27 froze the scope switches, so a change applies from the next question; a turn from
  before V57 reads as not set. `AnswerJobs.input` (and so `DraftJobs.input`) adds `party: {size?, level?}`, each value
  only when set and the key only when either is: campaign data for the model, never account data. A worker before
  1.28.0 ignores the unknown key.
- Log lines: `library.campaign_party_changed` (`version`, and whether each value is set), and
  `conversation.turn_recorded` adds `partySize`/`partyLevel` (booleans). Deploy order: worker, backend, frontend.

## The sample library

_`scope`, `library`, `materials`, `accounts`, `administration`, V71, public contract 1.89.0, internal contract 1.32.0_

Any signed-in account can ask questions over the D&D SRD 5.2.1 (CC-BY-4.0)
without uploading anything, read-only.

- **Reserved account:** `accounts.service.ReservedAccount` creates it once (tier `reserved`, active and confirmed, the
  username `gmshield-exemplo` and the address `biblioteca-exemplo@gmshield.invalid`, with the id's first eight hex
  digits added to both when either is taken). V71 lets only that tier have neither a Google id nor a password, and
  never either (`account_credential_check`), and allows one such account (`account_one_reserved`). Every look-up by
  username or address leaves it out, so a password sign-in or a recovery request with its username or address answers
  as for an unknown account and mails nothing. It is never an administrator, and the account lists, the allowlist and
  the incident mail leave it out; its jobs may use every model tier (`ModelSettings.FULL`). It owns the sample
  library's system, named by the one row of `sample_library` (owner, system).
- **Setup:** `POST /api/v1/administration/sample-library` (administrators only; anyone else 404), the PDF as the
  `application/pdf` body: `request.invalid` (400) for an empty body, one that is not a PDF (`%PDF-`), or one whose
  Content-Length or length is over 90 MiB. It ensures the reserved account and its system "D&D SRD 5.2.1" (5.2.1),
  then (`administration.service.SampleLibrarySetUp`, implemented by `materials.SampleLibraryIntake`, so
  `administration` never reads library content, AD-30) takes the file in as the reserved account's upload (kind
  `rulebook`, language `en`), marked in `sample_library_file` by the keyed fingerprint of its SHA-256. When that
  version reaches review, `materials.SampleAcceptance` accepts it and `knowledge.SampleReview` approves its pending
  proposals: there is no review step. The same file again stores nothing (`created` false) and asks for its review
  again. Answers `{systemId, materialId, versionId, state, created}`; audited as `sample_library.set_up` (ids, state
  and size only). The pipeline's `python3 -m gmshield_ci sample-library --file <pdf>` calls it on roberto-server.
- **Opening:** `POST /api/v1/sample-library` (`{language}` optional) creates once, in the caller's own library, a
  system "D&D SRD 5.2.1 (exemplo)" (or "(sample)") and a campaign in it, both with `sample` true (V71's
  `system_one_sample`, `campaign_one_sample`), and chooses the campaign; later it chooses that campaign again. Answers
  `{campaignId, systemId}`; `request.sample_unavailable` (409) while the library has no ready material, and nothing is
  created. `System`, `SystemSummary`, `Campaign` and `CampaignSummary` carry `sample`.
- **Reading:** the sample campaign's system tier is the reserved system's ready sources. `scope.service.Scopes` reads
  them as the reserved owner (`OwnerContext.callAsSampleOwner`, which only `scope` and `shared` may call) in a
  read-only transaction of its own (REQUIRES_NEW), so Hibernate's tenant is the reserved owner there and the asker
  again afterwards. Passages, references, records, terms, removed versions and the reference and scope pages read
  across the two owners, never a third. The worker input's system tier carries `owner` and `tokenKey` (the reserved
  owner's; internal contract 1.32.0), and the worker searches each tier under its own owner and key. The question,
  its answer and its usage are the asker's. `GET /api/v1/systems/{id}/sample`, `…/sample/record-types/{key}/records`
  and `…/sample/records/{recordId}` show the sample system's materials, record types and records, read-only.
- **Refusals:** nothing is uploaded into, or placed in, a sample system or campaign (`request.not_found`, 404); no
  other campaign is created in a sample system; the reserved materials, records and proposals are `request.not_found`
  (404) on every route that reads or changes them as one's own. Deleting the sample campaign deletes the user's
  sample system with it; the reserved library stays.
- Deploy order: the worker (it reads a tier's `owner` and `tokenKey`), then the backend, then the frontend (it
  requires contract 1.89.0); then run the setup command once. Rolling back goes the other way: the frontend, then the
  backend, then the worker. The earlier backend ignores V71's columns and tables and cannot load the reserved account,
  which nobody signs in as; but its account list and its incident-notice recipients have no tier filter, so it would
  list the reserved account and mail it the incident notice. Before rolling the backend back, run
  `delete from sample_library_file; delete from sample_library; delete from account where tier = 'reserved';` (the
  setup creates them again on this release).
