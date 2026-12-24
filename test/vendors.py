"""Run with Python 3.11+, aiohttp, cryptography, openssl, JDK 21 and ORGJSON=<android-json.jar>."""

import asyncio
import base64
import json
import os
from pathlib import Path
import secrets
import ssl
import struct
import subprocess
import tempfile

from aiohttp import web
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa, utils


HOST = "127.0.0.1"
MAC = "02:11:22:33:44:77"
TEST = Path(__file__).resolve().parent
SRC = TEST.parent / "android/app/src/main/java/app/homepad"
CLASSES = "Tvs TvWire DeviceInfo Discovery Adb FireKeys FireNow Ws LgHello".split()


class Screens:
    def __init__(self):
        self.allowed = False
        self.prompts = 0
        self.token = secrets.token_hex(12)
        self.buttons = asyncio.Queue()
        self.slow = False
        self.checks = 0

    async def http(self, req):
        if req.path == "/api/v2/":
            if self.slow:
                await asyncio.sleep(12)
            return web.json_response({"device": {"wifiMac": MAC}})  # No PowerState
        if req.path in ("/dmr", "/dd.xml"):
            self.checks += 1
            uid = "glass" if req.path == "/dmr" else "ember"
            return web.Response(text=f"<root><device><UDN>uuid:{uid}-demo</UDN></device></root>")
        raise web.HTTPNotFound()

    async def samsung(self, req):
        ws = web.WebSocketResponse()
        await ws.prepare(req)
        token = req.query.get("token")
        if not token:
            self.prompts += 1
        if (not token and self.allowed) or token == self.token:
            await ws.send_json({"event": "ms.channel.connect", "data": {} if token else {"token": self.token}})
            async for message in ws:
                data = message.json()
                assert data["method"] == "ms.remote.control"
                self.buttons.put_nowait(data["params"]["DataOfCmd"])
        else:
            await ws.send_json({"event": "ms.channel.unauthorized"})
        return ws

    async def lg(self, req):
        ws = web.WebSocketResponse()
        await ws.prepare(req)
        registered = False
        async for message in ws:
            if req.path == "/buttons":
                self.buttons.put_nowait(message.data)
                continue
            data = message.json()
            reply = {"id": data["id"], "type": "response", "payload": {"returnValue": True}}
            method = data.get("uri", "").split("ssap://")[-1]
            if data["type"] == "hello":
                reply.update(type="hello", payload={"deviceUUID": "uuid:prism-demo"})
            elif data["type"] == "register":
                key = data["payload"].get("client-key")
                if not key:
                    self.prompts += 1
                    await ws.send_json({**reply, "payload": {"pairingType": "PROMPT"}})
                registered = key == self.token or (not key and self.allowed)
                if registered:
                    reply.update(type="registered", payload={"client-key": self.token})
                else:
                    reply.update(type="error", error="403 Denied")
            elif method != "system/getSystemInfo":
                assert registered
                payload = reply["payload"]
                if method.endswith("getPowerState"):
                    payload["state"] = "Active"
                elif method.endswith("getPointerInputSocket"):
                    payload["socketPath"] = f"wss://{req.host}/buttons"
                elif method == "com.webos.applicationManager/getForegroundAppInfo":
                    payload["appId"] = "demo.prism"
                elif method == "com.webos.media/getForegroundAppInfo":
                    payload["foregroundAppInfo"] = [
                        dict(appId="demo.idle", playState="playing", title="Background"),
                        dict(appId="demo.prism", playState="paused", metadata={"title": "Tin Moon"}),
                    ]
            await ws.send_json(reply)
        return ws


STATUS = b"""mWakefulness=Awake
mCurrentFocus=Window{demo.cinema/.Main}
package=demo.radio
active=true
state=PlaybackState {state=3}
title=Background
package=demo.cinema
active=true
state=PlaybackState {state=3, position=17000, speed=1, updated=9000}
title=Sky Orchard
PAD_UPTIME 12.0
"""
PROBE = b"""2 1
  43: Amazon Fire TV Remote Test
    Path: /dev/input/event43
    KeyLayoutFile: /vendor/usr/keylayout/Test.kl
add device 43: /dev/input/event43
  name: "Amazon Fire TV Remote Test"
  KEY (0001): 006a
"""


