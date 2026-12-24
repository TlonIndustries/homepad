"""Build the signed HomePad download and its update feed. Does not commit or push."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile

android = Path(__file__).resolve().parent
site = android.parent / "docs"
apk = site / "HomePad.apk"
feed = site / "version.txt"
tools = Path(os.environ["ANDROID_HOME"]) / "build-tools" / "35.0.0"
private = Path(os.environ.get("HOMEPAD_SIGNING_DIR", Path.home() / "Library/Application Support/HomePad Release")).resolve()
key, password = private / "homepad.p12", private / "password"


def run(*args):
    subprocess.run(args, cwd=android, check=True)


def certificate(file):
    report = subprocess.check_output([tools / "apksigner", "verify", "--print-certs", file], text=True)
    return re.search(r"Signer #1 certificate SHA-256 digest: ([a-f0-9]+)", report)[1]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--init-key", action="store_true", help="First release of a new app only")
    args = parser.parse_args()
    if private.is_relative_to(android.parent):
        raise SystemExit("Keep signing material outside the repository.")
    if args.init_key:
        if apk.exists() or feed.exists() or private.exists():
            raise SystemExit("Already initialized. Never replace an existing release key.")
        private.mkdir(mode=0o700, parents=True)
        previous = os.umask(0o077)
        password.write_text(secrets.token_hex(32) + "\n")
        run(Path(os.environ["JAVA_HOME"]) / "bin/keytool", "-genkeypair", "-alias", "homepad",
            "-keystore", key, "-storetype", "PKCS12", "-storepass:file", password,
            "-keyalg", "RSA", "-keysize", "3072", "-validity", "15000", "-dname", "CN=HomePad")
        os.umask(previous)
    if not key.exists() or not password.exists():
        raise SystemExit("Restore the original signing directory before releasing an update.")
    run("./gradlew", "--no-watch-fs", "--console=plain", "-q", ":app:testDebugUnitTest",
        ":app:lintRelease", ":app:assembleRelease")
    unsigned = android / "app/build/outputs/apk/release/app-release-unsigned.apk"
    info = subprocess.check_output([tools / "aapt", "dump", "badging", unsigned], text=True)
    package = re.search(r"^package: name='app\.homepad' versionCode='([1-9]\d{0,8})' versionName='(\d+\.\d+\.\d+)'", info)
    if not package or "application-debuggable" in info:
        raise SystemExit("Expected a non-debuggable HomePad release.")
    code, name = package.groups()
    if feed.exists() and int(code) <= int(feed.read_text().split()[0]):
        raise SystemExit("Increment versionCode before publishing a new installer.")
    with tempfile.TemporaryDirectory() as tmp:
        aligned, signed = Path(tmp) / "aligned.apk", Path(tmp) / "HomePad.apk"
        run(tools / "zipalign", "4", unsigned, aligned)
        run(tools / "apksigner", "sign", "--ks", key, "--ks-key-alias", "homepad",
            "--ks-pass", f"file:{password}", "--out", signed, aligned)
        signer = certificate(signed)
        if apk.exists() and certificate(apk) != signer:
            raise SystemExit("Signing certificate changed. Existing installations would reject the update.")
        page = site / "index.html"
        html = re.sub(r"HomePad\.apk\?v=\d+", f"HomePad.apk?v={code}", page.read_text())
        html = re.sub(r'<span id="version">[\d.]+</span>', f'<span id="version">{name}</span>', html)
        shutil.copyfile(signed, apk)
        page.write_text(html)
        feed.write_text(f"{code} {name}\n")
        print("HomePad", name, "certificate SHA-256:", signer)
        print("APK SHA-256:", hashlib.sha256(apk.read_bytes()).hexdigest())


if __name__ == "__main__":
    main()
