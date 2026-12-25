#!/usr/bin/env python3
"""发布：版本号、签名、更新清单。GitHub Actions 和本地用的是同一份。只用标准库，兼容 Python 3.9。

  python3 tools/release.py version                         现在的版本，发布过没有
  python3 tools/release.py check 旧提交                     PR 里用：改了 App 就要升版本号、写更新记录
  python3 tools/release.py pack 没签名的.apk 输出文件夹        签名，核对，生成 latest.json 和校验值
  python3 tools/release.py pack 没签名的.apk 输出文件夹 --keystore ~/original-release/release.p12     本地备用，会问密码

版本号写在 app/src/ocam/version.properties，更新记录写在 docs/CHANGELOG.md。
"""
import base64
import getpass
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ocam_env import RELEASE, ROOT, die, tool  # noqa: E402

VERSION, NOTES, CERT = ROOT / "app/src/ocam/version.properties", ROOT / "docs/CHANGELOG.md", ROOT / "app/src/ocam/release-cert.sha256"
ALIAS, MIN_SDK = "original", 34


def sh(*a, env=None, ok=True):
    r = subprocess.run([str(x) for x in a], capture_output=True, text=True, errors="replace", env=env, cwd=ROOT)
    if ok and r.returncode:
        die("%s 失败：%s" % (Path(str(a[0])).name, (r.stderr or r.stdout).strip()[-600:]))
    return r.stdout


def parse(s):                                           # 1.2.3 → 10203，只能越来越大
    m = re.search(r"(?m)^name=(\d+)\.(\d{1,2})\.(\d{1,2})\s*$", s)
    if not m:
        die("version.properties 里要有一行 name=1.2.3")
    a = [int(x) for x in m.groups()]
    return ".".join(map(str, a)), a[0] * 10000 + a[1] * 100 + a[2]


def notes(name):                                        # docs/CHANGELOG.md 里 “## 1.2.3” 下面的几行：“- 中文 | English”
    m = re.search(r"(?ms)^## %s\s*$(.*?)(?=^## |\Z)" % re.escape(name), NOTES.read_text(encoding="utf-8") if NOTES.exists() else "")
    rows = [x[2:].strip() for x in (m[1].splitlines() if m else []) if x.startswith("- ")]
    if not rows:
        die("docs/CHANGELOG.md 里没有写 %s 改了什么" % name)
    return {"zh": [r.split(" | ")[0].strip() for r in rows], "en": [r.split(" | ")[-1].strip() for r in rows]}


def released():                                         # 已经发布过的最大版本
    tags = re.findall(r"refs/tags/ocam-v(\d+\.\d+\.\d+)$", sh("git", "ls-remote", "--tags", "origin"), re.M)
    return max((parse("name=" + t) for t in tags), key=lambda v: v[1], default=("", 0))


def version():
    name, code = parse(VERSION.read_text(encoding="utf-8"))
    print("name=%s\ncode=%d\ntag=ocam-v%s\nnew=%s" % (name, code, name, "true" if code > released()[1] else "false"))


def check(old):
    changed = sh("git", "diff", "--name-only", old, "HEAD", "--", "app", "gradle", "build.gradle.kts", "settings.gradle.kts", "gradle.properties").split()
    if not any(not f.startswith(("app/src/test", "app/src/androidTest")) for f in changed):
        return print("App 没有变，不发新版")
    name, code = parse(VERSION.read_text(encoding="utf-8"))
    last = released()
    if code <= last[1]:
        die("App 改了，版本号还是 %s。已经发布到 %s，要更大。" % (name, last[0]))
    n = notes(name)
    print("合并以后会发布 %s：%s" % (name, "；".join(n["zh"])))


def certs(apk):
    out = sh(tool("apksigner"), "verify", "--print-certs", "--min-sdk-version", MIN_SDK, apk)
    return re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})", out)


def pack(apk, out, keystore=None):
    name, code = parse(VERSION.read_text(encoding="utf-8"))
    info = sh(tool("aapt2"), "dump", "badging", apk)
    got = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", info)
    if not got or got.groups() != (RELEASE, str(code), name):
        die("安装包不对：要 %s %s（%d），实际是 %s" % (RELEASE, name, code, " ".join(got.groups()) if got else "认不出来"))
    if "application-debuggable" in info:
        die("这是调试版，不能发布。")
    want = re.sub(r"[^0-9a-f]", "", CERT.read_text().lower()) if CERT.exists() else ""
    if len(want) != 64:
        die("仓库里还没有发布证书的指纹。请作者先运行 tools/release_key.py。")
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    final = out / ("original-%s.apk" % name)
    with tempfile.TemporaryDirectory() as t:
        if keystore:
            ks, pw = Path(keystore).expanduser(), getpass.getpass("发布密钥的密码：")
        else:
            ks, pw = Path(t) / "k.p12", os.environ.get("RELEASE_KEYSTORE_PASSWORD") or die("没有拿到发布密钥")
            ks.write_bytes(base64.b64decode(os.environ.get("RELEASE_KEYSTORE_B64") or die("没有拿到发布密钥")))
            ks.chmod(0o600)
        sh(tool("apksigner"), "sign", "--ks", ks, "--ks-type", "PKCS12", "--ks-key-alias", ALIAS, "--ks-pass", "env:OCAM_PW", "--key-pass", "env:OCAM_PW", "--v1-signing-enabled", "false",
           "--v2-signing-enabled", "true", "--v3-signing-enabled", "true", "--v4-signing-enabled", "false", "--min-sdk-version", MIN_SDK, "--out", final, apk, env={**os.environ, "OCAM_PW": pw})
    if certs(final) != [want]:
        final.unlink()
        die("签出来的证书和仓库里登记的不一样，没有发布。用错密钥的话，装过的人就更新不了。")
    data, n = final.read_bytes(), notes(name)
    digest = hashlib.sha256(data).hexdigest()
    latest = {"format": 1, "code": code, "name": name, "tag": "ocam-v" + name, "date": time.strftime("%Y-%m-%d", time.gmtime()), "apk": final.name, "size": len(data), "sha256": digest, "min_sdk": MIN_SDK, "notes": n}
    (out / "latest.json").write_text(json.dumps(latest, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    (out / "SHA256SUMS").write_text("%s  %s\n" % (digest, final.name))
    (out.parent / "notes.md").write_text("\n".join("- " + x for x in n["zh"]) + "\n\n" + "\n".join("- " + x for x in n["en"]) + "\n\nSHA-256 `%s`\n\n发布证书 SHA-256 `%s`\n" % (digest, want), encoding="utf-8")
    print("好了：%s（%.1f MB）" % (final, len(data) / 1e6))


if __name__ == "__main__":
    c, a = (sys.argv[1] if len(sys.argv) > 1 else ""), sys.argv[2:]
    if c == "version":
        version()
    elif c == "check" and a:
        check(a[0])
    elif c == "pack" and len(a) in (2, 4):
        pack(Path(a[0]).resolve(), Path(a[1]).resolve(), a[3] if len(a) == 4 and a[2] == "--keystore" else None)
    else:
        sys.exit(__doc__)
