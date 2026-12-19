# LokaSleep

LokaSleep for Android plays audio from a shared or pasted YouTube video or playlist link. It supports screen-off playback, track selection, a sleep timer from 1 to 150 minutes, and resuming the last track and position. Choose English or German at first launch or from Settings.

## Download

Get the signed APK from [GitHub Releases](https://github.com/lokawolf/lokasleep-android/releases). LokaSleep requires Android 9 or later and an ARM device. The public app has its own signing identity and installs alongside earlier private LokaSleep test builds. It starts with its own local playback history.

## Build

Use JDK 17 or later, Android SDK Platform 36, and Android Build Tools 35.0.0. Set ANDROID_HOME and JAVA_HOME. From the repository directory run `sh ./gradlew :app:assembleRelease` on macOS or Linux, or `gradlew.bat :app:assembleRelease` on Windows. The Gradle wrapper obtains the pinned Gradle distribution and dependencies. The release task produces an unsigned APK under `app/build/outputs/apk/release`.

## Sources and network use

The app's own source is GPL-3.0-or-later. See [the license](LICENSE.txt), [runtime sources and build recipes](RUNTIME-SOURCES.md), and [third-party notices](app/src/main/assets/THIRD_PARTY_NOTICES.txt).

LokaSleep uses an unofficial YouTube integration. After you confirm playback, it contacts YouTube and the relevant media servers. Use the app only for content and access you are allowed to use under applicable law and the service terms. Availability may change. The app keeps the last playback position on the device.
