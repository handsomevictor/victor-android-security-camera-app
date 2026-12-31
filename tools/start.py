#!/usr/bin/env python3
"""第 0 步：在作者已经建好的仓库里，把 GrapheneOS 相机接进来做底子。只跑一次，跑第二次也没事。

  python3 tools/start.py [--email 编号+用户名@users.noreply.github.com]

只改这个仓库自己的设置，不动全局的；不推送，推送前先看一眼它做了什么。
"""
import re
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ocam_env import LOCAL, ROOT, die  # noqa: E402

BASE, URL = "95", "https://github.com/GrapheneOS/Camera.git"
LOCAL_ONLY = [".local/", "TODO.md", "CLAUDE.local.md", ".claude/skills/", ".claude/settings.local.json", "testdata/phone/*", "!testdata/phone/.gitignore", "*.onnx", ".DS_Store", "__pycache__/", "node_modules/", "web-verify/dist/", ".hypothesis/"]   # 和 PLAN.md 7.9 的表一致


def git(*a, check=True):
    r = subprocess.run(["git", "-C", str(ROOT), *a], capture_output=True, text=True)
    if check and r.returncode:
        die("git %s 失败：%s" % (" ".join(a[:3]), (r.stderr or r.stdout).strip()[-900:]))
    return r.stdout.strip() if check else r


def names(rev, *path):
    return [f for f in git("ls-tree", "-r", "-z", "--name-only", rev, *path).split("\0") if f]


def gh(*a):
    try:
        r = subprocess.run(["gh", *a], capture_output=True, text=True, cwd=ROOT)
    except FileNotFoundError:
        return ""
    return r.stdout.strip() if r.returncode == 0 else ""


def settings(email):
    email = email or gh("api", "user", "--jq", '"\\(.id)+\\(.login)@users.noreply.github.com"')
    m = re.fullmatch(r"(?:\d+\+)?([\w\-]+)@users\.noreply\.github\.com", email or "")
    if not m:
        die("不知道 noreply 邮箱。在 GitHub 的 Settings → Emails 里能看到，用 --email 写上。")
    for k, v in (("user.email", email), ("user.name", m[1]), ("core.hooksPath", ".githooks"), ("push.followTags", "false"), ("pull.rebase", "false")):
        git("config", "--local", k, v)
    ex = ROOT / git("rev-parse", "--git-path", "info/exclude")
    ex.parent.mkdir(exist_ok=True)
    have = ex.read_text(encoding="utf-8") if ex.exists() else ""
    ex.write_text(have.rstrip("\n") + "\n" + "".join(x + "\n" for x in LOCAL_ONLY if x not in have.split("\n")), encoding="utf-8")
    for hook in (ROOT / ".githooks").iterdir():
        hook.chmod(0o755)                               # 解压时可能丢了可执行标记，丢了 git 就不会运行它
    (LOCAL / "tests").mkdir(parents=True, exist_ok=True)
    words = LOCAL / "private-words.txt"
    if not words.exists():
        words.write_text("# 不想公开的词，一行一个：真名、真实邮箱、IMEI、手机序列号。提交时碰到就拦下。\n", encoding="utf-8")
    keep = ROOT / "testdata/phone/.gitignore"
    keep.parent.mkdir(parents=True, exist_ok=True)
    keep.write_text("*\n!.gitignore\n")
    print("提交用 %s <%s>，只对这个仓库生效" % (m[1], email))


def upstream():
    if "upstream" not in git("remote").split():
        git("remote", "add", "upstream", URL)
    git("fetch", "--quiet", "--tags", "upstream")
    git("remote", "set-head", "upstream", "-a")
    r = git("-c", "gpg.format=ssh", "-c", "gpg.ssh.allowedSignersFile=%s" % (ROOT / "tools/allowed_signers"), "verify-tag", BASE, check=False)
    if r.returncode:
        die("版本 %s 的签名验不过，不要用。%s" % (BASE, r.stderr.strip()[-200:]))
    print("GrapheneOS 相机版本 %s，签名是真的" % BASE)


