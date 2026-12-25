#!/usr/bin/env python3
"""提交和推送前的检查。.githooks 会自动调用，GitHub 上也跑同一份。只用标准库，兼容 Python 3.9。

  python3 tools/gate.py commit          提交前：邮箱，不该进 Git 的文件，凭证和私人信息
  python3 tools/gate.py message 文件     提交说明
  python3 tools/gate.py push            推送前：测过没有，每个新提交再查一遍（从标准输入读 git 给的列表）
  python3 tools/gate.py range A..B      GitHub 上用：查一段提交

不想公开的词写进 .local/private-words.txt，一行一个，比如真名、真实邮箱、IMEI。这个文件不进 Git。
"""
import json
import re
import struct
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
NOREPLY = re.compile(r"(@users\.noreply\.github\.com|^noreply@github\.com)$")
UPSTREAM = ["--not", "--remotes=upstream", "--tags=[0-9]*"]          # 上游的提交不归我们管
ZERO = re.compile(r"^0+$")
FORBIDDEN = [(re.compile(p), why) for p, why in (
    (r"(^|/)\.local/|^TODO\.md$|(^|/)CLAUDE\.local\.md$|^\.claude/settings\.local\.json$|^\.claude/skills/", "只留在本地"),
    (r"^testdata/phone/(?!\.gitignore$)", "手机里的照片"),
    (r"\.(jks|keystore|p12|pfx|pkcs12|key|pepk)$|(^|/)(keystore|local)\.properties$|(^|/)\.env(\.[^/]+)?$|(^|/)id_(rsa|ed25519|ecdsa)$|original-release", "钥匙或凭证"),
    (r"\.(onnx|pth|pt|safetensors|apk|aab|idsig)$", "太大，放到 GitHub 的发布里"))]
SECRETS = [(re.compile(p), why) for p, why in (
    (r"-----BEGIN [A-Z ]*PRIVATE KEY( BLOCK)?-----", "私钥"),
    (r"\bgh[pousr]_[A-Za-z0-9]{36,}|\bgithub_pat_[A-Za-z0-9_]{50,}", "GitHub 令牌"),
    (r"\b(AKIA|ASIA)[0-9A-Z]{16}\b", "AWS 密钥"),
    (r"\bAIza[0-9A-Za-z_\-]{35}", "Google 密钥"),
    (r"\bsk-(ant-|proj-)?[A-Za-z0-9_\-]{32,}", "AI 服务的密钥"),
    (r"\bxox[abprs]-[A-Za-z0-9\-]{10,}|\bnpm_[A-Za-z0-9]{36}\b|\b\d{8,10}:AA[A-Za-z0-9_\-]{33}\b", "令牌"),
    (r"\beyJ[A-Za-z0-9_\-]{10,}\.eyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}", "登录令牌"))]
ASSIGN = re.compile(r"(?i)\b[\w.\-]*(password|passwd|secret|api_?key|access_?token|auth_?token)[\w\-]*[\"']?\s*[:=]\s*(\"[^\"\s]{8,}\"|'[^'\s]{8,}')")
PLAIN = re.compile(r"(?i)^\s*[\w.\-]*(password|passwd|secret|api_?key|token)[\w\-]*\s*=\s*([^\s\"'$<{(]{8,})\s*$")     # .properties 那种没有引号的
RECOVERY = re.compile(r"\bOCK1(-[0-9A-HJKMNP-TV-Z]{4}){7}\b", re.I)                                    # 恢复密钥一律拦，没有例外：测试用的假密钥也不写进文件，见 CLAUDE.md“测试用的假密钥”
IMEI = re.compile(r"(?<![\d.\-])\d{15}(?![\d.\-])")
SAMPLES = {"490154203237518", "356938035643809", "000000000000000"}                                    # 公开的样例 IMEI


def git(*a, **kw):
    r = subprocess.run(["git", "-C", str(ROOT), "-c", "core.quotepath=off", *a], capture_output=True, **kw)
    if r.returncode:
        sys.exit("git %s 失败：%s" % (" ".join(a[:2]), r.stderr.decode(errors="replace").strip()[:300]))
    return r.stdout


def text(*a):
    return git(*a).decode("utf-8", errors="replace")


# ---------- 查内容 ----------
def private_words():
    f = ROOT / ".local/private-words.txt"
    return [w.strip() for w in f.read_text(encoding="utf-8").splitlines() if len(w.strip()) > 2 and not w.startswith("#")] if f.exists() else []


