#!/usr/bin/env python3
"""GitHub Actions and Docker base images are pinned to a hash, and this keeps the hashes current.

A tag (`actions/checkout@v5`, `node:22-slim`) can be moved to different content by whoever controls
it; a commit hash or an image digest cannot. ⚠ The price is that a pin takes no security update by
itself, so run `--update` regularly (docs/how-to/update-dependencies.md).

    scripts/refresh-pins.py             # every reference is pinned (offline; the commit hook and `android.yml`)
    scripts/refresh-pins.py --update    # move each pin to the newest release of the SAME major / tag

`--update` first checks that each commit is the one its version comment names, and stops if not.
It leaves an action alone while its newest release is under a week old, the same delay
`web/pnpm-workspace.yaml` sets for npm. It needs `gh` signed in, and reads Docker Hub anonymously.
"""
import datetime
import json
import pathlib
import re
import subprocess
import sys
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
MIN_AGE_DAYS = 7
USES = re.compile(r"^(?P<head>\s*(?:- )?uses: )(?P<action>[^\s@#]+)(?:@(?P<ref>\S+))?(?:[ ]+# (?P<version>\S+))?[ ]*$")
FROM = re.compile(
    r"^(?P<head>\s*FROM\s+(?:--platform=\S+\s+)?)(?P<image>[^\s@]+)(?:@(?P<digest>\S+))?(?P<tail>(?:\s+AS\s+(?P<stage>\S+))?)\s*$", re.I)
COPY_FROM = re.compile(r"^\s*(?:COPY|ADD)\s.*--from=(?P<source>\S+)", re.I)
VARIABLE = re.compile(r"\$(\{\w+\}|\w+)")
SHA = re.compile(r"[0-9a-f]{40}")
DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
VERSION = re.compile(r"v\d+\.\d+\.\d+")


def tracked(*patterns):
    out = subprocess.run(["git", "ls-files", "--", *patterns], cwd=ROOT, capture_output=True, text=True, check=True)
    # A file deleted but not yet staged is still listed.
    return [path for path in (ROOT / line for line in out.stdout.splitlines()) if path.is_file()]


def workflows():
    return tracked(".github/workflows/*.yml", ".github/workflows/*.yaml", ".github/actions/**")


def dockerfiles():
    return tracked("*Dockerfile", "*Dockerfile.*")


def action_problems(text):
    for number, line in enumerate(text.splitlines(), 1):
        # Any spelling of the key counts, so a form USES cannot read is reported rather than skipped.
        if line.lstrip().startswith("#") or not re.search(r"\buses[\"']?\s*:", line):
            continue
        match = USES.match(line)
        if match and match["action"].startswith("./"):
            continue
        if not match or not SHA.fullmatch(match["ref"] or "") or not VERSION.fullmatch(match["version"] or ""):
            yield number, "an action must read `owner/name@<40-hex commit> # vX.Y.Z`", line.strip()


def image_problems(text):
    stages = set()
    for number, line in enumerate(text.splitlines(), 1):
        copy = COPY_FROM.match(line)
        if copy:
            source = copy["source"].lower()
            if source not in stages and not source.isdigit():
                yield number, "copy from a stage, and give the image its own pinned `FROM … AS` line", line.strip()
            continue
        if not re.match(r"\s*FROM\s", line, re.I):
            continue
        match = FROM.match(line)
        # An earlier stage, the empty image, or an image the caller passes in whole (`FROM ${BASE_IMAGE}`).
        exempt = match and not match["digest"] and (
            match["image"].lower() in stages | {"scratch"} or VARIABLE.fullmatch(match["image"]))
        if not exempt and not (match and "$" not in match["image"] and ":" in match["image"]
                               and DIGEST.fullmatch(match["digest"] or "")):
            yield number, "a base image must read `name:tag@sha256:<digest>`", line.strip()
        # ⚠ After the check: in `FROM busybox AS busybox` the image is not the stage.
        if match and match["stage"]:
            stages.add(match["stage"].lower())


