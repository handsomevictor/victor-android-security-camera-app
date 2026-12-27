# /// script
# requires-python = ">=3.13"
# dependencies = ["hypothesis", "numpy", "scipy", "opencv-python-headless", "galois", "jpeglib", "pillow", "cryptography", "c2pa-python"]
# ///
"""验证网页和参考代码对不对得上。

用 sign_demo.py 签出几种样张（正常的、改过的、冒充的……），放进无界面的 Chrome，让打好的 verify.html 去验。
每一种情况，网页的结论必须和 sign_demo.py 的 check() 相同，也必须和这里写明的预期相同。网页全程不能往外发请求。

  npm --prefix web-verify ci && npm --prefix web-verify run build     先构建
  uv run tools/test_web.py

要装着 Chrome；不在默认位置时用环境变量 CHROME 指出来。Chrome 用临时文件夹里的资料夹，不碰平时用的那个。
样张用的是假的恢复密钥（ocam_ref.FAKE_TEST_RECOVERY_KEY）和现造的签名钥匙，只用于测试，用完连临时文件夹一起删掉。
"""
import base64
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ocam_ref as R  # noqa: E402
import sign_demo as S  # noqa: E402
import test_ref as T  # noqa: E402
import tsa_server  # noqa: E402

ROOT = Path(__file__).resolve().parent.parent
HTML = ROOT / "web-verify/dist/verify.html"
NAMES = {"没改过": "untouched", "签名者属实": "signerProven", "第二签名": "secondSignature", "和公布的指纹一致": "matchesPublished"}


def samples(d):                                         # [(情况, 文件, 网页的参数, 参考代码的参数, 预期)]，和 test_ref.py 的 signatures() 是同一批样张
    j = lambda n: str(d / n)                            # noqa: E731
    me, thief = S.Identity(), S.Identity()
    url, roots = tsa_server.start()
    blob, rec = R.seal(T.K, {"name": '"测试"'}, b"")
    com = [base64.b64decode(c) for c in rec["commitments"]]
    Path(j("core.jpg")).write_bytes(R.put_segments(T.photo(1, 600, 800, 6, 2), blob))
    now = S.time_statement("2026-12-25T11:02:33+01:00", True, "2026-12-25T10:02:33Z")
    S.sign_photo(me, j("core.jpg"), j("a.jpg"), com, now)
    a = bytearray(Path(j("a.jpg")).read_bytes())
    a[-5000] ^= 1
    Path(j("bad.jpg")).write_bytes(a)
    S.add_timestamp(me, j("a.jpg"), j("late.jpg"), url + "ok")
    other = thief.fingerprint
    thief.root, thief.pq_pub = me.root, me.pq_pub
    S.sign_photo(thief, j("core.jpg"), j("fake.jpg"), com, now)
    S.sign_video(me, j("core.jpg"), j("down.jpg"), com, now)                  # 借用 sign_video：它不带第二签名
    import attacks                                                            # 已知的两种伪造办法，见 tools/attacks.py
    Path(j("orphan.jpg")).write_bytes(attacks.orphan(j("a.jpg"), d))
    Path(j("two.jpg")).write_bytes(attacks.two_roots(j("a.jpg"), d))
    plain = S.Identity(pq=False)                                             # 没有第二把钥匙的身份：伪造的记录连指纹都对得上，最要紧
    S.sign_photo(plain, j("core.jpg"), j("plain.jpg"), com, now)
    Path(j("orphan0.jpg")).write_bytes(attacks.orphan(j("plain.jpg"), d))
    Path(j("two0.jpg")).write_bytes(attacks.two_roots(j("plain.jpg"), d))
    S.add_timestamp(me, j("late.jpg"), j("late2.jpg"), url + "ok")
    forged = lambda why: {"signed": True, "untouched": False, "signerProven": False, "forged": why, "time": None, "fingerprint": None}     # noqa: E731
    r = base64.b64encode(R.unseal(T.K, blob)[0]["name"][0]).decode()          # 证据包 record.json 里“姓名”那一项的随机数
    fp, ok = me.fingerprint, {"untouched": True, "signerProven": True, "secondSignature": True}
    return [
        ("正常", "a.jpg", {"published": fp}, {"published": fp}, {**ok, "matchesPublished": True}),
        ("指纹和公布的不一样", "a.jpg", {"published": other}, {"published": other}, {**ok, "matchesPublished": False}),
        ("画面改了 1 位", "bad.jpg", {"published": fp}, {"published": fp}, {"untouched": False, "secondSignature": False}),
        ("别人贴我的证书", "fake.jpg", {"published": fp}, {"published": fp}, {"signerProven": False, "secondSignature": False}),
        ("第二签名被去掉", "down.jpg", {"published": fp}, {"published": fp}, {"untouched": True, "signerProven": True, "secondSignature": False}),
        ("补过时间戳，机构认识", "late.jpg", {"published": fp, "tsaRoots": roots}, {"published": fp, "tsa_roots": roots}, {**ok, "stamps": 1, "unknownTimestamp": False}),
        ("补过时间戳，机构不认识", "late.jpg", {"published": fp}, {"published": fp}, {**ok, "stamps": 0, "unknownTimestamp": True}),
        ("没有时间戳", "a.jpg", {}, {}, {**ok, "matchesPublished": None, "stamps": 0, "unknownTimestamp": False}),
        ("没有签名", "core.jpg", {}, None, {"signed": False}),
        ("record.json 对得上", "a.jpg", {"reveal": {"name": [r, '"测试"']}}, {}, {**ok, "revealed": [True]}),
        ("record.json 对不上", "a.jpg", {"reveal": {"name": [r, '"别人"']}}, {}, {**ok, "revealed": [False]}),
        ("盖过两次时间戳", "late2.jpg", {"published": fp, "tsaRoots": roots}, {"published": fp, "tsa_roots": roots}, {**ok, "matchesPublished": True, "stamps": 2}),
        ("没有第二把钥匙的身份", "plain.jpg", {"published": plain.fingerprint}, {"published": plain.fingerprint}, {"untouched": True, "signerProven": True, "matchesPublished": True}),
        ("伪造：多塞了一个声明", "orphan.jpg", {"published": fp}, None, forged("照片里有多余的声明")),
        ("伪造：多塞了一个声明（没有第二把钥匙）", "orphan0.jpg", {"published": plain.fingerprint}, None, forged("照片里有多余的声明")),
        ("伪造：signer 里放两张证书", "two.jpg", {"published": fp}, None, forged("signer 里只能有一张证书")),
        ("伪造：signer 里放两张证书（没有第二把钥匙）", "two0.jpg", {"published": plain.fingerprint}, None, forged("signer 里只能有一张证书")),
    ]


