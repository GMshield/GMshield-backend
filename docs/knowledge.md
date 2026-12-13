# Knowledge: ontology and records

The `knowledge` module holds each system's ontology (its record types) and the records extracted from materials: rules, spells, items and the types a GM approves. This file covers the core vocabulary, extraction, browsing, records in search and in answers, ontology proposals (and approving them all, with a model's advice on each conflict), corrections and deletions.

## The core vocabulary in every system

_`knowledge`, public contract 1.33.0, migration V34_

The
module holds each system's ontology: its record types. This section covers the record types alone (records,
extraction and proposals are in the sections below); nothing comes from model knowledge.

- `V34__record_type.sql`: `record_type (id, owner_id, system_id, core, name, name_fingerprint, version, created_at)`.
  `core` is null or one of the eight core keys (`record_type_core_check`): `rule`, `spell`, `item`, `creature`,
  `character_sheet`, `encounter`, `dungeon`, `note`. The composite key `(owner_id, system_id) → system(owner_id, id)`
  keeps a record type within its owner; `(owner_id, system_id, core)` and `(owner_id, system_id, name_fingerprint)`
  are unique (their indexes serve the reads by system). Additive: the previous release neither reads nor writes it.
- The name is a vault ciphertext (entity `record_type`, field `name`, the row, the owner) beside the keyed fingerprint
  of its `Library.uniqueForm`. A core type is identified by its plaintext `core`; its stored name is the key in
  English (`character_sheet` → "character sheet", `service.CoreRecordTypes`), so a type approved later
  can never take a core type's name. The frontend shows its own translation of `core`, never the stored name.
- Seeding: every path that creates a system (`Library.createSystem`) publishes
  `library.service.SystemCreated(ownerId, systemId)` inside their transaction; `Ontology.systemCreated`, a synchronous
  `@EventListener`, inserts the eight core types in that transaction, so they exist with the system or not at all
  (`knowledge.core_types_seeded`). `library` depends on nothing of `knowledge` (`ModuleBoundaryTest`).
- Systems from before V34: `service.CoreTypeBackfill` runs once the application is ready. `data.JdbcCoreTypeBackfill`
  lists, across owners and over ids only, the ready systems with fewer than eight core types, in id order; each is
  filled as its owner by `Ontology.fillCore`, which adds only the missing keys. A second backend filling at once is
  refused by the core key and that system is filled at the next start; a failure is logged (`knowledge.core_types_failed`,
  ids only) and never blocks the start. `gmshield.knowledge.core-backfill.enabled=false` switches it off (the unit
  tests run it themselves). A read never writes.
