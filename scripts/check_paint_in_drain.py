#!/usr/bin/env python3
"""Fail if AppInbox drain-reachable code calls full local paint helpers.

See docs/paint-in-drain-analysis-plan.md and scripts/paint_in_drain_allowlist.json.

Usage (repo root):
  python scripts/check_paint_in_drain.py
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ALLOWLIST_PATH = ROOT / "scripts" / "paint_in_drain_allowlist.json"

# Start of a function definition (return type + optional Class:: + name + '(').
FN_HEAD = re.compile(
    r"^(?:static\s+|inline\s+)*"
    r"(?:[\w:<>\*\&\s]+?)\s+"
    r"(?:(\w+)::)?(\w+)\s*\("
)
CALL = re.compile(r"\b([A-Za-z_]\w*)\s*\(")


def normalize(p: str) -> str:
    return p.replace("\\", "/")


def load_allowlist() -> dict:
    return json.loads(ALLOWLIST_PATH.read_text(encoding="utf-8"))


def _skip_line(stripped: str) -> bool:
    return (
        not stripped
        or stripped.startswith("//")
        or stripped.startswith("#")
        or stripped.startswith("*")
        or stripped.startswith("using ")
        or stripped.startswith("namespace ")
    )


def extract_functions(path: Path) -> dict[str, str]:
    """Map bare function name -> body text (best-effort; multi-line signatures OK)."""
    text = path.read_text(encoding="utf-8", errors="replace")
    lines = text.splitlines()
    funcs: dict[str, str] = {}
    i = 0
    while i < len(lines):
        line = lines[i]
        stripped = line.strip()
        if _skip_line(stripped):
            i += 1
            continue
        # Prototypes / trailing commas alone are not heads.
        if stripped.endswith(";") and "{" not in stripped:
            i += 1
            continue
        m = FN_HEAD.match(line.rstrip())
        if not m:
            i += 1
            continue
        name = m.group(2)
        # Control keywords that look like FN_HEAD with weird types.
        if name in {
            "if",
            "for",
            "while",
            "switch",
            "return",
            "sizeof",
            "catch",
        }:
            i += 1
            continue

        # Collect signature lines until '{' or ';' (declaration).
        sig_lines = [line]
        j = i
        found_brace = "{" in line
        is_decl = False
        while not found_brace and j + 1 < len(lines):
            j += 1
            sig_lines.append(lines[j])
            s = lines[j].strip()
            if s.endswith(";") and "{" not in lines[j]:
                is_decl = True
                break
            if "{" in lines[j]:
                found_brace = True
                break
            # Safety: huge template / macro — abort
            if j - i > 12:
                break
        if is_decl or not found_brace:
            i += 1
            continue

        brace_line = j
        depth = 0
        chunks: list[str] = []
        for k in range(brace_line, len(lines)):
            for ch in lines[k]:
                if ch == "{":
                    depth += 1
                elif ch == "}":
                    depth -= 1
            chunks.append(lines[k])
            if depth == 0 and k > brace_line:
                # Prefer first definition if duplicates (static overloads rare here).
                funcs.setdefault(name, "\n".join(chunks))
                i = k + 1
                break
        else:
            i += 1
    return funcs


def direct_calls(body: str, names: set[str]) -> set[str]:
    found: set[str] = set()
    no_line = re.sub(r"//.*?$", "", body, flags=re.M)
    no_block = re.sub(r"/\*.*?\*/", "", no_line, flags=re.S)
    for m in CALL.finditer(no_block):
        cal = m.group(1)
        if cal in names:
            found.add(cal)
    if re.search(r"\bpush_list\s*\(", no_block):
        found.add("push_list")
    return found


def exception_ok(exceptions: list, file: str, function: str, callee: str) -> bool:
    file = normalize(file)
    for ex in exceptions:
        if (
            normalize(ex["file"]) == file
            and ex["function"] == function
            and ex["callee"] == callee
        ):
            return True
    return False


def arrow_join(chain: list[tuple[str, str]]) -> str:
    parts = []
    for f, n in chain:
        parts.append(f"{f}::{n}" if f else n)
    return " -> ".join(parts)


def main() -> int:
    # Windows consoles often use cp1252; keep ASCII in status lines.
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass

    cfg = load_allowlist()
    forbidden = set(cfg["forbidden_callees"])
    track = forbidden | {"push_list"}
    exceptions = cfg["exceptions"]

    files_needed: set[str] = set()
    for s in cfg["seeds"]:
        files_needed.add(normalize(s["file"]))
    for e in cfg.get("cross_file_edges", []):
        files_needed.add(normalize(e["from_file"]))
        files_needed.add(normalize(e["to_file"]))

    file_funcs: dict[str, dict[str, str]] = {}
    for rel in sorted(files_needed):
        path = ROOT / rel
        if not path.exists():
            print(f"FAIL missing file {rel}")
            return 1
        file_funcs[rel] = extract_functions(path)

    def key(f: str, n: str) -> tuple[str, str]:
        return (normalize(f), n)

    edges: dict[tuple[str, str], set[tuple[str, str]]] = {}

    for rel, funcs in file_funcs.items():
        defined = set(funcs.keys())
        for name, body in funcs.items():
            cals = direct_calls(body, defined | track)
            out: set[tuple[str, str]] = set()
            for c in cals:
                if c in track:
                    out.add(("", c))
                elif c in defined:
                    out.add(key(rel, c))
            edges[key(rel, name)] = out

    for e in cfg.get("cross_file_edges", []):
        fr = key(e["from_file"], e["from_function"])
        to = key(e["to_file"], e["to_function"])
        edges.setdefault(fr, set()).add(to)

    violations: list[str] = []
    extract_misses: list[str] = []

    for seed in cfg["seeds"]:
        start = key(seed["file"], seed["function"])
        if start[1] not in file_funcs.get(start[0], {}):
            extract_misses.append(f"{start[0]}::{start[1]}")
            continue
        stack = [start]
        seen = {start}
        path_from: dict[tuple[str, str], list[tuple[str, str]]] = {start: [start]}
        while stack:
            cur = stack.pop()
            for nxt in edges.get(cur, ()):
                if nxt[0] == "":
                    callee = nxt[1]
                    caller_file, caller_fn = cur
                    if exception_ok(exceptions, caller_file, caller_fn, callee):
                        continue
                    chain = path_from[cur] + [nxt]
                    violations.append(arrow_join(chain) + "  (not allowlisted)")
                    continue
                if nxt not in seen:
                    seen.add(nxt)
                    path_from[nxt] = path_from[cur] + [nxt]
                    stack.append(nxt)

    for seed in cfg["seeds"]:
        rel = normalize(seed["file"])
        fn = seed["function"]
        body = file_funcs.get(rel, {}).get(fn, "")
        if not body:
            continue
        for callee in direct_calls(body, track):
            if callee in track and not exception_ok(exceptions, rel, fn, callee):
                msg = f"{rel}::{fn} -> {callee}  (not allowlisted)"
                if msg not in violations:
                    violations.append(msg)

    if extract_misses:
        print("FAIL could not extract seed functions:")
        for m in extract_misses:
            print(f"  {m}")
        return 1

    if violations:
        print("PAINT-IN-DRAIN VIOLATIONS:")
        for v in sorted(set(violations)):
            print(f"  {v}")
        print(
            "\nUpdate scripts/paint_in_drain_allowlist.json only with expiry + "
            "reason, or migrate to mark_paint_pending. See "
            "docs/paint-in-drain-analysis-plan.md"
        )
        return 1

    print("paint-in-drain check OK")
    for ex in exceptions:
        if ex.get("expires"):
            print(
                f"  debt: {ex['file']}::{ex['function']} -> {ex['callee']} "
                f"expires {ex['expires']}"
            )
    return 0


if __name__ == "__main__":
    sys.exit(main())
