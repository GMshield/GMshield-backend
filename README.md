# GMshield-backend

The REST API and system of record of GMshield, an assistant for tabletop RPG game masters (GMs). A GM uploads rulebooks
and notes, organises them into systems and campaigns, asks questions that are answered from those sources with
citations, and writes and keeps their own content. This application stores all of it, encrypted, and decides who may
read what.

It is one modular monolith: Java 27 and Spring Boot 4.2 with Spring Modulith, built with Gradle, on PostgreSQL and
Redis.

## Where it fits

GMshield is four repositories:

| Repository | What it is | How it meets the backend |
|---|---|---|
| **GMshield-backend** (this one) | the REST API and system of record | |
| GMshield-frontend | the web application: Next.js, a Backend for Frontend, and the only public application | calls the public API `/api/v1` with its service credential |
| GMshield-worker | the Python AI worker: reads files, calls the models, writes the search index (Qdrant) | takes jobs from Redis streams and reports through the internal API `/internal/v1` with its own credential |
| [GMshield-pipeline](https://github.com/GMshield/GMshield-pipeline) | the self-hosted CI/CD: tests, scans, builds and deploys every application | reads [`.gmshield/pipeline.toml`](.gmshield/pipeline.toml) and builds the [`Dockerfile`](Dockerfile) |

The browser never reaches the backend: only the frontend and the worker do, on private networks, over HTTPS. The
backend never calls a model: it records a job, offers it on Redis, and the worker
does the work.

```
browser ──> frontend ──/api/v1──> backend ──> PostgreSQL, encrypted file store
                                   │  ▲
                              Redis│  │/internal/v1
                                   ▼  │
                                  worker ──> models, Qdrant
```

## Stack

| What | Version |
|---|---|
| Java | 27 (Temurin 27.0.1) |
| Spring Boot | 4.2.0-RC2 |
| Spring Modulith | 2.2.0-RC1 |
| Gradle | 9.8.2 (wrapper committed) |
| PostgreSQL | 18.6 (development image) |
| Redis | 8.10.3 (development image) |

Every version, where it is set and how it was chosen is in [docs/development.md](docs/development.md#versions).

## Structure

The base package is `io.github.gmshield`. Each direct sub-package is a module:

| Module | Holds |
|---|---|
| `shared` | the error model, trace ids, log lines, start-up checks, contract versions, the owner context, ids (UUID v7) |
| `vault` | encryption at rest: every encryption, hash and signature of the application |
| `audit` | the append-only audit log |
| `jobs` | background work that survives a restart, offered to the worker through Redis |
| `accounts` | sign-in with Google or a password, accounts, sessions, terms, account deletion |
| `library` | systems, campaigns, their Shields (the GM's private space) and stored dice rolls |
| `materials` | uploaded files: resumable upload, ingestion into pages and passages, indexing |
| `scope` | the one resolver of what a campaign may use to answer |
| `conversations` | conversations, questions and answers, library search, drafts and checks |
| `knowledge` | each system's ontology and the records extracted from materials |
| `artifacts` | what the GM writes and keeps: artifacts, versions, notes, sharing, exports |
| `limits` | the model setting, usage and cost, account limits, request rates, automatic blocks |
| `exports` | the export of an account's data |
| `administration` | what administrators read and do, and the restore check |

Every module is split into three parts, and the build fails when the rule is broken (`ModuleBoundaryTest`):

| Part | Holds | Who may use it |
|---|---|---|
| `web` | controllers, filters, request and response types | its own module |
| `service` | the module's logic and the types it offers | its own module and other modules |
| `data` | persistence | its own module |

A module also names the modules it may use in its `package-info.java`. The full table is in
[docs/architecture.md](docs/architecture.md#modules).

Conventions every module follows:

- **Two APIs.** Public under `/api/v1` (the frontend), internal under `/internal/v1` (the worker), camelCase JSON.
- **Committed contracts.** `openapi/public.json` and `openapi/internal.json` are generated, versioned and committed.
  The build fails when the code and a file differ.
- **One error model.** Every error is `application/problem+json` with a `code` such as `request.not_found`.
- **Structured logs.** One JSON object per line, with a trace id; event names and ids only, never content or a secret.
- **One owner per row.** Every library row belongs to one account, and every query is filtered by it.

## Build, run and test

Neither Java nor Gradle needs to be installed: everything builds and runs in Docker.

```sh
docker build --target test .                    # unit tests and every build guard
docker build --target integration -t gmshield-backend-it .   # the integration tests' image
docker build -t gmshield-backend .              # the production image
```

To run the whole of GMshield on a workstation (PostgreSQL, Redis, Qdrant, the backend and, when their clones sit beside
this one, the frontend and the worker):

```sh
dev/start     # builds what changed, starts everything, waits until healthy
dev/stop      # stops and removes the containers; data is kept
```

The backend then answers at `https://localhost:8443` and the frontend at `http://127.0.0.1:3000`.
[`dev/README.md`](dev/README.md) has the addresses, the throwaway credentials and the options.

With a JDK 27 installed, `./gradlew check` runs the unit tests without Docker; they need neither PostgreSQL nor Redis.
The integration tests run against a real PostgreSQL and Redis. After an intended change of an API, regenerate the
OpenAPI documents and raise the contract version. The commands for both are in
[docs/development.md](docs/development.md#build-and-start).

Two rules hold for every change:

- **Migrations are add-only and never edited.** Each one keeps the previous release working, because every application
  deploys and rolls back alone.
- **Understood in one release, written in the next.** A new state, kind, error code or key is first released as
  something every application accepts, and only the following release starts to write it.

## Configuration

Settings come from the environment and are checked before anything starts. A refused start prints one line that names
the settings, never a value, and exits with status 78. [`.env.example`](.env.example) lists every setting with its
default; [docs/configuration.md](docs/configuration.md) explains each.

The ones a start cannot do without:

| Setting | Meaning |
|---|---|
| `GMSHIELD_DB_URL`, `GMSHIELD_DB_USER`, `GMSHIELD_DB_PASSWORD` | PostgreSQL |
| `GMSHIELD_REDIS_HOST`, `GMSHIELD_REDIS_USERNAME`, `GMSHIELD_REDIS_PASSWORD` | Redis |
| `GMSHIELD_VAULT_MASTER_KEY`, `GMSHIELD_VAULT_INDEX_KEY` | the two vault keys, 32 random bytes in Base64 each. Without the master key no stored value and no backup can be read: keep a copy off the server |
| `GMSHIELD_GOOGLE_CLIENT_ID`, `GMSHIELD_GOOGLE_CLIENT_SECRET` | the Google OAuth client for sign-in |
| `GMSHIELD_PUBLIC_URL` | the frontend's origin as the browser sees it |
| `GMSHIELD_FRONTEND_CREDENTIAL`, `GMSHIELD_WORKER_CREDENTIAL` | the two service credentials |
| `GMSHIELD_HTTPS_PORT` | the HTTPS listener, the only listener outside test mode |

Secrets may also come as files in `/run/gmshield/secrets`. `GMSHIELD_MODE=test` is set only by the pipeline: it uses
fixed throwaway settings and refuses to start beside a production secret.

## Security in short

- **Encryption at rest.** Content, personal data and files are encrypted with AES-256-GCM under one data key per
  account, itself wrapped by the master key. Only the `vault` module may use cryptography; the build enforces it.
- **Owner isolation.** A row is read only by its owner; a cross-owner audit tests the routes.
- **Service credentials.** `/api/v1` answers only the frontend's credential and `/internal/v1` only the worker's,
  before any controller.
- **HTTPS only.** TLS 1.3 with a certificate of the private authority; PostgreSQL and Redis over verified TLS.
- **Sessions.** Tokens rotate, a reused token ends the session, and a session ends after 24 hours idle or 7 days.
  Passwords are hashed with Argon2id and checked against a list of breached passwords.
- **Abuse.** A guard slows down guessing and mail abuse; request rates, account limits and automatic blocks protect
  the service; administration works only in a session signed in with Google.
- **Audit and privacy.** An append-only audit log; a person can export their data and delete their account.
- **The container.** Runs as an unprivileged user on a read-only root filesystem, with every capability dropped.

## Documentation

The details live in [`docs/`](docs). The feature files describe each behaviour with its routes, rules, limits, error
codes, log lines, deploy order and rollback notes, and name the contract version that introduced it. Where a later
section refines an earlier one, the later section is the current behaviour.

| File | What it holds |
|---|---|
| [architecture.md](docs/architecture.md) | the modules and what each may use, the build rules, the two APIs and their credentials, contracts, errors, logs, health |
| [configuration.md](docs/configuration.md) | every setting with its default, test mode, secrets as files, the HTTPS listener |
| [development.md](docs/development.md) | pinned versions and how they were chosen, build and test commands, regenerating the OpenAPI documents, integration tests, rules for changes |
| [operations.md](docs/operations.md) | the production image, branches and delivery, the pipeline contract, the NFR-1 gate, the restore check and its exit codes |
| [vault.md](docs/vault.md) | encryption at rest: formats, data keys, replacing the master key, fingerprints, the file store, seals |
| [accounts.md](docs/accounts.md) | sign-in with Google, sign-up and sign-in with a password, recovery, the Account page, the guard, sessions, terms, incident notices, first-run guidance |
| [data-export-and-deletion.md](docs/data-export-and-deletion.md) | the export of an account's data and the deletion of an account |
| [library.md](docs/library.md) | owner isolation and its audits, systems, campaigns and their deletion, paged lists, Shields, rolls, the party, the sample library |
| [materials.md](docs/materials.md) | the resumable upload, ingestion (cleaning, pages, passages, pictures), the quality report and review, versions, indexing |
| [scope.md](docs/scope.md) | what a campaign may use: the resolver, the three tiers, the question input |
| [conversations.md](docs/conversations.md) | asking a question, the answer's events and references, search, conversations by area, drafts, rule and balance checks, the creation assistants, the running summary of a chat's older turns |
| [knowledge.md](docs/knowledge.md) | record types, extraction, browsing, records in search and answers, ontology proposals (and approving them all, with advice on conflicts), corrections and deletions |
| [artifacts.md](docs/artifacts.md) | artifacts and their versions, saving a draft, overrides and relations, sharing, the scope of the whole system, exports to files, notes, the item encyclopedia |
| [limits.md](docs/limits.md) | the model setting, tiers and cost, account limits, request rates, automatic blocks, administrators' settings, the spending ceiling |
| [administration.md](docs/administration.md) | the audit log, the first administrator, the dashboard, the allowlist, blocking and deleting accounts |
| [jobs.md](docs/jobs.md) | the job row, the claim protocol, retries, handlers, the sweep, models per job, the index count |

The shared development setup is described in [`dev/README.md`](dev/README.md).

## Delivery

Work on feature branches, merge into `develop`, then open a pull request from `develop` to `main`. The pipeline tests
and scans every push to `develop`; `main` accepts only code that passed there, and a merge into `main` builds, deploys
and, on failure, rolls back. See [docs/operations.md](docs/operations.md#branches-and-delivery).

## License

The code is under the MIT License: see [LICENSE](LICENSE). Files that carry their own license notice keep it: the
Gradle wrapper (Apache License 2.0), the Noto Sans fonts (SIL OFL 1.1, `src/main/resources/fonts/OFL.txt`) and the
SecLists password list (MIT; source and license in `src/main/resources/accounts/NOTICE`).
