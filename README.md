# PNPC: the Post-NP Communication Channel

An Android messenger whose messages stay secret and authentic even if P = NP and someone has a fast algorithm for NP problems.

If that algorithm exists, nearly all cryptography in use breaks: public-key encryption, signatures, ciphers such as AES, hash functions, and post-quantum cryptography too. Traffic recorded today becomes readable. What survives is security that rests on no computational assumption at all ([why](docs/cryptography-if-p-equals-np.md)). PNPC uses only that:

- **One-time pads for secrecy.** Every message is encrypted with random bytes that are used once and then deleted.
- **Wegman–Carter MACs for authenticity.** Each message carries a tag (Poly1305, keyed with pad bytes) that nobody can forge without the pad.
- **Pads made from camera noise and exchanged in person.** Nothing secret ever crosses the network.

> **Status: experimental.** PNPC hasn't been reviewed by anyone outside the project and has been tried on very few phones. Version 1 also lacks the planned hedge layer, conventional encryption under the pad, so a flaw in its randomness or pad code would expose messages even today. Don't rely on it for anything that matters yet. See [Limits of this version](pnpc/README.md#limits-of-this-version).

## How it works

1. **Prepare pad.** Before a meeting, each phone lies on its back on white paper, plugged in, with the torch on, for example overnight. It turns the photon shot noise in its camera sensor into random bytes. First it checks that the noise behaves like shot noise, and it refuses cameras whose raw data looks processed.
2. **Pair in person.** Two people connect their phones with a USB-C data cable. Each phone sends its random bytes to the other, and the shared pad combines both, so it stays secret as long as either phone's randomness is good. They compare a short code to confirm the copy, then name the contact.
3. **Chat.** Texts, photos, files, voice notes and voice calls go through a small relay that one of the pair, a friend or an organisation runs. The relay stores fixed-size packets until they are collected. It can't read or forge them.
4. **Top up.** Each contact shows how long its pad lasts. Before it runs out, the two meet and plug in again.

**How long a pad lasts:** heavy use with one contact (100 texts, 10 photos, 5 minutes of voice notes and 30 minutes of calls a day) needs about 4 GB a year, so a 32 GB pad lasts about 8 years. Video would need about 120 GB a year, so PNPC has no video calls.

## What it doesn't protect

- **Metadata.** The relay's host, and under P = NP anyone recording the connection, sees IP addresses, when packets are sent, how many and their size classes, and when calls happen. Never content.
- **A stolen or compromised phone.** Whoever has the pad can read new messages and write as its owner. When a contact says their phone is gone, freeze them.
- **Updates once P = NP is solved.** Android trusts APK signatures, which could then be forged. Install early.

## Repository

| Folder | What |
|---|---|
| [`docs`](docs) | The research and design behind PNPC. |
| [`pnpc`](pnpc) | The app, the relay and the security core. [Its README](pnpc/README.md) covers building, signing, running a relay and using the app. |
| [`prototype/entropy-check`](prototype/entropy-check) | The measurement app that first tested whether phone cameras make good enough randomness. |

The docs, in reading order:

1. [Cryptography if P = NP](docs/cryptography-if-p-equals-np.md): what breaks, what survives, and why.
2. [Post-NP messengers](docs/post-np-messengers-survey.md): existing projects, judged against those findings.
3. [User journey](docs/user-journey.md): how using PNPC should feel.
4. [Design](docs/design.md): the decisions behind the app and relay.
5. [Core spec](docs/core-spec.md): exact formats, enough to write a compatible implementation.

## Building

You need JDK 17 and the Android SDK. The commands are in [pnpc/README.md](pnpc/README.md).

## License

PNPC is free software under version 3 of the GNU General Public License ([LICENSE](LICENSE)). Anyone may use, change and sell it, but whoever hands out a changed version must give its source, under the same license, to everyone who gets it.