def luhn(n):
    d = [int(c) for c in n]
    return sum(d[-1::-2] + [sum(divmod(2 * x, 10)) for x in d[-2::-2]]) % 10 == 0


def look(line, words):                                  # 一行里有没有不该公开的东西
    if "secrets." in line and "${{" in line:
        line = re.sub(r"\$\{\{.*?\}\}", "", line)
    for pat, why in SECRETS:
        if pat.search(line):
            return why
    m = ASSIGN.search(line) or PLAIN.search(line)
    if m:
        v = m[2].strip("\"'")
        if not re.search(r"(?i)^(\$|%|<|\{)|example|changeme|placeholder|dummy|xxxx|password|secret|\*\*\*|^[a-z_.\-/ ]+$|^[A-Z_]+$", v):
            return "像是写死的密码"
    if RECOVERY.search(line):
        return "恢复密钥"
    for m in IMEI.finditer(line):
        if m[0] not in SAMPLES and luhn(m[0]):
            return "像是 IMEI"
    low = line.lower()
    for w in words:
        if w.lower() in low:
            return "你写在 .local/private-words.txt 里的词"
    return None


def gps(b):                                             # JPEG 的 EXIF 里有没有经纬度
    p = 2
    while b[:2] == b"\xff\xd8" and p + 4 <= len(b) and b[p] == 0xFF and b[p + 1] not in (0xDA, 0xD9):
        n = struct.unpack(">H", b[p + 2:p + 4])[0]
        d = b[p + 4:p + 2 + n]
        if b[p + 1] == 0xE1 and d.startswith(b"Exif\0\0"):
            t = d[6:]
            e = "<" if t[:2] == b"II" else ">"

            def ifd(o):
                k = struct.unpack(e + "H", t[o:o + 2])[0]
                return {struct.unpack(e + "H", t[o + 2 + 12 * i:o + 4 + 12 * i])[0]: struct.unpack(e + "I", t[o + 10 + 12 * i:o + 14 + 12 * i])[0] for i in range(k)}
            try:
                top = ifd(struct.unpack(e + "I", t[4:8])[0])
                if 0x8825 in top and {2, 4} & set(ifd(top[0x8825])):
                    return True
            except struct.error:
                return True                             # 看不懂就当有
        if b[p + 1] == 0xE1 and b"GPSLatitude" in d:
            return True
        p += 2 + n
    return False


def added(diff):                                        # 只看新加的行：(文件, 内容)
    f, wide = "", 1
    for x in diff.splitlines():
        if x.startswith("diff --"):
            f, wide = "", 2 if x.startswith(("diff --cc", "diff --combined")) else 1       # 合并提交每行前面有两列符号
        elif x.startswith("+++ ") and not f:
            f = x[4:].split("\t")[0]
            f = f[2:] if f.startswith("b/") else f
        elif f and "+" in x[:wide] and "-" not in x[:wide]:
            yield f, x[wide:]


def scan(diff, files, blob):                            # files：[(状态, 路径)]，blob：读文件内容的函数
    bad, words = [], private_words()
    for f in files:
        for pat, why in FORBIDDEN:
            if pat.search(f):
                bad.append("%s：不能进 Git（%s）" % (f, why))
        for w in words:
            if w.lower() in f.lower():
                bad.append("%s：文件名里有不公开的词" % f)
        b = blob(f)
        if len(b) > 10 << 20:
            bad.append("%s：超过 10 MB" % f)
        if f.lower().endswith((".jpg", ".jpeg")) and gps(b):
            bad.append("%s：照片里带着拍摄位置" % f)
    seen = set()
    for f, line in added(diff):
        why = look(line, words)
        if why and (f, why) not in seen:
            seen.add((f, why))
            bad.append("%s：%s" % (f, why))             # 不把内容打印出来
    return bad


def stop(bad, title):
    if bad:
        print(title, file=sys.stderr)
        for b in bad[:30]:
            print("  - " + b, file=sys.stderr)
        sys.exit(1)


# ---------- 提交前 ----------
def ident(kind):
    return re.search(r"<([^>]*)>", text("var", kind))[1]


