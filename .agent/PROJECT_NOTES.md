# Arc View Companion — Development Notes & Architectural Context

> Handoff document for future agents. This explains WHY the app is implemented the way it is,
> the communication protocol, the PebbleKit saga, and the pitfalls we hit. Read this before
> modifying the codebase.

---

## 1. What This App Is

An Android companion app for a Pebble watchface called "Arc View"
(UUID `c4b040f4-ea4c-481c-8050-355006f5804d`). It pushes upcoming **alarm**, **calendar event**,
and **timer** times (epoch seconds) to the watchface over the Pebble AppMessage protocol,
whenever the watch is connected and any sync feature is enabled.

- App name: **Arc View Companion**
- Package / applicationId: `com.overstuffed.arc_view_companion`
- SDK: `compileSdk = 37`, `targetSdk = 37`, `minSdk = 26`
- UI: Jetpack Compose + Material 3 (single configuration page)
- Language: Kotlin, coroutines + StateFlow
- Build: AGP 9.x (version catalog in `gradle/libs.versions.toml`)

### AppMessage keys (defined in `PebbleMessageKeys.kt`)

| Key | Value | Direction | Payload |
|-----|-------|-----------|---------|
| `KEY_SYNC_REQUEST` | 110 | watch → phone | none (triggers a re-sync) |
| `KEY_SYNC_ALARM` | 111 | phone → watch | single uint32 epoch seconds |
| `KEY_SYNC_CALENDAR` | 112 | phone → watch | uint32[] epoch seconds, cast to uint8 byte array, **little-endian** (4 bytes per value) |
| `KEY_SYNC_TIMER` | 113 | phone → watch | single uint32 epoch seconds |

The watchface may request a sync at any time by sending key 110; the app re-pushes whatever
features are enabled.

> **Key type:** Keys are `UInt` (PebbleKit 2 models an AppMessage as
> `PebbleDictionary = Map<UInt, PebbleDictionaryItem>`).

---

## 2. Architecture / File Map

| File | Responsibility |
|------|----------------|
| `ArcViewApplication.kt` | Application subclass. Calls `SyncCoordinator.initialize(this)` once for the whole process. Decouples sync from the Activity lifecycle. |
| `MainActivity.kt` | Single activity hosting the Compose UI. No sync lifecycle code (that lives in the Application + Service now). |
| `ConfigurationScreen.kt` | The only screen. Toggles (alarm/calendar/timer), per-calendar checkboxes, force-sync button, notification-access dialog, status section. |
| `SyncCoordinator.kt` | Singleton facade. Owns monitors + `PebbleCommunicationManager`, enable/disable flags (StateFlows), persistence wiring, foreground-service start/stop (`updateServiceState()`), `requestSync()` (responds to watch SyncRequest AND UI force-sync). |
| `PebbleCommunicationManager.kt` | All Pebble **sending** via PebbleKit 2 (`DefaultPebbleSender`), per-channel transmit-status StateFlows, timeout-retry, `isWatchConnected()` (PK2 `DefaultPebbleInfoRetriever`). |
| `PebbleListenerService.kt` | PebbleKit 2 **receiving**: a `BasePebbleListenerService` subclass, declared in the manifest and bound by the Pebble mobile app. Detects key 110 → `SyncCoordinator.onWatchSyncRequested()`. |
| `AlarmMonitor.kt` | Reads `AlarmManager.getNextAlarmClock()`; listens for `ACTION_NEXT_ALARM_CLOCK_CHANGED`; sends alarm epoch (0 when no alarm). |
| `CalendarMonitor.kt` | Queries `CalendarContract` for the next day's events (max 16, nearest first); ContentObserver on events/calendars; per-calendar filtering; sends timestamp list. |
| `TimerMonitor.kt` | Reads timer state from `ClockTimerNotificationListener`; sends timer end epoch (0 when none). |
| `ClockTimerNotificationListener.kt` | `NotificationListenerService` that parses "Timer" notifications from common clock apps (Google/Samsung/OnePlus/AOSP). Exposes `TimerCallback` + `activeFinishEpochSeconds()`. |
| `PebbleMessageKeys.kt` | Constants: watchface UUID, message-key integers, `encodeEpochsAsUint8LittleEndian()`, LOG_TAG. |
| `SettingsRepository.kt` | DataStore Preferences: `alarmSyncEnabled`, `calendarSyncEnabled`, `timerSyncEnabled`, `selectedCalendarIds`. |
| `SyncService.kt` | Foreground service (type `connectedDevice`), START_STICKY, low-importance notification. Runs only while ≥1 sync feature is enabled. |
| `CalendarInfo.kt` | Data class (calendarId, displayName, accountName, selected). |

