# un-reminder-worker

Cloudflare Worker proxy for Un-Reminder. Generates varied notification text via Requesty.ai (OpenAI-compatible).

## Development

```bash
npm install
npm run dev
```

## Type-check

```bash
npm run typecheck
```

## Tests

```bash
npm test
```

## Deploy

```bash
npm run deploy
```

## Setup

### 1. Create KV namespaces

```bash
wrangler kv namespace create UR_SPEND    # spend counters
wrangler kv namespace create UR_TOKENS   # per-user auth tokens
wrangler kv namespace create UR_HISTORY  # uploaded trigger history
```

Copy each returned `id` into `wrangler.toml` under the matching `[[kv_namespaces]]` block.
`UR_HISTORY` has no `id` there yet: `wrangler deploy` creates a namespace bound without one, so pin
the id it reports after the first deploy.

### 2. Set secrets

```bash
wrangler secret put UR_REQUESTY_KEY                 # Requesty.ai API key
wrangler secret put UR_PLAY_INTEGRITY_SA_KEY < key.json   # service-account key, see "Play Integrity" below
```

### 3. Tokens

Every user of the app holds their own token. The Worker mints one for a Play-verified install
through `POST /v1/register` (below), labelling its record `self:<deviceLabel>`; until the app calls
that route itself, a user gets a token by having one minted here and pasting it into the app's Cloud
AI settings. Debug builds and installs Play does not recognise can never register, so they keep the
mint-and-paste path with `--integrity-exempt`. The Worker stores only a salted SHA-256 hash of a
token, so a minted one is printed exactly once; keep it or mint another.

```bash
npm run tokens -- list                  # every token, minted or self-registered; never the secret
npm run tokens -- mint --label <name>   # prints ur1_<id>_<secret> once and stores its hash
npm run tokens -- mint --label <name> --integrity-exempt   # same, but skips the Play Integrity gate; expires in 90 days
npm run tokens -- mint --label <name> --integrity-exempt --days 30   # an exempt token that expires sooner or later
npm run tokens -- mint --label <name> --daily-cap-cents 50 --monthly-cap-cents 500   # own spend caps
npm run tokens -- revoke <id>           # the token answers 401 from the next request; its record is deleted 30 days later
npm run tokens -- revoke <id> --purge   # delete the record now, e.g. on a user's deletion request
npm run tokens -- enable <id>           # undo a revoke within those 30 days
npm run tokens -- caps <id> --daily-cap-cents 50   # replace the token's cap overrides; omitted ⇒ default
npm run tokens -- backfill-expiry       # give exempt tokens minted before they expired an expiry
npm run tokens -- backfill-retention    # schedule the deletion of records revoked or expired before they were deleted
npx wrangler kv key list --binding UR_SPEND --remote --prefix user:<id>:   # one token's spend counters
npx wrangler kv key list --binding UR_HISTORY --remote --prefix <id>:   # the keys of a token's uploaded history
npx wrangler kv bulk delete --binding UR_HISTORY --remote keys.json   # erase them: a JSON array of the listed names
```

`disable` is an alias of `revoke`. A token record is kept while its token is enabled and unexpired.
Once it is revoked, or expires, KV deletes it 30 days later through the key's expiration, which
every `npm run tokens` write sets; an exempt token's record therefore goes 30 days after its
`expiresAt`, and `enable` within those 30 days keeps it again. Editing a revoked record never extends
its 30 days. Records revoked or expired before deletion existed carry no expiration until
`backfill-retention` gives them one: 30 days after their expiry, or from the run for a revoked
one; run it once against production after deploying. The privacy policy (`docs/privacy.html`)
promises users that their record is deleted at once when they ask, by the token id the app shows
them; `revoke <id> --purge` honours that.

`<id>` is the 16-hex-character middle part of the token; the app shows the stored token's
`ur1_<id>` prefix so a user can tell you which one to revoke without revealing the secret.

`--integrity-exempt` is for debug builds and sideloaded APKs, which Play never recognises
(see "Play Integrity" below). The flag is fixed at mint time; to change it, mint a new token.
Because such a token skips that gate, it expires: 90 days after minting, or after `--days <n>`,
from when on it answers 401 like a disabled one; mint a new one to keep a debug build working.
Self-registered tokens and tokens minted without the flag do not expire. Exempt tokens minted
before expiry existed carry none until `backfill-expiry` gives them one, 90 days after their
creation but no sooner than 30 days from the run; run it once against production after deploying.
A record whose `expiresAt` is not an ISO timestamp is malformed and answers 401 until fixed.

