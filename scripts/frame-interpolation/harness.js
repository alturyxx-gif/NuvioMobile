// Usage: node harness.js <framesDir> [jsonOpts] [saveDir]
// Scores motion-compensated interpolation against repeat and blend on every triplet.
const { chromium } = require('playwright');
const fs = require('fs');
const path = require('path');
(async () => {
  const dir = path.resolve(process.argv[2]);
  const opts = JSON.parse(process.argv[3] || '{}');
  const saveDir = process.argv[4];
  const bases = [...new Set(fs.readdirSync(dir).filter(f => f.endsWith('_1.png')).map(f => f.slice(0, -6)))].sort();
  const browser = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader',
    '--ignore-gpu-blocklist', '--allow-file-access-from-files'] });
  const page = await browser.newPage();
  page.on('console', m => console.error('page:', m.text()));
  page.on('pageerror', e => console.error('pageerror:', e.message));
  const here = __dirname;
  const pg = process.env.PAGE || 'page';
  fs.writeFileSync(path.join(here, pg + '.html'), pg === 'page_kt' ? '<html><body><script src="shaders_kt.js"></script><script src="page_kt.js"></script></body></html>' : '<html><body><script src="shaders.js"></script><script src="page.js"></script></body></html>');
  await page.goto('file://' + path.join(here, pg + '.html'));
  await page.evaluate(o => { for (const k of ['GUARD', 'SUBPEL', 'CUBIC', 'BLENDK']) if (o[k] !== undefined) window[k] = o[k]; }, opts);
  const totals = { repeat: 0, blend: 0, mc: 0 }; let live = 0, liveN = 0, liveBlend = 0, sharpSum = 0;
  for (const b of bases) {
    const r = await page.evaluate(([u, o]) => window.evaluate(u, o), ['file://' + path.join(dir, b), { ...opts, save: !!saveDir }]);
    if (saveDir && r.png) fs.writeFileSync(path.join(saveDir, b + '_mc.png'), Buffer.from(r.png.split(',')[1], 'base64'));
    for (const k of Object.keys(totals)) totals[k] += r[k].psnr;
    if (!b.startsWith('f_')) { live += r.mc.psnr; liveBlend += r.blend.psnr; liveN++; sharpSum += r.mc.sharp; }
    console.log(`${b.padEnd(18)} repeat ${r.repeat.psnr.toFixed(2)}  blend ${r.blend.psnr.toFixed(2)}  mc ${r.mc.psnr.toFixed(2)}` +
      `  gain ${(r.mc.psnr - r.blend.psnr).toFixed(2)}  cost ${r.mc.cost.toFixed(4)}  ${r.mc.ms.toFixed(0)}ms`);
  }
  const n = bases.length;
  console.log(`MEAN (${n})          repeat ${(totals.repeat / n).toFixed(2)}  blend ${(totals.blend / n).toFixed(2)}  mc ${(totals.mc / n).toFixed(2)}`);
  console.log(`LIVE (${liveN}) blend ${(liveBlend / liveN).toFixed(2)}  mc ${(live / liveN).toFixed(2)}  sharpness ${(100 * sharpSum / liveN).toFixed(1)}% of real`);
  await browser.close();
})();
