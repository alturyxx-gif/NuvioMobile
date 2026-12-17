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
out vec4 o;
vec2 levelSize;
float cost(vec2 centre, vec2 v) {
  float s = 0.0;
  for (int y = 0; y < 8; y++) {
    for (int x = 0; x < 8; x++) {
      vec2 q = centre + (vec2(float(x), float(y)) - 3.5) * 1.5;
      s += abs(texture(uA, (q - 0.5 * v) / levelSize).r - texture(uB, (q + 0.5 * v) / levelSize).r);
    }
  }
  return s / 64.0;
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
    for (int step = 2; step >= 1; step--) {
      vec2 base = bestV;
      for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
          if (dx == 0 && dy == 0) continue;
          vec2 v = base + vec2(float(dx), float(dy)) * float(step);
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
     * Mean matching cost of the finest field, written as 0..1 = cost * 4 into one RGBA8 pixel
     * (always readable with glReadPixels). A high cost means a scene cut.
     */
    const val COST = """#version 300 es
precision highp float;
uniform sampler2D uField;
out vec4 o;
void main() {
  ivec2 s = textureSize(uField, 0);
  float sum = 0.0;
  for (int y = 0; y < s.y; y++) for (int x = 0; x < s.x; x++) sum += texelFetch(uField, ivec2(x, y), 0).b;
  o = vec4(clamp(sum / float(s.x * s.y) * 4.0, 0.0, 1.0), 0.0, 0.0, 1.0);
}"""

    /** One output frame at time uT between A (0) and B (1). */
    const val WARP = """#version 300 es
precision highp float;
uniform sampler2D uA;
uniform sampler2D uB;
uniform sampler2D uField;
uniform vec2 uVecScale;   // level-0 pixels -> output pixels
uniform float uGuard;     // 1 = ghost guard on
out vec4 o;
uniform float uT;
void main() {
  vec2 size = vec2(textureSize(uA, 0));
  vec2 fieldUv = gl_FragCoord.xy / uVecScale / 8.0 / vec2(textureSize(uField, 0));
  vec2 v = texture(uField, fieldUv).rg * uVecScale;
  vec2 uv = gl_FragCoord.xy / size;
  vec4 a = texture(uA, uv - uT * v / size);
  vec4 b = texture(uB, uv + (1.0 - uT) * v / size);
  o = mix(a, b, uT);
  if (uGuard > 0.5) {
    // Ghost guard: where the two motion-compensated samples disagree, the vector is wrong
    // (fast limbs, things appearing from behind others) and a blend would show two faint
    // copies. Take the nearer real frame's pixel instead: a little local judder, no smear.
    // Judged over a 3x3 neighbourhood so single noisy pixels don't flicker.
    float e = 0.0;
    for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) {
      vec2 d = vec2(float(dx), float(dy)) * 2.0 / size;
      e += dot(abs(texture(uA, uv + d - uT * v / size).rgb - texture(uB, uv + d + (1.0 - uT) * v / size).rgb), vec3(0.3333));
    }
    float w = smoothstep(0.06, 0.16, e / 9.0);
    vec4 near = uT < 0.5 ? texture(uA, uv) : texture(uB, uv);
    o = mix(o, near, w);
  }
}"""
}
