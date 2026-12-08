#!/usr/bin/env python3
"""An iOS test class that assembles a route-1 runtime stops it: `TestGraphs.stopAll()`, last in its `@AfterTest`.

Every graph `FirstPartyLocalRuntime.assembleBase` builds runs sync loops, a scheduler and an index
runner on `Dispatchers.Default`, and nothing else tears them down. A test class that assembles one
and does not stop it leaves those loops running for the rest of the test binary: `:tenshu-sdk-ios-photos`
used to end its suite with ~3 cores busy at idle, the whole pool on CI's 3-core runner, and the reds
landed in whichever class ran next (`PhotosPeopleGroupingTest`, `SyncActivityRowWriteWakesNobodyTest`;
`docs/testing-flakes.md`, category B). `TestGraphs` (`:tenshu-sdk-ios-core`) records each such graph
and the scopes an app runtime registers through `Base.stopsWithTestGraph`; `stopAll()` cancels and
joins them.

So, in every `tenshu-sdk-ios-*/src/iosTest` source: a class that calls `*LocalRuntime.assemble(`,
`*LocalRuntime.install(`, `.assembleBase(` or `FirstPartyLocalRuntime(` must have exactly one
`@AfterTest`, whose last statement is `TestGraphs.stopAll()` (inside a `finally`, `runBlocking { }` or
`runTest { }` that ends the body counts). Last, because a hook that runs
before it (closing a store, awaiting a pass) may still need the graph. A call outside any class (a
top-level helper) obliges every test class in that file. A file whose braces do not balance once
comments and strings are removed fails, since the check cannot tell which class a call is in.

Not counted: `ControlSurface.installRealRuntime` (its Koin graph never reaches `assembleBase`, so
`TestGraphs` does not track it; a test of it closes its own graphs). The match is lexical, one line
at a time: a call split across lines, `with(XLocalRuntime) { assemble(…) }`, an import alias, a
shared helper in another file, or an `@AfterTest` inherited from a base class are not followed.

    scripts/check-test-graphs.py            # exit 1 and name each offender
"""
import importlib.util
import os
import re
import subprocess
import sys

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)

_spec = importlib.util.spec_from_file_location("check_test_koin", os.path.join(HERE, "check-test-koin.py"))
_koin = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(_koin)
code_lines = _koin.code_lines  # comments and string contents removed, one entry per source line

IOS_TEST = re.compile(r"^ios/tenshu-sdk-ios-[^/]+/src/iosTest/.*\.kt$")
# ⚠ A path that stops matching (a module moved) would scan nothing and pass: 96 files when written.
MIN_SCANNED = 50
ASSEMBLES = re.compile(
    r"\w*LocalRuntime\.(?:assemble|install)\s*\("
    r"|\.assembleBase\s*\("
    r"|(?<![\w.])FirstPartyLocalRuntime\s*\("
)
CLASS = re.compile(
    r"^\s*(?:@\w+(?:\([^)]*\))?\s+)*"
    r"(?:(?:private|internal|public|abstract|open|final|data|inner|sealed)\s+)*(?:class|object)\s+(\w+)"
)
AFTER_TEST = re.compile(r"@AfterTest\b")
TEST = re.compile(r"@Test\b")
STOP_ALL_STATEMENT = re.compile(r"TestGraphs\.stopAll\s*\(\s*\)")
# A block whose last statement is the enclosing body's last statement: the stop in `finally`, or in
# a `runBlocking { … }` / `runTest { … }` the teardown runs in.
PASS_THROUGH = re.compile(r"(?:^|\}\s*)finally$|^(?:runBlocking|runTest)\s*(?:\([^()]*\))?$")
CHAR = re.compile(r"'(?:[^'\\\n]|\\.)'")
FUN = re.compile(r"\bfun\s+[`\w]")
CONTINUES = re.compile(r"^(?:finally|catch|else)\b")


def _depths(lines):
    """Brace depth at the start of each line, and the depth after the last line."""
    depths, d = [], 0
    for l in lines:
        depths.append(d)
        d += l.count("{") - l.count("}")
    return depths, d


def _block_end(clean, depths, start):
    """Index of the line that closes the block opened on or after line [start] (None if none opens)."""
    base = depths[start]
    opened = False
    for i in range(start, len(clean)):
        d = depths[i]
        for ch in clean[i]:
            if ch == "{":
                d += 1
                opened = True
            elif ch == "}":
                d -= 1
                if opened and d == base:
                    return i
    return None


def _top_level_classes(clean, depths):
    """[(name, first line, last line or None)] for each class or object declared at depth 0."""
    out = []
    for i, l in enumerate(clean):
        m = CLASS.match(l)
        if m and depths[i] == 0:
            out.append((m.group(1), i, _block_end(clean, depths, i)))
    return out


def _match(text, i, open_ch, close_ch):
    """Index of the bracket closing the one at text[i] (None if it never closes)."""
    d = 0
    for k in range(i, len(text)):
        if text[k] == open_ch:
            d += 1
        elif text[k] == close_ch:
            d -= 1
            if d == 0:
                return k
    return None


def _statements(body):
    """Top-level statements of a block body: split at `;` and line ends outside brackets."""
    out, cur, depth = [], [], 0
    for ch in body:
        if ch in "({[":
            depth += 1
        elif ch in ")}]":
            depth -= 1
        if depth == 0 and ch in ";\n":
            out.append("".join(cur).strip())
            cur = []
        else:
            cur.append(ch)
    out.append("".join(cur).strip())
    merged = []
    for st in (s for s in out if s):
        if merged and (CONTINUES.match(st) or merged[-1].endswith("=")):
            merged[-1] += " " + st
        else:
            merged.append(st)
    return merged


