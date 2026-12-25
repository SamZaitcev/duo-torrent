"""Exercise the actual socket-activated entry point with a temporary identity, offline."""
import hashlib
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec


def check() -> None:
    script = Path(__file__).resolve().parents[1] / "relay" / "server.py"
    with tempfile.TemporaryDirectory() as root:
        path = Path(root)
        key = ec.generate_private_key(ec.SECP256R1())
        blob = key.public_key().public_bytes(serialization.Encoding.DER,
                                             serialization.PublicFormat.SubjectPublicKeyInfo)
        (path / "phone.der").write_bytes(blob)
        sock = str(path / "relay.sock")
        env = dict(os.environ, CACHE_DIRECTORY=root, CREDENTIALS_DIRECTORY=root, DUO_EXCLUDE="")
        service = subprocess.Popen(
            ["systemd-socket-activate", "--listen=" + sock, "-E", "CACHE_DIRECTORY", "-E",
             "CREDENTIALS_DIRECTORY", "-E", "DUO_EXCLUDE", sys.executable, "-Bs", str(script)], env=env)

        def get(headers: str) -> bytes:
            with socket.socket(socket.AF_UNIX) as client:
                client.settimeout(8)
                client.connect(sock)
                client.sendall(f"GET /duo/v1/challenge HTTP/1.1\r\n{headers}\r\n".encode())
                return client.makefile("rb").read()

        try:
            for _ in range(100):
                if os.path.exists(sock) or service.poll() is not None:
                    break
                time.sleep(.025)
            assert get("").startswith(b"HTTP/1.1 403")
            response = get(f"X-Duo-Key: {hashlib.sha256(blob).hexdigest()}\r\n")
            assert response.startswith(b"HTTP/1.1 200")
            assert len(response.split(b"\r\n\r\n")[1]) == 48
            assert not (path / "seed").exists()
            print("OK socket activation, anonymous rejection, registered challenge, no payload")
        finally:
            service.terminate()
            service.wait(timeout=5)


if __name__ == "__main__":
    check()
