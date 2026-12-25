# 踩过的坑

每条写三样：现象、原因、现在怎么做。新的加在最后。

## 工具和环境

1. **系统镜像的包名是 `android-37.0`，不是 `android-37`。**
   Android 17 的平台和镜像都带小版本号。包名只写在 `tools/toolchain.json` 一处，`tools/emu.py` 从那里读，不要在别的地方再写一遍。

2. **`sdkmanager` 现在只是新的 `android` 命令的外壳，而 `android` 命令默认向 Google 上报使用情况。**
   第一次安装时它打印了一段“会收集命令、子命令和选项”的提示。现在 `tools/setup_local.py` 直接调用 `android --no-metrics sdk install`，模拟器用 `-no-metrics` 启动。不要绕开脚本直接运行这些命令。

3. **ARM 的系统镜像另有一份许可：`android-sdk-arm-dbt-license`。**
   计划里原来写的是 `android-sdk-preview-license`，实际要的不是它。要装的包换了，许可也可能换，先看清是哪几份再请作者同意。

4. **JDK 25 的版本号后面带 `-LTS`。**
   `release` 文件里写的是 `25.0.5.1+2-LTS`，和下载页上的 `25.0.5.1+2` 不完全相同。检查“装没装”时只比开头。

5. **Hypothesis 会在当前文件夹建 `.hypothesis/`，里面带着这台电脑的绝对路径。**
   路径里可能有不能公开的词。现在用环境变量 `HYPOTHESIS_STORAGE_DIRECTORY` 把它指到 `.local/hypothesis`，`.hypothesis/` 也列进了只留本地的清单。

6. **模拟器报告“开机完成”以后，安装服务还要再等一会儿。**
   `sys.boot_completed` 已经是 1，马上装 App 仍会报 `device is still booting`。`tools/emu.py` 现在多等一步：`pm path android` 有结果才算开好。

7. **Gradle 缺什么会自己往 SDK 里装。**
   第一次编译时它自己装了 `platforms/android-37.0` 和 `build-tools/37.0.0`（许可已经接受过，所以没有再问）。装好以后把名字和版本补进 `tools/toolchain.json`，以后就固定了。

## 上游和风味

8. **上游在 `buildTypes` 里写死了 `app_name`，风味里改不动。**
   构建类型的资源优先级比风味高。所以应用名另起一个字符串 `ocam_name`，在 `app/src/ocam/AndroidManifest.xml` 里用 `tools:replace="android:label"` 盖过去。

9. **换图标不用动上游的 `mipmap-anydpi/ic_launcher.xml`。**
   它引用的是 `@drawable/ic_launcher_foreground` 和 `@color/ic_launcher_background`，在 `app/src/ocam/res/` 放同名的图和颜色就行。

## 测试

10. **随机测试也可能漏掉“差 1”的错。**
    “补丁的大数标记差 1”这个故意改坏的地方，原来只有碰巧抽到边界值才会被发现，17 处里漏了 1 处。现在那条规则每次都把一个值放在 127/128 的边界上。写随机测试时，边界值要明着放进去，不能只靠运气。

11. **测试自己也要考一考。**
    新写的测试第一次就全过，不能说明它有用。`tools/test_upstream.py` 和 `tools/test_web.py` 写完以后，各故意改坏 5 处，确认每一处都被发现，才算数。

## 护栏

12. **护栏会拦下带 `adb` 字样的内联脚本，`rm` 要写明路径。**
    这是对的，不要绕。改这类文件用编辑工具；删除时把路径直接写出来，不用变量。
