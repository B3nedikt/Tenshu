# Releasing the Linux packages

The runbook for publishing a Tenshu release to the APT repository at `https://releases.tenshu.app/apt`.
The design and what has been measured are in [`desktop-linux-port.md`](../proposals/desktop-linux-port.md)
§13 to §15. 🐧 marks a step on the Linux build host, 🍎 one on the Mac that holds the bucket's key.

⚠ Not run end to end yet: there is no repository key and nothing has been published.

## 1. 🍎 Once: the repository key

**The structure** (decided 2026-12-01): a **primary key that only certifies**, kept offline, and a
**signing subkey** in gpg's keyring on the Mac. Users' machines trust the primary's fingerprint, and
apt accepts any subkey of it that their copy of the keyring holds. So the subkey can later move to a
hardware token with nothing for users to do; a **new** subkey needs their keyrings updated (today:
fetching the key again). `scripts/linux-sign-release.sh` refuses a release signed by the primary itself.

⚠ **No expiry, on either key, and what it costs.** A user's copy of the keyring is the file they
downloaded once: if its key expired, every `apt update` would fail until they fetched the key again.
The other side: a subkey that leaks stays valid for every existing user, and a revocation reaches them
only by the same channel, fetching the key again. Both are why a `tenshu-archive-keyring` package,
which apt keeps current, is owed (`desktop-linux-port.md` §15.3).

⚠ Run the blocks below **in one terminal window, in order**: `$FPR` and `$BACKUP` live in that shell,
and every command that uses them stops with an error if they are not set.

```bash
brew install gnupg pinentry-mac
```

```bash
mkdir -p ~/.gnupg && chmod 700 ~/.gnupg && { grep -q "^pinentry-program" ~/.gnupg/gpg-agent.conf 2>/dev/null || echo "pinentry-program $(brew --prefix)/bin/pinentry-mac" >> ~/.gnupg/gpg-agent.conf; } && gpgconf --kill gpg-agent
```

Make the primary key and the subkey. gpg asks for a passphrase through pinentry-mac. ⚠ Do **not** tick
*Save in Keychain* yet: this passphrase also protects the offline backup made below.

```bash
gpg --quick-gen-key "Tenshu repository signing key <support@tenshu.app>" ed25519 cert never
```

```bash
FPR=$(gpg --with-colons --list-secret-keys "Tenshu repository signing key" | awk -F: '$1=="fpr"{print $10; exit}'); echo "$FPR"
```

```bash
gpg --quick-add-key "${FPR:?}" ed25519 sign never
```

Back up the **whole** key, primary included, and the revocation certificate gpg made with it, to an
encrypted USB stick kept apart from the Mac (a paper copy of the key file as well, if you like). It is
the only way to make a new subkey or to rotate; losing it means a new repository key, and every user
adding the repository again. Set `BACKUP` to the stick's folder; nothing is written into the checkout:

```bash
BACKUP=/Volumes/<your encrypted stick>
```

```bash
gpg --armor --export-secret-keys "${FPR:?}" > "${BACKUP:?}/tenshu-repository-key-PRIMARY.asc" && cp ~/.gnupg/openpgp-revocs.d/"${FPR:?}".rev "${BACKUP:?}/" && ls -l "${BACKUP:?}"
```

Then take the primary off the Mac, keeping only the subkey. gpg asks twice whether to delete, and
pinentry once more for each secret key; answer yes to all:

```bash
SUB=$(mktemp) && gpg --armor --export-secret-subkeys "${FPR:?}" > "$SUB" && gpg --delete-secret-keys "${FPR:?}" && gpg --import "$SUB"; rm -P "$SUB"
```

`gpg --list-secret-keys` now shows `sec#` (the primary is not here) and `ssb` (the subkey is).

Now give the subkey on the Mac a passphrase of its own, and tick *Save in Keychain* this time if you
want macOS to remember it. The backup on the stick keeps the old one:

```bash
gpg --passwd "${FPR:?}"
```

Eject the stick and keep it away from the Mac. Last, commit the public key: the keyring package carries
it to users' machines, and every release is checked against it.

```bash
gpg --export --export-options export-minimal "${FPR:?}" > packaging/linux/keyring/tenshu-archive-keyring.gpg
```

⚠ The committed file is the repository's key. Commit it again whenever the key changes (a new subkey,
a revoked one; §4): the release and signing scripts refuse a release whose key differs from it.

