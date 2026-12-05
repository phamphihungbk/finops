"""Mint a five-minute synthetic JWT for the local or Kind development profile."""

import argparse
import base64
import hashlib
import hmac
import json
import os
import time
import uuid


def encode(value):
    data = json.dumps(value, separators=(",", ":")).encode()
    return base64.urlsafe_b64encode(data).rstrip(b"=")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("role", choices=("customer", "admin"))
    parser.add_argument("subject", type=uuid.UUID)
    args = parser.parse_args()
    key = base64.b64decode(os.environ["FINOPS_LOCAL_AUTH_KEY"], validate=True)
    if len(key) < 32:
        parser.error("FINOPS_LOCAL_AUTH_KEY must encode at least 32 bytes")
    now = int(time.time())
    header = encode({"alg": "HS256", "typ": "JWT"})
    claims = encode({
        "iss": "urn:finops:local",
        "aud": ["finops"],
        "sub": str(args.subject),
        "iat": now,
        "exp": now + 300,
        "scope": f"accounts:{args.role}",
    })
    message = header + b"." + claims
    signature = hmac.digest(key, message, hashlib.sha256)
    print((message + b"." + base64.urlsafe_b64encode(signature).rstrip(b"=")).decode())


if __name__ == "__main__":
    main()