Each token spends against its own daily and monthly counters, capped by `UR_USER_DAILY_CAP_CENTS` /
`UR_USER_MONTHLY_CAP_CENTS` unless the record carries its own `--daily-cap-cents` /
`--monthly-cap-cents`. Unlike the exemption, caps can be changed later: `caps <id>` replaces the
token's overrides with exactly the flags given, so `caps <id>` alone puts it back on the defaults.
A record whose cap is not a positive integer is malformed and answers 401 until fixed.

### 4. Play Integrity

Every request to a generation route must also carry `X-Play-Integrity-Token`, a Play Integrity
*standard* token bound to the SHA-256 of the request body, unless the bearer token is
integrity-exempt. The Worker decodes the token on Google's servers, so it needs a service
account with access to the Play Integrity API of the Cloud project linked to the app.

Owner steps, in order:

1. Play Console → the app → *Test and release* → *App integrity* → *Play Integrity API* →
   *Link a Cloud project*. Pick the Cloud project that already holds the Play-publishing service
   account so there is only one project to look after.
2. In that Cloud project confirm the *Google Play Integrity API* is enabled (linking normally
   enables it).
3. Create a **new** service account with no roles (e.g. `un-reminder-worker`), create a JSON
   key for it, and store it as the Worker secret:

   ```bash
   npx wrangler secret put UR_PLAY_INTEGRITY_SA_KEY < key.json
   rm key.json
   ```

   Do not reuse the publishing account's key: a leaked Worker secret must not be able to publish
   to Play. If the first decode answers `403 PERMISSION_DENIED`, grant the account
   `roles/serviceusage.serviceUsageConsumer` on the project.
4. Copy the Cloud project **number** (not the id) into the `PLAY_CLOUD_PROJECT_NUMBER` GitHub
   secret so release builds bake it into `BuildConfig`.
5. Mint an exempt token for your own debug builds: `npm run tokens -- mint --label alex-dev --integrity-exempt`.

The gate is already enforced, so do these before the first Release run: without step 3 every
non-exempt request answers `503` (`/v1/status` reports `"integrity": "unconfigured"`), and without
step 4 the Release workflow fails before building.

**What is enforced.** On the generation routes the gate runs after the bearer token is verified
and before the spend gate, so an unauthenticated generation request never costs a decode and a
rejected build never reads spend. `POST /v1/register` is the exception: it has no bearer token, so
any request carrying the header costs a decode, and `REGISTER_LIMITER` bounds that to two a minute
per network (see "Rate limiting").

| Verdict | Outcome |
|---------|---------|
| Header missing on a non-exempt token | `403 { "reason": "missing" }` — no Google call |
| Google cannot decode the token (400) | `403 { "reason": "invalid" }` |
| `requestDetails.requestHash` ≠ SHA-256 of the body received | `403 { "reason": "hash-mismatch" }` |
| `requestDetails.timestampMillis` more than 10 minutes ago, or more than a minute ahead of now | `403 { "reason": "stale" }` |
| `appIntegrity.appRecognitionVerdict` ≠ `PLAY_RECOGNIZED` | `403 { "reason": "unrecognized-app" }` |
| `accountDetails.appLicensingVerdict` ≠ `LICENSED` | `403 { "reason": "unlicensed" }` |
| `deviceIntegrity.deviceRecognitionVerdict` — anything, including empty | **Logged only**, never blocks |
| `UR_PLAY_INTEGRITY_SA_KEY` unset, or Google refuses the service account | `503 { "error": "Service misconfigured" }` |
| Google answers 429 or 5xx, or is unreachable | `503 { "error": "Integrity check unavailable" }` |

Every `403` body is `{ "error": "Play Integrity check failed", "reason": <reason> }`; `401`
stays "who are you" (bearer token), `403` is "you, but not from a Play build".

Device integrity is deliberately not a gate: blocking on it would lock out friends on custom
ROMs or unlocked bootloaders and buys nothing at this scale. The verdict is logged and set as
the `device_integrity` Sentry tag so a pattern can still be seen. Successful requests and
registrations carry no token id or label in logs or Sentry; only rejection and failure lines name
the token id, so an abusing token can still be disabled.

