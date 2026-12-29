# Contributing

> **Found a bug that could lose or steal someone's coins?** Do not open an issue
> or a pull request for it, both are public. Email `diybitcoin@protonmail.com`.

## Issue or pull request?

| | Issue | Pull request |
|---|---|---|
| What it is | A message that says what is wrong or missing | A change to the code or the docs, ready to be read and merged |
| Open one when | Something didn't work, or you have an idea | You fixed or built it yourself |
| You need | No code, just what you saw | The change, and how you tested it |

Not sure? Open an issue. For anything bigger than a small fix, open an issue
first too, so you don't build something that won't be merged.

Only a question? Ask in the [Telegram chat](https://t.me/DIYbitcoin).

## Opening an issue

[Pick a form](https://github.com/kkdao/btc-offgrid/issues/new/choose), a bug
report or an idea. It asks for what is needed. One problem in each.

**Never post your seed words.** Leave these out too:

- your public key (xpub, zpub or descriptor), it shows all your addresses
- addresses, amounts and transaction ids in a screenshot, cover them first

The log at the bottom of the Radio tab shows your radio's name and region, so
read it before you post it.

## Opening a pull request

1. Fork the repo and start a branch from `main`.
2. Put one fix or one feature in it.
3. Run the checks. You need JDK 17 and the Android SDK.

   ```bash
   ./gradlew detekt lintDebug testDebugUnitTest
   ```

4. Open it against `main` and fill in the form. It asks what you changed and why,
   and how you tested it.
5. For a change to the radio, Bluetooth or the camera, say which phone and radio
   you tried it on. If you had none, say that.

A fix should come with a test that fails without it, where a test can reach it.

btc-offgrid is under the [GNU GPL, version 3](LICENSE), and what you send in is
too.
