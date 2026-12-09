"""Swipe across a view found by resource-id (e.g. a slider): tap_id.py ID FROM_FRAC TO_FRAC  (fractions of its width, RTL-aware)."""
import re, subprocess, sys
rid, a, b = sys.argv[1], float(sys.argv[2]), float(sys.argv[3])
subprocess.run(["adb", "shell", "uiautomator", "dump", "/sdcard/ui.xml"], capture_output=True)
xml = subprocess.run(["adb", "exec-out", "cat", "/sdcard/ui.xml"], capture_output=True, text=True).stdout
m = re.search(r'resource-id="' + re.escape(rid) + r'"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
if not m: print("not found", rid); sys.exit(1)
x1, y1, x2, y2 = map(int, m.groups()); y = (y1 + y2) // 2
# RTL slider: value grows to the left
xa = int(x2 - (x2 - x1) * a); xb = int(x2 - (x2 - x1) * b)
subprocess.run(["adb", "shell", "input", "swipe", str(xa), str(y), str(xb), str(y), "900"])
print("swiped", rid, xa, "->", xb)
