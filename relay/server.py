"""Read-only, authenticated, single-stream HTTPS range service behind local Caddy."""
import asyncio
import base64
import hashlib
import os
import re
import secrets
import socket
import sys
import time
from pathlib import Path

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.exceptions import InvalidSignature

from peers import Counts, File, Source, PeerCache, configure_networks

PREFIX = "/duo/v1/"


class Relay:
    def __init__(self, path: Path, cache: PeerCache | None = None):
        self.path = path
        self.cache = cache
        self.challenges = {}
        self.source = None
        self.busy = False
        self.clients = 0

    def issue(self, key: str) -> str:
        now = time.monotonic()
        self.challenges = {k: v for k, v in self.challenges.items() if v[1] > now}
        if len(self.challenges) >= 128:
            raise ValueError()
        token = secrets.token_hex(24)
        self.challenges[token] = key, now + 90
        return token

    def authorize(self, headers: dict) -> tuple[File, int, int]:
        key = headers["x-duo-key"]
        token = headers["x-duo-nonce"]
        owner, expiry = self.challenges.pop(token)
        if key != owner or expiry < time.monotonic():
            raise ValueError()
        blob = self.path.read_bytes()
        if not secrets.compare_digest(hashlib.sha256(blob).hexdigest(), key):
            raise ValueError()
        public = serialization.load_der_public_key(blob)
        if not isinstance(public, ec.EllipticCurvePublicKey) or not isinstance(public.curve, ec.SECP256R1):
            raise ValueError()
        match = re.fullmatch(r"bytes=([0-9]{1,14})-([0-9]{1,14})", headers["range"])
        if not match:
            raise ValueError()
        start, last = map(int, match.groups())
        info = headers["x-duo-id"]
        if not re.fullmatch("[0-9a-f]{40}", info):
            raise ValueError()
        length = int(headers["x-duo-length"])
        stride = int(headers["x-duo-piece"])
        digest = bytes.fromhex(info)
        tracker = headers.get("x-duo-tracker")
        fields = f"{token}\n{info}\n{length}\n{stride}\n{start}\n{last}"
        if tracker is None:
            tracker = "none"
            message = f"DUO1\n{fields}"
        elif tracker in ("none", "tru2"):
            message = f"DUO2\n{fields}\n{tracker}"
        else:
            raise ValueError()
        file = File(digest, length, stride, tracker)
        if not file.valid(start, last + 1):
            raise ValueError()
        sig = base64.b64decode(headers["x-duo-signature"], validate=True)
        public.verify(sig, message.encode("ascii"), ec.ECDSA(hashes.SHA256()))
        return file, start, last + 1

    async def serve(self, reader, writer):
        self.clients += 1
        sent_headers = False

        def respond(code, length=0, extra=""):
            nonlocal sent_headers
            sent_headers = True
            writer.write((f"HTTP/1.1 {code}\r\nConnection: close\r\nContent-Length: {length}\r\n"
                          "Content-Type: application/octet-stream\r\nCache-Control: no-store\r\n"
                          "X-Content-Type-Options: nosniff\r\n" + extra + "\r\n").encode())

        try:
            if self.clients > 12:
                respond("503 Busy")
                return
            raw = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 4)
            head, *lines = raw[:-4].decode("ascii").split("\r\n")
            headers = {}
            for line in lines:
                name, value = line.split(":", 1)
                name = name.lower()
                if name in headers:
                    raise ValueError()
                headers[name] = value.strip()
            if "transfer-encoding" in headers or headers.get("content-length", "0") != "0":
                raise ValueError()
            key = headers["x-duo-key"]
            if head == f"GET {PREFIX}challenge HTTP/1.1":
                if not secrets.compare_digest(key, hashlib.sha256(self.path.read_bytes()).hexdigest()):
                    raise ValueError()
                token = self.issue(key)
                respond("200 OK", len(token))
                writer.write(token.encode())
                return
            if head != f"GET {PREFIX}data HTTP/1.1":
                raise ValueError()
            file, start, end = self.authorize(headers)
            if self.busy:
                respond("409 Busy")
                return
            self.busy = True
            counts = Counts()
            before = time.monotonic()
            outcome = "aborted"
            try:
                if not self.source or self.source.file != file:
                    if self.source:
                        self.source.close()
                    self.source = Source(file, self.cache)

                async def sink(data):
                    if not sent_headers:
                        extra = (f"Content-Range: bytes {start}-{end - 1}/{file.length}\r\n"
                                 f"X-Duo-Next: {self.issue(key)}\r\n")
                        respond("206 Partial Content", end - start, extra)
                    writer.write(data)
                    await writer.drain()

                # Closing the downstream socket cancels search and peer I/O.
                fetch = asyncio.create_task(self.source.transfer(start, end, sink, counts))
                closed = asyncio.create_task(reader.read(1))
                try:
                    done, _ = await asyncio.wait((closed, fetch), timeout=80,
                                                 return_when=asyncio.FIRST_COMPLETED)
                    if fetch in done:
                        fetch.result()
                        outcome = "ok"
                    elif closed not in done:
                        outcome = "timeout"
                finally:
                    fetch.cancel()
                    closed.cancel()
                    await asyncio.gather(fetch, closed, return_exceptions=True)
            except (OSError, EOFError, ValueError, TimeoutError) as err:
                outcome = type(err).__name__
            finally:
                self.busy = False
                ms = int(1000 * (time.monotonic() - before))
                print(f"range={end-start} start={start} first={counts.first} blocks={counts.blocks} "
                      f"requests={counts.requested} received={counts.received} "
                      f"sent={counts.sent} ahead={counts.ahead} ms={ms} result={outcome} "
                      f"source={counts.source} pieces={counts.pieces} total={file.pieces}", flush=True)
            if not sent_headers:
                respond("503 No source")
        except (ValueError, KeyError, InvalidSignature, OSError, EOFError, asyncio.LimitOverrunError):
            if not sent_headers:
                respond("403 Forbidden")
        finally:
            self.clients -= 1
            writer.close()


async def run():
    assert int(os.environ["LISTEN_PID"]) == os.getpid() and os.environ["LISTEN_FDS"] == "1"
    sock = socket.socket(fileno=3)
    assert sock.family == socket.AF_UNIX
    key = Path(os.environ["CREDENTIALS_DIRECTORY"]) / "phone.der"
    cache = PeerCache(Path(os.environ["CACHE_DIRECTORY"]) / "seed")
    configure_networks(os.getenv("DUO_EXCLUDE", ""))
    relay = Relay(key, cache)
    # systemd owns both the socket pathname and its cleanup. The service has
    # access to the open descriptor only, never the frontend's directory.
    options = {"cleanup_socket": False} if sys.version_info >= (3, 13) else {}
    server = await asyncio.start_unix_server(relay.serve, sock=sock, limit=8192, **options)
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    asyncio.run(run())
