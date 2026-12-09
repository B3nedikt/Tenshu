#!/usr/bin/env bash
#
# Run the JVM/desktop/Android gate so that a green result MEANS something.
#
# ⚠⚠ Why this exists. `./gradlew desktopTest jvmTest test` run a second time reports
# `BUILD SUCCESSFUL` having executed **zero** test tasks — every one is UP-TO-DATE from the run
# before. Measured on clean master: `1907 actionable tasks: 180 executed, 1727
# up-to-date`, of which **0** were test tasks and 92 were skipped. The line still says
# "1907 actionable tasks", so nothing about the output looks unusual.
#
# That turns the most natural verification habit — "it failed, let me re-run it" — into a
# guaranteed green, because a task you made pass in a targeted module run is UP-TO-DATE too
# (docs/tech-debt.md, "The full gate is flaky under parallel load").
#
# So: delete every test-results dir first, then REFUSE to report success unless enough test tasks
# actually ran.
#
# It also runs the Kotlin/JS TEST line (which the test line above cannot reach) and compiles the two
# lanes it cannot — Kotlin/JS and Kotlin/Native — because
# a gate that silently covers three of five targets is the same class of lie as an UP-TO-DATE test.
#
# Usage:
#   scripts/run-gate.sh            # one gate run + both compile lanes
#   scripts/run-gate.sh 3          # three test runs (the lanes still run once — they are compiles)
#   scripts/run-gate.sh --quick    # only what this branch's change can break (below)
#   scripts/run-gate.sh --linux    # the Linux desktop lane (below); Linux hosts only
#
# `--quick` runs the same lines — tests, JS tests, both compile lanes — but only for the modules
# the change touches and every module that depends on them (`scripts/lib/affected_modules.py`,
# against the merge-base with `origin/master`, working tree included; `TENSHU_GATE_BASE=<ref>` to
# change that). It is the per-round check. ⚠⚠ The full gate is still what a merge of shared code
# and every public sync owe: the quick one follows the code graph only, and it falls back to the
# full gate by itself when a build file, the gate itself, or a file outside every module changes.
#
# `--linux` is the Linux desktop lane (docs/proposals/desktop-linux-port.md, L1): every `desktopTest`
# and `jvmTest`, and the `test` of the pure-JVM modules, on a Linux host. It answers one question,
# "does the desktop suite hold on Linux", so it leaves out what answers another: the Android unit and
# host tests, the JS test line and both compile lanes. Like every other mode it refuses to report
# green unless enough test tasks really executed. ⚠⚠ It then names every test that was SKIPPED and
# why: a test that only holds on macOS or Windows passes vacuously unless it says it did not run, and
# a lane that hides those would be reporting a smaller suite as the whole one.
#
# Env:
#   TENSHU_GATE_SKIP_LANES=1       # tests only. Prints what it did NOT verify; never silent.
#   TENSHU_GATE_ACCEPT_MODULE_LOSS=1
#   TENSHU_GATE_NO_LOCK=1          # do not queue behind other gates (scripts/lib/gate-lock.sh)
#   TENSHU_GATE_SKIP_POSTGRES=1    # no throwaway Postgres for commerce. Prints NOT VERIFIED; never silent.
#
# A test task that hangs is stopped by the build, not by this script: every `Test` task has a
# 20-minute limit (root build.gradle.kts, `-Ptenshu.testTaskTimeoutMinutes=N`), and a task that
# fails that way — or because its worker was killed or crashed — is named below even though it
# leaves no failing test in its results.
#
# ⚠ Still NOT covered: **Swift**. Nothing here compiles a line of it — `scripts/ios-smoke.sh
# --build-only <app>` is the only thing that does. Nor the iOS *test suite* (`iosTestCheck`), which
# carries a known red.

set -uo pipefail

# Queue behind any other gate or smoke run on this machine — see the file for why.
# shellcheck source=scripts/lib/gate-lock.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib/gate-lock.sh"
tenshu_gate_lock "$0" "$@"

QUICK=""
LINUX_LANE=""
case "${1:-}" in
  --quick) QUICK=1; shift ;;
  --linux) LINUX_LANE=1; shift ;;
