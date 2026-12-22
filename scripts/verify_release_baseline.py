"""Bind source preflight to a reviewed prior APK and current public release metadata."""
import json
import re
import sys
from pathlib import Path

from check_upgrade_metadata import validate_upgrade_candidate
from verify_release_source import VERSION


def verify_prior(pin, release):
    fields = {"tag", "release_id", "asset_id", "asset_name", "sha256", "package", "version_code"}
    if (not isinstance(pin, dict) or set(pin) != fields
        or any(type(pin[key]) is not int or pin[key] <= 0 for key in ("release_id", "asset_id"))
        or any(not isinstance(pin[key], str) for key in fields - {"release_id", "asset_id"})
        or not isinstance(release, dict) or not isinstance(release.get("assets"), list)
        or any(not isinstance(a, dict) for a in release["assets"])):
        raise ValueError("malformed baseline pin or release metadata")
    if pin["package"] != "cn.levanll.stoveside":
        raise ValueError("unexpected baseline package")
    if (re.fullmatch("v" + VERSION, pin["tag"]) is None
        or pin["asset_name"] != "StoveSide-" + pin["tag"][1:] + ".apk"):
        raise ValueError("unexpected baseline tag or APK asset name")
    if release.get("draft") is not False or release.get("prerelease") is not False:
        raise ValueError("expected a public stable baseline release")
    if (type(release.get("id")) is not int
        or (release.get("id"), release.get("tag_name")) != (pin["release_id"], pin["tag"])):
        raise ValueError("current public release differs from reviewed APK baseline")
    digest = pin["sha256"]
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise ValueError("invalid prior APK digest pin")
    assets = [a for a in release["assets"] if a.get("name") == pin["asset_name"]]
    if (len(assets) != 1 or type(assets[0].get("id")) is not int
        or (assets[0].get("id"), assets[0].get("digest")) != (pin["asset_id"], "sha256:" + digest)):
        raise ValueError("current public APK asset differs from reviewed baseline")


def main():
    try:
        tag, source, baseline, published = sys.argv[1:]
        pin = json.loads(Path(baseline).read_text(encoding="utf-8"))
        release = json.loads(Path(published).read_text(encoding="utf-8"))
        verify_prior(pin, release)
        name, code = validate_upgrade_candidate(
            tag, Path(source).read_text(encoding="utf-8"), pin["tag"], pin["version_code"]
        )
    except (KeyError, TypeError, ValueError, OSError) as exc:
        raise SystemExit(str(exc)) from None
    print(f"version_name={name}")
    print(f"version_code={code}")


if __name__ == "__main__":
    main()
