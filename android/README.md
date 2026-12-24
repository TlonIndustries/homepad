# HomePad for Android

HomePad 0.3.0 is a standalone Java app for Android 9 (API 28) and later. It starts empty. No backend, account, sample rooms or preselected apps are required. HomePad’s TV tests use simulations only. No physical model or firmware version is verified.

**[Download and install from your browser](https://tlonindustries.github.io/homepad/#availability)**. To upgrade from 0.2.1, install the signed update over the existing app (`app.homepad`). Don’t uninstall or clear storage: saved TVs, shortcuts, books, bookmarks and widgets carry over.

## Build and test

Use JDK 21, Android SDK Platform 35 and Build Tools 34.0.0 (the default for Android Gradle Plugin 8.7.3). Set `JAVA_HOME` and `ANDROID_HOME` to your JDK and SDK, respectively. From this `android/` directory:

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

Use `gradlew.bat` on Windows. The included Gradle 8.11.1 wrapper and dependencies need network access on first use; add `--offline` once cached. No Android libraries beyond the platform are needed at runtime.

- Debug APK: `app/build/outputs/apk/debug/app-debug.apk` (local debug signature, not a release).
- Test report: `app/build/reports/tests/testDebugUnitTest/index.html`.
- Lint report: `app/build/reports/lint-results-debug.html`.

The JVM tests use simulated TVs, generated EPUBs and Robolectric. They cover TV controls, both widgets, imported books, bookmarks, scheduling, release metadata, notification permissions and update links. They do not install the app or exercise physical TVs.

From the repository root, run `ORGJSON=/path/to/android-json.jar python3 test/vendors.py` for loopback-only Samsung, LG and Fire TV protocol simulations. Use Python 3.11+, `aiohttp`, `cryptography`, OpenSSL and JDK 21. The harness generates disposable test credentials. It never needs access to your Wi-Fi devices.

## Publishing a signed update

For maintainers only: use JDK 21 and SDK Build Tools 35.0.0. Keep the original release key and its password backed up securely outside the repository. `HOMEPAD_SIGNING_DIR` defaults to `~/Library/Application Support/HomePad Release`. A replacement key cannot update existing installs.

1. Keep the `app.homepad` application ID and increment `versionCode` and `versionName` in `app/build.gradle`.
2. Run `python3 release.py` from `android/`. It runs tests and lint, builds, signs, verifies the signing certificate against the published APK, and prepares `docs/HomePad.apk`, `docs/version.txt` and the website links.
3. Run `python3 test/homepad.py` from the repository root. Publish the app, version file and site together in one commit to `main`. Check that the live APK matches the signed file. The release script does not push.

## Find and pair a TV

Turn on the TV and join the same trusted home Wi-Fi on Android. Guest networks, client isolation and VPNs can prevent discovery. Tap **Find my TV**, choose a device and name its room. Add more with **Find TVs**. Switch rooms with the tabs. **Rename** and **Forget TV** change local settings, not the TV’s list of approved devices.

- **Samsung Tizen and LG webOS:** Start pairing in HomePad and approve the prompt on the TV. Decline unexpected requests.
- **Fire TV:** Enable ADB Debugging as described below. HomePad uses fast key presses where available and falls back to Android’s `input keyevent` for unsupported buttons or devices. If a press isn’t confirmed, check the screen before tapping again.
- **UPnP MediaRenderer:** Enable rendering if necessary and start media on the renderer. Play, pause and stop use `AVTransport` (instance 0); volume uses `RenderingControl` (Master channel). A device may offer a service but decline individual actions. Built-in streaming apps may not respond to renderer commands.

HomePad displays the title, active app and playback state when the TV provides them. A command acknowledgment alone does not establish what’s playing. The sunset is artwork, not a TV feed.

### Fire TV and ADB Debugging

ADB grants broader command access than media control. Use only on a trusted network with an Android device you control.

1. On Fire TV, open **Settings → My Fire TV → Developer Options**. If missing, open **About** under **My Fire TV**, highlight the device name, press **Select** seven times and go back.
2. Turn on **ADB Debugging**. Leave installation from unknown sources disabled on Fire TV.
3. Select the Fire TV in HomePad and start pairing. Approve **Allow USB debugging?** on the TV only if you just requested it. The prompt can say USB even over Wi-Fi. Remember approval only if you trust the device with ongoing access.
4. To stop access, disable **ADB Debugging** and revoke debugging authorizations on Fire TV where available. Disabling debugging also disables HomePad’s Fire TV controls.

### Connection checks and Samsung power

For Samsung, LG and Fire TV, the app checks the selected TV when HomePad comes to the foreground, when you open a TV and when Wi-Fi returns while the app is open. From the app or Remote widget, **Reconnect** retries the selected TV. If it is off or not found, check power and Wi-Fi. For missing or refused authorization, use **Pair again** and approve on the TV. A failed attempt does not overwrite an existing pairing.

A slow Samsung status page doesn’t block the buttons. If `PowerState` is absent, reachability alone cannot distinguish an active screen from network standby. Tap **Power** and check the screen. Choose **Screen is off · Turn on** or **Screen is on · Turn off**. To leave the TV on, choose **Already on · No power key**. In network standby the paired remote sends `KEY_POWER` once to wake the TV. It’s a toggle, so wait before another press. When the TV is offline, waking uses Wake-on-LAN if its hardware address is known. The TV must have network wake enabled and remain connected to power.

## Shortcuts, widgets and books

- **Choose apps** works without a TV. Select installed Android launcher activities and save. Use **Edit apps** to remove them or uncheck and recheck to move one to the end. Shortcuts open on the phone or tablet, not the TV.
- In Android’s widget picker, add **HomePad · Remote**. Tap the heading to open the app or the arrow to switch rooms. In the compact TV layout tap **More** for playback, volume, power, Reconnect and Pair again, then **D-pad** to return. A remote command starts a short foreground service so Android can allow Wi-Fi access while the app is closed. Longer commands may show a temporary notification. Expired taps are discarded.
- Add **HomePad · Library** or tap **Open books** in the app. Import a DRM-free EPUB (up to 100 MB) through Android’s document picker. Text and raster illustrations reflow into a scrolling section. Thin, solid-color rules become spacing. CSS layouts, embedded media and scripts are not rendered. Tap a paragraph to save your position; scrolling alone does not change it. A section turn saves the start of that section.

## Scope and privacy

- TV traffic is limited to on-link devices on the active home Wi-Fi subnet. A saved LAN address does not allow routing to a remote host or falling back to cellular. Discovery, foreground connection checks and widget reconnects are separate from public update checks.
- UPnP uses SSDP discovery. Description, base and control URLs must be HTTP on the responding address. UPnP HTTP is unencrypted and does not authenticate the device. HomePad checks the selected renderer’s ID against its description before sending a command.
- Pair only on a trusted network. Samsung and LG TVs often use self-signed certificates. HomePad remembers the TLS public key on approval and checks it before sending a saved pairing. If a TV changes keys after an update or reset, verify the device and use **Pair again**.
- Updates use a separate HTTPS request to the public [version file](https://tlonindustries.github.io/homepad/version.txt) on launch (cached for six hours), on request, and roughly daily when Android permits background work. The request sends no room, device or shortcut list. Android may defer background checks. Notification permission is optional; the in-app update button works independently. HomePad never installs packages itself.
- App-private storage keeps room names, the selected room and chosen launcher components. Samsung, LG and Fire TV metadata, including the last LAN address and pairing data, are kept separately from UPnP renderer IDs. UPnP addresses and control endpoints stay in memory. Preferences are excluded from backup and device transfer.
- Imported books are copied into app-private storage. The reader does not request broad storage permissions, fetch external resources or send books or bookmarks to a server. Long-press a title on the in-app shelf to remove its copy and bookmark. Anyone who can see your home screen can see the displayed text.
- HomePad does not launch TV apps or cast content.

Manrope is bundled under the [SIL Open Font License](app/src/main/assets/manrope-LICENSE.txt). The logo and sunset are adapted from HomePad’s public website assets and packaged locally.
