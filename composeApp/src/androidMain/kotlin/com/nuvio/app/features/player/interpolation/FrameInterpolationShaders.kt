package com.nuvio.app.features.player.interpolation

/**
 * GLSL ES 3.00 passes for motion-compensated frame interpolation.
 *
 * These are the shaders tuned offline on real film frames (docs/plans/frame-interpolation.md):
 * a luma pyramid, coarse-to-fine bilateral block matching centred on the frame being made,
 * a 3x3 vector median per level, and one warp per output frame that pulls each pixel from
 * both neighbours along its vector and blends them by time.
 */
internal object FrameInterpolationShaders {
    /** Block size of the motion field, in pixels of the pyramid level it lives on. */
    const val BLOCK = 8

    const val VERTEX = """#version 300 es
in vec2 aPos;
void main() { gl_Position = vec4(aPos, 0.0, 1.0); }"""

    /** Copies a frame (any colour format) into a texture this effect owns. */
    const val COPY = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
out vec4 o;
void main() { o = texelFetch(uSrc, ivec2(gl_FragCoord.xy), 0); }"""

    /**
     * A real frame to an output, through the zoom-mode mapping: output pixel -> source uv =
     * outUv * uUvScale + uUvOffset (crop for zoom, whole frame for stretch).
     */
    const val PLACE = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uOutSize;
uniform vec2 uUvScale;
uniform vec2 uUvOffset;
out vec4 o;
void main() { o = texture(uSrc, gl_FragCoord.xy / uOutSize * uUvScale + uUvOffset); }"""

    /** RGB -> luma at the destination size (half the frame for level 0). */
    const val LUMA = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uDstSize;
out vec4 o;
void main() {
  vec3 c = texture(uSrc, gl_FragCoord.xy / uDstSize).rgb;
  o = vec4(dot(c, vec3(0.2126, 0.7152, 0.0722)), 0.0, 0.0, 1.0);
}"""

    /** 2x2 box downsample of a single-channel texture. */
    const val DOWN = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
out vec4 o;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy) * 2;
  ivec2 m = textureSize(uSrc, 0) - 1;
  float s = texelFetch(uSrc, min(p, m), 0).r + texelFetch(uSrc, min(p + ivec2(1, 0), m), 0).r
          + texelFetch(uSrc, min(p + ivec2(0, 1), m), 0).r + texelFetch(uSrc, min(p + ivec2(1, 1), m), 0).r;
  o = vec4(s * 0.25, 0.0, 0.0, 1.0);
}"""

    /**
     * Bilateral block matching: pixel p of the new frame comes from A(p - v/2) and B(p + v/2).
     * One vector per 8x8 block of this level. rg = vector in this level's pixels, b = cost.
     */
    const val MATCH = """#version 300 es
precision highp float;
uniform sampler2D uA;
uniform sampler2D uB;
uniform sampler2D uPrev;
uniform vec2 uPrevScale;
uniform float uHasPrev;
uniform float uSearch;
uniform float uLambda;
uniform float uSubpel;   // 1 on the finest level: refine to 1/4 pixel
uniform sampler2D uTemporal;  // previous frame pair's finest field (same size as this one)
uniform float uHasTemporal;   // 1 on the finest level when the previous pair is usable
uniform sampler2D uState;     // previous pair's STATE (b = 1 if that pair was a cut)
out vec4 o;
vec2 levelSize;
float cost(vec2 centre, vec2 v) {
  // 32 samples in a checkerboard over a 12x12 window: half the work of all 64, same accuracy.
  float s = 0.0;
  for (int y = 0; y < 8; y++) {
    for (int x = (y & 1); x < 8; x += 2) {
      vec2 q = centre + (vec2(float(x), float(y)) - 3.5) * 1.5;
      s += abs(texture(uA, (q - 0.5 * v) / levelSize).r - texture(uB, (q + 0.5 * v) / levelSize).r);
    }
  }
  return s / 32.0;
}
vec2 prevAt(vec2 block) {
  vec2 pb = (block + 0.5) * uPrevScale;
  return texture(uPrev, pb / vec2(textureSize(uPrev, 0))).rg * 2.0;
}
void main() {
  levelSize = vec2(textureSize(uA, 0));
  vec2 block = floor(gl_FragCoord.xy);
  vec2 centre = (block + 0.5) * 8.0;
  vec2 bestV = vec2(0.0);
  float best = 1e9;
  if (uHasPrev > 0.5) {
    vec2 pred = prevAt(block);
    for (int dy = -1; dy <= 1; dy++) {
      for (int dx = -1; dx <= 1; dx++) {
        vec2 v = prevAt(block + vec2(float(dx), float(dy)));
        float c = cost(centre, v) + uLambda * length(v - pred);
        if (c < best) { best = c; bestV = v; }
      }
    }
    float c0 = cost(centre, vec2(0.0)) + uLambda * length(pred);
    if (c0 < best) { best = c0; bestV = vec2(0.0); }
    if (uHasTemporal > 0.5 && texelFetch(uState, ivec2(0), 0).b < 0.5) {
      // Last pair's vectors here and around: motion is steady over time, and on repeating
      // patterns (bars, fences) several matches look alike; preferring last pair's choice
      // stops the picture from wobbling between them. A small bonus breaks near-ties.
      ivec2 ts = textureSize(uTemporal, 0) - 1;
      for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
          if (dx != 0 && dy != 0) continue;
          vec2 v = texelFetch(uTemporal, clamp(ivec2(block) + ivec2(dx, dy), ivec2(0), ts), 0).rg;
          float c = cost(centre, v) + uLambda * length(v - pred) - 0.002;
          if (c < best) { best = c; bestV = v; }
        }
      }
    }
    // Refinement around the best: 2 and 1 pixels, then 1/2 and 1/4 on the finest level so
    // the two frames line up exactly (a 1-pixel misalignment blurs the blend).
    float steps[4] = float[4](2.0, 1.0, 0.5, 0.25);
    int nSteps = uSubpel > 0.5 ? 4 : 2;
    for (int si = 0; si < nSteps; si++) {
      vec2 base = bestV;
      for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
          if (dx == 0 && dy == 0) continue;
          vec2 v = base + vec2(float(dx), float(dy)) * steps[si];
          float c = cost(centre, v) + uLambda * length(v - pred);
          if (c < best) { best = c; bestV = v; }
        }
      }
    }
  } else {
    int r = int(uSearch);
    for (int dy = -r; dy <= r; dy++) {
      for (int dx = -r; dx <= r; dx++) {
        vec2 v = vec2(float(dx), float(dy)) * 2.0;
        float c = cost(centre, v) + uLambda * 0.25 * length(v);
        if (c < best) { best = c; bestV = v; }
      }
    }
  }
  o = vec4(bestV, cost(centre, bestV), 1.0);
}"""

