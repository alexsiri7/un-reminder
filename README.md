# The Un-Reminder

A native Android app that replaces fixed-time reminders with **stochastic, context-aware, AI-generated habit prompts** — designed to defeat notification blindness.

Notifications generated via the developer's shared cloud proxy (Cloudflare Worker + Requesty.ai). No third-party account required. Optional in-app feedback submits annotated screenshots to GitHub (user-initiated only).

---

## 1. Core Objectives

1. **Decouple time from habit** — move away from "Do X at 7:00 PM."
2. **Defeat habituation** — every notification looks and reads differently, so the brain doesn't filter them out. Notifications rotate through 20 emoji keyed on the trigger ID, prefixed to the habit name on the line beneath the title, so each prompt has a distinct visual signature.
3. **Align with energy & context** — only prompt habits the user can actually do in their current location/state.
4. **Zero-friction adoption** — install once, add a few habits, done. No companion setup, no OS-level automation configuration.

---

## 2. Target User (v0.1)

Solo user (the author). Single-device, single-user. Personal productivity / wellbeing tool.

**Explicit non-goals for MVP:**
- No multi-user, no sign-in, no social features.
- No calendar integration.
- No cross-device sync. (If/when added, it becomes a v0.2+ migration.)
- No dashboards, analytics, or streaks. Success is measured manually by the user.

---

## 3. Platform & Stack

| Layer | Choice | Rationale |
|---|---|---|
| Platform | **Android native** (min SDK 31, target 34+) | Background geofencing, reliable notifications, Cloudflare Worker integration. |
| Language | **Kotlin** | |
| UI | **Jetpack Compose** + Material 3 | |
| Local storage | **Room** (SQLite) + **DataStore Preferences** | Room for structured data (habits, triggers, locations). DataStore for simple key/value app preferences (e.g. onboarding state). |
| Scheduling | **WorkManager** (random-interval one-shot workers) | Stochastic trigger firing inside windows. |
| Geofencing | **Android `GeofencingClient`** (Google Play Services Location API) | Background location; requires `ACCESS_BACKGROUND_LOCATION`. |
| Map UI | **osmdroid** | OpenStreetMap-based map picker for location selection; tiles cached automatically on-device. |
| Notifications | **NotificationManager** (Android 13+ runtime permission) | Native. |
| Widget | **Jetpack Glance** (`glance-appwidget`) | Home-screen widget showing one doable habit with a "did it" action; tapping the card opens that variant's view; refreshed on eligibility events plus a 30-minute tick. |
| Crash reporting | **Sentry** (`sentry-android`) | On-device-only gating via blank DSN; no PII, habit text, personal context or location coordinates sent, but breadcrumbs carry the detected activity label and internal habit/location IDs — see `docs/privacy.html`. |
| LLM | **Gemini Flash** via **Requesty.ai** proxy, deployed as a Cloudflare Worker (`worker/`). Variations pre-generated and stored in Room DB. | Shared, developer-operated proxy — habit title, chosen activities and personal context are forwarded to Requesty.ai and Gemini; see `docs/privacy.html`. Low-latency notification delivery from pre-filled pool. |
| Network | **OkHttp** | HTTP client for worker API calls and GitHub feedback API. |
| Error reporting | **Sentry Android SDK** (`sentry-android 7.14.0`) | Automatic exception capture for LLM subsystem errors in release builds; opt-in via `SENTRY_DSN` build-config field. No PII, no performance tracing. |
| DI | Hilt | |
| Testing | JUnit + Compose UI tests | |
| CF Worker | **Hono** on **Cloudflare Workers** | Remote LLM generation via Requesty.ai. Handles auth, spend cap, and parallel Gemini Flash fan-out. Deployed via Wrangler. |

**Target device for MVP:** Any Android device with min SDK 31. The cloud worker URL is configured at build time; a Play install registers itself with the Worker (`POST /v1/register`, verified by Play Integrity) for its own token, and pasting a token under Cloud AI settings → advanced is the path for sideloaded and debug builds.

### Screenshot tests

Paparazzi goldens live in `app/src/test/snapshots/images/` and are **CI-authoritative**: never record or commit them locally. A local render differs from CI's by a whole-frame anti-aliasing shift (~4.5% on the tablet configs), so a local `verifyPaparazziRelease` reports tablet diffs of that size even when nothing changed. Two GitHub workflows write goldens:

