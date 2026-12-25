#!/usr/bin/env python3
"""护栏：CC 每次跑命令、改文件之前先过这一关，碰到红线就拦下，并告诉 CC 该怎么做。

由 .claude/settings.json 的 PreToolUse 调用。拦下的命令在任何权限模式下都跑不了。
只用标准库，兼容 macOS 自带的 Python 3.9。改了它就跑一遍：uv run tools/test_tools.py
"""
import glob
import json
import os
import re
import sys

ROOT = os.path.realpath(os.environ.get("CLAUDE_PROJECT_DIR") or os.path.join(os.path.dirname(os.path.abspath(__file__)), "../.."))
HOME = os.path.expanduser("~")
OURS = {"ANDROID_ADB_SERVER_PORT": "15640", "ADB_USB": "0", "ADB_MDNS": "0", "ADB_EMU": "0"}     # 和 tools/ocam_env.py 一致
KEY_DIR = "original-release"                                                                    # 发布密钥的文件夹，在仓库外面
NOREPLY = re.compile(r"(@users\.noreply\.github\.com|^noreply@github\.com)$")


class Deny(Exception):
    pass


class Ask(Exception):
    pass


# ---------- 把一段 shell 拆成一条条简单命令 ----------
class Cmd:
    def __init__(self):
        self.words, self.outs, self.stdin = [], [], None


def close(s, i):                                        # s[i] 是 “(”，返回对应 “)” 的位置
    depth = 0
    while i < len(s):
        c = s[i]
        if c == "\\":
            i += 2
            continue
        if c == "'":
            i = s.index("'", i + 1)
        elif c == '"':
            i = quote(s, i)
        elif c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    raise ValueError("括号没有配对")


def quote(s, i):                                        # s[i] 是双引号，返回配对的双引号
    i += 1
    while i < len(s):
        if s[i] == "\\":
            i += 2
            continue
        if s[i] == "$" and s[i + 1:i + 2] == "(":
            i = close(s, i + 1)
        elif s[i] == '"':
            return i
        i += 1
    raise ValueError("引号没有配对")


def tick(s, i):                                         # s[i] 是反引号，返回配对的反引号
    i += 1
    while i < len(s):
        if s[i] == "\\":
            i += 2
            continue
        if s[i] == "`":
            return i
        i += 1
    raise ValueError("反引号没有配对")


def split(s):
    out, cmd, word, i, docs, target = [], Cmd(), None, 0, [], None

    def end_word():
        nonlocal word, target
        if word is None:
            return
        if target == "out":
            cmd.outs.append(word)
        elif target == "str":
            cmd.stdin = word
        elif isinstance(target, dict):
            target["end"] = word
        elif target is None:
            cmd.words.append(word)
        word, target = None, None

    def end_cmd():
        nonlocal cmd
        end_word()
        if cmd.words or cmd.outs:
            out.append(cmd)
        cmd = Cmd()

    while i < len(s):
        c = s[i]
        if c == "\\":
            if s[i + 1:i + 2] != "\n":
                word = (word or "") + s[i + 1:i + 2]
            i += 2
        elif c == "'":
            j = s.index("'", i + 1)
            word = (word or "") + s[i + 1:j]
            i = j + 1
        elif c == '"':
            j = quote(s, i)
            body = s[i + 1:j]
            for sub in subs(body):
                out.extend(split(sub))
            word = (word or "") + re.sub(r'\\(["\\$`])', r"\1", body)
            i = j + 1
        elif c == "$" and s[i + 1:i + 3] == "((":       # 算术，不过也当命令看一遍
            j = close(s, i + 1)
            out.extend(split(s[i + 3:j - 1]))
            word = (word or "") + s[i:j + 1]
            i = j + 1
        elif c in "$<>" and s[i + 1:i + 2] == "(":
            j = close(s, i + 1)
            out.extend(split(s[i + 2:j]))
            word = (word or "") + s[i:j + 1]
            i = j + 1
        elif c == "`":
            j = tick(s, i)
            out.extend(split(s[i + 1:j].replace("\\`", "`")))
            word = (word or "") + s[i:j + 1]
            i = j + 1
        elif c == "#" and word is None:
            while i < len(s) and s[i] != "\n":
                i += 1
        elif c in " \t\r":
            end_word()
            i += 1
        elif c == "\n":
            end_word()
            i += 1
            for d in docs:                              # 换行以后才是 heredoc 的正文
                lines = []
                while i < len(s):
                    j = s.find("\n", i)
                    j = len(s) if j < 0 else j
                    line = s[i:j]
                    i = j + 1
                    if (line.lstrip("\t") if d["tab"] else line) == d["end"]:
                        break
                    lines.append(line)
                d["cmd"].stdin = "\n".join(lines)
            docs = []
            end_cmd()
        elif c in ";|&()":
            if c == "&" and s[i + 1:i + 2] == ">":      # &> 文件
                end_word()
                target, i = "out", i + (3 if s[i + 2:i + 3] == ">" else 2)
                continue
            end_cmd()
            i += 1
        elif c == "<":
            if word is not None and word.isdigit():
                word = None
            end_word()
            if s[i:i + 3] == "<<<":
                target, i = "str", i + 3
            elif s[i:i + 2] == "<<":
                d = {"cmd": cmd, "tab": s[i + 2:i + 3] == "-", "end": ""}
                docs.append(d)
                target, i = d, i + (3 if d["tab"] else 2)
            else:
                target, i = "in", i + (2 if s[i + 1:i + 2] == "&" else 1)
        elif c == ">":
            if word is not None and word.isdigit():
                word = None
            end_word()
            i += 1
            if s[i:i + 1] in (">", "|"):
                i += 1
            if s[i:i + 1] == "&":                       # 2>&1 不是写文件
                target, i = "in", i + 1
            else:
                target = "out"
        else:
            word = (word or "") + c
            i += 1
    end_cmd()
    return out


