// check.mjs：在无界面的 Chrome 里打开打好的 verify.html，逐个验证文件，把结果打印成 JSON。给 tools/test_web.py 用。
// 用法：node check.mjs dist/verify.html cases.json
//   cases.json：[{ name, file, type, opts }]，opts 就是 verify() 的第二个参数
// Chrome 用自己的临时资料夹（建在 cases.json 旁边，跑完就删），和平时用的 Chrome 互不相干；网页是用 file:// 打开的，等于双击本地文件。
// 页面要是往外发了请求，网址会记在输出的 requests 里，调用的人要检查它是空的。
import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, rmSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const [html, casesFile] = process.argv.slice(2);
if (!html || !casesFile) { console.error('用法：node check.mjs dist/verify.html cases.json'); process.exit(2); }
const cases = JSON.parse(readFileSync(casesFile, 'utf8')), profile = join(dirname(resolve(casesFile)), 'chrome');
const bin = process.env.CHROME || (process.platform === 'darwin' ? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' : 'google-chrome');
const flags = ['--headless=new', '--remote-debugging-port=0', `--user-data-dir=${profile}`, '--no-first-run', '--no-default-browser-check', '--disable-background-networking',
  '--disable-component-update', '--disable-sync', '--disable-extensions', '--disable-gpu', ...(process.env.GITHUB_ACTIONS ? ['--no-sandbox'] : [])];
const sleep = ms => new Promise(r => setTimeout(r, ms));
const until = async (what, f) => { for (let i = 0; i < 300; i++) { const v = await f(); if (v) return v; await sleep(100); } throw new Error('等了 30 秒：' + what); };

const made = !existsSync(profile);                    // 资料夹是这次建的，跑完才删；原来就有的不动
mkdirSync(profile, { recursive: true });
const chrome = spawn(bin, [...flags, pathToFileURL(resolve(html)).href], { stdio: 'ignore' });
chrome.on('error', e => { console.error('打不开 Chrome：' + e.message); process.exit(2); });
let code = 0;
try {
  const portFile = join(profile, 'DevToolsActivePort');
  const port = await until('Chrome 启动', () => existsSync(portFile) && readFileSync(portFile, 'utf8').split('\n')[0]);
  const page = await until('网页打开', async () => (await (await fetch(`http://127.0.0.1:${port}/json/list`)).json()).find(t => t.type === 'page' && t.url.startsWith('file:')));
  const ws = new WebSocket(page.webSocketDebuggerUrl);
  await new Promise((ok, no) => { ws.onopen = ok; ws.onerror = () => no(new Error('连不上 Chrome')); });
  let id = 0; const waiting = new Map(), requests = [];
  ws.onmessage = e => {
    const m = JSON.parse(e.data);
    if (m.id) { waiting.get(m.id)(m); waiting.delete(m.id); }
    else if (m.method === 'Network.requestWillBeSent' && !/^(file|blob|data):/.test(m.params.request.url)) requests.push(m.params.request.url);
  };
  const send = (method, params = {}) => new Promise(ok => { waiting.set(++id, ok); ws.send(JSON.stringify({ id, method, params })); });
  const run = async js => {
    const m = await send('Runtime.evaluate', { expression: js, awaitPromise: true, returnByValue: true });
    if (m.error || m.result.exceptionDetails) throw new Error(m.error?.message || m.result.exceptionDetails.exception?.description || m.result.exceptionDetails.text);
    return m.result.result.value;
  };
  await send('Network.enable');
  await send('Page.reload');                            // 开始记请求以后重新打开一次，这样打开网页时发的请求也记得到
  await until('网页准备好', async () => { try { return await run('document.title === "ready" && typeof verifyFile === "function"'); } catch { return false; } });
  const results = [];
  for (const c of cases) {
    if (c.rules) {                                      // 不是文件：照 rules.json 考找记录和 signer 的规矩
      try { results.push({ name: c.name, result: JSON.parse(await run(`JSON.stringify(rulesVerdicts(JSON.parse(${JSON.stringify(readFileSync(c.rules, 'utf8'))})))`)) }); } catch (x) { results.push({ name: c.name, error: String(x.message || x) }); }
      continue;
    }
    const data = JSON.stringify(readFileSync(c.file).toString('base64'));
    const js = `(async () => { const b = Uint8Array.from(atob(${data}), x => x.charCodeAt(0)); return JSON.stringify(await verifyFile(new File([b], ${JSON.stringify(c.name)}, { type: ${JSON.stringify(c.type)} }), ${JSON.stringify(c.opts || {})})); })()`;
    try { results.push({ name: c.name, result: JSON.parse(await run(js)) }); } catch (x) { results.push({ name: c.name, error: String(x.message || x) }); }
  }
  console.log(JSON.stringify({ results, requests }));
  ws.close();
} catch (x) { console.error(String(x.message || x)); code = 1; } finally {
  chrome.kill();
  await Promise.race([new Promise(r => chrome.once('exit', r)), sleep(5000)]);     // 等它真的退出，临时资料夹才删得干净
  if (made) try { rmSync(profile, { recursive: true, force: true }); } catch { /* 删不掉就留着，不算测试没过 */ }
}
process.exit(code);
