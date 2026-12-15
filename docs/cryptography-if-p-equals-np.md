# Cryptography if P = NP: what breaks, what survives

*Research note for PNPC (Post-NP Communication Channel). Written 2026-12-14.*

This note asks what happens to cryptography if P = NP **and** someone has a practical algorithm for NP problems. It explains why almost all deployed cryptography would fail, lists what would still work, and estimates how bad things get if the algorithm is polynomial but slow. It ends with what this means for designing a channel that stays secure in that world.

---

## Contents

1. [Summary](#1-summary)
2. [Scope and assumptions](#2-scope-and-assumptions)
3. [Why P = NP ends computational cryptography](#3-why-p--np-ends-computational-cryptography)
4. [What breaks: a catalogue](#4-what-breaks-a-catalogue)
5. [How efficient is "efficient"? Concrete attack costs](#5-how-efficient-is-efficient-concrete-attack-costs)
6. [What survives](#6-what-survives)
7. [Master verdict table](#7-master-verdict-table)
8. [Consequences for real systems](#8-consequences-for-real-systems)
9. [Implications for PNPC](#9-implications-for-pnpc)
10. [FAQ](#10-faq)
11. [Open questions and caveats](#11-open-questions-and-caveats)
12. [References](#12-references)

---

## 1. Summary

- **Every kind of cryptography whose security rests on a computational assumption breaks.** That covers public-key encryption, key exchange, digital signatures, block and stream ciphers with short keys, hash functions, MACs, pseudorandom generators, and every protocol built from them (TLS, SSH, Signal, VPNs, disk encryption, PKI, blockchains).
- **Post-quantum cryptography does not help.** ML-KEM, ML-DSA, SLH-DSA, FN-DSA, HQC and Classic McEliece all fall. So do hash-based signatures, which are often called "the most conservative" choice. Quantum resistance and P = NP resistance are unrelated properties (see the FAQ, §10).
- **Bigger keys do not help either.** With a low-degree algorithm, attack cost grows polynomially with the size of the cipher's circuit, not exponentially with key length. AES-256 is not meaningfully stronger than AES-128 (see the FAQ, §10).
- **The root cause:** honest parties have to run their algorithms efficiently. So checking whether a guessed key, plaintext or signature is right is efficient, which makes the attack an NP search problem. If P = NP, one-way functions cannot exist, and essentially every cryptographic primitive implies one.
- **What survives is information-theoretic and physical security:** the one-time pad, Wegman–Carter authentication, secret sharing, honest-majority multiparty computation, dining-cryptographer networks, key predistribution, quantum key distribution (QKD), wiretap and physical-layer key agreement, the bounded-storage model, and relativistic or bounded-quantum-storage commitments. Shannon's 1949 bound then governs everything: **secret key material has to be at least as large as the data it protects.**
- **Everything recorded so far becomes readable retroactively.** Any traffic captured today under computational encryption, including PQC-protected traffic, could be decrypted once the algorithm exists. Only data that was never protected by computational means alone stays safe.
- **The details of the algorithm matter a lot.** If the algorithm runs in roughly n² to n³ time with small constants, AES, SHA-256 and similar primitives fall within seconds to hours. At around n⁶ or worse, most deployed cryptography is still practically safe, and above about n⁸ the generic attack on AES-128 is slower than brute force. Unusually, symmetric primitives are the most exposed in this scenario, because their circuits are the smallest (§5).
- **There is one window worth using now.** Authentication only has to hold at the moment it is used, while secrecy has to hold forever. Key material created today with computationally *authenticated* QKD, or with physical exchange, stays secure after P = NP. Key material sent today under computational *encryption* does not.
- **Implications for PNPC:** a channel that survives P = NP is a one-time-pad channel with information-theoretic authentication, physically distributed key material, careful pad management, and optionally a symmetric encryption layer underneath as a hedge against pad theft. PNPC covers only the P = NP threat and does not use PQC: mainstream messengers already handle the quantum threat, and an information-theoretic channel is quantum-safe anyway. Section 9 turns this into design requirements.

---

## 2. Scope and assumptions

### 2.1 The scenario

We assume NP ⊆ P in the strong practical sense: there is a known, deterministic or randomized algorithm that solves SAT (and therefore every NP *search* problem, via self-reducibility) in time c·nᵏ, with c and k small enough to run on real hardware. This is what Impagliazzo called **Algorithmica**, the first of his "five worlds" [1].

### 2.2 Three versions of "P = NP"

| Scenario | Description | Consequence for crypto |
|---|---|---|
| **A: practical** | Low degree (k ≈ 1–4), modest constants, algorithm public | Everything computational breaks immediately; this note mostly assumes A |
| **B: polynomial but slow** | Proven or found, but k is large (say ≥ 6) or the constants are enormous | Asymptotically broken, practically still largely secure; fine-grained hedges become possible (§5.4) |
| **C: secret holder** | One actor (an intelligence agency, a lone researcher) has a practical algorithm and keeps it quiet | Same as A for that actor's targets; the world cannot tell when it started (§9.6) |

A non-constructive proof of P = NP would still give an explicit algorithm. Levin's universal search runs every program in parallel with exponentially decaying time shares, and is within a constant factor of the fastest SAT search algorithm [7]. That constant could be astronomically large, though, so a bare proof puts us in scenario B, not A.

### 2.3 How likely is this, and why prepare anyway?

Most researchers expect P ≠ NP. In Gasarch's 2019 poll, 88% of 124 respondents expected P ≠ NP, and about 99% of the experts among them did [3]. This note is about tail risk. Preparing is still worth it for three reasons:

1. **The same preparations cover other catastrophic failures.** Computational assumptions have collapsed suddenly before. SIKE, a NIST round-4 candidate, was broken classically in about an hour on one core in 2022 (Castryck–Decru [46]). Rainbow, a round-3 signature finalist, was broken on a laptop over a weekend the same year (Beullens [47]). Impagliazzo's intermediate worlds, Heuristica and Pessiland (P ≠ NP, but no usable one-way functions), have the same cryptographic consequences as Algorithmica [1].
2. **Some secrets have to stay secret for decades.** For data that must stay confidential for 30 or more years, every computational assumption is a long-term bet, and the information-theoretic toolkit is the only option that is not.
3. **The losses are asymmetric.** If P = NP arrives without warning, recorded traffic cannot be re-protected afterwards.

---

## 3. Why P = NP ends computational cryptography

### 3.1 The one-line argument

Honest users have to run cryptography efficiently. So for every primitive there is an **efficient check** that confirms whether a guessed secret is correct. Finding a secret that passes an efficient check is, by definition, an NP search problem.

| Attacker's goal | What the attacker looks for | Efficient check (why it is in NP) |
|---|---|---|
| Decrypt public-key ciphertext *c* | message *m* and randomness *r* | Enc(pk, m; r) = c |
| Forge a signature | signature σ | Verify(pk, m, σ) = 1 |
| Recover a block-cipher key | key *k* | E_k(p_i) = c_i for a few known pairs |
| Break a hash | *x* (preimage) or *x ≠ x'* (collision) | H(x) = y, or H(x) = H(x') |
| Predict a CSPRNG | internal state *s* | G(s) reproduces the observed outputs |
| Ciphertext-only attack | key *k* | D_k(c) "looks like" plausible plaintext (a polynomial-time test) |

Signature forgery doesn't even need key recovery: finding a σ that the public verification algorithm accepts is itself the NP search.

### 3.2 More than search becomes easy

If P = NP, much more than plain search becomes efficient, and each of these makes the attacker stronger:

- **The polynomial hierarchy collapses to P.** Questions of the form "find x such that for all y …" (Σ₂ and higher) become efficient. That includes minimizing circuits and finding optimal attack strategies.
- **Randomness doesn't buy the defender anything.** BPP ⊆ Σ₂ ∩ Π₂ (Sipser–Gács–Lautemann [10]), so BPP = P.
- **Approximate counting and near-uniform sampling of solutions become efficient** (Stockmeyer [8], Jerrum–Valiant–Vazirani [9]). The attacker can estimate how many keys are consistent with what they have seen, and sample from them. In effect, **a computationally bounded attacker gets close to an information-theoretic (Bayesian) attacker**: they can compute, to good approximation, the posterior distribution over plaintexts given everything they observed. That is why Shannon's theory becomes the whole story.
- **Learning becomes easy.** Under P = NP, the smallest circuit consistent with a set of samples can be found efficiently, so by Occam's razor every class of polynomial-size circuits can be PAC-learned. One consequence: **secret algorithms don't help.** A proprietary cipher, a hidden S-box or an obfuscated binary can be learned from input/output samples unless its description is about as large as all the data the attacker ever sees.

### 3.3 No one-way functions means no Minicrypt and no Cryptomania

If one-way functions exist, then P ≠ NP. So P = NP rules out one-way functions. Almost every cryptographic primitive implies a one-way function:

- pseudorandom generators, pseudorandom functions and symmetric encryption with short keys [5];
- digital signatures (they are *equivalent* to one-way functions [6]);
- MACs for many messages, bit commitment, and coin flipping over the phone;
- essentially any task where security against bounded adversaries goes beyond what information theory allows [4].

Public-key cryptography (Impagliazzo's "Cryptomania") is strictly stronger than one-way functions, so it goes too. The world that remains is the one Shannon described in 1949 [12].

### 3.4 What is left is Shannon's world

Shannon proved that perfect secrecy requires **H(K) ≥ H(M)**: the key has at least as much entropy as the message. Under P = NP, this is no longer a theoretical curiosity but the operating rule:

> **A secret key protects at most about as much information as it contains.** Once an attacker has seen more data than the key's entropy, the key is (in general) uniquely determined, and P = NP makes it computable.

Shannon's **unicity distance** U = H(K)/D quantifies this, where D is the plaintext's redundancy per character. ASCII English carries roughly 1–1.5 bits of information per byte, so about 6.5 bits per byte are redundant. That gives U ≈ 128 / 6.5 ≈ **20 bytes** for AES-128. About two ciphertext blocks of English text already pin down the key, and under P = NP an attacker can find it. Compressed or random-looking plaintext raises U, but protocol headers, file formats and padding almost always provide enough known structure.

---

## 4. What breaks: a catalogue

### 4.1 Primitives

The PQC standards named below are those published or selected by NIST [40].

| Class | Deployed examples | Attack under P = NP | Result |
|---|---|---|---|
| Public-key encryption / KEMs | RSA-OAEP, (EC)DH, X25519, **ML-KEM (FIPS 203)**, HQC, Classic McEliece, FrodoKEM | Find (m, r) or the shared secret from pk and c | Plaintext or shared key from public data alone |
| Signatures | RSA-PSS, ECDSA, Ed25519, **ML-DSA (FIPS 204)**, **SLH-DSA (FIPS 205)**, FN-DSA/Falcon, XMSS/LMS, UOV/MAYO, SQIsign | Find σ with Verify(pk, m, σ) = 1 | Universal forgery from the public key |
| Block and stream ciphers | AES-128/192/256, ChaCha20, Ascon, Camellia, SM4, 3DES | Find a key consistent with known or predictable plaintext | Key recovery after roughly \|k\| bits of redundancy |
| Hashes and XOFs | SHA-2, SHA-3/SHAKE, BLAKE2/3, RIPEMD-160 | Search for a preimage or a colliding pair | Preimages, second preimages and collisions on demand |
| MACs and AEAD | HMAC, KMAC, CMAC, AES-GCM, ChaCha20-Poly1305, AES-SIV | Find a key consistent with observed (m, tag) pairs | Key recovery, then forgery and decryption |
| KDFs and password hashing | HKDF, PBKDF2, scrypt, Argon2 | Preimage search | High-entropy inputs fall. Low-entropy passwords were already brute-forceable, so P = NP adds little there |
| CSPRNGs / DRBGs | CTR_DRBG, HMAC_DRBG, Linux's ChaCha20-based RNG, Fortuna, RDRAND output | Find an internal state consistent with observed output | Past and future output predictable, and with it every nonce, IV and ephemeral key |
| PAKEs | SAE (WPA3), OPAQUE, CPace, SRP | DH / hash inversion | Offline dictionary resistance and session secrecy lost |
| Commitments | Hash commitments; Pedersen (binding side); ElGamal (hiding side) | Find a second opening, or break hiding | At most one of hiding and binding can be information-theoretic; the other falls |
| ZK arguments, SNARKs, STARKs | Groth16, PLONK, Bulletproofs, Fiat–Shamir STARKs | Forge proofs (soundness relies on computational or random-oracle assumptions) | Soundness gone; "proof of knowledge" means nothing when anyone can compute the witness |
| Advanced primitives | FHE, iO, functional encryption, VRFs, blind/ring/group signatures, threshold signatures, computational OT and PIR | NP search, as above | All fall |
| PUFs (as a cryptographic primitive) | Arbiter or XOR-arbiter "strong PUFs" | Model learning, which is already practical with ML [43] | Learnable from challenge–response pairs |

### 4.2 Protocols and systems

| System | How it fails |
|---|---|
| TLS 1.3, including hybrid X25519MLKEM768 | Recorded handshakes yield session keys; forged certificates allow live man-in-the-middle |
| SSH, IPsec/IKEv2, OpenVPN, WireGuard | Same. WireGuard's optional pre-shared key doesn't help: transport keys are still short ChaCha20 keys, and predictable IP headers give known plaintext |
| Signal, MLS, iMessage PQ3, WhatsApp | Forward secrecy and post-compromise security depend on (PQ)DH; recorded ciphertexts are recoverable |
| PGP, age, S/MIME | Decrypt from public data; forge signatures |
| Disk and file encryption (BitLocker, FileVault, LUKS, VeraCrypt) | Filesystem structures and zero-filled sectors provide known plaintext, giving key recovery from a seized disk |
| Web PKI, DNSSEC, code signing, Secure Boot, TPM/TEE attestation | All rest on signatures, so trust anchors become meaningless |
| FIDO2 / passkeys, smartcards, eIDs, EMV payment chips | Signature or MAC based; forgeable or key-recoverable |
| HOTP/TOTP authenticator codes | Each 6-digit code leaks about 20 bits, so roughly 8–9 observed codes determine a 160-bit seed (4–5 for an 80-bit seed) |
| Kerberos, WPA2/WPA3 | AES and HMAC based; key recovery |
| Tor, mixnets | Onion layers fall; anonymity lost |
| Bitcoin and other proof-of-work chains | Mining becomes trivial (finding a nonce under the target is an NP search); any coin whose public key is exposed can be spent; hash160 preimages expose the rest; Merkle commitments collide |
| Privacy coins (Monero, Zcash) | Pedersen amount commitments are perfectly hiding, so *the commitments themselves* reveal nothing. But stealth addresses and the amounts encrypted for recipients are DH-based, and ring-signature key images are discrete-log-based, so all of them fall. Binding falls too, which allows undetectable inflation |
| E-voting (e.g. Helios) | Ballot privacy is lost; "everlasting privacy" designs keep privacy but lose verifiability (§4.3) |
| DRM, software licensing, obfuscation | Learnable or invertible |

### 4.3 Partial survivors inside broken systems

A few information-theoretic components remain sound even though the systems around them break:

- **Perfectly hiding commitments** (Pedersen-style). They still reveal nothing about the committed value, but binding breaks. Voting schemes with "everlasting privacy" built on them [23] keep ballot privacy but lose verifiability. Deployed systems usually *also* send the opening under computational encryption, and that copy leaks.
- **Universal-hash cores** such as GHASH and the Poly1305 polynomial. These are information-theoretically secure *if keyed with true one-time randomness*. Deployed, they are keyed from AES or ChaCha20, which break. With pad-derived keys they are exactly the Wegman–Carter MACs of §6.2.
- **Secret-sharing layers** in threshold systems (Shamir) stay perfectly private below the threshold, even though the threshold signatures built on top of them are forgeable.
- **Statistically sound interactive proofs** (sumcheck, GKR [22]) stay sound with no assumptions. They are still useful for delegating #P- or PSPACE-hard computations, which P = NP is not known to make easy. Their non-interactive Fiat–Shamir versions do not survive.
- **Pure differential privacy** [21] is an information-theoretic guarantee, so it is unaffected. (Computational DP variants are not.)

---

## 5. How efficient is "efficient"? Concrete attack costs

The headline "P = NP breaks crypto" hides a large quantitative range. A generic attack encodes "find a key such that circuit C(key, public data) = 1" as a SAT instance whose size is roughly the number of gates *s* in C. With a SAT algorithm running in about sᵏ steps, the attack costs about sᵏ.

### 5.1 Circuit sizes of the problems an attacker must solve

| Target (attack instance) | Circuit size *s* | Basis |
|---|---|---|
| AES-128 key recovery (1 known block) | ≈ 3.7 × 10⁴ gates (6,400 AND, 28,176 XOR, 2,087 INV) | Bristol Fashion circuit [39]; the Boyar–Peralta S-box needs 32 AND gates, and AES-128 evaluates 200 S-boxes including the key schedule |
| SHA-256 preimage (1 compression) | ≈ 1.3 × 10⁵ gates (22,573 AND) | Bristol Fashion AND count [39]; total is our estimate |
| RSA-2048 factoring | ≈ 10⁶–10⁷ gates | Our estimate: a 1024 × 1024-bit multiplier |
| ML-KEM-768 key recovery | ≈ 10⁷ gates | Our rough estimate: verifying t = A·s + e with small s, e |
| ECC P-256 discrete log | ≈ 10⁹ gates | Our rough estimate: about 384 point operations × about 10 field multiplications × about 2.5 × 10⁵ gates |

### 5.2 Generic SAT-attack cost, sᵏ (log₁₀ of elementary operations)

| Target | k = 2 | k = 3 | k = 4 | k = 5 | k = 6 | k = 8 |
|---|---|---|---|---|---|---|
| AES-128 | 9.1 | 13.7 | 18.3 | 22.8 | 27.4 | 36.5 |
| SHA-256 | 10.2 | 15.3 | 20.5 | 25.6 | 30.7 | 40.9 |
| RSA-2048 | 13.0 | 19.4 | 25.9 | 32.4 | 38.9 | 51.8 |
| ML-KEM-768 | 14.0 | 21.0 | 28.0 | 35.0 | 42.0 | 56.0 |
| ECC P-256 | 18.0 | 27.0 | 36.0 | 45.0 | 54.0 | 72.0 |

Reference points:

- 10¹⁵ is seconds on one GPU.
- 10²⁰ is one to two GPU-weeks, which any funded group can afford.
- 10²⁴ ≈ 2⁸⁰ is the historical nation-state frontier.
- 10³⁰ ≈ 2¹⁰⁰ is out of reach.
- 10³⁸·⁵ ≈ 2¹²⁸ is brute force on AES-128.
- For scale: the Bitcoin network computed about 10²¹ double-SHA-256 hashes per second in 2025–26, about 2⁹⁵ per year [45]. That is what custom silicon achieves for one extremely simple, parallel task. A SAT algorithm's steps would not be that simple.

### 5.3 Reading the table

1. **At k ≤ 3, everything breaks for everyone.** AES-128 key recovery takes under 10¹⁴ operations.
2. **At k ≈ 4–5, symmetric crypto falls to well-funded attackers,** while RSA, lattice and ECC instances take nation-state effort or more.
3. **At k ≥ 6, the generic attack is mostly impractical.** For AES-128 it is slower than brute force once k ≳ 8.4.
4. **The usual ranking flips.** Today symmetric primitives are the most robust. Against a generic polynomial SAT attack they are the *most* exposed, because they are designed to be tiny circuits. Large verification circuits such as ECC scalar multiplication buy relative safety. *Caveat:* a constructive P = NP result would probably come with structural insight, and algorithms specialized for factoring, discrete log or lattices could be much faster than the generic encoding.
5. **Expect the degree to drop after discovery.** Polynomial algorithms usually improve once found. AKS primality testing started at Õ(log¹² n) and was brought down to Õ(log⁶ n) [11], and linear programming went from the ellipsoid method to practical interior-point methods. Planning around "k is large, so we are fine" is fragile.

### 5.4 Fine-grained hedging (scenario B only)

If the best SAT algorithm costs sᵏ while honest users pay about s, defenders can deliberately use **much larger circuits**. For a target security level T, the required circuit size is s ≈ T^(1/k):

| Security target | k = 3 | k = 4 | k = 5 | k = 6 |
|---|---|---|---|---|
| 2⁸⁰ | 1.1 × 10⁸ gates | 1.0 × 10⁶ | 6.6 × 10⁴ | 1.0 × 10⁴ |
| 2¹⁰⁰ | 1.1 × 10¹⁰ | 3.4 × 10⁷ | 1.0 × 10⁶ | 1.0 × 10⁵ |
| 2¹²⁸ | 7.0 × 10¹² | 4.3 × 10⁹ | 5.1 × 10⁷ | 2.6 × 10⁶ |

At k = 2 the gap is only quadratic, like Merkle puzzles [37], so honest users would need 10¹² gates per operation even for 2⁸⁰ security, which is useless. From k ≥ 4, deliberately huge ciphers are a plausible stopgap, but with serious caveats:

- **Padding doesn't work.** Under P = NP, circuit minimization (a Σ₂ problem) becomes efficient, so an attacker can shrink an artificially inflated circuit. Complexity has to be *inherent* in the function.
- **Structure-specific algorithms** may beat the generic sᵏ bound.
- **Degrees fall over time** (§5.3).
- **Fine-grained cryptography** from problems believed hard *inside* P (orthogonal vectors, 3SUM, k-clique [38]) gives a theoretical basis, but its security gaps are also only polynomial.

**Conclusion:** scenario B buys time, not safety. The durable answer is still §6.

---

## 6. What survives

Everything here is secure against **computationally unbounded** adversaries. P = NP is irrelevant to it. Each item trades computational assumptions for something else: lots of key material, an honest majority, a physical channel property, or a bound on the attacker's memory.

### 6.1 One-time pad (perfect secrecy)

c = m ⊕ k, where k is truly random, at least as long as m, used once and kept secret. This is provably secure [12] and the only general-purpose confidentiality mechanism in Algorithmica.

- **Never reuse.** The Venona project decrypted Soviet traffic because pad pages were duplicated during WWII.
- **Malleable on its own.** Flipping a ciphertext bit flips the same plaintext bit, so it always needs authentication (§6.2).
- **Leaks length and timing.** Metadata needs separate treatment (§8.7).
- **There is precedent.** The Washington–Moscow hotline ran on one-time tape distributed by courier from 1963 onward.

### 6.2 Information-theoretic authentication (Wegman–Carter)

Wegman and Carter [13] showed that a MAC can be unconditionally secure: tag = h_r(m) ⊕ s, where h_r comes from an ε-almost-XOR-universal hash family. Polynomial evaluation over GF(2¹²⁸) or GF(2¹³⁰ − 5) works, which are exactly the GHASH and Poly1305 cores [14]. s is a fresh one-time pad for each tag, and the hash key r can be reused across messages as long as every tag gets a fresh s.

- **Forgery probability per attempt** is at most ε ≈ ℓ / 2¹²⁸ for an ℓ-block message with a full-entropy key over GF(2¹²⁸). That is about 2⁻¹²² for 1 KiB, 2⁻¹¹² for 1 MiB and 2⁻¹⁰² for 1 GiB. Poly1305's clamped key gives a somewhat weaker bound [14]. Unlike computational bounds, it doesn't depend on the attacker's computing power, only on the number of forgery attempts.
- **Pad cost** is 128–256 bits per message, plus a periodically rotated hash key.
- **Why it matters:** this is how QKD systems authenticate their classical channel, and it is the authentication layer of any post-P = NP channel.

### 6.3 Secret sharing

Shamir's scheme [15] splits a secret into n shares. Any t of them reconstruct it, and t − 1 reveal *nothing*. That gives data-at-rest protection without encryption, by storing shares in separate locations, jurisdictions or custodians. Verifiable secret sharing with an honest majority is also information-theoretic [16].

### 6.4 Multiparty computation, secure transmission and anonymity

- **Honest-majority MPC** (BGW, CCD, Rabin–Ben-Or [16]) computes any function on private inputs with perfect or statistical security. It tolerates t < n/3 active corruptions, or t < n/2 with a broadcast channel. It needs private pairwise channels, which pads provide.
- **Perfectly secure message transmission (PSMT)** [17]: a message can be sent with perfect secrecy and reliability over n vertex-disjoint paths, provided the adversary controls at most t of them, with n ≥ 3t + 1 for one-way and n ≥ 2t + 1 for interactive protocols. With a passive adversary, plain secret sharing over t + 1 paths is enough. This is the main tool for **scaling beyond pairwise pads**: route shares through independent relays (§8.2).
- **DC-nets** (dining cryptographers [18]) give unconditional sender anonymity among a group that shares pairwise pads. Their weakness is disruption (jamming) by malicious members, not secrecy.

### 6.5 Key predistribution and key-distribution centres

- **Blom's scheme** and its conference-key generalizations [19] let any pair in a group of N derive a shared key from preloaded material. This is unconditionally secure against coalitions of up to t users, with each user storing about t + 1 field elements.
- **Pre-1976 key-distribution-centre models** (Needham–Schroeder-style, but with one-time pads) work information-theoretically. The centre sees plaintext or keys unless you split trust across several centres (§8.2).

### 6.6 Quantum key distribution (QKD)

BB84 and E91 [24] derive shared secret keys whose secrecy rests on quantum mechanics, not computational hardness. QKD is the main way to **generate pad material at a distance**.

- **It is key *growing*, not key establishment.** The classical channel must be authenticated, which in Algorithmica means a pre-shared secret for Wegman–Carter, refreshed from generated key afterwards [25].
- **Distance is the limit.** The fiber record is about 1,002 km (twin-field QKD, lab spools, 2023) at well under 1 bit/s [27], with deployed field links of a few hundred km. Satellites extend reach: in 2025 the Jinan-1 microsatellite linked ground stations in China and South Africa about 12,900 km apart, with about 1 million key bits per pass, and the key was used for one-time-pad encryption [28]. Long networks rely on **trusted relay nodes**, which see the key.
- **Implementations get attacked.** Detector blinding defeated commercial systems [26]. Device-independent and measurement-device-independent QKD address some of these attacks.
- **Today's official guidance is skeptical.** In 2024, ANSSI, BSI, the Dutch NLNCSA and Sweden's agency called QKD a niche technology and recommended PQC instead [25]. That recommendation assumes P ≠ NP. In Algorithmica, QKD becomes one of very few options for creating key material at a distance.
- **Everlasting security is a key nuance.** If the QKD channel is authenticated with a computationally secure signature or MAC that is unbroken *at the time of the exchange*, the resulting key stays secure even after that authentication method breaks. So **QKD links bootstrapped today with PQC authentication produce key material that survives P = NP.**

### 6.7 Wiretap, noisy-channel and physical-layer key agreement

If an eavesdropper's channel is noisier than the legitimate one (Wyner's wiretap channel [29]), or the parties share correlated randomness the eavesdropper only partly observes, they can agree on information-theoretically secret keys by public discussion (Maurer [29]). Practical versions include **wireless channel-reciprocity key generation** in IoT and PHY-layer research. Security depends on physical assumptions about where the eavesdropper is and how good their channel is, so this works as a supplement, not a foundation.

### 6.8 Bounded-storage model

Security comes from the adversary's **memory limit** instead of computation [30]. Example: a huge public random stream is broadcast, and parties sharing a short key read a few positions from it. An adversary who cannot store the stream as it passes learns essentially nothing, even with unbounded computation afterwards ("everlasting security" [30]). Raz proved unconditionally [31] that a scheme with an n-bit key stays secure against any adversary with fewer than n²/25 bits of memory. For an adversary with an exabyte (10¹⁸ B) that means n ≈ 1.4 × 10¹⁰ bits (about 1.8 GB), and encryption costs about n operations per bit. **This is theoretically robust but not yet practical**, and adversary storage keeps getting cheaper.

### 6.9 Other physics-based primitives

- **Bounded and noisy quantum storage.** Oblivious transfer and bit commitment are unconditionally secure if the adversary's *quantum* memory is limited or noisy [32]. That is realistic today, and it has been demonstrated experimentally.
- **Relativistic bit commitment** [33] relies on the impossibility of faster-than-light signalling. A 24-hour commitment was demonstrated in 2016.
- **Tamper-resistant hardware** is a physical assumption, not a mathematical one. With it, one-time memories and similar tokens can implement otherwise impossible functions.

### 6.10 Quantum computational cryptography: possibly alive in Algorithmica (speculative)

Recent results suggest that crypto running on *quantum* computers might survive even if P = NP:

- **Kretschmer–Qian–Sinha–Tal (STOC 2023)** [34] give an oracle relative to which P = NP but pseudorandom quantum states exist. That is enough for quantum commitments and multiparty computation with quantum communication.
- **Kretschmer–Qian–Tal (STOC 2025)** [35] strengthen this. Relative to an oracle with P = NP, *quantum-computable* trapdoor one-way functions exist, which yields public-key encryption, signatures and OT with *classical* communication. In their words, classical computers live in Algorithmica while quantum computers live in Cryptomania.
- **Khurana–Tomer** [36] build one-way puzzles and quantum bit commitments from the assumption P^#P ⊄ (io)BQP/qpoly, combined with standard quantum-advantage conjectures (permanents of Gaussian matrices, random-circuit sampling). P = NP is not known to violate those assumptions.

**Caveats:** oracle results are evidence, not constructions. Honest parties need quantum computers. Concrete instantiations aren't yet usable, and the area is under active scrutiny (some later work reports partial negative results). This is an interesting research direction, not something to deploy.

### 6.11 Non-cryptographic controls

Physical security, couriers, tamper-evident packaging, dual control, air gaps, legal deterrence and procedural controls are all unaffected. In Algorithmica they become the trust anchors that digital signatures used to provide.

---

## 7. Master verdict table

| Mechanism | Verdict | Conditions and limits |
|---|---|---|
| RSA, DH, ECC, all PQC KEMs and signatures | **Breaks** | Public data alone suffices |
| AES, ChaCha20 and other short-key ciphers | **Breaks** | Once data exceeds roughly the unicity distance |
| SHA-2/3, BLAKE, Merkle trees, hash-based signatures | **Breaks** | Preimages and collisions |
| HMAC, GCM, Poly1305 keyed by a cipher | **Breaks** | Key recovery |
| CSPRNG stretching of any kind | **Breaks** | No PRGs exist |
| TLS, SSH, VPNs, Signal, PKI, FDE, blockchains | **Breaks** | Including retroactively for recorded traffic |
| "Large circuit" ciphers | **Scenario B only** | Polynomial security gap; erodes as k falls |
| One-time pad | **Survives** | True randomness, ≥ data length, never reused, secret custody |
| Wegman–Carter MAC with pad keys | **Survives** | Forgery ≤ ℓ/2¹²⁸ per attempt; consumes pad |
| Shamir secret sharing | **Survives** | Fewer than t shares compromised |
| Honest-majority MPC, PSMT | **Survives** | t < n/3 (or < n/2); independent paths or parties |
| DC-nets | **Survives** | Pairwise pads; vulnerable to disruption |
| Blom key predistribution | **Survives** | Coalition size ≤ t |
| Pure differential privacy | **Survives** | — |
| Interactive proofs (sumcheck, GKR) | **Survives** | Interactive only |
| Perfectly hiding commitments | **Hiding survives** | Binding breaks |
| QKD | **Survives (physics)** | Needs a pre-shared authentication key; distance limits, trusted nodes, implementation attacks |
| Wiretap / PHY-layer keys | **Survives (physics)** | Eavesdropper's channel must be worse |
| Bounded-storage encryption | **Survives (memory bound)** | Impractical key sizes today |
| Bounded-quantum-storage OT and commitments; relativistic commitments | **Survives (physics)** | Niche, needs special hardware |
| Quantum-computable crypto ("Microcrypt") | **Open** | Oracle and conjecture-based evidence only |
| Physical and procedural security | **Survives** | Becomes the root of trust |

---

## 8. Consequences for real systems

### 8.1 Everything recorded is exposed

Intelligence agencies and others already record encrypted traffic ("harvest now, decrypt later"). PQC migration protects that traffic against quantum computers, **not against P = NP.** Mosca's inequality [41] still applies: if the secrecy lifetime of your data plus the time you need to migrate exceeds the time until the threat arrives, you are already exposed. The difference is that the only real migration target is information-theoretic protection. Data that must stay secret for decades should **never be sent under computational encryption alone, starting now.**

Signatures are exposed retroactively too. Once anyone can forge a signature with an old date, archived digitally signed contracts and logs lose their evidentiary value unless they are anchored physically (paper, notaries, widely distributed printed records).

### 8.2 The end of secure contact with strangers

Without public-key cryptography, two parties who have never shared a secret cannot set up a confidential, authenticated channel over a public network. That is impossible classically without a physical channel advantage. In practice this means:

- **The internet trust model collapses** (TLS to arbitrary websites, encrypted email to strangers, app-store signatures).
- **Key distribution becomes physical again:** couriers, in-person exchange, or QKD links that need a pre-shared key at the start.
- **The scalable alternative is trusted intermediaries.** Each user shares a pad with one or more hubs (banks, carriers, governments). To avoid a single hub seeing plaintext, split each message into shares sent through *m* independent hubs (PSMT, §6.4). The cost is m × 2 × |message| of pad material, and secrecy holds unless all m hubs collude (passive model).
- **Information-theoretic signatures exist but are weak.** Schemes with unconditional security [20] need a trusted setup, a fixed set of verifiers and a bounded number of signatures. Quantum digital signatures have similar limits. Non-repudiation in the sense we know largely disappears, and institutions (notaries, registries, courts) take that role back.

### 8.3 Randomness: no stretching, ever

PRGs cannot exist, so **every bit of key material must be physical entropy.** Most system RNGs (Linux's ChaCha20 RNG, Intel's RDRAND CTR_DRBG output, Windows CNG) are computational DRBGs and become predictable. For pad generation:

- Use **raw physical noise sources**: thermal or avalanche noise, ring oscillators, quantum RNGs. Run health tests as in NIST SP 800-90B [44].
- Condition the output with **information-theoretic extractors** (for example Toeplitz hashing via the leftover hash lemma, as in QKD post-processing), not with hash-based conditioners.
- **XOR several independent sources.** The result is uniform as long as at least one source is, provided they are independent.

### 8.4 Pad logistics: how much key material is needed

One-time-pad consumption (our calculations, including about 48 bytes of header and tag per message):

| Use | Per GB of pad | Per TB of pad |
|---|---|---|
| Short text messages (about 200 B) | ≈ 4 million messages | ≈ 4 billion |
| Plain-text email (about 10 KB) | ≈ 100,000 emails | ≈ 100 million |
| Voice call (Opus, 32 kbit/s) | ≈ 69 hours | ≈ 7.9 years continuous |
| Video call (2 Mbit/s) | ≈ 67 minutes | ≈ 46 days continuous |
| 4K video (20 Mbit/s) | ≈ 7 minutes | ≈ 4.6 days |

Annual needs for one contact pair, assuming heavy use (100 messages, 50 emails and 1 hour of voice per day): about 5.5 GB. Adding 1 hour of video per day brings it to about 330 GB. **Text and voice are cheap. Video is affordable for a handful of contacts but not at internet scale.**

Generation time for 1 TB of pad: about 92 days at 1 Mbit/s (typical USB TRNG), 22 hours at 100 Mbit/s, 2.2 hours at 1 Gbit/s (fast QRNG).

Storage media are cheap. The hard parts are **custody** (a stolen pad is a total compromise of all future and, if retained, past traffic) and **erasure**. Wear leveling on flash storage makes reliable deletion of used pad difficult [42]. Encrypting the pad at rest with a password doesn't help under P = NP: once pad-protected traffic with known structure is observed, the attacker can search for the password and the plaintext together.

### 8.5 Authentication, updates and identity without public keys

- **User authentication:** shared-secret challenge–response with information-theoretic MACs and one-time keys, one-time code lists (as banks once used paper TAN lists), or physical presence.
- **Software updates and secure boot:** per-device pre-shared MAC keys installed at manufacture, with each update consuming key material; physical distribution; or reproducible builds verified by several independent parties who each hold a pad with the device owner.
- **Remote attestation and TEEs** lose their cryptographic root. Memory encryption (AES-XTS) is breakable by anyone who can observe ciphertexts with known structure.

### 8.6 Data at rest

Disk encryption with short keys breaks against anyone holding the disk. Options:

- **Split the data:** keep data ⊕ pad on one device and the pad on another, or use t-of-n Shamir shares across sites. Each device alone reveals nothing.
- **Physical protection only:** safes, guarded facilities, and media destruction.

### 8.7 Metadata and anonymity

The one-time pad hides content but not **who talks to whom, when or how much**. Tor and mixnets break. Options: pad messages to fixed size buckets (this costs pad), constant-rate cover traffic (costs pad continuously), and DC-nets for anonymous broadcast within small groups (§6.4).

---

## 9. Implications for PNPC

This section turns the findings into design requirements for a channel that stays secure if P = NP. It is a starting point for design discussions, not a finished spec.

### 9.1 Threat model

The adversary:

- has **unbounded classical (and quantum) computation**: a practical NP solver at minimum;
- **records all traffic forever** and may decrypt it later;
- controls the network: can drop, replay, reorder, inject and modify;
- **cannot** read key material in properly secured endpoints or custody, and cannot violate physics.

Endpoint compromise (malware, physical seizure) is out of scope for the cryptography but in scope for operations.

**Scope:** PNPC addresses only the P = NP threat. Quantum attackers need no separate treatment, because information-theoretic security holds against any kind of computation. PQC is out of scope (§9.5).

### 9.2 Core construction

1. **Confidentiality:** one-time pad. Use separate pad streams per direction (A→B and B→A), so both sides never consume the same bytes concurrently.
2. **Integrity and authenticity:** a Wegman–Carter MAC over (header ‖ ciphertext), with a polynomial hash over GF(2¹²⁸) or GF(2¹³⁰ − 5), a hash key drawn from the pad and rotated periodically, and a fresh pad-masked tag for every message.
3. **Header:** pad ID, direction, offset and length, sent in clear but authenticated. Offsets must be monotonic; the receiver rejects reused offsets and keeps a bitmap window to tolerate reordering.
4. **Optional pad-theft hedge:** inside the OTP layer, also encrypt with a symmetric AEAD (for example AES-256-GCM or ChaCha20-Poly1305) under a separate 256-bit pre-shared key. Hand it over at the same physical exchange as the pad, but store it apart from the pad (for example on a hardware token). Under P = NP it adds nothing. If only the pad storage is stolen while P ≠ NP, traffic stays protected. Accept a message only if both the Wegman–Carter tag and the inner AEAD tag verify. It needs no public-key exchange and no PQC, and costs only a few dozen bytes of pad per message.

### 9.3 Pad-management rules (where real systems fail)

- **Never reuse a pad byte.** Persist the offset increment *before* transmitting, so a crash cannot cause reuse.
- **Retransmissions must be byte-identical.** Never re-encrypt different content at an offset that was already used.
- **Zeroize consumed pad** on both sides once a message has been processed. Choose storage where erasure can actually be verified, or plan for physical destruction.
- **Account for pad continuously.** Warn at low-water marks, and never fall back to "temporary" computational-only encryption without explicit user consent.
- **Generation:** at least two independent physical entropy sources, raw-sample health tests, information-theoretic extraction, and XOR combining (§8.3).
- **Distribution and custody:** physical exchange of pad media with tamper-evident packaging, dual control, and a way to compare copies after transport (for example a universal hash with a key chosen after the copies are made).

### 9.4 Getting pad material to the other side

From most to least robust:

1. **In-person or courier exchange.** Simple, auditable, works today.
2. **QKD links** for metro or satellite scenarios, authenticated with Wegman–Carter from an initial physical exchange. Bootstrapping with computational authentication instead (§6.6) only works if that authentication is unbroken at the time of the exchange, which scenario C cannot guarantee. PNPC therefore starts from a physical exchange.
3. **Multi-hub relay with secret sharing** (§8.2) to introduce parties who never met, as long as some hubs stay honest.
4. **Never** ship pad material under computational encryption. Recorded traffic would expose it retroactively.

### 9.5 Why PNPC does not use PQC

PNPC covers only the P = NP threat. PQC is out of scope, for three reasons:

- **The quantum threat is handled elsewhere.** Mainstream secure messengers already deploy PQC, for example Signal's PQXDH handshake [49] and Apple's iMessage PQ3 [50].
- **PQC gives no protection against P = NP** (§4.1, §10), so it would add nothing to PNPC's security argument.
- **PNPC is quantum-safe anyway.** The one-time pad and Wegman–Carter MACs are information-theoretically secure, so they hold against quantum attackers too. P = NP is the bigger threat in impact: a channel that survives it also survives quantum computers. The optional hedge layer (§9.2, item 4) is purely symmetric, and AES-256 or ChaCha20 keep ample margin against Grover's algorithm.

### 9.6 Early-warning signals

Scenario C (a secret holder) cannot be ruled out, but there are some weak signals worth watching:

- **Bitcoin.** Movement of long-dormant coins with exposed public keys (early pay-to-public-key outputs), or anomalous block production by an unknown miner with no visible hardware.
- **Unexplained forgeries.** Valid signatures under keys that were never compromised, or certificate misissuance with no key-compromise explanation.
- **Research claims.** Credible P = NP or SAT-algorithm claims. Nearly all published claims have been wrong (Woeginger catalogued more than 100 [48]), but a constructive claim with working code would be decisive.

### 9.7 Open design questions for PNPC

- Target use cases (text, voice, files, video?) set the pad budget (§8.4).
- How many parties? Pairwise pads scale as N². Is a multi-hub PSMT design acceptable?
- Pad custody model: one device, a hardware token, or split across devices?
- Metadata protection budget: fixed-size messages? Cover traffic?
- Whether to support a QKD-fed pad source as an optional input.
- Whether to include the optional pad-theft hedge layer (§9.2, item 4).

---

## 10. FAQ

### Why can't post-quantum cryptography give us efficient (short) keys back?

Because PQC is designed against a *specific* attacker, and P = NP gives a *universal* one. Changing the underlying maths problem does not help, because the weakness is not in the problem. It comes from the fact that encryption has to be efficient.

**What PQC defends against.** A quantum computer speeds up only certain structured problems. Shor's algorithm breaks factoring and discrete logarithms, and Grover's algorithm gives a quadratic generic speedup. PQC moves to problems where no such quantum speedup is known (lattices, codes, hashes, multivariate systems). That is a sound defence against that particular attacker.

**What P = NP gives the attacker.** An efficient solver for *any* problem whose answers can be checked quickly. Every short-key scheme creates such a problem (§3.1):

- Encryption has to be fast, so checking a guessed decryption is fast: find (m, r) with Enc(pk, m; r) = c. A check is a single run of the encryption algorithm.
- For ML-KEM, the public key is (A, t = A·s + e) with small secret vectors s and e. Checking a guess for (s, e) is a matrix multiplication plus a smallness test. That a lattice is involved is irrelevant: it is still a fast check, so key recovery is an NP search.
- Signatures are the same: forging means finding a σ that the public verification algorithm accepts.

This holds for every scheme, current or future, whatever its maths.

**Why short keys are impossible, not just unfashionable.** If the key is shorter than the data it protects, the ciphertext plus public information already determines the plaintext (§3.4). Only the difficulty of computing it keeps it secret. Shannon's bound (key entropy ≥ message entropy) says this is unavoidable, and under P = NP "determined" becomes "computable". The long keys of a one-time pad are not a design choice that better engineering could avoid. They are the price of not relying on computational difficulty.

**Why a "harder" problem doesn't help.** Basing encryption on a PSPACE- or #P-hard problem doesn't work either. As long as honest users run in polynomial time, breaking the scheme is at most an NP search problem, however hard the underlying maths sounds.

**Caveats:**

1. **Polynomial but slow algorithm (scenario B).** PQC buys some relative margin: ML-KEM-768 key recovery is roughly a 10⁷-gate instance, against about 3.7 × 10⁴ gates for AES-128 (§5.1). That margin is only polynomial and shrinks as the algorithm improves (§5.3). It buys time, not security.
2. **Quantum-native cryptography.** When honest parties work with quantum states, "check a guess quickly" no longer reduces to an NP problem. That is why the oracle results in §6.10 are possible. They are theory only, and need quantum computers at both ends.
3. **PQC is out of scope for PNPC.** Mainstream secure messengers already deploy it against the quantum threat, and PNPC's information-theoretic construction holds against quantum attackers anyway (§9.5).

### What about symmetric-key encryption?

Symmetric encryption with short keys breaks as well, and in scenario B it breaks first. Shared secret keys still work under P = NP, but only if they are used up rather than stretched.

**Why AES and ChaCha20 fall:**

1. **Recovering the key from known plaintext is an NP search.** The attacker looks for a key k with AES_k(p) = c, and checking a guess is one AES call. Known plaintext is almost always available: protocol headers, file formats, filesystem structures. Even without it, redundant plaintext is enough. For AES-128, about 20 bytes of English ciphertext already pin down the key (§3.4).
2. **A short-key cipher is a pseudorandom generator in disguise.** CTR mode or ChaCha20 stretches 128–256 bits of key into gigabytes of keystream. That stretching is exactly a pseudorandom generator, and any such generator implies a one-way function, which P = NP rules out (§3.3). This is the same root cause as for PQC: making encryption efficient means a short secret protects a lot of data.
3. **Longer keys don't help.** An AES-256 circuit is only about 1.4 times the size of an AES-128 circuit. Against an n³ algorithm that is roughly 2.7 times more work, not 2¹²⁸ times more. Against quantum computers it is the other way round: symmetric crypto is the safest part, because Grover's algorithm only halves the effective key length.
4. **In scenario B, symmetric crypto is the first to go.** Ciphers are deliberately tiny circuits, about 3.7 × 10⁴ gates for AES-128. At a given degree k they need the least attack effort of anything in §5.2 (§5.3).
5. **Compressing the data or encrypting random data doesn't save you.** It makes the key harder to pin down, but "is the message X?" becomes an NP question: does some k satisfy E_k(X) = c? So confirming a guessed message is easy, and semantic security is lost. Wrapping a random key under another key is safe only until the wrapped key encrypts structured data. Then the attacker solves for both keys together. The rule: **a key protects about as many bits of redundancy as it has entropy.**

**What survives on the symmetric side:**

- **One-time pad.** A symmetric cipher whose key is as long as the data (§6.1).
- **Wegman–Carter authentication.** A symmetric MAC with one-time keys, built on the same polynomial maths as GHASH and Poly1305. The only change is that the keys come from the pad instead of from AES or ChaCha20 (§6.2).
- **Shared secrets as such.** Everything in §6 runs on them. Pre-shared keys still authenticate QKD (§6.6), key PNPC's optional pad-theft hedge layer (§9.2), and are what the pads themselves are made of.

In a sense, the post-P = NP world is entirely symmetric-key. What disappears is the ability to stretch a short key: the secret material two parties share has to be at least as large as what it protects.

---

## 11. Open questions and caveats

- **The asymptotic statement doesn't settle the practical outcome.** Everything in §5 depends on the actual degree and constants, which are unknown even in the hypothetical.
- **Average-case vs worst-case.** Crypto would also die in "Heuristica" (NP hard in the worst case but easy on average), so this note's conclusions cover that case too.
- **P = NP is not known to imply P = PSPACE or P = #P.** Hardness higher up might survive, but classical crypto cannot use it, because honest parties' efficient algorithms always make the attack an NP problem. Quantum crypto (§6.10) might escape this argument.
- **Information-theoretic does not mean unbreakable in practice.** Implementation bugs, side channels, pad theft, QKD hardware attacks and endpoint compromise still apply, and become the *only* attack surface.
- **There is an upside.** Algorithmica would also bring enormous gains in optimization, verification, machine learning and mathematics [2]. Security would get harder while much else got easier.

---

## 12. References

**Complexity foundations**

1. R. Impagliazzo, "A personal view of average-case complexity," *Proc. 10th IEEE Structure in Complexity Theory*, 1995. (The "five worlds")
2. L. Fortnow, "The status of the P versus NP problem," *Communications of the ACM* 52(9), 2009; and *The Golden Ticket*, Princeton UP, 2013.
3. W. Gasarch, "Guest Column: The Third P =? NP Poll," *SIGACT News* 50(1), 2019. <https://www.cs.umd.edu/users/gasarch/papers/poll3.pdf>
4. R. Impagliazzo, M. Luby, "One-way functions are essential for complexity based cryptography," *FOCS* 1989.
5. J. Håstad, R. Impagliazzo, L. Levin, M. Luby, "A pseudorandom generator from any one-way function," *SIAM J. Computing* 28(4), 1999.
6. J. Rompel, "One-way functions are necessary and sufficient for secure signatures," *STOC* 1990.
7. L. Levin, "Universal sequential search problems," *Problems of Information Transmission* 9(3), 1973.
8. L. Stockmeyer, "The complexity of approximate counting," *STOC* 1983.
9. M. Jerrum, L. Valiant, V. Vazirani, "Random generation of combinatorial structures from a uniform distribution," *Theoretical Computer Science* 43, 1986.
10. M. Sipser, "A complexity theoretic approach to randomness," *STOC* 1983; C. Lautemann, "BPP and the polynomial hierarchy," *Information Processing Letters* 17, 1983.
11. M. Agrawal, N. Kayal, N. Saxena, "PRIMES is in P," *Annals of Mathematics* 160(2), 2004; H. W. Lenstra Jr., C. Pomerance, "Primality testing with Gaussian periods," *J. Eur. Math. Soc.* 21, 2019.

**Information-theoretic cryptography**

12. C. E. Shannon, "Communication theory of secrecy systems," *Bell System Technical Journal* 28(4), 1949.
13. M. Wegman, L. Carter, "New hash functions and their use in authentication and set equality," *J. Computer and System Sciences* 22(3), 1981.
14. D. J. Bernstein, "The Poly1305-AES message-authentication code," *FSE* 2005; "Stronger security bounds for Wegman-Carter-Shoup authenticators," *EUROCRYPT* 2005. <https://cr.yp.to/mac.html>
15. A. Shamir, "How to share a secret," *Communications of the ACM* 22(11), 1979.
16. M. Ben-Or, S. Goldwasser, A. Wigderson, *STOC* 1988; D. Chaum, C. Crépeau, I. Damgård, *STOC* 1988; T. Rabin, M. Ben-Or, *STOC* 1989.
17. D. Dolev, C. Dwork, O. Waarts, M. Yung, "Perfectly secure message transmission," *Journal of the ACM* 40(1), 1993.
18. D. Chaum, "The dining cryptographers problem: unconditional sender and recipient untraceability," *J. Cryptology* 1(1), 1988.
19. R. Blom, "An optimal class of symmetric key generation systems," *EUROCRYPT* 1984; C. Blundo et al., "Perfectly-secure key distribution for dynamic conferences," *CRYPTO* 1992.
20. D. Chaum, S. Roijakkers, "Unconditionally secure digital signatures," *CRYPTO* 1990; G. Hanaoka et al., *ASIACRYPT* 2000; D. Gottesman, I. Chuang, "Quantum digital signatures," arXiv:quant-ph/0105032.
21. C. Dwork, F. McSherry, K. Nissim, A. Smith, "Calibrating noise to sensitivity in private data analysis," *TCC* 2006.
22. S. Goldwasser, Y. Kalai, G. Rothblum, "Delegating computation: interactive proofs for muggles," *STOC* 2008.
23. T. Moran, M. Naor, "Receipt-free universally-verifiable voting with everlasting privacy," *CRYPTO* 2006.

**Physical and quantum security**

24. C. Bennett, G. Brassard, "Quantum cryptography: public key distribution and coin tossing," 1984; A. Ekert, "Quantum cryptography based on Bell's theorem," *Phys. Rev. Lett.* 67, 1991.
25. ANSSI, BSI, NLNCSA, Swedish Armed Forces, "Position Paper on Quantum Key Distribution," January 2024. <https://cyber.gouv.fr/en/publications/jointly-led-international-publications/position-paper-on-quantum-key-distribution/>
26. L. Lydersen et al., "Hacking commercial quantum cryptography systems by tailored bright illumination," *Nature Photonics* 4, 2010.
27. Y. Liu et al., "Experimental twin-field quantum key distribution over 1000 km fiber distance," *Phys. Rev. Lett.* 130, 2023. arXiv:2303.15795
28. "Microsatellite-based real-time quantum key distribution," *Nature*, March 2025 (USTC, Stellenbosch University et al.). doi:10.1038/s41586-025-08739-z
29. A. Wyner, "The wire-tap channel," *Bell System Technical Journal* 54(8), 1975; I. Csiszár, J. Körner, *IEEE Trans. Inf. Theory* 24(3), 1978; U. Maurer, "Secret key agreement by public discussion from common information," *IEEE Trans. Inf. Theory* 39(3), 1993.
30. U. Maurer, "Conditionally-perfect secrecy and a provably-secure randomized cipher," *J. Cryptology* 5(1), 1992; C. Cachin, U. Maurer, *CRYPTO* 1997; Y. Aumann, Y. Z. Ding, M. Rabin, "Everlasting security in the bounded storage model," *IEEE Trans. Inf. Theory* 48(6), 2002; S. Vadhan, *J. Cryptology* 17(1), 2004.
31. R. Raz, "Fast learning requires good memory: a time-space lower bound for parity learning," *FOCS* 2016 / *JACM* 2019. arXiv:1602.05161
32. I. Damgård, S. Fehr, L. Salvail, C. Schaffner, "Cryptography in the bounded quantum-storage model," *FOCS* 2005; S. Wehner, C. Schaffner, B. Terhal, "Cryptography from noisy storage," *Phys. Rev. Lett.* 100, 2008.
33. A. Kent, "Unconditionally secure bit commitment," *Phys. Rev. Lett.* 83, 1999; E. Verbanis et al., "24-hour relativistic bit commitment," *Phys. Rev. Lett.* 117, 2016. arXiv:1605.07442
34. W. Kretschmer, L. Qian, M. Sinha, A. Tal, "Quantum cryptography in Algorithmica," *STOC* 2023. arXiv:2212.00879
35. W. Kretschmer, L. Qian, A. Tal, "Quantum-computable one-way functions without one-way functions," *STOC* 2025. arXiv:2411.02554
36. D. Khurana, K. Tomer, "Founding quantum cryptography on quantum advantage, or, towards cryptography from #P-hardness," 2024. arXiv:2409.15248 / IACR ePrint 2024/1490

**Fine-grained cryptography**

37. R. Merkle, "Secure communications over insecure channels," *Communications of the ACM* 21(4), 1978; B. Barak, M. Mahmoody, "Merkle puzzles are optimal," *CRYPTO* 2009.
38. A. Degwekar, V. Vaikuntanathan, P. Vasudevan, "Fine-grained cryptography," *CRYPTO* 2016; M. Ball, A. Rosen, M. Sabin, P. Vasudevan, "Average-case fine-grained hardness," *STOC* 2017; R. LaVigne, A. Lincoln, V. Vassilevska Williams, "Public-key cryptography in the fine-grained setting," *CRYPTO* 2019.

**Practice and concrete numbers**

39. D. Archer, N. Smart et al., "'Bristol Fashion' MPC circuits." <https://nigelsmart.github.io/MPC-Circuits/>
40. NIST FIPS 203 (ML-KEM), FIPS 204 (ML-DSA), FIPS 205 (SLH-DSA), August 2024; HQC selected for standardization March 2025; FN-DSA (FIPS 206) in the standardization pipeline.
41. M. Mosca, "Cybersecurity in an era with quantum computers: will we be ready?" *IEEE Security & Privacy* 16(5), 2018.
42. M. Wei, L. Grupp, F. Spada, S. Swanson, "Reliably erasing data from flash-based solid state drives," *USENIX FAST* 2011.
43. U. Rührmair et al., "Modeling attacks on physical unclonable functions," *ACM CCS* 2010.
44. NIST SP 800-90B, "Recommendation for the entropy sources used for random bit generation," 2018.
45. Bitcoin network hash rate around 1 ZH/s (10²¹ H/s) in 2025–2026, e.g. <https://cointelegraph.com/news/bitcoin-hashrate-one-zetahash-first-time-ever>
46. W. Castryck, T. Decru, "An efficient key recovery attack on SIDH," *EUROCRYPT* 2023.
47. W. Beullens, "Breaking Rainbow takes a weekend on a laptop," *CRYPTO* 2022.
48. G. Woeginger, "The P-versus-NP page" (list of claimed proofs), Eindhoven University of Technology.
49. Signal, "The PQXDH Key Agreement Protocol," specification, 2023 (rev. 2024). <https://signal.org/docs/specifications/pqxdh/>
50. Apple Security Engineering and Architecture, "iMessage with PQ3: The new state of the art in quantum-secure messaging at scale," February 2024. <https://security.apple.com/blog/imessage-pq3/>