def subs(s):                                            # 双引号里面的 $(…) 和 `…`
    i = 0
    while i < len(s):
        if s[i] == "\\":
            i += 2
            continue
        if s[i] == "$" and s[i + 1:i + 2] == "(":
            j = close(s, i + 1)
            yield s[i + 3:j - 1] if s[i + 2:i + 3] == "(" else s[i + 2:j]
            i = j
        elif s[i] == "`":
            j = tick(s, i)
            yield s[i + 1:j].replace("\\`", "`")
            i = j
        i += 1


# ---------- 去掉外壳，找到真正要跑的程序 ----------
KEYWORDS = {"if", "then", "elif", "else", "do", "while", "until", "!", "{", "}", "time", "coproc", "fi", "done", "esac"}
WRAP = {                                                # 外壳程序：要再吃掉一个词的选项
    "env": ("-u", "-C", "-S"), "nice": ("-n",), "nohup": (), "timeout": ("-k", "-s"), "gtimeout": ("-k", "-s"), "caffeinate": ("-t", "-w"),
    "taskpolicy": ("-c", "-d", "-g", "-t", "-l"), "command": (), "builtin": (), "exec": ("-a",), "stdbuf": ("-i", "-o", "-e"), "setsid": (),
    "xargs": ("-I", "-n", "-P", "-L", "-d", "-s", "-E", "-a"), "arch": (), "watch": ("-n",), "time": (), "chronic": (), "noglob": (), "nocorrect": ()}
SHELLS = {"bash", "sh", "zsh", "dash", "ksh", "fish"}
CODE = {"python", "python3", "node", "ruby", "perl", "osascript", "deno", "bun", "swift", "php"}
ASSIGN = re.compile(r"^([A-Za-z_]\w*)\+?=(.*)$", re.S)


def base(w):
    return w.rstrip("/").split("/")[-1]


def unwrap(words):                                      # 返回 (程序, 参数, 环境变量, 经过的外壳)
    words, env, via = list(words), {}, []
    while words:
        w = words[0]
        if w in KEYWORDS:
            words.pop(0)
            continue
        m = ASSIGN.match(w)
        if m:
            env[m[1]] = m[2]
            words.pop(0)
            continue
        p = base(w)
        if p == "command" and len(words) > 1 and words[1] in ("-v", "-V"):
            return "which", words[2:], env, via
        if p in ("export", "declare", "typeset", "local", "readonly"):
            for x in words[1:]:
                m = ASSIGN.match(x)
                if m:
                    env[m[1]] = m[2]
            return p, words[1:], env, via
        if p == "uv" and len(words) > 1 and words[1] == "run":
            words = words[2:]
            while words and words[0].startswith("-"):
                o = words.pop(0)
                if o == "--":
                    break
                if o in ("--with", "--python", "-p", "--group", "--extra", "--project", "--directory", "--index", "--env-file", "--with-requirements", "-m", "--module") and words:
                    words.pop(0)
            via.append("uv")
            continue
        if p in WRAP:
            words.pop(0)
            via.append(p)
            while words and words[0].startswith("-") and words[0] != "--":
                o = words.pop(0)
                if o in WRAP[p] and words:
                    words.pop(0)
            if words and words[0] == "--":
                words.pop(0)
            if p in ("timeout", "gtimeout") and words:
                words.pop(0)
            continue
        if p in ("sudo", "doas", "su"):
            return p, words[1:], env, via
        if re.fullmatch(r"python[\d.]*|uvx", p) and len(words) > 1 and not words[1].startswith("-"):
            return base(words[1]), words[2:], env, via + [w]
        return p, words[1:], env, via + ([w] if "/" in w else [])
    return "", [], env, via


