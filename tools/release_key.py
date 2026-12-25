#!/usr/bin/env python3
"""发布密钥：证明安装包是你本人发布的。只能由你自己在终端里运行，不要让 CC 运行。

  python3 tools/release_key.py            生成一把，存三份：这台电脑、Bitwarden、GitHub
  python3 tools/release_key.py github     密钥已经有了，只重新放进 GitHub
  python3 tools/release_key.py show       只显示谷歌登记要填的两行字

密钥丢了，装过的人就再也收不到更新，只能卸载重装。所以三份都要有。
"""
import base64
import getpass
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ocam_env import RELEASE, ROOT, die  # noqa: E402

DIR = Path.home() / "original-release"
KEY, ALIAS, CERT = DIR / "release.p12", "original", ROOT / "app/src/ocam/release-cert.sha256"


def keytool():
    for p in (os.environ.get("JAVA_HOME"), "/Applications/Android Studio.app/Contents/jbr/Contents/Home", "/opt/homebrew/opt/openjdk"):
        if p and Path(p, "bin/keytool").exists():
            return str(Path(p, "bin/keytool"))
    found = shutil.which("keytool")
    if found and subprocess.run([found, "-help"], capture_output=True).returncode == 0:
        return found
    die("找不到 keytool，它在 JDK 或 Android Studio 里。")


def run(*a, env=None, data=None):
    r = subprocess.run([str(x) for x in a], input=data, capture_output=True, env=env, cwd=ROOT)
    if r.returncode:
        die("%s 失败：%s" % (Path(str(a[0])).name, (r.stderr or r.stdout).decode(errors="replace").strip()[-500:]))
    return r.stdout


def make():
    if KEY.exists():
        die("已经有一把了：%s。换掉它，装过的人就更新不了。要重新放进 GitHub，运行 python3 tools/release_key.py github" % KEY)
    abc = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"
    pw = "-".join("".join(secrets.choice(abc) for _ in range(6)) for _ in range(5))
    print("\n密码（只显示这一次）：\n\n    %s\n\n1. 在 Bitwarden 新建一条，名字写“Original 发布密钥”，把密码存进去。" % pw)
    for left in (2, 1, 0):
        if getpass.getpass("   存好以后，从 Bitwarden 复制回来，粘贴在这里（不会显示）：").strip() == pw:
            break
        if not left:
            die("对不上，什么都没有生成。重新运行一次。")
        print("   对不上，再来一次。")
    DIR.mkdir(mode=0o700, exist_ok=True)
    run(keytool(), "-genkeypair", "-storetype", "PKCS12", "-keystore", KEY, "-alias", ALIAS, "-keyalg", "RSA", "-keysize", "4096", "-sigalg", "SHA512withRSA", "-validity", "18250",
        "-dname", "CN=Original", "-storepass:env", "OCAM_PW", env={**os.environ, "OCAM_PW": pw})
    KEY.chmod(0o600)
    print("2. 电脑上这份：%s" % KEY)
    print("3. 把这个文件作为附件，加到刚才那条 Bitwarden 里。")
    while input("   加好了就输入 y：").strip().lower() != "y":
        pass
    return pw


def fingerprint(pw):
    if not KEY.exists():
        die("这台电脑上没有 %s，先从 Bitwarden 下载回来。" % KEY)
    r = subprocess.run([keytool(), "-list", "-v", "-keystore", str(KEY), "-alias", ALIAS, "-storepass:env", "OCAM_PW"], capture_output=True, env={**os.environ, "OCAM_PW": pw, "LC_ALL": "C"})
    fp = re.search(r"SHA256: ((?:[0-9A-F]{2}:){31}[0-9A-F]{2})", r.stdout.decode(errors="replace"))
    if r.returncode or not fp:
        die("打不开密钥，多半是密码不对。")
    fp = fp[1]
    CERT.parent.mkdir(parents=True, exist_ok=True)
    CERT.write_text(fp + "\n")                          # 公开的，可以进 Git
    return fp


def github(pw):
    url = run("git", "remote", "get-url", "origin").decode().strip()
    m = re.search(r"github\.com[:/]([\w.\-]+/[\w.\-]+?)(?:\.git)?$", url) or die("origin 不是 GitHub 上的仓库：%s" % url)
    repo, env = m[1], "repos/%s/environments/release" % m[1]
    run("gh", "api", "-X", "PUT", env, "--input", "-", data=json.dumps({"deployment_branch_policy": {"protected_branches": False, "custom_branch_policies": True}}).encode())
    have = json.loads(run("gh", "api", env + "/deployment-branch-policies") or b"{}")
    if "main" not in [b["name"] for b in have.get("branch_policies", [])]:
        run("gh", "api", "-X", "POST", env + "/deployment-branch-policies", "-f", "name=main")
    for name, value in (("RELEASE_KEYSTORE_B64", base64.b64encode(KEY.read_bytes())), ("RELEASE_KEYSTORE_PASSWORD", pw.encode())):
        run("gh", "secret", "set", name, "--env", "release", "--repo", repo, data=value)
    print("4. GitHub 这份：%s 的 release 环境，只有 main 分支用得到" % repo)


def show(fp):
    print("\n谷歌登记要填的两行字：\n\n    包名        %s\n    SHA-256     %s\n" % (RELEASE, fp))
    print("打开 https://android.google.com/developerconsole ，Packages → Register package name，照着填。\n做完在 TODO.md 里打勾，然后关掉这个窗口。")


if __name__ == "__main__":
    c = sys.argv[1] if len(sys.argv) > 1 else "make"
    if c == "show":
        show(CERT.read_text().strip() if CERT.exists() else die("还没有生成"))
    elif c in ("make", "github"):
        if os.environ.get("CLAUDECODE") or not sys.stdin.isatty():
            die("请在你自己的终端里运行，不要让 CC 运行：密码会显示在屏幕上。")
        p = make() if c == "make" else getpass.getpass("发布密钥的密码（在 Bitwarden 里）：").strip()
        f = fingerprint(p)
        github(p)
        show(f)
    else:
        sys.exit(__doc__)
