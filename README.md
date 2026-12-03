# ASL SDK

ASL (Android System Linux) lets an Android app install and run a Linux rootfs through PRoot. It is for Android and Flutter app developers who need a private, verified Linux environment inside their app.

## Quick start

This example adds ASL to another Flutter Android app. ASL requires Android API 26 or later, JDK 17, and Flutter 3.47 or later with Dart 3.13.5 or later.

1. Add the Android library modules in `android/settings.gradle.kts`. Replace the paths with where you checked out this SDK.

   ```kotlin
   include(":asl_core", ":asl_phone")
   project(":asl_core").projectDir = file("../asl-sdk/asl_core")
   project(":asl_phone").projectDir = file("../asl-sdk/asl_phone")
   ```

2. Add the Android dependencies in `android/app/build.gradle.kts`.

   ```kotlin
   dependencies {
       implementation(project(":asl_core"))
       implementation(project(":asl_phone")) // omit when you do not use the phone bridge
   }
   ```

3. Add the Flutter package in `pubspec.yaml` and fetch it.

   ```yaml
   dependencies:
     asl_flutter:
       path: ../asl-sdk/asl_flutter
   ```

   ```sh
   flutter pub get
   ```

4. Register one configuration from `Application.onCreate`, before Flutter starts. This is a minimal configuration; replace the paths and notification resources with files your rootfs provides.

   ```kotlin
   import android.app.Application
   import android.content.Context
   import android.content.Intent
   import com.zouriel.asl.core.AslConfig
   import com.zouriel.asl.core.KeepAliveNotificationConfig
   import com.zouriel.asl.flutter.AslFlutterPlugin

   class HostApplication : Application() {
       override fun onCreate() {
           super.onCreate()
           AslFlutterPlugin.registerHostConfig(
               AslConfig(
                   hostPackageName = packageName,
                   rootfsDirName = "linux",
                   installMarkerName = ".asl-installed",
                   loginProgram = "/bin/sh",
                   installCheckPaths = listOf("/bin/sh"),
                   execProgram = "/bin/sh",
                   runtimeStateDir = "etc/asl",
                   packageRepoUrl = null,
                   keepAlivePrefsName = "asl",
                   notification = KeepAliveNotificationConfig(
                       channelId = "asl", channelName = "ASL",
                       channelDescription = "Keeps ASL sessions running",
                       notificationId = 1,
                       title = { "ASL: $it session(s)" },
                       text = { "ASL is running" },
                       wakeActionLabel = { "Keep awake" },
                       specialUseSubtype = "Keeps user-requested Linux sessions running",
                       smallIconResId = R.drawable.ic_stat_asl,
                       launchIntent = { context: Context -> Intent(context, MainActivity::class.java) },
                   ),
               ),
           )
       }
   }
   ```

5. Declare the application and the special-use service subtype in your app manifest and build configuration. `asl_core` contributes the foreground-service permissions and service; your application supplies the placeholder and notification icon.

   ```xml
   <application android:name=".HostApplication" ... />
   ```

   ```kotlin
   defaultConfig {
       manifestPlaceholders["aslSpecialUseSubtype"] =
           "Keeps user-requested Linux sessions running"
   }
   ```

6. Install a rootfs, then ask ASL for the first command. The returned `AslCommand` is passed to your process or terminal code; ASL does not render a terminal.

   ```dart
   import 'package:asl_flutter/asl_flutter.dart';

   final asl = AslRuntime();
   await asl.configure();
   if (!await asl.isInstalled()) {
     await asl.install(
       url: Uri.parse('https://example.invalid/linux-rootfs.tar.xz'),
       sha256: 'replace-with-the-64-character-archive-sha256',
     );
   }
   final command = await asl.shellCommand();
   // Start command.executable with command.arguments, command.environment,
   // and command.workingDirectory using your terminal/process integration.
   ```

## How it works

`rootfs` means the Linux directory tree stored in your app’s private files directory. PRoot starts programs from that tree without root access.

```text
Flutter UI or Android host
          │
          ▼
      asl_flutter
          │ method channel
          ▼
       asl_core ── verifies and installs ──> private rootfs
          │
          └──> PRoot command ──> your terminal or process runner
```

`asl_core` installs, verifies, prepares, and creates commands. `asl_flutter` exposes that runtime to Flutter. `asl_phone` is optional and provides a local bridge for Android actions selected by the host.

## Threading

Register the host configuration once, before Flutter starts, and keep it identical for every caller. Runtime work runs away from Android’s main thread. Flutter method results and installation events return on the main thread. Phone handlers run on bridge worker threads; switch to the Android main thread before touching UI.

## Optional phone bridge

Add `asl_phone` only if your rootfs has a client for it and your app needs device actions. The host creates and starts `PhoneBridgeServer`, chooses the command handlers, and declares and requests every related Android permission. The SDK adds no phone, camera, location, Bluetooth, SMS, or similar permissions.

The server listens on `127.0.0.1`. Each start creates a fresh token and writes a mode-`0600` port/token file in the rootfs. Treat it as a local capability boundary and register only handlers your app can safely support.

## Native libraries

The SDK bundles PRoot support libraries for `arm64-v8a` and `x86_64`. Android packages the matching directory and `AslRuntime` uses `ApplicationInfo.nativeLibraryDir`, so the host app automatically selects the device ABI; hosts should not hardcode a library path or ABI. The rootfs must match that ABI: use an `aarch64` rootfs on `arm64-v8a`, and an `x86_64` rootfs on `x86_64` devices (including emulators and x86 Chromebooks).

`tool/native/fetch-termux-libs.sh` reproduces every shipped file exactly; its default verify mode prints `byte-identical` for all eight files. Use `--abi arm64-v8a`, `--abi x86_64`, or `--abi all` (the default), and add `--write` only to update bundled binaries. `AslRuntime` sets both `PROOT_LOADER` and `PROOT_TMP_DIR`, so PRoot’s compiled-in Termux loader path is unused. The x86_64 Termux package includes a `loader32`, but the SDK does not ship it: it is only for 32-bit guest binaries, not the supported 64-bit x86_64 rootfs. See [NOTICE](NOTICE) for package, source, checksum, and licence details.

## Development

Run the Flutter checks from the SDK checkout:

```sh
(cd asl_flutter && flutter analyze && flutter test)
tool/native/fetch-termux-libs.sh
```

The Android libraries are Gradle modules, not a standalone Gradle wrapper project. Run their unit tests from a host app that includes `:asl_core` and `:asl_phone`; for this repository’s host app, run:

```sh
(cd ../android && ./gradlew :asl_core:testDebugUnitTest :asl_phone:testDebugUnitTest)
```

The native-library script needs `curl`, `ar`, `tar`, `sha256sum`, and `patchelf`. Use `--write` only when intentionally updating the bundled files and their notice.

## License

ASL SDK code is [Apache-2.0](LICENSE), copyright 2026 Zouriel. Bundled native libraries have their own licences; see [NOTICE](NOTICE) and [LICENSES](LICENSES).
