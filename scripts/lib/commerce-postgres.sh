# shellcheck shell=bash
#
# A throwaway Postgres for commerce's Postgres suites, for the gate. Source it, then call
# `tenshu_commerce_postgres`; it exports `COMMERCE_TEST_DATABASE_URL` and removes the container on exit.
#
# WHY THIS EXISTS. Every Postgres suite in `:commerce-service` (`PostgresRealmAllowanceTest`,
# `OwnerClosureStoreTest`, `OwnerClosureMintingTest`, `PostgresAccountErasureTest`, …) returns at once and
# PASSES without `COMMERCE_TEST_DATABASE_URL`, and nothing set it: the SQL behind the realm allowance, the
# closure-due move and the release ran in no gate at all, only by hand (share lifecycle's final review,
# finding 5). A green gate certified none of it.
#
# ⚠⚠ It fails loudly rather than skip: no Docker, or a database that never comes up, is a RED line and a
# non-zero exit. `TENSHU_GATE_SKIP_POSTGRES=1` skips it and SAYS so, like `TENSHU_GATE_SKIP_LANES`. A
# `COMMERCE_TEST_DATABASE_URL` already set is used as it is.
#
# ⚠ It also exports `TENSHU_GATE_REQUIRES_COMMERCE_DB=1`, which turns `PostgresSuitesRunTest` red if the
# variable does not reach the test JVM (a Gradle daemon started elsewhere, a build file that drops it):
# otherwise the suites would pass empty again, behind this very script.
#
# Returns 0 when the database is ready (or was skipped on request), 1 otherwise.

_TENSHU_COMMERCE_PG_CONTAINER=""

_tenshu_commerce_postgres_cleanup() {
  if [ -n "$_TENSHU_COMMERCE_PG_CONTAINER" ]; then
    docker rm -f "$_TENSHU_COMMERCE_PG_CONTAINER" > /dev/null 2>&1
    _TENSHU_COMMERCE_PG_CONTAINER=""
  fi
}

tenshu_commerce_postgres() {
  if [ -n "${TENSHU_GATE_SKIP_POSTGRES:-}" ]; then
    echo "  ⚠⚠ commerce Postgres suites NOT VERIFIED (TENSHU_GATE_SKIP_POSTGRES): they pass empty without a database."
    return 0
  fi
  if [ -n "${COMMERCE_TEST_DATABASE_URL:-}" ]; then
    echo "  commerce Postgres: using COMMERCE_TEST_DATABASE_URL as set"
    export TENSHU_GATE_REQUIRES_COMMERCE_DB=1
    return 0
  fi
  if ! command -v docker > /dev/null 2>&1 || ! docker info > /dev/null 2>&1; then
    echo "  RED  commerce Postgres: no Docker to start one, and COMMERCE_TEST_DATABASE_URL is unset."
    echo "       Its Postgres suites would pass having run nothing. Start Docker, set the variable to a"
    echo "       throwaway database, or say so with TENSHU_GATE_SKIP_POSTGRES=1."
    return 1
  fi
  local name="tenshu-gate-pg-$$-$RANDOM" port i
  # Port 0: Docker picks a free one, so two worktrees' gates (queued, but a skipped lock) never collide.
  if ! docker run -d --rm --name "$name" -e POSTGRES_PASSWORD=pw -e POSTGRES_DB=commerce \
      -p 127.0.0.1:0:5432 postgres:16-alpine > /dev/null 2>&1; then
    echo "  RED  commerce Postgres: could not start postgres:16-alpine"
    return 1
  fi
  _TENSHU_COMMERCE_PG_CONTAINER="$name"
  trap _tenshu_commerce_postgres_cleanup EXIT
  # ⚠ Over TCP: the image's init runs a first server on the Unix socket only and then restarts it, so a
  # socket query (or `pg_isready`) can answer before the server the tests reach is up.
  for i in $(seq 1 60); do
    if docker exec "$name" psql -h 127.0.0.1 -U postgres -d commerce -c 'SELECT 1' > /dev/null 2>&1; then
      port="$(docker port "$name" 5432/tcp | head -1 | sed 's/.*://')"
      break
    fi
    sleep 1
  done
  if [ -z "${port:-}" ]; then
    echo "  RED  commerce Postgres: the container never answered a query"
    _tenshu_commerce_postgres_cleanup
    return 1
  fi
  export COMMERCE_TEST_DATABASE_URL="jdbc:postgresql://127.0.0.1:$port/commerce?user=postgres&password=pw"
  export TENSHU_GATE_REQUIRES_COMMERCE_DB=1
  echo "  commerce Postgres: throwaway postgres:16-alpine on 127.0.0.1:$port (removed on exit)"
  return 0
}
