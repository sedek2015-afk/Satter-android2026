"""Download the test photos/videos listed in tests/media.tsv from Wikimedia Commons.

Photos: 1280 px thumbnails. Videos: a 12 s clip, 960 px wide, H.264 (needs ffmpeg).
Writes an ATTRIBUTION.md next to the files with links to each Commons page (author + license there).
Usage: python3 tests/fetch_media.py OUT_DIR [--only-images]
"""
import os, subprocess, sys, time, urllib.parse, urllib.request

UA = "SatterTests/1.0 (https://github.com/sedek2015-afk; test media for an on-device blur app)"
here = os.path.dirname(os.path.abspath(__file__))
out = sys.argv[1]; only_images = "--only-images" in sys.argv
os.makedirs(out, exist_ok=True)

def get(url, path):
    for attempt in range(4):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": UA})
            with urllib.request.urlopen(req, timeout=120) as r, open(path, "wb") as f:
                while True:
                    b = r.read(1 << 20)
                    if not b: break
                    f.write(b)
            return True
        except Exception as e:
            print("  retry", attempt + 1, e); time.sleep(3 + 3 * attempt)
    return False

attr = ["# Test media attribution", "", "All files come from Wikimedia Commons; see each page for author and license.", ""]
ok = 0
for line in open(os.path.join(here, "media.tsv"), encoding="utf-8"):
    if not line.strip() or line.startswith("#"): continue
    kind, name, commons = line.rstrip("\n").split("\t")
    if kind == "video" and only_images: continue
    q = urllib.parse.quote(commons.replace(" ", "_"))
    page = f"https://commons.wikimedia.org/wiki/File:{q}"
    dst = os.path.join(out, name)
    print("fetch", name)
    if kind == "image":
        good = get(f"https://commons.wikimedia.org/wiki/Special:FilePath/{q}?width=1280", dst)
    else:
        raw = dst + ".src"
        good = get(f"https://commons.wikimedia.org/wiki/Special:FilePath/{q}", raw)
        if good:
            good = subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-ss", "8", "-t", "12", "-i", raw,
                                   "-vf", "scale=960:-2", "-an", "-c:v", "libx264", "-profile:v", "baseline",
                                   "-pix_fmt", "yuv420p", "-preset", "veryfast", "-crf", "26", dst]).returncode == 0
            os.remove(raw)
    if good:
        ok += 1; attr.append(f"- `{name}` — [{commons}]({page})")
    else:
        print("  FAILED", name)
open(os.path.join(out, "ATTRIBUTION.md"), "w", encoding="utf-8").write("\n".join(attr) + "\n")
print(f"{ok} files downloaded to {out}")
sys.exit(0 if ok >= 5 else 1)