**Degrade mode.** The Worker is the sole enforcer and fails closed. When Google cannot be asked
it answers `503` after exactly one decode attempt (Google clears the verdicts of a token
decoded twice, so retrying the same token could only fail); the app already treats `5xx` as
"try again later", pools are pre-generated, and both the daily quotas (10 000 token requests
and 10 000 decodes per Cloud project) and outages end on their own, so nothing is permanent.
Failing open here was rejected: the decode runs for any presented token string, so a stolen
bearer token could exhaust the decode quota with garbage and then walk through.

On the device, the app always sends the request and attaches the token when it can get one.
An install that cannot obtain a token — no Play Services, an outdated Play Store, a build with
no `PLAY_CLOUD_PROJECT_NUMBER`, the sideload APK from `release.yml`, a debug build — sends no
header and gets `403 missing`; the app retries only when the local failure was transient. Such
an install cannot generate without an integrity-exempt token, and that is the gate working as
intended.

### 5. Environment variables

Configured in `wrangler.toml` under `[vars]`:

| Variable | Default | Description |
|----------|---------|-------------|
| `UR_MODEL` | `vertex/gemini-3.8-flash` | Model to use via Requesty |
| `UR_DAILY_CAP_CENTS` | `50` | Max daily spend in cents across every token — the backstop on the bill |
| `UR_MONTHLY_CAP_CENTS` | `500` | Max monthly spend in cents across every token |
| `UR_USER_DAILY_CAP_CENTS` | `20` | Max daily spend in cents per token, unless its record overrides it (`npm run tokens -- caps`) |
| `UR_USER_MONTHLY_CAP_CENTS` | `200` | Max monthly spend in cents per token, unless its record overrides it |
| `UR_MAX_REGISTRATIONS_PER_DAY` | `20` | Max tokens `POST /v1/register` mints per UTC day across every install; a value that is not a number makes the route answer 503 |
| `UR_GENERATION_VERSION` | `3` | Integer ≥ 1 identifying the current model + prompt; echoed on `/v1/health` and `/v1/generate/batch` |

**Rolling out a new model or prompt:** bump `UR_GENERATION_VERSION` in the same deploy that changes
`UR_MODEL` or `buildPrompt`. Every device checks the version daily and regenerates each active habit's
pool that was generated under another version, paced about one habit per minute, keeping the old pool
live until the new batch lands. A value that is missing, non-integer or below 1 makes both routes
answer 503 (the app reserves `0` for rows generated before versions existed).

**Generation version history** — add a row with every bump so a copy regression can be traced to the
model or prompt that produced it. Pricing constants in `src/lib/requesty.ts` follow `UR_MODEL`.

| Version | Model | Prompt | Date | Change |
|---------|-------|--------|------|--------|
| `1` | `google/gemini-3-flash-preview` | `buildPrompt` as of #391 (shapes #373, mode tags #374) | 2026-04 | Initial model, never revisited since the first Worker deploy |
| `2` | `google/gemini-3.6-flash`, `reasoning_effort: low` | Unchanged from `1` | 2026-09 | #376 model upgrade; thinking bounded and reserved inside `max_tokens` |
| `3` | `vertex/gemini-3.8-flash`, `reasoning_effort: low` | Unchanged from `2` | 2026-09 | #434 model switch; roughly half the per-token price of 3.6-flash |

### 6. Rate limiting

The `REQUEST_LIMITER` binding in `wrangler.toml` allows 60 requests a minute per bucket. Every
route but `/v1/health` is limited by the caller's network — its IPv4 address, or its IPv6 `/64` —
before the bearer token is checked; the generation, status and history routes (`/v1/status`, `/v1/history`, `/mcp`) are
limited again by the verified token,
so one token cannot outrun the limit by spreading across addresses. Either answers
`429 { "error": "Rate limit exceeded" }`. A request without the `CF-Connecting-IP` header
Cloudflare's edge sets answers `400 { "error": "Missing client address" }`. `POST /v1/register` is
limited again by the `REGISTER_LIMITER` binding, 2 requests a minute per network, because each
attempt can spend one of the Cloud project's 10 000 daily decodes; a network past it gets the same
`429 { "error": "Rate limit exceeded" }`. Zone-level rules in the Cloudflare dashboard can tighten
this further.

## API

### `GET /v1/health`

