# KnockDev.app —— 敲敲 iOS 的 macOS 辅助工具

轻量 SwiftUI 桌面 App，用 `xcrun devicectl` 通过有线 / 网络连接的实机，快捷完成：
**改角色人设、注入语言指纹样本、导出画像、启动指定页、截图、安装 App**。

> 设计原则：**只在设备上「放文件 + 一次性应用」**，不直接读写 iOS 的 SQLite（规避 WAL/触发器风险）。
> 与 iOS 侧的桥接约定见 `docs/knockdev-mac-桥接契约-v1.md`。

| 项目 | 值 |
|---|---|
| 目标设备 App | 敲敲 iOS，bundle id `com.xsbcjx.knockknock` |
| 最低系统 | macOS 14+ |
| 技术栈 | SwiftUI，**零第三方依赖**，SwiftPM + 脚本打包 `.app` |
| 产物 | `tools/KnockDev/dist/KnockDev.app`（ad-hoc 签名） |
| 只新增 | `tools/KnockDev/`，**不改 `ios/`、`shared/`** |

---

## 1. 目录结构

```
tools/KnockDev/
├── Package.swift                 # SwiftPM 清单（executable target，macOS 14）
├── build_app.sh                  # swift build -c release → 组装 .app → codesign -s -
├── Resources/Info.plist          # App 元信息（LSUIElement=false，前台 App）
├── Sources/KnockDev/
│   ├── KnockDevApp.swift         # @main；窗口；私有窗口快照钩子
│   ├── Core/
│   │   ├── ProcessRunner.swift   # 异步 Process 封装（超时 60s、stdout/stderr 并发读）
│   │   ├── Devicectl.swift       # xcrun devicectl 路径解析 + 全部子命令封装
│   │   └── Models.swift          # DeviceInfo / OperatorRecord / DevApplyResult 解析
│   ├── Services/
│   │   ├── Stores.swift          # LogStore / DeviceStore / OperatorStore（@MainActor）
│   │   └── KnockDevService.swift # 高层数据流：写临时 JSON→copy to→launch→copy from→解析
│   └── Views/                    # ContentView / Operators / Plf / QuickActions / Install / Log
├── docs/screenshots/             # 界面截图（构建验证证据）
└── dist/KnockDev.app             # 构建产物（.gitignore）
```

---

## 2. 构建

前置：安装 Xcode（或至少 Command Line Tools），`xcode-select -p` 指向有效 Developer 目录；
`swift --version` 可用；`xcrun -f devicectl` 能解析到路径（Xcode 15+ 自带）。

```bash
cd tools/KnockDev

# 方式 A：一键构建 .app（推荐）
./build_app.sh
# 产物：tools/KnockDev/dist/KnockDev.app

# 方式 B：只编译可执行文件
swift build -c release
```

`build_app.sh` 依次执行：

1. `swift build -c release`
2. 组装 `dist/KnockDev.app/Contents/{MacOS/KnockDev, Info.plist}`
3. `codesign -s - --deep --force dist/KnockDev.app`（ad-hoc 签名）

启动：

```bash
open "tools/KnockDev/dist/KnockDev.app"
```

> 本机未做公证（notarize），首次打开若被 Gatekeeper 拦截：右键 →「打开」，或在「系统设置 → 隐私与安全性」允许。

---

## 3. 连接实机

1. 数据线连接 iPhone/iPad；设备上点「信任此电脑」并输入密码。
2. 设备开启 **开发者模式**（设置 → 隐私与安全性 → 开发者模式），必要时重启。
3. 确认能看到设备：

```bash
xcrun devicectl list devices
```

App 启动后会自动枚举设备（`xcrun devicectl list devices --json-output <tmp>`），
在左侧「设备」区下拉选择并**记住上次选择**（`UserDefaults` 键 `KnockDev.lastDeviceUDID`）。
没有任何设备时，右侧显示「未连接设备」空态，所有动作按钮不可用并给出提示。

> 网络连接：设备与 Mac 同一局域网、已配对时，devicectl 亦可经网络访问（无需 USB）。

---

## 4. 界面结构

左侧导航 + 右侧详情，底部常驻可折叠「运行日志」面板（工具栏可切换显示）。

