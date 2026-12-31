# /// script
# requires-python = "==3.13.*"
# ///
"""跟着上游更新的测试（PLAN.md 的 F23-2）：在临时仓库里造假的“上游新版本”，看 upstream.py 认不认得出来。

  uv run tools/test_upstream.py

临时仓库里造三个版本：
  下一版    改了接口所在函数的声明，加了一个按钮，加了一段 Build.MODEL 判断，用“上游的钥匙”签名
  再下一版  用别人的钥匙签名
  再下下版  没有签名
check 必须把下一版的三处改动都指出来；merge 必须合并成功、把接口插回去；后两版必须拒绝合并。
另外把上游的文件和我们的布局各弄坏一处，hooks 每次都必须变红（F23-1 的反面）。

不碰真的仓库，不联网。签名用的两把钥匙是假的，只用于测试：现造在临时文件夹里，用完连文件夹一起删掉，哪里都不留。
"""
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "tools/upstream.py"
SAVER = "app/src/main/java/app/grapheneos/camera/capturer/ImageSaver.kt"
LAYOUT, OUR_LAYOUT = "app/src/main/res/layout/activity_main.xml", "app/src/ocam/res/layout/activity_main.xml"
APP = "app/src/main/java/app/grapheneos/camera/App.kt"
OLD_FUN, NEW_FUN = "    fun obtainOutputUri(): Uri? {\n", '    fun obtainOutputUri(reason: String = ""): Uri? {\n'
HOOK = "        Hooks.photoUri(this)?.let { return it } // OCAM 1\n"


def sh(*a, cwd, ok=True):                               # 不带这台电脑的 git 设置，结果在哪里跑都一样
    env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
    r = subprocess.run([str(x) for x in a], cwd=cwd, capture_output=True, text=True, env={**env, "GIT_CONFIG_GLOBAL": "/dev/null", "GIT_CONFIG_NOSYSTEM": "1"})
    assert not ok or r.returncode == 0, "%s 失败：%s" % (" ".join(str(x) for x in a[:4]), (r.stderr or r.stdout).strip()[-500:])
    return r


def git(cwd, *a, ok=True):
    return sh("git", *a, cwd=cwd, ok=ok)


def swap(path, old, new):
    s = path.read_text(encoding="utf-8")
    assert s.count(old) == 1, "上游的代码变了，这个测试要跟着改：%s 里找不到 %r" % (path.name, old.strip())
    path.write_text(s.replace(old, new), encoding="utf-8")


def upstream(cwd, *a):
    r = sh(sys.executable, SCRIPT, *a, cwd=cwd, ok=False)
    return r.returncode, r.stdout + r.stderr


def release(u, tag, fake_key, note):                    # 在假的上游里发一个版本；fake_key 为 None 就不签名
    (u / "notes.txt").write_text(note, encoding="utf-8")
    git(u, "add", "-A")
    git(u, "commit", "-q", "-m", note)
    if fake_key:
        git(u, "-c", "gpg.format=ssh", "-c", "user.signingkey=%s.pub" % fake_key, "tag", "-s", tag, "-m", tag)
    else:
        git(u, "tag", "-a", tag, "-m", tag)
    git(u, "push", "-q", "origin", "HEAD:main", "refs/tags/" + tag)


