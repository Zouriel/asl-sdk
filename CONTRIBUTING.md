# Contributing to ASL SDK

ASL SDK is a reusable Android and Flutter Linux runtime. This guide is for people contributing code, tests, or documentation to the SDK.

## Quick start

1. Clone the SDK and enter its directory.

   ```sh
   git clone https://github.com/Zouriel/asl-sdk.git
   cd asl-sdk
   ```

2. Make a focused change and add tests for changed behaviour.
3. Run the relevant checks.

   ```sh
   (cd asl_flutter && flutter analyze && flutter test)
   ```

   Run Android unit tests from a host app that includes the SDK modules. In the Terminal Launcher checkout that hosts this submodule:

   ```sh
   (cd ../android && ./gradlew :asl_core:testDebugUnitTest :asl_phone:testDebugUnitTest)
   ```

## Before you start

Open an issue before a substantial API or behaviour change. Keep pull requests narrow and explain how you tested them.

## Native libraries

Do not add unreviewed native binaries. The bundled arm64 libraries must be reproducible by `tool/native/fetch-termux-libs.sh`. When changing them, update the script, [NOTICE](NOTICE), `LICENSES/`, source references, and checksums together.

## Sensitive data

Do not commit secrets, signing keys, personal data, or device dumps.

## License

By contributing, you agree that your contribution is licensed under Apache-2.0.
