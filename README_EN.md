# StoveSide

**Multi-timer cooking companion · Per-step notes · Every batch tracked ｜ Android, offline-first**

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-7F52FF?style=flat-square&logo=kotlin)](https://kotlinlang.org/)
[![Compose](https://img.shields.io/badge/Compose-BOM%202024.06-4285F4?style=flat-square&logo=jetpackcompose)](https://developer.android.com/jetpack/compose)
[![Room](https://img.shields.io/badge/Room-2.6.1-3DDC84?style=flat-square)](https://developer.android.com/training/data-storage/room)
[![minSdk](https://img.shields.io/badge/minSdk-24-3DDC84?style=flat-square&logo=android)](https://developer.android.com/about/versions/nougat)
[![APK](https://img.shields.io/badge/APK-10.1%20MiB-success?style=flat-square)](https://github.com/Levanll/StoveSide/releases/latest)
[![i18n](https://img.shields.io/badge/i18n-%E4%B8%AD%E6%96%87%20%7C%20English-C96F4A?style=flat-square)](#)

> **Original-package stable 1.0.10 (versionCode 11) is released.** The original `cn.levanll.stoveside` package and official signer are retained. An isolated Android 14 synthetic fixture passed same-UID in-place upgrade from 1.0.7 to 1.0.10, data retention, one cooking-note edit and restart. Install over the original app; do not uninstall or clear data. Separate Next installations are not migrated automatically. No guarantee for all devices, arbitrary recovery, actual alarm delivery, online update, download or installer success. Download from the [official Release](https://github.com/Levanll/StoveSide/releases/tag/v1.0.10) and verify against `SHA256SUMS`.

[中文](README.md) ｜ **English** ｜ **[Website](https://levanll.github.io/StoveSide/en/)** ｜ [Releases](https://github.com/Levanll/StoveSide/releases)

![StoveSide](docs/images/hero-banner-en.png)

---

## The 10-second version

A **kitchen timer for Android** — but it does not remember recipes. It remembers *which pot is at which step, right now*.

Split a dish into timed steps, then start a **cooking session** for each time you actually cook. **With several pots going, every step runs its own clock** and alerts you when it is done. The note you scribble — "heat was too high this time" — stays with *this* run and never pollutes the recipe. Cooking the same dish three times tonight? Start three sessions: **each advances and records independently**.

Recipes and cooking records are stored in a local Room database. **No account or app-provided cloud sync.** Android may back up or transfer app data depending on your device and settings. For a move to a new phone, export a JSON backup and import it on the new device.

---

## What it solves

| | Feature | What it does | Why it matters |
|---|---|---|---|
| ⏱ | Parallel timers | Many flows at once, each step timed independently | See the remaining time for soup (40 min), fish (8 min), and stir-fry (3 min) together |
| 📝 | Step notes | Every node takes a note; the session copy is editable | Heat level, substitutions, "two minutes less next time" — recorded on the spot |
| 🍲 | Batch tracking | One recipe, many live sessions, fully isolated | Two pots or repeated trials never bleed progress into each other |
| 📋 | Paste-to-steps | Paste recipe text, get editable steps with durations | No retyping line by line |
| 🌏 | Bilingual | UI and copy in Chinese and English, persisted | Switch on one device without reinstalling; restored on next launch |
| 💾 | Export / import | One-file full backup, schema-versioned | Moving devices, reinstalling, rolling back |
| 🔄 | In-app update | Check, download, confirm to install | Upgrade without the Play Store |

---

## Quick start

### 1. Install

Download the latest APK from [Releases](https://github.com/Levanll/StoveSide/releases/latest) and allow "install from unknown sources".

### 2. Create a recipe

Open **Recipes** → `+ New recipe`. You can paste a whole recipe, tap **Preview** to see the parsed steps and durations, then tap **Use N steps**.

### 3. Light the stove

Go to **Cooking** and tap a recipe pill at the top (or ▶ on a card). Every tap creates a **new session** with an increasing number (`Braised pork #1`, `#2`).

### 4. While cooking

- ▶ starts the step timer, ⏸ pauses, `+1'` adds a minute, ✓ marks it done and lights up the next step
- Tap the note line under any step to record what happened this run
- While timers run, the notification shows the time left; when a step is due you get sound and vibration

### Requirements

- Android 7.0 (API 24) or newer
- About 10.1 MiB; works fully offline (only "Check for updates" needs the network)

---

## Screenshots

> Captured on a real Android 14 emulator build, no mockups.

| Cooking · parallel timers | Recipes · template vs session |
|---|---|
| ![Cooking](docs/images/en/cooks.png) | ![Recipes](docs/images/en/recipes.png) |
| *Tomato beef stew #1 and Braised pork belly #1 advance together, each counting down on its own* | *The same recipe can be started repeatedly; each session stays isolated* |

| Step notes · how this run went | Settings · language / data / updates |
|---|---|
| ![Note](docs/images/en/note.png) | ![Settings](docs/images/en/settings.png) |
| *Tap under any step to note this run; the note stays with this session only* | *Language, export/import and update checks all live here* |

---

## Capabilities

| Capability | Detail |
|---|---|
| Parallel flows | 5+ concurrent flows, one scheduler loop, never blocking |
| Wall-clock timing | Deadlines are saved in the database. When you reopen the app, it recalculates the remaining time from the saved deadline |
| Due alerts | When alerts are available, choose ringing with vibration, vibration only, or notifications only |
| Two-level notes | Template default plus session override; session edits never write back |
| Text parsing | Chinese numerals, `1.5 hours`, `一个半小时`, `90 seconds`, `1h` all recognized |
| Bilingual switch | Takes effect immediately, persists to disk, restored on cold start |
| Backup | Single JSON file; a snapshot is taken before import and restored on failure |
| In-app update | Reads GitHub Releases, downloads into app-private storage, installs only after confirmation |

> Alerts may be delayed or missed if you force-stop the app, restart the phone, disable notifications, or have battery restrictions enabled. Reopening the app lets you check timer status but cannot deliver a missed alert on time. Do not rely on the timer alone to watch the stove.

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
│  ├─ update/     in-app update and installer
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
| Original-package stable release | 1.0.10 (versionCode 11, original official signer) |

## Build from source

The repo ships `scripts/build.ps1` (defaults to `assembleRelease`):

```powershell
./scripts/build.ps1 -Task assembleDebug

# or directly
gradle assembleRelease
```

The build always produces `app-release-unsigned.apk` and Gradle does not read signing material. An unsigned APK must not be installed or published. Official signing and publication require a separate controlled, reviewed process; the old automated publisher is disabled.

---

## Privacy at a glance

| Item | This project |
|---|---|
| Account | None |
| Where data lives | Local Room database on the device |
| Network | Only "Check for updates", which calls the GitHub Releases API |
| Uploads | The app does not upload recipes or cooking records; system backup or device-to-device transfer depends on the device and Android settings ([official documentation](https://developer.android.com/identity/data/autobackup)) |
| Permissions | Notifications, vibration, network, install unknown apps |

---

## Changelog

See [CHANGELOG.md](CHANGELOG.md) and the [1.0.10 release notes](notes/v1.0.10.md).

## Docs

- [Design](docs/设计方案.md) — data model, timer scheduling, parsing strategy
- [Screen spec](docs/页面规格.md) — information hierarchy and interaction rules
- [Delivery report](docs/交付报告.md) — release results and review fixes
- [Security](SECURITY.md) — reporting and release scrubbing

## Contributing

Bugs and ideas go to [Issues](https://github.com/Levanll/StoveSide/issues). Please include Android version, device model, reproduction steps, expected and actual behaviour.

## License

MIT © 2026 Levanll. See [LICENSE](LICENSE).