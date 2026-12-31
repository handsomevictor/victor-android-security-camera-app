# /// script
# requires-python = "==3.13.*"
# ///
"""upstream.py：跟着 GrapheneOS 相机更新。只用标准库，Python 3.13。

  python tools/upstream.py check           只看不改：有没有新版本，改了什么，有没有和机型有关的改动
  python tools/upstream.py merge [版本]     在新分支上换成新版本，不写就是最新的
  python tools/upstream.py hooks [--save]  检查接口；加 --save 把现在的接口记进 tools/hooks.json

约定：我们的东西全部放在 app/src/ocam/。上游的文件里只能插单行的接口，行尾写 “// OCAM 编号”。
合并时先把接口行拿掉，让上游的文件变回原样，合并完再插回去，所以不会有合并冲突。
"""
import json, re, subprocess, sys
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(subprocess.run(["git", "rev-parse", "--show-toplevel"], capture_output=True, text=True, check=True).stdout.strip())
SIGNERS, HOOKS = ROOT / "tools/allowed_signers", ROOT / "tools/hooks.json"
MAIN, OURS, GRADLE, SUMS = "app/src/main", "app/src/ocam", "app/build.gradle.kts", "gradle/verification-metadata.xml"
TAIL = "// OCAM 以下全部是我们的"                              # app/build.gradle.kts 里，从这一行到末尾是我们的
MARK = re.compile(r"// OCAM (\d+)\s*$")
FUN = re.compile(r"^\s*(?:@[\w.()\"]+\s+)*(?:(?:override|private|internal|protected|public|open|suspend|inline|final|abstract|operator|static)\s+)*fun\s+(?:<[^>]+>\s*)?(?:[\w.<>?]+\.)?(\w+)\s*\(")
# 和机型有关的改动：通用的判断写在这里。作者那台手机的牌子和型号不公开，放在只留本地的 .local/phone-words.txt，
# 一行一个正则，# 开头的是注释；没有这个文件就只认通用的。文件丢了，照 CLAUDE.local.md 里写的重建。
def phone_words():
    f = ROOT / ".local/phone-words.txt"
    return [w.strip() for w in f.read_text(encoding="utf-8").splitlines() if w.strip() and not w.startswith("#")] if f.exists() else []
PHONE = re.compile("|".join(phone_words() + [r"Build\.(MODEL|DEVICE|MANUFACTURER|BRAND|PRODUCT|HARDWARE|SOC_)"]), re.I)
GROUPS = [("相机处理", r"capturer/|analyzer/|CamConfig|ExifHelper|/ktx/|/util/"), ("界面", r"/ui/|/res/|SliderAdapter|Transformer"),
          ("依赖库", r"gradle/libs|verification-metadata|build\.gradle"), ("测试和其他", r".")]


def git(*a, ok=True):
    r = subprocess.run(["git", "-C", str(ROOT), *a], capture_output=True, text=True)
    if ok and r.returncode: sys.exit(f"git {' '.join(a[:2])} 失败：{r.stderr.strip()[:400]}")
    return r.stdout if ok else r


def show(tag, f): return git("show", f"{tag}:{f}")
def text(f): return (ROOT / f).read_text(encoding="utf-8")
def put(f, s): (ROOT / f).write_text(s, encoding="utf-8")
def base(): return git("describe", "--tags", "--abbrev=0", "--match", "[0-9]*", "HEAD").strip()


def releases():
    git("fetch", "--quiet", "--tags", "upstream")
    return sorted((t for t in git("tag").split() if t.isdigit()), key=int)


def signed(tag):                                                # 上游的提交没有签名，只有版本标签有，所以只跟标签
    r = git("-c", "gpg.format=ssh", "-c", f"gpg.ssh.allowedSignersFile={SIGNERS}", "verify-tag", tag, ok=False)
    return r.returncode == 0


