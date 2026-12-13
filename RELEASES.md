# Releases

Releases before 1.9.2 were published from the project's former private
repository (now archived as `bifrost-legacy`) and are not mirrored here.

## 1.9.3 — 2026-12-12 (current)

Pairing feedback: the pair dialog no longer leaves the user guessing.
It stays open while pairing, shows the result inside itself (accent
check + "Connected" on success, then closes itself after a short
pause; a plain-language error on failure, with the dialog left open
to retry), and the device list flips to CONNECTED as the connection
lands. The log remains as a secondary record only. Invalid input
(missing port or code) is also reported inside the dialog now.

**Download:** [bifrost-1.9.3.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.9.3/bifrost-1.9.3.apk) (GitHub Releases)
**SHA-256:** `eb5bf6fe55c67ed82410ae72a152c433e72fd48eba5aa8d25ab718b1ef6aa69f`
**Size:** 13,060,197 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.9.2 — 2026-12-12

First release from the public repository: Bifröst is now open source
under the Apache License 2.0. Development lives in this public repo;
the former private repo continues as `bifrost-legacy`, an internal
archive with the working documents. Content change: the built-in
default TV endpoint is now a neutral example address
(`192.168.1.100:5555`) instead of one specific network's address;
existing installs keep their saved endpoint untouched. Includes
everything from 1.9.1 (the bubble pulse-ring fix) and 1.9.0.

**Download:** [bifrost-1.9.2.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.9.2/bifrost-1.9.2.apk) (GitHub Releases)
**SHA-256:** `b02acd431d036fc783a4997b088f261bb192b8b162a9e1a5c792ce1bdf84b99a`
**Size:** 13,060,193 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

