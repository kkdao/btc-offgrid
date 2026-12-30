"""Updates the app on an emulator as a user would: the last release is set up, this one goes over it.

walk.py <folder with old.apk and new.apk> <old version> <new version>

Taps by the words on screen, never by place. Leaves a screenshot and the screen's words for each
step in the folder. Fails when the update loses the network or the key, a tab doesn't open, or the
app crashes.
"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

PACKAGE = "com.github.kkdao.btcoffgrid"
ACTIVITY = PACKAGE + "/com.github.jvsena42.mandacaru.presentation.ui.screens.main.MainActivity"
# The public key of the "abandon ... about" test words, on test networks. No coins, nothing secret.
KEY = (
    "[73c5da0a/84h/1h/0h]"
    "tpubDC8msFGeGuwnKG9Upg7DM2b4DaRqg3CUZa5g8v2SRQ6K4NSkxUgd7HsL2XVWbVm39yBA4LAxysQAm397zwQSQoQgewGiYZqrA9DsP4zbQ1M"
)

folder, old_version, new_version = sys.argv[1:4]
step_number = 0


def adb(*args, timeout=180):
    return subprocess.run(["adb", *args], capture_output=True, timeout=timeout).stdout


def shell(command, timeout=60):
    return adb("shell", command, timeout=timeout).decode(errors="replace")


def screen():
    """What is on screen: each node's words, kind and middle point."""
    shell("rm -f /sdcard/u.xml; uiautomator dump /sdcard/u.xml")
    try:
        root = ET.fromstring(adb("exec-out", "cat", "/sdcard/u.xml"))
    except ET.ParseError:
        return []
    found = []
    for node in root.iter("node"):
        words = node.get("text") or node.get("content-desc") or ""
        kind = node.get("class", "").split(".")[-1]
        if words or kind == "EditText":
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
            found.append((words, kind, (x1 + x2) // 2, (y1 + y2) // 2))
    return found


def find(words, kind=None, whole=True):
    for node in screen():
        if (node[0].strip() == words if whole else words in node[0]) and kind in (None, node[1]):
            return node
    return None


def wait_for(words, seconds=60, **how):
    end = time.time() + seconds
    while True:
        node = find(words, **how)
        if node:
            return node
        if time.time() > end:
            stop(f'"{words}" never showed')
        time.sleep(1)


def tap(words, **how):
    node = wait_for(words, **how)
    shell(f"input tap {node[2]} {node[3]}")
    time.sleep(1)


def keep(name):
    """Keeps a picture and the words of the screen now."""
    global step_number
    step_number += 1
    path = f"{folder}/{step_number:02d}-{name}"
    with open(path + ".png", "wb") as f:
        f.write(adb("exec-out", "screencap", "-p"))
    words = [node[0] for node in screen() if node[0]]
    with open(path + ".txt", "w") as f:
        f.write("\n".join(words))
    print(f"== {name}\n   " + " | ".join(words)[:600], flush=True)


def stop(why):
    keep("failed")
    log = adb("logcat", "-d").decode(errors="replace")
    with open(f"{folder}/logcat.txt", "w") as f:
        f.write(log)
    sys.exit("FAILED: " + why)


def install(name):
    out = adb("install", "-r", f"{folder}/{name}", timeout=400).decode()
    if "Success" not in out:
        stop(f"{name} didn't install: {out}")


def open_app():
    shell(f"am start -n {ACTIVITY}")
    wait_for("Settings", kind="TextView")


def app_process():
    return shell(f"pidof {PACKAGE}").strip()


def check_version(version):
    installed = re.search(r"versionName=(\S+)", shell(f"dumpsys package {PACKAGE}"))
    if not installed or installed[1] != version:
        stop(f"the app installed is {installed and installed[1]}, not {version}")


def check_no_crash():
    log = adb("logcat", "-d", "-b", "crash", "-b", "main").decode(errors="replace")
    if re.search(r"FATAL EXCEPTION[^\n]*\n[^\n]*Process: " + re.escape(PACKAGE), log) or f">>> {PACKAGE} <<<" in log:
        stop("the app crashed")


def type_key():
    """Types the key in pieces: the emulator drops letters from a long one."""
    field = next((n for n in screen() if n[1] == "EditText"), None) or stop("no field for the key")
    shell(f"input tap {field[2]} {field[3]}")
    time.sleep(1)
    for i in range(0, len(KEY), 20):
        shell(f"input text '{KEY[i:i + 20]}'")
        time.sleep(1)
    if not any(KEY in n[0] for n in screen()):
        stop("the key wasn't typed whole")
    shell("input keyevent 4")
    time.sleep(1)


def set_up():
    """Signet and a key, as a new user sets them."""
    tap("Settings", kind="TextView")
    tap("Network")
    before = app_process()
    tap("Bitcoin (real money)")
    tap("Signet (test coins, no value)")
    # Picking one restarts the app.
    end = time.time() + 60
    while app_process() in ("", before):
        if time.time() > end:
            stop("the app didn't restart on the new network")
        time.sleep(1)
    open_app()
    keep("network-picked")
    tap("Settings", kind="TextView")
    tap("Public key or descriptor")
    type_key()
    tap("Load")
    wait_for(KEY[21:41], whole=False)
    time.sleep(3)
    keep("key-loaded")


def check_kept(name):
    """Signet and the key are there when the app is opened again."""
    shell(f"am force-stop {PACKAGE}")
    open_app()
    wait_for("Signet")
    keep(name + "-node")
    tap("Settings", kind="TextView")
    tap("Public key or descriptor")
    wait_for("wpkh(" + KEY, whole=False)
    keep(name + "-key")


def check_fee_hint():
    """With no radio connected, the Send card says under the fee rate how to get one from an exit.
    It sits below the first screenful, so the card is scrolled up to it."""
    hint = "No fee rate from an exit yet"
    tap("Wallet", kind="TextView")
    wait_for("wallet", kind="TextView")
    ready = {"Ready to send by radio?", "Radio not connected. Connect it on the Radio tab.",
             "No exit picked. Pick one on the Radio tab."}
    for _ in range(10):
        words = {node[0].strip() for node in screen()}
        if ready and ready <= words:
            keep("new-ready-list")
            ready = set()
        if any(hint in line for line in words):
            break
        shell("input swipe 540 1500 540 1000 300")
        time.sleep(1)
    wait_for(hint, seconds=10, whole=False)
    keep("new-fee-hint")
    if ready:
        stop("the list of what a send by radio needs never showed whole")


def check_exit_shortcut():
    """On an exit the Node tab leads to the list of what it sent. Turned off again after.
    The Radio tab is still scrolled from the step before, so its title is not waited for."""
    tap("Radio", kind="TextView")
    scroll_to("This phone is an exit")
    tap("This phone is an exit")
    time.sleep(2)
    tap("Node", kind="TextView")
    wait_for("This exit has sent nothing for others since the app started.")
    keep("new-exit-shortcut")
    tap("See the list")
    wait_for("Nothing sent yet.", seconds=20)
    keep("new-exit-list")
    scroll_to("This phone is an exit")
    tap("This phone is an exit")
    time.sleep(2)
    tap("Node", kind="TextView")
    wait_for("node", kind="TextView")
    if find("See the list"):
        stop("the exit's shortcut shows on a phone that is no exit")


def check_tab_asked():
    """A tap on the exit's "sent" notification opens the Radio tab. The emulator has no radio
    to make that notification, so its intent is sent by hand: to the open app, then to a closed one."""
    asked = f"am start -n {ACTIVITY} --activity-clear-top --es open_tab RADIO"
    tap("Node", kind="TextView")
    wait_for("node", kind="TextView")
    shell(asked)
    wait_for("radio", kind="TextView")
    keep("new-tab-asked-open")
    shell(f"am force-stop {PACKAGE}")
    shell(asked)
    wait_for("radio", kind="TextView")
    # The opening screen covers the tab for its first four seconds.
    time.sleep(5)
    keep("new-tab-asked-closed")


def check_radio_tab():
    """With no radio connected the Radio tab says how the exit list works and offers no rename:
    a name is only ever written to a connected radio, on a tap. The lists and the name buttons
    themselves need a radio, so ScreenRadioTest draws them from a given state."""
    tap("Radio", kind="TextView")
    wait_for("radio", kind="TextView")
    # The tab is longer than the screen: its words are read at each place on the way down.
    width, height = map(int, re.findall(r"\d+", shell("wm size"))[-2:])
    seen = set()
    for _ in range(8):
        seen.update(node[0].strip() for node in screen())
        shell(f"input swipe {width // 54} {height * 2 // 3} {width // 54} {height // 3} 300")
        time.sleep(1)
    keep("new-radio-foot")
    if "Radios this radio has heard. Pick the exit to send through." not in seen:
        stop("the exit list's first line never showed on the Radio tab")
    for words in ("name this radio as an exit", "take the exit name off", "rename the radio"):
        if any(words in line for line in seen):
            stop(f'"{words}" shows with no radio connected')


def scroll_to(words):
    """Finds words anywhere on a long tab, from its top, where the bar of tabs doesn't cover them.
    Swipes run beside the cards: a slow phone can take one for a tap, and a switch there would turn."""
    width, height = map(int, re.findall(r"\d+", shell("wm size"))[-2:])
    for _ in range(6):
        shell(f"input swipe {width // 54} {height // 3} {width // 54} {height * 3 // 4} 200")
    time.sleep(1)
    for _ in range(10):
        node = find(words)
        if node and height // 20 < node[3] < height * 4 // 5:
            return
        shell(f"input swipe {width // 54} {height * 2 // 3} {width // 54} {height * 5 // 12} 300")
        time.sleep(1)
    stop(f'"{words}" is nowhere on the tab')


def picked_kind():
    """The kind of radio marked on screen: its name comes right after the mark."""
    words = [node[0].strip() for node in screen()]
    return words[words.index("(*)") + 1] if "(*)" in words else None


def check_install():
    """RNode is offered both ways. The emulator has neither Bluetooth nor a cable, and that is said."""
    scroll_to("[ install RNode ]")
    tap("[ install RNode ]")
    scroll_to("[ over Bluetooth ]")
    scroll_to("[ with a USB cable ]")
    keep("new-install-ways")
    tap("[ with a USB cable ]")
    time.sleep(3)
    if not find("No T-Echo on the cable", whole=False):
        stop("nothing says that no radio is on the cable")
    keep("new-install-no-cable")
    scroll_to("[ cancel ]")
    tap("[ cancel ]")
    scroll_to("[ install RNode ]")


def check_radio_kind():
    """The other kind of radio is picked, applies after the restart, and back."""
    restart = "[ restart the app now ]"
    for kind in ("Reticulum", "Meshtastic"):
        scroll_to(kind)
        tap(kind)
        scroll_to("The new choice applies after a restart.")
        scroll_to(restart)
        keep("new-pick-" + kind.lower())
        before = app_process()
        tap(restart)
        end = time.time() + 60
        while app_process() in ("", before):
            if time.time() > end:
                stop(f"the app didn't restart with {kind}")
            time.sleep(1)
        open_app()
        time.sleep(5)
        tap("Radio", kind="TextView")
        wait_for("radio", kind="TextView")
        keep("new-with-" + kind.lower())
        # The panel under the choice: with it on screen, a line that asks for a restart would be too.
        scroll_to("exit to send to")
        if picked_kind() != kind or find("The new choice applies after a restart.") or find(restart):
            stop(f"{kind} was picked and is not in use after the restart")
        if kind == "Reticulum":
            check_install()


def main():
    shell("svc wifi enable; svc data enable; settings put global airplane_mode_on 0")
    adb("uninstall", PACKAGE)
    adb("logcat", "-c")
    install("old.apk")
    check_version(old_version)
    open_app()
    keep("old-first-open")
    set_up()
    check_kept("old")
    check_no_crash()

    install("new.apk")
    check_version(new_version)
    check_kept("new")
    for tab in ("Wallet", "Radio", "Blocks", "Node"):
        tap(tab, kind="TextView")
        # Each screen's title is its tab's name in small letters.
        wait_for(tab.lower(), kind="TextView")
        time.sleep(3)
        keep("new-" + tab.lower())
    check_fee_hint()
    # Before the Radio tab is scrolled: an opened tab is known by its title at the top.
    check_tab_asked()
    check_radio_tab()
    check_radio_kind()
    check_exit_shortcut()
    check_no_crash()
    print(f"PASSED: {old_version} to {new_version}, the network and the key kept, every tab opened, the fee hint shown, no rename offered with no radio, the Radio tab opened when asked for, the kind of radio changed and changed back, the exit's shortcut opened its list")


main()
