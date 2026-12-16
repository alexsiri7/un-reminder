# Play Console data safety answers

The answers to paste into Play Console → *App content* → *Data safety* so the form matches
[`privacy.html`](privacy.html). Each answer names the code it rests on; when that code changes,
update this file, the privacy policy and the Console together.

Play counts data as **collected** when it leaves the device, and as **shared** only when it goes
to a third party that is not processing it on the developer's behalf. Cloudflare, Requesty.ai,
Google (Gemini), Sentry and GitHub act for the developer here, so sending them data is collection,
not sharing.

## Data collection and security

| Question | Answer |
|---|---|
| Does your app collect or share any of the required user data types? | **Yes** |
| Is all of the user data collected by your app encrypted in transit? | **Yes** — every request is HTTPS |
| Which of the following methods of account creation does your app support? | **My app does not allow users to create an account** |
| Do you provide a way for users to request that their data is deleted? | **Yes** — by opening a GitHub issue (privacy policy, "Data deletion") |

## Data types

Every type not listed below: **not collected, not shared.**

### Location → Approximate location

| Question | Answer |
|---|---|
| Collected / shared | **Shared** (not collected) |
| Processed ephemerally | **No** |
| Required or optional | **Optional** — only when the user opens the location picker |
| Purpose | **App functionality** |

The location picker opens the map at the last known position (`ui/location/MapPickerViewModel.kt`)
and downloads its tiles straight from OpenStreetMap (`TileSourceFactory.MAPNIK` in
`ui/location/MapPickerScreen.kt`), so the tile requests tell OpenStreetMap roughly where the user is.
OpenStreetMap is not processing that for the developer. Precise location never leaves the device:
geofencing runs on-device through Google Play services.

### App activity → Other user-generated content

| Question | Answer |
|---|---|
| Collected / shared | **Collected** |
| Processed ephemerally | **No** |
| Required or optional | **Required** — users cannot turn off AI generation |
| Purpose | **App functionality** |

Habit titles, the activities picked for each habit and the free-text personal context go to the shared Worker and on to Requesty.ai and
Gemini on every generation request (`RequestyProxyClient.generateBatch`; the AI autofill request,
`habitFields`, carries only the title). The
Worker keeps no copy, but Requesty.ai and Google may keep request logs under their own terms, so
the answer is not "ephemeral". The feedback description is also user-generated content: it is
published as a GitHub issue (`service/github/GitHubApiService.kt`).

### Photos and videos → Photos

| Question | Answer |
|---|---|
| Collected / shared | **Collected** |
| Processed ephemerally | **No** |
| Required or optional | **Optional** — only when the user submits feedback with a screenshot |
| Purpose | **App functionality** |

The feedback screenshot is a capture of the app's own screen, annotated by the user and published in
the GitHub issue. Declared conservatively, because it can show anything that was on screen.

### App info and performance → Crash logs

| Question | Answer |
|---|---|
| Collected / shared | **Collected** |
| Processed ephemerally | **No** |
| Required or optional | **Required** — release builds report crashes automatically |
| Purpose | **Analytics** |

Sentry, configured in `UnReminderApp.kt` and `service/sentry/SentryOptionsBuilder.kt`. Its
breadcrumbs include the most recently detected activity label and internal habit and location IDs.

### App info and performance → Diagnostics

| Question | Answer |
|---|---|
| Collected / shared | **Collected** |
| Processed ephemerally | **No** |
| Required or optional | **Required** |
| Purpose | **Analytics**, **App functionality** |

Sentry error events carry device model, Android version and app version automatically. Feedback
reports add device manufacturer and model, Android and app version and the last 200 lines of the
app's own log, with emails and IPs replaced; the log can still name habits and saved locations
(`service/log/LogCollector.kt`, `ui/feedback/FeedbackViewModel.kt`, `worker/FeedbackUploadWorker.kt`). Sentry makes this type
required even though feedback itself is optional.

### Device or other IDs

| Question | Answer |
|---|---|
| Collected / shared | **Collected** |
| Processed ephemerally | **No** |
| Required or optional | **Required** |
| Purpose | **App functionality**, **Fraud prevention, security, and compliance** |

Each install registers a random token; the Worker stores its id, a salted hash and a device label
("self:" followed by manufacturer and model, e.g. "self:Google Pixel 8") in a record kept while the token is active and deleted 30 days after it is revoked or expires (`worker/src/routes/register.ts`,
`worker/src/lib/tokens.ts`). The token authenticates every AI request and carries the install's
spend caps. Play Integrity tokens ride on the same requests; see Google's
[data safety note for the Play Integrity API](https://developer.android.com/google/play/integrity/other)
for what Google Play itself handles.

## Not declared, and why

- **Precise location**: geofencing and the stored coordinates stay on the device.
- **Personal info** (name, email, address, IDs): the app never asks for them. Anything a user types
  into the personal context or feedback is covered by *Other user-generated content*.
- **IP address**: the Worker uses it only in memory for rate limiting and does not store it.
- **Physical activity / Health and fitness**: activity recognition runs on the device. The
  activities the user picked for a habit are sent as part of the habit's generation request, and
  the most recently detected activity label rides along in Sentry crash reports as a breadcrumb
  (`service/activity/ActivityTransitionReceiver.kt`); both are covered under *Crash logs* and
  *Other user-generated content* rather than as fitness data.