# ---------- 路径 ----------
def allowed_roots():
    r = [ROOT, "/tmp", "/private/tmp", "/dev", "/var/folders", "/private/var/folders", os.path.join(HOME, ".claude/projects"), os.path.join(HOME, ".claude/plans")]
    if os.environ.get("TMPDIR"):
        r.append(os.environ["TMPDIR"])
    return [os.path.realpath(x) for x in r]


def expand(path, cwd):                                  # 把 ~、$HOME、$PWD 换成真的路径；看不出是哪里就返回 None
    p = path.replace("${HOME}", HOME).replace("$HOME", HOME).replace("${CLAUDE_PROJECT_DIR}", ROOT).replace("$CLAUDE_PROJECT_DIR", ROOT)
    p = re.sub(r"\$\{?PWD\}?", lambda m: cwd, p).replace("$TMPDIR", os.environ.get("TMPDIR", "/tmp"))
    p = re.sub(r"^\$\((git rev-parse --show-toplevel|pwd)\)", lambda m: ROOT if "git" in m[0] else cwd, p)
    if p.startswith("~"):
        p = os.path.expanduser(p)
    if p.startswith(("$", "`")):
        return None
    return os.path.join(cwd, p)


def inside(path, cwd):
    p = expand(path, cwd)
    if p is None:
        return None                                     # 看不出是哪里
    q = os.path.realpath(p.split("*")[0]) if "*" in p else os.path.realpath(p)
    return any(q == r or q.startswith(r + os.sep) for r in allowed_roots())


# 护栏自己的文件。用 Edit 工具改时会先问作者；命令行一律不能改，否则 CC 改一行就能把护栏关掉。
# macOS 的文件名不分大小写，所以这里也不分。
PROTECTED = re.compile(r"^(\.claude/(settings(\.local)?\.json|hooks/)|\.githooks/|tools/(gate|phone|ocam_env)\.py$)", re.I)
HOLDS = (".", ".claude", ".claude/hooks", ".githooks", "tools")         # 装着护栏文件的文件夹，不能整个删掉、挪走、改权限
GUARD_MSG = "这是红线的检查脚本，不能用命令行改。确实要改，就用 Edit 工具，那时会先问作者。"
HOLDS_MSG = "这个文件夹里有红线的检查脚本，不能整个删掉、挪走或改权限。写出具体要动的文件或子文件夹。"


def protected(path, cwd, tree=False):                   # 是不是护栏的文件；tree：连装着它们的文件夹也算
    p = expand(path, cwd)
    if p is None:
        return None
    for q in (glob.glob(p) if re.search(r"[*?\[]", p) else []) or [p]:
        rel = os.path.relpath(os.path.realpath(q), ROOT)
        if PROTECTED.match(rel) or PROTECTED.match(rel + "/"):
            return GUARD_MSG
        if tree and rel.lower() in HOLDS:
            return HOLDS_MSG
    return None


def need_inside(paths, cwd, what, tree=None):
    for p in paths:
        ok = inside(p, cwd)
        if ok is None and what in ("删除", "移动"):
            raise Deny("看不出要%s的是哪里：%s。写出完整路径，只能动这个仓库和 /tmp 里的东西。" % (what, p[:80]))
        if ok is False:
            raise Deny("不能动仓库外面的文件：%s。只能写这个仓库和 /tmp。确实需要，就请作者自己来做。" % p[:80])
        why = protected(p, cwd, what in ("删除", "移动") if tree is None else tree)
        if why:
            raise Deny(why)


# ---------- 一条条规则 ----------
PHONE_MSG = "不能直接碰设备。模拟器用 tools/emu.py，手机用 tools/phone.py（要先经他同意）。"
GLOBAL_MSG = "这会改到整台电脑，影响别的项目。装在仓库的 .local/ 里，或者请作者自己决定。"


def positional(args, takes=()):                         # 去掉选项，只留普通参数
    out, i = [], 0
    while i < len(args):
        a = args[i]
        if a == "--":
            return out + args[i + 1:]
        if a.startswith("-") and a != "-":
            i += 1 if a in takes else 0
        else:
            out.append(a)
        i += 1
    return out


