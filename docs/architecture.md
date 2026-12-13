# Architecture and API conventions

The backend is one modular monolith (Spring Modulith) under the base package `io.github.gmshield`. This file describes the modules and what each may use, the build rules that keep them apart, and the conventions every module follows: the two APIs and their credentials, the committed contracts, the error model, the log lines and the health route. Each module's behaviour is in its own file (see the table below).

## Modules

Each direct sub-package of `io.github.gmshield` is a module, split into three parts:

| Part | Holds | Who may use it |
|---|---|---|
| `web` | controllers, filters, request and response types | its own module |
| `service` | the module's logic and the types it offers | its own module and other modules |
| `data` | persistence | its own module |

A module names the modules it may use in its `package-info.java`
(`@ApplicationModule(allowedDependencies = "shared :: service")`). That file is the authority; the table below
copies it.

| Module | Holds | May use (`service` of) | Described in |
|---|---|---|---|
| `shared` | the error model, trace ids, log lines, start-up checks, the contract versions, the owner context and `Ids`, which mints every id as a UUID v7 | nothing | this file, [configuration.md](configuration.md) |
| `vault` | encryption at rest | `shared` | [vault.md](vault.md) |
| `audit` | the append-only audit log | `shared` | [administration.md](administration.md#audit-log) |
| `jobs` | background work that survives a restart | `shared`, `vault`, `library` | [jobs.md](jobs.md) |
| `library` | systems, campaigns, their Shields and the stored rolls | `shared`, `vault` | [library.md](library.md) |
| `materials` | materials and the resumable upload of their files | `shared`, `vault`, `jobs`, `library`, `limits`, `administration` | [materials.md](materials.md) |
| `scope` | what a campaign may use | `shared`, `library`, `materials`, `vault` | [scope.md](scope.md) |
| `limits` | the model setting, the usage of model calls, account limits and request rates | `shared`, `accounts`, `audit`, `jobs`, `library` | [limits.md](limits.md) |
| `conversations` | a campaign's conversations and their answers | `shared`, `jobs`, `scope`, `library`, `vault`, `limits` | [conversations.md](conversations.md) |
| `knowledge` | each system's ontology and the extracted records | `shared`, `vault`, `library`, `materials`, `scope`, `jobs`, `accounts` | [knowledge.md](knowledge.md) |
| `artifacts` | what the GM writes and keeps in a campaign | `shared`, `vault`, `library`, `knowledge`, `jobs`, `scope`, `conversations` | [artifacts.md](artifacts.md) |
| `accounts` | sign-in, accounts and sessions | `shared`, `vault`, `audit`, `library` | [accounts.md](accounts.md) |
| `exports` | the export of an account's data | `shared`, `vault`, `library`, `artifacts`, `conversations`, `materials`, `accounts`, `knowledge`, `scope` | [data-export-and-deletion.md](data-export-and-deletion.md) |
| `administration` | what administrators read and do, and the restore check | `shared`, `accounts`, `audit`, `limits`, `jobs` | [administration.md](administration.md), [operations.md](operations.md#restore-check) |

Narrower rules than the table shows:

- `jobs` uses no feature module except `library`'s deletion handler port.
- `administration` uses one class of `jobs`, `jobs.service.JobCounts`, and nothing else of it.
- `materials` uses `administration` only to implement its port `SampleLibraryReadBack` (the restore check's read).
- Neither `library` nor `materials` may use `knowledge`.
- Only `materials` and `scope` may depend on `materials.service.ScopeReads` (AD-9).

## Build rules

`ModuleBoundaryTest` fails the build when:

- a class uses another module's `web` or `data`, or a module that is not allowed;
- a class outside `materials` and `scope` depends on `materials.service.ScopeReads`;
- a class outside `vault` uses a cryptography or digest API (the list is in [vault.md](vault.md)).

Fixtures (`src/boundaryFixtures`) prove that each rule fails when it should.

## APIs

Public under `/api/v1`, internal under `/internal/v1`, camelCase JSON. The frontend is the only caller of the public
API and the worker the only caller of the internal one.

## Credentials

`/api/v1` requires the frontend's service credential and `/internal/v1` the worker's, `/internal/v1/version`
included. Both OpenAPI documents (`/v3/api-docs/public`, `/v3/api-docs/internal`) answer without one.

### Service credential

`shared.web.ServiceCredentialFilter` lets an `/api/v1`
request through only with exactly one `Authorization: Bearer <GMSHIELD_FRONTEND_CREDENTIAL>`,
compared in constant time; anything else is `service.unauthenticated` (401) before any controller.
The actuator, `/internal` and the OpenAPI documents keep their own rules.

### Worker credential

`shared.web.WorkerCredentialFilter` does the same for every
`/internal/v1` request with `Authorization: Bearer <GMSHIELD_WORKER_CREDENTIAL>`. The one exception is
`/internal/v1/test-mode/**`, and only in test mode, where those routes exist. The frontend's credential
opens nothing of `/internal/v1`, and the worker's nothing of `/api/v1`.

## Contract

`openapi/public.json` and `openapi/internal.json` are generated and committed, each
with a version (`ContractVersions`). `GET /api/v1/version` and `GET /internal/v1/version` answer
the version of their document. The build fails when a generated document differs from its file:
after an intended change run `./gradlew test -PupdateOpenApi`, raise the version, commit the file
(the Docker command is in [development.md](development.md#regenerate-the-openapi-documents)).

The feature files name the contract version in which each route or field appeared (for example "public contract
1.68.0"); the frontend and the worker state the minimum version they accept.

## Errors

Every error is `application/problem+json` with `type`, `title`, `status`,
`category`, `code` (`category.reason`), `params` and `traceId`, and nothing internal. A module
throws `ApiException` with an `ApiProblem`.

## Logs

One JSON object per line with `timestamp`, `level`, `traceId`, `unit` and `event`.
Own code logs an event name and ids or numbers as key-value pairs
(`log.atInfo().addKeyValue("pages", 12).log("material.accepted")`): never content, never a secret.
The trace id comes from a valid `traceparent` header, otherwise it is new.

## Health

`GET /actuator/health` answers the status only; no other actuator path answers.
