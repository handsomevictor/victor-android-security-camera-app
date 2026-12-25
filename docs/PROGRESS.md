# 进度

每次恢复工作先读这个文件。按 `PLAN.md` 第 8 节的顺序做。

## 现在在哪

**第 1 步“在 Mac 上试隐形水印”：表全部达标（F3-1、F3-3）。停在 F3-4：等作者看 5 组对比图，回“通过”。**（2026-12-25）

第 0 步还差的：PR 要等 GitHub 上的 `main` 换好才能开，F26-2 和 `github_setup.py` 跟在后面。

分支 `ocam-base`。

## 第 0 步做了什么

| 条目 | 状态 |
|---|---|
| 1 护栏在工作 | 做完 |
| 2 工具 | 做完。JDK 25 和 17、Android SDK、模拟器、Android 17 镜像都在 `.local/`，版本固定在 `tools/toolchain.json` |
| 3 不能公开的词 | 做完，在 `.local/private-words.txt` |
| 4 接上底子 | 做完。基于 GrapheneOS Camera 95，签名验过 |
| 5 `upstream.py hooks` | “一行没动” |
| 6 风味盖过上游 | 能编译，底色变了，上游的测试结果和原样的上游相同 |
| 7 名字、图标、包名 | 名字和图标换成了自己的。**包名作者定了：`app.ocam`**（2026-12-25）。显示名还没定，见下面 |
| 8 上游测试的基准 | 136 条里 5 条不过，原样的上游也一样。**作者同意接受这张表**（2026-12-25），要补测的见 `docs/TESTS.md` |
| 9 参考代码、验证网页 | 都通过 |
| 10 `tools/test.py`、推送、草稿 PR、`github_setup.py` | 本地测试通过，分支已推送。**草稿 PR 等 `main` 换好；`github_setup.py` 等作者同意** |
| 11 提醒作者 | 见下面 |

过关条件里还差：F26-2（要推送以后才能测）。

## 第 1 步做了什么

| 条目 | 状态 |
|---|---|
| 1 导出模型 | 做完。两个 ONNX，各有单精度和半精度，在 `.local/models/`。`tools/wm_export.py` |
| 2 30 张照片 | 用的是公开的手机原图，清单在 `tools/wm_photos.json`。**作者的照片到了要再跑一遍** |
| 3 微信、Instagram 两行 | **没做，等作者的样本** |
| 4 定强度、跑表 | 做完。强度 0.175，写进了 `tools/ocam_ref.py`。8 行全部 30 / 30，最差一张 45.1 dB。`tools/wm_eval.py` |
| F3-4 对比图 | 5 组在 `.local/wm/compare/`，**等作者看** |
| 模型传到发布页 | 作者回“通过”以后做，要他同意（改 GitHub 账号上的东西）。`tools/models.py` 已写好并测过；`tools/models.json` 等文件传上去以后再加，没有它时 `fetch` 什么都不做 |

tester 验收过：F3-1、F3-3 通过，另外发现的问题见 `docs/TESTS.md`。

和计划不一样的两处，都要告诉作者：

- **强度没有取“平均 48 dB”。** 那样最差的一张只有 43 dB，过不了“不低于 45 dB”。取的是最差一张刚过 45 dB 的强度，平均 49.3 dB。画质比计划好，抗压缩也全部达标，强度再降三成表还过。
- **ONNX 和 PyTorch 的误差是和双精度比的。** 原因见 `docs/LESSONS.md` 第 23 条。按计划的字面（和单精度比）是 0.0002，没到 0.0001。

要作者定的三件事（CC 的建议写在后面）：

1. **专门来抹的人防不住。** 照着我们的分块、每块用公开模型再盖一次，水印就读不出来了（`docs/TESTS.md`“已知的局限”）。建议：当作已知的局限接受，把 `PLAN.md` A2 的说法改成“防得住压缩、缩小、裁剪和普通工具再盖一层，防不住专门来抹的人”，界面和说明里也不许说“抹不掉”。证明照片是真的靠签名，隐形水印只管“签名被去掉以后还认得出是谁的”。不建议为此自己训练模型。
2. **强度卡着线。** 0.175 时最差一张 45.14 dB。作者的照片到了以后如果有低于 45 dB 的，两条路：强度再降（降到 0.12 表还过，平均 51.9 dB）；或者把“最差不低于 45 dB”放宽。建议：先看对比图，花丛那张（45.1 dB）看不出差别的话保持 0.175；作者的照片到了，有低于 45 dB 的就把那几张给他看，看不出就把线放到 44 dB，看得出就降强度。
3. **模型误差的标准。** 同意按双精度比，就把 `PLAN.md` 第 1 步的那句改成“和双精度 PyTorch 的误差小于 0.0001”。

## 等作者的

