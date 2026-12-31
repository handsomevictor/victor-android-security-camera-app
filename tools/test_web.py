# /// script
# requires-python = "==3.13.*"
# dependencies = ["hypothesis==6.179.0", "numpy==2.5.5", "scipy==1.18.1", "opencv-python-headless==5.1.0.95", "galois==0.5.1", "numba==0.68.1", "llvmlite==0.50.0", "jpeglib==1.0.2", "pillow==13.0.0", "cryptography==51.0.1", "c2pa-python==0.39.2"]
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
from c2pa import C2paError  # noqa: E402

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
    import attacks                                                            # 已知的伪造办法，见 tools/attacks.py
    Path(j("orphan.jpg")).write_bytes(attacks.orphan(j("a.jpg"), d))
    Path(j("two.jpg")).write_bytes(attacks.two_roots(j("a.jpg"), d))
    fp_of = lambda who: who.fingerprint                                       # noqa: E731
    plain = S.Identity(pq=False)                                             # 没有第二把钥匙的身份：伪造的记录连指纹都对得上，最要紧
    S.sign_photo(plain, j("core.jpg"), j("plain.jpg"), com, now)
    Path(j("orphan0.jpg")).write_bytes(attacks.orphan(j("plain.jpg"), d))
    Path(j("two0.jpg")).write_bytes(attacks.two_roots(j("plain.jpg"), d))
    S.add_timestamp(me, j("late.jpg"), j("late2.jpg"), url + "ok")
    forged = lambda why: {"signed": True, "untouched": False, "signerProven": False, "forged": why, "newer": None, "time": None, "fingerprint": None}     # noqa: E731
    newer = {"signed": True, "untouched": False, "signerProven": False, "forged": None, "newer": True, "time": None, "fingerprint": None}
    odd = []                                                                  # signer 里夹一段换了标签的证书：各种写法，两种身份都试
    for i, how in enumerate(attacks.ODD_LABELS):
        for tag, victim, pub in (("", "a.jpg", fp_of(me)), ("（没有第二把钥匙）", "plain.jpg", plain.fingerprint)):
            name = "odd%d%s.jpg" % (i, "0" if tag else "")
            Path(j(name)).write_bytes(attacks.odd_label(j(victim), d, how))
            odd.append(("伪造：signer 里夹一段标签是“%s”的证书%s" % (how, tag), name, {"published": pub}, None, forged("signer 不是正好一张证书")))
    # 记录本身写得不对的：真的签出一个文件来，网页不能冒出异常，结论要和参考代码一样（都不认）
    good = S.sign_record(plain, j("core.jpg"), com, now)
    strange = []
    for i, (what, change, want) in enumerate((
            ("版本是 2", {"v": 2}, newer), ("版本是文字", {"v": "1"}, forged("公开记录的格式不对")),
            ("signer 前面有别的字", {"signer": "hello\n" + plain.root}, forged("signer 不是正好一张证书")),
            ("signer 是一段不是证书的 DER", {"signer": "-----BEGIN CERTIFICATE-----\nMAMCAQU=\n-----END CERTIFICATE-----\n"}, forged("signer 不是正好一张证书")),
            ("signer 是数字", {"signer": 5}, forged("signer 不是正好一张证书")), ("没有 signer", {"signer": None}, forged("signer 不是正好一张证书")),
            ("手机时间没有时区", {"time": dict(now, phone="2026-12-25T11:02:33")}, forged("公开记录的格式不对")),
            ("时间说明是文字", {"time": "昨天"}, forged("公开记录的格式不对")),
            ("第二把公钥不是 base64", {"pq": {"alg": "ML-DSA-65", "pub": "***", "sig": None}}, forged("公开记录的格式不对")),
            ("第二把公钥太短", {"pq": {"alg": "ML-DSA-65", "pub": "AAAA", "sig": "AAAA"}}, forged("公开记录的格式不对")),
            ("承诺只有 7 个", {"commitments": good["commitments"][:7]}, forged("公开记录的格式不对")),
            ("承诺里有一个不是 base64", {"commitments": good["commitments"][:7] + ["***"]}, forged("公开记录的格式不对")))):
        name = "strange%d.jpg" % i
        S.c2pa_sign(plain, j("core.jpg"), j(name), dict(good, **change))
        strange.append(("怪记录：" + what, name, {"published": plain.fingerprint}, None, want))
    r = base64.b64encode(R.unseal(T.K, blob)[0]["name"][0]).decode()          # 证据包 record.json 里“姓名”那一项的随机数
    fp, ok = me.fingerprint, {"untouched": True, "signerProven": True, "secondSignature": True}
    # 第三轮验收查出来三处结论不一样的几种：没写的项、固定的说明、读不出来的签名、没有图像数据的文件。每种真的签一个出来
    full = S.sign_record(me, j("core.jpg"), com, now)                         # 有第二签名的好记录
    less = lambda t, *drop: {a: b for a, b in t.items() if a not in drop}     # noqa: E731
    bare = less(now, "os_network")
    tiny = b"\xff\xd8" + b"\xff\xe0\x00\x10JFIF\0\x01\x01\0\0\x01\0\x01\0\0" + b"\xff\xd9"       # 没有图像数据的 JPEG
    Path(j("tiny.jpg")).write_bytes(tiny)
    tiny_rec = dict(full, pq=dict(full["pq"], sig=S.b64(me.pq.sign(R.pq_message(tiny, com, S.time_hash(now), S.der(me.root))))))
    # 头里有 14 万个段的文件（每段是 4 个字节的空注释）。第四轮验收查出来的：网页把这些段展开成函数的参数，段一多就撑爆调用栈，把对的第二签名说成不对
    core = Path(j("core.jpg")).read_bytes()
    many = core[:2] + b"\xff\xfe\x00\x02" * 140000 + core[2:]
    Path(j("many.jpg")).write_bytes(many)
    many_rec = dict(full, pq=dict(full["pq"], sig=S.b64(me.pq.sign(R.pq_message(many, com, S.time_hash(now), S.der(me.root))))))
    third = []
    for i, (what, src, record, opts, want) in enumerate((
            ("第二把钥匙那一段没写 sig 这一项", "core.jpg", dict(full, pq=less(full["pq"], "sig")), {}, {"untouched": True, "signerProven": True, "secondSignature": False}),
            ("时间说明里没写 gnss，第二签名照“没有”算", "core.jpg", dict(full, time=less(now, "gnss")), {}, ok),
            ("时间说明里没写 os_network，第二签名照“没有”算", "core.jpg", S.sign_record(me, j("core.jpg"), com, bare), {}, ok),
            ("时间说明里多出不认识的项：认，但不往外交", "core.jpg", dict(full, time=dict(now, proof="已由第三方证明")), {}, ok),
            ("中文说明改成“已由第三方证明”", "core.jpg", dict(full, time=dict(now, note_zh="这个时间已经由第三方证明，不能被更改。")), {}, forged("公开记录的格式不对")),
            ("英文说明改了", "core.jpg", dict(full, time=dict(now, note_en="This time has been proven by a third party.")), {}, forged("公开记录的格式不对")),
            ("两句说明都没有", "core.jpg", dict(full, time=less(now, "note_zh", "note_en")), {}, forged("公开记录的格式不对")),
            ("没有图像数据的文件，带第二签名", "tiny.jpg", tiny_rec, {}, {"untouched": True, "signerProven": True, "secondSignature": False}),
            ("头里有 14 万个段，第二签名是对的", "many.jpg", many_rec, {}, ok),
            ("证据包里的随机数不是 base64", "core.jpg", full, {"reveal": {"name": ["***", '"测试"'], "nobody": 5}}, {**ok, "revealed": [False, False]}),
            ("公布的指纹不是文字", "core.jpg", full, {"published": 5}, {**ok, "matchesPublished": None}))):
        name = "third%d.jpg" % i
        S.c2pa_sign(me, j(src), j(name), record)
        third.append(("三处要一样：" + what, name, opts, None if want.get("forged") else {}, want))
    whole = Path(j("a.jpg")).read_bytes()
    (at, size, _, _), = attacks.app11(whole)[0][:1]
    broken = {"signed": True, "unreadable": True, "untouched": False, "signerProven": False, "time": None, "fingerprint": None}
    gone = {"signed": False, "unreadable": None}             # 开头那几个字节认不出来，库就当它不是签名：算没有签名
    for i, (what, data, want) in enumerate((("签名那一段从中间截断", whole[:at + size // 2], broken), ("签名的开头改乱", whole[:at + 12] + bytes(24) + whole[at + 36:], gone))):
        Path(j("broken%d.jpg" % i)).write_bytes(data)
        third.append(("三处要一样：" + what, "broken%d.jpg" % i, {}, None, want))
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
        ("伪造：signer 里放两张证书", "two.jpg", {"published": fp}, None, forged("signer 不是正好一张证书")),
        ("伪造：signer 里放两张证书（没有第二把钥匙）", "two0.jpg", {"published": plain.fingerprint}, None, forged("signer 不是正好一张证书")),
    ] + odd + strange + third


def compare(name, web, ref, want):                      # web：网页的结论；ref：sign_demo.check() 的结论；want：写明的预期
    got = dict(web, stamps=len(web.get("timestamps") or []), revealed=[x["ok"] for x in web.get("revealed") or []])
    for k, v in want.items():
        assert got.get(k) == v,"%s：%s 应该是 %s，网页给的是 %s" % (name, k, v, got.get(k))
    if ref is None:
        return
    for zh, en in NAMES.items():
        assert web.get(en) == ref.get(zh), "%s：%s 网页是 %s，参考代码是 %s" % (name, zh, web.get(en), ref.get(zh))
    assert web["fingerprint"][:16] == ref["指纹"] and web["time"]["phone"] == ref["手机时间（可以被更改）"], "%s：指纹或时间和参考代码不一样" % name
    # 交出去的时间说明只有查过的这几项，两句说明是固定的那两句：界面照着显示，不会把记录里夹带的话显示出来
    assert sorted(web["time"]) == sorted(["source", "changeable", "phone", "phone_auto", "os_network", "gnss", "note_zh", "note_en"]), "%s：时间说明里多了或少了东西 %s" % (name, sorted(web["time"]))
    assert web["time"]["note_zh"] == S.NOTE_ZH and web["time"]["note_en"] == S.NOTE_EN, "%s：两句固定的说明变了" % name
    stamp = ref["第三方时间戳"]
    mine = "没有" if not web["timestamps"] and not web["unknownTimestamp"] else "机构不认识" if not web["timestamps"] else [(t["time"], t["by"]) for t in web["timestamps"]]
    assert mine == stamp, "%s：第三方时间戳 网页是 %s，参考代码是 %s" % (name, mine, stamp)


def run(d):
    if not HTML.exists():
        sys.exit("还没有构建验证网页。先运行：npm --prefix web-verify ci --no-audit --no-fund && npm --prefix web-verify run build")
    cases = samples(d)
    rules_file = ROOT / "testdata/attacks/rules.json"
    (d / "cases.json").write_text(json.dumps([{"name": n, "file": str(d / f), "type": "image/jpeg", "opts": o} for n, f, o, _, _ in cases]
                                             + [{"name": "规矩", "rules": str(rules_file)}], ensure_ascii=False), encoding="utf-8")
    r = subprocess.run(["node", str(ROOT / "web-verify/check.mjs"), str(HTML), str(d / "cases.json")], capture_output=True, text=True, timeout=300)
    assert r.returncode == 0, "网页没跑起来：%s" % (r.stderr.strip()[-600:] or r.stdout[-300:])
    out = json.loads(r.stdout)
    assert out["requests"] == [], "网页往外发了请求：%s" % out["requests"][:5]
    assert [x["name"] for x in out["results"]] == [c[0] for c in cases] + ["规矩"]
    for (name, f, _, ref_args, want), x in zip(cases, out["results"]):
        assert "result" in x, "%s：网页出错 %s" % (name, x.get("error", "")[:300])
        compare(name, x["result"], None if ref_args is None else S.check(str(d / f), **ref_args), want)
        if want.get("unreadable") or want.get("signed") is False:             # 网页说读不出来、没有签名的，参考代码也得读不出来
            try:
                S.check(str(d / f))
                raise AssertionError("%s：网页说签名读不出来，参考代码却读出来了" % name)
            except C2paError:
                pass
        if want.get("forged") or want.get("newer"):                           # 网页不认的，参考代码也得不认，而且说法一样：伪造，还是新版本写的
            try:
                S.check(str(d / f))
                raise AssertionError("%s：网页不认，参考代码却认了" % name)
            except ValueError as e:
                assert isinstance(e, S.NewerRecord) == bool(want.get("newer")), "%s：是不是“新版本写的”，网页和参考代码说的不一样（参考代码：%s）" % (name, e)
        print("通过  %s" % name, flush=True)
    # 找记录、查格式、signer 这几条规矩：照 testdata/attacks/rules.json 考，和手机端、参考代码考的是同一份
    doc, got = json.loads(rules_file.read_text(encoding="utf-8")), out["results"][-1]
    assert "result" in got, "规矩：网页出错 %s" % got.get("error", "")[:300]
    bad = ["清单“%s”应该是 %s，网页是 %s" % (c["name"], c["want"], g) for c, g in zip(doc["stores"], got["result"]["stores"]) if g != c["want"]]
    bad += ["signer“%s”应该%s，网页%s" % (c["name"], "认" if c["ok"] else "不认", "认了" if g else "没认") for c, g in zip(doc["signers"], got["result"]["signers"]) if g != c["ok"]]
    bad += ["去掉 C2PA 段“%s”应该是 %s，网页是 %s" % (c["name"], c["want"], g) for c, g in zip(doc["strips"], got["result"]["strips"]) if g != c["want"]]
    assert len(got["result"]["stores"]) == len(doc["stores"]) >= 160 and len(got["result"]["signers"]) == len(doc["signers"]) >= 95 and len(got["result"]["strips"]) == len(doc["strips"]) >= 30, "规矩：考题没考全"
    assert not bad, "；".join(bad[:6])
    print("通过  找记录、signer、去掉 C2PA 段的规矩：%d 份清单、%d 种 signer、%d 种文件头，和 rules.json 的答案一样" % (len(doc["stores"]), len(doc["signers"]), len(doc["strips"])), flush=True)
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
