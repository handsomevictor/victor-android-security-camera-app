// verify.js：在浏览器里验证照片或视频，不联网、不上传。顺序和 tools/sign_demo.py 的 check() 一样
import { createC2pa, Reader, Context } from '@contentauth/c2pa-web/inline';
import { ml_dsa65 } from '@noble/post-quantum/ml-dsa.js';
import { sha256 } from '@noble/hashes/sha2.js';

const LABEL = 'app.ocam.record', utf8 = s => new TextEncoder().encode(s);
const unb64 = s => Uint8Array.from(atob(s), c => c.charCodeAt(0)), hex = b => [...b].map(x => x.toString(16).padStart(2, '0')).join('');
const cat = (...a) => { const o = new Uint8Array(a.reduce((n, x) => n + x.length, 0)); let p = 0; for (const x of a) { o.set(x, p); p += x.length; } return o; };
const u16 = n => new Uint8Array([n >> 8, n & 255]), u32 = n => new Uint8Array([n >>> 24, n >> 16 & 255, n >> 8 & 255, n & 255]);
const pemToDer = p => unb64(p.replace(/-----[^-]+-----|\s/g, ''));
let sdk;

async function read(blob, type, trust) {
  sdk ??= await createC2pa();
  const r = await Reader.fromBlob(sdk, type, blob, new Context({ verify: { verifyTrust: true, verifyTimestampTrust: true, remoteManifestFetch: false, ocspFetch: false }, ...trust }));
  if (!r) return null;
  try { return await r.manifestStore(); } finally { await r.free(); }
}
export function stripC2pa(b) {                          // 去掉 JPEG 里的 C2PA 段（APP11），得到签名前的文件；别的字节一个都不丢，和 ocam_ref.py 的 strip_c2pa() 一样
  const parts = [b.subarray(0, 2)]; let p = 2;
  for (;;) {
    const q = p;
    while (b[p + 1] === 0xFF) p++;
    if (p + 4 > b.length) throw new Error('不是完整的 JPEG');
    if (b[p + 1] === 0xDA) return cat(...parts, b.subarray(q));
    const n = (b[p + 2] << 8 | b[p + 3]) + 2; parts.push(b.subarray(q, b[p + 1] === 0xEB ? p : p + n)); p += n;
  }
}
export const fingerprint = (rootDer, pqPub) => hex(sha256(cat(utf8('ocam/id/1'), sha256(rootDer), pqPub ? sha256(pqPub) : new Uint8Array(32))));
const timeHash = t => sha256(utf8([t.phone, t.phone_auto ? '1' : '0', t.os_network || '', t.gnss || ''].join('|')));
const commit = (r, name, val) => sha256(cat(new Uint8Array([1]), r, u16(utf8(name).length), utf8(name), u32(utf8(val).length), utf8(val)));
const FIELDS = ['name', 'user', 'place', 'phone', 'hwid', 'note', 'camera', 'origin'];

// 公开记录只认一条：在当前声明里，或者在当前声明经 parentOf 一路指到的那个声明里（补时间戳会在外面再套一层）。和 sign_demo.py 的 find_record() 一样。
// 不能“从所有声明里找”：签名只管当前声明这一串，别人可以往文件里多塞一个声明，里面放一条假记录。返回 { rec } 或 { forged: 原因 }；没有记录返回 {}。
export function findRecord(store) {
  const ms = store.manifests || {}, seen = []; let label = store.active_manifest, rec = null;
  while (label && Object.hasOwn(ms, label) && !seen.includes(label)) {
    seen.push(label); const got = (ms[label].assertions || []).filter(a => a.label === LABEL), ing = ms[label].ingredients || [];
    if (got.length) { if (got.length > 1) return { forged: '一个声明里有两条公开记录' }; rec = got[0].data; break; }
    label = ing.length === 1 && ing[0].relationship === 'parentOf' ? ing[0].active_manifest : null;
  }
  if (!rec) return Object.values(ms).some(m => (m.assertions || []).some(a => a.label === LABEL)) ? { forged: '公开记录不在签名管着的声明里' } : {};
  if (Object.keys(ms).length !== seen.length) return { forged: '照片里有多余的声明' };
  if (rec.v !== 1 || !Array.isArray(rec.commitments) || rec.commitments.length !== 8) return { forged: '公开记录的格式不对' };
  if (typeof rec.signer !== 'string' || (rec.signer.match(/BEGIN CERTIFICATE/g) || []).length !== 1) return { forged: 'signer 里只能有一张证书' };   // 多放一张的话，信任锚两张都认，等于谁都能冒充
  return { rec };
}

// published：你公布的指纹；tsaRoots：认可的时间戳机构根证书（PEM）；reveal：证据包里的 record.json，{项目: [随机数 base64, 内容]}
export async function verify(file, { published = null, tsaRoots = null, reveal = null } = {}) {
  const type = file.type || 'image/jpeg'; let store = null;
  try { store = await read(file, type, tsaRoots ? { tsaTrust: { trustAnchors: tsaRoots } } : {}); } catch { /* 没有签名 */ }
  const all = store ? Object.values(store.manifests) : [], { rec, forged } = store ? findRecord(store) : {};
  if (forged) return { signed: true, untouched: false, signerProven: false, forged };       // 伪造的：里面写的时间、指纹一概不显示
  if (!rec) return { signed: false };
  const root = pemToDer(rec.signer), pub = rec.pq ? unb64(rec.pq.pub) : null, fp = fingerprint(root, pub), commitments = rec.commitments.map(unb64);
  const out = { signed: true, untouched: store.validation_state !== 'Invalid', fingerprint: fp, matchesPublished: published === null ? null : fp === published.trim().toLowerCase(), time: rec.time };
  out.signerProven = (await read(file, type, { trust: { userAnchors: rec.signer } })).validation_state === 'Trusted';   // 拿照片自带的根证书再验一遍，贴别人的证书会在这里露馅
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
  if (reveal) out.revealed = Object.entries(reveal).map(([name, [r, value]]) => { const i = FIELDS.indexOf(name); return { name, value, ok: i >= 0 && hex(commit(unb64(r), name, value)) === hex(commitments[i]) }; });
  return out;
}
