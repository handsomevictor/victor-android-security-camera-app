// verify.js：在浏览器里验证照片或视频，不联网、不上传。顺序和 tools/sign_demo.py 的 check() 一样
import { createC2pa, Reader, Context } from '@contentauth/c2pa-web/inline';
import { ml_dsa65 } from '@noble/post-quantum/ml-dsa.js';
import { sha256 } from '@noble/hashes/sha2.js';

const LABEL = 'app.ocam.record', utf8 = s => new TextEncoder().encode(s);
const unb64 = s => Uint8Array.from(atob(s), c => c.charCodeAt(0)), hex = b => [...b].map(x => x.toString(16).padStart(2, '0')).join('');
const cat = (...a) => join(a);                          // 少量几段时这么写；段数可能上十万的地方直接用 join：展开成参数会撑爆调用栈
const join = a => { const o = new Uint8Array(a.reduce((n, x) => n + x.length, 0)); let p = 0; for (const x of a) { o.set(x, p); p += x.length; } return o; };
const u16 = n => new Uint8Array([n >> 8, n & 255]), u32 = n => new Uint8Array([n >>> 24, n >> 16 & 255, n >> 8 & 255, n & 255]);
const b64 = b => { let s = ''; for (const x of b) s += String.fromCharCode(x); return btoa(s); };
// 记录里的 signer 必须是正好一张证书的 PEM，除了空白一个字都不能多。返回这张证书的 DER，不是就返回 null。和 sign_demo.py 的 der() 一样。
// 为什么这么严：C2PA 的库读信任锚时不看标签，任何 -----BEGIN xxx----- 段都算一张证书；只数“BEGIN CERTIFICATE”有几个，夹一段换了标签的就混过去了。
export function signerDer(signer) {
  // 空白只认空格、制表符、回车、换行这四种：三处的“空白”各有各的范围，写死才一样
  // 最长 4096 个字符，和 sign_demo.py 的 SIGNER_MOST 一样
  const m = typeof signer === 'string' && signer.length <= 4096 && /^[ \t\r\n]*-----BEGIN CERTIFICATE-----([A-Za-z0-9+/= \t\r\n]+)-----END CERTIFICATE-----[ \t\r\n]*$/.exec(signer);
  if (!m) return null;
  const text = m[1].replace(/[ \t\r\n]/g, ''); let der;
  try { der = unb64(text); } catch { return null; }
  return b64(der) === text && rootShape(der) ? der : null;                                 // base64 不能有第二种写法；证书要是这个 App 做出来的那种，后面不能跟着别的字节
}
// 严格的 DER：把一层里的各项拆成 [标签, 内容, 连头带内容]。长度的写法不是最短的、对不上，返回 null
function tlv(b) {
  const out = []; let p = 0;
  while (p < b.length) {
    if (p + 2 > b.length) return null;
    let n = b[p + 1], head = 2;
    if (n >= 0x80) {
      const k = n - 0x80; if (k < 1 || k > 3 || p + 2 + k > b.length || b[p + 2] === 0) return null;
      n = 0; for (let i = 0; i < k; i++) n = n * 256 + b[p + 2 + i];
      if (n < 0x80) return null; head += k;
    }
    if (p + head + n > b.length) return null;
    out.push([b[p], b.subarray(p + head, p + head + n), b.subarray(p, p + head + n)]); p += head + n;
  }
  return out;
}
const unhex = h => Uint8Array.from(h.match(/../g), x => parseInt(x, 16)), same = (a, b) => a.length === b.length && a.every((x, i) => x === b[i]);
const starts = (x, head, more) => x.length === head.length + more && head.every((v, i) => x[i] === v);
const uint = (x, most) => x[0] === 2 && x[1].length >= 1 && x[1].length <= most && x[1][0] < 0x80 && (x[1][0] !== 0 || (x[1].length > 1 && x[1][1] >= 0x80));   // DER 里的正整数：不是 0，写法最短
const realTime = (y, mo, d, h, mi, sec) => {            // 真有这一天、这一刻
  const days = [31, y % 4 === 0 && (y % 100 !== 0 || y % 400 === 0) ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];
  return mo >= 1 && mo <= 12 && d >= 1 && d <= days[mo - 1] && h <= 23 && mi <= 59 && sec <= 59;
};
function certTime(x) {                                  // 证书里的时间：2049 年以前 YYMMDDHHMMSSZ，2050 年以后 YYYYMMDDHHMMSSZ，真有这一刻
  if (!(x[0] === 0x17 && x[1].length === 13) && !(x[0] === 0x18 && x[1].length === 15)) return false;      // 先看长度再转成文字：内容可以有几十万字节
  const m = (x[0] === 0x17 ? /^([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})Z$/ : /^([0-9]{4})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})Z$/).exec(String.fromCharCode(...x[1]));
  if (!m) return false;
  const v = m.slice(1).map(Number), y = x[0] === 0x17 ? v[0] + (v[0] >= 50 ? 1900 : 2000) : v[0];
  return (x[0] === 0x17 || y >= 2050) && realTime(y, v[1], v[2], v[3], v[4], v[5]);
}
const ALG = unhex('300a06082a8648ce3d040303');                                                 // ecdsa-with-SHA384
const NAME = cat(unhex('30163114301206035504030c0b'), new TextEncoder().encode('Device Root'));  // CN=Device Root
const SPKI = unhex('3076301006072a8648ce3d020106052b8104002203620004');                        // P-384 的公钥，后面跟 96 个字节
const EXTS = ['30120603551d130101ff040830060101ff020100', '300e0603551d0f0101ff040403020106', '301d0603551d0e04160414', '301f0603551d23041830168014'].map(unhex);
// der 是不是这个 App 做出来的那种根证书，逐字节照模板对：版本、序号、算法、名字、有效期、P-384 公钥、四个扩展项、签名，一项不多一项不少。
// 和 sign_demo.py 的 root_shape()、手机端的 Record.rootShape 是同一个模板。不靠证书解析库来判断：各处的库松紧不一样，同一个文件会得出不同的结论
export function rootShape(der) {
  const one = (x, n) => (x && x.length === n ? x : null);
  const top = one(tlv(der), 1), parts = top && one(tlv(top[0][1]), 3); if (!parts) return false;
  const [tbs, alg, sig] = parts, f = one(tlv(tbs[1]), 8); if (!f) return false;                 // 版本、序号、算法、签发者、有效期、主体、公钥、扩展项
  const times = one(tlv(f[4][1]), 2), pair = sig[1].length ? one(tlv(sig[1].subarray(1)), 1) : null, rs = pair && one(tlv(pair[0][1]), 2);
  const box = one(tlv(f[7][1]), 1), e = box && one(tlv(box[0][1]), 4)?.map(x => x[2]);
  if (!times || !rs || !e) return false;
  return top[0][0] === 0x30 && tbs[0] === 0x30 && same(f[0][2], unhex('a003020102')) && uint(f[1], 20) && same(f[2][2], ALG) && same(f[3][2], NAME) &&
    f[4][0] === 0x30 && certTime(times[0]) && certTime(times[1]) && same(f[5][2], NAME) && starts(f[6][2], SPKI, 96) &&
    f[7][0] === 0xA3 && box[0][0] === 0x30 && same(e[0], EXTS[0]) && same(e[1], EXTS[1]) && starts(e[2], EXTS[2], 20) && starts(e[3], EXTS[3], 20) && same(e[2].subarray(e[2].length - 20), e[3].subarray(e[3].length - 20)) &&
    same(alg[2], ALG) && sig[0] === 3 && sig[1][0] === 0 && pair[0][0] === 0x30 && uint(rs[0], 49) && uint(rs[1], 49);
}
const CLOCK = '([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})';
const PHONE_TIME = new RegExp('^' + CLOCK + '([+-])([0-9]{2}):([0-9]{2})$'), UTC_TIME = new RegExp('^' + CLOCK + 'Z$');   // 手机时间到秒、带时区；另外两个到秒、UTC
const real = m => realTime(...m.slice(1, 7).map(Number));
// 时间说明里两句固定的话，和 sign_demo.py 的 NOTE_ZH、NOTE_EN 一字不差
const NOTE_ZH = '这个时间来自手机时钟，可以被更改，不能单独证明拍摄时间。只有另外带有第三方时间戳时，才能证明照片最晚在那个时间已经存在。';
const NOTE_EN = "This time comes from the phone's clock. It can be changed, so on its own it does not prove when the photo was taken. Only a separate third-party timestamp proves that the photo existed by that time.";
const isObj = x => x !== null && typeof x === 'object' && !Array.isArray(x);
// 时间说明的格式对不对。每一项的写法都是定死的，和 sign_demo.py 的 good_time()、手机端的 TimeStatement.parse 是同一个规矩
export function goodTime(t) {
  if (!isObj(t) || t.source !== 'phone_clock' || t.changeable !== true || typeof t.phone_auto !== 'boolean' || typeof t.phone !== 'string') return false;
  const m = PHONE_TIME.exec(t.phone);
  if (!m || !real(m) || +m[9] > 59 || +m[8] * 60 + +m[9] > 18 * 60) return false;         // 时区最多差 18 小时
  if (![t.os_network, t.gnss].every(x => x == null || (typeof x === 'string' && !!UTC_TIME.exec(x) && real(UTC_TIME.exec(x))))) return false;
  return t.note_zh === NOTE_ZH && t.note_en === NOTE_EN;  // 两句固定的说明一个字都不能改：换成“已由第三方证明”也得认不出才行
}
// 记录里的 base64 只认标准写法（有补位、没有空白），解出来的长度要正好。不是就返回 null
function raw(text, size) {
  if (typeof text !== 'string') return null;
  let b; try { b = unb64(text); } catch { return null; }
  return b.length === size && b64(b) === text ? b : null;
}
const PQ_PUB = 1952, PQ_SIG = 3309;                     // ML-DSA-65 的公钥和签名有多少字节
// 公开记录里每一项的类型、写法、长度都对。和 sign_demo.py 的 good_record()、手机端的 Record.good 是同一个规矩
function goodRecord(rec) {
  if (!Array.isArray(rec.commitments) || rec.commitments.length !== 8 || !rec.commitments.every(c => raw(c, 32))) return false;
  if (rec.pq != null && !(isObj(rec.pq) && rec.pq.alg === 'ML-DSA-65' && raw(rec.pq.pub, PQ_PUB) && (rec.pq.sig == null || raw(rec.pq.sig, PQ_SIG)))) return false;
  return goodTime(rec.time);
}
// 交给 C2PA 的库当信任锚的，永远是用 DER 重新写出来的这一份，不是记录里的原文
const rootPem = der => '-----BEGIN CERTIFICATE-----\n' + b64(der).replace(/(.{64})/g, '$1\n').trimEnd() + '\n-----END CERTIFICATE-----\n';
let sdk;

