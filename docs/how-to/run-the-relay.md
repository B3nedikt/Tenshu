# Running the sync relay

The provider-neutral half of operating `:sync-relay-server`: its configuration contract, how to
check it is alive, its disks, how images reach the box, and the constraints that hold on any host.
House Rule #1 is unchanged throughout: the relay stores ciphertext only.

Where it runs today, and how the box is built:

- **Production** is an OVHcloud instance in Gravelines (`deploy/ovh-relay/`, via the child module
  `deploy/ovh-host/`), a copy of the Scaleway box built by `deploy/scaleway-relay/`. The copy and
  its traps are [`move-to-ovh.md`](move-to-ovh.md); the Scaleway module's README still holds the
  verify order and the rebuild-is-an-outage procedure.
- **The dev lab** is `deploy/scaleway-dev/` ([`deploy-dev-lab-scaleway.md`](deploy-dev-lab-scaleway.md)).
- Backups: [`back-up-the-relay-database.md`](back-up-the-relay-database.md). Abuse resistance:
  [`relay-abuse-resistance.md`](relay-abuse-resistance.md).

The run definition is the same everywhere: [`servers/sync-relay-server/docker-compose.yml`](../../servers/sync-relay-server/docker-compose.yml)
(relay + Caddy for automatic HTTPS), [`Caddyfile`](../../servers/sync-relay-server/Caddyfile),
[`Dockerfile`](../../servers/sync-relay-server/Dockerfile) and
[`relay.env.example`](../../servers/sync-relay-server/relay.env.example). The secrets live in
`/opt/tenshu/deploy.env` on the box.

## Configuration contract

All runtime config comes from the environment via `RelayConfig.fromEnv()`. With nothing set, it
falls back to the defaults below — ⚠ **with dev mode OFF**: the relay fails closed.
`./gradlew :sync-relay-server:run` is still a dev-mode relay because that Gradle task exports
`DEV_MODE=true` itself (`DEV_MODE=false ./gradlew :sync-relay-server:run` overrides it).
`docker-compose.yml` pins the safe production values so they can't be left wrong:

