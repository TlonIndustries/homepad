# HomePad for Android

Standalone Java app for Android 9 (API 28) and later. It starts empty. No backend, account, sample rooms or preselected apps are required.

## Build and test

Use JDK 21, Android SDK Platform 35 and Build Tools 34.0.0 (the default for Android Gradle Plugin 8.7.3). Set `JAVA_HOME` and `ANDROID_HOME` to your JDK and SDK, respectively. From this `android/` directory:

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

Use `gradlew.bat` on Windows. The included Gradle 8.11.1 wrapper and dependencies need network access on first use; add `--offline` once cached. No Android libraries beyond the platform are needed at runtime.

- Debug APK: `app/build/outputs/apk/debug/app-debug.apk` (local debug signature, not a release).
- Test report: `app/build/reports/tests/testDebugUnitTest/index.html`.
- Lint report: `app/build/reports/lint-results-debug.html`.

The JVM tests run against synthetic SSDP packets, XML descriptors, SOAP responses and in-memory HTTP connections. They exercise destination checks, redirects, response size, service selection, identity changes, command bodies, volume limits and error handling. They do not open network sockets, install the app or exercise Android UI, Wi-Fi hardware or physical TVs.

## Using the app

1. Turn on a UPnP **MediaRenderer** and enable media rendering if needed. Connect Android to the same trusted home Wi-Fi. Guest networks, client isolation and VPNs can prevent discovery.
2. Tap **Find my TV**, choose a renderer and name its room. Add more with **Find TVs**. Switch rooms with the tabs. **Rename** and **Forget TV** only change this app’s local settings.
3. Start media on the renderer. Play, pause and stop use its advertised `AVTransport` service (instance 0). Volume uses `RenderingControl` on the Master channel: read the current value, then change by one within 0–100. Controls are shown by service, not individual action; a device can decline an action. Acknowledgments are not live playback state. The sunset is artwork, not a TV feed.
4. After reopening the app, use **Reconnect on Wi-Fi** to rediscover saved devices. If Wi-Fi changes or a TV moves to a new address, use **Find TVs** again.
5. **Choose apps** works without a TV. Select installed Android launcher activities and save. Use **Edit apps** to remove them or uncheck and recheck to move one to the end. Shortcuts open on the phone or tablet, not the TV.

## Scope and privacy

- Discovery only runs on request. It sends a single SSDP `M-SEARCH` for `MediaRenderer:1` on the active Wi-Fi interface and reads descriptions for up to 12 unique responders. No subnet sweeps, background discovery or service polling.
- Only private, same-subnet IPv4 addresses are supported. Description, base and control URLs must be HTTP on the responding address. No DNS names, redirects, external hosts, proxies, credentials, or cellular fallback. The app uses `INTERNET` for local sockets and `ACCESS_NETWORK_STATE` to select Wi-Fi.
- UPnP HTTP is unencrypted and does not authenticate a device. Use a trusted network. Commands require a user tap and recheck the selected device ID against its current description before sending.
- App-private preferences store room names, renderer IDs, the selected room and chosen launcher components. Addresses and control endpoints are held in memory only. Preferences are excluded from backup and device transfer.
- This is an initial implementation, not a claim of universal TV compatibility. It does not provide vendor pairing, power, input switching, TV app launching, casting, a widget or a book reader. A smart TV may not expose UPnP controls for its built-in apps.

Manrope is bundled under the [SIL Open Font License](app/src/main/assets/manrope-LICENSE.txt). The logo and sunset are adapted from HomePad’s public website assets and packaged locally.