esac
RUNS="${1:-1}"
# ⚠⚠ One flag, then an optional count. A second flag would land in RUNS, `seq 1 --quick` prints an
# error and yields nothing, the loop runs zero times and the script exits 0 having run no test.
case "$RUNS" in
  '' | *[!0-9]* | 0)
    echo "  RED  usage: scripts/run-gate.sh [--quick | --linux] [RUNS]   (got: $*)"
    exit 1 ;;
esac
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT" || exit 1

# The full gate's lines. `--quick` narrows each to the affected modules' own tasks.
TEST_TASKS="desktopTest jvmTest test testAndroidHostTest"
JS_TEST_TASKS="jsTest"
JS_LANE_TASKS="compileTestKotlinJs"
IOS_LANE_TASKS="compileTestKotlinIosSimulatorArm64"

if [ -n "$QUICK" ]; then
  GRAPH="build/project-graph.json"
  rm -f "$GRAPH"
  # ⚠ `--no-configuration-cache`: the graph is written while the build configures, and a cache hit
  # skips configuration — no file, and the quick gate would test nothing.
  if ! ./gradlew help -q --no-configuration-cache -Ptenshu.projectGraph="$GRAPH" > /dev/null 2>&1 || [ ! -s "$GRAPH" ]; then
    echo "  RED  quick gate: could not read the project graph (./gradlew help -Ptenshu.projectGraph=…)"
    exit 1
  fi
  if ! QUICK_VARS="$(python3 scripts/lib/affected_modules.py "$GRAPH" "${TENSHU_GATE_BASE:-origin/master}")"; then
    echo "  RED  quick gate: could not work out the change (is ${TENSHU_GATE_BASE:-origin/master} fetched?)"
    exit 1
  fi
  eval "$QUICK_VARS"
  echo "=== quick gate: $QUICK_REASON ==="
  [ -n "$QUICK_NOTES" ] && echo "  ⚠ $QUICK_NOTES"
  case "$QUICK_MODE" in
    full)
      echo "  → running the FULL gate instead."
      QUICK="" ;;
    none)
      echo "  Nothing for this gate to run."
      exit 0 ;;
    quick)
      echo "  modules: $QUICK_MODULES"
      TEST_TASKS="$QUICK_TEST_TASKS"
      JS_TEST_TASKS="$QUICK_JS_TEST_TASKS"
      JS_LANE_TASKS="$QUICK_JS_LANE"
      IOS_LANE_TASKS="$QUICK_IOS_LANE" ;;
  esac
fi

# A full gate runs ~120 test tasks (121 measured 2026-11-29). Anything far below that means Gradle
# skipped the suite.
MIN_TEST_TASKS=50

# Passed to the test line as they are: `-x <task>` exclusions.
TEST_EXCLUDES=""
# The module-loss ledger (below). Each mode that runs a different set of modules keeps its own, or
# the smaller set would read as modules lost and then become the next full run's baseline.
LEDGER="build/gate-modules.txt"

if [ -n "$LINUX_LANE" ]; then
  if [ "$(uname -s)" != "Linux" ]; then
    echo "  RED  --linux is the Linux desktop lane and this host is $(uname -s). Run the plain gate here."
    exit 1
  fi
  echo "=== Linux desktop lane: $(uname -srm) ==="
  # `test` reaches the pure-JVM modules (the relay, commerce, the helpers) and, through the Android
  # apps' lifecycle task, their unit tests. Those belong to the Android lane: they need Robolectric's
  # runtime jars, fetched from Maven Central at run time.
  TEST_TASKS="desktopTest jvmTest test"
  TEST_EXCLUDES="-x testDebugUnitTest"
  # Measured 2026-11-29 on Ubuntu 24.04 x86-64: 102 (39 desktopTest, 54 jvmTest, 9 test).
  MIN_TEST_TASKS=80
  LEDGER="build/gate-modules-linux.txt"
fi

OVERALL=0

