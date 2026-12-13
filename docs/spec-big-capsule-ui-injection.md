# 大胶囊 UI 注入规格

状态：P0/P1 已按本规格落地（POC 本地包，未发版）；2026-12-08 按实测结论修订 §7、§8、§10

基线：1.04.10 / vc375 / `a1cda15`

参考：1.03.70 / vc338 的 `HostMusicIsland`、`HostBigMessage`、`HostExtraRows`、`HostMusicBridge`、`HostExtraBridge`

## 0. 结论先行

大胶囊 UI 注入按「**宿主单窗四行 + 逐行圆角模糊**」做，不按四扇宿主窗做。

- 复用当前 `InboxPanelView`，新增 `BIG` 模式，不另造一套窗口引擎；旧 `HostMusicIsland` 的逻辑只做移植参考，不整包拷贝。
- 宿主只负责「画、糊、手势、回事件」，App 继续做数据、队列、计时、跳转和业务决策。
- 大胶囊仍然只有一块：宿主注入大胶囊和 App API 大胶囊互斥，任何时刻只能有一个 `BIG_PANEL` 在屏。
- 首版只做四行：通话、音乐、下载、消息；导航行不进本版。
- 默认开关关闭，先测试台 POC，再灰度到 Flyme 12。

三条硬约束：

1. **宿主大胶囊不是第二个路由器。** 路由仍由 `CapsuleRouter` 决定，生命周期仍走 `CapsuleCommandBus`，计时仍归 `CapsuleCountdown`，花仍归 `FlowerCarrier`。
2. **App 是权威。** 宿主不直接启动 PendingIntent，不直接删队列，不自己数 5 秒，不自己决定「音乐是否还在播」。
3. **单窗四行。** 一个 `InboxPanelView` 窗口里放 1～4 行，逐行用 `RowBlurRegions` 下发圆角模糊区，不拆成四个窗口。

## 1. 目标与非目标

### 1.1 目标

- 在 SystemUI 进程里显示与 App API 大胶囊同规格的四行胶囊：58dp 行高、6dp 缝、29dp 圆角、同一套 `GlassStyle` 材质。
- 一扇窗里完成四行的入场、退场、补位、整体高度变化和逐行磨砂，不再依赖四扇 App 窗口。
- 复用统一管理：真实矩形进 `CarrierState`，小面板按宿主大胶囊底边跟随，到点统一收起，宿主来源的关闭不回声。
- 支持通话常驻、音乐播放/暂停/上下首、下载进度、消息点击与计数。
- 宿主窗口建不出来、进程重启、ACK 超时、磨砂不可用时都有明确回落，不出现双大胶囊或空白玻璃板。

### 1.2 非目标

- 不做导航行。导航仍走现有 Flyme 实况 / 状态栏注入链路。
- 不做「大胶囊整组上下拖动」。首版只做行内点击、按钮和行级手势；整组拖动后续单独做。
- 不重写 `MediaIslandView` 的全部业务。首版允许在它现有的更新点接镜像，第二阶段再抽纯状态模型。
- 不改变小面板布局，只让小面板把宿主大胶囊的真实底边当作跟随目标。
- 不把旧 `HostMusicIsland` 的 `HOST_MUSIC_*` / `HOST_EXTRA_*` / `BIG_MSG_*` 协议原样搬回来；新协议统一为 `HOST_BIG_*`。

## 2. 现状与旧实现结论

### 2.1 当前链路

```text
App 进程
  IslandNotificationListener / 通话 / 下载
        │
        ▼
  MediaIslandView（App API 大胶囊，四行拆窗）
        │  CarrierState / HostInboxPanel
        ▼
SystemUI 进程
  DynamicIslandHook
        ├── IslandSystemUiHost（宿主单条大胶囊 / 花）
        ├── HostInboxPanel（宿主小面板）
        └── StatusBarIsland（状态栏注入单行 / 花）
```

当前没有「宿主四行大胶囊」这层。`IslandView` 只负责单条宿主大胶囊和花，`InboxPanelView` 只负责小面板。

### 2.2 旧实现哪些能用

| 旧实现 | 结论 |
|---|---|
| `HostMusicIsland` 的单窗四行结构 | 可用作结构参考：一个宿主窗里放通话、音乐、下载、消息四行 |
| `HostBigMessage` 的单条消息行 | 可参考字段和点击行为，不直接拷贝 |
| `HostExtraRows` 的通话/下载行 | 可参考，当前已有 `CallCapsuleRow` / `DownloadCapsuleRow`，优先复用当前类 |
| `HostMusicBridge` / `HostExtraBridge` | 不建议照搬；旧协议是分散命令，和当前统一 revision/ACK 不一致 |
| 旧 `InboxPanelView.showCustomRows / panelColumn / applyRowBackground / animateRowOutRight` | 当前已删除，需要以 `BIG` 模式重新加回，不能直接调用 |

结论：**旧代码是 POC 参考，不是可替换实现。** 当前 `InboxPanelView` 已有窗口、逐行模糊、材质、承载登记和共享计时，直接在这些能力上增加 `BIG` 模式，比另建一套窗口更稳。

## 3. 总体架构

```text
App 进程
  MediaIslandView / IslandNotificationListener / 通话 / 下载
        │
        ▼
  BigCapsuleMirror（首版）
        │  HOST_BIG_SNAPSHOT（revision + rows）
        ▼
SystemUI 进程
  DynamicIslandHook
        │
        ▼
  IslandSystemUiHost
        ├── HostBigCapsule（新，控制器）
        │     └── InboxPanelView(purpose = BIG)
        │           ├── HostBigCallRow
        │           ├── HostBigMusicRow
        │           ├── HostBigDownloadRow
        │           └── HostBigMessageRow
        ├── IslandView（旧单条宿主胶囊，与 HostBigCapsule 互斥）
        ├── HostInboxPanel（小面板，跟随 HostBigCapsule 底边）
        └── StatusBarIsland（花 / 单行兜底）
```

### 3.1 进程职责

| 层 | 职责 | 不做什么 |
|---|---|---|
| `BigCapsuleMirror`（App） | 把四行状态合成快照，递增 revision，节流后发广播 | 不建宿主窗、不做宿主动画 |
| `HostBigCapsule`（SystemUI） | 收快照、建/更/收 `InboxPanelView(BIG)`，回 ACK 和事件 | 不删队列、不启动 PendingIntent、不自己决定业务 |
| `InboxPanelView(BIG)` | 单窗、行布局、逐行模糊、材质、行入场/退场 | 不管路由、不管花、不管计时 |
| `IslandSystemUiHost` | 宿主侧唯一编排者：大胶囊 / 小面板 / 花 / 命令 | 不做 App 队列业务 |
| `CapsuleRouter`（App） | 决定当前用宿主大胶囊、App API 还是旧岛窗 | 不直接画宿主窗 |
| `CapsuleCountdown` | 整组停留时间、到点收起 | 不做布局 |
| `CapsuleCommandBus` | `CLOSE` / `ACK` 生命周期 | 不传输行内容 |
| `FlowerCarrier` | 花的登记 / 展示 / 收起 | 不做大胶囊布局 |

### 3.2 承载优先级

同一时刻只允许一个 `BIG_PANEL`：

1. `HOST_BIG`：宿主注入大胶囊（新）
2. `APP_API`：App `MediaIslandView` 大胶囊（现有）
3. `APP_LEGACY`：旧岛窗（现有兜底）
4. `HOST_LEGACY`：宿主单条 `IslandView` / `StatusBarIsland`（现有兜底）

`CapsuleRouter` 用「能力 + ACK + 开关」判断，不靠 `DockBus` 估算。

## 4. 数据模型

### 4.1 快照

```kotlin
data class HostBigSnapshot(
    val revision: Long,
    val visible: Boolean,
    val yPx: Int,
    val widthPx: Int,
    val rows: List<HostBigRowState>, // 顺序即渲染顺序
    val badge: Int,
    val mediaDocked: Boolean,
    val mediaLive: Boolean,
    val deadlineUptimeMs: Long
)
```

说明：

- `revision` 每次状态变化递增；宿主只接受不小于当前 revision 的快照。
- `rows` 顺序固定为 `call → music → download → message`，只放可见行。
- `yPx` / `widthPx` 由 App 算好，宿主按原值落位；宿主回报实际 `CarrierFrame`。
- `deadlineUptimeMs` 是兜底：App 进程被杀后，宿主仍能在到点时收掉；正常计时仍以 `CapsuleCountdown` 为准。
- `badge` / `mediaDocked` / `mediaLive` 只用于收起后开花，不参与大胶囊布局。

### 4.2 行状态

公共字段：

| 字段 | 说明 |
|---|---|
| `key` | `call` / `music` / `download` / `message`，同一时刻唯一 |
| `type` | 行类型，决定 View 工厂 |
| `pkg` | 来源包名，用于图标兜底和诊断 |
| `icon` | 可选 `Bitmap`，32dp 左右；为空时宿主按包名取 |
| `title` / `subtitle` | 主 / 副文本 |
| `seq` | 行内自增序号，用于过滤旧更新 |

通话行：

| 字段 | 说明 |
|---|---|
| `status` | 来电 / 通话中 / 已接通 |
| `answered` | 是否已接通 |
| `startedAtUptime` | 通话计时起点 |
| `speakerOn` | 免提状态 |
| `canAnswer` / `canEnd` | 按钮可用性 |

音乐行：

| 字段 | 说明 |
|---|---|
| `artist` | 歌手 / 副标题 |
| `albumArt` | 可选，最长边不超过 160px |
| `playing` | 播放 / 暂停 |
| `positionMs` / `durationMs` | 进度；未知传 -1 |
| `canPrev` / `canNext` | 按钮可用性 |

下载行：

| 字段 | 说明 |
|---|---|
| `line1` / `line2` | 文件名 / 状态文本 |
| `progress` | 0..100；未知传 -1 |
| `openable` | 是否允许点击打开 |

消息行：

