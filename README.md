<div align="center">

# btc-offgrid 📡

**Send a signed bitcoin transaction with no internet, by radio.**

*No internet here. Internet somewhere else. A radio in between.*

[How it works](#how-it-works) &nbsp;·&nbsp;
[What you need](#what-you-need) &nbsp;·&nbsp;
[Get started](#get-started) &nbsp;·&nbsp;
[Tested so far](#tested-so-far) &nbsp;·&nbsp;
[Roadmap](#roadmap)

</div>

> [!CAUTION]
> **Early test software.** It has worked on real radios once. Do not trust it
> with meaningful funds yet.

## How it works

Your phone scans the signed transaction from your signing device and hands it
to a small [Meshtastic](https://meshtastic.org) radio by Bluetooth. The radio
sends it to a second radio, paired by Bluetooth with a phone that does have
internet: the **exit**. The exit broadcasts it and answers with the transaction id.

```mermaid
flowchart LR
  S[Signing device] -- QR --> P[Phone with no internet]
  P -- Bluetooth --> R1((Radio))
  R1 -. LoRa radio .-> R2((Radio))
  R2 -- Bluetooth --> E[Exit phone with internet]
  E --> N[bitcoin network]
```

<table>
<tr>
<td align="center"><img src="docs/readme/sender-radio.png" alt="Radio tab on the sender: connected, exit picked, key known" width="250"></td>
<td align="center"><img src="docs/readme/send-by-radio.png" alt="Signed transaction scanned, with the send by radio button" width="250"></td>
<td align="center"><img src="docs/readme/exit-says-sent.png" alt="The exit says it sent it" width="250"></td>
</tr>
<tr>
<td align="center">Connect your radio, pick the exit</td>
<td align="center">Scan the signed QR, tap <b>send by radio</b></td>
<td align="center">The exit answers</td>
</tr>
</table>

<sub>Screens drawn from the app's code, with example data.</sub>

## What you need

- **Two Android phones**, Android 10 or newer, 64 bit. One of them needs
  internet: that one is the exit.
- **Two Meshtastic radios with Bluetooth**, one for each phone.
- **A signing device** that shows the signed transaction as a QR code.

| Radio | Price | Tested | Good to know |
|---|---|---|---|
| [LILYGO T-Echo](https://lilygo.cc/products/t-echo-meshtastic) | about US$50 | ✅ yes | Screen and battery built in. Meshtastic already on it |
| [Seeed XIAO ESP32S3 & Wio-SX1262 kit](https://www.seeedstudio.com/Wio-SX1262-with-XIAO-ESP32S3-p-5982.html) | US$10.90 | not yet | Cheapest. Bare boards: no screen, battery or case |
| [Heltec Mesh Node T114](https://heltec.org/project/mesh-node-t114/) | US$17.90 to 33.70 | not yet | Screen and case are options. No battery |
| [Heltec WiFi LoRa 32 V3](https://heltec.org/project/wifi-lora-32-v3/) | US$17.90 to 19.90 | not yet | Small screen. No battery or case |
| [Heltec WiFi LoRa 32 V4](https://heltec.org/project/wifi-lora-32-v4/) | US$19.90 to 26.90 | not yet | Screen is an option. No battery or case |
| [LILYGO T-Beam](https://lilygo.cc/products/t-beam-meshtastic) | from about US$31 | not yet | No screen or case. Needs one 18650 cell, sold without it. Meshtastic lists it as community supported |
| [Seeed SenseCAP T1000-E](https://www.seeedstudio.com/SenseCAP-Card-Tracker-T1000-E-for-Meshtastic-p-5913.html) | US$39.90 | not yet | Card sized, IP65, battery built in. No screen |
| [LILYGO T-Deck Plus](https://lilygo.cc/products/t-deck-plus) | about US$70 | not yet | Screen, keyboard and battery. Its own screen app holds the radio's only phone link: start it in Bluetooth mode to pair |

Prices from each maker's store, December 2026. Some come without Meshtastic:
install it with Meshtastic's web flasher first. A radio with no screen pairs
with `123456` unless someone changed it. Any radio on
[Meshtastic's device list](https://meshtastic.org/docs/hardware/devices/) that
has Bluetooth should work the same way.

> [!IMPORTANT]
> Buy the radio for the band your country uses, and set the region on the
> Radio tab to the country you are in. In Japan, use a radio with the 技適 mark.

## Get started

1. **Install the app on both phones.** Download the APK from
   [Releases](https://github.com/kkdao/btc-offgrid/releases) and open it, or
   [build it from source](#build-from-source).
2. **Connect each phone to its radio.** Radio tab, **scan for radios**, tap
   yours. When Android asks for a pairing code, type the one on the radio's
   screen, or the one you set for it. A radio with no screen uses `123456`
   unless someone changed it.
3. **Pick a role for each phone.** On the phone with internet, turn on
   **This phone is an exit**. On the phone with no internet, turn on
   **Sender only** if you like (no bitcoin node runs on it then). If the
   Radio tab shows **restart the app now**, tap it.
4. **Let the radios meet.** Leave both on near each other for a minute. On
   the sender, pick the exit under **exit to send to**. Wait until each phone
   shows **key known** for the other radio: the exit needs it too, to answer.
5. **Send.** Transactions tab, **Scan to broadcast**, scan the signed QR from
   your signing device, tap **send by radio**. Wait for
   **The exit says it sent it.**

Both phones must use the same bitcoin network (Settings, Network; if Network
is hidden, turn on **Advanced features** in Settings). An exit on mobile data
only needs **Also use mobile data** turned on in Settings.

<table>
<tr>
<td align="center"><img src="docs/readme/exit-radio.png" alt="Radio tab on the exit phone with the radios it has heard" width="250"></td>
</tr>
<tr>
<td align="center">The exit phone, with the radios it has heard</td>
</tr>
</table>

> [!NOTE]
> "The exit says it sent it" means the exit you picked reports that its node
> took the transaction and gave back the same transaction id. That node does
> not check signatures, or that the coins are still unspent,
> so the bitcoin network can still refuse a bad one. Check the transaction id
> once you are back online.

## Tested so far

- **On real radios, December 2026:** two LILYGO T-Echo 920 MHz radios, a
  Huawei P20 as the exit on Wi-Fi and a Huawei P40 with no internet. A real,
  already confirmed transaction went across in two radio messages, and the
  P40 showed **The exit says it sent it.**
- **Not tried yet:** a new, unconfirmed transaction, distance between the
  radios, and any radio other than the T-Echo.

## Roadmap

**Built:**

- [x] Send a signed transaction by radio to an exit phone
- [x] The exit answers with the transaction id, and the sender checks it
- [x] Sender only: no bitcoin node on the phone with no internet
- [x] Reconnect to the last radio when the app opens
- [x] Radio battery, region and pairing code on the Radio tab
- [x] A test release APK

**Not built yet:**

- [ ] Find exits by radio, without picking one by hand
- [ ] Pair with a private exit by scanning a QR
- [ ] Direct mode: two radios only, no mesh
- [ ] A range check button
- [ ] Connect the radio by USB cable instead of Bluetooth
- [ ] Waits that follow the radio's speed setting
- [ ] Keep an exit running past Android 15's six hour limit
- [ ] Proof, sent back by radio, that the transaction confirmed
- [ ] Build transactions offline inside the app
- [ ] Test more radios from the list above

## Build from source

You need JDK 17 and the Android SDK.

```bash
git clone https://github.com/kkdao/btc-offgrid.git
cd btc-offgrid
./gradlew assembleDebug
```

The APK is in `app/build/outputs/apk/debug/`.

## Built on Mandacaru

btc-offgrid is a fork of [Mandacaru](https://github.com/jvsena42/mandacaru), a
bitcoin node for Android powered by [Floresta](https://github.com/vinteumorg/Floresta)
and [Utreexo](https://dci.mit.edu/utreexo). The exit phone runs that node. On
mainnet it starts from a built in snapshot (`assumeutreexo`) unless you import
one, and uses Floresta's built in assume valid point; Mandacaru's README
explains what those trust.

The country flag next to each peer is looked up on the phone, never online.
IP Geolocation by [DB-IP](https://db-ip.com), licensed under
[CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).

## Support

Email `diybitcoin@protonmail.com` for a fresh on-chain bitcoin address.

## License

btc-offgrid is free software under the GNU General Public License, version 3: see
[LICENSE](LICENSE).

It is built on Mandacaru, which is MIT licensed, Copyright (c) 2025 João Victor Sena. That
notice is kept in [LICENSE-MIT](LICENSE-MIT) and still applies to the code that came from
Mandacaru.
