# Jobs: background work

The `jobs` module runs work that survives a restart of the backend, Redis or the worker. The backend records each job in PostgreSQL and offers it on a Redis stream; the worker claims it, renews the claim and reports an outcome over `/internal/v1`. This file describes the job row, the claim protocol, retries, handlers, the sweep, how a job gets its model, and the periodic count of indexed sources.

## Jobs

_`jobs`_

Work that survives a restart of the backend, Redis or the worker.

- A job is a row of `job` (`V5__job.sql`, through `JdbcClient`; not a library table: no `@TenantId`, no
  content, input or result): id, owner, kind, lane (`interactive` | `ingestion`), state (`waiting`,
  `offered`, `running`, `done`, `failed`, `cancelled`), attempt, the trace id of the request that created
  it, when it was offered, the live claim (id, the vault token hash of its grant, renew and lapse times)
  and the outcome code.
- `Jobs.create(kind, input)` (or with a lane) writes the row in the caller's transaction, for the owner of
  the work (`OwnerContext.require()`); `input` runs in that transaction with the new job, for the caller to
  keep the job's input in its own tables. After the commit the job is marked `offered` and its id is added
  to `gmshield:work:interactive` or `gmshield:work:ingestion` (`XADD <stream> * job <id>`), both in one
  transaction of its own: when Redis fails, the job stays `waiting` for the sweep. A rollback leaves no
  row and no message. Interactive jobs are offered at once; ingestion jobs one at a time (none while one is
  `offered` or `running`), the next being the oldest job of the owner after the one offered last.
- The worker claims with `POST /internal/v1/jobs/{id}/claims` (201): `claimId`, `attempt`, `renewAt`,
  `lapsesAt`, a random `grant` (32 bytes, Base64url; only `vault.tokenHash("grant", …)` is stored), the
  `kind`, the handler's `input`, the job's `traceparent` and, for a kind that calls a model, its `model`
  (see "Models" below). The optional body states the worker's `indexRecipe` and `providers`. A live claim answers `409 job.claimed`; a job
  that is waiting, done, failed or cancelled `409 job.not_offered`. It renews with `POST …/claims/{claimId}/renewals`
  and reports with `POST …/claims/{claimId}/outcome` (`{outcome: done|failed, code?, result?}`, 204),
  both with `X-Job-Grant`: a wrong, expired or replaced grant, or another job's, is `403 job.grant_refused`.
- Retries are the backend's alone: a lapsed claim or a `failed` outcome goes back to `waiting` while
  `attempt < 3`, otherwise the job ends `failed` with `job.attempts_exhausted` or the reported code.
- Feature modules implement `jobs.service.JobHandler` (`kind()`, `lane()`, `input(JobRef)`,
  `completed(JobRef, result)`, `failed(JobRef, code)`); `jobs` calls it inside a transaction of its own
  with the job's owner bound (`OwnerContext.callAs`), together with the job's own change.
- `jobs.service.JobSweep`, the one `@Scheduled` task (every 10 s): creates the consumer group `workers`
  (`XGROUP CREATE … 0 MKSTREAM`) where it is missing, takes back lapsed claims, offers again jobs offered
  more than 2 minutes ago without a claim (Redis lost the message), offers waiting jobs, and trims each
  stream to the last hour (`XTRIM MINID`). Its own writes run on a connection of their own
  (`DataSourceTransactionManager` over a `DelegatingDataSource`), because a JPA transaction needs an owner.
- Every backend line about a job carries the trace id of the request that created it; the worker logs
  under it and sends it back in `traceparent`.
- **Models (AD-18, internal contract 1.9.0).** A `JobHandler` whose `callsModel(job)` is true (default
  false; `question.answer` and an ingestion records step are) gets a model per attempt. A claim may state `providers` (at most 8, each
  `^[a-z0-9-]{1,32}$`, else 400 `request.invalid` before the claim): those the worker holds a key for. For such a
  kind each claim asks `jobs.service.ModelChoices` (implemented by `limits`) for the provider, model and tier,
  records them on the job row (`model_provider`, `model_id`, `model_tier`, `V16__job_model.sql`; overwritten at
  every claim, so a retry resolves them again, and kept once the job ends, naming the model that answered) and
  answers them as `model: {provider, model, tier}`. When the worker did not state that provider (no `providers`
  means none), the claim rolls back without using an attempt and the job ends `failed` with
  `job.provider_unavailable`, as a job whose input failed does; the claim is answered `409 job.not_offered`. A
  claim that gets no model ends the same way. A kind that calls no model claims as before, with no `model` in the answer, whatever the providers. `job.claimed` logs
  `modelProvider` and `modelTier` (`none` for other kinds).
