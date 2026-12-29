# Relay DDoS & abuse resistance

The canonical home of the sync relay's abuse-resistance design: what is built, what is deliberately
open, and why the layers sit where they do. Code KDocs (`AuthFailureLimiter`, `ClientRateLimiter`,
`RelayConfig`, `Application.kt`) and [`threat-model.md`](../sync/threat-model.md) cite the sections
below by name. Operating the relay day to day is [`run-the-relay.md`](run-the-relay.md).

## DDoS & abuse resistance

> Status: **partially built.** Two things ship and are **on by default**: the per-IP
> rate limit on `POST /sync/realm` (`GENESIS_RATE_LIMIT_PER_HOUR`, default 20) and a
> per-IP budget for **failed authentications** (`AUTH_FAILURE_LIMIT_PER_HOUR`,
> default 600 — see "Failed authentication is the other unauth surface" below). The
> rest of this section — pairing/recovery limits, per-owner quotas, the CDN decision
> — records the shape of the problem and the intended layering so the next person
> doesn't have to rederive it. Rate limiting is also named in
> `sync-relay-persistence.md` §8 Phase 5 and `sync-backend-relay-plan.md` §6.2.

**The current "indirect protection" is friction, not a control.** Registration
costing a bit of work raises the per-request price slightly, but it doesn't
*bound* aggregate load — a botnet still floods. So: not enough on its own for
deliberate abuse. Defence wants to be layered, cheapest-and-broadest first.

⚠⚠ **Every per-IP control below trusts the first `X-Forwarded-For` entry** (`XForwardedHeaders`).
That is safe only because the relay's port is never published and Caddy, on the same compose
network, is the one hop that sets the header. Expose the relay any other way (a platform that
routes straight to the container, a second proxy that appends rather than replaces) and a client
picks its own bucket key with one header, which voids every limit here.

**1. Network / volumetric (L3-L4).** A bare VM has no scrubbing. Options,
in order of effort:

- The host firewall (provisioned by the box's Terraform module) drops everything except
  80/443/22 — removes the trivial surface, not volumetric floods.
- A CDN/proxy in front (Cloudflare et al.) absorbs L3/L4 and adds L7 rate limiting
  + WAF cheaply. **Decision required, and it's a real one:** such a proxy
  terminates TLS, so it sees request bytes + metadata (owner/device IDs, sizes,
  timing) and your device JWTs. That's the *same* metadata the relay already sees
  — but it hands it to a third party, which is a meaningful step away from the
  zero-trust posture. Mitigations: Cloudflare L4 Spectrum (no HTTP termination),
  or accept it as availability-over-metadata-minimisation and document it in the
  threat model. Worth a threat-model amendment either way (House Rule #2). ⚠ A proxy in
  front also changes who sets `X-Forwarded-For` (see above).

**2. Application L7 — the soft spots are the pre-auth endpoints.** Authenticated
routes (`/sync/*`, `/content/*`) already require a device-key JWT, so abuse there
binds to a registered device and is rate-limitable per-owner. The exposed surface
is the routes that *can't* be pre-authenticated:

- **Realm bootstrap (`POST /realm`)** — anyone can claim an `ownerId` with a
  master public key. Mass creation bloats the registry. **Defence (built):** a
  per-IP (IPv6: per /64) hourly rate limit, `ClientRateLimiter`, keyed on the
  `X-Forwarded-For` client IP (Caddy sets it; `XForwardedHeaders` consumes it),
  configurable via `GENESIS_RATE_LIMIT_PER_HOUR` (default 20, `0` disables) —
  `RelayConfig.genesisRateLimitPerHour`. Still open as future hardening: a
  hashcash-style proof-of-work so mass creation is expensive *without* needing
  accounts (fits zero-trust — no identity required).
- **Pairing (`POST /sync/pairing/request`, etc.)** — an attacker who doesn't know
  the pairing secret can't target a real pairing, but can spam random addresses to
  grow mailboxes. Defence: keep pairing entries ephemeral + short TTL (already the
  design — they stay in-memory), cap pending entries per address, per-IP (IPv6:
  per /64) rate limit on `ClientRateLimiter`, size cap. ⚠⚠ Genesis and pairing were on
  Ktor's `RateLimit` plugin until 2026-12-09: its registry has no size bound and it
  keyed the full address, so a /64 both bypassed the caps and grew the heap (threat
  model T-R-16 (c)). Don't move them back.
- **Recovery (`GET /recovery-challenge`, `POST /recovery-claim`)** — challenge
  issuance is cheap to spam, and since F8 it is issued to anyone. **Defence (built):**
  the store is ephemeral (5-min TTL) and capped at 10 000 outstanding (503 past it),
  and a per-IP (IPv6: per /64) limit of `RECOVERY_CHALLENGE_RATE_LIMIT_PER_MINUTE`
  (default 6, `0` disables) answers `429` + `Retry-After` — `ClientRateLimiter`, a
  size-bounded bucket map rather than Ktor's plugin, so rotating sources cannot grow
  it. Filling the store now takes ~280 sources (threat model T-RC-08).
- **Share links (`GET /share/{id}` and `/chunk/{i}`)** — every read costs an object-store
  round trip and up to 8 MiB of egress. **Defence (built 2026-12-15):** one per-IP (IPv6:
  per /64) budget for both, `SHARE_READ_RATE_LIMIT_PER_MINUTE` (default 1 200, `0`
  disables), and their own small thread pool (`BlobIo.anonymous`), so readers can slow
  each other but never a device's sync (threat model T-R-16 (f), (g)).

**Failed authentication is the other unauth surface, and the per-owner design
cannot cover it (built 2026-08-18).** The reasoning above — *"authenticated routes
already require a device-key JWT, so abuse there binds to a registered device and is
rate-limitable per-owner"* — has a hole: a request whose auth **fails** binds to no
owner, so there is no per-owner bucket to put it in. `POST /sync/log` with a junk JWT
is answerable by anyone, and answering it costs an Ed25519 verification, which is
orders of magnitude more expensive than reading a header. That asymmetry is the lever.

Found by measurement, not audit: on 2026-08-18 a desktop that had lost its
registration sent **41 `POST /sync/log` per minute for 31 hours** (~30,000 requests),
every one a 401. That was a client bug (fixed since: the 401 marker was missing on the two busiest routes) — but ⚠⚠ **client-side backoff
is not a control**: an attacker does not run our client and will not back off, so the
relay cannot rely on it for anything.

`AuthFailureLimiter` gives each client IP (IPv6: per /64) an hourly budget of failed
authentications (`AUTH_FAILURE_LIMIT_PER_HOUR`, default 600, `0` disables). **Every**
`401` is charged — bad signature, unknown device, expired, no header. (⚠ Until
2026-12-09 only the header-less ones were: threat model T-R-16 (e).) Past the budget the
answer carries `Retry-After`. ⚠⚠ It does **not** skip verification any more: a token
naming a registered device is always verified, because any unverified answer to one let
whoever shares its address lock it out. The storm below named an *unknown* device,
which costs a registry lookup and never a signature check, so its crypto cost is gone
anyway.

- ⚠⚠ **The response stays `401`, deliberately — do not "improve" this to a `429`.**
  The client keys its backoff, its "device not recognised" state and its self-repair
  off seeing a 401. A 429 would silence all three, so throttling the storm would
  *re-create* it, and the device would report a network outage instead of an identity
  problem. `Retry-After` carries the advisory signal instead. Pinned by
  `AuthFailureLimiterTest.pastTheBudgetTheAnswerIsStill401_notA429`.
- ⚠⚠ **Unauthenticated routes are untouched**, which is load-bearing rather than
  incidental: a throttled device is exactly a device that needs to re-pair, so gating
  pairing on the same budget would make the state unrecoverable. The limiter lives
  inside `JwtAuthenticator` for that reason.
- ⚠ **NAT is why the budget refuses nothing by itself**: one household (or a CGNAT)
  shares a public IP, so a broken or hostile peer would otherwise spend what its
  neighbours' good tokens need. A bucket per claimed `(iss, sub)` was tried beneath the
  IP one and dropped the same day: a peer forging one device's claims kept that device
  out instead.
- ⚠ It does **not** bound volumetric floods. A rejected request still costs a
  connection, a TLS session and a Caddy round trip; only item 1 above addresses that.

Mechanism: size-bounded per-route buckets (`ClientRateLimiter`) — strictest on the
three unauth routes above, looser per-owner buckets on the authed ones. Pair with
**per-owner quotas** (max devices, max mailbox bytes, max content bytes) so a
single owner can't exhaust storage; the GC sweeps already exist, quotas are the
missing cap. Some caps already exist in this spirit — e.g.
`maxOpenInvitesPerOwner` (default 32) bounds live contact invites per owner.

**3. The publisher service (future, different trust model).** When app developers
register apps, that's *not* zero-trust the same way — it's a developer-facing
account surface. It should sit behind real accounts (email/OAuth), per-account
rate limits, and possibly review/payment, rather than the anonymous proof-of-work
model the relay uses. General principle to carry over: **anything that mints
persistent server-side state from an unauthenticated caller needs either an
account gate or proof-of-work + a quota.** Design it when the service is specced.

**Cheap wins to do early** (before any of the above is fully built): the host firewall
(done — in the box's Terraform), Caddy's request-body cap (done — in the Caddyfile), per-IP
rate limiting on the unauth routes (done for `POST /realm`, pairing and recovery), and
per-owner storage quotas. The CDN/zero-trust decision can wait until there's real traffic to
protect, but it's the biggest single lever against volumetric attacks when you get there.