## 2. 🐧 Build

On each architecture's build host (x86-64 and arm64), from the release commit:

```bash
scripts/linux-package.sh
```

Copy the second architecture's `dist/linux/*.deb` beside the first, then:

```bash
scripts/linux-release.sh dist/linux <other-arch-dir>
```

It refuses anything but the whole suite in one version, the keyring package included, and a keyring
package that does not carry the committed key. It leaves the repository, **unsigned**, in
`build/linux-release/apt/`. It needs no secret: the committed key's fingerprint goes into the Release.
Copy that directory to the Mac's checkout, same path.

## 2b. 🍎 Sign

```bash
scripts/linux-sign-release.sh
```

It signs with the subkey and checks both signatures against the committed key alone, the way apt will:
by a subkey of that key, SHA512. It refuses a Release built for another key, a signature by the primary,
and a subkey the committed key does not hold.

## 3. 🍎 Publish

```bash
scripts/linux-direct-publish.sh --dry-run
```

Read the uploads and the manifest diff. The dry run refuses, before any network, a repository whose files
are not what its signed Release says, a missing by-hash copy, a suite without Control, a keyring of
another key, a source naming a test server, a downgrade, a published version with other bytes and a
change of key. Then:

```bash
scripts/linux-direct-publish.sh
```

It uploads in four phases: the packages, the by-hash index copies, `InRelease`, then the rest. A failure
in the first two phases leaves the old release whole for apt; one in the last phase leaves the new
release live for apt and the plain files of the old one for clients that do not fetch by hash. Run it
again to finish either way. It deletes nothing: the previous
release's packages and by-hash copies stay for clients that read the old `InRelease` moments ago.
Finally it writes `store/linux-release.json`. Then:

```bash
scripts/linux-direct-publish.sh --verify
```

which downloads every package, the keyring and the source from the public URLs and checks their hashes and
caching, and checks that the served `InRelease` names the manifest's version and key. Commit `store/linux-release.json` and deploy the apex: the Linux download pages read it.

## 4. 🍎 A new signing subkey, or a revoked one

Every Tenshu machine has the `tenshu-archive-keyring` package (the download page installs it by name),
and on every upgrade it puts the key it carries where apt reads it. So a change of subkey reaches users
through releases signed by the subkey they already trust. Work with the primary in a separate keyring,
never in the Mac's own, in one terminal window:

```bash
FPR=<primary fingerprint>; export GNUPGHOME=$(mktemp -d) && gpg --import "/Volumes/<your encrypted stick>/tenshu-repository-key-PRIMARY.asc"
```

1. Add the new subkey, or revoke the old one:

```bash
gpg --quick-add-key "${FPR:?}" ed25519 sign never
```

   or `gpg --edit-key "$FPR"`, then `key <n>` (the subkey's line), `revkey`, and `save`.
2. Export the changed public key **from this keyring** into the checkout and commit it:

```bash
gpg --export --export-options export-minimal "${FPR:?}" > packaging/linux/keyring/tenshu-archive-keyring.gpg
```

   For a new subkey, also take its secret to the Mac's keyring, but do not sign with it yet
   (step 4):

```bash
gpg --export-secret-subkeys "<new subkey fingerprint>!" | GNUPGHOME=~/.gnupg gpg --import
```

   Then `gpgconf --kill gpg-agent; rm -rf "$GNUPGHOME"; unset GNUPGHOME`.
3. Release, **signed by the subkey users have now**. Its keyring package carries the change.
   `scripts/linux-sign-release.sh` checks the signature against the key that is published, so a release
   signed by a subkey users do not have yet is refused.
4. ⚠⚠ **Wait before signing with the new subkey.** The repository holds one release, so a machine that
   was off while step 3's release was current goes straight to the next one; if that is signed by the
   new subkey alone, the machine cannot verify it, and its user has to fetch the key again by hand.
   Keep signing with the old subkey for a few releases and a few months, then switch: in the Mac's
   keyring, `gpg --edit-key "$FPR"`, `key <n>` (the old subkey), `delkey`, `save`.

⚠ A revocation protects only machines that have upgraded since. A machine that has not, keeps trusting
the revoked subkey until it does.

## 5. Later

- Deleting a previous release's packages and by-hash copies after a grace period.
- Signing a release with two subkeys at once, which would make step 4's waiting unnecessary.
- `Valid-Until` and a re-signing schedule (§15.3).
