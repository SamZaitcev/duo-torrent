"""Public v1 swarm reader. All payload requests are scoped to one HTTP range."""
import asyncio
import contextlib
import hashlib
import ipaddress
import json
import os
import socket
import struct
import subprocess
import tempfile
import time
from collections import deque
from dataclasses import dataclass
from pathlib import Path

BLOCK = 16384
WINDOW = 16
MAX_RANGE = 4 * 1024 * 1024
BOOTSTRAP = ("router.bittorrent.com", "router.utorrent.com", "dht.transmissionbt.com")
TRACKER_HOST = "bt2.t-ru.org"
TRACKER_LIMIT = 16384


def decode(data: bytes) -> dict:
    offset = nodes = 0

    def read(depth=0):
        nonlocal offset, nodes
        nodes += 1
        if depth > 10 or nodes > 512:
            raise ValueError()
        kind = data[offset]
        if kind in (100, 108):
            out = {} if kind == 100 else []
            offset += 1
            while data[offset] != 101:
                item = read(depth + 1)
                if kind == 100:
                    if not isinstance(item, bytes) or item in out:
                        raise ValueError()
                    out[item] = read(depth + 1)
                else:
                    out.append(item)
            offset += 1
            return out
        if kind == 105:
            end = data.index(b'e', offset + 1)
            num = int(data[offset + 1:end])
            offset = end + 1
            return num
        end = data.index(b':', offset)
        length = data[offset:end]
        if not length.isdigit() or len(length) > 5:
            raise ValueError()
        offset = end + 1 + int(length)
        if offset > len(data):
            raise ValueError()
        return data[end + 1:offset]

    result = read()
    if not isinstance(result, dict) or offset != len(data):
        raise ValueError()
    return result


_excluded: tuple[ipaddress.IPv4Network, ...] = ()


def configure_networks(extra: str) -> None:
    """Exclude the host's interfaces and, optionally, external NAT and other local routes."""
    global _excluded
    interfaces = json.loads(subprocess.check_output(
        ["/usr/sbin/ip", "-j", "-4", "address", "show"], timeout=4))
    local = [addr["local"] for device in interfaces for addr in device["addr_info"]
             if addr["family"] == "inet"]
    if not local:
        raise RuntimeError("No IPv4 interfaces")
    _excluded = tuple(ipaddress.IPv4Network(value) for value in local + extra.split())


def public(address: ipaddress.IPv4Address) -> bool:
    return (address.is_global and not address.is_multicast and not address.is_reserved and
            not any(address in network for network in _excluded))


def endpoint(raw: bytes) -> tuple[str, int] | None:
    if not isinstance(raw, bytes) or len(raw) != 6:
        return None
    address = ipaddress.IPv4Address(raw[:4])
    port = int.from_bytes(raw[4:], "big")
    if not public(address) or port < 1024:
        return None
    return str(address), port


def cached_peer(info: bytes, path: Path) -> tuple[str, int] | None:
    """One recent public seed for one swarm. Never taken from HTTP."""
    try:
        with path.open("rb") as stream:
            data = stream.read(47)
        if len(data) != 46 or data[:32] != hashlib.sha256(info).digest():
            return None
        expiry = int.from_bytes(data[32:40], "big")
        if not 0 < expiry - time.time() <= 86400:
            return None
        return endpoint(data[40:])
    except OSError:
        return None


