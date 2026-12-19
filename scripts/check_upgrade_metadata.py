"""Offline source-only preflight for a new Android upgrade candidate."""

import argparse
import re
from pathlib import Path

from verify_release_source import VERSION, validate_version


def _version_parts(name: str) -> tuple[int, ...]:
    parts = name.split(".")
    # The app parses tag components with Kotlin's toIntOrNull().
    if any(len(part) > 10 or int(part) > 2_147_483_647 for part in parts):
        raise ValueError("version component exceeds the in-app updater's Int range")
    return tuple(map(int, parts))


def validate_upgrade_candidate(
    candidate_tag: str, gradle_text: str, previous_tag: str, previous_code: str,
) -> tuple[str, str]:
    name, code = validate_version(candidate_tag, gradle_text)
    if re.fullmatch("v" + VERSION, previous_tag) is None:
        raise ValueError("previous APK tag must be canonical")
    if (
        re.fullmatch(r"[1-9][0-9]{0,9}", previous_code) is None
        or int(previous_code) > 2_100_000_000
    ):
        raise ValueError("invalid previously verified APK versionCode")
    # The in-app updater compares the tag's version, while Android compares the code.
    if _version_parts(name) <= _version_parts(previous_tag[1:]):
        raise ValueError("candidate tag must be newer than the previous APK tag")
    if int(code) <= int(previous_code):
        raise ValueError("candidate versionCode must exceed the previous APK versionCode")
    return name, code


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("candidate_tag")
    parser.add_argument("candidate_gradle", type=Path)
    parser.add_argument("--previous-apk-tag", required=True)
    parser.add_argument("--verified-previous-apk-version-code", required=True)
    parser.add_argument(
        "--previous-apk-evidence", required=True,
        help="reference for an independently inspected prior APK manifest, not a source tag or README",
    )
    args = parser.parse_args()
    if not args.previous_apk_evidence.strip():
        parser.error("independent prior APK manifest evidence is required")
    try:
        name, code = validate_upgrade_candidate(
            args.candidate_tag, args.candidate_gradle.read_text(encoding="utf-8"),
            args.previous_apk_tag, args.verified_previous_apk_version_code,
        )
    except (ValueError, OSError) as exc:
        parser.exit(1, f"{exc}\n")
    print(f"CANDIDATE_SOURCE_VERSION_OK versionName={name} versionCode={code}")
    print("Supplied prior APK evidence was not rechecked; candidate APK and signer are unverified.")


if __name__ == "__main__":
    main()
