# Finds cut-free stretches (>= 2.5 s) with the most motion in a remote film, 4 spots at a time.
import subprocess, numpy as np, sys
from concurrent.futures import ThreadPoolExecutor
url = open(sys.argv[1]).read().strip()
W, H = 240, 100
def probe(t):
    raw = subprocess.run(["ffmpeg", "-v", "error", "-ss", str(t), "-i", url, "-frames:v", "120", "-fps_mode", "passthrough",
                          "-vf", f"scale={W}:{H}", "-f", "rawvideo", "-pix_fmt", "gray", "-"], capture_output=True).stdout
    n = len(raw) // (W * H)
    if n < 70: return None
    f = np.frombuffer(raw[: n * W * H], np.uint8).reshape(n, H, W).astype(np.float32)
    d = np.array([np.abs(f[i + 1] - f[i]).mean() for i in range(n - 1)])
    cut = d > np.maximum(4 * np.median(d) + 6, 12)
    best = None; start = 0
    for i in range(len(d) + 1):
        if i == len(d) or cut[i]:
            if i - start >= 60:
                m = float(np.median(d[start:i]))
                if best is None or m > best[0]: best = (m, start, i - start)
            start = i + 1
    return (t, best)
with ThreadPoolExecutor(4) as ex:
    out = [r for r in ex.map(probe, range(300, 7500, 180)) if r and r[1]]
for t, (m, s, n) in out: print(t, round(m, 2), s, n, flush=True)
out.sort(key=lambda r: -r[1][0])
print("BEST", [(t, round(m, 2), s, n) for t, (m, s, n) in out[:8]])