    /** 3x3 component-wise vector median; keeps the cost channel. */
    const val MEDIAN = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
out vec4 o;
void sort2(inout float a, inout float b) { float t = min(a, b); b = max(a, b); a = t; }
float med9(float v[9]) {
  sort2(v[1], v[2]); sort2(v[4], v[5]); sort2(v[7], v[8]);
  sort2(v[0], v[1]); sort2(v[3], v[4]); sort2(v[6], v[7]);
  sort2(v[1], v[2]); sort2(v[4], v[5]); sort2(v[7], v[8]);
  sort2(v[0], v[3]); sort2(v[5], v[8]); sort2(v[4], v[7]);
  sort2(v[3], v[6]); sort2(v[1], v[4]); sort2(v[2], v[5]);
  sort2(v[4], v[7]); sort2(v[4], v[2]); sort2(v[6], v[4]);
  sort2(v[4], v[2]);
  return v[4];
}
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  ivec2 m = textureSize(uSrc, 0) - 1;
  float xs[9]; float ys[9];
  int i = 0;
  for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) {
    vec2 v = texelFetch(uSrc, clamp(p + ivec2(dx, dy), ivec2(0), m), 0).rg;
    xs[i] = v.x; ys[i] = v.y; i++;
  }
  o = vec4(med9(xs), med9(ys), texelFetch(uSrc, p, 0).b, 1.0);
}"""

    /**
     * Scene-cut decision on the GPU (no read-back, which would stall the pipeline): mean matching
     * cost of the finest field, against an absolute threshold and the shot's running average.
     * Output (1x1): r = running average, g = 1 when the average is set, b = 1 for a cut, a = cost.
     */
    const val STATE = """#version 300 es
precision highp float;
uniform sampler2D uField;
uniform sampler2D uPrevState;
uniform float uHasPrevState;
uniform float uCutCost;
uniform float uJumpFactor;
uniform float uJumpMin;
out vec4 o;
void main() {
  ivec2 s = textureSize(uField, 0);
  float sum = 0.0;
  for (int y = 0; y < s.y; y++) for (int x = 0; x < s.x; x++) sum += texelFetch(uField, ivec2(x, y), 0).b;
  float c = sum / float(s.x * s.y);
  vec4 p = texelFetch(uPrevState, ivec2(0), 0);
  float avg = (uHasPrevState > 0.5 && p.g > 0.5) ? p.r : 0.0;
  bool cut = c > uCutCost || (avg > 0.0 && c > uJumpMin && c > avg * uJumpFactor);
  float next = cut ? avg : (avg == 0.0 ? c : avg * 0.8 + c * 0.2);
  o = vec4(next, next > 0.0 ? 1.0 : 0.0, cut ? 1.0 : 0.0, c);
}"""

    /** One output frame at time uT between A (0) and B (1). */
    const val WARP = """#version 300 es
