"""Exercise the standalone HomePad preview with no network or Android device."""
from pathlib import Path
import sys
from playwright.sync_api import sync_playwright, expect

site = Path(__file__).resolve().parents[1] / "docs"
page = (site / "index.html").as_uri()
code, name = (site / "version.txt").read_text().split()
installer = site / "HomePad.apk"
assert installer.read_bytes().startswith(b"PK")
with sync_playwright() as pw:
    browser = pw.chromium.launch()
    for width, height, scheme in [(1440, 920, "light"), (1024, 768, "dark"), (390, 844, "light"), (320, 684, "dark")]:
        p = browser.new_page(viewport={"width": width, "height": height}, color_scheme=scheme,
                             has_touch=True, reduced_motion="reduce")
        errors = []
        p.on("pageerror", lambda e: errors.append(str(e)))
        p.context.set_offline(True)
        p.on("request", lambda r: errors.append(r.url) if r.url.startswith(("http:", "https:")) else None)
        p.goto(page)
        p.evaluate("document.fonts.ready")
        clip = p.locator("#walkthrough")
        expect(clip).to_be_in_viewport()
        assert clip.evaluate("v => v.paused && v.muted && v.controls && v.playsInline && v.loop")
        if clip.evaluate("v => !!v.canPlayType('video/mp4; codecs=\"avc1.640028\"')"):
            clip.evaluate("v => v.play()")
            p.wait_for_function("document.querySelector('video').currentTime > 0")
            assert clip.evaluate("v => {v.pause(); return v.videoWidth === 1440 && v.duration === 12}")
        if len(sys.argv) > 1:
            p.screenshot(path=Path(sys.argv[1]) / f"homepad-{width}.png")
        assert p.evaluate("document.documentElement.scrollWidth <= innerWidth"), width
        assert p.evaluate("""Array.from(document.links).every(a =>
            a.getAttribute('href').startsWith('#')
                ? document.getElementById(a.hash.slice(1))
                : a.download === 'HomePad.apk' || a.href.startsWith('https://github.com/TlonIndustries/homepad')
        )""")
        links = p.locator("a[download]")
        expect(links).to_have_count(3)
        expect(p.locator("#version")).to_have_text(name)
        for link in links.all():
            expect(link).to_have_attribute("href", f"HomePad.apk?v={code}")
            expect(link).to_be_visible()
        expect(p.locator("header a[download]")).to_be_in_viewport()
        with p.expect_download() as result:
            p.locator("header a[download]").tap()
        assert result.value.suggested_filename == "HomePad.apk"
        assert result.value.path().read_bytes() == installer.read_bytes()
        expect(p.locator("#title")).to_have_text("Alpine Afterglow")
        p.tap("#toggle")
        expect(p.locator("#status")).to_have_text("Paused")
        p.tap("#more")
        p.locator("#seek").press("Home")
        p.tap(".rooms button:nth-child(3)")
        expect(p.locator("#seek")).to_be_disabled()
        p.tap("#power")
        p.tap("#toggle")
        expect(p.locator("#status")).to_have_text("Playing")
        p.tap(".rooms button:first-child")
        expect(p.locator("#volume")).to_have_text("34")
        expect(p.locator("#seek")).to_have_value("0")
        expect(p.locator("#status")).to_have_text("Paused")
        for choice in p.locator(".choices button").all():
            choice.tap()
            expect(choice).to_have_attribute("aria-pressed", "true")
            p.locator("#shot").evaluate("img => img.decode()")
            assert p.evaluate("document.documentElement.scrollWidth <= innerWidth")
        for guide, topic in [("fire-tv", "ADB Debugging"), ("reconnect", "Pair again"),
                             ("samsung-power", "Wake-on-LAN")]:
            panel = p.locator(f"#setup #{guide}")
            panel.locator("summary").tap()
            expect(panel.locator("p").filter(has_text=topic).first).to_be_visible()
            assert p.evaluate("document.documentElement.scrollWidth <= innerWidth"), (width, guide)
        assert not errors, errors
        p.close()
    browser.close()
print("HomePad preview passed")
