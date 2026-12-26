# 等手机来测的

手机上的测试不阻塞开发。作者不在或者手机没连上，就记在这里，继续做下一步；手机来了一起测。用手机之前先问作者，用 `python3 tools/phone.py allow 分钟数`，用完 `done`。

## 现在等着的

### 第 2 步：自检（一次，约 10 分钟）

要做的：

1. `python3 tools/phone.py allow 15`，作者点同意。
2. `python3 tools/phone.py install`，装试用版（包名 `app.ocam.dev`，不碰手机里别的东西）。
3. 作者在手机上点桌面的“Original 自检”，再点“开始”。跑 25 张，大约 3 到 5 分钟，屏幕要亮着。
4. `python3 tools/phone.py report`，取回报告到 `.local/phone-reports/`；`python3 tools/phone.py done`。

拿到报告以后看两个数（`PLAN.md` 第 2 步）：

- 处理一张的中位时间不超过 10 秒，并且连续 20 张没有到 `SEVERE` 温控状态：保持用 CPU。
- 超过：换 NPU 再测一次。
- 还是超过：停下来和作者商量改成 8 块。

同时看：内存峰值不超过 1 GB（F2-6 的一半），5 张的还原和读水印全对。

模拟器上（同一台 Mac，4 核）是中位 5.8 秒、内存峰值 794 MB，只能说明流程是通的，手机的处理器不一样，要以手机为准。

### 以后几步会加进来的

- F2-6：连拍 10 张的总时间和 GrapheneOS 相机比（第 4 步接进相机以后）。
- `tools/emu_baseline.json` 里那 5 条管的功能：本机模拟器测不到，要在手机上补（见 `docs/TESTS.md` 的 F1-1）。

## 已经测过的

还没有。