def _ends_with_stop_all(statement):
    """True when [statement] is `TestGraphs.stopAll()`, or a pass-through block whose last statement is."""
    statement = statement.strip()
    if STOP_ALL_STATEMENT.fullmatch(statement):
        return True
    if not statement.endswith("}"):
        return False
    d, k = 0, len(statement) - 1
    while k >= 0:
        if statement[k] == "}":
            d += 1
        elif statement[k] == "{":
            d -= 1
            if d == 0:
                break
        k -= 1
    if k < 0 or not PASS_THROUGH.search(statement[:k].strip()):
        return False
    inner = _statements(statement[k + 1:-1])
    return bool(inner) and _ends_with_stop_all(inner[-1])


def _function_ends_with_stop_all(text):
    """[text] starts at a `fun`; True when that function's last statement is `TestGraphs.stopAll()`."""
    open_paren = text.find("(")
    close_paren = _match(text, open_paren, "(", ")") if open_paren != -1 else None
    if close_paren is None:
        return False
    rest = text[close_paren + 1:]
    m = re.match(r"\s*(?::\s*[\w.<>?, ]+?)?\s*([={])", rest)
    if m is None:
        return False
    at = close_paren + 1 + m.start(1)
    if m.group(1) == "{":
        end = _match(text, at, "{", "}")
        if end is None:
            return False
        body = _statements(text[at + 1:end])
        return bool(body) and _ends_with_stop_all(body[-1])
    # Expression body: up to the line end, or through the block it opens there.
    expr_start = at + 1
    while expr_start < len(text) and text[expr_start] in " \t\n":
        expr_start += 1
    line_end = text.find("\n", expr_start)
    line_end = len(text) if line_end == -1 else line_end
    brace = text.find("{", expr_start, line_end)
    if brace != -1:
        close = _match(text, brace, "{", "}")
        if close is None:
            return False
        line_end = close + 1
    return _ends_with_stop_all(text[expr_start:line_end])


def _after_tests(clean, depths, first, last):
    """Lines of the `@AfterTest` annotations that belong to this class itself, not a nested one."""
    own = depths[first] + 1
    return [i for i in range(first, last + 1) if AFTER_TEST.search(clean[i]) and depths[i] == own]


def _after_test_ends_with_stop_all(clean, depths, at, last):
    j = next((k for k in range(at, last + 1) if FUN.search(clean[k])), None)
    if j is None:
        return False
    fun = clean[j]
    return _function_ends_with_stop_all(fun[FUN.search(fun).start():] + "\n" + "\n".join(clean[j + 1:last + 1]))


FIX = ("add `@AfterTest fun stopTestGraphs() = TestGraphs.stopAll()`, or make it the last statement "
       "of the existing @AfterTest")


def problems(name, text):
    # Char literals blanked before the comment/string pass, so `'"'` cannot open a string.
    lines = code_lines(CHAR.sub("' '", text))
    calls = [i for i, l in enumerate(lines) if ASSEMBLES.search(l)]
    if not calls:
        return []
    depths, final = _depths(lines)
    classes = _top_level_classes(lines, depths)
    if final != 0 or any(c[2] is None for c in classes):
        # Fail closed: without class bounds the lint cannot say which class must stop the graph.
        return [f"{name}:{calls[0] + 1}: assembles a route-1 runtime, but its braces do not balance once "
                f"comments and strings are removed (a raw string or nested comment holding one?), so this "
                f"check cannot vouch for it — move the brace out of the literal"]

    def owner(i):
        return next((c for c in classes if c[1] <= i <= c[2]), None)

    def is_test_class(c):
        return any(TEST.search(lines[k]) for k in range(c[1], c[2] + 1))

    obliged = {}
    for i in calls:
        c = owner(i)
        if c is not None and is_test_class(c):
            obliged.setdefault(c, i)
        else:  # a top-level helper, or a helper class: every test class in the file may reach it
            for t in classes:
                if is_test_class(t):
                    obliged.setdefault(t, i)
    found = []
    for (cls, first, last), call in sorted(obliged.items(), key=lambda kv: kv[0][1]):
        after = _after_tests(lines, depths, first, last)
        head = f"{name}:{first + 1}: class {cls} assembles a route-1 runtime (line {call + 1}) but "
        if len(after) > 1:
            found.append(head + f"it has {len(after)} @AfterTest functions, which kotlin.test runs in no set "
                                f"order — fold them into one whose last statement is TestGraphs.stopAll()")
        elif not after:
            found.append(head + "it has no @AfterTest — " + FIX)
        elif not _after_test_ends_with_stop_all(lines, depths, after[0], last):
            found.append(head + "its @AfterTest does not end with TestGraphs.stopAll() — " + FIX)
    return found


def main():
    names = subprocess.run(["git", "ls-files", "-z"], cwd=REPO, capture_output=True,
                           check=True).stdout.decode().split("\0")
    found = []
    scanned = 0
    for name in names:
        if not IOS_TEST.match(name):
            continue
        scanned += 1
        try:
            with open(os.path.join(REPO, name), encoding="utf-8") as f:
                text = f.read()
        except (OSError, UnicodeDecodeError):
            continue
        found += problems(name, text)
    if scanned < MIN_SCANNED:
        print(f"✗ scanned only {scanned} iOS test file(s) — IOS_TEST no longer matches where they live")
        return 1
    if found:
        print("✗ iOS test graphs left running (docs/testing-flakes.md, category B):\n")
        print("\n".join("  " + p for p in found))
        return 1
    print("✓ every iOS test class that assembles a route-1 runtime stops it with TestGraphs.stopAll()")
    return 0


if __name__ == "__main__":
    sys.exit(main())
