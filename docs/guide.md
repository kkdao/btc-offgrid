# btc-offgrid, the full guide

Every step and setting in detail. For a short overview, see the
[README](../README.md).

> [!CAUTION]
> **Beta.** Do not use it with real money. Try it on signet, where coins have
> no value.

## Get started

1. **Install the app on both phones.** Download the APK from
   [Releases](https://github.com/kkdao/btc-offgrid/releases) and open it, or
   [build it from source](../README.md#build-from-source).
2. **Connect each phone to its radio.** The radio needs Meshtastic firmware
   2.5 or newer: older ones have no keys, so neither phone ever shows **key
   known**. Update an older one from a computer on
   [flasher.meshtastic.org](https://flasher.meshtastic.org), or a T-Echo from
   a phone by Bluetooth, as
   [Meshtastic explains](https://meshtastic.org/docs/getting-started/flashing-firmware/nrf52/).
   Then Radio tab,
   **scan for radios**, tap
   yours. When Android asks for a pairing code, type the one on the radio's
   screen, or the one you set for it. A radio with no screen uses `123456`
   unless someone changed it. On Android 10 and 11, Location must be on to
   find a radio: if it is off, tap **turn on location**, turn it on, then
   come back and scan again.
3. **Load your wallet on the sender, while it is online.** Settings,
   **Public key or descriptor**: **Scan QR** and scan the public key QR your
   signer shows, or paste it and tap **Load**. Let the node sync, then open
   the Wallet tab: the **Send with no internet** card reads your coins
   from the node and saves them on the phone. On signet it reads them from
   the network's nodes instead, with no need to sync.
   Wait until it stops saying it is reading the coins, and check that its
   balance and block height match your wallet. Coins you get or spend later
   only show after another read, so tap **Read the coins again** right
   before you go offline.
4. **Pick a role for each phone.** On the phone with internet, turn on
   **This phone is an exit**. On the sender, turn on **Sender only** if you
   like, once step 3 is done: no bitcoin node runs on it then, it builds
   from the coins it saved, and it opens on the Wallet tab. Outside signet,
   turn it off to read the coins again. If the
   Radio tab shows **restart the app now**, tap it. On the exit, tap
   **let it run at night** and allow it, so Android doesn't stop it in the
   background; on a Huawei phone also follow the line under that button.
5. **Let the radios meet.** Leave both on near each other for a minute. On
   the sender, pick the exit under **exit to send to**. Wait until each phone
   shows **key known** for the other radio: the exit needs it too, to answer.
   The sender keeps that key: if the exit radio ever shows another one,
   nothing is sent to it, and nothing it answers is believed, until you tap
   **trust the new key**.
   Then tap **check this exit**: it says which network the exit's node runs,
   or that none runs, and brings the exit's fee rates if it has them.
6. **Send.** Wallet tab, **Send with no internet**: type, paste or scan
   the address, type the amount in sats (or tick **Send every coin**) and a
   fee rate in sat/vB (one decimal, as low as 0.1; the card shows what it
   costs in sats). **Ask the exit for fee rates** fetches the exit's rate for
   about half an hour, with a **use it** button. Then **Build the transaction**. It says **Not sent yet**,
   or **This may have been sent** once it left this phone and no clear
   answer came back. Check the addresses and amounts,
   tap **Show the QR for the signer**, and sign on your signing device. Tap
   **Scan the signed transaction**, scan the signer's QR, tap
   **send by radio**, and wait for **The exit says it sent it.** Under it, a
   line says whether the exit's server tested it first. Until the exit
   answers, **Stop sending** stops the send. The exit lists the transaction
   on its Radio tab and, if notifications are on, shows its id in a
   notification.

The same card has **Receive**, an address of your wallet to check with your
signer before you give it out, and **recent transactions**. A send still
waiting for a block shows **speed it up**, filled in with a rate just high
enough to replace it: the same send is built again, and it is only sped up
once you sign it and send it by radio like any other. It also shows **Ask
the exit if it is in a block**. The exit looks it up on its server and
answers by radio.

A transaction built and signed somewhere else can still go by radio too:
**Scan to broadcast**, scan it, **send by radio**. The phone shows every
address and amount it pays, but can't check its signatures or fee, so compare
them with your signer first. While one built on this
phone waits for its signature, only that one is accepted, its signatures
checked against the coins it spends, and it is checked again, with the
network it was built for, at the moment you send it; **Start over** clears
it.

Both phones must use the same bitcoin network (Settings, Network). An exit
on mobile data only needs **Also use mobile data** turned on in Settings.

### What the exit checks

The exit's own node passes a transaction on without checking its signatures.
So before broadcasting, the exit asks a bitcoin server to test it,
mempool.space by default, or your own server, through Tor when Tor is on.
The server sees each transaction it tests.

Only two answers stop a send, a bad signature or other broken script, and a
fee rate over 10,000 sat/vB. Depending on the server's version, a script
that breaks only the network's relay rules may be sent on with a warning
instead. Any other refusal, a low fee for example, is sent on with a
warning, and its signatures may be unchecked, since the server checks scripts
last. If the server can't answer in time, for example when it is down or
slow, or your own server runs another network, the send goes on untested.

A warning shows in the exit's list once its node takes the transaction, and
on the sender beside the exit's answer while it still waits on that send.
The same server gives the fee rates and answers "is it in a block?".

On the exit's Radio tab, **Use a bitcoin server** turns all of this off, and
new sends then go out with no server test, shown as not checked in the
exit's list. A send goes untested the same way when the server can't answer.
Then a badly signed one, from anyone whose radio reaches the exit, is passed
on too, and some of the bitcoin nodes your exit talks to may disconnect it
for that.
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
<td align="center"><img src="readme/exit-radio.png" alt="Radio tab on the exit phone with the radios it has heard" width="250"></td>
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
- **Not tried on real phones and radios yet:** stopping a send halfway, the
  check of the exit radio's key, the fee rates and answers the exit sends by
  radio, the server test on the exit, speed it up, and a fee rate under
  1 sat/vB. Tests on a computer cover these.
- **Not tried at all yet:** distance between the radios; a message passed
  through other radios on the way to the exit; and any radio other than the
  T-Echo.

## Limits today

- **Someone at the end needs internet.** The bitcoin network runs over the
  internet, so a transaction only counts once it reaches an exit that has
  it. Everyone else can be offline.
- **Your wallet needs internet before you go offline.** The sender phone
  has to read your coins while it is online. After that, an outage of any length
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
- **The app never starts a whole payment again by itself.** A part the exit
  radio doesn't confirm is tried up to 3 times. If no exit answers, you can't tell
  whether it was sent: the exit may have sent it and lost its answer. A
  transaction built on this phone stays on it: scan the signed one from your
  signer again and send it when an exit can be reached. Sending the same one
  twice can't pay twice. If you tap **Start over** instead, the next
  transaction spends a coin of that one, so only one of the two can go
  through. Give it a higher fee rate, or the network may refuse it.
  When the two would share no coin, such as from another wallet, and both
  pay the same address, the app asks before it goes on.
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
- [x] The exit has a bitcoin server test each send first, and stops an
      absurd fee or a bad signature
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
- [ ] Test the T-Beam, T-Deck Plus, T3-S3 and T1000-E
