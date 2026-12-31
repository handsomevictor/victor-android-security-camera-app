# /// script
# requires-python = "==3.13.*"
# dependencies = ["pillow"]
# ///
"""第 1 步用的公开照片，都是手机拍出来的原图。作者自己的照片到了以后放 testdata/phone/，不走这里。

两个来源：
- 维基共享资源（Wikimedia Commons）。它对下载原图限得很严，几张以后就要等 10 分钟，所以只用了几张。
- Google 公开的 HDR+ 连拍数据集（CC BY-SA 4.0），放在公开的存储桶里，专门供下载。

  uv run tools/wm_photos.py sheet     维基共享资源：随机挑一批候选，拼成缩略图总览，放在 .local/wm/pick/，人看过以后再定用哪些
  uv run tools/wm_photos.py hdr       HDR+ 数据集：随机下载 80 张，接在候选后面，也拼成总览
  uv run tools/wm_photos.py pick 0:subway,10:night,…   人挑好以后：照候选的编号下载原图，算出 SHA-256，写进 tools/wm_photos.json
  uv run tools/wm_photos.py fetch     照 tools/wm_photos.json 下载到 .local/wm/photos/，核对 SHA-256

照片各有各的许可（多数是 CC BY-SA），只下载到本机做测试，不进 Git，也不再分发。清单里记着出处、作者和许可。
"""
import hashlib
import json
import random
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PICK, PHOTOS, LIST = ROOT / ".local/wm/pick", ROOT / ".local/wm/photos", ROOT / "tools/wm_photos.json"
API = "https://commons.wikimedia.org/w/api.php"
AGENT = "ocam-wm-test/0.1 (local research script)"       # 不带任何个人信息
CATEGORIES = ["Taken with Google Pixel 8 Pro", "Taken with Google Pixel 9 Pro", "Taken with Google Pixel 7 Pro", "Taken with Google Pixel 8", "Taken with Google Pixel 8a", "Taken with Google Pixel 6"]


def get(url, tries=6):                                  # 慢慢来：对方限流（429）时照它说的时间等，没说就等久一点
    for i in range(tries):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": AGENT}), timeout=120) as r:
                return r.read()
        except urllib.error.HTTPError as e:
            if e.code not in (429, 500, 502, 503) or i == tries - 1:
                raise
            wait = e.headers.get("Retry-After", "")
            time.sleep(min(int(wait) if wait.isdigit() else 20 * (i + 1), 120))
        except OSError:
            if i == tries - 1:
                raise
            time.sleep(5 * (i + 1))


def api(**params):
    return json.loads(get(API + "?" + urllib.parse.urlencode({"action": "query", "format": "json", **params})))


def info(titles, thumb=None):                           # 一次最多 50 个
    extra = {"iiurlwidth": thumb} if thumb else {}
    pages = api(titles="|".join(titles), prop="imageinfo", iiprop="url|size|mime|sha1|extmetadata", iiextmetadatafilter="LicenseShortName|Artist", **extra)["query"]["pages"]
    for p in pages.values():
        ii = (p.get("imageinfo") or [{}])[0]
        if ii.get("mime") == "image/jpeg":
            meta = ii.get("extmetadata", {})
            yield {"title": p["title"], "url": ii["url"], "bytes": ii["size"], "width": ii["width"], "height": ii["height"], "thumb": ii.get("thumburl"),
                   "license": meta.get("LicenseShortName", {}).get("value", ""), "author_html": meta.get("Artist", {}).get("value", "")[:300]}


