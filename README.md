# Sploot

Overnight **cardiac-based sleep staging** for Android — record a full night from a
Polar H-series chest strap (HRV + actigraphy), stage it on-device with ONNX
models, and wake up to a hypnogram, sleep summary and a recovery score.
**100% local: no account, no cloud, no telemetry.**

## Architecture

Sploot is 100 % local for sleep staging. The one optional network path is the
**TailBridge** (your own self-hosted Garmin bridge on the Tailscale tailnet),
used solely to pull the overnight SpO₂ curve a Garmin watch recorded — see
*Garmin SpO₂ (TailBridge)* below.

```mermaid
flowchart TD
    subgraph Ingestion
        D[Mode D: Polar SDK live recording<br/>RecordingForegroundService + RawRecorder]
        C[Mode C: btsnoop log import<br/>BtsnoopParser + PmdFrameDecoder]
    end
    D --> RAW[filesDir/sessions/<id>/raw.bin<br/>crash-safe length-prefixed frames]
    C --> DEC[RawSample stream]
    RAW --> DEC
    DEC --> F[ArtifactFilter] --> E[EpochBuilder 30 s AASM epochs]
    E --> FV[FeatureVectorBuilder<br/>127 HRV/resp/actigraphy/clock features]
    FV --> N[PerNightNormalizer] --> EN[ONNX engines<br/>sploot-seq / sploot-gbdt]
    EN --> V[Viterbi HMM smoother]
    V --> DB[(Room: sessions, epochs,<br/>stages, intervals, baselines)]
    DB --> SUM[SummaryCalculator + RecoveryRepository]
    SUM --> UI[Compose UI: morning dashboard,<br/>trends, A/B compare, export]
    ORPH[OrphanSessionRecovery<br/>post-crash session rescue] --> RAW
    DB --> EXP[Export: CSV / JSON / EDF+ / ZIP]
    TB[TailBridge: TailBridgeClient → Spo2SyncCoordinator<br/>WorkManager 24 h + app-open, one-shot per night] --> SPO2[(spo2_nights)]
    SPO2 --> UI
```

| Layer | Location |
|---|---|
| BLE + Polar SDK client | `app/src/main/java/com/example/sploot/ble/` |
| Raw recording (service, logger, recovery) | `.../recording/` |
| Signal pipeline (filter, epochs, features) | `.../signal/`, `.../features/` |
| ONNX staging + HMM smoothing | `.../ml/` |
| Room schema, repositories, summary | `.../data/` |
| TailBridge client, SpO₂ sync + stats | `.../tailbridge/` |
| Compose UI | `.../ui/` |
| btsnoop import tooling | `.../ble/snoop/`, [docs/snoop_import.md](docs/snoop_import.md) |
| Python training pipeline | [ml_pipeline/](ml_pipeline/) ([README](ml_pipeline/README.md)) |

## Setup

1. Open the repo root in **Android Studio** (Ladybug or newer, AGP/Gradle via
   `gradle/libs.versions.toml`), JDK 17.
2. Let Gradle sync (dependencies incl. the Polar SDK from JitPack).
3. Run the `app` configuration on a device with Bluetooth LE (recording needs
   a real device; unit tests run on the JVM).

## Usage

### Recording a night (Mode D)
1. Wear the Polar strap, open Sploot → **Scan for devices** → **Pair**.
2. Tap **Start overnight recording** — a foreground service with partial
   wakelock records IBI/ACC/ECG into a crash-safe binary log.
3. In the morning tap **Stop recording**; processing runs automatically
   (decode → filter → epochs → features → staging → summary) and lands on the
   **morning dashboard**.

If the phone died mid-night, the next app open offers **Recover & process**
for any interrupted session (detected via `index.json` without an end stamp).

### Snoop import (Mode C)
Capture the Android btsnoop_hci.log of a Polar recording session and import
it post-hoc — see [docs/snoop_import.md](docs/snoop_import.md). The decoded
samples flow through the exact same pipeline as Mode D.

### Fully automatic morning flow (Phase 12 — Shizuku)

With the one-time setup done, mornings require exactly one action: **open Sploot**.