class PeerCache:
    """Keep only a fingerprint, expiry and a compact endpoint across a restart."""
    def __init__(self, path: Path):
        self.path = path
        self.timer = None
        self.expire()

    def expire(self):
        if self.timer:
            self.timer.cancel()
        try:
            with self.path.open("rb") as stream:
                data = stream.read(47)
            ttl = int.from_bytes(data[32:40], "big") - time.time()
            if len(data) != 46 or not 0 < ttl <= 86400:
                self.path.unlink()
                return
            self.timer = asyncio.get_running_loop().call_later(ttl, self.expire)
        except OSError:
            return

    def remember(self, info: bytes, addr: tuple):
        if not addr:
            return
        tmp = None
        try:
            raw = socket.inet_aton(addr[0]) + struct.pack(">H", addr[1])
            if not endpoint(raw):
                return
            expiry = int(time.time()) + 23 * 3600
            data = hashlib.sha256(info).digest() + expiry.to_bytes(8, "big") + raw
            with tempfile.NamedTemporaryFile(dir=self.path.parent, delete=False) as out:
                tmp = out.name
                out.write(data)
            os.replace(tmp, self.path)
            tmp = None
            self.expire()
        except OSError:
            # A cache write must never invalidate a successful HTTP response.
            pass
        finally:
            if tmp:
                with contextlib.suppress(OSError):
                    os.unlink(tmp)


async def discover(info: bytes, addresses: asyncio.Queue) -> None:
    """Bounded read-only DHT search, never accept a user-supplied host or URL."""
    loop = asyncio.get_running_loop()
    seen = set()
    peers = set()
    candidates = []
    pending = {}
    ident = os.urandom(20)
    target = int.from_bytes(info, "big")

    def add(raw: bytes, dist: int):
        addr = endpoint(raw)
        if addr and addr not in seen and len(seen) < 2048:
            seen.add(addr)
            candidates.append((dist, addr))

    async def resolve(host: str):
        with contextlib.suppress(OSError):
            answers = await loop.getaddrinfo(host, 6881, family=socket.AF_INET, type=socket.SOCK_DGRAM)
            for answer in answers[:4]:
                add(socket.inet_aton(answer[4][0]) + struct.pack(">H", 6881), 0)

    await asyncio.gather(*(resolve(host) for host in BOOTSTRAP))
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.setblocking(False)
        sent = 0
        while len(peers) < 80:
            now = loop.time()
            pending = {key: val for key, val in pending.items() if val[1] > now}
            candidates.sort(reverse=True)
            while candidates and len(pending) < 12 and sent < 160:
                _, addr = candidates.pop()
                tx = os.urandom(4)
                packet = (b"d1:ad2:id20:" + ident + b"9:info_hash20:" + info +
                          b"e1:q9:get_peers2:roi1e1:t4:" + tx + b"1:y1:qe")
                sent += 1
                with contextlib.suppress(OSError):
                    await loop.sock_sendto(sock, packet, addr)
                    pending[addr] = tx, now + 1.6
            if not pending:
                return
            try:
                raw, addr = await asyncio.wait_for(loop.sock_recvfrom(sock, 4096), .25)
                if addr not in pending:
                    continue
                reply = decode(raw)
                if reply.get(b"t") != pending[addr][0]:
                    continue
                pending.pop(addr)
                result = reply.get(b"r")
                if not isinstance(result, dict):
                    continue
                values = result.get(b"values", [])
                if isinstance(values, list):
                    for value in values:
                        peer = endpoint(value)
                        if peer and peer not in peers and len(peers) < 80:
                            peers.add(peer)
                            addresses.put_nowait(peer)
                nodes = result.get(b"nodes", b"")
                if isinstance(nodes, bytes):
                    for i in range(0, len(nodes) - 25, 26):
                        add(nodes[i + 20:i + 26], target ^ int.from_bytes(nodes[i:i + 20], "big"))
            except (OSError, ValueError, IndexError, TimeoutError):
                continue


@dataclass
class Counts:
    requested: int = 0
    received: int = 0
    sent: int = 0
    blocks: int = 0
    ahead: int = 0
    first: int | None = None
    source: str = "reuse"
    pieces: int = 0


@dataclass(frozen=True)
class File:
    info: bytes
    length: int
    stride: int
    tracker: str = "none"

    @property
    def pieces(self) -> int:
        return (self.length + self.stride - 1) // self.stride

    def valid(self, start: int, end: int) -> bool:
        return (len(self.info) == 20 and BLOCK <= self.stride <= 16777216 and
                self.stride % BLOCK == 0 and 0 < self.length <= self.stride * 400000 and
                0 <= start < end <= self.length and end - start <= MAX_RANGE and
                start % BLOCK == 0 and (end == self.length or end % BLOCK == 0))


