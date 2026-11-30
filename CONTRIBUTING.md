# 参与开发

连镜是一个个人维护的开源项目（Apache-2.0）。欢迎报问题、提 PR、补机型兼容记录。相机协议没有公开文档，所以这个项目对「证据」的要求比一般 Android 项目高：任何协议常量、枚举值、超时数值，都要能说清依据。

## 三种参与方式

1. **只报问题**：用 `.github/ISSUE_TEMPLATE/bug_report.yml`，写清机型、固件、Android 版本、连接方式与复现步骤。
2. **提代码（推荐）**：Fork 仓库 → 在分支上改 → 发 PR。你不需要仓库写权限。
3. **长期一起开发**：由维护者加为 Collaborator，或把仓库放进 Organization 后用 Team 管理权限。

---

## 在 GitHub 上怎么让别人一起改

不需要额外发一份「共同开发申请」，GitHub 本身就是协作入口。按目的选一种：

### A. 公开仓库 + Fork + PR（默认，最安全）

任何人都可以：

1. 点仓库右上角 **Fork**，fork 到自己账号；
2. clone 自己那份，改完 push 到自己的分支；
3. 回到原仓库点 **Compare & pull request**，填 PR 模板。

维护者只需要评审与合并，不用给写权限。适合大多数贡献者。

### B. 邀请为协作者（适合熟人、长期维护者）

仓库 **Settings → Collaborators → Add people**，输入对方 GitHub 用户名，选 `Write`（可推分支、不能改仓库设置）或 `Maintain`。对方接受邀请后即可直接推分支。

> 不要给 `Admin`，也不要直接把 `main` 的写权限交给不熟悉的人。所有改动仍然走 PR。

### C. 转成 Organization（人多之后）

仓库 **Settings → Transfer ownership** 转到组织，再建 Team：`maintainers`（Maintain）、`contributors`（Write）、`testers`（Read + Issues）。按 Team 授权比逐个加人好管理。

### D. 建议同时打开的保护

**Settings → Branches → Add branch ruleset**（或 Branch protection rule），目标 `main`：

- Require a pull request before merging；
- Require approvals：1（人多了改 2）；
- Dismiss stale approvals；
- Require conversation resolution；
- 不允许 force push、不允许删除分支。

**Settings → General → Features**：打开 **Issues** 与 **Discussions**。Discussions 用来放「这台机型能不能用」「求某机型日志」这类非 bug 话题，避免 Issue 区被淹没。

**Actions 权限**：fork 来的 PR 默认不能自动跑 workflow，需要维护者在 **Actions** 页点一次 Approve。这是 GitHub 的安全设计，不是失败。

---

## 本地开发环境

- JDK 21（Gradle 8.11.1 wrapper 已带，不需要另装 Gradle）
- Android SDK：`compileSdk 35`、`minSdk 29`、`targetSdk 34`
- 构建工具：Android Studio 或命令行均可

第一次跑：

```bash
git clone https://github.com/4647luo/lianjing.git
cd lianjing
./gradlew assembleDebug          # Windows: .\gradlew.bat assembleDebug
```

Debug 包不需要签名配置。`assembleRelease` 需要本机 `signing/` 目录（在仓库之外，见 `release-secret-safety` 规范）；贡献者一般不用出正式包，维护者发版时会打。

装到手机：

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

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

先读 `docs/architecture.md`、`docs/LOGGING.md` 与 `docs/反馈与诊断日志.md`，再动连接层。

---

## 改动约定

- PTP 事务必须串行；不要新增并发发命令的路径。
- 校验包长、事务号、响应码；超时要能区分「网络不通 / 机身忙 / 会话槽没回收」。
- 机型或固件相关行为，未在真机复现前标为 experimental，并在 PR 里写清验证范围。
- 新增诊断日志要有固定标签、有长度上限，不打印完整 JPEG/RAW，不打印 Wi-Fi 口令。
- 解析器、包编解码改动要补单元测试（`conn-core` 风格的纯函数测试优先）。
- 不提交相机日志、照片、签名文件、`local.properties`、APK、个人测试数据。
- 不用「调大超时」掩盖问题；先定位是哪一层慢。
- 保持 Nikon 商标的描述性用法，不把项目包装成尼康官方应用。

---

## 真机验证

PR 里至少写清：

- 机型与固件（例如 `Z 6_2 / V1.70`）
- Android 版本与手机型号
- 连接方式（AP / STA / USB / 蓝牙）
- 复现步骤与修改前后的现象
- 相关日志标签与时间窗（不要贴全量）
- 涉及参数写入时，给出「写入后回读」的结果

只验证了一台机，就写「仅 Z50II 验证」；没有真机，就写「未验证，仅编译通过」。不要把「编译通过」写成「已修复」。

---

## PR 流程

1. 从 `main` 拉分支：`fix/ap-first-connect`、`feat/iso-auto`、`docs/ai-guide`。
2. 一个 PR 只做一件事；不要同时改连接、UI 与文案。
3. 提交信息用 `feat:` / `fix:` / `docs:` / `chore:` 前缀，正文写「为什么」而不是「改了哪些行」。
4. 填 `.github/PULL_REQUEST_TEMPLATE.md` 的清单。
5. 等评审；有分歧就在 PR 里讨论，不要在聊天工具里定方案。
6. 合并用 Squash，保持 `main` 历史可读。

---

## 用 AI 一起改

这个项目已经有一份专门的操作手册：[docs/AI-协作开发.md](docs/AI-协作开发.md)。

它包含：给 AI 的上下文模板、五类提示词、必须遵守的硬约束（不编造协议常量、不删诊断、不并发发命令）、编译与真机验证命令、日志标签速查、AI 产出评审清单。

最短版本：**让 AI 先读代码并列出假设，再最小改动；必须编译；必须给真机验证步骤；协议编码没有证据就不许编。**

---

## 版本与发布

- `versionCode` / `versionName` 由维护者统一修改，贡献者不要动。
- 发版走 tag + GitHub Actions（`.github/workflows/release.yml`），Release 资产只放 APK。
- 签名密钥、口令、源码 zip 一律不进仓库、Release 与网盘。
- 发版前检查清单见 `docs/release-checklist.md`。

---

## 许可

本项目使用 Apache-2.0。除非贡献者另有明确说明，提交 PR 即表示同意按该许可分发你的贡献（与许可证第 5 节一致）。
