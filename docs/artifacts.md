# Artifacts: what the GM writes and keeps

The `artifacts` module holds what a GM writes and keeps in a campaign: artifacts with their versions, notes in a Shield, overrides of system records, relations, sharing between campaigns, the scope that makes an artifact valid for its whole game system, and exports to files. This file covers writing, indexing, editing, deleting, saving a draft from a conversation, overriding and relating records, sharing, the scope, exporting, notes, the item encyclopedia, and the rule and balance checks made at saving.

## Write an artifact by hand

_`artifacts`, `knowledge`, public contract 1.42.0, internal contract unchanged, migration V43_

The GM writes and keeps an artifact in a campaign: any core or approved record type of
the campaign's system, a name, fields and an optional free text ("Conteúdo").

- **Module.** The new module `artifacts` (it may use `shared`, `vault`, `library` and `knowledge :: service`;
  classes only in `web`, `service` and `data`) owns an artifact's content. `knowledge` owns its identity and type:
  `knowledge.service.ArtifactRecords` stores, lists, finds and deletes the `record` row of an artifact (its campaign
  instead of a material version) and checks what the GM wrote against the extraction's limits
  (`ExtractedRecords.MAX_NAME` and the others) and the type against the system's record types (`findByKey`, core or
  approved).
- **Routes.** `POST /api/v1/campaigns/{campaignId}/artifacts` (`createArtifact`, body `{recordType, name,
  fields:[{name,value}], content?}`) answers 201 with `Artifact {id, campaignId, recordType, name, fields, content,
  version, createdAt}` (version 1); `GET` on the same path (`listArtifacts`, `?recordType&cursor&limit&offset`)
  answers `{items, nextCursor, total, types:[{key,count}]}`, newest first by id (UUIDv7), `types` being the record
  types in use in the whole campaign whatever the filter, and `offset` and `total` serving the frontend's numbered
  pages as the other lists do; `GET .../artifacts/{artifactId}` (`getArtifact`) answers one artifact. All `no-store`.
  A value outside its limits is `request.invalid` (400) with `params.field` (`recordType`, `name` 1 to 200 code
  points, `fields` at most 64, `fieldName` or `fieldValue` with `index`, 1 to 200 and 1 to 8,000, `content` at most
  20,000, all after trimming) and its limits; nothing is stored then. Another owner's campaign or artifact, another
  campaign's artifact, a malformed id and a campaign being deleted are `request.not_found` (404). The three routes
  join the cross-owner audit. A character sheet stores what was written: nothing is calculated.
- **Storage.** One transaction writes the `record` row (`campaign_id`, the type key, no version, ordinal, first page,
  name or fields) and `record_version` number 1: the name, the fields (a JSON array) and the content (null for
  none), each encrypted bound to the entity `record_version`, its field, the artifact's id and the owner.