Public, no bearer token. Returns `{ "status": "ok", "generationVersion": <n> }` — the deployed
generation version and nothing else.

### `GET /v1/status`

Requires a bearer token; runs no integrity check and no spend gate, so it still answers once a cap
is reached. Returns the service-wide daily and monthly spend and caps in USD (`spendUsedToday`,
`spendUsedMonth`, `capDaily`, `capMonthly`; no per-token figures), and `integrity`: `"configured"`
or `"unconfigured"` depending on whether `UR_PLAY_INTEGRITY_SA_KEY` is set (never its content).

### `POST /v1/register`

Mints a per-user token for a Play-verified install, so the app can obtain its own instead of
having one minted and pasted in. Needs no bearer token — it is how bearer tokens are obtained —
but requires `X-Play-Integrity-Token` bound to the SHA-256 of the request body, checked exactly as
on the generation routes (the verdict table under "Play Integrity" above, including the fail-closed
`503`s). There is no exemption: debug builds and sideloaded APKs keep using `npm run tokens -- mint`.

**Request body:**

```json
{ "deviceLabel": "Pixel 8" }
```

`deviceLabel` is a short, user-visible name for the install, e.g. the device model. Control
characters are dropped, whitespace collapsed and the result cut to 40 characters; one that is
missing, not a string or empty after that answers `400`.

**Response:**

```json
{ "token": "ur1_<id>_<secret>", "id": "<id>" }
```

The token is returned this once. Its record is labelled `self:<deviceLabel>`, sits on the default
spend caps, is not integrity-exempt and is revoked like any other (`npm run tokens -- revoke <id>`).

Abuse bounds: the route sits behind `REQUEST_LIMITER` and the tighter `REGISTER_LIMITER` (two
attempts a minute per network), and at most `UR_MAX_REGISTRATIONS_PER_DAY`
tokens are minted per UTC day across every install, counted in `UR_SPEND` under
`registrations:day:<date>`. Past that it answers `429 { "error": "Daily registration limit reached" }`
before any decode — distinct from the limiter's `429 { "error": "Rate limit exceeded" }`. The
literals the app matches on are pinned in `test/fixtures/register-wire.txt`. If the counter cannot be
read or written, or the token cannot be stored, it answers `503` and mints nothing. The count is
written before the token is minted, so a failed count can no longer leave a token issued outside the
ceiling; a token that then fails to store still spends its slot for the day. The count is still a
soft ceiling: its read-modify-write is not atomic, so concurrent registrations can undercount
(`src/lib/registrations.ts`). Every registration
and every body, verdict or ceiling rejection is reported to Sentry (`component: register`) with its
reason; the token never is.