def check():
    found = 0
    for paths, problems in ((workflows(), action_problems), (dockerfiles(), image_problems)):
        for path in paths:
            for number, why, line in problems(path.read_text()):
                print(f"{path.relative_to(ROOT)}:{number}: {why}\n    {line}")
                found += 1
    if found:
        print(f"\n{found} unpinned reference(s). Why, and how to add one: docs/how-to/update-dependencies.md")
    return 1 if found else 0


def gh(path):
    out = subprocess.run(["gh", "api", "--paginate", "--slurp", path], capture_output=True, text=True, check=True)
    return json.loads(out.stdout)


def newest(releases, major, today):
    """The highest old-enough `v<major>.x.y` among GitHub's [releases], or None."""
    ok = []
    for release in releases:
        tag = release["tag_name"]
        if release["draft"] or release["prerelease"] or not VERSION.fullmatch(tag):
            continue
        parts = tuple(int(p) for p in tag[1:].split("."))
        published = datetime.date.fromisoformat(release["published_at"][:10])
        if parts[0] == major and (today - published).days >= MIN_AGE_DAYS:
            ok.append((parts, tag))
    return max(ok)[1] if ok else None


def action_pin(action, ref, version, today):
    repo = "/".join(action.split("/")[:2])
    named = gh(f"repos/{repo}/commits/{version}")[0]["sha"]
    if named != ref:
        raise SystemExit(f"⚠ {action}@{ref} is NOT {version}, which is {named}. Find out where it came from.")
    releases = [r for page in gh(f"repos/{repo}/releases?per_page=100") for r in page]
    tag = newest(releases, int(version[1:].split(".")[0]), today)
    # Never backwards: a pin newer than every old-enough release stays.
    if tag is None or tuple(map(int, tag[1:].split("."))) <= tuple(map(int, version[1:].split("."))):
        return None
    return gh(f"repos/{repo}/commits/{tag}")[0]["sha"], tag


def image_digest(image):
    name, tag = image.split(":")
    if "." in name.split("/")[0]:
        raise SystemExit(f"{image}: only Docker Hub images are supported")
    repo = name if "/" in name else f"library/{name}"
    auth = f"https://auth.docker.io/token?service=registry.docker.io&scope=repository:{repo}:pull"
    token = json.load(urllib.request.urlopen(auth, timeout=30))["token"]
    accept = "application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json"
    request = urllib.request.Request(
        f"https://registry-1.docker.io/v2/{repo}/manifests/{tag}", method="HEAD",
        headers={"Authorization": f"Bearer {token}", "Accept": accept})
    with urllib.request.urlopen(request, timeout=30) as response:
        # ⚠ The INDEX digest, never one platform's: the images are built for amd64 and arm64.
        if "index" not in response.headers["Content-Type"] and "list" not in response.headers["Content-Type"]:
            raise SystemExit(f"{image}: the registry answered a single-platform manifest")
        digest = response.headers["Docker-Content-Digest"]
    if not DIGEST.fullmatch(digest or ""):
        raise SystemExit(f"{image}: no digest in the registry's answer")
    return digest


def update():
    if check():
        return 1
    today, pins, digests = datetime.date.today(), {}, {}

    def action_line(match):
        key = (match["action"], match["ref"], match["version"])
        if match["action"].startswith("./"):
            return match[0]
        if key not in pins:
            pins[key] = action_pin(*key, today)
            print(f"{key[0]} {key[2]} -> {pins[key][1] if pins[key] else 'current'}")
        return f"{match['head']}{key[0]}@{pins[key][0]} # {pins[key][1]}" if pins[key] else match[0]

    def image_line(match):
        image = match["image"]
        if not match["digest"]:
            return match[0]
        if image not in digests:
            digests[image] = image_digest(image)
            print(f"{image} -> {'current' if digests[image] == match['digest'] else digests[image]}")
        return f"{match['head']}{image}@{digests[image]}{match['tail']}"

    for paths, pattern, replace in ((workflows(), USES, action_line), (dockerfiles(), FROM, image_line)):
        for path in paths:
            old = path.read_text()
            new = "\n".join(pattern.sub(replace, line) for line in old.split("\n"))
            if new != old:
                path.write_text(new)
    return check()


if __name__ == "__main__":
    if sys.argv[1:] not in ([], ["--update"]):
        raise SystemExit(__doc__)
    sys.exit(update() if sys.argv[1:] else check())