# ── The JS TEST line — not a lane ────────────────────────────────────────────────────────────────
#
# ⚠⚠ `jsTest` is a TEST task, so the UP-TO-DATE asymmetry that lets the compile lanes skip an
# executed-task floor does NOT apply to it: an up-to-date test task verified nothing this run. It
# therefore gets its own floor and refuses to report green on zero executions, exactly like the main
# line above.
#
# ⚠⚠ It runs INSIDE the `RUNS` loop, once per iteration, and that is the whole reason the N-run
# mode is worth anything for JS: `run-gate.sh 3` exists to hunt *intermittent tests*, and a test
# line executed once regardless of N is precisely the one place an intermittent can hide from it.
# The compile lanes stay outside the loop for the opposite and equally deliberate reason (see their
# banner) — a compile is deterministic, a test is not.
#
# ⚠ Ordering within an iteration is load-bearing: it runs AFTER the module-loss ledger has been
# parsed and written, so its JUnit XML never lands in the module test-results that ledger
# is built from. The next iteration's `find -prune -exec rm -rf` then clears it before the following
# parse, so no iteration ever sees the previous one's JS results.
#
# ⚠⚠ Known-red modules are EXCLUDED, named in `scripts/js-test-exclusions.txt` rather than here:
# that file is the ONE list, which public CI's `check` reads too, and each entry is tracked in
# docs/tech-debt.md ("Modules excluded from the JS test line"). Excluding a module is a latch, and a
# latch nobody can see becomes permanent. Take one off the list as it goes green.
JS_TEST_EXCLUSIONS="$(sed -e 's/#.*//' scripts/js-test-exclusions.txt | xargs)"

run_js_tests() {
  local log status executed args
  log="$(mktemp -t tenshu-jstest.XXXXXX)"
  args=""
  for m in $JS_TEST_EXCLUSIONS; do args="$args -x :$m:jsTest"; done
  # shellcheck disable=SC2086
  if [ -z "$JS_TEST_TASKS" ]; then
    echo "  JS tests: none in the affected modules"
    return
  fi
  ./gradlew $JS_TEST_TASKS --continue $args > "$log" 2>&1
  status=$?
  # ⚠⚠ A misspelt exclusion is a HARD Gradle failure ("Cannot locate excluded tasks that match
  # ':x:jsTest' as project 'x' not found"), not a silent no-op — and it looks identical to a red
  # suite in the summary above. The first version of this list used a package name
  # (`routine-proxy`) where the Gradle path is `routine-service-proxy`, and the whole line reported
  # RED having run nothing. Say which it was.
  if grep -q "Cannot locate excluded tasks" "$log"; then
    echo "  RED  JS tests   an entry in scripts/js-test-exclusions.txt names no such project — fix the list, not the suite:"
    grep -E "Cannot locate excluded tasks" "$log" | head -3 | sed 's/^/         /'
    OVERALL=1
    return
  fi
  # ⚠ `$` anchored: Gradle prints "> Task :x:jsTest" when it RAN and "> Task :x:jsTest UP-TO-DATE"
  # when it did not, so the anchor is what separates verification from a stale pass.
  executed=$(grep -cE "^> Task :.*:jsTest$" "$log")
  # Quick mode asks for named tasks, so it checks them by name, as the JVM line does: a module
  # with no JS test sources reports `NO-SOURCE` and had nothing to verify.
  local not_run=""
  if [ -n "$QUICK" ]; then
    for t in $JS_TEST_TASKS; do
      grep -qxE "> Task $t( NO-SOURCE| FAILED)?" "$log" || not_run="$not_run $t"
    done
  fi
  if [ -n "$not_run" ]; then
    echo "  RED  JS tests   asked for but did NOT run:$not_run (log: $log)"
    OVERALL=1
  elif [ "$status" -ne 0 ]; then
    echo "  RED  JS tests   (log: $log)"
    grep -E "FAILED$" "$log" | sort -u | head -20 | sed 's/^/         /'
    OVERALL=1
  elif [ -n "$QUICK" ] && [ "$executed" -lt 1 ]; then
    echo "  JS tests: green (the affected modules have no JS test sources)"
  elif [ "$executed" -lt 1 ]; then
    echo "  RED  JS tests   executed ZERO jsTest tasks — refusing to report green (log: $log)"
    OVERALL=1
  else
    echo "  JS tests: green ($executed module(s) ran)"
  fi
  if [ -n "$JS_TEST_EXCLUSIONS" ]; then
    echo "     ⚠ NOT covered, excluded as known red (scripts/js-test-exclusions.txt): $JS_TEST_EXCLUSIONS"
  fi
}

