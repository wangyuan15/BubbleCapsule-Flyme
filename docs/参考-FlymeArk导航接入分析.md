# FlymeArk 导航实况接入分析（高德，对照本模块导航行）

参考仓库：https://github.com/BuLinlin/FlymeArk （仅 README，源码未公开；分析基于 v3.15.318 APK 反汇编）
本地副本：`refs/flymeark.apk`、`refs/fk/fk.txt`（dexdump 反汇编）

## 结论

- FlymeArk 只适配了**高德地图**（`com.autonavi.minimap`），APK 内**没有任何百度地图类名/包名引用**。
- 接入分两层：第一层读通知（本模块已在做）；第二层注入地图 App 进程，hook 内部导航服务、页面文本网与 TTS，拿转向指令/剩余距离/时长。
- 原理上百度也能接，但没有现成参照，需要自行反编译百度导航引擎；混淆重、版本漂移，维护成本远高于高德。
- FlymeArk 的卡片最终由 **Flyme 系统实况底层**渲染（`notification.live.*` extras）；本模块是自绘悬浮窗，不依赖该底层，第二层取数思路可移植，输出仍走我们自己的大胶囊行。

## FlymeArk 高德的取数链路（三层兜底）

### 作用域（META-INF/xposed/scope.list）

`com.android.systemui`、`com.android.settings`、`com.autonavi.minimap` 以及消息/音乐/耳机/语音各 App。导航注入跑在**高德进程内**，渲染跑在 SystemUI 进程。

### 1. 通知层（与本模块 NavNotify 同源）

读 extras：`android.title / text / bigText / subText / infoText / textLines`、`largeIcon`、`category`、ticker。反射 RemoteViews 文本。

### 2. 进程内服务探针（高德内部类，反汇编提取）

- `com.autonavi.wing.BundleServiceManager` → `getBundleService(...)`
- 驾车：`com.amap.bundle.drive.api.IDriveNaviService`
- 步行：`com.autonavi.bundle.footnavi.api.IFootNaviService`
- 骑行：`com.autonavi.bundle.ridenavi.api.IRideNaviService`
- 公交：`com.autonavi.bundle.busnavi.api.IBusNaviService`
- 状态：`com.autonavi.bundle.routecommon.api.INaviStateManager`（`isInNaviState / isInNavigation / isInFootNavi / isInRideNavi`）
- 可用方法线索：`getCostDistance / getCostDesc / getBusRouteResult / getFocusBusPath`
- 服务捕获：hook `ActivityThread.handleCreateService` 拿 service intent → token 转组件名
- 页面栈：`com.amap.bundle.drive.navi.drivenavi.normal.page.AjxRouteCarNaviPage`、`com.autonavi.minimap.route.foot.page.AjxFootNaviPage`、`com.autonavi.minimap.ajx3.Ajx3Page`、`com.autonavi.map.fragmentcontainer.page.utils.AMapPageUtil`（`getPageContext / getPageClass / getPageControl / getPagesStacks`）
- 导航结束判定：`NaviManager.finishNavi()`、页面 finish、结束关键词表（导航结束/已到达目的地/本次导航结束/一路顺风…）
- 广播：`com.autonavi.minimap.navigating`；退出指令广播 `com.flymeark.action.NAV_CMD`

### 3. 页面文本网 + TTS

- hook `Activity.onResume` 拿 decorView，扫 View 树
- hook 所有重载：`TextView.setText`、`com.amap.bundle.utils.language.view.AmapLocaleTextView`、`com.autonavi.minimap.ajx3.widget.view.Label.setText`、`View.setContentDescription`、`Canvas.drawText / drawTextRun`
- 收集到的导航页渲染文本进文本缓冲（NAV TEXT BUF / TOTALS HIT），区分「全程里程」与「剩余里程」
- TTS：`com.autonavi.jni.tts.AudioPlayerTask`、`com.autonavi.jni.tts.JNIPlayer`，hook `playAudioFile / playPCMStart`，ClassLoader 兜底 watcher；转向指令从 TTS 文案解析

### 4. 解析规则（ArkNavLiveInjector / ArkNavParse）