### Send path (all three channels share it)

1. Monitor fires (change detected, or requestSync).
2. `SyncCoordinator` calls `PebbleCommunicationManager.sendAlarmSync/sendCalendarSync/sendTimerSync`.
3. The manager builds a `PebbleDictionary` and launches `sendWithRetry` on its IO scope.
4. `sendWithRetry` calls `DefaultPebbleSender.sendDataToPebble(WATCHFACE_UUID, data)` (serialized
   through a `Mutex`) and inspects the returned `Map<WatchIdentifier, TransmissionResult>`.
5. Status is set optimistically to `Sending…` before the call, then to the final outcome:
   - `Success` → `Success` + records `lastSuccessfulSyncTime`.
   - `FailedTimeout` → retried up to `MAX_SEND_ATTEMPTS` (3), then `Failed (timeout)`.
   - Any other failure (watch not connected, NACK, different app open, no permission, unknown) →
     terminal `Failed (...)`.

### Receive path

1. The Pebble mobile app **binds** `PebbleListenerService` (manifest-declared, exported, intent
   filter `io.rebble.pebblekit2.RECEIVE_DATA_FROM_WATCH`) and calls `onMessageReceived(...)`.
2. Non-watchface UUIDs → `ReceiveResult.Nack`; our UUID with key 110 → `ReceiveResult.Ack` and
   `SyncCoordinator.onWatchSyncRequested()`.
3. PebbleKit 2 relays our `ReceiveResult` back to the watch as the AppMessage ACK/NACK — we no
   longer send ACKs/NACKs by hand.

---

## 3. The PebbleKit Saga (read this before touching communication code)

We went through several phases. **The current state is PebbleKit2-only (§3.4).**

### 3.1 Started with PebbleKitAndroid2 (`io.rebble.pebblekit2:client`)

Initial implementation used the modern community-maintained SDK:
- Receiving: `BasePebbleListenerService` (bound service).
- Sending: `DefaultPebbleSender.sendDataToPebble()` with `PebbleDictionaryItem` map.
- Connectivity: `DefaultPebbleInfoRetriever` (content provider).

**Why we abandoned it (temporarily):** On real hardware with the Core Devices Pebble app
(`coredevices.coreapp`), every send returned **`FailedDifferentAppOpen`**, and SyncRequest
messages were never received.

Root causes identified:
- PK2's sender is a relay: Core Devices rejects sends with `FailedDifferentAppOpen` unless its
  tracked "active app" (`content://coredevices.coreapp.pebblekit/activeApp/<serial>`) matches our
  UUID. If the watchface was not actually the foreground watch app, sends were rejected.
- `BasePebbleListenerService` silently drops incoming messages via a caller-package check against
  the app picked by `DefaultPebbleAndroidAppPicker`; if the selection is empty/mismatched, messages
  vanish with only a warning log.

### 3.2 Switched to legacy PebbleKit (`com.getpebble:pebblekit:4.0.1@aar`)

To work around the active-app gate we temporarily used the **classic broadcast path**, which has
no active-app check:
- Send: `PebbleKit.sendDataToPebbleWithTransactionId(context, WATCHFACE_UUID, dict, txnId)`.
- Receive: a manually-registered runtime BroadcastReceiver for `com.getpebble.action.app.RECEIVE`
  (registered with `RECEIVER_EXPORTED` on API 33+).
- Feedback: hand-rolled `RECEIVE_ACK` / `RECEIVE_NACK` receivers + a 5s timeout/retry loop.
- The `PebbleKit` 4.0.1 AAR required the Sonatype OSS repo in `settings.gradle.kts`.

### 3.3 Both libraries coexisted

