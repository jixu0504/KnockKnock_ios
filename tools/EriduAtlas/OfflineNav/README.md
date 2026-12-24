# 敲敲离线模拟导航

直接打开 KnockNav.html。所有运行资源内嵌，无需服务器。默认为六分街 Random Play。点终点搜索，或长按同层步道附近选点。图层面板可检查路网。选步行或含地铁方案，开始后可暂停、调速、拖动地图、恢复跟随。原作、资料和推演标记来自地点 basis。

## 离线接入
把 KnockNav.html 加入应用资源。示例使用已创建的 webView。
    
    if let url = Bundle.main.url(forResource: "KnockNav", withExtension: "html") {
        webView.loadFileURL(url, allowingReadAccessTo: url)
    }

在页面加载完成后调用以下代码，或者在文档开始时注入同内容的 window.KnockNavSettings 对象。

    window.KnockNav.configure({theme:'dark',topBar:false,host:true,colors:{accent:'#F2FF00'}})

theme 可选 light 或 dark。nav.css 的 --nav-* 颜色可通过 colors 传入去前缀后的键。宿主返回键调用 window.KnockNav.back()，返回 false 时由宿主退页。加载前在 WKUserContentController 注册 eriduNav 消息处理器，读取 body.type 的 ready、back、close，关闭页面时移除处理器。主动关闭可调用 window.KnockNav.close()。独立模式关闭键回默认起点。无需真实位置权限。

## 换图流程
Python 3.11，在本目录执行 python3 build.py 重建当前版本。新地图请使用单独输出目录，例如

    python3 build.py next/map-config.json next/dist/KnockNav.html

同时生成同目录 routing.json，勿将输出目录与新路网源文件混用。只更新 HTML 即可部署。viewer 是底图模板，engine.js 负责寻路与时间轴，nav.js 和 panel.html 负责交互。bridge.py 校验并处理可选补丁。仅使用可信的本地数据。

1. 复制 map-config.json，改 name、version、map、network、images（路径相对配置文件）。新底图与路网顶层都写相同 version，每次几何变更同步递增。移除旧版 legacyMap 和 repairDuplicateEdges，清空 bridges、extra、favorites 或换成新 ID。homeId 必须绑定入口。view 为中心 x、y、宽、高，floorZones 是支持 1F/2F 切换的 zones 下标。无原图时 images 文件填 []。
2. 参照 Eridu-vector.json 和 swap_test.py。左上为原点，向右、向下为正。paths 每项为 SVG 路径、颜色、线宽、最低显示级别、楼层、类别、包围盒。zones 为 [x,y,比例,宽,高]，names 同序。pois 含 id、name、x、y、area、category、basis 和可选 floor。metro 每线有 id、name、颜色及有序 stations，站点坐标须与地铁边端点一致。保留其余图层数组，可为空。
3. 参照 Eridu-roadnet.json，nodes 含 id、x、y、floor、type。edges 含 id、from、to、geometry（按行进顺序的坐标对，首尾严格对齐节点）、floor、direction（both/forward/reverse）、type（walk/stairs/metro/entrance/station-access/station-interior），地铁段另含 line。entrances 用 placeId 和 node 关联，每个地点一个首选入口。保留 source 和 uncertain。不同层交叉使用独立节点，只通过明确的连接边通行。默认 1 单位 1 米，可改路网 distanceModel.simulatedMetersPerUnit。速度为步行 1.25、楼梯 0.9、地铁 12 米每秒，地铁每段另计 25 秒，候车 60 秒，同站换乘 90 秒，长按吸附范围 12 米。
4. 构建检查版本、ID、入口引用、路段几何和地铁站坐标。仍须用图层检查道路是否穿楼、过水、错层，核对入口和新线路。无法自动识别同版本同 ID 下的底图错位。大改路网后更新 test.py 的路线样例。异构地图、多于两层的显示、零水平位移的垂直通道需另行适配。

## 验证与边界
安装 Python Playwright 和 Chrome 后执行 python3 test.py 与 python3 swap_test.py。macOS 可执行 swift webkit.swift。见 result.txt、swap.log 和 wk.log。
Chrome 离线手机模拟覆盖 390×844、320×568，深浅色、搜索、触摸拖动、捏合、长按、面板、暂停、跟随、到达、跨区、天桥、楼梯、M1 转 M3 和不可达。替换测试使用临时的独立底图、单向折线路网、新 ID、不同距离比例，无地铁和旧补丁。macOS WKWebView 验证本地加载与启动模拟。未测 iOS 真机或模拟器的键盘、安全区和手势。

V8.3 导航副本保留 104 条重号路段的 originalId，拆分光映广场桥面交叉点。routeChecks 沿用原始统计。旧图部分入口和岛区与主网断开，六分街到贝克福德街不可达。二层样例为黑雁工地，换乘时间为模拟值。无车行权限及停车连接，暂不提供驾车。测试通过不代表所有地图几何均已核实。
