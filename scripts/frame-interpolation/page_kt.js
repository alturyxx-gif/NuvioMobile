// Same pass graph as FrameInterpolationShaderProgram.kt, with the same texture formats
// (R16F luma, RGBA16F fields, RGBA8 frames, cost read back from one RGBA8 pixel).
/* global KT_VERTEX, KT_COPY, KT_LUMA, KT_DOWN, KT_MATCH, KT_MEDIAN, KT_COST, KT_WARP */
const gl = document.createElement('canvas').getContext('webgl2', { preserveDrawingBuffer: true });
gl.getExtension('EXT_color_buffer_float');
const tri = gl.createBuffer();
gl.bindBuffer(gl.ARRAY_BUFFER, tri);
gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 3, -1, -1, 3]), gl.STATIC_DRAW);
const progs = {};
function prog(fs) {
  if (progs[fs]) return progs[fs];
  const mk = (t, s) => { const sh = gl.createShader(t); gl.shaderSource(sh, s); gl.compileShader(sh);
    if (!gl.getShaderParameter(sh, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(sh)); return sh; };
  const p = gl.createProgram(); gl.attachShader(p, mk(gl.VERTEX_SHADER, KT_VERTEX)); gl.attachShader(p, mk(gl.FRAGMENT_SHADER, fs));
  gl.bindAttribLocation(p, 0, 'aPos'); gl.linkProgram(p);
  if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(p));
  return (progs[fs] = p);
}
function tex(w, h, kind, data = null) {
  const t = gl.createTexture(); gl.bindTexture(gl.TEXTURE_2D, t);
  if (kind === 'rgba8') gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, w, h, 0, gl.RGBA, gl.UNSIGNED_BYTE, data);
  else if (kind === 'r16f') gl.texImage2D(gl.TEXTURE_2D, 0, gl.R16F, w, h, 0, gl.RED, gl.HALF_FLOAT, null);
  else gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA16F, w, h, 0, gl.RGBA, gl.HALF_FLOAT, null);
  for (const [k, v] of [[gl.TEXTURE_MIN_FILTER, gl.LINEAR], [gl.TEXTURE_MAG_FILTER, gl.LINEAR], [gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE], [gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE]]) gl.texParameteri(gl.TEXTURE_2D, k, v);
  t.w = w; t.h = h; return t;
}
const fbo = gl.createFramebuffer();
function run(fs, dst, texs, f = {}, v2 = {}) {
  const p = prog(fs); gl.useProgram(p);
  gl.bindFramebuffer(gl.FRAMEBUFFER, fbo); gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, dst, 0);
  gl.viewport(0, 0, dst.w, dst.h);
  let u = 0;
  for (const [k, t] of Object.entries(texs)) { gl.activeTexture(gl.TEXTURE0 + u); gl.bindTexture(gl.TEXTURE_2D, t); gl.uniform1i(gl.getUniformLocation(p, k), u++); }
  for (const [k, x] of Object.entries(f)) gl.uniform1f(gl.getUniformLocation(p, k), x);
  for (const [k, x] of Object.entries(v2)) gl.uniform2f(gl.getUniformLocation(p, k), x[0], x[1]);
  gl.bindBuffer(gl.ARRAY_BUFFER, tri); gl.enableVertexAttribArray(0); gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 0, 0);
  gl.drawArrays(gl.TRIANGLES, 0, 3);
}
function readF(t) {
  gl.bindFramebuffer(gl.FRAMEBUFFER, fbo); gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, t, 0);
  const o = new Float32Array(t.w * t.h * 4); gl.readPixels(0, 0, t.w, t.h, gl.RGBA, gl.FLOAT, o); return o;
}
function readRgba8(t) {
  gl.bindFramebuffer(gl.FRAMEBUFFER, fbo); gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, t, 0);
  const o = new Uint8Array(t.w * t.h * 4); gl.readPixels(0, 0, t.w, t.h, gl.RGBA, gl.UNSIGNED_BYTE, o); return o;
}
// Defaults = what the app ships (FrameInterpolationEffect.kt).
window.GUARD = 1; window.SUBPEL = 1; window.CUBIC = 0; window.BLENDK = 100; window.TEMPORAL = 1; window.SNAP = 1;
const LEVELS = 5, BLOCK = 8, SEARCH = 4, LAMBDA = 0.002, CUT_COST = 0.06;
function pyramid(frame, w, h) {
  // Same as the app: half size, quarter size above 2048 px wide.
  const dv = window.DIV || (w > 2048 ? 4 : 2);
  const lv = []; let lw = Math.floor((w + dv - 1) / dv), lh = Math.floor((h + dv - 1) / dv);
  for (let i = 0; i < LEVELS; i++) { lv.push(tex(lw, lh, 'r16f')); lw = Math.floor((lw + 1) / 2); lh = Math.floor((lh + 1) / 2); }
  run(KT_LUMA, lv[0], { uSrc: frame }, {}, { uDstSize: [lv[0].w, lv[0].h] });
  for (let i = 1; i < LEVELS; i++) run(KT_DOWN, lv[i], { uSrc: lv[i - 1] });
  return lv;
}
const zeroField = tex(1, 1, 'rgba16f');
function motion(pa, pb, temporal, prevState) {
  let prev = null;
  const fields = [];
  for (let l = LEVELS - 1; l >= 0; l--) {
    const fw = Math.floor((pa[l].w + BLOCK - 1) / BLOCK), fh = Math.floor((pa[l].h + BLOCK - 1) / BLOCK);
    const raw = tex(fw, fh, 'rgba16f'), med = tex(fw, fh, 'rgba16f');
    run(KT_MATCH, raw, { uA: pa[l], uB: pb[l], uPrev: prev || zeroField, uTemporal: (l === 0 && temporal) || zeroField, uState: prevState || zeroField },
      { uHasPrev: prev ? 1 : 0, uSearch: SEARCH, uLambda: LAMBDA, uSubpel: l === 0 ? window.SUBPEL : 0, uHasTemporal: l === 0 && temporal ? window.TEMPORAL : 0 }, { uPrevScale: prev ? [prev.w / fw, prev.h / fh] : [1, 1] });
    run(KT_MEDIAN, med, { uSrc: raw });
    prev = med; fields[l] = med;
  }
  const st = tex(1, 1, 'rgba16f');
  run(KT_STATE, st, { uField: fields[0], uPrevState: prevState || zeroField }, { uHasPrevState: prevState ? 1 : 0, uCutCost: CUT_COST, uJumpFactor: 3, uJumpMin: 0.02 });
  for (let l = 1; l < LEVELS; l++) gl.deleteTexture(fields[l]);
  const px = readF(st);
  return { field: fields[0], state: st, cost: px[3], cut: px[2] > 0.5 };
}
async function load(url) {
  // Raw pixel values: no colour management (it shifted every frame by ~9 levels).
  const blob = await (await fetch(url)).blob();
  const img = await createImageBitmap(blob, { colorSpaceConversion: 'none', premultiplyAlpha: 'none' });
  const c = document.createElement('canvas'); c.width = img.width; c.height = img.height;
  const ctx = c.getContext('2d', { colorSpace: 'srgb' }); ctx.drawImage(img, 0, 0); const d = ctx.getImageData(0, 0, img.width, img.height);
  const f = new Uint8Array(d.data.length), row = img.width * 4;
  for (let y = 0; y < img.height; y++) f.set(d.data.subarray(y * row, (y + 1) * row), (img.height - 1 - y) * row);
  return { w: img.width, h: img.height, data: f };
}
function sharp(px, w, h) { let s = 0, n = 0; for (let y = 1; y < h; y++) for (let x = 1; x < w; x++) { const i = (y * w + x) * 4, l = (p) => 0.2126 * px[p] + 0.7152 * px[p + 1] + 0.0722 * px[p + 2]; s += Math.abs(l(i) - l(i - 4)) + Math.abs(l(i) - l(i - w * 4)); n++; } return s / n; }
function psnr(a, b) { let s = 0, n = 0; for (let i = 0; i < a.length; i += 4) for (let c = 0; c < 3; c++) { const d = a[i + c] - b[i + c]; s += d * d; n++; } return 10 * Math.log10(65025 / (s / n)); }
function toPng(px, w, h) {
  const c = document.createElement('canvas'); c.width = w; c.height = h; const ctx = c.getContext('2d');
  const id = ctx.createImageData(w, h), row = w * 4;
  for (let y = 0; y < h; y++) id.data.set(px.subarray(y * row, (y + 1) * row), (h - 1 - y) * row);
  ctx.putImageData(id, 0, 0); return c.toDataURL('image/png');
}
function interp(A, B, t, forceCut) {
  const ta = tex(A.w, A.h, 'rgba8', A.data), tb = tex(B.w, B.h, 'rgba8', B.data);
  const fa = tex(A.w, A.h, 'rgba8'), fb = tex(A.w, A.h, 'rgba8');
  run(KT_COPY, fa, { uSrc: ta }); run(KT_COPY, fb, { uSrc: tb });
  const pa = pyramid(fa, A.w, A.h), pb = pyramid(fb, A.w, A.h);
  const m = motion(pa, pb, null, null);
  const out = tex(A.w, A.h, 'rgba8');
  const cut = forceCut === undefined ? m.cut : forceCut;
  if (cut) run(KT_COPY, out, { uSrc: t < 0.5 ? fa : fb });
  else run(KT_WARP, out, { uA: fa, uB: fb, uField: m.field, uState: m.state }, { uT: t, uGuard: window.GUARD ?? 1, uCubic: window.CUBIC, uBlendK: window.BLENDK, uSnap: window.SNAP, uIdentity: 1 }, { uVecScale: [A.w / pa[0].w, A.h / pa[0].h] });
  const px = readRgba8(out);
  for (const x of [ta, tb, fa, fb, out, m.field, m.state, ...pa, ...pb]) gl.deleteTexture(x);
  return { px, cost: m.cost, cut };
}
window.evaluate = async (base, opts) => {
  const [A, M, B] = await Promise.all([1, 2, 3].map(i => load(`${base}_${i}.png`)));
  const t0 = performance.now(); const r = interp(A, B, 0.5); const ms = performance.now() - t0;
  const blend = new Uint8Array(A.data.length); for (let i = 0; i < blend.length; i++) blend[i] = (A.data[i] + B.data[i] + 1) >> 1;
  const res = { repeat: { psnr: psnr(B.data, M.data) }, blend: { psnr: psnr(blend, M.data) }, mc: { psnr: psnr(r.px, M.data), ms, cost: r.cost, cut: r.cut, sharp: sharp(r.px, A.w, A.h) / sharp(M.data, A.w, A.h) } };
  if (opts.save) res.png = toPng(r.px, A.w, A.h);
  return res;
};
// Clip rendering, as the phone does it: motion once per pair, the previous pair's field
// offered as a candidate (dropped after a cut).
let pair = null, prevField = null, prevState = null;
window.renderFrame = async (ua, ub, t, forceCut) => {
  if (t === 0) { const A = await load(ua); return { png: toPng(A.data, A.w, A.h), cut: 0, cost: 0 }; }
  const key = ua + '|' + ub;
  if (!pair || pair.key !== key) {
    if (pair) {
      if (prevField) gl.deleteTexture(prevField);
      if (prevState) gl.deleteTexture(prevState);
      prevField = pair.field; prevState = pair.state;
      for (const x of [pair.fa, pair.fb, ...pair.pa, ...pair.pb]) gl.deleteTexture(x);
    }
    const A = await load(ua), B = await load(ub);
    const ta = tex(A.w, A.h, 'rgba8', A.data), tb = tex(B.w, B.h, 'rgba8', B.data);
    const fa = tex(A.w, A.h, 'rgba8'), fb = tex(A.w, A.h, 'rgba8');
    run(KT_COPY, fa, { uSrc: ta }); run(KT_COPY, fb, { uSrc: tb }); gl.deleteTexture(ta); gl.deleteTexture(tb);
    const pa = pyramid(fa, A.w, A.h), pb = pyramid(fb, A.w, A.h);
    const m = motion(pa, pb, prevField, prevState);
    const cut = forceCut === undefined ? m.cut : forceCut;
    pair = { key, w: A.w, h: A.h, fa, fb, pa, pb, field: m.field, state: m.state, cost: m.cost, cut };
  }
  const out = tex(pair.w, pair.h, 'rgba8');
  if (pair.cut) run(KT_COPY, out, { uSrc: t < 0.5 ? pair.fa : pair.fb });
  else run(KT_WARP, out, { uA: pair.fa, uB: pair.fb, uField: pair.field, uState: pair.state }, { uT: t, uGuard: window.GUARD ?? 1, uCubic: window.CUBIC, uBlendK: window.BLENDK, uSnap: window.SNAP, uIdentity: 1 }, { uVecScale: [pair.w / pair.pa[0].w, pair.h / pair.pa[0].h] });
  const px = readRgba8(out); gl.deleteTexture(out);
  return { png: toPng(px, pair.w, pair.h), cut: pair.cut ? 1 : 0, cost: pair.cost };
};
window.pairCost = async (ua, ub) => {
  const A = await load(ua), B = await load(ub);
  return interp(A, B, 0.5).cost;
};