def git(args, env, cwd):
    cfg, i = [], 0
    while i < len(args) and args[i].startswith("-"):    # git 自己的选项，在子命令前面
        if args[i] == "-c" and i + 1 < len(args):
            cfg.append(args[i + 1])
            i += 1
        elif args[i] in ("-C", "--git-dir", "--work-tree", "--namespace"):
            i += 1
        i += 1
    sub, rest = (args[i], args[i + 1:]) if i < len(args) else ("", [])
    for c in cfg:
        k, _, v = c.partition("=")
        if k.lower() == "core.hookspath" or (k.lower() in ("user.email", "author.email", "committer.email") and not NOREPLY.search(v)):
            raise Deny("不能临时换掉提交检查或邮箱。提交只用 GitHub 的 noreply 邮箱。")
    for k in ("GIT_AUTHOR_EMAIL", "GIT_COMMITTER_EMAIL", "EMAIL"):
        if k in env and not NOREPLY.search(env[k]):
            raise Deny("提交只用 GitHub 的 noreply 邮箱。")
    if "--no-verify" in rest or (sub == "commit" and any(re.fullmatch(r"-[a-zA-Z]*n[a-zA-Z]*", a) for a in options(rest))):
        raise Deny("不能跳过提交和推送前的检查。检查没过就先修好。")
    if sub == "commit":
        for j, a in enumerate(rest):
            v = a.split("=", 1)[1] if a.startswith("--author=") else rest[j + 1] if a == "--author" and j + 1 < len(rest) else None
            if v and not re.search(r"<[^>]*@users\.noreply\.github\.com>", v):
                raise Deny("提交只用 GitHub 的 noreply 邮箱。")
    if sub == "config":
        write = any(a in ("--add", "--unset", "--unset-all", "--replace-all", "--rename-section", "--remove-section", "-e", "--edit", "set", "unset", "edit") for a in rest)
        pos = [a for a in positional(rest, ("-f", "--file", "--type", "--default")) if a not in ("set", "unset", "get", "list", "edit")]
        if any(a in ("--global", "--system") for a in rest) and (write or len(pos) > 1):
            raise Deny("不能改全局的 git 设置，别的项目也在用。去掉 --global，只改这个仓库。")
        if len(pos) > 1 and pos[0].lower() == "core.hookspath" and pos[1] != ".githooks":
            raise Deny("提交检查固定放在 .githooks，不能换。")
        if write and pos and pos[0].lower() == "core.hookspath" and len(pos) < 2:
            raise Deny("提交检查固定放在 .githooks，不能拿掉。")
        if len(pos) > 1 and pos[0].lower().endswith(".email") and not NOREPLY.search(pos[1]):
            raise Deny("提交只用 GitHub 的 noreply 邮箱。")
    if sub == "push":
        if any(a in ("--force", "-f", "--mirror", "--delete", "-d", "--all", "--tags", "--follow-tags", "--prune") or a.startswith("--force") for a in rest) or \
                any(re.fullmatch(r"-[a-zA-Z]*[fd][a-zA-Z]*", a) for a in options(rest)):
            raise Deny("不能强推、删远端分支、一次推全部分支或标签。开新分支，走 PR。")
        pos = positional(rest, ("-o", "--push-option", "--repo", "--receive-pack"))
        if pos and pos[0] == "upstream":
            raise Deny("upstream 是 GrapheneOS 的仓库，只能读。")
        for r in pos[1:]:
            if r.startswith(("+", ":")):
                raise Deny("不能强推或删远端分支。开新分支，走 PR。")
            if re.fullmatch(r"(refs/tags/)?\d+", r):
                raise Deny("纯数字的标签是上游的，不要推。自己的标签用 ocam- 开头。")
    if sub in ("checkout", "restore", "rm", "mv") and any(protected(a, cwd) for a in rest if not a.startswith("-")):
        raise Deny(GUARD_MSG)
    if sub == "clean" and any(re.fullmatch(r"-[a-zA-Z]*[xX][a-zA-Z]*", a) for a in rest):
        raise Deny("git clean -x 会删掉待办清单、手机样片和本地设置，它们不在 Git 里。")
    if sub == "worktree" and rest[:1] == ["add"]:
        need_inside(positional(rest[1:], ("-b", "-B", "--reason"))[:1], cwd, "新建")
    if sub in ("filter-branch", "filter-repo"):
        raise Deny("不能改写历史，跟着上游更新要靠它。")


def options(args):                                      # 短选项，跳过提交说明那类带内容的
    out, skip = [], False
    for a in args:
        if skip:
            skip = False
            continue
        if a in ("-m", "-F", "-C", "-c", "-t", "--message", "--file", "-o", "-S"):
            skip = True
            continue
        if a == "--":
            break
        if re.fullmatch(r"-[a-zA-Z]+", a):
            skip = a[-1] in "mFCct" and len(a) > 1
            out.append(a)
    return out


