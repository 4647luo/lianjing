# 参与连镜开发

连镜（LensLink）是一个用 Kotlin + Jetpack Compose 写的尼康相机控制 App，Apache-2.0 许可。仓库公开，任何人都可以报问题、提 PR、补机型记录，不需要仓库写权限，也不需要先认识维护者。

先说清楚难点在哪：这个项目的门槛不在 Android 界面，而在尼康没有公开文档的 PTP/IP、蓝牙配对和参数编码。因此这里对「证据」的要求高于对代码风格的要求——任何属性号、枚举值、超时数值，都要能说清依据。没有依据的改动，即使编译通过也不会合并。

## 你可以参与的四件事

1. **报一个问题**：用 [Issue 模板](https://github.com/4647luo/lianjing/issues/new/choose)，写清机型、固件、Android 版本、连接方式和复现步骤。有诊断包更好（设置页可直接导出）。
2. **补一条机型记录**：不需要写代码。连上一台新机身，把型号、固件、能用的功能、失败的功能记进 Issue，维护者会整理进兼容表。
3. **改代码**：Fork 仓库，在自己的分支上改，发 PR。这是最主要的方式。
4. **写文档、整理日志、做翻译**：日志标签、复现步骤、README 和本文档都欢迎改。

## 第一次提 PR

1. 点仓库右上角 **Fork**，把仓库复制到你自己的账号下。
2. 克隆你那份：

   ```bash
   git clone https://github.com/<你的用户名>/lianjing.git
   cd lianjing
   ```

3. 从 `main` 拉一个语义明确的分支：`fix/ap-first-connect`、`feat/iso-auto`、`docs/log-tags`。
4. 改完先编译、再装到真机自测（命令见下文）。
5. push 到你的仓库，回到原仓库点 **Compare & pull request**，按模板填清单。

一个 PR 只做一件事。评审通常在一周内给出；超过七天没有回应，在 PR 里 @ 维护者一次即可，不用反复催。

## 本地开发环境

- JDK 21（Gradle 8.11.1 wrapper 已带，不必另装 Gradle）
- Android SDK：`compileSdk 35`、`minSdk 29`、`targetSdk 34`
- Android Studio 或命令行均可

```bash
./gradlew assembleDebug          # Windows: .\gradlew.bat assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug 包不需要签名配置。`assembleRelease` 要读本机 `signing/` 目录，那份配置不在仓库里，贡献者一般不需要出正式包。

## 代码地图

| 路径 | 负责什么 | 改动风险 |
| --- | --- | --- |
| `network/NikonPtpClient.kt` | PTP/IP 握手、会话、事件通道、事务队列 | 高，必须有真机日志 |
| `network/CameraHotspot.kt` / `CameraLanProbe.kt` / `CameraRouteResolver.kt` | 热点加入、网段探测、选路 | 高，容易踩机身单客户端槽 |
| `network/UsbPtpClient.kt` | USB PTP 容器与端点 | 中，需要 OTG 真机 |
| `ui/screens/connect/nikon/NikonViewModel.kt` | 属性表、枚举映射、写入与回读 | 高，错一个编码就会写坏参数 |
| `ui/douk/DoukState.kt` | 界面状态、连接编排、参数锁与提示 | 中高 |
| `ui/douk/ControlScreen.kt` / `PicCtrlPage.kt` / `PicCtrlTunePage.kt` | Compose 界面 | 中，可先用假数据 |
| `log/DoukLog.kt` | 有界日志 | 低，但不要删标签 |
| `docs/` | 架构、日志、诊断、发布清单 | 低 |

动连接层之前，先读 `docs/architecture.md`、`docs/LOGGING.md` 和 `docs/反馈与诊断日志.md`。

## 改动约定

- PTP 事务必须串行，不要新增并发发命令的路径。
- 校验包长、事务号、响应码；超时要能区分「网络不通 / 机身忙 / 会话槽没回收」。
- 机型或固件相关行为，未在真机复现前标为 experimental，并在 PR 里写清验证范围。
- 新增诊断日志要有固定标签和长度上限，不打印完整 JPEG/RAW，不打印 Wi-Fi 口令。
- 解析器、包编解码改动要补单元测试（纯函数测试优先）。
- 不提交相机日志、照片、签名文件、`local.properties`、APK、个人测试数据。
- 不用「调大超时」掩盖问题，先定位是哪一层慢。
- 保持 Nikon 商标的描述性用法，不把项目包装成尼康官方应用。

## 真机验证

PR 里至少写清：

- 机型与固件（例如 `Z 6_2 / V1.70`）
- Android 版本与手机型号
- 连接方式（AP / STA / USB / 蓝牙）
- 复现步骤与修改前后的现象
- 相关日志标签与时间窗（不要贴全量）
- 涉及参数写入时，给出「写入后回读」的结果

只验证了一台机，就写「仅 Z50II 验证」；没有真机，就写「未验证，仅编译通过」。不要把「编译通过」写成「已修复」。

## PR 流程

1. 从 `main` 拉分支，命名见上文。
2. 一个 PR 只做一件事；不要同时改连接、UI 与文案。
3. 提交信息用 `feat:` / `fix:` / `docs:` / `chore:` 前缀，正文写「为什么」而不是「改了哪些行」。
4. 填 `.github/PULL_REQUEST_TEMPLATE.md` 的清单。
5. 有分歧就在 PR 里讨论，结论也留在 PR 里。
6. 合并用 Squash，保持 `main` 历史可读。

## 用 AI 辅助开发

用 AI 写代码完全没问题，这里也有专门的操作手册：[docs/AI-协作开发.md](docs/AI-协作开发.md)。它包含给 AI 的上下文模板、五类提示词、必须遵守的硬约束、编译与验证命令、日志标签速查、产出评审清单。

最短版本：**先让 AI 读代码并列出假设，再最小改动；必须编译；必须给真机验证步骤；协议编码没有证据就不许编。**

## 版本与发布

- `versionCode` / `versionName` 由维护者统一修改，贡献者不要动。
- 发版走 tag + GitHub Actions（`.github/workflows/release.yml`），Release 资产只放 APK。
- 签名密钥、口令、源码 zip 一律不进仓库、Release 与网盘。
- 发版前检查清单见 `docs/release-checklist.md`。

## 许可

本项目使用 Apache-2.0。除非另有明确说明，提交 PR 即表示同意按该许可分发你的贡献（与许可证第 5 节一致）。
