# Recipe search device acceptance (debug only)

This fixture targets the PR #11 recipe-search screen. Tests must use synthetic
data in a freshly created, wiped Android 14/API 34 Google APIs x86_64 phone AVD
(ranchu/goldfish), not a physical device, personal debug app, restored snapshot,
or existing test-installation database. The in-guest hardware name identifies
an emulator type; verify acceleration on the host separately if required.
Disk writes are limited to this new
debug package's scratch install. Discard the whole AVD after a run; do not clear
or modify any personal install.

Compile only (JDK 17, Gradle 8.9 and Android SDK 34):

```sh
gradle --no-daemon :app:compileDebugAndroidTestKotlin :app:assembleDebug :app:assembleDebugAndroidTest
```

After separately verifying both debug APKs' package IDs, matching debug signer
and exact checkout SHA, install these two APKs on the fresh AVD. Use its
explicit serial for every ADB command. Wait until boot and package manager are
ready. For this AVD only, enable the software keyboard even if an emulated
hardware keyboard is present and pre-grant the debug app the usual Android
notification permission so the initial modal does not cover the UI:

```sh
adb -s "$SERIAL" shell settings put secure show_ime_with_hard_keyboard 1
adb -s "$SERIAL" shell pm grant cn.levanll.stoveside.debug android.permission.POST_NOTIFICATIONS
adb -s "$SERIAL" shell am instrument -w -r \
  -e class cn.levanll.stoveside.RecipeSearchDeviceTest \
  -e stoveSearchQaDisposable true \
  cn.levanll.stoveside.debug.test/androidx.test.runner.AndroidJUnitRunner
```

Require an actual reported OK (1 test), not just adb exit status. The fixture
taps the real search field and requires real IME insets; it checks matching by
notes with whitespace/case variation and results visible while the IME is
shown, and a distinct query matching a recipe name only. It tests literal no-match, clear, scroll to the initially off-screen
recipe, and verifies the sole resulting session belongs to that recipe and is
not timed. The test neither starts a step nor checks reminder delivery,
screen readers, physical keyboards or physical phones. If the soft keyboard
never appears, record a failed gate, not an assertion skip. A compile-only
job or a Robolectric result is not device/IME evidence.
