# Contributing to AirLook Lite

Thank you for contributing to AirLook Lite!

## Development Setup
- JDK 17+
- Android SDK Platform 35 (`compileSdk = 35`, `minSdk = 24`)
- Gradle Wrapper (`./gradlew`) is included in the repository.

## Before Opening a Pull Request
Run all local checks:

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

If you have physical compatible hardware connected via USB + Wi-Fi, you can also run:

```sh
./gradlew connectedDebugAndroidTest
```

## Contribution Guidelines
- Keep the codebase pure Kotlin / AndroidX — **do not** introduce advertising SDKs, telemetry libraries, or proprietary third-party `.so` binaries.
- Preserve existing hardware protocol compatibility tests (`CameraProtocolTest`, `StreamParsersTest`, `GyroStabilizerTest`, `LoopbackProtocolIntegrationTest`) and add unit tests for any new protocol variants or parser edge cases.
- **Privacy & secrets**: Never commit `local.properties`, keystore files (`.jks` / `.keystore`), API keys, device serial numbers, or personal capture media.
- Document newly discovered hardware protocol quirks cleanly in [docs/PROTOCOL.md](docs/PROTOCOL.md).
