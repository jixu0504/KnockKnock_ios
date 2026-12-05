# KnockDev（macOS 辅助 App）× 敲敲 iOS 桥接契约 v1

> 目标：有线（或 devicectl 可达）连接实机后，在 Mac 上快捷修改 iOS 端敲敲：
> 注入语言指纹样本、批量改角色人设、导出画像、启动指定页面、截图/看日志。
> 原则：**iOS 侧只加「文件收件箱 + 一次性应用」**，Mac 侧不直接改 DB（避免 WAL/触发器风险）。

## 1. 容器与目录

App 容器（`--domain-type appDataContainer --domain-identifier com.xsbcjx.knockknock`）：

```
Documents/KnockDev/inbox/      ← Mac 放入待应用文件
Documents/KnockDev/out/        ← iOS 写回结果（Mac 拉取）
Library/Application Support/rhodes.db (+ -wal/-shm)  ← 仅调试用整库备份，不做写操作
```

iOS 启动时如带参数 `--dev-apply`，则读取 inbox 并应用；结果写 `out/dev_apply_result.json`，随后可清空 inbox。

## 2. 收件箱文件格式

### 2.1 `operators.json`（角色人设批量更新）
```json
{ "version": 1, "operators": [
  { "id": "zzz010", "name": "星徽·比利", "title": "", "description": "…",
    "privatePrompt": "…", "groupPrompt": "…", "userRelation": "…",
    "gender": "男", "activity": "休息", "location": "宿舍", "emotion": "平静" }
]}
```
- 只更新给出的字段；`id` 必须已存在（不存在则跳过并记录）
- 不触碰 intimacy / memoryInjection（避免覆盖用户数据）

### 2.2 `plf_samples.json`（语言指纹内置/导入样本，v1 格式）
```json
{ "version": 1, "bundles": [
  { "operatorId": "zzz043", "source": "official_dialog", "scene": "daily", "texts": ["…"] }
]}
```
- 直接调用 `PlfBridge.importBuiltinFromJson`
- 可选 `"replace": true` 时先删除该角色内置样本再导入

### 2.3 `plf_negatives.json`（负面偏好批量写入）
```json
{ "version": 1, "items": [ { "operatorId": "zzz043", "phrases": ["绷不住了"] } ] }
```

## 3. 结果文件 `out/dev_apply_result.json`
```json
{ "ok": true, "appliedAt": 1765…, "operators": {"updated":3,"skipped":["zzz999"]},
  "plfSamples": {"inserted":5250,"bundles":63}, "negatives": {"added":2}, "errors": [] }
```

## 4. 导出（Mac 拉取）
- 启动参数 `--dev-export-plf`：把所有角色的 `summaryJson` + `featuresJson` 摘要写 `out/plf_export.json`
- 启动参数 `--dev-export-operators`：写 `out/operators_export.json`（当前 DB 全量角色，便于 Mac 端编辑后再推回）

## 5. Mac 端会用到的 devicectl 命令

```bash
# 设备
xcrun devicectl list devices --json-output /tmp/devices.json

# 推文件
xcrun devicectl device copy to --device <UDID> \
  --domain-type appDataContainer --domain-identifier com.xsbcjx.knockknock \
  --source ./operators.json --destination "Documents/KnockDev/inbox/operators.json"

# 拉文件
xcrun devicectl device copy from --device <UDID> \
  --domain-type appDataContainer --domain-identifier com.xsbcjx.knockknock \
  --source "Documents/KnockDev/out/dev_apply_result.json" --destination ./dev_apply_result.json

# 触发应用
xcrun devicectl device process launch --device <UDID> com.xsbcjx.knockknock --dev-apply

# 截图 / 控制台
xcrun devicectl device capture screenshot --device <UDID> --destination shot.png
xcrun devicectl device process launch --console --device <UDID> com.xsbcjx.knockknock
```

## 6. KnockDev.app 最小功能（MVP）

1. 设备：自动列出、显示名称/UDID/可用状态，记住上次选择
2. 人设：拉取全量 → 表格编辑（名称/描述/私聊人设/群聊人设）→ 推送 `operators.json` → 应用并显示结果
3. 指纹：粘贴/选文件导入样本 JSON → 推送 → 应用 → 显示 `inserted/bundles`；一键导出画像 JSON
4. 快捷动作：启动到预设页（个人语言指纹/自动内容/计划诊断/聊天/某角色会话）、截图并预览、拉取最近日志
5. 安装：选择 .app → `devicectl device install app`
6. 安全：所有写操作前可「备份 DB / 导出角色」；不直接修改 DB

## 7. 边界与约束
- 不新增 iOS 用户可见入口；`--dev-apply` 等参数仅在 DEBUG 构建生效（Release 构建忽略）
- 所有 inbox 文件解析失败 → 跳过该文件并写 errors，不影响 App 启动
- 单文件上限 8MB；导入 PLF 样本按现有去重逻辑
