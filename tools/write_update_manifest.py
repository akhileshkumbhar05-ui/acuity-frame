"""Write update metadata for a signed Android release APK."""

import argparse
import hashlib
import json
from pathlib import Path


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version", type=int)
    parser.add_argument("apk", type=Path)
    args = parser.parse_args()

    size = args.apk.stat().st_size
    if not (1 <= args.version <= 2_100_000_000 and 1 <= size <= 100 * 1024 * 1024):
        parser.error("Version or APK size is outside the in-app updater's supported range.")

    digest = hashlib.sha256()
    with args.apk.open("rb") as apk:
        for chunk in iter(lambda: apk.read(1024 * 1024), b""):
            digest.update(chunk)
    print(json.dumps({"versionCode": args.version, "bytes": size, "sha256": digest.hexdigest()}))


if __name__ == "__main__":
    main()
