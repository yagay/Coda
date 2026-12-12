# YCoda Android

Initial Android port of Coda, AGPL-3.0-or-later. Original Swift code and PluginSDK remain in the repository.
Build with JDK 17, Gradle 8.13, Android SDK 36:
```
cd android
gradle :app:testDebugUnitTest :app:assembleDebug
```

This initial implementation provides an opt-in upstream iTunes preview sample, limited JS plugin loading, search, HTTPS unencrypted streaming, Android MediaSession, favorites, recent history, and basic LRC timing. No third-party music platform is bundled. The sample only plays 30-second previews. No claim of full Coda compatibility. Imported plugins are restricted to one source, explicit domains, GET, basic storage; signed packages are rejected pending signature verification. No plugin login or secret bridge yet. Plugin imports are session-only. WebView is a transitional JS host, not a production plugin isolation guarantee; do not load untrusted plugins. Full compatibility needs a hardened isolated runtime with execution limits, signed packages, cookie isolation, capability parity, tests, persistent plugin registry and per-source identity. Further gaps: multi-source aggregation, catalog/recommendations UI, durable queue and download/cache, rich lyrics, AutoMix, sync, Android Auto. Do not use this branch as a production release before independent security and device tests.