- Test mode only: the `probe` kind and `POST /internal/v1/test-mode/probe-jobs` (`{lane, workMs, failTimes}`,
  owned by a fixed test-mode owner; `GET …/{id}` shows its state), with the table `job_probe` from the
  test-mode migration location. Left out of both OpenAPI documents.

## The index count

_`jobs`, `materials`, `artifacts`, V73, internal contract 1.33.0, AD-30_

Qdrant is not backed up, and neither the backend nor the worker could tell that a source's points were lost. Now a
recurring count finds every compared source that is short of points and indexes it again through the existing paths.

- **Compared sources:** material versions in `ready` or `superseded` whose index is complete: any recipe recorded
  (the worker's current one or not; the recipe reconcile moves them), no unended `index.change`. And the newest
  version of each artifact with an `artifact_index` row under the worker's current recipe, no unended index job, and
  still readable (neither it nor its campaign deleted). Every owner, the reserved sample-library owner too. The
  modules list them through the port `jobs.service.IndexedSources` (`materials.service.MaterialIndexCount`, kind
  `version`; `artifacts.service.ArtifactIndexCount`, kind `artifact`), so `jobs` reads no library table.
- **Jobs:** `jobs.service.IndexCount` visits each owner with such sources (`StaleIndexes.indexedOwners`,
  `StaleArtifacts.indexedOwners`), each in a transaction of its own as that owner, so one owner's failure never stops
  the others. An owner with an unended `index.count` job gets none (`index.count_pending`); otherwise one job per 500
  sources (ingestion lane), its input `{owner, sources}` kept in `index_count_source` (V73: job, owner, position 0 to
  499, kind, source id; deleted when the job is done or failed, or with the job row; a cancelled job's rows stay until
  its job row goes).
- **Result:** the worker counts each source's points exactly by owner and source (it writes no point, and creates the
  index collection when it is missing) and answers `{counts: [{source,
  passages, records}]}`: the points with no `record_type`, and the record or artifact points. `IndexCount.completed`
  refuses, as `job.result_invalid` (400) with nothing created, a result that is not one entry per listed source with
  whole counts of at least 0 (logged as `job.result_invalid`, reason `index.count_invalid`; the claim lapses and the
  job ends failed once its attempts are used). For each source it then locks the version or artifact as
  the owner and checks again that it is still complete and that no index job on it ended after the count job was
  created (`Jobs.endedSince`); otherwise the source is skipped and the next run compares it.
  - A version is expected to hold one passage point per passage row and one record point per record a records run
    would read now. Passages short: `IndexChanges.start`; only records short: the records runs again, as
    `IndexChanges.reconcile` does (when no passages run of the set reports the version's recipe, reconcile replaces
    the whole set, and the version counts as indexed again). An artifact is expected to hold one point; short:
    `ArtifactIndexing` starts it again. More points than expected changes nothing, and nothing is removed.
- **Failures:** a failed job (`index.store_unavailable` after its retries, `worker.unknown_kind` from a worker before
  1.33.0) is logged (`index.count_failed`) and its rows deleted; the next run creates a new one. Lines carry ids and
  counts only. The backend's: `index.count_waiting` (a scheduled run before any recipe), `index.count_no_recipe`,
  `index.count_pending`, `index.count_jobs_created` (per owner), `index.count_owner_failed`, `index.count_run_failed`,
  `index.count_created` (per run), `index.count_version`, `index.count_version_skipped`, `index.count_artifact`,
  `index.count_done`, `index.count_failed`, and `job.result_invalid` (reason `index.count_invalid`). The worker's:
  `index.count_done`, `index.count_failed`, `index.count_cancelled`.
- **Schedule:** `IndexCountSchedule` first runs one minute after the start, then every
  `GMSHIELD_INDEX_COUNT_EVERY` (24 h), each run on the count's own thread; a run waits until the worker has stated its
  index recipe. `gmshield.materials.index-count.enabled=false` switches it off (its own switch); the unit and
  integration tests do.
- Deploy order: the worker (it answers `index.count`), then the backend. Rolling back: the backend first, with V73's
  header (cancel the unended `index.count` jobs, drop the table), then the worker.
