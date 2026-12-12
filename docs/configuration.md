# Configuration reference

Every setting the backend reads comes from the environment (or, for secrets, from a file) and is checked before anything starts. This file lists each setting with its meaning and default, the fixed values of test mode, the rule for secrets given as files, and how the HTTPS listener behaves. [`.env.example`](../.env.example) lists the same settings with their defaults and empty secrets.

## Settings

Read from the environment and checked before anything starts. A refused start prints one line
that names the settings, never a value, and exits with status 78.
[`.env.example`](../.env.example) lists them with their defaults and empty secrets, for a start by hand
(`docker run --env-file .env`); [`dev/.env.example`](../dev/.env.example) holds the development setup's overrides.

| Setting | Meaning |
|---|---|
| `GMSHIELD_DB_URL` | JDBC address of PostgreSQL (required); in production it ends in `?sslmode=verify-full&sslrootcert=/run/gmshield/certs/ca.crt` |
| `GMSHIELD_DB_USER` | database user (required; `gmshield_backend` in production) |
| `GMSHIELD_DB_PASSWORD` | database password (required, secret) |
| `GMSHIELD_REDIS_HOST` | Redis host (required) |
| `GMSHIELD_REDIS_PORT` | Redis port (default 6379) |
| `GMSHIELD_REDIS_USERNAME` | Redis account (required; `backend` in production) |
| `GMSHIELD_REDIS_PASSWORD` | Redis password (required, secret) |
| `GMSHIELD_REDIS_TLS` | `true` (default): TLS verified, chain and host name, against `/run/gmshield/certs/ca.crt`; `false` only in the development setup |
| `GMSHIELD_VAULT_MASTER_KEY` | 32 random bytes in Base64 (required, secret): wraps every data key. Losing it, or changing it without `GMSHIELD_VAULT_PREVIOUS_MASTER_KEY`, makes every stored value unreadable; keep a copy off the server (the infrastructure documentation, `INFRASTRUCTURE.md`, "Key copy"): no backup can be read without it |
| `GMSHIELD_VAULT_INDEX_KEY` | 32 random bytes in Base64 (required, secret, different from the master key): source of the fingerprint and token-hash subkeys |
| `GMSHIELD_VAULT_PREVIOUS_MASTER_KEY` | the master key being replaced (optional, secret, empty is unset): 32 bytes in Base64, different from the master and the index key, else `setting.invalid` naming it; test mode refuses to start beside it. Data keys under it are still read, and every start wraps them again under `GMSHIELD_VAULT_MASTER_KEY` (`vault.master_rewrapped`, [vault.md](vault.md)). Remove it only after a start reported `left=0` and `unreadable=0`; until then roll forward, never back to a release without it. Keep the old key's off-server copy until the last backup made before the rotation has expired (30 days): restoring such a backup needs it here |
| `GMSHIELD_FILES_DIR` | the encrypted file store (default `/var/lib/gmshield/files`, where the pipeline mounts the volume `gmshield-backend-files`) |
| `GMSHIELD_LEDGER_DIR` | the list of deleted accounts kept outside the backups (default `/var/lib/gmshield/ledger`, where the pipeline mounts the volume `gmshield-backend-ledger`); outside test mode the backend refuses to start when it cannot write there |
| `GMSHIELD_REAUTHENTICATION_WITHIN` | how recently a session must have been signed in to delete its account, or another one as an administrator (default `10m`, positive) |
| `GMSHIELD_GOOGLE_CLIENT_ID` | the Google OAuth client id (required, secret): entered by hand in `backend.env` |
| `GMSHIELD_GOOGLE_CLIENT_SECRET` | the Google OAuth client secret (required, secret): entered by hand in `backend.env` |
| `GMSHIELD_PASSWORD_SIGN_UP` | `true` or `false` (default `false` outside test mode, `true` in test mode; set but empty is off): password sign-up; outside test mode `true` requires `GMSHIELD_MAIL_APP_PASSWORD`. Keep it off in production until the frontend's `GMSHIELD_CLIENT_ADDRESS_HEADER` is set: the guard's per-address counters need it ([accounts.md](accounts.md#slow-down-guessing-and-message-abuse)) |
| `GMSHIELD_MAIL_APP_PASSWORD` | the Gmail app password of `resenhasecretarpg@gmail.com` (secret; required when password sign-up is on): entered by hand in `backend.env`; test mode refuses to start beside it |
| `GMSHIELD_PUBLIC_URL` | the frontend's origin as the browser sees it, `https` with no path, or `http` only on `localhost`, `127.0.0.1` or `[::1]` (required; `.gmshield/pipeline.toml`): Google redirects to `<it>/auth/google/callback`, which must be a redirect URI of the OAuth client |
| `GMSHIELD_FIRST_ADMINISTRATOR` | the email address of the first administrator (optional, never logged): while no account is allowlisted, the account with it becomes one; a malformed address refuses the start |
| `GMSHIELD_FRONTEND_CREDENTIAL` | the frontend's service credential (required, secret): 32 to 512 characters of `A-Z a-z 0-9 . _ ~ + / = -`; written by GMshield-pipeline's `deploy/data-credentials.sh` into `backend.env` and `frontend.env` |
| `GMSHIELD_WORKER_CREDENTIAL` | the worker's credential (required, secret): the same characters, different from the frontend's; written by `deploy/data-credentials.sh` into `backend.env` and `worker.env` |
| `GMSHIELD_JOB_CLAIM_LAPSE` | a claim lapses this long after its last renewal (default `90s`) |
| `GMSHIELD_JOB_RENEW_EVERY` | the worker renews a claim this often (default `30s`; less than the lapse) |
| `GMSHIELD_JOB_MAX_ATTEMPTS` | claims per job (default `3`) |
| `GMSHIELD_JOB_REOFFER_AFTER` | an offer nobody claimed is made again after this long (default `2m`; less than an hour) |
| `GMSHIELD_JOB_SWEEP_EVERY` | how often the job sweep runs (default `10s`) |
| `GMSHIELD_UPLOAD_SWEEP_EVERY` | how often unfinished uploads past their 6 hours are discarded (default `10m`) |
| `GMSHIELD_VERSION_REMOVAL_SWEEP_EVERY` | how often the removals of discarded versions that stopped half way are finished (default `10m`) |
| `GMSHIELD_INDEX_RETRY_EVERY` | how often the index changes whose job failed get a new job, each run at most 3 times (default `10m`) |
| `GMSHIELD_INDEX_COUNT_EVERY` | how often each owner's indexed sources are counted in Qdrant and a source short of points is indexed again, the first a minute after the start (default `24h`) |
| `GMSHIELD_SYSTEM_DELETION_SWEEP_EVERY` | how often the deletions of systems and campaigns that are due are run again, the first right after the start (default `10m`) |
| `GMSHIELD_EXPORT_SWEEP_EVERY` | how often the data exports still preparing are passed again (a restart, a failure) and those past their time removed, the first right after the start (default `1m`) |
| `GMSHIELD_EXPORT_KEEP_FOR` | how long a data export is kept after it was asked for; one complete download removes it before (default `24h`, positive) |
| `GMSHIELD_JOB_OUTPUT_MAX_BYTES` | the largest file a worker may send back for a job (default `3GB`, a Spring data size in binary units) |
| `GMSHIELD_JOB_OUTPUT_CLAIM_MAX_BYTES` | all the files one claim may send back together (default `8GB`; at least the output limit) |
| `GMSHIELD_INGESTION_STEPS_PER_PAGE` | a version may have at most this many steps per page, plus one (default `4`, 1 to 100) |
| `GMSHIELD_MODEL_PROVIDER` | the active model provider: `azure-openai` (default), `anthropic` or `openai`; there is no fallback. Its two model ids below must be set, valid and priced, else `setting.invalid` |
| `GMSHIELD_MODEL_AZURE_OPENAI_FULL`, `GMSHIELD_MODEL_AZURE_OPENAI_LIGHTWEIGHT` | Azure OpenAI's deployment per tier (default `gpt-6.1-terra` for both) |
| `GMSHIELD_MODEL_ANTHROPIC_FULL`, `GMSHIELD_MODEL_ANTHROPIC_LIGHTWEIGHT` | Anthropic's model per tier (default `claude-sonnet-5-5` and `claude-haiku-5-5`) |
| `GMSHIELD_MODEL_OPENAI_FULL`, `GMSHIELD_MODEL_OPENAI_LIGHTWEIGHT` | OpenAI's model per tier (no default: OpenAI cannot be selected until both are set) |
| `GMSHIELD_LIMIT_FILE_SIZE` | the largest file of an ordinary account (default `100MB`, 1 MB being 1024 x 1024 bytes) |
| `GMSHIELD_LIMIT_STORAGE` | the materials an ordinary account may store (default `500MB`) |
| `GMSHIELD_LIMIT_PAGES_PER_MONTH` | the pages processed for an ordinary account per month (default `500`) |
| `GMSHIELD_LIMIT_QUESTIONS_PER_DAY` | the questions of an ordinary account per day (default `50`) |
| `GMSHIELD_LIMIT_SERVER_DISK_PERCENT` | new uploads are refused, for every account, from this share of the file store's disk used (default `85`, 1 to 100) |
| `GMSHIELD_RATE_ACCOUNT_PER_MINUTE` | requests to `/api/v1` per minute of one account (default `600`, at least 6; test mode 1000000) |
| `GMSHIELD_RATE_ADDRESS_PER_MINUTE` | requests to `/api/v1` per minute from one visitor address (default `1200`, at least 6; test mode 1000000) |
| `GMSHIELD_BLOCK_LIMIT_COUNT`, `GMSHIELD_BLOCK_LIMIT_WINDOW` | actions refused by a limit that block an ordinary account for 24 hours, and within how long (default `20` in `24h`; test mode 1000000) |
| `GMSHIELD_BLOCK_UPLOAD_COUNT`, `GMSHIELD_BLOCK_UPLOAD_WINDOW` | the same for rejected files (default `10` in `24h`; test mode 1000000) |
| `GMSHIELD_BLOCK_RATE_COUNT`, `GMSHIELD_BLOCK_RATE_WINDOW` | the same for minutes with a request refused by the account's rate (default `10` in `1h`; test mode 1000000) |
| `GMSHIELD_BLOCK_SWEEP_EVERY` | how often the automatic blocks that are due are ended (default `1m`) |
| `GMSHIELD_INCIDENT_MAIL_EVERY` | how often a round of an incident notice's mails runs, at most 20 mails each (default `1m`) |
| `GMSHIELD_SESSION_RENEW_AFTER` | when the frontend renews a token (default `15m`; Spring durations such as `20s`, `15m`, `PT15M`) |
| `GMSHIELD_SESSION_OVERLAP` | how long the previous token still serves after a renewal (default `60s`) |
| `GMSHIELD_SESSION_IDLE_TIMEOUT` | a session ends after this long without a call (default `24h`) |
| `GMSHIELD_SESSION_ABSOLUTE_TIMEOUT` | a session ends this long after sign-in (default `7d`) |
| `GMSHIELD_GUARD_FAILURES_BEFORE_WAIT` | counted sign-ins with one typed login or from one client address (and current passwords for one account on the Account page), or sign-ups or recovery requests from one address, before a wait (default `5`, 1 to 1000) |
| `GMSHIELD_GUARD_FIRST_WAIT` | the first wait, doubled with each further attempt (default `1m`; at least 1 ms and at most the forget-after time) |
| `GMSHIELD_GUARD_FORGET_AFTER` | a counter is forgotten this long after its last count, and no wait is longer (default `24h`; 1 ms to 30 days) |
| `GMSHIELD_GUARD_MAILS_PER_ADDRESS_PER_HOUR` | mails one address gets per hour, notices of a change made exempt (default `3`; at most the day total) |
| `GMSHIELD_GUARD_MAILS_PER_DAY` | mails sent in a rolling 24 h before the requests that mail are refused (default `400`, at most 2000; Gmail allows about 500) |
| `GMSHIELD_GUARD_INCIDENT_MAILS_PER_DAY` | the incident notices' share of that total: their mails wait while the rolling 24 h hold this many mails (default `300`, from 1 to `GMSHIELD_GUARD_MAILS_PER_DAY`) |
| `GMSHIELD_MODE` | unset, or `test` |
| `GMSHIELD_HTTPS_PORT` | the HTTPS listener, TLS 1.3 only with the leaf of the private authority, `tls.crt` and `tls.key` in `/run/gmshield/certs` (the pipeline contract sets `8443`). Outside test mode it is required (`setting.missing` without it) and the backend's only listener: nothing listens on `8080`. In test mode it is optional: unset, only HTTP `8080` listens; set, HTTPS listens there too. Not a port from 1024 to 65535, `8080`, or a leaf that is missing, empty or not readable: `setting.invalid`, no start. The restore check starts no listener and needs neither the port nor the leaf (see [HTTPS listener](#https-listener)) |
| `GMSHIELD_RESTORE_CHECK` | the restore check (outside test mode only, else `setting.invalid` with `GMSHIELD_MODE`): the absolute path of a restored backup's manifest. Set, the backend checks the restored data once and exits (see [operations.md](operations.md#restore-check)) |

## Test mode

`GMSHIELD_MODE=test` is set only by the pipeline, never in `.gmshield/pipeline.toml`. It uses
built-in throwaway settings and needs no internet: PostgreSQL at `postgres:5432`, database and
user `gmshield`, password `gmshield-test-mode`; Redis at `redis:6379` without a password. These
values are fixed: in test mode the settings above are not read, so it cannot be pointed at another
host. Test mode uses plain connections and needs no certificate. Its vault keys are random for each
start and held only in memory, and its file store is `/var/lib/gmshield/files`. Test mode refuses
to start when a secret above is present. Any other value of `GMSHIELD_MODE` is refused. A vault key
that is not 32 bytes of Base64, or the same key twice, is refused with `setting.invalid`, as is a
public URL that is not an `https` origin (plain `http` only on `localhost`, `127.0.0.1` or `[::1]`,
where browsers still keep the `__Host-` cookies). Test mode ignores `GMSHIELD_PUBLIC_URL` (the
pipeline's staging copy has it) and refuses the Google client id or secret like any other secret.
Test mode's service credential is the fixed, public `gmshield-test-mode-frontend-credential-not-a-secret`,
which the frontend's test mode also uses; a `GMSHIELD_FRONTEND_CREDENTIAL` beside test mode is refused
like any other secret, and outside test mode a missing one is `setting.missing`. Likewise the worker's
credential in test mode is the fixed, public `gmshield-test-mode-worker-credential-not-a-secret`, which the
worker's test mode also uses. In both modes the
session timings must be positive with overlap < renew-after < idle ≤ absolute, else `setting.invalid`
names all four (or only the unreadable ones).

## Secrets as files

Each production secret (`StartupSettings.SECRETS`: `GMSHIELD_DB_PASSWORD`,
`GMSHIELD_REDIS_PASSWORD`, `GMSHIELD_VAULT_MASTER_KEY`, `GMSHIELD_VAULT_INDEX_KEY`, `GMSHIELD_VAULT_PREVIOUS_MASTER_KEY`,
`GMSHIELD_GOOGLE_CLIENT_ID`, `GMSHIELD_GOOGLE_CLIENT_SECRET`, `GMSHIELD_FRONTEND_CREDENTIAL`,
`GMSHIELD_WORKER_CREDENTIAL`, `GMSHIELD_MAIL_APP_PASSWORD`) may also come as a file named after the setting in the
fixed folder `/run/gmshield/secrets`, beside `/run/gmshield/certs`. Without the folder nothing changes. Any other file in
it is ignored.

- The value is the file's whole content (UTF-8) with one trailing line end (`\n` or `\r\n`) removed. It then meets
  the same checks and trimming as the same value from the environment; an empty or blank file counts as unset (a
  required secret's empty file is `setting.missing`).
- Refused, naming the setting and never a value or a file's content: the same name both in the environment (not
  blank) and in a file (`setting.environment_and_file`); a listed file that cannot be read, is not a regular file (a
  directory, a link to nothing) or is larger than 64 KiB, or is not UTF-8 (`setting.file_unusable`). Test mode beside a
  secret file is refused as beside the variable (`mode.test_with_production_secret`).
- The values become Spring's first property source (`gmshieldSecretFiles`), so every `${...}` placeholder of
  `application.yaml` reads them as it reads the environment. That source wins over command-line arguments and system
  properties too: the conflict check sees only the environment. The values never enter `System.getenv` or a log; the
  latter holds only while nothing dumps Spring's environment (today only `/actuator/health` answers).
- Why not Spring's `configtree:` import: it has no refusal of a name given twice, no size limit and no UTF-8 check, and
  it is read after the start-up check, which must see the files' values.

The pipeline does not mount the folder yet: until then every secret comes from `backend.env`.

## HTTPS listener

Outside test mode the backend serves HTTPS only (AD-23): the server's one Tomcat connector takes
`GMSHIELD_HTTPS_PORT` and TLS (`shared.web.HttpsListener`), and nothing listens on `8080`, not even on localhost. A
production start without the port is refused (`setting.missing`, exit 78). In test mode HTTP `8080` stays for the
pipeline's fixed stand-in addresses (`http://stand-in-backend:8080`), with HTTPS beside it when the port is set:
the staging copy and the end-to-end test open both, with the run's throwaway leaf. Either way the HTTPS listener
serves the whole application: the credential, actuator and rate filters and every controller. It speaks TLS 1.3 only
and presents the backend's leaf, issued by the private authority for the name `gmshield-backend` (GMshield-pipeline
`deploy/certs.sh`). The frontend and the worker verify the chain and that name against `ca.crt`; the backend asks
them for no certificate, their credentials stay the `Authorization` header.

The leaf is read once, at start: after a renewal (GMshield-pipeline `deploy/certs.sh issue --renew`), restart the
backend (`docker restart gmshield-backend`). Its key never appears in a
log. A start without the leaf prints the refusal line that names `GMSHIELD_HTTPS_PORT` and exits with 78, and a file
the server cannot read as a certificate or as a key stops the start as well. One case passes the start: a key that is
not the certificate's (the server does not compare them). Every handshake then fails, so no caller gets an answer and
nothing is sent; `deploy/certs.sh issue` checks the pair each time it runs, the deploy's health check over HTTPS fails
and rolls the release back, and `tests/stack_check.sh` checks that the listener answers. At start the log has one
`https_listener.added` line with the port and `httpListener` (`true` in test mode only).

The contract (`.gmshield/pipeline.toml`) has `port = 8443` and `health_scheme = "https"`: the deploy's health check
calls `https://gmshield-backend:8443/actuator/health` verified against `ca.crt`, and the post-deploy DAST scans that
address. The HTTPS-only release followed a release that served both ports, so that each application could deploy and
roll back alone: rolling back to that earlier release restores a container that serves both ports. The development setup (`dev/`) runs outside test mode too: it makes its own throwaway authority and leaf (see
[`dev/README.md`](../dev/README.md)).
