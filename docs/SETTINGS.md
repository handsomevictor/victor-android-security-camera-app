# 上游的每个设置，在新界面的哪里（F22-2）

上游有两处设置：拍照界面往下拉出来的面板（`app/src/main/res/layout/settings.xml`），和“更多设置”页（`more_settings.xml`）。新界面没有下拉面板，改成上滑出来的工具排（`design/DESIGN.md`）。下面两张表把上游这两个文件里每个能操作的控件都列出来，一项不缺。

上游加了新控件、这里没有登记时，`app/src/testOcam/java/app/ocam/ui/SettingsMapTest.kt` 会不过；所以更新上游以后先看这条测试。

做法都一样：上游的面板还在，只是从不显示，新界面的按钮去拨它里面的控件（`app/ocam/ui/Chrome.kt`），所以每项设置存在哪里、怎么生效都还是上游那一套。

## 下拉面板（settings.xml）

| 上游的控件 | 管什么 | 新界面里在哪里 |
|---|---|---|
| `flash_toggle_option` | 闪光灯：关、自动、开 | 左上角的闪光灯按钮（拍照时） |
| `torch_toggle_option` | 录像时的手电筒 | 左上角的同一个按钮（录像时） |
| `location_toggle` | 照片里记不记位置 | 工具排“位置”。位置只进加密的锁盒，EXIF 里不留，所以还要“安全”页里锁盒的“位置”也开着才会记：工具排显示的是两样都开；在工具排点“开”把两样都打开 |
| `aspect_ratio_toggle` | 画幅 4:3 或 16:9 | 工具排“画幅” |
| `grid_toggle_option` | 取景网格 | 工具排“网格” |
| `timer_spinner` | 定时拍摄 | 工具排“定时” |
| `video_quality_spinner` | 录像画质 | 工具排“画质”（录像时） |
| `include_audio_switch` | 录像带不带声音 | 工具排“声音”（录像时） |
| `enable_eis_switch` | 录像防抖 | 工具排“防抖”（录像时） |
| `wait_for_focus_lock_switch` | 等对好焦再拍 | “设置”页的“对焦和补光” |
| `focus_timeout_spinner` | 点按对焦保持多久 | “设置”页的“对焦和补光” |
| `self_illumination_switch` | 自拍补光（只有前置镜头能用） | “设置”页的“对焦和补光” |
| `more_settings` | 打开“更多设置”页 | 工具排“设置” |

不在这两个文件里、但也换了地方的两样：曝光补偿（上游是画面右边的竖条）在工具排“曝光”；变焦（上游是竖条）是画面下方的 1×、3、10 和双指捏合。

## “设置”页（more_settings.xml）

这一页还是上游的 `MoreSettings`，我们只换了样子（`app/src/ocam/res/layout/more_settings.xml`），每个控件的 id 和类型都没变。

| 上游的控件 | 管什么 | 新界面里在哪里 |
|---|---|---|
| `gyroscope_setting_switch` | 手机端平时给提示 | “设置”页的“通用”：水平提示 |
| `camera_sounds_switch` | 快门声和提示音 | “设置”页的“通用”：相机声音 |
| `zsl_setting_toggle` | 零延迟快门 | “设置”页的“照片”（手机支持才显示，和上游一样） |
| `save_image_as_preview_toggle` | 前置照片保持镜像 | “设置”页的“照片” |
| `photo_quality` | JPEG 质量 | “设置”页的“照片”：照片质量 |
| `highest_res_setting_toggle` | 用最高分辨率 | “设置”页的“照片” |
| `remove_exif_toggle` | 拍完清除 EXIF | 不显示。我们不用上游的清除：第一次启动就把它存成关，EXIF 由自己的白名单过滤（`PLAN.md` 6.2） |
| `save_video_as_preview_toggle` | 前置视频保持镜像 | “设置”页的“视频” |
| `storage_location_field` | 照片存到哪个文件夹 | “设置”页的“存储”：保存到 |
| `refresh_storage_location` | 改回默认文件夹 | 同一行右边的按钮 |

第 7 步会在这一页最下面加一行“更新”。