| 字段 | 说明 |
|---|---|
| `title` / `text` | 联系人 / 最新消息 |
| `count` | 未读数 |
| `user` | 工作资料用户 id，0 为主用户 |

**不把 PendingIntent 放进 IPC。** 宿主点击消息只回 `row=message, event=tap`，App 用自己的队列找到 PendingIntent 再跳转；这样宿主不持有跳转能力，也不会因为序列化失败丢点击。

### 4.3 协议

新增三个 action，全部由 `IslandBridge` 收口：

| action | 方向 | 用途 |
|---|---|---|
| `ACTION_HOST_BIG_SNAPSHOT` | App → SystemUI | 完整快照；空 rows / visible=false 表示收起 |
| `ACTION_HOST_BIG_ACK` | SystemUI → App | 确认收到 revision、是否在屏、实际矩形、绘制路径 |
| `ACTION_HOST_BIG_EVENT` | SystemUI → App | 行点击 / 按钮 / 手势事件 |

快照 extras：

```text
EXTRA_HOST_BIG_REVISION      long
EXTRA_HOST_BIG_VISIBLE       boolean
EXTRA_HOST_BIG_Y             int
EXTRA_HOST_BIG_WIDTH         int
EXTRA_HOST_BIG_ROWS          ArrayList<Bundle>
EXTRA_HOST_BIG_BADGE         int
EXTRA_HOST_BIG_MEDIA_DOCKED  boolean
EXTRA_HOST_BIG_MEDIA_LIVE    boolean
EXTRA_HOST_BIG_DEADLINE      long
```

ACK extras：

```text
EXTRA_HOST_BIG_REVISION      long
EXTRA_HOST_BIG_SHOWN         boolean
EXTRA_HOST_BIG_ROW_COUNT     int
EXTRA_HOST_BIG_X/Y/W/H       int
EXTRA_HOST_BIG_DRAW_PATH     "host_big" | "none"
EXTRA_HOST_BIG_REASON        string
```

事件 extras：

```text
EXTRA_HOST_BIG_REVISION      long
EXTRA_HOST_BIG_ROW           string
EXTRA_HOST_BIG_EVENT         string
```

事件集合：

- `tap`：行点击
- `open`：打开来源应用 / 播放器 / 通话界面
- `answer` / `end` / `speaker`：通话按钮
- `toggle` / `prev` / `next`：音乐按钮
- `swipe_left` / `swipe_right` / `swipe_up`：行级手势

### 4.4 revision / ACK / 超时

- App 每次状态变化 `revision++`；同一帧内多次变化合并成最后一份快照，节流 16ms。
- 宿主保存 `lastRevision`；旧 revision 直接丢弃，回 ACK `shown=false, reason=stale`。
- 回执只用来判断故障，不用来切换写手（2026-12-09 用户定）：App 发出「在屏」快照后
  **每 600ms 判一次**，没收到回执算失败一次；**连续两次（共 1.2 秒）才回落** App API。收到任一回执即清零。
  胶囊静止期间 App 不发快照、宿主不回执，属正常，不计时。
  （原文为 350ms 一次即回落，已按用户决定改定。）
- ACK 回报实际 `CarrierFrame`；App 用它更新 `CarrierState` 的宿主侧事实，不拿估算值当准。
- 宿主进程重启后，`DynamicIslandHook` 先发 `ACK shown=false, reason=restarted`；App 若还有当前大胶囊状态，补发最新快照。

## 5. 宿主面板规格

### 5.1 窗口

| 项 | 规格 |
|---|---|
| 承载 | `InboxPanelView(context, systemWindow = true, purpose = BIG)` |
| 窗口类型 | 首版 `2038`，与当前宿主小面板 / 旧宿主大胶囊一致；2041 在 Flyme 上被拒，不作为首版主路径 |
| 宽度 | 根 View 全屏宽，内部 `column` 使用 `widthPx` 居中；这样行动画可以飞出屏外不被裁 |
| 高度 | `rows * 58dp + (rows - 1) * 6dp`，最大 250dp |
| y | App 传入 `yPx`；无值时用 `lastSnapshot` 的位置配置 |
| flags | `NOT_FOCUSABLE / LAYOUT_IN_SCREEN / LAYOUT_NO_LIMITS / NOT_TOUCH_MODAL` |
| 背景 | 透明；每行自己画 `GlassStyle.capsulePlate(row)`，不在整窗铺一块板 |
| token | `Binder()`；`setTrustedOverlay` 沿用宿主面板路径 |
| 返回键 | 不 focusable，不接管返回 |

如果 2038 在目标 ROM 被状态栏裁切，另开 `HOST_BIG_WINDOW_TYPE` 实验项按 `2041 → 2017 → 2040` 顺序试探；这是独立开关，不改变首版主路径。

### 5.2 布局

```text
全屏宽根 View（透明）
└── column（widthPx，居中，clipChildren=false）
    ├── call row     58dp，底边圆角 29dp
    ├── 6dp gap
    ├── music row    58dp
    ├── 6dp gap
    ├── download row 58dp
    ├── 6dp gap
    └── message row  58dp
```

- 行高、缝、内边距、圆角全部读 `RowMetrics`，不在 `InboxPanelView` 里重新写一套数字。
- `column` 的 `layoutParams.height` 随行数变化；变化用 190ms（`CapsuleSwipe.Y_SHIFT_MS`）过渡，结束再回报一次 carrier。
- 每一行 `clipToOutline = true`，背景由 `GlassStyle` 提供；行 View 不能把圆角裁成方形。
- 窗口根 View 全屏宽，`CarrierFrame` 取 `column` 的真实矩形，不取根 View。

### 5.3 行 View

| 行 | 实现 | 说明 |
|---|---|---|
| 通话 | 复用 `CallCapsuleRow` | 接听 / 挂断 / 免提按钮；`answered` 后显示计时 |
| 音乐 | 新建 `HostBigMusicRow` | 32dp 封面 + `MediaIconButton` 上一首/播放/下一首 + `RowContent` 标题/副标题 |
| 下载 | 复用 `DownloadCapsuleRow` | 文件名、进度、百分比；点击回 `open` |
| 消息 | `RowContent(Preset.CAPSULE)` + 来源图标 | 联系人 / 最新消息 / 未读数；点击回 `tap` |

统一要求：

- 文本颜色走 `GlassStyle.textColor` / `subTextColor`，浅底深字、深底白字；不要写死 `Color.WHITE`。
- 音乐按钮用 `MediaIconButton`，它的 `onDraw` 已按 `GlassStyle.light(context)` 自动取墨色。
- 每行 `contentDescription` 必须完整，至少包含行类型 + 主文本 + 动作。
- 行 View 只接受 `bind(state)` / `update(state)`，不直接持有 `PendingIntent`、不直接发通知。

### 5.4 材质与逐行模糊

- 关磨砂：每行 `GradientDrawable` 深色圆角 + 描边，和 App API 口径一致。
- 开磨砂：`GlassStyle.capsulePlate(row)` 作为行背景；实时模糊由 `RowBlurRegions` 负责。
- 一扇窗四行，必须下发四个圆角区域；不能只给整窗一个矩形，否则四行之间会连成一块板。
- 半径用 `RowBlurRegions.PANEL_RADIUS_SCALE = 0.62`、上限 `10dp`；不要用全局 32dp 半径铺 58dp 行。
- 下发时机：
  1. 行布局完成；
  2. 行入场/退场/补位动画期间每 120ms 补刷；
  3. 行数或高度变化后；
  4. 窗口隐藏前不清区域，让磨砂跟着行飞出；窗口销毁时 SurfaceControl 一起销毁。
- `RowBlurRegions.applyOn` 失败时只记诊断，不抛异常；材质自动退回 `GlassStyle` 快照/纯色。

建议把 `HostInboxPanel.pushRowRegions` 抽成 `HostRowRegionPump`，小面板和大面板共用同一套「清空/补刷/布局监听」逻辑，避免两份 3 秒补刷代码。

### 5.5 动画

**统一管理（2026-12-08 用户口径）**：注入路径不另写一套手势/动画/几何数学，全部复用 API 路径的同一批模块——
`BigCapsuleGesture`（方向锁定与门槛判定）、`CapsuleSwipe`（时长、阻尼、上滑淡出参照、行高/行距/上浮余量、`rowFollows` 跟手规则）、
`CapsuleAnimator`（入场/退场/上浮淡出曲线）、`CapsuleCountdown`（整组计时，宿主代发 DOWN/UP）、
`DockBus.panelGroupDrag / panelGroupRelease`（小面板整组跟手与回弹，由 `InboxPanelView.present` 登记，两条路径同一通道）。
宿主侧只保留「一行一扇窗」的位置与磨砂，不再维护第二套阈值或第二套跟手入口。


| 动作 | 口径 |
|---|---|
| 行入场 | 320ms，左入，行起点 `-(panelWidth + 16dp)`；延迟 0 / 90 / 180 / 270ms |
| 行退场 | 230ms，右出到屏右缘；延迟 0 / 60 / 120 / 180ms |
| 高度变化 | 190ms，行补位和窗口高度一起走 |
| 动画关闭 | `CapsuleSwipe.animationsEnabled=false` 时全部立即到位 |
| 入场 alpha | `CapsuleAnimator.enterAlpha`（0.18 起步），不要从 0 开始 |

窗口本身不整体做 bulletIn：根 View 全屏宽，行在窗口内左入，视觉上等价于 App API 的逐行窗口左入，但只有一扇窗。整组收起时，所有行右出完再摘窗；不要先摘窗导致磨砂提前消失。

### 5.6 手势

首版必须支持：

- 消息行点击 → `tap`；长按可选。
- 音乐按钮 → `prev` / `toggle` / `next`；封面/标题点击 → `open`。
- 通话按钮 → `answer` / `end` / `speaker`。
- 下载行点击 → `open`。
- 消息行横滑 → `swipe_left/right`，App 删除一条并回推新快照；宿主收到新快照后再补位。

第二阶段再加：

- 音乐行横滑暂停 / 收起；
- 通话行上滑只收行、不挂断；
- 下载行上滑收行；
- 整组上下拖动（需要移动窗口 y 并同步 carrier，单独设计）。

