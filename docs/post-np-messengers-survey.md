# Post-NP messengers: survey and comparison

*Research note for PNPC (Post-NP Communication Channel). Written 2026-12-14; §4.1 and §6 extended the same day after reading each open-source project's code. Companion to [cryptography-if-p-equals-np.md](cryptography-if-p-equals-np.md), referred to below as "the main doc".*

This note looks for existing messengers, calling systems and key-distribution products that would stay secure if P = NP and a practical NP algorithm existed. It grades each against the requirements from the main doc and compares them. It ends with the recurring mistakes, whether to build PNPC or fork an existing project, and what PNPC can take from the rest.

---

## Contents

1. [Summary](#1-summary)
2. [Evaluation criteria](#2-evaluation-criteria)
3. [Results at a glance](#3-results-at-a-glance)
4. [Detailed assessments](#4-detailed-assessments)
5. [Recurring failure patterns](#5-recurring-failure-patterns)
6. [Build or fork?](#6-build-or-fork)
7. [What PNPC should take from this](#7-what-pnpc-should-take-from-this)
8. [Method and limitations](#8-method-and-limitations)
9. [Sources](#9-sources)

---

## 1. Summary

- **We found no existing messenger that survives P = NP end to end.** None that we could verify gets all three right: truly random pads, physical (or QKD) pad distribution, and information-theoretic authentication. That includes the 16 open-source projects whose code we read (§4.1).
- **The two closest projects fail only on pad generation.** luar (Android, December 2026) and ASH (Android and iOS, 2026) authenticate every message with a correct information-theoretic MAC, give each person their own part of the pad, and stop when the pad runs out. But both make the pad by stretching the operating system's random generator, mixed with a short sample of motion-sensor or touch data. An attacker with a P = NP algorithm who recorded the traffic can solve for the few hundred bits behind each pad, then read and forge every message (§4.1.1, §4.1.2).
- **Older open-source tools fail on authentication.** Jericho Comms, Parappnoid and One Time Chat authenticate with a hash function, which a P = NP attacker can invert. GhostLine claims an information-theoretic MAC, but we found it can be forged with simple arithmetic, without needing P = NP at all (§4.1.5). vernam only checks a fixed word at the start of each message, and veil has no MAC.
- **Many "one-time pad" apps aren't one-time pads.** Zendo, OneCryption, BeProg and a DIY LoRa messenger generate their "pads" with a pseudorandom generator, derive them from a short code word, or quietly use AES. So do most small open-source apps (§4.1.9). Under P = NP, a pad stretched from a short seed is just a stream cipher (main doc §3.3).
- **"Quantum-secured" services mostly fail too.** China Telecom's quantum calls and messaging, Russia's ViPNet QSS Phone, the 2017 Micius Beijing–Vienna video call, and QRNG phones like the Galaxy Quantum all use quantum-derived keys to drive conventional ciphers (SM4, GOST, AES). They protect against key theft in transit, not against P = NP.
- **The genuine post-NP deployments are demonstrations, not products.** Japan's Tokyo QKD Network ran OTP-encrypted video and a Mitsubishi OTP smartphone (2010–2012). Toshiba sent 3.1 TB of genome data with OTP over QKD in 2020. Neither documents how messages are authenticated.
- **The most serious post-NP key-distribution design is DSKE** (Quantum Bridge Technologies). It uses physically delivered random data, information-theoretic MACs and Shamir secret sharing across several "security hubs". It is key-distribution infrastructure, not a messenger, its usual integrations feed AES or WireGuard, and its IETF draft has expired.
- **For the build-or-fork decision: nothing can be adopted as is, but luar is a workable starting point.** Its MAC, pad bookkeeping, QR transfer and most of its user flow already match the PNPC user journey. A fork needs a new pad generator (camera-sensor noise through an information-theoretic extractor, with both phones contributing), plus USB cable transfer, voice and a Freeze button. The project is two days old and unreviewed. §6 scores luar and ASH against the user-journey checklist.
- **Other useful precedents:** entropy-ledger's specification and Toeplitz MAC, Jericho's in-person pad exchange and decoy traffic, DSKE's multi-hub design, NICT's "download pad to an SD card from a QKD node", and handheld QKD "quantum ATMs" for topping up. §7 lists them.

---

## 2. Evaluation criteria

Each system is checked against the requirements from the main doc:

| # | Criterion | Why it matters under P = NP | Main doc |
|---|---|---|---|
| C1 | **Pad from physical entropy, never stretched** | A pad produced by a pseudorandom generator is a stream cipher, so its seed can be recovered | §3.3, §8.3 |
| C2 | **Pad distributed physically or by QKD** | Pads sent under AES, TLS or similar are exposed retroactively | §8.1, §9.4 |
| C3 | **XOR one-time pad, no reuse** (including concurrent senders) | The only confidentiality that survives; reuse breaks it | §6.1, §9.3 |
| C4 | **Information-theoretic authentication** (ε-almost-XOR-universal hash with a one-time mask) | Hash-based MACs fall to preimage search | §6.2 |
| C5 | **No computational fallback** | Falling back to AES when pads run out silently drops security | §9.3 |
| C6 | **Pad custody and deletion** | Password-encrypted pads don't help under P = NP; only physical custody does | §8.4 |
| C7 | **Verifiable design** (published design or source) | Unverifiable claims can't be graded | — |

**Verdicts:**

- **Survives:** C1–C5 met.
- **Confidentiality only:** content stays secret given good pads, but messages can be forged or altered.
- **Conditional:** survives only under an extra assumption (non-colluding hubs, an unobservable channel, a slow algorithm, a specific configuration).
- **Fails:** content can be read in ordinary use by a P = NP attacker.

---

## 3. Results at a glance

| System | Kind | Status | Pad / key source (C1) | Distribution (C2) | Authentication (C4) | Verdict |
|---|---|---|---|---|---|---|
| **luar** | Open-source Android OTP messenger (Flutter, Rust) | v0.1.2, Dec 2026 | OS random generator XOR a BLAKE3 stretch of ~4 KB of accelerometer data | QR codes in person | One-time Poly1305 key from the pad | **Fails** (pad generation only) |
| **ASH** | Open-source Android/iOS OTP messenger (Kotlin, Swift, Rust) | v0.2.2, Feb 2026; last commit Apr 2026 | OS random generator seeded or XORed with gesture data | QR codes in person | Two GF(2¹²⁸) polynomial tags with one-time masks | **Fails** (pad generation only) |
| **entropy-ledger** | Open-source protocol prototype (Python) | Dec 2026 | Test pads from `os.urandom`; physical-entropy mode disabled pending review | None (files moved by hand) | Masked Toeplitz hash over GF(2) | **Fails** as shipped; core survives with real pads |
| **Jericho Comms** | Open-source OTP group chat | v2.1.0, Jan 2026 | Photo/webcam pixel bits + Von Neumann extractor, or imported HRNG | In person (USB, SD, disc) | Skein/Keccak-512 hash of pad ‖ ciphertext, masked with pad bits | **Confidentiality only** |
| **GhostLine** (EnKryP) | Open-source OTP group chat (Rust) | Whitepaper Sept 2025; no licence | User-supplied file; README suggests `/dev/urandom` | "Secure out-of-band channel" | Claimed Wegman–Carter; construction flawed | **Confidentiality only** (auth broken even without P = NP) |
| **Parappnoid** | Open-source Android OTP text tool | Archived 2020 | External TRNG file, or Java SecureRandom | QR code sequences | SHA-256(key ‖ pad ID ‖ ciphertext), unmasked | **Confidentiality only** (TRNG mode); **Fails** (SecureRandom mode) |
| **Yubisec** | Hackathon OTP over SMS | 2015 prototype | YubiKey NEO hardware RNG XOR local RNG | Provisioned onto both YubiKeys; read by the phone over NFC | None in the code | **Confidentiality only** |
| **Perfectly Secret Messaging Toolkit** | Air-gapped OTP tool | Manual only | Least significant bits of two photos | QR codes or SD card | None stated | **Confidentiality only** (entropy uncertain) |
| **One Time Chat** (MIT) | Class project | 2015 | Kernel `/dev/random` fed by a TrueRNG, or `/dev/urandom` | "Secure way" (unspecified) | HMAC-SHA256 keyed with pad bytes | **Fails**; authors say not secure |
| **veil** | Open-source Android OTP tool | May 2026 | Browser `crypto.getRandomValues` | QR codes in person | None | **Fails** |
| **vernam** | Open-source OTP messenger (Ionic) | Mar 2026 | Browser `crypto.getRandomValues` | QR codes in person | Fixed word "VERNAM" inside the ciphertext | **Fails** |
| **qgap** | Open-source chat app with an OTP mode (Flutter) | Aug 2026 | .NET random generator | Key file | None; key index wraps around | **Fails** |
| **Other small projects** (otpchat, Qt otp-messenger, IV-chat, Crypto-App, ashleaf) | Hobby and prototype tools | 2017–2026 | OS or non-cryptographic generators, raw sensor values, or test files | USB, NFC, or none | None, or computational | **Fails** |
| **otpkx** (Bosk et al.) | Research: NFC pad exchange | 2015 paper | Not verified | NFC | Not verified | **Not assessed** |
| **Zendo** | Closed-source OTP chat | 2015, appears inactive | Reportedly Java SecureRandom | Wi-Fi Direct / Multipeer under an AES key from a QR code | HMAC | **Fails** |
| **OneCryption** | Closed-source iOS OTP files | v2.x, 2025 | iOS cryptographic random generator | Nearby transfer, mechanism unspecified | Not stated | **Fails** |
| **BeProg** | Closed-source "OTP" messenger | App Store | Proprietary; users connect with a code word | Not documented | Not documented | **Fails** (inferred) |
| **Pi Pico LoRa messenger** (Selva) | DIY hardware | 2025 | Derived deterministically from initial entropy | SD card copies | Truncated HMAC optional | **Fails** |
| **NICT Tokyo QKD Network: OTP video and Mitsubishi OTP smartphone** | QKD-fed OTP demos | 2010–2012 | QKD | QKD, then download to the phone's SD card | Not documented | **Confidentiality survives; auth undocumented** |
| **Toshiba / Tohoku genome transfer** | QKD-fed OTP data transfer | 2020 | QKD (~10 Mbit/s) | 7 km dedicated fiber | Not documented | **Confidentiality survives; auth undocumented** |
| **Micius Beijing–Vienna call** | Satellite QKD + AES | 2017 demo | QKD | Satellite | Computational | **Fails** (AES-128) |
| **China Telecom Quantum Secure Call / Quantum Secret** | Commercial calling and messaging | 2021– | Quantum keys preloaded on SIM; network-generated session keys | Store visit, then network | Computational | **Fails** (SM-series ciphers, PQC) |
| **ViPNet QSS Phone** (InfoTeCS / MSU) | QKD desk phone | 2019–2022 | QKD | Fiber | Computational | **Fails** (symmetric cipher) |
| **DSKE** (Quantum Bridge) | Key-establishment protocol | IETF draft expired (Mar 2025) | Pre-shared random data from hubs | Physical shipment or QKD | IT polynomial MAC over GF(2¹²⁸) | **Conditional** |
| **Qrypt BLAST** | Key generation service | 2022– | Cloud QRNG samples | Seeds and samples over TLS | Computational | **Fails** in scenario A; conditional in B |
| **Quantum Xchange Phio TX** | Out-of-band key delivery | 2019– | PQC + symmetric | Separate network channel | Computational | **Fails** |
| **Arqit SKA** | Symmetric key agreement | 2021– | Vendor: "computationally secure" | Network | Computational | **Fails** |
| **Samsung Galaxy Quantum** | QRNG phone | 2020– | QRNG chip | — | Conventional | **Fails** (QRNG ≠ QKD) |
| **EMC2** (TU Darmstadt) | Multi-channel secret sharing | WPES '24 demo | n-of-n shares | Over existing channels | Not stated | **Conditional** (some channel must be unobservable) |
| **MCMix, Blinder** | MPC anonymity research | 2017, 2020 | — | — | — | **Conditional** (needs pad-protected links) |
| **Signal, iMessage PQ3, WhatsApp, Threema, Matrix, SimpleX, Session, Briar** | Mainstream messengers | Active | (EC)DH / ML-KEM | Network | Computational | **Fails** |
| **One-time tape and paper pads** (Rockex, SIGTOT, Mils Electronic, hotline) | Historical | 1940s–2010s | Physical | Courier | Procedural | **Survives** (confidentiality) |

---

## 4. Detailed assessments

### 4.1 Open-source OTP messengers and tools

We read the source code of every project in this section except the Perfectly Secret Toolkit (manual only) and otpkx. We focused on pad generation, transfer, encryption, authentication and pad bookkeeping, and didn't build or run anything.

#### 4.1.1 luar

**What it is:** an Android messenger (Flutter app, Rust core, MPL-2.0) by a single developer. The repository was created on 13 December 2026 and was at v0.1.2 with 13 commits when we read it [L1]. It hasn't been reviewed. Of everything we found, it is the closest match to the PNPC user journey.

**Pads (C1):** at the meeting, the phone that will show the QR codes collects up to about 4 KB of accelerometer readings while the user holds it still, and adds 32 bytes from Dart's `Random.secure()`. The Rust core's `mix_pad` then takes the full pad length from the OS random generator (`getrandom`) and XORs in a BLAKE3 output stream keyed by that sample [L1]. Both parts are stretched: the OS output from the kernel generator's seed, and the BLAKE3 stream from at most 256 bits of hash state. The pad therefore holds a few hundred bits of real uncertainty, which a P = NP attacker can solve for from a few known bytes (main doc §3.3). The settings screen says the pad is mixed from "the camera, the motion sensor, and the phone's random generator", but the code uses the camera only to read QR codes. **Fails C1.**

**Distribution (C2):** QR codes in person, fountain-coded (RaptorQ) so that missed frames don't matter. Pads range from 0.25 MB to 25 MB, and each size preset shows the meeting time and "about N short notes". The received pad is checked against a BLAKE3 hash. Top-ups append a new segment to the existing pad [L1]. ✓

**Encryption (C3):** XOR. The pad is split into blocks that alternate between the two people, so they never draw from the same bytes. State is saved before a message is sent. Each person's last block is kept for text, so photos can't use up the pad needed to arrange the next meeting [L1]. ✓

**Authentication (C4):** each message spends 32 fresh pad bytes on a one-time Poly1305 key over the header and ciphertext, a standard Wegman–Carter MAC. A message with a wrong tag is rejected without erasing pad [L1]. ✓

**No fallback (C5):** when a person's blocks are used up, the app tells them to meet again [L1]. ✓

**Other notes:**

- **Message sizes.** Plaintext is padded to power-of-two sizes from 32 bytes up, which hides exact length but not the size class.
- **Content.** Text, reactions, stickers and photos (up to 1.5 MB after compression); no voice.
- **Transport.** The developer's own Cloudflare Worker mailbox over TLS, with a proof-of-work check against spam. Under P = NP this exposes metadata, not content.
- **Storage and updates.** The local state file is encrypted with XChaCha20-Poly1305, and the app offers new APKs from the project's GitHub releases.

**Verdict: Fails**, on pad generation only. Everything else C1–C5 checks is right, so replacing the pad generator would fix it. §6 lists what a fork would need.

#### 4.1.2 ASH

**What it is:** a one-to-one messenger for iOS and Android with a shared Rust core and a stateless relay, Apache-2.0, with a draft whitepaper [AS1][AS2]. The last release was 0.2.2 (February 2026) and the last commit April 2026, with 14 open issues and pull requests. The website lists Android as planned, but the repository contains a Kotlin Android app. It hasn't been reviewed.

**Pads (C1):** the user draws on the screen to collect "entropy" before the pad is made [AS1].

- **Android:** the gesture bytes plus fresh `SecureRandom` bytes seed a new `SecureRandom`, which then generates the whole pad. That is a stretched seed.
- **iOS:** the pad is `SecRandomCopyBytes` output XORed with the gesture bytes, repeated cyclically across the pad. The repetition adds nothing beyond the short sample.

**Fails C1.**

**Distribution (C2):** QR codes in person, fountain-coded. An optional passphrase XORs each frame with a key derived from it, against someone filming the screens. Pads range from 32 KB to 1 MB, each size shown with a message estimate (50 to 2,000 messages). Both phones show check words derived from the pad [AS1]. ✓

**Encryption (C3):** XOR. The initiator uses the pad from the front and the responder from the back, so they never overlap, and used bytes are zeroed. 160 pad bytes are set aside to derive a conversation ID and relay tokens [AS1]. ✓

**Authentication (C4):** two independent GHASH-style polynomial hashes over GF(2¹²⁸) of header and ciphertext, each with a length block and each masked with fresh pad bytes. That gives a 32-byte tag from 64 pad bytes per message. Tags are compared in constant time [AS1]. This is the widest security margin of any MAC we found in an open-source messenger. ✓

**No fallback (C5):** sending stops with "Pad is exhausted" [AS1]. ✓ We found no way to add pad to an existing conversation.

**Other notes:**

- **Content.** Text and location only. Messages are padded to at least 32 bytes, not to a fixed size.
- **Transport.** A RAM-only relay written in Rust. iOS gets push notifications through APNs; Android uses server-sent events.
- **Burn.** Either person can "burn" a conversation, which tells the relay and the other phone to delete it.

**Verdict: Fails**, on pad generation only, like luar. Its pads are also small (at most 1 MB) and can't be topped up.

#### 4.1.3 entropy-ledger

**What it is:** a research prototype of a two-party OTP protocol in Python (command line and a local web demo), MIT, last updated December 2026 [EL1]. It comes with a detailed specification, a decision log, review findings and TLA+ models of its state machine.

**Design:**

- **Packets.** Every packet is exactly 1,072 bytes: a 32-byte header, 1,024 bytes of ciphertext and a 16-byte tag. Text only, up to 1,021 bytes per packet.
- **Pad use.** Each direction has its own numbered slots. A slot uses 2,112 pad bytes: 1,024 for encryption, 1,072 to seed a Toeplitz matrix, and 16 for the tag mask.
- **Authentication.** A masked Toeplitz hash over GF(2) of header and ciphertext (n = 8,448, t = 128), a textbook information-theoretic MAC.
- **Bookkeeping.** A crash-safe SQLite ledger. The receiver checks direction, epoch and slot range before looking up any key or writing anything.

**Pads (C1):** only a TEST profile works, and it fills pads from `os.urandom`. A RESEARCH profile for physical entropy is refused until its procedure has been reviewed [EL1]. **Fails C1 as shipped.**

**Distribution (C2):** provisioning produces two complementary package files; moving them is left to the user.

**Verdict: Fails as shipped**, deliberately: it is a reference, not a messenger. Its core would survive P = NP with real pads. It is the most carefully specified design we found, and a good model for PNPC's protocol and tests.

#### 4.1.4 Jericho Comms

**What it is:** a browser-based (Firefox/Chromium) group text chat with a self-hosted PHP/PostgreSQL relay server, GPL v3, published at joshua-m-david.github.io. Version 2.1.0 was released on 7 January 2026 [J1]. It is the most mature open-source OTP group messenger we found. The authors say it has not been independently reviewed [J3].

**Pads (C1):** generated from photos (sand, rocks; RAW preferred) or webcam frames. Jericho takes the least significant bit of each colour channel, XORs the three bits per pixel, XORs the streams from two images, and runs a basic Von Neumann extractor. Users can also import HRNG or `/dev/random` data. The design explicitly does not seed a PRNG with this entropy [J2]. **Caveat:** the Von Neumann extractor only removes bias from *independent* bits, and image LSBs are correlated. The project's own CAcert analysis flagged unconditioned LSBs as "potentially deterministic" [J2]. Pad quality depends on the input photos, not on a proven extractor.

**Distribution (C2):** in person only, via clipboard, file, USB, SD card or disc. The site states that pads "absolutely cannot be sent" over the internet [J2]. ✓

**Encryption (C3):** pure XOR. Each message uses a 1,536-bit pad: a 56-bit pad ID (sent with the message), 968 bits for message, length and timestamp, and 512 bits for the MAC mask. Messages are padded to 115 bytes with random bits from the browser's CSPRNG. Each user gets a separate send allocation of the group's pads, so senders never collide [J2]. ✓

**Authentication (C4):** the message MAC is

> tag = H(K ‖ C) ⊕ K_last512

Here K is the *whole* 1,536-bit pad, C is the pad ID plus ciphertext, H is Skein-512 or Keccak-512 (chosen by the pad's last byte), and K_last512 is the pad's last 512 bits, which are also part of K [J2]. The authors call it "a temporary solution" pending a Carter–Wegman MAC, and list Poly1305 with one-time keys as a future item [J2][J3].

**Our analysis (not independently reviewed):** this is a hash-based MAC, not an information-theoretic one.

- **With known or guessed plaintext**, the only unknown is the 512-bit mask X, which must satisfy tag = H(known ‖ X ‖ C) ⊕ X. That is a 512-bit search problem with typically one or a few solutions, and under P = NP it is solvable. With the pad recovered, the attacker can forge any message under that pad ID.
- **Without known plaintext**, forgery odds fall roughly to the attacker's chance of guessing the message. That chance is high for short chat messages.
- **Padding doesn't help much.** The random padding comes from the browser CSPRNG (or Jericho's Salsa20 fallback). It may add little entropy against an attacker who can observe other outputs of the same generator.

**Code check:** the client code matches the design document. Tags are compared with JavaScript's `===`, which isn't constant time.

**Other notes:**

- **Transport.** The transport layer (Skein-512 keystream and MAC under a group key, optional TLS) is computational, so under P = NP only metadata and server access are exposed, not message content.
- **Pad storage.** Pads were stored unencrypted in the browser database in v1.x; the docs are inconsistent about v2.
- **Deletion.** Pads are deleted from the database after sending or verifying, but no secure overwrite is described [J2].
- **Decoys.** Jericho sends decoy messages at random intervals to blur traffic analysis [J2].
- **Releases.** Releases are GPG-signed, which is a computational dependency for update integrity.

**Verdict: Confidentiality only.** It would become a strong candidate with a proper one-time MAC and a proven extractor.

#### 4.1.5 GhostLine (EnKryP)

**What it is:** a multi-participant OTP chat in Rust with a "cryptographically blind" relay server, described in a September 2025 whitepaper by a pseudonymous independent researcher [G1]. The code is on Radicle, with no licence file, so it can't legally be reused [G1]. We read both the whitepaper and the code: a client and a relay server in about 1,000 lines of Rust.

**Pads (C1/C2):** all participants share one pad file "distributed via secure out-of-band channel". The repository has no pad generator. The README asks for a true random source such as `/dev/urandom` or a hardware RNG [G1], but `/dev/urandom` is a pseudorandom generator.

**Encryption (C3):** XOR. Each message consumes 96 + |m| bytes of pad: two 32-byte hash keys a and b, a 32-byte tag mask r, and the message bytes [G1].

**Authentication (C4):** the claimed Wegman–Carter MAC is

> h(m) = ((a·encode(m) + b) mod p) mod 2²⁵⁶, with p = 2²⁵⁶ − 189 and encode(m) = 8-byte length ‖ m, read as one integer

The tag is h(m) ⊕ r [G1].

**This construction is broken.** The proof assumes that length-prefixing ensures two different messages are never congruent mod p. For any input of 33 bytes or more that's false: x and x ± p have the same length, are different, and are congruent mod p. So h(x) = h(x ± p) *for every key*, and the original tag authenticates the substituted input. We checked this numerically: every random input of 33 bytes or more had such a twin, and none of 32 bytes or fewer did.

The client code computes the MAC over the ciphertext, so an attacker doesn't even need to know the message. They replace a ciphertext c of 33 bytes or more with c ± p and keep the tag. The receiver accepts it, and the plaintext changes by the known difference c ⊕ (c ± p). That needs only arithmetic, not P = NP. The appendix proof also contains an invalid algebraic step that treats XOR as if it distributed over modular multiplication [G1]. The standard fix is polynomial evaluation with one coefficient per block (as in GHASH or Poly1305) under fresh one-time keys.

**Concurrency:** the whole group draws from one pad at one shared offset. The whitepaper handles desynchronization and exhaustion, but doesn't address two participants sending at the same time, which would make both encrypt under the same pad bytes [G1]. The client code confirms it: sending and receiving advance the same offset.

**Worth reusing:** crash-safe state updates (write to a temp file, fsync, atomic rename), and refusing to send when pad is insufficient [G1].

**Verdict: Confidentiality only**, assuming good pads and no concurrent sends. Authentication is broken regardless of P = NP.

#### 4.1.6 Parappnoid

An Android app (GPL-3.0, archived September 2020) that OTP-encrypts text and sends it through WhatsApp, SMS or other messengers [P1].

- **Pads:** either a user-supplied file from an external TRNG, or Java `SecureRandom`. The README itself notes that unconditional security isn't guaranteed with the latter [P1].
- **Exchange:** sequences of QR codes, with Bluetooth used only for acknowledgements [P2].
- **Encryption:** ciphertext = plaintext ⊕ Kp. Send and receive pads are kept in separate tables, so the two people never share pad bytes.
- **Authentication:** tag = SHA-256(Km ‖ pad ID ‖ ciphertext), with a 32-byte one-time Km and **no mask** [P1]. Under P = NP, one (ciphertext, tag) pair typically determines the 256-bit Km, so an attacker can recover it and forge a modified ciphertext. The README already lists brute-forcing Km as a known weakness.
- **Storage:** pads are stored in SQLCipher (AES-256) [P1].
- **Platform:** it targets Android 6 (API 23) and would need porting to current Android.

**Verdict:** **Confidentiality only** with TRNG pads; **Fails** with SecureRandom pads.

#### 4.1.7 Yubisec

A 2015 hackathon project for one-time-pad SMS between two Android phones [Y1].

- **Pads:** generated by XORing two YubiKey NEO hardware-RNG outputs with a local random source. XORing in at least one true source is sound.
- **Exchange:** the pad is stored on both YubiKeys by an admin tool. The phone reads each message key from the YubiKey over NFC, so the key crosses a short radio link every time.
- **Messages:** 119 bytes, Base64-encoded to fit one SMS.
- **Reuse:** "makes sure keys are not reused".
- **Authentication:** none in the code.
- **Licence:** none.

**Verdict: Confidentiality only** (prototype).

#### 4.1.8 Perfectly Secret Messaging Toolkit

A web-based OTP tool for an air-gapped Android phone; only a user manual is published [PS1].

- **Pads:** least significant bits of two user-chosen photos, with no stated extractor. The manual warns that quality depends on the images.
- **Exchange:** QR codes (100 characters each) or SD card.
- **Encryption:** XOR, with no MAC.
- **Reuse:** the user overwrites `pad.txt` with the trimmed remainder after each use.

**Verdict: Confidentiality only**, with uncertain entropy and fully manual pad hygiene.

#### 4.1.9 Smaller projects

- **veil** (MIT, May 2026). An Android app built with Capacitor. Pads come from `crypto.getRandomValues` and move by QR codes; messages are copied to the clipboard and sent by any messenger. There is no MAC, and both directions share one offset, so if both people write at once they encrypt with the same pad bytes [V1]. **Fails.**
- **vernam** (GPL-3.0, March 2026). An Ionic app with its own relay backend. Pads come from `crypto.getRandomValues` through the author's otp-crypto library, are exchanged by QR codes, and are split between the two people. "Authentication" is the word "VERNAM" added to the start of the text before encryption; an attacker can leave it intact and flip bits in the rest [VN1]. **Fails.**
- **qgap** (AGPL-3.0, August 2026). A German-language Flutter chat app with RSA, AES and one-time-pad modes over Firebase. Its key-file script uses .NET's random generator, the OTP mode has no MAC, and the key index wraps around (`key[(used + i) % key.length]`), so the pad is reused once it runs out [QG1]. **Fails.**
- **ashleaf** (AGPL-3.0, v0.0.1, December 2026). A GrapheneOS-only messenger whose chats run over Tor in post-quantum libsignal sessions. Its one-time pads are only for messages encrypted by hand on paper [AL1]. **Fails** for chat.
- **Crypto-App** (no licence, 2017). A Xamarin Android app that builds pads from raw accelerometer and gyroscope readings, with no extractor, and sends them by Android Beam over NFC, a feature Android has since removed [CA1]. **Fails.**
- **otpchat** (MIT, 2018). A C chat program with per-user keys from `/dev/urandom`, moved by USB drive, and no MAC [OC1]. **Fails.**
- **Qt otp-messenger** (MIT, April 2025). A Qt 6 hobby app. Its pad comes from a seeded `QRandomGenerator`, which is a Mersenne Twister: a non-cryptographic generator whose state can be recovered from its output even without P = NP. It sets pad aside for authentication but never uses it; the message check only validates format and timestamps [QT1]. **Fails.**
- **IV-chat** (MIT, 2017). A Python chat over IPFS that XORs text with a shared file named `TEST_RANDOM_DO_NOT_USE_IN_REAL_CONVERSATION.txt`, with no MAC [IV1]. A toy.
- **One Time Chat** (MIT 6.858, 2015, MIT licence). A Python client, server and pad device. Pads are read from the kernel's `/dev/random` while rng-tools feeds a TrueRNG into the kernel pool, or from `/dev/urandom` as an option; either way the pad is kernel generator output, not raw hardware bits. Messages carry an HMAC-SHA256 tag keyed with pad bytes, a hash-based MAC. The README warns the project is "homebaked crypto" and "should NOT be treated as secure" [O1]. **Fails.**
- **otpkx** (Bosk, Kjellqvist, Buchegger, *Secure IT Systems*, LNCS 9417, 2015). NFC-based pad exchange for perfectly secret and deniable messaging, with an Android app as a submodule [K1]. The paper wasn't accessible to us, so it isn't assessed.
- **Cipherstream.** A "cross-platform one-time-pad messenger" generating pad from timing jitter, described as experimental and unaudited with no usable app [C1]. The repository now returns 404.

### 4.2 Closed-source "one-time pad" apps

#### 4.2.1 Zendo (2015)

A free iOS/Android chat app marketed as "the first consumer implementation of one-time pads" [Z1].

- **Pad transfer:** after scanning each other's QR code in person, the phones exchange about 0.5 MB of pad over Multipeer or Wi-Fi Direct, **encrypted with an AES-256 key carried in the QR code** [Z1]. Anyone who recorded that radio traffic could recover the pads under P = NP.
- **Pad generation:** Princeton's CITP blog inferred that pads came from Java `SecureRandom`, a PRNG [Z2].
- **Fallback:** messages fall back to AES when pads run out [Z1].
- **Other:** photos use AES with an HMAC [Z1], and the source is closed.

Bonneau's critique concluded that such apps still rest on symmetric primitives [Z2]. We found no current store presence.

**Verdict: Fails.**

#### 4.2.2 OneCryption

An iOS app for "private files, offline keys", version 2.x in 2025. It claims "quantum-proof security" [N1].

- **Pads:** its site says keys come from "the iPhone's cryptographically secure random generator" [N2]. Under P = NP that is a stream cipher, not a one-time pad.
- **Transfer:** "nearby" transfer, but the mechanism isn't specified, and the second-device procedure is "not yet specified for this preview" [N2].
- **Other:** no message transport; authentication not stated.

**Verdict: Fails** (CSPRNG pads).

#### 4.2.3 BeProg

An iOS messenger describing "a proprietary method based on symmetric 'one-time pad' end-to-end encryption". Users connect by sharing a code word [B1]. No design is published. A pad either derives from a short code word or arrives over the network, and both fail under P = NP.

**Verdict: Fails** (inferred).

#### 4.2.4 Pi Pico LoRa messenger (Bertrand Selva, 2025)

A 433 MHz LoRa handheld covered by Hackaday as a one-time-pad device, with "a key the same length as the message", time-slotted keys from GPS time, and key copies on SD cards [S1]. In the comments, the author says keys are currently derived "in a deterministic way from an initial entropy source", describes AES-CBC with keys rotated every two minutes, and calls a truncated HMAC optional [S1].

**Verdict: Fails** (stretched keys, AES).

### 4.3 QKD-keyed messaging, calling and data transfer

A common misconception: QKD makes the *key exchange* information-theoretic, but almost every deployment uses the key to drive a conventional cipher, because QKD key rates are far below data rates. Only systems that use QKD output as a one-time pad survive P = NP.

#### 4.3.1 NICT Tokyo QKD Network: OTP video and the Mitsubishi OTP smartphone

The Tokyo QKD Network (NICT with NEC, Mitsubishi Electric, NTT and others) has run since October 2010 [Q1].

- **OTP video:** key rates of about 100 kbit/s allowed real-time OTP-encrypted video over 45 km [Q1].
- **OTP smartphone:** keys are downloaded from the QKD devices onto the phone. Used keys are removed from memory, and a 2 GB SD card supports 10 days of continuous OTP-encrypted voice (about 18.5 kbit/s) [Q2]. Mitsubishi published a 2012 report titled "Highly Reliable Quantum Key Distribution System and its Application to One-time Pad Smartphone" [Q3].
- **Authentication:** not documented in what we could read.

This is the clearest precedent for "QKD node as pad filling station".

**Verdict: Confidentiality survives; authentication undocumented** (demonstration, not a product).

#### 4.3.2 Toshiba / Tohoku University genome transfer

Toshiba, ToMMo and Tohoku University Hospital sent whole-genome data with one-time-pad encryption over QKD on a 7 km dedicated fiber [Q4]. From January to July 2020 they transferred 96 exome specimens (about 3.1 TB) and ran a simulated online conference (10 participants, 1.4 GB). Throughput was limited by the roughly 10 Mbit/s QKD key rate [Q4][Q5]. Authentication was not documented. It's not a messenger, but it is the largest real OTP-over-QKD deployment we found.

**Verdict: Confidentiality survives; authentication undocumented.**

#### 4.3.3 Micius Beijing–Vienna video call (2017)

A satellite-QKD key was shared between Xinglong (China) and Graz (Austria) [Q6]. The video itself was encrypted conventionally: reports describe AES with the key refreshed every second by 128-bit seeds, or a standard VPN protocol [Q6][Q7]. The QKD part survives P = NP; the call doesn't.

**Verdict: Fails.**

#### 4.3.4 China Telecom Quantum Secure Call and Quantum Secret (量子密信)

- **Quantum Secure Call** (pilot 2021, commercial 2022) uses a SIM card preloaded with quantum keys at a store, a customised phone, and "national cryptographic algorithms". Per call, the network generates a new session key [Q8][Q9]. Session keys come from the network rather than end to end, and the voice is encrypted with SM-series ciphers.
- **2025 hybrid system:** in May 2025 China Telecom Quantum Group announced a system combining QKD with PQC, a Beijing–Hefei call over more than 1,000 km, and the "Quantum Secret" messaging platform [Q10]. Chinese reports describe Quantum Secret as combining quantum keys with commercial cipher algorithms and claim over 5.2 million users [Q11]; we could not confirm the user figure.

**Verdict: Fails** (computational ciphers, network-held keys).

#### 4.3.5 ViPNet QSS Phone (InfoTeCS / Moscow State University)

A stationary phone pair introduced in 2019 at about 30 million roubles [Q12]. It uses QKD to distribute keys for "strong symmetric encryption" of traffic, and was reportedly tested at Russian Railways and Gazprom in 2022 [Q13]. Russian Railways is building a long-haul quantum network, reportedly 7,858 km by the end of 2025 [Q14].

**Verdict: Fails** (symmetric cipher).

#### 4.3.6 Handheld QKD and "quantum ATMs" (research)

Researchers have built handheld BB84 transmitters that top up a phone's secret key store at a terminal co-located with a quantum network node. An EPJ Quantum Technology paper calls these "Quantum ATMs" [Q15]. Demonstrated rates:

- 4–15 kbit/s over 0.5 m with untrained users (2022) [Q16];
- over 30 kbit/s with motion compensation (2016) [Q17];
- the "top up a store of secrets for one-time-pad and authentication" idea dates from 2006 [Q18].

These are prototypes, but they are exactly the pad-delivery mechanism a post-NP mobile messenger needs.

### 4.4 Key-establishment platforms

#### 4.4.1 DSKE: Distributed Symmetric Key Establishment (Quantum Bridge Technologies)

**Design** [D1][D2]:

- **Pre-shared random data.** Each "security hub" physically ships random data to its clients on a module, possibly terabytes per delivery, or provides it via QKD.
- **Key establishment.** To give Bob a key, Alice splits it with Shamir secret sharing (over GF(2⁸)) into n shares. Each share goes to a different hub under one-time-pad encryption, and each hub re-encrypts its share for Bob with its own pad data.
- **Security.** Confidentiality holds if fewer than k hubs are compromised.
- **Authentication.** Messages carry information-theoretic tags: a polynomial MAC over GF(2¹²⁸), at a cost of 384 bits.
- **Performance.** An AWS prototype ran a DSKE-based VPN at more than 50 Mbit/s with under 70 ms latency.

**Where it stops being post-NP:**

- **How keys are used.** The draft describes the agreed key as typically seeding "symmetric encryption algorithms or authentication schemes", and lists integrations in IPsec (RFC 8784), TLS-PSK and WireGuard (ChaCha20) [D1][D2]. Under P = NP only the pure OTP mode survives; the demo VPN did use a Vernam cipher [D2].
- **Pad generation.** The draft allows PRNGs seeded from hardware RNGs as pad sources [D1].
- **Client bootstrap.** One listed option delivers about 1 kB by QR code and uses it to AES-encrypt a larger pad transfer over the internet [D1]. Under P = NP that transfer is exposed.

**Status:** an individual IETF Internet-Draft (draft-mwag-dske-02, March 2025, now expired) and arXiv papers by the developers. We found no independent review and no messaging product.

**Verdict: Conditional.** It survives P = NP in OTP mode with true-random pads delivered physically, as long as fewer than k hubs collude. It fails in its common AES/WireGuard integrations.

#### 4.4.2 Qrypt BLAST

**Design:** both endpoints sample random data from Qrypt's cloud quantum random number servers, using seeds and parameters that one client sends to the other. Each then extracts the same key locally. Server caches are "shredded" after a time limit [R1]. Qrypt's own docs say this gives "everlasting security", provided the seed exchange "is not broken within a time T" (e.g. an hour) and enough of the server links (which use TLS) stay unbroken [R2]. Qrypt states that security against an unbounded adversary requires physical transfer of key material [R2].

**Under P = NP:**

- **Scenario A (fast algorithm):** the attacker breaks the TLS-protected seed exchange in real time, before the caches are shredded, and the scheme fails. It also relies on trusting Qrypt's servers.
- **Scenario B (slow algorithm):** it could survive if breaking TLS takes longer than T.

**Verdict: Fails** in scenario A; **conditional** in scenario B.

#### 4.4.3 Quantum Xchange Phio TX

An out-of-band key-delivery overlay for VPNs and TLS. It sends a second symmetric key over a separate channel protected by PQC (ML-KEM, Classic McEliece, HQC) [X1].

**Verdict: Fails** (all channels are computational).

#### 4.4.4 Arqit SKA

A symmetric key agreement platform. Arqit itself describes its keys as computationally secure rather than unbreakable. Critics have questioned the company's claims, and its security review was commissioned by Arqit [A1].

**Verdict: Fails.**

#### 4.4.5 QRNG phones (Samsung Galaxy Quantum series)

An ID Quantique QRNG chip supplies randomness to Samsung Knox for logins, payments and app authentication on SK Telecom's network [M1]. Good randomness is necessary, but these keys still feed conventional cryptography. A QRNG is not QKD and not a one-time pad.

**Verdict: Fails.**

### 4.5 Multi-channel and anonymity research

#### 4.5.1 EMC2: Encrypted MultiChannel Communication

A WPES '24 short paper from TU Darmstadt with a BSD-3 web demo [E1][E2]. EMC2 splits each message into n-of-n secret shares (equivalent to one-time pads) and sends each share over an independent channel. It needs no setup and has no single point of trust [E1]. A party who misses even one share learns nothing.

**Under P = NP:** the shares travel inside channels protected by computational encryption (e-mail, messengers). Anyone who can capture *all* channels' traffic, such as a network observer on a common path, can decrypt every channel and recombine the shares. EMC2 survives only if at least one channel is unobservable to the adversary. Authentication of shares was not stated.

**Verdict: Conditional.**

#### 4.5.2 MPC-based anonymity: MCMix and Blinder

- **MCMix** (USENIX Security 2017) implements anonymous dialing and conversation on the Sharemind MPC platform. Its theoretical design can reach information-theoretic security with an honest majority, but the implementation was semi-honest with three servers [M2].
- **Blinder** (2020) provides anonymous committed broadcast over honest-majority MPC based on Shamir secret sharing [M3].

These address metadata privacy, which OTP alone doesn't (main doc §8.7). To be post-NP, client–server links would also need pad protection.

**Verdict: Conditional** (research).

### 4.6 Mainstream secure messengers (baseline)

Signal (PQXDH), iMessage (PQ3), WhatsApp, Threema, Matrix/Element, SimpleX, Session, Briar and Wire all combine (EC)DH and/or ML-KEM key agreement with AES or ChaCha20. Under P = NP all of them fail, including their post-quantum variants (main doc §4.2, FAQ in §10).

### 4.7 Historical and manual systems (baseline)

- **One-time tape machines:**
  - Rockex, used by the Allies from 1943 for the most highly classified traffic [H1];
  - the US SIGTOT, for which NSA produced about 1.66 million tape rolls in 1955 [H2];
  - Mils Electronic's teleprinter OTT machines (1972–1992). The company's website has been defunct since 2018, and leaked documents suggest Western intelligence influence over it [H3].
- **Paper pads** (agent pads, numbers stations).
- **The Washington–Moscow hotline's one-time tape** (main doc §6.1).

All of these used physically couriered pads and survive P = NP for confidentiality. Message integrity relied on procedures rather than information-theoretic MACs. Their limits were logistics, which is why militaries moved to key-generator machines [H3].

---

## 5. Recurring failure patterns

| Pattern | Examples | Why it fails under P = NP |
|---|---|---|
| **"OTP" from a pseudorandom generator** | luar and ASH (even with sensor or touch data mixed in), veil, vernam, qgap, otpchat, One Time Chat, Qt otp-messenger; Zendo, OneCryption, Selva LoRa, BeProg; Parappnoid's SecureRandom mode | A stretched pad is a stream cipher; the seed is an NP search away |
| **Pad shipped under computational encryption** | Zendo (AES over Wi-Fi Direct); DSKE's QR-plus-AES bootstrap option | Recorded transfers are decrypted later, exposing every pad |
| **Pad sent over radio in the clear** | Crypto-App (Android Beam), Yubisec (key read over NFC per message) | A nearby receiver can record the pad; no P = NP needed |
| **Computational MAC on IT encryption** | Parappnoid (SHA-256), Jericho (Skein/Keccak), One Time Chat and Zendo (HMAC) | Hash preimages let the attacker recover MAC keys and forge |
| **Flawed "information-theoretic" MAC** | GhostLine | Hash isn't universal; forgeable without any computation |
| **No real MAC** | veil, qgap, otpchat, IV-chat, Perfectly Secret Toolkit; vernam's fixed prefix | XOR ciphertext can be altered bit by bit, even without P = NP |
| **Silent fallback to AES** | Zendo | Security drops without the user noticing |
| **QKD/QRNG keys used to drive AES, SM4 or GOST** | Micius call, China Telecom, ViPNet QSS, Galaxy Quantum, most DSKE integrations | The cipher, not the key exchange, is what P = NP breaks |
| **Pad reuse** | GhostLine and veil (one shared offset), qgap (key wraps around) | Simultaneous senders, or a pad that runs out, reuse pad bytes |
| **Weak entropy extraction** | Jericho, Perfectly Secret Toolkit (image LSBs) | Not a computational break, but the pad may carry less entropy than assumed |
| **Hidden computational dependencies** | Signed releases (Jericho), app-store or in-app updates (all mobile apps, including luar's GitHub update offers), TLS transport, password-encrypted pad storage | Forged updates or decrypted pad stores compromise endpoints |
| **Unverifiable claims** | BeProg, OneCryption, Zendo | "Unbreakable" or "quantum-proof" without a design to check |

---

## 6. Build or fork?

The PNPC user journey turns the criteria above into a checklist ([user-journey.md](user-journey.md) §8): five musts (J1–J5), and thirteen shoulds and coulds. No project meets all five musts. luar and ASH fail only one, J1, the pad generator:

| # | Requirement | Priority | luar | ASH |
|---|---|---|---|---|
| J1 | Pad from physical entropy, never stretched | Must | **No**: OS generator XOR a stretched accelerometer sample | **No**: OS generator seeded or XORed with gesture data |
| J2 | Pad moves only by cable or QR code at a meeting | Must | Yes: QR | Yes: QR |
| J3 | One-time pad plus information-theoretic MAC; failures dropped | Must | Yes: one-time Poly1305 | Yes: two GF(2¹²⁸) tags |
| J4 | No pad reuse | Must | Yes: alternating blocks, state saved before sending | Yes: opposite ends of the pad |
| J5 | No computational fallback | Must | Yes | Yes |
| J6 | No account | Should | Yes | Yes |
| J7 | Copy check at pairing | Should | Yes: pad hash | Yes: check words |
| J8 | Pad gauge, cost preview, reminders | Should | Mostly: gauge and cost preview | Partly: pad remaining |
| J9 | Top-ups append | Should | Yes | No |
| J10 | Freeze a lost phone's pad | Should | No | Partly: "burn" deletes the conversation |
| J11 | Pad size per meeting, with how long it lasts | Should | Yes: 0.25–25 MB | Yes: 32 KB–1 MB |
| J12 | Android, with voice notes and calls | Should | Partly: text and photos | Partly: text and location |
| J13 | Fixed-size messages | Should | Partly: power-of-two sizes | No: 32-byte minimum only |
| J14 | Both people contribute entropy | Could | No | No |
| J15 | Any carrier | Could | No: own mailbox | No: own relay |
| J16 | Reserve pad for the next meeting | Could | Yes: last block kept for text | No |
| J17 | Groups | Could | No | No |
| J18 | Introductions | Could | No | No |

**luar is the better base.** Both have the same gap in the musts, but luar is closer on the rest: pads up to 25 MB instead of 1 MB, top-ups, a reserve for arranging the next meeting, photos, and Android as its only platform. ASH's MAC has a wider security margin, but luar's is also information-theoretic. ASH has had no commits since April 2026.

**What a luar fork would need:**

1. **A new pad generator (J1, J14).** Raw camera-sensor noise through health tests and an information-theoretic extractor (main doc §8.3), on both phones, combined by XOR. This is new code, not a patch: luar uses the camera only to read QR codes. Because MAC keys come from the same pad, this one change fixes both secrecy and authentication.
2. **USB cable transfer** (user journey §5.3). QR transfer stops at 25 MB; the journey's 8 GB and 32 GB presets need a cable.
3. **Pad storage that scales to gigabytes.** luar generates the whole pad in memory, reads all of `pad.bin` into memory when a chat opens, and rewrites a JSON state file with one entry per 128 KB block on every send. That works at 25 MB, but a 32 GB pad wouldn't fit in a phone's memory and would mean over 250,000 block entries. Pad access, generation and state need a redesign around reading from disk.
4. **Voice notes and calls (J12).** Calls also need a real-time relay; luar's mailbox only stores and forwards.
5. **A Freeze button (J10) and fixed message sizes (J13).**
6. **Carrier choice (J15)**, or at least the option to run one's own mailbox.
7. **Update handling** (user journey §5.8). luar offers new APKs from GitHub; the journey wants users to be able to stop updates when Day X looks close.

**Risks:** luar is two days old, has one developer and 13 commits, and hasn't been reviewed. A fork would inherit code nobody has audited. Its MPL-2.0 licence allows a fork, but modified files stay under MPL. Offering the new pad generator upstream is an alternative.

**Building from scratch** would mean redoing what luar already has: QR transfer, pad bookkeeping, the MAC and the chat interface. That is the smaller, well-understood part: luar is about 2,900 lines of Rust and 2,300 lines of Dart. The hard parts (camera entropy, the USB link, gigabyte storage and calls) are new work either way. Either way, entropy-ledger's specification is the best reference for the protocol core and its tests (§4.1.3).

**For the project decision:** no existing project keeps messages safe after P = NP, so PNPC fills a real gap. But the gap is narrow. The newest projects get the MAC and bookkeeping right, and fail on the one component the PNPC journey treats most carefully: the pad generator.

---

## 7. What PNPC should take from this

**Get right what most get wrong:**

1. **Authentication.** Use a standard polynomial MAC (GHASH-style over GF(2¹²⁸) or Poly1305-style over GF(2¹³⁰ − 5)) with pad-derived keys and a fresh pad mask per message (main doc §6.2), and test it against substitution attacks. DSKE's 384-bit GF(2¹²⁸) construction, ASH's double GF(2¹²⁸) tag and luar's one-time Poly1305 are reasonable references.
2. **Pad generation.** Use raw physical entropy with an information-theoretic extractor and health tests (main doc §8.3). Never use an OS CSPRNG for pad bits, and never stretch, not even after mixing in sensor or touch data (luar, ASH).
3. **No fallbacks.** When pad runs out, the channel stops (main doc §9.3).
4. **Group concurrency.** Give each sender a separate pad allocation, as Jericho does, instead of one shared offset.

**Reuse proven ideas:**

- **luar:** fountain-coded QR transfer, pad blocks alternating between the two people, a reserve kept for text, and append-only top-ups.
- **ASH:** the two people using the pad from opposite ends.
- **entropy-ledger:** fixed-size packets, a Toeplitz MAC, a crash-safe ledger, formal models and independent test vectors.
- **Jericho:** in-person pad exchange via removable media, per-sender allocations, decoy traffic for timing analysis.
- **GhostLine:** crash-safe state updates (temp file, fsync, atomic rename) and strict exhaustion checks.
- **NICT/Mitsubishi:** download pad from a QKD node onto removable storage. 2 GB covered 10 days of continuous voice.
- **Handheld QKD "quantum ATMs":** a future way to top up phones without couriers.
- **DSKE / EMC2:** split keys or messages across several independent hubs or channels to introduce parties who never met (main doc §8.2), with the caveat that all hops need pad protection.

**Avoid hidden dependencies:** plan how PNPC itself gets updated without trusting digital signatures (main doc §8.5), and don't rely on password-encrypted pad storage (main doc §8.4).

**Positioning:** no existing tool combines true-random pads, physical/QKD distribution, an information-theoretic MAC, per-sender pad allocation and no fallback. luar and ASH have everything but the first (§6).

---

## 8. Method and limitations

**Method:**

- **Search:** web searches in English, Chinese and Russian; app stores and F-Droid; GitHub and Radicle; IACR ePrint, arXiv and IETF; vendor documentation; news on QKD deployments in China, Russia, Japan, South Korea and Europe.
- **Reading:** primary pages for each candidate, read directly where possible.
- **Code:** for open-source projects, shallow clones of each repository, read without building or running anything.
- **Testing:** we checked the GhostLine collision numerically, including the input length at which it starts.

**Limitations:**

- **"Exhaustive" means everything we could find publicly.** Government and military systems (modern OTP equipment, classified QKD networks) are mostly not public.
- **Code reading was targeted.** For open-source projects we read the code for pad generation, transfer, encryption, authentication and bookkeeping, not every file. For closed-source and QKD systems we read only designs and documentation, which may differ from the implementations.
- **Several sources were unreadable or behind access controls:** the EMC2 and 2019/790 ePrint pages, the otpkx paper, the MIT course-project PDFs, one Android app listing, and parts of vendor docs. Those items are marked "not stated", "not verified" or "not assessed".
- **Vendor claims are uncorroborated.** China Telecom, Qrypt, Arqit and Quantum Xchange claims come mostly from vendor or state-linked press; we found no independent technical analysis.
- **Our analyses are unreviewed.** The Jericho, GhostLine, luar and ASH analyses are ours and should be checked by a cryptographer before being cited externally.
- **Found but not assessed:** an "OTP Messenger" for radios compatible with Open TAK's OTP mode [U1] and a 2026 self-published "AriaLabs" messenger line on Zenodo [U2]. Neither had a verifiable design. DigitalValut Logos turned out not to use one-time pads [U3], and lokkat is an empty repository [U4].

---

## 9. Sources

**Open-source OTP tools**

- [L1] luar. <https://github.com/Nergan/luar>
- [AS1] ASH repository. <https://github.com/monadial/ash>
- [AS2] ASH website and whitepaper. <https://ash-97w.pages.dev/>
- [EL1] entropy-ledger. <https://github.com/spskelly/entropy-ledger>
- [J1] Jericho Comms home page and news. <https://joshua-m-david.github.io/jerichoencryption/index.html>
- [J2] Jericho Comms technical design (v2.1.0). <https://joshua-m-david.github.io/jerichoencryption/information.html>
- [J3] Jericho Comms FAQ and repository. <https://joshua-m-david.github.io/jerichoencryption/faq.html>, <https://github.com/joshua-m-david/jerichoencryption>
- [G1] "GhostLine: A Multi-Participant One-Time Pad Chat System with Information-Theoretic Authentication," EnKryP whitepaper, 4 September 2025. <https://enkryp.duckdns.org/view/whitepaper>; code: <https://app.radicle.xyz/nodes/ash.radicle.garden/rad:z9NtUTymSdxnuTcnzaM5qi7cuHPN>
- [P1] Parappnoid. <https://github.com/prgpascal/parappnoid>
- [P2] android-qr-data-transfer. <https://github.com/prgpascal/android-qr-data-transfer>
- [Y1] Yubisec. <https://github.com/cayennegraphics/Yubisec>
- [PS1] Perfectly Secret Messaging Toolkit manual. <https://perfectlysecret.github.io/PerfectlySecret_Toolkit/click_on_index/manual.html>
- [O1] One Time Chat. <https://github.com/mlsteele/one-time-chat>
- [K1] D. Bosk, M. Kjellqvist, S. Buchegger, "Towards Perfectly Secure and Deniable Communication Using an NFC-Based Key-Exchange Scheme," *Secure IT Systems*, LNCS 9417, 2015. <https://github.com/dbosk/otpkx>
- [C1] Cipherstream (repository since removed). <https://github.com/Mhsbrian/cipherstream>
- [V1] veil. <https://github.com/23f2001849/veil>
- [VN1] vernam. <https://github.com/dag0310/vernam>; backend: <https://github.com/dag0310/vernam-backend>; otp-crypto: <https://github.com/dag0310/otp-crypto>
- [QG1] qgap. <https://github.com/rtgl/qgap>
- [AL1] ashleaf. <https://github.com/Finland93/ashleaf>
- [CA1] Crypto-App. <https://github.com/ChiefOfGxBxL/Crypto-App>
- [OC1] otpchat. <https://github.com/juliusikkala/otpchat>
- [QT1] otp-messenger (Qt). <https://github.com/MatejGomboc-Claude-MCP/otp-messenger>
- [IV1] IV-chat. <https://github.com/dobrosketchkun/IV-chat>

**Closed-source "OTP" apps**

- [Z1] N. Lomas, TechCrunch article on Zendo, 24 March 2015. <https://techcrunch.com/2015/03/24/one-time-pads-ride-again/>; also <https://hacker10.com/mobile-phone/zendo-a-one-time-pad-encryption-messaging-app/>
- [Z2] J. Bonneau, "Be wary of one-time pads and other crypto unicorns," Princeton CITP blog, 25 March 2015. <https://blog.citp.princeton.edu/2015/03/25/be-wary-of-one-time-pads-and-other-crypto-unicorns/>
- [N1] OneCryption, App Store listing. <https://apps.apple.com/dk/app/onecryption/id1399893476>
- [N2] OneCryption website. <https://onecryption.com/>, <https://onecryption.com/onetimepad>, <https://onecryption.com/second-device>
- [B1] BeProg, App Store listing. <https://apps.apple.com/us/app/beprog/id1494214062>
- [S1] "As the world burns, at least you'll have secure messaging," Hackaday, 20 May 2025, including author comments. <https://hackaday.com/2025/05/20/as-the-world-burns-at-least-youll-have-secure-messaging>

**QKD-keyed systems**

- [Q1] NICT, Tokyo QKD Network launch (2010). <https://www.nict.go.jp/en/quantum/topics/20101014-1.html>
- [Q2] M. Sasaki et al., "Field test of quantum key distribution in the Tokyo QKD Network," 2011. <https://arxiv.org/pdf/1103.3566>
- [Q3] Mitsubishi Electric Technical Report, "Highly Reliable Quantum Key Distribution System and its Application to One-time Pad Smartphone," 2012. <https://www.giho.mitsubishielectric.co.jp/giho/pdf/2012/1207105.pdf>
- [Q4] Toshiba, genome data transmission with quantum cryptography. <https://www.toshiba.eu/quantum/news/world-first-demonstration-of-real-time-transmission-of-whole-genome-sequence-data-using-quantum-cryptography/>
- [Q5] Tohoku Medical Megabank Organization press release, August 2020. <https://www.megabank.tohoku.ac.jp/english/wp/wp-content/uploads/2020/08/200812_pressrelease.pdf>
- [Q6] Austrian Academy of Sciences, first intercontinental quantum video call (2017). <https://www.oeaw.ac.at/en/news/austrian-and-chinese-academies-of-sciences-successfully-conducted-first-inter-continental-quantum-video-call>
- [Q7] IEEE Spectrum, "China successfully demonstrates quantum encryption by hosting a video call." <https://spectrum.ieee.org/tech-talk/telecom/security/china-successfully-demonstrates-quantum-encryption-by-hosting-a-video-call>
- [Q8] SCMP, "China Telecom launches quantum encrypted phone calls on smartphones in a new pilot programme," January 2021. <https://www.scmp.com/tech/innovation/article/3116659/china-telecom-launches-quantum-encrypted-phone-calls-smartphones>
- [Q9] Sina Finance, 量子高清密话 (2022). <https://finance.sina.com.cn/wm/2022-05-18/doc-imcwipik0593717.shtml>; Zhihu analysis: <https://zhuanlan.zhihu.com/p/345462841>
- [Q10] The Quantum Insider, "China Telecom Launches Hybrid Quantum-Safe Encryption System, Completes 1,000-Kilometer Secure Call," 20 May 2025. <https://thequantuminsider.com/2025/05/20/china-telecom-launches-hybrid-quantum-safe-encryption-system-completes-1000-kilometer-secure-call/>
- [Q11] The Paper, 中电信量子集团 quantum cryptography solutions. <https://m.thepaper.cn/newsDetail_forward_28896854>; C114: <https://m.c114.com.cn/w6684-1308603.html>
- [Q12] Meduza, "Russian developers present 30 million ruble telephone with quantum encryption technology," 29 May 2019. <https://meduza.io/en/news/2019/05/29/russian-developers-present-30-million-ruble-telephone-with-quantum-encryption-technology>
- [Q13] IEEE ComSoc Techblog, "Quantum Telephony Network deployed at Moscow State University using ViPNet QSS." <https://techblog.comsoc.org/2021/01/12/quantum-telephony-network-deployed-at-moscow-state-university-using-vipnet-qss/>; MSU project page: <https://quantum.msu.ru/en/technologies/projects/vipnet-qss-phone>; TAdviser: <https://tadviser.com/a/e.php?id=392098>
- [Q14] Russian Railways quantum network reports. <https://www.agenzianova.com/en/news/Russian-Railways-completes-quantum-communications-network-in-European-part-of-country/>, <https://www1.ru/en/news/2026/10/07/440807-kvantovaia-set-rzd-rastianulas-na-7858-kilometrov.html>
- [Q15] "Quantum ATMs" handheld QKD proposal, *EPJ Quantum Technology*, 2021. <https://link.springer.com/article/10.1140/epjqt/s40507-021-00101-2>
- [Q16] "Quantum Key Distribution with a Hand-held Sender Unit," 2022. <https://arxiv.org/abs/2207.12424>
- [Q17] Handheld free-space QKD with motion compensation, 2016. <https://arxiv.org/pdf/1608.07465>
- [Q18] "Low Cost and Compact Quantum Cryptography," 2006. <https://arxiv.org/pdf/quant-ph/0608213>

**Key-establishment platforms**

- [D1] "Distributed Symmetric Key Establishment," IETF individual Internet-Draft draft-mwag-dske-02 (Quantum Bridge Technologies authors), March 2025. <https://datatracker.ietf.org/doc/html/draft-mwag-dske-02>
- [D2] "Distributed Symmetric Key Establishment: A scalable, quantum-proof key distribution system," Quantum Bridge Technologies authors, arXiv:2205.00615 (v4, 2024). <https://arxiv.org/abs/2205.00615>
- [R1] Qrypt, Key Generation Architecture. <https://docs.qrypt.com/concepts/key-generation-architecture>
- [R2] Qrypt, One-Time Pads. <https://docs.qrypt.com/concepts/otp/>
- [X1] SANS validation of Phio TX (press release, November 2025). <https://secure.businesswire.com/news/home/20251119141816/en/SANS-Institute-Validates-Quantum-XChanges-Phio-TX-for-Quantum-Ready-Security-and-Resilience>; vendor page: <https://quantumxc.com/blogs-podcasts/phio-tx-awarded-patent-for-secure-out-of-band-symmetric-encryption-key-delivery/>
- [A1] Arqit coverage and responses. <https://capacitymedia.com/article/29zvx3vhdiqk09vom3nk0/news/arqit-fights-back-after-critics-send-share-price-down-43-in-a-month>; Cryptography mailing list: <https://www.metzdowd.com/pipermail/cryptography/2022-January/037686.html>; Arqit SKA white paper: <https://arqit.uk/hubfs/7543877/Arqit-SKA-White-Paper-v1.3-May-2024.pdf>; Arqit "Myth Busters": <https://arqit.uk/hubfs/Arqit_Myth_Busters_2022_pkipdi.pdf>
- [M1] The Quantum Insider, "SK Telecom Partners With ID Quantique For Samsung Galaxy Quantum 5," September 2024. <https://thequantuminsider.com/2024/09/02/sk-telecom-partners-with-id-quantique-for-samsung-galaxy-quantum-5/>

**Multi-channel and anonymity research**

- [E1] G. R. Chandran, K. Demuth, K. Edalatnejad, S. Linsner, C. Reuter, T. Schneider, "Encrypted MultiChannel Communication (EMC2): Johnny Should Use Secret Sharing," WPES '24. <https://eprint.iacr.org/2024/1407>
- [E2] EMC2 demo repository. <https://github.com/encryptogroup/EMC2>
- [M2] N. Alexopoulos et al., "MCMix: Anonymous Messaging via Secure Multiparty Computation," USENIX Security 2017. <https://www.usenix.org/node/203627>
- [M3] I. Abraham et al., "Blinder: MPC Based Scalable and Robust Anonymous Committed Broadcast," IACR ePrint 2020/248. <https://eprint.iacr.org/2020/248>

**Historical**

- [H1] Australian Signals Directorate, "Rockex." <https://www.asd.gov.au/about/history/asd-stories/2022-04-01-rockex>
- [H2] SIGTOT. <https://www.wikipedia.org/wiki/SIGTOT>
- [H3] Crypto Museum, one-time tape and Mils Electronic. <https://www.cryptomuseum.com/crypto/ott.htm>, <https://cryptomuseum.com/manuf/mils>

**Found but not assessed**

- [U1] CascadiaMesh, Wadamesh TAK User Guide (OTP Messenger). <https://cascadiamesh.org/wadamesh-tak-user-guide/>
- [U2] AriaLabs Systems, Zenodo listing (2026). <https://globalresearchspace.com/space?star=W7240534928>
- [U3] DigitalValut Logos, F-Droid. <https://f-droid.org/packages/io.github.digitalvalut.logos/>
- [U4] lokkat. <https://github.com/redneptun/lokkat>
