# Server logging: levels, what is never logged, retention

**Scope:** the sync relay (`:sync-relay-server`), commerce (`:commerce-service`), and the Caddy in
front of each of them and of the apex. Established 2026-10-23 (branch `fix/server-logging`), after
the privacy-policy review found both JVM servers logging at DEBUG and commerce logging email
addresses. `:hub` is out of scope: it runs on the user's own hardware and logs to that machine's
journal, not to ours.

## Levels

- **INFO by default.** Each server ships `src/main/resources/logback.xml`. Before it, logback's
  fallback logged everything at DEBUG, which is what rotated the relay's container log down to
  ~15 minutes (the AWS SDK's per-request DEBUG lines; `tech-debt.md`, 2026-10-01).
- **One knob, `LOG_LEVEL`**, for our own loggers (`org.tenshu.*`) and Ktor's
  `io.ktor.server.Application` logger. Set it from `deploy.env` as **`RELAY_LOG_LEVEL`** or
  **`COMMERCE_LOG_LEVEL`** (the compose files map those onto the container's `LOG_LEVEL`, so one
  dev-lab env file can tell them apart), then `up -d --force-recreate <service>`. Put it back
  afterwards: DEBUG on the in-memory mailbox names owner prefixes for every request.
  - ⚠ `LOG_LEVEL` also sets the **root** logger, so DEBUG raises every library that is *not* pinned
    below, too.
  - ⚠ **A misspelt value is DEBUG, not INFO.** logback reads an unknown level (`DEGUB`, `verbose`)
    as DEBUG. `LogbackConfigTest` pins that, so a logback upgrade that changes it is noticed.
- **Pinned libraries stay at WARN whatever `LOG_LEVEL` says**: Ktor's internals, Netty, the AWS SDK
  and SQLite (relay); HikariCP (commerce). To debug one, edit its `<logger>` line and rebuild.
  ⚠ The Postgres driver and Jakarta/Angus Mail log through `java.util.logging`, not SLF4J, so
  logback cannot pin them; JUL's default (INFO) keeps them quiet, and the SMTP dialogue appears only
  with `mail.debug=true`, which nothing sets.
- **Tests** use each module's `src/test/resources/logback-test.xml` (`org.tenshu` at DEBUG, libraries
  at WARN), which logback prefers over the production file. `:system-test-utils` has one too, because
  both production files can sit on its classpath.
- ⚠ **The operational lines are INFO and stay on.** `Content sweep: armed, T=…`,
  `Entitlement ENFORCED …`, the `[admin]` audit lines and the one-line-per-request call log go
  through `io.ktor.server.Application`, which is why the config raises that logger explicitly
  while quieting the rest of `io.ktor`. The boot lines `Relay blobs: …`, `Relay persistence: …` and
  `Commerce issuer public key …` are `println` and appear at any level. `LogbackConfigTest` (in both
  modules) pins all of this.

Line format: `2026-10-23T17:38:53.816+00:00 INFO  [thread] logger - message`, on stdout, read
with `docker logs <container>`.

**The relay's call log** is one line per request, `<status>: <METHOD> <route template> in <n>ms`:

```
200 OK: GET /share/{shareId} in 12ms
401 Unauthorized: DELETE /sync/invite/{inviteId} in 0ms (no token)
404 Not Found: GET <unmatched> in 1ms
```

The template is the route the call matched, as declared in `routing/*.kt`, read off Ktor's resolved
`RoutingNode` (`RouteTemplateLogging.kt`). A request that matched no route (a scanner, a typo) logs
the fixed text `<unmatched>`, never its path, because that path is attacker-chosen text. The
unhandled-exception line and the malformed-body debug lines name the same template
(`call.routeTemplate()`).
A request refused for its device token ends in the reason: `no token`, `unknown device`, `bad
signature`, `expired token` or `token not yet valid` (`AuthRefusal` in `auth/JwtAuth.kt`). Fixed
text, never an id. `unknown device` and `bad signature` get the same answer on the wire, so the log
is the only place that tells them apart. A `401` with no reason was refused after that check: a bad
signature in the request body, or a device removed mid-request. To count them:

