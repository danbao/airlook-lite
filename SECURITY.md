# Security Policy

## Scope & Privacy Guarantees
- **Offline-first & zero telemetry**: AirLook Lite contains no analytics, crash reporters, advertising SDKs, or cloud endpoints.
- **Local AP cleartext transport**: Compatible Wi-Fi ear-cleaner hardware operates a local Wi-Fi AP (`192.168.0.10`) using unencrypted UDP/TCP LAN protocols (`usesCleartextTraffic="true"` is required for Android compatibility with device local sockets).
- **Minimal component exposure**: All internal camera and gallery activities are marked `android:exported="false"`.
- **No firmware flashing**: AirLook Lite intentionally omits firmware update commands (`0x1051` / TCP `8060`) to prevent accidental bricking of end-user hardware.

## Reporting a Vulnerability
If you discover a security or safety issue in AirLook Lite, please open a private security advisory on GitHub or file a minimal issue without sharing sensitive personal device identifiers or media.
