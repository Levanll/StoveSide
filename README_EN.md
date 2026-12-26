# StoveSide Next

> **Next v1.0.9 candidate (versionCode 10), pending independent signing and same-package upgrade verification before release.** The published [Next v1.0.8 (versionCode 9)](https://github.com/Levanll/StoveSide/releases/tag/next-v1.0.8) and this candidate use `cn.levanll.stoveside.next` (debug adds `.debug`), separate from legacy `cn.levanll.stoveside`. Keep existing Next and legacy apps and data; do not uninstall to replace them.

- The planned distinct tag is `next-v1.0.9` with `StoveSide-Next-1.0.9.apk`; it will not replace the legacy latest release. Update manually only after a signed APK passes independent same-signer upgrade verification and is published under that tag. In-app updates remain unavailable. Do not install debug or unsigned packages.
- This candidate improves recipe creation: an explicit first-recipe action for an empty catalog and a fixed action outside the list for populated or filtered-empty catalogs. Synthetic debug QA passed in ordinary and compact layouts; signed upgrade verification is still pending.
- Next requests that Android disable automatic backups and excludes all app data in cloud-backup and device-transfer rules. Devices that honor these rules will not automatically restore recipes, cooking records or settings after reinstalling or moving devices; manufacturer transfer behavior may vary. This does not delete existing local data. In-app import and full restore are unavailable; data copies and recipe-template exports are not verified recovery backups. Keep the legacy app and existing data.
- The legacy publishing, release-asset modification, manual legacy-emulator QA and build-helper scripts are disabled on this branch. Do not follow the legacy publishing flow.
- Development verification uses Next-only read-permission GitHub Actions and separately reviewed isolated synthetic tests. The default branch, legacy releases, and website are unchanged.

[中文](README.md) ｜ [Legacy documentation (main)](https://github.com/Levanll/StoveSide/blob/main/README_EN.md)

**Local development:** JDK 17, Gradle 8.9 and Android SDK 34. For everyday development, debug validation only; no signing, publication or legacy migration. CI additionally builds an unsigned release APK to verify package identity; it is not publishable:

```sh
gradle --no-daemon --stacktrace :app:compileDebugKotlin :app:testDebugUnitTest
```

Never rely on a timer alone to supervise a stove. Android restrictions can delay or prevent reminders.