# ── Test-harness hygiene: three static checks, ~1 s together ─────────────────────────────────────
#
# Each removes a whole class of flake by refusing the shape that produces it, rather than waiting for
# a red to name one instance (docs/testing-flakes.md): a test that gains a wall-clock bound or a
# real-time sleep (category C), a test that leaves the global Koin running or stops another
# class's, and an iOS test class that assembles a route-1 runtime without `TestGraphs.stopAll()`
# last in its `@AfterTest` (both category B). They run before the Gradle line so a red here costs
# a second, not a gate.
echo "=== test-harness hygiene ==="
python3 scripts/check-test-wallclock.py || OVERALL=1
python3 scripts/check-test-koin.py || OVERALL=1
python3 scripts/check-test-graphs.py || OVERALL=1

# ── Commerce's Postgres suites need a database ───────────────────────────────────────────────────
#
# ⚠⚠ Without `COMMERCE_TEST_DATABASE_URL` every one of them returns at once and passes, so the gate
# certified none of commerce's SQL (scripts/lib/commerce-postgres.sh says why). Only when the line
# reaches `:commerce-service` (always in the full gate).
# shellcheck source=scripts/lib/commerce-postgres.sh
. scripts/lib/commerce-postgres.sh
case " $TEST_TASKS " in
  *" test "* | *":commerce-service:"*)
    echo "=== commerce Postgres ==="
    tenshu_commerce_postgres || OVERALL=1 ;;
esac

for i in $(seq 1 "$RUNS"); do
  echo "=== gate run $i/$RUNS ==="

  # Stale XMLs read as results. A deliberately-failed run from an hour ago leaves its report on
  # disk, and an UP-TO-DATE task writes no new one — so without this, a class can be reported red
  # having never run, or green having been skipped.
  find . -type d -path "*/build/test-results" -prune -exec rm -rf {} + 2>/dev/null

  # ⚠ The template needs its X's: BSD mktemp treats `-t PREFIX` as a prefix and fills in the
  # random part itself, GNU mktemp treats the argument as a template and refuses one with fewer
  # than three X's ("too few X's in template"). Without them the script runs the whole gate with LOG
  # unset, counts zero test tasks and prints "all green" — a false pass, which is the one thing this
  # script exists to prevent.
  LOG="$(mktemp -t tenshu-gate.XXXXXX)"
  # ⚠ `--continue` is not optional here. Without it the FIRST failing module aborts the
  # rest, so a run that should have executed ~97 test tasks stops at 20 — and since this
  # repo's gate has several independent intermittent failures, you would see one of them
  # and learn nothing about the other 77 tasks. It also makes "which tests are red" a
  # complete answer rather than "the first one Gradle happened to reach".
  # ⚠⚠ `testAndroidHostTest` is NOT reachable from `test`. Without it, a widened
  # `IClientInterface.aidl` that breaks the anonymous stubs in `AndroidClientConnectionTest` (an
  # `androidHostTest` source set) leaves every gate green, because nothing in this line compiles them.
  # 12 modules have such a source set. Same family as `test` missing every KMP module, and as the
  # JS/iOS lanes this line cannot reach — which is what the compile lanes below close.
  if [ -z "$TEST_TASKS" ]; then
    # Quick mode only: the affected modules have no JVM/desktop/Android test task at all.
    echo "  test tasks: none in the affected modules"
    STATUS=0
    : > "$LOG"
  else
    # shellcheck disable=SC2086  # word-split on purpose: a list of task names
    ./gradlew $TEST_TASKS $TEST_EXCLUDES --continue > "$LOG" 2>&1
    STATUS=$?
  fi

  # ⚠ `sort -u`, not a line count: Gradle prints a task's header again each time its output resumes
  # after another task's, so one chatty test task is several lines. Counted by line, the 121 tasks of
  # a full run read as 179, and a handful of noisy tasks could carry a truncated run over the floor.
  EXECUTED=$(grep -E "^> Task :[a-zA-Z0-9_-]+:(desktopTest|jvmTest|testDebugUnitTest|testAndroidHostTest|test)$" "$LOG" | sort -u | wc -l | tr -d ' ')
  SKIPPED=$(grep -E "^> Task :[a-zA-Z0-9_-]+:(desktopTest|jvmTest|testDebugUnitTest|testAndroidHostTest|test) UP-TO-DATE$" "$LOG" | sort -u | wc -l | tr -d ' ')
  echo "  test tasks: executed=$EXECUTED up-to-date=$SKIPPED   (log: $LOG)"

  # ⚠⚠ An `else`, NOT a `continue`. The JS line below has to be reachable on EVERY iteration:
  # `--continue` exists so one red does not hide the others, and skipping past the JS suite because
  # the JVM pass fell short does exactly that — it hides independent JS failures behind a native one
  # and makes `run-gate.sh 3` perform fewer than three JS passes, or none. Both halves of the gate
  # report; neither gates the other.
  # ⚠ Quick mode checks each task it asked for BY NAME, not a count: an Android `test` also prints
  # its `testDebugUnitTest`, so a count could cover for a named task that never ran.
  NOT_RUN=""
  # A task with no test sources (`NO-SOURCE`) had nothing to verify and is not a skip. An Android
  # `:m:test` is a lifecycle task: it counts when each `:m:test*UnitTest` under it ran or had none.
  # ⚠ `FAILED` ran: its failing tests are named below, which is the report wanted, not "did not run".
  ran_or_empty() { grep -qxE "> Task $1( NO-SOURCE| FAILED)?" "$LOG"; }
  if [ -n "$QUICK" ]; then
    for t in $TEST_TASKS; do
      ran_or_empty "$t" && continue
      if [ "${t##*:}" = "test" ]; then
        children=$(grep -oE "^> Task ${t}[A-Za-z]*UnitTest" "$LOG" | sed 's/^> Task //' | sort -u)
        ok=${children:+1}
        for c in $children; do ran_or_empty "$c" || ok=""; done
        [ -n "$ok" ] && continue
      fi
      NOT_RUN="$NOT_RUN $t"
    done
  fi
  if [ -n "$NOT_RUN" ]; then
    echo "  ⚠⚠ asked for but did NOT run:$NOT_RUN"
    echo "     This run certifies NOTHING for them, whatever Gradle's exit code says."
    OVERALL=1
  # The count floor is the FULL gate's check; quick mode has just checked each task by name, and a
  # count would refuse a module whose test task has no sources (it accepts `NO-SOURCE` above).
  elif [ -z "$QUICK" ] && [ "$EXECUTED" -lt "$MIN_TEST_TASKS" ]; then
    echo "  ⚠⚠ ONLY $EXECUTED test tasks executed (expected >= $MIN_TEST_TASKS)."
    echo "     This run certifies NOTHING, whatever Gradle's exit code says."
    OVERALL=1
  else

  TENSHU_GATE_QUICK="$QUICK" TENSHU_GATE_LEDGER="$LEDGER" TENSHU_GATE_LINUX_LANE="$LINUX_LANE" python3 - "$LOG" <<'PY'
