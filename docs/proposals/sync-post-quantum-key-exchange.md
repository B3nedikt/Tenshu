# Post-quantum key exchange: hybrid X25519 + ML-KEM-768

**Status:** Draft v0.1, 2026-12-15. Design only, no code. ✅ **Direction decided by the maintainer
(2026-12-15):** every public-key seal that crosses the relay or is stored becomes a hybrid of
X25519 and ML-KEM-768, in the order of §5; signatures wait (§6). D1 (combiners) and D3 (iOS
backend) decided the same day after the prior-art check (§8); D2 and D4 (§7) are open.
**Threat model:** the accepted risk is **T-PQ-01** (`threat-model.md` §10); TA3 points to it.
**Public claim:** the How it works page (`web/apex/content/how-it-works/overview/en.md`,
*Quantum computers*) cites this doc and T-PQ-01. ⚠ A change here that alters what is exposed, or
the plan, changes that page in the same PR.

---

## 1. Why, and why not everything

A *cryptographically relevant quantum computer* (CRQC) breaks X25519 and Ed25519 (Shor's
algorithm). It does not break XChaCha20-Poly1305 or HKDF-SHA-256 under 256-bit keys: Grover's
algorithm at best halves the effective strength, to about 128 bits.

Nobody has a CRQC today. The risk that exists today is **record now, decrypt later**: whoever keeps
a copy of ciphertext that was sealed with X25519 can open it once a CRQC exists. Tenshu's threat
model already puts the relay in the adversary set (§2), and treats TLS as availability only, so
"someone keeps a copy" is not hypothetical for us: the relay operator, a party that compromises it,
or anyone on the path who later breaks TLS's own classical key exchange.

⚠⚠ **Static public keys are worse than recorded exchanges.** Shor recovers a private key from its
public key alone. A long-lived X25519 public key that is published (A13 in a contact keyring, an
inbox key A51 in the mail registry) therefore exposes *everything ever sealed to it*, and the
attacker needs only those ciphertexts, not a recording of any handshake.

So the question is not "is Tenshu post-quantum" but **which ciphertexts were sealed with X25519 and
outlive the day a CRQC arrives**. §2 answers it.

## 2. Exposure inventory

Every X25519 use in the tree (`grep -rl X25519 platform services`, 2026-12-15), and what a CRQC
holder who kept the ciphertext would get.

| Surface | Code | What is sealed | Who can keep a copy | A CRQC yields |
|---|---|---|---|---|
| Join, offer and hub pairing | `PairingRendezvous`, `Approve*` / `Offer*` / `RespondToPairingOffer` ops | The pairing blob: `sharedIdentityKey`, `sharedVolumeKey`, A13, an A33 admission key | The relay (holds it 7 min; a copy is forever), the path | ⚠⚠ **The realm.** Every past and future block, because the volume key is a function of the phrase and never rotates (T-K-01) |
| App↔proxy pairing (EPC) | `EpcHandshake`, `RealmKeyMaterialBridge` | Realm key material for a third-party / remote app | The relay rendezvous, the path | The realm, as above |
| Shared-realm key wrap | `SharedRealmMembershipKeys`, `wrapKeyForIdentity` | A12, a shared realm's master key, wrapped to each member's A13 | The relay, for as long as the membership row exists | Every shared realm that member is in. ⚠ A13 is derived from the phrase, so it cannot be rotated without a new realm |
| Grant and contact handshake seals | `:contact-service-common` grant seal, contact invitation sealed box | A26's private half; contact identity material | The relay mailbox | The ability to act as that member; the contact link |
| Mail inbox | `MailWire.sealToIdentity`, A51 | Each message, sealed to the inbox key, queued until acked | The mail server, the edge | The message. ⚠ Internet mail was plaintext at the edge, so this guards the queue at rest; mail between Tenshu users is sealed by the sender's device and is end-to-end exposed like the rows above |

**Not exposed** (no change needed):

- **Realm data.** Blocks and content are XChaCha20-Poly1305 under symmetric keys derived from the
  phrase (Argon2id → HKDF). Those keys never travel under public-key encryption, except inside
  the pairing and EPC rows above, which is exactly why those rows are the priority.
- **Share links (Mode A).** The key is symmetric and travels in the URL fragment (ADR 0018).
- **Key derivation and storage.** Argon2id, HKDF and AES-256-GCM in platform keystores.