```bash
docker logs --since 24h sync-relay-server-relay-1 2>&1 | grep -oE ' 401 Unauthorized: .*' | sed -E 's/ in [0-9]+ms//' | sort | uniq -c
```

⚠ Never log `call.request.path()`, `request.uri` or a path parameter on the relay; log
`call.routeTemplate()`. `LogStatementPiiGuardTest` flags the first three and the capability
parameter names (as the routes bind them: `shareId`, `ref`, `address`, …) in a log statement, and
fails if main sources import `io.ktor.server.request.path` / `uri` at all; `RouteTemplateLoggingTest`
checks the real log output.

⚠ **Ktor's engine writes one line templating cannot reach.** A failure that escapes the pipeline
past StatusPages is logged by `DefaultEnginePipeline.logFailure` as `<status>: <METHOD> - <path>`,
with the concrete path. StatusPages rethrows `CancellationException`, so **every mid-request client
disconnect** produces one, at DEBUG (on disk under `RELAY_LOG_LEVEL=DEBUG`); anything else that
escapes logs at ERROR. The production `logback.xml` therefore has a second `%replace` that swaps the
path in that shape for the literal `<path>` (`Unhandled: GET - <path>. Exception …`).
`RouteTemplateLoggingTest` drives a real disconnect through the shipped config and checks the line.

## Never logged

| Data | What the log carries instead |
|---|---|
| E-mail address | `***@domain` (`emailDomain`). A logback `%replace` also masks any address in any message or stack trace, as a backstop for library messages. The dev-only sender prints `***@domain#1a2b3c4d` (`emailTag`: first 8 hex of SHA-256 over the lower-cased address) so two sign-ups on one domain can be told apart; recompute with `printf %s 'jane@example.com' \| shasum -a 256 \| cut -c1-8`. |
| OTP code | Nothing. The one exception is the dev-only `LoggingEmailSender`, which `CommerceConfig.validate()` refuses when `DEV_MODE=false`. |
| Owner / account / device id | Its first 8 characters and `…` (`logId` in the relay, `shortId` in commerce). Enough to find the row and to tie one incident's lines together. ⚠ The `…` is part of the log text, not the id: query with the 8 characters only, `WHERE owner_id LIKE '3f2a9c1e%'`. Pasting `3f2a9c1e…%` matches nothing. |
| Secrets: pairing secrets, tokens, entitlement headers, OTPs | Nothing, not even a prefix. |
| Query strings | Not logged anywhere: the relay's call and error lines print the route template only, and Caddy drops the query. `?token=` (Google RTDN) and `?email=` (admin) travel in queries. (`?pairingSecret=` did until F7, 2026-10-28: the joiner's poll is now a POST carrying only the secret's hash. `?hash=` on the hub-offer fetch went the same day: the hub's long-lived rendezvous key now rides a POST body, `/sync/pairing/hub-offer/fetch`.) |
| Capabilities in path segments: share id, grant-mailbox address, EPC session id, invite id, content ref (relay); the share-viewer id and device id (apex) | The route template: `/share/{shareId}`, `/sync/content/{ref}`. Ktor logs the template it matched, and the engine's own failure line is masked to `<path>` (above). Caddy rewrites the same segments in its access **and** error logs with a `multi_regexp` filter on `request>uri` (table below). Either one alone would still write the id, which is why both do it. |
| Request / response headers, User-Agent | Not logged (Caddy deletes them; Ktor never logged them). |
| Client IP address | **Nothing, full or truncated** (since 2026-12-15). Not in the relay's, commerce's or the mail server's application log: the per-IP rate limiters key on it in memory (counters that expire within an hour) and do not log it. Caddy deletes `remote_ip`, `client_ip` and the source port from every log it writes, and `X-Forwarded-For` goes with the headers. The one exception is the [incident switch](#incident-switch-an-attackers-network-for-48-hours-at-most), off by default. Commerce's `[admin]` audit lines name the socket peer, which with the shipped configuration is loopback: the console binds to loopback inside its container (`ADMIN_BIND_HOST` unset, `ADMIN_PORT` unpublished) and is reached with `docker exec`. ⚠ Binding it elsewhere would put the operator's address in those lines. |
| Exception messages from mail delivery | SMTP failures (anything with a `jakarta.mail.MessagingException` in its cause chain) are logged as `describeForLog(e)`: each class and its message with addresses redacted, no stack trace, because Jakarta Mail names the rejected recipient. Other failures on the same path (a store error) keep their stack trace. |

