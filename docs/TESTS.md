# 测试结果

每个测试编号记四样：结果、日期、怎么测的、证据。编号见 `PLAN.md`。完整的输出留在本机的 `.local/tests/logs/`，不进 Git。

## 第 0 步：准备（2026-12-25）

| 编号 | 结果 | 怎么测的 | 证据 |
|---|---|---|---|
| 护栏 | 通过 | 直接运行 `adb version` | 被拦下：“红线：不能直接碰设备” |
| 工具 | 通过 | `python3 tools/setup_local.py check` | JDK 25、JDK 17、命令行工具、platform-tools 37.0.3、emulator 37.3.10、Android 17 镜像、platforms、build-tools 都显示“有”，都在 `.local/` 里 |
| F1-1 | 有基准 | `python3 tools/emu.py test`，Android 17 模拟器 | 上游自带 136 条：131 条通过，5 条不过。见下面“F1-1 的基准” |
| 风味 | 通过 | `python3 tools/emu.py test app.ocam.ui`；`aapt2 dump badging` | `FlavorTest` 5 条通过。调试版 `app.ocam.dev`“Original 调试”，试用版 `app.ocam.dev`“Original 试用”（3.6 MB，只有 arm64）。权限里没有 INTERNET |
| 能拍照 | 通过 | 验收时在模拟器上点了一次快门 | `DCIM/Camera` 从 0 个文件变成 1 个，预览、缩略图、模式标签正常 |
| F23-1 | 通过 | `uv run tools/upstream.py hooks`；`git diff 95` | “接口 0 个。上游的文件除了接口行，一行没动；布局的控件齐全”。`app/build.gradle.kts` 只在末尾有新增 |
| F23-2 | 通过 | `uv run tools/test_upstream.py` | 4 行通过：弄坏 11 种 `hooks` 都变红；`check` 指出三处改动；`merge` 把接口插回去；别人签的和没签名的版本拒绝合并 |
| F26-1 | 通过 | `uv run tools/test_tools.py` | 7 组全部通过 |
| F26-2 | **没测** | 要推送并开临时 PR | 等作者同意推送以后做 |
| 参考代码 | 通过 | `uv run tools/test_ref.py`、`test_ref.py 10`、`test_ref.py mutate` | 19 条规则通过，10 倍次数也通过；故意改坏 17 处，全部被发现 |
| 验证网页 | 通过 | `uv run tools/test_web.py` | 构建成功（12.5 MB）；无界面 Chrome 里 11 种样张的结论和 `sign_demo.py` 相同；网页没有往外发请求 |
| 本地全套 | 通过 | `uv run tools/test.py` | 第一次 7 组全部通过，包括全部模拟器测试（140 条）；修完验收提出的问题以后，相关的几组再跑一遍也通过 |
| 独立验收 | 通过 | `tester` 逐条重跑上面各项 | 11 项全部通过；另外提出的问题见 `docs/PROGRESS.md` |
| 修护栏 | 通过 | 作者同意后改的。`uv run tools/test_tools.py` | 该拦的 130 条、平常的 68 条、要问的 5 条，全部判断正确；随机包装 1200 次照样拦得住。新加的用例拿旧护栏跑，报出几十条漏拦；换上新护栏全部通过 |

### 测试自己也考过

| 测试 | 故意改坏 | 被发现 |
|---|---|---|
| `test_ref.py` | 参考代码 17 处 | 17 |
| `test_upstream.py` | `upstream.py` 7 处（签名一律算通过、不找机型改动、不提醒函数声明、不查布局、接口插错一行、别的文件里冒充接口不算改动、`check` 不提醒声明变了） | 7 |
| `test_web.py` | `verify.js` 5 处（不核对签名者、第二签名被去掉也不管、`record.json` 不核对内容、第二签名不看画面、不认识的机构也算） | 5 |
| `FlavorTest` | 把盖过上游入口名字的那一段拿掉 | 变红 |
| `test_tools.py` | 新护栏 15 处（不保护自己的文件、不保护装着它们的文件夹、不认 Gradle 缩写、任务名分大小写、`sh 脚本` 不查、一行代码里提到护栏文件不拦、文件名分大小写、`sdkmanager` 不拦、`git checkout` 护栏文件不拦、`find -exec rm` 不看起点、`chmod -w` 漏掉文件、`cp` 和 `mv` 到文件夹里不看落点、`java` 直接跑 Gradle 不拦、`settings.local.json` 不保护） | 15 |

### F1-1 的基准

上游自带的测试在本机的 Android 17 模拟器（arm64）上跑，有 5 条不过：

| 测试 | 现象 |
|---|---|
| `StorageRunningOutRegressionTest.recording_asTheStorageRunsLow_stopsAndIsSaved` | 等录像自己停下，30 秒超时 |
| `StorageRunningOutRegressionTest.recording_whenTheStorageFillsUp_keepsWhatWasRecorded` | 等存储写满，30 秒超时 |
| `TouchDuringTabGlideRegressionTest.tappedMode_whenTheNextTouchIsCancelled_reachesTheCamera` | 要在标签滑动的动画中间插进一次触摸，没赶上 |
| `TouchDuringTabGlideRegressionTest.tappedMode_whileTheNextTouchIsDown_reachesTheCameraBeforeTheShutter` | 同上 |
| `VideoCapturerRegressionTest.leavingACaptureSessionWhileRecording_defersThePreview` | 时过时不过，三次里过了一次 |

**这 5 条不是我们的改动造成的。** 对照的做法：

1. `git archive 95` 把原样的上游取到 `.local/tmp/` 里，用同样的 JDK 和 SDK 编出调试版和测试包。
2. 用 `python3 tools/emu.py adb install` 装进本项目的模拟器（包名 `app.grapheneos.camera.dev`）。
3. `python3 tools/emu.py adb shell am instrument -w -e class 这三个类 app.grapheneos.camera.dev.test/androidx.test.runner.AndroidJUnitRunner`。
4. 结果：16 条里同样是这 5 条不过。跑完把上游的包卸掉，副本删掉。

当时这台电脑很忙（别的项目也在跑模拟器），超时和赶不上动画很可能和这个有关。这 5 条登记在 `tools/emu_baseline.json`：`emu.py test` 碰到它们不过时不算失败，但每次都打印出来；别的测试不过、进程崩溃、一条都没跑，照样算失败。

**作者的决定（2026-12-25）：接受这张表。** 这 5 条在本机不过时不拦提交和推送。

代价要记住：这 5 条管的三件事，本机的测试发现不了我们有没有改坏。

| 管的功能 | 什么时候补测 |
|---|---|
| 录像时存储快满、写满：录像要自己停下，已经录的要留住 | 第 2 步用手机自检时；第 9 步试用时 |
| 滑动切换模式的中途有触摸：不能误触快门 | 第 4 步重画界面以后，电脑不忙时单独跑这两条 |
| 录像中途离开：预览要晚一点再恢复 | 第 4 步；真机上录像时切到后台再回来 |

哪一条在本机能稳定通过了，就从表里删掉。

要留意的：

- 其中两条测的是“标签滑动中的触摸”。第 4 步重画界面以后，要在电脑不忙的时候把这两条单独跑一遍，过了就从表里删掉。
- GitHub 上的模拟器不看这张表。第一次推送以后看它那边的结果，再决定要不要处理。

## 没测的

- F26-2：要推送。
- 界面对照 `design/`：第 0 步没有新界面，只改了一个底色。
- 手机上的任何项目：第 0 步不用手机。