宿主收到手势只发事件，不在本地改队列、不直接删除行。这样 App 的业务状态和宿主画面不会分叉。

### 5.7 生命周期与花

```text
HostBigCapsule.show(snapshot)
  ├── 隐藏 IslandView / StatusBarIsland 单条
  ├── InboxPanelView(BIG).showCustomRows(...)
  ├── 发布 CarrierState BIG_PANEL/HOST_WINDOW
  └── ACK shown=true + frame

HostBigCapsule.hide(keepFlower=true)
  ├── 行右出
  ├── 摘窗
  ├── 发布 CarrierState visible=false
  ├── IslandSystemUiHost.showFlowerOnly(badge, mediaDocked, mediaLive)
  └── 通知 App hostBigClosed（受 suppressCloseNotify 控制）
```

- 宿主大胶囊显示时，`IslandView` 和 `StatusBarIsland` 的单条胶囊必须隐藏；花也先隐藏，避免「大胶囊 + 花」同屏。
- 收起后只开一朵花，入口统一走 `IslandSystemUiHost.showFlowerOnly`，不直接操作 `StatusBarIsland`。
- `CapsuleCountdown.closeVisible` 加入 `HostBigCapsule.hide(keepFlower=true)`；到点和手动收起走同一条动画。
- `CapsuleCommandBus.CLOSE BIG` 同时命中宿主大胶囊和 App API 大胶囊；宿主执行后回 ACK，不能回声。
- App API 接管时调用 `HostBigCapsule.hide(keepFlower=false, suppressCloseNotify=true)`，避免把 App 刚建好的大胶囊又收掉。

## 6. 统一管理接入点

| 文件 | 改动 | 验收 |
|---|---|---|
| `InboxPanelView.kt` | 增加 `PanelPurpose.BIG`、`showCustomRows`、`updateCustomRows`、`hideCustomRows`、`rowViews`、`carrierFrame`；BIG 模式注册 `BIG_PANEL/HOST_WINDOW` | 小面板现有测试全过，宿主大胶囊单窗四行 |
| `HostBigCapsule.kt`（新） | 宿主控制器：obtain / show / update / hide / isShowing / frame | 宿主只做渲染与事件 |
| `HostBigRowFactory.kt`（新） | 四行 View 工厂、`bind/update`、按钮回调 | 四行视觉与 App API 对齐 |
| `HostRowRegionPump.kt`（新，可选） | 从 `HostInboxPanel` 抽出的逐行区域补刷器 | 小面板/大面板共用，不重复 3 秒补刷 |
| `BigCapsuleMirror.kt`（新） | App 侧把行状态合成快照、节流、发广播、收 ACK/事件 | revision 单调，超时回落 |
| `IslandBridge.kt` | 增加三个 `HOST_BIG_*` action + extras + 发送/解析方法 | 协议只有一套，不复用旧 `HOST_MUSIC_*` |
| `DynamicIslandHook.kt` | 注册 `HOST_BIG_SNAPSHOT`，转发到 `IslandSystemUiHost`；注册 carrier 后通知小面板 | 宿主重启/断连有 ACK |
| `IslandSystemUiHost.kt` | 增加 `showHostBig / hideHostBig / hostBigFrame`；`closeVisibleHostCarriers` 收大胶囊；`capsuleBottomPx/Width` 优先读 `HostBigCapsule` | 到点/CLOSE ALL/花只有一个出口 |
| `CapsuleRouter.kt` | 增加 `hostBigActive()`、`bigCarrier()`；宿主大胶囊在屏时优先 | 不出现双大胶囊 |
| `IslandOverlayService.kt` | 发快照前先问 `CapsuleRouter`；ACK 超时回落 App API；关闭路径加 `CLOSE BIG` | 回落 350ms 内完成，无闪断 |
| `CapsuleCountdown.kt` | 宿主 `closeVisible` 收 `HostBigCapsule`；`remoteCollapse` 覆盖宿主大胶囊 | 5 秒整组收，通话常驻例外 |
| `CapsuleCommandBus.kt` | `TARGET_BIG` 增加 `HOST_BIG` 承载；ACK 带 route | 不回声、不双收 |
| `HostInboxPanel.kt` | `resolveY` / `followHostCapsule` 读 `HostBigCapsule` 真实底边 | 小面板贴在大胶囊下 8dp |
| `CarrierState.kt` | 不改结构；宿主大胶囊发布 `BIG_PANEL/HOST_WINDOW` | 小面板/诊断能读到真实矩形 |
| `CapsuleTestActivity.kt` | 增加「注入 1 行 / 2 行 / 4 行」「宿主断连」「关闭注入」按钮 | POC 可重复验收 |

## 7. 路由与回落

### 7.1 选择顺序

```text
if (!bigInjectionEnabled || !hostInjectionReady) -> App API
else -> HOST_BIG（1～4 行都走宿主，单行不再单独分流）
写手在一局内不变：注入开着且宿主未判失败，这一局由宿主画到收窗为止；
回执只用来证明「画出来了」，不用来切换写手。
写手在通知到达、建窗之前就定（2026-12-09 用户定）：注入通过 → 这一局从头到尾由宿主画，
App 的窗只用来量位（不入场、不淡入、不响应触摸）；注入没通过 → 走 API 画。
入场动画一局只由宿主放一次，不存在「App 飞一半、宿主接着飞」。
if (宿主建窗失败 / show 返回失败) -> App API
if (App API 建窗失败) -> APP_LEGACY / 宿主单条
```

### 7.2 场景表

| 场景 | 行为 |
|---|---|
| 只有一条消息 | 走宿主大胶囊单行（与 2～4 行同一条路，App 不自绘） |
| 消息 + 音乐 | 宿主大胶囊两行；App API 不建窗；小面板在大胶囊下 8dp |
| 四行满载 | 宿主单窗四行；通话行常驻；其余行共享 5 秒 deadline |
| 宿主 ACK 晚到 / 静止无新回执 | 不切换写手，宿主继续画；只有建窗失败或关开关才回 App API |
| 宿主进程重启 | 宿主发 `ACK shown=false, reason=restarted`；App 补发当前快照或回落 |
| 宿主窗口 add 失败 | `ACK shown=false`；App API 接管，无空白窗 |
| 逐行模糊失败 | 保留 `GlassStyle` 快照/纯色；诊断记 `RowBlurRegions.lastResult` |
| `CLOSE BIG` 来自宿主 | 宿主收起，回 ACK；App 不再发一次关闭 |
| `CLOSE BIG` 来自 App | 宿主收起并回 ACK；App API 同步关闭 |
| 通话未挂断 | 通话行不进自动收起；其他行到点收，通话行保留 |
| 配置变更 | 新 y / width / 磨砂 / 停留时间立即应用到在屏宿主大胶囊 |
| 用户关掉注入开关 | 当前宿主大胶囊淡出，App API 接管；不闪双胶囊 |

## 8. 开关、灰度与测试

### 8.1 开关

| key | 默认 | 用途 |
|---|---|---|
| `big_capsule_injection` | false | 宿主大胶囊总开关 |
| `big_capsule_injection_debug` | true | 测试台按钮和详细日志；正式版可关 |
| `host_big_window_type` | 2038 | 2038 失败时的窗口类型实验项 |

开关先放测试台/诊断页，不直接放一级设置；POC 通过后再进「通知与胶囊」。

### 8.2 测试台按钮

- 注入 1 行消息
- 注入 2 行：音乐 + 消息
- 注入 4 行：通话 + 音乐 + 下载 + 消息
- 宿主断连 / 重启模拟
- 关闭注入，回 App API
- 清空测试数据

每个按钮都要打 `BIGINJ` 日志：`revision / rows / ack / frame / drawPath / fallback`。

### 8.3 验收矩阵

| # | 场景 | 通过标准 |
|---|---|---|
| 1 | 单行消息（注入关闭） | 现有 App API / 宿主单条不回归 |
| 2 | 单行消息（注入开启） | 只有一块大胶囊；小面板跟随；无空白玻璃板 |
| 3 | 音乐 + 消息 | 顺序、行高、缝、圆角与 App API 一致 |
| 4 | 四行满载 | 58dp × 4 + 6dp × 3；通话常驻；5 秒收其他行 |
| 5 | 逐行模糊 | 四行各自圆角，不是整块板；关磨砂走纯色 |
| 6 | 浅色壁纸 | 白字不压白底；深字/描影正确 |
| 7 | 行点击/按钮 | 消息跳转、音乐控制、通话接听/挂断、下载打开各一次 |
| 8 | 行横滑 | App 删行后宿主补位；无残影 |
| 9 | 宿主到点 | 与 App 计时同拍；只开一朵花 |
| 10 | 宿主重启 | App 350ms 内回落，无双大胶囊 |
| 11 | CLOSE ALL 双向 | 只收一次，ACK 不回声 |
| 12 | 小面板跟随 | 大胶囊加行/收行后 1 帧内贴到新底边 + 8dp |

## 9. 分阶段落地

### P0：宿主单窗 POC（不改默认行为）

- `InboxPanelView` 增加 `BIG` 模式，能用测试数据画 1/2/4 行。
- `HostBigCapsule` 建窗、逐行模糊、入场/退场。
- 测试台按钮走合成快照，App API 在 POC 期间隐藏。
- 验收：四行同窗、模糊、动画、点击事件、无崩溃。

### P1：消息 + 音乐真实数据

- `BigCapsuleMirror` 接 `MediaIslandView` 的消息 / 音乐更新点。
- `CapsuleRouter` 增加 `HOST_BIG`，只对 2 行以上生效。
- ACK 超时回落 App API。
- 验收：真实通知/音乐两行，小面板跟随，双大胶囊为零。

### P2：通话 + 下载 + 生命周期

- 接 `CallCapsuleRow` / `DownloadCapsuleRow`。
- 接 `CapsuleCountdown`、`CapsuleCommandBus`、`FlowerCarrier`。
- 验收：四行满载、通话常驻、5 秒收、CLOSE ALL 双向、花唯一。

