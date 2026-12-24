# HomePad — one remote for every room

HomePad is a universal smart TV remote, app launcher and book reader in development for Android phones and tablets. The goal is one remote across brands. Each TV must expose compatible controls on your home network.

**[Download HomePad for Android](https://tlonindustries.github.io/homepad/HomePad.apk)** · [Install or update](https://tlonindustries.github.io/homepad/#availability) · [Try the interactive demo](https://tlonindustries.github.io/homepad/#demo)

[![Watch a viewer pause, resume and adjust volume with HomePad](docs/images/watch.webp)](https://tlonindustries.github.io/homepad/#walkthrough)

[Watch the 12-second animated walkthrough](https://tlonindustries.github.io/homepad/homepad.mp4) · [Try the three-room demo](https://tlonindustries.github.io/homepad/#demo)

## Install on Android 9+

1. Open [HomePad](https://tlonindustries.github.io/homepad/) in your phone or tablet browser and tap **Download for Android**.
2. Open **HomePad.apk**. If Android asks, allow installation from this browser. Tap **Install**, then **Open**. No account, computer, app store or companion app is needed.
3. Allow notifications for new releases, or use **Check for updates** in the app. Download the new version from the same site and tap **Update**. Keep the old app installed to retain rooms and shortcuts.

## Try the browser demo

Select **Living room** and pause the video. Switch to **Office**, turn the TV on and change the volume. When you go back, the living room is still paused.

The demo uses fictional rooms. It doesn't search your Wi-Fi, connect to devices or store your settings. Reload to reset it.

## What’s in the Android preview

The app starts empty. Connect to your home Wi-Fi and tap **Find my TV** to choose a compatible UPnP MediaRenderer. Name its room, start media on the device and try playback or volume controls. **Choose apps** lets you pick shortcuts on your phone or tablet even without a TV.

The browser demo and animation show the design direction. Power, live titles and TV app launching are not in this Android build. Testing so far uses simulated renderers, not physical TVs.

### Home-screen widgets

Hold an empty space on the home screen, choose **Widgets → HomePad** and add either widget. Drag the edges to resize.

- **Remote** follows your selected room. Tap the room switcher, use playback or volume, or tap the HomePad icon to open the app. The first tap may take a moment to reconnect over Wi-Fi.
- **Library** works offline without a TV. Tap **+ Add EPUB** to import a DRM-free book from the Android file picker, or use **Open books** in the app. Choose a book, swipe up to read, tap a paragraph to save your place and use **Next** or **Prev** to change sections. Tap the title for your shelf. Each widget has its own light/dark setting.

Books and bookmarks stay on this device. Hold a book in the app’s library to remove its local copy. Removing a widget does not remove your books.

[Technical details, privacy and developer builds](android/README.md)

## Roadmap

- [x] Browser demo with independent playback, volume and power for each room.
- [x] Discover compatible UPnP devices over Wi-Fi, save rooms and reconnect on request.
- [x] Play, pause, stop and adjust volume when the renderer supports those controls.
- [x] Choose and arrange installed Android app shortcuts.
- [ ] Expand device support, including on-screen pairing, wake and TV app launching.
- [ ] Show what’s playing when the TV makes that information available.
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
