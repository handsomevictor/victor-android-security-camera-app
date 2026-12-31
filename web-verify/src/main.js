// main.js：最小界面，只用来确认 verify.js 能用。正式界面按 PLAN.md 的 F15 重写
import { verify, rulesVerdicts } from './verify.js';
const el = (tag, text = '') => { const e = document.createElement(tag); e.textContent = text; document.body.append(e); return e; };
el('p', '把照片或视频拖到这里。全部在浏览器里计算，不会上传。');
const out = el('pre'); out.style.whiteSpace = 'pre-wrap';
window.verifyFile = verify;                             // 给自动测试用
window.rulesVerdicts = rulesVerdicts;
addEventListener('dragover', e => e.preventDefault());
addEventListener('drop', async e => {
  e.preventDefault(); out.textContent = '正在检查……';
  try { out.textContent = JSON.stringify(await verify(e.dataTransfer.files[0]), null, 2); } catch (x) { out.textContent = '出错：' + x; }
});
document.title = 'ready';
