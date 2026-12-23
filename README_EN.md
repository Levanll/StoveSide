# StoveSide Next

> **Separate development branch `next`, not a release channel.** For development and synthetic testing only. The application ID is `cn.levanll.stoveside.next` (debug builds add `.debug`); it is separate from legacy `cn.levanll.stoveside`. Keep the legacy app and data; there is no automatic migration.

- There is no official Next APK. Independent production signing and the update channel are not configured or verified. Debug APKs are not official upgrades.
- Next requests that Android disable automatic backups and excludes all app data in cloud-backup and device-transfer rules. Devices that honor these rules will not automatically restore recipes, cooking records or settings after reinstalling or moving devices; manufacturer transfer behavior may vary. This does not delete existing local data. In-app import and full restore are unavailable; data copies and recipe-template exports are not verified recovery backups. Keep the legacy app and existing data.
- The legacy publishing, release-asset modification, manual legacy-emulator QA and build-helper scripts are disabled on this branch. Do not follow the legacy publishing flow.
- Development verification uses Next-only read-permission GitHub Actions and separately reviewed isolated synthetic tests. The default branch, legacy releases, and website are unchanged.

[中文](README.md) ｜ [Legacy documentation (main)](https://github.com/Levanll/StoveSide/blob/main/README_EN.md)

**Local development:** JDK 17, Gradle 8.9 and Android SDK 34. Debug validation only; no signing, publication or legacy migration:

```sh
gradle --no-daemon --stacktrace :app:compileDebugKotlin :app:testDebugUnitTest
```

Never rely on a timer alone to supervise a stove. Android restrictions can delay or prevent reminders.
