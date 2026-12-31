#!/usr/bin/env python3
"""把 GitHub 仓库设成能安全发布的样子，设完再读回来核对。跑第二次也没事。要作者点同意。

  python3 tools/github_setup.py          动手
  python3 tools/github_setup.py check    只看，不改

设的是：main 只能走 PR，“全部通过”是绿的才能合并，只用 merge；不能强推和删 main；凭证推上来会被 GitHub 拦下；
自动任务默认只读；发布出去的安装包不能再换；别人能私下报告漏洞。
release 环境和发布密钥由作者自己运行 tools/release_key.py 来放，不在这里。
"""
import json
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CHECK = "全部通过"                                      # 和 .github/workflows/ocam-ci.yml 里最后一个任务的名字一样
RULES = {"name": "main", "target": "branch", "enforcement": "active", "conditions": {"ref_name": {"include": ["~DEFAULT_BRANCH"], "exclude": []}}, "rules": [
    {"type": "deletion"}, {"type": "non_fast_forward"},
    {"type": "pull_request", "parameters": {"required_approving_review_count": 0, "dismiss_stale_reviews_on_push": False, "require_code_owner_review": False, "require_last_push_approval": False, "required_review_thread_resolution": False, "allowed_merge_methods": ["merge"]}},
    {"type": "required_status_checks", "parameters": {"strict_required_status_checks_policy": True, "required_status_checks": [{"context": CHECK}]}}]}
REPO = {"allow_merge_commit": True, "allow_squash_merge": False, "allow_rebase_merge": False, "allow_auto_merge": True, "delete_branch_on_merge": True,
        "security_and_analysis": {"secret_scanning": {"status": "enabled"}, "secret_scanning_push_protection": {"status": "enabled"}}}
WORKFLOW = {"default_workflow_permissions": "read", "can_approve_pull_request_reviews": False}


def gh(path, method="GET", body=None):
    a = ["gh", "api", path] + ([] if method == "GET" else ["-X", method]) + (["--input", "-"] if body is not None else [])
    r = subprocess.run(a, input=json.dumps(body) if body is not None else None, capture_output=True, text=True, cwd=ROOT)
    if r.returncode:
        return None if "404" in r.stderr else sys.exit("停：%s %s 失败：%s" % (method, path, r.stderr.strip()[:400]))
    return json.loads(r.stdout) if r.stdout.strip().startswith(("{", "[")) else {}


def missing(want, got, at=""):                          # want 里写的，got 里都要有
    if isinstance(want, dict):
        return [m for k, v in want.items() for m in missing(v, got.get(k) if isinstance(got, dict) else None, at + "." + k)]
    return [] if want == got else ["%s 应该是 %s，现在是 %s" % (at.strip("."), want, got)]


def ruleset(base):
    ours = next((r for r in gh(base + "/rulesets") or [] if r["name"] == RULES["name"]), None)
    return gh("%s/rulesets/%s" % (base, ours["id"])) if ours else None


def check(base):
    repo, rules = gh(base), ruleset(base) or {}
    bad = missing(REPO, repo) + missing(WORKFLOW, gh(base + "/actions/permissions/workflow"))
    have = {r["type"]: r.get("parameters", {}) for r in rules.get("rules", [])}
    for r in RULES["rules"]:
        bad += ["main 的规则里缺 %s" % r["type"]] if r["type"] not in have else missing({k: v for k, v in r.get("parameters", {}).items() if k != "required_status_checks"}, have[r["type"]], r["type"])
    if CHECK not in [c["context"] for c in have.get("required_status_checks", {}).get("required_status_checks", [])]:
        bad.append("合并前没有要求“%s”" % CHECK)
    bad += [] if rules.get("enforcement") == "active" else ["main 的规则没有生效"]
    bad += [n + "没开" for p, n in (("immutable-releases", "发布后不能更换"), ("private-vulnerability-reporting", "私下报告漏洞")) if not (gh("%s/%s" % (base, p)) or {}).get("enabled")]
    if repo.get("default_branch") != "main":
        bad.append("默认分支要叫 main")
    if repo.get("private"):
        bad.append("仓库是私有的：App 查不到更新，自动任务也要算额度")
    return bad


def main(only_look):
    url = subprocess.run(["git", "remote", "get-url", "origin"], capture_output=True, text=True, cwd=ROOT).stdout.strip()
    m = re.search(r"github\.com[:/]([\w.\-]+/[\w.\-]+?)(?:\.git)?$", url) or sys.exit("停：origin 不是 GitHub 上的仓库")
    base = "repos/" + m[1]
    if not only_look:
        gh(base, "PATCH", REPO)
        gh(base + "/actions/permissions/workflow", "PUT", WORKFLOW)
        gh(base + "/immutable-releases", "PUT")
        gh(base + "/private-vulnerability-reporting", "PUT")
        old = ruleset(base)
        gh(base + "/rulesets" + ("/%s" % old["id"] if old else ""), "PUT" if old else "POST", RULES)
    bad = check(base)
    sys.exit("还差这些：\n  - " + "\n  - ".join(bad) if bad else print("GitHub 设好了：%s" % m[1]))


if __name__ == "__main__":
    if sys.argv[1:] not in ([], ["check"]):
        sys.exit(__doc__)
    main(sys.argv[1:] == ["check"])
