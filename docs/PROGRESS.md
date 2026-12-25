# 进度

每次恢复工作先读这个文件。按 `PLAN.md` 第 8 节的顺序做。

## 现在在哪

**第 0 步“准备”：本地的部分做完了，等作者同意推送。**（2026-12-25）

分支 `ocam-base`，都已提交，还没有推送过。

## 第 0 步做了什么

| 条目 | 状态 |
|---|---|
| 1 护栏在工作 | 做完 |
| 2 工具 | 做完。JDK 25 和 17、Android SDK、模拟器、Android 17 镜像都在 `.local/`，版本固定在 `tools/toolchain.json` |
| 3 不能公开的词 | 做完，在 `.local/private-words.txt` |
| 4 接上底子 | 做完。基于 GrapheneOS Camera 95，签名验过 |
| 5 `upstream.py hooks` | “一行没动” |
| 6 风味盖过上游 | 能编译，底色变了，上游的测试结果和原样的上游相同 |
| 7 名字、图标、包名 | 名字和图标换成了自己的。包名 `app.ocam`：Google Play 上没有这个包，网上也没搜到有人用。**要作者定下来** |
| 8 上游测试的基准 | 136 条里 5 条不过，原样的上游也一样，见 `docs/TESTS.md` |
| 9 参考代码、验证网页 | 都通过 |
| 10 `tools/test.py`、推送、草稿 PR、`github_setup.py` | 本地测试通过。**推送、PR、`github_setup.py` 都等作者同意** |
| 11 提醒作者 | 见下面 |

过关条件里还差：F26-2（要推送以后才能测）。

## 等作者的

1. 看过要推上去的内容以后，说“可以”，才推送 `ocam-base`、开草稿 PR。
2. PR 在 GitHub 上跑完一次以后，同意运行 `python3 tools/github_setup.py`（改仓库设置，每次都要同意）。
3. 定包名：就用 `app.ocam`，还是改成 `io.github.用户名.ocam`。装上正式版以后不能改。
4. `TODO.md` 里的：开谷歌开发者账号；生成发布密钥并存三份；登记这个 App。
5. 拷 30 张手机照片到 `testdata/phone/`。没给之前先用公开照片。
6. 决定下面“护栏的漏洞”要不要修（护栏的文件要作者同意才能改）。
7. `origin/main` 上最早的那个提交用的不是 noreply 邮箱。作者同意改写历史，本地已经改好：`main` 和 `ocam-base` 都换成了 noreply 的新提交，内容没变。GitHub 上还是旧的：强推被护栏拦下，要作者自己运行 `git push --force-with-lease origin main`。推完以后旧提交凭编号还能打开，要彻底清掉得找 GitHub 客服。
8. 作者在 GitHub 的 Settings → Emails 里打开“Keep my email addresses private”。不打开的话，在 GitHub 上合并 PR 时又会带上真邮箱。
9. 定显示名：作者觉得 `Original` 不好听。改名只动 `app/build.gradle.kts` 末尾的 `ocam_name` 和文档，包名和文件格式不受影响。

## 验收时发现、留给作者决定的：护栏的漏洞

护栏的文件不能自己改，所以只记在这里。

- Gradle 的安装任务有几种写法没被拦：任务名缩写（如 `./gradlew cAT`）、`sh ./gradlew connectedAndroidTest`、`bash gradlew uninstallAll`。这些任务会去找默认的 adb 服务，可能碰到手机和别的项目。现在靠自觉：只用 `tools/emu.py`。
- 护栏自己的文件能用命令行改掉（`sed -i`、重定向、`rm`、`chmod`），用编辑工具改才会先问。
- 护栏里关于 `sdkmanager` 的提示还是旧的说法（以为 SDK 是共用的）。
- `tools/phone.py` 在电脑上没有 adb 服务在跑的时候，会用 `.local/` 里的 adb 在默认端口起一个。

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
| `.local/` 占用 | Android SDK 约 7 GB，JDK 0.6 GB，uv 缓存约 1.7 GB |

## 下一步

作者同意以后：推送，开草稿 PR，测 F26-2，运行 `github_setup.py`。然后做第 1 步。