# ---------- 接口：上游文件里带 “// OCAM 编号” 的行 ----------
def functions(lines):                                           # [(名字, 声明, 声明最后一行, 函数最后一行)]；写成“= …”的单行函数没有花括号，后两个相同
    out = []
    for i, x in enumerate(lines):
        if not (m := FUN.match(x)): continue
        j, sig = i, x.strip()
        while True:
            depth, close = 0, None
            for k, c in enumerate(sig):
                depth += (c == "(") - (c == ")")
                if c == ")" and depth == 0: close = k; break
            body = re.search(r"[{=]", sig[close:]) if close else None
            if body or j - i > 25 or j + 1 >= len(lines): break
            j += 1; sig += " " + lines[j].strip()
        if not body or body[0] == "=" or sig.rstrip().endswith("}"): out.append((m[1], sig if body else x.strip(), j, j)); continue
        pad = re.match(r"\s*", x)[0]; end = next((k for k in range(j + 1, len(lines)) if lines[k].rstrip() == pad + "}"), len(lines) - 1)
        out.append((m[1], sig[:close + body.start() + 1], j, end))
    return out


def can_hook(f): return f == "settings.gradle.kts" or (f.startswith(MAIN + "/") and f.endswith(".kt"))        # 接口只能插在这些文件里
def hook_files(): return [p for p in [ROOT / "settings.gradle.kts", *sorted((ROOT / MAIN).rglob("*.kt"))] if "// OCAM " in p.read_text(encoding="utf-8")]


def moved(tag):                                                 # 新版本里，接口所在的函数还在不在、声明变没变
    out = []
    for h in hooks():
        r = git("show", f"{tag}:{h['file']}", ok=False)
        sigs = [f[1] for f in functions(r.stdout.split("\n")) if f[0] == h["fun"]] if r.returncode == 0 else []
        if r.returncode: out.append(f"接口 {h['id']}：{h['file'].split('/')[-1]} 没有了")
        elif h["fun"] and not sigs: out.append(f"接口 {h['id']}：函数 {h['fun']} 没有了")
        elif h["fun"] and h["sig"] not in sigs: out.append(f"接口 {h['id']}：函数的声明变了，合并后检查写法：{sigs[0][:120]}")
    return out


def hooks():
    out = []
    for p in hook_files():
        lines = p.read_text(encoding="utf-8").split("\n"); funs = functions(lines); clean = lambda r: next((lines[k].strip() for k in r if lines[k].strip() and not MARK.search(lines[k])), "")
        for i, x in enumerate(lines):
            if not (m := MARK.search(x)): continue
            f = next((f for f in reversed(funs) if f[2] < i <= f[3]), ("", "", -1, len(lines)))
            before = clean(range(i - 1, f[2], -1)) or "{"        # 前面没有别的行，说明它是函数的第一行
            out.append({"id": int(m[1]), "file": str(p.relative_to(ROOT)), "fun": f[0], "sig": f[1], "after": before, "before": clean(range(i + 1, f[3])), "code": x.strip()})
    return sorted(out, key=lambda h: h["id"])


def insert(h):                                                  # 按函数和旁边那一行找回原来的位置
    p = ROOT / h["file"]
    if not p.exists() and not (p := next((ROOT / MAIN).rglob(p.name), None)): return "文件没有了"
    lines = p.read_text(encoding="utf-8").split("\n"); funs = [f for f in functions(lines) if f[0] == h["fun"]] if h["fun"] else [("", "", -1, len(lines) - 1)]
    if not funs: return f"函数 {h['fun']} 没有了"
    for _, sig, top, end in sorted(funs, key=lambda f: f[1] != h["sig"]):
        note = "" if sig == h["sig"] else f"函数的声明变了，检查写法：{sig[:120]}"
        find = lambda s: next((k for k in range(top + 1, end + 1) if s and lines[k].strip() == s), None)
        if top == end: continue
        if h["after"] == "{": at, ref = top + 1, None
        elif (k := find(h["after"])) is not None: at, ref = k + 1, k
        elif (k := find(h["before"])) is not None: at, ref = k, k
        else: continue
        pad = re.match(r"\s*", lines[ref])[0] if ref is not None else re.match(r"\s*", lines[top])[0] + "    "
        lines.insert(at, pad + h["code"]); p.write_text("\n".join(lines), encoding="utf-8"); return note
    return f"{h['fun']} 改写过，找不到原来的位置，要手动放"


# ---------- 上游的文件只能多出接口行 ----------
def sums(xml):                                                  # 库的校验值：{(组, 名字, 版本, 文件): 原文}
    return {(*c.groups()[:3], a[1]): a[0] for c in re.finditer(r'[ \t]*<component group="([^"]*)" name="([^"]*)" version="([^"]*)">\n(.*?)[ \t]*</component>\n', xml, re.S)
            for a in re.finditer(r'[ \t]*<artifact name="([^"]*)">.*?</artifact>\n', c[4], re.S)}