def make_room():                                        # 上游也有的文件名，让给上游
    clash, kept = sorted(set(names("HEAD")) & set(names(BASE))), []
    for f in clash:
        if f == "README.md":                            # GitHub 优先显示 .github/README.md，所以我们的说明放那里
            if (ROOT / ".github/README.md").exists():
                git("rm", "-q", "--", f)
            else:
                (ROOT / ".github").mkdir(exist_ok=True)
                git("mv", f, ".github/README.md")
            kept.append("README.md 挪到了 .github/README.md，GitHub 上照样显示")
        elif f == "LICENSE":
            if "MIT License" in (ROOT / f).read_text(encoding="utf-8", errors="replace"):
                git("rm", "-q", "--", f)
            else:
                git("mv", f, "LICENSE.ocam")
                kept.append("你原来的许可证不是 MIT，改名叫 LICENSE.ocam 留着。上游是 MIT，请作者决定我们的代码用哪个")
        elif f == ".gitignore":
            git("rm", "-q", "--", f)
            kept.append(".gitignore 换成上游的")
        else:
            die("这个文件上游也有，不知道该怎么办，问作者：%s" % f)
    if clash:
        git("commit", "-q", "-m", "让出上游要用的文件名")
    return kept


def main(email):
    if Path(git("rev-parse", "--show-toplevel")).resolve() != ROOT:
        die("这些文件要放在仓库的根目录。现在在 %s。" % ROOT)
    origin = git("remote", "get-url", "origin", check=False).stdout.strip()
    if not origin:
        die("这个仓库还没有连到 GitHub（origin）。请作者先建好。")
    settings(email)
    upstream()
    if git("rev-parse", "--verify", "-q", "HEAD", check=False).returncode:      # 空仓库：先给 main 一个最小的开头，PR 才有地方合
        git("symbolic-ref", "HEAD", "refs/heads/main")
        (ROOT / ".github").mkdir(exist_ok=True)
        (ROOT / ".github/README.md").write_text("# Original\n\n正在开发。\n", encoding="utf-8")
        git("add", ".github/README.md")
        git("commit", "-q", "-m", "开始")
        print("仓库是空的，建了 main 分支。先推它：git push -u origin main")
    if git("merge-base", "--is-ancestor", BASE, "HEAD", check=False).returncode == 0:
        return print("底子已经接好了，不用再跑")
    if git("branch", "--show-current") != "main":
        die("先回到 main 分支。仓库的默认分支要叫 main，叫别的名字就请作者在 GitHub 上改过来。")
    if git("status", "--porcelain", "--untracked-files=no"):
        die("有没提交的改动，先处理好。")
    git("switch", "-q", "-c", "ocam-base")
    kept = make_room()
    git("merge", "-q", "--allow-unrelated-histories", "--no-edit", "-m", "底子：GrapheneOS Camera %s" % BASE, BASE)
    git("rm", "-q", "--", *names(BASE, ".github"))      # 上游的自动任务会天天开 PR，不要；我们自己的在 ocam-*.yml
    version = ROOT / "app/src/ocam/version.properties"   # App 从这里知道自己的版本，和去哪个仓库查更新
    if not version.exists():
        repo = re.search(r"github\.com[:/]([\w.\-]+/[\w.\-]+?)(?:\.git)?$", origin)
        version.parent.mkdir(parents=True, exist_ok=True)
        version.write_text("name=1.0.0\nrepo=%s\n" % (repo[1] if repo else "用户名/仓库名"), encoding="utf-8")
    git("add", "-A")
    git("commit", "-q", "-m", "计划、设计图和工具")
    for k in kept:
        print("注意：" + k)
    print("好了。现在在 ocam-base 分支上，共 %d 个文件，%d 个是上游的。" % (len(names("HEAD")), len(set(names("HEAD")) & set(names(BASE)))))
    print("下一步：uv run tools/upstream.py hooks，然后照 PLAN.md 第 0 步继续。")


if __name__ == "__main__":
    a = sys.argv[1:]
    if a and a[0] != "--email":
        sys.exit(__doc__)
    main(a[1] if len(a) > 1 else None)
