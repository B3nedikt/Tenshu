# Updating dependencies, and what guards them

How third-party code gets into this repository, what stands in the way of a bad release, and how to
take updates.

## What guards what

| Dependency | Pinned by | Known vulnerabilities reported by |
|---|---|---|
| npm, the web apps | `web/pnpm-lock.yaml`, plus the rules in `web/pnpm-workspace.yaml` | Dependabot alerts, `pnpm audit` |
| npm, the Kotlin/JS build | `gradle/kotlin-js-store/yarn.lock` | Dependabot alerts |
| Maven | `gradle/libs.versions.toml` (versions, no checksums) | Dependabot alerts on the public repository, from `dependency-submission.yml` |
| Gradle itself | `distributionSha256Sum` in `gradle-wrapper.properties` | nothing |
| GitHub Actions | a commit hash, with the version in a comment | nothing: GitHub raises alerts only for actions named by version |
| Docker base images | an image digest after the tag | nothing |
| Images that are run, not built from (compose files, `cloud-init`, workflow `container:`, the Postfix test image) | a tag only | nothing |
| Python, the model tools | `scripts/inference/requirements-*.txt` | Dependabot alerts |
| Ruby, fastlane | `Gemfile.lock` | Dependabot alerts |

Alerts are on for both repositories, but the Maven ones exist only on the public one: internal CI does
not run, so nothing submits that list here. Dependabot's update PRs are off on purpose. The public
repository is an export (`docs/proposals/public-export.md`), so a PR merged there would be
overwritten by the next sync; fix an alert here instead.

## The npm rules

- **`minimumReleaseAge`**: a version must be a week old to enter the lockfile. Hijacked releases are
  usually found and removed within days.
- **`trustPolicy: no-downgrade`**: refuses a version published with weaker proof of its publisher than
  an earlier one had.
- **`blockExoticSubdeps`**: a transitive dependency may not come from git or a tarball URL.

pnpm also runs no dependency's install script unless it is listed; none is.

⚠ The delay holds back security fixes too. For an urgent one, add `name@version` under
`minimumReleaseAgeExclude` in `web/pnpm-workspace.yaml`, and remove it once the version is a week old.

## Updating

```bash
cd web && pnpm update -r          # the web apps, within each package's range
cd web && pnpm audit              # must end at "No known vulnerabilities found"
scripts/run-web-gate.sh
```

⚠ `pnpm update` also reformats some `package.json` files; keep only the version lines. A package
pinned to an exact version (`maplibre-gl`, `playwright-core`) does not move by itself, and `pnpm audit`
is what shows that it has to. Keep the pnpm version the same in `web/package.json`, `web/apex/Dockerfile`,
`web.yml` and `apex-image.yml`.

⚠⚠ **The `@radix-ui` packages in `web/shared` move together.** Bump one alone and the lockfile holds two
copies of Radix's focus and overlay layers. They then fight over focus: a dialog opened from a menu loops
until the stack overflows, or the page stays at `pointer-events: none`. Only the Drive and Photos suites
show it. One version each is right:

```bash
grep -cE "^  '@radix-ui/react-(focus-scope|dismissable-layer)@[0-9.]+':" web/pnpm-lock.yaml   # 2
```

⚠ **`jsdom` is held at 30.0** (`~30.0.1`). Under vitest 4.1, jsdom 30.1 breaks `URL.createObjectURL`,
which MapLibre calls on load, and the Fit and Maps suites fail with `reading '_buffer'`. Lift it together
with the move to vitest 5.

```bash
scripts/refresh-pins.py --update  # GitHub Actions and Docker base images
```

⚠⚠ **A pinned action or base image takes no security update until somebody runs this, and nothing
announces one.** Run it before building a server or apex image for release. It stays within the same
major version or tag; a new major is a manual edit. It also stops if a commit is not the one its version
comment names. Without `--update` it only checks that everything is pinned, which the commit hook and
`android.yml` do.

To add an action or image, look the hash up and write it as the neighbouring lines do:

```bash
gh api repos/<owner>/<name>/commits/<vX.Y.Z> --jq .sha
```

```bash
docker buildx imagetools inspect <image>:<tag>
```

A new Gradle version needs both lines of `gradle-wrapper.properties`; the checksum is published next
to the download, at `<distributionUrl>.sha256`.
