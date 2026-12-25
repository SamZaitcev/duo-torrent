import asyncio
import base64
import hashlib
import ipaddress
import json
import socket
import struct
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

from peers import (BLOCK, WINDOW, Counts, File, Peer, PeerCache, Source, announce, cached_peer,
                   configure_networks, endpoint, tracker_body, tracker_peers)
from server import Relay
from register import register


LOOPBACK = socket.gethostbyname("localhost")
TEST_PEER = bytes([8]) * 4
PEER_ADDRESS = socket.inet_ntoa(TEST_PEER)


class Stub:
    def __init__(self):
        self.sent = []
        self.pending = []

    def write(self, packet):
        size, kind, i, offset, n = struct.unpack(">IBIII", packet)
        assert size == 13 and kind == 6 and n <= BLOCK
        self.sent.append((i, offset, n))
        self.pending.append(struct.pack(">IBII", 9+n, 7, i, offset) + bytes([i]) * n)

    async def drain(self):
        pass

    async def readexactly(self, count):
        if count == 4:
            self.response = self.pending.pop(1 if len(self.pending) > 1 and len(self.sent) == 16 else 0)
            return self.response[:4]
        return self.response[4:]


class RelayTest(unittest.IsolatedAsyncioTestCase):
    def test_registration_requires_public_p256_and_never_overwrites(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "phone.der"
            key = ec.generate_private_key(ec.SECP256R1())
            def encode(private):
                return private.public_key().public_bytes(serialization.Encoding.DER,
                                                         serialization.PublicFormat.SubjectPublicKeyInfo)
            for bad in (b"invalid", encode(ec.generate_private_key(ec.SECP384R1())), encode(key) + b"x"):
                with self.assertRaises(ValueError):
                    register(base64.b64encode(bad).decode(), path)
                self.assertFalse(path.exists())
            blob = encode(key)
            self.assertEqual(register(base64.b64encode(blob).decode(), path), hashlib.sha256(blob).hexdigest())
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            with self.assertRaises(FileExistsError):
                register(base64.b64encode(encode(ec.generate_private_key(ec.SECP256R1()))).decode(), path)
            self.assertEqual(path.read_bytes(), blob)

    def setUp(self):
        self.file = File(bytes(20), 128 * BLOCK + 53, 8 * BLOCK)

    def test_block_host_and_configured_networks(self):
        local = [{"addr_info": [{"family": "inet", "local": PEER_ADDRESS}]}]
        extra = bytes([9]) * 4
        with patch("peers._excluded", ()), patch("peers.subprocess.check_output", return_value=json.dumps(local)):
            configure_networks(socket.inet_ntoa(extra))
            for address in [TEST_PEER, extra]:
                self.assertIsNone(endpoint(address + struct.pack(">H", 6881)))
            with self.assertRaises(ValueError):
                configure_networks("not-a-network")

    def test_scoped_cache(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'seed'
            tag = hashlib.sha256(self.file.info).digest()
            addr = TEST_PEER + struct.pack(">H", 6881)
            valid = tag + (int(time.time()) + 900).to_bytes(8, 'big')
            path.write_bytes(valid + addr)
            self.assertEqual(cached_peer(self.file.info, path), (PEER_ADDRESS, 6881))
            self.assertIsNone(cached_peer(bytes([1])*20, path))
            for content in [valid + bytes(6), tag + bytes(8) + addr, valid + addr + b'x']:
                path.write_bytes(content)
                self.assertIsNone(cached_peer(self.file.info, path))

    async def test_persistent_cache(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'seed'
            cache = PeerCache(path)
            addr = (PEER_ADDRESS, 6881)
            cache.remember(self.file.info, addr)
            self.assertEqual(path.stat().st_size, 46)
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            cache.timer.cancel()
            restored = PeerCache(path)
            self.assertEqual(cached_peer(self.file.info, restored.path), addr)
            restored.remember(self.file.info, (LOOPBACK, 1234))
            self.assertEqual(cached_peer(self.file.info, restored.path), addr)
            with patch('peers.time.time', return_value=time.time() + 86401):
                restored.expire()
            self.assertFalse(path.exists())

    def test_only_bound_key_across_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'phone.der'
            owner = ec.generate_private_key(ec.SECP256R1())
            other = ec.generate_private_key(ec.SECP256R1())
            blob = owner.public_key().public_bytes(serialization.Encoding.DER,
                serialization.PublicFormat.SubjectPublicKeyInfo)
            path.write_bytes(blob)
            key = hashlib.sha256(blob).hexdigest()

            def proof(service, signer, tracker=None):
                nonce = service.issue(key)
                fields = f"{nonce}\n{'0'*40}\n65536\n16384\n0\n16383"
                message = f"DUO1\n{fields}" if tracker is None else f"DUO2\n{fields}\n{tracker}"
                sig = signer.sign(message.encode(), ec.ECDSA(hashes.SHA256()))
                headers = {"x-duo-key": key, "x-duo-nonce": nonce, "x-duo-id": '0'*40,
                           "x-duo-length": '65536', "x-duo-piece": '16384', "range": "bytes=0-16383",
                           "x-duo-signature": base64.b64encode(sig).decode()}
                if tracker is not None:
                    headers["x-duo-tracker"] = tracker
                return headers

            service = Relay(path)
            with self.assertRaises(InvalidSignature):
                service.authorize(proof(service, other))
            changed = proof(service, owner)
            changed["range"] = "bytes=16384-32767"
            with self.assertRaises(InvalidSignature):
                service.authorize(changed)
            old = proof(service, owner)
            restarted = Relay(path)
            with self.assertRaises(KeyError):
                restarted.authorize(old)
            fresh = proof(restarted, owner)
            self.assertEqual(restarted.authorize(fresh)[1:], (0, 16384))
            with self.assertRaises(KeyError):
                restarted.authorize(fresh)
            self.assertEqual(service.authorize(proof(service, owner))[0].tracker, "none")
            self.assertEqual(service.authorize(proof(service, owner, "none"))[0].tracker, "none")
            self.assertEqual(service.authorize(proof(service, owner, "tru2"))[0].tracker, "tru2")
            with self.assertRaises(ValueError):
                service.authorize(proof(service, owner, "http://localhost/"))
            for value in (None, "none"):
                altered = proof(service, owner, value)
                altered["x-duo-tracker"] = "tru2"
                with self.assertRaises(InvalidSignature):
                    service.authorize(altered)
            altered = proof(service, owner, "tru2")
            del altered["x-duo-tracker"]
            with self.assertRaises(InvalidSignature):
                service.authorize(altered)

    def test_tracker_filters_and_interval(self):
        public = TEST_PEER + struct.pack(">H", 6881)
        local = bytes([127, 0, 0, 1, 26, 225])
        body = b"d8:intervali75e12:min intervali120e5:peers18:" + public + local + public + b"e"
        self.assertEqual(tracker_peers(body), (120, [(PEER_ADDRESS, 6881)]))
        for bad in (b"d5:peers1:xe", b"d5:peerslee", b"d14:failure reason1:x5:peers0:e"):
            with self.assertRaises(ValueError):
                tracker_peers(bad)

    async def test_tracker_http(self):
        async def parse(raw):
            reader = asyncio.StreamReader(limit=8192)
            reader.feed_data(raw)
            reader.feed_eof()
            return await tracker_body(reader)

        for header in (b"Content-Length: 2\r\n", b""):
            self.assertEqual(await parse(b"HTTP/1.1 200 OK\r\n" + header + b"\r\nde"), b"de")
        for raw in (b"HTTP/1.1 302 Found\r\nLocation: http://localhost\r\n\r\n",
                    b"HTTP/1.0 200 OK\r\nContent-Length: 65536\r\n\r\n",
                    b"HTTP/1.0 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n",
                    b"HTTP/1.0 200 OK\r\n\r\n" + bytes(16385)):
            with self.assertRaises(ValueError):
                await parse(raw)
        with patch.object(asyncio.get_running_loop(), "getaddrinfo", return_value=[
                (0, 0, 0, "", (LOOPBACK, 80)), (0, 0, 0, "", (str(ipaddress.IPv4Address(bytes([169, 254, 1, 1]))), 80))]), \
                patch("peers.asyncio.open_connection") as connect:
            with self.assertRaises(ConnectionError):
                await announce(File(bytes(20), BLOCK, BLOCK, "tru2"), bytes(20))
            connect.assert_not_called()

    async def test_tracker_cold_and_backoff(self):
        addr = (PEER_ADDRESS, 6881)
        file = File(self.file.info, self.file.length, self.file.stride, "tru2")
        source = Source(file)
        async def stalled_dht(info, queue):
            await asyncio.Event().wait()
        peer = object()
        with patch("peers.announce", return_value=(1800, [addr, addr])) as tracker, \
                patch("peers.discover", stalled_dht), patch.object(source, "dial", return_value=peer) as dial:
            self.assertIs(await asyncio.wait_for(source.select(0), 1), peer)
            self.assertEqual(source.origin, "tracker")
            dial.assert_awaited_once_with(addr, 0)
            await source.lookup_tracker()
            tracker.assert_awaited_once_with(file, source.identity)
            self.assertIsNone(source.discovery)

    async def test_dht_survives_tracker_failure(self):
        addr = (PEER_ADDRESS, 6881)
        async def dht(info, queue):
            queue.put_nowait(addr)
        source = Source(File(self.file.info, self.file.length, self.file.stride, "tru2"))
        with patch("peers.announce", side_effect=TimeoutError), patch("peers.discover", dht), \
                patch.object(source, "dial", return_value=object()) as dial:
            await source.select(0)
            self.assertEqual(source.origin, "dht-pex")
            dial.assert_awaited_once()
        with patch("peers.announce") as tracker:
            await Source(self.file).lookup_tracker()
            tracker.assert_not_called()

    async def test_cache_hit_skips_all_discovery(self):
        with tempfile.TemporaryDirectory() as tmp:
            cache = PeerCache(Path(tmp) / "seed")
            cache.remember(self.file.info, (PEER_ADDRESS, 6881))
            source = Source(File(self.file.info, self.file.length, self.file.stride, "tru2"), cache)
            with patch.object(source, "lookup") as lookup, patch.object(source, "dial", return_value=object()):
                await source.select(0)
                self.assertEqual(source.origin, "cache")
                lookup.assert_not_called()

    def test_bounds(self):
        self.assertFalse(self.file.valid(8, BLOCK))
        self.assertFalse(self.file.valid(0, 7))
        self.assertFalse(self.file.valid(0, self.file.length + 1))
        self.assertTrue(self.file.valid(BLOCK, self.file.length))
        for ip in [b'\x7f\0\0\1', b'\xa9\xfe\x01\x01', b'\x0a\0\0\1', b'\xe0\0\0\1']:
            self.assertIsNone(endpoint(ip + b'\xff\xff'))

    async def test_exact(self):
        io = Stub()
        peer = Peer(self.file, io, io)
        peer.choked = False
        peer.bits[:] = b'\xff' * len(peer.bits)
        counts = Counts()
        output = bytearray()

        async def sink(data):
            output.extend(data)
        await peer.stream(3 * BLOCK, self.file.length, sink, counts)
        self.assertEqual(len(output), self.file.length - 3 * BLOCK)
        self.assertEqual(counts.requested, counts.received)
        self.assertEqual(counts.first, 3 * BLOCK)
        self.assertEqual(counts.received, counts.sent)
        self.assertEqual(len(io.sent), len(set(io.sent)))
        self.assertLessEqual(counts.ahead, WINDOW * BLOCK)
        self.assertEqual(output[-53:], bytes([16]) * 53)
        self.assertEqual(io.sent[0], (0, 3 * BLOCK, BLOCK))

    async def test_stop(self):
        io = Stub()
        peer = Peer(self.file, io, io)
        peer.choked = False
        peer.bits[:] = b'\xff' * len(peer.bits)
        counts = Counts()

        async def stop(_):
            raise asyncio.CancelledError()
        with self.assertRaises(asyncio.CancelledError):
            await peer.stream(0, self.file.length, stop, counts)
        self.assertLessEqual(counts.requested, WINDOW * BLOCK)

    async def test_http_and_replay(self):
        with tempfile.TemporaryDirectory() as tmp:
            key = ec.generate_private_key(ec.SECP256R1())
            blob = key.public_key().public_bytes(serialization.Encoding.DER,
                serialization.PublicFormat.SubjectPublicKeyInfo)
            path = Path(tmp) / 'device.der'
            path.write_bytes(blob)
            digest = hashlib.sha256(blob).hexdigest()
            relay = Relay(path)

            async def get(headers, url="data"):
                reader, writer = await asyncio.open_unix_connection(tmp + '/s')
                writer.write((f"GET /duo/v1/{url} HTTP/1.1\r\nX-Duo-Key: {digest}\r\n" +
                              headers + "\r\n").encode())
                reply = await reader.read()
                writer.close()
                await writer.wait_closed()
                return reply
            async def mock(source, start, end, sink, counts):
                await sink(b'X' * (end - start))
            with patch('server.Source.transfer', mock):
                async with await asyncio.start_unix_server(relay.serve, tmp + '/s'):
                    nonce = (await get('', 'challenge')).split(b'\r\n\r\n')[1].decode()
                    tag = '0' * 40
                    sig = key.sign(f"DUO1\n{nonce}\n{tag}\n65536\n16384\n0\n16383".encode(),
                                   ec.ECDSA(hashes.SHA256()))
                    headers = (f"Range: bytes=0-16383\r\nX-Duo-Nonce: {nonce}\r\nX-Duo-Id: {tag}\r\n"
                               "X-Duo-Length: 65536\r\nX-Duo-Piece: 16384\r\n"
                               f"X-Duo-Signature: {base64.b64encode(sig).decode()}\r\n")
                    response = await get(headers)
                    self.assertTrue(response.startswith(b"HTTP/1.1 206"))
                    self.assertTrue(response.endswith(b'X' * BLOCK))
                    self.assertTrue((await get(headers)).startswith(b"HTTP/1.1 403"))
                    self.assertTrue((await get("")).startswith(b"HTTP/1.1 403"))

    async def test_tcp_ranges_and_disconnect(self):
        requests = []
        lost = asyncio.Event()
        stalled = asyncio.Event()
        size = 8 * BLOCK
        payload = bytes(range(251)) * 9000

        async def seed(reader, writer):
            try:
                hello = await reader.readexactly(68)
                writer.write(hello[:48] + bytes(20))
                writer.write(bytes.fromhex("0000000405ffff800000000101"))
                while True:
                    n, = struct.unpack(">I", await reader.readexactly(4))
                    msg = await reader.readexactly(n)
                    if msg[:1] != b"\x06":
                        continue
                    i, offset, length = struct.unpack(">III", msg[1:])
                    start = i * size + offset
                    requests.append((start, length))
                    if start >= 80 * BLOCK:
                        stalled.set()
                        continue
                    head = struct.pack(">IBII", 9 + length, 7, i, offset)
                    writer.write(head + payload[start:start+length])
                    await writer.drain()
            except (EOFError, OSError):
                lost.set()
            finally:
                writer.close()

        async def discover_local(file, queue):
            queue.put_nowait((LOOPBACK, port))

        source = Source(self.file)
        out = bytearray()

        async def append(chunk):
            out.extend(chunk)
        async with await asyncio.start_server(seed, LOOPBACK, 0) as listener:
            port = listener.sockets[0].getsockname()[1]
            with patch("peers.discover", discover_local):
                try:
                    for first, last in [(3, 5), (11, 72)]:
                        metrics = Counts()
                        await source.transfer(first * BLOCK, last * BLOCK, append, metrics)
                        self.assertEqual(metrics.requested, (last-first) * BLOCK)
                        self.assertEqual(metrics.requested, metrics.received)
                        self.assertEqual(metrics.requested, metrics.sent)
                    self.assertEqual(out, payload[3 * BLOCK:5 * BLOCK] + payload[11 * BLOCK:72 * BLOCK])
                    self.assertEqual(len(set(requests)), 63)
                    metrics = Counts()
                    task = asyncio.create_task(source.transfer(80 * BLOCK, 127 * BLOCK, append, metrics))
                    await asyncio.wait_for(stalled.wait(), 2)
                    task.cancel()
                    with self.assertRaises(asyncio.CancelledError):
                        await task
                    await asyncio.wait_for(lost.wait(), 2)
                    self.assertLessEqual(metrics.requested, WINDOW * BLOCK)
                    self.assertEqual(len(requests), 63 + WINDOW)
                finally:
                    source.close()


if __name__ == "__main__":
    unittest.main()
