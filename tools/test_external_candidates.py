"""Verify DeX-style IME fallback on a dedicated Android emulator.

Install the debug APK and its androidTest fixture APK and enable the debug
version's external candidate accessibility service before running. Create a
secondary emulator display without a local IME (for example, console command
multidisplay add 1 1280 800 160 11). Pass Android's display ID, which can differ
from the console slot. This runs outside instrumentation so the system keeps
the real accessibility service bound.
"""
import argparse
import base64
import os
from pathlib import Path
import re
import shlex
import subprocess
import time


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default="emulator-5558")
    parser.add_argument("--display", type=int, required=True)
    args = parser.parse_args()
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
               or Path.home() / "AppData/Local/Android/Sdk")
    adb = sdk / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")

    def command(*parts):
        return subprocess.check_output([adb, "-s", args.serial, *parts], encoding="utf-8", timeout=60)

    def shell(*parts):
        return command("shell", shlex.join(map(str, parts)))

    def await_state(label, check):
        deadline = time.monotonic() + 40
        while time.monotonic() < deadline:
            if result := check():
                return result
            time.sleep(0.5)
        raise RuntimeError(f"Timed out: {label}\n{diagnostic()}")

    if not args.serial.startswith("emulator-") or command("emu", "avd", "name").splitlines()[0].strip() not in (
        "DualKeyRegression", "DualKeyTest"
    ) or args.display <= 0:
        raise SystemExit("Provide a secondary display on the dedicated test emulator.")

    package = "io.github.user03715910.dualkey.debug"
    namespace = "io.github.user03715910.dualkey"
    ime = f"{package}/{namespace}.ime.DualKeyService"
    receiver = f"{package}.test/{namespace}.fixtures.LifecycleFixtureActivity$FinishReceiver"
    fixture = receiver.split("$", 1)[0]

    def diagnostic():
        return shell("dumpsys", "activity", "service", ime)

    def fixture_state():
        return shell("dumpsys", "activity", fixture)

    def text():
        if match := re.search(r"FixtureText64:[ \t]*([A-Za-z0-9+/=]+)", fixture_state()):
            return base64.b64decode(match[1]).decode("utf-8")
        return ""

    def panel_windows():
        return [block for block in re.split(r"(?m)^\s*Window #\d+ ", shell("dumpsys", "window", "windows"))
                if "DualKey hardware candidates" in block.split("\n", 1)[0]]

    def ime_on_phone():
        state = shell("dumpsys", "input_method")
        return bool(re.search(rf"mCurClient=.*mSelfReportedDisplayId={args.display}\}}", state)
                    and "mCurTokenDisplayId=0" in state and "editor=true" in diagnostic())

    def external_panel():
        state = diagnostic()
        windows = panel_windows()
        if len(windows) != 1 or f"mDisplayId={args.display} " not in windows[0] or "route=external" not in state:
            return None
        return re.search(r"bounds=Rect\((\d+), (\d+) - (\d+), (\d+)\)", state)

    shell("ime", "enable", ime)
    shell("ime", "set", ime)
    shell("am", "start", "-W", "-n", f"{package}/{namespace}.settings.MainActivity")
    await_state("external candidate service bound", lambda: "DualKey 外部画面の変換候補" in shell("dumpsys", "accessibility"))
    try:
        shell("am", "start", "-S", "-W", "--display", args.display, "-f", "0x10008000", "-n", fixture)
        sizes = re.findall(r"(?:Physical|Override) size: (\d+)x(\d+)", shell("wm", "size", "-d", args.display))
        width, height = map(int, sizes[-1])
        # Starting an activity need not promote an untrusted secondary display.
        shell("input", "-d", args.display, "tap", width // 2, height // 2)
        await_state("the fixture has focus on the secondary display", lambda: "windowFocus=true" in fixture_state())
        shell("am", "broadcast", "-n", receiver, "--es", "command", "edit")
        await_state("the system attached the external editor to the phone IME", ime_on_phone)
        shell("input", "-d", args.display, "keyevent", "KEYCODE_KANA")
        shell("input", "-d", args.display, "text", "kyou")
        await_state("external editor contains the reading", lambda: text() == "きょう")
        shell("input", "-d", args.display, "keyevent", 62)
        bounds = tuple(map(int, await_state("a single candidate window on the external display", external_panel).groups()))
        assert text() == "今日"
        assert "anchor=caret" in diagnostic()
        # The shell's wm density command can report the primary density for
        # a virtual display. Read the target's logical display metrics instead.
        display = re.search(rf"mBaseDisplayInfo=DisplayInfo.*displayId {args.display},[^\n]*density (\d+) ",
                            shell("dumpsys", "display"))
        if display is None:
            raise RuntimeError(f"Display {args.display} has no reported density.")
        density = int(display[1])
        # The list's title occupies 25 dp, its first row 36 dp and top padding 4 dp.
        shell("input", "-d", args.display, "tap", (bounds[0] + bounds[2]) // 2, bounds[1] + 47 * density // 160)
        await_state("clicking the monitor candidate commits and closes it",
                    lambda: not panel_windows() and "converting=false" in diagnostic() and text() == "今日")
        print(f"PASS: IME display 0, editor and tappable candidate display {args.display}, bounds {bounds}")
    finally:
        shell("am", "broadcast", "-n", receiver, "--es", "command", "close")


if __name__ == "__main__":
    main()