### P3：灰度与默认

- Flyme 12 默认打开 `big_capsule_injection`；其他 ROM 先观察。
- 旧 `IslandView` 单条保留为兜底，不删除。

**进度（2026-12-09）**：默认值已落地 `IslandPrefs.defaultHostInject()` —— Meizu 品牌或 `Build.DISPLAY` 含 Flyme 时为 true，其他 ROM 仍为 false，等灰度。宿主没起来时由 `HostBigMirror` 的失败标记回落 API 自绘，不靠人工关开关。

启动时打一行自检：`SELF 注入自检｜开关=开/关 宿主=可用/未就绪 画法=宿主/API自绘 回落=API`，装完开机就能确认这台机器到底谁在画。

## 10. 风险与待拍板

1. **窗口类型**：首版 2038 是已验证路径，但可能被状态栏裁切；如果 POC 实测裁切，再开 2041 实验项。不要在首版同时跑两套窗口。
2. **单行是否注入**：已定（2026-12-08）——宿主接管中一律由宿主画，单行也走宿主大胶囊，不建单独开关。
7. **版本号**：已定（2026-12-08）——POC 包沿用 1.04.10 / vc375，正式发版时再升。
3. **状态模型**：P1 先在 `MediaIslandView` 的更新点接镜像，避免大拆；P2 再把四行状态抽成 `BigCapsuleState` 纯模型。若一开始就抽模型，工期会明显变长。
4. **导航行**：明确不进本版；后续单独评估 Flyme 实况与宿主注入的坐标/图标命中。
5. **逐行模糊性能**：四行一窗每 120ms 补刷一次区域，必须用 `rowsMoving()` 门禁；静止时不能持续刷 `setBlurRegions`。
6. **跨进程包大小**：封面图不超过 160px，单次快照控制在 200KB 内；超过时丢封面只发占位色，不能丢整行。

## 11. 性能定案（2026-12-09）

### 11.1 宿主 → App 必须走 Provider 直连

宿主面板上的每一次点按（`tap_app` / `tap_contact` / `del_app` / `clear`）都要绕 App 一圈：App 是权威，换层和开聊天都得它决定。原来这条回路走广播，实测**宿主发出 → App 收到稳定 489–516ms**，原因是 App 是后台进程，系统把广播排队了。表现出来就是「点了应用行，半秒后才开始退场」，跟动画、渲染都无关：

- 宿主换层时间轴实测 `起跑=0ms 首帧=1~3ms 600ms内帧数 59~73` —— 宿主只要拿到指令就立刻跑
- `panelShow 排队=2~5ms` —— App → 宿主这一跳一直是快的
- 只有宿主 → App 这一跳是 500ms，而且数值几乎不抖，是固定延后不是卡顿

**定案**：`IslandBridge.panelEvent` 不再发广播，改为 `ContentResolver.call` 直投 App 的 `CapsuleClockProvider`（`panel_event`），binder 进来后 `main.post` 到同一条 `handlePanelEvent`，和广播走完全相同的业务代码；直连失败才退广播，并把失败原因塞进回执日志。实测 `宿主发出→收到=1ms`，点按到换层约 10ms。

**2026-12-09 追加（用户定）**：宿主大胶囊的**回执**同样改直连。原来 `hostBigAck` 走 `sendBroadcast`，
后台 App 被系统排队实测 489～516ms（13:13 的 `+448ms`），还会整版丢（14:10 `已发=21 最近回执=20`）。
现在 `IslandBridge.hostBigAck` 先 `ContentResolver.call` → `CapsuleClockProvider`（`host_big_ack`），
失败才退广播；两条路都落到同一个 `IslandOverlayService.dispatchHostBigAck`，日志用 `via=直连/广播` 区分。

**放行规则**：Provider 只能被系统进程和自己调用。注意 **Flyme 上 SystemUI 的 uid 不是 1000**（实测 10083），所以白名单不能只认 `1000`，要按包名认 `com.android.systemui` / `android`，否则会被静默挡在门外、退回 500ms 的广播。

### 11.2 小面板入场时长

进场动画（`InboxPanelView` 的逐行左入）API 自绘和宿主共用同一段代码，参数统一在 `CapsuleSwipe`：

- `PANEL_LEAD_MS = 0`：没有大胶囊要排队时不再空等一拍
- `PANEL_ENTER_MS = 210`、`PANEL_STAGGER_MS = 35`：5 行≈350ms（原 90+320+90 错峰是 590ms）
- `PANEL_EXIT_MS = 170`：只给「换层」旧列右出用，整面板收起仍是 `EXIT_MS = 230`

### 11.3 退场行从第 0 帧起走快照底

真模糊的磨砂块是 SurfaceControl 上的矩形，要靠每帧一笔事务才追得上正在飞出的行；行飞出去、磨砂块还钉在原地，看着就是「半天不退」。所以只要行进入退场（换层右出、整面板右出），第一帧就切到快照底（`rowFadePlate` + `TAG_EXIT`），并且不进 `setBlurRegions`，新行落定后再换回真模糊。

### 11.4 点行即退只作兜底

`beginRowTapExit()`：点宿主行时不等 App 回话，先把这一列送出去（行留在列里，窗高不变）。直连通了之后 App 1ms 就回，正常路径上退场本来就会立刻起跑，这一手只在 App 没响应时保证「点下去有反馈」，不允许把它当成常态路径。

### 11.5 上滑口径（统一管理）

上滑任意一颗大胶囊行 = **只收这一行**，其他行和小面板都不动；只有它是最后一行时才整块收起。

| 行 | 宿主注入路径 | API 自绘路径 |
|---|---|---|
| 消息 | `hideMessage("宿主上滑")` | `hideMessage(...)` |
| 音乐 | `hideMusicOnly("宿主上滑", manual=true)` | 同 |
| 下载 | `hideDownload("上滑收起", keep=true)` | 同 |
| 通话 | `hideCall("宿主上滑收起")`（只收行、不挂断） | `leaveSplitRow → hideCall("上滑收起")`（12-07 口径） |

通话行曾是唯一的例外：宿主路径还停在 `hide(keepMessage=false)`（整块收），而且会被 `hide()` 里的「通话常驻」守卫原样挡回去 —— 结果既没收行也没收整块，只有本地淡出动画，快照一转行又回来，看着像「划不动」。2026-12-09 已改成和左右划同一条路。

### 11.6 直连的兜底与去重

直连是 binder 调用，App 万一被系统冻住会一直不回 —— 所以不能把它当成"一定成功"：

- 宿主侧 250ms 看门狗：没应答就补一条广播（`EXTRA_PANEL_DIRECT_ERR` 写"直连 250ms 未应答"）
- 同一次点按可能被"直连 + 补发广播"各送一遍，App 按 `sentAt` 在 2.5s 窗口内去重，日志里记 `去重：同一次点按重复到达`
- 补发的广播沿用原始 `sentAt`，所以 `宿主发出→收到=Nms` 量到的还是真实延迟，不会被补发那次刷新

### 11.7 打点保留

清掉了两条临时探针（`首帧可见`、`宿主换层 600ms 帧数`）；`点行即退` 那条记录留在宿主侧（本来就进不了 App 的日志流，无副作用）。

常驻打点只留 `CLICK 宿主面板 event=… 宿主发出→收到=Nms via=直连` 这一行：以后哪台机器上直连被打回广播，这条会立刻现形。

## 12. 术语与「音乐胶囊在屏时，胶囊盒怎么处理」

### 12.1 术语对照（2026-12-09 定）

| 说法 | 代码里的东西 |
| --- | --- |
| **胶囊盒** | 「花」：`FlowerView` / `FlowerCarrier` / `DockBus`，收起后停在顶部中间那枚（有消息是圆花+角标，只有音乐是 96dp 唱片胶囊） |
| **音乐胶囊** | 「音乐岛」：`MediaIslandView` 的音乐行（宿主侧是 `HostBigCapsule` 的 `music` 行），展开时一行 58dp，收起就是胶囊盒的唱片形态 |
| **小胶囊** | 小面板（`InboxPanelView` / `HostInboxPanel`）里的每一行 |

代码与链路日志里仍沿用 `花`、`FlowerCarrier`、`FLOWER` 这些旧标识，不再改名；只在文档和对话里用「胶囊盒」「音乐胶囊」。

### 12.2 结论：胶囊盒一直显示，不隐藏（2026-12-09 统一口径）

**规则**：除了「没有信息 **且** 没在播」，胶囊盒一直显示——应用盒、唱片盒、音乐盒都一样，**不藏视图、不停转、不清角标**。大胶囊只是叠在它上面，挪开/收起时胶囊盒原样就在，不重建、不闪。

三种形态（都归「胶囊盒」）：

| 叫法 | 长什么样 | 代码 |
| --- | --- | --- |
| **应用盒** | 应用旋转盘：一圈应用图标绕花心逆时针外的顺时针环 + 中心未读角标 | `FlowerView` 圆形分支（`drawIconRing` + `badge`） |
| **唱片盒** | 单独一个唱片底圆盘，不带封面、不带音柱 | `FlowerView` 圆形分支只走 `drawRecord`（`mediaActive=true`，无图标环/角标） |
| **音乐盒** | 左封面 + 中唱片盘 + 右音柱的 96dp 唱片胶囊 | `FlowerView` `pillMode` 分支（`drawPill`） |

两种画法的落点：

- **注入画法（宿主画，默认）**：`StatusBarIsland.setHostBigCovered()` 现在只记状态，不再把 `flowerHit` / `outBox` / `touchPad` / `cutoutPad` 设 `GONE`、不再 `stopSpin`；`showFlowerIfNeeded()` 也不再因「大胶囊在屏」提前返回。宿主大胶囊窗按层序天然盖在上面，看得见的是胶囊，底下那枚还在转、还挂角标。
- **API 画法（宿主失败回落）**：`MediaIslandView.ensureWindow()` 里 `DockBus.dock()` 在 `attachWindow()` 之前，胶囊盒垫在下面；音乐行独占时 `restY() = FlowerSlot.pillTop() + LiveReserve`，上沿与胶囊盒重合。同样不撤、不藏。

