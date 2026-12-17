// Prints every pair's matching cost and the phone's cut decision (absolute + jump rule).
const { chromium } = require('playwright'); const fs = require('fs'); const path = require('path');
(async () => {
  const src = path.resolve(process.argv[2]);
  const files = fs.readdirSync(src).filter(f => f.endsWith('.png')).sort();
  const b = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist', '--allow-file-access-from-files'] });
  const p = await b.newPage(); await p.goto('file://' + path.join(__dirname, 'page_kt.html'));
  let avg = 0; const out = [];
  for (let i = 0; i + 1 < files.length; i++) {
    const c = await p.evaluate(([x, y]) => window.pairCost(x, y), ['file://' + path.join(src, files[i]), 'file://' + path.join(src, files[i + 1])]);
    const cut = c > 0.06 || (avg > 0 && c > 0.02 && c > avg * 3);
    if (!cut) avg = avg === 0 ? c : avg * 0.8 + c * 0.2;
    out.push({ i: i + 1, c: +c.toFixed(4), cut, avg: +avg.toFixed(4) });
  }
  fs.writeFileSync(path.join(src, '..', 'costs.json'), JSON.stringify(out));
  console.log(out.filter(o => o.cut).map(o => `cut ${o.i}->${o.i + 1} cost ${o.c}`).join('\n') || 'no cuts');
  console.log('max non-cut', Math.max(...out.filter(o => !o.cut).map(o => o.c)));
  await b.close();
})();