- `ci.yml` — the unit-test step runs `./gradlew test :app:verifyPaparazziRelease`, so a golden diff fails it. On a pull request that failure then runs `recordPaparazziRelease`, commits the new PNGs to the PR branch as `chore: update Paparazzi snapshots`, and fails once more so the image diff is reviewed before a re-run. That message deliberately carries no CI-skip marker: a squash merge concatenates the PR's commit subjects into `main`'s commit message, where a marker would suppress CI and Release for the merge (#351). The push does not re-trigger CI anyway, because it is made with the default `GITHUB_TOKEN`.
- `Generate Store Screenshots` (manual `workflow_dispatch`) — records on a runner, copies the renders into `store-listing/screenshots/`, and opens a PR with both.

Snapshotted composables take every time, date and locale input as a parameter (`today`, `checkedAt`) and the screenshot test classes pin `Locale.US` (as both the default and the device-configuration locale) and UTC, so a golden does not depend on the day or machine it was rendered on.

### Sentry telemetry contract

Sentry's "new issue" alert opens a GitHub issue for every distinct event it sees, so what an event *is* decides whether a human gets paged:

- **Genuine faults** use `captureMessage` or `captureException` at **WARNING or ERROR**. These open issues, and every one of them should be worth reading.
- **Everything informational** uses `Sentry.addBreadcrumb`. A breadcrumb opens nothing on its own; it rides along with the next captured fault, which is where the history is actually useful.

| Event | Shape |
|---|---|
| Geofence error (`GeofenceBroadcastReceiver`) | `captureMessage`, ERROR |
| Geofence registration failed | `captureMessage`, WARNING |
| Geofence removal failed | `captureMessage`, WARNING |
| Registration summary **carrying failures** | `captureMessage`, WARNING |
| Registration summary, clean | breadcrumb |
| Geofence transition | breadcrumb |
| Geofence radius raised to minimum | breadcrumb |
| Location reconciliation rejected by Play Services (`ApiException` `API_NOT_CONNECTED`) | breadcrumb |
| Variation pool empty | breadcrumb |
| Play Integrity token request failed by Play's integrity service dying (`RemoteException`) | log only; retryable `Unavailable` |
| Refill retry after a server error, I/O or parse failure, within `SUSTAINED_FAILURE` of the first | breadcrumb |
| The same refill failures once they have lasted `SUSTAINED_FAILURE` without a refill succeeding or giving up (a sustained outage) | `captureException` |
| `refreshRegistration` / worker exceptions, and reconciler exceptions other than the row above | `captureException` |

The failing registration summary is the one summary that stays an issue: `reportRegistrationFailure` has already captured an event per failing location by the time the summary is built, so a breadcrumb would arrive too late to carry the permission and location-settings state those events exist to explain.

`API_NOT_CONNECTED` is Play Services declining to serve `LocationServices.API` on that device at all (missing, disabled, updating, or not authentic — #407); the Settings health row shows the decoded label, and no change in this repository can act on it, so it does not open an issue.

A `RemoteException` from a Play Integrity request is Play failing every pending request because its own integrity service process died ("ExpressIntegrityService : Binder has died.", #496); the next request binds afresh, so it is a retryable `Unavailable` and opens nothing.

`RefillWorker` retries a 5xx, I/O or parse failure under exponential backoff. One that clears within a few minutes is a blip and opens nothing; one that outlasts `SUSTAINED_FAILURE` without a refill succeeding or giving up is the outage #222 wanted visible, and is captured with a `failing_for_s` extra (#493). The streak start is kept in `GenerationFailureRepository`, not taken from the WorkRequest's run attempt count, because every refill enqueue replaces the pending request and restarts that count.

Two standing rules:

- **Never interpolate an id into a `captureMessage` message.** Sentry fingerprints on the message, so `"pool empty for habit $id"` opens one issue per habit (#366). Ids go in breadcrumb data or scope extras.
- **Never send raw coordinates** in any Sentry payload (#324). `GeofenceManagerTest.no geofence telemetry carries coordinates` asserts this across both messages and breadcrumbs.

Narrowing the Sentry alert rule itself to `level:warning+` is a human step in the Sentry org, outside this repository (#366).

### Cloudflare Worker (`worker/`)

Runs as a Cloudflare Worker (Hono framework). Exposes these routes:

| Route | Auth | Description |
|---|---|---|
| `GET /v1/health` | Public | Returns `{ status, generationVersion }` |
| `GET /v1/status` | `Authorization: Bearer <token>` | Returns `{ spendUsedToday, spendUsedMonth, capDaily, capMonthly, integrity }` (service-wide) |
| `POST /v1/generate/batch` | `Authorization: Bearer <token>` + `X-Play-Integrity-Token` (unless the token is integrity-exempt) | Accepts `{ habitTitle, habitTags, locationName, timeOfDay, supportedModes?, n }`, returns `{ variants: Array<{ text: string, shape: string, modes: string[], actionUrl?: string }>, generationVersion }` via Requesty |
| `POST /v1/habit-fields` | `Authorization: Bearer <token>` + `X-Play-Integrity-Token` (unless the token is integrity-exempt) | Accepts `{ title }`, returns `{ descriptionLadder: string[] }` (6 elements, one per dedication level) via Requesty |
| `POST /v1/history` | `Authorization: Bearer <token>` | Accepts `{ triggers, habits, windows }`, upserts the triggers by id under the token and keeps the latest habits and windows |
| `POST /mcp` | `Authorization: Bearer <token>` | Stateless MCP server with one tool, `read_trigger_history` (`from`, `to`, optional `habit`), reading back only that token's history |

**Local dev:**
```sh
cd worker
wrangler dev
```

**Deploy:**
```sh
wrangler secret put UR_REQUESTY_KEY
wrangler kv namespace create UR_SPEND   # copy the returned ID into worker/wrangler.toml
wrangler kv namespace create UR_TOKENS  # likewise
wrangler kv namespace create UR_HISTORY # likewise
wrangler deploy
npm run tokens -- mint --label <name>   # a token to paste into the app; worker/README.md also covers self-registration
```

### Build Configuration / GitHub Secrets

The following repository secrets are required for CI release builds and Worker deploy:

| Secret | Purpose | Format |
|---|---|---|
| `KEYSTORE_*` / `KEY_*` | APK signing | See Android release signing docs |
| `GITHUB_FEEDBACK_TOKEN` | In-app feedback submission | GitHub PAT with `issues:write` scope |
| `SENTRY_DSN` | Automated crash reporting (optional — blank value disables Sentry) | Sentry DSN URL, e.g. `https://key@org.ingest.sentry.io/projectid` |
| `WORKER_URL` | URL of the cloud AI variant generation worker (optional — blank disables cloud AI) | Full URL, e.g. `https://un-reminder-worker.yourname.workers.dev` |
| `PLAY_CLOUD_PROJECT_NUMBER` | Cloud project linked to the app's Play Integrity API (required for Release — `release.yml` fails before building when it is blank; other builds without it never request integrity tokens, so only integrity-exempt Worker tokens work) | The numeric project *number*, not the id; see `worker/README.md` "Play Integrity" |
| `CLOUDFLARE_API_TOKEN` | Used by `.github/workflows/deploy-worker.yml` to deploy the Cloudflare Worker | User-owned token from dash.cloudflare.com/profile/api-tokens — see required scopes in `worker/wrangler.toml` header comment |
| `CLOUDFLARE_ACCOUNT_ID` | Cloudflare account that owns the Worker | Account ID from the Cloudflare dashboard |

Apart from `PLAY_CLOUD_PROJECT_NUMBER` in Release, all secrets are optional in the sense that the app compiles and runs without them; missing secrets disable the corresponding feature at runtime.

### Worker Secrets (Wrangler)

The following must be set via `wrangler secret put` before deploying the CF Worker:

| Secret / Config | Purpose | How to set |
|---|---|---|
| `UR_TOKENS` namespace ID | KV namespace of per-user auth tokens, stored as salted hashes | `wrangler kv namespace create UR_TOKENS` → paste ID into `worker/wrangler.toml`, then `npm run tokens -- mint --label <name>` (the Worker also mints tokens for Play-verified installs via `POST /v1/register`) |
| `UR_REQUESTY_KEY` | Requesty.ai API key for Gemini Flash calls | `wrangler secret put UR_REQUESTY_KEY` |
| `UR_PLAY_INTEGRITY_SA_KEY` | Service-account JSON key the Worker uses to decode Play Integrity tokens; unset ⇒ every non-exempt request answers 503 | `wrangler secret put UR_PLAY_INTEGRITY_SA_KEY < key.json` — setup in `worker/README.md` "Play Integrity" |
| `UR_SPEND` namespace ID | KV namespace for spend tracking | `wrangler kv namespace create UR_SPEND` → paste ID into `worker/wrangler.toml` |

`UR_DAILY_CAP_CENTS` (default `50`, i.e. $0.50) and `UR_MONTHLY_CAP_CENTS` (default `500`, i.e. $5.00) are the service-wide backstop; `UR_USER_DAILY_CAP_CENTS` / `UR_USER_MONTHLY_CAP_CENTS` (defaults `20` / `200`) cap each token individually and bind first. All four are plain vars in `worker/wrangler.toml` and can be edited directly — see `worker/README.md` "Environment variables" for per-token overrides via `npm run tokens -- caps`. Note the unit is **cents**, not dollars.

---

## 4. Core Concepts

### Habit
A repeatable thing the user wants to do. Each habit has:
- `id`
- `name` — user-facing, short (e.g. "meditation", "gratefulness", "singing practice").
- `dedication_level` — integer 0–5. The user's current commitment level for this habit, auto-promoted
  by `DismissalTracker` when completion thresholds are met. Defaults to 0.
- `auto_adjust_level` — boolean. When `true`, `DismissalTracker` will auto-promote `dedication_level`
  based on recent completions. Defaults to `true`.
- `locations` — zero or more named `Location` records associated via the `habit_location` junction table. A habit with **no** associated locations is eligible everywhere ("Anywhere" semantics). A habit with one or more locations is only eligible when the user is at one of those locations.
- `active` — boolean. Inactive habits are never selected. Only the user toggles it, from the habit editor;
  the app never deactivates a habit on its own.
  When `auto_adjust_level` is true, 3 consecutive `DISMISSED` triggers demote `dedication_level` by 1,
  flooring at level 0 (see [Trigger Logic §5](#5-trigger-logic)).
- `daily_limit` — integer; default 1. Maximum number of `COMPLETED`/`FIRED` triggers per local day before
  the habit is excluded from selection. User-configurable in the Habit editor.
- `cooldown_minutes` — integer minutes; default 180 (= 3 h). After a `DISMISSED`, unanswered `FIRED`,
  `EXPIRED`, `LATER`, or `OPENED` trigger, the habit is excluded from selection until this many minutes have passed. `0` disables this
  exclusion. User-configurable in the Habit editor (presets 1h · 2h · 3h · 6h · 12h · None).
- `supported_modes` — bitmask of the activity modes (walking, sitting, transport) the habit can be done
  in. `0` (empty) means any mode: the default for new habits and what every pre-existing habit gets on
  migration. A restricted habit is only eligible while the resolved activity is one of its modes.
  User-configurable in the Habit editor.
- `created_at`, `updated_at`.

Per-level descriptive text is stored separately in `HabitLevelDescriptionEntity` (`habit_level_descriptions`
table), keyed by `(habit_id, level)`. Levels 0 and 5 are pre-populated during migration from the old
`low_floor_description` and `full_description` values; levels 1–4 can be filled by the user or AI autofill.

### HabitLocationCrossRef
A many-to-many join between `Habit` and `Location`. Each row has:
- `habit_id` — FK → `habits.id` (CASCADE DELETE)
- `location_id` — FK → `locations.id` (CASCADE DELETE)

Composite primary key `(habit_id, location_id)`.

### Window
A user-defined time range during which stochastic triggers may fire. Each window has:
- `id`
- `start_time` — local time-of-day (e.g. 18:00).
- `end_time` — local time-of-day (e.g. 21:00).
- `days_of_week` — subset of Mon–Sun.
- `frequency_per_day` — integer; how many triggers to fire in this window (1–3).
- `active`.

### Trigger
A scheduled notification event.
- `id`
- `window_id` (nullable — arrival triggers have no window)
- `habit_id` (populated at fire time, not schedule time — see below)
- `scheduled_at` — timestamp.
- `fired_at` — nullable.
- `status` — `{SCHEDULED, FIRED, COMPLETED, DISMISSED, EXPIRED, LATER, OPENED}`.
- `generated_prompt` — the AI-generated text actually shown in the notification.
- `action_url` — nullable; the variant's video URL as delivered, frozen at fire time like `generated_prompt`.
- `style` — nullable; the presentation style the notification was posted with (`SPRITE`, `BIG_PICTURE`, `TEXT_ONLY`, `ACCENT`), frozen at fire time; null on rows fired before styles existed.
- `sprite_tag` — nullable; the sprite tag the notification was posted with, frozen at fire time like `action_url`; null on rows fired before it was recorded.
- `variation_id` — nullable; the variation that fired, so every surface can derive the same look from it. An id, not a foreign key: the row may be pruned on refill. Null on a level-description fallback and on rows fired before it was recorded.
- `activity_mode` — nullable; the activity mode resolved when it fired; null on rows fired before it was recorded.
- `dedication_level` — nullable; the habit's dedication level when it fired; null on rows fired before it was recorded.
- `location_id` — nullable; the saved place the user was at when it fired (one the habit is tied to, if any). An id, not a foreign key: the location may be deleted. Null away from every saved place and on rows fired before it was recorded.
- `outcome_at` — nullable; when the current outcome was recorded; null while unanswered and on rows answered before it was recorded.

Once a day, when online, `TriggerHistoryUploadWorker` uploads every trigger recorded or answered since its last successful upload (all of them on the first), with the current habits and windows, to the Worker's `POST /v1/history`. Places go out by name, never as coordinates. Settings has the on/off switch (on by default) and shows when the history last uploaded.

### Location
A named geofence the user has registered. Each location has:
- `id`
- `name` — user-defined label (e.g. "Home", "Gym", "Office").
- `lat`, `lng` — coordinates captured at registration time (current GPS).
- `radius_m` — geofence radius (default 100 m).

### Variation
A pre-generated prompt text for a habit, stored in a local pool to avoid LLM latency at fire time.
- `id`
- `habit_id` — FK → `habits.id` (CASCADE DELETE). Each habit has its own pool.
- `text` — the generated prompt text.
- `prompt_fingerprint` — hash of the LLM prompt that produced this variation; part of the `(habit_id, prompt_fingerprint, text)` composite unique constraint that prevents duplicates.
- `generated_at` — when the variation was generated.
- `consumed_at` — nullable; set when the variation is picked for a notification. Unconsumed variations form the available pool.
- `action_url` — nullable; optional URL returned by the worker. When non-null, the notification shows a video indicator and the Reminder Detail screen offers a **Watch** chip that opens this URL.
- `modes` — bitmask of the activity modes the text was written for (same bits as `habits.supported_modes`); `0` means mode-neutral. Selection prefers a variation for the current mode, then a neutral one, then any other, so a habit always has something to say.

### Location state
In-memory set of `location_id` values for the geofences the user is currently inside,
updated by geofence `ENTER`/`EXIT` callbacks. Empty set means no known location.

---

## 5. Trigger Logic

### Two kinds of triggers

**(A) Window triggers — stochastic, WorkManager-driven.**
- A one-shot WorkManager worker fires at a random delay of 1–3 hours, re-enqueuing itself after each run.
- On each run the worker checks whether the current time falls inside an active window; if so, and there are eligible habits, it executes the fire-time pipeline (see below).
- A periodic watchdog worker detects and restarts any dead chain.

**(B) Arrival triggers — event-driven.**
- Android geofence callbacks fire on `ENTER` / `EXIT` events for registered locations (`HOME`, `WORK`).
- On `ENTER HOME` (and similarly for `WORK`), the app schedules **one** notification **5 minutes later** (user has time to settle in). This is a single one-shot alarm.
- Debounced: at most one arrival trigger per location per 30 minutes.

### Fire-time pipeline (identical for both trigger kinds)

1. Resolve current location state and activity mode.
2. Query eligible habits:
   - `active = true`
   - Supports the current activity mode (or supports any mode).
   - Has **no** entries in `habit_location` (eligible everywhere), OR has at least one
     `location_id` matching a geofence the user is currently inside.
   - Has an active time window covering the current day and time (or no window association).
   - **Not completed today**: any habit with a `COMPLETED` trigger fired after midnight is excluded for the rest of the day.
   - **Not on cooldown**: any habit with a `DISMISSED`, unanswered `FIRED`, `EXPIRED`, `LATER`, or `OPENED` trigger inside its `cooldown_minutes` window (default 180 min, configurable per habit in the editor; `0` disables this exclusion entirely) is excluded.
3. Pick **one** habit by weighted-random selection from the eligible set, biased toward habits
   not recently prompted. Weight formula: `1 + min(minutesSince, 1440) / 120`, where
   `minutesSince` is minutes since the habit was last fired (cap: 1440 min = 24 h). A habit
   never fired receives the maximum weight (~13×). If the eligible set is empty, skip silently.
4. Pick an unused variation from the cloud-generated pool (see Variation entity). If the pool is empty, use the level description fallback (see Fallback below).
5. Post the notification with the generated text, then cancel any notification that was still awaiting an outcome and record its trigger as `EXPIRED`, so at most one unanswered nudge stands at a time. The replacement goes up first so a post that fails leaves the standing notification answerable, and an outcome the user recorded in the meantime is never overwritten. Action buttons: **Open**, **Later**. The notification is dressed in one of four presentation styles (sprite, big picture, text-only, accent), derived from the variant's id (the habit id for a fallback) so the same variant always posts in the same style, independently of its shape; variant selection prefers a variant whose look differs from the last one consumed, the way it already prefers a fresh shape. The video indicator and the two actions are identical in every style. When the variation includes an `actionUrl`, the notification's header sub-text carries a video indicator (`▶ video`); the video itself is watched from the detail screen. Swiping the notification away records `DISMISSED`. Tapping **Open** or the notification body opens the **Reminder Detail screen** for that trigger.
6. Record the trigger row with the generated prompt and the outcome when the user responds.
   - **Open (OPENED):** resolves the trigger and clears the notification. The cooldown applies as after any nudge; `dedication_level` never moves. Upgraded to `COMPLETED` if the user taps **Did it** on the detail screen, otherwise it stays `OPENED`. This is the only outcome ever replaced by another; every other recorded outcome is final.
   - **Did it (COMPLETED):** recorded from the detail screen. The habit is excluded from the rest of today's triggers (step 2 above). When `auto_adjust_level` is true, consecutive completions promote `dedication_level` (up to max 5).
   - **Swipe away (DISMISSED):** a per-habit cooldown (default 3 h, configurable via `cooldownMinutes` in the Habit editor — presets 1h · 2h · 3h · 6h · 12h · None, where None=`0` disables the cooldown) applies before this habit is eligible again. When `auto_adjust_level` is true: 3 consecutive `DISMISSED` triggers demote `dedication_level` by 1, flooring at level 0. The habit is never auto-paused.
   - **Superseded (EXPIRED):** a later trigger cancelled this notification before the user touched it. The cooldown applies as for a dismissal, but `dedication_level` never moves: inattention is not evidence the ask was too big.
   - **Later (LATER):** wrong moment, not too big. The cooldown and selection weight apply exactly as after any nudge; `dedication_level` never moves and the habit gets no priority.

### Variation pool (cloud-generated)

Notification texts are pre-generated in batches by the Cloudflare Worker (`/v1/generate/batch`) and stored locally in the `Variation` table. At fire time, `TriggerPipeline` picks an unused variation from the pool — no LLM call on the hot path.

**Pool lifecycle:**
- **Initial fill:** saving a new habit immediately enqueues `RefillWorker`, which calls `/v1/generate/batch` with `n = POOL_SIZE` (50) and the habit's supported modes, and stores the results. The pool starts at up to 50 unused variations, tagged with the modes each was written for.
- **Refill:** when the unused count drops below `REFILL_THRESHOLD` (20 — a 40% buffer over `POOL_SIZE = 50`, sized to outlast multiple WorkManager backoff cycles when refills fail), `TriggerPipeline` enqueues another `RefillWorker` run after each notification fire. Consumed variations are pruned before each batch is inserted, so the pool stays near the 50-variation target.
- **Prompt change:** if a habit's name or description ladder changes on save, the entire pool is cleared and a fresh 50-variation refill is enqueued.
- **Version bump:** every stored variation carries the Worker's `generationVersion` it was generated under. `GenerationVersionWorker` checks the Worker's `UR_GENERATION_VERSION` daily; each active habit whose pool sits at another version gets a `RefillWorker` run, paced one habit per minute. The old pool keeps firing until the replacement batch lands, and the swap (delete other-version unconsumed rows, insert the batch) is one transaction, so a pool is never empty mid-swap and never mixed-vintage. Bumping the version is how a new model or prompt rolls out (#376).
- **Manual regenerate:** the Cloud AI settings button enqueues a replace-mode `RefillWorker` run per active habit under its own unique work name (`regenerate-<id>`). The old pool keeps firing until the new batch lands; the swap (delete all unconsumed rows, insert the batch) is one transaction, and a failed or offline generation leaves the previous variants untouched (#402).

### Fallback
If the variation pool is empty at fire time, the notification uses the `HabitLevelDescriptionEntity`
text for the habit's current `dedication_level` as the prompt body. If that is also blank, it falls
back to `habit.name`. A refill is enqueued in both cases. AI autofill calls the worker directly and throws on failure so the UI can surface a clear error message.

### Habit-field autofill (cloud)

Used to generate all 6 `description_ladder` slots when the user taps "✦ autofill" in the Habit editor
(labeled "Autofill descriptions" in the UI). Calls the worker's `/v1/habit-fields` endpoint with the habit
title; the worker returns `{ descriptionLadder: string[] }` with one description per dedication level (0–5).
This fills the description fields only — the 50-notification pool is generated separately when the habit is
saved (see Variation pool above).

### Notification preview

Picks one unused entry from the habit's local `Variation` pool and shows it in a dialog
in the Habit editor. No cloud call. If the pool is empty (or the habit is unsaved), the
button surfaces an inline message instead of opening the dialog. The displayed text comes
from the pool, not from a fresh generation.

---

## 6. Screens (MVP)

1. **Home screen** — list of habits. FAB → add habit. Tap habit → edit. BugReport icon in header → Feedback screen.
2. **Habit editor** — name, dedication level progress bar (0–5), auto-adjust toggle, a collapsible
   "description ladder" section (collapsed by default, showing only the current dedication level's
   description; tap the header chevron to expand all 6 levels — level 0 = minimum/low-floor through
   level 5 = full version), location chips (multi-select from saved locations; no selection = "Anywhere"),
   activity chips (Walking · Sitting · Transport; no selection = "Any activity"), active toggle, daily-limit dropdown (1–10/day, default 1), cooldown dropdown (1h · 2h · 3h · 6h · 12h · None, default 3h).
   AI-assist row: **✦ autofill** ("Autofill descriptions" — populates all 6 description-ladder levels (0–5)
   from the habit name via cloud AI; enabled when name ≥ 2 chars) · **↻ resample** / **Preview** (shows
   one unused entry from the local variation pool; enabled when at least one level description is non-blank).
   Saving the habit (new or edited) automatically queues background generation of up to 50 notification
   variants via `RefillWorker` — these are the texts that fire as actual notifications. The autofill button
   fills descriptions only; the pool is built on save.
3. **Windows screen** — list of windows. FAB → add window. Tap → edit. BugReport icon in header → Feedback screen.
4. **Window editor** — start/end time pickers, days-of-week chips, frequency slider (1–3), active toggle.
5. **Locations screen** — dynamic list of named locations (any label, not restricted to HOME/WORK).
   FAB opens the map picker; each list item has an Edit button. Map picker shows a full-screen
   osmdroid map with a draggable pin and a bottom sheet for name, radius (50–500 m), and Save.
   Location is stored as lat/lng + radius; osmdroid caches tiles automatically (no offline pre-caching UI).
   Habits link to zero or more locations via the `habit_location` junction table; no selection means "Anywhere".
6. **Recent triggers screen** — last 20 fired triggers with their generated prompts and outcomes.
   Tap any row to open the Reminder Detail screen (see #10). A small status row under the heading shows
   the next scheduled trigger time (`next: 14:35`, `next: tomorrow 09:30`, or `not scheduled`),
   reading reactively from `WorkManager.getWorkInfosForUniqueWorkFlow(RandomIntervalWorker.WORK_NAME)`.
   Includes a "Send Feedback" button in the top bar.
7. **Settings screen** — notification permission status, background location permission status, a manual "Test trigger now" button, a button to regenerate tomorrow's scheduled triggers, a link to Cloud AI settings, and a "Send Feedback" button.
7a. **Cloud AI settings screen** — the stored token's non-secret `ur1_<id>` prefix (`registered as ur1_<id> on <device>` for a self-registered one), a "re-register" button that mints a fresh token, why generation or registration last failed, an "advanced" expander with a field to paste a per-user Worker token Alex issues, and a "regenerate all variants" button that generates a fresh batch per active habit and swaps it in only once it lands, keeping the previous variants until then (see "Pool lifecycle" above).
8. **Onboarding screen** — shown once on first launch. Walks the user through three collapsible steps: (1) granting Notifications and Location permissions, (2) creating a first habit with name/descriptions and weekday schedule, (3) creating a first time window. Includes a "Skip" action in the top bar. Completion (or skip) is persisted via DataStore (`onboarding_done` key) and never shown again. Bottom navigation bar is hidden while onboarding is active.
9. **Feedback screen** — annotated screenshot tool. Captures the current screen, lets the user draw annotations (red/yellow/green strokes), type a description, and submit as a GitHub issue. Falls back to an offline queue (WorkManager) when connectivity is unavailable.
10. **Reminder detail screen** — read/act view for one variant, reached two ways. Keyed on a trigger, by
    tapping any row in the Recent Triggers screen or a live notification body: shows the mascot the
    notification was posted with (resolved from the trigger's frozen `sprite_tag`, seeded by trigger id
    exactly as the notification resolved it), the trigger's prompt text as the headline and, if the
    trigger has an associated habit, the habit name as its label and the habit's current dedication
    progress bar; the header caption reads "reminder" whenever there is a prompt or a habit to label
    (a trigger dismissed before it fired has neither). Opening a live
    (`FIRED`) trigger records `OPENED` and clears its notification. Keyed on
    a variant, by tapping a Now page row (anywhere but its `did it` chip) or the home-screen widget
    card: there is no trigger, so opening records nothing — `OPENED` stays a trigger-keyed signal — the
    mascot is the variant's sprite seeded by habit id as the Now row and widget resolve it, and the
    caption reads "doable now". When there is no variant text the habit name is promoted into the
    headline. The screen rotates through five layouts — `SPRITE_TOP`, `SPRITE_LEFT`, `BACKDROP`,
    `TEXT_DOMINANT`, `SPRITE_BOTTOM` — each with its own surface colour, headline scale and sprite
    placement, independent of the variant shape. The layout, the notification style and the widget
    layout all derive from the same seed — the variation id, or the habit id for a fallback row, read
    from the trigger's frozen `variation_id` on the notification path (`VariantTreatment`) — so a
    variant is recognisably itself on every surface, the same variant always opens to the same look,
    and any five consecutively generated variants of a habit get five different ones. Action chips:
    **Did it**, which records `COMPLETED` and navigates back — on a trigger, by upgrading its outcome
    (shown only while the trigger is `FIRED` or `OPENED`; if a swipe or Later already resolved it,
    nothing is recorded and the chip is withdrawn instead); on a variant, through `PullCompletionRecorder`
    exactly as the widget's `did it` does (a new `COMPLETED` trigger with `source = detail`, the shown
    variant consumed) — and, when the variant carried an `action_url`, **Watch**, which opens that
    URL; variants without one show no video affordance. There is no Dismiss chip: swiping the
    notification is the only dismissal path. No bottom navigation bar
    (excluded from `showBottomBar` logic in `NavGraph`). Back navigation via "← back" text link or system back.

---

## 7. Permissions

- `POST_NOTIFICATIONS` (Android 13+)
- `ACCESS_FINE_LOCATION`
- `ACCESS_BACKGROUND_LOCATION` (requested separately after fine location grant, with clear in-app explanation of why)
- `FOREGROUND_SERVICE` for the geofence service if needed.
- `INTERNET` — used for: map tile downloads for the location picker (OpenStreetMap; the map opens at the last known position, so tile requests reveal the approximate area and the IP address); requests to the shared AI Worker — one-time install registration (device label and Play Integrity token; the Worker stores the device label with the token record), notification-text generation (habit title, chosen activities and personal context), AI autofill (habit title), a generation-version check and the daily trigger-history upload (habit and place names, outcomes and notification texts; no coordinates); optional, user-initiated feedback, which the developer's feedback service publishes as a public GitHub issue (description, optional annotated screenshot, device details and a redacted log tail); and crash report uploads to Sentry (no habit text, personal context or location coordinates included; breadcrumbs carry the detected activity label and internal habit/location IDs). `docs/privacy.html` is the authoritative description of what each request carries.

---

## 8. Database Schema (Room)

```kotlin
// DB version 17
@Entity Habit(id, name, dedication_level/*Int 0-5*/, auto_adjust_level/*Boolean*/, daily_limit/*Int, default 1*/, cooldown_minutes/*Int, default 180*/, supported_modes/*Int bitmask, 0 = any*/, active, created_at, updated_at)
@Entity HabitLevelDescriptionEntity(habit_id → Habit.id CASCADE, level/*0-5*/, description)  // per-level text
@Entity Window(id, start_time, end_time, days_of_week_bitmask, frequency_per_day, active)
@Entity Location(id, name /* user-defined, e.g. "Home", "Gym", "Office" */, lat, lng, radius_m)
@Entity HabitLocationCrossRef(habit_id → Habit.id CASCADE, location_id → Location.id CASCADE)  // junction
@Entity Trigger(id, window_id?, habit_id?, scheduled_at, fired_at?, status, generated_prompt?, action_url?, style?, sprite_tag?, variation_id?, activity_mode?, dedication_level?, location_id?, outcome_at?)
@Entity PendingFeedback(id, screenshot_path? /* nullable */, description, queued_at)  // offline upload queue
@Entity Variation(id, habit_id → Habit.id CASCADE, text, prompt_fingerprint, generated_at, consumed_at?, action_url?, shape?, modes/*Int bitmask, 0 = neutral*/, generation_version/*Int, default 0 = pre-version rows*/)  // variation pool
```

---

## 9. MVP Acceptance Criteria

The app is considered MVP-complete when:

1. User can CRUD habits, windows, and locations in the UI.
2. Daily schedule job correctly populates `Trigger` rows for the next 24h based on active windows.
3. At least one window trigger fires during its window using a prompt drawn from the variation pool (Gemini Flash via Requesty.ai, pre-generated by the Cloudflare Worker).
4. Entering the registered `HOME` geofence triggers exactly one notification 5 minutes later (debounced).
5. Tapping Later records `LATER`; tapping Open or the notification body records `OPENED`; swiping the notification away records `DISMISSED`.
6. Recent triggers screen displays the last 20 triggers with their generated prompts.
7. App works with airplane mode on (no network dependency).
8. Cold-start to habit list is under 1 second.

---

## 10. Success Metric (personal, not in-app)

> The user completes at least one habit on **≥5 days per rolling 7-day window**, measured 2 weeks after starting daily use.

Tracked manually by glancing at the Recent triggers screen. Not a feature.

---

## 11. Out of Scope for MVP (explicit v0.2+ backlog)

- Cloud sync & multi-device (would re-introduce Supabase + Google OAuth).
- iOS version.
- A "Surprise Me" quick-pick screen.
- Multi-modal habits (image/audio prompts from future multimodal models).
- Tasker/IFTTT webhooks for external triggers.
- Habit templates / suggested habits library.

---

## 12. Risks & Open Questions

- **Background location reliability** — Android is aggressive about killing background geofence receivers on some OEMs. Pixel stock ROM is the friendliest; still needs a foreground service fallback if misses are frequent.
- **Worker availability under Doze** — WorkManager uses `setAndAllowWhileIdle` constraints internally; verify wake-up reliability on low-power devices during dev.
- **Worker availability** — if the Cloudflare Worker is down or the spend cap is exceeded, AI features degrade gracefully (pool fallback to `habit.name`, UI shows spend-cap snackbar).
