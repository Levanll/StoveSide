"""Validate release tag and literal Android version declarations offline."""

import re
import sys
from pathlib import Path

VERSION = r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)"


def validate_version(tag: str, gradle_text: str) -> tuple[str, str]:
    if re.fullmatch("v" + VERSION, tag) is None:
        raise ValueError("release tag must be canonical vMAJOR.MINOR.PATCH")

    def literal(key: str, pattern: str) -> str:
        values = re.findall(rf"^\s*{key}\s*=\s*([^\r\n]+)$", gradle_text, re.MULTILINE)
        if len(values) != 1:
            raise ValueError(f"expected one literal {key} assignment")
        match = re.fullmatch(pattern, values[0].strip())
        if match is None:
            raise ValueError(f"invalid literal {key} assignment")
        return match.group(1)

    name = literal("versionName", f'"({VERSION})"')
    code = literal("versionCode", r"([1-9][0-9]*)")
    if tag != "v" + name:
        raise ValueError("release tag and Android versionName do not match")
    if int(code) > 2_100_000_000:
        raise ValueError("Android versionCode exceeds the supported publishing bound")
    return name, code


if __name__ == "__main__":
    try:
        name, code = validate_version(sys.argv[1], Path(sys.argv[2]).read_text(encoding="utf-8"))
    except (ValueError, OSError) as exc:
        raise SystemExit(str(exc)) from None
    print(f"version_name={name}")
    print(f"version_code={code}")
