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

### 19.7 折射帧源统一：条带优先，快照兜底（2026-12-16 用户定，dev-855）

用户口径（2026-12-16）：「把大胶囊的折射效果同步到小胶囊上。现在小胶囊还是用快照的吧，api 不用快照
模式，太慢了。」—— §19.1 的「材质不统一」只保留窗级模糊方式那一层；**折射帧源统一**：

- 大胶囊、小胶囊（公开 API 档 `AppRowPanel`、宿主面板 `InboxPanelView`、拆窗行 `CapsuleRowWindow`、
  主窗 `MediaIslandView`、宿主行 `HostRowWindow`/`HostBigRowFactory`）的 `GlassPillDrawable`
  一律 `useStrip = true`：帧源优先取 `GlassSnapshot.strip`（system_server 侧 `captureLayers`
  整屏缩 0.5、200ms 一拍，5fps），**不再拿无障碍整屏/窗口快照当玻璃折射帧源**（~3fps 太慢）。
- 条带只有在大胶囊/小胶囊任一方需要、且 system_server 探针装载时才来；没来之前 `strip == null`
  时仍退回 `GlassSnapshot.bitmap/sharp`，不出现「没帧可画」。
- 条带在流（3 秒内来过帧）时 `GlassSnapshot.needsFrames()` / `ensureFresh()` 直接停掉无障碍
  玻璃截图；明暗（字色）走自己的 `requestToneShot`，不受影响。
- 条带覆盖整屏高度（`dm.heightPixels`，缩 0.5 后 540x1200 ≈ 2.6MB），小面板行多了也不会被截断；
  system_server 侧与 App 侧都复用缓冲（双缓冲交替写 + 复用字节数组），每帧释放 `HardwareBuffer`。
- 宿主进程（SystemUI 等）读不到 App 的 `GlassSnapshot.strip`：App 收帧后用 `HostBigDirect.MSG_STRIP`
  把同一帧经管道 fd 转发给已注册的宿主接收端（仅在有 sink 时才有这笔开销；宿主侧收到后同样
  `adoptStrip`，不会再往回发）。
- 诊断多一项 `GlassSnapshot.stripDiag()`：`条带=540x1200(xxms前)` 或 `条带=无`。

### 19.8 联合快照：条带优先 → Shizuku 其次 → 无障碍补充（2026-12-16 用户定，dev-857）

用户原话：「联合shizuku和无障碍联合一起提供快照可以提高刷新率吗」→ 助手答可叠加（上限=两路之和，无障碍 333ms 硬节流 ~3fps + Shizuku screencap 4~6fps，合计约 7~9fps）→ 用户：「现在试试效果。」

- 调度顺序：`GlassSnapshot.stripFresh()`（条带 3s 内有帧）为真时 Shizuku 循环空转让位、无障碍 `needsFrames()` 也为假；条带不在时两路同时喂。
- `ShizukuFrames.startLoop` 恢复（原 dev-831 的「抓帧已停用」直接 return 删除）：循环受 `stripFresh()` / `needsFrames()` 门控，保留 `signature/frameChanged` 帧比对去重（静止画面不发布），`publishA11y(windowMode=false, reuseSrc=true, sourceTag="Shizuku")` → 整屏帧走 `punchOut` 抹自己（窗口坐标原点 0,0）；native>300MB 自动停。
- 内存：`grab()` 的 1080×2400 位图改为复用（`reuseBitmap`），`publishA11y` 新增 `reuseSrc` 不再 copy/回收源位图（`finish(..., recycleSrc=false)`）；`dropBuf()` 一并回收。
- 发布串行闸：`GlassSnapshot.publishing` AtomicBoolean，两路同时喂帧时后到的一帧直接丢弃（走 `onDone`），避免共用的 `sharpBuf/blurBuf` 写花。
- 诊断：绘制行末尾追加 `帧源=条带/Shizuku/无障碍`；设置页「Shizuku 抓帧（shell 身份）」行连接后点击即开/关联合循环（Toast「玻璃实时帧已开：Shizuku + 无障碍联合供帧」）。
- 前提：Shizuku 需先用 adb/Shizuku App 启动并授权模块；否则只有无障碍 ~3fps。

### 19.9 滚动时暂停快照边缘折射（2026-12-16 用户纠偏，dev-858）

用户反馈：「胶囊不动时，背景上下滑动时，前一帧和后一帧的画面重叠在一起」。原因：窗级系统模糊实时 60fps，而 AGSL 边缘折射带采的是快照（3~5fps），滚动时旧帧边缘压在新画面上。

- `GlassSnapshot.noteSceneMotion(bmp)`：每帧（a11y 的 `finish()` 在 `punchOut` 之后、条带 `adoptStrip` 采用前）抽 9×16 点亮度均值比对上一帧，均值差 >3.5 或 >10% 点差 >12 → 记 `sceneMoveAt`。`sceneStill()` = 距上次动 >600ms。`clearFrames` 清签名。
- `GlassPillDrawable.draw`：`motionSkip = live && !sceneStill()` → 跳过 `GlassGpu.draw`（不画 AGSL 折射带），tint 按 GPU 路径的 6% 薄涂，`lensOn` 时由 `GlassEdgeRim` 画程序化边缘 → 滚动期间只有实时系统模糊 + 边缘高光，无跨帧叠影；背景停稳 600ms 后下一帧自动恢复折射。
- 诊断 `帧源=…` 后加 `背景=静/动`。
- 仅影响 live（blurBacked=true）玻璃；非 live 整块快照折射不变。

### 19.10 「透镜边缘（物理折射）」开关生效（2026-12-16 用户报，dev-859）

用户：「这个开关没用呀」（设置页关掉透镜边缘，小胶囊照样折射）。原因：开关只门控了程序化 `GlassEdgeRim`，`GlassPillDrawable` 的 AGSL 折射带/整面折射没看它。

- `GlassPillDrawable.draw` 开头读 `lensOn`：`gpuDone` 需 `lensOn`、条带柱面重映射需 `lensOn`、`GlassEdgeRim` 同前。关掉 = 平面玻璃：live 只留实时系统模糊 + 6% 薄 tint + 描边/内侧高光；非 live 退回仿射平铺快照 + tint。
- live 玻璃 tint 一律薄涂（`gpuThisDraw || live`），GPU 失败/关透镜时不再用整块浓 tint 盖死系统模糊。

### 19.11 AGSL 边缘折射方向修正：向外采（2026-12-16 用户报，dev-860）

用户：「左右边缘没有折射效果了」。`GlassGpu` 注释一直写「往外采」，代码却是 `off = -n * k * bend`（`n` 是 SDF 外法线，负号=往里采）：上下边因胶囊内部背景也是同一张页面还能看到压缩，左右边缘采到的却是胶囊内侧空白，紧挨边缘外面的内容（右侧开关等）拉不进边缘。

- 改为 `off = n * (k * bend)`：上下左右统一采胶囊边界外侧的背景，压缩进边缘带。其余（maxOff 限幅、uEdgeOnly 窄带、dev-858 滚动暂停、dev-859 lensOn 门控）不变。

### 19.12 live 边缘折射带改采糊底快照（2026-12-16 用户报，dev-861）

用户对比截图：胶囊里折射很乱（状态栏 14:39、TapTap 小组件彩色图标被压进 16px 边缘带）。原因：dev-860 向外采样后，边缘带取的是 sharp 原图外的高对比内容，压缩 2~3 倍后成碎块。

- `GlassPillDrawable.draw`：`liveBlurSrc = live && GlassSnapshot.bitmap != null` 时 `srcBit` 用糊过的 `GlassSnapshot.bitmap`（与中心系统模糊同底），并用非条带的 scale/origin；非 live 整面折射仍用 sharp/条带原图。
- 向外采方向（dev-860）保留：边缘带只留柔和色带弯折，不再把邻居文字/图标扯成碎块。

### 19.13 改回透明折射 + 修正降采样源图的 scale（2026-12-16 用户定，dev-862）

用户：「改回透明折射，不要模糊。模糊就不用快照。」+「图一的实际位置被折射到图二的胶囊位置，移位太大了」。

- 撤销 dev-861：live 边缘带改回用 `sharp` 透明原图（要糊交给窗级系统模糊，不再拿糊过的快照去折射）。
- 移位真因：a11y 窗口截图源图可能被系统降采样（srcW < 覆盖的窗口屏幕宽），`scale = TARGET_WIDTH / srcW` 会 >1，采样坐标整体被放大到几百像素外。`finish/publishA11y` 新增 `coverW`（源图覆盖的屏幕像素宽）：窗口模式传 `appWindowBounds.width()`，整屏传屏幕宽；`scale = 1080 / coverW`。Shizuku 不传（回退 srcW，1080→1）。
- 诊断 `帧源=…` 后追加 `源宽=N`（看窗口截图是否被降采样）。
- 向外采方向（dev-860）保留。

### 19.14 整屏帧抹除纳入本 App 浮层行窗（2026-12-16 用户报，dev-863）

用户：「又开始复制自己折射了」（第三行胶囊里叠出自己的一串图标和字）。整屏帧（Shizuku / 整屏兜底）要靠 punchOut 抹掉自己，`A11yWindows.collectCapsuleRects` 之前只收 `TYPE_SYSTEM` 的顶部窄窗（宿主注入那类），App 自己的 `TYPE_APPLICATION_OVERLAY` 行窗不在此列，行窗位置靠 fixedSelf 兜底，一旦这帧没收上/位置没对齐就自折射。

- `collectCapsuleRects`：除原有 TYPE_SYSTEM 贴顶窄窗（top≤400）外，非系统窗且不通栏、高≤300、宽≥120 的：`w.root.packageName == 本 App` 或（取不到包名且 `TYPE_APPLICATION`）也收进 `capsuleRects`，不再限制 top（行窗可铺到屏幕中下部）。
- 这些矩形随 `obscurerRects()` 一起用于整屏帧 punchOut。

### 19.15 大胶囊材质与小胶囊统一：中间磨砂 + 四周折射（2026-12-16 用户定，dev-864）

用户：「按照中间磨砂，四周折射，下方的颜色等开关和摇杆可以接入的。大小胶囊统一」。

- `MediaIslandView` 不再因 `CARRIER_APP`（强制 App 自绘）排除窗级真模糊：`realBlur = glassOn && crossBlur`；建窗窗背景 `windowPill(..., blurBacked=realBlur, useStrip=true)` 同样下发；`syncWindowBlurForRows` 的 `want` 去掉 `carrierMode != CARRIER_APP`。单行大胶囊 ⇒ 窗级 setBackgroundBlurRadius（中间磨砂）+ 每行 GlassPillDrawable live 边缘 AGSL 折射（四周折射），与小胶囊走同一套 `windowPill/applyPillBackground` 材质。
- 仍保留的例外：大胶囊一窗多行（windowBlurMulti）时窗级模糊会把整窗糊成一块板，该分支继续逐行快照玻璃兜底。
- 颜色/模糊滑杆：`模糊半径` → `radiusDp`（窗级 blurPx 与快照 SeparableBlur 半径同源）；`底色明度/底色浓度/胶囊底色` → `snapshotTint/liveTint`，大/小胶囊都经 `tintProvider` 取同一份；滑杆 onValueChanged 调 `RowWindowCore.refreshAll()`，松手 `IslandBridge.updateConfig` → ACTION_CONFIG 触发 `BigCapsulePanelHost/panel/rowPanel.refreshMaterials()`。

### 19.16 小胶囊接入磨砂开关 + 统一走窗级真模糊（dev-865）

用户：「小胶囊没有接入磨砂开关？」「大胶囊和小胶囊不一样呀」。

- 原因 1：dev-862 把 `AppRowPanel.RowWindow.add()` 的 `wantBlur` 写死 false、`refreshGlass()` 的 `realBlur = false && crossBlur`，小面板行窗被硬关掉窗级真模糊，只能走快照整块 AGSL 折射 + `snapshotTint` 全量着色；大胶囊（dev-864）走 live 薄着色，于是两者观感不同。恢复：`wantBlur = true`，`realBlur = crossBlur && BlurProbe.state != BROKEN`（`openPillWindow` 内仍以 `glassOn && wantBlur && crossBlur` 兜底，半径设失败退回快照玻璃）。
- 原因 2：「胶囊磨砂（形状模糊）」开关 `sw(KEY_ENABLED)` 的回调只调了 `RowWindowCore.refreshAll()`，而 `AppRowPanel.RowWindow` 和大胶囊主窗都不在 `RowWindowCore.allRows` 里；补上 `IslandBridge.updateConfig(...)`，经 ACTION_CONFIG → `BigCapsulePanelHost/panel/rowPanel.refreshMaterials()` 当场重铺。

### 19.17 实时磨砂保色（2026-12-16 用户定，dev-866）

用户：「磨砂开启时就不能颜色了吗？」

- `GlassPillDrawable` 的着色保留：原先 `keep = if (gpuThisDraw || live) tintA * 0.06f` 把 live 真模糊分支也压到 6%，磨砂下几乎无底色。改为 `val keep = if (live) tintA else if (gpuThisDraw) (tintA * 0.06f) else tintA`。
- live 着色直接用 `liveTint`（样式档 alpha × 底色浓度滑杆 × 明度/底色），快照 GPU 整块折射分支与快照兜底着色逻辑不变。
- 注（dev-939）：小胶囊材质/描边/提亮以 §19.90 为准；原 `panelLiveTint` 的 72% 透明度系数与小面板应用层/联系人层的蓝红描边已移除。

### 19.18 背景快照总开关，默认关闭（2026-12-16 用户定，dev-867）

用户：「设个快照开关，默认关闭不使用快照功能。」

- `GlassStyle.KEY_SNAPSHOT = "glass_snapshot_enabled"`，`snapshotEnabled(context)` 默认 false；设置页「胶囊磨砂」区新增「背景快照（截屏取样）」开关，默认关。
- 关闭时：`GlassSnapshot.ensureFresh()` 直接返回；`needsFrames()` 返回 false（无障碍 240ms 轮询与 Shizuku 联合供帧循环都不再抓帧）；`publishA11y()` 丢弃在途帧；`clearFrames()` 一并清 `strip`；`GlassPillDrawable` 不读 `strip/bitmap/sharp`（`snapshot = null`），live 只画系统模糊 + `liveTint` 底色 + 程序化边缘；非 live 无快照则走 `fallbackColor` 薄玻璃兜底；`sampledLightFor` 不再用快照采字色。
- 打开时：清帧开关反向调用 `ensureFresh()`，并 `RowWindowCore.refreshAll()` + `IslandBridge.updateConfig` 重铺大小胶囊。
- dev-935/936 起：背景快照开关同时参与字色判定——与经典玻璃、胶囊磨砂三者全关时胶囊为纯黑底，关闭字体自适应并固定纯白字；任一打开恢复自适应（详见 §19.86、§19.87）。

### 19.19 快照只用于四周折射带；抹除改均值平铺（dev-868）

用户贴图（磨砂=关、快照=开、透镜=开）：「里面的字是倒的，不是折射的？」「我要求快照还是中间磨砂，四周折射」。

- 倒字根因：`GlassSnapshot.punchOut` 自 dev-828 起用「从外包围盒边框镜像反射取色」填充胶囊矩形，边框附近的设置页文字被上下/左右镜像 copilot 进快照；非 live 整块 AGSL 采样到这块矩形，胶囊里就显示倒着的字。
- 修复 1（punchOut）：填充改为「外包围盒四周 1px 边框均值平铺」，不再复制任何字形。
- 修复 2（GlassPillDrawable）：AGSL 始终 `edgeOnly = true`——快照只画四周折射带，不再整块铺快照折射；中间恒为系统模糊（live）+ 着色。恢复 live 分支也走 AGSL 边缘带（去掉 dev-862 的 `!live` 门槛）；关闭旧的整块条带/仿射快照兜底分支（`false &&`）。
- 着色：`keep = tintA`，live/非 live 都按用户底色浓度/明度/胶囊底色生效（不再 6% 压暗）。

### 19.20 磨砂开关分流（dev-869）

用户纠正：「这个开关（胶囊磨砂）可以控制中间的磨砂层开和关。关的时候都是整个玻璃折射。」

- `GlassPillDrawable`：`gpuDone` 恢复 `edgeOnly = live`：磨砂开（live=true）→ 系统模糊中间 + AGSL 四周边缘带；磨砂关（live=false）→ AGSL 整面（edgeOnly=false）整块玻璃折射。
- 恢复非 live 条带重映射 / 仿射扫描兜底；`keep`：live 用 `tintA`（保色），非 live 且 GPU 整块折射成功仍只留 6% 压暗，避免盖死折射画面。
- 保留 dev-868 的 `punchOut` 边框均值平铺（不再镜像复制文字，杜绝倒字）。

### 19.21 三开关语义整理 + 全胶囊重采样统一（dev-870）

用户定稿：
1. **磨砂开关**（`KEY_ENABLED`「胶囊磨砂（中间磨砂层）」）只管胶囊中间：开=系统模糊磨砂，关=透明。折射不由它决定。
2. **折射开关**（`KEY_EDGE_LENS`「透镜/折射」）决定是否折射：开 + 有快照 → AGSL 折射（磨砂开只画四周边缘带 `edgeOnly=live`；磨砂关整块折射 `edgeOnly=false`）；关（或没有快照源）→ 不折射，直接用胶囊颜色（`fallbackColor=solidTint`，跟浓度/明度/胶囊底色）。
3. **快照开关**（`KEY_SNAPSHOT`，默认关）决定折射是否使用无障碍/Shizuku 快照取样；并参与字色判定（dev-935 引入、dev-936 修正，取代 dev-870 的“字色自适应常开”口径）：经典玻璃关 + 胶囊磨砂关 + 背景快照关三者同时成立时，胶囊底色为纯黑，关闭字体自适应，标题/副标题/自绘滚动字幕固定纯白 `#FFFFFFFF`，不再采样快照/状态栏明暗/ToneSignal/底色；自绘图标/播放控件也保持白色。任一开关打开或经典玻璃打开后，恢复原字色自适应（有快照参考快照，没快照走明暗信号/底色）。详见 §19.86、§19.87。
4. **所有胶囊统一 `invalidateRowGlass()`**：`MediaIslandView`（含 root/decorView）、`RowWindowCore`（新增公开 `invalidateRowGlass()`，所有 `w.attributes=` 写入后调用，replace 旧 `row?.invalidate()`）、`AppRowPanel.RowWindow`（`resampleGlass` 重命名）——窗体每挪一帧就强制玻璃按新屏幕位置重采样。

- `GlassPillDrawable`：去掉 `snapshot==null && !live` 的双层 fallback；tint 分 `colorOnly`（不折射→胶囊颜色 full alpha）/折射 live（`tintA` 保色）/折射非 live GPU（6% 压暗）三档；snapshot 存在但折射关时不画任何快照层、不画整块仿射。

### 19.22 背景静止不再截屏（dev-871）

用户：「背景没有动的时候不再截屏。」

- `GlassSnapshot` 新增 `wakeUntil` / `wakeFrames(ms)`：只有唤醒窗口内或帧间签名刚变化（`sceneMoveAt` 650ms 内）才 `needsFrames()=true`；不再因「胶囊在屏」一直抓帧。
- 唤醒来源：`ensureFresh()` 胶囊出现/刷新（1500ms）、无障碍收到非本包的内容变化/滚动/窗口切换事件（900ms）、`noteSceneMotion()` 检测到帧间差异后 600ms。
- 停拍后无障碍 240ms 轮询与 Shizuku 联合供帧循环都拿不到 `needsFrames=true`，不再 `takeScreenshot` / `screencap`；背景重新滚动或胶囊内容变化立刻唤醒继续抓。

### 19.23 新消息大胶囊入场前小胶囊未下移（dev-872）

用户：「新消息大胶囊入场，小胶囊没有下移」。

- 根因：`IslandOverlayService` 新消息路由里 `apiShowing = rowApiActive && rowPanel?.isShowing() == true`；大胶囊手势收起「小胶囊保留」后 `rowApiActive` 可能已为 false，但在屏的 AppRowPanel 仍 `isShowing()==true`。结果整段「面板在屏」分支被跳过：既不 `deferEnter/holdPanelYield`，也不在入场前调用 `rowPanel.reposition()` 下移小胶囊，大胶囊直接压在小胶囊上。
- 修复：`apiShowing = rowPanel?.isShowing() == true`，与其它位置（`apiWasVisible` 等）口径一致；在屏小胶囊先下移再放行 `bigPanel.startDeferredEnter()`。

### 19.24 折射一会有一会没有（dev-873）

用户：「折射效果一直闪，一会有一会没有」。

- 根因 1：`GlassSnapshot.startLive` 的旧「在屏密补拍」定时器仍在：每 650ms/2.5s 调 `ensureFresh(force=true)`，而 `ensureFresh` 每次都会 `wakeFrames(1500)` 并直接 `requestShot()`，把 dev-871「背景静止不截屏」完全绕过，静止也一直截屏+通知重绘。现改为不再挂该周期循环；保留胶囊出现/刷新唤醒 1.5s、无障碍事件唤醒 900ms、帧间签名变化续期三条按需路径。
- 根因 2：`noteSceneMotion` 虽在 `punchOut` 之后比帧，但采样网格仍落在胶囊抹除矩形内：边框均值补丁与真实背景亮度不同，无障碍窗口表/自绘矩形每帧略有出入时被误判成「背景在动」，`motionSkip = live && !sceneStill` 反复开关，AGSL 边缘折射随之闪烁。现 `noteSceneMotion` 接收抹除矩形（屏幕坐标 + 缩放/原点）并在 9×16 采样时跳过这些点，只比较未遮挡点的前后亮度差。

### 19.25 折射闪烁回退点：撤掉 motionSkip（dev-874）

用户：「折射效果一直闪，一会有一会没有」「dev854 的大胶囊效果很好，不会闪烁很流畅」。

- dev-854 之后引入的 dev-858 `motionSkip = live && !GlassSnapshot.sceneStill()` 是折射开关式闪烁的来源：背景/胶囊区帧差偶尔触发 `sceneMoveAt`，AGSL 边缘折射被关掉，600ms 后恢复，再触发又关。
- dev-874：`GlassPillDrawable` 中 `motionSkip = false`（撤掉按 sceneStill 暂停 AGSL 折射带的逻辑）；折射只由透镜开关与快照可用性决定。dev-858 的「滚动时避免旧帧叠影」诉求让位于不闪烁；`noteSceneMotion` 保留仅作诊断，不再门控绘制。

### 19.26 边缘折射闪烁：稳定快照抹除矩形（dev-875）

用户：「还是边缘折射闪烁」。

边缘折射带 AGSL 向外采样胶囊紧邻的一圈背景，这圈背景来自快照；只要快照里胶囊自身的抹除区域每帧飘忽，边缘折射带取样源就跟着跳：

- `GlassPillDrawable` 登记 selfRect 时改用与绘制一致的 `posProvider` 屏幕坐标（overlay 窗 `getLocationOnScreen` 返回错位值 536,211），并叠加 drawable 自身 `r.left/top`；窗 detach 时 `GlassSnapshot.removeSelfRect`。
- `GlassSnapshot.collectSelfRects` 去掉 8 秒过期（胶囊静止不重绘时旧矩形会过期消失，快照突然拍进胶囊本体，边缘折射跳变）；生命周期改由 detach 回调管理。
- `GlassSnapshot.obscurerRects` 不再用 registered View 的 `getLocationOnScreen`（错位坐标会多抹一大块），自绘胶囊走准确 selfRects + 无障碍 capsuleRects + extraRects。
- `LiveWindowA11yService.collectCapsuleRects`：取不到包名时，除 TYPE_APPLICATION 外也认 TYPE_APPLICATION_OVERLAY / TYPE_ACCESSIBILITY_OVERLAY 的矮小窗（App 浮层窗类型是 2038，原来会一轮在表里一轮不在，抹除矩形忽有忽无）。
- `punchOut` 外扩从 24px 收到 ≤4px：抹太宽会把折射源那圈紧邻背景涂成扁平均值，快照一刷新边缘折射就闪。

### 19.27 磨砂层不稳定：统一改用整块快照 AGSL 玻璃（dev-876）

用户：「感觉是磨砂层不稳定」。

- 窗级系统模糊（`setBackgroundBlurRadius`）重绘/挪窗时抖动，让叠在上面的 AGSL 边缘折射带跟着明暗闪烁。
- dev-876：`GlassPillDrawable` 中 `live` 恒为 false（`false && blurBacked && !classic`），不再走「系统磨砂做中间 + AGSL 只画边缘带」的 live 分支；中间与四周都由同一张快照做整块 AGSL 折射（AGSL 输出 alpha=1 覆盖窗级模糊），回到 dev-854 大胶囊那种稳定观感，大小胶囊一致。窗级模糊设置代码保留但实际不再透出。

### 19.28 胶囊整体颜色一直在变：快照原地覆写 + 状态栏网速续期截帧（dev-877）

用户两张同屏截图里胶囊整体明暗/颜色不同，判断颜色在持续变化。

- 根因 1（写读竞态）：`GlassSnapshot.finish` 复用同一张 `sharpBuf` 原地写入（先整屏图 → punchOut → 发布），而 GPU 的 `BitmapShader` 正采样这张已发布的图；抓帧线程一写，RenderThread 就可能读到未 punchOut 的整屏图（含上一帧胶囊本体）或半成品，胶囊颜色/边缘折射随每次截帧跳一下。改为 `sharpBuf`/`sharpBufAlt` 双缓冲：每次写「不是当前已发布 `sharp`」的另一张，punchOut 与模糊完成后一次性换 `sharp`/`bitmap` 指针再 `notifyViews`。
- 根因 2（静止仍在截帧）：状态栏网速/时钟由 SystemUI 每秒发 `TYPE_WINDOW_CONTENT_CHANGED`，命中 dev-871 的唤醒条件不断 `wakeFrames(900)`；`noteSceneMotion` 的 9×16 采样第 0 行又正好落在状态栏，网速数字变化持续刷新 `sceneMoveAt`，导致设置页静止也一直截屏、一直重绘。现：SystemUI 的 CONTENT_CHANGED 不再唤醒抓帧；`noteSceneMotion` 跳过第 0 行（状态栏带）。

### 19.29 胶囊重影/颜色乱跳：统一真实屏幕坐标（dev-878）

用户两张截图：一张正常、一张音乐胶囊里出现自己的标题/控制按钮重影，整体明暗仍会变。

- 根因：overlay 窗里 `View.getLocationOnScreen` 返回的不是真实屏幕坐标；全项目只有 `HostRowWindow` 传了 `posProvider`，其余小胶囊行窗、大胶囊行/主窗的 `GlassPillDrawable` 都拿错坐标做两件事：
  1) 采样 `scrL/scrT` 错位 → AGSL 折到屏幕别处或折回自己 → 文字/按钮重影；
  2) `noteSelfRect` 登记错矩形 → 快照抹不干净胶囊本体 → 每次截帧胶囊整体颜色/内容跳变。
- dev-878：`GlassPillDrawable.screenPos()` 统一计算真实屏幕左上角：`host.getLocationInWindow`（窗内布局偏移）+ 根 View 的 `WindowManager.LayoutParams` 按 gravity/width/x/y 推算窗口左上角（与 AppRowPanel.toneRow 同口径）；draw 采样、noteSelfRect 登记全部改用该坐标，`posProvider` 有值时仍优先。

### 19.30 胶囊内出现别的行文字重影（dev-879）

用户首页两张截图：安装程序行玻璃里透出下一行「信息/抖音商城」文字。

- 根因：dev-835 为停抓帧把 `SkipScreenshot.apply` 直接短路成 false，且 dev-855/867 恢复抓帧后没恢复它。整屏截图必然拍进胶囊自己，只靠 punchOut 从邻居取色永远抹不干净——底部行会把邻居（下一行）的内容填进快照，被 AGSL 采样成重影。
- dev-879：
  1. 恢复 `SkipScreenshot.apply`（走 BlurSweep.surfaceControlOfWindow → Transaction.setSkipScreenshot）。成功时窗口根本不进系统截图，无需抹除。`isSkipped` 改为沿父链查，整窗内子 view 的 drawable 都识别为已跳过；
  2. 大胶囊窗 `MediaIslandView.attachWindow`、小面板行窗 `AppRowPanel.RowWindow.add` 补调用 `SkipScreenshot.apply`（拆窗行/CapsuleRowWindow 原本就有）；
  3. `collectCapsuleRects`：自家窗已进入截图跳过（okCount>0）时不再把它加进抹除清单，避免把真背景抹平；跳过失败的窗仍由 `GlassPillDrawable` 准确 selfRect 兜底；
  4. `GlassPillDrawable` 记录屏幕矩形签名，胶囊挪位/改尺寸时 `wakeFrames(650)`，停稳后抓一张干净新帧替换动画期间的旧帧（节流 120ms，静止不截屏）。

### 19.31 回退出 dev-854 大胶囊稳定口径（dev-880，用户确认）

用户：「现在为什么一直在闪，当时很稳定」「好」。

- 恢复 `live = blurBacked && !classic`（撤掉 dev-876 的 `live=false` 整块快照 AGSL）：有窗级真模糊时，中间磨砂交给合成器 60fps 实时模糊，AGSL 只画 `edgeOnly` 四周窄带；快照换帧只影响窄带，不再整颗颜色/纹理一起跳。
- 抓帧供帧：`GlassSnapshot.needsFrames()` 增加「胶囊正在持续重绘」条件（`lastDrawAt` 1.2s 内）→ 动画/内容刷新期间连续 ~3fps 供帧；停稳 1.2s 自动停，维持静止不截屏。
- `GlassGpu` 增加按 bitmap 身份缓存 RuntimeShader（最多 4 项），双缓冲 A/B 换图不再每次 `setInputBuffer` 重绑输入。
- 保留 dev-877 双缓冲、状态栏唤醒过滤，dev-878 真实屏幕坐标，dev-879 截图跳过与挪位补帧。

### 19.32 磨砂开启时边缘折射不再被底色/磨砂盖住（dev-881）

用户：「胶囊边缘应该一直都是透明折射的，不会变成磨砂层」。

- 根因：dev-880 恢复 `live` 后，绘制顺序仍是「AGSL 边缘带 → fill 底色（live 用 `keep=tintA` 全量底色）→ 描边」。浅色高不透明度底色叠在边缘折射带上，把清晰位移洗成发白灰带，边缘看起来就成了磨砂层。
- 修复：`GlassPillDrawable` 在 `live` 时把 AGSL `edgeOnly` 折射带延后到 `fill` 之后绘制（`liveEdgeDraw`），底色只压中间磨砂区；边缘带最后以透明原图折射盖在最上层，再画描边/内侧高光。非 live 整块折射顺序不变。
- 保留 dev-880 的 `live` 判定、连续供帧、shader 缓存。

### 19.33 相邻行胶囊边缘折射不再拉入隔缝/邻行背后的文字白条（dev-882）

用户两张截图圈出音乐胶囊下沿：边缘带里出现白色横条和被重复拉进来的「灵动岛与外观」文字，且两帧位置在变。

- 根因：dev-881 把边缘折射带画到最上层后，AGSL 原参数 `band = min(uBand, 短边*0.55)`、`maxOff = 短边*0.55`（行高约 150px 时 41px）会从边缘向外采到隔缝以外、下一行胶囊背后的整屏快照内容（白卡片/标题文字）；相邻两行上下边同时采样同一块隔缝区，出现重复文字和横向白条，快照换帧时跟着跳。
- 修复（`GlassGpu` AGSL）：`band = min(uBand, 短边*0.28)`，`maxOff = 短边*0.13`（约 10px，只落在两行之间的可见隔缝内）；`edgeOnly` 透明度改为平方衰减，透明折射收紧在最外一圈；倒角压暗 0.32→0.20，减轻灰边。
- 仍保持 dev-881 顺序：中间系统模糊 + 底色，最外圈透明折射画在最上层。

### 19.34 上划跟手折射卡顿（dev-883）

用户：「点住下划折射很流畅，上划折射就有卡顿感。」

- 上划位移原来 1:1 跟手，下划是 0.7 阻尼；上划每帧窗口/玻璃位移量约 1.4 倍，同时还要叠窗口 alpha 淡出，四行小面板+主窗每帧重采样更容易掉帧。
- `CapsuleSwipe.upOffset(dy) = dy * DOWN_DAMP`：主窗上划（MediaIslandView windowFollow）、共窗行、小面板整组上划（AppRowPanel）、拆窗行（RowGesture.followWindow）纵向位移统一 0.7 阻尼；透明淡出仍按原始 dy 算，门槛不变。
- `MediaIslandView` 共窗行上划只改 `row.translationY/alpha` 时补 `invalidateRowGlass()`，玻璃折射随行实时重采样，不再停在原地。

### 19.35 上拽不再淡窗口，玻璃折射全程显示（dev-884）

用户：「上拽和下拽」「上划就会掉帧不显示半秒就是一层磨砂，在854就不会掉，一直能显示」。

- 根因：上拽跟手把透明度压在窗口层（`p.alpha` 按 `upAlpha` 降到 0.1），而下拽不压 alpha；Flyme 上窗级背景模糊不跟着窗口 alpha 一起淡，内容/AGSL 边缘折射先淡没，原位剩下一层系统模糊磨砂，持续约半秒，看着就是折射掉帧消失。dev-854 时上拽只淡内容层，玻璃一直显示。
- 修复：上拽跟手与上浮淡出期间不再压窗口 alpha（`p.alpha = windowBaseAlpha`），主窗（MediaIslandView）、小面板整组（AppRowPanel）、拆窗行（RowGesture.followWindow）统一：位移照常（0.7 阻尼），玻璃（中间模糊 + 四周折射）全程显示；松手过门槛只淡行内容并上浮 28dp，动画结束直接摘窗，不再把整窗淡成磨砂层；未过门槛回弹到原位。横滑淡出与下拽清空逻辑不变。

### 19.36 折射帧源去掉拖影：整屏帧用请求时刻矩形，普通 App 走应用窗截图（dev-885）

用户：「下拽马上有显示，上拽就是会消失」「我说的是边缘折射」，并补充关键观察：
**下拽时下边侧实时显示、上边侧慢半拍；上拽时上边侧实时显示、下边侧慢半拍**。

- 根因：折射取样用的整屏快照里留着上一帧的胶囊自己（旧帧自身）。旧帧是 `takeScreenshot`
  异步回调才发布的，抹除矩形却在**回调返回时**才 `collectRectsOnMain()` 现收 —— 拖拽时胶囊
  已经移走，抹的是新位置，旧位置那枚胶囊原样留在快照里。窗口移动时，拖后腿方向的那一侧
  正好向外采到快照里的旧胶囊（白雾/旧文字），另一侧采到当前背景，于是出现「一侧实时、
  一侧慢半拍」；dev-881 的邻行重字也来自同一份未抹掉的自拍内容（dev-882 只是把采样带收窄，
  把症状压小了，根没除）。另 dev-879 用 `SkipScreenshot.okCount > 0` 假定自家窗已被系统截图
  跳过：本机 Flyme 12 / Android 16 实测该标记并未让无障碍整屏帧里少掉自家胶囊，却因此把
  自家窗从抹除清单和 selfRect 登记里剔掉了，反而保证旧胶囊一定留在快照里。
- 修复：
  1. `SkipScreenshot.apply` 停用（统一返回 false，不再让 `okCount>0` 误判），所有整屏帧老老实实
     走 `punchOut`，`GlassPillDrawable` 照常登记 `selfRect`，`collectCapsuleRects` 照常纳入自家窗。
  2. `LiveWindowA11yService.grab()` 在**发起 `takeScreenshot` 之前**先同步取抹除矩形
     （`GlassSnapshot.captureObscurerRects()`），经 `shotCallback(preRects)` 传给
     `publishA11y(rectsOverride=…)`，回调里不再现收；抹除位置对齐截屏时刻而不是回调时刻。
  3. 普通 App（含本 App 设置页）前景窗存在时，优先生效 `takeScreenshotOfWindow(appWindowId)`
     （Android 14+）：只截这扇应用窗，天然不含浮层胶囊，也就没有抹除/截屏时延带来的旧胶囊拖影，
     上下两边都即时采到当前背景；桌面（HOME 包）仍走整屏 + 请求时刻矩形抹除；窗口截图失败自动
     退回整屏。`A11yWindows` 增记 `appWindowPkg` 供区分桌面。
- 不改：边缘折射带宽/位移参数（dev-882 收窄口径保留）、`useStrip` 条带优先、快照开关语义、
  字色自适应、上拽不压窗口 alpha（dev-884）。

### 19.37 边缘折射铺满弯折带宽（dev-886）

用户：「现在是折射胶囊外侧的4px距离，现在改胶囊边缘内侧也就是弯折带宽处折射，这样更真实。」

- 现状：dev-882 为压掉邻行重字，把 `bandX` 收到短边 28%、`maxOff` 收到短边 13%（58dp 高的胶囊约 10px），
  且 edgeOnly alpha 平方衰减，实际可见折射只剩最外一小圈（约 4px 观感），不是设置的弯折带宽。
- 修复：区分帧源干净度 ——
  1. `GlassSnapshot.cleanFrame`：`takeScreenshotOfWindow` 应用窗帧（图里天然没有胶囊、胶囊身后背景完整）记为 true；
     整屏抹除帧与 `adoptStrip` 条带记为 false。
  2. 干净帧下 `GlassGpu`：`bandCap 0.28 → 0.42`（允许用满用户设置的「弯折带宽」21dp），
     `maxOff 0.13 → 0.24×短边`（不再把厚度/折射率算出的物理位移截成约 4px），
     edgeOnly alpha 去掉平方、保留 0.92 强度，折射从边缘向内铺满整段弯折带后平滑收进中间磨砂。
  3. 整屏帧（桌面等有抹除补丁的帧）与条带仍走 dev-882 窄带 + alpha 平方，避免采到抹除补丁/条带旧内容。
- 不改：采样方向仍向外（把胶囊外侧背景压进边缘），只扩大「显示折射的内侧弯折区域」；
  上拽不压 alpha、快照开关、`useStrip` 与字色逻辑不变。

### 19.38 最外 4px 不折射；内侧按弯折带宽，滑杆真正全额接入（dev-887）

用户：「是不折射最外4px，只折内侧根据弯折带宽的距离，现在弯折带宽等等摇杆接入了吗？」

- 滑杆接线核对：四个滑杆 `玻璃厚度 / 折射率×100 / 弯折带宽 / 边缘提亮` 都写入 `KEY_GPU`
  （`GlassStyle.saveGpu`），每次 `onValueChanged` 调 `RowWindowCore.refreshAll()` 重铺行窗背景
  （`SPLIT_ALL=true`，大胶囊行同样在 `RowWindowCore` 里，所以大/小胶囊一起变）；松手再
  `IslandBridge.updateConfig` 同步宿主。**之前看着像没接**是因为 shader 把带宽按
  `min(hs.x,hs.y)`（半短边）再乘 0.28~0.42 截断：58dp 高的胶囊只给约 8~12dp，弯折带宽滑杆
  超过 12dp 后完全没变化；位移也被 `0.13×半短边` 压成约 10px（≈4dp）。
- dev-887 修复：
  1. 带宽统一按 `shortSide = min(uSize.x, uSize.y)` 算，且先留出外圈 `outerSkip=4px`：
     折射区间为内侧深度 `[4px, 4px+bandPx]`，最外 4px `bandMask=0` 完全不输出 AGSL（保留描边/高光）。
  2. 干净帧 `bandMax = 短边×0.46 − 4px`：21dp@58dp 行高可完整生效（约 25dp 以上才受几何上限限制）；
     整屏帧仍按短边×0.30 防抹除补丁。
  3. 干净帧位移上限放宽到短边×0.38（当前参数厚 22% / n=1.61 算出 k≈36.7px 不再被截），
     厚度/折射率滑杆在更大范围内真实改变弯折量；边缘提亮仍由 `uFres` 直接进 fresnel 项。
  4. edgeOnly alpha：内侧整段按 `1−smoothstep(t)` 衰减（外 4px 遮罩为 0），整屏帧仍保留平方更快收进磨砂。
- 采样方向不变（仍向外取胶囊外侧背景压进内侧弯折带）。

### 19.39 折射带只折射「被胶囊压住的背景」，不向外采（dev-888）

用户纠正：「胶囊下边缘压住的地方是字的上半部分，折射就折射胶囊边缘压住字的上半部分；
字的下半部分不用折射进胶囊的折射带中。反过来胶囊上半部分也一样。」

- 原实现（dev-887 及以前）`base = p + uOffset + n·k·bend` 是**向外采**：从胶囊外侧把
  紧邻背景拉进边缘带。多行胶囊堆叠时，胶囊之间缝隙里可见的文字会被上下两枚胶囊的边缘
  同时采进去，连同缝里的原字，一行字出现三份（dev-887 截图里「启用模块/通知使用权/
  悬浮窗权限…」各重复三行）。
- dev-888：干净帧（应用窗快照，胶囊身后背景完整）改**只在胶囊内部采**：
  - 采样点沿外法线只向「更浅一层的胶囊内部」移动：`sampleDepth = edgeDist × (1 − m)`，
    `m = clamp(k / (弯折带宽×1.8), 0, 0.6)`，`k = 2·thick·(1−1/ior)`。
  - 因为 `m ≤ 0.6`，采样点始终 `edgeDist×(1−m) ≥ 0`，绝不会越过胶囊轮廓 ——
    下边缘只采到胶囊压住的文字上半部分并放大/弯进折射带，字的下半部分（胶囊外）不会进来；
    上边缘同理，只采被压住的文字下半部分。
  - 外 4px 仍由 `bandMask=0` 完全不折射；弯折带宽、厚度、折射率、边缘提亮滑杆继续生效。
  - 整屏帧（桌面等，内侧是抹除补丁）保持原向外窄带，避免采到补丁色；普通 App 前景
    （含设置页）自动走应用窗帧，因此走内侧折射口径。

### 19.40 四边同构确认（dev-889）

用户补充「胶囊左右二侧也同样效果」。核对 AGSL：dev-888 的采样偏移按 SDF 法线 `n`
计算（`off = n * edgeDistPx * m`），上、下、左、右四条直边与四个圆角完全同构——
左右两端同样只在胶囊内侧采「被边缘压住的背景」，最外 4px 同样由 `bandMask` 排除，
弯折带宽/厚度/折射率同样生效。dev-889 仅补注释与重新出包，逻辑与 dev-888 一致。

### 19.41 桌面时钟折射修正：桌面窗层 + 壁纸底图，全部帧统一内侧采样（dev-890）

用户反馈：桌面上胶囊下沿压住时钟/天气那行时，时间位置不对（胶囊里多出/错位一份时钟），
拖拽反应也慢。

根因：
- dev-885 起只有非桌面 App 走 `takeScreenshotOfWindow`，桌面仍走整屏 + 整屏帧的 legacy
  **向外采样**分支（`n·k·bend`，最外上限 13% 短边）。胶囊下沿向外一采，把胶囊外下方的
  桌面时钟整行拉进折射带，看着就是时间被挪位；整屏截图还要抹胶囊补丁，异步更慢。
- 桌面时钟/图标属于 launcher 的窗口层，壁纸是透明区，所以桌面窗帧本身不透明区域不含胶囊。

dev-890：
1. 所有帧源（应用窗、桌面窗、整屏回退）的 AGSL 采样统一为内侧采样
   `off = n · edgeDistPx · m`（m≤0.6，永不跨出胶囊轮廓），彻底去掉向外采分支。
2. 桌面也优先走 `takeScreenshotOfWindow(launcher)`，打上 `homeLayer` 标记：
   - 先用一帧整屏（抹掉胶囊后）存成 `homeBase` 壁纸底图；
   - 之后每帧把桌面窗层（当前时钟/小组件/图标/文字）叠在底图上 → 得到不含胶囊、
     且壁纸+桌面内容完整的「干净帧」（`cleanFrame=true`，铺满内侧弯折带、走全带宽）。
   - 桌面底图未就绪时先拍一帧整屏并保存底图，下一拍起改走桌面窗，避免透明壁纸区发黑。
3. 桌面拖拽时不再受整屏抹除矩形延迟影响，时钟等组件位置来自当前桌面窗帧，与胶囊同步。

### 19.42 无障碍快照节拍吃满 3fps 上限（dev-891）

用户希望突破快照采样率。Android 14+ 对 `takeScreenshot` / `takeScreenshotOfWindow` 有系统级
~333ms 硬限流（非 root/无可用 Shizuku 时绕不过），但原循环「固定 sleep 240ms + 340ms 限流」
实际每 480ms 才成功一拍（≈2.1fps）。改成发拍成功后只等 345ms，回来立刻命中限流窗口，
稳定约 2.9fps，把无障碍上限吃满；无请求时仍 240ms 轮询，静止照旧不截屏。

### 19.43 LSPosed 解除无障碍截屏限流：窗口帧冲 ~10fps 且不含胶囊（dev-892）

用户问 hook 能否突破 333ms 限流又不拍到自己胶囊。可以：
- `takeScreenshotOfWindow` 是窗口级截图，天然不含我们的浮层胶囊；被限的只是节流时间戳。
- system_server 侧（DynamicIslandHook.hookSystemServer 新增 hookScreenshotThrottle）：
  在 `AccessibilityServiceConnection` / `AbstractAccessibilityServiceConnection` /
  `AccessibilityManagerService` 中找类型 long、名字含 Screenshot 的限流时间字段，
  对所有名字含 `takeScreenshot` 的方法做 before hook，调用前把该字段清 0 →
  333ms 间隔检查永远通过。
- App 侧 `LiveWindowA11yService.clearClientShotThrottle` 同样反射清
  `AccessibilityInteractionClient` 的 Screenshot 时间字段（若客户端也有节流）。
- 快节拍：`requestShot` 在窗口帧可用且未被系统拒绝时把最小间隔从 340ms 降到 85ms，
  加 `shotInFlight` 防止回调/发布重叠；抓帧循环贴合请求，目标约 8-10fps（实际受
  publishA11y 缩放+模糊处理耗时限制）。若窗口回调返回 errorCode=3
  （ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT，说明钩子未生效/被覆盖）则置
  `fastBlocked`，自动退回 340ms 老节拍且不回落整屏，保证任何环境都不劣化。
- 桌面窗 + homeBase 逻辑不变，只是桌面窗帧也享受快节拍。

### 19.44 桌面底图不再存入旧胶囊：扩大抹除窗表 + 停稳才存底图（dev-893）

用户反馈：桌面多行胶囊会带出前一次快照的留影（胶囊边缘带里出现旧胶囊的封面字、标题等）。

根因：dev-890 的 `homeBase` 桌面壁纸底图只在首次整屏帧保存一次；而 `A11yWindows.collectCapsuleRects`
对 TYPE_SYSTEM 窗只收 `top≤400` 的（怕把通知栏/弹层当胶囊），且 SystemUI 宿主胶囊窗
（pkg=com.android.systemui 的 overlay）原先不在白名单里。多行大胶囊被拖到屏幕中部后，
整屏 seed 帧里这些胶囊窗没有被抹掉，旧胶囊像素就永久写进 `homeBase`；之后每帧桌面窗层
叠在底图上，透明壁纸区露出来的就是底图里的旧胶囊留影。另外移动过程中异步截图与请求时刻的
抹除矩形也会错位，同样会把旧像素存进底图。

dev-893：
1. `collectCapsuleRects` 不再限制 top≤400：凡是不通栏、宽≥120、高≤300 的
   TYPE_SYSTEM 窗，以及 App 自家窗、`com.android.systemui` / `com.flyme.systemuitools`
   的胶囊候选窗，一律纳入整屏抹除清单（位置不限）。
2. `GlassSnapshot` 记录胶囊动过的时间：`noteSelfRect` 矩形变化、`A11yWindows` 胶囊矩形
   列表变化都刷新 `capsuleMoveAt`；整屏桌面帧只有在胶囊停稳 ≥320ms 时才允许覆盖
   `homeBase`，移动/展开动画期间的帧不存底图（期间继续走整屏帧兜底，停稳后自动换成
   桌面窗干净帧）。

### 19.45 桌面底图写入加序列校验 + 停稳后自动重建（dev-894）

用户复测 dev-893 后仍反馈：桌面时胶囊边缘会留存刚才的桌面快照（04:43 截图里，第三/四行
胶囊边缘带出现上一位置的第 1146 章副标题字迹，位置比当前行低约 55px；这些残余像素位于
桌面 launcher 窗层透明的纯壁纸区，因此能直接透出来）。
根因：`homeBase` 是整屏帧 `punchOut` 后保存的壁纸底图，而无障碍截屏回调是异步的。
dev-893 只在落盘时判断 `now - capsuleMoveAt > 320ms`，但若截屏请求发出后胶囊被拖动，
`punchOut` 用的仍是请求时的旧矩形，画面里已是新位置的胶囊；回调稍慢时 320ms 门槛已经
过去，旧胶囊的字就被错位写进 `homeBase`，桌面窗帧再叠上来便一直带着旧快照。

dev-894：
1. `GlassSnapshot` 新增 `capsuleMoveSeq`（`noteSelfRect` 矩形变化、`noteCapsulesMoved`
   各 +1）和 `homeSavedSeq`（最近一次成功写入 homeBase 的序号）。
2. 所有整屏抓帧（`grab` 主路径与窗口失败回落路径）在请求截屏那一刻记下 `homeSeedSeq`，
   传给 `publishA11y → finish`；存 `homeBase` 必须同时满足：停稳 ≥320ms、
   `homeSeedSeq == capsuleMoveSeq`（请求到落盘期间胶囊没动过）、`rects` 非空。
   序号不一致则丢弃这次底图，不让错位帧污染 `homeBase`。
3. 桌面轨迹 `grab` 新增重建条件：`homePkg && homeBaseReady && motionSettled() &&
   capsuleMoveSeq != homeSavedSeq` → 暂不走窗口帧，强制拍一张新的整屏底图。
   拖拽中 `motionSettled()=false`，继续用桌面窗帧不受影响；停稳 ≥320ms 后重拍底图，
   旧位置已经空出来，顺带把以前留下的扁平补丁/旧字一起清掉，重建完成后自动回桌面窗帧。

### 19.46 真实胶囊折射对齐实验台物理公式（dev-895）

用户反馈（液态玻璃实验台截图）：上方真实胶囊行的边缘形变很弱，像把压住的背景放大贴回边缘；
下方实验台胶囊（GlassLabView）才是明显的液态玻璃弯折 + 彩色色散。要求真实胶囊完全变成
实验台演示那颗的物理效果。

根因：实验台 AGSL 与真实胶囊 GlassGpu 是两套不同公式：
- 实验台：`dist=max(-d,0)`、`t=dist/band`、`bend=1-smoothstep(0,1,t)`、
  `k=thick*(1-1/ior)`、`off=-n*(k*bend)`（沿内法线向胶囊内侧取样，边缘位移最大、带尾归零），
  RGB 按 `(1±disp)/1` 三个偏移采样做色散，菲涅尔 `pow(1-t,3)*0.30+0.02`。
- 真实胶囊（dev-888~894）：外 4px 不折、向内按 `sampleDepth=edgeDist*(1-m)` 向边缘方向采样，
  `k` 多乘 2、无 RGB 色散、单点采样，方向与实验台相反，形变弱且无彩色边缘。

dev-895：
1. `GlassGpu.AGSL` 的折射主体改为与实验台完全一致的公式与结构：
   `band=min(uBand, hb*0.85)`、`bend=1-smoothstep(0,1,dist/band)`、`k=thick*(1-1/ior)`、
   `off=-n*k*bend`（限幅 `hb*0.55`）、RGB 三分量色散（`uDisp=0.020`）、
   `fres=pow(1-t,3)*uFres+0.02`。去掉外 4px 跳过、倒角压暗和 2px 硬亮线。
   磨砂开（`uEdgeOnly=1`）仍只画边缘带，alpha 用 `bend`（cleanFrame 时 ×0.92）衰减到 0；
   磨砂关整面玻璃时与实验台完全同式（uAlpha 可传不透明度）。
2. `GlassGpu.draw` 增加 `alpha`、`disp` 参数（默认 1.0 / 0.020），删掉未用的 `uBlur`。
3. `GlassLabActivity` 删掉自己维护的 RuntimeShader，改为直接调用 `GlassGpu.draw`
   （texScale=1、offset=0、edgeOnly=false、fres=0.30、alpha=opacity、disp=disp），
   从此实验台与真实胶囊共用同一份着色器，物理效果不可能再分叉。

### 19.47 2px 硬亮线 / 色散滑杆 + 蓝色滑杆 + 颜色选中环（dev-896）

用户要求：
1. 2px 硬亮线做成滑杆；调到 0 时完全去掉硬亮线，胶囊内侧折射带里的字和胶囊外侧的字直接无缝拼接。
2. 增加「色散」滑杆（与实验台同口径 0..60 → 0..0.060，默认 20）。
3. 设置页滑杆改蓝色（原为开关墨绿 Ui.ACCENT）。
4. 胶囊底色预设选中态改为「中间实心圆 + 外面套同色细环（中间留白）」。

dev-896：
- `GlassStyle.KEY_GPU` 打包串扩为 6 段：
  `"厚度%,折射率x100,弯折带宽dp,边缘提亮%,硬亮线%,色散‰"`，默认 `"45,145,20,0,100,20"`；
  旧 4 段串缺省字段按默认补齐。`hard = hardPct/100*0.45`（100 = 旧版固定 0.45，0 = 关闭），
  `disp = dispVal/1000`。
- `GlassGpu` 新增 uniform `uHard`（`draw(hard=...)`），在 fresnel 之后叠加
  `rim=(1-smoothstep(0,2,dist))*uHard`；`uDisp` 改由真实胶囊参数传入（默认 0.020）。
- `GlassPillDrawable` 两处 `GlassGpu.draw` 均传 `disp=gp.disp, hard=gp.hard`。
- `MainActivity` 折射手感区新增「2px 硬亮线」「色散」两条 SliderRow，实时写 KEY_GPU
  并 `RowWindowCore.refreshAll()`，松手广播 CONFIG。
- `IslandSlider` 填充色与圆头改蓝色 0xFF2F9BFF，圆头白色细描边。
- `tintPresetRow` 选中态用 LayerDrawable：外层同色 2dp 椭圆描边 + 内层 inset 5dp 实心圆；
  未选中仍是带 1dp 半透明描边的实心圆。

### 19.48 修复窗口截屏 333ms 限流 hook + 完整诊断补截屏行（dev-897）

用户用 dev-896 精简诊断验证：`截屏=开 共322张 错=窗限流(窗 1080x2400)`，
`takeScreenshotOfWindow` 仍被系统以 `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT` 拒绝，
证明 dev-892 的限流 hook 没清到窗口截屏时间戳。

根因（AOSP Android 16 `AbstractAccessibilityServiceConnection`）：
- 整屏 `takeScreenshot` 用 `private long mRequestTakeScreenshotTimestampMs`；
- 窗口 `takeScreenshotOfWindow` 用
  `private SparseArray<Long> mRequestTakeScreenshotOfWindowTimestampMs`（按 windowId 分桶）。
dev-892 只收集 `long/Long` 类型且名字含 screenshot 的字段，把长整型时间戳清零了，
但窗口用的 `SparseArray<Long>` 容器完全没清，所以窗口帧仍被 333ms 限流，
继而 `fastBlocked=true`、退回 340ms 慢节拍，诊断报 `错=窗限流`。

dev-897：
1. `DynamicIslandHook.hookScreenshotThrottle` 字段收集新增容器类型：
   `android.util.SparseArray`、`android.util.LongSparseArray`、任意 `Map`（名字仍含 screenshot）；
   hook 调用前对 long 置 0，对容器执行 `clear()`，整屏与窗口时间戳都清掉。
2. `MainActivity.showNotificationDiagNow` 完整诊断分支补上
   `LiveWindowA11yService.diagText()(lastGrabMode) ｜ 条带 ｜ 帧源`，避免必须切精简诊断才能看
   是否 `窗限流`。
3. `BuildTag.DIAG_BUILD = "dev-897"`。

验收：重启作用域后安装 dev-897 抓帧时诊断应显示
`截屏=开 共N张(窗 1080x2400)` 且不再出现 `错=窗限流`。

### 19.49 系统日志 root 兜底 + SystemUI crash 缓冲（dev-898）

用户反馈 SystemUI 崩溃后锁屏，但主诊断「崩溃文件」里仍是本 App 12-16 的旧崩溃，看不到 SystemUI。
原因：
1. `App.lastCrash` 只读本 App（含 `:shizuku`）filesDir 里的 `crash_*.txt`，SystemUI 是独立进程，
   崩溃不会写到这里；
2. `AutoSysLog` 只在 App 进程启动时、经 Shizuku 抓 logcat；诊断里 Shizuku=未运行，
   启动时直接静默跳过，主诊断也不展示；
3. 原 `CMD` 用 grep 只保留 `am_crash` 等摘要行，`crash` 缓冲里的 `FATAL EXCEPTION` 和堆栈
   会被 grep 过滤掉，即使抓到也看不到崩溃栈。

dev-898：
1. `AutoSysLog` 新增 `CRASH_CMD = logcat -d -v time -b crash | tail -n 150`，结果后附
   `── crash 缓冲（最后 150 行）──`，可看到 SystemUI 的 FATAL EXCEPTION 堆栈。
2. 新增 `AutoSysLog.grabNow(ctx, waitShizuku)`：优先 Shizuku；未运行/未授权/连不上时退回
   `RootShell.run`（root）。进程启动自动抓取与「时间链路」里的抓取按钮共用。
3. 「时间链路」按钮改为「抓系统日志（Shizuku / root）」；Shizuku 不可用时不再只提示去授权，
   有 root 就能抓。
4. `BuildTag.DIAG_BUILD = "dev-898"`。

## 19.50 dev-899：低延时帧通道 + 建行当场定字色（2026-12-17）

**低延时帧通道（App → 宿主进程）**
- `GlassSnapshot.shareToHost`：直连可用时按 90ms（~11fps）经 `HostBigDirect.pushGlass` 推帧，JPEG 质量 82；不再每帧同时广播。只有直连没有任何 sink 时才退回 `IslandBridge.glassShared` 广播，仍限 1.2s 一次。
- `HostBigCapsule` 收 `MSG_GLASS_FRAME`：由「每帧新建线程解码」改为单解码线程 + 最新帧覆盖（中间帧丢弃），解码完 `refreshAfterSnapshot()`；附 `glassChannelDiag()`（收/丢计数）。

**点击胶囊盒先取界面色深、边建行边定字色**
- `ToneSignal.prefetchNow(ctx)`：按当前快照顶部区域（屏幕 0~220dp、宽 12%~88%）采样明暗，立即 `setShot` 并 `HostBigDirect.pushTone` 同步宿主，同时 `GlassSnapshot.wakeFrames(1500)` 并请求补拍。
- 触发点：`IslandOverlayService.openPanelFromFlower` 开头、`showAppLayerApi` 建行前、`showBigMessageAttempt` 建面板前各调一次。
- `GlassStyle.applyTextContrast` / `applyTextContrastFor`：字色优先级改为「本 View 快照采样优先 → `ToneSignal` 兜底 → 配置色卡」，避免有效期 30s 的旧全局信号压过刚换页面的真实背景；新行首帧即按本行矩形采样定色。

## 19.51 dev-900：宿主玻璃帧诊断 + 背景快照开关同步（2026-12-17）

**问题**
- dev-899 诊断：`注入花` 里宿主 `snap=true`，但 `窗绘=64(880x159) 窗缺=64`、`无图` 全是宿主行窗——宿主每帧都判「没有快照」，玻璃走 fallbackColor 平面色，UI 注入看不到玻璃折射。
- 根因：`GlassStyle.snapshotEnabled(ctx)` 直接读 `context` 的 SharedPreferences；SystemUI 进程读不到 App 的 prefs，`glass_snapshot_enabled` 恒为默认 `false`，与是否收到帧无关。

**修复**
- 新增 `IslandBridge.EXTRA_GLASS_SNAPSHOT`：App 发 CONFIG 广播时带 `GlassStyle.snapshotEnabled(context)`。
- `DynamicIslandHook` 收到 CONFIG 时传给 `GlassStyle.applyHostConfig(..., snapshotOn=...)`；宿主进程下 `snapshotEnabled()` 返回宿主副本 `hostSnapshotOn`。
- 诊断增强：宿主 `drawDiag` 带 `snapOn=`；`HostBigCapsule.glassChannelDiag()` 带 `收/丢/帧龄`；`HostBigDirect.glassDiag()` 带推帧成功/失败/间隔/距上次（显示在「绘制：…」行）。

## 19.52 dev-901：SystemUI 重启后宿主配置丢失（2026-12-17）

**现象**
- 重启 SystemUI 后诊断：`注入花` 停在旧时间，`gp=? cls=false lens=false`，`花：宿主（窗=无）`，花/胶囊盒不显示；App 侧 `玻璃帧推` 正常但 `距上次` 越来越久。

**根因**
- `DynamicIslandHook` 收到 `ACTION_HOST_FLOWER` 时，广播里只带位置/尺寸，却调用 `IslandSystemUiHost.updateConfig(config, pkgs, icons)`；该函数无条件把 `configReceived = true`。
- SystemUI 新进程首次收到的往往是 `ACTION_HOST_FLOWER`（App 的 CONFIG 广播早于宿主接收器注册或错过），于是宿主误以为配置已齐，`ensure()` 不再发 `REQUEST_CONFIG`，玻璃参数、`snapshotOn`、`hostBigInject` 全用默认值。

**修复**
- `IslandSystemUiHost.updateConfig(..., full: Boolean = false)`：只有 `ACTION_CONFIG` 完整配置才置 `configReceived = true`；`ACTION_HOST_FLOWER` 的部分配置传 `full=false`。
- 新增 `maybeRequestConfig(ctx)`（1.5s 节流），在 `ensure()`、`showFlowerOnly()`、心跳里若未收到完整配置就重发 `ACTION_REQUEST_CONFIG`；App 服务启动/收到请求时补发 CONFIG。

## 19.53 dev-902：重启作用域校验修正（2026-12-17）

**问题**
- 「重启作用域」按钮用 root 杀 SystemUI 后，回读宿主自检里的 `代码=`（versionCode=516）和 App 的 versionCode 比较。所有 dev 测包 versionCode 都是 516，永远判等，Toast 误报「宿主已是新版」，即使 SystemUI 实际加载的是旧构建。
- 诊断告警与 `warnIfHostStale` 同样只比 versionCode，dev 构建间不告警。

**修复**
- 宿主 `hostDiag()` 增加 `构建=${BuildTag.DIAG_BUILD}`，并保留已有 `模块=<加载的 APK 路径>`。
- 「重启作用域」等待宿主回话改为比对 `构建=`；Toast / 事件记录显示宿主构建、本机构建、宿主进程、模块路径。
- 诊断告警和旧宿主提示改为比对 `构建=`，不一致时提示关闭再开启模块或重启手机。

## 19.54 dev-903：宿主行窗快照磨砂中间层（2026-12-17）

**问题**
- UI 注入宿主行窗 `fb=0`、`注模:overlay不吃系统模糊(已关)`：overlay 窗拿不到系统模糊，磨砂打开时没有中间磨砂层，只能整面快照 AGSL 折射 + 薄底色，看着偏通透。

**实现**
- 宿主 `/SystemUI` 收帧 `GlassSnapshot.adoptBitmapBytes` 解码后，在后台解码线程把快照缩到 1/4 并 `SeparableBlur` 成模糊小图（`hostBlur`，双缓冲发布；半径沿用 `GlassStyle.radiusDp` 折算到小图坐标）。
- `GlassPillDrawable.draw`：当 `!blurBacked`、磨砂开、非经典玻璃且有快照时进入 `fakeLive`：先按屏幕矩形把 `hostBlur` 映射进胶囊裁切区作中间磨砂层，再走 `live` 同款薄底色 + AGSL `edgeOnly` 边缘折射带（折射仍采样清晰 `sharp`）。
- App 进程无 `hostBlur` 时退回 `GlassSnapshot.bitmap`（App 侧模糊副本）。
- 宿主诊断 `注入花` 增加 `磨砂层=`（快照/系统/-）。

## 19.55 dev-904：system_server 窗口层直抓条带（2026-12-17）

**问题**
- dev-855 的整屏 `SurfaceControl.captureLayers(IBinder, Rect, float, int)` 在 Android 16 / Flyme 12 上没跑通，诊断一直是 `条带=无`，且 `stripNote` 没有回传；无障碍 `takeScreenshotOfWindow` 虽干净但帧率约 10fps、要经 App 转发。
- 整屏 `captureDisplay` / 整屏 `captureLayers` 会把 SystemUI 自己的大胶囊与状态栏拍进去，Flyme 上 `SkipScreenshot` 对系统截屏无效，事后排除自身层不可靠。

**实现**
- `WmFrameProbe` 在 system_server 内改抓**前台应用窗图层**：
  - 从既有 `WindowState` 表里选 `type=1..99`、宽 ≥65% 屏宽、高 ≥35% 屏高、可见且 `mLayer` 最大的应用窗；排除 `com.android.systemui` / `com.flyme.systemui`。
  - 图层句柄优先走 `WindowState.getClientViewRootSurface()`（AOSP Android 16 为 `mWinAnimator.mSurfaceControl`），失败再按 `getSurfaceControl` 和 `mWinAnimator.mSurfaceControl` / `mSurfaceController.mSurfaceControl` 字段兜底。
  - 抓帧优先 `SurfaceControl.captureLayers(ScreenCapture.LayerCaptureArgs)`（`LayerCaptureArgs.Builder(SurfaceControl).setSourceCrop(本地 0,0,w,h).setFrameScale(0.5f).build()`），找不到时退回 4 参 `captureLayers(SurfaceControl, Rect, float, int)`；不再走旧整屏/IBinder token 方式。
  - 8×8 抽样 alpha，透明像素 ≥45% 的帧拒绝（launcher 壁纸不在 launcher 窗层里，整窗透明会让无障碍/整屏底图继续兜底）。
  - 输出经既有 `probe_state role=glass_strip` 管道 fd 给 App；App 在 `stripLock` 内拷一份交给 `HostBigDirect.pushStripAsync` 转发宿主，宿主 `MSG_STRIP` 调 `adoptStrip(..., ctx)`。
- 节奏门控：仅当窗口表里存在可见的 `title=bubblecapsule_*` 宿主窗时抓帧；息屏或无胶囊窗 120ms 待机。活跃目标间隔 30ms（理论上限 ~30fps，受 SurfaceFlinger capture + 4 次 2.6MB 拷贝限制，实际约 20~30fps）。
- 宿主/App 的 `adoptStrip` 都生成/更新 1/4 缩略 `hostBlur`（`publishHostBlur`），供宿主行窗 `fakeLive` 磨砂中间层直接使用条带帧；`stripDiag()` 带 `rx=` 收货计数；`ready()` 认 `bitmap != null || strip != null`。
- 诊断：`WmFrameProbe` 的 `wm` 心跳开头增加 `抓窗=… 成/败 fps 耗 源 目标 注`（失败含异常类名/消息，便于确认是 `LayerCaptureArgs` 还是权限问题）；宿主 `注入花` 的 `玻璃帧:` 后面追加 `GlassSnapshot.stripDiag()`。

**口径**
- 帧源优先级不变：窗口层条带新鲜（3s 内）时无障碍快照退居兜底；条带源从整屏改为前台应用窗层，画面天然不含自己的胶囊。
- 抓帧只在 `bubblecapsule_*` 宿主窗在屏时进行，不做全天 30fps 常驻抓屏。

## 19.56 dev-905：窗口层抓帧诊断前置 + 待机/桌面处理（2026-12-17）

**问题**
- dev-904 用户装后诊断 `条带=无(rx=0)`，但精简诊断不显示 `系统框架窗探针` 行：分不清是 system_server 仍跑旧构建（只重启作用域不会换 system_server 代码），还是新抓帧在待机/失败。
- `captureDemand` 之前带 `visible(ws)` 且按 45% alpha 拒绝透明帧：前者可能把宿主窗判成不可见，后者在部分窗口抓帧 alpha 通道不可靠时会把正常应用窗误拒。

**实现**
- `LiveReserve.briefDiag` 末尾新增 `系统框架：` 行，取 `wm` 心跳 `候选=` 之前的摘要（含 `v=构建 hooks=… 抓窗=… 宿主窗=… 成/败/fps/耗/源/目标/注`）；旧 system_server 的 note 只有 `v=dev-903 hooks=N`，一眼可辨。
- `WmFrameProbe.startGlassStrip` 循环在 context 为空时重试 `systemContext()`，不再在启动早期一次拿不到就永久待机。
- `captureDemand` 只看窗口表是否有有效边框的 `title=bubblecapsule_*` 窗（旧版无 title 时兜底 SystemUI 顶部 2038 窄条窗）；去掉 `visible(ws)`。没有可用前台应用窗（桌面）时状态记 `桌面/无应用窗`，不进入失败计数。
- `pickAppWindow` 跳过 launcher 包（桌面窗层不含壁纸，透明图无意义）；删掉按 alpha 拒绝透明帧的检查。
- `wm` 诊断摘要增加 `宿主窗=有/无`、`抓窗=桌面/无应用窗` 状态。

## 19.57 dev-906：wm 探针诊断被 card 探针覆盖修复（2026-12-17）

**问题**
- dev-905 精简诊断的 `系统框架：` 行显示的是 `com.flyme.systemuitools 顶=无 大=无`，不是 `WmFrameProbe` 的 `抓窗=…`。
- 根因：`CapsuleClockProvider` 对任何 `role` 的 `probe_state` 都调用 `LiveReserve.onWmNote(note)`；Aicy / `com.flyme.systemuitools` / 桌面的 `LiveCardProbe` 每 500ms 上报一次 `role=card` 的 `note`，把 system_server 每 800ms 一次的 `role=wm` 抓窗诊断整行盖掉，`wmProbeAlive` 也被 card 探针置真，掩盖「system_server 没装载/没重启」状态。

**实现**
- `CapsuleClockProvider` 仅在 `role == "wm"` 时把 `note` 写入 `LiveReserve.onWmNote`；`role == "card"` 的 `note` 仍走既有 `onCardProbeText`，互不覆盖。
- 精简诊断 `系统框架：` 从此只显示 system_server 的 `v=构建 hooks=… 抓窗=… 成/败 fps 源 目标 注=…`；如果 system_server 仍跑旧构建只显示 `v=dev-905 hooks=N（…）`，如果没装载/没重启则显示「没装载」。

## 19.58 dev-907：窗层抓帧反射入口改为 ScreenCapture.captureLayers（2026-12-17）

**dev-906 实测**
- 诊断 `系统框架：v=dev-906 hooks=6 抓窗=待机 宿主窗=无 成=0 败=33 0fps 耗=1ms 源=- 目标=- 注=失败:IllegalStateException:窗层captureLayers失败:无可用方法`。
- 说明 system_server 已加载 dev-906，也进过宿主窗存在、选到前台应用窗的抓帧分支，但 `captureLayerBuffer` 在 `SurfaceControl` 上既找不到单参 `captureLayers(LayerCaptureArgs)` 也找不到 4 参重载，直接抛「无可用方法」。

**根因**
- `captureLayers(LayerCaptureArgs)` 是 `android.window.ScreenCapture` 的静态方法，不在 `android.view.SurfaceControl`；dev-904 的反射查找把 owner 写成了 `SurfaceControl`。

**实现**
- `captureLayerBuffer` 按 `[android.window.ScreenCapture, android.view.SurfaceControl]` 顺序查找单参 `captureLayers(*LayerCaptureArgs)`，成功时 `stripMode=窗层LayerCaptureArgs@ScreenCapture`。
- 再按同顺序兜底 4 参 `captureLayers(SurfaceControl, Rect, float, int)`，成功时 `stripMode=窗层4参@<类名>`。
- 两者都没找到时异常信息带 `owner=ScreenCapture/SurfaceControl`，便于区分「类不存在」与「签名变化」。

## 19.59 dev-908：修前台应用窗筛选（避免抓到后台旧窗）+ 选窗诊断（2026-12-17）

**现象**
- dev-907 诊断：窗口层条带已成功（成>0、rx 持续增长、33fps），但截图里大胶囊压在豆包白底页面上却呈一块均匀灰玻璃+暗边，背景内容完全不对。
- 根因怀疑：`pickAppWindow` 用 `ws.javaClass.getMethod("isVisible")` 找可见性；Android 16 上 `WindowState.isVisible` 不是 public 方法，反射失败被 `getOrDefault(true)` 吞掉，后台旧 Activity 窗（bubblecapsule 设置页，含预览胶囊图）也被当「可见」；一旦其 `mLayer` 较高，`pickAppWindow` 会一直抓后台旧窗，玻璃采到旧设置页的预览图 → 灰底+暗边，看起来「效果没上去」。

**实现**
- `visible(ws)` 改为综合判断，任一项明确不可见即排除：
  - `ActivityRecord` 的 `mVisibleRequested` / `mVisible` / `isVisible()`；
  - `WindowState.mViewVisibility == 0`、`mHasSurface == true`、`mHidden == false`；
  - `findNoArgMethod` 遍历声明方法并 setAccessible 调 `isVisible()`（不再用 public-only `getMethod`）。
- `captureDemand` 判断宿主胶囊窗 (title=bubblecapsule*) 也要求 `visible(ws)`，避免隐藏旧宿主窗让探针常驻抓帧。
- `pickAppWindow` 记录最多 6 个全屏应用窗候选到 `候选窗=`（`pkg:L层:V可见/s表面v视Visibility/a活动可见:尺寸@top`），写进 `系统框架：` 摘要。
- `stripTarget` 追加 `L<layer>`；新增 `目标史=`（最近目标窗切换，`HH:mm:ss:pkg@wxh`，最多 110 字），可确认切到别的 App 后目标是否跟着切换。

## 19.60 dev-909：窗层抓帧关闭「包含上层图层」——条带不再拍进宿主大胶囊自己（2026-12-17）

**现象**
- dev-908 已确认 `系统框架：v=dev-908 … 源=窗层LayerCaptureArgs@ScreenCapture 目标=bubblecapsule 1080x2400@0,0`，条带 33fps、0 失败，App `条带 rx` 持续增长；
- 但截图（13:49 诊断弹窗）里宿主大胶囊仍是「内部均匀灰 200~221 + 四周一圈暗边 37~45」，背景里的白色诊断弹窗和大标题完全透不出来；
- 对比像素：暗边亮度 37~45 恰好等于胶囊自身边框，内部 200~221 等于胶囊自身灰玻璃 —— 不是采样错位，也不是旧图，是条带把宿主大胶囊本身拍进去后「玻璃折射自己」。

**根因**
- `ScreenCapture.LayerCaptureArgs.Builder` 默认**包含根图层之上的图层**（`captureIncludingLayers` 默认 true）；
- `buildLayerCaptureArgs` 原先只设了 `setSourceCrop` / `setFrameScale`，没有关掉这个开关；
- 因此抓 `bubblecapsule` 应用窗口时，位于它上面的 SystemUI/宿主大胶囊浮层也被合成进条带；宿主再把这条带当折射/磨砂背景，看到的永远是上一帧自己的灰底+暗边；
- 4 参回退 `captureLayers(layer, rect, scale, 1)` 最后一个参数 `captureIncludingLayers` 同样传了 1，也是包含上层。

**实现**
- `buildLayerCaptureArgs` 增加反射调用 `setCaptureIncludingLayers(false)`，只抓目标窗口自己的图层子树；
- 4 参回退改为 `captureLayers(layer, rect, scale, 0)`，`stripMode=窗层4参(仅窗)@…`；
- 新增 `stripOnlyWindow` 诊断字段（`stripInfo` 中输出 `仅窗=已关(仅窗)/4参0/缺setCaptureIncludingLayers/未设`），下次诊断可一眼确认开关是否实际生效；
- 其余可见性筛选、目标史、条带管道保持不变。

**验证期待**
- 诊断 `系统框架：` 出现 `仅窗=已关(仅窗)`；
- 宿主大胶囊压在白色诊断弹窗上时，内部磨砂应透出白底和标题暗影，边缘折射带应采到周围白底/黑字，不再是整圈 38 灰暗边；
- 若下次诊断显示 `仅窗=缺setCaptureIncludingLayers`，说明 Android 16 改了 Builder 方法名，再按实际方法名补。

## 19.61 dev-910：反射沿 Builder 继承链找 setCaptureIncludingLayers（dev-909 未生效修正）（2026-12-17）

**现象**
- dev-909 诊断：`系统框架：v=dev-909 … 源=窗层LayerCaptureArgs@ScreenCapture 仅窗=缺setCaptureIncludingLayers`；
- 截图里大胶囊压在白色诊断弹窗上仍是灰底+整圈暗边，说明条带仍包含宿主胶囊自己 —— dev-909 的关闭参数根本没调用到。

**根因**
- dev-909 的 `opt()` 只用 `builderCls.getDeclaredMethod(name, param)` 查 `LayerCaptureArgs$Builder` 自己声明的方法；
- Android 16 上 `setCaptureIncludingLayers` 等参数方法声明在父类 `ScreenCapture$CaptureArgs$Builder` 上，子类查不到 → `opt` 返回 false。

**实现**
- `opt()` 改为沿 `builderCls -> superclass -> …` 逐级 `getDeclaredMethod` + `setAccessible`，再兜底 `getMethod`；
- 失败时把继承链上所有含 `Capture/Include/Child/Layer` 的方法名拼进 `仅窗=缺setCaptureIncludingLayers[...]`（截 140 字），下次诊断可直接看到真实方法名；
- 其余不变。

**验证期待**
- 诊断显示 `仅窗=已关(仅窗)`，且 4 参回退时为 `4参0`；
- 宿主大胶囊压在白色诊断弹窗上时，玻璃中间透出白底与标题暗影，边缘折射随背景变化，不再是固定灰底+暗边。

## 19.62 dev-911：Android 16 Builder 无 setCaptureIncludingLayers + 条带像素探针（2026-12-17）

**dev-910 诊断事实**
- `仅窗=缺setCaptureIncludingLayers[-$$Nest$fgetmChildrenOnly,-$$Nest$fgetmLayer,setChildrenOnly,setLayer,-$$Nest$fgetmCaptureSecureLayers,…]`；
- Android 16 的 `LayerCaptureArgs$Builder` 没有 `setCaptureIncludingLayers` 方法名，dev-909/dev-910 的关闭参数都未生效；
- 宿主 `注入花` 里出现 `窗绘=39(880x159) / 总绘=47(880x159:win) / off=1049,561`（小面板行淡出用 `windowPill` 无 posProvider，采样偏移错误），而大胶囊 ACK 里 `off=100,211` 正常；两套 drawable 的 `GlassGpu.lastUniforms` 共用一个静态变量，诊断会互相覆盖，需注意区分。

**实现**
- `buildLayerCaptureArgs` 不再只查固定方法名：沿 Builder 继承链找任何名字含 `Including` / `AboveLayers` 的单参 boolean/int 方法，找到就传 false/0，并把实际方法名写进 `仅窗=已关(<方法名>)`；
- 若仍找不到，`仅窗=缺Including开关[set…]` 列出继承链上全部 `set*` 方法名（排除 `$$Nest` 编译器方法，限 190 字），下一轮可直接看到可用的真实 API；
- 4 参回退恢复传 1（旧签名语义未确认，避免误抓成子图层）；
- `GlassSnapshot.stripDiag()` 增加固定屏幕坐标像素探针：`采[750,260=#……,350,330=#……,540,216=#……,540,368=#……]`，App 与宿主诊断里的 `条带=` 行都会带上。压在白色诊断弹窗上时，若条带干净应看到白底/黑字；若看到 #C8C8C8 / #252525 就是仍含胶囊自己或采样错位。

**注意**
- `windowPill` 没有 `posProvider` 时 `screenPos()` 在 overlay 窗里仍可能报错位（1049,561），小面板行淡出 `rowFadePlate` 会触发；dev-912 再统一补 posProvider 或让 windowPill 走窗口参数。

## 19.63 dev-912：条带全 0 抓帧排查 + hostBlur 清缓冲 + 候选 SurfaceControl（2026-12-17）

**dev-911 诊断事实**
- App 与宿主 `条带=` 探针 4 点全 `#000000`：App `条带=540x1200(17ms前 rx=471) 采[750,260=#000000,350,330=#000000,540,216=#000000,540,368=#000000]`，宿主同样全 0；但截图胶囊仍是灰底+暗边；
- 宿主 `总绘=409(880x159:plate)`，说明可见胶囊是 `capsulePlate`（有 posProvider），不是小面板的 `windowPill`；
- `LayerCaptureArgs$Builder` 全部 `set*` 方法：`setChildrenOnly,setLayer,setAllowProtected,setCaptureSecureLayers,setExcludeLayers,setFrameScale,setGrayscale,setHintForSeamless…`（无 Including 开关）；
- `hostBlur` 双缓冲复用时没有先清空：一旦条带全透明/全 0，`drawBitmap(透明)` 不会盖掉旧图，旧灰底模糊图会永久残留 → 屏幕仍是稳定灰底，而 AGSL 边缘采到全 0 条带 → 一圈暗边。

**实现**
- `buildLayerCaptureArgs` 显式调用 `setChildrenOnly(false)`（避免默认只抓子层导致透明图），`仅窗=` 前缀加 `chOnly=false(true/false)`；
- `captureStrip` 改为按候选 SurfaceControl 依次抓：`getClientViewRootSurface` / `getSurfaceControl` / `ws.mSurfaceControl` / `ws.mSurface` / `mWinAnimator…` / `mSurfaceController…`，解出全 0 就试下一个，非全 0 即停；诊断加 `表=<来源>` 与 `图=样=XXXXXXXX 非零=n/1024`（system_server 侧解码后的中心像素和采样非零计数）；
- `decodeLayer()` 抽成复用缓冲的解码函数；`looksBlank()` 判断全 0；`imageProbe()` 给中心 4 字节和非零比例；
- `GlassSnapshot.publishHostBlur` 画之前 `out.eraseColor(0)`，条带异常时不再残留旧灰图；
- `stripDiag()` 探针改为 8 位 ARGB（`#AARRGGBB`）、附带 `s=0.50 o=0,0` 与 8x8 网格均值 `均AARRGGBB=#…`，区分透明黑与不透明黑。

**验证期待**
- `系统框架：` 出现 `表=… 图=样=…… 非零>0`；App `条带=` 采样不再是全 `#000000`；
- 若某候选抓到正常白底/黑字条带，大胶囊压在诊断弹窗上时应透出白色背景和标题暗影；若 `chOnly=false(true)` 后首个候选即正常，则说明 Android 16 默认 childrenOnly 曾为 true。

## 19.64 dev-913：宿主未收条带排查 + 转发诊断 + refreshMaterials 坐标回调修复（2026-12-17）

**dev-912 真机诊断**
- 条带抓帧已修复：`仅窗=chOnly=false(true)`，system_server `表=getClientViewRootSurface 图=样=F4F5F9FF 非零=1026/1026`；
- App 端条带正常：`条带=540x1200(24ms前 rx=68) s=0.50 o=0,0 采[...=#FFF4F5F9...] 均AARRGGBB=#FFF5F6F8 帧源=条带`；
- 宿主注入花仍 `条带=无(rx=0)`、`磨砂层=快照` → 宿主进程没有收到/采纳条带，继续用旧快照所以画面还是灰底；
- 宿主再次出现 `窗绘=6(880x159)`、`总绘=18(880x159:win)` 与 `off=100,1267`；
- 代码检查发现 `HostBigCapsule.refreshMaterials()` 在 CONFIG 广播时调用 `GlassStyle.capsulePlate(row, w.blurBacked, useStrip=true)`，**漏传 posProvider**，覆盖掉 attach 时设置的正确坐标回调，之后 overlay 窗口只能退回 `getLocationInWindow` 推算，可能得到错误偏移；同时 `HostRowWindow.refreshGlass()` 只 invalidate 不重建材质。

**实现**
- `GlassSnapshot.adoptStrip` 改为按 `ctx.packageName == BuildConfig.APPLICATION_ID` 判断 App 调用方，不再依赖 `GlassStyle.hostProcess`（若进程被误判为宿主会完全不转发）；App 侧只转发条带、不再重复 publishHostBlur，宿主侧照旧生成模糊层；
- 加转发诊断（App 诊断 `条带=` 行末尾）：`转=试/排/无sink/忙 hostProc=... 直连[sink= alive= busy= 发= 败= 完= err=]`，`HostBigDirect` 记录发送/失败/完成计数与 busy 时长；
- `HostRowWindow` 抽出 `applyBackdrop()`：带完整 `posProvider` 生成 `capsulePlate(...useStrip=true)` 并应用文字对比；`attach` 与 `HostBigCapsule.refreshMaterials()` 都调用它，不再丢失坐标回调；
- `BuildTag` → dev-913。

**验证期待**
- App 诊断出现 `转=试>0/排>0 ... 直连[... 发>0 ...]`；宿主 `玻璃帧:` 后 `条带=540x1200(... rx>0)`，`磨砂层=` 由宿主快照变为新的条带模糊层；
- 正常时 `大:` 坐标应回到 `off=100,211`；若 `发=0` 或 `败>0`，直接按 `err=` 定位。

## 19.65 dev-914：桌面场景「壁纸层 + 启动器层」合成条带（2026-12-17）

**问题**
- dev-913 用户真机确认应用窗/弹窗上大胶囊已经能透出真实背景（条带抓帧正常、宿主收到条带），但反馈**桌面时没有快照**；
- 根因：`WmFrameProbe.pickAppWindow()` 跳过 `pkg` 含 `launcher` 的窗口（launcher 窗口层不含壁纸，单抓会得到透明区），`captureDemand()` 在没有普通应用窗时直接进入「桌面/无应用窗」待机 → 桌面期间 system_server 完全不抓帧，宿主只能显示旧快照或纯色。

**实现**
- `pickDesktop()`：从 WindowState 表中找两类窗口：
  - 壁纸窗：`attrs.type == 2013` 或包名含 `wallpaper`，surface 存在、帧面积 ≥ 屏 50%，取面积最大；
  - 启动器窗：`type 1..99`、包名含 `launcher`、可见、帧面积 ≥ 屏 65%×35%，按 layer/面积取顶层；
  - 桌面候选写入 `候选窗=桌[...]` 前缀便于诊断。
- `captureDemand()`：无普通应用窗但 `pickDesktop() != null` 时状态改「抓帧(桌面)」，允许抓帧；桌面抓帧节拍降到约 10fps（100ms），应用窗保持 30ms。
- `captureDesktopStrip()`：壁纸层按屏幕交集裁剪（窗口局部坐标 = 屏幕坐标 - win.l/t，支持壁纸窗超出屏幕/偏移），输出 540×1200 底图；再把 launcher 层按 alpha 叠上去（launcher 透明区露真实壁纸，图标/文字来自 launcher 层）。两层分别按 `resolveSurfaces()` 多候选抓帧；每层字节和 Bitmap 缓存复用，不每帧新建。
- `finishStrip()`：抽出公共管道发送逻辑；桌面条带 `ox=0, oy=0, scale=0.5`，来源诊断 `stripSurfaceSrc=desktop(w=ok:壁纸包,l=ok:launcher包)`，目标串 `桌面 壁纸… + 启动器…`。
- `BuildTag` → dev-914。

**验证期待**
- 桌面（及 launcher 应用列表）诊断：`抓窗=抓帧(桌面)`、`候选窗=桌[W:壁纸…;L:launcher…]`、`表=desktop(w=ok:…,l=ok:…)`、`图=样=… 非零>0`；
- App `条带=` 持续 rx 增长，宿主 `条带=` 不再为无；桌面胶囊透出当前壁纸和图标而不是旧快照/灰底；
- 若 `表=desktop(w=no:…,l=ok:…)` 说明壁纸窗未被识别（type 不同或 surface 不可用），按候选窗里 W: 项调整筛选。

## 19.66 dev-915：桌面合成路径同样按 30ms 节拍尝试（2026-12-17）

- 用户要求“全部30帧尝试”：取消 dev-914 桌面合成降频 100ms 的限制；
- `startGlassStrip` 循环不再区分 `抓窗=抓帧(桌面)`，统一 `STRIP_INTERVAL_MS = 30L`（上限 ~30fps，实际帧率受双层抓帧+合成+管道耗时影响）；
- 其余抓帧/合成/转发逻辑不变；`BuildTag` → dev-915，WmFrameProbe 改动需整机重启或重启 Zygote。

## 19.67 dev-916：AGSL 折射后按胶囊底色染色（2026-12-17）

- 用户要求：AGSL 里折射后加 tint 染色的片段，且颜色与胶囊颜色一致。
- `GlassGpu`：
  - `draw(...)` 新增 `tintColor: Int = 0`，传入 shader 新 uniform `float4 uTint`（R/G/B 归一化 + alpha = 胶囊底色浓度）；
  - AGSL 在 `content.eval` 折彩色散采样并取出 `sr/sg/sb` 之后、fresnel/rim 高光之前，执行 `sr = sr*(1-uTint.a)+uTint.r*uTint.a`（G/B 同），把折射底色染成胶囊当前颜色；
  - `lastUniforms` 增加 `tint=#RRGGBB@a` 诊断字段。
- `GlassPillDrawable`：
  - 在 refraction 分支前统一计算 `capsuleTint`（与后面 fill 完全同源：`tintProvider(liveLike)`，无快照/不折射时 fallbackColor），传给 live 边缘带与整块折射两处 `GlassGpu.draw(tintColor = capsuleTint)`；
  - 后续 `fill.color` 直接复用 `capsuleTint`，保证 AGSL 染色与胶囊色一致。
- `BuildTag` → dev-916；宿主/App 需重启作用域或重启手机后加载新 shader。

## 19.68 dev-917：大胶囊半圆柱玻璃立体感（2026-12-17）

**问题**
- 用户反馈大胶囊偏平，想要“更有立体感、半圆形的玻璃胶囊感”；
- 宿主走 `fakeLive`（沿用快照模糊层）时，`GlassPillDrawable` 的 `sheen/gloss/grain` 整体被 `if (lensOn && !liveLike)` 跳过，只剩均匀底色 + 淡 AGSL 边缘，立体明暗完全缺失。

**实现**
- `GlassPillDrawable` 新增 `drawCylinderGlass()`，所有非经典玻璃胶囊统一绘制，顺序放在 `liveEdgeDraw` 之后、描边之前：
  1. 纵向半圆柱明暗渐变（顶边 33% 白 → 上半 18% 柔光带 → 中部透明 → 下半渐暗到 36% 黑内阴影）；
  2. 左右两端柱面反光（横向渐变，两端略亮、中间透明），强化半圆截面的弧面；
  3. 顶部弧形高光：上半区 clip 内沿胶囊内缩描边，横向亮弧（中段最亮、两端渐隐），条宽约 `h*0.028`（1.2–5.5px）；
  4. 底部内反光：下半区细冷白弧（`h*0.020`，1–4px），与顶部亮弧呼应出玻璃厚度。
  - 四组 LinearGradient 按矩形几何缓存，复用 `cylBody`/`cylArc` Paint，不每帧新建。
- `GlassGpu` AGSL 同步加入半圆柱受光：按 `ny = lp.y / hs.y` 计算 `topLit / bottomDark / domeSpec`，折彩色散与 tint 混合后做 `domeK = 1 + 0.10*topLit - 0.15*bottomDark` 亮度塑形，并在 `ny≈-0.58` 位置加一条柔和高光带（`+0.05*domeSpec`），让边缘折射带也带弧面明暗。
- `BuildTag` → dev-917；宿主/App 需重启作用域或整机重启加载新绘制代码。

## 19.69 dev-918：小胶囊同步半圆柱玻璃立体罩层（2026-12-17）

- 用户反馈大胶囊立体感可以了，小胶囊也一起改。
- 小胶囊（AppRowPanel / InboxPanelView / CapsuleRowWindow / MediaIslandView 等）与宿主行窗都走 `GlassPillDrawable`，本身共享 `drawCylinderGlass()`；
- 修复一个边界：`pillPath` 之前只在 `if (snapshot != null)` 块里建立，小胶囊走真模糊/live（无快照）时 `drawCylinderGlass` 的 `clipPath(pillPath)` 会裁到空路径，导致立体罩层完全不显示；
- `drawCylinderGlass` 开头按当前 `r/radius` 重建 `pillPath`（`addRoundRect`），保证小胶囊在快照磨砂、系统真模糊、无快照兜底三种分支都画出同样的纵向柱面明暗、顶部弧形高光、底部内反光和两端柱面反光；
- `BuildTag` → dev-918，宿主/App 重启作用域或整机重启生效。

## 19.70 dev-919：宿主小面板行接入 GlassPillDrawable（小胶囊立体生效）（2026-12-17）

**问题**
- dev-918 真机诊断显示小胶囊仍是纯紫色平色块，`窗口` 只画了大胶囊（`总绘=2(880x159:plate)`、`窗绘=0`）；
- 根因：小面板行由 `InboxPanelView.applyPillBackground()` 构建，其中 `if (systemWindow && !panelRealBlur)` 分支直接返回 `pillBackground()` 的 **GradientDrawable 纯色板**（注释仍是旧的“宿主进程不跑 screencap”），绕开了 `GlassPillDrawable`；所以 dev-916/917/918 的 AGSL tint、折射、半圆柱立体罩层都不会画在小胶囊上。

**实现**
- 删除该提前返回分支，让 systemWindow 小面板行与普通小胶囊走同一条材质链路：
  - `GlassPillDrawable(host=view, fallbackColor=solidTint, tintColor=snapshotTint, tintProvider={ live -> liveTint/snapshotTint }, strokeColor=..., useStrip=true)`；
  - strip 条带已由 App 通过 `HostBigDirect` 推到宿主（诊断 `条带 rx>0`），无条带时仍以 `fallbackColor` 纯色兜底，条带到达后 `GlassSnapshot.notifyViews()` 自动重绘；
  - 由此小胶囊也获得 AGSL 折射 + 胶囊 tint 染色 + `drawCylinderGlass` 半圆柱立体罩层；
- `BuildTag` → dev-919，重启作用域/整机重启验证。

## 19.71 dev-920：底色浓度上限 60% → 100%（2026-12-17）

**问题**
- 设置页「底色浓度」滑杆内部范围虽是 0..100，但旧映射 `densityAlpha = 64 + 0.9v`（上限 154≈60%）、
  滑杆右侧显示也在 `v=100` 时只到 `60%`；玻璃着色 `scaledAlpha` 还按 `styleBase × v/55` 封顶，100 档更弱。
- 用户要求「底色浓度可以最高调到 100」。

**实现**
- `GlassStyle.densityPercent(v)`：滑杆显示改用实际 alpha 百分比；`v=100` 显示 `100%`。
- `densityAlphaOf(v)`（纯色兜底 / `solidTint` / `light()` 判字色）：
  - `0..55` 保持原 `64 + 0.9v`（0→25%、55→44%）默认观感不变；
  - `55..100` 线性抬升，`100 → 255`（100% 不透明）。
- `scaledAlpha()`（玻璃 `snapshotTint/liveTint` 的 tint alpha）：
  - `0..55` 保持 `styleBase × v/55`；
  - `55..100` 线性抬升，`100 → 255`（100%，AGSL tint 与底色层同步满浓度）。
- 宿主 `applyHostConfig` 仍按 `0..100` 接收，无需改协议；诊断里的 `浓度=` 仍是滑杆内部值。

## 19.72 dev-921：磨砂关仍走玻璃链路 + 100% 浓度保留折射明暗（2026-12-17）

**问题（dev-920 真机反馈）**
- 诊断：`磨砂=关 ｜ 浓度=100 ｜ 透镜=开 ｜ 玻璃=AGSL折射`；截图中宿主小面板四行变成均匀纯蓝 `#2684CE` 实色板，无折射、无圆柱高光。
- 两个根因：
  1. `InboxPanelView.applyPillBackground()` 仍有 `if (!GlassStyle.enabled(context))` 提前返回纯色 `GradientDrawable`——`enabled` 只代表磨砂开关，磨砂关但透镜开时也会被挡掉，小面板行完全绕过 `GlassPillDrawable`；
  2. `GlassGpu` AGSL 的 tint 在 `uTint.a = 1.0` 时直接 `sr = uTint.r`，把折射采样完全替换成纯底色，位移/纹理全部抹平。

**实现**
- `InboxPanelView.applyPillBackground()`：提前返回条件改为 `!GlassStyle.glassPath(context)`（磨砂关且透镜也关才走纯色板）；磨砂关 + 透镜开 → `GlassPillDrawable` 整块 AGSL 折射（`edgeOnly=false`）+ tint + `drawCylinderGlass`。
- `GlassGpu` AGSL：tint alpha > 55% 后逐步启用「有色玻璃」染色——按采样亮度 `sampleLum` 调 `tintMod = 0.55+0.90*sampleLum`（clamp 0.30..1.45），保留折射画面的明暗纹理；≤55% 仍走原线性 mix，默认观感不变；100% 时色相为底色但纹路/半圆柱明暗仍在。
- `BuildTag` → dev-921。

## 19.73 dev-922：修宿主磨砂偶发透明闪烁 + 音乐/空消息胶囊无字（2026-12-17）

19:46 录屏帧与 19:48 诊断（磨砂=开、浓度 85、宿主 `磨砂层=快照`、`玻璃帧收=5 丢=5`）暴露两处问题：

1. **小胶囊中段磨砂偶发透明/闪烁**
   - 根因：`GlassSnapshot.publishHostBlur()` 在后台线程每帧按 `hostBlur===A ? B : A` 双缓冲重写，写前 `out.eraseColor(0)`；UI 线程 `GlassPillDrawable.draw` 的 `fakeLive` 路径同时读旧 `hostBlur`。若 UI 一帧跨过两次发布（多行绘制/掉帧），正在读的那张会被选作 `out` 并清成透明，屏上即中段磨砂瞬间透出/闪烁。
   - 修复：`GlassSnapshot` 增加 `hostBlurLock`，`publishHostBlur` 全段（选缓冲、清空、绘制、模糊、换 `hostBlur`）加锁；新增 `drawHostBlurFrame(canvas, sx, sy, dst, paint)` 在锁内取当前 `hostBlur` 并按 `hostBlurScale` 裁剪绘制到目标矩形。`GlassPillDrawable` 的 `fakeLive` 磨砂层改走该入口，非宿主 `hostBlur` 的兜底 bitmap 仍按原缩放绘制。
   - 效果：绘制期间缓冲不会被清空，消除中段透明/闪烁；读者只在绘制瞬间持锁。

2. **音乐胶囊没字（首行只剩占位圆）**
   - 根因：`MediaIslandView.mirrorModel()` 发送消息行的条件只有 `messageShowing && messageRow.visibility==VISIBLE`，未校验 `lastMsg` 是否为空/内容是否为空；消息状态晚一拍时会把 `type=message`、`title/subtitle/pkg` 全空的 `HostBigRowState` 发给宿主，`HostBigRowFactory` 走 `HostBigMessageRow`，屏上就是只有 32dp 半透明占位圆、无文字无按钮的空白胶囊。音乐行标题取 `titleScroll.currentText()`，元数据/滚动体尚未就绪时会为空；`HostBigMusicRow.bind()` 标题也只回退 `state.pkg`，同样可能空白。
   - 修复：
     - `mirrorModel()` 消息行必须 `lastMsg != null` 且 `title`/`text` 至少一项非空才发送；
     - 音乐行标题空时兜底为 `currentPkg`，包名也空则「音乐」；`HostBigMusicRow.bind()` 同步兜底（`title.ifBlank { pkg.ifBlank { "音乐" } }`）；
     - `HostBigCapsule.show()` 宿主侧兜底：快照仅由空消息行（type=message 且 title/subtitle/pkg 全空）组成时直接按空快照收起，不显示空白胶囊。

改动文件：`GlassSnapshot.kt`、`GlassPillDrawable.kt`、`MediaIslandView.kt`、`HostBigRowFactory.kt`、`HostBigCapsule.kt`、`BuildTag.kt`（dev-922）。

## 19.74 dev-923：胶囊底色新增「自定」取色盘入口（2026-12-17）

用户截图黄圈位置（八档预设「白」右侧）要求放置自定义底色入口，点击出现取色盘，胶囊可使用自定颜色。

- 设置页「胶囊底色」行在「白」右侧新增第九档「自定」：未选过时显示彩虹环；选过自定义后显示上次自定义色；当前为自定义底色时套选中环（与预设相同）。
- 点击「自定」弹 `AlertDialog`，内嵌 `ColorPickerView`（HSV 色盘 + 右侧明暗竖条 + 棋盘格预览 + A/R/G/B 四通道滑杆，hex/rgb/rgba 输出）；初始颜色取 `GlassStyle.snapshotTint(context)`，即当前胶囊实际呈现的 tint。
- 点「应用」后写偏好：
  - `KEY_TINT_RGB = 选中 RGB`，`KEY_TINT_CUSTOM_RGB = 选中 RGB`，`KEY_TINT_CUSTOM = true`，`KEY_TINT_ORIGINAL = false`；
  - `KEY_BRIGHTNESS = DEFAULT_BRIGHTNESS(50)`（选中色即所见，明度滑杆归中；之后仍可继续调）；
  - `KEY_TINT_DENSITY = GlassStyle.densityForAlpha(context, 选中 alpha)`：按当前样式档 `scaledAlpha(live=false)` 曲线反推浓度滑杆值，使取色盘 alpha 尽量对应当前玻璃实际透明度（alpha 下限 6/255）。
  - 同步刷新明度/浓度滑杆 UI（不触发 fromUser）、重建色块、`RowWindowCore.refreshAll()`、`IslandBridge.updateConfig` 广播 CONFIG。
- 点任一预设或「初始」都会写 `KEY_TINT_CUSTOM = false`（恢复原有预设/初始口径，预设选中态逻辑不变）。
- GlassStyle 新增：`KEY_TINT_CUSTOM`、`KEY_TINT_CUSTOM_RGB`、`tintCustom(context)`、`densityForAlpha(context, alpha)`；宿主 `applyHostConfig` 新增 `tintCustom` 字段，经 `EXTRA_GLASS_TINT_CUSTOM` 随 CONFIG 同步；自定义底色下样式 D 的固定暗色 `0x0A0A0C` 与样式 C 的奶油暖白不再覆盖用户所选 RGB（仅自定义档例外，预设口径不变）。
- 新文件：`app/src/main/java/com/example/colorpicker/ColorPickerView.kt`（单文件自定义取色器，含 `ColorValue` 输出与 `OnColorChangeListener` 回调）。

改动文件：`MainActivity.kt`、`GlassStyle.kt`、`IslandBridge.kt`、`DynamicIslandHook.kt`、`BuildTag.kt`（dev-923）、新增 `colorpicker/ColorPickerView.kt`。

## 19.75 dev-924：胶囊底色九格等宽排布，修正「自定」超出右边界（2026-12-17）

用户截图：胶囊底色行加入第九格「自定」后，仍按固定宽度 28dp 圆 + 左右 5dp padding 排布，总宽超过卡片可用宽度，「自定」被右边界裁掉半颗。

- `MainActivity.tintPresetRow()`：去掉 `HorizontalScrollView`，色块行直接 `MATCH_PARENT` 放入卡片；每个色块单元改为 `LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)` 等宽均分，去掉单元左右 5dp padding，圆点仍 28dp 居中。
- 9 格（初始/红/黄/蓝/绿/紫/黑/白/自定）在 360dp 屏上均匀排满整行，全部完整可见、无需横向滑动；文字标签与选中环沿用原逻辑。

改动文件：`MainActivity.kt`、`BuildTag.kt`（dev-924）。

## 19.76 dev-925：修自定义浅色底色下字/图标仍为白色（2026-12-17）

用户 20:46 截图（dev-924）：自定浅紫底色（明度适中、浓度 63%）、大胶囊音乐行与小面板通知行标题/图标全部仍是白色，问「字体自适应变色没有了吗」。实测截图中胶囊内部平均亮度约 0.79（很浅），应判浅底深字。

根因（三条叠加）：
1. `GlassStyle.sampledLightFor()` 只认 `GlassSnapshot.bitmap`（玻璃帧），宿主进程里它可能为空或过期；条带 `strip` 每 200ms 在更新却没用来采字色。采样返回 null 后退回 `ToneSignal.current()`，当前设置页状态栏图标是白色 → `barLight=false`，再退 `light(context)` 按暗底算，于是浅紫胶囊被定成白字。
2. 自定义底色下 `light(context)` 的 alpha 从 `densityAlpha` 改成实际 `scaledAlpha`（数值更低），「暗底兜底」更容易落到白字。
3. 宿主行窗是 overlay 窗，`getLocationOnScreen()` 坐标不可靠；`HostRowWindow.applyBackdrop()`、`HostBigRowFactory.bind()`、`GlassPillDrawable.maybeRefreshTone()` 之前都走 `applyTextContrast()` 的屏幕坐标采样。且自绘播放按钮/自绘文字仍各自用 `GlassStyle.light(config)`，不跟 TextView 的采样结果。

修复：
- `GlassSnapshot` 新增 `toneFrame()`：条带 3 秒新鲜时优先返回条带及其 `stripScale/stripOriginX/Y`，否则退回 `bitmap/scale/origin`；`sampledLightFor()` 改用它，宿主与 App 都能按当前背景合成 tint 判明暗。
- 宿主行字色统一按真实屏幕矩形调 `applyTextContrastFor()`：`HostRowWindow.applyBackdrop()` 用窗口宽度/`rowTop()`/行高算矩形；`GlassPillDrawable.maybeRefreshTone()` 用 `posProvider`/`screenPos()` 坐标；移除 `HostBigRowFactory.bind()` 里提前的错位调用。
- `GlassStyle` 新增 `forgetAllTone()`：清空 `toneCache`/`paintedLight` 并触发 `onToneChanged()`（同时刷新宿主大胶囊材质）；宿主 `applyHostConfig()` 在底色 RGB/自定义/初始/明度/浓度/样式变化时调用；设置页切换预设或应用自定义取色后也调用。
- `GlassStyle` 新增 `resolvedLightFor(view)`：沿父链读取本行最近一次采样判定的 `paintedLight`，没有才退回快照采样/ToneSignal/配置；`paintTextContrast()` 写入该记录并 `invalidate()` 非 TextView 子 View。`MediaIconButton.onDraw()` 与 `MediaIslandView.applyAutoTone()` 改用它，保证播放/上一首/下一首图标和自绘文字随标题一起变色。

预期：自定义浅紫（以及任意浅色自定义底）在浅色页面上大/小胶囊标题、副标题、计数、播放按钮全部切深色；深色背景下仍为白色。

改动文件：`GlassSnapshot.kt`、`GlassStyle.kt`、`GlassPillDrawable.kt`、`HostRowWindow.kt`、`HostBigRowFactory.kt`、`MediaIslandView.kt`、`MainActivity.kt`、`BuildTag.kt`（dev-925）。

### §19.77 dev-926：胶囊残留背景文字残影（QQ 页「抓拍留影」）

- 现象：QQ feed 上 6 枚浅紫通知胶囊，标题/图标字色正常（dev-925 生效），但顶部/边缘折射带把底下 QQ 文字按位移清晰透出，看着像胶囊上留了一层旧字残影；用户描述「胶囊上残影，不能获得抓拍」。
- 根因：
  1. `GlassPillDrawable` 对快照/条带不做新鲜度判断，抓帧停下或旧帧未换时仍拿旧 strip/bitmap 当玻璃素材；
  2. 宿主行 `fakeLive` 中间磨砂用 `hostBlur`，但四周 `edgeOnly` AGSL 折射仍采样清晰的 `strip`/快照，位移后把清晰背景文字搬进边缘带；
  3. `hostBlur` 无时间戳，旧模糊帧可长期复用；
  4. 无可用快照时 `fallbackColor` 直接传 `GlassStyle.solidTint`（自定义档 alpha 可能仅 ~40%），半透明纯色会透出真实背景文字。
- 修复：
  - `GlassSnapshot`：新增 `bitmapAt`（`adoptBitmapBytes`/`adoptShared`/`finish` 写入）、`hostBlurAt`（`publishHostBlur` 写入、禁用时清零）；新增 `bitmapFresh(2s)`、`hostBlurFresh(1.5s)`、锁内采样入口 `withHostBlurFrame`；`toneFrame()` 的 bitmap 分支也要求 2 秒内新鲜；`clearFrames()` 清 `bitmapAt`。
  - `GlassPillDrawable.draw`：strip 仅 `stripFresh()` 时采用、bitmap 仅 `bitmapFresh()` 时采用；`hostBlur` 仅 `hostBlurFresh()` 时作为磨砂帧；`fakeLive` 的 `edgeOnly` 折射改为在 `hostBlurLock` 内采样 `hostBlur` 模糊帧（不再采样清晰 `srcBit`），无模糊帧时用 `blurFrame` 兜底；若仍无图，`plateFallback` 把兜底底色 alpha 抬到 ≥0xF2，避免半透明纯色透出背景字。
- 验证：`:app:assembleRelease` 通过；待用户装 dev-926 验证 QQ 页边缘不再透出清晰文字。

### §19.78 dev-927：VPN 关闭后胶囊常驻 + 胶囊刷新残影飘移

- 现象：
  1. 用户关闭 V2VPN 后，V2VPN 胶囊仍常驻在胶囊行/轮播里；
  2. 录屏慢放可见同一行音乐/V2VPN 出现两份并排、旧音乐胶囊半透明残留在上方，用户描述「所有胶囊刷新会有残影胶囊一直飘来飘去」。
- 根因：
  1. `IslandNotificationListener.handleVpnState` 只按固定 key/纯速率正文识别在线，V2VPN 断开时通知被移除或文案不含断开词，未清掉已进收纳队列的旧条目，队列满 16 条后旧 VPN 行继续被轮播/注入显示；
  2. 宿主大胶囊旧实现退场窗口只存在局部回调里，`hide()` 直接清空 `exiting`；退场动画未结束时同 key 新状态到来会另建窗口/复用同一行 View，旧退场动画仍可能在行 View / 窗上写 alpha、translationX；
  3. App 自绘拆窗 `CapsuleRowWindow.cancelExit()`/`springBack()` 无视 `forcedHidden`，宿主接管（`mirrorMode`）期间 New message 触发 `reviveIfCollapsing()` 会把隐身拆窗 alpha 还原为 1；`fadeUpOut`/`fadeOut`/`fadeOutWithPanel`/`exitRight` 的逐帧 alpha 也不受 `forcedHidden` 约束；`HostBigCapsule.show` 只在 `firstShow` 收状态栏注入兜底胶囊，注入兜底晚冒头时会叠成第二颗。
- 修复：
  - VPN：`IslandInbox` 新增 `isVpnLikePkg`（vpn/proxy/clash/wireguard/v2ray/shadowsocks/nekobox/nekoray/surfboard/tun2socks 等包名）/`looksLikeVpnMessage`/`vpnLikePackages`/`removeVpnEntries`；监听器在连接时 `purgeVpnInboxOnConnect()`，移除 VPN 通知后 1.5s 用 `activeVpnConnected(pkg)` 确认确无同包在线通知再发 `ACTION_VPN_GONE`，发在线状态时同步清理队列；`IslandOverlayService` 增加 `EXTRA_VPN_KEEP_ROW`，断开/状态更新时 `cleanVpnInboxEntries()` 清收纳队列并刷新 badge/花/宿主面板/本地面板。
  - 宿主退场：`HostRowWindow` 新增 `exitToken` 失效旧退场回调、`cancelExit()`；`HostBigCapsule.show()` 优先复用仍在 `exiting` 的同 key 窗并 `cancelExit()`，`hide()` 汇总 `windows+exiting` 后保留在 `exiting` 中统一跟踪；每次 `show()` 都调用 `StatusBarIsland.hide()` 收掉状态栏注入兜底胶囊（花保留）。
  - 拆窗隐身：`CapsuleRowWindow.cancelExit/springBack/fadeUpOut/fadeOut/fadeOutWithPanel/exitRight/show/setForcedHidden` 所有写窗 alpha 的路径统一受 `forcedHidden` 约束，并在进入隐身时掐掉 back/up/move 动画；`MediaIslandView.mirrorTick()` 每拍强制拆分窗 `setForcedHidden(true)`，`reviveIfCollapsing()` 在 `mirrorMode` 下不把主窗 alpha 恢复为可见值。
- 验证：`:app:assembleRelease` 通过；待用户装 dev-927 验证 V2VPN 关闭后胶囊消失、慢放刷新不再出现双份/半透明残影。

### §19.79 dev-928：恢复胶囊边缘折射（新鲜帧前提下，不再用 hostBlur 做边缘源）

- 现象：dev-927 豆包页 6 枚大胶囊变为均匀浅紫实色板，只剩立体明暗，四周没有背景弯折折射；用户反馈「胶囊边缘折射没有了」。
- 根因：dev-926 为消除 QQ 页「抓拍留影」残影，把 `fakeLive`（宿主 overlay 行窗没有系统模糊，靠 hostBlur 铺中间磨砂）的边缘 `edgeOnly` 折射采样从清晰 `srcBit` 改成 `hostBlur`。hostBlur 是 1/4 缩略图再强模糊的帧，只剩大致纯色，位移采样在边缘也不产生可感知变化，边缘折射视觉上消失。
- 修复：
  - `GlassPillDrawable` 的 `fakeLive` 边缘折射改回采样清晰 `srcBit`（条带/快照），中间磨砂层仍用 `hostBlur`，中心区域依旧不放清晰背景文字；仅四周窄带做物理弯折。
  - `GlassSnapshot.stripFresh()` 有效期由 3 秒收紧到 1.5 秒（`toneFrame()` 的条带分支同步），停帧/旧帧不再被当作折射源，保留 dev-926 防旧帧残影的效果。
- 验证：`:app:assembleRelease` 通过；待用户装 dev-928 验证胶囊边缘折射恢复、且刷新/静止时不再出现旧字残影。

### §19.80 dev-929：条带快照采样 0.5× → 0.75×

- 背景：dev-928 恢复清晰新鲜帧边缘折射后，希望提高取样精度；评估整屏 1:1 会让像素量/内存/抓帧开销 ×4、宿主模糊约 ×8，性价比低。
- 改动：`WmFrameProbe.captureStrip` 前台应用窗抓帧 `scale 0.5f → 0.75f`；桌面兜底条带输出由 `sw/2 × sh/2` 改为 `sw×3/4 × sh×3/4`；`GlassSnapshot.stripScale`、`adoptStrip` 默认值、`CapsuleClockProvider`/`HostBigCapsule` 的 scale 缺省值同步为 `0.75f`。1080×2400 屏条带由 540×1200 变为 **810×1800**（单帧约 5.8MB，像素量 2.25×）；宿主 `hostBlur` 由 135×300 变为 202×450。
- 验证：`:app:assembleRelease` 通过；待用户装 dev-929 对照边缘折射细节与流畅度/发热。

### §19.80 dev-929：折射采样单调限幅（10dp 带宽/折射率 1.40 附近翻字）+ 拖拽重绘 + 条带 0.75×

- 现象：
  1. 弯折带宽约 10dp 时，折射率 1.40 上下边缘文字方向突然相反；
  2. 单颗大胶囊上下拖动时边缘折射消失/不跟随；
  3. 用户确认条带取样提到 0.75×。
- 根因：
  1. AGSL 采样映射为 `p + off`，`off = -n * thick*(1-1/ior) * bend(dist/band)`。`bend=1-smoothstep(t)` 最大斜率 `1.5/band`，当 `k*1.5/band > 1` 时源坐标对屏幕坐标的雅可比变负，局部画面被折叠镜像——所以跨过临界折射率后字方向翻转，不是符号突然写反；
  2. `HostRowWindow.dragTo()` / `place()` / `springBack()` 只更新 `params.y + wm.updateViewLayout()`，窗口 Surface 移动但不会触发 `GlassPillDrawable.draw`，AGSL 的 `uOffset` 和行位置仍是旧的（或停在上一帧），拖动时边缘不再随新背景折射。
- 修复：
  - `GlassGpu.AGSL`：`k = min(thick*(1-1/ior), band*0.55)`，把映射最大导数压到 `0.825 < 1`，全参数区间保持单调，不再翻字；折射强度到上限后饱和。
  - `HostRowWindow`：新增 `invalidateGlassForMove()`，在 `dragTo`、`place`、`springBack`、`snapToBase` 每次改 `params.y` 后重画行背景和行 View，刷新 `posProvider` 位置。
  - 条带采样由 0.5×（540×1200）提升到 **0.75×（810×1800）**：`WmFrameProbe.captureStrip` 应用窗 `scale=0.75f`、桌面兜底 `sw*3/4 x sh*3/4`，同步各默认 scale 为 0.75。
- 验证：`:app:assembleRelease` 通过；待用户装 dev-929 验证 10dp 带宽下折射率 1.40 两侧字方向一致、单颗大胶囊上下拖动折射随背景走、边缘细节提升。

### §19.81 dev-930：条带采样精度三档开关（50% / 75% / 100%），默认 50%

- 用户实测 dev-929 的固定 0.75× 条带收益不高、帧率下降明显，要求做 50% / 75% / 100% 三档开关。
- 设置：`GlassStyle.KEY_STRIP_SCALE_PCT = "glass_strip_scale_pct"`，默认 50，归一化到 50/75/100；设置页折射参数区底部新增「快照采样精度」三枚按钮（选中高亮，点击即存并 Toast 提示）。
- 链路：`WmFrameProbe.currentStripScale(ctx)` 每 1 秒通过 `CapsuleClockProvider` 的 `probe_state` / `role=glass_query` 读取当前百分比（返回 `strip_scale_pct`），应用窗抓帧 `scale` 与桌面兜底 `outW/outH` 均按该比例计算；`GlassSnapshot`/各 default 兜底保持 0.5f。
- 保留：dev-929 的 AGSL 折射单调限幅（`k ≤ 0.55×band`）与 `HostRowWindow` 拖拽/回弹逐帧重绘。
- 验证：`:app:assembleRelease` 通过；待用户装 dev-930 对比三档帧率与清晰度。

### §19.82 dev-931：UI 注入恢复「系统 setBlurRegions 磨砂中间 + AGSL 边缘弯折」

- 用户要求：UI 注入回到系统磨砂中间 + AGSL 边缘弯折；磨砂开关关闭时保持现有路径，先试效果。
- 根因：`HostRowWindow.syncRegions()` 其实一直按行调用 `SurfaceControl#setBlurRegions`，但 `blurBacked` 被写死为 `realBlur && OVERLAY_BLUR_WORKS`（后者恒 false，原本只是为避开 `FLAG_BLUR_BEHIND` 整屏糊），于是 `GlassPillDrawable` 总走 `fakeLive`，又把 `hostBlur` 快照磨砂盖在系统区域模糊上，系统磨砂完全被遮住。
- 修复：
  - `HostRowWindow` 新增 `systemBlurActive`，以 `RowBlurRegions.applyOn()` 回执是否 `已下发` 为准；成功后 `blurBacked=true` 并重建行背景，失败/清空/磨砂关回 false 回落原路径。`realBlurState()` 诊断输出「系统区域=开/关 行区域=结果」。
  - `HostBigCapsule` 复用行窗在 `bind` 后补 `applyBackdrop()`，保证 posProvider 不丢。
  - `GlassPillDrawable` live 且条带暂缺时不铺不透明兜底：中间继续透出系统模糊、薄 tint 着色、四周用 `GlassEdgeRim` 兜高光；条带到齐后 AGSL `edgeOnly` 边缘折射照常画在底色之上。
  - 磨砂开关关闭时 `GlassStyle.enabled=false` → 不下发区域模糊、`blurBacked=false`，继续走原有整面 AGSL 折射路径（与 dev-930 一致）。
- 验证：`:app:assembleRelease` 通过；待用户装 dev-931 验证：诊断 `磨砂层=系统`、`行区域=已下发`，中间实时糊、四周 AGSL 弯折；关磨砂回到旧路径。

### §19.83 dev-932：宿主行系统磨砂诊断补全 + attach 顺序修正

- dev-931 用户诊断（07:51:24）抓取时大胶囊已在 07:51:19 收到 `ack:hideCapsule` 收起，屏幕只剩花；全局 `磨砂层=快照` 被其他 host `win` 视图的末次绘制覆盖，无法判断行窗是否走到系统磨砂。
- 修正 `HostRowWindow.attach()`：先 `row = view` 再 `applyBackdrop()`，避免新窗背景沿用 `bind` 里没带 `posProvider` 的旧构造。
- 诊断增补：`GlassPillDrawable.lastPlateFrostedMode`（只看 `plate` 行窗）、`HostRowWindow.systemActiveCount`、`HostRowWindow.lastBlurDiag` 写真实 setBlurRegions 回执与「系统区域=开/关」；`注入花` 行输出 `板膜=系统/快照`、`系统区域=N`。
- 其余路径同 dev-931。

### §19.84 dev-933：行窗 dismiss 释放系统模糊计数

- dev-932 诊断确认宿主行窗已走系统磨砂：`板膜=系统`、`系统区域=1`、`板绘=80`；`磨砂层=快照` 是其他 `win` 视图的全局末次值，不代表行窗。
- 发现 `HostRowWindow.dismiss()` 未调用 `releaseSystemBlur()`，收起后 `systemActiveCount` 残留 1；摘窗前先 `RowBlurRegions.clearOn(root)` 并释放计数，避免诊断误报与复用窗累计。
- 磨砂开关关闭路径、系统模糊成功后的 live + AGSL edgeOnly 路径均不变。

### §19.85 dev-934：宿主行窗诊断分标签，避免 IslandView 的 plate 计数串台

- dev-933 诊断（08:34:34）里 `板膜=快照` 不能直接归到宿主行窗：宿主单窗/岛窗（IslandView）也走 `capsulePlate`，debugTag 同为 `plate`；且 `注模` 在摘窗时被覆盖成「行窗已摘」，看不到 `setBlurRegions` 失败原因。
- 改动：
  - `GlassStyle.capsulePlate` 增加 `debugTag` 参数；`HostRowWindow` 行窗改用 `bigrow`，`IslandView`/其它仍用 `plate`。
  - 新增 `GlassPillDrawable.lastBigRowFrostedMode`、`bigRowDrawCount`、`bigRowLastW/H`，诊断输出 `行膜=系统/快照 行板绘=n(WxH)`。
  - `HostRowWindow.lastRegionDiag` 常驻记录最近一次区域流转（已下发/失败原因/透明暂不糊/关闭），摘窗不覆盖；`注入花` 输出 `行区域=…` 与 `系统区域=生效窗数`。
- 下一版诊断可明确判断宿主大胶囊行窗当前走的是系统磨砂还是回退快照，以及 `applyOn` 失败的具体原因。

### §19.86 dev-935：经典玻璃/磨砂/快照三开关全关 → 关闭字体自适应、固定黑字

> 注：dev-936 已按用户纠正将固定字色由黑色改为纯白（因为三开关关闭时胶囊底色为纯黑），当前有效口径见 §19.87；以下保留 dev-935 历史记录。

用户确认口径（2026-12-18）：「当图二经典玻璃关时图一这二个开关都关闭时，字体自适应也关闭，字体设置黑色。」

- 生效条件（仅当三者同时成立）：`!GlassStyle.classicGlass(context) && !GlassStyle.enabled(context) && !GlassStyle.snapshotEnabled(context)`；新增 `GlassStyle.forceBlackText(context)` 统一判定（宿主进程收到配置前不做强制黑字，避免配置未到达时闪黑）。
- 强制黑字期间：
  - `GlassStyle.light()` 直接返回 `true`；`textColor()` / `subTextColor()` 返回纯黑 `Color.BLACK`（`#FF000000`）。
  - `applyTextContrast` / `applyTextContrastFor` 不再走排版等待和快照采样，直接用黑字重刷；`paintTextContrast` 标题、副标题及所有走 walkText 的 TextView 固定 `Color.BLACK`，`paintedLight` 记为 true 让自绘控件跟随深色。
  - `resolvedLightFor()` 直接返回 `true`（自绘图标/播放键转深色）；`sampledBackgroundLight()` / `sampledLightFor()` 直接返回 `null`，不再读快照、状态栏明暗、ToneSignal 或底色。
  - `MediaIslandView.ScrollingText.applyAutoTone()` 在强制黑字时直接设 `paint.color = Color.BLACK`，标题/副标题滚动字幕固定黑色。
- 恢复逻辑：`GlassStyle.light/textColor/subTextColor/applyTextContrast/resolvedLightFor/sampledLightFor` 走回原自适应路径；`applyHostConfig` 检测到经典玻璃/磨砂/快照组合变化时调用 `forgetAllTone()` 清掉旧字色滞后缓存并通知宿主大胶囊重算。
- 设置页立即生效：
  - 「经典玻璃（正式版算法）」「胶囊磨砂（中间磨砂层）」「背景快照（截屏取样）」三个开关回调统一补 `GlassStyle.forgetAllTone()`、`RowWindowCore.refreshAll()`、`BigCapsulePanelHost.peek()?.refreshMaterials()`，再 `IslandBridge.updateConfig(...)` 下发宿主，在屏大小胶囊文字与材质立即重刷。
  - 「背景快照」副标题改为「折射取样开关：开=用无障碍/Shizuku快照做折射；默认关=不截屏不抓帧。经典玻璃、磨砂、快照三者全关时字色固定黑色，否则自适应」。
- `BuildTag.DIAG_BUILD` 升至 `dev-935`；不改 dev-931~934 的系统磨砂/诊断路径。

### §19.87 dev-936：三开关全关改为关闭字体自适应、固定纯白字

用户纠正：「因为这三个开关关闭时胶囊颜色就是纯黑。」并确认「固定白色」。

- 原因：经典玻璃关 + 胶囊磨砂关 + 背景快照关时，胶囊底本身就是纯黑；dev-935 固定黑字会压成黑底黑字不可见。
- 规则修订（条件不变）：`GlassStyle.forceWhiteText(context)` 判定三开关同时成立（`!classicGlass && !enabled && !snapshotEnabled`，宿主收到配置前不强制）。
  - 强制白字期间关闭字体自适应：标题/副标题/自绘滚动字幕固定纯白 `#FFFFFFFF`，自绘图标/播放控件保持白色；`light()` 返回 `false`、`resolvedLightFor()` 返回 `false`、`paintedLight` 记 `false`。
  - `applyTextContrast` / `applyTextContrastFor` 直接按白字重刷，`ScrollingText.applyAutoTone()` 直接设 `paint.color = Color.WHITE`；`sampledBackgroundLight()` / `sampledLightFor()` 仍短路返回 `null`，不采样快照/状态栏/ToneSignal/底色。
  - 任一开关打开或经典玻璃打开后恢复原字色自适应；`applyHostConfig` 组合变化仍 `forgetAllTone()` 清滞后缓存并通知宿主刷新。
- 设置页「背景快照」副标题同步改为「…经典玻璃、磨砂、快照三者全关时字色固定白色，否则自适应」；三个开关回调继续立即 `forgetAllTone()` + `RowWindowCore.refreshAll()` + `BigCapsulePanelHost.peek()?.refreshMaterials()` + `IslandBridge.updateConfig(...)`。
- 胶囊底色纯黑保持不变；`BuildTag.DIAG_BUILD` 升至 `dev-936`。

### §19.88 dev-937：修复快照关闭时 system_server 仍持续抓条带

用户诊断（09:08:14，dev-934）显示 `snapOn=false`（背景快照关）但 `快照=就绪（6s 前）`、`条带=540x1200(6336ms 前 rx=9850)`、`系统框架 成=9850 败=0 26fps`、`直连 发=9770 完=9770`——快照关着时条带仍在被 26fps 抓取并转发，违反 §19.18「关=不截屏不抓帧」。

- 根因：`WmFrameProbe.captureDemand()` 的 system_server 条带循环只检查息屏和胶囊宿主窗，没有读取背景快照开关；`GlassSnapshot.adoptStrip()` 也无条件接收并发布条带；宿主进程里旧的 `sharp/strip/hostBlur` 在快照关闭后也不会清。
- 修复：
  - `CapsuleClockProvider` 的 `glass_query` 增加返回 `snapshot_enabled`（App 进程 `GlassStyle.snapshotEnabled(ctx)`）。
  - `WmFrameProbe` 以 1 秒缓存读取该值（`stripSnapshotOn`，旧版 App 无此 key 时保持 true），`captureDemand()` 在快照关时置 `stripState="快照关"` 并返回 false，条带循环停止 `captureLayers`。
  - `GlassSnapshot.adoptStrip()` 入口和读 pipe 完成后各判一次 `snapshotEnabled`，关闭时关闭 fd 丢弃在途帧，不更新 `strip/sharp`、不转发宿主；`clearFrames()` 一并清 `hostBlur`。
  - `GlassStyle.applyHostConfig()` 收到 `snapshotOn=false` 时清宿主侧 `GlassSnapshot` 缓存，避免诊断继续显示 `快照=就绪/snap=true`。
- 诊断（dev-934）其它项说明：
  - 「—— 崩溃文件 ——」是 12-16 10:19:54 的历史 `ForegroundServiceDidNotStartInTimeException`，原因 `onTaskRemoved` 的 `startForegroundService` 空 action 未及时 `startForeground`；当前代码 `onStartCommand` 开头已按 dev-850 补 `startForegroundSafely()`，非本次运行崩溃。
  - `注入花 行窗已摘 / 系统区域=0 / 行区域=透明暂不糊 a=0.00` 对应 09:08:12 胶囊收起淡出，属正常状态；`行膜=系统 行板绘=9202` 说明收起前宿主大胶囊行窗确实走了系统磨砂。
  - 诊断时 `磨砂=开`、`lens=true`，并不处于「经典玻璃/磨砂/快照三关」状态；验证固定白字需三开关全关并安装 dev-937 后抓新诊断。
- `BuildTag.DIAG_BUILD` 升至 `dev-937`。

### §19.89 dev-938：小胶囊中间横滑删行后最底行误左入

用户反馈：「一排小胶囊中间左右划走一个后，下方小胶囊应该全部上移补位，但现在是其他都上移补位，但最下面一个是左入补位。」

- 根因：`InboxPanelView.swipeOutPill.finish()`（以及单行碎纸 `finishRowShred()`）先从 `col` 移除被划行的 View，再触发 `reflowRows()` 和 `onDeleted()`；随后 `showApps/showContacts` 原地更新调用 `updateAppRowsInPlace/updateContactRowsInPlace`，其中 `oldRows` 已经是少一行后的子 View 列表，但 `appRowKeys/contactRowKeys` 仍带着被删行的 key。用旧 key 的 index 去索引新的 `oldRows`：
  - 被删行之后的所有行整体错位一格；
  - 最底行拿不到可复用的旧 View，被当成新增行创建；
  - `afterInPlaceChange(addedRow)` 对最底行调用 `animateBottomRowIn()`，于是底部出现「左入补位」。
- 修复：在 `swipeOutPill` 与 `finishRowShred` 摘掉行 View 时先取 `indexOfChild`，移除后调用新增的 `dropRowKeyAt(index)`，按当前层（应用层 `appRowKeys` / 联系人层 `contactRowKeys`）同步移除对应 key，保证 key 列表与 `col` 子 View 始终一一对应。
- 结果：横滑删除中间行后，所有保留行都走原有 `reflowRows` 的 190ms 上移补位；只有真正新增的行才走左侧 16dp 左入。`BuildTag.DIAG_BUILD` 升至 `dev-938`。

### §19.90 dev-939：大小胶囊材质样式统一 + 小胶囊同配置下提亮 8%

用户要求：「统一大小胶囊的样式，并且小胶囊颜色比大胶囊统一配置下更亮一点。」

- 统一材质入口：`GlassStyle.capsulePlate / windowPill / applyPillBackground` 增加 `small: Boolean = false`，大胶囊（宿主行窗、App 大胶囊行、大胶囊拆窗/窗口）保持 `small=false`，小胶囊（小面板 `InboxPanelView` 应用层/联系人层/撤回胶囊/消息头、`AppRowPanel` 行窗与行、`StatusBarIsland` 状态栏注入胶囊）统一传 `small=true`。所有入口共用同一判定：经典玻璃开或 `!glassPath`（磨砂/透镜都关）→ `StylePlateDrawable`；其余 → `GlassPillDrawable`，样式档、圆角、磨砂中间层、AGSL 边缘折射、柱面高光、颗粒、快照/无快照兜底、描边全部一致。
- 去掉小胶囊独立偏差：`InboxPanelView.applyPillBackground` 改为直接调 `GlassStyle.applyPillBackground(... small=true)`；删除手写 `pillBackground` GradientDrawable 与 `APP_STROKE/CONTACT_STROKE` 两套蓝/红描边，统一用 `GlassStyle.strokeColor()`；左侧应用层/联系人层细竖条保留作层级标识。`panelLiveTint` 不再乘 0.72，改为 `liveTint(context, small=true)`，小胶囊与大胶囊透明度/浓度同源。
- 小胶囊提亮：`GlassStyle.SMALL_BRIGHTEN_FACTOR = 1.08f`，`effectiveTintRgb / snapshotTint / liveTint / solidTint / plateTint` 支持 `small` 参数；同一色相、饱和度、alpha 下仅把底色 RGB 的 HSV V 乘 1.08（封顶 1.0），live / 快照 / 纯色兜底 / C 奶油底板全部用同一份小胶囊提亮色。
- 无快照兜底统一：`capsulePlate` 的 `fallbackColor` 从 `Color.TRANSPARENT` 改为 `solidTint(ctx, small)`，不再出现大胶囊无快照时抬成 95% 纯黑、小胶囊显示用户底色的分裂现象。
- 状态栏注入胶囊：`StatusBarIsland` 的 `pill.background` 由 `GradientDrawable(solidTint)` 改为 `GlassStyle.windowPill(..., useStrip=true, small=true)`，并在 `setConfig` 时重挂材质与字色。
- 字色自适应：`GlassStyle.markSmallCapsule / isSmallCapsule` 记录小胶囊 View；`light / textColor / subTextColor / sampledLightFor / applyTextContrast* / resolvedLightFor` 按小胶囊提亮后的实际底色判定，避免边界浅底误判。
- 诊断：`describe` 与 `hostGlassDiag` 追加 `小胶囊提亮=+8%`。`BuildTag.DIAG_BUILD` 升至 `dev-939`。

### 19.91 dev-940：音乐胶囊无字修复 + 小胶囊内容排版向大胶囊看齐

用户反馈两条：
1. 截图里大胶囊音乐行只有左侧 32dp 占位圆和底部进度线，标题/副标题/控制按钮全无。
2. dev-939 只统一了材质与提亮，小面板行仍是左侧蓝/粉竖条、22dp 无底小图标、8/6 文字列内边距、`#99FFFFFF` 副标题与 12.5sp 尾部计数，和上方大胶囊消息行明显不是一套。

**音乐胶囊无字根因**：番茄畅听等自定义通知的 `notification.extras == null`，`MediaIslandView.render()` 在开头 `val extras = notification.extras ?: return` 直接返回，窗口已经 `ensureWindow()` 建好并把 `musicBlock` 设为 `VISIBLE`，但标题/歌手从未写入 `ScrollingText`、按钮行也没创建，只剩占位圆和 SeekBar。此前 dev-922 只在宿主镜像侧加了「标题兜底成音乐」，没有覆盖 App 自绘 `MediaIslandView` 这条路。

修复：
- `MediaIslandView.render()` 不再因 `extras == null` 提前返回；extras 可空读取标题/文本/大图，`extractLyric()` 自带空 extras 保护。
- 先把 `bindController(notification, pkg)` 绑好，再从 `MediaController.metadata` 读取 `METADATA_KEY_TITLE / ARTIST / ALBUM` 补标题与副标题，最后走 `ensureRowHasContent(pkg, ...)` 与 `buttonsFrom(notification)` / `updateButtonsState()`。
- `show()` 在 `render()` 后若 `titleScroll` 仍空或 `buttonRow` 仍为 0 个键，再调 `fillMusicContentIfPossible()`，保证至少显示应用名/包名和上一首/播放暂停/下一首三键。
- 宿主镜像 `mirrorModel()` 的既有标题兜底保留；App/宿主两条音乐行都不允许出现只有占位图的空胶囊。

**小胶囊内容排版对齐 `RowContent.Preset.CAPSULE`**（大胶囊消息行口径）：
- `InboxPanelView`：删除 `APP_STRIP / CONTACT_STRIP` 常量与 `strip()`，应用行/联系人行/撤回胶囊不再添加左侧蓝/粉竖条；`pill()` 内边距从 `10/0/14/0` 改为与 `RowContent` 一致的 `10/7/6/7`。
- 字号/字距：标题统一 16sp 加粗（联系人标题也从非粗体改粗体），副标题 12.5sp `#B3FFFFFF` 且顶部 2dp 内边距（原 `#99FFFFFF` 无顶部间距），尾部计数 12sp `#C3D0DF`、左右 4/3dp（原 12.5sp `#99FFFFFF` 4/4dp）；文字列去掉 8/6dp 左右内边距，交由行内边距承担。
- 图标/头像：应用图标从 22dp 无底改为 32dp 圆底 `#1FFFFFFF` + 10dp 右间距 + 圆形 outline；联系人头像从 26dp/8dp 改为 32dp/10dp 同样圆底；首字兜底 14sp 加粗。
- `showConversations()` / `twoLineTexts()` / `showMessages()` 头部与撤回胶囊同步采用上述 16sp/12.5sp/12sp 与 10/7/6/7 口径；`replyChip` 改成中性半透明 `#1FFFFFFF` 与 `#C3D0DF` 12sp，尺寸缩小到 9/4dp。
- `AppRowPanel.appRow()/contactRow()`（旧 API 承载）也改用 `RowContent.Preset.CAPSULE`：去掉 `strip()` 与 `setAppIcon()` 22dp，应用图标改走 `row.capsuleIcon()` 32dp 圆底，联系人头像 32dp/10dp；删除 APP/CONTACT_STRIP 常量与 strip 方法。
- 材质与 +8% 提亮沿用 dev-939，不变；`BuildTag.DIAG_BUILD` 升至 `dev-940`。

### 19.92 dev-941：恢复小胶囊左侧蓝/粉竖条

用户确认 dev-940 的 32dp 圆底图标/头像与字号对齐保留，但要求「左侧蓝/粉竖条加回来」。

- `InboxPanelView`：恢复 `APP_STRIP = #FF5AC8FA`、`CONTACT_STRIP = #FFFF7A8C` 与 `strip()`（3×36dp、2dp 圆角、marginEnd 9dp、垂直居中）；`pill()` 与应用行/联系人行 `removeAllViews()` 后均重新插入对应色条，位于图标/头像之前；撤回胶囊与 `showConversations` 经 `pill(kind)` 自动恢复。行内边距仍为 10/7/6/7，图标/头像仍 32dp 圆底、标题 16sp 粗体等 dev-940 口径不变。
- `AppRowPanel`：恢复 APP/CONTACT 两色常量与 `strip()`；`appRow()` 在 `RowContent.Preset.CAPSULE` 最左 addLeading 蓝色条，`contactRow()` 先粉色条再头像，色条 3×36dp、marginEnd 9dp、垂直居中。
- `BuildTag.DIAG_BUILD` 升至 `dev-941`。

### 19.93 dev-942：小胶囊应用图标/联系人头像统一 26dp

用户口径：小胶囊里的应用图标和联系人头像统一用 26dp（大胶囊消息行 32dp 不变）。

- `InboxPanelView.iconView()`（应用图标）、`avatarView()`（缓存头像与首字圆底）从 32dp/右 10dp 改为 26dp/右 8dp，仍保留圆底 `#1FFFFFFF` 与圆形 outline；首字字号 14sp→12.5sp，圆底半径 13dp。
- `RowContent.capsuleIcon(sizeDp: Int = 32)` 加尺寸参数，默认 32dp/右 10dp 保持大胶囊消息行与音乐行不变；`AppRowPanel.appRow()` 小胶囊传 `capsuleIcon(26)`。
- `AppRowPanel.avatarView()` 同步 32→26dp、右 10→8dp、首字 14→12.5sp。
- 左侧蓝/粉竖条（3×36dp、marginEnd 9dp）与 dev-940 其余排版（16sp 粗标题 / 12.5sp 副标题 / 12sp 计数 / 10-7-6-7 内边距）保持不变。
- `BuildTag.DIAG_BUILD` 升至 `dev-942`。

### 19.94 dev-943：修复 system_server 侧 Context 无数据目录导致软重启

现象：12-18 11:00:28 系统软重启（约 1 分钟后 11:01 恢复）；dropbox `system_server_crash` / `EMS_SYSTEM_SERVER_JE` 指向本模块。

- 崩溃栈：`GlassStyle.snapshotEnabled` → `ContextImpl.getSharedPreferences` 抛 `java.lang.RuntimeException: No data directory found for package android`，发生在 `HostBigCapsule.ensureSink` 的 `MSG_STRIP` 分支 → `GlassSnapshot.adoptStrip`，主线程 Handler 未捕获，system_server 被杀。不是 Zygote 崩溃；栈底 `ZygoteInit.main` 只是进程启动路径。
- `GlassStyle` 新增 `prefs(context)`：包名为 `android`（system_server 注入侧 Context）或任何 `getSharedPreferences` 异常时返回 null；全部配置读取（snapshotEnabled / enabled / style / radius / GPU / 亮度 / 浓度等）改为安全降级默认值，不再把异常抛进系统进程。
- `HostBigCapsule.ensureSink` 的 `MSG_STRIP` 分支给 `GlassSnapshot.adoptStrip` 包 `runCatching`，失败时关闭 fd，防其他异常逃出主线程 Handler。
- `BuildTag.DIAG_BUILD` 升至 `dev-943`。

### 19.95 dev-944：小胶囊接通系统级磨砂 + 大胶囊左入前先让小面板让位

1. **小面板系统模糊**：宿主 `HostInboxPanel` 用 `RowBlurRegions.applyOn` 给每行下发 SurfaceControl 磨砂区域，但行背景一直按 `panelRealBlur=false` 走快照/纯色，把系统模糊盖住（录屏里小胶囊就是一块实色青板）。`InboxPanelView` 新增 `systemRegionBlur` 状态：`syncRowRegions` / `HostInboxPanel.pushRowRegions` 收到“已下发”回执后置真并重刷行底，`applyPillBackground` 改 `blurBacked = panelRealBlur || systemRegionBlur`，让中心走系统实时模糊薄着色；下发失败/收起/撤回态自动退回快照玻璃。
2. **大胶囊左入前让小面板先让位**：`HostBigCapsule.show` 在行窗按新底边落位后，先调用 `HostInboxPanel.followHostCapsule()` 启动小面板下移，并把 `CapsuleSwipe.yieldClearMs(大胶囊高度)` 计入新行 `w.enter` 的延迟；让位动画走完/让出纵向带后大胶囊才左入。`HostInboxPanel.followHostCapsule` 改为返回是否发生下移，并按 `lastFollowY/W` 去重，避免 `ackFirstFrame` 的 publish 在中途把让位动画取消重跑。
3. `BuildTag.DIAG_BUILD` 升至 `dev-944`。

### 19.96 dev-945：修「新消息大胶囊不自动收起」与「点花音乐岛刚出就被收掉」

1. **暂停自愈看门狗**：`CapsuleCountdown` 原来只在 `restartAt()` / `fire()` 里顺手检查 `paused` 是否超过 12 秒；一旦某条触摸链路漏了 UP，暂停态挂住后没有任何回调再去检查，整组永远不自动收起。现在本进程/远端 `touchDown` 及 `restartAt` 暂停分支都会挂 12 秒看门狗：到点主动清 `paused`、重置本轮 episode 与绝对硬顶锚点后重新排整组计时；`touchUp` / `remoteTouchUp` / `remoteCollapse` / `fire` / `cancelAll` 负责撤看门狗。
2. **`showPanelFresh` 补清 `groupBornAt`**：点花打开宿主小面板会走 `showPanelFresh`，原实现只清 `groupStartAt` 没清 `groupBornAt`；整组诞生超过 20 秒后，`hardCapMs()` 的绝对上限已是过去时间，`restart()` 会把 deadline 夹到 `now` 立刻 `fire()`，表现就是音乐岛刚入场（或还没进场）就被整组收起、用户点不出来。现在同步清 `groupBornAt` / `lastFireAt` / `lastFireAtHardCap` / `pausedAt` 并撤看门狗。
3. **宿主行窗摘除时释放暂停**：`HostBigGesture.onPanelDismissed(panel)` 在 `HostRowWindow.dismiss()` 摘窗前补发一次「松手」并清全局 `touching` 与 `touchingPanel`，避免手指按下后窗口先被收起/重建、系统不补 `ACTION_UP/CANCEL` 导致整组计时永久暂停；`HostRowWindow.resumeIfStaleTouch()` 改为只认本行窗是否还按着，不再被别的窗或遗留的全局 `touching` 卡死。
4. **计时注册提前 + 渲染保护**：`MediaIslandView.show()` / `showFromSession()` 先 `scheduleAutoCollapse()` 再渲染，`render()` / `renderFromSession()` 包 `runCatching` 并记 `RENDER` 事件；`showMessage()` 在置 `messageShowing=true` 后立刻 `CapsuleCountdown.showMessage(...)`，后面布局/渲染异常也不会留下「有窗没计时」的半截状态。`restoreMediaIfPlaying` 给 `showBest` 包 `runCatching` 并记录取会话/展开异常。
5. **诊断补充**：精简诊断「可回复」行尾追加 `计时=<CapsuleCountdown.diagText()>`（运行中/已暂停、到点还剩、硬顶还剩），下次贴精简诊断即可直接看到计时状态。
6. `BuildTag.DIAG_BUILD` 升至 `dev-945`。

### 19.97 dev-946：宿主大胶囊「全屏宽左入 / 右出，到位后收窄窗口」

1. **全屏动画、到位收窄**：`HostRowWindow` 入场（`enter`）与右出（`exitRight`）期间把行窗 `params.width` 临时铺满屏幕宽（`screenWidthPx()`），行从真正的屏幕左边缘外滑入、向屏幕右边缘外滑出：`enter` 起点按 `-(居中左距 + 行宽 + 16dp)` 计算，`exitRight` 终点按 `屏宽 + 16dp - 居中左距` 计算；入场动画完成后调用 `narrowWindowToCapsule()` 把窗口收窄回胶囊宽。窗口横向 Gravity 始终居中，收窄/展开时胶囊位置不跳。收窄后左右两侧不属于本窗，触摸可直接落到下层界面。
2. **玻璃/模糊按胶囊矩形而不是窗口宽**：`HostRowWindow.applyBackdrop` 的 `posProvider` 与字色采样改为「胶囊宽居中 + 行 translationX/Y」的真实屏幕矩形，不再用 `params.width`（全屏动画期会把采样宽度算成整屏）；`syncRegions` 签名加入 `params.width` 与 `root.width`，收窄后下一帧补一次 `syncRegions(force=true)`，避免磨砂区域停在旧窗口坐标。
3. **边界路径收口**：`exitFade` / `startRiseExit` 开始前若处于全屏态先收窄；`cancelExit` 先取消动画并复位行位移，再收窄全屏窗并重下发区域（避免右出中途复用后整条横带继续吃触摸）；`setCapsuleWidth` 在全屏过渡期间只更新列宽，不把窗口提前收窄。
4. 诊断 `HostRowWindow.geo()` 追加 `全屏过渡=是/否`。
5. `BuildTag.DIAG_BUILD` 升至 `dev-946`。

### 19.98 dev-947：点花音乐岛空窗修复（模型就绪才隐身 + 空模型短重试）

15:18:34 时间链：点花后音乐岛走 `showBest -> showFromSession`，`ensureWindow` 建窗中途调用 `mirrorTick()` 时模型尚未就绪（行/让位锁/字段未齐），旧逻辑仍把 App 窗 `setMirrorHidden(true)`，随后 `HostBigMirror.flush()` 因 `provider()` 返回 null 且 `stillOpen=true` 静默丢弃且不再补拍；结果 App 窗隐身、宿主没收到任何快照，音乐岛 5 秒到点前完全看不见（39.2 新微信才以消息行首帧 rev=80 出现）。

1. **模型就绪才隐身**：`MediaIslandView.mirrorTick()` 的 `hostLive && !mirrorMode` 分支先求 `mirrorModel()`；为空时保持 App 可见并限频记 `BIGINJ 暂不隐身｜模型未就绪 行/锁`，不调用 `setMirrorHidden(true)`。有模型时仍按原口径同帧隐身并 `HostBigMirror.poke()`，不等回执、不切换写手。
2. **建窗中途不再提前推快照**：`ensureWindow()` 去掉 `params=p` 后的提前 `mirrorTick()`（那时 `titleScroll/subScroll/buttonRow/artView` 还没赋值，首帧会送出空标题/无封面模型）；统一由 `show()/showFromSession()` 渲染完成后的 `mirrorTick()` 发首帧。
3. **让位锁释放后补推**：`startEnterAnimation` 入场果冻结束时清 `holdPanelYield` 后立即 `mirrorTick()`；`startDeferredEnter()` 已有的收尾 `mirrorTick()` 保留。
4. **空模型短重试**：`HostBigMirror` 增加 `scheduleModelRetry()`——`flush()` 遇到 `model == null && stillOpen` 时每 48ms 重试一拍，最多 30 次（约 1.44s）；`flushModel()` 成功、`hideNow()`、`postHide()`、`poke(!active)` 均取消并清零计数，避免停止更新后宿主永远空窗。
5. **新一局清退出标记**：`ensureWindow()` 从零建窗时显式 `exiting=false`，避免残留 `exiting` 让 `mirrorModel()/hasWindow()` 误判正在退场。
6. **到达计时补全**：`showFromSession()` 开头补 `HostBigMirror.arrive()`，并去掉 `show()` 开头重复的一次 `arrive()`（后续诊断 `App侧=300052ms` 这类虚高不再出现）。
7. `BuildTag.DIAG_BUILD` 升至 `dev-947`。

### 19.99 dev-948：system_server 隔离宿主 UI（修「两个音乐胶囊」+ system_server 软重启）

12-18 15:39:16、15:43:08 两次 `system_server` 崩溃栈均为 `No data directory found for package android`：`IslandPrefs.load -> HostRowWindow.pauseGroupByTouch -> HostBigGesture.dispatch`。根因是 `DynamicIslandHook.hookSystemReady()` 在 system_server（packageName=`android`）也注册了全量宿主广播接收器：`ACTION_HOST_BIG_SNAPSHOT` 广播兜底到达 system_server 后，system_server 又建了一套宿主大胶囊行窗（SystemUI 里还有一套 → 屏上出现两个音乐胶囊），触摸 system_server 那份时用 `android` Context 读 SharedPreferences 直接把 system_server 带走。dev-943 只补了 `GlassStyle.prefs` 与 `HostBigCapsule.ensureSink` 的 `GlassSnapshot` 分支，没有挡住 system_server 建窗本身。

1. **system_server 接收器只保留系统级通话路由**：`ensureReceiverRegistered(context)` 在 `context.packageName == "android"` 时，广播过滤器只注册 `ACTION_CALL_SPEAKER`；其余宿主 UI/配置/花/大胶囊快照/命令动作全部只在 SystemUI 主进程注册。`onReceive` 再加一道守卫：来自 `android` 上下文的非 `ACTION_CALL_SPEAKER` 广播直接返回。
2. **宿主建窗入口拒绝 `android` 上下文**：`IslandSystemUiHost.applyHostBigSnapshot` / `showHostBig`、`HostBigCapsule.show` / `ensureSink` 遇到 `ctx.packageName == "android"` 立即返回（不建行窗、不注册直连 sink、不抢投屏帧），保证宿主大胶囊只由 SystemUI 画一份。
3. **`IslandPrefs.load` 安全兜底**：`packageName == "android"` 或读 SharedPreferences 抛异常时返回默认 `Snapshot(DEFAULT_Y_DP, DEFAULT_X_DP, DEFAULT_WIDTH_PERCENT)`，任何残留调用点都不会再让 system_server 崩溃（`HostRowWindow.pauseGroupByTouch/resumeGroupByTouch` 的 `messageDwellMs` 退回默认 5s）。
4. 说明：之前 11:00:28 / 11:23:22 同根源的 `GlassSnapshot.adoptStrip -> HostBigCapsule.ensureSink` 崩溃也随「system_server 不再建 sink」一并消失。
5. `BuildTag.DIAG_BUILD` 升至 `dev-948`。

### 19.100 dev-949：直连 sink 按宿主进程去重（修三倍推送/三倍 ACK）

dev-948 真机诊断出现 `直连[sink=3 alive=true 发=432 完=144]`，同时同一时刻 3 条 `BIGINJ ACK`、开花直连重复 3 次、条带转发 `发=432/完=144`。原因：广播兜底到达宿主后 `HostBigCapsule.invalidateSink()` 只清空宿主本地 `sink`，`showHostBig -> ensureSink` 又新建一个 `Messenger` 注册给 App；App 侧 `HostBigDirect` 按 binder 身份累积保留旧 Messenger，同一宿主进程的旧 sink 一直不释放。结果同一帧快照/条带/开花被发往同一宿主进程的 3 个旧 Handler，造成 3 倍绘制触发、3 倍 ACK、3 倍条带解码开销（大胶囊窗口本身按 key 去重，不会画出三个）。

1. `CapsuleClockProvider.METHOD_REGISTER_SINK` 取 `Binder.getCallingPid()`，以 `uid:pid` 作为宿主注册身份传给 `HostBigDirect.install(sink, owner)`。
2. `HostBigDirect.install` 增加 `owners` 与 `sinks/deaths` 同下标维护；同一 `uid:pid` 重新注册时先 `unlinkToDeath` 并替换旧 sink，只保留最新一条。不同宿主进程（pid 不同）仍各自保留，符合「每个注入进程一个接收端」的原设计。
3. 死亡回调按 binder 精确删除对应 `sinks/deaths/owners` 三项（修旧代码 `deaths.removeAt(0)` 下标错位）；`install/uninstall` 用同一把锁串行化。
4. 诊断 `画布注册=` 追加 `pid=`；`直连[sink=...]` 应回到 1（仅 SystemUI 承载时）。
5. `BuildTag.DIAG_BUILD` 升至 `dev-949`。

### 19.101 dev-950：通知大图兼容 `Icon`（修番茄畅听会话刷新崩溃）

12-18 16:18:16 App 进程（`io.github.wangyuan15.bubblecapsule`）崩溃：`java.lang.ClassCastException: android.graphics.drawable.Icon cannot be cast to android.graphics.Bitmap`，栈为 `IslandNotificationListener.handleActiveSessions -> MediaIslandView.refreshFromSession -> MediaIslandView.renderFromSession`。反汇编定位在 `renderFromSession` 偏移 `0x83`：`Bundle.getParcelable(Notification.EXTRA_LARGE_ICON) as? Bitmap` 的 Kotlin 泛型调用在取值处生成 `check-cast Bitmap`，而番茄畅听把 `EXTRA_LARGE_ICON` 放成了 `android.graphics.drawable.Icon`，在 `as?` 判定前就抛异常。

1. `MediaIslandView` 增加 `bitmapFromExtras(extras, key)`：先用无类型的 `extras.get(key)` 取原始 Parcelable，再按 `is Bitmap` / `is Icon` 安全分支；`Icon` 通过 `icon.loadDrawable(context)` 栅格化为 ARGB_8888 Bitmap（最大边 512px）。`EXTRA_PICTURE` 同样走这条。
2. 替换全部通知大图读取点：`showBest` 的 `hasInfo`、`render(notification)` 的 `notifArt`、`renderFromSession` 的 `notifArt`（不再出现 `getParcelable<Bitmap>` 强转）。
3. `refreshFromSession` 整体包 `runCatching` 并记 `会话刷新异常` 诊断；`showFromSession` 的花态分支与 `mediaTap` 点花补渲染分支也包 `runCatching`（分别记 `会话渲染异常（花态/点花）`），媒体会话回调里的脏数据不再能带走 App 进程。
4. dev-949 同步验证：`直连[sink=1 alive=true busy=false 发=568 败=0 完=568]` 恢复单 sink，宿主大胶囊 `shown=true rows=1 path=host_big frame=@(100,211) 880x159 底=370`，逐行区域 1 区、系统区域开、GPU 就绪、tint `#7ADBD2@0.42`。
5. `BuildTag.DIAG_BUILD` 升至 `dev-950`。

### 19.102 dev-951：修音乐岛到位后横向回跳（列钉屏幕中心 + 入场续播）

反馈：音乐岛弹出到位后会回跳一段再到位。定位到两处在入场交接/收窄时序上会造成「到位后又动一次」的问题：

1. **全屏左入→到位收窄时的列居中漂移**：dev-946 让行窗入场期间铺满屏宽、动画结束再收窄回胶囊宽，`column` 依赖 `Gravity.CENTER_HORIZONTAL` 按父布局 root 宽度居中。Flyme 上窗口左沿与 root 实测宽度重排跨帧时，列会按旧根宽居中，在屏上短暂横向偏一截再回中（即「回跳一段再到位」）。改为列固定 `TOP|LEFT`，在 `root.onLayout` 与 `onPreDraw` 调 `anchorColumnToScreen()`：按 `root.getLocationOnScreen()[0]` 反算 `column.translationX = (屏宽-列宽)/2 - root屏左沿`，把列屏幕左沿钉死在屏幕中心；全屏展开/收窄期间无论窗口先移还是根宽先变，胶囊在屏上的横向位置不变。`applyBackdrop` / `RowBlurRegions` 原本就按屏幕中心 + 行位移算，口径一致。
2. **宿主晚到时的入场重播**：`HostBigCapsule.show` 首帧用 `yieldLead + i*STAGGER - elapsed` 传延迟给 `HostRowWindow.enter`，原实现把负延迟 `coerceAtLeast(0)` 抹成 0，宿主收到快照时若 App 入场已跑了 `elapsed`，宿主会从屏外重新跑完整 `ENTER_MS`（若已到位就是再来一遍）。`CapsuleAnimator.rowInX` 增加 `startFraction`，从该进度起播、时长按剩余比例缩短；`enter` 对负延迟换算 `startFraction = -delay / ENTER_MS`，`delayMs <= -ENTER_MS`（已到期）直接摆到落点（`translationX=0, alpha=1`）不再重飞，并记 `入场已过期直接落位` / `入场续播` 诊断。
3. 收窄后 `root.post` 补一次 `anchorColumnToScreen()` 并记 `ENTRY 收窄` 诊断：窗宽/根宽/屏左/列平移/列宽/行平移，用于真机核对收窄帧几何。
4. `BuildTag.DIAG_BUILD` 升至 `dev-951`。

### 19.103 dev-952：宿主入场/收窄几何随 settle ACK 回传（诊断透传，不改行为）

dev-951 的 `HostRowWindow` 收窄诊断写在宿主 SystemUI 进程自己的时间线里，App 诊断页读不到，导致 `ENTRY 收窄` / `入场续播` 在 App 诊断链路中看不到。本版只做诊断透传：

1. `HostRowWindow` 记录 `enterDiag`（正常 / 延迟 / 续播进度 / 已过期直接落位）与 `narrowDiag`（收窄后窗宽、根宽、屏左、列平移、列宽、行平移；直接落位另记）。
2. `HostBigCapsule.settle` 组 ACK 的 `blur` 字符串末尾追加 `｜入场=… 收窄=…`；App 的 `IslandOverlayService` 收到 ACK 后会原样写入 `BIGINJ ACK rev=… blur=…` 诊断行，下一份 App 诊断即可核对收窄帧几何。
3. 行为与 dev-951 相同，`BuildTag.DIAG_BUILD` 升至 `dev-952`。

### 19.104 dev-953：宿主几何放到 ACK 文本最前 + settle 等完入场延迟

dev-952 的宿主几何追加在 ACK 的 `blur` 末尾，而自动抓的系统日志每行会截到约 100 字，`ACK ... blur=` 前缀就把新字段裁掉了；另外 `HostBigCapsule.show` 的 settle 定时没有算入场延迟（实测 `入场推迟=108ms`），会在收窄之前就发 settle ACK，带出的收窄几何还是 `入场中`。本版只调整诊断透传与结算时刻：

1. `HostBigCapsule.settle` 的 `blur` 改为以 `入场=… 收窄=…` 开头（后接 `行区域=` 等原有内容），App 的 `BLUR 宿主大胶囊` 日志前 100 字就能看到收窄几何。
2. `show` 计算 `maxEnterDelay`（首帧/yieldLead/错峰/elapsed，或新增行的 yieldLead+错峰），`settleMs = maxOf(ENTER_MS + maxEnterDelay, Y_SHIFT_MS, 右出时长)`，确保 settle ACK 在收窄之后发出。
3. `收窄` 几何追加 `窗y`、`行顶`，便于核对纵向是否也发生补位。
4. 行为与 dev-951 相同，`BuildTag.DIAG_BUILD` 升至 `dev-953`。

### 19.105 dev-954：宿主行窗改「满屏常驻 + IslandTouchRegion」，取消全屏↔胶囊宽收窄

反馈与 dev-953 取证：`BLUR 宿主大胶囊` 显示 `入场=正常 收窄=窗宽=880 根宽=880 屏左=100 列平移=0 列宽=880`——入场走完整段、到位后几何也正确，但用户仍看到回跳。判定是 Flyme 上「全屏宽窗口 → 880 胶囊宽」resize 这一帧窗口帧/缓冲区切换的瞬态跳位，收窄后校坐标解决不了；小面板与 App 大胶囊早已用另一条路规避：窗口宽度不动，靠 `IslandTouchRegion` 收触摸区。本版把宿主行窗切到同一口径：

1. **取消全屏↔胶囊宽 resize**：`HostRowWindow` 建窗起 `params.width = screenWidthPx()` 满屏宽常驻（`params.x=0`），`expandWindowFull()` 只做幂等确保；删除 `narrowWindowToCapsule()` 及入场到位/`exitFade`/`startRiseExit`/`cancelExit` 里的收窄调用。行入场（320ms 左入、错峰、`enterAlpha`）、dev-951 `startFraction` 续播、右出（230ms）仍全部在行 View 的 `translationX` 上完成，视觉轨迹与 dev-946 一致，但到位后不再改窗口宽度/位置。
2. **两侧触摸交给 `IslandTouchRegion`**：`HostRowWindow.attach` 成功后调用 `IslandTouchRegion.attach(root, row)`；`IslandTouchRegion` 新增按指定 `shapeView` 计算矩形（含 translation）的重载，宿主行窗按行胶囊本身而不是带顶部 28dp 上浮 padding 的 column 算 touchableRegion，避免胶囊上方多一条可点空带。仍走 `OnComputeInternalInsetsListener` + `SurfaceControl.setTouchableRegion` 双路；滑入/右出/上滑/取消复用后刷新触摸区。
3. **玻璃与字色坐标口径保持**：窗口始终满屏宽且 `x=0`，`column` 由 `anchorColumnToScreen()` 钉在屏幕中心，`applyBackdrop`/字色采样继续用「屏幕居中 + 行 translationX」；`syncRegions` 随行位移与区域重下发。
4. **诊断短串**：`diagTail()` 改为 `入场=… 无收窄(满屏常驻) x=… y=…`，适配 App 诊断 detail `take(46)` 截断，便于下一份日志直接确认本版生效。
5. `BuildTag.DIAG_BUILD = "dev-954"`。

### 19.106 dev-955：背景快照关时「建行前定字色」改走按需截图

现象与口径：`prefetchNow` 走 `GlassStyle.sampledLightFor` → `GlassSnapshot.toneFrame()` 采当前帧顶部区域。背景快照关闭后（`needsFrames()`/`publishA11y()` 直接返回、`WmFrameProbe.captureDemand()` 记`快照关`停抓），条带与位图都不再更新，`toneFrame()` 在 1.5s/2s 有效期后恒为 null，于是 `prefetchNow` 每次都在 `?: return false` 处放弃——「点花/建行前把界面明暗刷出来」这条链路等于空跑，字色只能等通知监听 5 秒轮询补拍，最长滞后约「5s 轮询 + 2s 节流」。本版只补这条触发路径，采样与判色口径不变：

1. **空采样分支不再放弃**（修订 §19.50 / dev-899 第 2 条「按当前快照顶部区域采样」中采样为空即返回的写法）：快照关闭时改为发起一次 `LiveWindowA11yService.requestToneShot("建行前")`，返回值表示「是否已发起补拍」（仍受 2 秒节流与「无障碍服务 alive」限制）。回调成功后 `setShot` + `HostBigDirect.pushTone` 照旧，行由 `GlassStyle.onToneChanged()` 重刷；比等轮询早最多约 5 秒。
2. **快照关时不再唤醒抓帧**：该分支不再调 `GlassSnapshot.wakeFrames` / `requestShot`（无帧链路，空跑）；快照开着但没有可用帧时保留老口径（唤醒 + 请求补帧，返回 false）。
3. **补拍进链路诊断**：`requestToneShot(origin)` 记录触发源；`toneShotCallback` 成功后记 `TONE 字色补拍 [建行前/轮询] 明暗=浅/深 用时=…ms`，失败记 `TONE 字色补拍失败 err=…`，用于区分「建行前补拍」是否真的发生。
4. **不动的部分**：信号优先级仍为「快照 → 截图明暗（`SHOT_TTL=30s`）→ 状态栏明暗 → 配置色」；`setBar` 明暗翻转仍清 `shotAt`；`applyTextContrastFor` 的 5×3 采样点与 0.55/0.47/0.63 滞后阈值、`GlassPillDrawable.maybeRefreshTone` 的 1.5s/epoch 触发均不变。
5. `BuildTag.DIAG_BUILD = "dev-955"`。

### 19.107 已知风险（暂不修）：实况胶囊的 RemoteViews + 覆盖安装可让 SystemUI FATAL

2026-12-18 20:04:29 真机取证：`com.android.systemui` 主线程未捕获异常

```
android.content.res.Resources$NotFoundException: Resource ID #0x7f0c0021 type #0x10 is not valid
  at Resources.loadXmlResourceParser → Resources.getLayout → LayoutInflater.inflate
  at RemoteViews.apply
  at com.flyme.statusbar.livenotification.LiveNotificationInfoExtKt.getCapsuleContentExt(LiveNotificationInfoExt.kt:62)
  at LiveNotificationController.updateStatusBarIcons → updateLiveNotification
  at StackCoordinator.onAfterRenderList(StackCoordinator.kt:72)
```

1. **定位**：`0x7f0c0021` 是本模块 `layout/live_nav_capsule`（同表：`0x7f0c001f=live_capsule`、`0x7f0c0020=live_card`）。导航实况 / 媒体实况由本模块 `LiveNavCapsule` / `LiveMediaCapsule` 发布，`notification.live.capsule.content.remote.view` 等键放的是**本包**的 RemoteViews，同时导航实况写了 `notification.live.app.pkg.delegated=com.autonavi.minimap`。Flyme 实况管线 inflate 这枚 RemoteViews 时，若所用 Resources 不是本包当前这套（delegated 归属、或覆盖安装过程中包资源尚未刷新），布局 id 查不到即抛未捕获异常，SystemUI 进程直接 FATAL，随后被拉起——用户看到的是「systemui 无响应」，**不是持续卡顿**，与 dev-954 满屏窗 / 模糊 / AGSL 无关。
2. **触发条件**：系统中存在带本包 RemoteViews 的 pinned 实况通知（导航中或媒体播放中）+ 覆盖安装本模块。时间线印证：`20:03:58` 高德导航链路 → `20:04:27` 本进程停（装包）→ `20:04:29` SystemUI FATAL；`20:05` 起 meizu.earphone 连环崩溃、`20:06` SystemUI 重启均属余波。
3. **处置（用户决定，dev-955 起不改）**：该组合场景少见，暂不修改实况发布口径。规避方式：装包前先结束导航或划掉实况。若后续要修，方案已明确——撤掉实况 extras 里的本包 RemoteViews（`live.capsule.content.remote.view`、`live.capsule.big.remote.view`、`live.expand.content.remote.view`、`live.capsule.expanded.remote.view`），胶囊改喂文本 + `capsuleIcon`/`iconOverlay`，展开态只保留标准通知的 `setCustomContentView/setCustomBigContentView`。
4. 本条只是风险备案，不改任何行为与 `DIAG_BUILD`。

### 19.108 dev-956：宿主给本包实况 RemoteViews 加兜底，装包瞬间不再带崩 SystemUI

§19.107 记录的风险仍在（实况 extras 里依旧放本包 RemoteViews，delegated 归属不变）。本版只加一层「渲染失败不升级成进程崩溃」的保护，不改实况的发布口径与视觉：

1. **`RemoteViewsGuard`（只在 SystemUI 进程 install）**：hook `android.widget.RemoteViews#apply(Context, ViewGroup[, …])` 等返回 `View` 的入口；仅当 `RemoteViews.getPackage() == io.github.wangyuan15.bubblecapsule` 时给本次调用挂异常兜底，其它包不设 handler、异常照旧上抛。装包瞬间 `createPackageContext(本包)` 拿不到资源、inflate 退回 SystemUI 的 Resources 导致 `Resources$NotFoundException` 时，返回一枚 0×0 空 `FrameLayout`，这一帧胶囊没内容但 SystemUI 继续跑。
2. **钩子适配层支持兜底**：`HookParam` 新增 `catchHandler`，`IslandXposedEntry` 的 intercept 里 `chain.proceed` 抛异常且设了 handler 时，用 handler 的返回值当本次结果；没设 handler 的钩子行为不变（异常照旧向上抛）。
3. **诊断**：兜底发生时计 `hits`、记 `lastDiag`，并在 logcat（tag `DynamicIsland`）打 `LIVE 实况视图兜底：本包 RemoteViews 应用失败，跳过这一帧 err=…`，同时写一条宿主侧链路 `LIVE 实况视图兜底`。
4. **不做的事**：不撤实况、不改 RemoteViews 键名、不做「安装前先停实况」（系统不给被替换进程这个时机，`ACTION_MY_PACKAGE_REPLACED` 是装完之后才发）；其他 App 的 RemoteViews 异常仍按原样抛出。
5. `BuildTag.DIAG_BUILD = "dev-956"`。

### 19.109 dev-957：位置页「胶囊盒」空状态统一显示一枚音乐胶囊盒样张

**问题**：进设置→灵动岛与外观→胶囊盒（`IslandPositionActivity`，SECTION_FLOWER）时，非宿主回落（DockBus 本地花窗）会临时 dock 一朵真花（`adjustTemp`），但 `FlowerView.onDraw` 在 `badge<=0` 且无音乐（`mediaActive=false`）时直接 `return` 不画 → 窗在、屏上全透明；宿主注入模式 `beginAdjust` 直接 return，空状态同样没有花。也就是「没有消息、没有音乐」时这页看不到可调的胶囊盒。

**改动（用户口径：预览胶囊盒时统一显示一个音乐胶囊盒；坐标与真实胶囊一致、实时显示）**：

1. `DockBus` 新增 `adjustPill`（位置页预览态）与 `pillForm() = musicLive || adjustPill`；`beginAdjust` 置 `adjustPill = true`（宿主与否都置，只作状态）。
2. `dock()`（新建窗与已有窗分支）、`reflowForReserve()` 的形态/宽度/窗口几何全部改用 `pillForm()`：样张统一按「音乐胶囊盒」（`FlowerView` 的 pill 形态：黑胶囊 + 左封面 + 中唱片盘 + 右音柱）画。窗口仍是那扇真实本地花窗（`FlowerView` 的 `setPill(true)` / `setMediaActive(true)`），落点/尺寸走 `FlowerSlot` 同一套口径，拖滑杆 `refreshAdjust → reflowForReserve` 实时重排 —— 不另开预览窗，所以坐标与真实胶囊盒一致。
3. `endAdjust` 清 `adjustPill`：临时花照旧 `remove()`；本来就有花（有消息 / 在播）的按真实状态还原 `setBadge / setMediaActive(musicLive) / setPill(musicLive)` 并 reflow。
4. `ensureFlowerTouchable` 的 90s 异常复位同步清 `adjustPill`。
5. **不改**：宿主注入路径的显示；位置页预览仍然不可点（`applyAdjustTouchable(false)`）；`FlowerView` 画法本身；「预览唱片胶囊」；`MediaIslandView` 的「胶囊」调整页。
6. `BuildTag.DIAG_BUILD = "dev-957"`。

### 19.110 dev-958：宿主大胶囊「隐身了但宿主没画」的诊断补齐（只加诊断，不改展示规则）

**背景**：06:45～09:09 多份 dev-957 诊断里，点花后音乐行已建好（窗探针有 `bubblecapsule|2038|880x159@211`），
`BIGINJ 写手=宿主→App 隐身到底（模型行=1）` 之后宿主大胶囊既没出场也没回执（无 `首帧快照`、无 `ACK`、
无 `600ms 无回执`、无 `退回 App 自绘`），App 侧看不出 `flush()` 停在哪一步。本版**只补诊断、不改口径**：
写手选择、隐身时机、直连/广播优先级全部不动。

1. **诊断新增一行「宿主大胶囊镜像」**（`MainActivity` 诊断文本，紧跟 `SystemUI 宿主：…`）：
   `写手=宿主(App隐身中)/宿主(已武装未隐身)/App ｜ 已判失败=…(失败次=N) ｜ 绑定=是/否 ｜ lastSig=空/有(N字) ｜
   最近发送=rev=… …ms前 visible=… ｜ 最近ACK=rev=… shown=… path=… …ms前(或 从未回执) ｜ 补拍=N/30 ｜ 待收/pending ｜
   直连sink=N[uid:pid,…]`
   - `HostBigMirror.diagText(armed, mode)`；`MediaIslandView.isMirrorArmed()` 暴露 armed；
   - `HostBigDirect.diagText()` 列出当前握着直连画布的宿主进程 `uid:pid`（0 = 直连未建，只走广播兜底）。
2. **`HostBigMirror` 不再静默**（`IslandTapDiag` 链路事件，1 秒节流）：
   - `poke()` / `flush()` 的 `active=false` 分支：`… 未发：active=false（开关=… 宿主接管=… 已判失败=…）`；
   - `flush()` 模型空且 `stillOpen=true`：整串补拍只记第一次 `模型为空→开始补拍 48ms×30`；
   - `scheduleModelRetry` 30 次耗尽：`模型空补拍耗尽：30 次（约 1440ms）仍未发快照`（`cancelModelRetry` 复位，只记一次）；
   - `flush()` 模型空 + `stillOpen=false` + `lastSig` 空：`flush 未发：模型为空且面板已关（…）`。
3. **宿主侧快照入口失败回传到 App 诊断**（走 `IslandBridge.hostBigEvent(ctx, rev, "diag", …)` → App 记
   `BIGINJ … EVENT rev=… row=diag event=…`；`HostBigMirror.dispatch` 对 `row=="diag"` 不进行点击分发）：
   - 直连 `MSG_SNAPSHOT`：`readHostBigSnapshot` 解析失败 → `直连快照解析失败：…`；`applyHostBigSnapshot` 抛异常 →
     `直连快照处理失败：…`；
   - 广播 `ACTION_HOST_BIG_SNAPSHOT`：解析失败 → `广播快照解析失败：…`（原来直接 return；`onFailure` 仍按原样回 ACK）；
   - `HostBigCapsule.ensureSink` 注册失败 → `直连sink注册未成功：…`（原来 `ret==null / ok=false` 全静默）。
4. **不改**：`mirrorTick` 隐身不看回执的口径、`HostBigMirror` 看门狗（600ms×2 才退回）、直连优先/广播兜底规则、
   `hostBigSnapshot` 的 extraRects 逻辑。dev-959 候选（待用户拍板）才动：push 时若 sinks 不含 SystemUI 补广播、
   隐身等首帧 ACK。
5. `BuildTag.DIAG_BUILD = "dev-958"`。

### 19.111 dev-959：「非注入时胶囊盒看不见」——宿主让位判据补上 §18.10 统一口径（用户批准 1＋2）

**现象**（09:41 精简诊断，dev-957）：关掉「接管状态栏」（非注入）后
`花：宿主（窗=无 可点=否）`、`注入花：注入花=无 花=无｜音乐=没有`，队列 16 条却没有胶囊盒，音乐岛（同一朵花）也没有。

**根因**：`IslandPrefs.hostInjected(ctx)` 只认 `KEY_HOST_WINDOW_TYPE=9999` + `KEY_HOST_ACK_AT` 10 分钟内，
不看「接管状态栏」开关也不看承载模式。关开关时宿主 `ACTION_HOST_MODE(false)` → `IslandSystemUiHost.destroy()`
停心跳、收花；但 App 手里的旧回执仍新鲜（心跳 2 分钟一条 → 最多 10 分钟）→ `hostInjected()` 仍为真：
- `FlowerCarrier.show()` 宿主分支：`island?.dismissQuietly()` + `DockBus.removeOwnWindow(…)` 拆掉本地花窗，
  又因 `systemUiHost=false` 不发 `hostFlower`，然后 `return true` → 两头都没画；
- `DockBus.dock()` 同一判据直接 return；`IslandOverlayService` 536/622/1859/2699/3354/3606、
  `MediaIslandView`、`IslandView` 多处同病；10 分钟过期后也要等下一条消息触发刷新才回来。

**改法（1＋2）**：
1. **统一判据**：`IslandPrefs.hostInjected()` 首行加 `if (!uiCarrierAllowed(context)) return false`
   （`uiCarrierAllowed = (模式=自动||强制UI) && 接管状态栏`，即 §18.10 推导 `host_big_inject` 的同一口径）。
   所有「让位给宿主」的调用点（FlowerCarrier / DockBus / IslandOverlayService / MediaIslandView / IslandView）
   随之自动收口：关「接管状态栏」或切强制 API / 强制 App 后，一律当宿主不在画，走本地岛窗/花窗。
   - 同步修 `IslandOverlayService` 的宿主 ACK 处理：`type == 9999 || hostInjected` 那条旁路也用
     `uiCarrierAllowed && (hostWindows > 0 || hostDrawsNow)` 包住 —— 强制 API / 强制 App 下宿主进程
     还活着、还会每 2 分钟回 9999 心跳，旧写法会把刚画好的本地花 `dismissQuietly()` 掉。
2. **清旧回执 + 当场补画**：新增 `IslandPrefs.clearHostReceipt(ctx)`（`host_window_type=0 / host_ack_at=0 / host_windows=0`）；
   - 设置页「接管状态栏」关掉时：`clearHostReceipt` + `FlowerCarrier.refresh("接管状态栏关闭")`；
   - `applyCarrierMode()` 切到强制 API / 强制 App 时：`clearHostReceipt` + `FlowerCarrier.refresh("承载模式切换")`
     （切回自动 / 强制 UI 不清回执，宿主还在画）。
   不用等 10 分钟回执过期，本地花/岛窗当场出来。
3. **不改**：`hostBigInject` 的推导、大胶囊镜像写手口径、§19.110 的诊断补齐（dev-958 内容保留）。
4. `BuildTag.DIAG_BUILD = "dev-959"`。

### 19.112 dev-960：非注入（本地承载）接上横屏守护 + 守护期间不自动弹音乐岛（用户批准 1＋2）

**现象**（09:50:23 精简诊断 dev-957 + 横屏 B 站视频截图）：横屏看视频时胶囊盒没隐藏
（`花：本地（窗=在 可点=是）`，09:50:20 大面板到点收起后还 `花已在屏，就地重排 badge=16`），
顶上一块 30% 半透白板「音乐胶囊」（题名是 B 站视频标题）。

**根因**（都在 App 本地承载这条线，与 dev-959 无关）：
- 守护的「整套收起」只收了宿主注入花 + App 岛窗 / `BigCapsulePanelHost` / 面板；
  `FlowerCarrier.refresh()` / `DockBus.dock()` 没有任何 `GameGuard.isSuppressed()` 判断
  → 非注入时的胶囊盒（DockBus 本地花窗）在横屏视频/游戏里一直挂着；退出守护也没有恢复刷新。
- B 站等视频 App 自己的 MediaSession 在播被 `handleActiveSessions()` 当成「音乐在播」→
  `showFromSession` → `ensureWindow` 的「视频场景放行（dim）」分支把它放了出来，整窗 `VIDEO_ALPHA=0.30`；
  口径（dev-32）视频场景只放行「新消息大胶囊 30% 透明」，不该让音乐岛自动弹。
  （30% 透明 + 快照待抓/截屏关无底图，叠成截图里的白蒙蒙幽灵。）

**改法（1＋2）**：
1. **本地花窗接横屏守护**：
   - `FlowerCarrier.refresh()`：`GameGuard.isSuppressed()` → `hide(ctx, boundIsland, "横屏守护·$reason")` 直接收，不再按 want 展示（`adjustMode` 位置页预览仍先 return 例外）；
   - `DockBus.dock()`：`GameGuard.isSuppressed() && !adjustMode` → 记 `落花跳过：横屏守护` 直接 return；
   - `IslandOverlayService` 的 `ACTION_GAME_SUPPRESS`：`enter` 分支追加 `FlowerCarrier.refresh("进入横屏守护")` 收本地花；
     新增 `!on`（退出）分支 `FlowerCarrier.refresh("退出横屏守护")` 当场恢复。
2. **守护期间不自动弹音乐岛**（消息照旧入队，退出守护照常）：
   - `IslandNotificationListener.handleActiveSessions()`：`playing` 判出后 `if (GameGuard.isSuppressed()) { record("横屏守护中，音乐盘不自动弹"); return }`（覆盖会话回调与轮询补弹）；
   - 媒体通知分支（`looksMedia || sessionMedia`）：守护中记录后 `return`，不建音乐岛。
   - **不改**：`restoreMediaIfPlaying`（点花 `force`）用户主动展开路径；视频场景新消息 30% 透明口径；宿主侧守护。
3. `BuildTag.DIAG_BUILD = "dev-960"`。

### 19.113 dev-960 追加：横屏/全屏守护中「下拉状态栏显示胶囊盒、收起隐藏；可点；新消息大胶囊照弹」（用户批准）

用户 2026-12-19 追加口径（原话）：「横屏时下拉状态栏时显示胶囊盒收起状态栏隐藏胶囊盒。横屏时也可以点击胶囊盒。」「横屏和全屏」「有新消息大胶囊可以弹出」。
与 §19.112 第 1 条的「守护中一律收花」合并为：**守护中平时隐藏，下拉状态栏才放行显示胶囊盒**。

实现：
1. 信号：`LiveReserve.shadeExpanded()` = `cardRowShade == 1`（SystemUI 进程 `LiveCardProbe` 的 `shadeVis`：ty2040 面板窗 `root.isShown`，与实况卡片让位同一路硬信号；状态持久，探针只在翻转时推，不按时间保鲜作废）。新增 `LiveReserve.onShadeExpandedChanged` 回调，在 `onCardRow()` 里 `cardRowShade` 0/1 翻转时触发。
2. 闸门放行：`DockBus.dock()` → `GameGuard.isSuppressed() && !adjustMode && !LiveReserve.shadeExpanded()`；`FlowerCarrier.refresh()` → `GameGuard.isSuppressed() && !LiveReserve.shadeExpanded()`（否则照旧 `hide`）。
3. `IslandOverlayService.onCreate` 注册 `onShadeExpandedChanged`：仅 `GameGuard.isSuppressed()` 时记事件（`LiveReserve｜状态栏下拉（2040在屏）→ 刷花显示胶囊盒` / `状态栏收起（2040不在屏）→ 刷花隐藏胶囊盒`）并 `FlowerCarrier.refresh("状态栏下拉"/"状态栏收起")`；`onDestroy` 置空。
4. 可点：下拉露出的花沿用 DockBus 原热区（未置 NOT_TOUCHABLE），点击照走 `openPanelFromFlower()`，守护中不拦「用户主动点花」。
5. 新消息大胶囊（不改代码，仅确认口径）：全屏视频场景保持 dev-32「新消息大胶囊 30% 透明照弹」（`MediaIslandView.ensureWindow` 的 dim 放行）；dev-960 只拦音乐岛自动弹与媒体通知；游戏场景仍整套不出现（dev-31）。
6. 未验证风险：本地花窗是 2038 悬浮窗，若 Flyme 下拉面板（2040）整屏盖在它上面 → 下拉时看不见也点不到；届时需改由 SystemUI 宿主进程画（2041 窗）。装机后看诊断 `卡片探针 … 窗2040 在屏/不在屏` 与 `花：本地（窗=在 可点=是）` 确认实际层级。

### 19.114 dev-961：App 自判兜底 —— 宿主信号没到时 App 自己判「横屏视频」（用户同意）

**现象**（dev-960 10:23:17 精简诊断 + 横屏 B 站截图）：装上 dev-960 后横屏全屏视频里花（`花：本地（窗=在 可点=是）`）、30% 音乐岛照旧；链路 `10:23:02.704 FLOWER…展示回落到 App 花窗 badge=0 收花=false 在播=true` → `FlowerCarrier.refresh` 走到 show，说明 `GameGuard.isSuppressed()` = false —— 宿主那条 `ACTION_GAME_SUPPRESS` 没到 App（宿主进程还跑 dev-957，`卡片探针 dev-957`）。
**口径**（用户批准）：宿主信号为主，**App 自己判兜底**；非 root、零新权限。

**判据**（`IslandOverlayService.appGuardTick()`，1s 一拍，`appGuardLoop`）：
- 横屏：`GameGuard.isLandscape(this)`（Display.rotation 90/270）；
- 视频在播：`IslandNotificationListener.playingVideoSessionPackage(ctx)` —— `MediaSessionManager.getActiveSessions(通知使用权)` 里，`GameGuard.isVideoPackage(包名)` 且 state ∈ PLAYING/BUFFERING/CONNECTING → 返回包名；
- 且 `GameGuard.videoEnabled(ctx)` 开。
- 只判视频，不判游戏（游戏仍靠宿主判定；非 root 想自判可用 UsageStats 前台包名 / 无障碍 / Shizuku，未做）。

**实现**：
1. `GameGuard`：新增 `appVideo` / `appVideoExitAt` 与 `evaluateAppVideo(now, playingVideoPkg)`（进入立即生效，退出压 `EXIT_HOLD_MS=1600ms`，同宿主口径）；`isSuppressed() = local || external || appVideo`；`isVideoScene() = videoLocal || videoExternal || appVideo`；`diag()` 的 src 加 `App自判`；report 写 `App自判 横屏视频 <pkg> → 隐藏（不影响画面）`。
2. `IslandNotificationListener.companion`：`playingVideoSessionPackage(ctx)` + `isPlayingState()`（与实例 `isPlaying` 同口径）。
3. `IslandOverlayService`：`startAppGuardLoop()` 在 onCreate 挂、onDestroy 撤；进入时动作与宿主 `ACTION_GAME_SUPPRESS` enter 分支同一套（`island.hide()` / `panel.hide` / `BigCapsulePanelHost.peek().hide()` / `controlPanel.hide()` / `FlowerCarrier.refresh("进入横屏守护(App自判)")`），退出 `FlowerCarrier.refresh("退出横屏守护(App自判)")`；链路记 `GUARD｜横屏守护｜GameGuard｜App自判 进入/退出…`。
4. 花看门狗 `want` 加 `!GameGuard.isSuppressed()`（守护中花本不该在屏，别每 2.5s 去补一次）。
5. 与 §19.113 的关系：appVideo 也是 `isSuppressed()` 的一路 → 守护中「下拉状态栏显示胶囊盒、收起隐藏」、`handleActiveSessions` 不自动弹音乐岛、新消息 30% 照弹，全部照 dev-960/§19.113 的口径走，无需额外分支。
6. `BuildTag.DIAG_BUILD = "dev-961"`。

### 19.115 dev-962：守护下拉补花不得盖在 30% 大胶囊上（修「叠加时音乐岛不能点击」，用户批准）

**现象**：横屏视频守护中，30% 大胶囊（新消息 / 音乐岛）与胶囊盒（花窗）同时在屏叠加时，点音乐岛没反应。
**根因**：花窗与音乐岛同为 `TYPE_APPLICATION_OVERLAY`，同类型同应用按**添加顺序**叠、后加的在上。正常流程 `MediaIslandView.ensureWindow` 先 `DockBus.dock` 建花窗再挂胶囊窗 → 胶囊在上；而 dev-960 的「守护中下拉状态栏补花」是：新消息 30% 大胶囊先弹（此时守护门挡掉了 `DockBus.dock`，没花窗）→ 下拉 → `FlowerCarrier.refresh → DockBus.dock` **才新建花窗** → 花窗加在胶囊窗之后 → 花窗整窗 hitBox 可点，压住 30% 大胶囊把点击吃掉。

**口径**：大胶囊在屏时花让位（不新建花窗、不补花），胶囊收起后再补；与竖屏「花在胶囊下面」既有行为一致。大胶囊在屏时下拉状态栏不再额外出现花（大胶囊本身可点）。

**实现**：
1. `DockBus.dock()`：守护门之后、建窗前加门——`container == null && GameGuard.isSuppressed() && LiveReserve.shadeExpanded() && BigCapsulePanelHost.peek()?.hasWindow() == true` → 记链路 `FLOWER｜DockBus｜落花让位：30% 大胶囊在屏` 并 return（已有花窗只重排，不拦；`ensureWindow` 自己「先落花再挂胶囊」时 `hasWindow()` 仍为 false，不误伤）。
2. 花看门狗 `startFlowerWatchdog()` 的 `want` 改为 `(!GameGuard.isSuppressed() || LiveReserve.shadeExpanded()) && !capsuleOn && (IslandInbox.size > 0 || DockBus.mediaDocked || DockBus.musicLive)`，`capsuleOn = BigCapsulePanelHost.peek()?.hasWindow() == true`：大胶囊收起后 2.5s 内自动补花（状态栏仍下拉着才补）；普通场景同规则，不再出现后建花窗压胶囊。
3. `BuildTag.DIAG_BUILD = "dev-962"`。

### 19.116 dev-963：全屏视频守护里胶囊盒没隐藏 —— 放行信号漏推/卡 1 修复 + 看门狗补收（用户批准四条）

**现象**（dev-962 诊断 + 全屏截图 11:42）：横屏 B 站全屏里 30% 大胶囊（音乐行 + 百度地图/微信）后面叠着胶囊盒（花），没隐藏；诊断 `宿主 上次隐藏=11:41:21（共1次）`、`App 自判 11:41:40 退出` 说明守护当时生效，日志 `11:41:39.189 FLOWER … 岛窗让位：胶囊盒回落到 App 花窗 badge=16 花窗在屏=true` 说明守护中仍走了 show。
**根因**：守护中放行显花只读 `LiveReserve.shadeExpanded()`（= 探针推的 `cardRowShade == 1`）。探针 `LiveCardProbe.scanShadeRow()` 会静默改写 `shadeVisible` 而不 `pushRow()`，`shadeTick` 再比就认为没变不推 → 「状态栏收起」翻转没送到 App，`cardRowShade` 卡在 1 → 放行门一直开着（探针自己诊断却是 `窗2040 不在屏`）。

**口径（不变）**：全屏（横屏视频/游戏守护）默认隐藏胶囊盒；下拉状态栏（2040 在屏）显示、可点；收起隐藏；30% 大胶囊在屏时长让位（§19.113 / §19.115）。

**实现**：
1. `LiveCardProbe.scanShadeRow()`：`shadeVis` 相对 `shadeVisible` 翻转时更新 `lastShadeOnAt`/`shadeOffAt`/`shadeBeatAt` 并 `pushRow()`（role=bar）；`shadeTick` 在屏期间每 500ms 补心跳推（`shadeBeatAt`）。
2. `LiveReserve.shadeExpanded()` 加 2.5s 新鲜期：`cardRowShade == 1 && elapsedRealtime() - cardRowShadeAt < 2500`——下拉停着心跳续命；收起翻转必推；信号断更自动不再放行。`cardRowShade` 的持久语义（cardGone 等）不变。
3. `IslandOverlayService.startFlowerWatchdog()` 2.5s 一拍加补收：`GameGuard.isSuppressed() && !LiveReserve.shadeExpanded()` 且花在屏（`DockBus.hasOwnWindow()` / 岛窗花）→ `FlowerCarrier.hide(…, "守护中花自愈")` + 链路 `守护中花不该在屏，看门狗补收`。
4. `BuildTag.DIAG_BUILD = "dev-963"`。

### 19.117 dev-964：全屏里「状态栏条下来」（2040 面板未展开）也放行显示胶囊盒；非 root + root 双路探针（用户批准「先试一下，把 root 状态也修改进去」）

**现象**（12:25 2400×1080 截图）：横屏 B 站全屏沉浸态，从顶边下拉出系统**状态栏条**（左时间、右信号/5G/电量），通知面板（ty2040）未展开 → 旧判据 `shadeExpanded()` 只认 ty2040，胶囊盒不显示；且当时设备**非 root**，SystemUI 探针/宿主判定不可依赖。
**口径（追加）**：全屏守护中「顶部被下拉」不只看 2040 面板——只要状态栏可见（状态栏条或面板）就显示胶囊盒、可点；收起（状态栏与面板都不可见）隐藏；新消息 30% 照弹；30% 大胶囊在屏时花让位（§19.115）不变。放行判据统一为 `LiveReserve.topPulled()`。
**实现**：
1. 新文件 `StatusBarProbe.kt`（App 进程，非 root 可用）：守护期间挂一扇 1×1 透明 `TYPE_APPLICATION_OVERLAY` 窗（`NOT_FOCUSABLE|NOT_TOUCHABLE|NOT_TOUCH_MODAL`，title `bubblecapsule_sbprobe`，**不设** `fitInsetsTypes=0`），`OnApplyWindowInsetsListener` 读 `WindowInsets.Type.statusBars().isVisible()`（API<30 兜底 `systemWindowInsetTop>0`）→ `LiveReserve.onStatusBarVisible(vis)`；另 500ms 复查 `rootWindowInsets` 当心跳；`stop()` 报 false 并撤窗。只在 `GameGuard.isSuppressed()` 期间开（`appGuardTick` 每秒按状态启停，`onDestroy` 兜底 stop）。
2. `LiveReserve`：新增 `statusBarShown/statusBarAt`（Insets 探针）、`sbProbeShown/sbProbeAt`（root 探针），各带 2.5s 新鲜期（`statusBarVisible()` / `sbProbeVisible()`）；`topPulled() = shadeExpanded() || statusBarVisible() || sbProbeVisible()`；`onStatusBarVisible` / `onSbProbeVisible` / `onCardRow` 的 shade 分支均按 `topPulled()` 前后对比翻转时回调 `onShadeExpandedChanged`。
3. 守护四处放行门由 `shadeExpanded()` 统一改 `topPulled()`：`DockBus.dock()` 守护门、dev-962 花让位门；`FlowerCarrier.refresh()` 守护门；`IslandOverlayService.startFlowerWatchdog()` 的 `want` 与 dev-963 补收门；回调文案改「状态栏下拉/状态栏可见 → 刷花显示胶囊盒」/「状态栏收起/隐藏 → 刷花隐藏胶囊盒」。
4. root 侧（SystemUI 探针，有 root 时随模块注入生效，与 1 取 OR）：`LiveCardProbe.readShadeBar()` 返回 `Triple(shade, barH, sbShown=ty2000 root.isShown)`；新增 `sbVisible`；`shadeTick` 对 sb 翻转置脏并 500ms 心跳续命、续跑条件含 sb；`scanShadeRow()` 采 ty2000 `isShown` 翻转即 `pushRow()`；`pushRow()` / `publish()` extras 增 `sbVis`；`CapsuleClockProvider` 读到 `sbVis` → `LiveReserve.onSbProbeVisible(sb)`。
5. 精简诊断加一行 `状态栏探针（dev-964）：可见=是/否（x ms前）｜ Insets探针=运行/停 ｜ 2040面板=在屏/否 ｜ 状态栏窗探针=在屏/否`（用于实测 Flyme 12 是否给悬浮窗派发 statusBars insets；若不派发，此行显示恒「否」，再议 Shizuku 兜底）。
6. `BuildTag.DIAG_BUILD = "dev-964"`。

### 19.118 dev-965：精简诊断补探针行 + 非 root「状态栏条避让」试验（用户批准 dev-964 四条后续）

**现象**（17:08 截图 + 诊断）：非 root 全屏 B 站拉出状态栏条，看不到胶囊盒；但链路 17:08:50.440 `岛窗让位：胶囊盒回落到 App 花窗 … 花窗在屏=true`、17:08:50.684 `APP/FLOWER/DOCK_WINDOW 花[App花窗] 在屏 @(409,-20) 262x198 底=178`、17:09:33 `花：本地（窗=在 可点=是）` —— 花窗已被拉起来，系统也认为在屏。**根因**：App 花窗是 `TYPE_APPLICATION_OVERLAY`（2038），层级在系统状态栏窗（2000/2040）之下；全屏状态栏隐藏时能看见，状态栏条拉下来后被状态栏窗盖住。非 root 无窗口类型可盖过状态栏。另：dev-964 的探针诊断行只加在完整诊断，精简模式看不到。
**实现**：
1. 精简诊断加一行：`状态栏探针：${StatusBarProbe.diagText()} ｜ topPulled=真/假 ｜ 花窗落位=${DockBus.liveGeometry()}`。
2. `LiveReserve.statusBarOnly() = statusBarVisible() && !shadeExpanded() && !sbProbeVisible()`：放行只来自状态栏条 Insets 探针（无 2040 面板、无 root 探针）。
3. `DockBus.stripAvoidY(ctx)`：`GameGuard.isSuppressed() && LiveReserve.statusBarOnly()` 时返回 `statusBarHeightPx + 8dp`，否则 null；`dock()` 建窗与 `reflowForReserve()` 的 `p.y` 改为 `stripAvoidY(appCtx) ?: (g.top - pad)`；避让态翻转记链路 `状态栏条避让：花窗下移到 y=…` / `状态栏条收起：花窗回到原位 y=…`；`DockBus.reflowForStatusBar()` 由 `IslandOverlayService` 的 `onShadeExpandedChanged` 回调 `handler.post` 调起（进避让/回原位就地重排）。
4. `BuildTag.DIAG_BUILD = "dev-965"`。
**待实测**：若 Flyme 状态栏窗是整屏覆盖/模糊，下移仍不可见 → 确认非 root 无解，再按 §19.118 第 3 条（本轮未改）非 root 不再做无效显示；root 路径保持 dev-964 ty2000 探针放行。

### 19.119 dev-966：下划清空后碎纸途中点花 → 把应用层小胶囊全删了（用户批准口径 a，四条）

**现象**（17:43 系统日志）：点「微信·分身（user=999 会话=5）」进联系人层 → 下划联系人行（dy=199≥198）触发下划清空（5 行碎纸 `SHRED … 层=2`）→ 碎纸未完时点花 `CLICK 花｜DockBus｜命中热区 badge=16`、`打开小胶囊面板 队列=16` 重建为应用层 3 行 → 1s 后上一轮 `SWEEP｜reason=强制收起/下划清空/全部碎完` → `REMOVE 花窗 why=remove() 清花` → `REMOVE 删除｜InboxMutation｜src=清空/面板清空 层=1 pkg= 条=16 剩=0` 全部清空。
**根因**：① `onClearAll = { clearAllMessages() }` 在碎纸结束才读可变全局 `panelMode/panelPkg/panelUser`，点花重开后已是应用层 → 清错层；② `shredAllThen → finishAll` 无代次/归属校验，迟到回调 `forceHide` 掉刚重开的新面板还删数据。
**口径（用户选 a）**：碎纸途中点花 → 先按原作用域立即结清这轮清空（节拍不丢），再按结清后的队列打开面板；清空作用域 = 下划手势时所在那一层。
**实现**：
1. `IslandOverlayService`：`onClearAll` 四处（API 应用层/联系人层、App 应用层/联系人层）改为构建时捕获 `clearLayerScope(mode, pkg, user)`；`clearLayerScope` 先对齐 `panelMode/Pkg/User`（`afterClear` 记撤回作用域仍读全局）再 `InboxMutation.clearLayer`。
2. `AppRowPanel`：新增 `PendingClear(wins, clear)` 批次、`hasPendingClear()`、`settlePendingClear(reason)`；`shredAllThen(clear)` 记 `pendingClear = batch`，每行 `shredThen` 回调只减计数，归零走 `finishClearBatch(batch, "全部碎完", hideCurrent=true)`；守护超时同走 `finishClearBatch`；`finishClearBatch` 首先 `pendingClear !== batch` 直接丢弃（代次校验），只 dismiss 批次捕获的旧窗，再 `forceHide("下划清空/$reason")` + `clear()`；结清/作废时移除 guard/sweep 回调。
3. `IslandOverlayService.settleRowPanelPendingClear(reason)`：`showAppLayerApi`（取 `appGroups()` 前）、`showContactLayerApi`（取 `conversationsOf()` 前）、`showAppLayer`、`showContactLayer` 入口调用——有小面板未结清批次时先 `rp.settlePendingClear`（按原作用域结清 + 刷角标），再按结清后的队列展开；记链路 `下划清空提前结清` / `展开前先结清上轮下划清空`。
4. `BuildTag.DIAG_BUILD = "dev-966"`。
**预期**：同场景下划「微信·分身联系人层」后立刻点花 → 只清该分身 5 条（`层=2 pkg=com.tencent.mm`），剩 11 条，面板按剩余应用层重建，不再出现 `层=1 pkg= 条=16 剩=0`。

### 19.120 dev-967：探针/避让不再绑守护，让「状态栏条避让」真正执行到（用户批准四条）

**现象**（18:15 截图 + dev-966 诊断）：全屏 B 站拉下状态栏条仍看不到胶囊盒；诊断 `状态栏探针：可见=否（8763ms前）｜ Insets探针=停 ｜ topPulled=假 ｜ 花窗落位=y=-20 x=0 窗=132x198 圆82x82`，链路 `18:15:44.095 花已在屏，就地重排 badge=16 / 展示回落到 App 花窗`。**判断**：① `Insets探针=停` 说明当时 App 自判守护没生效（花在屏=非守护），探针只在守护期间启停 → 不守护时根本不感知状态栏，`topPulled` 恒假；② dev-965 的避让门还带 `GameGuard.isSuppressed()` → 从未执行过下移；③ 按落位算圆下半截（y≈84~120）本该露在 84px 状态栏带下方却一点看不见 → 疑 Flyme 状态栏窗对 2038 悬浮窗整屏盖住（本次仍未直接证实避让）。
**实现**：
1. 精简诊断加一行：`守护：抑制=真/假 ｜ 横屏=是/否 ｜ appVideo=真/假 ｜ 横屏视频包=… ｜ 探针=运行/停`；`GameGuard.appVideoActive()` 只读暴露。
2. `StatusBarProbe` 启停不再绑守护：`appGuardTick()` 每拍改为 `pkg != null || nowSuppressed || GameGuard.isLandscape(this)` → `start`，否则 `stop`（横屏就开 1x1 探针，竖屏才收）。
3. `DockBus.stripAvoidY()` 去掉 `GameGuard.isSuppressed()` 门，只判 `LiveReserve.statusBarOnly()`；`IslandOverlayService` 的 `onShadeExpandedChanged` 回调把 `handler.post { DockBus.reflowForStatusBar() }` 移出 `if (GameGuard.isSuppressed())`——不守护时状态栏条下拉也进避让下移、收起回原位（花若已在屏就地重排）。
4. `BuildTag.DIAG_BUILD = "dev-967"`。
**待实测**：装后全屏 B 站拉下状态栏条，诊断应见 `探针=运行`、`可见=是`、`topPulled=真`、链路 `状态栏条避让：花窗下移到 y=…`：
- 若花露在状态栏条下方 → 避让有效，非 root 也能显示（接受位置下移）；
- 若诊断以上全对但屏上仍无花 → 确认 Flyme 状态栏窗整屏盖住 2038 悬浮窗，非 root 无解，落地 §19.118 第 3 条（非 root 不再无效显示，root 保留 dev-964 ty2000 探针 + SystemUI 宿主绘制）。

### 19.121 dev-968：状态栏探针/避让统计留存（只加诊断，不改规则）

**背景**：18:34:08 的 dev-967 诊断在竖屏导出（`横屏=否 ｜ 探针=停 ｜ 可见=否（23025ms前）` → 探针约 18:33:45 退出横屏时停），横屏那段的「探针有没有报可见、避让有没有触发」全没留下；精简链路只留 5 条也被后续 HIDE 大胶囊挤掉，无法判断是 Insets 不派发还是避让了仍被盖。
**实现**：
1. `LiveReserve`：记 `statusOnCount/statusOffCount/lastStatusOnElapsed/lastStatusOffElapsed/topFlipCount/lastTopFlipElapsed/lastTopFlipOn`；`onStatusBarVisible` 翻转时计数；`statusBarStatsText()` 输出 `可见命中=N次/关=N次 最近可见=HH:mm:ss 最近关=HH:mm:ss ｜ top翻转=N次 最近=HH:mm:ss(放行/收起)`。
2. `StatusBarProbe`：记 `startCount/visibleTicks/lastInsetsText`（`vis=… sbTop=…px`）；`diagText()` 追加 `探针统计=启动N次/可见拍N/最后insets=…` 与 `LiveReserve.statusBarStatsText()`。
3. `DockBus`：`stripCount/lastStripY/lastStripBar/lastStripElapsed`，`dock()` 与 `reflowForReserve()` 进入避让时调 `noteStripShift`；`stripDiag()` 输出 `避让触发=N次 当前=下移/原位 最近=HH:mm:ss y=…(条高=…px)`。
4. 精简诊断加一行 `状态栏避让：…`；最近链路从 5 条放宽到 8 条。
5. `BuildTag.DIAG_BUILD = "dev-968"`。
**验证读法**（全屏拉下状态栏条 2~3 秒 → 旋回竖屏马上导出诊断）：
- `可见命中≥1` 且 `避让触发≥1` 仍看不到花 → 避让无效，非 root 确认无解；
- `可见命中=0` → Insets 探针对 2038 悬浮窗不报 statusBars 可见，换别的非 root 信号或无解。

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

### 19.122 dev-969：下拉状态栏触发「显示胶囊盒 5 秒后自动隐藏」（用户批准四条）

**背景**：dev-968 诊断已证实非 root 下拉时探针工作正常（可见命中2次、top翻转4次）且避让已执行（y=106，条高84px）但屏幕仍看不到花——Flyme 状态栏窗整屏盖住 2038 悬浮窗，非 root 无法在下拉期间显示。用户改需求：下拉状态栏后计时显示胶囊盒 5 秒再隐藏。
**口径（§19.113/§19.117 的「下拉显示、收起隐藏」实时绑定改为 5 秒时间窗）**：
1. 横屏/全屏守护中，`LiveReserve.topPulled()` 由假翻真（一次下拉：状态栏条可见或 2040 面板在屏）→ 开窗 5000ms，通知 App 侧显示胶囊盒；`pullWindowActive()` 成为守护放行的唯一判据（`FlowerCarrier.refresh`、`DockBus.dock`、看门狗 want/补收四处）。
2. 5 秒内状态栏收起不提前隐藏，仍显示到 5 秒到点；5 秒内再次下拉重开 5 秒（removeCallbacks + postDelayed 重置）。
3. 5 秒到点 → 关窗并回调 `onShadeExpandedChanged(false)` 刷花隐藏，即使状态栏仍挂着；之后必须先收起再下拉（新的 false→true 沿）才会再次触发。
4. 30% 大胶囊在屏时花让位（§19.115）不变；新消息 30% 照弹；非守护平时花常显不变；避让逻辑不改，实际 topPulled 翻转（下拉/收起）通过新增 `onTopPulledChanged` 回调触发 `DockBus.reflowForStatusBar()`，与 5 秒窗到点解耦。
5. 诊断：`状态栏探针` 行追加 `5秒窗=开(剩Xs)/关 触发=N次 最近=HH:mm:ss`。
**风险**：非 root 时若 Flyme 状态栏窗仍铺满屏，5 秒窗内状态栏条挂着的那段画面仍被系统盖住；状态栏收起后剩余秒数才可能露出。

### 19.123 dev-970：下拉 5 秒窗现场留存（只加诊断，不改规则）

**背景**：20:24:06 dev-969 诊断显示 `5秒窗=关 触发=2次 最近=20:23:47`、可见 20:23:47~49、避让 y=106，但最近链路只剩 20:23:56 以后 8 条；20:23:47~52 期间刷花走了哪条（守护抑制真/假、落花让位 30% 大胶囊、隐藏）被冲掉，无法判断。
**实现**：
1. `LiveReserve.lastPullWallMs()` 暴露最近一次下拉触发 wall 时间。
2. `IslandOverlayService` 的 `onShadeExpandedChanged`：触发时无论是否守护都记 `状态栏下拉 → 5秒显示窗开始 抑制=真/假`；非守护标注「不刷花」；到点隐藏仍只在守护时记。
3. `IslandTapDiag.formatAroundPull(center, -500ms~+8s, 20条)`：从 160 条环形缓存里筛最近一次下拉时段全部链路，不受之后事件挤压。
4. 精简诊断新增 `下拉现场：` 段落输出上述链路（每行照旧紧凑格式）。
5. `BuildTag.DIAG_BUILD = "dev-970"`。

### 19.124 dev-971：下拉显示窗 5 秒 → 10 秒（用户指示）

**用户原话**：「就是大胶囊显示也点击不了，胶囊盒在哪里？你把显示时间延迟到10秒」
**改动条目（对照 §19.122）**：仅第 1~3 条的 5000ms → 10000ms（`PULL_WINDOW_MS = 10000L`）：下拉触发开窗 10 秒、10 秒内收起不提前隐藏、10 秒内再下拉重开 10 秒、10 秒到点隐藏；其余规则（让位、大胶囊、避让）不变；诊断字段改名 `10秒窗=`，链路文案同步改「10秒」。
**说明**：上一轮提的「从真正可展示起算 5 秒」4 条未获确认，本次未改。另：用户反馈下拉时大胶囊可见但点不了 —— Flyme 状态栏窗整屏覆盖并拦截触摸，2038 悬浮窗（花窗/30% 大胶囊）均在系统状态栏窗之下，非 root 无解。

### 19.125 dev-972：下拉现场过滤刷屏事件（只改诊断）

**背景**：20:41:56 dev-971 诊断的 `下拉现场`（20:40:05.5~14）被 20:40:10 的 CARRIER 广播刷屏占满最后 20 条，把 20:40:06 下拉触发瞬间的 `状态栏下拉 → 10秒显示窗开始 抑制=…` 与 `落花让位` 挤掉；只剩 20:40:10.47 大面板在屏、20:40:11.4 上滑音乐行等尾部证据。
**改动**：`IslandTapDiag.formatAroundPull` 时间窗 10.5s（-0.5s~+10s 覆盖完整 10 秒窗），剔除 `CARRIER/GEOM/TOUCH/ENTRY/BOOT/FGS` 刷屏类型，最多 36 条；`BuildTag.DIAG_BUILD = "dev-972"`。

### 19.126 dev-973：下拉 5 秒窗改为「真正可展示时起算」+ 时长回到 5 秒（用户批准四条 + 「时间还是5秒」）

**用户确认**：采纳「真正可展示时起算」4 条（原提法 5 秒），并明确「时间还是 5 秒」；同时加入上一轮两条：非守护下拉也刷新、触发链路补记现场。
**口径（替代 §19.122/§19.124 的从下拉触发即扣时与 10 秒时长）**：
1. 下拉（`topPulled()` 假→真）只进入「待展」态，**不立刻扣时、不刷花**；5 秒（`PULL_WINDOW_MS=5000`）从「真正可展示」起算。
2. 可展示条件：`topPulled()==false`（状态栏已收起）**且** `BigCapsulePanelHost.peek()?.hasWindow() != true`（30% 大胶囊/音乐行不在屏）。满足瞬间开始完整 5000ms 倒计时并回调刷新显示（非守护也调 `FlowerCarrier.refresh`）。
3. 倒计时中（含恢复后）任一时刻被状态栏盖住或大胶囊让位 → **暂停扣时**；条件恢复后续扣剩余；待展/暂停期间再次下拉不重置、不叠加。倒计时按 100ms tick 只在实际可展示的拍里扣减。
4. 5 秒可展示时间耗尽 → 关窗回调隐藏（守护内隐藏，非守护恢复常态显示）；之后要重新收起再下拉才会触发新窗。
5. 30% 大胶囊仍优先、新消息 30% 照弹、避让不变。
6. 诊断：字段改回 `5秒窗=`，状态值 `待展(等状态栏收起/等大胶囊收起/等状态栏收起+大胶囊收起) / 计时(剩Xs) / 暂停(剩Xs) / 关 触发=N次 最近=HH:mm:ss`；新增 `onPullWindowArmed` 链路 `状态栏下拉 → 5秒显示窗待展（可展示时起算） 抑制=… 横屏=… appVideo=… 视频包=… 视频开关=…`；可展示起算链路 `真正可展示 → 5秒显示窗开始计时 抑制=…`；到点 `5秒显示窗到点 → 刷花隐藏胶囊盒`。
7. `BuildTag.DIAG_BUILD = "dev-973"`。

### 19.127 dev-974：精简诊断加花窗可见性体检（只加诊断）

**背景**：21:06:19 dev-973 诊断显示 5 秒窗按新口径工作（05.3 待展 → 08.196 真正可展示起算 → 09.2 汽水音乐大胶囊暂停 → 15.24 续算至约 19.3 到点），期间有 `花窗落位 y=-20`、`展示回落到 App 花窗 badge=9`、`花：本地（窗=在 可点=是）`，但用户反馈屏幕仍没看见花。现诊断只覆盖窗口是否存在/位置，未覆盖视图是否真正可画（attach、alpha、visibility、reveal 动画卡住）。
**改动**：`DockBus.healthDiag()` 输出 `体检=attach:… 可见:… α:窗/视图 花:宽x高 reveal卡:… 可点:…`，追加到精简诊断 `状态栏探针` 行末尾；`BuildTag.DIAG_BUILD = "dev-974"`。

### 19.128 dev-975：花窗体检补实际屏幕坐标与屏幕尺寸（只加诊断）

**背景**：dev-974 诊断（21:13）显示 5 秒窗计时、体检 attach/可见/α/花尺寸/reveal/可点全部正常，用户三张 2400×1080 横屏 B 站截图（21:13）里仍看不到花；`liveGeometry()` 只打 LayoutParams 里的 y/x，无法证明窗口实际落点，也看不出 `resources.displayMetrics` 是否仍是竖屏旧值（横屏下音乐行有 `x=-1080` 的旧宽度痕迹）。
**改动**：`DockBus.healthDiag()` 追加 `实际=屏幕坐标 根=实际View宽x高 花态=shown/vis/α 资源=displayMetrics宽x高 实屏=currentWindowMetrics宽x高`。规则不改，`DIAG_BUILD = "dev-975"`。


### 19.129 dev-976：A/B 回退「守护隐藏花窗」与 5 秒窗拦截（用户同意四条）

**背景**：dev-963 把守护隐藏补好后，多次诊断（21:06 / 21:13 / 04:48）均出现 `花窗 实际=(474,-20) 根=132x198 花82x82 attach=true shown=true α=1.00` 但屏幕上没有花；而 dev-960 之前 / 守护未生效时的截图（10:23、11:42）花一直可见。怀疑 Flyme 12 上「守护时 `DockBus.remove()` 撤窗 → 恢复时 `addView` 重建 2038 花窗」导致窗口不落到屏上。用户指示先 A/B 回退验证。
**拟改→已改（对照 §19.122 口径）**：
1. **取消守护隐藏本地花窗**：`FlowerCarrier.refresh()` 去掉 `GameGuard.isSuppressed() && !pullWindowActive()` → `hide()` 门；`DockBus.dock()` 去掉「守护落花跳过」门与「守护下拉 + 30% 大胶囊落花让位」门；恢复 dev-960 前「有消息/音乐就常显本地花」。
2. **看门狗恢复常规**：`want` 只余 `!capsuleOn && (IslandInbox>0 || mediaDocked || musicLive)`；删掉「守护中花不该在屏，看门狗补收」分支。
3. **5 秒窗不拦显示**：`LiveReserve` 的 5 秒状态机/链路/诊断保留（时长仍 5000ms，诊断仍打 `5秒窗=`），但 `onShadeExpandedChanged(false)` 到点只记 `5秒显示窗到点 → 不隐藏胶囊盒（dev-976 A/B 回退）`，不再 `refresh` 隐藏；`pullWindowActive()` 不再参与任何显示门。
4. **不改**：横屏守护期间不自动弹音乐岛（`MediaIslandView` 的 `isSuppressed && !dim` 拦截与 `handleActiveSessions` 拦截）、新消息 30% 大胶囊照弹、状态栏探针/避让、大胶囊本身逻辑。
5. 验证目标：若本版横屏全屏 B 站里花常显可见 → 坐实「撤窗重建 2038 导致不可见」，下一版再把隐藏改为同窗切透明/不可点（不 remove）；若仍不可见 → 与隐藏无关，走 §19.118 第 3 条。
6. `BuildTag.DIAG_BUILD = "dev-976"`。


### 19.130 dev-977：隐藏改为「同窗守隐」（不撤窗不重建）+ 恢复 §19.126 的 5 秒窗拦截（用户同意五条）

**背景**：dev-976 A/B 回退后横屏全屏 B 站四张截图中花（唱片胶囊）恢复常显，坐实 Flyme 12 上「守护时 `remove()` 撤 2038 花窗 → 恢复时 `addView` 重建」会导致窗在但屏幕不画。
**改动（对照 §19.129 回退条目生效）**：
1. **同窗守隐**：`DockBus` 新增 `guardHidden` + `setGuardHidden/applyGuardVisibility`。守隐 = `p.alpha=0f` + `FLAG_NOT_TOUCHABLE` + `stopSpin()` + `updateViewLayout`；解除 = `p.alpha=1f` + 清 `FLAG_NOT_TOUCHABLE` + `startSpin()`。`container` 全程保留，不调用 `removeOwnWindow`。`hasVisibleWindow()` 区分「窗存在」与「实际可见」；`removeOwnWindow` 时才复位 `guardHidden`。
2. **守护隐藏恢复为守隐**：`FlowerCarrier.refresh()` 不再在守护时 `hide()`；有内容就 `show`（窗缺失时才建窗），随后统一 `DockBus.applyGuardVisibility()`。`DockBus.dock()`/`reflowForReserve()` 结束都按当前状态调 `applyGuardVisibility()`。守护 + 无内容才走 `hide()` 真正撤窗。
3. **恢复 5 秒窗拦截**：`LiveReserve.pullDisplayableNow()` 暴露「状态栏收起且大胶囊不在屏」；`DockBus.shouldGuardHide() = GameGuard.isSuppressed() && !adjustMode && !(pullWindowActive() && pullDisplayableNow())`。新增 `LiveReserve.onPullDisplayableChanged(canShow)`：计时中进入暂停（大胶囊/状态栏）→ 守隐；从暂停恢复 → 同窗显示；到点 `onShadeExpandedChanged(false)` → `FlowerCarrier.refresh("5秒窗到点守隐")` 回到守隐；非守护始终常显。
4. **看门狗/自愈**：`ensureFlowerVisible` / `ensureFlowerTouchable` 在 `guardHidden` 时直接跳过（否则会把 α=0/NOT_TOUCHABLE 修回可见可点）；看门狗判断「窗在」与「实际可见」分开——窗缺失补建，应显示却守隐时 `applyGuardVisibility()` 解除，不该显示却可见时置守隐。
5. **诊断**：`花：本地（窗=在 可点=… adjust=… 守隐=是/否）`；`花窗落位` 末尾追加 `守隐=是/否`；守隐/解除各记一条 `FLOWER｜DockBus｜守隐：同窗透明+不可点…` 链路，确认全程未撤窗。
6. **不改**：5 秒时长、30% 新消息大胶囊、守护中不自动弹音乐岛、状态栏探针/避让、坐标几何。
7. `BuildTag.DIAG_BUILD = "dev-977"`。

### 19.131 dev-978：下拉状态栏条即视为可展示（修正 §19.126 起算条件，用户批准四条）

**背景**：dev-977 多次实测中 `StatusBarProbe` 在状态栏下拉后直到守护退出都只报 `statusBars 可见`，未出现「不可见」；按 §19.126 要等 `!topPulled()` 才起算，导致 5 秒窗从未在守护中启动。用户确认全程横屏上推状态栏仍看不到花。
**改动**：
1. `LiveReserve.pullDisplayable()` 改为 `!shadeExpanded() && !sbProbeVisible() && !bigCapsuleOnScreen()`：状态栏条可见（`statusBarOnly()`）不再视为遮挡，通知面板完全展开或大胶囊在屏才不可展示。
2. 下拉触发后 100ms 内即可展示：5 秒窗立刻起算；花窗用现有 `stripAvoidY()` 避让位 `y=106` 显示在状态栏条下方，不被状态栏压住。
3. 大胶囊在屏仍暂停并守隐；通知面板完全展开也暂停并守隐；5 秒到点回守隐；非守护常显不变。
4. `DockBus.shouldGuardHide()` 复用 `pullDisplayableNow()` 自动同步；同窗守隐（不撤窗不重建）、5 秒时长均不变。
5. 诊断文案更新为 `可展示 → 5秒显示窗开始计时 抑制=真 · 刷花显示胶囊盒（避让位）`；待展原因区分「通知面板收起」与「大胶囊收起」。
6. `BuildTag.DIAG_BUILD = "dev-978"`。

### 19.132 dev-979：守隐改为「同窗移出屏外」（alpha 恒 1，用位置变化触发重绘；用户同意五条）

**背景**：dev-978 实测在守护中已出现 `可展示 → 5秒窗开始计时 抑制=真` 与 `守隐解除 y=106`，但用户仍未看见花；暂停 B 站退出守护后（`reflowForReserve` 把 y 从 106 改回 -20）立刻可见。确认 Flyme 12 对 alpha 0→1 的同窗切换不重绘，而窗口位置变化会强制重排重绘。
**改动**：
1. `DockBus.setGuardHidden(true)` 不再把窗口 alpha 设为 0；`alpha` 保持 1，只置 `FLAG_NOT_TOUCHABLE` 并把窗口 `y = -(窗高+240)` 移到顶边外；不撤窗不重建。`setGuardHidden(false)` 清 `FLAG_NOT_TOUCHABLE`、alpha 保持 1，重新计算落点（`y=106` 避让位或 `y=-20` 原位）并 `updateViewLayout` 移回屏内，触发重绘。
2. 抽出 `layoutFlowerNoGuard()`：`reflowForReserve()` 先按当前状态重排（守隐中保持屏外 y），再 `applyGuardVisibility()`；解除守隐时在同一次更新里清除不可点并移回屏内。
3. 新建花窗时若处于守护中（`shouldGuardHide()`），以屏外 y + `NOT_TOUCHABLE` 直接 `addView`，避免先露一帧；`FlowerCarrier` 登记为不可见。
4. 看门狗 `ensureFlowerVisible` / `ensureFlowerTouchable` 守隐期间继续跳过，避免把屏外窗口自愈回屏内；`removeOwnWindow` 复位守隐标志不变。
5. 诊断/链路日志改为 `守隐：同窗移出屏外+不可点（alpha=1，不撤窗，y=…）`、`守隐解除：同窗移回屏内+可点（y=…）`；`花窗落位` 仍显示实际 y 与 `守隐=是/否`。
6. 不改：5 秒时长、下拉状态栏条即算可展示并避让、大胶囊优先、30% 新消息、通知面板展开暂停等。若移出屏外仍不重绘，再单独确认是否放弃非 root 隐藏恢复横屏常显。
7. `BuildTag.DIAG_BUILD = "dev-979"`。

### 19.133 dev-980：守隐改为「同窗根视图 INVISIBLE」+ 解除时强制重绘（用户同意六条）

**背景**：dev-979 截图确认同窗从屏外移回 `y=106` 后 Flyme 12 仍不重绘；而 dev-976 常显窗证明 `y=106` 位置可见、暂停退出守护后回到 `y=-20` 可见。问题在窗口参数（alpha/位置）变化不能可靠恢复被隐藏的 2038 花窗绘制。
**改动**：
1. 守隐不再改窗口 alpha（恒 1）、不再移出屏幕；窗口留在屏内正常几何位置。隐藏只把根视图 `container.visibility = INVISIBLE`、保留/置 `FLAG_NOT_TOUCHABLE`、停止旋转，仍不撤窗不重建。
2. 解除守隐：根视图 `VISIBLE`，清 `FLAG_NOT_TOUCHABLE`，重算屏内落点并 `updateViewLayout`，随后 `requestLayout()/invalidate()/postInvalidateOnAnimation()` 强制重绘并恢复旋转。
3. 建窗时已在守护中：以正常屏内几何 `addView`，根视图初始 `INVISIBLE` + `NOT_TOUCHABLE`，窗口表面正常建立。
4. 看门狗守隐期间继续跳过；`removeOwnWindow` 复位守隐标志；5 秒到点仍走 `FlowerCarrier.refresh` → `applyGuardVisibility()` → 再次守隐。
5. 链路日志：`守隐：视图不可见+不可点（alpha=1，窗保持屏内，不撤窗，y=…）`、`守隐解除：视图恢复绘制+可点（y=…，已请求重绘）`。
6. 不改：5 秒时长、下拉状态栏条即起算并避让 `y=106`、大胶囊优先、30% 新消息、通知面板展开暂停。
7. `BuildTag.DIAG_BUILD = "dev-980"`。

### 19.134 dev-981：窗花显隐循环诊断测试（显示5秒 → 隐藏1秒 无限反复，用户批准五条）

**背景**：dev-977～980 的隐藏恢复在横屏守护中始终不可见，需单独验证「同窗 INVISIBLE→VISIBLE」在不同方向/转屏下的显隐能力。用户要求做一个独立测试：窗花显示 5 秒、隐藏 1 秒、再显示 5 秒，无限反复，不管竖屏还是横屏，并会竖屏/全屏来回切几次。
**测试口径（临时覆盖正式显隐规则，其余正式规则保留）**：
1. 新增独立测试循环：`显示 5 秒（TEST_SHOW_MS=5000）→ 隐藏 1 秒（TEST_HIDE_MS=1000）` 无限反复，由 `DockBus` 主线程 Handler 计时；不依赖横屏守护、状态栏下拉、LiveReserve 5 秒窗。服务 `onCreate` 后 1.2s 启动，`onDestroy` 停止。
2. 隐藏/显示沿用 dev-980 同窗方式：隐藏 = 根视图 `INVISIBLE` + `FLAG_NOT_TOUCHABLE`、`alpha=1`、不撤窗；显示 = 根视图 `VISIBLE`、清 `NOT_TOUCHABLE`、重排并 `requestLayout/invalidate/postInvalidateOnAnimation`。隐藏/显示都走 `reflowForReserve → applyGuardVisibility` 同一入口。
3. 测试循环期间强制花窗存在：`FlowerCarrier.refresh/show/hide` 统一路由到 `DockBus.dock(forceTest=true)`（绕过宿主/岛窗/抑制/内容判据），`hide()` 不撤窗、`DockBus.remove()` 不撤窗；看门狗按 `content=测试循环 || 原有内容` 补窗。转屏重排（ConfigWatch/reflow）只更新几何，不重置循环相位；每次相位切换也按当前方向重排一次。
4. 测试期间关闭状态栏避让：`stripAvoidY()` 返回 null，花窗固定原位 `y=g.top-pad`，不使用 `y=106`，排除位置因素干扰。
5. 日志：`FLOWER｜DockBus｜dev-981测试循环 #序号 显示5秒/隐藏1秒 方向=横屏/竖屏 窗=在 守隐=… vis=… α=… x=… y=… 尺寸=… 距上次=…ms`；启动另记一条测试循环启动日志。测试期间 `StatusBarProbe` 横竖屏都保持运行，状态栏下拉/收起另记 `FLOWER｜状态栏｜dev981测试｜状态栏下拉记录：下拉/可见 或 收起/不可见 方向=… 守隐=…（测试循环继续）`；探针自身的 `PROBE 状态栏探针 statusBars 可见/不可见` 继续保留。状态栏变化只记录，不改花窗显隐和位置（仍按 5s/1s 循环原位显示）。`BuildTag.DIAG_BUILD = "dev-981"`。
6. 不改：正式守护/5 秒窗/大胶囊/通知/位置页等正式规则代码保留；本版仅作为诊断测试包，验证完再决定保留或回退。

### 19.135 dev-982：取消状态栏下拉避让 y=106，守护下拉 5 秒窗保持原位（用户批准五条）

**背景**：dev-981 测试循环显示 5 秒 / 隐藏 1 秒在横竖屏、转全屏、状态栏下拉/可见/收起过程中均正常可见；两张 2400×1080 横屏全屏 B 站截图（一张无状态栏、一张状态栏 08:45 可见）顶部中央唱片胶囊均可见，诊断确认花窗位置为 `y=-20`、`避让触发=0次`、`topPulled=真`。由此确认同窗 `INVISIBLE→VISIBLE` 切换本身正常，问题不在 Flyme 不重绘 2038；dev-977～980 失败时唯一未验证差异是下拉状态栏时下移到的避让位 `y=106`。
**改动（在 dev-980 同窗守隐基础上）**：
1. 停用/移除 dev-981 的 5 秒显示 / 1 秒隐藏测试循环（`DockBus` 测试循环字段与定时器、`FlowerCarrier` 强制路由、服务启动/看门狗/`onDestroy` 测试分支全部移除），恢复正式守护与 LiveReserve 5 秒显示窗逻辑。
2. 保留 dev-980 同窗恢复方式：隐藏 = 根视图 `INVISIBLE` + `NOT_TOUCHABLE` + `alpha=1`、不撤窗；显示 = 根视图 `VISIBLE`、清 `NOT_TOUCHABLE`、重排并 `requestLayout/invalidate/postInvalidateOnAnimation`。
3. **取消状态栏条避让下移 `y=106`**：`DockBus.stripAvoidY()` 固定返回 null，窗口落点始终用原位 `y=g.top-pad`（横竖屏一套）；守护中下拉状态栏条触发 5 秒显示窗时保持原位，不再下移。
4. 状态栏探针继续按正式启停条件检测并记录状态栏下拉/收起（`PROBE 状态栏探针 statusBars 可见/不可见`、诊断 `topPulled`/`top翻转`、状态栏避让统计保留但避让触发应为 0），只记录，不再改变花窗位置。
5. 其他正式规则不变：5 秒时长（`PULL_WINDOW_MS=5000`）、通知面板全开/大胶囊在屏暂停、大胶囊优先、30% 新消息、横屏守护进入/退出、看门狗与同窗守隐；`BuildTag.DIAG_BUILD = "dev-982"`。

### 19.136 dev-983：状态栏稳定 500ms 后再起算显示 + 700ms 同窗重提交（用户同意四条）

**背景**：dev-982 日志证明 `y=106` 已排除——`08:52:48.715` 已 `守隐解除 y=-20`，5 秒窗 48.713～52.493 计时中仍无显示。对比 dev-981：dev-982 在探针报可见后约 102ms 即首次 `INVISIBLE→VISIBLE`（状态栏下拉切换瞬间），之后只有已可见状态重排；dev-981 成功时显示由独立循环反复触发，未卡在下拉瞬间，且会重复做 `INVISIBLE→VISIBLE`。
**改动**：
1. `LiveReserve` 新增 `TOP_PULL_SETTLE_MS=500`：`pullWindowTick` 在 `!pullWindowCounting` 且 `pullDisplayable()` 成立时，还要求距 `lastTopFlipElapsed`（最近一次下拉/收起翻转）已 ≥500ms 才置 `pullWindowCounting=true` 并触发 `onShadeExpandedChanged(true)`；期间不扣 5 秒，起算后仍保留完整 `PULL_WINDOW_MS=5000`。计时中翻转不额外暂停。诊断待展原因增加 `等状态栏稳定`。
2. `DockBus.forceReShowPulse(reason)`：同一扇 2038 花窗临时置 `FLAG_NOT_TOUCHABLE` + 根视图 `INVISIBLE` + `updateViewLayout`，50ms 后清 flag、置 `VISIBLE`、重排、`requestLayout/invalidate/postInvalidateOnAnimation`、`startSpin`，不撤窗不重建；记录 `测试重绘：开始/已重新提交/跳过/取消` 链路。
3. `IslandOverlayService.onShadeExpandedChanged(true)` 在首次 `FlowerCarrier.refresh` 后 700ms 检查：若仍为同一次 5 秒窗、`GameGuard.isSuppressed()`、`pullWindowActive() && pullDisplayableNow()` 且未守隐，则调用一次 `DockBus.forceReShowPulse("5秒窗+700ms")`；到点/重触发/onDestroy 通过 `pullReShowToken` 作废待执行脉冲。日志 `可展示 → 5秒显示窗开始计时` 中“避让位”文案改为“原位 y=-20”。
4. 不改：dev-982 的 `y=-20` 原位、同窗守隐恢复、5 秒时长、大胶囊/通知面板规则、状态栏探针检测记录；`BuildTag.DIAG_BUILD = "dev-983"`。

### 19.137 dev-984：守护守隐改为「窗口表面常驻、只隐藏内层花视图」（用户批准五条）

**背景纠正**：复核截图确认 dev-983 顶部绿色“假面夜曲＋音符”是 B 站画面/弹幕，不是黑底唱片胶囊；dev-981 截图同样没有小花，之前“dev-981 成功 / dev-983 成功”的结论有误。真正规律是：只有 dev-976（守护全程未隐藏、未改窗口参数）出现小花；dev-977～983 各类隐藏方式（撤窗重建、alpha、移出屏、根视图 INVISIBLE、强制重绘）后，体检字段全正常但 Flyme 12 不再把 2038 花窗画到屏幕。
**改动（对照 §19.136 / §19.130 / §19.133 生效）**：
1. **停用 dev-983 的 700ms 同窗 `INVISIBLE→VISIBLE` 重试**：移除 `IslandOverlayService` 的延迟调度与令牌、移除 `DockBus.forceReShowPulse`；保留 `LiveReserve` 状态栏稳定 500ms 后起算规则。
2. **守护守隐改为只隐藏内层花视图**：`DockBus` 新增 `flowerBox`（包住 `FlowerView` 的内层 FrameLayout）。守隐=只将 `flowerBox.visibility=INVISIBLE` 并停转；解除=将 `flowerBox.visibility=VISIBLE` 并 `startSpin`。根视图 `hitBox` 与窗口参数（`alpha=1`、无 `FLAG_NOT_TOUCHABLE`、位置/尺寸/flags）从 addView 起全程保持 `VISIBLE` 不变，不撤窗不重建。
3. **触摸穿透不改窗口参数**：`DockBus` 在根视图上挂 `OnComputeInternalInsetsListener`，守隐时 `touchableRegion` 置空（触摸穿透到下层应用），显示时恢复整窗矩形；避免切换 `FLAG_NOT_TOUCHABLE` 或 `updateViewLayout`。
4. **几何按差量重推**：`layoutFlowerNoGuard()` 仅在窗口宽高/x/y 真正变化时才 `updateViewLayout`；内层花尺寸变化才更新 LayoutParams 并 `requestLayout`。状态栏翻转/重复刷新不再重推窗口布局。
5. **诊断**：`healthDiag()` 追加 `内层:可见/不可见`；守隐/解除链路日志更新为“仅内层花视图不可见/恢复（根/窗面常驻 VISIBLE）”。`BuildTag.DIAG_BUILD = "dev-984"`。
6. 不改：横屏守护条件、下拉后 5 秒显示、原位 `y=-20`、大胶囊/通知面板规则、看门狗依赖 `hasVisibleWindow()`（仍按 `!guardHidden` 判定）。

### 19.138 dev-985：修复 dev-984 花窗点击无反应（触摸区反射兜底，用户反馈「花点了没反应」）

**背景**：dev-984 安装后诊断 `守隐=否 内层:可见 可点=是`，但点花无 `CLICK` 链路，判断是 dev-984 新增的 `OnComputeInternalInsetsListener` 把触摸区留成空区：原实现先 `setTouchableInsets(3)` 再取 `getTouchableRegion`，若取 Region 失败或首次 width=0，会一直保持空区；且显示态原本也自行填 Region，反射异常即整窗不可点。
**改动**：
1. `fillGuardTouchRegion` 仅在守隐态设置 `TOUCHABLE_INSETS_REGION(3)` 并置空 Region；先成功取得 Region 再设模式，失败则保持原状（默认整窗可点）。
2. 显示态只设 `setTouchableInsets(0)`（系统默认整窗可点），不再自行写 Region；挂上监听后 `post { requestLayout() }` 补首帧遍历。
3. 诊断 `healthDiag()` 追加 `触摸区=默认/整窗可点/守隐空区(命中次数)`，便于核对。
4. 不改 dev-984 的「窗口表面常驻、只隐藏内层花视图」、500ms 稳定起算与所有展示规则；`BuildTag.DIAG_BUILD = "dev-985"`。

### 19.139 dev-986：下拉 5 秒窗 A/B 诊断窗（黄条中部 / 红条与花同位，用户同意）

**背景**：dev-984/985 保持窗口表面常驻、只隐藏内层花视图，日志确认 500ms 稳定起算与 `守隐解除：仅恢复内层花视图` 均执行，但用户仍看不到花。需要区分三种可能：① B 站横屏全屏下拉时系统不显示任何 2038 浮窗；② 顶部位置被下拉的状态栏条盖住；③ 现有花窗自身不重绘。
**改动（只加诊断，不改正式规则）**：
1. 新增 `GuardProbeWindows`：下拉 5 秒窗起算且处于守护时，同时新建两扇纯色 2038 悬浮窗（`FLAG_NOT_FOCUSABLE|NOT_TOUCHABLE|LAYOUT_IN_SCREEN|LAYOUT_NO_LIMITS|NOT_TOUCH_MODAL`，`TOP|CENTER_HORIZONTAL`）：
   - 黄条 500×80px，`y=300px`（屏幕中上部，远离状态栏）；
   - 红条 262×82px，`y=-20px`（与花窗完全相同落点与尺寸）。
2. 5 秒窗到点/收起、通知面板或大胶囊导致不可展示、退出横屏守护、服务销毁时都移除两扇诊断窗；可展示恢复且 5 秒窗仍有效时补挂。
3. 日志记 `TEST｜诊断窗｜GuardProbe｜黄条/红条加窗成功/失败/移除`；精简诊断在“状态栏避让”下新增 `诊断窗：黄:在/无 红:在/无 最近=…`。
4. 花窗正式逻辑、`y=-20`、500ms 稳定起算与 5 秒时长均不动；`BuildTag.DIAG_BUILD = "dev-986"`。

### 19.140 dev-987：横屏守护期间脱离状态栏循环显示探测窗 + 尝试 trustedOverlay（用户批准）

**背景**：dev-986 用户反馈横屏下拉后黄条/红条也未看到；为排除“只在状态栏下拉 5 秒窗出现”的触发耦合，改为横屏守护期间独立循环显示探测窗，并验证 trustedOverlay 是否能绕过横屏全屏对 2038 浮窗的隐藏。
**改动（仍为诊断窗，不改花窗正式规则）**：
1. 取消 `GuardProbeWindows` 在 `onShadeExpandedChanged` / `onPullDisplayableChanged` 的状态栏触发挂接。
2. `IslandOverlayService` 在 `GameGuard.isSuppressed()` 期间启动独立循环：每 5 秒周期显示黄/红探测窗 3 秒（show 3s → hide 2s → show），停止时移除；进入/退出守护、服务销毁均清理；仍保留 `StatusBarProbe` 只做正式状态栏判定记录。
3. `GuardProbeWindows.baseParams` 反射调用 `WindowManager.LayoutParams.setTrustedOverlay()` 并记录成功/失败；`diag()` 追加 `trusted=成功/失败:原因`，加窗日志带 `trusted=…`。
4. `BuildTag.DIAG_BUILD = "dev-987"`；规格补 §19.140。

### 19.141 dev-988：守护显示恢复改为重建全新花窗（用户确认）

**背景**：dev-987 诊断确认黄条（y=300）与红条（262×82 y=-20）在横屏全屏 B 站中用户都能看见，说明横屏全屏下 2038 浮窗可正常显示、位置 y=-20 未被状态栏盖住；`setTrustedOverlay` 反射失败但不影响显示。唯一不显示的是被守隐切换过内部可见性的旧花窗。据此改为「隐藏态复用旧窗、显示时重建新窗」。
**改动（对照 §19.137 失效规则）**：
1. 停用 dev-987 的黄/红探测窗循环与诊断调用（不再定时 addView 诊断窗；保留 `GuardProbeWindows` 源码不参与运行）。
2. `DockBus` 新增 `recreatingWindow` 防重入标志与 `rebuildVisibleWindow(reason)`：从守护守隐状态解除（下拉 5 秒窗可展示或退出守护恢复）时，先撤掉旧花窗（`removeOwnWindow`），再用当前 `badge`/播放态和原参数新建一扇全新花窗；新窗 `addView` 时根视图与内层花视图均从 VISIBLE 开始，不经过隐藏→显示恢复。
3. 触发入口：`DockBus.dock()` 已有窗且 `guardHidden && !shouldGuardHide()` 时先重建；`DockBus.applyGuardVisibility()` 解除守隐时同样走重建，覆盖看门狗直接恢复路径。隐藏相位仍按现规则只将内层花视图 INVISIBLE（窗保留），下次显示再重建。
4. 保留原位 `y=-20`、状态栏稳定 500ms 后起算、5 秒时长、大胶囊/通知面板规则与看门狗逻辑；`BuildTag.DIAG_BUILD = "dev-988"`。

### 19.142 dev-989：横屏状态栏探测修正 + 原始 insets 观测（用户批准三条）

**背景**：dev-988 诊断显示 15:10 横屏截图左上角状态栏已露出，但探针在横屏期间未报可见；唯一一次 `statusBars 可见 → 放行` 发生在 `15:11:08` 且日志为 `横屏=否`。说明现有 `StatusBarProbe` 在横屏沉浸态没有正确探测状态栏，之前把该次命中当成横屏下拉属误判。
**改动**：
1. `GameGuard.isLandscape(context)`：`Display.rotation` 为 90/270 **或** `resources.configuration.orientation == LANDSCAPE` 任一成立即算横屏；不再由 `ROTATION_0/180` 直接否决资源方向，避免横屏画面日志却记 `横屏=否`。
2. `StatusBarProbe` 增加本轮原始观测（每次 `start` 清零）：记录每次 `onApplyWindowInsets` 下发（含同值，180ms 去重）与 500ms 轮询时的 `rot`、`ori`、资源宽高、横屏/抑制/视频状态、`statusBars/systemBars/navigationBars/captionBar/ime` 可见性、`statusBars`/`systemBars` 各方向 inset 与 `statusBars` 忽略可见性的 inset；只有原始签名变化才写 `PROBE｜状态栏探针｜原始 下发/轮询[…]` 事件并计数，另保留最近 20 条原始轨迹（`rawDiagText`）。
3. 精简诊断“状态栏探针”行追加 `本轮原始=派发N/轮询N/变化N`，下一行输出 `状态栏原始（本轮）：` 完整轨迹；不改正式放行规则、5 秒窗与花窗逻辑。
4. 不改：状态栏探针 1×1 2038 窗形式与 `statusBars()` 可见性放行口径、`LiveReserve` 500ms 稳定 gate/5 秒窗、花窗显示逻辑；`BuildTag.DIAG_BUILD = "dev-989"`。


### 19.143 dev-990：状态栏探针 A+B 诊断（requestApplyInsets + 四探针 A/B，用户批准）

**背景**：dev-989 实测用户横屏下拉 3 次：只有第 3 次（15:24:05.512，`横=是`，`sbVis=否→是`、`navVis=否→是`、`sbIgnTop=1→0`）收到一次 insets 下发；前 2 次 `派发` 没有增加（总派发 3 次：启动初值、第 3 次、转竖屏），46 次轮询也无变化。说明状态栏瞬显时 1×1 探针可能收不到系统自动派发。
**改动（只改探测与诊断，不改花窗/5秒窗规则）**：
1. **A 主动拉 insets**：`StatusBarProbe` 500ms 轮询时对每扇探针调用一次 `requestApplyInsets()`，强制系统按当前状态重算并派发 insets；只有原始签名变化才记入轨迹，同值下发只累计派发次数不刷屏。
2. **B 四探针对照**：同包同时挂 4 扇 2038 透明窗并各自记录原始轨迹（`派发/轮询/原始变化/最近` 与最近 24 条变化）：
   - `主`：原 1×1、`NOT_TOUCHABLE`、未显式设 `fitInsetsTypes`，**唯一驱动正式放行**；
   - `触摸`：1×1、无 `NOT_TOUCHABLE`（可触摸），位于 `(300,300)`；
   - `FIT`：1×1、`NOT_TOUCHABLE`，显式 `fitInsetsTypes=statusBars()`、`fitInsetsSides=TOP`；
   - `顶条`：顶边 1px 全宽、`NOT_TOUCHABLE`、`LAYOUT_IN_SCREEN|LAYOUT_NO_LIMITS`。
3. 精简诊断“状态栏探针”行追加 `多探针=主✓/触摸✓/FIT✓/顶条✓`；`状态栏原始（本轮）` 按 `【主】【触摸】【FIT】【顶条】` 分段输出各自派发/轮询/变化与变化轨迹；加窗失败带 ✗。
4. 不改：`主` 探针 `statusBars()` 放行口径、`LiveReserve` 500ms gate/5 秒窗、花窗显示逻辑；`BuildTag.DIAG_BUILD = "dev-990"`。


### 19.144 dev-991：保留停止后的探针轨迹（dev-990 诊断结果修复）

**背景**：dev-990 用户横屏下拉 3 次后退出守护再取诊断：`状态栏原始（本轮）` 显示“探针已停/无实例”，`多探针=` 为空、`本轮原始=0`，因为 `StatusBarProbe.stop()` 清空了 `probes`；只有 `下拉现场` 保留了 15:32:21.178 四条 `下发[变]`（已是转竖屏后的 `rot=0 ori=1 资源=1080x2247 横=否`），无法看出 4 扇探针中谁先收到 15:32:20 的那次 `statusBars 可见` 变化。
**改动（只动诊断保留，不改探测/放行规则）**：
1. `StatusBarProbe.stop()` 不再 `probes.clear()`：撤掉所有探针窗口后保留本轮 `ProbeInst` 的派发/轮询/变化计数与轨迹，退出守护后诊断仍能完整显示 `【主】【触摸】【FIT】【顶条】`。
2. `rawDiagText()` 无实例文案改为“（本轮无探针实例）”，停止后照常输出最后会话轨迹。
3. `IslandTapDiag.formatAroundPull` 的 `preMs` 默认 500→2500，让“下拉现场”覆盖触发前 2.5 秒内的原始探针记录。
4. 保留 dev-990 的四探针与 `requestApplyInsets()`、`GameGuard.isLandscape` OR 判定和所有正式显示规则；`BuildTag.DIAG_BUILD = "dev-991"`。


### 19.145 dev-992：颜色材质统一、手势淡出统一、碰撞让位统一 + 守护行为定稿（用户批准六条）

**背景**：用户截图反馈同组大胶囊（TikTok 下载行深青绿 / 微博消息行浅青绿）底色浓度不一致，要求“检查胶囊颜色和材质的统一性”“左右划动直接淡出不用接右出动画。动画和行为统一性。胶囊碰撞统一性。”并定稿守护口径：“不用改了，横屏或全屏就一直隐藏吧。新消息大胶囊弹出按照30%的颜色显示可以点击。”同时要求清理死代码/旧代码。
**改动（对照 §19.89/§19.90/§19.101 等既有口径）**：
1. **颜色/材质统一**：`GlassStyle` 增加 `fillAlpha(context, style)` 统一快照/窗口/实底/浅底判定（`tintOriginal` 用 `0x6B`，其余按 `scaledAlpha(style, live=false)`）；`glassRgb` 在非自定义底色时把样式 C 映射为奶油暖白 `0xF3EADF`、样式 D 映射为 `0x0A0A0C`，`solidTint/snapshotTint/liveTint/plateTint` 共用该 RGB 与 alpha，消除跨路径深浅不一；`light/forceWhiteText` 排除 C 奶油预设避免黑字被钉白。`StylePlateDrawable` 样式预览改用 `plateTint/strokeColor(styleOverride)`，渐变缓存 key 补齐上下颜色；`MainActivity` 预览文字按 `light(styleOverride)` 选黑/白字。拆窗 `RowWindowCore.refreshBackground()` 与 `show()` 对齐：玻璃开时仅窗背景 `windowPill`、行背景置空，禁止窗+行双层快照玻璃叠色。
   **浅底翻色机制**：新增 `registerToneBackground` / `registerToneAware` / `paintToneBackgrounds`，`applyTextContrast` 判定明暗后同步刷新子孙图标圆底、进度条轨道、圆钮、回复 chip、头像占位；`ControlPanelView`、`RowContent.capsuleIcon`、`ExtraCapsuleRows`、`HostBigRowFactory`、`MediaIslandView`、`InboxPanelView`、`AppRowPanel` 的固定白底全部接入。唱片花盘 `FlowerView` 属独立视觉，保持原设计不随浅底翻色（例外）。
2. **手势/退场统一**：左右横滑、上滑一律原地淡出，不接右出动画；右出 `rowSwipeOut` 只保留给整组自动收起。App 拆窗行横滑走 `RowWindowCore.fadeOut`（保持 x 原位、窗口 alpha 230ms 淡出）；宿主大胶囊 `HostRowWindow.startFadeExit` 原地淡出（`finishGestureExit` 兜底同步改为淡出），`HostBigGesture` 横滑不再 `row.animate().alpha(0)` 与 root 混用；控制面板 `hide()` 整窗原地淡出；小面板列滑删除/清空、应用行横滑删除均原地淡出；主窗单行淡出 `fadeRowOutInPlace` 统一拆窗/独占主窗/共窗三种来源，独占主窗用 `params.alpha / windowBaseAlpha` 避免 30% 场景二次相乘。
3. **碰撞/让位统一**：行距恒为 `CapsuleSwipe.ROW_GAP_DP = 6dp`（删除消息行 1dp 特例）；`DockBus.liveBigBottomPx` 改为 `registerLiveBig/unregisterLiveBig` 注册表遍历取最大 `visibleBottomPx()`；`IslandOverlayService.computeHostPanelY()` 宿主大胶囊 stale ack（>500ms）双向采用记录底 +8dp；`InboxPanelView.panelY()` 改为 live 优先、记录兜底并加 `LiveReserve` 地板，与宿主面板公式统一。
4. **守护行为定稿**：横屏/全屏视频守护期间花与胶囊盒常隐，不再因状态栏下拉/通知面板临时显示；服务不再启动 `StatusBarProbe`（源码保留供诊断查看），看门狗 `allowShow = !GameGuard.isSuppressed()`。视频守护期间新消息大胶囊按 30% 颜色弹出且可点击：App 路径 `sceneDim()/syncSceneAlpha` 同步 `windowBaseAlpha` 与拆窗 `setBaseAlpha`；宿主注入路径 `HostBigSnapshot/HostBigMirror.Model/IslandBridge` 增 `dim` 透传，`HostRowWindow.setDim(true)` 将窗口 alpha 置 0.30f（不加 NOT_TOUCHABLE，保持可点）。游戏守护（非视频）维持不弹。
5. **清理死代码/旧代码**：删除 `MediaIslandView` 无引用函数与常量（`showCachedOrSession/fadeWindowAlpha/applyMirrorToSplitWindows/updateDownload/updateNav/isNavShowing/startMessageTimer/startSplitXSync/fadeOutCapsule/isPointOnRow/isPointOnMessageRow/flyRowOutScreen/expandIfCollapsed/markDismissed/flyRowOut/dismissThreshold/swipeOut/fadeOutUp/SINGLE_WINDOW` 等），`CapsuleSwipe` 删除仅其引用的 `H_DISMISS_* / H_EXIT_FRACTION`，`InboxPanelView` 删除 `syncRowRegionsNow/reflowHostRows/refreshHostRows/hasHostRows/showConversations/showMessages/shredPill/finishRowShred`，`CapsuleRowWindow` 删除 `enterCurve/exitCurve/windowX/swipeOut`，`GlassStyle` 删除 `densityAlpha/luminance/tintAlpha/panelLiveTint/windowBlurOutline/rowPill` 与不可达 blur 分支，`AppRowPanel` 清理旧右出调用；`BuildTag.DIAG_BUILD = "dev-992"`。


### 19.146 dev-993：API 行窗快照“闪一下就没”与限流退避修复 + 封面 Icon 崩溃兜底

**背景**：dev-992 用户反馈 API 行窗下快照闪一下就没了、不折射，诊断显示 `错=窗限流(窗 1079x2398)`、快照年龄 12s、帧源无障碍；同时诊断附带的旧崩溃文件为 `ClassCastException: Icon cannot be cast to Bitmap`（`MediaIslandView.renderFromSession` 读取 MediaMetadata 封面）。
**改动**：
1. **窗截屏限流退避**：`LiveWindowA11yService` 取消“窗模式成功一次就清 `fastBlocked` 回 85ms”的振荡；窗截图被系统报 error 3 后锁慢档并按 340→680→1360→2000ms 翻倍，直到超过系统限流窗口；无障碍服务重连时复位。`requestShot` 慢档统一用 `slowGapMs`（整屏限流同样翻倍退避）。
2. **静止背景保留最后干净帧**：`GlassSnapshot.bitmapUsable()`：2 秒内新鲜帧直接用；背景已静止（`sceneStill()`，无无障碍事件/帧间运动）时放宽到 30 秒，避免系统截屏暂时拿不到新帧时 2 秒后把快照判空导致折射消失；背景在动时仍只认 2 秒帧。`GlassPillDrawable` 改用 `bitmapUsable()`。
3. **封面安全读取**：`NowArt.metaBitmap(context, meta, key)` 先无类型读 `MediaMetadata` 底层 Bundle 并区分 Bitmap/Icon（Icon 转缩略 Bitmap），失败再 try/catch 调 `getBitmap`；`MediaIslandView.artFrom`、`LiveMediaCapsule.sync`、`NowArt.pullFromSystem` 全部改走该入口，避免 Android 16 应用把 Icon 塞进封面键时 `checkcast Bitmap` 崩溃。
4. `BuildTag.DIAG_BUILD = "dev-993"`。


### 19.147 dev-994：无障碍快照节拍澄清——85ms 仅限钩子生效快档

**背景**：用户质疑“无障碍读取快照按 85 读取？”。核查：85ms 是 dev-892 给 system_server 解除 333ms 截屏限流钩子生效后的窗口快照快档；LSPosed 不可用时钩子不生效，但旧代码仍会先试拍一次 85ms，必然吃一次 `窗限流`。
**改动**：`LiveWindowA11yService.requestShot()` 仅当 `canWin && GlassSnapshot.stripFresh(3_000L)`（system_server 条带在流，证明钩子生效）才使用 85ms 快档；否则无障碍直接使用 `slowGapMs`（初始 340ms，遇 error 3 按 680→1360→2000ms 退避）。`BuildTag.DIAG_BUILD = "dev-994"`。


### 19.148 dev-995：无障碍快照节拍对齐 333ms 系统限流

**背景**：用户指出 Android 无障碍截屏限流是 333ms（约 3fps）；dev-993 误按“Flyme 1 秒限流”把失败退避做成 340→680→1360→2000ms，偶发一次时序抖动会长期降帧。dev-994 诊断 94 张无错，证实 340ms 节拍可用。
**改动**：
1. `LiveWindowA11yService` 无钩子慢档起步 360ms（比 333ms 留 27ms 余量）；窗模式遇 error 3 先小幅退到 500ms，仍失败再每次 +100ms、上限 1000ms；连续 3 次窗口截图成功后回到 360ms。
2. 85ms 快档仍仅在 `canWin && GlassSnapshot.stripFresh(3_000L)`（system_server 钩子条带在流）时启用；`onServiceConnected` 重置 360ms / `fastBlocked=false` / 连续计数。
3. 修正代码注释，不再写“Flyme 1 秒窗截屏限流”。`BuildTag.DIAG_BUILD = "dev-995"`。


### 19.149 dev-996：桌面快照识别第三方桌面（Niagara）+ HOME 包可见性

**背景**：dev-995 桌面截图反馈小面板玻璃呈均匀绿色磨砂、无桌面折射。诊断：`截屏=开 共1401张(窗 1080x2400)`（lastGrabMode 是 `窗` 而非 `桌窗`），窗口表 `ty1A[0,0][1080,2400]«Niagara Launcher»`（包名 `bitpit.launcher`）；Manifest `<queries>` 只声明了 LAUNCHER intent，Android 11+ 包可见性下 `queryIntentActivities(HOME)` 看不到第三方桌面，`isHomePackage()` 返回 false，于是把桌面当普通应用窗 `takeScreenshotOfWindow`，壁纸层透明缺失，`homeBase`（整屏底图）也无法建立，玻璃只剩实时模糊 + 底色，看起来“桌面快照不行了”。
**改动**：
1. `AndroidManifest.xml` `<queries>` 增加 `ACTION_MAIN + CATEGORY_HOME` intent，允许查询所有桌面 launcher。
2. `LiveWindowA11yService.isHomePackage()` 依次检查 `resolveActivity(MATCH_DEFAULT_ONLY)`、`queryIntentActivities(MATCH_DEFAULT_ONLY)`、`queryIntentActivities(0)`，并保留包名含 `launcher`/`.home` 的兜底识别；识别为桌面后首帧整屏存 `homeBase`，后续走 `桌窗` 叠加桌面底图，桌面快照恢复完整壁纸+图标且不含胶囊。
3. 修正 `requestShot` 注释为 360ms 慢档；`BuildTag.DIAG_BUILD = "dev-996"`。


### 19.150 dev-997：桌面识别改用窗口收集时标题+桌面应用名兜底

**现象**：dev-996 诊断（09:09）仍显示 `截屏=开 共75张(窗 1080x2400)`、`背景=动`，桌面没有快照。窗口史明确有 `ty1A[0,0][1080,2400]«Niagara Launcher»·满屏`，但 `appWindowPkg = w.root?.packageName` 在 Android 16 上取不到（为空），`isHomePackage("")` 直接 false，仍把 Niagara 桌面窗按普通应用窗截图，壁纸层透明 → 无桌面底图。
**改动**：
1. `collectAppWindow()` 收集时同时保存 `appWindowTitle`（`w.title`）并立即计算 `appWindowIsHome`；`isHomeWindow(pkg, title)` 三路识别：HOME 查询结果包名（已声明 HOME query）/包名含 launcher/.home/窗口标题含 launcher·桌面/等于任一桌面应用名（`getApplicationLabel`）。
2. `grab()` 用 `A11yWindows.appWindowIsHome` 为主、`isHomePackage(appWindowPkg)` 兜底；识别为桌面后走 `桌窗` + `homeBase`。
3. 诊断行追加 `前景=包名/标题/home=布尔` 便于确认；`BuildTag.DIAG_BUILD = "dev-997"`。

### 19.151 dev-998：桌面快照诊断增强（抓帧史 + 底图/末帧摘要）

**背景**：dev-997 报告是在 App 内导出的，`前景=气泡胶囊/home=false`、`(窗 1080x2400)` 只是导出时的实时值，会覆盖桌面上那几次抓帧的 `lastGrabMode`，无法判断桌面是否已走 `桌窗`、`homeBase` 是否存上。仅加观测，不改任何抓帧/渲染口径。
**改动**：
1. `GlassSnapshot.lastFinishDiag`：每帧收尾记录 源尺寸/模式(桌窗·窗·整屏)/是否用底图/是否存底/是否停稳/序号是否一致/抹除矩形数。
2. `LiveWindowA11yService` 增加 12 条环形 `抓帧史`：每次 grab 的判定（桌/底/重建/窗/前景包名标题）与每次成功/失败结果（含底图有无、末帧摘要）。
3. 诊断「帧源」行追加 `底图=有/无 ｜ 末帧=…`，下一行输出 `抓帧史：…`；`BuildTag.DIAG_BUILD = "dev-998"`。


### 19.152 dev-999：非 root 恢复整屏无障碍快照（整屏 + punchOut，不再依赖桌面窗识别）

**背景**：dev-896 反汇编确认其桌面快照走的是 `takeScreenshotOfWindow(launcher)` + `homeBase`（`桌窗`），依赖 `isHomePackage()` 当时能认出桌面；非 root 且默认桌面为 Niagara 时该识别不可靠，桌面只剩透明壁纸层窗口帧，玻璃呈均匀底色。用户确认先在非 root 下恢复 dev-884 公开 API 时期的整屏无障碍快照口径试验。
**改动**：
1. `LiveWindowA11yService.grab()` 仅当 `GlassSnapshot.stripFresh(3_000L)`（root/条带钩子生效）时才允许 `takeScreenshotOfWindow`（应用窗/桌窗+homeBase）；否则跳过窗口帧分支，统一 `takeScreenshot` 整屏 + 发起截屏时刻 `captureObscurerRects()` 做 `punchOut`。
2. 保留 `homePkg` 判定及整屏帧的 `saveHomeBase`（若认出桌面仍存底图），root 条带路径、dev-998 诊断、360ms 慢档节拍均不变。
3. 抓帧史选择行增加 `条带=真/假`；`BuildTag.DIAG_BUILD = "dev-999"`。


### 19.153 dev-1000：静止桌面快照不过期 + 桌面低频补拍

**背景**：dev-999 已恢复非 root 整屏桌面快照（12:29:55.838 `成 整屏(存桌面底图) 底图=有`）；但 `bitmapUsable` 对静止背景仍按 30 秒丢弃，且静止后 `needsFrames()` 停拍，桌面停留稍久玻璃会退回纯色兜底。
**改动**：
1. `GlassSnapshot` 记录 `lastFrameDesktop`（`saveHomeBase || homeLayer`），并在 `finish()` 发布帧时更新。
2. `bitmapUsable()`：`sceneStill()` 为真且 `lastFrameDesktop` 时不再按 30 秒过期；背景动时仍只认 2 秒新鲜帧，非桌面静止帧仍按原 30 秒。
3. `needsFrames()`：桌面静止且胶囊窗仍在屏时，`now - bitmapAt >= 3000ms` 触发一次低频补拍；drawing/wake 路径不变。
4. `BuildTag.DIAG_BUILD = "dev-1000"`。


### 19.154 dev-1001：非 root 只抓桌面壁纸作为折射，不再持续抓帧

**背景**：用户指出非 root 不需要持续追 300ms 级系统抓帧延时，且整屏抓 App 画面/自身胶囊会让折射条带变脏；改为非 root 只抓桌面干净壁纸帧作为折射底图，其他场景不抓帧、不用快照折射。
**改动**：
1. `GlassSnapshot` 增加 `desktopForeground` / `desktopDirty`；`A11yWindows.collectAppWindow()` 同步前景桌面状态，切离桌面立即清 `lastFrameDesktop`，进入桌面/桌面内容事件时标脏并立即 `requestShot()`。
2. `needsFrames()`：非 root/无条带时只有 `desktopForeground && (!lastFrameDesktop || desktopDirty)` 才返回 true；抓到一帧即停，删除 dev-1000 的 3 秒低保与旧的 drawing/wake 连续抓帧路径（root 条带路径由 `stripFresh(3000)` 继续直通）。
3. `grab()`：无条带且 `!homePkg` 直接跳过不截屏；桌面未停稳（`motionSettled=false`）先等稳再抓，保证壁纸帧无胶囊残影。
4. `bitmapUsable()`：无条带时只认 `desktopForeground && lastFrameDesktop`，离开桌面即失效（App 内不吃快照折射），桌面壁纸帧不按 30 秒过期。
5. 节拍/权限不变：非 root 仍整屏 `takeScreenshot` + 请求时刻 `punchOut`；`BuildTag.DIAG_BUILD = "dev-1001"`。


### 19.155 dev-1002：非 root 直读系统桌面壁纸做折射（不用整屏截图）

**现象**：dev-1001 桌面整屏截图后 `punchOut` 把自身胶囊所在的整块矩形填成边框均值色；胶囊折射采样的正是这块被抹掉的区域，因此条带里没有桌面壁纸、只剩纯色补丁。
**改动**：
1. `LiveWindowA11yService.grab()` 非 root/无条带且桌面时，不再调用 `takeScreenshot`，改为后台线程 `WallpaperManager.getDrawable(FLAG_SYSTEM)` 读取系统桌面壁纸，按屏幕宽高居中裁切到 `1080x2400`，`publishA11y(..., sourceTag="桌面壁纸", rectsOverride=空, desktopFrame=true, cleanFrame=true)`；不再 punchOut，壁纸像素完整保留。
2. 读取失败时才回退整屏无障碍截图（等胶囊停稳后抓，`saveHomeBase=true`），并在抓帧史记录 `壁纸读取失败→整屏兜底`。
3. `GlassSnapshot.finish()` 支持 `desktopFrame`：`cleanFrame=true`（让桌面壁纸帧走 `fullBand`），末帧模式显示 `模=桌壁`；`lastFrameDesktop` 照旧只在 `desktopForeground` 时有效。
4. 桌面壁纸读取不再受 300ms 系统抓帧限流；离开桌面仍立即失效、App 内不用快照折射。`BuildTag.DIAG_BUILD = "dev-1002"`。


### 19.156 dev-1003：Android 14+ 壁纸直读需所有文件访问权限 + 权限入口

**背景**：dev-1002 诊断显示 4 次全部 `壁纸读取失败→整屏兜底`，仍回到 `整屏(存桌面底图)`（帧源=无障碍）。Android 13 起 `WallpaperManager.getDrawable()` 不能直接读真实壁纸，Android 14+ 无 `MANAGE_EXTERNAL_STORAGE` 会抛 `SecurityException`。
**改动**：
1. Manifest 增加 `android.permission.MANAGE_EXTERNAL_STORAGE`（`tools:ignore="ScopedStorage"`）。
2. `loadDesktopWallpaperBitmap()` 在 `Environment.isExternalStorageManager()` 未授权时直接 `throw IllegalStateException("未授予所有文件访问权限")`；抓帧史记录失败原因（异常类名+消息），避免只剩笼统“壁纸读取失败”。
3. 设置首页顶部状态卡增加「所有文件访问权限」入口：未开启显示说明，点击跳 `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`（兜底 `ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION`）。
4. 授权后仍走 `WallpaperManager.getDrawable(FLAG_SYSTEM)` 直读壁纸，无整屏截图、无 300ms 限流；未授权继续整屏兜底。`BuildTag.DIAG_BUILD = "dev-1003"`。


### 19.157 dev-1004：桌面壁纸帧改为完整屏幕尺寸

dev-1003 实测成功读到壁纸（`帧源=桌面壁纸`、`模=桌壁`、`源=1080x2247`），但 `resources.displayMetrics` 在该机不含系统栏，输出 1080x2247 与整屏坐标 1080x2400 不一致。改为优先用 `WindowManager.maximumWindowMetrics.bounds`（1080x2400）建壁纸 Bitmap，保持居中裁切铺满。`BuildTag=dev-1004`。


### 19.158 dev-1005：非 root 停用抓屏；壁纸快照全场景折射 + 字色；开关「折射桌面壁纸」

**口径（经用户确认）**：非 root 下不再做任何 `takeScreenshot`（含原来的 tone 字色补拍）；桌面壁纸快照统一作为桌面/App/设置页的折射源，同时也是字色明暗的采样源。
**改动**：
1. `GlassSnapshot` 增加 `wallpaperFrame` / `wallpaperDirty` / `wallpaperFailUntil`：壁纸帧不随前景应用切换失效、不按 2s/30s 过期；`needsFrames()`/`wallpaperNeeded()` 只在开关开且壁纸未加载/脏时返回 true；`bitmapUsable()`、`toneFrame()` 放行常驻壁纸帧。
2. `LiveWindowA11yService.grab()`：无条带分支不再判断是否桌面、不再回退整屏截图；任意前景统一读 `WallpaperManager` 壁纸并 `publishA11y(desktopFrame=true, cleanFrame=true)`；失败记 `壁纸读取失败→无折射（非root不抓屏）`，15s 退避重试。读壁纸成功时顺带按壁纸采样 `ToneSignal.setShot` 并推宿主。
3. `ToneSignal`：非 root（无 su 且无条带）进入壁纸字色模式：`requestToneShot()` 直接拒绝，`wantShot()` 恒 false，`current()` 不再吃状态栏明暗信号；`shotLight` 常驻不过期；诊断显示 `取=壁纸 / 截图=关(非root跟壁纸)`。
4. 设置页「背景快照（截屏取样）」改为「折射桌面壁纸」（复用 `KEY_SNAPSHOT`）：开=启用壁纸快照；关=清快照、清字色信号。切换时清空 `ToneSignal` 并重刷字色/材质。
5. `onAccessibilityEvent` 不再因桌面内容变化重读壁纸；`onConfigurationChanged` 与 `WallpaperManager.OnColorsChangedListener` 触发重读。root 条带路径不变。`BuildTag=dev-1005`。


### 19.159 dev-1006：App 侧游戏守护自判（无限接近失败修复 QQ 飞车全屏仍显示胶囊）

**现象**：dev-1005 诊断中用户所在 QQ 飞车（com.tencent.tmgp.speedmobile，内置名单+白名单）全屏横屏时胶囊仍显示；宿主 SystemUI 仍是旧 dev-962，宿主 `游戏守护` 最近列表只有 App/launcher/lsposed，没有 QQ 包名，`getRunningTasks(1)` 没抓到游戏前台，而 App 侧 `GameGuard` 只有视频自判 `appVideo`、没有游戏自判，最终 `isSuppressed=false`。
**改动**：
1. `GameGuard` 增加 `appGame`/`appGameExitAt` 与 `evaluateAppGame(context, now, pkg, cls, unknownFullscreenLandscape)`：包名命中白名单/名单/分类/引擎 → 隐藏；横屏且满屏应用窗拿不到包名/标题（`A11yWindows.appWindowId>0 && appWindowPkg.isEmpty() && appWindowTitle.isEmpty()`）也兜底按游戏隐藏；进入立即、退出 1.6s 防抖；`isSuppressed()`、`diag()` 纳入 `App自判游戏`。
2. `LiveWindowA11yService` 在无障碍 `TYPE_WINDOW_STATE_CHANGED` 记录非自身/非系统 UI 的前景包名与类名（`A11yWindows.lastEventPkg/lastEventCls/lastEventAt`）。
3. `IslandOverlayService.appGuardTick()`（1s 一次）同步 `IslandPrefs.gameWhitelistAll(this)` 到 `GameGuard`，取窗口包名/无障碍事件包名调用 `evaluateAppGame`；进入/退出走原有整套收起/恢复链路。`BuildTag=dev-1006`。


### 19.160 dev-1007：胶囊拖动跟手 VSYNC 合并 + 热路径分配削减（非 root，无观感变化）

**目标（经用户确认先做第一步）**：不改现有交互/动画口径，只降低拖动时主线程 relayout 与玻璃重绘负担，提高跟手帧率。第二步（SurfaceControl 直接移动窗口 Surface）暂不做。
**改动**：
1. 新增 `VsyncCoalescer`：用 `Choreographer` 按屏幕 VSYNC 合并跟手更新，`schedule` 只保留最新一帧动作，`flush` 用于松手/回弹前提交最后一帧，`cancel` 用于新按下/收起时丢弃；附带 `scheduledCount/appliedCount/maxIntervalMs` 统计。
2. `MediaIslandView` 大胶囊面板触摸拖动（横向独占窗跟手、上/下滑、共窗行上滑）改用 `VsyncCoalescer`，一帧最多提交一次 `relayout`/玻璃重绘；拆窗行上的整组下划 `dragBigGroup` 同样按 VSYNC 合并，同帧统一挪主窗+拆窗+小面板。松手/主指针抬起前先 `flush`。
3. `CapsuleRowWindow` 拆窗行自身上下/横滑跟手改用 `VsyncCoalescer`；`offsetY`/`moveTo` 去掉重复的第二次 `invalidateRowGlass()`，`moveToAnimated`/`retryMoveY` 去掉 `invalidateRowGlass()` 后重复的 `row?.invalidate()` 与 y 没变时的空写。
4. `AppRowPanel` 小面板整组纵向跟手改用 `VsyncCoalescer`，一帧最多更新每行窗一次；`hide`/`forceHide`/新按下取消待执行帧。
5. 热路径减负：`GlassStyle.gpuParams()` 缓存解析结果（宿主侧随 `hostGpuRaw` 变化失效，App 侧 64ms 短缓存）；`GlassGpu.draw()` 改用 `setFloatUniform` 基础类型重载去掉每帧 `floatArrayOf`，诊断串 `lastUniforms/lastRowUniforms` 最多每 200ms 拼一次；`GlassPillDrawable.draw()` 自绘矩形 `noteSelfRect` 仅在变化时写，矩形签名改用整数比较，`recent` 诊断记录改为尺寸/来源/缺图变化或 1s 节拍；`GlassSnapshot.noteSelfRect()` 原地复用 `longArray` 不再每帧分配；`GlassPillDrawable.screenPos()` 一帧只取一次并复用数组，`HostRowWindow.applyBackdrop()` 的 `posProvider` 也复用坐标数组。
6. 拖动结束写一条 `PERF` 诊断事件（`大胶囊拖动` / `拆窗拖动` / `小面板拖动`：触点、提交帧、最大帧隔），便于真机核对合并效果。`BuildTag=dev-1007`。


### 19.161 dev-1008：修复拆窗行整组下划松手后小面板停在下方不回位

**现象**：dev-1007 拖动大胶囊（拆窗行）带小面板一起下拉，松手后大胶囊正常回弹，小面板停在下方不回位。
**根因**：`CapsuleRowWindow` 的 UP 先调 `DockBus.panelGroupRelease` 启动小面板回弹，随后才走到 `onGroupDragEnd → MediaIslandView.endBigGroupDrag` 里 `bigGroupDragCoalescer.flush()`；若最后一帧下划位移被 VSYNC 合并还没提交，flush 会在这时补调 `panelGroupDrag(offset)`，把刚启动的回弹动画 cancel 掉并把小面板重新挪到最新偏移，后面没有第二次 release，于是小面板停在下方。
**改动**：
1. `MediaIslandView.endBigGroupDrag()` 在 `bigGroupDragCoalescer.flush()` 之后再次调用 `DockBus.panelGroupRelease`，确保合并的最后一帧偏移先落到小面板、再统一进入回弹。
2. `AppRowPanel.releaseRows()` 增加 `SPRING 小面板｜外部拖动松手回弹 offset=...px` 诊断事件，便于核对释放链路。`BuildTag=dev-1008`。


### 19.162 dev-1009：新消息大胶囊入场掉帧优化（去掉双动画抢窗 + 行窗热路径减负）

**现象**：点开胶囊盒弹出 1 个音乐大胶囊 + 3 个应用小胶囊后，新消息到达、消息大胶囊左入（用户称“右入”）时帧率明显下降很多。
**根因**：
1. 一行一窗模式（`SPLIT_ALL && !mirrorMode`）下，`MediaIslandView.showMessage()` 先 `reconcileSplitSlots()`，`attachSlot()` 已让新消息的 `CapsuleRowWindow` 走 `RowMotion.enter` 整窗左入 260ms；紧接着 `animateMessageRowIn()` 又对同一行起了一条 `rowEnter`（延迟 90ms，`rowWindowSync` 调 `splitWin.follow`）。两条 ValueAnimator 每帧同时改同一扇窗的 `x/alpha`，每个 VSYNC 写两遍 WindowManager、重绘两遍玻璃，且 90ms 后 `follow` 还会把窗拽回起点，掉帧叠加观感抽动。
2. 每帧 `invalidateRowGlass()` 同时 invalidate `decorView`、`host/container`、`row`，让整行文字/图标也逐帧重录显示列表；新消息入场同时还有 3 扇小胶囊行窗下移让位，4 扇窗一起放大这部分开销。
3. `GlassPillDrawable.drawCylinderGlass()` 每帧 `new RectF` 两枚，动画期间增加 GC 压力。
**改动**：
1. `MediaIslandView.animateMessageRowIn()`：若 `messageRow` 已挂进拆窗（`splitSlots` 对应 `win != null`），直接跳过行级左入并记 `ENTRY 消息行｜已有拆窗入场，跳过行级左入`，由 `CapsuleRowWindow` 的单条动画负责；主窗/单窗模式下行为不变。
2. `RowMotion.enter()` 增加可选 `onPerf(frames, elapsedMs, maxGapMs, canceled)` 帧耗时统计；`CapsuleRowWindow.enterIn()` 接上并写 `PERF 大胶囊入场｜CapsuleRowWindow｜行=… 帧=… 时长=…ms 最大帧隔=…ms 平均=…ms`，便于真机核对新消息入场帧率。
3. `RowWindowCore.invalidateRowGlass()` 与 `AppRowPanel.RowWindow.invalidateRowGlass()` 优先只 invalidate 窗口 `decorView`（玻璃画在窗口背景上），取不到时才退回子层重绘，去掉逐帧重录静态文字/图标。
4. `GlassPillDrawable.drawCylinderGlass()` 的顶部/底部高光 RectF 改为复用字段 `cylTopRect/cylBotRect`，不再每帧 new。`BuildTag=dev-1009`。


### 19.163 dev-1010：修复拆窗残留行被误铺行级玻璃（音乐胶囊变纯底色）

**现象**：点开胶囊盒（1 音乐大胶囊 + 3 应用小胶囊）后依次上划小胶囊，再处理新消息大胶囊，屏幕上只剩音乐大胶囊时，它变成一块近乎不透明的纯底色（如截图中的实心紫色），失去通透/折射观感。
**根因**：一行一窗模式下，`detachSlot()`（新消息行被上划/自动收起时摘掉其 `CapsuleRowWindow`）末尾会无条件调用 `refreshRowMaterials()`，对 `musicBlock` 等所有行调用 `applyCapsuleBackground()`。此时音乐行仍住在自己的 `CapsuleRowWindow` 里、窗背景已画整枚玻璃；`applyCapsuleBackground()` 又给 `musicBlock` 铺了一层行级 `GlassPillDrawable`。两层同色 tint 叠加后透过率从单层约 35% 掉到约 12%，看起来就是「纯底色」。
**改动**：`MediaIslandView` 新增 `splitOwnedRow(view)`；`applyCapsuleBackground()` 发现该行正由拆窗承载时不再铺垫行级玻璃——玻璃开时清掉残留 `view.background`（原来非空则写 `GLASS 拆窗行材质｜行在独立窗：清掉行级背景（防双层叠色）`），玻璃关时与大行窗一致只给行级薄底；文字对比度仍照常刷新。`BuildTag=dev-1010`。


### 19.164 dev-1011：右出大小胶囊时序对齐（不改动效参数）

**审计结论**：
- **位移与曲线一致**：大胶囊行窗 `CapsuleRowWindow.exitRight()` 与小面板行窗 `AppRowPanel.RowWindow.exitRight()` 都走 `RowMotion.exit`：`EXIT_MS=230ms`、线性位移、`exitAlpha`（前 30% 不淡）；两者 `gravity=TOP|CENTER_HORIZONTAL`、`lp.x=0`，都从 0 飞到 `screenWidth`（1080px 偏移，屏幕上的左缘从 100 到 1180，位移完全一致）。
- **跳跃检查**：正常计时到点路径中，小面板和大胶囊都从静止位 `x=0` 起飞，无首帧回跳；但 `CapsuleRowWindow.exitRight()` 未像小面板行窗那样先取消在跑的 `enter/move/up` 动画，极端时序下存在两条动画同写一窗 x/alpha 的风险。
- **发现的时序不一致**：小面板 `AppRowPanel.hide()` 仍按 `DockBus.bigCapsuleAbove ? CASCADE_STAGGER_MS(90ms) : 0` 固定延迟；宿主路径已按「最后一颗大胶囊起跑 + `PANEL_EXIT_GAP_MS=60ms`」计算。结果是 1 颗大胶囊时小面板晚 30ms（90 vs 60），3 颗大胶囊时小面板在 90ms 就起跑、早于最后一颗大胶囊（120ms）。

**改动**：
1. `AppRowPanel.hide()` 改用 `CapsuleCountdown.autoExitRowsForPanel` 计算 `baseExit = (exitRows - 1) * EXIT_STEP_MS(60) + PANEL_EXIT_GAP_MS(60)`；与宿主 `requestHostPanelHide` 同一口径。`exitRows=0`（大面板已不在/手动收小面板）仍为 0 立即起跑。行间仍按 `EXIT_STEP_MS=60ms` 错峰。
2. `AppRowPanel.hide()` 增加 `API 小面板｜右出时序 行数=… 大胶囊退出=… 首行延迟=…ms 步进=60ms` 诊断事件，便于真机核对。
3. `CapsuleRowWindow.exitRight()` 起飞前取消残留的 `enterAnimator/moveAnimator/upAnimator`，与小面板行窗对齐，防止极端时序下旧动画改 x/alpha 造成跳跃。`BuildTag=dev-1011`。


### 19.165 dev-1012：修复大面板收起时提前摘小胶囊行窗（小胶囊只右出一颗）

**现象**：dev-1011 慢放里，大面板带小胶囊一起自动收起时，小胶囊看起来只有最前一颗在右出，后面几颗中途直接消失（用户反馈“小胶囊右出时都是单颗右出”；只有小面板、无大面板时则能看到整列有序右出）。
**根因**：00:30:13 诊断显示：`.326/.327` 大胶囊 3 行按 0/60/120ms 右出，同时小面板 4 行按 `首行延迟=180ms 步进=60ms` 起跑（行窗实际起跑 180/240/300/360ms，结束 410/470/530/590ms 相对各自 hide 时刻）；但 `.691` 大面板 `HIDE` 后经 `DockBus.onBigPanelClosed → closeSmallCarriers("大面板收起")`，`.715` 再进小承载统一收起，`AppRowPanel.hide()` 因 `visible=false && items.isEmpty()` 幂等早退（这是对的），紧接着 `.729` 的 `RowWindowRegistry.dismissRoles(setOf("SMALL_ROW","INJECT_PANEL"))` 却把 4 扇 `SMALL_ROW/APP_API` 行窗当场 `dismiss()`（会 cancel `backAnimator` 并摘窗）：此时第 1 行只飞了 222/230ms、第 2~4 行分别只飞了约 70%/44%/18%，被硬摘掉。只有无大面板联动时，`AppRowPanel.hide()` 自己的 `last` 定时器才会等到全部右出跑完。
**改动**：
1. `IslandOverlayService.closeSmallCarriers()`：非强制收起时不再 `dismissRoles("SMALL_ROW")`，只清 `INJECT_PANEL` 兜底；`SMALL_ROW/APP_API` 行窗继续由 `AppRowPanel.hide()` 的逐行 `exitRight`（`onEnd=dismiss`）与 `last` 兜底定时器收尾。`force=true`（测试清空/强制收起）仍连带清退全部 `SMALL_ROW` + `INJECT_PANEL`。
2. 非强制收起时若仍有 `SMALL_ROW/APP_API` 在退场，记诊断 `WAIT 小胶囊｜CapsuleLifecycle｜App 行窗退场中，保留 N 扇等各自右出收尾`，便于真机核对不再提前摘窗。
3. 不改任何动效参数与起步延迟公式，仅修复生命周期清理时序。`BuildTag=dev-1012`。


### 19.166 dev-1013：补全胶囊左入/右出帧率诊断（大胶囊 + 小面板，入场 + 退场）

**背景**：dev-1009 只有大胶囊拆窗入场的 `PERF 大胶囊入场`（帧数/时长/最大帧隔/平均）；大胶囊退场、小面板入场和退场都没有帧率采样，无法用诊断直接回答左入右出是否掉帧。
**改动**：
1. `RowMotion.enter()/exit()` 统一采集动画回调帧数、首末帧跨度、最大帧隔、是否取消；`exit()` 新增可选 `onPerf` 回调，与入场同一统计口径。新增 `RowMotion.frameRateText()` 输出 `(帧数-1)*1000/实际跨度` 的 fps。
2. `CapsuleRowWindow`：大胶囊入场 `PERF 大胶囊入场｜CapsuleRowWindow` 追加 `帧率=…fps`；大胶囊拆窗右出新增 `PERF 大胶囊退场｜CapsuleRowWindow｜行=… 延迟=…ms 帧=… 时长=…ms 最大帧隔=…ms 平均=…ms 帧率=…fps`（被取消标 `取消=是`）。
3. `AppRowPanel.RowWindow`：小面板行入场（整窗/普通两条路径共用）新增 `PERF 小面板入场｜RowWindow｜行=… 延迟=…ms …`；小面板行右出新增 `PERF 小面板退场｜RowWindow｜行=… 延迟=…ms …`。
4. 仅增加诊断埋点，不改任何时长/曲线/位移参数。`BuildTag=dev-1013`。


### 19.167 dev-1014：小面板新行窗先停屏外再挂窗（修第一个小胶囊落点闪一下）

**现象**：用户反馈展开小面板时第一个小胶囊会闪一下；dev-1013 07:33 诊断里小面板行窗已有完整的左入/右出窗口位置记录（`.14` 已有人在空中 `[-176,918]`），但在屏小胶囊的 ENTRY/PERF 已滚出 24 条最近链路，不能仅凭日志区分最后一帧闪现还是收起闪。
**根因**：`AppRowPanel.rebuild()` 新建行窗时先用 `makeParams(y)`（`x=0, alpha=1`）调 `win.add()` → `Dialog.show()`，之后才在 `enterIn()/startEnter()` 里把 `lp.x` 拨到屏外、`alpha` 置 0 并 `update()`。虽然都在同一主线程调用栈内，但初始 LayoutParams 就是落点全不透明；在 Flyme 上首扇窗的后续 `update()` 若未在首次合成前生效，就会在落点先亮一帧，符合“第一个小胶囊闪一下”的观察。第 2 扇起同帧内挂窗，且第一扇先建先合成，所以最上面那扇最容易中。
**改动**：
1. `AppRowPanel.rebuild()` 新建行时，若动画开启，直接构造 `initialLp`：初始 `x = -(窗宽 + ENTER_FROM_GAP_DP)`、`alpha = 0f`，再交给 `RowWindow` 调 `win.add()`；保证 `Dialog.show()` 的初始窗口属性就在屏外且全透明，不再依赖 show 后的 `enterIn` 补写。
2. `CapsuleAnimator.ENABLED=false` 时不预停屏外，保持立即到位。
3. 不改任何时长、曲线、错峰延迟和入场/退场时序。`BuildTag=dev-1014`。


### 19.168 dev-1015：胶囊入场/退场帧率诊断常驻保存

**背景**：dev-1013 的 `PERF` 事件仍走 `tap_diag_timeline` 160 条环形缓冲，诊断页只显示本进程最近 24 条；展开/收起后再去导出诊断，帧率行很容易被窗口/触摸/命令日志冲掉。
**改动**（经用户确认，仅新增诊断存储口径，不改动画/动效参数）：
1. `IslandTapDiag` 新增独立 SharedPreferences 键 `tap_diag_perf_snapshot`，固定四个槽位：`大胶囊入场`、`大胶囊退场`、`小面板入场`、`小面板退场`，每类只保留最近一条。
2. `recordEvent()` 收到 `kind == "PERF"` 且 `target` 命中四类槽位时，在入环形缓冲之外同步覆盖写入对应槽位并 `apply()` 落盘；只在动画结束时写，不逐帧写。环形缓冲 160 条与诊断最近 24 条展示规则保持不变。
3. 诊断页「最近链路」下、`最近事件` 之前新增「帧率常驻：」段，按固定四类顺序显示时间与完整 `PERF` 详情；无记录显示「无」。
4. `clearEvents()` 清空链路时连带清空 `tap_diag_perf_snapshot`。
5. `BuildTag=dev-1015`。


### 19.169 dev-1016：修复行窗左入起点少算居中偏置导致的闪边、4+4 连拍上下排抢跑与延迟窗落点闪

**现象**：用户反馈三件事：① 测试台「4 大 + 4 小同拍 / 连拍」时胶囊有闪烁感且入场顺序乱（小胶囊和大胶囊成对同时飞）；② 下载胶囊在时第一个应用小胶囊会闪一下；③ 后台音乐暂停时点花，胶囊出来会闪烁。
**根因**：
1. **行窗左入起点少算居中偏置**：独立行窗使用 `gravity=TOP|CENTER_HORIZONTAL`，`lp.x` 是相对居中位置 `(屏宽-窗宽)/2` 的偏移。此前所有行窗起点都写 `-(窗宽 + 16dp)`，1080 屏、880 宽窗时 `x=-928`，实际屏幕左缘=`100-928=-828`、右缘=`52px`，窗口还有 52px 留在屏内；而 `CapsuleAnimator.enterAlpha(0)=0.18`，第一帧一上来就在屏幕左缘闪出一条 52px 玻璃边，随后才滑出屏。4 大 4 小同时入场时 8 扇行窗都闪这条边，看着就是整片闪烁；下载胶囊/暂停音乐场景下最上面的应用小胶囊同样中招。dev-1014 预停屏外沿用的也是这个少算居中偏置的公式，所以只隐藏了 alpha 首帧之外的落点问题。
2. **小面板在大胶囊已起跑时抢跑**：`AppRowPanel.RowWindow.enterIn` 只有 `EntryQueue.queued && !running && lead < ENTER_MS` 才停下等；测试台同拍时大胶囊已经 `running=true`，小面板传 `panelEntryDelayMs=0`，于是两排都按 0/90/180/270 成对起跑，诊断里大/小最后一行几乎同时落地（52.256 / 52.273）。
3. **带延迟的大胶囊拆窗先在落点亮着等**：`CapsuleRowWindow.enterIn(delayMs>0)` 延迟前未先停屏外 + alpha=0，且 `attachSlot` 在调用前还先 `setWindowX(finalX)`，会在落点先亮一帧。
4. **EntryQueue 批次无代际**：`beginBatch` 不复位 `running`，旧动画迟到的 `dequeued()/stop()` 会清掉新批次状态，连拍时状态错乱。
**改动**（均为对既有「第一帧完全在屏外 / 大胶囊先落位、小胶囊接在后」口径的实现纠偏，不改任何时长、曲线、错峰步进或退场顺序）：
1. `RowMotion.enterStartX(窗宽, 屏宽, 落点x, gap)`：起点=`toX - (屏宽-窗宽)/2 - 窗宽 - 16dp`；1080/880 窗为 `-1028`，屏右缘=-48px，真正完整屏外。
2. `AppRowPanel.RowWindow` 的 `rebuild` 初始 `lp.x`、等待停靠 `parkX`、整窗飞入 `offX`、普通新增行 `fromX` 全部改用 `enterStartX`；`CapsuleRowWindow.enterIn/parkOffscreen` 同步改用。
3. `AppRowPanel.RowWindow.enterIn`：`EntryQueue.queued && !running` 时仍 park 等 `whenStarted`；若 `EntryQueue.running` 则 `effectiveLead = max(leadMs, EntryQueue.panelLeadMs())`，按大胶囊剩余队列时间接在后面。`rebuild` wasVisible 分支去掉硬编码 `ENTER_MS+CASCADE_LEAD_MS=410ms`，改用 `DockBus.bigEnterLeadMs()` + 排队等待。
4. `CapsuleRowWindow.enterIn` 先把窗口放到完整屏外 + alpha=0 再决定是否 `postDelayed`；延迟重入时 `shownDelayMs` 保留原序号用于诊断。`MediaIslandView.attachSlot` 去掉 `win.setWindowX(finalX)`，不再在延迟期间把窗提前摆到落点。
5. `EntryQueue` 增加批次代际 `generation`：`beginBatch()` 递增代际并清 `running`，返回 batch id；`dequeued(gen)/start(rows,gen)/stop(gen)` 只对当前代际生效，旧动画收尾不会污染新批次；`whenStarted` 等待者不在 `beginBatch` 清空，保留仍在复用、等待放行的行。
6. `MediaIslandView`：收批 `scheduleEnterStart` 和让位压住 `deferEnter` 两条路径都先 `beginBatch` 并携带 batch id 传给 `EntryQueue.start/dequeued/stop(batch)`；`startDeferredEnter` 取出待放行 batch 后调用。
7. `BuildTag=dev-1016`。


### 19.170 dev-1017：修复小胶囊右出前提前重排导致玻璃瞬间变淡（Flyme 窗级模糊被刷掉）

**现象**（dev-1016 实拍/截图）：整组收起刚开始的一瞬间，小面板行窗还没开始位移，整列小胶囊的玻璃像淡了 30%；同一帧顶部大胶囊行已经右出约 38px，小面板行 x 仍在原位，说明不是 `RowMotion.exit` 的 alpha 曲线（该曲线前 30% 保持 1），而是右出前的一次无位移重排。
**根因**：`AppRowPanel.RowWindow.exitRight(delayMs)` 在所有行被调用的同一时刻（t=0）就先写 `lp.flags |= FLAG_NOT_TOUCHABLE` 并 `update()`；即使该行 `delayMs` 还有 60~240ms 才起跑，窗口也会在落点先 relayout 一次。Flyme 上这会让窗的模糊基底缓存失效，`GlassPillDrawable` 重新绘制后中间磨砂/着色变薄，肉眼就是「右出动画开始一瞬间淡了 30%」。`AppRowPanel.hide()` 又是同拍给全部行调用 `exitRight`，所以整列小胶囊同时中招；大胶囊 `CapsuleRowWindow.exitRight` 没有提前 update，因此同帧仍保持原材质。
**改动**：
1. `AppRowPanel.RowWindow.exitRight()` 删除动画起跑前的 `update()` 预重排；立即摘掉 `row/container` 的 `OnTouchListener` 并置不可点击（防止等待期间误触），`FLAG_NOT_TOUCHABLE` 只写进 `lp`，等 `RowMotion.exit` 第一帧 `lp.x/lp.alpha` 写回时一起提交窗口属性。
2. `restoreTouchable()` 同步恢复 `container` 的触摸监听（配合上一条的摘监听），窗口复用时触控与材质都不留残状态。
3. 不改 `exitAlpha`、时长、曲线、错峰延迟和 `RowMotion.exit` 逻辑；仅去掉右出前那次多余的窗口重排。`BuildTag=dev-1017`。


### 19.171 dev-1018：修复小胶囊移动后玻璃折射背景停在旧位置（行窗玻璃改用实时窗口坐标）

**现象**（dev-1017 实拍/截图）：小面板 4 行小胶囊被大胶囊让位下推 352px（两行大胶囊高度）后，淘宝/知乎/支付宝/微信的玻璃外壳已经在新位置，但里面折射出来的壁纸还停在旧位置：支付宝行显示的是原 y≈933 处窗外城市与绒玩具交界，知乎行显示原 y≈758 处的窗框，只有处于原位的文字/图标随窗下移。
**根因**：`GlassPillDrawable.screenPos()` 在没有 `posProvider` 时用 `host.rootView.layoutParams` 推算窗口屏幕坐标；但 `Window.setAttributes/WindowManager.updateViewLayout` 只更新 `Window` 内部的实时 `attributes`，DecorView.layoutParams 仍停在建窗时的初始 y。小面板行窗经共用 `RowWindowCore.openPillWindow` / `AppRowPanel` 的 `windowPill` 创建时没有传 `posProvider`，因此行窗每次 `moveToAnimated`/让位虽然重画了玻璃，采样坐标仍是建窗时的旧 y，肉眼就是「小胶囊折射背景没有移动」。大胶囊拆窗和主窗的 `windowPill` 同样没带 `posProvider`，只是建窗即落位所以未暴露。
**改动**（按 dev-878「玻璃按真实屏幕坐标采样」既有口径补实现，不改动画时长/曲线/错峰/材质参数）：
1. `GlassStyle.windowPill` 新增可选 `posProvider: (() -> IntArray)?` 并传给 `GlassPillDrawable`；新增 `GlassStyle.windowPillPosProvider(host, window)`：每次取 `window.attributes` 的实时 `x/y/width/gravity` 算窗口左缘（`TOP|CENTER_HORIZONTAL` 为 `(屏宽-窗宽)/2+x`，`wy=y`），再加 `host.getLocationInWindow` 的窗内偏移，一帧一采、复用数组。
2. `RowWindowCore.openPillWindow`（大胶囊行窗与小面板行窗共用建窗入口）用上述 provider 构造窗背景，并在模糊半径失败回退快照玻璃时继续带同一个 provider；两面板 `refreshGlass()`/`refreshBackground()`/模糊探针回退分支重建 `windowPill` 时同步带 provider，避免配置刷新把实时坐标回调丢掉。
3. `MediaIslandView` 主窗初始背景与 `windowBackgroundDrawable()` 一并带 provider，避免主窗移动/复用窗时出现同样的折射定格。
4. 不改视觉/动效口径，只把窗口玻璃采样坐标从建窗快照改为实时窗口坐标。`BuildTag=dev-1018`。


### 19.172 dev-1019：小面板行窗位移采样改读本窗 lp，并直接通知窗背景 Drawable 重画

**现象**（dev-1018 后反馈）：小胶囊被大胶囊让位下移时，玻璃里的折射背景仍像停在原位（背景采样没有逐帧跟窗走）。
**排查**：dev-1018 给 `windowPill` 补的 `posProvider` 读的是 `dialog.window.attributes`；行窗实际位移由 `AppRowPanel.RowWindow.lp` 写入并 `update()`，但 `decor.invalidate()` 在 Flyme 上对 window background 的刷新并不可靠，且不能排除 `Window.attributes` 与实际写入的 lp 不同步；同时原始 08:55 截图只能看到最终帧，无法区分“没重画”还是“读取坐标旧”。
**改动**（仅修采样坐标与重画触发，不改动画时长/曲线/错峰/材质参数）：
1. `AppRowPanel.RowWindow` 新增 `liveGlassPos()`：直接按本窗 `lp`（`width/gravity/x/y`）加 `container.getLocationInWindow` 算实时屏幕左上角；`openPillWindow` 新增可选 `livePosProvider`，小面板行窗建窗、模糊探针回退、`refreshGlass()` 全部改用 `{ liveGlassPos() }`，不再依赖 `Window.attributes` 或 `rootView.layoutParams`。
2. `AppRowPanel.RowWindow.invalidateRowGlass()` 在 `decor.invalidate()` 之外，直接对 `decor.background as? GlassPillDrawable` 调 `invalidateSelf()`，确保 Flyme 上窗口背景 Drawable 每帧真正重画。
3. `GlassPillDrawable` 新增诊断字段 `lastDrawPos`（最近一次真正 draw 的屏幕坐标）；`AppRowPanel.RowWindow.moveToAnimated` 结束时记一条 `GLASS 小面板位移` 诊断：行、from→y、lpY、window.attrY、liveGlassPos 采样 Y、最近绘制坐标，便于真机核对重画是否跟上窗口。
4. 大胶囊行窗/主窗保留 dev-1018 的实时窗口坐标 provider。`BuildTag=dev-1019`。


### 19.173 dev-1020：补齐小面板全位移链路与材质开关诊断（不改采样口径）

**背景**：dev-1019 后导出的 10:39 诊断中没有 `GLASS 小面板位移` 收尾事件；该事件当时只挂在 `moveToAnimated()`，而外部大胶囊拖动/松手回弹实际走 `offsetRows() → offsetY()`、`springGroupToRest() → dragY()`，无法判断是“没重画 / 坐标仍旧 / 当前根本没走 GlassPillDrawable 快照分支”。同时诊断只显示「胶囊磨砂=关」，未直接列出透镜、背景快照、经典玻璃和玻璃路径，不能区分用户所述“关磨砂后以桌面为底”是否由系统透底、StylePlate 纯色板或壁纸快照 AGSL 实现。

**改动**（仅诊断与可观测性；不改动画、材质、采样规则）：
1. `AppRowPanel` 暴露最近一条位移采样：`update()` 统一节流记录行名、`lpY`、`Window.attributes.y`、`liveGlassPos()` 采样 Y、背景 Drawable 最近实际绘制坐标；动画结束与下一帧强制补记，覆盖 `moveTo/moveToAnimated/offsetY/dragY` 等所有写 `lp.y` 的路径。
2. `GlassPillDrawable` 记录窗口玻璃最近 draw 的屏幕坐标、`live/fakeLive/lens/snapshot/classic/frosted` 分支和实际帧源（条带/位图/无）。
3. 诊断页「材质与模糊」新增玻璃开关行（磨砂/透镜/快照/经典/玻璃路径）、小面板位移采样行、窗玻璃最近绘制行；窗收起后仍保留最后值。`BuildTag=dev-1020`。


### 19.174 dev-1021：磨砂总开关关闭时修小面板行自身玻璃背景的实时采样坐标

**真机诊断定位**（dev-1020，11:00）：`磨砂=false 透镜=true 快照=true 玻璃路径=true`；小面板位移记录为 `lpY=742 attrY=742 采样Y=742 最近绘制=ColorDrawable`，而全局 `窗玻璃最近绘制=未画`。这说明用户当前配置下，小面板并不是 dev-1018/dev-1019 修的 `Window.setBackgroundDrawable(GlassPillDrawable)` 路径：`GlassStyle.enabled=false` 时，`RowWindowCore.openPillWindow()` 按既有口径把窗背景建成透明 `ColorDrawable`，真正可见的透镜/快照玻璃由 `AppRowPanel.RowWindow.init` 挂在 **row 自身背景**（`GlassStyle.applyPillBackground()`）。该入口此前没有 `posProvider`，`GlassPillDrawable.screenPos()` 只能退回 `host.rootView.layoutParams`，窗移动后可能继续按建窗旧坐标采样壁纸。

**改动**（仍属 dev-878「玻璃按真实屏幕坐标采样」、dev-856/dev-929「挪窗后重画」口径的补漏；不改动画时长、曲线、错峰、材质参数或开关默认值）：
1. `GlassStyle.applyPillBackground()` 新增可选 `posProvider/debugTag`，并透传给 `GlassPillDrawable`；默认值保持旧调用行为。
2. `AppRowPanel.RowWindow` 的初始化、`rebind()` 换 row、`refreshGlass()` 磨砂关闭分支，统一传入 `liveGlassPos(row)`：由本窗实时 `lp.x/y/gravity` 加 `row.getLocationInWindow()` 计算 row 背景的屏幕左上角。
3. `invalidateRowGlass()` 同时通知 `row.background` 与 decor 背景并重绘 row，覆盖“透明窗 + row 自身玻璃”这条路径；位移诊断优先读取 row 上的 `GlassPillDrawable.lastDrawPos`。
4. `GlassPillDrawable` 的最近坐标/帧源/shader 诊断同时接受 `debugTag=small-row`，避免诊断页只统计窗口背景而显示“未画”。`BuildTag=dev-1021`。


### 19.175 dev-1022：横屏落位误判导致 30% 新消息大胶囊顶进状态条带（用户反馈「横屏新消息大胶囊无法点击」）

**现象**（dev-1021，15:16 诊断 + 2400×1080 横屏 B 站截图）：全屏视频守护中 30% 透明的新消息大胶囊显示在顶部，量得胶囊顶 y≈33px（约 12dp，即竖屏设置的 y），点按无反应。截图/守护证明当时确实处于横屏视频场景。

**根因**：`IslandLayout.isLandscape()` 与 `GameGuard.isLandscape()` 口径不一致。dev-989 已记录 Flyme 横屏时 `Display.rotation` 可能滞后/报 0，并把 `GameGuard.isLandscape()` 改成「DisplayManager 旋转角为 90/270 **或** `Configuration.orientation == LANDSCAPE`」；但 `IslandLayout.isLandscape()` 仍只信 `WindowManager.defaultDisplay.rotation`，rotation=0 时直接返回 false。于是：
- `MediaIslandView.restY()` 的横屏分支 `IslandLayout.capsuleYDp()` 不生效，改用竖屏 `yDp`（12dp→约 33px），而既有口径要求横屏消息大胶囊空开状态条带、顶到 `max(statusBarDp, 34dp)`（约 93px）之下；
- 胶囊因此压在系统顶部状态条/手势触摸带里，触摸被系统窗截走；转屏时 `reflowForConfig()` 虽有 `relayout(followSplit)` 跟拆窗 y，但因为 `restY` 返回竖屏 y，拆窗继续停在同一高度；
- 拆窗 `CapsuleRowWindow` 的 LayoutParams 复刻了主窗 flags/type，却漏了主窗显式设置的 `fitInsetsTypes=0 / fitInsetsSides=0` 与 `layoutInDisplayCutoutMode`，横屏会被系统按系统栏/挖孔再处理一次窗口框架。

**改动**（仍属既有「横屏消息大胶囊让开状态条带」「转屏按当前方向重算 y/x/宽」「守护中 30% 消息胶囊可点」口径的实现修复；不改动画时长/曲线/材质/触摸手势规则）：
1. `IslandLayout.isLandscape()` 直接复用 `GameGuard.isLandscape()`（DisplayManager 旋转角 OR 资源方向），横竖屏落位与守护判定统一口径。
2. `reflowForConfig()` 在 `relayout()` 后补 `syncSplitWindowX()` 与新增的 `syncSplitWindowWidth()`，转屏后拆窗的 x/宽/槽位 y 一起对齐（同宽/x 相同则跳过，不触发重排）。
3. `CapsuleRowWindow` 新建窗口参数时复制主窗的 `fitInsetsTypes/fitInsetsSides/layoutInDisplayCutoutMode`，与主窗同一套「不让系统栏改窗口框架」。
4. 诊断：新增 `MediaIslandView.landscapeDiag()` 与紧凑诊断「横屏落位」行（落位横屏/守护横屏/旋转角/配置方向/资源尺寸/主窗 y/消息拆窗 y·flags/最近触摸）；`IslandTapDiag` 常驻记录最近一次到达胶囊窗口的 `DOWN/UP/TAP`，不再被 8 条紧凑链路冲掉。`BuildTag=dev-1022`。


### 19.176 dev-1023：横屏音乐胶囊点击链路留存（仅诊断，不改触摸/落位/手势口径）

**背景**：dev-1022 交付后用户发来 2400×1080 横屏 B 站截图并反馈「音乐胶囊无法点击」。截图中顶部为音乐控制行，下方是多行 `AppRowPanel` 小面板；但 16:06 诊断在退出横屏、大窗隐藏且服务重启后导出，紧凑诊断只剩 `横屏落位：无大胶囊窗`，dev-1022 加在 `CapsuleRowWindow` 父容器上的触摸记录既可能因按钮子 View 自行消费而不触发，也没有独立持久槽，无法判断点击时是：系统/其他窗未把事件送达、父行手势收到但未触发跳转、音乐按钮收到但会话指令无效，还是窗口几何/按钮命中区与画面不一致。

**改动边界**：本轮只补点击与最后在屏几何的可观测性；**不改变**横屏音乐行 y=0、消息行避让、窗口 flags、触摸代理、手势阈值、动画时序、媒体指令或小面板落位规则。若后续证据要求调整这些既有口径，再单列条目经用户确认。

**实现**：
1. `IslandTapDiag` 新增独立持久键 `tap_diag_last_touch` / `tap_diag_last_scene`，最近触摸与最后一次有窗几何在窗隐藏、服务重启后仍可读出；清空诊断时一并清除。
2. `MediaIslandView`：
   - 音乐控制键 `DOWN/UP/CANCEL/CLICK` 写入触摸留存；`CLICK` 链路记录实际指令类型、`transport` 返回、媒体包、播放状态、`actions`、当前横屏判定、音乐窗/主窗几何与三个按钮的屏幕矩形。
   - 主窗与拆窗音乐主体点击统一走 `musicBodyTap(source)`，记录 `docked`、消息分支、横屏判定和窗口几何；`docked=true` 时也留痕（沿用既有“不跳转”口径）。
   - `landscapeDiag()` 在消息窗之外补音乐拆窗/主窗几何和按钮矩形；建窗后与转屏重排后异步保存一次「最后在屏几何」。
3. `CapsuleRowWindow` 的 `DOWN/UP/CANCEL/TAP` 触摸记录改为带 Context 持久化。
4. 紧凑诊断在「横屏落位」后新增「最近触摸留存」「最后在屏几何」两行。`BuildTag=dev-1023`。

**真机读法**：横屏 B 站中分别点一次音乐控制键和标题/封面主体，随后尽快导出诊断：
- 完全没有「最近触摸留存」或时间停在旧事件：输入未到达 App 窗，继续查系统手势带/花窗或其他 overlay 遮挡；
- 有 `音乐键 CLICK` 但播放状态不变：事件已到达，问题在媒体会话/通知 Action；
- 有 `音乐主体 TAP` 但无跳转：继续查 `launchApp()`/`docked`/PendingIntent；
- 按钮矩形与截图位置不一致：再按真实几何修坐标或 touchableRegion（届时单列口径变更）。


### 19.177 dev-1024：横屏首个胶囊统一下移到状态栏/音乐带下方（落位口径修正）、横屏透明度 30%

**用户确认**（2026-12-22「可以」）：横屏首个胶囊下移量按 `max(statusBarDp,34dp)+12dp`，本机约 46dp/126px；大小胶囊横屏统一 30% 透明；默认白字、真实背景帧才采样取色；点击问题先修落位与补诊断，不改手势阈值。

**改动**：
1. `IslandLayout`：新增 `LANDSCAPE_TOP_GAP_DP=12`、`LANDSCAPE_CAPSULE_ALPHA=0.30f`；`capsuleYDp` 横屏统一返回 `maxOf(statusBarDp, MUSIC_BAND_DP) + LANDSCAPE_TOP_GAP_DP`（`MUSIC_BAND_DP=34`，本机状态栏约 30.5dp → 46dp≈126px）；`yDp` 横屏仍返回 0 供旧调用兼容；新增 `capsuleAlpha(context)`（横屏 0.30，否则 1.0）。
2. `MediaIslandView.restY()`：**修正旧代码把 dp 当 px 用**的问题——横屏所有胶囊（含纯音乐行）都返回 `dp(capsuleYDp) + 让位(若有,+8dp)`，不再走 `FlowerSlot.pillTop`（旧音乐盘 y=0 整块落在花窗/状态栏热区里）也不再直接返回未乘 density 的 34px。花盘对齐分支只保留竖屏。
3. `MediaIslandView.sceneDim()`：横屏恒为 `true`，旧 `GameGuard.isSuppressed()` 游戏抑制逻辑单独保留（`isSuppressed && !videoScene` 仍不开窗，避免横屏让游戏误放行）；主窗与拆窗静止/入场/回弹基准透明度取 `windowBaseAlpha=0.30f`，翻转后 `reflowForConfig()` 立即 `syncSceneAlpha()`；`ensureWindow` 已有窗分支与 `relayout` 判断改为比较 `windowBaseAlpha`，避免横屏每行 attach 反复刷窗。
4. `AppRowPanel.RowWindow`：新增 `sceneRest` / `sceneRestAlpha()` / `syncSceneAlpha()`；所有静止与动画的透明基准从硬编码 `1f` 改为场景基准（初始参数、入场 apply 乘场景基准、跟手、整组回弹、单行回弹、点按归位、拖拽冻结、碎纸、上滑淡出等）；`update()` 停稳判定阈值同步按场景基准；`AppRowPanel.syncSceneAlpha()` 与 `onSceneChanged()` 供服务转屏/场景变化调用。
5. `IslandOverlayService`：新增 `rowPanelConfigHook` 监听 `ConfigWatch`，转屏时先同步小面板行透明基准，80ms 后按 `hostPanelY()/hostPanelWidth()` 重设几何并重算字色；`onDestroy` 反注册。
6. `BuildTag=dev-1024`。


### 19.179 dev-1024：横屏小/大胶囊 30% 透明基准补齐

**用户确认**：横屏时所有大胶囊、小胶囊整窗 30% 透明，包括静止、入场、退场、拖动、回弹、碎纸等状态。

**实现口径**：横屏静态基准为 `IslandLayout.capsuleAlpha(context)=0.30f`；入场从 0 乘基准收敛到 0.30；退场/碎纸从当前实际 alpha 继续归零；拖动淡化在 0.30 基准上等比衰减；整组/单行回弹回到 0.30；**不添加 `FLAG_NOT_TOUCHABLE`**，30% 只影响视觉透明度不影响点击。`AppRowPanel` 的硬编码 `setAlpha(1f)` / `dragY(...,1f)` 全部改为 `restAlpha()/sceneRestAlpha()`；`RowMotion.enter` 归一化 alpha 乘以当前场景基准以支持转屏途中实时跟随；`MediaIslandView` 主窗/拆窗/宿主镜像模型沿用 `sceneDim()` 横屏真值，宿主 `HostBigCapsule.setDim` 同步压到 30%。竖屏仍为 100%。


### 19.180 dev-1024：横屏字色默认纯白，仅真实背景帧才按背景+tint 采样翻色

**用户确认**：横屏时默认白色字体，能取样时按背景取色；避免拿常驻桌面壁纸帧误判非桌面场景的浅底而把视频上的字翻黑。

**改动**：
1. `GlassSnapshot.ToneFrame` 新增 `actualScene`：条带帧为 `true`；bitmap 帧为 `!wallpaperFrame || desktopForeground`（桌面在前台时壁纸帧=当前背景，离开桌面后常驻壁纸帧不算当前背景）。
2. `GlassSnapshot.toneFrame()` 分别按上述口径填充 `actualScene`；`GlassStyle.sampledLightFor()` 在横屏且 `!tf.actualScene` 时直接返回 `null`，让上层走默认白字。
3. `GlassStyle`：横屏 `textColor/subTextColor` 返回纯白；`applyTextContrast/For` 横屏采用 `sampled ?: false`（不落 `ToneSignal`/配置浅底兜底）；`paintTextContrast` 新增 `landscapeWhite`，未采到浅底时标题/副标题纯白，采样到浅底仍走深色字；`resolvedLightFor` 祖先已绘制判定未命中时横屏返回 `sampled ?: false`；`registerToneBackground/registerToneAware` 默认不启用浅底。
4. `MediaIslandView.refreshRowMaterials()` 改为按 `resolvedLightFor()` 的行明暗统一设置音乐标题/副标题/按钮 ink 与底色（新增 `applyMusicRowInk`）；`startTick()` 每 500ms 调用 `syncRowToneIfNeeded()`，在 `GlassSnapshot.epoch` 变化时重跑可见行 `applyTextContrast`，并比较 `resolvedLightFor` 变化后刷新自绘音乐行墨色；`reflowForConfig()` 先 `forgetAllTone()` 再 `refreshRowMaterials()`。
5. `AppRowPanel.onSceneChanged()` 清行 tone 缓存并重建小面板行字色；转屏 hook 调整几何后再调用一次。


### 19.181 dev-1024：横屏大胶囊点击无反应——落位修正与触摸轨迹诊断增强（不改手势阈值）

**根因定位**：
1. 旧 `MediaIslandView.restY()` 把 `IslandLayout.capsuleYDp` 返回的 dp 值直接当 px 用，横屏纯消息胶囊实际落 y=34px；状态栏实测高 84px（展开 117px），整块压在系统状态栏窗内，点击被系统截走。
2. 音乐行/纯音乐分支横屏走 `layoutY(yDp)=0`（`yDp` 横屏返回 0）且纯音乐还走 `FlowerSlot.pillTop`，0..159px 正好整块覆盖花窗热区（花窗 y=-20..178px、132×198），顶部及中心触摸被花窗吃掉。
3. `CapsuleRowWindow` 旧触摸留存只有 UP 摘要，没有 DOWN/MOVE 坐标与窗口坐标，无法判断事件是否到达、是收到 MOVE 判成滑走还是被其他窗拦截。

**改动**（不修改手势阈值、滑动判定、媒体指令、动画时序）：
1. 落位按 §19.177 统一到 46dp≈126px，避开状态栏 84px；中心点约 y=205px 已低于花窗底边 178px（顶部 126..178px 仍与花窗有约 52px 重叠，需真机观察；若仍拦截再单独讨论热区口径）。`MediaIslandView` 入场 `onEnd` 与守护兜底分支补 `persistLandscapeScene("入场落定"/"兜底落位")`，使「最后在屏几何」不再停在入场前未落定值（旧诊断主窗 (-2316,0) 880x0 a=0.18 为入场中间态）。
2. `CapsuleRowWindow.attachTouch()` 新增 `touchTrace` 串联记录：DOWN 记录 `raw/local/win(x,y)/a`，首次 MOVE 追加 `raw/local/win/dx/dy`，UP/CANCEL 输出完整轨迹 + `raw/local/win/dx/dy/moved/t`，TAP 追加完整轨迹；原 `DOWN/UP/TAP` 事件保留。
3. 真机读法：若横屏点击后「最近触摸留存」出现 `DOWN → UP (moved=false) → TAP` 但无跳转，查 `onTap`/跳转意图；若 `DOWN → MOVE → UP moved=true`，说明触摸落入跟手且起手位移超 slop，按新轨迹再定位；若完全没有新留存，则仍被系统状态栏/花窗/其他 overlay 截走。
4. `BuildTag=dev-1024`。


### 19.182 dev-1025：横屏点击无事件的 Window 分发/触摸区域诊断（不改触摸规则）

**背景**：dev-1024 真机诊断显示横屏音乐行已落位 `(0,126) 880x159 a=0.30`，flags 无 `FLAG_NOT_TOUCHABLE`，按钮矩形位于可点击区域，但独立持久触摸槽仍停在旧进程的 17:57，18:11 横屏复现期间没有任何 `DOWN/UP/TAP`。这把问题收敛到输入未被系统路由到行窗（遮挡、触摸区域裁剪或 Flyme/Android 16 输入分发），而不是 `onTap`、媒体指令或点击后业务跳转。

**本轮边界**：仅补只读诊断与构建标记；**不修改** `IslandTouchRegion` 裁剪、窗口层级、落位公式、花窗热区、手势阈值、滑动规则、动画时长或媒体指令。是否在横屏临时关闭形状裁剪、是否继续下移到花窗底边以下，仍需用户单独确认。

**实现**：
1. `IslandTouchRegion.regionDiag(view)`：只读输出触摸区域模式、root 实际宽高/alpha/visibility 与最近一次 surface region 边界。
2. `CapsuleRowWindow.diag()` 在原窗口几何后追加 `内容=...`，输出 host 尺寸、alpha、可见性和触摸区域。
3. `CapsuleRowWindow` 在 `Window.Callback` 外包一层只记录 `dispatchTouchEvent` 的诊断代理：`DOWN/UP/CANCEL` 写入 `IslandTapDiag.noteTouch`，随后原样委托，不消费、不改变事件。按钮子 View 自行消费时也能在 Window 层留下记录。
4. `MediaIslandView.persistLandscapeScene()` 的「最后在屏几何」追加 `DockBus.liveGeometry()`，保留横屏落定瞬间的花窗几何，避免导出时已回竖屏只能看到当前花窗位置。
5. `BuildTag=dev-1025`。

**复现读法**：横屏点击胶囊后尽快导出：
- 有 `WIN DOWN/UP` 但无行手势 `DOWN/UP/TAP`：事件到了 Window，问题在内容触摸区域/子 View 分发；
- 完全没有 `WIN`：输入系统未路由到本窗，结合花窗几何/触摸区域与窗表继续查遮挡或系统裁剪；
- `region=空` 或 root 尺寸为 0：`IslandTouchRegion` 在该 ROM/转屏时序下算出了异常区域，再单列“横屏关闭形状裁剪”的口径变更。


### 19.183 dev-1026：横屏 30% 窗口透明度后的点击回归隔离（临时恢复窗口 alpha=1.0）

**用户实测边界**：dev-1023 横屏胶囊仍可点击；dev-1024 将横屏大小胶囊的窗口级静止透明度改为 30% 后，横屏胶囊无法点击。dev-1025 诊断显示窗口 flags 无 `FLAG_NOT_TOUCHABLE`、surface 区域为整行、花窗守隐区域为空，但横屏点击没有产生新的 Window `DOWN/UP` 记录。标准 Android 窗口 alpha 不直接等价于不可触摸，但该机型/Flyme 12 输入路由可能对低 alpha overlay 存在厂商策略或时序兼容问题，因此先做单变量回归隔离。

**用户确认**：选择 dev-1026 先将横屏窗口级 alpha 临时恢复为 `1.0`，保留 dev-1024 落位、字色口径与 dev-1025 诊断，验证点击是否恢复。

**本轮改动**：
1. `IslandLayout` 保留 `LANDSCAPE_CAPSULE_ALPHA=0.30f` 作为后续视觉目标常量，新增 `LANDSCAPE_WINDOW_TOUCH_COMPAT_ALPHA=1.0f`；`capsuleAlpha(context)` 横屏临时返回兼容值 `1.0f`，竖屏仍为 `1.0f`。`AppRowPanel` 的静止、入场、拖动、回弹、碎纸等基准经此统一回到 1.0，不改手势、动画时长、触摸监听和窗口 flags。
2. `MediaIslandView` 新增 `windowRestAlpha()`：横屏取 `IslandLayout.capsuleAlpha()`（本轮为 1.0）；非横屏的视频守护仍保留原 `VIDEO_ALPHA=0.30f`，避免把既有竖屏视频口径一并改掉。已有窗更新、新建 `LayoutParams.alpha`、`syncSceneAlpha()` 和拆窗 `setBaseAlpha()` 均使用该函数。
3. 保留 §19.177 的横屏下移公式、§19.180 的白字/真实帧采样、§19.181/§19.182 的触摸与 Window 分发诊断；不修改 `IslandTouchRegion`、花窗守隐区域、落位坐标、手势阈值或媒体指令。
4. `BuildTag=dev-1026`。

**验收与后续**：
- 若 dev-1026 横屏恢复 `WIN DOWN/UP/TAP` 且业务点击生效，则确认问题与窗口级低 alpha 口径强相关；dev-1027 再单独设计“窗口 alpha=1.0、透明度由内容/玻璃绘制层承载”的方案，并评估窗级模糊是否仍能随内容一起变淡。
- 若仍无 `DOWN`，则不能继续归因于透明度，应回到横屏实际点击时刻的窗表、外部 overlay/系统视频助手和落位坐标排查。
- 本条是临时输入兼容验证口径，不代表最终取消横屏 30% 视觉需求。

**dev-1026 真机结果（2026-12-22 19:09）**：横屏落定几何为 `(0,126) 880x159 a=1.00`；诊断保留 19:05:32 横屏消息行 `TAP ... win=(0,126)` 点按打开应用，19:08:54 出现 B 站媒体键 `CLICK transport=true`。用户反馈“可以点击了”。结合 dev-1023 可点、dev-1024 窗口级 30% 后无输入事件，输入回归与 WMS 窗口表面低 alpha 口径强相关。


### 19.184 dev-1027：横屏 30% 改由应用内绘制层承载，WMS 窗口 alpha 保持 1.0

**用户确认**：在 dev-1026 点击恢复后，用户同意继续按“窗口 alpha=1.0、透明度迁到视图/玻璃绘制层”的方向出 dev-1027 试验包。

**目标**：恢复横屏 30% 视觉基准，同时避免把 `WindowManager.LayoutParams.alpha=0.30` 提交给 Flyme 12 输入系统；不改落位、字色、手势阈值、触摸区域、动画时长和媒体指令。

**实现口径**：
1. `IslandLayout.capsuleAlpha(context)` 恢复横屏 `LANDSCAPE_CAPSULE_ALPHA=0.30f`，但该值只作为**逻辑绘制 alpha**；调用方动画仍按 0.30 基准计算，不直接作为 WMS 窗口表面 alpha。
2. `CapsuleRowWindow` 新增 `pushWindowAttributes(w,p)` 统一提交：
   - 正常态先把逻辑 `p.alpha` 写到 `w.decorView.alpha`，随后临时令 `p.alpha=1f` 提交给 `WindowManager`，提交后把调用方持有的 attributes 副本恢复为逻辑 alpha，保证动画归一化、`baseAlpha`、诊断和后续帧仍读到 0.30/淡出值。
   - `forcedHidden` 宿主接管路径保持旧的窗口表面 `alpha=0f`，并继续配合 `FLAG_NOT_TOUCHABLE`、清空背景/模糊，避免宿主镜像期间留下可触摸空壳。
   - `openPillWindow` 首帧在 `show()` 前按同一规则设置 decor alpha 与 WMS alpha=1。
   - `diag()` 改为同时输出 `a=WMS alpha/d=decor alpha`，便于确认系统窗口 alpha 是否恒为 1、绘制层是否为 0.30。
3. `AppRowPanel.RowWindow` 在唯一属性提交口 `update()` 中新增 `pushWindowAttributes(w)`：逻辑 `lp.alpha` 不变，提交前映射到 `decorView.alpha` 并把 `lp.alpha=1f` 写入系统，提交后恢复逻辑值；入场、跟手、回弹、淡出等现有动画公式不重写。碎纸/退场原有的 `FLAG_NOT_TOUCHABLE`、摘背景和撤模糊逻辑保留。
4. `MediaIslandView` 新增 `applyDialogAttributes(w,p)` 并收口 `relayout()` 与初始建窗：正常自绘态同样映射到 decor/root 绘制 alpha、WMS alpha=1；`mirrorMode` 宿主接管路径不启用该映射，沿用清空窗背景、撤模糊、`stack.alpha=0` 与禁触标记。非 Dialog 的 `updateViewLayout` 兜底路径把逻辑 alpha 映射到 `view.alpha`。
5. `BuildTag=dev-1027`。

**已知视觉风险与验收**：
- View/decor alpha 能淡化窗口背景 Drawable 与行内容，但 Android 窗口级实时模糊由系统合成，部分 ROM 上可能不随 decor alpha 等比变淡；若真机显示磨砂底仍接近全强度，dev-1028 再单独调小横屏模糊半径、玻璃 tint/`GlassPillDrawable` 浓度，不再回退到 WMS 低 alpha。
- 验收必须同时看两点：横屏播放/小胶囊点击是否保持 dev-1026 的 `TAP/CLICK`；横屏视觉是否达到可接受的 30% 淡度。若点击再次丢失而诊断 `a=1.00/d=0.30`，则说明 Flyme 的输入策略还会受 View alpha 或窗级模糊影响，需要继续单列方案。


### 19.185 dev-1028：横屏绘制层透明度 30% → 50%

**真机反馈**：dev-1027 已保持可点击（用户确认“好了，可以点击了”），但横屏 30% 绘制层整体偏淡，文字与玻璃底色不够清楚。用户先提出改为 50%，在比较“全局 50%”与“玻璃/文字分层”后，最终选择先做全局 50% 单变量调整。

**改动**：
1. `IslandLayout.LANDSCAPE_CAPSULE_ALPHA` 由 `0.30f` 调整为 `0.50f`；`capsuleAlpha()` 仍只作为逻辑绘制 alpha。
2. 继续沿用 §19.184 的 WMS 窗口表面 alpha=1、decor/View 绘制层承载方案；`CapsuleRowWindow`、`AppRowPanel`、`MediaIslandView` 的动画与提交逻辑不改。
3. 不调整玻璃浓度滑杆、模糊半径、tint RGB、字色、落位、触摸区域或手势阈值；若 50% 下仍有局部发灰/磨砂过强，再单列玻璃 tint 或分层透明度方案。
4. `BuildTag=dev-1028`。


### 19.186 dev-1029：横屏分层透明度——玻璃背景 30%、内容 70%

**用户要求**：dev-1028 全局 50% 后，用户提出“背景改 30%，字色改 70% 看看”。按气泡胶囊偏好，改动前先列规格条目确认；用户指令已明确两个比例，直接按单变量分层试验出 dev-1029。

**口径**：
1. 仅横屏生效：玻璃/背景层静止目标 `30%`，文字、图标、按钮等内容层静止目标 `70%`；竖屏仍为 `100%`，竖屏视频守护保持原逻辑不变。
2. `IslandLayout.LANDSCAPE_CAPSULE_ALPHA=0.50f` 继续作为动画逻辑基准；新增 `LANDSCAPE_BACKGROUND_ALPHA=0.30f`、`LANDSCAPE_FOREGROUND_ALPHA=0.70f`。
3. WMS 窗口表面 alpha 仍恒为 `1.0`（沿用 §19.184 可点击方案）；横屏把 `decorView`/内容 alpha 设为 `0.70 × (逻辑alpha / 0.50)`，把 `GlassPillDrawable` 背景额外乘 `0.30 / 0.70`，二者合成后背景有效 alpha 为 `0.30 × 进度`、内容为 `0.70 × 进度`，入场/退场/跟手按进度同步缩放。
4. 覆盖大胶囊主窗（窗级背景 + 逐行背景）、`CapsuleRowWindow` 拆窗行、`AppRowPanel.RowWindow` 小面板行窗；`GlassPillDrawable` 新增整图 `saveLayerAlpha` 的 scene scale，避免仅改单几个 Paint.alpha 被 draw 内部重赋值覆盖。
5. 不动落位、字色采样、触摸区域、手势阈值、动画时长、模糊半径、玻璃浓度滑杆与 tint RGB。
6. `BuildTag=dev-1029`。

**已知限制**：系统窗级实时模糊由系统合成，可能不随 GlassPillDrawable 的 30% 同比变淡；若真机背景仍偏实，下一包再单列模糊半径/浓度调整。


### 19.187 dev-1030：验证码识别优先取关键词邻接数字，修复年份被误当验证码

**问题**：工商银行短信「您正在预约2027年贺岁币，短信验证码为844327（短信编号：692973），请勿泄露短信验证码。」中，旧 `CodeNotify.detect()` 用全文首个 4~8 位连续数字，先命中活动年份 `2027`，导致自动复制与胶囊展示拿到错误数字。

**用户确认**：诊断后在交互确认中选择「同意，按此修复」。

**口径**：
1. 验证码路径（非取件码）仍以命中验证码关键词为前提；提取顺序改为：
   - 先取关键词后紧邻的数字（允许“为/是/冒号/空格/左括号”等分隔）；
   - 再取关键词前紧邻的数字（支持“844327是您的验证码”）；
   - 都没有才退回旧的全文 4~8 位数字兜底，并跳过带“编号/序号/订单号/尾号/日期/金额”等前缀或后跟“年/月/日”的数字。
2. 取件码识别与显示口径不变；验证码/取件码钉住、自动复制开关、剪贴板写入和胶囊文案不变。
3. `BuildTag=dev-1030`。


### 19.188 dev-1031：安装包瘦身与局部源码清理

**用户确认**：在交互确认中选择「同意，先做瘦身和局部清理」，只做不改功能口径的低风险优化。

**改动**：
1. 花心唱片图 `assets/record.png`（512×512，约 226 KB）改为 `assets/record.webp`（320×320，约 8 KB），与 `RecordArt.TARGET_PX=320` 一致；`RecordArt` 的 ZipFile 入口、classloader 回退和 assets 回退同步改为 `record.webp`。减少 APK 体积并降低每个进程首次解码的 Bitmap 内存。
2. 签名仅保留 v2/v3（minSdk 26 已支持），不再生成 v1 `META-INF/*.SF/RSA/MF` 冗余文件，节省约 30 KB。
3. `CrashLog.clear()` 的非紧急清理写入由 `commit()` 改为 `apply()`；崩溃写入路径仍保留 `commit()`。
4. 不改任何 UI、落位、触摸/手势、透明度、验证码识别规则；不拆分超大 Kotlin 文件。
5. `BuildTag=dev-1031`。

### 19.189 dev-1032：root/Shizuku 可用时，横屏/全屏守护中下拉状态栏临时唤出胶囊盒 5 秒

**用户诉求**：用户询问「root 状态下，横屏和全屏可以唤出胶囊盒吗」，确认当前 root 不会绕过 `GameGuard`，随后对「root/Shizuku 可用且守护命中时，允许下拉状态栏临时唤出胶囊盒 5 秒，自动消息弹出规则不变」回复「试试吧」，按本试验口径实现。

**口径**：
1. 横屏/全屏守护命中期间默认仍然守隐；仅当 `GameGuard.privilegedPullAvailable()` 为真（Shizuku 运行且已授权，或 `RootShell.cachedSuAvailable()` 为真）且 `LiveReserve.topPulled()` 由假翻真（下拉状态栏）时触发。
2. 触发后 App 调 `GameGuard.armRootPeek(5000)`，并通过新增的 `IslandBridge.ACTION_GUARD_PEEK`（`EXTRA_GUARD_PEEK_MS`）通知 SystemUI 宿主；宿主调 `StatusBarIsland.onGuardPeek(5000)`，两边各开 5 秒 `rootPeekActive` 展示窗口。到期后 App 刷新 `FlowerCarrier`、宿主重新执行 `showFlowerIfNeeded()`，恢复守隐。
3. `rootPeekActive` 只放行「胶囊盒/花」的显示：`DockBus.shouldGuardHide()`、注入宿主 `StatusBarIsland.showFlowerIfNeeded()`、`IslandOverlayService` 花看门狗 `allowShow` 例外；**不改变** `GameGuard.isSuppressed()`，自动消息弹出规则（游戏不弹、横屏视频 30%）、花之上的大胶囊等原口径不变。宿主注入花和本地 DockBus 花窗两条承载都覆盖。
4. 无 root/Shizuku 时下拉状态栏仍保持隐藏，维持原口径。不修改横屏透明度、落位、触摸/手势、验证码识别、安装包结构。
5. `BuildTag=dev-1032`。

**验证点**：
- 横屏游戏或横屏全屏视频守护命中（花守隐）→ 下拉状态栏：约 5 秒内胶囊盒出现在原落位，5 秒后自动恢复隐藏；
- 无 root/Shizuku 设备或关闭授权时下拉状态栏：仍不显示；
- 守护期间自动来新消息：仍按原规则处理（游戏不弹，视频 30%）；
- 多次下拉：每次下拉重新给 5 秒展示窗口。

**附带诊断加固（不改显示口径）**：用户反馈「音乐胶囊未显示」时，诊断在点花之前导出，缺这次点花记录。dev-1032 在 `MediaIslandView.showBest()` 把通知路径 `show()` 包 `runCatching`，异常时回退 `showFromSession()`；在 `restoreMediaIfPlaying()`、`openPanelFromFlower()` 补记「点花→已展开/未展开播放器、失败 pkg/通知/sessions、通知路径展开异常」到最近链路，便于下一次复现定位。

### 19.190 dev-1033：修复退场动画收尾误摘新音乐胶囊窗口（不可见但可点）

**问题（dev-1031，07:22:24 诊断）**：点花后 `点花→已展开播放器（12ms）`、小面板在 y=392 照常留出 58dp 音乐位，但音乐胶囊不可见、空位仍可点到，约 1 秒后诊断显示 `大胶囊面板：无窗口`、`大胶囊窗=无`、`HostBigMirror stillOpen=false`。

**根因**：上一局音乐胶囊自动回缩启动的 230ms 整窗右出动画（`windowExitAnimator`）尚未回调时，用户点花重新展开；`ensureWindow()` 在 `root != null` 时直接返回，没有取消旧动画也没有清 `exiting`，`mirrorModel()` 因 `exiting=true` 返回空，宿主镜像收不到模型；旧动画的 `onEnd` 醒来后无条件 `safeTeardown()`，把新一局正在显示的窗口摘掉。期间窗口 `alpha` 已降到 0 但还没摘，因此「看不见但能点到」。

**口径（仅生命周期修复，不改 UI/落位/触摸规则）**：
1. `ensureWindow()` 每次进入先调用 `cancelPendingExit()`：取消 `windowExitAnimator` 与 `exitFallback`、清 `exiting`、把 `root.alpha` 还原为 1，并递增 `exitSeq` 作废上一局所有退场回调。
2. 整窗右出的 `onEnd`/兜底、拆窗分组右出的 `finishOne`/兜底都捕获发起时的 `exitSeq`；回调醒来发现代数已变时，只清理自己的局部状态，绝不调用 `safeTeardown()` 摘新窗。
3. 打断退场时记录诊断事件「取消未完成的退场并接管窗口（exiting 已清）」。
4. 沿用 dev-1032 的 root/Shizuku 下拉临时唤出与音乐诊断加固；`BuildTag=dev-1033`。

### 19.191 dev-1034：测试台精简，测试行为写入窗口内实时记录

**用户要求**：测试台精简；最下面两行抓实况/抓窗（开实况检测、抓窗40秒、复制抓窗、root自检、抓当前窗、重启Aicy、查Aicy注入、复制Aicy检查）不要了；保留大胶囊、应用小胶囊、联系人小胶囊、4大+4小同拍，并把记录行为直接显示在测试窗体里。

**改动**：
1. 删除底部两行共 8 个实况/抓窗/Aicy 诊断键，并移除对应点击分支与 `CapsuleTestActivity` 内私有抓窗/Aicy 方法；同时去掉未在保留清单中的宿主 POC 行、实况自测行、模拟宿主收小/全部行。
2. 保留三行按键：大胶囊 4 键（音乐岛/下载/新消息/电话）、应用小胶囊/联系人小胶囊/4大+4小同拍、承载模式 4 键（强制UI/API/自绘/回到自动）。
3. 测试台中部「测试记录（实时行为）」卡片直接显示 `IslandTapDiag` 时间线：点按立即写一条「点按：按钮名（kind）」并立刻刷新；服务侧写「执行：动作名」，应用/联系人小胶囊写展开成功/失败与队列数，同拍写应用数与面板结果。记录不再依赖 toast 或剪贴板。
4. 不改变任何胶囊渲染、落位、触摸/手势、透明度与测试动作本身逻辑；`BuildTag=dev-1034`。

### 19.192 dev-1035：测试台「清空数据」改为「复位」，强制清退全部测试胶囊

**用户确认**：选择「仅清测试内容」——结束测试电话/下载/假音乐会话，关闭大胶囊、小面板、宿主镜像和拆窗，删除带【测】的测试消息；保留真实通知、真实音乐和当前承载设置。

**口径**：
1. 测试台右上角按钮文案由「清空数据」改为「复位」，toast 改为「测试已复位」；协议 kind 仍为 `clear`，避免改动外部入口。
2. 复位顺序：撤销测试通话自动挂断计时；显式 `hideCall("测试复位")` 解除通话常驻拦截；`clearTestDownload()` 清掉正在显示或收起留存的 `test-dl-*` 下载；释放测试 MediaSession；删除带【测】的消息并按剩余真实队列重算角标。
3. 随后取消全部测试计时，统一收大/小承载（小面板 force），`RowWindowRegistry.dismissAll()` 兜底清退残留拆窗；宿主大胶囊额外发送一帧 `visible=false` 空快照，并补发 panelHide/hideCapsule。
4. 不调用 `IslandInbox.clear()`，不删除真实通知，不停止真实音乐，不重置强制 UI/API/自绘承载模式；记录复位消息数、剩余队列、测试下载命中和兜底清窗数。
5. `BuildTag=dev-1035`。

### 19.193 正式版 1.06.08（vc608）

**发布口径**：汇总 1.05.16 之后 dev-519～dev-1035 的宿主注入、材质、横屏守护、验证码、媒体兜底、动画竞态、测试台复位与稳定性修复；版本号 `1.06.08`、versionCode `608`，`BuildTag.DIAG_BUILD="1.06.08"`，发布说明见 `docs/release-notes-1.06.08.md`。
