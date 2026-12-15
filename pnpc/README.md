# PNPC

A messenger whose messages stay secret even if P = NP: one-time pads made from camera noise, exchanged in person by USB cable, and authenticated with Wegman–Carter MACs. Why and how: [design](../docs/design.md); exact formats: [core spec](../docs/core-spec.md).

Version 1 has everything in the design's scope (design §2) except QR pairing and the hedge layer:

- preparing pad from camera noise, and pairing or topping up by USB cable;
- texts, photos, files, voice notes and voice calls;
- the pad gauge and reminders, freezing a contact, ending a contact;
- moving to another relay, and carrying packets in a file when no relay works;
- a self-hosted relay.

## Layout

| Folder | What |
|---|---|
| `core` | The security core: pad layout, packets, MAC, ledger, pairing protocol, relay client. Plain Kotlin/JVM with tests. |
| `relay` | The relay program. |
| `app` | The Android app (Android 10 and later). |

## Building

You need JDK 17 and the Android SDK (platform 36).

```powershell
./gradlew :core:test :relay:test
```

```powershell
./gradlew :relay:relayJar :app:assembleRelease
```

- The relay is `relay/build/dist/pnpc-relay-<version>.jar`: one file, Java 17 or later.
- The app is in `app/build/outputs/apk/release/`. Android won't install it until it is signed (see below).
- Debug builds (`:app:assembleDebug`) add two test aids that release builds don't contain: test pad from Android's random generator, and pairing over the network for emulators. Never use them for real contacts.

### Versions

PNPC uses [semantic versioning](https://semver.org). The version is set in one place, `pnpcVersion` in `gradle.properties`, and every update raises at least its last number. The app's versionCode is derived from it (1.2.3 becomes 10203), so Android accepts each release as an update. `java -jar pnpc-relay.jar --version` prints the relay's.

### Signing

**Two ways to sign the release APK:**
- Put a `keystore.properties` next to this file with `storeFile`, `storePassword`, `keyAlias` and `keyPassword`, and the build signs it.
- Or sign the unsigned APK afterwards: `apksigner sign --ks <key file> --out pnpc.apk app-release-unsigned.apk`.

**Any key works,** including the Android SDK's debug key (`~/.android/debug.keystore`, alias `androiddebugkey`, password `android`). A key of your own, made with `keytool -genkeypair -keystore pnpc-release.jks -alias pnpc -keyalg RSA -keysize 4096 -validity 10000`, differs in three ways:

- **Updates.** Android installs an update only if it is signed with the same key. Switching to another key means uninstalling PNPC, which deletes all pads and contacts. So pick the key before pairing real contacts, and keep a copy if you may want to update.
- **Who else can use it.** Someone who has a copy of the key, and can get their own build installed on your phone, can replace PNPC with a build that reads the pads. The debug key's password is public, and it also signs debug builds, so with it a debug build can install over the release app and keep its data. Your own key can have a real password and be kept offline.
- **Keeping it.** The SDK makes the debug key automatically and quietly makes a new one if the file is gone, for example on another computer.

Under P = NP, signatures can be forged anyway, so none of this protects the app after Day X (design §11).

## Running a relay

Each pair of users needs a relay that one of them, a friend or an organisation runs (design §9.2). Any always-on machine with a public address works, for example a small rented server, or a home server with the port forwarded.

Copy the relay jar to the machine as `pnpc-relay.jar`, so updating it means replacing one file, and start it:

```powershell
java -jar pnpc-relay.jar --name relay.example.org
```

- It prints the address to enter in PNPC, such as `relay.example.org:7443#3f2a…`. The part after `#` is the fingerprint of the relay's certificate, which phones check.
- Open TCP port 7443, or choose another with `--port`.
- Data lives in `./pnpc-relay-data`, or in the folder given with `--data`: the stored packets and the relay's key. Keep the folder: a new key means a new fingerprint, and phones will refuse the relay until they get the new address.
- Other options: `--mailbox-mb`, `--total-gb`, `--expire-days`, `--bind`; see `--help`.

To keep it running on Linux, a systemd unit such as:

```ini
[Unit]
Description=PNPC relay
After=network-online.target

[Service]
ExecStart=/usr/bin/java -jar /opt/pnpc/pnpc-relay.jar --name relay.example.org --data /var/lib/pnpc-relay
User=pnpc
Restart=always

[Install]
WantedBy=multi-user.target
```

**What the relay sees:** IP addresses, mailbox IDs, packet times and size classes, and call times (design §9.5). Never message content.

## Using the app

1. **Install** the APK and allow notifications. In Settings, allow background use, so messages arrive without delay.
2. **Prepare pad** before a meeting: lay the phone on its back on white paper, plugged in, in a dim room, for example overnight. The size presets are 100 MB (text only), 8 GB and 32 GB.
3. **Add contact in person:** open the screen on both phones and connect them with a USB-C data cable. One of you enters the relay address. Compare the check codes, then name the contact.
4. **Top up** from the contact's page the same way, before the pad runs out. The app reminds you at about six months and one month left.

## Limits of this version

- **USB pairing hasn't been tried on real phones yet.** The pairing protocol is tested in code and was tested between emulators over the network, but the USB accessory link needs two real phones and a data cable. Try it before relying on it.
- **Making pad needs a camera that delivers raw sensor data with manual exposure,** and both phones must prepare pad: the pad is as long as the smaller of the two contributions (design §6). The camera check was tested on one phone.
- **Calls always go through the relay,** at a constant 30 kbit/s, using about 16 MB of pad an hour in each direction.
- **After a relay move,** both phones post to both relays for 30 days, so packets sent during the move aren't lost. Unneeded copies expire on the old relay.
- **Not in this version:** QR pairing by camera, the hedge layer, groups, video calls (design §2).
