"""Outside-in physical IME panel tests, only on named, disposable Android emulators.

Install the Android app and its matching androidTest APK (--variant release for the signed APK).
On API 30+ add a non-local-IME virtual monitor:
    adb -s emulator-5558 emu multidisplay add 1 1280 800 160 11
Use Android's logical display ID (dumpsys display), not necessarily console slot 1.
With the app's accessibility bridge separately enabled, run --mode bridge; with it disabled
run --mode no-bridge and --mode local. --mode primary uses the bridge on the phone with
the monitor attached; after removing it, --mode single tests normal standalone phone behavior. This script never enables an accessibility service, and never reads app/user input.
In --mode resize, with bridge ON, only the secondary WM logical size is changed and restored.
Orientation and density are not changed. Only its dedicated test editor reports enumerated fixture states; no clipboard, UI dump or logs.
Exit 2 explicitly marks unsupported platform/prerequisite, not a successful test.
"""
import argparse
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import time

NAMESPACE = "io.github.user03715910.dualkey"
ALLOWED_AVDS = ("DualKeyRegression", "DualKeyTest")


class Unsupported(Exception):
    pass


def require(value, message):
    if not value:
        raise AssertionError(message)
    return value


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default="emulator-5558")
    parser.add_argument("--display", type=int, help="logical secondary display ID, not needed for --mode single")
    parser.add_argument("--variant", choices=("debug", "release"), default="debug")
    parser.add_argument("--mode", choices=("primary", "bridge", "no-bridge", "local", "single", "resize"), default="bridge")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial) or (args.mode != "single" and (args.display or 0) <= 0):
        raise Unsupported("Requires a dedicated Android emulator and a positive logical monitor ID.")
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
               or Path.home() / "AppData/Local/Android/Sdk")
    adb = sdk / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")

    def command(*parts):
        # Keep system diagnostics out of reports: they can include unrelated framework metadata.
        return subprocess.check_output([adb, "-s", args.serial, *parts], encoding="utf-8", errors="replace", timeout=75)

    def shell(*parts):
        return command("shell", shlex.join(map(str, parts)))

    if command("emu", "avd", "name").splitlines()[0].strip() not in ALLOWED_AVDS or "1" not in (
            shell("getprop", "ro.kernel.qemu").strip(), shell("getprop", "ro.boot.qemu").strip()):
        raise Unsupported("This is not an allow-listed test emulator.")
    if int(shell("getprop", "ro.build.version.sdk").strip()) < 30:
        raise Unsupported("Multi-display hardware IME verification needs Android 11 or later.")
    package = NAMESPACE + (".debug" if args.variant == "debug" else "")
    fixture_package = package + ".test"
    fixture = fixture_package + "/" + NAMESPACE + ".fixtures.DisplayEditorFixture"
    def component(cls):
        return package + "/" + (cls[len(package):] if cls.startswith(package + ".") else cls)

    # ime enable/set matches the registered InputMethodInfo ID, not equivalent long component strings.
    ime = component(NAMESPACE + ".ime.DualKeyService")
    bridge_class = NAMESPACE + ".ime.ExternalCandidateService"
    for pkg in (package, fixture_package):
        if not shell("pm", "path", pkg).strip().startswith("package:"):
            raise Unsupported("Missing " + pkg + "; install matching app and test APKs.")
    enabled = shell("settings", "get", "secure", "enabled_accessibility_services").strip()
    active = any(c in (component(bridge_class),package+"/"+bridge_class) for c in enabled.split(":"))
    if (args.mode in ("bridge", "primary", "resize") and not active) or (args.mode in ("no-bridge", "local") and active):
        raise Unsupported("Set the selected variant's optional accessibility bridge "
                          + ("on" if args.mode in ("bridge", "primary", "resize") else "off") + " on the emulator for this case.")

    def size(display):
        s = shell("wm", "size", "-d", display)
        found = re.findall(r"(?:Physical|Override) size:\s*(\d+)x(\d+)", s)
        if not found:
            raise Unsupported(f"Logical display {display} has no usable reported size.")
        return tuple(map(int, found[-1]))

    if args.mode == "single":
        if args.display is not None:
            raise Unsupported("--mode single requires the virtual monitor to be removed; omit --display.")
        screens = shell("cmd", "display", "get-displays")
        if set(re.findall(r"(?m)^\s*Display id (\d+):[^\n]*\bstate ON\b", screens)) != {"0"}:
            raise Unsupported("Standalone test requires confirmed display 0 only; remove virtual monitor first.")
    else:
        size(args.display)

    def wait(label, get, timeout=22, setup=False):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            result = get()
            if result:
                return result
            time.sleep(.20)
        if setup:
            raise Unsupported(label)
        raise AssertionError("Timed out: " + label)

    def diagnostic():
        return shell("dumpsys", "activity", "service", ime)

    pattern = re.compile(r"DualKeyCase id=(\w+) display=(\d+) focused=(true|false) editor=(true|false) "
                         r"value=(\w+) composing=(true|false) box=(-?\d+),(-?\d+),(-?\d+),(-?\d+)")

    def state(case, display):
        # Limit activity dump to our test-only component; fixture emits no raw text.
        for entry in pattern.finditer(shell("dumpsys", "activity", fixture)):
            tag, did, focused, editor, value, composing, *box = entry.groups()
            if tag == case and int(did) == display and int(box[2]) > int(box[0]) and int(box[3]) > int(box[1]):
                return focused == "true", editor == "true", value, composing == "true", tuple(map(int, box))
        return None

    def panels():
        result = []
        for block in re.split(r"(?m)^\s*Window #\d+\s+", shell("dumpsys", "window", "windows"))[1:]:
            if "DualKey hardware candidates" not in block.split("\n", 1)[0]:
                continue
            if "mHasSurface=false" in block or "mViewVisibility=0x8" in block:
                continue
            on = re.search(r"\bmDisplayId=(\d+)\b", block)
            box = re.search(r"\bframe=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", block)
            if not on or not box:
                raise AssertionError("Cannot verify window's real display and WM frame.")
            result.append((int(on[1]), tuple(map(int, box.groups()))))
        return result

    def verify_client(display, expect_fallback=False):
        s = shell("dumpsys", "input_method")
        client = re.search(r"(?m)^\s*mCurClient=.*?mSelfReportedDisplayId=(\d+)", s)
        token = re.search(r"\bmCurTokenDisplayId=(\d+)\b", s)
        if not client or not token or int(client[1]) != display or "editor=true" not in diagnostic():
            return None
        if expect_fallback and int(token[1]) != 0:
            raise Unsupported("OS is providing a local IME on the monitor; this does not test external fallback.")
        return True

    def focus(case, display):
        field = wait(f"{case}: synthetic editor on requested logical display {display}",
                     lambda: state(case, display), setup=True)[4]
        l,t,r,b = field
        shell("input", "-d", display, "tap", (l+r)//2, (t+b)//2)
        wait(f"{case}: OS focus on editor", lambda: (state(case, display) or (False, False))[:2] == (True, True),
             setup=True)
        wait(f"{case}: OS input client routed to requested logical display",
             lambda: verify_client(display, display != 0), setup=True)

    def start(case, display, no_anchor=False):
        reply = shell("am", "start", "-W", "--display", display, "-f", "0x18080000", "-n", fixture,
                      "-d", "dualkey-test://case/"+case, "--es", "case", case,
                      "--ez", "noAnchor", str(no_anchor).lower())
        if "Permission Denial" in reply or "SecurityException" in reply or "Error:" in reply or "Exception" in reply:
            raise Unsupported("Android did not allow the synthetic editor launch on the requested display.")
        focus(case, display)

    def assert_state(case, display, value, composing=None):
        def current():
            s = state(case, display)
            return s and s[2] == value and (composing is None or s[3] == composing)
        wait(f"{case}: fixture value={value}, composing={composing}", current)

    def key(display, *names):
        shell("input", "-d", display, "keyevent", *names)

    def read_and_convert(case, display):
        # Fresh synthetic field; prevent any keystroke going elsewhere after an OS focus change.
        focus(case, display)
        assert_state(case, display, "empty")
        key(display, "KEYCODE_KANA")
        shell("input", "-d", display, "text", "kyou")
        assert_state(case, display, "reading")
        key(display, "KEYCODE_SPACE")
        assert_state(case, display, "converted")

    def panel(case, display, expected_anchor="caret"):
        def target():
            windows = panels()
            if len(windows) != 1 or windows[0][0] != display:
                return None
            status = diagnostic()
            return windows[0][1] if (f"anchor={expected_anchor}" in status and
                                      f"display={display}," in status) else None
        bounds = wait(f"{case}: exactly one panel on logical display {display}, anchor={expected_anchor}", target)
        box = state(case, display)[4]
        w, h = size(display)
        l,t,r,b = bounds
        require(0<=l<r<=w and 0<=t<b<=h, f"{case}: panel outside display: {bounds}, display={(w,h)}")
        require(b <= box[1], f"{case}: expected above compact editor with room, field={box}, panel={bounds}")
        print(f"  {case}: display={display} anchor={expected_anchor} field={box} wm_panel={bounds}",flush=True)
        return bounds

    def settle_no_misroute(case, forbidden=None, duration=.8):
        end = time.monotonic()+duration
        while time.monotonic()<end:
            ws = panels()
            require((not ws if forbidden is None else all(d!=forbidden for d,b in ws)),
                    f"{case}: unexpected candidate display(s): {[d for d,b in ws]}")
            time.sleep(.10)

    def finish(case, display, click=None):
        if click:
            l,t,r,b = click
            # The heading is 25dp, padding 4dp, first row 36dp. This fixture has ample space.
            line = re.search(rf"mBaseDisplayInfo=DisplayInfo[^\n]*?displayId {display},[^\n]*?density (\d+)\b",
                             shell("dumpsys", "display"))
            if not line:
                raise Unsupported(f"Logical display {display} has no verifiable density for tapping.")
            shell("input", "-d", display, "tap", (l+r)//2, min(b-1,t+round(47*int(line[1])/160)))
        else:
            key(display, "KEYCODE_ENTER")
        assert_state(case, display, "converted", False)
        wait(case+": conversion closed", lambda: "converting=false" in diagnostic() and not panels())

    def resize_monitor():
        # A real change to the logical display, not a window resize or a rotation claim.
        display=args.display
        def config():
            raw=shell("wm","size","-d",display)
            physical=re.search(r"Physical size:\s*(\d+)x(\d+)",raw)
            override=re.search(r"Override size:\s*(\d+)x(\d+)",raw)
            if not physical:
                raise Unsupported("Cannot read the monitor's original physical/override WM size safely.")
            return tuple(map(int,physical.groups())), tuple(map(int,override.groups())) if override else None
        physical,original_override=config()
        old=original_override or physical
        def fmt(dims): return f"{dims[0]}x{dims[1]}"
        # Keep landscape/portrait and a useful minimum editor area.
        if min(old)<540:
            raise Unsupported(f"Logical monitor {old} is too small for a reliable non-rotating shrink.")
        new=tuple(2*(dim*4//10) for dim in old)
        start("resize",display); read_and_convert("resize",display)
        old_field=state("resize",display)[4]
        panel("resize",display)
        try:
            try:
                answer=shell("wm","size",fmt(new),"-d",display)
            except subprocess.CalledProcessError as e:
                raise Unsupported("This emulator rejected a secondary-display WM size change.") from e
            if any(msg in answer.lower() for msg in ("exception","error:","permission denial","unsupported")):
                raise Unsupported("This Android build rejects a secondary-display WM size change.")
            wait("secondary logical size did not change; resize unsupported on this AVD",
                 lambda: size(display)==new,timeout=8,setup=True)
            def relaid():
                field=state("resize",display)
                return field if field and field[4]!=old_field else None
            current=wait("synthetic editor did not re-layout on the resized monitor",relaid,timeout=12)
            require(current[2] in ("empty","reading","converted"),"Unexpected text state after resizing.")
            # On some images a configuration change restarts input and ends the composing span.
            # Detect this explicitly, rather than carrying an old panel/coordinates forward.
            def settled():
                current=state("resize",display)
                if not current or current[4]==old_field: return None
                status=diagnostic()
                if current[2]=="converted" and current[3] and "converting=true" in status:
                    return "preserved"
                if "converting=false" in status and current[2] in ("empty","reading","converted"):
                    return "restart"
                return None
            outcome=wait("stable editing state after secondary display resized",settled,timeout=12)
            require(all(d==display for d,_ in panels()),"A panel migrated onto the phone during resize.")
            if outcome=="preserved":
                name="resize"
            else:
                wait("old panel left open when composition ended after resize",lambda: not panels())
                name="resizedagain"
                start(name,display); read_and_convert(name,display)
            verified=panel(name,display)
            finish(name,display)
            note="same conversion survived" if outcome=="preserved" else "composition ended; fresh conversion checked"
            evidence=f"{fmt(old)} -> {fmt(new)}; {note}; verified WM bounds={verified}"
        finally:
            if config()!=(physical,original_override):
                shell("wm","size",fmt(original_override) if original_override else "reset","-d",display)
            wait("original secondary-display WM configuration not restored",
                 lambda: config()==(physical,original_override),timeout=8)
        print(f"PASS resize only (not rotation): {evidence}; restored {fmt(old)}.",flush=True)

    previous = shell("settings", "get", "secure", "default_input_method").strip()
    shell("ime", "enable", ime)
    shell("ime", "set", ime)
    try:
        if args.mode == "resize":
            resize_monitor()
            return
        if args.mode == "local":
            runner = fixture_package + "/androidx.test.runner.AndroidJUnitRunner"
            test = NAMESPACE + ".LocalDisplayEditorTest#ownSettingsFieldAnchorsWithoutBridge"
            outcome = shell("am","instrument","-w","-e","class",test,"-e","dualkeyDisplay",args.display,runner)
            require(bool(re.search(r"OK \(1 test\)",outcome)),
                    "Local own-editor instrumentation did not pass: "+ "\n".join(
                        s for s in outcome.splitlines() if "AssertionError" in s or "Exception:" in s)[:500])
            print("PASS local: owned settings test field, external display, no optional bridge.")
            return
        if args.mode in ("primary", "single"):
            start("phone",0); read_and_convert("phone",0)
            panel("phone",0); finish("phone",0)
            print("PASS "+args.mode+": phone candidate above active field, Space/Enter commit.")
            return
        if args.mode == "no-bridge":
            start("external",args.display); read_and_convert("external",args.display)
            settle_no_misroute("unverified third-party external: no floating panel")
            finish("external",args.display)
            start("phone",0); read_and_convert("phone",0)
            settle_no_misroute("unverified phone with second display: no floating panel")
            finish("phone",0)
            print("PASS no-bridge: no misrouted panel on either display; Space/Enter committed on each.")
            return
        # Both editors are instances of the same application, same Activity class and same field ID.
        start("monitor",args.display); read_and_convert("monitor",args.display)
        panel("monitor",args.display)
        start("phone",0)
        wait("old monitor overlay detached after same-package focus change",lambda: all(d!=args.display for d,_ in panels()))
        # Cross-check both live tasks still exist on different displays, rather than one task migrating.
        require(state("monitor",args.display), "OS removed original monitor task; same-package test not established.")
        read_and_convert("phone",0); panel("phone",0); finish("phone",0)
        start("monitorclick",args.display); read_and_convert("monitorclick",args.display)
        finish("monitorclick",args.display,click=panel("monitorclick",args.display))
        start("noanchor",args.display,True); read_and_convert("noanchor",args.display)
        # A provider refusing caret requests must never lead to a stale caret or a phone overlay.
        time.sleep(.4)
        if panels():
            panel("noanchor",args.display,expected_anchor="editor")
        else:
            settle_no_misroute("missing anchor, no overlay")
        finish("noanchor",args.display)
        print("PASS bridge: same-package external→phone→external, tap/Enter, missing-caret safe path.")
    finally:
        if args.mode != "local":
            shell("am","force-stop",fixture_package)
        if previous and previous != "null" and previous != ime:
            shell("ime","set",previous)


if __name__ == "__main__":
    try:
        main()
    except Unsupported as error:
        print("UNAVAILABLE:",error,file=sys.stderr)
        sys.exit(2)
