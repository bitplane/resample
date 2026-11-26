# Resample

Audio editor for Android, `net.bitplane.android.resample`.

- `app/` - the app.
- `docs/design.md` - what it's for and how it works.
- `scratchpad/` - scratch space. Not committed.
- `tools/` - fixture generation, the remote build script, and the translations tool.
- `translations/` - every language but English, as data. See `translations/README.md`.
- `buildSrc/` - the build's own code: the task that makes resources from translations.
- `build-env/` - local JDK, SDK and Gradle home. Not committed. `. build-env/env.sh` to use it.
- `RELEASING.md` - how releases work.

## Building

Not on the laptop: a local Gradle build ran it out of memory. Build on brett instead:

```sh
tools/remote-build.sh lintDebug assembleDebug assembleRelease
```

This copies the tree to `gaz@brett:/home/gaz/src/resample` (`BUILD_HOST` and `BUILD_DIR` override
it), runs `./gradlew` there, and copies `app/build/outputs` and `app/build/reports` back.

The remote needs its own `build-env/` and `local.properties`; the copy leaves them alone. To set
them up, copy these from the laptop's `build-env/`:

- `jdk/` - Temurin 21.
- `sdk/` - `cmdline-tools`, `platform-tools`, `licenses`, build-tools 36.0.0 and 37.0.0, and
  platforms android-36, android-37.0 and android-37.2.

Then make empty `gradle-home/` and `android-home/`, and write `build-env/env.sh`:

```sh
B=/home/gaz/src/resample/build-env
export JAVA_HOME=$B/jdk ANDROID_HOME=$B/sdk ANDROID_SDK_ROOT=$B/sdk ANDROID_USER_HOME=$B/android-home GRADLE_USER_HOME=$B/gradle-home
export PATH=$B/jdk/bin:$B/sdk/cmdline-tools/latest/bin:$B/sdk/platform-tools:$PATH
```

and `local.properties`:

```properties
sdk.dir=/home/gaz/src/resample/build-env/sdk
```

Tests on the phone (the platform's codecs can't be tested on the JVM): build on brett, then
install and run from wherever the phone is connected.

```sh
tools/remote-build.sh assembleDebug assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w net.bitplane.android.resample.test/androidx.test.runner.AndroidJUnitRunner
```
