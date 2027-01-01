# Development: versions, build, tests and rules for changes

What a person changing the backend needs: the pinned versions and how they were chosen, the Docker commands that build and test everything, how to regenerate the OpenAPI documents, how to run the integration tests by hand, and the two rules every change follows. The shared development setup (data services and the three applications) is in [`dev/README.md`](../dev/README.md).

## Versions

Checked on 2027-01-01. Libraries are selected for compatible releases published by the release-age policy, with
security fixes applied even when they fall outside the normal waiting window. Gradle and every container
image are the newest compatible release at least two weeks old that day, and images are also pinned by digest.

| What | Version | Where it is set |
|---|---|---|
| Java | 27 (Temurin 27.0.1) | `build.gradle.kts` (toolchain), `Dockerfile` |
| Spring Boot | 4.2.1 | `build.gradle.kts` |
| Spring Modulith | 2.2.0 | `build.gradle.kts` |
| springdoc-openapi | 3.3.1 | `build.gradle.kts` |
| JaCoCo | 0.8.16 | `build.gradle.kts` |
| Embedded Tomcat | 11.0.29 (CVE-2026-118028 fix) | `build.gradle.kts` |
| Apache PDFBox | 3.0.8 (Apache-2.0; checked 2026-11-27): the artifact exports, with Noto Sans Regular and Bold (SIL OFL 1.1, `src/main/resources/fonts/OFL.txt`) | `build.gradle.kts`, `src/main/resources/fonts/` |
| Bouncy Castle (`bcprov-jdk18on`) | 1.87 (Bouncy Castle Licence, MIT style; released 2026-11-11, checked 2026-11-30): Argon2id for spring-security-crypto; spring-security-crypto and spring-boot-starter-mail come from the Spring Boot BOM | `build.gradle.kts` |
| Bucket4j (`bucket4j_jdk17-lettuce`) | 8.24.0 (Apache-2.0): the request rates in Redis. Its pom names Lettuce 6.1.8 as provided; the integration tests run it on the Lettuce 7.8.0 that Spring Boot brings | `build.gradle.kts` |
| Gradle | 9.9.4 (released 2026-12-10), wrapper committed with the distribution checksum | `gradle/wrapper/gradle-wrapper.properties` |
| Build image | `eclipse-temurin:27.0.1.0-jdk-alpine` (JDK released 2026-10-24) | `Dockerfile` |
| Runtime image | `eclipse-temurin:27.0.1.0-jre-alpine` | `Dockerfile` |
| PostgreSQL (development) | `postgres:18.6-alpine` (released 2026-08) | `dev/compose.yaml` |
| Redis (development) | `redis:8.10.3-alpine` (released 2026-10-26) | `dev/compose.yaml` |
| Qdrant (development) | `qdrant/qdrant:v1.20.0` (released 2026-10-22) | `dev/compose.yaml` |

Everything else (Tomcat, Flyway, the PostgreSQL driver, Lettuce, Jackson, JUnit) is the version
that Spring Boot 4.2.0-RC2 manages.

## Build and start

Neither Java nor Gradle needs to be installed: everything builds and runs in Docker.

```sh
docker build --target test .                                               # tests and every build guard
docker build --target test-reports --output type=local,dest=out .          # test results, coverage, classes
docker build --target integration -t gmshield-backend-it .                  # the integration tests (see below)
docker build -t gmshield-backend .                                         # the production image
dev/start                                                                  # data services and applications
dev/stop
```

### Regenerate the OpenAPI documents

After an intended change of an API, regenerate `openapi/*.json` with the pinned build image on
the mounted repository (it leaves `build/` and `.gradle/` behind, both ignored by git):

```sh
docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -e GRADLE_USER_HOME=/tmp/gradle \
  -v "$PWD":/workspace -w /workspace \
  eclipse-temurin:27.0.1.0-jdk-alpine@sha256:a63e42ef2a577cdb0802b73bb6f8fa2c3b0ebf1b4f00f29eb22e7f4d83b234f7 \
  ./gradlew --no-daemon test -PupdateOpenApi
```

### Integration tests

The integration tests (`src/integrationTest`, `./gradlew integrationTest`) run against a real
PostgreSQL and Redis at the test-mode hosts `postgres:5432` and `redis:6379` (`GMSHIELD_MODE=test`):
the cross-owner tests of every kind of library item, a first sign-in that stores the account alone and the owner of
every query, and the jobs (create and rollback, offer, claims, grants, lapses and attempts, a deleted message,
a flushed Redis, trimming and the ingestion round robin), and the uploads (the stored rows, a multi-part upload
read back and decrypted, the lease, completion, a refused format and the sweep resumed after each step), and the
material details (V7's columns and checks, `material_system` within its owner and its cross-owner test, the newest-version
query and its cursor), and the query GMshield-pipeline's monitor counts failed jobs with (`MonitorJobsSqlIntegrationTest`:
the same string as `gmshield_ci/monitor.py` `JOBS_SQL`; change both together). `check` compiles them but
does not run them. To run the image by hand:

```sh
docker network create gm-it
docker run -d --name gm-it-pg --network gm-it --network-alias postgres -e POSTGRES_DB=gmshield \
  -e POSTGRES_USER=gmshield -e POSTGRES_PASSWORD=gmshield-test-mode postgres:18.6-alpine
docker run -d --name gm-it-redis --network gm-it --network-alias redis redis:8.10.3-alpine
docker run --rm --network gm-it -e GMSHIELD_MODE=test gmshield-backend-it   # exit 0: passed
```

[`dev/README.md`](../dev/README.md) describes the shared development setup, used by the frontend and
the worker as well. With a JDK 27 installed, `./gradlew check` runs the same tests without Docker
(they need neither PostgreSQL nor Redis).

## Rules for changes

- **Migrations** are Flyway scripts in `src/main/resources/db/migration`, named
  `V<number>__<what>.sql`. A script that has been merged is never edited: a change is a new script.
  The database enforces structure only (no triggers, procedures or row-level security). Each
  migration keeps the previous backend release working, because every application deploys and
  rolls back alone: add first, remove in a later release.
- **Understood in one release, written in the next.** A new state, kind, error code or key is
  first released as something every application accepts and handles, and only the following
  release starts to write or send it. A rollback of one application then never meets a value it
  does not know.

### Pointers in merged migrations

A merged migration is never edited, comments included (Flyway checks each script's checksum). Some migration headers
therefore still point at sections of the README as it was before the details moved here. They now lead to:

| A migration says `README.md`, … | Now in |
|---|---|
| "Rules for changes" | this section |
| "Delete a system", "Delete a campaign" | [library.md](library.md#library-and-its-owner) |
| "Index an accepted material" | [materials.md](materials.md#index-an-accepted-material) |
| "Delete a material" | [materials.md](materials.md#delete-a-material-remove-a-superseded-version) |
| "Ask a question" | [conversations.md](conversations.md#ask-a-question) |
| "Search the library" | [conversations.md](conversations.md#search-the-library) |
| "Delete a conversation" | [conversations.md](conversations.md#delete-a-conversation) |
