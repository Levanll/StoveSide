# StoveSide Next

> **Separate Next candidate v1.0.8 (versionCode 9), pending independent signing and installation verification before release.** The application ID is `cn.levanll.stoveside.next` (debug builds add `.debug`); it is separate from legacy `cn.levanll.stoveside`. Keep the legacy app and data; there is no automatic migration.

- The planned distinct tag is `next-v1.0.8` with `StoveSide-Next-1.0.8.apk`; it will not replace the legacy latest release. Install manually only after a signed and independently verified APK is published under that tag. In-app updates remain unavailable. Do not install debug or unsigned packages.
- Next requests that Android disable automatic backups and excludes all app data in cloud-backup and device-transfer rules. Devices that honor these rules will not automatically restore recipes, cooking records or settings after reinstalling or moving devices; manufacturer transfer behavior may vary. This does not delete existing local data. In-app import and full restore are unavailable; data copies and recipe-template exports are not verified recovery backups. Keep the legacy app and existing data.
- The legacy publishing, release-asset modification, manual legacy-emulator QA and build-helper scripts are disabled on this branch. Do not follow the legacy publishing flow.
- Development verification uses Next-only read-permission GitHub Actions and separately reviewed isolated synthetic tests. The default branch, legacy releases, and website are unchanged.

[中文](README.md) ｜ [Legacy documentation (main)](https://github.com/Levanll/StoveSide/blob/main/README_EN.md)

**Local development:** JDK 17, Gradle 8.9 and Android SDK 34. For everyday development, debug validation only; no signing, publication or legacy migration. CI additionally builds an unsigned release APK to verify package identity; it is not publishable:

```sh
gradle --no-daemon --stacktrace :app:compileDebugKotlin :app:testDebugUnitTest
```

Never rely on a timer alone to supervise a stove. Android restrictions can delay or prevent reminders.