| Var | Set by | Value | Notes |
|-----|--------|-------|-------|
| `PORT` / `BIND_HOST` | compose | `8080` / `0.0.0.0` | Caddy proxies to it on the internal network; the relay port is never published to the host. ⚠⚠ That is what makes trusting `X-Forwarded-For` safe ([`relay-abuse-resistance.md`](relay-abuse-resistance.md)). |
| `DEV_MODE` | compose | **`false`** | The `X-Dev-Owner` auth bypass. Unset or unparseable = `false` (fail closed); the explicit value stays anyway. **Never `true` on any public bind** — otherwise anyone can act as any owner. The relay logs a loud warning (but still starts) if `DEV_MODE=true` on a non-loopback bind. |
| `DATABASE_URL` | compose | `jdbc:sqlite:/data/relay.db` | `/data` is the mounted data volume. Unset = in-memory (registrations wiped on restart). |
| `BLOB_DIR` | compose | `/data/relay-blobs` | Content-plane + share-link chunk storage, same volume (or object storage, [`migrate-relay-blobs-to-s3.md`](migrate-relay-blobs-to-s3.md)). |
| `CORS_ALLOWED_ORIGINS` | `deploy.env` | _(apex default)_ | Set only if the web app is served from a non-apex origin. A non-empty value **replaces** the default. See [CORS](#cors-web-share-viewer). |
| `RELAY_DOMAIN` / `ACME_EMAIL` | `deploy.env` | your values | Drive Caddy's automatic TLS. |
| `ENTITLEMENT_ISSUER_PUBKEY` / `ENTITLEMENT_ENFORCE` | `deploy.env` | _(unset / `false`)_ | Gate writes on a commerce entitlement token. See [Enforcing entitlement on writes](#enforcing-entitlement-on-writes). |
| `GENESIS_RATE_LIMIT_PER_HOUR` | `deploy.env` | `20` | Per-IP hourly cap on the unauth `POST /sync/realm` bootstrap — **on by default**. Raise behind a shared NAT; `0` disables. |
| `PAIRING_REQUEST_RATE_LIMIT_PER_HOUR` | compose default | `120` | Per-IP hourly cap on the unauth `POST /sync/pairing/request` — **on by default**. A joiner posts once per attempt. `0` disables. |
| `RECOVERY_CHALLENGE_RATE_LIMIT_PER_MINUTE` | compose default | `6` | Per-IP (IPv6: per /64) **per-minute** cap on the unauth `GET /sync/recovery-challenge` — **on by default**; past it `429` + `Retry-After`. `0` disables. Threat model T-RC-08 (a). |
| `SHARE_READ_RATE_LIMIT_PER_MINUTE` | compose default | `1200` | Per-IP (IPv6: per /64) **per-minute** cap on the unauth `GET /share/{id}` and its chunks, one budget for both — **on by default**; past it `429` + `Retry-After`. `0` disables. ⚠ A download fetches one chunk per 2 MiB and gives up on a `429`, so a low value breaks large shares. Threat model T-R-16 (g). |

Each per-IP cap keys on the forwarded client address; the reasoning behind every limit is
[`relay-abuse-resistance.md`](relay-abuse-resistance.md). JWT verification keys are public.

## CORS (web share viewer)

The web share viewer (`/s/...`, served from the web origin) fetches `GET /share/...` from the
relay origin — a cross-origin request the browser blocks unless the relay returns an
`Access-Control-Allow-Origin` for that origin. Native clients aren't subject to same-origin, so
this only affects the web.

- **Default**: the relay allows `https://tenshu.app` + the `drive`/`control` subdomains. If the web
  app is served from the apex, **nothing to configure**.
- **Other origins**: if the web app is served from a different origin (a staging/preview URL, a
  custom domain), set `CORS_ALLOWED_ORIGINS` in `deploy.env` to a comma-separated list of full
  origins, e.g. `https://app.example.com,https://staging.example.com`.

A non-empty `CORS_ALLOWED_ORIGINS` **replaces** the apex default (it is not merged), so include
every web origin you need. `DEV_MODE=true` opens CORS to any host (local apex iteration only); the
interlock keeps that off any public bind.

## Pointing the clients at a relay

The native clients default to the **production relay** (`https://relay.tenshu.app`); the overrides
below are for another relay (the dev lab, a local relay):

- **Web** (`web/apex`): set `VITE_TENSHU_RELAY_URL=https://<relay>` at build time.
- **Desktop**: the `syncRelayUrl` binding reads `TENSHU_RELAY_URL` (env) or `-Dtenshu.relayUrl`
  (system property) at runtime — e.g. `TENSHU_RELAY_URL=https://<relay> ./gradlew :control-desktop:run`.
- **Android**: no runtime knob, so the value is baked at build time into `RelayConfig`
  (see `apps/control/control-shared-proxy/build.gradle.kts`). Set `tenshu.relayUrl=https://<relay>`
  in the gitignored `local.properties` (or pass `-Ptenshu.relayUrl=…` / `TENSHU_RELAY_URL` at build)
  and rebuild. ⚠ Remove it afterwards: it silently repoints every later build.
- **Share-link host**: the recipient viewer host (`ShareLinkUrl.DEFAULT_HOST`) is the **web**
  origin, not the relay — point it at wherever the apex is deployed.

## Enforcing entitlement on writes

By default the relay **verifies** a presented entitlement token but **gates nothing** —
anyone with a valid device JWT can write. Enforcement (rejecting writes that lack a live,
owner-bound entitlement) is a deliberate, reversible env flip. The code is already wired
(`RelayConfig.entitlementEnforce` / `RelayEntitlementVerifier`); there is nothing to build,
only to switch on once the preconditions hold.

**What it gates.** Writes only — `/sync/push`, content-blob `PUT`, share + grant drops.
Reads/downloads of already-stored data stay ungated, so an expired token (commerce outage,
past-grace cancellation) never locks a user out of their own data; it only pauses *new*
writes. It does **not** cover `POST /sync/realm` (genesis): a brand-new user has no
entitlement and no realm/device to bind a token to, so bootstrap is necessarily open — that
endpoint is bounded by the per-IP rate limit instead, not by entitlement.

**Preconditions — flip only when ALL hold, or you 402 every write:**

1. The commerce issuer is deployed and reachable ([`deploy-commerce.md`](deploy-commerce.md)). It
   prints its public key on boot: `Commerce issuer public key (set relay ENTITLEMENT_ISSUER_PUBKEY to this): …`.
2. Your shipped clients actually **fetch and present** `X-Entitlement` on writes (the
   `EntitlementTokenClient` path). If a deployed client doesn't present a valid, live,
   owner-bound token, enforcement rejects *all* its writes — there is no grace fallback.
3. `ENTITLEMENT_ISSUER_PUBKEY` matches the issuer that minted those clients' tokens (and
   `ENTITLEMENT_ISSUER_KEY_ID` matches if commerce sets `SIGNING_KEY_ID`). The flag is a
   **no-op without the pubkey** — the relay logs a warning and gates nothing.

**Flip:**

```sh
# in /opt/tenshu/deploy.env (and the Terraform vars that template it, if any)
ENTITLEMENT_ISSUER_PUBKEY=<base64 from the commerce boot log>
ENTITLEMENT_ISSUER_KEY_ID=          # only if commerce sets SIGNING_KEY_ID
ENTITLEMENT_ENFORCE=true
```

then recreate the relay container (`docker compose --env-file deploy.env up -d`). On boot the log
states the active posture: `Entitlement ENFORCED on writes …` vs `… gates nothing …`. **Roll back
instantly** by setting `ENTITLEMENT_ENFORCE=false` (or clearing the pubkey) and recreating —
verify-only resumes with no data migration.

**Staged rollout (recommended):** deploy commerce → confirm clients present `X-Entitlement` on
real writes (watch the relay's request logs) → *then* flip `ENTITLEMENT_ENFORCE=true`. Flipping
before clients carry tokens is the one footgun here.

## Checking it is alive: `/health`, not `/`

⚠⚠ **`GET /` is a static string** (`"Tenshu Sync Relay is running!"`) and cannot fail while the
process is up. That is not a theoretical gap: for the whole 2026-08-14 outage it answered **200**
while the blob volume was 100 % full and *every* `POST /sync/push` returned 500. Reads were perfect,
so from the outside a dead relay and a healthy one looked identical.

```bash
curl -s --max-time 10 https://relay.tenshu.app/health
# {"status":"ok","durable":true}        200 — the blob volume accepted a write
# {"status":"degraded","durable":true}  503 — it refused; check `df -h /mnt/relay_data` first
# {"status":"ok","durable":false}       200 — ⚠⚠ NO DATABASE_URL. In production this is itself
#                                       the alarm: an in-memory relay wipes on restart.
```

`/health` writes a few bytes to the blob volume and deletes them — the same call that throws when
the disk is full. One answer is reused for 5 s, so calling it more often than that tells you nothing new. ⚠ It reports the **binary** question only; "the disk is at 85 %" is monitoring's
job ([`box-health.md`](box-health.md)), because a check that goes red early is a check people learn
to ignore.

⚠⚠ **It deliberately does not touch the database.** `RelayDatabase` serialises every caller on one
lock over a single SQLite connection, so even a `SELECT 1` would queue behind whatever sync request
holds it — reporting a *busy* relay as *down*. What a full disk would do to it is asked of the disk instead: less than
`MIN_FREE_DISK_MIB` free on the database's volume is a `503` too, and pushes and uploads are then refused
([`relay-storage-ceiling.md`](relay-storage-ceiling.md), *The free-disk floor*).

⚠ Give any monitor an explicit timeout. Like commerce's, this check can be slow rather than failing,
and a stall without `--max-time` reads as "no answer yet" rather than "down".

## Disk: there are two of them, and only one is obvious

⚠⚠ **The box has two independent disks, and each has filled in production for a
different reason.** Confusing them costs time during an incident, because the symptom —
`no space left on device` — is identical.

| | Mount | Size | Holds | Fills because |
|---|---|---|---|---|
| **Data volume** | `/mnt/relay_data` | `data_volume_size_gb` in the box's module | `relay.db` + `relay-blobs/` | users upload content and **nothing reclaims it** (`drive-upload-stop-and-reclamation.md` §4) |
| **Root disk** | `/` | fixed by the instance flavor | OS, Docker images, **container logs** | old images accumulate, and json-file logs used to grow unbounded |

```bash
ssh root@<ip> 'df -h / /mnt/relay_data; docker system df'
```

**Growing the data volume** is a parameter in the box's module (`data_volume_size_gb`), then a
filesystem resize on the box: the provider grows the block device, and the filesystem does not
follow on its own (`resize2fs <device> && df -h /mnt/relay_data`). ⚠ Check `terraform plan` first:
a plan that wants to **replace** the instance is an outage, not a resize. ⚠ Block volumes generally
only grow, so oversizing is a permanent bill. ⚠ `terraform.tfvars` and `*.tfstate` are gitignored,
so the current size lives only on the operator's machine and at the provider.

**Reclaiming the root disk:**

```bash
ssh root@<ip> 'docker image prune -a -f'   # stale relay images, ~600 MB each
```

Caddy's access log is not among them since 2026-10-23: it is a 7-day file in the `caddy_logs` volume
([`server-logging.md`](server-logging.md)).

⚠⚠ **Container logs are capped at 250 MB each (`50m` × 5) by the `x-logging` anchor in
`docker-compose.yml` — but only for containers created *after* that landed.** Docker
applies the logging driver at container creation, so a long-running container keeps
whatever policy it was born with, and truncating its log file by hand does not change
that. To adopt the cap, recreate:

```bash
ssh root@<ip> 'cd /opt/tenshu/repo && docker compose -f servers/sync-relay-server/docker-compose.yml \
  --env-file /opt/tenshu/deploy.env up -d --force-recreate'
```

⚠⚠ **The two disks are coupled, which is what made 2026-08-15 confusing:** the data volume
filled → the relay answered 500 to every write → the error storm inflated the container logs
→ the *root* disk filled → `docker load` failed mid-deploy, while the relay itself was still
happily serving reads. Treat a full root disk as a possible *symptom* of the data volume,
not only as its own problem.

## Scaling caveat (read before scaling out)

Persistence is **SQLite on a single volume** — a single writer. **Do not run more than one
instance / replica** until the relay grows a Postgres backend (`sync-relay-persistence.md` §8
Phase 4, designed but not built). Vertical scaling (a bigger instance) is fine; horizontal scaling
would split state across volumes and corrupt the registry.

## Shipping an image

`docker-compose.yml`'s `relay` service carries both `image:` and `build:`, so the same file supports
pulling a prebuilt image or building on the box. ⚠ Build off the box: the multi-module Gradle build
is RAM-hungry (see the heap caps in `servers/sync-relay-server/Dockerfile`), and a small relay box
cannot build it at all.

**Build the image — three ways:**

- *CI:* [`.github/workflows/relay-image.yml`](../../.github/workflows/relay-image.yml) builds on
  every push to `master` and on `v*` tags, pushing to `ghcr.io/b3nedikt/tenshu-relay` (`:latest`,
  `:<short-sha>`, and the tag/semver). Trigger a one-off build from the Actions tab (`workflow_dispatch`).
- *Locally, through a registry:* [`deploy/build-and-push.sh`](../../deploy/build-and-push.sh) runs
  the identical `docker build`/`docker push` from your machine. One-time setup:
  `echo "$GHCR_PAT" | docker login ghcr.io -u b3nedikt --password-stdin` with a `write:packages` PAT.
- *Locally, natively, no registry (**the one that works when CI is down**):*
  [`deploy/build-relay-image.sh`](../../deploy/build-relay-image.sh) builds the fat jar on your
  machine (seconds) and assembles the amd64 image with **COPY and metadata only** — a jar is
  architecture-independent bytecode, so nothing about it needs amd64 *execution* and there is no
  emulation to sit through. `--ship <host>` sends it over with `docker save | ssh docker load`,
  which also sidesteps GHCR credentials entirely. Its twins are
  [`build-commerce-image.sh`](../../deploy/build-commerce-image.sh) and
  [`build-apex-image.sh`](../../deploy/build-apex-image.sh).

> ⚠ **Cross-arch local build (Apple Silicon): the buildx builder needs working DNS.**
> `build-and-push.sh` targets `linux/amd64` through a `docker-container` buildx builder — the plain
> docker driver can't push a non-native platform. On a fresh or stale `tenshu-builder`, the
> BuildKit **sandbox can come up with no resolver**, even though plain `docker run` resolves fine.
> Gradle then spends the whole build retrying Maven fetches and fails ~50 min in. Recreate the
> builder with host networking so the sandbox inherits the host resolver:
>
> ```bash
> docker buildx rm tenshu-builder
> docker buildx create --name tenshu-builder --driver docker-container \
>   --driver-opt network=host --bootstrap
> ```
>
> Under emulation the amd64 Gradle build takes ~45 min — use CI when it is available, or
> `build-relay-image.sh` when it is not, which skips the emulated build altogether.

**Deploy it:** [`deploy/redeploy.sh <relay_host> [tag]`](../../deploy/redeploy.sh) SSHes in,
`docker compose pull`s the image, and restarts the stack (with the `--env-file` so Caddy keeps its
domain). It then asks the relay's own `/health` until it answers, and **fails** if it does not in 45
tries (some 90 seconds, or up to nine minutes if the health check hangs). Pin a tag (the short sha) rather than `:latest` so you know exactly what's running and can
roll back by re-running with the previous tag.

**GHCR auth on the box:** if the package is **private** (GHCR's default), the box must log in once
so it can pull (`ssh root@<host> 'echo "$GHCR_READ_PAT" | docker login ghcr.io -u b3nedikt --password-stdin'`,
with a `read:packages` PAT). Or make the package public; the image is just the open-source relay jar.

## Geography: one region, and what that costs distant users

The relay runs in one datacenter (OVH Gravelines today). There is no anycast, no geo-routing and no
replication. Typical RTTs from Western Europe are ~10–40 ms; US-East ~90 ms, US-West ~150 ms,
Asia/Oceania ~170–280 ms.

That is mostly fine. Sync deltas are small and batched, so a push/pull is a couple of round
trips and even 250 ms is invisible. **File content is where it shows**, and the fix was a client
change rather than a second region: chunk transfers now overlap
([`content-plane-transfer-concurrency.md`](../proposals/content-plane-transfer-concurrency.md)),
because a serial `PUT` loop makes a large upload round-trip-bound instead of bandwidth-bound.
A second *relay* region is blocked on Postgres, for the reason the scaling caveat gives.