**Accepted risk: one install, several identities.** Registration is not bound to a device or an
install, so the per-user spend caps do not stop a single Play-verified install from registering
again and again, each new token starting on fresh per-user counters. This is accepted (#506):
binding registration to device identity would lock out custom ROMs and rooted devices, which
requirement 020 chose not to do. The worst case is bounded by the registration limits above (two
attempts a minute per network, `UR_MAX_REGISTRATIONS_PER_DAY` tokens a day across every install)
and, for spend, by the service-wide `UR_DAILY_CAP_CENTS` / `UR_MONTHLY_CAP_CENTS` ceilings, which
every token's spend counts against however many identities it is spread over.

**Accepted risk: one network can use up the day.** The daily ceiling is service-wide and
`REGISTER_LIMITER` only bounds a network per minute, so one caller retrying steadily can claim the
whole day's `UR_MAX_REGISTRATIONS_PER_DAY` and lock every other install out until midnight UTC. This
is accepted (#507): a per-caller daily bound would mean storing a caller identifier, which the
service's storage clause rules out.

An integrity token spent here cannot be replayed elsewhere: it is bound to this body's hash, and
Google clears the verdicts of a token decoded twice.

### `POST /v1/history`

Stores the trigger history the app uploads. Requires `Authorization: Bearer <token>`; takes no
Play Integrity token and spends nothing, so it has neither the integrity check nor the spend gate.

**Request body:**

```json
{
  "triggers": [{ "id": 42, "habit": "stretch", "scheduledAt": "2026-12-07T08:59:00Z", "firedAt": "2026-12-07T09:00:00+00:00", "outcome": "COMPLETED" }],
  "habits": [{ "name": "stretch", "dedicationLevel": 2, "active": true }],
  "windows": [{ "name": "Mornings", "start": "07:00", "end": "10:00" }]
}
```

All three arrays are required, possibly empty. Each trigger needs an integer `id` and a parseable
`scheduledAt`; `firedAt` and `habit`, when present, must be a parseable time and a string. Anything
else answers `400 { "error": "Invalid history" }` and stores nothing. Otherwise every field is
stored as sent and the route answers `{ "stored": <number of triggers> }`.

Triggers are upserted by `id` per token, so re-sending a row replaces it rather than duplicating
it, even when its timestamps now carry another zone offset. Habits and windows are a snapshot: each
upload replaces the previous one. Storage is `UR_HISTORY` (`src/lib/history.ts`), one key per token
and UTC month, read and rewritten on each upload, which KV bounds: two uploads for the same token
and month at once can lose one's rows, a second write to the same key within a second can fail
(`500`; the upsert makes a retry safe), and a read at another edge location can lag a write by up
to a minute.

### `POST /mcp`

An MCP server over streamable HTTP that lets a Claude session read the history uploaded under its
token. It is stateless: every POST carries one JSON-RPC message and gets one JSON response, no
`Mcp-Session-Id` is issued, and `GET`/`DELETE /mcp` answer `405`. It requires
`Authorization: Bearer <token>` and reads only that token's history. Attach it from claude.ai as a
custom connector at `https://<worker host>/mcp` with the request header
`Authorization: Bearer <token>`, or through the API's MCP connector with the token as
`authorization_token`. Claude's requests share one network's `REQUEST_LIMITER` bucket across every
user's connector.

It serves one tool, `read_trigger_history`, with arguments `from` and `to` (days, `YYYY-MM-DD`,
inclusive) and an optional `habit`. It returns `{ triggers, habits, windows }`, as
`structuredContent` and as JSON text: the triggers whose day of firing — of scheduling, if it never
fired — as written in the uploaded timestamp falls in the range, oldest first, and the habits and
windows of the latest upload. Malformed or reversed dates answer a tool error (`isError: true`).

### `POST /v1/generate/batch`

Generates notification text variants. Requires `Authorization: Bearer <token>` and, unless the
token is integrity-exempt, `X-Play-Integrity-Token` (see "Play Integrity" above).

Answers `402` once a spend cap is reached, with `{ "error", "capType", "capScope" }`: `capType` is
`daily` or `monthly`; `capScope` is `user` when the caller's own counter ran out and `global` when
the service-wide one did. A caller over both hears `user`. The literals are pinned in
`test/fixtures/spend-wire.txt`. `/v1/habit-fields` answers the same way.

**Request body:**

```json
{
  "habitTitle": "Morning stretch",
  "habitTags": ["fitness", "morning"],
  "locationName": "Home",
  "timeOfDay": "morning",
  "supportedModes": ["WALKING", "SITTING"],
  "n": 3
}
```

`supportedModes` lists the activity modes (`WALKING`, `SITTING`, `TRANSPORT`) the habit is done in; omit it, or send an empty array, for a habit done in any of them.

**Response:**

```json
{
  "variants": [
    { "text": "Got 5 minutes for a full-body stretch?", "shape": "QUESTION", "modes": [] },
    { "text": "Hold a downward dog for 60 seconds", "shape": "TIMEBOXED", "modes": ["SITTING"], "actionUrl": "https://www.youtube.com/results?search_query=downward+dog+yoga+form" },
    { "text": "Roll your shoulders 10 times as you walk", "shape": "STATEMENT", "modes": ["WALKING"] }
  ],
  "generationVersion": 2
}
```

`generationVersion` is the version these variants were generated under; the app stamps each stored
row with it and regenerates a habit's pool once the deployed version moves on.

Each variant has a `text` field, a `shape` field, a `modes` field and an optional `actionUrl` field. `shape` is one of `QUESTION`, `STATEMENT`, `CHALLENGE`, `OBSERVATION`, `TERSE`, `TIMEBOXED`; the prompt asks for an even spread across all six so the app can rotate shapes between consecutive notifications. `modes` lists the supported modes the text was written for, or is empty for a mode-neutral message; the prompt asks for at least half of the batch to be neutral and the rest spread across the supported modes, and a variant tagged with a mode outside `supportedModes` is dropped from the batch. When `actionUrl` is present, the Android client renders a "Watch" action button on the notification that opens the URL.