⚠ **This table covers what our own log statements write. Exception messages and stack traces are not
filtered beyond the email backstop**: a library's message can quote a request path (owner ids and
content refs travel in paths), a SQL statement or a snippet of the JSON it failed to parse. Those
appear only on ERROR/WARN lines for failures, but they are not guaranteed to be free of identifiers.

**Guard:** `LogStatementPiiGuardTest` in each module scans `src/main/kotlin` and fails when a log
statement interpolates an email, a raw owner/account/device id or a secret that has not been through
a redactor. It reads identifiers rather than values, so it is a tripwire, not a proof. A line that
genuinely needs one takes a trailing `// log-pii-ok: <reason>`; none does today.

## Where logs go and how long they last

| Log | Store | Bound |
|---|---|---|
| Relay, commerce, Postgres, mailpit (application lines + Caddy's *runtime* lines: certificates, config) | Docker `json-file`, the `x-logging` anchor in each compose file | **Size only:** 50 MB × 5 files per container. How much time that covers depends on traffic (days at normal load, hours in a storm). |
| Caddy **access** log, per site (`relay`, `commerce`, `apex`, `drive`) | `/var/log/caddy/<site>.log` in the `caddy_logs` volume (the dev lab's inner apex container: `apex_caddy_logs`). Read it with `docker exec <caddy> tail -f /var/log/caddy/relay.log` — JSON lines, pipe to `jq`. | **Time and size**, see below. |
| Caddy **error** log (`http.log.error`: one entry per failed proxied request, every 502/504) | `/var/log/caddy/errors.log`, same volume, same filter as the access log, same roll. | Same. |

⚠⚠ **The error log is why the global options block routes `http.log.error` away from the default
logger.** It carries the same request object as the access log — full IP, the full URI with its
query (`?pairingSecret=`), every header (`X-Entitlement`) — and without `log default { exclude
http.log.error }` it went to `docker logs` unfiltered on every upstream failure.

⚠⚠ **The default logger is filtered too**, with the same filter as the error log. It is not only
boot and certificate lines: `reverse_proxy` logs a WARN with the whole request object whenever a
client drops a response half-way ("aborting with incomplete response"), which a phone losing signal
mid-download does routinely, and that line went to `docker logs` with the full URI and every header.
On a line that carries no request the filter changes nothing.

⚠⚠ **The `error` field names the connection.** The same WARN's `error` on HTTP/1.1 is Go's
`write tcp 172.18.0.3:443->203.0.113.4:51234: …`, the client's full address and port, outside the
`request` object. Every filter therefore also rewrites `error`, replacing each `address:port->
address:port` pair with `{conn}` (seen with a dropped download through the relay's Caddyfile on
2026-12-15, before and after). `CaddyLogFilterTest` (`everyCaddyLogIsFiltered`) fails if any `log` in
the relay, commerce, apex or dev-lab Caddyfile has no filter, or one that keeps the headers, the
source port, an unmasked address or that `error`; the mail box's `MailDeploymentFilesTest` does the
same for its own.

### Client addresses over IPv6

Every stack that publishes ports (relay, commerce, mail) runs its compose network with
`enable_ipv6: true` and a ULA /64 of its own (`fdd0:d9b4:ef32:1::/64`, `…:2::/64`, `…:3::/64`).
Without it, Docker publishes a port's IPv6 side through `docker-proxy`, which reaches the container
over IPv4 from the bridge gateway: every IPv6 client arrives as the same address, so they share one
per-client rate-limit budget and every log line names the gateway. With it, ip6tables DNATs IPv6
like IPv4 (on by default since Docker 27) and the real address reaches Caddy and, through
`X-Forwarded-For`, the server's budgets (keyed per /64). Caddy's logs carry no address either way
(only the incident switch would write the /48). `ComposeClientAddressTest`
in `:sync-relay-server` pins the three networks and keeps their subnets apart.

Proved on 2026-12-15 with the mail stack on Docker 29 (the local proof plus two IPv6 clients in
different /64s, 31 reads each at a budget of 30 a minute): with IPv6 on the network, each client got
its own 30 answers and then a 429, and Caddy (then still logging addresses) logged its /48; with it
off, both arrived as the bridge gateway and shared one budget with every other client.

**Turning it on for a running stack, by hand and watched, once per box** (done on the relay and
commerce boxes on 2026-12-15; the mail box gets it from its first `up`):
1. `docker version` (27 or later) and `docker compose version` on the box. Both boxes ran Docker
   29.9.3 and compose 5.7.1.
2. `up -d --force-recreate`, never a plain `up -d`. ⚠⚠ When the network's definition changes, a plain
   `up -d` replaces the network and only **restarts** the existing containers, which come back without
   their service aliases: Caddy can no longer resolve `relay` and answers 502 while the relay itself
   runs. That took the relay down for about 3½ minutes on 2026-12-15, and a rollback with a plain
   `up -d` did the same. `--force-recreate` recreates every container on the network (Postgres and
   Caddy too) with its aliases: about 12 s down for the relay and 13 s for commerce, the JVM's start.
   If a stack is ever caught like this, `docker network connect --alias <service>` puts the alias
   back without a restart. Pin the running image tag (`RELAY_IMAGE_TAG` / `COMMERCE_IMAGE_TAG`) for
   the recreate, and give commerce its override file (`-f /opt/tenshu/commerce.override.yml`), which
   holds Postgres.
3. Docker turns on `net.ipv6.conf.all.forwarding` with the first IPv6 network, and a kernel that
   takes its IPv6 default route from router advertisements then ignores them: afterwards check
   `ip -6 route show default` still lists a route and `ping -6` gets out. Both OVH boxes have a
   static IPv6 default route, which kept working.

A request to each box over its own IPv6 address was logged with that address (masked to /48; the logs
still held addresses then), not the bridge gateway's. DNS has published AAAA records for both since 2026-12-15
(`deploy/dns/records.json`).

**How long the files last:** rolled daily (`roll_interval 24h`) or at 50 MiB, at most 5 rolled files
kept (`roll_keep 5`, gzipped), and a rolled file older than 7 days removed (`roll_keep_for 168h`).
⚠ Caddy rolls and cleans up **only when it writes**, and `roll_keep 5` usually binds before the 7
days does. So the honest statement is **at most about a week, normally 5–6 days, on a site that keeps
receiving traffic**; an idle site keeps its last lines until its next request. Docker's `json-file`
driver cannot bound by time at all, which is why these two logs no longer go to stdout.

⚠ `roll_interval` needs Caddy ≥ 2.11 (2.10 refuses to start), so the compose files and
`web/apex/Dockerfile` pin `caddy:2.11` rather than `caddy:2`: a box with a cached old `caddy:2` would
otherwise keep it, since `redeploy*.sh` pull only the app image.

**A time bound for the container logs**, if one is wanted: Docker has none for `json-file` or
`local`. The operator's route is the `journald` driver (`logging: driver: journald` in the
`x-logging` anchor) plus `MaxRetentionSec=7day` in the box's `/etc/systemd/journald.conf`, which
`docker logs` still reads. That is a host change on every box and is not in the repo. Since the
application logs now carry no addresses, IPs or full ids, the size bound is what applies.

## Incident switch: an attacker's network, for 48 hours at most

Caddy writes no client address by default (*Never logged*, above). Live defence does not need one:
floods at the network level are filtered upstream by the host's anti-DDoS, request floods by the
in-memory per-IP budgets in the relay, commerce and mail servers, and looking into an incident
afterwards mostly needs the times, paths, statuses and durations the logs keep. The switch is for
the case those do not cover: **an attack in progress** that gets through, where the operator has to
see which networks it comes from to block them.

**What it does.** Every `format filter` in the five Caddyfiles reads
`request>remote_ip {$INCIDENT_IP_FILTER:delete}`, and the same for `client_ip`. Compose passes
`INCIDENT_IP_FILTER` to Caddy with `delete` as its default. Set to `ip_mask 24 48`, the access, error
and default logs record the client's network: an IPv4 address without its last part (/24), an IPv6
address cut to its first 48 bits. Nothing else in the logs changes, the source port stays deleted,
and the switch is per box. The entries written meanwhile age out with the files (about a week,
above).

- ⚠⚠ **`ip_mask 24 48`, nothing else.** The variable is pasted into the Caddyfile as filter text, so
  another value is another filter: `ip_mask 32 128` would log full addresses. An empty or misspelt
  value stops Caddy from parsing its config, which takes the box's sites down. Hence the
  `validate` step below.
- ⚠⚠ **Never put it in `deploy.env` or `apex.env`.** Set only on the command line of one recreate,
  it is also turned off by the next plain `up -d` (every `redeploy*.sh` runs one), because Compose
  sees Caddy's environment change and recreates it with the default.
- **The privacy policy describes this switch** (logs section and retention list): only during an
  ongoing attack, network only, at most 48 hours. Using it for anything else, or for longer, breaks
  what the policy promises. ⚠⚠ **There is no second 48 hours:** the policy says the recording ends
  after 48 hours at the latest. If an attack outlasts it, the policy has to change before the switch
  goes on again.

**Balancing note (Art. 6(1)(f) GDPR)**, for the privacy policy's "exception during an attack":
- *Interest:* keeping the service reachable and its data safe for every user while an attack is
  under way, which needs the attacking networks to be identified and blocked.
- *Necessity:* the defences that need no log (the host's anti-DDoS, the in-memory per-IP budgets)
  have by definition not held when the switch is used; a block needs to know which network to block.
  It records the network, not the address (/24 and /48, the unit a block uses anyway), on the
  affected box only, for 48 hours at most.
- *The person's side:* the lines say which network made which request, not who, and they cover
  every client of that box for those hours, attacker or not. They are not used for statistics or
  combined with other data, they leave with the log files within about a week, and the switch is
  off at every other time. A user cannot expect us to leave an attack unanswered, and the policy
  tells them in advance exactly when this happens. Under those limits the interest prevails.

**Turning it on**, on the box, in the directory and with the Compose line its deploy script uses:

| Box | Directory | `COMPOSE` | Caddy's service |
|---|---|---|---|
| relay | `/opt/tenshu/repo` | line at the top of `deploy/redeploy.sh` | `caddy` |
| commerce | `/opt/tenshu/repo` | line at the top of `deploy/redeploy-commerce.sh` | `caddy` |
| apex | `/opt/tenshu/repo` | line at the top of `deploy/redeploy-apex.sh` | `apex` (the apex image is Caddy) |
| mail | `/opt/tenshu/mail` | `docker compose --env-file /opt/tenshu/deploy.env` | `caddy` |

```bash
COMPOSE="…"   # from the table
SVC=caddy     # or apex
# 1. The value must parse: a typo here would stop Caddy at the recreate.
$COMPOSE exec -e INCIDENT_IP_FILTER='ip_mask 24 48' $SVC caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile
# 2. On. --no-deps leaves the app container alone (a pinned image tag is not re-read).
#    ⚠ On the apex box Caddy IS the app (SVC=apex): this recreates the website from the
#    APEX_IMAGE_TAG in apex.env, which is not the running tag if `redeploy-apex.sh <tag>` set it
#    only for one run. Check `docker inspect` against apex.env first.
INCIDENT_IP_FILTER='ip_mask 24 48' $COMPOSE up -d --no-deps --force-recreate $SVC
# 3. Off again in 48 hours, scheduled now, in the same sitting.
systemd-run --on-active=48h --unit=tenshu-incident-ip-off \
  sh -c "cd $PWD && $COMPOSE up -d --no-deps --force-recreate $SVC"
```

The recreate restarts Caddy: a few seconds without TLS termination. Check that it took with
`docker exec <caddy container> tail -1 /var/log/caddy/<site>.log | jq .request.remote_ip`
(`"203.0.113.0"`, or `null` when off).

**Turning it off sooner**, when the attack is over: the plain recreate, then cancel the timer.

```bash
$COMPOSE up -d --no-deps --force-recreate $SVC
systemctl stop tenshu-incident-ip-off.timer
```

**Afterwards**, write down when it was on and off, on which box, and why, with the incident's
notes. The addresses logged meanwhile need nothing further: they leave with the log files within
about a week. To drop them sooner, delete the rolled files from those days in the `caddy_logs`
volume.

**Verified 2026-12-15** against `caddy:2.11` with the relay's Caddyfile (and the mail and commerce
ones with the switch off), a stand-in upstream and real requests: a ranged GET with a query and
`X-Forwarded-For` / `Forwarded` headers, a capability path, an aborted download over HTTP/1.1 (the
default logger's WARN), a 502 (the error log), a plain-HTTP request to :80, a plain-HTTP request and a
TLS 1.0 hello to :443, and an IPv6 client. Switch off: no `remote_ip`, `client_ip` or
`remote_port` field and no address anywhere in the access, error or default log. Switch on: the
same lines carried `172.18.0.0` and `fd00:4c6f:6773::`, nothing finer. `caddy adapt` of all five
Caddyfiles gave `delete` for both fields in every log with the variable unset and `ip_mask` (24/48)
with it set. `CaddyLogFilterTest` and `MailDeploymentFilesTest` pin the filter lines;
`theIncidentSwitchDefaultsToDelete` pins the Compose default.

### The Caddy `request>uri` filter

The filter applies its rules in order: first the query string goes, then each route family whose
path carries an identifier is rewritten to the template Ktor logs, and last a **backstop** replaces
any path segment of 20 or more id characters (`[A-Za-z0-9_%-]`) with `{id}`. It is in the
`access_log` snippet and the global `log errors` block of each Caddyfile. Coverage:

| Caddyfile | Logged as |
|---|---|
| `servers/sync-relay-server/Caddyfile` | `/share/{shareId}` (and `/share/{shareId}/chunk/<n>`), `/sync/grant/{address}`, `/sync/epc/{sessionId}` (and `/sync/epc/{sessionId}/<direction>`), `/sync/content/{ref}`, `/sync/invite/{inviteId}` |
| `web/apex/Caddyfile` | `/s/{shareId}` (the Mode-A share viewer), `/control/data/devices/{deviceId}` |
| `deploy/scaleway-dev/stack/Caddyfile` | Both sets: one snippet serves every site on the dev box |

The relay list is every route with a `{param}` path segment in `servers/sync-relay-server/.../routing/*.kt`.
A chunk index and an EPC direction (`up`/`down`) stay as they are, because neither is a capability.

- **The backstop** is what catches the spellings an anchored `^/share/` rule cannot see but Ktor
  still routes — `//share/<id>` (a relay URL configured with a trailing `/`; the clients now trim
  it) and `/%73hare/<id>` — and a capability route nobody wrote a rule for. It relies on every
  capability id being at least 20 characters (share id 22, content ref 69, invite id / grant address
  / EPC session id 32) and on no constant path segment being that long. It is listed twice because
  a match consumes the `/` after it, so an id directly after another id needs a second pass. Static
  asset names (`ShareViewerRoute-Bx9k2Q.js`) keep their name: the `.` ends the match.
- **`CaddyLogFilterTest`** (`:sync-relay-server`) turns this list into a failing test. It walks the
  relay's real Ktor route tree and the apex's `RuntimeApp.tsx` routes, fills every path parameter
  with a realistic value, runs each path through every `format filter` block of the three
  Caddyfiles — plain, `//`-prefixed, percent-encoded and with a query — and fails if an id survives
  or a constant route is rewritten. A new path parameter fails it until the test is given an example
  for it, which is the moment to decide whether it is a capability.
- ⚠ `/sync/content/` and `/sync/invite/` have constant siblings (`declare`, `inventory`, `reap`;
  `response`, `responses`, `ack`, `done`), and Go's RE2 has no lookahead. So the filter parks
  those siblings behind a space, which an HTTP/1 request line cannot contain. The generic rule then
  skips any segment that starts with a space, and the last rule removes the space again.
- `multi_regexp` needs Caddy ≥ 2.10. The pinned `caddy:2.11` has it.
- Verified 2026-10-27 against `caddy:2.11`. `caddy validate` passed on all three files, and the
  production relay and apex files were served real requests. No id reached either log file.
  (The backstop rules were added after that pass; `CaddyLogFilterTest` checks them with Java's
  regex engine, not with Caddy.)

**Deploying a filter change.** ⚠ The relay's Caddyfile is **bind-mounted** into the `caddy`
container (`servers/sync-relay-server/docker-compose.yml`). `deploy/redeploy.sh` does `git pull`, which
updates the file on disk, but then pulls only the relay image, and its `up -d` leaves an unchanged
`caddy` container alone — so the running Caddy keeps the **old** filter. Apply it on the box with
`$COMPOSE exec caddy caddy reload --config /etc/caddy/Caddyfile` (or `$COMPOSE up -d
--force-recreate caddy`; plain `up -d caddy` is a no-op), `$COMPOSE` being the line at the top of
`redeploy.sh` (⚠ a box from before the `servers/` move has its compose file elsewhere,
[`servers-folder-move.md`](servers-folder-move.md)). The dev lab's outer Caddyfile (`deploy/scaleway-dev/stack/`) is mounted the same
way. The apex's Caddyfile is **baked into the apex image** (`web/apex/Dockerfile`), so it ships
with the next apex image.

**Lines written before the fix stay.** The Caddy log files age out within about a week (above), but
the relay's own lines live in Docker's `json-file` log, which is bounded by **size only** — at low
traffic, ids logged by an earlier relay build can sit there for a long time. Recreating the relay
container (`$COMPOSE up -d --force-recreate relay`) starts a fresh log and drops them.

## Known gaps

- **A capability shorter than 20 characters** in a path segment would pass the backstop. None
  exists today, and `CaddyLogFilterTest` fails if a route gains one without a specific rule.
- **Exception messages and stack traces** can still quote a path. See the ⚠ warning under the
  *Never logged* table.
- **Caddy's free-text runtime lines.** The filter rewrites a line's fields; a line that puts an
  address in its message text instead is not rewritten. Go's "http: TLS handshake error from
  <ip:port>" is one, and Caddy 2.11 logs it at DEBUG, below the default logger's INFO: a plain-HTTP
  request and an SSLv3/TLS 1.0 hello to :443 wrote nothing on 2026-12-15 (below). Raising Caddy's
  log level would bring it back.
- Commerce **stores** the acceptance IP with each ToS acceptance (`Acceptance.ip`). That is database
  retention, not logging, and is out of this page's scope.