def gh(args):
    a, b = (args + ["", ""])[:2]
    if a == "auth" and b not in ("status", ""):
        raise Deny("登录信息由作者自己管。")
    if a in ("secret", "variable") and b not in ("list", ""):
        raise Deny("凭证只由作者自己放：在他自己的终端里运行 tools/release_key.py。")
    if (a == "repo" and b in ("delete", "edit", "rename", "archive", "unarchive", "transfer", "create", "set-default", "deploy-key")) or \
            (a == "release" and b in ("delete", "delete-asset")) or a in ("ssh-key", "gpg-key"):
        raise Deny("这会改到仓库本身或已经发布的版本，请作者自己来。")
    if a in ("extension", "alias") and b not in ("list", "") or (a == "config" and b in ("set", "clear-cache")):
        raise Deny(GLOBAL_MSG)
    if a == "pr" and b == "merge":
        if "--admin" in args or "--squash" in args or "-s" in args or "--rebase" in args or "-r" in args or not ("--merge" in args or "-m" in args):
            raise Deny("合并只用 --merge：不能跳过检查，也不能压缩提交，跟着上游更新要靠完整的历史。")
    if a == "api":
        change = any(x in ("-f", "-F", "--field", "--raw-field", "--input") or x.startswith(("--field=", "--raw-field=", "--input=", "-f", "-F")) for x in args)
        for i, x in enumerate(args):
            v = args[i + 1] if x in ("-X", "--method") and i + 1 < len(args) else x[2:] if re.match(r"-X\w", x) else x.split("=", 1)[1] if x.startswith("--method=") else None
            if v is not None:
                change = v.upper() != "GET"
        if change:
            raise Ask("要改 GitHub 上这个仓库的设置，可以吗？")


# Gradle 里会往设备上装东西、在设备上跑测试的任务。名字不分大小写，Gradle 自己也不分。
GRADLE_BAD = re.compile(r"(install|uninstall|connected|allDevices|deviceCheck|deviceAndroidTest|cleanManagedDevices)|create\w*CoverageReport$", re.I)
GRADLE_BUILD = re.compile(r"(assemble|compile|package|process|merge|lint|bundle|generate|check|dex|map|write|sign|pre|kapt|ksp|java)", re.I)
GRADLE_SHORT = (["install"], ["uninstall"], ["connected"], ["all", "devices"], ["device", "check"], ["device", "android", "test"], ["clean", "managed", "devices"])
GRADLE_TAKES = ("-p", "-P", "-D", "-x", "-I", "-c", "-b", "-g", "--project-dir", "--console", "--max-workers", "--write-verification-metadata", "-M", "-F", "--tests", "--warning-mode", "--priority",
                "--exclude-task", "--init-script", "--settings-file", "--build-file", "--gradle-user-home", "--project-cache-dir", "--include-build", "--system-prop", "--project-prop", "--configuration-cache-problems")


def gradle_task(t):                                     # 这个任务名碰不碰设备。Gradle 认缩写：cAT 就是 connectedAndroidTest，install-ocam-debug 就是 installOcamDebug
    if GRADLE_BAD.match(t) or (t.lower().endswith("androidtest") and not GRADLE_BUILD.match(t)):
        return "这个 Gradle 任务会装到连着的所有设备上，包括手机。先 assemble，再用 tools/emu.py。"
    w = [x.lower() for part in t.split("-") for x in re.findall(r"[A-Za-z][a-z0-9]*|[0-9]+", part)]
    short = any(all(f.startswith(x) for f, x in zip(full, w)) for full in GRADLE_SHORT if w and (len(full) == 1 or len(w) > 1))
    short = short or (len(w) > 2 and "android".startswith(w[-2]) and "test".startswith(w[-1]) and not t.endswith("AndroidTest"))
    short = short or (len(w) > 2 and "create".startswith(w[0]) and "coverage".startswith(w[-2]) and "report".startswith(w[-1]))
    return "这个缩写可能是装到设备上的 Gradle 任务。任务名写全，比如 assembleOcamDebug；装和测用 tools/emu.py。" if short else None


