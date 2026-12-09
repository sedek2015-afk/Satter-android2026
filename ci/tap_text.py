"""Tap the first on-screen element whose text matches a regex (used for the screen-capture consent dialog)."""
import re, subprocess, sys, time
pat = re.compile(sys.argv[1], re.I)
for attempt in range(int(sys.argv[2]) if len(sys.argv) > 2 else 5):
    subprocess.run(["adb", "shell", "uiautomator", "dump", "/sdcard/ui.xml"], capture_output=True)
    xml = subprocess.run(["adb", "exec-out", "cat", "/sdcard/ui.xml"], capture_output=True, text=True).stdout
    for m in re.finditer(r'<node [^>]*?text="([^"]*)"[^>]*?content-desc="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
        text, desc = m.group(1), m.group(2)
        if (text and pat.fullmatch(text.strip())) or (desc and pat.fullmatch(desc.strip())):
            x1, y1, x2, y2 = map(int, m.groups()[2:])
            print("tap", text or desc, (x1 + x2) // 2, (y1 + y2) // 2)
            subprocess.run(["adb", "shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2)])
            sys.exit(0)
    time.sleep(2)
print("no matching element (dialog may have been auto-approved)")
sys.exit(1)
