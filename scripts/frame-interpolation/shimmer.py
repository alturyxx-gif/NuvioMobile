# Sharpness of each made frame relative to the real frames on either side (1.0 = as sharp),
# and how much it swings from frame to frame (the pulsing that reads as shimmer).
import subprocess, numpy as np, sys, glob, os
src, out, sfps = sys.argv[1], sys.argv[2], float(sys.argv[3])
def sharp(p):
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", p, "-f", "rawvideo", "-pix_fmt", "gray", "-"], capture_output=True).stdout
    w, h = map(int, subprocess.run(["ffprobe", "-v", "error", "-show_entries", "stream=width,height", "-of", "csv=p=0", p], capture_output=True, text=True).stdout.split(","))
    f = np.frombuffer(raw, np.uint8).reshape(h, w).astype(np.float32)
    return np.abs(np.diff(f, axis=0)).mean() + np.abs(np.diff(f, axis=1)).mean()
srcs = sorted(glob.glob(src + "/*.png")); outs = sorted(glob.glob(out + "/*.png"))
cache = {}
def s_src(i):
    if i not in cache: cache[i] = sharp(srcs[i])
    return cache[i]
ratios = []
for n, p in enumerate(outs):
    pos = n * sfps / 60; i = int(pos + 1e-6); t = pos - i
    if t < 1e-3 or i + 1 >= len(srcs): continue
    ratios.append(sharp(p) / ((1 - t) * s_src(i) + t * s_src(i + 1)))
r = np.array(ratios)
print(f"made frames: sharpness {100*r.mean():.1f}% of real (worst 10% {100*np.percentile(r,10):.1f}%), pulse {100*np.abs(1-r).mean():.1f}%")
