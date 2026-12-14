# Conversations, questions and drafts

The `conversations` module holds a campaign's conversations and the turns in them: questions answered from the scope, library search, drafts written with an agent, rule and balance checks, and the creation assistants' areas. This file starts with how a question is asked and answered (the turn, its job, its events and its references) and then covers each behaviour built on it. Saving a draft as an artifact is in [artifacts.md](artifacts.md).

## Ask a question

_`conversations`, public contract 1.11.0, internal contract 1.10.0_

The module
may use `shared`, `jobs`, `scope`, `library`, `vault` and `limits`. `/api/v1/conversations/**` and `/api/v1/turns/**` join
the library routes (`LibraryOwnerFilter`): the session's account is the owner.

- `GET /api/v1/conversations/current` answers `{campaignId, hasSources, indexing}`: the current campaign, whether
  `Scopes.resolve(campaign, STARTING)` has an allowed source or a pending passage (from public contract 1.15.0, read
  through `Scopes.status`: an allowed source), and how many of that scope's passages are still waiting for search. No
  campaign is 404 `request.not_found`.
- `POST /api/v1/campaigns/{campaignId}/turns` with `{question}` (1 to 4,000 code points, not blank; else 400
  `request.invalid`) answers 201 `{id, conversationId, language}`. In one transaction: the campaign's one
  conversation (made on the first question), the turn with the question encrypted (binding `turn`/`question`),
  `ScopeSettings.STARTING` frozen on it and its language, and its job of kind `question.answer` on the interactive
  lane. Another owner's campaign, an unknown one or a malformed id is 404, with nothing recorded. The language is
  `pt-BR`, `en` or null when unsure (`Languages`: a count of each language's short words, no library, no model).
  Only the turns asked since the page opened are shown (decided by the owner, 2026-11-18); the turns of a conversation are listed through
  [Conversations by area](#conversations-by-area): a campaign has many conversations by area, each with its turns.
- `GET /api/v1/turns/{turnId}/events` is `text/event-stream` (`TurnStreams`): the stored events after
  `Last-Event-ID` (0 when absent or not a number), then new ones, each `id:` its sequence (1, 2, … per turn) and
  named `delta {text}`, `citation {passageId, offset}`, `done {silent, references}` (see "The end" below) or
  `error {code}` (the public document names `TurnDeltaEvent`, `TurnCitationEvent`, `TurnDoneEvent` and
  `TurnErrorEvent`). A comment `: keep-alive` goes out
  after 15 s without an event (`gmshield.conversations.keep-alive`); the stream closes after `done` or `error`, or
  after 30 min (`gmshield.conversations.stream-timeout`). The database is the stream's truth: each stream runs on a
  virtual thread as the turn's owner (captured before it starts), is woken after each commit that stores an event,
  and polls every second (`gmshield.conversations.poll`) as a backstop, so replay, a reopened stream and a second
  instance need nothing more. A client that leaves never touches the job. Another owner's turn is 404.
- `AnswerJobs` (`question.answer`, interactive, `callsModel(job)`): its input is `Scopes.questionInput` of the turn's
  campaign under its frozen settings, its passages `Scopes.passages` within that scope.
- `POST /internal/v1/jobs/{jobId}/claims/{claimId}/events` (`jobs`), with `X-Job-Grant`: `{batch, events: [{type:
  delta, text} | {type: citation, passageId, offset}], usage: [{callId, responseId?, input, cacheRead, cacheWrite,
  output, reasoning, estimated?}]}` answers `{stop}`: true once the GM stopped the answer (see the stop route below). A
  malformed body is 400 `request.invalid`
  first; then the grant (403 `job.grant_refused`); then the batch (400 `job.events_invalid`: a number below 1, more
  than 500 events, a delta of 0 or more than 16,384 code points, a citation without its id or with a negative
  offset, more than 16 usages, a usage without its call id or with a negative count). On the job's locked row, as the
  owner, `JobHandler.events(job, batch)` stores it (default 403 `job.events_refused`, so `jobs` depends on no feature
  module): `batch` starts at 1 per claim; a repeated `(claim, batch)` is accepted and stored once; a gap is 409
  `job.batch_out_of_order` with nothing stored. Each batch is one encrypted JSON array (binding
  `turn_event_batch`/`payload`) whose events take the turn's next sequences. Its usage goes, in the same
  transaction, to `jobs.service.UsageReports`, which `limits` implements (`ModelUsage`): one `model_call_usage` row
  per call id (`ON CONFLICT DO NOTHING`) with the job, owner, the attempt's provider, model and tier, the response id
  and the token counts, and whether they are the worker's estimate (`estimated`), and its cost.
- The end: `completed` stores the turn's source references (described below), then appends `done`; the job's end in
  `failed` appends `error {code}` and stores no reference (a failed attempt that is retried appends nothing). **No splice:** once a turn has a posted batch holding an event (`JobHandler.delivered`; usage alone shows the GM nothing), a failed outcome
  ends the job as with `retry: false`, and a lapsed claim ends it `failed` with `job.claim_lapsed`: it is never offered
  again.
- **Sources under every answer (public contract 1.12.0; the internal contract stays 1.10.0).** In
  `AnswerJobs.completed`, inside the transaction that appends `done`, the passage ids of the turn's stored citations
  (in sequence order) are read again within the turn's scope, rebuilt from its frozen settings:
  `Scopes.references(scope, ids)` (through `ScopeReads.places`) keeps only the passages of the owner whose version
  is an allowed source still `ready`, and decrypts only the section path and the material's name, never a passage's
  text. An unknown, foreign or out-of-scope id is dropped, never refused; the line `conversation.references_stored`
  carries the cited, dropped and stored counts only (`cited` and `dropped` count distinct cited passage ids, not
  citation events). One reference per distinct place `(versionId, sectionPath,
  page)`, numbered 1…n by first citation, each with its `passageIds`. They are stored by value in `turn_reference`
  (`V18__turn_references.sql`, a library table): turn, number, version id, material id, page, passage ids, and the
  material's name and the section path encrypted (bindings `turn_reference`/`material_name` and
  `turn_reference`/`section_path`). No reference row points at `material_version` or `material`.
- The `done` event's data is built when it is streamed, from `turn_reference`: `{silent, references: [{number,
  materialName, sectionPath: […], page, passageIds: […], removed}]}` (`TurnDoneEvent`, `TurnSourceReference`).
  `silent` is true exactly when `references` is empty: the frontend then shows the one "the sources say nothing"
  sentence. `removed` is true when the reference's version is gone, `discarded` or pending removal, or its material
  is gone (`Scopes.removedVersions`), as of the moment it is sent, so a replay from `Last-Event-ID` shows the current
  state. Delta, citation and error data do not change. While a turn's model knowledge is off (the default; see [Model knowledge only when the GM turns it on](#model-knowledge-only-when-the-gm-turns-it-on)),
  every completed turn therefore has a reference or is silent, unless it holds the GM's own content
  (from public contract 1.98.0: [The GM's own content is not silent](#the-gms-own-content-is-not-silent)). Rolling back below this release: roll the frontend
  back first (the reverse of the deploy order; the frontend of that release requires public contract 1.12.0 and reports
  unhealthy against an older backend), then the backend; `turn_reference` is then left unread.
- **Stop an answer (public contract 1.13.0, internal contract 1.11.0).** `POST /api/v1/turns/{turnId}/stop`
  answers 204 for any turn of the owner, whatever its state (so repeating it is safe), and 404 `request.not_found` for
  anything else. `Conversations.stop` runs in the owner's transaction and first locks the turn's job row (`Jobs.lock`:
  the lock the batch and outcome paths take first, so a stop and a batch are strictly ordered). A `waiting` or
  `offered` job is cancelled (`Jobs.cancel`); a `running` one keeps its claim, so the worker can still post usage and
  report. Unless the turn already has a final event, `AnswerJobs.stop` then stores the references of the citations so
  far (as `completed` does), appends `done` marked stopped (stored as `{"type": "done", "stopped": true}`) and sets
  `turn.stopped_at`: the GM's stream ends at once, before the worker hears of it. From then on: a batch stores no
  event (its usage is still recorded; line `conversation.batch_after_stop`), the reply to each batch is `{stop: true}`
  (`JobHandler.stopRequested`, read in the batch's locked transaction), `completed` and `failed` add no event and no
  reference (line `conversation.turn_already_ended`), and `delivered` is true, so a stopped job is never offered
  again, whether its claim lapses (`job.claim_lapsed`) or a failure is reported. A disconnect never stops a job: only
  this route does. The `done` event's data gains `stopped` (always present), and `silent` is true exactly when the
  answer was not stopped and has no reference: a stopped answer is never the silent one. A usage may say `estimated`
  (default false), stored in `model_call_usage.estimated`: the worker estimates a call it stopped before the provider
  sent its usage. `V19__answer_stop.sql` adds `turn.stopped_at timestamptz null` and `model_call_usage.estimated
  boolean not null default false`; both are additive, so the previous release keeps working on this schema. **Deploy
  order: backend, then worker (its minimum internal contract becomes 1.11.0), then frontend (its minimum public
  contract becomes 1.13.0).** Roll back in the reverse order. The `job.failed` line of a lapsed claim now logs its
  real code (`job.claim_lapsed` or `job.attempts_exhausted`).
- **Open the cited page (public contract 1.14.0; the internal contract and the worker do not change).**
  `GET /api/v1/turns/{turnId}/references/{number}/pages/{page}` answers one page of the version a stored source
  reference names, with the same shape as `MaterialPageView` (the OpenAPI document points at that schema), and `GET
  …/pages/{page}/picture` streams its WebP picture (`image/webp`, `Content-Length`, `nosniff`); both `no-store`. The
  path is the ground (AD-9): "a source reference stored with a turn of that campaign". `Conversations` checks that the
  owner's turn exists, that its conversation's campaign is the owner's and that the turn has a reference with that
  number; `Scopes.referencePage`/`referencePicture` then serve the page from the stored `versionId` and `materialId`
  through `ScopeReads.versionPage`/`versionPicture`, which reuse `Materials.versionPage` (the review ground's read).
  The cited version is served even when a newer one was accepted since (`superseded`), never once it is removed
  (`Scopes.removedVersions`' rule) or neither `ready` nor `superseded`; any page from 1 to its page total, one per
  request. Everything else is 404 `request.not_found`: another owner's turn, a malformed or unknown id or number, no
  such reference, a removed version, a page out of range, a page with no view (an unreadable page with no view answers
  `picture: null`, `outcome: unreadable`, as on the review ground) and, for the picture, a page with no picture. No
  page is ever served on a passage or material id the client sends. The materials route keeps `?ground=review` only
  (`ground=reference` stays 400). Lines (`conversation.reference_page`, `conversation.reference_picture`,
  `scope.reference_page`) carry ids and numbers only. No migration. **Deploy order: backend, then frontend (its
  minimum public contract becomes 1.14.0).** Roll back in the reverse order.
- **The indexing count (public contract 1.15.0; the internal contract and the worker do not change).**
  `CurrentConversation.indexing` (schema `IndexingCount`) is `{remaining}` (an integer, at least 1), or null when
  nothing in scope is pending. The frontend shows it as "Preparando as fontes para busca: faltam {remaining} trechos".
  Polling: while the tab is visible, every 5 s, the frontend reads `current` again; a failed read keeps the number;
  polling stops after 10 minutes of unchanged successful reads, and resumes on a new count from the page.
  `current` now asks `Scopes.status(campaign, STARTING)` instead of `resolve`: one look-up of the in-scope sources
  (the campaign and system tiers' `ready` versions, as `resolve` takes them), `hasSources` from those sources alone
  (a pending passage always belongs to one, so its meaning is unchanged), and `indexing` from `ScopeReads.indexing`;
  no pending passage id is loaded (`Scopes.indexing` answers the count alone). `remaining` is the number of distinct
  passages of those versions covered by an unended (`waiting`, `offered` or `running`) `index.change`: one `count`
  query per run's ordinal range (`MaterialStore.countPassages(version, first, last)`, overlapping runs merged first),
  so no passage id or text is loaded. It only falls as runs end, unless something new is accepted. An ended (`done`,
  `failed`, `cancelled`) change, a version of another campaign or of a switched-off tier, and another owner's are not
  counted. The line `scope.indexing` carries ids and counts only, at DEBUG (it comes every 5 s per open tab). No migration.
  - Indexing starts at the worker's start since internal contract 1.12.0, and failed changes are reported apart
    (`indexingFailed`; "Indexing at worker start" in [materials.md](materials.md#index-an-accepted-material)).
  - **Deploy order: backend, then frontend (its minimum public contract becomes 1.15.0).** Roll back in the reverse
    order.
- `V17__conversations.sql`: `conversation`, `turn`, `turn_event_batch` (library tables, every key with the owner;
  `(claim_id, batch)` unique; a final event has no claim or number) and `model_call_usage` (keyed by call id, written
  through `JdbcClient` in the caller's transaction). **A backend rolled back below this release must first cancel
  every unended `question.answer` job**, with the backend stopped, as `gmshield_backend`:

  ```sql
  update job set state = 'cancelled', grant_hash = null, claim_renew_at = null, claim_lapses_at = null,
                 outcome_code = null, updated_at = now()
   where kind = 'question.answer' and state in ('waiting', 'offered', 'running');
  ```

- Lines carry ids, counts and codes, never a question, an answer's text or a passage's text.

## The campaign's version leads

_`conversations`, public contract 1.26.0, internal contract 1.14.0, migration V28_

The tier shown with an answer is always the backend's: the worker copies `JobPassage.tier` onto
each passage it hands the model and never works one out.

- **The tier marker.** `JobStreamEvent` gains type `tier` with a field `tier` (`campaign`, `system` or `other`) and
  `offset`: the model opened a tier's version of the answer there (the campaign's first, then each other tier's as
  an alternative, when the sources disagree). A `tier` event with any other field, no offset, a negative one, or
  another word is `job.events_invalid` (400, nothing stored). `AnswerJobs.events` drops a marker whose tier has no
  source in the turn's frozen scope (`conversation.tiers_dropped`, a count) and stores the rest encrypted with the
  batch's events, like a citation (`{"type": "tier", "tier", "offset"}`). The stream relays it as the public event
  `tier` (`TurnTierEvent` `{tier, offset}`) and replays it after `Last-Event-ID`.
- **The reference's tier.** `turn_reference.tier` (V28, nullable, checked to the three words) is written once with
  the reference, from `ResolvedScope.tierOf(versionId)` on the turn's frozen scope (`CitedPlace.tier`): a source that
  leaves the scope, or is removed, keeps the tier it had. `TurnSourceReference` gains an optional `tier`; a row
  written before V28 has none, shows no tier and still opens. No backfill.
- Deploy order: backend → frontend → worker. The backend first (V28 is additive; a 1.13 worker never sends a
  `tier` event), then the frontend (its minimum becomes 1.26.0), then the worker (its minimum becomes 1.14.0).
  Rolling the backend back below 1.26.0: the column is ignored, and the worker and the frontend must go back first.

## Model knowledge only when the GM turns it on

_`conversations`, `scope`, public contract 1.27.0, internal contract 1.15.0, no migration_

The campaign's `modelKnowledge` switch (stored since V27, frozen on each
turn since V17) now reaches the worker and decides whether an answer may hold a part from the model's own knowledge.

- **The question input.** `Scopes.questionInput` adds `modelKnowledge` (boolean, always present): the switch of the
  scope's settings, which for an answer job are the turn's frozen settings, so a change applies from the next
  question. It changes no source, no pending passage and nothing the passages route hands over. The worker gives the
  model a fixed extra rule only when it is true, and reads an absent field as false.
- **The model tier word.** `JobStreamEvent.tier` (internal 1.15.0) and `TurnTierEvent.tier` (public 1.27.0) allow
  `model`: the model's own knowledge starts at that offset. It is a turn-event tier word only (`JobEvent.MODEL`,
  `TurnEvent.MODEL`): `Tier`, `JobPassage.tier`, `turn_reference.tier` and `TurnSourceReference.tier` keep their
  three words, so a reference never carries it. The batch check accepts it with the same fields as any tier marker.
  `AnswerJobs.events` stores a `model` marker only when the turn's frozen `modelKnowledge` is on; otherwise it is
  dropped (`conversation.tiers_dropped`) and never relayed. A kept one is stored, relayed and replayed like any tier
  marker.
- **The done event.** `TurnDoneEvent` gains the required `modelKnowledge` (the turn's frozen switch, read from the
  turn row, so a turn asked before 3.8 answers its stored value), and `silent` becomes "not stopped, no reference
  and no `model` tier event". `Conversations.ending(turnId)` reads the references, the switch and whether a `model`
  marker was stored (it reads the turn's events only when the switch is on) in one transaction, when `done` is sent.
  The frontend uses `modelKnowledge` to offer the scope under a silent answer only when the switch was off.
  From public contract 1.98.0 an `own` tier event also makes a turn not silent, whatever the switch
  ([The GM's own content is not silent](#the-gms-own-content-is-not-silent)).
- Deploy order: backend → worker → frontend. The backend first (a 1.14 worker ignores the new input field and never
  sends a `model` marker), then the worker (its minimum becomes 1.15.0; the old frontend cannot turn the switch on,
  so nothing it can set is ignored), then the frontend (its minimum becomes 1.27.0), last so the switch only turns
  on once the worker honours it. Rolling the backend back below 1.27.0: the frontend and the worker must go back
  first.

## Search the library

_`conversations`, `scope`, public contract 1.28.0, internal contract unchanged 1.15.0, migration V29_

A GM finds a passage by meaning or exact words without asking a question. Search is a job
on the interactive lane, like a question, and its text is never matched in SQL.

- `POST /api/v1/campaigns/{campaignId}/searches` with `{query, tier?, materialId?}` answers 202 `{id}`
  (`createSearch`). The query is 1 to 500 code points, not blank; `tier` is `campaign`, `system` or `other`;
  `materialId` a material's id; each filter may be absent or null. Anything else is 400 `request.invalid`, a campaign
  that is not the account's 404 `request.not_found`, with nothing recorded. In one transaction (`Searches.create`):
  the `search` row with the query encrypted (binding `search`/`query`), its filters and state `pending`, and its job
  of kind `library.search`; then the owner's searches past the newest 20 are pruned (their unended jobs cancelled,
  then their results and rows).
- `GET /api/v1/searches/{searchId}` answers `{id, campaignId, query, tier, materialId, state, code?, results}`
  (`getSearch`, schema `Search`): `state` is `pending`, `done` or `failed`; `code` only when failed; `results` (empty
  unless done) up to 20 `{passageId, versionId, materialName, sectionPath, page, firstWords, tier}` in rank order.
  Each stored result is re-read on every `GET` within the campaign's **current** scope narrowed by the search's
  filters (`Scopes.results`): one whose source left the scope since (a tier or material switched off, a version no
  longer `ready`) is dropped, never refused, and the tier is the one the scope gives now. `firstWords` is the
  passage's text with its runs of white space made one space, cut to its first 160 code points at a word boundary.
  Another owner's search, an unknown or malformed id, a pruned one, and one whose campaign was deleted since are the
  same 404. `/api/v1/searches/**` joins the library routes (`LibraryOwnerFilter`). The result's page opens on the
  ground of the current scope (`getScopeSourcePage`); there is no new ground.
- **The scope narrowed (`ScopeFilter`).** `Scopes.resolve(campaign, settings, filter)` and `resolveSources(…)` keep
  only the allowed sources the filter keeps, before the pending passages are read: a tier filter empties the other
  tiers' `sources` and `pending`, a material filter keeps only that material's version (and its pending passages).
  A filter only narrows: a tier or material switched off, or a material in no tier, leaves nothing.
- **The job (`SearchJobs`, `library.search`, interactive, `callsModel(job)` false).** Its input is
  `Scopes.searchInput`: the question input's shape (`{query, owner, modelKnowledge, tiers: [{tier, sources,
  pending}], tokenKey}`) with `query` in place of `question`, within the search's campaign's current stored settings
  narrowed by its filters. Its passages route (the worker reads the candidates' text to put the exact query first)
  serves that same narrowed scope through `Scopes.passages`, so an id outside it is 403 `scope.passage_refused`.
  `completed` takes `result.ids`: 0 to 20 distinct passage ids in rank order (anything else is 400
  `job.result_invalid` and the search stays pending). Every id is checked against the narrowed scope first
  (`Scopes.references`, which decrypts no text): when any is not a passage of an allowed source still `ready`, the
  whole result is refused and the search ends `failed` with `scope.passage_refused` (the job itself is done).
  Otherwise `search_result` stores each id with its rank, version and tier, and the search ends `done`. The job's end
  in `failed` (a reported failure or a lapsed claim after the last attempt) ends the search `failed` with its code.
- The worker's side: `GMshield-worker` `lanes/search.py` (README there). Its result is ids only.
- `V29__search.sql`: `search` (owner `@TenantId`, campaign with a reference to it, job, encrypted query, tier,
  material by value, state, code: a failed search has one and only it) and `search_result` (search, rank 1 to 20,
  passage, version and tier by value; a (search, rank) and a (search, passage) once). Library tables: every key
  with the owner, JPA and JPQL only. The campaign's and the system's deletion (`SystemConversationsDeletion`)
  cancel the searches' jobs with the answers' and remove the searches with their results; a material's deletion takes
  none (the next read drops its results).
- Lines (`search.created`, `search.done`, `search.failed`, `search.result_refused`, `search.read`,
  `search.results_dropped`, `scope.search_input`, `scope.results_read`) carry ids, counts and codes, never the query
  or a passage's text.
- Deploy order: backend → worker → frontend. The backend first (V29 is additive; nothing creates a search until the
  frontend does), then the worker (it adds the `library.search` handler), then the frontend (its minimum becomes
  1.28.0). **A backend rolled back below this release must first cancel every unended `library.search` job**, with
  the backend stopped, as `gmshield_backend`; the two tables are then left unread:

  ```sql
  update job set state = 'cancelled', grant_hash = null, claim_renew_at = null, claim_lapses_at = null,
                 outcome_code = null, updated_at = now()
   where kind = 'library.search' and state in ('waiting', 'offered', 'running');
  ```

## Conversations by area

_`conversations`, public contract 1.29.0, internal contract 1.16.0, migration V30_

A campaign has many conversations, each in one area of the sidebar: `questions` (Consultas) or
`rules` (Criação de Regras). A conversation is made by its first question, never by "Nova conversa", so none is
empty. Deleting one is [Delete a conversation](#delete-a-conversation).

- `V30__conversation_areas.sql`: `conversation` gains `area` (checked to the two words; existing rows `questions`),
  `name` (bytea, null until the GM renames it; vault binding `conversation`/`name`), `version` (Hibernate `@Version`,
  raised by a rename only) and `last_asked_at` (an existing row takes its newest turn's time; asking moves it forward
  by one JPQL bulk update that never moves it back and never raises the version, so an open rename stays valid). The unique key
  `conversation_owner_campaign_key` is dropped, and `conversation_owner_campaign_area (owner_id, campaign_id, area,
  last_asked_at)` serves the lists.
- `GET /api/v1/campaigns/{campaignId}/conversations?area=&limit=&offset=` (`listConversations`) answers `{items:
  [{id, area, name, questions, createdAt, lastAskedAt, version}], nextCursor?, total}`: the area's conversations,
  the most recently asked first (then by id), `limit` 1 to 50 (20 by default), `offset` 0 to 100,000; `nextCursor`
  is the next page's offset as text, absent on the last. A missing or unknown area, a limit or an offset outside its
  range is 400 `request.invalid`; a campaign that is not the account's is 404.
- `GET /api/v1/conversations/{id}` (`getConversation`) answers `{id, campaignId, area, name, version}`;
  `GET /api/v1/conversations/{id}/turns` (`listConversationTurns`) answers `{items: [{id, question, language,
  createdAt, events: [{sequence, type, data}]}]}`: the newest 200 turns, oldest first, each event's `data` as the
  stream sends it (a `done`'s built when read, as on the stream). A turn still being answered has no final event
  yet; its stream continues after its last sequence.
- `PATCH /api/v1/conversations/{id}` (`renameConversation`) with `{version, name}`: the name trimmed, 1 to 120
  code points (else 400 `request.conversation_name_invalid`, params `min` and `max`; a missing or null `name` too),
  stored encrypted; a version the row has left is 409 `request.stale_version`; no version or a malformed body is 400
  `request.invalid`.
- `name`, in every view, is the stored name, or else the first question's first 60 code points cut at a word
  boundary (`Searches.firstWords`).
- `POST /api/v1/campaigns/{campaignId}/turns` gains optional `conversationId` (continue it: it must be one of this
  campaign's conversations, else 404 with nothing recorded) and `area` (start a new conversation of it; with
  `conversationId` it must be that conversation's, else 400). With neither, the campaign's latest `questions`
  conversation is continued (made when it has none), as before, so the previous frontend keeps working during the
  deploy. `GET /api/v1/campaigns/{campaignId}/conversation` answers that same latest `questions` conversation.
- Every one of these routes answers `no-store`, and another account's conversation, an unknown or malformed id and
  one of a campaign being deleted (and a conversation being deleted) are the same 404
  `request.not_found`.
- **History (internal 1.16.0).** `AnswerJobs.input` adds `history: [{question, answer}]` after
  `Scopes.questionInput` (whose `textInput`, shared with the search input, is unchanged): the last 6 turns before
  this one in its conversation that ended `done` and were neither stopped nor dismissed
  (`Conversations.history`), built for each claim (so a claim already made keeps what it was given), oldest first,
  each answer its joined `delta` texts (they hold no citation marker) cut at 4,000 code points; `[]` for a first
  question.
  Retrieval still reads the question alone, and the history is never a source: the worker puts it inside the
  document delimiter as escaped data and never gives its ids. The line `conversation.history_read` carries the count
  only. From internal 1.37.0 the turns older than these six reach the model through a stored summary
  ([A running summary of a chat's older turns](#a-running-summary-of-a-chats-older-turns)).
- Lines (`conversation.created`, `conversation.renamed`, `conversation.history_read`, `conversation.turn_recorded`
  with its area) carry ids, counts and words, never a name, a question or an answer.
- Deploy order: backend → worker → frontend. The backend first (V30 is additive for the previous release, whose
  inserts take the defaults; a 1.15 worker ignores the unknown `history` field), then the worker (its minimum
  becomes 1.16.0), then the frontend (its minimum becomes 1.29.0). Rolling the backend back below 1.29.0: the
  frontend and the worker go back first; the old backend continues the oldest conversation of a campaign whatever
  its area, and ignores the names.

## Delete a conversation

_`conversations`, public contract 1.30.0, migration V31, AD-22_

The
recorded, resumable deletion of a system ([library.md](library.md#library-and-its-owner), "Delete a system"), extended to a `deletion` row of kind `conversation`, recorded
as a material's is ([materials.md](materials.md#delete-a-material-remove-a-superseded-version)). What goes: the conversation, its turns, their event batches, `turn_material_off`
rows and source references. Nothing of the other conversations, its campaign, the searches or the materials changes;
`model_call_usage` stays (it names a job, never a turn). No undo, no bulk delete.

- `V31__conversation_deletion.sql`: `conversation.state` (`ready` | `deleting`, default `ready`, checked), and
  `deletion_kind_check` widened with `conversation`. Additive: the previous release neither reads nor writes the
  state (its inserts take the default).
- `GET /api/v1/conversations/{id}/deletion` (`getConversationDeletion`) answers `{questions}` (its turn count), what
  the confirmation dialog names.
- `DELETE /api/v1/conversations/{id}` (`deleteConversation`) answers 202 with no body. `Conversations.delete` checks
  the conversation (the account's, `ready`, its campaign the account's), then `SystemDeletion.deleteConversation`
  writes, in one transaction, the `deletion` row (once per target) and each handler's `prepare` with
  `Going.ofConversation(id)`: `conversations` sets `state = 'deleting'` (a JPQL bulk update after the owner's row was
  read: it never raises the version) and locks and cancels the conversation's unended answer jobs; `not_before` is
  the latest lapse of those claims, or now. `materials` and `scope` ignore it. `library` keeps the id opaque. Logs:
  `conversation.delete`, `library.conversation_deleting`, `conversation.deletion_prepared`, then
  `conversation.deletion_removed` and `library.conversation_deleted` (ids, counts and times only).
- From that commit the conversation is `request.not_found` everywhere: its campaign's list and `total`, GET, `/turns`,
  PATCH, DELETE and `/deletion`, a question naming it, the area-less question's latest `questions` conversation (the
  question continues the next latest one, or makes one), `GET /campaigns/{id}/conversation`, a campaign's or a
  system's deletion counts; and its turns' events, stop and reference pages and pictures. The cancel ends the answer
  jobs' claims (a later worker call is refused, `job.grant_refused`); a job call already under way when the
  conversation turned deleting still reads it (`Conversations.storedEvents`,
  `ConversationStore.findConversationAnyState`) and ends normally.
- Removal at `not_before`, as a one-shot after the commit and through the sweep (which resumes it after a restart):
  in one transaction the references, then each turn with its batches and materials-off rows, then the conversation;
  then `deletion.done_at`. Every step is safe to repeat.
- A campaign or a system deleted meanwhile takes the conversation too (`conversationsOfCampaigns` reads every state);
  the conversation's own deletion then finds nothing left and is marked done.
- Deploy order: the backend first, then the frontend (its minimum public contract becomes 1.30.0). The worker does
  not change. After a rollback a deleting conversation shows again, with whatever its removal has not removed yet;
  that release's sweep takes a pending `conversation` row as a system it cannot find and marks it done. **Before
  rolling forward again**, make such conversations ready, or they stay `deleting` (hidden) forever with no pending
  deletion to remove them, so the GM can delete them again:
  ```sql
  update conversation c set state = 'ready'
   where c.state = 'deleting'
     and not exists (select 1 from deletion d where d.kind = 'conversation' and d.target_id = c.id
                                               and d.done_at is null);
  delete from deletion d
   where d.kind = 'conversation' and d.done_at is not null
     and exists (select 1 from conversation c where c.id = d.target_id);
  ```
  The second statement drops the record the old sweep ended without removing anything: a deletion is recorded once
  per target, so it would otherwise answer a new delete of the conversation as not found.

## Dismiss an answer

_`conversations`, public contract 1.31.0, migration V32, FR-31_

The GM removes an
answer they do not want from the conversation, with an undo. No list of dismissed answers.

- `V32__turn_dismissal.sql`: `turn.dismissed_at timestamptz` (null: shown). Additive: the previous release neither
  reads nor writes it.
- `PUT /api/v1/turns/{id}/dismissal` (`dismissTurn`) answers 204 and sets `dismissed_at` when it is null;
  `DELETE /api/v1/turns/{id}/dismissal` (`restoreTurn`) answers 204 and clears it. Both are safe to repeat, and
  neither moves the conversation's version or `last_asked_at`. Only an ended turn is dismissed (`stopped_at` set, or
  its last stored event `done` or `error`): otherwise 409 `conversation.turn_running` and nothing changes. Another
  account's turn, an unknown or malformed id and a turn of a deleting conversation are 404 `request.not_found` on
  both routes (`Conversations.shown`).
- `TurnEntity.dismissedAt` is mapped `updatable = false`: only the store's JPQL bulk updates
  (`JpaConversationStore.markDismissed`, `clearDismissed`, each after the owner's row was read) write it, so a stop's
  full-row flush of a turn loaded before a dismissal committed never undoes it (`ConversationStateIntegrationTest`).
- From the dismissal's commit: `newestTurns` (so `/turns` and `Conversations.history`), `turnCount` and `turnCounts`
  (the list's `questions`, `GET /campaigns/{id}/conversation` and `/deletion`) take shown turns only. The history is
  built for each claim of a question's job (a lapsed claim re-offered builds it again), so a claim already made keeps
  the history it was given. Unchanged: the default name (`firstTurns` still takes the first
  question, dismissed or not, so a name never changes on its own), the turn's own routes (events, stop, references
  and their pages), and the conversation's deletion (`turnsOf` takes every turn).
- Lines `conversation.turn_dismissed` and `conversation.turn_restored` carry the owner, the turn and whether it
  changed.
- Deploy order: the backend first, then the frontend (its minimum public contract becomes 1.31.0). The worker and
  the internal contract (1.16.0) do not change. After a rollback every dismissed turn shows again and is sent as
  history again; rolling forward hides them again.

## Bookmark an answer

_`conversations`, public contract 1.32.0, migration V33, FR-34, FR-36_

The GM
saves a useful answer and finds it again from a list across all their campaigns. No notes or folders.

- `V33__turn_bookmark.sql`: `turn.bookmarked_at timestamptz` (null: not saved) and the partial index
  `turn_owner_bookmarked` on `(owner_id, bookmarked_at)` where it is not null. Additive: the previous release
  neither reads nor writes it.
- `PUT /api/v1/turns/{id}/bookmark` (`bookmarkTurn`) answers 204 and sets `bookmarked_at` when it is null;
  `DELETE /api/v1/turns/{id}/bookmark` (`unbookmarkTurn`) answers 204 and clears it, whatever the turn's state. Both
  are safe to repeat (a second save keeps the first time), and neither moves the conversation's version or
  `last_asked_at`. Only a done turn is saved (not stopped, its last stored event a `done` not marked stopped, and
  not silent: it has a source reference, a model-knowledge part on a turn whose model knowledge was on, or, from
  contract 1.98.0, a part with the GM's own content, as the `done` event's `silent` says): a running, stopped, failed or silent one is 409 `conversation.turn_not_done` and
  nothing changes. Another account's
  turn, an unknown or malformed id and a turn of a deleting conversation are 404 `request.not_found` on both routes.
- `TurnEntity.bookmarkedAt` is mapped `updatable = false`, as `dismissedAt`: only the store's JPQL bulk updates
  (`JpaConversationStore.markBookmarked`, `clearBookmarked`) write it (`ConversationStateIntegrationTest`). Deleting
  a turn by any route (its conversation, campaign or system) deletes the row, so the bookmark goes with it.
- `GET /api/v1/conversations/{id}/turns`: each turn gains `bookmarked`.
- `GET /api/v1/saved-answers?limit&offset` (`listSavedAnswers`, under the library routes' session edge) answers
  `{items, nextCursor, total}` as the conversations list does: ordered `bookmarked_at desc, id desc`, `limit` 1 to
  50 (default 20), `offset` 0 to 100000, else 400 `request.invalid`. Each item: `turnId`, `conversationId`,
  `campaignId`, `campaignName`, `area`, `conversationName` (the list's name rule), `savedAt` and `excerpt` (the
  answer's joined `delta` texts with Markdown stripped by `conversations.service.Markdown`, white space flattened,
  cut at a word boundary to at most 280 code points by `Searches.firstWords`). `Conversations.saved` reads the
  campaigns of the owner's listed saved turns (`savedCampaigns`), keeps those `Library.places` holds and that are
  not archived (so a campaign being deleted or archived drops out, and an archived one comes back on its restore),
  then pages `savedTurns` and counts `savedCount` within them: both join each saved turn to its `ready`
  conversation on owner and id and leave out a dismissed turn (its bookmark is kept, so the undo lists it again).
- No standing as a source: neither the scope, retrieval nor `Conversations.history` reads the column
  (`ConversationFlowTest` asserts the history and the passages handed over are the same with and without it).
- Lines `conversation.turn_bookmarked` and `conversation.turn_unbookmarked` carry the owner, the turn and whether
  it changed.
- Deploy order: the backend first, then the frontend (its minimum public contract becomes 1.32.0). The worker and
  the internal contract (1.16.0) do not change. After a rollback the bookmarks are kept but not shown; rolling
  forward shows them again.

## Questions understand the system's terms

_`scope`, `knowledge`, `conversations`, `jobs`, internal contract 1.23.0, no migration_

Before it searches, an answer's worker asks the backend to resolve the question's
terms; the backend reads the turn's question itself, so the worker sends no text back.

- **Route.** `POST /internal/v1/jobs/{jobId}/claims/{claimId}/terms` (`resolveJobTerms`, `JobTermController`) has no
  body and answers `{recordTypes, names, records}` (`no-store`) under the worker's credential and the live claim's
  grant (`job.grant_refused`, 403, also once the job's campaign is deleted, which ends its claim).
  `JobHandler.terms` refuses by default (`job.terms_refused`, 403): only `question.answer` (`AnswerJobs.terms`)
  resolves, within the turn's frozen scope. Lines: `job.terms_read` and
  `scope.terms_resolved` (counts only).
- **Matching (`Scopes.resolveTerms`).** The question's spans of 1 to 6 words (`TermSpans`: the question in NFC, words
  split between white space by a loop over code points, joined by one space, each as written and without the
  punctuation at its end, at its start or both, in `Library.uniqueForm`, at most 200 code points, with a letter or
  digit; at most `TermSpans.MAX_SPANS` = 1,000 per question, in its order) are fingerprinted with the existing keyed HMACs and compared by
  equality only (fingerprint-IN queries of at most 500 fingerprints each): the `record_type` subkey against the
  system's record types, terms and aliases (`KnowledgeStore.recordTypesNamed`, `OntologyStore.termsNamed`,
  `aliasesNamed`), and the `record` subkey against the live records of the scope's allowed sources and type keys
  (`RecordStore.namedAny`). The core types also match their pt-BR and en names, singular and plural
  (`CoreRecordTypes.keyAsked`, a fixed list: "Quais magias…" names `spell`); nothing else is folded. The ontology and
  record matches come through the new port `materials.service.TermMatches`, implemented in `knowledge`
  (`TermMatchStore`).
- **Answer.** `recordTypes`: the matched keys the campaign's system has, sorted. `names`: each matched term's name and
  all its aliases, then the matched records' names, each once (decrypted for the matched rows only; a definition is
  never read). `records`: the matched records placed within the scope as every scoped read places them, campaign tier
  first, then by id, at most `Scopes.MAX_TERM_RECORDS` (100); a deleted record or one of a material switched off, in
  review, of another owner or of a type the system lacks is never named.
- Deploy order: the backend, then the worker (an older worker never calls the route; a new worker against an older
  backend gets a 404 and searches as before). The public contract does not change.

## Draft content with an agent

_`conversations`, public contract 1.46.0, internal contract 1.25.0, migration V47_

In the questions area the GM asks either a question or a draft (an encounter, an item, a creature,
a character sheet...) written from the campaign's own sources. Nothing is written to the library; the proposal and
the save confirmation are later parts.

- **Route.** `NewTurn.kind` on `POST /api/v1/campaigns/{campaignId}/turns` is `question` (absent or null: the
  default) or `draft`. A kind that is not one, or a draft outside the questions area (by `area`, or by the
  conversation's area), is `request.invalid` (400) with the field `kind`, and nothing is recorded. (From contract
  1.93.0 a draft is asked in the creation assistants' areas, and from 1.97.0 in every area:
  [the rules area](#drafts-in-the-rules-area).)
  `StoredTurn.kind` says what each stored turn is.
- **The turn.** `turn.kind` (V47, `question` or `draft`, default `question`) is written once with the turn. A draft
  gets a job of kind `content.draft` (`DraftJobs`) on the interactive lane instead of `question.answer`. A draft is
  a turn, so stop, dismissal, bookmarks, the history sent with later turns, deletion and the cross-owner audit treat
  it as an answer, and it is never a source.
- **The job.** `DraftJobs` is `AnswerJobs` under another kind (it delegates every call): the same input (the question
  input within the turn's frozen scope, campaign tier first, with the history), the same passages, records and terms
  reads, the same event batches, tier rules, references, outcome and stop. The worker tells a draft from an answer by
  the kind alone; `JobClaimController` documents it (`openapi/internal.json` 1.25.0).
- **V47.** Additive: the previous release neither reads nor writes `turn.kind`. Before rolling back past V47, cancel
  every unended `content.draft` job (the previous release has no handler for it); the migration's comment gives the
  statement that drops the column.
- Log lines (ids and counts only): `kind` on `conversation.turn_recorded`. Deploy order: backend, then worker
  (internal contract 1.25.0), then frontend (minimum public contract 1.46.0); the previous frontend and worker keep
  working, since questions are unchanged and no draft is asked until the new frontend sends one.

## The draft's proposal

_`conversations`, public contract 1.47.0, internal contract 1.26.0, migration V48_

A finished draft says what it is: the worker proposes a name and a record type for it, which Story
5.4's save confirmation will suggest. Nothing is written to the library.

- **The claim.** A `content.draft` input adds `recordTypeNames`: each `recordTypes` key with the name of the campaign
  system's record type (`Scopes.recordTypeNames`, through `RecordTypeKeys.named`: a core type by its stored English
  name, an approved one decrypted), data for the model.
- **The result.** `DraftJobs.completed` reads `result.proposal {name, recordType}`. A missing result or proposal is
  accepted with none, so a worker that sends no proposal keeps working. A proposal that is not an object, a name that is not a string or
  that, once trimmed, is blank or longer than 120 code points, or a `recordType` that is neither a string nor null is 400
  `job.result_invalid`, and nothing changes. A `recordType` that is not a key of the campaign's system when the draft
  ends (`Scopes.recordTypeKeys`) is stored as null.
- **Stored before `done`.** Only when the turn has not ended and was not stopped, `markProposed` (one bulk update)
  stores the name trimmed and encrypted (binding `turn`/`proposal_name`) and the type plain, in the transaction that
  appends `done` (`AnswerJobs.completed` runs it before the references and `done`), so no reader sees a done draft
  without its proposal. An answer's result is never read.
- **Exposed.** `TurnDoneEvent.proposal {name, recordType|null}` on the stream's `done` and in the stored turns, only
  when one is stored and the turn is neither stopped nor silent (worked out when `done` is read). From contract
  1.98.0 a draft of the GM's own content with no source is not silent, so its proposal is exposed
  ([The GM's own content is not silent](#the-gms-own-content-is-not-silent)).
- **V48.** Nullable `turn.proposal_name` (bytea) and `turn.proposal_type` (varchar(32)), the type set only with a name
  (`turn_proposal_type_check`). Additive: the previous release neither reads nor writes them; the migration's comment
  gives the statement that drops them.
- Log lines (ids and counts only, a core type key or `approved`): `conversation.proposal_stored` (`recordType`,
  `typeDropped`, `nameLength`), never the name. Deploy order: backend, then worker (internal contract 1.26.0; its
  minimum stays 1.20.0); the 1.46.0 frontend ignores `proposal`; the save confirmation uses it ([artifacts.md](artifacts.md#save-a-draft-through-the-save-confirmation)).

## Loot and encounters that fit the party

_`conversations`, public contract 1.63.0_

Each `StoredTurn`
adds the required `partySet`: whether the party frozen with the turn (`turn.party_size`, `turn.party_level`, Story
7.1) holds a size or a level, read from whether either column is set (nothing is decrypted); a turn from before V57
reads false. The frontend shows, under a draft turn without it, that loot and encounters were not fitted to the party,
with a link to the campaign's overview. The fit itself is the worker's (its draft prompt and a second guidance
search); no migration and no internal contract change. Deploy order: worker, backend, frontend.

## Check a rule against the rules in play

_`conversations`, `artifacts`, public contract 1.64.0, internal contract 1.29.0, migration V58_

`POST /api/v1/campaigns/{campaignId}/artifacts/{artifactId}/rule-checks`
answers 202 `{id}`: `Artifacts.checkRule` reads the owner's own artifact's newest version (another owner's, another
campaign's, a shared-in, deleting or unknown one is `request.not_found`; a version that is not of type `rule` is
`rule_check.not_rule`, 400) and `RuleChecks.create` records, in the same transaction, a `rule_check` row (the rule's
name and text, its fields as `name: value` lines then its content cut to 24,000 code points, one JSON ciphertext,
`Binding("rule_check", "content", checkId, owner)`), its version and its `rule.check` job (interactive lane, calls a
model). A new check replaces the artifact's earlier ones (their unended jobs cancelled first).

- `RuleCheckJobs` (kind `rule.check`): the input is `Scopes.ruleCheckInput`, the question input's shape with
  `rule: {name, content}`, within the campaign's current scope (`Scopes.resolveSources` with its stored settings,
  campaign and shared artifacts listed among the sources) without the checked artifact (`ResolvedScope.without`).
  `POST …/records` serves only rule records of that scope (else `job.records_refused`). `completed` takes
  `{conflicts: [{recordId, disagreement}]}` (at most 20, distinct ids, one line of 1 to 300 code points); a malformed
  result, or an id that is not a rule of that scope, is `job.result_invalid` and nothing is stored; an id the GM deleted
  since is dropped (the conflict with the record the artifact overrides is stored, and left out when
  read). The rest are `rule_check_conflict` rows, numbered: the record's id, type, tier and place by value, its name,
  fields, sentence, material name and section path encrypted (`Binding("rule_check_conflict", "<field>:<n>",
  checkId, owner)`). A failed job ends the check `failed` with its code.
- Every own-campaign artifact answer carries `ruleCheck` (`{id, state, code?, version, conflicts[{number, recordId,
  recordType, name, disagreement, reference}]}`, the reference a `TurnSourceReference` with `removed` worked out as
  an answer's), null for none and in a read from another campaign. The route is a row of the cross-owner audit.
- Only the check is written: the rule and every record stay as they are. Lines (`rule_check.created`,
  `rule_check.done`, `rule_check.failed`, `rule_check.result_refused`, `rule_check.records_refused`,
  `rule_check.not_pending`, `artifacts.rule_check_started`, `artifacts.rule_check_refused`,
  `scope.rule_check_input`) carry ids, counts and codes. Rows go with the artifact and the campaign (`ON DELETE
  CASCADE`); an artifact's, a campaign's or a system's deletion locks and cancels the unended `rule.check` jobs of the
  artifacts going (`ArtifactsDeletion`, `SystemConversationsDeletion`). V58's comment gives the rollback. Deploy
  order: backend, worker, frontend.

## Check an artifact's balance against content of the same level

_`conversations`, `artifacts`, public contract 1.66.0, internal contract 1.30.0, migration V59_

`POST /api/v1/campaigns/{campaignId}/artifacts/{artifactId}/balance-checks` answers 202 `{id}`:
`Artifacts.checkBalance` reads the owner's own artifact's newest version (another owner's, another campaign's, a
shared-in, deleting or unknown one is `request.not_found`) and refuses a type it is not offered for with
`balance_check.not_offered` (400). It is offered (`Artifacts.balanceOffered`) for the core `item`, `spell`
and `creature` and every approved (non-core) type; never a rule, note, encounter, dungeon or character sheet.
`BalanceChecks.create` records, in the same transaction, a `balance_check` row (the type key in plain text; the name
and text, made as a rule check's `ruleText` and cut to 24,000 code points, one JSON ciphertext,
`Binding("balance_check", "content", checkId, owner)`), its version and its `balance.check` job (interactive lane,
calls a model). A new check replaces the artifact's earlier ones (their unended jobs cancelled first).

- `BalanceCheckJobs` (kind `balance.check`): the input is `Scopes.balanceCheckInput`, the question input's shape
  with `content: {name, content}` and `recordType`, within the campaign's current scope without the checked artifact.
  `POST …/records` serves only records of that type (else `job.records_refused`). `completed` takes `{level,
  comparableIds, values: [{name, verdict, explanation}]}` (level null or one line of 1 to 120 code points; at most 24
  distinct ids; at most 12 values, a name of 1 to 120, a verdict `within`/`above`/`below`, an explanation of 1 to
  300, each on one line); a malformed result, or an id that is not a record of that type in the scope, is
  `job.result_invalid` and nothing is stored; an id the GM deleted since is dropped. The outcome: `no_level` when the
  level is null (nothing else stored), `too_few` when fewer than 3 records are left (the level and records stored,
  the values dropped), otherwise `verdict`. Records are `balance_check_record` rows by value as a rule check's
  conflicts without the sentence (`Binding("balance_check_record", "<field>:<n>", ...)`), values
  `balance_check_value` rows (name and explanation encrypted, `Binding("balance_check_value", "<field>:<n>", ...)`),
  the level encrypted on the check (`Binding("balance_check", "level", ...)`). No level, scale or range is worked out
  in the backend: they are the model's, from the sources in scope. A failed job ends the check `failed` with its code.
- Every own-campaign artifact answer of an offered type carries `balanceCheck` (`{id, state, code?, version,
  outcome?, level?, records[{number, recordId, recordType, name, reference}], values[{name, verdict,
  explanation}]}`), null for none, for a type not offered and in a read from another campaign. Whichever version is
  read, it follows the artifact's newest type, and a check of another type (retyped since) is not shown. The route is a row of
  the cross-owner audit.
- Only the check is written. Lines (`balance_check.created`, `balance_check.done`, `balance_check.failed`,
  `balance_check.result_refused`, `balance_check.records_refused`, `balance_check.not_pending`,
  `artifacts.balance_check_started`, `artifacts.balance_check_refused`, `scope.balance_check_input`) carry ids,
  counts, codes and words, never the content, a name, a level or an explanation. Rows go with the artifact and the
  campaign (`ON DELETE CASCADE`); an artifact's, a campaign's or a system's deletion locks and cancels the unended
  `balance.check` jobs (`ArtifactsDeletion`, `SystemConversationsDeletion`). V59's comment gives the rollback.
  Deploy order: backend, worker, frontend.

## The creation assistants' areas and a turn the worker decides on

_`conversations`, V74, public contract 1.93.0, internal contract 1.34.0_

A conversation's area is `questions`, `rules` or one of the creation assistants:
`stories` (Criação de Histórias), `character-creation` (Criação de Personagens: characters, classes, abilities,
skills; not `characters`, which names the library's page in the interface), `monsters` and `encounters`. Each is
accepted wherever an area is (a new turn's `area`, the list's `area` parameter) and returned wherever one is (a
conversation, a list, a saved answer, the export's `conversations.json`). A draft may be written in every area
(until contract 1.97.0, in every area but `rules`: [Drafts in the rules area](#drafts-in-the-rules-area)).

- **`kind: auto`.** A turn's `kind` may be `auto` (`TurnKind.AUTO`): the GM no longer chooses between asking and
  creating. The turn is recorded as a question with a job of kind `conversation.turn`
  (`TurnJobs`), whose input is a draft's plus `area` (until contract 1.97.0, in `rules` it was a plain question with
  an answer job). The
  worker's result names what it decided: `kind: draft` marks the turn a draft (`ConversationStore.markDraft`, log
  `conversation.kind_decided`) and is completed as a draft with its `proposal`; `question`, absent or null is
  completed as an answer; any other value is `conversations.kind_invalid` and changes nothing. The `done` event
  carries `kind`, the turn's stored kind, so the page labels a draft and offers its save.
- **`GET /api/v1/campaigns/{campaignId}/conversations/recent?limit=`** (`listRecentConversations`) answers
  `{areas: [{area, items, total}]}`: every area once, in the areas' order, each with its most recently asked
  conversations as `listConversations` lists them (1 to 20, 5 by default) and its total; 404 for a campaign that is
  not the account's. It is a row of the cross-owner audit.
- **V74** replaces V30's check on `conversation.area` by one that allows the six words; no row changes.
- **V75** widens `conversation.area` from 16 to 32 characters: `character-creation` has 18, so on PostgreSQL every
  conversation of that area was refused until V75 (found by `ConversationIntegrationTest` on `develop`; the unit
  tests keep conversations in memory, where no width applies). `ConversationIntegrationTest` writes each area's
  word into a row, and `AreaTest` keeps every word within the column's width.
- **Deploy order: the worker first, then the backend, then the frontend** (which requires 1.93.0). A worker
  older than internal contract 1.34.0 fails a `conversation.turn` job with `worker.unknown_kind`. The values are
  new, so by "Understood in one release, written in the next" the frontend that writes them is released after a
  backend that knows them: a backend rolled back past this release fails to read a conversation of a new area
  (`Area.of(...).orElseThrow()`) and leaves `conversation.turn` jobs unhandled, and V74's header says how to move
  such rows and jobs before restoring V30's check.

## Drafts in the rules area

_`conversations`, public contract 1.97.0, internal contract 1.36.0, no migration_

Until this contract `rules` (Criação de Regras) was the one area that took no draft: `kind: draft` there was
`request.invalid` and `kind: auto` was recorded as a plain question with a `question.answer` job, so no
`conversation.turn` job (the worker's decision between answering and creating) was ever made in that area. A GM who
dictated a house rule got an answer about the sources ("the sources say nothing about this") and nothing to save.
The restriction was what was left of Story 5.3's first rule (a draft only in `questions`): contract 1.93.0 opened
the four new assistants' areas to drafts and kept `rules` as it was, on the reasoning that a rule is checked against
the rules in play instead. The two are not alternatives: the check runs on the text of a rule, saved or not, and a
draft is how that text gets written.

- **What changes.** Every area takes every kind. In `rules`, `auto` records the turn as a question with a
  `conversation.turn` job whose input's `area` is `rules`, and the worker's `kind: draft` makes it a draft with its
  `proposal`, offered for saving ([artifacts.md](artifacts.md#save-a-draft-through-the-save-confirmation)); an
  explicit `draft` gets a `content.draft` job. `Area.drafts()` is gone: its three uses in `Conversations.ask` were
  the refusal by `area`, the refusal by the conversation's area, and `auto` turned into a question.
- **What stays.** `question` (or no kind) in `rules` is a question with a `question.answer` job, as an interface
  older than 1.97.0 sends it. A question the worker decides is one is answered as before. The area's list, names,
  recents, bookmarks, export and deletion are untouched. The rule checks are untouched: a saved rule's
  (`POST …/artifacts/{artifactId}/rule-checks`), and the one of a rule not saved yet (`POST …/rule-checks`), which
  the save card of a draft of type `rule` starts and `SavedDraft.ruleCheckId` links in the save's transaction
  ([artifacts.md](artifacts.md#check-a-rule-before-it-is-saved)). A saved rule is an artifact of the campaign, so
  it is a source of later turns in every area.
- **The internal contract** changes in text only: the `area` of a `conversation.turn` input may now be `rules`. The
  input's shape is the same, so a worker of contract 1.34.0 or 1.35.0 takes the job; it is expected to treat an
  area it does not know as no area.
- **Deploy order: the worker, then the backend, then the frontend.** No stored value is new (a draft turn and a
  `conversation.turn` job exist since 1.93.0), so a backend rolled back past this release reads what this one wrote;
  it only refuses new drafts in `rules` again.

## A running summary of a chat's older turns

_`conversations`, `jobs`, V77, internal contract 1.37.0, public contract unchanged_

Each question hands the model the last 6 shown, done turns ([History](#conversations-by-area)). The turns that left
that window are no longer dropped: the worker folds them into one bounded summary kept with the conversation (the
"summary buffer" pattern: recent turns as written, older ones summarized). The summary is the GM's content: a vault
ciphertext (binding `conversation`/`summary`), never logged, never shown in the interface, never a source and never
searched with.

- **Stored (V77).** `conversation` gains `summary` (bytea, the ciphertext; at most 2,400 code points of text),
  `summary_through_turn_id` and `summary_through_at` (the last turn the summary covers, by value, and that turn's
  `created_at`: every shown, done turn at or before it, in `(created_at, id)` order, is in the summary) and
  `summary_epoch` (bigint, 0 at first). The summary and its pointer are set and cleared together
  (`conversation_summary_check`). The four columns are mapped neither insertable nor updatable: only three store
  calls touch them, each a JPQL bulk update after the owner's row was read (`summaryOf` reads them by scalars, so a
  value is never one an entity loaded earlier), and none raises the conversation's version.
- **The claim.** `AnswerJobs.input` (so `question.answer`, `content.draft` and `conversation.turn`, the three kinds
  that carry `history`) adds, beside `history` and from the same read (`Conversations.context`, one transaction,
  one rule for which turns count: shown, `done`, not stopped, not failed):
  - `summary`: the stored summary, or null.
  - `unsummarized`: `[{question, answer}]`, shaped and cut as `history`'s entries (the answer at 4,000 code points):
    the turns older than the history's oldest and newer than the pointer, oldest first, at most 12, the 12 oldest.
    Empty while the history holds fewer than 6 turns.
  - `summaryThrough`: the token of this claim, `"<summary_epoch>:<id of the last turn in unsummarized>"` (opaque to
    the worker, at most 64 characters), or null exactly when `unsummarized` is empty.

  A turn is in at most one of `history`, `unsummarized` and the summary; one past the 12 oldest waits for a later
  claim. All three keys are always present. The turns are read page by page (32) from the pointer's time up to the
  history's oldest turn (`ConversationStore.shownTurnsFrom`), so a long conversation costs no more than a short one.
  When the stored pointer is not before the claim's history (an older turn claimed after later turns moved the
  pointer), `summary` is null and nothing is offered: the summary may hold that claim's own history. A pointer that
  names no shown turn of the conversation (a state only a rollback leaves) is read as no summary, and the next stored
  one replaces it.
- **The result.** The job's `done` outcome may carry, at the top level of `result` (beside `kind` and `proposal`
  where those exist): `conversationSummary: {text, through}`. `text` is the new summary (the `summary` it was given
  merged with the `unsummarized` turns), 1 to 2,400 code points once trimmed; `through` is the claim's
  `summaryThrough`, unchanged. `AnswerJobs.completed` hands it to `Conversations.summarized` before anything else, in
  the transaction that ends the job, and whether or not the turn was stopped (the summary is about earlier turns).
  It is stored only when the token is still valid:
  - its epoch is the conversation's current one (no other summary was stored, none was cleared and no turn was
    dismissed or restored since the claim), and
  - its turn is a shown, done turn of the same conversation, after the stored pointer and before the job's turn.

  The store is one compare-and-set on the epoch (`storeSummary`: summary, pointer, epoch + 1 `where summary_epoch =
  :epoch`), so a repeated report, a late one and two concurrent turns of one conversation are harmless: the first
  stores, the others change nothing, and the pointer never moves back. The backend does not check that the turn is
  the very one it put in the token beyond those two rules.
- **Never a failed job.** An absent or null `conversationSummary` does nothing (an older worker; a summary call that
  failed: the same turns are offered again at the next claim). A malformed one (not an object, a `text` that is not
  a string or is blank or longer than 2,400 code points, a `through` that is not a token) and a stale or invalid one
  are ignored with the line `conversation.summary_ignored` (`reason`: `malformed`, `stale` or `through_invalid`);
  the answer ends `done` as without it. Only a result the kind already refuses (`job.result_invalid`: a draft's
  malformed `proposal`, an unknown `kind`) rolls the summary back with everything else.
- **Cleared.** A done turn stops being a shown, done turn in one way only: its dismissal (a done turn cannot be
  stopped, and a turn is deleted only with its conversation). `Conversations.dismiss`, and `restore`, call
  `ConversationStore.summaryTurnChanged` in the transaction that changes the turn, when it changed: the epoch is
  raised first (which takes the row's lock and makes every token given before invalid, so a summary being written
  from an input that held a dismissed turn, or lacked a restored one, is never stored), then the summary and its
  pointer are cleared when `summary_through_at` is at or after the turn's `created_at` (a tie clears). The next
  claims build it again from the shown turns, 12 at a time. A restore clears too, so that a turn the pointer has
  passed is folded in again instead of being skipped.
- **Removed, untouched.** The columns go with the row: a conversation's deletion, its campaign's, its system's and
  its account's (`JpaConversationOwnerRows`) remove the summary. A rename, a question asked, a scope change, a
  bookmark and a stop do not touch it. It is not in the data export
  ([data-export-and-deletion.md](data-export-and-deletion.md)).
- Lines carry ids, counts, booleans and a reason word, never a summary, a question or an answer:
  `conversation.history_read` (gains `summary`, whether one was sent, and `unsummarized`, a count),
  `conversation.summary_stored` (`throughTurnId`, `length`, `epoch`), `conversation.summary_ignored` (`reason`) and
  `conversation.summary_invalidated` (`by`: `dismissed` or `restored`; `cleared`).
- **Deploy order: backend, then worker.** V77 is additive: the previous backend release neither reads nor writes the
  columns (its inserts take the defaults, its rename writes only the columns it maps). A worker older than 1.37.0
  ignores the three input keys and reports no summary, so nothing is stored and answers are as before; a 1.37.0
  worker against an older backend gets no keys and reports no summary. Rolling the backend back past this release:
  the old release does not clear a summary on a dismissal, so before rolling forward again clear them all (V77's
  header gives the statement); the next questions rebuild them.

## The GM's own content is not silent

_`conversations`, `jobs`, public contract 1.98.0, internal contract 1.38.0, no migration_

Since the worker release of 2026-12-12 a draft writes what the GM states or dictates (a house rule, a pasted
ability) with no source marker, and an answer may say what the GM said earlier in the conversation, also with no
marker. Such a turn can end with no reference at all. Until this release the backend called every done turn with no
reference and no `model` part silent, so on production (2026-12-13) a rule the GM dictated was drafted, its proposal
stored, and then hidden: the page showed "the sources say nothing about this", with no text and nothing to save.

The worker now says when a turn's text holds the GM's own content, the same way it says that a part comes from the
model's own knowledge: with a tier event.

- **The tier word `own`.** `JobStreamEvent.tier` (internal 1.38.0) and `TurnTierEvent.tier` (public 1.98.0) allow
  `own`: the text from that offset holds what the GM stated or dictated, written with no source. A draft of content
  the GM gave carries one at offset 0 (the worker adds it itself when the draft was written); an answer carries one
  where the paragraph saying what the GM said earlier starts. Like `model`, it is a turn-event tier word only
  (`JobEvent.OWN`, `TurnEvent.OWN`): `Tier`, `JobPassage.tier`, `turn_reference.tier` and
  `TurnSourceReference.tier` keep their three words. The batch check accepts it with the same fields as any tier
  marker (`{type: tier, tier: own, offset}`); any other word is still `job.events_invalid`.
- **Always stored.** `AnswerJobs.events` keeps an `own` marker whatever the turn's scope and model-knowledge switch:
  the GM's content is neither a source nor model knowledge. (A `model` marker is still dropped while the switch is
  off, and a scope tier's with no source in scope.) It is stored inside the batch's encrypted events, relayed and
  replayed like any tier marker. No column and no constraint holds a tier word, so there is no migration, and a
  turn stored before this release reads as before.
- **The input says the backend takes it.** `AnswerJobs.input` (so `question.answer`, `content.draft` and
  `conversation.turn`) adds `ownContent: true`, always. A backend before 1.38.0 refuses a batch with the word `own`
  (400 `job.events_invalid`, which fails the turn), so a worker sends the marker only for an input that carries
  this key.
- **One rule for silent.** `TurnEvents.silent`: a done turn is silent exactly when it was not stopped, has no
  reference, has no `model` tier event while its model knowledge was on, and has no `own` tier event. Every place
  that asks uses it:
  - the `done` event's `silent`, on the stream and in the stored turns (`TurnEvents.doneData`, from
    `Conversations.Ending`, which gains `ownContent`);
  - the `done` event's `proposal`, present only on a draft that is neither stopped nor silent;
  - a stored turn's `saving` and the three save routes (`Conversations.offered`: save as an artifact, decline,
    reopen; else `conversation.turn_not_saveable`);
  - the bookmark (`Conversations.done`; else `conversation.turn_not_done`);
  - the line `conversation.references_stored`, whose `silent` now follows the rule (it used to say only whether no
    reference was stored) and which gains `ownContent` (a boolean).

  A draft with the GM's own content and no source is therefore shown, offered, saved as an artifact with no
  reference, and bookmarked, as any done draft. A turn that truly has nothing (the one sentence that the sources do
  not answer, with no marker) is silent as before. The history and the summary never depended on `silent`: they
  already took every shown, done turn.
- **Who can write the marker.** Only the worker, from the model's output of that turn: the backend turns nothing in
  the library, in the question or in an earlier turn into one. The backend does not check the claim itself (it
  cannot tell whose words a text holds); what the marker allows is showing text as the GM's own with no source,
  never as coming from one.
- Lines carry ids, counts and booleans only: `conversation.references_stored` (`ownContent`, `silent`).
- **Deploy order: backend, then worker, then frontend.** The backend comes before the frontend, whose minimum
  backend contract becomes 1.98.0 with its copy of the contract (its health check fails against an older backend);
  the worker is safe at any point. An older worker ignores `ownContent`
  and sends no `own` event, so turns are as before. A new worker sends one only for an input that carries
  `ownContent: true`, so an older backend never gets a tier word it would refuse. An older frontend ignores a tier
  word it does not know and works out silent itself (no reference and no model part), so it shows such a turn as
  before until it is updated; nothing breaks. Rolling the backend back past this release: roll the worker back
  first, or accept that turns claimed in between keep their stored `own` events, which the older backend relays as
  a tier event it never validated on the way out and treats as silent again (the rows are untouched, and read as
  not silent once the backend is forward again).

## A roll is not silent

_`conversations`, `jobs`, public contract 1.100.0, internal contract 1.40.0, no migration_

A model asked to roll dice made its results up (QA of 2026-12-13). The worker now rolls them itself, by the dice
roller's rules, and writes each roll in the text. An answer that only rolls has no source to cite, so it would be silent
and its text hidden. One more tier word says that the text holds a roll, in the way `own` says that it holds
[the GM's own content](#the-gms-own-content-is-not-silent):

- **The tier word `roll`**, at offset 0, in `JobStreamEvent.tier` (internal) and `TurnTierEvent.tier` (public). It opens
  no part of the text and is never a source's tier. It is always stored, whatever the scope and the model-knowledge
  switch, and any other word is still `job.events_invalid`.
- **The input says the backend takes it:** `question.answer`, `content.draft` and `conversation.turn` carry
  `rolls: true`. A worker sends the word only for such an input.
- **`TurnEvents.silent`** counts it as it counts `own` (`TurnEvents.unsourced`), in every place listed there. The line
  `conversation.references_stored` gains `rolled`, a boolean.
- The backend does not check a roll: it cannot tell a drawn result from a written one. These rolls are text of the
  conversation and are not stored among a Shield's rolls.
- **Deploy order: any is safe.** Until the frontend knows the word, it shows such a turn as silent, as before.
