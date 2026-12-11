<div align="center">

# btc-offgrid 📡

**Send a signed bitcoin transaction with no internet, by radio.**

[Why btc-offgrid](#why-btc-offgrid) &nbsp;·&nbsp;
[How it works](#how-it-works) &nbsp;·&nbsp;
[What you need](#what-you-need) &nbsp;·&nbsp;
[Get started](#get-started) &nbsp;·&nbsp;
[Tested so far](#tested-so-far) &nbsp;·&nbsp;
[Limits today](#limits-today) &nbsp;·&nbsp;
[Roadmap](#roadmap)

</div>

> [!CAUTION]
> **Beta.** Do not use it with real money.
> Try it on signet, where coins have no value. Parts of it change from one
> release to the next, and some have only been tried on two phones.

## Why btc-offgrid

- **No cables, and no computer to run it.** Each phone talks to its own
  radio by Bluetooth, and the two radios reach each other by LoRa radio. An
  old Huawei P20 works as the exit.
- **The exit runs its own bitcoin node** inside the app, so it needs no
  computer or node of yours. Tor, if you want it, needs a Tor app such as
  Orbot.
- **Build and sign with no internet.** The app builds the transaction from
  the coins your wallet saw while online, and your signing device signs it
  by QR.
- **Few radio messages.** Each btc-offgrid message carries up to 209 bytes
  of the transaction, so a usual payment's transaction fits in one or two.
- **Encrypted on the radio.** Only the exit you picked can read the
  transaction on the air. Your phone checks that the exit's success answer
  names its own transaction id. Check it online later to be sure it went out.
- **The exit can check before it sends.** It asks a bitcoin server to run
  Bitcoin Core's own test first, and stops a send that the test refuses for
  a bad signature or a fee rate over 10,000 sat/vB.
- **Ask the exit by radio.** If it uses a bitcoin server, get its fee rates
  before you send, and ask later whether your send is in a block.
- **Send with just the Meshtastic app.** A phone with only the Meshtastic
  app and its own radio can send a signed transaction through an exit, as
  encrypted direct messages of the network name and the transaction's hex.

## How it works

Your phone builds the transaction from the coins your wallet saw while it was
online, shows it to your signing device as a QR, and scans the signed one back.
Then it hands it to a small [Meshtastic](https://meshtastic.org) radio by
Bluetooth. The radio sends it to a second radio, paired by Bluetooth with a
phone that does have internet: the **exit**. The exit broadcasts it and
answers with the transaction id.

```mermaid
flowchart LR
  S[Signing device] <-- QR --> P[Phone with no internet]
  P -- Bluetooth --> R1((Radio))
  R1 -. LoRa radio .-> R2((Radio))
  R2 -- Bluetooth --> E[Exit phone with internet]
  E --> N[bitcoin network]
```

<table>
<tr>
<td align="center"><img src="docs/readme/sender-radio.png" alt="Radio tab on the sender: connected, exit picked, key known" width="200"></td>
<td align="center"><img src="docs/readme/send-built.png" alt="Send with no internet card with a built send, showing what it pays, the change and the fee, with buttons to show it to the signing device and scan it back" width="200"></td>
<td align="center"><img src="docs/readme/send-by-radio.png" alt="Signed transaction scanned, with the send by radio button" width="200"></td>
<td align="center"><img src="docs/readme/exit-says-sent.png" alt="The exit says it sent it" width="200"></td>
</tr>
<tr>
<td align="center">Connect your radio, pick the exit</td>
<td align="center">Build the send, show it to your signing device</td>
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
- **A signing device** that scans a PSBT shown as an animated QR (UR) and
  shows the signed one as a QR. The app builds for single key wallets only.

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
3. **Load your wallet on the sender, while it is online.** Settings,
   **Public key or descriptor**: **Scan QR** and scan the public key QR your
   signer shows, or paste it and tap **Load**. Let the node sync, then open
   the Wallet tab: the **Send with no internet** card reads your coins
   from the node, shows how far the read is, and saves them on the phone.
   Wait until it stops saying it is reading the coins, and check that its
   balance and block height match your wallet before you go offline.
4. **Pick a role for each phone.** On the phone with internet, turn on
   **This phone is an exit**. On the sender, turn on **Sender only** if you
   like, once step 3 is done: no bitcoin node runs on it then, it builds
   from the coins it saved, and it opens on the Wallet tab. If the
   Radio tab shows **restart the app now**, tap it. On the exit, tap
   **let it run at night** and allow it, so Android doesn't stop it in the
   background; on a Huawei phone also follow the line under that button.
5. **Let the radios meet.** Leave both on near each other for a minute. On
   the sender, pick the exit under **exit to send to**. Wait until each phone
   shows **key known** for the other radio: the exit needs it too, to answer.
   Then tap **check this exit**: it says which network the exit's node runs,
   or that none runs, and brings the exit's fee rates if it has them.
6. **Send.** Wallet tab, **Send with no internet**: type, paste or scan
   the address, type the amount in sats (or tick **Send every coin**) and a
   fee rate in sat/vB (one decimal, as low as 0.1; the card shows what it
   costs in sats). **Ask the exit for fee rates** fetches the exit's rate for
   about half an hour, with a **use it** button. Then **Build the transaction**. It says **Not sent yet**
   until the exit sends it. Check the addresses and amounts,
   tap **Show the QR for the signer**, and sign on your signing device. Tap
   **Scan the signed transaction**, scan the signer's QR, tap
   **send by radio**, and wait for **The exit says it sent it.** Under it, a
   line says whether the exit's server tested it first. Until the exit
   answers, **Stop sending** stops the send. The exit lists the transaction
   on its Radio tab and, if notifications are on, shows its id in a
   notification.

The same card has **Receive**, an address of your wallet to check with your
signer before you give it out, and **recent transactions**. A send still
waiting for a block shows **speed it up**, filled in with the lowest rate
that can replace it: the same send is built again, and it is only sped up
once you sign it and send it by radio like any other. It also shows **Ask
the exit if it is in a block**. The exit looks it up on its server and
answers by radio.

A transaction built and signed somewhere else can still go by radio too:
**Scan to broadcast**, scan it, **send by radio**. While one built on this
phone waits for its signature, only that one is accepted, its signatures
checked against the coins it spends, and it is checked again, with the
network it was built for, at the moment you send it; **Start over** clears
it.

Both phones must use the same bitcoin network (Settings, Network). An exit
on mobile data only needs **Also use mobile data** turned on in Settings.

### What the exit checks

Before its node gets a transaction, the exit tries to test it with Bitcoin
Core's own test (testmempoolaccept) on a bitcoin server, mempool.space by
default, through Tor when Tor is on. The server sees each transaction it
tests. Whenever the test can't give a clear answer in time, for example when
the server is down or slow, or your own server runs another network, the
send goes on untested. Of the server's answers, only a bad signature or
other broken script, or a fee rate over 10,000 sat/vB, stops a send. A
server on Bitcoin Core 29 or older names a script that only breaks relay
rules differently, and the exit sends that one on with a non-standard
warning. On Core 30 the two read the same, so the exit stops both. Core
checks scripts and the fee cap last, so a transaction it refuses earlier,
for a low fee for example, is sent on with a warning, its signatures and the
10,000 sat/vB cap unchecked. The warning shows in the exit's list once its
node takes the transaction. The sender shows it beside the exit's answer
when both reach it while it still waits on that send.
The same server gives the fee rates and answers "is it in a block?".

On the exit's Radio tab, **Use a bitcoin server** turns all of this off, and
new sends then go out with no server test, shown as not checked in the
exit's list.
Under it, **Your own server** takes the address of your own mempool app,
such as one on Umbrel or Start9, ending in `/api`. A `.onion` address needs
Tor on in Settings. The app asks it for block 0 when you save it, and uses
it only for that block's network. Home names like `umbrel.local` are
refused, since anyone on the same Wi-Fi could answer for them.

### No app on the sender

A phone with only the usual Meshtastic app can send through an exit too.
Its radio must already know the exit radio's key, since the exit ignores,
with no answer, a message not encrypted to it. Send the exit radio a direct
message: the network, a space, then the signed
transaction's hex, such as `signet 0200000000010...`. A long one can be
split over several messages, the first starting with the network. When its
node takes it, the exit answers with the transaction id. When its node may
have taken it but the exit can't tell, the answer says so. Otherwise it
answers with the reason, and it may give no final answer at all, for example
when the rest of the parts never come.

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
> not check signatures, or that the coins are still unspent. The exit's
> server test does, when it ran, and the line under the answer says whether
> it did. An exit can lie about both, so the bitcoin network can still
> refuse a bad one. The sending phone checks
> the signatures of a transaction it built itself, not of others. Check the
> transaction id once you are back online.

## Try it on signet

Signet coins have no value, so it is a safe first test. It needs only your
signer, the two phones and the two radios.

1. On your signer, make a new seed used only for signet testing, and write
   its words down before going on. Never use a seed anyone else knows, such
   as the "abandon ... about" test seed: coins sent to it are taken.
2. On both phones, Settings, Network, **Signet**. Don't wait for the exit
   to finish syncing: it sends a transaction before then.
3. On your signer, with that seed loaded for testnet or signet, show its
   public key QR. On the sender, Settings, **Public key or descriptor**,
   **Scan QR**, scan it, and tap **Load**.
4. Wallet tab, **Send with no internet**, **Receive**. Check the
   address with your signer's address check, then send coins to it from a
   signet faucet such as
   [bitcoinsignetfaucet.com](https://bitcoinsignetfaucet.com).
5. Once a block has the faucet's payment, about ten minutes, tap **Read the
   coins again** with Wi-Fi on. Then follow [Get started](#get-started)
   from step 4.

## Tested so far

- **On real radios, December 2026:** two LILYGO T-Echo 920 MHz radios, a
  Huawei P20 as the exit on Wi-Fi and a Huawei P40 with no internet. A real,
  already confirmed transaction went across in two radio messages, and the
  P40 showed **The exit says it sent it.**
- **On signet, December 2026:** a new transaction built in Sparrow with no
  internet, signed on a signing device and sent by radio as above.
  It was confirmed in signet block 334198:
  [e1453328…5489d0b](https://mempool.space/signet/tx/e1453328e6302f4b488ac659a71d0152f40291212b3fef9fbec6b6f3e5489d0b).
- **Built on the phone, on signet, December 2026:** a transaction built
  in the app on the P40 from its saved coins, scanned by the signing
  device as a QR, signed, scanned back into the P40 and sent by radio to
  the P20. It was confirmed in signet block 334688:
  [2fab10e3…463653ca](https://mempool.space/signet/tx/2fab10e3bda412f90ef57e132a9d112c31f33c303bc5e5309f4a30ef463653ca).
- **Not tried yet:** speed it up and a fee rate under 1 sat/vB on real
  phones; distance between the radios; a message passed through other
  radios on the way to the exit; and any radio other than the T-Echo.

## Limits today

- **Someone at the end needs internet.** The bitcoin network runs over the
  internet, so a transaction only counts once it reaches an exit that has
  it. Everyone else can be offline.
- **Your wallet needs internet once, before.** The sender phone's node has
  to see your coins while it is online. After that, an outage of any length
  is fine, as long as an exit with internet is within reach. Until your internet is back,
  only the exit can see whether the transaction confirmed. Ask it by radio.
- **The exit has to be within reach.** How far the radios reach has not been
  tested yet. Distance, hills, buildings and the antennas all change it, and
  how many other radios pass a message on is set on the radios themselves.
  An outage across a whole town or country can leave every exit out of
  reach.
- **Single key wallets only.** The app builds for a wallet with one key.
  A multisig wallet still builds in a wallet such as Sparrow.
- **You pick the fee rate.** The exit can send its server's rates by radio,
  but that is the exit's word and its server's. The app only offers it,
  never fills it in by itself, and hides it once it is half an hour old.
- **Nothing is retried by itself.** If no exit answers, you can't tell
  whether it was sent: the exit may have sent it and lost its answer. A
  transaction built on this phone stays on it: scan the signed one from your
  signer again and send it when an exit can be reached.
- **Spent coins are tracked on this phone only.** Coins count as spent when
  this phone sends a transaction it built, once the wallet has recorded it.
  What that send pays back to this wallet, change included, counts only once
  a block has it, so a second send needs other coins until then. A transaction
  built or sent anywhere else shows up only after the node reads the coins
  again, online.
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
- [x] Build transactions offline inside the app, from the coins it saw
      while online, signet included
- [x] Count the coins of an offline send as spent, so the next offline
      send picks other coins
- [x] The exit tests each send with Bitcoin Core's own test first, and
      stops an absurd fee or a bad signature
- [x] Get the exit's fee rates by radio
- [x] Stop a radio send before the exit answers
- [x] Ask the exit by radio whether a send is in a block
- [x] Use your own server, over Tor, instead of mempool.space
- [x] Send from any Meshtastic app as text

**Not built yet:**

- [ ] Find exits by radio, without picking one by hand
- [ ] Pair with a private exit by scanning a QR
- [ ] Direct mode: two radios only, no mesh
- [ ] A range check button
- [ ] Connect the radio by USB cable instead of Bluetooth
- [ ] Waits that follow the radio's speed setting
- [ ] Keep an exit running past Android 15's six hour limit
- [ ] The exit tells you by radio, unasked, when your transaction
      confirms or a payment to you does, with proof from the block it is in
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