import glob, sys, xml.etree.ElementTree as ET

sys.path.insert(0, "scripts/lib")
from module_dirs import test_result_files  # modules sit at the root AND in group folders

rows, classes = [], 0
for module, path in test_result_files():
    classes += 1
    try:
        root = ET.parse(path).getroot()
    except Exception:
        continue
    if int(root.get("failures") or 0) + int(root.get("errors") or 0) == 0:
        continue
    for case in root.findall("testcase"):
        failure = case.find("failure")
        if failure is None:
            failure = case.find("error")
        if failure is not None:
            message = (failure.get("message") or "").split("\n")[0][:140]
            rows.append(f"  RED  {module} :: {case.get('name')} — {message}")

# ── A test TASK that failed with no failing test to show for it ──────────────────────────────
#
# ⚠⚠ Everything above is read off JUnit XML, and a test process that dies — killed, crashed, out
# of memory, or stopped by the task timeout after a test hung — writes no XML for the class it was
# in. Gradle fails the task, the classes that finished still report green, and nothing above names
# it. A deadlocked test whose worker is killed leaves a run that lists the unrelated reds and not a
# word about the module that never finished; the only trace is a lower class count.
import re

failed_tasks = re.findall(
    r"^> Task :([a-zA-Z0-9_-]+):(desktopTest|jvmTest|testDebugUnitTest|testAndroidHostTest|test) FAILED$",
    open(sys.argv[1], errors="replace").read(),
    re.M,
)
log_text = open(sys.argv[1], errors="replace").read()
for module, task in sorted(set(failed_tasks)):
    has_failing_case = False
    for _, path in test_result_files(task=task, module=module):
        try:
            root = ET.parse(path).getroot()
        except Exception:
            continue
        if int(root.get("failures") or 0) + int(root.get("errors") or 0) > 0:
            has_failing_case = True
            break
    if has_failing_case:
        continue
    why = re.search(
        rf"Execution failed for task ':{re.escape(module)}:{task}'[^\n]*\n(?:>?[^\n]*\n)?\s*> ([^\n]+)", log_text
    )
    reason = why.group(1).strip()[:150] if why else "no reason found in the log"
    rows.append(
        f"  RED  {module} :: {task} FAILED with NO failing test in its results — "
        f"a test process died, was killed or timed out: {reason}"
    )

