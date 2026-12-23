# How sign-in and offline sync work

Two flows carry most of Soko Bei's security and reliability: phone sign-in with rotating refresh tokens, and the offline report queue on the phone. This page shows both as they are implemented. The system diagram, the database schema and the deployment are in the [README](../README.md#architecture), [security.md](security.md) and [deploy-ec2.md](deploy-ec2.md).

## Sign-in: one-time code, access token, rotating refresh token

```mermaid
sequenceDiagram
    autonumber
    participant App as Android app
    participant API as Ktor backend
    participant Mongo as MongoDB
    participant SMS as SMS provider

    App->>API: POST /v1/auth/otp/request {phone}
    API->>API: normalise Kenyan number, limit requests per phone per 15 min
    API->>Mongo: store salted SHA-256 of the 6-digit code, expires in 300 s
    API->>SMS: send code
    App->>API: POST /v1/auth/otp/verify {phone, code}
    API->>Mongo: read code hash and attempt count
    alt more than 5 attempts, expired or wrong
        API-->>App: 429 or 401
    else matches (constant-time compare)
        API->>Mongo: store SHA-256 of a new refresh token (30 days)
        API-->>App: access JWT (15 min) + refresh token
    end

    Note over App,API: later, when the access token expires
    App->>API: POST /v1/auth/refresh {refreshToken}
    API->>Mongo: consume the token's hash (single use)
    alt token already used
        API->>Mongo: revoke every refresh token of that user
        API-->>App: 401, user signs in again
    else first use and not expired
        API->>Mongo: store hash of the replacement token
        API-->>App: new access JWT + new refresh token
    end
```

Points worth knowing:

- Neither the code nor the refresh token is stored in clear. Only hashes reach MongoDB, and the code hash is salted.
- A refresh token works once. If a stolen copy is used after the real app has refreshed (or the other way round), the second use revokes every session for that account. `SessionSecurityIT` (`replaying a used refresh token revokes every session of that user`) tests this.
- All `/v1/auth/*` routes share a rate limit (60 requests a minute), on top of the per-phone limit on code requests.
- In development builds, codes are only sent to the phone numbers listed in `DEV_OTP_PHONES`, and the backend refuses to start with a broad prefix there. See [security.md](security.md).

## Offline reports: queue on the phone, idempotent upload

```mermaid
sequenceDiagram
    autonumber
    participant User
    participant UI as Report form
    participant Room as Room (pending_reports)
    participant WM as WorkManager
    participant Sync as ReportSyncer
    participant API as Ktor backend

    User->>UI: submit a price
    UI->>Room: insert PENDING with a new report_id and reported_at
    UI->>WM: enqueue one-off sync (needs network)
    Note over WM: also runs on app start, login, network return,<br/>and every 6 hours as a safety net
    WM->>Sync: doWork()
    Sync->>Room: expire reports older than the server accepts
    loop each PENDING report
        Sync->>API: POST /v1/reports (same report_id every attempt)
        alt 200 or 201
            Sync->>Room: mark SYNCED
        else offline, 5xx, 408 or 429
            Sync->>Room: record the attempt
            Sync-->>WM: retry (exponential backoff from 30 s)
        else 401 after the client's refresh attempt
            Sync-->>WM: stop until the user signs in again
        else 403 consent required
            Sync->>API: POST /v1/me/consent (only if the user agreed on the welcome screen)
        else 409 or other 4xx
            Sync->>Room: mark REJECTED with the server's reason
        end
    end
```

Why it is safe to retry: the phone sends the same `report_id` and `reported_at_ms` on every attempt. If a response is lost after the server stored the report, the next attempt gets a 200 for the same payload rather than a duplicate. The same ID with a different payload gets a 409 and is never retried. The one-off work uses `APPEND_OR_REPLACE`, so a report submitted while a sync is running is picked up by the next run instead of being dropped.

These paths are covered by the Android tests listed in the README (`SyncWorker` and Room DAO tests on Robolectric and on an emulator in CI) and by the backend integration tests in `ReportsIT` (`retrying the same report returns 200 and exactly one source row`, `same report id with a different payload is a 409`).
