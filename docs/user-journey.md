# PNPC: the ideal user journey

*Written 2026-12-14. Builds on [cryptography-if-p-equals-np.md](cryptography-if-p-equals-np.md) ("the main doc") and [post-np-messengers-survey.md](post-np-messengers-survey.md) ("the survey").*

This doc describes how using PNPC should feel, from installing it to the day P = NP becomes real. It doesn't assume any particular implementation: it sets the bar that our own build, or an adapted existing project, has to meet. §8 turns it into a checklist for that comparison.

---

## Contents

1. [Summary](#1-summary)
2. [Principles](#2-principles)
3. [Who it's for](#3-who-its-for)
4. [The journey at a glance](#4-the-journey-at-a-glance)
5. [Stage by stage](#5-stage-by-stage)
6. [Groups and organisations](#6-groups-and-organisations)
7. [Pad budget reference](#7-pad-budget-reference)
8. [Checklist for judging existing projects](#8-checklist-for-judging-existing-projects)

---

## 1. Summary

- **One meeting is the whole setup.** Two people meet, connect their phones with a cable for a few minutes, compare a short code, and from then on chat as in any other messenger. The meeting replaces accounts, passwords, key fingerprints and safety numbers.
- **After that it feels like a normal messenger, plus a pad gauge.** Each contact shows how long the shared pad lasts at the current rate of use, and the app reminds both people to meet again before it runs out.
- **There is only one security level.** No fallback, no "less secure" mode, no settings to get wrong. When the pad runs out, the chat pauses until the next meeting; a small reserve stays for arranging it.
- **Nothing changes on "Day X".** PNPC is information-theoretically secure from the first message, so users don't need to notice when, or whether, P = NP is found. That matters because in scenario C nobody announces it (main doc §2.2). The weak spot is software updates, which become forgeable, so users should install early (§5.1, §5.8).
- **The budget works for text, photos and voice, not for video.** Heavy use with one contact (text, photos, voice notes, 30 minutes of calls a day) needs about 4 GB a year, so a 32 GB pad lasts about 8 years. Thirty minutes of video a day would need about 120 GB a year.
- **Pad size is the user's trade-off.** A larger pad means fewer meetings; a smaller one limits what a lost phone exposes. Device theft itself is outside the threat model (§5.6).
- **The messaging itself is the easy part.** The hard parts, people who can't meet and groups, are left for later (§6).

---

## 2. Principles

1. **The meeting is the root of trust.** Every secure step traces back to a physical meeting (or, later, a QKD terminal). No message relies on public-key cryptography, certificate authorities or app-store signatures for its confidentiality or authenticity. (Installing the app does; see §5.1.)
2. **No crypto knowledge needed.** Users deal with people and meetings, not keys, algorithms or fingerprints. (The relay address contains a fingerprint, but nobody needs to read or compare it; see §5.3.)
3. **One security level.** A message is either protected by the pad and an information-theoretic MAC, or it isn't sent (main doc §9.3).
4. **Pad is a visible, budgeted resource**, like battery charge or prepaid data. Expensive actions show their cost before they happen.
5. **Failures are safe.** A crash never causes pad reuse, tampered messages are dropped and reported, and contacts can freeze the pad of a lost phone.
6. **Usable today.** Everything works now, while P ≠ NP, so people have pads in place before any algorithm appears.
7. **Any carrier.** Ciphertext can travel over a self-hosted relay, other messengers, email, SMS or radio. Security never depends on the carrier.

---

## 3. Who it's for

| Persona | Situation | Needs |
|---|---|---|
| **Pair** (primary) | Two people who meet at least occasionally: family, partners, lawyer and client, journalist and source | Text, photos, voice notes, calls; months or years between meetings |
| **Small group** (later) | Up to about 10 people who can gather in one place: a board, a team, a family | Group chat in which everyone reads everything |
| **Organisation** (later) | Many members who don't all meet each other: a company, NGO or newsroom | A central desk that issues pads; introductions between members |

§5 covers the pair, which is the core journey. Groups and organisations are later additions (§6).

---

## 4. The journey at a glance

| Stage | What the user does | Time | How often |
|---|---|---|---|
| [5.1 Install](#51-install) | Install the app | Minutes | Once per device |
| [5.2 Prepare pad](#52-prepare-pad-material) | Lay the phone on its back on white paper while it charges, for example overnight, and let it generate random data | Hours, unattended | Before each meeting |
| [5.3 Pair in person](#53-pair-in-person) | Connect phones by cable, compare a short code, name the contact | About 5 minutes | Once per contact, then per top-up |
| [5.4 Message](#54-everyday-messaging) | Chat, share photos and voice notes, make calls | — | Daily |
| [5.5 Top up](#55-pad-gauge-top-up-and-running-out) | Get a reminder, meet again | About 5 minutes | Every few years for heavy users |
| [5.6 Lose a device](#56-lost-or-stolen-device) | Tell your contacts; they tap "Freeze" | Minutes | Rare |
| [5.7 End a contact](#57-ending-a-contact) | Delete the contact; both pads are wiped | Seconds | Rare |
| [5.8 Day X](#58-day-x-when-p--np-arrives) | Nothing | — | — |

---

## 5. Stage by stage

### 5.1 Install

**The user** installs PNPC on their Android phone. No extra hardware is needed. No account, phone number or email address is needed: identity comes from the meeting. Each person uses PNPC on one phone only; a new phone means meeting each contact again (§5.6).

**Android only.** PNPC supports Android phones, not iPhones, for two reasons:

- **Pad transfer needs a USB link.** iPhone apps can't open their own data link over a USB cable unless the other device is an accessory certified under Apple's MFi programme ([Apple developer forums](https://developer.apple.com/forums/thread/756763)). Android phones can link directly, with one acting as USB host.
- **Apple controls every install.** iPhones only run apps that Apple has signed: from the App Store, or in the EU from alternative marketplaces that still need Apple's notarisation. Android can install the app from a file.

**Install early.** Downloads are protected only by signatures, which a P = NP attacker can forge. An app installed before any algorithm exists is safe; one downloaded afterwards may not be. Because scenario C would never be announced, earlier is better.

### 5.2 Prepare pad material

**The user** taps "Prepare for a meeting" and picks a size, then lays the phone on its back, screen up, on a sheet of white paper while it charges, and taps Start where it lies. The rear camera and torch then face the paper, so almost no torch light escapes into the room, and the screen dims to black. The app shows how long generation will take.

**Proposed size presets** (usage assumptions in §7):

| Preset | Size | Lasts with one contact |
|---|---|---|
| Text only | 100 MB | About 11 years at 100 messages a day |
| Everyday | 8 GB | About 2 years of heavy use, or decades of light use |
| Long haul | 32 GB | About 8 years of heavy use |

**Size is a trade-off the pair makes.** A larger pad means fewer meetings, but a lost or copied phone exposes more future messages. A smaller pad limits that exposure but means meeting more often. Pairs can also pick a custom size, and the app shows how long it will last at their expected usage.

**Behind the scenes:**

- **Physical entropy from the camera.** Pad bits come from noise in the phone's camera sensor. Modern sensors are sensitive enough to pick up photon shot noise, a quantum effect ([Sanguinetti et al. 2014](https://arxiv.org/abs/1405.0435)). The raw sensor data goes through health tests and an information-theoretic extractor (main doc §8.3). This differs from the photo-based tools in the survey, which took bits from ordinary photos without a proven extractor (survey §4.1.4, §4.1.8). Pad bits never come from the operating system's random generator. That mistake sank several "one-time pad" apps (survey §5).
- **Light is required.** The paper scatters torch light into the lens, even where it touches the lens, much as heart-rate apps see a bright image through a fingertip covering both camera and torch. That light makes photon shot noise the main noise in each frame, and its physics can be checked on the phone: pixel variance must rise in step with brightness. In darkness, most of the remaining noise comes from the sensor's electronics, and the app can't check how much of that is truly random, so it doesn't generate in the dark. If the light changes during the night, for example because the phone was moved or the torch cut out, health tests pause generation until it's back. How well this works depends on how close each phone's torch is to its lens, which still needs testing on real phones.
- **Both people contribute.** Each person brings their own random data, and the shared pad is the XOR of both. It is uniform as long as *either* generator was good, so a weak or broken generator on one side does no harm. That matters more with phone cameras, whose quality varies by model. (This doesn't protect against a compromised phone, which can leak the pad anyway.)
- **Generation speed sets the wait.** Published estimates for a phone camera range from about 1 Mbit/s to a few Mbit/s of good randomness ([Sanguinetti et al. 2014](https://arxiv.org/abs/1405.0435) and its press coverage). At 1 Mbit/s, the text-only pad takes about 13 minutes, 8 GB about 18 hours and 32 GB about 3 days. At 3 Mbit/s, 8 GB fits in one night. Real rates, and whether phones tolerate hours of camera and torch use while charging, still need measuring.

### 5.3 Pair in person

**The user:**

1. Both open "Add contact in person" and connect their phones with a USB-C data cable.
2. A progress bar runs for a few minutes (§7).
3. Both screens show the same short check code. They compare it and confirm.
4. Each names the other. The first time, one of them also enters the address of the relay they will use (§5.4).
5. The chat opens.

**Never over radio.** The pad never travels over Bluetooth, Wi-Fi Direct, NFC or the internet. Radio can be recorded, and anything protected by computational encryption can be decrypted later (survey §4.2.1, the Zendo failure).

**Possible addition: QR codes.** This isn't part of the core journey. If no cable is at hand, the phones could transfer a text-only starter pad as animated QR codes, screen to camera. At tens of KB per second, about 10 MB (some 40,000 messages) takes roughly 5 minutes. Anyone filming the screens, including a security camera, would capture the pad, so this only works out of sight.

**Behind the scenes:**

- **Pad layout.** The pad is cut into blocks, and each block belongs to one direction (A→B or B→A), so the two phones never use the same bytes. Each direction starts with half. A phone that runs low gets unused blocks handed over by the other, so no pad sits idle while one person sends more. Each direction keeps its last block as a reserve for text (§5.5, main doc §9.2).
- **Copy check.** The check code is a universal hash of the pad, with a key chosen after the copy, so both sides know they hold identical pads (main doc §9.3).
- **Cable check.** One phone acts as USB host. Many USB-C cables only carry power, so the app detects a charge-only cable and asks for a data cable. The phone-to-phone cable link still needs testing on real phones.
- **The relay is the only setting.** Its address crosses the cable with the pad. Mailbox names, MAC keys and masks come from the pad itself.
- **The relay's fingerprint.** The address ends in a fingerprint of the relay's certificate, so the phones connect only to that relay and not to an impostor on the network. It's a hedge for metadata, like TLS itself: it only helps while P ≠ NP, and content never depends on it. Whoever runs the relay gets the full address from the relay program, and one person pastes it in once at the first pairing.
- **Hedge key (after the first version).** Each phone also sends 256 bits from Android's random generator, and the XOR of the two is the key for a conventional ChaCha20-Poly1305 layer under the pad (main doc §9.2, item 4). It does nothing under P = NP, but while P ≠ NP it keeps messages safe if the pad turns out to be flawed, for example through weak camera randomness or a pad-handling bug. Contacts paired with the first version get it at their next top-up.

### 5.4 Everyday messaging

**The user** sees a normal chat app: text, photos, voice notes, files and voice calls. The differences:

- **A pad gauge per contact**, for example "about 3 years 4 months left at your current usage".
- **Cost before expensive sends.** For example: "This 40 MB video uses 1% of your pad with Alice. Send, compress or cancel?" Photos are compressed by default.
- **Calls are budgeted.** Voice uses about 14 MB per hour at 32 kbit/s. Video calls are off by default; turning them on shows the cost, about 0.7 GB per hour at 1.5 Mbit/s.
- **Tampering is visible but harmless.** A message that fails verification is dropped, and the user sees only "A message that failed verification was discarded", never its content.

**Behind the scenes:**

- **Encryption:** one-time pad and an information-theoretic MAC on every message. The pad offset is saved before sending, and retransmissions are byte-identical (main doc §9.2–9.3). Used pad is erased once a message is processed.
- **Fixed sizes:** messages are padded to a few fixed sizes to hide their length. This costs some pad.
- **Transport:** a store-and-forward relay hosted by one of the pair, a friend or their organisation. PNPC doesn't run one. The app keeps a connection to the relay open, so no push service is involved. A pair can move to another relay at any time, and any other carrier works too, because security is inside the message.
- **Metadata:** the relay sees who talks to whom, when and how much, and under P = NP so does anyone recording the connection. Cover traffic would hide it, but costs bandwidth and battery all the time, so PNPC doesn't use it (main doc §8.7).
- **History:** saved chat history is only as safe as the phone, because encryption at rest with a short key does not survive P = NP (main doc §8.6). History is kept by default, and users can turn on disappearing messages.

### 5.5 Pad gauge, top-up and running out

**The user:**

- **Gets reminders.** "Plan a meeting with Alice" appears when about 6 months and about 1 month of pad remain at current usage.
- **Tops up by meeting again.** It's the same ceremony as pairing, and the new pad is appended to what's left.
- **Sees sending stop when the pad runs out**, with a clear explanation. A small reserve stays available, only for messages that arrange the next meeting.

The app never offers an "insecure for now" mode. Zendo's silent fallback to AES is the cautionary example (survey §5).

**Other refill routes for later:**

- **Courier:** a sealed, tamper-evident microSD card. This is weaker, because a courier could copy it unnoticed, so the app labels pad delivered this way.
- **QKD terminals** ("quantum ATMs") if that infrastructure ever reaches the public (survey §4.3.6).
- **Introductions through mutual contacts or desks** (§6), suitable for text-volume pads.

### 5.6 Lost or stolen device

Device theft is outside PNPC's threat model, like any other endpoint compromise (main doc §9.1). Whoever holds the pad can read future messages and impersonate the owner, and under P = NP nothing stored on a phone can be protected by encryption. The physical alternatives (a tamper-resistant pad token, or splitting the pad across the phone and a stick at home) cost more than they are worth for most users. A conversation is only as safe as both phones in it.

PNPC keeps three cheap measures:

**Pad size limits the damage.** A phone only ever holds the pad chosen at the last meeting (§5.2). This matters most when a phone is copied without its owner noticing, for example at a border, so nobody knows to freeze the pad.

**Freeze.** If a contact tells you they lost their phone, in person, by phone call or any other way you trust, you tap "Freeze" on that contact. Their pad stops working in both directions: you can't send on it, and your app rejects anything that arrives on it, so whoever has the phone can neither read new messages nor write as them. A frozen pad can't be unfrozen in the app; only a new meeting restores the chat. That way a message from the lost phone saying "I found it" can't undo the freeze. There is nothing to write down. The trade-off is that someone could trick a contact into freezing you, which pauses that chat until you meet. That costs availability, never confidentiality.

**Recover.** There are no backups of pads, in the cloud or offline: a backup is a second copy of the most sensitive thing the user owns, and PNPC is emergency software rather than a daily driver. A new phone means meeting each contact again.

### 5.7 Ending a contact

- **Either side can delete the contact.** Their copy of the pad is wiped, and a final authenticated "closed" message tells the other side to wipe too. Neither side can prove the other really deleted it.
- **Erasure on flash storage can't be verified** (main doc §8.4).

### 5.8 Day X: when P = NP arrives

**The user** notices nothing in their chats, and ideally doesn't need to know.

**What changes underneath:**

- **Content stays safe**, including recorded past traffic, as long as no pad was stolen.
- **Updates are the weak spot, and we accept it.** App and operating-system updates are authorised by signatures, which a P = NP attacker can forge, and a forged update could read the pad directly. There is no practical fix for most users, so PNPC relies on early installation (§5.1). If a credible early-warning signal appears (main doc §9.6), users should turn off automatic updates.
- **Metadata becomes visible.** The relay's TLS connection is readable, and its fingerprint no longer stops someone posing as the relay. So network recorders and impostors see metadata, though never content.

---

## 6. Groups and organisations

Neither is part of the core journey, which covers pairs only. Both are possible later additions.

### 6.1 Small groups

There are two ways group chat could work:

- **Shared group pad.** Everyone meets in one room, and one phone transfers the group pad by cable to each member in turn. Each member sends from their own slice of the pad, so two members never encrypt with the same bytes. Jericho Comms does this (survey §4.1.4); GhostLine's single shared offset shows what goes wrong without it (survey §4.1.5). A one-time pad can't shut someone out of pad they already hold, so removing a member needs a new meeting without them.
- **Pairwise sending.** Each group message goes separately over each member's own pairwise pad. Removal is instant, but every member must have paired with every other, and each message costs pad once per recipient.

### 6.2 Organisations

- **A central "pad desk" pairs with each member at onboarding**, much like issuing a badge.
- **Members who never met can be introduced.** The app splits a fresh pad into shares and routes them through several independent desks or mutual contacts. The pad stays secret unless *all* routes collude (main doc §8.2; DSKE works this way, survey §4.4.1). Each route spends twice the introduced pad from its own budget, so introductions suit text-volume pads, topped up in person later.

---

## 7. Pad budget reference

Our assumptions for one contact pair. These differ from the mix in main doc §8.4, which includes email and an hour of voice a day.

| Usage | Per day | Per year |
|---|---|---|
| 100 text messages (250 B each, padded) | 25 KB | 9 MB |
| 10 photos (300 KB each, compressed) | 3 MB | 1.1 GB |
| 5 minutes of voice notes (24 kbit/s) | 0.9 MB | 0.33 GB |
| 30 minutes of voice calls (32 kbit/s) | 7.2 MB | 2.6 GB |
| **Heavy use: all of the above** | **11 MB** | **4.1 GB** |
| Light use: 30 messages and 2 photos | 0.6 MB | 0.22 GB |
| 30 minutes of video calls (1.5 Mbit/s) | 340 MB | 123 GB |

Time to generate and copy pad:

| Task | 1 GB | 8 GB | 32 GB |
|---|---|---|---|
| Generate at 1 Mbit/s (conservative phone-camera estimate) | 2.2 h | 18 h | 71 h |
| Generate at 3 Mbit/s (optimistic phone-camera estimate) | 44 min | 6 h | 24 h |
| Copy over USB 2 (about 35 MB/s) | 0.5 min | 4 min | 15 min |
| Copy over USB 3 (about 300 MB/s) | 3 s | 27 s | 1.8 min |
| Animated QR codes, if added (about 30 KB/s) | 9 h | 3 days | 12 days |

Copy times are per direction. Because both people contribute entropy (§5.2), each sends their full contribution to the other, which doubles the copy time. Real phone-to-phone throughput hasn't been measured yet.

---

## 8. Checklist for judging existing projects

Survey §6 scores the two closest projects, luar and ASH, against this checklist. Use it for any other candidate too (survey §3).

- **Must:** without it, the journey isn't post-NP secure.
- **Should:** without it, the journey works but is notably worse.
- **Could:** nice to have.

| # | Requirement | Priority | Stage |
|---|---|---|---|
| J1 | Pad bits only from physical entropy with an information-theoretic extractor; never the OS random generator, never stretched | Must | 5.2 |
| J2 | Pad moves only by cable or QR code at a meeting; never radio or network | Must | 5.3 |
| J3 | One-time pad plus information-theoretic MAC on every message; failed messages are dropped | Must | 5.4 |
| J4 | No pad reuse: separate direction streams or per-sender allocations, offsets saved before sending | Must | 5.3, 5.4, 6.1 |
| J5 | No computational fallback when the pad runs out | Must | 5.5 |
| J6 | No account; identity comes from in-person pairing | Should | 5.1, 5.3 |
| J7 | Copy check code at pairing | Should | 5.3 |
| J8 | Pad gauge, cost preview and top-up reminders | Should | 5.4, 5.5 |
| J9 | Top-ups append to the existing pad | Should | 5.5 |
| J10 | Contacts can freeze a lost phone's pad by hand, undone only by a new meeting | Should | 5.6 |
| J11 | Pad size chosen per meeting, with an estimate of how long it lasts | Should | 5.2 |
| J12 | Works on an Android phone, including voice notes and calls | Should | 5.4 |
| J13 | Fixed-size messages | Should | 5.4 |
| J14 | Both people contribute entropy | Could | 5.2 |
| J15 | Works over any carrier | Could | 5.4 |
| J16 | Reserve pad for arranging the next meeting | Could | 5.5 |
| J17 | Group chat with member removal | Could | 6.1 |
| J18 | Introductions through desks or mutual contacts | Could | 6.2 |