async def tracker_body(reader: asyncio.StreamReader) -> bytes:
    """HTTP/1.0 with connection close. No redirects, compression or chunked responses."""
    header = await reader.readuntil(b"\r\n\r\n")
    status, *lines = header[:-4].split(b"\r\n")
    if len(header) > 8192 or status.split()[:2] not in ([b"HTTP/1.0", b"200"], [b"HTTP/1.1", b"200"]):
        raise ValueError()
    length = None
    for line in lines:
        name, value = line.split(b":", 1)
        name = name.strip().lower()
        if name in (b"transfer-encoding", b"content-encoding"):
            raise ValueError()
        if name == b"content-length":
            if length is not None or not value.strip().isdigit():
                raise ValueError()
            length = int(value)
            if length > TRACKER_LIMIT:
                raise ValueError()
    if length is not None:
        return await reader.readexactly(length)
    body = bytearray()
    while len(body) <= TRACKER_LIMIT:
        chunk = await reader.read(4096)
        if not chunk:
            return bytes(body)
        body.extend(chunk)
    raise ValueError()


def tracker_peers(body: bytes) -> tuple[int, list[tuple[str, int]]]:
    data = decode(body)
    raw = data.get(b"peers")
    if b"failure reason" in data or not isinstance(raw, bytes) or len(raw) % 6:
        raise ValueError()
    interval = data.get(b"interval", 1800)
    minimum = data.get(b"min interval", 60)
    if not isinstance(interval, int) or not isinstance(minimum, int):
        raise ValueError()
    found = {}
    for pos in range(0, min(len(raw), 80 * 6), 6):
        addr = endpoint(raw[pos:pos + 6])
        if addr:
            found[addr] = None
    return min(86400, max(60, minimum, interval)), list(found)


async def announce(file: File, identity: bytes) -> tuple[int, list[tuple[str, int]]]:
    """Only the public endpoint selected by the authenticated request is supported."""
    if file.tracker != "tru2":
        raise ValueError()

    def escape(value: bytes) -> str:
        return "".join(f"%{byte:02X}" for byte in value)

    query = (f"info_hash={escape(file.info)}&peer_id={escape(identity)}&port=6881&compact=1"
             f"&uploaded=0&downloaded=0&left={file.length}&numwant=80&event=started")
    request = (f"GET /ann?{query} HTTP/1.0\r\nHost: {TRACKER_HOST}\r\n"
               "User-Agent: DuoTorrent/0.4.0\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n")
    async with asyncio.timeout(5):
        results = await asyncio.get_running_loop().getaddrinfo(
            TRACKER_HOST, 80, family=socket.AF_INET, type=socket.SOCK_STREAM)
        for answer in results[:4]:
            ip = ipaddress.IPv4Address(answer[4][0])
            if not public(ip):
                continue
            try:
                reader, writer = await asyncio.open_connection(str(ip), 80, limit=8192)
            except OSError:
                continue
            try:
                writer.write(request.encode("ascii"))
                await writer.drain()
                return tracker_peers(await tracker_body(reader))
            finally:
                writer.close()
    raise ConnectionError()


