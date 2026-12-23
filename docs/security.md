# Security design

Soko Bei collects price reports from people identified only by a Kenyan mobile number. The assets worth protecting are the accounts (phone numbers), the sessions that act for them, and the integrity of the price data. This page describes the controls in the code and what they do not cover yet.

## Trust boundaries

```mermaid
flowchart LR
    subgraph Phone["Android app (untrusted device)"]
        UI[Compose UI] --> TS[(DataStore: tokens)]
        UI --> Q[(Room: pending reports)]
    end
    Phone -- "HTTPS: OTP, JWT, refresh token" --> API
    subgraph Server["Backend host"]
        API[Ktor API] --> M[(MongoDB: users, OTP hashes, refresh token hashes)]
        API --> C[(Cassandra: markets, reports)]
    end
    Scraper[Metrics scraper] -- "Bearer METRICS_TOKEN" --> API
    Admin[Operator] -- "X-Admin-Token" --> API
```

Everything from the phone is untrusted input. The databases are reachable only from the backend (compose binds them to `127.0.0.1`).

## Login and sessions

```mermaid
sequenceDiagram
    participant App
    participant API
    participant Mongo
    App->>API: POST /v1/auth/otp/request {phone}
    API->>Mongo: store HMAC(salt, phone:code), TTL 5 min, 0 attempts
    API-->>App: 200 (code sent by SMS)
    App->>API: POST /v1/auth/otp/verify {phone, code}
    API->>Mongo: check attempts < 5, compare in constant time, delete code
    API->>Mongo: store SHA-256(refresh token), 30 days
    API-->>App: access JWT (15 min) + refresh token
    App->>API: POST /v1/auth/refresh {refresh token}
    API->>Mongo: atomically mark the token used
    alt token was unused
        API->>Mongo: store SHA-256(new refresh token)
        API-->>App: new access JWT + new refresh token
    else token was already used (a copy is being replayed)
        API->>Mongo: delete every refresh token of that user
        API-->>App: 401
    end
```

| Control | Where | Test |
|---|---|---|
| OTP codes are random, HMAC-hashed with a per-code salt, expire after 5 minutes and lock after 5 wrong attempts | `AuthService` | `AuthIT` |
| OTP requests limited to 3 per phone per 15 minutes | `AuthService`, `SlidingWindowLimiter` | `AuthIT` |
| Refresh tokens are 256-bit random values stored only as SHA-256 hashes | `AuthService`, `RefreshTokenRepository` | `AuthIT` |
| Refresh tokens rotate on every use; replaying a used token revokes every session of the account | `AuthService.refresh`, `RefreshTokenRepository.consume` | `SessionSecurityIT` |
| Weak or default secrets refused at startup outside dev mode | `AppConfig.requireSafeForProduction` | `StartupGuardTest` |
| Phone numbers masked in logs | `Phone.mask` | `AccountIT` |

## Dev mode

`DEV_MODE=true` accepts the fixed code `000000` so demos and tests work without SMS. The public demo server runs in dev mode, so the fixed code is limited to an allow-list of synthetic numbers (`DEV_OTP_PHONES`, default `+2547000020` and `+25470090010`). Any other number, including a real one, still needs the code that was sent.

At startup in dev mode the backend refuses:

- an allow-list entry that is not `+254` followed by at least 5 digits (so no entry covers more than 100,000 numbers);
- any SMS provider other than `console`, because a real SMS provider means real users.

Tests that log in arbitrary numbers set a broad allow-list explicitly in `TestHarness`; `SessionSecurityIT` checks the real default.

## Operational endpoints

- `GET /health` returns overall status, the dev-mode flag (the demo tooling checks it before writing) and up/down per database. It no longer reports the Cassandra version.
- `GET /metrics` returns 404 unless `METRICS_TOKEN` is set, and then needs `Authorization: Bearer <token>`, compared in constant time.

## Container

The backend image runs as UID 10001. Compose runs it with a read-only root filesystem, a tmpfs at `/tmp`, all Linux capabilities dropped and `no-new-privileges`.

## Android token storage

Tokens are kept in a Preferences DataStore file (`tokens`) in the app's private storage, which other apps cannot read on a non-rooted device. `android:allowBackup="false"` keeps them out of cloud and adb backups. The app now saves the rotated refresh token after each refresh.

Not done yet: the file is not encrypted at rest, so a rooted device or a forensic image of an unlocked phone exposes the refresh token. Rotation with reuse detection limits what a copied token is worth: the first time either the copy or the original is used after the other, every session of that account ends. The recommended next step is to encrypt the DataStore values with a key held in the Android Keystore (for example Tink's AEAD with an Android Keystore master key).

## Known gaps

- Access JWTs stay valid for up to 15 minutes after logout or revocation.
- No SMS provider is implemented; production needs one (`SmsSenders`).
- Rate limits are per process, not shared between backend instances.
