# HomePad — one remote for every room

HomePad is a Wi-Fi TV remote, Android app launcher and EPUB reader for phones and tablets. The 0.3.0 preview adds pairing for Samsung Tizen, LG webOS and Fire TV alongside UPnP MediaRenderer controls. **HomePad has been tested with simulated TVs only.** A brand name doesn’t guarantee that a particular model, firmware or streaming app will work.

**[Download HomePad for Android](https://tlonindustries.github.io/homepad/HomePad.apk)** · [Install or update](https://tlonindustries.github.io/homepad/#availability) · [Try the interactive demo](https://tlonindustries.github.io/homepad/#demo)

[![Watch a viewer pause, resume and adjust volume with HomePad](docs/images/watch.webp)](https://tlonindustries.github.io/homepad/#walkthrough)

[Watch the 12-second animated walkthrough](https://tlonindustries.github.io/homepad/homepad.mp4) · [Try the three-room demo](https://tlonindustries.github.io/homepad/#demo)

## Install on Android 9+

1. Open [HomePad](https://tlonindustries.github.io/homepad/) in your phone or tablet browser and tap **Download for Android**.
2. Open **HomePad.apk**. If Android asks, allow installation from this browser. Tap **Install**, then **Open**. No account, computer, app store or companion app is needed.
3. Allow notifications for new releases, or use **Check for updates** in the app. Download the new version from the same site and tap **Update**. The app ID stays `app.homepad`. Update over 0.2.1 without uninstalling to keep saved TVs, shortcuts, books, bookmarks and widgets.

## Try the browser demo

Pause the first TV. Switch to the third, turn it on and change the volume. When you go back, the first TV is still paused.

The demo uses fictional rooms. It doesn't search your Wi-Fi, connect to devices or store your settings. Reload to reset it.

## Connect a TV in 0.3.0

The app starts empty. Turn on the TV, join the same trusted home Wi-Fi and tap **Find my TV**. Select your device and name the room, for example **Atrium**. Use **Find TVs** for another device. Select a room to **Rename** it or **Forget TV**.

- **Samsung Tizen or LG webOS:** Start pairing in HomePad and approve the request on the TV. Only accept prompts you initiated.
- **Fire TV:** Follow the [debugging and approval steps](#fire-tv-setup) below. HomePad uses fast key presses where available and falls back to standard Android key events.
- **UPnP MediaRenderer:** Enable media rendering if needed. Start media on the device and try play, pause, stop or volume. Available actions depend on the services the renderer offers; they may not control its built-in apps.

HomePad shows the title, active app and playing or paused state when reported. The artwork and timeline in the browser demo are illustrative. **Choose apps** adds shortcuts to apps on your Android phone or tablet, even without a TV. It does not launch apps on the TV.

### Fire TV setup

ADB Debugging gives an approved device broad command access to Fire TV, beyond remote buttons. Use it only on a trusted network and approve only a device you control.

1. On Fire TV, open **Settings → My Fire TV → Developer Options**. If hidden, go to **My Fire TV → About**, highlight the device name, press **Select** seven times, then go back.
2. Enable **ADB Debugging**. You don’t need to enable installation from unknown sources on Fire TV.
3. Choose the Fire TV in HomePad and start pairing. Accept **Allow USB debugging?** on the TV only for the request you just made, even though you’re using Wi-Fi. Remember the authorization only on a trusted personal device.
4. When you stop using this connection, turn off **ADB Debugging** and revoke debugging authorizations if available. Turning it off also stops HomePad’s Fire TV controls. Forgetting a room in HomePad does not revoke access on the TV.

### Reconnect and power

For Samsung, LG and Fire TV, HomePad checks the connection when you open the app, select a TV or regain Wi-Fi while the app is open. Use **Reconnect** for that TV in the app or Remote widget. If it isn’t found, check power and Wi-Fi. If pairing is needed or access was refused, use **Pair again** from either place and approve the new request on the TV. HomePad keeps the previous pairing until a replacement succeeds.

If a Samsung TV doesn’t report power state, tap **Power** and check the screen yourself. Choose **Screen is off · Turn on** or **Screen is on · Turn off**. To leave it on, choose **Already on · No power key**. In network standby, HomePad sends one paired power press to toggle power. Wait before tapping again. If the TV is offline, HomePad can try Wake-on-LAN with a known hardware address. Waking requires a TV and network configured for it.

TV connections stay on your local Wi-Fi subnet. HomePad keeps Samsung, LG and Fire TV details, including the last LAN address and pairing data, in app-private storage separate from UPnP renderer IDs.

## Home-screen widgets

Hold an empty space on the home screen, choose **Widgets → HomePad** and add either widget. Drag the edges to resize.

- **Remote** follows your selected room. Tap the heading to open the app or the arrow to change rooms. On a compact TV remote, tap **More** for playback, volume, power, Reconnect and Pair again. Tap **D-pad** to return. The first tap may take a moment to reconnect over Wi-Fi.
- **Library** works offline without a TV. Tap **+ Add EPUB** to import a DRM-free book from the Android file picker, or use **Open books** in the app. Choose a book, swipe up to read, tap a paragraph to save your place and use **Next** or **Prev** to change sections. Tap the title for your shelf. Each widget has its own light/dark setting.

Books and bookmarks stay on this device. Hold a book in the app’s library to remove its local copy. Removing a widget does not remove your books.

[Technical details, privacy and developer builds](android/README.md)

## Roadmap

- [x] Browser demo with independent playback, volume and power for each room.
- [x] Discover TVs over Wi-Fi, save rooms and reconnect per TV.
- [x] Play, pause, stop and adjust volume when the renderer supports those controls.
- [x] Choose and arrange installed Android app shortcuts.
- [x] Add on-screen pairing, power controls and wake where available.
- [x] Show what’s playing when the TV makes that information available.
- [x] Add resizable Android remote and library widgets.
- [x] Read local EPUBs with section navigation, full-color illustrations and a saved place per book.
- [ ] Add separate reader profiles and more book formats.
- [ ] Test supported models and publish a compatibility guide before the Android beta.

## Design previews

| TV remote | App shortcuts |
| --- | --- |
| ![Room and playback controls](docs/images/tablet.png) | ![Favorite apps](docs/images/apps.png) |
| **Bookshelf** | **Two-page reader** |
| ![Library and progress](docs/images/library.png) | ![Chapter and reading time](docs/images/spread.png) |

## Run locally

Open [`docs/index.html`](docs/index.html) in a browser. The site needs no build step, account or backend. GitHub Pages serves `docs/` from `main`.

To run the browser checks in a Python virtual environment:

```sh
python -m pip install playwright
python -m playwright install chromium
python test/homepad.py
```

The tests cover narrow phones, tablets, desktop, light and dark themes, and offline interactions. The bundled Manrope font is distributed under the [SIL Open Font License](docs/images/manrope-LICENSE.txt).

## Feedback

For device requests, include the TV brand, model and the feature you want to use. Please leave out serial numbers, network addresses, pairing codes and personal viewing history.