def rule(cmd, cwd, mode):
    p, args, env, via = unwrap(cmd.words)
    line = " ".join(cmd.words)
    for k, v in env.items():
        if k in OURS and v != OURS[k]:
            raise Deny("%s 固定是 %s：它让我们的模拟器和别的项目分开，也不去占手机。" % (k, OURS[k]))
        if base(v) in ("adb", "fastboot", "emulator"):
            raise Deny(PHONE_MSG)
    if p == "unset" and any(a in OURS for a in args):
        raise Deny("这几个变量让我们的模拟器和别的项目分开，不能去掉。")
    if any("phone-ok" in w for w in cmd.words + cmd.outs):
        raise Deny("手机的许可只能由作者给：运行 tools/phone.py allow，让他点同意。")
    if any(KEY_DIR in w for w in cmd.words + cmd.outs):
        raise Deny("那是发布密钥的文件夹，CC 不能看，也不能动。")

    # 手机和模拟器
    if p in ("adb", "fastboot", "scrcpy", "hdc", "monkeyrunner", "emulator", "emulator64", "avdmanager") or p.startswith("qemu-system") or re.fullmatch(r"\$\{?\w*(ADB|EMULATOR)\w*\}?", p):
        raise Deny(PHONE_MSG)
    if p == "phone.py" and args[:1] == ["allow"]:
        if mode in ("bypassPermissions", "dontAsk"):
            raise Deny("现在的模式不会弹出确认。请他自己在终端里运行：python3 tools/phone.py allow")
        raise Ask("让 CC 用你的手机，可以吗？只会安装和测试这个 App 的试用版，到时间自动收回。")
    if p == "github_setup.py" and args[:1] != ["check"]:
        raise Ask("要设置你的 GitHub 仓库：main 只能走 PR、测试通过才能合并、发布后不能更换。可以吗？")
    if p in ("gradlew", "gradle", "gradlew.bat", "gw") or (p == "java" and any("gradle-wrapper" in a or "GradleWrapperMain" in a for a in args)):
        if "--stop" in args:
            raise Deny("--stop 会把别的项目的编译进程也关掉。不用管它，闲着会自己退出。")
        for a in positional(args, GRADLE_TAKES):
            why = gradle_task(a.split(":")[-1])
            if why:
                raise Deny(why)

    # 这台电脑
    if p in ("sudo", "doas", "su"):
        raise Deny("不能用管理员权限。" + GLOBAL_MSG)
    if p in ("killall", "pkill", "skill"):
        raise Deny("按名字关进程会关掉别的项目的。只关自己启动的：记下进程号再 kill。")
    if p == "kill" and ("xargs" in via or any("$(" in a or "`" in a or a in ("-1", "0") for a in args if not re.fullmatch(r"-\d|-[A-Z]+", a) or a == "-1")):
        raise Deny("只能 kill 自己启动的进程，写明进程号。")
    if p in ("launchctl", "systemctl", "defaults", "pmset", "systemsetup", "networksetup", "scutil", "chsh", "xcode-select", "softwareupdate", "dscl", "tmutil", "csrutil", "spctl", "nvram", "diskutil"):
        if not (p == "defaults" and args[:1] == ["read"]) and not (p == "xcode-select" and args[:1] == ["-p"]) and not (p == "pmset" and args[:1] == ["-g"]):
            raise Deny(GLOBAL_MSG)
    if p == "crontab" and "-l" not in args:
        raise Deny(GLOBAL_MSG)
    if p == "brew" and args[:1] and not args[0].startswith("-") and args[0] not in ("list", "info", "search", "config", "doctor", "deps", "leaves", "outdated", "cat", "home", "desc", "shellenv"):
        raise Deny(GLOBAL_MSG)
    if p in ("npm", "pnpm", "yarn", "bun") and ("-g" in args or "--global" in args or args[:1] in (["link"], ["global"])):
        raise Deny(GLOBAL_MSG)
    venv = any(re.search(r"(^|/)(\.venv|venv|\.local)/", v) for v in via)
    if (re.fullmatch(r"pip[\d.]*", p) or (re.fullmatch(r"python[\d.]*", p) and args[:2] == ["-m", "pip"])) and any(a in ("install", "uninstall") for a in args) and not venv and "uv" not in via:
        raise Deny("别装进系统的 Python。用 uv run --with 包名，或者 uv venv。")
    if p == "uv" and (args[:1] in (["self"], ["cache"]) or args[:2] in (["tool", "install"], ["tool", "upgrade"], ["tool", "uninstall"], ["python", "uninstall"])) and args[:2] != ["cache", "dir"]:
        raise Deny(GLOBAL_MSG)
    if (p in ("cargo", "go") and args[:1] == ["install"]) or (p in ("gem", "pipx") and args[:1] in (["install"], ["uninstall"], ["update"], ["upgrade"])):
        raise Deny(GLOBAL_MSG)
    if (p == "sdkmanager" and not any(a in ("--list", "--list_installed", "--version", "--help") for a in args)) or \
            (p == "android" and "sdk" in args and any(a in ("install", "update", "remove", "uninstall") for a in args)):
        raise Deny("安卓工具装在本项目的 .local/ 里，装和升级只通过 python3 tools/setup_local.py，版本写在 tools/toolchain.json。")
    if p in ("docker", "podman", "colima", "orb") and any(a in ("prune", "stop", "rm", "rmi", "kill", "down", "restart", "delete") for a in positional(args)[:2]):
        raise Deny("容器可能是别的项目的。")
    if p == "claude" and args[:1] in (["plugin"], ["mcp"], ["config"], ["update"], ["install"]) and not any(s in " ".join(args) for s in ("scope project", "scope local", "scope=project", "scope=local", "-s project", "-s local")) and args[1:2] != ["list"]:
        raise Deny("只能装给这个项目：加上 --scope project。")
    if p == "android" and args[:2] == ["skills", "add"] and not any(a.startswith("--project") for a in args):
        raise Deny("加上 --project=.，否则会装给所有项目。")
    if re.search(r"/\.gradle/(gradle\.properties|init\.d)|/\.android/", line) and p in ("rm", "mv", "cp", "tee", "sed", "touch"):
        raise Deny(GLOBAL_MSG)

    # 只写仓库里面
    outs = [o for o in cmd.outs if o not in ("/dev/null", "/dev/stderr", "/dev/stdout", "/dev/tty")]
    need_inside(outs, cwd, "写")
    if p in ("rm", "rmdir", "unlink", "trash"):
        if any(os.path.realpath(os.path.join(cwd, os.path.expanduser(a))) == ROOT for a in positional(args)):
            raise Deny("不能删掉整个仓库。")
        need_inside(positional(args), cwd, "删除")
    elif p == "mv":
        pos = positional(args, ("-t", "-S"))
        need_inside(pos[:-1], cwd, "移动")
        need_inside(pos[-1:], cwd, "移动", tree=False)                         # 挪进一个文件夹是可以的
        need_inside([os.path.join(pos[-1], base(s)) for s in pos[:-1]], cwd, "写")     # 目标是文件夹时，看落进去以后叫什么
    elif p in ("chmod", "chown", "chgrp", "chflags"):
        pos = positional(args, ("-m", "-r", "-d", "-s"))
        mode = p != "chmod" or (pos and re.fullmatch(r"[0-7]{3,4}|[ugoa]*[-+=][rwxXstugo]*(,[ugoa]*[-+=][rwxXstugo]*)*", pos[0]))
        need_inside(pos[1:] if mode else pos, cwd, "写", tree=True)             # chmod -w 文件：-w 被当成选项，第一个就是文件
    elif p in ("mkdir", "touch", "tee", "truncate", "shred"):
        need_inside(positional(args, ("-m", "-r", "-d", "-s")), cwd, "写")
    elif p in ("cp", "rsync", "ln", "install", "ditto"):
        pos = positional(args, ("-t", "-m", "-S", "-e", "--exclude", "--include"))
        need_inside(pos[-1:], cwd, "写")
        need_inside([os.path.join(pos[-1], base(s)) for s in pos[:-1]], cwd, "写")     # 目标是文件夹时，看落进去以后叫什么
    elif p in ("sed", "gsed", "perl") and any(re.match(r"-[a-zA-Z]*i", a) for a in args):
        need_inside(positional(args, ("-e", "-f"))[0 if ("-e" in args or "-f" in args) else 1:], cwd, "写")
    elif p == "find" and "-delete" in args:
        need_inside(positional(args)[:1], cwd, "删除")
    elif p == "dd":
        need_inside([a[3:] for a in args if a.startswith("of=")], cwd, "写")
    for i, a in enumerate(args[:-1]):
        if (p in ("curl",) and a in ("-o", "--output")) or (p == "wget" and a in ("-O", "-P")) or (p == "unzip" and a == "-d") or (p in ("tar", "gtar", "bsdtar") and a in ("-C", "--directory") and any(re.match(r"-?[a-zA-Z]*x", b) for b in args[:1])):
            need_inside([args[i + 1]], cwd, "写")

    if p == "git":
        git(args, env, cwd)
    if p == "gh":
        gh(args)
    return p, args, via


