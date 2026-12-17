# Flicker in still areas: where the two real frames agree (nothing moves), a made frame
# should look like them. Reports how far made frames stray from the real frames there,
# next to how much the real frames themselves differ (grain/noise), in 8-bit levels.
import subprocess, numpy as np, sys, glob
src, out, sfps = sys.argv[1], sys.argv[2], float(sys.argv[3])
def g(p):
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", p, "-f", "rawvideo", "-pix_fmt", "gray", "-"], capture_output=True).stdout
    w, h = map(int, subprocess.run(["ffprobe", "-v", "error", "-show_entries", "stream=width,height", "-of", "csv=p=0", p], capture_output=True, text=True).stdout.split(","))
    return np.frombuffer(raw, np.uint8).reshape(h, w).astype(np.float32)
def box(x, r=4):
    k = np.ones(2 * r + 1) / (2 * r + 1)
    x = np.apply_along_axis(lambda m: np.convolve(m, k, "same"), 0, x)
    return np.apply_along_axis(lambda m: np.convolve(m, k, "same"), 1, x)
srcs = sorted(glob.glob(src + "/*.png")); outs = sorted(glob.glob(out + "/*.png"))
made, real = [], []
for n in range(0, len(outs), 3):
    pos = n * sfps / 60; i = int(pos + 1e-6); t = pos - i
    if t < 1e-3 or i + 1 >= len(srcs): continue
    a, b, o = g(srcs[i]), g(srcs[i + 1]), g(outs[n])
    still = box(np.abs(a - b)) < 3          # local average change under 3 levels: a still area
    if still.mean() < 0.05: continue
    near = a if t < 0.5 else b
    made.append(np.abs(o - near)[still].mean()); real.append(np.abs(a - b)[still].mean())
print(f"still areas: made frame vs nearer real {np.mean(made):.2f} levels (real-to-real {np.mean(real):.2f})")
