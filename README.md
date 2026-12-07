<div align="center">

# btc-offgrid 📡

**Send a signed bitcoin transaction with no internet, by radio.**

[How it works](#how-it-works) &nbsp;·&nbsp;
[What you need](#what-you-need) &nbsp;·&nbsp;
[Get started](#get-started) &nbsp;·&nbsp;
[Tested so far](#tested-so-far) &nbsp;·&nbsp;
[Limits today](#limits-today) &nbsp;·&nbsp;
[Roadmap](#roadmap)

</div>

> [!CAUTION]
> **Early test software.** Do not trust it with meaningful funds yet.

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
- **Two Meshtastic radios**, one for each phone.
  - Tested: [LILYGO T-Echo](https://lilygo.cc/products/t-echo-meshtastic),
    about US$50, with screen, battery and Meshtastic built in.
  - Not tested yet, but on
    [Meshtastic's device list](https://meshtastic.org/docs/hardware/devices/):
    [LILYGO T-Beam](https://lilygo.cc/products/t-beam-meshtastic) from about
    US$31 (no screen, needs one 18650 cell),
    [LILYGO T-Deck Plus](https://lilygo.cc/products/t-deck-plus) about US$70,
    and [Seeed SenseCAP T1000-E](https://www.seeedstudio.com/SenseCAP-Card-Tracker-T1000-E-for-Meshtastic-p-5913.html)
    US$39.90 (battery, no screen).
- **A signing device** that shows the signed transaction as a QR code.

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
   unless someone changed it. On Android 10 and 11, Location must be on to
   find a radio: if it is off, tap **turn on location**, turn it on, then
   come back and scan again.
3. **Pick a role for each phone.** On the phone with internet, turn on
   **This phone is an exit**. On the phone with no internet, turn on
   **Sender only** if you like (no bitcoin node runs on it then). If the
   Radio tab shows **restart the app now**, tap it.
4. **Let the radios meet.** Leave both on near each other for a minute. On
   the sender, pick the exit under **exit to send to**. Wait until each phone
   shows **key known** for the other radio: the exit needs it too, to answer.
5. **Send.** Transactions tab, **Scan to broadcast**, scan the signed QR from
   your signing device, tap **send by radio**. Wait for
   **The exit says it sent it.** The exit lists the transaction on its
   Radio tab and, if notifications are on, shows its id in a notification.

Both phones must use the same bitcoin network (Settings, Network). An exit
on mobile data only needs **Also use mobile data** turned on in Settings.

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

## Try it on signet

Signet coins have no value, so it is a safe first test. You need a laptop
with [Sparrow](https://sparrowwallet.com) as well as the two phones.

1. On both phones, Settings, Network, **Signet**. Let the exit finish
   syncing.
2. In Sparrow, Tools, **Restart In**, **Signet**. Add your signing device
   as a wallet and get coins from a signet faucet such as
   [bitcoinsignetfaucet.com](https://bitcoinsignetfaucet.com).
3. Once Sparrow shows the coins, turn off the laptop's internet. In
   Sparrow, **Create Transaction**, and type the fee in sats in **Fee**. A
   small fee is fine on signet: the test below paid 15 sats.
4. **Finalize Transaction for Signing**, **Show QR**. Scan it with your
   signing device and sign.
5. In Sparrow, **Scan QR** and scan the signed QR back from the signing
   device, then **Show Transaction as QR**.
6. On the sender phone, Transactions tab, **Scan to broadcast**, scan
   Sparrow's QR, tap **send by radio**.

Sparrow's finished transaction does not carry the amounts it spends, so the
sender phone shows no fee for it.

## Tested so far

- **On real radios, December 2026:** two LILYGO T-Echo 920 MHz radios, a
  Huawei P20 as the exit on Wi-Fi and a Huawei P40 with no internet. A real,
  already confirmed transaction went across in two radio messages, and the
  P40 showed **The exit says it sent it.**
- **On signet, December 2026:** a new transaction built in Sparrow with no
  internet, signed on a signing device and sent by radio as above.
  It was confirmed in signet block 334198:
  [e1453328…5489d0b](https://mempool.space/signet/tx/e1453328e6302f4b488ac659a71d0152f40291212b3fef9fbec6b6f3e5489d0b).
- **Not tried yet:** scanning the signing device's QR straight into the
  sender phone, which shows the fee; distance between the radios; a message
  passed through other radios on the way to the exit; and any radio other
  than the T-Echo.

## Limits today

- **Someone at the end needs internet.** The bitcoin network runs over the
  internet, so a transaction only counts once it reaches an exit that has
  it. Everyone else can be offline.
- **Your wallet needs internet once, before.** It has to see your coins
  while it is online. After that, an outage of any length is fine, as long
  as an exit with internet is within reach. Until your internet is back,
  only the exit can see whether the transaction confirmed.
- **The exit has to be within reach.** A radio reaches a limited distance,
  which depends on the land and the antennas, and the radios pass a message
  on through only a few other radios. An outage across a whole town or
  country can leave every exit out of reach.
- **The app cannot build a transaction yet.** You make it in a wallet such
  as Sparrow, which needs to have seen your coins while it was online.
- **Nothing is kept for later.** If no exit answers, the send fails and you
  try again when one can be reached.
- **A payment is not final until it reaches the network.** Until then, the
  same coins could still be spent somewhere else.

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
- [ ] The exit tells you by radio when your transaction confirms, or when
      a payment to you does, with proof from the block it is in
- [ ] Get the current fee rate from the exit by radio, since offline it
      is only a guess
- [ ] Build transactions offline inside the app, from the coins it saw
      while online, signet included
- [ ] Keep track of spent coins and change after an offline send, so you
      can send again with no internet
- [ ] Hold a transaction when no exit can be reached, and send it as soon
      as one can
- [ ] Hand a signed transaction to someone nearby by radio, so they can
      check it pays them before anyone has internet
- [ ] Test a message passed through several radios to a far exit
- [ ] Long range radio, such as shortwave, to reach an exit in another
      region or country
- [ ] Test the T-Beam, T-Deck Plus and T1000-E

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