BAD_CODE = re.compile(r"\badb\b(?!\w)|\bfastboot\b|kill-server|\bkillall\b|\bpkill\b|--no-verify|phone-ok|" + KEY_DIR + r"|\bgit\b.{0,40}\bpush\b.{0,40}(--force|-f\b)|os\.kill\(|\bsudo\b")
WRITERS = ("rm", "mv", "cp", "sed", "gsed", "perl", "chmod", "chown", "chflags", "truncate", "shred", "unlink", "tee", "sh", "bash", "zsh")     # find -exec 后面跟着它们时会改文件
GUARD_FILES = re.compile(r"\.claude/(settings(\.local)?\.json|hooks)|\.githooks|tools/(gate|phone|ocam_env)\.py", re.I)       # 一行代码里提到护栏的文件


def check(text, cwd, mode, depth=0):
    if depth > 6:
        raise Deny("命令套得太深，看不清楚。拆开写。")
    try:
        cmds = split(text)
    except (ValueError, RecursionError):                # 拆不开的，宁可多拦
        if BAD_CODE.search(text) or re.search(r"\brm\s+-|gradlew.*(install|connected)", text):
            raise Deny("这条命令看不清楚，里面又有碰红线的词。拆成几条简单的命令。")
        return
    asks, prev = None, ("", [], None)
    for c in cmds:
        try:
            p, args, via = rule(c, cwd, mode)
        except Ask as e:                                # 先看完，后面还有要拦的就直接拦
            asks = e
            continue
        if p in ("cd", "pushd") and args[:1]:
            d = os.path.expanduser(args[0].replace("$HOME", HOME))
            cwd = os.path.join(cwd, d) if not d.startswith("$") else cwd
        nested = None
        if p in SHELLS or p in ("source", "."):
            k = next((i for i, a in enumerate(args) if re.fullmatch(r"-[a-zA-Z]*c[a-zA-Z]*", a)), None) if p in SHELLS else None
            nested = args[k + 1] if k is not None and k + 1 < len(args) else c.stdin
            script = positional(args, ("-o", "--rcfile", "--init-file")) if k is None else []
            if script:                                                      # sh 脚本 参数：当成直接运行这个脚本来查，比如 sh ./gradlew 任务
                check(" ".join("'" + x.replace("'", "'\\''") + "'" for x in script), cwd, mode, depth + 1)
            elif k is None and nested is None:                              # 从管道里读命令
                if prev[0] in ("curl", "wget"):
                    raise Deny("不能把网上下载的脚本直接拿来跑。先下载到 .local/，看过再跑。")
                nested = prev[2] or (" ".join(prev[1]) if prev[0] in ("echo", "printf") else None)
        elif p == "eval":
            nested = " ".join(args)
        elif p == "find":
            for i, a in enumerate(args):
                if a in ("-exec", "-execdir", "-ok"):
                    nested = " ".join("'" + x.replace("'", "'\\''") + "'" for x in args[i + 1:] if x not in (";", "+"))
                    if base(args[i + 1] if i + 1 < len(args) else "") in WRITERS:       # find 文件夹 -exec rm {}：看它从哪个文件夹找起
                        need_inside(args[:next((j for j, x in enumerate(args) if x.startswith(("-", "(", "!"))), 0)], cwd, "删除")
        elif p in CODE or re.fullmatch(r"python[\d.]*", p) or p in ("tmux", "screen", "script", "parallel"):
            code = " ".join(args) + "\n" + (c.stdin or "")
            if BAD_CODE.search(code):
                raise Deny("代码里有碰红线的操作。" + PHONE_MSG)
            if GUARD_FILES.search(code):
                raise Deny(GUARD_MSG + "只是看的话用 Read 工具。")
        if nested:
            check(nested, cwd, mode, depth + 1)
        prev = (p, args, c.stdin)
    if asks:
        raise asks