def compare(name, web, ref, want):                      # web：网页的结论；ref：sign_demo.check() 的结论；want：写明的预期
    got = dict(web, stamps=len(web.get("timestamps") or []), revealed=[x["ok"] for x in web.get("revealed") or []])
    for k, v in want.items():
        assert got.get(k) == v,"%s：%s 应该是 %s，网页给的是 %s" % (name, k, v, got.get(k))
    if ref is None:
        return
    for zh, en in NAMES.items():
        assert web.get(en) == ref.get(zh), "%s：%s 网页是 %s，参考代码是 %s" % (name, zh, web.get(en), ref.get(zh))
    assert web["fingerprint"][:16] == ref["指纹"] and web["time"]["phone"] == ref["手机时间（可以被更改）"], "%s：指纹或时间和参考代码不一样" % name
    stamp = ref["第三方时间戳"]
    mine = "没有" if not web["timestamps"] and not web["unknownTimestamp"] else "机构不认识" if not web["timestamps"] else [(t["time"], t["by"]) for t in web["timestamps"]]
    assert mine == stamp, "%s：第三方时间戳 网页是 %s，参考代码是 %s" % (name, mine, stamp)


def run(d):
    if not HTML.exists():
        sys.exit("还没有构建验证网页。先运行：npm --prefix web-verify ci --no-audit --no-fund && npm --prefix web-verify run build")
    cases = samples(d)
    (d / "cases.json").write_text(json.dumps([{"name": n, "file": str(d / f), "type": "image/jpeg", "opts": o} for n, f, o, _, _ in cases], ensure_ascii=False), encoding="utf-8")
    r = subprocess.run(["node", str(ROOT / "web-verify/check.mjs"), str(HTML), str(d / "cases.json")], capture_output=True, text=True, timeout=300)
    assert r.returncode == 0, "网页没跑起来：%s" % (r.stderr.strip()[-600:] or r.stdout[-300:])
    out = json.loads(r.stdout)
    assert out["requests"] == [], "网页往外发了请求：%s" % out["requests"][:5]
    assert [x["name"] for x in out["results"]] == [c[0] for c in cases]
    for (name, f, _, ref_args, want), x in zip(cases, out["results"]):
        assert "result" in x, "%s：网页出错 %s" % (name, x.get("error", "")[:300])
        compare(name, x["result"], None if ref_args is None else S.check(str(d / f), **ref_args), want)
        print("通过  %s" % name, flush=True)
    print("通过  网页没有往外发任何请求；%d 种情况和 sign_demo.py 的结论相同" % len(cases))


if __name__ == "__main__":
    (ROOT / ".local/tmp").mkdir(parents=True, exist_ok=True)                  # 临时文件也放在本文件夹里，.local/ 不进 Git
    tmp = Path(tempfile.mkdtemp(prefix="ocam-web-", dir=ROOT / ".local/tmp"))
    try:
        run(tmp)
    except AssertionError as e:
        sys.exit("没过  验证网页\n      %s" % str(e)[:1200])
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
        shutil.rmtree(T.TMP, ignore_errors=True)