**唯一真收条件**：`FlowerCarrier.refresh()` 里「没消息 **且** 没在播」→ `hide()`：撤窗、清角标、通知宿主收花。

### 12.3 手势收起的口径（2026-12-09 定）

- **上滑/横滑只收被划的那一行**：其他行、小胶囊都不动。
- 划走的是最后一行（整块没了）时，大胶囊收起**也不联动收小胶囊**：
  `MediaIslandView.hide()` 的 teardown 里 `onBigPanelClosed`（= `closeSmallCarriers` + `panelHide`）在手势来源时跳过，日志记 `手势收起，小胶囊保留`。
- **退场途中新开的面板不联动收**：退场是 230ms 动画，这期间用户点花会开小面板；teardown 用 `DockBus.lastPanelOpenAt > hideStartedAt` 判断，跳过 `onBigPanelClosed`（日志 `退场途中新开了面板…不联动收`）。

### 12.4 上滑动画只跑一遍（2026-12-09 定）

宿主侧上滑原来会跑两遍 + 中间闪一下，两个原因都修了：

1. `HostBigGesture` 松手先本地 `fadeUpRow`（28dp 上浮淡出，跟手不等快照），App 的移除快照到手时**只有几十毫秒**，`HostRowWindow.finishGestureExit` 见 alpha 还没到 0，就又起一段 `rowSwipeOut` —— 两段动画叠着跑。现在上浮动画登记在 `HostRowWindow.startRiseExit()`，`finishGestureExit` 有它就直接「等它跑完再摘窗」，不再叠第二段。
2. `releaseRowDrag` 无条件 `springBack()` + 310ms 后 `snapToBase()`：`snapToBase` 会把 `row.alpha = 1f; row.translationY = 0f`，已经淡完的行被复亮一次（就是「闪一下」），`springBack` 又把窗拽回原位（第二遍上滑）。现在划走的行传 `spring=false`，既不回弹也不复亮；`snapToBase()` 自己也加了 `isGestureExiting` 守卫。

### 12.5 面板展开后马上被收（2026-09 排查结论）

两个来源，都修了：

1. **整组计时里留了陈旧的 `hostPanelOwner` action**：宿主自己把面板收掉（大胶囊到点 `hideHostBig → HostInboxPanel.hide`）时 App 不知道，`panelAction` 还挂着、`isPending()` 为真；下一次点花 `showPanel` 判成「原地刷新」沿用旧 deadline，面板刚展开就被收。现在宿主收面板会回一条 `panel_hide`（`HostInboxPanel.reportSelfHide`），App 收到只清计时归属、不回发 `panelHide`；`handlePanelEvent` 的 `hide` 分支也补了 `CapsuleCountdown.hidePanel(hostPanelOwner)`。
2. **挂断后的退场竞态**：`hideCall` 走 230ms 退场，退完 `hide()` 的 teardown 调 `onBigPanelClosed`；用户在这 230ms 里点花开的面板会被这一次收起带走。现在用 `DockBus.lastPanelOpenAt`（点花时刻）对比 `hideStartedAt`，退场之后才开的面板跳过联动收。

### 12.6 拖动胶囊不收、松手重置（2026-12-09 定）

口径：**手指按住/拖动大胶囊或小胶囊期间，不许到点收胶囊；松手后整组从零重数一段。**

原来实现是「本进程停表 + 给另一个进程发一条计时事件」，但宿主侧（SystemUI 进程）几个发送点把方向写成了 `toSystemUi = true`——在 SystemUI 里等于**发给自己**，App 那套 `CapsuleCountdown` 根本没收到 DOWN，拖着拖着到点就把胶囊收了，松手也无从重置。

修法：

1. `IslandBridge.capsuleTimer()` 不再信调用方传的方向，按「自己在哪个进程」推对面：包名是模块包 → 发 SystemUI，否则 → 走 `CapsuleClockProvider` 直投 App。日志加 `TIMER 宿主→App 按下暂停（拖动开始）／松手重置 Nms`。宿主行窗、宿主小面板、App 行面板的按下/抬起全部走同一条。
2. 宿主 `HostBigCapsule` 的「停留到点」在 `HostBigGesture.isTouching()` 时**直接跳过、不重排**（原来只做 60ms 重试推迟，松手立刻把胶囊收走）。
3. 宿主小面板的到点收起同理：手指按着就跳过，把 panel action 挂回去，松手 `touchUp` 从头重数。

### 13 实况让位：只在展开时让（2026-12-09 定）

> ⚠️ **本节口径已被 §20 取代（2026-12-13 dev-699 定稿）。** 保留原文只为追溯判断过程；
> 「只在展开时让」这条前提本身已被实测否定 —— 实况卡在屏整段时间都需要让，收起要跟到缩成胶囊那一刻。

口径：**实况通知只是状态栏里那颗胶囊时不让位；点开成悬浮快捷控制窗口才让位，让位高度按弹窗实际压下来的像素算。**

为什么不能用现成的两个信号：

1. 通知 extras 里没有「展开态」——`notification.live.capsuleStatus` 只有 0/1（画没画在状态栏），展开是 SystemUI 自己 UI 的状态。
2. `statusBars` inset 也不变——展开是 SystemUI 的一扇**悬浮窗**（魅族文档：点击胶囊可展开悬浮快捷控制窗口），不是状态栏变高。

做法（`LiveWindows`，只跑 SystemUI 进程）：

- 钩 `WindowManagerImpl.addView` / `WindowManagerGlobal.addView`，把每扇窗登记进弱引用表；
- 700ms 一轮：挑「贴顶（容 120dp）、比状态栏高、名字含 live / capsule / 实况」的窗，`弹窗底边 − 状态栏基线` 就是让位高度，0 = 没展开；
- 变了才回告 App（`CapsuleClockProvider.METHOD_LIVE_STATE` → `LiveReserve.hostExtraPx`），差值 >4px 才触发重排，避免展开动画期间抖；
- `LiveReserve.px()`：有宿主实测就只认它（0 就是 0）；宿主没回（模块没进 SystemUI）才退回 insets 实测、再退回「条数 × 设置 dp」。

诊断：`实况高度源` 多两行 `实况弹窗：Npx（哪扇窗）` 与 `实况窗候选：…`（当前所有贴顶窗的类名/位置/高度）。名字认不出来时不会乱让位，照这一行补关键字即可。

### 13.1 实况探测补两条（2026-12-09 实测后）

- **不止独立窗**：`LiveWindows` 同时扫状态栏容器视图树（`StatusBarIsland.statusBarRoot()`），
  弹窗是状态栏窗内一层时也能量到（`树:<类名>` 出现在 `实况窗候选` 里）。
- **低于 16dp 不算展开**：常态那颗胶囊本来就比状态栏高几 dp，低于 16dp 一律当 0，免得胶囊盒天天挪几像素。
- **30 秒滚动记录**：诊断多一行 `近30秒：10:59:12 LiveCard → 96px`，展开完马上收起也能翻到账。

### 13.4 判据落定：窗口表里的实况卡浮层（2026-12-12 dev-577）

> ⚠️ **本节判据已作废。** `type=2005`(390x119 / 880x182) 后来被证实是导航刷新提示层，不是实况卡；
> 卡片本体是 `2040 NotificationShadeWindowView` 里的 `ExpandableNotificationRow`。见 §20。

`TouchHandlingView`、簇高、组可见性、遮罩、宿主 SurfaceView 全部作废后，从 SystemUI 进程的 `WindowManagerGlobal.mViews / mParams` 直接摊窗口表，找到了真正的卡：

- 收起态：`2005:880x182@0,193` 不存在；
- 展开态：`2005:880x182@0,193` 出现，**底 = 375**，持续 3.16 秒后消失；
- 全程 `栏 = 84` 不变，与通知栏开关无关；其它八扇窗（含两扇 `2024:1080x174 RegionInterceptingFrameLayout`）一动不动。

口径改为：

1. 判据 = 窗口表里存在 `type=2005`、宽 ≥ 600、高 100～700、贴顶（y < 400）的浮层；
2. 让位 = `底边 − 状态栏基线 + 8dp`（本机 375 − 84 + 22 = **313px**），浮层消失即归 0；
3. 探针 100ms 采样，变化即 `probe_state(role=cardwin)` 直推 App，不再等 700ms 轮询；
4. 常驻让位 268 退为「卡窗判据没报过真值」时的兜底，默认关；
5. 判据未命中过时，仍走原 insets / 条数链路，避免一刀切成 0。

### 14 拖动暂停不许留死（2026-12-09 修）

现象：诊断里 `计时闸门：已暂停（按住中）` 在手指早离开后还挂着（11:28 上滑收行、11:29 仍是「按住中」），整组计时再也不排，胶囊到点不收。

根因是一条链：`HostBigGesture` 按下时用 `if (!panel.isPausedByTouch())` 决定要不要 `pauseGroupByTouch()`。只要**历史上漏过一次 UP**，`pausedByTouch` 就一直是 true，之后每次手势都跳过暂停、`paused` 局部标记也停在 false，抬起时自然不再发 UP —— 暂停状态被永久锁死。

改法（统一口径，宿主行窗 / 宿主小面板 / App 行面板一致）：

1. 一次手势 **必发一对 DOWN/UP**：按下无条件 `pauseGroupByTouch()`，抬起无条件 `resumeGroupByTouch()`；重复的 DOWN/UP 对计时器是幂等空操作。
2. 宿主行窗记 `touchPausedAt`，快照每次落定跑一次 `resumeIfStaleTouch()`：暂停挂超过 12 秒、当前又没有任何手势 → 补一次松手，日志 `拖动暂停超时 Nms（漏了 UP），补一次松手`。

### 13.2 实况弹窗可能在通知中心那扇全屏窗里（2026-12-09 补）

