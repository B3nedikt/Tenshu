"""Where each Gradle module's folder is, without asking Gradle.

A module's folder is always named exactly after its project: at the repository root, directly in a
flat group (`libs/app-outbox/`) or two levels down in a nested one
(`services/file/file-service-proxy/`).
⚠ `settings.gradle.kts` places the projects by the same rule: change one, change both.
"""
import glob
import os

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
# A flat group holds modules directly (libs/<module>); a nested one by family (services/<svc>/<module>).
FLAT_GROUPS = ["platform", "libs", "ui", "servers", "ios", "tooling"]
NESTED_GROUPS = ["services", "apps"]
# Every module folder, relative to the root, as a glob.
MODULE_GLOBS = ["*"] + [f"{g}/*" for g in FLAT_GROUPS] + [f"{g}/*/*" for g in NESTED_GROUPS]


def module_dirs(root=ROOT):
    """{project name: folder relative to [root]} for every folder holding a build.gradle.kts."""
    found = {}
    for pattern in MODULE_GLOBS:
        for build in glob.glob(os.path.join(root, pattern, "build.gradle.kts")):
            rel = os.path.relpath(os.path.dirname(build), root)
            found[os.path.basename(rel)] = rel
    return found


def module_dir(name, root=ROOT):
    """The folder of module [name] (`file-service` or `:file-service`), absolute."""
    name = name.lstrip(":")
    rel = module_dirs(root).get(name)
    return os.path.join(root, rel if rel else name)


def test_result_files(task="*", module="*", root="."):
    """Every JUnit XML under a module's `build/test-results/<task>/`, as (module name, path)."""
    out = []
    for pattern in MODULE_GLOBS:
        base = pattern.rsplit("*", 1)[0] + module  # the last `*` is the module's own folder
        for path in glob.glob(os.path.join(root, base, "build", "test-results", task, "TEST-*.xml")):
            # <module>/build/test-results/<task>/TEST-x.xml
            out.append((os.path.normpath(path).split(os.sep)[-5], path))
    return out
