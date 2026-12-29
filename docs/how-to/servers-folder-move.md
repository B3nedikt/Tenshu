# The servers moved under `servers/` — what each host needs

`sync-relay-server/`, `commerce-service/`, `mail-server/` and `hub/` now live in `servers/`. The
Gradle project names did not change (`:sync-relay-server` and so on; `settings.gradle.kts` points
each at its folder), and neither did the images, the image tags or the compose **project names**.
What changed is every path a host spells: the `-f` of a compose command, the build context, and the
`deploy.env` symlink the relay's bootstrap writes.

Do this once per host, at its first deploy of a commit from after the move. Merging the move
changes nothing on a host: only the first-boot cloud-init and the redeploy scripts pull
`/opt/tenshu/repo`, and nothing pulls it on a timer. A host keeps running the old layout until
someone deploys to it.

⚠⚠ **Neither OVH box has moved yet (checked 2026-12-16).** A command that names `servers/…` fails there with "no such
file". Where it must not fail, take the compose file from the running container, which works before and after the move:

```bash
docker inspect -f '{{index .Config.Labels "com.docker.compose.project.config_files"}}' sync-relay-server-relay-1   # commerce: commerce-service-commerce-1, two files
```

⚠⚠ **The repository a host pulls must carry the move first.** A box clones `git_repo_url`, which
defaults to the public export, not this repository. Until the export has the move, the pull in
`redeploy.sh` / `redeploy-commerce.sh` brings no `servers/` (and a failed pull is ignored,
`|| true`), so they fail at `-f servers/…` with "no such file". The running stack is untouched, but nothing deploys.
Check with `git -C /opt/tenshu/repo ls-tree --name-only origin/HEAD servers/` after a fetch.

`deploy/reset-test-data.sh` reads each target image's migration list at the image's own commit, and
falls back to the old root-level path for images tagged before the move. It needs nothing.

## Who needs what

| Host | Runs from the repo? | What to do |
|------|---------------------|------------|
| Relay (OVH) | yes, `/opt/tenshu/repo` | Steps 1–5 below |
| Commerce (OVH) | yes, `/opt/tenshu/repo` | Steps 1, 3–5 (no symlink) |
| Dev lab (`deploy/scaleway-dev/`) | yes | A box built from these templates: nothing. One built before the move: steps 1, 3 (the `/opt/tenshu/compose` wrapper), 4 |
| Apex | its own `web/apex/` compose, untouched | nothing |
| Hub (the Pi) | no: systemd units under `/opt`, a tarball copied by `docs/how-to/hub-pi-deploy.md` | nothing |
| Mail server | not deployed from this tree | nothing |
| Scaleway relay and commerce, retired DigitalOcean droplets | — | nothing; never `terraform apply` the DigitalOcean commerce stack (below) |

## Steps

**1. Pull.** `cd /opt/tenshu/repo && git pull --ff-only`. The old `sync-relay-server/` folder
stays behind if anything untracked is in it (the `deploy.env` symlink, an on-box `build/`). That is
harmless, and step 2 explains how to clear it.

**2. Relay only: move the env symlink.** The bootstrap linked `/opt/tenshu/deploy.env` into the
compose folder:

```bash
ln -sf /opt/tenshu/deploy.env /opt/tenshu/repo/servers/sync-relay-server/deploy.env
rm -f /opt/tenshu/repo/sync-relay-server/deploy.env && rmdir /opt/tenshu/repo/sync-relay-server 2>/dev/null || true
```

Every scripted command passes `--env-file /opt/tenshu/deploy.env` explicitly, so the symlink only
serves a hand-typed `docker compose --env-file deploy.env` run from the compose folder.

**3. Fix any command written onto the host.** Cloud-init runs once, so the scripts it wrote at first
boot still spell the old paths. The OVH boxes are copies of the Scaleway ones
(`move-to-ovh.md`), so they carry those scripts too. Look for them:

```bash
grep -rln -e 'sync-relay-server/docker-compose' -e 'commerce-service/docker-compose' /opt/tenshu --include='*.sh' --exclude-dir=repo; grep -l -e 'sync-relay-server/docker-compose' -e 'commerce-service/docker-compose' /opt/tenshu/compose 2>/dev/null
```

In each hit, change `-f sync-relay-server/…` to `-f servers/sync-relay-server/…` (and the same for
`commerce-service`). On the dev lab that is the `/opt/tenshu/compose` wrapper. `bootstrap.sh` only
matters if you will run it again. Shell history and aliases are yours to remember.

**4. Check the project before `up`.** It must resolve to the same project and the same volumes as
before. Otherwise compose starts an empty stack beside the real one:

```bash
docker compose -f servers/sync-relay-server/docker-compose.yml --env-file /opt/tenshu/deploy.env config | grep -E '^name:|^  [a-z_]+:$' ; docker volume ls
```

Expect `name: sync-relay-server` (commerce: `commerce-service`; dev lab: `tenshu-dev`, pinned by its
`-p`), and the existing `<project>_relay_data` / `<project>_caddy_data` volumes in the list.

⚠⚠ Never add `--project-directory` or change `-p` to make a path work. Either one renames the
project, and the next `up -d` starts on fresh volumes: no relay data and no TLS certificates.
The dev lab is the one stack that already passes both, and its values did not change.

**5. Deploy as usual.** `deploy/redeploy.sh` / `deploy/redeploy-commerce.sh` from a checkout of
this commit or later. They pull first and then use the new paths. An older copy of either script
now fails at `-f` with "no such file" and leaves the running stack untouched. Then check
`docker compose … ps` and the health URL as the script prints.

## Terraform

The cloud-init templates changed (the paths above), so a `plan` shows a `user_data` diff:

- **OVH hosts** (`deploy/ovh-host/`): their template names no server path, so no diff.
- **DigitalOcean relay** (retired): `ignore_changes = [user_data]`, so no diff.
- **Scaleway relay, commerce, dev lab**: an in-place update of the stored user_data. Nothing on the
  box changes and nothing is replaced (`deploy/scaleway-dev/main.tf` records the measurement).
- **DigitalOcean commerce** (retired): no `ignore_changes`, and a user_data change **replaces the
  droplet**. Do not apply that stack.

## CI and images

`relay-image.yml` and `commerce-image.yml` watch `servers/<module>/**` now and build with the repo
root as context, as before. An image built before the move and one built after are interchangeable.