class Fire:
    allowed = False
    prompts = shells = 0
    approved = None
    drop = False

    def __init__(self):
        self.presses = []

    async def serve(self, reader, writer):
        def send(op, a, b, body=b""):
            magic = int.from_bytes(op, "little") ^ 0xffffffff
            writer.write(struct.pack("<4s5I", op, a, b, len(body), sum(body), magic) + body)

        async def receive(expected):
            op, a, b, length, checksum, magic = struct.unpack("<4s5I", await reader.readexactly(24))
            body = await reader.readexactly(length)
            assert op == expected and sum(body) == checksum and magic ^ int.from_bytes(op, "little") == 0xffffffff
            return a, body

        async def output(chunk):
            send(b"WRTE", remote, local, chunk)
            await receive(b"OKAY")

        try:
            await receive(b"CNXN")
            challenge = secrets.token_bytes(20)
            send(b"AUTH", 1, 0, challenge)
            kind, signature = await receive(b"AUTH")
            assert kind == 2
            if self.approved:
                self.approved.verify(signature, challenge, padding.PKCS1v15(), utils.Prehashed(hashes.SHA1()))
            else:
                send(b"AUTH", 1, 0, secrets.token_bytes(20))
                kind, public = await receive(b"AUTH")
                assert kind == 3
                self.prompts += 1
                if not self.allowed:
                    return
                raw = base64.b64decode(public.split()[0])
                self.approved = rsa.RSAPublicNumbers(int.from_bytes(raw[520:], "little"),
                                                     int.from_bytes(raw[8:264], "little")).public_key()
            send(b"CNXN", 0x01000000, 4096, b"device::\0")
            while True:
                local, command = await receive(b"OPEN")
                remote = local + 40
                send(b"OKAY", remote, local)
                if b"while read" in command:
                    self.shells += 1
                    await output(b"READY\n")
                    while True:
                        _, packet = await receive(b"WRTE")
                        fd, encoded = packet.split()
                        assert fd == b"6"
                        raw = bytes(int(x, 8) for x in encoded.split(b"\\")[1:])
                        events = list(struct.iter_unpack("<16xHHi", raw))
                        self.presses.append(events)
                        if self.drop:
                            self.drop = False
                            return
                        send(b"OKAY", remote, local)
                        await output(b"O")
                        await output(b"K\n")
                elif b"dumpsys power" in command:
                    await output(STATUS)
                elif b"getevent" in command:
                    await output(PROBE)
                elif b"Test.kl" in command:
                    await output(b"key 106 DPAD_RIGHT\n")
                elif b"resolve-activity" in command:
                    await output(b"nonLocalizedLabel=Demo Cinema\n")
                else:
                    raise AssertionError(command)
                send(b"CLSE", remote, local)
                await receive(b"CLSE")
        except (asyncio.IncompleteReadError, ConnectionError):
            pass
        finally:
            writer.close()