- **One-time:** keep Bluetooth HCI snoop logging enabled (developer options),
  install [Shizuku](https://shizuku.rikka.app), start it via wireless debugging,
  and grant Sploot permission (Settings → *Automatic capture* → *Grant via
  Shizuku*; a *Test fetch now* button shows bytes/packets/Polar-share or the
  exact failure reason).
- **Nightly:** nothing — Android's stack writes the snoop log while you sleep².
- **Morning:** open Sploot. The app fetches the log itself (Shizuku shell
  `cat` → `bugreportz` zip stream-extraction → manual SAF import as last
  resort), skips it via a size+SHA-256 fingerprint when nothing changed, runs
  the full staging pipeline in the background, and posts a morning summary
  notification (sleep, deep/REM minutes, recovery score). A shrunk log raises
  a rotation warning. A one-tap *Capture last night* button on the Record tab
  triggers the same flow manually. Details in
  [docs/snoop_import.md](docs/snoop_import.md#5-fully-automatic-morning-flow-phase-12--shizuku).

### A/B comparison
Dashboard → **A/B compare** lets you paste or pick a reference hypnogram
(`epoch,stage` or `time,stage`; W/N1/N2/N3/R or 0–3) and shows concordance,
Cohen's κ, per-stage duration deltas, coverage % and a 4×4 confusion matrix.
Mismatched lengths are handled by epoch-index intersection with a reported
coverage %.

### Garmin SpO₂ (TailBridge)

If you wear a Garmin watch at night with pulse-ox on, Sploot can show the
overnight blood-oxygen curve next to the hypnogram. The watch data is fetched
from Garmin by the **Tail** repo's `garmin_proxy` and served to the phone by
its **TailBridge** over your tailnet — Sploot never talks to Garmin directly.

1. **Settings → Garmin SpO₂ (TailBridge)**: enter the bridge URL
   (e.g. `http://twain:8001`, the Tailscale MagicDNS name of the PC) and the
   `ANDROID_PROXY_KEY` shared secret. **Test connection** runs `GET /health`
   with those credentials and reports the server role.
2. **Save**, then **Sync now** — or just open a night. Sync is deliberately
   lazy and battery-friendly: it asks the bridge which nights exist
   (`/api/v1/spo2/nights`), downloads **only nights not already stored**
   (`/api/v1/spo2/night?date=`), and never re-fetches a stored night. A night
   the bridge does not have yet is remembered for 3 h before being retried.
3. It also runs on every app open and once a day via WorkManager (network
   required, battery-not-low). If the PC was off at wake-up, the missing nights
   are backfilled automatically the next time the bridge is reachable (last 14
   days).

Each night's page then gets an **Oxygen (SpO₂)** card: the per-minute curve
(80–100 % axis, tinted band below 90 %, dashed mean, tap/drag to scrub),
average, lowest, % time below 90 %, ODI-4 (desaturations ≥ 4 % per hour),
median, desaturation count, hours recorded and the share of solid-confidence
readings. Nights are matched by **wake-up date**, the same convention Garmin
and Sploot both already use.

## Replacing the placeholder models

The bundled ONNX models are **placeholders** (uniform-ish priors) until the
NSRR-trained models are produced by the Python pipeline. To install real ones:

1. Follow [ml_pipeline/README.md](ml_pipeline/README.md) — download NSRR data,
   build the dataset, train the sequence + GBDT models, learn the HMM
   transitions, run `package_assets.py`.
2. Copy the packaged artifacts over the app assets, or push them to a device:
   ```bash
   adb push sploot-seq.onnx sploot-seq.json sploot-gbdt.onnx sploot-gbdt.json \
       hmm_transition.json features_manifest.json \
       /sdcard/Android/data/com.example.sploot/files/models/   # or rebuild the APK
   ```
   Rebuilding (`./gradlew assembleDebug`) is the recommended path — the assets
   are versioned together with the feature manifest.

## Privacy

**Everything stays on the device.** Raw recordings, derived features, stages
and summaries live in app-private storage and Room; export is user-initiated
via SAF to a folder you choose. The only network code is the optional
TailBridge client, which talks **exclusively to the URL you configure** on your
own tailnet (plain HTTP over WireGuard, authenticated with your shared secret)
to download Garmin SpO₂ nights; nothing is sent anywhere. No analytics, crash
reporting or tracking of any kind.

## Current limitations

- **Placeholder models** — sleep stages are near-uniform priors until NSRR
  training lands (see above); summaries/HRV metrics are already real.
- **Parquet skipped** — exports are CSV/JSON/EDF+/zipped-CSV; see the decision
  note in `ExportManager`.
- **Modes A/B deferred** — Apple Watch / third-party app import routes are not
  implemented (plan: `plans/sleep-staging-architecture.md`).
- Sleep staging is not a medical device; for research/curiosity only.

## Testing

```bash
./gradlew testDebugUnitTest   # 186 JVM unit tests incl. an 8 h synthetic-night
                              # end-to-end regression (FullNightPipelineTest)
./gradlew lint                # Android lint
./gradlew assembleDebug       # debug APK

# Live end-to-end check against the real TailBridge (device on the tailnet):
KEY=... ./gradlew :app:connectedDebugAndroidTest \
  -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true \
  -PTAILBRIDGE_KEY="$KEY" \
  -Pandroid.testInstrumentationRunnerArguments.class=com.example.sploot.Spo2LiveSyncTest
```

> ⚠️ Without `leaveApksInstalledAfterRun` AGP **uninstalls the app after
> instrumented tests**, which deletes the Room database (Android auto-backup
> skips files > 25 MB). Always pass it on a device that holds real nights.

## 2026-11-01 — Shizuku snoop fetch: root cause & fix

On-device debugging showed the Shizuku fetch failure had two independent causes:

1. **Shizuku server not actually running.** The wireless-debugging-started
   `shizuku_server` process dies whenever the wireless debugging session drops
   (screen lock cycles, ANR dialogs). The manager UI can still show "started"
   stale. Sploot's "Shizuku is not running" message was truthful — restart
   Shizuku from its app (Step-by-step guide → Start) when this happens.
2. **SIGPIPE misclassified as a fetch failure** (the real code bug). On devices
   where `/data/misc/bluetooth/logs` is unreadable for uid shell (Samsung: all
   three direct paths return `ls: exit 1`), the fallback is `bugreportz -p` +
   streamed zip extraction. The extractor deliberately stops reading once the
   btsnoop entry is complete, which SIGPIPEs the upstream `cat` (exit 141).
   `SnoopAutoFetcher.fetchViaBugreportz` treated that as "stream ended early"
   and deleted a perfectly good capture. Exit 0/141/13 after a magic-verified
   extraction is now accepted as success; any other exit remains a failure.
   Regression-tested in `SnoopAutoFetchTest` against the exact on-device trace.

Verified end-to-end on the device (Galaxy, Shizuku 13.6): "Fetched 2976675
bytes via BUGREPORTZ (bugreport zip 11755520 B) — 14004 snoop records, 118 ATT
notifications". Shizuku server stayed alive and responsive throughout (no ANR).
No UserService/AIDL code runs inside Shizuku; fetching uses
`IShizukuService.newProcess` (streamed stdout, background stderr drain).

## 2026-11-13 — Phase 13: dreamlike, quiet, koala-adjacent redesign

Taste-level pass. The koala retreats; its world steps forward.

- **Icon**: the shape IS the koala head — flat minimal silhouette with
  closed sleeping eyes, keyed to full transparency (adaptive background
  `#00000000`, head at 60% of the 108 dp canvas inside the safe zone;
  legacy webps are RGBA head-only). Keying: flood-fill from the image
  borders + soft edge ramp + un-premultiply → no white halo at any size.
  See `tools/branding/README.md` for regeneration.
- **In-app art**: the single koala presence is a ~10%-alpha ghost head in
  the Home header. The three literal koala webps are gone. Empty states
  use a hand-authored eucalypt-sprig vector; the Home header is a
  misty-eucalypt/moonlight watercolor wash that fades into the surface.
- **UI**: Home header is airy typography over the wash (no banner card);
  Dashboard is an editorial flow — borderless hero hypnogram, floating
  quiet metrics ("asleep 7h 12m"), one soft stage proportion bar instead
  of four cards, tonal-wash night rows; bottom nav is transparent with
  lowercase labels and a soft dot as the only active indication;
  hypnogram lost its gridlines (faint baseline only) and softened its
  bands. Copy is quiet lowercase throughout ("last night", "sleep well").
- No functional changes; 151 unit tests, lint, assembleDebug, installDebug
  all green.

## 2026-11-13 — Sensor-first morning capture & clear download UX
- Fixed "Capture last night" doing nothing: `MorningCaptureCoordinator.captureNow()`
  now pulls the Polar sensor's offline recordings FIRST and only falls back to
  the Shizuku btsnoop pipeline; `maybeAutoCapture` also runs the sensor pull
  regardless of the auto-capture toggle.
- Home screen: one "Last night's sleep" card that shows the device by NAME
  (persisted in DataStore alongside its id, refreshed on scan/pair), the live
  download steps (connecting / downloading <date> night / processing), and a
  single "Try again" button that only appears after a failure. Automatic
  download triggers whenever the sensor connects (once per connection session,
  skipped while a recording is active). The old duplicate "Capture last night"
  button, always-visible "Import btsnoop log" button and separate auto-capture
  status card are gone (btsnoop import remains as a failure-path fallback).

## 2026-11-13 (b) — Background morning download with progress notification
- New `MorningDownloadService` (`connectedDevice` foreground service): the
  previous-night download from the sensor now runs in the foreground service
  with a partial wakelock, so leaving the app does not interrupt it. It shows
  a live progress notification ("Downloading last night… — <step>") and, on
  completion, either clears it in favor of the existing "Good morning" summary
  notification (night processed) or posts its own final notice
  ("✓ no new nights…" / failure reason).
- Home's auto-download-on-connect and "Try again" now start this service
  instead of an app-scope coroutine.
- Concurrent capture triggers (app-open auto capture, connect trigger,
  service, manual retry) are serialized with the coordinator mutex;
  overlapping callers no-op with a clear status instead of double-pulling.

## 2026-11-14 — Raw-IBI staging engine (sploot-ibi-cnn) shipped as default
- sleep²-style CNN+BiGRU on raw 2 Hz IBI (`assets/models/sploot-ibi-cnn.onnx`), trained on 1,106 PhysioNet nights (HMC + CinC Challenge-2018), wake-calibrated (bias 1.25).
- Validated against sleep² hypnograms digitized from diary screenshots (7 nights): acc 81.7%, κ 0.736 (heuristic baseline: 31%, κ 0.03).
- New: `IbiSequencePreprocessor` (parity golden test vs `ml_pipeline/ibi_seq.py`), `OnnxIbiEngine`, `SleepStagingEngine.stageRawIbi`, Settings default engine switch.
- Deferred: fine-tune on the user's own PPI nights once more parallel Sploot+sleep² nights are collected.

## 2026-12-01 — Garmin SpO₂ overnight curve via TailBridge
- New `tailbridge/` package: `TailBridgeClient` (HttpURLConnection, `X-App-Auth`), `Spo2NightParser`,
  `Spo2StatsCalculator` (ODI-4, time < 90 %, median, confidence share), `Spo2Repository`,
  `Spo2SyncCoordinator` (discovery → fetch-only-missing, 3 h not-found cache, never re-fetches a
  stored night) and `Spo2SyncWorker` (24 h, CONNECTED + battery-not-low).
- Room v1→v2: `spo2_nights` table (one row per wake-up date, samples as compact JSON). Migration
  verified on device with all 23 nights / 517 k intervals intact.
- Night detail: **Oxygen (SpO₂)** card with `Spo2Chart` (80–100 % axis, below-90 band, dashed mean,
  gap splitting, scrub) + stats. Settings: **Garmin SpO₂ (TailBridge)** card (URL, key, auto-sync,
  Test connection, Sync now). App-open sync + WorkManager period; backfills the last 14 days when
  the bridge becomes reachable.
- Manifest: `INTERNET`/`ACCESS_NETWORK_STATE`; cleartext permitted via `network_security_config`
  (bridge is plain HTTP on the WireGuard tailnet).
- Tail side (separate repo): `fetch_data.py` now extracts the per-minute series from
  `get_sleep_data` (`spo2_night`), plus `--backfill-spo2`; proxy and bridge serve
  `GET /api/v1/spo2/night?date=` and `GET /api/v1/spo2/nights?start_date=&end_date=`.
- Tests: +14 JVM (parser, stats incl. the real 310-sample 2026-12-01 night) → 186 total; on-device
  `Spo2LiveSyncTest` passes against the live bridge (310 samples, avg 94.0, lowest 83).

## 2026-12-06 — Start-of-night HRV spike fix + summary backfill
- Root cause: rMSSD (night summary **and** the HRV chart curve) formed successive
  differences between *timestamp-adjacent* beats of the artifact-filtered series. When the
  filter removes a beat, the remaining neighbours are ≥2 beats apart and their diff encodes the
  dropped beat, not autonomic modulation. Sleep onset (steep HR fall) rejects the most beats, so
  the error clustered at the chart's left edge; the chart also emitted a point after only 3 beats
  (a "5-min rMSSD" over 1–2 diffs). `SimpleLineChart` auto-scales to max, so one spike flattened
  the whole night.
- `SummaryCalculator.successiveDiffs`: a pair counts only when the beat spacing is within
  `[1/1.5, 1.5] × prev.intervalMs` (no beat dropped between them); duplicate timestamps are
  dropped. Reused by `rmssd()` and the new `rollingRmssdCurve` so headline and curve agree.
- `rollingRmssdCurve` (replaces the private `NightDetailViewModel.rollingRmssd`): emits only once
  the window holds ≥2 min **and** ≥30 contiguous pairs; per-window |diff| > 4σ clamped so a
  residual ectopic cannot dominate a squared statistic.
- Backfill for past nights: raw intervals were always stored verbatim, so
  `SessionRepository.recomputeLegacySummaries()` (oldest first) re-derives every summary, its
  `daily_baselines` row and recovery score. Runs once per install at app start (DataStore flag
  `summaries_rmssd_backfilled_v1`), before the morning capture. SDNN is unchanged (not a
  difference statistic).
- Tests: +8 JVM (gap after steep onset, duplicate timestamps, warm-up gate, ectopic clamp,
  mid-night gap, backfill correctness + idempotency) → 194 total. ADR recorded in the graph.