def commit():
    bad = ["%s的邮箱是 %s，要换成 GitHub 的 noreply 邮箱" % (n, e) for n, e in (("作者", ident("GIT_AUTHOR_IDENT")), ("提交者", ident("GIT_COMMITTER_IDENT"))) if not NOREPLY.search(e)]
    files = [f for f in text("diff", "--cached", "--name-only", "--diff-filter=ACMRT", "-z").split("\0") if f]
    bad += scan(text("diff", "--cached", "-U0", "--no-color", "--no-ext-diff", "--diff-filter=ACMRT"), files, lambda f: git("show", ":" + f))
    stop(bad, "没有提交，先处理这些：")


def message(path):
    bad = [why for x in Path(path).read_text(encoding="utf-8", errors="replace").splitlines() if not x.startswith("#") for why in [look(x, private_words())] if why]
    stop(sorted(set(bad)), "提交说明里有不该公开的东西：")


# ---------- 一段提交 ----------
def history(revs):
    bad = []
    for c in text("rev-list", *revs).split():
        a, e, n = text("log", "-1", "--format=%ae%n%ce%n%s", c).splitlines()[:3]
        if not NOREPLY.search(a) or not NOREPLY.search(e):
            bad.append("提交 %s 的邮箱不是 noreply" % c[:9])
        files = [f for f in text("diff-tree", "-r", "--root", "--no-commit-id", "--name-only", "--diff-filter=ACMRT", "-z", "-c", c).split("\0") if f]
        bad += ["提交 %s，%s" % (c[:9], b) for b in scan(text("show", "--format=%x20", "-U0", "--no-color", "--no-ext-diff", "--cc", c), files, lambda f: git("show", c + ":" + f))]
        bad += ["提交 %s 的说明：%s" % (c[:9], why) for x in text("log", "-1", "--format=%B", c).splitlines() for why in [look(x, private_words())] if why]
    return bad


DOCS = re.compile(r"^(docs/|design/)|\.md$")


def tested(sha):                                        # 从 sha 往回找最近一次测过的；从那以后只改了文档就算数
    docs = lambda old: all(DOCS.search(x) for x in (text("diff", "--name-only", old, sha) if old else text("ls-tree", "-r", "--name-only", sha)).split("\n") if x)    # noqa: E731
    for row in text("log", "--first-parent", "-50", "--format=%H %T", sha).splitlines():
        c, tree = row.split()
        f = ROOT / ".local/tests" / tree
        if f.exists() and json.loads(f.read_text(encoding="utf-8")).get("ok"):
            return docs(c)
    return docs(subprocess.run(["git", "-C", str(ROOT), "merge-base", sha, "refs/remotes/origin/main"], capture_output=True, text=True).stdout.strip())


def push(lines):
    bad = []
    for row in lines:
        lref, lsha, rref, rsha = row.split()
        if ZERO.match(lsha):
            bad.append("不能删远端的分支或标签：%s" % rref)
            continue
        if rref.startswith("refs/tags/") and not rref.startswith("refs/tags/ocam-"):
            bad.append("只推 ocam- 开头的标签：%s" % rref)
            continue
        if rref in ("refs/heads/main", "refs/heads/master") and not ZERO.match(rsha):
            bad.append("main 只能通过 PR 合并。开一个分支推上去。")
            continue
        if not ZERO.match(rsha) and subprocess.run(["git", "-C", str(ROOT), "merge-base", "--is-ancestor", rsha, lsha], capture_output=True).returncode:
            bad.append("%s 和远端分叉了，不能强推。先合并远端的。" % rref)
            continue
        bad += history([lsha, "--not", "--remotes=origin", "--remotes=upstream", "--tags=[0-9]*"])
        if rref.startswith("refs/heads/") and not tested(lsha):
            bad.append("%s 还没测过。先提交，再跑 uv run tools/test.py，通过了再推。" % lref)
    stop(bad, "没有推送，先处理这些：")


if __name__ == "__main__":
    c, rest = (sys.argv[1] if len(sys.argv) > 1 else ""), sys.argv[2:]
    if c == "commit":
        commit()
    elif c == "message" and rest:
        message(rest[0])
    elif c == "push":
        push([x for x in sys.stdin.read().splitlines() if x.strip()])
    elif c == "range" and rest:
        stop(history([rest[0], *UPSTREAM]), "这些提交有问题：")
        print("邮箱、文件、凭证都查过了，没有问题")
    else:
        sys.exit(__doc__)