**Signatures** (Ed25519: A1, A4, A26, A33, the delegation chain) are not a record-now risk: a
forgery needs a CRQC at the time of forging. §6.

## 3. Design: one hybrid combiner, everywhere

### 3.1 The combiners: one standard KEM, one transcript KDF

Each seal runs X25519 **and** ML-KEM-768 (FIPS 203) and derives its key from both. There are two
shapes of seal in §2, and each gets the combiner that fits it (D1):

- **Sealing to a published key** (A12 wraps to A13, grant and contact seals, mail to A51): one
  sender, one static recipient. This is exactly what **X-Wing** is, a standardised hybrid KEM of
  ML-KEM-768 and X25519 (IETF CFRG draft), so use it as is rather than inventing a construction.
  Its key pair is derived from a 32-byte seed, which suits A13's derivation from the phrase (§3.3).
- **Pairing and EPC**: both sides ephemeral, and the result must bind a transcript the human
  checks through the SAS. No standard KEM covers that, so pairing keeps Tenshu's own HKDF
  construction, extended with the ML-KEM secret:

```
ss_x   = X25519(…)                                  // as today
(ct, ss_pq) = ML-KEM-768.Encaps(ek_recipient)       // decaps on the other side
key    = HKDF-SHA-256(ikm  = ss_x || ss_pq,
                      salt = ∅,
                      info = label || lp(x25519 pubkeys) || lp(H(ek)) || lp(ct))
```

The `label`s are the existing ones with a `/v2` suffix (`tenshu/pairing/…/v2`), so a hybrid key
can never be confused with a classical one. Security holds if **either** half holds: a flaw found in
ML-KEM leaves today's X25519 security, and a CRQC leaves ML-KEM's. This is the shape of Signal's
PQXDH and of TutaCrypt (classical DH outputs and the KEM secret concatenated into one KDF; §8).

### 3.2 Pairing: the QR code does not grow

An ML-KEM-768 encapsulation key is 1,184 bytes and a ciphertext 1,088: far too much for a
comfortable QR code. They do not need to be in it.

- **Join flow.** The QR is unchanged. The joiner (B) adds its encapsulation key `ek_B` to the
  `PairingRequest` on the relay. The SAS v2 transcript (`pairing-flow.md` §3, step 3) gains
  `lp(H(ek_B))`, so a relay that swaps `ek_B` changes the host's code and the human catches it, the
  same way it catches a swapped `PublicKey B` today. On Approve, the host encapsulates to the
  pinned `ek_B` and the response carries `ct`; `ct` is in the KDF `info`, so a swapped `ct` fails
  the AEAD.
- **Offer flow.** The offerer's QR gains `H(ek_B)`, 32 bytes (52 base32 characters), and `ek_B`
  itself goes to the relay with the offer. The responder refuses an `ek_B` whose hash is not the
  QR's. The optical channel already authenticates `PublicKey B` (§4.5); it now authenticates `ek_B`
  too.
- ⚠ **What this buys, precisely:** resistance to a *passive* recorder with a future CRQC. An
  *active* attacker who already has a CRQC at pairing time is out of scope, as today: the SAS is
  derived from the X25519 secret.
