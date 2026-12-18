// Usage: node sequence.js <srcDir with 0001.png...> <outDir> <srcFps> <outFps>
const { chromium } = require('playwright');
const fs = require('fs'); const path = require('path');
(async () => {
  const [src, out, srcFps, outFps] = [path.resolve(process.argv[2]), path.resolve(process.argv[3]), +process.argv[4], +process.argv[5]];
  fs.mkdirSync(out, { recursive: true });
  const files = fs.readdirSync(src).filter(f => f.endsWith('.png')).sort();
  const browser = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist', '--allow-file-access-from-files'] });
  const page = await browser.newPage();
  page.on('pageerror', e => console.error('pageerror:', e.message));
  await page.goto('file://' + path.join(__dirname, (process.env.PAGE || 'page_kt') + '.html'));
  const costsFile = path.join(src, '..', 'costs.json');
  const cutAt = !process.env.NOCUTS && fs.existsSync(costsFile) ? Object.fromEntries(JSON.parse(fs.readFileSync(costsFile)).map(o => [o.i, o.cut])) : {};
  await page.evaluate(([g, s, c, k, tm, process_snap, dv]) => { window.GUARD = g; window.SUBPEL = s; window.CUBIC = c; window.BLENDK = k; window.TEMPORAL = +(tm); window.SNAP = +(process_snap); window.DIV = +(dv); }, [+(process.env.GUARD ?? 1), +(process.env.SUBPEL ?? 1), +(process.env.CUBIC ?? 0), +(process.env.BLENDK ?? 100), +(process.env.TEMPORAL ?? 1), +(process.env.SNAP ?? 1), +(process.env.DIV ?? 0)]);
  const total = Math.floor((files.length - 1) * outFps / srcFps);
  let cuts = 0;
  for (let n = 0; n <= total; n++) {
    const pos = n * srcFps / outFps; const i = Math.floor(pos + 1e-6); const t = Math.max(0, pos - i);
    const j = Math.min(i + 1, files.length - 1);
    const r = await page.evaluate(([a, b, tt, fc]) => window.renderFrame(a, b, tt, fc),
      ['file://' + path.join(src, files[i]), 'file://' + path.join(src, files[j]), t < 1e-4 ? 0 : t, cutAt[i + 1]]);
    if (r.cut) { cuts++; console.log(`cut between ${files[i]} and ${files[j]} cost ${r.cost.toFixed(3)}`); }
    fs.writeFileSync(path.join(out, String(n).padStart(5, '0') + '.png'), Buffer.from(r.png.split(',')[1], 'base64'));
  }
  console.log(`rendered ${total + 1} frames, ${cuts} cut frames`);
  await browser.close();
})();
