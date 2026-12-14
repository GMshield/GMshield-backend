# Materials: upload, ingestion and indexing

The `materials` module holds the files a GM uploads and everything made from them. This file follows a material from the resumable upload (tus) through cleaning, page splitting, reading, passages, page pictures, the quality report and the GM's review, to the index the worker writes in Qdrant, with versions, replacements and deletions on the way. The job mechanics it relies on are in [jobs.md](jobs.md).

## Materials and the resumable upload

_`materials`, AD-16_

The backend's own tus 1.0.0
server (no tus library): four requests under `/api/v1/uploads`, behind the session's owner
(`LibraryOwnerFilter`) and `materials.web.UploadProtocolFilter`, which puts `Tus-Resumable: 1.0.0` and
`Cache-Control: no-store` on every answer and refuses a request without `Tus-Resumable: 1.0.0` with
`upload.tus_version` (412, `Tus-Version: 1.0.0`).

- `POST /api/v1/uploads` (`Upload-Length` 1 to 2 GiB, else `upload.too_large` 413; `Upload-Metadata` with
  `filename`, else `upload.metadata_invalid` 400) creates, in one transaction, a `material` (its name
  encrypted with `Binding("material", "name", id, owner)`), a `material_version` in `uploading` and an
  `upload`, and answers 201 with a relative `Location` and `Upload-Expires` (creation + 6 h, fixed).
- `HEAD /api/v1/uploads/{id}` answers `Upload-Offset`, `Upload-Length` and `Upload-Expires`.
- `PATCH /api/v1/uploads/{id}` (`application/offset+octet-stream`, `Upload-Offset`, `Upload-Checksum:
  sha256 <Base64>`, at most 90 MiB and never past the length, else 413 before anything is written). One
  part at a time: a conditional update takes a 2-minute lease (`busy_token`, `busy_until`), renewed before
  each piece; a second part answers `upload.busy` (423). The first part's first 4 KiB (the whole file
  when it is shorter) decide the format from content alone; a first part shorter than that is
  `request.invalid` and changes nothing (PDF, JPEG, PNG, WebP, TIFF, HEIC by signature, then UTF-8 text without control
  characters, Markdown when the name ends in `.md` or `.markdown`, then BMP); anything else is
  `upload.format_refused` (415, `params.accepted`) and the same transaction deletes the upload, version and
  material rows. The body streams through `Vault.sha256()` into 4 MiB pieces, each encrypted into the file
  store (index `piece_count + n`); a matching checksum moves `upload_offset` and `piece_count` in one
  conditional update, a mismatch is `upload.part_checksum_mismatch` (460), a cut body `request.invalid`;
  either way the offset stays and the next attempt overwrites the pieces. `Upload-Offset` other than the
  stored one: `upload.offset_conflict` (409).
- `POST /api/v1/uploads/{id}/completion` (`{"sha256": "<64 hex>"}`) needs the whole file
  (`upload.incomplete` 409), decrypts the pieces one at a time through `Vault.sha256()`: a match makes the
  version `waiting` with its format and size and the upload `complete` (its pieces stay as the raw upload
  for the first ingestion step) and answers 201 `{materialId, versionId, state}`; a mismatch is
  `upload.file_checksum_mismatch` (422), the version `discarded` and the pieces removed.
- An open upload past its expiry answers `upload.expired` (410). `materials.service.UploadSweep` (every
  `GMSHIELD_UPLOAD_SWEEP_EVERY`, 10 min) removes it in three resumable steps: as the owner, the version
  `discarded` and the upload `removing`; then `FileStore.deleteFile`; then the row. It finishes every
  `removing` row first, and runs on a connection of its own.
- `material` and `material_version` (`V6__materials.sql`) are library tables (`@TenantId`, JPA only);
  `upload` is a working table through `JdbcClient` with no content, no name and no hash. Another owner's
  id, an unknown id and a malformed id all answer `request.not_found` (404).
