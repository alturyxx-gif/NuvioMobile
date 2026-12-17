# Frame interpolation (ExoPlayer, experimental)

Settings → Playback → Frame interpolation. ExoPlayer only, off by default, per device.

## What it does

24 fps video plays at 60 fps (or the highest rate up to 60 that suits the screen) with
in-between frames made on the GPU, the way TVs do motion smoothing. Real frames pass through
unchanged; only the frames between them are new.

It runs as a Media3 `GlEffect` (`FrameInterpolationEffect`) in ExoPlayer's video effects
pipeline, the same pipeline the libass subtitle effect uses. Subtitles are drawn after it, so
they appear on every output frame.

## How it works

Per pair of real frames A and B (24 times a second):

1. Copy B, build a 5-level luma pyramid (level 0 = half size, R16F).
2. Bilateral block matching, coarsest to finest: for each 8x8 block of the frame being made,
   find the vector v where A(p - v/2) and B(p + v/2) agree best. The coarsest level searches
   ±4 pixels exhaustively; finer levels try the coarser level's 9 surrounding vectors and zero,
   then refine by ±2 and ±1 pixels. A small penalty keeps vectors close to their neighbours.
3. A 3x3 vector median after each level removes outliers.
4. Scene cut check: the mean matching cost (read back as one RGBA8 pixel). Above 0.06, or
   three times the shot's recent average, the pair is treated as a cut and not interpolated.

Per output frame at time t between A and B: one warp pass, pixel = mix(A(p − t·v), B(p + (1−t)·v), t)
with v bilinearly sampled from the block field.

Ghost guard: where the two motion-compensated samples disagree over a 3x3 neighbourhood (mean
difference 0.06 → 0.16), the vector is wrong (fast limbs, occlusion) and a blend would show two
see-through copies. Those pixels take the nearer real frame instead: a little local judder, no
smear. It costs 1.2 dB of PSNR (27.9 → 26.7 on live action) because PSNR rewards soft blends, but
the result looks clearly better on fast action (Inception fight test clip).

No interpolation: across seeks and stream changes, across gaps longer than 2.5 frame
intervals, or when the video is already within 1.25x of the target rate.

## Shimmer and blur fix (The Housemaid, 1080p)

Testing on a phone showed shimmering and blur on motion. Measured on three 5-second 1080p
clips from The Housemaid (gate with iron bars, dark fight, slow table scene) as each made
frame's sharpness relative to the real frames around it (100% = as sharp; the gap shows up
as pulsing between sharp real and soft made frames):

| | gate | dark fight | table |
|---|---|---|---|
| first APK (blend, bilinear) | 96.7% | 62.8% | 84.7% |
| + bicubic, 1/4-pixel motion | 98.9% | 69.2% | 89.1% |
| + nearer frame only, last pair's motion as a candidate | — | 77.9% | 93.6% |
| + whole-pixel moves (shipped) | 101.5% | 82.7% | 96.5% |

The main cause was film grain: blending two frames averages their independent grain away
(and resampling between pixels smooths it), so made frames were smoother than real ones and
the grain flickered at 60 fps, worst in dark grainy scenes. Each made frame now comes from
the nearer real frame only, moved by whole pixels, which copies grain exactly. Vectors are
refined to 1/4 pixel at the motion level, and the previous pair's vectors are offered as
candidates so repeating patterns (bars, fences) don't flip between equally good matches.
Above 2048 px wide, motion is estimated at quarter size so 4K costs about the same as 1080p.

The playback stats overlay (Advanced settings) shows an Interpolation line: frames made,
pairs, cuts, outputs skipped for lack of a free buffer, and the time to estimate motion for
one pair (sampled, includes GPU time).

## Results (offline, on real film frames)

Tested by dropping a real frame and recreating it from its neighbours (twice the real gap, so
harder than playback). 24 high-motion, cut-free moments picked automatically from Dune Part
Two, Inception, Breaking Bad and Frieren (960 px wide). PSNR against the real frame:

| | repeat frame | 50/50 blend | interpolated |
|---|---|---|---|
| Live action (18) | 20.8 dB | 22.3 dB | **27.9 dB** |
| All (24) | 20.8 dB | 23.0 dB | 27.7 dB |

Anime drawn on twos scores below a blend because the real middle frame is a held drawing;
the interpolated frames themselves look clean.

Scene cuts: 16 of 18 synthetic cuts detected by the absolute threshold alone. On four
4-second test clips (Dune, Inception x2, Breaking Bad) the absolute threshold plus the jump rule
caught all 8 real cuts (cost ≥ 0.028) with no false cuts (real motion ≤ 0.017). Without the
jump rule 6 of them were blended, which looks like heavy smearing.

Tried and dropped: per-pixel vector choice at edges (+0.3 dB with an occlusion fallback, +0.0 dB
without it), the occlusion fallback itself (lower PSNR), larger search, 3 or 4 levels, other
smoothness penalties.

## Cost estimate (1080p)

Motion estimation ≈ 37 M texture fetches per real frame; each output frame ≈ 6 M. At 24→60
that is about 2.6 G fetches/s, a small fraction of a recent phone GPU. 4K is four times that
and untested. Memory: about 8 full-size frames (64 MB at 1080p SDR, 128 MB in HDR).

## Not verified yet

Nothing here has run on a phone: there is no GPU or emulator in the environment it was built
in. Needs checking on a device:

- Smoothness and frame pacing (do the extra frames arrive in time; any stutter).
- GPU time per frame and battery/heat.
- HDR10, HDR10+ and Dolby Vision through the effects pipeline (likely HDR10 or SDR output on
  some phones).
- 4K.
- Seeking, pausing, PiP and subtitle timing.

## Test tools

`scripts/frame-interpolation/` runs the shipped GLSL (parsed from
`FrameInterpolationShaders.kt`) in headless Chromium WebGL2 with the same texture formats:

```
node scripts/frame-interpolation/ktshaders.js composeApp/src/androidMain/kotlin/com/nuvio/app/features/player/interpolation/FrameInterpolationShaders.kt scripts/frame-interpolation/shaders_kt.js
python3 -I scripts/frame-interpolation/pick.py <media dir> <frames dir>     # pick test triplets
node scripts/frame-interpolation/harness.js <frames dir>                     # score
node scripts/frame-interpolation/sequence.js <src pngs> <out dir> 23.976 60  # render a clip
```

Chromium needs `--use-angle=swiftshader --enable-unsafe-swiftshader` (set in the scripts).
