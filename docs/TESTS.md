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

## 第 1 步：在 Mac 上试隐形水印（2026-12-25）

怎么重跑：

```
uv run tools/wm_export.py fetch      # 下载 Pixel Seal 的代码和模型，核对 SHA-256
uv run tools/wm_export.py            # 导出两个 ONNX，转半精度，和 PyTorch 对结果
uv run tools/wm_photos.py fetch      # 照 tools/wm_photos.json 下载 30 张公开照片，核对 SHA-256
uv run tools/wm_eval.py run          # 跑下面这张表，约 8 分钟（第一次要多算 480 次网络，约半小时）
```

### 模型

Pixel Seal，代码在提交 `f12875a`（MIT 许可）。导出的文件在 `.local/models/`，不进 Git。

| 文件 | 大小 | 和准确值最大差多少 |
|---|---|---|
| 写入，单精度 | 175.2 MB | 0.00005 |
| 写入，半精度 | 87.7 MB | 0.12（个别点） |
| 读取，单精度 | 133.6 MB | 0.00002 |
| 读取，半精度 | 66.9 MB | 0.016 |

- 计划写的是“和 PyTorch 的误差小于 0.0001”。这里的“准确值”是用**双精度**的 PyTorch 算的：单精度的 PyTorch 自己就和它差 0.0002，拿单精度当标准谁都过不了。单精度的 ONNX 过关。
- 半精度的数字大，但写进去再读出来，按位准确率和单精度一模一样（99.17%）。手机和电脑用同一个半精度文件。

### 照片

30 张手机原图，清单、出处、许可和 SHA-256 在 `tools/wm_photos.json`：24 张来自 Google 的 HDR+ 连拍数据集，6 张来自维基共享资源。800 万到 5000 万像素。有白天、黄昏、夜景、室内暗处、人像、文字、天空、白墙、花丛、远景。照片只下载到本机，不进 Git。

**不是作者手机拍的。** 作者的照片到了以后要再跑一遍。

### 定强度

| 强度 | 平均 PSNR | 最差一张 | 表 |
|---|---|---|---|
| 0.2256 | 48.0 dB（估算） | 43.1 dB（估算） | 没跑：最差一张低于 45 dB |
| **0.175** | **49.3 dB** | **45.1 dB** | **全部 30 / 30** |
| 0.12 | 51.9 dB | 48.0 dB | 仍然达标（最少的一行 28 / 30） |
| 0.08 | 54.9 dB | 50.8 dB | 不达标（缩到 1080 只剩 15 / 30） |

- 计划要“平均 48 dB”，又要“最差一张不低于 45 dB”。在这 30 张上两条不能同时满足：同一个强度，花丛比白墙低 8 dB。**取了 0.175**：最差一张刚好过 45 dB，平均比要求的还好 1.3 dB。已写进 `tools/ocam_ref.py` 的 `STRENGTH`。
- 强度降到 0.12 表还过，说明 0.175 离“读不出来”有不小的距离。
- JND 的两种算法（在原尺寸上算、在缩小图上算）抗压缩差不多，纠错之前错的位数平均 0.7 对 0.4（256 位里）。但同样的平均画质下，缩小图上算的最差一张只有 44.4 dB。**保留在原尺寸上算**，和参考代码一致。
- `sigma` 13、渐弱 10 没有动。

### F3-1：表（强度 0.175）

| 情况 | 读法 | 要求 | 结果 |
|---|---|---|---|
| 不处理 | 直接读 | 30 | 30 |
| JPEG 75 | 直接读 | 29 | 30 |
| 长边缩到 2048，JPEG 75 | 直接读 | 29 | 30 |
| 长边缩到 1280，JPEG 75 | 直接读 | 28 | 30 |
| 长边缩到 1080，JPEG 70 | 直接读 | 27 | 30 |
| 只剩四分之一画面，JPEG 75 | 和原图比 | 28 | 30 |
| 用公开的 Pixel Seal 再盖一次 | 和原图比 | 28 | 30 |
| 换一把恢复密钥 | 直接读 | 0 | 0 |

最差一张的亮度 PSNR：45.14 dB（要求不低于 45）。纠错之前错的位数，最难的一行（缩到 1080）平均 0.7、最多 4；纠错码能纠 18 位以上。

还原用的补丁平均 0.25 MB，最大 0.73 MB（5000 万像素那张）。读一次约 1.3 秒。

### F3-3：没有密钥读不出来

- 换一把恢复密钥：30 张全部读不出。
- 不用密码本、直接读：按位准确率平均 49.6%（整张图）和 50.3%（16 块相加），要求在 45% 到 55% 之间。

### F3-4：对比图

5 组在 `.local/wm/compare/`：花丛（PSNR 最低）、白墙、人像、夜景、黄昏的天空。每组一张对比图（不缩放的局部，上排原图，下排有水印）和两张完整的 JPEG。**等作者看。**

CC 自己看过白墙和天空的对比图，看不出差别。把改动放大 40 倍能看到 4×4 的格子线，那是块和块之间特意留的空，原图上看不到。

### `tools/models.py`

下载模型的脚本。随机测试 60 组：源头的内容差一个位、短一个字节、长一个字节、文件不在，都不会留下文件；本来就有的坏文件 `check` 认得出；文件名想跑到文件夹外面的拒绝。故意改坏 7 处：发现 5 处，另外 2 处是重复的检查（大小和哈希查了两遍），去掉一个结果不变。

## 没测的

- 第 1 步的微信和 Instagram 两行：要作者给样本（`testdata/phone/` 里 `wechat-`、`ins-` 开头的）。
- 第 1 步用作者手机的照片再跑一遍：要作者给照片。

- F26-2：要推送。
- 界面对照 `design/`：第 0 步没有新界面，只改了一个底色。
- 手机上的任何项目：第 0 步不用手机。
