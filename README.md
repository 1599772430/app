# ZeroClear 消零助手

面向 Redmi K60 的 Android 原生实时消零指导工具。

- 当前完整源码：`ZeroClear_RedmiK60_快捷构建版.zip`（解压后为 `ZeroClear_Android/`）。
- 可直接安装的成品：`ZeroClear-v1.0.0.apk`（与 Actions 的 `ZeroClear-APK` Artifact 使用同一固定签名，版本号 `1.0.0`，包名 `com.zeroclear.app`）。旧版 GPT 构建若提示签名不一致，请先卸载旧版再安装。
- 自动编译：GitHub Actions → `Build ZeroClear APK` → 最新运行 → Artifact `ZeroClear-APK`，下载 zip 后安装其中的 `app-release.apk`。源码包带有自用签名密钥，本地和每次 Actions 构建的 APK 签名一致，可覆盖安装后续版本。
- 核心流程：一键授权 → MediaProjection 前台录屏（75% 分辨率）→ 只锁定中间大号当前目标 → 底部 2×4 大号牌面识别（小号使用次数不读取）→ 全局求解 → 可交互悬浮窗直接操作 → 画面变化自动重算。
- 悬浮窗支持拖动、点 `↔` 切换小/中/大三档尺寸（默认小尺寸）、收起/展开、完成一步、暂停/恢复识别、立即识别、查看完整计划、打开核对/修改页；从悬浮窗进入编辑页时悬浮窗自动隐藏，离开 App 时自动恢复。
- 红蓝正负按相对颜色通道判断，不依赖固定亮度；实测原图亮度降到 55%、彩度降到 25% 仍可正确识别。
- 资源控制：默认扫描间隔 1200ms，稳定后放宽至 1600ms，应用自身界面在前台时暂停 OCR；无截图磁盘缓存；历史最多 30 条、完成记录最多 100 条并及时回收位图。
- 详细说明、构建方法和已验证项见源码包内 `ZeroClear_Android/README.md`。

所有识别、规划与历史记录只在本机处理，应用不申请网络权限。