async function read(blob, type, trust) {
  sdk ??= await createC2pa();
  const r = await Reader.fromBlob(sdk, type, blob, new Context({ verify: { verifyTrust: true, verifyTimestampTrust: true, remoteManifestFetch: false, ocspFetch: false }, ...trust }));
  if (!r) return null;
  try { return await r.manifestStore(); } finally { await r.free(); }
}
export function stripC2pa(b) {                          // 去掉 JPEG 里的 C2PA 段（APP11），得到签名前的文件；别的字节一个都不丢，和 ocam_ref.py 的 strip_c2pa() 一样
  // 头的结构不对就抛异常，查的和 ocam_ref.py、手机端是同一套；考题在 rules.json 的 strips 里。越界读到的是 undefined，下面每个比较都会落到“不对”
  const bad = () => { throw new Error('JPEG 的结构不对'); };
  if (b[0] !== 0xFF || b[1] !== 0xD8) bad();
  const parts = [b.subarray(0, 2)]; let p = 2;
  for (;;) {
    const q = p;
    if (b[p] !== 0xFF) bad();
    while (b[p + 1] === 0xFF) p++;
    const m = b[p + 1];
    if (m === 0xDA) { parts.push(b.subarray(q)); return join(parts); }
    if (m === undefined || m === 0 || m === 1 || (m >= 0xD0 && m <= 0xD9) || p + 4 > b.length) bad();
    const n = (b[p + 2] << 8 | b[p + 3]) + 2;
    if (n < 4 || p + n > b.length) bad();
    parts.push(b.subarray(q, m === 0xEB ? p : p + n)); p += n;
  }
}
export const fingerprint = (rootDer, pqPub) => hex(sha256(cat(utf8('ocam/id/1'), sha256(rootDer), pqPub ? sha256(pqPub) : new Uint8Array(32))));
const timeHash = t => sha256(utf8([t.phone, t.phone_auto ? '1' : '0', t.os_network || '', t.gnss || ''].join('|')));
const commit = (r, name, val) => sha256(cat(new Uint8Array([1]), r, u16(utf8(name).length), utf8(name), u32(utf8(val).length), utf8(val)));
const FIELDS = ['name', 'user', 'place', 'phone', 'hwid', 'note', 'camera', 'origin'];