11:38 截图：展开的实况卡「卫星信号弱 / 请步行到开阔地带」正好压在胶囊盒位置（花窗 132×132 @(474,-21)），但那一版探针没认出来。原因：窗口扫描把「高过屏 70%」的窗整扇跳过，而 SystemUI 的实况卡/悬浮卡很可能就画在**通知中心那扇全屏透明窗**里 —— 窗被跳过，里面的视图自然也没扫。

改法：
- `LiveWindows` 对**每扇登记窗的子树**再扫一遍 live 名字（`isShown` 分支剪枝，单窗 320、整轮 1600 视图封顶）；
- 装钩子时用 `WindowManagerGlobal.mViews` 补一次种，模块后于 SystemUI 启动也能把已存在的窗（状态栏、通知中心）登记进来；
- 诊断 `扫=<状态栏树>/<其他窗子树>`，`实况窗候选` 出现 `窗树:<类名>` 就是这条命中的。

### 13.3 实况探针再加「全窗清单」与 10 分钟露面记录（2026-12-09）

11:44 诊断：`登记=12`、`扫=108/19`、`近120秒` 里没有 195px 高、y≈95 的那张卡（11:38 截图里的「卫星信号弱」卡片），说明它既不在状态栏树里，也不在那 12 扇已登记窗的子树里 —— 或者出现时间早于 120 秒窗口。

这一版把探针摊开：
- **全窗清单**：诊断直接列出 12 扇窗的 `名称(type,显/隐,h,y)`，一眼看出通知中心那扇全屏窗到底在不在登记表里；
- **露面记录留 10 分钟**（最多 12 条），窗口「由隐变显」也记一笔（`lastShown` 变化），卡片一闪而过也能翻到；
- **补种数** `种=N`：`WindowManagerGlobal.mViews` 补种成功几扇。

判读：卡片出现后在 10 分钟内截诊断，`全窗` 里多出来的那扇（或 `近10分钟新出现` 里的条目）就是它。

## 15. dev-386：注入下的「调整页预览」与「上划跟手」

### 15.1 调整页没有预览

两个原因叠在一起：

1. `MediaIslandView.mirrorTick()` 的早退分支只做 `setMirrorHidden(true)` 就 return，**没有 poke**。
   第二局以后（`mirrorArmed` 还是上一局的 true、`mirrorMode` 已随收窗复位）正好走进这条分支：
   App 窗灭了、宿主手里还是空快照，屏上什么都没有。
2. `reflowForConfig()` 只挪 App 那扇（隐身的）窗，没有把新几何推给宿主；调整页每拖一格
   宿主那份快照的 y/宽都不变，预览自然不动。

修法：早退分支补 `HostBigMirror.poke(context)`；`reflowForConfig()` 末尾补 `mirrorTick()`；
快照带 `adjust` 标志，调整页的示例 `place()` 不走 220ms 补位动画，配置改一格就当场到位。

预览仍然用同一扇 `MediaIslandView`（不另做预览窗）：注入开着时由宿主照着同一份快照画，
写出的是真实胶囊的几何与材质。

### 15.2 上划不跟手 / 过门不淡出 / 没过门不回弹

根因在「手势挂在哪扇窗上」：行 View 跨局复用（`HostBigCapsule.rowViews` 常驻），
行窗每次收起都 `windows.clear()`、下一局新建。`HostBigGesture.attach()` 原来只记
「这行挂过没有」（`WeakHashMap<View, Boolean>`），第二次以后直接 return ——
监听闭包攥着的还是上一局那扇已经 `dismiss()` 的窗。
表现：按下能停表、`drag_v` 也回传 App（`已执行=true`），但宿主窗一动不动。

修法：判据改成「这行挂的是不是**当前**这扇窗」（`WeakHashMap<View, WeakReference<HostRowWindow>>`），
行窗换实例就 `bindTree` 重挂一遍，并记一条 `TOUCH 行窗换实例，重挂手势 key=… 旧窗=… 新窗=…`。

判定、阈值、曲线、跟手规则依旧全部取自 `BigCapsuleGesture` / `CapsuleSwipe`，
不新增第二套口径。


## 16 入场落位为什么「跳」（13:13:47 那一局的复盘）

日志里的三处关键数字：

- `47.582 GEOM 小面板 y=352`：这一拍还没宿主的底边，面板按**盘上配置**直算
  （`capsuleYDp 62 + 58 + 8 = 128dp = 352px`），说明这一局的落位口径是 62dp（顶边 170px）。
- `47.596 BIGINJ 首帧快照 rev=119`：建窗流程还没跑完（`根窗=null、params=null`），
  `mirrorModel()` 只能走「配置直算」兜底。旧代码这里读的是 `lastSnapshot.yDp`——
  **上一局的值**（90dp，247px）。5ms 后的 rev=120 才按实测窗校正到 170px。
- `47.647 ENTRY 整窗入场 fromX=-1080`：App 这一局真的起跑了；`47.601` 却已经
  「写手=宿主→App 隐身到底」，比宿主首帧回执（48.094，+448ms）早了 490ms。

三件事叠在一起，屏上就是：**空 490ms → 在旧位 247px 冒出来 → 220ms 补位动画滑到 170px
→ 同时宿主首帧又把入场从屏外重飞一遍**。用户看到的「开始位置会跳」是这三段里的后两段。

根因（全部是「没等对方口径就自己先动」）：

1. **落位读了上一局的 `lastSnapshot`**。`mirrorModel()` 的兜底分支在窗还没建好时执行，
   而 `lastSnapshot` 要到 `show()` 才更新，所以第一帧永远带的是上一局的位置。
   修法：兜底改读 `IslandPrefs.load(context)`（盘上当前配置）；`ensureWindow()` 入口就
   `lastSnapshot = snapshot`，后面所有 `windowWidth(lastSnapshot)` 一并换成新口径。
2. **App 在没拿到回执时就隐身**。早退分支只看 `mirrorArmed`，不看「这一局宿主认领了没有」。
   修法：`windowBornAt` + `confirmedSince(max(mirrorArmedAt, windowBornAt))`，
   回执没到就保持 App 亮着（并继续 poke），回执到了由 `noteAck(shown=true)` 反过来叫醒
   `refreshHostMirror()` 再隐身。1.2s 无回执的看门狗还在，宿主真死了照样回落。
3. **宿主首帧把入场从 0 重播**。`HostRowWindow.enter()` 把负 delay 一律 `coerceAtLeast(0)`，
   `enterAt` 只当延迟用、不当进度用。修法：`rowInX(startFraction)`，按
   `-delayMs / ENTER_MS` 从 App 已经飞到的进度续跑；≥100% 直接落位。
   同时 `flushModel` 的签名加上 `enterAt`，入场起跑那一刻 `mirrorTick()` 补发一拍，
   保证宿主首帧拿到的 `enterAt` 不是 0。

口径不变：App 是权威（位置/计时/行序），宿主只照着同一份快照画；
「写手交接」的判据从「开关开着」收紧成「这一局宿主回过 shown=true」。

## 17 「新消息出现两颗胶囊」：拆窗的行入场在宿主接管后还在点亮

13:29:34 这局日志的骨架：

- `34.987 SPLIT 消息行独立窗 y=170 x=-1080`：这一局走拆窗模式（`主窗行=0 拆窗=1`），
  行只活在自己的那扇 `CapsuleRowWindow` 里，主窗是 0 高锚点。
- `35.029 行窗放行 第1颗` / `35.030 行窗入场 from=-924 → 0 时长=320`：App 的拆窗开始左入。
- `35.040 写手=宿主→App 隐身到底`：宿主首帧回了（`35.041 ACK rev=67 +3ms`），
  `setMirrorHidden(true)` 把拆窗 `setForcedHidden(true)`、alpha 写 0。
- 但 `35.039 宿主大胶囊在屏` 之后，宿主那颗也从屏外飞进来（首帧快照 `enterAt=0`）。
  同一时间 App 拆窗的行入场还在跑。

为什么 alpha 被写回 0 又亮起来：`CapsuleRowWindow.applyFrame()`（行入场的逐帧写窗）
当时只写 `p.alpha = alpha`，不看 `forcedHidden`。`setForcedHidden(true)` 写的那一次 0
下一帧就被动画覆盖成 0.05、0.1……320ms 里 App 的拆窗行照常淡入、照常滑到落点，
和宿主那枚叠在一起 —— 屏上就是**两颗一起出现**。

修法（POC88）：

1. `applyFrame()` 写 alpha 前先看 `forcedHidden`：隐身期间只允许 0，逐帧也不许点亮。
2. `setAlpha()` 同样受 `forcedHidden` 约束（回弹/补位动画也不能把它点亮）。
3. `setForcedHidden(true)` 直接掐掉正在跑的 `enterAnimator`，把 `x` 落回 `baseX`，
   别让窗「隐身地」继续滑到落点，下次解除隐身时位置是错的。

口径：注入开着且这一局宿主已回执时，App 的窗（主窗 + 所有拆窗）都只是量位用的锚点，
**不入场、不淡入、不写 alpha**；屏上那一次入场动画只归宿主。

## 18 写手与回执：按统一管理收口（2026-12-09 用户定）

POC87 为了消「空一下再出现」，把隐身改成了「等宿主首帧回执到了再藏 App」，
又加了「App 飞到一半、宿主接着飞」。这两条都让回执参与了「谁来画」，
和 §7.1「回执不用来切换写手」相悖：App 先画、宿主后画，于是出现「跳」和「两颗一起出现」。
本节把这两条撤回，规则统一为用户原定口径：

| 条目 | 规则 |
|---|---|
| 谁画 | 通知到达时判定：注入通过 → 宿主画；没通过 → API 画。一局内不换人 |
| 回执用途 | 只判断宿主是否故障 |
| 故障判定 | 1.2 秒没回执 = 失败一次；连续两次才回落 API 画（宿主完全没响应时约 2.4 秒，期间屏上无胶囊） |
| 入场 | 只归宿主，放一次；新窗口这一拍「让位锁」还挂着时，宿主推迟 `Y_SHIFT_MS`(190ms) 再飞——先下移让位、再入场，不同时动 |