```
┌───────────────┬───────────────────────────────────────────────┐
│ 设备           │  详情页顶栏：设备名 · 型号 · iOS · UDID · 状态   │
│ [下拉选择设备] │───────────────────────────────────────────────│
│ UDID/状态      │                                               │
│───────────────│   角色人设 / 语言指纹 / 快捷动作 / 安装 App     │
│ ● 角色人设     │                                               │
│ ● 语言指纹     │                                               │
│ ● 快捷动作     │                                               │
│ ● 安装 App     │                                               │
│ ● 运行日志     │                                               │
├───────────────┴───────────────────────────────────────────────┤
│ 运行日志（INFO/OK/WARN/ERR/CMD，时间戳，复制/清空/自动滚动）      │
└───────────────────────────────────────────────────────────────┘
```

截图（构建验证）：

| 空态（无设备） | 角色人设 + 已选设备 |
|---|---|
| ![空态](docs/screenshots/01-empty-state.png) | ![角色](docs/screenshots/02-operators-device.png) |

| 语言指纹 | 快捷动作 | 安装 |
|---|---|---|
| ![指纹](docs/screenshots/03-plf.png) | ![快捷](docs/screenshots/04-quick-actions.png) | ![安装](docs/screenshots/05-install.png) |

### 4.1 设备面板
- 显示设备名下拉、UDID、型号 / iOS 版本 / 配对状态、绿点「可连接」/橙点「当前不可用」。
- 「刷新」重新枚举。

### 4.2 角色人设
- **拉取全量**：读取设备当前全部角色 → 左侧列表 + 右侧编辑表单。
- 编辑字段：名称、描述、私聊人设 `privatePrompt`、群聊人设 `groupPrompt`，以及 title / userRelation / gender / activity / location / emotion。
- **推送并应用**（二次确认）：写 `operators.json` → 放到 inbox → 触发 `--dev-apply` → 拉回结果并展示「更新/跳过/错误」。
- **导出角色备份**：先 `--dev-export-operators` 拉全量，再另存为本地 JSON 备份（写操作前建议先备份）。
- 不触碰 intimacy / memoryInjection（避免覆盖用户数据）。

### 4.3 语言指纹
- 编辑器默认给出 `plf_samples.json` v1 模板；可「选择文件」载入或直接粘贴。
- **校验 JSON**：本地校验顶层对象与 `bundles` 数量。
- **推送并应用**：写 `plf_samples.json` → inbox → `--dev-apply` → 展示 `inserted / bundles`。
- **导出画像**：`--dev-export-plf` → 拉 `out/plf_export.json`，右侧原样展示并可保存。

### 4.4 快捷动作
- 预设启动参数一键拉起：`--plf-settings` / `--automation-settings` / `--automation-diagnostics` / `--tab chat`。
- 「指定角色会话」：输入角色 id（如 `zzz008`）→ `--plf-open-operator <id>`。
- **截图**：`devicectl device capture screenshot` 获取后在窗口内预览，可另存 PNG。
- **拉取最近结果**：拉 `out/dev_apply_result.json` 展示最近一次应用结果。

### 4.5 安装 App
- 选择本地 `.app` → 二次确认 → `devicectl device install app`。安装后不会自动运行。

### 4.6 运行日志
- 每条命令（CMD）、成功（OK）、警告（WARN）、错误（ERR，含 stderr 摘要）都进日志；支持复制、清空、自动滚动。
- **不记录任何 API Key**；UDID 属于设备标识，按契约允许保留。

---

## 5. 每个动作对应的 devicectl 命令

所有命令经 `xcrun -f devicectl` 解析出的**绝对路径**直接执行（失败回退 `/usr/bin/xcrun devicectl`），
异步执行、**60s 超时**、失败时展示 stderr 摘要。`<DEV>` 为设备 UDID（无则用 identifier UUID）。

| 功能 | 命令 |
|---|---|
| 枚举设备 | `xcrun devicectl list devices --json-output <tmp.json>` |
| 推文件到 inbox | `xcrun devicectl device copy to --device <DEV> --domain-type appDataContainer --domain-identifier com.xsbcjx.knockknock --source <本地文件> --destination Documents/KnockDev/inbox/<name>` |
| 从 out 拉文件 | `xcrun devicectl device copy from --device <DEV> --domain-type appDataContainer --domain-identifier com.xsbcjx.knockknock --source Documents/KnockDev/out/<name> --destination <本地文件>` |
| 触发应用 | `xcrun devicectl device process launch --device <DEV> com.xsbcjx.knockknock -- --dev-apply` |
| 导出角色全量 | `xcrun devicectl device process launch --device <DEV> com.xsbcjx.knockknock -- --dev-export-operators` |
| 导出语言画像 | `xcrun devicectl device process launch --device <DEV> com.xsbcjx.knockknock -- --dev-export-plf` |
| 启动到个人语言指纹页 | `... -- --plf-settings` |
| 启动到自动内容设置 | `... -- --automation-settings` |
| 启动到计划诊断 | `... -- --automation-diagnostics` |
| 启动并打开某角色会话 | `... -- --plf-open-operator <id>` |
| 截图 | `xcrun devicectl device capture screenshot --device <DEV> --destination <shot.png>` |
| 安装 App | `xcrun devicectl device install app --device <DEV> <path/to/App.app>` |