`io.rebble.pebblekit2:client` was kept alongside legacy **only** for `isWatchConnected()`, because
its `DefaultPebbleInfoRetriever.getConnectedWatches()` reliably queries Core Devices'
`content://<package>.pebblekit/connectedWatches` provider (the legacy state-provider query always
returned false on a real Android 16 phone).

### 3.4 Back to PebbleKit2-only (current)

**The watchface was fixed so PK2's active-app requirement is satisfied** (the watchface now
reliably becomes/registers as the active app, so Core forwards AppMessages instead of rejecting
them with `FailedDifferentAppOpen`). With that fixed, the app no longer needs the classic broadcast
path at all:

- **Dependency:** only `io.rebble.pebblekit2:client` (legacy `com.getpebble:pebblekit` removed, and
  the Sonatype OSS repo was dropped — PK2 is on Maven Central).
- **Send:** `DefaultPebbleSender.sendDataToPebble(...)` — a suspending request/response that returns
  the real per-watch `TransmissionResult`. This replaces the fire-and-forget broadcast + manual
  ACK/NACK receivers + timeout bookkeeping.
- **Receive:** `PebbleListenerService : BasePebbleListenerService`, manifest-declared and bound by
  the Pebble app.
- **Connectivity:** `DefaultPebbleInfoRetriever.getConnectedWatches()` (PK2 only; no legacy
  provider fallback).

> **Lesson:** the classic path was only ever a workaround for the watchface-side active-app
> problem. Once that was fixed, PK2 alone is simpler AND gives us real delivery results. Do NOT
> re-add legacy PebbleKit.

---

## 4. isWatchConnected()

`PebbleCommunicationManager.isWatchConnected(context)` uses **PebbleKit2 only**:

1. `DefaultPebbleInfoRetriever(context).getConnectedWatches().first()` — resolves the installed
   Pebble mobile app (typically Core Devices) via `DefaultPebbleAndroidAppPicker`
   (`queryIntentServices` on `io.rebble.pebblekit2.SEND_DATA_TO_WATCH`) and queries its
   `content://<app-package>.pebblekit/connectedWatches` provider. Non-empty list → connected.
2. Everything wrapped in try/catch; logs failures; never crashes.

> **Field-proven fact:** the legacy state-provider query
> (`content://com.getpebble.android.provider[.basalt]/state`) always returned false on a real
> Android 16 phone with Core Devices, which is why it is gone. PK2's `getConnectedWatches()` is the
> only reliable connectivity source.

The UI checks `isWatchConnected()` on the **Force Sync** button: connected → sync; not connected →
"Cannot Sync" dialog with OK dismiss.

---

## 5. Alarm / Calendar / Timer specifics

