// build.mjs：把验证网页打成一个 HTML 文件，双击就能打开。用法：node build.mjs [入口.js] [输出.html]
import { build } from 'esbuild'; import { createHash } from 'node:crypto'; import { readFileSync, writeFileSync, mkdirSync } from 'node:fs'; import { dirname } from 'node:path';
const [entry = 'src/main.js', out = 'dist/verify.html'] = process.argv.slice(2);
const r = await build({ entryPoints: [entry], bundle: true, format: 'iife', minify: true, write: false });   // 必须是 iife：双击打开的网页不能加载 module
const js = r.outputFiles[0].text.replaceAll('</script', '<\\/script'), hash = createHash('sha256').update(js, 'utf8').digest('base64');
const csp = `default-src 'none'; script-src 'sha256-${hash}' 'wasm-unsafe-eval'; worker-src blob: data:; style-src 'unsafe-inline'; img-src blob: data:; media-src blob:; connect-src 'none'`;   // connect-src 'none'：浏览器禁止这个网页联网
let shell = '<!doctype html><html lang="zh"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">%CSP%<title>verify</title><body></body>%JS%</html>';
try { shell = readFileSync('src/index.html', 'utf8'); } catch { /* 还没写界面时用空壳 */ }
mkdirSync(dirname(out), { recursive: true });
writeFileSync(out, shell.replace('%CSP%', () => `<meta http-equiv="Content-Security-Policy" content="${csp}">`).replace('%JS%', () => `<script>${js}</script>`));
console.log(out, (js.length / 1e6).toFixed(1) + ' MB');