> 说明：`process launch` 后面用 `--` 分隔，避免 `--dev-apply` 等被 devicectl 自身解析为选项。

---

## 6. 数据流（以「推送角色人设」为例）

```
本地编辑 OperatorRecord[]
   │  JSONSerialization 写临时文件 operators.json（≤8MB）
   ▼
xcrun devicectl device copy to … --destination Documents/KnockDev/inbox/operators.json
   │
   ▼
xcrun devicectl device process launch … com.xsbcjx.knockknock -- --dev-apply
   │  iOS 读取 inbox → 应用 → 写 out/dev_apply_result.json
   ▼
xcrun devicectl device copy from … --source Documents/KnockDev/out/dev_apply_result.json
   │  （App 侧轮询，最多约 20s；首次前等 1.5s）
   ▼
解析 DevApplyResult → 结果条 + 日志（updated / skipped / plfSamples / errors）
```

### 契约文件格式（iOS 侧 DevInboxBridge 读取）

`operators.json`
```json
{ "version": 1, "operators": [
  { "id": "zzz010", "name": "星徽·比利", "title": "", "description": "…",
    "privatePrompt": "…", "groupPrompt": "…", "userRelation": "…",
    "gender": "男", "activity": "休息", "location": "宿舍", "emotion": "平静" }
]}
```

`plf_samples.json`
```json
{ "version": 1, "bundles": [
  { "operatorId": "zzz043", "source": "official_dialog", "scene": "daily", "texts": ["…"] }
]}
```

`out/dev_apply_result.json`
```json
{ "ok": true, "appliedAt": 1765…,
  "operators": { "updated": 3, "skipped": ["zzz999"] },
  "plfSamples": { "inserted": 5250, "bundles": 63 },
  "negatives": { "added": 2 }, "errors": [] }
```

---

## 7. 故障排查

| 现象 | 排查 / 处理 |
|---|---|
| 侧栏显示「未连接设备」 | 数据线连接并「信任此电脑」；开启开发者模式；`xcrun devicectl list devices` 能否列出；必要时 `sudo pkill -f remoted` 后重插。 |
| 设备显示「当前不可用」 | 设备锁定 / 息屏 / USB 断连；解锁设备、重新连接。网络设备请确认同网段且已配对。 |
| `copy to` 失败：domain/appDataContainer | 确认 bundle id `com.xsbcjx.knockknock` 已安装且至少启动过一次（容器已创建）。 |
| 应用后拉不到 `dev_apply_result.json` | iOS 端需为 **DEBUG 构建**（`--dev-*` 仅在 DEBUG 生效）且实现 `DevInboxBridge`；确认 inbox 目录存在；稍后重试。 |
| 结果可能是上一次的 | `--dev-apply` 只在启动时读取 inbox。若 App 已在运行，先手动退出 App 再操作；本工具已先等 1.5s 并轮询，仍异常可重试。 |
| `process launch` 报参数非法 | 已用 `--` 分隔启动参数；如自行改命令请保留 `--`。 |
| 打包后打不开（Gatekeeper） | 右键「打开」；或 `xattr -dr com.apple.quarantine dist/KnockDev.app`。 |
| `swift build` 找不到 SDK | `xcode-select -p` 指向完整 Xcode；或 `sudo xcode-select -s /Applications/Xcode.app`。 |

### 调试/自检环境变量（可选）

| 变量 | 作用 |
|---|---|
| `KNOCKDEV_FORCE_NO_DEVICES=1` | 强制无设备空态（用于验证「未连接设备」界面，不发命令）。 |
| `KNOCKDEV_INITIAL_TAB=operators\|plf\|quick\|install\|logs` | 启动时直接打开指定页。 |
| `KNOCKDEV_SNAPSHOT_PATH=/tmp/x.png` | 2.5s 后把**本 App 自己的窗口**渲染成 PNG 并退出（不截取系统桌面，供无人值守验证）。 |