precision highp float;
uniform sampler2D uA;
uniform sampler2D uB;
uniform sampler2D uField;
uniform vec2 uVecScale;   // level-0 pixels -> output pixels
uniform float uGuard;     // 1 = ghost guard on
uniform float uCubic;     // 1 = Catmull-Rom sampling (sharp), 0 = bilinear
uniform float uBlendK;    // blend steepness: 1 = linear in time, 2 = lean on the nearer frame
uniform float uSnap;      // 1 = move pixels by whole pixels only (keeps film grain intact)
uniform float uIdentity;  // 1 = output is the source frame as is (fit); 0 = zoom/stretch mapping
uniform sampler2D uState; // this pair's STATE: b = 1 for a scene cut
uniform vec2 uOutSize;
uniform vec2 uUvScale;
uniform vec2 uUvOffset;
out vec4 o;
uniform float uT;
// Catmull-Rom (bicubic) sampling in 9 bilinear fetches. Bilinear sampling between pixels
// averages neighbours and softens every made frame; this keeps detail.
vec4 sharpSample(sampler2D tex, vec2 uv, vec2 size) {
  if (uCubic < 0.5) return texture(tex, uv);
  vec2 sp = uv * size;
  vec2 p1 = floor(sp - 0.5) + 0.5;
  vec2 f = sp - p1;
  vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
  vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
  vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
  vec2 w3 = f * f * (-0.5 + 0.5 * f);
  vec2 w12 = w1 + w2;
  vec2 p0 = (p1 - 1.0) / size;
  vec2 p3 = (p1 + 2.0) / size;
  vec2 p12 = (p1 + w2 / w12) / size;
  vec4 r = texture(tex, vec2(p0.x, p0.y)) * w0.x * w0.y
         + texture(tex, vec2(p12.x, p0.y)) * w12.x * w0.y
         + texture(tex, vec2(p3.x, p0.y)) * w3.x * w0.y
         + texture(tex, vec2(p0.x, p12.y)) * w0.x * w12.y
         + texture(tex, vec2(p12.x, p12.y)) * w12.x * w12.y
         + texture(tex, vec2(p3.x, p12.y)) * w3.x * w12.y
         + texture(tex, vec2(p0.x, p3.y)) * w0.x * w3.y
         + texture(tex, vec2(p12.x, p3.y)) * w12.x * w3.y
         + texture(tex, vec2(p3.x, p3.y)) * w3.x * w3.y;
  return max(r, vec4(0.0));
}
void main() {
  vec2 srcSize = vec2(textureSize(uA, 0));
  // Source pixel this output pixel shows (the same pixel when the output is the frame as is).
  vec2 P = uIdentity > 0.5 ? gl_FragCoord.xy : (gl_FragCoord.xy / uOutSize * uUvScale + uUvOffset) * srcSize;
  vec2 size = vec2(textureSize(uA, 0));
  vec2 fieldUv = P / uVecScale / 8.0 / vec2(textureSize(uField, 0));
  vec2 v = texture(uField, fieldUv).rg * uVecScale;
  vec2 uv = P / size;
  if (texelFetch(uState, ivec2(0), 0).b > 0.5) {
    // Scene cut: never blend two shots; show the nearer real frame.
    o = uT < 0.5 ? texture(uA, uv) : texture(uB, uv);
    return;
  }
  vec4 a;
  vec4 b;
  if (uSnap > 0.5) {
    // Whole-pixel moves copy pixels exactly, grain included; resampling between pixels
    // smooths grain, and smooth made frames between grainy real ones flicker.
    ivec2 m = textureSize(uA, 0) - 1;
    a = texelFetch(uA, clamp(ivec2(floor(P - uT * v)), ivec2(0), m), 0);
    b = texelFetch(uB, clamp(ivec2(floor(P + (1.0 - uT) * v)), ivec2(0), m), 0);
  } else {
    a = sharpSample(uA, uv - uT * v / size, size);
    b = sharpSample(uB, uv + (1.0 - uT) * v / size, size);
  }
  // Leaning on the nearer frame keeps made frames as sharp as real ones: frames near a real
  // frame come from it alone, only frames near the middle mix (mixing two slightly different
  // images washes out detail, and sharp/soft alternation reads as shimmer).
  float wB = clamp((uT - 0.5) * uBlendK + 0.5, 0.0, 1.0);
  o = mix(a, b, wB);
  if (uGuard > 0.5) {
    // Ghost guard: where the two motion-compensated samples disagree, the vector is wrong
    // (fast limbs, things appearing from behind others) and a blend would show two faint
    // copies. Take the nearer real frame's pixel instead: a little local judder, no smear.
    // Judged over 5 points (centre and a cross) so single noisy pixels don't flicker.
    float e = 0.0;
    for (int k = 0; k < 5; k++) {
      vec2 d = (k == 0 ? vec2(0.0) : (k == 1 ? vec2(2.0, 0.0) : (k == 2 ? vec2(-2.0, 0.0) : (k == 3 ? vec2(0.0, 2.0) : vec2(0.0, -2.0))))) / size;
      e += dot(abs(texture(uA, uv + d - uT * v / size).rgb - texture(uB, uv + d + (1.0 - uT) * v / size).rgb), vec3(0.3333));
    }
    float w = smoothstep(0.06, 0.16, e / 5.0);
    vec4 near = uT < 0.5 ? texture(uA, uv) : texture(uB, uv);
    o = mix(o, near, w);
  }
}"""
}
