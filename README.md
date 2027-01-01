# ZeroClear 消零助手

面向 **Redmi K60** 的 Android 原生实时消零指导应用。打开游戏后，应用通过 MediaProjection 持续读取屏幕，自动锁定中间的大号当前目标，识别底部 2×4 数字牌，计算清零组合，并在可拖动的悬浮窗里直接给出下一步操作。

- **包名**：`com.zeroclear.app`
- **版本**：`1.0.0`（versionCode 5）
- **系统**：Android 8.0+（API 26），目标 SDK 35
- **开发语言**：Kotlin
- **最新构建**：GitHub Actions → `Build ZeroClear APK` → Artifact `ZeroClear-APK`

> 如果手机里装过早期 GPT 版（签名不同），请先卸载旧版，再安装本仓库构建出的 Release APK。

## 作者与致谢

- **作者 / 维护**：1599772430
- **最初原型**：ChatGPT（消零规则整理、第一版 Android 原型）
- **v1.0 重构、真机识别验证与发布**：DeepSeek（游戏画面识别方案、全局求解器、可交互悬浮窗、手动修正、历史记录、资源控制与自动化构建）

本项目由人机协作完成；README 与仓库 About 中的署名为贡献记录。AI 助手没有独立 GitHub 账号，因此以“协作 / 致谢”形式署名。

## 当前功能

### 1. 实时屏幕识别

- 使用 `MediaProjection` + 前台服务 + `ImageReader` 持续捕获屏幕，切换到游戏后仍能工作。
- **自动模式只锁定中间最大号的当前目标**；上方待消小球队列、倒计时和说明文字不会进入识别结果。
- 底部 2×4 牌面按真实网格裁切，通过局部对比度自适应提取数字字形，去掉牌框、光晕和小徽标，再把三行干净数字送入 ML Kit OCR。
- **右下角小号“使用次数”完全不读取、不计算**，不会因为徽标误读干扰方案。
- 正负判断依据实际牌面的颜色：紫红/红色为负数，蓝色为正数。算法比较红-绿与蓝-绿的相对通道优势，不依赖固定亮度或饱和度；截图亮度降到 55%、彩度降到 25% 时仍实测正确。
- 同组目标和牌面连续出现 `stableFrames` 帧后才替换当前数据，避免瞬间误识别清空目标；游戏画面变化后自动重新规划。
- 识别页可查看当前锁定结果，并可手动修正。

### 2. 全局消零规划

- 综合当前所有目标和全部可用数字牌，在多个目标之间联合分配可用数字。
- 目标优先级：**最大化可清零目标数 → 用牌更少 → 消耗更合理**。
- 支持正负数混合组合（例如 `+37 + (-22) + 11 = +26`）。
- 自动模式通常只有中间一个当前目标；手动输入多个目标时会执行完整联合规划。
- 求解释例：当前目标 `-31` → 使用 `+31 ×1`，结果 `0`。

### 3. 可操作悬浮窗

- 基于系统悬浮窗权限 `SYSTEM_ALERT_WINDOW`，显示在游戏上方。
- **真实接收按钮点击**，不是只显示文字的静态窗口。
- 支持拖动、点 `↔` 切换小/中/大三档尺寸（默认小尺寸）、`▾` 收起、`▸` 展开、`×` 隐藏。
- 显示当前目标、本步需要使用的数字牌、结果 `0`、待处理/已完成数量。
- 支持“完成这一步”“暂停/恢复识别”“立即识别”“查看完整计划”“核对/修改”。
- 从悬浮窗进入核对/修改页时悬浮窗自动隐藏，离开 App 返回游戏时自动恢复。
- 只有悬浮窗自身区域拦截触摸，面板以外的位置仍可正常点击游戏。

### 4. 手动输入与修正

- 负数可用项填 `42` 自动记为 `-42`；负数目标填 `44` 自动记为 `-44`。
- 所有输入框不预填充示例数字，支持空格、换行、中文逗号、英文逗号分隔和批量粘贴。
- 应用修改后进入手动数据模式，后续 OCR 帧不会覆盖输入；点“恢复自动识别”重新同步。
- 支持“清空全部”。