| App 的窗 | 照旧建，透明、只量位；宿主接管后拆窗不得被入场动画点亮（§17） |

实现对应：`MediaIslandView.mirrorTick()` 早退分支直接 `setMirrorHidden(true)`；
`HostBigMirror` 的看门狗同一时刻只挂一个计时，超时累加 `failCount`，满 2 才 `fail()`；
`CapsuleAnimator.rowInX` 不带「续跑进度」参数。保留的只有两处纯修正：
首帧落位读盘上当前配置（§16 第 1 条）、拆窗隐身期间不写 alpha（§17）。

### 18.1 回执必须「每版都回」，小面板才拿得到新底边（2026-12-09）

14:10 那一局暴露两件相互牵连的事：

1. 宿主对某一版快照没回执（`已发=21 最近回执=20`），App 600ms×2 判失败，小面板误回落。
   根因在 `HostBigCapsule.ackFirstFrame()`：先写 `ackedRevision = rev`、再判 `窗口 attach`，
   50ms 兜底那次如果窗还没挂上就直接 return，这一版从此不会再回。
   修法：先判 attach，挂上了才记账。
2. 行被划走后大胶囊变矮（4 行 857 → 3 行 681 → 2 行 505 → 1 行 329），
   宿主没回新帧，`hostPanelY()` 读到的还是上一版底边，小面板就停在旧位置，空出一整行。
   修法：宿主回执龄期超过 500ms 且 App 记的行底比宿主上报的更小时，用 App 的行底兜底。
   口径不变：宿主在画时以宿主帧为准，只有它旧了才由 App 兜。

### 18.2 回执直连与入场顺序（2026-12-09 用户定「甲」）

- 快照 `App → 宿主` 一直是广播，实测 2～5ms，够快，不动。
- 回执 `宿主 → App` 改直连（`host_big_ack`），广播只作兜底；`600ms×2` 的故障判定从此才算得准。
- 回执落地统一到 `dispatchHostBigAck`，直连/广播只差日志里的 `via`。
- 入场顺序：`mirrorModel()` 在 `DockBus.deferEnter` 为真时把 `enterAt` 设为
  `now + Y_SHIFT_MS`，宿主据此把行入场推迟 190ms，等小面板让位动画跑完再飞进来。

### 18.3 动画时间量与放行闸门（用户定，2026-12-09，POC94）

先算四段动画的时间量，再决定能不能放行；下移/上移的胶囊只要会碰到右出/左入的胶囊就不放行，
实在避不开就串行（下移完成再左入，或右出完成再上移）。

| 动作 | 时长/曲线 | 关键时间点 |
|---|---|---|
| 下移（小面板让位） | 190ms 减速 | 面板顶越过「大胶囊底边」约 108ms（1 行）/ 120ms（2 行） |
| 左入（大胶囊） | 320ms 减速 | 右缘约 20ms 即进入面板横向范围，只能按纵向让位放行 |
| 右出（被划走的行） | 230ms 加速，每行错 60ms | 离开面板横向范围约 204ms，出屏 222ms |
| 上移（补位） | 190ms 减速 | 第一帧即进入右出行的槽位，与右出必撞 |

闸门：
1. **下移 → 左入**：小面板在屏时，大胶囊起跑推迟 `CapsuleSwipe.yieldClearMs(大胶囊高)`（按减速曲线反算，
   下限 80ms）；让位锁那条路（真实通知）面板让完由 `startDeferredEnter` 放行，不再叠加推迟
   （`yieldSettledAt` 400ms 内不重复计）。测试台直发消息不挂让位锁，也按本条算。
2. **右出 → 上移**：有行右出时，存活行补位推迟 `230ms + 60ms × (右出行数 − 1)`，右出完再上移。

### 18.4 面板在屏状态归一口径（用户定，2026-12-09，POC96）

「小面板是否在屏」只保留一份状态、一个写入口：
- 存储：`DockBus` 按 owner 分槽（host / api / hostview），`smallPanelShowing` 是只读汇总；
- 写：`DockBus.setSmallPanelVisible(visible, owner)`，App 侧只由命令层调用（panelShow / panelHide）；
- 读：App 的入场闸门、`holdPanel`、宿主只读，不反查对方进程；`hostPanelActive` 只是 host 槽的视图。

入场时刻仍由 App 算好放进快照 `enterAt`，宿主只按 `panelShow` 几何 + `enterAt` 执行。

### 18.5 旧状态栏注入不再补画大胶囊（用户定，2026-12-09，POC97）

注入开着时，大胶囊只由「App 快照 → HOST_WINDOW」这一条路画。
旧 `IslandSystemUiHost.show()/showMessage()` 的 statusbar_injection 兜底在 `hostBigInject=true` 时直接返回，
不再画第二颗；`HostBigCapsule` 首帧成功时顺手收掉可能先冒出来的注入那颗（花保留）。
原因：状态栏那条只有 ~34dp 高，62dp 胶囊被裁、位置贴状态栏，屏上就是「一颗很高 + 一颗正常」。

### 18.6 宿主失败必须真收窗再回落（POC102）

口径本来就有（一局内不换人，宿主失败两次才回落），但实现上漏了两步，等于没生效：
- `HostBigMirror.fail()` 只置 `failed`、刷一下 App 面板，**没通知宿主收窗**；
- `mirrorTick` 的「保持宿主画」守卫只看「开关开着 + 有行」，没排除 `failed`，
  `fail()` 之后紧接着就被它拦回去（14:29 日志 `退回 App 自绘` 后紧跟 `保持宿主画`）。

修法（两处，均在 App 侧，不动宿主）：
1. `fail()` 里补一次 `poke(ctx)`；`poke` 在 `!active`（含 failed）时发的就是空快照，宿主收到即收窗。
2. 守卫加 `!HostBigMirror.isFailed()`；真失败才允许收回，回执抖动照旧保持宿主画。
3. 收回分支里，`failed` 成立时再 `poke` 一次并打 `失败收回自绘：App 亮 + 通知宿主收窗`。

这样失败回落是「先收宿主窗、App 亮」的顺序，不会出现两套像素叠在同一排。

附：行窗 86dp（58dp 行 + 28dp 上浮余量）与逐行磨砂区（58dp 行矩形、行距 64dp）经核对均无互压：
窗顶部空白带没有挂触摸监听，可触区只有行本身；磨砂区之间是 6dp 空隙，不相叠。这两条不做改动。

### 18.7 测试台不再直塞快照（POC103）

`host_big_1/2/4` 三种测试全部改走 App 真实链路（真消息 / 下载+消息 / 通话+音乐+下载+消息），
`showHostBigPoc` 直塞 `HostBigSnapshot` 的函数已删除。
理由：直塞时 App 没有这一局的模型，划行只回来事件、没人改行序，宿主拿不到新快照，
「上方收走、下方补位」这条永远测不出来；四行满载的补位/计时同理。

### 18.8 音乐行到点收掉后不因刷新重建（用户定，2026-12-09，维持现状）

整组到点把音乐行收掉后（只留花、音乐继续放），以下刷新一律不重建音乐行：
- 同一首歌的进度/歌词刷新；
- **同一会话换下一首**（`trackKey` 变）——用户明确不要因为换歌就弹回来。

只有这几种才放行：用户点花（`force`）、换会话/换播放器、距到点 ≥1.5s 的暂停→播放（1.5s 内算收行摘 controller 的抖动）、清空/dismissAll。
这条是口径，不是缺陷；后续不要以「换歌了胶囊没弹」为由改它。

### 18.9 下划带动小面板跨进程（POC104）

口径「大胶囊下划包含小胶囊」两边都要成立，但 `DockBus.panelGroupDrag` 是**进程内静态**：
- 小面板在宿主画（`HostInboxPanel`）：本地回调在，`HostBigCapsule.dragRow` 直接调；
- 小面板在 App 画（API 回落）：宿主进程里那份回调是 null，以前就断在这里——大胶囊下拖、面板不动。

补法：本进程没有回调时，`IslandBridge.panelGroupDrag/Release` 发显式广播到 App，
App 的 `IslandOverlayService` 收到后调本进程 `DockBus.panelGroupDrag/Release`。
拖动按 16ms 节流；松手不受节流，必须发，否则面板不回弹/不清空。
宿主侧有本地回调时不发广播，避免两套面板同时被动。

### 18.10 承载模式四档（用户定，2026-12-09，POC106）

设置页「胶囊承载」由固定文案改为四选一，存 `carrier_mode`：

| 模式 | 大胶囊 | 小胶囊 | 回落 |
|---|---|---|---|
| 自动（默认） | UI 注入 → 公开 API → 旧岛窗 | 宿主面板 → AppRowPanel → InboxPanelView | 逐级 |
| 强制 UI | 只走 HOST_WINDOW | 只走 HOST_PANEL | 不回落 |
| 强制公开 API | 只走 MediaIslandView（App 不隐身，拆窗照常） | 只走 AppRowPanel | 不回落 |
| 强制 App 自绘 | 只走 MediaIslandView（拆窗照常，材质走快照） | 只走 InboxPanelView | 不回落 |

配套口径：
- **「接管状态栏」就是 UI 注入这一级的开关，默认打开**；关掉就没有 UI 承载，自动模式从公开 API 开始。
- 删掉「大胶囊交给状态栏画」这个独立开关；`host_big_inject` 不再读，改为推导：
  `接管状态栏 && (模式=自动 || 模式=强制UI)`。
- 强制的那一级起不来就留花、不换承载（日志 `承载模式=x 强制不回落`）。
  例外：强制 UI 但接管关掉时，UI 这一级不存在，按用户口径从 API 起、再回落 App。
- 宿主进程读不到 App 的 prefs：`carrier_mode` / `host_big_inject` 随 CONFIG 广播一起带（`EXTRA_CARRIER_MODE` / `EXTRA_HOST_BIG_INJECT`）。
- 旧状态栏注入（`IslandSystemUiHost` 的 statusbar 兜底）只在自动模式允许；强制 UI 交给 HOST_WINDOW，强制 API / APP 不许它补画。