0. **看对比图。** 打开 `.local/wm/compare/` 里的 5 张 `-对比.png`（上排原图，下排有水印），也可以把 `-原图.jpg` 和 `-有水印.jpg` 来回切着看。看不出差别就回“通过”。
1. **把 GitHub 上的 `main` 换成 noreply 邮箱的那个提交。** 本地已经改好，内容没变。CC 不能强推，提交检查也不让直接推 `main`，所以要作者自己运行，只这一次带 `--no-verify`：`git push --no-verify --force-with-lease origin main`。推完以后旧提交凭编号还能打开；作者说清不掉也没关系，不找客服。
2. `main` 换好以后 CC 开草稿 PR、测 F26-2。PR 在 GitHub 上跑完一次以后，同意运行 `python3 tools/github_setup.py`（改仓库设置，每次都要同意）。
3. 在 GitHub 的 Settings → Emails 里打开“Keep my email addresses private”。不打开的话，在 GitHub 上合并 PR 时又会带上真邮箱。
4. **定显示名。** 作者觉得 `Original` 不好听，`Veracam` 也不要（vera 没什么人认识），倾向 `Sealed Cam`。查过：商店和网上没搜到叫 Sealed Cam、Sealed Camera 的 App（没查商标）。作者说“就叫 Sealed Cam”再改：`app/build.gradle.kts` 末尾的 `ocam_name`、`PLAN.md`、`design/`、验证网页、保存照片的文件夹名 `Pictures/Original/`。包名和文件格式不用动。
5. `TODO.md` 里的：开谷歌开发者账号；生成发布密钥并存三份；登记这个 App。
6. 拷 30 张手机照片到 `testdata/phone/`，拍什么见 `PLAN.md` 1.3；微信和 Instagram 转发过的样本文件名以 `wechat-`、`ins-` 开头。第 1 步已经先用公开照片做了，照片到了再跑一遍。
7. 上面“要作者定的三件事”。
8. **电脑的磁盘快满了**：验收时只剩 1 到 10 GB（共 926 GB），中途有一次写不进去。这个项目的 `.local/` 占 20 GB。开模拟器和编译之前要先腾地方。
9. 回“通过”以后：同意把两个半精度的模型文件（87.7 MB 和 66.9 MB）传到这个仓库的发布页，标签 `ocam-models-1`，勾预发布。

## 作者已经定了的（2026-12-25）

- 包名用 `app.ocam`。ocam 只是内部代号，显示名改了它也不用跟着改。
- 接受 `tools/emu_baseline.json` 里的 5 条。
- 最早那个提交改成 noreply 邮箱，可以改写历史。
- 同意修护栏，已修，见下面。
- Google 的统计：能关的都关。

## 护栏：2026-12-25 修过的

作者同意后改了 `.claude/hooks/guard.py`，测试见 `docs/TESTS.md`。

- Gradle 的安装任务：缩写（`cAT`、`iOD`）、大小写不同的写法、`sh ./gradlew 任务`、`. ./gradlew`、`java -jar gradle-wrapper.jar`、带覆盖率报告的任务，现在都拦。
- 护栏自己的文件：命令行里改、删、挪、改权限、用 git 换回旧版本，一律拦；一行代码里提到它们也拦。`.claude/settings.local.json` 也算护栏的文件（它能把钩子关掉）。
- `sdkmanager` 和 `android sdk install` 一律拦，提示改成“只通过 `tools/setup_local.py`”。
- `tools/phone.py` 没有改：没有 adb 服务时在默认端口开一个是有意的，见 `docs/LESSONS.md` 第 22 条。

拦不到的几种见 `docs/LESSONS.md` 第 21 条。

## 留给后面几步的

- **第 4 步（界面）**：重画以后，在电脑不忙时单独跑 `TouchDuringTabGlideRegressionTest`，过了就从 `tools/emu_baseline.json` 里删掉。量 F25 时留意冷启动：验收时启动后 4 秒预览还是黑的，电脑忙可能有关系。
- **做 F15（验证网页）时**：
  - `tools/test_web.py` 的 11 种样张不是 F15-1 的那 11 种，缺“视频”和“压缩过”。
  - `verify.js` 把所有读取错误都当成“没有签名”，空文件和乱码也是；参考代码是报错。要分开显示。
  - `web-verify/check.mjs` 只记普通的网络请求，WebSocket 和 WebRTC 记不到。现在源码里没有这些调用，内容安全策略也禁止了。
  - GitHub 上的“web”任务还没有跑 `test_web.py`。
- **上游的入口名字**：上游清单里每一处 `@string/app_name` 都要在 `app/src/ocam/AndroidManifest.xml` 里盖一遍。现在只有一处（`CameraLauncher`），更新上游后 `FlavorTest` 会查。
- **还没有单元测试**：`./gradlew testOcamDebugUnitTest` 现在是空的，第 1 步开始写。

## 实测数字

| 项目 | 数字 |
|---|---|
| 调试版安装包 | 25 MB（arm64 和 x86_64） |
| 试用版安装包 | 3.6 MB（只有 arm64，优化过） |
| 验证网页 | 12.5 MB，一个文件 |
| 本地全套测试 | 约 11 分钟，其中模拟器 10 分钟 |
| `.local/` 占用 | Android SDK 约 7 GB，JDK 0.6 GB，uv 缓存约 1.7 GB；第 1 步又加了：模型 1.6 GB，照片、候选和中间结果 0.6 GB |
| 水印强度 | 0.175：30 张平均 49.3 dB，最差 45.1 dB |
| 模型（半精度） | 写入 87.7 MB，读取 66.9 MB |
| 还原用的补丁 | 平均 0.25 MB，最大 0.73 MB |
| Mac 上（4 线程） | 写 16 块约 15 秒（电脑很忙时量的），读一次约 1.3 秒；整张表约 8 分钟 |

## 下一步

作者回“通过”以后：经他同意，把两个模型文件传到发布页 `ocam-models-1`，加 `tools/models.json`。然后做第 2 步“核心处理”。

`main` 换好以后：开草稿 PR，测 F26-2，作者同意后运行 `github_setup.py`。