---

## 8. 隐私与安全

- **不记录任何 API Key**；日志只含命令、路径、设备标识（UDID）、状态与错误摘要。
- **不直接读写 iOS 数据库**：只经 `copy to/from` 交换文件与启动参数。
- 写操作（推送人设、推送指纹、安装）均有**二次确认**；人设推送不涉及 intimacy / memoryInjection。
- 提供「导出角色备份」；建议任何写操作前先备份。
- 单文件上限 8MB（与契约一致）。

---

## 9. 验证情况（本次交付）

- ✅ `swift build -c release` 成功（无 error / 无 warning）。
- ✅ `./build_app.sh` 产出 `dist/KnockDev.app` 并 ad-hoc 签名成功（`codesign -dv` 显示 `Signature=adhoc`）。
- ✅ `.app` 可启动：
  - 无设备空态：以 `KNOCKDEV_FORCE_NO_DEVICES=1` 启动，显示「未连接设备」占位与提示，进程正常退出、无崩溃（见截图 01）。
  - 实机枚举：本机 `devicectl list devices` 枚举到 2 台设备，App 侧栏正确显示 `Chen 的 iphone 17`（iPhone 17 · iOS 27.3 · UDID `00008150-001055D23EF3401C`）并置为默认（见截图 02）。
  - 其余四个页签（语言指纹 / 快捷动作 / 安装 / 运行日志）均正常渲染。
- ⏳ **依赖实机的写操作未在本机执行**（按约束「不要安装到实机」）：推送人设/指纹 `--dev-apply`、导出画像、截图、安装 App 的端到端联调，待 lead 在实机验证。相关命令、数据流、超时与错误展示均已实现并联通 devicectl。
- 🔗 iOS 侧 `DevInboxBridge`（并行 agent 交付）已落地；本工具的 inbox 文件名、`operators.json` / `plf_samples.json` 字段、`out/dev_apply_result.json`（含 `plfSamples.skippedDuplicate/rejected`、`warnings`）与 `out/*_export.json` 结构已与该实现逐字段交叉核对一致。

---

## 10. 边界

- 不改 `ios/`、`shared/` 任何文件；不提交 git；不安装到实机（除非使用者主动点击「安装」）。
- `--dev-*` 参数仅 iOS DEBUG 构建生效；Release 构建会忽略。
- 不保证在网络抖动 / 设备锁屏时命令成功；失败以 stderr 摘要呈现，可重试。

---

## 常见故障排查（先看这里）

| 现象 | 原因 | 处理 |
|---|---|---|
| 点「推送并应用」报 `Locked` / `unable to launch` | iPhone 锁屏或休眠 | 唤醒并解锁手机；建议把「设置 → 显示与亮度 → 自动锁定」调长，或插电保持亮屏 |
| 应用后没有任何结果、`out/dev_apply_result.json` 拉不到 | 手机上装的是 **旧版本 / Release 包**，没有 dev 收件箱入口 | 装一个 0.6.0+ **Debug** 构建（`artifacts/dev/KnockKnock-debug.app`，或本机 `xcodebuild … -configuration Debug` 后选择产物） |
| 换参数后行为没变化 | 启动参数只在冷启动生效 | 工具已自动带 `--terminate-existing`；若仍异常，先在手机上手动划掉敲敲 |
| 推送成功但角色没变化 | `operators.json` 里 `id` 不是 DB 里已有角色 | 先在「角色人设」页点「拉取全量」，确认 id |
| 拉不到 `operators_export.json` | 未触发导出或设备锁屏 | 点「拉取全量」；或命令行自检（见下） |

### 无头自检（不点界面验证通路）

```bash
./tools/KnockDev/dist/KnockDev.app/Contents/MacOS/KnockDev --selftest
# 输出 SELFTEST export ok operators=N / SELFTEST apply ok=true 即通路正常
```
（自检会导出全部角色并原样推回，不修改任何字段值。）

### 前置条件
1. iPhone 保持解锁、亮屏
2. 手机上装的是 **Debug 构建**（含 `DevInboxBridge`），Release 包没有收件箱入口
3. Mac 已安装 Xcode 命令行工具（`xcrun -f devicectl` 可用）