def add_sums(xml, extra):
    for (g, n, v, _), block in extra.items():
        head = f'<component group="{g}" name="{n}" version="{v}">\n'
        if head in xml: i = xml.index("      </component>\n", xml.index(head)); xml = xml[:i] + block + xml[i:]
        else: xml = xml.replace("   </components>", f"      {head}{block}      </component>\n   </components>")
    return xml


def as_upstream(f, s, tag):                                     # 把我们加的部分拿掉以后的样子
    if f == GRADLE: return s.split(TAIL)[0].rstrip("\n") + "\n"
    if f == SUMS: old = sums(show(tag, f)); return show(tag, f) if old.items() <= sums(s).items() and s.split("<components>")[0] == show(tag, f).split("<components>")[0] else s
    if not can_hook(f): return s                                # 别的文件不能有接口，行尾写了 “// OCAM 编号” 也算改动
    return "\n".join(x for x in s.split("\n") if not MARK.search(x))


def bots(tag): return git("ls-tree", "-r", "--name-only", tag, ".github").split()   # 上游的自动任务：每次推送都编译，还会天天开更新依赖的 PR，我们不要


def touched(tag):
    bad = [f"{f}（上游的自动任务，要删掉）" for f in bots(tag) if (ROOT / f).exists()]
    for line in git("diff", "--name-status", "--no-renames", tag).splitlines():
        kind, f = line.split("\t")
        if f.startswith((".github/", OURS, "app/src/androidTestOcam", "app/src/testOcam")): continue
        if kind == "A": bad += [f"{f}（多了）"] if f.startswith(("app/", "gradle/")) else []
        elif kind == "D": bad.append(f"{f}（删了）")
        elif as_upstream(f, text(f), tag).rstrip("\n") != show(tag, f).rstrip("\n"): bad.append(f)
    return bad


# ---------- 我们重画的布局：上游新加的控件，我们的也要有，否则编译不过 ----------
def ids(xml): return {v.split("/")[-1] for e in ET.fromstring(xml).iter() for k, v in e.attrib.items() if k.endswith("}id")}


def layouts(tag):
    miss = {}
    for p in sorted((ROOT / OURS / "res").glob("layout*/*.xml")):
        r = git("show", f"{tag}:{MAIN}/res/layout/{p.name}", ok=False)
        if r.returncode == 0 and (d := ids(r.stdout) - ids(p.read_text(encoding="utf-8"))): miss[p.name] = sorted(d)
    return miss


# ---------- 命令 ----------
def check():
    tags, cur = releases(), base(); new = [t for t in tags if int(t) > int(cur)]
    print(f"我们现在基于版本 {cur}，上游最新的正式版本是 {tags[-1]}")
    ahead = git("rev-list", "--count", f"{tags[-1]}..upstream/HEAD", ok=False).stdout.strip()
    if ahead not in ("", "0"): print(f"上游另有 {ahead} 个提交还没发布，等它发布再跟")
    if not new: return
    tag = new[-1]; print(f"版本 {tag} 的签名：" + ("是 GrapheneOS 签的" if signed(tag) else "验不过，不要合并"))
    files = {}
    for block in git("log", "--no-merges", "--format=%x00%h %cs %s", "--name-only", f"{cur}..{tag}").split("\0")[1:]:
        head, *names = [x for x in block.splitlines() if x]; files[head] = names
    left = dict(files)
    for name, pat in GROUPS:
        got = [h for h, n in left.items() if pat == "." or any(re.search(pat, f) and "Test/" not in f for f in n)]
        for h in got: left.pop(h)
        print(f"\n{name}：{len(got)} 个提交"); [print("  " + h[:150]) for h in got]
    lib = lambda t: dict(re.findall(r'^(\S+)\s*=\s*"([^"]+)"', show(t, "gradle/libs.versions.toml"), re.M)); a, b = lib(cur), lib(tag)
    print("\n库的版本：" + ("、".join(f"{k} {a.get(k, '无')} → {v}" for k, v in b.items() if a.get(k) != v) or "没变"))
    hits, at = ["提交说明：" + h for h in files if PHONE.search(h)], ""
    for x in git("diff", "-U0", cur, tag, "--", MAIN).splitlines():
        if x.startswith("+++ "): at = x.split("/")[-1]
        elif x.startswith("+") and PHONE.search(x): hits.append(f"{at}: {x[1:].strip()[:140]}")
    print("\n和机型有关的改动：" + ("没有" if not hits else "")); [print("  " + h) for h in hits]
    if m := layouts(tag): print("\n我们的布局要补的控件：" + "；".join(f"{f}：{'、'.join(v)}" for f, v in m.items()))
    if m := moved(tag): print("\n接口要留意的：\n  " + "\n  ".join(m))


