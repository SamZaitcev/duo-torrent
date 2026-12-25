"""Register one Base64-encoded public device key from standard input."""
import base64
import hashlib
import os
import sys
import tempfile
from pathlib import Path

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec


def register(value: str, dest: Path) -> str:
    blob = base64.b64decode(value.strip(), validate=True)
    public = serialization.load_der_public_key(blob)
    if not isinstance(public, ec.EllipticCurvePublicKey) or not isinstance(public.curve, ec.SECP256R1):
        raise ValueError("Expected a P-256 public key")
    encoded = public.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    if blob != encoded:
        raise ValueError("Unexpected key format")
    # Publish only a complete file and never overwrite an active registration.
    with tempfile.NamedTemporaryFile(dir=dest.parent) as tmp:
        tmp.write(encoded)
        tmp.flush()
        os.fsync(tmp.fileno())
        os.link(tmp.name, dest)
    return hashlib.sha256(encoded).hexdigest()


if __name__ == "__main__":
    try:
        if sys.stdin.isatty():
            print("Paste the public key from DUO Torrent and press Enter.", file=sys.stderr)
        print("SHA-256", register(sys.stdin.readline(1024), Path("/etc/duo-range/phone.der")))
    except FileExistsError:
        sys.exit("Device already registered. Revoke the current key first.")
    except (OSError, ValueError, TypeError):
        sys.exit("Registration failed. Check key format, permissions and destination.")
