"""Join demo pieces into one MP4 (H.264, 30 fps) and a README GIF.

plan.json: {"size":[W,H], "out":"docs/demo/name", "items":[
   {"still":"card.png","dur":4},
   {"video":"rec.webm","start":1.2,"end":9.0,"speed":1.0},
   {"video":"rec.mp4","start":0,"end":30,"speed":2.0,"panel":"panel.png","screen":[x,y,w,h]}  # phone screen on a panel
]}
Usage: python3 compose.py plan.json
"""
import json, os, subprocess, sys, tempfile

plan = json.load(open(sys.argv[1]))
W, H = plan["size"]; out = plan["out"]
os.makedirs(os.path.dirname(out) or ".", exist_ok=True)
tmp = tempfile.mkdtemp()
ENC = ["-c:v", "libx264", "-crf", "20", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-r", "30", "-an"]

def run(cmd):
    r = subprocess.run(cmd, capture_output=True, text=True)
    if r.returncode != 0:
        print(" ".join(cmd)); print(r.stderr[-3000:]); sys.exit(1)

parts = []
for i, it in enumerate(plan["items"]):
    dst = f"{tmp}/p{i:03d}.mp4"; part = dst + ".part.mp4"
    if "still" in it:
        d = it["dur"]
        vf = f"scale={W}:{H},format=yuv420p,loop=-1:1,trim=duration={d},fade=t=in:st=0:d=0.4,fade=t=out:st={d-0.4}:d=0.4"
        run(["ffmpeg", "-y", "-loglevel", "error", "-framerate", "30", "-i", it["still"], "-vf", vf, *ENC, part])
    elif "panel" in it:
        x, y, w, h = it["screen"]; sp = it.get("speed", 1.0)
        fc = (f"[1:v]trim=start={it['start']}:end={it['end']},setpts=(PTS-STARTPTS)/{sp},fps=30,scale={w}:{h}[s];"
              f"[0:v][s]overlay={x}:{y}:shortest=1,format=yuv420p,fade=t=in:st=0:d=0.3")
        run(["ffmpeg", "-y", "-loglevel", "error", "-loop", "1", "-framerate", "30", "-i", it["panel"], "-i", it["video"],
             "-filter_complex", fc, *ENC, part])
    else:
        sp = it.get("speed", 1.0)
        vf = (f"trim=start={it['start']}:end={it['end']},setpts=(PTS-STARTPTS)/{sp},fps=30,"
              f"scale={W}:{H}:force_original_aspect_ratio=decrease,pad={W}:{H}:(ow-iw)/2:(oh-ih)/2:color=0x0b1220,format=yuv420p")
        run(["ffmpeg", "-y", "-loglevel", "error", "-i", it["video"], "-vf", vf, *ENC, part])
    os.replace(part, dst); parts.append(dst)
    print("piece", i, "ok")

lst = f"{tmp}/list.txt"
open(lst, "w").write("".join(f"file '{p}'\n" for p in parts))
mp4 = out + ".mp4"
run(["ffmpeg", "-y", "-loglevel", "error", "-f", "concat", "-safe", "0", "-i", lst, "-c", "copy", "-movflags", "+faststart", mp4 + ".part.mp4"])
os.replace(mp4 + ".part.mp4", mp4)
dur = float(subprocess.run(["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", mp4],
                           capture_output=True, text=True).stdout.strip())
print(f"{mp4}: {dur:.1f} s, {os.path.getsize(mp4)/1e6:.1f} MB")

# README GIF: keep it under ~9 MB (GitHub shows big GIFs slowly)
for width, fps, speed in [(720, 8, 1.0), (640, 7, 1.25), (560, 6, 1.5), (480, 5, 2.0)]:
    gif = out + ".gif"
    vf = (f"setpts=PTS/{speed},fps={fps},scale={width}:-1:flags=lanczos,split[a][b];"
          f"[a]palettegen=max_colors=128:stats_mode=diff[p];[b][p]paletteuse=dither=bayer:bayer_scale=4:diff_mode=rectangle")
    run(["ffmpeg", "-y", "-loglevel", "error", "-i", mp4, "-vf", vf, gif])
    mb = os.path.getsize(gif) / 1e6
    print(f"{gif}: {width}px {fps}fps x{speed}: {mb:.1f} MB")
    if mb <= 9: break
