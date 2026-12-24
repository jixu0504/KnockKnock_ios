# 新艾利都离线地图与模拟导航

当前可运行入口为 `Integration/Navigator.html`。页面内嵌地图、路网和运行资源，可直接离线打开。完整接入说明见 `Integration/接入敲敲.md`，SwiftUI 包装为 `Integration/KnockNavView.swift`。此次仅归档交付，不修改 App 页面或工程资源配置。

## 维护入口

- `OfflineNav/viewer` 为地图画布与浏览控件模板。
- `OfflineNav/nav.js`、`nav.css`、`panel.html` 为导航交互与样式。
- `OfflineNav/engine.js` 为路网寻路逻辑。
- `OfflineNav/Eridu-world.json`、`Eridu-world-roadnet.json` 为当前地图与透明路网。
- `OfflineNav/World` 保存生成脚本、参考图、路网检查与未接入入口报告。
- 根目录其他版本文件及备份保留作开发历史，旧说明可能已经过时，最新入口以本文为准。

## 重建与精简检查

在 `OfflineNav` 目录执行以下命令。构建仅需 Python 3，检查需 Node.js，WKWebView 检查需 macOS 与 Swift。

```sh
python3 build_world_preview.py
./World/verify-unified.sh
```

构建会同步写入 WorldNav.html、Navigator.html 和 Integration/Navigator.html。无需重新生成地图几何。需要修改几何时，先在隔离的 Python 环境安装上一级 requirements.txt，然后依次运行 `python3 World/stitch.py`、`python3 World/smooth_roads.py`，再构建网页。不要覆盖 `World/pre-seams.json`。

## 当前边界

已验证代表性步行、公共交通换乘和不可达提示，以及 macOS WKWebView 页面加载与模拟播放。未完成 iPhone 真机、敲敲 App 内触屏、安全区与性能验证。部分入口缺失或未接入主连通分量，详见 `OfflineNav/World/access-report.json`。驾车未启用，跨楼层完整性仍需核验。距离和时间为游戏世界的模拟参数。

## 文件清理

源码、结构化数据、历史 HTML 与接入资源已保留。第三方本地依赖、缓存、临时日志、下载图片与测试截图未入库。保留三张地图参考图以支持原图对照及相关生成脚本。`migration-manifest.json` 记录迁移时保留文件的校验值和清理候选清单，构建脚本此后新增同步交付逻辑。