print(f"  test classes with fresh results: {classes}")
if rows:
    print("\n".join(sorted(set(rows))))

# ── A module that had tests last run and has none now ────────────────────────────────────────
#
# ⚠⚠  THE failure this catches: widen a signature, an implementor or call site stops compiling,
# and that module's test task never runs — so it writes NO JUnit XML and the gate reports "all
# green" over a smaller suite. Green is true and meaningless; without this, the class count is
# the only signal.
#
# ⚠ Deliberately NOT a count threshold. Counts drift legitimately between branches, and a check
# that cries wolf gets ignored — which is worse than no check. "A module that produced results
# before produces none now" is exact: it has one cause, and that cause is always a defect.
#
# Escape hatch for a legitimate removal: TENSHU_GATE_ACCEPT_MODULE_LOSS=1
import os, pathlib

seen = sorted({module for module, _ in test_result_files()})
ledger = pathlib.Path(os.environ.get("TENSHU_GATE_LEDGER") or "build/gate-modules.txt")
previous = sorted(ledger.read_text().split()) if ledger.exists() else []

# ⚠ Not in `--quick`: it runs a subset by design, so every module outside it would read as lost —
# and writing its smaller set would make the next full run's comparison meaningless.
quick = bool(os.environ.get("TENSHU_GATE_QUICK"))
lost = [] if quick else [m for m in previous if m not in seen]
# The exit waits until after the Linux lane's skip list, so a run that loses a module still names
# what it skipped.
lost_exit = 0
if lost and not os.environ.get("TENSHU_GATE_ACCEPT_MODULE_LOSS"):
    print("  !! %d module(s) produced test results last run and NONE now:" % len(lost))
    for m in lost:
        print("       " + m)
    print("     A non-compiling test source set writes no JUnit XML, so the run above")
    print("     certifies LESS than the last one, however green it looks. Check it compiles:")
    print("       ./gradlew :<module>:compileTestKotlinJvm   (or :compileTestKotlinDesktop)")
    print("     Removed on purpose? TENSHU_GATE_ACCEPT_MODULE_LOSS=1 scripts/run-gate.sh")
    lost_exit = 3

if not quick and not lost_exit:
    ledger.parent.mkdir(parents=True, exist_ok=True)
    ledger.write_text("\n".join(seen) + "\n")

if not rows and not lost_exit:
    print("  all green")

# ── The Linux lane: every test that did not run, by name ─────────────────────────────────────
#
# ⚠⚠ A test that only holds on macOS or Windows is written to skip elsewhere, and a skip is not a
# pass. This lane exists to say what holds on Linux, so it lists what it could not say it for.
# A test that returns early instead of skipping is NOT here: it reports as passed, having checked
# nothing. Platform-only tests therefore use `assumeTrue`, which is what puts them in this list.
if os.environ.get("TENSHU_GATE_LINUX_LANE"):
    skipped = []
    for module, path in test_result_files():
        try:
            root = ET.parse(path).getroot()
        except Exception:
            continue
        for case in root.findall("testcase"):
            skip = case.find("skipped")
            if skip is None:
                continue
            reason = (skip.get("message") or "no reason given").split("\n")[0]
            reason = reason.replace("org.junit.AssumptionViolatedException: ", "")
            name = re.sub(r"\[[a-zA-Z]+\]$", "", case.get("name") or "?")
            skipped.append((module, (case.get("classname") or "?").split(".")[-1], name, reason[:110]))
    print(f"  skipped by name: {len(skipped)} test(s) did NOT run on this host")
    for module, cls, name, reason in sorted(set(skipped)):
        print(f"    SKIP {module} :: {cls}.{name} ({reason})")

sys.exit(lost_exit)
PY
  GATE_STATUS=$?
  [ "$GATE_STATUS" -eq 3 ] && OVERALL=1

  [ "$STATUS" -ne 0 ] && OVERALL=1
  fi

  # Reached on every iteration, including one whose JVM pass fell short — see the floor above.
  # Gated by the same switch as the compile lanes, so TENSHU_GATE_SKIP_LANES keeps meaning exactly
  # what its message below claims it means.
  if [ -z "${TENSHU_GATE_SKIP_LANES:-}" ] && [ -z "$LINUX_LANE" ]; then
    echo "  === JS test line (run $i/$RUNS) ==="
    run_js_tests
  fi