def spoiled(w):                                         # 把上游的文件或我们的布局各弄坏一处，hooks 每次都必须变红；弄完还原
    add = lambda line: lambda s: s.rstrip("\n") + "\n" + line + "\n"                                # noqa: E731
    cases = [("上游的 .kt 多了一行", APP, add("val fakeExtra = 1")),
             ("上游的 .kt 改了一个字", APP, lambda s: s.replace("import android.app.Application", "import android.app.Application ", 1)),
             ("没登记的接口", APP, add("val fakeHook = 1 // OCAM 7")),
             ("登记过的接口被删掉", SAVER, lambda s: s.replace(HOOK, "")),
             ("登记过的接口被改写", SAVER, lambda s: s.replace("Hooks.photoUri(this)", "Hooks.photoUri(null)")),
             ("在 .java 里冒充接口", "app/src/main/java/androidxc/exifinterface/media/ExifInterface.java", add("// OCAM 8")),
             ("在根目录的 build.gradle.kts 里冒充接口", "build.gradle.kts", add("// OCAM 8")),
             ("在上游的 strings.xml 后面冒充接口", "app/src/main/res/values/strings.xml", add("<!-- x --> // OCAM 8")),
             ("app/build.gradle.kts 里上游的部分被改", "app/build.gradle.kts", lambda s: s.replace("compileSdk = ", "compileSdk =  ", 1)),
             ("我们的布局少了一个控件", OUR_LAYOUT, lambda s: re.sub(r'android:id="@\+id/(\w+)"', 'android:id="@+id/fake_renamed"', s, count=1)),
             ("上游的文件被删掉", APP, None)]
    for what, f, change in cases:
        p = w / f
        old = p.read_text(encoding="utf-8")
        if change is None:
            p.unlink()
        else:
            assert change(old) != old, "这个测试要跟着上游改：%s" % what
            p.write_text(change(old), encoding="utf-8")
        code, out = upstream(w, "hooks")
        p.write_text(old, encoding="utf-8")
        assert code != 0 and "一行没动" not in out, "hooks 没发现：%s\n%s" % (what, out)
    code, out = upstream(w, "hooks")
    assert code == 0 and "一行没动" in out, out
    print("通过  hooks：上游的文件或我们的布局弄坏 %d 种，每一种都变红" % len(cases), flush=True)


