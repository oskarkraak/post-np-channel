# PNPC: design

*Written 2026-12-15. Builds on [cryptography-if-p-equals-np.md](cryptography-if-p-equals-np.md) ("the main doc"), [post-np-messengers-survey.md](post-np-messengers-survey.md) ("the survey"), [user-journey.md](user-journey.md) ("the journey") and the entropy prototype in [prototype/entropy-check](../prototype/entropy-check/README.md).*

This doc turns the journey into a design for PNPC: the pair journey (journey §5) on Android. It gathers the decisions from the other docs and adds the ones they left open. The security core gets its own, more detailed spec (§13, step 3).

---

## Contents

1. [Summary](#1-summary)
2. [Scope](#2-scope)
3. [Architecture](#3-architecture)
4. [How we build it](#4-how-we-build-it)
5. [Pad generation](#5-pad-generation)
6. [Pairing and pad transfer](#6-pairing-and-pad-transfer)
7. [Pad storage](#7-pad-storage)
8. [Messages](#8-messages)
9. [Transport: how messages travel](#9-transport-how-messages-travel)
10. [Voice notes and calls](#10-voice-notes-and-calls)
11. [Updates, history and backups](#11-updates-history-and-backups)
12. [Risks](#12-risks)
13. [Plan](#13-plan)

---

## 1. Summary

- **We write our own Android app in Kotlin, plus a small relay program.** We don't fork an existing project. None of them has been reviewed, and the parts that matter most for security are new work anyway (§4).
- **A small security core handles every pad byte:** storage, offsets, encryption and authentication. It is a plain Kotlin library with no Android or network code. It gets a written spec first and is tested on a PC.
- **Pads come from the camera, as in the prototype.** On the first real phone, calibration passed and the phone produced 2.1 Mbit/s, about 8 GB in a night (§5).
- **Pads move only by USB cable at a meeting.** One phone acts as USB host, and both phones contribute randomness (§6).
- **Each direction sends from its own pad blocks.** A phone that runs low gets unused blocks handed over by the other (§7).
- **Messages travel through a self-hosted relay that isn't trusted.** It stores fixed-size packets until they are delivered, and it can't read or forge them. Each pair names its relay at pairing and can move to another at any time. Any other carrier works as a fallback (§9).
- **The relay and the network see metadata:** which addresses use which mailboxes, when, and how many packets. Under P = NP, TLS no longer hides any of this. PNPC accepts that (journey §5.4).
- **A hedge layer comes after the first version.** It is conventional encryption under the pad, which keeps messages safe until Day X even if our randomness or pad code has a flaw (§8.4).

---

## 2. Scope

**In:** the pair journey (journey §5): install, prepare pad, pair, message, top up, freeze and end a contact. Messages include text, photos, files, voice notes and voice calls. Phones need Android 10 or newer.

**Later:**
- groups and organisations (journey §6);
- QR pad transfer (journey §5.3);
- courier and QKD top-ups (journey §5.5);
- video calls;
- email as an automatic carrier (§9.4);
- release announcements authenticated with pad (main doc §8.5).

**Threat model:** as in main doc §9.1. The attacker can solve NP problems, and records and controls the network, but can't read a phone's storage. Stolen phones and malware are out of scope (journey §5.6).

**Not protected:**
- metadata (§9.5);
- the pad on a stolen or compromised phone;
- forged updates after Day X (§11).

---

## 3. Architecture

| Component | Job | Touches pad bytes |
|---|---|---|
| Entropy | Turns camera noise into this phone's contribution to the next pad (§5) | Writes the contribution |
| Pairing link | Swaps contributions over USB and checks the copy (§6) | Yes |
| Security core | Stores pads, keeps offsets and block ownership, encrypts and authenticates, freezes and wipes (§7, §8) | Yes |
| Transport | Moves packets to and from the relay, or out through other apps (§9) | No |
| Media | Compresses photos; encodes voice notes and calls (§10) | No |
| UI | Chats, pad gauge, reminders | No |
| Relay (self-hosted program) | Stores packets until delivered; forwards live calls (§9) | No |

**Only the first three components touch pad bytes.** Everything else sees only packets and plaintext. A bug elsewhere can leak plaintext on that phone. It can't cause pad reuse or get a forged message accepted.

---

## 4. How we build it

**We write our own app instead of forking luar or ASH.** Forking would not avoid security issues, for three reasons:

- **There's no reviewed code to inherit.** luar is days old and has one developer. ASH has had no commits since April 2026. Neither has been reviewed (survey §6).
- **A fork would keep only the part that's easy to check.** The message authentication and pad bookkeeping are a few hundred lines, which a spec and tests can pin down.
- **The risky parts are new either way.** That means pad generation, the USB link, gigabyte-scale storage and calls. luar's storage, which holds the whole pad in memory, would also have to be replaced.

**What keeps it secure:**

- **A small security core**, kept apart from the UI and network code, that can be reviewed on its own.
- **A written spec with test cases**, before the code exists.
- **Tested implementations of standard building blocks**, not our own versions, for example one-time Poly1305 (§8).
- **Tests for the failures that matter:** pad reuse, a crash mid-send, tampered and replayed packets, running out of pad.
- **An independent security review** before anyone relies on the app.

**Ideas we borrow** (survey §7):

- **entropy-ledger:** the spec style, fixed-size packets, a crash-safe ledger and test vectors.
- **luar:** a text reserve, append-only top-ups, and state saved before sending.
- **GhostLine:** crash-safe writes (temp file, fsync, atomic rename).

The app is written in Kotlin with Android's own APIs, like the prototype. Raw camera access needs native code anyway.

---

## 5. Pad generation

This works as in the prototype ([README](../prototype/entropy-check/README.md)):

- **Setup.** The phone lies on its back on white paper with the torch on, while it charges (journey §5.2). Light is required.
- **Calibration** starts every run:
  - the photon transfer curve;
  - checks for processing such as noise reduction;
  - choosing sample bits from shot noise alone;
  - the credit: half of those bits, or NIST's most-common-value estimate if that is lower.
- **Every frame is checked.** The frame-to-frame noise must match the calibrated curve, and NIST SP 800-90B's repetition count and adaptive proportion tests run on every sample. Failing frames are dropped, and a change in light pauses generation.
- **Toeplitz extraction.** Each block of 4,096 input bits becomes (credited entropy − 128) output bits, within 2⁻⁶⁴ of uniform.
- **The output goes straight into this phone's contribution file** for the next meeting (§6).

**The extractor seed is a fixed random Toeplitz matrix, published with the app,** as commercial quantum random number generators do. It is generated once from physical randomness. The seed may be public: the extractor only needs it to be independent of the camera noise, and the camera can't adapt to it. The prototype instead took its seed from Android's generator, which P = NP makes predictable.

**First real-phone result:** calibration passed, at 2.1 Mbit/s. Generation needs a dark surrounding: light leaking in around the phone made calibration fail.

**Changes from the prototype:**

- **Read the whole sensor**, not a 1,024 × 1,024 patch, as far as the CPU keeps up.
- **A faster extractor.** The prototype's bit-by-bit Toeplitz multiplication is easy to check. A word-parallel or FFT-based version must give the same output, and its tests compare the two.
- **A clear message about light leaks**, such as "light is getting in: cover the phone or dim the room", instead of a bare FAIL.
- **Validation before release:** NIST's full set of estimators on samples from several phone models, and overnight runs.

---

## 6. Pairing and pad transfer

The user's side is in journey §5.3: connect the cable, wait a few minutes, compare a code, name the contact and, the first time, enter the relay address (§9.2).

**Both people contribute.** Before the meeting, each phone generates a contribution the size of the chosen pad. At the meeting, each phone sends its contribution to the other, and both compute pad = contribution A ⊕ contribution B.

- The pad is uniform if either generator was good.
- The XOR happens in place as data arrives, so pairing needs no extra storage.
- The contributions are gone afterwards, overwritten by the pad.
- If pairing fails, only the parts that had started to cross the cable are wiped, since someone else may have seen them. The rest never left the phone and stays prepared for the next try.
- If the two contributions differ in size, the pad is as long as the shorter one.

**USB link.** When the cable goes in, USB-C makes one phone the host. That phone is "A" in the pad layout (§7).

- **The host switches the other phone into Android Open Accessory mode,** and the two exchange data over USB bulk transfers.
- **No other link is used:** no Bluetooth, Wi-Fi, NFC or network (J2).
- **Charge-only cables are caught.** If neither phone sees a data connection, the app asks for a data cable.
- **Transfer time:** journey §7 estimates 4 minutes per direction for 8 GB over USB 2, so about 8 minutes both ways. This hasn't been measured (§13, step 2).

**Copy check (J7).**

1. After the copy, one phone sends a check key over the cable. The key comes from extra camera randomness generated with the contribution and never sent before.
2. Both phones compute a universal hash of the whole pad with that key.
3. Both phones show the hash as a short code for the two people to compare (main doc §9.3).

Because the key is revealed only after the copy, a corrupted or tampered copy can't be made to match.

**What else crosses the cable:**

- **The relay address** (§9.2), including the fingerprint of the relay's certificate. One of the two people enters it; if either phone already uses a relay, the app fills it in.
- **The hedge key,** once the hedge layer exists (§8.4).

Everything else comes from the pad itself: mailbox IDs, access tokens and MAC keys (§7).

**Top-ups (J9) repeat the ceremony.** The new pad becomes a new segment appended to the contact's pad, with new mailbox IDs.

---

## 7. Pad storage

**Pads live in files, not in memory.** Each contact's pad is a set of segment files in the app's private storage, read by offset. A 32 GB pad never sits in RAM, which is the limit of luar's design (survey §6). The app checks free space before generating.

**Segment layout:**

| Part | Size | Used for |
|---|---|---|
| Setup | A few hundred bytes | Mailbox IDs, access tokens, Poly1305 hash keys (§8, §9) |
| Blocks | The rest, in equal blocks: 1,024 of them, or fewer for small pads so each is at least 1 MB | Sending |

**Each block belongs to one direction.**
- At pairing, A owns the first half of the blocks and B the second half.
- A phone sends only from blocks it owns, so the two phones never use the same bytes and never need to coordinate before sending.
- A packet never spans two blocks.

**Unused blocks move to whoever needs them.** If one person sends far more, for example most of the photos, their blocks run out first. Then:
1. When a phone is down to its last tenth of its own blocks, it asks the other phone for more.
2. The other phone hands over half of its unused blocks. It saves them as given away before it sends the authenticated handover packet that names them.
3. The asking phone uses them only after that packet arrives.

So a block is never owned by both phones. If the handover packet is lost, the blocks sit unused until it is resent.

**Reserve (J16).** Each direction's last original block is its reserve. It is never handed over, and it is used only for 256-byte text packets, so the pair can always arrange the next meeting.

**The ledger is crash-safe.** It stores offsets, block ownership and per-packet state, using SQLite with write-ahead logging or temp-file writes. The send offset, and any handover, is saved before the packet leaves (main doc §9.3).

**Erasure.** Used pad bytes are overwritten as soon as a packet is sent, or received and verified. Flash storage can't guarantee that the old bytes are gone (main doc §8.4). Overwriting still removes them from everything short of reading the memory chips directly.

**Freeze (J10)** wipes the contact's remaining pad at once. A frozen pad then can't come back; only a new meeting restores the chat (journey §5.6).

**Ending a contact** works as in journey §5.7. The app sends a final authenticated "closed" packet, then wipes the pad.

**No backups.** Android backup is off, and pads never leave the phone except at meetings (journey §5.6).

---

## 8. Messages

This section summarises the security core. Its spec, [core-spec.md](core-spec.md), gives exact formats and test vectors, modelled on entropy-ledger's (survey §4.1.3).

### 8.1 Packets

**A packet has three parts:**

- **Header,** authenticated but not encrypted: version, segment, direction, offset, size class and an acknowledgement field. Main doc §9.2 lists most of this.
- **Ciphertext:** the payload, padded to its size class and XORed with pad.
- **Tag:** 16 bytes.

**Size classes (J13):**

| Class | Used for | Pad per packet |
|---|---|---|
| 256 B | Text, acknowledgements, handovers and other control messages | 272 B |
| 64 KB | Chunks of photos, files and voice notes; the last chunk is padded | 64 KB + 16 B |
| 160 B | Call audio (§10) | 176 B |

- **Long texts span several 256-byte packets.**
- **The relay can't tell packets of one class apart.** The class itself shows roughly what kind of message a packet carries.

### 8.2 Authentication

**Authentication (J3) is Wegman–Carter with Poly1305.**

- **Two keys.** The hash key comes from the segment's setup bytes, one per direction, and stays the same for the whole segment. Each packet's 16-byte tag mask is fresh pad (main doc §9.2, item 2).
- **Tested code can do the maths.** This is the standard Poly1305-AES construction with pad bytes in place of AES. Tested one-time Poly1305 implementations, such as libsodium's or Bouncy Castle's, compute it directly.
- **Forgery chance:** at most about 2⁻⁹⁰ per attempt, even for the largest packets.
- **Pad cost:** 16 bytes per packet, half of luar's 32. That matters for calls, which send 25 packets a second.

### 8.3 Rules

These follow main doc §9.3 and journey §2.

- **The offset is saved before sending.** The outbox keeps finished packets, so a retransmission is byte-identical and the pad can be erased at once.
- **The receiver works in a fixed order:**
  1. Check the header: right segment and direction, offset inside a block the sender owns, and not seen before, using a replay window.
  2. Verify the tag.
  3. Decrypt, erase the pad and update the state.
- **A packet that fails verification changes nothing.** No pad is erased and no state moves, so junk from the network can't destroy or use up pad. The user sees "A message that failed verification was discarded."
- **No fallback (J5).** When a phone has no blocks left and gets none handed over, only its reserve remains, for text (J16).

**Delivery doesn't depend on the relay.**
- The receiver acknowledges with cumulative acknowledgements, carried in the header of outgoing packets.
- When the receiver has nothing else to send, it sends batched standalone acknowledgements, which keeps their pad cost low.
- The sender keeps each packet until it is acknowledged, and resends it byte-identically if needed (§9.2).

**Pad gauge (J8, J11).**
- It estimates the combined rate of use over the last 30 days against the pad left in both directions.
- It reminds the user when about 6 months and about 1 month of pad remain (journey §5.5).
- It shows the cost before large sends (journey §5.4).

### 8.4 Hedge layer (after the first version)

**A conventional layer under the pad** guards against our own mistakes while P ≠ NP (journey §5.3, main doc §9.2, item 4).

- **How it works.** Before the pad layer, the payload is encrypted with ChaCha20-Poly1305 under a 256-bit hedge key. The nonce comes from segment, direction and offset, so it is never reused. The 16-byte inner tag sits inside the padded payload.
- **Both checks must pass.** A packet is accepted only if both the Wegman–Carter tag and the inner tag verify.
- **The key.** At each pairing and top-up, each phone takes 256 bits from Android's random generator and sends them over the cable, and the hedge key is the XOR of the two. The key deliberately doesn't come from the camera, so a flaw in camera randomness doesn't weaken it.
- **What it protects against:** flaws in camera randomness or pad handling, until Day X. After Day X it adds nothing, and the pad alone carries the security.
- **Cost:** no pad, 16 bytes of each packet's payload, and a little CPU.
- **Introduction.** It comes in the version after the first. Contacts paired earlier get it at their next top-up.

---

## 9. Transport: how messages travel

### 9.1 Why a relay

The pad protects content end to end, so the carrier never affects confidentiality or authenticity. But phones are often offline, and mobile networks usually block incoming connections. So something that is always online has to hold messages until the other phone collects them, and connect calls. That is the relay. Security never depends on it.

### 9.2 The relay

**It is a small self-hosted program.** It runs on any always-on machine with a public address, such as a rented server or a home server with port forwarding. It ships as a single program or container, and the only setup is its address. There is no project-run relay. A person or organisation who hosts one can serve any number of pairs.

**Each pair names its relay at pairing** (§6). A pair can move to another relay at any time with an authenticated "move" packet, for example to its own server when one is set up. If the old relay is already gone, the move packet travels through a fallback carrier (§9.4).
- **For 30 days after a move,** both phones post to and collect from the old relay as well as the new one. So nothing is lost while the other phone hasn't yet received the move packet. Copies nobody needs expire on the old relay.

**What the relay does:**
- It keeps fixed-size packets in mailboxes until they are delivered, and forwards live call audio (§10).
- It has no accounts. It knows only mailbox IDs, packets, times and IP addresses.

**What it can't do:**
- read messages (one-time pad);
- forge or alter them (MAC);
- make a phone reuse pad, because offsets are in the authenticated header and replays are rejected.

**What it can do:**
- drop, delay or replay packets, which acknowledgements, resending and the replay window handle (§8.3);
- log metadata (§9.5).

**Mailboxes:**
- There is one mailbox per direction. Each is named by 16 random bytes from the segment's setup part and renewed at every top-up.
- Using a mailbox also needs a 16-byte access token from the pad. Under P = NP, anyone watching the connection learns the token, so it only keeps out people who aren't watching. The protocol copes with deleted packets anyway.

**Packets are stored only until they are delivered.**
- The recipient's phone tells the relay which packets it has safely stored, and the relay deletes them.
- Packets nobody collects expire after 30 days.
- The sender's phone keeps every packet until the other phone acknowledges it, and posts again any that are still unacknowledged after 30 days. So an expired or deleted packet is never lost.

**Abuse limits:**
- Each mailbox and IP address gets rate and size limits.
- There is no proof-of-work, as luar uses. Puzzles whose answers are easy to check are exactly what an NP solver makes cheap.

**TLS and the relay's fingerprint: a hedge for metadata.** Like the hedge layer (§8.4), this is conventional cryptography that helps only while P ≠ NP, and nothing depends on it afterwards. It protects metadata and the connection to the relay, never content, which the pad protects in any case.
- **TLS** hides mailbox IDs, access tokens and the packets' framing from anyone watching the network. They still see that a phone talks to the relay, when, and how much.
- **The fingerprint makes TLS check the right relay.** The relay makes its own certificate, so no certificate authority vouches for it, and a home server with only an IP address works. Its address therefore ends in the SHA-256 of that certificate (`host:port#fingerprint`, core spec §7.1), and phones accept no other certificate.
- **What the fingerprint stops:** an attacker in the middle of the connection, for example on public Wi-Fi or through a hijacked DNS lookup. Without it, they could read what TLS hides, learn the access tokens and delete stored packets with them, or pose as the relay and quietly swallow packets until the 30-day repost. With it, the phone refuses them and shows the relay as unreachable.
- **How it reaches the phones.** The relay program prints its full address. One person enters it at the first pairing, and it crosses the cable with the pad (§6), so the meeting vouches for the relay too. Nobody has to read or compare it. An address without a fingerprint also works: the phone then trusts the first certificate it sees and keeps it.
- **After Day X** none of this holds. Recorded TLS traffic becomes readable, and an attacker can work out the relay's private key from its certificate and pose as it, fingerprint and all.

### 9.3 Waking the phone

**Android stops background apps from listening, so the app keeps one connection to its relay open** from a foreground service. It asks to be exempted from battery optimisation. New messages arrive at once, and no third party is involved.

Google's push service isn't used: it can only be triggered from a server that holds the project's credentials. That would be a central server, which a self-hosted design doesn't have.

### 9.4 Fallback carriers

**Any packet can be exported as a small file** through Android's share menu, for example by email, another messenger or a USB stick. Opening the file in PNPC imports it. This keeps a pair talking when its relay is blocked or gone, for example to send the "move" packet (J15).

### 9.5 Metadata

**What is visible** to the relay's host, and under P = NP to anyone recording the connection:
- both phones' IP addresses, and that they use a linked pair of mailboxes;
- when packets are sent, how many, and their size classes;
- when calls happen and how long they last.

**What PNPC does about it:**
- fixed-size packets (J13);
- constant-rate call audio (§10);
- no names or phone numbers on the relay;
- new mailbox IDs at every top-up;
- hosting spread across many small relays instead of one central one.

**What it doesn't do:**
- **No cover traffic** (journey §5.4, main doc §8.7).
- **No Tor or VPN.** They are not part of the design: they hide IP addresses from the relay host today, but their encryption breaks under P = NP.

---

## 10. Voice notes and calls

**Voice notes** use Opus at 24 kbit/s (journey §7) and travel like files, in 64 KB chunks.

**Calls** use Opus at a constant 30 kbit/s in 20 ms frames, the encoder Android ships. Each 160-byte packet carries two frames, each with a length byte, so one packet leaves every 40 ms, 25 per second, whether or not anyone speaks.
- **The bit rate is constant.** With a variable bit rate, packet sizes follow the speech and can reveal spoken phrases through encryption (Wright et al., IEEE S&P 2008).
- **Pad cost:** each frame costs 176 bytes of pad with its tag mask, about 16 MB per hour of call in each direction. That is a little above the journey's 14 MB (journey §5.4).

**How a call connects:**
1. A "ring" packet goes through the mailbox.
2. Both phones join a call on the relay under a random call ID. The ID travels inside the ring packet; the relay learns it when the phones join, so it only names the call and isn't secret.
3. The relay forwards packets between the two phones.

Calls always go through the relay. A direct connection would reveal each phone's IP address to the other.

**Lost audio packets aren't resent.** Their pad is spent anyway.

---

## 11. Updates, history and backups

**Updates (journey §5.8).** PNPC doesn't update itself.
- Releases are APK files, built reproducibly so that several people can check that a release matches the source.
- Android checks the APK signature, but under P = NP that signature can be forged. So users should install early, and turn off automatic updates if warning signs appear (main doc §9.6).

**History** is kept by default, and disappearing messages are optional (journey §5.4). It is stored in the app's private storage and is only as safe as the phone (main doc §8.6).

**Backups** are off, and pads leave the phone only at meetings (journey §5.6).

---

## 12. Risks

| Risk | Effect | Mitigation |
|---|---|---|
| Weak camera randomness on some phone models | That phone's contribution is weak | Both people contribute (XOR); calibration refuses bad cameras; NIST tests on many models; later the hedge layer (§8.4) |
| Phone-to-phone USB fails on some phones (no host mode, role problems) | That pair can't pair by cable | Test early (§13, step 2); QR transfer for small pads later |
| A cable with hidden electronics records the transfer | The pad is exposed | Bring your own cable; hardware implants are out of scope, like malware |
| Hours of camera and torch use while charging | Heat, battery wear | Watch temperature, as the prototype already logs it; pause when hot |
| Neither person in a pair can host a relay | They can't message | One relay serves many pairs, so organisations or friends can host for others; the relay is one small program |
| The relay is blocked or its host goes away | Messages stop | Move to another relay; fallback carriers |
| Bugs in our own code | Anything | Small core, spec first, tests, independent review; later the hedge layer |
| Forged updates after Day X | The app is replaced | Install early (§11) |

---

## 13. Plan

1. **Finish validating entropy.** Run NIST's full estimator set on the exported samples, do an overnight run, and test a second phone model.
2. **Prototype the USB link.** Copy 1 GB between two phones over a cable, measure the speed, and test host detection and charge-only cables.
3. **Specify the security core.** Packet format, pad layout, block handover, MAC, ledger and the rules in §8, with test vectors. Then implement it as a Kotlin library with PC tests, including crash, tamper and replay tests.
4. **Build the relay:** mailboxes, delivery and expiry, the call service and rate limits.
5. **Build the first app version:** pairing, text, photos, voice notes, the pad gauge, freeze, and export and import.
6. **Add calls.**
7. **Get an independent review** before anyone relies on the app.
8. **Add the hedge layer** (§8.4) in the next version.
