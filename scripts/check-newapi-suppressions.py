#!/usr/bin/env python3
"""Fail if a NewApi suppression appears without a justification comment.

A suppression is allowed only when the same line or the previous line
carries a comment such as ``NewApi-ok: reason``. The reason must not be
empty. Scans app, library and CI sources. Build outputs are ignored.

Forms checked:

* ``@SuppressLint("NewApi")`` (Java or Kotlin, including ``@file:``)
* ``@SuppressWarnings("NewApi")`` and ``@Suppress("NewApi")``, including
  ``@file:Suppress`` and multi-argument lists that contain ``NewApi``
* ``//noinspection NewApi``
* ``tools:ignore`` that includes NewApi
* ``@TargetApi`` without a justification
* a lint baseline file, any ``lint.xml``, or a Gradle ``lintConfig``
  reference (each needs a ``NewApi-ok:`` justification, because any of
  them can silence NewApi)
* Gradle ``lint { disable/ignore += 'NewApi' }`` (and ``lintOptions``)
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

SKIP_DIRS = {".git", "build", ".gradle", ".idea", "__pycache__"}

# Source and config files where a suppression or baseline could be added.
TEXT_SUFFIXES = {".java", ".kt", ".kts", ".xml", ".gradle", ".properties", ".yml", ".yaml"}

# lint-baseline.xml, not res/drawable/ic_baseline_*.xml
BASELINE_NAME = re.compile(r"(^|[-_])lint-baseline(-.*)?\.xml$", re.I)
LINT_XML_NAME = re.compile(r"^lint\.xml$", re.I)

# SuppressLint / SuppressWarnings / Suppress, optional @file: and qualifier.
# Longer names come first so @Suppress does not consume @SuppressLint.
SUPPRESS_ANNOTATION = re.compile(
    r"@\s*(?:file\s*:\s*)?(?:\w+\s*\.\s*)*(?:SuppressLint|SuppressWarnings|Suppress)\b"
)
NEWAPI_IN_ARGS = re.compile(r"""['"]NewApi['"]""")
TOOLS_IGNORE = re.compile(r"""tools\s*:\s*ignore\s*=\s*(['"])(.*?)\1""", re.I | re.S)
TARGET_API = re.compile(r"@\s*(?:android\s*\.\s*annotation\s*\.\s*)?TargetApi\b")
BASELINE_ASSIGN = re.compile(r"\bbaseline(?:File)?\s*=")
LINT_CONFIG = re.compile(r"\blintConfig\b")
# disable/ignore as a lint option, not checkOnly or fatal.
DISABLE_IGNORE = re.compile(r"\b(?:disable|ignore)\b")
NOINSPECTION = re.compile(r"(?://|/\*)\s*noinspection\b", re.I)
JUSTIFIED = re.compile(r"NewApi-ok:\s*\S")

# tools:ignore and noinspection values are comma-separated issue ids.
IGNORE_ID = re.compile(r"(?:^|,)\s*NewApi\s*(?=,|$)")
# After //noinspection, ids run to end of line or close of block comment.
NOINSPECTION_IDS = re.compile(r"(?://|/\*)\s*noinspection\b(.*?)(?:\*/)?$", re.I)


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
        if (
            path.suffix.lower() in TEXT_SUFFIXES
            or BASELINE_NAME.search(path.name)
            or LINT_XML_NAME.search(path.name)
        ):
            files.append(path)
    return files


def check_justified_config_file(path: Path, kind: str) -> str | None:
    rel = path.relative_to(ROOT)
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError as exc:
        return f"{rel}: cannot read {kind} file: {exc}"
    head = "\n".join(text.splitlines()[:20])
    if JUSTIFIED.search(head):
        return None
    return (
        f"{rel}: {kind} file with no NewApi-ok: justification in the first 20 lines"
    )


