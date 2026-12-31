# CLAUDE.md

Mood Sampler (`dev.russell.moodsampler`): an Android app (Kotlin, Jetpack Compose / Material 3, single `app` module) for random **experience sampling**. It prompts the user at random moments during waking hours and records a quick mood/activity capture. `README.md` has the feature list, setup and pixi tasks, the data model and a manual verification checklist. The shared change → emulator → push → release loop, versioning and signing rules are in `~/Code/android/CLAUDE.md`.

## Commands

`pixi run check` is what CI runs (lint + unit tests). Other tasks: README's "Building" section or `pixi task list`. The Gradle wrapper pins 8.11.1; pixi supplies JDK 21.

Single test: `./gradlew testDebugUnitTest --tests 'dev.russell.moodsampler.scheduling.ScheduleGeneratorTest'` (append `.methodName` for one method). Instrumented (`pixi run connected-test`: DAO, migrations, backup import): `./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=dev.russell.moodsampler.data.MigrationTest`.

The debug build (`.debug` appId) adds "fire test prompt in 10 s" and "seed 30 days of fake data" buttons on Home (`BuildConfig.DEBUG`). The base `versionName` lives in `app/build.gradle.kts`.

## Architecture

- **Manual DI**: `AppGraph` builds every repository and service once, in `MoodSamplerApp`. Code reaches it through `context.appGraph`. There is no Hilt or Koin; to add a service, wire it in `AppGraph`.
- **UI**: `ui/<feature>/` pairs each `*Screen.kt` with a `*ViewModel.kt`. Navigation lives in `ui/AppNav.kt`. The capture form (`ui/capture/CaptureForm.kt`) is shared by new captures and History edits (`EditSampleScreen`).
- **Design**: a fixed "warm journal" look, set in `ui/theme/Theme.kt` (paper/ink palettes, Fraunces + Figtree) with shared pieces in `ui/components/Journal.kt`. Build screens from those rather than stock `Card`, `FilterChip` or segmented buttons. Measure colors and the per-value ramps live in `MoodChartColors`; re-run a CVD check if you change the chart hues. The app is edge-to-edge: `AppNav` pads only the bottom, so each top-level screen applies `statusBarsPadding()` itself. The UI uses `moodWash` to tint a page by valence, and on the capture form only after the valence is picked, so it can't lead the answer.
- **Scheduling** (`scheduling/`) is the core of the app:
  - `ScheduleGenerator` is pure. It splits the waking span into N equal windows and draws one uniform-random time in each, at least the minimum gap apart and clear of prompts already on the schedule (so a mid-day redraw can't land next to one just shown). Unit tests cover it.
  - `PromptScheduler` handles AlarmManager orchestration. Only the **next** PENDING prompt has an alarm, plus one expiry alarm per live notification. Every entry point (app launch, alarm, boot, time/zone change, settings change) funnels into the idempotent, mutex-guarded `ensureScheduled()`, which keeps about 2 days of rows in `scheduled_prompt`. There is no WorkManager and no background job.
  - `AlarmReceiver` dispatches PROMPT / EXPIRE / SNOOZE / RESHOW / SKIP intents to the scheduler. `BootReceiver` re-arms after a reboot or app update.
  - Prompt lifecycle: PENDING → NOTIFIED → ANSWERED / MISSED, or CANCELLED. Expired and skipped prompts become MISSED, and skips also store a `skipReason`. A deleted answer becomes CANCELLED, and so does a prompt that came due but was never delivered (notifications off, or a past PENDING row in a restored backup), with `skipReason = "undelivered"`. One way back: an answer started before the expiry may be saved within `AnswerWindow.GRACE_MS` after it, which turns an expired (never a skipped) MISSED row into ANSWERED. `CaptureViewModel` keeps the start time in saved state, so this holds after process death too.
- **Sampling days are not calendar days.** If the end time is earlier than the start time, the day runs past midnight. Use `SamplingConfig.samplingDayFor` whenever you group by day (stats, charts, CSV, History).
- **Time zones**: always use `DeviceClock`, which re-reads the system zone on every call, never `Clock.systemDefaultZone()`. Prompts are stored as instants. When the zone changes, `ensureScheduled` redraws the future schedule.
- **Insights is gated** (`ui/dashboard/InsightsGate.kt`): locked → guessing → open. The stored `InsightsReveal` in settings (also in the backup) is what opens it, once. Nothing on the locked or guessing page may hint at the results.
- **Never show upcoming prompt times in the UI.** Anticipation biases the sampling.
- **Data** (`data/`): Room (`data/db/`), DataStore settings (`data/settings/`), `CsvExporter`, JSON backup/restore (`data/backup/`) and `PhotoStore` (photos live in `filesDir`; the sample stores only the file name). Suggestions: a one-shot foreground location fix feeds `PlaceMatcher` (`data/location/`), which suggests a place from nearby past answers; a few-second BLE scan's salted device hashes feed `CompanyMatcher` (`data/bluetooth/`), which suggests company the same way. `OnboardingGate` stops any scheduling until onboarding finishes.
- **Claude capture assist** (`data/claude/`): `CaptureAssistant` sends the narration (the sample's `note`), photo and option labels to the Anthropic API through the official Java SDK (`ClaudeClient`, structured output) and maps the reply onto category ids, adding new options via `CategoryRepository.findOrAdd`. Prompt text, schema and reply cleanup are pure in `AssistPrompt` (unit-tested). Claude fills place, activities, company, pain types and emotions (at most 3), but never sets valence, energy or the pain number. The API key lives in its own DataStore (`ClaudeKeyStore`), excluded from the JSON backup and from Android backup (`res/xml/data_extraction_rules.xml`).

## Database changes

- The schema version is `AppDatabase.VERSION`, currently 10. Keep the README's "Data" section in step with it.
- Migrations live in `data/db/Migrations.kt`. They are explicit, and there is **no destructive fallback**. A new migration must be registered in `AppDatabase.build`'s `addMigrations(...)`.
- KSP exports schemas to `app/schemas/`. Commit the new `N.json`, because `MigrationTest` also uses these files as fixtures. Add a `MigrationTest` case for each migration.
- A schema or default-category change usually also needs updates to:
  - `BackupModels`: DTOs and the `schemaVersion` handling for older backups
  - `CsvExporter`, plus the README's CSV column list and the column count in checklist step 7
  - `DebugSeeder`
