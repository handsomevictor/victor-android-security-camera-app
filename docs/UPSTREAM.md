# 跟着上游更新的记录

上游是 [GrapheneOS Camera](https://github.com/GrapheneOS/Camera)。每次更新记一行：日期、版本、改了什么、动了哪些接口。做法见 `PLAN.md` 的 F23。

| 日期 | 版本 | 说明 |
|---|---|---|
| 2026-12-25 | 95 | 第一次接上。版本标签的签名验过，是 GrapheneOS 签的。上游的自动任务（`.github/`）删掉了。接口 0 个，上游的文件一行没动。 |

## 现在的状态

- 基于版本 95，这也是上游最新的正式版本。
- 上游另有 5 个提交还没发布，等它发布再跟。
- 我们盖过上游的文件：`res/layout/activity_main.xml`（目前只改了底色，用来验证“同名文件盖过上游”这个办法）、`res/drawable/ic_launcher_foreground.xml`、`res/values/ic_launcher_background.xml`。
- 清单里盖过的：应用名，和 `CameraLauncher` 入口的名字（上游在这两处用了 `@string/app_name`）。更新上游以后，看它有没有新加用到 `@string/app_name` 的地方。