- ⚠ Size: the request and response each grow by about 1.2 KB. Check every relay cap on the pairing
  routes (`PairingWireLimits`, the relay's body limits) before PQ-1.

### 3.3 Static recipients: A13, inbox keys, contact keys

- **A13 gains a hybrid twin, derived from the phrase like A13 itself.** X-Wing derives its key
  pair from a 32-byte seed, so
  `seed = HKDF-SHA-256(ikm = BIP-39 entropy, info = "tenshu/realm-enc-xwing-seed/v1", L = 32)`
  re-derives it on any device that has the phrase, with the same domain-separation argument as
  T-K-04. Its public key is published wherever A13's is (contact keyring, membership rows). The
  classical A13 stays, to open what was wrapped to it before.
  ⚠ *Unusual, so review it:* Proton and Ente keep password-wrapped private keys on their servers
  and can mint new post-quantum keys at will; our recipient key is a function of the phrase and
  cannot be rotated (§8).
- **Wraps are re-made, but past copies stay exposed.** Once members publish an ML-KEM half, an
  owner device re-wraps each A12 as a hybrid. ⚠⚠ A classical wrap that someone already copied
  stays openable by a CRQC; re-wrapping protects only what is sealed from then on. The page must
  not imply otherwise.
- **Inbox keys** already rotate (`RotateMailInboxKey`). A rotation after PQ-3 makes a hybrid key
  row; the edge seals hybrid whenever the registry has the ML-KEM half, else classical.

### 3.4 Wire, schema and relay

- New fields on rows (A13's public half, inbox key rows, membership rows) are a reshape:
  **House Rule 9**, bump the owning service and ship its `SchemaMigration` in the same PR.
- The relay stores these as opaque bytes and does no cryptography (House Rule 1). It changes only
  where a size cap or a route's shape changes, which is a `RELAY_PROTOCOL_VERSION` question
  (§7.5 of `core-schema-evolution.md`), accepted as a `[min, current]` range.
- Pairing has no version fallback today (SAS v2 is lockstep): a v2 and a v3 device show different
  codes, and every code screen already tells the user to update both.

## 4. Libraries

| Platform | X25519 today | ML-KEM-768 |
|---|---|---|
| JVM (Android, desktop, relay tests) | BouncyCastle | BouncyCastle; the catalogue pins 1.86, and BouncyCastle has shipped ML-KEM since 1.79 (verify the API we need) |
| JS (web) | `@noble/curves` | `@noble/post-quantum` (same author and audit lineage), new dependency |
| iOS (K/N) | libsodium via cinterop, because CryptoKit is unreachable from K/N (`X25519Backend`) | ⚠⚠ **The real cost.** libsodium has no ML-KEM, and CryptoKit's ML-KEM needs iOS 26 while our apps support iOS 16 (one app 17). Options in D3 |

Every backend is pinned to the FIPS 203 known-answer tests on every lane, the way the iOS crypto
backends are pinned to JVM vectors today (`iosTestCheck`).

## 5. Phases

| Phase | Delivers | Closes |
|---|---|---|
| **PQ-0** | `MlKemBackend` on JVM, JS and iOS; the combiner; FIPS 203 vectors on all lanes | Nothing yet; makes the rest cheap |
| **PQ-1** | Hybrid join, offer, hub and EPC pairing (§3.2) | ⚠⚠ The top rows of §2: the realm itself |
| **PQ-2** | A13's ML-KEM half, hybrid A12 wraps and re-wrap, hybrid grant and contact seals (§3.3) | Shared realms and membership |
| **PQ-3** | Hybrid inbox keys and Tenshu-to-Tenshu mail seals | The mail queue |
| **PQ-4** | Signatures (§6), only on its trigger | Forgery after a CRQC exists |

PQ-1 first because its payload is the whole realm and pairing is already a lockstep protocol.

## 6. Signatures wait, and what would move them

Ed25519 signatures cannot be broken retroactively for profit: a forged block or delegation is
useful only if made after a CRQC exists, and is refused once keys move. Migrating them (ML-DSA,
FIPS 204) touches every block, A1 itself and the delegation chain, and A1 is unrotatable
(`admission-revocation-names-the-capability.md` §5b.1). **Trigger:** a credible public estimate of
a CRQC within the lifetime of a realm, or NIST's deprecation of classical signatures entering
force (its draft transition puts it at 2030 for deprecation and 2035 for disallowal; re-check
when deciding).

## 7. Decisions

| # | Decision | Recommendation |
|---|---|---|
| D1 | Combiner | ✅ **Revised 2026-12-15 after §8:** a standard construction wherever one fits, our own only where none does (§3.1). **X-Wing** for every seal to a published key (A13, A51, grant and contact seals): it is that exact case, analysed and standardised, and Proton's choice of the IETF composite construction over a house one is the pattern. **HKDF over `ss_x ‖ ss_pq` with the transcript in `info`** for pairing and EPC, because the SAS must bind a two-sided ephemeral transcript that no standard KEM describes; Signal (PQXDH) and Tuta (TutaCrypt) do the same. ⚠ Check X-Wing's support in BouncyCastle 1.86 and `@noble/post-quantum` in PQ-0; where it is missing, X-Wing is small enough to compose from ML-KEM-768, X25519 and SHA3-256 against its test vectors. |
| D2 | Parameter set | ML-KEM-768: FIPS 203's recommended default and the one browsers ship in TLS. 1024 costs 400 bytes more per key for a margin we do not need behind a hybrid. |
| D3 | iOS backend | ✅ **Revised 2026-12-15:** (a) **PQClean (or liboqs) via cinterop now**, linked the way libsodium is, so every iOS device from 16.0 up gets the same code and the same vectors. (b) **CryptoKit** (ML-KEM-768/1024 and ML-DSA, Apple's own implementation) **replaces it once the floor reaches iOS 26**, and PQClean is deleted. CryptoKit *alone* is not possible before then: a device below 26 would have no hybrid at all. (c) *Considered and declined for now (2026-12-15):* CryptoKit on iOS 26+ with PQClean as the fallback below. It would interoperate, since ML-KEM is deterministic per FIPS 203 and both backends pass the same vectors, but it buys little and costs a lot while the fallback must ship anyway: PQClean stays in every binary and still needs maintaining and vectors; K/N cannot call CryptoKit, so each app would inject a Swift bridge, and a missing injection falls back silently with nothing going red (an inert seam); and `iosTestCheck` would need both an iOS 26 and an older simulator to cover both paths. ML-KEM runs a handful of times per pairing or share, never per file, so CryptoKit's speed does not matter here. Keep one `MlKemBackend` interface so (b) is a single swap. Revisit when `project.yml` moves to 26. |
| D4 | When | Start PQ-0 now; ship PQ-1 with the next pairing protocol change, or on its own if none is near. No public date until PQ-1 is scheduled: the page says *planned* and links here. |

## 8. Prior art (checked 2026-12-15)

Everyone who has moved does the same three things: **hybrid** (classical plus ML-KEM, never ML-KEM
alone), framed against **record now, decrypt later** rather than a live quantum attacker, and
**key exchange first, signatures later**. This plan follows all three.

| Who | What shipped | How it compares |
|---|---|---|
| Signal | PQXDH (X25519 + Kyber-1024) in 2023, then a post-quantum ratchet | Same transcript-KDF shape as our pairing combiner (§3.1) |
| Apple | PQ3 for iMessage (2024); quantum-secure TLS by default in URLSession and Network.framework from iOS 26; ML-KEM and ML-DSA in CryptoKit from iOS 26 | CryptoKit is D3's option (b) once our floor reaches 26 |
| Tuta | TutaCrypt (X25519 + Kyber-1024, HKDF-SHA-256) from March 2024; all accounts by March 2026, per Tuta | Same combiner shape as our pairing; same scope note (no active quantum attacker) |
| Proton | Hybrid ML-KEM + X25519 inside OpenPGP, an IETF draft Proton co-authored; on for all Mail accounts as an opt-in setting from May 2026; older mail to be re-encrypted later; Drive and other products later, no date | Standard composite construction for static recipients: the reason D1 now prefers X-Wing there. Re-encryption is our A12 re-wrap, with the same limit: it cannot help against a copy already made |
| Ente | X25519 + ML-KEM key exchange live only in its cast (TV) feature, August 2026; says symmetric photo encryption needs no change and the public-key sharing layer is still to move, no date | Same analysis as §1/§2. Ente started with its smallest surface; we start with the largest (pairing carries the realm) |

**Where Tenshu differs:** the recipient key A13 is derived from the phrase and cannot be rotated
(§3.3), where Proton and Ente can mint new keys because their private keys are password-wrapped on
their servers. And the relay's own TLS may already negotiate a hybrid key exchange if its Caddy is
built with a Go release that enables X25519MLKEM768 by default. ⚠ Unverified; it would protect
against a network recorder, never against the relay itself (AD5), so it changes nothing above
and the public page must not claim it until checked.

Sources: [Proton](https://proton.me/blog/introducing-post-quantum-encryption),
[IETF PQC in OpenPGP](https://datatracker.ietf.org/doc/draft-ietf-openpgp-pqc/),
[Ente](https://ente.com/blog/first-steps-to-post-quantum/),
[Tuta](https://tuta.com/blog/post-quantum-cryptography),
[TutaCrypt spec](https://tuta.com/documents/tuta-crypt-spec.pdf),
[Apple Platform Security](https://support.apple.com/en-au/guide/security/quantum-secure-cryptography-apple-devices-secc7c82e533/web).