async def exercise(process, screens, fire, http, tls, adb):
    async def call(action="", refuse=False, **fields):
        if action:
            fields["path"] = f"room/{room['id']}/{action}"
        process.stdin.write(json.dumps(fields).encode() + b"\n")
        await process.stdin.drain()
        line = await asyncio.wait_for(process.stdout.readline(), 10)
        assert line, "Java harness stopped"
        result = json.loads(line)
        assert bool(result.get("refused")) == refuse, (fields, result)
        return result

    async def state():
        result = await call(path="state", refresh=True, room=room["id"])
        return result["tv"][room["id"]]

    assert (await call(path="state", refresh=True))["tv"] == {}
    for vendor, name, uid, endpoints in [
        ("lg", "Gallery", "prism", {3001: tls}),
        ("samsung", "Solarium", "glass", {8001: http, 8002: tls, 9197: http}),
        ("fire", "Atrium", "ember", {60000: http, 5555: adb}),
    ]:
        room = dict(id=f"{uid}38", name=name, type=vendor, ip=HOST, ports=endpoints, udn=f"uuid:{uid}-demo")
        if vendor == "samsung":
            room["mac"] = MAC
        peer = fire if vendor == "fire" else screens
        peer.allowed = False
        prompts = peer.prompts
        await call(load=room)
        assert (await state())["state"] == "pair"
        await call("pair", refuse=True)
        assert peer.prompts == prompts + 1
        peer.allowed = True
        await call("pair")
        assert peer.prompts == prompts + 2
        peer.allowed = False
        if vendor != "fire":
            await call("pair", refuse=True)  # Declining a replacement must keep the previous pairing.
            assert peer.prompts == prompts + 3
        prompts = peer.prompts
        await call(load=room)
        assert (await call("reconnect"))["state"] == "on"
        current = await state()
        assert current["state"] == "on", current
        if vendor == "fire":
            assert current["show"] == "Demo Cinema"
            np = current["np"]
            assert np["title"] == "Sky Orchard" and np["playing"] and np["pos"] == 20
            for _ in range(3):
                await call("key", key="right")
            assert fire.shells == 1
            fire.drop = True
            await call("key", key="right", refuse=True)  # Lost reply must not replay the press.
            await call("key", key="right")
            assert fire.shells == 2
            assert fire.presses == [[(1, 106, 1), (0, 0, 0), (1, 106, 0), (0, 0, 0)]] * 5
        elif vendor == "lg":
            assert current["np"]["title"] == "Tin Moon" and not current["np"]["playing"]
            await call("key", key="right")
            assert await asyncio.wait_for(screens.buttons.get(), 2) == "type:button\nname:RIGHT\n\n"
        else:
            assert current["powerChoice"]
            screens.slow = True
            checks = screens.checks
            async with asyncio.timeout(4):
                assert (await call("reconnect"))["state"] == "on"
                assert screens.checks > checks  # Verify via the learned renderer, bypassing stalled REST.
                await call("key", key="right")
            assert await asyncio.wait_for(screens.buttons.get(), 2) == "KEY_RIGHT"
            await call("power", on=False, screenChecked=False, refuse=True)
            await call("power", on=False, screenChecked=True)
            assert await asyncio.wait_for(screens.buttons.get(), 2) == "KEY_POWER"
            await call(load=room)
            standby = await call("reconnect")
            assert standby["state"] == "off" and standby["powerChoice"]
            await call("power", on=True, screenChecked=True, refuse=True)
            await asyncio.sleep(3.6)  # Wait out the duplicate-tap guard.
            assert (await call("power", on=True, screenChecked=True))["wakes"] == 0
            assert await asyncio.wait_for(screens.buttons.get(), 2) == "KEY_POWER"
            assert (await call("power", on=True, screenChecked=True, offline=True))["wakes"] == 1
            assert screens.buttons.empty()
        assert peer.prompts == prompts
        # A TV can revoke an approval. Reconnect must not open a new prompt.
        if vendor == "fire":
            fire.approved = None
        else:
            screens.token = secrets.token_hex(12)
        assert (await call("reconnect"))["state"] == "pair"
        assert peer.prompts == prompts
        peer.allowed = True
        await call("pair")
        assert (await call("reconnect"))["state"] == "on"
        assert peer.prompts == prompts + 1
        print(f"{vendor}: passed")


async def run(directory):
    jar = Path(os.environ["ORGJSON"]).resolve()
    subprocess.run(["javac", "-cp", jar, "-d", directory, TEST / "VendorHarness.java",
                    *(SRC / f"{name}.java" for name in CLASSES)], check=True)
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=localhost", "-keyout", "key.pem", "-out", "cert.pem"],
                   cwd=directory, check=True, capture_output=True)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(directory / "cert.pem", directory / "key.pem")
    screens, fire = Screens(), Fire()
    app = web.Application()
    app.router.add_get("/api/v2/channels/samsung.remote.control", screens.samsung)
    app.router.add_get("/", screens.lg)
    app.router.add_get("/buttons", screens.lg)
    app.router.add_get("/{path:.*}", screens.http)
    runner = web.AppRunner(app, shutdown_timeout=0.2)
    await runner.setup()
    try:
        await web.TCPSite(runner, HOST, 0).start()
        http = runner.addresses[0][1]
        await web.TCPSite(runner, HOST, 0, ssl_context=context).start()
        tls = next(port for _, port in runner.addresses if port != http)
        async with await asyncio.start_server(fire.serve, HOST, 0) as server:
            process = await asyncio.create_subprocess_exec(
                "java", "-Djava.awt.headless=true", "-Dapple.awt.UIElement=true",
                "-cp", os.pathsep.join(map(str, [jar, directory])), "app.homepad.VendorHarness",
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, cwd=directory)
            try:
                await exercise(process, screens, fire, http, tls, server.sockets[0].getsockname()[1])
            finally:
                process.stdin.close()
                await process.wait()
            assert process.returncode == 0
    finally:
        await runner.cleanup()


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Run without -O so assertions are enabled")
    with tempfile.TemporaryDirectory() as temp:
        asyncio.run(run(Path(temp)))
