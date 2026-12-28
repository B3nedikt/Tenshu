#!/usr/bin/env python3
"""Refuse a website that would stop the released apps from syncing (core-schema-evolution.md §7.12).

The first synced write of a service's data raises the realm to the version the writer records, and an
app that declares a lower one stops receiving everything until it is updated. So the site may not
record a service above the version the released apps declare.

Compares this tree with the commit in store/released-apps.json:
  - a service declared above the released version needs an entry in WebVersionCaps.kt, at or below it;
  - an entry is valid only if every layout the released apps know is unchanged, and it names every
    stored type added since (a write containing one still records the true version);
  - a constant is unchanged while it exists: it has no fields, so a new parent moves no byte;
  - a changed type named in RETURNED_ONLY is passed over, unless the lists show it as a keyed row or a stored field;
  - an entry is refused when a constant or a `valueProperty` was added since: an old app cannot read
    an existing row that holds one, and the writer does not look for either.

Reads the two committed lists, PinnedServiceVersions.kt and schema-shape-baseline.txt, which tests
hold to the code, and the sources for `valueProperty`, which no list holds. Run by deploy/build-apex-image.sh. `--released <ref>` compares with another commit.
"""
import argparse
import json
import re
import subprocess
import sys
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RELEASED = "store/released-apps.json"
VERSIONS = "ios/tenshu-sdk-ios-core/src/serviceVersionPin/kotlin/org/tenshu/sdk/ios/PinnedServiceVersions.kt"
SHAPES = "tooling/system-test-utils/src/test/resources/schema-shape-baseline.txt"
CAPS = "tenshu-sdk-js/src/jsMain/kotlin/app/tenshu/sdk/internal/WebVersionCaps.kt"
CORE = "tenshu/core"
CONSTANT = "constant@"
RETURN = "tenshu/core/schema/operation/<return>@"
# Types that only an operation returns: they never reach a store or another device, so a change to one
# holds no cap back. ⚠ Named by hand, because the lists cannot prove it (a list field and a generic slot
# name no element type). Add one only after reading where its values go; `returned_only` checks the rest.
RETURNED_ONLY = frozenset({"tenshu/mail/syncResult"})


def parse_versions(text):
    core = re.search(r"CORE_FORMAT_VERSION: Int = (\d+)", text)
    services = dict(re.findall(r'^\s*"(tenshu/[^"]+)" to (\d+),', text, re.M))
    if not core or not services:
        raise ValueError(f"no versions found in {VERSIONS}")
    return {CORE: int(core[1]), **{k: int(v) for k, v in services.items()}}


def parse_shapes(text):
    """type id -> (service id, fields). The version column is left out: it moves with every bump.

    Reads the list with or without the data/API class column, since the released commit may predate
    it, and leaves the class out: it says who can receive a type, not how one is laid out. The
    trailing `@open|` lines are not types.
    """
    shapes = {}
    for line in text.splitlines():
        if line and not line.startswith(("#", "@")):
            type_id, service, _version, fields = line.split("|", 3)
            head, bar, rest = fields.partition("|")
            if bar and head in ("data", "api"):
                fields = rest
            shapes[type_id] = (service, fields)
    if not shapes:
        raise ValueError(f"no layouts found in {SHAPES}")
    return shapes


def parse_caps(text):
    """service id -> (version, types). Every `RecordedVersionCap(` must parse, or the check is blind to it."""
    code = re.sub(r"/\*.*?\*/|//[^\n]*", "", text, flags=re.S)
    found = re.findall(
        r'RecordedVersionCap\(\s*"([^"]+)",\s*version = (\d+),\s*typesSince = (?:setOf\(([^)]*)\)|emptySet\(\)),?\s*\)', code
    )
    if len(found) != code.count("RecordedVersionCap("):
        raise ValueError(f"an entry in {CAPS} is not written as this check reads it")
    return {service: (int(version), set(re.findall(r'"([^"]+)"', types))) for service, version, types in found}


def layouts_of(service, shapes):
    """The service's layouts a synced row can hold: every one but the operations'."""
    return {
        type_id: fields
        for type_id, (owner, fields) in shapes.items()
        if owner == service and "tenshu/core/schema/operation/<return>" not in fields
    }


def same_layout(before, now):
    """Whether a released app reads what this tree writes of the type.

    A constant has no fields: it is stored and sent as its id, and a reader resolves the id in its
    own registry. So a constant still present is unchanged whatever its parent is now. ⚠ That passes
    over a constant moved to another family, which an old app goes on reading as a member of the old one.
    """
    if now is None:
        return False
    return now == before or (before.startswith(CONSTANT) and now.startswith(CONSTANT))


def returned_only(type_id, shapes):
    """Whether the lists agree: an operation returns it, it has no `dataIdProvider`, and no stored layout has a field of it.

    ⚠ Not proof that it is no row: an entity keyed another way has no `dataIdProvider` line either.
    """
    if type_id not in shapes or f"{type_id}/dataIdProvider" in shapes:
        return False
    returned = held = False
    for other, (_owner, fields) in shapes.items():
        fields = [field.rstrip("?") for field in fields.split(",")]
        if any(field.startswith(RETURN) for field in fields):  # an operation: its parameters, then what it returns
            returned = returned or RETURN + type_id in fields
        elif other != type_id:
            held = held or any(field.endswith("@" + type_id) for field in fields)
    return returned and not held


