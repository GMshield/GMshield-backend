# Limits, model settings and request rates

The `limits` module owns the model provider setting, the model tiers and the cost of their use, the limits of an ordinary account, the request rates, the automatic blocks, the settings administrators change and the spending ceiling. This file gives each one's rules, defaults, error codes and log lines. The environment settings behind the defaults are in [configuration.md](configuration.md).

## The model setting

_`limits`, AD-18_

The one owner of the provider setting. `ModelSettings` reads
the active provider (`GMSHIELD_MODEL_PROVIDER`: `azure-openai`, the default, `anthropic` or `openai`) and each
provider's model id per tier (`GMSHIELD_MODEL_<AZURE_OPENAI|ANTHROPIC|OPENAI>_<FULL|LIGHTWEIGHT>`; Azure's are
deployment names). An unknown provider, or a missing or invalid id (`[A-Za-z0-9][A-Za-z0-9._:-]{0,127}`) of the
active one, stops the start with `setting.invalid` naming only the variables; the other providers' ids are not
read. `ModelProviders` (`jobs.service.ModelChoices`) resolves `(provider, model, tier)` for an attempt: the
tier follows the owner's account (see "Model tiers and the cost of use" below). There is no fallback provider. The keys are the worker's: the
backend holds none.

## Model tiers and the cost of use

_`limits`, V65_

- **Tier.** At every claim of a job that calls a model, `ModelProviders` reads the tier of the owner's account, its
  seal checked (`Accounts.sealedTier`): `ordinary` gets the `lightweight` model, `allowlisted` the `full` one. A
  change of tier applies from the next claim. If the account is missing or unreadable, or the model has no price, no
  model is given and no attempt is used: the job ends `failed` with `job.provider_unavailable`, and the `job.failed`
  line's `errorType` says `account_unreadable` or `price_missing`.
- **Prices.** `model_price` holds whole nano-dollars per token by provider, model and first UTC day (1 USD per million
  tokens is 1000), for input, cache read, cache write and output. The latest row that has started is in force. The
  backend does not start when the active provider has no price for the model of a tier
  (`setting.invalid: no price for <provider> <model>`). V65 seeds `azure-openai` `gpt-6.1-terra` and `gpt-6-luna`;
  Anthropic and OpenAI have none, so add a row before selecting one.
- **To add a price,** write a new migration that inserts a row with a new `starts_on`. Rows are never changed: V65
  revokes `update`, `delete` and `truncate` from the application's database account (a superuser, as in test mode,
  ignores that). A correction is a row with a later day.
- **Cost.** Each call is priced when it is recorded (`model_call_usage.cost_nanos`): uncached input (input less cache
  reads and writes, never below zero), cache reads, cache writes and output, each at its rate. Output includes the
  reasoning. Estimated usage is priced too. Usage without a price is refused. A call above 272,000 input tokens is
  logged as `model.long_input`, because Azure may charge it more than the stored rate.
- **Totals.** `account_month_cost` and `installation_month_cost` hold the cost per UTC month. They change in the
  transaction that stores the usage, just before it commits. An account's deletion removes its usage rows and totals;
  the installation's total stays.
- V65 also prices the calls stored before it. A call whose model has no price keeps a null cost and is in no total.
  Rolling back: see the note in V65.

## Limits of an ordinary account

_`limits`, V66_

`UsageLimits` counts what each account uses and refuses
what passes a limit. Only ordinary accounts are refused, but use is counted for both tiers. The tier is read from the
sealed account at each check; a missing or unreadable account is refused (`limit.account_unreadable`, 403).

- **Files and storage** are checked when an upload, an image set, a replacement image or a new version is created, and
  when an accepted material is read again, which copies its file. Each photo is a file. Uploads in progress count with their full size. Discarded versions and those that failed for a
  password hold nothing. `materials.service.MaterialStorage` answers the bytes through `limits.service.StoredBytes`.