- `GET /api/v1/systems/{id}/record-types?limit&offset` (`listRecordTypes`) answers `{items, total}`: the core types in
  their fixed order, then the others oldest first; `limit` 1 to 50 (default 20) and `offset` 0 to 100000, else 400
  `request.invalid`. Each item: `id`, `name`, `core` (null for a type that is not core), `records` (the
  records of that core type in the system's accepted versions) and `version`. `GET /api/v1/record-types/{id}` (`getRecordType`) answers one.
- `PATCH /api/v1/record-types/{id}` (`changeRecordType`, `{version, name}`) and `DELETE` (`deleteRecordType`, 204):
  a core type is 409 `ontology.core_record_type` and nothing changes. A type that is not core is renamed on its
  version (`request.stale_version`, 409), to 1 to 120 code points after trimming (`ontology.record_type_name_invalid`,
  400, params `min` and `max`) that no other type of the system has, core ones included
  (`ontology.record_type_name_taken`, 409), and removed (204; `request.stale_version`, 409, when a rename committed
  meanwhile; 409 `ontology.record_type_in_use` for one that types records). An approved proposal creates
  record types ([Ontology proposals](#ontology-proposals)).
- Another owner's system or record type, an unknown or malformed id, and a system being deleted (or a record type of
  one) are 404 `request.not_found` on every route. `/api/v1/record-types` joins `LibraryOwnerFilter.LIBRARY_ROUTES`,
  and the four routes join the cross-owner audit (`CrossOwnerAuditFlowTest`, whose world now holds A's core record
  type).
- A system's deletion: `service.SystemRecordTypesDeletion` (a `SystemDeletionHandler`, part `recordTypes`, counting 0)
  removes its record types before the system's own row; a campaign's, a material's, a version's or a conversation's
  deletion takes nothing here.
- Log lines (ids, counts and versions only): `knowledge.core_types_seeded` (a new system's eight),
  `knowledge.core_types_filled` (the core types the fill added to one system), `knowledge.core_types_backfilled` (a
  start's fill: how many systems it added types to, how many failed), `knowledge.core_types_failed` (one system's fill
  failed; it is tried again at the next start), `knowledge.core_types_deferred` (the whole start fill stopped, for
  example when the list of systems could not be read: nothing more is filled on that start, the next start tries
  again), `knowledge.record_type_renamed`, `knowledge.record_type_deleted`, and `knowledge.deletion_removed` (a
  system's record types removed by its deletion).
- Deploy order: the backend first, then the frontend (its minimum public contract becomes 1.33.0). The worker and the
  internal contract (1.16.0) do not change.

## Extract rules, spells and items

_`materials`, `knowledge`, `jobs`, internal contract 1.17.0, public contract 1.34.0, migration V35_

Extraction itself writes no Qdrant point; records are indexed as described in
[Records in library search](#records-in-library-search).

- `V35__record.sql`: `record (id, owner_id, version_id, ordinal, first_page, type, name, fields, created_at)`, `type`
  one of the eight core keys (`record_type_check`; this release extracts `rule`, `spell` and `item`), and
  `record_passage (owner_id, record_id, passage_id)`. Every reference carries the owner and none cascades: whatever
  replaces or removes a version's passages removes its records first, in the same transaction. `ingestion_step` gains
  `input_passages` (a records step, with a page range and no input file) and `records_unread` (a records step that
  failed for good). The previous release does not understand a records step: rolling back past V35 is safe only while
  none exists.
- The chain: a report that carries passages may name next steps `{stage: "records", firstPage, lastPage, input:
  "passages"}` (the worker asks one per 10 pages that hold passages); the input `passages` belongs to that stage only
  (`ingestion.next_input_unknown`). Each gets its job at once, so the version needs review only once they have all
  ended. Its claim input names `input: "passages"` and `recordTypes: ["rule", "spell", "item"]` (from
  internal contract 1.21.0, followed by the keys approved in the material's systems, with `recordTypeNames`); `GET
  .../inputs/passages` streams the passages of its pages as JSON Lines `{id, page, sectionPath, text}`, decrypted in
  the input's read transaction. Its report carries `records` (at most 1,000), each a `type` of those, a non-blank
  `name` (at most 200 code points), `fields` (at most 64 `{name, value}`, each non-blank, at most 200 and 8,000 code
  points) and 1 to 100 distinct `passageIds`, each a passage of the version on the step's pages; anything else, or
  records from another step, or a records step without them, is 400 `job.result_invalid` (`ingestion.record_invalid`)
  and nothing is kept. The step's run of records is replaced (`ExtractedRecords.replaceRange`), so the same step
  reported again never adds to them; a record's first page is the lowest of its passages'.
- A records step that ends failed (a refusal or truncation the worker reports with `retry: false`, an outage after
  its last attempt, a provider the worker does not hold) never fails the version: its pages are marked
  `records_unread`, and the chain still ends in `needs_review`. A pipeline change still restarts the chain.
- Models: `JobHandler.callsModel(JobRef)` is per job; ingestion answers true for a records step only, so only its
  claim resolves a model and the job row records it. From internal contract 1.17.0 the outcome (`JobOutcome`) may
  carry `usage` (at most 16 `JobCallUsage`, checked as an events batch's, else 400 `request.invalid`), recorded once
  per worker call id for the attempt's model in the outcome's transaction, done or failed.
- Storage (`knowledge`): `service.ExtractedRecordStore` implements the `materials` port
  `service.ExtractedRecords` (`replaceRange`, `removeVersion`, `countsByType`), so `materials` depends on nothing of
  `knowledge`; `knowledge` may now use `materials :: service`, whose named interface also holds `ExtractedRecords` and
  `ReadyVersions`. A record's name (entity `record`, field `name`) and its fields (field `fields`, a JSON array of
  `{name, value}` in order) are vault ciphertexts bound to the row and owner.
- Removal: a passages report, a restart (`IngestionSteps.startOver`), a reprocess, a discard (`VersionRemoval`), a
  version's deletion (`SystemMaterialsDeletion`) and a refused upload (`Uploads.refuse`) remove the version's records
  before its passages; the first three also clear the unread marks. A reprocess re-mints every passage of the
  version, so it removes every record of the version, not only the reread pages', and the held passages step asks
  every records step again: one model call per 10-page run that holds a passage.
- Reads: `GET /api/v1/materials/{id}/report` adds `records: [{type, count}]` (core order, types with at least one) and
  the warning `report.records_unread` (the unread pages). The records tab's counts (`records` of each core type) are
  the records of the `ready` versions of the materials attached to the system and of its campaigns' materials
  (`materials.service.ReadyVersions`): a version that needs review counts in its own report only.
- Log lines (ids and counts only): `ingestion.passages_opened`, `ingestion.records_recorded` (the step's pages, its
  records by type, how many it replaced) and `ingestion.records_unread` (the failed step's code and page count).
- Deploy order: the backend (internal 1.17.0, public 1.34.0), then the worker (its minimum backend contract becomes
  1.17.0; a records step under an older worker's pipeline restarts the chain), then the frontend.

## Browse records

_`knowledge`, public contract 1.35.0_

Read-only; no migration.
`knowledge.service.Records` reads a system's records from its `ready` versions only (`ReadyVersions.ofSystem`, the
records tab's rule); everything else (another owner's record, one of a version that needs review or is superseded,
one of another system, a system being deleted, an unknown or malformed id) is 404 `request.not_found`, with no name
or field in the answer.

- `GET /api/v1/record-types/{id}/records?limit&offset` (`listRecords`) answers `{items: [{id, name, materialName,
  page}], total}`, alphabetical by name: the type's records are read (`RecordStore.ofTypeIn`), their names decrypted
  and sorted with a root-locale `java.text.Collator` at secondary strength (case ignored; accents order only names
  that are otherwise equal, the unaccented first), the record id breaking ties, then paged in memory (limit 1 to
  50, default 20; offset 0 to 100000). Two records with one name are two rows. A type that is not core has none yet.
- `GET /api/v1/systems/{systemId}/records/{recordId}` (`getRecord`) answers `{id, name, recordType: {id, core,
  name}, fields: [{name, value}], references: [{versionId, materialName, sectionPath, page, passageIds}]}`: the
  system's record type of the record's core key (`core` is never null), the fields in stored order, and one
  reference per distinct (version, section path, page) of its passages, in page order. `passageIds` lists the
  record's passages at that place, in the order `RecordSources.places` gives them, so the source view marks them as
  it marks an answer's cited passages.
- `.../records/{recordId}/pages/{page}` (`getRecordSourcePage`, the `MaterialPageView` shape) and `.../picture`
  (`getRecordSourcePagePicture`, WebP, `nosniff`) serve any page of the record's version: the source view's ground
  "a record as its system shows it".
- `knowledge` may not use `ScopeReads` (AD-9): the new `materials.service.RecordSources` (named interface) wraps
  `ScopeReads.places`, the material names of ready versions and `versionPage`/`versionPicture` for it.
- Log lines (ids and counts only): `knowledge.records_listed`, `knowledge.record_read`, `knowledge.record_page`,
  `knowledge.record_picture`; each says `found` or `served`, a miss included. The four routes are in the
  cross-owner audit.
- Deploy order: backend → frontend.

## Records in library search

_`conversations`, `scope`, `knowledge`, public contract 1.36.0, internal contract 1.18.0, migration V37_

A campaign's search also returns the in-scope records, mixed with
passages by the worker's rank, and a record whose name equals the query comes first.

- **V37.** `record.name_fingerprint` (nullable): the vault's keyed fingerprint (entity `record`, field `name`) of
  the name's `Library.uniqueForm` (trimmed, NFC, lower case in the root locale), set on insert by
  `ExtractedRecordStore`, with an index on `(owner_id, name_fingerprint)`; a record stored before V37 has none and
  never matches by name (reprocessing its material makes a new version, whose records get one). `search.record_type` (null or a core key). `search_result.record_id`, with `passage_id`
  now nullable, a check that exactly one is set, and a unique key on `(owner_id, search_id, record_id)`. The
  previous release reads `passage_id` as never null: rolling back past V37 needs `delete from search_result where
  record_id is not null` first.
- **Create.** `NewSearch` gains `recordType` (absent or null, else one of the eight core keys; anything else is 400
  `request.invalid`): only records of that type, no passage. It combines with `tier` and `materialId`. `Search`
  gains `recordType`.
- **The job.** `Scopes.searchInput(scope, query, recordType)` adds `recordType` to the input when set (internal
  1.18.0). `completed` takes passage and record ids (still 0 to 20, distinct): `Scopes.records` reads the records
  among them within the narrowed scope (through the port `materials.service.ExtractedRecords.located`, which
  `knowledge` implements: `scope` depends on nothing in `knowledge`), the rest are checked as passages
  (`Scopes.references`). An id that is neither an allowed record nor an allowed passage, and with a record-type
  filter any passage or a record of another type, fails the search with `scope.passage_refused`. Then
  `Scopes.namedRecords` finds the narrowed scope's records whose fingerprint equals the query's
  (`ExtractedRecords.named`: an equality on a keyed fingerprint, never a text search, AD-19), of the filter's type
  when set, leaving out those in a records run that has not ended or failed (`ScopeReads.unindexedRecordRuns`), so a
  record is found by name only once the index can find it too (one the worker returned is kept whatever its run
  says). The stored order (`SearchJobs.ranked`): the
  exact-name records the worker returned, in its order; the other exact-name records, by name (root collation) and
  id; then every other id in the worker's order; at most 20.
- **Read.** Each result has `kind` (`passage` or `record`). A passage keeps `passageId` and `firstWords`; a record
  has `recordId`, `name` (decrypted only for this answer), `recordType` (its core key) and `passageIds` (its
  passages on its first page, for the source view), with its first page, that page's first passage's section path,
  its material's name and its tier. Records are re-read within the current narrowed scope on every `GET`
  (`Scopes.records`), as passages are.
- **A record as a campaign shows it.** `GET /api/v1/campaigns/{campaignId}/records/{recordId}`
  (`getCampaignRecord`, `OntologyController`, schema `Record`): `Records.inCampaign` answers the record of [Browse records](#browse-records) for a
  record of a version that is an allowed source of the campaign's current scope (`Scopes.resolveSources` with its
  stored settings, no filter, any tier switched on), its record type the campaign's system's type of its core key. Anything else
  (a material switched off, a version that needs review or is superseded, another owner's, an unknown or malformed
  id, a campaign that is not the account's) is the same 404. Its references open on the scope's ground
  (`getScopeSourcePage`); there is no new page route. `knowledge` now depends on `scope :: service`. The route is in
  the cross-owner audit.
- Log lines (ids, counts and core keys only): `search.created` gains `recordType`; `search.done` gains `records` and
  `exactNames`; `search.result_refused` gains `wrongType`; `scope.records_read` (`requested`, `records`, `notRecords`:
  the ids that are no allowed record, a search's passages among them), `scope.named_records_read` (with
  `unindexed`), `knowledge.campaign_record_read`.
- Deploy order: backend → worker (its minimum backend contract becomes 1.18.0) → frontend. Until the worker is
  deployed, a search by name still puts the exact-name records first, and a search with a record-type filter fails
  with `scope.passage_refused` (the older worker returns passages).

## Records in answers

_`conversations`, `scope`, `jobs`, `knowledge`, public contract 1.37.0, internal contract 1.19.0, migration V38_

An answer job also reads the in-scope records the worker found, the model
cites a record by its id as it cites a passage, and a cited record becomes a source reference of its own, stored by
value with its name, type and fields.

- **Read.** `POST /internal/v1/jobs/{jobId}/claims/{claimId}/records` (`readJobRecords`, `jobs`), with
  `X-Job-Grant`: body `{ids: [uuid]}`, 1 to 100 non-null ids. The checks are the passages read's, in the same order
  (`JobClaimReads`, shared by `JobPassageReads` and `JobRecordReads`): 400 `request.invalid` for a malformed body,
  403 `job.grant_refused`, 400 `job.records_invalid`, then the handler as the job's owner in a read-only
  transaction through `JobHandler.records(JobRef, ids)`, whose default is 403 `job.records_refused`. `AnswerJobs`
  answers through `Scopes.recordContents(frozen scope, ids)`: every id must be a record (`ExtractedRecords.located`)
  of an allowed source still `ready` with a passage there on its first page, else the whole batch is 403
  `scope.passage_refused` before anything is decrypted; then `ExtractedRecords.read` (new port method, implemented
  by `knowledge`) decrypts the names and fields. The answer is `{records: [{id, tier, type, name, fields: [{name,
  value}], page, sectionPath}]}` (`JobRecord`): its core type key, its first page and that page's first passage's
  section path. Never cached.
- **Citations.** A `JobStreamEvent` `citation` names exactly one of `passageId` and `recordId` (else 400
  `job.events_invalid`); a stored citation keeps whichever it named (`TurnEvent.recordId`), and the GM's stream sends
  `{recordId, offset}` for a record (`TurnCitationEvent`: `passageId` is no longer required).
- **References.** `AnswerJobs.storeReferences` splits the cited ids: passages go through `Scopes.references` as
  before; records through `Scopes.citedRecords`, one read with their fields in which an out-of-scope, unknown,
  foreign or since-deleted id is dropped, never refused (so the `done` or stop path always ends the turn). In
  first-citation order each record is a reference of its own
  (`TurnReferences.groupCited`: the grouping key includes the record id), numbered with the passage places: its
  version, material, first page, that page's first passage's section path, its passages on that page, its material's
  name and its tier. `conversation.references_stored` adds `citedRecords` and `droppedRecords`.
- **V38.** `turn_reference.record_id uuid` and `record_type varchar(32)` (a core key, checked), plus `record_name`
  and `record_fields` (a JSON array of `{name, value}`) encrypted under the bindings `turn_reference`/`record_name`
  and `turn_reference`/`record_fields`; a check sets the four together (all null on a passage's reference).
  `record_id` keeps no foreign key: records are hard-deleted and re-minted on reprocessing, and the stored reference
  keeps its fields as they were when the answer was written (AD-11). Rolling back past V38: the previous release
  reads a record reference as a passage reference (no name, no fields), but a stored citation event naming a
  `recordId` and no `passageId` breaks its `TurnEvents.data`; once any record has been cited, the rollback needs
  those turns' record citation events removed first (or is unsafe).
- **Read back.** `TurnSourceReference` gains `kind` (`passage` or `record`, always present) and, for a record,
  `recordId`, `recordType` (core key), `name` and `fields: [{name, value}]` (`TurnReferenceField`). A passage id
  appears in at most one passage reference of a turn; record references may share passage ids (two records read
  from one page share its passages), and a record's may also name a passage a passage reference names. `removed` is
  the version's state, as for passages. The reference page routes
  (`/api/v1/turns/{turnId}/references/{number}/pages/{page}` and its picture) serve a record reference as any other:
  the turn's ground, its version.
- Log lines (ids and counts only): `job.records_read` (`requested`, `records`), `scope.record_contents_read`,
  `scope.cited_records_read` (`cited`, `kept`, `dropped`); a refusal is `request.refused` with its code. No name or
  field is logged.
- Deploy order: backend → worker (its minimum backend contract becomes 1.19.0) → frontend (its minimum public
  contract becomes 1.37.0) → pipeline. An older worker never asks for records, so answers stay passage-only until it
  is deployed; an older frontend ignores `kind` and shows a record reference as a passage line.

## Ontology proposals

_`knowledge`, `materials`, public contract 1.38.0, internal contract 1.20.0, migration V39_

A records step's report may carry `proposals`: record types and terms its passages name, each a
`kind` (`record_type` or `term`), a `name` (1 to 120 code points), a `definition` (at most 500, a term's quoted
definition) and 1 to 3 `examples` (`passageId`, `quote` of at most 200); at most 20 per report, only from a records
step (else 400 `job.result_invalid`, `ingestion.proposal_invalid`).

- **Checked quotes.** `IngestionSteps.storeProposals` decrypts the cited passages of the step's pages and looks for
  each quote in its passage's text, both in NFC with whitespace collapsed (`Quotes`): an example not found is dropped,
  a proposal left with none is dropped, and so is a term whose definition is not in a cited passage, and a proposal
  whose name is in none of its kept quotes or its kept definition (case aside). U+0085 counts as whitespace, as in the
  worker. A system being deleted gets none. Log
  `ingestion.proposals_recorded` (counts only).
- **Stored per system** (`materials.service.OntologyProposals`, implemented by `knowledge.service.Proposals`): one
  `proposal` row for each system the material counts under (its systems, or its campaign's). Dropped: a name the
  system has (a record type, a term, an alias, or a core type's name in pt-BR or en, compared by `Library.uniqueForm`
  through one fingerprint, `NameSpace`) and a name already proposed for the same system and material, whatever its
  state, so a rejected one is never raised again; a repeat within the same version adds its examples up to three, and
  a pending one of another version (a superseded one) moves to the new version with the new examples. An approved
  type's key never takes a core key (a suffix `_2` … `_999` follows), and its slug is at most 28 characters.
  Name, definition and examples are vault ciphertexts (entity `proposal`).
- **Routes.** `GET /api/v1/systems/{id}/proposals` and `GET /api/v1/materials/{id}/proposals` (pending ones, oldest
  first, `{items, total}`, `limit`/`offset` as the record types); `POST /api/v1/proposals/{id}/approval` (`{version,
  name?}`: a record type with a stable `key`, the slug of the approved name, or a term with its quoted definition),
  `/merge` (`{version, targetId}`: a term proposal adds its name as an alias of a term of its system; a type proposal
  only closes into a type of its system; else 400 `ontology.merge_target_invalid`) and `/rejection` (`{version}`); `GET
  /api/v1/systems/{id}/terms`. A decision names the proposal's version (409 `request.stale_version` when it moved or
  was decided); a taken name is 409 `ontology.name_taken`, a name outside 1 to 120 code points 400
  `ontology.name_invalid`. Each runs with the system's ontology locked (`KnowledgeStore.lockOntology`). A record type
  now answers `key` and `origin` (`{kind: core|proposal, proposalId, materialId, materialName}`), and a rename checks
  the same name space. `/api/v1/proposals` joins `LIBRARY_ROUTES`; the six routes join the cross-owner audit.
- **Clearing.** Whatever removes a version's records (a restart, a reprocess, a passages report) and a version's
  removal (a discard, a refused upload, a deletion) remove its pending proposals and detach its decided ones; a
  material's deletion removes its proposals that were not approved (an alias merged from one keeps its term) and
  detaches the approved ones, whose origin then has no material. A system's deletion removes its aliases, terms,
  record types and proposals, in that order.
- **V39.** `proposal`, `term`, `term_alias`; `record_type.key` (backfilled from `core`; null in a core row the previous
  release writes, read as its core key) and `record_type.proposal_id` (null exactly for a core type). Part B extracts
  approved types.
- Log lines (ids and counts only): `knowledge.proposal_approved`, `knowledge.proposal_merged`,
  `knowledge.proposal_rejected`. Deploy order: backend → worker (pipeline 9) → frontend (minimum public contract
  1.38.0).

## Approved record types are extracted

_`knowledge`, `materials`, `scope`, `conversations`, public contract 1.39.0, internal contract 1.21.0, migration V40_

A record stores its type's key: a core key, or the key of
a type the GM approved. Every check that took only core keys takes the key pattern `^[a-z][a-z0-9_]{0,31}$`
(`materials.service.RecordTypeKeys.KEY`).

- **Extraction.** The port `materials.service.RecordTypeKeys` (implemented by `knowledge.service.RecordTypeKeyStore`)
  answers the types a records step extracts: `rule`, `spell` and `item`, then every key approved in the systems the
  material counts under, each once, named by the first system that has it. The claim input carries them in
  `recordTypes` and each key's name in `recordTypeNames` (`{key: name}`; the model reads the names as data). The other
  core types are never extracted. When the report is recorded, with the version locked, the keys are worked out
  again: a record whose key is no longer among them (its type was deleted, the material left its system) is dropped
  and counted (`dropped` on `ingestion.records_recorded`), never refused; a `type` that is not a key's text still
  refuses the report. The log line counts `rule`, `spell` and `item` by name and every approved key as `approved`.
- **Per system.** A system lists, counts, opens, searches and cites a record only when it has a type with the
  record's key (`KnowledgeStore.findByKey`, which also replaces the read of the first eight types): in a system that
  never approved the type, the record stays passages. `ResolvedScope.recordTypes` holds the campaign's system's keys,
  and `Scopes` keeps only records of those keys in every read (`records`, `namedRecords`, `recordContents`,
  `citedRecords`); a worker that returns another refuses the search, and an answer's read of one is refused whole
  (`scope.passage_refused`). A question's and a `library.search` input carry those keys as `recordTypes` (sorted),
  and the worker filters the index's record points to them. A search's `recordType` filter takes any key.
- **Contracts.** `RecordTypeOfRecord.core` is null for an approved type and gains `key`; record types in search
  results, references, the quality report (`ReportRecordCount`, the core types first, then the other keys
  alphabetically) and the worker's `JobRecord` are keys of the pattern. No contract field carries a type's name: a
  client names a key from the system's record types (the frontend shows the key when none matches). An approved name
  whose slug would start with a digit gets `t_` in front (`3d6 Tabela` → `t_3d6_tabela`).
- **V40.** `record_type_check`, `search_record_type_check` and `turn_reference_record_type_check` become the key
  pattern. A rollback past V40 is safe: the previous release reads a record of another key as passages.
- Deploy order: worker (it reads `recordTypeNames` and `recordTypes`), then frontend (it names any key; its minimum
  public contract stays 1.38.0), then backend. This is an exception to the usual backend-first order ([Ontology proposals](#ontology-proposals) was
  backend → worker → frontend): only the backend writes the new keys, so the apps that read them go first. The worker's and the frontend's minimum contracts stay where they are.

## Correct a record

_`knowledge`, `materials`, public contract 1.40.0, internal contract unchanged, migration V41_

The GM corrects a misread record's name, type and fields; the record keeps its id and its source
references.

- **Routes.** `PATCH /api/v1/systems/{systemId}/records/{recordId}` (`correctRecord`) and `PATCH
  /api/v1/campaigns/{campaignId}/records/{recordId}` (`correctCampaignRecord`) take `{version, name, recordType,
  fields: [{name, value}]}` and answer the record as `getRecord` does, its `version` raised by one. `Record` gains
  `version` (additive). Each route has the visibility of its read (a record of a ready version of the system, or of
  the campaign's current scope): anything else is 404 `request.not_found`. A stale version is 409
  `request.stale_version`; a blank or too long name is 400 `record.name_invalid` (`min`, `max`), more than 64 fields
  `record.fields_invalid` (`max`), a field's name or value outside its limits `record.field_name_invalid` or
  `record.field_value_invalid` (`min`, `max`, `index`), and a key that is not one of the page's system's record types
  (core or approved; the campaign's system on the campaign route) `record.type_invalid`. Values are trimmed. The
  limits are the extraction's, now shared in `materials.service.ExtractedRecords` (`MAX_NAME` 200, `MAX_FIELDS` 64,
  `MAX_FIELD_NAME` 200, `MAX_FIELD_VALUE` 8,000 code points). Both routes join the cross-owner audit.
- **Storage.** A correction rewrites the record in place (`RecordStore.correct`, the row locked and its Hibernate
  `@Version` checked): its type key, name and fields (vault ciphertexts bound to the row), its name fingerprint
  worked out again, and `corrected_at`. The first correction keeps the type key and fingerprint the model produced as
  the extracted match key (`extracted_type`, `extracted_name_fingerprint`). No history of a record's corrections is
  kept; answers already stored keep the record by value.
- **Reindex.** The port `materials.service.RecordIndexing` locks the record's version first (a correction never
  crosses the acceptance of a version that replaces it), requires `ready`, and adds an `index.change` records run of
  the record's first page (`[page, page]`) to the version's set, in the correction's transaction: the point keeps
  the record's id and gets the new text and `record_type`. The worker does not change; the version's recipe stays.
- **Carry-over.** A version made by reprocessing an accepted one names it (`material_version.reprocessed_from`, set
  by `IngestionSteps.reprocessAccepted`). Its acceptance carries every correction of that version over
  (`ExtractedRecords.carryCorrections`, in the accept transaction, before `IndexChanges.start`): a new record whose
  (type key, name fingerprint) equals a correction's extracted or corrected key takes the corrected type, name and
  fields and keeps its own references (the nearest first page wins, then the lowest ordinal; a record takes one
  correction). A correction that matches none is copied in as a new record, its passages remapped by
  `materials.service.PassageRemap` to the new version's passages on its old pages (same page and section path first,
  otherwise every passage on the page; its first page is their lowest); one whose pages have no passage there is
  dropped and counted. A replacement upload names no version and carries nothing over.
- **V41.** `record.version`, `corrected_at`, `extracted_type`, `extracted_name_fingerprint`;
  `material_version.reprocessed_from` (its version's deletion clears it). A rollback past V41 is safe: the previous
  release neither reads nor writes these columns, and reads a corrected record as its own.
- Log lines (ids and counts only): `knowledge.record_corrected`, `knowledge.campaign_record_corrected`,
  `index.records_page_started`, `material.corrections_carried` (`matched`, `copied`, `dropped`). Deploy order:
  backend, then frontend (minimum public contract 1.40.0); the old frontend keeps reading records, since `version` is
  additive.

## Delete a record

_`knowledge`, `materials`, `scope`, `conversations`, public contract 1.41.0, internal contract 1.22.0, migration V42_

The GM deletes a record that should not exist (a misread entry, a
duplicate, text the model took for a record). There is no undo.

- **Routes.** `DELETE /api/v1/systems/{systemId}/records/{recordId}` (`deleteRecord`) and `DELETE
  /api/v1/campaigns/{campaignId}/records/{recordId}` (`deleteCampaignRecord`) answer 204 (no body, `no-store`) under
  the visibility of the record's read and correction: anything else is 404 `request.not_found`. No version is sent.
  Both routes join the cross-owner audit.
- **Tombstone.** The row stays (`RecordStore.delete`, the row locked after the version's lock): `deleted_at` is set
  and its name and fields stay encrypted, never read again. Every public read leaves it out (`find`, `ofTypeIn`,
  `countsByType`, `named`, so the type list, the counts, both record pages, PATCH, the exact-name search and the
  record type's in-use check), and so do the index inputs (`ofVersion`, behind `firstPages` and `readRange`: version
  runs, page runs and reconciles), so its point is never written again. `findAll` takes a `Reach`: `LIVE` or `ALL`.
- **Point removal.** The delete creates a job of the new kind `index.record_removal` (`materials.service.
  RecordRemovals`, through `RecordIndexing.removePoint`) in the same transaction. Its input row is
  `record_removal` (job, owner, version, record; no reference, so it outlives both) and its claim input is `{owner,
  source, ids}`. The worker deletes those points by id within the owner's source; the completion sets
  `point_removed_at` (`ExtractedRecords.pointsRemoved`). A failed attempt is offered again, and a job that failed
  after its attempts gets a new one from the `IndexRemovalRetrySweep`, which now also sweeps this kind. A new kind
  rather than ids on `index.removal`: an older worker would ignore `ids` and delete the whole source.
- **Internal reads.** An answer's records read (`Scopes.recordContents`) still serves a deleted record whatever its
  point (`Reach.ALL`), so an answer whose search found its point (just before the removal ended, or a point written
  back later) does not fail; its stored citations drop it
  (`Scopes.citedRecords` reads live records only). A library search's completion drops the owner's deleted record
  ids it could not place as records (`Scopes.deletedRecords`) before it checks the passages, instead of failing. Stored answer turns are not
  changed: they keep the record by value.
- **Carry-over.** At the acceptance of a version reprocessing made, after the corrections, each tombstone of the
  replaced version matches a new record no correction took, by its extracted key first (its own key when it was never
  corrected), then by its own key, the nearest first page winning, then the nearest ordinal: the new record is deleted
  too, its point counted as
  removed at once (it was never indexed). A tombstone that matches nothing is copied in with its keys, no passage and
  an empty name, so a later reprocess still finds it. `material.corrections_carried` gains `deleted` and
  `tombstoned`.
- **V42.** `record.deleted_at`, `record.point_removed_at` (a check: it needs `deleted_at`), and the table
  `record_removal`. No partial index: every read already goes through the owner and version or id keys. Rolling back
  past V42 is not safe while a tombstone exists (the previous release reads it as a live record and cannot run
  `index.record_removal`): first wait until every tombstone has `point_removed_at` (or remove its version's points
  from the index) and end any waiting or running `index.record_removal` job, then remove the tombstone rows (links
  first) and the `record_removal` rows.
- Log lines (ids and counts only): `knowledge.record_deleted`, `knowledge.campaign_record_deleted`,
  `index.record_removal_created`, `index.record_removal_done` (`marked`), `index.record_removal_failed`,
  `index.record_removal_retried`, `scope.deleted_records_read`, and `deletedRecords` on `search.done`. Deploy order:
  worker (it runs the new kind), then backend, then frontend (minimum public contract 1.41.0). Until the backend
  creates the new kind, a new worker changes nothing.

## Approve all proposals, with advice on each conflict

_`knowledge`, `jobs`, `accounts`, public contract 1.96.0, internal contract 1.35.0, migration V76_

The GM approves every pending proposal of a system or of a material at once. A proposal the system refuses for its
taken name (`ontology.name_taken`) is a conflict: it stays pending, and the model the account has access to suggests
how to resolve it. The suggestion is only shown; the GM applies it with the existing decision routes, or decides
otherwise.

- **Routes.** `POST /api/v1/systems/{id}/proposals/approvals` (`approveSystemProposals`) and `POST
  /api/v1/materials/{id}/proposals/approvals` (`approveMaterialProposals`), no body, `no-store`, the owner and 404
  rules of the proposal lists; both join the cross-owner audit. `Proposals.approveAllOfSystem` /
  `approveAllOfMaterial` take the pending proposals oldest first, at most 200 (`APPROVE_ALL_MAX`), and call
  `Proposals.approve` without a name for each: its own transaction, the same ontology lock, the same
  `knowledge.proposal_approved` line. Answer 200 `{approved, conflicts, remaining}`: `conflicts` counts the ones
  refused with `ontology.name_taken`, `remaining` the pending ones past the 200. One that fails for any other reason
  (decided or moved meanwhile, an unexpected failure, logged as `knowledge.proposal_approval_failed`) is counted
  nowhere and undoes no other. A material's proposal of a system being deleted is left alone. The sample library's
  own review (`SampleReview`) does not use these routes and asks for no advice.
- **Advice asked.** For each conflict `ProposalAdvices.ask`, in a transaction of its own with the ontology locked,
  stores a `proposal_advice` row (state `pending`, the proposal's version) with its job of kind `proposal.advice`,
  unless the proposal has a pending or ready advice of its current version; a failed one, or one of an earlier
  version, is replaced (its unended job cancelled). Starting one has no limit of its own, as a rule check has none
  ([limits.md](limits.md#limits-of-an-ordinary-account): only questions and drafts are counted); the model tier is
  chosen at each claim, and the spending ceiling applies there. A failure to ask is logged
  (`knowledge.proposal_advice_not_started`), the conflict has no advice, and the route still answers 200.
- **The job** (`ProposalAdvices`, interactive lane, calls a model). Its input is built at each claim: `language`
  (the account's interface language from `Accounts.byId`, `pt-BR` when it chose none or cannot be read), `proposal`
  (`kind`, `name`, `definition` or null, `examples`: its quotes), `taken` (what holds the name now: `kind` `core`,
  `record_type`, `term` or `alias`, its `name`, and `definition`, a term's or an alias's term's, else null; null when
  nothing holds it any more) and `candidates` (`[{id, name, definition}]`, at most 100: for a record type proposal
  the system's record types, a core type named as the interface shows it in `language`; for a term proposal the
  system's terms, and none while the name is taken). The worker reads no passage and no record. An advice that is
  gone, or whose proposal moved or was decided, has no input: the claim ends the job (`job.input_failed`).
- **What `/merge` does with a taken name.** A record type proposal's merge only closes the proposal, so it works
  whatever the name. A term proposal's merge adds the proposal's name as an alias and is refused
  (`ontology.name_taken`) while the system has that name, which is exactly a conflict: no merge candidate is offered
  for a term then, and a merge suggested anyway is stored as failed.
- **The result** is `{action, name?, targetId?, reason}`: `action` `rename`, `merge` or `reject`; `reason` 1 to 300
  code points once trimmed, on one line; a rename's `name` 1 to 120 code points once trimmed; a merge's `targetId` a
  UUID; a field the action does not use is ignored. Anything else is 400 `job.result_invalid` (the log's reason is
  `proposal_advice.result_invalid`) and the advice stays pending. A well-formed suggestion is checked against the
  system as it is when it arrives: a rename's name must be free in the name space (`NameSpace.taken`); a merge's
  target must be a record type of the proposal's system (record type proposal) or a term of it with the proposal's
  name free (term proposal); a rejection always applies. One that passes ends the advice `ready`; one that does not
  ends it `failed` with `proposal_advice.name_taken`, `proposal_advice.target_invalid` or `proposal_advice.stale`
  (the job is done either way). A failed job ends its advice `failed` with the job's code.
- **Shown.** Each item of both proposal lists has `advice`: null, or `{state, action, name, targetId, targetName,
  reason}`, `state` `pending`, `ready` or `failed`, the rest null unless ready (`name` for a rename; `targetId` and
  `targetName` for a merge, a core type named in the account's language). Only an advice of the proposal's current
  version is shown; a ready merge whose target went since reads as `failed`. A decision's answer has `advice` null.
- **Stored** (V76, `proposal_advice`): one row per proposal (owner, system, proposal, the proposal's version, job,
  state, code, action, target id), its suggested name and its reason vault ciphertexts (entity `proposal_advice`,
  fields `name` and `reason`, bound to the row and the owner). Not in the data export, as rule and balance check
  results are not ([data-export-and-deletion.md](data-export-and-deletion.md)).
- **Removed with its proposal.** A decision (approve, merge, reject), new examples that move the proposal to another
  version, a cleared version, a deleted material and a deleted system each remove the advices first and cancel their
  unended jobs (`ProposalAdvices.dropOf…`, the job's row locked before the advice's, as a job's outcome takes them).
  The table's `ON DELETE CASCADE` on the proposal is the net. An account's deletion removes the rows with the
  module's others (`JpaKnowledgeOwnerRows`) and the jobs with the owner's jobs.
- Log lines (ids, counts, words and codes only): `knowledge.proposals_approved_all` (`approved`, `conflicts`,
  `advised`, `skipped`, `remaining`), `knowledge.proposal_approval_failed`, `knowledge.proposal_advice_asked`,
  `knowledge.proposal_advice_not_started`, `knowledge.proposal_advice_input`, `knowledge.proposal_advice_ended`
  (`state`, `action`, `code`), `knowledge.proposal_advice_not_pending`, `knowledge.proposal_advice_dropped`.
- **Rolling back past V76:** the previous release neither reads nor writes `proposal_advice` and has no handler for
  `proposal.advice`; cancel the unended jobs of that kind first (the statement is in V76).
- Deploy order: worker (it runs the new kind; an older worker fails such a job with `worker.unknown_kind`), then
  backend, then frontend (minimum public contract 1.96.0). `advice` is additive: an older frontend keeps reading the
  lists.
