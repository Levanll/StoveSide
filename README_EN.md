# StoveSide

**Multi-timer cooking companion · Per-step notes · Every batch tracked ｜ Android, offline-first**

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-7F52FF?style=flat-square&logo=kotlin)](https://kotlinlang.org/)
[![Compose](https://img.shields.io/badge/Compose-BOM%202024.06-4285F4?style=flat-square&logo=jetpackcompose)](https://developer.android.com/jetpack/compose)
[![Room](https://img.shields.io/badge/Room-2.6.1-3DDC84?style=flat-square)](https://developer.android.com/training/data-storage/room)
[![minSdk](https://img.shields.io/badge/minSdk-24-3DDC84?style=flat-square&logo=android)](https://developer.android.com/about/versions/nougat)
[![APK](https://img.shields.io/badge/APK-10.1%20MiB-success?style=flat-square)](https://github.com/Levanll/StoveSide/releases/latest)
[![i18n](https://img.shields.io/badge/i18n-%E4%B8%AD%E6%96%87%20%7C%20English-C96F4A?style=flat-square)](#)

> **Original-package stable 1.0.12 (versionCode 13) is released.** The original `cn.levanll.stoveside` package and official signer are retained (independently verified across API 24–34). An isolated Android 14 synthetic fixture passed a same-UID in-place upgrade from 1.0.11 to 1.0.12, retaining two recipes, three recipe steps, two cooking sessions (including archived), three cooking steps, preferences, archive file, schema and sequences. One cooking-note edit persisted after restart. No real user data was used. [Original-signed upgrade acceptance](https://github.com/Levanll/StoveSide/actions/runs/53130142705). Install over the original app; do not uninstall or clear data. Separate Next installations are not migrated automatically. No guarantee for all devices, arbitrary recovery, actual alarm delivery or stopping, online update, download or installer success. The in-app update path with APK verification is limited to Android 14 (API 34). On other Android versions, manually update in place only after the local update state is settled; if a previous update is unconfirmed, do not install again, uninstall or clear data. Download from the [official Release](https://github.com/Levanll/StoveSide/releases/tag/v1.0.12) and verify against `SHA256SUMS`.

[中文](README.md) ｜ **English** ｜ **[Website](https://levanll.github.io/StoveSide/en/)** ｜ [Releases](https://github.com/Levanll/StoveSide/releases)

![StoveSide](docs/images/hero-banner-en.png)

---

## The 10-second version

A **kitchen timer for Android** — but it does not remember recipes. It remembers *which pot is at which step, right now*.

Split a dish into timed steps, then start a **cooking session** for each time you actually cook. **With several pots going, every step runs its own clock** and alerts you when it is done. The note you scribble — "heat was too high this time" — stays with *this* run and never pollutes the recipe. Cooking the same dish three times tonight? Start three sessions: **each advances and records independently**.

Recipes and cooking records are stored in a local Room database. **No account or app-provided cloud sync.** Android may back up or transfer app data depending on your device and settings. Before moving devices, finish active cooking and reminders, manually export JSON and retain the old data. Review a supported backup before confirming restoration on the new device; not every version, device or data shape is guaranteed to restore.

---

## What it solves

| | Feature | What it does | Why it matters |
|---|---|---|---|
| ⏱ | Parallel timers | Many flows at once, each step timed independently | See the remaining time for soup (40 min), fish (8 min), and stir-fry (3 min) together |
| 📝 | Step notes | Every node takes a note; the session copy is editable | Heat level, substitutions, "two minutes less next time" — recorded on the spot |
| 🍲 | Batch tracking | One recipe, many live sessions, fully isolated | Two pots or repeated trials never bleed progress into each other |
| 📋 | Paste-to-steps | Paste recipe text, get editable steps with durations | No retyping line by line |
| 🧾 | Responsive recipe cards | Full-width titles and notes; compact, wrapping actions on narrow screens or with larger text | Keep View steps, start cooking and delete accessible without squeezing the title; search, read-only step overview and existing action behavior remain |
| 🗑️ | Cooking session deletion confirmation | Selected Run ID, permanent removal scope and reminder caveat | Cancel / Back do not delete; compact displays can scroll the whole dialog |
| 🌏 | Bilingual | UI and copy in Chinese and English, persisted | Switch on one device without reinstalling; restored on next launch |
| 💾 | Export / import | Single-file JSON export; supported backups can be reviewed and explicitly replace data, not merge | Keep your own data records and understand the restore scope and risk |
| 🔄 | In-app update | Android 14 (API 34) provides manual check, verified download and system installer entry, subject to permission and active-task state; other Android versions use the original same-signer APK for manual in-place update | The full live flow is not accepted for v1.0.12; manually download the official APK. Do not install again if update state is unconfirmed |

> Alerts may be delayed or missed if you force-stop the app, restart the phone, disable notifications, or have battery restrictions enabled. Reopening the app lets you check timer status but cannot deliver a missed alert on time. Do not rely on the timer alone to watch the stove.

---

## Quick start

### 1. Install

From the [v1.0.12 stable release](https://github.com/Levanll/StoveSide/releases/tag/v1.0.12), download [`StoveSide-1.0.12.apk`](https://github.com/Levanll/StoveSide/releases/download/v1.0.12/StoveSide-1.0.12.apk) (10,574,849 bytes) and [`SHA256SUMS`](https://github.com/Levanll/StoveSide/releases/download/v1.0.12/SHA256SUMS). Verify SHA-256 and allow installation as required by Android. Install over the original app; do not uninstall or clear data. Separate Next installations are not automatically migrated.

APK SHA-256: `55b1090d2fa25ab872b12c33ff81473f20942f6d5bd0bd223b98dd2c23f59e7f`

### 2. Create a recipe

Open **Recipes** → `+ New recipe`. You can paste a whole recipe, tap **Preview** to see the parsed steps and durations, then tap **Use N steps**.

In **Recipes**, read full-width titles and notes on existing cards. Use **View steps** for the read-only overview, or the existing start cooking and delete actions. The actions arrange compactly or wrap on narrow screens or with larger text. v1.0.11 isolated Android 14 debug builds completed 442 synthetic visual and interaction stages across five display profiles and both languages; this does not cover every phone or every screen of the signed build.

In Cooking, deleting a cooking session requires an explicit confirmation that identifies the selected Run ID. The session and its steps and notes are permanently removed; the recipe is kept. Cancel or Back does not submit deletion, and page changes, activity recreation or changes to the selected run or its steps retire stale confirmation. On narrow screens, or compact screens with larger text, the dialog scrolls as a whole, preserving natural text size and distinct Cancel/Delete controls. Successful deletion only requests stopping that session’s reminders; stopping is not guaranteed, so check them yourself. The [isolated normal-layout route passed 58/58 synthetic stages](https://github.com/Levanll/StoveSide/actions/runs/53122975254), including explicit deletion of the selected session and preservation of other data. The [bilingual five-profile V7 route](https://github.com/Levanll/StoveSide/actions/runs/53119140794) reached 123/131 (FINAL_SETUP) but its overall result remains HOLD before final deletion; these are separate debug proofs, not one complete matrix or all signed-build screens.

### 3. Light the stove

Go to **Cooking** and tap a recipe pill at the top (or ▶ on a card). Every tap creates a **new session** with an increasing number (`Braised pork #1`, `#2`).

### 4. While cooking

- ▶ starts the step timer, ⏸ pauses, `+1'` adds a minute, ✓ marks it done and lights up the next step
- Tap the note line under any step to record what happened this run
- While timers run, the notification can display remaining time; due alerts depend on notification permission, system limits and the selected alert mode

### Requirements

- Android 7.0 (API 24) or newer
- About 10.1 MiB; everyday cooking works offline. Manual update checks/downloads on Android 14 (API 34) need a network. Other Android versions can open official releases and update manually when the local update state is settled.

---

## Screenshots

> Historical Android 14 emulator examples, not new v1.0.12 screenshots or a new verification of every screen.

| Cooking · parallel timers | Recipes · template vs session |
|---|---|
| ![Cooking](docs/images/en/cooks.png) | ![Recipes](docs/images/en/recipes.png) |
| *Tomato beef stew #1 and Braised pork belly #1 advance together, each counting down on its own* | *The same recipe can be started repeatedly; each session stays isolated* |

| Step notes · how this run went | Settings · language / data / updates |
|---|---|
| ![Note](docs/images/en/note.png) | ![Settings](docs/images/en/settings.png) |
| *Tap under any step to note this run; the note stays with this session only* | *Language, export/import and update entry live here; see the supported scope below* |

---

## Capabilities

| Capability | Detail |
|---|---|
| Parallel flows | Multiple independent timed flows, one scheduler loop |
| Wall-clock timing | Deadlines are saved in the database. When you reopen the app, it recalculates the remaining time from the saved deadline |
| Due alerts | When alerts are available, choose ringing with vibration, vibration only, or notifications only |
| Two-level notes | Template default plus session override; session edits never write back |
| Text parsing | Chinese numerals, `1.5 hours`, `一个半小时`, `90 seconds`, `1h` all recognized |
| Bilingual switch | Takes effect immediately, persists to disk, restored on cold start |
| Backup | Single JSON file; supported backups require confirmed replacement (an explicitly empty backup can clear data), not merge. Restore is held during active cooking or reminders. A pre-restore archive is created; if failure or outcome is unconfirmed, retain it, restart and verify rather than blindly retry |
| In-app update | The check/download/install path with APK verification is limited to Android 14 (API 34). Manually checks GitHub Releases, verifies the downloaded original package ID, signer, version and file, then requires explicit user authorization to install via Android. Active timers, reminders, data operations or unsettled state may block it; other Android versions use a manual original same-signer APK in-place update (do not install again, uninstall or clear data if the update is unconfirmed). This release has not passed the actual live update flow |

---

## Why template + session

This is the foundation. If two dishes shared one set of step states they would trample each other; if editing a template rewrote history, "traceable" would be meaningless.

```
Recipe ──< Step            (the template: how this dish should be made)
Recipe ──< Cook ──< CookStep (the session: how this run actually went)
```

| | Answers | Who edits it |
|---|---|---|
| Recipe / Step | How the dish **should** be made | While editing the recipe |
| Cook / CookStep | How this run **actually** went | Every action after lighting the stove |
| Notes | Experience on the template, adjustments on the session | Session edits never write back |

---

## Project layout

```
cooking-timer/
├─ app/src/main/java/cn/levanll/stoveside/
│  ├─ data/       Room entities, DAOs, database, repository
│  ├─ domain/     time formatting, recipe text parser
│  ├─ service/    foreground timer service, notifications
│  ├─ backup/     export/import, snapshot rollback
│  ├─ update/     Android 14 (API 34) in-app update and installer entry
│  ├─ i18n/       Chinese and English strings
│  └─ ui/         Compose screens and theme
├─ docs/          GitHub Pages site and screenshots
└─ scripts/       build, release, snapshot and icon scripts
```

---

## Tech stack

| Item | Detail |
|---|---|
| Language | Kotlin 1.9.24 |
| UI | Jetpack Compose (Material 3, Compose BOM 2024.06) |
| Storage | Room 2.6.1 + KSP |
| Concurrency | Coroutines + StateFlow, single tick loop |
| Serialization | Gson (backup format) |
| Package | `cn.levanll.stoveside` |
| minSdk / targetSdk | 24 / 34 |
| Original-package stable release | 1.0.12 (versionCode 13, original official signer) |

## Build from source

The repo ships `scripts/build.ps1` (defaults to `assembleRelease`):

```powershell
./scripts/build.ps1 -Task assembleDebug

# or directly
gradle assembleRelease
```

`assembleRelease` produces `app-release-unsigned.apk`; Gradle does not read official signing material. An unsigned release APK must not be installed or published. `assembleDebug` is for development testing only. Official signing and publication require a separate controlled, reviewed process; the old automated publisher is disabled.

---

## Privacy at a glance

| Item | This project |
|---|---|
| Account | None |
| Where data lives | Local Room database on the device |
| Network | Manual update checks and downloads on Android 14 (API 34) may contact GitHub and allowed asset hosts; the official releases page opens in the browser at the user's request. Everyday cooking needs no network; recipes and cooking history are not sent |
| Uploads | The app does not upload recipes or cooking records; system backup or device-to-device transfer depends on the device and Android settings ([official documentation](https://developer.android.com/identity/data/autobackup)) |
| Permissions | Notifications, vibration, network, install unknown apps |

---

## Changelog

See [CHANGELOG.md](CHANGELOG.md) and the [1.0.12 release notes](notes/v1.0.12.md).

## Docs

- [Design](docs/设计方案.md) — data model, timer scheduling, parsing strategy
- [Screen spec](docs/页面规格.md) — information hierarchy and interaction rules
- [Delivery report](docs/交付报告.md) — release results and review fixes
- [Security](SECURITY.md) — reporting and release scrubbing

## Contributing

Bugs and ideas go to [Issues](https://github.com/Levanll/StoveSide/issues). Please include Android version, device model, reproduction steps, expected and actual behaviour.

## License

MIT © 2026 Levanll. See [LICENSE](LICENSE).