- **Pages** are counted once per version (`version_pages`), when the cleaning report gives the total. Passing the limit
  fails the version with `ingestion.page_limit`: no step is offered and nothing is counted. Reading an accepted
  material again counts its pages again. Retry and read-again are refused first when the known total does not fit.
- **Questions** are counted per day (`account_day_questions`) in the transaction that records the turn: chat questions
  and drafts, never rule checks, balance checks, searches or the advice on a proposal's taken name.
- **Reset.** Days and months are those of `America/Sao_Paulo`.
- **Races.** The upload check and the counting of pages and questions lock the account's row of
  `account_usage_lock` before they read. It is always the last lock taken, after the material, version or
  conversation. The early page checks (`checkPages`, `pagesFit`) take no lock: the count decides.
- **Server disk.** At `server-disk-percent` of the file store's disk, every new upload and every reading
  again of an accepted material is refused, for either tier.
- **Refusals:** `limit.file_size` (413), `limit.storage`, `limit.pages` and `limit.server_storage` (403),
  `limit.questions` (429, with `retryAfterSeconds`), with `limit`, `value`, `used` and, for pages and questions,
  `resetsAt`. `GET /api/v1/account/usage` answers the caller's use.
- An account's deletion removes its counts. Test mode allows 1000 questions and refuses uploads only at a full disk
  (100%). Rolling back: see V66.

## Request rates

_`limits`, public contract 1.80.0_

`RequestRateFilter` counts every `/api/v1` request,
except `/api/v1/version`, after the service credential is checked and before any other filter or controller.