### Alarm
- Read-only via `AlarmManager.getNextAlarmClock()` → `AlarmClockInfo.triggerTime / 1000` epoch sec.
- **No permission needed to READ the next alarm** (we never schedule).
- Listen: `ACTION_NEXT_ALARM_CLOCK_CHANGED` (runtime receiver, `RECEIVER_NOT_EXPORTED` on 33+ —
  it's a system broadcast).
- No alarm set → send `0` (watch clears stale display).

### Calendar
- Query `CalendarContract.Events` for `dtstart >= now AND dtstart <= now+24h
  AND calendar_id IN (selected) **AND allDay != 1**` (all-day events are excluded — user request).
- Sort `dtstart ASC`; cap at **16 events** (nearest first) — per spec: "next 16 events or events
  for the next day, whichever is fewer".
- Encode: each epoch second (lower 32 bits) → 4 bytes **little-endian**; concatenated byte array
  → key 112. Helper: `encodeEpochsAsUint8LittleEndian()` in `PebbleMessageKeys.kt`.
- Watch for changes via `ContentObserver` on events + calendars ContentUris.
- Permission: `READ_CALENDAR` (dangerous), requested when the user enables calendar sync.
- Default selection: all visible calendars selected when nothing persisted.

### Timer
- `ClockTimerNotificationListener` (NotificationListenerService) parses clock-app "Timer"
  notifications; computes `finishEpochSeconds = now + remaining`.
- Requires **notification access** (user must enable via
  `Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS`).
- Multiple timer apps: earliest finish wins; app must never crash in that case (single-timer
  assumption is safe).
- No timer → send `0`.
- Key 113, single uint32, shares the send/retry machinery.

---

## 6. Delivery feedback — now handled by PebbleKit 2

With PebbleKit 2 there is **no manual ACK/NACK protocol code**. `DefaultPebbleSender.sendDataToPebble`
is a suspending request/response over a bound service, and it returns the delivery result the watch
reported:

| `TransmissionResult` | Meaning | Our status string |
|----------------------|---------|-------------------|
| `Success` | watch accepted the AppMessage | `Success` (+ records `lastSuccessfulSyncTime`) |
| `FailedTimeout` | no response in time | retried up to 3 attempts, then `Failed (timeout)` |
| `FailedWatchNotConnected` | watch not connected | `Failed (watch not connected)` |
| `FailedWatchNacked` | watch replied NACK | `Failed (NACK from watch)` |
| `FailedDifferentAppOpen` | another app is foreground on the watch | `Failed (different app open on watch)` |
| `FailedNoPermissions` | our package not in the watchapp's `companionApp` list | `Failed (no permission — add to companionApp)` |
| `Unknown` | older PK2 on the watch side | `Failed (unknown...)` |

- `sendDataToPebble` also returns **null** when the Pebble mobile app is not reachable →
  `Failed (Pebble app not reachable)`; an **empty map** (no connected watches) →
  `Failed (no connected watch)`.
- **Retry policy:** retry **only** on `FailedTimeout` (user decision); every other failure is
  terminal.
- Attempts are serialized through a single `sendMutex`; the mutex is held only for the duration of
  one send, so a slow channel's retry loop does not block the others between attempts.
- `lastSuccessfulSyncTime` is only advanced on a genuine `Success`.

### Transmit-status StateFlows (shown on the config page)
- Per channel: `ChannelSyncStatus(lastTransmitStatus: String?, lastSuccessfulSyncTime: Long?)`.
- `alarmSyncStatus`, `calendarSyncStatus`, `timerSyncStatus` — the UI's Status section displays
  "Last transmit" + "Last successful sync" for each, plus "Last sync request from watch"
  (from `SyncCoordinator.lastSyncRequestTime`, set only when the WATCH requests a sync).

---

## 7. Foreground Service (background sync)

- `SyncService` — type **`connectedDevice`** (NOT `dataSync`: Android 15+ caps `dataSync` at
  6h/day; `connectedDevice` has no such limit and is the correct type for a wearable companion).
- Permissions: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`,
  `POST_NOTIFICATIONS` (API 33+ runtime), `CHANGE_NETWORK_STATE` (normal — satisfies the
  qualifying-permission rule for `connectedDevice` without a BT runtime prompt).
- Runs **only while any of alarm/calendar/timer sync is enabled**
  (`SyncCoordinator.updateServiceState()`).
- `START_STICKY`; notification (low importance) taps back into the app.
- `SyncCoordinator` is initialized in `ArcViewApplication` (process-scoped), NOT in the
  Activity — monitoring survives Activity death. The service does NOT own shutdown; monitors are
  gated by their enabled flags.

## 8. Persistence

- DataStore Preferences (`settings.preferences_pb`): alarm/calendar/timer enable flags +
  `selectedCalendarIds` (StringSet).
- Loaded asynchronously on startup in `initialize()`; every toggle persists.
- Default: all calendars selected if nothing stored; empty stored set means none.

## 9. UI / UX details

- Single scrollable Material 3 screen ("Arc View Companion").
- Sections: Sync Preferences (alarm / calendar / timer switches), Calendars (per-calendar
  checkboxes, visible only when calendar sync on), Sync Now button (+ Refresh Calendars),
  Status section.
- Notification permissions:
  - `POST_NOTIFICATIONS` (posting) requested on first sync enable (API 33+); grant re-posts the
    FGS notification; denial shows a Snackbar (permanent denial → "Open Settings" action).
  - Notification **access** (reading) is a Settings-level toggle, not a runtime permission —
    dialog with "Open Settings" when enabling timer sync without access.
- Force Sync: checks `isWatchConnected()`; if not connected shows "Cannot Sync" dialog; if
  connected calls `SyncCoordinator.requestSync()`.

## 10. Gotchas & Lessons Learned (cheat sheet)

1. `registerReceiver(null, ...)` throws on API 34+ → don't rely on probe-based connectivity.
2. PebbleKit2's `FailedDifferentAppOpen` with Core Devices is caused by the wrong watch app being
   foreground on the watch; it is fixed on the **watchface** side, not the phone side.
3. The app is **PebbleKit2-only**. Do NOT re-introduce legacy `com.getpebble:pebblekit` — the
   classic broadcast path was only a workaround for the active-app problem.
4. `PebbleDictionary` keys are `UInt` in PK2 (`Map<UInt, PebbleDictionaryItem>`); the watchface
   still uses the same integer values (110–113).
5. `DefaultPebbleSender.sendDataToPebble` returns `Map<WatchIdentifier, TransmissionResult>?` — a
   real delivery result. `null` = Pebble app unreachable; empty map = no connected watches.
6. `PebbleListenerService` must be `android:exported="true"` with the
   `io.rebble.pebblekit2.RECEIVE_DATA_FROM_WATCH` intent filter so the Pebble app can bind it.
7. `BasePebbleListenerService` already drops messages from non-picked apps via
   `DefaultPebbleAndroidAppPicker` (auto-selects the first eligible Pebble app by default).
8. Use `connectedDevice` FGS, not `dataSync` (Android 15+ 6h/day cap).
9. Don't enable Jetifier (breaks PK2); leave `gradle.properties` alone.
10. Send `0` as the "clear/no value" sentinel (alarm & timer) so the watch clears stale UI.
11. Retry only on `FailedTimeout`; other failures are terminal. `lastSuccessfulSyncTime` only
    advances on `Success`.
12. All-day events excluded from calendar sync (`allDay != 1`).
13. PK2 resolves the Pebble mobile app through the `io.rebble.pebblekit2.SEND_DATA_TO_WATCH`
    intent filter; only apps exposing that are eligible.
14. **PebbleKit2 1.3.x requires Kotlin ≥ 2.4.** Every 1.3.x release is compiled with Kotlin 2.4.0
    metadata and pulls `kotlin-stdlib:2.4.0`; the 2.2.x compiler can only read metadata up to 2.3.0,
    so 1.2.0 was the newest usable version before the toolchain bump. The project now pins Kotlin
    `2.4.20`. If you ever need to change the Kotlin version: AGP 9's built-in Kotlin aligns KGP to
    whichever `org.jetbrains.kotlin.*` plugin the root `plugins {}` block declares, so bumping
    `kotlin` + `jetbrainsKotlinPluginSerialization` together is enough (no explicit `buildscript`
    classpath needed).

## 11. Current status

- Builds and runs (`:app:assembleDebug` green). PebbleKit2-only migration complete: legacy
  PebbleKit dependency + Sonatype OSS repo removed; sends via `DefaultPebbleSender`; receives via
  `BasePebbleListenerService`.
- Toolchain: AGP 9.5.3, Gradle 9.6.0, Kotlin 2.4.20 (KGP aligned by AGP 9 built-in Kotlin), KSP
  2.3.15, PebbleKit2 1.3.2. Unit tests green (`:app:testDebugUnitTest`).
- Previously verified on a Pixel 5 phone emulator (UI, toggles, dialogs, no crashes) and on real
  hardware with a Pebble (alarm + calendar sync confirmed working) using the classic path.
- **Open items if revisited:**
  - Real-hardware validation of the PK2-only build (send results, key 110 receive, timer key 113
    delivery).
  - Auto-activate timer sync after notification access is granted (currently the dialog asks the
    user to re-toggle).
  - `SyncCoordinator.shutdown()` exists for cleanup but is not called on Activity destroy
    (intentional — app-scoped coordinator).

## 12. Authoritative references

- PebbleKit2: `https://github.com/pebble-dev/PebbleKitAndroid2`
  (artifacts `io.rebble.pebblekit2:*` on Maven Central; sources jars are a reliable reference for
  `BasePebbleListenerService`, `DefaultPebbleSender`, `DefaultPebbleInfoRetriever`,
  `PebbleDictionaryItem`, `TransmissionResult`).
- Legacy PebbleKit source (historical only — no longer used):
  `https://github.com/pebble/pebble-android-sdk/`
- Steer (classic-PebbleKit companion, historical reference for the Core Devices pitfalls):
  `https://github.com/bquelhas/pebble-steer`
