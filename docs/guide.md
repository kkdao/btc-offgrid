# btc-offgrid guide

> [!CAUTION]
> **Beta.** Do not use it with real money. Try it on signet, where coins have
> no value.

<p align="center"><img src="readme/how-it-works.svg" alt="A signing device and a phone with no internet pass the transaction by QR. The phone hands it by Bluetooth to a radio, which sends it to a second radio. That radio's phone has internet and broadcasts it." width="100%"></p>

📱 **Sender**: the phone with no internet. &nbsp; 📡 **Radios**: carry the
transaction. &nbsp; 🌐 **Exit**: the phone with internet.

## 🛠️ Set up once

1. **Install the app on both phones** from
   [Releases](https://github.com/kkdao/btc-offgrid/releases). Each phone runs
   its own bitcoin node inside the app.
2. **Pick the same network on both**: Settings, **Network**.
3. **Connect each phone to its radio**: Radio tab, **scan for radios**, tap
   yours, and type the pairing code on its screen. A radio with no screen uses
   `123456`. On Android 10 and 11, Location must be on.
4. **Load your wallet on the sender, while online**: Settings, **Public key or
   descriptor**, **Scan QR**, and scan your signer's public key. If the wallet
   is older than the year shown, tap **Pick the wallet's year**, or its older
   coins won't show. On the Wallet tab, wait until your coins are read.
5. **Set up the exit**, the phone with internet: Radio tab, turn on **This
   phone is an exit** and tap **let it run at night**. To let any sender in
   reach find it, tap **name this radio as an exit**, read the new name and
   tap **rename the radio**. The radio restarts once.
6. **Let the radios meet**: leave both on near each other. On the sender, pick
   the exit under **exit to send to**. Radios named as exits come first. The
   app asks the exit at once which network it runs. Wait until both phones
   show **key known**, then tap **check this exit** and read what it answers.

<table>
<tr>
<td align="center"><img src="readme/sender-radio.png" alt="Radio tab on the sender, connected, exit picked, key known" width="220"></td>
</tr>
<tr>
<td align="center">Ready: connected, exit picked, <b>key known</b></td>
</tr>
</table>

No **key known**? Update the radio to firmware 2.5 or newer on
[flasher.meshtastic.org](https://flasher.meshtastic.org).

## 📤 Send

1. **Before you go offline**, tap **Read the coins again** on the Wallet tab.
2. Under **Send with no internet**, fill in the address, amount and fee rate,
   and tap **Build the transaction**. The list above the form shows what is
   still missing to send by radio, and the fee is shown beside the exit's rate.
3. Tap **Show the QR for the signer**. Check the address and amount on your
   signer, and sign.
4. Tap **Scan the signed transaction**, scan your signer's QR, and tap
   **send by radio**.
5. Wait for **The exit says it sent it.** Check the transaction once you are
   back online.

**Signed somewhere else?** Tap **Scan to broadcast**. The app can't check that
transaction's signatures or fee, so compare it with your signer first.

**Signing with Sparrow?** Build and sign the send in Sparrow, but don't
broadcast it there. When it is signed, click **View Final Transaction**, then
**File**, **Show Transaction as QR**. In the app tap **Scan to broadcast**, scan
that QR, and tap **send by radio**.

<table>
<tr>
<td align="center"><img src="readme/send-built.png" alt="A built send, showing what it pays, the change and the fee" width="220"></td>
<td align="center"><img src="readme/send-by-radio.png" alt="Signed transaction scanned, with the send by radio button" width="220"></td>
<td align="center"><img src="readme/exit-says-sent.png" alt="The exit says it sent it" width="220"></td>
</tr>
<tr>
<td align="center"><b>1.</b> Build it</td>
<td align="center"><b>2.</b> Sign, scan, send by radio</td>
<td align="center"><b>3.</b> The exit answers</td>
</tr>
</table>

## 📥 Get paid with no internet

The receiver needs this app and a radio, with an exit in reach. The sender can
use any wallet, anywhere. The exit needs **Use a bitcoin server** on, as it is
from the start.

1. Connect your radio and pick the exit, as above.
2. Tap **Receive** and answer **yes, tell me**. It asks again when you pick
   another exit, since that one then learns your address.
3. Tap **let it run at night**, so Android doesn't stop the app while it waits.
4. Check the address on your signer and give it to the sender.

| What you see | What it means |
|---|---|
| **on the way** | The exit knows of the payment. It is not final: the sender can still take it back |
| **Received** | It is in a block with more on top. Your phone got the proof and checked it itself |
| **not checked** | The exit says it is in a block, but its transaction is too big to check by radio, as some exchanges send. Your phone doesn't buzz. Check it once you have internet |
| **may not arrive** | The exit's server does not list it. The sender may have raised its fee, then it shows on a line of its own, or sent it somewhere else. It can still arrive |

A payment needs 2 blocks before your phone buzzes, 3 from 0.05 BTC and 6 from
1 BTC. Very rarely the network drops blocks again, and a phone with no internet
can't see that. Read your coins again once you have internet.

Your phone waits for three addresses at a time, a week for each. A fourth takes
the place of one that was paid, or else of the oldest. The exit and its server
see the addresses you ask about.

The exit sends only so many proofs an hour. Someone who knows your address and
sends it many tiny payments can delay the news of yours for many hours, or keep
it from coming at all. The payment itself arrives as usual.

## ⚠️ If no answer comes back

**Send the same signed transaction again.** That can't pay twice.

Don't make a new payment for the same thing. If you tap **Start over**, the
next payment reuses a coin of the first one, so only one can go through. When
it can't, and both pay the same address, the app asks first.

## 🧪 Try it on signet first

1. Make a new seed on your signer, only for signet, and write its words down.
   Never use a seed others know, such as "abandon ... about".
2. Pick **Signet** on both phones. The exit doesn't need to finish syncing.
3. Load the signer's public key on the sender, as above.
4. Tap **Receive**, check the address on your signer, and get coins from
   [bitcoinsignetfaucet.com](https://bitcoinsignetfaucet.com).
5. After about ten minutes, tap **Read the coins again**, then send.

## ⚙️ More

<details>
<summary><b>🔧 Extra features and settings</b></summary>

- 🚀 **Speed it up**, under recent transactions, sends a waiting payment again
  with a higher fee. Sign it and send it by radio too.
- 💬 **Ask the exit** by radio for fee rates, or whether your send is in a
  block.
- 📴 **Sender only** turns off the bitcoin node on the sender. Outside signet,
  turn it off again to read your coins.
- 🔑 **The exit radio's key changed?** The sender stops. Tap **trust the new
  key** only if you reset that radio yourself.

</details>

<details>
<summary><b>🌐 What the exit checks</b></summary>

- The exit tests each send with mempool.space, or your own server, which sees
  the transaction. It stops a bad signature or an absurd fee.
- You can turn this off on the exit's Radio tab. Sends then go out unchecked.
- For your own server, enter its address ending in `/api`. A `.onion` address
  needs Tor on in Settings. Names like `umbrel.local` are refused.

</details>

<details>
<summary><b>📻 Send from the Meshtastic app instead</b></summary>

Send the exit radio a direct message: the network, a space, then the signed
transaction's hex, such as `signet 0200000000010...`. The exit's radio must know
yours.

</details>

<details>
<summary><b>🧪 Reticulum radios, new</b></summary>

> [!WARNING]
> Not tried on a real radio yet, only on a computer.

The app can also use [Reticulum](https://reticulum.network), another radio
network. Both phones must use the same kind: a Meshtastic radio and a Reticulum
radio can't reach each other.

Not sure which one to use? Stay with Meshtastic. Reticulum is for people who
use it already, or have someone near who does.

1. **Pick it on both phones**: Radio tab, under **radio network** tap
   **Reticulum**, then **restart the app now**.
2. **Put RNode on both radios**, the firmware Reticulum needs. The app does it on
   a LilyGo T-Echo: charge the radio, tap **install RNode**, then **over
   Bluetooth**, and tap your radio. It takes the place of Meshtastic, and nothing
   is changed before you tap **put RNode on it**. Keep the radio next to the
   phone until it is done. If Bluetooth doesn't work, use **with a USB cable**. If
   it stopped half way, plug in the cable and press the radio's reset button twice
   quickly first.
3. **Connect each phone to its radio**: tap **connect to it**. After an install
   with a cable, take the cable out, tap **scan for radios** and pick the radio.
   Type the six digit code on the radio's screen. No code? Hold the
   radio's button for 6 seconds and let go. A short press turns the radio's
   Bluetooth off or on. If Android never asks for the code, forget the radio in
   Android's Bluetooth settings, then connect again.
4. **Set the region** on each phone with **change region**. The radio stays off
   until you do. Both phones need the same region. Some regions, such as Europe,
   limit how long a radio may send in an hour. Past that it sends nothing until
   there is room again.
5. **Turn on the exit** as above. The first time, it needs a while to get ready.
   The log on the Radio tab says **announced itself** when senders can hear it.
6. **Pick the exit on the sender.** Compare the whole id under its name with the
   one the exit phone shows next to its radio's name. Another exit can have an
   id that starts the same.

For another radio, put RNode on it from a computer with Python: `pip install
rns --upgrade`, then `rnodeconf --autoinstall`. Use the app's own for a T-Echo:
RNode's file for it sends with very little power, 2 dBm, whatever is set.

To go back, tap **Meshtastic** under **radio network**, and put Meshtastic on
the radios again with [flasher.meshtastic.org](https://flasher.meshtastic.org)
and a USB cable.

</details>

<details>
<summary><b>🚧 Limits</b></summary>

- The exit needs internet and must be within radio reach. Its internet can be
  any kind, satellite such as Starlink included, which has not been tested yet.
- Any radio can name itself an exit. With someone else's exit, go by what
  **check this exit** answers.
- Coins you get or spend elsewhere only show after you read them again, online.
- Change from a send can't be spent until a block has it.
- Single key wallets only. For multisig, build and sign elsewhere, then use
  **Scan to broadcast**.
- "The exit says it sent it" is the exit's word. Only the bitcoin network can
  confirm a payment.
- An exit can keep quiet about a payment you got. No news is not proof that you
  weren't paid.
- To spend a payment you got by radio, read your coins again, online.

</details>

## ✅ What has been tested

| | |
|---|---|
| ✅ Works on signet | Built on the phone, signed by QR, sent over two T-Echo radios and [confirmed](https://mempool.space/signet/tx/2fab10e3bda412f90ef57e132a9d112c31f33c303bc5e5309f4a30ef463653ca) |
| ✅ Works on mainnet | Someone else [sent a real 10,000 sats](https://www.youtube.com/watch?v=SQUGZFG0P14) between two Heltec V3 radios and it reached the receiving wallet |
| 💻 Only on a computer so far | Stopping a send halfway, the exit key check, block answers, speed it up, fees under 1 sat/vB, naming a radio as an exit, the list of named exits and the notification when you are paid |
| ❓ Not yet | Distance, passing through other radios, any radio other than the T-Echo and the Heltec V3 |

## 🗺️ Next

USB radios and a range check.
