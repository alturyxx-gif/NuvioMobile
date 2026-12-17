# Picks high-motion frame triplets (no scene cut) from films and saves them as PNGs.
import subprocess, numpy as np, sys, os
media, out = sys.argv[1], sys.argv[2]
specs = {"dune_web": range(600, 9600, 300), "incep_web": range(600, 8700, 300),
         "bb_web": range(200, 3400, 120), "f_21": range(100, 1500, 50)}
W, H = 240, 136
picked = []
for name, times in specs.items():
    cands = []
    for t in times:
        raw = subprocess.run(["ffmpeg", "-v", "error", "-ss", str(t), "-i", f"{media}/{name}.mkv", "-frames:v", "24",
                              "-fps_mode", "passthrough", "-vf", f"scale={W}:{H}", "-f", "rawvideo", "-pix_fmt", "gray", "-"],
                             capture_output=True).stdout
        n = len(raw) // (W * H)
        f = np.frombuffer(raw[: n * W * H], np.uint8).reshape(n, H, W).astype(np.float32)
        for i in range(n - 2):
            d12 = np.abs(f[i] - f[i + 1]).mean(); d23 = np.abs(f[i + 1] - f[i + 2]).mean()
            d13 = np.abs(f[i] - f[i + 2]).mean()
            if min(d12, d23) < 1.0: continue          # duplicated / static frames
            if max(d12, d23) > 2.5 * min(d12, d23): continue  # cut or flash
            if d13 > 40: continue                     # likely a cut
            blend = np.mean(((f[i] + f[i + 2]) / 2 - f[i + 1]) ** 2)
            cands.append((blend, t, i))
    cands.sort(reverse=True)
    chosen, used = [], set()
    for blend, t, i in cands:                         # hardest first, one per timestamp
        if t in used: continue
        used.add(t); chosen.append((t, i, blend))
        if len(chosen) == 6: break
    for t, i, blend in chosen:
        for k in range(3):
            subprocess.run(["ffmpeg", "-v", "error", "-ss", str(t), "-i", f"{media}/{name}.mkv", "-fps_mode", "passthrough",
                            "-vf", f"select=eq(n\\,{i + k}),scale=960:-2", "-frames:v", "1", "-y",
                            f"{out}/{name}_{t}_{k + 1}.png"], check=True)
        print(name, t, i, round(float(blend), 1), flush=True)
