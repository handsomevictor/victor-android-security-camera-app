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

13. **上游的名字不只在应用名一处。**
    上游清单里的 `CameraLauncher` 入口自己写了 `android:label="@string/app_name"`。只盖应用名的话，别的 App 调相机时选择框里还是显示上游的名字。清单里每一处 `@string/app_name` 都要盖；`FlavorTest` 会把所有入口的名字查一遍。

14. **`upstream.py hooks` 原来有盲区。**
    它比较时会先去掉行尾带 `// OCAM 编号` 的行，而且对所有文件都这样做。于是在 `.java`、`strings.xml`、根目录的 `build.gradle.kts` 里加一行并写上这个记号，它照样说“一行没动”。现在只有能插接口的文件（`app/src/main` 下的 `.kt` 和 `settings.gradle.kts`）才去掉这种行。

## 测试

10. **随机测试也可能漏掉“差 1”的错。**
    “补丁的大数标记差 1”这个故意改坏的地方，原来只有碰巧抽到边界值才会被发现，17 处里漏了 1 处。现在那条规则每次都把一个值放在 127/128 的边界上。写随机测试时，边界值要明着放进去，不能只靠运气。后来“段长多 1”也漏过一次，同样的原因：只有碰巧抽到 65524 字节以上的数据才会发现。现在每次都放一段刚好装满和多 1 个字节的。

11. **测试自己也要考一考。**
    新写的测试第一次就全过，不能说明它有用。`tools/test_upstream.py` 和 `tools/test_web.py` 写完以后，各故意改坏 5 处，确认每一处都被发现，才算数。

15. **上游的测试在本机模拟器上不是全过的，先对照再下结论。**
    136 条里有 5 条不过。把原样的上游编出来装进同一台模拟器跑一遍，同样不过，才能说“不是我们的问题”。做法和登记的规矩见 `docs/TESTS.md` 的 F1-1 和 `tools/emu_baseline.json`。电脑很忙的时候，等动画、等录像的测试最容易超时。

16. **靠概率的规则，样本要够大。**
    “恢复密钥抄错一个字符几乎都能发现”原来每次只看一把密钥（约 800 种抄错，平均漏 0.2 个，上限 3 个），好代码也有万分之几的机会被冤枉，跑得多了就会偶尔红一次。现在一次看 8 把，上限按千分之二算，冤枉的机会不到一亿分之一，抓错的能力反而更强。

17. **断言不能比标题松。**
    水印位置那条标题写“不超过 40 米”，断言却放到了两格（赤道上约 76 米），错一格的 bug 抓不到。现在按真实的精度写：解出来的是格子的中心，最多差半格。

18. **只测“应该绿”不够，还要测“应该红”。**
    `upstream.py hooks` 原来只有通过的测试。现在 `test_upstream.py` 把上游的文件和我们的布局弄坏 11 种，每一种都必须变红。

19. **测试留下的临时文件夹会越积越多。**
    几百个 `tmp…` 文件夹，几十 MB。`tools/test.py` 现在每次用 `.local/tmp/` 里自己的一个文件夹，跑完删掉。模拟器那一步不换临时目录：它在里面放套接字，路径太长会连不上。

## 护栏

12. **护栏会拦下带 `adb` 字样的内联脚本，`rm` 要写明路径。**
    这是对的，不要绕。改这类文件用编辑工具；删除时把路径直接写出来，不用变量。

20. **改护栏要先在副本上测。**
    护栏一旦改出错，所有命令和编辑都会被它拦住，只能请作者手动修。做法：拷到 `.local/` 里改，`OCAM_GUARD=副本的路径 uv run tools/test_tools.py` 全过，再用编辑工具整个换上去（弹窗问作者一次），最后 `diff` 确认和测过的副本一字不差。

21. **护栏拦的是写得出来的命令，不是沙箱。**
    2026-12-25 补上的：Gradle 任务的缩写和大小写（`cAT`、`Installocamdebug`）、`sh ./gradlew 任务`、`java -jar gradle-wrapper.jar`；用命令行改、删、挪护栏自己的文件；`.claude/settings.local.json`（它能把钩子整个关掉）；`sdkmanager`。
    拦不到、只能靠守规矩的：先把脚本写进文件再运行；`xargs rm` 这类从管道里拿文件名的；`git reset --hard`、`git stash`、`git apply` 把护栏换回旧版本。碰到这些情况不要做，护栏没拦不等于可以。
    Gradle 的安装任务即使漏过去，也只看得见我们自己的模拟器：环境变量让我们的 adb 服务不看 USB、不连别的模拟器。这是第二道保险，所以这些变量不能动。

22. **`tools/phone.py` 在电脑上没有 adb 服务时会在默认端口开一个，这是有意的。**
    它要和别的项目共用同一个服务才不会把手机占住。只在作者点了同意以后才会走到这一步，用的是电脑原来的环境，不带我们那几个变量。
