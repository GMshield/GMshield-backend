# Scope: what a campaign may use

The `scope` module is the one resolver of what a campaign may use to answer: which materials, records and artifacts, in which tier. No other module decides it. This file describes the resolver, the closed scope across three tiers, the frozen scope a job gets, and where a scope material comes from.

## What a campaign may use

_`scope`, AD-9, internal contract 1.8.0_

The one resolver: no other module
reads library items for a campaign.

- `ScopeSettings(campaignTier, systemTier, otherTier, modelKnowledge, materialsOff)`, a parameter of every resolve
  (a question freezes it with its job; it is stored per campaign, see [A closed scope across three tiers](#a-closed-scope-across-three-tiers)). `ScopeSettings.STARTING` is campaign
  and system on, other and model knowledge off, every material on.
- `Scopes.resolve(campaignId, settings)`, as the bound owner in one read transaction, answers a `ResolvedScope`
  (made only by `Scopes`): the campaign tier is the `ready` version of each material whose `campaign_id` is the
  campaign; the system tier the `ready` version of each material attached through `material_system` to the
  campaign's system (one already in the campaign tier is left out); a tier switched off has none. A source is a
  version id, the `source` of the Qdrant payload. `pending` is the ids of the in-scope passages whose ordinal falls
  in the run of an `index.change` job that has not ended, kept by tier (`pending(tier)`). A campaign not found
  (unknown, or another owner's) is 404 `request.not_found`. Where a material belongs is read afresh on every
  resolve: a material moved to another campaign or system leaves this scope at the next resolve, and a
  material of several systems is in the system tier of each one's campaigns.
- `Scopes.passages(scope, ids)` checks every id first: any id that is not a passage of an allowed source still
  `ready` (unknown, another owner's, a version no longer `ready`, out of every tier) refuses the whole request with
  403 `scope.passage_refused`, which names no id, before anything is decrypted. Otherwise it answers
  `{id, tier, text, sectionPath, page}` in the order asked, each id once.
- It reads the library only through `materials.service.ScopeReads` (the ready versions by campaign and by system,
  the pending passage ids of a set of versions, checked passage reads by id; JPQL, filtered by the owner, no
  migration). `ScopeReads` and its `Passage` are the only types of `materials`' named interface `service`, and
  `Materials.passage(UUID)` is package-private. Lines carry ids and counts, never a text or a title.
- **A replaced material.** The tiers read every `ready` version, and a material has at most one: a new
  version starts only while the material is `ready` with nothing else on its way, and accepting it supersedes the
  old one. So the old version serves every scope while its replacement is processed, and the new one alone after
  the accept; a reference stored with a turn still opens the superseded version (`CITED`). `scope.passage_refused`
  stays non-retryable: an accept in the middle of a question fails that one answer clearly rather than quietly
  changing the sources under it.
- `POST /internal/v1/jobs/{jobId}/claims/{claimId}/passages` (`jobs`), with `X-Job-Grant`: body `{ids: [uuid]}`, 1
  to 100 non-null ids. A malformed body or an id that is not a UUID is 400 `request.invalid` before anything else;
  then the grant is checked (403 `job.grant_refused`), then the ids (400 `job.passages_invalid` for none, more than
  100 or a null one). As the job's owner, in a read-only transaction, the job's handler answers through
  `JobHandler.passages(JobRef, ids)`, whose default is 403 `job.passages_refused`; through `Scopes`, a job whose
  campaign is gone is 404 `request.not_found` and any id out of the scope 403 `scope.passage_refused`. The answer
  is `{passages: [{id, tier, text, sectionPath, page}]}` (`JobPassage`), never cached. The
  production kind `question.answer` implements it through `Scopes`; a test-only handler (`ScopedPassagesFlowTest`)
  proves the path too.

### The whole section around a passage

_`jobs`, `scope`, `materials`, internal contract 1.39.0, no migration_

A stat block or a chapter part is cut into several passages (a new heading, a new page and a size each end one), and a
search finds them one by one: a hit on a monster's "Actions" holds no armor class. The worker asks for the rest.

- `POST /internal/v1/jobs/{jobId}/claims/{claimId}/passages/sections` (`readJobPassageSections`), with `X-Job-Grant`:
  body `{ids: [uuid]}`, 1 to 100. It answers `{sections: [{id, passages: [{id, tier, text, sectionPath, page}]}]}`: one
  entry per distinct id, in the order asked, `passages` being the section the id belongs to, in reading order, its own
  passage included (two ids of one section each carry it). The checks and refusals are `…/passages`' own, in the same
  order, every id checked before anything is decrypted. `JobHandler.passageSections` is what a kind implements; its
  default is 403 `job.passages_refused`, which `library.search` keeps, since it hands over places and not context. A
  question, a draft and a conversation's turn answer it through `Scopes.passageSections`, in the turn's frozen scope.
- **The rule** (`materials.service.SectionRun`). A path's run is the neighbouring passages of the same version,
  contiguous by ordinal, whose section path starts with that path. A passage's section is the run of the largest path
  that encloses it (its own, its parent, ... up to its first title) whose whole run is at most 8,000 code points. So
  "Monsters › Troll › Actions" answers the whole Troll and "Mummies › Actions" the whole Mummies, whichever pipeline
  wrote the path, while "Monsters" is far over the limit and a spell among hundreds answers itself. The empty path is
  the whole file and is never chosen. When even its own path's run is over the limit, the answer is the passage with its
  nearest neighbours of that path (the one before first) while they fit; a passage with an empty path is its own
  section.
- **What it cannot join.** The rule reads paths only. In a group over the limit, a stat block whose own name is not in
  the path ("Dragons › Actions") answers that heading alone, and in a file with no bookmarks, where the path is the last
  heading alone ("Actions"), no heading's passages join another's.
- **The cost is bounded.** Each version is read in one query, of the ordinals within 32 of one of its hits; a run that
  gets that far is taken as over the limit; and only the passages the walk reaches are decrypted, each once. Nothing is
  stored: it works on books accepted before it existed, with no reprocessing.
- Lines: `job.passage_sections_read` and `scope.passage_sections_read` (ids and counts). Deploy order: either of
  backend and worker first; a worker before 1.39.0 never asks, and a newer one goes on without it.

### The whole chapter around a passage

_`jobs`, `scope`, `materials`, internal contract 1.42.0, no migration_

Some answers need more than a section: a character sheet draft needs every step of the book's character creation
chapter (in the SRD, "Create Your Character", pp. 19–23), whatever the game. The worker asks for the chapter around the
best passage of a search for it.

- `POST /internal/v1/jobs/{jobId}/claims/{claimId}/passages/chapters` (`readJobPassageChapters`), with `X-Job-Grant`:
  body `{ids: [uuid]}`, **1 to 4** (a chapter is large; none, more than 4 or a null one is 400
  `job.passages_invalid`). It answers `{chapters: [{id, passages: [{id, tier, text, sectionPath, page}]}]}`, shaped as
  the section read's answer. The other checks and refusals are the section read's own, in the same order;
  `JobHandler.passageChapters` defaults to 403 `job.passages_refused`, which `library.search` keeps, and a question, a
  draft and a conversation's turn answer it through `Scopes.passageChapters`, in the turn's frozen scope.
- **The rule** is the section's (`SectionRun`) under larger limits (`SectionRun.Limits.CHAPTER`): at most 40,000 code
  points of text instead of 8,000, and a reach of 160 ordinals instead of 32. So the chapter is the run of the largest
  enclosing path (own path, parent, ... up to the first title, never the empty path) whose whole run fits in 40,000 code
  points: "Create Your Character › Step 3" answers the whole "Create Your Character". When even its own path's run is
  over the limit, the passage with its nearest neighbours of that path while they fit; a passage with an empty path is
  its own chapter. The section read keeps its limits, unchanged.
- **The cost is bounded** as for a section: one query per version, of the ordinals within 160 of one of its hits (at
  most 4 hits), and only the passages the walk reaches are decrypted, each once. Nothing is stored.
- Lines: `job.passage_chapters_read` and `scope.passage_chapters_read` (ids and counts). Deploy order: either first:
  a worker before 1.42.0 never asks, and the worker that asks takes a 404 as no chapter.

### The question input

`Scopes.questionInput(scope, question)` is the one builder of the input of a
job that carries a question, from a `ResolvedScope` only, as its owner: `{question, owner, modelKnowledge, tiers:
[{tier, sources, pending}], tokenKey}` (`modelKnowledge`: [conversations.md](conversations.md#model-knowledge-only-when-the-gm-turns-it-on)). Both tiers are always listed, in
order (campaign, then system), a tier without a source with empty lists; `pending` is that tier's pending passage ids, at most the first `Scopes.MAX_PENDING`
(5,000 from indexing at worker start, 100 before; the worker reads them 100 at a time within a time budget) in
order, so a re-index of a whole library never fills the claim reply (the total is logged as a count, `pending`,
beside `pendingListed` and `pendingLeftOut`); `owner` is the scope's owner, for the worker's Qdrant
filter; `tokenKey` is Base64 of `Vault.ownerTokenKey(owner)`, whose buffer is zeroed once encoded (so `scope` may
use `vault :: service`). From internal contract 1.16.0 the answer job adds `history` after this builder
([conversations.md](conversations.md#conversations-by-area)). The question is 1 to 4,000 characters (code points), else
`IllegalArgumentException`; a scope of another owner is `IllegalStateException`. Provider, model and tier come
with the claim (`model`), never in this input. The handler's `input(JobRef)` returns it, so the claim reply carries it unchanged in `input`
(no claim schema change). Lines (`scope.question_input`) carry counts, never the question or the key. The production kind that carries a question is `question.answer`; the test-only kind `test.question` (`ScopedPassagesFlowTest`)
proves that the claim reply carries the input and that the passages route serves the ids the worker found. The
worker's search (`GMshield-worker`, `retrieval/search.py`) needs contract 1.8.0, unchanged here.

## A closed scope across three tiers

_`scope`, public contract 1.25.0, internal contract 1.13.0, migration V27_

Each campaign's scope settings are stored in PostgreSQL only (never in a Qdrant point, and no
point is rewritten on a change, AD-10), and resolved by `Scopes` alone.

- **Storage.** `scope_setting` (owner, campaign with an owner-scoped key to `campaign`, `campaign_tier`,
  `system_tier`, `other_tier`, `model_knowledge`, `version` as Hibernate `@Version`, created and updated times;
  primary key (owner, campaign)) and `scope_material_off` (owner, campaign, material; primary key all three, no
  reference to `material`), library tables through JPA only (`scope.data.JpaScopeStore`). A campaign with no row
  reads as `STARTING` at version 0; the first change inserts the row at version 1 (a concurrent first insert hits
  the key and is a stale version), so `library` writes nothing here when it creates a campaign. A material is on
  unless it is listed as off, so a newly attached material starts on; an id whose material is gone is ignored when
  resolving and dropped by the next change, which stores exactly the ids it lists.
- **Resolution.** The campaign tier is the `ready` versions of the campaign's materials; the system tier those of
  its system's materials, minus the campaign tier's (while it is on); the other tier every other `ready` version of
  the owner (the materials of the GM's other campaigns, archived ones included, and other systems; never one of the
  campaign's or its system's, whatever the switches; read only while the tier is on). A tier switched off has no
  source; a material switched off is left out of whichever tier it falls in. `Tier.OTHER` (`other`) follows
  campaign and system everywhere, the question input's `tiers` included (three entries, always). `ScopeReads`
  gains `readySourcesOfCampaign`, `readySourcesOfSystem`, `readySourcesOfOwner` (each version with its material)
  and `materialLabels` (decrypted names).
- **Freezing.** `Conversations.ask` reads the stored settings (`CampaignScopes.settings`) and freezes them on the
  turn: `turn.other_tier` (default false) beside the V17 switches, and one `turn_material_off` row (owner, turn,
  material) per material off. `AnswerJobs` rebuilds the `ScopeSettings` from the turn on every passage fetch and
  reference read, so a change made while a turn is answered applies from the next question and never turns into
  `scope.passage_refused` mid-answer. `GET /api/v1/conversations/current` uses the stored settings.
  `modelKnowledge = true` is stored and frozen; it lets the model add its own knowledge ([conversations.md](conversations.md#model-knowledge-only-when-the-gm-turns-it-on)).
- `GET /api/v1/campaigns/{id}/scope` answers `{version, campaignTier, systemTier, otherTier, modelKnowledge,
  materials: [{id, name, tier, on}]}`: the materials of every tier whatever the tier's switch, each with a `ready`
  version, in tier order, then newest first (`Scopes.members`).
- `PUT /api/v1/campaigns/{id}/scope` takes `{version, campaignTier, systemTier, otherTier, modelKnowledge,
  materialsOff: [ids]}` and answers the new view, its version raised by one. A version the settings have left is
  409 `request.stale_version`; a missing field, a negative version, a null or malformed id, more than 1,000 ids or
  a malformed body is 400 `request.invalid`; an id that is not the owner's material, or in none of the campaign's
  tiers, is 400 `scope.material_unknown`; nothing changes then. Both routes answer 404 `request.not_found` for
  another owner's, an unknown, a malformed or a deleting campaign, and send `Cache-Control: no-store`. Logs:
  `scope.settings_changed` (ids, switches and counts).
- **The ground "the current scope".** `GET /api/v1/campaigns/{campaignId}/sources/{versionId}/pages/{page}` and
  `.../picture` (`conversations`, beside the reference routes, through `CampaignScopes.sourcePage`) serve a page of
  a version that is an allowed source of the campaign's current stored scope (`Scopes.resolveSources`), with the
  reference page's shape and headers; anything else is 404 `request.not_found`, never telling whether the version
  exists. A reference stored with a turn keeps its own ground and ignores the current settings: a source that has
  left the scope still opens there, and nothing new is drawn from it.
- **Deletion.** `scope.service.ScopeDeletion` is a `SystemDeletionHandler` (part `scope`, counting 0): a system's or
  a campaign's removal deletes the settings and switch rows of the campaigns going (before their rows go), a
  material's removal its switch rows in every campaign; a version's removal takes nothing.
- **Internal contract 1.13.0.** `JobPassage.tier` allows `other`. The worker (`retrieval.search.TIERS`) takes turns
  across the three tiers and requires 1.13.0.
- Deploy order: the backend first (V27 is additive; until a GM changes a campaign's scope every campaign resolves as
  before), then the worker (its minimum backend contract becomes 1.13.0) and the frontend (contract copy only; its
  minimum stays 1.24.0). **Between the backend and the worker deploys questions fail**: the question input now always
  lists the `other` tier, which a 1.12 worker refuses as `retrieval.input_invalid` (not retried), so deploy the
  worker right after the backend. Rolling the backend back below 1.25.0: the scope tables and `turn.other_tier` are
  ignored (every campaign resolves as `STARTING`, a frozen turn by its V17 switches alone), and the worker must go
  back first, since it refuses a 1.24 backend.

## Where a scope material comes from

_`scope`, `materials`, public contract 1.92.0_

Read only: the
scope view's `ScopeMaterial` gains `addedAt` (the material's creation time) and `place` (`{kind: campaign|system,
name}`, null when it belongs nowhere), so the frontend's scope panel tells apart two materials of the same name.
`ScopeReads.materialLabels` places each material through the same `Materials.belongings` read the materials page
uses (names decrypted as the material's): its campaign, else the campaign's own system when the material is
attached to it, else its oldest system; `Scopes` only maps the result to `MaterialPlace`. A sample campaign's
materials are placed under the reserved owner, as they are named. `MaterialPlace.toString` never prints the name.
`ScopeChange`, what a scope means and how answers are searched are unchanged. Deploy the backend first; the frontend
requires 1.92.0.