// 公开记录只认一条：在当前声明里，或者在当前声明经 parentOf 一路指到的那个声明里（补时间戳会在外面再套一层）。和 sign_demo.py 的 find_record() 一样。
// 不能“从所有声明里找”：签名只管当前声明这一串，别人可以往文件里多塞一个声明，里面放一条假记录。
// 返回 { rec }、{ forged: 原因 } 或 { newer: true }（比这个网页新的版本写的）；没有记录返回 {}。
export function findRecord(store) {
  const ms = store.manifests ?? {}, seen = []; let label = store.active_manifest, rec = null;
  if (!isObj(ms) || !Object.values(ms).every(isObj)) return { forged: '清单的格式不对' };   // 没有清单：没有记录。写了但不是“名字 → 声明”的样子，或者哪个声明不是对象：格式不对
  while (typeof label === 'string' && label && Object.hasOwn(ms, label) && !seen.includes(label)) {
    seen.push(label); const got = (ms[label].assertions || []).filter(a => a.label === LABEL), ing = ms[label].ingredients || [];
    if (got.length) { if (got.length > 1) return { forged: '一个声明里有两条公开记录' }; rec = got[0].data; break; }
    label = ing.length === 1 && ing[0].relationship === 'parentOf' ? ing[0].active_manifest : null;
  }
  if (!rec) return Object.values(ms).some(m => (m.assertions || []).some(a => a.label === LABEL)) ? { forged: '公开记录不在签名管着的声明里' } : {};
  if (Object.keys(ms).length !== seen.length) return { forged: '照片里有多余的声明' };
  if (!isObj(rec) || typeof rec.v !== 'number') return { forged: '公开记录的格式不对' };
  if (rec.v > 1) return { newer: true };
  if (rec.v !== 1 || !goodRecord(rec)) return { forged: '公开记录的格式不对' };
  return { rec };
}
// 照 testdata/attacks/rules.json 考一遍，返回这个网页的结论。只给自动测试用：手机端、参考代码考的是同一份
export function rulesVerdicts(doc) {
  const one = s => { let r; try { r = findRecord(s); } catch { return 'forged'; } return r.forged ? 'forged' : r.newer ? 'newer' : r.rec ? r.rec.x : 'none'; };
  const strip = h => { try { return hex(stripC2pa(h ? unhex(h) : new Uint8Array(0))); } catch { return null; } };
  return { stores: doc.stores.map(c => one(c.store)), signers: doc.signers.map(c => !!signerDer(c.signer)), strips: doc.strips.map(c => strip(c.jpg)) };
}