def check_file(path, cwd):
    if not inside(path, cwd):
        raise Deny("不能改仓库外面的文件：%s" % path)
    if KEY_DIR in path or path.endswith("phone-ok"):
        raise Deny("这个文件 CC 不能动。")
    rel = os.path.relpath(os.path.realpath(os.path.join(cwd, path)), ROOT)
    if PROTECTED.match(rel):
        raise Ask("%s 是红线的护栏。要改它，可以吗？" % rel)


def decide(data):
    tool, inp = data.get("tool_name", ""), data.get("tool_input") or {}
    cwd, mode = os.path.realpath(data.get("cwd") or ROOT), data.get("permission_mode", "")
    try:
        if tool == "Bash":
            check(inp.get("command") or "", cwd, mode)
        elif tool in ("Edit", "Write", "MultiEdit", "NotebookEdit"):
            check_file(inp.get("file_path") or inp.get("notebook_path") or "", cwd)
    except Deny as e:
        return "deny", str(e)
    except Ask as e:
        return "ask", str(e)
    except Exception as e:                              # 护栏自己出错时也要拦下，不能放过去
        return "deny", "护栏出错了，先修好 .claude/hooks/guard.py：%s" % type(e).__name__
    return None, ""


if __name__ == "__main__":
    try:
        what, why = decide(json.load(sys.stdin))
    except Exception as e:
        what, why = "deny", "护栏读不懂输入：%s" % type(e).__name__
    if what:
        print(json.dumps({"hookSpecificOutput": {"hookEventName": "PreToolUse", "permissionDecision": what,
                                                 "permissionDecisionReason": ("红线：" if what == "deny" else "") + why}}, ensure_ascii=False))
