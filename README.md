# HomePad — one remote for every room

HomePad is a universal smart TV remote, app launcher and book reader in development for Android phones and tablets. The goal is one remote across brands. Each TV must expose compatible controls on your home network.

**[Try the interactive demo](https://tlonindustries.github.io/homepad/#demo)** · [Explore features](https://tlonindustries.github.io/homepad/#inside) · [Suggest a device](https://github.com/TlonIndustries/homepad/issues)

[![Watch a viewer pause, resume and adjust volume with HomePad](docs/images/watch.webp)](https://tlonindustries.github.io/homepad/#walkthrough)

[Watch the 12-second animated walkthrough](https://tlonindustries.github.io/homepad/homepad.mp4) · [Try the three-room demo](https://tlonindustries.github.io/homepad/#demo)

## Try it now

Select **Living room** and pause the video. Switch to **Office**, turn the TV on and change the volume. When you go back, the living room is still paused.

The demo uses fictional rooms. It doesn't search your Wi-Fi, connect to devices or store your settings. Reload to reset it.

This repository currently contains the website, interactive preview and tests. **There is no Android installer yet.**

## Roadmap

- [x] Browser demo with independent playback, volume and power for each room.
- [ ] Find compatible TVs on the local network, let users select one and support on-screen pairing where required.
- [ ] Name rooms, reconnect to approved devices and show what’s playing when the TV makes that information available.
- [ ] Choose and arrange Android app shortcuts separately from TV apps.
- [ ] Add a resizable Android home-screen widget.
- [ ] Read local books with chapter navigation, bookmarks and progress for each reader.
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