- 距离：`(\d+(?:\.\d+)?) 公里|千米|米`，兼容中文数字（零〇一二三四五六七八九十百千万两）
- 时长：`(?:大约)?需要 N 小时|分钟|分`；`剩余|全程|总里程|共|约 N 公里/米`；`剩余|还需|大约|约|全程|预计 N 小时( N 分)`
- ETA：裸 `HH:mm`；`^\s*(?:预计)?\s*(.{1,20}?)\s*到达\s*$`；中文时段修饰（上午/下午/中午/傍晚/凌晨/早上/晚上/点半）
- 目的地：`(?:前往|驶向|导航到|去往)([^,，。！!？?]{2,16})`；`(?:目的地(?:是|为)|终点是)[：: ]?(...)`
- 转向词库：左转/右转/左前方/右前方/向左前方/向右前方/掉头/直行/上匝道/下匝道/上桥/下桥/环岛/出口/靠右/靠左/进入/驶入…
- 模式判定：drive / ride / walk / bus / subway；偏航 `已偏航`、路线更新 `路线已更新`

### 5. 输出通道

- 高德进程内 hook `notify / startForeground`（三个重载），补发影子通知 tag=`flymeark_live_nav`
- 实况 extras：`notification.live.capsuleType / capsuleContent / capsuleContentColor / capsuleBgColor / capsuleIcon / capsuleStatus / capsuleType / event / operation / pinned`
- 快照键：`flymeark.nav.remain_dist / remain_dist_unit / remain_ms / dist / dist_unit / time / time_unit / eta / dest / instr / turn / total_ms / tripTotal / started / yawed / sub`
- SystemUI 侧 `ArkLiveCapsuleStyleHook / SystemUILiveHost / ArkNavExpandView / ArkNavTurnBlockView / ArkNavProgressView` 渲染迷你条 + 展开大卡；`ArkNavExit` 接收 `NAV_CMD` 执行结束导航/查看路线

## 本模块现状对照

- 已实现第一层：`NavNotify.kt`（extras + RemoteViews 双路正则）、`NavCapsuleRow`（大胶囊一行，不进小胶囊）、结束态/通知撤离 800ms 确认。
- 未实现：第二层服务探针、文本网 hook、TTS 转向词解析；输出走我们自绘面板，不用 Flyme extras。

## 可行性分级

| 层级 | 高德 | 百度地图 | 说明 |
|---|---|---|---|
| L1 通知监听 | 可行（已做） | 可行 | 无需注入 App；ETA/距离/分钟/百分比可拿；转向指令、精确进度常缺失；字段拆分需真机日志校准 |
| L2 进程内注入：服务+页面状态 | 可抄 Ark 类名 | 需自行反编译 | 百度导航引擎混淆重，版本间类名/方法名漂移；需把百度加入 LSPosed 作用域 |
| L2 文本网 hook（setText/drawText） | 可移植思路 | 可移植思路 | 不依赖内部类名，通用 View 层 hook，两边都能做 |
| L2 TTS 转向解析 | 可抄 Ark 线索 | 需找百度 TTS 播放器 | 转向箭头/指令主要靠这一层 |
| 渲染 | 我们自绘大胶囊行 | 同左 | 不复用 Flyme `notification.live.*` 通道 |

## 建议路线

1. 先把 L1 跑扎实：真机抓百度/高德通知的 extras 全量 + RemoteViews 全部 setText，按真实字段补正则与兜底（现有诊断日志 `IslandTapDiag` 已落盘）。
2. 高德第二阶段可借 Ark 服务探针补剩余距离/时长，文本网 hook 补转向指令。
3. 百度 L2 暂缓：等真机证明通知字段不够用，再反编译百度导航页/TTS 入口。
4. 结束判定双保险：内部状态（若有）+ 结束关键词 + 通知撤离。

## 风险

- 注入地图进程：应用更新后类名/方法名可能失效；分身/多开作用域不一定生效。
- Ark 类名是反汇编线索，不是稳定 API，大版本升级需重新核对。
- HarmonyOS 4.2（Mate 60 Pro）仍不可运行本模块。