// published：你公布的指纹；tsaRoots：认可的时间戳机构根证书（PEM）；reveal：证据包里的 record.json，{项目: [随机数 base64, 内容]}
// 不管文件里写了什么，都只给出结论，不抛异常：外来的文件什么样的都有。中途出了没料到的错，按不可信算
export async function verify(file, opts = {}) {
  try { return await check(file, opts); } catch { return { signed: true, untouched: false, signerProven: false, forged: '签名读不出来' }; }
}
async function check(file, { published = null, tsaRoots = null, reveal = null } = {}) {
  const type = file.type || 'image/jpeg'; let store = null;
  const unreadable = { signed: true, untouched: false, signerProven: false, unreadable: true };                          // 有签名，但读不出来：不能说“没有签名”
  try { store = await read(file, type, tsaRoots ? { tsaTrust: { trustAnchors: tsaRoots } } : {}); } catch { return unreadable; }
  const all = store ? Object.values(store.manifests) : []; let found;
  try { found = store ? findRecord(store) : {}; } catch { found = { forged: '清单的格式不对' }; }
  const { rec, forged, newer } = found;
  if (forged) return { signed: true, untouched: false, signerProven: false, forged };       // 伪造的：里面写的时间、指纹一概不显示
  if (newer) return { signed: true, untouched: false, signerProven: false, newer: true };   // 新版本写的，这个网页读不了；不是伪造，也不能说没问题
  if (!rec) return { signed: false };
  const pub = rec.pq ? unb64(rec.pq.pub) : null, commitments = rec.commitments.map(unb64), root = signerDer(rec.signer);     // 写法和长度 findRecord 已经查过
  const badSigner = { signed: true, untouched: false, signerProven: false, forged: 'signer 不是正好一张证书' };
  if (!root) return badSigner;
  const fp = fingerprint(root, pub);
  const t = rec.time, time = { source: t.source, changeable: t.changeable, phone: t.phone, phone_auto: t.phone_auto, os_network: t.os_network ?? null, gnss: t.gnss ?? null, note_zh: NOTE_ZH, note_en: NOTE_EN };
  // 交出去的时间说明只有查过的这几项：记录里多出来的、这一版不认识的东西不往界面上送
  const out = { signed: true, untouched: ['Valid', 'Trusted'].includes(store.validation_state), fingerprint: fp, matchesPublished: typeof published === 'string' ? fp === published.trim().toLowerCase() : null, time };
  let again;                                              // 拿照片自带的根证书再验一遍，贴别人的证书会在这里露馅
  try { again = await read(file, type, { trust: { userAnchors: rootPem(root) } }); } catch { return badSigner; }           // 库不认这张证书：骨架对、里面不对
  if (!again) return badSigner;
  out.signerProven = again.validation_state === 'Trusted';
  if (rec.pq?.sig) {
    try {
      const core = stripC2pa(new Uint8Array(await file.arrayBuffer())), msg = cat(utf8('ocam/pq/1'), sha256(core), ...commitments, timeHash(rec.time), sha256(root));
      out.secondSignature = ml_dsa65.verify(unb64(rec.pq.sig), msg, pub);
    } catch { out.secondSignature = false; }
  } else if (rec.pq && type.startsWith('image/')) out.secondSignature = false;                                          // 照片里有第二把公钥，却没有第二签名：被人去掉了。只有视频允许没有
  const res = store.validation_results, groups = [res?.activeManifest, ...(res?.ingredientDeltas || []).map(d => d.validationDeltas)].filter(Boolean);
  out.timestamps = groups.flatMap(g => g.success || []).filter(x => x.code === 'timeStamp.trusted').map(x => {              // 一张照片可以盖好几次，只算认识的机构
    const label = x.url.split('/c2pa/')[1].split('/')[0]; return { time: store.manifests[label].signature_info.time, by: x.explanation.split('trusted: ').at(-1).split(', trust list')[0] };
  }).sort((a, b) => a.time < b.time ? -1 : 1);
  out.unknownTimestamp = !out.timestamps.length && all.some(m => m.signature_info?.time);
  if (isObj(reveal)) out.revealed = Object.entries(reveal).map(([name, pair]) => {            // 证据包是外来的：哪一项写坏了，只算那一项对不上，不连累整张照片的结论
    const i = FIELDS.indexOf(name); let ok = false;
    try { ok = i >= 0 && Array.isArray(pair) && hex(commit(unb64(pair[0]), name, pair[1])) === hex(commitments[i]); } catch { /* 对不上 */ }
    return { name, value: Array.isArray(pair) ? pair[1] : null, ok };
  });
  return out;
}