- **Records stay extracted.** Every query of `JpaRecordStore` for a system's records goes through a material version
  (`versionId = :version` or `in :versions`) or, for a read by id (`find`, `findAll`, `versionOf`, the correction's and
  the delete's lock, `pointsRemoved`), requires one (`versionId is not null`), so an artifact never shows in a record
  type's list or count, a record page, a correction or delete, a library search, an answer's records or an index
  input. `ArtifactsIntegrationTest.noReadOfTheSystemsRecordsAnswersAnArtifact` proves it on PostgreSQL (the in-memory
  store keeps artifacts apart, so the flow test cannot).
- **Deletion.** A campaign's or a system's deletion removes its artifacts, versions first
  (`artifacts.service.ArtifactsDeletion`, a `SystemDeletionHandler` of part `artifacts`). Both dialogs count them:
  `SystemDeletion` (`GET /api/v1/systems/{id}/deletion`) and `CampaignDeletion` (`GET /api/v1/campaigns/{id}/deletion`)
  gain `artifacts` (additive, contract 1.42.0). The GM deletes an artifact through [Delete an artifact](#delete-an-artifact).
- **Type in use.** `Ontology.delete` also refuses `ontology.record_type_in_use` (409) for an approved type that an
  artifact of the system's campaigns has (`RecordStore.artifactsOfTypeIn`).
- **V43.** `record.version_id`, `ordinal`, `first_page`, `name` and `fields` become nullable; `record.campaign_id`
  (key on owner and campaign) with checks that exactly one of version and campaign is set and that an extracted
  record keeps its values; indexes on (owner, campaign, type) for the type filter and counts and on (owner,
  campaign, id) for the newest-first list; the table `record_version` (key on record and number, reference on owner
  and record). Rolling back past V43 is safe (only additions and relaxed NOT NULLs): the previous release never reads
  an artifact row. But its campaign and system deletions fail on the campaign reference while a campaign going has
  artifacts, and its `Ontology.delete` would remove an approved type that artifacts use, so delete the artifacts first
  (`delete from record_version;` then `delete from record where campaign_id is not null;`).
- Log lines (ids and counts only): `artifacts.created`, `artifacts.listed`, `artifacts.read`,
  `artifacts.deletion_removed`. Deploy order: backend, then frontend (minimum public contract 1.42.0); the previous
  frontend keeps working, since the change is additive.

## Artifacts answer questions

_`artifacts`, `scope`, `conversations`, `knowledge`, public contract 1.43.0, internal contract 1.24.0, migration V44_

A saved artifact is indexed, joins the campaign tier of its
campaign's questions, and an answer that uses one cites it by value under "Campanha".

- **Module.** `artifacts` may now use `jobs :: service` and `scope :: service` too.
- **Index job.** `Artifacts.create` creates, in the save's transaction, one `index.artifact` job on the ingestion lane
  (`artifacts.service.ArtifactIndexing`, modelled on `IndexChanges`): an `artifact_index` row keyed by the job names
  the version (record and number) and records the recipe its result reports. Its claim input is a records run's,
  `{source: artifactId, owner, kind: "artifact", language: null, tokenKey, records}`, and its input `records` one JSON
  line `{id, page: 1, type, name, fields}`, the content (when there is one) as a last field named `content`. A bad
  recipe is `index.recipe_invalid` (`job.result_invalid`). A failed job is retried with a new one, the row moved to it,
  at most 3 times (`ArtifactIndexRetrySweep`, on the materials' index retry schedule and switch). A failed
  `index.artifact_removal` job is retried the same way with no cap, as the materials' removals are: its row moves to
  the new job, the same artifact and owner.
- **Backfill.** On `IndexRecipeStated`, `ArtifactIndexReconcile` (beside `IndexReconcile`, which is untouched) visits
  each owner with a newest artifact version that no row reports under that recipe (`StaleArtifacts`, owners only, one
  JDBC statement) as that owner, and gives each such version of a readable campaign with no unended job a new job,
  with the version locked. The artifacts saved before indexing existed are indexed the first time the worker states its recipe.
- **Scope.** `scope.service.CampaignArtifacts` is a port that `artifacts` implements (`ArtifactSources`): a campaign's
  artifact ids, and artifacts by id with their newest version. `ResolvedScope.artifacts()` holds the campaign's
  artifact ids when the campaign tier is on, never among `allowedSources()`. `Scopes.questionInput` lists them after
  the campaign tier's sources; `searchInput` never does (a search places every hit as a material's), nor does any
  list, name or term read. `recordContents` (`POST …/records`) and `citedRecords` read an id of that set through the
  port as a campaign-tier record (page 1, `sectionPath []`; the job adds its content as the last field, named
  `content`), when its type is a key of the campaign's system; any other id is refused or dropped as before. A
  campaign whose only campaign-tier sources are artifacts keeps its `campaign` tier event (`ResolvedScope.hasSources`)
  and has sources for the GM's notice. An artifact is found by a question only once its index job has ended.
- **Citation.** A cited artifact is a reference of its own, numbered with the others, stored by value in
  `turn_reference` with `artifact_id` and `artifact_version`, its type, name and fields (encrypted as a record's),
  never its content, and the tier `campaign`; no material column. The `done` event's reference has
  `kind: "artifact"`, `artifactId`, `artifactVersion`, `recordType`, `name`, `fields`, `removed` (false until Story
  5.2) and `tier`, and none of `materialName`, `sectionPath`, `page` and `passageIds` (now optional in
  `TurnSourceReference`). Its page and picture routes answer `request.not_found`.
- **Deletion.** A campaign's or a system's deletion first locks and cancels its artifacts' unended index jobs and
  waits for their claims (`ArtifactsDeletion.prepare`), then, in one transaction, creates one `index.artifact_removal`
  job per artifact (`ArtifactIndexRemovals`, input `{source: artifactId, owner}`, the worker's `index.removal` logic;
  its `artifact_index_removal` row has no reference to the artifact) and removes the `artifact_index` rows, the
  versions and the identities.
- **V44.** The tables `artifact_index` (job key, owner, record and number, recipe, retries, references on (owner,
  record) and (record, number)) and `artifact_index_removal`; `turn_reference`'s material columns become nullable,
  `artifact_id` and `artifact_version` are added, and `turn_reference_record_check` now holds a passage's, a record's
  and an artifact's row. Rolling back past V44 is safe until an artifact is cited: then delete those references first
  (`delete from turn_reference where artifact_id is not null`). In any case end the jobs of the two new kinds, whose
  handlers the previous release does not have, as `Jobs.cancel` ends a job, with the backend stopped, as
  `gmshield_backend`:

  ```sql
  update job set state = 'cancelled', grant_hash = null, claim_renew_at = null, claim_lapses_at = null,
                 outcome_code = null, updated_at = now()
   where kind in ('index.artifact', 'index.artifact_removal') and state in ('waiting', 'offered', 'running');
  ```

- Log lines (ids and counts only): `artifacts.index_created`, `artifacts.index_opened`, `artifacts.index_done`,
  `artifacts.index_failed`, `artifacts.index_retried`, `artifacts.index_reconciled`, `artifacts.reconciled`,
  `artifacts.reconcile_failed`, `artifacts.reconcile_owner_failed`, `artifacts.index_removal_created`,
  `artifacts.index_removal_done`, `artifacts.index_removal_failed`, `artifacts.index_removal_retried`,
  `artifacts.index_retry_swept`, `artifacts.index_retry_sweep_failed`, `artifacts.index_retry_owner_failed`,
  `artifacts.deletion_prepared`, and `artifacts` on `scope.resolved` and `scope.question_input`. Deploy order: worker (it runs the two new kinds), then backend, then
  frontend (minimum public contract 1.43.0). An older frontend skips an artifact's reference.

## Edit an artifact and keep its versions

_`artifacts`, `knowledge`, public contract 1.44.0, internal contract unchanged, migration V45_

The GM edits an artifact in place, every earlier version is kept, and
an earlier version can be restored as the newest; nothing is deleted.

- **Routes.** `PATCH /api/v1/campaigns/{campaignId}/artifacts/{artifactId}` (`updateArtifact`, body `{version,
  recordType, name, fields, content?}`) and `POST …/artifacts/{artifactId}/versions/{number}/restore`
  (`restoreArtifactVersion`, body `{version}`) each answer 200 with the new version as an `Artifact`; `GET
  …/artifacts/{artifactId}/versions` (`listArtifactVersions`, `?cursor&offset&limit`) answers `{items, nextCursor,
  total}`, newest first, each item `{number, recordType, name, createdAt}` (the cursor is the last number shown); `GET
  …/artifacts/{artifactId}/versions/{number}` (`getArtifactVersion`) answers that version as an `Artifact`, as a
  reference that cited it opens it. `Artifact` gains `currentVersion`, the newest number (equal to `version` unless an
  earlier version is read). All `no-store`. The four routes join the cross-owner audit.
- **Checks.** An edit keeps create's limits and type check (`ArtifactRecords.checked`/`checkedType`): `request.invalid`
  (400) naming the field, and nothing is stored. A restore of a version whose record type the system no longer has is
  `request.invalid` with `params.field` `recordType`. `version` names the newest version the GM saw: any other number,
  or a number another write took first (the key on record and number, the store's `VersionTaken`), is
  `request.stale_version` (409). An edit that changes nothing (the same type, name, fields and content as the newest
  version it names) answers that version and stores no version and no index job. Another owner's or another
  campaign's artifact, and a version number the artifact does not have (or a malformed one), are
  `request.not_found` (404).
- **Write.** In one transaction the edit or restore locks the artifact's unended index jobs, then its newest version
  (the order a job's completion takes them), reads the newest number again, inserts the next version (its own record
  type, name, fields and content, encrypted as version 1's), gives the identity the new type
  (`ArtifactRecords.retype`, `RecordStore.retypeArtifact`, the row locked; never the extracted records' correction) and
  creates the new version's `index.artifact` job. `record.type` therefore always mirrors the newest version, and every
  reader (the artifacts tab, "Personagens", scope, the type-in-use guard) keeps reading it.
- **Index order.** `ArtifactIndexing.start` cancels the unended jobs of the artifact's older versions before it
  creates the new one, since the worker keeps one point per artifact; `retryFailed` retries only a row of the newest
  version, and `reconcile` already reads only the newest.
- **V45.** `record_version.record_type`, filled from each version's record, then NOT NULL, with V40's key check.
  Rolling back past V45 is safe once the NOT NULL is dropped (`alter table record_version alter column record_type
  drop not null;`), since the previous release inserts versions without it; the migration's comment gives the
  statements that fill those rows before this release is deployed again.
- Log lines (ids and counts only): `artifacts.updated`, `artifacts.restored`, `artifacts.versions_listed`,
  `artifacts.index_superseded`, and `version` on `artifacts.read`. Deploy order: backend, then frontend (minimum
  public contract 1.44.0); the previous frontend keeps working, since the change is additive.

## Delete an artifact

_`artifacts`, `knowledge`, `library`, `scope`, `conversations`, public contract 1.45.0, internal contract unchanged, migration V46, AD-22_

The GM deletes an artifact with every version; it is
the recorded, resumable deletion of `SystemDeletion`, of the new kind `artifact`.

- **Route.** `DELETE /api/v1/campaigns/{campaignId}/artifacts/{artifactId}` (`deleteArtifact`) answers 202 with no
  body, `no-store`. Another owner's or another campaign's artifact, an unknown or malformed id and an artifact already
  being deleted are `request.not_found` (404). The route joins the cross-owner audit.
- **The GM's transaction** (`Artifacts.delete`) finds the live artifact, locks its unended index jobs, then its newest
  version (the order an edit takes), marks its `record` row deleting (`record.deleted_at`,
  `ArtifactRecords.markDeleting`, `RecordStore.markArtifactDeleting`, the row locked) and records the deletion
  (`SystemDeletion.deleteArtifact`, `Going.ofArtifact`), whose `ArtifactsDeletion` prepare cancels those jobs and
  answers their latest claim lapse. The one-shot pass is scheduled once that transaction commits.
- **Hidden at once.** Every artifact read leaves a deleting artifact out: its page, a version, the versions list, an
  edit and a restore (404), the list and its type counts ("Personagens" included), the campaign tier of a question's
  scope, the index backfill and retries, the type-in-use guard and the counts of the campaign and system deletion
  dialogs.
  Only `ArtifactRecords.allOf`/`allIdsOf` (`RecordStore.Reach.ALL`) read it, for a deletion's removal, so a campaign's
  or a system's deletion still removes a deleting artifact.
- **The pass** waits for any live claim of a cancelled job, then, in one transaction, creates one
  `index.artifact_removal` job and deletes the artifact's `artifact_index` rows, its versions and its row. A restart
  before the pass leaves the record to the sweep.
- **Answers.** An answer running when the artifact is deleted leaves it out of its records read and its citations
  instead of failing (`Scopes.recordContents`/`citedRecords`; each job call resolves the turn's scope again, and
  `CampaignArtifacts.deleted` names a deleted artifact's id from its recorded deletion). The internal records read
  (`readJobRecords`) then answers 200 with fewer records than asked instead of 403; its description says so, and the
  worker fails that attempt for a retry, whose scope no longer holds the artifact (internal contract version
  unchanged, `openapi/internal.json` regenerated). A stored artifact reference is `removed`
  when its artifact is deleting or gone, worked out when it is read (`Scopes.removedArtifacts`, through the
  `CampaignArtifacts.live` port); nothing is stored. A material's deletion touches no artifact row, version or
  reference.
- **V46.** `deletion_kind_check` allows `artifact`. Before rolling back past V46, let every pending artifact deletion
  finish (the migration's comment gives the checks and the statement that restores the previous check).
- Log lines (ids and counts only): `artifacts.delete`, `library.artifact_deleting`, `library.artifact_deleted`, and
  `artifactId` on `artifacts.deletion_prepared` and `artifacts.deletion_removed`. Deploy order: backend, then
  frontend (minimum public contract 1.45.0); the previous frontend keeps working, since the change is additive (its
  link to a deleted artifact opens "not found").

## Save a draft through the save confirmation

_`artifacts`, `conversations`, public contract 1.48.0, migration V49_

A finished draft becomes an artifact only on the GM's "Salvar".

- **Offered.** A draft turn that is done, not stopped and not silent (the bookmark rule plus `kind = draft`). From
  contract 1.98.0 a draft of the GM's own content with no source is not silent, and is saved with no reference
  ([conversations.md](conversations.md#the-gms-own-content-is-not-silent)). Its
  `StoredTurn.saving {state: offered|declined|saved, artifactId|null}` is worked out when read: saved while
  `turn.saved_record_id` names an artifact live in the campaign (`Scopes.removedArtifacts`), declined once declined or
  once that artifact is deleting or gone, offered otherwise; absent on every other turn.
- **Saving.** `POST /api/v1/turns/{turnId}/artifact` (`DraftSaveController`, body `SavedDraft {name, recordType,
  content?}`, 201 with the `Artifact`). `Artifacts.saveDraft` runs one transaction: `Conversations.saveable` (404,
  409 `conversation.turn_not_saveable`, 409 `conversation.turn_saved`), the artifact created as `Artifacts.create`
  does (its limits and refusals, no fields; the content the draft's joined deltas unless sent) with
  `record.conversation_id`, its index job, the draft's references copied by value into `artifact_reference`, sealed
  again under the artifact (binding `artifact_reference`/`<field>:<number>`), then `Conversations.markSaved`, a
  conditional bulk update (409 `conversation.turn_saved` when another save got there first, rolling everything back).
  The turn's events never change. `artifacts` depends on `conversations :: service`, never the other way
  (`ModuleBoundaryTest`).
- **Declining.** `PUT /api/v1/turns/{turnId}/save-decline` ("Agora não") and `DELETE` ("Salvar como artefato"), 204
  and safe to repeat; 409 for a turn not offered or saved. A reopen also lets go of a deleted saved artifact.
- **The artifact.** `Artifact.conversationId|null` and `references` (the `TurnSourceReference` shape, `removed` worked
  out when read: `Scopes.removedVersions` for a passage's or a record's, `Scopes.removedArtifacts` for an artifact's);
  kept by every edit and restore, empty for one written by hand.
- **V49.** `record.conversation_id` and `turn.saved_record_id`, each `ON DELETE SET NULL` on that column alone (a
  conversation's deletion keeps its artifacts; an artifact's pass frees its turn), `turn.save_declined_at` (set by a
  decline and by a save, so a turn whose artifact is gone reads declined), and `artifact_reference` (cascade-deleted
  with its record; the deletion pass deletes it first). Additive; the migration's comment gives the drop statements.
- Log lines (ids and counts only): `artifacts.draft_saved` (`edited`, `references`), `conversation.save_declined`,
  `conversation.save_reopened`. Deploy order: backend, then frontend (minimum public contract 1.48.0); internal
  contract and worker unchanged.

## Delete a conversation that has saved artifacts

_`conversations`, `artifacts`, public contract 1.49.0, no migration_

A conversation's deletion names the artifacts saved from it, and the GM may take some.

- **The dialog read.** `GET /api/v1/conversations/{id}/deletion` gains `artifacts: [{id, name, recordType}]`
  (`ConversationDeletionArtifact`): the conversation's live saved artifacts (`record.conversation_id`, not deleting),
  oldest first, possibly none. `conversations` reads them through its own port `ConversationArtifacts`, which
  `artifacts` implements (`SavedArtifacts`, over `ArtifactRecords.ofConversation` and V49's
  `record_owner_conversation` index); `conversations` never depends on `artifacts` (`ModuleBoundaryTest`).
- **The delete.** `POST /api/v1/conversations/{id}/deletion` (body `ConversationDeletionRequest {artifactIds}`, 0 to
  64 UUIDs; 202, no body). `Conversations.delete(id, artifactIds)` runs one transaction: the conversation found (else
  404, nothing deleted), `SystemDeletion.deleteConversation` (a deletion recorded already is 404, and no artifact is
  touched), then each ticked id that is one of its live saved artifacts deleted as `Artifacts.delete` does (5.2 B's
  recorded deletion), any other id ignored. A malformed body, a malformed id or more than 64 ids is 400
  `request.invalid` with `params.field: artifactIds`. `DELETE /api/v1/conversations/{id}` stays and keeps every
  artifact.
- **The link.** `Artifact.conversationId` is null unless that conversation is `ready` (`Conversations.ready`), so a
  deleting conversation's id never leaves, before its pass sets `record.conversation_id` to null.
- Log lines (ids and counts only): `conversation.delete` gains `artifactsTicked`; each artifact taken logs
  `artifacts.delete`. Deploy order: backend, then frontend (minimum public contract 1.49.0); the 1.48.0 frontend's
  `DELETE` keeps the artifacts as before. Internal contract and worker unchanged.

## Override a system record

_`knowledge`, `artifacts`, `scope`, FR-20, public contract 1.50.0, internal contract 1.27.0_

An artifact can replace one system record in its own campaign.

- **V50 `record_relation`** (owned by `knowledge`): `id`, `owner_id`, `from_record_id` (the artifact),
  `to_record_id` (the record), `kind` (check `overrides`; [Relate records](#relate-records) extends it), `created_at`; unique
  `(from_record_id, kind)`, both keys `on delete cascade` (the artifact's pass, a version's removal, a campaign's or
  a system's deletion take the marks). Additive; drop the table to roll back.
- **The rule.** `knowledge.service.RecordRelations`: a mark applies in campaign C only from a live artifact of C to a
  live record of the system tier of C's resolved scope (stored settings). A second artifact of C on the same record
  is 409 `artifact.override_taken` (`params.artifactId`); anything that is no target (another system's, a campaign
  material's, a tombstone, another owner's, unknown, malformed) is 400 `artifact.override_target`. Both rows are
  locked first. The mark is not versioned (an edit or restore keeps it).
- **API.** `PUT /api/v1/campaigns/{campaignId}/artifacts/{artifactId}/override` `{recordId}` answers the artifact
  (replacing a mark is allowed); `DELETE …/override` is 204 and idempotent; `GET /api/v1/campaigns/{campaignId}/
  override-targets?recordType=&q=&offset=&limit=` lists `{items: [{id, name, recordType, materialName}], total}`,
  alphabetical, `q` folded for case and accents after the names are decrypted. Every `Artifact` carries `overrides`
  (`{recordId, name, recordType, systemId, removed}` or null; `removed` when the record is tombstoned, superseded or
  out of scope). `ConversationDeletionArtifact` gains `overrides: boolean` (5.4 B's dialog row).
- **Answers.** `scope` reads the marks through its own port `CampaignOverrides` (`knowledge` implements it; `scope`
  depends on no module that holds them, `ModuleBoundaryTest`). The records read (`JobRecord`, internal 1.27.0) gains
  optional `overrides` (on the artifact) and `overriddenBy` (on the record), each set only when both sides are in the
  job's frozen scope; the worker then reads a missing artifact first and tells the model it replaces the record.
- **Reprocess.** At a reprocess's acceptance, where corrections are carried ([knowledge.md](knowledge.md#correct-a-record)), a mark moves to the new
  record that matches the old one's (type, name fingerprint); with no match it stays, shown removed, and goes with the
  old record. A replacement upload carries nothing.
- Log lines (ids and counts only): `knowledge.override_set`, `knowledge.override_removed`,
  `knowledge.override_refused`, `knowledge.override_targets_listed`, `artifacts.override_set`,
  `artifacts.override_removed`; `material.corrections_carried` gains `overrides`. Deploy order: backend, then worker,
  then frontend (the 1.49.0 frontend and the 1.26.0-reading worker behave as before).

## Relate records

_`knowledge`, `artifacts`, FR-20, public contract 1.51.0_

An artifact is
related to other records with "related to"; the relation shows on both records and changes no answer.

- **V51** on `record_relation`: the kind check gains `related`; the override's unique `(from_record_id, kind)` becomes the
  partial unique index `record_relation_overrides_from_key` on `from_record_id` where `kind = 'overrides'` (one
  override per artifact still), and `record_relation_from_to_kind_key` makes `(from_record_id, to_record_id, kind)`
  unique. Additive; the migration's header has the steps back to V50's keys.
- **The rule.** `knowledge.service.RecordRelations`: a target is a live extracted record of any tier of the
  campaign's resolved scope (stored settings), or another live artifact of the same campaign (through the `scope`
  port `CampaignArtifacts`). A relation has no direction: one row, read from both sides; relating the other way, or
  again, stores nothing. At most 50 relations per artifact, either side (409 `artifact.relations_full`); anything
  that is no target (out of scope, a tombstone, another campaign's artifact, the artifact itself, another owner's,
  unknown, malformed) is 400 `artifact.relation_target`. Both rows are locked first. Not versioned.
- **API.** `POST /api/v1/campaigns/{campaignId}/artifacts/{artifactId}/relations` `{recordId}` answers the artifact;
  `DELETE …/relations/{recordId}` is 204, idempotent, and removes the relation from either side;
  `GET …/artifacts/{artifactId}/relation-targets?recordType=&q=&offset=&limit=` lists
  `{items: [{id, name, recordType, tier, artifact, materialName}], total}`, alphabetical, `q` folded as the override targets' is,
  leaving out the artifact and the records it is related to. Every `Artifact` carries `related`
  (`[{recordId, name, recordType, tier, artifact, removed}]`, oldest first; `removed` for an extracted record that is
  tombstoned, superseded or out of scope, whose `tier` is then null when out of scope; a deleting artifact is left
  out). `getCampaignRecord` alone gains `related: [{artifactId, name, recordType}]`, the campaign's live artifacts
  related to the record; the system's record read is unchanged.
- **Reprocess.** A relation to an old version's record moves to the matching new record as an override does; one
  whose artifact is related to the match already is deleted.
- Log lines (ids and counts only): `knowledge.relation_set`, `knowledge.relation_removed`,
  `knowledge.relation_refused`, `knowledge.relation_targets_listed`, `artifacts.relation_set`,
  `artifacts.relation_removed`; `material.corrections_carried` gains `related`; `knowledge.campaign_record_read`
  gains `related`. Deploy order: backend, then frontend (the 1.50.0 frontend behaves as before). Internal contract
  and worker unchanged.

## Share an artifact

_`artifacts`, `scope`, FR-38, public contract 1.52.0_

An artifact is shared
with the owner's other campaigns of its system; it stays one artifact, so an edit shows everywhere.

- **V52** `artifact_share` (artifact, target campaign, owner, created), one row per pair. The artifact's key cascades
  as `record_relation`'s; the campaign's has none, as every campaign key. No index job and no Qdrant point: sharing
  lives in Postgres only. Additive; the migration's header has the way back.
- **The rule.** `artifacts.service.Artifacts#share` sets the whole set under the lock an edit takes on the newest
  version. A target is another readable campaign of the owner's of the artifact's system (archived or not); its own
  campaign, another system's, another owner's, a deleting one, unknown, malformed or null is 400
  `artifact.share_target` and nothing is stored.
- **Scope.** The `scope` port `CampaignArtifacts` gains `shared` and `readShared` (kept apart from `ids`, `live` and
  `read`, which overrides and relations use). When campaign B's system tier is on, `Scopes.resolve` puts the live
  artifacts shared into B (their own campaign readable) into `ResolvedScope.shared`: the question input lists them
  after the system tier's sources, the records read answers them with tier `system`, citations store that tier,
  `status`/`hasSources(SYSTEM)` count them. With the tier off they are out, whatever the campaign tier. Their override
  and relations apply in their own campaign only. `removedArtifacts` counts an artifact shared into the campaign as
  live, whatever the tiers, until it is unshared or deleting, so B's stored citations then read as removed.
- **API.** `PUT /api/v1/campaigns/{campaignId}/artifacts/{artifactId}/sharing` `{campaignIds}` (the whole set, at
  most 200; empty unshares all) answers the `Artifact`; from any campaign but the artifact's own it is 404. Every
  `Artifact` gains `sharedWith: [{campaignId, name, archived}]` (by name, readable campaigns only; empty in a read
  elsewhere) and `sharedFrom: {campaignId, name}` or null. `getArtifact` and `getArtifactVersion` in B also answer a
  live artifact shared into B, whatever B's tiers, with `sharedFrom` set, no `overrides`, no `related`, and a null
  `conversationId`; every other artifact route stays own-campaign only.
- **Deletion.** The artifacts' deletion part removes the shares of the artifacts going and, for a campaign's or a
  system's deletion, the shares into the campaigns going, before `library` removes the campaign rows. From the mark
  on, an artifact that is deleting, or whose own campaign is, is no source and no read in B.
- Log lines (ids and counts only): `artifacts.shared`, `artifacts.share_refused`; `artifacts.read` gains `shared`,
  `artifacts.deletion_removed` gains `shares`, `scope.resolved` and the question input's line gain `shared`. Deploy
  order: backend, then frontend (the 1.51.0 frontend behaves as before). Internal contract and worker unchanged.

## Shared artifacts in the other campaigns

_`artifacts`, `conversations`, public contract 1.53.0_

What [Share an artifact](#share-an-artifact) shared into campaign B is listed there and named where it is deleted.

- **List.** `listArtifacts` in B holds B's own artifacts and the live artifacts shared into B (their own campaign
  readable, as the sharing rule says), whatever B's tiers: one list, newest first by id, with the same cursor and offset
  paging, and `total` and `types` count both. The record store's `artifacts`, `artifactCount` and `artifactTypes`
  take the shared ids (`campaign_id = :campaign or id in :shared`, ordered in SQL). Each `ArtifactSummary` gains
  `sharedFrom: {campaignId, name}` (its own campaign) or null for B's own; the row opens the shared artifact's read-only read.
- **Dialog.** `ConversationDeletionArtifact` gains `shared`: true while the artifact is shared with at least one
  readable campaign, as `sharedWith` counts them (one batch of shares, `ArtifactShareStore#ofAll`, and one of
  campaigns).
- No migration, no index change. Log lines: `artifacts.listed` gains `sharedShown`. Deploy order: backend, then
  frontend (the 1.52.0 frontend shows shared rows as plain rows that open the read-only page). Internal contract and
  worker unchanged.

## An artifact of the whole game system

_`artifacts`, `scope`, `conversations`, public contract 1.99.0, internal contract unchanged, migration V78_

An artifact's `scope` is `campaign` (as before, the default) or `system`: then every other campaign of the owner in its
game system consults it, those created later included, with nothing to share one by one.

- **The rule.** An artifact of the `system` scope is, in every other readable campaign of its owner in its own
  campaign's system, exactly what one shared into it ([Share an artifact](#share-an-artifact)) is. Which campaigns
  those are is worked out at every read, never stored. In its own campaign nothing changes. Never another owner's,
  another system's, nor a deleting campaign's; an artifact that is deleting, or whose own campaign is, is none at once.
- **V78** `artifact_system_scope` (artifact, owner, created): one row while the scope is the system, none for the
  campaign's. No system id: a campaign never changes system. The artifact's key cascades as `artifact_share`'s.
  Additive, nothing to fill; the migration's header has the way back.
- **One place.** `ArtifactSources`, which answers the `scope` port `CampaignArtifacts` (`shared`, `readShared`), joins
  the two sets, each artifact once, so everything that treats a share as a source treats the scope alike: the system
  tier's sources, the records read and its citations (tier `system`), a stored citation's `removed` mark, the
  `status` counts, the rule and balance checks' scope, the campaign's list, item encyclopedia, read-only `getArtifact`
  and `getArtifactVersion`, with `sharedFrom` naming its campaign, and its file. With the campaign's system tier off it
  is no source there, and is still listed and read, as a share is. Its override and relations apply in its own
  campaign only. One resolve reads one more small query (the owner's rows, by V78's index), and the campaigns' systems
  only when there is one.
- **Apart from the shares.** Neither route touches the other's rows. `sharedWith` lists the campaigns
  `setArtifactSharing` named, never those the scope reaches; back to `campaign`, the artifact is shared with the same
  ones as before, and in any other a citation stored there reads as removed.
- **API.** `PUT /api/v1/campaigns/{campaignId}/artifacts/{artifactId}/scope` (`setArtifactScope`) `{scope}` answers the
  `Artifact`, under the lock an edit takes on the newest version; the scope it has already changes nothing. No new
  version and no index job. From any campaign but the artifact's own it is 404, as the sharing's. `Artifact` and
  `ArtifactSummary` always carry `scope`, the artifact's own in a read from another campaign. `NewArtifact` and
  `SavedDraft` take an optional `scope` (absent or null is `campaign`), stored in the save's transaction. Any other
  value, and none at all on the `PUT`, is `request.invalid` (400) with `params.field: scope`, and nothing is stored.
  A note is created with the campaign's scope and may be changed as any artifact.
- **Dialog.** `ConversationDeletionArtifact.shared` is also true for an artifact of the `system` scope while the owner
  has another readable campaign of its system.
- **Deletion and export.** The artifacts' deletion part removes the row with the shares, for the artifact's, its
  campaign's and its system's deletion; the account's deletion removes the owner's. The account's data export writes
  the artifact once, in its own campaign, and does not write its scope, as it does not its shares.
- Log lines (ids, counts and flags only): `artifacts.scope_set`; `artifacts.created` and `artifacts.draft_saved` gain
  `systemWide`, `artifacts.deletion_removed` gains `systemScopes`. Deploy order: backend, then frontend (the 1.98.0
  frontend behaves as before). Worker unchanged.

## Export artifacts

_`artifacts`, FR-39, public contract 1.54.0_

A GM takes artifacts out of
GMshield to print them or hand them to players.

- **API.** `GET /api/v1/campaigns/{campaignId}/artifacts/export?ids=a,b&format=pdf|txt|markdown|jpg&language=pt-BR|en`
  (`ArtifactController.exportArtifacts`, written to the `HttpServletResponse` with no `produces`, as
  `MaterialController.picture` is, so a refusal stays problem JSON). 1 to 50 distinct ids, in the order given; each is
  read exactly as `Artifacts.get(campaignId, id)` reads it (the campaign's own and the live ones shared into it, at
  their newest version). Any unreadable id is 404 `request.not_found` naming none, and nothing is rendered; no ids,
  51, a duplicate (case ignored) or an empty one, an unknown format or language is 400 `request.invalid`; a malformed
  id is an unknown one. The answer is `Content-Disposition: attachment` with an ASCII `filename` and the UTF-8
  `filename*` (RFC 6266), `Cache-Control: no-store` and `X-Content-Type-Options: nosniff`.
- **Content** (`artifacts.service.ArtifactExports`): the name, the record type's name (a core type's in the export's
  language, as the frontend writes it, `CoreRecordTypes.shownName`; an approved type's as the system names it), the
  fields in the order written, the content, then "Fontes" / "Sources" as numbered lines: a material's place (material,
  section path, page), a record's type and name, an artifact's type, name and version, each removed one marked
  "(fonte removida)" / "(source removed)". Nothing is quoted beyond the artifact's own text (decided by the owner, 2026-11-27).
  Text is data: it is printed as text, never as Markdown (the Markdown export escapes every character that could make
  it markup, `ExportText.escaped`).
- **Files.** PDF, TXT and Markdown are one file, each artifact a new section (a new A4 page in the PDF); JPG is one
  image for one artifact, and a zip of `01-<name>.jpg`, `02-…` for several. The file is named after the artifact (made
  safe: no `\ / : * ? " < > |`, control or format character, at most 200 UTF-8 bytes cut after a whole character, no reserved device name) or
  `artefatos` / `artifacts` for several.
- **Rendering decision (recorded at the story's start).** Apache PDFBox 3.0.8 in the `artifacts` module
  (`ExportPdf`), with Noto Sans Regular and Bold bundled as resources and embedded as subsets, so accents print the
  same everywhere; a character neither font has prints as `?`. Lines wrap by the font's widths. JPG (`ExportJpg`)
  renders the artifact's own PDF pages at 110 DPI with `PDFRenderer`, stacks them into one image and writes it with
  `ImageIO`; an image stays within 65,000 pixels tall and 24 million pixels in all, so a long artifact is drawn at a
  lower resolution rather than exhausting the heap (every page is kept). Several JPGs are packed with
  `java.util.zip`. No outside service, no browser rendering, no worker change.
- **Limits (decided by the owner, 2026-11-27).** A PDF or JPG export holds at most 200 PDF pages in all (`ExportPdf.Pages`, across
  every artifact's PDF): the 201st page is refused before it is drawn, so the rest is never built, with 400
  `artifact.export_too_large`. At most 2 PDF or JPG exports render at once (`ExportGate`); a third is refused at once,
  never queued, with 503 `artifact.export_busy`. TXT and Markdown are neither counted nor gated. With the 200-page cap,
  a JPG keeps every page, each a whole number of pixels tall, under 65,000 pixels in all (the JDK's JPEG writer takes
  at most 65,500).
- **Memory only.** The PDF is built and read back with PDFBox's memory-only stream cache
  (`IOUtils.createMemoryOnlyStreamCache`), the JPEG is written through a `MemoryCacheImageOutputStream` (ImageIO's
  default for a stream is a temporary file), and the zip into a byte array: no temporary file is made
  (`ArtifactExportsTest`), so nothing is left once the answer is written. Checked in the production image (read-only
  root, `/tmp` tmpfs): headless AWT renders with the JRE as it is.
- No migration, no internal-contract or worker change. Log lines (ids and counts only, never a name or text):
  `artifacts.exported` (`count`, `format`, `language`, `bytes`), `artifacts.export_not_found`,
  `artifacts.export_refused` (`reason`). Deploy order: backend,
  then frontend (the 1.53.0 frontend behaves as before).

## Notes in a Shield

_`artifacts` and `knowledge`, public contract 1.57.0, migration V54_

A note is
an artifact of the campaign of record type `note` that also names the Shield holding it.

- **V54** `record.shield_id` (nullable, owned by `knowledge`), with the key (owner, shield) to `shield` (no cascade:
  a campaign's or a system's deletion removes the campaign's artifacts before its Shields), the check
  `record_shield_check` (a held row is an artifact of type `note`) and the partial index `record_owner_shield`
  (owner, shield, id). `note` artifacts written before V54 keep a null Shield. The migration's header has the way
  back.
- **Rules** (`artifacts.service.Artifacts#createNote`, `#notes`). A note is written through the same path as
  `Artifacts.create` (type `note`, no fields, version 1 and its index job, in one transaction), once
  `library.service.Shields#shield` finds the Shield in that campaign. Another owner's campaign or Shield, an unknown
  or malformed id, a Shield of another campaign and a campaign being deleted are all `request.not_found`. A held note
  stays a note: an edit or a restore to another type is `request.note_type_fixed` (409), and nothing is stored. It
  is the campaign's artifact everywhere else (the artifacts list and tab, sharing, relations, export) and a source
  of the campaign tier through `CampaignArtifacts`, with no code of its own.
- **API** (`ShieldNoteController`, both `no-store`, both rows of the cross-owner audit):
  `POST /api/v1/campaigns/{id}/shields/{shieldId}/notes` `{name, content}` (201, `Artifact`) and `GET` on the same
  path (the Shield's live notes newest first, `limit`, `cursor` or `offset`, `NotePage{items, nextCursor, total}`).
  `Artifact` and `ArtifactSummary` carry `shieldId` (null for no Shield, and in a read from a campaign the note is
  shared into).
- Log lines (ids and counts only): `artifacts.note_created`, `artifacts.notes_listed`, `artifacts.retype_refused`.
  Deploy order: backend, then frontend. Internal contract and worker unchanged.

## Move a note, and delete a Shield with its notes

_public contract 1.58.0, migration V55_

- **V55** `shield.deleting_at` (null for a live Shield), and `deletion_kind_check` allows `shield` too. The
  migration's header has the way back (let every pending `shield` deletion finish first).
- **Move** (`Artifacts#move`, `PUT /api/v1/campaigns/{campaignId}/artifacts/{artifactId}/shield` `{shieldId}`, 200
  `Artifact` with the new `shieldId`, `no-store`, a row of the cross-owner audit). It creates no version, no index job
  and no change to the content (`ArtifactRecords#moveNote` writes `record.shield_id` on the locked row; V54's check
  still holds); moving a note to its own Shield answers it unchanged. A note no Shield holds, a Shield of another
  campaign, a deleting or unknown Shield and another owner's ids are `request.not_found` (404); a malformed body is
  `request.invalid` (400). No move between campaigns.
- **The campaign lock.** `Artifacts#createNote` and `#move` find the Shield through
  `library.service.Shields#lockedShield`, which locks the campaign's row (`LibraryStore.lockCampaign`) and answers the
  live Shield under that lock. A Shield's deletion takes the same lock, so a note never lands in a Shield being
  deleted, and no `record_shield_fkey` failure reaches the client.
- **Deleting a Shield** is the recorded, resumable process (`SystemDeletion#deleteShield`, deletion kind
  `shield`). `Shields#deleteShield`, under the campaign lock: the live Shield (404 otherwise), not the last live one
  (`request.last_shield`, 409), then `LibraryStore.markShieldDeleting` (sets `deleting_at`; a named Shield's
  fingerprint becomes its id, so its name is free at once) and the deletion record, whose prepare
  (`ArtifactsDeletion`, `Going.ofShield`) marks the Shield's live notes deleting (with the locks a GM's delete of one
  artifact takes) and cancels their index jobs, in the same transaction. `DELETE .../shields/{shieldId}` answers 202
  with no body. From the commit the Shield is out of every Shield read and count, and its notes out of the
  lists, search and the campaign tier. The pass removes every note the Shield holds, live or deleting, as one
  artifact's deletion does (one `index.artifact_removal` job each), then `library` deletes the Shield's row and ends
  the record (`library.shield_deleted`, `removed`). A failed pass is retried by the sweep; a campaign's or a system's
  deletion that overtakes it removes everything, and the Shield's pass then ends without work.
- **Preview.** `ShieldDeletion.notes` is the Shield's live notes, counted by the handlers
  (`SystemDeletion#previewShield`); `rolls` is the Shield's stored rolls ([library.md](library.md#keep-the-rolls)). `library` still depends only on `shared` and
  `vault`.
- Log lines (ids and counts only): `artifacts.note_moved` (`found`, `moved`), `library.shield_delete` (`recorded`),
  `library.shield_deleting`, `library.shield_deleted` (`removed`), `artifacts.deletion_prepared` (`marked`). Deploy
  order: backend, then frontend (the 1.57.0 frontend reads the 202 as a success too). Internal contract and worker
  unchanged.

## The item encyclopedia

_`knowledge`, `artifacts`, public contract 1.62.0_

`GET
/api/v1/campaigns/{campaignId}/items?q=&offset=&limit=` answers `{items, total}`: one list, sorted by name with the
root `Collator` at secondary strength (ties by id), a page at a time (limit 1 to 50, default 20; offset 0 to
100,000), of every `item` entry of the campaign's resolved scope (`Scopes.resolveSources` with its stored settings),
as answers see it. Each entry is `{kind: record|artifact, id, name, recordType, tier, materialName, page, sharedFrom,
overrides}`.

- Records: the live extracted records of core type `item` of every allowed source (a switched-off tier or material
  lists none), with their tier, material name and first page. Artifacts: the campaign's live `item` artifacts while
  its campaign tier is on (`ResolvedScope.artifacts`) and the live `item` artifacts shared into it while its system
  tier is on (`ResolvedScope.shared`, each with `sharedFrom` naming its own campaign); an artifact has a null tier,
  material and page. Model knowledge is never an entry.
- A system-tier record that a listed `item` artifact of the campaign overrides is not listed by itself: that
  artifact's entry carries `overrides {recordId, name}`, and `q` matches that entry on the record's name too. A mark from an artifact of another type (a note), or one
  the campaign tier off leaves without effect, hides nothing.
- `q` keeps the entries whose decrypted name contains it, case and accents folded (`RecordRelations.fold`), in
  memory: nothing readable reaches SQL (AD-19). A `q` over 200 code points, a bad `limit` or `offset` is
  `request.invalid` (400); another owner's, an unknown, a malformed or a deleting campaign `request.not_found`. The
  route is a row of the cross-owner audit and of the deleted campaign's routes.
- Home: `ArtifactController` (route) over `Artifacts.items` (the `sharedFrom` names, from `ArtifactSources`) over
  `RecordRelations.items` (the list), not `conversations` as the spine names it, since `conversations` may depend on
  neither `knowledge` nor `artifacts`. Log line `knowledge.items_listed` (ids and counts: `filtered`, `offset`,
  `limit`, `found`, `ownArtifacts`, `sharedArtifacts`, `overridden`, `shown`, `total`). No migration, no internal
  contract or worker change. Deploy order: backend, then frontend.

## Check a rule before it is saved

_`artifacts`, `conversations`, public contract 1.65.0, V58 amended before release_

`POST /api/v1/campaigns/{campaignId}/rule-checks` (`{name, fields, content}`, checked as
a new artifact's: `request.invalid` naming the field) answers 202 `{id}`: `Artifacts.checkUnsaved` builds the text as
the rule check's `ruleText` ([conversations.md](conversations.md#check-a-rule-against-the-rules-in-play)) and `RuleChecks.create(campaignId, name, text)` records a `rule_check` of no artifact
(`artifact_id` and `artifact_version` both null, V58's `rule_check_artifact_check`), its `rule.check` job checked
against the campaign's whole scope (nothing to leave out). `GET /api/v1/rule-checks/{checkId}` (under
`LibraryOwnerFilter`, `no-store`) answers it as `RuleCheck`, `version` null until linked; another owner's or an
unknown id is `request.not_found`. `NewArtifact` and `SavedDraft` take `ruleCheckId` and `overrides`: in the save's
transaction the new artifact is marked (`RecordRelations.override`, so `artifact.override_target` 400 or
`artifact.override_taken` 409 rolls the whole save back) and, for a rule, the check is linked at version 1
(`RuleCheckStore.link`, the row locked; an id that is not an unlinked check of the owner in that campaign, or one
whose checked text differs from the saved rule's `ruleText`, is ignored, never refused). An artifact's `ruleCheck` (and `GET /rule-checks/{id}` of a linked one) leaves out the conflict with
the record it overrides now and numbers the rest from 1. Lines `rule_check.linked`, `rule_check.read`,
`artifacts.rule_check_unsaved_started` (with its `checkId`) carry ids and flags; `artifacts.created` and `artifacts.draft_saved` add
`ruleCheck` and `overrides` flags. An unlinked check stays until its campaign goes. The worker and the internal
contract are unchanged. Deploy order: backend, frontend.

From public contract 1.97.0 a draft is written in the rules area too
([conversations.md](conversations.md#drafts-in-the-rules-area)): a rule the GM dictates in Criação de Regras becomes a
draft proposed as type `rule`, and its save card checks and saves it exactly as above. Nothing in this module
changed for it: the save never looked at the conversation's area.

## Check a finished draft's balance on its save card

_`artifacts`, `conversations`, public contract 1.67.0_

`POST /api/v1/campaigns/{campaignId}/balance-checks` (`{name, recordType, fields, content}`) answers 202
`{id}`: `Artifacts.checkUnsavedBalance` refuses a type that is not offered with `balance_check.not_offered` (400),
checks the type as one of the campaign's system's and the name and fields as a new artifact's (`request.invalid`
naming the field), builds the text as the rule check's `ruleText`, and `BalanceChecks.create(campaignId, recordType, name,
text)` records a `balance_check` of no artifact (V59 already allows both artifact columns null), its
`balance.check` job compared with the campaign's whole scope. `GET /api/v1/balance-checks/{checkId}` (under
`LibraryOwnerFilter`, `no-store`) answers it as `BalanceCheck`, `version` null until linked; another owner's or an
unknown id is `request.not_found`. `SavedDraft` takes `balanceCheckId`: in the save's transaction, for an offered
type, the check is linked at version 1 (`BalanceCheckStore.link`, the row locked) when it is an unlinked check of the
owner in that campaign, of the saved type, whose checked text equals the saved artifact's `ruleText`; any other id is
ignored, never refused, and a pending check stays pending. `NewArtifact` (the hand-written form) does not take it.
Lines `balance_check.linked`, `balance_check.read`, `artifacts.balance_check_unsaved_started` carry ids and flags;
`artifacts.draft_saved` adds a `balanceCheck` flag. An unlinked check stays until its campaign goes. The worker and
the internal contract are unchanged. Deploy order: backend, frontend.