def sheet(per_category=20, seed=1):
    from PIL import Image, ImageDraw
    rng, found = random.Random(seed), []
    for cat in CATEGORIES:
        titles, cont = [], {}
        while len(titles) < 1500:
            r = api(list="categorymembers", cmtitle="Category:" + cat, cmtype="file", cmlimit=500, **cont)
            titles += [m["title"] for m in r["query"]["categorymembers"]]
            cont = r.get("continue") or {}
            if not cont:
                break
        titles = rng.sample(titles, min(len(titles), per_category * 2))
        got = [x for i in range(0, len(titles), 50) for x in info(titles[i:i + 50], thumb=240)]
        got = [x for x in got if x["width"] * x["height"] >= 8_000_000 and 1_500_000 <= x["bytes"] <= 15_000_000 and x["thumb"]][:per_category]
        found += [{**x, "category": cat} for x in got]
        print("%s：%d 张候选" % (cat, len(got)), flush=True)
        time.sleep(1)
    PICK.mkdir(parents=True, exist_ok=True)
    (PICK / "candidates.json").write_text(json.dumps(found, ensure_ascii=False, indent=1), encoding="utf-8")
    cols, rows, w, h = 10, 6, 200, 170
    for s in range(0, len(found), cols * rows):
        page = Image.new("RGB", (cols * w, rows * h), "white")
        d = ImageDraw.Draw(page)
        for j, x in enumerate(found[s:s + cols * rows]):
            import io
            cache = PICK / ("thumb-%s.jpg" % hashlib.sha256(x["thumb"].encode()).hexdigest()[:16])     # 下载过的缩略图留着，重来时不再要一遍
            if not cache.exists():
                cache.write_bytes(get(x["thumb"]))
                time.sleep(1.2)
            t = Image.open(io.BytesIO(cache.read_bytes())).convert("RGB")
            t.thumbnail((w - 6, h - 22))
            page.paste(t, ((j % cols) * w + 3, (j // cols) * h + 18))
            d.text(((j % cols) * w + 4, (j // cols) * h + 3), "%d  %dx%d" % (s + j, x["width"], x["height"]), fill="black")
        page.save(PICK / ("sheet-%d.jpg" % (s // (cols * rows))), quality=80)
        print("总览图：.local/wm/pick/sheet-%d.jpg" % (s // (cols * rows)), flush=True)


BUCKET = "https://storage.googleapis.com/storage/v1/b/hdrplusdata/o?prefix=20171106_subset/results_20171023/&fields=items(name,size),nextPageToken&maxResults=1000"


def hdr(count=80, seed=1):
    import io
    from PIL import Image, ImageDraw
    names, token = [], ""
    while True:
        r = json.loads(get(BUCKET + ("&pageToken=" + urllib.parse.quote(token) if token else "")))
        names += [x["name"] for x in r.get("items", []) if x["name"].endswith("/final.jpg")]
        token = r.get("nextPageToken", "")
        if not token:
            break
    names = random.Random(seed).sample(sorted(names), min(count, len(names)))
    found = json.loads((PICK / "candidates.json").read_text(encoding="utf-8")) if (PICK / "candidates.json").exists() else []
    found = [x for x in found if x.get("category") != "hdrplus"]
    first = len(found)
    (PICK / "hdr").mkdir(parents=True, exist_ok=True)
    for n in names:
        burst = n.split("/")[-2]
        f = PICK / "hdr" / (burst + ".jpg")
        if not f.exists():
            f.write_bytes(get("https://storage.googleapis.com/hdrplusdata/" + urllib.parse.quote(n)))
        w, h = Image.open(f).size
        found.append({"title": "HDR+ burst " + burst, "url": "https://storage.googleapis.com/hdrplusdata/" + urllib.parse.quote(n), "bytes": f.stat().st_size, "width": w, "height": h, "local": str(f.relative_to(ROOT)),
                      "license": "CC BY-SA 4.0", "author_html": "HDR+ Burst Photography Dataset, Google", "category": "hdrplus"})
    (PICK / "candidates.json").write_text(json.dumps(found, ensure_ascii=False, indent=1), encoding="utf-8")
    cols, rows, w, h = 10, 6, 200, 170
    for s in range(first, len(found), cols * rows):
        page = Image.new("RGB", (cols * w, rows * h), "white")
        d = ImageDraw.Draw(page)
        for j, x in enumerate(found[s:s + cols * rows]):
            from PIL import ImageOps
            t = ImageOps.exif_transpose(Image.open(ROOT / x["local"])).convert("RGB")
            t.thumbnail((w - 6, h - 22))
            page.paste(t, ((j % cols) * w + 3, (j // cols) * h + 18))
            d.text(((j % cols) * w + 4, (j // cols) * h + 3), "%d  %dx%d" % (s + j, x["width"], x["height"]), fill="black")
        page.save(PICK / ("sheet-hdr-%d.jpg" % ((s - first) // (cols * rows))), quality=80)
        print("总览图：.local/wm/pick/sheet-hdr-%d.jpg" % ((s - first) // (cols * rows)), flush=True)


def pick(spec):
    import re
    found = json.loads((PICK / "candidates.json").read_text(encoding="utf-8"))
    PHOTOS.mkdir(parents=True, exist_ok=True)
    out = []
    for i, item in enumerate(spec.split(","), 1):
        n, scene = item.split(":")
        x = found[int(n)]
        f = PHOTOS / ("%02d-%s.jpg" % (i, scene))
        if not f.exists():
            f.write_bytes((ROOT / x["local"]).read_bytes() if x.get("local") and (ROOT / x["local"]).exists() else get(x["url"]))
            time.sleep(0 if x.get("local") else 2)
        out.append({"scene": scene, "title": x["title"], "url": x["url"], "width": x["width"], "height": x["height"], "bytes": f.stat().st_size, "sha256": hashlib.sha256(f.read_bytes()).hexdigest(),
                    "license": x["license"], "author": re.sub(r"<[^>]*>?", "", x["author_html"]).split(" (")[0].strip()[:80], "category": x["category"]})
        print("%02d %-14s %dx%d %.1f MB  %s" % (i, scene, x["width"], x["height"], f.stat().st_size / 1e6, x["license"]), flush=True)
    LIST.write_text(json.dumps({"说明": "第 1 步用的 30 张公开照片，都是手机拍的原图，来自维基共享资源和 Google 的 HDR+ 连拍数据集。只下载到本机做测试，不进 Git，不再分发。各自的许可和作者记在这里。", "photos": out}, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")


def fetch():
    want = json.loads(LIST.read_text(encoding="utf-8"))["photos"]
    PHOTOS.mkdir(parents=True, exist_ok=True)
    for i, x in enumerate(want, 1):
        f = PHOTOS / ("%02d-%s.jpg" % (i, x["scene"]))
        if not f.exists():
            f.write_bytes(get(x["url"]))
            time.sleep(.5)
        if hashlib.sha256(f.read_bytes()).hexdigest() != x["sha256"]:
            sys.exit("停：%s 的 SHA-256 对不上。删掉它再下载一次；还对不上，这张图在网上被换过了，从清单里换一张。" % f.name)
    print("%d 张都在 .local/wm/photos/，SHA-256 都对得上" % len(want))


if __name__ == "__main__":
    c = sys.argv[1] if len(sys.argv) > 1 else ""
    pick(sys.argv[2]) if c == "pick" and len(sys.argv) > 2 else {"sheet": sheet, "hdr": hdr, "fetch": fetch}.get(c, lambda: sys.exit(__doc__))()