def run(d):
    base = git(ROOT, "describe", "--tags", "--abbrev=0", "--match", "[0-9]*", "HEAD").stdout.strip()      # 我们现在基于的上游版本
    nxt, stranger, unsigned = (str(int(base) + i) for i in (1, 2, 3))
    fake_upstream_key, fake_stranger_key = d / "fake_upstream_key", d / "fake_stranger_key"              # 假的，只用于测试，用完就删
    for k in (fake_upstream_key, fake_stranger_key):
        sh("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", "fake test key", "-f", k, cwd=d)

    up, w, u = d / "up.git", d / "w", d / "u"           # 假的上游；我们仓库的副本；往假上游里发版本用的副本
    git(d, "init", "-q", "--bare", "-b", "main", up)
    git(up, "fetch", "-q", ROOT, "refs/tags/%s:refs/tags/%s" % (base, base))
    git(up, "update-ref", "refs/heads/main", base + "^{commit}")
    git(d, "clone", "-q", ROOT, w)
    git(d, "clone", "-q", up, u)
    for repo in (w, u):
        git(repo, "config", "user.name", "test")
        git(repo, "config", "user.email", "0+test@users.noreply.github.com")
    git(w, "remote", "remove", "origin")
    git(w, "remote", "add", "upstream", up)
    git(w, "fetch", "-q", "--tags", "upstream")
    git(w, "remote", "set-head", "upstream", "-a")

    # 我们这边：信任“上游的钥匙”，有一个接口，有一份重画的布局
    with open(w / "tools/allowed_signers", "a", encoding="utf-8") as f:
        f.write("fake-upstream@test " + (d / "fake_upstream_key.pub").read_text(encoding="utf-8"))
    global HOOK
    saver = (w / SAVER).read_text(encoding="utf-8")
    assert saver.count(OLD_FUN) == 1, "上游的代码变了，这个测试要跟着改：%s 里找不到 %r" % (SAVER, OLD_FUN.strip())
    first = saver.split(OLD_FUN)[1].split("\n")[0] + "\n"
    if first.rstrip().endswith("// OCAM 1"):            # 第 4 步以后仓库里已经真的插着接口 1：就用它，不再插一行假的
        HOOK = first
    else:
        swap(w / SAVER, OLD_FUN, OLD_FUN + HOOK)
    if not (w / OUR_LAYOUT).exists():
        (w / OUR_LAYOUT).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy(w / LAYOUT, w / OUR_LAYOUT)
    assert upstream(w, "hooks", "--save")[0] == 0
    git(w, "add", "-A")
    git(w, "commit", "-q", "-m", "一个接口，一份布局")
    code, out = upstream(w, "hooks")
    assert code == 0 and re.search(r"接口 [1-9]\d* 个", out) and "一行没动" in out, out
    spoiled(w)

    # 下一版：三处改动，上游签的
    swap(u / SAVER, OLD_FUN, NEW_FUN)
    swap(u / LAYOUT, "\n</androidx.coordinatorlayout.widget.CoordinatorLayout>", '\n    <ImageButton android:id="@+id/fake_new_button" android:layout_width="wrap_content" android:layout_height="wrap_content" />\n\n</androidx.coordinatorlayout.widget.CoordinatorLayout>')
    with open(u / APP, "a", encoding="utf-8") as f:
        f.write('\nval fakeVendorTweak = android.os.Build.MODEL == "Fake Phone"\n')
    release(u, nxt, fake_upstream_key, "next")
    code, out = upstream(w, "check")
    assert code == 0 and "版本 %s 的签名：是 GrapheneOS 签的" % nxt in out, out
    assert "Build.MODEL" in out, "没指出和机型有关的改动：\n" + out
    assert "fake_new_button" in out, "没指出新加的按钮：\n" + out
    assert "接口 1：函数的声明变了" in out, "没指出接口所在的函数声明变了：\n" + out
    print("通过  check：认出新版本的签名，三处改动都指了出来（函数的声明、新加的按钮、和机型有关的判断）", flush=True)

    code, out = upstream(w, "merge")
    assert code == 0, out
    assert "函数的声明变了" in out, "没指出函数的声明变了：\n" + out
    assert "fake_new_button" in out, "合并后没提醒新加的按钮：\n" + out
    saver = (w / SAVER).read_text(encoding="utf-8")
    assert NEW_FUN + HOOK in saver, "接口没有插回新函数的第一行"
    assert git(w, "branch", "--show-current").stdout.strip() == "upstream-" + nxt and not git(w, "status", "--porcelain", "--untracked-files=no").stdout.strip()
    assert not git(w, "ls-files", ".github/dependabot.yml").stdout.strip(), "上游的自动任务没删掉"
    print("通过  merge：没有冲突，接口插回了新函数的第一行，提醒了函数的声明和新加的按钮", flush=True)

    # 别人签的、没签名的：都不合并
    head = git(w, "rev-parse", "HEAD").stdout
    release(u, stranger, fake_stranger_key, "stranger")
    code, out = upstream(w, "check")
    assert "验不过" in out, out
    code, out = upstream(w, "merge", stranger)
    assert code != 0 and "签名验不过" in out, out
    release(u, unsigned, None, "unsigned")
    for a in ((unsigned,), ()):
        code, out = upstream(w, "merge", *a)
        assert code != 0 and "签名验不过" in out, out
    assert git(w, "rev-parse", "HEAD").stdout == head and git(w, "branch", "--show-current").stdout.strip() == "upstream-" + nxt
    print("通过  别人签的版本、没签名的版本：拒绝合并，仓库一点没动", flush=True)


if __name__ == "__main__":
    (ROOT / ".local/tmp").mkdir(parents=True, exist_ok=True)                  # 临时文件也放在本文件夹里，.local/ 不进 Git
    tmp = Path(tempfile.mkdtemp(prefix="ocam-upstream-", dir=ROOT / ".local/tmp"))
    try:
        run(tmp)
    except AssertionError as e:
        sys.exit("没过  跟着上游更新\n      %s" % str(e)[:1500])
    finally:
        shutil.rmtree(tmp, ignore_errors=True)          # 假钥匙和临时仓库一起删掉
