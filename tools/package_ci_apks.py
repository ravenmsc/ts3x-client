#!/usr/bin/env python3
"""Validate Gradle APK metadata and stage named artifacts for CI."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil


def read_apk(root, variant):
    directory = root / variant
    metadata = json.loads((directory / "output-metadata.json").read_text(encoding="utf-8"))
    elements = metadata["elements"]
    if len(elements) != 1 or elements[0].get("filters"):
        raise ValueError(f"Expected one universal {variant} APK")
    element = elements[0]
    apk = directory / element["outputFile"]
    if not apk.is_file() or apk.suffix != ".apk" or apk.parent != directory:
        raise ValueError(f"Missing or invalid {variant} APK: {apk}")
    return metadata["applicationId"], element["versionName"], element["versionCode"], apk


def stage(root, output, tag):
    app_id, version, code, release = read_apk(root, "release")
    beta_id, beta_version, beta_code, debug = read_apk(root, "debug")
    if app_id != "com.morsen.ts3xclient" or beta_id != app_id + ".beta":
        raise ValueError("Release and Beta application IDs do not match the expected IDs")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version) or not isinstance(code, int) or code <= 0:
        raise ValueError("Invalid release version")
    if beta_version != version + "-beta" or beta_code != code:
        raise ValueError("Beta version does not match release version")
    if tag and tag != f"v{version}":
        raise ValueError(f"Tag {tag!r} does not match built version v{version}")
    if not release.name.endswith("-unsigned.apk"):
        raise ValueError("Expected unsigned release APK; do not publish a signed build under this name")
    output.mkdir(parents=True, exist_ok=True)
    for source, suffix in ((release, "unsigned"), (debug, "beta")):
        shutil.copyfile(source, output / f"TS3X-Client-{version}-{code}-{suffix}.apk")
    return version, code


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path("app/build/outputs/apk"))
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--tag", default="")
    args = parser.parse_args()
    version, code = stage(args.root, args.output, args.tag)
    print(f"Packaged TS3X Client {version} ({code})")
    if os.environ.get("GITHUB_OUTPUT"):
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as target:
            target.write(f"version={version}\nversion_code={code}\n")