class Peer:
    def __init__(self, file: File, reader: asyncio.StreamReader, writer: asyncio.StreamWriter):
        self.file = file
        self.reader = reader
        self.writer = writer
        self.bits = bytearray((file.pieces + 7) // 8)
        self.choked = True
        self.pex = None

    def close(self):
        self.writer.close()

    def has(self, index: int) -> bool:
        return bool(self.bits[index // 8] & (128 >> (index % 8)))

    def available(self) -> int:
        return sum(byte.bit_count() for byte in self.bits)

    async def message(self) -> bytes:
        size, = struct.unpack(">I", await self.reader.readexactly(4))
        if size > 65536:
            raise ValueError()
        msg = await self.reader.readexactly(size)
        if msg[:2] == b"\x14\1" and self.pex and len(msg) < 8192:
            with contextlib.suppress(ValueError, IndexError):
                added = decode(msg[2:]).get(b"added")
                if isinstance(added, bytes):
                    for i in range(0, min(len(added), 300), 6):
                        addr = endpoint(added[i:i+6])
                        if addr and self.pex.qsize() < 80:
                            self.pex.put_nowait(addr)
            self.pex = None
        if msg == b"\0":
            self.choked = True
        elif msg == b"\1":
            self.choked = False
        elif msg[:1] == b"\5" and len(msg) == len(self.bits) + 1:
            self.bits[:] = msg[1:]
            self.bits[-1] &= (255 << (-self.file.pieces % 8)) & 255
        elif msg[:1] == b"\4" and len(msg) == 5:
            index, = struct.unpack(">I", msg[1:])
            if index < self.file.pieces:
                self.bits[index // 8] |= 128 >> (index % 8)
        return msg

    async def connect(self, identity: bytes, index: int):
        head = b"\x13BitTorrent protocol"
        self.writer.write(head + bytes(5) + b"\x10\0\0" + self.file.info + identity)
        await self.writer.drain()
        reply = await self.reader.readexactly(68)
        if reply[:20] != head or reply[28:48] != self.file.info or reply[48:] == identity:
            raise ValueError()
        if reply[25] & 16:
            extensions = b"\x14\0d1:md6:ut_pexi1eee"
            self.writer.write(struct.pack(">I", len(extensions)) + extensions)
        self.writer.write(b"\0\0\0\1\2")
        await self.writer.drain()
        while self.choked or not self.has(index):
            await self.message()

    async def stream(self, start: int, end: int, sink, counts: Counts):
        # The window includes out-of-order replies. No speculative pieces or endgame.
        assert self.file.valid(start, end)
        nxt = pos = start
        pending = {}
        ready = {}
        while pos < end:
            while nxt < end and len(pending) + len(ready) < WINDOW:
                index, offset = divmod(nxt, self.file.stride)
                if not self.has(index):
                    break
                size = min(BLOCK, end - nxt)
                if counts.first is None:
                    counts.first = nxt
                if nxt != counts.first + counts.requested or nxt + size > end:
                    raise ValueError("Non-contiguous peer request")
                self.writer.write(struct.pack(">IBIII", 13, 6, index, offset, size))
                pending[nxt] = size
                counts.requested += size
                counts.blocks += 1
                counts.ahead = max(counts.ahead, counts.requested - counts.sent)
                nxt += size
            await self.writer.drain()
            if not pending:
                return pos
            async with asyncio.timeout(9):
                while True:
                    msg = await self.message()
                    if self.choked:
                        raise ConnectionError()
                    if msg[:1] == b"\7":
                        break
            if len(msg) < 10:
                raise ValueError()
            i, off = struct.unpack(">II", msg[1:9])
            where = i * self.file.stride + off
            if off >= self.file.stride or pending.pop(where, None) != len(msg) - 9:
                raise ValueError()
            ready[where] = msg[9:]
            counts.received += len(msg) - 9
            while pos in ready:
                chunk = ready.pop(pos)
                await sink(chunk)
                counts.sent += len(chunk)
                pos += len(chunk)
        return pos


class Source:
    """At most one payload peer, reused across ranges. Idle connections request nothing."""
    def __init__(self, file: File, cache: PeerCache | None = None):
        self.file = file
        self.cache = cache
        self.identity = b"-DU0400-" + os.urandom(12)
        self.addresses = asyncio.Queue()
        self.known = deque(maxlen=80)
        self.peer = None
        self.discovery = None
        self.expires = None
        self.tracked = set()
        self.next_announce = 0.0
        self.origin = "none"

    async def lookup_tracker(self):
        if self.file.tracker != "tru2" or time.monotonic() < self.next_announce:
            return
        self.next_announce = time.monotonic() + 60
        try:
            interval, addresses = await announce(self.file, self.identity)
        except (OSError, EOFError, ValueError, IndexError, asyncio.LimitOverrunError):
            return
        self.next_announce = time.monotonic() + interval
        self.tracked = set(addresses)
        for addr in reversed(addresses):
            if addr in self.known:
                self.known.remove(addr)
            self.known.appendleft(addr)

    async def lookup(self):
        # A tracker outage must leave DHT and peer exchange usable, and vice versa.
        await asyncio.gather(discover(self.file.info, self.addresses), self.lookup_tracker(),
                             return_exceptions=True)

    def close(self):
        if self.expires:
            self.expires.cancel()
        if self.discovery:
            self.discovery.cancel()
        if self.peer:
            self.peer.close()
            self.peer = None

    async def dial(self, addr: tuple, index: int) -> Peer | None:
        peer = None
        try:
            async with asyncio.timeout(9):
                reader, writer = await asyncio.open_connection(*addr, limit=65536)
                peer = Peer(self.file, reader, writer)
                peer.pex = self.addresses
                await peer.connect(self.identity, index)
                result, peer = peer, None
                return result
        except (OSError, EOFError, ValueError, TimeoutError):
            return None
        finally:
            if peer:
                peer.close()

    async def select(self, index: int) -> Peer:
        attempts = set()
        tasks = {}
        self.origin = "none"
        try:
            cached = cached_peer(self.file.info, self.cache.path) if self.cache else None
            if cached:
                # The usual handshake and availability checks apply. No DHT traffic on a hit.
                attempts.add(cached)
                with contextlib.suppress(TimeoutError):
                    peer = await asyncio.wait_for(self.dial(cached, index), 3)
                    if peer:
                        self.origin = "cache"
                        return peer
            self.discovery = asyncio.create_task(self.lookup())
            async with asyncio.timeout(14):
                while True:
                    while not self.addresses.empty():
                        candidate = self.addresses.get_nowait()
                        if candidate not in self.known:
                            self.known.append(candidate)
                    for addr in self.known:
                        if len(tasks) >= 12:
                            break
                        if addr not in attempts and len(attempts) < 80:
                            attempts.add(addr)
                            task = asyncio.create_task(self.dial(addr, index))
                            tasks[task] = "tracker" if addr in self.tracked else "dht-pex"
                    if not tasks:
                        if self.discovery.done() or len(attempts) >= 80:
                            raise ConnectionError()
                        await asyncio.sleep(.05)
                        continue
                    done, _ = await asyncio.wait(tasks, timeout=.1, return_when=asyncio.FIRST_COMPLETED)
                    for task in done:
                        origin = tasks.pop(task)
                        winner = task.result()
                        if winner:
                            self.origin = origin
                            return winner
        finally:
            if self.discovery:
                self.discovery.cancel()
                await asyncio.gather(self.discovery, return_exceptions=True)
                self.discovery = None
            for task in tasks:
                task.cancel()
            for other in await asyncio.gather(*tasks, return_exceptions=True):
                if isinstance(other, Peer):
                    other.close()

    async def transfer(self, start: int, end: int, sink, counts: Counts):
        if not self.file.valid(start, end):
            raise ValueError()
        if self.expires:
            self.expires.cancel()
        try:
            while start < end:
                index = start // self.file.stride
                if self.peer and (self.peer.reader.at_eof() or not self.peer.has(index)):
                    self.peer.close()
                    self.peer = None
                if not self.peer:
                    counts.source = "none"
                    self.peer = await self.select(index)
                    counts.source = self.origin
                counts.pieces = self.peer.available()
                start = await self.peer.stream(start, end, sink, counts)
            if self.cache and counts.sent and self.peer:
                self.cache.remember(self.file.info, self.peer.writer.get_extra_info("peername"))
            self.expires = asyncio.get_running_loop().call_later(12, self.close)
        except BaseException:
            self.close()
            raise