### 5. 历史记录

- 自动保存每次规划快照，最多保留 30 条；包含时间、来源、目标、用牌组合、覆盖数量和累计完成数。

## 界面

- 深色科技风格；负数使用紫红底白字，正数使用蓝底白字。
- 首页：一键开始、权限状态、三步引导、悬浮窗状态、识别区域设置。
- 识别页：实时目标/牌面、手动修正。
- 方案页：全局覆盖情况、当前步骤、完整计划、已完成记录。
- 历史页：规划快照与清空历史。
- 悬浮指导面板：见上文。

## 直接使用

1. 从 GitHub Actions 最新成功运行的 `ZeroClear-APK` Artifact 下载 zip，解压得到 `app-release.apk` 并安装。
2. 打开 ZeroClear，点“一键开始实时指导”。
3. 按系统提示允许“显示在其他应用上层”，返回后允许一次“屏幕录制”。
4. 悬浮窗出现后，切到消零小游戏。
5. 按悬浮窗显示的数字牌在游戏中点击；目标或牌面变化后自动重算。
6. 也可以点悬浮窗里的“完成这一步”立即记为完成并重算，点“暂停识别”暂停读取，点“立即识别”强制刷新当前帧。

悬浮窗提供操作指导，不会自动点击游戏。所有识别、计算、历史记录均在本机完成，应用不申请网络权限。

## 工程结构

```text
.
├── .github/workflows/build-apk.yml   # GitHub Actions：测试 + Release 构建 + Artifact
├── app/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── java/com/zeroclear/app/
│       │   │   ├── MainActivity.kt
│       │   │   ├── CaptureService.kt
│       │   │   ├── BoardOcrEngine.kt
│       │   │   ├── ScreenNumberParser.kt
│       │   │   ├── GlobalSolver.kt
│       │   │   ├── ZeroClearStore.kt
│       │   │   ├── OverlayService.kt
│       │   │   └── ...
│       │   └── res/
│       └── test/java/com/zeroclear/app/
│           ├── GlobalSolverTest.kt
│           └── BoardParserTest.kt
├── keystore/zeroclear.jks             # 自用固定签名密钥
├── docs/DEVELOPMENT.md                # 开发细节、边界与验证记录
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
└── README.md
```

## 构建

本地需要 JDK 17、Android SDK Platform 35、Build-Tools 35/34、Gradle 8.9：

```bash
gradle --no-daemon testDebugUnitTest assembleRelease
```

输出 APK：`app/build/outputs/apk/release/app-release.apk`。

GitHub Actions 会自动安装 JDK 17 和 Gradle 8.9，执行 `testDebugUnitTest assembleRelease`，然后上传：

- `ZeroClear-APK`：已签名 Release APK
- `ZeroClear-test-reports`：单元测试报告

## 签名

`keystore/zeroclear.jks` 是自用固定签名密钥，密码写在 `app/build.gradle.kts` 中，目的是让本地和每次 Actions 构建出的 APK 签名一致、可以覆盖安装后续版本。它是自用工具密钥，不应直接用于应用商店分发；公开仓库请改用 GitHub Secrets 保管。

## 验证记录

- 本地单元测试 16 项全部通过。
- GitHub Actions 成功运行并上传 APK Artifact。
- Redmi K60（23013RK75C，Android 13，1440×3200 / 560dpi）真机验证：
  - 当前目标 `-31` 被识别；八张牌依次识别为 `-22、+11、-16、+23、-12、+31、-44、+37`。
  - 目标切换到 `+38` 自动给出 `-22、-16`；切换到 `-26` 给出 `+37、-22、+11`。
  - 原图亮度 55%、彩度 25% 的变体仍正确区分正负。
  - 悬浮窗缩放、收起/展开、暂停/恢复、完成一步、完整计划、核对/修改入口均已实测。
  - Release APK 正常安装启动，无崩溃。

真机识别验证使用提供的游戏截图全屏回放及派生盘面完成；悬浮窗不自动点击游戏，因此没有代替用户实际完成一局游戏账号对局。详细说明和已知边界见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。
