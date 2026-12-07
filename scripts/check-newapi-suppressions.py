#!/usr/bin/env python3
"""Fail if a NewApi suppression appears without a justification comment.

A suppression is allowed only when the same line or the previous line
carries a comment such as ``NewApi-ok: reason``. The reason must not be
empty. Scans app, library and CI sources. Build outputs are ignored.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

SKIP_DIRS = {".git", "build", ".gradle", ".idea"}

# Source and config files where a suppression or baseline could be added.
TEXT_SUFFIXES = {".java", ".kt", ".kts", ".xml", ".gradle", ".properties", ".yml", ".yaml"}

# lint-baseline.xml, not res/drawable/ic_baseline_*.xml
BASELINE_NAME = re.compile(r"(^|[-_])lint-baseline(-.*)?\.xml$", re.I)

SUPPRESS_LINT = re.compile(r"@\s*(?:file\s*:\s*)?(?:\w+\s*\.\s*)*SuppressLint\b")
NEWAPI_IN_ARGS = re.compile(r"""['"]NewApi['"]""")
TOOLS_IGNORE = re.compile(r"""tools\s*:\s*ignore\s*=\s*(['"])(.*?)\1""", re.I | re.S)
TARGET_API = re.compile(r"@\s*(?:android\s*\.\s*annotation\s*\.\s*)?TargetApi\b")
BASELINE_ASSIGN = re.compile(r"\bbaseline(?:File)?\s*=")
JUSTIFIED = re.compile(r"NewApi-ok:\s*\S")

# tools:ignore values are comma-separated issue ids.
IGNORE_ID = re.compile(r"(?:^|,)\s*NewApi\s*(?=,|$)")


def should_skip(path: Path) -> bool:
    return any(part in SKIP_DIRS for part in path.parts)


def is_justified(lines: list[str], index: int) -> bool:
    for i in (index, index - 1):
        if i >= 0 and JUSTIFIED.search(lines[i]):
            return True
    return False


def tools_ignore_has_newapi(value: str) -> bool:
    return IGNORE_ID.search(value) is not None


def iter_files() -> list[Path]:
    files: list[Path] = []
    for path in ROOT.rglob("*"):
        if not path.is_file() or should_skip(path):
            continue
        if path.suffix.lower() in TEXT_SUFFIXES or BASELINE_NAME.search(path.name):
            files.append(path)
    return files


def check_baseline_file(path: Path) -> str | None:
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError as exc:
        return f"{path}: cannot read baseline file: {exc}"
    head = "\n".join(text.splitlines()[:20])
    if JUSTIFIED.search(head):
        return None
    return f"{path}: lint baseline file with no NewApi-ok: justification in the first 20 lines"


def closable_annotation_span(lines: list[str], start: int) -> int:
    """Last line index of a possibly multi-line annotation starting at start."""
    buf = []
    for i in range(start, min(start + 20, len(lines))):
        buf.append(lines[i])
        if "(" not in "".join(buf):
            return start
        if "".join(buf).count(")") >= "".join(buf).count("("):
            return i
    return start


def check_file(path: Path) -> list[str]:
    rel = path.relative_to(ROOT)
    if BASELINE_NAME.search(path.name):
        msg = check_baseline_file(path)
        return [msg] if msg else []

    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return []
    lines = text.splitlines()
    hits: list[str] = []

    i = 0
    while i < len(lines):
        line = lines[i]
        # @SuppressLint(...) possibly split across lines
        if SUPPRESS_LINT.search(line):
            end = closable_annotation_span(lines, i)
            block = "\n".join(lines[i : end + 1])
            if NEWAPI_IN_ARGS.search(block):
                justified = any(is_justified(lines, j) for j in range(i, end + 1))
                if not justified:
                    hits.append(
                        f"{rel}:{i + 1}: @SuppressLint mentions NewApi without a "
                        f"NewApi-ok: justification on this line or the previous line"
                    )
            i = end + 1
            continue

        for match in TOOLS_IGNORE.finditer(line):
            if tools_ignore_has_newapi(match.group(2)) and not is_justified(lines, i):
                hits.append(
                    f"{rel}:{i + 1}: tools:ignore mentions NewApi without a "
                    f"NewApi-ok: justification on this line or the previous line"
                )

        if TARGET_API.search(line) and not is_justified(lines, i):
            hits.append(
                f"{rel}:{i + 1}: @TargetApi without a NewApi-ok: justification "
                f"on this line or the previous line"
            )

        if path.suffix.lower() in {".gradle", ".kts"} and BASELINE_ASSIGN.search(line):
            # Avoid flagging unrelated "baseline" uses by requiring lint nearby
            window = "\n".join(lines[max(0, i - 8) : i + 3])
            if re.search(r"\blint\b", window, re.I) and not is_justified(lines, i):
                hits.append(
                    f"{rel}:{i + 1}: lint baseline assignment without a "
                    f"NewApi-ok: justification on this line or the previous line"
                )
        i += 1
    return hits


def main() -> int:
    hits: list[str] = []
    for path in iter_files():
        hits.extend(check_file(path))
    if hits:
        print("Unjustified NewApi suppression(s):")
        for hit in hits:
            print(hit)
        print(
            "Add a comment on the same line or the previous line, for example "
            "// NewApi-ok: the call is guarded by an SDK_INT check."
        )
        return 1
    print("No unjustified NewApi suppressions.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
