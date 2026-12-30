<div align="center">

# btc-offgrid

**Send a signed bitcoin transaction with no internet, by radio.**

[Download](https://github.com/kkdao/btc-offgrid/releases) &nbsp;·&nbsp;
[Get started](#get-started) &nbsp;·&nbsp;
[Full guide](docs/guide.md) &nbsp;·&nbsp;
[Website](https://diybitcoin.github.io/off-grid) &nbsp;·&nbsp;
[Telegram chat](https://t.me/DIYbitcoin) &nbsp;·&nbsp;
[Twitter](https://x.com/DIYbitcoin)

</div>

> [!CAUTION]
> **Beta.** Do not use it with real money. Try it on signet, where coins have
> no value.

<p align="center"><img src="docs/readme/how-it-works.svg" alt="A signing device and a phone with no internet pass the transaction by QR. The phone hands it by Bluetooth to a radio, which sends it by LoRa radio to a second radio. That radio hands it by Bluetooth to an exit phone with internet, which broadcasts it to the bitcoin network." width="100%"></p>

Your phone builds the transaction from coins it saw while online, your
signing device signs it by QR, and a small [Meshtastic](https://meshtastic.org)
radio sends it to a second radio. That radio's phone has internet, so it
broadcasts the transaction and answers with its id. That phone is the
**exit**.

<table>
<tr>
<td align="center"><img src="docs/readme/sender-radio.png" alt="Radio tab on the sender, connected, exit picked, key known" width="200"></td>
<td align="center"><img src="docs/readme/send-built.png" alt="A built send, showing what it pays, the change and the fee" width="200"></td>
<td align="center"><img src="docs/readme/send-by-radio.png" alt="Signed transaction scanned, with the send by radio button" width="200"></td>
<td align="center"><img src="docs/readme/exit-says-sent.png" alt="The exit says it sent it" width="200"></td>
</tr>
<tr>
<td align="center">Connect your radio</td>
<td align="center">Build the send</td>
<td align="center">Sign it, send by radio</td>
<td align="center">The exit answers</td>
</tr>
</table>

## Why btc-offgrid

- **No computer needed.** Two phones and two radios, all talking by
  Bluetooth and LoRa radio.
- **The exit runs its own bitcoin node** inside the app.
- **Encrypted on the radio.** Only the exit you picked can read your
  transaction.
- **The exit can check before it sends.** It asks mempool.space or your own
  server to test the transaction, and stops a bad signature or an absurd fee.
- **Ask the exit by radio** for fee rates, and whether your send is in a
  block.
- **Get paid with no internet.** The exit tells the receiver's phone by radio
  once a payment has two blocks, and that phone checks the proof itself.
- **Use an exit someone else runs.** An exit answers any sender in reach, and
  its owner can name its radio so you find it first in your list. Then you
  need only one phone and one radio.

## What you need

- **Two Android phones**, Android 10 or newer, 64 bit. One needs internet.
- **Two Meshtastic radios**, with firmware 2.5 or newer, approved for the band
  your country uses:

  | Radio | Price each | Details | Tested with the app |
  |---|---|---|---|
  | **LILYGO T-Echo** | about US$50 | [Pictures and specs](https://meshtastic.org/docs/hardware/devices/lilygo/techo/) | ✅ Yes |
  | **Heltec V3** | about US$27 | [Pictures and specs](https://meshtastic.org/docs/hardware/devices/heltec-automation/lora32/) | ✅ Yes, by [ForrestHODL](https://www.youtube.com/watch?v=SQUGZFG0P14) |
  | **LILYGO T-Beam** | about US$35 | [Pictures and specs](https://meshtastic.org/docs/hardware/devices/lilygo/tbeam/) | Not yet |
  | **LILYGO T-Deck Plus** | about US$80 | [Pictures and specs](https://meshtastic.org/docs/hardware/devices/lilygo/tdeck/) | Not yet |
  | **LILYGO T3-S3** | about US$20 | [Pictures and specs](https://meshtastic.org/docs/hardware/devices/lilygo/lora/) | Not yet |
  | **Seeed SenseCAP T1000-E** | about US$40 | [Pictures and specs](https://meshtastic.org/docs/hardware/devices/seeed-studio/sensecap/card-tracker/) | Not yet |

  The ones not tested yet should work. Search for the name in any shop, and pick
  the version for your country's band. Prices are from December 2026, before
  shipping.
- **A signing device or a phone wallet** that signs by QR.
  The app builds for single key wallets only.
  A transaction signed anywhere else, multisig included, can still go by
  radio with **Scan to broadcast**.

## Get started

1. **Install the app on both phones** from
   [Releases](https://github.com/kkdao/btc-offgrid/releases), and pick the same
   network on both in Settings. Each phone runs its own bitcoin node inside
   the app.
2. **Connect each phone to its radio.** Radio tab, **scan for radios**, tap
   yours, and type the pairing code the radio shows.
3. **Load your wallet on the sender while it is online.** Settings,
   **Public key or descriptor**, scan your signer's public key QR. Then wait
   on the Wallet tab until your coins are read. Tap **Read the coins again**
   right before you go offline.
4. **Pick a role.** On the phone with internet, turn on **This phone is an
   exit** and tap **let it run at night**. To let any sender in reach find
   it, tap **name this radio as an exit**, then **rename the radio**. The
   radio restarts once.
5. **Pick the exit.** On the sender's Radio tab, choose it under **exit to
   send to**. Radios named as exits come first. Wait until both phones show
   **key known**, then tap **check this exit** and read what it answers.
   With someone else's exit you see only your own phone, so go by the
   answer.
6. **Send.** Wallet tab, **Send with no internet**. Build it, sign it on your
   signing device, scan it back, and tap **send by radio**.

**Getting paid?** With your radio connected and an exit picked, tap
**Receive** and answer **yes, tell me**. Your phone buzzes once the payment has
two blocks, and larger ones wait for more. The sender does nothing extra and can
use any wallet. A payment inside a very large transaction, as some exchanges send, is too big to check by
radio. It shows in the app as **not checked**, without a buzz.

More detail, and a safe first test on signet, are in the
[full guide](docs/guide.md).

Rather watch? In [this video](https://www.youtube.com/watch?v=SQUGZFG0P14)
someone else installs the app and sends 10,000 real sats by radio.

> [!NOTE]
> "The exit says it sent it" is the exit's word. Check the transaction id
> once you are back online.

## Limits today

- Someone at the end needs internet, and the exit has to be within radio
  reach. How far that is has not been tested yet.
- The exit's internet can be any kind, satellite such as Starlink included.
  That has not been tested yet.
- Any radio can name itself an exit, and an exit can say "sent" without
  sending. Read what **check this exit** answers, and check the transaction
  id once you are back online.
- An exit can keep quiet about a payment you got. No news is not proof that you
  weren't paid.
- Your wallet needs internet to see your coins, so read them again right
  before you go offline.
- The app never starts a whole payment again by itself. If no exit answers,
  send the same signed transaction again later.

## Build from source

You need JDK 17 and the Android SDK.

```bash
git clone https://github.com/kkdao/btc-offgrid.git
cd btc-offgrid
./gradlew assembleDebug
```

The APK is in `app/build/outputs/apk/debug/`.

## Built on Mandacaru

btc-offgrid is built on [Mandacaru](https://github.com/jvsena42/mandacaru), a
bitcoin node for Android powered by
[Floresta](https://github.com/vinteumorg/Floresta) and
[Utreexo](https://dci.mit.edu/utreexo). On mainnet it starts from a built in
snapshot unless you import one. Mandacaru's README explains what that trusts.

Peer country flags use IP Geolocation by [DB-IP](https://db-ip.com), licensed
under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).

## Support and license

Email `diybitcoin@protonmail.com` for a fresh on-chain bitcoin address.

btc-offgrid is free software under the [GNU GPL, version 3](LICENSE). The code
that came from Mandacaru is MIT licensed, Copyright (c) 2025 João Victor Sena,
in [LICENSE-MIT](LICENSE-MIT).