## 19. 承载分档下的统一口径（2026-12-11 用户定）

### 19.1 统一的是哪几层

| 层 | 是否统一 | 落地 |
|---|---|---|
| 动画 | **统一** | `CapsuleSwipe` 一套参数：入场 320ms、退场 230ms、上浮 190ms、回弹 220ms、Cascade 60ms；三档不各写 |
| 行为 | **统一** | 点行、上滑、横滑、拖动带动小面板、超时收起、通话常驻，全走同一条状态机 |
| 样式 | **统一** | 行高 58dp、圆角=行高/2、分开外观行距 6dp、一行一枚胶囊 |
| 材质 | **不统一** | UI 注入=宿主 `setBlurRegions`；公开 API=窗级 `setBackgroundBlurRadius`；App 自绘=快照玻璃 |

用户口径（2026-12-11）：「app 自绘肯定不会模糊，是兜底用的，材质无所谓；但样式肯定需要一样的，动画和行为要统一。」
所以不要再试图把材质拉齐，也不要用材质差异去反推承载分档。

### 19.2 一窗几行决定窗级模糊

- `setBackgroundBlurRadius` 只认窗口 outline，一窗多行一定糊成一整块板（行缝、圆角外全被填平）。
- 一窗一行 → 开窗级模糊，行透明；
- 一窗多行 → 窗半径 0、窗背景透明，行各自铺材质。
- 判据用 `visibleRowList()`（主窗实际在屏行数），**不得用 `content.childCount` 猜**。
- 「强制 App 自绘」在代码里就是 `MediaIslandView`，拆窗与公开 API 档完全一致（一行一窗）。

### 19.3 半径只有一个出口

- `MediaIslandView` 的所有窗级半径设置收口到 `syncWindowBlurForRows(force)`；
- `InboxPanelView` 收口到 `panelRealBlur` + `applyWindowBlur`；
- 其它地方不得再各写一份 `if (multi) 0 else px`。历史上两处手写半径与单一出口打架，导致退回分支清不掉整窗模糊。

### 19.4 能力与状态分离

- `GlassStyle.nativeBlur` = 这台机器**能不能**设半径（能力），与当前行数无关；
- `windowBlurOn` = 本窗**此刻**是否真的开着（状态）；
- 主窗行材质看状态，拆窗行 `CapsuleRowWindow` 看能力。
  混用会让「主窗暂时 0 行」把能力判死，拆窗行跟着全变快照。

### 19.5 自绘档的边界

- 不调用 `setBackgroundBlurRadius`，材质走快照玻璃；
- 拆窗、动画、行为、样式与强制 API 档完全一致；
- `pumpRowRegions` 直接跳过，不去每局撞一次拿不到的隐藏 API；
- 真逐行模糊只有三条路：宿主代发 `setBlurRegions`、一行一窗吃窗级模糊、注入档本身。自绘多行不在其中。

### 19.6 建窗保守

- 建窗时行还没量出来，一律按「多行」建：窗背景透明、半径 0；
- `root` 赋值后立刻 `syncWindowBlurForRows(force = true)` 重落一次，避免第一帧闪一块整窗底色。

## 20. 实况让位定稿：按通知行底边、两个固定档（2026-12-13 dev-699）

### 20.1 结论

实况卡不是浮窗，是**通知面板窗（`ty=2040 NotificationShadeWindowView`，1080x2400）里的
`ExpandableNotificationRow`**（970x269）。它在屏就让位，缩成状态栏那颗小胶囊就归位。
让位值只有两个固定档，不跟行底连续变。

| 场景 | 行底 | 让位 |
|---|---|---|
| 一张自造卡 | 393 | **236px**（86dp） |
| 一张真机导航卡（百度地图骑行） | **337**（截图量到 338） | **236px**（86dp） |
| 两张卡 | 634 | **478px**（174dp） |

分界踩在 **396**：行底超过就进高档。中间值统一往高档靠，宁可多躲不留半截。

真机导航卡比自造卡矮一整截（213 vs 269），所以「展开态」门槛不能用自造卡的 393 反推 ——
详见 §20.9。

### 20.2 探针链路（SystemUI 进程 → App）

1. 慢扫 400ms：`scanShadeRow()` 遍历窗表，认 2040 里 `类名含 NotificationRow`、宽 >600、
   高 90~700、alpha >0.3、`y < 860` 的行，**取最底那行**的底边，缓存 `rowRef`。
2. 快判 60ms：`sampleCachedRow()` 只读缓存行的 `isShown / 宽高 / getLocationOnScreen / alpha`，
   不遍历子树。`alpha ≥ 0.9` 时顶钳到 124（卡恒定贴 124/125），否则用真实 y 跟随动画。
3. 行底变化 ≥2px 才推 `probe_state(role=row)`；**行值静止时每 500ms 补一次心跳**，
   否则 App 侧会把它当过期。行读不到时推 `rowBottom=0`。
4. 一律**不跨进程传毫秒数**（`rowGoneMs` 那套已被证明会被下一拍旧值打断）。

### 20.3 两个门槛，语义不同，不许合并

```
SHRUNK_TOP_PX       = 290   // 收起：行底 ≤290 → 卡已缩成小胶囊，当拍归位
MIN_AVOID_BOTTOM_PX = 280   // 让位：行底 <280 才不值得躲
EXPAND_BOTTOM_PX    = 300   // 展开：行底 >300 才算「卡在屏」，真卡 337 命中、贴顶 284 不命中
```

贴顶实测值是 **284**，落在两者之间。曾把两者合并成 280，结果 284 能继续让位但收不了，
只能等面板窗隐藏，回位延迟 550ms。

### 20.4 收起判据（`cardGone()`，顺序不能换）

1. `collapsedActive()` → 本局已判收起且锁未过期
2. 行缺失 ≥1200ms 且还没归位
3. 2040 面板窗报「不在屏」（持久状态，不过期）
4. 见过展开态（行底 >300）且行底 ≤290 → 当拍收起

**有效行到达时先 `rowEmptySince = 0` 再判收起。** 否则上一局的计时器会把新卡吞掉 ——
表现是「有时好有时不好、有时完全没反应」，本质是陈旧计时器超过 1200ms 才失效，
而两次卡间隔恰好在边界两侧。

### 20.5 折叠锁（`cardCollapsed`）

- 上锁条件：判定卡缩成胶囊
- **寿命 1.2 秒，由 `collapsedActive()` 自行判过期**，不靠任何回调解锁
- 三个读取点（`cardGone` / `cardRowHold` / `onCardRow`）共用同一个判定

不能把解锁只写在 `onCardRow` 里：`cardGone()` 排在它前面，三分钟没卡时回调一次不来，
锁就永久有效，新卡一到先撞锁、让位根本执行不到。

### 20.6 不让位原则（四条）

1. 非 Flyme 系统不让
2. 没有实况通知不让
3. 卡片不在屏不让（收起 / 跳转应用 / 面板窗消失）
4. **卡不压到胶囊不让**：卡底收在静止顶 178 之上才成立；当前两种卡顶恒 124，必然压到，
   这条只在卡跑到屏幕下半区时生效

### 20.7 证伪清单（别再试）

| 信号 | 实测结论 |
|---|---|
| `ty2000` 栏窗高 2400→84 | 撑高发生在卡出现前 12 秒，是大面板/胶囊动画容器撑的，与卡无关 |
| 2040 可见性单独用 | 行消失后 400~520ms 才隐藏，等它等于白等半秒 |
| 「行消失了」 | 行从不消失，收尾时滑到 `@162,15 底=284` 停住，`isShown` 仍为 true |
| 依赖 alpha 判展开 | 快判大部分时段读不到行（118 拍里 117 拍空），alpha 拿不到 |
| 跨进程传 `rowGoneMs` | 被下一拍旧行底覆盖，倒计时永远走不完（连错两版） |
| 探针和 App 各判一套「缩回」 | 互相打架，让位 237↔0 来回抖 |
| 贴顶门槛放宽到 320 | 298~320 是「卡在屏但半展开」，误判成收起，抖动更严重 |

### 20.8 调试方法（这次踩出来的）

**日志文案是可验证的断言。** `采用=0px（卡片收起（栏窗落回或面板窗不在屏），回原位）`
只存在于 `px()` 旧分支，新分支写的是「卡片缩成胶囊（行已移除）」。它连续三轮出现在诊断里，
等于代码自己承认新逻辑没执行 —— 比盯时间戳可靠得多。改动后第一件事是确认新分支独有字样出现。

**一次只改一处。** dev-690 同时改门槛、锁、解锁条件，后面两轮都在拆自己造的锁。

**「有时好有时不好」＝阈值边界问题，不是随机。** 让位间隔 730~780ms、计时器 800ms 失效，
正好落在边界两侧。

### 20.9 展开门槛：380 是自造卡的值，真卡只有 337（2026-12-13 dev-700）

`rowSawFull` 原来要求「行底 ≥380 才算见过展开」。380 是照自造实况卡（行底 393）反推的，
但真机上的百度地图骑行导航卡只有 **213 高、行底 337**（12:02 截图沿中轴逐像素量到 338，
与同一时刻探针报的 337 一致）。

后果：真卡永远到不了 380 → `cardRowHold()` 第一道门 `if (!rowSawFull) return false` 永远拦住
→ 让位恒 0。诊断表现为「状态栏实况 1 位 ｜ 卡片在屏=否 ｜ 胶囊下移 0dp」，但人眼看卡明明在屏上。

定稿：`EXPAND_BOTTOM_PX = 300`。

- 真卡 337 命中 → 单卡档 236px
- 缩成胶囊贴顶 284 不命中 → 照旧回位
- 自造卡 393 / 双卡 634 不受影响
- `UNLOCK_TOP_PX` 同步 380 → 300（解锁门槛高于展开门槛的话，锁只能靠 1.2 秒自到期解）

**教训：门槛必须来自真机那条卡，不能拿自造数据反推。** 自造卡是「模拟第 1 行」，行高 269；
真卡 213。两者差 56px，足以让一个看似合理的 380 把人骗三轮。