done

# ── The compile lanes: Kotlin/JS and Kotlin/Native ───────────────────────────────────────────────
#
# ⚠⚠ Neither is reachable from the test line above, which builds JVM / desktop / Android only, so a
# break in either passes that line. The commonest is a JVM-only stdlib extension (`putIfAbsent`,
# `toSortedMap`) called from `commonMain`, which compiles for JVM/Android and for nothing else.
#
# ⚠ `iosKotlinCheck` is NOT what runs here, deliberately. It compiles the `:tenshu-sdk-ios-*` app
# framework modules + `:ui-core`, so it reaches only what those depend on, and its own KDoc calls itself "a heuristic, not a proof".
# `:photos-shared-logic` has iOS targets that no iOS binary links, so it never compiles it for
# K/N. The repo-wide task below has no such blind spot.
#
# ⚠ Run ONCE, outside the loop: these are deterministic compiles, and the N-run mode exists for
# hunting intermittent *tests*. Tripling a two-minute K/N compile would buy nothing.
#
# ⚠⚠ UP-TO-DATE is not a lie here, unlike everywhere above. A test task that is up-to-date verified
# nothing this run; a COMPILE task that is up-to-date has a successful output for exactly these
# inputs, which IS the verification. That asymmetry is why the lanes need no executed-task floor —
# do not "fix" this by adding one.
run_lane() {
  local name="$1"
  shift
  local log
  if [ "$#" -eq 0 ]; then
    echo "  $name lane: nothing to compile in the affected modules"
    return
  fi
  log="$(mktemp -t "tenshu-lane.XXXXXX")"
  # ⚠ `--continue` or Gradle stops at the first failing module — that is how five separate breaks
  # read as one, and fixing the reported one left master red looking like the fix had failed.
  ./gradlew "$@" --continue > "$log" 2>&1
  if [ $? -ne 0 ]; then
    echo "  RED  $name lane   (log: $log)"
    grep -E "^e: " "$log" | sort -u | head -20 | sed 's/^/         /'
    OVERALL=1
  else
    echo "  $name lane: green"
  fi
}

if [ -n "$LINUX_LANE" ]; then
  echo "=== Linux desktop lane: what this run did NOT verify ==="
  echo "  ⚠⚠ No Android (unit or host tests), no Kotlin/JS, no Kotlin/Native, no Swift: run the plain"
  echo "     gate for the first two, and a Mac for the rest. Nothing that needs a window, a tray, a"
  echo "     login session or a packaged build: no test here opens one. And none of the tests listed"
  echo "     as SKIP above."
elif [ -n "${TENSHU_GATE_SKIP_LANES:-}" ]; then
  echo "=== compile lanes: SKIPPED (TENSHU_GATE_SKIP_LANES) ==="
  echo "  ⚠⚠ This run verifies NO Kotlin/JS and NO Kotlin/Native, and runs NO JS tests. Do not cite"
  echo "     it for a change to any commonMain that a JS or iOS target compiles."
else
  echo "=== compile lanes ==="
  # shellcheck disable=SC2086  # word-split on purpose: a list of task names
  run_lane "JS " $JS_LANE_TASKS

  # ⚠⚠ macOS ONLY, and it must SAY so rather than pass. K/N will not cross-compile an Apple target,
  # so off macOS every task is SKIPPED and Gradle reports BUILD SUCCESSFUL having compiled nothing —
  # the false green `iosKotlinCheck` refuses. This does not fail the gate (that would
  # make it unrunnable on the Linux agents), so the honest half is that the line is unmissable.
  if [ "$(uname -s)" = "Darwin" ]; then
    # shellcheck disable=SC2086
    run_lane "iOS" $IOS_LANE_TASKS
  else
    echo "  ⚠⚠ iOS lane NOT VERIFIED on $(uname -s) — K/N cannot cross-compile an Apple target, so"
    echo "     every task would be SKIPPED and report success. An iosMain/commonMain change verified"
    echo "     here is UNVERIFIED for iOS; say so rather than citing this gate."
  fi

fi

exit "$OVERALL"
