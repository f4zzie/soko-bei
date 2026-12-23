# 🛒 Soko Bei: crowdsourced market prices for Kenya

[![CI](https://github.com/f4zzie/soko-bei/actions/workflows/ci.yml/badge.svg)](https://github.com/f4zzie/soko-bei/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-Ktor%203%20%7C%20Compose-7f52ff)
![Cassandra](https://img.shields.io/badge/Cassandra-5.0-1287b1)
![MongoDB](https://img.shields.io/badge/MongoDB-8-47a248)
![English | Kiswahili](https://img.shields.io/badge/names-English%20%7C%20Kiswahili-198754)

Traders and buyers report what a unit of a commodity (for example a crate of tomatoes) sold for at a named Kenyan market. The backend converts each report to a price per kilogram and publishes per-market and per-commodity figures: a daily median, the last reported price, the number of reports today, and a daily trend. The Android app is offline-first: reports are queued on the phone and synced when the network returns.

<img src="docs/screenshots/demo.gif" alt="Soko Bei demo" width="260">

**Try it in one command** (Docker): `docker compose up -d --build --wait`, then `curl -s http://localhost:8080/health`. In dev mode the OTP code `000000` is accepted for the synthetic demo numbers only (for example `0700002099`). Run `scripts/smoke-test.sh` for an end-to-end check.

**Unplugged phone presentation:** run `scripts/demo-up.sh` to seed demo prices, open a public HTTPS tunnel and put a verified staging APK on your Desktop. [Installation, airplane-mode demo and security notes](docs/presenting.md).

**Large presentation dataset:** the optional [live-demo loader](docs/presenting.md#large-dataset-on-an-already-running-demo) adds a roughly **80,000-report, 90-day** scenario across **15 Kenyan markets and 18 commodities**, with 40 synthetic accounts, varied units/grades, seasonal changes, short shocks and about 1% price-entry outliers. **Every generated price is demo data, not an observed Kenyan market price.** The catalog extension and server-side history command require `DEV_MODE=true`; production migrations remain the original five-market/ten-commodity catalog. Today's board and the optional 20–40-second live trickle use the real public API and its normal per-user quotas.

---

## Contents

- [Background](#background)
- [Features](#features)
- [Screenshots](#screenshots)
- [Architecture](#architecture)
- [Database design](#database-design)
- [Getting started](#getting-started)
- [Presenting on a wireless phone](docs/presenting.md)
- [Testing and quality](#testing-and-quality)
- [Project structure](#project-structure)
- [Limitations and roadmap](#limitations-and-roadmap)

---

## Background

Market prices in Kenya differ a lot between towns and days, and farmers and small traders rarely see them. Soko Bei collects them from the people at the market. Seeded markets: Wakulima and Marikiti (Nairobi), Kongowea (Mombasa), Kibuye (Kisumu), Nakuru Main Market. Seeded commodities: maize, dry beans, tomatoes, onions, Irish potatoes, cabbage, sukuma wiki, bananas, rice, carrots, named in English and Kiswahili.

---

## Features

**Backend**
- Phone-number login with one-time codes; JWT access tokens and 30-day refresh tokens that rotate on every use, with reuse detection that revokes every session of the account (and revocation on logout or account deletion); consent tracking; account deletion that clears both databases.
- Idempotent report submission: an identical retry returns 200, a conflicting resubmit returns 409.
- Per-report unit conversion to KES per kg, with a versioned conversion table; business days follow Africa/Nairobi.
- Daily median, latest price and report counts per market and commodity, plus a trend endpoint.
- Background jobs that rebuild the derived tables, and an admin rebuild endpoint.
- Rate limits, Prometheus metrics at `/metrics` behind a bearer token (disabled when no token is set), and a startup guard that refuses weak secrets outside dev mode and a too-broad dev-code allow-list in dev mode. See [docs/security.md](docs/security.md).

**Android app**
- Jetpack Compose UI with a Room cache and an outbound report queue.
- WorkManager sync with retry; token refresh; Hilt injection; DataStore settings.
- `debug`, `staging` and `release` build types; release is R8-minified and forbids cleartext HTTP.

---

## Screenshots

Taken from the debug build running on an Android emulator (API 34) against the compose backend, with a few demo reports submitted through the API. The prices are demo data, not real market prices.

| Markets | Compare one product |
| --- | --- |
| <img src="docs/screenshots/markets.png" alt="Markets" width="260"> | <img src="docs/screenshots/compare-markets.png" alt="Compare markets" width="260"> |
| **Price trend** | **Report a price (live price per kg)** |
| <img src="docs/screenshots/trend.png" alt="Trend" width="260"> | <img src="docs/screenshots/report-form.png" alt="Report form" width="260"> |
| **My reports (synced)** | **Kiswahili** |
| <img src="docs/screenshots/my-reports.png" alt="My reports" width="260"> | <img src="docs/screenshots/markets-sw.png" alt="Markets in Kiswahili" width="260"> |

More: [log in](docs/screenshots/login.png) · [settings](docs/screenshots/settings.png)

---

## Architecture

```mermaid
flowchart LR
    subgraph Device["Android app"]
        UI[Report form and price views]
        Room[(Room cache)]
        WM[WorkManager sync]
        UI --> Room
        Room --> WM
    end

    WM -- "HTTPS/JSON, JWT" --> API

    subgraph Backend["Ktor backend (backend/)"]
        API[HTTP routes and auth]
        Jobs[Background jobs<br/>derived-table rebuilds]
        API --> Jobs
    end

    API -- "CQL: prices" --> C[(Cassandra)]
    API -- "users, OTP, refresh tokens" --> M[(MongoDB)]
    Jobs -- "CQL" --> C
```

The backend runs its background jobs in the same process as the HTTP server. Jobs can be turned off with `JOBS_ENABLED=false`.

The sign-in flow (one-time code, short-lived access token, single-use refresh token) and the offline report queue are drawn step by step in [docs/auth-and-sync.md](docs/auth-and-sync.md).

---

## Database design

Cassandra holds all price data, MongoDB holds accounts and credentials. The tables are designed one per query (no secondary indexes, no `ALLOW FILTERING`).

```mermaid
erDiagram
    markets ||--o{ reports_by_market_commodity : "reported at"
    commodities ||--o{ reports_by_market_commodity : "reported for"
    commodities ||--o{ commodity_units : "conversion versions"
    reports_by_market_commodity ||--|| report_locator : "idempotency lookup"
    reports_by_market_commodity ||--o{ reports_by_user : "per-user copy"
    reports_by_market_commodity ||--o{ daily_stats : "derived"
    reports_by_market_commodity ||--o{ latest_price_by_commodity : "derived"
    reports_by_market_commodity ||--o{ latest_price_by_market : "derived"
    reports_by_market_commodity ||--o{ flags_by_report : "flagged"
    users }o--|| reports_by_user : "user_id (MongoDB, no FK)"
```

- **Cassandra** (keyspace `soko_bei`, one table per query, no secondary indexes or `ALLOW FILTERING`): the source of truth `reports_by_market_commodity`, its derived caches, the catalog, `flags_by_report`, `flags_by_user` and `job_state`. Migrations `V001`-`V004` live in `backend/src/main/resources/cql/` and are checksummed by `MigrationRunner`.
- **MongoDB** (database `soko_bei`): `users` (unique index on `phone`), `otp_codes` and `refresh_tokens` (TTL indexes). Account deletion clears the user's reports' `user_id` in Cassandra and deletes the Mongo documents; it can be re-run after a crash.

### Migrations

The Cassandra schema is built by four forward-only CQL migrations, applied at startup by `MigrationRunner` and checksummed (a tampered applied file blocks startup):

| # | Migration | What and why |
| --- | --- | --- |
| V001 | `schema` | Catalog, report tables, derived caches (`latest_price_by_*`, `daily_stats`), flags, job state, and the first version of the account tables. |
| V002 | `seed` | Five markets, ten commodities (English and Kiswahili) and unit conversion factors; 26 are placeholders marked `verified = false`. |
| V003 | `user_lookup_tables` | `refresh_tokens_by_user` and `flags_by_user` lookup tables. |
| V004 | `users_moved_to_mongodb` | Accounts, OTP codes and refresh tokens moved to MongoDB; the superseded Cassandra tables are dropped. |

### Price model

**`reports_by_market_commodity` is the only source of truth; every other price table (`latest_price_by_commodity`, `latest_price_by_market`, `daily_stats`) is a derived cache rebuildable from it.**

This is stated in the header of `backend/src/main/resources/cql/V001__schema.cql`. Practical consequences:

- Writing a report is the only write that changes prices. Derived tables can be dropped and rebuilt without losing data.
- **Conversion corrections policy:** a report keeps the `kg_per_unit`, `conversion_version` and `price_per_kg_kes` it was stored with, forever. Publishing a new `commodity_units` version (a higher `version` for the same commodity and unit) affects only reports submitted afterwards. Derived tables, including a full admin rebuild, aggregate each report's stored `price_per_kg_kes` and never recompute it from the current factor. Old and new reports of one unit are therefore deliberately not retro-corrected; if history must be restated, that is an explicit, separate data migration. A test covers this.
- The derived tables are rebuilt with the admin endpoint described below.

---

## Getting started

### Option A: Cassandra, MongoDB and backend in Docker

```sh
docker compose up -d --build --wait
curl -s http://localhost:8080/health
```

No `.env` file is needed: every value has a dev default in `docker-compose.yml`. To change one (for example `CASSANDRA_MAX_HEAP`), run `cp .env.example .env` first and edit it; compose reads `.env` automatically. `--wait` returns once all three services are healthy.

Cassandra is published on `9042`, MongoDB on `27017`, the backend on `8080`. Cassandra and MongoDB are bound to `127.0.0.1` only. The compose file sets `DEV_MODE=true` by default, so OTP code `000000` is accepted, but only for the synthetic numbers in `DEV_OTP_PHONES` (`0700002000`–`0700002099` and `0700900100`–`0700900109`). Any other number needs the real code from the log. Do not use this in production.

### Option B: Backend from Gradle, databases in Docker

```sh
docker compose up -d cassandra mongodb

DEV_MODE=true \
ADMIN_TOKEN=dev-admin-token \
CASSANDRA_CONTACT_POINTS=localhost:9042 \
MONGODB_URI=mongodb://localhost:27017 \
./gradlew :backend:run
```

`application.conf` defaults `dev_mode` to `false` and `admin_token` to empty (which disables the admin API), so set both explicitly for local runs. With `DEV_MODE=false` the backend refuses to start unless `JWT_SECRET` and `OTP_SECRET` are non-default and at least 32 characters, and `ADMIN_TOKEN` is either empty or at least 32 characters. Migrations run at startup (`MigrationRunner`).

### Android emulator

The Android emulator reaches the host machine at `10.0.2.2`. Point the app's backend base URL at:

```
http://10.0.2.2:8080
```

### Android build types

| Build type | Command | Backend URL (Gradle property) | Cleartext HTTP | Notes |
| --- | --- | --- | --- | --- |
| `debug` | `./gradlew :android:assembleDebug` | `-PsokoDebugBaseUrl`, default `http://10.0.2.2:8080` | only `localhost` and `10.0.2.2` | emulator |
| `staging` | `./gradlew :android:assembleStaging` | `-PsokoBaseUrl`, default `http://localhost:8080` | only `localhost` and `10.0.2.2` | inherits `release` (R8, shrinking, keep rules), signed with the debug keystore, application id `ke.sokobei.app.staging` so it installs next to debug. The localhost default needs `adb reverse tcp:8080 tcp:8080`; for wireless HTTPS use the [presentation launcher](docs/presenting.md) |
| `release` | `./gradlew :android:assembleRelease -PsokoReleaseBaseUrl=https://your.backend` | `-PsokoReleaseBaseUrl`, required | never | the build fails while the URL is still the placeholder `https://api.sokobei.example` or is not `https`. Output is unsigned |

`./gradlew build` assembles debug and staging only; release artifacts are built explicitly so a plain build can never ship the placeholder URL. Release forbidding cleartext is enforced by `NetworkSecurityConfigTest` (unit test) and by the `verifyReleaseNetworkSecurity` Gradle task, which inspects the merged release manifest and runs under `check`.

A step-by-step manual test for a real phone is in [`docs/device-test-checklist.md`](docs/device-test-checklist.md).

### Rebuilding derived tables

```sh
curl -sS -X POST \
  -H "X-Admin-Token: $ADMIN_TOKEN" \
  "http://localhost:8080/v1/admin/rebuild?from=2026-10-16&to=2026-10-17"
```

`from` and `to` are dates (`YYYY-MM-DD`, Africa/Nairobi days) and the range is inclusive. The rebuild recomputes `daily_stats` and the latest-price tables from `reports_by_market_commodity`.

### Configuration

Sources: `.env.example` (compose-level values), `backend/src/main/resources/application.conf` (defaults and override names), and `docker-compose.yml` (what the backend container receives). Where the conf default and the compose default differ, both are shown.

| Variable | Default (conf / compose) | Purpose |
| --- | --- | --- |
| `PORT` | `8080` | HTTP port |
| `CASSANDRA_CONTACT_POINTS` | `localhost:9042` / `cassandra:9042` | Comma-separated host:port list |
| `CASSANDRA_LOCAL_DC` | `datacenter1` | Local datacenter name |
| `CASSANDRA_KEYSPACE` | `soko_bei` | Keyspace created by the migration runner |
| `CASSANDRA_REPLICATION` | `datacenter1:1` | `dc:rf,dc:rf`, rendered as NetworkTopologyStrategy. Production example: `datacenter1:3` |
| `CASSANDRA_STARTUP_TIMEOUT_SECONDS` | `120` | How long startup waits for Cassandra |
| `CASSANDRA_MAX_HEAP` / `CASSANDRA_HEAP_NEWSIZE` | `768M` / `128M` | Compose only: Cassandra container heap |
| `MONGODB_URI` | `mongodb://localhost:27017` | MongoDB connection string (accounts, OTP codes, refresh tokens) |
| `MONGODB_DATABASE` | `soko_bei` | MongoDB database name |
| `MONGO_IMAGE` | `mongo:8` in compose; `mongo:8.0` in Testcontainers | MongoDB image override. CI and the verified local presentation use `mongo:7.0` for kernel compatibility; existing data must be compatible with the selected version |
| `DEV_MODE` | `false` / `true` | Accepts OTP `000000` for numbers in `DEV_OTP_PHONES` and logs OTP codes. Must be `false` in production |
| `DEV_OTP_PHONES` | `+2547000020,+25470090010` | E.164 prefixes that may use the dev code. Each needs at least 5 digits after `+254`, or startup fails. Empty disables the dev code |
| `METRICS_TOKEN` | empty | Bearer token for `GET /metrics`. Empty disables the endpoint (404). 32+ characters when set with `DEV_MODE=false` |
| `JWT_SECRET` | `change-me-change-me-change-me-change-me` / dev value | JWT signing secret. With `DEV_MODE=false`: non-default and 32+ characters or startup fails |
| `OTP_SECRET` | `change-me-otp` / dev value | Secret used for OTP hashing. With `DEV_MODE=false`: non-default and 32+ characters or startup fails |
| `ADMIN_TOKEN` | empty / `dev-admin-token` when unset | Value required in `X-Admin-Token` for admin routes. An explicitly empty value disables every admin route (403), including in compose. With `DEV_MODE=false` it must be 32+ characters when set |
| `REPORT_MAX_AGE_DAYS` | `14` | Reports older than this are rejected |
| `MIN_PRICE_PER_KG` | `1` | Lower bound on price per kg (KES) |
| `MAX_PRICE_PER_KG` | `100000` | Upper bound on price per kg (KES) |
| `CONSENT_VERSION` | `1` | Current consent version |
| `REPORTS_PER_HOUR` | `30` | Per-user report limit |
| `OTP_REQUESTS_PER_15MIN` | `3` | OTP request limit |
| `SMS_PROVIDER` | `console` | OTP sender. Only the console sender exists (codes go to the log); the backend warns when it is used outside dev mode |
| `JOBS_ENABLED` | `true` | Run background jobs in this process |
| `JAVA_OPTS` | `-Xmx384m` | Compose only: JVM options for the backend container |
| `SOKO_TEST_CASSANDRA` | unset | Test only: `host:port` of an external Cassandra for integration tests. Otherwise Testcontainers starts one |
| `SOKO_TEST_MONGO` | unset | Test only: MongoDB URI of an external server (otherwise Testcontainers starts one) |

### API

| Area | Routes |
| --- | --- |
| Health and metrics | `GET /health`, `GET /metrics` |
| Auth | `POST /v1/auth/otp/request`, `POST /v1/auth/otp/verify`, `POST /v1/auth/refresh`, `POST /v1/auth/logout` |
| Catalog | `GET /v1/markets`, `GET /v1/commodities` |
| Prices | `GET /v1/markets/{id}/prices`, `GET /v1/commodities/{id}/prices`, `GET /v1/commodities/{c}/markets/{m}/reports`, `GET /v1/commodities/{c}/markets/{m}/trend` |
| Reports | `POST /v1/reports`, `POST /v1/reports/{id}/flags`, `GET /v1/me/reports` |
| Account | `GET /v1/me`, `POST /v1/me/consent`, `DELETE /v1/me` |
| Admin | `POST /v1/admin/rebuild?from=YYYY-MM-DD&to=YYYY-MM-DD` (header `X-Admin-Token`) |

Errors use the envelope `{"error": {"code", "message", "details"}}`.

`GET /health` always returns a JSON body with the effective `dev_mode` and a status per database, and HTTP 200 only when both Cassandra and MongoDB answer (503 otherwise), for example `{"status":"ok","dev_mode":true,"cassandra":"up","mongodb":"up"}`. It does not report database versions. `dev_mode` stays because the demo tooling refuses to write to a server that is not in dev mode. `GET /metrics` needs `Authorization: Bearer $METRICS_TOKEN`. While the JVM is still starting it is not listening at all, so the compose healthcheck polls `/health` and `--wait` only returns once the backend is ready.

---

## Testing and quality

```sh
./gradlew build                                   # shared + backend + Android unit tests, lint, debug and staging APKs
./gradlew :backend:test                           # backend unit + integration tests (Testcontainers; needs Docker)
./gradlew :android:testDebugUnitTest              # Android unit and Robolectric tests
./gradlew :android:connectedDebugAndroidTest      # Android instrumented tests (needs an emulator or device)
scripts/check-ignored-sources.sh                  # no source file is hidden by .gitignore / .dockerignore
BASE_URL=http://localhost:8080 ADMIN_TOKEN=dev-admin-token scripts/smoke-test.sh
```

| Suite | Count | Notes |
| --- | --- | --- |
| Backend unit + integration | 109 | Time, domain, validation, CQL splitter, startup guard, health/dev-mode report, phone-number privacy, demo generation and exact backfill replay; integration tests use Testcontainers (Cassandra 5.0, MongoDB 8 by default; CI selects MongoDB 7 with `MONGO_IMAGE`) or, with `SOKO_TEST_CASSANDRA=host:port` and `SOKO_TEST_MONGO=mongodb://host:port`, existing servers (each test gets its own keyspace and database) |
| Android unit / Robolectric | 84 | ViewModels, Room DAOs, SyncWorker, report form, wire format, network security config, median-focus and sparse-calendar chart geometry |
| Android instrumented | 20 | Room DAO 9, report form 3, SyncWorker 7, cleartext policy 1. Passed on a local API 34 emulator (`google_apis`, x86_64, headless) and in the CI `instrumented` job |
| Compose + smoke test | all steps | `docker compose up -d --build --wait`, then `scripts/smoke-test.sh`: OTP login, consent, catalog, report (201, then identical resubmit 200), price reads, admin rebuild, logout, account deletion, old token rejected. OTP requests are rate limited, so repeat runs within 15 minutes may fail at the OTP step |
| Android release / staging builds | n/a | `./gradlew :android:assembleStaging`; `./gradlew :android:assembleRelease -PsokoReleaseBaseUrl=https://host` (R8, keep rules in `android/proguard-rules.pro`) |
| CI | 5 jobs | `.github/workflows/ci.yml`: `checks` (shell syntax, demo feeder tests, ignore audit), `backend`, `android`, `smoke`, `instrumented`. Backend, Android and instrumented test reports upload on both success and failure. ShellCheck and actionlint are also run locally. Status: see the CI badge at the top |

The large-demo regression checks are `DemoScenarioTest`, `DemoBackfillIT`, and `python3 -m unittest discover -s scripts -p 'test_demo_feed.py' -v`. They cover production refusal, deterministic report identity/shape, API age-boundary isolation, normalization, daily medians, account/catalog preservation, shared quotas and retry identity. The Python checks also run in CI's `checks` job.

A manual test for a real phone is in [`docs/device-test-checklist.md`](docs/device-test-checklist.md).

### Security

- The admin API is closed unless `ADMIN_TOKEN` is set; the token is compared in constant time (SHA-256 digests) and an empty token returns 403 on every admin route.
- With `DEV_MODE=false` the backend refuses to start unless `JWT_SECRET` and `OTP_SECRET` are non-default and at least 32 characters (`StartupGuardTest`, 10 tests).
- Release builds forbid cleartext HTTP (`NetworkSecurityConfigTest` and the `verifyReleaseNetworkSecurity` task); debug and staging allow it only for `localhost` and `10.0.2.2`.
- Phone numbers are never returned to other users: `PrivacyIT` (`no read endpoint returns another user's phone number`) calls every public and authenticated read endpoint, plus error responses, as an anonymous caller and as a different user and asserts no body contains the first user's number as `07...`, `+254...` or `254...`. Account deletion clears the Cassandra `user_id` references and the MongoDB documents.

---

## Project structure

```
backend/                 Ktor server: api/, service/, repository/, jobs/, config/, domain/, time/, sms/
backend/src/main/resources/cql/   V001-V004 CQL migrations
backend/src/test/        unit tests and *IT integration tests (it/TestHarness.kt)
android/                 Compose app: Room cache, report queue, WorkManager sync (see android/NOTES.md)
android/src/androidTest/ instrumented tests
shared/                  DTOs and constants shared with clients (ke.sokobei.shared)
scripts/                 demo-up.sh, seed-demo.sh, demo-{catalog,backfill,today,trickle}.sh, smoke-test.sh, checks
docs/                    presenting.md, device-test-checklist.md, screenshots/
docker-compose.yml       Cassandra 5.0, MongoDB 8, backend
.github/workflows/       ci.yml
PROGRESS.md, DECISIONS.md   what was verified, and why things are the way they are
```

---

## Limitations and roadmap

- Rate limiting for OTP requests and reports is in-memory and per instance. Running several backend instances multiplies the effective limits, and concurrent OTP verifies on different instances can race.
- SMS is not wired. The only OTP sender is a console sender, so codes appear in logs in dev mode.
- No outlier filtering yet: a single bad report can move a median. Flags are stored (`flags_by_report`, `flags_by_user`) but not yet used when computing medians.
- Physical-phone installation and the full device checklist remain unverified. The staging APK has passed live HTTPS emulator checks for online submission, cached offline prices and automatic report sync after airplane mode; see [PROGRESS.md](PROGRESS.md). The presentation launcher has not been tried on a different developer machine.
- CI: the badge at the top shows the current state of all five jobs, including the emulator job, on GitHub's hosted runners. Flakiness is checked by rerunning CI; there is no automated flake tracking.
- Kiswahili names and the placeholder unit conversions need native-speaker and field review.

### Data to verify in the field

In the original production seed, unit conversion factors are placeholders except the `kg` unit, which is exact (`kg_per_unit = 1`). The source is `backend/src/main/resources/cql/V002__seed.cql`, which has 26 factors marked `verified = false`:

| Commodity | Unverified factors (kg per unit) |
| --- | --- |
| Maize | gorogoro 2.2, debe 18, bag_90kg 90 |
| Dry beans | gorogoro 2.0, debe 16, bag_90kg 90 |
| Tomatoes | crate 60, debe 18 |
| Onions | bag_50kg 50, debe 15, gorogoro 2.0 |
| Irish potatoes | bag_50kg 50, debe 17, gorogoro 2.2 |
| Cabbage | piece 1.5, bag_50kg 50 |
| Sukuma wiki | bunch 0.4, bag_50kg 50 |
| Bananas | bunch 15, piece 0.15 |
| Rice | gorogoro 2.0, bag_50kg 50, bag_90kg 90 |
| Carrots | crate 50, bag_50kg 50, debe 16 |

The opt-in demo extension in `backend/src/main/kotlin/ke/sokobei/demo/DemoCatalog.kt` adds the following **25 version-1 factors, all marked `verified = false`**, including its kg identity rows. Default units are shown in bold. Each new commodity accepts `standard`, `grade_a` and `grade_c`. These are demonstration grades and container weights, not field specifications.

| Demo commodity (English / Kiswahili) | Unverified factors (kg per unit) |
| --- | --- |
| Avocados / Parachichi | kg 1, **crate 20**, bag_50kg 50, piece 0.2 |
| Mangoes / Maembe | kg 1, **crate 25**, piece 0.3 |
| Green grams / Ndengu | **kg 1**, gorogoro 2, debe 16, bag_90kg 90 |
| Sweet potatoes / Viazi vitamu | kg 1, **bag_50kg 50**, debe 18 |
| Garlic / Vitunguu saumu | **kg 1**, bag_10kg 10 |
| Ginger / Tangawizi | **kg 1**, bag_25kg 25, crate 20 |
| Watermelons / Matikiti maji | kg 1, **piece 5**, crate 40 |
| Spinach / Spinachi | kg 1, **bunch 0.3**, bag_50kg 50 |

Until these are checked, per-kg prices for those units are only as good as the placeholder. Changing a factor creates a new `commodity_units` version; past reports keep the `conversion_version` they were stored with.

Kiswahili commodity names (`name_sw` in the seed: Mahindi, Maharagwe, Nyanya, Vitunguu, Viazi mviringo, Kabichi, Sukuma wiki, Ndizi, Mchele, Karoti) need review by a native speaker before release.