def closable_span(lines: list[str], start: int, openers: str, closers: str) -> int:
    """Last line of a possibly multi-line construct starting at start."""
    counts = {c: 0 for c in openers + closers}
    opener_set = set(openers)
    closer_set = set(closers)
    pair = {")": "(", "]": "[", "}": "{"}
    seen_open = False
    for i in range(start, min(start + 20, len(lines))):
        for ch in lines[i]:
            if ch in opener_set:
                counts[ch] += 1
                seen_open = True
            elif ch in closer_set:
                counts[ch] += 1
        if not seen_open:
            return start
        balanced = True
        for closer, opener in pair.items():
            if closer in counts and counts[closer] < counts.get(opener, 0):
                balanced = False
                break
        if balanced:
            return i
    return min(start + 19, len(lines) - 1)


def closable_annotation_span(lines: list[str], start: int) -> int:
    return closable_span(lines, start, "(", ")")


def annotation_name(block: str) -> str:
    match = SUPPRESS_ANNOTATION.search(block)
    if not match:
        return "@Suppress"
    token = re.sub(r"\s+", "", match.group(0))
    for name in ("SuppressLint", "SuppressWarnings", "Suppress"):
        if token.endswith(name):
            if token.startswith("@file:"):
                return f"@file:{name}"
            return f"@{name}"
    return token


def gradle_lint_window(lines: list[str], index: int) -> str:
    return "\n".join(lines[max(0, index - 16) : index + 3])


def has_lint_context(window: str) -> bool:
    return re.search(r"\blint(?:Options)?\b", window, re.I) is not None


def check_file(path: Path) -> list[str]:
    rel = path.relative_to(ROOT)
    if BASELINE_NAME.search(path.name):
        msg = check_justified_config_file(path, "lint baseline")
        return [msg] if msg else []
    if LINT_XML_NAME.search(path.name):
        msg = check_justified_config_file(path, "lint.xml")
        return [msg] if msg else []

    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return []
    lines = text.splitlines()
    hits: list[str] = []
    gradle_like = path.suffix.lower() in {".gradle", ".kts"}

    i = 0
    while i < len(lines):
        line = lines[i]

        if SUPPRESS_ANNOTATION.search(line):
            end = closable_annotation_span(lines, i)
            block = "\n".join(lines[i : end + 1])
            if NEWAPI_IN_ARGS.search(block):
                justified = any(is_justified(lines, j) for j in range(i, end + 1))
                if not justified:
                    name = annotation_name(block)
                    hits.append(
                        f"{rel}:{i + 1}: {name} mentions NewApi without a "
                        f"NewApi-ok: justification on this line or the previous line"
                    )
            i = end + 1
            continue

        noinspect = NOINSPECTION_IDS.search(line)
        if noinspect and tools_ignore_has_newapi(noinspect.group(1)) and not is_justified(lines, i):
            hits.append(
                f"{rel}:{i + 1}: //noinspection mentions NewApi without a "
                f"NewApi-ok: justification on this line or the previous line"
            )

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

        if gradle_like and BASELINE_ASSIGN.search(line):
            window = gradle_lint_window(lines, i)
            if has_lint_context(window) and not is_justified(lines, i):
                hits.append(
                    f"{rel}:{i + 1}: lint baseline assignment without a "
                    f"NewApi-ok: justification on this line or the previous line"
                )

        if gradle_like and LINT_CONFIG.search(line) and not is_justified(lines, i):
            hits.append(
                f"{rel}:{i + 1}: lintConfig reference without a "
                f"NewApi-ok: justification on this line or the previous line"
            )

        if gradle_like and DISABLE_IGNORE.search(line):
            end = closable_span(lines, i, "([", ")]")
            block = "\n".join(lines[i : end + 1])
            window = gradle_lint_window(lines, i) + "\n" + block
            # Only lint disable/ignore options, and only when NewApi is an id.
            if (
                has_lint_context(window)
                and NEWAPI_IN_ARGS.search(block)
                and not any(is_justified(lines, j) for j in range(i, end + 1))
            ):
                # Avoid flagging a later option on the same line after we
                # already consumed a multi-line disable list.
                hits.append(
                    f"{rel}:{i + 1}: lint disable/ignore mentions NewApi without a "
                    f"NewApi-ok: justification on this line or the previous line"
                )
            if end > i:
                i = end + 1
                continue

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