def merge(tag=None):
    if git("status", "--porcelain", "--untracked-files=no").strip(): sys.exit("有没提交的改动，先提交")
    tags, cur = releases(), base(); tag = tag or tags[-1]
    if tag not in tags or not signed(tag): sys.exit(f"版本 {tag} 的签名验不过，不合并")
    if int(tag) <= int(cur): return print("已经是这个版本或更新")
    if bad := touched(cur): sys.exit("这些上游文件被直接改过，先把改动挪到 app/src/ocam/ 或改成接口：\n  " + "\n  ".join(bad))
    mine, tail = hooks(), text(GRADLE).partition(TAIL); old = sums(show(cur, SUMS)); extra = {k: v for k, v in sums(text(SUMS)).items() if k not in old}
    git("switch", "--quiet", "-c", f"upstream-{tag}")
    for f in {h["file"] for h in mine} | {GRADLE, SUMS}: put(f, show(cur, f))                    # 变回上游原样
    git("checkout", cur, "--", ".github") if bots(cur) else None                                 # 上游的自动任务也先放回来，免得合并时冲突
    if git("status", "--porcelain", "--untracked-files=no").strip(): git("commit", "--quiet", "-am", f"合并 {tag} 前，先变回上游的原样")
    git("merge", "--quiet", "--no-edit", tag)
    git("rm", "--quiet", "--ignore-unmatch", "--", *bots(tag)) if bots(tag) else None
    put(GRADLE, text(GRADLE).rstrip("\n") + "\n\n" + tail[1] + tail[2]) if tail[1] else None
    have = sums(text(SUMS)); put(SUMS, add_sums(text(SUMS), {k: v for k, v in extra.items() if k not in have})) if extra else None
    notes = [f"接口 {h['id']}：{note}" for h in mine if (note := insert(h))]
    print(f"分支 upstream-{tag}：已经换成版本 {tag}，插回 {len(hooks())} 个接口，共 {len(mine)} 个"); [print("  " + n) for n in notes]
    git("commit", "--quiet", "-am", f"合并 {tag} 后，把接口插回去") if git("status", "--porcelain", "--untracked-files=no").strip() else None
    if m := layouts(tag): print("我们的布局要补的控件：" + "；".join(f"{f}：{'、'.join(v)}" for f, v in m.items()))
    if len(hooks()) < len(mine): sys.exit(1)
    print("下一步：编译，跑全套测试，通过后开 PR 合回 main，只用 merge，不要 squash")


def report():
    now, want = {h["id"]: h for h in hooks()}, {h["id"]: h for h in json.loads(text(HOOKS))} if HOOKS.exists() else {}
    bad = [f"接口 {i} 不见了，原来在 {h['file'].split('/')[-1]} 的 {h['fun']}" for i, h in want.items() if i not in now]
    bad += [f"接口 {i} 和登记的不一样，确认后运行 hooks --save" for i, h in now.items() if want.get(i) != h]
    bad += [f"{f} 不只是加了接口行" for f in touched(base())] + [f"{f} 缺控件：{'、'.join(v)}" for f, v in layouts(base()).items()]
    print(f"接口 {len(now)} 个。" + ("上游的文件除了接口行，一行没动；布局的控件齐全" if not bad else "")); [print("  " + b) for b in bad]
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    cmd, *rest = sys.argv[1:] or ["check"]
    if cmd == "check": check()
    elif cmd == "merge": merge(*rest)
    elif cmd == "hooks" and "--save" in rest: put(HOOKS, json.dumps(hooks(), ensure_ascii=False, indent=1) + "\n"); print(f"记下 {len(hooks())} 个接口")
    elif cmd == "hooks": report()
    else: sys.exit(__doc__)