- **A replacement (public contract 1.23.0).** `Upload-Metadata` may name `material` (the id of one of
  the owner's materials) beside `filename` and nothing else: with `kind`, `language`, `campaign`, `system` or
  `systems`, or an empty id, it is `upload.metadata_invalid` (400). It inserts only a `material_version` in
  `uploading` and its upload; the material keeps its name, kind, language and place. `NewVersions.lockReady`
  checks it in the same transaction, with the material locked (`MaterialStore.lockMaterial`, a `PESSIMISTIC_WRITE`
  refresh as a change of where it belongs takes): another owner's, an unknown, a malformed or a deleting material is
  `request.not_found` (404); a version in `uploading`, `waiting`, `processing`, `needs_review` or `failed` is
  `material.version_in_progress` (409); no `ready` version (every one discarded) is `material.not_ready` (409).
  `ImageSetRequest.material` does the same for an image set. The new version goes through ingestion and review; a
  refused format deletes only it, and a mismatch, an expiry or a discard leaves the material `ready` on the old
  one, which serves every scope meanwhile.
- **The current version.** A material shows its current version: its newest version (latest
  `created_at`, then greatest id) that is not `discarded`, or its newest one when every version is discarded
  (`MaterialStore.current`, `currentIn`, `currentAttached`; one JPQL rule). It decides the material's state, size,
  report, actions, review page and the list's `state` filter. `Material.serving` (`{pages, size}`) is the
  material's `ready` version while that is not the current one, else null.
- Deploy order for public contract 1.23.0 (no migration): the backend first, then the frontend (its health check
  fails against a 1.22.0 backend). The worker does not change. **A backend rollback below 1.23.0 is not safe once a
  replacement exists**: a 1.22 backend reads a material's newest version as its state, so a discarded or expired
  replacement makes a serving material read `discarded` (and offer no action), and its refused-format path deletes
  the whole material, the serving version included. Nothing guards against it in code: before rolling back, check
  that no material has more than one version (`select material_id from material_version group by material_id
  having count(*) > 1`), or accept that loss.

### Delete a material, remove a superseded version

_public contract 1.24.0, migration V26, AD-22_

The recorded, resumable deletion of a system ([library.md](library.md#library-and-its-owner), "Delete a system"), extended to `deletion` rows of kinds `material`
and `version`: the same `SystemDeletion` process, sweep, one-shot passes, claim wait and preparing again.
`library` knows neither: `materials.service.MaterialDeletions` checks the target, then `SystemDeletion
.deleteMaterial` or `.removeVersion` writes the row (once per owner, kind and target: `insert ... on conflict do
nothing`, so a second delete changes nothing) in one transaction with every handler's `prepare`, given
`Going.ofMaterial(id)` or `Going.ofVersion(id)`. There is no system or campaign to mark or delete: a pass is done
once the handlers' removal ends. `conversations` takes nothing (references are stored by value). No undo.

- `GET /api/v1/materials/{id}/deletion` answers `{versions, pages}`: the material's versions that are not
  `discarded`, and the sum of their page totals.
- `DELETE /api/v1/materials/{id}` answers 202 with no body, and again for a material already being deleted.
  `SystemMaterialsDeletion.prepare` discards every version of it (steps and index changes cancelled, the latest
  claim lapse kept as `not_before`), so it leaves every list, count and scope at once and references to it read
  `removed`. The removal runs `removeVersion` for each version (one `index.removal` per version, never two,
  `VersionRemoval`, files, rows), then deletes the material with its attachments. A version that is no longer
  `discarded` (an upload completed during the wait) fails the pass, and the next one prepares again.
- `DELETE /api/v1/materials/{id}/versions/{versionId}` answers 202 for a `superseded` version of that material,
  and again once its removal is recorded; any other state is `material.version_not_removable` (409): a ready or
  in-progress version is discarded instead. The same prepare and removal, for that version alone; the material
  and its other versions stay. Its row goes, so a reference to it reads `removed` (`ScopeReads.removed`) and its
  page is not found.
- All three answer `request.not_found` (404) for another owner's material or version, an unknown or malformed id,
  a version of another material, or a material whose every place is being deleted.
- `Material.superseded` (`[{id, createdAt, pages, size}]`, newest first, one read for a whole page): the
  material's `superseded` versions. One whose removal is recorded is `discarded` already, so it is left out.
- Failed removals: `IndexRemovalRetrySweep` (at the start and every `GMSHIELD_INDEX_RETRY_EVERY`, 10 min; off
  with `gmshield.materials.index-retry-sweep.enabled=false`, the index retry sweep's own switch, so that setting
  stops the retries of failed index changes too) visits each owner with a failed `index.removal` job
  and gives each failed job that still has its `index_removal` row a new job with the same input (owner, source);
  the row moves to it (`IndexStore.moveRemoval`), so the failed job, kept as history, is never retried twice. It
  does the same for failed `index.record_removal` jobs and their `record_removal` rows
  (`IndexStore.moveRecordRemoval`), each kind in its own pass. Logs: `index.removal_retried`,
  `index.record_removal_retried`.
- Logs: `library.material_deleting`/`library.version_deleting`, then `library.material_deleted`/
  `library.version_deleted`; `material.delete`, `material.version_remove` (ids and times only).
- `V26__material_deletion.sql` lets `deletion.kind` be `material` or `version`. Additive. Rolling back while one
  is pending: that release's sweep finds no system with the row's target and marks it done; the versions the
  delete discarded stay discarded (their content is removed by that release's version removal sweep, their rows
  and points are not). For kind `material` the material row can also be left with no version (a pass that
  stopped after its last version went, before the material did). After rolling forward, list the targets whose
  row was marked done although something of them is left:
  `select kind, target_id from deletion where done_at is not null and ((kind = 'material' and target_id in
  (select id from material)) or (kind = 'version' and target_id in (select id from material_version)))`;
  then reopen each (`update deletion set done_at = null where kind = '<kind>' and target_id = '<id>'`): the next
  pass removes what is left, the versions, their points and, for `material`, the material row.
- Deploy order: the backend first, then the frontend (its minimum public contract becomes 1.24.0). The worker does
  not change. The first start after the deploy runs the index removal retry sweep at once, for every owner: it
  starts again every failed `index.removal` job left by a discard or by a system's or
  a campaign's deletion, one new job each on the ingestion lane.

### Download the original

_public contract 1.75.0, no migration_

`GET /api/v1/materials/{id}/original`
streams the material's cleaned original, the `version_file` of role `original` that ingestion stored: a PDF with
active content removed, a text or Markdown file unchanged, or the one PDF assembled from an image set (the raw
upload and a set's photos are gone after cleaning). `Materials.original` picks the current version when it has an
original, else the newest `ready` version (a new version before its clean step); never a `superseded` or
`discarded` one. The read transaction only finds the file; `Materials.Original.writeTo` then reads and decrypts one
4 MiB piece at a time, so nothing holds the file whole (`UploadIntegrationTest` streams 2 GiB in a
512 MiB heap). The answer has `Content-Length`, `application/pdf`, `text/plain;charset=utf-8` or
`text/markdown;charset=utf-8`, an attachment named `<material name>.<pdf|txt|md>` (an extension the name already
has is not added again; `shared.service.ContentDispositions`, also used by the artifact export), `no-store` and
`nosniff`. No `Range`. A material with no original, another owner's, an unknown or a malformed id is
`request.not_found` (404); a refusal stays problem JSON (no `produces`). A deletion that removes the file
mid-stream cuts the connection (a missing piece) and, since the length was sent, the client sees an incomplete
download. The line `material.original_served` carries ids, the format and the size only.

- `Material.original` (`{format: pdf|txt|markdown, sizeBytes}`, or null when none is served). Only the answers for
  one material (`GET`, `PATCH` and the four actions) carry it; a list row always has null, so a page of the list
  reads no file row.
- Deploy order: the backend first, then the frontend (its minimum public contract becomes 1.75.0). The worker does
  not change.

## The guided upload's details and the materials list

_`materials`_

`Upload-Metadata` at creation
may also carry `kind` (`rulebook`, `supplement`, `homebrew`, `campaign_notes`, `other`), `language` (`pt-BR`,
`en`, or `detect`, stored as null for a later read stage), and `campaign` or `system` (the id of one of the
owner's, checked through `library.service.Library`); `systems` (see [Where a material belongs](#where-a-material-belongs)) names several systems. All
are optional (an older frontend sends none). A bad value, an unknown or another owner's id, or both `campaign` and
`system` answer `upload.metadata_invalid` (400), which never says which, and nothing is stored. Other keys are
still ignored.

- `V7__material_details.sql`: `material.kind` and `material.language` (nullable, each with a CHECK of every
  value) and `material.campaign_id` (nullable, FK `(owner_id, campaign_id)` to `campaign`); the library table
  `material_system (id, owner_id, material_id, system_id)`, unique per `(owner_id, material_id, system_id)`, with
  owner-scoped FKs to `material` (on delete cascade, so a previous release that removes a refused upload's
  material is not stopped) and `system`. One row per system the material belongs to (there may be several).
  Everything is written in creation's transaction; a refused format removes the row with the material.
- `GET /api/v1/materials?state=…&limit=&cursor=`: the owner's materials whose newest version (latest
  `created_at`, then greatest id) is in one of the given states, newest material first (descending id),
  `{items, nextCursor}`. `state` is repeatable and optional (without it, every material), `limit` 1 to 50 (default 20), `cursor` the previous
  `nextCursor`; anything else is `request.invalid` (400). JPQL only (`JpaMaterialStore.newestIn`, `currentIn`).
- `GET /api/v1/materials/{id}`: one material. Another owner's id, an unknown id and a malformed id all answer
  `request.not_found` (404).
- Each item is `{id, name, state, kind?, upload?}`; `upload` (`{id, offset, length, expiresAt}`, from the open
  `upload` row by its `(owner_id, version_id)` index) is there only while the newest version is `uploading`.
  Every answer is `no-store`. Nothing logs a name, a kind or where a material belongs.

## Where a material belongs

_`materials`, public contract 1.21.0, migration V25_

A material belongs
to exactly one of these: one campaign (`material.campaign_id`), or one to 100 systems (`material_system` rows). The
database cannot check that rule across two tables, so its one writer does: `Uploads.place` (the upload's check) and
`MaterialBelongings` (the change), both refusing a campaign with systems, more than 100 systems, or a target that is
not one of the owner's ready campaigns (archived ones included) and systems. A material uploaded with no place
(`none`) can be given one; no request takes a material back to no place.

- Uploads: tus metadata key `systems` (one to 100 ids, comma-separated inside the Base64 value) and
  `ImageSetRequest.systems` (an array of one to 100; an empty one is refused). At most 100 ids as sent; a repeated
  id is stored once. The single `system` key still names one; `system` with `systems`, or `campaign` with either, is
  `upload.metadata_invalid`.
- `PATCH /api/v1/materials/{id}` `{version, belonging: {campaign} | {systems: [..]}}` answers 200 with the material,
  its version raised by one. `material.version` (V25, `bigint not null default 0`, Hibernate `@Version`) is named by
  the change; a stale one is `request.stale_version` (409). Both fields, neither, an empty list or one of more than
  100 ids as sent (a repeated id is stored once), or an unknown, malformed, another owner's or deleting target is
  `material.belonging_invalid` (400), which never says which; no version or a malformed body is `request.invalid`
  (400); another owner's material, an unknown or malformed id, and a material whose every place is being deleted are
  `request.not_found` (404). The material is locked (`select ... for update`) before its version is compared, so
  two changes take turns and the second is stale. Systems change by difference: rows that stay are kept, the others
  are deleted, new ones inserted (never a delete and insert of one key). The row's `updated_at` always moves, so the
  version rises even when only its systems changed.
- A change writes only `material.campaign_id`, `material_system` rows and `material.version`: never a version, a
  job, a passage or a Qdrant point. Every scope read resolves again (`AnswerJobs` resolves on each passages fetch),
  so the change applies from the next question, and a question running while its material moves out gets
  `scope.passage_refused` at its next fetch (`ConversationFlowTest`). References stored with a turn still open.
- The material view gains `version`, `size` (the newest version's bytes, absent until known) and `belonging:
  {campaign: {id, name, system: {id, name}} | null, systems: [{id, name}]}`: only ready places, names decrypted.
  The places of a page come from one read of its `material_system` rows and one `Library.places` call (one read
  of the campaigns and one of the systems), never one read per row. A list leaves out a material that belongs
  somewhere but whose every place is being deleted (a page may then hold fewer than the limit); `GET` by id still
  answers it with an empty belonging.
- `V25__material_belonging.sql` adds `material.version`. Additive: the previous release neither reads nor writes
  it (its inserts take the default). After a rollback, materials keep the place they were given last; a material
  with several systems shows (and is resolved) in each of them, as the previous release's queries read every
  `material_system` row.
- Deploy order: the backend first, then the frontend (its minimum public contract becomes 1.21.0). The worker does
  not change.

## Cleaning an upload and splitting it into pages

_`materials` and `jobs`, AD-17_

Completing a PDF
upload creates, in the same transaction, the version's first ingestion step: a job of kind `ingestion` (ingestion
lane) and an `ingestion_step` row (stage `clean`, the raw upload as its input). Text and images have their own stages (see
[Reading pages](#reading-pages) and [Photos as the pages of one material](#photos-as-the-pages-of-one-material)). `materials.service.IngestionSteps` is the kind's `JobHandler`:

- its `input()` (the claim's transaction) moves a `waiting` version to `processing` and gives the worker the
  stage, the format, the page range and the input's name (`source`);
- its `openInput()` streams the step's input file (the raw upload, or one of the version's files) piece by piece;
- `completed()` records one step report, which it never interprets beyond recording: `pipelineVersion` (the first
  report's is kept; another fails the version with `ingestion.pipeline_changed`), `pageTotal`, `original` and
  `batches` (adopted from the job's outputs into `version_file`), and `next` steps (new `ingestion` jobs). A
  report whose next steps would take the version past `GMSHIELD_INGESTION_STEPS_PER_PAGE` x pages + 1 steps fails
  it with `ingestion.too_many_steps`. Once an original is recorded the raw upload is marked `removing` in the same
  transaction; its pieces and row go after the commit (the upload sweep finishes what is left). A result that
  cannot be recorded answers `job.result_invalid` (400) and changes nothing;
- `failed()` fails the version with the code (`failure_code`; a code outside `ingestion.` is recorded as
  `ingestion.step_failed`); for `ingestion.password_required` the raw upload and every version file go too, and
  the material stays so the GM sees why.
- Generic job files (internal contract 1.2.0, `jobs.service.JobFiles`): `GET
  /internal/v1/jobs/{jobId}/claims/{claimId}/inputs/{name}` streams what the handler opens; `POST .../outputs`
  streams a body into the file store in 4 MiB pieces sealed under a backend-minted id and answers `{fileId, size,
  sha256}`. Both need the live claim's grant (`job.grant_refused`, 403), checked again before every piece and,
  with the job's row locked, when the output is recorded; an output is capped at `GMSHIELD_JOB_OUTPUT_MAX_BYTES`
  and a claim's outputs at `GMSHIELD_JOB_OUTPUT_CLAIM_MAX_BYTES` (`job.output_too_large`, 413). A handler adopts an
  output with `Jobs.adoptOutput`; the jobs sweep removes every `job_output` no `done` report adopted once its job
  ended. A failed outcome may say `retry: false`, which ends the job at once.
- `V8__job_output.sql` (`job_output`, not a library table) and `V9__ingestion.sql` (`material_version.page_total`,
  `pipeline_version`, `failure_code`; the library tables `ingestion_step` and `version_file`, owner-scoped as in
  V4 and V7). The public read (contract 1.6.0) adds `pages: {done, total}` once the total is known (`done` is 0
  until pages are read) and `failure` (the code) when the state is `failed`.

## Reading pages

_`materials` and `jobs`, internal contract 1.3.0_

A completed TXT or Markdown upload
gets one step too (stage `text`); images have theirs ([Photos as the pages of one material](#photos-as-the-pages-of-one-material)). The claim input adds `attempt` and, when the step
reads a file of the version, `inputFileId`, `inputFirstPage` and `inputLastPage`; it carries the chain's
`pipelineVersion` from the second step on. A report may add, all optional and every range inclusive,
`layers: [{firstPage, lastPage, layer: text|image}]`, `pages: [{firstPage, lastPage, outcome:
read_directly|read_by_ocr|unreadable}]` and `texts: [{fileId, firstPage, lastPage}]` (each adopted as a
`version_file` with role `text`). It is refused with `job.result_invalid` when a range is outside 1 to the page
total, a page gets a layer or an outcome a second time (in this report or an earlier one; checked in JPQL with the
version locked), or a `texts` range covers a page without an outcome other than `unreadable`.

- Each `ingestion_step` gets `ended_at` when its job is completed, finally fails or is cancelled. A report that
  leaves no step unended while every page has an outcome makes the version `needs_review` in the same
  transaction. `pages.done` is the number of pages with an outcome.
- `ingestion.pipeline_changed` (a failed step, or a report under another pipeline version) restarts the chain in
  one transaction: the version's other unended step jobs are cancelled (`Jobs.cancel`, which also ends a running
  claim), its layers, outcomes, `batch` and `text` files go, `pipeline_version` is cleared (`page_total` stays),
  and a new first step (`clean`, or `text` for a text upload) reads the stored original; the next report's original
  replaces it. A final failure with another code fails the version and cancels its other steps.
- `V10__page_ranges.sql`: the library tables `page_layer` and `page_outcome` (owner, id, version, first, last,
  value), owner-scoped as in V9; `ingestion_step.ended_at`; `version_file.role` gains `text`.

## Passages

_`materials`, internal contract 1.4.0_

A `next` item whose `input` is the word `texts`
(not a file id) is a step over every text file of the version: it is recorded **held**, an `ingestion_step` with no
job (`job_id` null, `input_texts` true, no `input_file_id`). The report that leaves every page with an outcome and
only held steps unended creates their jobs in its transaction; with nothing unended the version becomes
`needs_review` as before. A failure or a restart ends held steps as well as cancelling jobs; a restart also removes
the version's passages and outline. Held and `texts` steps never count toward `pages.reading`. The backend never
reads the stage name (the worker's `passages`).

- The claim input of a `texts` step has `input: "texts"` and `texts: [{name: "text-<fileId>", firstPage,
  lastPage}]`, the version's text files in page order; `GET …/inputs/text-<fileId>` streams one of them to that step
  only (404 for anything else, `source` included). When a PDF version has a cleaned original, the claim input also
  has `original: "original"`, and `GET …/inputs/original` streams it to that step; the worker reads its
  bookmarks for the section paths (pipeline "7"), and an older worker ignores it. A text upload's or an image
  set's step gets neither the key nor the file (404). The internal contract does not
  change: the claim input is a free-form object.
- A report may add `passages: [{page, sectionPath, text, boxes | range}]` in reading order and `outline: [{level,
  title, page}]`. It is refused with `job.result_invalid` (detail codes `ingestion.passage_invalid`,
  `ingestion.outline_invalid`, or `ingestion.pages_invalid` for a page) when a page is outside 1 to the page total,
  a text has not 1 to 16,384 code points, `sectionPath` is not an array (it is required, possibly empty) or is
  deeper than 32, a title (in a path or the outline) has not 1 to 1,000 code points, an outline level is outside 0
  to 1,000, or a passage has both or neither of `boxes` (at most 16,384, each `[left, top, right, bottom]`
  fractions) and `range` (`[start, end)` integer code points, `0 <= start < end`). A report carrying either replaces the version's passages and outline in
  its transaction, so a retried report leaves one set. Each passage gets its id (UUID v7) and its ordinal here.
- `V11__passages.sql`: `ingestion_step.job_id` and `input_file_id` nullable, `input_texts`, and their checks; the
  library tables `passage` (owner, id, version, ordinal, page, `text` and `place` encrypted, each bound to
  `passage`, its field, the row and the owner; `place` is the section path with boxes or range, as JSON) and
  `version_outline` (one encrypted JSON outline per version), owner-scoped as in V10.
- `Materials.passage(id)` gives the material's id and name, the version id, the section path, the page and the
  text; `Materials.outline(versionId)` the sections (level, title, page); both empty for an unknown id or another
  owner's. `passage(id)` answers only passages of a `ready` version; no public route reads a
  passage, and the outline reaches the GM through the quality report.

## Page pictures with a text layer

_`materials`, internal contract 1.5.0, public contract 1.8.0_

A
reading report may add `pageViews`: for a PDF page `{page, picture: {fileId, width, height}, lines: [{text,
box}]}`, for a text page `{page, text}`. It is refused with `job.result_invalid` (detail code
`ingestion.page_view_invalid`) unless each page is one this report gives an outcome and appears once, the picture
is an output of this job (adopted here as a `version_file` with role `picture`, `first_page = last_page = page`),
width and height are 1 to 10,000, there are at most 10,000 lines, each of 1 to 4,096 code points with a box of
four fractions (`[left, top, right, bottom]` of the picture from its top-left corner), and the text has at most
16,384 code points. A report replaces the views of the pages it carries (their earlier pictures are removed after
the commit), so a retry leaves one view per page; a restart removes the page views and the pictures with the
passages. The backend never reads a picture: it stores and serves the worker's bytes. Deploy this release before a
worker of pipeline "5" (its floor is internal contract 1.5.0).

- `V12__page_views.sql`: `version_file.role` gains `picture`; the library table `page_view` (owner, id, version,
  page, `picture_file_id` with `width` and `height`, all three null for a text page, and `content`, the lines or
  the text as JSON encrypted under `page_view`, `content`, the row and the owner), unique on (owner, version,
  page), its picture a file of the same owner; an index on `passage (owner_id, version_id, page)`.
- `GET /api/v1/materials/{id}/pages/{page}?ground=review` answers `{page, pageTotal, picture: {width, height} |
  null, lines, text | null, passages: [{id, boxes | range}]}` (the page's passages in reading order, through the
  new index), and `GET …/pages/{page}/picture?ground=review` streams the WebP piece by piece (`image/webp`,
  `nosniff`); both `no-store`. The ground `review` (the owner reviewing a version) serves the material's current
  version only while it is `needs_review` or `ready`. Another owner's material, an unknown or malformed id, a
  version in any other state, a page outside 1 to the page total, a page with no view, and a picture of a page
  with none are the same `request.not_found` (404); a missing or other ground is `page.ground_unknown` (400).
  Grounds are a parameter (`Materials.Ground`) so that Epics 2 and 3 add theirs without a new path.

## The quality report and the GM's review

_`materials`, public contract 1.9.0_

Each `Material` view
gains `actions`: those of `accept`, `reprocess`, `retry` and `discard` its newest version allows now, in that order
(`Materials.actions`, the one place of the rule): `accept` and `discard` while it is `needs_review`, `reprocess` too
when a page is unreadable; `retry` (when a cleaned original or a complete raw upload remains, and its format has a
chain) and `discard` while it is `failed`; none in any other state (a `ready` version is never reprocessed nor
discarded in place). The frontend shows only those.

- `POST /api/v1/materials/{id}/{accept|reprocess|retry|discard}` takes no body and answers the `Material` view
  (`no-store`). `materials.service.MaterialActions` locks the newest version and acts only from its allowed state,
  in one transaction; anything else is `material.action_unavailable` (409). Another owner's material, an unknown or
  a malformed id are `request.not_found` (404), and nothing changes.
  - accept: `needs_review` becomes `ready`, and a `ready` version of the material before it `superseded`.
  - reprocess (`IngestionSteps.reprocess`): for each unreadable page, the narrowest recorded step with a page range
    that covers it (the latest of equally narrow ones; never a step over every text file) is copied, stage and
    input file, narrowed to each run of consecutive pages under it; the backend never names a stage. In the same
    transaction the `unreadable` outcomes go, with those pages' page views and pictures (removed after the commit),
    the passages and the outline; a held copy of the version's latest `texts` step is added; the version becomes
    `processing`, and the chain's end brings it back to `needs_review`. New steps past the step cap answer
    `ingestion.too_many_steps` (409) and change nothing. A new job starts at attempt 1, so each run is read in
    one child. A blank page comes back unreadable, and the report says so again.
  - retry (`IngestionSteps.retry`): from the cleaned original as a pipeline restart does (the restart's job-free
    core, `startOver`), or without one from the complete raw upload as the first step does; the version becomes
    `processing`. Past the step cap of a known page total: `ingestion.too_many_steps` (409).
  - reprocess of a `ready` version (`IngestionSteps.reprocessAccepted`; `actions` lists `reprocess` for
    `ready`): after the check of a replacement (`NewVersions.lockReady`, material locked), a new version of the
    material, `waiting`, with the ready version's format, size and page total. Its `original` version file is a
    copy of the ready version's cleaned original under a new file id (`version_file` file ids are unique per
    owner; the copy goes if the transaction rolls back), and its first step is the format's start stage over that
    copy, as a pipeline restart. The ready version, its files, passages and points are not touched, and it serves
    until the new one is accepted. Any other state keeps the rules above (`needs_review`: in place).
  - discard: the version becomes `discarded` with `material_version.removal_pending` set, and its unended steps
    are cancelled. After the commit `VersionRemoval` runs once, as the owner, in three parts each safe to repeat:
    the page views, passages, outline, layers and outcomes (one transaction); the pieces of every version file;
    the `version_file` rows, the complete raw upload (`removing`, finished by the upload sweep) and the flag (one
    transaction). Step rows and the version row stay; they hold no content. `VersionRemovalSweep` (every
    `GMSHIELD_VERSION_REMOVAL_SWEEP_EVERY`, 10 min, the first right after the start) finishes every version still
    flagged, each as its owner; its list of flagged versions (`data.PendingRemovals`, `JdbcClient`) is the one read
    of a library table without an owner, and it reads ids only.
- `GET /api/v1/materials/{id}/report` answers `{outline: [{level, title, page}], unreadable: [{firstPage,
  lastPage}], warnings: [{code, count}]}` (`no-store`) while the newest version is `needs_review` or `ready`, and
  `request.not_found` (404) in any other state. `unreadable` holds runs of consecutive pages; the warnings are facts
  the backend derives: `report.pages_unreadable` (the unreadable pages), `report.pages_unopened` (those with no
  page view: their reading crashed) and `report.outline_empty` (count 0), each only when it holds. The three counts
  are the material's `pages` (`done`, `readByOcr`, `unreadable`).
- The page answer gains `outcome` (`read_directly`, `read_by_ocr`, `unreadable`, or null). An unreadable page with
  no page view now answers `{picture: null, lines: [], text: null, passages: [], outcome: "unreadable"}` instead
  of 404; its picture is still 404.
- `V13__version_removal.sql`: `material_version.removal_pending boolean not null default false`, and a partial
  index on `(updated_at, id) where removal_pending`.

## Photos as the pages of one material

_`materials`, FR-13, public contract 1.10.0, internal contract 1.6.0_

Several images become one ordered set: one material, one version, one tus upload per image.

- `POST /api/v1/image-sets` (`ImageSetController`, `materials.service.ImageSets`) takes `{name, kind?, language?,
  campaign? | system?, images: [{name, length}]}` and, in one transaction, creates the material (its name and
  details as a plain upload's), its version in `uploading` and one open upload per image at its place
  (`upload.position`, 1 to 500), each image's file name encrypted bound to its upload row (entity `upload`, field
  `name`). It answers `201 {id, materialId, expiresAt, images: [{position, uploadId}]}`; the set's id is its
  version's. The GM's "Enviar" confirms the order: there is no confirm route, and the order never changes. Past
  500 images or 2 GiB in all (`Uploads.MAX_IMAGES`, `MAX_LENGTH`): `upload.set_too_large` (413, params `maxImages`
  and `maxBytes`), nothing stored.
- Each image then goes through the tus routes at `/api/v1/uploads/{uploadId}`, with the usual part and whole-file
  SHA-256 checks and its 6 hours. A member's first bytes must be an image's (`Format.IMAGE_CODES`), else
  `upload.format_refused` (415, params `accepted` the image formats). A refused format, a whole-file mismatch
  (`upload.file_checksum_mismatch`, 422) or an expiry (the upload sweep) fails that member alone: its pieces go, its
  row stays `failed` with `failure_code`, and the version stays `uploading`. A failed member is "not found" to the
  tus routes.
- The set starts by itself (`Uploads.startIfReady`, with the version locked so two members completing at once start
  it once) when no member is open or failed and one at least is complete: the version becomes `waiting` with the
  format `images` (internal, never an accepted upload format) and the members' size in all, and its first step
  (stage `images`, input file the first member) is created. An image sent through the plain tus creation is a set
  of one: it starts at its completion like a PDF.
- `POST /api/v1/image-sets/{id}/images/{position}` (`{name, length}`) replaces the failed image at that place with
  a new open upload (`201 {position, uploadId, expiresAt}`); `DELETE` the same address leaves it out: the places
  after it move up by one (`upload.closeGap`), and the set starts when it is now whole, or, the last image left out,
  the version is `discarded` (`200 {materialId, versionId, state}`). An image that has not failed is
  `upload.image_not_failed` (409); another owner's set, an unknown or malformed id, a set no longer uploading and a
  place it does not have are `request.not_found` (404).
- The material view gains `imageSet: {id, images: [{position, uploadId, name?, state, offset, length, expiresAt,
  failure?}]}` while a set uploads (then `upload` is absent); `name` only while the image is not complete.
- The images step's claim input (internal contract 1.6.0) is `input: "images"` and `inputs: [{name:
  "image-<uploadId>", format}]`, the complete members in order; `openInput` streams each to that step only, checked
  against the step's version and owner. A step of an image version whose input is a file of the version (a restart
  or retry from the assembled original) gets `source` as before. `START_STAGES` maps `images` to the `images`
  stage, for the start, a restart, a retry and Reprocessar. The first report's `original` (the assembled PDF) marks
  every member `removing`, as a PDF's raw upload is; a discard removes them all.
- The upload sweep fails an expired member alone (`upload.expired`, its pieces removed) and discards a set nobody
  can finish any more: no member open, one at least failed, and every failed member past its expiry (version
  `discarded`, every member removed, complete ones included), so after 6 hours an unfinished set is gone.
- `V14__image_sets.sql`: `upload.position`, `upload.name` (encrypted), `upload.failure_code`, the state `failed`,
  and the version format `images`. Rolling back past V14 is safe only while no failed upload or `images` version
  exists.

## Index an accepted material

_`materials`, AD-10, internal contract 1.7.0_

The worker alone writes
Qdrant; the backend records index jobs and their inputs, never a vector.

- `IndexChanges`, kind `index.change` on the ingestion lane. The accept (`MaterialActions`) gives the version one
  job per run of at most 200 passages by ordinal, in the accept's transaction (an `index_change` row per job:
  owner, version, first and last ordinal). At the claim the input is `{source, owner, kind, language, tokenKey,
  passages: "passages"}`: the version's id, its owner, the material's kind and language (null when not given),
  and Base64 of `Vault.ownerTokenKey(owner)` (HKDF of the index key under `("index-token", owner)`, 32 bytes,
  never logged or stored). `GET …/inputs/passages` serves the run as JSON Lines `{id, ordinal, page, title,
  sectionPath, text}` (`title`: the last element of the section path, or empty; `sectionPath`, internal contract 1.41.0:
  the whole path, outermost first, empty without one), decrypted for that run only. A passage was indexed under its last
  title alone, so "Level 2: Channel Divinity" did not say which class it belongs to; a worker from index recipe "3"
  indexes the whole path and needs this backend, so deploy the backend first. Every `ready` version is then indexed
  again by the reconcile, with no book read again. Unlike a file
  input, the run is not streamed piece by piece: it is decrypted and buffered whole in the input's read transaction
  (at most 200 passages of at most 16,384 code points) and served from memory. The result must
  carry `indexRecipe` (`[A-Za-z0-9._-]{1,32}`, else `job.result_invalid`); it is kept on the row, and when no
  index change of the version is left unended and every row of its set reports one recipe,
  `material_version.index_recipe` records it. A superseded version keeps its points and its jobs run on.
- **Records runs (migration V36).** When the version has records, its set also holds runs of its
  records, after its passages runs: each takes the next 200 records by first page, then the rest of the page where
  it would end, so no page is split across two runs (`index_change.records` true; `first_ordinal` and `last_ordinal`
  hold the run's first and last page). A records run's claim input names `records: "records"` instead of
  `passages`, and `GET …/inputs/records` serves JSON Lines `{id, page, type, name, fields: [{name, value}]}` (the
  record's id, first page and core type key, its name and fields decrypted through `ExtractedRecords.readRange`, for
  that run only; the line `index.records_opened` logs the count). The worker writes one point per record, its id the
  record's id. The version records its recipe only once its records runs are done too, and the retry sweep moves a
  failed records run like a passages run (`records` kept). `ScopeReads.pendingPassages`, `indexing` and `failed`
  read passages runs only, so a pending or failed records run changes neither the keyword fallback nor the GM's
  notices (records have no keyword fallback; library search leaves them out of a search by name until their run
  is indexed, `ScopeReads.unindexedRecordRuns`). V36 is additive (`records boolean not null default false`); rolling back past it
  is safe only while no records row exists, and it leaves record points in Qdrant that an older worker's search
  would return, so each source's removal has to run again. Only a worker of this release reads a records run: an
  older one fails it with `index.input_invalid`, the retry sweep moves it (at most 3 times), and once its retries are
  spent the next reconcile (a backend start) cuts it again. Records exist only from pipeline "8", so deploy the
  backend, then the worker.
- **Reconcile with records runs.** `IndexReconcile` calls `IndexChanges.reconcile`: when every passages run of a
  stale version's set already reports the stated recipe, only its records runs are deleted and cut again (the line
  `index.records_restarted` logs ids and counts), so a records run that failed for good never makes the passages be
  indexed again, and the GM's notices stay as they are; the version records the recipe once the new records runs are
  done (at once when it has no record left to cut). Otherwise the whole set is created again, as before.
- The recipe (AD-10): `POST …/claims` takes an optional body `{indexRecipe}` (400 `request.invalid` for one that is
  not a recipe). A recipe other than the last one stated since the start (the first one always) publishes
  `jobs.service.IndexRecipeStated` after the claim, whatever its answer. `IndexReconcile` then runs off the
  request, one reconcile at a time: for each owner with a `ready` version under another recipe or none
  (`StaleIndexes`, the other read of a library table without an owner: ids only), in a transaction of its own as
  that owner, each such version with no unended index change gets a new set (its earlier rows go and its recipe
  is cleared). A claim without a body (a worker before 1.7.0) states nothing. A failed change leaves the version
  without a recipe; the retry sweep gives the failed run a new job (see the retry sweep below), and once its retries are used, the next
  start's reconcile indexes the version again.
- **Indexing at worker start (internal contract 1.12.0, public contract 1.16.0, migration V20).**
  - `PUT /internal/v1/index-recipe` takes `{indexRecipe}` (schema `IndexRecipeStatement`) and answers 204, or 400
    `request.invalid` for one that is not a recipe. It needs the worker's credential and no grant. It goes through
    `JobClaims.stateRecipe`, the same comparison as a claim: `IndexRecipeStated` is published only when the recipe
    differs from the last one stated (a claim's or a statement's), and the state is reset when publishing throws.
    The worker (from internal contract 1.12.0) states its recipe at every compatible check (at its start, then every
    30 s), so after a deploy the reconcile runs within one check, with no job claimed; restating every 30 s also
    covers a backend redeployed while the worker keeps running (the last recipe is kept in memory only).
  - A run is failed when its `index_change` row's job ended `failed` (`Jobs.failed`); a `cancelled` run is not.
    `ScopeReads.pendingPassages` counts failed runs as pending, so the keyword fallback still reads their passages;
    `ScopeReads.indexing` does not.
  - `IndexRetrySweep` (every `GMSHIELD_INDEX_RETRY_EVERY`, 10 min, the first one period after the start; switched off
    by `gmshield.materials.index-retry-sweep.enabled=false`) visits each owner with a failed `index.change` job
    (`Jobs.ownersWithFailed`: ids only) as that owner, in a transaction of its own. Each run of a `ready` or
    `superseded` version whose job failed and whose `retries < 3` gets, under the version lock, a new
    `index.change` job for the same ordinal range: the row moves to the new job (`job_id` is the key; the failed job
    row stays as history) and `retries` goes up by 1 (line `index.change_retried`). It never starts a whole version
    again, and never reads a worker's failure code. `IndexChanges.start` (an accept, a reconcile) begins every row at
    0, so a run that used its 3 retries is indexed again by the next reconcile only.
  - `V20__index_change_retries.sql` adds `index_change.retries smallint not null default 0` (0 to 3). Additive: the
    previous release keeps working on it.
  - `CurrentConversation.indexingFailed` (schema `IndexingFailure`, required and nullable) is `{passages, retrying}`:
    the distinct in-scope passages of the merged failed runs (at least 1), and whether any of those runs has
    `retries < 3`; null when none failed. `indexing` is unchanged.
  - `Scopes.MAX_PENDING` is 5,000 per tier (the worker reads them within a time budget); the line
    `scope.question_input` logs `pendingLeftOut`, the pending passages past it.
  - **Deploy order: backend, then frontend (its minimum public contract becomes 1.16.0), then worker (it states its
    recipe only to a backend at 1.12.0 or later; its minimum stays 1.11.0).** The worker and the frontend do not
    depend on each other here. Roll back in the reverse order.
- `IndexRemovals`, kind `index.removal` on the ingestion lane: a discard cancels the version's unended index
  changes and creates one in its transaction (a material's deletion reuses it); its input is `{source, owner}`,
  and the worker deletes the points by a filter on both.
- `V15__index_jobs.sql`: `material_version.index_recipe`, `index_change` and `index_removal` (library tables, every
  key with the owner; `index_removal` has no reference to the version so it outlives a deleted one). This release
  writes them at once (decided by the owner, 2026-11-18: no earlier release holds an index row). **A backend rolled back below
  this release must first cancel every unended `index.change` and `index.removal` job**, as `Jobs.cancel` ends a
  job (the grant and claim times cleared, the claim id kept), with the backend stopped, as `gmshield_backend`:

  ```sql
  update job set state = 'cancelled', grant_hash = null, claim_renew_at = null, claim_lapses_at = null,
                 outcome_code = null, updated_at = now()
   where kind in ('index.change', 'index.removal') and state in ('waiting', 'offered', 'running');
  ```

  Their messages left in `gmshield:work:ingestion` are refused at the claim (`job.not_offered`) and acknowledged.
