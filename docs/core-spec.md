# PNPC: core spec

The exact formats and rules of PNPC's security core, relay protocol and pairing, as of PNPC 1 (wire version 1). The [design](design.md) says why; this says what, precisely enough to write a compatible implementation or to review this one. The reference code is `pnpc/core` (Kotlin), and §9's test vectors are checked by `SpecVectorTest`.

All integers are unsigned and big-endian unless stated otherwise. "Pad" means the shared one-time pad of one segment.

## Contents

1. [Sides and segments](#1-sides-and-segments)
2. [Segment layout](#2-segment-layout)
3. [Packets](#3-packets)
4. [Payloads](#4-payloads)
5. [Sending and receiving](#5-sending-and-receiving)
6. [Block handover](#6-block-handover)
7. [Relay protocol](#7-relay-protocol)
8. [Pairing](#8-pairing)
9. [Test vectors](#9-test-vectors)

---

## 1. Sides and segments

- **Two sides, A and B** (direction codes 0 and 1). At the first pairing the phone that is USB host is A. A top-up keeps the roles.
- **A contact's pad is a list of segments,** numbered from 0: one from the first pairing and one per top-up. Each segment is one pad, stored in chunk files, and has its own layout (§2).
- **Pad bytes are used once and then erased** (overwritten and synced). A segment whose pad is all used or wiped is ignored.

## 2. Segment layout

**Setup part:** the first 256 bytes of every segment.

| Offset | Length | Content |
|---:|---:|---|
| 0 | 16 | Mailbox ID for packets from A |
| 16 | 16 | Access token of that mailbox |
| 32 | 16 | Mailbox ID for packets from B |
| 48 | 16 | Access token of that mailbox |
| 64 | 16 | Poly1305 hash key r for packets from A |
| 80 | 16 | Poly1305 hash key r for packets from B |
| 96 | 16 | Contact tag (segment 0 only): identifies the contact at top-ups |
| 112 | 144 | Unused |

**Blocks.** The rest of the segment is cut into equal blocks:

- `count = min(1024, (length − 256) / 1 MiB)`, rounded down to an even number; at least 2.
- `size = (length − 256) / count`, rounded down. Block `i` starts at `256 + i × size`. Any remainder at the end is never used.
- **Owners.** Blocks `0 … count/2 − 1` start out belonging to A, the rest to B. Only a block's owner sends from it. Ownership moves by handover (§6).
- **Reserves.** The last original block of each half (`count/2 − 1` for A, `count − 1` for B) is that side's reserve. It is used only for 256-byte packets, and only after all other blocks are gone (design §7, J16). It is never handed over.

**Examples:** a 96 MiB pad (six 16 MiB chunks) has 94 blocks of about 1.02 MiB; an 8 GiB pad has 1,024 blocks of just under 8 MiB.

## 3. Packets

**Wire format:** `header (22) ‖ ciphertext (payload length) ‖ tag (16)`.

| Offset | Size | Header field |
|---:|---:|---|
| 0 | 1 | Version: 1 |
| 1 | 1 | Class: 0 small, 1 bulk, 2 call |
| 2 | 1 | Direction of the sender: 0 A, 1 B |
| 3 | 1 | Stream: 0 reliable, 1 unreliable |
| 4 | 2 | Segment index |
| 6 | 8 | Offset in the segment of this packet's pad |
| 14 | 4 | Sequence number in this stream |
| 18 | 4 | Acknowledgement: the next reliable sequence number the sender expects from the other side |

**Classes:**

| Class | Payload | Pad used | Bytes on the wire | Streams allowed |
|---|---:|---:|---:|---|
| Small | 256 | 272 | 294 | Both |
| Bulk | 65,536 | 65,552 | 65,574 | Reliable |
| Call | 160 | 176 | 198 | Unreliable |

**Sealing.** Let `k` be the packet's pad: `pad[offset … offset + payload + 16)`.

1. `ciphertext = payload ⊕ k[0 … payload)`.
2. `s = k[payload … payload + 16)`, the tag mask.
3. `r` = the sender direction's hash key from the segment's setup part.
4. `tag = Poly1305(r ‖ s, header ‖ ciphertext)`: one-time Poly1305 exactly as in RFC 8439 §2.5, with the usual clamping of r.

A packet's pad lies entirely inside one block that its sender owns. Within a block, pad is used from the start, packet after packet; when the next packet doesn't fit, the sender erases the block's tail and moves to its next unused block.

## 4. Payloads

**Every payload starts with a type byte and is padded with zeros** to its class. Call packets have no type byte (§4.4).

| Type | Name | Class | Stream |
|---:|---|---|---|
| 0x00 | NOOP | Small | Reliable |
| 0x01 | TEXT | Small | Reliable |
| 0x02 | FILE_HEAD | Small | Reliable |
| 0x03 | FILE_CHUNK | Bulk | Reliable |
| 0x10 | ACK | Small | Unreliable |
| 0x11 | HANDOVER_REQUEST | Small | Reliable |
| 0x12 | HANDOVER | Small | Reliable |
| 0x13 | MOVE_RELAY | Small | Reliable |
| 0x14 | CLOSE | Small | Reliable |
| 0x20 | CALL_RING | Small | Reliable |
| 0x21 | CALL_ACCEPT | Small | Reliable (not sent yet) |
| 0x22 | CALL_END | Small | Reliable |

A receiver ignores unknown types, and payloads that are authentic but malformed.

### 4.1 Text

`[0x01][message ID u64][part u16][parts u16][length u16][UTF-8 bytes]` at offsets 0, 1, 9, 11, 13 and 15.

- At most 241 bytes per part and 64 parts, so 15,424 bytes of UTF-8 per message.
- The receiver joins the parts in order once it has all of them. Message IDs are random 64-bit numbers chosen by the sender.

### 4.2 Files, photos and voice notes

**FILE_HEAD:** `[0x02][message ID u64][kind u8][size u64][chunks u32][duration ms u32][name length u8][name][MIME length u8][MIME]`

- Kind: 1 photo, 2 file, 3 voice note. Name at most 120 bytes, MIME type at most 80, both UTF-8.
- `chunks = max(1, ⌈size / 65,519⌉)`; size at most 4 GiB. A head whose numbers don't fit is malformed.

**FILE_CHUNK:** `[0x03][message ID u64][index u32][length u32][data]` at offsets 0, 1, 9 and 13; at most 65,519 data bytes.

- The head comes first in sequence order, but chunks may arrive before it. The file is complete when the head and every chunk have arrived.

### 4.3 Control

- **ACK:** type only. It carries nothing beyond its header's acknowledgement field.
- **HANDOVER_REQUEST:** type only (§6).
- **HANDOVER:** `[0x12][n u8]`, then n ranges of `[segment u16][first block u16][count u16]`; n ≤ 40.
- **MOVE_RELAY:** `[0x13][length u16][relay address, UTF-8]`, at most 250 bytes, in the form of §7.1.
- **CLOSE:** type only. The sender has ended the contact and wiped its pad. The receiver wipes its own.

### 4.4 Calls

- **CALL_RING, CALL_ACCEPT, CALL_END:** `[type][call ID, 16 bytes][extra u64]`.
  - For a ring, extra is the caller's clock in milliseconds since 1970. The two phones' clocks may differ, so this only rules out stale rings: one more than 10 minutes old is shown as a missed call. A caller who gives up sends CALL_END, which follows the ring and ends it as missed.
  - For an end, extra is the reason: 0 hang-up, 1 declined, 2 busy, 3 no answer.
- **Call audio (call class):** `[length₁ u8][Opus frame₁][length₂ u8][Opus frame₂]`, zero-padded to 160 bytes. Each frame is 20 ms of 48 kHz mono Opus at a constant 30 kbit/s; a length of 0 ends the list. One packet leaves every 40 ms whatever the audio, and silence is sent as an empty packet.

## 5. Sending and receiving

### 5.1 Sending

1. **Reserve.** The sender picks the pad positions and sequence numbers for a batch of up to 64 packets (250 for call audio) and saves them as pending in its ledger before sealing anything.
2. **Seal** each packet (§3). A reliable packet goes into the outbox as a file before its pad is erased, so a resend is byte-identical.
3. **Erase** the used pad, then remove the positions from pending and save.

**Crash recovery.** On restart, a pending reliable position with no outbox file is sealed as a NOOP with the same sequence number, so the receiver's sequence has no gap. Other pending positions are erased unused.

### 5.2 Receiving

The receiver checks in this order and stops at the first failure. A packet that fails changes nothing.

1. **Length** matches a class, and the header's class matches it; version is 1.
2. **Direction** is the other side's; the segment exists and isn't wiped.
3. **The pad range** lies inside one block that the sender owns. A reserve block carries only small packets; bulk packets are only reliable and call packets only unreliable.
4. **Not yet used:** if the range overlaps pad this side has already consumed, the packet is a duplicate. It is dropped, and a reliable one triggers an acknowledgement.
5. **The tag** verifies (§3), compared in constant time.
6. **Decrypt.**
7. **A reliable sequence number already received** makes the packet a duplicate: its pad is marked consumed, and an acknowledgement is triggered.
8. **Accept:** mark the pad consumed and queue it for erasure, record the sequence number, apply the acknowledgement field (§5.3), then handle the payload.

If handling the payload fails because the app can't store it, the receiver reloads its last saved state and leaves the packet on the relay, which delivers it again. After a batch, the receiver saves its state, erases the consumed pad, and saves again; only then does it tell the relay to delete the packets.

### 5.3 Acknowledgements and resending

- **Every packet's header carries a cumulative acknowledgement:** the next reliable sequence number expected. When a side has received reliable packets and sends nothing else within a few seconds, it sends a standalone ACK.
- **On an acknowledgement for `n`,** the sender deletes every reliable outbox packet with a sequence number below `n`. A message counts as delivered when the packet holding its last part is acknowledged. An acknowledgement above anything sent is ignored.
- **Unacknowledged packets** stay in the outbox. They are posted again to every relay in use if still unacknowledged after 30 days. Standalone ACKs are deleted once a relay has stored them.

### 5.4 Ending and freezing

- **End contact:** send CLOSE if pad allows, then wipe every segment. The CLOSE packet is deleted once a relay has stored it.
- **Freeze:** wipe every segment and the outbox at once, without telling the other side (design §7).

## 6. Block handover

**A side asks for blocks** with HANDOVER_REQUEST when all of these hold:

- its unused blocks (owned, not started, not reserve) number at most a tenth of its original blocks, counted over all live segments;
- it sees at least 2 blocks of the other side's that look unused;
- it hasn't asked in the last 6 hours, and no empty handover arrived in the last 24.

**The other side answers** with HANDOVER, giving the newer half (rounded down) of its unused blocks, at most 40 ranges. It records them as the asker's **before** it seals the HANDOVER packet, so it can never send from them.

**The asker checks every block** in the ranges: it exists, isn't a reserve, belongs to the giver, and no pad in it has been consumed. If any check fails it ignores the whole handover; otherwise it takes them all.

## 7. Relay protocol

### 7.1 Connection

- **TLS over TCP,** default port 7443. The relay has a self-signed certificate; phones pin the SHA-256 of its DER encoding.
- **Relay address:** `host:port#fingerprint`, where the fingerprint is 64 hex digits. Without `#…` the phone trusts the first certificate it sees and pins it.
- **Frames:** `[type u8][length u32][payload]`, at most 1 MiB of payload.
- The phone opens with HELLO, and the relay answers WELCOME or ERROR. The relay drops a connection silent for 2.5 minutes and the phone one silent for 90 seconds, so phones send PING every minute.

### 7.2 Messages

| Type | Name | Payload |
|---:|---|---|
| 0x01 | HELLO | `[version u16]`: 1 |
| 0x02 | SUB | `[mailbox 16][token 16]` |
| 0x03 | POST | `[request u32][mailbox 16][token 16][packet]` |
| 0x04 | DONE | `[mailbox 16][token 16][item u64]` |
| 0x05 | CALL_JOIN | `[call ID 16]` |
| 0x06 | CALL_DATA | `[call ID 16][packet]` |
| 0x07 | CALL_LEAVE | `[call ID 16]` |
| 0x08 | PING | Empty |
| 0x81 | WELCOME | `[version u16]` |
| 0x82 | POSTED | `[request u32][status u8]` |
| 0x83 | MSG | `[mailbox 16][item u64][packet]` |
| 0x84 | CALL_READY | `[call ID 16]` |
| 0x85 | CALL_DATA_IN | `[call ID 16][packet]` |
| 0x86 | CALL_GONE | `[call ID 16]` |
| 0x87 | PONG | Empty |
| 0x88 | ERROR | `[code u8][text, UTF-8]`; the relay then closes |
| 0x89 | SUBSCRIBED | `[mailbox 16][status u8]` |

**Status codes:** 0 OK, 1 wrong token, 2 mailbox or relay full, 3 packet too large, 4 slow down.

### 7.3 Rules

- **Mailboxes** are created on first use, and the first token used becomes theirs. A posted packet may be at most 65,574 bytes, the largest PNPC packet.
- **SUB** delivers every stored packet as MSG and then each new one as it arrives. Stored packets are kept until a DONE names them or 30 days pass. A mailbox unused for 90 days is forgotten.
- **Calls:** a call holds at most two connections. When the second joins, both get CALL_READY; CALL_DATA from one arrives at the other as CALL_DATA_IN. When one leaves or disconnects, the other gets CALL_GONE.
- **Limits** (defaults): 4 GiB per mailbox, 100 GiB in all, posting at 16 MB/s sustained with 128 MB bursts per connection, 32 connections per IP address.

### 7.4 Packet files

Packets exported for another carrier (design §9.4): `"PNPCPKT1"`, then records of `[mailbox 16][length u32][packet]`. Importing one is the same as receiving each packet from that mailbox.

## 8. Pairing

### 8.1 The link

- **USB:** the host phone switches the other into Android Open Accessory mode (manufacturer "PNPC", model "PNPC Pairing") and they exchange bulk transfers.
- **Transfers:** `[length u16][flags u8][data]`, at most 16,000 data bytes. Flag bit 0 marks the last transfer of a message. A transfer whose size would be a multiple of 512 gets one extra zero byte.

### 8.2 Messages

| Type | Name | Content |
|---:|---|---|
| 1 | HELLO | See below |
| 2 | DATA | 256 KiB of the sender's contribution |
| 3 | KEY | The 32-byte copy-check key |
| 4 | CONFIRM | Empty: this person says the codes match |
| 5 | ABORT | Reason, UTF-8 |

**HELLO:** `[1]["PNPC"][version u16][chunks u32][chunk size u64][has key u8][role u8][top-up u8][contact tag 16][relay length u16][relay address]` at offsets 0, 1, 5, 7, 11, 19, 20, 21, 22, 38 and 40.

### 8.3 The ceremony

1. **Both send HELLO.** They check: same version and chunk size; different roles; both adding a contact or both topping up the same contact (equal tags). For a new contact the relay is the one entered on either phone, the host's if both entered one; if neither did, pairing fails.
2. **Size:** `k = min(own ready chunks, other's ready chunks)`, at least 1. Each phone uses the last k chunks of its prepared pad.
3. **Copy:** piece by piece, each phone sends its own piece as DATA and receives the other's. Both compute `pad = own ⊕ other's` and overwrite their own piece with it, so both end with the same pad.
4. **Key:** the copy-check key comes from the host if it holds one, otherwise from the other phone. Each phone sets aside the first 32 random bytes it prepares as its key, never as pad, and sets aside a new one after giving it away. The holder sends it as KEY and then deletes it.
5. **Code:** each phone computes `Poly1305(key, whole pad)`. The code is the first 5 bytes of the result read as a big-endian number, modulo 10⁸, shown as two groups of four digits.
6. **Confirm:** each person compares the codes. Both phones must send CONFIRM; any ABORT, error or timeout wipes the new pad on both.

If the ceremony fails, each phone wipes every chunk it had started to send, and keeps the chunks it never sent as prepared pad. Before reading a chunk's first piece, it records the chunk's name in a lock file and syncs it. After a crash, it wipes the chunks the lock names.
7. **Install:** the pad becomes segment 0 of a new contact, or the next segment of the topped-up contact.

A wrong code means the copy is damaged or someone interfered. The key is revealed only after the copy, so a device in the cable can't fake matching pads: it would have to guess the key's effect (design §6).

## 9. Test vectors

### 9.1 Poly1305

RFC 8439 §2.5.2: key `85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b`, message "Cryptographic Forum Research Group", tag `a8061dc1305136c6c22b8baf0c0127a9`.

### 9.2 A first text packet

Inputs:
- **Pad:** 4 MiB (4,194,304 bytes) with `pad[i] = (167 × i + 13) mod 256`. A fixed pattern for testing only: never a real pad.
- **Layout:** blocks of at least 128 KiB (a test setting; real pads use 1 MiB). Side A sends.
- **Message:** text `"hi"` with message ID 1, as the first packet: segment 0, offset 256, sequence 0, acknowledgement 0.

Results:

| Item | Value |
|---|---|
| Mailbox from A | `0db45b02a950f79e45ec933ae1882fd6` |
| Mailbox from B | `ed943be28930d77e25cc731ac1680fb6` |
| r for A | `cd741bc26910b75e05ac53faa148ef96` |
| Header | `01000000000000000000000001000000000000000000` |
| Tag | `b4c5e4c7be3169442f363d8167fdad91` |
| Whole packet (294 bytes), SHA-256 | `43c53cfa317307cecaf292047194dc30ecd6153d5a9fa3a121001b341d3270d9` |

### 9.3 Copy check

The same 4 MiB pad, with key bytes `00 01 02 … 1f`: Poly1305 result `b9e8f2dd0ee3306b521ee9685cc437cb`, code **7718 0174**.