- **Two counts.** The visitor address (`X-Client-Address`, read as the guard reads it, [accounts.md](accounts.md#slow-down-guessing-and-message-abuse)) is judged first, then the account the
  session token belongs to. A request refused for the account still counts for the address. Without an address only
  the account is counted. A token of no session counts for the address only. Both tiers are counted.
- **Rates.** 600 requests per minute for an account and 1200 for an address (`RequestRateSettings`). Test mode uses
  1,000,000 for both. A bucket holds one minute of requests and gets a sixth back every 10 seconds, so a wait is at
  most 10 seconds and then leaves room for a whole page.
- **Redis.** One Bucket4j bucket per key, `gmshield:limit:rate:account:<id>` and
  `gmshield:limit:rate:address:<hex of vault.tokenHash("rate-address", IP or /64)>`, shared by every process. A key
  expires when its bucket would be full again. A newer process applies its own rate to a bucket that exists.
  `RedisRateStore` has its own connection. Requests for one key take turns inside a process.
- **Refusal:** 429 `limit.request_rate`, with `limit` (`request_rate`), `retryAfterSeconds` and `Retry-After`. It does
  not say which count was passed. The log line `limit.refused` does (`count`), with the account id and never an address
  or its hash.
- **When Redis fails**, the request goes on and `limit.rate_unavailable` is logged. The wait for the counter's turn and
  the wait for Redis are separate, each at most 1 second. Opening the first connection can take longer.

## Automatic blocks

_`accounts` and `limits`, public contract 1.84.0_

An ordinary, active account that keeps
pushing past the limits is blocked for 24 hours, without an administrator.

- Counted per account in Redis (`gmshield:limit:events:<kind>:<account>`): `limit` (refused for file size, storage, pages
  or questions), `upload` (`upload.format_refused` or `ingestion.file_unreadable`) and `rate` (minutes refused by the
  account's own rate). A stored file or photo set counts once per kind, and a minute once. A new file refused before its
  upload exists has no id, so each such attempt counts. A full disk, an unreadable account and the address rate do not
  count. The thresholds and windows are the `GMSHIELD_BLOCK_*` settings.
- `AbuseEvents` counts after the caller's transaction, whether it commits or rolls back. A failure of Redis or of the
  block is logged (`limit.event_failed`), and the request keeps its answer.
- `AccountBlocks.blockAutomatically` changes the state, the row in `account_block` (V68) and the audit entry
  (`account.blocked_automatically`, no actor) in one transaction; the sessions end after it. The row has its own seal,
  which includes the account's seal version: an edited, deleted or older row never ends a block.
- The end is audited as `account.block_ended` with no actor. A sign-in does it on the spot, and a sweep does it every
  minute (`GMSHIELD_BLOCK_SWEEP_EVERY`). The counters then start again, as after an unblock.
- `PUT /api/v1/administration/blocks/{accountId}/permanent` removes the end (`account.block_kept`, 204) with the guards of
  an administrator's block ([administration.md](administration.md#blocking-unblocking-and-deleting-an-account)). Already permanent: 204, nothing written. Any other state: `request.account_not_eligible` (409).
- A refused sign-in's `request.account_blocked` has `params.until` while the block has an end, only for who proved the
  account is theirs. An item of the accounts list has `automaticBlock`, or null.
- Rolling back: the frontend first (it requires contract 1.84.0), then the backend. An earlier backend sees a plain
  blocked account, with no end, that an administrator can unblock. Deploy the backend before the frontend.

## Settings administrators change

_`limits`, V69, public contract 1.85.0_

Administrators change the limits of ordinary accounts,
the thresholds of automatic blocks and the monthly spending ceiling without a release.

- **Value in force:** the row in `setting`, else the start-up setting (`GMSHIELD_LIMIT_*`, `GMSHIELD_BLOCK_*`; the
  ceiling has none). A changed setting no longer follows its start-up setting. Nothing is cached: each check reads the
  table once, in the caller's transaction. A row that cannot be a value fails the request (500); no limit is skipped.
- **Events:** a limit's refusal is counted by the reading that refused it. A file or a rate reads the account and the
  threshold in one transaction of its own.
- `GET /api/v1/administration/settings` answers each setting's `value`, `defaultValue` and `version` (0 while never
  changed). `PUT` takes `settings`, a list of `name`, `value` and `version`, and answers the new ones. Units: bytes,
  counts, seconds (whole minutes), US dollar cents. `server-disk-percent`, the request rates and the models stay start-up
  settings.
- **Save:** one transaction under the lock of tier changes, where the actor is checked again. All changes are made or
  none, each with one `setting.changed` entry (`name`, `old`, `new`; absent for no ceiling). The value in force writes
  nothing.
- **Refusals:** `request.stale_version` (409, `setting`), judged per setting. `request.invalid` (400, `setting`,
  `reason`): `not_whole`, `too_small`, `too_large`, `over_storage`, `under_file_size`, `never_reached`.
- Rolling back: the frontend first (it requires contract 1.85.0), then the backend, which uses the start-up values
  again. Deploy the backend before the frontend.

## The spending ceiling

_`limits`, public contract 1.86.0_

`SpendingCeiling` compares the installation's AI
cost of the current UTC month with the `spending_ceiling` setting. Both are read at each check; nothing is kept.

- **Levels:** `none` (no ceiling), `normal`, `warning` from 80%, `reached` from 100%, in whole nano-dollars.
- **While reached,** every claim of a job that calls a model gets the `lightweight` tier, whatever the account's tier,
  until the next UTC month or a raised or removed ceiling. A job already claimed keeps its model, and the lightweight
  model still costs money, so spending can pass the ceiling. The ceiling never refuses use.
- **It saves only if the lightweight model is cheaper.** The default is `gpt-6.1-terra` for both tiers. Set
  `GMSHIELD_MODEL_AZURE_OPENAI_LIGHTWEIGHT=gpt-6-luna` (its Azure deployment must exist) for the ceiling to save.
- A ceiling or cost that cannot be read fails the claim (500) and the job stays offered.
- `GET /api/v1/spending` (any signed-in account) answers `ceilingReachedUntil`, the end of the month, or null when not
  reached. `GET /api/v1/administration/server` adds `spendingCeiling` (US dollar cents, or null) and `spendingLevel`.
- Rolling back: the frontend first (it requires contract 1.86.0), then the backend, which ignores the ceiling again (no
  migration). Deploy the backend before the frontend.