def value_properties(service, sources):
    """Every `valueProperty(` line of the service's folder under services/, from {path: text}."""
    homes = {path.split("/")[1] for path, text in sources.items() if f'const val ID = "{service}"' in text}
    if len(homes) != 1:
        raise ValueError(f"{service}: cannot tell its folder under services/ ({sorted(homes) or 'none'})")
    home = f"services/{homes.pop()}/"
    return Counter(
        line.strip()
        for path, text in sources.items()
        if path.startswith(home)
        for line in text.splitlines()
        if "valueProperty(" in line
    )


def problems(declared, caps, shapes, released, released_shapes, added_properties=None, never_stored=RETURNED_ONLY):
    out = []
    for service in sorted(caps.keys() - declared.keys()):
        out.append(f"{service}: has a cap, but the site does not declare it")
    for service, version in sorted(declared.items()):
        known = released.get(service)
        cap = caps.get(service)
        recorded = min(version, cap[0]) if cap else version
        if known is None:
            out.append(f"{service}: the released apps do not have this service at all")
        elif recorded > known:
            what = f"capped at v{cap[0]}" if cap else "with no cap"
            out.append(f"{service}: the site records v{version} {what}, the released apps know v{known}")
        if not cap:
            continue
        # A reader at the declared version upcasts a block from the version its stamp names, so
        # a cap under what the apps know would run their own steps over bytes already past them.
        if known is not None and cap[0] < known:
            out.append(f"{service}: capped at v{cap[0]}, below the v{known} the released apps know")
        before, now = layouts_of(service, released_shapes), layouts_of(service, shapes)
        for t in sorted(before):
            if t in never_stored and returned_only(t, shapes) and returned_only(t, released_shapes):
                continue
            if not same_layout(before[t], now.get(t)):
                out.append(f"{service}: cannot be capped, {t} {'changed' if t in now else 'is gone'} since the released apps")
        # A trait such as `<type>/dataIdProvider` is part of its type.
        new = {t for t in now.keys() - before.keys() if t.rsplit("/", 1)[0] not in now}
        for t in sorted(t for t in new if now[t].startswith(CONSTANT)):
            out.append(f"{service}: cannot be capped, the constant {t} was added since the released apps")
        for line in (added_properties or {}).get(service, []):
            out.append(f"{service}: cannot be capped, a value property was added since the released apps: {line}")
        for t in sorted(t for t in new - cap[1] if not now[t].startswith(CONSTANT)):
            out.append(f"{service}: the cap does not name {t}, added since the released apps")
        for t in sorted(cap[1] - now.keys()):
            out.append(f"{service}: the cap names {t}, which is not one of its types")
    return out


def main():
    args = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    args.add_argument("--released", help=f"commit the released apps were built from (default: {RELEASED})")
    released_ref = args.parse_args().released
    version = "?"
    if not released_ref:
        record = json.loads((ROOT / RELEASED).read_text())
        released_ref, version = record["commit"], record["version"]

    def at_release(path):
        result = subprocess.run(["git", "show", f"{released_ref}:{path}"], cwd=ROOT, capture_output=True, text=True)
        if result.returncode:
            sys.exit(f"cannot read {path} at {released_ref}: {result.stderr.strip()}\n(a shallow clone needs: git fetch origin {released_ref})")
        return result.stdout

    def sources(*ref):
        """{path: the lines naming a service or a value property}, of this tree or of a commit."""
        command = ["git", "grep", "-zE", r'const val ID = "tenshu/|valueProperty\(', *ref, "--", "services"]
        result = subprocess.run(command, cwd=ROOT, capture_output=True, text=True)
        if result.returncode:
            sys.exit(f"cannot search services/ {ref}: {result.stderr.strip()}")
        texts = {}
        for hit in result.stdout.splitlines():
            path, line = hit.split("\0", 1)
            path = path.removeprefix(f"{ref[0]}:") if ref else path
            texts[path] = texts.get(path, "") + line + "\n"
        return texts

    declared = parse_versions((ROOT / VERSIONS).read_text())
    caps = parse_caps((ROOT / CAPS).read_text())
    released = parse_versions(at_release(VERSIONS))
    now, before = sources(), sources(released_ref)
    added = {s: sorted((value_properties(s, now) - value_properties(s, before)).elements()) for s in caps}
    found = problems(
        declared, caps, parse_shapes((ROOT / SHAPES).read_text()), released, parse_shapes(at_release(SHAPES)), added
    )
    if found:
        print(f"This website would stop the released apps ({version}, {released_ref}) from syncing:", file=sys.stderr)
        for line in found:
            print(f"  - {line}", file=sys.stderr)
        print(
            "Release the apps first and update store/released-apps.json, or cap the service in\n"
            f"{CAPS} (core-schema-evolution.md §7.12).",
            file=sys.stderr,
        )
        return 1
    for service, (cap, _types) in sorted(caps.items()):
        if released.get(service, 0) >= declared[service]:
            print(f"note: the cap on {service} is no longer needed, the released apps know v{declared[service]}")
    print(f"web schema versions: safe for the released apps ({version}, {released_ref})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
