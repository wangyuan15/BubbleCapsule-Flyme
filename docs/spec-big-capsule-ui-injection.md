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
| **唱片盒** | 单独一个唱片底圆盘，不带封面、不带音柱；**有未读消息（badge>0）时在唱片盘上叠加顺时针应用图标环（图标直立、与逆时针唱片反向），盘心白圆底显示未读数字**；badge=0 时只有唱片盘 | `FlowerView` 圆形分支（`drawRecord` → `drawIconRing` → `drawCenterBadge`） |
| **音乐盒** | 左封面 + 中唱片盘 + 右音柱的 96dp 唱片胶囊；**有未读消息（badge>0）时在中间唱片盘上叠加顺时针应用图标环 + 盘心未读数字**；badge=0 时只有封面+唱片盘+音柱 | `FlowerView` `pillMode` 分支（`drawPill` → `drawIconRing`/`drawCenterBadge`） |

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

### 19.194 dev-1036：Qyin Liquid Glass 选择性移植——液态光感层（默认开）

**来源与许可**：参考 [Qyin24/qyin-liquid-glass](https://github.com/Qyin24/qyin-liquid-glass) 的 `assets/android/core`（MIT，Copyright (c) 2026 Qyin24）中液态玻璃光学与指尖光晕思路；其余 Skill/文档/脚本为 GPL-3.0，未引入。本仓用 Kotlin 独立实现，未复制 Java 源码；声明见 `THIRD_PARTY_NOTICES.md`。

**口径（用户 2026-12-23 选择推荐方案）**：新增独立开关「Qyin 液态光感」，**默认开**，只在现有 AGSL 折射与半圆柱罩层之上叠加光感层；关闭时逐像素回退 1.06.08 原材质。不改变 §19.15/§19.16/§19.17 大/小胶囊统一口径，不改变 §19.21 磨砂/透镜/快照三开关语义，不改变 §19.46/§19.47 的折射位移公式与参数打包串。经典玻璃分支不参与。

- `GlassStyle.KEY_QYIN = "glass_qyin_light"`，默认 `true`；宿主进程通过 `EXTRA_GLASS_QYIN` 随 CONFIG 广播同步。
- `QyinGlassFx.drawCoat()`：在 `GlassPillDrawable` 的 `drawCylinderGlass()` 之后、描边之前，用胶囊轮廓裁切叠加两束柔光：左上定向主高光（斜向线性渐变，峰值约 16% 白）+ 右下背光侧窄冷反光（峰值约 7% 冷白）。不新增位图，不增加截屏/抓帧。
- 无快照/无系统模糊时照常叠加光感层；不改变 `fill`、`glass`、`stroke` alpha 口径。

### 19.195 dev-1036：Qyin 清透度（0–100，默认 0）

- `GlassStyle.KEY_QYIN_CLARITY = "glass_qyin_clarity"`，默认 0；`EXTRA_GLASS_QYIN_CLARITY` 同步宿主。
- `GlassGpu.draw(..., clarity = 0..1)` 新增 `uClarity` uniform；`AGSL` 中 `k = min(kRaw * (1 - 0.20 * clarity), band * 0.55)`，`fresAdd = fres * uFres * (1 - 0.36 * clarity)`；对应 Qyin `clarity` 的 `gain*=1-0.2*clarity / rim*=1-0.36*clarity` 口径，并保留 §19.46 的防折叠上限 `k <= 0.55*band`。
- clarity=0（默认）时与原公式逐项一致；仅当「Qyin 液态光感」开时生效，关闭时强制传 0。
- 设置页新增「清透度」滑杆（0–100），实验台新增同项滑杆。

### 19.196 dev-1036：Qyin 指尖光晕（按压/拖动跟随，只加绘制层）

- `GlassStyle.KEY_QYIN_GLINT = "glass_qyin_glint"`（默认 true）与 `KEY_QYIN_SHINE = "glass_qyin_shine"`（0–100，默认 80）；`EXTRA_GLASS_QYIN_GLINT/SHINE` 同步宿主。
- 新增 `GlassTouchGlow`：全局只读观察触摸，`onTouch` 仅记录屏幕 rawX/rawY 与时间，不返回、不消费、不修改任何事件；按压 140ms 平滑升到 1，抬手/取消 220ms 淡出；淡入/淡出期间按 16ms 重绘已注册的 `GlassPillDrawable`，静止后自动停止。
- `QyinGlassFx.drawGlint()`：以触点为中心画半径 96dp 的柔和白色径向光晕（0x42FFFFFF→透明），再用胶囊路径裁切；`shine` 为强度倍率，抬手后随强度淡出。
- 触摸入口仅在现有处理前追加 `GlassTouchGlow.onTouch(event)`：`MediaIslandView` 容器与音乐按钮、`AppRowPanel.RowWindow.onTouch`、`InboxPanelView` 小面板胶囊、`CapsuleRowWindow` 内容与窗口回调、`HostRowWindow.root.dispatchTouchEvent`、`IslandView` 手势入口。点击/横滑/上下滑阈值、命中区、窗口位置与动画时序一律不变。

### 19.197 dev-1036：设置页与液态玻璃实验台入口

- 设置页「胶囊磨砂」区新增：`Qyin 液态光感` 开关、`清透度` 滑杆、`按压光晕` 开关、`光晕强度` 滑杆；onValueChanged 走 `RowWindowCore.refreshAll()` 与 `BigCapsulePanelHost.refreshMaterials()`，松手走 `IslandBridge.updateConfig` → `ACTION_CONFIG` 同步宿主；不并入 `KEY_GPU` 打包串。
- `液态玻璃实验台（GPU）`：`GlassLabView` 增加 `qyinOn/qyinClarity/qyinShine`（初始取当前设置）、`GlassTouchGlow.onTouch` 触摸观察与 16ms 重绘 ticker，绘制顺序与真实胶囊一致（`GlassGpu.draw(clarity=...)` → `QyinGlassFx.drawCoat/drawGlint` → 描边）；底部新增「清透度」「光晕强度」滑杆和「光感：开/关」切换按钮，「重置」一并恢复 Qyin 默认值。实验台原四个物理滑杆默认值不变。

### 19.198 dev-1036：范围边界与构建

- 不移植 Qyin 的整套 `GlassButton/GlassTabs/GlassSlider/GlassSwitch/GlassFrame` 控件、Canvas `drawBitmapMesh` 主渲染、`GlassStyle.Governor` 自动画质和胶囊缩放弹簧（避免改动命中区、窗口几何与既有 ValueAnimator 时序）。
- 构建标签 `BuildTag.DIAG_BUILD = "dev-1036"`；版本号维持 `1.06.08 (vc608)`，仅作未发布测试包；规格新增 §19.194–§19.198。


### 19.199 dev-1037：Qyin 光感增强（用户确认方案一）

**背景**：dev-1036 真机重启后确认已加载（诊断 `build dev-1036`、`cls=false lens=true`），用户把清透度拉到 100%、光晕强度 100% 仍觉得「没什么变化」；截图里原有罩层高光把 16% 白光感盖住，观感偏乳白。用户选择按方案一增强静态光感与按压光晕。

- `QyinGlassFx.drawCoat()` 主高光峰值由 0x2A（约 16%）提高到 0x4D（约 30%），顶部柔光带加宽（0.10/0.25/0.47 衰减节点），右下冷色反光峰值由 0x1B 提高到 0x33（约 20%）；仍用胶囊轮廓裁切，不改 AGSL 折射位移与三开关。
- 覆盖 §19.194 中的峰值描述；不新增位图、不增加截屏/抓帧、不改命中区与窗口几何。

### 19.200 dev-1037：清透度默认值改为 55

**用户确认**：清透度默认调到 55；只影响没有手动保存过该滑杆的安装，已手动保存的值（如用户测试时设的 100）不强制覆盖。

- `GlassStyle.DEFAULT_QYIN_CLARITY = 55`；`qyinClarity()` 的 prefs 默认值、`applyHostConfig` 默认值、宿主 `hostQyinClarity` 初始值、`DynamicIslandHook` CONFIG 缺失 extra 回退与 `GlassPillDrawable` 读取失败回退统一使用该常量。
- 液态玻璃实验台「重置」时 `qyinClarity` 恢复 `DEFAULT_QYIN_CLARITY`（55）；设置页已有滑杆读取当前存储值。
- 覆盖 §19.195 的默认 0 描述；`clarity=0` 时仍逐项保持旧公式。

### 19.201 dev-1037：按压光晕增强与诊断补全

- `QyinGlassFx.drawGlint()` 半径由 96dp 提到 112dp，径向渐变峰值由 0x42（约 26%）提到 0x61（约 38%），中间节点 0x29；仍由 `shine` 0–100 倍率控制，抬手 220ms 淡出不变。
- 诊断「胶囊样式」行补充 `Qyin=开/关/清xx/晕xx`，便于确认 App 设置值；构建标签 `BuildTag.DIAG_BUILD = "dev-1037"`，版本仍维持 `1.06.08 (vc608)`，仅未发布测试包。


### 19.202 dev-1038：按压整颗胶囊光晕（用户确认：整面 + 内缘 + 指尖）

**用户要求**：按压胶囊时不要只有指尖局部光斑，要让整颗被按下的胶囊都有光晕。用户在三种效果中选择「整面 + 内缘 + 指尖」。

**口径**：
1. `QyinGlassFx.drawGlint()` 仅在触点落在本胶囊 `r` 内时触发（沿用原判定）；先以胶囊轮廓裁切，再铺整面纵向柔光：顶部约 32% 白 → 上部约 18% → 中下部约 14% → 底部约 24%，让整颗胶囊随按压缩放整体提亮。
2. 在轮廓内再画一圈 12dp 宽的内缘高光（实际显示内侧约 6dp），峰值约 40% 白，勾出整颗胶囊的边缘光晕。
3. 保留原 112dp 指尖径向光斑（峰值约 38% 白）作为跟手热点；三层一起乘以 `GlassTouchGlow.intensity()` 与 `光晕强度`（0–100%），保持 140ms 淡入 / 220ms 淡出。
4. 只有手指命中的那一颗胶囊发光，其他已注册胶囊因触点不在自身 `r` 内不绘制；仍由现有「按压光晕」开关总控。
5. 不改变命中区、手势阈值、窗口几何、动画时序；经典玻璃不参与；`BuildTag.DIAG_BUILD = "dev-1038"`，版本维持 `1.06.08 (vc608)`，仅测试包。


### 19.203 dev-1039：指尖光斑改冷蓝光晕 + 白芯（浅色胶囊可见性修复）

**背景**：dev-1038 真机确认整颗胶囊会亮，但用户看不见指尖光斑。原因：胶囊底色很浅，整面柔光后已接近白色，原白色径向光斑（峰值 38% 白）只贡献几个亮度级。

**口径（用户确认方案一）**：
- `QyinGlassFx.drawGlint()` 的指尖径向渐变改为：中心 `0xE6FFFFFF`（白芯）→ 中段 `0x6686D7FF`（冷蓝光晕）→ 外圈 `0x00A8E4FF` 透明，节点 0 / 0.45 / 1；仍以 `intensity × 光晕强度` 缩放整体 alpha。
- 半径由 112dp 收回 96dp，让冷蓝光晕集中在指尖附近；仍随手指 rawX/rawY 移动、140ms 升 / 220ms 淡出。
- 整颗胶囊的整面柔光、12dp 内缘光晕、命中判定和「按压光晕 / 光晕强度」控制逻辑不变；覆盖 §19.201 的 0x61 白色光斑描述。
- `BuildTag.DIAG_BUILD = "dev-1039"`，版本维持 `1.06.08 (vc608)`，仅测试包。


### 19.204 dev-1040：取消胶囊外圈光晕，只保留指尖光晕（用户确认：只保留指尖光晕）

**口径**：
1. `QyinGlassFx.drawGlint()` 删除 dev-1038 引入的整面柔光（纵向渐变铺满）与 12dp 内缘亮边，只保留指尖径向光晕：白芯 `0xE6FFFFFF` → 冷蓝 `0x6686D7FF` → 外圈透明，半径 96dp。
2. 仍仅在触点落入本胶囊 `r` 内时绘制，并裁切在胶囊轮廓内；随手指移动，140ms 升 / 220ms 淡出，受「按压光晕」开关和「光晕强度」滑杆控制。
3. 覆盖 §19.202 的整面 + 内缘层；不改命中区、手势、窗口几何、现有罩层与 Qyin 静态光感层。
4. `BuildTag.DIAG_BUILD = "dev-1040"`，版本维持 `1.06.08 (vc608)`，仅测试包。


### 19.205 dev-1041：修复设置滑杆拖动导致 App 崩溃（稳定性修复）

**问题（dev-1040 12:17 系统日志）**：拖动设置页滑杆触发 `RowWindowCore.refreshAll()` 时抛 `java.util.NoSuchElementException`（`WeakHashMap$HashIterator.nextEntry`），App 进程被杀。另一处旧崩溃为 `GlassSnapshot.notifyViews` 的 `IndexOutOfBoundsException`（`ArrayList` 并发重入），与同一弱引用集合无锁访问有关。

**修复口径（不改任何视觉/交互规则）**：
1. `RowWindowCore.allRows` 由 `WeakHashMap` 包装集合改为 **加锁的 `ArrayList<WeakReference<RowWindowCore>>`**；`refreshAll()` 在锁内清理空弱引用并拷贝出强引用快照，锁外逐个 `refreshBackground()`，避免 `WeakHashMap` 迭代时弱键被 GC 清理抛异常，也避免回调重入修改集合。
2. `GlassSnapshot.views` 新增 `viewsLock`；`register()`、`obscurerRects()` 清理与 `notifyViews()` 均加锁访问；`notifyViews()` 先在锁内生成强引用快照，再在锁外 `invalidate()`，消除并发清理/重入导致的越界。
3. 不改变任何 Qyin 光感、按压光晕、磨砂、透镜、快照开关、设置项与命中区规则；`BuildTag.DIAG_BUILD = "dev-1041"`，版本维持 `1.06.08 (vc608)`，仅测试包。


### 19.206 dev-1042：修复 UI 注入宿主大胶囊在桌面壁纸上的折射采样停在旧位置

**现象（12:30 桌面截图）**：宿主音乐大胶囊在桌面 y≈1288 落位（高约 159px），胶囊内玻璃折射却仍是屏幕约 y≈687 的壁纸内容（上方窗帘/窗户/帽子区域），不是胶囊背后的毛绒玩偶。12:20 诊断中宿主窗口已移到 y=-24，但 `GlassGpu.lastUniforms` 的 `大: off=100,687` 仍停在旧落位，行板绘持续累加却未反映新位置。

**根因**：宿主行窗的 `HostRowWindow.invalidateGlassForMove()` 只对行 View 及行背景 Drawable 做 invalidate，Flyme 上 `updateViewLayout` 挪窗后行背景 `GlassPillDrawable.draw()` 仍可能不重录，AGSL `uOffset` 停在上一落位；另外 `HostBigRowFactory.create()/bind()` 会先挂一枚无 `posProvider` 的 `capsulePlate` 背景，若某条路径漏掉 `HostRowWindow.applyBackdrop()`，`GlassPillDrawable.screenPos()` 会退回已过期的 `root.layoutParams.y`，同样停在旧坐标。

**改动（仅宿主注入行窗与诊断；不改 App 自绘/API 桌面折射的绘制、采样或背景链路）**：
1. `HostRowWindow.invalidateGlassForMove()` 保留 `row.background?.invalidateSelf()` 与 `row.invalidate()`，补 `root.invalidate()`（与 `refreshGlass()`、App 侧 `invalidateRowGlass()` 同一重画口径）；`place()` / `dragTo()` / `springBack()` 每次挪窗均走该入口，使 AGSL `uOffset` 随实时 `params.y` 更新。
2. `HostBigRowFactory.create()/bind()` 不再挂无 `posProvider` 的 `GlassStyle.capsulePlate(...)` 背景；宿主行背景统一由 `HostRowWindow.applyBackdrop()` 设置带实时窗口坐标 provider 的 `bigrow` 背景，杜绝退回旧 `root.layoutParams.y` 的路径。
3. 仅诊断：`GlassPillDrawable` 对 `bigrow` 记录最近一次实际 draw 的屏幕坐标 `bigRowLastDrawPos`、坐标来源 `bigRowLastPosSrc`（prov/fallback）与时间；`HostRowWindow` 记录最近一次挪窗目标 `lastMoveDiag`；`IslandSystemUiHost` 注入诊断追加 `行采:` 与 `行移:`。
4. 不改采样公式、材质参数、动画时长/曲线、命中区和开关默认值；`BuildTag.DIAG_BUILD = "dev-1042"`，版本维持 `1.06.08 (vc608)`，仅测试包。

**验证**：`:app:assembleRelease` 通过；待用户装 dev-1042 后在桌面上下拖动宿主大胶囊/等待让位落位，确认玻璃折射跟当前胶囊背后的壁纸一致，`行采:` 与 `行移:` 同步。


### 19.207 dev-1043：补齐 API 自绘多行大胶囊行级玻璃实时坐标 + 宿主行窗跨帧重绘

**现象（13:27 桌面截图，同一套配置：折射桌面壁纸=开、透镜=开）**：桌面音乐大胶囊在 y≈1582 落位，玻璃里折出的却是屏幕上方 y≈1100-1250 的蓝色娃娃衣料；紧邻的消息胶囊同样采到上方壁纸。胶囊位置被 LiveReserve / 让位下推后，玻璃仍按旧落位采桌面壁纸，偏移量约等于本次下推量。

**根因**：
1. App 自绘（API）大胶囊为多行时（音乐+消息），`MediaIslandView.applyCapsuleBackground()` 逐行调用 `GlassStyle.applyPillBackground()` 没有传 `posProvider`；`GlassPillDrawable.screenPos()` 退回 `rootView.layoutParams.y`（建窗时旧值），窗口每次因 LiveReserve/让位/拖动改变 `params.y` 后，行玻璃仍采旧坐标的桌面壁纸。
2. 宿主注入行窗 dev-1042 的 `root.invalidate()` 在 Flyme 上与 `updateViewLayout` 同帧调用仍可能被 WM transaction 吞掉，需要下一帧再补一次重绘。

**改动（仅坐标传递与重画触发；不改采样公式、材质、动画/默认值，也不改变 API 与宿主各自的壁纸帧来源）**：
1. `MediaIslandView` 新增 `rowGlassPosProvider(view)`：用主窗实时 `params`（`width/gravity/x/y`）加 `view.getLocationInWindow()` 计算行级屏幕左上角；`applyCapsuleBackground()` 的 `rowRegionsActive`、`windowBlurMulti`、非真模糊兜底三条 `applyPillBackground` 均传入该 provider（API 自绘桌面壁纸折射按实时窗口坐标采样）。
2. `windowBackgroundDrawable()` 在 `dialog.window` 为空（悬浮 View 兜底路径）时也改用 `rowGlassPosProvider(host)`，不再传 0,0 provider。
3. `HostRowWindow.invalidateGlassForMove()` 保留原有 `invalidateSelf/invalidate/root.invalidate`，新增每帧最多一次的 `root.post` 下一帧补重画；仅宿主注入行窗，不触碰 API 自绘路径。
4. 诊断沿用 `行采:`/`行移:` 与 `大: off=`；`BuildTag.DIAG_BUILD = "dev-1043"`，版本维持 `1.06.08 (vc608)`，仅测试包。

**验证**：`:app:assembleRelease` 通过；待用户装 dev-1043（并重启/重载 SystemUI）后在桌面确认多行大胶囊玻璃折出的壁纸与胶囊当前背后区域一致。


### 19.208 dev-1044：「折射桌面壁纸」改为背景来源选择，与透镜算法/字色慢帧解耦

**用户口径（2026-12-23，「开始」确认按此整理并实施）**：root/system_server 低延迟实时背景可用于玻璃折射；无障碍、Shizuku 等延迟较高的慢帧不承担跟手实时折射，主要服务背景明暗与字色判定；非 root/无低延迟实时源时用干净桌面壁纸避免持续抓屏延迟、自身胶囊 punchOut 脏帧和旧帧残影。「折射桌面壁纸」切换的是**背景来源**，不是直接关闭透镜折射。

**开关职责重新划分（复用旧键 `glass_snapshot_enabled`，不迁移用户配置）**：
1. `glass_snapshot_enabled` 的 UI 语义改为「桌面壁纸背景源」：开=玻璃位图使用常驻壁纸，不启动 system_server 实时条带与无障碍/Shizuku 玻璃抓帧；关=不读取桌面壁纸作为玻璃位图，若 system_server/root 低延迟条带可用且玻璃路径（透镜或磨砂材质）需要位图，则实时条带继续供折射/快照磨砂。
2. 「透镜/折射」`glass_edge_lens` 仍是 AGSL/柱面位移算法开关；「胶囊磨砂」仍是中间模糊层开关。壁纸源关闭且无实时位图时，透镜没有可采样像素，但窗级系统模糊、底色、描边和高光仍按原材质路径绘制；诊断必须区分「透镜关」与「无背景帧」。
3. 无障碍单次 tone-only 截图、状态栏明暗信号、壁纸明暗采样继续服务字色；慢帧不进入玻璃纹理流水线。`ToneSignal.wallpaperOnly()` 仅在“非 root、无新鲜条带且壁纸源开启”时成立；关闭壁纸源后允许低速 tone-only 取色。壁纸源切换只清对应壁纸/玻璃缓存并刷新字色，不把透镜或系统磨砂开关置为关闭。
4. dev-936 的「经典玻璃 + 磨砂 + 快照三关固定白字」修订为：经典玻璃或磨砂开启、壁纸源开启、存在新鲜低延迟玻璃帧，或已有可用字色信号时恢复自适应；仅在经典玻璃/磨砂/壁纸源均关、无实时玻璃帧且无字色信号时，保留近实色底板上的固定白字兜底，避免无意义反色。
5. `WmFrameProbe`/`GlassSnapshot.adoptStrip()` 不再以壁纸开关作为唯一实时条带门控；改由「非壁纸源 + 透镜需要位图」的实时帧策略门控。`glass_query` 同时回传旧 `snapshot_enabled`（值等于是否允许任一新旧玻璃帧源）和新 `live_strip_enabled`，兼容尚未重启的 system_server 旧探针。
6. 宿主进程沿用 CONFIG 中的 `EXTRA_GLASS_SNAPSHOT` 布尔作为壁纸源字段，不新增跨进程协议；App 推送的共享位图在宿主侧按壁纸源标记为常驻壁纸帧，实时帧按新鲜度使用。dev-1042/dev-1043 的行坐标 provider、下一帧补重绘和 API 自绘采样公式不变。
7. `BuildTag.DIAG_BUILD = "dev-1044"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。


### 19.209 dev-1046：暂停/停止即收音乐胶囊并同步切应用盒

**现象（dev-1045 实测）**：音乐大胶囊点暂停后，要延迟 3～5 秒才收成应用盒。诊断里 `17:00:32.340 CMD CLOSE ... reason=hideCapsule` 后，花直到 `17:00:33.270` 才以 `badge=15 docked=false live=false` 重画。原因有两处：暂停仍沿用 `mediaCollapseMs` 等统一回缩计时；`DockBus.clearMediaDock()` 在大胶囊展开（`mediaDocked=false`）时提前返回，`musicLive` 没被清掉，只能等 5 秒轮询兜底。

**改动（用户 2026-12-23 确认四条）**：
1. 会话回调收到 `PAUSED` / `STOPPED` / `NONE` 时，立即按现有退场流程收音乐行：有消息/下载/导航/其他行时只收音乐行，音乐是唯一行时整窗按现有退场流程收起；不改变其他行与拆窗布局。暂停/停止不再用 `mediaCollapseMs` 延迟收音乐行。
2. `mediaCollapseMs` 仍用于正常播放自动回缩、消息停留、整组倒计时，设置项与取值口径不变。
3. 修复 `DockBus.clearMediaDock()` 的 `!mediaDocked` 提前返回：当前无在播会话时，只要 `mediaDocked` 或 `musicLive` 仍为真，立即清 `mediaDocked` / `musicLive=false` 并调用 `FlowerCarrier.refresh()` 让花当场按角标切到应用盒（有消息留消息花，无消息收花），不等 5 秒轮询。暂停即收收行后也同步刷新一次花，避免宿主注入路径等下一次轮询才变形。
4. 通话胶囊在屏时保留现有通话常驻与暂停态音乐岛处理（不把通话一起带走）；`BUFFERING` / `CONNECTING` / `SKIPPING` 不触发暂停即收（会话监听层也不把 `SKIPPING` 当作无在播）；横滑「暂停并关岛」的 `pausedAway` 口径不改。

`BuildTag.DIAG_BUILD = "dev-1046"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；待真机复测暂停/停止后音乐大胶囊与花上的应用盒是否同拍切换，以及通话、缓冲/切歌、消息/下载/导航行与横滑关岛回归。


### 19.210 dev-1047：修复暂停即收后小面板停在旧底边留下一行空槽

**现象（dev-1046 实测，12-23 17:17）**：音乐播放中暂停后，大胶囊已按 §19.209 立即收起、花已切应用盒，但下方 5 条通知小面板仍从屏幕 y≈392px 开始（旧大胶囊底边 370px + 8dp），顶部多出一整行空槽。诊断显示 `行窗已摘`、`行移=窗y=134 行顶=211`、`行采=1063,211`，即宿主大胶囊已收，小面板落点未回到无大胶囊时的基础 y。

**根因**：小面板在宿主大胶囊退场 230ms 内新开时，`HostInboxPanel.show()` 仍按宿主大胶囊旧底边 370px 算到 392px；宿主收起后 `CarrierState.publish(...visible=false)` 清掉旧底边，但 App 的 `handleAckIntent()` 只在 `snapshot.process=="APP"` 时重排小面板，收到 `HOST/BIG_PANEL` 取消快照后没有再次 `syncHostPanelGeometry()`。`onMediaLayoutChanged` 的 160/360ms 补对齐跑完前若宿主取消快照尚未到达，面板就停旧底边不再上移。

**改动（仅补齐宿主大胶囊收起后的几何同步，不改 §19.209 暂停即收口径/计时/动画/布局）**：
1. `IslandOverlayService.handleAckIntent()` 收到 `process=HOST / role=BIG_PANEL / visible=false` 快照后，立即调用 `syncHostPanelGeometry()`（宿主小面板在屏时）并按需续排 `scheduleRowPanelGeometry()`（App 小面板在屏时）。
2. 同一分支在 140ms、420ms 各补一次强制同步（先清 `lastHostGeomY` 去重），覆盖宿主退场窗尚未摘完、或 `panelGeom` 早于 `panelShow` 到达的竞态。
3. `BuildTag.DIAG_BUILD = "dev-1047"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；待真机复测播放中暂停后小面板应在大胶囊退场完成后上移到基础落点，顶部不再保留一行空槽；同时回归音乐播放/换歌、消息/下载/导航行与横滑关岛。


### 19.211 dev-1048：宿主大胶囊收起后自主回位小面板，补强空行修复

**现象（dev-1047 实测，12-23 17:40 诊断）**：暂停后大胶囊已收、花已切应用盒，诊断 `行窗已摘`、`行移=窗y=134 行顶=211`，但通知小面板仍留一行空槽。说明 dev-1047 的 App 侧重推覆盖不到该路径（若 App 的 `hostPanelActive` 标记未跟上、或 `panelGeom` 早于 `panelShow` / 晚于补拍，宿主面板仍停在旧底边）。

**改动（对象只限宿主小面板回位，不改 §19.209 暂停即收、计时、动画、布局口径）**：
1. `IslandOverlayService.handleAckIntent()` 收到 `HOST/BIG_PANEL/visible=false` 后，`panelGeom` 重推不再依赖 `hostPanelActive`：直接按 `hostPanelY()` 计算 y/w 发送给宿主（140/420ms 各补一次），并记一条 `宿大收后重推` 诊断；App `rowPanel` 在屏时同时重置轮询。
2. `HostInboxPanel` 记录最近一次 App 推来的几何目标 `lastGeomY/lastGeomAt`；新增 `rebaseAfterHostBigHidden(ctx)`：宿主大胶囊不在屏、App 大面板底边为 0、且面板当前 y 仍低于目标时，优先回落到 App 新鲜推来的更靠上落点（兼容实况让位），否则回落到配置基位 `IslandSystemUiHost.hostPanelBaseY()`（竖屏 yDp、横屏按布局换算）。
3. `HostBigCapsule.hide()` 在记下 `hiddenAt` 后按 260/560/900/1500ms 四拍调用自主回位，覆盖小面板在退场后新开、App 几何消息丢失或乱序的竞态；面板已收/新大胶囊已起/App 大面板在屏时自动跳过。
4. `BuildTag.DIAG_BUILD = "dev-1048"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；待真机复测播放中暂停后通知小面板顶部不再留空行，并回归音乐播放/换歌、消息/下载/导航行与横滑关岛。


### 19.212 dev-1049：横滑暂停立即切花为应用盒，音乐展开即切音乐盒

**现象（dev-1048 实测，12-23 17:51 诊断）**：音乐胶囊左右横滑暂停后，胶囊已按手势淡出，但花上的音乐盒仍停留数秒才变成应用盒（`注入花 收:17:51:22 ... live=false` 晚于手势）；`最后在屏几何` 仍带旧音乐行/按钮信息。

**根因**：横滑暂停走 `markPausedAway()` 异步 `pause()` 并立即 `hideMusicOnly()`；独占音乐行时 `hideMusicOnly()` 立刻进 `hideInternal()` 注销 `MediaController` 回调，PAUSED 回调经常收不到。`markPausedAway()` 只清了 `DockBus.musicLive` 没刷新花；`HostBigMirror.postHide()` 又把旧 `lastModel.mediaLive=true` 塞进收起快照，宿主 `showFlowerOnly()` 因此把花重画成音乐盒，直到后续轮询才发现不在播。

**改动（仅横滑暂停收花与收起快照媒体态，不改 §19.209 暂停即收/手势动画/布局口径）**：
1. `MediaIslandView.markPausedAway()` 清 `DockBus.mediaDocked/musicLive=false` 后立刻 `FlowerCarrier.refresh(... "横滑暂停切应用盒")`，不等 PAUSED 回调。
2. `MediaIslandView.collapse()` tail 的 `stillPlaying` 改判 `!pausedAwayGate.isAway && sessionStatePlaying()`，与 `hideInternal()`/`hideMusicOnly()` 同口径，防止 `pause()` 尚未落地时把花写回音乐盒。
3. `HostBigMirror.postHide()` 的收起快照不再沿用上一帧展示模型的媒体态，改用当下 `DockBus.mediaDocked/musicLive`，宿主 `hideHostBig -> showFlowerOnly` 当场按应用盒画花。
4. `MediaIslandView.show()` / `showFromSession()` 复用已有窗口（`ensureWindow` 提前返回）时补同步 `DockBus.musicLive = playingNow`；播放态变化或音乐行新出现时立即 `FlowerCarrier.refresh(... "音乐展开即时切音乐盒")`，补齐「展开也慢」——不能再等 5 秒轮询才把花从应用盒变音乐盒。
5. `BuildTag.DIAG_BUILD = "dev-1049"`（未出包，改动并入 dev-1050），版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；待真机复测音乐胶囊左右划暂停后，胶囊淡出与花切应用盒应同拍完成，不再等 3～5 秒；音乐展开时花也应即时切音乐盒；回归点暂停、上下滑、横滑多行音乐行。


### 19.213 dev-1050：横屏游戏点花强制唤出音乐岛；截屏调用移出主线程

**现象（dev-1048 实测，12-23 18:00 诊断 + 横屏截图）**：
1. 横屏游戏（QQ飞车）里点花没有唤出音乐岛胶囊，诊断 `最近一条：18:00:06 点花后音乐岛仍未能显示（建窗失败？）`、`大胶囊面板：无窗口`，但 `在播=true`、队列 9 条。
2. 同份诊断 `主线程卡=4287ms（最近4286ms@44s前 共3次）`，时间正落在 17:59:44~17:59:48 的窗口截屏失败/回退整屏那 4.3 秒，期间展开/收起/触摸全部被主线程冻住；用户反馈「展开和收起都慢」。
3. `注入花 收` 在 18:00:23 仍为 `live=false`，18:00:25 `画花刷新` 却已 `在播=true`，说明复用窗口展开音乐时花上音乐盒没同步（§19.212 第 4 条）。

**根因**：
1. `MediaIslandView.ensureWindow()` 无条件执行 `if (GameGuard.isSuppressed() && !GameGuard.isVideoScene()) return false`，用户点花走 `force=true` 也被横屏游戏守护拦住，直接返回「音乐岛建窗失败」。
2. `LiveWindowA11yService.requestShot()` / `requestToneShot()` 在调用线程直接执行 `AccessibilityService.grab()/takeScreenshot()`；`ensureFresh`、点花前字色预取等主线程调用方会同步等系统截屏。横屏游戏/切屏时系统截图可卡 4 秒，主线程随之冻结，窗口/手势事件全部延后。窗口截图失败回调在主线程再次调用整屏 `takeScreenshot` 也有同样风险。
3. 18:00 诊断的 `主线程卡` 与抓帧史时间吻合，是「展开/收起都慢」的直接原因，不是动画时长常量问题（不改 320/230/240ms 等既有动画口径）。

**改动（仅放行用户强制展开与截屏线程下放，不改动画时长/布局/守护自动规则）**：
1. `MediaIslandView.ensureWindow()` 增加 `force: Boolean = false`；仅 `!force` 时受横屏游戏守护拦截；`show()`、`showFromSession()` 把用户点花/强制展开的 `force` 传入。自动弹出仍按原口径被游戏守护拦截。
2. `LiveWindowA11yService` 新增单线程 `bc-a11y-shot-call` 截屏调用线程与 `bc-a11y-shot-cb` 回调线程；`requestShot()` 在工作线程执行 `grab()`，`requestToneShot()` 在工作线程发起 `takeScreenshot`，字色回调也在工作线程处理；`requestShot` 用锁串行收批，`grabRunning` 防止系统卡住时排队堆积。
3. `shotCallback.onFailure` 的窗口失败回退整屏调用改投 `shotExec`，不再在主线程同步等第二次 `takeScreenshot`。
4. 同步 §19.212 第 4 条的音乐展开花态刷新；`BuildTag.DIAG_BUILD = "dev-1050"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；待真机复测：横屏游戏点花能强制唤出音乐岛胶囊且可正常展开/收起；主线程卡不再出现 4 秒级、展开/收起响应恢复；横屏自动弹出守护（不点花）仍不弹；音乐展开/横滑暂停后花态即时切换。


### 19.214 dev-1051：音乐大胶囊继续拆分（宿主镜像模型 / 行常驻规则 / 按钮触摸命中）

**目标**：继续把 `MediaIslandView`（音乐大胶囊）中可独立的职责抽成模块，保持现有布局、计时、防抖、动画与回缩口径不变，不调整动画时长。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaHostMirrorModel.kt`：承接宿主镜像模型组装——落位 y/宽度优先级、实况让位夹取、通话/音乐/下载/消息四类行快照、入场时刻续跑、`lastClampY` 与 96px 封面缩图缓存；`MediaIslandView.mirrorModel()` 改为通过 `Host` 适配器调用 `build()`，原 `mirrorModel()/mirrorArt()` 实现删除。
2. 新增 `MediaIslandRowResidency.kt`：承接各行常驻规则表、常驻行判定与阻挡回缩行名拼接；`MediaIslandView` 保留薄封装供计时/诊断调用。
3. `MediaButtonBinder.containsTouch()` 承接音乐按钮原始坐标命中判断；`MediaIslandView.hitsButton()` 改为直接委托。
4. `BuildTag.DIAG_BUILD = "dev-1051"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归音乐岛展开/收起、宿主镜像落位与实况让位、四类行回缩/常驻、音乐按钮点击与横滑手势。


### 19.215 dev-1052：音乐大胶囊行/窗玻璃材质同步拆分

**目标**：继续按模块拆出 `MediaIslandView` 的材质职责，行为、布局、模糊口径与动画时长不变。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaRowMaterials.kt`：承接拆窗行透明、逐行真模糊、多行快照玻璃、单行窗级真模糊之间的材质切换，以及行字色/图标着墨、行级玻璃实时窗口坐标取样、主窗背景 Drawable 与 `refreshMaterials()` 重刷流程。
2. `MediaIslandView` 保留 `rowRegionsActive/windowBlurMulti/windowBlurOn/windowBlurApplied` 状态字段，通过 `MediaRowMaterials.Host` 适配器提供窗口、行视图与状态读写；原材质方法改为薄委托。
3. `BuildTag.DIAG_BUILD = "dev-1052"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归多行/单行/拆窗场景玻璃背景、横屏分层透明度、明暗字色切换与配置刷新材质。


### 19.216 dev-1053：音乐大胶囊行几何与通话计时拆分

**目标**：继续从 `MediaIslandView` 拆出只读几何计算和通话秒表，不改窗口高度动画、拆窗移动、通话状态机或计时口径。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaRowGeometry.kt`：承接可见行集合、行间距/堆叠高度、`visibleHeightDp()` 与含拆窗行实际底边的 `visibleBottomPx()` 计算；`MediaIslandView` 保留薄委托，`DockBus` 入场/收批高度优先级保持原样。
2. 新增 `MediaCallTimer.kt`：承接通话计时文本、每秒刷新 Runnable 与宿主镜像补推；`callStartedAt/callBaseSub` 仍由主类持有并通过 `Host` 读写。
3. `BuildTag.DIAG_BUILD = "dev-1053"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归多行/拆窗高度与小面板让位、消息/下载/通话行增减、通话计时与宿主镜像秒数刷新。


### 19.217 dev-1054：音乐大胶囊诊断文本与场景外观口径拆分

**目标**：继续从 `MediaIslandView` 拆出只读诊断拼接和横屏/视频外观判定，不改变诊断字段、压暗条件、静止透明度或窗口同步流程。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaIslandDiagnostics.kt`：承接 `windowDiag()/contentDiag()/materialDiag()/landscapeDiag()` 与横屏现场落盘；主类通过 `Host` 提供当前行、窗口、拆窗诊断和按钮坐标文本。
2. 新增 `MediaSceneAppearance.kt`：承接 `sceneDim()` 与 `windowRestAlpha()` 的纯判定，视频场景 30% 常量随模块迁移；`syncSceneAlpha()` 的 relayout、拆窗 alpha 与日志仍留在主类。
3. `BuildTag.DIAG_BUILD = "dev-1054"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归诊断导出、横屏/视频场景透明度、宿主镜像 sceneDim 与拆窗 alpha 同步。


### 19.218 dev-1055：音乐大胶囊周期刷新与计时自愈拆分

**目标**：继续从 `MediaIslandView` 拆出 500ms 主循环和自动回缩计时自愈，不改变刷新频率、自愈门槛、CapsuleCountdown 暂停/常驻规则。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaPeriodicTicker.kt`：承接主线程 Handler 周期任务的立即启动、自续延迟与停止。
2. 新增 `MediaCountdownHealer.kt`：承接音乐行在屏但整组计时缺失时的 2s 节流补排；`docked/消息行/root/音乐行/通话常驻/CapsuleCountdown` 判定保持原样。
3. `MediaIslandView.startTick()/stopTick()` 与周期回调改为薄委托，删除 `tickRunnable`、`lastCountdownCheckAt` 内联状态。
4. `BuildTag.DIAG_BUILD = "dev-1055"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归播放进度/场景透明度/字色周期刷新、自动回缩计时自愈与通话常驻不补排。


### 19.219 dev-1056：VPN 大胶囊第二行速率允许同状态增量刷新

**问题（dev-1055 前代码走查 + 用户反馈，12-23）**：VPN/代理常驻通知的上下行速率每秒变化，但 `handleVpnState()` 先调用 `vpnFingerprint()` 剥除速率、时长和数字，再用 `if (old == sig) return true` 去重；导致连接状态不变时，新速率在监听器侧被直接丢弃，大胶囊第二行一直停在首次弹出的文案。

**拟改口径（已经用户确认；只改 VPN 速率刷新去重，不改弹出/收纳/回缩规则）**：
1. `vpnSignature` 继续作为「连接状态指纹」，负责连接、服务器、协议等状态变化与断开文案判定，不恢复每秒弹窗。
2. 新增按通知 key 记录的速率展示签名：状态指纹相同但提取出的 `↑/↓` 速率文案变化时，仍发送 `ACTION_VPN_STATE` 做行内容刷新；速率文本完全相同则不重复发送。
3. 提取不到明确速率时，不把连接时长等每秒变化的裸数字当作速率刷新，仍只按状态指纹变化发送，避免时长造成每秒刷新。
4. 覆盖层沿用 `showDownload()` 既有状态机：VPN 行在屏时原地 `bind()` 更新且不重启回缩计时；行已自动收起时只更新留存的 `downloadContent`，不强制重新弹出；断开或通知确认移除时清掉速率展示缓存。
5. `BuildTag.DIAG_BUILD = "dev-1056"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：编译、签名与资源校验通过；待真机复测 VPN 上下行速率在大胶囊展开期间持续变化，自动收起后不被速率刷新强行顶出，断开仍正常收行。


### 19.220 dev-1057：音乐大胶囊宿主镜像窗口隐身控制拆分

**目标**：继续从 `MediaIslandView` 拆出宿主镜像接管/收回时的窗口隐身动作，不改 mirrorTick 写手判定、回执抖动保护或宿主失败回落规则。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaMirrorWindow.kt`：承接 `setMirrorHidden()` / `applyMirrorWindow()` / `restoreWindowBlur()` / `logMirrorGate()`——主窗与拆窗透明隐身、触摸标记、窗背景与模糊清理、收回自绘时按配置恢复窗级模糊，以及 30 秒节流注入未生效日志。
2. `MediaIslandView` 通过 `Host` 适配器提供当前窗、`wm`、`mirrorMode`、`windowBlurOn` 与 carrier 发布回调；原方法改为薄委托，删除 `mirrorGateLogAt` 内联状态。
3. `BuildTag.DIAG_BUILD = "dev-1057"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归宿主接管隐身/收回自绘、拆窗同步隐藏、窗级真模糊恢复、注入未生效日志节流。


### 19.221 dev-1058：音乐大胶囊屏幕几何与拆窗对齐同步拆分

**目标**：继续从 `MediaIslandView` 拆出落位/宽度计算和拆窗对齐动作，不改任何落位公式、横竖屏口径、实况让位、花对齐或转屏宽度规则。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaIslandGeometry.kt`：承接状态栏高度、安全 y、横竖屏落位、实况占位与花对齐的 `restY()`、窗口/目标宽度、stack 宽度和胶囊目标宽度等尺寸计算；主类保留 `dp()/targetWidth()/restY()` 等薄委托。
2. 新增 `MediaSplitWindowSync.kt`：承接拆窗 x/宽度/场景 alpha 同步，仍跳过 `selfEntering` 的窗；主类保留 `splitXSync` 入场横向跟随循环与日志。
3. `BuildTag.DIAG_BUILD = "dev-1058"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归竖屏/横屏落位、实况让位、花对齐、胶囊宽度设置、转屏拆窗对齐与场景透明度同步。


### 19.222 dev-1059：音乐大胶囊行级入场与消息换字动画拆分

**目标**：继续从 `MediaIslandView` 拆出行级动画编排，不改变入场曲线、起跑点、延时、拆窗双动画互斥或消息换字时长。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaRowAnimations.kt`：承接 `animateExtraRowIn()`、`animateMusicRowIn()`、`animateMessageRowIn()`、`crossFadeMessageTexts()`，保留 `CapsuleAnimator.rowEnter` 参数、`CapsuleEntry.ENTRY_STEP_MS` 延时、拆窗已有入场时跳过行级左入、动画关闭时直接落终态。
2. `MediaIslandView` 保留 `extraInAnimators/musicRowAnimator/messageRowAnimator` 状态字段与取消逻辑，通过 `Host` 适配器提供视图、窗口同步和拆窗查询；原方法改为薄委托。
3. `BuildTag.DIAG_BUILD = "dev-1059"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归附加行/音乐行/消息行入场、消息连发换字、拆窗模式无重复双动画、关闭动画时直接显示。


### 19.223 dev-1060：音乐大胶囊行离场补位动画拆分

**目标**：继续从 `MediaIslandView` 拆分行动画职责，不改变补位曲线、时长、触发时机或窗口同步口径。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaRowReflow.kt`：承接离场前 `topsBeforeHidden()` 记录和 `animateRowReflow()`/`startReflow()` 的一次性 OnLayoutChangeListener 起跑、190ms Decelerate(1.5) translationY 补位动画；保留动画关闭时不动、delta ≤ 1px 跳过、同行动画先取消等口径。
2. `MediaIslandView` 保留 `reflowAnimators` 状态字段，原方法改为薄委托。
3. `BuildTag.DIAG_BUILD = "dev-1060"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归消息/下载行收起后下方行上滑补位、窗口高度同步收缩、动画关闭场景。


### 19.224 dev-1061：窗口跟手复位与回弹动画拆分

**目标**：继续从 `MediaIslandView` 拆分整窗手势回弹职责，不改变回弹曲线、时长、跟手透明度复位和 pendingReflow 直接落新位等口径。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaWindowSpring.kt`：承接 `springWindowBack()`、`resetFollowAlpha()`、`resetWindowFollow()`、`springWindowFollowBack()`，统一通过 Host 访问 root/dialog/params/windowBaseAlpha/pendingReflow/lastSnapshot/animator/restY()/relayout()；保留 `RowGesture.springWindow` 参数、`pendingReflow` 落新位、根层与窗体层 alpha 同步复位、以及 `resetWindowFollow` 清 translation/alpha 后 relayout 的原逻辑。
2. `MediaIslandView` 保留原 animator 状态字段，原四个方法改为薄委托。
3. `BuildTag.DIAG_BUILD = "dev-1061"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归整窗跟手松手回弹、未过临界点复位、跟手淡出后透明度恢复、拖拽中实况条数变化落新位。


### 19.225 dev-1062：行退场调度与右出动画拆分

**目标**：继续从 `MediaIslandView` 拆分行退场状态机，不改变重复请求合并、僵尸超时兜底、48ms 批次错峰、拆窗右出及附加行飞出等既有口径。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaRowExit.kt`：承接 `exitRowUnified()`、`startRowExit()`、`flyExtraRowOut()`；保留 `exitInFlight` 判据、`EXIT_MS + 600ms/650ms` 僵尸兜底、窗 alpha ≤ 0.02/0.01 直接收尾、48ms 小批次与 `EXIT_STEP_MS` 错峰、mirrorMode 立即收尾、拆窗 `exitRight` 后 `detachSlot(returnToStack=true)`、附加行 `rowsOutRight` 防重入等原逻辑。
2. 通过 Host 访问退场集合/时刻表/批次状态及 `splitWinOf`/`rowWindowSync`/`detachSlot(returnToStack=true)`/`finishExit`；`MediaIslandView` 保留全部状态字段，`exitRowUnified`/`flyExtraRowOut` 改为薄委托。
3. `BuildTag.DIAG_BUILD = "dev-1062"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归单行退场、多行同拍错峰、重复请求合并与僵尸自愈、宿主接管期立即收尾、拆窗/附加行右出及行补位。


### 19.226 dev-1063：手势命中与行/窗归属判定拆分

**目标**：继续从 `MediaIslandView` 拆分出手势命中与行级窗体同步的路由判定，不改变命中阈值、动画目标选择或透明度同步口径。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaRowRouting.kt`：承接 `resolveRowAt()` 的五行顺序与距离判定（超出整行不命中）、`rowOwnsWindow()` 主窗独占判定、`isSplitRow()` 拆窗判定、`rowWindowSync()` 的拆窗/主窗/共窗三路同步回调；保留窗/View 位移二选一、`windowBaseAlpha` 乘积及 `relayout(followSplit=false)` 原逻辑。
2. `MediaIslandView` 伴生中 `EXTRA_NONE/EXTRA_CALL/EXTRA_DOWNLOAD/EXTRA_NAV` 由 private 改为 internal 供同包模块引用；原方法改为薄委托。
3. `BuildTag.DIAG_BUILD = "dev-1063"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归音乐/通话/下载/消息/导航行点击命中、拆窗与独占主窗横滑跟手、共窗行动画不改窗体、横屏视频透明度基准。


### 19.227 dev-1064：宿主大胶囊退场时序与小面板锚点同步

**问题**：4 大 4 小同拍到点时，App 在 4ms 内同步隐藏音乐/下载/消息三行；宿主大胶囊因主线程忙约 150ms 后才拿到折叠快照 `rows=4→1` 并开始逐行右出。小面板仍按超时判定时刻 + `(exitRows-1)*60+60` 计算延迟，结果提前约 120～140ms 收起，出现“小面板先没、大胶囊还在飞”的退场错位。

**改动**：
1. `HostBigCapsule.show()` 在 `removed` 非空、真正调度逐行 `exitRight` 前，通过既有宿主事件直连回传 `row_exit_start:<宿主 uptime>:<行数>`；不改逐行右出顺序与延迟。
2. `IslandOverlayService.dispatchHostBigEvent()` 识别该事件并调用实例 `onHostBigRowExitStart()`，以宿主真实退场起点为锚点计算小面板剩余延迟：`起点 + (行数-1)*EXIT_STEP_MS + PANEL_EXIT_GAP_MS - now`，到点收起。
3. `requestHostPanelHide()` 在需要延迟时先登记 pending，并按原 `delay` 挂兜底：宿主未回传/旧链路时仍在原时刻收起，不悬挂；新面板出现或再次请求时清理旧 pending 与兜底。
4. 保留 `EXIT_MS=230ms`、`EXIT_STEP_MS=60ms`、`PANEL_EXIT_GAP_MS=60ms` 及大胶囊退场动画不变；HIDE 诊断日志追加 `锚点=` 字段（宿主退场 / 请求兜底 / 立即）。
5. `BuildTag.DIAG_BUILD = "dev-1064"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；重点回归 4 大 4 小同拍整组到点时大胶囊与 3 条小胶囊的逐行错峰退场顺序、宿主忙时小面板等待锚点、宿主无回传时 180ms 兜底、触摸中重排与延迟期间新面板 epoch 保护。


### 19.228 dev-1065：行级手势淡出与回弹动画拆分

**目标**：继续从 `MediaIslandView` 拆分单行手势结束后的行级动画，不改变手势阈值、动画时长、曲线或透明度口径。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaRowFlyOut.kt`：承接 `fadeRowOutInPlace()`、`springRowBackX()`、`springRowBack()`；保留拆窗行/独占主窗/共窗三路 `fromAlpha` 取值、主窗跟随后的 `p.x/p.y/p.alpha/root.alpha` 还原与 `relayout(followSplit=false)`、动画关闭时直接复位、`rowFlyAnimator` 取消与清空时机。
2. 通过 Host 访问 params/root/windowBaseAlpha/rowFlyAnimator、`rowWindowSync`、拆窗查询、`layoutX/restY`、最近快照 xDp/yDp 与 `resetRow`；`MediaIslandView` 保留 `rowFlyAnimator` 状态字段，原三个方法改为薄委托。
3. `BuildTag.DIAG_BUILD = "dev-1065"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归横滑未过阈值回弹、纵滑未过阈值回弹、过阈值原地淡出、拆窗/独占主窗跟手后的几何与透明度还原、动画关闭场景。


### 19.229 dev-1066：主窗落位重排拆分

**目标**：继续从 `MediaIslandView` 拆分主窗纵向落位职责，不改变实况让位、宿主直落、转屏/配置重排、动画时长或诊断口径。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaRootReflow.kt`：承接 `noteLand()`、`skipReflow()`（2 秒同因节流）、`reflowForLiveReserve()`（手势中记 pending、宿主接管直落、普通路径 `shiftY` 190ms/90ms、动画后 230ms 补推主体）、`reflowForConfig()`（重读配置、落 y/x/宽、同步拆窗 x/宽、场景透明度、清字色缓存、刷新材质、mirrorTick 与转屏持久化）。
2. `MediaIslandView` 保留 `pendingReflow/lastSnapshot/reflowAnimator` 状态字段与原方法薄委托；`lastLandY/lastSkipAt/lastSkipWhy` 诊断状态迁入模块。
3. `BuildTag.DIAG_BUILD = "dev-1066"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归实况卡片出现/消失时的让位、宿主接管直落、拖拽期间 pending 后补排、转屏与位置/宽度调整立即重排。


### 19.230 dev-1067：音乐展示入口与门控拆分

**目标**：继续从 `MediaIslandView` 拆出 `show()`/`showFromSession()` 的展示门控与唤起顺序，保持所有抑制条件、自动弹出、整组超时防复活（1500ms）、会话/播放跃迁解除、渲染与补推时机不变。

**改动（纯结构拆分，行为不变）**：
1. 新增 `MediaShowGate.kt`：承接 `show(notification…)` 与 `showFromSession(controller…)` 完整流程，包括划走暂停门控、`force` 解除抑制、`mediaAutoPop`、新会话/新播放、整组超时后 1.5s 防抖、收起态仅 `force` 或暂停→播放重展、建窗后同步花态/计时/渲染/兜底填充/新行左入与 `mirrorTick()`。
2. `MediaIslandView` 以 `showGate` 懒加载适配器提供状态读写与既有方法调用，对外 `show()`、`showFromSession()` 变薄委托；`musicReviveHoldMs` 常量迁入模块 `REVIVE_HOLD_MS`。
3. `BuildTag.DIAG_BUILD = "dev-1067"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归通知/会话两条拉起路径、划走暂停与手动收起抑制、自动弹出关闭、整组超时后同曲刷新、点花 `force` 展开、花态渲染与消息+音乐同窗复用。


### 19.231 dev-1068：建窗/收起/手势三大模块拆分与统一宿主管理

**目标**：把主类剩余的三个大方法一起拆出，并把新模块纳入统一宿主管理；不改布局、动画时长、手势门槛、退场锚点/错峰与任何业务口径。

**改动**：
1. `MediaWindowFactory.kt`：承接 `ensureWindow()` 的横屏守护、旧窗复用几何更新、透明容器/音乐行/消息行/导航·下载·通话附加行构建、窗口参数、承载回退、材质登记、点击/手势挂接、行/封面/标题/按钮字段就绪、入场与转屏持久化。
2. `MediaHideController.kt`：承接 `hideInternal()` 的退场去重与通话常驻、仅音乐行收起、整组状态/计时/附加行/拆窗撤除、`teardown()` 全字段清理与生命周期通知、全拆窗分组右出（0/60/120/180 错峰与兜底）、整窗右出（230ms 与 240ms 兜底）及 `exitSeq` 防旧回调误摘新窗。
3. `MediaSwipeDismiss.kt`：承接 `attachSwipeDismiss()` 的幽灵手势吞掉、按槽位命中、按钮/通话圆钮放行、多指防误判、整窗/单行跟手、VSYNC 合并、横滑原地淡出、上滑淡出与回弹、附加行点击、整组拖动释放及松手补落位。
4. `MediaCoreModules.kt`：作为三个核心执行模块的统一实例入口；`MediaIslandView` 保持唯一状态所有者，三个模块共享同一宿主实例、不复制运行状态；主类仅保留薄委托。
5. `BuildTag.DIAG_BUILD = "dev-1068"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**结果**：`MediaIslandView.kt` 从 6231 行降至 5024 行（本轮再减 1207 行），新增三模块 377/384/517 行与统一入口 16 行。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归首次建窗与旧窗复用、横屏游戏守护、消息+音乐+附加行同窗、手动/自动/手势收起、分组右出与小面板联动、主窗上滑/横滑/下拉回弹与多指打断。


### 19.232 dev-1069：音乐岛点花不显示的实例/宿主绑定修复

**现象（dev-1064 现场）**：点花后音乐大胶囊 Window 已建、行窗入场动画完整跑完，但诊断显示 `大胶囊面板：无窗口`、实况让位 `落位跳过 没有窗参（这局没建大胶囊窗）`，宿主镜像 `写手=宿主(已武装未隐身)｜lastSig=空｜最近ACK=从未回执｜补拍=0/30`，屏上只剩宿主花与消息小面板；点花展开的 `ENTRY` 日志与诊断读取的 `BigCapsulePanelHost.peek()` 不是同一实例时与现场完全吻合。

**根因**：
1. `IslandNotificationListener` 自己缓存了一份 `mediaIsland`。承载模式切换 / 消息建窗失败重建走 `BigCapsulePanelHost.reset()` 换新实例后，监听器仍对已销毁的旧实例 `showBest()`；实况让位、诊断页读的是新实例（无窗口/无窗参），旧实例的宿主镜像 provider 又可能在重建时被解绑或指向别的实例，导致宿主永远收不到首帧，App 侧也因镜像武装态/隐身态错位而两边都不画。
2. `HostBigMirror.provider` 没有实例归属：`reset()`/旧实例销毁后仍可能指向旧实例；`mirrorTick()` 只在 `!mirrorArmed` 时 `bind`，跨局残留 `mirrorArmed=true` 会跳过重新绑定。
3. 收窗 teardown 只复位 `mirrorMode`，没有清 `mirrorArmed/mirrorArmedAt`，下一局沿用上一局的武装态与时间戳。
4. `showBest()` 通知/会话路径在 `bindControllerDirect()+renderFromSession()` 补完歌名/封面后没有重推 `mirrorTick()`，宿主首帧可能是空标题/无封面；`refreshFromSession()` 只更新本地行也未推宿主。
5. 宿主快照模型只按行 `visibility==VISIBLE` 判在线；拆进独立 `CapsuleRowWindow` 的行应由行窗承载状态兜底。

**改动**：
1. `IslandNotificationListener` 去掉 `mediaIsland` 缓存，统一改为只读 `BigCapsulePanelHost.peek()` / `obtain()`；`onDestroy()` 走 `BigCapsulePanelHost.reset()` 同步清空持有者引用。
2. `HostBigMirror` 增加 `boundOwner` 归属与 `isBoundTo(owner)`/`unbind(owner)`；`bind()` 记录 owner；诊断新增 `归属=当前实例/旧实例/无`。
3. `MediaIslandView.mirrorTick()`：进入宿主接管分支时无条件校验 provider 归属，不属于当前实例就重新 `bind(this, ...)`；`mirrorArmedAt` 缺失时补齐；模型未就绪日志加入 `关/退/参/音/信` 现场并按现场签名解除限频；`destroy()` 解绑 provider 并清武装/隐身态。
4. `MediaHideController.teardown()`：收窗时同步清 `mirrorArmed=false`、`mirrorArmedAt=0`、`mirrorWaitLogAt/Sig`。
5. `showBest()` 两条路径补内容后各补一次 `mirrorTick()`；`refreshFromSession()` 刷新后补一次 `mirrorTick()`。
6. 新增 `hostRowShowing(row, showing)`：行 `VISIBLE` 或已挂独立行窗 `win.hasRow()` 即视为宿主模型在线行。
7. `BuildTag.DIAG_BUILD = "dev-1069"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；回归点花展开（通知有/无两条路径）、宿主首帧含歌名封面、承载切换/重建后不落旧实例、连续两局展示武装态不残留、拆窗行宿主快照在线判定。

### 19.233 dev-1070：多系统灵动岛样式测试台（纯预览）

**目标**：在测试台新增独立视觉预览页，对照 HyperOS / iOS / Material Expressive / ColorOS / Liquid Glass 样张；第一版只做静态模拟数据，不接真实通知、媒体会话、宿主窗口，不改任何真实胶囊口径。

**改动**：
1. 新增 `IslandStyleLabActivity.kt`、`IslandStyleLabView.kt`，并在 `AndroidManifest.xml` 注册不可导出的 NoActionBar Activity；`MainActivity` 现有「液态玻璃实验台（GPU）」下方新增入口「多系统灵动岛样式实验台」。
2. 首版 6 个标签页：当前基准、HyperOS、iOS、Material、ColorOS、Liquid。每种展示收起态 + 展开态静态样张；支持「双态 / 收起态 / 展开态」切换与「棋盘 / 当前壁纸」切换，不写设置、不申请通知/媒体权限。
3. Liquid 预览使用 `IslandStyleLabView` 内独立 AGSL：圆角 SDF、边缘弯折带、SDF 法线位移、双光源边缘高光、三通道/七通道色散切换；参数滑杆为弯折高度 8–32dp（默认 24）、位移强度 8–36dp（默认 24）、色散 0–100（默认 55）、双高光 0–100（默认 70）。仅在实验台内绘制，不修改 `GlassGpu.kt`、`GlassStyle.kt`、`GlassPillDrawable.kt` 或 `QyinGlassFx`。
4. 其它 5 种样式全部用 Canvas 静态绘制模拟数据（音乐标题/封面/进度与 HyperOS 下载行）；不接入真实通知解析、不引入新依赖、不复制 LiquidTab 源码。
5. 不改真实通知/音乐/下载/通话展示逻辑、背景采源开关、字色规则、命中区、窗口几何、320/230/240ms 等动画时长及退场链路。
6. `BuildTag.DIAG_BUILD = "dev-1070"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译、签名与资源校验通过；真机进入实验台切换 6 个样式、双态/收起/展开、棋盘/壁纸、Liquid 四个滑杆与三/七通道色散；确认现有液态玻璃实验台与真实音乐胶囊点花展开/收起不受影响。

### 19.234 dev-1071：通知中心玻璃化只读结构探针

**背景**：用户提供 Flyme 通知中心与快捷控制中心截图，询问能否把系统通知中心/控制中心改成胶囊 AGSL 材质。评估结论为不能直接对通知行、媒体卡或整个面板 View 挂现有 `RenderEffect`：AGSL 会把通知文字、按钮、图标和 RemoteViews 内容一起作为输入，容易产生文字扭曲、点击区域错位和内容可读性下降；后续若做，应只替换/叠加卡片背景层并保留原生内容绘制。Flyme 私有通知行、媒体卡、QS 磁贴和亮度音量滑块层级需先通过真机结构确认。

**本版范围（用户选择“只读探针”）**：
1. 新增 `ShadeSkinProbe.kt`，仅在 SystemUI 进程读取通知面板窗口、通知行、行背景候选、内容容器、媒体槽和 QS/亮度音量候选的类名、资源 ID、宽高、屏幕坐标、alpha 与背景 Drawable 类型；不替换背景、不修改文字颜色、不拦截触摸、不 hook 动画或通知生命周期。
2. `LiveCardProbe.scanShadeRow()` 遍历窗口时调用探针；探针按 root 1.5s 节流，仅处理宽 ≥700、高 ≥900 的可见全屏窗口，单次外层遍历最多 650 节点/14ms，通知行内部最多 180 节点/7ms，避免影响通知栏滑动。
3. 最多保留 3 个窗口结构摘要，总摘要约 1500 字；`DynamicIslandHook.hostDiag()` 增加 `通知皮肤探针=` 字段，随宿主自检/pong 诊断回到 App 诊断页。
4. 不改 `GlassGpu.kt`、`GlassPillDrawable.kt`、背景实时帧/壁纸采样、字色判定、通知卡片布局、QS 行为、媒体控制、窗口几何和动画时长；本版不实现通知中心玻璃皮肤。
5. `BuildTag.DIAG_BUILD = "dev-1071"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**验证**：`:app:assembleRelease` 编译通过；安装后需重启 SystemUI 使 LSPosed 新代码生效，分别下拉停留通知中心和快捷控制中心，再在 App 诊断页复制宿主诊断。预期可看到 Flyme 通知行/背景/内容、媒体卡及 QS 容器的真实类名与资源 ID；若当前页面无命中，摘要会明确显示“通知行=未命中”或“控制中心槽”为空，需按真机结果扩展资源匹配。

### 19.235 dev-1072：通知卡片背景层 AGSL 玻璃（实验，默认关）

**状态**：用户 2026-12-24 回复「好的」确认本条目 11 项；已按本条实施（实施落点见后）。

**目标**：把胶囊同款 AGSL 折射玻璃用到 Flyme 通知中心的通知卡片背景层。通知文字、图标、按钮、布局和触摸仍由系统原生 View 绘制；本版只做通知行（dev-1071 实测普通通知与 Flyme 媒体卡都是 `ExpandableNotificationRow` + `NotificationBackgroundView[backgroundFlyme]`），快捷控制中心 QS 不在本版。

**依据**：dev-1071 探针命中 `ExpandableNotificationRow` / `NotificationBackgroundView[backgroundFlyme]`（`backgroundNormal/backgroundDimmed` 0x0）/ `status_bar_latest_event_content` / `actions_container`；FlymeStatusBarSizer、flyme-mod（均 MIT）在同一 `NotificationBackgroundView` 上验证过 `mBackground`、`mCornerRadii`、`mClipCornerRadius`、`mDrawableAlpha`、`mClipTopAmount`、`mClipBottomAmount`、`setCustomBackground(Drawable)` 等入口。本版不引入 flyme-mod 的 `FlymeEffectDrawable` 私有实现；借鉴字段/思路若复制片段需保留 MIT 版权声明。

**对照统一管理**：复用 `GlassGpu`（AGSL）、`GlassStyle.gpuParams`（厚度/折射率/弯折带/菲涅尔/清透色）、`GlassSnapshot`（屏幕帧源）；不新建材质常数，不另写一套采样/动画/几何。

**拟改条目**：
1. **新增开关**：设置页新增「通知中心玻璃皮肤（实验）」，默认**关闭**；关闭时不装 hook、不创建 Drawable，零行为变化。
2. **新增 `ShadeGlassSkin.kt`**（SystemUI 进程）：挂 `com.android.systemui.statusbar.notification.row.NotificationBackgroundView` 的 `draw(Canvas)`（并以 `onAttachedToWindow` / `setCustomBackground(Drawable)` / `setActualHeight(int)` 做刷新观察）；只读现有字段 `mBackground`、`mCornerRadii`、`mClipCornerRadius`、`mDrawableAlpha`、`mClipTopAmount`、`mClipBottomAmount`、`mExpandAnimationRunning` 等取得圆角与裁剪状态。
3. **只换背景层**：不替换通知 View、不碰 `ExpandableNotificationRow` 内容树 / RemoteViews / 点击 / PendingIntent；不拦截触摸，不改通知排序、高度、间距和圆角。
4. **AGSL 材质**：调用现有 `GlassGpu.draw`，参数取 `GlassStyle.gpuParams`；圆角用通知卡自身 `mClipCornerRadius/mCornerRadii`（不自定几何）。沿用现有磨砂口径：磨砂开 = 中间原生模糊 + AGSL 边缘折射带；磨砂关 = 整面 AGSL 折射；tint/alpha 沿用 `GlassStyle` 现有取色，不改字色。
5. **背景帧源**：复用 `GlassSnapshot` 现有的屏幕帧（与胶囊同一份快照/新鲜度门槛），按通知卡屏幕坐标映射；**不新增采源、不改「折射桌面壁纸」开关/采样/字色口径**。快照不可用、过期或尺寸不符时该卡片回退原生背景，不画空白玻璃。
6. **原生背景处理**：玻璃成功绘制时跳过/隐藏 `NotificationBackgroundView` 自身 `mBackground`（含 Flyme `BackgroundBlurDrawable` 系统模糊）的绘制，避免双层叠加；失败、关闭、回退或状态变化时原样恢复。
7. **静止态门控**：仅通知面板展开、卡片完整可见（`mClipTopAmount/mClipBottomAmount` 为 0、非展开动画、非滑动/拖动、alpha>0）时画玻璃；其余状态回退原生。Flyme 的 320/230/240ms 等既有动画、手势与展开收起时长不改。
8. **字色口径不变**：不改通知正文/标题/按钮/图标颜色与对比逻辑，不引入既有字色明暗判定；需要时只调玻璃底色 alpha。
9. **诊断**：`ShadeSkinProbe` / `hostDiag()` 增加 `通知玻璃=命中n/绘制n/回退n/失败原因`；不新增诊断页。
10. **不触碰**：控制中心 QS/亮度音量、媒体控制逻辑、`GlassGpu.kt`、`GlassPillDrawable.kt`、`GlassStyle.kt`、`GlassSnapshot.kt` 的现有行为与公共口径；不引入新依赖。
11. `BuildTag.DIAG_BUILD = "dev-1072"`，版本维持 `1.06.08 (vc608)`，仅测试包；不 commit/tag/push。

**实施落点（2026-12-24）**：
1. 设置页（`MainActivity`）在「透镜/折射（物理折射）」下方新增「通知中心玻璃皮肤（实验）」开关，写 `GlassStyle.KEY_SHADE_GLASS = "shade_glass_skin_enabled"`，默认 `false`；切换即 `IslandBridge.updateConfig` 下发。
2. 新增 `ShadeGlassSkin.kt`（SystemUI 进程）：`hookSystemUi` 只 `ShadeGlassSkin.prepare(cl)` 记 ClassLoader，**从未打开过开关时不挂 hook**；CONFIG 首次带来 `EXTRA_SHADE_GLASS=true` 才挂 `NotificationBackgroundView#onDraw(Canvas)` 的 before+after 双钩子（打开后再关闭只停止绘制、直接回退原生）；另挂 `NotificationShadeWindowView#dispatchTouchEvent` 做 260ms 触摸门控。只读字段 `mClipCornerRadius/mCornerRadii/mDrawableAlpha/mClipTopAmount/mClipBottomAmount/mExpandAnimationRunning`（反射失败按默认值降级，不崩）。
3. 只画背景层：磨砂开（`GlassStyle.enabled=true`）时原生 `onDraw` 照画（保留 `mBackground` / Flyme 系统模糊），之后叠 `GlassGpu.draw(edgeOnly=true, tint=liveTint)` 边缘带；磨砂关时在 `onDraw` 之前画 `GlassGpu.draw(edgeOnly=false, tint=snapshotTint)` 整面，**返回成功才 `resultSet` 跳过原生 `onDraw`（mBackground 不再画）**，失败/无帧/无透镜则原样走原生。不改内容树、RemoteViews、点击、排序、高度、间距、圆角；不改字色。
4. 材质与帧源：`GlassStyle.gpuParams`（厚度/折射率/弯折带/菲涅尔/硬亮线/色散）+ `GlassStyle.qyinOn/qyinClarity` 作 `clarity`，与胶囊同一套；帧源走 `GlassSnapshot` 原有 `stripFresh()`/`bitmapUsable()` 门槛与 `GlassStyle.lowLatencyStripEnabled/wallpaperSourceEnabled` 开关；`view.getLocationOnScreen` 定位，按 `stripScale/stripOrigin` 或 `scale/origin` 映射；`fullBand = strip==null && cleanFrame`；成功绘制后 `GlassSnapshot.register(view)`，新帧到达重画。
5. 静止态门控：`isShown`、View+父链 alpha≥0.99、`mClipTopAmount/mClipBottomAmount==0`、`!mExpandAnimationRunning`、`mDrawableAlpha≥250`、触摸后 260ms 内不画、屏幕几何（x,y,w,h）与上一次不同不画并 `postInvalidateOnAnimation` 等静止补帧；不满足一律回退原生。手指抬起 280ms 后定时补一帧恢复玻璃。
6. 配置同步：`IslandBridge.EXTRA_SHADE_GLASS="extra_shade_glass"` 随 CONFIG 带；`GlassStyle.applyHostConfig` 增 `shadeGlass` 参数与 `shadeGlassSkin(ctx)` / `hostShadeGlassOn()`；`DynamicIslandHook.ACTION_CONFIG` 落地后调 `ShadeGlassSkin.onHostConfig()` + `invalidateObserved()`，开关切换即时重画在屏通知卡片。
7. 诊断：`hostDiag()` 在 `通知皮肤探针=` 之后新增 `通知玻璃=开关… 挂=… 磨砂=… 画=n(边缘带/整面) 回退=n(门控n 动n 无帧n 无透镜n 败n) err=…`。
8. `BuildTag.DIAG_BUILD="dev-1072"`；其余条目（不触碰 QS/媒体/GlassGpu/GlassPillDrawable/GlassSnapshot 行为，不引依赖，不复制 flyme-mod 的 `FlymeEffectDrawable`）按原样执行。

**验证**：`:app:assembleRelease` 编译通过，zipalign + apksigner 签名校验通过（见交付记录）。真机验证待用户反馈：重启 SystemUI 后下拉通知中心，确认普通通知与媒体卡背景呈 AGSL 玻璃、文字图标清晰无扭曲、点击/滑动/展开收起正常；关闭开关后与原 Flyme 通知中心一致；`通知玻璃=` 显示命中/回退计数。

### 19.236 dev-1073：通知面板在屏时沿用现有低延迟条带供帧

**背景**：dev-1071 诊断（用户当前配置）显示 `玻璃开关：磨砂=false 透镜=true 壁纸源=false 实时条带=true`；通知中心展开时 `系统框架窗探针 … 抓窗=待机 宿主窗=无`、`条带=540x1200(29461ms前)`。`WmFrameProbe.captureDemand()` 只在有可见 `bubblecapsule*` 窗口时抓条带 → 通知中心展开后 1.5s 内条带即过 `stripFresh` 门槛，dev-1072 通知卡玻璃会按 §19.235 第 5 条一直「无帧」回退原生，看不到效果。

**拟改条目（1 条）**：
1. **通知面板在屏按需抓帧**：App `probe_state` 的 `glass_query` 返回增加一个布尔字段 `shade_glass_enabled`（读 `GlassStyle.shadeGlassSkin(ctx)`，不改现有字段）；`WmFrameProbe` 解析它并在 `captureDemand()` 的「宿主胶囊窗在屏」需求之外补一个 OR 条件「`shade_glass_enabled` 为真且通知面板窗（既有 `shadeWs`，ty2040）`visible`」→ 通过后走原有条带抓帧路径（`pickAppWindow` 本就排除 SystemUI 窗，抓的是面板后面的应用/桌面，不抓通知栏自己）；面板不可见或开关关立即恢复原「待机」。诊断 `系统框架窗探针` 的 `抓窗=` 后加 `(通知玻璃)` 标记。**不改**采样精度档位、抓帧节拍/帧率、坐标系、`GlassSnapshot` 新鲜度门槛、「折射桌面壁纸」开关语义与字色口径；不新增采源、不新增通道。

**不做此条的后果**：当前配置（壁纸源关）下通知中心展开期间无新鲜帧，dev-1072 通知卡玻璃基本只会计数「无帧」并回退原生；临时把「折射桌面壁纸」打开可让宿主拿到常驻壁纸帧，但会同时改变胶囊自身的背景来源。

**状态**：用户 2026-12-24 回复「可以」确认本条目；已按本条实施（dev-1073）。

**实施落点（2026-12-24）**：
1. `CapsuleClockProvider.kt` 的 `glass_query` 返回在 `snapshot_enabled` 之后新增 `putBoolean("shade_glass_enabled", GlassStyle.shadeGlassSkin(ctx))`；旧字段一个不动。
2. `WmFrameProbe.kt`：新增 `@Volatile shadeGlassOn` / `shadeGlassDemand`；`queryGlassConfig()` 在读完 `live_strip_enabled` 后读 `shade_glass_enabled`（缺省 false，旧 App 按关）；`captureDemand()` 把 `queryGlassConfig(ctx)` 提到需求判断之前，需求改为 `has(宿主胶囊窗) || (shadeGlassOn && shadePanelVisible())`，`shadePanelVisible()` 复用既有 `shadeWs`（ty2040 弱引用）与 `visible()` 判定；两者都不满足仍 `stripState="待机"`；`!stripLiveOn` 仍 `"实时帧关"`；`pickAppWindow()/pickDesktop()` 与 `grabStripOnce()` 路径原样复用。
3. 诊断：`系统框架窗探针` 的 `抓窗=${stripState}` 后按 `shadeGlassDemand` 追加 `(通知玻璃)`（如 `抓窗=抓帧(通知玻璃) 宿主窗=无 …`）；`宿主窗=` 仍只表示宿主胶囊窗，不含通知面板。
4. 未改：采样精度档位、抓帧节拍 `STRIP_INTERVAL_MS/STRIP_IDLE_MS`、坐标系、`GlassSnapshot` 新鲜度门槛、「折射桌面壁纸」开关语义与字色口径、`GlassGpu`/`GlassPillDrawable`。
5. `BuildTag.DIAG_BUILD = "dev-1073"`，版本维持 `1.06.08 (vc608)`，未 commit/tag/push。

**验证**：`:app:assembleRelease --offline` 编译通过；zipalign + apksigner（v2+v3）签名校验通过；APK 字节级确认含 `shade_glass_enabled`、`dev-1073`、`(通知玻璃)`。真机验证待用户反馈：打开「通知中心玻璃皮肤」后下拉通知中心，诊断应出现 `抓窗=抓帧(通知玻璃)`（或 `抓帧(桌面)(通知玻璃)`）且 `成=` 增长、`条带=` 时间变新；收起通知中心或关开关后回到 `抓窗=待机`。

### 19.237 dev-1074：拖动/滑动通知卡片时保持玻璃

**背景**：用户 2026-12-24 反馈「通知拖动就恢复原样了」；dev-1073 诊断（开关开、磨砂关、壁纸源开）显示 `画=54(整面) 回退=1086(门控1004 动82 无帧0 无透镜0 败0)`，其中 `动82` 即位置变化门控回退（拖动/滑动命中），`门控1004` 合并了裁剪/展开动画/透明/不可见四类。dev-1072 按 §19.235 第 7 条「静止态门控」：触摸后 260ms 内（`touchHoldUntil`）、屏幕几何（x,y,w,h）与上次不同、`mClipTopAmount/mClipBottomAmount>0` 时一律回退原生。拖动/滑动删除通知时这几项几乎必然命中，所以玻璃会一下子闪回 Flyme 原生背景，松手约 280ms 后再回来。

**拟改条目（4 条）**：
1. **去掉「触摸后 260ms 回退」**：`ShadeGlassSkin` 不再因为 `NotificationShadeWindowView#dispatchTouchEvent` 的 DOWN/MOVE/UP/CANCEL 把卡片判为「在动」而回退（删 `touchHoldUntil` 判断与「触摸」计数）；`touchRestore` 只在抬手后补一次 `invalidateObserved()` 重画，不再承担回退恢复。`dispatchTouchEvent` 钩子保留仅用于安排抬手补帧（也可改为不挂，抬手后的位置变动本来就会触发重绘）。
2. **几何变化不再回退，改为按当前位置跟着画**：`prepare()` 里 x/y/w/h 与上次不同时不回退，照常出 `Plan`——`onDraw` 时 `view.getLocationOnScreen()` 已经包含拖动位移，`offsetX/offsetY` 每帧按当次位置重算，`GlassGpu.draw` 的 `rect`/圆角/尺寸不变，玻璃随卡片一起移动（不再 `postInvalidateOnAnimation` 等静止）。`动帧=n` 改为诊断用的「位置变动仍成功绘制」计数（不进出回退合计）。
3. **裁剪态按原生可见区域裁完再画**：`mClipTopAmount/mClipBottomAmount>0` 时不再回退，在 `draw()` 里 `canvas.save()` → `clipRect(0, clipTop, w, h - clipBottom)` → 画同一块全圆角玻璃 → `canvas.restore()`；可见高度不足 2×圆角时半径取 `可见高/2`。`!isShown`、View/父链 alpha<0.99、`mDrawableAlpha<250`、`mExpandAnimationRunning=true` 仍回退原生（展开动画中内容尺寸在变，本版不跟；若实测拖动时 `门控n` 增长，说明命中的是这几项，再据诊断处理）。
4. **不触碰**：不改 Flyme 手势/动画时长（320/230/240ms）/弹簧/排序/高度/间距/圆角，不改字色/图标/点击，不改 `GlassGpu`/`GlassSnapshot`/`GlassStyle`/`GlassPillDrawable` 既有口径，不改帧源与采样；`通知玻璃=` 诊断字段更新为 `画=n(…) 动帧=n 回退=n(不可见n 透明n 展开n 无帧n 无透镜n 败n)`（把原来合并的 `门控n` 拆开：`不可见`=!isShown、`透明`=View/父链 alpha<0.99 或 mDrawableAlpha<250、`展开`=mExpandAnimationRunning）；`BuildTag.DIAG_BUILD="dev-1074"`，版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。

**状态**：用户 2026-12-24 回复「同意」确认本条目 4 项；已按本条实施（dev-1074）。

**实施落点（2026-12-24）**：
1. `ShadeGlassSkin.kt`：删掉 `touchHoldUntil` / `TOUCH_HOLD_MS` 与「触摸中回退」判断；`hookTouch` 仍挂 `NotificationShadeWindowView#dispatchTouchEvent`（before），只在 `ACTION_UP/ACTION_CANCEL` 后 `postDelayed(touchRestore, 280ms)` 补一次 `invalidateObserved()`。`ACTION_DOWN/ACTION_MOVE` 不再做任何事。
2. `prepare()`：`view.getLocationOnScreen(loc)` 每帧照算，几何与上次不同不再回退、不再 `postInvalidateOnAnimation`，把 `moved=true` 带进 `Plan`；只有 `draw()` 成功后才 `动帧++`（不进回退合计）。`offsetX/offsetY` 本来就用当帧 `loc` 重算，玻璃跟着卡片走。
3. 裁剪态：`mClipTopAmount/mClipBottomAmount` 取 `coerceAtLeast(0)` 放进 `Plan`；`visH = h - clipTop - clipBottom < 8` 直接不画（不计回退）；`visH < 2×圆角` 时圆角取 `visH/2`；`draw()` 里 `canvas.save()` → `clipRect(0, clipTop, w, h - clipBottom)` → `GlassGpu.draw(...)` → `canvas.restore()`（`finally` 里恢复）。`mExpandAnimationRunning` → `展开++`；`mDrawableAlpha<250` 或 `alphaOk` 不过 → `透明++`；`!isShown` → `不可见++`（三者都回退原生）。
4. 诊断 `summary()` 改为 `画=n(整面|边缘带) 动帧=n 回退=n(不可见n 透明n 展开n 无帧n 无透镜n 败n)`；`BuildTag.DIAG_BUILD="dev-1074"`，版本维持 `1.06.08 (vc608)`，未 commit/tag/push。
5. 未改：`GlassGpu`/`GlassSnapshot`/`GlassStyle`/`GlassPillDrawable`、帧源与采样、手势/动画时长、字色/图标/点击/排序/高度/圆角。

**验证**：`:app:assembleRelease --offline` 编译通过；zipalign + apksigner（v2+v3）校验通过；APK 字节级确认含 `dev-1074`、`动帧`、`不可见`。真机验证待用户反馈：打开开关下拉通知中心，`画=` 增长；拖动/滑动卡片、裁剪压缩时仍画玻璃（`动帧=` 增长、`回退=` 不再跟着涨）；若拖动仍闪回原生，看 `回退=(不可见n 透明n 展开n …)` 哪一项在涨即可定位。

### 19.238 dev-1075：通知中心↔QS 切换动画期间保持折射玻璃

**背景**：用户 2026-12-24 08:47 反馈「通知中心按住下拉切换到 QS 中心时的动画会把折射切回系统磨砂」，附三张截图：过渡中 QS 磁贴已露出、通知卡仍是 AGSL 玻璃（壁纸透出）；某一帧通知卡整片变成 Flyme 系统磨砂（白雾底）；最后是完整 QS 中心。dev-1074 诊断 `通知玻璃=… 回退=453(不可见0 透明453 展开0 无帧0 无透镜0 败0)` 显示所有回退都来自「透明」这一类（View/父链 `alpha<0.99` 或 `mDrawableAlpha<250`，按 §19.237 第 3 条仍回退原生），其余门控为 0；切换动画里通知区做 alpha 淡入淡出，正好命中它 → `prepare()` 返回 null → 走原生 `mBackground`（Flyme 系统磨砂）。

**拟改条目（3 条）**：
1. **去掉「透明就回退」，改为按 alpha 比例画**：`ShadeGlassSkin.prepare()` 不再因 `alphaOk(view)` 的 `alpha<0.99` 或 `mDrawableAlpha<250` 回退原生。
   - View/父链 alpha 由系统渲染层对整张 View 的绘制结果统一乘算，不用手乘；只有 `NotificationBackgroundView` 自己的 `mDrawableAlpha`（原生只作用于 `mBackground`）需要按比例传给 `GlassGpu.draw(alpha = mDrawableAlpha/255f)`；`mDrawableAlpha < 8`（几乎全透明）时照旧不画、走原生。
   - 磨砂关「整面」路径：仍先画、成功才跳过原生 `onDraw` → 淡入淡出期间卡片背景是「AGSL 玻璃随同 alpha 淡出」，不再变回系统磨砂；磨砂开「边缘带」路径：`after` 叠的折射带同样乘 `mDrawableAlpha/255f`。
   - 父链 `visibility != VISIBLE` 的判定保留，计入「不可见」（不再算「透明」）。
2. **不动其余门控**：`!isShown` → 不可见、`mExpandAnimationRunning=true` → 展开，仍回退原生；若实测 QS 切换动画期间「展开n」也涨，说明 Flyme 该动画置了 `mExpandAnimationRunning`，再单独列条放开，本版不动。手势、动画时长（320/230/240ms）、QS 排布、字色/图标/点击、帧源与采样均不改。
3. **诊断与构建**：`透明n` 改为统计「`mDrawableAlpha<8` 直接不画」的次数；`回退=` 仍为 `(不可见n 透明n 展开n 无帧n 无透镜n 败n)`；`BuildTag.DIAG_BUILD="dev-1075"`，版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。

**状态**：用户 2026-12-24 回复「好」确认本条目 3 项；已按本条实施（dev-1075）。

**实施落点（2026-12-24）**：
1. `ShadeGlassSkin.kt`：删掉 `alphaOk()`（含 `view.alpha<0.99` 与父链 `alpha<0.99` 判断）；换成 `parentVisible(view)` 只查父链 `visibility != VISIBLE`，不过则计入 `不可见`。`mDrawableAlpha<250` 的回退删掉，改 `mDrawableAlpha<8` 才不画（仍计入 `透明`）；其余情况把 `alpha = (mDrawableAlpha/255f).coerceIn(0f, 1f)` 放进 `Plan.alpha`。
2. `draw()` 调 `GlassGpu.draw(...)` 增加 `alpha = plan.alpha`（`整面` 与 `边缘带` 两条路径同用）；View/父链 alpha 不手乘，由系统渲染层对整张 View 统一乘算。
3. 未改：`!isShown`→不可见、`mExpandAnimationRunning`→展开、裁剪态 `clipRect`、位置跟画、`touchRestore`、诊断格式、帧源与采样、手势/动画时长/QS 排布/字色/图标、`GlassGpu`/`GlassSnapshot`/`GlassStyle`/`GlassPillDrawable`。`BuildTag.DIAG_BUILD="dev-1075"`，版本维持 `1.06.08 (vc608)`，未 commit/tag/push。

**验证**：`:app:assembleRelease --offline` 编译通过；zipalign + apksigner（v2+v3）校验通过；APK 字节级确认含 `dev-1075`、`parentVisible`。真机验证待用户反馈：通知中心按住下拉切 QS、QS 回通知中心、淡入淡出期间卡片保持 AGSL 玻璃并随同 alpha 淡出，不再切回系统磨砂；诊断 `透明n` 应大降（只在 `mDrawableAlpha<8` 时涨）；若仍切回且 `展开n` 在涨，说明 Flyme 该动画置了 `mExpandAnimationRunning`，再单列条目放开。

### 19.239 dev-1076：磨砂开启时通知卡原生磨砂层跟随「模糊半径」与底色浓度

**背景**：用户 2026-12-24 10:24 反馈「磨砂层开启，模糊半径到 1 时，通知中心磨砂层遮蔽的还是很厉害」，附截图：磨砂开时通知中心卡片几乎白雾实底（只有右缘露出一点 AGSL 边缘带的壁纸）。原因：按 §19.235 第 3/4 条，磨砂开时通知卡**中间**由 Flyme 原生 `NotificationBackgroundView.mBackground`（`backgroundFlyme` 的 BackgroundBlurDrawable）绘制——它的 tint 是 Flyme 写死的约 70% 不透明白/深色（对照 flyme-mod（MIT）：`NotificationBackgroundOpacity.BLUR_ALPHA = 0xB2`），模糊半径也由 Flyme 自己定（`com.flyme.systemui.utils.MzBlurUtils#setBackgroundBlurDrawable`），**既不读我们设置页的「模糊半径」**（`GlassStyle.radiusDp`，只给胶囊自己窗口的 `Window#setBackgroundBlurRadius` 用），也不读我们的底色浓度 → 滑条拨到 1 没有效果，卡片仍被 70% 白雾盖住（我们的 AGSL 只叠了贴边 20dp 的带）。

**拟改条目（3 条）**：
1. **磨砂开 + 通知玻璃开时改写原生通知卡的 tint 与模糊半径**：`ShadeGlassSkin.installIfNeeded()` 增挂 Flyme 侧方法（只在 `ShadeGlassSkin` 开且 `GlassStyle.enabled(ctx)`（磨砂开）时改参，其余状态原样 `proceed`；只处理 `NotificationBackgroundView` 实例，不碰 QS 磁贴、媒体卡、横屏浮窗）：
   - `NotificationBackgroundView#setBlurBackground(boolean, int color, int)`（before，改 color 参）；
   - `com.flyme.systemui.utils.MzBlurUtils#setBackgroundBlurDrawable(...)`（按声明方法逐个挂：10 参版改 blur 半径、改 color；7 参版只改 color，不碰未知参数）——10 参版 radius 入参按 flyme-mod 同口径（`BLUR_SCALE=10`，即 0.1dp 单位）传 `radiusDp × 10`；
   - `NotificationBackgroundView#setTintForNoBlur(int)` 不改（无模糊兜底保持 Flyme 原样）。
   - **color** 用 `GlassStyle.liveTint(ctx)`（与胶囊磨砂同口径：当前底色 RGB + 按底色浓度算的 alpha，替换 Flyme 固定 0xB2）；**半径**用 `GlassStyle.radiusDp(ctx)`（「模糊半径」滑条从此也管通知卡：1 ⇒ 约 1dp 几乎不糊，60 ⇒ 60dp）。
2. **诊断**：`通知玻璃=` 末尾追加 `磨砂改=n 半径=${r}dp 色=#AARRGGBB`（`磨砂改=0` 表示没触发到）；`挂=` 在挂上后显示 `onDraw+磨砂n`；`BuildTag.DIAG_BUILD="dev-1076"`，版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。
3. **不触碰**：Flyme 动画/手势/圆角/裁剪、通知内容与字色、`GlassGpu`/`GlassSnapshot`/`GlassStyle`/`GlassPillDrawable` 现有口径；「模糊半径」滑条对胶囊窗口的现有作用不变；磨砂关（整面 AGSL）路径不变。

**状态**：用户 2026-12-24 回复「把上面的一起做了」确认 §19.239 与 §19.240 一起实施（dev-1076）。

**实施落点（2026-12-24）**：
1. `ShadeGlassSkin.kt`：`installIfNeeded()` 增调 `hookNativeBlur(cls, cl)`——按方法名 + 参数个数扫 `NBV.declaredMethods` 里的 `setBlurBackground`（3 参且 `(boolean|Boolean, int|Integer, …)`）与 `com.flyme.systemui.utils.MzBlurUtils#setBackgroundBlurDrawable`（7 参 / 10 参），`Hooks.hookFn(m, before, null)` 挂 before；`patchBlurBackground` 改 `args[1]`（color）；`patchBlurDrawable` 只对 `nbvCls.isInstance(view)` 生效，改 `args[4]`（color）、10 参再加 `args[1] = radiusDp × 10`（`MZ_BLUR_UNIT_PER_DP=10`）；`blurPatchCtx()` 要求 `shadeGlassSkin && GlassStyle.enabled`（磨砂开）否则原样放行；`setTintForNoBlur` 未挂。计数 `blurPatched` + `lastBlurInfo`，`summary()` 增 `磨砂改=n 半径=r dp 色=#AARRGGBB`；`挂=` 变为 `onDraw+磨砂n`。
2. `BuildTag.DIAG_BUILD="dev-1076"`。未改：`GlassGpu`/`GlassStyle` 采样、字色、动画、圆角/裁剪、QS 磁贴/媒体/横屏；未 commit/tag/push。

**验证**：`:app:assembleRelease --offline` 编译通过；zipalign + apksigner（v2+v3）校验通过；APK 字节级确认含 `dev-1076`、`setBackgroundBlurDrawable`。真机验证待用户反馈：磨砂开时通知卡不再白雾实底，「模糊半径」调到 1 卡片几乎不糊、往上调变糊；诊断 `磨砂改>0` 说明 hook 命中（若 `磨砂改=0` 而 `挂=onDraw+磨砂n`，说明 Flyme 12.6 实际走了另一条 blur 路径，需按诊断再查）。

### 19.240 dev-1076：厚玻璃手感 —— AGSL 多层厚边 + 厚度联动带宽 + 新默认

**背景**：用户 2026-12-24 10:29 发一张厚透明玻璃块参考图并反馈「我们现在玻璃厚度感不够，可以做到这样的玻璃感觉吗？」。对照现实现（`GlassGpu.AGSL`）：
- 「玻璃厚度」滑条在默认 45（36dp / n1.45）时位移已顶到防折叠上限 `k ≤ 0.55×band`（36×0.31=11.2dp ≥ 11dp），再拨厚度**观感不变**；
- 只有一层边缘位移 + 2px 硬亮线 + 按 y 的半圆柱明暗，没有厚玻璃的「侧壁层次」（倒角高光 / 内壁暗带 / 焦散亮带 / 方向光），所以看起来像薄片；
- 「边缘提亮」默认 0、「色散」默认 20‰ 也偏弱。
参考图是整块 3D 渲染玻璃（透视、多次内反射、环境折射），AGSL 单次 2D 采样做不到全部；能做的是把「厚边层次」做出来，观感接近。已用 Python 离线仿真这套公式给用户看过对比预览（`厚玻璃模拟预览.png`，非真机）。

**拟改条目（4 条，用户「把上面的一起做了」已确认）**：
1. **AGSL 叠「厚玻璃多层厚边」**（`GlassGpu.kt` 的 `AGSL`，新增 uniform `uSlab`，Kotlin 侧 `uSlab = thickDp / GPU_THICK_MAX_DP`，即厚度滑条 0..1）：
   - **外倒角柔光**：贴边 `t≈0.035` 的窄亮带 `exp(-((t-0.035)/0.035)²) × 0.18 × sAtt`；
   - **内壁暗带**：`t≈0.16` 一圈压暗 `exp(-((t-0.16)/0.09)²) × 0.22 × sAtt`（乘 `1-wall`）；
   - **焦散亮带**：`t≈0.46` 的柔亮带 `exp(-((t-0.46)/0.12)²) × 0.085 × sAtt`；
   - **左上方向光**：`dirL = dot(n, float2(-0.55,-0.83))`，`rgb *= 1 + 0.14 × dirL × sAtt`；
   - `sAtt = uSlab × (1 - 0.35 × clarity)`（厚度越大层越强，清透度越高削得越多）；不改采样映射与防折叠上限 `k ≤ 0.55×band`；新层全部用 `x*x` 避免 `pow` 负数风险；`lastUniforms` 追加 `slab=`。
2. **厚度撑开弯折带**：`band = min(max(uBand, uThick × 0.5), hb × 0.85)`——默认 45%→18dp < 带宽 20dp 不变；厚度调大后弯折带随厚度变宽（厚 100 ⇒ 40dp），厚度滑条从「顶到上限后没用」变成真的更厚。
3. **新默认**：`GlassStyle.GPU_DEFAULT` 改 `"70,150,28,30,100,30"`（厚 56dp / n1.50 / 带宽 28dp / 边缘提亮 30% / 硬亮线 100 / 色散 30‰）；加一次性迁移 `ensureSlabPreset`（`glass_gpu_ver=2`）：只把「没存过 / 仍是老默认 `45,145,20,0,100,20`」的升级到新默认，用户自己调过的值不动；`MainActivity.onCreate` 调一次。
4. **构建**：`BuildTag.DIAG_BUILD="dev-1076"`，版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。不触碰：`GlassSnapshot`/帧源、`GlassPillDrawable` 采样与 tint 口径、通知玻璃「磨砂开/关」两条路径与回退门控、字色/动画/圆角/裁剪。

**状态**：用户 2026-12-24 回复「把上面的一起做了」确认（与 §19.239 同包实施）。

**实施落点（2026-12-24）**：
1. `GlassGpu.kt`：AGSL 增 `uniform float uSlab;`；`band = min(max(uBand, uThick * 0.5), hb * 0.85)`；dome 明暗之后、菲涅尔之前插 `wall / caustic / bevel / dirK` 四层（`wt/ct/bt` 平方形式）；Kotlin `draw()` 增 `val slab = (thickDp / GlassStyle.GPU_THICK_MAX_DP).coerceIn(0f, 1f)` → `rs.setFloatUniform("uSlab", slab)`，`lastUniforms` 追加 `slab=`。
2. `GlassStyle.kt`：`GPU_DEFAULT = "70,150,28,30,100,30"`；新增 `GPU_DEFAULT_OLD = "45,145,20,0,100,20"`、`KEY_GPU_VER = "glass_gpu_ver"`（`GPU_VER=2`）、`ensureSlabPreset(context)`；`MainActivity.kt` onCreate 在 `ensureLabPreset` 后调用 `GlassStyle.ensureSlabPreset(this)`。
3. 未改：`GlassPillDrawable.kt`、`ShadeGlassSkin.draw()` 传参、`GlassLabActivity`（实验台自带界面）、帧源/快照、清透度/底色公式、字色/动画/圆角。

**验证**：`:app:assembleRelease --offline` 编译通过；zipalign + apksigner（v2+v3）校验通过；APK 字节级确认含 `dev-1076`、`uSlab`。真机验证待用户反馈：胶囊与通知玻璃应比之前「更厚」（贴边有倒角亮线+内暗带+焦散带+左上受光）；设置页「玻璃厚度」往上拨能看到带宽随之变宽、层次变厚；新默认（70/150/28/30/100/30）在首次打开设置页触发迁移。

### 19.241 dev-1077：通知中心在屏时给通知玻璃抓实时条带（壁纸只做兜底）

**背景**：用户 2026-12-24 11:44 完整诊断（dev-1076）反馈「通知中心采样率好低，背景切换好卡顿」。宿主诊断关键行：`通知玻璃=开关=开 挂=onDraw+磨砂3 磨砂=关 画=13219(整面) 动帧=8681 回退=1423(不可见0 透明1325 展开0 无帧96 无透镜0 败2) 磨砂改=192 半径=6dp 色=#3F4A2C6F`；`玻璃开关：磨砂=false 透镜=true 壁纸源=true 实时条带=false`；`截屏=开 共17张(壁纸 1080x2400) ｜ 条带=无(rx=1575) ｜ 帧源=桌面壁纸 背景=静`；`系统框架窗探针 … 抓窗=待机 宿主窗=无 成=1575 败=0 23fps 耗=22ms`。原因：dev-1044 口径 `lowLatencyStripEnabled = !wallpaperSourceEnabled && glassPath`——「折射桌面壁纸」开着时实时条带被整个停掉（`rx` 24 分钟没再涨），而 dev-1073 §19.236 加的通知玻璃按需抓帧在 `WmFrameProbe.captureDemand()` 里被 `if (!stripLiveOn) { stripState="实时帧关"; return false }` 挡在后面；`ShadeGlassSkin.prepare()` 的 `stripBmp` 也只在 `stripOn` 为真时才取。结果：通知中心玻璃的帧源只有**静态壁纸**（采样率=0），开合通知中心/切应用时背景从当前应用直接换成壁纸，看起来就是「采样率低、背景切换卡」。

**拟改条目（3 条）**：
1. **通知玻璃在屏按需放行实时条带**：`WmFrameProbe.captureDemand()` 里 `if (!stripLiveOn)` 改为 `if (!stripLiveOn && !shadeGlass)`（即「通知玻璃开 + 通知面板在屏」时，即使壁纸源开着也抓条带；宿主胶囊窗在屏仍照旧；有宿主窗走 `抓帧`，没有走 `抓帧(桌面)`）；诊断仍按 `shadeGlassDemand` 追加 `(通知玻璃)`，如 `抓窗=抓帧(通知玻璃)` / `抓帧(桌面)(通知玻璃)`；其它状态（通知面板收起且无宿主窗→待机；真关实时帧→实时帧关）不变。
2. **通知玻璃优先用新鲜条带帧，壁纸只做兜底**：`ShadeGlassSkin.prepare()` 里 `stripBmp` 不再看 `stripOn`，改为 `GlassSnapshot.strip?.takeIf { GlassSnapshot.stripFresh() }`；有新鲜条带就用条带帧（`texScale/origin/fullBand` 整套按条带口径取），没有再用壁纸 bitmap 兜底（`bitmapBmp` 仍要求 `frameSource`，即 `wallOn || stripOn`，壁纸源开着才兜底）；帧源、`磨砂开/关` 两条路径与回退门控、tint 口径不动。
3. **不触碰**：`GlassStyle.lowLatencyStripEnabled`（胶囊自身「壁纸源开=用壁纸、停条带」口径不变，只有通知中心在屏这一段例外）、「折射桌面壁纸」开关语义、抓帧节拍/采样精度档位、`GlassGpu`/`GlassPillDrawable` 现有公式、字色/动画/圆角/裁剪/QS 磁贴；`BuildTag.DIAG_BUILD="dev-1077"`，版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。

**不做此条的后果**：通知中心玻璃只能继续吃静态壁纸帧，采样率恒为 0、开合/切应用时背景突变。

**状态**：用户 2026-12-24 回复「一起做了」确认 §19.241＋§19.242＋§19.243 三条一起实施（dev-1077）。

**实施落点（2026-12-24）**：
1. `WmFrameProbe.kt` `captureDemand()`：门控改为 `if (!stripLiveOn && !shadeGlass) { stripState = "实时帧关"; return false }`（去掉重复的 `queryGlassConfig`）；节拍/精度/状态文案不变，诊断后缀仍按 `shadeGlassDemand` 追加 `(通知玻璃)`。
2. `GlassSnapshot.kt` `adoptStrip()` 两处门控放行为 `!lowLatencyStripEnabled && !shadeGlassSkin`：壁纸源开时只放「通知玻璃按需条带」进来，其余照旧拒收；胶囊取帧仍看 `lowLatencyStripEnabled`（`GlassPillDrawable` 未动，口径不变）。
3. `ShadeGlassSkin.kt` `prepare()`：`stripBmp = GlassSnapshot.strip?.takeIf { GlassSnapshot.stripFresh() }`（不再看 `stripOn`），有新鲜条带优先用它，没有再用壁纸帧 `bitmapBmp` 兜底（`frameSource` 仍为 `wallOn || stripOn`）。
4. 未改：`GlassStyle.lowLatencyStripEnabled`、「折射桌面壁纸」开关语义、抓帧节拍 `STRIP_INTERVAL_MS/STRIP_IDLE_MS`、采样精度档位、坐标系与新鲜度门槛。

**验证**：`:app:assembleRelease --offline` 编译通过，zipalign + apksigner（v2+v3）签名校验通过；真机验证待用户反馈（system_server 侧的 `WmFrameProbe` 改动需重启手机/Zygote 生效，SystemUI 侧需重启 SystemUI）。

### 19.242 dev-1077：枕形/梯台厚玻璃造型（梯形截面 + 四边弧形斜面）

**背景**：用户 2026-12-24 补充「玻璃是梯形的，四边是弧形的」——指参考图那种整块玻璃的体态：中间是平面，四边各有一圈向内收的斜面（截面是梯形：外沿宽、顶面窄），斜面上下两端与四角都是圆弧过渡（枕形/梯台），四边都有受光高光与暗面。对照 §19.240 后的现实现（`GlassGpu.AGSL`）：表面仍是「平面 + 贴边一圈弯折带」，`dome` 明暗只按 `ny`（上下）做、左右边没有受光，法线 `nrm()` 只有面内 2D 法线、没有第三维（高度场）；所以四条边不像梯形斜面，更像贴了圈亮边。

**拟改条目（3 条，复用现有滑条，不新增开关）**：
1. **截面改成梯形 + 圆弧倒角的枕形高度场**：弯折带内 `t = dist/band`（0=外沿，1=顶面），高度 `H(t)` 三段：外圆弧倒角（半径≈0.16）→ 线性斜面（梯形斜边）→ 内圆弧倒角（半径≈0.22）→ `t≥1` 平面；每像素坡度 `dH/dt` 由解析式给出。
2. **3D 法线 + 平行光打光（取代只按 y 的 dome 明暗）**：`N = normalize(float3(n.x*grade, n.y*grade, 1))`，`grade = 厚度比例 × dH/dt × 系数`（面内法线 `n` 来自 `nrm()`，四角自然为 45° 斜法线→圆弧高光）；光向 `L=(-0.55,-0.83,0.60)`，漫反射 `diff=max(dot(N,L),0)`、镜面 `spec=pow(max(dot(N,Hv),0),48)`（Hv=normalize(L+(0,0,1))）。效果：上/左斜面亮、下/右斜面暗，四条边+四角都有一致的弧形高光；`dome` 只保留极弱的整体渐变或去掉。
3. **位移与既有层次对齐**：`off = -n * (k * profile(t))`，`profile` 用梯形斜面的累积位移（斜面上近似线性上升、到内倒角处回到 0），防折叠上限 `k ≤ 0.55*band` 与 `maxOff` 不动；`slab` 的外倒角柔光/内壁暗带/焦散亮带改挂在新法线的 `t` 位置上（倒角亮线→外圆弧、暗带→斜面里侧、焦散→斜面中段），`fresAdd` 改按 `1 - N.z`；`色散/硬亮线/清透度` 口径不变。参数：`玻璃厚度` 管 `grade` 与 k（越厚斜面越陡）、`弯折带宽` = 斜面+倒角水平投影宽度。
4. **构建**：与 §19.241 同包或单独出都可（默认同包 dev-1077）；版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push；不动动画/字色/圆角/裁剪/帧源/回退门控/QS 磁贴。

**不做此条的后果**：玻璃仍只有贴边一圈弯折带 + 上下两段明暗，四边没有梯形斜面与四角弧形受光。

**状态**：用户 2026-12-24 回复「一起做了」确认（dev-1077）。

**实施落点（2026-12-24）**：
1. `GlassGpu.kt` AGSL（`band`、`t`、`nrm()` 之后）：`slOuter = smoothstep(0.0, 0.16, t)`、`slInner = 1.0 - smoothstep(0.76, 1.0, t)`、`slope = slOuter * slInner`；`tilt = clamp(uThick / max(band, 1.0) * 0.45, 0.0, 1.15)`；`N = normalize(float3(n.x * tilt * slope, n.y * tilt * slope, 1.0))`；平行光 `Lv = normalize(float3(-0.55, -0.83, 0.60))`、`Hv = normalize(Lv + float3(0, 0, 1))`；`diff = max(dot(N, Lv), 0)`、`spec = pow(max(dot(N, Hv), 0), 48)`；`liteAtt = (0.35 + 0.65 * slab) * (1 - 0.35 * clarity)`；`shadeK = 1 + (diff - 0.47) * 0.55 * liteAtt` 乘三通道，`specAdd = spec * 0.50 * liteAtt` 加三通道。
2. dome 半圆柱明暗弱化到 30%（`domeK = 1 + (0.10*topLit - 0.15*bottomDark)*0.30`、`+0.05*domeSpec*0.35`）；§19.240 的外倒角柔光 / 内壁暗带 / 焦散亮带三层保留，删去 `dirL/dirK`（方向光交给 3D 法线）。
3. 菲涅尔改按 3D 法线：`fresN = clamp(1 - N.z, 0, 1)`、`fres = pow(fresN, 1.5)`；采样位移 `off`、`k ≤ 0.55*band`、`maxOff` 防折叠上限均未动。
4. 未改：`GlassStyle` 默认 GPU 参数与六个滑条、`GlassPillDrawable`/`ShadeGlassSkin` 既有采样与 tint 口径（仅新增 `ripple` 参数默认 0）。

**验证**：`:app:assembleRelease --offline` 编译通过，zipalign + apksigner（v2+v3）签名校验通过；真机观感待用户反馈。

### 19.243 dev-1077：玻璃质感三选一「透明 / 磨砂 / 纹理」

**背景**：用户 2026-12-24 上传三块玻璃砖参考图（红纹理玻璃 / 清透纹理玻璃 / 磨砂玻璃）并说「纹理，透明 磨砂 都可以选择的」——希望设置里能选玻璃的质感：透明（现款）、磨砂（雾面）、纹理（玻璃内部流纹/水波纹那种折射花纹，像参考图两块纹理砖）。目前只有「胶囊磨砂」开关（开=系统模糊磨砂 / 关=透明整面 AGSL），没有「纹理」这款。

**拟改条目（4 条）**：
1. **新增设置项「玻璃质感」三选一**（`KEY_GLASS_MATERIAL = "glass_material"`：0=透明(默认) / 1=磨砂 / 2=纹理）：设置页在「胶囊磨砂」附近放三枚 chip（透明 / 磨砂 / 纹理），选中写 prefs；`IslandBridge.updateConfig` 新增 `EXTRA_GLASS_MATERIAL` 下发宿主，`GlassStyle.applyHostConfig(material=…)` 存 `hostMaterial`；`GlassStyle.material(ctx)` 宿主/App 通用；`玻璃开关：` 诊断行追加 `材质=透明|磨砂|纹理`。
2. **各档口径**：
   - `透明`：= 现在「胶囊磨砂=关」的整面 AGSL（含 §19.242 枕形/梯台造型），公式不变。
   - `磨砂`：= 现在「胶囊磨砂=开」的口径（中心系统/原生模糊磨砂 + 边缘 AGSL 带）；选「磨砂」时把「胶囊磨砂」开关置为开，选另外两档置为关（两者同一个值，不新增第二个磨砂开关）；通知中心磨砂开路径与 §19.239 的 tint/半径改写沿用。
   - `纹理`：在透明整面 AGSL 之上叠「流纹玻璃」程序化纹理（不采样额外贴图）：`rip(p)` = 2~3 层旋转正弦/值噪声叠加（屏幕坐标，不随窗口动），取梯度 `g = ∇rip`：
     a) 扰动 3D 法线 `N.xy += g * (0.35 * 厚度比例)` → 斜面与平面都出现不规则流纹高光/暗纹；
     b) 扰动采样偏移 `off += g * (6dp × 密度 × 厚度比例)` → 背景像隔着水波纹一样局部扭动（参考图两块纹理砖的波折）；
     c) 强度随「玻璃厚度」比例 ↑、「清透度」↓，不新增滑条；色散/硬亮线/倒角/防折叠上限不变；磨砂开（若同时开）时纹理只作用于边缘带。
3. **不触碰**：现有「胶囊磨砂」开关文案与读写（仍是 `KEY_ENABLED`，只是被「玻璃质感」两档同步）、`GlassSnapshot`/帧源、动画/字色/圆角/裁剪/QS 磁贴；`BuildTag.DIAG_BUILD="dev-1077"`（与 §19.242 同包），版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。
4. 未定待确认：`纹理` 的样式先按「流纹/水波纹」做（参考图红/清两块砖）；若你要的是更规则的冰裂纹/锤纹，回我一句我换噪声函数。

**不做此条的后果**：玻璃只有透明/磨砂两态，没有参考图那种带流纹的纹理款。

**状态**：用户 2026-12-24 回复「一起做了」确认（dev-1077）；纹理样式按「流纹/水波纹」实施（用户未再指定冰裂/锤纹）。

**实施落点（2026-12-24）**：
1. `GlassStyle.kt`：新增 `KEY_GLASS_MATERIAL = "glass_material"`、`MATERIAL_CLEAR/FROSTED/TEXTURE = 0/1/2`、`materialRaw(ctx)`（宿主用 `hostMaterial` 副本，App 用 prefs）、`material(ctx)`（`enabled(ctx)` 为真→磨砂，否则纹理/透明）、`materialName()`、`rippleOn(ctx)`、`syncMaterialWithFrosted(sp, checked)`；`applyHostConfig` 增 `material: Int = 0` 并写 `hostMaterial`。
2. 配置下发：`IslandBridge.kt` 新增 `EXTRA_GLASS_MATERIAL = "extra_glass_material"`，`updateConfig` 里 `putExtra(EXTRA_GLASS_MATERIAL, GlassStyle.materialRaw(context))`；`DynamicIslandHook.kt` ACTION_CONFIG 解析 `material = intent.getIntExtra(EXTRA_GLASS_MATERIAL, 0)` 传入 `applyHostConfig`。
3. `MainActivity.kt`：在「胶囊磨砂」行上方新增「🪞 玻璃质感」三枚 chip（透明 / 磨砂 / 纹理，样式同「快照采样精度」chip）；选档写 `KEY_GLASS_MATERIAL` 且 `KEY_ENABLED = (m == 磨砂)`，再 `forgetAllTone / RowWindowCore.refreshAll / BigCapsulePanelHost.refreshMaterials / IslandBridge.updateConfig`；「胶囊磨砂」开关拨动时 `syncMaterialWithFrosted` 并刷新 chip；诊断 `玻璃开关：` 追加 `材质=透明|磨砂|纹理`。
4. `GlassGpu.kt`：`draw()` 增 `ripple: Float = 0f`、AGSL 增 `uniform float uRipple`；`uRipple > 0.5` 时以 `base = p + uOffset` 算三组正弦流纹梯度 `ripG`（`0.045x+0.021y` / `0.028x-0.052y+1.7` / `0.071x+0.063y+0.9` 的 cos 组合），`off += ripG * (80.0 * (0.30 + 0.70*uSlab) * (1 - 0.45*clarity))`，并把 `ripG * 9.0` 叠进 3D 法线 `N.xy`；诊断 `lastUniforms` 追加 `rip=0/1`。
5. 调用方：`GlassPillDrawable` 两处 `GlassGpu.draw` 与 `ShadeGlassSkin`（`Plan` 增 `ripple`）按 `GlassStyle.rippleOn(ctx)` 传 1f/0f；`GlassLabActivity` 实验台保持默认 0。
6. 未改：`KEY_ENABLED`（胶囊磨砂）读写字面、`GlassSnapshot` 帧源、动画/字色/圆角/裁剪/QS 磁贴。`BuildTag.DIAG_BUILD = "dev-1077"`，版本维持 `1.06.08 (vc608)`，未 commit/tag/push。

**验证**：`:app:assembleRelease --offline` 编译通过，zipalign + apksigner（v2+v3）签名校验通过，APK 字节级确认含 `dev-1077`、`extra_glass_material`、`uRipple`。真机验证待用户反馈。


### 19.244 dev-1078：枕形厚边改「贴边窄环」，消除卡片中部的水平折线

**背景**：用户 2026-12-24 12:50 截图反馈「中间有一条线，应该是枕形的话折线不应该是中间的，应该是四周的」。对照 §19.242 现公式：`band = min(max(uBand, uThick*0.5), hb*0.85)`——用户厚度 87%（`uThick≈191px`）时 `band` 被顶到 `hb*0.85`；通知卡高约 215px（`hb≈108`）⇒ `band≈92px`。而过渡面 `slope = smoothstep(0,0.16,t)·(1-smoothstep(0.76,1,t))` 占 0.16→0.76 段（≈0.6×band≈55px），上下两条斜面在距中线 15px 左右收口，中间只剩一条极窄的平面 ⇒ 3D 法线打光明暗在卡片中部合拢成一条水平折线（截图 card1 y≈922、card3 y≈1714 处亮度 1px 级跳变即此）。胶囊等矮窗同理。

**拟改条目（3 条，不改 §19.242 之外的任何口径）**：
1. **厚边几何/打光专用窄带 `bandV`**：新增 `bandV = min(band, hb * 0.42)`、`tV = clamp(dist / max(bandV, 0.001), 0, 1)`；位移折射继续用原 `band` / `t` / `bend` 不变（防折叠上限 `k≤0.55*band`、`maxOff`、采样偏移、色散均不动）。
2. **枕形截面收窄并贴边**：`slOuter = smoothstep(0.0, 0.12, tV)`、`slInner = 1.0 - smoothstep(0.42, 0.62, tV)`、`slope = slOuter * slInner`；`tilt = clamp(uThick / max(bandV, 1.0) * 0.45, 0.0, 1.15)`；`N = normalize(float3(n.x*tilt*slope + ripG.x*9.0, n.y*tilt*slope + ripG.y*9.0, 1.0))`——斜面只占外缘 ≤0.62×bandV（≤0.26×hb），中间保留平面：215px 高的通知卡 `bandV≈45px`，四边各 28px 内是倒角/斜面环，中部约 159px 为平面，不再合拢出中线。
3. **厚边三层与菲涅尔改用 `tV`**：`wall`（0.16/0.09）、`caustic`（0.46/0.12）、`bevel`（0.035/0.035）的 `t` 换成 `tV`（中心/宽度系数不变），`fres` 仍按 `1-N.z`；dome 半圆柱明暗、tint、`off` 全部不动。`lastUniforms` 追加 `bv=bandV px` 便于诊断。
4. **构建**：`BuildTag.DIAG_BUILD="dev-1078"`，版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。不触碰：§19.243 三档质感与 `uRipple`、GPU 默认与六个滑条、帧源/条带/采样精度、动画/字色/圆角/裁剪/QS 磁贴。

**不做此条的后果**：短卡片（通知卡/胶囊）枕形斜面在中线合拢，始终有一条横贯中间的折线。

**状态**：用户 2026-12-24 看过离线仿真对比图（`枕形玻璃形状演示.png`）后回复「好，右边的」确认采用 §19.244 的贴边窄环方案；已实施（dev-1078）。

**实施落点（2026-12-24）**：
1. `GlassGpu.kt` AGSL：在 §19.242 枕形块开头新增 `float bandV = min(band, hb * 0.42); float tv = clamp(dist / max(bandV, 0.001), 0.0, 1.0);`；`slOuter = smoothstep(0.0, 0.12, tv)`、`slInner = 1.0 - smoothstep(0.42, 0.62, tv)`、`slope = slOuter * slInner`；`tilt = clamp(uThick / max(bandV, 1.0) * 0.45, 0.0, 1.15)`；`N` 公式与 `ripG*9.0` 不变，仅 slope/tilt 用 tv/bandV。
2. 厚边三层改用 tv：`wt=(tv-0.16)/0.09`、`ct=(tv-0.46)/0.12`、`bt=(tv-0.035)/0.035`（系数 0.22/0.085/0.18 与 0.09/0.12/0.035 不变）；`fres` 仍按 `1-N.z`；dome、tint、`off/-n*(k*bend)`、`k≤0.55*band`、`maxOff`、色散、`uRipple` 纹理全部未动。
3. 诊断：`lastUniforms` 在 `band=` 之后追加 `bv=`（Kotlin 侧用同式 `hbPx = min(w,h)/2`、`bandPx = min(max(bandDp*density, thickDp*density*0.5), hbPx*0.85)`、`bandVPx = min(bandPx, hbPx*0.42)`）。
4. `BuildTag.DIAG_BUILD="dev-1078"`，版本维持 `1.06.08 (vc608)`，未 commit/tag/push。未改：§19.243 三档质感与 `uRipple`、GPU 默认与六个滑条、帧源/条带/采样精度、动画/字色/圆角/裁剪/QS 磁贴。

**验证**：`:app:assembleRelease --offline` 编译通过，zipalign + apksigner（v2+v3）签名校验通过；APK 字节级确认含 `dev-1078`、`bandV`。真机验证待用户反馈：通知卡/胶囊中部折线应消失，斜面/受光只在四边一圈，`窗玻璃最近绘制` 可见 `bv=`。


### 19.245 dev-1079：新枕形下重算「弯折带」——与贴边斜面环统一成一条带

**背景**：用户 2026-12-24 13:09 截图（玻璃厚度 54、折射率 160、弯折带宽 0dp、边缘提亮 0、2px 硬亮线 0、色散 0、采样精度 50%），悬浮胶囊内部仍是一大片弯折模糊，反馈「新形状重新计算弯折带」。对照现状：§19.244 只把**打光/厚边三层**收进窄带 `bandV = min(band, hb*0.42)`，而**折射位移**仍用旧 `band = min(max(uBand, uThick*0.5), hb*0.85)` 与 `bend = 1-smoothstep(0,1,t)`：
- 厚度 54% ⇒ `uThick=43.2dp` ⇒ `uThick*0.5=21.6dp`；弯折带宽 0dp 时 `band` 仍被厚度顶到 21.6dp；胶囊半高约 29dp ⇒ `band≈21.6dp`（≈0.74×hb）——位移/采样偏移仍横跨几乎整个胶囊，斜面环（`bandV≈12.2dp`，可见环 0.62×≈7.6dp）和位移带对不上；
- `k ≤ 0.55*band` 的防折叠上限也按旧宽带给（≈11.9dp），大于斜面环本身，边缘偏移反而盖过斜面。
所以要按新形状重算：弯折带=贴边斜面环（同一条带）。

**拟改条目（3 条，不动 §19.244 的枕形剖面系数与 §19.243 质感档）**：
1. **统一成一条带（band 封顶 0.85→0.42 hb）**：`band = min(max(uBand, uThick * 0.5), hb * 0.42)`；删掉 `bandV`，`tv` 直接用 `t = clamp(dist/max(band,0.001),0,1)`——`弯折带宽` 滑条与「厚度×0.5 推导」都直接作用在贴边枕形环上，带不再漫到中部；0dp 语义不变（=按厚度推导）。胶囊示例：厚度 54 ⇒ `band≈12.2dp`（旧 21.6dp）；通知卡 215px ⇒ `band≈16.4dp`（旧 21.6dp）。
2. **位移剖面与防折叠随新带重算**：`off = -n * (k * bend)`、`bend = 1 - smoothstep(0, 1, t)` 结构不变，但 `t` 换成新带（位移只发生在枕形环内，平面中心 `bend=0` 不再位移）；`k = min(kRaw*(1-0.20*clarity), band*0.55)`、`maxOff = hb*0.55` 公式不变、数值随新 band 自动收窄（≤0.55×0.42hb≈0.23hb，仍单调不翻字）；色散三通道偏移、`uTexScale` 不动。
3. **诊断与构建**：`lastUniforms` 的 `band=` 改报生效带（=旧 bv，≤0.42hb），去掉 `bv=`；`BuildTag.DIAG_BUILD="dev-1079"`，版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。不触碰：枕形剖面 0.12/0.42/0.62、3D 法线打光与光向、厚边三层系数、dome/tint/清透度、`uRipple` 纹理、GPU 默认与六个滑条、帧源/条带/采样精度、动画/字色/圆角/裁剪/QS。

**不做此条的后果**：新枕形下「打光是窄环、折射仍是宽带」，胶囊/卡片边缘位移与斜面错位，看起来内部一大片糊、四周斜面却不动。

**状态**：用户 2026-12-24 回复「好」确认 §19.245；已实施（dev-1079）。

**实施落点（2026-12-24）**：
1. `GlassGpu.kt` AGSL：`band = min(max(uBand, uThick * 0.5), hb * 0.42)`（封顶 0.85→0.42 hb）；删除 §19.244 的 `bandV` 与 `tv`，`t = clamp(dist / max(band, 0.001), 0.0, 1.0)` 同时驱动 `bend` 位移折射与枕形剖面（`slOuter = smoothstep(0.0, 0.12, t)`、`slInner = 1.0 - smoothstep(0.42, 0.62, t)`、`tilt = clamp(uThick / max(band, 1.0) * 0.45, 0.0, 1.15)`）、厚边三层（wt/ct/bt 均用 `t`）；`off = -n*(k*bend)`、`k ≤ 0.55*band`、`maxOff = hb*0.55` 公式不变、数值随新带收窄；中心平面 `bend=0` 不再位移。
2. 诊断：`lastUniforms` 的 `band=` 改报生效带（Kotlin 侧 `hbPx = min(w,h)/2`、`bandPx = min(max(bandDp*density, thickDp*density*0.5), hbPx*0.42)`），去掉 `bv=`；文件头与 shader 内 0.85 的注释同步改为 0.42。
3. `BuildTag.DIAG_BUILD="dev-1079"`，版本维持 `1.06.08 (vc608)`，未 commit/tag/push。未改：枕形剖面系数、3D 法线打光与光向、厚边三层系数、dome/tint/清透度、`uRipple` 纹理、GPU 默认与六个滑条、帧源/条带/采样精度、动画/字色/圆角/裁剪/QS。

**验证**：`:app:assembleRelease --offline` 编译通过，zipalign + apksigner（v2+v3）签名校验通过；APK 字节级确认含 `dev-1079`、`hb * 0.42`。真机验证待用户反馈：厚度 54／弯折带宽 0dp 下胶囊 `band≈12.2dp`（诊断 `band=` 约为 33.6px@2.75），位移只发生贴边斜面环、中心平面不再扭曲。

### 19.246 dev-1080：壁纸源开时通知中心也跟随壁纸折射（不再混用实时背景条带）

**背景**：用户 2026-12-24 13:20~13:21 截图（玻璃质感=纹理、胶囊磨砂关、折射桌面壁纸=开、透镜开、通知中心玻璃皮肤开、Qyin 开清透度 100%）反馈「壁纸折射开时，通知中心还是背景折射」。对照 §19.241：dev-1077 起 `ShadeGlassSkin.prepare()` 的 `stripBmp` 不再看 `stripOn`，只要 `GlassSnapshot.strip` 新鲜就优先用实时条带（`WmFrameProbe` 在「通知玻璃开 + 通知面板在屏」按需抓），壁纸帧只做兜底——于是「折射桌面壁纸=开」时胶囊/桌面花岛用壁纸，但通知中心仍在折射后面的应用/桌面实时内容，与开关语义不一致（截图里卡片透出背后应用的文字与图标）。

**拟改条目（3 条，回退 §19.241 的「通知中心优先条带」口径，其余不动）**：
1. **通知中心与胶囊同源**：`ShadeGlassSkin.prepare()` 的 `stripBmp` 恢复为 `if (stripOn) GlassSnapshot.strip?.takeIf { GlassSnapshot.stripFresh() } else null`（`stripOn = lowLatencyStripEnabled(ctx)`，壁纸源开时为 false）——壁纸源开 ⇒ 通知中心只用壁纸帧（`GlassSnapshot.bitmap` + `bitmapUsable`）；壁纸源关 ⇒ 才用实时条带（§19.236 原口径）。
2. **不再为通知中心按需抓条带**：`WmFrameProbe.captureDemand()` 门控恢复为 `if (!stripLiveOn) { stripState = "实时帧关"; return false }`（去掉 `&& !shadeGlass` 放行）；`GlassSnapshot.adoptStrip()` 两处门控恢复为只看 `GlassStyle.lowLatencyStripEnabled(...)`（去掉 `|| shadeGlassSkin` 放行）；`shadeGlassDemand` 诊断后缀保留（仅用于显示面板在屏需求）。壁纸源开时 system_server 不再为通知中心空转抓帧。
3. **构建**：`BuildTag.DIAG_BUILD="dev-1080"`，版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。不触碰：§19.242~§19.245 枕形/厚边/弯折带、§19.243 三档质感与 `uRipple` 纹理、§19.239 磨砂 tint/半径改写、§19.236 通知面板在屏判定与抓帧节拍、`GlassStyle.lowLatencyStripEnabled` 公式、字色/动画/圆角/裁剪/QS。

**不做此条的后果**：开着「折射桌面壁纸」时，通知中心仍折射背后的实时应用内容，和胶囊/开关语义不一致。

**状态**：用户 2026-12-24 回复「一起做了」确认 §19.246 与 §19.247 打包进 dev-1080。

**实施落点（2026-12-24）**：
1. `ShadeGlassSkin.kt` `prepare()`：`stripBmp = if (stripOn) GlassSnapshot.strip?.takeIf { GlassSnapshot.stripFresh() } else null`（`stripOn = lowLatencyStripEnabled(ctx)`）——壁纸源开时通知中心只用壁纸帧 `bitmapBmp`，壁纸源关时才走实时条带。
2. `WmFrameProbe.kt` `captureDemand()`：门控恢复 `if (!stripLiveOn) { stripState = "实时帧关"; return false }`，去掉 `&& !shadeGlass` 例外；`shadeGlassDemand` 诊断后缀保留。
3. `GlassSnapshot.kt` `adoptStrip()`：两处门控恢复只看 `GlassStyle.lowLatencyStripEnabled(...)`，去掉 `|| shadeGlassSkin` 放行。
4. `BuildTag.DIAG_BUILD="dev-1080"`，版本维持 `1.06.08 (vc608)`，未 commit/tag/push。未改：§19.242~§19.245 枕形/厚边/弯折带、§19.243 质感三档与 `uRipple`、§19.239 磨砂改写、§19.236 通知面板在屏判定与抓帧节拍。

**验证**：`:app:assembleRelease --offline` 编译通过，zipalign + apksigner（v2+v3）校验通过；APK 字节级确认含 `dev-1080`。真机验证待用户反馈（`WmFrameProbe` 属 system_server，需重启手机生效）：壁纸源开时下拉通知中心，卡片玻璃应与胶囊一样折射桌面壁纸；诊断 `抓窗=实时帧关`（不再出现 `抓帧(通知玻璃)`）。

### 19.247 dev-1080：设置页取消「胶囊磨砂（中间磨砂层）」开关，磨砂统一由「玻璃质感」三选一控制

**背景**：用户 2026-12-24 13:26 圈出设置页「🫧 胶囊磨砂（中间磨砂层）」开关并指出「胶囊磨砂开关可以取消，上面纹理已经包含磨砂了」——§19.243 的「玻璃质感：透明 / 磨砂 / 纹理」已含磨砂档，再留一个同值的独立开关属于重复入口。

**拟改条目（3 条）**：
1. **删除该设置行**：`MainActivity.kt` 删掉「🫧 胶囊磨砂（中间磨砂层）」整行 `settingRow`（含其 `sw(GlassStyle.KEY_ENABLED, …)` 回调与上方 `divider()` 如需保持间距则保留相邻 divider）；磨砂入口只保留「🪞 玻璃质感」三枚 chip（选磨砂=开，选透明/纹理=关）。
2. **内部口径不变**：`GlassStyle.KEY_ENABLED`（`window_blur_enabled`）仍作为磨砂档的落盘值，`GlassStyle.enabled(ctx)`、`material(ctx)`/`materialRaw(ctx)`、宿主 `EXTRA_GLASS_ON`/`EXTRA_GLASS_MATERIAL`、§19.239 磨砂 tint/半径改写、§19.236/§19.246 帧源、字色判定全部照旧读取它，不改 key 名与下发协议；删除仅被该开关行调用的 `GlassStyle.syncMaterialWithFrosted`（改为 chip 直接写 `KEY_GLASS_MATERIAL` + `KEY_ENABLED`，原有逻辑已在 chip 点击里）；「玻璃质感」行描述文案去掉「同『胶囊磨砂』开关」字样。
3. **文案与构建**：`MainActivity.kt` 其它引用处把「请开『胶囊磨砂』」改为「玻璃质感选『磨砂』」；`BuildTag.DIAG_BUILD="dev-1080"`（与 §19.246 同包，若 §19.246 未确认则本条单独出 dev-1080），版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。不触碰：玻璃质感三档渲染与纹理公式、枕形/厚边/弯折带、帧源/条带、动画/字色/圆角/裁剪/QS、诊断里 `胶囊磨砂：…` 那行输出（仍读 `GlassStyle.describe` 反映内部磨砂状态）。

**不做此条的后果**：设置页「玻璃质感=磨砂」与「胶囊磨砂」两个开关表达同一件事，用户容易困惑。

**状态**：用户 2026-12-24 回复「一起做了」确认（与 §19.246 同包 dev-1080）。

**实施落点（2026-12-24）**：
1. `MainActivity.kt`：删除「🫧 胶囊磨砂（中间磨砂层）」整行 `settingRow`（含 `sw(KEY_ENABLED)` 回调）及其后多余 divider；「玻璃质感」行描述去掉「（同『胶囊磨砂』开关）」；相关注释同步；实验台提示文案改为「真机看效果请在『玻璃质感』选『磨砂』后回桌面」。
2. `GlassStyle.kt`：删除仅被该开关行调用的 `syncMaterialWithFrosted()`；`KEY_ENABLED`（`window_blur_enabled`）、`enabled(ctx)`、`material()/materialRaw()`、宿主 `EXTRA_GLASS_ON/EXTRA_GLASS_MATERIAL`、§19.239 磨砂 tint/半径、帧源、字色判定全部照旧读 `KEY_ENABLED`，未改 key 名与下发协议；「玻璃质感」chip 点击仍写 `KEY_GLASS_MATERIAL` + `KEY_ENABLED`。
3. 诊断里 `胶囊磨砂：${GlassStyle.describe(...)}` 保留；`BuildTag.DIAG_BUILD="dev-1080"`，版本维持 `1.06.08 (vc608)`，未 commit/tag/push。未改：三档渲染与纹理公式、枕形/厚边/弯折带、帧源/条带、动画/字色/圆角/裁剪/QS。

**验证**：`:app:assembleRelease --offline` 编译通过，zipalign + apksigner（v2+v3）校验通过；APK 字节级确认含 `dev-1080`、`window_blur_enabled`，且不含 `syncMaterialWithFrosted`。真机验证待用户反馈：设置页不再出现「胶囊磨砂」行，磨砂仍可由「玻璃质感 → 磨砂」切换并生效。


### 19.248 dev-1081：通知卡左右滑动时玻璃跟着重采样（滑动中每帧刷新背景）

**状态**：用户 2026-12-24 回复「一起挂上吧」（与 §19.249 一并确认）；已按本条实施（dev-1081）。

**背景**：用户 2026-12-24 反馈「通知中心中左右滑动，背景没有跟着变化」。对照 `ShadeGlassSkin`：玻璃在 `NotificationBackgroundView#onDraw` 里按 `getLocationOnScreen()` 算 `offsetX/offsetY`（屏幕坐标采样），但左右滑通知（Flyme 行容器/背景视图用 `translationX` 等**渲染层位移**移动，不一定触发子视图 `onDraw` 重录）时，视图只是把上一帧录好的玻璃整块平移——采样区域不随新位置更新，看起来就是「背景粘在卡片上一起滑、不跟着变」。诊断里 `动帧=` 只在 `onDraw` 再次被调到且坐标变了才涨（竖向拖动因 `clipTop` 变化会重绘，横向滑不会）。

**拟改条目（3 条）**：
1. **滑动位移入口驱动重绘**：`ShadeGlassSkin.installIfNeeded()` 增挂 `android.view.View#setTranslationX(float)`、`setTranslationY(float)`、`offsetLeftAndRight(int)`、`offsetTopAndBottom(int)` 四个位移入口（hook 回调里调 `kick(v)`）：仅当 `ShadeGlassSkin` 开且 `observed`（在屏 NBV 列表）非空时，对每个已观察 NBV 向上走父链（≤6 层）判断 `v` 是否是其祖先/自身，命中则 `nbv.invalidate()`（同一帧多次调用由系统合并，不额外开线程/定时器）。
2. **效果**：左右滑卡片时每帧重走 `onDraw → prepare → getLocationOnScreen`，`offsetX/offsetY` 随新位置更新 → 玻璃按**屏幕坐标**重新采样，透出的背景（壁纸/条带）跟着滑动实时变化，玻璃保持「透窗」而不是整块粘着卡片平移；`动帧=` 计数会随之上涨，便于诊断确认。
3. **构建**：`BuildTag.DIAG_BUILD="dev-1081"`，版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。不触碰：§19.242~§19.248 之外的玻璃公式（枕形/厚边/弯折带/纹理档/磨砂/壁纸源口径全不动）、帧源与新鲜度、通知排布/动画时长/手势/圆角/裁剪/字色/QS。若真机实测 Flyme 滑走用的是其他位移方法（如 `setX/setY` 已走 `setTranslationX`；`layout` 会自然重绘），再按实际补挂。

**不做此条的后果**：左右滑通知时玻璃里的背景纹路跟着卡片硬平移，像贴图而不是透视玻璃。

**实施落点（2026-12-24）**：
1. `ShadeGlassSkin.installIfNeeded()` 在 NBV onDraw / 磨砂 / touch 钩子之外新增 `hookMoves()`：挂 `android.view.View#setTranslationX(float)`、`setTranslationY(float)`、`offsetLeftAndRight(int)`、`offsetTopAndBottom(int)` 四个 before 钩子（`hookWhat` 变为 `onDraw+磨砂3+滑4`）；回调先看 `hasTargets`（`observed` 非空或 `mediaWraps` 非空）短路，命中时沿每个已观察目标向上 ≤9 层判断是否自身/祖先，是则 `invalidate()`（同一帧多次调用由系统合并）。
2. `ShadeGlassSkin.kt` 把 `prepare()` 的帧源/材质/坐标段抽成 `buildPlan(view,w,h,drawRadius,clipTop,clipBottom,moved,glassAlpha)`，NBV 与 §19.249 媒体卡共用；NBV 的字段/裁剪/alpha/门控口径不变。
3. 未改：玻璃公式、帧源/新鲜度、通知排布、动画时长、手势、字色、曲线/裁剪、圆角；`BuildTag.DIAG_BUILD="dev-1081"`，版本维持 `1.06.08 (vc608)`，未 commit/tag/push。

**验证**：`:app:assembleRelease --offline` 编译通过，zipalign + apksigner（v2+v3）校验通过；APK 字节级确认含 `dev-1081`。真机验证待用户反馈：左右滑通知卡时玻璃里的背景随位置实时重采样，诊断 `挂=onDraw+磨砂3+滑4`、`动帧=` 随滑动上涨。

### 19.249 dev-1081：Flyme 通知中心系统媒体卡片也走 AGSL 玻璃

**背景**：用户 2026-12-24 反馈「哔哩哔哩调用的是什么通知样式？」并列 13:52 截图：通知中心顶部那张 MEIZU 20 Pro / 08 / 宅宅迪DvD 白卡（进度条 00:56–02:29，底部播放列表/上一首/暂停/下一首/关闭 5 键）是 Flyme 的「系统媒体卡片」（不是 ExpandableNotificationRow + NotificationBackgroundView 的普通通知），所以当前 NBV onDraw 皮肤挂不到它，保持系统白底；用户随后回复「一起挂上吧」确认也挂上。

**拟改条目（4 条）**：
1. **不猜厂商类名，按结构找媒体卡**：通知面板 `NotificationShadeWindowView#dispatchTouchEvent` 记录面板根 View；在 DOWN/UP/CANCEL 后节流（≥250ms 排队、320ms 后）扫描面板视图树（≤1800 节点、深度 ≤30），候选条件：可见、宽 ≥屏幕宽 78% 且 ≤99%、高 96–300dp、屏幕 y 在屏高 20%–85%、不在 QS/控制中心子树（`QSPanel/QQSPanel/QSContainer/QuickSettings/ControlCenter`）、非 NBV，且（类名/资源名/祖先含 `media/music/player/audio/lyric`，或子树含 `SeekBar/Progress/Slider` 或 id 含 progress/seek）→ 在候选子树（≤3 层、≤180 节点）找覆盖 ≥85% 整卡且有背景 Drawable 的最大 View。
2. **包住媒体卡原生背景 Drawable**：`ShadeGlassSkin.MediaGlassDrawable(host, orig)` 替换其 `background`；`draw()` 在通知玻璃开 + 透镜开 + 非经典 + 有新鲜帧时调用与 NBV 同一套 `buildPlan` + `GlassGpu.draw(edgeOnly=false)`（整面玻璃，tint 与 NBV 同口径：磨砂开取 `liveTint`，否则 `snapshotTint`；clarity/ripple/厚度/折射率/弯折带/清屏度全同）并跳过原生白底；关开关/无透镜/无帧/绘制失败一律回退 `orig.draw(canvas)`，不出现空白；圆角取 `Outline` 半径，取不到回退背景 `getCornerRadius()`，再不行按高度 14% 估。因媒体卡不是 NBV、无原生模糊层，磨砂开时也按整面玻璃画（tint 用 liveTint），不套 NBV 的「中间原生模糊+边缘带」。
3. **与滑动刷新共用机制**：包裹后的媒体卡 View 加入 `mediaWraps` 目标集合，§19.248 的位移 hook 同样对它 invalidate；`GlassSnapshot.register(bg)` 让新帧到达重绘；关开关时 `onHostConfig(false)` 还原 `orig` 背景（仅当当前 background 仍是我们的 wrapper）。
4. **诊断与构建**：`通知玻璃=` 增加 `媒体卡=裹n 画n 退n(类名)`（未命中时 `媒体卡=0(无背景:类名)` 便于下轮定位）；`BuildTag.DIAG_BUILD="dev-1081"`，版本维持 `1.06.08 (vc608)`，仅测试包，不 commit/tag/push。不触碰：普通通知卡 NBV 逻辑、QS/控制中心媒体播放器、`GlassGpu`/`GlassStyle`/`GlassSnapshot` 现有口径、动画时长、字色、布局与点击。

**实施落点（2026-12-24）**：
1. `ShadeGlassSkin.kt` 新增 `hookMoves()/onViewMoved`（§19.248）、`scanMedia()/scheduleMediaScan()`、`containsSeek()/mediaNamed()/isInQs()/findBgView()/wrapMediaView()/mediaRadius()/drawMedia()` 与 `MediaGlassDrawable`；`mediaWraps`（WeakHashMap）、`mediaPainted/mediaFallback`、`mediaInfo` 诊断字段；`hookTouch` 顺手记录 `shadeRoot` 并在 DOWN/UP/CANCEL 触发节流扫描；`onHostConfig(false)` 调 `restoreMediaWraps()`。
2. 未改：QS/控制中心媒体播放器（`QsMediaView` 在 QS 区域被排除）、普通通知 NBV 口径、`GlassGpu/GlassStyle/GlassSnapshot` 现有行为、动画/手势/字色/布局/点击/排序。
3. `BuildTag.DIAG_BUILD="dev-1081"`，版本维持 `1.06.08 (vc608)`，未 commit/tag/push。

**验证**：`:app:assembleRelease --offline` 编译通过，zipalign + apksigner（v2+v3）校验通过；APK 字节级确认含 `dev-1081`。真机验证待用户反馈：重启 SystemUI 后展开通知中心，媒体卡（哔哩哔哩等）变 AGSL 玻璃且进度条/按钮/封面正常可点；诊断 `通知玻璃=… 媒体卡=裹1 画n(类名)`；若显示 `媒体卡=0(无背景:…)`，说明该卡不是背景 Drawable 而是 onDraw 自绘，按类名再补挂。


### 19.250 dev-1082：悬浮胶囊/通知玻璃的实时条带把其他应用的悬浮窗/PiP 小窗也合成进去

**状态**：用户 2026-12-24 回复「开始」确认；已按本条实施（dev-1082）。

**背景**：用户 2026-12-24 14:19 发两张截图：图一是哔哩哔哩悬浮小窗（PiP/悬浮窗）压在聊天界面上，图二胶囊玻璃背景透出了聊天内容，但**没有图一那扇哔哩哔哩悬浮窗**。对照 `WmFrameProbe.captureStrip()`：实时条带只选一扇满足 `type 1..99`、宽≥屏宽65%、高≥屏高35%、非 SystemUI/桌面的最上层应用窗（`pickAppWindow`），再用 `ScreenCapture.LayerCaptureArgs` 只截这扇窗的图层子树；其他应用的悬浮窗（TYPE_APPLICATION_OVERLAY 2038）和尺寸较小的 PiP 小窗被类型/尺寸门槛过滤掉，所以采样底图缺这一层，胶囊与通知玻璃自然折不到它。

**拟改条目（3 条）**：
1. **条带补叠其他应用悬浮窗/PiP 小窗**：`WmFrameProbe.captureStrip()` 仍按现口径选主应用窗并解码为底图；随后在 WMS 窗口表里收集「可见、有表面、包名非 `com.android.systemui`/`com.flyme.systemui`/launcher/本模块 `io.github.wangyuan15.bubblecapsule`、标题非 `bubblecapsule*` 或旧胶囊窗、非桌面壁纸窗」的其他应用窗（覆盖 PiP 小窗（type 1..99 但尺寸不够当主窗的）与 type 2000..2999 的应用悬浮窗），且仅取图层在主应用窗之上（layer > 主窗 layer）的窗；按 layer 从低到高排序，逐个 `resolveSurfaces` + `decodeLayer` 同采样精度解码，按窗口屏幕坐标相对主窗原点 `(e.l - base.l)*scale, (e.t - base.t)*scale` 用 Canvas 合成到底图 strip 上（裁到主窗范围，保留小窗自身透明角）；合成完成后再走原 `finishStrip` 管道。
2. **不动其他口径**：不改主应用窗选择、采样精度档位、抓帧节拍、`GlassSnapshot` 新鲜度/坐标映射、壁纸源开关与桌面壁纸帧、`GlassGpu` 材质参数、通知卡/胶囊排版与字色；不抓 SystemUI/状态栏/我们自己的胶囊窗，避免把胶囊自己拍进背景。
3. **构建与生效**：`BuildTag.DIAG_BUILD="dev-1082"`，版本维持 `1.06.08 (vc608)`，仅测试包不 commit/tag/push。改动在 system_server 的 `WmFrameProbe`，需重启手机（或重启 system_server）生效；诊断 `抓帧顶部结构`/`条带目标` 不变，可在 `stripTarget` 或 `wm` 诊断补充合成的小窗数量（只读诊断字段）。

**实施落点（2026-12-24）**：
1. `WmFrameProbe.kt`：`captureStrip()` 解码主应用窗得到 `bytes/w/h/actualScale` 后调用 `compositeOverlayWindows()`；新增 `collectOverlayWindows(base)`（过滤 `isOwnOrSystemPkg`：本模块 `BuildConfig.APPLICATION_ID`、`com.android.systemui`/`com.flyme.systemui`/`com.flyme.systemuiex`、含 launcher/wallpaper 的包；排除标题 `bubblecapsule*` 与 `legacyCapsuleOverlay`；类型 `1..99` 或 `2000..2038` 且排除 2011 IME/2013 壁纸；`mLayer > base.layer` 且 `visible(ws)`；按 layer 升序）。
2. 合成：把主窗原始字节装进 `Bitmap.createBitmap(w,h,ARGB_8888)` → `copyPixelsFromBuffer`；对每个悬浮窗 `resolveSurfaces` 后 `drawLayerBitmap()` 用 `captureLayerBuffer` + `wrapHardwareBuffer` → 软件 `ARGB_8888` copy → `canvas.drawBitmap(soft, src, dst, FILTER_BITMAP_FLAG)` 画到 `dx=(ov.l-base.l)*scale, dy=(ov.t-base.t)*scale, dst=(dx,dy,dx+ov.w*scale,dy+ov.h*scale)`；全部画完 `copyPixelsToBuffer` 回 `bytes` 再走原 `finishStrip`。
3. 诊断：`stripInfo` 增加 `叠窗=${overlayDiag.take(110)}`（命中时 `叠n[包名|type|wxh@l,t …]`，没命中 `-` 或 `无命中(n)`）；`stripComposeCount` 记录本拍叠了几扇。未改：主窗选择、采样精度、抓帧节拍、GlassSnapshot 新鲜度/坐标、壁纸源、玻璃公式、排版/字色/动画；`BuildTag.DIAG_BUILD="dev-1082"`，版本维持 `1.06.08 (vc608)`，未 commit/tag/push。

**验证**：`:app:assembleRelease --offline` 编译通过，zipalign + apksigner（v2+v3）校验通过；APK 字节级确认含 `dev-1082` 与 `compositeOverlayWindows/drawLayerBitmap/collectOverlayWindows`。真机验证待用户反馈：安装后重启手机，开着哔哩哔哩悬浮小窗（且壁纸源关、实时条带开）下拉/看胶囊与通知玻璃，背景应把悬浮小窗一起折进去；诊断 `抓窗=` 段出现 `叠窗=叠1[...]`。


**dev-1083 修正（2026-12-24）**：用户反馈 dev-1082 后悬浮窗仍未抓进去，诊断 `叠窗=-`、`目标=bubblecapsule 1080x2400@0,0 L0`、大窗里能看到 `tv.danmaku.…`。原因是 `collectOverlayWindows` 用 `mLayer > base.layer` 判上方，但 Flyme 上主窗 `mLayer` 为 0、PiP/小窗的 `mLayer` 也未必更高，且主窗为本模块设置页时 `w/h` 门槛把 PiP 挡在 `pickAppWindow` 之外。dev-1083 改为：`type >= 2000` 或尺寸小于主窗 65% 宽 / 35% 高的可见其他应用窗（PiP/小窗）一律视为浮在主窗之上，不再依赖 layer；`isOwnOrSystemPkg` 增加排除 `android` 系统包；`叠窗=` 在未命中时追加 `0跳[包名|ty|宽x高|显隐|L层 …]` 诊断（`collectOverlayWindows` 记录被过滤的其他应用窗），便于下一轮定位。`BuildTag.DIAG_BUILD="dev-1083"`，其余口径不变，未 commit/tag/push。

**dev-1084 修正（2026-12-24）**：用户截图反馈 B 站系统媒体卡仍是白底「没有变」。排查 `ShadeGlassSkin.isInQs()`：此前用祖先类名含 `QuickSettings`/`ControlCenter` 排除 QS 区，但通知面板根容器正是 AOSP 的 `NotificationsQuickSettingsContainer`，会把通知中心内的媒体卡整个排除 → 扫描永远不命中。dev-1084 改为只按具体 QS 面板类名（`QSPanel`/`MzQSPanel`/`MzQQSPanel`/`MzQSContainerImpl`/`QSContainerImpl`）排除；`scanMedia()` 未命中时把几何命中过的候选 `类名:资源名` 记入 `mediaInfo`（`未配:…`/`无候选`）并写日志，便于下轮定位。`BuildTag.DIAG_BUILD="dev-1084"`，其余口径不变，未 commit/tag/push。

**dev-1085 修正（2026-12-24）**：dev-1084 诊断（16:12）仍无 `通知玻璃=` 行：精简诊断超过复制上限被截断在约 1 万字，宿主自检段在截断点之后，看不到 `媒体卡=` 扫描结果。另外 `hookTouch()` 对 `NotificationShadeWindowView#dispatchTouchEvent` 用 `findMethodExact`，Flyme 12.6 若未在子类覆盖该方法会静默 return，`scanMedia()` 可能从未被触控触发。dev-1085 ①主诊断精简版在「监听器」行后提前输出 `通知玻璃：… ｜ 宿主构建=…`（从 `KEY_HOST_DIAG` 正则取，未回传时标 `hostDiag=长度`）；②`hookTouch()` 保留直挂并追加框架 `ViewGroup#dispatchTouchEvent` before 钩子，DOWN/UP/CANCEL 时从触摸子 View 向上认 `NotificationShadeWindowView` 根并触发扫描，抬手后再 900ms 补扫一次；`summary()` 增 `扫=`/`触=`/`触钩=` 诊断，`mediaInfo` 截断放宽到 110 字；③`findBgView()` 搜索深度 3→6、节点上限 180→360。口径不变，`BuildTag.DIAG_BUILD="dev-1085"`，未 commit/tag/push。

**dev-1085 真机诊断（2026-12-24 16:22）**：`通知玻璃：开关=开 挂=onDraw+磨砂3+滑4 … 媒体卡=裹1 画67 退0(无候选) 扫=11 触=116 触钩=直+组`。确认 `ViewGroup#dispatchTouchEvent` 兜底钩子生效，扫描 11 次命中 1 张系统媒体卡并完成包装，`MediaGlassDrawable` 成功绘制 67 次、0 回退；`(无候选)` 只是收屏后最后一次扫描无候选覆盖了 `mediaInfo`，不影响已包装卡片。

**dev-1086 修正（2026-12-24）**：16:23 新截图确认卡片肉眼仍是白底，而诊断 `裹1 画67 退0`，说明包装落在不显示白底的 View 上（白底可能由外层圆角框或另一个子 View 画）。dev-1086 ①`findBgView()` 跳过透明 `ColorDrawable`/`opacity=TRANSPARENT` 的背景，并把候选往上 3 层外框纳入搜索；②新增 `mediaWrapInfo` 持久记录被裹 View 的类名/资源名/原背景类/opacity/父链/候选类，`summary()` 尾部加 `裹详=…`（不再被收屏后的 `无候选` 覆盖）。未 commit。

**§19.250 真机验证（2026-12-24 16:25，dev-1085）**：用户截图 + 诊断 `系统框架：v=dev-1085 … 抓窗=抓帧 … 叠窗=叠1[bili|2038|559x994@497,425]`，截图里通知玻璃行右侧已透出 B 站悬浮小窗（`tv.danmaku.bili` 视频画面），确认悬浮窗/PiP 合成进实时条带生效（`type=2038` 且尺寸小于主窗门槛的判定通过）。

**dev-1086 真机诊断（2026-12-24 16:29）**：`媒体卡=裹1 画56 退0 … 裹详=MediaCarouseTransitionLayout:qs_media_controls bg=BackgroundBlurDrawable op=-3 父=LinearLayout<MediaScrollView<FrameLayout<UniqueObjectHostView<MediaCo… 候=…`。确认仍白底的原因：`findBgView()` 按面积最大选中了外层 `MediaCarouseTransitionLayout`（`qs_media_controls`，背景是 Flyme `BackgroundBlurDrawable`），真正白底可能在其内层子 View 或由子 View 叠盖。**dev-1087 修正**：①同覆盖整卡时优先更内层（depth 大）的可见背景，只有面积大 ≥15% 才压过深度；②`wrapMediaInfo` 追加 `树[…]` 层级诊断（覆盖 80% 卡片或带背景的子 View，最多 8 个：深度类名:资源名 宽x高 bg=类名），`summary()` 中 `裹详` 上限 420 字。口径不变，`BuildTag.DIAG_BUILD="dev-1087"`，未 commit。

**dev-1087 真机诊断（2026-12-24 16:40）**：`媒体卡=裹3 画111 退0 … 裹详=MediaCarouseTransitionLayout:qs_media_controls bg=BackgroundBlurDrawable … 候=MediaContainerView 树[0MediaContainerView 904x517 bg=null → 1UniqueObjectHostView bg=null → 2FrameLayout → 3MediaScrollView:media_carousel_scroller → 4LinearLayout:media_carousel → 5MediaCarouseTransitionLayout…]`，截图卡片仍白（局部略带暖色）。说明 `MediaContainerView` 及其子树没有第二个可见 background Drawable，白底由 `MediaContainerView` 自身 onDraw/父层绘制，仅换背景 Drawable 盖不住。**dev-1088 修正**：在候选根 `MediaContainerView`（FrameLayout）最底层 index=0 插入 `MediaGlassLayerView`（只画整面 AGSL 玻璃 `drawMedia(this,…)`，不拦触摸、不参与内容），位于根容器 onDraw/父层白底之上、子内容之下；`restoreMediaWraps()` 同步移除；`summary()` `媒体卡=` 增 `层n`，`裹详` 追加 `祖=` 候选父链（含背景类）。口径不变，`BuildTag.DIAG_BUILD="dev-1088"`，未 commit。

**dev-1088 反馈与 dev-1089 修正（2026-12-24）**：用户反馈 dev-1088「媒体卡一闪下背景就被还原」——插入的 `MediaGlassLayerView` 或背景包装被系统媒体卡刷新/重建子 View 冲掉。dev-1089 ①`hookMediaDraw()`：对候选根 `MediaContainerView` 类自己声明的 `dispatchDraw(Canvas)`（before）或 `onDraw(Canvas)`（after）挂钩，每帧在白底之后、子内容之前直接 `drawMedia`，钩子跟着类走不随子 View 重建失效；只挂自定义类声明的方法，到 FrameLayout/ViewGroup/View 即停避免框架热路径；挂上后移除临时层子 View；②`addGlassLayer()` 若层被摘掉则补回 index 0；`wrapMediaView()` 若系统把 background 改回原 Drawable 则重包（仍是我们的 Drawable 才跳过并补层）；③看护循环 `mediaWatch`：抬手后 15 秒内、通知面板可见时每 450ms `scanMedia(force=true)` 复查；`summary()` 增 `绘钩=dp:/od:类名`。口径不变，`BuildTag.DIAG_BUILD="dev-1089"`，未 commit。


**dev-1090 修复「折射桌面壁纸」开启后胶囊变实心紫（2026-12-24 17:14）**：17:02 诊断显示 `帧源=桌面壁纸`、`条带=无`、`背景=静`，宿主 `snap=false wp=true live=false 玻璃帧:收=1 帧龄=208323ms`，App `玻璃帧推 成功=1 失败=0`。根因：壁纸源是「App 抓一次推一次」的单次推送模型，宿主 SystemUI 在切源 `GlassStyle.applyHostConfig` 调 `GlassSnapshot.clearFrames()`（或重启/帧失效）把已收到的唯一一帧清掉后，App 侧因 `wallpaperFrame && !wallpaperDirty` 认为帧仍有效不再重推，宿主长期 `sharp=null`，`GlassPillDrawable` 走 `plateFallback`（alpha≥0xF2 的实心紫底）。修复：①新增宿主→App `ACTION_GLASS_REQUEST`（走已有 `IslandBridge.sendToApp` 的 ContentProvider 直连，广播兜底），`IslandOverlayService.handleAckIntent` 收到后调 `GlassSnapshot.reshareToHost()` 把 App 当前壁纸帧立即重推（无帧则 `ensureFresh(force=true)` 重抓）；②宿主侧 `GlassPillDrawable.draw` 与 `ShadeGlassSkin.buildPlan` 在 `wallpaperOn && snapshot==null` 时调用 `GlassSnapshot.requestReshareIfNeeded(ctx)`（仅 `hostProcess`，1.2s 节流）向 App 索帧；③`reshareToHost` 重置 `lastShareAt/lastHostBroadcastAt` 节流以立即发送。口径不变，`BuildTag.DIAG_BUILD="dev-1090"`，未 commit/tag/push。

**dev-1091 媒体卡常驻看护（2026-12-24 17:26 诊断后）**：用户反馈媒体卡「闪一下就被退回白卡」。原因是系统在媒体刷新/动画中会反复 `setBackground` 回白底/原生模糊底，而原看护循环只在抬手后 15 秒内扫描，过期后不再重包。dev-1091 改为面板在屏期间常驻 `mediaWatch`（每 320ms）：`ensureMediaTarget()` 检查目标背景是否被系统改回，改回则立即重包（`重裹=n` 诊断）；同时在目标 View 挂 `ViewTreeObserver.OnPreDrawListener`，每帧绘制前同步重包避免闪白，并在 `MediaContainerView` 绘制钩子内 `scheduleMediaRewrap()` 低延迟补查。

**dev-1092 修复媒体卡「玻璃 + 白盒」两层（2026-12-24 17:29 截图）**：用户截图显示系统媒体卡左半出现白色圆角内盒盖在玻璃上，标注「有二层」。原因：dev-1091 只包装 `findBgView()` 选中的单个背景（外层 `MediaCarouseTransitionLayout` 的 `BackgroundBlurDrawable`），但 `MediaContainerView` 子树内还有自带白底/模糊底的大面积内容盒/轮播页；系统重设这些内层背景后，它们画在底层玻璃上面形成第二层；此外 `MediaGlassDrawable` 自己也会再画一遍玻璃。dev-1092 ①新增 `collectMediaBgViews()` 深度 10 收集整卡子树中覆盖 ≥30% 宽 / ≥45% 高 / ≥18% 面积的可见背景 View（最多 8 个），全部包成 `MediaGlassDrawable` 并用 `mediaTargets` 多目标列表常驻看护（诊断 `盯n`）；②绘制钩子记录 `lastHookPainted = MediaContainerView`，`MediaGlassDrawable.draw` 发现底层钩子本帧已画过整面玻璃时直接透明返回（不画第二层玻璃/白底），只有底层钩子不可用时才自绘或回退原生 Drawable；③`ensureMediaTarget()` 改为遍历所有目标逐一重包。口径不变，`BuildTag.DIAG_BUILD="dev-1092"`，未 commit/tag/push。

**§19.251 QS/控制中心透明化预研 · dev-1093 只读探针（2026-12-24 18:38）**：用户询问 QS 面板能否透明化。按既定改动确认流程，第一阶段不改 QS 背景、不挂绘制钩子、不改点击/布局/磁贴状态，只在 `ShadeGlassSkin.scanMedia()` 同根视图上追加 `probeQs()`（1.2s 节流、≤1600 节点、深度 ≤12）：按类名/资源名识别 `QS/QuickSettings/ControlCenter/qs_/control_center` 容器，记录根容器类名、资源名、尺寸、屏幕 y、背景类/颜色/opacity；子树记录带可见背景、Scrim、亮度/音量滑块命名的节点（深度 ≤12、最多 14 项，格式 `深度类名:id WxH@y bg=… op=… SCRIM/SLIDER`）；未命中标准 QS 类时回退记录顶部大尺寸视图。诊断 `通知玻璃=` 行追加 `QS探=…`（截断 460 字）。媒体卡扫描仍通过 `isInQs()` 排除 QS，避免亮度/音量条误判。`BuildTag.DIAG_BUILD="dev-1093"`，未 commit/tag/push。待真机诊断确认 Flyme 12 灰底/遮罩层级后，再列第二阶段背景替换/AGSL 玻璃规格并经用户确认。

**dev-1093 真机 QS 探针结果（2026-12-24 19:18）**：`QS探=根=NotificationsQuickSettingsContainer:notification_container_parent 1080x2400@0 bg=null … 3NotificationsQuickSettingsContainer > 4FrameLayout:qs_frame > 5FrameLayout:mz_qs_root > 6MzQSContainerImpl:mz_quick_settings_container 1080x2400@0 bg=null > 8MzQSPanel:mz_quick_settings_panel 1080x1874@318 bg=ColorDrawable=#0 op=-2 …`。结论：QS 面板本体 MzQSPanel 背景是完全透明的 `#0`，灰底不在这层；根识别误选了全局 NotificationsQuickSettingsContainer 且树输出被 460 字截断，未看到磁贴/亮度音量卡片与外层遮罩。

**dev-1094 QS 探针加强（2026-12-24 19:45）**：只读探针 v2，不改 QS 外观。①QS 根优先选 `MzQSContainerImpl`/`MzQSPanel`（排除全局 NotificationsQuickSettingsContainer）；②从 QS 根深度 12 收集所有带可见 background/foreground 且大面积或名称含 tile/bright/volume/slider/qs/wifi/bluetooth 的节点（≤24 项，记录深度、类名:id、宽x高@y、背景类/颜色/opacity、alpha、前景，tile 类标 `*`）；③从 `NotificationShadeWindowView` 顶层兄弟向下 4 层收集大面积遮罩/模糊/背板节点（`blur/scrim/backdrop/dim/mask/shade/qs/quick/container` 或任意可见背景/半透明，≤12 项）；④`QS探=` 输出上限 460→900 字。`BuildTag.DIAG_BUILD="dev-1094"`，未 commit/tag/push。

**dev-1094 真机结果与 dev-1095 修复（2026-12-24 19:27）**：19:25 诊断 `QS探=根=MzQSContainerImpl:mz_quick_settings_container 1080x802@0 bg=null a=1.00  ｜ 宿主构建=dev-1094`，`层[]/外[]` 丢失。原因：精简诊断提取宿主「通知玻璃=」时用 `Regex("通知玻璃=([^｜\\n]+)")`，遇第一个全角「｜」截断，而 dev-1094 探针在根后用「 ｜ 层[…] ｜ 外[…]」分隔。dev-1095 改为 `根=… 层[一；二] 外[一；二]`（不用「｜」），其余探针逻辑不变，`BuildTag.DIAG_BUILD="dev-1095"`，未 commit/tag/push。

**§19.252 QS/控制中心透明化（实验）dev-1096（2026-12-24 19:50）**：按用户确认的「1+3」范围：去/透明化 QS 背后的模糊灰底 + 磁贴/亮度音量卡片背景透明化，保留内容、点击、布局、动画与字色。实现：①`probeQs()` 扩展为透明化控制：识别 `MzQSContainerImpl` 与 `mz_background_container`，当 QS 全展开（QS 根可见高度 ≥ 屏幕 80%，通知中心顶部紧凑态 802px 不处理）时生效；②安全判定：若 `mz_background_container` 是 QS 内容祖先（`isDescendantOf(top, bd)`）绝不设 alpha=0，只记录 `罩=… 祖=是 罩树[…]`（≤14 节点，深度≤3）供下一轮定位真正模糊子层；若不是祖先则保存原 alpha 并置 0；③收集 QS 子树内磁贴/亮度/音量/连通性卡片（`slider_wrapper`、`ConnectivityQSTileViewImpl` 等，有可见背景、非容器类、尺寸≥80x60 或面积≥1.8% 屏）以及大面积卡片，替换背景为透明 `ColorDrawable(0)`，原背景存 `qsTileSaved`；④`qsPreDraw` 每帧在绘制前执行 `enforceQsState()`：展开保持透明→系统改回 alpha/背景就重设，收起/关闭立即 `restoreQsTrans()` 恢复；展开态切换时延迟 550ms 强制重扫一次以抓到全部磁贴；⑤诊断 `通知玻璃=` 行末尾增 `透=开/关 块=n`，`QS探=` 增 `罩=`/`祖=`/`罩树[…]`。`BuildTag.DIAG_BUILD="dev-1096"`，未 commit/tag/push。

**dev-1096 真机反馈与 dev-1097 诊断加强（2026-12-24 19:39）**：全展开控制中心截图显示连通性大卡片等磁贴背景已透明化（图标/文字正常），但亮度/音量胶囊仍为白蓝实心、整体灰底未去掉；诊断 `透=关 透过…`（未及输出）`块=11`。探针补充识别：亮度/音量是 `BrightnessSliderView:brightness_slider 193x429` + `FrameLayout:slider_wrapper` + `ToggleSeekBar:slider`（`bg=null`，自绘胶囊底色），连通性是 `LinearLayout:connectivity_slider_wrapper` + `slider_wrapper(GradientDrawable)` + `ConnectivityQSTileViewImpl(RippleDrawable)`。诊断 900 字被 24 项层/12 项外挤满，`罩=`/`祖=`/`罩树` 落在截断后。dev-1097 只改诊断不改行为：①`QS探=` 输出顺序改为 根→罩→祖→罩树(≤8)→滑(字段转储)→层(≤8)→外(≤4)；②`dumpSliderFields()` 反射转储滑块 View 的 color/draw/bg/paint/track/thumb/alpha/tint/fill/radius/progress 等字段名+值（Drawable 类/ColorDrawable 色/Paint 颜色/Int/Float），定位 ToggleSeekBar 自绘底色来源；③诊断 `透=` 后增 `透过=n` 累计应用次数；④罩树跳过 NotificationsQuickSettingsContainer/keyguard 等内容节点，确保背景层可见。`BuildTag.DIAG_BUILD="dev-1097"`，未 commit/tag/push。

**dev-1096 完整诊断补充与 dev-1098（2026-12-24 19:45）**：用户补充 dev-1096 完整诊断（32KB）显示全展开时 `MzQSContainerImpl 1080x2400@-24`（高度门槛有效），`mz_background_container` 已被置 `a=0.00`，但同层还有 `NotificationPanelView:notification_panel 1080x2400@0 bg=ColorDrawable…`（原 900 字截断未显示颜色）承担灰底，且系统 `setBackgroundBlurRadius(SurfaceControl,int)` 存在窗口级模糊可能；滑块节点为 `BrightnessSliderView:brightness_slider 193x430@790 bg=ColorDrawable=#0`、`FrameLayout:slider_wrapper bg=#0`、`ToggleSeekBar:slider bg=#0`，即背景已被透明但 ToggleSeekBar 仍自绘白蓝胶囊；方格磁贴为 `SquareQSTileViewImpl:qs_square_tile_view`。dev-1098 ①识别 `NotificationPanelView:notification_panel`（全屏）并在 QS 展开时保存其原背景 `qsPanelOrigBg`、设透明 `ColorDrawable(0)`，收起恢复；诊断 `QS探=` 头部增 `板=类:res bg=… a=… 板透=是/否`；②`cardLike` 增资源名含 tile（覆盖 `qs_square_tile_view`）；③保留 dev-1097 的 `罩/祖/罩树/滑` 优先输出与滑块字段转储。`BuildTag.DIAG_BUILD="dev-1098"`，未 commit/tag/push。

**dev-1098 真机诊断与 dev-1099（2026-12-24 19:51）**：dev-1098 完整诊断显示 `QS探=根=MzQSContainerImpl 1080x802@0 罩=FrameLayout:mz_background_container 祖=否 板=NotificationPanelView:notification_panel bg=ColorDrawable=#0 a=1.00 板透=否 罩树[0mz_background_container bg=null a=1.00] 透=关 透过=0 块=10`。结论：①`NotificationPanelView` 自身背景本来就是透明 `#0`；`mz_background_container` 也是 `bg=null`，灰底是 SystemUI 窗口级模糊（诊断签名有 `setBackgroundBlurRadius(SurfaceControl,int)`）而不是某个 View 背景；②`透过=0` 说明按高度≥80% 判全展开在 1080x802 会话没触发（`MzQSContainerImpl` 高度在 802/2400 间变化，不可靠）；③`滑[` 字段转储被 LinearLayout/BrightnessSliderView 通用字段挤满，未到 ToggleSeekBar 且被 900 字截断；④诊断 `层` 循环 `wrote<8` 提前中断，底部 `SquareQSTileViewImpl` 没遍历到。dev-1099 修正：①全展开判据改为「QS 根高度≥80%屏幕 **或** 底部方块/统一磁贴 `SquareQSTileViewImpl`/`UnifiedTileLayout`/`qs_square_tile`/`paged_unified_tile` 在屏（`qsGridAnchor`）」；②`NotificationPanelView` 背景改为 `QsWallpaperDrawable`：用宿主现有 `GlassSnapshot.bitmap` 壁纸帧按 centerCrop 铺满全屏，直接盖住 SystemUI 窗口级模糊，视觉上透明露出清晰壁纸；无帧时退回透明 `ColorDrawable(0)`；收起恢复原背景；③修复 `probeQs` 遍历不再受诊断 `wrote<8` 限制（遍历完整≤900 节点，仅诊断输出截 8）；④`dumpSliderFields` 只针对 `ToggleSeekBar`/SeekBar 类并收紧字段白名单（paint/color/drawable/track/thumb/bg/background/tint/radius/progress/level/unchecked/checked/seek/bar），输出 `滑[...]` 供下一轮改自绘底色。`BuildTag.DIAG_BUILD="dev-1099"`，未 commit/tag/push。

**§19.253 用户纠正 QS 范围 · dev-1100 仅白底卡片玻璃化（2026-12-24 19:53 后）**：用户看 dev-1099 截图后明确「只需要白底可以变透明折射就可以了，不用整块面板」。因此撤回 dev-1096/dev-1098/dev-1099 的面板级方向：不再把 `mz_background_container.alpha` 置 0，不再替换/清空 `NotificationPanelView` 背景，不再用 `QsWallpaperDrawable` 铺满整块 QS；SystemUI 自身窗口模糊与面板整体背景保持系统原样。dev-1100 只处理 QS 内浅色/白色圆角卡片背景：①`selectQsCards()` 从候选节点中筛选 `ColorDrawable`、浅色实色 `GradientDrawable`、含浅色内容层的 `RippleDrawable`，以及 Flyme `CustomSmoothCornerDrawable`/`BackgroundBlurDrawable`（反射颜色或 colorFilter 判定）；蓝色激活磁贴/滑块填充等非浅色背景不包，避免丢失选中态；纯 ripple mask 且无实色内容层的节点跳过；②互为祖先/后代且较小面积 ≥ 较大面积 72% 的嵌套背景只保留外层一个，避免 `slider_wrapper(GradientDrawable)` 与子级 `RippleDrawable` 画两层；③命中的原背景包成既有 `MediaGlassDrawable(host, orig, host)`，复用通知/媒体卡同一套 AGSL 玻璃、壁纸/实时帧采样、圆角与失败回退；无玻璃帧、透镜关闭或 GPU 失败时仍画原白底，不留空；④收起或系统重建背景时仅恢复本模块 wrapper，不覆盖系统新背景；`ToggleSeekBar` 自绘白/蓝轨道不属于 background Drawable，本版不改，待字段/绘制钩子确认后单独处理。`BuildTag.DIAG_BUILD="dev-1100"`，未 commit/tag/push。

**§19.254 dev-1101：媒体卡空白修复 + QS 白底卡片探针/取色重写（2026-12-24 20:32）**：
- 媒体卡（用户 20:05 截图「媒体卡出问题了」：通知中心顶部媒体卡变完全空白的玻璃卡）：dev-1100 诊断 `媒体卡=裹1 … 裹详=MediaCarouseTransitionLayout:qs_media_controls bg=BackgroundBlurDrawable 候=MediaContainerView 904x517`，唯一被包的是媒体卡背景 `BackgroundBlurDrawable`。两条并行修复：①`MediaGlassDrawable.getOutline()` 委托原背景时若原背景给空轮廓，改为按 `min(w,h)*0.14` 圆角矩形回退，避免 `clipToOutline` 把子内容整块裁空只剩玻璃；②新增 `mediaHasContent()` 空态判定（子树无可见文字/图片切无 onDraw 标记时不包裹并撤回已包背景），`媒体卡=` 增 `孩[...]` 子树诊断（≤8 层文字/图片/可见性/bg）、`裹详` 增 `轮=` 轮廓诊断。
- QS 白底卡片（dev-1100 真机 `透=关 块=0` 未生效）：①`probeQs` 改为从 shade 整树 BFS（深度≤28、节点≤2400）找 QS 面板节点（`MzQSContainerImpl/MzQSPanel/MzQQSPanel/QSPanel/QSContainerImpl` 或 `mz_quick_settings*/qs_frame/mz_qs_*`，排除 `NotificationsQuickSettingsContainer`），取高度最大者为 `qsRootCached`，全树收集在屏≥15% 的方块/统一磁贴为 `qsGridAnchor`；②`enforceQsState` 展开判据改为「磁贴锚点在屏（≥15%）或 QS 根高≥80%屏」，展开时每帧重包、≥700ms 周期重扫，收起/禁用恢复；③`applyQsTrans` 仅处理 `isShown`、可见比例≥35%、背景浅色的目标，`selectQsCards` 对已包 `MediaGlassDrawable` 的节点保留跟踪便于系统改回后重包；④取色重写 `collectDrawableColor/reflectColorInObject`：支持 `GradientDrawable.color`(ColorStateList)、`RippleDrawable` 各层（跳过 mask/ripple）、`StateListDrawable.current`、`LayerDrawable`、`InsetDrawable` 及 3 层反射（Int 含 color/fill/tint/solid、ColorStateList、Paint、嵌套 state 对象），`CustomSmoothCornerDrawable`/`BackgroundBlurDrawable` 反射不到色时默认按浅色；⑤诊断 `QS探=` 压缩为 `根/格/展/块/透/过/选[...]/层[...]/滑[...]`，`summary()` 中上限 620 字，尾部保留 `透=… 过=… 块=…`。
- `BuildTag.DIAG_BUILD="dev-1101"`，未 commit/tag/push。

**§19.255 dev-1102：QS 卡片覆盖紧凑态/全量磁贴 + 媒体卡背景随轮播滑动（2026-12-24 20:45）**：用户 20:37 反馈三图：①通知中心顶部紧凑 QS 白卡未透明化；②下拉全展开后只有连通性大卡/媒体磁贴/双图标小卡 3 张变玻璃，其余方块磁贴、勿扰等仍白底；③系统媒体卡左右滑动时只有上层文字移动，玻璃背景不跟动。诊断（dev-1101）关键：`QS探=根=MzQSContainerImpl 1080x2400 格=无 展=否 块=7 透=关 过=33 选[ConnectivityQSTileViewImpl:RippleDrawable=#ffffffff…QsMediaView…] 滑[ 透=关`，媒体卡 `裹1 … 5MediaCarouseTransitionLayout bg=MediaGlassDrawable 孩[…] 绘钩=od:MediaContainerView 重裹=30`。修复：①`enforceQsState` 不再仅全展开生效，QS 容器可见（`isShown`、高≥12%屏、可见比例>5%）即套卡片玻璃，收起/关闭恢复，覆盖通知中心紧凑 QS；②`probeQs` BFS 节点上限 2400→9000、深度 28→44，诊断增 `节=n`，解决方块磁贴/勿扰/滑块在遍历上限前被截断未进候选；`selectQsCards` 改为在屏优先排序、上限 20→44；③`CustomSmoothCornerDrawable`/`BackgroundBlurDrawable` 判浅色改用 `allColorsOf` 收集全部颜色：存在浅色(α≥220)且无饱和彩色才按浅色，避免选中态蓝/橙磁贴误包或白色磁贴被误判；`选[...]` 按类名+背景类去重输出前 6 组及色值；④媒体卡：根 `MediaContainerView.onDraw` 钩子若发现候选子树内存在在屏玻璃包装背景（`hasLiveMediaWrap`：同候选、≥60% 尺寸、`background === wrapper`），则本帧让位不画固定整卡玻璃；`MediaGlassDrawable.draw` 改为按自身所在轮播页屏幕坐标自绘玻璃，随 `MediaScrollView` 滚动一起位移；无在屏包装背景时仍由根钩子兜底整面画；⑤`ToggleSeekBar` 自绘亮度/音量胶囊仍待 `滑[...]` 字段回传后处理。`BuildTag.DIAG_BUILD="dev-1102"`，未 commit/tag/push。

**§19.256 dev-1103：通知中心紧凑 QS 同步玻璃化（2026-12-24 21:2x）**：用户反馈 dev-1102 全展开 QS 已符合预期（「展开时已经可以了」），但面板整合态（通知中心顶部紧凑 QS）仍白底，要求同步透明折射。dev-1102 21:14 诊断：`QS探=根=MzQSContainerImpl 1080x2400@0 格=无 展=否 块=31 透=关 过=278 节=1444 选[ConnectivityQSTileViewImpl:RippleDrawable=#ffffffff…QSTileViewImpl:CustomSmoothCornerDrawable=#ff000000,#ffffffff,#80ffffff；DeviceCenterQSTileViewImpl:RippleDrawable；SquareQSTileViewImpl:CustomSmoothCornerDrawable…]`，候选已收录紧凑卡但 `透=关`。根因：紧凑 QS 由 `MzQQSPanel` 承载（与 `MzQSContainerImpl` 可能为兄弟分支），`enforceQsState` 只判断 `qsRootCached(MzQSContainerImpl).isShown` 导致紧凑态判为不可见直接 `restoreQsTrans()`。修复：`enforceQsState` 可见判定改为 `rootVisible || anyTargetVisible`——`qsTileTargets` 中任一候选卡 `isAttachedToWindow && isShown && visibleFraction>0.05` 即视为 QS 在屏，调用 `applyQsTrans()`（仍只包可见比例≥0.35 的浅色卡）；面板关闭后候选全部离屏再恢复原底。诊断 `选/滑/层` 顺序调整并限长，避免 `滑[...]` 被 620 字截断。`BuildTag.DIAG_BUILD="dev-1103"`，未 commit/tag/push。

**§19.257 dev-1104：QS 所有磁贴（含激活态）透明玻璃化 + 亮度/音量 ToggleSeekBar 整条玻璃（2026-12-24 21:4x）**：用户口径：①「所有的都变成透明的，按钮QS起作用时中间文字会变白色，不起作用时是黑色」；②「把调节条带整条变成透明玻璃，白色部分折射背景，蓝色作为遮蔽不透明」。实现：①`isQsLightCardDrawable` 不再按取色只收浅色，改为 `bgVisible` 且属于 Color/Gradient/Ripple/Layer/State/Inset/SmoothCorner/BackgroundBlur 等卡片 Drawable 即接受，激活态蓝/橙自定义圆角底同样包成 `MediaGlassDrawable`；文字/图标颜色不动，沿用系统按激活态切换的白/黑；②新增 `qsSliderTargets` 收集亮度/音量 `ToggleSeekBar`；`hookSliderDraw(cls)` 在该类 `onDraw` before 挂钩（找不到声明则上溯父类，回调仅处理 `ToggleSeekBar`），命中且开启时调用 `drawSliderGlass`：按 View 宽高、圆角 `min(w,h)*0.5` 画整条 AGSL 胶囊玻璃（复用 buildPlan/draw）；③反射 `ProgressBar.mCurrentDrawable`（LayerDrawable），识别白色轨道层（Color/Gradient/SmoothCorner 等且颜色为浅色无饱和彩色）并临时替换为 `NoDrawTrackDrawable`（保留 intrinsic 尺寸），使原 onDraw 只绘制蓝色进度层与图标，蓝色区域保持不透明遮盖、未填充白色区域透出整条玻璃；④保存/恢复 `sliderSaved`，玻璃绘制失败或 QS 收起/关闭时 `restoreAllSliderLayers()` 还原白轨；诊断 `滑[...]` 已前置输出 `ToggleSeekBar` 字段。`BuildTag.DIAG_BUILD="dev-1104"`，未 commit/tag/push。

**§19.258 dev-1105：紧凑 QS 滑块白轨识别补全 + 蓝色条带压在玻璃面下（2026-12-24 21:5x）**：用户 21:48 截图反馈：①未展开（通知中心紧凑 QS）里亮度/音量条的白色部分仍是发灰粉的普通底、不是其他 QS 卡片同款透明玻璃；②希望把蓝色进度条带压在玻璃下面。排查：①`isWhiteTrackLayer` 依赖 `allColorsOf` 取色，但原实现对 `GradientDrawable` 只读 `getColor()`（渐变背景返回 null）且递归跳过 `android.*` 的 GradientState，导致紧凑态滑块白色轨道层（渐变/半透明白）识别失败未被替换，原白层盖在玻璃上把折射洗成灰白；dev-1105 扩展 `allColorsOf`：对 `GradientDrawable` 同时读取 `getColors()` 数组，反射支持 `IntArray` 颜色字段，并允许顶层直接解析 GradientDrawable；②滑块绘制钩子改为 onDraw before+after 双回调：before 仍画整条不透明玻璃底层并压制白轨；原 onDraw 画蓝条/图标后，after 再叠一层 `alpha=0.30` 的整条玻璃面（同壁纸采样/厚度/圆角），使蓝色进度带看起来位于玻璃层之下、玻璃高光与边缘盖在蓝条上，白色未填充区仍为完整玻璃；③`滑[...]` 诊断中 `LayerDrawable` 展开输出各层类名与色值（最多 4 层）便于后续核对。`BuildTag.DIAG_BUILD="dev-1105"`，未 commit/tag/push。

**§19.259 dev-1106：安装前检查加固半透明白轨判定（2026-12-24 22:0x）**：用户反馈 dev-1104 横屏下 QS 左右滑动时磁贴玻璃背景跟随正常、音量背景随状态变化正常；dev-1105 尚未安装，要求先检查是否修复。复核 dev-1105：①滑块白轨识别已补 GradientDrawable 渐变/IntArray 颜色，但 `isWhiteTrackLayer` 仍要求白色 alpha≥220，若紧凑态白轨为半透明白（#CCFFFFFF/#B3FFFFFF 等）会漏检；dev-1106 将白轨判定放宽为 `alpha≥80` 且 RGB≥200 的浅色、无饱和彩色即视为白轨；②玻璃底层+蓝条绘制后再叠加 `alpha=0.30` 玻璃面使蓝条位于玻璃层下的方案不变；③未改动磁贴 `MediaGlassDrawable` 包装/滚动逻辑，横屏 QS 左右滑动与音量变化行为保持 dev-1104 表现；`BuildTag.DIAG_BUILD="dev-1106"`，未 commit/tag/push。

**§19.260 dev-1107：紧凑 QS 滑块识别放宽到自定义叶子 View（2026-12-24 22:2x）**：用户 22:07/22:19 截图对比：图一通知中心顶部紧凑 QS 的亮度/音量条仍是平面浅色+实心蓝，图二全展开 QS 的亮度/音量条已是玻璃底+蓝条上覆盖玻璃面（目标效果，要求参照图二）。分析：dev-1106 的滑块钩子/收集仍只认类名含 `ToggleSeekBar`/`SeekBar` 的节点，紧凑 QS（`MzQQSPanel`）若使用其它自定义叶子滑块 View 类（如自定义 Slider）则不会被收集/不被钩子回调处理，导致紧凑态仍是原生白轨+蓝条。dev-1107：①`probeQs` 收集滑块时，除类名含 ToggleSeekBar/SeekBar 外，对非 ViewGroup 叶子且类名/资源名含 slider/seek/toggle/bright/volume 且 w≥100、h≥60 的节点也加入 `qsSliderTargets` 并调用 `hookSliderDraw`；②滑块 onDraw 钩子回调不再限定类名，`ToggleSeekBar`/`SeekBar` 或属于 `qsSliderTargets` 的 View 都执行同样的 before 玻璃底层+白轨压制、after α=0.30 玻璃面覆盖蓝条逻辑；③展开态表现与 dev-1106 一致（图二效果），`滑[...]` 诊断会输出该类 `ToggleSeekBar`/自定义滑块的字段与 `LayerDrawable` 层结构供下一轮核对。`BuildTag.DIAG_BUILD="dev-1107"`，未 commit/tag/push。

**§19.261 dev-1108：折叠 QS 去滑块外层背景板（2026-12-24 22:3x）**：用户 22:29 截图指出折叠态（通知中心顶部紧凑 QS）亮度/音量两条带后面出现一整块玻璃背景板，要求像图二展开态那样没有大块底、两条带彼此分开。根因：dev-1104 起 QS 卡片接受全部可见 Drawable，`slider_wrapper`/`BrightnessSliderView` 等滑块外层容器自带 GradientDrawable 浅色底（430x429），被 `seenTiles` 当作 QS 卡片包成 `MediaGlassDrawable`，形成两条带背后的整块玻璃板。dev-1108：①`probeQs` 收集卡片候选时跳过类名或资源名含 `slider/bright/volume` 的节点（滑块本体仍由 `qsSliderTargets` + `ToggleSeekBar` 钩子单独画玻璃）；②`selectQsCards` 前再过滤掉任何滑块节点本身或其祖先容器，只有 `QSTile`/`QsMedia`/`DeviceCenter` 类磁贴允许保留；③新目标列表确定后，把 `qsTileSaved` 中已不在列表里的旧目标（如之前误包的 `slider_wrapper`）立即恢复原背景并移除，避免残留背景板；展开态图二效果不受影响。`BuildTag.DIAG_BUILD="dev-1108"`，未 commit/tag/push。

**§19.262 dev-1109：滑块蓝条裁剪进胶囊范围（4 条全生效，2026-12-24 22:4x）**：用户 22:44 截图指出折叠 QS 亮度滑块蓝色填充超出条带底部/圆角范围（原 `ToggleSeekBar` 的进度层为矩形或小圆角/带内边距的 Drawable，直接绘制会溢出胶囊轮廓；展开态/折叠态共 4 条滑块均可能如此）。用户补充：修改要覆盖全部 4 个蓝条带（折叠态亮度/音量 + 展开态亮度/音量）。dev-1109：在 `ToggleSeekBar` onDraw before 钩子里，画完玻璃底层并压制白轨后，用 `Canvas.save()+clipPath(整条胶囊圆角路径，radius=min(w,h)*0.5)` 把后续原绘制（蓝条/图标）裁进胶囊轮廓，after 回调再叠 α=0.30 玻璃面并 `restore()`；钩子按类+`qsSliderTargets` 对所有滑块 View 实例生效，所以 4 个条带统一应用同一裁剪与玻璃流程；绘制失败/未命中时不裁剪并还原白轨。`BuildTag.DIAG_BUILD="dev-1109"`，未 commit/tag/push。

**§19.263 dev-1110：滑块/QS/媒体注入深度自检与修复（2026-12-24 22:5x）**：按“API 注入 + UI 注入 + 动画/行为一致性”复查 dev-1109：
1) 滑块绘制钩子原来用全局 `sliderDrawHookWhat` 非空就 return，导致折叠/展开若属于不同滑块类时只挂上第一个类；改为按类去重（`sliderDrawHooked`）可挂多个类，`滑块` 候选上限 6→12，保证折叠/展开亮度/音量 4 条统一走玻璃+圆角裁剪。
2) 滑块 Canvas `save/active/restore` 改为成对管理：clipPath 异常立即 restore；before/after 全程 runCatching 防 SystemUI 崩溃；`sliderActiveDraw`、`sliderSaved` 改 WeakHashMap，`restoreSliderLayersFor` 只还原仍是我们 NoDraw 的层，不覆盖系统新换的 Drawable；`ensureSliderLayers` 校验同 LayerDrawable 压制层是否仍完整；Layer/Ripple/State/Inset/DrawableWrapper 子层递归取色补齐。
3) 去掉 `applyQsTrans` 在每帧 preDraw 里对所有滑块 `invalidate()` 的常驻重绘循环，改为 QS 由隐藏→可见和 probe 发现新滑块时补一次 invalidate；QS 不可见/根 detach/禁用时还原滑块层、清目标表并解绑 preDraw，防止旧 View/Drawable 泄漏；detach 与禁用分支也覆盖 `sliderSaved`。
4) 媒体卡绘制钩子同样改为按类去重可多类挂载；回调增加 `isMediaDrawHost` 限定只对真正媒体目标实例画，避免同类的其他实例被误画；`ensureMediaTarget` 清理已 detach 的 MediaTarget，避免通知卡回收后列表保留旧 View。
5) 位移热路径 `onViewMoved` 在通知面板在屏时把 QS 磁贴/滑块也纳入 invalidate，QS 展开/滑动动画时玻璃位置与手势一致；`invalidateObserved` 同步重画 QS 磁贴/滑块，设置改材质即时生效；`summary` 增加 `滑=` 数量。`BuildTag.DIAG_BUILD="dev-1110"`，未 commit/tag/push。

**§19.264 dev-1111：启动接管/跨进程几何与批量收行优化（2026-12-24 23:xx，依据 23:19 诊断日志）**：用户确认「开始优化」后按日志逐项收敛（不改变既有动画时长与业务口径：通话常驻仍只挡大面板回缩，小面板按整组到点 delay=173ms 收起）：
1) **首帧接管直连预热**：`HostBigCapsule.ensureSink(ctx, force=false)` 增加失败短重试（700ms×6），`IslandSystemUiHost.startInjectionHeartbeat` 启动时预登记 sink，`updateConfig` 收到 App CONFIG 时强制刷新 sink（修复 App 重启/宿主先启动后首帧只能走广播、BroadcastQueue 迟到 700ms+）。`HostBigCapsule.show` 首帧 ACK 兜底由单次 50ms 改为 50/150/320/600ms 递进重试，`ackFirstFrame` 仍幂等只回一次；`settle` 同 rev 已 ACK 时不再重复 `hostBigAck`，改为仅在模糊诊断变化时经 `hostBigEvent(blur=...)` 补一条 BLUR 事件。
2) **几何/承载重复推送去重**：`CarrierState` 增加每键 `lastAt`（乱序旧帧不覆盖新帧）与 `lastSent`（`process/role/kind/owner/tag + frame + visible` 完全相同不重复广播）；`IslandOverlayService` 收到 CARRIER_STATE 先按 `snapshot.at` 丢弃过期/重复帧；宿主→App 的 CARRIER_STATE 改走独立单线程 `carrierToAppExec`，不再和普通动作在 `bridgeToAppExec` 排队。`IslandOverlayService.pushHostPanelGeometry` 统一按 y/w 去重；`scheduleHostPanelGeom` 改为可取消单链（120ms 起每 150ms×10 拍）；宿大收后 `resync` 合并为可取消 0/140/420ms 单条 `hostResyncRunnable`，重复 y/w 只发一次。
3) **整组超时批量收行只下发最终高度**：`CapsuleCountdown` 增加 `inBatch`（`fire()`/`remoteCollapse()` 在音乐→下载→消息回调期间置真），`MediaIslandView.syncWindowHeight` 在批次内合并到下一拍、只按最终存活行执行一次 `syncWindowHeightNow`；`afterExtraRowChanged` 在批次内不再逐行 `mirrorTick/syncBottomRecordByRows/onMediaLayoutChanged`，统一在最终高度落定后收尾（原 35.961/35.966/35.967 三次 HEIGHT 186→122→58dp 收敛为一次 58dp）。
4) **App 实测底边有效性**：`DockBus.liveBigBottomPx` 改用 `MediaIslandView.liveBottomPxValid()`：镜像接管（`mirrorMode`）直接返回 0；须在屏且未 docked/closing/exiting、root attached/visible/宽高>0、params 宽高/P.y>0、最近 3 秒内 `relayout` 过且底边不超过屏高；避免首开期 App 隐身窗报出「实底=89」被小面板当有效底边。
5) **关闭后 mirror 收尾**：`HostBigMirror.flush` 模型为空且 `stillOpen=false` 时先 `cancelModelRetry()`；若 `lastSig` 已空且曾发过真实模型（`lastModel != null`），迟到 poke 静默返回不再打印/补拍。
6) **落定模糊不重复强推**：`HostBigCapsule.settle` 对行窗调用 `syncRegions(force=false)`，签名未变即跳过重推；`HostRowWindow` 仅 live（入场/拖动/退出动画中）和签名变化时下发。`BuildTag.DIAG_BUILD="dev-1111"`，未 commit/tag/push。

**§19.265 dev-1112：用户确认「上面的都整合一起修改」——设置项收敛 + 通知磨砂底边修复 + QS 磨砂统一（2026-12-25 10:xx）**：
1) **三滑杆合并**：设置页「玻璃厚度 / 折射率×100 / 弯折带宽」合并为单滑杆「玻璃厚度」（0..100，默认 70）。拖动时一起写回原 `KEY_GPU` 六字段串：`thickPct=s`、`iorX100=130+round(s×0.29)`（70→150，100→159）、`bandDp=max(1, round(s/100×80×0.5))`（70→28，100→40）；`fresPct/hardPct/dispVal` 保持原值。升级不改写旧参数，滑杆先按现有 `thickPct` 显示，首次拖动才按新关系写回；AGSL 公式、封顶与宿主同步格式不变。
2) **设置项删除并锁定口径**：删除「清透度」滑杆、「按压光晕」开关 + 「光晕强度」滑杆、「每行各自一枚胶囊」开关、「在屏期间实时补拍」开关（该开关 KEY_LIVE 已无消费者，帧源由 root 低延迟条带/壁纸帧/事件唤醒接管）。`GlassStyle.qyinClarity` 固定 100、`qyinGlint` 固定 true、`qyinShine` 固定 100、`rowRegions` 固定 true（App 与宿主配置同步均忽略旧存档值）；「Qyin 液态光感」总开关保留，关闭时清透/光晕仍停用。实验台 `GlassLabActivity` 独立调试滑杆不动。
3) **通知磨砂底部折射边**：dev-1111 诊断通知行与 `backgroundFlyme` 尺寸一致（美团 904×294、微博 904×426），问题来自 `ShadeGlassSkin.prepare()` 用 `mClipTopAmount/mClipBottomAmount` 裁剪后，`afterOnDraw` 边缘带只画到 `h-clipBottom`；磨砂开时原生已画整卡，改为 `prepare(view, ctx, fullCard=true)` 按整张 `w×h` 与原始圆角画完整四边折射带，不受裁剪量影响；磨砂关整面 AGSL 的裁剪逻辑不变。`通知玻璃=` 诊断新增 `卡=宽x高 clip=上/下 绘=整卡|裁 r=…`。
4) **QS 磨砂统一**：`GlassStyle.enabled`（磨砂档）开启且非经典/透镜开时，QS 磁贴（`drawMedia` 且 host 属于 `qsTileTargets`）与 4 条亮度/音量滑块（`drawSliderGlass`）改为「模糊中心层 + liveTint 染色 + AGSL `edgeOnly=true` 边缘折射带」；模糊中心优先 `GlassSnapshot.hostBlur`（1.5s 内新鲜），否则用已模糊的 `GlassSnapshot.bitmap`（按自身屏幕坐标与 `origin/scale` 映射），无模糊帧/绘制失败回退现有整面 AGSL。滑块仍 before 画底层、after 以 alpha=0.30 同款磨砂面盖在蓝条上，白轨压制与胶囊圆角裁剪不变；系统媒体卡、通知卡玻璃与磨砂关闭档保持原口径。诊断 `通知玻璃=` 追加 `磨砂QS=次数退=次数`。
5) 未改：通知/胶囊/滑块/磁贴的点击、拖动、布局、字色白黑切换、动画时长、圆角参数与既有帧源门槛。`BuildTag.DIAG_BUILD="dev-1112"`，未 commit/tag/push。

**§19.266 dev-1113：通知收起/展开实高判断 + 清除通知行内误包媒体玻璃（2026-12-25 11:4x，依据 dev-1112 11:44 诊断与截图）**：
1) **通知卡片按实际可见高度绘制**：dev-1112 通知行/背景 View 尺寸为 `904x426`，但收起态内容/背景实际只有 241px；原生 `NotificationBackgroundView` 按 `mActualHeight`（收起 241 / 展开 426）画圆角卡，玻璃层按 `view.height=426` 画后被系统裁到 241，导致收起态底部圆角与折射边被平切；展开态又与待机/内容高度不同步。`prepare()` 新增 `actualHeightOf(view, h)`：优先读 `NotificationBackgroundView.mActualHeight`，其次读父行 `ExpandableNotificationRow.mActualHeight` / `getActualHeight()`，再夹到 `1..view.height`；`cardH=rawActualH.coerceIn(1,h)`，`visH=cardH-clipTop-clipBottom`；`geom`（位置/尺寸签名）、`cardRadius`、`buildPlan` 与诊断全部改用 `cardH`。诊断 `卡=` 改为 `宽x实高(视高) clip=上/下 实高=原始值 绘=整卡|裁 r=…`，收起应显示 `904x241(视426) 实高=241`，展开 `904x426(视426) 实高=426`，动画中逐帧跟随；磨砂档仍 `fullCard=true` 按实际可见高度整卡画四边折射带，透明档按 `clipTop/clipBottom` 裁剪。
2) **通知行内不再误包媒体卡玻璃**：dev-1112 诊断 `媒体卡=裹1 … 裹详=View: bg=GradientDrawable op=-3 轮=r39 父=ExpandableNotificationRow 候=ExpandableNotificationRow 树[…TextView『收到 1 条新消息』… TextView『支付宝』…]`，通知行（尤其支付宝未展开/分组行）内部的 `GradientDrawable` 子 View 被 `scanMedia` 当作系统媒体卡包了 904x518 的 `MediaGlassDrawable`，叠画在通知卡上，造成支付宝未展开通知「只显示半截」以及展开态左上角边带异常。新增 `isInNotificationRow(v)`（沿父链识别 `ExpandableNotificationRow`/`NotificationBackgroundView` 或资源名 `expandableNotificationRow`）；`scanMedia` 候选条件增加 `!isInNotificationRow(v)`；新增 `restoreBadMediaWraps()` 在 `ensureMediaTarget/scanMedia` 开头把历史上已误包在通知行内的 `MediaGlassDrawable` 恢复原背景，并移除对应插入层与 `mediaTargets` 记录（保留真正媒体卡目标）。真实系统媒体卡（`MediaContainerView` 等，父链不在通知行内）不受影响。
3) **QS 磨砂切回重建宿主模糊帧**：dev-1112 诊断 `磨砂QS=9792退8652`，磨砂→透明→磨砂后 `hostBlur` 在透明档被清空，壁纸帧常驻不再触发 `adopt`，回到磨砂后中心模糊帧一直为空而大量回退整面 AGSL。`GlassSnapshot` 新增 `hostBlurEnsureAt` 与 `ensureHostBlur(ctx)`：当 `hostBlurUsable()` 为 false、`bitmap` 存在且可用（壁纸帧直接通过）时，用当前快照与 `scale` 调 `publishHostBlur` 重建宿主模糊帧，失败 1 秒节流；`drawFrostedFace` 取 `hostBlurFrame()` 前若不可用先调用 `ensureHostBlur(view.context)` 再重取，重建成功即走「模糊中心 + liveTint + AGSL edgeOnly 边缘带」，不再整片回退。`hostBlurUsable()` 仍保留壁纸常驻帧不过期、实时帧 1.5s 新鲜的既有口径。
4) 未改：通知/媒体卡/QS 的点击、拖动、圆角与配色参数、动画时长、字色白黑切换、帧源门槛；系统真实媒体卡仍走原有整面 AGSL / 磨砂口径。`BuildTag.DIAG_BUILD="dev-1113"`，未 commit/tag/push。

**§19.267 dev-1114：宿主独占大胶囊入场，消除双份左入残影（2026-12-25 12:0x，依据 11:56 自动系统日志）**：
1) **日志结论**：11:56:24 这一局只有 `count=1`、一个消息拆窗和一个宿主大胶囊窗（`HEIGHT 目标=0dp 主窗行=0 拆窗=1`），不是通知重复入队，也不是主窗+拆窗两套可见窗。视觉上的「两个一起入场/残影」来自 App 左入动画与宿主首帧落位重叠：`25.118 ENTRY` App 从 x=-1080 起跑，`25.219 ACK +340ms` 宿主首帧确认，但 ACK 接收口只记账，未立即触发 `mirrorTick()`；App 直到入场果冻结束后的 `mirrorTick()`（`25.847 写手=宿主→App 隐身到底`）才真正隐身。等待/收批阶段的 `enterAt` 还可能把当前等待时间误报成已播时长，使宿主按过期 elapsed 直接落位，形成「宿主已到终点、App 仍在飞入」的两套像素。
2) **恢复 §7.1 宿主独占入场口径**：`MediaIslandView.mirrorTick()` 在 `mirrorArmed=true`、`HostBigDirect.available()` 且本拍 `mirrorModel()` 可生成时，不再等首帧 ACK，先 `setMirrorHidden(true)` 并记录「直连已接管：App 仅量位隐身」。App 仍保留建窗、量位、高度/拆窗、`EntryQueue`、小面板让位、倒计时和 carrier 状态时序；`startEnterAnimation()` 原时序动画继续作为不可见的状态/收尾时钟运行，但窗口内容与拆窗保持隐身，不再产生第二份可见左入。`MediaHostMirrorModel.enterAt` 在「直连 sink 可用 + `HostBigMirror.active()` + 未判失败」时固定给宿主首帧 `0`，不把 App 收批、`deferEnter` 让位或果冻等待伪装成宿主已耗时；宿主按自己的让位 lead 与 `CASCADE_STAGGER_MS` 播放唯一一次入场。
3) **ACK 立即清理与失败回退**：`HostBigMirror.noteAck()` 收到 `path=host_big, shown=true` 后切主线程调用 `BigCapsulePanelHost.peek()?.refreshHostMirror()`，立即完成 App 隐身、拆窗 alpha/触摸与几何收尾，不再等 App 入场动画末尾。宿主连续无 ACK / 明确失败仍沿用既有 600ms×2 与 `fail()` 口径：`failed=true` 后 `active()` 为 false，`mirrorTick()` 恢复 App 可见并由 App 状态机承接；若 App 不可见时序动画仍在跑则从当前进度继续，若已跑完则直接显示终态，避免宿主失败后空白。单次迟到旧 ACK、退场 hidden ACK、1.6s 内宿主已在屏的 false ACK 仍按原防误判规则忽略。
4) **时间链路诊断**：`HostBigMirror` 首帧日志增加 `通道=直连/广播兜底`；`HostBigSnapshot` 增加 `sentAtUptimeMs`，`IslandBridge` 组 Bundle 时写入发送时刻，宿主 `首帧落位` 输出 `投递=Nms`（跨进程 uptime 差值，不是纯 Binder 耗时，仍包含宿主主线程排队/inflate）；App 真正进入不可见入场时序时输出 `宿主独占入场：App 仅跑让位/队列时序，窗口保持隐身`。ACK 往返继续看既有 `ACK rev=… +Nms`，App 隐身时刻看 `直连已接管` / `写手=宿主→App 隐身到底`。
5) 未改：通知内容/排序/倒计时、小面板让位时长、宿主行窗动画曲线与级联间隔、QS/通知玻璃、字色、触摸手势和宿主失败阈值；不 commit/tag/push。`BuildTag.DIAG_BUILD="dev-1114"`。真机验收应只看到宿主一份左入，`ENTRY` 后不再出现 App 可见飞入与宿主落位重叠；若宿主链路断开，诊断应出现 `退回 App 自绘` 且 App 不空白。

**§19.268 dev-1115：锁屏用锁屏壁纸、桌面用桌面壁纸 + 壁纸折射帧保留原尺寸不放大（2026-12-25 14:xx）**：
1) **宿主判锁屏、App 读壁纸**：新建 `HostLockWatcher`（SystemUI 进程，250ms 轮询 `KeyguardManager.isKeyguardLocked`，状态变化立即发 + 5s 心跳，并只读探测 `StatusBarStateController/KeyguardStateController` 类是否可用），经 `IslandBridge.lockState`（`ACTION_LOCK_STATE` + `EXTRA_LOCKED`，直连优先/广播兜底）发给 App；`IslandOverlayService.handleAckIntent` 收到后调 `GlassSnapshot.onLockState(locked, "SystemUI", ctx)`。App `LiveWindowA11yService` 抓帧循环在宿主状态 1.5s 未更新时用自身 `KeyguardManager` 兜底上报 `source="App"`。壁纸解码/裁切/发布始终留在 App 进程。
2) **锁屏/桌面切壁纸**：`GlassSnapshot` 增加 `lockScreen / lockStateKnown / lockStateAt / lockStateSrc / lastLockEvent` 与 `lockScreenNow()/lockStateStale()/onLockState()`。锁屏态切换只标记 `wallpaperDirty=true` 并 `requestShot()`，不清旧帧（新帧就绪前旧画面继续顶住）。`LiveWindowA11yService.loadWallpaperForState()`：锁屏优先 `WallpaperManager.getDrawable(FLAG_LOCK)`，为空回退 `FLAG_SYSTEM`/`wm.drawable`；桌面读 `FLAG_SYSTEM`。锁屏通知及锁屏可见胶囊共用锁屏帧，解锁进入桌面后重读桌面帧；读取期间锁屏状态又变则丢弃本帧重读。
3) **原尺寸、不放大**：壁纸位图保留源像素（仅在超过 500 万像素预算时等比缩小），屏幕摆放按 `fit=min(1, max(sw/ow, sh/oh))` 居中等比 cover（小壁纸保持 1:1 不放大），以 `publishA11y(..., ox=left, oy=top, coverW=dw, nativeWallpaper=true, lockScreenMode=...)` 发布；`GlassSnapshot.finish()` 对 `nativeWallpaper` 不再压到 `TARGET_WIDTH=1080`，`w=srcW,h=srcH`，`scale=w/coverW`、`origin=left/top`，模糊半径按 `radiusDp×density×scale` 折算，`lastFinishDiag` 增 `原生=是`/`锁壁`。GPU 采样（`GlassPillDrawable`/`ShadeGlassSkin`）沿用 `origin/scale` 映射，字色采样 `LiveWindowA11yService.sampleToneLight(bmp, ox, oy, coverW)` 同步按壁纸像素坐标换算，`toneFrame()` 仍走同一份 origin/scale。
4) **宿主共享大图保护**：`GlassSnapshot.shareToHost` 改用 `encodeHostJpeg`：JPEG 82→72→62→52→44 逐档降质，仍超过 700KB 再等比缩到 0.75/0.60/0.45/0.30 并同步 `scaleMul`（宿主 scale=原 scale×scaleMul，origin 不变），避免大壁纸帧超过 Binder 事务限制被丢弃；`lastShareDiag` 记录尺寸/质量/缩放/字节/直连或广播。
5) **诊断**：`GlassSnapshot.sourceDiag()` 追加 `锁屏=是/否(源) 锁变[...]`；宿主 `drawDiag` 带 `锁=… 探针[…]`（`HostLockWatcher.diag()`）、`锁屏壁纸(回退桌面)`/`桌面壁纸` 来源标签。`BuildTag.DIAG_BUILD="dev-1115"`，版本维持 1.06.08（vc608），仅测试包，不 commit/tag/push。
6) **未触碰**：通知中心/胶囊/QS 现有玻璃材质、字色、动画、布局、开关语义与既有壁纸源门控（折射桌面壁纸关闭时不读壁纸）；不处理本轮「胶囊与通知中心消息观感不一致」绘制口径，仅留诊断后另议。

**§19.269 dev-1116：锁屏监听移出 SystemUI 主线程（LSPosed 安全模式紧急修复，2026-12-25 14:4x）**：
1) **事故结论**：安装 dev-1115 后 14:33 起 system_server 重启（pid 23062→31875），随后 SystemUI 在 14:34:35、14:35:22 两次被 ActivityManager 以 `Can't deliver broadcast` 杀掉，触发 LSPosed 安全模式。dev-1115 唯一新增在 SystemUI 主线程反复执行的逻辑是 `HostLockWatcher`：用主线程 Handler 每 250ms 调 `KeyguardManager.isKeyguardLocked`（binder 进 system_server/WMS）并在状态变化/心跳时组 Intent 调 `IslandBridge.lockState`；system_server 重启/繁忙期间 binder 调用会阻塞 SystemUI 主线程，广播投递超时即被杀进程。
2) **修复**：`HostLockWatcher` 改用独立 `HandlerThread("bc-host-lock")` 轮询，主线程零轮询、零 binder；轮询周期 250ms→500ms，心跳 5s→3s；`run()` 整体 try/catch 防线程意外退出，`handler` 改为可空懒挂在 `ensure()` 内创建（不再在类初始化时抓主 Looper）。`GlassSnapshot.lockStateStale` 默认阈值 1.5s→4s（配合 3s 心跳，宿主失联 4s 后 App 侧无障碍抓帧线程用自身 `KeyguardManager` 兜底）。
3) **未改**：壁纸源选择、FLAG_LOCK/FLAG_SYSTEM 逻辑、原尺寸/不放大、宿主共享 JPEG 保护、`BuildTag` 外的其他口径；不 commit/tag/push。`BuildTag.DIAG_BUILD="dev-1116"`，版本维持 1.06.08（vc608）。

**§19.270 dev-1117：壁纸帧改走只读 fd，修复 Binder 大事务杀 SystemUI / LSPosed 安全模式（2026-12-25 15:4x）**：
1) **事故结论（推翻 §19.269 主因判断）**：dev-1116 把 `HostLockWatcher` 移到独立 HandlerThread 后仍在 15:30–15:31 复现「System UI crashed 1→4 次 → stop all modules and enter safe mode」。新日志的内核 `dmesg.log` 给出直接证据：每次 SystemUI 被 ActivityManager SIGKILL 前都有三条相邻的 Binder 失败事务 `transaction failed 29201/-28, size 609192/609412/609456`（`-28=ENOSPC`，Binder 事务缓冲耗尽），随后 `MZ VendorHooks: ActivityManager sig 9 to [pid:ndroid.systemui]`。609KB 级负载正是 dev-1115 壁纸保留原尺寸后 `encodeHostJpeg` 产出的 JPEG：`GlassSnapshot.shareToHost` 先经 `HostBigDirect.pushGlass` 把字节塞进 Messenger Bundle，直连失败又经 `IslandBridge.glassShared` 把同样字节塞进广播；App→宿主、App→AMS、AMS→接收方各复制一份 ~609KB，总事务量远超每进程约 1MB 的 Binder 缓冲，AMS 以 `Can't deliver broadcast` 杀 SystemUI，重启后新 App 帧继续同尺寸推送，形成 4 连杀并触发 LSPosed 安全模式。与锁屏轮询主线程无直接关系。
2) **传输修复**：`GlassSnapshot.shareToHost` 仍按 §19.268 编码原尺寸 JPEG（保留 700KB 上限与 `scaleMul`），但字节先写入 `context.cacheDir` 临时文件，仅把只读 `ParcelFileDescriptor` 放进直连 Messenger / 广播兜底 Intent；文件打开 fd 后立即 unlink，fd 在 finally 关闭，不留缓存也不互相覆盖。`HostBigDirect.pushGlass` 改收 fd，Bundle 只带 `KEY_GLASS_FD` 与宽高/scale/origin；`IslandBridge.glassShared` 改收 fd 并写入 `EXTRA_GLASS_SHARE_FD`；宿主 `HostBigCapsule.MSG_GLASS_FRAME` 与 `DynamicIslandHook.ACTION_GLASS_SHARE` 均优先用 `GlassSnapshot.adoptBitmapFd` 在后台线程从 fd 解码，解码后关闭 fd；解码前若被更新帧覆盖，`enqueueGlass` 主动关闭旧 fd，避免泄漏。旧 `EXTRA_GLASS_SHARE_BYTES`/`KEY_GLASS_BYTES` 仅留兼容分支，不再发送。
3) **未改**：锁屏/桌面壁纸来源、原尺寸与不放大、`scale/origin` 映射、`HostLockWatcher` 独立线程、通知/胶囊玻璃绘制、字色、动画与布局；`BuildTag.DIAG_BUILD="dev-1117"`，版本维持 1.06.08（vc608），未 commit/tag/push。真机验收：安全模式退出重启后应不再出现 `Can't deliver broadcast` 杀 SystemUI / `transaction failed 29201/-28, size 6xxxxx`，壁纸折射与锁屏切换保持原表现，`lastShareDiag` 显示「直连FD / 广播FD」。

**§19.271 dev-1118：蓝牙/无线长按详情面板玻璃折射 + 锁屏通知点亮白闪抑制（2026-12-25 16:3x）**：
1) **背景与用户确认**：用户反馈「长按蓝牙或者无线，面板会变白之后动画跳转到蓝牙面板或者 wifi 面板，这二个面板能否也一样玻璃折射」，附 16:18/16:19 截图（QS 三磁贴组由蓝玻璃变白、蓝牙详情面板整张白色圆角大卡）与 dev-1117 诊断；确认按 6 条拟改条目执行：新增详情面板识别、整卡沿用现有玻璃材质（当前磨砂档=模糊中心+染色+四边 AGSL 折射带，透明/纹理档走各自既有路径）、过渡动画不闪白、只铺整卡一层玻璃（列表行透明、开关/更多设置保持原生）、字色不改、诊断补 `QS详情` 字段。实施途中用户追加反馈「点亮手机在锁屏界面上的通知一瞬间会白面板后恢复透明」，同版并入锁屏白闪兜底。
2) **详情面板/过渡态识别**：`ShadeGlassSkin.probeQs` 在遍历整棵 `NotificationShadeWindowView` 树时同步收集详情候选（不要求落在 QS 子树内）：大卡片条件 `w≥0.62sw、h 0.20~0.90sh`；触摸后 3.2s 内额外收形变中间层（`w≥0.18sw、h≥0.045sh` 且带可见背景或类/资源名含 detail/bluetooth/wifi/wlan/morph/transition/unfold/expand）；文案识别要求同时出现主题（蓝牙/Bluetooth、无线网络/WLAN/Wi‑Fi）与详情页证据（更多设置/已配对/可用网络/已保存/扫描 或英文 More settings/Paired/Available/Saved），普通 QS 磁贴组的「未连接/已连接」不再作为证据，避免误收；排除 `NotificationShadeWindowView/NotificationPanel/NotificationStack/StackScroll/QS 容器/Scrim/Backdrop`、通知行（`isInNotificationRow`）、`NotificationBackgroundView` 及媒体卡容器。`findDetailBgView` 取卡片自身或子树中覆盖 ≥70% 面积的浅色圆角底（`allColorsOf` 存在 α≥160 且 RGB≥185 的浅色、无高饱和；透明/深色不算），必要时向上 2 层找同尺寸底板；`selectQsDetailTargets` 与已选目标去嵌套、只留最外层，最多 3 个；已包的旧目标只要仍在屏（attached/shown/α>0.01）就保留，防过渡动画中文字晚一两帧或形变尺寸暂降导致漏扫还原白底。
3) **套玻璃与过渡连拍**：`ShadeGlassSkin` 新增 `qsDetailTargets/qsDetailSaved/qsDetailKindOf`，`applyQsTrans` 把详情目标浅色底包成 `MediaGlassDrawable` 并保存原底；`drawMedia` 的磨砂判断由 `qsTileTargets` 扩为 `isQsFrostedHost`（普通 QS 磁贴 + 详情卡片），详情卡片在磨砂档走 `drawFrostedFace`（hostBlur 模糊中心 + liveTint + AGSL 四边折射带），透明/纹理档沿用整面 AGSL；失败回退原底不空卡。`mediaRadius` 新增 `drawableRadiusOf`（GradientDrawable/Layer/Ripple/DrawableWrapper 与 radius 字段反射），详情大卡无圆角信息时按 `min(w,h)*0.06` 兜底（不再用媒体卡 0.14 猜成过圆）。普通 QS 磁贴重包门控由可见比例 ≥0.35 降到 ≥0.02，避免形变起始瞬间被跳过露白。`onShadeTouch` 按下后 120~1100ms、抬起后 70~720ms 连拍轻量 `probeQsNow()`（只重跑 QS/详情探针并立即 `enforceQsState(force=true)`，不重扫媒体卡）；触摸后 3s 内 preDraw 重扫间隔缩到 180ms / 延迟 130ms。详情目标存在而 QS 根被系统摘换时仍以 shade 根维持玻璃；关闭/收起/开关关闭时 `restoreQsTrans` 同时恢复 `qsTileSaved` 与 `qsDetailSaved`。
4) **锁屏通知白闪兜底**：`ShadeGlassSkin` 新增 `fNbvBg`（反射 `NotificationBackgroundView.mBackground`）与 `beforeOnDraw` 磨砂分支判断：当 `mBackground` 不是模糊 Drawable（类名不含 blur，递归 Layer/Ripple/DrawableWrapper 也无 blur）且颜色为浅/白（α≥140、RGB≥185、无高饱和）时，说明 Flyme 在锁屏点亮瞬间还停在无模糊白底兜底；此时临时调用 `prepare(view, ctx, fullCard=true)` + `drawFrostedFace`（失败再回退整面 `draw`）顶替并 `p.resultSet=true` 跳过原生 onDraw，画成功计数 `lockWhiteCnt`；一旦原生 `mBackground` 换回模糊 Drawable 立即回到原「原生模糊 + after 边缘带」路径，正常解锁态通知卡口径不变。若本机 `mBackground` 字段名不符或白底在别层，诊断 `锁白遮=0` 可据此继续查。
5) **诊断与未改**：`summary()` 追加 `详情=目标数包数裹次数画次数 锁白遮=n 详情探=[...]`；`probeQs` 诊断保留原字段，`qsDetailProbeInfo` 命中输出「蓝牙/无线网络:背景类:资源 宽x高 文=…」，未命中输出「未配[大卡片类:资源 宽x高 bg=… 文=…]」最多 2 个。未改：锁屏/桌面壁纸选择、原尺寸不放大、fd 传输、通知中心/胶囊/普通 QS 磁贴与滑块的常态玻璃与字色、详情面板内文字/开关/图标原生配色、布局与点击/长按/开关行为。`BuildTag.DIAG_BUILD="dev-1118"`，版本维持 1.06.08（vc608），未 commit/tag/push。
6) **构建与验收**：`:app:assembleRelease --offline` 通过；zipalign + apksigner（v2+v3）校验通过；APK sha256 `40d6c0ec53b82fe8a05a979a545e4c201e955f44881aa6452d949871bcf652d2`，dex 内 `dev-1118` 11 处。真机验收：①长按蓝牙/无线磁贴，过渡与详情卡片整张呈玻璃（当前磨砂档），列表行透明、开关/“更多设置”样式与原字色不变，关闭返回不闪白；②诊断 `详情=…` 且 `详情探=蓝牙/无线网络:…` 或若未命中看 `详情探=未配[...]` 回传层级；③锁屏点亮时通知不再先白底再透明，`锁白遮` 可 >0，正常解锁态通知玻璃观感不变。

**§19.272 dev-1119：详情面板跨 SystemUI 窗口扫描/巡检 + 透明档锁屏白闪兜底（2026-12-25 17:0x，依据 dev-1118 16:50 诊断与截图）**：
1) **dev-1118 未达预期的定位**：真机回传截图蓝牙详情面板仍为整张白色圆角大卡，诊断 `详情=0包0裹0画0 详情探=无候选 锁白遮=0`，玻璃档位为 `磨砂=false 材质=透明 透镜=true 壁纸源=true`。① 详情面板不在 `NotificationShadeWindowView` 子树内：诊断窗口列表已有 `窗 ty3 FrameLayout 1080x2400`、`窗 ty2017 DecorView 1080x2400`、`窗 ty2040 NotificationShadeWindowView 1080x2400`，原 `probeQs` 只 BFS shade 根树，跨窗的详情面板根本扫不到；② 锁屏白闪兜底只写在磨砂分支（`GlassStyle.enabled=true`），用户实际处于透明档，不会执行；且诊断 `回退=253(透明253 无帧0)` 与通知行 `NotificationBackgroundView … bg=无` 表明 Flyme 的 NBV 并不靠 `mBackground` 画底，而是自己在 `onDraw` 里画白底，`prepare` 在 `mDrawableAlpha<8` 等暂时态返回 null 时原生 onDraw 就会画出一块白。
2) **跨窗口详情扫描**：新增 `WmReflect`（反射 `WindowManagerGlobal.mViews/mParams`，与 `LiveCardProbe.WmReflect` 同源）与 `systemUiWindowInfos()/systemUiWindowRoots()`，读取当前 SystemUI 进程全部窗口根及类型；`probeQs` 在遍历主根树之外，再扫描其它在屏、面积 ≥ 屏宽 55%×屏高 20% 的 SystemUI 窗口根（最多 3200 节点/窗，共享 `maybeAddDetailCandidate` 候选门槛，最多 48 个原始候选），不再只扫 shade。`probeQsNow()` 优先选在屏 `NotificationShadeWindowView` 作主根，其次 `shadeRoot`/`qsShadeRootCached`，最后任一在屏窗口根；`enforceQsState` 在当前根被摘但详情目标仍 attached/shown 时，改挂 `rootOf(详情目标)` 或任一在屏 SystemUI 窗口根并 `attachQsPreDraw`，不再把详情玻璃一起清掉。
3) **详情巡检**：详情目标存在期间启动 `detailWatch`：每 350ms 一拍，每拍轻量 `enforceQsState(forceRescan=true)` 重包被系统改回的白底，每 4 拍（约 1.4s）才 `probeQsNow()` 重扫窗口树；详情关闭/视图 Detach 后自动停止；`clearAllQsState`/`restoreMediaWraps` 同步移除回调。详情面板单独成窗时不再依赖 touch 连拍的一次命中，也能被持续接住。
4) **透明档锁屏白闪兜底**：`beforeOnDraw` 磨砂关分支在 `prepare` 返回 null 后新增 `transparentGlassActive`（磨砂关 + 透镜开 + 非经典 + GPU 可用 + 壁纸源/条带帧源开 + View 可见且非展开态）判断：① `mDrawableAlpha < 8`（锁屏点亮淡入首拍，按原口径回退原生会被 Flyme 画成白块）直接跳过原生 onDraw，仅留内容层，计入 `透明遮`；② 帧源已开但 `strip/bitmap` 均暂不可用（App 刚重启的 0.5~1.6s）也跳过原生，`GlassSnapshot.register(view)` + `requestReshareIfNeeded`，帧到达后自动 invalidate 重画，最多等 2.5s（`noFrameTimeout` 到点重画走回原生，防永久透明），计入 `无帧遮`；③ 其余 prepare 空（尺寸未落定/裁剪可见高度 <8）同样跳过原生，避免白块。只影响透明档暂时态，正常有帧时仍整面 AGSL，磨砂档与 `锁白遮` 磨砂兜底口径不变。
5) **诊断与未改**：`summary()` 追加 `无帧遮=次数 透明遮=次数`；`qsDetailProbeInfo` 末尾追加 `扫窗N[类#type 宽x高;…]`；新增 `lastDetailHitInfo`，详情面板关闭后诊断仍输出 `详情末=蓝牙:…` 以便核对曾命中/包裹的 View。未改：磨砂/透明/纹理各档材质公式、字色、通知/媒体卡/QS/滑块的常态玻璃、详情面板内文字/开关/图标与布局、壁纸源与 fd 传输、点击长按行为。`BuildTag.DIAG_BUILD="dev-1119"`，版本维持 1.06.08（vc608），未 commit/tag/push。
6) **构建与验收**：`:app:assembleRelease --offline` 通过；zipalign + apksigner（v2+v3）校验通过；APK sha256 `2385ed63630cb31c86e445113767131f390db689bed35b21ed231c03edaa29a3`，dex 内 `dev-1119` 11 处。真机验收：①长按蓝牙/无线磁贴，过渡与详情大卡整张呈玻璃（当前透明档=整面 AGSL），列表行透明、开关/「更多设置」原样；②诊断应出现 `详情=…` 且 `详情探=` 含 `扫窗` 与命中详情，或面板关闭后仍有 `详情末=蓝牙:…`；若仍未命中看 `扫窗N[...]` 列出的窗口与 `未配[...]` 回传；③按电源键点亮锁屏，通知卡片不再先出白面板，诊断 `透明遮` 或 `无帧遮` 可 >0；④普通通知/QS/滑块/解锁态通知观感不变，不出现安全模式或 SystemUI 杀进程。

**§19.273 dev-1120：蓝牙/无线详情卡顶部插玻璃子层 + 详情巡检稳健化 + 详情扫描保留 QS 磁贴（2026-12-25 17:2x，依据 dev-1119 17:18 诊断与截图）**：
1) **dev-1119 未达预期的定位**：诊断 `详情=0包0裹10画22 详情末=蓝牙:LaunchableFrameLayout:- 980x1408 文=蓝牙|更多设置|已配对设备|PANDAER MagSound|官方配 扫窗1[DecorView#2017 1080x2400;]`、`透明遮=983` 证明跨窗扫描命中且详情玻璃画了 22 帧，但截图蓝牙详情卡仍是均匀半透明灰白、无红玻璃折射；QS 17:12 截图连接组三磁贴灰白、17:18 恢复红玻璃。原因：① 详情卡只替换 `background`，被 `LaunchableFrameLayout` 自身 onDraw/内层白底/foreground 盖住；② 详情巡检在“形变层销毁、最终详情层未挂好”空档提前停止；③ 扫描独立详情窗时 `probeQs` 清空 `qsTileTargets` 并还原 `qsTileSaved`，且详情关闭瞬间 `qsRootCached` 仍指详情根导致 `enforceQsState` 调 `clearAllQsState()`，把返回中的 QS 连接组磁贴恢复成白底。
2) **详情顶层玻璃子 View**：新增 `qsDetailLayers(host→MediaGlassLayerView)`、`detailLayerHost(layer→host)`、`qsDetailFgSaved`、`detailLayerCnt`；`ensureDetailLayer(host)` 在 `FrameLayout` 类详情卡 index 0 插入 `MediaGlassLayerView`（位于原生背景/onDraw 白底之上、文字列表与开关之下，负 margin 覆盖 padding），若 `foreground` 是浅色底则临时置空并保存恢复；`removeDetailLayer(host)` 移除层并恢复 foreground；`applyQsTrans` 详情循环优先插层，非 FrameLayout 回退原背景包装；`mediaRadius/defaultCardRadius/drawMedia/isQsFrostedHost` 通过 `detailHostOf(v)` 识别 layer→host，沿用详情圆角/磨砂/计数；诊断 `详情=` 追加 `层N加M`。
3) **详情背景候选与巡检**：`findDetailBgView` 改 BFS 收集覆盖卡片 ≥70% 的浅色底 View，优先选“最上层”（无后代浅色层覆盖其 ≥80% 面积）的 View，其次向上 2 层找同尺寸底板。`detailWatch`：`onShadeTouch` ACTION_DOWN 即重置 tick 并 `ensureDetailWatch`；每拍 `alive && tick%4!=0` 轻量 `enforceQsState(forceRescan=true)`，否则 `probeQsNow()`；只要 `aliveAfter || hasExtraDetailWindow()`（ty2017 或 DecorView 全屏大窗，排除常驻 ty3 FrameLayout）就继续，否则前 4 拍且距上次触摸 <3200ms 仍续一拍。
4) **QS 磁贴保留**：`probeQs` 新增 `detailOnlyScan = qsRoot == null && shadeRoot == null`；保留仍在屏 `qsShadeRootCached/qsRootCached`（优先 attached NotificationShade）；详情扫描不再清空/还原 QS 磁贴；QS 磁贴改为 `freshTiles + 旧 attached 目标` 合并（非 detailOnlyScan 时）；`enforceQsState` 根摘除时优先切回新在屏 NotificationShade，`q` 失效但 root 在屏时用 root 继续而不 `clearAllQsState()`；`restoreQsTrans/clearAllQsState`/磨砂关闭恢复条件纳入 `qsDetailLayers` 并在 `restoreQsTrans` 中移除全部详情层。
5) 未改：玻璃材质公式、壁纸源/条带采样与 fd 传输、字色、通知/媒体卡/滑块/普通磁贴常态玻璃、详情内文字/开关/图标与布局、点击/长按行为。`BuildTag.DIAG_BUILD="dev-1120"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `91b7ad5703845336635cdb30de7c99a06e790ac81adaba84ba1fedafe84f8658`。

**§19.274 dev-1121：通知栏根常驻看护 + 展开/详情返回首帧同步补扫（2026-12-25 17:5x，依据 dev-1120 17:46 截图/诊断）**：
1) **dev-1120 真机反馈定位**：17:46 两张截图一张连接组三磁贴为红玻璃、另一张连接组整张退回原生白底（滑块仍玻璃、媒体卡变浅）；说明 `NotificationShadeWindowView` 被重建、或详情返回后 QS 磁贴换了新 View 实例时，`qsPreDraw` 未绑到当前根 / 目标列表陈旧，只有后续触摸才触发补扫重包。根因：QS 预绘制回调只在 `probeQs` 里挂到当时根上，若根随后被换掉或 preDraw 被移到详情根，后续展开通知栏无任何回调驱动 `enforceQsState/probeQs`；且 `enforceQsState` 首次可见时只延迟 130/550ms 重扫，首帧仍先画原生白底。
2) **常驻根看护**：新增 `rootWatch`（宿主开关开启后 150ms 启动；在屏 300ms/不在屏 800ms 一拍，关闭/禁用即停）：从 `systemUiWindowRoots()` 找当前 attached `NotificationShadeWindowView`（优先 shown），与 `shadeRoot/qsShadeRootCached` 不一致或 `qsPreDrawView` 未绑该根时立即改绑并计数 `根换`；根变化或从收起→展开时置 `qsNeedProbe=true`，立即 `probeQsNow()` + `enforceQsState(forceRescan=true)` + `invalidate()`，不等用户触摸。
3) **首帧同步补扫**：`enforceQsState` 在 `qsVisible` 时若 `qsNeedProbe`、首次由不可见→可见、`qsRootCached` 失效或 `qsTileTargets` 无任何 attached/shown 目标，且距上次立即补扫 ≥120ms，先在当前帧 preDraw 内同步 `probeQsNow()` 再 `applyQsTrans()`（赶在本帧绘制前把新磁贴实例套上玻璃，消除首帧白底）；`detailWasActive` 由真→假时置 `qsNeedProbe=true`，详情关闭后的第一帧即补扫。`probeQs` 的根选择改为 `attachedShade` 优先于旧 `shadeRoot/qsShadeRootCached`，并把当前 NBV 写回全局 `shadeRoot`；`clearAllQsState` 同步取消 `qsRescanRunnable` 并复位 `qsRescanPosted` 与 `detailWasActive`。诊断追加 `根换=次数`。
4) 未改：玻璃材质/清透/折射公式、壁纸源与 fd 传输、字色规则、通知/媒体卡/QS/滑块/详情玻璃绘制口径、点击/长按/滑块拖动/详情形变时序；不新增设置项；仍只交付 APK，不生成源码包与回溯说明。`BuildTag.DIAG_BUILD="dev-1121"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `00a2f9f8ca6f3215cb4042b7d2fc2096d815ce0f60b637fe16a3be526b5a3fcb`。

**§19.275 dev-1122：详情候选排除 QS 子树/误收小行 + 根选择优先全屏详情窗（2026-12-25 18:1x，依据 dev-1121 18:05 诊断）**：
1) **诊断定位**：dev-1121 诊断 `通知玻璃=… 根换=1 … 块=41 … 详情=0包0裹0画2层0加2 … 详情末=蓝牙:LaunchableLinearLayout:bluetooth_container 430x129 文=蓝牙|Blus 4 HiFi|；无线网络:LaunchableLinearLayout:wifi_container 430x128 文=无线网络|未连接|`。`加2/画2` 说明只给两个 430×129 的小行容器插了层，真正的大详情卡（dev-1119 曾命中的 `LaunchableFrameLayout 980x1408`）根本没进目标；原因是 `maybeAddDetailCandidate` 的 `morphCard` 条件（触摸后 3.2s、宽≥0.18sw、高≥0.045sh，有可见背景或类/资源名含 bluetooth/wifi）把 QS 连接组每一行/每个磁贴都收进 `detailRaw`，占满 48 个候选名额，导致后续独立详情窗的 BFS 被 `detailRaw.size < 48` 截断；`selectQsDetailTargets` 的 `recent && isDetailNamed && hasTopic` 兜底又把这些小行收为详情目标。另外 `probeQsNow` 在 NBV 隐藏时取 `roots.firstOrNull{shown}`，可能选到小浮窗导致 `sw/sh` 失真、详情窗漏扫。
2) **候选筛选修复**：`maybeAddDetailCandidate` 增加 `!isInQs(v)` 排除 QS 面板子树；`morphCard` 最小尺寸提到 `w≥0.30sw && h≥0.075sh`；候选上限 48→64；`selectQsDetailTargets` 同步跳过 `isInQs(v)` 与 QS 内小尺寸兜底。独立详情窗（`systemUiWindowInfos` 扫描到的 `wr !== root`）里的大卡片（`w≥0.62sw、0.20sh≤h≤0.90sh`）带主题词或类名 `LaunchableFrame/L...` 即收，文案未加载出证据时允许 kind 兜底 `详情`，不再被主树 QS 目标挤掉；`extraIds` 记录候选是否来自独立详情窗。
3) **根/窗口选择修复**：`probeQsNow` 在无在屏 NBV 时优先 `shadeRoot/qsShadeRootCached`，再按面积取最大在屏窗口（详情全屏 DecorView），不再随手取 `roots.firstOrNull`；`sw/sh` 取 `displayMetrics` 与根尺寸的较大值，保证详情卡几何门槛正确。`detailWatch` 在无 alive 目标时最多靠 extra 窗口续 24 拍（约 7s），避免常驻 ty2017 导致无限空转。
4) **诊断与构建**：新增 `lastDetailScanInfo`，诊断追加 `详情扫=根=类/宽x高 窗N[类#type 宽x高;] 候N`；`详情末/详情探` 保留。未改：玻璃材质公式、壁纸源/条带采样、字色、QS/通知常态玻璃与点击长按行为。`BuildTag.DIAG_BUILD="dev-1122"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `d7f1e7857e353df83f51caf93bfa47796eb9ed2c150e350115ce29d7d9e80a5e`。

**§19.276 dev-1123：详情卡白底定位到内层背景层/前景层，玻璃层插入真实白底之上（2026-12-25 18:2x，依据 dev-1122 18:19 诊断）**：
1) **诊断定位**：dev-1122 已能扫到独立详情窗并命中真正的大卡：`详情末=蓝牙:LaunchableFrameLayout:- 980x1408 文=蓝牙|更多设置|已配对设备|使用中，左 90% 右 90%|Blu 扫窗1[DecorView#2017 1080x2400;]`，且 `详情=0包0裹0画1层0加1 详情探=无候选`（报告时详情已收起，末态为恢复后；`加1 画1` 为累计命中/绘制过一次），说明 `ensureDetailLayer` 已给 `LaunchableFrameLayout` 插层并成功画了 1 帧，但观感仍是白卡。根因：`findDetailBgView` 把卡片候选自身无条件当作浅色底返回，即使 `LaunchableFrameLayout` 本身无背景/白底在其子 View 或 foreground 上；`ensureDetailLayer` 只在 index 0 插玻璃层，被排在后面的内层白底或自定义 foreground（在子 View 之后绘制）盖住；`ensureDetailLayer` 只撤除颜色可识别的 foreground，认不出的 Flyme 自定义 Drawable 留在上面。另 `maybeAddDetailCandidate` 上限仍为 48（上版未改到），一并有 64 修正。
2) **真实白底层定位**：`findDetailBgView` 不再无条件接受卡片自身；BFS 收集覆盖卡片 ≥60% 面积的可视背景层：优先识别为浅色的层，其次**任意非透明、非 MediaGlassDrawable 的背景层**（兼容 Flyme 自定义圆角 Drawable）；去掉被更深后代覆盖 ≥80% 的外层，取最上层。没有背景 Drawable 时，若整卡内存在面积 ≥60% 的大子容器，改以该子容器为目标（玻璃层插进它内部、位于其 onDraw 之上）；若大子 View 不是 ViewGroup 且前面还有内容兄弟，则记录 `detailLayerAnchor`，把玻璃层插到该白底子 View 之后。`findDetailBgView` 最终兜底才返回卡片自身。
3) **插层与前景修复**：`ensureDetailLayer(host)` 按 `detailLayerAnchor` 计算插入索引（默认 0，白底子 View 之后=其 index+1）；**任何非空 foreground 都先保存并撤掉**，关闭详情时恢复（不再只认颜色可读的浅色 foreground）。非 FrameLayout 目标仍走背景包装；`applyQsTrans` 详情分支放宽为任意 `bgVisible` 背景都可包 `MediaGlassDrawable`（绘制失败自动回退原 Drawable，不空卡）。`maybeAddDetailCandidate` 候选上限 48→64。
4) **新增诊断**：诊断 `详情末` 后追加 `详情构=宿=类:资源 宽x高 bg=… fg=… [i]大子类:资源 宽x高(面积%) bg=… fg=…;…`（只列面积 ≥18% 的大子 View），记录最近一次命中的详情目标及子层背景/前景，若仍白可直接据此定位白底在哪一层。未改：玻璃材质公式、壁纸源/条带采样与 fd 传输、字色、普通 QS/通知/媒体卡/滑块玻璃、详情内文字/开关/图标与布局、点击长按行为。`BuildTag.DIAG_BUILD="dev-1123"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `a95c829590c203d6bc99a91904b19680fc9d77cccb4ba4fbb112808b1b9d25cf`。

**§19.277 dev-1124：钻入详情卡内层容器插层 + 解除详情软件渲染层使 AGSL 生效（2026-12-25 18:3x，依据 dev-1123 18:29 诊断）**：
1) **诊断定位**：dev-1123 诊断 `详情=0包0裹0画3层0加3`、`详情构=宿=LaunchableFrameLayout:- 980x1408 bg=InsetDrawable(-3) fg=null [0]MediaGlassLayerView:- 980x1408(100%) bg=null fg=null; [1]FrameLayout:- 980x1408(100%) bg=null fg=null;`，同时 `通知玻璃=… 回退=350(…败41) … err=Software rendering doesn't support Runti…`。两个问题：① `findDetailBgView` 因 `LaunchableFrameLayout.bg=InsetDrawable`（可见但非白卡片底）直接选中了最外层，玻璃层插在 index 0，被 100% 面积的 `[1] FrameLayout` 内层白底/内容整个盖住；② 详情卡或其父层被 Flyme 设为 `LAYER_TYPE_SOFTWARE`，AGSL RuntimeShader 在软件 Canvas 上抛 “Software rendering doesn't support RuntimeShader”，41 次绘制失败（仅 3 次成功为进入软件层前）。
2) **钻入真实卡片容器**：`findDetailBgView` 选出背景层候选后，若其内部存在占满 ≥80% 面积的 `FrameLayout` 子容器，逐层钻入（最多 6 层）取最内层容器作为目标；该层若无背景的大子 View 是叶子且前面还有兄弟，则记录 `detailLayerAnchor`，玻璃层插到该叶子之后的兄弟位置。`findDetailBgView` 仍收集覆盖 ≥60% 的浅色/任意可见背景层，但不再提前返回外层 `LaunchableFrameLayout`。
3) **解除软件渲染层**：新增 `detailSoftwareSaved` 与 `upgradeDetailHardware(host)`：插层/包背景前沿宿主及父链（最多 8 层）发现 `View.LAYER_TYPE_SOFTWARE` 时记录原值并临时 `setLayerType(LAYER_TYPE_HARDWARE, null)`，使 `MediaGlassLayerView.onDraw` 拿到硬件 Canvas、AGSL 可执行；`restoreQsTrans` 末尾 `restoreDetailHardware()` 全部恢复原 layerType。`removeDetailLayer` 仍恢复 foreground；`detailSoftwareSaved` 非空时 `restoreQsTrans` 不再提前 return。
4) **诊断增强**：`详情=` 追加 `败D=详情目标 drawMedia 失败次数`；`详情构=` 追加 `lt=宿主layerType` 与 `父lt=类:lt>…`（最多 4 层），子层仍列 bg/fg。未改：玻璃材质/清透/折射公式、壁纸源/条带采样与 fd 传输、字色、通知/媒体卡/普通 QS 磁贴与滑块玻璃、详情内文字/开关/图标与布局、点击长按行为。`BuildTag.DIAG_BUILD="dev-1124"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `f18f5d9e012d7e22743e37fb8e76ff8e7cf165bceb786e38ea4bee672a81c097`。

**§19.278 dev-1125：详情白底深入到 ConstraintLayout(root_tile_dialog) 内插层 + 自定义 opacity 误报背景兼容（2026-12-25 18:4x，依据 dev-1124 18:37 诊断）**：
1) **诊断定位**：dev-1124 诊断 `详情=0包0裹0画1败D0层0加1`、`详情末=蓝牙:FrameLayout:content 980x1408 文=蓝牙|更多设置|已配对设备|使用中，左 90% 右 90%|Blu`、`详情构=宿=FrameLayout:content 980x1408 lt=0 bg=null fg=null 父lt=FrameLayout:0>LaunchableFrameLayout:2>FrameLayout:0>DecorView:0 [0]MediaGlassLayerView:- 980x1408(100%) bg=null fg=null; [1]ConstraintLayout:root_tile_dialog 980x1408(100%) bg=null fg=null;`。软件层问题已解除（父链 `LaunchableFrameLayout:2` 为硬件层，`画1 败D0`，AGSL 成功执行 1 帧），但玻璃层插在 `FrameLayout:content` 的 index 0，被 100% 面积的 `ConstraintLayout:root_tile_dialog` 整个压住；`findDetailBgView` 只钻入 FrameLayout 子容器，遇到 ConstraintLayout 就停住。同时整棵子树没找到任何可见背景 Drawable：Flyme 自定义圆角底可能 opacity 误报 TRANSPARENT 被 `bgVisible` 过滤。
2) **背景层放宽**：新增 `isDetailSubstrateDrawable`：非 `MediaGlassDrawable`、非 `RippleDrawable` 的任意非透明 ColorDrawable / 其它自定义 Drawable 都算可承载玻璃的底（不再依赖 `opacity` 字段）；`findDetailBgView` 的 soft 候选与 `applyQsTrans` 的包背景门槛改用该判断；`isDetailLightDrawable` 口径不变（只用于 lights 优先）。
3) **支持 ConstraintLayout 插层**：`findDetailBgView` 钻取子容器条件扩为 `FrameLayout` 或类名含 `ConstraintLayout`；`ensureDetailLayer` 支持 `ConstraintLayout` 宿主：反射调用 `ViewGroup.generateLayoutParams` 创建原生 `ConstraintLayout.LayoutParams`，把宽高改为 `0`（MATCH_CONSTRAINT）并反射设置 `leftToLeft=0/rightToRight=0/topToTop=0/bottomToBottom=0`（四边钉到父容器），插到 index 0，保证铺满卡片且不挤动原有子 View；失败返回 false 走原背景包装。
4) **诊断增强**：`详情构` 追加 `>i.j` 一层大孙 View（面积 ≥25%）的类/资源/尺寸/bg/fg，输出上限 300→420。未改：玻璃材质公式、壁纸源/条带采样与 fd 传输、字色、通知/普通 QS/媒体卡/滑块玻璃、详情内文字/开关/图标与布局、点击长按行为。`BuildTag.DIAG_BUILD="dev-1125"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `ed674ec56a2ef4ef87ecbe6df88231545bd71b43f01589d800a92d3cd5889f39`。

**§19.279 dev-1126：通知中心/QS 玻璃向胶囊看齐，叠加同一套静态光学罩层（柱面罩按 48px 封顶）（2026-12-25 19:0x，用户 18:43 对比截图确认方案）**：
1) **口径与现象**：用户对比 18:43 通知中心截图与聊天页胶囊截图，反馈「胶囊和通知中心的通知颜色不一样」。两边基础 AGSL 已同源（同 `GlassStyle.gpuParams`、同 `snapshotTint/liveTint`、同 `qyinClarity=100`、同壁纸帧/缩放），差异在胶囊 `GlassPillDrawable` 于 AGSL 之后额外叠加了 `sheen` 上下明暗、`gloss` 斜向冷光、3% `grain` 颗粒、非 live 成功 GPU 时 6% `snapshotTint` 底色，以及 `drawCylinderGlass` 柱面罩与 `QyinGlassFx.drawCoat` 白/冷光罩；`ShadeGlassSkin` 只引用了 `qyinOn/qyinClarity` 作为 AGSL `uClarity`，完全没有这些罩层，导致通知卡更偏原色、胶囊更偏白去饱和。经用户确认：**通知中心向胶囊看齐**，胶囊本体不改。
2) **新增 `GlassCardOverlay`**：独立类按胶囊顺序叠层：`sheen`（0x24FFFFFF/0x0DFFFFFF/0x1A000000/0x33000000，停点 0/0.42/0.72/1）→ `gloss`（0x1FFFFFFF/0x0BFFFFFF/0x00FFFFFF/0x08FFFFFF 对角停点 0/0.30/0.66/1）→ 96×96 3% 颗粒（0x1A000000 | 128±26 噪点，Repeat）→ 6% 底色（`plan.tint` × 0.06 alpha）→ 柱面罩 → Qyin 光罩（`QyinGlassFx.drawCoat`，沿用 `GlassStyle.qyinOn`）。磨砂档（`liveLike`）只叠柱面罩 + Qyin 光罩，不叠 sheen/gloss/颗粒，也不重复叠 6% 底色（磨砂中心层已铺全量 `plan.tint`）；不加入指尖光晕/glint。随 `plan.alpha` 一起淡入淡出（`QyinGlassFx.drawCoat` 新增可选 `alphaScale`，默认 1f，胶囊调用不变）。
3) **柱面罩封顶**：因为胶囊按整高做 42%/58% 明暗带，高卡片若照搬会把下半整块压暗，`GlassCardOverlay` 改为顶部亮带 `min(h*0.42, 48px)`、底部暗带 `min(h*0.58, 48px)`，中段透明；左右两端反光（0x26FFFFFF→透明→0x1CFFFFFF）、顶部弧形高光（0x99FFFFFF 峰，stroke `h*0.028` clamp 1.2..5.5px，裁切带 48px 级别）与底部内反光（0xD8F0FF 蓝白，stroke `h*0.020` clamp 1..4px）沿用胶囊停点与色值。
4) **接入范围**：`ShadeGlassSkin.draw()` 在 `GlassGpu.draw` 成功后（含磨砂 `afterOnDraw` 边缘带路径，`liveLike=edgeOnly||磨砂开`）叠罩；`drawFrostedFace()` 在模糊中心层 + 染色 + 边缘带成功后按 `liveLike=true` 叠罩；裁剪卡按 `clipTop/clipBottom` 重裁后再叠罩。覆盖通知卡、媒体卡、QS 磁贴、亮度/音量滑块、详情卡全部 `ShadeGlassSkin` 玻璃路径；胶囊 `GlassPillDrawable` 未改。锁屏/无帧遮罩等非玻璃路径不叠罩。
5) **诊断**：`通知玻璃=` 行在 `磨砂QS=` 后追加 `罩=叠加罩层成功次数`（`overlayCnt`，`draw()`/`drawFrostedFace()` 每画一次罩层计数）。未改：AGSL 玻璃材质/清透/折射公式、壁纸源/条带采样与 fd 传输、字色、胶囊本体光学、详情/QS/通知布局与点击长按行为。`BuildTag.DIAG_BUILD="dev-1126"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `0076aaa98bd92d4faf9993016641761fc8a71632290223497e7fc2a88ae3f573`。

**§19.280 dev-1127：详情大卡形变弹出动画首帧前提前套玻璃（窗口新增钩子 + preDraw 同步插层/布局）（2026-12-25 19:1x，依据用户 18:56 慢放录屏抽帧）**：
1) **现象定位**：用户 7 张慢放帧显示：长按蓝牙后磁贴位置先冒出一块白色圆角面板并放大，约 00:36 显示白底蓝牙详情内容、00:39 先白卡再同帧切到玻璃卡；终态玻璃已生效（dev-1126 确认），但**弹出过程动画仍是白色面板**。说明现有 120~1100ms 连拍扫描 + 300ms detailWatch 首次命中时，详情窗口首帧/形变快照已经用原生白底画过；终态下一帧才补上玻璃层。
2) **窗口新增钩子**：`installIfNeeded` 增挂 `android.view.WindowManagerGlobal#addView`（所有重载，after），SystemUI 进程里新建窗口（ty2017 DecorView 等）加入时立刻对非通知栏 DecorView 根挂 `attachEarlyWatch`；`installIfNeeded` 与 `rootWatch` 每拍也给已存在的 DecorView 根补挂，`hookWhat` 增 `+窗N` 计数。
3) **首帧 preDraw 提前套玻璃**：`attachEarlyWatch(root)` 在 `viewTreeObserver.addOnPreDrawListener` 里调 `earlyDetailProbe(root)`：仅当在触摸 3.2s 窗口内或本窗口已有详情目标、且该窗口还没有已布局的详情玻璃层时触发（24ms 节流，已有层直接跳过）；BFS 收集详情候选（≤64、≤1400 节点）→ `selectQsDetailTargets(extraIds=全部候选)` → 直接 `ensureDetailLayer(host)` 插层，并对新建 `MediaGlassLayerView` 同步 `measure(EXACTLY host.w/h)` + `layout(0,0,w,h)` + `invalidate()`，让本帧 `performDraw` 就能画玻璃，不等下一趟 traversal；同时加入 `qsDetailTargets`/置 `qsApplied`/`ensureDetailWatch` 并补 `applyQsTrans()` 兜底非插层宿主。
4) **诊断**：`通知玻璃=` 的 `详情=` 后追加 `早=N [候X选Y画Z …]`：`N=earlyProbeCnt` 首帧提前扫描次数，候=原始候选数、选=命中并选为详情目标数、画=新建/已有玻璃层数，后跟首个选中目标（或前 3 个候选的类/资源/尺寸/bg/alpha），用于判断动画首帧前是否已抓到白底宿主、是否被非 View 动画层挡住。未改：玻璃材质/清透/折射公式、壁纸源/条带采样、字色、胶囊与通知/QS/媒体卡/滑块玻璃、详情布局与点击长按行为。`BuildTag.DIAG_BUILD="dev-1127"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `8b905a612a3212734e4a985c9393078d59766b10142642b51a0e78f68c3e31c7`。

**§19.281 dev-1128：撤回通知中心白色罩层恢复原玻璃；首帧早扫只挂 ty2017 并撤掉详情祖先白底（2026-12-25 19:1x，依据 19:08 截图截图与 dev-1127 19:08 诊断）**：
1) **撤回颜色统一罩层**：19:08 截图显示 dev-1126 的 `GlassCardOverlay` 叠到通知中心后卡片顶部出现一条突兀白带、底部一条灰带（柱面罩从整高改为 48px 封顶后渐变被压成硬边），整卡被洗白，观感明显劣化。按用户反馈**全部撤回**：删除 `GlassCardOverlay.kt`，去掉 `ShadeGlassSkin.draw()`/`drawFrostedFace()` 的罩层调用与 `罩=` 诊断字段、`cardOverlay/overlayCnt` 字段；`QyinGlassFx.drawCoat` 的可选 `alphaScale` 参数保留（默认 1f，胶囊调用不变）。通知中心/QS/告警卡回到 dev-1125 的干净红玻璃口径；胶囊本体未动。
2) **早扫只挂 ty2017**：dev-1127 诊断 `早=28 候0选0画0`、`详情末=详情:LinearLayout:- 880x700 … 扫窗1[SwipeFrame#2038 1080x700]`：`早` 来自给所有 DecorView 挂 preDraw 时扫到的状态栏等无关窗；同时 `probeQs` 把气泡胶囊宿主面板窗 ty2038（SwipeFrame）误当详情窗扫成 `LinearLayout 880x700` 详情目标。修正：`attachEarlyWatch(root, ty)` 仅接受 `ty==2017`，`hookDetailWindowAdd` 从 `LayoutParams.type` 取窗型，`attachEarlyWatches()` 只对 systemUiWindowInfos 里 type 2017 的根补挂；`probeQs` 额外详情窗扫描跳过 `ty==2038` 和 `SwipeFrame` 根。`早=` 诊断前缀改为根类名，并在 `候0` 时附带前 3 个「尺寸达 30% 屏宽/5% 屏高」的大层描述 `大[类:资源 宽x高 显=? 可=? bg=…]`，BFS 上限 1400→3000。
3) **弹窗动画白底**：dev-1127 说明 `WindowManagerGlobal#addView` 钩子已装（`挂=…+窗1`），但详情弹出动画仍白（用户 19:08 复测）。推断系统的形变/共享元素动画用软件 Canvas 截目标卡快照，AGSL RuntimeShader 在软件层不能执行，且 `LaunchableFrameLayout` 白底仍被拍进快照。新增 `clearDetailAncBg(host)`：`ensureDetailLayer` 成功插层后，沿宿主父链最多 4 层，对非 DecorView 的 `LaunchableFrame*`/`FrameLayout`/`ConstraintLayout` 祖先，保存并撤掉其 background（换透明 ColorDrawable）与 foreground；`removeDetailLayer` 在最后一个详情层移除或 `restoreDetailHardware()` 时恢复 `detailAncBgSaved/detailAncFgSaved`。这样弹出动画的软件快照在卡片区域为透明，底下真实详情窗的玻璃层可直接透出。未改：AGSL 公式、壁纸源/条带采样、字色、胶囊光学、通知/QS/媒体卡/滑块玻璃口径。`BuildTag.DIAG_BUILD="dev-1128"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `0523b815eebc76ff25de7d366f9e1670563cb5763af2781c8912c49d99694a67`。

**§19.282 dev-1129：详情形变首帧按结构名强抓；祖先白底改同源 70% 圆角兜底；早扫保留命中峰值（2026-12-25 19:2x，依据 dev-1128 19:21 诊断与用户确认方案 1）**：
1) **dev-1128 诊断结论**：`构建=dev-1128` 已生效，通知玻璃主路径 `画=2357(整面)`、`回退=289(... 败0)`，且诊断中已无 dev-1126 的 `罩=` 字段，说明通知中心白色罩层撤回包已加载；详情终态仍为 `详情末=蓝牙:ConstraintLayout:root_tile_dialog 980x1408`、`[0]MediaGlassLayerView`、`败D0`。但 `早=26 DecorView 候0选0画0 大[DecorView ...; FrameLayout ...; LaunchableFrameLayout 980x1408 ...]` 的最后一次记录发生在报告生成时（详情已关/目标不可见），不能证明开窗动画期间没有候选；同时既有 `maybeAddDetailCandidate` 依赖 `isShown`、可见背景和文案，共享元素动画首帧目标可能 `INVISIBLE/alpha=0` 或文字尚未挂载，导致结构已存在却不入选。
2) **ty2017 内结构名强抓**：`earlyDetailProbe` 在普通候选之外新增 `namedRoots`：仍只在 `attachEarlyWatch` 限定的 ty2017 详情窗、触摸 3.2s 窗口/已有详情目标内执行；BFS 中对尺寸 ≥30% 屏宽 ×5% 屏高且类名含 `LaunchableFrame`、资源名含 `root_tile_dialog`/`tile_detail`，或面积 ≥40% 屏面积的大 `ConstraintLayout` 直接记录，不再要求 `isShown`、背景可读或文案命中。`root_tile_dialog` 固定作为完整卡片宿主（不再下钻），`LaunchableFrame*`/`tile_detail` 等过渡容器继续交给 `findDetailBgView`；最多处理 4 个结构根，去重后插入 `DetailPick(kind="详情")`、加入 `qsDetailTargets` 并同步 `measure/layout` 玻璃层。
3) **软件快照同源底色兜底（替代全透明）**：dev-1128 把 `LaunchableFrame*`/`FrameLayout`/`ConstraintLayout` 祖先背景直接换透明，若系统形变动画用软件 Canvas 快照且 AGSL 不执行，可能拍到空透底层而非接近玻璃的卡片色。`detailSnapshotFallback(v)` 改为读取 `GlassStyle.snapshotTint(ctx)` 的 RGB，强制 `0xB3`（70%）alpha，并用 `GradientDrawable` 按详情短边 `×0.06` 生成圆角底；`clearDetailAncBg` 保存原 background/foreground 后临时替换为该兜底 Drawable，`removeDetailLayer`/`restoreDetailHardware`/`restoreDetailAncBg` 仍恢复原实例。真实窗口硬件绘制时，index 0 的 AGSL `MediaGlassLayerView` 位于该兜底底之上；软件快照无法画 AGSL 时至少得到与当前玻璃 tint 同源的圆角红/主题色面板，而不是原生白底或空透底。
4) **诊断保留开窗命中**：新增 `earlyHitCnt/lastEarlyHitInfo/lastAncFallbackInfo`；`早=` 字段改为 `早=扫描次数中命中次数`，有实际插层/已有层命中时记录目标类、资源、尺寸、visibility、alpha 与 `替底=祖先类<-原背景类 兜底描述`，后续关闭后的空扫不再覆盖该峰值；普通 `大[...]` 诊断补充 `a=alpha`。未改：AGSL 玻璃公式、壁纸/条带/字色、胶囊与宿主面板光学、通知中心常规卡、QS 磁贴/滑块、详情内列表与开关布局、点击长按行为；不新增设置项。`BuildTag.DIAG_BUILD="dev-1129"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `47e70d9645f230409555b387ffb4895d17b0000bdd64912867cb3215ac29c6b7`。真机重点看长按弹出过程是否由白面板变为半透明主题色圆角形变卡，以及诊断 `早=N中M 命中 ... 替底=...`；若仍白，需在详情动画未关闭时立即导出诊断或提供慢放抽帧，确认白色是否来自未被祖先替换覆盖的子 View 自绘背景。

**§19.283 dev-1130：详情弹出动画前半段时间线只读探针（2026-12-25 19:5x，依据 dev-1129 19:33 慢放抽帧与“后半帧已改色、前面半帧仍白”反馈；用户回复“开始”确认先做定位探针）**：
1) **dev-1129 真机结论**：诊断 `早=228中228 命中 详情:ConstraintLayout:root_tile_dialog ...;详情:LinearLayout:dialog_layout ... 替底=LaunchableFrameLayout<-InsetDrawable GradientDrawable(-3)`，证明 ty2017 终态详情窗的首帧早扫、插层目标与祖先换底均已执行；00:42 抽帧也出现同源珊瑚红兜底卡。但 00:39–00:41 的白色区域仍从 QS 连接组三磁贴位置开始形变放大，早于/外于最终 `root_tile_dialog` 完整布局，疑似 QS 源磁贴按压/ripple、系统共享元素快照、transition leash 或 SnapshotStartingWindow；仅继续改终态详情祖先无法覆盖前半段。
2) **手势时间线**：新增 `gestureDownAt/animTrace/traceScanInGesture/traceHosts` 与 `traceAnim()`；每次 `ACTION_DOWN` 清空最近手势记录并以按下时刻为 0ms，仅保留 6s 内最多 16 条，诊断生成时输出 `动画史=...`。记录 `DOWN/UP/CANCEL`、`WindowManagerGlobal.addView` 的窗口 type/类名/初始尺寸、ty2017 `watch2017` 挂载、`earlyDetailProbe` 前 4 拍及之后存在结构/候选/插层动作的扫描（`pre 根 宽x高 候N名N选N画N`）、每个新宿主首次 `ensure/ensureSmall/layerOK/addViewFail`、以及 `clearDetailAncBg` 实际替换的祖先背景。
3) **QS 源层快照**：按下后 320/430/560/760ms 只读执行 `traceQsMorph(tag)`（对应 Flyme 长按详情触发窗口），输出当时窗口列表 `type:类名 宽x高`、最多 3 个 `ConnectivityQSTile`/连接资源节点及其向上 3 层父链的类/资源/尺寸/alpha/background/foreground，以及最多 5 个宽度 ≥20% 屏宽、高度 ≥3.5% 屏高且带浅色/Ripple 背景的大层。该探针不替换背景、不改 alpha、不拦截触摸、不改变动画；普通点击也只会产生只读记录。
4) **未改与验收**：本版不改 QS ripple/按压态、不压制系统转场、不改详情玻璃公式/兜底颜色/恢复时机、不动胶囊与通知中心。`BuildTag.DIAG_BUILD="dev-1130"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `66f2f09cbbc976c73c49ccd0b6b71e511d6c8460ace75d56d8e6f809f20336ba`。下次复现后无需卡着详情打开导出：`动画史` 会保留最近一次按下到开窗的窗口/插层/换底时序；若 `qs+... 连[...]` 已出现白色 Ripple/父容器而 `addView ty=2017/layerOK` 更晚，即可确认前半段在 QS 源层或 WMS 转场快照，再据此列 QS 源磁贴或转场修改条目请用户确认。

**§19.284 dev-1131：修正动画探针重复手势重置与截断，增加独立详情窗结构快照（2026-12-25 20:0x，依据 dev-1130 19:55 诊断）**：
1) **dev-1130 样本问题**：诊断 `动画史` 只保留 4 条 `+782~813ms qs+760 ... connectivity_slider_wrapper ...`，没有 `DOWN/addView/layerOK/anc/root_tile_dialog`，且 `详情=...加0`、全文无 `root_tile_dialog/tile_detail/LaunchableFrame`。该报告未捕获到一次完整蓝牙/无线详情开窗（或开窗发生在探针手势窗口外），不能据此判定前半段白层；同时暴露两个探针缺陷：① `hookTouch` 的直挂与 ViewGroup 兜底会对同一 DOWN 多次回调，dev-1130 每次都清空时间线并重置基准/调度，导致 320/430/560ms 事件丢失、760ms 回调在主线程繁忙时集中到 +782ms 后；② 单条 QS 父链与总字段截断过短，真正的 `ConnectivityQSTileViewImpl` 子层被截断，且没有扫描 ty2017 详情窗内部。
2) **探针修正（仍只读）**：新增 `lastTraceDownAt`，300ms 内重复 DOWN 不重复清空时间线/不重复安排快照（原有触摸计数、连拍、detailWatch 行为不变）；采样点改为 250/380/520/680/860/1050/1300ms，手势有效窗口 1.8s→2.4s；时间线容量 16→24、单事件 430→720 字、诊断总输出 1700→3200 字。`traceAnimSnapshot` 拆为 `QS` 与 `详情窗` 两类事件：QS 侧精确记录 `ConnectivityQSTileViewImpl` 自身背景/前景/alpha、向上 1 层父容器及最多 8 个直接子 View；详情窗侧遍历非 NotificationShade 的大窗口（含 ty2017），记录 `LaunchableFrame*`/`root_tile_dialog`/`tile_detail`/`dialog_layout` 与浅色/Ripple 大层。
3) **未改**：不替换 QS ripple/背景、不改按压/长按/转场动画、不改 dev-1129 详情玻璃与兜底绘制；本版仅提高下一次诊断的有效率。`BuildTag.DIAG_BUILD="dev-1131"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `7ac4194485ebe19541df2d90660a4452805f65c5c2b4d2fe15daad2aedfb4731`。复现要求：安装重启 SystemUI 后只做一次长按蓝牙/无线并等详情打开，再导出诊断；`动画史` 应同时包含 `DOWN`、多个 `t+... QS/详情窗`，以及若命中注入则有 `ensure/layerOK/anc`。若仍无 `root_tile_dialog`，说明长按详情走了其它窗口/进程或本次未触发，需要结合慢放时间点另查 WMS starting window。

**§19.285 dev-1132：动画史分组压缩与背景替换精确探针（2026-12-25 20:2x，依据用户选择“先改诊断：先压缩动画史，完整保留 layerOK/anc/背景切换时序”）**：
1) **dev-1131 二次样本结论**：20:10 诊断已捕获完整蓝牙详情终态（`root_tile_dialog 980x1408`、`MediaGlassLayerView` 位于 index 0、`替底=LaunchableFrameLayout<-InsetDrawable GradientDrawable(-3)`、`早=85中85`、`err=无`），QS 周期快照也显示 `ConnectivityQSTileViewImpl` / `connectivity_tiles_wrapper` 在 `MediaGlassDrawable` 与原生 `RippleDrawable` 间变化；但旧 `动画史` 单字段 3200 字且最旧事件占满容量，`layerOK/anc` 之后段与精确背景替换时刻仍可能丢失。本版只处理诊断可观测性，不把 QS 按压/Ripple/转场染色方案落地。
2) **分组缓冲**：删除单一 `animTrace`，改为 `traceKeyEvents`（140 条、单条 320 字、输出 5200 字）、`traceProcEvents`（48 条、单条 180 字、输出 1200 字）和 `traceSamples`（60 条、单条 260 字、输出 3000 字）。`DOWN/UP/CANCEL/addView/watch/ensure/layerOK/addViewFail/anc/bg` 进入关键组，普通 `pre` 扫描进入过程组，QS/详情周期状态进入采样组；诊断仍使用 `动画史=` 总字段，内部以 `要=`、`程=`、`样=` 分段。手势有效记录窗口由 6s 放宽到 8s。
3) **变化才采样**：QS 快照不再每拍重复父链、尺寸、alpha、子 View 长文本，而只生成连接磁贴自身、一层父容器和最多 4 个直接子 View 的背景签名；签名变化才输出 `样=...QS...`。详情窗同样只在结构层/浅色 Ripple 层签名变化时输出，避免空 `结[]白[]` 与重复窗口列表占满缓冲。尺寸与可见性保留在首次结构签名中，用于确认形变起点和终态。
4) **精确背景切换钩子**：新增 `hookBackgroundTrace()`，只读挂钩框架 `View.setBackgroundDrawable(Drawable)`；仅在最近一次 DOWN 后 8s 内、且目标类/资源属于 `ConnectivityQS`、`UnifiedQSTile`、`LaunchableFrame`、`connectivity`、`tile_detail`、`root_tile_dialog`、`dialog_layout` 时记录 `bg 类:资源 尺寸 旧Drawable>新Drawable`，同一 View/旧新背景 150ms 内去重。该钩子不拦截方法、不改参数、不恢复背景、不影响绘制；dev-1129 的祖先兜底替换与恢复也会以 `bg ...`/`anc ...` 留痕。
5) **旧延迟任务隔离**：新增 `traceGestureSeq`，每次有效新手势递增；dev-1130/1131 已安排但未执行的旧采样 Runnable 即使晚到，也会因序号不匹配而不再写入新手势时间线。300ms 内重复 DOWN 仍按 dev-1131 口径不清空、不重排。
6) **未改与验收**：不替换或抑制 QS Ripple、不改长按/点击/转场动画、不改窗口底色、不改 dev-1129 详情玻璃/兜底/恢复逻辑、不动通知中心与胶囊光学。`BuildTag.DIAG_BUILD="dev-1132"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `0d3b83f7aa437cd6cdc67d246f327c288fe0724c29da547ea8b6b635166bb520`，dex 中 dev-1132 字符串计数 11。真机仍只做一次长按蓝牙/无线并等详情完全打开；回传诊断优先看 `动画史=要=` 中 `bg/addView/layerOK/anc` 的毫秒顺序，以及 `样=` 中 QS 背景签名从 `MediaGlassDrawable` 切到 `RippleDrawable` 的时刻。若证据确认白色来自 QS 按压态或系统转场快照，再另列视觉修改条目请用户确认。

**§19.286 dev-1133：关键事件持续环、墙钟与按压状态探针（2026-12-25 20:5x，依据用户在 dev-1133 方向中选择“补强只读探针”）**：
1) **dev-1132 样本复盘**：20:47 首份只有短按/取消，未出现详情结构；20:49 第二份捕获 `早=100中100`、`加4`、`详情末=蓝牙 root_tile_dialog` 与 `详情构` 玻璃层 index 0，但关键时间线仅见 `+0 DOWN/+104 UP`、周期 `watch2017`、`+593 Connectivity MediaGlassDrawable>RippleDrawable` 与两条 `LaunchableFrameLayout GradientDrawable>InsetDrawable`。后两条按保存映射更像关闭/重建时的**恢复原底**，不是首次 `InsetDrawable>GradientDrawable` 兜底；同时缺少 `addView ty=2017/layerOK/anc/ensure`。这说明触摸基准可能漏 DOWN、窗口/层创建早于记录环或被去重，且同一个 `RippleDrawable` 仅进入 pressed/hotspot 状态时不会触发 `setBackgroundDrawable`。
2) **关键事件持续环**：`traceKeyEvents` 不再随每次 DOWN 清空，容量 140→260、单条 300 字、诊断输出 5200→9000 字；每条增加 `HH:mm:ss.SSS` 墙钟，若仍能匹配最近手势则追加 `(+ms)`。`DOWN/UP/CANCEL/addView/removeView/watch/ensure/layerOK/addViewFail/anc/bg/state/detail` 均进入该环。`traceProcEvents` 与 `traceSamples` 仍按最近手势清空，容量与输出分别为 48/900 字、60/2400 字，避免周期树扫挤掉关键事件。
3) **View 身份与替换方向**：新增 `viewTraceId()`（类名:资源名#identityHashCode）和 `traceParent()`；`bg` 事件输出目标 id、尺寸、父层 id、旧新 Drawable，并依据 `detailAncBgSaved` 标注 `兜底`、`恢复`、`QS背景` 或 `换底`。`ensure/layerOK/addViewFail/anc/watch/addView/removeView` 同步使用同一 id，可区分多个 `LaunchableFrameLayout` 实例，避免把旧窗恢复误读为新窗兜底。
4) **窗口移除与按压状态**：`hookDetailWindowAdd()` 同时挂钩 `WindowManagerGlobal.removeView/removeViewImmediate`，仅记录 ty2017 或大尺寸窗口；新增 `hookViewStateTrace()`，只读挂钩相关 View 的 `setPressed/setActivated` 后置状态，输出 `state 类:资源#id ... pressed=true/false bg=...`，120ms 内同 View 同状态去重。状态/背景钩子统一由 `isTraceInteractionWindow()` 门控：最近触摸 12s 内、手势时间窗内或详情目标仍挂载时才查资源名和写环，避免长期全局刷屏。
5) **详情结构变化入关键环**：`traceDetailWindows()` 的结构签名变化除写入 `样=` 外，同时以 `detail ...` 写入持续关键环；`attachEarlyWatch()` 仅在真正新增 preDraw 监听时记录 `watch2017`，消除同一 VTO 每 800ms 重复心跳。
6) **未改与验收**：不拦截/替换/抑制 QS Ripple 或 pressed 状态，不改长按、点击、共享元素/转场、窗口底色、dev-1129 玻璃/兜底/恢复和胶囊光学。`BuildTag.DIAG_BUILD="dev-1133"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `e722555ef7cf87ae77471c999770e48ebc84264817b22034ae5246681194b44b`，dex dev-1133 计数 11。复现仍只做一次长按蓝牙/无线并等详情完全打开；诊断优先按墙钟核对 `state`、`bg [兜底/QS背景/恢复]`、`addView/removeView`、`layerOK`、`anc` 与 `detail` 的先后。若 `state pressed=true` 后由系统转场带走白快照、而无背景对象替换，即可把下一步收敛到 QS 按压态或转场压制方案，并另列视觉修改条目确认。

**§19.287 dev-1134：修正按压前置钩子并补 Drawable 状态、hotspot、starting surface 图层探针（2026-12-25 21:1x，依据 dev-1133 21:00 诊断与用户选择“先补探针”）**：
1) **dev-1133 样本复盘**：21:00 诊断捕获一次成功长按：`21:00:02.517 DOWN`，约 +563ms 新建 `LaunchableFrameLayout`/Inset，+572ms `addView ty=2017`，+595ms `InsetDrawable>GradientDrawable [兜底]`、`anc`、`layerOK`，+599ms `root_tile_dialog` 结构可见，+754ms QS `MediaGlassDrawable>RippleDrawable`，UP 在 +1368ms，21:00:06 `removeView`，21:00:08.819 `GradientDrawable>InsetDrawable [恢复]`。这证明详情窗创建后的注入在首帧布局附近已完成，前半段白更可能发生在 ty2017 新窗创建前的 QS Ripple/pressed/hotspot 或系统 starting surface/transition leash 快照。dev-1133 只在关闭时记录到详情层 `pressed=false`，未记录 QS `pressed=true`；不能据此排除 Flyme 自定义触摸/状态分发、`Drawable.setState` 内部状态或 hotspot 驱动的 Ripple 绘制。
2) **View 状态钩子修正**：`hookViewStateTrace()` 由“空 before + after”改为直接在 `setPressed/setActivated` before 回调读取入参，仍只记录、不拦截、不改参数；事件继续使用 `state 类:资源#id ...` 格式与 120ms 同状态去重。
3) **Drawable 状态与 hotspot**：新增 `hookDrawableStateTrace()`，只读挂钩框架 `Drawable.setState(IntArray)` 与 `Drawable.setHotspot(Float,Float)`。仅在最近触摸/手势/详情挂载交互窗口内，对 `RippleDrawable`/`StateListDrawable` 且 callback 为相关 QS/详情 View 的对象记录：`dstate <view> <Drawable类>#id P/A/S/E 旧位>新位 bg=...`，只在 pressed/activated 位变化时写环；hotspot 按同一 Drawable 250ms 节流输出 `hot <view> x,y`。不调用 `setState`、不消费触摸事件、不替换/抑制 Ripple。
4) **starting/transition 图层名事件**：`SurfaceLayerProbe` 在既有图层计数之外新增最多 40 条墙钟事件环，匹配 `SnapshotStartingWindow`、`startingWindow`、`task-snapshot`、`transition-leash`、`animation leash`、`screenshot rotation`、`Bounds for - NotificationShade`；同名 1s 内去重，`drainTransitionEvents()` 由 `ShadeGlassSkin.traceAnimSnapshot()` 在 250~1300ms 采样时取走并以 `surf HH:mm:ss.SSS <layer>` 写入持续关键环。该数据只来自 `SurfaceControl.Builder.setName` 既有只读钩子，不操作 Surface 事务、截图或转场。
5) **未改与验收**：不替换/染色/抑制 QS Ripple 或底板，不改 `setPressed`、hotspot、长按阈值、共享元素/窗口转场、starting window、窗口底色、dev-1129 详情玻璃/兜底/恢复逻辑，也不动通知中心、滑块与胶囊光学。`BuildTag.DIAG_BUILD="dev-1134"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `5acb9fd03673df5a2eb9e0c54bfc45c26506294ba9e219218022c12664598806`，dex dev-1134 计数 11，v2/v3 签名通过。复现仍只做一次长按蓝牙/无线并等详情完全打开；下次按墙钟核对 `state`、`dstate`、`hot`、`surf` 与 `addView/layerOK/anc/bg` 的先后。若 QS 按下后先出现 `dstate P`/`hot` 且白色区域早于 `surf SnapshotStartingWindow/transition-leash` 与 `addView ty=2017`，再列 QS 源按压层的视觉试验规格请用户确认；若 `surf` 快照/leash 更早，则转列系统转场/starting surface 方向。

**§19.288 dev-1135：QS 触摸目标、具体 Drawable 分派、前景/Overlay 与背景切换栈补盲（2026-12-25 21:4x，依据 dev-1134 21:24 有效长按诊断与用户“好”确认）**：
1) **有效样本复盘**：第二份 dev-1134 诊断（sha256 `11ed5042f799359af300c055a62e9b707f74653540424c76880782371e67e2f6`）捕获两次长按：`21:20:26.946 DOWN` 后 +566ms 新建 `LaunchableFrameLayout`/Inset、+574ms `addView ty=2017`、+607ms `InsetDrawable>GradientDrawable [兜底]`/`anc`、+608ms `layerOK`、+638ms QS `MediaGlassDrawable>RippleDrawable`，UP +1409ms，+2889ms `removeView`；第二次 `21:20:30.924 DOWN` 后 +417/+424/+439/+440/+603ms 出现同构链路。两次均无 QS `setPressed=true`、`dstate` 或 `hot`，仅在关闭后详情容器出现 `pressed=false`；长按窗口内无新 `SnapshotStartingWindow`，`surf` 为旧 leash 残留。结论仍是：终态注入足够早，开窗前 400~570ms 的白色源形变未被现有按压探针覆盖；不能据此认定 Ripple 不存在，可能是触摸实际落在包装/子 View、具体 Drawable 重写分派、前景/Overlay 自绘或 Flyme 自定义状态链路。
2) **触摸坐标与命中链**：`hookTouch` 将 `MotionEvent` 与事件源传入 `onShadeTouch`；新手势首条 `DOWN` 后输出 `touch x,y hit=<类:资源#id> 宽x高 chain=<最多4层父链>`。命中测试按 ViewGroup 子 View 逆序、可见性、left/top/translation 做基础坐标转换，只读取坐标和 View 层级，不拦截/消费/改写触摸。
3) **QS 状态目标扩大**：新增 `isTraceStateTarget(View)`，在原 `ConnectivityQS/UnifiedQSTile/LaunchableFrame/connectivity/tile_detail/root_tile_dialog/dialog_layout` 精确口径外，向上最多 8 层匹配 `QSTile`、`QsMedia`、`UnifiedTile`、`Connectivity`、`QuickSettings`、`QSContainer`、`QSPanel`、`quick_settings`、`qs_`、`tile`、`media_tile`；背景、View 状态、Drawable 状态、hotspot、前景与 Overlay 探针统一使用该目标判定。
4) **具体状态方法与原始计数**：`Drawable.setState` 之外，沿继承链查找并挂钩 `RippleDrawable`、`StateListDrawable`、`DrawableContainer` 的实际 `setState`（同一 Method 去重）；`setHotspot` 同时挂基类与 `RippleDrawable`。新增 `View.drawableStateChanged` before 只读钩子，按 View 记录 P/A 位组合变化为 `dsc ...`。诊断行新增 `探针计=触N 态命中/门控 绘命中/门控 热命中/门控 变命中/门控 前N 覆N`，用于区分系统未调用、类型不符、callback 非 View 或 QS 过滤漏掉。
5) **前景与 ViewOverlay**：新增 `View.setForeground(Drawable)` 只读钩子，输出 `fg <view> 旧>新`；通过 `View.getOverlay()` after 回调建立 `ViewOverlay/ViewGroupOverlay -> 宿主 View` 弱映射，并挂钩 `ViewOverlay.add(Drawable)` 与 `ViewGroupOverlay.add(View)`，输出 `ovl+D/V <host> ...`。不替换前景、不移除 Overlay、不影响绘制。
6) **背景切换调用栈与旧转场清理**：QS `MediaGlassDrawable>RippleDrawable` 且距上次栈记录超过 1200ms 时，额外输出一条 `bgstack <view> <过滤后的 systemui/flyme/本模块/框架栈帧>`，每手势/限频获取，用于确认是系统恢复原背景还是本模块 `applyQsTrans` 链路触发。`SurfaceLayerProbe.clearTransitionEvents()` 在新的有效 `DOWN` 时清空旧 starting/leash 环与去重时间，避免把上一轮转场误读为本次事件。
7) **未改与验收**：本版不替换/抑制/染色 QS Ripple、前景或 Overlay，不改长按阈值、触摸分发、点击/长按行为、窗口转场、starting surface、窗口底色、dev-1129 详情玻璃/兜底/恢复、通知/滑块/胶囊光学与字色规则；不新增设置项。`BuildTag.DIAG_BUILD="dev-1135"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `87804977a64c47928b186363a972c956ed1892258cdacecfc4db421b2c61f4b2`，dex dev-1135 计数 11，v2/v3 签名通过。复现仍为一次长按蓝牙/无线并等详情完全打开约 1 秒；优先核对 `touch -> state/dsc/dstate/hot/fg/ovl -> bg/bgstack -> addView/layerOK/anc` 的墙钟顺序与 `探针计`。若按压源仍无任何状态/前景/Overlay 事件，再考虑系统共享元素/转场快照方向的独立只读探针或另列视觉试验规格。

**§19.289 dev-1136：QS 长按探针降噪、最近触摸锚点与长按保持标记（2026-12-25 21:47，依据 dev-1135 首份诊断与用户“好”确认）**：
1) **样本问题**：dev-1135 首份诊断（sha256 `534022fa8ffb4fbf456748cb3963cabe87bc3a773fecbbc04c0b321b8d739156`，SystemUI pid 20001）探针已加载且计数为 `触1 态0/2 绘23/411 热0/0 变1641/2630 前0 覆0`，但持续关键环被 QS 布局期 `dsc ... E` 占满，输出段 123 条全部为 `dsc`，未保留 `DOWN/touch/addView/layerOK/root_tile_dialog`；当前树包含 `QSCustomizer/tile_edit_container/qs_edit_done_bt`，且 `详情=0...加0`，不能作为有效长按详情样本，也不能据此认定 QS 无按压状态。
2) **dsc 降噪**：`traceDrawableStateChanged()` 仍累计 `变命中/门控` 原始计数，但每个 View 首次回调若仅为 `E/S` 等非 P/A 状态，只记录状态缓存、不写关键环；仅在后续 pressed/activated 位出现或消失时输出。若首次观察即为 P/A=true，保留一条 `dsc`，避免新建磁贴直接进入按压态时完全漏记。
3) **非磁贴目标排除**：`isTraceStateTarget()` 改为沿父链逐层判定；连接组/详情精确类名与资源名仍优先命中，随后排除 QS 编辑/自定义器、编辑完成按钮、页脚、页面指示器、亮度/音量滑块、SeekBar 等非本次连接磁贴按压链路，再执行 QS 宽匹配，减少整树布局状态洪泛。
4) **最近触摸独立锚点**：`traceTouchTarget()` 的坐标、命中 View、尺寸与最多 4 层父链除写入关键环外，同时保存为 `最近触=<墙钟事件>` 并在诊断汇总行输出；该字段不随动画史环形缓冲淘汰，便于关键环再次被高频事件占用时仍能确认最后一次 DOWN 的实际命中目标。
5) **长按保持与高频上限**：新手势 DOWN 后 450ms 若未收到 UP/CANCEL 且手势序号未变，输出一条 `longhold`，用于区分短按取消与系统长按阈值触发；`state/dstate/hot/dsc` 按手势分别限制为 24/32/24/24 条，达到上限时仅输出一次 `<类型>-cap` 提示，原始门控/命中计数继续累计。`fg/ovl/bg/bgstack/touch/addView/layerOK/anc` 等低频结构事件不做该上限裁剪。
6) **未改与验收**：本版仍为只读诊断，不替换、染色、抑制 QS Ripple/前景/Overlay/底板，不改触摸分发、长按阈值、点击/长按行为、转场、starting surface、窗口底色、dev-1129 详情玻璃/兜底/恢复逻辑，也不动通知、滑块、胶囊光学与字色规则；不新增设置项。`BuildTag.DIAG_BUILD="dev-1136"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `53ad0ab12e514aa256a12dc681156b04e3a03ab8b5eaf9007842a4a6a5cd249a`，dex dev-1136 计数 11，v2/v3 签名通过。复测仍只做一次蓝牙或无线磁贴长按并等设备列表/详情完全打开约 1 秒；回传后优先核对 `最近触`、`longhold`、`touch/state/dstate/hot/fg/ovl/bg/bgstack` 与 `addView/layerOK/anc` 的墙钟顺序。

**§19.290 dev-1137：诊断复制现场拉新快照、最新尾部预算与关键事件分级留存（2026-12-25 22:0x，依据 dev-1136 诊断复盘与用户“好”确认）**：
1) **旧快照根因复盘**：dev-1136 诊断（sha256 `6be33efc4eeb11af100842fa23bcfc6cb026290e112d4d9f6d85f78ca98bd4ca`）首行导出时间为 `21:49:29`，内嵌宿主自检却为 `自检=21:49:02`（相差 27 秒；最后一条 bg 为 `21:49:01.360`、最后采样为 `+1570ms`）。代码核实：`hostDiag()`（含 `ShadeGlassSkin.summary()`）仅在 SystemUI 收到 `ACTION_PING` 时异步生成并经 `pongHost` 写入 `KEY_HOST_DIAG`；`showNotificationDiag()` 发出 `pingHost` 后不等待 PONG 就立即用旧 `KEY_HOST_DIAG` 构建正文，`copyBodyNow()` 只刷新首行当前时间而正文仍取对话框创建时的 `diagViewRef.text`。快照内唯一手势为 `21:49:00.269 DOWN (730,2015)` 命中 `keyguard_message_area_container`，+158ms UP，随后 `SnapshotStartingWindow taskId=21361` 并启动气泡胶囊 `MainActivity`；快照外的长按事件天然不会被导出。此外 dev-1135 同时遭受 `traceKeyEvents` 260 条环被布局 `dsc` 淘汰（首条仅剩 `+1082ms`）和 `animTraceText()` 正序拼接后 `.take(9000)` 砍掉最新尾部（末尾截断在半个 `dsc ` 处）的双重截断。
2) **复制时拉新并重算正文**：`buildNotificationDiagText()` 从原 `showNotificationDiagNow()` 抽离为可重复调用的正文构造函数；诊断弹窗「复制」按钮改为非自动关闭的自定义点击：先将按钮置为「刷新中…」，记录当前 `KEY_HOST_DIAG` 原文并 `pingHost()`，每 100ms 轮询，收到新字符串或满 1500ms 超时后重新执行 `buildNotificationDiagText()` 生成完整正文、刷新弹窗 `diagView` 并写入剪贴板。导出首行标明真实 `宿主自检=HH:mm:ss`，第二行标明 `导出时间=` 与 `快照方式=已等新PONG回传 / 等待PONG超时/未变化，取最新缓存`；若处于精简模式（正文不含 `SystemUI 宿主：`），额外从最新 `hostSelf` 完整截取 `通知玻璃=…｜签名=` 段输出为 `通知玻璃完整快照=`，避免精简正则遇到首个 `｜` 截断。Toast 明确报告是否拿到新自检及其时刻。
3) **最新尾部预算与独立成功时间线**：新增 `joinLatestBudget(events, budget)`，从最新事件往回装入预算后按时间正序拼接，`animTraceText()` 的 `要/程/样` 均不再正序截尾。周期性 `detail ty2017` 结构长串移出关键环、改入 48 条 `traceProcEvents` 过程缓冲。`traceKey` 同时镜像到当前手势缓冲 `currentGestureEvents`（最多 120 条）；一旦出现 `addView ty=2017` 或 `layerOK`，立即并在 1600ms 后各快照一次到独立 `lastGoodDetailTrace`（预算 4200 字），在汇总行输出 `详情成史=`。后续短按/错按不会清空或覆盖该字段。
4) **UP/CANCEL 去重与背景分级**：根直钩与嵌套 `ViewGroup.dispatchTouchEvent` 会对同一物理抬手多次回调，现按 `traceGestureHolding` / `lastTraceEndAt` 去重（仅首条 UP/CANCEL 写环；CANCEL 后超过 500ms 的真 UP 仍可另记）。`bg` 仅 `兜底/恢复`、涉及 `MediaGlass` 或宽度与高度均 ≥300 的 `QS背景` 写入关键环；其余 `0x0` 布局重建或普通背景轮换只累计 `换底略N` 并在 `探针计` 展示。`traceKey` 单条长度上限由 300 放宽至 420，以容纳完整触摸源链。
5) **触摸源信息补全**：`touch` 与 `最近触` 改为同时输出局部坐标 `local=x,y`、屏幕坐标 `raw=x,y`、分发源容器 `src=<viewTraceId> 宽x高`、几何推算目标 `hit=`、尺寸与最多 4 层 `chain`；只读取 `MotionEvent` 与 View 属性，不拦截、不改坐标系或分发结果。
6) **未改与验收**：仍为只读诊断与诊断导出链路修正，不替换/染色/抑制 QS Ripple、前景、Overlay 或底板，不改触摸分发、按压状态、长按阈值、转场、starting surface、窗口底色、dev-1129 详情玻璃/兜底/恢复逻辑及通知/滑块/胶囊光学与字色规则，不新增设置项。`BuildTag.DIAG_BUILD="dev-1137"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `bfe3709b8e268815d36235e8212323a838a63fd4cf992703d00ab9943c3d3ab8`，dex dev-1137 计数 11，v2/v3 签名通过。验收：安装重启 SystemUI 后，完成一次蓝牙/无线长按并打开详情约 1 秒，直接回气泡胶囊 App 打开诊断点一次「复制」（弹窗可提前开好，点复制后会自动等新 PONG 并关闭弹窗）；核对导出首行 `宿主自检` 晚于长按结束时刻且 `快照方式=已等新PONG回传`，再看 `最近触/longhold/详情成史/动画史` 的墙钟顺序。

**§19.291 dev-1138：QS 长按白形变最后一批只读补盲（真实消费目标、属性/圆形揭示动画、浅色 Canvas 聚合、首帧 relayout 与兜底色）（2026-12-25 22:1x，依据 dev-1137 有效样本与用户“好”确认）**：
1) **样本结论**：dev-1137 完整诊断（附件 `https://aka.doubaocdn.com/s/qqU04ufU2N`，SystemUI pid 8383，宿主自检 22:01:56）证明导出等待 PONG、最新尾部预算和 `详情成史` 均生效。22:01:50 蓝牙长按：`+0ms DOWN`，几何搜索仍误报全屏 `keyguard_message_area_container`；`+104ms` 蓝牙图标子树 `pressed=true` 且背景为 null；`+627ms addView ty=2017 0x0`，`+656ms root_tile_dialog 980x1408`，`+657ms` 祖先 InsetDrawable 被 GradientDrawable 兜底替换并 `anc/layerOK`，`+687ms pressed=false`，`+805ms ConnectivityQSTileViewImpl MediaGlass→RippleDrawable`，`+1399ms UP`，22:01:53 `removeView` 后恢复。窗口内无 `hot/fg/ovl`，也没有与本次 ty2017 对应的 Activity starting window/task snapshot/transition-leash。现有背景、Drawable 状态、前景、Overlay 与 WMS 图层名探针仍不能覆盖 Flyme 自定义属性动画、圆形揭示、Canvas 自绘白层或新窗首帧 relayout。
2) **真实触摸消费目标**：在既有 `ViewGroup.dispatchTouchEvent` 直钩/组钩上增加 after 结果读取；DOWN 返回 `result=true` 且沿父链属于 QS/详情目标时，按同一 `MotionEvent.eventTime` 只保留递归派发中最先完成的较深层消费者，输出 `real <view> local=x,y` 与独立 `最近达=` 字段。几何 `hit=` 仍保留但明确只是候选层；不拦截、不改坐标、不干预事件分发。
3) **动画/揭示只读事件**：在交互窗口内挂钩 `ValueAnimator.start()`（识别 `ObjectAnimator.target/propertyName/duration`）、`ViewPropertyAnimator.start()`（仅记录目标与时长，不猜属性）和 `ViewAnimationUtils.createCircularReveal` 入参；按手势限条输出 `anim/reveal/vpa`，用于判断 `+104ms` 按压后到 `+627ms` 开窗前是否存在 scale/alpha/圆角/尺寸或圆形揭示形变。不取消、不减速、不替换任何动画。
4) **开窗前浅色绘制聚合**：仅在新手势 DOWN 后 0～950ms 内挂钩 `Canvas.drawColor/drawPaint/drawPath/drawRect/drawRoundRect`，把满足浅色低饱和或带 Shader 的 Paint 按“绘制方法+颜色/Shader+首个非 Canvas 调用类.方法”聚合，950ms 输出一条 `paint ... ×N`；诊断计数新增 `白绘=N`。该探针不修改 Paint/Canvas、不跳过绘制，超时自动停采并清空聚合 Map，避免全时段 Canvas 钩子开销与日志洪泛。
5) **首帧/relayout 与兜底色**：ty2017 早扫窗口新增一次性 `OnDrawListener`，首帧绘制时输出 `firstdraw`；挂钩 `ViewRootImpl.relayoutWindow` 按窗口类型/请求尺寸/title 与 250ms 去重输出 `relayout`，计数新增 `帧=N`。`anc` 兜底事件补充实际 `fill=#AARRGGBB` 与原背景可解析颜色 `oldc=#AARRGGBB/-`，只增强日志，不改变 `0xB3 + snapshotTint`、圆角、替换/恢复时机。
6) **未改与验收**：本版全部为只读诊断和日志可观测性增强，不替换/抑制/染色 QS Ripple、按压动画、属性动画、圆形揭示、转场、starting surface、窗口底色或 dev-1129 兜底/恢复逻辑，不改触摸分发、长按阈值、详情玻璃材质、通知/滑块/胶囊光学与字色规则，不新增设置项。`BuildTag.DIAG_BUILD="dev-1138"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `3f25b30b24b87a63f7affc26ca451b40215f837c12eb484ce68e4c74eeb3f397`，下载 `https://aka.doubaocdn.com/s/a91ROveVyi`，dex dev-1138 计数 11，v2/v3 签名通过。复测仍只做一次蓝牙/无线长按并等详情完全打开约 1 秒，再用 dev-1137 的“复制时等新 PONG”导出；优先核对 `最近达`、`anim/reveal/paint/relayout/firstdraw` 与既有 `state/bg/addView/layerOK/anc` 的墙钟顺序。

**§19.292 dev-1139：A 窗口/动画/Surface 只读补盲 + B1 窗口背景透明可逆试验 + B2 详情兜底不透明可逆试验（2026-12-25 22:4x，用户明确回复“A+B1+B2”确认；不含 C）**：
1) **样本依据**：dev-1138 诊断（`https://aka.doubaocdn.com/s/wcc0cF1OgX`，自检 22:20:43）抓到有效 Wi-Fi 长按：`+13ms real` 为 `QSIconViewImpl:wifi_icon`（证明几何 `hit=` 为误报），`+113ms` 图标子树 `pressed=true/bg=null`，`+561ms addView ty2017`，`+563ms CANCEL`，`UP +1073ms`；`+572ms` 已完成珊瑚兜底替换、`layerOK` 与首次 `firstdraw`。原 `LaunchableFrameLayout` `InsetDrawable` 颜色 `oldc=#AAFFFFFF`（67% 白），而兜底 `fill=#B3FF6E6B` 仅 70% 不透明；`clearDetailAncBg` 跳过 `DecorView` 且未处理 `Window` 背景；`动0/白绘0` 存在非 ObjectAnimator/非 View target 与硬件/RecordingCanvas/SurfaceControl 盲区；连接磁贴底在详情打开后被换回白色 `RippleDrawable`（本条目不处理该项，C 未获批）。
2) **A 只读探针（不改视觉/不拦截）**：
   - `Window.setBackgroundDrawable` 系列 after 钩子只读记录调用时刻、目标窗口 ty2017 标记与新背景内部 ARGB；并在 `wbg` 输出时列出 `Window` 实例上非空 Drawable 字段名与颜色，定位真实窗口背景存储位置。
   - `traceAnimatorStart` 放开普通 `ValueAnimator` 与非 View target：仍限交互窗口内，记录 target 类名、`ObjectAnimator.propertyName`（如有）、`PropertyValuesHolder.propertyName` 列表、`duration` 与插值器类名，沿用每手势 `animLoggedCnt` 32 条上限。
   - `traceAnimSnapshot` 采样计划增加 `600ms` 点，新增 `traceDetailTransforms()` 输出 `xf`：对 ty2017 根 `DecorView` 与 `LaunchableFrameLayout` 记录 `w/h/alpha/scaleX/scaleY/translationX/translationY`，经 `traceKey` 进关键环并每手势最多 24 条，避免 `程=` 预算截断。
   - 只读挂钩 `SurfaceControl.Transaction.setColor`（反射查 `setColor` 重载），仅在交互窗口内聚合记录 `r,g,b≥0.8 且 alpha≥0.5` 的浅色调用（Surface 标识与 RGBA，每手势上限 16 条 `scolor`）。不拦截、不改事务参数。
3) **B1 可逆视觉试验（Window / DecorView 背景临时透明）**：
   - 范围仅限 ty2017 详情窗口：在 `attachEarlyWatch`（`addView` 早挂点）与详情 `clearDetailAncBg` 时执行。保存 `Window`（经字段类型反射从 `DecorView`/`DecorContext` 反查）原 `mBackgroundDrawable`（缺失时回退 `decorView.background`）与原 `DecorView` 的 `View.background`，调用 `Window.setBackgroundDrawable(ColorDrawable(TRANSPARENT))` 并将 `DecorView.background` 设为 `ColorDrawable(TRANSPARENT)`。
   - 存活保护：若该 Window 已处于试验记录内，外部再次调用 `Window.setBackgroundDrawable` 设置非透明背景时，在 after 回调中以防重入方式重设为透明并记录 `wbg re-clear`。
   - 恢复路径：统一 `restoreWindowBgSaved()`，在 `restoreDetailAncBg()` 内调用（关闭/移除图层/恢复链路均经过此处），并在 ty2017 `removeView`/`removeViewImmediate` after 钩子后延迟 60ms 兜底恢复一次；恢复时先 `Window.setBackgroundDrawable(原对象)` 再还原 `DecorView.background` 并 `invalidate()`。不处理、不跳过 `DecorView` 以外 QS 磁贴/滑块背景。
4) **B2 可逆视觉试验（详情兜底改纯不透明）**：`detailSnapshotFallback()` 填充色 alpha 由 `0xB3`（70%）临时改为 `0xFF`（100% 不透明），RGB 仍取 `GlassStyle.snapshotTint`、圆角仍按短边 `0.06`，保存/替换/恢复 `InsetDrawable` 的对象与时机逻辑不变；`anc` 日志 `fill` 会直接显示 `#FF……` 便于核对。若 B2 单独使白/粉白段消失，可证明白是从原 30% 透明兜底下方透出；若仍白则继续看 B1 `wbg` 与 `scolor/xf/anim`。
5) **明确未改（不含 C）**：不改连接磁贴 `MediaGlassDrawable ↔ RippleDrawable` 切换逻辑，不抑制或替换 QS Ripple、按压状态、长按阈值、触摸分发、转场或 `ValueAnimator` 执行；不改详情玻璃材质/AGSL 着色器、通知卡/滑块/胶囊光学与字色规则，不新增设置项。`BuildTag.DIAG_BUILD="dev-1139"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `17677116b16cd48be769ce239cc1ac606133c1ae2bb0659569d15e289194424a`，下载 `https://aka.doubaocdn.com/s/GVx78bCVqD`（备用 `https://aka.doubaocdn.com/s/07LctKD1CE`），dex dev-1139 计数 11，v2/v3 签名通过。复测口径：安装重启 SystemUI 后，做一次 Wi-Fi 或蓝牙长按并等详情打开约 1 秒，再回 App 复制诊断（等新 PONG），重点看 `wbg` 中 Window 原背景字段与颜色、`fill` 是否为 `#FF`、`re-clear` 次数、`scolor`/`xf`/`anim` 及主观白段是否消失/变色。

**§19.293 dev-1140：B1′ 清 Window.mBackgroundFallbackDrawable 可逆试验 + 主时间线截断修正（2026-12-25 22:5x，用户“开始”确认）**：
1) **样本依据**：dev-1139 诊断（`https://aka.doubaocdn.com/s/FgsXFiWfP5`，自检 22:30:49）证明 B2 `fill=#FFFF6E6B` 已生效；`wbg` 抓到 `Window.mBackgroundDrawable=ColorDrawable#0` 与 `decorOld=ColorDrawable#0` 原本就透明，真正存在颜色的是 **`mBackgroundFallbackDrawable:ColorDrawable=#aaffffff(#AAFFFFFF)`**。`窗背=1`、无 `re-clear`、`restore n=1`，说明主背景透明与恢复链路正常，但漏掉了 fallback 字段。`anim-nv=129` 证明 Flyme 形变走普通 `ValueAnimator`+回调；`xf` 全程 `a=1.00 s=1.00 t=0,0`，排除 View 缩放/透明度；`scolor 色=0` 排除 SystemUI 内纯色 Surface 事务；`SnapshotStartingWindow`/`transition-leash` 在 system_server 侧。`动画史` 主关键环因新增探针挤掉 DOWN/real/首次 pressed，`详情成史` 只剩 +541ms 以后，需修复日志预算。
2) **B1′ 可逆试验（仅 ty2017）**：`applyWindowBgTransparent()` 在保存 `mBackgroundDrawable` 与原 `DecorView.background` 后，增加保存 `mBackgroundFallbackDrawable` 原对象并反射置 `null`，同时保存该 `Field` 句柄；`wbg` 日志新增 `fallbackOld=<bgDesc(#ARGB)> clear=<ok/fail>`。`inWinBgClear` 防止防护钩子递归。恢复 `restoreWindowBgSaved()` 中先还原 fallback 原 Drawable 对象、再 `Window.setBackgroundDrawable(原)`、再还原 `DecorView.background`，并输出 `wbg restore n=N`；仍挂在 `restoreDetailAncBg()` 与 ty2017 `removeView` 后 60ms 双通道，保证原 fallback 不会跨下次开窗残留。B1′ 不改 `DecorView` 绘制顺序、不改 `LaunchableFrameLayout` 圆角/兜底 RGB、B2 alpha 继续 `0xFF`。
3) **外部重设防护**：`Window.setBackgroundDrawableResource(int)` 若目标 Window 已在试验记录中，在 after 回调内检查 `mBackgroundFallbackDrawable` 是否非空且非全透明 ColorDrawable；是则防重入置 `null`，`winBgClearCnt` 增加并记 `wbg fallback re-clear`。不对非 ty2017 窗口做任何修改。
4) **日志预算修正（不改变事件顺序）**：`traceKey` 一旦收到 `addView ty=2017`/`layerOK`，将该手势已累积的 `currentGestureEvents` 首段（自 DOWN 起）截存为 `firstSegmentAtDetail`（最多 2800 字）并输出独立字段 `详情首段=`，确保 DOWN、real、pressed=true、首次 addView/兜底始终可见；`animTraceText()` 的 `要=` 预算由 9000 增至 18000，`traceKey` 首条达到 420 字符限制不变。诊断导出总字段预算维持原上限，超出时优先保证 `详情首段` 与 `详情成史` 两段。
5) **未改**：不改 QS 磁贴/Ripple/按压状态/触摸分发/长按阈值/ValueAnimator 执行/转场/Surface 参数；不改详情玻璃材质、AGSL、通知卡/滑块/胶囊光学与字色；不新增设置项。`BuildTag.DIAG_BUILD="dev-1140"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `790cd340e86b3288e1441c0618bf4c58d9083708fe672104aa300d63f8cae87d`，下载 `https://aka.doubaocdn.com/s/CrkfBp067d`（备用 `https://aka.doubaocdn.com/s/RyOHg7Epen`），dex dev-1140 计数 11，v2/v3 签名通过。复测：覆盖安装重启 SystemUI，做一次 Wi-Fi 或蓝牙长按，等详情打开约 1 秒后关闭，再复制诊断（等新 PONG）；重点看 `wbg ... fallbackOld=... clear=ok`、`fallback re-clear` 次数、`详情首段` 的 DOWN/pressed 是否齐全，以及主观白段是否消失。

**§19.294 dev-1141：白色形变层只读定位（decorf/addw-all/anim-stk/形变采样圈/wdraw）+ B3 延后恢复 + B4 白层换珊瑚红 #FF6E6B 可逆试验（2026-12-25 23:0x，用户选定颜色“珊瑚红 #FF6E6B”并回复“开始”确认；包含早先列出的 B3）**：
1) **样本依据**：dev-1140 诊断（`https://aka.doubaocdn.com/s/9XIHxl5bxk`，自检 22:41:30，SystemUI pid 19876）证明 B1′ 已先于首帧清掉 ty2017 的 `Window.mBackgroundFallbackDrawable=ColorDrawable#AAFFFFFF`（`wbg ... fallbackOld=...#AAFFFFFF clear=ok`，形变期间 `fb` 保存=1），B2 不透明珊瑚兜底 `fill=#FFFF6E6B` 已生效，但用户慢放抽帧中展开与回收两段仍出现半透明白色圆角形变卡（观感约 `#AAFFFFFF`、QS 透出、不模糊），且回收阶段 `wbg restore` 在 `removeView` 后 68ms 就把白底恢复。结论：白色不是 ty2017 的 Window fallback，而是另一处同色（`#AAFFFFFF` 级）承载对象/窗口在形变阶段被绘制或过早恢复。
2) **A 只读定位（不改视觉/不拦截）**：
   - `decorf`：新增 `ownerDrawableFields()`（沿对象继承链枚举所有 `Drawable` 类型实例字段）与 `decorWhiteProbeAndSwap()`：对 ty2017 DecorView 与对应 Window 枚举全部 Drawable 字段并记 `decorf <tag> <view> D/W.字段=bgDesc(#AARRGGBB)`（每手势≤20 条，420 字）；采样时 `decorfAllWindows()` 枚举 SystemUI 进程内前 6 个窗口的 DecorView/Window 浅白 Drawable 字段，记 `decorfall <tag> ty{...}`（≤14 条）。
   - `addw-all`：`WindowManagerGlobal.addView` after 钩子在交互窗口内不再按 ty/尺寸过滤，记录所有新增窗口 `addw ty=... title=... view 宽x高`（≤24 条）与 `remw ty=...`（≤12 条）；新增 `updateViewLayout` after 钩子，仅 ty2017 记 `uwl view w/h/x/y/a/title`（120ms 同值去重、≤16 条）。
   - `anim-stk` / `anim-val`：`traceAnimatorStart` 对 `duration≥300ms` 的非 View target `ValueAnimator` 记录过滤后的创建堆栈、`listeners` 类名、`mUpdateListeners` 监听器类名及其捕获字段（View 捕获写 `viewTraceId`），并补挂 update 监听记录第 1/3 帧数值；每手势≤8 条。
   - **形变采样圈**：`duration≥300ms` 的非 View 动画或 ty2017 `removeView` 之后启动，每 90ms 采样 0~900ms（共 11 点，每手势≤40 条），每点记录所有 SystemUI 窗口列表（ty:类名#id）、ty2017 尺寸/附着/可见、连接磁贴 alpha/scale/背景、详情宿主 alpha/scale，同时 drain `surf` 转场事件；第 0/3/6/10 点额外跑 `decorfAllWindows`。新手势 DOWN 取消上一圈。
   - `wdraw`：交互窗口内只读挂钩 `ColorDrawable.setColor(int)` 与 `GradientDrawable.setColor(int)`，仅记录浅白颜色（`isLightTraceColor`）的调用堆栈（≤8 条），不拦截不改色。
3) **B3 延后恢复（可逆）**：ty2017 `removeView/removeViewImmediate` 后的背景恢复由 60ms 改为 `scheduleCloseRestore(900L)`：`closeRestoreRunnable` 执行时若 SystemUI 仍有可见 ty2017 详情窗（附着+isShown+VISIBLE+有尺寸）则每 200ms 顺延；就绪后统一执行 `restoreWindowBgSaved()` → `restoreDecorWhiteSwaps()` → `restoreDetailAncBg(true)`。`restoreDetailAncBg(force=false)` 在 `closeRestorePending` 为真时直接返回，避免其它清理链路抢先还原白底；新 ty2017 开窗若发现挂起中的恢复，先撤销并还原上一轮遗留对象再执行原清除流程。不改变清除/兜底颜色与圆角。
4) **B4 白层换色试验（可逆）**：在 `applyWindowBgTransparent()` 清完 Window fallback 后、以及长按期间新增的非 2040 类型窗口 addView 后，调用 `decorWhiteProbeAndSwap(..., swapEnabled=true)`：命中的 DecorView/Window 上浅白 Drawable 字段（`isLightTraceColor`，排除已为珊瑚色的）临时替换为珊瑚红 **`#FF6E6B`**（与 B2 兜底同色）；原 `ColorDrawable` 换成 `ColorDrawable(#FF6E6B)`，`GradientDrawable` 克隆 `constantState` 后 `setColor(#FF6E6B)` 保留原形状/圆角，其它类型以短边×0.06 圆角矩形珊瑚 Gradient 兜底；原对象与字段句柄保存在 `decorWhiteSwaps`，关闭后随 B3 恢复并输出 `whiteswap restore n=.. ok=..`，每次替换输出 `whiteswap <tag> 字段 from=#.. to=#FF6E6B`（≤12 条）。不处理 ty2040/QS 磁贴、不抑制 QS Ripple。
5) **日志修复**：`onShadeTouch` DOWN 不再清空 `firstSegmentAtDetail`（改为独立成功首段缓存，只在出现 `addView ty=2017`/`layerOK` 时截存），新增探针计数在 DOWN 复位。
6) **未改**：不抑制/替换/染色 QS Ripple、磁贴/滑块底板、触摸分发、按压状态、长按阈值、转场、starting surface、ValueAnimator 执行、详情玻璃材质/AGSL 与通知/胶囊光学字色规则；不新增设置项；C 方案与通知中心玻璃颜色统一线仍未批准/冻结。`BuildTag.DIAG_BUILD="dev-1141"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `714080701ee0b8fea24ccb3d387a483ca1408749be5e53e3d6652c9ff3764350`，字节 1752284，下载 `https://aka.doubaocdn.com/s/DSycKUSrtv`（备用 `https://aka.doubaocdn.com/s/St6GOKUlGF`），dex dev-1141 计数 11，v2/v3 签名通过。复测：覆盖安装并重启 SystemUI，一次长按 Wi-Fi 或蓝牙，等详情完全打开约 1 秒，再关闭等回到 QS 约 1 秒，回 App 复制诊断（等新 PONG）；主观确认展开/回收白色形变卡是否变为珊瑚红 `#FF6E6B`（注意是否只变部分层），日志重点看 `whiteswap/whiteswap restore`、`decorf/decorfall`、`anim-stk/anim-val`、`形变[tag+ms]`、`addw/remw/uwl`、`wdraw` 与 `wbg`/`anc` 的墙钟顺序。

**§19.295 dev-1142：白色形变层子树定位（animdump/bgsrc/sct/白树）+ 探针降噪 + B4′ 子树白底换珊瑚红 #FF6E6B 可逆试验（2026-12-26 07:5x，用户回复“开始”批准 7 条）**：
1) **样本依据**：dev-1141 诊断（`https://aka.doubaocdn.com/s/wE4HhOO3E3`，自检 07:43:38，SystemUI pid 31084）中 B4 零命中（无 `whiteswap`，`decorf wbg2017 DecorView` 4 个 Drawable 字段全透明，`decorfall` 全部窗口无浅白字段）→ 白色不在 Window/DecorView 自身 Drawable 字段；B3 已生效（`removeView` 后 +901ms 才 `wbg restore`）；`wdraw GradientDrawable=#FFFFFFFF` 4 次出现在 `addView ty=2017` 前 8~12ms，但旧栈被 `.take(170)` 截到只剩本模块帧；`anim-stk` 显示 350ms `TransitionAnimator$InterpolatedAnimation` / `AnimatedDialog` 驱动的形变动画，`xf/uwl` 恒定；`attachEarlyWatches()` 每 ~800ms 无条件 `applyWindowBgTransparent` 刷 `decorf wbg2017` 把关键行挤出截断。
2) **只读定位补强**：
   - `wdraw` 修栈：新增 `traceCallerStack(maxFrames)`（跳过本模块/Xposed/Thread/Handler 帧，输出 `类简名.方法:行`），`wdraw` 改用 6 帧、≤230 字、上限提至 12 条。
   - `bgsrc`：新增 `hookViewBackgroundSource()`，挂钩 `View.setBackgroundDrawable(Drawable)` after，交互窗口内对浅白 `GradientDrawable/ColorDrawable`（排除 Ripple）记 `bgsrc <view> 宽x高 bg=.. #drawableId root=.. stk=..`（同 key 200ms 去重，≤16 条）。
   - `animdump`：新增 `dumpFields()` 递归字段 dump，`traceAnimStk` 对 300~450ms 或含 TransitionAnimator/AnimatedDialog 的动画 dump 监听器/`$controller` 前 1 个（depth 3, ≤16 字段，420 字，≤6 条 `animdump`）。
   - `sct`：新增 `hookSurfaceTransactionTrace()`，只读挂钩 `SurfaceControl$Transaction` 的 `setMatrix/setAlpha/setCornerRadius/setPosition/setCrop/setScale`，交互窗口内记 `sct <方法> sc=.. args=.. stk=..`（≤24 条）。
   - `白树`：形变采样时 `whiteTreeProbe(tag, allowSwap)` 遍历 ty2017 全部根 + ty2024/2038 的 RegionIntercepting 根 + 手势期间新增窗口（BFS ≤1500 节点/根、跳过 NotificationShadeWindowView 子树上限 48），面积 ≥ 全屏 2% 的浅白 bg/fg 记 `白树 <tag> ...`（签名变化才写，≤10 条）。
3) **降噪**：`attachEarlyWatch` 仅在 `winBgViewSaved` 未含该 root 时调用 `applyWindowBgTransparent`；`decorf`/`decorfall` 仅在签名变化时写；`traceAnimatorStart` 采样圈仅对本手势 `currentGestureHadDetail && DOWN 后 ≤4500ms && 300~450ms` 动画触发（QS 收起/指示条 500ms 不再触发）。
4) **B4′ 子树白底换色（可逆，`#FF6E6B`）**：`whiteBgColorOf()` 判定浅白（排除 RippleDrawable/类名含 Ripple/Mask）；`whiteTreeProbe` 命中面积门槛的 bg/fg 时 `swapViewWhiteBg()` 经 `coralReplacementFor()` 替换（Gradient 克隆改色保圆角，其它 0.06 圆角珊瑚兜底），保存原对象于 `viewWhiteBgSwaps/viewWhiteFgSwaps`，记 `vwhiteswap bg|fg <view> 宽x高 from=#.. to=#FF6E6B`（≤16 条）；`inViewWhiteSwap` 防重入并守卫 `traceBackgroundChange/traceForegroundChange/bgsrc`。恢复：`restoreViewWhiteSwaps()` 随 `closeRestoreRunnable`（B3 统一恢复）与新开 ty2017 窗撤销残留时执行，输出 `vwhiteswap restore n=.. ok=..`。`applyWindowBgTransparent` 末尾与 `closeSample` 每个采样点（先进 `tryClearNewDetailWindows()` 补清未保存 Window 的 ty2017 DecorView）均调用 `whiteTreeProbe(..., true)`。
5) **未改**：不抑制/替换/染色 QS Ripple、磁贴/滑块底板、触摸分发、按压状态、长按阈值、转场执行、starting surface、详情玻璃材质/AGSL 与通知卡/胶囊光学字色；不新增设置项；C 方案与通知中心玻璃颜色统一线仍冻结。`BuildTag.DIAG_BUILD="dev-1142"`，版本维持 1.06.08（vc608），未 commit/tag/push；APK sha256 `f95e62dc779ca0194da353fd48b80c2004eaf2af3b1951bb5fdaff06dfffd03f`，字节 1756380，下载 `https://aka.doubaocdn.com/s/IvDwJ8MNPR`，dex dev-1142 计数 11，v2/v3 签名通过。
6) **复测**：覆盖安装并重启 SystemUI，做一次 Wi-Fi 或蓝牙长按，等详情完全打开约 1 秒，再关闭等回到 QS 约 1 秒，回 App 复制诊断（等新 PONG）。主观确认展开/回收白色形变卡是否变为珊瑚红；日志重点看 `vwhiteswap/vwhiteswap restore`、`白树`、`bgsrc`、`wdraw`（真实栈）、`animdump`、`sct` 的顺序；若 `vwhiteswap` 零命中且 `sct/animdump` 指向 Surface 事务，则白层在系统转场 Surface 层，需另获批准处理。

## §19.296 dev-1143 形变白卡换色（候选）与探针补盲

日期：2026-12-26（用户批准 7 条拟改条目后执行）

1) **dev-1142 零命中归因**：wdraw 4 条 `#FFFFFFFF` 实为 `Switch.setThumbPosition→StrokeGradientDrawable.setColor`（Wi-Fi 开关滑块），成红鲱鱼；形变期（26.187~27.071）`白树/vwhiteswap/bgsrc/sct/animdump` 全零命中；`wbg restore n=0` 说明 B1′ 清 Window fallback 根本没跑到详情窗（`tryClearNewDetailWindows` 依赖 `w.decorView===v` 而取到的是常驻 2017 窗）；350ms 形变在 `anim-stk` 被 8 条 cap 挤掉，只剩 `anim-val`。
2) **代码/探针缺陷修复**：
 - `attachEarlyWatch` 清底判定改为 `windowBgWinSaved.keys.any { it.decorView===root }`（不再因某个 Window 已存就跳过该根），DOWN 复位 `lastDecorSig/lastDecorAllSig/lastDetailDecor`，`decorf/decorfall` 签名带 root id（防跨手势误吞）。
 - `addView` 钩子改为 before/after：before 调 `earlyCoralBeforeAdd`（仅 ty2017 DecorView，先把背景置珊瑚圆角 `#FF6E6B`，记 `earlycoral ty2017`），after 记录 `lastDetailDecor` 并挂 `restoreEarlyCoralDecor`。
 - 新增 `findDetailDecor(infos)`（优先 `lastDetailDecor` 且附着窗口，否则 ty2017 DecorView），`hasVisibleDetailWindow/closeSample/tryClearNewDetailWindows` 改用它；`形变窗` 采样取消 `.take(150)` 截断并独立成行。
 - `whiteBgColorOf` 支持 BitmapDrawable（1x1 缩放取平均色，浅白则 `tintedBitmapReplacement` SRC_IN 着色），`collectWhiteTreeRoots` 纳入 2040 NotificationShadeWindowView 整树（仅排除 MediaGlassLayerView），`whiteTreeProbe` 全量 try/catch 记 `wTreeErrText`、统计 `wtree计=扫/点/中`、新增 `大视`（面积≥全屏 2% 的 View，含 scale，cap 8 签名变化）与 `白树` 命中日志（cap 10）。
 - `traceAnimStk`：形变候选（300~450ms）可突破 8 条上限至 14 条；新增 `dumpFieldsFocused`（字段白名单 controller/view/surface/window/dialog/drawable/color/alpha/rect，跳过 pool/sync/handler/thread，View 输出 id 尺寸 alpha scale vis bg/fg 与父级）对 listeners/mUpdateListeners 前 2 定向 dump 到 `morphDumpText`（1500 字），summary 输出 `形变控=`；异常写 `ERR:类名:msg`。
 - 新增只读门控钩子：`hookMorphViewSetterTrace`（View setScaleX/setScaleY/setAlpha/setTranslationX/Y，DOWN 后 250~1900ms 且非中性值，按 view/属性/值去重，≤28 条记 `vset`）、`hookMorphPaintColorTrace`（Paint.setColor 浅色，按调用栈去重 ≤40 条记 `pcolor`），`挂=` 显示 `+设定N+绘色N`。
3) **换色候选**：`earlyCoralBeforeAdd` 在 addView before 把 ty2017 DecorView 背景换珊瑚（验证飞行窗口/快照是否读 DecorView 背景）；`swapViewWhiteBg` 位图兜底着色；`closeSample` 每个采样点尝试清未保存 Window 的 ty2017 背景。
4) **未改**：QS Ripple/磁贴/滑块底板、触摸/按压/长按阈值、转场执行（不设 windowAnimations=0）、starting surface、详情玻璃材质/AGSL、通知卡/胶囊光学字色；不新增设置项；C 方案与通知中心玻璃颜色统一线仍冻结。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1143"`，版本维持 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1143.apk`，sha256 `8e09da814b07734a131de3dcfde73fa71b35c080bbfa986f7b1af3f5e6915787`，字节 1764572，备用下载 `https://aka.doubaocdn.com/s/JUtFGXkY5t`，dex dev-1143 计数 11，v2/v3 签名通过；未 commit/tag/push。
6) **复测**：覆盖安装并重启 SystemUI，长按 Wi-Fi 或蓝牙等详情完全打开约 1 秒，再关闭回 QS 约 1 秒，回 App 复制诊断等新 PONG。重点看 `earlycoral/earlycoral restore`、`wbg ty2017 … clear=ok`、`形变窗[`、`大视`、`白树/vwhiteswap`、`wtree计=`、`vset`、`pcolor`、`形变控=`、`详情成史`；主观确认展开/回收白卡是否变珊瑚红。

## §19.297 dev-1144 形变色调统一通知玻璃 tint / 详情卡折射 / QS 误换修复 / 通知背景丢失防护

日期：2026-12-26（dev-1143 宿主诊断 08:15:41 后，用户批准 5 条）

1) **dev-1143 诊断结论**：宿主已加载 dev-1143（`挂=…+设定5+绘色1`）。白色形变层来源确认：`08:15:33.606 pcolor=#AAFFFFFF ← GradientDrawable.setColor:1221/updateLocalState:2516` 在 addView 前已由 Flyme 详情底层写成 #AAFFFFFF（另 `TransitionAnimator.startAnimation` 会在动画启动时 setColor(#AAFFFFFF)）；`vwhiteswap` 仅 1 条且是误换：`37.214 ConnectivityQSTileViewImpl 430x429 #FFFFFFFF→#FF6E6B`（QS 重建磁贴）；关闭时 `wbg/vwhiteswap restore` 在 CANCEL+78ms 提前发生（removeView 时 layoutParams 已空 → ty=-1 → scheduleCloseRestore 没跑到），把祖先还原成白色；`earlycoral` 零命中（before addView 入参或 setBackground 异常被静默吞，dev-1144 加 `早色=` 诊断串）；`透明遮=231` 指向通知行 `mDrawableAlpha<8` 被 dev-1119 逻辑无条件跳过原生绘制，若 alpha 卡低位则背景永久丢失。
2) **形变动画颜色统一通知玻璃样式**：新增 `hookMorphColorSwap()`（before 改入参）：交互窗口 + DOWN 后 150~5200ms + 近白（alpha≥8、min(rgb)≥190、spread≤42，保留每帧原 alpha）+（drawable 已登记或调用栈含 `TransitionAnimator`/`AnimatedDialog`）→ RGB 换成 `GlassStyle.liveTint`（磨砂开）/`snapshotTint` 的 RGB，记 `morphcolor #原->#新`（≤10 条）；开关滑块/PageIndicator/Ripple 栈不命中。新增 `recolorDetailSubstrate()`：详情窗 addView 后与每采样点遍历详情子树，把 `LaunchableFrameLayout`/`root_tile_dialog` 上浅白 GradientDrawable/ColorDrawable 直接换成同 tint（覆盖 addView 前构造函数写死的 #AAFFFFFF）；原色存 `morphTintOrig`，`restoreMorphTint()` 在 closeRestoreRunnable / 新详情开窗撤销时还原并记 `morphcolor restore n= swaps=`；`挂=` 显示 `+换色N`。
3) **详情卡使用玻璃折射**：`detailSnapshotFallback()` 去掉不透明珊瑚兜底，改回 `notifStyleTint(ctx)`（通知玻璃同源半透明 tint，圆角 0.6×短边不变），`MediaGlassLayerView` AGSL 折射玻璃作详情主体；`earlyCoralBeforeAdd` 改为写入通知 tint 0xAA 圆角（`earlytint`），并记录 `早色=` 诊断串（try/from/to/ok/异常）。
4) **修 QS 误换**：`whiteTreeProbe` 中 2040 NotificationShadeWindowView 整树只记 `白树` 日志、不做 B4′ 换色；`isQsSwapForbidden()` 排除 Connectivity/QSTile/QsMedia/TileView/LaunchableLinearLayout/qs_/quick_settings 及祖先；只有详情窗（ty2017 等非 2040 根）才允许 swap。
5) **通知背景丢失防护 + 关闭恢复时序**：`removeView` 识别详情窗改为 `ty==2017 || lastDetailDecor===v || (DecorView && 交互窗口)`，`removeDetailLayer` 在详情层清空时不再立刻还原，改走 `scheduleCloseRestore(900ms)`；`prepare()` 中 `mDrawableAlpha<8` 只拦首次 1.2s，超时且附着/可见/尺寸有效则 `restoreStuckNotifAlpha()`（mDrawableAlpha→255、mBackground.alpha→255、invalidate，记 `nfix`）并放行原生绘制；详情收回后 0/150/400/800/1300ms `scheduleNotifRestoreCheck()` 采样 2040 内 NBV（记 `nrest rows/low/nullBg/fix`），发现低位 alpha 立即修复；summary 增加 `修通=`。
6) **未改**：QS 触摸/按压/长按阈值、转场执行（不设 windowAnimations=0）、starting surface、详情 AGSL 材质本体、通知卡字色；不新增设置项；C 方案与通知中心颜色统一线仍冻结。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1144"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1144.apk`，sha256 `b83f269e53d689ec7a3b278781de1c2ab129b914bffe56fb6e5607ef67d94c12`，字节 1768668，备用下载 `https://aka.doubaocdn.com/s/aFT9tOw5Qc`，dex dev-1144 计数 11，v2/v3 通过；未 commit/tag/push。
8) **复测**：覆盖安装并重启 SystemUI（确认 App/宿主构建都=dev-1144），长按 Wi-Fi 或蓝牙看展开，等详情 1 秒，再退回 QS 看回收动画与通知卡背景，回 App 复制诊断等新 PONG。重点看 `morphcolor / morphcolor restore`、`earlytint`、`早色=`、`修通= / nfix / nrest`、`白树`（不应再有 ConnectivityQSTile 换色）、`形变窗`。

## §19.298 dev-1145 形变 Drawable 解包换色 / 透明材质详情玻璃放行 / 祖先底色玻璃后撤离

日期：2026-12-26（dev-1144 09:01 诊断与 09:03 截图后，用户回复“开始”批准 8 条）

1) **dev-1144 未命中原因**：详情真实底色为 `LaunchableFrameLayout <- InsetDrawable -> GradientDrawable`，旧 `recolorDetailSubstrate()` 只接受外层直接是 GD/CD；`hookMorphColorSwap()` 对未登记 drawable 又要求调用栈含 TransitionAnimator/AnimatedDialog，而构造期 `GradientDrawable.updateLocalState` 不满足；DecorView 早染色目标是 `ColorDrawable(#0)` 且 setBackground 抛 IllegalArgumentException。透明材质（`磨砂=false 材质=透明 透镜=true 壁纸源=true`）下 `drawMedia()` 仍要求 `enabled && lens`，导致 `MediaGlassLayerView` 已插入但 `详情画=0 败D=0 层=1`，祖先 tint 成为可见纯色板。
2) **Drawable 解包与登记**：新增 `forEachMutableColorDrawable()`，支持 GD/CD、LayerDrawable（跳过 RippleDrawable）、InsetDrawable 与 `getDrawable()` 包装；新增 `isDetailSubstrateView()` 仅认 LaunchableFrame/root_tile_dialog/tile_detail/dialog_layout，并显式排除 QSTile/ConnectivityQSTile/QsMedia/UnifiedQSTile。`tintOneSubstrateDrawable()` 保留每帧 alpha、替换为 `notifStyleTint` RGB，原色登记 `morphTintOrig`；直接改色期间用 `inMorphDirectApply` 防止 hook 重入。
3) **早期捕获与调度**：`hookBackgroundTrace` 的 `setBackgroundDrawable` after 钩子调用 `registerDetailSubstrateBackground()`；addView 后与 `ensureDetailLayer()` layerOK 后通过 `scheduleSubstrateRecolor()` 在 0/16/50/120/250/450ms 遍历详情根及 qsDetail 宿主祖先链（≤800 节点、每父 ≤30 子）。`clearDetailAncBg()` 替换祖先背景前先对旧 Inset/GD 树登记换色，避免系统动画器持有旧 GD 每帧继续写白。
4) **动画帧与恢复时序**：已登记 drawable 不再受手势时间/调用栈限制；未登记对象仅在详情形变周期或交互窗内，凭 TransitionAnimator/AnimatedDialog/LaunchableFrame/root_tile_dialog/tile_detail/DetailDialog 栈命中，并排除 Switch/SeekBar/PageIndicator/Loading/EdgeEffect/Flower/ConnectionRate/QSTile/QsMedia。`inDetailMorphPeriod()` 覆盖 closeRestorePending、详情附着、qsDetail 附着及 remove 后 1.8s；`restoreMorphTint()` 直接还原内层颜色并防重入。
5) **DecorView 早染色停用**：`earlyCoralBeforeAdd()` 不再改 DecorView 背景，只写 `早色=decor-skip ...`；旧 `earlyCoralDecor/restoreEarlyCoralDecor()` 保留为空映射恢复路径，避免误改 Window 根。
6) **透明材质详情玻璃放行**：`drawMedia()` 区分 `isDetailGlassHost()`（detailLayerHost、qsDetailTargets、qsDetailLayers）。详情路径条件改为 `shadeGlassSkin && !classic && (enabled || lens || wallpaperSource || lowLatencyStrip)`；普通媒体卡/QS 路径仍为 `enabled && lens && !classic`，不改既有磨砂口径。
7) **祖先 tint 与 AGSL 层级**：详情玻璃绘制成功后 `clearAncBackingAfterGlass()` 将本次 `clearDetailAncBg()` 替换的祖先临时底色置为透明 ColorDrawable(0)（每祖先一次，原 Drawable 仍在 `detailAncBgSaved`，关闭时随 `restoreDetailAncBg()` 还原）；玻璃无帧/GPU 失败/绘制失败时保留通知 tint 兜底。新增 `详情玻璃=ok/gate/gpu/帧/plan/绘败` 计数与 `dglass` 原因切换日志、summary `详情玻璃(...)`。
8) **未改范围**：通知 alpha 修复 `nfix/nrest` 不扩大（本样本 `rows=7 low=0 nullBg=0 fix=0`）；QS 触摸/长按/Ripple、转场执行、starting surface、详情 AGSL shader 本体、字色与设置项均未改；未 commit/tag/push。
9) **构建交付**：`BuildTag.DIAG_BUILD="dev-1145"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1145.apk`，sha256 `d483b8e491cb4f4028f06670cfabb10090a2f3cb6cc05ab18dcd588adfeed8fb`，1772764 字节，备用下载 `https://aka.doubaocdn.com/s/SfwWgF9UiY`，dex dev-1145 计数 11，v2/v3 通过。
10) **复测**：覆盖安装并重启 SystemUI，确认 App/宿主构建均 dev-1145；长按 Wi-Fi/蓝牙观察展开、停留、回收，再看通知卡背景。回传诊断重点：`morphreg/morphcolor/morphcolor restore`、`早色=decor-skip`、`详情玻璃=ok...(ok WxH tint=...)` 或 gate/帧原因、`anc glass-clear`、`nrest/nfix`、QS 磁贴是否保持玻璃不被换色。

## §19.299 dev-1146 止血：QS 玻璃门控回退 dev-1143 / 暂停形变直接写入 / 通知 alpha 延迟稳定修复

日期：2026-12-26（dev-1145 09:18 诊断与 QS 白底截图后，用户回复“开始”批准 5 条止血项）

1) **回退 QS/媒体玻璃门控**：dev-1145 误把普通 QS/媒体路径从本类 `enabled(ctx)`（即 `GlassStyle.shadeGlassSkin`）改成 `GlassStyle.enabled`（磨砂材质总开关）。用户当前为透明材质，后者为 false，导致顶部连接组/媒体卡 AGSL 绘制入口提前返回，而亮度/音量条走独立路径仍有玻璃。dev-1146 的 `drawMedia()` 对 QS、媒体、详情统一恢复 dev-1143 口径：`shadeGlassSkin && lensOn && !classic`；`frostedQs` 仍只在磨砂材质 `GlassStyle.enabled=true` 时走 `drawFrostedFace()`。
2) **暂停形变 Drawable 直接写入**：新增 `morphWriteEnabled=false`。`tintOneSubstrateDrawable()` 与 `hookMorphColorSwap()` 命中候选时只输出 `morphro substrate/frame` 只读日志，不再改 `setColor` 入参、不写 `morphTintOrig`；`clearDetailAncBg()` 不再预染色旧 Inset/GradientDrawable 树。`pcolor/wdraw/morphreg` 等既有探针保留；`restoreMorphTint()` 因无新登记写入而成为空恢复。系统转场快照/Surface 路线未在本版启用。
3) **保留 dev-1144 正确防护**：QS Tile/Connectivity/QsMedia/UnifiedQSTile 禁入子树换色、详情关闭后 `scheduleCloseRestore(900ms)`、QS 背景重建为 `MediaGlassDrawable` 的逻辑均保留。
4) **收紧通知 alpha 修复**：绘制帧 `mDrawableAlpha<8` 时只继续执行原有“跳过原生绘制”的临时保护并记录 `lowAlphaSince`，不再在展开/QS 联动过程中直接 `nfix ... 3->255`。新增 `lastDetailCloseAt` 与 `closeLowAlphaSince`；`notifRestoreSample()` 在关闭后 0/150/400/800/1300ms 采样中要求同一通知行持续低位约 600ms 才调用 `restoreStuckNotifAlpha(... "stable<delay>")`，alpha 恢复后清除计时。
5) **详情玻璃只保留诊断**：`详情玻璃=ok/gate/gpu/帧/plan/绘败` 与 `dglass` 原因日志保留；AGSL 成功后暂不额外撤离祖先兜底底色，避免止血版同时改动祖先背景恢复链。QS 触摸/长按/Ripple、转场执行、starting surface、设置项、通知/QS 视觉口径均未改；未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1146"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1146.apk`，sha256 `a3b5775a1aa1f8ba175cf76d37d159d90eaf0e4b4db1325c57af9f42ba2186a9`，1772764 字节，备用下载 `https://aka.doubaocdn.com/s/A2nTQQV627`，dex dev-1146 计数 11，v2/v3 通过。
7) **复测**：覆盖安装并重启 SystemUI，确认 App/宿主均为 dev-1146；先看 QS 顶部连接组/媒体卡是否恢复 dev-1143 玻璃，再长按 Wi-Fi/蓝牙观察展开回收（本版不承诺白色形变已修复，只保证不再继续写入系统 Drawable），最后关闭详情观察通知背景。诊断重点：`详情玻璃=`、`morphro`、`morphcolor restore n=0`、`nrest`、`nfix[stable...]`；若 QS 恢复而形变仍白，下一版单独做转场 Surface/快照实验，不再扩大 Drawable 改色。

## §19.300 dev-1147 回收后通知玻璃恢复：NBV 直接登记 / 关闭稳定态 alpha 修复

日期：2026-12-26（dev-1146 09:34 诊断与截图后，用户确认颜色口径为“玻璃色”，不恢复 dev-1143 珊瑚 QS 换色）

1) **问题定位**：dev-1146 已恢复 QS 玻璃门控，但通知绘制侧累计 `透明遮=761`，关闭采样却持续 `nrest rows=0 low=0 fix=0`。原因是 `notifRestoreSample()` 只从 `systemUiWindowInfos()` 的 ty2040 根或缓存 `shadeRoot` 遍历；详情 ty2017 移除/窗口根切换后，采样器拿不到真实 `NotificationBackgroundView`。同时 dev-1146 禁止绘制帧修复，导致低 alpha 通知背景只能跳过原生绘制且无人恢复，截图表现为通知卡无玻璃底、分组标题重叠。
2) **NBV 直接登记**：新增 `observedNotifBackgrounds` 弱引用 Set；`beforeOnDraw()` 确认当前 View 为 `NotificationBackgroundView` 后立即登记，不依赖窗口枚举。`notifRestoreSample()` 合并直接登记集合与窗口树遍历结果，输出新增 `tree=<nodes>` 字段；窗口根缺失时仍可采样。
3) **关闭稳定态修复门控**：新增 `maybeRepairStuckNotifAfterClose(v,why,now)`。仅当 `lastDetailCloseAt>0`、关闭已满 900ms、`closeRestorePending=false`、无可见详情窗、View 附着可见且尺寸有效，并且同一 NBV 在 `closeLowAlphaSince` 中持续低位约 500ms，才调用 `restoreStuckNotifAlpha()` 恢复 `mDrawableAlpha/mBackground.alpha=255` 并 invalidate。展开期、关闭动画前 900ms、详情仍可见时均不写 alpha。
4) **绘制路径与采样路径共用状态**：NBV `mDrawableAlpha<8` 时先记录 `lowAlphaSince`，再尝试关闭稳定修复；若修复成功则放行本次原生 onDraw，由下一帧重新进入 AGSL/玻璃绘制。alpha 恢复到 ≥8 时同步清除 `closeLowAlphaSince`。采样延迟增加 1800ms 兜底，修复日志区分 `draw` 与 `scan<delay>`。
5) **新一轮详情开窗复位**：ty2017 addView 时清除 `lastDetailCloseAt` 与 `closeLowAlphaSince`；撤销上一轮 closeRestore 时也复位，避免旧关闭时间影响下一次长按展开。
6) **未改范围**：未恢复 dev-1143 `ConnectivityQSTileViewImpl -> #FF6E6B` 的 QS 换色，未启用 dev-1144/1145 的形变 Drawable 直接改色（`morphWriteEnabled=false` 保持），未改 QS 触摸/长按/Ripple、转场执行、详情 AGSL shader、通知颜色口径与设置项；白色 Shell Transition/Surface 形变层仍需另行批准专项方案。未 commit/tag/push。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1147"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1147.apk`，sha256 `61f6148d99f986bd247244f44b87412402e33a13014eb7cd6113dbbff75c8f9e`，1772764 字节，主下载 `https://aka.doubaocdn.com/s/NhFnuvCmYG`，备用下载 `https://aka.doubaocdn.com/s/V7ML8mJElH`，dex dev-1147 计数 11，v2/v3 通过。
8) **复测**：覆盖安装并重启 SystemUI，长按 Wi-Fi/蓝牙后完整关闭回通知中心，观察安装通知/中国移动/百度地图卡片是否恢复玻璃底；回传诊断重点 `nrest rows=>0 tree=`、`nfix[draw/scan...]`、`透明遮` 是否停止增长、QS 顶部玻璃是否保持。展开/回收白色系统转场不在本版修复承诺内。

## §19.301 dev-1148 详情关闭判定收紧 / 通知采样不截断 / 关闭后主动重绘通知区

日期：2026-12-26（dev-1147 09:47 诊断：全日志 0 条 `nfix`，关闭后 `nrest rows=0 tree=1200`，关闭瞬间 `rows=5 low=0`）

1) **关闭判定收紧**：`removeView` 钩子不再把交互期任意 `DecorView` 移除都当详情关闭。`isDetailWin = ty==2017 || lastDetailDecor===v || looksLikeDetailDecor(v)`；新增 `looksLikeDetailDecor()` 只在 DecorView 子树（≤300 节点）确有 `LaunchableFrameLayout/root_tile_dialog/tile_detail/dialog_layout` 特征时返回 true。避免 dev-1147 日志 09:47:37.392 那种第二次 `wbg restore n=0` 重置 `lastDetailCloseAt`、挡住 900ms alpha 修复门槛。
2) **采样不再被 1200 节点截断**：新增 `collectNotifTargetsFromWindows(nbv, out)`，从 ty2040 窗口根 BFS，节点上限 12000，整枝跳过 `mz_qs_root` / `mz_quick_settings_container`（`isQsBulkSubtree`），输出 `tree=<nodes>` 并在达到上限时带 `!`。`nrest` 同时输出 `obs=<登记数>/<附着数>/<可见有效数>`，用于区分“没登记”与“登记了但不可见”。保留 `rows/low/nullBg/fix` 语义。
3) **关闭后主动重绘通知区**：`closeRestoreRunnable` 在恢复窗口背景/白底替换后调用 `invalidateNotifAreaOnClose("close")`，对已登记且附着的 NBV 及直接父容器做 `invalidate()`，并记 `ninv close n=... tree=... trunc=...`。只触发重绘，不写 alpha、不改颜色、不改动画、不改系统转场。
4) **未改范围**：未恢复 dev-1143 珊瑚 QS 换色；`morphWriteEnabled=false` 保持；未动 QS 触摸/长按/Ripple、转场执行、详情 AGSL shader、通知颜色口径、设置项；未 commit/tag/push。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1148"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1148.apk`，sha256 `3cc5975e238c3836bfd0916cec2986bcab7c78297f3467ac0bb62105fd158c7b`，1772764 字节，主下载 `https://aka.doubaocdn.com/s/VKhQSDpkF5`，备用下载 `https://aka.doubaocdn.com/s/IVeFVaaL5I`，dex dev-1148 计数 11，v2/v3 通过。
6) **复测**：覆盖安装并重启 SystemUI；长按 Wi-Fi/蓝牙完整关闭回通知中心，观察通知卡玻璃底是否恢复；回传诊断重点：`ninv close n=>0`、`nrest obs=.../.../... tree=<非1200>`、`nfix[...]`、`透明遮` 是否停止增长、QS 玻璃是否保持，以及关闭后是否只出现一轮 `wbg restore`。白色展开/回收转场不在本版范围。

## §19.302 dev-1149 修复通知 alpha 修复门槛被常驻 ty2017 拦截窗挡住 + 关闭后延后复核

日期：2026-12-26（dev-1148 09:55 诊断：`nrest rows=5 low=5 fix=0`、`ninv close n=41`、全程 0 条 `nfix`）

1) **根因**：`hasVisibleDetailWindow()` 在 `findDetailDecor()` 为 null 时退回 `infos.filter { ty==2017 }`，把常驻的 `ty2017 RegionInterceptingFrameLayout#b298048 1080x2400`（通知面板打开时可见）当成“详情窗仍可见”，导致 `maybeRepairStuckNotifAfterClose()` 永远返回 false，即使关闭后 `closeLowAlphaSince` 已建立也修不了。dev-1148 的 `nrest rows=5 low=5 fix=0`（关闭动画尾段/重开面板时）即由此阻塞。
2) **修复**：`hasVisibleDetailWindow()` 只认 `findDetailDecor()` 返回的详情 DecorView（附着+isShown+VISIBLE+有尺寸），`findDetailDecor()` 的兜底也只接受带 `looksLikeDetailDecor()` 特征的 ty2017 DecorView，不再把常驻拦截窗算作详情窗。
3) **关闭后延后复核**：新增 `notifRepairEligible(now)`（关闭≥900ms、`closeRestorePending=false`、无可见详情 DecorView）与 `scheduleStuckNotifRecheck(view, now)`。绘制路径命中低 alpha 且已有修复资格时，延后 560ms 复核一次；届时把 `mDrawableAlpha/mBackground.alpha` 恢复为 255 并 invalidate（日志 `nfix[follow]`），覆盖“通知面板重开后只重画一两帧、不再有下一帧 onDraw”的情况。复核时若已不满足资格（打开了新一轮详情）直接放弃。
4) **未改范围**：未恢复珊瑚 QS 换色；`morphWriteEnabled=false` 保持；未动 QS 触摸/长按/Ripple、转场执行、详情 AGSL shader、通知颜色口径、设置项；未 commit/tag/push。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1149"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1149.apk`，sha256 `12b76fdd69633ce864fc169fa1aa02cb107cbefdeefe5687474d65798694f73d`，1772764 字节，主下载 `https://aka.doubaocdn.com/s/siEP7jeWo8`，备用下载 `https://aka.doubaocdn.com/s/PfQgQKciBX`，dex dev-1149 计数 11，v2/v3 通过。
6) **复测**：覆盖安装并重启 SystemUI；长按 Wi-Fi/蓝牙完整关闭回通知中心，等 1 秒看通知卡玻璃底是否恢复；回传诊断重点 `nfix[follow]`、`nfix[draw/scan...]`、`nrest rows=` 是否 >0 且 `low=` 降到 0、`透明遮` 是否停止增长。白色展开/回收系统转场仍不在本版范围。

## §19.303 dev-1150 白底换「玻璃色」/ 关恢复后禁重染 / 面板重开采样 / 关闭恢复去重 / 详情玻璃未绘诊断

日期：2026-12-26（dev-1149 10:24:07、10:25:06 诊断后，用户确认按批准的 1–5 项执行，不启用系统转场抑制）

1) **白色形变层换玻璃色**：`whiteSwapColor` 由珊瑚 `#FF6E6B` 改为通知玻璃同源紫粉 `#AAD9A9E3`（用户口径「玻璃色」）。B4（DecorView/Window 字段）/ B4′（View 背景、位图 SRC_IN）共用该色，日志改为 `to=#AAD9A9E3`；QS 磁贴/媒体/Connectivity 仍由 `isQsSwapForbidden` 禁换，通知面板 root（2040）仍只读。
2) **关闭恢复后本轮交互内禁止重染**：新增 `whiteSwapSuppressed`。`closeRestoreRunnable` 执行 `restoreViewWhiteSwaps()` 后置 true，`decorWhiteProbeAndSwap` 与 `whiteTreeProbe` 在抑制期内只记日志不换色；下一次触摸 DOWN 或新详情 ty2017 addView 时解禁。修复 10:24 日志 `10:24:01.588 restore n=1` 后 `10:24:01.836` 立刻又把 LaunchableFrameLayout 染回的问题。
3) **关闭恢复去重**：`removeView` 钩子收紧为 `v.javaClass.simpleName.contains("DecorView") && (ty==2017 || lastDetailDecor===v || looksLikeDetailDecor(v))`，ty2017 常驻拦截窗或非 DecorView 移除不再触发 `scheduleCloseRestore`，避免 900ms 后二次 `wbg restore`/`ninv`。
4) **通知面板重开采样 + 复核闭环**：rootWatch 检测到 2040 由不可见→可见时调用 `onShadeReopened()`：记录 `nopen closeAgo=<ms> pending=<bool>`，立即做一次 `nrest ...@open` 并重排 0/150/400/800/1300/1800ms 采样。`nrest` 新增 `da=[...]`（当前可见行 `mDrawableAlpha` 分布）与 `visDa=[...]`（attached+可见但不要求 isShown 的 alpha 分布），区分“面板收起导致 isShown=false”与“alpha 卡低”。`maybeRepairStuckNotifAfterClose` 在 `now-first<500ms` 时自动补排一次 `scheduleStuckNotifRecheck`，避免复核首次建立计时后直接退出。
5) **详情玻璃未绘诊断（只读）**：`MediaGlassLayerView` 增加 `drewOnce`；`removeDetailLayer` 移除从未 onDraw 的层时计数并记 `dglass nodraw ... host=... shown/attached`，summary 的 `详情玻璃=` 后追加 `未绘<n> ...`。仅日志，不改绘制/门控。
6) **未改范围**：未抑制/替换系统详情转场动画与 leash 快照（B 方案未获批）；未改 QS 触摸/长按/Ripple、`morphWriteEnabled=false`、通知玻璃门控与颜色口径、设置项；未 commit/tag/push。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1150"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1150.apk`，sha256 `d481c9270c5b5b8407af15b62009ca6413974373c329fe478cafb94eba0e58e3`，1772764 字节，主下载 `https://aka.doubaocdn.com/s/6qsXL7M3JS`，备用下载 `https://aka.doubaocdn.com/s/cnyUu2UaSV`，dex dev-1150 计数 11，v2/v3 通过。
8) **复测**：覆盖安装并重启 SystemUI；长按蓝牙/Wi-Fi 看形变层是否由白变玻璃色（#AAD9A9E3）且关闭后不再被染回；关闭详情后**回到通知中心停留 2–3 秒**再导出诊断，重点看 `vwhiteswap ... to=#AAD9A9E3`、`wbg restore` 是否只出现一轮、`nopen`、`nrest ... da=[...] visDa=[...]`、`nfix[draw/follow/scanopen...]`、`透明遮`、`详情玻璃=...未绘...`。

## §19.304 dev-1151 通知卡玻璃色兜底 + 通知行浅色字 + 详情卡玻璃色兜底（把「珊瑚残留变色」做成通知中心的消息颜色和样式）

日期：2026-12-26（用户批注：“1143 的珊瑚色 QS 磁贴残留，这个残留可以变成通知中心消息颜色和样式吗？我要的就是效果”，批准下列 1–4 条）

1) **通知卡玻璃色兜底（`applyNotifGlassFallback`）**：`beforeOnDraw` 中，若 `NotificationBackgroundView` 的 AGSL 折射走不通——`prepare` 返回 null、无帧超时（>2500ms）或透明玻璃门控不成立（`transparentGlassActive` 为 false 分支）——不再跳过绘制变白/透明：把 `mBackground` 换成同圆角（`radiusOf(v,w,actualHeightOf)`）的 `GradientDrawable`，填充色=`whiteSwapColor`（= `#AAD9A9E3` 玻璃色），`alpha=255`，`mDrawableAlpha=255`，让 Flyme 原生 onDraw 直接画这块玻璃色底。AGSL 正常时不走该分支，仍画折射玻璃。原 `mBackground` 存入 `notifFallbackSaved`（WeakHashMap，保留以便后续回滚）。日志 `nfallback <why> <id> <w>x<h> r=<r> color=#AAD9A9E3`（走 `traceCapped`，上限 12 条）；summary 追加 `兜底=<info> 白字=<n>`。
2) **关闭恢复后保留玻璃色**：`restoreStuckNotifAlpha`（`nfix`）继续只恢复 `mDrawableAlpha/mBackground.alpha=255` 并 invalidate，不清玻璃色底；恢复后下一帧 AGSL 正常则覆盖为折射玻璃，不走 AGSL 时由第 1 条兜底保证保留玻璃色，通知卡不再变回透明/白底。
3) **通知行文字浅色（`lightenNotifRowText`）**：对 NBV 上溯 ≤6 层找 `ExpandableNotificationRow/NotificationRow`，BFS ≤160 节点里的 TextView：textSize≥28f（标题）用纯白 `#FFFFFFFF`，其余（正文/时间等）用 `#E6FFFFFF`；原 `ColorStateList` 存入 `notifTextOrig`；同一行只处理一次（`notifRowTextDone`，>64 清空），计数 `notifTextCnt`，日志 `ntext <id> n=<changed>`。AGSL 正常绘制成功路径也会调用（同上去重），使玻璃色底与折射玻璃上的字色一致。不改 QS / 胶囊文字。
4) **详情卡玻璃色兜底（`drawDetailGlassFallback`）**：`MediaGlassLayerView.onDraw` 调 `drawMedia` 返回 false 时（详情玻璃 `ok0`：门控/GPU/帧/plan 任一失败），用同一玻璃色 `whiteSwapColor` 画圆角矩形（圆角=`min(w,h)*0.06f`）兜底，避免详情卡露白。计数 `dgFallbackCnt`，summary 的 `详情玻璃=` 追加 `/兜底<n>`；前 8 次记 `dglass fallback <id> <w>x<h> r=<r>`。
5) **未改范围**：未抑制/替换系统详情转场动画与 leash 快照（B 方案未获批）；未改 QS 触摸/长按/Ripple 与 QS 视觉；未改 `morphWriteEnabled=false`、AGSL shader、设置项；未新增设置项；未 commit/tag/push；未生成源码包/回溯点。`notifFallbackSaved`/`notifTextOrig` 本版无恢复路径（按用户“保留效果”口径）。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1151"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1151.apk`，sha256 `ca2c9de5241eab3367979cd420423ba1788b96cc705612ee8b72fb7e979fa231`，1776860 字节，主下载 `https://aka.doubaocdn.com/s/5qrC81t36o`，备用下载 `https://aka.doubaocdn.com/s/dY7qz0l9wh`，dex dev-1151 计数 11，v2/v3 通过。
7) **复测**：覆盖安装并重启 SystemUI；展开通知中心看通知卡是否呈紫粉玻璃色（`#AAD9A9E3`）且标题/正文为浅色字；长按蓝牙/Wi-Fi 打开详情再关闭回通知中心，等 1–2 秒确认通知卡仍是玻璃色而非透明/白底；打开详情看详情卡是否不再是白底。回传诊断重点：`nfallback ...`、`ntext ...`、`兜底=... 白字=<n>`、`nfix`、`详情玻璃=.../兜底<n>` 与 `dglass fallback ...`。

## §19.305 dev-1152 通知卡自绘玻璃色底+浅色字（不再依赖 AGSL 成功分支）/ 详情玻璃恢复（1126 透明玻璃口径）

日期：2026-12-26（dev-1151 10:52:35 诊断+截图：通知行无底、字色没变；用户指出「1126 详情卡已经透明玻璃效果过」）

1) **dev-1151 未生效原因定位**：10:52 诊断 `nfallback=0`、无 `兜底=… 白字=` 字段、`画=2029(整面)`、`透明遮=244`、`详情玻璃=ok0/gate0/gpu0/帧0/plan0/绘败0/兜底5`。——通知卡 AGSL 路径返回 true（`painted` 增长），`applyNotifGlassFallback` 只挂在失败/门控分支，一次没进；`prepare()` 用 `mDrawableAlpha` 当玻璃 alpha（Flyme 经常置 0/很小），画出来等于透明，肉眼无底。文字 `ntext` 也未命中（行容器没找到）。详情玻璃所有原因计数为 0、只有兜底 5，是在 `drawMedia` 的 `!host.isShown || !parentVisible(host)` 静默返回（连原因都没记）。
2) **通知卡直接自绘玻璃色底（`drawNotifCardBase`）**：`beforeOnDraw` 磨砂关分支里，对 NBV 且 `isShown+attached+parentVisible+w>=80+h>=40+非展开动画` 的稳定卡片：先在自己的 Canvas 上按实际卡高 `actualHeightOf` / `radiusOf` 画圆角 `#AAD9A9E3` 玻璃色底（按 clipTop/Bottom 裁剪），再尝试 `prepare()+draw()` 叠 AGSL 折射（`prepare` 返回 null/AGSL 画失败都不影响底），最后 `p.result=null` 跳过原生绘制。不再信任 `mDrawableAlpha`（锁屏/收起态它可为 0），保证通知中心可见即有紫粉玻璃底。计数 `notifCardCnt`，前 12 条记 `ncard draw <id> <w>x<h> da=<mDrawableAlpha> agsl=0/1 r=<r>`；summary 增 `通知卡=绘<n> 行<n> 文<n> @<行类>`。
3) **浅色字行识别加固（`findNotifRow`）**：从 NBV 向上最多 14 层，先认 `ExpandableNotificationRow/NotificationRow`，其次认父容器是 `NotificationStackScrollLayout/StackScroll/NotificationList` 的那一层；子树 BFS 上限 320 节点、每节点最多 48 子；标题（textSize≥28f）纯白 `#FFFFFFFF`，其余（正文/时间）`#E6FFFFFF`，原 `ColorStateList` 存 `notifTextOrig`，每行只处理一次；首次命中记 `nrow <id> <类名>`。
4) **详情玻璃恢复（§19.298 dev-1145 透明材质放行口径，还原 1126 的透明玻璃效果）**：
   - `MediaGlassLayerView` 新增 `detailRole`，`ensureDetailLayer` 创建即置 true；`isDetailGlassHost` 优先认 `(host as? MediaGlassLayerView)?.detailRole==true`，不再只依赖 WeakHashMap 映射。
   - `drawMedia` 对详情层不再用 `!host.isShown || !parentVisible(host)` 二次拦截（能在 onDraw 里被调到就说明在画）；尺寸不足记 `recordDetailGlass("size", w x h)`。详情层失败仍保留 dev-1151 的玻璃色圆角兜底作最后防线，AGSL 正常时画透明折射玻璃（不铺底色）。
   - 门控未改：`shadeGlassSkin && lensOn && !classic`（dev-1146 口径）。
5) **未改范围**：不改 QS 触摸/长按/Ripple、QS 磁贴与滑块、长按阈值、系统转场动画/leash 快照、胶囊光学、设置项；不改 `whiteSwapColor` 口径（仍 `#AAD9A9E3`）；未 commit/tag/push；未生成源码包/回溯点。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1152"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1152.apk`，sha256 `b55af9aaa9085005876f391aa7266e43ba7dbcab2093730d20ae05e9e3359c5a`，1776860 字节，主下载 `https://aka.doubaocdn.com/s/mgahaWt3FA`，备用下载 `https://aka.doubaocdn.com/s/8SchdvxOZU`，dex dev-1152 计数 11，v2/v3 通过。
7) **复测**：覆盖安装并重启 SystemUI；展开通知中心确认每张通知卡有紫粉玻璃底、标题/正文为浅色字；长按蓝牙/Wi-Fi 打开详情确认详情卡是透明折射玻璃（不是纯色兜底板）；关闭回到通知中心再确认卡片底色和字色还在。回传诊断重点：`通知卡=绘… 行… 文… @…`、`ncard draw … da=… agsl=…`、`nrow …`、`ntext …`、`详情玻璃=ok<非0>…/兜底0`、`dglass ok …`、`详情构=… [0]MediaGlassLayerView`。

**dev-1152 真机验证（11:40:00 诊断）**：`通知卡=绘4 行3 文27 @ExpandableNotificationRo…`（4 张通知卡自绘玻璃底、3 行 27 个文字已转浅色）；`详情玻璃=ok2/gate0/gpu0/帧0/plan0/绘败0/兜底0(ok 980x1408 tint=#74D9A9E3)`（详情透明折射玻璃正常画出、未走兜底）；`透明遮=0`（上一版 244）；`详情=0包0裹0画2败D0层0加2`；`画=865(整面)`。截图待用户确认。

## §19.306 dev-1153 修通知卡实色 alpha（Paint/GradientDrawable 的 setAlpha 覆盖）+ 详情回收低 alpha 窗仍叠 AGSL

日期：2026-12-26（dev-1152 11:50:38 诊断+截图：详情回收瞬间通知卡/音乐卡呈不透明 #D9A9E2 实色紫板，约 0.5s 后才变回玻璃；用户批准第 1、2 项；第 3 项 QS 白底、第 4 项系统转场 C 方案未批准不做）

1) **实色紫板根因**：`Paint.setAlpha(255)` 会改写 paint color 的 alpha 位；dev-1152 `drawNotifCardBase` 在 `notifCardPaint.color = 0xAAD9A9E3` 后又写 `notifCardPaint.alpha = 255` → 变成 `0xFFD9A9E3`（截图采样 `(217,169,226)` 与 `#D9A9E3` 一致）。dev-1151 `applyNotifGlassFallback` 的 `GradientDrawable.alpha = 255` 同理覆盖 `setColor` 的 0xAA alpha。修复：两处都删除 alpha=255；`drawNotifCardBase` 直接使用 `whiteSwapColor`（`#AAD9A9E3` 半透明），`applyNotifGlassFallback` 的 GradientDrawable 仅 `setColor(whiteSwapColor)`。
2) **“约半秒后恢复成玻璃”根因**：详情回收时 Flyme 把 NBV `mDrawableAlpha` 压到 <8，`prepare()` 走 `drawableAlpha<8` 分支返回 null（11:50 诊断 `回退=1161(透明1159)`），故此窗口只有自绘底、没有 AGSL 折射；0.5s 后 `mDrawableAlpha` 回升才叠上。修复：`prepare()` 新增可选 `ignoreLowAlpha=false`；仅通知卡自绘分支调用 `prepare(view, ctx, ignoreLowAlpha = true)`，此时跳过低 alpha 门控、`glassAlpha=1f`，整段回收窗口都叠 AGSL；其他视图（媒体/QS/详情/普通通知路径）仍走原 alpha 门控不变。新增计数 `通知卡=… 低a叠=<n>`（自绘底成立且 da<8 时仍叠上 AGSL 的帧数）。
3) **未改**：① QS 磁贴在详情交互/回收窗仍还原成系统原生 `#FFFFFFFF`（`restoreQsTrans` 口径未动，未做重包 MediaGlassDrawable）；② 系统转场/leash/starting window 白底的 C 方案未做；③ 不改 QS 触摸/长按/Ripple、滑块、胶囊光学、设置项、`whiteSwapColor` 口径；未 commit/tag/push。
4) **构建交付**：`BuildTag.DIAG_BUILD="dev-1153"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1153.apk`，sha256 `322c4f4e815608f62c21aa77b0cb6df3ddb2462270321b393d781ff9d14655ea`，1776860 字节，主下载 `https://aka.doubaocdn.com/s/AKAPnj4E8A`，备用下载 `https://aka.doubaocdn.com/s/wc7UDBQX7n`，dex dev-1153 计数 11，v2/v3 通过。
5) **复测**：覆盖安装重启 SystemUI；展开通知中心看通知卡/音乐卡是否为半透明紫粉玻璃（能透出壁纸，不是实色板）；长按蓝牙/Wi-Fi 展开详情再关闭，紧盯回收瞬间通知卡和 QS 连接组磁贴是否还有实色/白块、是否约 0.5s 后才恢复；回传诊断重点 `通知卡=绘… 行… 文… 低a叠=<n>`、`详情玻璃=ok…`、`透明遮=`。

## §19.307 dev-1154 详情形变 substrate 精确玻璃色 #74D9A9E3 + 回收早拍 + 停用 B4′ 整树换色

日期：2026-12-26（用户确认 1143 `LaunchableFrameLayout #AAFFFFFF→#FF6E6B` 命中后询问能否换玻璃；在 A=`#AAD9A9E3` 与 B=`#74D9A9E3` 中选择“颜色 B”，并回复“开始”批准 dev-1154 第 1～4 项）

1) **口径**：详情展开/回收形变底层、详情 AGSL 失败兜底与 `clearDetailAncBg()` 快照兜底色统一固定为 **`#74D9A9E3`**（即 dev-1152 真机详情 AGSL tint 同值，约 45% alpha）；通知卡/音乐卡仍沿用 `#AAD9A9E3`，两条口径不合并。若系统原色 alpha 低于 0x74（回收淡出），写入 alpha 取 `min(0x74, 原alpha)`，不把淡出层重新提亮。
2) **精确写入而非整树换色**：新增 `applyDetailMorphOne()/applyDetailMorphTree()`，仅处理 `isDetailSubstrateView()` 命中的 `LaunchableFrame*`、`root_tile_dialog`、`tile_detail`、`dialog_layout` 背景，并经 `forEachMutableColorDrawable()` 解包 Inset/Layer 后只改浅白 `GradientDrawable/ColorDrawable`；原色登记到既有 `morphTintOrig`，由 `restoreMorphTint()` 在 B3 关闭恢复或新 ty2017 开窗时还原。`registerDetailSubstrateBackground()` 的背景替换事件改走该精确写入；旧 `recolorDrawableTree()/tintOneSubstrateDrawable()` 仍受 `morphWriteEnabled=false` 止血开关约束，未全局打开 `GradientDrawable.setColor` 入参钩子。
3) **早拍时序**：开窗既有 `scheduleSubstrateRecolor()` 拍点由 `0/16/50/120/250/450ms` 加密为 `0/16/32/50/80/120/160/250/260/450ms`；详情 DecorView `removeView` 关闭回收时新增 `scheduleCloseDetailMorph()` 拍 `0/32/80/160/260ms`，900ms B3 恢复前结束。新增 `cancelDetailMorphTasks()`，新开窗/关闭恢复时撤销未执行拍点。日志为 `dmorph <tag> <阶段+ms> <view> <Drawable> from->to n=`，阶段按 `lastDetailDecorAt`/`lastDetailCloseAt` 分为 `动画中`、`动画后`、`未知`；summary 在 `详情玻璃=` 后新增 `染底=<总命中>(动<动画中>/晚<动画后>)`。
4) **停用 B4′ 整树换色**：`whiteTreeProbe()` 保留只读 `白树/大视` 探针，但 `broadWhiteTreeSwapEnabled=false`，不再对 2017/gesture 根内任意大面积白 View 执行 `swapViewWhiteBg()`；`swapViewWhiteBg()` 与恢复函数保留给历史链路/编译完整性。2040 QS 主窗、`isQsSwapForbidden()` 与 `whiteSwapSuppressed` 边界不变，避免 dev-1143 关闭晚采样把重建后的 `ConnectivityQSTileViewImpl` 染成残留色。Decor/Window 字段 B4 枚举与恢复未在本版扩大改动。
5) **详情 AGSL/兜底**：`MediaGlassLayerView` 仍 attached 且进入 `onDraw` 时，`drawMedia()` 继续以 `glassAlpha=1f` 走 `buildPlan()`（dev-1152 起详情层不再被 `isShown/parentVisible` 静默拦截，dev-1153 的 `ignoreLowAlpha` 通知路径不受影响）；AGSL 未画出时 `drawDetailGlassFallback()` 改用 `#74D9A9E3`，不再用通知卡 `#AAD9A9E3`。本版不强制延迟移除详情 AGSL 层；窗口已 remove 或系统 leash/starting snapshot 接管时，View 写入仍可能无法进入硬件转场快照，`染底` 阶段计数用于区分“动画中可命中”与“动画后晚命中”，不宣称已修复系统 Surface 转场白层。
6) **未改范围**：未做 QS 磁贴回收/重建后立即重包 `MediaGlassDrawable`（待单独批准的第 3 项）；未抑制/替换系统转场动画、starting window、transition leash/Surface（历史 B/C 转场方案未批准）；不改 QS 触摸/长按/Ripple、长按阈值、滑块、通知卡 `#AAD9A9E3` 与浅色字口径、胶囊光学和设置项；未新增设置项；未 commit/tag/push。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1154"`，版本维持 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1154.apk`，sha256 `b2411f0bdef58dc258e7c2d6a5446ab89c2e07f40a4bfd60e6e9380b4afa99c7`，1776860 字节，主下载 `https://aka.doubaocdn.com/s/r6jDEtChDm`，备用下载 `https://aka.doubaocdn.com/s/ODefCRPJdL`，dex dev-1154 计数 11，v2/v3 签名通过。
8) **复测**：覆盖安装并重启 SystemUI；分别长按 Wi-Fi/蓝牙展开详情、再关闭回收，观察展开前半段与回收形变是否呈 `#74D9A9E3` 玻璃紫而非白/珊瑚，QS 连接组磁贴是否不再被染色；停留 1 秒后回 App 复制诊断，重点看 `染底=n(动x/晚y)`、`dmorph ... 动画中/动画后`、`详情玻璃=ok.../兜底n`、`vwhiteswap` 是否仍为 0。若 `动=0` 且白段仍在，即证明剩余白层在系统转场/Surface，需要另行批准转场专项。

## §19.308 dev-1155 两段间隙白卡换详情玻璃色 #74D9A9E3（仅展开前/回收两时段）

日期：2026-12-26（dev-1154 12:42 诊断 + 0.1x 录屏截帧分析后，用户确认“只要替换这两个时序的白卡成我们的玻璃色”，并批准 5 条拟改项）

1) **口径与范围**：只处理两段详情窗间隙的白色半透明形变卡：①展开前 `DOWN → ty2017 addView`（含 DOWN 后 900ms 上限）；②回收 `removeView → closeRestore(+900ms)`。颜色与 dev-1154 详情形变统一为 **`#74D9A9E3`**（`detailMorphColor`），写入 alpha 取 `min(0x74, 原 alpha)`，保留原 `GradientDrawable/ColorDrawable` 形状与圆角（就地 `setColor`，不替换对象），原色登记 `morphTintOrig`，由 `restoreMorphTint()` 在 closeRestore 或下一次 ty2017 开窗时统一还原。
2) **扫描范围与命中**：`scanGapWhite(stage)` 复用 `collectWhiteTreeRoots()`（2017/2024/2038/2040 窗根 + gesture 根 + 详情 DecorView），BFS ≤1400 节点/根、子节点≤36；候选要求宽高均 ≥300px、面积（含 scale）≥ 全屏 5%（约 129,600px²）、非 `isDetailSubstrateView()`（详情 substrate 仍由 dev-1154 `dmorph` 负责）；对内层浅白 `GD/CD`（`isMorphSubstrateColor`：alpha≥4、min(rgb)≥182、spread≤52）写入玻璃色。排除名单 `isGapWhiteExcluded()`：类名/资源名含 `QSTile/Connectivity/QsMedia/UnifiedQSTile/TileView/SeekBar/Slider/PageIndicator/LoadingView/MediaGlassLayerView/Flower/EdgeBack/Scroll/Recycler/Notification`、NBV 实例及其 4 层内祖先、背景为 `RippleDrawable`；根节点本身不做排除，避免 `NotificationShadeWindowView` 被误跳过。通知卡/媒体卡玻璃色 `#AAD9A9E3`（min(rgb)=169）天然不落入白卡判定。
3) **拍点与停止**：DOWN 时 `cancelGapWhiteTasks()` + `scheduleGapWhiteOpen()`，拍点 `60/110/160/210/260/310/350/390/420/460/520/600ms`，`lastDetailDecor != null`（addView）即停；removeView 识别为详情窗时 `scheduleGapWhiteClose()`，拍点 `32/80/130/190/250/320/400/480/560/660/760/860ms`，`closeRestoreRunnable` 内 `cancelGapWhiteTasks()`。日志：`gapwhite <展开/回收+ms> <viewTraceId> <w>x<h> #from->#to n=`（≤16 条），未命中记 `gapwhite miss <stage> 扫=<n>`（≤8 条）；summary 在 `染底=` 后新增 `隙白=<总>(扫<扫描次数>/中<命中次数>)(最近命中)`。DOWN 时重置 `gapWhiteLoggedCnt/gapWhiteMissLogged/gapWhiteInfo`。
4) **顺带修 dev-1154 两处口径 bug**：①`registerDetailSubstrateBackground()` 顶部加 `if (whiteSwapSuppressed) return`，closeRestore 置位后 `restoreDetailAncBg()` 换回原 `InsetDrawable` 时不再被 setBackground 钩子立刻重染（dev-1154 53.700 的 `morphcolor restore` 后 `dmorph bgset 动画后+1142ms n=9` 不再发生），下次 DOWN / 新 ty2017 开窗仍照旧解除抑制；②`detailMorphPhase()` 展开参考点由 `lastDetailDecorAt` 改为 `gestureDownAt`（>0 时），addView 前的首次命中不再落「未知」，阶段可正确记 `动画中`。
5) **未改**：未动 QS 磁贴/滑块/Ripple/触摸/长按阈值、系统转场/starting window/transition leash、窗口动画时长与布局、通知卡 `#AAD9A9E3` 与浅色字口径、详情 AGSL shader 与兜底色、胶囊光学、设置项；未恢复 dev-1142/1143 B4′ 整树换色；未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1155"`，版本维持 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1155.apk`，sha256 `7fedc373d2bd74baf06f06e9cd7edffe9026086b2aba82a8dfb6869769d07bbe`，1780956 字节，主下载 `https://aka.doubaocdn.com/s/hT9yvKQujn`，备用下载 `https://aka.doubaocdn.com/s/nOJZh1H0IV`，dex dev-1155 计数 11（另 dex 内 `gapwhite` 字面量 2 处），v2/v3 签名通过。
7) **复测**：覆盖安装并重启 SystemUI；长按 Wi-Fi/蓝牙，看展开前白卡是否变玻璃紫；等详情完全打开 1 秒后关闭，紧盯回收白卡是否也变玻璃紫，回 QS 后连接组磁贴应保持正常（不被染色）；回传诊断重点看 `隙白=<n>(扫…/中…)`、`gapwhite …` 或 `gapwhite miss …`、`染底=n(动x/晚y)`、`详情玻璃=ok…`。若 `隙白=0` 且 `扫>0`，说明这两段白卡不在 View.background 可命中的树里（大概率系统自定义 onDraw/位图或转场层），需按只读探针另定位。

## §19.309 dev-1156 两段间隙白卡系统侧只读探针（转场图层创建栈/几何轨迹 + SystemUI 窗口表）

日期：2026-12-26（dev-1155 13:12 诊断复盘后，用户确认「在系统窗口侧加只读探针定位白卡载体」并回复「开始」）

1) **dev-1155 诊断复盘**：13:12 诊断 `隙白=0(扫135/中0)`；展开段拍点 `gapwhite miss 展开+160/+210/+260/+310/+350/+390 扫=272`（全树 701 节点，约 60% 被 `isGapWhiteExcluded` 整枝跳过：connectivity 磁贴子树 + 通知栈）；唯一命中仍是 `dmorph 动画中+427ms LaunchableFrameLayout #AAFFFFFF→#74D9A9E3 n=2`（addView +436ms 前 9ms，即详情窗内部 substrate，两段白卡不是它）；本次关闭走「收起整栏」（`removeDetailLayer → scheduleCloseRestore(900ms)`，19.675 `wbg restore`），日志无 `removeView ty=2017`，`回收+` 扫描 0 条。dev-1143 红卡同层证据：08:12:54.484 `vwhiteswap bg LaunchableFrameLayout 980x1408 from=#AAFFFFFF to=#FF6E6B`（形变rm2017+900）、08:15:36.935 `vwhiteswap restore n=1 ok=1`（恢复的即该层）；`ConnectivityQSTileViewImpl 430x429 #FFFFFFFF→#FF6E6B` 为 B4′ 误换（dev-1144 已禁）；`earlyCoralBeforeAdd` 1143 零命中。
2) **SurfaceLayerProbe（只读）**：
   - `recordTransitionName()`（名称命中 snapshotstartingwindow/startingwindow/task-snapshot/transition-leash 等）事件串追加创建栈（`shortStack()`，跳过本模块/Thread/Handler/SurfaceControl 自身帧，最多 3 帧），记 `gaplyr` 用。
   - build 命中转场名的 SurfaceControl 登记 `watchedTrans`；Transaction 的 `setPosition/setScale/setAlpha/setCornerRadius` 对 `watchedTrans` 记几何轨迹（每键去重、≤36 条），`drainTransGeo()` 取走；`clearTransitionEvents()` 一并清空轨迹。
3) **ShadeGlassSkin（SystemUI 只读探针 + 回收入口补齐）**：
   - `gapWindowProbe(stage)`：间隙拍点枚举 `systemUiWindowInfos()`（≤14 扇），签名变化才记一行 `gapwin <stage> <ty>:<类名>#id <w>x<h> v=<0/1> bg=<DecorView背景> fb=<Window.mBackgroundFallbackDrawable> ; …`（≤10 条）。
   - `gapLayerProbe(stage)`：间隙拍点取走转场图层事件与几何轨迹，记 `gaplyr <stage> …`（≤10 条）、`gaptgeo <stage> …`（≤12 条）。
   - `scheduleCloseRestore()` 内补挂 `scheduleGapWhiteClose()`：收起整栏/面板收起路径（不经 removeView）也进入回收间隙扫描与探针；DOWN 重置 `gapProbeLoggedCnt/gapLyrLoggedCnt/gapPosLoggedCnt/lastGapWinSig`。
4) **未改**：未改任何换色/视觉/触摸/转场/动画行为；`scanGapWhite` 的排除名单与替换逻辑、详情 AGSL、通知卡口径、QS 磁贴/滑块/Ripple、设置项均未动；未放宽 `isGapWhiteExcluded`（等探针先定载体）；未 commit/tag/push。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1156"`，版本维持 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1156.apk`，sha256 `3764737e12252171ad4b567e0b646dcf2c7e4d2aecf1a35d2084ea665b1358d8`，1780956 字节，主下载 `https://aka.doubaocdn.com/s/FIUAiMUCT4`，备用下载 `https://aka.doubaocdn.com/s/IA8TbgEkg6`，dex dev-1156 计数 11（`gapwin`/`gaptgeo` 字面量各 1），v2/v3 签名通过。
6) **复测**：覆盖安装并重启 SystemUI；长按 Wi-Fi/蓝牙等详情打开约 1 秒后关闭，回传诊断重点看 `gaplyr/gaptgeo`（哪段代码在间隙里建了 SnapshotStartingWindow/transition-leash 层、随拍点的 pos/scale/alpha 是否对应白卡从磁贴放大）、`gapwin`（间隙内是否有新窗口/兜底底图颜色）、`隙白=`（回收段是否开始出现 `回收+` 扫描）。

## §19.310 dev-1157 两段间隙白卡载体只读追查（排除子树全树白底 / 磁贴子树结构 / 像素采样 / gapwin 压缩）

日期：2026-12-26（dev-1156 13:27:53 诊断后，用户批准 4 条后执行）

1) **dev-1156 诊断结论**：`隙白=0(扫112/中0)`；展开段 `gapwhite miss 展开+160..+390 扫=271`、回收段 `回收+32 扫=271`（本次关闭发生 removeView，回收扫描链路确认跑通，零命中）；`gaplyr/gaptgeo` 全程 0 条、整份诊断无 `surf` 行 → 无 SystemUI 侧 starting/snapshot/leash 转场图层；`gapwin` 仅 2 条（49.856 展开+60、50.459 回收+32，均被 420 字截断）、addView 前无新窗；时间线：DOWN 44.65 → +427ms `pcolor #AAFFFFFF ← GradientDrawable.setColor:1221` → +577ms `dmorph #AAFFFFFF→#74D9A9E3` → +590ms `addw ty=2017 DecorView#333e096 0x0` → anim350（`xf` 显示 `LaunchableFrameLayout 980x1408 a=1.00 s=1.00 t=0,0`，窗口 Surface 级形变）；49.896 白树仍有 `ConnectivityQSTileViewImpl 430x429 bg=#FFFFFFFF`；50.167 `wbg restore n=1 fb=1` + `pcolor #AAFFFFFF`（restore）。
2) **只读探针（不改色、不放宽 `isGapWhiteExcluded` 换色规则）**：
   - `gapExcludedTreeProbe(stage)`：间隙拍点对 `collectWhiteTreeRoots()` 全部子树（含 connectivity/通知栈等被 1143 白树与 1155 间隙扫描跳过的节点）做不剪枝只读遍历；命中条件 `isShown && alpha>0.05 && w,h≥180 && 面积≥全屏1%` 且 bg/fg 浅白（`gapWhiteishColor`：alpha≥8、min(rgb)≥170、spread≤70；BitmapDrawable 取 1x1 平均色），输出 `gaptree <stage> hit=n/扫数 类#id:resName w×h@x,y s= a= bg=/fg=`（签名变化才记，≤10 条）。
   - `gapTileSubtreeDump(stage)`：对 `qsTileTargets` 中首个已附着的 Connectivity 磁贴做只读子树 dump（磁贴自身 + 3 层父链 + ≤10 子节点，含屏幕坐标/尺寸/scale/alpha/可见/bg 色），记 `gaptile <stage> …`（签名变化才记，≤6 条）。
   - `gapPixelProbe(stage)`：`SurfaceControl.screenshot(Rect,int,int,int)` 反射裁中心带（22%~78% x × 26%~68% y）缩 56×70，统计平均 RGB、浅白(min≥200)像素占比、中心像素，记 `gappx <stage> …`（变化才记，≤16 条）；取不到方法/失败降级只记 `gappx <stage> noapi|fail`。
   - `gapWindowProbe` 压缩格式（`n=总数` + ≤8 扇窗、每窗类名 ≤12 字、id ≤5 位、bg ≤20 字、fb ≤10 字），保证 420 字内不被截断（≤14 条）；`addView ty==2017` 当下补记 `gapwin addw` 与 `gaptree addw`。
   - 拍点挂载：展开 +60..+600 每拍 `gapExcludedTreeProbe`/`gapTileSubtreeDump`，+110/+260/+390 加 `gapPixelProbe`；回收 +32..+860 同构，+80/+250/+400 加 `gapPixelProbe`；DOWN 复位 `gapExTreeLoggedCnt/gapTileDumpLoggedCnt/gapPxLoggedCnt/lastGapExTreeSig/lastGapTileSig/lastGapPxTxt`。
3) **未改**：未改任何换色/视觉/触摸/转场/动画行为；`scanGapWhite`、`applyGapWhiteOne`、`isGapWhiteExcluded`、详情 AGSL、通知卡口径、QS 磁贴/滑块/Ripple、设置项均未动；未 commit/tag/push。
4) **构建交付**：`BuildTag.DIAG_BUILD="dev-1157"`，版本维持 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1157.apk`，sha256 `93f067ff26028953f64a762fe7a1f5325e0e2330b14ecd413dbff2fc42f08334`，1785052 字节，主下载 `https://aka.doubaocdn.com/s/9jZjJ9c2kV`，备用下载 `https://aka.doubaocdn.com/s/GOWMWUTmh9`，dex 含 `gaptree/gaptile/gappx/gapwin` 字面量各 1，v2/v3 签名通过。
5) **复测**：覆盖安装并重启 SystemUI；长按 Wi-Fi/蓝牙等详情打开约 1 秒后关闭，回传诊断重点看 `gaptree`（被排除子树里 0~590ms 有无浅白大块及屏幕坐标/scale）、`gaptile`（连接组磁贴子树长按期间结构变化）、`gappx`（0~590ms 屏幕中心带是否真的变白）、`gapwin`（不截断的完整窗口表 + `addw` 时刻是否含新详情窗）。

## §19.311 dev-1158 间隙白卡只读追查二：像素采样修复 + gaptree 覆盖 + WM Shell 转场 dump

日期：2026-12-26（dev-1157 13:38:25 诊断后，用户批准 4 条后执行）

1) **dev-1157 诊断结论**：`形变控=` 首次落到实处——`dur=420 AccelerateDecelerateInterpolator L=com.android.wm.shell.transition.DefaultSurfaceAnimator$1 … mAnim=AnimationSet mHasAlpha=false mFlags=192 mLastEnd=420 mClipRect=(0,0-1080,2400) mRoundedContentBounds=TransitionAnimationHelper$RoundedContentPerDisplay bounds=(0,0-1080,2400)`，`anim-stk` 栈 `…<-android.os.<截>.start<-com.android.wm.shell.transition.DefaultTransitionHandler.lambda$startAnimation$2:681` → 形变是 **WM Shell 转场动画**（Surface/leash 级），UI 线程 View 不动（`xf` 恒 `a=1.00 s=1.00 t=0,0`）。`gappx` 5 条全 `noapi`（Android 16 无 `SurfaceControl.screenshot(Rect,int,int,int)`）；`gaptree` 仅 `回收+32 hit=0/1400`（撞上限没扫完，展开段条目被 260 条事件环挤掉、summary 无计数）；`gaptile 回收+32 tile=ConnectivityQSTile 430x430@88,340 v0 bg=#FFFFFFFF`（重建磁贴不可见时的原始白 Ripple 层，17.605 才被包成 MediaGlassDrawable）；`gapwin 回收+32/+80 n=11` 完整不截断、全 `fb=-`、无新窗；`隙白=0(扫123/中0)`；`vset` 仅 QS 收起磁贴 `setScale 0.85`；`sct` 仅 WallpaperWindowToken/notification_panel_dim setAlpha；`surf=0/gaplyr=0/layerOK=0`。
2) **gappx 修复**：新增 `gapCaptureBitmap(crop,w,h)`——优先 `android.window.ScreenCapture.captureDisplay()`（无参静态 → `ScreenshotHardwareBuffer.asBitmap()` → 裁剪缩 56×70），备用反射 `SurfaceControl` 静态 `screenshot*/captureDisplay*`（按参数个数 2/3/4/5 猜参）；首次记 `gappx api=<来源或 none(sig=…)>`，失败记 `gappx <stage> fail api=…`；成功按中心带记 `gappx <stage> 56x70 avg=r,g,b lt=浅白% ctr=#色`（≤16 条）。`gapPxApiTxt` 记录 api。
3) **gaptree 覆盖与计数**：`gapExcludedTreeProbe` 改为先扫 `qsTileTargets` 里已附着的 Connectivity 磁贴子树、再扫 `collectWhiteTreeRoots()`；每根 ≤500、总 ≤2400，签名带 `r[根=visits,…]` 与 `!` 满标；`gaptree big <stage>` 输出屏幕面积前 6 可见 View（类名/尺寸/屏幕坐标/scale/alpha/bg 色或类名，含 `bg=null` 自绘，签名变化 ≤8 条）；summary 新增 `隙探=展a/回b/中c/满d`。
4) **WM Shell 转场只读 dump**：`hookShellTransitionTrace(cl)` hook `com.android.wm.shell.transition.DefaultTransitionHandler.startAnimation`（before，入参 `TransitionInfo`）：记 `transit type=… ch=N [i m=mode leak名 终点Rect snap?] …`（≤6 条）；找不到类/方法在安装期记一次 `transit nohook`；hook 成功写入 `挂=…+转场$n`。
5) **未改**：换色/视觉/触摸/转场执行/详情 AGSL/通知卡/QS 磁贴/滑块/Ripple/设置项均未动；未放宽 `isGapWhiteExcluded`；未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1158"`，版本维持 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1158.apk`，sha256 `d2b6c317879f57fcc9acb6b6d7a89dcc0cd03f1445594b290c4b552ae0ff0081`，1789148 字节，主下载 `https://aka.doubaocdn.com/s/4GCoRbrtyu`，备用下载 `https://aka.doubaocdn.com/s/yTF2w5nvx5`，dex 含 `gappx api=`/`gaptree big`/`transit `/`隙探=`/`gapCaptureBitmap`/`hookShellTransitionTrace`/`DefaultTransitionHandler` 字面量各 1，v2/v3 通过。
7) **复测**：覆盖安装并重启 SystemUI；长按 Wi-Fi/蓝牙等详情打开约 1 秒关闭回 QS，回传诊断重点看 `隙探=`（展开/回收扫了多少、命中/满标次数）、`gappx api=`/`gappx 展开+… lt=%`（0~590ms 屏幕上是否真白）、`gaptree … hit=… r[…]`、`gaptree big`、`transit …`（转场 type/changes/leash/是否 snap）；若 `挂=` 无 `+转场` 且出现 `transit nohook`，说明 Shell 类不在当前进程 ClassLoader，下版改挂 SystemUI 侧的 Shell 类加载入口。

## §19.312 dev-1159 间隙白卡只读追查三：screencap 像素采样 + 白树预算/摘要 + 形变层/磁贴逐拍探针

日期：2026-12-26（dev-1158 14:54:42 诊断后，用户「开始」批准）

1) **dev-1158 诊断结论**：`gappx` 9 条全 `fail api=none(noCaptureDisplay)`（Android 16 无无参 ScreenCapture.captureDisplay()、SurfaceControl 无静态 screenshot/captureDisplay）；`隙探=展156/回24/中0/满180`、`gaptree 展开+60 hit=0/549! r[…Notificat=500…]`——2040 单根吃满 500 上限（全树 1034 节点），180 次全满标，hit=0 无意义；`gaptree big` 额度跨手势累计第一手势用完；`挂=…转场1` 但 transit 0 条（`DefaultTransitionHandler.startAnimation` 未触发）；第一手势 animdump `dur=400 QuickSettingsControllerImpl$3`，sct 仅 SystemUI 自身 surface → QS→详情形变是 SystemUI 进程内 ValueAnimator；时间线 `+426ms pcolor=#AAFFFFFF(GradientDrawable.setColor:1221)` → `+637ms dmorph bgset LaunchableFrameLayout#4d49808 #AAFFFFFF→#74D9A9E3` → `+650ms addw ty=2017 DecorView#1f2cb4`（详情窗挂上前 13ms 底已换色）；`早=30中30`（root_tile_dialog 980x1408 详情层命中）；`wbg restore n=0 fb=0` 仍在；`gaptile` 见 `ConnectivityQSTile 430x430@88,340 v0 bg=#FFFFFFFF`（重建磁贴 isShown=false → 不进白树 hit）。
2) **像素采样换可用路径（只读）**：删除 gapCaptureBitmap(ScreenCapture/SurfaceControl 反射)；新 `gapPixelProbe` 在独立单线程 `bc-gappx`（busy 标志防重入）跑 `gapExecRaw`：先 `/system/bin/screencap` raw，失败回退 `su -c screencap`，2 秒看门狗，读 stdout（≤40MB）不落盘；`gapParseRawHeader` 反推 12/16 字节头（w,h,format）；按 40px 网格统计全屏 avg / 浅白(min≥200)占比 / 浅白格(<50%)外接框 bbox / 详情卡区(居中 980x1408 比例)均色 / 中心像素；输出 `gappx <stage> WxH via=direct(rc=0 size=…) at=+Nms t=Nms avg=r,g,b lt=n% card=r,g,b ctr=#… lcells=n bbox=x,y-x,y`（≤16 条/手势）；结果摘要写 `gapPxApiTxt` → summary `像素探=`（如 `ok 展开+110 via=su(…) t=220ms lcells=3 bbox=…` 或 `fail 展开+110 direct:small(0),su:ERR:…`）。拍点：展开 110/310/520ms，回收 80/250/400ms（原 110/260/390）。
3) **gaptree 预算与摘要**：每根上限 500→2000、总 2400→6000；扫描顺序 详情根(lastDetailDecor)→Connectivity 磁贴子树→其余窗口根（D=/T=/类名前缀 r[…]）；命中/根统计写 `gapTreeSummary` → summary `白树探=<stage> hit=…`（≤520 字，独立于 420 事件环）；异常写 `gapTreeErr` → `树异=`；`gapExTreeLoggedCnt`/`gapBigLoggedCnt`/`gapTileDumpLoggedCnt` 在 DOWN 复位（不再跨手势耗尽）；`gaptree` 每手势 ≤12 条、`gaptree big` 每手势 ≤8 条。
4) **形变层/磁贴逐拍只读**：新增 `gapMorphLayerProbe`（去壳根 shadeRoot 子树 ≤1600 节点，列 `isShown && alpha>0.05 && 面积≥1%` 且 `|scaleX/Y−1|>0.02` 或 `alpha<0.95` 的可见 View，≤8 条，输出 `形变层 <stage> n=… 类名:res WxH@x,y s= a= bg=`，并写 summary `形变层=`）；新增 `gapTilePoseProbe`（第一个 Connectivity 磁贴的 WxH@x,y / scale / alpha / translation / v0|v1 / att / bg 类名+色，写 `磁贴探 …` 事件与 summary `磁贴探=`）。两者接进展开/回收每个拍点。
5) **dmorph 补 owner 状态**：`dmorph …` 行尾加 `att1|att0 WxH root=<窗口根类名>`（确认 #AAFFFFFF 阶段 LaunchableFrameLayout 是否已挂树、在哪个窗）。
6) **事件环**：`traceKeyEvents` 260 → 400。
7) **未改**：换色/视觉/详情玻璃/QS 磁贴/触摸/长按/Ripple/转场执行/设置项；`isGapWhiteExcluded`、`scanGapWhite`、`applyGapWhiteOne` 未动。未 commit/tag/push。
8) **构建交付**：`BuildTag.DIAG_BUILD="dev-1159"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1159.apk`，sha256 `381944d8252f7ed734285127dcce6fc4392a848297919971169d50e5caab56c2`，1793244 字节，主 `https://aka.doubaocdn.com/s/LnfGtMVtVM`，备 `https://aka.doubaocdn.com/s/aCex2rceNJ`；dex 含 `白树探=`/`树异=`/`形变层=`/`磁贴探=`/`像素探=`/`lcells=`/`bc-gappx`/`/system/bin/screencap`/`dev-1159` 各 1，v2/v3 通过。
9) **复测**：覆盖安装+重启 SystemUI；长按 Wi-Fi/蓝牙等详情打开约 1 秒后关闭回 QS；回传诊断重点看 `像素探=`/`gappx 展开+… lcells= bbox=`（哪一刻屏幕真的白、白区位置是 430×430 磁贴位还是 980×1408 卡位）、`白树探=`（是否扫完无 `!` + 有没有 `bg=#…` 命中）、`形变层=`/`磁贴探=`、`dmorph … att1/att0`。

## §19.313 dev-1160 间隙白卡只读追查四：addView 后 350ms 形变窗补拍 + 进程内 PixelCopy + 命中常驻

日期：2026-12-26（dev-1159 15:08:01 诊断后，用户回「开始」批准）

1) **dev-1159 诊断结论**：`隙探=展48/回33/中45/满0`（81 次扫描跑完 0 截断，45 次有命中），但事件导出 30k 截断在 15:07:53.047，之前 展开+60..+300 的命中串丢了；`白树探=回收+860 hit=0/1567 r[T=29,FrameLayo=8,RegionInt=4,RegionInt=3,RegionInt=1,EdgeBackV=1,Notificat=1518,…]`；`形变层` 每拍 n=1518 全空（只扫了 2040 根，没扫详情窗根）；`磁贴探` 每拍 `ConnectivityQSTile 430x430@88,340 s=1.00/1.00 a=1.00 v0 att1 bg=RippleDrawable#FFFFFFFF`（磁贴没被放大）；`dmorph bgset … n=2 att0 0x0 root=LaunchableFrameLayout` → `addw ty=2017`，之后才是 `形变[anim350+270ms]` 至 `anim350+900ms`——**放大形变全在 addView 之后，而 展开 拍点在 addView 当下被 `cancelGapWhiteTasks()` 取消，从未拍过**；回收段 `+341ms wbg restore n=1 fb=1`、`pcolor=#AAFFFFFF(GradientDrawable.setColor:1195)`、`morphcolor restore n=1 ok=1 swaps=0`、`bg LaunchableFrameLayout 980x1408 [恢复]`——详情底被我们还原回 `#AAFFFFFF`；`像素探=fail 回收+400 direct:small(0),su:ERR:IOException`。
2) **addView 后 350ms 形变窗补拍（只读）**：新增 `scheduleGapWhiteOpenAfterAdd()`（`addw ty=2017` 后调用，复用 `gapWhiteToken`/`gapWhiteTasks`，回收/取消时一并停）：`展后+40/+90/+150/+220/+300/+380/+460` 各拍 `gapWindowProbe` / `gapExcludedTreeProbe`（D= 详情根优先）/ `gapTilePoseProbe` / `gapMorphLayerProbe`；`展后+40/+150/+300/+460` 加 `gapPixelCopyProbe`。
3) **形变层探针扩到详情窗根**：`gapMorphLayerProbe` 改为扫 `D=lastDetailDecor`（已附着）、`S=shadeRoot/qsShadeRootCached`、`G=gestureScanRoots` 三组根（去重，每根 ≤1200、总 ≤2400，输出 ≤8 条，行首带 `D:/S:/G:` 前缀，根自身缩放/半透也列 `ROOT`），只写 summary `形变层=`；`gapTilePoseProbe` 也只写 summary `磁贴探=`——两探针逐拍 `traceKey` 行撤掉（给 18k 事件预算腾位）。
4) **进程内 PixelCopy 像素采样**：新增 `gapPixelCopyProbe(stage)` + `GapPx2Batch`（≤500ms 超时兜底）+ `gapPx2Stat`：对 `D=lastDetailDecor` 的 Window 与 `S=shadeRoot` 的 Window（`findWindowOf` 取 Window）各 `PixelCopy.request(win, Rect(0,0,w,h), ARGB_8888 全尺寸位图, 回调, mainHandler)`，≤180×240 抽样统计 `avg=r,g,b / lt=浅白%(min≥200) / lc=浅白格数(18×24, ≥50% 格) / bbox / ctr`，事件 `px2 <stage> D … ; S …`（≤24 条），summary 写 `像素2=`；无窗记 `nowin(WxH)`，失败记 `fail:code=N` 或 `fail:<异常类>:<msg前30>`。挂载：展后 +40/+150/+300/+460、回收 +80/+250/+400（回收同时保留 `gapPixelProbe`）。
5) **screencap 失败原因外显**：`gapExecRaw` 异常串加 message（`ERR:<类>:<msg前36>`）；`gapScreenCaptureSample` 候选改 `direct(/system/bin/screencap) / su / /system/bin/su / /sbin/su`，失败串 take 150。
6) **白树命中常驻**：`gapExcludedTreeProbe` 命中非空时写 `gapTreeLastHit=("<stage> <sig>").take(420)` → summary `白树中=`，不被后续 0 命中或导出截断覆盖；`白树探=` 仍为最新一次。
7) **未改**：换色/视觉/还原时机/详情玻璃/QS 磁贴/触摸/长按/Ripple/转场执行/设置项均未动；`isGapWhiteExcluded`/`scanGapWhite`/`applyGapWhiteOne` 未动；未 commit/tag/push。
8) **构建交付**：`BuildTag.DIAG_BUILD="dev-1160"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1160.apk`，sha256 `8507ffde38ea2863eb8679d547fffebb65a400a0ec1a7e3ec1e749ff145e3933`，1797340 字节，主下载 `https://aka.doubaocdn.com/s/0jJOUop02k`；dex 含 `白树中=`/`像素2=`/`展后+`/`px2 `/`nowin(`/`/sbin/su`/`dev-1160`；v2/v3 通过。
9) **复测**：覆盖安装+重启 SystemUI；长按 Wi-Fi/蓝牙等详情打开并等完全展开约 1 秒，再点底部收起整栏；回传诊断重点看 `白树中=`（形变窗里扫到的浅白 View 是谁、坐标尺寸）、`展后+… gaptree hit=`、`形变层=`（D: 前缀有无比例如 980x1408 被缩放/半透的层）、`像素2=`/`px2 展后+… D/S avg= lt= lc= bbox=`（详情窗/遮罩窗自身内容在 +40..+460ms 是紫粉还是白）。

## §19.314 dev-1161 间隙白卡只读追查五：PixelCopy 选窗修复 + 每目标独立超时 + 白树命中留档 + 回收时序

日期：2026-12-26（dev-1160 15:19:38 诊断后，用户回「开始吧」批准）

1) **dev-1160 诊断结论**：`像素2=`/`px2` 四次全 `S fail:IllegalArgumentException:Only able to copy windows with…`（异常 message 被截 30 字，`findWindowOf` 退回“第一个候选 Window”疑似选到非硬件渲染器的窗）；`px2 展后+40 tmo`——D 窗回调 500ms 未回且全局 `gapPx2Busy` 把 +150/+300/+460 全跳过；`像素探=fail … su:IOException:Cannot run program "su": error=13`（SystemUI 域 EACCES，su 变体确认死路）；`白树中=展开+600 hit=1 … ConnectivityQSTileViewImpl 430x429@88,329 bg=#FFFFFFFF`（仅展开前段 QS 磁贴白底噪声）；`形变[anim350+270…900]` View 级 `DecorView 1080x2400 a=1.00 s=1.00`、`la 980x1408 a=1.00 s=1.00`；回收段 `wbg restore n=0 fb=0` 在 +1552ms，未提前还原；`回收+32` 窗口表已无详情 Decor（移除后系统退出动画只剩 leash）。
2) **PixelCopy 选窗修复**：`gapPx2ResolveWindow(root)`——先从 DecorView(root) 自身及父类字段找 `decorView===root` 的 Window，找不到才退回 `findWindowOf`；`gapPx2WinInfo` 首见即记 `px2win <stage> <tag> win=<类> dec= vri= hw= att=`（≤8 条）；异常 message 截断 30→120 字。
3) **去全局 busy，每目标独立 250ms 超时**：删 `GapPx2Batch`/`gapPx2Busy`；`gapPx2OneWindow(stage, tag, root, seq)` 单独 request + `tmo250` 兜底（超时**不 recycle**，避免渲染线程写已回收位图）；结果 `gapPx2Emit` 单窗一条事件（≤40 条），summary `像素2=` 同 stage 多窗以 ` ; ` 拼接。
4) **白树命中留档**：`gapTreeHitList` 只收 `展后*/回收*/addw/remw` 非零命中，最多 3 条；summary `白树中=` 取最近 2 条 ` ‖ ` 拼接（≤420 字）；展开前段 QS 磁贴白底不再覆盖。
5) **回收段补“移除前最后一帧”**：`removeView/removeViewImmediate` 新增 `hookMethodBefore`——详情 Decor 命中时 `gapCloseMark("rmv")` 并对 D/S 各抓一次 `回收前` PixelCopy；新增 `回收时序=`（`gapCloseUpAt` 以 UP 为基准，`rmv` / `wbg`(restoreWindowBgSaved 末尾) / `mint`(restoreMorphTint 末尾) 各打 +Nms，DOWN 清零）。
6) **降噪**：`gapPixelProbe` 每手势只探一次 direct（`gapPxDirectTriedSeq`）；`gapScreenCaptureSample` 删 su/bsu/ssu 三条候选。
7) **未改**：换色/视觉/还原时机/详情玻璃/QS 磁贴/触摸/长按/Ripple/转场执行/设置项均未动；未 commit/tag/push。
8) **构建交付**：`BuildTag.DIAG_BUILD="dev-1161"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1161.apk`，sha256 `594128abddd396c9d2fa9d04d70bb58ace3dc9e9860ab6960122f20f54960cbc`，1797340 字节，主下载 `https://aka.doubaocdn.com/s/cRRU7r93Ho`；dex 含 `px2win`/`回收前`/`回收时序=`/`tmo250`/`mint`/`dev-1161`；v2/v3 通过。
9) **复测**：覆盖安装+重启 SystemUI；长按 Wi-Fi/蓝牙等详情打开约 1 秒后点底部收起整栏；回传诊断重点看 `px2win`（选的哪个窗、dec/vri/hw/att）、`px2 展后+… D/S …`（第一张真像素：avg/lt/lc/bbox）、`px2 回收前 D …`、`回收时序=`、`白树中=`。

## §19.315 dev-1162 回退版：停用 PixelCopy 采样 + 撤 removeView before 钩子（dev-1161 卡死重启善后）

日期：2026-12-26（dev-1161 15:32:03 诊断后，用户反馈「卡了然后 systemui 重启会锁屏界面」并回「开始」批准）

1) **dev-1161 诊断结论**：这份诊断来自**重启后的新 SystemUI 进程**（`扫=4 触=8 根换=1`，宿主侧 `状态栏=深（47349ms前 … 钩=-）` → 旧进程状态栏通道约 15:31:16 断掉）；新进程 trace（15:31:51.237 DOWN `local=378,1937`）只做了 12 拍展开扫描（`隙探=展12/回0`），**`addw ty=2017` 0 条、无 `px2`/`px2win`/`回收时序=`** → dev-1161 新代码在该 trace 里从未跑到；旧进程崩溃前日志随进程消亡丢失。
2) **卡死嫌疑**：dev-1161 唯一新增的重量级路径——① 删 `gapPx2Busy` 后展后 +40/+150/+300/+460 与回收 80/250/400 共 7 拍 × D/S 两窗，最多 14 个全尺寸 ARGB 位图（1080×2400≈10.4MB、980×1408≈5.5MB）**在主线程** `Bitmap.createBitmap`、`PixelCopy.request`、回调主线程 `gapPx2Stat` 逐行 `getPixels`，250ms 超时不回收；dev-1160 因选窗错误全部立刻 `IllegalArgumentException`（从未真正抓图），1161 修好选窗后首次真正执行。② `removeView/removeViewImmediate` 的 `hookMethodBefore` 在窗口拆除瞬间对即将销毁的窗发 PixelCopy。③ 双钩子（before+after）。
3) **dev-1162 改动（只删探针，不动视觉/换色/还原时机）**：
   - `scheduleGapWhiteOpenAfterAdd` 删 `展后+40/+150/+300/+460` 的 `gapPixelCopyProbe` 调度；`scheduleGapWhiteClose` 删 `回收+80/+250/+400` 的 `gapPixelCopyProbe` 调度。
   - `gapPixelCopyProbe(stage)` 改为直接 `return` 空实现（不再创建位图、不再 `PixelCopy.request`、不再主线程统计）；`gapPx2OneWindow/gapPx2ResolveWindow/gapPx2WinInfo/gapPx2Emit/gapPx2Stat` 保留定义但零调用（dex 中已无 `回收前` 调用点）。
   - 撤掉 `removeView/removeViewImmediate` 的 `hookMethodBefore`，恢复只挂 after 单钩子；`gapCloseMark("rmv")` 挪到 after 钩子 `isDetailWin` 分支开头（只写字符串）。
   - 保留 dev-1161 零成本项：`白树中=`（`gapTreeHitList` ≤3 条 / summary 最近 2 条）、`回收时序=`（rmv/wbg/mint）、`gapPixelProbe` 每手势一次（后台 `gapPxExec` 单次 direct `screencap`，无位图分配）。
4) **未改**：换色/视觉/还原时机/详情玻璃/QS 磁贴/触摸/长按/Ripple/转场执行/设置项均未动；未 commit/tag/push。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1162"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1162.apk`，sha256 `f4fc89a082caf2bf8e6bdceacc9daf5fdd75c7fcf750c12bee296322261fd33d`，1797340 字节，主下载 `https://aka.doubaocdn.com/s/uV7v90YAiV`；dex 含 `dev-1162`/`白树中=`/`回收时序=`/`像素2=`，已无 `回收前`；v2/v3 通过。
6) **复测**：覆盖安装 dev-1162（必要时重启 SystemUI）→ 重复之前会卡死的操作（长按 Wi-Fi/蓝牙等详情打开 → 等约 1 秒 → 点底部收起整栏），复测多次；确认不再卡死/重启后回传诊断看 `白树中=`/`回收时序=`/`白树探=`。若仍卡死，则说明与 PixelCopy 无关，下一步改为整包退回 dev-1160 探针集并逐项二分。

## §19.316 dev-1163 后台单发 PixelCopy（展后+150 仅 D 窗）+ 回收时序按手势对齐 + ccr 打点

日期：2026-12-26（dev-1162 15:42:59 诊断后，用户确认「白卡还在」并回「开始」批准）

1) **dev-1162 诊断结论**：未复现卡死——同一份内存环形 trace 里同时含 15:42:49 蓝牙长按与 15:42:54 锁屏触摸（同一 SystemUI 进程，日志连续无空洞；`触=85 探针计=触8 隙探=展87/回24`）；15:42:51.227 `CANCEL` + 15:42:54.26 `hit=keyguard_message_area_container` 是中途锁屏再点亮（15:42:58.165 宿主 App pid 10784→19249 为解锁后重开宿主导出），非 SystemUI 重启。蓝牙长按时间线：`+439ms pcolor=#AAFFFFFF` → `+649ms dmorph bgset 动画中 LaunchableFrameLayout #AAFFFFFF→#74D9A9E3 n=1` → `+667ms addw ty=2017 DecorView` → 形变窗采样 +270…+900ms（详情 DecorView 1080×2400 a=1.00 s=1.00、la 980x1408 a=1.00 s=1.00、磁贴 bg=RippleDrawable）；摘要 `详情玻璃=ok1/gate0/gpu0/帧0/plan0/绘败0/兜底0`、`替底=LaunchableFrameLayout<-InsetDrawable GradientDrawable(-3)`、`染底=1(动1/晚0)`、`白树中=` 仍为 ConnectivityQSTileViewImpl `#FFFFFFFF` 噪声、`像素探=fail 展开+110 direct:small(0)`。
2) **回收时序 rmv 缺失原因更正**：dev-1162 只看到 `回收时序=wbg=+1414ms`——该次回收不是 `removeView` 触发，而是锁屏 UP 后 NotificationPanel 收起走 `scheduleCloseRestore → scheduleGapWhiteClose`（`回收+32` 15:42:54.991），`rmv` 打点自然不出现；不是 DOWN 清零导致。
3) **dev-1163 改动（只动探针，视觉/换色/还原时机/触摸/转场零改动）**：
   - **后台单发 PixelCopy**：仅在 `scheduleGapWhiteOpenAfterAdd` 的 `展后+150` 一拍调 `gapPixelCopyProbe("展后+150")`（其余拍点、回收段一律不调）。新 `gapPx2ShotBg(stage, root)` 跑在 `gapPxExec`（bc-gappx）后台线程：`gapPx2ResolveWindow` 选窗 → `Bitmap.createBitmap(ww,wh,ARGB_8888)` → `PixelCopy.request(win, rect, bmp, cb, gapPx2CbHandler)`（回调线程 `HandlerThread("bc-gappx2")` 仅计数 + CountDownLatch.countDown）→ 本线程 `latch.await(600ms)` → 本线程 `gapPx2Stat` → `gapPx2Emit` → `recycle`；超时只报 `D <w> x <h> tmo600` 且**不 recycle**（交给 GC）；`gapPx2Busy`（AtomicBoolean）全局互斥同一时刻最多 1 张；`gapPx2ShotSeq` 每手势最多 1 张。只抓 D 详情窗（不抓 S 遮罩窗）。删旧 `gapPx2OneWindow`（主线程分配版）。
   - **回收时序按手势对齐**：新增 `gapCloseUpSeq`（UP 时记 `traceGestureSeq`），`gapCloseMark` 只在 `gapCloseUpSeq == traceGestureSeq` 时打点；DOWN 不再清 `gapCloseUpAt`，只清 `gapCloseTimelineTxt`。
   - **补 `ccr` 打点**：`scheduleCloseRestore` 入口打 `gapCloseMark("ccr")`（面板收起/收起整栏路径）。
   - 沿用：`白树中=`（`gapTreeHitList`）、`回收时序=`（rmv/ccr/wbg/mint）、`gapPixelProbe` 每手势一次（后台 direct screencap）。
4) **未改**：换色/视觉/还原时机/详情玻璃/QS 磁贴/触摸/长按/Ripple/转场执行/设置项均未动；未 commit/tag/push。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1163"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1163.apk`，sha256 `79bf1c7c6ee0c0dfbaf3cb5ecc18f25603995d766a7dcb52170d9a28e3abc3c7`，1797340 字节，主下载 `https://aka.doubaocdn.com/s/XQ8SvjqTfF`；dex 含 `dev-1163`/`bc-gappx2`/`tmo600`/`px2win`/`白树中=`/`回收时序=`，无 `回收前`；v2/v3 通过。
6) **复测**：覆盖安装 dev-1163 → 重启 SystemUI → 长按 Wi-Fi/蓝牙（等详情打开约 1 秒）→ 点底部收起整栏，做 2～3 次；回传诊断重点看：`px2 展后+150 D 980 x 1408 avg=… lt=…% lc=… bbox=… ctr=#…`（或 `tmo600`/`fail:code=`）、`px2win`、`回收时序=`（应同时有 `ccr`/`wbg`/`mint`，经 removeView 时有 `rmv`）、以及是否再次卡死。

## §19.317 dev-1164 修 gapPx2Stat 格式串（UnknownFormatConversionException 'l'）

日期：2026-12-26（dev-1163 15:50:11 诊断后）

1) **dev-1163 诊断结论**：未再卡死（同进程 trace 15:50:01.7→15:50:10.6 连续；`触=139 探针计=触13 隙探=展139/回20`）；回收时序已能完整串起：`回收时序=wbg=+253ms mint=+253ms ccr=+334ms wbg=+1235ms`（`ccr` 补齐、按手势对齐生效）；蓝牙长按时间线 `+430ms pcolor=#AAFFFFFF → +622ms dmorph bgset 动画中 #AAFFFFFF→#74D9A9E3 → +636ms addw ty=2017 → 形变窗 +270…+900ms（详 a=1.00 s=1.00 / la a=1.00 s=1.00） → UP +1571ms → 收回 wbg restore n=1 fb=1 → morphcolor restore n=1 ok=1`；`白树中=` 仍为 ConnectivityQSTileViewImpl `#FFFFFFFF` 噪声。
   **PixelCopy 已真正跑通**：`像素2=展后+150 D err:UnknownFormatConversionException:Conversion = 'l'`——`PixelCopy.request` 成功（code==SUCCESS）后进 `gapPx2Stat` 时被 dev-1160 遗留格式串 `"lt=${…}% lc=$lc bbox=$bbox ctr=#%08X".format(center)` 里的裸 `% l` 打断（`%` 被当转换符 → 'l' 非法）；说明后台单发链路（选窗/位图/请求/回调/统计入口）全部正常、无卡死。
2) **dev-1164 改动（只修一行输出格式，别的一字未动）**：`gapPx2Stat` 返回改为分段 format——`val avgTxt = "%.0f,%.0f,%.0f".format(…)`、`val ctrTxt = "#%08X".format(center)`、`return "avg=$avgTxt lt=${light*100/cnt}% lc=$lc bbox=$bbox ctr=$ctrTxt"`（不再把含 `%` 的整句丢给 `String.format`）。
3) **未改**：视觉/换色/还原时机/除格式串外的所有探针都未动；未 commit/tag/push。
4) **构建交付**：`BuildTag.DIAG_BUILD="dev-1164"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1164.apk`，sha256 `4ae9e146b589ab85ce7412e875fac682cf8d04c3d439d5a97f3354c60d04c971`，1797340 字节，主下载 `https://aka.doubaocdn.com/s/lvMFHsCPYv`；dex 含 `dev-1164`/`bc-gappx2`/`tmo600`/`avg=`；v2/v3 通过。
5) **复测**：覆盖安装 dev-1164 → 重启 SystemUI → 长按 Wi-Fi/蓝牙（等详情打开约 1 秒）→ 收起，做 2～3 次；回传诊断看 `像素2=展后+150 D 980 x 1408 avg=R,G,B lt=…% lc=… bbox=x0,y0-x1,y1 ctr=#AARRGGBB`（或 `tmo600`/`fail:code=`）。

## §19.318 dev-1165 像素采样加密到 3 拍（展后+60/+150/+260）+ 画窗/白源/配色 进 summary

日期：2026-12-26（dev-1164 16:51:28 诊断后，用户回「开始」批准）

1) **dev-1164 诊断结论**：PixelCopy 三次采样首次拿到真实数据（summary `像素2=展后+150 D 1080 x 2400 avg=16,16,17 lt=5% lc=31 bbox=60,300-540,800 ctr=#FF000000 ; D 1080 x 2400 avg=72,57,74 lt=0% lc=0 bbox=- ctr=#FFC591BE ; D 1080 x 2400 avg=67,53,70 lt=0% lc=0 bbox=- ct…`，第三条被 190 字截断）。
   - ① 几乎全黑（`avg=16,16,17`、`ctr=#FF000000`），仅一块浅白 bbox `60,300-540,800`（浅白面积≈7.2%，与蓝牙磁贴 430×429@88,329 的面积 7.1% 一致）→ 「白卡」即一块**磁贴大小、磁贴位置**的白块，不是整窗 #AAFFFFFF 铺满、也不是 dialog 980×1408 形状。
   - ②③ 已为紫粉玻璃（`ctr=#FFC591BE`，≈#D9A9E3 系），`lt=0%` 无白。
   - 该白块位置/尺寸/颜色与 `白树中= ConnectivityQSTileViewImpl 430x429@88,329 bg=#FFFFFFFF` 完全一致 → 此前一直被当噪声丢掉的命中很可能就是载体本身（磁贴长按 RippleDrawable 白底被系统放大/快照，或替底 dmorph 漏抓）。
   - 未卡死；`px2`/`px2win` 行仍从未出现在 trace（原因未查明，summary 有值）→ 选窗信息看不到。
2) **dev-1165 改动（仍只读探针，视觉/换色/还原时机/触摸/转场零改动）**：
   - **采样加密**：`scheduleGapWhiteOpenAfterAdd` 在 `展后+60/+150/+260` 三拍调 `gapPixelCopyProbe("展后+$d")`；`gapPixelCopyProbe` 放宽为每手势最多 3 张（新 `gapPx2ShotCnt`，换手势清零），仅接受 `展后+60/+150/+260` 三个 stage；仍只用 `bc-gappx` 后台单发 + `gapPx2Busy` 全局互斥 + 600ms 超时只报 `tmo600` 不 recycle。
   - **`像素2=` 不截断/不覆盖**：`gapPx2Emit` 改为按手势（`traceGestureSeq`）累积 `gapPx2Entries`（≤4 条），每条带 stage 前缀，拼串上限 190→300 字；summary `像素2=${...take(320)}`（原 200）。
   - **`像素窗=`**：`gapPx2ShotBg` 每次把 `gapPx2WinInfo`（win/dec/vri/hw/att）写入 `gapPx2WinTxt`（带 stage），summary 新增 ` 像素窗=`（≤140 字）。
   - **`白源=`**：新 `gapPx2WhiteFinder(stage, root)`——某拍 `gapPx2Stat` 含浅白（`lc>0`）时立刻 `mainHandler.post` 在详情 DecorView 树只读扫描：可见、宽高≥120 且 bg/fg 为白系（`gapWhiteishColor`）的 View（类名:resName 尺寸@屏幕坐标 a bg fg，≤4 条，扫 ≤1200 节点）；结果写 `gapPx2WhiteTxt`，summary 新增 ` 白源=`（≤300 字）；扫不到记 `hit=0/<n> 无`（即白块不在详情窗 View 树内 → 来自系统快照/磁贴 Ripple）。
   - **`配色=`**：`applyDetailMorphOne` 每次换色写 `gapDmorphTxt`（tag/phase/类名/原色→新色/n），summary 新增 ` 配色=`（≤160 字），不用翻 trace 也能对照白/紫与 dmorph 命中。
   - trace `px2` 落环上限 40→60 条（仍可能看不到，以 summary 为准）。
3) **未改**：视觉/换色/还原时机/详情玻璃/QS 磁贴/触摸/长按/Ripple/转场执行/设置项均未动；未 commit/tag/push。
4) **构建交付**：`BuildTag.DIAG_BUILD="dev-1165"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1165.apk`，sha256 `31486f2b0dedc9c329a3125992b6dfbddcfeb7cc48f798b4ecba3ec79a1d54a1`，1797340 字节，主下载 `https://aka.doubaocdn.com/s/92Dq5kddoI`；dex 含 `dev-1165`/`展后+60`/`展后+260`/`像素窗=`/`白源=`/`配色=`；v2/v3 通过。
5) **复测**：覆盖安装 dev-1165 → 重启 SystemUI → 长按蓝牙/无线（等详情打开约 1 秒）→ 点底部收起整栏，做 2～3 次；回传诊断看 `像素2=`（应含 展后+60/+150/+260 三段）、`像素窗=`、`白源=`、`配色=`。

## §19.319 dev-1166 补齐 +60/+260 像素拍点（dev-1165 延迟表漏了 60/260）+ 白块颜色（lrgb/bc）+ 同拍白源 + skip 标记

日期：2026-12-26（dev-1165 17:02:51 诊断后）

1) **dev-1165 诊断结论**：
   - 白块**稳定复现**且数值与 dev-1164 第①次采样完全一致：`像素2=展后+150 D 1080 x 2400 avg=16,16,17 lt=5% lc=31 bbox=60,300-540,800 ctr=#FF000000`。
   - `像素窗=展后+150 win=PhoneWindow dec=1 vri=1 hw=1 att=1` → 抓的确实是 **D 详情窗**（decorView===root、已附着）。
   - `白源=展后+150 hit=0/79 无` → 详情窗 View 树（79 节点）里**没有**白底/白前景的大 View → 白块不是 View 的 background/foreground（是 Surface 级图层/系统"起点快照"或自绘）。
   - `配色=bgset 动画中+419ms GradientDrawable #AAFFFFFF->#74D9A9E3 n=2`；`回收时序=rmv=+827ms ccr=+827ms wbg=+1735ms mint=+1736ms ccr=+2512ms wbg=+3413ms` 正常；未卡死。
   - **只出了 1 拍（展后+150）的原因**：`scheduleGapWhiteOpenAfterAdd` 的延迟表还是 `40,90,150,220,300,380,460`，没有 60/260 → `if (d == 60L||150L||260L)` 只命中 150。
2) **dev-1166 改动（仍只读探针，视觉/换色/还原时机/触摸/转场零改动）**：
   - **延迟表补 60/260**：`longArrayOf(40,60,90,150,220,260,300,380,460)`；60/260 两拍**只跑** `gapPixelCopyProbe("展后+$d")` + 同拍白源扫描，不重复跑 window/excluded/tilepos/morph 重探针；150 拍照旧跑全套并在末尾额外跑 `gapPx2WhiteFinder("展后+150 同", lastDetailDecor)`（同拍主线程扫描）。
   - **`白源=` 按手势累积**：新增 `gapPx2WhiteEntries`（≤3 条，换手势清空），"同拍"与"拍后回调"两次扫描共存，`‖` 拼接 ≤360 字；summary `白源=${...take(360)}`。
   - **白块颜色**：`gapPx2Stat` 追加 `lrgb=r,g,b`（浅白像素平均色）与 `bc=#AARRGGBB`（bbox 中心实际像素），用于区分 #FFFFFFFF / #AAFFFFFF / #D9A9E3。
   - **skip 标记**：`gapPixelCopyProbe` 遇 `gapPx2Busy` 占用→ `gapPx2Emit(stage,"S","skip-busy")`；`lastDetailDecor` 空/未附着 → `skip-noroot`（都进 `像素2=` 串，可看出哪拍被挤掉）。
3) **未改**：视觉/换色/还原时机/详情玻璃/QS 磁贴/触摸/长按/Ripple/转场执行/设置项均未动；未 commit/tag/push。
4) **构建交付**：`BuildTag.DIAG_BUILD="dev-1166"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1166.apk`，sha256 `b508f01d8e655827ac88e03b7cf7be7b73cfa3d41fb3232f9110d204ed2551f7`，1797340 字节，主下载 `https://aka.doubaocdn.com/s/iSuPRebX8W`；dex 含 `dev-1166`/`skip-busy`/`lrgb=`/`白源=`；v2/v3 通过。
5) **复测**：覆盖安装 dev-1166 → 重启 SystemUI → 长按蓝牙/无线（等详情打开约 1 秒）→ 点底部收起，做 2～3 次；回传诊断看 `像素2=`（应有 展后+60/+150/+260 三段或 skip 标记）、`白源=`（同拍/拍后两扫）、`lrgb=`/`bc=`。

## §19.320 dev-1167 白块像素级包围盒（pb）+ 白块相交 View 转储（bgDesc/ImageView.drawable）找是谁在画白

日期：2026-12-26（dev-1166 17:08:15 诊断后）

1) **dev-1166 诊断结论（三拍都拿到了）**：
   - `像素2=展后+60 D 1080 x 2400 avg=16,16,17 lt=5% lc=31 bbox=60,300-540,800 ctr=#FF000000 lrgb=255,255,255 bc=#FFFFFFFF ; 展后+150 …（与 +60 完全相同）; 展后+260 D 1080 x 2400 avg=54,54,54 lt=21% lc=96 bbox=60,400-720,1300 ctr=#FFFF…(截断)`。
   - 即：addView 后 **+60 与 +150 时详情窗里就只有一块 430×430 的纯白块**（`lrgb=255,255,255`、`bc=#FFFFFFFF`，位置=磁贴 88,340–518,770，其余全黑 `avg=16,16,17`）；到 **+260 时已变大**（bbox 60,400-720,1300 ≈ 660×900，avg=54 灰）→ 正在从磁贴位置放大成形变卡。
   - `像素窗=展后+260 win=PhoneWindow dec=1 vri=1 hw=1 att=1`；`白源=展后+150 hit=0/79 无 ‖ 展后+260 同 hit=0/79 无 ‖ 展后+260 hit=0/79 无` → 详情窗 View 树 79 节点三次都没有白底/白前景大 View。
   - `配色=bgset 动画中+422ms GradientDrawable #AAFFFFFF->#74D9A9E3 n=3`；`回收时序=` 本轮为空；未卡死。
   - 结论：白块是**详情窗自己缓冲里的纯白 430×430（磁贴位置）**，不是 View 的 background/foreground（但 ImageView.drawable、bgDesc 为 null 的自绘 View、Drawable 类未知的都还没扫）。
2) **dev-1167 改动（仍只读探针，视觉/换色/还原时机/触摸/转场零改动）**：
   - `gapPx2Stat` 追加**像素级浅白包围盒** `pb=x0,y0-x1,y1`（遍历时记录浅白像素 min/max x/y，不再只靠 60×100 网格的 `bbox=`）。
   - `gapPx2WhiteFinder(stage, root, region)` 增第二种模式：带 `region`（=上一行的 pb）时，列**与白块相交**的可见 View（≥80，≤5 条）：`类名:resName w×h@屏幕x,y s alpha bg=bgDesc` + ImageView 另加 `dr=Drawable类名#色`；bg/fg/drawable 判定为白系的末尾加 `白`。`gapPx2ShotBg` 在 `lc>0` 时解析 pb 并 `mainHandler.post` 调该模式。
   - 撤掉 `展后+60/+150/+260` 的「同拍白源扫描」（dev-1166 三次都 hit=0/79，无信息量）；`白源=` 按手势最多 3 条（每条 ≤240 字）、拼接 ≤420 字。
   - 保留 3 拍（+60/+150/+260）、`像素窗=`/`配色=`/`lrgb=`/`bc=`/`skip-busy`。
3) **未改**：视觉/换色/还原时机/详情玻璃/QS 磁贴/触摸/长按/Ripple/转场执行/设置项均未动；未 commit/tag/push。
4) **构建交付**：`BuildTag.DIAG_BUILD="dev-1167"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1167.apk`，sha256 `f2887f5ce6e614e130e82e43aaea29fcbe5cf39f22fff45e418d4a2667adec2e`，1797340 字节，主下载 `https://aka.doubaocdn.com/s/kMtqIoeORC`；dex 含 `dev-1167`/`pb=`；v2/v3 通过。
5) **复测**：覆盖安装 dev-1167 → 重启 SystemUI → 长按蓝牙/无线（等详情打开约 1 秒）→ 点底部收起，做 2～3 次；回传诊断看 `像素2=`（新增 `pb=` 精确包围盒）、`白源=`（应与白块相交的 View 清单：类名/bgDesc/dr/白）。

## §19.321 dev-1168 ViewOverlay（GhostView/共享元素快照）只读探针——白块不在 View 树，查 DecorView overlay

日期：2026-12-26（dev-1167 17:14:09 诊断后）

1) **dev-1167 诊断结论**：
   - `像素2=展后+60 … pb=90,330-516,750 (lrgb=255,255,255 bc=#FFFFFFFF) ; 展后+150 … pb=90,330-516,750（同 +60）; 展后+260 D 1080 x 2400 avg=56,44,58 lt=0% …` → 白块精确为 **426×420 @ (90,330)**（磁贴 430×430@88,340），纯白，+260 已变紫玻璃（avg=56,44,58、lt=0%）。
   - `白源=展后+60 hit=2/79 DecorView 1080x2400@0,0 s=1.00 a=1.00 bg=ColorDrawable=#0 ; FrameLayout 1080x2400@0,0 s=1.00 a=1.00 bg=null ‖ 展后+150 同` → 与白块相交的可见 View **只有 DecorView 和整屏 FrameLayout 两个**，都不是白底；其余 77 节点在 +60/+150 时还没尺寸（未布局）。→ **白块不是 D 窗 View 树里的任何 View 画出来的**。
   - `配色=bgset 动画中+543ms #AAFFFFFF->#74D9A9E3 n=1`；`像素窗=展后+260 win=PhoneWindow dec=1 vri=1 hw=1 att=1`；未卡死。
   - 推断：白块最可能是**共享元素转场的 GhostView 快照**——Android `android.view.GhostView` 是 add 到宿主（DecorView）的 **ViewOverlay** 里（不在 View 树，`getOverlay()` → `ViewOverlay.mOverlayViewGroup` → children），内容 = 源 View（QS 磁贴，按下去是 `#FFFFFFFF` Ripple 白底）的快照，从磁贴位置开始放大——与全部观测吻合。
2) **dev-1168 改动（仍只读探针，视觉/换色/还原时机/触摸/转场零改动）**：
   - 新增 `gapOverlayProbe(stage, root)`：遍历 D 树每个 View（≤300）取其 `getOverlay()`，反射 `mOverlayViewGroup` 取 children（非空的才记），输出 `类名.ov[overlay内类名全名] 宽x高@屏幕x,y a s v bg=bgDesc`；只写 summary 新增字段 ` 白层=`（每手势 ≤3 条、每条 ≤240、拼接 ≤420）。
   - 调用点：`scheduleGapWhiteOpenAfterAdd` 的展后 +60/+150/+260 三拍各同步探一次；`gapPx2ShotBg` 拿到 `lc>0` 的采样后在主线程补探一次（stage 后缀「后」）。
   - 其余沿用 dev-1167：`pb=` 精确包围盒、`白源=` 相交转储、`像素窗=`/`配色=`/`lrgb=`/`bc=`/`skip-busy`、三拍。
3) **未改**：视觉/换色/还原时机/详情玻璃/QS 磁贴/触摸/长按/Ripple/转场执行/设置项均未动；未 commit/tag/push。
4) **构建交付**：`BuildTag.DIAG_BUILD="dev-1168"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1168.apk`，sha256 `7fe92378b2e9ef41fe8f03021cfd2cba69a13da7b7bbafdd740b5da5150d0694`，1801436 字节，主下载 `https://aka.doubaocdn.com/s/V0UPsUwtsX`；dex 含 `dev-1168`/`mOverlayViewGroup`/`白层=`；v2/v3 通过。
5) **复测**：覆盖安装 dev-1168 → 重启 SystemUI → 长按蓝牙/无线（等详情打开约 1 秒）→ 点底部收起，做 2～3 次；回传诊断看 `白层=`（是否出现 `GhostView` 之类 overlay 条目 + 尺寸/位置/alpha）。

## §19.322 dev-1169 ghost 快照改色——给 ViewOverlay 里的 GhostedViewTransition ghost 换玻璃紫 #74D9A9E3（首个视觉改动）

日期：2026-12-26（dev-1168 17:24:46 诊断后，经用户「开始」批准）

1) **dev-1168 诊断结论（白卡载体已找到）**：
   - `白层=展后+150 n=79 ov=4 DecorView.ov[android.widget.FrameLayout] 430x429@88,329 a=1.00 s=1.00 v=0 bg=GhostedViewTransitionA ; DecorView.ov[android.widget.FrameLayout] 0x0@0,0 … ‖ 展后+150 后 n=79 ov=4 DecorView.ov[android.widget.FrameLayout] 477x513@85,344 …`。
   - `形变控/animdump`：`controller=AnimatedDialog$startAnimation$controller$1 … $controller.$endController=GhostedViewTransitionAnimatorController … _ghostedView=V:ConnectivityQSTileViewImpl 430x429 a=1.00 s=1.00/1.00 vis=4 bg=RippleDrawable…`。
   - 结论：白卡 = Flyme `AnimatedDialog` 的 `GhostedViewTransitionAnimator` 把 **QS 磁贴（ConnectivityQSTileViewImpl，按下为 RippleDrawable #FFFFFFFF）的快照 ghost**（`FrameLayout`，bg=GhostedViewTransition* Drawable）add 到**详情 DecorView 的 ViewOverlay**，从磁贴位置 88,329（430×429）放大到卡片；它不在 View 树，所以此前 View/背景/换底/白树探针全找不到。
2) **dev-1169 改动（视觉：ghost 上色）**：
   - 新增 `isGhostBgDrawable(d)`（类名含 `GhostedViewTransition`）、`ghostTintOne(d)`（递归 LayerDrawable/DrawableWrapper 内层+自身，`colorFilter==null` 才设 `PorterDuffColorFilter(#74D9A9E3, Mode.SRC_IN)`，每个 drawable 只设一次）、`ghostTintDrawable(d, where)`、`ghostTintUnit(view, where)`（取 view.background 判 ghost → 上色；首次见/改色写 `ghostTintTxt` 并 trace `ghost改 …`）。
   - **即时触发**：`hookOverlayTrace` 里 `ViewGroupOverlay.add(View)` 的钩子加 after 回调 → ghost 一进 overlay 立刻上色（首帧生效，不等拍点）；`ViewOverlay.add(Drawable)` 的钩子也加 after 回调 → ghost drawable 直接 add 的情况同样上色。
   - **兜底触发**：`gapOverlayProbe` 遍历 overlay children 时，对每个 child 调 `ghostTintUnit(ch, "ov:$stage")`，+60/+150/+260 拍及拍后补探都会补色。
   - 诊断：summary 新增字段 ` ghost=${ghostTintTxt.take(200)}`（格式 `见n/改n 色n <bg类全名> 宽x高@x,y <where>`）；`白层=` 的 bgDesc 截断从 22 → 56 字（取全类名）。
   - 范围：不动动画参数、不改 QS 磁贴 RippleDrawable、不改其它 overlay 内容；ghost 被系统移除即结束；回收方向若走同一 ghost 机制也会被同一入口上色。颜色 `#74D9A9E3`（与 dmorph/详情玻璃一致）；若该 Flyme drawable 不尊重 colorFilter，`像素2=` 的 `lrgb` 仍为 255 → 下一步改为给 ghost 叠颜色层。
3) **未改**：详情玻璃/QS 磁贴/触摸/长按/转场执行/设置项均未动；未 commit/tag/push。
4) **构建交付**：`BuildTag.DIAG_BUILD="dev-1169"`，版本 1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1169.apk`，sha256 `6a9fc5d232033fc66e69207592c15165bca9a88178ef8f4a8593f27c762f75e2`，1801436 字节，主下载 `https://aka.doubaocdn.com/s/oCf9dzv2zN`；dex 含 `dev-1169`/`GhostedViewTransition`/`ghost=`；v2/v3 通过。
5) **复测**：覆盖安装 dev-1169 → 重启 SystemUI → 长按蓝牙/无线（看展开前白卡是否变紫玻璃）→ 点底部收起（看回收是否也变色），做 2～3 次；回传诊断看 `ghost=`（见n/改n + bg 全类名）与 `像素2=` 的 `lrgb=`（是否从 255,255,255 变紫）及 `白层=`。

### §19.322.1 dev-1169 复测结果（17:54:44 诊断）——展开白卡消失

- `像素2=展后+60 avg=13,11,15 lt=0% lc=0 bbox=- ; 展后+150 同 ; 展后+260 avg=35,28,37 lt=0% lc=0` → 三拍均**无浅白像素**（dev-1167/1168 在 +60/+150 有 430×430 纯白块 pb=90,330-516,750）→ 白块已被滤色消掉，+260 为暗紫玻璃。
- `ghost=见46/改118 色1 com.android.systemui.animation.GhostedViewTransitionAnim 0x0@0,0 ov:展后+260` → 命中 ghost 46 个视图、改色 118 次；ghost bg 全类名 = `com.android.systemui.animation.GhostedViewTransitionAnimatorController$WrappedDrawable`（全类名含 GhostedViewTransition，按全名匹配才命中）。
- `白层=展后+60 n=79 ov=4 DecorView.ov[android.widget.FrameLayout] 430x430@88,340 … bg=GhostedViewTransitionAnimatorController$WrappedDrawable` 仍在（ghost 照常存在于 overlay），但像素不再白。
- `配色=bgset 动画中+420ms #AAFFFFFF->#74D9A9E3 n=14`；`回收时序=ccr=+493ms wbg=+1394ms`；`详情玻璃=ok23`；未卡死。
- 备注：改(118)>见(46) 说明同一批 ghost 的 WrappedDrawable 会被多次补设 colorFilter（内层/重绘后 colorFilter 为空时 ghostTintOne 会再设），无副作用；回收方向本次无像素证据（像素拍只覆盖展开三拍）。

### §19.322.2 dev-1169 用户真机验收

- 用户 2026-12-26 反馈：“展开和回收都好了”——展开前白卡、回收白卡均已消除，dev-1169 定为当前定稿基线（ghost 滤色 #74D9A9E3 SRC_IN 口径不动）。

## §19.323 正式版 1.06.08（vc608）· dev-1169 基线

日期：2026-12-26（dev-1169 真机验收「展开和回收都好了」后由用户确认定正式版）

1) **发布口径**：在 §19.193 正式版之后累计 dev-1036～dev-1169 的改动，以 dev-1169 为基线定稿。`BuildTag.DIAG_BUILD="1.06.08"`，versionName `1.06.08`、versionCode `608`（`module.prop` 同步 1.06.08/608）。
2) **本周期主要内容**：
   - 材质：Qyin 液态光感/清透度/指尖光晕（§19.194~§19.202）、厚玻璃/枕形造型与三档质感、设置页入口收敛；
   - 宿主：宿主独占入场、镜像归属修复（`HostBigMirror` owner 绑定、`BigCapsulePanelHost` 取实例、收窗清镜像武装态）、壁纸帧原尺寸不放大、锁屏/桌面壁纸区分；
   - 通知中心/QS：QS 磁贴与滑块玻璃、文案与字色判定、折叠/展开/横屏/锁屏兜底、透明档锁屏白闪兜底；
   - 详情大卡：详情玻璃与染底 `#74D9A9E3`、形变早拍换底、**展开/回收白卡修复**——白卡载体为 Flyme `AnimatedDialog` 的 `GhostedViewTransitionAnimator` ghost（`FrameLayout`，bg=`GhostedViewTransitionAnimatorController$WrappedDrawable`）add 到详情 DecorView 的 ViewOverlay；dev-1169 给该 bg 设 `PorterDuffColorFilter(#74D9A9E3, SRC_IN)`（`ViewGroupOverlay.add(View)`/`ViewOverlay.add(Drawable)` after 钩子即时上色 + overlay 探针补色），真机验收展开与回收均不再闪白（§19.322、§19.322.1、§19.322.2）。
3) **发布前检查**：`gradle :app:assembleRelease` EXIT=0；`apksigner verify` v2/v3 通过；dex 含 `1.06.08`/`GhostedViewTransition`/`ghost=`，不含 `dev-1169` 标记；`morphWriteEnabled=false`、`broadWhiteTreeSwapEnabled=false` 未动；关键颜色常量 `detailMorphColor=0x74D9A9E3`、`whiteSwapColor=0xAAD9A9E3` 未动；未新增设置项。
4) **构建与产物**：
   - git 提交 `release: 1.06.08 (vc608) 正式版（dev-1169 基线）`，标签 `v1.06.08-d1169`；
   - APK `气泡胶囊 1.06.08 正式版（dev-1169）.apk`，1801436 字节，sha256 `9704429185e06f5e3844a3175161a44be286c512fb36490f9d47e8ebe0840ab6`，主下载 `https://aka.doubaocdn.com/s/YmVoXQpIw9`；
   - 正式版源码包 `气泡胶囊 1.06.08 正式版源码包.zip`（`git archive v1.06.08-d1169`，前缀 `BubbleCapsule-Flyme-v1.06.08-d1169/`）。
5) **资料库清理**：旧 dev 测试 APK（dev-1128～dev-1169）、旧 dev 源码包（dev-1044/1045/1046/1110～1119）、旧源码快照（测241/dev893/dev894/dev930/dev-968/bundle）已删除；保留历史正式版、正式版源码包、回溯点与规则说明。
6) **发布（2026-12-26）**：`main` 已推送（含发布说明修订 commit）；标签 `v1.06.08-d1169` 已推送；GitHub Release「1.06.08 修订正式版（dev-1169）」已创建并标为 Latest（资产 `1.06.08.apk`，正文 = `docs/release-notes-1.06.08.md`），原 2026-12-23 的 1.06.08 Release 保留作回退。地址：`https://github.com/wangyuan15/BubbleCapsule-Flyme/releases/tag/v1.06.08-d1169`。

---

## §19.324 dev-1170 滑块 after 层改只叠边缘带（色差）/ QS 滚动性能优化 + 耗时诊断 / 通知中心接入 Qyin 液态光感

日期：2026-12-26（用户反馈三条：①「白色板用我自己颜色后，和边上的QS颜色有色差」（截图黄圈标亮度/蓝牙竖条顶部与连接组卡片）；②「按下图三中添加后QS添加磁铁面板，磁贴上下滑动刷新卡顿」；③「通知中心也接入Qyin液态光感」；用户回「先试试看效果」批准 §19.324 清单）

1) **滑块色差（`drawSliderGlass` 增加 `edgeOnly` 参数，`sliderDrawAfter` 改传 `edgeOnly=true`）**：透明档下 QS 磁贴只画 1 层整面 AGSL；滑块却是 before α=1.0 整面 + after α=0.30 整面 → 未填充白轨区等于叠了 1.3 层玻璃/双份染色，比相邻 QS 卡更亮更厚。dev-1170：after 只叠 AGSL 边缘带（`edgeOnly=true`，无中心模糊/染色，α=0.30），before 保持单层整面玻璃（与 QS 磁贴同口径）；磨砂档 after 同样只画边缘带（不再叠第二层模糊+染色）。只影响 4 条亮度/音量滑块。
2) **QS 性能（添加磁贴面板滑动卡顿）**：①`applyQsTrans` 磁贴循环先取 `background`，已是 `MediaGlassDrawable` 直接 `continue`，不再每帧对每块磁贴算 `getGlobalVisibleRect`；②`visibleFraction` 改用复用 `vfRect`（不再每帧 new `Rect`）；③`enforceQsState` 中触摸/滑动期间（最近 400ms 内有触摸）不再定时 `scheduleQsRescan`（原触摸窗内每 180ms 全树 `probeQs` BFS ≤9000 节点），抬手 400ms 后按 900ms（触摸窗 3s 内）/1500ms 节奏补扫；`qsNeedProbe`/`becameVisible`/`staleTiles` 的立即补扫保留不变。
3) **性能诊断**：`probeQsNow` 记次数/累计 ms/单次最大 ms；`applyQsTrans` 记帧数/累计 ms/单帧最多磁贴数；summary 追加 `QS耗=探<n>次/<ms>ms/最大<ms>ms 穿<帧>帧/<ms>ms/最多<块>块`。若探针耗时正常，则卡顿来自 AGSL 绘制侧，后续再评估滑动中暂停折射。
4) **通知中心接入 Qyin 液态光感**：`ShadeGlassSkin.draw()`（整面，`!edgeOnly`）、`drawFrostedFace()` 成功后、磨砂档通知卡 `afterOnDraw` 边缘带后，若 `GlassStyle.qyinOn` 则按 `plan` 的圆角矩形/路径调 `QyinGlassFx.drawCoat(alphaScale = qyinClarity/100 × 0.6)`（只叠主光+背光柔光带；不加柱面罩、不做 48px 封顶白带、不铺底色；α<0.8 的 after 层不叠）。每个宿主一个 `QyinGlassFx` 实例（`WeakHashMap`）缓存梯度；`drawGlint` 指尖光晕不接入。summary 追加 `光感=<绘制次数>`。
5) **未改范围**：不改 AGSL 公式/壁纸采样/字色/胶囊光学/设置项/通知卡玻璃色口径/系统转场；未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1170"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1170.apk`，sha256 `4976e7b5907006cb0bda8a8e104eaba8d80b8cd71840a8471d86a4ad7c11450a`，1801436 字节，下载 `https://aka.doubaocdn.com/s/ilz1iPFqLV`，v2/v3 通过，dex 含 `dev-1170`/`QS耗`/`光感=`。
7) **复测**：覆盖安装重启 SystemUI；①展开通知中心看亮度/蓝牙滑块未填充区与左侧连接组卡片颜色是否一致（黄圈处）；②打开 QS 编辑页→「＋ 添加」→ 上下滑动磁贴列表看是否还卡；③看通知卡/音乐卡/QS 磁贴/滑块是否有 Qyin 顶部斜向柔光（不洗白）；回传诊断重点 `QS耗=...`、`光感=<n>`、`画=...(整面)`。

---

## §19.325 dev-1171 磁贴背景事件包裹 + 可见子树补扫（滚动露白）/ 玻璃绘制耗时探针

日期：2026-12-26（dev-1170 18:45 诊断后用户反馈：①「感觉折射背景卡顿，玻璃上背景慢」；②「有 QS 磁贴没有来得及上玻璃就显示出来了」。用户在「先加耗时探针 A / 直接滚动降级 B / 只出扫描合并包」中回复「开始」「A」，批准本版：先修磁贴发现空窗并加只读耗时统计，不做滚动降级视觉改动）

1) **dev-1170 数据复核**：`QS耗=探174次/2382ms/最大34ms 穿2002帧/9ms/最多80块 光感=8225`——逐帧 `applyQsTrans` 已极轻（2002 帧累计 9ms），全树 `probeQs` 平均约 14ms、峰值 34ms；报告未覆盖添加面板滑动过程。触摸期定时扫描放宽到 900ms 后，滚动回收的新磁贴可能等待全树扫描而先露系统白底。
2) **磁贴背景事件级包裹（`installTileBackgroundHooks`/`onTileBackgroundChanged`/`wrapQsTile`）**：安装时懒挂 `android.view.View#setBackground(Drawable)` 与 `setBackgroundDrawable(Drawable)` after 钩子（全局方法只挂一次，回调先过 `enabled`、再按 `qsTileTargets` 命中或类名 `isQsTileClassName`（QSTileView/QsMediaView/ConnectivityQSTile/DeviceCenterQSTile/*TileViewImpl）快速过滤）；系统滚动回收/重绑重设背景后立即包 `MediaGlassDrawable`。`tileBgSelf`（WeakHashMap 支撑的 Set）做同步重入保护，自己 `v.background=d` 触发的二次回调直接跳过；未布局（w/h=0）允许先包，已布局但边长<120 的非磁贴跳过；包成功同步登记 `qsTileSaved`、补进 `qsTileTargets`、注册快照并 invalidate。
3) **可见列表子树节流补扫（`sweepQsVisibleTiles`）**：`enforceQsState` 在 `applyQsTrans` 后调用，120ms 节流；从已知磁贴向上 ≤6 层找 `childCount>=4` 的列表容器（最多 4 个），每个容器最多 48 个直接子项、总访问节点 ≤240、下钻深度 ≤3，只对类名像磁贴且边长 ≥120、背景未包的 View 补包。不做 9000 节点全树 BFS；全树 `probeQs` 仍由面板开关/根切换/`staleTiles`/详情进出与低频兜底触发（dev-1171 一度把 staleTiles 立即扫描在触摸期延后，因可能加剧滚动露白与详情形变漏接，已撤回该延后，恢复 §19.274 的 120ms 立即补扫口径）。
4) **定时扫描滚动合并保留**：`qsRescanRunnable` 执行前若 `qsScrollBusy`（500ms 内有触摸且详情未开）则延后 300ms 重排，计数 `延<n>`；该 runnable 为低频 `scanMedia(force)`（内部可能带 `probeQs`），不影响第 2、3 条的即时包裹。
5) **只读绘制耗时探针（方案 A，不改视觉）**：`draw()` 内对 `GlassGpu.draw` 单次调用计时（微秒），累计 `玻绘<n>次/<ms>ms/峰<us>us`；`enforceQsState` 触摸滚动窗内累计 `滚帧<n>`；事件/子树包裹计数 `包=事<n>/扫<n>`；summary 的 `QS耗=` 段追加上述字段。Qyin coat 与滑块 edgeOnly 口径沿用 dev-1170，本版不做滚动降级、不改 AGSL/采样/字色。
6) **未改范围**：不改滑块 after 边缘带口径、Qyin coat 强度、通知卡玻璃色、系统转场/ghost 上色、设置项；未 commit/tag/push。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1171"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1171.apk`，sha256 `e24f0c97d88f3317f6b6e19fb27cba58ea626c67f688f32b1f477291405a25b7`，1805532 字节，下载 `https://aka.doubaocdn.com/s/U836XQ9E1l`，v2/v3 通过，dex 含 `dev-1171`/`包=事`/`滚帧`/`玻绘`/`sweepQs`。
8) **复测**：覆盖安装重启 SystemUI；打开 QS 编辑→「＋ 添加」上下快速滑动，观察是否还有磁贴先白底后上玻璃、折射背景是否仍拖慢；停在列表中滑动 3–5 秒后立刻回传诊断，重点 `QS耗=… 延… 包=事<n>/扫<n> 滚帧<n> 玻绘<n>次/<ms>ms/峰<us>us 光感=<n>`。若 `玻绘` 峰值/均值高且仍卡，下一版再评估滚动期廉价面降级（方案 B，参照 dev-858）。

---

## §19.326 dev-1172 垂直列表 offset 失效精确化 + 滚动帧间隔诊断

日期：2026-12-26 晚（用户 19:21 两张对比截图明确：「图一磁贴面板上左右滑动很跟手。图二添加面板上的磁贴上下滑动背景就不跟手」；图一为主 QS 分页磁贴（横向 translation 翻页），图二为 QS 编辑/添加面板应用快捷磁贴（垂直 RecyclerView 回收 + offsetTopAndBottom）。用户回「开始」批准 dev-1172 无视觉降级优化清单）

1) **位移失效按方向分流（`hookMoves` 增加 `offset` 形参，`onViewMoved(mover, offset)`）**：
   - `setTranslationX/Y`（横向翻页/平移动画）保持 §19.248 原逻辑：合并 `observed/mediaWraps/qsTileTargets/qsDetailTargets/qsSliderTargets`，每个 target 向上 ≤9 层命中 mover 后 invalidate；
   - `offsetLeftAndRight/offsetTopAndBottom`（垂直列表回收布局位移）且 QS 存活时走新的 `invalidateGlassSubtree(mover)`：只在被移动子树内（BFS 节点上限 64、单层 ≤16 子）找背景为 `MediaGlassDrawable` 的 View 并 invalidate，不再对全部 QS 目标逐条向上查父链。offset 位移的玻璃只可能位于被移动的 item 子树内（或即 mover 自身），子树外的玻璃不随本次 offset 移动，无需失效。通知中心等非 QS 场景（`qsAlive=false`）仍走原全目标路径，行为不变。
2) **包裹去重项评估后不实施**：dev-1172 拟改清单第 2 项曾考虑「同一 View 同一原 Drawable 实例短时间重复背景回调不重复 new `MediaGlassDrawable`」。复核后确认：事件回调到达 after 钩子时当前背景必为系统刚设置的非玻璃 Drawable（自己包裹触发的重入已由 `tileBgSelf` 同步集合拦截），此时跳过包裹会直接留下系统白底，与 dev-1171 修复的「磁贴来不及上玻璃」问题冲突；`MediaGlassDrawable` 构造本身不分配位图、开销很小，dev-1171 的 `包=事780` 对应真实重绑而非重复包裹。故本版不做时间窗去重，避免露白回潮；如后续诊断证明包裹构造/`setBackground` 本身是热点，再改为对象池/异步预热。
3) **滚动帧间隔统计（preDraw 墙钟）**：新增 `qsJankFrames/qsFrameMsSum/qsFrameMsMax/lastQsFrameAt`；`enforceQsState` 在 `qsScrollBusy`（500ms 内有触摸且详情未开）窗内按相邻 preDraw 的 `uptimeMillis` 差值累计：帧间隔 >24ms（约 60Hz 丢 1 帧以上）记 1 个卡帧，记录最大帧间隔；QS 不可见/恢复时清零基线，避免跨面板隐藏产生超大间隔。summary 的 `滚帧<n>` 扩展为 `滚帧<帧数>/均<ms>ms/卡<卡帧数>/峰<ms>ms`。
4) **未改范围**：不做滚动期廉价面/AGSL 降级（方案 B 仍待帧数据或用户另行批准）；不改磁贴发现/补扫频率、Qyin coat、滑块 edgeOnly、壁纸采样、字色、通知卡玻璃色、系统转场/ghost 上色与设置项；通知中心列表是否同样卡未获确认，本版 offset 精确化对 QS 垂直列表生效，通知路径保持原逻辑；未 commit/tag/push。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1172"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1172.apk`，1805532 字节，sha256 `ee60067b1f9934bcd843d1c5b4b02e6285a398c08c9ae00390cb52aff817f860`，下载 `https://aka.doubaocdn.com/s/cXERAe8YDJ`，v2/v3 通过，dex 含 `dev-1172`/`invalidateGlassSubtree`/`滚帧`。
6) **复测**：覆盖安装重启 SystemUI；重点在「添加磁贴」面板上下快速滑动 3–5 秒（可对比主 QS 左右翻页），感受玻璃背景是否仍滞后/不跟手；停手后立刻回传诊断，重点 `QS耗=… 包=事<n>/扫<n> 滚帧<n>/均<n>ms/卡<n>/峰<n>ms 玻绘…`。若 `卡/峰` 高且本版手感无改善，再上方案 B（滚动中廉价映射面、停稳约 120–150ms 恢复 AGSL/Qyin），届时需用户确认滚动期视觉降级口径。

---

## §19.327 dev-1173 QS 翻页方向 / scrollTo 路径 / 包裹手势归属只读探针

日期：2026-12-26 19:43（用户两张 QS 截图黄圈标连接条+亮度/音量滑块，反馈「这三颗背景右划背景跟手，左划就不跟手了。看看添加面板磁贴是否也是这个问题」。用户回「开始」批准 dev-1173 只读方向探针；本版不改绘制、失效、包裹时机与交互）

1) **方向识别（`trackQsGesture`，挂在既有 `onShadeTouch` 入口）**：仅在 `qsVisibleCached=true` 时记录；DOWN 记起点并清空手势态，MOVE 按超过 24px 的横/纵位移判定 `qsGestureMode`（1 横向、2 垂直），横向按累计 dx 记 `qsGestureDir`（-1 手指左滑/进入下一页，+1 右滑/返回上一页），UP/CANCEL 时累计 `qsFlingLeftCnt/qsFlingRightCnt`（阈值 40px）。UP 后保留手势模式与时间戳 700ms，覆盖抬手后分页 settle/新页绑定引发的延迟包裹。
2) **包裹按手势归属（`wrapQsTile` 成功后）**：700ms 手势窗内，横向左/右分别累计 `qsWrapHLeft/qsWrapHRight`，垂直累计 `qsWrapVert`；窗内但方向未决或窗外（停稳/结构刷新）累计 `qsWrapIdle`。用于验证「左划不跟手」是否对应进入新页时集中 `new MediaGlassDrawable`/重绑，以及添加面板垂直滚动是否同类。
3) **分页 `scrollTo` 路径探针（`onQsScrollTo` + `hookMoves` 新增 `View.scrollTo(int,int)` before 钩子）**：仅当 QS 目标非空、被滚动 View 宽度 ≥ 屏宽 50% 且本次 `scrollX` 实际变化时记录；`newX-oldX>0` 记 `qsScrollXLeft`（内容左移/下一页方向），反之 `qsScrollXRight`，并保存容器 `Class`（summary 取 simpleName）。不做 invalidate、不拦截参数、不影响 `setTranslationX/offset` 既有路径；全局 `scrollTo` 回调内只做廉价字段判断。
4) **诊断字段**：summary 追加 `向=翻左<n>/右<n> 包势左<n>/右<n>/竖<n>/闲<n> 滚X<n>/<n>@<类名>`，与 dev-1172 的 `滚帧/均/卡/峰`、`包=事/扫`、`玻绘` 联合判断。若左划问题对应 `包势左` 或 `滚X` 明显集中且帧峰高，再决定是补分页滚动精确失效、预包相邻页，还是方案 B 滚动廉价面；本版不预先改这些口径。
5) **未改范围**：不改 AGSL/Qyin/滑块 edgeOnly/采样/字色/通知路径/系统转场；不延迟磁贴包裹；未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1173"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1173.apk`，1805532 字节，sha256 `845e34ba4b36b226b435f4e2fda3c334ecd47a83531bfe89816c41d9a83d20c9`，下载 `https://aka.doubaocdn.com/s/uw03DIHAT4`，v2/v3 通过，dex 含 `dev-1173`/`包势左`/`滚X`/`onQsScrollTo`/`trackQsGesture`。
7) **复测**：覆盖安装重启 SystemUI；①主 QS 左划到第二页、停住、右划返回，重复 2–3 次，复现三颗控件左划不跟手；②进入「编辑→＋添加」上下快滑 3–5 秒；③立刻回传诊断。重点 `向=... 包势... 滚X...@... 滚帧... 包=事... 玻绘...峰...`。

---

## §19.328 dev-1174 修复 offset 翻页时滑块 onDraw 玻璃漏失效（左右划三颗控件不跟手）

日期：2026-12-26 20:14（用户截图再次圈出连接条、亮度、音量三颗控件并明确：「这个三个磁贴向右滑动很跟手，向左划动就不跟手，代码里面看不出问题？」；用户回「开始」批准本版最小修复）

1) **根因（代码复核）**：dev-1172 §19.326 为降低垂直列表 offset 失效遍历，在 `onViewMoved(mover, offset=true)` 且 QS 存活时改为只调用 `invalidateGlassSubtree(mover)` 后 `return`。该子树扫描只对 `background is MediaGlassDrawable` 的 View 调 `invalidate()`；但连接条/亮度/音量滑块的玻璃由 `sliderDrawBefore/sliderDrawAfter` 直接绘制在 `ToggleSeekBar.onDraw` 钩子上（`drawSliderGlass`），其背景不是 `MediaGlassDrawable`，因此 offset 翻页时不会被主动请求重绘，可能只随系统 RenderNode 位移而不按新屏幕坐标重采样。dev-1172 前的全目标父链循环包含 `qsSliderTargets/qsDetailTargets`，优化后该路径在 offset 分支被跳过。代码中不存在按左/右方向区分玻璃绘制的分支；两方向手感差异来自 ViewPager2 进入新页与返回已布局页时系统 offset/translation/重绑/重绘合并不同，本修复不针对方向写特殊逻辑。
2) **修复（`invalidateOffsetOverlayTargets` + `isMoverInTargetChain`）**：offset QS 分支在 `invalidateGlassSubtree(mover)` 后，仅遍历数量很少的 `qsSliderTargets`（dev-1173 诊断为 6）与 `qsDetailTargets`，沿用旧口径从目标向上最多 9 层判断是否命中本次 mover；命中则 `invalidate()`，使 onDraw 玻璃按新位置重画。不恢复对全部 `qsTileTargets`（57 块）和通知/媒体目标的每 offset 全量遍历；普通磁贴仍由 `MediaGlassDrawable` 子树扫描覆盖，translation 路径仍走原全目标逻辑。
3) **诊断**：新增累计计数 `偏滑<n>`（offset 命中并 invalidate 的滑块/详情目标次数），追加在 summary `向=` 段末尾，用于确认 ViewPager2 左右翻页是否经过 offset 钩子及命中数量。
4) **未改范围**：不改 AGSL/Qyin/滑块 after edgeOnly/蓝条裁剪/壁纸采样/字色/添加面板回收与扫描频率/通知路径/系统转场；不做滚动廉价面；未 commit/tag/push。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1174"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1174.apk`，1805532 字节，sha256 `4ba8de3e9533cab504a33906ffcf3d277ad55315ef8a5928c99145d97f867de5`，下载 `https://aka.doubaocdn.com/s/UMjwsxKwOe`，v2/v3 通过，dex 含 `dev-1174`/`偏滑`/`invalidateOffsetOverlayTargets`。
6) **复测**：覆盖安装重启 SystemUI；主 QS 连续左划进第二页/右划返回，重点看黄圈三颗连接/亮度/音量玻璃背景是否与其他磁贴一样跟手；回归添加面板上下滚动与滑块蓝条/圆角裁剪。若左划仍异常，立刻回传诊断确认 `偏滑<n>` 是否增长：不增长说明左划主要走 translation/其他位移或 mover 层级超过 9 层，再按实际路径补；增长但仍不跟手则转向 GPU/RenderThread 合成与滚动廉价面方案。

---

## §19.329 dev-1175 全树扫描只在面板展开时做一次 + 滚动期定向补扫

日期：2026-12-26 20:26（dev-1174 诊断：`偏滑630` 证明滑块 offset 刷新已命中；`探373次/7344ms/最大277ms`、`滚帧2105/均14/卡208/峰341ms`。用户明确口径：「全树扫码只在展开面板时做一次。」用户回「开始」批准本版）

1) **全树 probeQsNow 仅展开/根切换/详情返回触发一次**：`enforceQsState` 同步全树扫描条件由 `(qsNeedProbe || becameVisible || rootFresh || (staleTiles && !detailAttached))` 收窄为 `(qsNeedProbe || becameVisible || rootFresh)`，120ms 节流保留；删除滚动期 `staleTiles` 触发的全树 BFS。`scanMedia()` 末尾的 `probeQs` 仅在 `!qsVisibleCached`（面板尚未展开/刚展开首帧）时执行，QS 已可见后媒体巡检不再附带全树扫描。
2) **滚动期定向补扫兜底**：`sweepQsVisibleTiles` 在已知磁贴找不到容器（全部回收离屏）时，从 `qsRootCached ?: qsShadeRootCached` 做 ≤800 节点、深度 ≤10、单层 ≤16 子节点的 BFS，只对宽高 ≥120、类名像磁贴、可见占比 >0.02 且背景未包的 View 调 `wrapQsTile`；120ms 节流、`qsSweepWrapCnt` 计数。背景 `View.setBackground` 事件钩子（§19.325）保持不变，仍即时包裹回收重绑磁贴。
3) **展开扫描单次耗时降低**：`maybeAddDetailCandidate` 增加 `inQs` 参数，QS 子树直接跳过；先做 dep/宽高/面积与 `bigCard/morphSize` 便宜判断，再查可见性、背景与 `isDetailChrome/isInNotificationRow`；`resName()` 增加按 view id 的 512 条有界缓存（`resNameCache`），避免 9000 节点展开扫描时每个节点查资源表。
4) **诊断**：`QS耗=` 追加 `停<n>`（`qsProbeSkipCnt`：滚动期 `staleTiles` 本会触发全树扫描但被拦下的次数，120ms 节流计数）；保留 `探<n>次/<ms>/最大<ms>`、`穿`、`延`、`包=事/扫`、`偏滑`、`滚帧/均/卡/峰`、`玻绘`。预期滚动多轮后 `探` 基本不随滚动增长、`停` 增长、`扫/包事` 负责新磁贴包裹。
5) **未改范围**：不改 AGSL/Qyin/滑块颜色/蓝条裁剪/壁纸采样/字色/通知路径/详情巡检逻辑/添加面板视觉；未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1175"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1175.apk`，1805532 字节，sha256 `b527cb3a8823349731713c82732f7e476b7a7f2546d7ab53c2e43f14bd562ef6`，下载 `https://aka.doubaocdn.com/s/vnnnBC4jeg`，v2/v3 通过，dex 含 `dev-1175`/`停`/`resNameCache`/`偏滑`。
7) **复测**：覆盖安装重启 SystemUI；主 QS 左划/右划 2 组（验证三颗滑块继续跟手）→「编辑→＋添加」上下快滑 3–5 秒（验证是否跟手且没有新磁贴先白底）→立刻回传诊断。重点对比 `探<n>次/最大<ms>ms` 是否不再随滚动增长、`停` 是否增长、`滚帧/卡/峰` 与 `包=事/扫`、`偏滑`。

---

## §19.330 dev-1176 滑动/翻页手势暂停详情连拍与巡检（全树扫描真正只在展开+长按照护）

日期：2026-12-26 20:36（dev-1175 诊断 `探232次/4477ms/最大55ms 停0 滚帧1424/均14/卡140/峰492ms`；峰值已从 277ms 降到 55ms，但次数未降。代码核对：DOWN 触发 `scheduleDetailBurst(false)` 7 拍 + `detailWatch` 4 拍；UP 触发 `scheduleDetailBurst(true)` 5 拍，一次普通滑动约 12~16 次 `probeQsNow()`。用户指示「连拍检查可以暂停了」）

1) **手势位移判定（`touchGestureMoved`）**：`onShadeTouch` 在 ACTION_DOWN 记录 `rawX/rawY` 并清标志；ACTION_MOVE 位移超过 `density×8px` 即判定为滑动/翻页；判定后若当前无 live 详情目标且不在 `inDetailMorphPeriod()`，立即 `removeCallbacks(detailBurst)`、`removeCallbacks(detailWatch)` 并清 `detailWatchPosted`。
2) **连拍/巡检执行前再兜底**：`detailBurst` 若 `touchGestureMoved && !hasLiveDetailTarget()` 则跳过 `probeQsNow()` 并累计 `qsBurstSkipCnt`；`detailWatch.run` 在滑动判定后、无 live 详情/无额外详情窗/非形变期直接 return（不 probe、不续排）。长按不动（未超阈值）与详情已出现后的回收动画仍保留原有连拍/巡检，详情形变链路不变。
3) **UP 连拍收口**：ACTION_UP/CANCEL 仅在 `!touchGestureMoved || hasLiveDetailTarget()` 时 `scheduleDetailBurst(true)`，普通滑动/翻页抬手不再连拍（计入 `拦`）。
4) **诊断**：`QS耗=` 追加 `拦<n>`（`qsBurstSkipCnt`：滑动手势被拦下的连拍/巡检/UP 连拍次数）；保留 `探`、`停`、`延`、`穿`、`包=事/扫`、`偏滑`、`滚帧/均/卡/峰`、`玻绘`。预期滚动期间 `探` 只随面板展开增长，`拦` 增长，`卡/峰` 下降。
5) **未改范围**：不改 AGSL/Qyin/滑块/蓝条/壁纸采样/字色/通知路径/详情玻璃与颜色口径；未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1176"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1176.apk`，1805532 字节，sha256 `932eac5f9050d5c7c63678fb582a932c59e881a07127dcada3b5b306b4179ff6`，下载 `https://aka.doubaocdn.com/s/PXcEDjhFgF`，v2/v3 通过，dex 含 `dev-1176`/`拦`/`touchGestureMoved`/`hasLiveDetailTarget`。
7) **复测**：覆盖安装重启 SystemUI；主 QS 左划/右划 2 组 →「编辑→＋添加」上下快滑 3–5 秒 → 长按蓝牙/无线磁贴确认详情玻璃与展开回收仍正常 → 回传诊断。重点 `探<n>次` 是否仅展开/长按增长、`拦` 增长、`滚帧/卡/峰` 下降、`包=事` 仍即时。

---

## §19.331 dev-1177 QS 添加磁贴面板系统级模糊试验（仅测试，撤掉该面板磁贴边缘折射）

日期：2026-12-26 21:2x（用户要求「先做测试，把系统级模糊接入QS添加面板上，取消QS添加面板上磁贴的边缘折射。只做系统级模糊」；颜色动态化 dev-1178 暂缓）

1) **添加面板识别**：`ShadeGlassSkin.hasAddPanelToken()` / `isAddPanelView()` 沿磁贴父链查类名/资源名（`qscustomizer/qs_customizer/customizer/qs_edit/tile_edit/edit_container/edit_panel/add_tile/available_tile` 及 `edit+qs/tile/add`）；`probeQs` 同时收集最多 4 个命中节点写入 `QS探` 的 `添根[...]`，用于下轮校准识别。
2) **取消添加面板磁贴 AGSL/边缘折射**：`probeQs` 把 `freshAll` 拆成普通磁贴与添加面板磁贴；添加面板磁贴走 `markAddPanelTile()`：若已被包成 `MediaGlassDrawable` 则恢复并移出 `qsTileTargets/qsTileSaved`，保存原背景到 `addPanelSaved`，背景置透明 `ColorDrawable(0)`；事件钩子 `onTileBackgroundChanged` 在添加面板命中时也只恢复透明底（`addPanelBgSelf` 防重入），不再包 `MediaGlassDrawable`，`wrapQsTile` 对添加面板直接跳过。`enforceQsState` 每帧检查 `qsTileTargets` 中是否复用到添加面板的磁贴并立刻转透明。
3) **系统级模糊接入**：新增 `RowBlurRegions.applySystemBlurOn(root, rows, radiusDp, maxRadiusDp)` 与 `clearSystemBlurOn()`；`BlurSweep.transactionCalls()` 在同一 `SurfaceControl.Transaction` 里执行 `setBackgroundBlurRadius(sc, px)` + `setBlurRegions(sc, regions)` 后一次 apply（避免整窗模糊闪现一帧），区域坐标为 shade 根 View 相对坐标，圆角=min(w,h)/2，半径取 `GlassStyle.radiusDp(ctx)` 上限 24dp（≤300px）。`ShadeGlassSkin.applyAddPanelSystemBlur()` 在 preDraw 每帧按可见添加面板磁贴几何签名变化重下发，`clearAddPanelSystemBlur()` / `restoreAddPanelTiles()` 在退出面板、QS 隐藏/关闭、开关关闭时恢复原背景并清空区域与窗层模糊半径。
4) **诊断**：summary 新增 `添面板=<n>(开0/1/糊0/1) 添下<下发次数>/清<清空次数> 添果=<最近结果>`；`QS探` 追加 `添根[...]`。不改主 QS、滑块、通知、胶囊和颜色口径。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1177"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1177.apk`，1809628 字节，sha256 `5430251ba155a6ecb61db1174c24235bbe602a9209cfa1f2d09176af350935c9`，下载 `https://aka.doubaocdn.com/s/ZcAc9sgjil`，v2/v3 通过，dex 含 `dev-1177`/`applySystemBlurOn`/`添面板`/`setBackgroundBlurRadius`；未 commit/tag/push。
6) **复测**：覆盖安装重启 SystemUI → 打开 QS → 进「编辑→＋添加」面板截屏并上下滑 → 退出面板确认主 QS/通知恢复 → 回传自检。重点看添加面板磁贴是否只剩系统模糊（无边缘折射/无白板），以及 `添面板`/`添根`/`添果` 字段。

---

## §19.332 dev-1178 QS 编辑态全局识别 + 原生 BackgroundBlurDrawable 试验

日期：2026-12-26 22:03（dev-1177 自检 `宿主自检=21_48_08` 后；用户选择「原生模糊优先（推荐）」）

**背景**：dev-1177 已命中 `edit_container`、`MzQSCustomizer`、`qs_edit_done_bt`，诊断曾出现 `添=243(开)`、`添下746` 与 `成功(setBlurRegions,setBackgroundBlurRadius)`，但用户肉眼反馈「系统级模糊没有上到 QS 磁贴上」，截图仍是带红色减号的 Flyme QS 编辑网格与 AGSL 折射。结论：Flyme 当前「编辑」页复用主 QS 网格，可见磁贴不一定是 customizer 子树；仅按父链 token 筛选会漏掉实际 `MediaGlassDrawable` 宿主，且反射事务不抛异常不等于跨窗模糊可见。

1) **全局编辑态锚点**：`probeQs()` 遍历可见节点时记录 `edit_container/mz_qs_customize/qs_edit_done_bt/...` 锚点（必须 `isShown`、尺寸有效且可见比例 >0.02）；新增 `updateQsEditMode(scanned, anchors)`，扫描结果与最多 8 个 `WeakReference<View>` 缓存共同判定，非扫描帧 120ms 节流检查完成按钮/容器是否仍在屏。`QS探` 增加 `编辑=开/关[...]`，`添=` 区分 `(编辑)/(添加)`。
2) **编辑态先撤 AGSL**：全局编辑态成立时，`freshAll` 全部按编辑磁贴处理，不再要求 `isAddPanelView()`；`probeQs()` 在重建 `qsTileTargets` 前迁移旧目标，`enforceQsState()` 在 `applyQsTrans()` 前再迁移一次；`wrapQsTile()`、`onTileBackgroundChanged()` 与定向 sweep 的包裹入口均以 `qsEditMode || isAddPanelView(v)` 提前进入 `markAddPanelTile()`，避免滚动/重绑/系统 setter 把 `MediaGlassDrawable` 包回。
3) **原生系统模糊优先**：新增 `NativePanelBlur.kt`，在 SystemUI 进程反射 `ViewRootImpl#createBackgroundBlurDrawable()`（兼容沿父类查找），对每枚编辑磁贴复用 `com.android.internal.graphics.drawable.BackgroundBlurDrawable`，调用 `setBlurRadius(px)`、`setColor(0x00000000)`、`setCornerRadius(min(w,h)*0.22)`；原背景仍存入 `addPanelSaved`，退出完成/收起 QS/关闭功能时恢复。原生创建或方法不完整时，才退回 dev-1177 的 `RowBlurRegions` SurfaceControl 区域模糊；同批全部为原生时不再叠加 SF blur regions，避免双重模糊。
4) **诊断**：summary 改为 `添面板=<n>(编0/1/开0/1/糊0/1/原0/1) 添下<次数>/清<次数>/原生<创建数> 添果=<跨窗/类/VRI/方法/半径或失败原因>`；`NativePanelBlur.capability()` 输出 `跨窗=`、内部类、VRI 创建方法与可用 setter。注意：模糊半径仍读 `GlassStyle.radiusDp()` 并限制 1..24dp；用户当前设置为 1dp，即使原生通道成功也只会是极轻模糊，需把「模糊半径」调高后再判断通道是否可见。
5) **恢复与边界**：退出编辑锚点且无旧添加子面板存活时恢复背景、清空原生 Drawable 缓存与 SF blur regions，并置 `qsNeedProbe=true` 让主 QS 重新按原链路包裹；QS 隐藏、`clearAllQsState()`、`restoreQsTrans()` 沿用既有恢复入口。本版不改主 QS 非编辑态、亮度/音量滑块自绘玻璃、通知卡、详情卡、颜色派生、壁纸采样与字色规则；未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1178"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1178.apk`，1846687 字节，sha256 `62c091bee33d08323b97b7b56fc6b17b4c40e98dcf41bad1eb7eb092f4a28788`，v2/v3 通过，解包 dex 含 `dev-1178`/`NativePanelBlur`/`createBackgroundBlurDrawable`/`添面板=`/`编辑=`。
7) **复测**：覆盖安装重启 SystemUI → QS 点「编辑」进入红减号网格，停留并上下滑动 → 点「完成」退出；回传自检与编辑态截图。重点看 `编1`、`原1`、`添果` 中 `跨窗=true` 与原生 setter 结果；若 `原0`，按 `添果` 的 VRI/类/方法缺失或 SF 失败原因再切 Flyme `MzBlurUtils` 显式调用方案。

---

## §19.333 dev-1179 编辑页磁贴全量纳管 + 严格编辑锚点 + 恢复原玻璃（只试验编辑页，不动主 QS）

日期：2026-12-26 22:31（用户明确范围「只在编辑 QS 面板上的磁贴适应系统级全局模糊」；并确认编辑页磁贴不按背景颜色筛，全部切系统模糊）

**背景**：dev-1178 用户实测主 QS 玻璃消失、编辑页透出彩色壁纸且无可见模糊。根因：`hasAddPanelToken` 泛化命中普通 QS 的 `qs_tiles_edit_button` 导致主 QS 被误判编辑态；`markAddPanelTile` 对 `MediaGlassDrawable` 只保存裸原底、退出时丢失原玻璃；`addPanelSaved` 保存/恢复类型不完整；`applyAddPanelSystemBlur` 每帧对每枚磁贴重设背景；模糊半径按用户 1dp 仅约 2px 不可见；且只收浅色底磁贴，透明/无底磁贴未纳入系统模糊。

1) **严格编辑态锚点**：`hasAddPanelToken()` 先排除 `button/done_bt/edit_bt/editbtn`，只匹配 `qscustomizer/qs_customizer/customizer/edit_container/edit_panel/tile_edit/tileeditor/add_tile/available_tile` 等容器/自定义器 token，删除 `isAddPanelView()`；`updateQsEditMode()` 只接受存活可见锚点（attached/isShown/VISIBLE/alpha>0.01/宽高>0/visibleFraction>0.02），100ms 节流，锚点失效清空 `qsEditInfo`。普通主 QS 的「编辑」按钮绝不会再把主 QS 带入编辑分支。
2) **编辑页磁贴全量纳管（不按背景颜色筛）**：`probeQs()` 单独遍历收集可见的磁贴节点（类名含 `QSTileView`（排除 `UnifiedQSTileView` 包装）、`QsMedia`、`DeviceCenter` 或资源含 `qs_square_tile`，宽≥80、高≥60、面积≤屏 24%），不要求浅色底/当前可见比例；仅当 `globalEdit=true` 时使用 `editAllTiles`，与 `freshAll`、旧 `qsTileTargets` 一起交给 `markAddPanelTile()`。主 QS 非编辑态不消费该列表。
3) **保存/恢复完整玻璃**：新增 `EditTileSaved(bg: Drawable?, raw: Drawable?)`，`addPanelSaved` 改为 `LinkedHashMap<View, EditTileSaved>`。若磁贴原背景是 `MediaGlassDrawable`，保存玻璃 Drawable 本体 + `qsTileSaved` 中裸原底，退出编辑时原样装回玻璃并回填 `qsTileSaved`、放回 `qsTileTargets`、`qsApplied=true`；若原本为 null/透明底/裸底则恢复原状。
4) **系统模糊下发收敛**：`markAddPanelTile()` 命中已保存磁贴时，仅在当前背景不是已知原生模糊 Drawable 时才重设，避免每帧 `setBackground`/样式 churn；`applyAddPanelSystemBlur()` 用「编辑标记 + 磁贴 identity + 窗口坐标 + 宽高」签名比较，签名不变仅做丢失兜底检查；全部原生成功时清 SF blur regions 置 `addPanelNativeOn=true`，否则退回 `RowBlurRegions.applySystemBlurOn(root, live, dp, 24f)`。`editPanelBlurDp()` 测试期强制夹在 16f..24f（用户 1dp 设置下至少约 44px 可见模糊；不改设置页落盘值）。`wrapQsTile()`/`onTileBackgroundChanged()` 只在 `qsEditMode` 下拦截 AGSL，其它情况不拦。
5) **退出与清理**：`enforceQsState()` 中 `addPanelActive && !editActive` 立即 `restoreAddPanelTiles()`；`restoreQsTrans()`/`clearAllQsState()` 的触发条件补 `addPanelNativeOn`。退出编辑后 `qsNeedProbe=true` 触发主 QS 重新按原 AGSL 链路扫描；本版不改主 QS 非编辑态、滑块、通知、详情、颜色派生与壁纸采样；未 commit/tag/push。
6) **诊断**：summary 保留 `添面板=<n>(编/开/糊/原)`、`添下<应用次数>/清<清空次数>/原生<创建数>`、`添果=<最近结果>`，追加 `添能[capability]`；`QS探` 的 `编辑=` 仅显示 strict 锚点（不再显示普通编辑按钮）。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1179"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1179.apk`，1846687 字节，sha256 `d0f610016b924433417232637f33a83504edafa50dc9e84befe0693d0c7f4c4c`，v2/v3 通过，解包 dex 含 `dev-1179`。
8) **复测**：覆盖安装重启 SystemUI → 先看普通主 QS 必须与 dev-1176 一样有原 AGSL 玻璃（不能透明/裸 Ripple）→ 点「编辑」进入自带红减号的编辑网格，上下滑并停留观察磁贴是否呈系统模糊且无 AGSL 边缘 → 点「完成」退出确认主 QS 玻璃立即恢复 → 回传自检与两张截图。重点看 `编1/原1`、`添果`（跨窗/类/VRI/方法/半径）、`QS探` 的 `编辑=开[MzQSCustomizer…]` 及主 QS `选[...]` 是否仍为 `MediaGlassDrawable`。

---

## §19.334 dev-1180 主 QS 横向翻页玻璃跟手修复 + 画圈磁贴漏包兜底

日期：2026-12-26 22:40（用户 dev-1179 截图标黄：TapTap 宽条、魅族互传、深色模式、底部一排发灰；其余磁贴「和上次条带一样右划背景跟手，左划背景就卡住」）

**根因**：① dev-1172 后 QS 存活时 `offsetLeftAndRight` 只走 `invalidateGlassSubtree(mover)`，硬限制 64 节点/每层 16 子 View，页面级翻页时网格后段磁贴（黄圈几块）收不到 invalidate；滑块/详情靠 dev-1174 的 `invalidateOffsetOverlayTargets()` 单独补，普通磁贴没有补。② `scrollTo` 入口只记 `向=滚X`，横向分页滚动完全不触发失效。③ `seenTiles` 跳过 `containerLike`/`bgVisible=false`，`selectQsCards` 只收浅色/可见背景且上限 44，透明底/无底或被 `containerLike` 误判的磁贴不会包 `MediaGlassDrawable`。

1) **页面级位移全量失效**：`onViewMoved(offset=true)` 中新增 `isPageLevelMover(mover)`（宽≥屏 50% 且高≥屏 25%，或高≥屏 50%）；命中时走 `invalidateQsMoveTargetsThrottled()`，12ms 节流一次性 invalidate 全部存活 `qsTileTargets/qsSliderTargets/qsDetailTargets/addPanelTiles`，并累计 `qsMoveFullCnt`；小块/单个 item 的 offset 仍走原精确子树扫描。`invalidateGlassSubtree` 上限由 64 节点/每层 16 子 View 提到 160 节点/每层 48 子 View。
2) **scrollTo 横向失效**：`onQsScrollTo()` 在记录 `滚X左/右` 后调用同一 `invalidateQsMoveTargetsThrottled()`（只失效、不拦参数、不改滚动）。
3) **主 QS 磁贴漏包兜底**：新增 `isQsTileNode(v)`（QSTileView/Connectivity/DeviceCenter/QsMediaView/SquareQSTile，排除 `UnifiedQSTileView` 包装）；`seenTiles` 对 `isQsTileNode` 即使 `bg=null/透明` 或 `containerLike` 也纳入候选；`selectQsCards` 同样接受透明/无底磁贴，保留上限 44→80；`wrapQsTile(v, cur: Drawable?)` 允许 `cur=null/不可见` 时用透明 `ColorDrawable(0)` 作原底包 `MediaGlassDrawable`，`onTileBackgroundChanged`、`applyQsTrans`、两处 `sweepQsVisibleTiles` 同步允许 null 背景。退出/恢复仍按 `qsTileSaved[v]` 还原（null 还原透明底）。
4) **诊断**：summary `偏滑` 后追加 `偏全<n>`（页面级全量失效次数）；`QS探` 追加 `QS漏[类:资源 bg=… 因=透明/无底|容器|滑块|超限；…]`（最多 4 条/190 字），用于确认黄圈几块实际漏包原因。
5) **未改范围**：不改玻璃材质公式/颜色派生/Qyin/字色/壁纸采样；不改 dev-1179 的编辑页系统模糊分支；主 QS 仍走 AGSL；未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1180"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1180.apk`，1846687 字节，sha256 `28b0a5ad80a39d396a962fe99af08d42427d2bdebd4037b6ff496823047edc1b`，v2/v3 通过，解包 dex 含 `dev-1180`/`isPageLevelMover`/`invalidateQsMoveTargetsThrottled`。
7) **复测**：覆盖安装重启 SystemUI → 普通主 QS 左划进第二页、右划回第一页各 2–3 次，观察 TapTap 宽条、魅族互传、深色模式、底部一排及滑块是否都跟手 → 点「编辑」确认编辑页系统模糊仍正常 → 回传自检。重点看 `偏全` 是否随翻页增长、`QS漏[...]` 是否还有残留、`选[...]` 是否新增透明磁贴包玻璃记录。

---

## §19.335 dev-1181 编辑页系统模糊只处理可见磁贴 + 修复恢复重包回环

日期：2026-12-26 22:57（用户 dev-1180 反馈「编辑页卡死，systemui重启」；指示「只对可见的做模糊处理」，并要求可见磁贴出来效果一致）

**原因判断**：dev-1180 自检 `块=80` 打满、`包=事674` 异常；动画史同一毫秒大量 `SquareQSTileViewImpl` 在 `CustomSmoothCornerDrawable↔MediaGlassDrawable` 间反复翻转。①`restoreQsTrans()` 恢复磁贴背景时未加 `tileBgSelf` 防重入，`setBackground` after 钩子立刻把磁贴重包回 `MediaGlassDrawable`，造成恢复/重包回环与主 QS 丢底；②dev-1179/1180 编辑态把整页（含屏外）磁贴全部挂独立原生 `BackgroundBlurDrawable`，且滚动时签名每帧变化重设全部样式，开销过大，导致编辑页卡死/SystemUI 重启。

1) **只对可见编辑磁贴做模糊**：新增 `isEditBlurVisible(v)`（attached、isShown、VISIBLE、alpha>0.01、宽高>0、`visibleFraction>0.02`）。`markAddPanelTile(v)` 进门先判断可见性：不可见且已跟踪则 `restoreOneAddPanelTile(v)` 恢复原底并移出 `addPanelTiles/addPanelNativeBlur/addPanelSaved`；不可见且未跟踪直接 return，不再给屏外磁贴创建原生模糊。编辑态 `onTileBackgroundChanged` 也只处理磁贴节点/已跟踪磁贴。
2) **滚出即恢复、滚入再模糊**：`applyAddPanelSystemBlur()` 先遍历 `addPanelTiles` 把已不可见的磁贴 `restoreOneAddPanelTile()`（原本是 `MediaGlassDrawable` 的装回玻璃并回填 `qsTileSaved/qsTileTargets`），仅对剩余可见磁贴构建签名与下发；新增 `sweepEditVisibleTiles(now)`（120ms 节流、从编辑锚点定向扫 ≤800 节点/深度 14），把新滚入的可见磁贴补登记为系统模糊。到屏外的可见集合与整页处理时观感一致（同一原生模糊半径、透明色、圆角）。
3) **去掉每帧反射重设**：`applyAddPanelSystemBlur()` 中已挂原生模糊且背景仍是同一 Drawable 的磁贴只计数，不再重复调用 `setBlurRadius/setColor/setCornerRadius`，只在新建/丢失背景时重设。
4) **修恢复回环**：`restoreQsTrans()` 恢复 `qsTileSaved` 磁贴时用 `tileBgSelf` 包住 `v.background = orig`，after 钩子不再重包；迭代改 `qsTileSaved.toList()` 防并发修改。`restoreAddPanelTiles()` 原有 `addPanelBgSelf` 防重入保留；退出编辑仍恢复原玻璃/原底。
5) **保留**：dev-1180 主 QS 页面级全量失效/scrollTo 失效/透明磁贴兜底/`QS漏` 诊断全部保留；dev-1179 严格编辑锚点保留；不改玻璃公式、滑块、通知、详情、颜色、字色、壁纸采样；未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1181"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1181.apk`，1846687 字节，sha256 `814ee297875fd8b75ea637c1701dd1664a4fc7e361e6ad425696248dc2bd43ed`，v2/v3 通过，解包 dex 含 `dev-1181`/`isEditBlurVisible`/`restoreOneAddPanelTile`/`sweepEditVisibleTiles`。
7) **复测**：覆盖安装重启 SystemUI → 主 QS 左右滑确认仍跟手（dev-1180 修复在）→ 点「编辑」进入编辑页停留 3–5 秒并上下滑，确认不再卡死/SystemUI 不重启，可见磁贴呈系统模糊、退出「完成」后主 QS 玻璃恢复完整 → 回传自检。重点看 `添面板` 数量是否仅屏内可见（约十几块）、`原生` 创建数是否明显下降、`包=事` 不再暴涨；若仍卡死则回退到 dev-1176。

---

## §19.336 dev-1182 编辑可见磁贴：系统磨砂底 + 透明 AGSL 折射组合

日期：2026-12-26 23:15（用户在 dev-1181 后明确：「系统折射还是要有玻璃质感。把玻璃折射 AGSL 加回去看看，只折射可见，不可见的不折射」；23:10 设置截图当前玻璃质感为「透明」，并补充「老样子 AGSL 接着透明，系统模糊接着磨砂」）

**口径确认**：编辑页不再用「原生模糊替代 AGSL」的二选一路径；屏内可见编辑磁贴改为两层组合——下层继续使用系统 `BackgroundBlurDrawable` 磨砂模糊（dev-1179 试验半径下限 16dp、上限 24dp、透明 tint、圆角随磁贴），上层继续走既有 `MediaGlassDrawable` / `drawMedia` AGSL 透明折射、边缘与透镜质感。AGSL 不另写一套材质档位，仍按用户当前「透明/磨砂/纹理」设置与既有门控绘制；当前截图为透明档。屏外、GONE/INVISIBLE、未布局、alpha≈0 或露出低于退出阈值的磁贴不保留 AGSL/系统模糊资源。

1) **可见性迟滞**：新增 `EDIT_GLASS_ENTER_FRACTION=0.05f`、`EDIT_GLASS_EXIT_FRACTION=0.02f` 与 `editGlassShouldBeActive(v)`。未跟踪磁贴需实际露出 ≥5% 才创建组合层；已处理磁贴降到 ≤2% 或硬不可见时才恢复原底，2%–5% 之间保持原状态，避免边缘滑动反复创建 Drawable。几何仍由 `getGlobalVisibleRect()` 按父容器/ScrollView/分页裁剪计算。
2) **组合 Drawable**：新增 `EditAgslOverBlurDrawable(blur, glass)`，`draw()` 先画系统模糊、再画 AGSL；同步 bounds/alpha/colorFilter/outline/padding。`markEditGlassTile(v)` 只处理严格编辑态内的 QS 磁贴节点或已跟踪磁贴：已有相同组合层时不重复反射/换背景；系统重绑背景时以当前 Drawable 作为 AGSL 源并复用已创建的原生模糊；AGSL 创建失败则不替换成空白组合。
3) **屏外释放与滚动补扫**：`releaseEditGlassTile(v)` 仅在当前背景仍是本插件组合层/玻璃层时恢复 `EditTileSaved.raw`，同时移除 `addPanelNativeBlur`、`qsTileSaved`、`qsTileTargets` 记账；若系统已自行换底则只清理记录，不覆盖新背景。`sweepEditVisibleTiles(now)` 每 120ms 先释放已退出阈值的跟踪块，再从编辑锚点定向 BFS（≤800 节点/深度 14）补包新露出的磁贴，不做全树扫描。
4) **避免恢复/重包回环与 probe 误清理**：`wrapQsTile(..., forceEditTile=true)` 仅允许编辑组合路径绕过普通 QS 浅色底筛选；`applyQsTrans()` 在 `qsEditMode` 下把 QS 目标交给 `markEditGlassTile()`，不再走普通 2% 单阈值包裹。组合层创建期间同时使用 `tileBgSelf` 与 `addPanelBgSelf` 屏蔽 `setBackground` after 钩子；编辑态 `qsTileSaved` 的 raw 转移到 `EditTileSaved.raw`，避免 `probeQsNow()` 清空 `qsTileTargets` 后把编辑玻璃误判为失配并恢复。
5) **退出编辑**：`restoreAddPanelTiles()` 拆掉编辑组合层与原生模糊，把上层 AGSL `MediaGlassDrawable` 装回并迁回 `qsTileSaved/qsTileTargets`，因此完成编辑回到主 QS 时不闪裸底；屏外已释放块不强行重建。SystemUI/总开关关闭时仍由 `restoreQsTrans()` 统一恢复系统原背景。
6) **保留范围**：dev-1180 主 QS 页面级位移失效、`scrollTo` 横向失效、透明/无底磁贴兜底、`QS漏` 诊断与第二页横滑跟手修复全部保留；dev-1181 严格编辑锚点、退出恢复防重入保留。不改主 QS 翻页口径、滑块、通知、详情、颜色、字色、壁纸采样与保存尺寸；未 commit/tag/push。
7) **诊断**：自检「添面板=N(编1/开1/AGSL) 编玻包X/释Y … 原生Z」中，N 为当前编辑组合跟踪数，X/Y 为组合创建与屏外恢复次数，Z 为原生模糊 Drawable 创建数；`添果` 保留 `NativePanelBlur` 最近反射结果。
8) **构建交付**：`BuildTag.DIAG_BUILD="dev-1182"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1182.apk`，1850783 字节，sha256 `c9d43fcd7bf39d6f77ff026d3535db13941aa5c18029574e5de3c522854bb3e2`，v2/v3 通过，DEX 二进制关键字含 `dev-1182`/`markEditGlassTile`/`releaseEditGlassTile`/`sweepEditVisibleTiles`/`EditAgslOverBlurDrawable`。
9) **复测与回退**：覆盖安装并重启 SystemUI → 主 QS 左右滑确认仍跟手 → 进入编辑页停留并上下滑动，确认可见块同时有系统磨砂与透明 AGSL 边缘/折射、屏外块不持续占资源、页面不卡死/SystemUI 不重启 → 退出「完成」确认主 QS 玻璃连续。若组合层仍导致卡死或重启，停止该路径并回退 dev-1176；自检重点看 `添面板` 是否接近同屏可见数量、`编玻包/释` 是否随滚动变化、`原生Z` 是否仅在新磁贴露头时增长。

---

## §19.337 dev-1183 编辑页纵向滚动跟手修复 + 背景折射不冻结 + 通用白块候选

日期：2026-12-27 06:50（用户 dev-1182 真机反馈：「不跟手，而且会有磁贴没有上玻璃效果」「卡住背景折射，背景映象都一样了」，并附 06:39:37 自检与编辑页截图）

**自检依据**：`滚帧2571/均21ms/卡436/峰488ms`；`编玻包456/释348/原生380`（原生模糊被反复重建）；`滚X2/0@BouncerKeyguardMessageArea`、`偏滑2184/偏全1022`。纵向编辑 ScrollView 的 `scrollTo(0,y)` 只平移 RenderNode，不重调 AGSL 绘制，`onQsScrollTo` 只处理横向 dx，导致玻璃采样坐标冻结、多块磁贴背景映像相同；同时 `releaseEditGlassTile` 每次滚出都删除 `addPanelNativeBlur`，滚入重新反射创建 `BackgroundBlurDrawable`，是卡顿主因。

1) **纵向 scrollTo 失效**：`onQsScrollTo` 同时读取 `oldY/newY`；编辑态 `dy != 0` 也调用 `invalidateQsMoveTargetsThrottled()`（12ms 节流），让 `MediaGlassDrawable` 下一帧按新 `getLocationOnScreen` 重采样背景，解决滚动时折射冻结、映像相同；新增诊断 `滚Y`。主 QS 横向口径不变，非编辑态纵向滚动不触发全量失效。
2) **组合层识别补全**：`invalidateGlassSubtree` 同时识别 `MediaGlassDrawable` 与 `EditAgslOverBlurDrawable`；`onViewMoved` 非 offset 路径（translation/页面转场）把 `addPanelTiles` 加入目标，编辑页转场/位移也能刷新折射。
3) **减少反复建销与主线程开销**：
   - `releaseEditGlassTile` 不再移除 `addPanelNativeBlur[v]`，同一 View 再次滚入直接复用原 `BackgroundBlurDrawable`；只有退出编辑/窗口重建 `restoreAddPanelTiles()` 才整体清空。`原生` 计数应显著下降。
   - `markEditGlassTile` 先做硬可见判断（`isAttachedToWindow/isShown/alpha/宽高`），不可见立即释放并跳过 `visibleFraction`；不再每帧对隐藏主 QS 磁贴做露出比例计算。
   - 新增 `editScrollTouching()`（触摸后 450ms）：滚动中保留已包块、不因 2%–5% 边缘阈值反复释放；停滚后 `sweepEditVisibleTiles` 再按 2% 阈值释放屏外块。硬不可见/detach 仍立即恢复。
4) **通用编辑磁贴候选**：新增 `isEditTileCandidate(v)`——除标准 `isQsTileNode` 外，编辑态内尺寸 96px 以上、面积 ≤屏 20%、非滑块/按钮/文字/减号/标题/滚动容器，且具备卡片背景（非纯色不可点容器）并命名为 tile/item/card 或可点击的 View 视为候选；`hasTrackedEditAncestor(v)` 防止重复包内部子 View。`sweepEditVisibleTiles` 与 `markEditGlassTile`/`wrapQsTile(forceEditTile)`/`onTileBackgroundChanged` 全部改用该候选，覆盖添加区第三方白底快捷块；`editCandInfo` 自检最多记录 240 字符命中的非标准类名/资源名（`编项[...]`）。
5) **不变范围**：AGSL 仍跟随用户当前玻璃质感档（截图「透明」），下层继续系统磨砂 `BackgroundBlurDrawable`；不改主 QS 翻页口径、滑块、通知、详情、颜色、字色、壁纸采样与保存尺寸；dev-1180/1181/1182 的防重入与恢复链保留；未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1183"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1183.apk`，1850783 字节，sha256 `678fd74ff729f8b770831269aab071e96d6da605920e308b540ced028e016d3d`，v2/v3 通过，DEX 含 `dev-1183`/`isEditTileCandidate`/`editScrollTouching`/`qsScrollYCnt`。
7) **复测**：覆盖安装重启 SystemUI → 主 QS 左右滑确认仍跟手 → 进编辑页上下滑动：折射背景应随每块磁贴滚动实时变化（不再冻结成同一映像）、页面跟手、第三方白块（GKD/HTTP服务等）应上磨砂+透明 AGSL；退出「完成」确认主 QS 玻璃恢复。回传自检重点看 `滚Y` 增长、`编玻包/释` 与 `原生` 增速下降、`编项` 记录的类名；若仍某块缺失，可按 `编项` 类名继续补齐。若整体仍卡死/重启，回退 dev-1176。

---

## §19.338 dev-1184 编辑页 AGSL 输入临时 25% 采样试验 + 编辑段独立耗时计数

日期：2026-12-27 07:05（用户确认：「开销的话如果改成添加编辑面板时，背景图片采样精度设置为25%试试，退出编辑恢复设置值」「好」）

**dev-1183 06:53 自检归因边界**：累计 `滚帧2308/均23ms/卡526/峰466ms`、`QS耗=探115次/3669ms/最大66ms`、`玻绘52204次/925ms/峰3516us`、`偏全889/偏滑1256`、`编玻包624/释283/原生231`。可判断存在滚动帧间隔抖动、全树探针主线程尖峰、编辑背景/系统模糊包装 churn 与高频 invalidate；但 `GlassGpu.draw` Java 提交均耗约 18us，且不含 GPU 光栅/系统模糊耗时。该自检导出时已退出编辑（`添面板=0(编0/开0)`），且计数为全会话累计，不能把瓶颈唯一归因于背景纹理精度。

1) **编辑态 25% 输入纹理（仅 AGSL 折射）**：
   - `GlassSnapshot.contentVersion()=max(bitmapAt,stripAt)` 暴露帧内容版本；静态壁纸按源 Bitmap 对象复用降采样结果，实时条带若原地覆写同一 Bitmap，则按版本重新缩放，避免旧帧缓存。
   - `ShadeGlassSkin.buildPlan` 仅在 `qsEditMode && addPanelSaved.containsKey(host)` 时，把 `srcBit` 经 `Bitmap.createScaledBitmap(...,0.25,0.25,true)` 缩小，并把 `texScale` 同步乘 `0.25`。`offsetX/offsetY` 仍是相对帧原点的屏幕坐标；AGSL 中 `base=p+uOffset` 后才乘 `uTexScale`，因此折射采样位置不错位。
   - 降采样缓存为 `WeakHashMap<源Bitmap, EditScaledFrame(version,srcW,srcH,bmp)>`；退出编辑 `restoreAddPanelTiles()` 清空。不写 `glass_strip_scale_pct`，不改变 App 设置页 50/75/100 档，不影响主 QS、通知、滑块、详情、壁纸保存原尺寸与非编辑玻璃路径。
   - 系统 `BackgroundBlurDrawable` 磨砂层、AGSL shader 每输出像素计算、磁贴布局/背景替换均不因纹理缩小而消失；本版只验证纹理面积/缓存/上传带宽这一变量。

2) **编辑段独立诊断**：每次 `false→qsEditMode=true` 清零，退出后保留最后一局并在自检输出：
   - `编采样=25% 原宽x原高->小宽x小高 用N/缩M`：`用`为编辑 AGSL Plan 命中降采样次数，`缩`为实际创建缩放 Bitmap 次数（静态壁纸应接近源缓冲数，而非每帧）。
   - `编帧N/均Xms/卡J/峰Mms`：仅编辑激活且 `qsScrollBusy` 的帧间隔；`编绘N次/Xms/峰Yus`：仅 `plan.editSampled=true` 的 `GlassGpu.draw` 提交耗时；`编失效K`：编辑滚动失效循环中对 `addPanelTiles` 发起的 invalidate 次数。
   - 全局 `滚帧/玻绘/偏全/编玻包/原生` 等旧字段保留，便于与 dev-1183 对照；本版未改可见性阈值、迟滞、滚动失效频率、原生模糊半径、颜色、交互与恢复链。

3) **构建交付**：`BuildTag.DIAG_BUILD="dev-1184"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1184.apk`，1850783 字节，sha256 `d86130546439dce980eb4e2fa7b63f10af3d134217fa83411c2652c1a626da48`，v2/v3 通过，DEX 含 `dev-1184`/`obtainEditQuarterFrame`/`editSampleDrawCnt`/`contentVersion`/`EDIT_SAMPLE_RATIO`。

4) **复测与后续判据**：覆盖安装重启 SystemUI → 进编辑/添加页连续上下滑动并停留 1 秒 → 不退出编辑也可先复制自检，或退出后立即导出。重点对比 `编帧均/卡/峰`、`编绘峰`、`编失效`、`编采样 用/缩`：
   - 若 `缩` 随滚动持续高速增长，说明源帧/版本在变化或缓存未命中，需改为复用输出缓冲或直接降低抓帧/共享分辨率；
   - 若 `编帧` 仍高而 `编绘` 很低，瓶颈更可能在 View 布局、背景替换、系统模糊 RenderThread/SurfaceFlinger，下一试验应单独减少编辑可见块的双层绘制或失效范围；
   - 若 25% 明显改善且观感可接受，再讨论是否把精度档做成编辑期临时策略；若折射发糊/错位或无收益，回退本变量，不进入正式口径。dev-1170～dev-1184 与规格 §19.324～§19.338 均未 commit/tag/push。

---

## §19.339 dev-1185 退出编辑后首屏磁贴恢复修复 + 编辑分段耗时探针

日期：2026-12-27 07:20（用户 dev-1184 真机反馈：「退出编辑后第一页会有磁贴没有折射效果」，并追问主要开销）

**dev-1184 07:07 自检结论**：`编采样=25% 1499x3333->374x833 用8542/缩1`，降采样缓存未每帧重建；`编帧453/均32ms/卡222/峰492ms`、`编绘8542次/165ms/峰2896us`（Java 提交均约 19us）、`编失效7919`；全局 `QS耗=探44次/2087ms/均47ms/最大84ms`、`穿1217帧/9ms`、`光感22310`、`编玻包260/释121/原生77`。纹理精度不是已测主瓶颈；全树探针尖峰、多块 AGSL/Qyin/系统模糊合成与背景重绑仍是主要嫌疑。导出时 QS 已收起，缺少退出瞬间活动/释放磁贴迁移计数。

1) **退出恢复状态漏洞修复**：
   - 新增 `editReleasedSaved: LinkedHashMap<View,EditTileSaved>`。dev-1183 的 `releaseEditGlassTile()` 为滚动性能移除活动记账后，若 `st.bg` 是 `MediaGlassDrawable`，同时把该块暂存到释放表；再次滚入并成功重建组合层时移除暂存。
   - `restoreAddPanelTiles()` 退出时分别统计并处理：当前活动组合块 `editExitActiveCnt`、滚动释放暂存块 `editExitParkedCnt`、成功迁回主 QS 目标数 `editExitMigratedCnt`。活动块仍立即装回 `st.bg`；释放块不强行覆盖可能已被系统重绑的当前背景，只在 attached 且为主 QS tile/同类 item 时重新登记 `qsTileSaved/qsTileTargets`，由下一帧 `applyQsTrans()` 按当前底重新包 AGSL。
   - `restoreQsTrans()`、QS 不可见/功能关闭/`clearAllQsState()` 的清理条件均纳入 `editReleasedSaved`，避免禁用、窗口销毁或 SystemUI 换根后泄漏暂存。
2) **退出后四拍定向补包**：新增 `editExitRecoveryRunnable`，在退出恢复后 0/120/300/600ms 执行 `recoverQsAfterEditExit(step)`；仅遍历 `qsTileTargets` 并调用既有 `wrapQsTile`，随后走 `sweepQsVisibleTiles` 定向子树扫描，不做 9000 节点全树 BFS。600ms 末拍若仍发现可见标准 `SquareQSTileViewImpl` 等停在非 `MediaGlassDrawable` 浅底，记录最多 5 条 `退漏[类名:资源名 尺寸=Drawable]`，并只补一次 `probeQsNow()`。`clearAllQsState()` 移除回调。
3) **编辑分段耗时**：每次进入编辑清零，自检新增：
   - `编退=活N/停N/迁N/补N`：活动块、释放暂存块、迁移目标数、退出恢复直接补包数。
   - `编耗=扫N次Xms/峰Y 底N次Xms/峰Y 糊Xms/峰Y 光Xms/峰Yus`：分别覆盖 `sweepEditVisibleTiles` 定向 BFS、组合背景 `setBackground+invalidate`、原生模糊获取/参数下发、编辑态 Qyin `drawCoat`。AGSL GPU 实际光栅与系统模糊 SurfaceFlinger 成本仍不在 Java 计时内，需后续 Perfetto/图层探针确认。
4) **不变项**：dev-1184 的编辑期 25% AGSL 输入试验保留（退出清缓存恢复），系统磨砂半径/颜色、可见性迟滞、滚动节流、主 QS 横滑、滑块/通知/详情链路均不改；未 commit/tag/push。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1185"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1185.apk`，1854879 字节，sha256 `232442984360c21cecfc0d6d69edefa0eb1019f3fc4c17472369dad05b6c482f`，v2/v3 通过，DEX 含 `dev-1185`/`editReleasedSaved`/`recoverQsAfterEditExit`/`editExitRecoveryRunnable`/`editMissingInfo`。
6) **复测**：覆盖安装重启 SystemUI → 进编辑页上下滑动（刻意让首屏块释放/回收）→ 点完成退出 → 停留首屏并左右翻页，确认小磁贴是否全部恢复折射；导出自检看 `编退` 的停/迁/补是否非 0、`退漏` 是否仍有类名，以及 `编耗` 中哪一段峰值最高。若 600ms 后仍漏，按 `退漏` 类名继续补候选/恢复路径。

---

## §19.340 dev-1186 退出编辑首屏恢复窗口延长 + 布局帧定向补树 + 退态诊断

日期：2026-12-27（用户在 dev-1185 07:41 自检后确认：「退出编辑后第一页仍有磁贴没有折射效果」，并询问「全局 QS 全树探针是谁的」）

**日志边界**：dev-1185 07:41:59 自检为 `编帧1121/均12ms/卡41/峰468ms`、`编绘15786次/120ms/峰1678us`、`编失效13761`、`编耗=扫151次723ms/峰11 底1ms 糊4ms 光44ms/峰71us`；全局 `QS耗=探88次/2448ms/均28ms/最大61ms`。`QS耗` 统计的是 `probeQsNow()→probeQs(force=true)` 老全树 BFS（上限 9000 节点），触发源为 QS 可见/根切换立即探针、RootWatch 换根、长按详情连拍/巡检、退出末拍发现漏块后的补探针；不是编辑定向扫描 `sweepEditVisibleTiles` 或主 QS 小范围 `sweepQsVisibleTiles`。现有计数未拆分探针原因，本版不扩大范围新增该计数。导出时 QS 已收起且最近触摸落在锁屏区域，因此末尾系统换底不能单独作为退出漏玻璃证据；但用户已肉眼确认展开第一页仍漏。

1) **恢复节拍改为真实时间轴**：`editExitRecoveryDelays=[0,120,300,600,900,1400]ms`，Runnable 按相邻时间差 postDelayed，避免旧实现把下一拍间隔数组误当成累计时间。恢复窗口 `editExitUntilAt=退出后1500ms`；固定拍仍只处理已登记 `qsTileTargets` 并调用 `sweepQsVisibleTiles()`。
2) **布局/preDraw 合并补偿**：退出窗口内复用既有 QS `OnPreDrawListener`，按至少 120ms 合并触发一次 `editExitLayoutRunnable`，覆盖 Flyme 在退出动画/RecyclerView/ViewPager rebind 后晚于 600ms 才换出新背景或新 View 实例的情况；不新增常驻布局监听，1500ms 后自动停止。
3) **可见 QS 子树限量补包**：新增 `recoverVisibleQsTree()`，优先从 `qsGridAnchor`，否则从当前 `qsRootCached/qsShadeRootCached` 遍历，深度 ≤10、节点 ≤420、子节点 ≤24、最多补 80 块；仅处理 attached/shown、尺寸 ≥120、露出 >5%、背景为非 `MediaGlassDrawable` 浅色/Ripple/SmoothCorner 等既有可包装 Drawable 的标准 tile。仍复用 `wrapQsTile()`，不使用编辑候选放宽规则，不扫描编辑容器，不改玻璃色、圆角、系统模糊、AGSL 着色和蓝条口径。
4) **停止条件与状态字段**：重新进入编辑、QS 不可见、锁屏/收面板、根销毁或总开关停用时取消退出恢复；过渡动画中 `qsExpandedCached=false` 时只补已登记/可见树，不做“末拍漏块”结论。自检 `编退` 扩展为 `活/停/迁/补/树/布`：`补`为已登记目标直接补包数，`树`为可见子树补包数，`布`为布局合并触发次数；新增 `退态[展/过渡/收/锁/进编/清根/完成/末漏N...]`。末拍仅在 QS 仍展开时生成 `退漏`，并补充可见百分比与直接父容器类名；收起/锁屏不再伪装成展开漏块。
5) **不变项**：保留 dev-1184 编辑期 25% AGSL 输入采样与退出清缓存、dev-1185 释放暂存/迁移记账、系统磨砂与 AGSL 组合、主 QS 横滑、通知、滑块、详情卡、壁纸原尺寸等全部既有口径；编辑空闲扫描降频与全局探针原因计数未混入本版。dev-1170～dev-1186 与规格 §19.324～§19.340 均未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1186"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1186.apk`，1854879 字节，sha256 `d2f46f1d13e8c7d4fe6422d00cd98cb1b0559d1e2122d480f1d6b91badd5429b`，v2/v3 通过，DEX 含 `dev-1186`/`recoverVisibleQsTree`/`maybeKickEditExitLayoutRecovery`/`editExitTreeWrapCnt`/`editExitLayoutKickCnt`/`退态`。
7) **复测**：覆盖安装重启 SystemUI → 进编辑页上下滑动并刻意让首屏块回收 → 点完成后停留主 QS 第一页 2 秒，观察是否还有原生浅底/Ripple 块；再左右翻页并重复一次退出。回传自检重点看 `编退` 的 `补/树/布`、`退态` 是否为 `展/完成` 或 `展/末漏N`，以及 `退漏` 中的父容器和可见比例。若 1400ms 后仍由系统再次换底，再按背景 setter 时间线做退出后短时“系统换底钩子优先回包”，不继续延长全树扫描。

---

## §19.341 dev-1187 退出恢复锚点纠偏 + 末拍直接补包/复验 + 包装拒绝原因

日期：2026-12-27（用户在 dev-1186 07:55 自检后回复「开始」，确认继续修复退出编辑第一页漏玻璃）

**dev-1186 07:55 自检依据**：`编退=活20/停53/迁72/补0/树20/布5`、`退态[末漏5]`；`退漏` 仍含 `ConnectivityQSTileViewImpl 430x429 f=72 p=LinearLayout=RippleDrawable` 与多个 `SquareQSTileViewImpl 193x193 f=100 p=UnifiedQSTileView=CustomSmoothCornerDrawable`。编辑段 `编帧1368/均19ms/卡141/峰493ms`、`编绘23476次/271ms`、`编失效22756`、`编耗=扫221次1720ms/峰17`；全局 `QS耗=探50次/1822ms/峰72ms`。日志末尾大批量 `MediaGlass→系统底` 伴随锁屏/通知面板收起与桌面转场，不能作为展开第一页结论；但 `退态=末漏5` 是在展开判定下记录。`补0` 与 `树20` 同时出现，说明旧已登记 View 不是主要漏点，退出后新 rebind/新实例或恢复树根选择更可疑。编辑页与主 QS 复用 `SquareQSTileView`/`UnifiedQSTileView` 等同名节点，`qsGridAnchor` 可能缓存到编辑子树，导致 dev-1186 限量树扫描未覆盖主 QS `ViewPager2/RecyclerView`。

1) **退出时废弃编辑期网格锚点**：`restoreAddPanelTiles()` 完成编辑状态清理时立即 `qsGridAnchor=null`，并保留 `qsNeedProbe=true`；退出恢复不再把编辑期选中的最可见 tile/布局当作主 QS 树根。新探针完成后再重建主 QS 锚点。
2) **主 QS 恢复根改为父链列表容器**：新增 `isEditContainerAncestor(v)` 与 `mainQsRecoveryRoots()`。优先从仍可见的 `qsTileTargets` 向上最多 6 层找 `childCount>=4` 或类名/资源名含 `ViewPager`、`RecyclerView`、`UnifiedTile`、`PagedUnified`、`tile_layout` 的主 QS 列表容器；其次才使用非编辑祖先的 `qsGridAnchor`、`qsRootCached`、`qsShadeRootCached`。最多 3 个根、共享去重集合与 420 节点总预算，仍不做 9000 节点全树 BFS，也不进入 `edit_container/mz_qs_customize/tile_edit_scroll`。
3) **末拍发现即包裹，不再只记录后等探针**：1800ms 最后复验扫描中，对满足既有可见 tile/浅底条件的节点直接调用 `wrapQsTile()`；成功数计入 `editExitFinalWrapCnt`（自检 `末N`）。只有包裹失败的节点进入 `退漏`，并追加 `拒=原因`，原因由 `qsWrapRejectReason()` 按当前门控生成：`已包/编辑态/自身钩/编辑自身钩/尺寸/低可见/非tile/底不符/非编辑候选/创建或设置失败`。失败后仍保留一次 `probeQsNow()` 兜底。
4) **恢复节拍与复验计数**：固定节拍调整为 `0/120/300/600/900/1400/1500/1800ms`，恢复窗口 2000ms；1400ms 之后的定时/布局补偿包裹计入 `editExitVerifyWrapCnt`（自检 `验N`）。所有 `退态` 增加相对退出起点的时间戳，如 `展/定5@1400ms`、`展/布@1520ms`、`末漏N@1800ms/补K`、`末补K@1800ms`、`完成@1800ms`、`过渡/末拍@1800ms`、`锁/收@...`、`清根`、`进编`。QS 收起/锁屏只更新状态，不清空已记录的展开末漏详情，避免收起转场覆盖退出瞬间证据。
5) **诊断格式**：`编退` 扩展为 `活/停/迁/补/树/布/末/验`；`退漏` 最多 5 条、每条最多约 420 字符，包含类名、资源名、尺寸、可见百分比、直接父容器、当前 Drawable 与拒绝原因。
6) **不变项**：不改 AGSL 玻璃色/折射参数、dev-1184 编辑期 25% 采样、系统模糊半径与组合层、编辑可见性迟滞、主 QS 横滑、滑块、通知、详情卡、壁纸采样/保存尺寸；不新增全局探针原因计数，不做编辑空闲扫描降频，避免与退出恢复变量混合。dev-1170～dev-1187 与规格 §19.324～§19.341 均未 commit/tag/push。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1187"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1187.apk`，1858975 字节，sha256 `ed73584f5e7c6d07e36a82c31f75da23ec4f91f80f9d7a022957d6568a824140`，v2/v3 通过，DEX 含 `dev-1187`/`mainQsRecoveryRoots`/`qsWrapRejectReason`/`editExitFinalWrapCnt`/`editExitVerifyWrapCnt`/`拒=`。
8) **复测**：覆盖安装重启 SystemUI → 进编辑页上下滑动并让首屏块回收 → 完成退出后停留第一页至少 2 秒 → 左右翻页并重复一次。若仍有可见裸底，回传自检重点看 `末/验` 是否增长、`退态` 是否到 `末漏N@1800ms`，以及 `退漏` 末尾的 `拒=`：若为 `自身钩/编辑自身钩` 说明背景回调重入保护未释放；`非tile/底不符` 说明候选门控需按真实类名/背景放宽；`创建或设置失败` 则需继续抓 `MediaGlassDrawable` 构造或 `setBackground` 异常。

---

## §19.342 dev-1188 退出换底事件保护延长至 4s + setBackground 前后钩子归因

日期：2026-12-27（用户在 dev-1187 08:07 自检分析后回复「开始」，批准事件级补包与拒绝原因诊断）

**dev-1187 08:07 自检依据**：`编退=活20/停77/迁52/补0/树22/布7/末8/验0`、`退态[末补8@1950ms]`，无 `退漏` 与 `拒=`。动画史显示以最后触摸 `08:07:40.643` 为基准，约 `+1424ms` 出现一大批 `MediaGlassDrawable -> RippleDrawable/CustomSmoothCornerDrawable`，`+1564/+1798ms` 仅少量反向包回，末拍约 `+1950ms` 直接补 8 块；`+3243/+3795ms` 的后续换底接近 QS 收起/转场且导出时 `展=否`，不能作为停留第一页仍漏玻璃的证据。编辑段 `编帧712/均14ms/卡50/峰434ms`、`编绘8799次/105ms`、`编失效8207`、`编耗=扫109次687ms/峰13`；全局 `QS耗=探33次/1107ms/最大62ms`。25% 采样仅 `缩1`，静态壁纸纹理面积不是反复缩放瓶颈。

1) **区分定时恢复窗与事件保护窗**：`editExitRecoveryDelays` 与 preDraw 合并扫描仍在约 2000ms 内收口，避免定时树扫无限延长；新增 `editExitHookUntilAt`，退出编辑后 setBackground 事件归因/即时补包保护保留 **4000ms**。QS 不可见、锁屏、重新进入编辑、根销毁、功能停用或 `clearAllQsState()` 时立即结束事件窗并清空待判定集合；定时窗口自然结束不提前关闭事件窗。
2) **setBackground 前后成对判定**：`installTileBackgroundHooks()` 从仅 after 改为 before+after。新增 `onTileBackgroundChanging(v,newBg)`，仅在事件窗、非自身重入且旧背景为 `MediaGlassDrawable`、新背景不是玻璃时，记为一次系统延迟换底并加入 `editExitMediaReplacePending`。after 钩子 `onTileBackgroundChanged()` 对该事件统计最终结果，不改变普通 QS/编辑态原有包裹顺序。
3) **事件级结果与拒绝分类**：新增 `退钩=换N/成N/败N` 与 `退因[原因N/...]`。原因覆盖 `自身钩`、`功能关`、`编辑态`、`未知类`、`尺寸WxH`、`已是玻璃`、`空底非tile`，以及 `wrapQsTile()` 失败时复用的 `qsWrapRejectReason()`（如 `非tile`、`底不符:...`、`创建或设置失败`）。普通非退出期背景回调不增加这些计数。
4) **限量调用栈**：事件窗内前 4 次、同类时间间隔至少 500ms 的 `MediaGlass -> 系统底`，通过 `traceUsefulStack()` 记录 `退栈[...]` 并写入关键事件环 `退换 ...`，用于确认调用来自 Flyme 编辑动画结束、QS ViewPager/RecyclerView rebind，还是 QS 关闭恢复。栈文本最多保留约 420 字符，不做高频堆栈采集。
5) **即时补包行为**：事件窗内主 QS 已知 tile 或命中既有类名/节点门控的 View 被系统换底后，仍直接调用 `wrapQsTile()`；不新增全树 BFS、不放宽第三方候选、不改变可见性阈值、不拦截系统 setBackground 原方法，也不抑制 QS 关闭时的既有恢复逻辑。
6) **未改范围**：不改 AGSL 颜色/折射/厚度、dev-1184 编辑期 25% 采样、系统模糊组合、编辑滚动释放迟滞、主 QS 横滑、亮度/音量条、通知/详情/壁纸口径；不做全局探针原因计数、空闲扫描降频或 Qyin A/B，避免与本版退出恢复变量混合。dev-1170～dev-1188 与规格 §19.324～§19.342 均未 commit/tag/push。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1188"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1188.apk`，1858975 字节，sha256 `d4ec373179abb13bff0f7bd2adc2c71d8cf8b4482256e51376e0fce29ee12282`，v2/v3 通过，DEX 固定字符串校验含 `dev-1188`/`editExitHookUntilAt`/`onTileBackgroundChanging`/`退钩=`/`退因[`/`退栈[`。
8) **复测**：覆盖安装并重启 SystemUI → 进编辑页滑动/等待后完成退出，停留第一页至少 4 秒，再左右翻页并重复一次。若仍有白块或玻璃闪断，回传自检中的 `退钩`、`退因`、`退态`、`退漏`、`退栈` 与 `编退`：`换` 高但 `成=0` 时按 `退因` 定位门控；`成>0` 但视觉仍闪说明系统在补包前存在可见帧或同层 Ripple 未被替换；4 秒后 QS 收起阶段的换底不计为展开第一页故障。

---

## §19.343 dev-1189 主 QS 可见页裸白磁贴保护 + 内层浅底宿主优先 + 玻璃绘制/裸块诊断

日期：2026-12-27（dev-1188 09:06 自检与主 QS 第二页截图显示极暗/计算器/隐身模式三块白底，其余 29 块为玻璃；用户回复「开始」批准六项清单）

**dev-1188 09:06 自检与截图依据**：截图为主 QS **第二页**（第二分页点高亮），三块 193 级方格呈原生白底，其余磁贴折射横向连续；`白树探` 中的 3 个负 x（@-992/-518）命中为屏幕左侧外第一页大卡，不是截图三块。日志 `编玻包0/释0`，导出时 `展=否`、`透=关`，且导出前 `09:06:33.246` 附近有大量 `MediaGlassDrawable -> CustomSmoothCornerDrawable/RippleDrawable`，说明本次收起/清理或候选刷新可能将可见磁贴还原。源码审查确认：`probeQs()` 用 `selectQsCards` 结果替换 `qsTileTargets` 后，把不在新目标列表里的 `qsTileSaved` 条目直接 `background = orig` 还原并 iterator 删除，未加 `tileBgSelf`，可能同步触发 after 钩子重包后又 `it.remove()`，形成“已画玻璃但无 qsTileSaved 凭据”的孤儿；`onTileBackgroundChanged` 与 `sweepQsVisibleTiles` 又只认 `isQsTileClassName` 类名，若白底画在内部普通 ViewGroup 上则漏包。另 `媒体卡=0(无候选)` 分支隐藏 `mediaPainted/mediaFallback`，无法从自检区分“没包上”与“包上但 drawMedia 回退原白底”。

1) **探针刷新不再拆仍在屏可见玻璃**：`probeQs()` 合并目标时优先保留当前 `visibleFraction >= 0.02f` 且仍可见的已登记旧目标（`mergedTiles` 总上限 120，`selectQsCards` 上限 96），避免排序/去重或页切换导致在屏目标掉出名单。清理 `qsTileSaved` 时只处理不在最终目标列表中、且已 detach、不可见或 `visibleFraction < 0.01f` 的旧条目；仍在屏可见的玻璃目标继续保留在目标列表，绝不因探针刷新主动还原白底。对目标列表中已有 `MediaGlassDrawable` 但缺 `qsTileSaved` 凭据的孤儿，用 `bg.orig` 回填凭据，保证收起/恢复可正常还原。
2) **恢复重入与记账删除修复**：探针清理恢复旧底前先 `tileBgSelf.add(key)`，在 `try/finally` 中执行 `setBackground` 和 `invalidate()` 并移除 `tileBgSelf`；先对 `HashMap(qsTileSaved)` 快照遍历收集 `removeKeys`，循环结束后统一 `qsTileSaved.remove(k)`，不再在 `Iterator` 遍历过程中触发回调重插后调用 `it.remove()`。
3) **优先包裹真正画浅白底的层**：
   - 新增 `hasSolidLightBg()`（排除 RippleDrawable 这种 opacity 报半透明但视觉透明的外包装；ColorDrawable 要求 alpha ≥ 0x20）与 `hasCoveringLightDescendant()`（最多 28 节点/深 3 层，找面积比 ≥0.72、非 Ripple/非图标文字的可见浅底内层）。
   - `selectQsCards()` 排序改为：可见面积（>0.05 优先）→ `hasSolidLightBg` → `isQsTileNode` → `hasVisibleLightBg` → 面积；透明外层 `isQsTileNode` 若存在覆盖 ≥72% 的浅白内层则从候选中让位。`wrapQsTile()` 对透明外层磁贴增加同样保护，不再只包透明壳而让内层白底盖在上面。
   - 新增非 `*QSTileView*` 类名浅底候选 `isMainQsCoverCandidate(v,d)`：宽/高 ≥120、宽 ≤48% 屏宽、高 ≤26% 屏高、非 TextView/ImageView/Button/CompoundButton、类名/资源名排除滑块/指示器/图标/文字标签/按钮/开关/减号/footer、非多磁贴直接父容器、纯不可点击 ColorDrawable 不收；`setBackground` after 钩子与补扫共用此判定。
4) **补扫对齐当前可见页且剪枝已玻璃子树**：`sweepQsVisibleTiles()` 维持 120ms 节流，改为只从当前 `visibleFraction > 0.05f` 的可见磁贴向上最多 8 层挑选 `UnifiedTileLayout`/`PagedUnified`/`RecyclerView`（优先级 4）、`ViewPager`（3）、`childCount>=4`（2）容器，去嵌套后最多 3 个根，统一单队列 BFS（总预算 480 节点、深度 ≤9）。遇到已是 `MediaGlassDrawable` 或本次包裹成功的节点直接剪枝，不再遍历其内部图标/文字子树；不再因 `containers` 来自第一页前几个容器而只扫第一页。
5) **补全自检诊断**：
   - 主 summary 无条件输出 `玻画成${mediaPainted}/退${mediaFallback}/拒${qsGlassDrawRejectCnt}`（不受 `mediaWraps` 候选数限制），并在 `drawMedia()` 对 QS 相关宿主门控（`gate shade/lens/classic`）、尺寸、不可见、`gpu`、`plan` 与 `draw` 返回 false 时计数并记录最近一次 `玻画末[类名 原因 宽x高]`。
   - 新增 `主裸[...]`（仅 `qsExpandedCached && !globalEdit` 且非空时输出，收起后不显示陈旧记录）：在 `probeQs` 中从候选与目标集合里筛 attached、`isShown`、宽/高 ≥120、`visibleFraction > 0.2f`、当前背景非 `MediaGlassDrawable` 且为磁贴或浅底候选的节点，最多 4 条，每条含类名、资源名、尺寸、可见百分比、直接父容器类名与 `bgDesc`，总长限 420 字符。负 x 屏外第一页块不会再混入。
6) **不变项**：保留 dev-1188 退出 4 秒事件保护窗及 `退钩/退因/退栈`；不改壁纸来源、玻璃颜色/厚度/折射率、dev-1184 编辑期 25% 采样、系统 `BackgroundBlurDrawable` 磨砂、滑块 4 蓝条带、通知与详情口径；不做全树扫描，不混入性能探针降频或 Qyin A/B。dev-1170～dev-1189 与规格 §19.324～§19.343 均未 commit/tag/push。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1189"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1189.apk`，1863071 字节，sha256 `37c2c6ae4b8a13c9c34d7106074fc7a908465df5ad333458e25491a8f18e3829`，v2/v3 通过，DEX 固定字符串校验含 `dev-1189`/`主裸[`/`玻画成`/`未知类非浅底候选`/`isMainQsCoverCandidate`。
8) **复测**：覆盖安装并重启 SystemUI → 直接下拉主 QS 左右翻到第二页，停留展开状态至少 2 秒后截图并在展开状态导出宿主自检；再看退出编辑后的第一页和翻页中途。若仍有白块，优先对比：`主裸` 非空说明该 View 未被包（按其类名/资源名/父容器/bg 调候选）；`主裸` 为空且白块仍在，而 `玻画末` 出现 `gate`/`plan`/`gpu`/`draw`，说明玻璃已包裹但绘制回退，下一步按对应原因处理绘制门控或壁纸帧。

---

## §19.344 dev-1190 编辑/上划遮蔽期系统模糊影子即时隐藏 + 祖先 alpha/裁剪/收起诊断

日期：2026-12-27（用户在 dev-1189 编辑页截图上澄清：「这个是上划QS磁贴，应该是被遮蔽看不见的磁贴，但现在有系统模糊影子」，并回复「开始」批准遮蔽/模糊影子专项）

**问题边界**：截图黄圈内为编辑/上划过程中仍附着在窗口上的浅白圆角磁贴，内部残留深色图标/内容的模糊采样影子；左上“快照按钮”等仍处于可见区域的磁贴玻璃相对完整，下方添加列表也有正常玻璃块。该现象不是 dev-1189 主 QS 第二页停留时的三块白底，也不能按“编辑页候选漏包”处理。源码层面，`isEditGlassHardVisible()` 只检查 View 自身 attached/shown/visibility/alpha 和尺寸，`visibleFraction()` 只反映几何裁剪/位移，不沿父链累计 alpha，也不识别 QS 根收起位移；`editScrollTouching()` 还会在最近触摸后 450ms 内保留已激活编辑玻璃。Flyme 上划收起、父容器淡出或边缘遮罩期间，View 可能仍 attached 且几何面积较大，但系统 `BackgroundBlurDrawable` 模糊层未跟随父级 RenderNode 淡出，从而留下独立灰影。

1) **新增编辑遮蔽判定（仅编辑组合层）**：新增 `editAncestorAlpha()` 与 `editMaskReason()`，从磁贴向上最多 14 层累计 `alpha`，并结合自身可见性、`visibleFraction()`、QS 根透明度/纵向位移和 `qsExpandedCached` 收起过渡态，输出 `祖a`、`裁`、`收a`、`收移`、`收态`、`隐` 原因。该判定只用于 QS 编辑页 `EditAgslOverBlurDrawable + BackgroundBlurDrawable` 组合层，不改全局 `parentVisible()`，避免影响通知、普通 AGSL 胶囊和详情卡既有淡入淡出。
2) **遮蔽时隐藏模糊但不立即还原系统底**：新增 `editMaskedTiles`、`applyEditTileMask()`、`clearEditTileMask()`、`syncEditTileMask()` 与 `resetEditSavedAlpha()`。命中遮蔽条件时将组合 Drawable、系统模糊子层和缓存 native blur 的 alpha 置 0，并 `setVisible(false,false)` 暂停模糊层；保留 `addPanelSaved` 状态和原始背景，不提前 `setBackground(raw)` 打断系统上划/收起动画。遮蔽解除后恢复 alpha 与 blur 可见性；释放、停滚回收或退出编辑前统一把 composite、native blur、玻璃 Drawable 和 raw Drawable alpha 恢复为 255，防止 `MediaGlassDrawable` 向原始系统 Drawable 写入的 0 alpha 被带到还原后的背景。
3) **滚动与收起时序**：`sweepEditVisibleTiles()` 每 120ms 先处理既有硬不可见/停滚释放，再处理遮蔽隐藏；普通编辑滚动仍保留 dev-1183 的触摸后 450ms 迟滞，不改变停滚释放阈值。上划收起、祖先淡出或根位移命中时无需等待 450ms，下一扫描周期即隐藏模糊影子；随后若 detach、硬不可见、停滚低于既有退出阈值或退出编辑，仍走原 `releaseEditGlassTile()` / `restoreAddPanelTiles()` 释放与回迁路径。`markEditGlassTile()` 新建或复用组合 Drawable 后立即同步一次遮蔽状态，避免新建块在收起动画首帧闪模糊。
4) **自检诊断**：编辑 summary 新增 `编遮=藏N/显N/祖N/裁N/收N/隐N`，分别统计进入/解除隐藏次数与最近一次扫描中祖先 alpha、几何裁剪、QS 收起、硬隐藏原因的活动块数；最多 4 条 `编影[...]`，每条包含类名、资源名、尺寸、可见百分比、祖先累计 alpha、QS 根 alpha/translationY、遮蔽原因和当前背景类型，总长约 420 字符。进入编辑计数重置与退出编辑恢复均会清空当前遮蔽集合/瞬时计数；累计 `藏/显` 保留到本次编辑性能计数重置。
5) **不变项**：不改 dev-1189 主 QS 候选合并、内层浅底让位、`主裸`/`玻画末` 诊断和退出 4 秒换底保护；不改 dev-1184 编辑期 25% 采样、系统模糊半径/颜色、AGSL 玻璃色/厚度/折射率、滑块蓝条、通知、详情、媒体卡和壁纸采样口径；不做全树扫描、不拦截系统触摸/长按/转场，也不直接抑制 QS 原生 Ripple。早先讨论过的“dev-1189 内层候选逻辑隔离出编辑态”和“编辑失效来源细分”未包含在本版授权范围。dev-1170～dev-1190 与规格 §19.324～§19.344 均未 commit/tag/push。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1190"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1190.apk`，1863071 字节，sha256 `2c33cf21d81db0801ffb62289e8e271337003d14b72dca591f55a5f6664dc0e4`，v2/v3 通过，DEX 固定字符串校验含 `dev-1190`、`编遮=`、`编影[`、`editMaskReason`、`收移`。
7) **复测**：覆盖安装并重启 SystemUI → 进入 QS 编辑页，按住磁贴列表上划/下划并在边缘淡出、回收和收起动画过程中停留观察；再从编辑态直接上划关闭 QS。重点确认应被父容器/收起动画遮蔽的块不再残留灰色模糊图标影，正常停留页的 AGSL+系统磨砂质感不变。展开编辑状态导出宿主自检，若仍有影子，回传 `编遮` 与 `编影`：若 `祖/裁/收` 均为 0，说明 Flyme 使用未反映到祖先 alpha/几何/根位移的渐变遮罩或独立模糊图层，需要下一步按遮罩 View 层级或 `BackgroundBlurDrawable` 图层可见性继续只读定位；若计数增长但视觉仍在，说明系统模糊层未响应 Drawable alpha/setVisible，需要改为在动画期临时摘除/替换 native blur 层并在退出时恢复。

---

## §19.345 dev-1191 收起后诊断冻结 + 编辑覆盖面板识别 + 组合层强跳绘

日期：2026-12-27（用户补充真机导出限制：「只有收起通知中心或控制中心才能点到诊断」，随后回复「开始」批准 dev-1191 五项方案）

**诊断约束**：QS/编辑页展开时无法点击宿主诊断入口，用户只能先收起通知中心或控制中心再导出。dev-1190 11:54:14 日志导出时 `展=否`、`添面板=0(编0/开0)`，瞬时 `祖/裁/收/隐` 已在退出恢复时清零；仅保留的 `编影` 是 `f=0` 回收块，无法还原黄圈内仍有较大面积的遮蔽瞬间。因此本版不再要求“展开状态导出”，改为在模块内累计原因、冻结收起前高面积样本和短时间线。

1) **遮蔽原因累计计数**：`编遮` 从 dev-1190 的“进入/解除隐藏次数 + 最后一轮瞬时分类”改为 `藏N/显N/裁N/祖N/收N/板N/隐N`。分类计数只在 View 首次进入隐藏态时增加，退出编辑/收起 QS 不清零；只有下一次进入编辑页、`resetEditPerfCounters()` 时重置。新增 `editMaskReasonByView` 保存每个被隐藏块的当前原因，释放或解除时可写入短时间线。
2) **高面积现场冻结**：新增 `编影末[...]`，只冻结 `visibleFraction > 0.2` 且原因为覆盖面板、QS 收起或祖先淡出的磁贴；每条包含类名、资源名、屏幕坐标、尺寸、可见比例、祖先累计 alpha、最近滚动容器 `scrollY`、QS 根 alpha/translationY、原因和背景类型，若命中覆盖层则追加 `盖[类名:资源名 尺寸@坐标 alpha bg]`。`f=0` 的普通回收块仍写入较短的 `编影[...]`，但不会覆盖高面积冻结样本；退出编辑恢复也不清空 `编影末`，保证收起后导出仍可读取上一轮现场。
3) **限量前景覆盖面板识别**：新增 `buildEditCoverLayers()`、`findEditCover()`、`drawOrderAbove()` 与 `isAncestorOf()`。每轮 120ms 编辑扫描仅在存在可见比例 >0.2 的活动磁贴时，从 `editAnchors` 向上找到的 `qs_customize/edit_container/tile_edit_scroll` 根及 QS 根中最多取 2 棵树，单树 BFS ≤260 节点、深度 ≤8、子节点 ≤32，收集宽 ≥55% 屏宽、高 ≥100、alpha ≥0.5 且像面板/容器/遮罩/渐变层的大 View。对高面积磁贴要求覆盖面积 ≥72%，排除磁贴自身祖先/后代，并通过 elevation 或共同父容器子 View 绘制顺序判断覆盖层位于磁贴之后；命中原因记为 `板`。该检测不做全树扫描、不注入触摸、不改变系统面板层级。
4) **遮蔽短时间线**：新增 `遮史[...]`，相对本次进入编辑的时间最多保留 12 条事件。普通 `裁` 低可见回收块不逐条记录，避免滚动时 300+ 条噪声；`祖/收/板` 与高面积裁剪的隐藏、解除、释放以及退出编辑汇总写入时间线，QS 收起同类事件至少节流 500ms。退出时记录 `退编 活N 停N 藏N`，与既有 `退态`、`退钩`、`退因` 对齐。
5) **组合 Drawable 强跳绘**：`EditAgslOverBlurDrawable` 新增 `forceHidden`。dev-1190 的 `setAlpha(0)` 与 `BackgroundBlurDrawable.setVisible(false,false)` 对 Flyme 特殊模糊层可能不生效；命中遮蔽时除原有 alpha/visible 处理外，将 `forceHidden=true`，使组合层 `draw()` 直接返回，不再绘制 native blur 与 AGSL glass。解除隐藏、释放或退出恢复时复位 `forceHidden=false` 并把 composite、native blur、玻璃 Drawable、raw Drawable alpha 恢复为 255，避免回迁主 QS 后原底透明。状态仍保留在 `addPanelSaved`，不提前还原系统白底打断动画。
6) **不变项**：不改 dev-1189 主 QS 候选合并、内层浅底让位、`主裸/玻画末` 与退出 4 秒换底保护；不改 dev-1184 编辑期 25% 采样、系统模糊半径/颜色、AGSL 玻璃色/厚度、滑块、通知、详情、媒体卡和壁纸口径；不拦截系统触摸/长按/转场，不做编辑树外全树扫描。覆盖面板判定是基于边界、alpha、Z 序和类名的启发式诊断/隐藏条件，若误判会通过 `板` 与 `盖[...]` 暴露并在下一版收紧。dev-1170～dev-1191 与规格 §19.324～§19.345 均未 commit/tag/push。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1191"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1191.apk`，1867167 字节，sha256 `3f4e3c6ff9b314241e3bd30c3ea5cd82d9e2547890fa31ede608f4e6224bc98c`，v2/v3 通过，DEX 固定字符串校验含 `dev-1191`、`编影末[`、`遮史[`、`buildEditCoverLayers`、`forceHidden`、`/板`。
8) **复测**：覆盖安装并重启 SystemUI → 进入编辑页复现上划/边缘淡出/添加面板覆盖/收起动画中的灰影 → 直接收起控制中心并导出诊断（无需在展开时点击诊断）。回传重点为 `编遮` 的 `板/收/祖/裁` 累计值、`编影末[...]` 中的 `盖[...]`、`sy`、坐标与 `遮史[...]`。若 `板` 增长且视觉消失，说明是前景面板/遮罩覆盖且系统模糊未跟随；若计数增长但灰影仍在，说明模糊来自被跳过的背景 Drawable 之外（如独立 Surface/RenderNode 模糊区域），下一步需按 `盖` 类名和 `RowBlurRegions` 下发区域做图层级摘除；若 `编影末` 为空且视觉仍在，说明问题块不是已登记的 `EditAgslOverBlurDrawable`，需转向编辑子 View 或独立模糊层探针。

## §19.346 dev-1192 编辑页玻璃质感跟随设定（测试 A）与灰影/漏包结构修正

日期：2026-12-27（用户先指出「系统级模糊是同时存在AGSL？不是按照设定选择」并选 A「磨砂档是中间系统模糊+四周AGSL组合，与现在的胶囊和通知卡一个样式设定」；中途两次「等等」后补充「统一按照胶囊设定走一套配置」「查看通知卡和控制中心」，最终拍板：「最终目标是B，先做测试A」）

**代码核对结论（四者口径对比）**：
- 通知卡磨砂：`beforeOnDraw` 不动原生 `mBackground`（Flyme 原生 `BackgroundBlurDrawable` 系统实时模糊），但 `patchBlurBackground` / `patchBlurDrawable`（§19.239）已把原生模糊颜色改为 `GlassStyle.liveTint`、半径改为 `GlassStyle.radiusDp`；`afterOnDraw` 只画 `draw(edgeOnly=true)` AGSL 四周边缘带 + `drawQyinCoat` 光感。透明/纹理时跳过原生 `onDraw` 画整面 AGSL。该路径额外受「通知中心玻璃皮肤」`shadeGlassSkin` 开关控制。
- 胶囊磨砂（live）：窗级 `setBlurRegions` 系统实时模糊（半径 `radiusDp`）+ `liveTint` 底色层 + 后置 `edgeOnly=true` AGSL 边缘带（`gpuParams`）+ 立体罩与 Qyin 光感；非磨砂为 `edgeOnly=false` 整面 AGSL。胶囊不看 `shadeGlassSkin`。
- 主 QS 磁贴/媒体卡/详情卡与 4 条亮度/音量滑块磨砂：走 `drawFrostedFace`（`GlassSnapshot.hostBlurFrame` 或模糊位图快照铺中心 + `liveTint`），不是系统实时模糊；且非磨砂 AGSL `plan.tint` 取 `snapshotTint`、磨砂取 `liveTint`。
- 编辑页 dev-1191：不论档位都挂 `BackgroundBlurDrawable`（半径强钳 16～24dp、tint 写死 `0x00000000`），组合层上层再调 `glass.draw`（磨砂时走 `drawFrostedFace` 把模糊快照中心盖在系统模糊上）。这解释了透明档为何仍有系统模糊，以及模糊层不随父容器 RenderNode alpha=0 隐没而留下灰影。

**最终目标 B（后续里程碑，本版不动主 QS/滑块）**：在测试 A 验证通过后，再把主 QS 磁贴、媒体卡、详情卡与 4 条亮度/音量滑块的磨砂也统一到「系统实时模糊（`radiusDp` + `liveTint`）+ `edgeOnly=true` AGSL + Qyin 光感」这一套胶囊/通知卡配置源（滑块蓝条只画边缘带的防叠色保护保留）。

**本轮测试 A 实施范围（仅编辑页 + 编辑包裹链，主 QS 非编辑态/滑块/通知/详情本体不动）**：

1) **材质严格跟随「玻璃质感」，磨砂对齐通知卡/胶囊配置源**：
   - `透明` 与 `纹理`（`GlassStyle.enabled=false`）：不创建、不挂载 `BackgroundBlurDrawable`；`EditAgslOverBlurDrawable` 以 `blur=null, frosted=false` 包裹 `MediaGlassDrawable`，`draw()` 只调 `glass.draw(canvas)` 走 `drawMedia` 的 `edgeOnly=false` 整面 AGSL（纹理档由 `rippleOn` 生效，编辑页仍沿用 dev-1184 的 25% 输入纹理采样）。
   - `磨砂`（`GlassStyle.enabled=true`）：`EditAgslOverBlurDrawable(blur, glass, frosted=true)` 先画下层系统 `BackgroundBlurDrawable`（`NativePanelBlur.apply` 的半径改为 `GlassStyle.radiusDp(ctx) * density`，去掉 16～24dp 强钳；颜色改为 `GlassStyle.liveTint(ctx)`，不再写死 `0x00000000`；圆角改取 `mediaRadius(v,w,h)` 使模糊圆角与上层 AGSL 圆角一致），再调新增 `drawEditFrostedRim(host, canvas)` 只画 `draw(..., edgeOnly=true)` 四周边缘带并补 `drawQyinCoat` 光感——不调用 `drawFrostedFace`，不铺模糊快照中心、不叠第二份模糊。若边缘带因透镜关闭/无帧画不出且 `blur` 存在，保留纯磨砂模糊兜底；仅当 `blur==null`（创建失败）时才回退 `glass.draw`。
   - 材质切换与换底自愈：`markEditGlassTile` 每次按 `GlassStyle.enabled(ctx)` 计算 `wantFrosted`；已跟踪块仅在 `st.frosted == wantFrosted && v.background === st.composite` 时走早退，否则重建组合层。`sweepEditVisibleTiles` 的已跟踪循环同样检查 `st.frosted != wantFrosted || v.background !== st.composite` 并立即重包，保证用户在编辑期间切档或系统把背景换回白底时立刻跟随/补包。
   - 编辑态 AGSL 门控：`drawMedia` 的 `shadeOn` 条件增加 `(qsEditMode && addPanelSaved.containsKey(host))` 放行，使编辑页玻璃与胶囊一样不额外依赖「通知中心玻璃皮肤（实验）」开关（仍受 `lensOn`、`classicGlass` 等门控）。主 QS 非编辑态 `drawMedia` 行为不变。
   - 自检新增 `编材[档名/磨N/纯N/新糊N/rDdp]`（每次编辑扫尾更新）：档名为 `GlassStyle.materialName(material)`，`磨N/纯N` 为当前编辑跟踪表中的磨砂/纯 AGSL 包数，`新糊N` 为本局编辑新创建的 `BackgroundBlurDrawable` 数（进编辑重置），`r` 为当前 `radiusDp`。透明档应看到 `磨0/纯N/新糊0`。
2) **禁止给祖先已淡出的主 QS 磁贴建编辑层**：`isEditGlassHardVisible` 加入 `editAncestorAlpha(v) > 0.05f`（乘完自身与最多 14 层祖先 alpha），祖先 alpha ≤0.05 立即释放已包层并恢复原底，不再只靠组合层 alpha/forceHidden 遮蔽；`probeQs` 收集 `editRawTiles` 时同步过滤 `editAncestorAlpha > 0.05`；`sweepEditVisibleTiles` BFS 遇到非根节点 `editAncestorAlpha <= 0.05` 时整棵分支跳过（既防误包，又把节点预算留给真实编辑块）。
3) **切断编辑块与主 QS 目标名单互污**：`probeQs` 的 `globalEdit` 分支只对 `editAllTiles` 调 `markEditGlassTile`，删除对 `freshAll` 和全部 `qsTileTargets` 的盲目编辑包裹；`wrapQsTile(v, cur, forceEditTile=true)` 不再写 `qsTileSaved[v]` 与 `qsTileTargets.add(v)`；`sweepQsVisibleTiles()` 开头 `if (qsEditMode) return`；`applyQsTrans()` 编辑态对主 QS `qsTileTargets` 直接 `continue`。
4) **撤掉 `板` 覆盖层误伤**：`buildEditCoverLayers()` 移除 `qsRootCached` 扫描根（根上限改为 3 棵编辑容器树）；候选层可见性改为 `editAncestorAlpha(v) >= 0.5f`（不再只看自身 `v.alpha`）；覆盖板资格收紧为「有非透明实底（非 null、非 `#00000000` ColorDrawable）」或类名/资源名明确含 `panel/sheet/scrim/mask`，去掉原先仅凭 `childCount >= 2`、类名含 `container`/`gradient`/`customize` 就把 `bg=null` 透明布局容器当覆盖板的 OR 条件。保留原有 ≥72% 相交、`drawOrderAbove` 与排除自身祖先/后代判断，保留祖 alpha/裁剪/收起隐藏、`forceHidden` 与累计 `编遮/编影末/遮史` 诊断（`editMaskCoverTotal` 字段名不变）。
5) **补齐编辑树内第三方快捷白块与重包**：
   - `isEditTileCandidate` 排除 `page_footer` / `footer_add` / `footeradd`（修掉 dev-1191 唯一记到的非 QS 候选 `qs_page_footer_add_tile 213x88` 误包）；对非 `isQsTileNode` 的 ViewGroup，若直接子 View 中可点击或命名含 `tile`/`qstileview` 的多于等于 2 个，判为多磁贴父容器而不作单块包裹，避免触发 `hasTrackedEditAncestor` 挡住整行内部磁贴。
   - 新增 `buildEditSweepRoots()`：从各 `editAnchors` 沿父链向上（不超过 shade 根、不越过 10 层）收拢到 `qscustomizer/qs_customize/edit_container/tile_edit` 专属容器根（最多 8 个根），替代原先直接以 `editAnchors`（可能是单个 `available_tile` 小节点）做 BFS 根导致漏扫兄弟行。
   - `sweepEditVisibleTiles` BFS 节点预算由 800 调到 1100、深度上限 16；候选条件改为对所有满足 `isEditTileCandidate && editGlassShouldBeActive && !hasTrackedEditAncestor` 的节点调 `markEditGlassTile`（由内部早退避免重复建层），已包好节点不再向其内部图标/文字/红减号继续下钻。配合第 1 点的 `v.background !== st.composite` 检查，解决 Flyme 把第 2～4 行第三方快捷块背景换回 `CustomSmoothCornerDrawable` 白底后无人重包的问题（真机 `动画史` 已证实系统存在 `MediaGlassDrawable → CustomSmoothCornerDrawable` 回写）。
6) **退出与滚动释放统一恢复「编辑前原背景」**：`EditTileSaved` 新增 `frosted: Boolean = false`，`bg` 字段在编辑玻璃路径统一存编辑包裹前的真实原背景 `origBg`（原先 `markEditGlassTile` 把新生成的 `glass` 塞进 `bg`，导致退出时把原本白底快捷块也装回 `MediaGlassDrawable` 并塞进 `qsTileTargets/qsTileSaved`）。现在 `releaseEditGlassTile` 与 `restoreAddPanelTiles` 均恢复 `st.bg ?: st.raw`：只有 `st.bg is MediaGlassDrawable`（编辑前就是主 QS 玻璃）才回写 `qsTileSaved[v] = st.raw` 并保留/补入 `qsTileTargets`；原本白底的恢复白底且对非 `isQsTileNode` 节点从 `qsTileTargets/qsTileSaved` 清除。释放后原底已是玻璃的节点直接保持玻璃，不再写入 `editReleasedSaved` 停车缓存。`resetEditSavedAlpha` 与 `forceHidden=false` 恢复逻辑保持不变。旧 `markAddPanelTile`/`restoreOneAddPanelTile` 路径（构造 `EditTileSaved(cur, raw)` 两参调用）字段顺序未变，编译兼容。
7) **不变项**：不改 dev-1189 主 QS 非编辑态候选合并/内层浅底让位/退出 4 秒换底保护；不改 dev-1184 编辑期 25% 采样（仅对 `addPanelSaved` 内编辑块生效）；不改主 QS 磁贴/详情/滑块磨砂的 `drawFrostedFace` 旧路径（留给目标 B）；不改玻璃颜色与 AGSL `gpuParams`、滑块蓝条、通知卡、详情、壁纸与「折射桌面壁纸」采样选择口径；不做全树高频扫描、不拦截系统触摸/长按/转场。dev-1170～dev-1192 与规格 §19.324～§19.346 均未 commit/tag/push。
8) **构建交付**：`BuildTag.DIAG_BUILD="dev-1192"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1192.apk`，1867167 字节，sha256 `8b67b07c3207e32ee6f83be3dd672879ef8d6b09229bff426347ca8599290cdd`，apksigner v2/v3 通过，DEX 固定字符串校验含 `dev-1192`、`编材[`、`drawEditFrostedRim`、`buildEditSweepRoots`、`footer_add`、`page_footer`、`/隐`。
9) **复测方法（遵守收起后才能点诊断的限制）**：覆盖安装并重启 SystemUI → 确认「玻璃质感」为透明 → 进入 QS 编辑页：①黄圈位置（祖先 alpha=0 的被淡出主 QS 磁贴）不再残留圆角模糊灰影；②带红减号的第 2～4 行第三方快捷磁贴（积分提现、拍照扫描、WPS 听记、AIGC、1688 等）与底部快捷块不再是大片白底；③上划/滚动编辑页观察遮挡与释放是否跟手。→ 再切到「磨砂」档进入编辑页看是否呈「中间实时磨砂 + 四周 AGSL 边缘折射 + Qyin 光感」且色调浓度与通知卡一致，再切回「透明」看磨砂是否立即拆除 → 收起控制中心后点诊断导出（无需在展开态导出）。诊断重点核对：`编材` 透明档为 `透明/磨0/纯N/新糊0` 且 `r` 等于当前模糊半径滑杆；`编遮` 中 `板` 不再大量跳涨；`编影末` 不再出现 `a=0.00 祖a` 的 `SquareQSTileViewImpl` 成串样本；`编项` 不再记录 `qs_page_footer_add_tile`。同时顺带观察主 QS 第二页 `极暗/计算器/隐身模式` 与退出后 2～4 秒主 QS 玻璃回迁。

## §19.347 dev-1193 取消「通知中心玻璃皮肤」独立开关，门控统一到胶囊玻璃路径 + 编辑磨砂空模糊兜底 + 进入计数

**用户决策（2026-12-27）**：在核对「玻璃质感（透明/磨砂/纹理）/折射桌面壁纸/透镜折射」配置同源后，用户明确「通知中心玻璃皮肤现在统一按胶囊走就不用了」「统一按照胶囊设定走一套配置」。本版只做**开关门控统一、宿主配置时机修正、编辑磨砂兜底 bug 修复与诊断补盲**；目标 B 的主 QS/媒体/详情/滑块磨砂绘制迁移（`drawFrostedFace` 快照中心 → 系统实时模糊 + `liveTint` + `radiusDp` + `edgeOnly` AGSL + Qyin）仍未动，留待真机验证本版门控后另起版本。

1) **UI 去重，内部协议保留**：`MainActivity` 删除「🪟 通知中心玻璃皮肤（实验）」整行设置入口（与既有「多选一档位覆盖的旧开关删 UI、保留 key/读取/下发」口径一致）。`GlassStyle.KEY_SHADE_GLASS="shade_glass_skin_enabled"`、`shadeGlassSkin(ctx)`、`hostShadeGlassOn()`、`IslandBridge.EXTRA_SHADE_GLASS`、`CapsuleClockProvider` 的 `shade_glass_enabled` 字段、`WmFrameProbe.shadeGlassOn` 与 `DynamicIslandHook` 配置解析全部保留，旧存档/旧宿主/诊断字段不失效；但这些值**不再作为绘制门控**，仅作兼容下发与历史诊断。
2) **统一门控公式**：新增 `GlassStyle.shadeGlassActive(ctx)`，宿主进程未收到 App 配置时沿用 `glassPath()` 的宽容默认（`hostGlassReceived=false` 时为 true），否则等于 `glassPath = enabled(磨砂材质) || lensOn(透镜/物理折射)`。即：磨砂档或透镜开关任一开启，通知卡/QS/滑块/媒体/编辑玻璃链路按胶囊同一套参数工作；两者都关（透明档且透镜关）才回到系统原生底。`ShadeGlassSkin.enabled(ctx)` 由旧 `shadeGlassSkin` 改为 `shadeGlassActive`，一处切换覆盖通知 before/after、QS probe、恢复、滑块、`drawMedia` 等全部既有调用点；`IslandBridge` 下发与 `glass_query` Provider 字段值同步改为 `shadeGlassActive`（字段名不变），`WmFrameProbe` 据此判断通知面板在屏时是否需要抓帧。
3) **宿主配置安装时机修正**：`ShadeGlassSkin.onHostConfig(active)` 改为先 `installIfNeeded()` 再按 `active` 决定是否 `restoreMediaWraps()`。旧逻辑在 `active=false`（旧实验开关关）时提前 return，导致 hook 未安装；统一后 hook 始终安装，运行期由各 `enabled(ctx)` 拦截，避免配置从关注册表晚于 SystemUI 启动时整条链路永久缺失。`blurPatchCtx()` 的通知背景模糊参数 patch 条件由「旧开关 && 磨砂」改为 `shadeGlassActive(c) && GlassStyle.enabled(c)`，半径/`liveTint` 仍只在磨砂档写入原生 `BackgroundBlurDrawable`。
4) **编辑磨砂空模糊兜底修复（dev-1192 潜在白/空中心）**：`EditAgslOverBlurDrawable.draw()` 磨砂分支改为——`blur != null` 时先画系统实时模糊中心，再调 `drawEditFrostedRim()` 画 `edgeOnly=true` 边缘带/Qyin，且**不再**因边缘绘制返回 false 而补画整面 `glass.draw`（否则等于在系统模糊上再叠一层磨砂快照/整面 AGSL，与「通知卡原生模糊在下 + onDraw 后只画边缘」的口径冲突，造成双磨砂/洗白）；仅当 `blur == null`（系统模糊创建失败）时回退 `glass.draw(canvas)` 整面，避免只画边缘带导致中心空透。非磨砂档仍为整面 `glass.draw()`。
5) **编辑进入计数补盲（遵守收起后才能导出诊断）**：新增 `editEnterCnt`，`resetEditPerfCounters()` 清零，`updateQsEditMode()` 两条 false→true 进入路径（扫描路径与定时路径）均在 reset 后自增；摘要行 `添面板=...` 中插入 `编进N`，并把 `editEnterCnt>0` 加入编辑详细段输出门控。解决「进过编辑但 0 包裹」时收起后诊断完全没有编辑段、无法区分未进入与进入后未命中的问题。
6) **不变项 / 风险**：不改 AGSL 颜色/厚度/折射率/Qyin 系数、滑块蓝条不越界与 after 层 `edgeOnly=true` 防双染色、详情动画与 `#74D9A9E3` 形变兜底、壁纸/条带/Shizuku 抓帧与「折射桌面壁纸」帧源语义、编辑可见性/祖先 alpha/覆盖板判定/退出恢复等 dev-1189～dev-1192 结构修复；不做全树高频扫描、不拦截系统触摸/长按/转场。旧「通知中心玻璃皮肤」存档布尔仍读取但不影响绘制，用户升级后无需迁移。主 QS 第二页第三方白底、QS 展开前连接组约 600ms 白卡、详情白卡动画与帧通道长期无新帧（`玻璃帧:收=0`/条带数百秒陈旧/`无帧` 回退）均为独立未闭环问题，本版未修。dev-1170～dev-1193 与规格 §19.324～§19.347 均未 commit/tag/push。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1193"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1193.apk`，1867167 字节，sha256 `2d735ab951a9bdf73039fea60b1700cf992b5b0d42e71842d8538dfd03695215`，apksigner v2/v3 通过，DEX 校验含 `dev-1193`、`shadeGlassActive`、`编进`。
8) **复测方法**：覆盖安装重启 SystemUI 后，①设置页确认「通知中心玻璃皮肤（实验）」行已消失，玻璃质感选「透明」、透镜开：通知卡/主 QS/滑块应与 dev-1192 透镜开启时一致（不因旧实验开关状态而整体消失）；②透镜关且非磨砂时应回到系统原生底；③切「磨砂」进 QS 编辑页，半径建议先调回 24～32dp（当前存档为 1dp），观察「系统实时磨砂中心 + 四周 AGSL 边缘 + Qyin」且与通知卡浓度一致，若系统模糊创建失败也不应中心空透；④进编辑后即使没包到块，收起控制中心导出诊断也应看到 `编进≥1` 与编辑段；⑤回归通知卡、4 条亮度/音量滑块蓝条、蓝牙/WiFi 详情展开/回收。诊断关注 `玻璃帧:收`/条带帧龄是否仍为 0/数百秒陈旧（帧源问题需另查 HostBigDirect/抓帧链路，与本版门控无关）。

## §19.348 dev-1194 目标 B 磨砂中心迁移（系统实时模糊 + liveTint + radiusDp）+ Drawable alpha 与绘制链 bug 修复

**用户批准范围（2026-12-27，回复「开始」）**：dev-1193 两份真机诊断（13:58 透明档、14:01 磨砂档，半径存档均为 1dp）后，assistant 列出并经用户批准三项：①修玻璃 Drawable alpha 吞没；②磨砂中心解绑 `lensOn` 并修正误导性诊断文案；③实施目标 B 磨砂绘制迁移。

1) **Drawable alpha 吞没修复（item 1）**：`MediaGlassDrawable` 新增 `ownAlpha`（默认 255），`setAlpha` 同时写 `ownAlpha` 与 `orig.alpha`，`getAlpha()` 返回 `ownAlpha`（不再恒 255）；`draw()` 调 `drawMedia(host, canvas, orig, ownAlpha/255f)` 传入有效 alpha，只乘一次（不在 Canvas 外再叠乘导致 alpha 平方）。`drawMedia` 将该 alpha 传入 `buildPlan(glassAlpha=alpha)`，同步作用于磨砂中心染色、`drawFrostedFace` 快照中心、AGSL `uAlpha` 与 Qyin（`drawQyinCoat` 强度乘 `plan.alpha`，仍保留 `<0.8f` 阈值）。`EditAgslOverBlurDrawable` 的 `blur.alpha` 仍由 `setAlpha` 同步，`drawEditFrostedRim` 新增 `alpha` 参数并按 `glass.alpha/255f` 传参，使磨砂淡出时边缘与 Qyin 同步衰减，`getAlpha()`/`rA` 诊断恢复真实值。不改颜色自带 alpha（如 `liveTint`），不引入胶囊柱面罩。
2) **门控收尾与诊断文案（item 2）**：磨砂档模糊中心不再被 `lensOn` 拦截（`drawMedia` 总门控为 `(shadeOn||editOwned) && !classic && (lensOn || frostedB)`），`lensOn` 只控 AGSL 折射与 `edgeOnly` 边缘层。滑块 `drawSliderGlass` 明确为纯 AGSL 绘制函数，仍由 `lensOn` 控制；磨砂中心在 `sliderDrawBefore` 单独画。`ShadeGlassSkin.summary()` 首段由 `开关=开` 改为 `门控=开(磨x/透x)`（原 `磨砂=开/关` 与全部计数保留），`MainActivity` 诊断标题改为 `通知/QS玻璃` 与 `通知/QS玻璃完整快照`（`hostSelfBrief` 内部 `通知玻璃=` 协议正则不动）。摘要新增 `B糊=画/退` 与 `B末[...]`（最近一次原生模糊参数/失败原因）。
3) **目标 B 绘制迁移（item 3）**：
   - 新增按宿主 View 缓存的 `bBlurCache` / `bBlurStyleSig` / `bBlurAlphaApplied` / `bBlurFailUntil`，调 `NativePanelBlur.create/apply` 获得并设置系统 `BackgroundBlurDrawable`（`radiusPx=radiusDp*density` 钳 1..300、`color=liveTint`、圆角 `cornerPx`），**不设为 `View.background`**，直接在组合 `draw()` 或滑块 `onDraw` before 中调用 `b.draw(canvas)`（外层圆角 clip，不触发 setBackground 换底钩子）。样式仅在 `rPx|tint|cPx` 签名变化时反射重设；alpha 仅在变化时更新，并乘入 `editAncestorAlpha(host)`（跨窗口模糊区由 SurfaceFlinger 按 Drawable alpha 混合，不随 View RenderNode alpha 自动淡，乘祖先 alpha 防收起/淡出模糊影子）。
   - 只对屏内可见目标画：`attached`、`visibility=VISIBLE`、`alpha>0.01`、非滑块宿主还需 `isShown && parentVisible`（详情层沿用原不二次拦 isShown 规则）、`editAncestorAlpha>0.05`、硬件加速 Canvas 且尺寸达标。
   - 覆盖范围：`drawMedia` 的 `frostedB = (isQsFrostedHost(host) || mediaWraps[host]!=null) && glassEnabled`（主 QS 磁贴、蓝牙/WiFi 详情、系统媒体卡），以及 4 条亮度/音量滑块磨砂 before 中心。详情非磨砂（透明）与 QS 透明仍走原整面 AGSL。
   - 分层与独立兜底：磨砂 B 主路先画系统实时模糊中心，成功后仅在 `lensOn && !classic && GlassGpu.available()` 时画一次 `edgeOnly=true` AGSL 边缘并叠 Qyin；边缘失败不抹掉中心。原生模糊创建/参数失败进入 10s 冷却并回退旧 `drawFrostedFace`（`B` 路径与滑块 before 显式传 `drawRim=false` 或 `lensOn` 控制边缘层数）；快照中心也不可用（如壁纸模式 `plan==null`，B 原生中心本身不依赖 `plan`，已消除壁纸模式无快照帧导致的磨砂整块回退）再退整面 AGSL（需 `lensOn`）；全败时返回 false 交 `orig` 或详情 `drawDetailGlassFallback`（`#74D9A9E3`）。
   - 滑块防蓝条污染：磨砂 before 只画模糊中心（不画边缘/染色罩在蓝条上），蓝条由系统 `onDraw` 随后画在中心之上；保留 `ensureSliderLayers`（压制白轨）与半高胶囊 `clipPath` 防蓝条越界；after 层仍只画 `edgeOnly=true` 一次（磨砂用 1f 完整边缘强度、非磨砂维持原 0.30f 补边），蓝条不二次染色。透镜关时滑块磨砂仍有模糊中心、不画 AGSL 边。
4) **顺带修掉的旧绘制 bug（同属已批准第 1 项绘制链排查）**：
   - `drawFrostedFace` 旧版中心模糊已画完后，若边缘 `GlassGpu.draw` 返回 false 则整体返回 false，导致 `drawMedia` / `shouldCoverWhiteFallback` 在已画好的模糊中心上再叠一层整面 AGSL 或原生白底（双模糊/白盖）。现统一为：中心画成即返回 true（`drawRim` 参数只控是否再画一次 `edgeOnly` 边缘，不通过返回值触发重画中心）；边缘复用标准 `draw(edgeOnly=true)` 消除重复 GlassGpu 参数块。
   - `draw(view, canvas, plan, edgeOnly)` 开头加 `!canvas.isHardwareAccelerated` 早退 false，不再在软件 Canvas 上调用 RuntimeShader 抛 `Software rendering doesn't support RuntimeShader` 并推高 `败`/`err` 计数（磨砂快照中心位图/圆角路径仍可在软件 Canvas 画）。
5) **缓存清理与边界**：`restoreQsTrans()`（`restoreMediaWraps()`、`clearAllQsState()`、门控关/收面板分支共用）入口先调 `clearBBlurCache()`；这些调用点均受非空/门控守卫，正常展开期间不会每帧清理重建。`onHostConfig(active)` 在 active=true（磨砂或透镜任一开启）时不清理，改 `radiusDp`/`liveTint` 由签名机制即时生效。编辑页既有 `addPanelNativeBlur` 与 `EditAgslOverBlurDrawable` 主路结构不变，只叠加 alpha 修复。
6) **未纳入本版 / 复测重点**：QS 展开约 +600ms 连接/媒体/设备三卡系统白 Ripple、主 QS 第二页第三方白块、详情动画时序、抓帧通道（条带陈旧/HostBigDirect）与 App 侧 12-23 历史崩溃（设置页滑杆触发 `RowWindowCore` 并发迭代 `WeakHashMap`）均未改。风险：主 QS 磨砂时系统模糊区域数量增加，真机需观察滚动帧耗时（`卡`/`峰`）与是否有 SurfaceFlinger 模糊区上限。复测前把模糊半径从存档 1dp 调回 24～32dp。dev-1170～dev-1194 与规格 §19.324～§19.348 均未 commit/tag/push。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1194"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1194.apk`，1871263 字节，sha256 `7f9d2a3edd217fc8858f110ccddf00923a8f6090c23337d777c498b5db7d2729`，zipalign 4B、apksigner v2/v3 均为 true，DEX 校验含 `dev-1194`、`drawBNativeBlurCenter`、`bBlurDrawCnt`、`门控=`。
8) **复测与诊断观察**：覆盖安装重启 SystemUI 后，①磨砂档（半径先调 24～32dp）：看主 QS 磁贴/媒体卡/蓝牙或 WiFi 详情/4 条滑块是否为系统实时磨砂中心 + `liveTint` + 四周 AGSL 边，4 条蓝条颜色纯正不越界、未填充区磨砂均匀；②关「透镜折射」但仍选「磨砂」：各区域磨砂中心应仍在（新门控项 2 生效），只有折射边消失；③切「透明」+ 开透镜：回到透明 AGSL 不残留模糊影子；④进 QS 编辑页看磨砂是否维持 dev-1193 样式且淡出无亮边残留；⑤收起控制中心导出诊断：首行应显示 `门控=开(磨x/透x)` 而非旧 `开关=`，磨砂段重点看 `B糊=` 增长、`退=` 比例与 `B末` 参数（`r` 应对应滑杆 dp 换算 px），`err` 不应再刷 `Software rendering...`。

## §19.349 dev-1195 只读诊断拆分（配置时序 / B 分区 / 详情层 / ghost 生命周期）

**用户批准范围（2026-12-27，选择「开始只读探针包」）**：dev-1194 三份真机诊断（14:19、14:28、14:32）后，为区分 `classic/lens` 历史拒绝、B 模糊回退来源、蓝牙详情层实际绘制与 Flyme ghost 转场白闪，新增只读计数和短时间线。**本版不改任何玻璃门控、颜色、圆角、模糊半径、动画拦截、详情兜底或滑块绘制口径；不修复白闪，只补证据。**

1) **宿主配置时序**：`GlassStyle` 新增 `hostConfigSeq` / `hostConfigAt`，仅在 `applyHostConfig()` 收到并落盘宿主配置后递增；新增 `hostConfigBrief()` 输出 `#序号@配置龄ms(磨/透/经/皮/材)`。`ShadeGlassSkin.summary()` 门控行追加 `配=...`，用于判断 14:28 中 `classic=true` 是当前广播、中途切换还是无时间戳旧拒绝残留。App 自身进程显示 `配=App`，未收到宿主配置显示 `配=默认`。
2) **拒绝原因时效**：通知玻璃 `无透镜` 计数新增 `noLensAt` / `noLensWhy`（`classic` 或 `lensoff`），汇总为 `无透镜<n>[原因 <龄>ms]`；QS `玻画末[...]` 仅在采样更新该原因字符串时同步记录 `qsGlassDrawFailAt`，输出 `龄<ms>`，避免用导出时刻给历史原因误判。
3) **目标 B 分区计数**：`drawBNativeBlurCenter()` 新增 `zone`（`磁/媒/详/滑`）和 `ConcurrentHashMap<String,LongAdder>` 统计；原生模糊成功记 `<区>.ok`，未提交记 `<区>.miss` 并由 `bMiss()` 保存最近原因码与时间（`a/hw/size/att/show/anc/cool/create/param/draw`）。快照中心回退成功记 `<区>.snap`，整面 AGSL 回退成功记 `<区>.full`，最终失败记 `<区>.fail`。摘要新增 `B分[成/失/快/全/败 磁...;媒...;详...;滑...]` 与 `B因[...]`；旧 `B糊=` / `退=` / `B末=` 字段保留。滑块在快照回退成功或最终失败时同样计入 `滑` 分区。
4) **详情玻璃层时间线**：新增 `detailLayerEvents`（最多 14 条）、`detailLayerFrameCnt`、`detailLayerLastInfo`。`ensureDetailLayer()` 成功插层记 `加层`，`removeDetailLayer()` 移除前记 `移除`；`MediaGlassLayerView.onDraw()` 每帧递增总帧数，前 12 帧及之后每 60 帧采样记录 `绘#帧 ok=0/1 尺寸/a/anc/ha/shown/att/host`。摘要在 `详情玻璃=` 后追加 `详情层=帧<n> 末[...] 史[...]`，用于核对 14:32 蓝牙 `root_tile_dialog` 下 `MediaGlassLayerView 980x1408` 与 `ok4` 是否对应真实可见绘制、alpha 是否被转场压低。
5) **ghost 转场层生命周期**：新增 `ghostEvents`（最多 12 条）与 `ghost史=[...]`。`ghostTintUnit()` 首次见到 `GhostedViewTransition*` 视图时记录 `ghost加`、位置、尺寸、alpha、背景类名；新增对 `ViewGroupOverlay.remove(View)` 与 `ViewOverlay.remove(Drawable)` 的只读 after/before 钩子，命中 ghost 类时记录 `ghost移V/ghost移D`。旧 `ghost=见/改` 计数与既有改色逻辑不变。
6) **明确未做**：未把 ghost 白层换色扩大到新的窗口/转场，未修改 `#74D9A9E3` 详情兜底、QS Ripple、系统 starting surface、滑块蓝条或 B 模糊失败冷却；未处理 12-23 App `WeakHashMap` 崩溃；未做滚动降频。若新日志证明白闪来自 ghost add/remove 时间窗，修复方案需另列规格并经用户确认后进入 dev-1196。
7) **构建交付**：`BuildTag.DIAG_BUILD="dev-1195"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1195.apk`，1842396 字节，sha256 `d7586babf5fabe2d548178ef48664445d7de68b084586518b3d1737f86346164`，zipalign 4B、apksigner v2/v3 均为 true，DEX 校验含 `dev-1195`、`B分[成/失/快/全/败`、`详情层=帧`、`ghost史=[`、`配=`。dev-1170～dev-1195 与规格 §19.324～§19.349 均未 commit/tag/push。
8) **复测方法**：覆盖安装并重启 SystemUI 后，按同一流程操作：①主 QS 展开/翻页/回收；②长按蓝牙或无线进入详情并停留约 1 秒后回收；③拖动亮度/音量条；④如怀疑配置中途变化，记录是否手动切过磨砂/透镜/经典玻璃。收起控制中心后导出诊断，重点回传 `配=`、`无透镜...龄`、`玻画末...龄`、`B分`、`B因`、`详情层`、`ghost史` 七段；若详情视觉异常请同时提供详情打开时截图。

## §19.350 dev-1196 横屏帧方向失配保护与最后横屏现场冻结

**用户批准范围（2026-12-27，选择「A：探针 + 失配保护（推荐）」）**：用户反馈横屏时胶囊形状显示与遮蔽异常，并提供 14:43 QS/通知共存截图、14:47 游戏内通知堆叠截图及 15:00 dev-1194 诊断。截图可见异常集中在横屏卡片上下边缘/分栏交界的拉伸条纹；15:00 导出时 SystemUI 根与最后触摸仍为 `2400x1080`，但 App 导出侧已为 `旋转=0 / 配置=竖 / 资源=1080x2247`，且残留离屏/零高窗口。当前壁纸源帧为竖屏 `1499x3333`，而 `ShadeGlassSkin.buildPlan()` 直接用宿主屏幕坐标减帧原点，没有横竖旋转映射。本版只做**横屏绘制侧方向诊断 + 明确失配时停用错误采样**；不改圆角/全胶囊形状、颜色浓度、模糊半径、alpha 动画、触摸 region、滑块蓝条、详情兜底或横竖窗口布局。

1) **快照帧只读诊断**：`GlassSnapshot` 新增 `bitmapAgeMs()`、`stripAgeMs()` 与 `selectedFrameDiag()`，输出当前优先帧类型（实时条带 `条` / 壁纸 `壁` / 普通帧 `图`）、像素尺寸、共享原点、缩放和帧龄；不改变抓帧、壁纸读取、条带转发或帧缓存策略。
2) **SystemUI 横屏判定**：`ShadeGlassSkin` 新增 `hostRotation()` 与 `isLandscapeHost()`，按 `Display.rotation`（90/270）、当前 `Configuration.orientation` 或 `rootView.width>height` 互证，避免使用 App 进程可能仍缓存为竖屏的 Configuration。该判定只用于诊断和失配保护，不改变既有布局/窗口方向。
3) **最后横屏现场冻结**：新增 `landPlanCnt` / `landSkipCnt` / `landSeenAt` / `landSampleAt` / `landLastHost` / `landLastFrame` / `landLastView` / `landLastMismatch` 与最多 10 条 `landEvents`。方向键变化记录 `进横/退横` 及 `rot/ori/dm/root`；横屏绘制时按 500ms 节流记录最后一张参与玻璃 plan 的卡片类名、实际宽高、屏幕坐标、圆角、上下裁剪量和 alpha；首次检测到竖帧不配时记录 `竖帧不配 WxH`。摘要在 `B因` 后追加 `横屏冻=[...]`，收起面板或旋回竖屏后不清空最后一局，直到下一次方向键/横屏绘制覆盖。
4) **失配保护口径**：`buildPlan()` 选定实际输入帧（实时条带或壁纸/快照，含编辑页降采样后的尺寸）并取得卡片屏幕坐标后，若宿主为横屏且输入帧满足 `srcH > srcW`，判定为方向/旋转映射缺失，递增 `跳` 并返回 `null`。该返回只跳过依赖该帧坐标的 AGSL/快照边缘或整面采样，避免继续采样到纹理 CLAMP 边缘形成横向/纵向拉伸毛刺；`BackgroundBlurDrawable` 系统实时模糊中心、系统原始背景/onDraw、滑块系统蓝条、详情既有兜底和各调用方原有 null-plan 回退仍按 dev-1194/dev-1195 口径执行。失配期间不单独新造 Qyin 或程序边缘层，避免在方向坐标未确认时再叠加一层与卡片轮廓不一致的高光；若真机日志证明系统模糊中心和原生背景已足够，后续再决定是否补无纹理程序边。
5) **未纳入本版**：未实现竖屏壁纸到横屏的完整旋转/裁剪矩阵，未改横屏通知卡圆角或全胶囊化，未改横屏分栏宽度/遮蔽层/触摸死区，未新增 App 侧 WindowManager 大胶囊窗独立旋转时间线（15:00 诊断中的 `主窗=(-1080,211) 880x0` 等离屏/零高残留仍只作线索；若用户反馈的是悬浮大胶囊窗而非 SystemUI 通知/QS 卡，需另列 App 窗口几何冻结与修复规格），未处理 QS ghost 白闪、详情/滑块肉眼验收、长会话性能和 12-23 App 旧崩溃。
6) **构建交付**：`BuildTag.DIAG_BUILD="dev-1196"`，1.06.08（vc608）；APK `气泡胶囊 1.06.08 dev-1196.apk`，1875359 字节，sha256 `f9ab023de9a72388707521c67efb110e99182c1a2fe64d5965abcb79c037fdc8`，下载 `https://aka.doubaocdn.com/s/JTCIiG9Ry9`；zipalign 4B 通过，apksigner v2/v3 均为 true，DEX 校验含 `dev-1196`、`横屏冻=`、`竖帧不配`、`进横`、`退横`。dev-1170～dev-1196 与规格 §19.324～§19.350 均未 commit/tag/push。
7) **复测方法**：覆盖安装并重启 SystemUI 后，在横屏游戏内等待通知/HUN 出现、再展开横屏 QS/通知共存页；若方便分别停留 1～2 秒并截图，随后收起控制中心、旋回竖屏导出诊断。重点回传 `横屏冻=` 整段及对应时刻截图：`绘/跳` 可判断保护是否命中，`rot/ori/dm/root` 可判断 SystemUI 与 rootView 方向是否一致，`帧[...]` 可判断是壁纸、普通帧还是实时条带及其尺寸/原点，`末[...]` 可判断最后卡片几何/圆角/裁剪，`史[...]` 保留进横、退横和首次失配顺序。若 `跳` 增长但视觉仍有白块/形状错误，问题将更偏向系统背景、窗口层级或裁剪而非 AGSL 采样；若 `跳=0` 且仍有拉伸，则需按 `帧` 尺寸与 `末` 坐标补完整旋转映射。

## §19.351 dev-1197 App 横屏帧保护、窗口事件环与 QS 分栏越界只读冻结

**用户批准范围（2026-12-27，选择「1：保护+窗口时间线（推荐）」）**：dev-1196 日志证明 SystemUI `ShadeGlassSkin.buildPlan()` 的竖帧失配保护已命中（`绘19165/跳19165`），B 原生模糊仍工作；同时 App 自有 `GlassPillDrawable`、消息独立窗和主窗是另一条未覆盖链路，诊断只保留最后单槽几何，无法还原 `880x0/a=0/vis=0` 是正常回收还是异常中断。用户随后补充 16:20 横屏截图并指出「背后有 QS 磁贴的系统磨砂留影，右侧的 QS 不应该穿过边界到左边」。因展开瞬间无法实时导出且日志末样本处于收起/转场后，本版先补 App 同源保护、窗口短事件环和 QS 分栏只读证据；**不直接修改 QS 分栏裁剪、通知透明度、动画 alpha、横屏位置或触摸阈值**。

1) **App/宿主行玻璃同源方向保护**：`GlassPillDrawable.draw()` 在选定 `stripBmp/bitmapBmp/snapshot` 后，用 `GameGuard.isLandscape(host.context)` 与 `snapshot.height > snapshot.width` 判定横屏宿主拿到竖屏帧。失配时新增 `landFrameSkipCount` / `landFrameLastInfo` / `landSkipInfoAt`，每秒最多记录一次帧尺寸、绘制坐标、View 尺寸和 `debugTag`；本帧把可用采样位图视为 `null`，不进入依赖旧竖帧坐标的 AGSL、条带、仿射和快照模糊中心路径。系统窗级模糊（`live` / 外部 blur region）、不依赖位图的 `fill`、Qyin 与程序化边缘仍按原绘制顺序执行；非 live 且磨砂/透镜开启时沿用既有“无可用帧”高不透明兜底，避免错误采样纹理形成拉伸边。该保护不实现完整旋转矩阵，也不改变壁纸来源、低延迟条带或字色采样口径。
2) **App 横屏窗口短事件环**：`IslandTapDiag` 新增最多 12 条内存事件 `noteLandEvent()/landEventText()`，避免高频窗口几何写 SharedPreferences。`MediaIslandDiagnostics.persistLandscapeScene()` 原有最后场景持久化不变；横屏时同步把建窗、入场落定、兜底落位、转屏重排等既有事件写入短环。`CapsuleRowWindow` 在横屏 `PillWindow.show()` 后记录 `消息窗展 x,y WxH a/d`，在 `dismiss()` 与 `forceDismiss()` 前记录 `消息窗收/消息窗强拆` 及当前 Window 属性；拖拽 MOVE/UP 仍由既有触摸留存记录。诊断页在「最后在屏几何」后新增 `横屏窗口史：...`，用于区分零高/零 alpha/不可见终态发生在展示、拖拽关闭、动画回收还是强制复用阶段。
3) **QS/通知分栏越界只读冻结**：`ShadeGlassSkin` 新增 `landSplitInfo` / `landSplitAt` 与 `recordLandSplitProbe(qsTileTargets)`，仅在横屏 QS 探针扫描时节流（500ms）执行。探针从已观察且仍可见的 `NotificationBackgroundView` 取最大右沿作为左通知栏边界（无 NBV 时临时用屏宽一半），记录通知卡数量与最大右沿样本、QS 容器/分页布局类名及屏幕矩形，并枚举最多 48 个可见 QS 磁贴中左沿越过边界 24px 以上的前 5 个，输出磁贴尺寸/坐标和直接父容器坐标。摘要 `横屏冻=[...]` 内追加 `分栏[界=... 通... QS[...] 越N[...]]`。本版**不按该边界跳过 B 模糊、不裁剪 canvas、不移动 QS 容器、不调整通知卡透明度**；这些字段只用于判定左侧圆角留影究竟来自真实越界 QS View、QS 父容器整屏布局、通知半透明透出，还是退出/转场残留。
4) **诊断透出**：`IslandSystemUiHost.sendFlowerState()` 的 App/宿主玻璃状态新增 `横跳=<次数>` 与 `横跳末=<帧@坐标 尺寸 tag>`；`MainActivity` 诊断文本新增 `横屏窗口史`。`BuildTag.DIAG_BUILD="dev-1197"`。
5) **明确未改 / 风险**：未改 QS 左右分栏宽度、通知栈层叠/裁剪、QS `BackgroundBlurDrawable` 绘制边界、滑块蓝条、详情兜底、横屏 App 窗位置/圆角/触摸关闭阈值、入场退出动画和 alpha 曲线；未实现壁纸帧旋转映射；未修 QS ghost/转场白闪、蓝牙/WiFi 详情与 4 滑块肉眼验收、长会话性能、抓帧陈旧和 12-23 `WeakHashMap` 旧崩溃。若下一份展开期冻结证明 QS View 确实越过左栏，再单列“按 QS 右栏父容器裁剪/拒绝越界 B 模糊/清理转场残留”的行为规格并经确认后进入 dev-1198；若 `越=0` 但左侧仍有圆角影，则应转向通知栈相邻层、系统模糊 surface 或通知玻璃透出链路。
6) **构建交付**：APK `气泡胶囊 1.06.08 dev-1197.apk`，1879455 字节，sha256 `1e8404324a4af31887f8ec8d55822ba91c64360031ed3e8245e1ec63cbe90423`，zipalign 4B、apksigner v2/v3 通过；DEX 校验含 `dev-1197`、`横屏窗口史`、`分栏[`、`横跳=`、`消息窗展`、`消息窗收`、`竖帧不配`。dev-1170～dev-1197 与规格 §19.324～§19.351 均未 commit/tag/push。
7) **复测方法**：覆盖安装并重启 SystemUI 后，横屏进入 QS/通知共存页停留 1～2 秒并截图；若问题是游戏内通知/HUN，也复现一次。随后收起控制中心、旋回竖屏，再到宿主诊断页导出。重点回传：①`横屏冻=` 中 `分栏[...]` 的 `界/通/QS/越`；②App 段 `横跳/横跳末`；③`横屏窗口史` 中消息窗展、拖拽、收窗/强拆顺序与 alpha/尺寸。若 QS 展开瞬间无法点击诊断，本版内存冻结会保留最后一次扫描；不要在横屏展开态尝试点击宿主入口。

## §19.352 dev-1198 横屏分栏真实 QS 目标与 B 模糊绘制坐标修正探针

**用户批准范围（2026-12-27，在 dev-1197 误报判读后选择「A：先修正 QS 探针」）**：dev-1197 的 16:56 诊断显示导出时已旋回竖屏且面板收起，`分栏[界=1200 通0 越5[LinearLayout 880x159...]]` 不能证明右侧 QS 磁贴越过左栏；这些 `880x159 LinearLayout` 是宿主胶囊/通知行，首版探针直接遍历宽匹配的 `qsTileTargets`，目标集合被污染。本版只修正只读取证，**不裁剪 QS、不拒绝 B 模糊、不改通知透明度/布局/动画/触摸**；是否做稳定态越界跳过或父容器裁剪，须等本版真实 QS 坐标证据后另列规格确认。

1) **真实 QS 目标过滤**：`recordLandSplitProbe()` 不再把 `qsTileTargets` 全量当作磁贴；种子集合和横屏根树扫描都必须通过既有 `isQsTileNode()`（`*QSTileView*`、`ConnectivityQSTile*`、`DeviceCenterQSTile*`、`QsMediaView`、`*TileViewImpl` 或资源名 `qs_square_tile`，并排除 `UnifiedQSTileView` 包装容器），同时要求 attached、shown、宽高有效且 `visibleFraction >= 0.08`。`880x159` 宿主行/普通通知行不会再计入 `磁/穿/左`。
2) **分栏边界多来源**：探针优先使用 `qsShadeRootCached/qsRootCached/rootView` 作为横屏树根，在最多 2800 节点、48 层深度内只读收集：①`NotificationBackgroundView`、`ExpandableNotificationRow`、`NotificationStackScrollLayout`/`notification_stack` 通知左栏候选，并按背景、行、栈容器优先级取最大右沿；②`MzQSContainerImpl`、`MzQSPanel`、`quick_settings_container/panel`、`qs_frame/qs_panel/qs_root`、分页 TileLayout 等 QS 父容器，优先选择位于右半屏、宽度不超过屏宽 76% 且深度最深的实际 QS 内容容器；③资源名/类名含 `divider/split`、宽度不超过约 10dp、高度至少为屏高 35% 的竖向分栏线。最终边界按 `div → qs 父容器左沿 → 通知最大右沿 → 屏宽一半` 回退，并在输出中以 `界=<x>(div/qs/通/半)` 标明来源；无 NBV 时的半屏值不再伪装成真实 divider。
3) **磁贴几何与穿越判定**：输出 QS 磁贴数量、完全位于边界左侧的数量 `左N`、与边界相交的 `穿N` 及前 5 个穿越样本；每个样本包含类名、资源 id、屏幕坐标、尺寸、自身 alpha 和直接父容器类名/资源/坐标。无穿越时保留前 6 个真实磁贴 `样[...]`，用于确认右栏网格实际布局。另输出 QS 展开缓存和 QS 根几何 `展=0/1 根[...]`，辅助区分稳定展开、回收态和转场后残留。边界来源、QS 容器类名、磁贴数、穿越数或左侧数量变化时写入既有 `史[...]` 短事件环；连续坐标抖动不重复刷事件。
4) **B 模糊绘制/拒绝坐标**：`drawBNativeBlurCenter()` 在 `zone=="磁"` 且当前几何方向为横屏时，以 500ms 节流记录最近一次成功绘制 `B画[龄 ... WxH@x,y 祖a ... 界...]`；`bMiss()` 的磁贴拒绝分支记录 `B拒[龄 code 类名 WxH@x,y 界...]`。这些字段只关联 B 系统模糊实际提交或被 alpha/尺寸/祖先可见性等原因拒绝时的位置，不改变任何返回值、缓存、alpha 或绘制顺序。
5) **摘要与版本**：`横屏冻=[...] 分栏[龄... 界... 通... 分... QS... 展... 磁... 穿... 左... 穿样/样...] B画[...] B拒[...] 史[...]`。`BuildTag.DIAG_BUILD="dev-1198"`，DEX 校验包含 `dev-1198`、`B画[`、`B拒[`、`穿样[`、`notification_stack`、`quick_settings_container`。
6) **明确未改 / 风险**：未实现 QS canvas 父容器裁剪、越界 B 模糊跳过、QS 容器位移动画修正、通知栈层级/透明度修改、分栏宽度调整或转场 leash 清理；未修蓝牙/WiFi 详情、滑块肉眼验收、长会话性能、抓帧陈旧和 12-23 `WeakHashMap` 旧崩溃。若本版显示 `穿=0` 且 B 绘制坐标均在右栏，而截图仍有左侧圆角影，应转向通知栈相邻卡片、系统 blur surface、转场快照/leash 或通知玻璃透出；若 `穿>0` 或 `B画` 坐标进入左栏，再按真实父容器/动画态制定 dev-1199 行为修改规格并经确认。
7) **构建交付**：APK `气泡胶囊 1.06.08 dev-1198.apk`，1883551 字节，sha256 `e5df8791c0cf991693c6fb09563d57b68644e342f67a1805d0f3437fd7121e61`，zipalign 4B、apksigner v2/v3 通过。dev-1170～dev-1198 与规格 §19.324～§19.352 均未 commit/tag/push。
8) **复测方法**：覆盖安装并重启 SystemUI 后，横屏进入通知/QS 共存页，稳定停留 1～2 秒并保留截图；如有左缘留影，再轻微上下滑动通知列表或左右滑动 QS 页后停留一次。随后收起控制中心、旋回竖屏导出诊断，回传 `横屏冻=` 整段（尤其 `界/通/分/QS/展/磁/穿/左/穿样/B画/B拒/史`）和对应截图。不要在 QS/通知展开态尝试点击宿主诊断入口。

## §19.353 dev-1199 横屏分栏展开峰值、B 区域计数与 QS 触摸时间线

**用户批准范围（2026-12-27，在 dev-1198 日志判读后选择「1：出 dev-1199 峰值探针」）**：dev-1198 已能在横屏 B 模糊链路记录真实 QS 坐标，最后成功样本为 `SquareQSTileViewImpl 204x204@287,845`，拒绝样本为 `anc ...@55,149`；但最终 `分栏` 被收起/转场后的 `界=1200(半) 通0 展=0 磁0 穿0 左0` 覆盖，进横时唯一一次 `磁4` 没有详细几何，且 18:25:59 后很快进入编辑页、转场并旋回竖屏。本版继续只读取证，解决“展开瞬间证据被退出空样本覆盖”和“单点 B 坐标无法判断整体分布”的问题；**仍不裁剪 QS、不跳过 B 模糊、不修改通知透明度、布局、动画、触摸或转场**。

1) **每次进横重置会话**：`evaluateLandFrame()` 检测到新的横屏方向键时调用 `resetLandSplitSession()`，清空上一横屏会话的边界、峰值、B 区域计数、B 坐标环和分栏事件；退横后保留最后一局，避免跨旋转/跨应用旧样本混入。
2) **展开峰值样本不被收起空样本覆盖**：`recordLandSplitProbe()` 每次生成完整样本后计算质量分（真实磁贴数×10、通知候选数×3、divider 20、QS 父容器 8、QS 展开缓存 15、穿界数×5）。只有质量分不低于历史峰值时更新 `分栏[峰龄... 峰样本]`；收起/转场后的零磁贴、零通知样本仅作为 `末龄... 末样本` 短字段保留。零分样本不再写入 `史[...]`，避免 `磁0` 退出事件淹没进横/穿界变化。
3) **B 模糊左/穿/右计数与短事件环**：横屏 `zone=="磁"` 的 B 模糊成功和拒绝均按磁贴矩形相对当前边界（真实 divider/QS 左沿/通知右沿，缺失时才用半屏）分类为 `L/X/R`，输出 `B区[L/X/R 成L/X/R 拒L/X/R]`。另保留最多 10 条、节流约 180ms 的 `B史[...]`，每条含距导出时年龄、成/拒、区域、原因、类名尺寸坐标、祖先 alpha 和边界来源；计数不节流，坐标环用于还原动画顺序。
4) **触摸到达 QS 时间线**：`traceRealDispatchedTouch()` 在横屏真实消费 DOWN 且命中链 7 层内存在 `isQsTileNode()`、QS/Paged/TileLayout 容器时，向既有 `史[...]` 写入 `触QS raw=x,y 目标类名`；与 `进横/竖帧不配/分栏` 事件共用短环，用于区分用户触摸时的 QS 位置和后续编辑/转场清理。
5) **摘要格式与版本**：`横屏冻=[... 分栏[峰龄...；末龄...] B区[...] B史[...] 史[...]]`。`BuildTag.DIAG_BUILD="dev-1199"`，DEX 校验包含 `dev-1199`、`峰龄`、`B区[L/X/R`、`B史[`、`触QS raw=`。
6) **未改 / 风险**：本版没有实现稳定态越界跳过、父容器 canvas 裁剪、QS 位移动画修正、通知栈层级修改或系统 blur surface 清理；`L/X/R` 依赖探针当时取得的边界，若仍为 `1200(半)` 只能说明相对屏幕中线分布，不能等同于真实 divider。若峰值样本显示 QS 父容器/divider 明确位于右栏且大量 `L/X`，再单列 dev-1200 行为保护规格；若峰值 `R` 为主而视觉左缘仍有影，则继续转向通知栈相邻层、系统 blur surface、转场 leash 或通知玻璃透出。
7) **构建交付**：APK `气泡胶囊 1.06.08 dev-1199.apk`，1883551 字节，sha256 `4fde83eeed7c10c206b339746be6a47669c885ec720561cf7ccd821a65c93822`，zipalign 4B、apksigner v2/v3 通过。dev-1170～dev-1199 与规格 §19.324～§19.353 均未 commit/tag/push。
8) **复测方法**：覆盖安装并重启 SystemUI；横屏进入通知/QS 共存页后不要立刻进编辑页，稳定停留约 2 秒，若左缘留影仍在，可轻微滑动通知列表后再停留；随后直接收起并旋回竖屏导出。回传 `横屏冻=` 整段及对应截图，重点为 `峰龄/界/通/分/QS/展/磁/穿/左/穿样`、`B区`、`B史` 和 `史` 中 `触QS` 与 `分栏` 的先后。

## §19.354 dev-1200 QS 玻璃与系统模糊严格不越原生分栏/裁切界线

**用户批准范围（2026-12-27，用户看 19:23/19:24 对照与竖屏编辑图后提出「现在要求不超过这个界线」，对列出的 5 条拟改规格回复「开始」）**：19:23（`经1` 模块玻璃未画）横屏干净；19:24（`经0` 模块玻璃活跃，`B糊7074`、`快心` 回退）前一页 `ConnectivityQSTileViewImpl 436x436@55,149` 被模块包装并交完整 bounds 的 B 模糊，`BackgroundBlurDrawable` 在 SurfaceFlinger 合成不随普通 View/Canvas 裁剪，导致越界到 x<1200 左半屏。本版落实 5 条行为收口，不改通知玻璃、详情玻璃自身口径、滑块蓝条规则、QS 系统分栏/布局/滚动/位移动画。

1) **横屏主 QS 左界 B（运行时计算，不硬编码 1200）**：`landscapeQsLeftBound()` 优先取近 1.2s 内 `recordLandSplitProbe` 可靠来源 `div`/`qs` 的左沿（限制在屏宽 30%～70% 内），回退当前横屏 root 宽/显示宽的一半；**不使用通知右沿 `通`/`notifRight`**（避免 1066/1111 把左界拉偏），150ms 缓存。磁贴、媒体卡、连接大卡、亮度/音量滑块统一用 B 限制玻璃与 B 模糊；详情卡（`isDetailGlassHost` / `zone=="详"`）与左通知卡玻璃保持原逻辑。
2) **界外不包、不改原生底**：`wrapQsTile(forceEditTile=false)` 对横屏主 QS 目标先查 `mainQsWrapAllowedLand()`（`moduleVisibleLocalRect` 非空且与 `[B,屏宽]` 交集宽≥16px）；界外磁贴直接不包玻璃。`applyQsTrans()` 遇到已在 `qsTileSaved` 中且落到 B 外无交集的磁贴，用 `tileBgSelf` 防重入恢复 `orig` 原背景、移出 `qsTileSaved` 并计数 `拆包`。`drawMedia` 外层先求有效可见局部子矩形（Canvas `clipBounds` ∩ `getGlobalVisibleRect` ∩ 屏幕范围 ∩ 横屏 `x>=B`），无交集时返回 false，由 `MediaGlassDrawable` 原有回退画 `orig`。
3) **跨界子矩形同时交 Canvas 与 B `setBounds`**：局部越过 B 或部分裁切的磁贴/媒体/滑块，`drawBNativeBlurCenter()` 把 `b.setBounds` 设为裁剪后的局部整型矩形（floor left/top、ceil right/bottom），并 `canvas.clipRect(clipRect)`；局部宽/高低于该路径 `minW/minH` 时不提交模糊（`bMiss(zone,"界裁")`），避免创建或留下大模糊区。`drawMediaInner` 的非 B 路径（快心快照回退、edgeOnly/Qyin、全玻 AGSL）由 `drawMedia` 外层 `canvas.save/clipRect(clip)/restore` 一并限制；滑块 `sliderDrawBefore` 的 B 模糊/快照磨砂/非磨砂整面同样在 `sClip` 内绘制，底部蓝条 `cv.save` 在原有 `clipPath(pill)` 后追加 `cv.clipRect(sClip)`，`sliderDrawAfter` 共用该 save 栈，蓝条不透明与不被二次模糊/染色规则不变。
4) **竖屏编辑组合层收口（动态，不硬编码 1189）**：`EditAgslOverBlurDrawable.draw()` 改用 `editVisibleLocalRect()`（`moduleVisibleLocalRect` 不加强制 B + 复用 `sweepEditVisibleTiles` 已生成的 `editCoverSnap` 中绘制顺序高于磁贴的前景覆盖板，剔除覆盖顶部/底部横向带或左右纵向带；快照 1.5s 有效，不新增全树扫描）。非空子矩形内同时设 `blur.bounds` 局部整型值并 `canvas.clipRect` 后再画 `blur`、磨砂边缘或 `glass`；完全无可见区时只画 `glass.drawOrigOnly()` 原底兜底，不画 blur/rim。退出编辑仍走既有 `releaseEditGlassTile` 恢复原背景；未给屏外编辑磁贴新增 `BackgroundBlurDrawable`。
5) **诊断、版本与交付**：`横屏冻` 内新增 `界拒画/拒B/拒包/拆包/裁B/界B交[B<左界> 交[全局left,top WxH] zone]/编界裁/空`，随收起后缓存保留。`BuildTag.DIAG_BUILD="dev-1200"`，DEX 含 `dev-1200`（9 处）、`界裁`、`界拒画`、`裁B`、`编界裁`、`landscapeQsLeftBound`。APK `气泡胶囊 1.06.08 dev-1200.apk`，1887647 字节，sha256 `948542979624ce3c7545b41f10127b43cf8d22b559501842bfdfc5b801f89f7d`，zipalign 4B、apksigner v2/v3 通过。未 commit/tag/push（延续 dev-1170～1199 未提交工作树）。
6) **明确未改 / 验收方法**：未改系统 QS 分栏位置、ViewPager 页位移/裁剪参数、通知栈透明度/布局、详情玻璃颜色/兜底 `#74D9A9E3`、B 模糊半径/浓度/tint 默认参数及滑块蓝条绘制规则。真机覆盖安装重启 SystemUI 后：①横屏第 1 页与第 2 页（小方磁贴页）各停留 1～2s 并截图，检查 x<B 左半屏无模块磨砂/玻璃边；②经典玻璃 `经0` 与 `经1` 各看一次；③竖屏进编辑页核对 y 分界下候选磁贴无模糊/玻璃溢出；随后收起旋回竖屏用「复制等 PONG」导出，确认 `界拒画/拒B/拒包` 在界外场景有计数且对应画面左界外无越界，`界B交` 的全局 left ≥ 当时 B。

## §19.355 dev-1201 编辑边缘折射保留、收起磨砂与 AGSL 同撤、横屏通知折射恢复

**用户批准范围（2026-12-27，用户验收横屏界线「边缘界线没有问题了」，指出图二边缘取消折射、图三退回桌面先撤磨砂后留 AGSL、横竖屏通知中心效果不一样；对列出的 4 条拟改规格回复「开始」）**：横屏 `x=1200` 界线（B 计算、界外不包/拆包、`moduleVisibleLocalRect` 强制 B、B bounds/clip 裁切）原样保留，本次不改。

1) **编辑页边缘「只裁模糊、不裁折射」**：`EditAgslOverBlurDrawable.draw()` 拆成两次独立裁剪。系统模糊 `blur` 仍用 `editVisibleLocalRect`（含覆盖板裁切）求 `bClip`，在独立 `save/clipRect(bClip)/restore` 中设 `blur.bounds`（floor/ceil 局部整型矩形）并绘制，不越覆盖界线；AGSL 折射边 + Qyin 光感（`drawEditFrostedRim`）或非磨砂 `glass.draw` 改用不扣覆盖板的 `moduleVisibleLocalRect(..., minW=8f, minH=8f)` 裁剪绘制，不再被覆盖带 `clipRect` 截出无玻璃暗带；仅普通可见区为空时回退 `glass.drawOrigOnly()`。
2) **面板退回桌面磨砂与 AGSL 一起取消**：
   - 主 QS `drawMediaInner` 磨砂路：`drawBNativeBlurCenter` 前清空 `bLastMissCode`，`bMiss` 记录原因码；当拒绝原因属于 `a/att/show/anc`（透明度、附着/可见性、祖先淡出 ≤0.05）时不再回退补画 `快心`（`drawFrostedFace`）或 `全玻`（整面 AGSL），直接返回 false 交原生底；`cool/create/param/draw/hw/界裁` 等其他原因保持原回退逻辑。
   - 编辑组合层：新增 `editCompositeWithdrawReason(v)`，不以 `qsEditMode` 为前置——命中 `隐`（未附着/不可见）、`祖a`（祖先 alpha≤0.05）、`收a`（根 alpha≤0.05）、`收移`（根 translationY≥0.18 根高）、`收态`（`qsVisibleCached && !qsExpandedCached`，去掉 `addPanelActive` 限制）或 `退编`（`!qsEditMode` 且距 `editModeLastTrueAt` 超 500ms 防抖）时，`draw()` 同时停掉 blur 和 AGSL，只画 `drawOrigOnly`，并通过 `scheduleResidualEditRelease()`（主线程 16ms 后执行、120ms 节流）调用 `releaseEditGlassTile` 将仍挂在 `addPanelSaved` 的残留组合层拆回原底（修复此前 32 个 `收态 bg=EditAgslOverBlurDr` 残留）。
3) **横屏通知卡补齐与竖屏一致的折射边 + 光感**：`evaluateLandFrame` 保留 `landLastMismatch` 失配标记与 `竖帧转映射` 事件，但不再因 `srcH > srcW` 让 `buildPlan` 返回 null（`landSkipCnt` 不再增加）。`buildPlan` 在横屏且 `srcBit.height > srcBit.width` 且非实时条带（`stripBmp == null`）时做等比映射：屏宽/高取 `max(root, displayMetrics)`（sw/sh），`s = srcW / sw`，`planTexScale = s`，`planOffsetX = locX`（使 `p + offset = screenX`），`planOffsetY = (srcH - sh*s)/(2s)`（纵向在竖帧内居中取样），整张横屏 `[0,sw]×[0,sh]` 映射进壁纸帧宽度 `[0,srcW]` 且不拉伸比例、不落到负坐标；配合 shader `TileMode.CLAMP` 防边缘外采样黑边。通知原生模糊中心、liveTint、详情玻璃与滑块蓝条不动。
4) **诊断、构建与交付**：`横屏冻` 新增 `收同撤/残释/主不补/编AGSL续/编blur裁/横帧映` 及 `收末[...]`、`横帧映参[...]`；`BuildTag.DIAG_BUILD="dev-1201"`。APK `气泡胶囊 1.06.08 dev-1201.apk`，1887647 字节，sha256 `2866cb01c33af91a9bff49d6494b398aa6c6ab292d46ac3816eceef3a3221134`，zipalign 4B、apksigner v2/v3 通过，DEX 含 `dev-1201`（11 处）且无 `dev-1200`。未 commit/tag/push（延续 dev-1170～1200 未提交工作树）。
5) **复测方法**：覆盖安装并重启 SystemUI 后：①竖屏进 QS 编辑页停在第一排候选磁贴边缘截图，确认黄圈带不再有一条取消折射的暗带；②从主 QS 或编辑页直接退回桌面，录屏/连拍确认磨砂与折射同步消失、桌面无残留玻璃方块；③横屏进通知中心（可与 QS 同屏）截图，确认左侧通知卡恢复与竖屏一致的折射边和光感，且 x<1200 左栏无右侧 QS 玻璃/模糊越界；④收起后导出「复制等 PONG」，回传 `收同撤/残释/主不补/编AGSL续/横帧映` 与 `收末/横帧映参`。


## §19.356 dev-1202 B/编辑模糊停画即注销模糊区、原生关模糊参数放行、模糊区聚合器只读诊断

**用户批准范围（2026-12-28，用户引用通知卡 vs QS 磁贴折射背景结构差异回复中列出的 4 条拟改规格，并在讨论 B 模糊系统开销与 Flyme 原生模糊通用性后回复「开始吧」）**：明确不改 Flyme 私有 `MzBlurUtils` 作为 B 模糊来源，不把 B 模糊改挂 `view.background` 做结构重构，不加未实测的 `isCrossWindowBlurEnabled` 硬门控；横屏左界 `x=1200` 规则、蓝条规则、详情玻璃 `#74D9A9E3` 兜底与正常材质折射/AGSL 边缘样式均不动。

1) **模块自建 B / 编辑模糊停画即注销模糊区**：
   - 依据 AOSP 源码核实：`BackgroundBlurDrawable` 未重写 `getAlpha()`（读属性 alpha 恒为 255），`setAlpha(0)` 只把内部 `mAlpha` 置 0；`Aggregator` 过滤条件为 `mAlpha != 0 && mBlurRadius > 0 && mVisible`，过滤通过即强引用留在 `mDrawables` 并维持 PreDraw/RT 事务下发。因此统一停用动作 `parkBlurDrawable` 必须同时执行 `alpha=0` 与 `setVisible(false,false)`，用 `!isVisible` 判断是否已处于停用态避免重复计数。
   - 主 B 模糊：`bMiss`（覆盖 `a/hw/size/att/show/anc/界裁/cool/create/param/draw` 全部不画出口）统一调用 `parkBBlur(host)` 注销该 host 缓存模糊；`clearBBlurCache()` 先遍历 `bBlurCache.values` 全部注销再清 map；`drawMedia` 在 `clip==null` 或最终返回 false 时注销 `parkBBlur(host)`；横屏 `applyQsTrans` 拆包恢复 `origBg` 时同步 `parkBBlur(v)`。重画前显式 `setVisible(true,false)` + `alpha=aInt` 复活（AOSP `setAlpha` 内部自带值未变去重，移除模块侧 `bBlurAlphaApplied` map 直读直写）；`aInt<1` 归入 `bMiss(zone,"a")` 不再带 alpha=0 画 tint。
   - 编辑页组合层 `EditAgslOverBlurDrawable.draw`：在 `withdraw`、`forceHidden`、`clip==null`、`bClip==null || blurA<=0`、模糊绘制异常共五类停画分支统一 `parkBlurDrawable(blur, edit=true)`；正常画模糊前先 `setVisible(true,false)` + `alpha=glass.alpha` 复活并设置对比后的 bounds。`onBoundsChange` 仅在 bounds 变化时下发。
   - 修复一处关键残留源：`resetEditSavedAlpha` 原先无条件 `st.nativeBlur?.alpha=255`，在释放/退出编辑拆背景时使脱离 View 的模糊 Drawable 以 alpha 255 留在 Aggregator。现拆背景/释放/退出路径（默认 `parkBlur=true`）先恢复 `composite/bg/raw` alpha，最后单独 `parkBlurDrawable(st.nativeBlur)`；仅遮罩清除 `clearEditTileMask` 传 `parkBlur=false` 恢复 `alpha=255 + visible=true`。`restoreOneAddPanelTile` 移除缓存前注销 `st.nativeBlur` 与 `addPanelNativeBlur[v]`，`restoreAddPanelTiles` 清 `addPanelNativeBlur` 表前兜底注销全部残余值。
2) **通知原生模糊 hook 尊重 Flyme 关模糊参数**：`patchBlurBackground`（`NBV.setBlurBackground(bool,int,...)`）在原布尔为 `false` 或原色 `args[1]` 的 alpha 为 0 时不改 `args[1]`，直接放行原生关闭流程；`patchBlurDrawable`（`MzBlurUtils.setBackgroundBlurDrawable`，仅 NBV）在原色 `args[4]` alpha 为 0 或（`argc==10` 时）原半径 `args[1]==0` 时不改 tint/半径，直接放行。正常磨砂开启时的 tint/半径改写不变。
3) **诊断只读输出聚合器模糊区清单**：仅在 `summary()`（诊断/PONG 导出，不进 draw 循环）调用 `blurAggregatorDiagText()`：从 `qsShadeRootCached`/`qsRootCached`/`bBlurCache` 键收集最多 2 个去重 `ViewRootImpl`，只读反射 `mBlurRegionAggregator` 的 `mDrawables`（ArraySet `size()`/`valueAt(i)`），输出 `B活区[窗1:总N 模M 原K 样[模a255r16 WxH;原...]|...]`（每窗最多前 4 个样本，样本含模块/原生标记、反射 `mAlpha` 换算值、`mBlurRadius`、bounds 宽高与 visible 标记）。模块归属通过 `allModuleBlurDrawables`（创建时登记、synchronized 保护）判定，即使已从缓存 map 移除也能识别出“模块遗留”。
4) **新计数与纯内部性能优化（不改视觉）**：`bStatText` 增加 `B停消区/编停消区/原糊关放行` 三个 AtomicLong 计数。纯性能改动：`bBlurStyleSig` 改用 Long 位打包 `(rPx<<48)|(cInt<<32)|tint` 替代每帧字符串模板；`b.setBounds` 与编辑 `blur.setBounds` 先比较四个整型边界，仅在变化时调用；`landBLastSubmitInfo` 诊断串改为 200ms 节流拼接；移除 `bBlurAlphaApplied` 每帧 WeakHashMap 读写（依赖 AOSP `setAlpha` 自身去重）。
5) **未改与构建交付**：`BuildTag.DIAG_BUILD="dev-1202"`。APK `气泡胶囊 1.06.08 dev-1202.apk`，1891743 字节，SHA256 `f9bc391c4e04ad65508fb8921c9589d80bf7df7130d0887ff2a6042c0c842200`，zipalign 4B、apksigner v2/v3 通过；DEX 含 `dev-1202`（11 处）、`dev-1201`（0 处）、`B停消区`、`B活区[`、`原糊关放行`。未 commit/tag/push（延续 dev-1170～1201 未提交工作树）。
6) **复测方法**：覆盖安装并重启 SystemUI。①正常展开主 QS/编辑页确认磨砂模糊、AGSL 边缘和通知玻璃均正常；②从主 QS 或编辑页直接退回桌面/锁屏，观察锁屏大时钟与桌面无全屏灰雾、无残留模糊块；③编辑页滑出屏幕边缘再滑回，确认磁贴模糊与折射正常恢复。随后收起通知/控制中心，导出「复制等 PONG」，重点回传：`B停消区/编停消区/原糊关放行` 是否增长，以及 `B活区[` 中 `模` 的数量（收起静止后理想应为 `模0`，剩余若全为 `原` 则证明模块自建模糊已清零，残余若仍有则由 Flyme 原生 `mBackground` 产生）。

## §19.357 dev-1203 收起留影收口与横屏边界玻璃不提前回收

**用户批准范围（2026-12-28）**：针对 dev-1202 实测退回动画“模糊先消后留下网格状 QS 方块留影”与“横屏磁贴未退出左界 x=1200 就回收玻璃”两项反馈，用户先批准收起留影 4 条拟改、随后追加横屏边界问题并回复「开始，一起都改吧」，合并批准以下 6 条（合并原两轮的留影条目为统一第 4、5 条并加路径重建修复）。明确不动横屏 `x=1200` 界线值、蓝条、详情玻璃 `#74D9A9E3`、通知卡正常磨砂参数。

1) **取消横屏界外主动拆包**：`applyQsTrans` 已包 `MediaGlassDrawable` 不再因 `!mainQsWrapAllowedLand` 拆回 `origBg`（根因：拆包后 `wrapQsTile` 重包受 `isQsLightCardDrawable`/透明壳条件拦截，`拒包1078/拆包150` 导致界内残余磁贴长期只剩原生底）。玻璃保留，`drawMedia` 的 `clipRect` 继续严格把绘制裁在有效可见区内、横屏不越 `x=1200`；`landBoundUnwrap` 计数保留但恒不再增长。
2) **贴边最小尺寸门槛 + 裁切侧圆角归零**：
   - B 模糊默认 `minW/minH` 由 `80×40` 降为 `4×4`（磁贴调用同步 `4×4`，滑块由 `60×100` 降为 `4×4`）；`drawMedia` clip 与滑块 `sClip` 门槛由 `8/20×40` 统一降为 `4f`；`mainQsWrapAllowedLand` 包裹门槛由 `16f` 降为 `4f`。磁贴/滑块直至有效可见子矩形真正消失（<4px）才撤 B 模糊，不再还剩 80px 宽就提前撤中心模糊。
   - B 模糊 `bounds` 仍限制在 `clipRect` 内（SF 跨窗模糊区不越 `x=1200` 污染左通知区），对被裁切侧通过 `NativePanelBlur.setCornerRadii`（AOSP 4 参 `setCornerRadius(tl,tr,bl,br)`，顺序 TL/TR/BL/BR）将裁切角半径置 0，未裁切侧保留原 `cPx`；反射不到 4 参方法时回退 `rebuildPath`。
3) **修复 AOSP park 后路径清空隐患（顺带实证根因）**：AOSP `BackgroundBlurDrawable` 的 `setAlpha` 与 `setVisible` 源码均**不调用 `updatePath()`**，而 `setBounds` 在 `!isVisible || mAlpha==0` 时会把 `mRectPath.reset()` 清空。dev-1202 在 park（invisible）期间若 `onBoundsChange` 或重设 bounds 触发 `setBounds`，后续仅恢复 `visible+alpha` 且 bounds 未变时 `mRectPath` 永远为空，`b.draw` 直接 return（`centerOk` 却返回 true，只画空心边缘带）——形成“透明心方块”残影的又一机制。现 `drawBNativeBlurCenter` 先恢复 `visible/alpha` 再 `apply`（apply 前先算 `aInt`），并在 `styleChanged || boundsChanged || wasInvisible` 时调 4 参 `setCornerRadii`（内部触发 `updatePath()`）或 `NativePanelBlur.rebuildPath`；`EditAgslOverBlurDrawable.draw` 对 `blurWasInvisible` 同样补 `rebuildBlurPath`（底层 `NativePanelBlur.rebuildPath` 反射私有 `updatePath()`，两个 Method 均缓存复用）。
4) **面板非稳态禁止补快照磨砂与边缘（含滑块）**：新增 `mainQsPanelUnsteady(v)`（非编辑态非详情：面板不可见、祖先 alpha<0.99、或 QS 根 alpha<0.99 / `|translationY|>1` 视为非稳态；特意不单独依赖 `qsExpandedCached`，避免误伤正常静止的通知中心紧凑快设条）。主 QS 磨砂磁贴在非稳态直接 `parkBBlur` 并 `return false` 交原底（原底随 View alpha 淡出），不补 `快心` 快照磨砂、不画 `全玻`、不画 `edgeOnly` 边缘带；滑块在非稳态直接注销 B 模糊并 `restoreSliderLayersFor` 交还原生绘制（`sliderActiveDraw` 不置位故 `sliderDrawAfter` 不画边缘），且在稳态遇到 `a/att/show/anc` 未命中时也禁止 `快心` 回退（原滑块该分支会 100% 走 `快心`）。
5) **编辑收起遮罩单向粘滞、解遮不直接点亮模糊**：`editMaskReason` 拆出 `editMaskBaseReason`，`收态` 去掉对易变 `addPanelActive` 的依赖（与 `editCompositeWithdrawReason` 对齐）；`祖a/收a/收移/收态` 触发时把 `editRetractHoldUntil` 延至 `now+400ms`，粘滞期内返回 `"收粘"` 维持隐藏（计 `收拒解遮`），只有重新真正展开（`qsExpandedCached && qsVisibleCached` 且根 alpha>0.98、`|translationY|<2`）才立即清粘滞。`resetEditSavedAlpha` 的 `parkBlur=false` 分支与 `clearEditTileMask` 不再把 `nativeBlur` 恢复为 `alpha=255 + visible=true`，统一保持 park 状态，模糊留待下一帧 `EditAgslOverBlurDrawable.draw` 在 `withdraw==null` 且 `blurA>0` 时确认恢复，杜绝解遮瞬间满血闪出。
6) **新计数与构建交付**：`bStatText` 增加 `收禁补快心`（`bRetractNoSnapCnt`）、`滑收禁补`（`bSliderNoSnapCnt`）、`收拒解遮`（`bEditMaskHoldCnt`）与 `B拒因[磁:... 滑:...]`（`bMiss` 内 `bAdd("m:$zone:...")` 复用 `bStat` LongAdder，仅汇总时排序取 Top3，不进 draw 热路径拼接）。`BuildTag.DIAG_BUILD="dev-1203"`。APK `气泡胶囊 1.06.08 dev-1203.apk`，1891743 字节，SHA256 `d2a760c735b4f59880541da0a32ba205ca508f9f93bb9871fb59ffc603ca7131`，zipalign 4B、apksigner v2/v3 通过；DEX 含 `dev-1203`（11 处）、`dev-1202`（0 处）、`收禁补快心`、`滑收禁补`、`收拒解遮`、`B拒因[`。未 commit/tag/push（延续 dev-1170～1202 未提交工作树）。
7) **复测方法**：覆盖安装并重启 SystemUI。①横屏主 QS：观察第一列磁贴（最靠近 x=1200 者）左圆角完整，手指滑出/收回 QS 时磁贴玻璃持续到贴边才消失、切边笔直无内侧弧光亮楔、不再整块退回原生底；②竖屏与横屏从磨砂主 QS 退回桌面/锁屏，录屏慢放确认无 193×193 网格方块留影（慢放看 `快心` 是否归零，`B分` 中 `磁…快`、`滑…快` 第三项在退回段不再增长）；③展开页正常静止时磨砂模糊、边缘折射、蓝条与紧凑快设条（通知中心顶部非全展开 QS）磨砂均正常；④编辑页展开→退出编辑/收起遮罩，确认无 14ms 解遮回闪。收起后导出 PONG 回传 `B分`（尤其 `快` 列）、`收禁补快心/滑收禁补/收拒解遮`、`拆包`（应恒 0）、`B拒因`、`B活区`。

## §19.358 dev-1204 回退 dev-1203 正常态误伤（删非稳态开关、恢复遮罩原条件、收窄快心兜底）

**触发（用户 2026-12-28 反馈 + 10:26:01 诊断）**：dev-1203 装上后正常展开 QS 面板玻璃效果全部消失、横屏同样只剩原生底，编辑页出现满可见磁贴被误藏（`编影末 ... f=100 a=1.00 rA=1.0 ty=0 收态`、`遮史 +32ms 显收态 ×12`）。诊断铁证：`收禁补快心15451 / 滑收禁补845`、`玻画末[ConnectivityQSTileViewImpl bstop unsteady 430x429]`——dev-1203 新增的 `mainQsPanelUnsteady` 在正常静止展开态大量误判为“非稳态”，把磁贴与滑块玻璃直接停画；`editMaskReason` 的 `收态` 去掉 `addPanelActive` 后，编辑/添加面板态 `qsExpandedCached` 本为 false，导致正常满可见磁贴被误判收起而隐藏。同期数据也证明：dev-1203 中 `B分 磁17556/52/0`（快列=0）、`拆包0`（不拆包生效）、`B拒因[磁:anc52]`（正常展开 `界裁` 为 0），即“压快照留影”无需非稳态开关。

**用户批准（2026-12-28「开始，并检查修复工作都完成了吗」）后的改动**：
1) **彻底删除 `mainQsPanelUnsteady`** 及其声明、磁贴 `panelUnsteady` 分支、滑块 `sUnsteady` 分支，连同 `bRetractNoSnapCnt / bSliderNoSnapCnt / bEditMaskHoldCnt / editRetractHoldUntil` 与诊断串里的 `收禁补快心/滑收禁补/收拒解遮` 计数一并移除。正常展开/紧凑快设条/横屏/编辑页恢复按 B 模糊+边缘+liveTint 绘制。
2) **收窄快照兜底门槛**：新增 `bMissAllowsSnapshot(code) = code=="cool" || startsWith("create") || startsWith("param")`。`drawMediaInner` 与 `sliderDrawBefore` 的 `!centerOk` 分支仅在引擎自身创建/参数失败（cool/create/param）时才允许回退 `快心` 快照磨砂（及随之的全玻回退）；`a/att/show/anc/界裁/size/hw` 等一律返回 false 交原底随 View alpha 同步淡出，不补快照方块、不画空心边缘。`B拒因` Top3 诊断保留（`bAdd("m:$zone:...")`）。
3) **恢复编辑遮罩原条件**：`editMaskReason` 回退为 dev-1202 原文（`收态` 含 `&& addPanelActive`、`祖a` 阈值 0.02、删 `收粘` 与粘滞逻辑、删 `editMaskBaseReason`）；**保留** dev-1203 的“解遮不点亮模糊”：`resetEditSavedAlpha` 无论 `parkBlur` 均 `parkBlurDrawable(st.nativeBlur, edit=true)`，`clearEditTileMask` 不再 `setVisible(true)`，模糊留待下一帧 `EditAgslOverBlurDrawable.draw` 判定恢复。
4) **保留 dev-1203 已验证有效的改动**：`applyQsTrans` 不拆包（`landBoundUnwrap` 恒 0）、B 模糊/滑块 `minW/minH=4` 与 `drawMedia`/滑块 clip/`mainQsWrapAllowedLand` 门槛 4f、裁切侧圆角归零（`NativePanelBlur.setCornerRadii` 4 参 TL/TR/BL/BR）、park 后路径重建（`setCornerRadii`/`rebuildPath`，编辑 blur 也补 `rebuildBlurPath`）。未动横屏 `x=1200` 界线、蓝条、详情玻璃 `#74D9A9E3`、通知卡正常磨砂参数。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1204"`。APK `气泡胶囊 1.06.08 dev-1204.apk`，1891743 字节，SHA256 `0d0d2df49e64eb68ec5858629d7f7cb931050da19e5dc7d7fa04181a54289d4d`，zipalign 4B、apksigner v2/v3 通过；DEX 含 `dev-1204`（11 处）、`dev-1203`（0 处），`收禁补快心/滑收禁补/收拒解遮/收粘/bstop unsteady` 均为 0，`B拒因[`/`B活区[`/`原糊关放行`/`B停消区`/`主不补` 保留。未 commit/tag/push（dev-1170～1204 未提交工作树）。
6) **复测（诊断反证项）**：覆盖安装重启 SystemUI 后：①竖屏/横屏正常展开主 QS，玻璃、磨砂、边缘折射立即恢复；②编辑页与添加面板正常，不再出现满可见磁贴被藏（`编影末` 不应再有 `f=100 a=1.00 rA=1.0 ty=0 收态`，`遮史` 不应再有 `+32ms 显收态` 成排出现）；③正常展开时 `B分` 的 `成` 应持续增长、`m:磁:anc` 只在真正收起时出现；④从主 QS 退回桌面观察留影是否消除；⑤收起后 PONG 回传 `B分`（成/失/快/全/败）、`B拒因`、`B活区`、`拆包`（应恒 0）、`主不补` 与 `编遮`。

## §19.359 dev-1205 主 QS 圆角裁形、撤销裁切侧圆角归零、收起即停、编辑页只读探针

**触发（用户 2026-12-28 反馈 5 图 + 10:49:57 诊断，逐条澄清）**：dev-1204 实测仍有问题：①横屏靠近 x=1200 边线时磁贴圆角变直角；②回退桌面时透明折射最后才消失（整屏灰雾糊）；③主 QS 磁贴圆角都是直角没有切圆；④编辑页网格大面积白块/撕裂；⑤竖屏 QS 第 2 页左缘露半截邻页磁贴。用户明确回复「开始吧，不要在出错了」批准以下 4 条（其中第 3 条取舍：为避免误伤通知中心顶部紧凑 QS，只采用根 alpha / 根位移两项，不加「已可见但非展开」收态）。

1) **撤销 dev-1203「裁切侧圆角归零」**：`drawBNativeBlurCenter` 不再按 `leftCut/topCut/rightCut/botCut` 将 `tlR/trR/blR/brR` 清零，四角恒为磁贴自身圆角 `cPx`（`clipMask` 仍保留在样式签名与诊断中）；被横屏左界/可见区裁切的边只由 `canvas.clipRect` 裁直。
2) **模糊底强制按圆角裁形**：`drawBNativeBlurCenter` 调 `b.draw(canvas)` 前，在 `canvas.clipRect(clipRect)` 之后再按 `bBlurClipPath.addRoundRect(0,0,w,h, cPx, cPx)` 做 `canvas.clipPath`（新增 `bBlurRoundRect`）。系统 `BackgroundBlurDrawable` 圆角不生效时（整颗画成直角方块）也被裁成与 AGSL 边缘同半径的圆角，根治主 QS 磁贴全量直角（图3）与横屏跨界磁贴圆角变直角（图1）。
3) **主 QS 磁贴/滑块「收起即停」**：新增 `mainQsCollapseReason(v)`：`qsRootCached` 在窗且 `alpha<=0.05` 返回 `收a`、`|translationY| >= 0.18*根高` 返回 `收移`（与编辑页 `editCompositeWithdrawReason` 的收a/收移同口径）。`drawMediaInner` 的 `磁` 分区（`!editOwned`）命中即 `mainQsWithdrawCnt++`、`bMiss("磁", code, host)`（内部 `parkBBlur` 注销模糊区）并 `return false` 交原底；`sliderDrawBefore` 命中即 `mainQsWithdrawCnt++`、`parkBBlur(v)`、撤 `sliderActiveDraw` 并 `restoreSliderLayersFor(v)` 交原生。不动 `媒/详/编辑页`，不加 `qsVisible && !qsExpanded` 收态（保留紧凑 QS 玻璃）。修复回退桌面时折射/模糊一直画到窗口摘除才停（图2）。
4) **编辑页只读补盲探针（不改绘制行为）**：`drawEditFrostedRim` 每个早退分支计数——`a/show/lens/size/plan/draw`（`editRimMarkCnt`）与成功数 `editRimOkCnt`；`buildPlan` 在编辑态统计 `editPlanCallCnt`（调用）/`editPlanNoFrameCnt`（无帧）/`editPlanNotSavedCnt`（qsEditMode 但不在 addPanelSaved）/`editPlanSmallNullCnt`（25% 缩图失败）；`EditAgslOverBlurDrawable.draw` 的 `forceHidden` 分支计数 `editForceHiddenCnt`。诊断串新增 `编探[rimOkN rim[...] plan调N/无帧N/未记N/缩空N 强隐N]`（`editEnterCnt>0` 时输出）与 `主撤N`（landSummary 中）。用于定位图4 编辑页 `编采样用0/编绘0次/空571` 的根本原因（是 qsEditMode 绘制期 false、帧源空、plan 空，还是 rim 早退）。
5) **构建交付**：`BuildTag.DIAG_BUILD="dev-1205"`。APK `气泡胶囊 1.06.08 dev-1205.apk`，1862876 字节，SHA256 `8c66bf8b424377feed00157abdd1085eb7d39daa8c7c2acb48fd4af7a4917eca`，zipalign 4B、apksigner v2/v3 通过；`classes.dex` 含 `dev-1205`（11 处）、`dev-1204`（0 处），含 `主撤`/`编探`/`rimOk`/`强隐`。未 commit/tag/push（延续 dev-1170～1204 未提交工作树）。
6) **复测方法**：覆盖安装并重启 SystemUI。①主 QS（竖屏）磁贴/滑块四角为圆角、不再出现直角方块（模糊底与 AGSL 弧同形）；②横屏主 QS 第一列靠近 x=1200 的磁贴圆角保持完整、只被界线裁直；③从主 QS 回退桌面/锁屏，录屏确认折射与模糊同步消失，无整屏灰雾残留；④进编辑页停留/滑动后退回，导出诊断（收起后 PONG）重点回传：`编探[rimOk… rim[...] plan调…/无帧…/未记…/缩空… 强隐…]`、`编采样/编绘/编遮/空`、`主撤`、`B分`、`B拒因`、`B活区`；⑤图4 白块仍出现时请带「停留时还是滑动时、停手后是否恢复」描述。

## §19.360 dev-1206 主 QS 收起判据改整窗根、整边小裁切吸附、编辑蒙遮改画原底

**触发（用户 2026-12-28 实测 dev-1205 回传 5 图 + 11:33:13 诊断）**：①图二 上划折叠组合后音量/亮度条底部被切一条边（与正常透明折射图三逐像素对比：仅底部 y=754–755 两条横线，整条玻璃短 2px）；②图三 为正常透明折射滑块样式（对照基准）；③图四 QS 添加面板快速上划越界后磁贴呈半透明白块残留；④图五 下拉通知中心时顶部 QS 磁贴无折射、组合面板上下滑动时 QS 折射一闪回退系统样式。诊断铁证：`主撤20443`、`B因[磁:收a ConnectivityQSTileViewImpl 430x429 龄27939ms]`、`B分 磁17715/19349`、`编探[rimOk4376 plan调4757/无帧0/未记381/缩空0 强隐4173]`、`编遮 …` 收起后归零、`收同撤0/残释0`、`界拒画41540/裁B5539`。

1) **主 QS「收起即停」改认整窗根**（修图五无折射 + 滑动闪回）：`mainQsCollapseReason` 不再用 `qsRootCached`（通知中心紧凑态/上下滑动时其 alpha 常为 0，导致 20443 次误撤：磁贴/滑块被 `bMiss("磁","收a")` 交原底、`parkBBlur` 注销模糊区，表现就是顶部 QS 磁贴只剩系统白样式、滑动时一闪回退）。现只认整窗根 `qsShadeRootCached`（NotificationShadeWindowView）：`alpha≤0.05` → `窗a`；`|translationY|≥0.18*窗高` → `窗移`；`qsRootCached` 仅在整窗根也已开始淡出（`alpha<0.985`）时作为补充信号返回 `收a/收移`，绝不单独触发。`drawMediaInner` 的 `磁` 分区（`!editOwned`）与 `sliderDrawBefore` 仍走同一判定与停画动作（`bMiss`/`parkBBlur`/`restoreSliderLayersFor`）。新增按码分计数 `mainQsWithdrawKindCnt` 与 `noteMainQsWithdraw(code)`，诊断 `主撤N(码…)` 输出 `窗a/窗移/收a/收移` 分布。
2) **整边小裁切吸附 ≤6px**（修图二滑块/卡片底边被切 1~2px）：`moduleVisibleLocalRect` 在求完「画布 clipBounds ∩ getGlobalVisibleRect ∩ 屏」后，把与整边相差 ≤6px 的边吸附回整边（`left≤6→0 / top≤6→0 / right≥w-6→w / bottom≥h-6→h`），再执行横屏左界 `x=1200` 强制裁剪与 `minW/minH` 门槛。只影响几乎整条边均可见时的取整/父容器 1~2px 小缺口；横屏界线、覆盖板、编辑界线等真实大裁切不变。
3) **编辑页蒙遮磁贴改画系统原底**（修图四「透明残留」）：`applyEditTileMask` 不再把 `composite.alpha` 压 0（此前 `EditAgslOverBlurDrawable` 同时 `forceHidden=true` 且 alpha=0，`draw()` 直接 return → 蒙遮磁贴整块变透明洞，越界/被覆盖处只剩半透明残影），只设 `forceHidden=true` 并 park `nativeBlur`；`EditAgslOverBlurDrawable.draw()` 的 `forceHidden` 分支在 `parkBlurDrawable` 后改为 `glass.drawOrigOnly(canvas)` 画原底，由画布裁剪/覆盖板/祖先 alpha 自然消隐；`clearEditTileMask`/`resetEditSavedAlpha` 仍恢复 `forceHidden=false` 与 alpha 255。
4) **构建交付**：`BuildTag.DIAG_BUILD="dev-1206"`。APK `气泡胶囊 1.06.08 dev-1206.apk`，1862876 字节，SHA256 `1f5c18f408437e2200a92716ff32d8aa4248253a765539d8f76e8c82b09f9741`，zipalign 4B、apksigner v2/v3 通过；`classes.dex` 含 `dev-1206`（11 处）、`dev-1205`（0 处），含 `窗a`/`窗移`。未 commit/tag/push（延续 dev-1170～1205 未提交工作树）。
5) **复测方法**：覆盖安装并重启 SystemUI。①下拉通知中心（不展开 QS）确认顶部连接卡/亮度/蓝牙磁贴有透明折射，来回拖动组合面板/通知列表无「闪回系统白样式」；②上划折叠组合后看音量/亮度条与连接卡底边是否还有 1~2px 切边；③进 QS 编辑页添加面板快速上划越界，确认界线外半透明白块残留消失；④收起后导出「复制等 PONG」回传 `主撤N(...)`（正常应只有 0 或仅收起瞬间少量 `窗a/窗移`）、`B分`、`B拒因`、`编探`、`编遮`。

## §19.361 dev-1207 详情换色仅限详情窗、编辑页磁贴免收态蒙遮、阻断祖先只读探针

**触发（用户 2026-12-28 实测 dev-1206 回传 4 图 + 12:31:05 诊断）**：①图一 12:28 下拉通知中心时连接卡/滑块/通知卡玻璃基本正常；②图二 下拉过渡动画帧里连接卡呈紫粉（逐像素采样 (500,470)=(179,155,172) ≈ `#AA D9A9E3` 叠暗底），其他磁贴仍是系统白样式 + 蓝滑块；用户追问「粉色我们自己过渡动画改的是哪里」，已答位置（`detailMorphColor=0x74D9A9E3`、`applyDetailMorphOne`、`registerDetailSubstrateBackground` 由 `View.setBackground` 钩子 `registerDetailSubstrateBackground(v,d,"bgset")` 写入），并获「开始」批准 3 条；③图三 下拉完成后黄圈「勿扰模式」宽卡仍是系统白色，同排「屏幕旋转/移动热点」也偏白，诊断 `B拒因[磁:anc1589 hw2 滑:anc468]`、`玻画末[ConnectivityQSTileViewImpl bstop anc 430x429 龄88165ms]`、`B因[磁:anc CornerAlphaOptimizedImageButton 99x99 龄88141ms]`、`主不补1591`；④图四 编辑页添加面板快速上划越界后黄圈 4 块磁贴呈半透明白残影，诊断 `编遮=藏64/显36/裁32/祖0/收32/板0/隐0`、`编影末[… 收态 f=100 a=1.00]` 多条、`遮史[+56ms 显收态 …]`；过渡时间线 `配色=bgset 动画中+571ms GradientDrawable #AAFFFFFF->#74D9A9E3 n=2`、ghost 容器 `GhostedViewTransitionAnimatorController$WrappedDrawable`（DecorView.ov FrameLayout 430x430@88,340）。

**用户批准（2026-12-28「开始」）后的改动**：
1) **详情紫粉换色只限详情窗内**：新增 `isInShadeQsWindow(v)`（沿 parent 14 层判断是否命中整窗根 `qsShadeRootCached/qsRootCached` 或类名含 `NotificationShadeWindowView` 的祖先）；`registerDetailSubstrateBackground` 在 `whiteSwapSuppressed` 判定后新增 `if (isInShadeQsWindow(v)) return`。QS 展开/收起过渡动画的 ghost 形变层（DecorView.ov 内 `WrappedDrawable`）即使走 `View.setBackground` 钩子也不再被写入 `#74D9A9E3`，交透明折射/系统原底；详情窗 `LaunchableFrame / root_tile_dialog / tile_detail / dialog_layout` 路径不变（`morphcolor restore / wbg restore` 仍照常）。
2) **阻断祖先只读探针 + 主裸解除展开限制**：新增 `editAncestorBlockerInfo(v)`（返回祖先链上第一个 `alpha≤0.05` 的 View 描述 `简单类名:资源名 a=xx lvN`）与字段 `bAncBlockerInfo`；`drawBNativeBlurCenter` 的 `anc` 分支在 `bMiss(zone,"anc",host)` 前记录该探针（判定本身不改，不动 `editAncestorAlpha`，避免真淡出被放行留下模糊影子）。诊断 `B因[... 龄Nms]` 追加 ` 祖[...]`；` 主裸[$qsBareInfo]` 去掉 `qsExpandedCached &&` 条件，收起后也能输出裸磁贴探测结果，用于定位图三「勿扰模式」宽卡被哪一层祖先 α 阻断。
3) **编辑页容器内磁贴不计「收态」**：新增 `isInEditContainerHost(v)`（沿 parent 14 层查类名/资源名含 `qscustomizer / qs_customize / edit_container / tile_edit / add_tile_panel / addpanel`）；`editCompositeWithdrawReason` 的 `收态` 行改为 `qsVisibleCached && !qsExpandedCached && !isInEditContainerHost(v)`，`editMaskReason` 改为 `qsVisibleCached && !qsExpandedCached && addPanelActive && !isInEditContainerHost(v)`。`祖a/收a/收移/隐/退编` 及编辑界线/覆盖板蒙遮保留不变。编辑页/添加面板内满可见磁贴不再被 `收态` 误蒙（dev-1206 `收32`）。
4) **构建交付**：`BuildTag.DIAG_BUILD="dev-1207"`。APK `气泡胶囊 1.06.08 dev-1207.apk`，1862876 字节，SHA256 `885dff449480338de5a54f6f90c0cd225b6a0880695258cf90397a9bac81ad23`，zipalign 4B、apksigner v2/v3 通过；`classes.dex` 含 `dev-1207`（11 处）、`dev-1206`（0 处）。未 commit/tag/push（延续 dev-1170～1206 未提交工作树）。
5) **复测方法**：覆盖安装并重启 SystemUI。①下拉通知中心过渡动画（可录屏慢放截帧）确认连接卡/磁贴不再出现紫粉，走透明折射或系统原底，动画结束主 QS 正常玻璃；②展开完成看「勿扰模式」宽卡与同排屏幕旋转/热点是否玻璃化；③进 QS 编辑页添加面板快速上划越界，确认界线外磁贴不再半透明白残影，正常磁贴不加蒙遮；④收起后「复制等 PONG」回传：`B因[... 祖[...]]`（重点看 `anc` 项阻断祖先是谁）、`主裸[...]`、`编遮`（`收` 应降为 0 或极少）、`编影末`（不应再有 `收态`）、`配色=`（过渡动画不应再有 `#AAFFFFFF->#74D9A9E3`）、`主撤`、`B分`。

## §19.362 dev-1208 过渡玻璃统一接管（形变层/系统弹窗/QS 过渡/ghost/间隙卡 → 折射玻璃 + GlassStyle 共用设置）

**触发（用户 2026-12-28 实测 dev-1207 反馈 + 13:04:32 诊断 + 13:09 截图）**：dev-1207 装上后用户反馈「我们自己的粉色动画效果没有了，变成系统的白色了」——因为 dev-1207 的 `isInShadeQsWindow` 早退只是不再染粉，露出系统 `#AAFFFFFF` 白底，并非玻璃。用户发来桌面粉色系统弹窗截图（「继续增大耳机音量？」黄圈标注）追问「找的到这块粉色的，我们hook在哪里的吗？」，已定位为 `detailMorph` 换色链路写入（`LaunchableFrameLayout`/`dialog_layout` 的 `#AAFFFFFF -> #74D9A9E3`）。随后用户要求「把所有过渡的动画都由我们接管，都变成我们的折射玻璃背景和我们的共用设置」，并批准 6 条拟改后回复「开始，看看效果；先备份需要改动的代码文件，如果出问题可以回溯和比对；清理资料库，把旧的过时的都清理一下」。改动前已把 `ShadeGlassSkin.kt`/`BuildTag.kt`/规格原文复制到主目录 `回溯点 dev-1207/`（`*.dev-1207`，sha256 记于该目录 `说明.txt`）。

**已批准并实现（6 条）**：
1) **统一「过渡玻璃」入口 `attachTransitGlass(v, why, origOverride)`**：把过渡宿主背景换成 `MediaGlassDrawable(v, orig, null)`，绘制走既有 `drawMedia/drawMediaInner`：磨砂档 = 系统实时模糊中心 + AGSL 边缘带 + Qyin 光感，透明/纹理档 = 整面 AGSL 折射；参数全读 `GlassStyle` 共用设置（`enabled/lensOn/classicGlass/liveTint/gpuParams/radiusDp/qyinOn` 等），不再写死粉紫/白色。新增 `transitHostSet`（弱引用集合）+ `isTransitGlassHost(v)`；`drawMedia` 对过渡宿主按整面（`isDetail`）绘制；`drawMediaInner` 新增 `transitGlass/specialGlass`：`targetB` 追加 `|| transitGlass`，跳过 `isShown` 检查（`checkShown=!specialGlass`），`bZone` 归入 `"详"`（不走主 QS `mainQsCollapseReason` 撤画）；`defaultCardRadius` 对过渡宿主按 0.06 短边。
2) **形变层/系统弹窗/QS 过渡接管**：`registerDetailSubstrateBackground` 撤销 dev-1207 的 `isInShadeQsWindow` 早退；不再执行 `#74D9A9E3` 换色（`applyDetailMorphTree/applyDetailMorphOne` 改为调 `attachTransitGlass`，只在 `transitBgEligible(近白背景)` 时接管）；`recolorDetailSubstrate` 多拍扫描同步走 `applyDetailMorphTree` 挂玻璃。已在过渡玻璃登记的宿主被系统写回普通背景时自动摘登记并按新底重判。`clearDetailAncBg` 遇到过渡玻璃祖先时让其让位为透明（`ColorDrawable(0)`），避免与详情 `MediaGlassLayerView` 两层玻璃叠加；`wrapQsTile`/`onTileBackgroundChanged`/`onTileBackgroundChanging` 对 `inTransitWrap` 或过渡宿主直接跳过，防止形变层/ghost 被误登记成主 QS 磁贴。
3) **Ghost 快照层接管**：`ghostTintUnit` 不再给 `WrappedDrawable` 设粉色 `SRC_IN` 滤色，改为 `attachTransitGlass(v, "ghost:$where", origOverride = bg)` 把 ghost FrameLayout 背景换成玻璃（原快照留作 fallback，`transitGhostOrigBg` 记账）；`ViewGroupOverlay.remove(View)` 钩子命中 ghost/过渡宿主时 `detachTransitGlass` 还原原快照背景并摘登记。纯 Drawable overlay ghost（无 View 宿主）保留滤色兜底但颜色改读 `transitTintColor`（`notifStyleTint`：磨砂开=liveTint，否则 snapshotTint）。`closeRestoreRunnable` 追加 `restoreTransitGlass()`：仅还原已不可见/已卸窗的过渡宿主，仍可见的继续留玻璃。
4) **QS 过渡恢复接管**：见第 2 条（撤早退后 QS 整窗内的形变层/过渡层同样走 `attachTransitGlass`，不再白也不再粉）。
5) **兜底平涂统一读 GlassStyle**：新增 `transitTintColor(ctx) = notifStyleTint(ctx)`；`detailSnapshotFallback`、`drawDetailGlassFallback`、通知卡兜底 `applyNotifGlassFallback` / `drawNotifCardBase`、`ghostTintOne` 滤色、`applyGapWhiteOne`（间隙白卡改为直接 `attachTransitGlass(v,"gap:$stage")`，不再平涂紫粉）全部改读共用设置。停用的旧 `whiteSwapColor/detailMorphColor/ghostTintFilter` 常量仅留作休眠兼容不再参与活动绘制路径。
6) **诊断与构建交付**：新增 `transitionGlassSummary()` → summary 追加 ` 过渡玻璃=挂N/释N/败N/画N/未N 末[...] 留N`（最近宿主含原底类名/尺寸/GlassStyle 兜底色）；保留 `配色=`（内容改为 `… 过渡玻璃 挂N …`）、`ghost=`（内容改为 `见N/玻N/已/新 …`）；新增 trace 关键字 `tglass 挂 / tglass 未画 / tglass 释 / gapwhite … 过渡玻璃 / ghost玻`。`BuildTag.DIAG_BUILD="dev-1208"`。APK `气泡胶囊 1.06.08 dev-1208.apk`，1862876 字节，SHA256 `3c649fe65bd8c96ababa8a60790f1412a04f8e913d8738d14bb0f7eafdb3321c`，zipalign 4B、apksigner v2/v3 通过（证书 CN=DynamicIsland）；`classes.dex` 含 `dev-1208`（11 处）、`dev-1207`（0 处），含 `过渡玻璃=挂`/`过渡玻璃`/`tglass 挂`/`ghost玻`/`gap:$stage 过渡玻璃`。未 commit/tag/push（延续 dev-1170～1207 未提交工作树）。
**边界不变**：不越横屏 `x=1200` 与竖屏编辑界线；关闭/退出/回收时还原系统原背景链；不动胶囊共用 `GlassStyle` 配置本体；`GlassStyle.enabled/lensOn` 关闭时 `MediaGlassDrawable` 自动回退原背景（`drawOrigOnly`）；`GlassGpu` 不可用或 plan 失败时不崩，回退原底并在诊断 `未N/tglass 未画` 计数。
7) **复测方法**：覆盖安装并重启 SystemUI。①展开/收起通知中心与 QS 过渡动画（可录屏慢放截帧）：磁贴/连接卡/滑块形变层应为透明折射玻璃（磨砂档=模糊中心+边缘带），不再出现紫粉 `#74D9A9E3` 也不出现整块系统白；②调整胶囊「清透度/浓度/自定义色」后重复①，过渡玻璃应随之变化（共用设置生效）；③调高/调低耳机音量触发系统弹窗（如「继续增大耳机音量？」）与蓝牙/Wi-Fi 详情开合，确认弹窗/形变层为玻璃背景，弹窗文字可读；④详情打开后无两层玻璃叠加（祖先让位透明）；关闭后原背景正常恢复；⑤收起后导出「复制等 PONG」回传：`过渡玻璃=挂N/释N/败N/画N/未N 末[...]`、`配色=`（应无 `#AAFFFFFF->#74D9A9E3`）、`ghost=`/`ghost史=`（ghost 行应为 `ghost玻`）、`tglass 挂/未画` 事件；若 `挂` 增长但 `画` 不增长，看 `末[...]` 的宿主与 `B因/B拒因` 定位是 gate/无帧/模糊建失败哪一路。

## §19.363 dev-1209 紧凑 QS 磁贴宿主失配自动补扫（下拉通知中心不再停系统白底，不等点一下）

**触发（用户 2026-12-28 实测 dev-1208 回传截图 + 13:33:46 诊断）**：下拉通知中心后顶部 QS 磁贴（连接卡灰白、亮度/音量条系统蓝）仍是系统原色，点一下才变我们的玻璃折射；下方通知卡/媒体卡已正常。诊断铁证：①summary 无 `过渡玻璃=` 字段（`transitAttachCnt=0`）→ 与 dev-1208 过渡玻璃链路无关，走主 QS 磁贴包裹链；②`QS1` 结构采样：展开 +266ms `ConnectivityQSTileViewImpl 430x429` 背景为 `MediaGlassDrawable`，+626ms 同一节点变 `RippleDrawable`；③整个手势窗 `bg…[换底]` 记录里没有这条 `MediaGlass→Ripple`（若走 `View.setBackgroundDrawable` 会按 `isTraceStateTarget=ConnectivityQS` 记 `[QS背景]` 并附 `bgstack` 栈）→ 不是 `restoreQsTrans()`、也不是同实例被系统重设背景，而是紧凑卡的宿主 View 实例被系统重建/换新，旧实例（在 `qsTileTargets` 内）已不可见；④展开 +606 / +775 / +867ms `SquareQSTileViewImpl` 4块/2块 `MediaGlass↔CustomSmoothCorner` 拉锯；⑤`磁贴探=展开+600 ConnectivityQSTile 430x430 … bg=RippleDrawable#FFFFFFFF`；⑥`透=开 过=3759 块=96`：`applyQsTrans` 每帧都在跑旧名单，补不到新实例；`B拒因[磁:anc1244]` 的 `mz_qs_root a=0.00` 是隐藏展开页空转，非本次主因。

**用户批准（2026-12-28「开始」）后的改动（3 条）**：
1) **可见裸露卡节流补扫**：`enforceQsState` 的可见分支（非编辑态）新增 `tightRescanVisibleQs(now, becameVisible)`：当 `qsTileTargets` 里没有任何「在窗、isShown、VISIBLE 且 `visibleFraction>0.02`、背景为 `MediaGlassDrawable`」的磁贴时（说明目标失配或名单为空），按 **300ms 节流** 调 `probeQsNow()` + 立即 `applyQsTrans()`；每个可见窗口（`becameVisible` 重置）最多 12 次；`clearAllQsState` 同步清零节流窗口。只遍历现有目标列表，不做额外全树遍历（BFS 只由 `probeQsNow` 做一次）。
2) **新实例即时收口行为不变 + 计数**：`onTileBackgroundChanged` 命中非名单内（`!known`）的 QS 磁贴类并 `wrapQsTile` 成功时计入 `qsHookNewTileCnt`（`wrapQsTile` 原本已把新实例写入 `qsTileTargets/qsTileSaved`，不改口径）。
3) **只读探针 + 构建**：summary 追加 ` 紧补=探N/包N/拒N/钩新N` + ` 末[第N次 包+N 玻璃N 裸[类名:资源名 尺寸 f=.. bg=..]]`（`qsTightInfo`）；`QS1` 结构采样节点名后追加实例 hash（`#xxxxxxxx`）用于区分实例换新；新增 trace 关键字 `紧补 第N次 包+N 玻璃N ...`。`BuildTag.DIAG_BUILD="dev-1209"`。APK `气泡胶囊 1.06.08 dev-1209.apk`，1862876 字节，SHA256 `c7b73957345e2765ea29826ef9e5bbf93d27ddaf215ab49b1fa785dc44c56a26`，zipalign 4B、apksigner v2/v3 通过（证书 CN=DynamicIsland）；`classes.dex` 含 `dev-1209`（11 处）、`dev-1208`（0 处），含 `紧补=`。未 commit/tag/push（延续 dev-1170～1208 未提交工作树）。
**边界不变**：不改 `GlassStyle` 共用设置/绘制口径/横屏 `x=1200` 与竖屏编辑界线/过渡玻璃链路；`probeQsNow` 仅在任何玻璃磁贴都不在屏时触发，正常可见玻璃态零额外开销。
4) **复测方法**：覆盖安装并重启 SystemUI。①下拉通知中心后**不点任何磁贴**，看顶部连接卡/亮度/音量条是否在动画结束约 0.3～0.6s 内自动变我们的折射玻璃（不再停系统白底）；②展开/收起 QS、横竖屏切换、进出编辑页，确认不再闪回系统白；③收起后导出「复制等 PONG」回传：`紧补=探N/包N/拒N/钩新N 末[...]`（正常下拉一次应见 `探1~2/包≥1/拒0`）、`QS1` 行的实例 hash（若前后不同即证实例被系统换新）、`磨砂QS`、`B分`、`过渡玻璃=`。

## §19.364 dev-1210 紧凑态 QS 可见判据修正（不再误判不可见整批 restoreQsTrans）+ 失联只读探针

**触发（用户 2026-12-28 实测 dev-1209 回传 13:49:54 诊断，反馈「还是一样」）**：诊断铁证：①`透=关 过=1823 块=96`、`紧补=探0/包0/拒0/钩新165`——dev-1209 的 `tightRescanVisibleQs` 只在可见分支执行，`qsVisible` 一整段被判 false，可见分支没进，所以补扫一次没触发；②`动画史` 13:49:48.752（+617ms）同一毫秒整批换底：`SquareQSTileViewImpl×N / ConnectivityQSTileViewImpl#7cf6b9c 430x430 / QsMediaView / QSTileViewImpl / DeviceCenterQSTileViewImpl / album_art` 全部 `MediaGlassDrawable>原底 [换底]/[QS背景]`、紧随 `wbg restore n=0`——正是 `enforceQsState` 的 **else 分支（`qsVisible==false`）调 `restoreQsTrans()`（L11360，遍历 `qsTileSaved` 整批 `v.background = orig`，`tileBgSelf` 防重入）**，不是 dev-1208 过渡玻璃链（`过渡玻璃=挂1/释0/画3` 仅 gap SplashScreenView）；③`QS探 根=MzQSContainerImpl:mz_quick_settings_container 1080x2400@0 格=无 展=否`——紧凑态下 `qsRootCached` 的 `isShown/visibility` 不为真（`tall` 假→`展=否`），`rootVisible` 假；96 个 `qsTileTargets` 也都不满足「attached+isShown+VISIBLE+fr>0.02」，`anyTargetVisible` 假 → `qsVisible=false` → 每帧走 else，玻璃被打回系统白底直到点一下触发详情/重扫。同一 View 实例（`#d98a8d1`）由 `restoreQsTrans` 改回所以无 setBackground 钩子重包。

**用户批准（2026-12-28「开始，格检查逻辑链路，并修复」）后的改动**：
1) **可见判据补紧凑态（主修复）**：`enforceQsState` 的 `qsVisible = rootVisible || anyTargetVisible` 追加 `shadeCompactVisible`：整窗根 `root`（NotificationShadeWindowView）`isAttachedToWindow && isShown && visibility==VISIBLE && alpha>0.05f && (height<=0 || |translationY|<height*0.18f) && visibleFraction(root)>0.05f` 且 `!isKeyguardLocked()`（复用 dev-1206 `mainQsCollapseReason` 的窗a/窗移收起阈值；锁屏不参与，防误判）。命中且 `rootVisible/anyTargetVisible` 均假时计 `qsCompactVisibleCnt`（诊断 `紧根N`）。收紧判定链：不再因 `qsRootCached` 在紧凑态不可见/旧目标失配而误走 else 整批 `restoreQsTrans()`；`qsVisible` 由 false→true 的首帧 `becameVisible` 会走既有 `probeQsNow()+applyQsTrans()` 重扫并重包，后续若仍无在屏玻璃磁贴由 dev-1209 `tightRescanVisibleQs` 300ms 节流兜底。
2) **只读失联探针 `noteQsLost(why, q, root)`（1s 节流）**：记录触发源（`不可见/清根/门控关`）+ `q` 的类名/资源名/尺寸/`sh`/`vis`/`alpha`/`fr` + 整窗根 `[sh/a/ty/fr/key]` + `qsTileTargets` 各可见条件通过数 `块N[att/显/vis/fr/玻]` + 2 条样例（类名 尺寸 v f bg）；在 else 分支 `restoreQsTrans()` 前、清根、门控关三处调用；summary 追加 ` QS失联[...]`，`紧补=` 追加 `/紧根N`；trace 关键字 `QS失联`。
3) **去重补探**：`tightRescanVisibleQs` 在 `becameVisible` 首帧只清零窗口并 return（该帧 enforce 已做过 probeQsNow+applyQsTrans），避免同帧双 BFS。
4) **构建交付**：`BuildTag.DIAG_BUILD="dev-1210"`。APK `气泡胶囊 1.06.08 dev-1210.apk`，1866972 字节，SHA256 `3ed6fc06169215ef3f068495d6708d1b70dae9a87e51b8c1e6207957ad144cf9`，zipalign 4B、apksigner v2/v3 通过（证书 CN=DynamicIsland）；`classes.dex` 含 `dev-1210`（11 处）、`dev-1209`（0 处），含 `QS失联`/`紧根`。改前备份 `回溯点 dev-1209/`（含说明.txt/sha256），资料库删 dev-1209 APK 与旧回溯点。未 commit/tag/push（延续 dev-1170～1209 未提交工作树）。
**边界不变**：不改 GlassStyle 共用设置/绘制口径/横屏 `x=1200` 与竖屏编辑界线/过渡玻璃链/胶囊逻辑；`restoreQsTrans` 语义不变（真正收起/清根/门控关时照常还原）。
5) **复测方法**：覆盖安装并重启 SystemUI。①下拉通知中心后不点任何磁贴：顶部连接卡/亮度/音量条应在动画结束立即为折射玻璃；展开/收起/横竖屏/编辑页反复确认不闪回系统白；②锁屏下确认不误套/不卡顿；③收起后导出「复制等 PONG」回传：`紧补=探N/包N/拒N/钩新N/紧根N 末[...]`（正常下拉 `紧根` 应增长、`QS失联` 应为空或仅收起瞬间）、`QS失联[...]`（若仍有：看 因/q/根/块 哪一条件）、`QS探 透=/块=`（应为 `透=开`）、`磨砂QS`、`B分`、`过渡玻璃=`。

## §19.365 dev-1211 紧凑态可见判据去掉拖拽位移阈值（下拉/收起动画中不再按 translationY 误判收起）

**触发（用户 2026-12-28 对 dev-1210 追问「没事换什么新？」并要求「修复」）**：dev-1209 实例 hash 已证伪「系统换新/重建实例」旧推断（同实例 `#d98a8d1` 被 `restoreQsTrans()` 整批还原）；dev-1210 的 `shadeCompactVisible` 仍保留 `mainQsCollapseReason` 的 `|translationY|<0.18×窗高` 收起阈值，下拉拖拽/回弹动画中整窗根随手指平移超过 18% 窗高时会把当帧误判为「已收起」→ 触发一次 `restoreQsTrans()` 把玻璃还原，松手后再重包（闪一下/停白风险）。收起停画已由 `mainQsCollapseReason`（窗a/窗移）单独负责，无需视图还原层面再按位移判隐。

**改动（1 处，仅 ShadeGlassSkin.kt）**：`enforceQsState` 的 `shadeCompactVisible` 改为：
`sr.isAttachedToWindow && sr.isShown && sr.visibility==VISIBLE && sr.alpha>0.05f && (visibleFraction(sr)>0.05f || dragging)` 且 `!isKeyguardLocked()`，其中 `dragging = lastShadeTouchAt>0 && now-lastShadeTouchAt<500ms`。即：整窗根真正不在屏（alpha≤0.05 或可见比例≤0.05）或锁屏才判隐；拖拽中整窗根只要在窗/在屏/未淡出就维持 QS 可见，不再被平移阈值打断。`qsVisible`、`noteQsLost`、`tightRescanVisibleQs`、`restoreQsTrans` 语义与绘制/共用设置/界线口径均不变。
**构建交付**：`BuildTag.DIAG_BUILD="dev-1211"`。APK `气泡胶囊 1.06.08 dev-1211.apk`，1866972 字节，SHA256 `0a3e5a88385a39d0673e61ed4eaf4ccbf595b5458eb3f7a77a3fa738a6421ee9`，zipalign 4B、apksigner v2/v3 通过（证书 CN=DynamicIsland）；`classes.dex` 含 `dev-1211`（11 处）、`dev-1210`（0 处）。改前备份 `回溯点 dev-1210/`（含说明.txt/sha256），资料库删 dev-1210 APK 与回溯点 dev-1209。未 commit/tag/push（延续 dev-1170～1210 未提交工作树）。
**复测方法**：覆盖安装并重启 SystemUI。①从桌面下拉通知中心（慢拉、中途停顿、快速下拉三种都试）：顶部连接卡/亮度/音量条应全程为我们的折射玻璃，不闪回系统白底；②不点任何磁贴直接收起，再下拉确认；③锁屏不解锁确认不误套；④收起后导出「复制等 PONG」回传：`QS失联[...]`（正常下拉应为空，仅完全收起后可能出现一次且 因=不可见）、`紧补=探N/包N/拒N/钩新N/紧根N 末[...]`、`QS探 透=`。

## §19.366 dev-1212 整窗根缓存自愈（不再把 qs 容器/隐藏旧根写进 qsShadeRootCached，系统白底不再常驻）

**触发（用户 2026-12-28 实测 dev-1211 回传 14:12:55 诊断并反馈「看到系统白底了吗？一直存在」）**：诊断铁证：①`QS失联[因=不可见 q=MzQSContainerImpl:mz_quick_settings_container 1080x2400 sh=0 vis=0 a=1.00 fr=1.00 根[sh=0 a=1.00 ty=0 fr=1.00 key=0] 块96[att96/显0/vis0/fr0/玻62]]`——`根`（整窗根变量）的各项属性与 `q`（MzQSContainerImpl）完全一致，且 `块96` 全部 attached——整窗根缓存被写成了 qs 容器本身（非窗口根）；②`紧补=探10/包0/拒10/钩新265/紧根64 末[第1次 包+0 玻璃0 裸[无在屏裸目标]]`——tightRescan 有跑但 probe 找不到可包目标；③+680ms 整批 `MediaGlass>原底` 又是 `restoreQsTrans()`；④`根换=1`。根因链：旧 NotificationShadeWindowView 被摘、新 NBW 尚未 isShown 的空档帧进 `enforceQsState` 的 `!root.isAttachedToWindow` 重找分支，原回退链中间项 `?: qsRootCached?.takeIf{attached}` 命中 MzQSContainerImpl 并写入 `qsShadeRootCached`；之后 `root.isShown` 恒 0 → `qsVisible` 恒 false → else 整批 `restoreQsTrans()` 还原玻璃，且可见分支永远不进、probe/tightRescan 都不跑，直到点一下触发重扫才重置——这就是「系统白底一直存在」；同时 `probeQs` 的 `shRoot = attachedShade ?: shadeRoot ?: qsShadeRootCached ?: root` 同样可能把非窗口根持久化。

**改动（仅 ShadeGlassSkin.kt，3 处）**：
1) **新增 `pickShadeWindowRoot()`**：只从真正的窗口根（`parent !is View`）里挑——优先「在窗且在屏的 NotificationShadeWindowView」→「在窗 NBW」→「在窗且在屏的窗口根」，绝不返回 qs 容器。
2) **`enforceQsState` 头部缓存自愈 + 重找分支收紧**：`root0.parent is View`（被污染成非窗口根）时用 `pickShadeWindowRoot()` 重挑并写回 `qsShadeRootCached/shadeRoot`、`attachQsPreDraw`、`rootRebindCnt++`；若 `root0` 是 NBW、attached 但 `!isShown`，每 500ms 节流检查是否存在另一条在屏 NBW，有就切过去（记 trace `根换 NBW#hash`）；`!root.isAttachedToWindow` 重找分支删除 `qsRootCached?.takeIf{attached}` 回退，改为 `dt 根 ?: pickShadeWindowRoot()`，`nr==null` 时保留原缓存直接 return（不再 `clearAllQsState()`、也不污染缓存）；成功重找时同步 `shadeRoot`。
3) **`probeQs` 的 `shRoot` 收紧**：`attachedShade` 改用 `pickShadeWindowRoot()`；`shRoot` 去掉 `shadeRoot` 回退；仅当 `shRoot.parent !is View` 时才写 `qsShadeRootCached/shadeRoot/attachQsPreDraw`；`noteQsLost` 的 `q`/`根` 增加类名+实例 hash、`根` 增加 `wr`(是否窗口根)/`att`/`vis`，便于下轮复核。
**边界不变**：不改 `GlassStyle` 共用设置/绘制口径/横屏 `x=1200` 与竖屏编辑界线/过渡玻璃链/胶囊逻辑；`restoreQsTrans` 语义不变（真正收起/清根/门控关时照常还原）；`qsVisible/shadeCompactVisible/tightRescanVisibleQs` 判据不变；未 commit/tag/push（延续 dev-1170～1211 未提交工作树）。
**构建交付**：`BuildTag.DIAG_BUILD="dev-1212"`。APK `气泡胶囊 1.06.08 dev-1212.apk`，1866972 字节，SHA256 `98dca59748c4a25ee8e020a0c6ab8ccbf8021ae8287a81e3e355d615a0e46302`，zipalign 4B、apksigner v2/v3 通过（证书 CN=DynamicIsland）；`classes.dex` 含 `dev-1212`（11 处）、`dev-1211`（0 处）、含 `pickShadeWindowRoot`。改前备份 `回溯点 dev-1211/`（含说明.txt/sha256），资料库删 dev-1211 APK 与回溯点 dev-1210，仅留正式版 dev-1169 APK/源码包/回滚说明、回溯点 dev-1211、dev-1212 APK、src/。未 commit/tag/push（延续 dev-1170～1211 未提交工作树）。
**复测方法**：覆盖安装并重启 SystemUI。①从桌面下拉通知中心，不点任何磁贴，顶部连接卡/亮度/音量条应保持我们的折射玻璃、也不再整片变系统白底并一直停留；②展开→收起→再展开反复多次（含中途停顿、快速下拉、横竖屏、进出编辑页），确认不会「停白底直到点一下」；③收起后导出「复制等 PONG」回传：`QS失联[...]`（`根` 应为 `NotificationShadeWindowView#hash wr=1 att=1`；若出现 `wr=0/根=MzQSContainerImpl` 即缓存仍被污染）、`QS探 透=`、`紧补=...`、`rootRebindCnt/根换` trace。

## §19.367 dev-1213 连接卡白底常驻修复（展开后延时补探 + 半玻璃不短路补扫 + sweep 覆盖 QS 根 + 换底被拒诊断）

**触发（用户 2026-12-28 实测 dev-1212 回传 14:21:24 诊断）**：①整窗根自愈已生效：`QS失联[因=不可见 ... 根[NotificationShadeWindowView#ceeefc2 wr=1 att=1 sh=0 vis=4 ...]]`——不再是 MzQSContainerImpl；②仍白：`白树探=展开+600 hit=1/2058 ConnectivityQSTileViewImpl 430x429@88,329 s=1.00/1.00 a=1.00 bg=#FFFFFFFF`（全树仅此一块白），`磁贴探=展开+600 ConnectivityQSTile 430x430@88,340 ... bg=RippleDrawable#FFFFFFFF`；③`紧补=探6/包0/拒6 末[第1次 包+0 玻璃0 裸[无在屏裸目标]]`——补探只在还没出现玻璃时跑过，之后其它磁贴（SquareQSTileViewImpl 193x193）由 bg 钩子包成玻璃后 `glassVis>0` 直接 return 不再补；④+766ms 整批 40 块 Square 磁贴 `MediaGlass>CustomSmoothCorner [换底]` 走的是 `restoreQsTrans()`（收起还原），连接卡 orig=白底被还原后：系统后续不再对它 `setBackground` → bg 钩子不触发、它又不在可见磁贴列表祖先（connectivity_tiles_wrapper）里 → `sweepQsVisibleTiles` 只按可见磁贴祖先取根扫不到它 → 展开首帧全树 probe 又常赶在面板布局完成前落空 → 连接卡停在系统白底「一直存在」，直到点一下触发重扫。

**改动（仅 ShadeGlassSkin.kt）**：
1) **展开后延时补探**：`enforceQsState` 可见分支 `becameVisible` 时记 `qsPostExpandProbeAt = now + 420ms`，到点且不滚动忙时做一次 `probeQsNow()`（随后同帧 `applyQsTrans()` 重包）；与 `lastImmediateProbeAt` 保持 120ms 去重；清根（`clearAllQsState`）清零。
2) **紧补不再被「其它块玻璃」短路**：`tightRescanVisibleQs` 现在统计在屏可见目标（attached/isShown/VISIBLE/宽高≥120/fr>0.02）里的 `glassVis` 与 `bareVis`（非 MediaGlass 且 bg 为 null 或 bgVisible 的裸浅底）；`glassVis>0 && bareVis>0`（半玻璃：其它磁贴已玻璃唯独连接卡白）也会补扫，节流 600ms（原全裸 300ms 不变），每可见窗口 12 次上限不变；`末[...]` 裸样例追加 `因=qsWrapRejectReason(...)`。
3) **`sweepQsVisibleTiles` 根补 QS 根**：从可见目标祖先取根后，若 `qsRootCached`（attached+shown、ViewGroup）不在 roots 中且 roots<4 则追加，定向 BFS 可到达 `connectivity_tiles_wrapper` 下的连接卡；节点预算仍 480、120ms 节流、不做全树扫描。
4) **换底被拒诊断**：`onTileBackgroundChanged` 里 `wrapQsTile` 失败且类名像 QS 磁贴时计 `qsWrapRejCnt`，400ms 节流记 `qsWrapRejInfo`（类名/尺寸/known/bg/原因）并 trace `qs拒`；`qsWrapRejectReason` 增加 `过渡宿主`（`inTransitWrap/isTransitGlassHost`）、`界外`（`!mainQsWrapAllowedLand`）、`内层浅底`（透明/无底 tile 被 `hasCoveringLightDescendant` 拦）三种原因；summary 追加 ` 包拒N 末[...]`。
**边界不变**：不改 GlassStyle 共用设置/绘制口径/横屏 x=1200 与竖屏编辑界线/过渡玻璃链/胶囊逻辑；`restoreQsTrans` 语义、`qsVisible/shadeCompactVisible` 判据、整窗根自愈（§19.366）均不变；dev-1175「滚动期不做全树 BFS」仍守住（延时补探只在展开后一次、紧补仍 300/600ms 节流且每窗≤12 次、sweep 仍 120ms 节流 480 节点定向扫描）；未 commit/tag/push（延续 dev-1170～1212 未提交工作树）。
**构建交付**：`BuildTag.DIAG_BUILD="dev-1213"`。APK `气泡胶囊 1.06.08 dev-1213.apk`，1866972 字节，SHA256 `406ceee50f33d8ec73b10748c47741a17f40b67ca06ad77799821df346f6fb13`，zipalign 4B、apksigner v2/v3 通过（证书 CN=DynamicIsland）；`classes.dex` 含 `dev-1213`（11 处）、`dev-1212`（0 处）、含 `包拒`。改前备份 `回溯点 dev-1212/`（含说明.txt/sha256），资料库删 dev-1212 APK 与回溯点 dev-1211，仅留正式版 dev-1169 APK/源码包/回滚说明、回溯点 dev-1212、dev-1213 APK、src/。未 commit/tag/push（延续 dev-1170～1212 未提交工作树）。
**复测方法**：覆盖安装并重启 SystemUI。①从桌面下拉通知中心，不点任何磁贴（可停住 1～2 秒），顶部连接卡/亮度/音量条应保持我们的折射玻璃，不再整块白底；反复下拉/收起/再下拉、横竖屏、进出编辑页确认不闪回；②收起后导出「复制等 PONG」回传：`紧补=探N/包N/拒N/钩新N/紧根N 末[...]`（`末` 若出现裸目标会带 `因=...`）、`包拒N 末[...]`（若连接卡换底被拒，看原因/known/bg）、`QS失联[...]`、`QS探 透=`。

## §19.368 dev-1214 磁贴「重绘即补」+ 连接卡脱离 QS 祖先候选补漏

**触发（用户 2026-12-28 实测 dev-1213 回传 14:45:26 / 14:59:13 诊断+截图，并指出「下拉后没有补玻璃」「补玻璃不及时，发现系统重绘就补画，而不是等面板出现补画」）**：两轮诊断一致：①`磁贴探=展开+600 ConnectivityQSTile 430x430@131,383 s=0.80/0.80 a=1.00 t=0,0 v0 att1 bg=RippleDrawable#FFFFFFFF`——名单里 Connectivity 目标 `v0` 即 `isShown=false`（收起态隐藏旧实例），applyQsTrans/tightRescan 都以 `!isShown` 跳过它；②`白树探=展开+600 hit=0/2058! r[T=29,...Notificat=2000...]`——`!` 截断、`tileRoot` 选到内层 29 节点的隐藏 ConnectivityQSTile，外层白卡 ConnectivityQSTileViewImpl 没扫到，`hit=0` 是漏扫；③`紧补=探59/包46/拒13 ... 末[第1次 包+0 玻璃0 裸[无在屏裸目标]]`——`包46` 是 `afterGlass>0` 误计，实际每次 `包+0` 空转；④动画史展开全程无任何 Connectivity/滑块换底，最终 `玻2` 仅 2 块 SquareQSTileViewImpl；⑤`probeQs` 候选只在 `inQs`（QS 类名祖先）子树里收，连接卡宿主 `connectivity_tiles_wrapper` 不在其列、bg 钩子又因系统展开后不再对他 setBackground 而不触发 → 在屏连接卡永不进名单。

**改动（仅 ShadeGlassSkin.kt）**：
1) **重绘即补钩子 `installTileDrawHooks()`**：hook `View.draw(Canvas)` 前回调 `onViewDrawCheck(v)`：类名缓存判断是否主 QS 磁贴类（`qstileview/connectivityqstile/devicecenterqstile/qsmediaview/*tileviewimpl/qstile`，`ConcurrentHashMap<Class,Boolean>` 一次性缓存，非磁贴类一次查询即返回）；已是 `MediaGlassDrawable` 立即返回；仅在 `qsVisibleCached && !qsEditMode && enabled`、未在自身钩子/过渡态、attached+isShown+VISIBLE、宽高≥120、可见比例>0.02 时当场 `wrapQsTile(v, cur)`，然后原 draw 继续 → 系统这一帧画磁贴时背景已是玻璃。计数 `qsDrawWrapCnt` 记入 summary `磁绘N`，钩子计数记 `+磁绘1`。
2) **probeQs 候选放宽 `inQs` 门槛**：对 `visibility==VISIBLE` 且类名/资源名明确是 QS 磁贴（`isQsTileClassName/isQsTileNode` 或含 `connectivityqstile/connectivity_tiles/connectivitytile/qs_square_tile`）的节点，即使祖先不含 QS 类名也收为卡片候选；`gridAnchor/滑块节点/层诊断` 仍只在 `inQs` 内统计；其余可见/尺寸/非滑块/非编辑筛选不变。
3) **展开补探分 3 段**：`becameVisible` 记 `qsPostExpandProbeAt=now+420ms, qsPostExpandLeft=2`，首拍到点后每 +700ms 再补一拍（共 3 拍，覆盖展开动画后才绑好的新磁贴），仍遵守滚动忙顺延与 120ms 去重。
4) **诊断修正**：`紧补` 只有 `added>0` 才计 `包`，否则 `拒`；`末[...]` 仅在出现裸目标时覆盖（不再被“无在屏裸目标”覆盖）并附 `sh/f/因`；`白树探` 的 tileRoot 改为在 Connectivity 目标里取面积最大者并上爬到最外层 Connectivity 宿主；新增展开 +1200ms 只读探针 `connectivityDiagProbe()`（整窗根 BFS ≤1600 节点，记录 connectivity 节点类名/矩形/sh/scale/f/bg色/是否在名单/下有玻/拒因）写 summary `连接探=`。

**边界不变**：不改 GlassStyle 共用设置/绘制口径/横屏 x=1200 与竖屏编辑界线/过渡玻璃链/胶囊逻辑；`restoreQsTrans` 语义、`qsVisible/shadeCompactVisible` 判据、整窗根自愈（§19.366）、延时补探（§19.367）均不变；滚动期仍不做全树 BFS（重绘钩子只对已缓存的磁贴类做 O(1) 检查，命中且非玻璃才做 wrap；probe 仍只按节拍触发）；未 commit/tag/push（延续 dev-1170～1213 未提交工作树）。
**构建交付**：`BuildTag.DIAG_BUILD="dev-1214"`。APK `气泡胶囊 1.06.08 dev-1214.apk`，1871068 字节，SHA256 `cfb19061774afce4c36bc42d6504d321ab6ff33cedf96f2b9329961881e8427e`，zipalign 4B、apksigner v2/v3 通过（证书 CN=DynamicIsland）；`classes.dex` 含 `dev-1214`（11 处）、含 `磁绘`、`连接探`；改前备份 `回溯点 dev-1213/`，资料库删 dev-1213 APK，仅留正式版 dev-1169 APK/源码包/回滚说明、回溯点 dev-1213、dev-1214 APK、src/。未 commit/tag/push。
**复测方法**：覆盖安装并重启 SystemUI。①从桌面下拉通知中心（不点任何磁贴、可停住）：顶部连接卡/亮度/音量条应第一时间就是我们的折射玻璃，不再出现系统白底；②反复下拉/收起/再下拉、横竖屏、进出编辑页确认不闪回白底；③收起后导出「复制等 PONG」回传：`紧补=探N/包N/拒N/钩新N/紧根N/磁绘N 末[...]`（`磁绘N` 应为新增包裹计数）、`连接探=...`（连接卡实际类名/矩形/sh/bg/目/拒因）、`白树探=...`、`QS探 透=`。

## §19.369 dev-1215 重绘即补（HW 渲染入口）+ 隐藏后保留玻璃不再撤除

**触发（用户 2026-12-28 实测 dev-1214 回传 15:15:04 诊断+截图，并指出「下拉出现瞬间没有及时补绘，隐藏后我们先不撤除玻璃，让系统自己隐藏」）**：①`挂=onDraw+磨砂3+磁绘1+...` 钩子挂上了，但 `紧补=探29/包0/拒29/钩新357/紧根37/磁绘0`——重绘钩子一次都没包到：dev-1214 只 hook 了 `View.draw(Canvas)`（软件绘制入口），硬件加速渲染走的是 `View.draw(Canvas, ViewGroup, long)`（内部 drawBackground+onDraw），所以回调根本没触发；②动画史 `gaptree 展开+350/390/420/460 hit=1 ConnectivityQSTileViewImpl 430x429@88,311..#FFFFFFFF` → `展开+600 hit=0`——展开前 ~500ms 连接卡仍是白底，到 +420ms 探针后才变玻璃；③`连接探` 证外层 `ConnectivityQSTileViewImpl` 已 `bg=MediaGlass`、内层 `LinearLayout:connectivity_tiles ColorDrawable` 与 `connectivity_slide` 仍 `目=0 拒=非tile/低可见0`；④`+643ms QS失联 因=不可见` 后紧接整批 `MediaGlass>Ripple/CustomSmoothCorner`——收起时 `restoreQsTrans()` 又把玻璃撤了，下次下拉又得重走补探注定白闪。

**改动（仅 ShadeGlassSkin.kt）**：
1) **`installTileDrawHooks` 改挂三条真实渲染入口**：枚举 `View.declaredMethods` 里 `draw(Canvas)`、`draw(Canvas, ViewGroup, long)`、`drawBackground(Canvas)` 全部挂钩（同一 View 重复回调无妨：第一次包完背景已是 `MediaGlassDrawable`，后续 `isQsTileDrawClass`+instanceof 立即返回）；`onViewDrawCheck` 判定不变（磁贴类名缓存、`!qsVisibleCached||qsEditMode`、attached/isShown/VISIBLE、宽高≥120、可见比例>0.02、enabled、非自身钩子/过渡态 → 当场 `wrapQsTile`），summary `磁绘N` 应为实际接管块数。
2) **隐藏不撤除玻璃**：`enforceQsState` 的 else 分支（Qs 不可见）不再调用 `restoreQsTrans()`，只记 `noteQsLost("不可见留玻", q, root)` 快照；面板收起时系统自己隐藏这些 View，`MediaGlassDrawable` 保留在背景上 → 下次下拉第一帧就是玻璃，不需要再等探针/重绘补包。还原只保留：门控关（开关关）、`clearAllQsState` 清根（QS 根被销毁）、`restoreMediaWraps`（功能关闭）、编辑相关退出路径。

**边界不变**：不改 GlassStyle/绘制/横屏 x=1200 与竖屏编辑界线/过渡玻璃/字色/胶囊逻辑；`qsVisible/shadeCompactVisible` 判据、整窗根自愈（§19.366）、展开补探/紧补/连接探（§19.367/368）均保留；滚动期仍不做全树 BFS（重绘钩子 O(1) 类名缓存，已玻璃即返回）；未 commit/tag/push（延续 dev-1170～1214 未提交工作树）。
**构建交付**：`BuildTag.DIAG_BUILD="dev-1215"`。APK `气泡胶囊 1.06.08 dev-1215.apk`，1871068 字节，SHA256 `3222cc15d1d2a50d8465f3c9a0bc1897484aa9bae5af6ba5780458e71b57a0e0`，zipalign 4B、apksigner v2/v3 通过（证书 CN=DynamicIsland）；`classes.dex` 含 `dev-1215`（11 处）、含 `drawBackground`；改前备份 `回溯点 dev-1214/`，资料库删 dev-1214 APK，仅留正式版 dev-1169 APK/源码包/回滚说明、回溯点 dev-1214、dev-1215 APK、src/。未 commit/tag/push。
**复测方法**：覆盖安装 dev-1215 并重启 SystemUI（注意 LSPosed 对系统框架生效需重启）。①从桌面下拉通知中心（快速/慢速、不点磁贴）：连接卡/亮度/音量条应在出现的第一帧就是玻璃，不再先白一下；②收起后再下拉多次，第一帧即玻璃（隐藏保留玻璃生效）；③收起后「复制等 PONG」回传：`紧补=…/磁绘N`（`磁绘N`>0 证明重绘即补真的接管）、`QS失联` 应变为 `因=不可见留玻` 且不再出现整批 `MediaGlass>原底 [换底]`、`QS探 透=开`、`连接探=…`。

## §19.370 dev-1216 隐藏态系统换底即时重包 + 探针不再把留玻洗回白底

**触发（用户 2026-12-28 实测 dev-1215 回传 15:32:34 诊断并确认「隐藏态里系统换底也要立刻换回玻璃」）**：①下拉 15:32:24.640~25.497 全程 ConnectivityQSTileViewImpl 无 `MediaGlass > 白` 换底事件，`磁贴探 展开+600 bg=MediaGlassDrawable`，`磁绘0` 是「已留玻无需再包」；`白树探/gaptree bg=#FFFFFFFF` 是 `gapWhiteishColor` 对 MediaGlassDrawable 反射到白色 tint 的误报，不能区分白底与玻璃。②收起动画结束 15:32:26.104 一批 15 个 view `MediaGlassDrawable > CustomSmoothCorner/Ripple` 实为 probeQs 孤儿清理（`qsTileSaved` 中不在 `qsTileTargets`、不可见/离屏的已包磁贴被 `tileBgSelf` 写回原底并移出保存表）——我们自己在隐藏态把留玻洗回白底，并非系统；`QS失联 因=不可见留玻` 时仍 `玻88/96`。③真正系统换底在 27.394 / 29.434（系统设回 CustomSmoothCorner 后 ~1ms 我们的 setBackground 后钩子包回 MediaGlass）。

**改动（仅 ShadeGlassSkin.kt，四条已确认）**：
1) **probeQs 孤儿清理**：`!qsVisibleCached && key.isAttachedToWindow` 时不再把 `MediaGlassDrawable` 写回原底、不移出 `qsTileSaved`（仅补登记 orig）；已 detach 的旧 View 照旧还原并移出保存表防强引用泄漏。还原只留门控关/清根/功能关闭/编辑退出。
2) **onTileBackgroundChanged 隐藏态重包**：`hiddenState = !qsVisibleCached` 时，磁贴类名节点、或 `qsTileSaved` 已登记且仍 attached 的已包节点（通知筛选/编辑按钮、专辑封面等非磁贴类），被系统 setBackground 换回非玻璃底时不受 `isShown/visibleFraction` 门控影响，当场 `wrapQsTile(v, cur)`（`qsTileSaved[v]` 同步更新为系统新设的原底作为将来还原目标）。
3) **诊断**：`紧补=` 行追加 `/匿补N/匿拒N` 与 `匿末[...]`（隐藏态重包/被拒最近一条：类名:res 尺寸 bg 因），trace 打 `匿补 …` / `匿拒 …`（200/400ms 节流）；不增加滚动期全树扫描。
4) **不动**：GlassStyle/绘制/横屏 x=1200 与竖屏编辑界线/过渡玻璃/字色/胶囊逻辑、`qsVisible` 判据、门控关/清根还原、重绘钩子三入口与展开补探均不变。不可见（不派发 draw）时 `MediaGlassDrawable` 不会被调用，不画折射不耗 GPU；即使系统以 alpha≈0 仍派发，`drawMedia` 的可见矩形为空或 alpha<0.004 也直接退原底不画玻璃。

**构建交付**：`BuildTag.DIAG_BUILD="dev-1216"`。APK `气泡胶囊 1.06.08 dev-1216.apk`，1871068 字节，SHA256 `99f5a5067de7ce6e303a7ca7b852d07b4e3ca089ef6064ae6a9d05d389ee3be1`，zipalign 4B、apksigner v2/v3 通过；`classes.dex` 含 `dev-1216`（11 处）。
**复测方法**：覆盖安装 dev-1216 并重启 SystemUI。①下拉通知中心看连接卡/亮度/音量条第一帧是否玻璃；②收起等 2~3 秒再下拉，重复多次；③收起后「复制等 PONG」回传：看 `匿补/匿拒/匿末` 是否出现、`QS失联 因=不可见留玻` 的 `玻数` 收尾是否不低于收起时、是否不再出现整批 `MediaGlass>原底`。

## §19.371 dev-1217 探针永不撤玻（可见态同样保留）+ 隐藏态重包过滤 0x0 回收壳

**触发（用户 2026-12-28 实测 dev-1216 回传 15:49:23 诊断并确认「开始，系统补了242次…」）**：①下拉 +600 `磁贴探 bg=MediaGlassDrawable`、`白树探 hit=0`（无白；白树探误报已消失），`匿补242/匿拒0` 证明隐藏态系统换底被当场重包生效；②但展开动画 15:49:16.874 (+343ms) 13 个 + 15:49:17.184 (+654ms) 13 个 view `MediaGlass > CustomSmoothCorner/Ripple`，无成对 `Custom>MediaGlass` 重包 → 仍是 probeQs 孤儿清理写的（dev-1216 只豁免 `!qsVisibleCached`，展开动画中 qsVisibleCached=true 时可见态分支照旧撤玻），结果 `QS失联 因=不可见留玻 块96[…玻28]`（上版 88）；③`匿末[SquareQSTileViewImpl:- 0x0 bg=RippleDrawable]` 说明隐藏态重包混入 0x0 回收/未布局壳。

**改动（仅 ShadeGlassSkin.kt，三条已确认）**：
1) **probeQs 孤儿清理改为探针永不撤玻**：不论可见/隐藏，只要 `key.isAttachedToWindow` 就保留 `MediaGlassDrawable` 与 `qsTileSaved` 凭据；仅已 detach 的旧 View 照旧还原并移出保存表（还原时 `qsCleanRestoreCnt++`）。功能还原只留门控关/清根/功能关闭/编辑退出。
2) **隐藏态重包收紧**：`hiddenState && (v.width < 120 || v.height < 120)` 直接跳过（计 `匿跳N`），0x0 回收壳等真正布局/可见后由重绘钩子/换底钩子再包。
3) **诊断**：`紧补=` 行追加 `/匿跳N/清退N`。

**边界不变**：不改 GlassStyle/绘制/横屏 x=1200 与竖屏编辑界线/过渡玻璃/字色/胶囊逻辑、`qsVisible` 判据、门控关/清根还原、重绘钩子三入口、展开补探。
**开销口径**：`MediaGlassDrawable` 只是背景对象；隐藏 View 不派发 draw → 不画玻璃、不跑 AGSL、不占 GPU。隐藏态换底重包每次只做一次对象分配 + setBackground + invalidate（O(1)，无全树扫描），242 次即系统收起/刷新时整批设底触发（约 42 次/秒 @5.7 秒窗口，若从配置生效算约 13 次/秒），总耗时毫秒级。
**构建交付**：`BuildTag.DIAG_BUILD="dev-1217"`。APK `气泡胶囊 1.06.08 dev-1217.apk`，1871068 字节，SHA256 `0412fb11f5cbad227bf158d617c6d5f383b8052828cfdf5d27d1c16eb23fdfed`，zipalign 4B、apksigner v2/v3 通过；`classes.dex` 含 `dev-1217`（11 处）。
**复测方法**：覆盖安装 dev-1217 并重启 SystemUI。下拉看连接卡/磁贴第一帧玻璃 → 收起等 2~3 秒再下拉多次 → 收起后「复制等 PONG」回传：看 `清退N` 是否只在 detach 时增长、`QS失联` 玻数是否不再掉（应接近块数）、`匿补` 是否只在真系统换底时增长、`匿跳N` 是否拦住 0x0 壳。

## §19.372 dev-1218 主 QS 磁贴只读像素探（PixelCopy 后台单发，判灰/判原底）

**触发（用户 2026-12-28 17:31 两张截图 + 17:29 诊断后要求「PixelCopy开启抓图，看磁贴为什么变灰」，assistant 列 5 条拟改并经用户回「开始」批准）**：`磁贴探` 只能证明磁贴背景对象是 `MediaGlassDrawable`、`B活区` 证明系统模糊区在提交，但不能证明屏幕合成后那块像素到底是什么颜色（中性灰平=系统模糊+白上光，还是系统原底混色漏出）。§19.315 dev-1162 因 dev-1161 主线程全尺寸 PixelCopy 卡死重启已停用旧 `gapPixelCopyProbe`，本版只新增受限的磁贴小区域像素探，不动旧路径。

**改动（仅 ShadeGlassSkin.kt，只读诊断，不改任何视觉/绘制/门控）**：
1) **新增 `gapTilePxProbe(stage)`**：只在 `scheduleGapWhiteOpen` 的 `展开+600` 一拍调用；候选=Connectivity 磁贴 + 最多 2 个 Square 磁贴（attached 且 w/h≥120）；在主线程只取屏幕矩形（减去窗口 decor 屏幕原点得窗口坐标），交给后台 `tilePxExec`（单线程 `bc-tilepx`）。
2) **安全约束（比 §19.316 更严）**：`Bitmap.createBitmap`、`PixelCopy.request(Window, Rect, Bitmap, listener, tilePxCbHandler)`、统计、recycle 全在后台线程（回调落 `bc-gappx2`）；全局互斥 `tilePxBusy`、1200ms 节流；每块只抓磁贴自身小矩形（约 430×429 / 193×193），不抓整窗；600ms 超时记 `tmo`、不 recycle 交 GC、不重试；失败/无窗只写一行 `像素磁=`，不启用旧 `gapPixelCopyProbe`。
3) **统计 `gapTilePxStat`**：12×12 抽样网格求平均 RGB、亮度标准差 `sd`、非透明占比 `nz`、中心与四角颜色，并给判定：`nz<5%→空`、`sd<3→（R-B≥12 偏设置色 / 否则 中性灰平）`、否则 `有纹理`。
4) **诊断**：summary 追加 `像素磁=[stage 连430x429 c=#… sd=… nz=…% 中=#… 角=#…/#…/#…/#… 判=…; 方…]`（≤300 字）。`BuildTag.DIAG_BUILD="dev-1218"`。

**边界不变**：不改 GlassStyle、liveTint/浓度、radiusDp、Qyin、AGSL 边缘带、`drawBNativeBlurCenter`、`drawMediaInner`、QS 磁贴包玻/重包/留玻/清退口径、`磁贴探`/`B活区`/诊断冻结等；不动 §19.315 停用的旧 PixelCopy 路径；不 commit/tag/push。
**复测**：覆盖安装 dev-1218（重启 SystemUI）。下拉停稳约 1 秒后收起 → 「复制等 PONG」回传。看 `像素磁=`：若 `判=中性灰平` 且 `c≈#CAC8C4、sd<3、nz=100%` → 与截图灰块一致（模糊中心+染色+上光合成）；若 `判=空` → 窗口 buffer 在此处透明（模糊纯靠 SF 合成，PixelCopy 只读到本窗口缓冲）；若 `nz%` 很低或 `fail:code=` / `tmo` → PixelCopy 在该窗受限，改评估宿主 ScreenCapture 通道。

## §19.373 dev-1219 收起/退回桌面主动停 QS 磁贴/滑块 B 模糊区（修桌面残留模糊）

**触发（用户 2026-12-28 17:59 图一「退回桌面整屏发糊」+ 提问「为什么通知卡媒体卡和QS磁贴退回桌面效果不一样？媒体卡通知卡没有残留，QS磁贴有残留」→ 批准「开始」）**：通知卡/媒体卡走 Flyme 原生背景模糊（`原` 区，收起时系统随窗口自己清）；主 QS 磁贴/滑块/连接卡的磨砂是模块在 SystemUI 进程用 `ViewRootImpl.createBackgroundBlurDrawable()` 创建并缓存进 `bBlurCache` 的 `BackgroundBlurDrawable`（B 路）。原设计只在磁贴/滑块自己下一次 `draw` 里经 `drawBNativeBlurCenter` 的 `anc`/`mainQsCollapseReason` 或 `sliderDrawBefore` 调 `parkBBlur()`；17:41 诊断 `B活区[窗1:总36 模36 原0 样[模a86r16…模a222r16…]]` 证明退回桌面时 Flyme 只动面板/整窗 alpha/translation，最后一次 draw 停在收起中途，之后磁贴不再 draw → 36 个模糊区留在 VRI `mBlurRegionAggregator`，SurfaceFlinger 继续在桌面糊。

**改动（仅 ShadeGlassSkin.kt，只停模糊区，不还背景/不改玻璃/不改视觉）**：
1) **`hookQsCollapsePark()`**：hook `View.setAlpha(float)` 与 `View.setTranslationY(float)`（install 处 `val cpk = hookQsCollapsePark()`）；回调首行 `bBlurCache.isEmpty()` 快速返回，只对 `qsShadeRootCached`/`qsRootCached` 及类名含 `QSPanel/NotificationPanel/NotificationShadeWindow/QSContainer` 且为已挂 `qsTileTargets`/`qsSliderTargets` 祖先（≤48 层）的 View 生效。
2) **收起判据**：被 hook 的 View 新值 `alpha ≤ 0.05` 或 `|translationY| ≥ 0.18×高`，或整窗根 `qsShadeRootCached` alpha≤0.05 / 位移≥0.18×高，或整窗根 alpha<0.985 时 `qsRootCached` alpha≤0.05 / 位移≥0.18×高 → 调 `parkAllQsBBlur(原因)`。
3) **`parkAllQsBBlur`**：遍历 `bBlurCache` 全部 host（跳过 `qsDetailTargets` 与 `isDetailGlassHost`），逐个 `parkBBlur(host)`（`parkBlurDrawable`：`alpha=0` + `setVisible(false,false)`），成功累加 `bCollapseParkCnt` 并记 `bCollapseParkInfo="收停@类名 N块"`。只停系统模糊、不换背景、不撤玻璃；不依赖磁贴下一帧 draw。
4) **诊断**：`B停消区` 行追加 `/收停${bCollapseParkCnt}` 与 `收停末[收停@类名 N块]`（B活区里被 park 的区样本应带 `隐` 或数量减少）。

**边界不变**：不改 `GlassStyle`/liveTint/浓度/radiusDp/Qyin/AGSL 边缘带/`drawBNativeBlurCenter`/`drawMediaInner`/`MediaGlassDrawable`，不还背景、不撤玻璃、不动详情/编辑/胶囊/通知/媒体卡；不新增全树扫描，不做启发式停画开关；仅 hook 两个 View setter 做 O(1) 过滤，仅收起阈值触发时遍历缓存 host。不 commit/tag/push。
**构建交付**：`BuildTag.DIAG_BUILD="dev-1219"`。APK `气泡胶囊 1.06.08 dev-1219.apk`，1875164 字节，SHA256 `38cd395649503a6c062eeefa3574689708cb5e4505cea52c60d681dd0a04f665`，zipalign 4B、apksigner v2/v3 通过；`classes*.dex` 含 `dev-1219`（11 处）、`收停`（3 处）。
**复测方法**：覆盖安装 dev-1219（重启 SystemUI）。①下拉停稳约 1 秒后收起回桌面，等 2~3 秒看桌面是否不再整屏发糊/磁贴处残留模糊；②重复下拉→收起多次；③收起后「复制等 PONG」回传：看 `收停N` 是否增长、`收停末[收停@… N块]` 的触发类名（应在 MzQSPanel/MzQSContainer/整窗根），并对照 `B活区` 是否不再残留 `模a…` 未隐的区；④同时回传 dev-1218 新增的 `像素磁=` 行（展开停稳约 1 秒后收起再导出）。

## §19.374 dev-1220 收起停模糊补「失主」Drawable：parkAllQsBBlur 同时遍历 allModuleBlurDrawables

**触发（用户 2026-12-28 18:11 实测 dev-1219 回传 18:11:47 诊断 + 图三「还是退回桌面还是残留」）**：`B停消区137/…/收停9 收停末[收停@MzQSContainerImp 9块]` 证明 `hookQsCollapsePark` 在 `MzQSContainerImpl` alpha→0 时触发并 park 了 9 块；但 `B活区[窗1:总27 模27 原0 样[模a28r16 193x193;…;模a251r16 430x429;…]]` 仍有 27 块**模块自建模糊区可见**（无 `隐`），所以桌面仍残留。原因：`bBlurCache` 是 `WeakHashMap<View,Drawable>`，系统回收/重建 QS 磁贴后旧 host View 被 GC，旧 `BackgroundBlurDrawable` 仍被 VRI `mBlurRegionAggregator.mDrawables` 强引用（失主），`parkAllQsBBlur` 只按 `bBlurCache` key 遍历 → 这些失主 Drawable 永远 park 不到；dev-1219 只停掉了 9 块仍挂缓存的 host。（另：`像素磁=展开+600 连 fail:IllegalArgumentException; 方 fail:…` → PixelCopy 该窗通道被拒，后续再看。）

**改动（仅 ShadeGlassSkin.kt，只停模糊区，不还背景/不改玻璃/不改视觉）**：
1) **`parkAllQsBBlur` 补失主清理**：先按 `bBlurCache` 全部 host 停（原逻辑，跳过详情）；再取 `synchronized(allModuleBlurDrawables){ keys.toList() }` 中所有模块自建模糊 Drawable（`registerModuleBlur` 注册，含已失主但仍被聚合器强引用的），去重（IdentityHashMap）后对仍 `isVisible` 的逐个 `parkBlurDrawable`；计数 `收停末` 改为 `收停@类名 N块(失主M)`。
2) **`moduleBlurSeen` 守卫**：新增 `@Volatile moduleBlurSeen`，`registerModuleBlur` 时置 true；`hookQsCollapsePark` 两个回调与 `onQsCollapseWatch` 的早退条件由 `bBlurCache.isEmpty()` 改为 `bBlurCache.isEmpty() && !moduleBlurSeen`，避免缓存已空时跳过失主清理。
3) `BuildTag.DIAG_BUILD="dev-1220"`。

**边界不变**：不改 GlassStyle/liveTint/浓度/radiusDp/Qyin/AGSL/`drawBNativeBlurCenter`/`drawMediaInner`/`MediaGlassDrawable`，不还背景、不撤玻璃、不动详情/编辑/胶囊/通知/媒体卡；不新增全树扫描；只在收起阈值触发时遍历（缓存 host + 模块 Drawable 表，规模几十）。不 commit/tag/push。
**构建交付**：APK `气泡胶囊 1.06.08 dev-1220.apk`，1875164 字节，SHA256 `379c039d17e40a0b97460e9c053fc2ef214183854d564376bbd33b380362d8f6`，zipalign 4B、apksigner v2/v3 通过；`classes*.dex` 含 `dev-1220`（11 处）、`失主`（1 处）。
**复测方法**：覆盖安装 dev-1220（重启 SystemUI）。①下拉停稳约 1 秒 → 收起回桌面等 2~3 秒看是否不再糊；②重复下拉/收起多次；③收起后「复制等 PONG」回传：看 `收停N` 是否增大（本次约 27+）、`收停末[收停@… N块(失主M)]` 的 M 是否 >0，且 `B活区` 中 `模a…` 应带 `隐` 或总数为 0。

## §19.375 dev-1221 收起停模糊改挂 SurfaceControl.Transaction.setAlpha（notification_panel 窗口 alpha）

**触发（用户 2026-12-28 18:22 实测 dev-1220 回传 18:22:36 诊断）**：`收停9 收停末[收停@MzQSContainerImp 9块(失主0)]` 仍只有 9 块、且没有在收起时刻再次触发；`B活区[窗1:总3 模3 原0 样[模a255r16 430x429;模a255r16 193x429;模a255r16 193x429]]` 剩 3 块（连接卡 430x429 + 亮度/音量滑块 193x429）仍 **a255 可见** → 桌面残留。对照 dev-1219 时间线：Flyme 收起/回桌面走的是 `sct setAlpha sc=Surface(name=notification_panel_di args=0.38→0.19→0.11→0.08…)` 的**窗口 Surface alpha 动画**（同时 `WindowManager` 表面层），期间没有再调用 `MzQSContainerImpl.setAlpha(≤0.05)`，所以 dev-1219/1220 的 `View.setAlpha/setTranslationY` 钩子抓不到这次收起；而 `View` 祖先 alpha 保持 1，最后一次磁贴 draw 仍按 `aInt=255` 把模糊区设成全可见。

**改动（仅 ShadeGlassSkin.kt，只停模糊区，不还背景/不改玻璃/不改视觉）**：
1) **复用 `hookSurfaceTransactionTrace` 的 `SurfaceControl$Transaction.setAlpha`**：在日志节流/`isTraceInteractionWindow` 早退**之前**解析 `(target, alpha)`；`target.toString()` 含 `notification_panel` 且 `alpha < 0.5f` 且不高于上次记录（单调下降，展开时 alpha 上升不触发）→ 立即 `parkAllQsBBlur("收停@窗a${a}")`。每次下降帧都调用，若按窗口 alpha 期间还有磁贴重绘把模糊区设回可见，下一次 sct 仍会再停。
2) 新增 `@Volatile lastPanelSurfAlpha`（初值 1f）记录窗口 alpha；原 `View.setAlpha/setTranslationY` 钩子与 `bBlurCache + allModuleBlurDrawables` 双遍历逻辑保留；`收停末` 仍为 `收停@… N块(失主M)`（窗口触发显示 `收停@窗a0.xx`）。
3) `BuildTag.DIAG_BUILD="dev-1221"`。

**边界不变**：不改 GlassStyle/liveTint/浓度/radiusDp/Qyin/AGSL/`drawBNativeBlurCenter`/`drawMediaInner`/`MediaGlassDrawable`/`addPanelNativeBlur`，不还背景、不撤玻璃、不动详情/编辑/胶囊/通知/媒体卡；不改 sct 既有日志行格式与节流；不 commit/tag/push。
**构建交付**：APK `气泡胶囊 1.06.08 dev-1221.apk`，1875164 字节，SHA256 `c7a44751f8f88e52ca5ba13a201e8937a84490016a280e7e27f2b9576f22b2c6`，zipalign 4B、apksigner v2/v3 通过；`classes*.dex` 含 `dev-1221`（11 处）、`收停@窗a`（1 处）。
**复测方法**：覆盖安装 dev-1221（重启 SystemUI）。①下拉停稳约 1 秒 → 收起回桌面等 2~3 秒看是否不再糊；②重复多次；③收起后「复制等 PONG」回传：看 `收停N` 是否随每次收起增长、`收停末[收停@窗a0.xx N块(失主M)]`，`B活区` 样本应带 `隐` 或总数归 0。

### §19.376 dev-1222：展开态 QS 磁贴白底回归——包裹拒绝原因补盲（纯诊断，不改口径）
**现场**：dev-1221（18:32 已确认收起后 `B活区 总0`）后用户 18:33/18:34 三图+诊断：全展开控制中心全部方块磁贴白底、滑块玻璃；通知中心连接卡白、滑块灰/时有时无；通知卡仍紫玻璃。18:34 诊断：`磁贴探=展开+600 ConnectivityQSTile bg=RippleDrawable#FFFFFFFF`、`QS探 选 ConnectivityQSTileViewImpl:RippleDrawable`（18:11 dev-1219 同字段为 `MediaGlassDrawable`）、`紧补=探44/包0/拒44/钩新305/紧根38/磁绘0/匿补187/匿拒0/清退49`、`末[第1次 包+0 玻璃0 裸[无在屏裸目标]]`、`包拒0`。即：可见态 `applyQsTrans` 对可见目标调用 `wrapQsTile` 全部静默返回 false（不计数、无原因）；重绘即补钩子 `磁绘0`（从未成功包裹）；`onTileBackgroundChanged` 没走“拒绝”分支（包拒0）。
**改动（仅加计数/快照字段，不改任何包裹、绘制、门控、缓存口径）**：
1) 新增 `noteQsApplyRej(v, reason)`：在 `applyQsTrans` 主 QS 循环里对三类原本静默跳过的路径补记——`透底非tile`、`低可见NN`、以及 `wrapQsTile` 返回 false 时记 `qsWrapRejectReason(v, cur)`；累计 `qsApplyRejCnt`，400ms 节流写 `qsApplyRejInfo` + traceKey `过拒 …`；诊断 `紧补=` 行后追加 ` 过拒N 过末[…]`。
2) 新增 `noteQsDrawSkip(v, reason)` 与 `qsDrawHookEntryCnt/qsDrawRejCnt`：`onViewDrawCheck` 入口即计 `绘进`，各早退分支记原因（`QS未可见/编辑态/未显示/尺寸/低可见NN/包败:原因`），400ms 节流写 `qsDrawSkipInfo`；诊断 `紧补=` 行追加 `绘进N/绘拒N/钩入N` 与 `绘因[…]`。
3) `onTileBackgroundChanged` 在 `enabled` 之后对磁贴类 View 计数 `qsBgHookEntryCnt`（`钩入`），用于核对系统换底钩子触发频率与成功/拒绝是否闭环。
4) `BuildTag.DIAG_BUILD="dev-1222"`。
**边界不变**：不改 GlassStyle/liveTint/浓度/radiusDp/Qyin/AGSL/`drawBNativeBlurCenter`/`drawMediaInner`/`MediaGlassDrawable`/`wrapQsTile` 判定；不改 `parkAllQsBBlur`/sct 停模糊（dev-1219~1221 全部保留）；不 commit/tag/push。
**构建交付**：APK `气泡胶囊 1.06.08 dev-1222.apk`，1875164 字节，SHA256 `f071ff7722a60f89d53f9d1564dde7be4958ba6b1ce2fd3f04b2e405dd7e75dd`，zipalign 4B、apksigner v2/v3 通过；`classes*.dex` 含 `dev-1222`（11 处）、`过拒`、`绘因`。回溯点 `回溯点 dev-1221/`。
**复测方法**：覆盖安装 dev-1222（重启 SystemUI）。①下拉展开控制中心/通知中心停稳约 1 秒看磁贴是否白底；②收起回桌面确认不糊；③收起后「复制等 PONG」回传：看 `紧补=` 行的 `过拒N 过末[…]`、`绘进/绘拒/绘因[…]`、`钩入N`。

### §19.377 dev-1223：祖先把关放行（玻璃不再被误撤成原底白）+ AGSL/中间模糊同帧同停
**现场**：dev-1222（18:51/18:55 诊断）：`磁贴探=展开+600 ConnectivityQSTile bg=MediaGlassDrawable`、`QS探 选 MediaGlassDrawable`、`块96[玻94~97]` → 已包裹；但 `B拒因[磁:anc254 hw3 滑:anc116]`、`玻画末 SquareQSTileViewImpl bstop anc`、`B因 祖[MzQSPanel:mz_quick_settings_panel a=0.01 lv6]`；用户三图：控制中心展开磁贴/媒体卡/连接卡系统白、通知中心滑块灰蓝（非玻璃），且收起/展开过程中出现 AGSL 已没而中间模糊仍残留的幽灵模糊（图二）。
**改动（按用户确认的 §19.377 两条）**：
1) **§19.377-1 同帧同停**：新增 `bSyncPark(host, code)`（对当前 host `parkBBlur`，计数 `bSyncParkCnt`，前 8 次 trace `同停 …`），在 `drawMediaInner` 的三个玻璃拒绝分支调用：`mainQsCollapseReason` 命中（撤窗a/窗移/收a/收移）、`drawBNativeBlurCenter` 失败且 `!bMissAllowsSnapshot`（bstop）、滑块 `centerOk=false`。保证 AGSL 停画与中间模糊注销在同一帧完成。保留 dev-1219/1221 的 `收停@类名`、`收停@窗a` 全量 park 不变。
2) **§19.377-2 祖先 alpha 门槛区分“真隐藏”与“外层承接显示”**：`drawBNativeBlurCenter` 的 `editAncestorAlpha(host) <= 0.05` 分支改为：仅当 `zone` 为 `磁/滑`、宿主 `attached && isShown && visibility=VISIBLE && visibleFraction>0.02`、`qsShadeRootCached` 在屏且 alpha>0.05、且 `lastPanelSurfAlpha >= 0.985`（窗口 Surface 仍完全不透明）四者同时满足时，不按 `anc` 停画、继续下发模糊/AGSL（计 `bAncPassCnt`）；否则维持原 `anc` 拒（并 `bSyncPark`）。
3) 诊断 `B分` 行追加 `同停N/祖放N`。
**边界不变**：不改 GlassStyle/liveTint/浓度/radiusDp/Qyin/AGSL/`wrapQsTile` 包裹判定/`drawMediaInner` 其它分支/`parkAllQsBBlur`/sct 停模糊/`MediaGlassDrawable.draw` 原底回退逻辑；不 commit/tag/push。
**构建交付**：APK `气泡胶囊 1.06.08 dev-1223.apk`，1875164 字节，SHA256 `f050e83ee8e080b5ff7a978c4451137b22ca3ffb8a2416a614b168f5c10fc3fe`，zipalign 4B、apksigner v2/v3 通过；`classes*.dex` 含 `dev-1223`（11 处）、`同停`、`祖放`。回溯点 `回溯点 dev-1222/`。
**复测方法**：覆盖安装 dev-1223（重启 SystemUI）。①展开通知中心/控制中心停稳 2 秒看连接卡、方块磁贴、媒体卡、两条滑块是否都是玻璃；②收起/展开过程看中间模糊是否与 AGSL 一起消失、桌面不残留；③收起后导出诊断，看 `同停N/祖放N` 与 `B分[磁/滑]`、`B拒因` 中 `anc` 是否明显下降。

### §19.378 dev-1224：路线A——主 QS 展开/回收动画期继续画玻璃（回 dev-1169「alpha 交系统乘算」口径），只在窗口 Surface 转场时停系统模糊
**现场与对照**：用户指出「1169 的展开和回收白卡都消失了」，要求对照差异。`v1.06.08-d1169` 主 QS 走快照磨砂 `drawFrostedFace`，`drawMedia` 只拦 visibility（`parentVisible` 不看 alpha，注释「淡入淡出由系统渲染层统一乘算」），无 `anc`/`mainQsCollapseReason` 撤画，所以动画期玻璃随系统 alpha 一起淡出、不露白；dev-1223 因 dev-1203/1204 的 `anc≤0.05` 撤回原底 + dev-1205/1206 的 `mainQsCollapseReason` 提前撤画，导致 Flyme 压祖先 alpha 时先露 `CustomSmoothCorner` 白底（展开白卡 / 回收白卡 + 幽灵模糊）。
**拟改条目（用户 2026-12-28 选「先用 A 路线，不行再换 B」）**：
1) **主 QS `磁/滑` 不再按祖先 alpha 停画**：`drawBNativeBlurCenter` 中 `zone=="磁"||zone=="滑"` 且非编辑页宿主（`!(qsEditMode && addPanelSaved.containsKey(host))`）时，`editAncestorAlpha(host)<=0.05` 只记录 `bAncBlockerInfo` 并计 `bAncPassCnt`，不再 `bSyncPark`/`bMiss("anc")`；`媒/详/编辑页`维持原 `anc` 拒绝。
2) **撤销主 QS 提前撤画**：`drawMediaInner` 不再调用 `mainQsCollapseReason` 撤画（磁/滑），`sliderDrawBefore` 不再按 `窗a/收a/窗移/收移` 提前交还原生；动画期继续画玻璃，alpha 交系统 RenderNode/Surface 乘算。
3) **系统模糊只在窗口 Surface 转场时停**：`drawBNativeBlurCenter` 在 `磁/滑` 且 `lastPanelSurfAlpha<0.5f` 时 `parkBBlur(host)` 并 `bMiss(zone,"窗收",host)`，不再重武装系统模糊（配合 dev-1221 窗口 `setAlpha<0.5` 的 `parkAllQsBBlur` 保证收起后 `B活区` 归零）；`bMissAllowsSnapshot("窗收")==true`，允许快照磨砂/整面 AGSL（Canvas 自绘、随 View/Surface alpha 淡出）接替，避免尾部露白。
**边界不变**：不改 GlassStyle/liveTint/浓度/radiusDp/Qyin/AGSL 边缘带、`wrapQsTile` 包裹/留玻/清退口径、`parkAllQsBBlur`、详情/通知/媒体卡/编辑页口径；不 commit/tag/push。
**构建交付**：APK `气泡胶囊 1.06.08 dev-1224.apk`，1875164 字节，SHA256 `67af7d518d65e117abb8c7357ec35e9c8fbc2ffc779fd6ae4cf7791d94bd5ce6`，zipalign 4B、apksigner v2/v3 通过；`classes*.dex` 含 `dev-1224`（11 处）、`dev-1223`（0 处）、`窗收`（2 处）。回溯点 `回溯点 dev-1223/`（已删 dev-1223 APK 与回溯点 dev-1222）。

### §19.379 dev-1225：修路线A 的 lastPanelSurfAlpha 收起后不复位（不再每帧误走「窗收」回退快照）
**现场（dev-1224 诊断 20:34:51）**：用户反馈「现在看到的颜色都是白底」。宿主自检：`B分[成/失/快/全/败 磁9/268/266/0/0; … 滑0/85/83/0/2]`、`B因[磁:窗收 QSTileViewImpl … 祖[FrameLayout:mz_qs_root a=0.00 lv3]]`、`收停21 收停末[收停@窗a0.45 12块(失主10)]`、`B拒因[磁:a2 滑:a2]`（missTop 未含窗收）、`过渡玻璃=挂12/释8/败0/画117/未0 末[挂12 ghost:ov:展后+60 FrameLayout 0x0 原=GhostedViewTransitio 兜=#4F1B5E93]`、`详情玻璃=ok4/…`、`块110[att110/显0/vis0/fr0/玻106]`。定位：dev-1224 新增的 `窗收` 门槛（`lastPanelSurfAlpha < 0.5`）依赖 `SurfaceControl.Transaction.setAlpha(notification_panel)` 钩子更新；Flyme 收起只把窗口 alpha 降到 0.45 后直接隐藏，下次展开不再 setAlpha(1.0)，于是 `lastPanelSurfAlpha` 永久停在 0.45 → 展开后磁贴/滑块每帧命中 `窗收` → `parkBBlur` + `bMiss("窗收")` → 回退 `快心` 快照（磁266、滑83；滑2失败露原生白），系统实时模糊（B 中心）几乎全部失效（仅首轮展开成9）。过渡玻璃（ghost/形变）走 `zone=详` 不受此门槛影响，诊断中 `画117`、`详121 ok` 正常出图，色值为共用设置 `#4F1B5E93`（蓝 #1B5E93 半透明）。
**拟改条目**：
1) **面板重新可见时复位窗口 alpha**：`enforceQsState` 的 `becameVisible` 分支把 `lastPanelSurfAlpha` 复位为 `1f`；面板不可见（`qsVisibleCached=false`）分支同样复位为 `1f`。真正收起时 `setAlpha<0.5` 仍会先触发 `parkAllQsBBlur`，收起残留仍归零（`B活区` 保持0）。
2) **`B拒因` 增列 `窗收`**：`bStatText` 的 `missTop` 码表加 `"窗收"`，后续诊断可直接看到该拒绝计数。
**边界不变**：不改 GlassStyle/liveTint/浓度/radiusDp/Qyin/AGSL、不改 `wrapQsTile`/留玻/`parkAllQsBBlur`/过渡玻璃 `attachTransitGlass` 与 ghost 接管、不改详情/通知/媒体卡/编辑页；不 commit/tag/push。
**构建交付**：APK `气泡胶囊 1.06.08 dev-1225.apk`，1875164 字节，SHA256 `21bac2de63f78a101b56ca7d177bed4084c352fb1cfa4fd032fc534b10b6fff7`，zipalign 4B、apksigner v2/v3 通过；`classes*.dex` 含 `dev-1225`（11 处）、`窗收`（2 处）。回溯点 `回溯点 dev-1224/`（已删 dev-1224 APK 与回溯点 dev-1223）。

### §19.380 dev-1226：撤销「窗收」门槛，改为隐藏时清模糊区（路线 A 修正）
- 复测 dev-1225 20:56:36：`B拒因[磁:窗收4035 a15 滑:窗收250 a8]`、`收停20 收停末[收停@窗a0.45 6块(失主6)]`、`B活区[窗1:总0]`、`磁贴探 … bg=RippleDrawable#FFFFFFFF`。`成` 仅 15 次（展开最初几帧），随后整段展开期被 `窗收` 拒绝 → 快照/原底占位，系统实时模糊被停，故白底依旧。
- 原因：Flyme 展开阶段也会对 `notification_panel` 的 Surface 调用 `setAlpha(0.45)` 且之后不再 setAlpha(1.0)；dev-1225 虽在 `enforceQsState` 可见/不可见分支复位 `lastPanelSurfAlpha=1f`，展开开始后被 0.45 覆盖并一直保持 <0.5，于是整段展开期命中 `窗收`。
- 改动：
  1. `drawBNativeBlurCenter` 删除 `(zone=="磁"||zone=="滑") && lastPanelSurfAlpha<0.5f` 的 `窗收` 停模糊门槛；路线 A 口径不变：动画期主 QS 磁贴/滑块正常下发系统模糊与 AGSL，View/RenderNode alpha 由系统乘算淡出。
  2. `bMissAllowsSnapshot` 恢复只允许 `cool/create*/param*`，移除 `窗收`；`bStatText` 的 missTop 码表移除 `窗收`（已不再产生）。
  3. 收起防模糊残留改由三处兜底：原有 `hookQsCollapsePark`（View alpha≤0.05）、`hookSurfaceTransactionTrace`（Surface alpha 跌破 0.5 时 `parkAllQsBBlur`）、以及 `enforceQsState` 不可见分支新增 `parkAllQsBBlur("收隐")`（面板确认隐藏时统一注销主 QS 模糊区；此后磁贴不再 draw，不会重武装）。
- 未改：GlassStyle/绘制/颜色/过渡玻璃/详情玻璃/滑块自身逻辑。

### §19.381 dev-1227：可见 QS 白底现场冻结（只读探针）与白树探误报修正
- 触发：dev-1226 21:32:29 诊断无法对应截图里下拉/收起过程中顶部连接卡与两条滑块的白底：`白树探 … bg=#FFFFFFFF` 是 `collectDrawableColor()` 反射 `MediaGlassDrawable.orig` 原始白色的误报；`B分`/`B拒因` 为启动以来累计（其中 `磁:a1373/滑:a176` 是收起末尾 `ownAlpha×祖先 alpha≈0` 的淡出帧），导出时系统已收起，环形缓冲只剩 `QS失联 不可见留玻 … 块108[玻106]` 和 Task 转场事件。
- 改动（纯只读诊断，不改绘制/颜色/模糊/收停/换底口径）：
  1. 新增 `noteQsWhiteFreeze(host, orig, drawAlpha, why)`：仅当宿主 attached、`isShown`、`alpha>0.05`、`editAncestorAlpha>0.05`、`drawAlpha>0.05`、尺寸≥80x40、位于 QS 容器内且非详情/过渡宿主时，冻结最后一次现场到 summary `白帧=N[类名:resName WxH@x,y a= anc= da= bg= orig= 因= 糊码=]`；80ms 限流，trace 前 12 条写 `白帧 …`。
  2. 两个调用点：`drawMedia()` 的 `界裁` 返回 false 与 `未画`（`drawMediaInner` 返回 false 走原底）分支；`gapExcludedTreeProbe()` 扫描到可见 QS 磁贴/滑块（`qsTileTargets/qsSliderTargets/类名 QSTile|Connectivity|SeekBar|Slider`）背景不是 `MediaGlassDrawable` 时记录 `因=扫描:<stage>`。
  3. `gapWhiteishColor()` 对 `MediaGlassDrawable` 直接返回 null，`gapTileSubtreeDump()` 的 `bg=` 对 MediaGlass 直接写 `MediaGlassDrawable`，消除 `#FFFFFFFF` 误报。
- 未改：GlassStyle/绘制/颜色/过渡玻璃/详情玻璃/滑块自身逻辑；未做 §19.381 形变 `setColor` 拦截（待另行确认）。


## §19.382 dev-1228 白帧探针去误报 + 换底当场冻结（纯只读）

- 01:58:44 诊断 `白帧=131[SquareQSTileViewImpl:qs_square_tile_view 193x193@1168,1525 ... 因=界裁]`：该方块磁贴是 QS 横向第二页/屏外磁贴（x=1168 > 屏宽 1080），`isShown=true` 但屏内无可见矩形，`moduleVisibleLocalRect()` 返回 null 被误记"界裁"；背景其实是 `MediaGlassDrawable`，并非白底。
- 修正：`noteQsWhiteFreeze()` 增加 `host.getGlobalVisibleRect(gr)` 且 `gr.width()>=40 && gr.height()>=24` 门槛，屏外/被裁没的磁贴不再进"白帧"。
- 新增调用点：`hookViewBackgroundSource()` 中，若可见 QS 磁贴/滑块（qsTileTargets/qsSliderTargets 或类名 QSTile/Connectivity/SeekBar/Slider）的背景被换成非 `MediaGlassDrawable`（含 `RippleDrawable`/系统原底），立即以 `因=换底:<bg>` 冻结现场。本次 01:58:35.089 形变日志已见 `tile 430x430 bg=RippleDrawable(-3)`，此后可抓到是谁在过渡期把磁贴换回原底。
- 不改 GlassStyle/绘制/颜色/模糊/过渡逻辑；`morphWriteEnabled=false` 不动。


## §19.383 dev-1229 主 QS 系统模糊不再乘祖先 alpha（落实 dev-1226 路线 A 口径）+ 滑块白帧扫描去误报

- 02:08:30 诊断：`B分 磁250成/181失(a177 hw4)；滑105成/174败(a174)`、`B拒因[磁:a177 hw4 滑:a174]`。主 QS 在展开/收起动画期（`mz_qs_root a=0.00~0.08`）虽然过了 `aa<=0.05` 的 `bAncPassCnt++` 放行，但 `drawBNativeBlurCenter` 末尾 `aInt = 255*a*editAncestorAlpha(host)` 仍乘了一次祖先 alpha → `aInt=0` 被拒 `a`，`sliderDrawBefore`/磁贴中心失败后直接退回原生（白底/蓝底），即用户截图里下拉过程中的白底。
- 修正：主 QS（zone=磁/滑，且非 qsEditMode 编辑归属宿主）`aInt` 只用自身 `a`，不再乘祖先 alpha；非主 QS（媒/详/编辑）仍乘祖先 alpha 防淡出影子。收起防残留仍由既有 park（View alpha≤0.05 / 窗口 setAlpha<0.5 / 收隐）兜底，不恢复 `lastPanelSurfAlpha` 门槛。
- `gapExcludedTreeProbe()`：滑块（BrightnessSliderView/qsSliderTargets/isSliderBarView）不参与「背景非 MediaGlassDrawable」白帧判定——滑块玻璃由 onDraw 前后钩子直接画、background 本来为 null；`白帧=87[...BrightnessSliderView...bg=null 因=扫描:展开+260]` 为误报，改为仅磁贴/连接卡类目标。
- 不改 GlassStyle/tint/圆角/AGSL 绘制/过渡逻辑。


## §19.384 dev-1230 展开早补探 + 白树/白帧误报收口

- 02:15:39 诊断：`像素2=展后+60 ... bc=#FFFFFFFF pb=90,330-516,750`、`展后+150 bc=#FFCFDEE9` —— 面板每次展开后约 60ms 连接卡/滑块区域还是系统白底，+150ms 才有玻璃，对应图二/图三“下拉通知/媒体卡后后方 QS 磁贴瞬间白卡”。首帧 `probeQsNow` 常在布局前落空，下一次 `qsPostExpandProbe` 原本要等 +420ms。
- 修正：`becameVisible` 后 `qsPostExpandProbeAt=now+60ms`、`qsPostExpandLeft=3`，补探节奏由 700ms 改为 120ms，`gapOk` 门槛 120→60ms，展开后 +60/+180/+300ms 连续补探包裹；不改扫描范围/其它口径。
- 白树 `whiteBgColorOf()` 跳过 `MediaGlassDrawable`（与 dev-1227 `gapWhiteishColor` 同口径），`白树 wbg2017 ConnectivityQSTileViewImpl bg=#FFFFFFFF` 系反射 orig 的误报。
- 间隙白帧扫描：父容器子树已有 MediaGlassDrawable（如 `UnifiedQSTileView` 内含 `SquareQSTileViewImpl`）时不再记 `因=扫描` 白帧；`白帧=15[UnifiedQSTileView bg=null 因=扫描:展开+350]` 误报消除。

## §19.385 dev-1230 形变 TransitionAnimator 浅白底拦截（首次落地）

- 02:15:29 `形变 ... tile 430x430 bg=RippleDrawable(-3)`，图四/图五展开/收起详情卡白卡；此前 01:58/02:13 诊断均见 `morphro frame #AAFFFFFF candidate=#AA1B5E93 GradientDrawable`，栈 `TransitionAnimator.startAnimation:595 <- AnimatedDialog.startAnimation:1151`，`morphWriteEnabled=false` 只记录不写，系统 setColor 把 `clearDetailAncBg()` 的蓝色兜底 `#4F1B5E93` 覆回白。
- 仅放开该形变栈：`hookMorphColorSwap()` 在 `TransitionAnimator/AnimatedDialog` 且 `isDetailMorphStack` 命中的浅白 `setColor` 上，把 RGB 改为 `notifStyleTint`，alpha 取 `min(原 alpha, tint alpha)`（本次 #AAFFFFFF→#4F1B5E93），登记 `morphTintOrig` 原色（收尾 restore 照旧恢复），累计 `morphAnimSwapCnt`，trace 写 `morphcolor ... anim=1`。
- `morphWriteEnabled=false` 仍保留，非形变栈不写；不改 GlassStyle/tint/绘制/模糊。


## §19.386 dev-1231 长按 Ripple 立即重包 + 形变 tint 不再还原白色

- 02:30:19 诊断：`形变 ... tile a=1.00 430x430 bg=RippleDrawable(-3)` 在展开/收起详情全程（+0/+90/+900ms）都是白色 Ripple；系统长按把 QS 磁贴背景换成 Ripple 后没被包回，形变源/g变/ghost 看到的就是白卡。`morphcolor frame #AAFFFFFF->#4F1B5E93 ... anim=1` 仅命中一次，但随后 `restore` 把登记的原始 `#AAFFFFFF` 写回、`updateLocalState` 又写白，收起仍白。
- 修正 1：`hookViewBackgroundSource()` 中，当在屏 QS 磁贴宿主（ConnectivityQSTile/QSTileViewImpl/SquareQSTile/QsMediaView）背景被换成 `RippleDrawable` 时，`mainHandler.post` 等系统写完立即 `wrapQsTile(v, cur)` 重包为 MediaGlassDrawable，trace 记 `ripwrap ...`（≤12 条）。
- 修正 2：形变栈改过 tint 的 Drawable 记入 `morphAnimKeep`；此后对该 Drawable 的浅白 setColor 一律继续改 tint（不受调用栈限制），`restoreMorphTint()` 跳过它不再写回 `#AAFFFFFF`（日志 `morphcolor restore ... skipAnim=N`）。
- 白帧扫描：父容器子树含滑块（BrightnessSliderView/SeekBar）时不记扫描白帧（`白帧=69[UnifiedQSTileView 193x430 bg=null]` 误报消除）。


## §19.387 dev-1231 1169 ghost 滤色兜底恢复（不撤过渡玻璃）+ 形变 keep 跨收起保留

- 1169 §19.322 的 ghost 替换方法是 `ghostTintOne()` 给 `GhostedViewTransition` 的 WrappedDrawable 设 `PorterDuffColorFilter(#74D9A9E3, SRC_IN)`；dev-1208 把 ghost 改为 `attachTransitGlass`（MediaGlassDrawable，orig 为原 WrappedDrawable）后，`isGhostBgDrawable()` 不再命中 MediaGlassDrawable，兜底滤色丢失。
- 修正 1：`ghostTintUnit()` 挂上/已是过渡玻璃后，`ghostTintMediaOrig()` 只对 `MediaGlassDrawable.orig` 设置 `transitTintColor` 的 SRC_IN 滤色；`drawMedia` 正常画玻璃时不使用 orig 的 colorFilter，只有玻璃未画成回退 orig 时才走染色兜底，玻璃路径不回退。trace 记 `ghost兜 ... 色=#...`。
- 修正 2：`restoreMorphTint()` 跳过 `morphAnimKeep` 时不再把 drawable 移出 keep；keep 清单在下一次手势 DOWN 才清空。这样收起阶段系统对同一形变 Drawable 再 `setColor(#AAFFFFFF)` 仍会命中 hook 改回 tint，避免 `restore` 之后 `updateLocalState` 又画回白色。
- 修复构建：BuildTag.kt 被清空导致 `compileReleaseKotlin` 失败，恢复为 `DIAG_BUILD="dev-1231"`。


## §19.388 dev-1232 过渡玻璃下垫 1169 口径 tint（不撤玻璃）+ keep 跨收起保留修正

- 02:41:42 dev-1231 诊断：`ghost=见4/玻4`、`过渡玻璃=挂6/释4/画61/未0`、`GHOST 移V` 后背景已是 `MediaGlassDrawable`，但用户看仍是白板；`QS探 选[ConnectivityQSTileViewImpl:RippleDrawable=#ffffffff]`、`磁贴探 ConnectivityQSTile bg=RippleDrawable#FFFFFFFF`、`形变 tile 430x430 bg=RippleDrawable(-3)` 仍在；`morphcolor restore n=1 ok=1 skipAnim=0 swaps=3` 说明收起手势的 DOWN 先把 `morphAnimKeep` 清空，close restore 又把 `#AAFFFFFF` 写回。
- 修正 1：`MediaGlassDrawable` 增加 `underlayTint`；`attachTransitGlass()` 创建的过渡宿主（ghost/形变层/弹窗/QS 过渡层/间隙卡）统一用 `transitTintColor()` 在 `draw()` 最前面垫一层圆角半透明 tint，再画 `drawMedia` 玻璃；玻璃正常画出时仍以玻璃为主，玻璃未画成时不再回退白色原底。即 1169 的“白底替换”垫在玻璃下面，玻璃效果不回退。
- 修正 2：`morphAnimKeep` 不在 DOWN 无条件清空，只在 `!inDetailMorphPeriod() && !closeRestorePending` 的普通手势清理，避免收起手势清掉形变 keep 导致 restore 写回白。
- 未改 GlassStyle/AGSL/系统模糊/QS 主玻璃正常绘制参数。


## §19.389 dev-1233 滑块宿主浅色背景压制 + 音量条补收与滑块现场冻结

- 02:51:02 dev-1232 诊断：`B分 滑768/0`、`B拒因 滑:-`，滑块模糊全成功，但截图音量条仍灰白轨道+蓝色进度；判断音量条宿主自身 `background` 为浅色轨道（不是 ProgressBar 的 mCurrentDrawable 层），`View.draw` 会先画背景把玻璃盖住。
- 修正 1：新增 `suppressSliderBg()`，在 `onViewDrawCheck`（View.draw 之前）和 `ensureSliderLayers()` 中把滑块宿主（SeekBar/ToggleSeekBar/slider/volume/bright 命中）的浅色背景压制为透明 `ColorDrawable(0)`，原底存 `sliderBgSaved`，`restoreSliderLayersFor/restoreAllSliderLayers` 还原；保留蓝色进度层。
- 修正 2：滑块发现放宽，`ToggleSeekBar/SeekBar` 无论类名是否含 bright/volume/slider 都纳入；`hookSliderDraw` 仍按类去重挂 onDraw。
- 诊断：新增 `滑诊[...]` 冻结最近一次 probe 的滑块 class/res/尺寸/bg/mCurrentDrawable 层与白轨识别结果，收起后可导出。
- 不改 GlassStyle/AGSL/系统模糊/滑块蓝条不透明口径。


## §19.390 dev-1234 首次展开/系统换底时 QS 磁贴当场补玻璃（修“要先点详情卡再上下滑才正常”）

- 用户反馈：dev-1233 后白板/音量条基本可用，但首次进通知中心 QS 磁贴仍白；必须先点一次详情卡“替换白卡”，再上下滑通知卡遮挡/显示 QS 磁贴才正常。诊断 03:00:28：`白帧=3[SquareQSTileViewImpl ... bg=CustomSmoothCornerDrawable 因=换底:CustomSmoothCorner]`、`QS探 选[...ConnectivityQSTileViewImpl:RippleDrawable=#ffffffff]`、`磁贴探 ConnectivityQSTile bg=RippleDrawable#FFFFFFFF`。
- 修正 1：`onViewDrawCheck()` 不再只认 `qsVisibleCached`；只要 `!qsEditMode` 且该磁贴视图 `isInQs(v)`（已在 QS 树、显示/已连接），即使缓存还落后一帧也当场 `wrapQsTile`，赶在该帧 `drawBackground` 前补玻璃。
- 修正 2：`hookViewBackgroundSource()` 把原来的 Ripple 专用重包扩展为所有 QS 磁贴宿主（ConnectivityQSTile/QSTileViewImpl/SquareQSTile/QsMediaView/DeviceCenterQSTile），凡是背景被系统换成非 `MediaGlassDrawable` 且可包（Ripple/浅色卡底）时，`mainHandler.post` 立即 `wrapQsTile` 重包并记 `ripwrap`，不再等探针或详情卡交互。
- 不改 GlassStyle/AGSL/系统模糊/滑块绘制。

## §19.391 dev-1235：B 模糊中心与 AGSL 玻璃边缘成套（滑块/磁贴同进同退）

- 问题：拖动亮度条时控制中心背景板露桌面，QS 磁贴仍有系统模糊但 AGSL 玻璃折射消失；滑块同样只留模糊。
- 规则：`drawMediaInner` 的 frostedB 主路在 `drawBNativeBlurCenter` 成功后，必须实际画成 AGSL `edgeOnly=true` 边缘带；若边缘失败则尝试整面 AGSL（`edgeOnly=false`）；两者都失败（无帧/绘败/无GPU）时调用 `parkBBlur(host)` 并返回 false 交原底，禁止只保留系统模糊。
- 滑块：`sliderDrawAfter` 的 AGSL 边缘失败先整面兜底，仍失败 `parkBBlur(v)`；`sliderDrawBefore` 的 B 中心也由 `parkBBlur` 一并收口。
- 诊断：`B分` 后新增 `B缘[类名:边|整|无帧|绘败|成套撤B]`；`滑.rim整/滑.rim败` 计入 `B分` 既有口径。
- 滑块轨道：`sliderDrawAfter` 画后再执行一次 `ensureSliderLayers`，压掉系统 onDraw 内重写的白轨 Gradient 层。

## §19.392 dev-1235：首次展开 QS 磁贴换底即重包（不等详情卡/滑通知）

- 问题：不开详情卡时首次展开仍有 QS 方块磁贴保持 `CustomSmoothCornerDrawable` 白卡；需先点详情卡再滑通知才转玻璃。
- 修复：`hookBackgroundTrace` 内新增 `quickRewrapQsOnBgSet(v,d)`，不再受触摸窗口限制；QS 磁贴类宿主背景换为 Ripple/CustomSmoothCorner/浅色卡底时 post 主线程立即 `wrapQsTile` 重包（尺寸未定也排队，尺寸合法后再包）。
- `wrapQsTile` 外层为透明壳且存在覆盖 ≥72% 的内层浅底时，新增 `wrapCoveringLightDescendants` 直接包裹内层真实浅底（允许 ViewGroup），不再放弃整块磁贴。
- `onViewDrawCheck` 包裹失败时同样尝试 `wrapCoveringLightDescendants`；`hookViewBackgroundSource` 去掉触摸窗口前置与 SmoothCorner 类名兜底。

## §19.393 dev-1236：拖动亮度条期间隐藏其余 QS 磁贴（随透明背景一起收）

- 用户确认口径：拖动亮度条时大面板背景透明 → 系统模糊与 AGSL 玻璃作为一套，除正在拖的亮度条外，其余 QS 磁贴/滑块一起隐藏（不在），松手立即恢复。
- 触摸识别：`hookTouch` 增加叶子 `View.dispatchTouchEvent` 钩子；只对滑块宿主（自身或上溯 3 层命中 `isSliderBarView`）响应。亮度判定顺序：contentDescription 含亮度/bright → true、含音量/volume → false；resName 含 bright/volume；兜底为同尺寸竖胶囊滑块中最左一枚。
- 拖动开始：记录 `brightnessDragging=true`、`brightnessDragSlider`；对 `qsTileTargets`、`qsSliderTargets`、`mediaWraps` 中除亮度条外所有宿主，保存原 alpha 到 `brightHideSaved`、`parkBBlur`、`alpha=0`。
- 拖动期间：`drawMedia` 对非亮度条宿主直接返回 false 并撤 B；`sliderDrawBefore` 非亮度条隐藏并跳过；`onViewDrawCheck`/`wrapQsTile` 对新出现磁贴也保存并 alpha=0。亮度条本身照常绘制玻璃+模糊。
- 松手/取消：`endBrightnessDrag` 恢复保存的 alpha 并 invalidate；后续正常重绘重建 B 模糊与玻璃。
- 诊断：`亮拖 始 ... 隐=N` / `亮拖 收 复原=N 磁=... 滑=...` 进关键环；`touchHook` 末尾增加 `+叶` 标识。

## §19.394 dev-1237：亮度拖动改为通知栏坐标命中 + 首展直接扫 QS 补玻璃

- 问题：dev-1236 的 `View.dispatchTouchEvent` 叶子钩子在 Flyme 亮度条上未触发（诊断无 `亮拖` 记录）；且首次展开仍有磁贴保持系统白底，要点详情卡才替换。
- 亮度识别：`onShadeTouch` 的 DOWN 用 `ev.rawX/rawY` 命中 `qsSliderTargets` 屏幕矩形（12px 容差）；命中且 `sliderIsBrightness` 则 `startBrightnessDrag`，MOVE 保持隐藏，UP/CANCEL 或 `restoreQsTrans` 立即 `endBrightnessDrag` 恢复。
- 亮度条保留：`hideViewForBrightnessDrag` 跳过 `brightnessDragSlider`；开始时若亮度条 alpha=0 则恢复并移出保存表；`keepBrightnessDragHidden` 每帧 MOVE 确保其可见、其余磁贴/滑块持续隐藏。
- 首展白卡：`becameVisible` 时新增 `firstExpandWrapSweep("首展")`，并在 +80ms/+220ms 各再扫一次：遍历 `mainQsRecoveryRoots()` ≤600 节点，对可见 ≥120 的 `isQsTileNode`/QSTile 类宿主，背景非 MediaGlass 即 `wrapQsTile`，外层失败则 `wrapCoveringLightDescendants` 包内层浅底。
- 诊断：新增 `初扫[首展] 包N 内M 裸[类名 尺寸 bg 因]` 关键 trace。

## §19.395 dev-1238：QS 磨砂中心半径对齐通知卡原生模糊

- 用户口径：通知卡不动，QS 磁贴改成与通知卡一致；通知卡原生 NBV 模糊保持唯一一层，QS 叠 AGSL 边缘+Qyin 不改。
- 现状差异：QS `drawBNativeBlurCenter` 用 `GlassStyle.radiusDp*density`（当前 6dp/16px）；通知卡原生 NBV 模糊半径来自 Flyme 默认/通知补丁（`rDp*10` 单位），视觉更厚更白。
- 实现：新增 `probeNativeNotifBlurRadius()`，每 500ms 从 `observedNotifBackgrounds` 的 `NBV.mBackground` Drawable 反射读取字段含 radius（非 corner）或 `getBlurRadius/getRadius` 的实际值并缓存；QS 中心优先使用该值，未采到通知样卡时回退 `radiusDp * 10`（与通知补丁同口径），上限 400。颜色仍用 liveTint，圆角/裁剪/AGSL 边缘与 Qyin 不变。
- 诊断：`B末` 标注 `r...(通知)` / `r...(默认)`；`B分` 后新增 `通糊[Drawable类 r=.. c=#..]`。

## §19.396 dev-1239：QS 磨砂中心直接改用 Flyme 同源系统模糊（MzBlurUtils）

- 用户口径：通知卡不动，QS 磁贴直接复用通知卡同款 Flyme 系统模糊，不再自建 AOSP BackgroundBlurDrawable/不再靠半径探测。
- 模板捕获：`patchBlurDrawable` 每次给通知卡下发 Flyme 模糊时保存 `MzBlurUtils.setBackgroundBlurDrawable` 的 Method 与调用模板（args[0] 置空避免持有 View）；模板含已补丁的 tint=liveTint 与 radius=radiusDp*10。
- 创建：新增 `obtainFlymeBlurDrawable(host)`，用模板把 args[0] 换成 QS 宿主反射调用，读取返回值或宿主 background 变化拿到 Flyme 模糊 Drawable，随即恢复宿主原背景；期间 `inMzBlurCreate` 守卫阻止 QS 重包/换底钩子误响应；成功后登记 `flymeBlurDrawables` 与 `allModuleBlurDrawables`。
- 使用：`drawBNativeBlurCenter` 创建阶段对 磁/滑/媒 优先调用上述入口，失败才退回 `NativePanelBlur.create`；Flyme Drawable 用 `styleFlymeBlur` 逐个尝试 setBlurRadius/setColor/setCornerRadius（失败不整块丢弃），bounds/clip/圆角/alpha 与 AGSL 边缘/Qyin 流程不变；系统模糊与玻璃仍成套撤。
- 诊断：新增 `同源糊[...]`（成功类名/参数个数或失败原因）；`B末` 增加 `同源<类名> ...`。

### 19.397 dev-1240 退场淡出时序对齐 + 白卡现场历史留存
- 退场：新增 `qsExitFadeAlpha`（1→0）与稳定基线 `qsStableSurfAlpha/qStableSurfAt`。`hookSurfaceTransactionTrace` 仅在同一次可见周期内、方向反转/稳定 180ms 后按 `a / 基线` 计算淡出比例；展开方向不复位成淡出（兼容 Flyme 展开 0.45 不再回 1）。`onQsCollapseWatch` 同步取降的 View alpha 上限。
- 应用：主 QS 玻璃（`MediaGlassDrawable` ownAlpha）与 B 系统模糊中心（`drawBNativeBlurCenter` 传入 a）共用 `qsExitFadeAlpha`；4 条滑块中心与 AGSL 边缘同步乘；收起不再在 Surface alpha 0.5 一刀切停 B 模糊，改为 `qsExitFadeAlpha <= 0.06` 才 `parkAllQsBBlur("收停@窗a...")`。通知卡路径未改。
- 白卡：`qsWhiteFreezeInfo` 保留最新现场，同时 `qsWhiteFreezeHist` 保留最近 4 条不同样本（`白史[...]`）；收起/展开不复位，导出汇总携带 `白史` 与 `收淡=xx(基xx)`。

### 19.398 dev-1241 退场与通知卡同源 alpha + 主面板白卡 PixelCopy 证据
- 退场：`prepare(fullCard=true)` 记录通知卡 `mDrawableAlpha` 为 `notifFadeAlpha`（最近 1.2s 有效）；`exitFadeNow()` 取通知卡 alpha 与窗口/View 退场 alpha 最小值。主 QS 玻璃、B 模糊中心、4 条滑块中心和 AGSL 边缘统一使用该值。移除 dev-1240 的 180ms 延迟门槛；展开前 450ms 内的 Surface alpha 下降只作基线，不误判退场；View 退场判断改为该 View 到根链 alpha 乘积，不再跨 View 比较单一 prev 值。
- 白卡证据：`gapTilePxProbe` 增加通知卡 NBV 区域（最多 2 块），展开 +110/+310/+520/+600 四拍后台单发 PixelCopy（仍小区域、全局互斥、600ms 超时）；统计增加 `白底` 判据（mean>232 且 sd<6）；`tilePxHist` 保最近 4 拍，汇总输出 `像素磁史[...]`。原有 `白帧/白史` View 钩子留存不变。
- 诊断：`收淡=有效值(窗xx/通xx 基xx)`。

### 19.399 dev-1242 退场抓取失败专项探测（只读，不改淡出行为）
- 新增 `退探[...]` 环形样本（12 条、40ms 节流）：`vA` 记录 Notification/Row/Shade/QS/Panel View.setAlpha 变化；`scA` 记录 notification_panel Surface alpha 变化；`nbvDA` 钩 `NotificationBackgroundView.setDrawableAlpha`（若存在）记录实际写入值；汇总加 `nbvDA钩=0/1`。
- PixelCopy 失败信息改为带异常 message（最多 48 字），便于确认主面板窗被拒的具体原因。
- 未改 dev-1241 的淡出取值与 B 模糊停靠时机。

### 19.400 dev-1243 退场直跟通知卡 NBV alpha + 低 alpha 不回退白底
- dev-1242 实测 `退探`：收起时 `NotificationBackgroundView.setDrawableAlpha` 125→54（展开 105→254），同时 `notification_panel` Surface alpha 0.44→0.06→0.02→0.01；证明通知卡退场走 NBV setter，不是 prepare 里的 mDrawableAlpha 读取时机。
- 改动：`setDrawableAlpha` 钩子在可见满 450ms 后把下降值写入 `notifFadeAlpha`（a>=254 复位），`exitFadeNow()` 继续取它与窗口退场的较小值；`notifFadeAlpha<=0.5` 时立即 `parkAllQsBBlur("收停@nbvDA...")`，玻璃 BG 继续随 alpha 淡出。
- 低 alpha：主 QS 玻璃 `effAlpha<=0.006` 时不再回退原底（原底为 Ripple/白），直接画空并 park 本 host 的 B 模糊，消掉退场末段 `糊码=a` 闪白。
- PixelCopy 仍未改变（四拍均 `Only able to copy windows with decor views`，主面板窗不是 decor view，PixelCopy 不可用）。

### 19.401 dev-1244 修复 NBV 小值把 QS 玻璃锁成全透明
- dev-1243 实机控制中心全白：`setDrawableAlpha` 钩子把展开/隐藏阶段写入的小值（如 0）当成退场，`notifFadeAlpha` 变 0 并持续刷新，主 QS 玻璃 `effAlpha` 恒低，只剩系统白底。
- 修复：记录 `lastNbvDa`；仅在可见满 450ms 且新值 `a>=24`、`a<prevDa`、`prevDa>=80` 时接受下降（125→54），`a>=254` 复位 1；`exitFadeNow` 采用 NBV 值的有效期从 1200ms 缩短到 320ms，过期回落到窗口 alpha；隐藏/展开复位 `lastNbvDa=-1`。退场同步逻辑（NBV<=0.5 停 B 模糊）保留。

### 19.402 dev-1245 过渡期换底后延后补包 Square 磁贴
- dev-1244 诊断：全白已消（B糊 1198 成），退场同步生效（scA 0.45→0.16…，收停@nbvDA0.11 23块）；白帧仅剩 5 条 `SquareQSTileViewImpl bg=CustomSmoothCornerDraw 因=换底:CustomSmoothCorner`（y≈2000 方块磁贴）。
- 修复：`onTileBackgroundChanged` 在 `inTransitWrap` 期间遇到 QS square 磁贴被系统换回原底时不直接丢，postDelayed 120ms 待过渡结束且仍可见、背景非 MediaGlass 时重跑 `onTileBackgroundChanged` 补包；过渡玻璃宿主本身仍排除。不改退场 alpha 与 B 模糊口径。

### 19.403 dev-1246 过渡期 Square 换底补包改为多拍重试
- dev-1245 诊断：白帧从 5 降到 3，仍为 `SquareQSTileViewImpl @89,2000 bg=CustomSmoothCornerDraw 因=换底:CustomSmoothCorner 糊码=-`；dev-1245 的 120ms 单次重试仍落在 `inTransitWrap`（收起过渡约 400ms）内或已不可见被 `qsVisibleCached` 拦掉。
- 修复：`inTransitWrap` 期间对 QS tile 换底改为 120/320/600ms 三拍重试，只要求 attached、宽高≥120、背景非 MediaGlass、过渡结束；不再要求 `qsVisibleCached`（隐藏态按既有 `onTileBackgroundChanged` 隐藏重包路径处理）。

### 19.404 dev-1247 过渡重入保护按宿主收窄，QS 换底同帧同步补包
- 问题：dev-1245/1246 展开期重包滞后，根因是全局 `inTransitWrap` 把普通 QS 磁贴的系统换底事件/绘制钩子一并拦截，`quickRewrapQsOnBgSet` 入口被拦后不排队，只靠 120/320/600ms 重试。
- 修改：新增 `inTransitWrapHost: View?`，过渡包裹保护只对当前正在被写入的宿主 View 生效（`isTransitWrapHost(v)`），不再全局拦截其它 QS 磁贴；`wrapQsTile/quickRewrapQsOnBgSet/onTileBackgroundChanging/onViewDrawCheck/onTileBackgroundChanged/qsWrapRejectReason` 全部改为按宿主判断。
- 同时保留 `installTileBackgroundHooks` 的 after 钩子同步 `onTileBackgroundChanged`（系统写完背景同一调用栈立即换回玻璃），120/320/600ms 多拍仅作兜底。

### 19.405 dev-1248 状态栏容器禁止进入详情祖先染色
- 问题：dev-1247 诊断 `10:42:05.731 anc FrameLayout:status_bar_container<-BarTransitions$BarBackgroundDrawable fill=#4F1B5E93 oldc=#FF000000`，详情打开时 `clearDetailAncBg` 把 state_bar_container 当普通 FrameLayout 祖先改底，导致解锁进桌面状态栏显示异常。
- 修复：新增 `isDetailAncProtected`，排除 statusbar/status_bar/BarTransitions/NotificationShadeWindow/StatusBarWindow/mz_root_container 及状态栏资源名；`clearDetailAncBg` 跳过其背景与前景修改；`restoreProtectedDetailAnc` 在清理/恢复时优先还原误存的状态栏容器。未改 dev-1247 过渡保护与白底补包逻辑。

## §19.406 dev-1249 状态栏染底自愈与写入拦截
- dev-1248 保护 `status_bar_container` 后诊断不再出现 `anc status_bar_container`，但真机仍见顶部 #4F1B5E93 圆角色带，判定为旧残留或绕过详情祖先路径的染色。
- `ShadeGlassSkin.healStatusBarContainer(root)`：状态栏注入 attach 时在状态栏子树内查找 `status_bar_container`/状态栏类视图，若背景仍为我们的 `transitTintColor` GradientDrawable 则替换为透明并记 `heal statusbar bg`。
- `hookBackgroundTrace` 的 before 钩子增加 `sbar-guard`：凡受保护状态栏容器被写入我们的兜底渐变底，直接 `resultSet=true` 跳过原写入。
- `clearDetailAncBg` 遇到受保护容器且带兜底底时立即透明自愈。
- 窗口透明化、QS 玻璃与过渡保护逻辑未变。

## §19.407 dev-1250 下拉通知中心掉帧优化
- 根因：dev-1249 诊断 `QS耗=探72次/7173ms/最大253ms`、`滚帧260/均80ms/卡165/峰485ms`、`紧补=探39/包0/拒39`；下拉展开期间 `tightRescanVisibleQs` 每 300ms 全树 `probeQsNow()` 最多 12 次、`qsPostExpandLeft=3` 早补、`detailBurst` 触摸连拍与 `detailWatch` 误把常驻全屏窗当详情窗每 300ms 巡检，叠加成主线程阻塞。
- `detailWatch` 窗口判据由 `hasExtraDetailWindow()` 改为精确的 `hasVisibleDetailWindow()`，只认真实详情 DecorView。
- `detailBurst` 仅在按住未滑动或详情目标/真实详情窗存在时执行；新增 `touchDownActive` 标记，抬手后空洞连拍跳过。
- 紧补 `tightRescanVisibleQs`：手势后 2.5s 内跳过；每窗上限 12→4；间隔 300→600ms。
- 展开后早补 `qsPostExpandLeft` 3→1，改为 +180ms 起一次；`noteQsLost` 节流 1s→3s。
- 未改玻璃/模糊绘制、通知卡与 QS 观感配置。

## §19.408 dev-1251 展开缓存命中跳过全树 BFS
- dev-1250 诊断：`QS耗=探101次/7360ms/最大216ms`、`紧补=探43/包0/拒43`、`滚帧3563/均26ms/卡953/峰500ms`，`白帧=31`；紧补仍每窗空转且重新展开每次强制全树 probeQsNow。
- 新增 `qsCacheUsable()`：缓存 QS 根仍 attached、目标非空且至少一块在挂 MediaGlassDrawable 即视为有效。
- rootWatch 重新展开时 `qsNeedProbe = !qsCacheUsable()`；enforceQsState 的 becameVisible 分支缓存有效时跳过全树 probeQsNow，直接 applyQsTrans；诊断新增 `缓跳` 计数。
- `tightRescanVisibleQs` 不再调用 `probeQsNow()`，只对现有目标 applyQsTrans（新磁贴由 setBackground/onDraw 钩子接管）。
- `qsPostExpandLeft` 保持 1 次但推迟到 +520ms（展开动画后），避免动画中阻塞。
- 未改玻璃/模糊/通知卡/QS 观感配置。

## §19.409 dev-1252 隐藏不重包 / 展开重包 / 收起保玻璃实验
- 按用户指示试三项：隐藏时不重包、展开通知栏重包、收起时不重绘白卡。
- 隐藏态 `!qsVisibleCached`：`quickRewrapQsOnBgSet`、`hookViewBackgroundSource` 的 post 重包、`onTileBackgroundChanged` 全部直接跳过并累计 `隐跳`；不再对隐藏期系统换底补玻璃。
- 收起中 `qsCollapseGuard(v)`（`qsVisibleCached` 且 `qsExitFadeAlpha<0.98` 或 `mainQsCollapseReason(v)!=null`）：before 钩子拦截系统把已包 MediaGlassDrawable 的磁贴/滑块换回 CustomSmoothCorner 白底，`resultSet=true` 保留现有玻璃，累计 `收保`。
- 展开时 `qsCacheUsable()` 放宽为 QS 根仍在挂且至少一个目标实例 attached；`becameVisible` 后既有 `applyQsTrans()` 会对已是系统原底的目标统一重包，无需全树 BFS。
- 诊断 QS耗新增 `/收保N/隐跳N` 计数；玻璃/模糊/通知卡配置未改。

## §19.410 dev-1253 展开首帧 isShown 放行重包
- dev-1252 诊断：`QS耗=探6次/235ms/最大48ms/缓跳5/收保0/隐跳1467`、`紧补=探0/包0/拒0`，下拉探针耗时大幅下降；但 `白帧=4` 均在展开期 anc=0.90~1.00，`收保=0`。
- 原因：展开首帧 `qsVisibleCached` 尚未翻转时，`quickRewrapQsOnBgSet` / post 重包 / `onTileBackgroundChanged` 按隐藏态直接跳过，磁贴已 isShown 但没重包。
- 三处门控改为 `!qsVisibleCached && !v.isShown` 才跳过；展开首帧磁贴已显示时放行系统换底重包，完全隐藏（根 INVISIBLE/isShown=false）仍不重包。
- 收起 `qsCollapseGuard` 保留；玻璃/模糊/通知卡配置未改。

## §19.411 dev-1254 方块磁贴换底调用栈诊断
- 在 `hookBackgroundTrace` 的 before 钩子中，仅当 `SquareQSTileViewImpl / QSTileViewImpl / ConnectivityQSTile / DeviceCenterQSTile` 被换成类名含 `SmoothCorner` 的 Drawable 时抓取调用栈。
- 120ms 限流、每次记最近一次 6 帧系统侧调用（过滤模块/Xposed 帧），字段 `换底栈=` 写入 QS 诊断行，持续保留供收起后导出。
- 只读诊断，不改任何换底/玻璃/模糊行为。

## §19.412 dev-1255 可见态截住 handleStateChanged 白底写入
- dev-1254 换底栈：`QSTileViewImpl.handleStateChanged:860 → setClickable:724 → View.setBackground:26812 → setBackgroundDrawable` 写入 `CustomSmoothCornerDrawable`。
- before 钩子：可见态且非编辑/非详情/非过渡宿主下，若视图片已是 `MediaGlassDrawable`、类为 QS 磁贴且系统写入类名含 `SmoothCorner` 的 Drawable，直接 `resultSet=true` 跳过原写入，保留现有玻璃，累计 `态保`。
- 用 ThreadLocal 标记让同调用栈 after 观察钩子跳过本次参数，不误记白帧；诊断 QS耗新增 `/态保N`。
- 隐藏/收起保玻璃逻辑、玻璃/模糊/通知卡配置未改；`换底栈=` 保留供观察是否还出现新的系统换底路径。

## §19.413 dev-1256 展开通知中心局部补扫 compact 控制区 / 滑块可见性放行
- dev-1255 12:45 诊断：`块96[att96/显0/vis0/fr0/玻65]`、`QS探 选[QSTileViewImpl:CustomSmoothCornerDrawable=#ff000000,#ffffffff,#80ffffff；SquareQSTileViewImpl:...]`、`B分[滑198成/359败]`、`B拒因[滑:a]`（`mz_qs_root a=0.00`）；通知中心顶部无线/移动/蓝牙连接卡与亮度/音量条回到系统白底。
- 根因：dev-1252/1253 隐藏不重包后，dev-1251 `cacheSkip` 跳过重新展开时的全树 probe；顶部 compact 控制区 `QSTileViewImpl` 不在 `MzQSContainerImpl` 的 `qsRootCached` 扫描覆盖内，未进入 `qsTileTargets`，仍为 `CustomSmoothCornerDrawable`。`白帧=0` 只是 `态保` 截住了后续换底。
- 新增 `scanCompactQsHeader(root, now)`：仅在 `becameVisible` 展开首帧调用，节点上限 900、深度 16，只补扫顶部 compact 连接卡 `QSTileViewImpl/SquareQSTileViewImpl/connectivity_tiles` 与紧凑滑块宿主（`SeekBar/ToggleSeekBar/slider/bright/volume`），补进 `qsTileTargets` / `qsSliderTargets` 后 `wrapQsTile` / `hookSliderDraw`；不恢复 9000 节点全树 BFS。诊断 QS耗新增 `/局补N/局包N`。
- `onViewDrawCheck`：QS 磁贴绘制类在非编辑、非锁屏、自身在屏、可见比例>0.02、非编辑容器时，不再仅因 `!qsVisibleCached && !isInQs(v)` 跳过，允许首帧当场重包顶部 compact 控制行。
- 新增 `sliderEffectiveFade(v)`：滑块自身在屏可见、尺寸达标、可见比例>0.02、非编辑且不是收起退场（`mainQsCollapseReason(v)==null`）时，若 `exitFadeNow()<0.004`（`mz_qs_root` 祖先 a=0 导致退场值归零）则按 1.0 下发滑块 B 模糊与 AGSL 边缘，避免 `滑:a` 拒画。
- 保留隐藏不重包、`态保` 截系统换底、收起保玻璃既有逻辑；通知卡与 QS 观感配置未改。

## §19.414 dev-1257 白卡/粉卡统一玻璃折射与滑块白轨保持
- 问题：dev-1256 12:57 诊断确认 ty2020 音量提示窗新增时被 `whiteswap addw2020` 把 `DecorView/PhoneWindow` 白色背景从 `#FFFFFFFF` 染成 `#AAD9A9E3`（截图呈半透明紫粉卡）；ty2017 蓝牙详情 `root_tile_dialog` 的祖先 `LaunchableFrameLayout` 白底/`detailSnapshotFallback()` 平涂紫粉会透白或染粉；12:59 诊断 `滑诊` 4 条滑块中 2 条恢复为 `GradientDrawable*`，紧凑可见滑块上半段发白。
- `hookDetailWindowAdd`：删除 `ty>0 && ty!=2040` 的通用 `decorWhiteProbeAndSwap` 染粉兜底；ty2017 详情窗改为 `decorWhiteProbeAndSwap(..., false)` + `whiteTreeProbe(..., false)`，不再把白底换成 `#AAD9A9E3`；ty2020 改走 `glassifySystemDialogWindow`，用 `MediaGlassDrawable`（`GlassStyle` 共用玻璃折射设置，`underlayTint=0`）替换大面积浅白底，addView 0x0 时挂 preDraw 等布局到 ≥500x350 后再套，支持后续重设重包与 `restoreTransitGlass` 回收。
- `clearDetailAncBg`：详情外层白底祖先直接清成透明（保存原底，`clearAncBackingAfterGlass` 后立即透出详情层玻璃），不再平涂 `detailSnapshotFallback()` 的 `#4F1B5E93` 紫粉；`ensureDetailLayer` 同步清理宿主自身白底并记账恢复。
- `MediaGlassLayerView.onDraw`：详情玻璃成功画出后调用 `clearAncBackingAfterGlass`，避免祖先平涂底垫在下方影响透明折射。
- `restoreAllSliderLayers`：主 QS 收起时跳过 `isAttachedToWindow && isShown` 的紧凑可见滑块，避免把通知中心顶部滑块的 `NoDrawTrackDrawable` 恢复成系统白轨；隐藏滑块仍按原逻辑恢复。
- 未改通知卡、QS 配置与隐藏不重包/态保/收保策略；旧 dev-1256 APK/回溯点交付后清理。

## §19.415 dev-1258（2026-12-29）：耳机音量提示窗重复弹出白卡修复
- 现象：dev-1257 中「继续增大耳机音量？」首次弹出为蓝色玻璃，取消后再次弹出变白卡。
- 根因：`ty2020` 玻璃化被包在 `isTraceInteractionWindow()` 交互追踪期内，首次弹窗在追踪期内可挂载；取消后再次/后续弹窗超出追踪期，`addw` 分支直接跳过，未挂 `MediaGlassDrawable`，显示系统白底。
- 修改：`hookDetailWindowAdd` 中 `ty2020` 改为无条件调用 `glassifySystemDialogWindow(v, "addw2020")`，不再依赖 `isTraceInteractionWindow()`；仍由 `glassifyDialogNow`/preDraw 的尺寸门槛（宽度≥500、高度≥350）排除 275x677 音量面板等小窗。
- 约束保持：提示窗白底替换为 `MediaGlassDrawable`（`underlayTint=0`）并读取 GlassStyle 共用折射/圆角/着色设置，不染粉、不改宿主原逻辑。

## §19.416 dev-1259（2026-12-29）：通知卡上下滑动后顶部 QS/滑块白卡还原拦截
- 现象：dev-1258 中通知中心滚动通知卡后，顶部紧凑连接卡变回系统白底/Ripple，滑块上半段重新露出系统白轨。
- 根因：① 可见已包玻璃的 QS 磁贴在 `setBackground` 钩子只拦截 `CustomSmoothCorner`，未拦截系统按压态写入的 `RippleDrawable#FFFFFFFF`，旧玻璃被覆盖；② 滑块在 `sliderDrawBefore` 的 `sClip==null`、模糊失败、AGSL 失败分支立即 `restoreSliderLayersFor` 还原白轨，滚动/过渡瞬间会重新变成系统白轨道。
- 修改：① `setBackgroundDrawable` before 钩子的“态保”扩展为同时拦截 `RippleDrawable` 与 `SmoothCorner`，覆盖 `ConnectivityQSTile`、`QSTileViewImpl` 与已跟踪滑块，直接取消系统换底写入，保留现有 `MediaGlassDrawable`；② 滑块失败分支改为 `restoreSliderLayersIfHidden`，仅在滑块真正隐藏/编辑态时还原白轨，可见期间保持 `NoDrawTrackDrawable` 压制，下一帧继续画玻璃；③ `restoreAllSliderLayers` 以 `isAttachedToWindow && isShown && visibility==VISIBLE && visibleFraction>0.02` 判定仍可见，可见滑块不还原。
- 约束保持：白卡统一 `MediaGlassDrawable` + GlassStyle 共用折射设置；不恢复全树扫描，不改通知卡实现。

## §19.417 dev-1260（2026-12-29）：QS 白卡直接去白化 + 退场系数污染修复 + ty2006 弹窗
- QS 白卡来源确认：Flyme `QSTileViewImpl.handleStateChanged → setClickable → View.setBackground` 重写 `CustomSmoothCornerDrawable`（颜色状态 `#ff000000/#ffffffff/#80ffffff`）与 `RippleDrawable#FFFFFFFF`；`MediaGlassDrawable` 失败回退 `orig` 会重新画回系统白底。
- 直接替换：`wrapQsTile` 包裹前调用 `sanitizeQsWhiteDrawable`，反射遍历 `CustomSmoothCornerDrawable`/`RippleDrawable`/StateList/Gradient 实例字段，将 `ColorStateList` 白色状态改透明、`Paint.color`/颜色整数字段清零，保留圆角/Outline/按压结构；重复包裹时重复执行。诊断新增 `白替N` 与 `白替末[...]`。
- 退场系数修复：`onQsCollapseWatch` 在整窗根 alpha>0.985 时不再让隐藏的主 QS 容器 alpha=0 把 `qsExitFadeAlpha` 拉到 0；`drawMedia` 改用 `glassEffectiveFade(host)`，自身在屏且整窗未收起时忽略污染的退场值，避免 QS 磁贴/紧凑连接卡整块画空变白/透明。
- 蓝牙弹窗：`hookDetailWindowAdd` 将 `ty==2006` 与 `ty==2020` 一并交给 `glassifySystemDialogWindow`，并新增只读 `probeDialogWhiteSource` 冻结 `DecorView/PhoneWindow` 背景与首个大面积白底 View，快照输出 `白卡源=...`。

## §19.418 dev-1261（2026-12-29）：QS 首展态保放宽 + 锁屏下拉补包 + 白底去白化增强
- 时间链定位：锁屏通知区下拉触发 `QuickSettingsControllerImpl.flingQs` 前（14:26:44.741），系统 `handleStateChanged → setClickable` 将 `CustomSmoothCornerDrawable` 写回磁贴；`态保` 因 `qsVisibleCached` 未翻转放行，连接卡/滑块在首展动画期露白，待补包探针跑完才变玻璃。
- 态保放宽：已包 `MediaGlassDrawable` 的 QS 磁贴/连接卡/滑块，只要 attached 且非编辑/详情/过渡宿主，系统写回 `CustomSmoothCornerDrawable`/`RippleDrawable` 即截住，不再依赖 `qsVisibleCached`/`isShown`/`VISIBLE`。
- 锁屏下拉补包：`onViewDrawCheck` 的滑块压制改按自身 attached/isShown/可见比例判断，不再依赖 `qsVisibleCached`；`compactOnScreen` 去掉 `!isKeyguardLocked()`，锁屏下拉展开 QS 也允许首帧包玻璃。
- 去白化增强：`sanitizeQsWhiteDrawable` 递归深度提升到 3/父类 6 层，支持嵌套状态对象、IntArray、更多颜色字段名，并放宽白色/黑色/半透明白判定；新增 `白探[...]` 只读冻结首个 `CustomSmoothCornerDrawable` 字段名/类型/值供诊断。

## §19.419 dev-1262（2026-12-29）：连接卡内层 White 子 View 补包 + 半透明白轨压制
- 14:55 截图白卡定位：`ConnectivityQSTileViewImpl` 外层已是 `MediaGlassDrawable`，但内部 `LinearLayout:connectivity_tile 430x429 bg=ColorDrawable` 白底仍盖在上层；`onViewDrawCheck` 见外层已包就直接 return，没扫内层覆盖白底。
- 修复：外层已是 `MediaGlassDrawable` 且为 ViewGroup、在屏非编辑态时，按 250ms 节流调用 `wrapCoveringLightDescendants(v)`，把 `connectivity_tile` 等覆盖型白底子 View 补包为玻璃。
- 滑块白轨：`isWhiteTrackLayer` 亮度/alpha 门槛从 80 降到 24，覆盖 Flyme 锁屏下拉控制中心低 alpha 半透明白轨（如 #33FFFFFF），仍用饱和度检查排除蓝色进度条。
- 冻结数据确认：dev-1261 `态保2718 / 玻画成759 / 退9 / 拒358 / 滑604成0失0败`，首展保护与滑块磨砂有效，残留白卡来自内层白底与低 alpha 白轨。

## §19.420 dev-1263 连接卡白底定位到祖先 connectivity_tile（2026-12-29）
- 证据：dev-1262 诊断 15:04:30 中 `连接探` 显示 `LinearLayout:connectivity_tile 430x429@88,329 bg=ColorDrawable`、`ConnectivityQSTileViewImpl 430x429 bg=MediaGlassDrawable`，两者同尺寸同位置；`connectivity_tile` 是包住磁贴的祖先容器而非子 View，故 dev-1262 向下扫 `wrapCoveringLightDescendants` 无法命中。
- 修改：
  1. 新增 `ensureQsCoveringAncestorGlass(v)`：QS 磁贴在屏时向上最多 3 层查找同尺寸（宽高为磁贴 0.8~1.25 倍）的浅色卡片底祖先，排除 Ripple/详情/过渡宿主/类名含 QSTileView 的节点，调用 `wrapQsTile(祖先, 原底)` 包成 MediaGlassDrawable，并计数 `qsAncestorWrapCnt`，前 12 次输出 `祖包 ...` 日志。
  2. `onViewDrawCheck` 在外层已是 MediaGlassDrawable 的分支中也每 200ms 调该祖先补包；非 MediaGlass 节点也先尝试处理覆盖祖先。
  3. `MediaGlassDrawable.draw`：若父链 3 层内存在同尺寸（0.8~1.25 倍）且背景为 MediaGlassDrawable 的祖先，则子磁贴跳过本次绘制，避免与祖先玻璃叠画两层。
- 未改玻璃/模糊/通知卡/滑块压制口径。

## §19.421 dev-1264 连接卡祖先白底改为清透明（2026-12-29）
- 证据：dev-1263 诊断 15:15:30 仍见 `connectivity_tile bg=ColorDrawable`，且截图连接卡纯白、两根滑块浅白轨；dev-1263 的“祖先补包成玻璃”方案未在诊断中留下 `祖包` 记录（祖包路径未生效或随后被系统还原）。
- 修改：
  1. `ensureQsCoveringAncestorGlass` 改为不包祖先，而是把同尺寸（0.8~1.25 倍）覆盖型浅底祖先背景直接置为透明 `ColorDrawable(0)` 并记入 `qsAncestorSavedBg`，让已是 MediaGlassDrawable 的子磁贴玻璃透出真实壁纸；输出 `祖清` 日志与计数。
  2. `wrapQsTile` 成功换玻璃后立即调用一次祖先清理；`onViewDrawCheck` 命中已包 MediaGlass 磁贴时也调用。
  3. `onTileBackgroundChanged` 增加祖先回写拦截：若系统把包住玻璃子磁贴的祖先重新设为浅底，则再次清透明并计数；非 QS 磁贴类才走此分支。
  4. 移除 dev-1263 在 `MediaGlassDrawable.draw` 中的祖先跳过绘制逻辑；QS耗 增加 `祖清N(最近)` 诊断字段。
- 未改玻璃/模糊/通知卡/滑块压制口径。

## §19.422 dev-1265 连接卡祖先与滑块轨道直接换成设定色（2026-12-29）
- 用户口径：直接把顶部连接卡/滑块换成模块当前设定的颜色看效果（不等浅色壁纸调白 tint）。
- 修改：
  1. `clearAncestorCardBg` 不再置透明，而是把同尺寸覆盖型祖先（connectivity_tile 等 ColorDrawable 底）直接设为 `GlassStyle.liveTint(ctx)` 的 ColorDrawable，并输出 `祖色 ... 色=#AARRGGBB` 日志；透明 ColorDrawable 也纳入替换。
  2. 新增 `ConfiguredTrackDrawable(src, tint)`：滑块白轨图层不再用 NoDraw，而是保留原轨道形状并用 `GlassStyle.liveTint(ctx)` SRC_IN 着色；`ensureSliderLayers` 改挂该 Drawable；`isReplacedTrack` 统一识别 NoDraw/Configured 两类，还原逻辑同步兼容。
  3. 祖先清理的触发口径沿用 dev-1264（wrapQsTile 成功后立即调用 + onViewDrawCheck + 系统回写重设）。
- 未改通知卡与玻璃/模糊主体实现。

## §19.423 dev-1266 紧急回退 dev-1265 崩溃改动（2026-12-29）
- 现象：用户反馈安装 dev-1265 后 SystemUI 崩溃；15:31:34 诊断导出为等待 PONG 超时缓存，QS 统计归零（探1/态保0/玻画成0），确认模块进程未正常存活。
- 处理：dev-1265 的两项实验改动全部撤回：
  1. 删除 `ConfiguredTrackDrawable`（saveLayer+SRC_IN 着色滑块轨）并恢复 `NoDrawTrackDrawable` 压制口径；
  2. `clearAncestorCardBg` 恢复为清透明 `ColorDrawable(0)`，不再把祖先改成 `GlassStyle.liveTint` 彩色底；
  3. 其余逻辑回到 dev-1264 稳定版本。
- dev-1266 = dev-1264 逻辑 + BuildTag；先恢复稳定，再另评估不涉及自绘 saveLayer 的设色方案。

## §19.424 dev-1267 连接卡/滑块父链只读探针（2026-12-29）
- 用户要求：先做探针，刚找到父链。
- 修改（只读，不改任何背景/绘制行为）：
  1. 新增 `qsParentChainTxt(start, maxUp)`：从起点向上最多 9 层，输出每层 `类名:resName 宽x高@x,y sh v f bg=类型#颜色`，MediaGlassDrawable 标 `MG`，ColorDrawable 打 `Color#AARRGGBB`，GradientDrawable 尝试打颜色。
  2. `connectivityDiagProbe` 在原有 `连接探` 基础上追加 `父链探=`：打印第一条连接卡 QS 磁贴的完整父链，以及第一条 ToggleSeekBar 滑块的 7 层父链；`连接探` 截断从 420 放宽到 620，`父链探` 单独 900。
- dev-1266 稳定逻辑未动。

## §19.425 dev-1268 父链探针改抓在屏节点（2026-12-29）
- 证据：dev-1267 诊断 17:47:27 的 `父链探` 抓到的是 `ConnectivityQSTile 430x430 sh=0 bg=RippleDrawable#FFFFFFFF`（回收态旧磁贴，父链是 UnifiedTileLayout/ViewPager2），不是截图里在屏的 `ConnectivityQSTileViewImpl 430x429@88,329 sh=1 bg=MediaGlassDrawable`，所以父链没拍到 connectivity_tile。
- 修改（只读）：`connectivityDiagProbe` 遍历时记录首个 `isShown` 且类名含 ConnectivityQSTile 的节点（`visConnTile`）和首个在屏且 resName 含 connectivity_tile 的节点（`visConnWrap`），父链探改为打印这两者的父链（在屏连磁 6 层 + 卡片容器 4 层）。
- 未改任何背景/绘制逻辑。

## §19.426 dev-1269 父链探针不要求 isShown（2026-12-29）
- 证据：dev-1268 诊断 18:01:32 的 `父链探` 仍只抓到回收态 `ConnectivityQSTile sh=0 bg=RippleDrawable`；连接探里在屏连接卡在 +1200 时已是 `ConnectivityQSTileVi 430x429@120,361 sh=0 f=72`，探针时刻 QS 正在/已收起，isShown=false 导致 visConnTile 未记录。
- 修改（只读）：父链探针捕获条件去掉 isShown，改为遍历中选 `visibleFraction` 最大的 `connectivityqstileview*` 节点与 `connectivity_tile` 容器；其余不变。

## §19.427 dev-1270 主 QS 磁贴/滑块设定色 alpha 提高（2026-12-29）
- 依据：dev-1269 父链探确认 connectivity_tile 为透明 #00000000、ConnectivityQSTile bg=MG，无系统白底；浅色壁纸下观感发白是玻璃自身设定色 alpha 偏淡。
- 修改（纯颜色数值，不新增 Drawable/不自绘）：
  1. `drawMediaInner` 主 QS 磁贴（bZone=磁）的 `GlassStyle.liveTint` alpha 乘 1.35 并封顶 210，RGB 保持模块设定色；
  2. 滑块目标 B 中心模糊的同口径 liveTint alpha 也乘 1.35 封顶 210；
  3. 通知卡/媒体卡/详情/AGSL 边缘带不动。

## §19.428 dev-1271 系统白底 Drawable 所有白色状态替换为设定色（2026-12-29）
- 用户口径：找到所有白色状态全部替换成我们的颜色，避免回退系统白卡与玻璃颜色割裂。
- 修改：`sanitizeQsWhiteDrawable(d, tag, replColor)` 新增替换色参数，将命中的白色/近黑状态（ColorStateList 各状态、Paint.color、IntArray 颜色、int 颜色字段）从原先置 0 改为写入 `GlassStyle.liveTint(v.context)`（模块当前设定色，含 alpha）；保留圆角/Outline/按压结构。`wrapQsTile` 调 `sanitizeQsWhiteDrawable(orig, "orig", ourTint)`。
- `白替` 日志改为 `原色>#AARRGGBB`，便于核对替换值。

## §19.429 dev-1272 根治拒画回退：B 中心成功不再因 AGSL 边缘失败整套撤画（2026-12-29）
- 根因链路：主 QS 目标 B 中 `drawBNativeBlurCenter`（系统实时模糊+设定色）已画成后，`lensOn` 走 `buildPlan + draw(edgeOnly=true)` 画 AGSL 边缘带；壁纸帧缺失/GPU 不可用时 `plan==null` 或绘制失败，旧逻辑 `parkBBlur → return false`，导致 `MediaGlassDrawable.draw` 回退 `drawOrigOnly`，露系统原底；dev-1271 已把原底白状态换成设定色 #4F1B5E93，但回退本身仍存在（18:30:45 诊断 `玻画成180/退24/拒101`）。
- 修复：AGSL 边缘带失败时不再撤掉 B 中心、不再 `return false`；保留系统模糊中心+设定色，仅放弃边缘带，计 `qsRimDegradedCnt`，QS耗增加 `缘退N` 诊断字段。`drawOrigOnly` 白状态替换沿用 dev-1271。
- 与既有“系统模糊与 AGSL 同进同退”口径的差异：不再整套撤回到原底（会露白卡），失败时降级为仅中心保留，确保永不回退系统白卡。

### §19.430 dev-1273：Flyme 同源模糊中心未成功设色时补叠模块设定色
- dev-1272 诊断确认 B 中心成功、退0/缘退0，但顶部连接卡/滑块仍呈系统浅灰白，与下方蓝色通知卡（c#6a1b5e93）割裂：`styleFlymeBlur` 对 Flyme 同源 Drawable 反射调用 `setColor` 返回缺/败时静默忽略，模糊中心沿用系统默认白色调，我们只画了蓝色 AGSL 边带。
- dev-1273 在 `styleFlymeBlur` 记录 `bBlurColorApplied[host]`（`setColor` 缺/败为 false）；`drawBNativeBlurCenter` 中 Flyme 同源模糊若未成功设色，`b.draw(canvas)` 后在相同圆角裁剪内叠一层 `GlassStyle.liveTint` 设定色（Paint overlay，不新增自绘 Drawable），并计 `bTintOverlayCnt`，`QS耗` 增 `色补N`。
- 通知卡、AGSL 边带、B 中心主逻辑不动；仅补齐 Flyme 模糊中心颜色。

### §19.431 dev-1274：AOSP 模糊中心颜色改由模块手动画设定色
- dev-1273 诊断：`色补0`，`同源糊[失败 参=10 NullPointerException:null receiver]`，主 QS/滑块实际走 VRI `BackgroundBlurDrawable`（isFlymeBlur=false），dev-1273 的补色分支从未命中；其 setColor 虽返回成功，中心仍呈系统浅灰白，与主 QS 顶部灰米色一致。
- dev-1274：非 Flyme 同源模糊不再依赖 AOSP `setColor`，`NativePanelBlur.apply(..., color=0, ...)`，并置 `bBlurColorApplied[host]=false`，在 `b.draw(canvas)` 后同一圆角裁剪内由模块 Paint 叠 `GlassStyle.liveTint`（主 QS/滑块为 alpha×1.35 后的 #6A1B5E93 级别），`色补N` 命中计数。通知卡不动。

### §19.432 dev-1275：递归替换 Ripple/LayerDrawable 内容层白色，堵住下划再现白卡
- 现象：通知卡上划遮蔽顶部连接卡后再下划露出时，连接卡从蓝色玻璃变回系统白卡（下划过程中 QS 磁贴被裁剪/遮挡触发 MediaGlassDrawable 拒画回退 drawOrigOnly）。
- 根因：连接卡 orig 是 RippleDrawable，其真实内容层在 LayerState 中；dev-1271 的 sanitize 因排除 android.* 类型且未走 LayerDrawable 层接口，只改到 mMask.mFillPaint，内容层 CustomSmoothCornerDrawable 白色状态仍在，drawOrigOnly 一画就白。
- dev-1275：`sanitizeQsWhiteDrawable` 对 LayerDrawable/RippleDrawable 用 `getNumberOfLayers()/getDrawable(i)` 递归访问每层（上限 8 层、深度 4），把内容层白色状态同样替换为 liveTint；白替日志会显示 L0/L1 子树路径。

### §19.433 dev-1276：主 QS 被通知卡遮挡时不再拒画交原底
- 现象：上划通知卡遮住顶部连接卡/滑块后再下划，露出的卡片变回非玻璃原底（dev-1275 后变为半透明棕灰 tint，滑块出现原底与玻璃叠影）。
- 根因：遮挡期 `moduleVisibleLocalRect`/`getGlobalVisibleRect` 变空 → `drawMedia` 地界拒画 + `parkBBlur` + 返回 false → `drawOrigOnly`，结果被 RenderNode 缓存；露出时没有重新触发完整玻璃绘制，看到的是原底/残影。
- dev-1276：主 QS 磁贴/滑块（磁/滑）`moduleVisibleLocalRect` 为空时改画整块本地矩形（不 parkBBlur、不返回 false），真实可见裁剪交给上游 Canvas；`drawBNativeBlurCenter` 同口径，新增 `满画N`（`qsClipFullCnt`）诊断。非主 QS 详情/媒体保持原门槛。

### §19.434 dev-1277：亮度/音量滑块按系统圆角包裹，不再强制胶囊形
- dev-1276 诊断确认顶部 QS 修复：`玻画成2108/退0/拒0/缘退0/色补2595/满画1772`，WLAN/蓝牙连接卡不再白卡。
- 用户要求：亮度条、音量条按系统自身形状包玻璃，不要改成我们的胶囊状（原实现 `pillR=min(w,h)*0.5` 与滑轨裁切 `r=min(w,h)*0.5` 把滑块强做成胶囊）。
- dev-1277：新增 `sliderCornerRadius(v)`：优先 View Outline 圆角，其次原生背景 Drawable 圆角，其次 systemui dimen 资源（`qs_slider_corner_radius` 等），最后 24dp×density 兜底（上限半宽）；`sliderDrawBefore` 的 B 中心/边缘 plan/裁切路径及 `drawSliderGlass` 全部改用该圆角。蓝条/进度层与白轨压制逻辑不动。

### §19.435 dev-1278：滑块外层容器的整块玻璃底剔除
- 现象：dev-1277 后亮度/音量滑块变圆角矩形，但两条滑块背后出现一块横跨两者的深色大圆角玻璃底（用户问“背后个圆形是什么”）。
- 成因：包住两条滑块的外层容器被 `wrapQsTile` 当作 QS 卡片包裹，整块画了 MediaGlassDrawable 玻璃/模糊底；它不是磁贴，尺寸为整个滑块组。
- dev-1278：`wrapQsTile` 增加 `hasSliderBarDescendant(v)` 检查；含亮度/音量滑块的外层 ViewGroup 不再包玻璃，若其已有可见底色则清成透明，玻璃只由各滑块自身 onDraw 绘制。

### §19.436 dev-1279：剔除滑块容器误画整块玻璃底 + 停稳后整块刷新
- 背后大圆角块根因：滑块扫描把 `connectivity_slider` 等外层容器（ViewGroup，resName 含 slider）误收入 `qsSliderTargets`，`isSliderBarView` 放行后 `sliderDrawBefore` 对整个容器按滑块半径画整块玻璃底，横跨两条滑块。
- 修复：`isSliderBarView` 拒绝非 SeekBar 的 ViewGroup；`sweepQsVisibleTiles` 的 sliderLike 仅收叶子/SeekBar；`sliderDrawBefore` 拒绝非 SeekBar ViewGroup；`wrapQsTile` 增加 `isSliderBackdrop` 拒绝滑块自身/同层背景块包裹并清底。
- 半截显示：上划完全遮蔽时只画可见交集半块并被 RenderNode 缓存；按用户口径“完全到位后才刷新完整的”，在 `qsScrollBusy` true→false 后 140ms 统一 invalidate 主 QS 磁贴/滑块重绘整块，新增 `停整N`（`qsSettleRefreshCnt`）。

### §19.437 dev-1281：随拉随显示整块绘制 + 横屏边界不过界
- 用户口径：顶部 QS 要随下划实时完整显示，不等停稳补刷新。
- dev-1280/1281：竖屏主 QS 磁贴与滑块在 `drawMedia`、`drawBNativeBlurCenter`、`sliderDrawBefore` 一律按整块本地矩形绘制（`满画` 计数），不按遮挡交集裁半块缓存，滚动中随时完整。
- 修复横屏穿界：整块快路径仅限非横屏（`!isLandscapeGeometry(host)`）；横屏下主 QS 与滑块仍走 `moduleVisibleLocalRect(enforceLandBoundary=true)` 按左界 B（x=1200）裁切，不绕过横屏分栏界线。

### §19.438 dev-1282：QS 淡入淡出曲线与通知卡统一、模糊与折射恢复同进同退
- 淡入淡出：主 QS 磁贴/滑块不再叠乘自定义 `glassEffectiveFade`/`sliderEffectiveFade`（qsExitFadeAlpha），与通知卡一样只由系统 View/RenderNode alpha 统一淡入淡出，避免 QS 自己提前衰减导致曲线与通知卡不同。
- 模糊与折射：恢复主 QS/滑块「同进同退」——B 中心成功后若 AGSL 边缘带失败，整套 `parkBBlur + bSyncPark + return false`，不再保留仅有模糊没有折射的半套（撤销 dev-1272 留中例外；媒/详保持原样），并保留 dev-1276 遮挡期整块不拒画、dev-1281 随拉随显示与横屏界线。

### §19.439 dev-1283：详情卡展开时主 QS 整体让位并注销跨窗模糊
- 现象：展开 WLAN 详情卡后顶部胶囊没隐去，折射消失但系统模糊块还在。
- 原因：详情展开后 QS 视图被系统隐藏/压暗（AGSL 边缘随 RenderNode 消失），但独立跨窗的 BackgroundBlurDrawable 区域不随视图隐藏，主 QS 仍在继续画，留下没有折射的模糊底块。
- dev-1283：`detailCoveringMainQs()`（有活动详情目标或可见详情窗）时，主 QS 磁贴/滑块在 `drawMedia`/`sliderDrawBefore` 不画玻璃也不回退原底（画空让位），并 `parkMainQsForDetail` 节流 120ms 执行 `parkBBlur + parkAllQsBBlur("详开")` 注销系统模糊区；新增 `详停N` 诊断。

### 19.440 dev-1284：QS 模糊半径改为与通知卡补丁同源（修“模糊值完全不一样”）
- 现象：dev-1282 诊断 `B末[r10px(通知)]`、`通糊[BackgroundBlurDrawable r=10 c=#0]`；截图顶部 QS 磁贴只有极弱模糊块，通知卡/媒体卡模糊明显更强。
- 根因：`drawBNativeBlurCenter` 优先采用 `probeNativeNotifBlurRadius()` 探到的 10 直接当 AOSP `BackgroundBlurDrawable.setBlurRadius(10)` 的 px 值；该 10 不是通知卡实际渲染半径（通知补丁下发的是 `radiusDp * MZ_BLUR_UNIT_PER_DP`），Flyme 单位与 AOSP px 不同。
- 修改：主 QS/滑块/媒体/详情统一 B 模糊半径 `rPx = (cfgDp * MZ_BLUR_UNIT_PER_DP).coerceIn(1,400)`，与 `patchNativeBlurCall` 给通知卡下发的半径同一口径；诊断改 `r{值}px(配置{cfgDp}dp·同通知)`。不改颜色、形状、AGSL 与淡入淡出。

### 19.441 dev-1285：跨窗系统模糊区随宿主/祖先 alpha 同步淡入淡出
- 现象：用户反馈“系统模糊没有跟着 AGSL 走，AGSL 消失曲线正常，系统模糊不正常”；dev-1284 诊断 `B末[r10px(配置1dp·同通知)]`（半径 1dp=10 与旧探测值 10 实际相同）。
- 根因：`BackgroundBlurDrawable` 模糊区在 SurfaceFlinger 合成，不受 View RenderNode alpha 影响；dev-1282 后主 QS/滑块 `ancForAlpha=1` 且上层 alpha 恒为 1，AGSL 随 RenderNode alpha 淡出而模糊块仍以全强度残留。
- 修改：`drawBNativeBlurCenter` 的 `ancForAlpha` 统一取 `editAncestorAlpha(host)`（宿主+祖先 alpha），只作用于系统模糊区 alpha，不改 AGSL 自身 alpha；主 QS/滑块 `aInt<1` 时不拒画（不触发回退/白底），仅将模糊区 alpha 置 0~255 跟随淡出。

### 19.442 dev-1286：锁屏首次媒体卡忽略隐藏 QS 根容器 alpha
- 现象与诊断：首次进锁屏时 QQ 音乐媒体卡未玻璃化（系统白/灰卡），再次进出后正常；dev-1285 诊断 `B分 媒1534/失1604`，`B因[媒:anc MediaCarouseTransitionLayout 904x517 龄9503ms 祖[FrameLayout:mz_qs_root a=0.00 lv7]]`。
- 根因：锁屏媒体卡复用 QS 媒体轮播容器，祖先链上隐藏的 `mz_qs_root` alpha=0 被 `editAncestorAlpha` 乘入，B 模糊判 `anc` 拒画。
- 修改：`drawBNativeBlurCenter` 对 `媒` 改用 `mediaAncestorAlpha(host)`：媒体卡自身 attached/isShown/visible/有尺寸时跳过祖先链中的 `mz_qs_root`/`mz_quick_settings_container` 的 alpha 乘算；其余祖先与主 QS/滑块口径不变。

### 19.443 dev-1287：面板 Surface alpha 尾段模块缓动补帧（试验，可回退走系统曲线）
- 背景：dev-1286 诊断 `退探` 显示通知卡 nbvDA 平滑衰减（173→60→21→5→0），而 `scA`（SurfaceControl.Transaction.setAlpha(notification_panel_display)）为 `0.29→0.01→0.00` 断崖。
- 修改：hook `SurfaceControl.Transaction.setAlpha` 中仅对 `notification_panel` 下降尾段（alpha<=0.30、prev 0.08~0.60）接管：起始帧保持 prev，用独立 `SurfaceControl.Transaction` 通过 Choreographer 逐帧按 `start*(1-t)^2` 约 220ms 补尾到 0；期间屏蔽系统后续 0.01/0.00 快照；展开方向或异常立即取消补尾交还系统。不改通知卡/媒体卡/详情卡。

### 19.444 dev-1288：面板 Surface alpha 尾段接管改为按 Surface 记录前值
- 诊断：dev-1287 22:50:25 退探 `scA 0.40 → 0.03 → 0.01 → 0.00` 仍断崖，尾段缓动未命中。
- 原因：多个名称含 notification_panel 的 Surface 共用 lastPanelSurfAlpha，前值被其他 Surface 调用交叉覆盖，导致 `prev 0.08~0.60` 条件不成立。
- 修改：新增 WeakHashMap<Surface, Float> 按 Surface 对象分别记录前值；触发条件放宽为 a<=0.30、prev 0.05~0.75。其余缓动/回退逻辑不变。

### 19.445 dev-1289：修面板 Surface alpha 尾段补帧不生效（Proxy classloader）
- 诊断：dev-1288 03:55:47 `scA 0.42 → 0.33 → 0.05 → 0.02`，尾段分支已命中（0.33 重复一次）但补帧立即取消。
- 原因：Choreographer$FrameCallback 为 bootstrap 类，classLoader 为 null，`Proxy.newProxyInstance(null, ...)` 抛异常被 onFailure 捕获并取消尾段。
- 修改：Proxy 改用模块类加载器；stepPanelTail 每次记 `尾 a=xx t=xx` 到退探便于确认补帧是否执行。缓动与回退逻辑不变。

### 19.446 dev-1290：尾段补帧改用主线程 Handler
- 诊断：dev-1289 04:05:18 `退探` 无任何 `尾 a=` 记录，scA 仍系统断崖（0.34→0.17→0.13→0.08→0.03→0.01→0.00）。
- 原因：Choreographer/Proxy 补帧仍被隐藏 API 或代理加载拦住，stepPanelTail 从未执行。
- 修改：postPanelTailFrame 改为 `Handler(Looper.getMainLooper()).postDelayed(16ms)` 递归推帧；缓动/屏蔽快照/取消逻辑不变，诊断仍输出 `尾 a=xx t=xx`。

### 19.447 dev-1291：面板 Surface alpha 尾段按 Surface 分槽一起补帧
- 诊断：dev-1290 05:00:47 已有 `尾 a=0.23→0.09→0.00`，但仍有另一路 `scA 0.22→0.11→0.05→0.01→0.00` 未被接管，两路曲线打架。
- 修改：单槽 panelTailActive 改为 ConcurrentHashMap<Surface, PanelTail>，每个 notification_panel Surface 各自维护 start/alpha/gen 与 220ms 二次缓动补帧，Handler 16ms 推进；系统后续快照按各自槽位屏蔽，展开/归零自动移除；异常仍回退系统曲线。

### 19.448 dev-1292：详情卡收起后立即重绘主 QS 玻璃
- 现象与诊断：长按 WiFi/蓝牙打开详情卡再收起后，顶部连接卡透明、滑块露出系统蓝块；诊断 `收停末[详开 1块]`、`B末 ... 祖[MzQQSPanel:mz_quick_settings_panel_mini a=0.02]`。
- 根因：详情展开期间主 QS 磁贴/滑块走 dev-1283 让位路径直接不画玻璃并 park；详情收起后没有主动 invalidate 主 QS 目标，B 模糊与 AGSL 未重新绘制。
- 修改：`detailWasActive && !detailAttached` 时清 `detailQsParkAt`，立即 invalidate qsTileTargets/qsSliderTargets，并在 120ms 后补一次 invalidate，使详情收起后玻璃与 B 模糊恢复。

### 19.449 dev-1294：SurfaceControl 面板 alpha 尾段接管清洗版
- 背景：dev-1291 单槽/对象 key 版本在系统续发原始 scA 时因 raw > tail.alpha+0.05 被误判展开取消补尾；dev-1292 又误回退导致过渡白卡回归。
- 修改：按 Surface 名称字符串（substringBefore("/@")）分槽；槽内记录 start/alpha/at/gen/sc；单独保存系统原始 prevRaw；补尾期间系统后续下降/0 快照一律用模块当前 alpha 覆盖，只有 raw > start+0.05 才取消交还系统；16ms Handler 按 start*(1-t)^2 / 220ms 补帧，每帧新 Transaction setAlpha+apply，异常/归零移除槽；诊断 `尾[key] a= t=`。
- 保留 dev-1292 详情收起重绘主 QS 玻璃；不改通知卡/媒体卡/详情卡与主 QS B 模糊逻辑。

### 19.450 dev-1295：面板 Surface alpha 补尾改单驱动 + 源 Surface 诊断
- 诊断：dev-1294 06:10:33 只见 `尾[notification_panel_dim_layer] a=0.08 t=0.49`、`a=0.00 t=1.00` 两帧，同期仍有 `scA 0.08/0.01` 原始值，疑似只接管 dim 层且补尾帧不连续。
- 修改：补尾改单一 16ms Handler tick 统一遍历 panelTails 所有槽（避免递归多驱动/丢帧）；尾槽 key 改为短名 dim/display/scrim 输出便于分辨；每次通知面板 raw 变化>0.02 记 `sc源[短名] raw= prev=`；取消规则仍 raw>start+0.05，降序/0 快照覆盖为当前尾 alpha。

### 19.451 dev-1296：修 detailCoveringMainQs 被缓存详情 DecorView 永久误判
- 现象：详情卡收起后顶部 QS 透明、滑块露系统蓝块；再展开 QS 时卡片也是透明。
- 根因：`detailCoveringMainQs()` 调用 `hasVisibleDetailWindow()`；`findDetailDecor` 优先返回缓存 `lastDetailDecor`，详情关闭后对应 DecorView 仍 attached/isShown/宽高>0，导致一直判“详情覆盖主 QS”，主 QS 永远走让位不画玻璃。
- 修改：`detailCoveringMainQs` 只认 `hasLiveDetailTarget()` 或仍在屏可见（attached/isShown/visible/alpha>0.01 且宿主在屏）的 `qsDetailLayers`；不再用持久 DecorView 缓存判定。

## §19.452（dev-1297）横屏无实测分栏时不再按屏宽一半裁切主 QS 玻璃

- dev-1296 06:36:53 横屏诊断：`界=1200(半)` 表示未找到系统分栏线（div）或 QS 面板左沿（qs），`landscapeQsLeftBound()` 回退屏宽一半 1200；`B区[L/X/R 成0/25/0]`、`界B交[B1200 交[1200,126 440x110] 磁]` 表明左侧 QS 磁贴及跨中线磁贴被该猜测边界裁掉。
- Flyme 横屏通知中心为单列居中布局，无分栏时不存在 x=1200 左界。dev-1297 修改 `landscapeQsLeftBound()`：仅 `landBoundarySrc` 为实测 `div`/`qs` 且值在屏宽 30%~70% 时返回该边界；否则返回 0（不设左界），`moduleVisibleLocalRect(enforceLandBoundary=true)` 与 `mainQsWrapAllowedLand()` 随之不再误裁。
- 横屏竖向壁纸帧映射保持 dev-1201 口径：整屏宽度等比映射到竖帧、纵向居中取样；诊断 `横帧映参[s0.625 屏2400x1080 帧1499x3333 offY2128]` 为正常映射结果，不是失配。
- 构建 dev-1297，APK SHA-256 93be0d77bb387962df69094bef3c2fe2293c34489ddecca75470f954ef52c929。

## §19.453（dev-1298）横屏音乐胶囊恢复胶囊形状 + 大胶囊形状选项 + 来电按钮顺序对齐系统

- 横屏宿主行 `HostBigMusicRow 880x159` 被 ShadeGlassSkin 按 `radiusOf` 取到 22px 小圆角绘制，观感是方形而非胶囊。dev-1298：宿主注入的大胶囊行（HostBigMusicRow / HostBigMessageRow / CallCapsuleRow / DownloadCapsuleRow）默认按短边一半（高度/2）画胶囊圆角；B 模糊/AGSL 与 RowBlurRegions 同步使用该圆角。
- 新增设置项「胶囊形状：胶囊 / 方形」（`GlassStyle.KEY_CAPSULE_SQUARE`）：默认胶囊（短边一半），方形档使用 8dp 小圆角（旧观感）。宿主进程由 CONFIG 广播 `EXTRA_GLASS_CAPSULE_SQUARE` 同步 `applyHostConfig(capsuleSquare=...)`；App 自绘行窗、MediaIslandView/MediaWindowFactory 行背景、HostRowWindow/RowBlurRegions 全部按该选项取圆角。
- 来电横幅按钮左右顺序对齐系统：左挂断（红）/右接听（绿），改 `ExtraCapsuleRows.CallCapsuleRow.rebuildButtons()`；通话中扬声器钮仍在前。
- 构建 dev-1298。


## §19.454（dev-1299）面板下拉 / 实况展开时，所有展开的大小胶囊右出退场

- 触发：通知面板/控制中心开始下拉（`LiveReserve.onShadeExpandedChanged`，ty2040 面板窗在屏）；实况展开（`LiveReserve.onLiveExpandedChanged`，让位值 0→>0）。只认进入展开那一下，去重一次；面板收起/实况缩回解除保持。
- 范围：所有展开的大小胶囊——App 自绘大胶囊（音乐/消息/通话/下载/导航及拆窗行）、宿主注入大胶囊行、App 小胶囊面板/行面板、宿主小胶囊面板。不包含花/胶囊盒。
- 动画：统一走既有整组右出（230ms，自上而下 60ms 错峰）；App 大胶囊强制右出：`MediaIslandView.exitAllRightForInterrupt()` 绕开通话常驻拦收；宿主大胶囊/小面板由 `IslandBridge.hideCapsule/panelHide` 走既有右出收起；App 小面板由 `hide()` 逐行右出。
- 保持：`CapsuleInterruptHold` 在面板/实况展开期间拦住音乐/消息/附加行/大小面板重新建窗或弹回；面板与实况都收起后解除。花/胶囊盒仍按原规则常显，不隐藏、不撤窗。
- 不改：右出动画曲线与时长、横竖屏落位、实况让位、花窗与通知/QS 玻璃。
- 构建 dev-1299。


## §19.455（dev-1300）修收花后独立花窗残留旧花（角标仍为旧值）

- 现象：dev-1299 收花后 11:36:55 诊断队列 0、`花：宿主（窗=无）`、`注入花 badge=-1 独立窗=没建 图标=0个 角标=0`，但屏幕顶部仍显示 1 朵旧花（角标 16），位置与 11:24 的独立花窗一致。
- 根因：`StatusBarIsland.removeOverlayFlower()` 先置空 `outBox/outWm` 并只用 `runCatching` 吞掉 `removeViewImmediate` 的失败，一旦摘窗调用失败（非主线程/窗口状态异常）就变成“字段已清、窗外仍在”的孤儿窗，诊断也显示 `独立窗=没建`。此外 `showFlowerIfNeeded()` 在 `flowerHit==null` 时直接 return，`setBadge()` 在 `disabled` 时直接 return，都会跳过独立花窗清理。
- 修改：`removeOverlayFlower()` 摘字段后把真正摘窗投递到主线程执行，并先在主线程把花与 holder 置 GONE、alpha=0；`removeViewImmediate` 失败退 `removeView`，仍失败 120ms 后补一拍强制摘窗，并记录 `收窗失败=` 到 `diagText()`。`showFlowerIfNeeded()` 在 `flowerHit==null`、`setBadge()` 在 `disabled` 时也按原收花条件执行 overlay/touchPad/cutoutPad 清理。花/胶囊盒显示规则、避让逻辑与 dev-1299 右出规则不变。
- 构建 dev-1300。

## §19.456（dev-1301）修收花后仍残留旧花：岛窗/本地花窗摘窗失败被吞后变孤儿窗

- 现象：dev-1300 12:44:44 诊断队列 0、`注入花 badge=-1 独立窗=没建` 且无 `收窗失败=`，但截图顶部仍有 1 朵旧花（角标 2），说明不是状态栏注入花窗残留。
- 根因：`IslandView.cleanupView()` 与 `DockBus.removeOwnWindow()` 与 dev-1300 修过的注入花窗同样写法——`runCatching { wm.removeView(view) }` 失败被吞后仍把 `islandView/container` 等引用清空，形成“诊断无窗、屏上仍在”的孤儿窗；每次失败留一扇同位置旧窗，上层新花开/收后被下层旧窗顶出来，角标还是旧值。12:44:31 链路 `FLOWER 展开期间保留 承载=岛窗 badge=9` 证实当时花由岛窗承载。
- 修改：`IslandView.cleanupView()` 与 `DockBus.removeOwnWindow()` 摘窗改为主线程执行，先 stopSpin 并把花/根 View 置 GONE、alpha=0；`removeViewImmediate` 失败退 `removeView`，仍失败 120ms 后补摘一次，并把失败原因写入 `IslandView.lastWindowCleanupFail/DockBus.lastWindowCleanupFail`，诊断队列行下新增 `收窗失败：本地=… 岛窗=…`。状态栏注入花窗 dev-1300 清理逻辑保留。
- 不改：花/胶囊盒显示规则、避让逻辑、dev-1299 右出规则。
- 构建 dev-1301。
## §19.457（dev-1302）胶囊盒轻量防烧屏 + 胶囊盒不透明度 50%–100%

- 用户口径：防烧屏默认开、轻量幅度；锁屏与夜间（00:00–07:00）花内容层 alpha=0.9；「胶囊盒样式」新增 50%–100% 不透明度滑杆（默认 100%），与降亮系数相乘（如 50%×0.9=0.45）。
- 防烧屏只覆盖常驻花窗三处：状态栏注入花窗（StatusBarIsland outFlower/cutoutPad）、DockBus 本地花窗、IslandView 岛窗花（flowerView/flowerPlate）。不处理展开的音乐/消息胶囊，不改尺寸、圆角、玻璃、AGSL、模糊与颜色；只挪窗口 x/y 与花内容层 alpha。
- 统一调度器新增 `FlowerBurnIn`：每 60 秒在 8 个固定格点间轮换（横 ±8dp、纵 ±2dp，顺序 (-1,0)→(-1,-1)→(0,-1)→(1,-1)→(1,0)→(1,1)→(0,1)→(-1,1)），700ms AccelerateDecelerate 缓动；花本体/触摸板/挖孔触摸板同步位移。
- 暂停：手指按住、位置页调整、预览、面板/实况展开、游戏守护隐藏、转屏/重建窗口；结束后约 3 秒恢复；转屏/重建先回基准位（偏移归 0）并重新从 1/8 格开始。
- 锁屏/夜间降亮：锁屏读 HostLockWatcher.isLocked()（宿主进程）或 GlassSnapshot/KeyguardManager（App 进程），夜间 00:00–07:00；触摸、播放变化、新通知角标变化调用 notifyActivity() 3 秒内恢复到滑杆本身值；手指按住期间不降亮。
- 新增偏好键 `flower_alpha_pct`（默认 100，coerce 50..100）与 `flower_burn_in_enabled`（默认 true）；`IslandBridge.updateConfig` 新增 `EXTRA_FLOWER_ALPHA_PCT/EXTRA_FLOWER_BURN_IN/EXTRA_FLOWER_ADJUST`，`DynamicIslandHook.ACTION_CONFIG` 调 `FlowerBurnIn.applyHostConfig`；`DockBus.isAdjusting()` 随配置下发暂停宿主花位移。
- 位置页「胶囊盒」组新增「胶囊盒不透明度」滑杆（50%–100%，1% 一档，微调行单位 `%`）；`DockBus.beginAdjust/endAdjust` 下发配置同步预览与宿主 adjust 状态。
- 诊断：`StatusBarIsland.diagText` 与主 App 诊断追加 `FlowerBurnIn.diagText`：`防烧屏:开 dx=.. dy=.. 点=n/8 上次=..s 暂停=.. 底=..% 实α=.. [降亮=锁/夜]`；宿主注入花诊断另加 `方=`（当前宿主进程胶囊形状）。
- 构建 dev-1302。

## §19.458（dev-1302）修横屏音乐胶囊发暗、不能点击

- dev-1301 15:26 诊断：宿主 `HostBigMusicRow 880x159@760,126`，`主窗=(0,126) 880x0 a=0.50`、`大:sz=880x159 fb=1 r=22.3`、`cls=false`；截图黄圈音乐胶囊整行发暗且点不动。
- 根因：`HostBigCapsule.show()` 每行 `setDim(snapshot.dim)`，`MediaSceneAppearance.dim()` 横屏恒 true，`HostRowWindow.setDim(true)` 直接把窗口 `params.alpha=0.30`；Flyme 低 alpha overlay 窗不路由触摸（dev-1027 已验证），同时整窗发暗、点不动。`IslandLayout` 横屏分层透明（capsule 0.50 / background 0.30 / foreground 0.70）也叠加在 App 自绘窗上。
- 修改：`HostRowWindow.setDim` 改为压暗内层 `column.alpha`（0.30/1.0），窗口 `params.alpha` 恒 1，`attach()` 初值同步；`MediaSceneAppearance.dim()` 横屏返回 false（仅竖屏视频守护保留压暗），`restAlpha()` 横屏返回 1；`IslandLayout.LANDSCAPE_CAPSULE/BACKGROUND/FOREGROUND_ALPHA` 全部改为 1.0，横屏不再分层透明/降低亮度。
- 胶囊形状仍遵循「胶囊形状：胶囊/方形」设置；宿主诊断新增 `方=` 便于核对 r=22.3 是否因方形档开启。
- 构建 dev-1302。

## §19.459（dev-1303）亮屏时关闭胶囊盒防烧屏位移（功耗对比）

- 用户要求：亮屏时关闭胶囊盒移动，观察功耗。
- 修改：`FlowerBurnIn.pauseReason()` 新增亮屏判定（`PowerManager.isInteractive`），亮屏时返回 `亮屏` 暂停位移；`tick` 首次命中亮屏时调用 `resetPoint()` 回到基准位，之后每 60 秒才检查一次（不按 3 秒轮询，避免频繁唤醒影响功耗测试）。
- 不变：灭屏时仍按 dev-1302 的 60 秒/8 格点/±8dp/±2dp/700ms 轮换；锁屏与夜间 alpha 0.9、触摸/播放/新通知 3 秒恢复、胶囊盒不透明度滑杆、横屏音乐胶囊修复均保持不变。
- 诊断的 `暂停=` 在亮屏时显示 `亮屏`，`dx=0.0 dy=0.0`。
- 构建 dev-1303。

## §19.460（dev-1304）横屏音乐播放胶囊强制胶囊形（绕过方形档/宿主配置失步）

- 现象：dev-1303 16:49 横屏游戏场景截图，黄圈音乐胶囊仍是 8dp 小圆角方形观感（高 159px 行，诊断 15:26 `大:r=22.3`，而 App 窗参 `r=79.5`）；dev-1302 只修了发暗/不可点，形状未修。
- 根因排查：`HostRowWindow.applyBackdrop()` 用 `GlassStyle.capsulePlate()` 建背景，半径来自 `GlassStyle.capsuleSquare(ctx)`；宿主侧取到方形档（半径 = 8dp×density ≈ 22.3px）而 App 侧仍是胶囊（79.5px），两侧配置/缓存不一致；同时 `ShadeGlassSkin.radiusOf` 也按 `!capsuleSquare` 才给短边一半。
- 修改：`GlassStyle.capsulePlate` 新增 `forceCapsule` 参数；`HostRowWindow.applyBackdrop` 对 `HostBigMusicRow` 且横屏时传 `forceCapsule=true`；`ShadeGlassSkin.radiusOf` 对 `HostBigMusicRow` 横屏无条件返回短边一半。横屏音乐播放胶囊固定胶囊圆角，不再受「胶囊形状：方形」档或宿主/App 配置失步影响；竖屏与其他行仍按「胶囊形状」设置。
- 不改：横屏亮度/可点击修复（dev-1302）、胶囊盒防烧屏/不透明度、玻璃/AGSL/模糊逻辑。
- 构建 dev-1304。

## §19.461（dev-1305）横屏音乐播放胶囊半径条件反编译核对与显式分支修复

- 现象（dev-1304，17:25 截图 + 17:25:29 宿主自检）：同一局游戏内音乐胶囊在方形深色条带与正常胶囊玻璃之间切换；用户描述「上下滑动有一条分界线，过线就是方形和胶囊」。诊断 `方=false`，但 `大:sz=880x159 fb=1 r=22.3`、`横屏冻 末[HostBigMusicRow 880x159@808,148 r22 ...]`，`横屏冻` 记 `o2`（横屏）。
- 根因：反编译 dev-1304 APK 的 `ShadeGlassSkin.radiusOf` 字节码发现，dev-1304 的复合条件 `(cls == ...) && (landscapeMusic || !capsuleSquare(ctx))` 在打包产物里被编译成相反分支：`landscapeMusic=true && 方=false` 反而落到 `fClipRadius`（22.3），`方=true` 或竖屏才返回短边一半。故「方形档配置失步」并非真正成因，实际是半径判定结果被取反；滚动时一旦进入/离开 `ShadeGlassSkin` 覆画或 B 模糊区域，就出现方形/胶囊分界线。
- 修改：`ShadeGlassSkin.radiusOf` 拆为显式分支——`HostBigMusicRow` 横屏直接返回短边一半；竖屏音乐行及其余三种宿主行仅在 `!capsuleSquare` 时返回短边一半。`GlassStyle.capsulePlate` 增加 HostBigMusicRow 横屏兜底（显式嵌套判断，不依赖调用方参数）。`HostRowWindow.applyBackdrop` 的 `landscapeMusicCapsule` 保持横屏音乐行判定并拆开布尔表达式。
- 验证：构建后反编译 dev-1305 字节码确认 `HostBigMusicRow` 横屏分支返回 `0.5*min(w,h)`（79.5），不再落入 `fClipRadius`。
- 不改：竖屏与其他行「胶囊形状：方形」设置、防烧屏/不透明度、亮度/可点击、玻璃/AGSL/模糊逻辑。
- 构建 dev-1305。

## §19.462（dev-1306）系统音量保护弹窗玻璃有时透明有时磨砂（B 模糊区早帧未生效）

- 现象（dev-1305 18:32 截图 ×2 + 宿主自检 18:32:22）：系统 ty2020「继续增大耳机音量？」弹窗（982x868 DecorView）两次出现样式不一致：一次为磨砂玻璃，一次背景完全清晰可透（仅暗色 tint/边缘），用户描述「有时候是透明的有时候就是磨砂的，样式会变」。
- 诊断：`过渡玻璃=挂7/释0/败0/画14/未0`，7 次弹窗均 `tglass 挂 addw2020 dialog DecorView 982x868 原=GradientDrawable(#FFFFFFFF)`，`画14` 恰为 7×2（每个弹窗只画了最初两帧），`B分 详14/0/0/0/0` 显示每次走 `drawBNativeBlurCenter` 都返回成功，`B末[r110px c#670a0a0c 角44]`；说明绘制代码路径一致，差异发生在窗口入场极早期提交的 VRI `BackgroundBlurDrawable` 模糊区是否被 SF 实际采用，背景之后未再重绘。
- 修改：`attachDialogGlassBg` 挂上 `MediaGlassDrawable` 后，除立即 invalidate 外，补 48/120/240/420ms 四拍 `v.invalidate()`（仅 attached 且 background 仍为该玻璃 Drawable 时），让窗口真正上屏后再提交一次 B 模糊区；新增计数 `dialogGlassRedrawCnt`，诊断 `过渡玻璃` 增加 `/重绘N`；`probeDialogWhiteSource` 的 `wsrc` 增加窗口 `flags/BLUR/bbr` 只读字段便于核对窗口是否具备模糊资格。
- 不改：系统弹窗原白底接管方式（`MediaGlassDrawable` + GlassStyle 共用设置）、不新增 FLAG_BLUR_BEHIND（避免 Flyme 整屏糊）、其他弹窗/QS/通知逻辑不动。
- 构建 dev-1306。

## §19.463（dev-1307）性能优化：普通点击不再触发详情全树连拍，QS 探针减负

- 依据（dev-1306 19:04:26 自检）：`QS耗=探11次/203ms/最大26ms`（单次 26ms 超一帧预算），`滚帧212/均35ms/卡77`；而 `玻绘1325次/73ms` 很轻，主要开销来自 `detailBurst` 全树 `probeQsNow`。
- 根因：`onShadeTouch` 每次 `ACTION_DOWN` 无条件 `scheduleDetailBurst(false)`（120~1100ms 共 7 拍），`ACTION_UP` 无条件 `scheduleDetailBurst(true)`（70~720ms 共 5 拍）；普通点按通知/锁屏（无位移）即便没有任何详情目标，也会在短时间内触发大量 1300+ 节点全树 BFS。
- 修改：
  1. `detailBurst` 仅在 `hasLiveDetailTarget() || hasVisibleDetailWindow() || inDetailMorphPeriod()` 或按下持续 ≥320ms 的长按期间执行；普通点击（<320ms）直接 `qsBurstSkipCnt++` 跳过。
  2. DOWN 连拍起点改为 360ms（长按门槛之后），拍数 7→5：`[360,480,640,840,1060]`；UP 连拍保持 `[70,160,300,480,720]`，仅在详情目标/形变期存在时执行。
  3. 新增 `touchDownAt` 记录按下时刻，UP/CANCEL 清零。
  4. `probeQs` 每个节点只做一次 `cn.lowercase()/rn.lowercase()`（原先 5 次），复用给编辑磁贴/连接卡/滑块判断，减少全树遍历字符串分配。
- 不改：探针覆盖范围、玻璃/模糊口径、详情长按/回收逻辑。
- 预期：普通点按通知/锁屏 0 次全树探针（原先 12 次）；长按详情 5 次（原 7 次 DOWN + 5 次 UP），QS 展开保留原有 +520/+120 与缓存快路径。

## §19.464（dev-1308）性能优化续：probeQs 分段耗时探针 + 全树 lowercase 归零化

- 依据（dev-1307 19:52:02 自检）：`QS耗=探52次/906ms/最大32ms`，单次峰值仍超一帧；`拦398/停16` 证明普通点按跳过已生效，剩余峰值来自 QS 展开补探与长按详情连拍。
- 修改：
  1. `probeQs` 新增只读分段计时，写入 `QS耗` 后的 `探相[遍历Xms 详窗Yms 收Zms 执Wms 节N]`，分别对应主树 BFS、独立窗口详扫、候选收集/套前处理、`enforceQsState(forceRescan=true)` 执行，用于定位 32ms 峰值来源。
  2. 新增 `hasAddPanelTokenLower / isQsTileClassNameLower / isQsTileNodeLower`，全树循环复用每节点只算一次的 `lcn/lrn`，移除 `isQsTileNode(v)`、`isQsTileClassName(cn)`、`hasAddPanelToken(cn/rn)` 在循环内再次 `lowercase()` 的分配（原每节点约 5 次）。
- 暂不改：QS 展开 `+520/+120` 两次补探保留（涉及连接卡首帧白底修复，等 `探相` 数据确认后再评估降为 1 次）。
- 不改：玻璃/模糊口径、探针覆盖范围、触摸跳过规则。

## §19.465（dev-1309）性能优化续：探相细分 + selectQsCards 排序预计算

- 依据（dev-1308 20:04:54 自检，SystemUI 重启后基线）：`探相[遍历17ms 详窗0ms 收18ms 执0ms 节1354]`，峰值耗时一半在主树 BFS、一半在「收」后处理段。
- 修改：
  1. `探相` 将「收」拆成 `收前 / 选 / 尾`（`收前`=进入候选筛选到 freshAll，`选`=freshAll 到详情目标/详情探针完成，`尾`=滑块诊断/拼串/日志到 enforceQsState 前），下一轮可直接定位 18ms 的具体归属。
  2. `selectQsCards` 排序前预计算 `visibleFraction` 与 `isQsTileNode`（局部 `ScoredCard`），比较器不再每次排序比较都调用 `getGlobalVisibleRect`/`lowercase()`；排序顺序与原逻辑完全一致。
- 不改：玻璃/模糊口径、探针触发时机、QS 展开补探次数。

## §19.466（dev-1310）性能优化续：主树 BFS 去 Triple 分配 + resName 无锁缓存

- 依据（dev-1309 20:26:21 自检）：`探相[遍历14ms 详窗0ms 收前1ms 选0ms 尾1ms 执0ms 节1529]`，后处理已从 18ms 降到 2ms，剩余耗时集中在主树 BFS 遍历（14ms / 1529 节点）；`滚帧583/均21ms/卡96`（较 30ms 改善）。
- 修改：
  1. `probeQs` 主树 BFS 不再每节点创建 `Triple`/`ArrayDeque`，改用类内预分配的 9001 容量环形队列 `qsProbeQView/qsProbeQDep/qsProbeQInQs`，出队清引用防泄漏；遍历顺序与 9000 节点上限不变。
  2. `resNameCache` 由 `HashMap + synchronized` 改为 `ConcurrentHashMap + putIfAbsent`，去除全树每节点一次锁竞争（缓存上限仍 512）。
- 不改：玻璃/模糊口径、探针触发时机与覆盖范围、QS 展开补探次数。

## §19.467（dev-1311）性能优化续：类名/资源名小写串缓存

- 依据（dev-1310 20:44:36 自检）：`探相[遍历10ms 详窗0ms 收前0ms 选0ms 尾1ms 执0ms 节1614]`，最大 23ms（较 dev-1309 的 36ms 降），主树 BFS 仍占 10ms/1614 节点。
- 修改：新增 `clsLowerCache`（按 Class）与 `resLowerCache`（按 view id）缓存 `lowercase()` 结果，`probeQs` 全树循环改用 `classLowerName(v.javaClass)` / `resNameLower(v, rn)`，避免每探针约 2×1600 次字符串小写分配；缓存上限 2048/1024。
- 不改：玻璃/模糊口径、探针触发时机与覆盖范围。

## §19.468（dev-1312）性能优化续：窗口根列表快速化

- 依据（dev-1311 20:51:43 自检）：`探相[遍历6ms 详窗0ms 收前0ms 选0ms 尾1ms 执0ms 节1607]`，遍历由 10→6ms；但 `QS耗=探95次/1253ms/最大26ms`，均耗时 13.2ms，探针自身约 7ms，差额约 6ms/次在 `probeQsNowInner` 的 `systemUiWindowRoots()`。
- 修改：`systemUiWindowRoots()` 直接读取 WindowManagerGlobal.views 列表取 View 根，不再为每个窗口读取 `WindowManager.LayoutParams.type`（原逐窗 `runCatching` 取 params）；`探相` 前置 `根Xms` 便于确认。
- 不改：探针触发时机、全树 BFS 覆盖范围与玻璃/模糊口径。

## §19.469（dev-1313）性能优化续：节点类/资源元数据缓存 + 最慢探针定位

- 依据（dev-1312 20:56:28 自检）：`QS耗=探61次/900ms/最大86ms`，`探相[遍历11ms 详窗0ms 收前2ms 选0ms 尾2ms 执0ms 节1607]`，均 14.7ms；根列表快速化后根阶段已不计入，但遍历仍有波动且出现 86ms 异常峰值，当前日志未记录最慢一次探针的现场。
- 修改：新增 `ProbeClsInfo`（按 Class 缓存 simpleName/lower/编辑 token/QS 类/Shade 根）与 `ProbeIdInfo`（按 view id 缓存资源名/lower/编辑 token/QS 资源）缓存，`probeQs` 全树循环不再每节点重复 `simpleName`、多次 `contains` 扫描；新增 `最慢[探Xms 根/遍历/详窗/收前/选/尾/执/节...]` 记录历史最慢一次探针分段。
- 不改：探针覆盖、判定条件语义与玻璃/模糊口径。

## §19.470（dev-1314）性能优化续：节点资源缓存单次查询

- 依据（dev-1313 21:02:07 自检）：`QS耗=探78次/750ms/最大19ms`，平均 9.6ms；`探相[遍历6ms 详窗0ms 收前0ms 选0ms 尾1ms 执0ms 节1607]`；`最慢[探19ms 根0ms 遍历14ms ... 节886]`，峰值在遍历且节点更少，属异常波动；根阶段 0ms 确认上版优化生效。
- 修改：`probeIdInfo(v)` 直接按 view id 查 `probeIdCache`，未命中时才调 `resName(v)`，去掉循环内先 `resName` 再查 `probeIdCache` 的第二次 ConcurrentHashMap 查询；NO_ID 返回共享空对象。
- 不改：探针覆盖、判定条件语义与玻璃/模糊口径。

## §19.471（dev-1314）性能优化收尾

- 2026-12-30 用户确认先收尾，不再继续压缩探针次数或缩小扫描范围。
- 收尾基线：dev-1314，`QS耗=探75次/461ms/最大22ms`，平均 6.1ms/次；常规 `探相[遍历1ms 详窗0ms 收前0ms 选0ms 尾1ms 执0ms 节1524]`；22ms 峰值确认是 887 节点树上的主线程波动而非固定逻辑开销。
- 后续若真机再反馈卡顿，再按 §19.471 前记录的候选方案（减少 UP/展开补探次数、稳态仅扫 MzQSContainerImpl 子树）先列规格修改项并经用户确认后实施。

## §19.472（dev-1315）横屏所有大胶囊行强制胶囊形 + 横屏系统媒体卡同口径

- 现象：2026-12-30 21:21~21:22 横屏游戏两张截图，宿主大胶囊行（顶部音乐行、消息行等）均呈 8dp 小圆角方条，下方系统通知卡为正常胶囊；用户明确「所有大胶囊都是这样」。诊断可见宿主进程 `大:r` 仍可能落 22.3px（8dp），原 dev-1304/1305 仅对 `HostBigMusicRow` 强制胶囊，消息/通话/下载行仍受「胶囊形状：方形」档或宿主配置影响；另外横屏系统媒体卡 `mediaRadius()` 优先取系统 outline 22.3px，也会画成方条。
- 修改：
  1. `HostRowWindow.applyBackdrop()` 对横屏下所有宿主大胶囊行（音乐/消息/通话/下载）统一传 `forceCapsule=true`；
  2. `GlassStyle.capsulePlate()` 兜底判断扩展为 `HostBigMusicRow`/`HostBigMessageRow`/`HostBigCapsule`/`CallCapsuleRow`/`DownloadCapsuleRow`，横屏统一走胶囊半径；
  3. `ShadeGlassSkin.radiusOf()` 横屏下所有上述大胶囊行直接返回短边一半，竖屏仍按「胶囊形状：方形」设置；
  4. `ShadeGlassSkin.mediaRadius()` 对横屏被 `mediaWraps` 包装的系统媒体卡直接返回短边一半，并在 `MediaGlassDrawable.getOutline()` 同步给胶囊轮廓，避免系统 outline 的 22px 把横屏媒体条切回方形。
- 不改：竖屏大胶囊/系统媒体卡的「胶囊/方形」设置口径、通知卡/QS 卡片圆角与玻璃/模糊链路。

## §19.473（dev-1316）横屏小胶囊/小面板也强制胶囊形

- 问题：dev-1315 只覆盖 5 类宿主大胶囊行和系统媒体卡；小胶囊路径（`MediaWindowFactory` 的 musicBlock/通话/下载/导航行、`MediaIslandView` 消息行与 attachWindow outline、`CapsuleRowWindow` 消息独立窗、`RowBlurRegions` 逐行区域、`GlassStyle.capsulePlate` 小胶囊分支）都走 `GlassStyle.capsuleCornerPx`，仍受「胶囊形状：方形」档影响返回 8dp，横屏下同样变方角。
- 修改：
  1. `GlassStyle.capsuleCornerPx()`：横屏（`ORIENTATION_LANDSCAPE`）直接返回短边一半，忽略 `capsuleSquare`；方形档只在竖屏生效。
  2. `GlassStyle.capsulePlate()`：横屏时 `force` 直接置真，小胶囊底板（`RowContent` 等）同样走 1000dp 夹短边一半的胶囊半径。
  3. 不改各调用方；5 处小胶囊路径统一走中心函数自动覆盖。
- 不改：竖屏「胶囊形状：方形」行为；顶部 `FlowerView` 唱片胶囊与 `StatusBarIsland` 固定半径逻辑。

## §19.474（dev-1316）逐行系统模糊区域改用屏幕坐标（修横屏大/小胶囊上亮下暗分界线）

- 现象：2026-12-30 21:35 横屏小胶囊面板（豆包/信息/微信/微信·分身）每行只顶部约 67px 被系统模糊发亮、下部约 92px 发深；上下拖动时越过屏幕上固定界线整行变深或变浅。大胶囊 `HostRowWindow` 单行窗同源。截图实测：行高 58dp≈159px、行距 64dp≈175px，窗顶屏幕 y≈92px，行屏幕 y=92/267/442/617；模糊区实际落在屏幕 y=0–159/175–334/350–509/525–684，正好是窗口内坐标未加窗口 y 的结果。
- 根因：Flyme 12 / Android 16 上 `SurfaceControl.Transaction#setBlurRegions` 区域按屏幕坐标落位；`RowBlurRegions.applyOn` 提交的是 `行窗口坐标 - 根窗口坐标`（窗口内坐标），悬浮窗 y≠0 时区域整体比行高出一个窗口 y。
- 修改：`RowBlurRegions.applyOn()` 改用 `root.getLocationOnScreen` 求根屏幕范围、`row.getLocationOnScreen` 取行屏幕矩形；横向仍夹在根屏幕 left/right，纵向不夹；区域坐标直接提交屏幕坐标（包含行/根 translation）。
- 覆盖：`HostInboxPanel`（小胶囊面板）、`HostRowWindow`（大胶囊单行窗）、`InboxPanelView.syncRowRegions`、`MediaIslandView.pumpRowRegions` 全部走 `applyOn`，一处修正全覆盖；`applySystemBlurOn`（QS 添加面板）不在本次范围。
- 不改：`RowBlurRegions` 半径系数/上限、大/小胶囊圆角（§19.473 之外）与玻璃/AGSL/Qyin 绘制链路。
- 验收：横屏小胶囊和大胶囊每行系统模糊覆盖完整行高、整行明暗一致，任意上下拖动无固定明暗分界线；竖屏、系统通知卡与 QS 不受影响。

## §19.475（dev-1317）回退 §19.474 小面板模糊坐标改法 + 冻结逐行区域现场

- 背景：dev-1316 交付后用户真机反馈横屏小胶囊「这条界线还在」。21:46:28 宿主自检在面板收起且设备旋回竖屏后导出，不能证明 21:46:18 横屏面板可见时的 `setBlurRegions` 坐标、窗口 y、行 alpha 与玻璃绘制路径；§19.474 的“屏幕坐标”根因重新成为未证实假设。
- 修改：
  1. `RowBlurRegions.applyOn()` 回退为 dev-1316 前的 layer/窗口内坐标：`row.getLocationInWindow - root.getLocationInWindow`，并继续扣除 root 自身 `translationX/Y`；横向夹根宽、纵向不夹的既有边界策略不变。
  2. `applyOn()` 新增仅诊断用 `traceTag`；`HostInboxPanel` 初次/补帧/布局监听分别标记 `push/retry/layout`，`InboxPanelView.syncRowRegions()` 标记 `sync`。
  3. `RowBlurRegions` 保存小面板最后一次下发的方向、root 尺寸/窗口坐标/translation/`WindowManager.LayoutParams`、前两行 local/rel/screen 矩形、行 alpha、背景类型与 `setBlurRegions` 返回值，并保留最近 5 条结果时间线；宿主自检新增 `小面板区史=`，面板收起后仍可读取。
  4. `InboxPanelView` 小胶囊背景显式使用 `debugTag="small-row"`；`GlassPillDrawable` 为该 tag 记录最后一次 `live/fakeLive/lens/edge/gpu/path/fullBand/横屏弃帧/帧源/tint/alpha/keep/band/radius`，供区域矩形与实际绘制层对照。
- 保留：§19.473 横屏小胶囊/小面板强制胶囊形不回退；半径系数、区域 alpha、退场换快照底、拖动撑窗与纵向不裁剪规则均不变。
- 暂不改：AGSL 边缘带、实时模糊中心、tint 浓度、帧源/壁纸采样、大胶囊 `HostRowWindow` 与 QS `applySystemBlurOn`；若冻结日志证明窗口内矩形正确而界线仍在，再按绘制路径单独立项。
- 验收：dev-1317 后请在横屏游戏内复现并上下拖动小面板，先收起面板/控制中心再导出宿主自检；重点看 `小面板区史=末[...]` 中 rel 矩形是否为 `[0,0,宽,159]` 量级、`res=` 是否成功、`bg=GlassPill[...]` 的 `edge/gpu/帧源/tint` 是否与可见界线同源。

## §19.476（dev-1318）逐行系统模糊区域改回屏幕坐标（证实）+ 小面板现场按方向分槽冻结

- 依据（dev-1317 完整诊断 22:20:15 / 22:26:18 + 22:26 横屏截图）：
  1. 22:26 小面板 1 行（微信，`root=2400x175 scr=0,307`，行 `scr=760,307`，窗口内区 `[760,0,1640,159]` 成功，`bg=MediaGlassDrawable`）；同图顶部音乐大胶囊行（窗顶≈126）在屏上 y≈159–162 出现 1px 明暗硬跳变，而 307–466 的微信行行内亮度平滑、无硬跳变。
  2. 22:20 三行小面板窗顶 126 时三条硬线 159/334/509，正好是提交的窗口内矩形 `[0,159] [175,334] [350,509]` 被当屏幕坐标落位后的下沿；21:35 旧图窗顶 92 线仍在 159（=92+67）。结论：`setBlurRegions` 按屏幕坐标落位，只有窗顶≈126（屏幕第一行）的胶囊窗会与屏幕 y=0..509 的模糊块重叠出硬界线，低位窗不碰线；dev-1316 的屏幕坐标方向正确，21:46 仍见线应为宿主 SystemUI 进程未加载新模块或旧代码仍在运行。
- 修改：
  1. `RowBlurRegions.applyOn()` 提交行**屏幕坐标**：`root.getLocationOnScreen` 求根屏幕左右界，`row.getLocationOnScreen` 取行屏幕矩形；横向夹根屏幕范围、纵向不夹；圆角仍走 `GlassStyle.capsuleCornerPx`（保留 §19.473 横屏强制胶囊）；半径/alpha/退场换底等均不变。
  2. `RowBlurRegions` 现场按方向分槽：`panelSlots[0]=竖/panelSlots[1]=横`，各自保存 `lastTrace/lastKey/history`；`panelTraceSummary()` 输出 `横末=... 横史=... ｜ 竖末=... 竖史=...`，回竖屏后的面板不再覆盖横屏现场。
- 不改：玻璃/AGSL/tint/帧源/字色、`applySystemBlurOn`（QS 添加面板）、`HostRowWindow`/大胶囊绘制链路。
- 验收：安装 dev-1318 后**重启 SystemUI 或重启手机**（确保宿主进程加载新模块）；横屏游戏内让大胶囊/小面板处于第一行（窗顶≈126）及下方位置，逐行系统模糊应覆盖整行、无固定屏幕分界线；`小面板区史` 的 `横末=` 中 `res=区=[...]` 应为屏幕坐标（含窗顶 y）。

## §19.477（dev-1319）moduleVisibleLocalRect 用 root 屏幕矩形替代 root 宽高当屏幕范围（横屏大胶囊行 y=236 硬界线）

- 依据（dev-1318 宿主 22:49:27 诊断 + 22:47/22:49 横屏截图）：
  1. 截图：音乐大胶囊行跨度屏幕 y=126..285，在 y=236 有横贯卡片 x=760..1640 的亮度跳变（22:47 均升 75、22:49 均升 33）；下方小胶囊两行无硬线。
  2. `逐行区域=已下发 1 区 成功 高=159px 区=[760,126,1640,285]`：`RowBlurRegions` 屏幕坐标下发正确，§19.476 已生效。
  3. `横屏冻` 中 `界B交[B0 交[760,126 880x110] 磁]`：系统模糊中心（`drawBNativeBlurCenter`）实际提交高度只有 110，下沿 = 126+110 = 236，与截图跳变线一致。
  4. 根因：`ShadeGlassSkin.moduleVisibleLocalRect()` 用 `rootView.width/height` 当作以屏幕原点起算的屏幕范围 `[0,0,rootW,rootH]` 裁 `getGlobalVisibleRect()`；横屏大胶囊行窗是贴着屏幕顶部的独立小窗（root=2400x236，行屏幕 y=126..285），`gBottom=min(285, rootH=236)=236`，本地可见高被截成 110。小面板只走 `setBlurRegions` 不调系统模糊中心，故只有大胶囊行出线。
- 修改：`moduleVisibleLocalRect()` 取 `rootView.getLocationOnScreen()` 得 root 真实屏幕矩形 `[rl.x, rl.y, rl.x+rootW, rl.y+rootH]`，与显示范围 `displayMetrics` 求交后再裁 `gr`；root 尺寸无效时退化为显示范围。整边吸附、横屏左界 B、其他裁剪与绘制链路不变。
- 验收：横屏大胶囊行整条均匀无硬线；诊断 `界B交` 高度应为 159（`交[760,126 880x159]`），`逐行区域` 仍 `[760,126,1640,285]`。

## §19.478（dev-1319）收敛约 3 秒一轮的开花/画布注册与隐藏态 QS 收隐

- 依据（dev-1318 宿主 22:40:31 与 22:49:27 诊断）：
  1. App `FLOWER 花 / 开花直连 / 画布注册` 约 2.7–4.2 秒一轮，`画花刷新 reason=宿主心跳自愈`。根因：宿主窗口态花窗 `addView` 成功与 `cleanupView()` 摘窗都会 `ackNow()` 回 `ACTION_HOST_ACK(type=9999)`；App 收到 9999 ACK/PONG 无条件 `FlowerCarrier.refresh("宿主心跳自愈")` → 再发 `hostFlower`，形成 ACK ↔ 开花闭环（2.5s 花看门狗、3s HostLockWatcher/FlowerBurnIn/HostBigMirror 定时器叠加）。
  2. `QS失联 因=不可见留玻` 每 3.03 秒一条是 `noteQsLost()` 3 秒节流；不可见分支每次 preDraw 都 `parkAllQsBBlur("收隐")` 扫 `bBlurCache` + 全部模块模糊 Drawable。
- 修改：
  1. `IslandOverlayService` 9999 ACK/PONG 的 `宿主心跳自愈` 刷新加条件：仅当宿主沉默 >5s 后重新回话（重启/2 分钟心跳）、或 `队列数|mediaDocked|musicLive` 变化、或距上次自愈 ≥30s 时才 `FlowerCarrier.refresh`；正常有花时窗口增删 ACK 不再触发重开。2.5s 花看门狗与 2 分钟宿主心跳不变。
  2. `ShadeGlassSkin` 新增 `qsHiddenParked` 状态位：不可见分支只在首次进入隐藏态执行一次 `parkAllQsBBlur("收隐")`，后续隐藏期 preDraw 只清缓存/记诊断；QS 可见分支与清根时复位。隐藏后留玻口径不变。
- 不改：玻璃/AGSL/tint/帧源/字色、花与画布展示逻辑、Heartbeat 周期、QS 探针全树 BFS 策略。
- 验收：横屏游戏在花开着时 App 日志不再每 3 秒出现 `开花直连/画布注册/宿主心跳自愈`；停播/队列变化/宿主重启仍能在 30 秒内自愈（重启 >5s 沉默立即补）；`QS失联` 日志仍在但不再每次隐藏 preDraw 重扫模糊 Drawable。

## §19.479（dev-1320）getGlobalVisibleRect 仍被窗口 root 视口裁剪：界B交 仍是 880x110

- dev-1319 诊断（23:06:56）：`root2400x236`、`界B交[B0 交[760,126 880x110]` 未变。原因：除模块自己用 root 宽高当屏幕范围外，`View.getGlobalVisibleRect()` 本身会按挂载窗口的 visible rect 裁剪，大胶囊行窗 root 只有 236 高，行布局 126..285 允许画到 root 外，gr 下边被窗口视口截在 236。
- 修改：`moduleVisibleLocalRect()` 在 root 真实屏幕矩形基础上，对 gr 的每条边检测「该边贴齐 root 屏幕边界而 View 自身屏幕矩形（loc+宽高）更大」时视为窗口视口裁剪，该边改用 View 原始屏幕边；其余边仍取 gr 防父容器裁切/遮挡，再与 displayMetrics 求交。
- 验收：横屏音乐行整条无硬线，诊断 `界B交` 应为 `交[760,126 880x159]`。

## §19.480（dev-1321）横屏胶囊恢复半透明（选 B：背景 30% / 内容 70%，窗口 alpha 恒 1）

- 用户确认：dev-1025 窗口级 30% 半透明但不可点，dev-1026 起改回窗口 alpha=1 后可点但不透明；用户要求“现在开始修复，先把胶囊变正常”并选 B（背景 30% / 内容 70%）。
- 修改：
  1. `IslandLayout`：`LANDSCAPE_CAPSULE_ALPHA=0.50f`（逻辑动画基准）、`LANDSCAPE_BACKGROUND_ALPHA=0.30f`、`LANDSCAPE_FOREGROUND_ALPHA=0.70f`。App 自绘大/小胶囊沿用既有绘制层映射：`decorView.alpha = 0.70×(逻辑/0.50)`，`GlassPillDrawable` 再乘 `0.30/0.70`，`WMS params.alpha` 提交值恒 1.0，逻辑 alpha 留在调用方副本供动画/诊断读取。
  2. `MediaSceneAppearance`：横屏 `dim()` 返回 true（宿主镜像快照带 dim）、`restAlpha()` 返回 `IslandLayout.capsuleAlpha()`（0.50 逻辑基准）；竖屏视频守护保持旧口径。
  3. `HostRowWindow.setDim`：横屏且 on 时 `column.alpha=0.70`、行背景 `GlassPillDrawable` 乘 `0.30/0.70`（合成背景 30%/内容 70%），窗口 `params.alpha` 恒 1；`applyBackdrop()` 重建背景后重新套用系数；竖屏视频守护保持 column 0.30 压暗不变。
- 不改：落位、字色、圆角/胶囊形状、触摸区域、手势阈值、玻璃/AGSL/模糊绘制逻辑；横屏点击必须保持 `DOWN/UP/TAP` 可用。
- 验收：横屏胶囊呈“玻璃偏淡、文字清楚”的分层透明；点按仍有 TAP/CLICK 生效；诊断窗口 a=1.00、d 按 0.70 输出。

## §19.481（dev-1322）宿主大胶囊行绕过 gr/root 裁剪，修 界B交 880x110 硬线

- dev-1321 诊断（05:15:38）：`root2400x236`、`界B交[B0 交[760,126 880x110] 磁]` 仍是 110 高；dev-1319/1320 对 root 屏幕矩形与 gr 边的推算未覆盖到该行的真实裁剪来源（getGlobalVisibleRect/root 视口仍给出 110）。
- 修改：`moduleVisibleLocalRect()` 对宿主大胶囊行（`HostBigMusicRow`/`HostBigMessageRow`/`HostBigCapsule`/`CallCapsuleRow`/`DownloadCapsuleRow`）跳过 gr/root 裁剪，直接以 View 本地整块矩形（已交 Canvas clamp）作为可见区返回，使系统模糊中心与行实际绘制区域一致（880x159）。
- 不变：横屏 B 透明口径（背景 30%/内容 70%，窗口 alpha 恒 1）；竖屏视频守护保持原 30% 压暗口径不变；QS/通知/媒体卡继续走 gr 裁剪。
- 验收：横屏音乐行整条均匀无 y=236 硬线；诊断 `界B交` 应为 `交[760,126 880x159]`。

## §19.482（dev-1323）宿主大胶囊行禁止走 QS B 模糊/1.35 tint 路径，恢复磨砂与 B 透明度

- 依据（dev-1322 诊断 05:31:04 + 截图）：`界B交` 已变 `交[760,126 880x159]`（§19.481 生效），但四行大胶囊发灰、磨砂/透明度不对：诊断 `玻画末[HostBigMusicRow 缘失 无帧]`、`B末[r200px c#8b0a0a0c 角22]`、`B区[磁 成287]`——宿主大胶囊行被误收进 `qsTileTargets`/媒体玻璃路径，按 QS 磁贴 zone "磁" 走 B 中心，tint alpha 被 1.35 倍提到 `#8b0a0a0c`、半径/圆角按 QS 磁贴算，与行自身 `GlassPillDrawable` 叠加冲突，背景落到 70% 灰雾，且 `MediaGlassDrawable` 路径绕过 `sceneAlphaScale`，B 背景 30% 未落实。
- 修改：`ShadeGlassSkin` 新增 `isBigCapsuleRowHost`（`HostBigMusicRow`/`HostBigMessageRow`/`HostBigCapsule`/`CallCapsuleRow`/`DownloadCapsuleRow`）：`wrapQsTile`、`wrapMediaView` 直接跳过；`drawMedia` 直接 `parkBBlur` 并返回 false 交原底（即行自身 `GlassPillDrawable`）；`isQsFrostedHost`/`isMainQsBoundaryHost` 排除。宿主大胶囊行恢复由 `GlassPillDrawable` 自己画磨砂/透镜/条带，并正常应用 `HostRowWindow` 的 B 系数（column 0.70 × 背景 0.30/0.70 = 背景 30%/内容 70%）。
- 不变：横屏 B 口径；竖屏视频守护保持原 30% 压暗口径不变；QS 磁贴/系统媒体卡 B 路径与 §19.481 可见矩形不变。
- 验收：横屏音乐/微信/安装程序/微信分身四行磨砂玻璃质感与字色正常、背景 30%/内容 70% 通透；`玻画末` 不再出现 `HostBigMusicRow 缘失`，`B区 磁` 不再统计宿主大胶囊行。

## §19.483（dev-1324）宿主大胶囊行保留 B 磨砂中心，去掉 1.35 倍深色 tint 并落实 B 背景 30%

- 问题（dev-1323 截图 05:43）：把宿主大胶囊行从 ShadeGlassSkin 的 B 路径剥离后，四行只剩 GlassPillDrawable 自身透镜/染色，磨砂糊底丢失，背景文字透出、观感发灰且与位置错位感明显；说明该行在磨砂档必须继续由 ShadeGlassSkin 的 B 系统模糊中心提供糊底，不能直接绕过。
- 修改：
  1. 撤销 §19.482 对宿主大胶囊行的 `wrapQsTile`/`wrapMediaView`/`drawMedia`/`isQsFrostedHost`/`isMainQsBoundaryHost` 排除，恢复其走 ShadeGlassSkin B 中心 + AGSL 边缘。
  2. `drawMediaInner` 的 QS 磁贴 1.35 倍 tint 提浓条件排除 `isBigCapsuleRowHost(host)`，宿主大胶囊行使用模块原始 liveTint（约 `#0a0a0c@0.40`），不再提到 `#8b0a0a0c` 导致整行灰暗。
  3. 新增 `SceneAlphaScalable` 接口（`GlassPillDrawable` 与 `ShadeGlassSkin.MediaGlassDrawable` 共同实现）：`MediaGlassDrawable.draw()` 将 `ownAlpha/255 × sceneAlphaScale` 传给 `drawMedia`，`HostRowWindow` 的横屏 B 背景系数 `0.30/0.70` 通过 `IslandLayout.applyDrawableScale` 落到真正绘制背景的 Drawable 上；配合 `column.alpha=0.70` 合成背景 30%/内容 70%。
- 不变：§19.481 可见区（880x159）、横屏 B 口径；竖屏视频守护保持原 30% 压暗口径不变；QS 磁贴/系统媒体卡路径不变。
- 验收：四行大胶囊磨砂糊底恢复、颜色为正常模块设定色不过暗；背景 30%/内容 70% 通透；位置与内容对齐。

## §19.484（dev-1325）逐行系统模糊区域改回窗口本地坐标（修竖屏宿主行零模糊/透明灰底）+ 诊断分槽

- 依据（dev-1324 诊断 05:51:46 + 05:51 竖屏截图）：
  1. `玻璃开关：磨砂=true 透镜=true 壁纸源=false 实时条带=true 玻璃路径=true`；`窗玻璃最近绘制 分支=live=true fake=false … tint=#0A0A0C@0.40`——宿主行进入 live 薄着色分支，不再画快照糊底。
  2. 但截图四行背后白底诊断弹窗文字清晰可读，只剩 40% 灰底，证明系统模糊没有落到行上：仅 `live=true` 的 tint 生效。
  3. `宿主建窗实测：逐行区域(补240ms) 已下发 3 区 区=[100,392,980,551] [100,567,980,726] [100,742,980,901]`——这是屏幕坐标；小面板窗根屏幕位置为 `@(0,392) 1080x525`，提交的矩形落在窗体本地 392..901，远超 525 高的 Surface；音乐行 HostRowWindow 窗顶 134、高 236，行屏幕 211..370 同样落在本地范围外。`setBlurRegions` 调用成功 ≠ SurfaceFlinger 模糊生效，宿主行 `systemBlurActive/systemRegionBlur` 被误置真，整行只剩薄着色。
  4. 对照：dev-121 时代窗口本地坐标真机验证过 `已下发 3 区（成功）` 且模糊内容为当前正文（实时生效）；dev-1318 改屏幕坐标后横屏顶部行硬线只是被其它裁剪问题掩盖，竖屏直接零模糊。
- 修改：
  1. `RowBlurRegions.applyOnImpl()` 提交行相对 `root` 的本地矩形：`row.getLocationOnScreen - root.getLocationOnScreen`；横向夹 `[0, root.width]`，纵向不夹（保留小面板拖动旧口径）；半径/圆角/alpha/调用方不变。
  2. 诊断「窗玻璃最近绘制」新增宿主行分槽行「宿主行玻璃最近绘制：坐标/来源/尺寸/龄/膜/总绘」，避免自绘 `windowPill`（win）的坐标与方形 8dp 圆角被误读成宿主承载行。
- 不变：承载-材质强绑定（§19.1/§19.5：宿主 UI 注入=宿主 setBlurRegions 系统模糊，不回退快照玻璃）；横屏 B 口径（背景 30%/内容 70%，窗口 alpha 恒 1）；竖屏视频守护 30% 压暗；竖屏「胶囊形状=方形」8dp 圆角档；§19.481 可见区 880x159。
- 验收（需重启 SystemUI/手机后）：竖屏宿主大/小胶囊磨砂糊底恢复、背后文字不再清晰透出；诊断 `逐行区域` 坐标应为窗口本地（如小面板 `[100,0,980,159] [100,175,980,334] [100,350,980,509]`，音乐行 `[100,77,980,236]` 左右），`宿主行玻璃最近绘制` 应有坐标/龄；横屏无固定硬界线、无发灰透底。

## §19.485（2026-12-31）正式版 1.06.18（vc618）· dev-1325 坐标修复定稿

- 依据 dev-1325 宿主自检（06:32:54）：
  1. App `1.06.08（vc608）/ dev-1325`，覆盖安装后进程已重启；最近崩溃仍为 12-23 的旧 `WeakHashMap` 并发异常，本进程无新增崩溃。
  2. 宿主大胶囊 `ACK ... shown=true path=host_big`，`宿主大胶囊镜像 写手=宿主(App隐身中) 绑定=是 已判失败=false`；小面板 `HOST/PANEL ... 在屏 @(0,392) 1080x525`。
  3. `宿主建窗实测：逐行区域(补240ms)：已下发 3 区（成功(SurfaceControl,float[][])）半径=10.0dp ... 区=[100,0,980,159] [100,175,980,334] [100,350,980,509]`，符合 §19.484 改回窗口本地坐标后的预期；`探针结论：有效`，系统跨窗模糊启用、AOSP 通道。
  4. 次要噪声（本次不改规则）：入场末帧后 `bigCapsuleEntering 超时强制放行` 一次；跨进程承载广播迟到 310ms；`逐行区域：SC 取不到` 是 App 进程无宿主 SurfaceControl 的本进程探测结果，宿主侧已成功；App 进程大胶囊绘制槽在 UI 注入宿主档为 0 属进程隔离，不代表宿主未画。
- 诊断文案修正：原 dev-1325 新增的「宿主行玻璃最近绘制」实际只统计 App 进程 `GlassPillDrawable`，UI 注入宿主时常驻为 0，易与宿主进程混淆；1.06.18 改名为「本进程大胶囊行玻璃」，未画时明确提示「UI注入宿主时正常；宿主区域见宿主建窗实测」。不改材质、坐标、动画、透明度、承载绑定等运行规则。
- 版本发布：`versionName=1.06.18`、`versionCode=618`，`META-INF/xposed/module.prop` 同步，`BuildTag.DIAG_BUILD="1.06.18"`。
- 产物：`气泡胶囊 1.06.18 正式版.apk`，1,928,412 字节，SHA256 `9784ce6ac826c0c436694f17efaac833ffea30607b240fe9bbdd19afc1d83f37`；zipalign 4B、apksigner v2/v3 通过，证书 CN=DynamicIsland / SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`；APK 内版本与 module.prop 均为 1.06.18/618。
- 改前备份：`回溯点 1.06.18/`（dev-1325 的 BuildTag、MainActivity、build.gradle.kts、module.prop 与 sha256）。未 commit/tag/push；未生成源码包（用户未下源码包指令）；未清理旧 dev APK（用户未下清理指令）。
- 验收口径：安装后重启 SystemUI/手机；竖屏宿主大/小胶囊应有系统磨砂糊底，背后白底文字不再清晰透出；若仍异常，需同时提供当前截图与新宿主自检，重点对照宿主侧 `逐行区域`、`BLUR`、`B末/B缘`，不能用 App 进程「本进程大胶囊行玻璃=0」判定宿主失败。

## §19.486（2026-12-31）发布执行：1.06.18（vc618）

- 用户明确选择「完整发布」并授权清理旧 dev 测试 APK。
- 发布说明：`docs/release-notes-1.06.18.md`，汇总 dev-1170～dev-1325 的 QS/滑块/详情玻璃、过渡动画、横屏 B 透明度、胶囊盒防烧屏、退场避让、性能与诊断改动。
- Git：release commit 与标签 `v1.06.18-d1325`，推送 `main` 和标签；未收到额外 Git 写操作限制。
- 源码包：`气泡胶囊 1.06.18 正式版源码包.zip`，由标签 `git archive` 生成，前缀 `BubbleCapsule-Flyme-v1.06.18-d1325/`。
- 资料库清理：删除主目录 `气泡胶囊 1.06.08 dev-*.apk` 与对应 `.idsig`（dev-1304～dev-1325 测试产物）；保留 1.06.08/1.06.18 正式 APK、1.06.08 源码包、全部 `回溯点/`、回滚说明、规格与新源码包。
- GitHub Release：标题 `1.06.18 正式版（dev-1325）`，资产 `1.06.18.apk`，正文使用 `docs/release-notes-1.06.18.md`。

### 发布回执（2026-12-31 06:44）

- release commit：`132ee4e`（`release: 1.06.18 (vc618) 正式版（dev-1325 基线）`），已推送 `origin/main`。
- 标签：`v1.06.18-d1325`（annotated），已推送。
- GitHub Release：<https://github.com/wangyuan15/BubbleCapsule-Flyme/releases/tag/v1.06.18-d1325>，非草稿/非预发布，资产 `1.06.18.apk`（1,928,412 字节）。
- 本地源码包：`气泡胶囊 1.06.18 正式版源码包.zip`，3,075,457 字节，SHA256 `17a82ed98e45fb672c63facf21cc116dc63aba74eac411e3bf90cf264ec2c455`，前缀 `BubbleCapsule-Flyme-v1.06.18-d1325/`。
- 资料库清理已执行：删除 dev-1316～dev-1325 APK 共 10 个，以及 dev-1304～dev-1325 `.idsig` 共 22 个；正式 APK、正式源码包、回溯点、回滚说明与规格保留。

## §19.487（2026-12-31）LSPosed / Xposed Modules Repository 发布

- 用户追加指令「同时发布 lsp」。
- 按 Xposed Modules Repository 要求（tag=`versionCode-versionName`，release 至少一个 APK 资产），在镜像仓库 `Xposed-Modules-Repo/io.github.wangyuan15.bubblecapsule` 创建正式 Release：
  - tag：`618-1.06.18`
  - 标题：`1.06.18`
  - 资产：`1.06.18.apk`（1,928,412 字节，SHA256 同主发布包 `9784ce6ac826c0c436694f17efaac833ffea30607b240fe9bbdd19afc1d83f37`）
  - 地址：<https://github.com/Xposed-Modules-Repo/io.github.wangyuan15.bubblecapsule/releases/tag/618-1.06.18>
- LSPosed 模块页由仓库机器人/索引同步，可能有缓存延迟：<https://modules.lsposed.org/module/io.github.wangyuan15.bubblecapsule/>。

## §19.488（dev-1326）QS 编辑页收纳面板越界只读界线探针

- 用户反馈（2026-12-31，1.06.18 发布后）：QS 编辑页下方收纳/可添加磁贴面板快速上划时，越过收纳面板界线的内容应被裁切隐藏，但当前仍显示为模糊方块/拖影；截图黄线位于竖屏约 y=1189 的上下区交界。用户在处理选项中明确选择「先出只读探针版」。
- 本版**不改任何裁切、显隐、模糊注销、AGSL、颜色、圆角、滚动阈值或父容器 clip 属性**；不回退 dev-1201「编辑边缘不只因启发式覆盖板误裁 AGSL」的口径，也不硬编码 y=1189。
- 新增证据链：
  1. `collectEditBoundaryCandidate()` 复用 `sweepEditVisibleTiles()` 既有 1100 节点定向 BFS，不另起全树扫描；按几何、类名/资源名、子 View 数、`clipChildren/clipToPadding` 与背景识别 `下列`（可添加/收纳列表顶）、`上底`（已选磁贴区底）和 `线`（分隔线）候选，每轮保留评分最高的 3 个。
  2. `EditAgslOverBlurDrawable.draw()` 开头调用 `probeEditBoundaryCross()`，以 32ms 全局采样节流读取候选 View 的实时屏幕坐标；只记录跨过界线的已包装编辑磁贴，区分 `下列出顶`、`上区出底`、`跨线`，并记录 global visible rect、Canvas clipBounds、直接父容器、父子 clip 标记、`scrollY/translationY`、祖先 alpha、当前蒙遮原因和背景 Drawable。
  3. 诊断在编辑段新增 `编界=[龄 ... 采样N 越样N(顶N/底N) 越龄...]`、`越末[...]`、`越冻[...]`、`越史[...]`；进入编辑页时随 `resetEditPerfCounters()` 清空，退出编辑/收起控制中心后保留最后一局，遵守“展开时无法点击宿主诊断入口”的冻结约束。
- 判定用途：
  - 若 `越样` 增长且 `越末` 中 `cb/gr` 已被父容器裁到界线，但视觉仍有方块，优先指向 SurfaceFlinger 跨窗模糊区未同步裁切/注销；
  - 若 `clipChildren=false`、父容器为转场/offset 容器且 `ty/sy` 快速变化，说明需要在修复版对移动父容器做临时裁切或按界线逐帧 clip；
  - 若越界样本包含图标/红减号所在子树而不仅是背景 Drawable，修复不能只改 `EditAgslOverBlurDrawable`，需处理系统父容器裁剪；
  - 若 `编界=无` 或候选 y 明显错误，先按 `编界` 候选类名/资源修正界线识别，再谈行为修复。
- 构建：`BuildTag.DIAG_BUILD="dev-1326"`，`versionName/Code` 仍为 `1.06.18/618`；APK `气泡胶囊 1.06.18 dev-1326.apk`，1,961,375 字节，SHA256 `2f604225fc2a6386c6f38af9c1ec71b0cc58c9ff69cd3f9b4daa6e5469a8d39e`，zipalign 4B、apksigner v2/v3 通过，证书 CN=DynamicIsland / SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`；DEX 校验含 `dev-1326`、`编界`、`越末`、`越史`、`下列出顶`、`上区出底`。
- 改前备份：`回溯点 dev-1326/`（`ShadeGlassSkin.kt`、`BuildTag.kt` 与 sha256）。未 commit/tag/push。
- 复测：覆盖安装并重启 SystemUI；进入 QS 编辑页，在收纳/添加列表快速上划复现 2～3 次，再收起控制中心导出宿主自检；同时提供复现录屏（最好慢放）和问题帧截图。重点回传 `编界`、`越末`、`越冻`、`越史`、`编遮`、`B活区`、`编停消区`。

## §19.489（dev-1327）QS 收纳面板真实容器/完整父链/滚动史只读探针

- dev-1326 诊断 `08_13_34` 复盘：探针只采样到 1 次越界，且 `界=线@1032` 位于 `QSTileViewImpl 430x193@88,942..1135` 内部或近邻，不是截图中约 y=1189 的收纳面板交界；直接父 `UnifiedQSTileView` 与磁贴自身 `clipChildren/clipToPadding` 均为 false，但缺少 `tile_edit_scroll_view` 等滚动容器的实时几何、`scrollY`、padding、完整父链和窗级模糊状态，不能判定越界来源。导出时已退出编辑，`编界=无/B活区总0` 也说明最后有效面板树被退出后的空扫描覆盖。
- 用户在后续选项中确认继续「出 dev-1327 探针」。本版仍**不改裁切、clip、显隐、模糊注销、AGSL、颜色、圆角、滚动阈值、动画或父容器属性**；仅修正只读取证。
- 新增探针：
  1. `collectEditPanelNode()` 按资源名/类名识别 `tile_edit_scroll_view`（收纳滚动区，角色 `收滚`）、`tile_edit_container`（`收容`）、`edit_container`（`编底`）、`mz_qs_customize/qs_customize`（`定制`），记录屏幕矩形、padding、子 View 数、`scrollY/translationY/alpha` 与 clip 标记。
  2. `finishEditPanelNodes()` 每轮保留有效容器树 `编树[...]`，并由滚动容器父级的可见兄弟几何推导 `上推=<上选区底>`；只要找到有效收纳滚动区就冻结 `编树`，退出编辑后的空 BFS 不覆盖最后现场。
  3. `exactEditBoundary()` 优先以 `收滚` 容器上沿（`clipToPadding=true` 时计入 `paddingTop`）作为 `收顶` 界线；找不到真实容器时才回退 dev-1326 启发式候选。
  4. `noteEditPanelScroll()` 在扫描和越界绘制采样中记录 `滚史[+dt sy旧->新 y=...]`；`probeEditBoundaryCross()` 对 `下列出顶/上区出底` 记录完整 6 级父链 `链=`、Canvas 矩阵 `cm=`、滚动容器 `sy`、窗级添加面板模糊 `窗糊` 与逐 host `Bd=Drawable:a/v`。
  5. `越冻` 对真实 `收顶` 界线放宽为“存在非空 global visible rect”即冻结，避免快速滚动中磁贴已被部分裁剪时因可见面积不足 35% 而丢失样本；`越末/越冻` 文本上限分别提升到 760/900 字。
- 诊断字段：编辑段新增 `编树[...]`、`滚史[...]`；`越末/越冻` 内新增 `cm`、`窗糊`、`Bd`、`链`。进入编辑页仍随 `resetEditPerfCounters()` 清空，退出/收起后保留最后一局。
- 构建：`BuildTag.DIAG_BUILD="dev-1327"`，`versionName/Code` 仍为 `1.06.18/618`；APK `气泡胶囊 1.06.18 dev-1327.apk`，1,965,471 字节，SHA256 `57eb5a89e2bcdae015b03fc84e9f96bc59590acb724ce1a9d92269eb07124b7a`，zipalign 4B、apksigner v2/v3 通过，证书 CN=DynamicIsland / SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`；DEX 校验含 `dev-1327`、`编树`、`滚史`、`收顶`、`下列出顶`、`上区出底`、`tile_edit_scroll_view`。
- 改前备份：`回溯点 dev-1327/`（`ShadeGlassSkin.kt`、`BuildTag.kt` 与 sha256）。未 commit/tag/push。
- 复测：覆盖安装并重启 SystemUI；进入 QS 编辑页，在收纳/添加列表快速上划复现 2～3 次，尽量在退出编辑前或刚出现异常时收起控制中心并导出宿主自检；回传 `编树`、`滚史`、`编界`、`越末`、`越冻`、`越史`、`编遮`、`B活区`、`编停消区`。若 `链` 中 `tile_edit_scroll_view` 自身 `c=true/true` 且 `gr/cb` 已裁到上沿但仍有方块，优先查 SurfaceFlinger/系统模糊区；若 `链` 中滚动容器或转场父级 `c=false` 且图标/红减号整体越界，再评估只在快速滚动期对真实容器启用裁剪的修复方案。

## §19.490（dev-1328）编辑态门控漏检时的独立收纳容器探针

- dev-1327 诊断 `08_24_42` 中 `代码=618/dev-1327` 已加载，但 `编进0`、`添面板=0(编0)`、无 `编树/滚史/越末`，动画史也无进入编辑回调；`添根[tile_edit_scroll_view...]` 仅证明隐藏缓存树存在。用户确认当时确实进入编辑页并快速滑动，因此判断不是未复现，而是 `updateQsEditMode()` 的可见比例/锚点过滤或编辑扫描挂载点漏检。
- 用户选择继续做无编辑门控探针。dev-1328 **仍不改裁切、clip、模糊、显隐、动画或父容器属性**，只在 `qsEditMode=false && editEnterCnt=0` 时启用独立采样；一旦常规编辑态成功识别，则让位给 dev-1326/1327 原探针，避免重复输出。
- 新增独立链路：
  1. 主 QS BFS 中只要资源名/类名命中 `tile_edit_scroll_view` 就调用 `rememberStandalonePanel()`，不再要求 `editScan/editAnchors/qsEditMode`。
  2. `enforceQsState()` 的 QS 可见分支每帧调用 `sampleStandalonePanel()`，内部 32ms 节流；缓存失效时按 `com.android.systemui:id/tile_edit_scroll_view` 与 android 包名兜底 `findViewById()`，定位节流 500ms，不新增周期性全树扫描。
  3. 面板从不可见变为可见时重置 `独编` 会话；记录真实容器屏幕矩形、padding、`scrollY/translationY/alpha`、子 View 数、可见比例、`clipChildren/clipToPadding` 和 `滚史`。
  4. 采样时只遍历滚动容器第一个内容子树（上限 520 节点、每层 48 子 View），对 QS 磁贴类节点判断两类异常：`下列跨顶`（几何上跨越收纳上沿）与 `越顶仍显`（已整体滚到上沿外，但 `getGlobalVisibleRect()` 仍有非空可见区）；记录 `gr`、clip、`sy`、祖先 alpha、`窗糊`、`Bd` 和 6 级父链。
  5. 诊断新增 `独编[龄/显/界/采样/越/逃]`，并复用 `编树[...]`、`滚史[...]`、`越末[...]`、`越冻[...]`、`越史[...]`；最后现场在收起后保留，不依赖退出编辑回调。
- 构建：`BuildTag.DIAG_BUILD="dev-1328"`，版本仍 `1.06.18/618`；APK `气泡胶囊 1.06.18 dev-1328.apk`，1,969,567 字节，SHA256 `5d6717a5b4ba6ecded8a376c59e53ccadf9aeed363c1f11a571377a121487803`，zipalign 4B、apksigner v2/v3 通过，证书 CN=DynamicIsland / SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`；DEX 校验含 `dev-1328`、`独编`、`越顶仍显`、`下列跨顶`、`tile_edit_scroll_view`。
- 改前备份：`回溯点 dev-1328/`（dev-1327 工作树 `ShadeGlassSkin.kt`、`BuildTag.kt` 与 sha256）。未 commit/tag/push。
- 复测：覆盖安装并重启 SystemUI；直接进入 QS 编辑页快速上划收纳列表，复现后收起控制中心导出。若 `独编 采样>0` 但 `越=0`，说明异常方块可能不是磁贴 View 几何越界，而要查 SurfaceFlinger 模糊区/AGSL 绘制残留；若出现 `越顶仍显` 且父链 `tile_edit_scroll_view c=false/false` 或转场父级未裁，再按真实父链制定滚动期裁剪修复，并先列规格修改项等待确认。

## §19.491（dev-1329，已确认第一档）收纳滚动视口硬裁 B 模糊区

- dev-1328 `09_12_09` 诊断结论：真实收纳滚动容器为 `ScrollView:tile_edit_scroll_view 1080x1210@0,1190`，`clipChildren/clipToPadding=true`；越界磁贴的 `getGlobalVisibleRect()` 已被裁到 y=1190 以下，但同一 host 的 `BackgroundBlurDrawable` 仍为 `a255/vtrue`，且 `B分=磁30542`。当前竖屏主 QS B 路径为保证普通 QS 随拉随显，对磁贴/滑块使用完整本地矩形；该整块快路径没有额外与收纳 ScrollView 视口求交，因此普通 Canvas 内容虽被父容器裁住，SurfaceFlinger 跨窗模糊区仍可能按完整磁贴 bounds 提交，快速 fling 时表现为越界模糊块/拖影。
- 用户在三档方案中明确选择「第一档硬裁修复」。本版只改 `tile_edit_scroll_view` 后代的系统模糊提交矩形与离屏 park，不改普通 QS、横屏 x=1200 界线、滑块原生形状、AGSL 口径、颜色、圆角、滚动动画、父容器 `clipChildren` 或系统滚动阈值；不使用固定 y=1190，运行时以容器 `getGlobalVisibleRect()` + padding 为准。
- 拟改条目：
  1. 新增 `storageScrollViewOf()`/`storageViewportLocalRect()`：仅识别祖先链上的 `tile_edit_scroll_view`；先取 `moduleVisibleLocalRect()`（Canvas clip、global visible、屏幕范围），再与收纳容器实时可视内容矩形求交。
  2. `drawBNativeBlurCenter()` 中仅对 `zone=磁/滑` 且位于收纳 ScrollView 内的 host 停用竖屏整块快路径；交集为空或尺寸不足时走 `bMiss(...,"收空")`，当帧 park 已缓存模糊 Drawable，不补快照玻璃。
  3. 滑块前裁剪 `sliderDrawBefore` 同步使用同一收纳视口矩形，保证模块自绘层在收纳列表内也按该视口裁剪；普通竖屏滑块仍保持原整块快路径。
  4. 给有效收纳容器挂一次 `OnScrollChangedListener`（ViewTreeObserver，不覆盖系统 listener），滚动时只遍历 `bBlurCache` 中属于该容器且已无有效视口交集的 host 并 park；部分可见 host 不做滚动期停糊，仍由下一帧按裁剪 bounds 提交，避免改变正常 fling 磨砂观感。
  5. 新增 `收裁/收空/收停` 计数与最后矩形/`scrollY` 诊断；`收空` 加入 B miss 统计。park 可逆：磁贴重新进入视口并绘制时，原 Drawable 会重新 `setVisible(true)`、更新 bounds/path。
- 若本版真机快速 fling 仍残留一帧 SF 合成拖影，再另行确认第二档「快速滚动期临时 park/降 alpha」；该档会改变滚动中磨砂观感，不在 dev-1329 内默认启用。
- 构建：`BuildTag.DIAG_BUILD="dev-1329"`，版本仍 `1.06.18/618`；APK `气泡胶囊 1.06.18 dev-1329.apk`，1,940,700 字节，SHA256 `a8ede99f31abf9c4b83e3347d8e5b6668495515320d130ad453f2848c19ddc7e`，zipalign 4B、apksigner v2/v3 通过，证书 CN=DynamicIsland / SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`；DEX 校验含 `dev-1329`、`tile_edit_scroll_view`、`收滚裁`、`收空`、`滚停`。
- 改前备份：`回溯点 dev-1329/`（dev-1328 工作树 `ShadeGlassSkin.kt`、`BuildTag.kt` 与 sha256）。未 commit/tag/push。
- 复测：覆盖安装并重启 SystemUI；进入 QS 编辑页 → 右下角「+ 添加」打开收纳面板，快速上划/fling 2～3 次，观察越过 y≈1190 面板上沿的模糊方块/拖影是否被裁住；收起控制中心后导出宿主自检，重点看 `B停消区` 行新增 `收滚裁/空停/滚停/收滚末`、`B拒因[磁:... 收空N]` 与既有 `独编/滚史/越末`。若仍有固定一帧残影且 `滚停` 增长，再评估第二档滚动期降 alpha/park。

## §19.492（dev-1329 真机日志 09_33_04）裁剪命中但存在性能回退信号，待肉眼结论

- 日志确认运行版本 `618/dev-1329`；收纳容器仍为 `ScrollView:tile_edit_scroll_view 1080x1210@0,1190 c=true/true`，快速滚动史覆盖 `sy=2097→4641→4390`。
- 新增计数已命中：`收滚裁2000/空停22180/滚停464`，最后裁剪提交样例 `收滚末[交[88,1190 193x127] sy=4390 SquareQSTileViewImpl]`；`B拒因[磁:收空22180]`，导出收起后 `B活区[窗1:总0 模0 原0]`。这证明视口求交、空矩形拒绝、滚动离屏 park 与退出后清理均实际执行。
- 性能对比 dev-1328 `09_12_09`：滚动帧 `729/均13ms/卡67/峰106ms`、`B糊=30597退0`；dev-1329 为 `644/均36ms/卡348/峰341ms`、`B糊=14779退22180`。两次操作时长、fling 距离和退出动画不完全一致，不能直接把全部帧耗时归因于裁剪，但新增逐 host 祖先查找、`getGlobalVisibleRect`、root/屏幕求交、空矩形 `bMiss()` 统计与滚动监听遍历均在主绘制/滚动路径，dev-1330 若继续该方向必须加快路径和缓存。
- 导出时已退出编辑：`独编 显false 龄7100ms 界=1190`，最后 `收空` 样本祖先为 `TileWidgetLayoutContainer:tile_edit_container a=0.00 lv2`，动画史显示 `MzQSCustomizer.hide/startAnimationExitEditingMode`。因此 `B活区总0` 只能证明退出后无残留，不能证明 fling 中是否仍有一帧 SF 合成滞后；需结合用户肉眼/录屏选择。
- 待用户确认后再动代码。若肉眼越界已消失但卡顿，dev-1330 拟在不改变裁剪口径的前提下：
  1. 缓存 host→`tile_edit_scroll_view` 归属与当前帧容器视口，避免每次绘制重复 16 级父链和多次 `getLocationOnScreen`。
  2. 用 ScrollView/内容容器相对 `scrollY` 的廉价几何先判完全在视口内/外；完全在内直接走本地矩形，完全在外只做一次 park 并走轻量拒绝，仅跨界 host 调用完整 `moduleVisibleLocalRect()`。
  3. 已 park 的重复空帧不再重复进入完整 `bMiss()` 聚合/`landRecordBBlur()`，改为节流计数；保留首次状态变化与最后矩形诊断。
  4. 滚动监听同样优先用相对几何，减少对 `bBlurCache` 每个 host 的全局可见性查询。
- 若肉眼仍有快速 fling 拖影，再单独评估更强的“滚动/跨界帧模糊抑制”；该方案可能让滚动中的磨砂中心/边缘成套临时变化，必须先列规格差异并经用户确认，不能直接并入性能优化。

## §19.493（dev-1330）收纳裁剪性能快路径，不改几何口径

- 用户选择第 1 档性能修正并回复“开始/1”。本版只优化 dev-1329 收纳视口裁剪的高频路径，不改变 `tile_edit_scroll_view` 真实视口来源、竖屏收纳边界、普通竖屏 QS 整块快路径、横屏 `x=1200` 限制、滑块原生形状、AGSL/tint/圆角/动画与退出清理规则；不硬编码 `y=1190`。
- `ShadeGlassSkin` 新增 `storageOwnerCache`（WeakHashMap，正向缓存 host→收纳 ScrollView、负向短缓存，最多 1s；`resetStandaloneSession()` 与面板会话重建时清空）和 16ms 容器屏幕视口缓存 `storageVpSv/storageVpRect/storageVpAt`。正向缓存命中时仍用 18 级父链引用校验归属，避免磁贴重父化后长期误裁。
- 新增 `storageQuickRelation()`：仅用 host 与 ScrollView 视口的屏幕坐标做竖向分类，`2=完全在外`、`0=完全在内`、`1=跨界/需精裁`。绘制 B 模糊时：完全在外走 `rejectStorageOutside()`；竖屏完全在内直接使用 host 本地整块矩形；只有跨界、横屏或缓存不可信时才进入 `storageVisibleLocalRect()/moduleVisibleLocalRect()` 完整 Canvas+global+root 求交。
- `rejectStorageOutside()` 保留 `bLastMissCode="收空"`、`bAdd(zone.miss)` 与 `m:zone:收空` 聚合，并在 blur drawable 仍可见时只执行一次 `parkBlurDrawable()`；已 park 的重复空帧不再调用 `landRecordBBlur()`、不拼每帧长诊断字符串，仅递增 `空停/快外` 计数，状态变化或 200ms 节流时更新 `收滚末`。
- 滚动监听 `parkStorageOverflowBBlur()` 同步改为强制刷新一次视口缓存、用 `isStorageDescendant()` + 廉价屏幕分类筛选离屏 host，不再逐 host `getGlobalVisibleRect()`；`sampleStandalonePanel()` 的周期兜底仍保留。
- 诊断行在原 `收滚裁/空停/滚停/收滚末` 后新增 `快内/快外/精`，用于判断 fling 期间是否大多数帧避开完整求交；`B拒因` 仍应出现 `磁:收空N`。
- 改前备份：`回溯点 dev-1330/`（dev-1329 源码；`ShadeGlassSkin.kt` SHA256 `13ea7c236d4e056d6722e9230d8c38d98d4b277aa6ce1ba9deddb8c7683a668d`，`BuildTag.kt` SHA256 `823297a6db8c488305f5c65c5b077b1aa9c47131b118c6a8968964a207ceecb2`）。
- 改后源码 SHA256：`ShadeGlassSkin.kt=626a476390f28d17e7cb9aed36e17b0f88698036b31a694e6b1366eabe68bc24`，`BuildTag.kt=85544f64a3adf2a33d4cb4ce82e5008ea8197fa83550e48a4caeab190fe177cf`。
- 构建：离线 `:app:assembleRelease` 成功；产物 `气泡胶囊 1.06.18 dev-1330.apk`，1,940,700 字节，SHA256 `d5ab58c9dee0e558a9a611ce6731397caa4def5c2c4da2d087c8cfbfd8450774`。zipalign + island v2/v3 签名通过，证书 CN=`DynamicIsland, OU=Personal, O=Personal, L=Shanghai, ST=Shanghai, C=CN`、SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`；DEX 校验含 `dev-1330/tile_edit_scroll_view/快内/快外/收空`。未 commit/tag/push。
- 真机验收口径：覆盖安装并重启 SystemUI，重复 QS 编辑 →「+ 添加」→ 快速 fling；先确认越界模糊块/拖影仍被裁住且无普通 QS、滑块、退出动画误裁，再对比 `滚帧均耗时/卡顿/峰值` 与 `快内/快外/精` 比例。若肉眼仍有单帧 SF 残影，另列第二档滚动期临时降 alpha/park 规格，不与本性能优化混改。

## §19.494（dev-1330 真机日志 10_35_33）快路径命中但外层重复拒绝链仍在，待确认 dev-1331

- 日志确认运行 `618/dev-1330`，收纳容器仍为 `ScrollView:tile_edit_scroll_view 1080x1210@0,1190`，滚动史 `sy=4390→3333`；导出时已退出编辑 `显false 龄9680ms`，最终 `B活区[窗1:总0 模0 原0]`、`收停69/收停末[收停@窗a0.00 37块(失主0)]`，退出后无活跃 B 模糊区。
- dev-1330 计数：`收滚裁912/空停14444/滚停320/快内3652/快外14444/精928`，`B糊=10158退14444`，`B拒因[磁:收空14444]`。跨界精确求交次数 `精928` 与实际裁剪 `收滚裁912` 接近，说明大多数完全在内/外帧已被廉价几何分流；`越末/越冻` 中跨界磁贴 `Bd=a255/vtrue` 是部分可见时仍持有并提交裁剪后模糊区，不等于完全离屏未 park。
- 帧统计为 `滚帧657/均34ms/卡322/峰364ms`；dev-1329 同口径为 `644/均36ms/卡348/峰341ms`。两次 fling 时长、速度、退出动画和导出前等待不同，只能说明均值/卡顿数小幅变化、峰值仍高，不能把全部帧耗时归因于收纳裁剪；但 14444 次 `收空` 仍穿过 `drawMedia → drawMediaInner → drawBNativeBlurCenter → bSyncPark → 外层 noteQsWhiteFreeze/parkBBlur` 链路。
- 静态核对重复开销：完全离屏且 blur 已不可见时，`parkBlurDrawable()` 仍会重复执行 `setAlpha(0)/setVisible(false,false)`；`noteQsGlassReject()` 重复扫描 QS 目标/类名；外层 `noteQsWhiteFreeze()` 在 `getGlobalVisibleRect()` 前仍做祖先 alpha、`isInQs()` 等父链判断；`noteQsWhiteFreeze()` 之后外层还会再次 `parkBBlur()`。这些是 dev-1331 可继续收窄的主路径。
- 拟议 dev-1331（仅性能，不改收纳视口、裁剪矩形、AGSL/tint/圆角/动画、普通 QS 整块快路径和横屏界线）：
  1. 在 `drawMedia()` 详情让位判断之后、普通 QS 目标扫描/`noteQsWhiteFreeze()` 之前增加收纳完全离屏早出口；命中后只做轻量计数、首次/状态变化 park 与必要 `收空` 聚合，直接交还原生 Drawable 绘制（由系统 ScrollView canvas 裁剪），跳过内层 GlassStyle/半径/tint/plan、`noteQsGlassReject()`、`bSyncPark()` 和外层白冻记录。
  2. `parkBlurDrawable()` 对 `!isVisible` 的 Drawable 直接视为已停，不再每帧重复 `setAlpha/setVisible`；首次 park 仍保留原参数与计数。该改动只减少重复属性写入，不改变可见→隐藏时的参数。
  3. 诊断新增 `收跳`（早出口帧数）或等价字段，并保留 `空停/快外/B拒因`；为避免日志口径突变，`收空` 聚合仍按帧计数（可用 `bAdd` 轻量 Map 累加），仅跳过字符串拼接、父链诊断和 landRecord。
  4. 若早出口误判导致动画/缩放场景磁贴消失，立即加 `canvas.quickReject`、祖先 matrix/scale 校验或回退到 dev-1330 精确路径；不硬编码 y。
- 待用户确认肉眼结果与是否实施 dev-1331。若仍有快速 fling 单帧 SF 残影，则不做单纯性能收尾，另列第二档“滚动期 B/AGSL 成套临时抑制”规格。

## §19.495（拟 dev-1331，待确认）快速 fling 收纳上沿残影的第二档抑制草案

- 用户在 dev-1330 后选择“仍有残影”。日志只能证明静止/退出后 B 区为空，不能否定 fling 中一帧 SF 合成滞后；本档目标是让高速滚动中靠近收纳视口上沿的 host 不再提交跨窗 B 模糊区，而不是修改真实视口 `tile_edit_scroll_view`、硬编码 `y=1190`、普通竖屏 QS 整块快路径、横屏 `x=1200`、滑块形状或退出动画。
- 拟新增按 ScrollView 分槽的滚动速度状态：记录上次 `scrollY/时间/方向` 与 `storageFastUntil`；`OnScrollChangedListener` 中按 `abs(dy)/dt` 判定高速（初拟阈值约 `1.2px/ms`，即 60Hz 单帧约 19px 以上；阈值仅用于临时保护，不参与几何界线），高速后续保 `80～120ms`，停滚超时自动恢复。阈值和时长需在真机日志中按 `滚史` 实际速度校准。
- 推荐方案 A「上沿保护带」：高速窗口内，仅对收纳视口上沿附近 host 成套停玻璃：
  1. 已跨界（`storageQuickRelation=CROSS`）的 host 直接走新拒绝码 `收快`，park B blur；调用方因该码不补快照、不画 AGSL 边缘，保持 B 中心/AGSL/tint 同帧撤回，随后由系统原背景在 ScrollView canvas 裁剪内绘制。
  2. 完全在视口内、但 host 顶边距视口上沿小于保护距离（初拟 `host.height*1.5`，约 1～2 个磁贴行，不取固定 y）的 host 同样临时走 `收快`；保护带外的深处磁贴保留玻璃，避免整列表闪烁。
  3. scroll 回调中不等 draw，立即遍历 `bBlurCache` 对命中保护带且 blur 可见的 host park；下一帧绘制继续拒绝，直到高速窗口结束。恢复由后续正常 draw 重建 B，不设 10s 创建冷却。
  4. 新增计数 `快停`（或 `收快N`）、最后速度/`sy`/host 诊断，并加入 B miss code 聚合；`收空/滚停/快内/快外/精` 保留。
- 方案 B「滚动期全收纳停 B/AGSL」：高速期间所有 `tile_edit_scroll_view` 后代均按 `收快` 处理。残影覆盖最彻底，但滚动中整列玻璃会短暂退回系统底，闪烁/颜色变化更明显；仅在方案 A 仍有逃逸时使用。
- 不采用“只把 B 模糊 alpha 调低但保留 AGSL”的半套方案：这违反系统模糊中心与 AGSL 边缘同进同退口径。若停 B，必须同帧跳过模块玻璃中心/边缘并交回系统原绘制；几何空裁剪仍不补快照模糊。
- 已知限制：若用户看到的“紫块/拖影”来自系统 RenderNode、transition leash 或窗口 Surface，而不是模块 `BackgroundBlurDrawable`/`setBlurRegions`，本档只能消除 B 模糊块，不能修复系统层位移/裁剪残留；需要快速 fling 录屏抽帧或 `dumpsys SurfaceFlinger`/层轨迹进一步区分。dev-1330 日志的 `越末/越冻` 只证明跨界磁贴持有 B drawable，不能单独证明紫色块来源。
- 性能去重（已不可见 drawable 不重复 `setAlpha/setVisible`、外层白冻/note 扫描短路）属于独立性能项；除非用户同时授权，否则不与本视觉抑制档混改，便于回溯和回退。
- 待用户选择：A 上沿保护带（推荐）、B 滚动期全停、C 先加帧级速度/层来源只读诊断、D 等录屏抽帧后再改。确认后再备份 dev-1331 并动代码。

## §19.496（dev-1330 日志 10_53_13 + 用户反馈）卡顿优先；白闪来源仍需区分

- 用户反馈：快速操作收纳/编辑面板时“会闪一下背后的白色模糊方块”，但“主要还是卡顿太厉害”。当前截图黄圈位于 QS 编辑已选页顶部空白占位附近，不能仅凭静态图确定白块属于收纳 ScrollView 越界、退出编辑动画层还是系统原底。
- `10_53_13` 为同一 SystemUI 进程累计计数（与 `10_35_33` 同 pid=14879），不能把 18 分钟累计值当成单次 fling：`滚帧2185/均36ms/卡1213/峰364ms`，`滚X5/Y401@ScrollView`；最近一次收纳滚动史为 `sy=914→4639→4390`。
- QS 周期探针不是主要耗时证据：`QS耗=探26次/203ms/最大26ms`、`探相[遍历3ms 选5ms ...]`、`最慢[遍历14ms 执6ms]`；相比 dev-1310 后主树 BFS 已不是峰值。
- 绘制链路累计量很大：`绘进203962/绘拒1260/满画125112/色补41675/玻画成40947/B糊41675退60276`；收纳侧 `收滚裁4100/空停60244/滚停1728/快内14416/快外60244/精4124`，`B拒因[磁:收空60244 hw32]`。这说明 dev-1330 几何快路径减少了精确求交，但大量“完全在外/近空”背景绘制仍穿过 MediaGlassDrawable→drawMedia→drawMediaInner→B 拒绝→外层白冻/note/park 链。
- `白帧=458` 当前样本是 `ImageView:album_art ... bg=MediaGlass orig=GradientDrawable 因=未画 糊码=-`，属于媒体封面/大胶囊镜像链路的白冻记录，不能直接作为 QS 收纳白块证据；需要白闪瞬间录屏抽帧或新增按“收纳收空/近空回退原底”分类的冻结计数。
- 拟分两步，且第二步涉及观感口径，必须单独授权：
  1. **dev-1331a 无观感性能短路（建议先做）**：在 `drawMedia()` 详情让位判断后、普通 QS 目标扫描/`noteQsWhiteFreeze()` 前，对收纳 ScrollView 完全在外 host 做早出口；只保留轻量 `收空/快外/空停` 计数、首次可见→隐藏 park 和 `bAdd` 聚合，跳过 `noteQsGlassReject()`、`bSyncPark()`、外层 `noteQsWhiteFreeze()` 与重复 `parkBBlur()`。`parkBlurDrawable()` 对已经 `!isVisible` 的 drawable 直接返回，不再每帧重复 `setAlpha(0)/setVisible(false)`。该步仍返回 false 交系统原背景在原生 canvas 裁剪内绘制，不改变玻璃样式、边界和恢复曲线。
  2. **dev-1331b 滚动期降载（可选，需明确同意）**：若 a 后 fling 仍卡，再对高速滚动窗口内的收纳磁贴成套跳过 B 中心+AGSL/tint（不是只停 B），或直接使用轻量系统背景，停滚后恢复。代价是快速滚动期间玻璃/色调会短暂变为系统底，可能出现原生紫/灰底；这属于滚动中观感口径变化，不能与无观感性能修复混在同一未确认改动里。
- 白闪专项：dev-1331a 同时为“收纳空/近空导致 MediaGlass 回退原 CustomSmoothCornerDrawable”增加独立节流计数与最后几何样本（区别于 album_art `白帧`）。若白块出现在跨界仍有高度的磁贴或退出编辑动画，而不是零可见背景，则不能用“跳过离屏原底”解释，需录屏抽帧 + Surface/leash 轨迹后再改。

## §19.497（dev-1331a）收纳离屏绘制外层短路与 park 去重

- 授权范围：用户在 §19.496 分档方案后回复“开始”，本版只实施推荐的 **dev-1331a 无观感性能短路**；未实施 dev-1331b 高速滚动期 B+AGSL/tint 成套降载，也未改变收纳视口裁剪、圆角、tint、AGSL、滑块形状、普通竖屏主 QS 整块快路径或横屏 `x=1200` 界线。
- 备份与指纹：改前 dev-1330 源码备份于 `回溯点 dev-1331/`（`ShadeGlassSkin.kt=626a476390f28d17e7cb9aed36e17b0f88698036b31a694e6b1366eabe68bc24`、`BuildTag.kt=85544f64a3adf2a33d4cb4ce82e5008ea8197fa83550e48a4caeab190fe177cf`）。改后 `ShadeGlassSkin.kt=052eb400e3f5d2438b460edfb2f4b1a3cfcafeb4196cc42e8e45212286bc4cf8`、`BuildTag.kt=b5759ccaa5f6eddc4a4a6f19131f8c98e123b40ecf33679241bf1856f2a3e1d6`。
- 代码口径：
  1. `BuildTag.DIAG_BUILD="dev-1331"`；新增 `storageDrawSkipCnt`，诊断行在 `快内/快外/精` 后展示 `/跳N`。
  2. 新增 `storageEarlyOutsideReject(host)`：仅当 host 可归属真实 `tile_edit_scroll_view`、已挂滚动监听、16ms 视口缓存与 `storageQuickRelation()` 廉价判定为完全在外（relation=2）时，在 `drawMedia()` 详情让位之后、普通 QS 目标扫描/GlassStyle/plan/AGSL 之前返回 false；同时累加既有 `空停/快外` 与新增 `跳`，写 `B拒因[磁:收空]` 聚合，并仅在 blur drawable 首次可见时 park。该返回仍由 `MediaGlassDrawable.drawOrigOnly()` 画系统原底并受原生 ScrollView canvas 裁剪，不跳过系统 View 自身绘制，因此不是“隐藏白块”的观感修复。
  3. `drawMedia()` 最终未画且 `bLastMissCode=="收空"`、host 可归属收纳列表时，跳过 `noteQsWhiteFreeze()` 父链白冻记录，只做去重 `parkBBlur()` 并累加 `跳`；非收纳空裁剪仍保留原白冻诊断。
  4. `parkBlurDrawable()` 对 `d==null` 或 `!d.isVisible` 直接返回；首次停用时才执行 `alpha=0/setVisible(false,false)` 与 park 计数，避免 fling 离屏帧重复属性写入。
  5. 新增 200ms 全局节流的 `收原末[...]` 最后几何样本：快路径记录 `快外`，精确求交后外层空返回记录 `精空`，包含 host 类名、`scrollY`、屏幕 host 矩形和视口 Rect；用于区分“零可见离屏回退原底”和跨界仍有高度的白闪。
- 构建交付：`:app:assembleRelease --offline` 成功；`气泡胶囊 1.06.18 dev-1331.apk` 为 1,940,700 字节，SHA256 `ec5ea5dcac9c152ed48178c5961306f6b513106b24dd7ab3b11301953cec5fa3`。已 zipalign，使用正式 island 密钥 v2/v3 签名，证书 DN/SHA-256 与正式版一致（`58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`），DEX 内含 `dev-1331`，`versionName=1.06.18/versionCode=618`。
- 真机验收建议：安装后重启 SystemUI；先只做固定次数“编辑 → + 添加 → 快速 fling 收纳列表 → 退出”，再收起面板导出。重点对比 `滚帧均耗时/卡顿/峰值`、`快外` 与 `跳` 是否接近、`收原末` 是否均为零高度/视口外矩形；若白闪时 `收原末` 显示 host 仍有可见高度，或发生在退出编辑动画而无 `精空/快外`，则本版短路不能消除白闪，需录屏抽帧并另列动画层/Surface 方案。若仍明显卡顿且计数显示精确路径 `精` 或滚动监听 `滚停` 很高，再单独申请 dev-1331b 滚动期成套降载。

## §19.498（dev-1332a）横屏花盘起落与守护状态只读取证

- 背景：用户追问“黑片盘是不是防烧屏”“横屏有花吗”，并纠正截图应看剪辑器时间线内的横屏 QQ飞车录屏，而不是外层竖屏剪辑 App。放大两帧可见游戏画面顶部中央存在音乐花/封面图标/音柱；用户另反馈“横屏时会收盘，然后又展开”“胶囊盘一直会重绘”。
- 只读结论：`FlowerBurnIn` 仅做格点位移、触摸/新消息恢复和锁屏/夜间 alpha 乘算，不绘制黑胶盘；亮屏位移还会被暂停。黑色圆盘来自 `FlowerView` 唱片/封面层或旧注入花窗残留。现有 `11_10_50`、`11_12_10` 诊断均为 dev-1330，且早于用户给出的约 11:21～11:23 录屏，不能唯一判定“收起又展开”的触发源。
- 授权范围：用户在“保持现有游戏/视频守护口径，先加横屏守护与花起落诊断”的方案后回复“开始”。本版不改成“横屏一律藏花”，不修改 `badge<0` 分支未显式清 `extraRows`/未统一 `hideAll()` 的疑似残留逻辑，不改动画、透明度、横屏 B 方案、避让/退场和胶囊几何；这些行为修复待日志确认后另列 dev-1332b。
- 唯一非纯埋点的小修正：App 侧 9999 ACK 心跳自愈 key 从 `消息数|docked|live` 扩为 `消息数|docked|live|extraRows`，避免只有下载/VPN 单行状态变化时被旧 key 合并；该变化只影响自愈刷新判定，不改变花的最终显隐规则。
- 新增 `FlowerLoopDiag` 进程内环形时间线（最多 30 条，相同 dedupeKey 在短窗口内合并 `×N`，单条 detail 截断 96 字并把 `｜` 替换为 `/`），不参与任何决策：
  1. `FlowerCarrier`：记录 `刷新 reason/n/d/l/x/want` 与 `统一收 reason`。
  2. `IslandSystemUiHost`：记录 `花指令 b/d/l/x`、`撤花分支`、`注入展`；宿主自检 `flowerDiag()` 末尾新增 `花环=[...]` 最近 10 条。
  3. `StatusBarIsland`：记录注入花决策 `守护隐藏/开关禁用/空态撤花/无引用清理/唱片展示/消息展示/单行展示`，以及 `hideAll/加花窗/移花窗/摘花窗`，字段包含 `b/l/d/x/game/guard/peek`。
  4. `GameGuard`：记录宿主与 App 自判的进入守护、退出保持、真正退出和外部同步状态；不改变 900ms 检查、退出保持和 root peek 口径。
  5. `HostBigMirror`：记录 `发展开/发收起/空模计时收/假空恢复`；`MediaIslandView.hideMusicOnly()` 记录音乐行自动/手动收起原因；`IslandOverlayService` 记录 ACK 心跳自愈是否由静默、key 变化或 30s 周期触发。
  6. App 完整诊断“胶囊链路”后新增本进程 `花环（dev-1332）` 最近 16 条；SystemUI 进程以宿主自检行中的 `花环` 为准，两进程事件不混写。
- 备份与指纹：改前文件备份于 `回溯点 dev-1332/`。初始六文件 SHA256：`StatusBarIsland.kt=12464548ae17111c44221d2e98e3bb2c49c0df47eced27f8d77106b1ff8555e9`、`FlowerCarrier.kt=5e646e715296d2dee4b74133ef7959eaa87e3b9ea6fef5d32dd222c102aa743b`、`IslandSystemUiHost.kt=f9ef7049650e1a879f219949da2f308ab5e37dac6edb52213e755c69c724c5b2`、`HostBigMirror.kt=9642720ceae75f8b3fb15c37c6fc80192d5c481365290d4bafb9ea4f8f54c07f`、`IslandOverlayService.kt=a91b5840946a55619eadd0ce5dcfea63a9868760f18d01958a50f9c4ac976f10`、`BuildTag.kt=b5759ccaa5f6eddc4a4a6f19131f8c98e123b40ecf33679241bf1856f2a3e1d6`。补充 Git HEAD 基线：`MediaIslandView.kt=42638311af058e72b1353abf5a5b9a543806cbc4e4c0484b34a31d87e2d4d648`、`MainActivity.kt=73b1ed7a9dbd525af95ed5f4149a76f25f864197a03b4b3d4e7be911d5c16047`；规格改前副本 `spec-big-capsule-ui-injection.before-19.498.md=c59f18fe68082c4e30fe0d4176fe0c1ed51e68246a1faa2d1c850113a94acd62`。
- 改后源码 SHA256：`FlowerLoopDiag.kt=600cf15110ee276f6a6984889cc06762e7e06c85b33bfb0ed1cb4a97625e13d7`、`BuildTag.kt=583286327f84ec4ea0856602798b582cf38034ef39dd13733d5c1248c618f5c9`、`FlowerCarrier.kt=4709048a635fbc317ac48eb8e92d840a75ba6074f94744cb3995f301959fd7e2`、`IslandSystemUiHost.kt=fa21baf24e1f3107f1e831b7a50493131256a4846cafdfdeaffe301b2787c5ca`、`StatusBarIsland.kt=4685a4a4ff4e4c176ddb0dac8bcff9d87d978e899f17569a2a9a7fd896eb5a05`、`GameGuard.kt=4b76e5de5d283353cd7a0f111e4b1f43c6059bccacce2b3a9cf3c232a875fbe7`、`HostBigMirror.kt=f352822febcc3320bd3d446e57548b5d61156c7dccf76e091d902a3f1c33a701`、`MediaIslandView.kt=062a602f79fa631677e8e2e828cec2912f2afed8c4e217d18f2fe5ab523d6284`、`IslandOverlayService.kt=c483a22623682160e55855423c90a5bd74f0d7c1d0e432ad6b2a4927d2909dce`、`MainActivity.kt=5c90b792847372bddffc75c82719406bfc26d1510393b79b5c11ae9a7af1ea25`。
- 构建交付：`:app:assembleRelease --offline` 成功；`气泡胶囊 1.06.18 dev-1332.apk` 为 1,944,796 字节，SHA256 `c4fc45f070dfd7eeeab0be8d447272890a0b26abb1c41966af54a71de45b0ad1`。已 zipalign 并用正式 island 密钥 v2/v3 签名，证书 DN/SHA-256 与正式版一致（`58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`），DEX 含 `dev-1332/花环/宿主进守护/发收起/空态撤花`，`versionName=1.06.18/versionCode=618`。未 commit/tag/push。
- 真机验收：覆盖安装并重启 SystemUI；进入横屏 QQ飞车实际运行（不是只看剪辑器回放），等待/触发 2～3 次“收成花盘又展开”，记住大致时间；收起控制中心后导出宿主自检。优先看宿主行 `花环=` 的事件顺序：
  1. 若先 `Guard 宿主进守护/App进游戏` 后仍 `Injected 唱片展示/消息展示`，查守护状态是否被后续 hostFlower 覆盖或 peek 生效。
  2. 若没有任何 Guard 进入且 `game=false guard=false`，查 QQ飞车包名/前台抓取、App 无障碍侧同步与 SystemUI 外部状态。
  3. 若 `Music 收音乐行/Big 发收起` 后很快 `Big 发展开`，对照 `Carrier 刷新` 原因、`Ack 心跳自愈`、`假空恢复/空模计时收` 定位拉起方。
  4. 若 `摘花窗/加花窗` 高频交替但状态不变，再做窗口层去抖/状态收敛；若导出时已无窗而截图仍有黑盘，需要录屏抽帧确认摘窗动画或独立 Surface 残留。

## §19.499（dev-1333）下拉状态只读取证探针

- 背景：用户指出 dev-1332 日志中的 `root守护下拉临时唤出` 发生时并未下拉过通知栏。只读核对显示 `LiveReserve.topPulled()` 由 `shadeExpanded()`、`statusBarVisible()`（App Insets）、`sbProbeVisible()`（宿主 `ty2000` 探针）三路取或；`11_45_42` 诊断显示 `状态栏探针：可见=否 ｜ Insets探针=停 ｜ 状态栏窗探针=在屏 ｜ top翻转=506次`，存在把宿主机状态栏窗可见误当用户下拉的风险。另 `11:45:27.037 Guard App退游戏 com.flyme.systemuitools` 与 `11:45:34 注入花点击` 分别指向无障碍前景被系统 UI 窗口抢占和上滑后花点击强制重开。上述均先不加行为修复，按用户要求先做探针，由用户横屏真实下拉状态栏 3 次并截图，冻结每一路信号的真实时刻。
- 授权范围：仅新增只读诊断，不改变 `topPulled()` 判定、`rootPeek`/游戏守护/花显隐、`MediaShowGate`/`restoreMediaIfPlaying(force=true)`、动画、玻璃和窗口生命周期。
- 新增 `PullDiag` 进程内环形时间线（最多 260 条，`HH:mm:ss.SSS` 墙钟毫秒时间戳，单条 detail 截 180 字并把 `｜` 替换为 `/`，支持短窗 dedupe）；App 与 SystemUI 进程各一份，不参与任何决策：
  1. 宿主 `LiveCardProbe`：`scanShadeRow()` 记录 `ty2000/ty2040` 原始窗状态（`w x h@x,y shown vis alpha`）的每次变化，tag `Host/W2000`、`Host/W2040`；`shadeVis/sbShown` 翻转记 `Host/Scan`；100ms `shadeTick` 的 `2040/2000shown/barH` 翻转记 `Host/Tick`；`pushRow()` 下发字段变化记 `Host/Push`。
  2. App `LiveReserve`：`onStatusBarVisible` 记 `App/Ins`，`onSbProbeVisible` 记 `App/SbP`，`onCardRow` 记 `App/Card`，`onTopPulledFlip` 记 `App/Top`，5 秒下拉窗 arm/expire 记 `App/PullWin`；每条都带当时 `shade/ins/sb/top` 组合。
  3. 守护链：`IslandOverlayService` 在守护中 `onTopPulledChanged` 记 `App/GuardPull`，`armGuardRootPeek` 起止记 `App/RootPeek`；`GameGuard` 记 App 自判进游戏/退出保持/退游戏、`setExternal` 与 `setLocal` 变化，便于对齐 `com.flyme.systemuitools` 抢占时刻。
  4. 诊断输出：宿主 `IslandSystemUiHost.flowerDiag()` 末尾加 `下拉探环H=[...]`（最近 120 条）；App 精简与完整诊断分别新增 `下拉探环A（App）` 与 `下拉探环H（宿主）` 两行（各最近 120 条），避免超长宿主自检行里不便检索。
- 备份与指纹：改前备份于 `回溯点 dev-1333/`；改后 SHA256：`PullDiag.kt=a3a7a781cb9985e46fbaca6744941fb03c1332046434d1087e7b867dc99d0965`、`BuildTag.kt=c62e617f9080da7e4e3e5dde8e9aaac76129181b1d23df6688843e59948f7bd3`、`LiveCardProbe.kt=4ac76b25106db47e34319e252c1cfa37eedcbd22846444dca7eec27ec5c63457`、`LiveReserve.kt=0cf0fb7ca6708e0c3a292ebde5e4f6de62d763331663e7c8fb0ef166fedd92c3`、`IslandOverlayService.kt=b4d5e9e8530a19a2f6db6d16409e8c51e1ef580805f3a67c45738ec26b67ecf2`、`GameGuard.kt=1befdec205c885ec9e297799150af2f7222782fe962ff1896e6b868a2dc3c5fd`、`IslandSystemUiHost.kt=3a09dc5c962690aa5cfc0383e1624e74464717410d338cf7ea9af301edcaffa6`、`MainActivity.kt=43dd25cf922f2782dac67b1f3f59188cd9d8f216088bcb94f43b793a05677d8d`。
- 构建交付：`:app:assembleRelease --offline` 成功；`气泡胶囊 1.06.18 dev-1333.apk` 为 1,948,892 字节，SHA256 `d8a8ad7e400c35f34e6bb4ebf232292d76e204d99cbaf5f985feb4d4325692f4`。zipalign + 正式 island 密钥 v2/v3 签名，证书 DN/SHA-256 与正式版一致（`58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`），DEX 校验含 `dev-1333/下拉探环H=/W2000/W2040/RootPeek/GuardPull`，`versionName=1.06.18/versionCode=618`。未 commit/tag/push。
- 真机验收：覆盖安装并重启 SystemUI；在横屏 QQ飞车中**不要改任何设置**，按约定下拉状态栏 3 次并截图，随后收起状态栏导出诊断。对齐方法：用截图状态栏下拉时间段与 `下拉探环H` 的 `Host/W2000`、`Host/W2040`、`Host/Tick`、`Host/Push` 以及 `下拉探环A` 的 `App/SbP`、`App/Card`、`App/Top`、`App/GuardPull`、`App/RootPeek` 时间比对；重点确认未下拉时 `ty2000 shown/2040/barH` 是否已为真或抖动、真实下拉 3 次各自是哪一路先翻转，以及 `sbVis` 翻转与 `rootPeek` 是否一一对应。拿到时间线后再列行为修复规格，不在本版提前改判定。

## §19.500（dev-1334）隔离非状态栏进程 sbVis 污染并收敛 rootPeek 续期

- dev-1333 `12:14:46` 诊断结论：`12:14:01.789～12:14:07.835` 有一次竖屏 `ty2040=1080x2400` 真实通知面板展开/收起，发生在 `12:14:14.872` 进入 QQ飞车守护之前。游戏守护期间 `12:14:38.119～12:14:46.425` 的密集事件均为 `shade=0 ins=0 shadeRaw=0 barH=84`、无 `ty2040` 展开，只有 App 侧 `sb` 布尔在约 100～500ms 内反复翻转；`花环` 聚合同一 `root守护下拉临时唤出` 刷新 53 次。三张 `12:14` 游戏截图只显示加载页和常驻状态栏图标，没有通知面板。
- 代码根因：`LiveCardProbe` 除 SystemUI 主进程 `role=bar/row` 外，还注入 `com.flyme.systemuitools`、`com.meizu.suggestion`、`com.meizu.flyme.launcher` 和 SystemUI 子进程，这些 `role=card` 进程不拥有 `ty2000`，其 `sbVisible=false` 仍由 `publish()` 心跳携带；`CapsuleClockProvider` 旧通用分支把所有 `role != "row"` 的 `sbVis` 都转给 `LiveReserve.onSbProbeVisible()`，与 SystemUI 主进程的 `true` 心跳跨进程互相覆盖，形成假下拉边沿并反复 arm rootPeek。
- 用户在拟改条目后回复“开始，我继续3次下拉状态栏，明确状态栏下拉信号”。本版授权范围仅为：
  1. `sbVis` 来源隔离：`role=row` 专用通道继续作为权威来源；通用通道只保留主 SystemUI `role=bar` 的旧心跳兜底；`card/wm/cardwin` 等其他角色携带的 `sbVis` 只记录忽略来源，不再写入 `LiveReserve`。
  2. `PullDiag` 增加 `App/SbSrc` 来源事件（`accept/ignore src=role/包名或uid sb=0/1`），`App/SbP` 翻转事件带 `src`，便于下一轮 3 次下拉直接确认信号来自哪个进程/通道。
  3. `IslandOverlayService.armGuardRootPeek()` 在 `GameGuard.rootPeekActive()` 仍有效时只记录 `App/RootPeek coalesce` 和剩余毫秒，不重复 `armRootPeek()`、不重复 `guardPeek` 宿主广播、不重复 `FlowerCarrier.refresh("root守护下拉临时唤出")`；窗口到期后的新 false→true 边沿仍可重新 arm。
  4. `GameGuard` 新增只读 `rootPeekRemainingMs()` 供诊断；App 诊断“花环”标题从写死的 dev-1332 改为 `BuildTag.DIAG_BUILD`。
- 明确未做：不修改 `topPulled()` 的 OR 口径、不新增顶部手势/稳定阈值（P1 待真实下拉来源验证后另确认）、不忽略 `com.flyme.systemuitools` 前台包名、不改 `restoreMediaIfPlaying(force=true)`/手动收起冷却、不改 ACK 心跳自愈、花生命周期、动画、玻璃、横屏 B 方案或避让规则；不 commit/tag/push。
- 备份与改前哈希：`回溯点 dev-1334/`；`BuildTag.kt=c62e617f9080da7e4e3e5dde8e9aaac76129181b1d23df6688843e59948f7bd3`、`CapsuleClockProvider.kt=a579f250f1e5efd9953e7b86e48a2f1a649904934491c3ea45a4541d4bc7724d`、`LiveReserve.kt=0cf0fb7ca6708e0c3a292ebde5e4f6de62d763331663e7c8fb0ef166fedd92c3`、`IslandOverlayService.kt=b4d5e9e8530a19a2f6db6d16409e8c51e1ef580805f3a67c45738ec26b67ecf2`、`GameGuard.kt=1befdec205c885ec9e297799150af2f7222782fe962ff1896e6b868a2dc3c5fd`、`MainActivity.kt=43dd25cf922f2782dac67b1f3f59188cd9d8f216088bcb94f43b793a05677d8d`、规格 `8a80bdeef6c91f592caca8b385e8ec6215afde10bf6aff2b13e5ecf0ad53268a`。
- 改后源码 SHA256：`BuildTag.kt=3081b7689b62badcbad1b5a70d257e6f0185cfdc3447abb9e94ff3cf539b891b`、`CapsuleClockProvider.kt=eb1a806e8c445fa821a708fde55122afd1f48920f769a16520307925cb60210b`、`LiveReserve.kt=494ad591179532b74284419029529905e65c46cdd00ca2cd95b0f9b350dcb188`、`IslandOverlayService.kt=69f72171c6c0673aa67082d8a89d4aa406e82b9a4efb345b7c1ea156adec522c`、`GameGuard.kt=0b07baf100eca372ad6774adf950d4dbc6284f34844fe58be8817a58d66cd8e5`、`MainActivity.kt=0b2aa79bb077bfe6ad72dcf3d6ad83fdf1a24b4d8841b495816d28af780ba0d7`。
- 构建交付：`:app:assembleRelease --offline` 成功（仅历史 deprecation/未使用参数告警）；`气泡胶囊 1.06.18 dev-1334.apk` 为 1,948,892 字节，SHA256 `cc9258df953ffb18eddd7948bfd8895e14afeadbdfecf5c1ba56c182ac49d348`。已 zipalign，使用正式 island 密钥 v2/v3 签名，证书 DN/SHA-256 与正式版一致（`58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`），`versionName=1.06.18/versionCode=618`，DEX 校验含 `dev-1334/SbSrc/coalesce/rootPeekRemainingMs/ignore src=`。未 commit/tag/push。
- 真机验收：覆盖安装并重启 SystemUI；先在横屏游戏未下拉状态停留 30 秒以上，确认 `下拉探环A` 不再出现 card 来源导致的连续 `SbP/Top/GuardPull/RootPeek arm`，被忽略心跳以 `SbSrc ignore src=card/...` 标记；再按约定真实下拉状态栏 3 次并截图。每次应优先看到 `SbSrc accept src=row/com.android.systemui` 与宿主 `Host/W2000`/`Host/Tick`/`Host/Push`，若通知面板完整展开还应有 `Host/W2040` 和 `shade=1`；5 秒窗口内的抖动或重复 arm 应显示 `RootPeek coalesce` 而不是反复刷新花。若真实游戏顶部边缘手势只产生瞬时 `ty2000` 而无 `ty2040/insets/barH`，则保留为 P1 手势确认问题，不用本版来源隔离硬判成通知面板展开。
- 12:44:20 真机回传（App 进程 12:41:52 后启动，dev-1334）：截图为 12:43:58～12:44:05 QQ飞车加载/登录页，未见通知面板；花环记录 `12:43:47.171 外部状态 suppress=true/进入横屏守护`、`12:43:48.316 App进游戏`，游戏期间仅有 `12:43:59.787`、`12:44:05.248` 两次 ACK 心跳 Carrier 刷新，没有 `root守护下拉临时唤出`。保留的 `下拉探环A` 区间为 12:44:04.681～12:44:21.117（120 条环形缓冲被来源心跳占满，未覆盖进守护瞬间），其中 `accept row/com.android.systemui=32`、`accept bar/com.android.systemui=17`、`ignore card/com.android.systemui=33`、`ignore card/com.flyme.linkUnion=33`；该区间 `SbP=0/Top=0/GuardPull=0/RootPeek=0/coalesce=0`，诊断汇总 `top翻转=2 最近=12:42:09`。宿主 H 环显示游戏横屏窗 `12:43:47.002 W2000=2400x84 shown=1 vis=0`，游戏期间无 `W2040`；下一次真实 `W2040` 展开为 `12:44:12.834`，此时已在 `12:44:12.567` 进入 launcher 退出保持，App `Card shade=0→1` 但因常驻 `sb=1` 而 `top=1→1`，不产生新的 Top 边沿。结论：跨 card 进程 `sbVis=false` 覆盖导致的游戏中反复 rootPeek 已被隔离；但本份日志不含游戏内 3 次通知面板下拉，且暴露两个后续候选：①`SbSrc` 心跳日志过密，需改为状态变化+分来源计数，避免冲掉进守护/手势前段；②状态栏常驻为 true 时，后续 `shade` 展开不会形成 false→true Top 边沿，若要支持“游戏中完整拉面板重新唤花”，需另列 shade 展开边沿/守护基线口径并经确认。

## §19.501（dev-1335）下拉探针降噪与守护基线只读取证

- 用户在 dev-1334 结论后选择“出 dev-1335 探针降噪版”。本版仅做诊断可观测性调整，不改变 `topPulled()`、`onSbProbeVisible()` 写入规则、rootPeek arm/coalesce、守护进入/退出、ACK 自愈、音乐行重开或任何玻璃/动画/避让规则。
- 拟改条目：
  1. `CapsuleClockProvider` 对 `SbSrc` 不再按固定节流打印每拍心跳；同一 `decision/role/包名或uid/pid/cmdline` 来源只在首次出现或 `sb` 值变化时输出 `App/SbSrc`，并每 5 秒输出一条分来源累计计数 `App/SbCnt`。共享系统 UID 时额外读取调用 PID 的 `/proc/<pid>/cmdline`，仅用于日志区分真实发送进程；读取结果按 PID 进程内缓存，不参与放行/判定。
  2. `LiveReserve` 新增只读 `pullBaselineText()`，输出 `shade/shadeRaw/ins/sb/top/barH` 当前快照；不新增状态、不触发回调。
  3. `IslandOverlayService` 在宿主外部守护 `enter` 与 App 自判守护进入翻转时各写一条 `App/GuardBase`，包含进入来源、`GameGuard.report`、rootPeek 是否仍有效/剩余毫秒和 `LiveReserve.pullBaselineText()`，用于确认进游戏瞬间状态栏是否已常驻为 true。
  4. `BuildTag.DIAG_BUILD=dev-1335`；规格记录备份、哈希、构建签名与验收方法。
- 明确未做：不实施 P1 守护基线边沿抑制、不把 `shade` 展开单独接成 rootPeek 触发、不忽略 `com.flyme.systemuitools`、不改 `restoreMediaIfPlaying(force=true)`；未获 Git 指令不 commit/tag/push。
- 12:51:02 dev-1334 回传与桌面黄圈花截图：该现场不是横屏游戏 rootPeek。截图为桌面应用列表；宿主花环在 `12:50:54.659` 记录 `Injected 加花窗 type=2024 132x132@474,-21 b=5 l=false x=false`，随后 `game=false guard=false peek=false`；`下拉探环A` 只有 `12:50:54.555 Card shade=0→1` 与 `12:50:56.018 shade=1→0`，且均为 `sb=1 top=1→1`，没有 `GuardPull/RootPeek/SbP/Top` 翻转。无障碍链路显示 `12:50:54.555 HIDE 整组退出 reason=面板下拉`，即真实 QS/通知面板展开导致大胶囊收起；宿主 `IslandSystemUiHost.hide(keepPanel=true)` 按 `max(lastBadge, IslandInbox.size)` 保留注入花，因此用角标 5 重新 `setBadge()`/加窗。另有 `12:50:26 点花：com.xs.fm 会话在但暂停，按口径不展开音乐岛`，说明该花此前已可点击，但不是在播音乐唱片花（54 秒 `l=false d=false x=false`）。App 花环在 `12:50:06.699` 已为 `n=0/want=false/统一收`，但宿主直到 `12:51:00.681` ACK 心跳自愈、`12:51:00.690` 收到 `花指令 b=-1` 后才在 `12:51:00.691` 空态摘花。当前日志不能区分宿主角标 5 来自 `lastBadge` 还是宿主进程 `IslandInbox.size`，需在宿主 hide 保留分支补只读来源计数后再决定是否修改清空/覆盖口径。用户在三选项中选择“先不改，继续测下拉”：dev-1335 不修改该花保留/清空逻辑，也不新增角标来源日志，先完成 `SbSrc` 降噪与 `GuardBase` 基线包用于游戏内 3 次下拉验收；该桌面/QS 残留花作为独立待查项保留。
- 13:00:43 dev-1335 回传与 13:00:23/27/31 横屏 QQ飞车截图：截图顶部时钟后的白色小图标不是模块注入花窗。宿主窗口史在 `12:59:58.791 remw ty=2024 132x132` 后，直到 `13:00:37.127` 才有下一次 `Injected 加花窗`；三张游戏截图均处于游戏守护隐藏期，且横屏注入花理论居中（旧样本 `132x132@1134,-21`），与截图左侧时钟后的小图标位置不符。无障碍在 `13:00:24~31` 多次读到原生状态栏文本“系统界面通知：/KB/S/中国移动…/5GBasic”，该像素更像系统状态栏通知/系统状态图标；当前诊断未导出该时段状态栏图标子树和通知 key，不能唯一映射到具体应用（模块 FGS、微信或其他活动通知均有可能）。
- 同一包的守护链路符合 dev-1335 预期：`12:59:58.815 GuardBase src=host peek=0 rem=0 shade=0 raw=0 ins=0 sb=1 top=1 barH=84`；`13:00:00.855 Guard enter` 后只有周期 `SbCnt` 与 `card` 来源 ignore（含 PID 15510/15958），没有新的 `Top→1`、`SbP` 边沿、`GuardPull` 或 `RootPeek`。`13:00:34.981 Guard miss pkg=bitpit.launcher hold=1600ms`，`13:00:36.983 Guard exit`，`13:00:37.107 external suppress=false`；随后 `FlowerCarrier` 按既有“退出守护恢复”口径以 App 收纳队列 `n=3`（packageinstaller、微信、豆包）下发 `b=3`，宿主 `13:00:37.127` 加花窗。因此退出游戏后的花是队列恢复，不是游戏内 rootPeek 误唤；`GuardBase` 中 `sb=1/top=1` 与 `shade=raw=ins=0` 不一致的陈旧基线仍只记录、未改判定。
- 13:09:36 dev-1335 回传与 13:07 下拉说明：日志同时出现“进游戏瞬间真面板脉冲 arm 后被 systemuitools 打断”和“稳定后真展开面板但因陈旧 top=1 无边沿”两段。其一，`13:06:37.330 App/Guard enter` 基线为 `shade=0 raw=0 ins=0 sb=0 top=0`；`13:06:38.130 Card shade=0→1/Top→1`，`13:06:38.189 GuardPull → armRootPeek`，但 `13:06:38.337 Guard miss pkg=com.flyme.systemuitools`，`13:06:40.338 Guard exit`，`13:06:43.310 RootPeek expire guard=0`。其二，宿主 `13:06:44.087` 外部守护基线为 `shade=0 raw=0 ins=0 sb=1 top=1`，App `13:06:44.920` 再次进入游戏时未重置该 host 基线；`13:07:18.348` 宿主 `W2000/W2040 shown=1`、`shade=0→1`，App 仅记录 `Card shade=0→1 ... sb=1 top=1→1`，没有 `Top/SbP/GuardPull/RootPeek`，`13:07:18.462 external=0`，`13:07:19.396 Guard exit pkg=bitpit.launcher`。结论：单纯依赖 `topPulled()` 的 false→true 会被常驻/陈旧 `sbVis=1` 卡住，无法响应守护期间新的 `shade` 展开；但 13:07 样本在面板展开前已有 launcher miss、方向切回竖屏和 external=0，不是完全稳定的横屏游戏内下拉样本。候选修改（未获确认前不动代码）：①守护期间把 `shade/ty2040` 新展开作为独立触发沿，不要求 `topPulled()` 同时翻 false→true；②host/App 守护重入时以当前 `shade/raw/ins/sb/几何状态` 重建边沿基线，进守护前已展开的面板不补 arm，只响应收起后的下一次新展开；③评估 `com.flyme.systemuitools` 与面板手势期间的短暂前台误判保持，避免刚 arm 就退出守护；④若要覆盖“第一下只唤出状态栏、ty2040 未展开”的手势，需要补状态栏 alpha/translation/shadeFraction 或手势源，不能只凭周期 `sbVis` 电平。

## §19.502（dev-1336）下拉几何与守护重入基线只读取证

- 用户在 13:09 结论后的下一步选项中选择“先出只读取证版”。本版只增强诊断，不改变 `topPulled()`、`shadeExpanded()`、`onSbProbeVisible()`、`onCardRow()` 触发回调、rootPeek arm/coalesce/expire、GameGuard 前台保持/退出、宿主花角标或音乐重开规则。
- 拟改条目：
  1. `LiveCardProbe` 在既有 `W2000/W2040` 原始窗诊断中追加 `translationY`（必要时同时保留屏幕坐标与 alpha），并生成两条截断的紧凑几何摘要 `g2000/g2040`，随 `role=row` 通道只读上报；不把几何量接入 `sb/shade/top` 判定。
  2. `CapsuleClockProvider` 的 `role=row` 分支读取 `g2000/g2040` 并转给 `LiveReserve`；`LiveReserve.pullBaselineText()` 在末尾追加最近一次几何摘要与几何数据年龄，供 `GuardBase` 区分“窗仍 VISIBLE 但在屏外/透明/位移中”和真实展开。
  3. `GameGuard` 只新增只读 `appGameActive()`；`IslandOverlayService` 在 App 自判游戏状态由 false→true、但整体守护此前已被 host/external 压住（因此不产生原有守护进入边沿和 `GuardBase`）时，补写一条 `GuardBase src=app-reeval`。该日志不改变 `setExternal()`、`evaluateAppGame()` 或任何收起/恢复动作。
  4. `BuildTag.DIAG_BUILD=dev-1336`；建立 `回溯点 dev-1336/`，构建后记录 APK SHA256、正式签名证书与 DEX 版本字符串校验。
- 验收样本要求：安装后在稳定横屏游戏内做一次“第一下只拉出状态栏/停顿、再继续拉出通知面板、再收起”的完整手势，期间不主动切桌面；若 `com.flyme.systemuitools` 仍导致守护退出，本版只记录其与几何事件的时间关系，不做忽略或 hold 修改。
- 明确未做：不实施 shade 独立触发沿、不重置/抑制陈旧 `sb` 基线、不延长 systemuitools/launcher 退出保持、不改花角标和音乐强制重开；未获 Git 写指令不 commit/tag/push。
- 构建记录：dev-1336 已离线 `assembleRelease` 成功，zipalign 后使用正式 island 证书 v2/v3 签名；证书 DN/SHA-256 与正式版一致。APK 为 `气泡胶囊 1.06.18 dev-1336.apk`，大小 `1,952,988` 字节，SHA256 `6413e77e0b547aefb6a5b0eda2d5fac4ff28ec3efc2711f040401aa9c61cec37`，`classes.dex` 已确认包含 `dev-1336`。改前文件与 `sha256.txt` 存于 `回溯点 dev-1336/`，改后哈希为 `after-sha256.txt`、APK 哈希为 `apk-sha256.txt`。

## §19.503（只读取证）dev-1336 13:21 横屏 QQ飞车下拉样本结论

- 13:21:57 dev-1336 回传（截图 13:21:28 游戏内仅状态栏临显、随后 13:21 横屏通知中心展开）：本包在 13:20:58.039 `GuardBase src=host` 与 13:20:58.964 `GuardBase src=app-reeval` 均记录 `shade=0 raw=0 ins=0 sb=1 top=1`，`g2000=[1080x84@0,0 a=1.00 ty=0]`、`g2040=[1080x2400@0,0 a=1.00 ty=0]`；游戏转横屏后宿主 `13:20:58.765 W2000 2400x84@0,0 shown=1 vis=0 a=1.00 ty=0`，整个游戏期间 `W2000` 未见 `shown`/`a`/`ty` 变化。几何摘要与旧 `sb` 电平都无法区分“沉浸隐藏状态栏”和“下拉临显状态栏”：13:21:28 截图为仅状态栏可见，13:21:34.258 App 重入基线 `g2000=[2400x84@0,0 a=1.00 ty=0]` 仍完全相同，故 `sb=1` 常驻并非瞬态，要求 `topPulled()` 翻 false→true 的判定在游戏内永不触发。
- 13:21 游戏内多次真实面板展开均无 Top/SbP/GuardPull/RootPeek：宿主 `13:21:29.886 Tick 2040=0→1`、`13:21:34.500/38.788/42.960 Scan shade=0→1`、`13:21:40.919/50.577 Tick 2040=0→1`，对应 App `13:21:29.890/34.603/38.844/42.977 Card shade=0→1 ... sb=1 top=1→1`，无一条形成边沿。
- 本次唯一 rootPeek arm 是心跳新鲜度过期造成的假边沿：宿主在 `13:21:46.418` 推 `shade=false` 后直到 `13:21:50.577` 才再次推（间隔 4.16s），App `13:21:51.204 SbP src=row vis=1→1 shade=0 ins=0 top=0→1`，说明 `sbProbeShown` 仍为 true 但 `sbProbeAt` 超过 2.5s 新鲜期使 `topPulled()` 暂时为 0，随后一次心跳续命又假翻 1；`13:21:51.294 GuardPull pulled=1 guard=1 → armRootPeek(5000ms)`，宿主 `13:21:51.315 Carrier 刷新 root守护下拉临时唤出`。该假沿发生在 `13:21:51.074 W2000/W2040 切回 1080 宽`、`13:21:51.226 Guard miss bitpit.launcher`、`13:21:51.265 external=0` 附近，不能作为“游戏内下拉有效”的证据。
- 下拉/面板手势导致守护前台误判：`13:21:31.244 Guard miss pkg=com.flyme.systemuitools cls=RelativeLayout hold=1600ms`，`13:21:33.255 Guard exit pkg=com.flyme.systemuitools`；`13:21:34.258` App 重新进入游戏并成功留下 `GuardBase src=app-reeval`；`13:21:45.045 Guard miss pkg=com.flyme.systemuiex`（此前伴随多次面板开合，14:09 后回游戏）。下拉面板的系统 UI 进程成为无障碍前台时 1.6s 保持会退出守护，即使 rootPeek 假沿也只剩约 2 秒有效。
- dev-1336 几何摘要自身缺陷：`geo` 未带 `shown` 字段，`g2040=[2400x1080@0,0 a=1.00 ty=0]` 在 `shade=0`（窗隐藏）时仍保留上一轮横屏几何，单独看易误判“窗在屏”；下一版若保留几何字段须带 `s=0/1`（或明确只在 `shade=1` 时采信）。
- 宿主花环：`13:21:53.311 HostCmd 注入展 b=16`、`13:21:53.730/53.736 Injected 消息展示 b=16 peek=true`、`13:21:56.886 peek=false`，该花在 `13:21:53.262 Guard exit pkg=io.github.wangyuan15.bubblecapsule` 之后，属退出守护恢复队列（b=16）叠加仍有效的 rootPeek，不是游戏内有效下拉唤出。
- 待用户确认的候选改动（未实施）：①守护判定改以“守护期间 `shade/ty2040` 新出现的 false→true 边沿”为独立触发，不再依赖 `topPulled()` 翻沿；②消除 sb 心跳过期造成的假 `Top→1`（边沿只认真实 vis 翻转，或新鲜度只影响当前放行不反向产生边沿）；③评估把 `com.flyme.systemuitools`、`com.flyme.systemuiex` 等面板容器前台视为系统面板临时覆盖，不立即扣 1.6s 游戏退出保持；④如需覆盖“仅状态栏临显”的第一段手势，需要另行取证 Surface/状态栏 content 可见性或真实下拉进度，当前 root W2000 电平与几何均无区分度。

## §19.504（dev-1337）状态栏内容/Surface/面板几何只读取证

- 用户在 §19.503 后选择“再出取证版”：本版只增强诊断，不改变 `topPulled()`、`shadeExpanded()`、`onSbProbeVisible()`、`onCardRow()`、rootPeek、守护前台/退出、花角标或音乐重开逻辑。
- 拟改条目：
  1. `LiveCardProbe` 的 `g2000/g2040` 几何摘要补 `s=0/1`（`isShown`），修正隐藏窗仍显示旧尺寸导致误读的问题。
  2. `LiveCardProbe` 扫描 `ty2000` 子树，找 `status_bar_contents` 与 `status_bar`/`PhoneStatusBarView`，记录链式有效 alpha（从节点到窗口根的 alpha 乘积）、链式 translationY 之和、`isShown`、高度，输出 `sbC=[C[...] B[...]]`；仅写入 `W2000` 只读日志并随 `row` 通道透传给 App，追加到 `GuardBase` 的 `pullBaselineText()`；不参与判定。
  3. `ShadeGlassSkin` 既有 `SurfaceControl.Transaction.setAlpha` 只读 hook 记录名称含 `status` 的 Surface 最近 alpha（按 Surface 短名去重），由 `LiveCardProbe` 在 `W2000` 日志中追加 `surf=[...]`；不改面板 `notification_panel` 既有逻辑。
  4. `LiveCardProbe` 扫描 `ty2040` 子树时记录 `MzQSContainerImpl` 的 `translationY/alpha/height` 为 `qs[...]`，加入 `W2040` 只读日志，用于区分“仅状态栏临显”的小幅拉动与完整通知中心展开。
  5. `LiveReserve.onSbProbeVisible` 的 `SbP` 日志追加 `gap=<距上次 sb 探针更新的毫秒>`，确认 `vis=1→1 top=0→1` 是否为 2.5s 新鲜度过期造成；不改变新鲜度阈值或边沿逻辑。
  6. `BuildTag.DIAG_BUILD=dev-1337`；建立 `回溯点 dev-1337/`，构建后记录 APK SHA256、正式证书校验与 DEX 版本字符串。
- 明确未做：不实施 shade 独立触发沿、不重置/抑制陈旧 sb 基线、不改 systemuitools/launcher 退出保持、不改花角标或音乐重开、不改 `notification_panel` 尾段 alpha 接管；未获 Git 写指令不 commit/tag/push。
- 构建记录：dev-1337 已离线 `assembleRelease` 成功（首次编译因 `chainAlpha/chainTy` 的 `var p` 智能转换报错，改为 `cur: View?` + 局部 `val c` 后通过），zipalign 后使用正式 island 证书 v2/v3 签名；证书 DN/SHA-256 与正式版一致。APK 为 `气泡胶囊 1.06.18 dev-1337.apk`，大小 `1,952,988` 字节，SHA256 `12ab32397b9c1feea95b8c535c9bc41320670b7689d8709c46ec0aae0f5a4aa4`，`classes.dex` 已确认包含 `dev-1337`；CDN `https://aka.doubaocdn.com/s/bYis9oQTET`。改前文件与 `sha256.txt` 存于 `回溯点 dev-1337/`，改后哈希为 `after-sha256.txt`、APK 哈希为 `apk-sha256.txt`。

## §19.505（只读取证结论）dev-1337 13:33 横屏 QQ飞车样本

- 13:32:42 首次进游戏与 13:33:12 退出后重入，`GuardBase src=host/app/app-reeval` 均为 `shade=0 raw=0 ins=0 sb=1 top=1`；新增字段稳定为 `g2000=[2400x84@0,0 s=1 a=1.00 ty=0]`、`sbC=[B[sh=1 a=1.00 ty=0 h=84]C[sh=1 a=1.00 ty=0 h=84]]`，`surf=[...StatusBar...=1.00@<age>]` 的 age 只增长、alpha 不变化。结论：该 Flyme 游戏场景下状态栏内容链与 StatusBar Surface 并不能区分“沉浸隐藏/仅状态栏临显”，截图中顶部时间电量更像游戏内常驻状态栏/游戏栏，而不是一次可被 View alpha、translationY 或 Surface alpha 捕获的瞬态。
- 13:33:14.918、15.855、20.614、27.649 等多次顶部下拉展开，App 均收到 `Card shade=0→1`，但因 `sb=1 top=1` 而全部是 `top=1→1`，没有 `Top→1`、`GuardPull` 或 `RootPeek`；宿主对应 `W2040 shown/vis` 翻转与 `qs=[...]` 位移（如 `y=60/53/42`）时间一致。用户随后明确：这些操作是“展开了几次状态栏，不是通知中心”。因此当前 `shade/ty2040` 信号只能定义为“系统顶部下拉窗/状态栏展开面（可能是首拉状态区、控制中心或 QS 容器）”，不能在规格和判定中直接表述为“通知中心已展开”；但它是比常驻 `sb` 电平更真实的下拉手势沿，是否用于 rootPeek 需按用户确认的产品口径决定。
- 13:33 样本未复现 dev-1336 的 `SbP vis=1→1 top=0→1` 心跳过期假沿（本时段 row 心跳较连续）；但代码路径仍在：`onSbProbeVisible()` 每次刷新 `sbProbeAt` 后用 `topPulled()` 前后差值触发 `onTopPulledFlip()`，2.5s 新鲜度过期再续命时可产生非真实 vis 翻转的上升沿。
- 前台误判仍分两类：13:32:50.126 `Guard miss pkg=com.flyme.systemuitools ... hold=1600ms` → 13:32:51.385 `external=0` → 13:32:52.137 `Guard exit`；13:33:25.667 `Guard miss pkg=bitpit.launcher` → 13:33:27.675 `Guard exit`，后者伴随横竖屏几何切回 `1080x2400`、`qs h=583→802` 与 13:33:28 宿主重新加花，更像真实回桌面/转屏，不能与 systemuitools 面板覆盖合并忽略。
- 待确认的 dev-1338 拟改条目（未获同意前不动代码）：
  1. 守护期新增独立的“顶部下拉展开沿”：仅在 `GameGuard.isSuppressed()` 且 `shade/ty2040` 相对守护基线 false→true 时 arm rootPeek；这里的 shade 指系统顶部下拉窗/状态栏展开面，不要求出现通知列表，也不等同完整通知中心。与既有 `topPulled()` 上升沿 coalesce，同一轮展开不重复 arm。守护进入/重入时以当前 shade 重建基线，进守护前已展开的下拉面不补 arm，收起后才接受下一次新沿。若用户口径是“只有完整通知中心/QS 才 arm，首拉状态栏不 arm”，则本项需先增加阶段分类后再实施，不能直接用 ty2040 沿。
  2. 消除“新鲜度过期后续命”的伪 Top 沿：`sbProbeShown` 电平刷新本身不产生 `topPulled()` 上升沿，上升沿必须来自 `sb/ins/shade` 的真实状态翻转或专门的 shade 展开沿；该项会同时影响普通花窗 PullWin，需用户明确是否按全局口径修改，或仅在 GuardPull/rootPeek 订阅侧过滤。
  3. 面板系统进程保持仅按“面板覆盖”收窄：当 `shade=1`、`W2040` 可见或 rootPeek 有效时，`com.flyme.systemuitools`/`com.flyme.systemuiex`（必要时含主 SystemUI 面板容器）不启动/暂停 1600ms 退出计时，面板收起并恢复非游戏前台后再计时；不把 `bitpit.launcher` 纳入无条件忽略，避免真实回桌面后仍赖在守护态。
  4. `sbC/surf/qs/g2000.s` 诊断字段保留一版用于验证上述修改；若需要区分“仅状态栏图标临显 / 首拉状态展开面 / 控制中心-QS / 通知中心”，下一取证版再只读补充通知列表容器、QS 容器的可见性、高度、alpha 与下拉进度，不参与本版触发。当前样本中 ty2000 与 sbC/surf 恒定，无法识别“仅图标临显”的第一下；若用户所说“展开状态栏”指没有任何展开面、仅图标短暂出现，则需另找 WindowInsets/系统栏状态或手势来源。
- 明确未做：未实施上述判定修改，未改 `topPulled()` 阈值、rootPeek 时长、花角标/音乐重开；未获 Git 写指令不 commit/tag/push。
- 用户口径（2026-12-31 13:33 样本后）：首拉状态栏/控制中心、继续展开的完整通知/QS 面板、以及“仅状态栏图标临显”三个阶段都应能在游戏守护中显示胶囊盒；但不能再出现陈旧 sb 心跳续命导致的误判。由于第三阶段在现有 `ty2000/isShown/sbC/surf/WindowInsets` 字段中无可靠上升沿，不能直接把常驻 `sb=1` 或新鲜度恢复当作手势；拟分两步：
  1. dev-1338 先接通已被真机验证的“系统顶部下拉窗真实翻转沿”（`ty2040/shade` false→true，含首拉展开面与后续完整面板），守护进入/重入重建基线；同时在守护订阅侧过滤“同一 sb 电平仅因 2.5s 新鲜度过期再续命”的伪 GuardPull，普通花窗 PullWin 口径本版先不动。面板系统进程保持仅在 shade/W2040/rootPeek 有效期间收窄，不忽略 launcher。
  2. dev-1338 对第三阶段只新增可靠来源只读取证：优先 hook/记录 SystemUI `CommandQueue.showTransient(displayId,types)`/`abortTransient(...)`（若 Flyme 方法签名不同则按运行时方法名匹配并记录命中类），并继续记录面板展开进度；真机确认 `statusBars` transient 上升沿与用户顶边下拉一一对应、且无其他噪声后，dev-1339 再把它作为守护 rootPeek 触发源。未验证前不拿该信号直接 arm，避免为了覆盖第三阶段重新引入误触。

## §19.506（dev-1338）守护下拉真实沿、伪心跳过滤、面板前台保持与 transient 取证

- 用户在 §19.505 口径确认后回复“开始”。本版只改游戏/视频守护期间的 rootPeek 触发与面板系统进程退出保持，不改普通花窗 PullWin、rootPeek 时长、花角标、音乐重开或任何玻璃绘制规则。
- 拟改与落地条目：
  1. `LiveReserve` 新增 ty2040/shade **原始电平**翻转回调 `onShadeRawChanged(open)` 与 `isShadeRawOpen()`；不经过 2.5s 新鲜期，避免心跳过期影响真实 false→true。`IslandOverlayService` 在 `GameGuard.isSuppressed()` 期间只响应“收起后重新展开”的沿并调用既有 `armGuardRootPeek("shade-edge")`；同一轮展开由既有 rootPeek coalesce 去重。守护进入、App 重入游戏补基线、host external 进入时均把当前原始 shade 作为基线：进守护前已展开则必须先收到收起，再接受下一次展开。
  2. `LiveReserve.onSbProbeVisible()` 识别“`sb=true` 电平未变、仅因 2.5s 新鲜度过期后同值心跳续命导致 `topPulled()` 假上升”，并把 `onTopPulledChanged` 回调扩展为 `(pulled, staleSbHeartbeatRise)`；`IslandOverlayService` 在守护 arm 分支忽略该次上升并记录 `GuardPull ignore=stale-sb-heartbeat`。普通 `onTopPulledFlip()`、PullWin 待展与 DockBus 避让仍按原逻辑执行，本版不做全局口径修改。
  3. `GameGuard.evaluateAppGame()` 新增面板覆盖延迟退出参数；仅当非游戏前台为 `com.flyme.systemuitools`、`com.flyme.systemuiex`、`com.flyme.systemui` 或 `com.android.systemui`，且当前 `rootPeekActive()`、原始 shade 展开或收起后 1.8s 动画宽限内时，清零 1600ms 退出计时并记录 `Guard hold-panel`。`bitpit.launcher` 等桌面/真实应用不纳入忽略；shade/peek 结束后仍按原 EXIT_HOLD_MS 退出。
  4. `LiveCardProbe` 在 SystemUI 进程只读 hook `com.android.systemui.statusbar.CommandQueue` 的 `showTransient`/`abortTransient`，输出 `Host/Transient`（display、types、是否含 statusBars 掩码）；找不到类/方法或参数形态不同只记录 hook 数与原始参数，不影响原有探针。该信号本版不参与 arm。
  5. `BuildTag.DIAG_BUILD=dev-1338`；建立 `回溯点 dev-1338/`，构建后记录 APK SHA256、正式证书与 DEX 字符串。
- 明确未做：不直接用 `showTransient` arm；不把 launcher 加入忽略名单；不修改 `topPulled()` 新鲜期阈值、`shadeExpanded()`、普通 PullWin、rootPeek 5s 时长和花生命周期；未获 Git 写指令不 commit/tag/push。
- 构建记录：dev-1338 已离线 `assembleRelease` 成功，zipalign 后使用正式 island 证书 v2/v3 签名；证书 DN/SHA-256 与正式版一致。APK 为 `气泡胶囊 1.06.18 dev-1338.apk`，大小 `1,957,084` 字节，SHA256 `37aea763e81b7d2c8a4885c7ed922bd05e1fa5a2ffa8c911f91ace497daa921c`，`classes.dex` 已确认包含 `dev-1338`；CDN `https://aka.doubaocdn.com/s/UYEQKYxfWd`。改前文件与 `sha256.txt` 存于 `回溯点 dev-1338/`，改后哈希为 `after-sha256.txt`、APK 哈希为 `apk-sha256.txt`。

## §19.507（dev-1338 13:58 样本结论）完整面板沿与面板前台保持生效，轻拉状态栏仍只取证

- 用户反馈“还是不能识别轻拉状态栏”，并附 13:58:45 截图（横屏 QQ飞车登录页，顶部状态栏临显：时间 13:58、电量 30）。
- 全包时间线：
  - 13:58:07.503 `GuardArmBase src=host-enter canArm=1 raw=0`；13:58:08.620 `Guard enter` + `GuardArmBase src=app-reeval canArm=1 raw=0`。
  - 13:58:24.826、13:58:30.515 两次 `Card shade=0→1` 后均 `GuardPull src=shade-edge → armRootPeek`，`RootPeek arm src=shade-edge 5000ms`；对应完整通知面板下拉已能触发（dev-1338 主目标生效）。
  - 13:58:25.452、13:58:26.466 `Guard hold-panel pkg=com.flyme.systemuitools cls=RelativeLayout shade/peek active`，本次未再因 systemuitools 退出守护；13:58:49.645 `Guard miss pkg=bitpit.launcher`、13:58:51.657 `Guard exit` 发生在转回竖屏（13:58:50.852 `W2000/W2040` 变 `1080x2400`）并重新出现竖屏面板/桌面期间，属真实离开游戏，launcher 不应忽略。
  - 轻拉状态栏：全包仅 2 条 `Host/Transient show d=0 types=0x3 sb=1`（13:58:41.018、13:58:44.601），与 13:58:45 截图对应；期间无任何 `Card shade=0→1`（轻拉没有展开 ty2040），也没有 `GuardPull`/`RootPeek`。即 transients 信号干净（无额外噪声），但按 §19.506 约定 dev-1338 只记录、不 arm，所以轻拉仍不会唤出胶囊盒；13:58:30 的 rootPeek 已于 13:58:35.640 到期，13:58:41 时不在短暂展示窗内。
- 结论：`CommandQueue.showTransient(displayId, types)` 中 `types=0x3`（statusBars|navigationBars，含 statusBars）可作为“轻拉/唤出状态栏”的可靠沿，与用户顶边下拉一一对应；当前样本无 abort 日志、无其他 transient 噪声。
- dev-1339 拟改条目（待用户确认后再动代码）：
  1. `LiveCardProbe.logTransient()` 在 `show` 且含 `statusBars` 时递增 `transientSbSeq` 并记录 `transientSbAt`，随后在 `mainHandler.post` 中立即 `pushRow()`；`pushRow()` 的 `role=row` Bundle 增加 `trSeq`（long）与 `trTypes`（int）；`Host/Transient` 原有日志保留。
  2. `CapsuleClockProvider` 的 `role=row` 分支读取 `trSeq`，递增时调用 `LiveReserve.onTransientStatusBar(source)`；只在主 SystemUI 的 row 通道接收（沿用 dev-1334 来源约束）。
  3. `LiveReserve` 记录 `transientSbSeq/At`，`onTransientStatusBar()` 仅对守护 rootPeek 暴露一次性沿（不比 `topPulled()` 电平）：每次 `showTransient(statusBars)` 视为一次新的下拉手势，不要求先有 shade 收起，也不受 `guardShadeCanArm` 限制；但只在 `GameGuard.isSuppressed()` 且 `GameGuard.appGameActive()` 时由 `IslandOverlayService` 调 `armGuardRootPeek("transient")`，与 shade-edge 共用现有 rootPeek coalesce（已有 peek 不续期）。
  4. 防抖：同一 `trSeq` 只触发一次；相邻 `showTransient(statusBars)` 间隔 <300ms 合并为一次；非横屏/非守护时只记诊断日志不 arm。
  5. 本版仍不改 `topPulled()` 新鲜期、普通 PullWin、rootPeek 时长、花角标/音乐重开、launcher 退出规则；`BuildTag.DIAG_BUILD=dev-1339`，建 `回溯点 dev-1339/`。
- 明确未做：未接线 transient、未改任何判定代码；未获 Git 写指令不 commit/tag/push。

## §19.508（dev-1339）轻拉状态栏 transient 接入守护 rootPeek

- 用户在 §19.507 拟改条目后回复“确认”。按 §19.507 第 1～5 条落地：只把主 SystemUI 的 `showTransient(statusBars)` 作为守护 rootPeek 的第三个触发源（与 top-edge、shade-edge 并列），不改普通花窗 PullWin、`topPulled()` 新鲜期、rootPeek 时长、launcher 退出规则、花角标/音乐重开。
- 落地细节：
  1. `LiveCardProbe` 新增 `transientSbSeq/transientLastPushAt`；`logTransient` 在 `show`、`hasStatusBar`、`displayId=="0"` 且距上次计数 ≥300ms 时递增 `transientSbSeq`，`mainHandler.post` 立即 `pushRow()`；`pushRow()` Bundle 增加 `trSeq`（long）。
  2. `CapsuleClockProvider` `role=row` 分支读 `trSeq`，`>0` 时 `main.post { LiveReserve.onTransientStatusBar(trSeq) }`；不写入 `sbVis/shadeVis/topPulled` 任何电平。
  3. `LiveReserve` 记录 `transientSbLastSeq/At`，仅当 `seq > last` 时记 `App/TransientEdge` 并回调 `onTransientStatusBarEdge(seq)`；不要求前序 shade 收起。
  4. `IslandOverlayService` 订阅 `onTransientStatusBarEdge`：仅当 `GameGuard.isSuppressed()`、`GameGuard.appGameActive()`、横屏时，记 `GuardPull src=transient-edge seq=...` 并调 `armGuardRootPeek("transient-edge")`（与既有 top-edge/shade-edge 共用 rootPeek coalesce，已有 peek 不续期）；不满足时只保留 TransientEdge 诊断，不 arm；销毁时清空回调。
  5. `BuildTag.DIAG_BUILD=dev-1339`；建 `回溯点 dev-1339/`，构建后记录 APK SHA256、正式证书校验与 DEX 版本字符串。
- 明确未做：不修改 `isSuppressed()`/`evaluateAppGame()` 退出保持、`guardShadeCanArm` 基线规则（transient 不依赖它）、rootPeek 5000ms 与 coalesce 语义；未获 Git 写指令不 commit/tag/push。
- 构建记录：dev-1339 已离线 `assembleRelease` 成功，zipalign 后使用正式 island 证书 v2/v3 签名；证书 DN/SHA-256 与正式版一致。APK 为 `气泡胶囊 1.06.18 dev-1339.apk`，大小 `1,957,084` 字节，SHA256 `fc787b122e013bbbdcb056c30574b0e9321853a7db73f8ed0e9d534cb085b9ab`，`classes.dex` 已确认包含 `dev-1339`；CDN `https://aka.doubaocdn.com/s/lHVQ4Np8Dv`。改前文件与 `sha256.txt` 存于 `回溯点 dev-1339/`，改后哈希为 `after-sha256.txt`、APK 哈希为 `apk-sha256.txt`。

## §19.509（只读取证）dev-1339 14:14 竖屏全屏样本：transient 已到 App，被横屏门拦截

- 用户附 14:14 竖屏全屏游戏截图并明确：“竖屏全屏下拉临时状态栏也需要显示”。
- 14:06:50～14:14:01 共 7 个新序号 `TransientEdge seq=7..13`，均为 `top=1 shadeRaw=0 guard=1`；`TransientGate` 全部为 `guard=1 appGame=1 land=0 priv=true`，因此 dev-1339 按 §19.508 第 4 条的横屏条件未 arm。宿主 `showTransient(statusBars)` → `trSeq` → Provider → `LiveReserve` 链路在竖屏同样有效，问题只在 App 侧额外门控。
- 对照：14:13:49.876 竖屏完整面板 `Card shade=0→1` 后 `GuardPull src=shade-edge → armRootPeek` 成功；既有 `top-edge/shade-edge` 路径只要求 `GameGuard.isSuppressed()`，没有 `land/appGameActive` 附加条件。因此竖屏完整面板本就可触发，只有 dev-1339 新增的 transient 路径被 `land=0` 与 `appGameActive` 双条件收窄。
- 14:14:04.939 `Guard miss bitpit.launcher`、14:14:06.459 `external=0`、14:14:06.940 `Guard exit` 为之后回桌面，与本次下拉门控无关。
- dev-1340 拟改条目（待确认后实施）：
  1. `IslandOverlayService` 的 `onTransientStatusBarEdge` 与既有 `shade-edge/top-edge` 对齐：只要 `GameGuard.isSuppressed()` 且 `privilegedPullAvailable()` 即允许 `armGuardRootPeek("transient-edge")`；移除 `land` 与 `appGameActive` 的 arm 硬门，`TransientGate` 日志继续保留 `guard/appGame/land/priv` 字段用于区分来源。
  2. 保留宿主侧主屏 `d=0`、`statusBars` 掩码、300ms 合并、`trSeq` 去重和“不写 sb/top 电平”的口径；不扩大到非守护场景。
  3. 不改 `topPulled()`、普通 PullWin、rootPeek 5s/coalesce、面板前台保持、launcher 退出、花角标/音乐重开；`BuildTag.DIAG_BUILD=dev-1340`，建 `回溯点 dev-1340/`。
- 备选口径：若只希望覆盖“App 自判游戏”的竖屏全屏、不覆盖 host/external/视频守护，则保留 `appGameActive`、仅移除 `land`；需用户明确选择。未确认前不改代码，未获 Git 指令不 commit/tag/push。
- 用户进一步明确（2026-12-31 14:14 后）：“只要是全屏没有状态栏状态下，下拉临时状态栏都需要显示胶囊盒”。技术约束：当前 `sbC/surf/ty2000` 在游戏内恒为可见，不能可靠给出“状态栏已隐藏”布尔；`WindowInsets` 探针当前未作为常驻源运行。系统 `CommandQueue.showTransient(statusBars)` 的语义本身就是“系统栏被隐藏时临时唤出”，普通桌面/非沉浸下拉走 shade 展开沿而非该回调，因此拟以该一次性回调作为“沉浸全屏首拉”信号，不新增不可靠的状态栏电平猜测。
- dev-1340 作用域已经用户确认采用方案 1（2026-12-31 14:19）：移除 `land/appGameActive` arm 硬门，只要 `GameGuard.isSuppressed()`（含 App 游戏/视频、host external、local）且 `privilegedPullAvailable()`，transient 沿即 arm；非守护时胶囊盒按既有正常可见性显示，不额外制造 rootPeek 状态。`TransientGate` 日志继续保留 `guard/appGame/land/priv` 诊断字段。不采用“所有非守护沉浸应用也强制 arm”的最宽方案。

## §19.510 dev-1340 实施记录：守护态轻拉临时状态栏不再限横竖屏

- 触发源不变：宿主 `LiveCardProbe` hook 主屏 `CommandQueue.showTransient(statusBars)`，300ms 合并并递增 `trSeq`；经 `role=row` Bundle、`CapsuleClockProvider` 到 `LiveReserve.onTransientStatusBarEdge`。
- `IslandOverlayService` 回调门控由 `guard && appGame && land && priv` 改为 `guard && priv`；`appGame/land` 仅写入 `App/TransientGate` 供诊断。arm 仍走 `armGuardRootPeek("transient-edge")`，复用 5000ms、已有 peek coalesce、宿主 `IslandBridge.guardPeek` 与 `FlowerCarrier.refresh`，不改 rootPeek 时长和自动消息规则。
- 无 root/Shizuku 时只记录“守护中轻拉状态栏：root/Shizuku 不可用，花保持隐藏”，不改变普通 PullWin/DockBus。
- 版本：`BuildTag.DIAG_BUILD=dev-1340`；改前文件与规格备份至 `回溯点 dev-1340/`。未获 Git 指令不 commit/tag/push。
- 构建记录：dev-1340 已离线 `assembleRelease` 成功，zipalign 后使用正式 island 证书 v2/v3 签名；证书 DN/SHA-256 与正式版一致。APK 为 `气泡胶囊 1.06.18 dev-1340.apk`，大小 `1,957,084` 字节，SHA256 `8e7255dd0eb3f722a7048256cf4e72e259823bac15ea1f00bfdeba90c0e97506`，`classes.dex` 已确认包含 `dev-1340`；CDN `https://aka.doubaocdn.com/s/9dwkQ9anHu`。

## §19.511 dev-1340 回滚至 dev-1339（横屏轻拉临时状态栏回归）

- 用户反馈 dev-1340 “又把横屏临时状态栏修没了”，要求回溯到上一个版本。已按 `回溯点 dev-1340/BuildTag.kt`、`IslandOverlayService.kt` 原样恢复；恢复后 `BuildTag.kt` SHA256 `0165b356...`、`IslandOverlayService.kt` SHA256 `88efd55c4a40e76b3c6c83b9cc553bf2ae9334bd72c41c3260416fb1cfe23891`，与 dev-1339 改后哈希一致；源码树不再保留 dev-1340 的 transient 门控改动。
- `14:49:02 dev-1340` 诊断定位回归根因：`14:48:28.863 Host/Transient show d=0 types=0x3 sb=1`、`14:48:28.879 Host/TransientEdge push seq=8`，但 App 侧没有对应 `App/TransientEdge seq=8` / `TransientGate`。`LiveReserve.onTransientStatusBar` 当前用 `seq <= transientSbLastSeq` 去重；宿主进程重启后 `transientSbSeq` 从 0 重新递增，而 App 侧 `transientSbLastSeq` 仍停在之前的 14，新序号 8 被当成旧序号丢弃。该去重键跨宿主进程重启失效，与横竖屏门控无关，故 dev-1340 放宽门控也不能在宿主重启后生效。
- 待确认的修复口径（后续 dev-1341）：transient 序号按“宿主进程代次”区分，例如宿主启动时生成 `trGen`（随机/开机时间）随 `trSeq` 一起上报，App 侧按 `(gen, seq)` 去重并在 `gen` 变化时重置 `transientSbLastSeq`；或主机重启时清空 App 跟踪状态。未确认前不改代码，当前保持 dev-1339 状态。
- dev-1339 成品 APK 保留未动：`气泡胶囊 1.06.18 dev-1339.apk`，SHA256 `fc787b122e013bbbdcb056c30574b0e9321853a7db73f8ed0e9d534cb085b9ab`。未获 Git 指令不 commit/tag/push。

## §19.512 dev-1341：transient 序号按宿主进程代次去重 + 恢复守护态轻拉口径

- 用户确认按 §19.511 方案实施 dev-1341。
- 宿主 `LiveCardProbe` 新增 `transientSbGen`（`pid<<32 | elapsedRealtime低32位`，宿主进程内恒定）；`pushRow()` 每次随 `trSeq` 一起下发 `trGen`，`Host/TransientEdge` 日志补 `gen=`。
- `CapsuleClockProvider` row 分支读取 `trGen`（缺省 0，兼容旧宿主），转 `LiveReserve.onTransientStatusBar(gen, seq)`。
- `LiveReserve` 记录 `transientSbLastGen`：gen 非 0 且与上次不同时先把 `transientSbLastSeq` 清零，再按 `seq > transientSbLastSeq` 去重；`App/TransientEdge` 日志同时记录 `gen` 与 `seq`，回调仍传 seq。
- 恢复 dev-1340 的 transient 门控：`guard && priv` 即可 `armGuardRootPeek("transient-edge")`，移除 `land/appGameActive` 硬门；`TransientGate` 继续保留 `guard/appGame/land/priv/allow` 诊断字段。不改 shade/top、普通 PullWin、15s/5s rootPeek、coalesce、launcher 退出、花生命周期及材质规则。
- 版本：`BuildTag.DIAG_BUILD=dev-1341`；改前文件与规格备份至 `回溯点 dev-1341/`。未获 Git 指令不 commit/tag/push。
- 构建记录：dev-1341 已离线 `assembleRelease` 成功，zipalign 后使用正式 island 证书 v2/v3 签名；证书 DN/SHA-256 与正式版一致。APK 为 `气泡胶囊 1.06.18 dev-1341.apk`，大小 `1,957,084` 字节，SHA256 `6e10d9ebeaaefb3ceaa16619dc57c2fbd95da130c8cb90d27f124afc08986d3a`，`classes.dex` 已确认包含 `dev-1341`；CDN `https://aka.doubaocdn.com/s/c3D1W7UT2d`。

## §19.513 dev-1342：精简诊断瘦身

- 用户要求“精简诊断”。仅调整精简模式（`IslandPrefs.diagBrief=true`）的导出与展示，不改完整诊断、不改变任何行为/判定/唤醒规则。
- `formatExport`：精简模式不再在文件头前置 `通知/QS玻璃完整快照=...`（该行可达 26KB）；完整诊断保留。
- 精简正文的 `通知/QS玻璃：` 摘要行截断为前 300 字 + `…`，避免单行 8KB；完整诊断仍看完整内容。
- 精简正文 `下拉探环A（App）` 由最近 120 条改为最近 36 条；`下拉探环H（宿主）` 由宿主回传的 120 条裁为最后 36 条（新增 `tailDiagEntries`，按 `] [` 切条，不改变 PullDiag 环形缓冲与完整诊断输出）。
- 精简正文 `状态栏原始（本轮）` 超过 500 字只留前 500 字 + `…`。
- 其余守护/瞬态 `Transient*`、`GuardPull`、`RootPeek`、`GuardBase`、`最近链路` 等诊断字段全部保留。
- 版本：`BuildTag.DIAG_BUILD=dev-1342`；改前文件与规格备份至 `回溯点 dev-1342/`。未获 Git 指令不 commit/tag/push。

> **dev-1359（§19.530）口径修正**：本节「`drawPill` 去掉图标环绘制」只对 `badge=0` 成立。用户 2027-01-01 明确「有消息时，唱片盒或者音乐盒上面都需要叠加顺时针图标环，数字需要显示」——`drawPill` 改为 `badge>0 && icons 非空` 时画环、`badge>0` 时盘心显示未读数字；`badge=0` 仍不画环，保留本节修残留图标的初衷。

## §19.514 dev-1343：横屏胶囊界线/圆角修复 + 唱片盒去残留图标环

- 触发样本：dev-1341 16:35:55 横屏游戏截图（顶部通知胶囊）与 17:31:04 截图/诊断（游戏结束页胶囊盒唱片上残留 4 个上一轮应用图标）。
- 横屏界线根因：诊断 `磨砂=开 ｜ 透镜=关 ｜ 磨砂层=快照 ｜ GPU=未用`，可见胶囊走快照磨砂；`publishHostBlur` 对整屏帧直接盒式模糊，把顶部临时状态栏全宽暗带（0..84px）的边缘向下糊出约一个模糊半径（约 72px，即 y≈156），正好落在胶囊上部 30px 形成横贯界线。修复：`GlassSnapshot.publishHostBlur` 在绘制源帧后、模糊前，读取 `android:status_bar_height`，用状态栏底下一行画面延伸覆盖顶部状态栏带，再做 `SeparableBlur`；不改模糊半径、不改系统 `setBlurRegions`、不改 AGSL 参数。
- 横屏圆角根因：截图实测横屏胶囊圆角约 22px（8dp 方形档），而规格要求横屏强制短边一半（880×159 时 79.5px）。原判定只用 `resources.configuration.orientation`，在宿主 SystemUI / 覆盖窗 Context 可能滞后为竖屏。修复：`GlassStyle` 新增 `isLandscapeNow(ctx)`（显示旋转 90/270 优先，再配置方向与 displayMetrics 宽高）与 `isLandscapeView(view)`（先看 rootView 实际宽>高）；`capsuleCornerPx`、`capsulePlate`、`ShadeGlassSkin.radiusOf` 统一改用该判定。
- 唱片盒残留图标环根因：① `FlowerView.drawPill` 仍按 `icons.isNotEmpty()` 画应用图标环，违反 §12.2 音乐盒只有左封面+中唱片盘+右音柱的形态；② 真正在屏的注入花是 `StatusBarIsland.outFlower`，而 `setBadge(0)` 只清 `flower` 的图标，`outFlower` 保留上一轮图标。修复：`drawPill` 去掉图标环绘制；`StatusBarIsland.setBadge` 同时更新 `flower`/`outFlower` 的角标，并在 `badge==0 && !extraRow` 时同时清空两者图标列表。
- 未改：消息队列/角标实时刷新链路（`FlowerCarrier.refresh → hostFlower` 本应实时）、胶囊盒显示/隐藏口径、守护与 rootPeek、玻璃/模糊其他参数、诊断格式。未获 Git 指令不 commit/tag/push。
- 版本：`BuildTag.DIAG_BUILD=dev-1343`；改前源码与规格备份至 `回溯点 dev-1343/`。

## §19.515 dev-1344：逐行系统模糊区与胶囊位置/位移/形状强绑定（大小胶囊统一）

- 触发：dev-1343 17:47 横屏 QQ 飞车加载页 4 条通知胶囊，内部固定横向界线（截图 y≈159/334/509/684），上下拖动时胶囊颜色随位置变化。诊断 `小面板区史 横末` 显示根窗 `scr=0,126`、行屏幕 `y=126/301/476/651`，但下发区 `[760,0,1640,159] [760,175,1640,334]…`——`RowBlurRegions` 提交的是根视图本地坐标，横屏这扇窗的 `setBlurRegions` 按屏幕坐标落位；同时签名只用窗内相对坐标，窗口整体移动不重发，系统糊区固定屏幕不动。用户明确口径：**模糊的形状也要绑定，胶囊是圆的模糊也要圆的，胶囊是方的模糊也要方的；不管大胶囊还是小胶囊**，材质仍走承载-材质强绑定，不得回退快照玻璃。
- 修改（`RowBlurRegions.kt` 新增统一 `planRegions`/`signatureFor`，所有逐行区域入口共用）：
  1. **坐标绑定**：按显示旋转 `GlassStyle.isLandscapeNow(root.context)` 区分坐标空间——横屏小面板/宿主行按屏幕坐标提交行的 `getLocationOnScreen` 矩形，横向夹到根视图屏幕范围 `[rootScrX, rootScrX+root.width]`；竖屏维持本窗 Surface 本地坐标（`屏幕坐标 - rootScr`，保留 §19.484 已验证口径）。纵向不夹（小面板拖动先撑窗+`root.translationY`，旧高度会裁没整行）。
  2. **位移绑定**：`signatureFor` 直接由实际提交的区域规格生成，包含坐标空间、根视图屏幕 x/y、每行屏幕矩形/完整宽高/圆角/透明度/模糊半径；`InboxPanelView`、`HostRowWindow`、`MediaIslandView` 的“几何没变就跳过”统一改用它。窗口整体拖动、行跟手、旋转切换都触发重新下发，不再出现壳走糊底不动。
  3. **形状绑定**：模糊区四角取该行胶囊完整轮廓的圆角 `GlassStyle.capsuleCornerPx(root.context, row.width, row.height)`：圆形胶囊=短边一半、竖屏方形档=8dp、横屏强制胶囊形同样取短边一半；不按横向裁剪后的宽高重算圆角（仅在可见部分极窄时按短边一半做安全上限），形状/圆方档切换随签名重发。
  4. **大小胶囊统一**：宿主小面板 `InboxPanelView`/`HostInboxPanel`、宿主大胶囊行 `HostRowWindow`、App 大胶囊窗 `MediaIslandView` 的逐行区域全部走同一出口，不按大小胶囊分两套坐标或形状算法。
  5. **诊断**：区域结果补 `坐标=屏幕/本地、根屏=x,y、因=首下/强制/位置形状透明度变/host…`，区文本补圆角值；`recordPanelTrace` 横竖槽改用 `isLandscapeNow`；诊断仍按方向分槽冻结。
- 不变：承载-材质强绑定（宿主 UI 注入仍由宿主 `setBlurRegions` 提供系统模糊，不回退快照玻璃）；横屏 B 口径（背景 30%/内容 70%，窗口 alpha 恒 1）；竖屏视频守护 30% 压暗；竖屏胶囊方形档 8dp；逐行区域每组必须正好 10 个 float（`[半径, alpha, left, top, right, bottom, 圆角TL,TR,BL,BR]`，长度不对会让宿主 native 读越界 abort）；诊断/守护/动画/透明度其他规则不变。
- 注意事项：
  1. **竖屏绝不能改成屏幕坐标**：§19.484 真机复证竖屏提交屏幕坐标会把整块区域落到窗外导致零模糊/只剩 tint；横屏才按屏幕坐标。两者由显示旋转统一分流，不能再用 `resources.configuration.orientation` 单判（宿主/覆盖窗常滞后）。
  2. **纵向不能夹到 root.height**：小面板拖动会先扩窗再把内容层补 `translationY`，根高度晚一帧更新，纵向裁剪会把行整条裁没（表现为拖动时磨砂整块消失）。
  3. **圆角用行完整宽高算**，不要用横向裁剪后的宽高重算；否则行滑到窗边会突然从圆胶囊变方或半径变小。每区四角值需满足不超可见短边一半的安全上限。
  4. **改后必须重启 SystemUI 或重启手机再验收**，否则宿主仍跑旧代码，会误判新坐标/形状不生效。
  5. 验收需同时对照横竖屏截图、宿主自检与拖动事件：横屏 4 行胶囊内部无固定横向界线；上下拖动时糊底随行移动不变色；圆胶囊模糊四角圆、方形档四角 8dp 方；竖屏宿主行仍有正常磨砂不透明灰底；`小面板区史` 出现 `坐标=屏幕`（横屏）与 `根屏=0,126` 等字段。
- 版本：`BuildTag.DIAG_BUILD=dev-1344`；改前源码与规格备份至 `回溯点 dev-1344/`；未获 Git 指令不 commit/tag/push。

- 构建记录：dev-1344 已离线 `assembleRelease` 成功，zipalign 后使用正式 island 证书 v2/v3 签名，证书 DN/SHA-256 与正式版一致；`aapt` 确认 `io.github.wangyuan15.bubblecapsule` vc618 / 1.06.18，`classes.dex` 含 `dev-1344`；APK `气泡胶囊 1.06.18 dev-1344.apk`，1,957,084 字节，SHA256 `4e62c094278eee65732f2e3404a6ed58861bed1a9feabed033f4de012169670a`。需重启 SystemUI/手机后验收。

## §19.516 dev-1345：大胶囊形状选项只管大胶囊，小胶囊固定圆形且模糊跟随真实轮廓

- 触发：dev-1344 18:36 竖屏完整诊断与用户截图。小面板可见背景为 `GlassPill ... r=79.5`（完整圆形胶囊），但逐行模糊区提交 `角22`（8dp 方形档），用户再次指出“胶囊形状和模糊形状不一致”。根因是 §19.515 的模糊圆角直接读取全局 `capsuleCornerPx()`，而小面板 `InboxPanelView.applyPillBackground()` 固定按 `CAPSULE_H/2` 画圆胶囊；模糊形状绑定了全局设置，而不是该行当前 Drawable 的真实轮廓。
- 用户确认的新口径（2026-12-31 18:39 后）：设置项更名为 **「大胶囊形状」**，选项为 **「圆形 / 方形」**；该开关只控制大胶囊，**小胶囊固定使用圆形胶囊**。无论大、小胶囊，系统模糊形状都必须与可见胶囊一致。
- 修改：
  1. `MainActivity` 设置行由点击切换的「胶囊形状：胶囊/方形」改为标题「大胶囊形状」+ 右侧 `圆形/方形` 分段选项；副标题说明“仅作用于大胶囊；小胶囊固定圆形”。存储键仍为 `capsule_shape_square`，避免旧配置丢失；`false=圆形`、`true=方形`。
  2. `GlassStyle` 拆分圆角出口：`bigCapsuleCornerPx()` 保留横屏强制圆形、竖屏圆形/8dp 方形档；新增 `smallCapsuleCornerPx()`，始终返回短边一半。旧 `capsuleCornerPx()` 保留为大胶囊别名，供既有大胶囊窗调用点平滑迁移。
  3. `capsulePlate(..., small=true)` 与小面板材质路径强制圆形；`applyPillBackground()` 将调用方传入的 `radiusPx` 真正传给 `GlassPillDrawable.fixedRadiusPx` 和 `StylePlateDrawable(fixedRadius=true)`，修复此前通用背景方法在玻璃/经典底板路径忽略传入圆角、方形档仍按半高绘制的问题。小面板传入值本来就是半高，因此视觉不变；大胶囊方形档可见背景与模糊区统一为 8dp。
  4. `GlassPillDrawable.actualCornerRadius()` 与 `StylePlateDrawable.actualCornerRadius()` 暴露当前 bounds/固定半径对应的真实圆角；`RowBlurRegions.planRegions()` 优先读取行背景 Drawable 的实际圆角，背景为空（拆窗行材质在窗背景）时再按 `bigCapsule` 走大胶囊设置或小胶囊圆形兜底。
  5. `RowBlurRegions.applyOn()/signatureFor()` 新增 `bigCapsule` 参数并写入签名与诊断（`形=大/小`）；`InboxPanelView`、`HostInboxPanel` 小面板链路传 `false`，`HostRowWindow`、`MediaIslandView` 大胶囊链路传 `true`。坐标空间、根屏位置、位移、alpha、半径和完整矩形签名沿用 §19.515，不改变横屏屏幕坐标/竖屏本地坐标结论。
- 不变：承载-材质强绑定（宿主逐行模糊仍走 `setBlurRegions`，不回退快照玻璃）；横屏大胶囊强制圆形；竖屏视频守护 30% 压暗；横屏 B 方案背景 30%/内容 70%；逐行区域每组仍必须正好 10 个 float；小面板拖动纵向不裁剪；未获 Git 指令不 commit/tag/push。
- 验收：安装后重启 SystemUI/手机。竖屏小面板即使旧配置为方形，也应可见为全圆角且 `小面板区史 竖末` 出现 `形=小`、`角79`（随实际行高），不再出现可见 `r=79.5` 而模糊 `角22`；大胶囊在「大胶囊形状=方形」时可见背景与模糊区同为约 8dp，切回圆形后同为半高；横屏继续按 §19.472/§19.514/§19.515 强制圆形并使用屏幕坐标。
- 版本：`BuildTag.DIAG_BUILD=dev-1345`；改前源码与规格备份至 `回溯点 dev-1345/`；未获 Git 指令不 commit/tag/push。
- 构建记录：dev-1345 已离线 `assembleRelease` 成功，zipalign 后使用正式 island 证书 v2/v3 签名，证书 DN/SHA-256 与正式版一致；`aapt` 确认 `io.github.wangyuan15.bubblecapsule` vc618 / 1.06.18，`classes.dex` 含 `dev-1345`；APK `气泡胶囊 1.06.18 dev-1345.apk`，1,961,180 字节，SHA256 `102dd1508d960362c22c8df150e21495459a67dcbcc41b45e2325c7eb78b9aa8`。需重启 SystemUI/手机后验收。

## §19.517 dev-1346：大胶囊形状横竖屏统一生效，修复方形开关失效

- 触发：dev-1345 19:08 真机截图与诊断（`宿主构建=dev-1345`、`方=true`）。用户在设置页选中「大胶囊形状=方形」，但屏上大胶囊（音乐/微博/微信）仍是圆形；用户明确“横屏竖屏都是同样设置”。
- 根因：
  1. `GlassStyle.isLandscapeView()` 把 `rootView.width > rootView.height` 当作横屏；竖屏宿主大胶囊行窗本身是 880x159 宽大于高，被误判成横屏，`capsulePlate()` 的 `landscapeNow` 兜底把 `force=true`，无论开关怎么选都画 1000dp 圆形。
  2. `bigCapsuleCornerPx()` 与 §19.472 遗留逻辑在横屏强制圆形；`ShadeGlassSkin.radiusOf()`、横屏媒体卡 `mediaRadius()`/`MediaGlassDrawable.getOutline()` 同样横屏强制圆形。
  3. `MediaRowMaterials.refreshRowMaterials()/syncWindowBlurForRows()/refreshMaterials()` 仍固定用 `ROW_H_DP/2` 重建大胶囊行/窗背景，会把圆角重置为半高。
- 修改：
  1. `GlassStyle.isLandscapeView()` 只调用 `isLandscapeNow(view.context)`（显示旋转优先，再配置/屏幕宽高），不再用行窗 root 宽高判定。
  2. `GlassStyle.bigCapsuleCornerPx()` 去掉横屏强制圆形：横竖屏统一按「大胶囊形状」开关，圆形=短边一半，方形=min(8dp, 短边一半)。
  3. `GlassStyle.capsulePlate()` 去掉 `landscapeNow` 与 isBigRow 横屏强制，仅保留 `forceCapsule || small`（小胶囊仍固定圆形）。
  4. `HostRowWindow.applyBackdrop()` 删除 `landscapeCapsule`，不再给 `forceCapsule` 传横屏值。
  5. `ShadeGlassSkin.radiusOf()` 大胶囊行横竖统一按开关：非方形返回半高，方形返回 min(8dp, 半高)；`mediaRadius()` 与 `MediaGlassDrawable.getOutline()` 的横屏媒体卡胶囊分支同口径。
  6. `MediaRowMaterials` 三处固定 `ROW_H_DP/2` 改为 `GlassStyle.bigCapsuleCornerPx(host.context, h, h)`。
- 不变：小胶囊固定圆形；「大胶囊形状」存储键 `capsule_shape_square`（false=圆形/true=方形）；逐行模糊形状仍优先读真实 Drawable 圆角并随签名重发；横屏逐行模糊仍提交屏幕坐标、竖屏本地坐标；承载-材质强绑定（宿主逐行系统模糊，不回退快照玻璃）；未获 Git 指令不 commit/tag/push。
- 验收：安装后重启 SystemUI/手机。设置「大胶囊形状=方形」后，竖屏宿主大胶囊行（音乐/消息/通话/下载）与 App 大胶囊应为 8dp 方角，逐行模糊区同圆角；横屏同样为方角并在横屏下也提交角约 8dp；切回「圆形」横竖屏都为全圆胶囊。小面板小胶囊始终圆形。
- 版本：`BuildTag.DIAG_BUILD=dev-1346`；改前源码与规格备份至 `回溯点 dev-1346/`。
- 构建记录：dev-1346 已离线 `assembleRelease` 成功，zipalign 后使用正式 island 证书 v2/v3 签名，证书 DN/SHA-256 与正式版一致；`aapt` 确认 `io.github.wangyuan15.bubblecapsule` vc618 / 1.06.18，`classes.dex` 含 `dev-1346`；APK `气泡胶囊 1.06.18 dev-1346.apk`，1,961,180 字节，SHA256 `18d7c07529506c1c22c75e89ab8ab54c76a094a496cdfa7019e0e29ba72bd26e`。需重启 SystemUI/手机后验收。

## §19.518 dev-1347：横屏整体退回 1.05.16（逐行模糊本地坐标/恒胶囊圆角/去横屏弃帧/去横屏压暗）

- 触发：用户验收 dev-1346 横屏小面板仍只剩顶部 AGSL 条带、逐行系统模糊未生效，要求对照 `v1.05.16`（提交 `629d4ac`）横屏实现并「横屏退回 1.05.16」。比对确认 1.05.16 横屏与竖屏共用同一套 `RowBlurRegions.applyOn`：`getLocationInWindow(row) - (root origin - root translation)` 本窗本地坐标，横向夹 `[0, root.width]`、纵向不夹，圆角恒 `min(w,h)/2`；无横屏屏幕坐标、无横屏形状判定、无横屏弃帧、无横屏 30/70 压暗。用户确认选「横屏整体退回 1.05.16」（第 1—3 条全退）。
- 修改：
  1. `RowBlurRegions.planRegions()`：删除 `screenMode = GlassStyle.isLandscapeNow(...)` 横屏屏幕坐标分支，横竖屏统一本窗本地坐标（`root.getLocationInWindow` 扣 `translationX/Y` 作原点，`row.getLocationInWindow - origin`，横向夹 `[0, root.width]`，纵向不夹）；诊断 `坐标=` 恒为「本地」。根视图 `getLocationOnScreen` 仅保留在签名/诊断中用于窗口位移重发。
  2. `RowBlurRegions.planRegions()`：模糊区域圆角改回恒 `min(w,h)/2`（1.05.16 胶囊形），不再读行背景 Drawable 实际圆角，也不再按 `bigCapsule` 圆/方档兜底；`bigCapsule` 参数保留仅为调用签名兼容（形=大/小 仅诊断文本）。
  3. `RowBlurRegions.recordPanelTrace()` 面板方向分槽改用 `resources.configuration.orientation` 判断，不再调用 `GlassStyle.isLandscapeNow`。
  4. `GlassStyle` 删除 `isLandscapeNow()`、`isLandscapeView()` 横屏形状判定；`bigCapsuleCornerPx()` 保持按「大胶囊形状」开关（无横屏分支），`smallCapsuleCornerPx()` 保持圆形。
  5. `GlassPillDrawable` 撤销 dev-1197 §19.351 `landFrameMismatch` 横屏弃帧：`frameBmp = snapshot`（横竖同口径采样），删除横屏竖帧跳过计数/诊断字段与「横跳」输出；`plateFallback` 仅按 `snapshot == null` 判断。
  6. `HostRowWindow.setDim()` 撤销 dev-1321 §19.480 横屏 30/70 压暗：横屏恒不压暗（`column.alpha=1`、`bgScale=1`）；竖屏视频守护保持原列 30% 压暗；窗口表面 alpha 恒 1。
  7. `IslandSystemUiHost` 宿主自检去掉「横跳/横跳末」字段。
- 不变：逐行系统模糊仍走 `setBlurRegions` 且承载-材质强绑定（不回退快照玻璃）；每组仍 10 个 float；竖屏本地坐标与纵向不夹；竖屏视频守护 30% 压暗；「大胶囊形状」设置项与 `capsule_shape_square` 存储键保留（只影响可见 Drawable 圆角）；未获 Git 指令不 commit/tag/push。
- 验收：安装后重启 SystemUI/手机。横屏小面板/大胶囊行诊断 `坐标=本地`、`区=[...]` 为相对内容根的本地矩形（不再出现 `根屏=0,126` 的屏幕矩形），系统逐行模糊应铺满整枚胶囊而非只靠 AGSL 顶部条带；横屏大胶囊不再压暗；1.05.16 已有功能不受影响；竖屏回归应保持原效果。
- 版本：`BuildTag.DIAG_BUILD=dev-1347`；改前源码与规格备份至 `回溯点 dev-1347/`。
- 构建记录：dev-1347 已离线 `assembleRelease` 成功，zipalign 后使用正式 island 证书 v2/v3 签名，证书 SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28` 与正式版一致；`aapt` 确认 `io.github.wangyuan15.bubblecapsule` vc618 / 1.06.18；APK `气泡胶囊 1.06.18 dev-1347.apk`，1,990,047 字节，SHA256 `63aba5317eb1a6c6e4f4c679f5b48e3e8ade93f456f6f9c8a20945e1ca2a85cc`。需重启 SystemUI/手机后验收。

## §19.519 dev-1348：回溯到 dev-1346 + 宿主小面板移窗强制重贴逐行系统模糊

- 触发：dev-1347 21:23:03/21:23:07 两张横屏截图与 21:23:22 完整诊断。横屏音乐大胶囊在顶、3 条小胶囊在 y≈307/482/657 时系统逐行模糊正常（`根屏=0,307 坐标=本地 区=[760,0,1640,159] [760,175,1640,334] [760,350,1640,509]`，图一第三行 screen y≈657–816 整块糊，证实本地坐标生效）；横滑收掉音乐行后 3 条小胶囊上移到 y≈126/301/476（窗顶 126），模糊区没有跟到新窗位，只剩 AGSL 顶部紫带。手点击上下拖动时系统模糊能跟手，说明 Flyme 上 `setBlurRegions` 区域不是随层自动跟窗，而是窗口几何每变一次就要重新 `apply`（与 `HostRowWindow.syncRegions()` 已记录的同款结论一致）；手动拖动每帧都有触摸重绘触发 preDraw 重贴，自动回位 `applyHostGeometry()` 没有这条保障。
- 用户确认（2026-12-31）：回溯到上个版本 dev-1346（使用 `回溯点 dev-1347/src`，保留 dev-1346 横屏屏幕坐标/圆角绑定/大胶囊形状开关等，撤回 §19.518 的 dev-1347 横屏整体退回 1.05.16），把找到的移窗重贴方法加进去，重建 dev-1348。
- 基线恢复：
  1. `RowBlurRegions.kt`、`GlassPillDrawable.kt`、`GlassStyle.kt`、`HostRowWindow.kt`、`BuildTag.kt` 按 `回溯点 dev-1347/src` 还原（即 dev-1346 状态）；`IslandSystemUiHost.kt` 恢复 dev-1197 横跳诊断字段 `横跳=<次数> 横跳末=<帧@坐标 尺寸 tag>`；§19.518 的 dev-1347 横屏退回口径作废。
- 修复（移窗重贴链路，不改变逐行模糊规格本身）：
  1. `InboxPanelView.relayout()`：当宿主窗 `p.y != lastRelayoutY` 时，除 `noteRowsMotion()` 外新增 `noteWindowMovedForRegions()`——置 `forceRegionFrame=true`、`root.invalidate()`，并 `root.post` 下一帧再置位+重绘一次（对齐 `HostRowWindow.invalidateGlassForMove()` dev-1042/1043 的补帧做法）。
  2. `InboxPanelView.rowRegionPreDraw`：消费 `forceRegionFrame`，`syncRowRegions(force=true)` 跳过签名去重强制重发区域；`syncRowRegions()` 增加 `reasonOverride`/`traceTag` 参数并返回下发结果；新增 `forceRowRegionsNow(reason, traceTag)` 供停稳补贴。
  3. `InboxPanelView.applyHostGeometry()`：新增 `onEnd` 回调；非动画路径与 ValueAnimator 动画 `onAnimationEnd`（仅当前 animator，避免被取消的旧动画误触发）在 `root.post` 后执行 `forceRowRegionsNow("回位落定","settle")` 再回调 `onEnd`；`p.y == y` 时也回调 `onEnd`。动画每帧的 `relayout()` 经第 1 条已强制重贴。
  4. `HostInboxPanel.rebaseAfterHostBigHidden()`：`p.applyHostGeometry(onEnd = { ... })` 落定后强制 `p.forceRowRegionsNow("宿主移窗后重贴","rebase")`，并 `IslandBridge.hostBlurProbe(ctx, "逐行区域(rebase落定)：$res ｜ 面板${p.realBlurState()}")` 回传宿主自检。
  5. `HostInboxPanel.pushRowRegions()` 的 `watchRowLayout` 回调：布局重贴结果变化时广播 `逐行区域(layout落定)：...`，补足诊断可见性；`sync/settle/rebase` 结果同时经 `recordPanelTrace` 进入 `小面板区史`。
- 不变：不改变 dev-1346 的逐行模糊坐标空间（横屏屏幕坐标/竖屏本地坐标）、圆角绑定、大胶囊形状开关、横屏 B 口径与承载-材质强绑定（仍走 `setBlurRegions`，不回退快照玻璃）；每组仍 10 个 float；未获 Git 指令不 commit/tag/push。
- 验收：安装后重启 SystemUI/手机。横屏音乐大胶囊在顶、3 条小胶囊在 y≈307 时系统模糊正常；横滑收掉音乐大胶囊后小面板上移到 y≈126/301/476，三行系统模糊应整块铺满并跟随上移；手点击上下拖动仍随手跟糊；宿主自检出现 `逐行区域(rebase落定)：已下发 3 区 ... 根屏=0,126`（或新窗位）与 rebase trace。
- 版本：`BuildTag.DIAG_BUILD=dev-1348`；改前/改后源码与规格备份至 `回溯点 dev-1348/`。
- 构建记录：dev-1348 已离线 `assembleRelease` 成功，zipalign 4B 后使用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；`aapt` 确认 `io.github.wangyuan15.bubblecapsule` vc618 / 1.06.18、`classes.dex` 含 `dev-1348`；APK `气泡胶囊 1.06.18 dev-1348.apk`，1,990,047 字节，SHA256 `2d021dbab15d03f67b784349e5625507cf73834095788c711b3f7602c0ae94ed`。需重装并重启 SystemUI/手机后验收。

## §19.520 dev-1349：dev-1347 横屏口径 + 保留 dev-1348 移窗强制重贴（修正 dev-1348 带回屏幕坐标的问题）

- 触发：dev-1348 06:38:35 横屏截图与 06:38:47 诊断（精简版，23KB）。用户反馈“横屏模糊还是没有跟着胶囊走”：屏上 2 条小胶囊在 y≈126/301，两个都只剩顶部紫色条带、身体透明。核查 dev-1348（回溯到 dev-1346）的 `RowBlurRegions.planRegions()` 第 176 行 `screenMode = GlassStyle.isLandscapeNow(root.context)` 又在横屏走「屏幕坐标」，而 dev-1347 21:23 图一已证明这台 Flyme 12 要「本窗本地坐标」——第 3 行 screen y≈657–816 整块糊只可能是本地坐标 `[760,350,1640,509]` 落在 screen 657..816；屏幕坐标会整体偏移一个窗顶 y 导致行上无糊只露 AGSL 顶带。dev-1348 回溯 dev-1346 等于把已验证错误的屏幕坐标分支又带回来了，即使加了移窗重贴也贴不到胶囊上。
- 用户确认（2027-01-01）：dev-1349 采用「dev-1347 横屏口径 + 重贴修复」：横屏坐标/圆角/去弃帧/不压暗全部用 dev-1347，保留 dev-1348 的移窗强制重贴、落定补贴与诊断。
- 修改：
  1. 源码 `RowBlurRegions.kt`、`GlassPillDrawable.kt`、`GlassStyle.kt`、`HostRowWindow.kt`、`IslandSystemUiHost.kt` 按 `回溯点 dev-1347/after-src` 恢复（横竖统一本窗本地坐标、恒 `min(w,h)/2` 胶囊圆角、撤销 dev-1197 横屏弃帧、`HostRowWindow.setDim()` 横屏不压暗、宿主自检去掉横跳字段；`GlassStyle` 删除 `isLandscapeNow/isLandscapeView`）。
  2. 保留 dev-1348 在 `InboxPanelView.kt`/`HostInboxPanel.kt` 的移窗重贴改动：`relayout()` 窗 y 变化时 `noteWindowMovedForRegions()`（forceRegionFrame + invalidate + post 补重绘）；`rowRegionPreDraw` 强制 `syncRowRegions(force=true)`；`syncRowRegions(reasonOverride,traceTag)` 返回结果；新增 `forceRowRegionsNow()`；`applyHostGeometry(onEnd)` 落定 `forceRowRegionsNow("回位落定","settle")`；`rebaseAfterHostBigHidden()` 落定 `forceRowRegionsNow("宿主移窗后重贴","rebase")` 并 `IslandBridge.hostBlurProbe` 直连回传 `逐行区域(rebase落定)：...`；`watchRowLayout` 结果变化回传 `逐行区域(layout落定)：...`（走 `sendToApp` Provider 直连、失败才广播兜底）。
- 诊断备注：dev-1348 06:38:47 附件为精简诊断（23KB），未包含宿主自检 `逐行区域(...)`/`小面板区史`/`宿主建窗实测` 段落，无法核对 rebase 落定是否执行；后续若仍异常请导出完整诊断（或含 `小面板区史=横末=...` 字段）。
- 不变：dev-1347 的本地坐标、恒胶囊圆角、横屏不压暗、去横屏弃帧、`BuildTag` 等；承载-材质强绑定；每组仍 10 个 float；未获 Git 指令不 commit/tag/push。
- 验收：安装后重启 SystemUI/手机。横屏音乐大胶囊在顶、小胶囊在 y≈307 时三行系统模糊正常（图一）；横滑收音乐后小胶囊上移到 y≈126/301，两/三行应整块系统模糊跟到新位置（不再只剩顶部紫带）；手点击上下拖动仍随手跟糊；完整诊断宿主自检应有 `逐行区域(rebase落定)：已下发 ... 根屏=0,126` 及 `小面板区史 横末` 的 `rebase/settle` trace。
- 版本：`BuildTag.DIAG_BUILD=dev-1349`；改前/改后备份至 `回溯点 dev-1349/`。
- 构建记录：dev-1349 已离线 `assembleRelease` 成功，zipalign 4B 后使用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；`aapt` 确认 `io.github.wangyuan15.bubblecapsule` vc618 / 1.06.18、`classes.dex` 含 `dev-1349`；APK `气泡胶囊 1.06.18 dev-1349.apk`，1,990,047 字节，SHA256 `2dadb016cde7564560bc0ccc98a23e96fb18f6034f184addadab55c3da671055`。需重装并重启 SystemUI/手机后验收。


## §19.521 dev-1350：移窗后脉冲重贴（破 SF 同值去重）+ 落定后多拍复贴

- 触发：dev-1349 06:57:03 完整诊断与用户反馈“还是老样子”。区史 `横末=... layout ori=横 root=2400x525 win=0,0 scr=0,126 lp=0,126,2400x-2,ty=2038 rows=3[...scr=760,126 / 760,301 / 760,476 ... bg=MediaGlassDrawable] res=已下发 3 区（成功(SurfaceControl,float[][])）坐标=本地 形=小 根屏=0,126 因=宿主布局变 ... 区=[760,0,1640,159 角79] [760,175,1640,334 角79] [760,350,1640,509 角79]`；`横史=379409174:sync 根屏=0,229 → 379409536:settle 根屏=0,126 因=回位落定 → 379409538:rebase 根屏=0,126 因=宿主移窗后重贴 → 379409539:sync 强制 → 379409726:layout 根屏=0,126 因=宿主布局变`，宿主建窗实测 `layout落定` 同样「成功」。结论：dev-1348/1349 的“移窗未重贴”假设被证伪——重贴已执行且反射成功，但屏上仍无系统模糊。
- 分析（两条候选，均与「手动上下拖动行可带动系统模糊」相容：拖动时行区域值每帧变化且窗口早已在撑开过一次的位置）：
  1. Flyme SF 对 `setBlurRegions` 做同值去重：窗口移窗后区域仍是同一组本窗本地坐标（`[760,0,1640,159]...` 数值不变），重发被当“没变”忽略，旧窗位下 SF 侧缓存的区域状态已失效。
  2. 窗口 `updateViewLayout` 的位置事务/布局落定晚于本次重贴：动画结束 post 的 settle/rebase 与跟随的 layout 重贴都发生在 WMS 最终位置事务落定前（诊断里 settle→layout 相隔 190ms），被后续事务覆盖。
- 修改：
  1. `RowBlurRegions.applyOn()/applyOnImpl()` 新增 `pulse: Boolean=false`：为 true 时先下发一组与本组几何完全相同、仅首区半径 +1px 的占位区域（单独一笔 Transaction），再下发真区域；不改变区域坐标/圆角/alpha 规格，也不清空区域（即使两笔被拆帧也不会出现无糊空洞），用于打破 SF 对同值区域的去重。
  2. `InboxPanelView.syncRowRegions()`：`force=true` 的强制下发统一带 `pulse=true`。
  3. `InboxPanelView.applyHostGeometry()`：非动画路径与 ValueAnimator 落定后在 `forceRowRegionsNow` 与 `onEnd` 之后调用 `schedulePostMoveReapply()`；落定后 64/192/420ms 各再强制脉冲重贴一次（traceTag `re0/re1/re2`，原因 `移窗后补拍64/192/420ms`），每次用 `IslandBridge.hostBlurProbe` 直连回传 `逐行区域(移窗落定补/回位落定补 Nms)：...`；面板收起 `hideNow()` 时取消未执行补拍。
- 不变：本窗本地坐标（横竖统一）、恒 `min(w,h)/2` 胶囊圆角、每组 10 个 float、承载-材质强绑定（仍走 `setBlurRegions`，不回退快照玻璃）、横屏不压暗/不弃帧、`大胶囊形状` 开关、宿主↔App 直连（`hostBlurProbe`→`sendToApp`，广播仅失败兜底）；未获 Git 指令不 commit/tag/push。
- 验收：安装后重启 SystemUI/手机。横屏小面板在音乐横滑收起上移后（窗顶约 126）三行系统模糊应重新整块铺满并随窗位；拖动不闪；完整诊断宿主自检应出现 `逐行区域(回位落定补64ms/192ms/420ms)：已下发 3 区...` 与 `小面板区史 横史` 里的 `re0/re1/re2` trace。若仍无糊，则下一版改走“移窗后重建面板窗口 SurfaceControl”验证。
- 版本：`BuildTag.DIAG_BUILD=dev-1350`；改前/改后源码与规格备份至 `回溯点 dev-1350/`。
- 构建记录：dev-1350 离线 `assembleRelease` 成功，zipalign 4B 后正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；`aapt` 确认 `io.github.wangyuan15.bubblecapsule` vc618 / 1.06.18；APK `气泡胶囊 1.06.18 dev-1350.apk`，1,990,047 字节，SHA256 `f8540b62de4b88bbb1346ad5b6d0eb8d470e7b2d3319a4de039979f3a40cdf23`。需重装并重启 SystemUI/手机后验收。


## §19.522 dev-1351：测试台显示宿主逐行模糊回传数据（BLUR 事件 + 状态卡）

- 触发：用户用测试台点「应用小胶囊（app_rows）」复测（07:14:28 日志，rows=4/3，面板 y=126），反馈测试台里看不到宿主侧模糊下发数据；此前 07:14 日志只有 App 事件，没有 `逐行区域(...)`、`根屏`、`区=[...]`、`因=` 与落定补拍结果，无法在测试台现场判断系统模糊到底有没有下发/落在哪。
- 修改：
  1. `IslandOverlayService` 接收宿主直连回传 `ACTION_HOST_BLUR_PROBE` 时，除原落盘 `IslandPrefs.KEY_HOST_BLUR_PROBE` 外，新增同值去重后写一条链路时间线事件：`BLUR 宿主逐行模糊｜RowBlurRegions｜<回传正文前 260 字>`（含 `已下发 N 区（成功…）坐标=本地 根屏=0,126 区=[760,0,1640,159 角79]… 因=…` 与 dev-1350 的 `移窗后补拍64/192/420ms` 回传），测试台「测试记录（实时行为）」里直接可见；同值不重复记录，避免补刷/补拍刷屏。
  2. `CapsuleTestActivity.refreshInfo()` 状态卡新增一行 `逐行模糊：<最近一次宿主回传前 220 字>`，700ms 自动刷新，未回传时显示「宿主还没回传」。
- 不变：测试数据（假消息前缀/应用池/联系人池）、现有按钮与测试链路、逐行模糊坐标与 dev-1350 脉冲重贴逻辑；未获 Git 指令不 commit/tag/push。
- 用途：安装后打开测试台点「应用小胶囊」，状态卡与实时日志应出现 `逐行模糊：已下发 4 区（成功(SurfaceControl,float[][])）坐标=本地 形=小 根屏=0,126 … 区=[760,0,1640,159 角79] [760,175,1640,334 角79] …`；划走一行后出现 3 区与 `因=宿主布局变`；若走移窗回位则出现 `移窗后补拍64ms/192ms/420ms` 回传。可据此判断是有无下发、坐标是否对齐、还是下发成功后屏上仍无糊。
- 版本：`BuildTag.DIAG_BUILD=dev-1351`；改前/改后源码与规格备份至 `回溯点 dev-1351/`。
- 构建记录：dev-1351 离线 `assembleRelease` 成功，zipalign 4B 后正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；`aapt` 确认 `io.github.wangyuan15.bubblecapsule` vc618 / 1.06.18；APK `气泡胶囊 1.06.18 dev-1351.apk`，1,990,047 字节，SHA256 `4a2f90fa4e95b8d4488b490d050a6c8669cbeb545c1d4de9fdd720b79933b5e9`。需重装并重启 SystemUI/手机后验收。


## §19.523 dev-1352：测试台 BLUR 时间线压缩为坐标优先短行（只改诊断展示）

- 触发：dev-1351 07:20 测试台日志与 07:21:33 完整诊断。原始回传为 `逐行区域(layout落定)：已下发 3 区（成功(SurfaceControl,float[][])）坐标=本地 形=小 根屏=0,126 ... 区=[...]`，但 `IslandTapDiag.renderFull()` 时间线固定只展示 `detail.take(46)`，测试台「测试记录」里正好截在 `成功(SurfaceControl,float`，看不到最关键的 `根屏` 与 `区数组`；状态卡虽保留 220 字，但实时日志不可快速扫读。
- 真机证据：07:20:37 截图中抖音/微信两行在 y≈126/301 呈完整磨砂胶囊；07:20:39 截图同位置胶囊身体变透明、只剩顶部 AGSL 紫带与左侧蓝条。完整诊断 `小面板区史=横末=380850316 retry ... root=2400x350 scr=0,126 rows=2[880x159 win=760,0/760,175 scr=760,126/760,301 bg=MediaGlassDrawable] res=已下发 2 区 ... 区=[760,0,1640,159 角79] [760,175,1640,334 角79]`，证明：
  1. 本地模糊区加窗顶 126 后与行屏幕矩形逐像素一致，坐标空间不是整体偏移；
  2. 同一组坐标在 07:20:37 能显示系统磨砂，07:20:39 又消失，问题更像稳定后模糊区/SF layer 状态、行背景材质包装（`MediaGlassDrawable`）或后续重贴被跳过，而不是首帧几何算错；
  3. 本次为测试台直接建窗/原地删行，没有音乐大胶囊收起和窗口位移动画，因此 dev-1350 的 `re0/re1/re2` 移窗补拍不会触发，不能用该路径解释。
- 修改（仅 App 侧诊断文本压缩，不改宿主模糊下发规则）：
  1. `IslandOverlayService.compactBlurProbeForTimeline()` 从宿主全文提取 `[tag]`、`N区✓/✗`、`根x,y`、首个 `[l,t,r,b]` 与短原因，压到时间线 46 字预算内，例如 `[补240ms] 2区✓ 根0,126 [760,0,1640,159角79]`；解析失败时回退原文前 46 字。
  2. `ACTION_HOST_BLUR_PROBE` 写入 `IslandTapDiag` 的 detail 改用压缩短行；`IslandPrefs.KEY_HOST_BLUR_PROBE` 与测试台状态卡仍保留宿主全文（220 字），完整诊断不受影响。
- 不变：`RowBlurRegions` 坐标/圆角/alpha/pulse、`InboxPanelView` 同步与补拍时序、`HostInboxPanel` 25 次补刷、测试数据集和按钮；未获 Git 指令不 commit/tag/push。
- 待确认的下一诊断项（本版未改）：稳定 2~3 秒后模糊消失时，宿主补刷循环是否因 `rowsMoving()`/`isShowing()`/签名去重而停止；`MediaGlassDrawable` 包装链是否在后续重绘中把 live 中心改为透明/快照回退。若用户同意，下一版只加“在屏期间低频心跳强制复贴 + 跳过原因计数”，或直接验证“定时重建面板 SurfaceControl”，不先改坐标口径。
- 版本：`BuildTag.DIAG_BUILD=dev-1352`；改前/改后源码与规格备份至 `回溯点 dev-1352/`。
- 构建记录：dev-1352 离线 `assembleRelease` 成功，zipalign 4B 后使用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1352.apk`，1,994,143 字节，SHA256 `0932bddb4a99ceda973808cfc72837c371c34e64fff9f701a15e5da57767ce13`。需重装并重启 SystemUI/手机后验收。


## §19.524 dev-1353：小面板稳定期模糊只读心跳（不改下发/材质规则）

- 用户确认（2027-01-01）：07:29 dev-1352 测试台场景为“短暂有模糊后消失”；下一版优先做只读心跳诊断，不直接改坐标、圆角、补拍、脉冲或材质口径。
- dev-1352 07:30:37 完整诊断证据：`小面板区史 横末=381410737 retry ... root=2400x525 scr=0,126 rows=3 ... bg=MediaGlassDrawable ... 区=[760,0,1640,159 角79] [760,175,1640,334 角79] [760,350,1640,509 角79]`；可见历史为 `381407718 push → 381407895 retry(+177ms) → 381408645(+927ms) → 381409430(+1712ms) → 381410137(+2419ms) → 381410737(+3019ms)`。这说明：
  1. 补刷循环在动画/`rowsMoving()` 跳拍后仍持续到约 3 秒，不能据测试台相同文本去重后的日志条数判断“240ms 后任务已停”；
  2. 最后一次真实 `setBlurRegions` 成功约在 3 秒，之后现有 25 拍循环结束；用户肉眼“稳定后消失”的时间窗与停止周期复贴相邻，但尚不能证明 SF 因停止重发而回收区域；
  3. 行背景在宿主区史中仍为 `MediaGlassDrawable`，需要在稳定期继续记录其内部是否包着 `GlassPillDrawable`、行/列/根 alpha、退场/快照标记和签名状态。
- 本版新增（全部只读，不调用 `setBlurRegions`、不清空区域、不替换背景、不改变补拍时序）：
  1. `RowBlurRegions` 增加进程内计数/时间戳：`applyCount`、`lastApplyAt`、`lastApplyTag`、`lastApplyReason`、`clearCount`、`lastClearAt`，仅记录 `applyOn()` 成功下发与 `clearOn()` 清空。
  2. `InboxPanelView.scheduleBlurHeartbeat(trigger)` 在宿主面板每次 `HostInboxPanel.pushRowRegions()` 后安排 `500/1000/2000/3000/3800/5000ms` 六个只读快照（3800ms 用于抢在测试台删行后约 4.7s 自动收起前）；新推送取消旧心跳，`hideNow()` 取消未执行心跳。
  3. 快照正文 `逐行心跳(<ms>,<trigger>)：...` 包含：显示/hiding/regionOn/systemRegionBlur、`rowsMoving` 与 `motionEnd/swipe` 子状态、根/列 alpha、根屏坐标与尺寸、签名 `空/同/变`、距上次成功下发毫秒数/tag/reason/累计次数、距上次清空毫秒数、前两行背景类（`MediaGlass→GlassPill[...]` 反射展开一层）、行 alpha/translation、`exit/fade` tag、`getClipBounds` 裁切尺寸与直接父容器类。07:33:17 dev-1352 诊断另见 `界B交[B0 交[760,126 880x33] 磁]`、`B活区 ... 880x33`，即材质/边界链曾只剩顶部 33px 交带；心跳的裁切/父容器字段用于验证该现象是否发生在宿主小面板行上。
  4. 心跳经 `IslandBridge.hostBlurProbe` 直连回传 App：写入 `KEY_HOST_BLUR_PROBE` 与完整诊断；测试台 BLUR 时间线压缩为 `[心3000] 3行 移0 龄... MediaG` 一类短行，状态卡保留前 220 字。
- 明确不做：不把心跳变成强制复贴；不延长/缩短现有 25 次补刷；不把 `MediaGlassDrawable` 改回 `GlassPillDrawable`；不改本地坐标、胶囊圆角、pulse、窗口位移和横竖屏口径。若心跳显示 3 秒后 `龄` 增长同时画面消失，再单独提“低频保活复贴”规格修改并经用户确认；若 alpha/exit/fade/包装层异常，则按材质链路由另一条规格修复。
- 版本：`BuildTag.DIAG_BUILD=dev-1353`；改前/改后源码与规格备份至 `回溯点 dev-1353/`。
- 构建记录：dev-1353 离线 `assembleRelease` 成功，zipalign 4B 后使用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1353.apk`，1,994,143 字节，SHA256 `5dbfcfb14ba0263492231d95543d5d3894558deb7e6385a00b103a43db0edc83`。需重装并重启 SystemUI/手机后验收。


## §19.525 dev-1354：心跳增加 3800ms 收窗前采样

- dev-1353 初版安排 `500/1000/2000/3000/5000ms`，但 07:20/07:29 测试台删行后约 4.7s 即整组到点收起，`hideNow()` 会取消未执行心跳，5000ms 点通常抓不到。dev-1354 仅在同一只读心跳序列中增加 `3800ms` 采样并保留 5000ms（若面板仍在），不改模糊下发、补刷、材质、坐标或隐藏计时。
- 版本：`BuildTag.DIAG_BUILD=dev-1354`；改前/改后源码与规格备份至 `回溯点 dev-1354/`。
- 构建记录：dev-1354 离线 `assembleRelease` 成功，zipalign 4B 后使用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1354.apk`，1994143 字节，SHA256 `7e29bf2205cf894e86009be6d0f13b54f2a70b97c79c18d97d26078199f59b79`。需重装并重启 SystemUI/手机后验收。


## §19.526 dev-1355：只读冻结完整心跳史/事件史/GP drawDiag，并让宿主界面注入自报“当前模糊坐标”

- 触发：dev-1354 07:49:25 完整诊断只有一条 `逐行心跳(3800ms,push3)`（宿主自检只保存最后一条 `hostBlurProbe`，500/1000/2000/3000ms 心跳被覆盖）；用户明确 07:48 复测“1–2 秒内消失”（早于 3 秒补刷结束，排除“停了补刷就消失”作为唯一解释），并选择先出只读 dev-1355。
- 修改（仍然只读，不调用额外 `setBlurRegions`、不清空、不换背景、不改坐标/圆角/pulse/补拍时序/隐藏计时）：
  1. `RowBlurRegions` 增加诊断环形历史：`diagEvents`（最多 80 条，`apply/clear/skip` 事件）、`heartbeatHistory`（最多 8 条完整心跳），新增 `recordEvent/recordHeartbeat`；`applyOnImpl()` 成功时保存 `lastApplySig/lastApplyRects`（末次真实提交的区数组）。`panelTraceSummary()` 末尾追加 `事件史=` 与 `心跳史=`，导出后仍可看到全部采样点。
  2. `HostInboxPanel.pushRowRegions()` 的 25 拍 `postDelayed` 与 `watchRowLayout` 在原来直接 return 的分支补记 `skip retry t=N ms=M rowsMoving/empty`、`skip layout rowsMoving`，区分“真的没跑”与“跑了被拦”。
  3. `InboxPanelView.buildBlurHeartbeat()` 增加：当前实时计算的计划区（只读 `RowBlurRegions.peekCurrentPlanText()`，输出 `签=xxxxxxxx 区=[...]`，与 `lastApplySig` 对比形成 `同签/变签` 的区数组证据）；`末下区=[...]`；每行 `显/附`；`GP全局[path/板绘/缺帧]`；`GlassPillDrawable.drawDiag` 截断从 36/48 字放到 170/180 字；心跳函数本身写入 `RowBlurRegions.recordHeartbeat()` 后再直连回传。
  4. 宿主界面注入自报“当前模糊坐标”：指宿主每次心跳时以实际行视图现算一遍本地坐标区数组（`现区`）和上一次真正提交的区数组（`末下区`）及签名，两者都进心跳正文；不需要 App 侧计算。系统 `setBlurRegions` 没有 getter，无法回读 SF 内部状态，因此“当前”以注入进程现算 + 末次成功提交为准。
- 版本：`BuildTag.DIAG_BUILD=dev-1355`；改前/改后源码与规格备份至 `回溯点 dev-1355/`。

- 构建记录：dev-1355 离线 `assembleRelease` 成功，zipalign 4B 后使用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1355.apk`，1994143 字节，SHA256 `5b1788fac2b860db26754bee16d7b7f0a779ad9e28b43b15446e6f017bd2eee6`。需重装并重启 SystemUI/手机后验收。


## §19.527 dev-1356：宿主自检/心跳上报精简（不删测试数据）

- 触发：用户 2027-01-01 明确「把测试数据改到精简测试里」并选择“精简的是宿主自检上报”：测试台数据（应用小胶囊等）保持不变，只压缩宿主回传给 App 的诊断文本体积。
- 修改（只改诊断文本构造，不改模糊下发/坐标/材质/测试数据）：
  1. `InboxPanelView.compactGp()` 将 `GlassPillDrawable.drawDiag` 压成短键值：`L/F/N/E/G/P/B/帧/T/A/K/b/r`（live/fake/lens/edge/gpu/path/full/帧可用/tint/a/keep/band/r），不再整段 170 字回传；`MediaGlassDrawable` 缩写为 `MediaG`。
  2. 心跳中 `末下区` 改为 `末区`（末次真实提交区数组）；当签名为 `同签` 时 `现区=同`，仅 `变签/空签` 才附 `现区=签=… 区=[…]`（限 150 字）；`GP全局` 改为 `GPg[P… 板… 缺…]`。
  3. `RowBlurRegions.heartbeatHistory` 单条截断从 900→620 字，`心跳史=` 输出从 6200→4300 字；事件史/心跳史保留。
- 版本：`BuildTag.DIAG_BUILD=dev-1356`；改前/改后备份至 `回溯点 dev-1356/`。
- 构建记录：dev-1356 离线 `assembleRelease` 成功，zipalign 4B 后使用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1356.apk`，1994143 字节，SHA256 `48685121876d843c29c39c8b6779397c5280ea3dcd1af89e2295c4f0b82b75f2`。需重装并重启 SystemUI/手机后验收。


## §19.528 dev-1357：精简诊断附带小面板模糊测试尾史

- 触发：用户在 A/B/C 方案中确认 A——把测试台小面板的模糊诊断数据带进精简诊断；不减少测试假数据，不改模糊坐标、补刷、材质、心跳调度和面板时序。
- 背景：dev-1356 08:03 横屏日志只能在测试台实时时间线看到截断的 `心500ms ... GP(L1`；导出的精简诊断不含 `小面板区史/心跳史/事件史`，且导出时面板已收起（`a=0.00`、`行区域=透明暂不糊`），无法定位 1–2 秒内消失瞬间。
- 修改（只读诊断）：
  1. `RowBlurRegions.PanelSlot` 增加 `lastTraceAt/orientation`，按最后一次真实下发轨迹选择横/竖槽。
  2. 新增 `compactPanelTraceSummary()`：输出当前方向、下发/清空计数与龄、末次 tag/原因/末区、压缩末迹、最后 2 条心跳（抽取行/显藏移/alpha/根屏/签名/龄/末区/现区/GPg/首行背景）和最后 6 条事件；总长度限制 1800 字，字段间不使用完整诊断的 `｜` 分隔，便于 App 端正则截取。
  3. 宿主完整自检在 `小面板区史` 后新增 `小面板精简史=`；完整 `事件史/心跳史` 保持不变。
  4. 精简诊断在 `LiveReserve.briefDiag` 后新增 `小面板测试尾史：`，仅截取宿主 `小面板精简史` 到下一宿主字段前；旧宿主无该字段时不显示。
- 版本：`BuildTag.DIAG_BUILD=dev-1357`；改前/改后源码与规格备份至 `回溯点 dev-1357/`。
- 构建记录：离线 `:app:assembleRelease` 成功，zipalign 4B 后使用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）完成 v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1357.apk`，1969372 字节，SHA256 `283988d2d89cfb2011ea2432491e47616666fa4e23ceecf4196df65b1860f7a0`。需重装并重启 SystemUI/手机后复测。

## §19.529 dev-1358：心跳补屏幕坐标/跨窗开关/帧源帧龄，宿主注入自报系统模糊坐标 + SF 只读探针

- 触发：用户 2027-01-01 确认「全部做，找到问题」——按 §19.528 后的 4 条拟改项执行，全部为只读诊断，不改任何模糊下发、坐标、圆角、采样、字色、补拍或隐藏时序。
- 背景（dev-1357 实测）：08:23 局 4 行、窗口 y=126（上方无音乐大胶囊）磨砂整块缺失；08:45 局 2 行、窗口 y=307（上方有音乐大胶囊）磨砂正常。dev-1347 21:23 也有「y≈307 有糊 → 音乐收走面板上移到 y=126 没糊」的同类现象。心跳里下发成功、签名、alpha 都正常，缺的是「系统侧此刻是否真持有/是否允许跨窗模糊」的证据。
- 修改（只读诊断）：
  1. `RowBlurRegions`：`RegionPlan` 增加 `screenRects`（每区本地坐标 + 根屏，换算为屏幕坐标，最多 4 条）；成功下发时同步保存 `lastApplyScreenRects`。心跳新增 `屏区=[…]` 与 `lp=x,y,WxH`（LayoutParams 请求窗位/尺寸），和 `根屏=` 一起区分「我们以为的窗位」与「实际窗位」。
  2. `InboxPanelView`：心跳新增 `跨窗=1/0`（直接调 `WindowManager.isCrossWindowBlurEnabled()`）；attach 时注册 `addCrossWindowBlurEnabledListener`，开关翻转时用 `RowBlurRegions.recordEvent("xblur", "跨窗模糊=开/关")` 记带时间戳事件，`stopRowRegions()` 反注册。心跳新增 `帧=条/位/无/<龄>ms`（`GlassSnapshot.stripFresh()` 判定条带，否则退回 bitmap，带帧龄）。
  3. `RowBlurRegions.compactHeartbeat()` 改为约 160 字/条：`{ms}/{触发} 行 移 签 跨 帧 屏 lp 龄 因 清 屏区 末`，去掉逐行父链长文本；`compactPanelTraceSummary()` 保留最后 5 条心跳（标签 `心跳5=`），末迹限 220、头部末区限 120，总长仍裁到 1800 字。`recordHeartbeat` 单条存长 620→720，保证新增字段后的 `末区` 不被截掉。
  4. 新增 `SfBlurProbe`（App 进程）：收到宿主 `心跳(2000ms` 回传时（5 秒冷却、后台线程、8 秒超时、root）抓一次 `dumpsys SurfaceFlinger`，按图层名 `bubblecapsule_panel`/`bubblecapsule` 找 layer 块并摘出含 `blur` 的行（`blurRegions/backgroundBlurRadius`），连同全库 blur 行计数一起落进 `SfBlurProbe.text`，同时记 `SFBLUR` 事件。宿主 SystemUI 进程不跑 su（dev-727 被反复杀）。系统 `setBlurRegions` 没有 getter，这是唯一能回读 SF 侧实际持有区域的途径；若该 ROM 的 dump 无 blur 字段，文本会明确写 `blur=无/全库blur行=0`。
  5. 精简诊断在 `小面板测试尾史：` 后新增 `小面板SF探针：`（≤420 字）；完整诊断在 `逐行区域：` 后新增 `SF模糊探针（N次）：`（≤600 字）。
- 明确不做：不改坐标空间（仍为本窗本地坐标）、不改半径/圆角/alpha/tint、不延长补刷、不新增复贴、不把探针结果接入任何判定。
- 版本：`BuildTag.DIAG_BUILD=dev-1358`；改前/改后源码与规格备份至 `回溯点 dev-1358/`。
- 构建记录：离线 `:app:assembleRelease` 成功，zipalign 4B 后用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1358.apk`，1969372 字节，SHA256 `616ca13e5bf24d50dfe2dccff5c21ee277c322305712d572623ecb9b8c111cb2`。需重装并重启 SystemUI/手机后复测。

## §19.530 dev-1359：音乐盒/唱片盒有未读消息时叠加顺时针应用图标环并显示盘心数字

- 触发：用户 2027-01-01 明确规则「有消息时，唱片盒或者音乐盒上面都需要叠加顺时针图标环」，并在确认拟改条目时补充「数字需要显示」。按此前约定先列拟改条目（§12.2 形态表、§19.514 口径修正、几何沿用圆形公式、盘心数字）经用户确认后实施。
- 改动（仅 `FlowerView.kt` 一处绘制逻辑 + 规格）：
  1. `drawPill()`（音乐盒）：画完唱片后，当 `badge > 0` 时在唱片盘上调用 `drawIconRing(canvas, cx, cy, discR, iconAngle)` 画顺时针应用图标环（`discR = 0.49×高`，与圆形花半径同值；iconSize=0.40R、环半径 `R−iconSize/2−0.12×iconSize`，图标直立，与逆时针 `discAngle` 唱片反向转，最多 6 个）。`badge = 0` 时仍不画环（沿用 dev-1343 防残留口径）。
  2. 新增 `drawCenterBadge(canvas, cx, cy, radius)`：白圆底（`GlassPlate.hubColor`）+ 淡边（`hubRimColor`）+ 深色数字（`badgePaint`，字号 `hubR*1.25`，`hubR=radius*0.24`）。圆形分支（应用盒/唱片盒）与胶囊分支（音乐盒）共用；**唱片盒由原来“唱片上直接画深色字（深底深字看不见）”改为白圆底＋数字**，保证数字可见。
  3. `drawPill` 画 `drawRecord` 期间仍临时把 `badge` 按 0 传，避免 `drawVinylRecord` 兜底路径重复画一次数字；随后按 `badge > 0` 画环和数字。
  4. 规格 §12.2 三形态表更新：唱片盒/音乐盒补「badge>0 叠加顺时针图标环 + 盘心数字」；§19.514 前加口径修正注记（其“不画图标环”只对 badge=0 成立）。
- 不变：`badge=0` 时 `StatusBarIsland.setBadge` 清空图标列表的残留修复、图标大小/间距公式、旋转速度（唱片 7.2s/圈逆时针、图标环 9.5s/圈顺时针）、三形态切换时机（`setPill(mediaLive)`）、点击热区、烧屏防护；无任何模糊/坐标/诊断改动。
- 版本：`BuildTag.DIAG_BUILD=dev-1359`；改前/改后源码与规格备份至 `回溯点 dev-1359/`。
- 构建记录：离线 `:app:assembleRelease` 成功，zipalign 4B 后用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1359.apk`，1969372 字节，SHA256 `88bcd26fee3e57a765ad576bed0835b92c2dc072d1f67b8a29067d9260a66402`，dex 含 `dev-1359`。需重装并重启 SystemUI/手机后复测：音乐在播且有未读消息时，顶部音乐盒/唱片盒上应出现顺时针图标环与未读数字；消息清空后（badge=0）环和数字应消失。

## §19.531 dev-1360：SF 探针抓全 blurRegions 区块数值 + 下发上下文，触发改为任意逐行心跳

- 触发：用户 2027-01-01「继续」——同意按 §19.530 后助手提出的只读诊断项（把 dev-1358 `SfBlurProbe` 里被截断的 `blurRegions { ... }` 后续内容抓全），用于核对 SF 侧实际持有的模糊区域坐标与 App 下发是否一致。
- 背景（dev-1359 09:34:26 诊断）：SF 探针首次成功：`Layer [131188] bubblecapsule_panel#131188` 区块 `blurRegions.size()=4`、`backgroundBlurRadius=0`、`alpha=1.000000 blend=PREMULTIPLIED`——证明 `setBlurRegions` 事务确实挂到 SF 图层。但每行截 150 字，`blurRegions {` 之后的 bounds/圆角/alpha 数值被丢弃，无法与 App 侧 `末区/屏区=[760,0,1640,159 角79] …` 对比；且该局 App 只下发 3 区（3 行），SF 却报 4 区，需看具体区域数值判断是否为 SF 侧残留旧区域。
- 修改（只读诊断，不改任何模糊下发/坐标/材质/时序）：
  1. `SfBlurProbe.probe()`：layer 块边界从固定 140 行改为「从 layer 名行起到下一条 `Layer [..]` 头为止（上限 400 行）」；新增 `extractRegionBlock()` 抓取 `blurRegions { ... }` 整块（兼容单行与多行块，压空白、去重、每行截 120 字、整块上限 520 字、最多 20 行），后缀回退为 `blurRegions.size()` 后 8 行；`blurRegions.size()` 值单列为 `区数=N`；blur 行去重后限 300 字；全库示例行截 70 字。
  2. `SfBlurProbe.request()`：抓 SF 前冻结 App 侧上下文 `时[apply#N 龄=xxms 清=M 区=...]` 放在文本最前，便于对照「SF 区数/区块」与「本次下发区数/区数组」；结果前缀与诊断文本长度：精简诊断 `小面板SF探针：` 截 420→900 字，完整诊断 `SF模糊探针（N次）：` 截 600→1400 字。
  3. `IslandOverlayService`：`ACTION_HOST_BLUR_PROBE` 里 SF 探针触发条件由 `心跳(2000ms` 改为任意 `逐行心跳(`（仍保留 5 秒冷却，面板刚展开即可抓一帧 SF 状态，一次展开最多抓 2 次：首拍与 5s 后）。
- 明确不做：不改坐标空间（仍为本窗本地坐标）、不改半径/圆角/alpha/tint、不改补刷/补拍/心跳调度、不把探针结果接入任何判定、不新增 SF 侧写入。
- 版本：`BuildTag.DIAG_BUILD=dev-1360`；改前/改后源码与规格备份至 `回溯点 dev-1360/`。
- 构建记录：离线 `:app:assembleRelease` 成功，zipalign 4B 后用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1360.apk`，1969372 字节，SHA256 `281ccca4ee839edec8874146e7a244a9e483bf4ce1dcded05fee30ff82bc437e`，dex 含 `dev-1360`。需重装并重启 SystemUI/手机后复测：在横屏 QQ 飞车守护下展开小面板（y=126 失败现场）后收起并导出完整诊断，查看 `小面板SF探针` 的 `区数/区块` 是否与 `末区/屏区` 一致。

## §19.532 dev-1361：修 SF 探针区块误匹配 + 宿主心跳上下文（App 侧计数恒 0）

- 触发：用户回传 dev-1360 09:45:27 诊断（未附文字）。解读发现两处探针缺陷，均为只读诊断修正，不改模糊链路。
- dev-1360 实测：
  1. `小面板SF探针：时[apply#0 龄=-1ms 清=0 区=] 区数=3 区块[< 0, 0, 0, 1 >] … blurRegions.size()=3 … blurRegions {`。其中 `区块` 抓到的是 `color{< 0,0,0,1>}` 的颜色值——提取器把「同一行里既有 `color{` 又有 `blurRegions.size()`」的 size 行误当成 `blurRegions {` 块开头。
  2. `时[apply#0]` 恒为初始值：`SfBlurProbe` 跑在 App 进程，而 `RowBlurRegions` 的实际下发发生在宿主 SystemUI 进程，App 进程内的计数/末区永远是 0/空。
  3. 有效信息：横屏 QQ 飞车守护局（09:44:51 前后）宿主尾史 `向=横 发=35 根=2400x525 屏=0,126 行=3 已下发 3 区（成功）坐标=本地`，5 拍心跳全部同签、`跨=1`、帧龄 17–135ms、`屏区=[760,126,1640,285]`；SF 图层 `bubblecapsule_panel#132225` 可见、alpha=1、`blurRegions.size()=3`、`backgroundBlurRadius=0`。即事务与区域数量在 SF 侧成立，但具体 bounds 数值仍未取到，无法判定坐标是否被按别的空间解释或区域是否为旧值。
- 修改（仅 `SfBlurProbe.kt`、触发处与诊断截断长度）：
  1. 块开头改为精确正则 `blurRegions\s*\{`，不再用「同行含 `{` 与 blurRegions」判定；花括号配对收集（兼容单行块与嵌套块），跳过纯括号行、去重，最多 48 行/1100 字。
  2. 若配对块无 3 个以上数字（Flyme 可能用别的 dump 结构），自动追加 size/开头行之后 14 行原文（前缀 `尾:`），保证下一版能看到真实字段名与数值。
  3. 新增 `几何[...]`：摘 layer 块内首条含 `crop=`/`sourceCrop` 的行（≤140 字），核对 SF 侧图层裁剪尺寸。
  4. `request()` 增加 `hostHeartbeat` 参数，由 `IslandOverlayService` 把触发探针的宿主 `逐行心跳(...)` 原文带入；`parseHostHeartbeat()` 抽 `ms/触发、行数、次、清次、跨窗、帧、根屏、lp、屏区、末区`（≤约 300 字），替换误导性的 App 侧 `apply#0`。
  5. 精简诊断 `小面板SF探针：` 截断 900→1800 字；完整诊断 `SF模糊探针` 1400→2600 字。
- 明确不做：不改坐标空间、半径、圆角、alpha、补刷/脉冲/心跳调度；探针仍只读、仅 App 进程 root、5s 冷却。
- 版本：`BuildTag.DIAG_BUILD=dev-1361`；改前/改后源码与规格备份至 `回溯点 dev-1361/`。
- 构建记录：离线 `:app:assembleRelease` 成功，zipalign 4B 后用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1361.apk`，1973468 字节，SHA256 `d97beca9763b6509fe1e5145dcd549fccb8d0e1f238143ec176dce262465db84`，dex 含 `dev-1361`。复测仍需在横屏 y=126 失败现场展开小面板并尽量同时截图，收起后导出完整诊断。

## §19.533 dev-1362：运动帧 SF 探针 + geom 全量 + clear 来源 + 心跳运动字段（只读诊断）

- 背景：dev-1361 09:53 诊断首次拿到完整 SF 单区 `{radius=15u, cornerRadii=[79.5×4], alpha=1, rect=[760,0,1640,159]}`，宿主 5 拍同签、`跨=1`、帧龄 11–135ms、`屏区=[760,126,1640,285]`；AOSP master 源码核对 `setBlurRegions` 区域为 layer 本地坐标（`LayerSnapshotBuilder` 原样复制、`LayerFE` 设 `blurRegionTransform=localTransformInverse`、`SkiaRenderEngine` 先 concat `positionTransform` 再 concat 逆变换逐区绘制），与当前 `getLocationInWindow` 提交一致。用户回传的进程日志（pid=24056/6143）显示删行补位动画期间区域 Y 在 `175→99→49→0` 追帧、面板隐藏前出现 `空签` 与 clear；09:52:59 深色游戏截图主体均值约 (72,73,81)，无法区分「模糊未合成」与「深色背景下 tint/底板观感变弱」。
- 结论先行：本版**不改任何模糊/材质/坐标/节拍规则**，只补四类只读证据，用于把坏帧瞬间、删行动画、clear 来源与 SF geom 对齐。
- 修改：
  1. `SfBlurProbe` 几何摘要由「首条 crop 行（≤140 字）」改为按 dump 顺序摘全 `geomLayerBounds/geomContentCrop/geomCrop/geomLayerTransform/geomParentTransform/geomBufferTransform/geomUsesSourceCrop/geomBufferUsesDisplayInverseTransform/sourceCrop/composition type/isSecure/geomLayerTransformHint`（去重、≤14 行、700 字）；blur 行尾摘 260→300 字；`SFBLUR` 事件落盘 300→500 字。
  2. `SfBlurProbe.parseHostHeartbeat` 增补 `移/签/根高/首行 t(x,y)、a、裁(WxH)`（取心跳 `｜` 后第一段），触发原因区分 `逐行心跳` 与 `运动帧`。
  3. `RowBlurRegions.clearOn(root, why)` 增加来源参数，新增 `lastClearReason`；`markCleared(why)` 写入事件史 `clear #N 来源`；`clearSystemBlurOn` 成功记 `sysclear` 事件，旧 `clear(window, why)` 记 `clearWin`。调用点来源：小面板 `撤回模式/无可见行/refresh开关关/摘窗stop/进撤回层`、`HostInboxPanel` `宿主未接管退场`、`HostRowWindow` `大行摘窗/大行空视图/大行开关关/大行透明`。精简尾史头部 `清=N` 改为 `清=N/来源`。
  4. `compactHeartbeat` 在 `移=1` 或 `变签/空签` 拍追加 `移tx,ty/行a/裁WxH` 与 `根高`（停稳同签拍不增体积），单拍上限 170→230 字；`compactPanelTraceSummary` 总上限 1800→2200 字。
  5. 运动帧触发：`InboxPanelView.syncRowRegions` 成功下发后，若 `rowsMoving()||swipeAnimating`，经 `maybeMotionBlurProbe()` 节流（宿主侧 1500ms）发送 `运动帧` 心跳文本；App 侧 `IslandOverlayService` 仍统一走 `SfBlurProbe.request`，**保留 5s 冷却、仅 App 进程 root、8s dumpsys 超时**，不新增任何绘制或事务。
  6. 诊断截断：精简诊断 `小面板测试尾史` 1800→2200、`小面板SF探针` 1800→2800；完整诊断 `SF模糊探针` 2600→4000。
- 明确不做：不回退/重开屏幕坐标方案（dev-1347/1348 已真机失败回退）；不改半径 15u/圆角 79.5/alpha；不改删行补刷节拍、淡出快照底板 `rowFadePlate`、字色切换时的玻璃 tint/底色；这些若要改需另列规格项经用户确认。
- 复测指引：横屏守护局复现「只剩顶部紫带」时尽量停留在亮背景动态画面 2–3s 并录屏；删行/移窗动画会自动尝试触发运动帧 SF 探针（受 5s 冷却限制）；收起通知/控制中心后导出精简+完整诊断，重点看 `几何[...]` 的 crop/layerTransform、心跳 `移t/行a/裁/根高`、事件史 `clear #N 来源` 与 `因=运动帧` 的 SF 区块时间对齐。
- 版本：`BuildTag.DIAG_BUILD=dev-1362`；改前/改后源码（8 个 kt）与规格备份至 `回溯点 dev-1362/`。
- 构建记录：离线 `:app:assembleRelease` 成功（首次因 KDoc 内 `geom*/` 的 `*/` 提前闭合注释失败，已改文字），zipalign 4B 后用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1362.apk`，1973468 字节，SHA256 `51444d4c752d07cbc4d8c0ae385ccdf95e9a81bb12dbcdcdbe7984ff30e0456a`，dex 含 `dev-1362`。未 commit/tag/push。

## §19.534 dev-1363：自家注入窗媒体包装只读取证（不改绘制/包装/材质规则）

- 背景：dev-1362 11:58:11 精简诊断（SF `blurRegions.size()=7`、本地坐标 `[760,0,1640,159]`、`cornerRadii=79.5×4`、`alpha=1.0`、层 `bubblecapsule_panel`）与 4 张截图、09:57 旧日志合看：SF 逐行 backdrop blur 位置/圆角/数量全部正确，异常帧行主体确实透出模糊背景，缺的是模块自绘的行底板 `GlassPillDrawable`；异常帧每行只剩行顶 30–32px 平色紫带（颜色≈正常胶囊主体色、无顶部高光/描边），同秒正常/异常可翻转（图3 vs 图4），09:57 相邻心跳行底类名在 `GP(...)` 与 `MediaG>GP(...)` 间来回切 ⇒ 行底色被 ShadeGlassSkin 包成 `MediaGlassDrawable(orig=GlassPillDrawable)` 后走 B 模糊路径把整颗 GP 顶掉。「大胶囊在场正常、划走才坏」对应 `HostInboxPanel.rebaseAfterHostBigHidden` 移窗 + `forceRowRegionsNow("宿主移窗后重贴")` + `schedulePostMoveReapply` 补拍 + `repaintColumnRows` 重挂行底的窗口期。
- 结论先行：本版**只加只读取证字段，不改任何绘制、包装、拆包、坐标、材质、节拍规则**（用户指示「先出诊断」）。
- 修改（全部只读）：
  1. `ShadeGlassSkin.isOwnCapsuleWindowView(v)` / `ownWindowTitle(v)`：沿父链到窗口根，读 `WindowManager.LayoutParams.title` 是否以 `bubblecapsule_` 开头（小面板 `bubblecapsule_panel` / 承载行 `bubblecapsule_carrier` / 花窗 `bubblecapsule_flower` 等）。
  2. `wrapMediaView(bg,candidate)`：命中自家注入窗只累计 `ownWrapBlockCnt` 并记 `ownWrapBlockInfo`（类名@窗 title 尺寸 原底类名 候选类名），**不返回、不拦截**，照原逻辑继续包装；前 3 次写 `traceKey("自窗裹到 …")`。
  3. `restoreBadMediaWraps()`：自家注入窗已被包成 `MediaGlassDrawable` 只累计 `ownStillWrapped` / `ownStillWrappedInfo`（裹中@title 尺寸 原类名），坏包判定保持原 `isInNotificationRow` 口径不变。
  4. `MediaGlassDrawable.draw`：宿主是自家注入窗时调 `ShadeGlassSkin.noteOwnMediaPath(host, orig)`（200ms 节流记 `@title 尺寸 原类名 裹=`），绘制路径不变。
  5. `scanMedia(root)` 记录扫描根 `mediaScanRootInfo = 类名 宽x高@窗title`，核对是否会扫进自家注入窗。
  6. `ShadeGlassSkin.summary()` 最前新增 `自窗[裹扫N 裹中N 媒绘N 扫根=… 裹扫末=… 裹中末=… 媒末=…]`；精简诊断「通知/QS玻璃」前 300→480 字。
  7. `InboxPanelView.applyPillBackground`：重挂行底前若原底既不是 `GlassPillDrawable` 也不是 `StylePlateDrawable`，只累计 `rowBgResetCnt` / `rowBgResetInfo`（类名→GP 尺寸@时刻），随后照旧重挂；心跳 `GPg[...]` 末增 `底重置N:末条`。
  8. `RowBlurRegions.compactHeartbeat`：新增 `底=bg类名(首行)` 与 `底置=N`（心跳原文 `bg=describeBlurBg(...)` 与 `底重置N`），`屏区` 95→46 字、单拍上限 230→280 字、`compactPanelTraceSummary` 总上限 2200→2700；精简诊断 `小面板测试尾史` 2200→2700。
- 明确不做：不禁止/不拆 `MediaGlassDrawable` 对 `bubblecapsule_*` 行的包装（拟改口径已列，待真机诊断确认后经用户确认再开）；不动 `GlassPillDrawable` 绘制分支、`RowBlurRegions` 下发、`rowFadePlate`、移窗补拍节拍。
- 复测指引：横屏守护局复现「只有小胶囊（大胶囊已划走）」时停留 1–2s 再截图；收起通知/控制中心导出精简诊断，重点看 `自窗[裹扫/裹中/媒绘/扫根/裹扫末/裹中末/媒末]`、心跳 `底=GP(…)` 还是 `底=MediaG>GP(…)`、`底置N`、以及 SF 探针是否仍 7 区。
- 版本：`BuildTag.DIAG_BUILD=dev-1363`；改前/改后源码（5 个 kt：BuildTag/ShadeGlassSkin/InboxPanelView/RowBlurRegions/MainActivity）与规格备份至 `回溯点 dev-1363/`。
- 构建记录：离线 `:app:assembleRelease` 成功，zipalign 4B 后用正式 island 证书（SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）v2/v3 签名；APK `气泡胶囊 1.06.18 dev-1363.apk`，1977564 字节，SHA256 `0f052648e976453a4490871ab2d933eb17825f1e32ddb14d36c6b96c61db2937`，dex 含 `dev-1363`。未 commit/tag/push。


## §19.535 dev-1364：禁止 QS 磁贴换底钩子把自家注入窗行当白卡包玻璃（根因修复）

- 背景：dev-1363 12:29:19 精简诊断 `自窗[裹扫0 裹中0 媒绘1439 … 媒末=@bubblecapsule_panel 880x159 原=GlassPillDrawable 裹=false]` + 心跳常态 `MediaG>GP(…)`、`底置6`。源码核查：`wrapMediaView`/`ensureOneTarget` 均登记 `mediaWraps`，与 `裹=false` 矛盾；实际入口是全局 `View.setBackground/setBackgroundDrawable` after 钩子 `onTileBackgroundChanged(v)`（dev-1171）的通用浅底白卡分支 `isMainQsCoverCandidate(v, cur)`：行是 880x159 非文字控件、`isQsLightCardDrawable(GlassPillDrawable)` 因类名含 `Drawable` 返回 true、且 `v.isShown` 为真（面板窗自身可见，与 QS 是否展开无关），于是 `wrapQsTile(row, GP)` 构造 `MediaGlassDrawable(v, orig=GP, v)` 并登记 `qsTileSaved/qsTileTargets`（不写 `mediaWraps`）。行随即被当作主 QS 磁贴（`isMainQsBoundaryHost=true`）走横屏 x≥1200 界裁 + zone="磁" B 模糊/AGSL 边带，把整颗 `GlassPillDrawable` 顶掉；`repaintColumnRows` 重挂 GP 后钩子又包回，对应 `底置6` 与 `GP↔MediaG>GP` 翻转。
- 结论先行：本版**只做两件事**——① 自家注入窗（`bubblecapsule_*`，`isOwnCapsuleWindowView`）不进入 QS 磁贴换底/包裹/扫描链；② 已被误包的行就地还原原底并摘出 qs 名单。不改任何模糊半径/圆角/坐标/材质/淡出/节拍规则，主 QS 磁贴（`NotificationShadeWindowView` 内）路径不变。
- 修改（`ShadeGlassSkin.kt`）：
  1. 新增诊断计数 `ownQsSkipCnt/ownQsSkipInfo`（`noteOwnQsSkip`，200ms 节流）与 `ownQsUnwrapCnt/ownQsUnwrapInfo`；`summary()` `自窗[...]` 追加 `钩拦N 摘N 钩末=… 摘末=…`。
  2. 新增 `releaseOwnQsWrap(v, why)`：宿主底为 `MediaGlassDrawable` 或登记在 `qsTileSaved/qsTileTargets` 时，先从 `qsTileSaved` 移除、从 `qsTileTargets` 移除该 v；若当前底是 `MediaGlassDrawable` 则用 `tileBgSelf` 自保护把 `v.background` 还原为 `cur.orig`（即原 `GlassPillDrawable`）并 `invalidate`，计 `摘N`。
  3. `onTileBackgroundChanged(v)` 最前：`isOwnCapsuleWindowView(v)` → `noteOwnQsSkip("钩")` + `releaseOwnQsWrap("钩")` 后直接返回。
  4. `wrapQsTile(v, cur, forceEditTile)` 入口（`cur is MediaGlassDrawable` 之后）：`isOwnCapsuleWindowView(v)` → `noteOwnQsSkip("包")` + `releaseOwnQsWrap("包")` 返回 false，覆盖全部扫描/探针/编辑态调用点。
  5. `isMainQsCoverCandidate(v, d)` 入口：`isOwnCapsuleWindowView(v)` 直接返回 false，自家窗视图永不进入 QS 浅底白卡候选。
  6. `applyQsTrans()` 遍历 `qsTileTargets`：遇自家注入窗行 `releaseOwnQsWrap(v, "扫")` 并跳过。
  7. `MediaGlassDrawable.draw`：宿主是自家注入窗时 `noteOwnMediaPath` 后 `releaseOwnQsWrap(host, "绘")`，本帧直接 `drawOrigOnly(canvas)`（画原底 GP）并 return，绝不走 `drawMedia` B 路径。
- 明确不做：不把 `isQsLightCardDrawable` 的「类名含 Drawable」口径改掉（影响面未验证）；不动主 QS 磁贴的隐藏态重包（dev-1216 §19.370，系统换底后当场包回避免下拉首帧露白）；不改 `GlassPillDrawable`、`RowBlurRegions`、`HostInboxPanel` 移窗补拍；未 commit/tag/push、未删旧回溯点。
- 复测指引：横屏守护局让大胶囊划走/小面板 3–4 行只剩顶带场景复现；心跳 `底=` 应从 `MediaG>GP(…)` 变为稳定 `GP(…)`，`底置` 不再持续增长；收起通知/控制中心导出精简诊断，看 `自窗[裹扫… 媒绘… 钩拦N 摘N … 媒末…]`：`钩拦/摘` 应>0、`媒绘` 不再随帧暴涨；正常帧/异常帧对比截图 + SF 探针仍 7 区。
- 版本：`BuildTag.DIAG_BUILD=dev-1364`；改前/改后源码（BuildTag/ShadeGlassSkin）与规格备份至 `回溯点 dev-1364/`。

### §19.536 dev-1365（vc618）测试台大胶囊建窗失败原因回传：守护分量/保持态/窗口异常不再只给 ok=false（2027-01-01）

- 现象：dev-1363 真机日志（12_54 起新进程，12:58:38 测试台点「新消息大胶囊」）显示 `CapsuleRouter ... 统一走大面板 ... showBigMessageAttempt hadWindow=false count=1` → `建窗返回 ok=false` → `RECOVER ... 重建实例重试` → 二次仍 false → `FALLBACK 大面板失败 pkg=com.taobao.taobao`，但 `ROUTE 承载模式=1 强制不回落，本次不换承载`；测试台只看得到 `ok=false`，无法区分是守护拦截、保持态、视图未就绪还是 WindowManager 拒绝 addView。旧代码中 `MediaWindowFactory.ensureWindow` 的守护分支为静默 `return false`，`attachWindow`/`addView` 异常只写 `GlassStyle.attachFail`，`MediaIslandView.showMessage` 的保持/空视图分支也直接 false。
- 口径（只读取证，不改任何拦截/回落/承载规则）：
  1. `BigCapsulePanelHost` 新增 `@Volatile var lastFailReason: String?` 与 `clearFailReason()`；成功建窗/成功展示清空，测试台复位与切换承载时清空。`reset()` 不清原因，保证 RECOVER 重建后第二次失败仍可覆盖/保留首次结论。
  2. `GameGuard.stateText()` 输出 `supp/local/external/appGame/appVideo/videoLocal/videoExternal/peek` 八个分量；守护静默拦截分支改为写 `lastFailReason="守护拦截 ..."` 并发 `IslandTapDiag SKIP/GameGuard`（注明测试台未传 force）。
  3. `CapsuleInterruptHold.active()` 拦截分支（建窗与展示两处）写 `保持:<stateText>` 并发 `SKIP/CapsuleInterrupt`；`showMessage` 视图未就绪写 `root/row/params` 三态。
  4. 窗口添加失败汇总 Dialog 通道 `GlassStyle.attachFail` 与兜底 `wm.addView` 异常类名+message 前 100 字，写 `窗口添加失败 ...` 并发 `CRASH/MediaWindow`；`showMessageOnly` 对未记录的 false 补 `ensureWindow=false（未记录分支）`。
  5. `IslandOverlayService.showBigMessageAttempt`：外层异常写 `建窗抛异常 ...`；`FALLBACK 大面板失败 ... 因=<reason>`；`RECOVER ... 因=<reason>`；强制不回落 `ROUTE ... 因=<reason>`。测试台 `CapsuleTestActivity.refreshLog()` 既有事件流直接展示，无需新 UI。
- 明确不做：**不**把测试台点击改成 `force=true`（是否允许测试操作绕过游戏守护属行为口径变更，待用户确认）；**不**改 `CARRIER_UI` 强制不回落策略；**不**改守护判定、保持态判定、窗口类型/权限；不改 QS 换底与 dev-1364 自家窗豁免；未 commit/tag/push、未删旧回溯点。
- 复测指引：游戏/守护态与桌面态分别在测试台点「新消息大胶囊」；失败时测试台记录应直接出现 `因=守护拦截 supp=true ...`、`因=保持:...`、`因=窗口添加失败 dialog=... addView=...` 或 `因=视图未就绪 ...`；把该条事件与完整诊断「承载原因」、logcat `CapsuleRouter/IslandWM` 一并回传。
- 版本：`BuildTag.DIAG_BUILD=dev-1365`；改前/改后源码（BuildTag/BigCapsulePanelHost/GameGuard/MediaWindowFactory/MediaIslandView/IslandOverlayService/CapsuleTestActivity）与规格备份至 `回溯点 dev-1365/`。

### §19.537 dev-1366（vc618）QS 添加/收纳面板停用 AGSL、改用模块纯色底（保留系统模糊）

- 背景：用户在 dev-1365 之后确认“卡顿最大是可见磁贴每帧玻璃全链路”，明确要求「面板添加期间停用 AGSL，用我们的颜色作为背景」；三项确认结果为：底色用 **solidTint 纯色兜底**、**只停 AGSL 保留系统模糊**、范围**只改添加/收纳面板**（`tile_edit_scroll_view` 内磁贴）。
- 生效口径（仅限 `storageScrollViewOf(host) != null`，即 `tile_edit_scroll_view` 后代；含 `qsEditMode` 未识别到的“独编”路径；普通主 QS、通知卡、胶囊盒、横屏 `x=1200` 界线、滑块形状与触摸/ripple 均不改）：
  1. `drawMediaInner()`：凡 `isAddPanelFlatHost(host)` 且玻璃通路放行（`on`）时，不再进入 AGSL 分支——不调用 `buildPlan()`、不画 edgeOnly 边缘/整面玻璃/`drawQyinCoat()`；`frostedB` 时仍先调用 `drawBNativeBlurCenter()` 保留系统 B 模糊中心（并沿用收纳视口裁剪/park 口径），之后调用 `drawAddPanelFlatFill()` 叠一层 `GlassStyle.solidTint(ctx)` 纯色圆角底（半径沿用 `mediaRadius()`，alpha=宿主 `drawAlpha`×solidTint alpha）。若 B 中心因引擎失败（`bMissAllowsSnapshot`）仍继续画纯色底并返回 true；若因 `bstop`（退场/不可见/界裁等）拒绝则保持原返回 false 口径。非磨砂时直接画纯色底返回 true，不再走整面 AGSL。
  2. `EditAgslOverBlurDrawable.draw()`（`qsEditMode` 真时的编辑组合背景）：`addPanelFlat` 时跳过 `probeEditBoundaryCross()` 只读采样；第 1 步系统 `blur` 绘制完全保留，第 2 步不再调 `drawEditFrostedRim()` / `glass.draw()`，改为在 `clip` 内调用 `drawAddPanelFlatFill()` 画 solidTint 纯色圆角底（`keptBlur` 记录当帧是否画出系统模糊）。
  3. 退出恢复：不做任何状态缓存；退出添加面板或收纳列表不可见后，下一次正常绘制自动回到原玻璃路径（或按 dev-1329/1330/1331 口径裁剪/早退）。不改 `GlassStyle` 颜色/浓度口径、`solidTint` 计算公式、AGSL 公式、圆角来源、滚动裁剪与既有 `收滚裁/空停/快外/精/跳` 计数。
- 诊断：`bStatText()` 新增 `添平[直N/组M/糊K]` 与 200ms 节流 `平末[...]`；`直`=`drawMediaInner` 直接路径（收纳磁贴常规路径），`组`=`EditAgslOverBlurDrawable` 组合路径，`糊`=当帧保留了系统 B 模糊的次数。`BuildTag.DIAG_BUILD="dev-1366"`，版本仍 `1.06.18/vc618`。
- 明确不在本版：不改 120ms `sweepEditVisibleTiles` 扫描频率、不改滚动回调 `parkStorageOverflowBBlur` 全缓存扫描、不加高速保护带（原方案 A 不再启用）、不改滚动期全停方案 B、不改编辑页顶部已添加磁贴（保持原玻璃）。
- 备份：`回溯点 dev-1366/`（before-src/after-src：`ShadeGlassSkin.kt`、`BuildTag.kt`，before/after sha256、spec-before/spec-after、apk-sha256）。未 commit/tag/push。
- 复测：安装并重启 SystemUI → QS 编辑 → 右下角「+ 添加」→ 快速 fling 收纳列表 2~3 次。预期：面板内磁贴不再出现 AGSL 折射/高光边缘，显示为系统模糊+模块纯色圆角底；普通主 QS/通知卡玻璃不变；诊断 `添平[...]` 增长（`糊` 随磨砂模式增长），`滚帧均耗时/卡顿/峰值` 与 `收滚裁/空停/快外/跳` 仍可观察；退出编辑后磁贴恢复原玻璃。

### §19.538 dev-1367（vc618）QS 添加面板卡顿只读分段耗时诊断（不改外观/绘制/扫描规则）

- 背景：dev-1366 真机诊断（14:47:57）显示 `添平[直3064/组0/糊3064]` 证明停 AGSL 分支已生效，但滚动仍 `滚帧363/均48ms/卡267/峰150ms`，且 `玻绘13885次/386ms/峰2916us` 表明 `drawMedia` 的 CPU 累计仅 386ms，48ms 均帧不花在 AGSL CPU 上。用户选择“先加只读分段耗时诊断”：不改外观、不改任何绘制/扫描/裁剪规则，只加计时，判断剩余耗时在 UI 扫描（手写 Kotlin 逻辑）、View/RenderThread/SF 还是 GPU。
- 改动（全部只读计时；`ShadeGlassSkin.kt`）：
  1. 新增计时字段 `pdSegSumUs/pdSegMaxUs/pdSegCnt`（8 段）、`pdPreN/SumUs/MaxUs`、`pdBusyPreN/SumUs/MaxUs`、`pdFrameBusy`、`pdMediaN/SumUs/MaxUs`、`pdBBlurN/SumUs/MaxUs`、`pdScrollParkN/SumUs/MaxUs`；`pdTime(idx, block)` 仅在 `lastShadeTouchAt` 600ms 内计时，`System.nanoTime()` 微秒。
  2. `qsPreDraw`：`pdFrameBusy=false` 后包整个 `enforceQsState()` 计 `预N次均/峰us`；若帧尾 `qsScrollBusy` 判定滚动态则同步累计到 `滚预N次均/峰us`（滚动帧内的 preDraw 合计）。
  3. `enforceQsState` 细分 8 段 `段[...]`：`显包`=`anyTargetVisible` 的 `qsTileTargets.any{visibleFraction}`；`滞回`=`staleTiles` 的 `qsTileTargets.none{visibleFraction}`；`编态`=`updateQsEditMode()`；`编标`=两处 `for(tv) markEditGlassTile(tv)`；`过态`=`applyQsTrans()`；`编扫`=`sweepEditVisibleTiles(now)`；`主扫`=`sweepQsVisibleTiles(now)`；`紧补`=`tightRescanVisibleQs(now, becameVisible)`。
  4. `drawMedia` 改同名 wrapper 计时（原实现改名 `drawMediaImpl`），累计 `玻绘N次均/峰us`；`drawBNativeBlurCenter` 同法（`drawBNativeBlurCenterImpl`），累计 `B糊N次均/峰us`；`parkStorageOverflowBBlur` 同法（`parkStorageOverflowBBlurImpl`），累计 `滚停N次均/峰us`。
  5. `summary()` 在 `滚帧...玻绘...` 行后追加 `pdSummaryText()` 输出：`耗段[预N次均Xus峰Yus 滚预N次均Xus峰Yus 玻绘N次均Xus峰Yus B糊N次均Xus峰Yus 滚停N次均Xus峰Yus 段[显包均/峰×次 滞回... 编态... 编标... 过态... 编扫... 主扫... 紧补...]]`。
- 判读口径：若滚动期 `滚预` 远小于帧间隔（48ms），且 `段[...]` 各 segment 合计也小，则卡顿主要在 View 自身 draw / RenderThread / SF / GPU（下一步再考虑滚动期停 B 模糊或降载）；若 `滚预` 或某段接近 48ms，则该段（如 `显包/滞回/编态/过态/紧补`）即主因，可针对优化（如按 `qsEditMode` 跳过全目标 `visibleFraction` 或缓存）。`玻绘/B糊/滚停` 与 `滚预` 分开统计，互不重叠计入。
- 明确不做：不改 `添平` flat 分支、不改系统模糊、不改 120ms 节流、不改任何触发条件/裁剪/圆角/颜色；不调 `logcat` 频率。未 commit/tag/push、未删旧回溯点。
- 版本：`BuildTag.DIAG_BUILD=dev-1367`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1367.apk`（1,981,660 字节，SHA256 `ba731a65b57ff8ec23c923eb6944b870935ae2b58c151f66d224b069f4c5cdb0`，签名证书 SHA-256 `58f60ad7…e9ac28`）。
- 备份：`回溯点 dev-1367/`（before-src 取 dev-1366 after-src 的 `ShadeGlassSkin.kt`/`BuildTag.kt`，before-sha256、spec-before；after-src/after-sha256/spec-after/apk-sha256 同步补齐）。
- 复测：安装并重启 SystemUI → QS 编辑 → 添加面板快速 fling 2~3 次 → 收起通知/控制中心后导出精简诊断，回传 `耗段[...]` 一行与 `滚帧` 行。

### §19.539 dev-1368（vc618）QS 添加面板磁贴：停系统 B 模糊，改整面 AGSL + 模块纯色底（保留 Qyin 光感）

- 背景：dev-1367 完整诊断（15:26:21）实测 `滚帧523/均20ms/卡202/峰89ms`；`耗段[预3580次均607us峰47201us 滚预522次均1413us峰10512us 玻绘22653次均62us峰4826us B糊10164次均41us峰5261us 滚停741次均113us峰2060us]`，`段`（显包14µs/滞回6/编态4/编标67/过态47/编扫9µs）——手写 UI 线程合计约 2.5~4ms/帧，远小于 20ms 均帧；剩余耗时在 UI 线程外，最大嫌疑是保留的系统 B 模糊（`B糊成9481`、`通糊[BackgroundBlurDrawable r=180]`，滚动窗内约 19 次/帧）。用户 2027-01-01 明确指示「把系统模糊改成agsl，agsl背景用我们纯色底看看」，并确认：AGSL 叠 Qyin 光感、透明度用 宿主alpha×solidTint alpha、按拟改条目实施。
- 生效口径（仅限 `isAddPanelFlatHost()` = `tile_edit_scroll_view` 后代磁贴，含 `qsEditMode` 未识别的“独编”路径；主 QS、顶部已添加磁贴、通知卡、滑块、详情、横屏 `x=1200` 界线均不改）：
  1. **停系统 B 模糊**：`drawMediaInner` 添平面板分支不再调用 `drawBNativeBlurCenter()`、不再登记/更新系统 `BackgroundBlurDrawable` 模糊区，并 `parkBBlur(host)` 清掉可能残留的旧 B 模糊区；`EditAgslOverBlurDrawable.draw()` 的添加面板组合路径不再画第 1 步系统 `blur`，改为 `parkBlurDrawable(blur, edit=true)` 停用。
  2. **整面 AGSL + 纯色底**：新增 `drawAddPanelSolidAgsl()`：`content` 输入改为按 `GlassStyle.solidTint(ctx)` RGB 生成并缓存的 4×4 纯色 `Bitmap`（`LruCache<Int,Bitmap>(4)`，不读壁纸/实时条带快照，不走 `buildPlan()` 帧源门槛）；直接构造 `Plan`：`texScale=1f`、`offset=0`、`radius=addPanelFlatRadius`、`tint=0`（不二次染 liveTint）、`clarity/ripple` 同主 QS（`qyinOn→qyinClarity`、`rippleOn`）、`gp=GlassStyle.gpuParams`、`alpha=宿主drawAlpha×solidTint自身alpha/255`；调用现成 `draw(host, canvas, plan, edgeOnly=false)` 画整面（含 `uEdgeOnly=0`、`fullBand=false`）。
  3. **Qyin 光感**：`drawQyinCoat(view, canvas, plan, force=false)` 增 `force` 参数；`drawAddPanelSolidAgsl` 在 `aSolid<0.8`（`draw()` 内默认跳过）时以 `force=true` 补叠同一 `QyinGlassFx.drawCoat`，观感与主 QS AGSL 光感同款。
  4. **回退**：`GlassGpu` 不可用、绘制失败或 `solidTint` 透明为 0 时退回 `drawAddPanelFlatFill()` 纯色圆角底（仍不画系统 B 模糊、不回退系统白底/原底）。非磨砂（透明/纹理）档同样走整面 AGSL 纯色底，失败再退纯色填充。
  5. **诊断**：`添平[直N/组M/糊K]` 改为 `添平[直N/组M/玻K]`（`玻`=成功画成 AGSL 纯色底的次数，`平末` 显示 `直/组+玻 或 纯色`）；`qsGpuDrawCnt/qsGpuDrawUsSum/qsGpuDrawUsMax` 同步累计添平面板 AGSL 耗时；修复 dev-1367 `pdSummaryText()` 中 `段` 标签 `$segNames[i]` → `${segNames[i]}`（此前显示为 `[Ljava.lang.String;@…`）。
  6. 退出添加面板：下一次正常绘制自动回到原玻璃路径（含系统模糊 + AGSL 边缘带），不需缓存复位；`restoreAddPanelTiles` 等既有逻辑不动。
- 明确不做：不改主 QS/通知卡/滑块/详情/胶囊盒的 AGSL 与 B 模糊流程；不改 `GlassStyle.solidTint/liveTint/gpuParams` 公式、`GlassGpu` AGSL 着色器公式、`mediaRadius`、圆角、文字颜色；不改 120ms 扫描与滚动回调 `parkStorageOverflowBBlur`；未 commit/tag/push、未删旧回溯点。
- 版本：`BuildTag.DIAG_BUILD=dev-1368`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1368.apk`（1,981,660 字节，SHA256 `4a86dc777593b5b6531b54fc67498bbd47a6b05dce1d3238223fa40b962975eb`，证书 SHA-256 `58f60ad7…e9ac28`）。
- 备份：`回溯点 dev-1368/`（before/after-src：`ShadeGlassSkin.kt`、`BuildTag.kt`，sha256、spec-before/after、apk-sha256）。
- 复测：安装并重启 SystemUI/手机 → QS 编辑 → 添加面板内观察磁贴应为「模块纯色底 + AGSL 立体高光/边缘 + Qyin 光感」，不再有系统实时模糊；快速 fling 看 `滚帧/耗段`，`添平[...]` 的 `玻` 应随绘制增长、`B糊` 不再因添加面板增长；诊断完整导出。

### §19.540 dev-1369（vc618）添加面板 AGSL 纯色底去掉 Qyin 光感 + 滚动帧间隔直方图/慢帧上下文（只读）

- 背景：dev-1368 真机完整诊断（16:01:08）确认 `添平[直4652/组0/玻4652]` 全部走整面 AGSL 纯色底、0 回退，`光感=13548` 光感在叠；但帧统计反而变差：`滚帧483/均30ms/卡231/峰195ms`（dev-1367 为 `523/均20ms/卡202/峰89ms`），`滚预483次均2122us峰14132us`，`玻绘25080次均77us峰4998us`，`预1366次均1341us峰75487us`。用户反馈「卡顿感更强」，并要求「先4 把光感去掉」：去掉添加面板 AGSL 纯色底的 Qyin 光感，同时补一条只读的帧间隔直方图确认剩余卡顿形态。
- 改动（`ShadeGlassSkin.kt`，只影响添加/收纳面板 AGSL 纯色底 + 新增只读统计）：
  1. **去掉光感**：`Plan` 新增 `noCoat: Boolean = false`；`draw()` 末尾改 `if (!edgeOnly && !plan.noCoat) drawQyinCoat(view, canvas, plan)`；`drawAddPanelSolidAgsl()` 构造 `Plan(..., noCoat = true)` 并删除原 `drawQyinCoat(host, canvas, plan, force = true)` 补叠。这样添加/收纳面板磁贴只画「整面 AGSL + solidTint 纯色底」，不再有 Qyin 光感（clipPath + 2 层 LinearGradient）；主 QS/通知卡/滑块/详情/胶囊盒的光感路径完全不变（`drawQyinCoat` 的 `force` 参数保留，其他调用 `force=false` 行为同旧）。
  2. **滚动帧间隔直方图**：新增 `scrollHist: IntArray(7)`，在 `qsPreDraw` 的滚动帧 `dt` 统计处按 `<12 / 12-17 / 17-24 / 24-34 / 34-50 / 50-100 / ≥100 ms` 分桶累计；`summary()` 在 `滚帧…玻绘…` 行后输出 `帧布[<12:a/12-17:b/17-24:c/24-34:d/34-50:e/50-100:f/≥100:g]`。
  3. **慢帧上下文**：新增 `lastPreDrawUs`（每帧 `enforceQsState()` 耗时，`qsPreDraw` 写入）与 `slowFrameInfo`；当滚动帧 `dt ≥ 50ms` 时记录 `慢帧末[dt ms 预Xms 编0/1 玻绘N B糊M]`（`预` 为该帧自身 preDraw 耗时，`玻绘/B糊` 为当时累计调用数），用于判断大卡顿帧是否由我们 UI 线程造成。全部只读统计，不改任何绘制/扫描/裁剪/形状/颜色/开关。
- 明确不做：不改 AGSL 着色器公式与参数（`gp/clarity/ripple` 读取不变）、不改系统 B 模糊停用口径、不改 120ms 扫描与 `parkStorageOverflowBBlur`、不改主 QS 等其它路径光感、不改 `添平[直/组/玻]` 诊断字段。
- 版本：`BuildTag.DIAG_BUILD=dev-1369`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1369.apk`（1,981,660 字节，SHA256 `9660c49269a388afc6df0cc6accdbcb33a56c8a16f73440618d2991093ce78b5`，证书 SHA-256 `58f60ad7…e9ac28`）。
- 备份：`回溯点 dev-1369/`（before/after-src：`ShadeGlassSkin.kt`、`BuildTag.kt`，sha256、spec-before/after、apk-sha256）。未 commit/tag/push。
- 复测：安装并重启 SystemUI/手机 → QS 编辑 → 添加面板快速 fling 2~3 次 → 收起通知/控制中心导出**完整诊断**，回传 `滚帧…帧布[…] 慢帧末[…] 耗段[…]` 与 `添平[…]`/`光感=`，对照 16:01:08 看：① 光感是否不再叠加（`光感` 不随添加面板增长、观感少一层柔光）；② 帧分布是「普遍 24-34ms」还是「多数快 + 少数 ≥50ms 慢帧」；③ 慢帧的 `预Xms` 是否接近该帧 `dt`。

### §19.541 dev-1370（vc618）QS 添加/收纳面板滚动期降载：fling/滚动中只画纯色圆角底，停稳恢复整面 AGSL 纯色底（无光感）

- 背景：dev-1369 真机完整诊断（16:14:28）`滚帧1662/均23ms/卡553/峰406ms`，新增的帧直方图 `帧布[<12:735/12-17:214/17-24:136/24-34:149/34-50:242/50-100:162/≥100:19]` 显示卡顿是「少数帧长尾」而非普遍慢（57% 帧 <17ms，25.5% 帧 ≥34ms 含 19 帧 ≥100ms）；`慢帧末[55ms 预0ms 编0 …]` 与 `滚预1662次均1220us峰23786us`、`段[显包9/滞回5/编态3/过态94/主扫71/紧补9 µs]`、`玻绘46024次均107us`、`B糊13350次均52us` 表明 UI 线程手写逻辑每帧约 3~5ms，长尾在 View 自绘 + RenderThread/GPU 阶段，最大嫌疑是每块可见磁贴每帧一次的整面 AGSL RuntimeShader 填充。用户选方案 1：「fling/滚动期间临时不画 AGSL，只画纯色圆角填充，停稳恢复 AGSL 纯色底」，确认按拟改条目实施。
- 生效口径（仅限 `isAddPanelFlatHost()` = `tile_edit_scroll_view` 后代磁贴，含「独编」路径；`drawMediaInner` 直绘与 `EditAgslOverBlurDrawable.draw` 编辑组合层两条路径共用同一判定）：
  1. **滚动时间戳**：`attachStorageScrollClipListener(sv)` 的 `OnScrollChangedListener` 内新增 `storageLastScrollAt = SystemClock.uptimeMillis()`（先写时间戳，再 `parkStorageOverflowBBlur(sv,"滚")`，行为不变）；新增 `isAddPanelScrolling(host)`：`storageLastScrollAt>0 && now-storageLastScrollAt<120` 视为滚动中（回调里会 `attachStorageScrollClipListener` 兜底挂载）。
  2. **滚动中只画纯色圆角底**：新增 `drawAddPanelFlatAuto(host,canvas,radius,alpha)`：滚动中调 `drawAddPanelFlatFill()`（颜色 `GlassStyle.solidTint`、alpha=宿主 drawAlpha×solidTint alpha、半径 `addPanelFlatRadius`/`mediaRadius`），不调用 `drawAddPanelSolidAgsl()`（不录 RuntimeShader、不调 `draw()`）；系统 B 模糊照旧停用（`parkBBlur`/`parkBlurDrawable`），不回退系统白底/原底。
  3. **停稳恢复**：距最后一次滚动回调 ≥120ms 自动恢复 dev-1368/1369 的整面 AGSL 纯色底（`noCoat=true`、无 Qyin 光感），无额外状态复位；`drawAddPanelFlatAuto` 在非滚动时 `agslOk` 成功计数 `滚玻`，失败退回 `drawAddPanelFlatFill`。
  4. **诊断**：`添平[直N/组M/玻K]` → `添平[直N/组M/玻K/滚色J/滚玻R]`：`直`/`组`/`玻` 含义不变（滚动纯色也计入 `直`，`玻` 仅 AGSL 成功）；`滚色`=滚动期纯色填充次数，`滚玻`=停稳后整面 AGSL 成功次数（含直绘与编辑组合层）；`平末` 200ms 节流，滚动时显示 `滚色 <类名> WxH`；`bAdd` 滚动期标签 `平滚色`。
- 明确不做：不改主 QS/顶部已添加磁贴/通知卡/滑块/详情/胶囊盒/横屏 `x=1200` 界线；不改 120ms 扫描节流、`parkStorageOverflowBBlur`、`storageEarlyOutsideReject` 离屏短路、`GlassGpu` 着色器与 `gp/clarity/ripple` 读取、`solidTint` 公式、圆角、字色、系统 B 模糊停用口径；未 commit/tag/push、未删旧回溯点。
- 版本：`BuildTag.DIAG_BUILD=dev-1370`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1370.apk`（1,981,660 字节，SHA256 `2669bdc7228ef2f4d7c031d1ba28632b26ada9b5abe4b64fb0e271fb01b97dfe`，证书 SHA-256 `58f60ad7…e9ac28`）。
- 备份：`回溯点 dev-1370/`（before/after-src：`ShadeGlassSkin.kt`、`BuildTag.kt`，sha256、spec-before/after、apk-sha256）。
- 复测：安装并重启 SystemUI/手机 → QS 编辑 → 添加面板快速 fling 2~3 次 → 收起通知/控制中心导出**完整诊断**，对照 16:14:28 看：① `添平[…]` 中 `滚色` 随 fling 增长、`滚玻` 主要在停稳后增长；② 观感：滚动中磁贴为纯色圆角块（无立体高光/边缘），停稳后恢复 dev-1369 的 AGSL 纯色玻璃；③ `帧布[…]` 的 ≥34ms 长尾是否明显收窄、`玻绘` 均耗时/次数是否大降；若长尾不变，则瓶颈在系统自身绘制/合成而非模块 AGSL。

### §19.542 dev-1371（vc618）QS 添加/收纳面板磁贴：停用整面 AGSL，改为「模块 solidTint 纯色圆角底 + Qyin 光感」，滚动/停稳一致（撤销 dev-1370 滚动期纯色降载）

- 背景：dev-1370 两场诊断（16:33:21 `滚帧239/均27ms/峰92ms`、16:40:03 `滚帧714/均21ms/峰92ms`，合计帧布 950 帧：`<17ms 46.7% / 17-24 9.6% / 24-34 16.7% / 34-50 18.1% / 50-100 8.8% / ≥100 0%`）显示滚动期改纯色后 ≥34ms 长尾仍在（dev-1369 为 25.5%，两场合计 23.3%），UI 线程 `滚预` 均 1.4ms → 卡顿主体不在 AGSL/手写逻辑。用户 2027-01-01 指示「把 AGSL 改成光感，底色还是我们的颜色试试」，并补充「滚动时也是叠加光感」（滚动与停稳口径一致）。
- 生效口径（仅限 `isAddPanelFlatHost()` = `tile_edit_scroll_view` 后代磁贴，含「独编」路径；`drawMediaInner` 直绘与 `EditAgslOverBlurDrawable.draw` 编辑组合层共用 `drawAddPanelFlatAuto`）：
  1. **停用整面 AGSL**：删除 `drawAddPanelSolidAgsl()` 与 `addPanelSolidBitmap/addPanelSolidBmps`（不再录 RuntimeShader、`qsGpuDraw*` 不再因添平面板增长）；`Plan.noCoat` 参数保留但不再由添平面板使用。系统 B 模糊照旧停用（`parkBBlur`/`parkBlurDrawable`），不回退系统白底。
  2. **纯色圆角底**：`drawAddPanelFlatFill()`（`GlassStyle.solidTint`、alpha=宿主 drawAlpha×solidTint alpha、半径 `addPanelFlatRadius`/`mediaRadius`）不变。
  3. **Qyin 光感**：`drawQyinCoat(plan, force)` 拆出 `drawQyinCoatRaw(view, canvas, w, h, radius, alpha): Boolean`（原 `drawQyinCoat` 改为调用它，行为不变）；新增 `drawAddPanelCoat(host, canvas, radius, alpha)` 在纯色底上叠同一 `QyinGlassFx.drawCoat`（圆角 `clipPath`、强度 `clarity/100×0.6×aSolid`，`aSolid`=宿主 alpha×solidTint alpha/255，`qyinOn=false`/`clarity=0`/失败返回 false 保留纯色底）。
  4. **滚动/停稳一致**：撤销 dev-1370 `storageLastScrollAt`/`isAddPanelScrolling`/`addPanelRollFillCnt`/`addPanelRollAgslCnt` 及 `OnScrollChangedListener` 内时间戳写入；`drawAddPanelFlatAuto` 恒为「纯色底 + 光感」，滚动中同样叠光感。
  5. **诊断**：`添平[直N/组M/玻K/滚色J/滚玻R]` → `添平[直N/组M/光K]`（`光`=成功叠光感次数，含直绘与编辑组合层；`直/组` 含义不变）；`平末` 显示 `+光 / 纯色`；`bAdd` 标签 `平玻`→`平光`；`光感=` 计数将随添平面板增长。
- 明确不做：不改主 QS/顶部已添加磁贴/通知卡/滑块/详情/胶囊盒的 AGSL 与光感；不改 `GlassStyle.solidTint/qyinOn/qyinClarity` 公式、`QyinGlassFx` 梯度、圆角、字色、120ms 扫描、`parkStorageOverflowBBlur`、`storageEarlyOutsideReject`；未 commit/tag/push、未删旧回溯点。
- 版本：`BuildTag.DIAG_BUILD=dev-1371`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1371.apk`（1,981,660 字节，SHA256 `e6480e95e0e871be8391b0477f4704151faa0eff8d9566eec09cdfd6000b22b9`，证书 SHA-256 `58f60ad7…e9ac28`）。
- 备份：`回溯点 dev-1371/`（before/after-src：`ShadeGlassSkin.kt`、`BuildTag.kt`，sha256、spec-before/after、apk-sha256）。
- 复测：安装并重启 SystemUI/手机 → QS 编辑 → 添加面板观察磁贴应为「模块纯色圆角底 + 上层斜向柔光/右下冷光」，无 AGSL 立体折射/边缘高光；快速 fling 时滚动中同样有光感；导出**完整诊断**看 `添平[直…/组…/光…]`（应随绘制增长、`平末` 为 `直+光`）、`光感=` 随添平面板增长、`滚帧/帧布` 与 16:40:03 对照。

### §19.543 dev-1372（vc618）QS 添加/收纳面板滚动期「原底直通」对照实验：滚动中不叠任何模块层，停稳恢复纯色+光感

- 背景：dev-1371 真机完整诊断（16:56:50，583 帧）`添平[直5048/组0/光5048]` 全部为「纯色底+Qyin 光感」，但 `滚帧583/均31ms/卡316/峰126ms`、`帧布[<12:121/12-17:70/17-24:67/24-34:67/34-50:126/50-100:131/≥100:1]`（≥34ms 占 44.3%），`慢帧末[51ms 预0ms]`；dev-1369/1370/1371 三版在 AGSL、滚动纯色降载、纯色+光感之间切换后长尾始终存在（25%~44%，会话波动大）。为区分「模块覆盖层引发的重绘」与「Flyme 编辑页系统侧自身滚动成本」，用户同意做决定性对照：滚动/fling 中添平面板磁贴完全交系统原底。
- 生效口径（仅限 `isAddPanelFlatHost()` = `tile_edit_scroll_view` 后代磁贴，含「独编」路径；`drawMediaInner` 直绘与 `EditAgslOverBlurDrawable.draw` 编辑组合层两条路径）：
  1. **滚动判定**：恢复 `storageLastScrollAt`——`attachStorageScrollClipListener` 的 `OnScrollChangedListener` 先写 `SystemClock.uptimeMillis()` 再执行原 `parkStorageOverflowBBlur(sv,"滚")`；`isAddPanelScrolling(host)` = 已挂监听且 `now-storageLastScrollAt<120ms`。
  2. **直绘路径滚动中原底直通**：`drawMediaImpl` 添平面板分支在滚动中 `noteAddPanelRollBare()` + `bAdd("磁.平滚直")` 后直接 `return false`：**不** `parkBBlur`、不画纯色/光感、不计 `mediaPainted`；由 `MediaGlassDrawable` 画系统原底并受原生裁剪（此前已 park 的 B 模糊区保持停用态，不在该帧复活）。
  3. **编辑组合层滚动中原底直通**：`EditAgslOverBlurDrawable.draw` 在 `withdraw`/`forceHidden` 优先分支之后、可见矩形计算之前，若 `addPanelFlat && isAddPanelScrolling`，则 `noteAddPanelRollBare()` + `parkBlurDrawable(blur, edit=true)` + `glass.drawOrigOnly(canvas)` 后返回（与 forceHidden 同画法，受父容器原生裁剪）。
  4. **停稳恢复**：距最后滚动回调 ≥120ms 自动恢复 dev-1371 口径：`parkBBlur` + `drawAddPanelFlatAuto`（`drawAddPanelFlatFill` 纯色圆角底 + `drawAddPanelCoat` Qyin 光感）；编辑路径同理。无需状态复位。
  5. **诊断**：`添平[直N/组M/光K]` → `添平[直N/组M/光K/滚直J]`；`滚直`=滚动期原底放行次数（直绘+编辑组合层合计），滚动帧不再计入 `直/组/光`；`平末` 200ms 节流显示 `滚直 <类名> WxH`；`bAdd` 标签 `平滚直`。
- 观感代价（仅对照实验）：快速 fling 期间磁贴短暂回到系统原色（白/灰底），停稳约 120ms 后恢复模块纯色+光感。
- 明确不做：不改主 QS/顶部已添加磁贴/通知卡/滑块/详情/胶囊盒/横屏 `x=1200` 界线；不改 `parkStorageOverflowBBlur`、`storageEarlyOutsideReject`、120ms 扫描、`solidTint/qyin` 公式、圆角、字色；不删除 dev-1371 纯色/光感代码（停稳路径继续使用）；未 commit/tag/push、未删旧回溯点。
- 判读：若滚动中原底直通后 `帧布` ≥34ms 长尾与 `滚帧` 均帧基本不变 → 卡顿在 Flyme 编辑页系统侧（磁贴自绘/RenderThread/SF），模块侧收手并选一个可接受观感版本定版；若长尾明显收窄 → 是模块覆盖层（纯色/光感/每帧属性写入）引发的额外重绘，再做最小覆盖优化（如滚动期只在滚动开始/结束各画一次、跳过每帧 coat）。
- 版本：`BuildTag.DIAG_BUILD=dev-1372`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1372.apk`（1,981,660 字节，SHA256 `1bca64425e3bc75f33a6443cfe9c802f3f34da0ac690e5dea7065aae848a10ff`，证书 SHA-256 `58f60ad7…e9ac28`）。
- 备份：`回溯点 dev-1372/`（before/after-src：`ShadeGlassSkin.kt`、`BuildTag.kt`，sha256、spec-before/after、apk-sha256）。
- 复测：安装并重启 SystemUI/手机 → QS 编辑 → 添加面板连续快速 fling 2~3 次（留意滚动中是否短暂系统原色、停稳恢复）→ 收起通知/控制中心导出**完整诊断**，回传 `滚帧…帧布[…] 慢帧末[…] 耗段[…]` 与 `添平[…/滚直J]`；建议同一路径、相近时长再滑一次以便与 16:56:50（583 帧/均31ms/≥34ms 44.3%）对照。

### §19.544 dev-1373（vc618）托管目标名单清理：移除 detached 旧磁贴引用 + 回插守卫（不改任何绘制/外观）

- 背景：dev-1372 诊断（17:08:22）`QS失联[因=不可见留玻 … 块217[att43/显0/vis0/fr0/玻211]]` 显示 `qsTileTargets` 累计到 217 个目标，仅 43 个 attached、211 个背景仍是 `MediaGlassDrawable`（dev-1369 `块34`、dev-1371 `块96`、dev-1372 `块217` 逐场增长）。只读排查原因：① `qsTileTargets`（`CopyOnWriteArrayList<View>`）与 `qsTileSaved`（`LinkedHashMap<View, Drawable?>`）均为强引用，detached 旧磁贴 View 被名单强引用无法回收；② 只有 `probeQsNow()` 重建名单时才淘汰 detached，而 `restoreAddPanelTiles()`（退编回插 `addPanelSaved`/`editReleasedSaved`）、`releaseEditGlassTile()`、`restoreOneAddPanelTile()` 回插 `qsTileTargets` 时不判 attached、不设上限，`不可见留玻`（面板收起）也不重建名单 → 跨多轮进出编辑页累积。
- 改动（`ShadeGlassSkin.kt`，只清名单引用与回插守卫，不改任何玻璃/AGSL/纯色/光感/系统模糊绘制与外观）：
  1. **新增 `pruneDetachedQsTargets(reason)`**：`qsTileTargets` 中 `!isAttachedToWindow` 的项先按探针同一 detached 口径还原原底（`tileBgSelf` 包裹、`v.background = qsTileSaved.remove(v) ?: ColorDrawable(0)`、`invalidate()`、`qsCleanRestoreCnt++`）再从名单移除；`qsTileSaved` 中未在 `qsTileTargets` 的 detached 键同样还原后移除；`qsSliderTargets`、`addPanelTiles` 中 detached 项只移除名单引用（`addPanelSaved` 状态仍由 `restoreAddPanelTiles` 处理）。attached（含不可见/离屏）项一律不动，保留 dev-1216/1217「永不撤玻」口径。累计移除数记 `pruneDetachedCnt`，末次原因 `pruneDetachedInfo`。
  2. **调用时机**：`enforceQsState` 内 `sweepQsVisibleTiles` 之后按 120ms 节流（`lastQsPruneAt`）调用一次（O(n) 只读 `isAttachedToWindow`）；`不可见留玻` 分支在 `noteQsLost` 之前调用（"收隐"）；`restoreAddPanelTiles()` 末尾调用（"退编"）。
  3. **回插守卫**：`restoreAddPanelTiles()` 的 `glassRestored` 回插、`releaseEditGlassTile()`、`restoreOneAddPanelTile()` 改为仅 `v.isAttachedToWindow` 时写 `qsTileSaved[v]` 并在 `qsTileTargets.size < 128 && none{===v}` 时回插 `qsTileTargets`；`restoreAddPanelTiles()` 的 `parkedMigrated`（已有 attached 判断）增加 `qsTileTargets.size >= 128 && none{===v}` 时跳过。128 为回插上限（探针重建上限 96+120，留余量）。
  4. **诊断**：`noteQsLost` 快照 `块N[att…/显…/vis…/fr…/玻…]` 后追加 `裁N`（`pruneDetachedCnt` 累计值）；`块N` 格式与其它字段不变。
- 明确不做：不改 `probeQsNow()` 合并/重建与 `dev-1216/1217 永不撤玻` 口径；不改 `MediaGlassDrawable`/`orig` 恢复公式；不改所有绘制路径（AGSL/纯色/光感/系统模糊/B 模糊）、120ms 扫描节流、`parkStorageOverflowBBlur`、`storageEarlyOutsideReject`；不改 dev-1372 的滚动原底直通实验口径；未 commit/tag/push、未删旧回溯点。
- 版本：`BuildTag.DIAG_BUILD=dev-1373`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1373.apk`（1,981,660 字节，SHA256 `39b0bdf66449bc57401eefca2ac7454c22e264b539294e8af3ee37d0b408f99b`，证书 SHA-256 `58f60ad7…e9ac28`）。
- 备份：`回溯点 dev-1373/`（before/after-src：`ShadeGlassSkin.kt`、`BuildTag.kt`，sha256、spec-before/after、apk-sha256）。
- 复测：安装并重启 SystemUI/手机 → 连续进出 QS 编辑/添加面板 5~8 次（可顺便快划）→ 收起通知/控制中心导出**完整诊断**，对照：`QS失联[…块N[att…/…] 裁N]` 中 `块N` 应稳定在在窗磁贴量级（约 ≤60）、`att` 接近 `块`、`裁N` 随进出增长；主 QS/编辑页/添加面板玻璃观感与 dev-1372 一致（本版不改绘制）。

### §19.545 dev-1374（vc618）添加面板 fling 滚动链降载对照：跳过高频 invalidate/park，停稳补一次 + `滚链` 计数

- 背景：用户以 LSPosed 禁用模块并重启做基线，QS 添加/收纳面板原生快划「非常丝滑」，确认卡顿由模块引入。dev-1372 已让添加面板磁贴滚动中原底直通（无 AGSL/纯色/光感/B 模糊绘制），但滚动时模块的滚动联动仍在执行。代码只读定位到三条高频链路：
  1. 收纳列表子 View 滚动回收/位移触发 `onViewMoved(offset=true)` → `invalidateGlassSubtree(mover)`（每次最多 160 节点 BFS）+ `invalidateOffsetOverlayTargets`；
  2. 编辑态纵向 `scrollTo` 经 12ms 节流调用 `invalidateQsMoveTargetsThrottled()`，一次 invalidate `qsTileTargets/qsSliderTargets/qsDetailTargets/addPanelTiles` 全部目标；
  3. `OnScrollChangedListener` 每次滚动调用 `parkStorageOverflowBBlur(sv,"滚")`，且 `sampleStandalonePanel()` 采样时也会以 `"采"` 调用 overflow park。
- 本版为**临时性能对照口径**（仅作用于 `tile_edit_scroll_view` 收纳/添加面板滚动窗口；主 QS 横滑、通知、滑块、详情、媒体卡、胶囊盒等路径不变）：
  1. 新增 `storageLastScrollAt` 120ms 滚动窗口判断 `isStorageRollRecent(sv)`；`attachStorageScrollClipListener()` 记录 `lastStorageScrollSv`，滚动回调只更新时间戳、累计 `park跳` 并安排停稳任务，不再逐帧 `parkStorageOverflowBBlur("滚")`。
  2. `sampleStandalonePanel()` 的 `"采"` park 在同一滚动窗口内跳过并安排停稳补 park；非滚动时行为不变。
  3. `onViewMoved(offset=true)` 中，若 `isAddPanelScrolling(mover)` 为真，跳过 `invalidateGlassSubtree()` 与 `invalidateOffsetOverlayTargets()`，累计 `偏跳` 并安排停稳任务；页面级 mover 与非收纳容器位移不走此分支。
  4. `onQsScrollTo()` 识别收纳容器纵向滚动（`isStorageScrollView(v)` 或 `storageScrollViewOf(v)`），更新滚动时间戳并累计 `移`；当原条件 `qsEditMode && dy!=0` 会触发全量 invalidate 时，滚动窗口内跳过该次调用，累计 `刷跳` 与当次四类目标总数 `×N块`。横向分页 `dx!=0` 不跳过。
  5. 新增合并的 `addRollSettleRunnable`（最后一次滚动事件后 140ms 执行一次）：`parkStorageOverflowBBlur(sv,"停补")`，并对 `qsTileTargets/qsSliderTargets/qsDetailTargets/addPanelTiles` 中 attached 目标统一 `invalidate()` 一次，恢复停稳后的纯色+光感/玻璃采样坐标；连续滚动通过 `removeCallbacks` 合并。累计 `补` 与实际 invalidate 块数。
  6. 诊断 `bStatText()` 在 `添平[…]` 后追加：`滚链[移N/偏跳N/刷跳N×M块/park跳N/补N×K块]`。原有 `滚帧/帧布/慢帧末/耗段/添平/块N/裁N` 字段不变。
- 明确不做：不改任何颜色、圆角、AGSL/Qyin/系统模糊材质公式；dev-1372「滚动原底直通、停稳纯色+光感」绘制口径保留；不改 dev-1373 detached 清理；不把本降载扩展到主 QS/通知滚动；未 commit/tag/push、未删旧回溯点。
- 风险与回退：滚动中跳过 invalidate/park 期间，离屏磁贴模糊区回收与顶部已添加磁贴采样坐标可能短暂不更新；140ms 停稳任务统一补 park/invalidate。若出现残影/模糊方块/停稳后玻璃不恢复，按 `回溯点 dev-1374/before-src` 回退本版。
- 版本：`BuildTag.DIAG_BUILD=dev-1374`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1374.apk`（1,985,756 字节，SHA256 `e739db7455cf41c2264565c454a0ba9a96cde32efbaae398eb713cad0c1ff9e6`，证书 SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）。
- 备份：`回溯点 dev-1374/`（before/after-src、sha256、spec-before/after、apk-sha256）。
- 复测：安装重启 SystemUI/手机 → 连续快划添加/收纳面板（fling 与抬手惯性滚动都试），主观对比是否接近禁用模块基线；停稳后确认磁贴纯色+光感恢复、无残留模糊方块/白块；收起通知中心后导出**完整诊断**，回传 `滚帧/帧布/慢帧末/耗段/添平/滚链`。

### §19.546 dev-1375（vc618）编辑首进玻璃晚叠保守修复：detached 宽限 + 进编定向补绘 + `进史/独帧` 冻结时间线

- 背景：dev-1374 两场诊断（18:09、18:13）显示 `滚链[偏跳0/刷跳0]`，当前 Flyme 添加面板走 `qsEditMode=false` 的独编路径，滚动 invalidate 门控未命中，实际降载只命中 park；18:13 为同进程累计（`裁583/清退557/B糊17806`）。用户真机对比反馈“第一次进入编辑时，上半区已添加磁贴/滑块的玻璃与磨砂还没叠上，第二次才完整”。编辑转场会批量 `setBackground` 换底并伴随旧 View detach/重建，dev-1373 的立即 detached 还原可能误处理转场中短暂离屏/重挂的托管 View，且首进后缺少针对上半区的 0/120/300ms 定向补绘。
- 改动（`ShadeGlassSkin.kt`，保守修复，不改颜色/圆角/材质公式/滑块形态）：
  1. **detached 清理 1000ms 宽限**：新增 `qsDetachedSince: WeakHashMap<View,Long>` 与 `detachGraceHold(v,now)`。`pruneDetachedQsTargets()` 对 `qsTileTargets/qsTileSaved/qsSliderTargets/addPanelTiles` 中 detached 项先记录首次 detached 时间；1s 内跳过还原/移除，重新 attached 时清除时间戳并保留现有 `MediaGlassDrawable` 与托管关系；超期仍 detached 才按原口径还原背景并移除。诊断失联快照由 `裁N` 改为 `裁N/缓W`（W=当前宽限表项数）。
  2. **进入编辑/独编定向补绘**：新增 `scheduleEditEnterKicks(source)`，在以下三个进入信号触发（500ms 同源去重）：`updateQsEditMode()` 扫描态/轮询态 false→true（来源 `编锚扫描/编锚轮询`），以及 `sampleStandalonePanel()` 首次发现 `tile_edit_scroll_view` 可见（来源 `独编面板`）。进入后 0/120/300ms 执行 `editEnterKick()`：仅遍历已在 `qsTileTargets` 且可见的上半区磁贴，缺 `MediaGlassDrawable` 时调用既有 `wrapQsTile(v,d)` 补包，并对磁贴与 `qsSliderTargets` 发一次 `invalidate()`，由既有 B 模糊/AGSL 绘制链重新武装；不做全树 BFS、不移动系统布局、不改变滑块形态。
  3. **进入时间线冻结**：新增最多 28 条的 `editEnterHist`，记录 `进 <来源> 块N 滑M`、每次 `补<delay> <来源> 显V 包W 玻G`、首次上半区玻璃绘制 `首玻 <mode> <View>`、`编退/独编隐`；诊断在 `独编[…]` 后追加 `进史[补K/包W/玻G …]`。诊断必须收起面板后导出，时间线保留收起前最后一次/最近会话。
  4. **独编会话帧分布**：进入时清零 `editSess*`，`enforceQsState` 滚动帧统计中当 `standaloneWasShown=true` 时额外记录 `独帧N/均Xms/卡J/峰Mms 布[<12/12-17/17-24/24-34/34-50/50-100/≥100]`，避免与主 QS/开关面板帧混在同一 `滚帧` 累计桶。
  5. 保留 dev-1374 的滚动 park 降载/停稳补绘与 `滚链` 计数、dev-1373 的超期 detached 清理；本版不回退这些实验口径。
- 未做与限制：未硬挂 `Window.OnFrameMetricsAvailableListener`——SystemUI 通知遮罩通过 WindowManager 直接添加 `NotificationShadeWindowView`，公开路径拿不到对应 PhoneWindow/Window；本版先用编辑会话帧分布、`滚预/玻绘/B糊` 与进入时间线定位。若仍需 RenderThread/GPU 分段，下一步经 root `dumpsys gfxinfo com.android.systemui` 会话 reset/导出或 Perfetto 验证，改前另列规格。
- 版本：`BuildTag.DIAG_BUILD=dev-1375`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1375.apk`（1,985,756 字节，SHA256 `4537a3886b1a59fc026551d07c27955c6cffa8b56c854c9a687aa5ecce51805e`，证书 SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）。
- 备份：`回溯点 dev-1375/`（before/after-src、sha256、spec-before/after、apk-sha256）。
- 复测：安装并重启 SystemUI/手机 → 第一次进入编辑/添加面板，立即观察上半区玻璃/磨砂是否在 0~300ms 内补齐；连续进出 2~3 次并快划添加列表；收起通知/控制中心导出**完整诊断**，回传 `进史/独帧/滚链/滚帧/帧布/慢帧末/耗段/QS失联(裁/缓)`。若出现退出编辑后旧玻璃残留，按 `回溯点 dev-1375/before-src` 回退宽限策略。

### §19.547 dev-1376（vc618）收纳面板弹出时暂停上半区 AGSL/Qyin（性能对照，保留 B 模糊中心）

- 背景：dev-1375 18:28 诊断显示首进包装并非延迟点（`+15ms 显18/包0/玻17`、`+17ms 首玻 B糊`），但独编滚动会话 `独帧174/均46ms/卡127/峰135ms`，其中 ≥34ms 101 帧、≥50ms 74 帧；Java 业务分段峰值不能解释全部长尾，需要验证上半区 QS 磁贴/滑块在收纳面板弹出期间继续绘制 AGSL 边带、整面折射与 Qyin 光感的 GPU/合成成本。用户明确选择“仅停 AGSL/Qyin，保留系统 B 模糊中心”的对照口径。
- 实验口径（临时，不代表最终材质定版）：
  1. 新增 `isStoragePanelAgslPauseActive()`：严格编辑态 `qsEditMode=true` 期间生效；`qsEditMode=false` 的独编路径以 `tile_edit_scroll_view` 缓存引用的 attached/VISIBLE/shown/alpha/可见比例判定，结果缓存 100ms，避免逐磁贴遍历父链。面板隐藏、退出编辑或进入新一轮编辑会话后自动恢复 AGSL/Qyin。
  2. 新增 `pauseTopQsAgsl(host,where)` 宿主白名单：仅处理 `qsTileTargets`、`qsSliderTargets`、`addPanelSaved` 中不属于底部 `tile_edit_scroll_view` 候选列表的上半区 QS 磁贴/滑块/严格编辑托管块；排除底部收纳候选、宿主大胶囊行、系统媒体卡、详情卡和过渡玻璃，避免误伤其他业务。
  3. 主 QS 磨砂 B 路：`drawBNativeBlurCenter()` 照常绘制；暂停期跳过 `draw(edgeOnly=true)` 边缘 AGSL、成功后的 `drawQyinCoat()`、快照磨砂的 `drawRim` 以及 B 中心失败后的整面 AGSL 兜底。B 中心成功即按成功返回，不把“未画 AGSL 边带”误判为边缘失败，也不主动 park B 模糊。非磨砂档没有 B 中心可保留，暂停期返回 false 交系统原底，避免透明空洞。
  4. 滑块：`sliderDrawAfter()` 暂停期不画 AGSL 边带/整面兜底且不执行“边缘失败后撤 B”；`sliderDrawBefore()` 的 B 模糊中心与蓝条/白轨原生内容链保持不变，非磨砂整面 AGSL 分支同步跳过。
  5. 严格编辑组合层 `EditAgslOverBlurDrawable`：底部候选列表仍走 dev-1371/1372 既有纯色+Qyin/滚动直通分支；上半区非 `addPanelFlat` 磨砂组合在 B 模糊已绘制时，`drawEditFrostedRim()` 直接返回，跳过 AGSL 边带与 Qyin。
  6. 诊断新增 `停折[总N/磁N/滑N/编N]` 与 250ms 节流末样本 `停折末[来源 View WxH]`；计数在每次 `scheduleEditEnterKicks()` 新会话清零，便于和 `独帧/帧布/滚链/B分` 同局对照。
- 已知视觉影响：本版是用户确认的性能 A/B，不是“模糊与折射同进退”最终规则的恢复；收纳/编辑面板可见期间，上半区可能呈现“有系统磨砂中心、无 AGSL 折射边/液态光感”的半套材质，退出面板后恢复。若性能无明显改善，应按 `回溯点 dev-1376/before-src` 回退本实验，继续用 root `dumpsys gfxinfo com.android.systemui` 或 Perfetto 查 RenderThread/SurfaceFlinger；不得把该临时半套状态直接定版。
- 版本：`BuildTag.DIAG_BUILD=dev-1376`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1376.apk`（1,985,756 字节，SHA256 `8a2abe726b652d9ef00e54911f51ed84bd9678b29e0521a580278772a2826e5d`，证书 SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）。
- 备份：`回溯点 dev-1376/`（before/after-src、sha256、spec-before/after、apk-sha256）。
- 复测：安装重启 SystemUI/手机 → 进入收纳/编辑面板并快划，主观对比 `独帧/帧布/卡帧/峰帧` 是否较 dev-1375 改善；同时确认上半区 B 模糊仍在、蓝条/音量条形态与交互正常、退出编辑后 AGSL/Qyin 恢复；收起通知/控制中心导出完整诊断，回传 `停折/停折末/独帧/滚帧/帧布/慢帧末/B分/滚链/进史`。

### §19.548 dev-1377（vc618）编辑会话计数、离屏静块短路、gfxinfo 摘要与底部 Qyin 暂停

- 背景：dev-1376 18:42 完整诊断中 `停折[总3192/磁2584/滑608/编0]`、`B糊10918退0`，暂停门控与 B 中心保留均生效；独编会话为 `135帧/均39ms/卡91/峰115ms`，较 dev-1375 的 `174帧/均46ms/卡127/峰135ms` 仅有小幅改善且操作样本不同，不能判定根因。全局累计 `绘进79207/玻绘39497/收空23562/快外23562/跳25943/添平光2844` 无法归因到单次会话。用户选择同时执行“会话计数+离屏短路+gfxinfo”和“底部 Qyin 也暂停”。
- 会话级归因：
  1. 新增 `editPerfBase` 与 `editPerfValues()`，在每次 `scheduleEditEnterKicks()` 新会话记录 `钩/玻/B/光/空/外/跳/静跳/平光/底停/滚直/park跳/补/补块/停折` 基线；`editEnterDiagText()` 末尾输出 `进耗[...]` 增量，未增长字段省略。
  2. 原有进程累计字段不重置，避免破坏既有诊断口径；仅 dev-1376 已声明的 `停折` 与本版新增 `底停/静跳` 在新会话清零。
- 离屏收纳静块短路：
  1. 新增 `storageScrollGeneration`，`tile_edit_scroll_view` 每次滚动回调递增；`storageOutsideQuietGen` 按 host 记录“已确认完全离屏且 B 已 park”的滚动代次。
  2. `storageQuietFastReject()` 在 `drawMedia()` 计时、GlassStyle、plan、B 统计之前只做 WeakHashMap 代次与 blur visible 检查；命中 `静跳` 时直接交还原 Drawable。
  3. `storageEarlyOutsideReject()` 仅在滚动代次变化、B 仍可见或首次离屏时执行视口几何、`noteStorageOrigFallback()`、`rejectStorageOutside()` 与 park；重新进入视口（relation≠2）移除标记。滚动后代次变化会自动恢复完整几何判定，不缓存旧坐标。
- 底部候选 Qyin：`drawAddPanelCoat()` 在 `isStoragePanelAgslPauseActive()` 期间直接返回 false，只保留 dev-1371 纯色 fill；新增 `底停` 计数和全局 `添平[.../底停N/...]`。滚动中原底直通口径不变。
- gfxinfo 系统帧摘要：
  1. 新编辑会话开始时后台守护线程执行 `dumpsys gfxinfo com.android.systemui reset`，3s 超时，不在主线程起 shell。
  2. 严格编辑退出（扫描/轮询 `编退`）或独编面板隐藏（`独编隐`）后延迟 700ms，后台执行 `dumpsys gfxinfo com.android.systemui`，解析 `Total frames/Janky frames/50/90/95/99th percentile/Number Missed Vsync`，写入 `进史 ... gfx[来源 总/卡/p50/p90/p95/p99/漏V]`；root 不可用或超时则记录 rc 与截断输出，不影响绘制。
  3. 该命令只在进入/退出编辑时触发，不挂每帧监听；SystemUI 无公开 PhoneWindow，因此本版仍不使用 `Window.OnFrameMetricsAvailableListener`。
- 安全边界：不改颜色、圆角、滑块形态、横屏界线、通知/媒体/详情/胶囊盒逻辑；不删除 B 模糊，不改变面板隐藏后的恢复路径。若 `静跳` 导致快速滚回时候选磁贴短暂无玻璃，按 `回溯点 dev-1377/before-src` 回退代次短路，仅保留计数/gfxinfo。
- 版本：`BuildTag.DIAG_BUILD=dev-1377`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1377.apk`（1,989,852 字节，SHA256 `8e52dbe1835ecc1695e292734fe87e0b2eec5ffad96cf63fa9115a9921e4920b`，证书 SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）。
- 备份：`回溯点 dev-1377/`（before/after-src、sha256、spec-before/after、apk-sha256）。
- 复测：安装重启 SystemUI/手机 → 进入收纳面板快划 10 秒以上 → 收起面板并等待约 1 秒让 gfxinfo 落诊断 → 收起通知/控制中心导出完整诊断；回传 `进史/gfx/进耗/独帧/帧布/添平/滚链/静跳`，并说明滚回候选区是否有白块、玻璃不恢复或模糊残留。

### §19.549 dev-1378（vc618）修复 gfxinfo 采集：SystemUI 进程直调 dumpsys 优先、su 兜底

- 背景：dev-1377 18:58:54 完整诊断 `进史[补9/包0/玻156 独帧23/均27ms/卡13/峰78ms 布[6/4/0/4/7/2/0] gfx[gfx采集失败:独编隐 rc=-1 Cannot run program "su": error=13, Permission denied]+1ms 进 独编面板 ... +2853ms 独编隐]`，`进耗[钩3064/玻986/B589/光139/空312/外312/跳316/静跳355/底停83/滚直36/park跳9/补2/补块171/停折651]`。会话计数、`静跳`、`底停`、`停折` 均生效；但 SystemUI 进程起 `su` 被 SELinux 拒绝（error=13），gfxinfo 摘要未采集到；且本次独编会话仅 2.85s、23 帧、只有 2 次小幅滚动（sy 0→-204→165），不能替代 10 秒连续 fling 样本。
- 修复口径（不改材质/绘制逻辑）：
  1. 新增 `runDirectGfxDumpsys(extra,timeout)`：SystemUI 进程直接 `ProcessBuilder("/system/bin/dumpsys","gfxinfo","com.android.systemui", ...extra)`，异步读输出、超时销毁。
  2. `requestEditGfxReset()`：先直调 `dumpsys gfxinfo com.android.systemui reset`；返回码 0 且输出无 `Permission Denial/requires/Unknown/Exception` 即判定成功并记 `直`，否则兜底 `RootShell.run(...)` 并记 `su`；两者失败写 `gfx重置失败[...]`。
  3. `requestEditGfxCapture()`：先直调 `dumpsys gfxinfo com.android.systemui`，输出含 `Total frames` 或 `Janky frames` 即解析并记 `重置X 来源 直 总..`；否则 su 兜底；两者失败把 `直[...] su[...]` 原因都写入 `gfx[...]`。
  4. 保留 dev-1377 会话计数、静跳、底停和 dev-1376 上半区暂停口径；仅修采集通道和错误信息。
- 版本：`BuildTag.DIAG_BUILD=dev-1378`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1378.apk`（1,989,852 字节，SHA256 `28a2553c6ce15c37643ee5de87f05cb49f884e218a0078fa5bb04c8fca7af9c5`，证书 SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`）。
- 备份：`回溯点 dev-1378/`。
- 复测：安装重启 SystemUI/手机 → 进入收纳/编辑面板，**连续上下快划至少 10 秒**，确保会话帧数接近或超过 100 → 退出并等 1 秒 → 收起通知/控制中心导出完整诊断；重点回传 `gfx[...]`、`进耗[...]`、`独帧/帧布`、`滚史`、`添平`、`停折`。若 `gfx` 仍失败，把 `直[...] su[...]` 原文发来，不再在 SystemUI 内继续加 su 尝试。

### §19.550 dev-1379（vc618）收纳 fling 候选磁贴最前置原生旁路：跳过内层几何/B/Qyin/统计

- 背景：dev-1378 19:06 长样本已打通 SystemUI 直调 gfxinfo：`总1251/卡871(69.62%)/p50=53/p90=113/p95=129/p99=150/漏V672`；同局 `独帧304/均43ms/卡207/峰127ms`。会话计数中 `停折4884`、`底停280/光0` 证明上半 AGSL/Qyin 与底部 Qyin 暂停均命中，但 `空11772/外11772/跳14335`、`静跳3136`、`滚直3511` 仍高；`静跳` 依赖滚动代次不变，连续 fling 时代次持续变化，无法覆盖主要滚动帧。既有 dev-1372 滚动直通位于 `drawMediaImpl()` 内，前面仍有计时、详情覆盖判断、离屏几何、clip、alpha、GlassStyle 配置读取、pause 门控等成本。
- 用户确认方案：dev-1379 采用“滚动期最前置原生旁路”，仅作用于 `tile_edit_scroll_view` 候选列表；停稳后恢复既有 dev-1371/1376/1377 材质与降载口径。
- 生效口径：
  1. 新增 `addPanelRollEarlyCnt` 与 `storageRollNativeFastReject(host)`：仅用缓存的 `storageScrollViewOf(host)` 归属、`attachStorageScrollClipListener()` 和 `storageLastScrollAt` 判断是否处于最后一次滚动回调 120ms 内；不做屏幕视口几何、`getLocationOnScreen`、B blur 状态、白冻记录、Qyin/AGSL、`parkBBlur` 或 plan 构建。
  2. `drawMedia()` 在 `storageQuietFastReject()`、`System.nanoTime()` 计时和 `drawMediaImpl()` 之前调用该短路；命中即返回 false。对 `MediaGlassDrawable` 背景由既有 `drawOrigOnly()` 画系统原 Drawable（orig alpha 已由 `setAlpha()` 同步），对 View after-draw 钩子则表示本帧不叠加模块层；原生父容器裁剪与 View alpha 不变。
  3. 停稳 ≥120ms 后自动回到原路径：底部候选仍按 dev-1371 纯色底（dev-1377 面板期 Qyin 暂停）绘制，离屏块仍走 dev-1377 代次静块短路与 park 逻辑；不主动还原/重包 View，不改变系统布局。
  4. 严格编辑组合层 `EditAgslOverBlurDrawable` 保留 dev-1372 分支及退出/forceHidden 优先顺序；当前 Flyme 独编路径实测以 `MediaGlassDrawable` 为主，本版最前置短路首先覆盖该主路径，避免在退出编辑转场中跳过必要的组合层 withdraw。
  5. 诊断：`进耗[...]` 在 `滚直` 后新增 `前滚N`（会话增量）；全局 `添平[.../滚直J/前滚K]`；200ms 节流末样本 `平末[前滚 <类名> WxH]`。原有 `滚直/静跳/空/外/跳/B/停折/底停/gfx` 字段保留。
- 明确不做：不改颜色、圆角、滑块形态、蓝条/音量条、横屏 `x=1200` 界线、通知/媒体/详情/胶囊盒；不删除 B 模糊、AGSL、Qyin 或任何停稳材质代码；不把 120ms 窗口扩展到主 QS/通知/页面横滑；未 commit/tag/push、未删旧回溯点。
- 风险与回退：fling 中候选磁贴会短暂回到系统原底（与 dev-1372 相同的临时观感），但本版进一步减少每帧内层判定；若快速滚回时出现白块、模糊残留、停稳后不恢复或退出编辑异常，按 `回溯点 dev-1379/before-src` 回退到 dev-1378。
- 版本：`BuildTag.DIAG_BUILD=dev-1379`（1.06.18/vc618）。
- 复测：安装重启 SystemUI/手机 → 进入收纳/编辑面板连续快划至少 10 秒，主观对比是否比 dev-1378 更接近禁用模块基线；停稳与快速滚回后确认纯色底恢复、无白块/残影/模糊方块；退出编辑再进一次确认背景正常；收起通知/控制中心导出完整诊断，回传 `gfx/进耗（尤其 前滚/滚直/静跳/空外跳/B）/独帧/帧布/滚史/添平`。

### §19.551 dev-1380（vc618）收纳 fling 窗口内暂停 preDraw 主扫/紧补：滚动期每帧预扫降载

- 背景（dev-1379 19:31:52 完整诊断）：`前滚8242/滚直0`，候选磁贴最前置旁路已大量命中；`gfx[重置直 独编隐 直 总961/卡551(57.34%)/p50=22/p90=69/p95=97/p99=250/漏V450]`，较 dev-1378（69.62%，p50=53）明显改善；`独帧216/均37ms/卡136/峰120ms 布[28/20/25/40/38/62/3]`。`进耗[钩23570/玻2947/B2860/光280/空209/外209/跳209/静跳497/底停164/前滚8242/park跳454/补3/补块396/停折3146]` 显示候选列表自身绘制已显著下降。但 `耗段[预719次均3652us峰74433us 滚预289次均5301us峰74433us 玻绘4136次均163us峰13373us B糊4225次均103us峰29141us ... 段[显包11/58µs×334 滞回9/46µs×319 编态10/63µs×319 过态135/1153µs×319 主扫242/1800µs×319 紧补19/273µs×319]]` 与 `慢帧末[61ms 预10ms 编0 玻绘3887 B糊4045]` 表明：滚动帧内 `enforceQsState` 仍每帧执行 `applyQsTrans`（过态）与 `sweepQsVisibleTiles`（主扫）并跑 `tightRescanVisibleQs`（紧补），合计约 3.2ms/帧、峰 74ms；顶部区非候选宿主仍各帧重画玻绘/B糊约 3.8ms/帧。`白帧4 ConnectivityQSTileViewImpl@88,329` 属顶部区、不在 `tile_edit_scroll_view` 内，非 `前滚` 误命中。
- 用户选定方案（2 选 1 中选 1）：只停 `主扫 + 紧补`，保留 `过态 applyQsTrans`。
- 生效口径：
  1. `enforceQsState` 的 `qsVisible` 分支内计算 `storageRollPre = isStorageRollRecent() && isStoragePanelAgslPauseActive()`（仅缓存的时间戳/parent 归属与 100ms 可见缓存，不做全树查询）。
  2. `storageRollPre == true` 时：跳过 `pdTime(7) { tightRescanVisibleQs(now, becameVisible) }`（计 `滚紧跳`）与 `pdTime(6) { sweepQsVisibleTiles(now) }`（计 `滚扫跳`）；`applyQsTrans()`、`updateQsEditMode()`、`becameVisible` 首探、`scanCompactQsHeader`、detached 清理与 `pdTime` 内其余轻量段保持不变。
  3. 停稳首个 preDraw（`storageRollPre == false` 且上次跳过）：把 `lastQsSweepAt=0 / qsTightLastAt=0 / qsTightWinCnt=0` 放开节流，当帧立即恢复主扫与紧补（计 `滚补扫`）；既有 `addRollSettleRunnable`（滚动停稳 140ms 的 park + 目标 invalidate）保持不动。
  4. 非收纳滚动（主 QS 下拉/通知滚动/页面横滑等）不命中 `isStorageRollRecent()`，扫描与紧补逻辑完全不变。
  5. 诊断：`进耗` 增加 `滚扫跳N / 滚紧跳N / 滚补扫N`；全局 `添平[.../前滚N/滚扫跳N/滚紧跳N/滚补扫N]`；`resetStandaloneSession()` 复位 `storageRollPreSkipped`。
- 明确不做：不改 `applyQsTrans`/停折暂停范围、不改上半区玻绘/B 模糊提交、不改材质颜色/圆角/滑块/横屏界线/胶囊盒；不扩展到主 QS 或通知列表；不 commit/tag/push、不删旧回溯点。
- 风险与回退：滚动期暂停主扫/紧补期间，若系统新换底的非候选阴影磁贴可能短暂不被发现（由 setBackground 钩子、停稳 `滚补扫` 与既有 `addRollSettleRunnable` 兜底）；若停稳后出现白块/玻璃缺失/模糊残留，或 `滚扫跳/滚紧跳` 命中但 gfx 无改善，按 `回溯点 dev-1380/before-src` 回退到 dev-1379。
- 版本：`BuildTag.DIAG_BUILD=dev-1380`（1.06.18/vc618）。
- 复测：安装重启 SystemUI/手机 → 进入收纳/编辑面板连续上下快划 10 秒 → 停稳、快速滚回、退出编辑各看一次 → 收起通知/控制中心导出完整诊断；回传 `gfx/进耗（重点 前滚/滚扫跳/滚紧跳/滚补扫/停折）/独帧/帧布/滚预耗段/添平`，并说明滚动与停稳后有无白块或玻璃不恢复。

### §19.552 dev-1381（vc618）收纳 fling 窗口内编辑态降载：保留边界遮罩 mask，延后编扫 BFS/cover 重建与第二轮编标

- 背景（dev-1380 20:05 诊断，同进程 pid 29237，单次编辑会话累计 1817 帧）：`添平[直1659/组572/光0/底停1711/滚直3512/前滚101377/滚扫跳3465/滚紧跳2828/滚补扫16]`，会话 `进耗[.../前滚72403/滚扫跳2584/滚紧跳1947/滚补扫12/park跳2382/补12/补块1140/停折21718]`；独编帧 `1817帧/均16ms/卡526(28.9%)/峰95ms 布[<12:860/12-17:191/17-24:190/24-34:432/34-50:127/50-100:17/≥100:0]`，较 dev-1379 19:31（216帧/均37ms/卡63%/≥50ms 30%/≥100ms 3帧）大幅改善。剩余 preDraw 热点（全局累计）：`滚预2385次均981us峰19572us`，段 `编扫1007/19343µs×449`（sweepEditVisibleTiles）、`编标264/5708µs×722`（每帧两次 markEditGlassTile 全量循环）、`过态53/5022µs×2765`；主扫/紧补已降到 31/16µs 均。`白帧75` 仍为首次进编辑 +520ms 的 `UnifiedQSTileView:... bg=null` 容器，非滚动引入。
- 用户确认范围：滚动窗口内只保留 `addPanelSaved` 的边界裁切 mask（y=1189 界线不动），把编扫的 BFS 补包 / cover 重建和第二轮 `编标` 延后到停稳补扫。
- 生效口径：
  1. `enforceQsState` 在 `updateQsEditMode()` 之后计算 `storageRollPre = isStorageRollRecent() && isStoragePanelAgslPauseActive()`（与 dev-1380 同取值点）；停稳复位（清 `lastQsSweepAt / qsTightLastAt / qsTightWinCnt`）提前到该帧 mark 循环之前，并新增 `lastEditSweepAt = 0L` 使停稳首帧立即做一次完整编扫；`storageRollRescanKickCnt`（滚补扫）计数不变。
  2. `editActive` 时 `applyQsTrans()` 之后的第二轮 `markEditGlassTile` 全量循环在 `storageRollPre` 下跳过（计 `编标跳`）；`applyQsTrans()` 之前的第一轮循环保留。
  3. `sweepEditVisibleTiles(now, rollDefer)`：120ms 节流与 `addPanelSaved` 的遮罩遍历保持（隐藏释放、复合层换底重建、`editMaskReason` + `applyEditTileMask/clearEditTileMask`，覆盖 `祖a/裁/收a/收移/收态/板/隐`）。`rollDefer=true` 时不调用 `buildEditCoverLayers()`，改用缓存 `editCoverSnap`（非空时刷新 `editCoverSnapAt`）；不构造 `buildEditSweepRoots()`、不跑 ≤1100 节点 BFS、不调用 `markEditGlassTile`、不调用 `finishEditBoundaryCandidates/finishEditPanelNodes`（不覆盖已有边界快照）；改用 `editPanelSnap` 的收滚节点调用 `noteEditPanelScroll` 保留滚史；计 `编扫跳` 并照常 `recordEditSweep`。
  4. 非滚动帧 / 停稳首帧 `rollDefer=false`：编扫完整路径（重建 cover、BFS、边界/面板节点采集）原样执行。
  5. 诊断：`进耗` 增加 `编扫跳N / 编标跳N`；`编耗` 追加 `/跳N 标跳N`；`resetStandaloneSession` 不改这些进程累计计数（进耗为编辑会话增量）。
- 明确不做：不改 `applyQsTrans`（过态）与停折/材质/颜色/圆角/滑块/横屏 x=1200 界线；不改主 QS 与通知列表滚动路径；不改首次进编辑的白帧检测与 kick 补包时机；不 commit/tag/push、不删旧回溯点。
- 风险与回退：滚动期跳过 BFS 后，新露出的候选/上半区磁贴或系统换底磁贴可能最多延迟到停稳首帧（≤1 帧 + 140ms settle invalidate）才重包；若停稳后出现白块、玻璃缺失、遮罩残留或 gfx 无进一步改善，按 `回溯点 dev-1381/before-src` 回退到 dev-1380。
- 版本：`BuildTag.DIAG_BUILD=dev-1381`（1.06.18/vc618）。
- 复测：安装重启 SystemUI/手机 → 打开收纳/编辑面板连续快划多轮 10 秒以上 → 停稳观察一次、再快划停稳、退出编辑 → 收起通知/控制中心导出完整诊断；重点回传 `独帧均/卡/峰/布`、`进耗（前滚/滚扫跳/编扫跳/编标跳/滚补扫）`、`编耗`、`滚预耗段`，并说明滚动与停稳后有无白块/玻璃不恢复/界线越界。

### §19.553 dev-1382（vc618）编辑页 AGSL/Qyin 暂停收窄到收纳 fling 窗口，停稳恢复

- 背景：dev-1381 20:29（壁纸源开、实时条带关、SystemUI 新建进程）同路径独编会话约 22s：gfx `总4480/卡314(7.01%)/p50=7/p90=16/p95=19/p99=34`，`独帧1249/均10ms/卡51(4.1%)`；20:31 用户关闭「折射桌面壁纸」并重启 SystemUI 后，约 18.4s 会话为 gfx `总1766/卡984(55.72%)/p50=18/p90=36/p95=44/p99=97`、`独帧640/均21ms/卡251(39.2%)`，且 `前滚/玻/B/光/停折` 会话频率放大约 8～12 倍。该对照说明实时条带抓帧与高频重绘是滚动负载来源之一，但不改变 dev-1376 临时门控的观感问题：用户 20:25 截图反馈“进编辑面板后只有系统模糊、没有 AGSL”。代码确认 `isStoragePanelAgslPauseActive()` 在严格编辑态 `qsEditMode=true` 或独编面板可见期间全程为真，导致静止浏览和停稳后也跳过 AGSL 边带/整面折射/Qyin。
- 用户确认方向：先做 A 方案，把 dev-1376/1377 的“面板可见期暂停”收窄为“仅收纳列表滚动窗口暂停”；壁纸自适应条带与默认值调整另列规格，不在本版修改。
- 生效口径：
  1. 保留 `isStoragePanelAgslPauseActive()` 的“编辑/收纳面板是否可见”语义，继续供 dev-1380/1381 扫描降载门控 `storageRollPre` 使用；新增 `isStorageAgslRollPauseActive()`，仅当面板可见且 `isStorageRollRecent()`（`tile_edit_scroll_view` 最后滚动回调 120ms 内）时为真。
  2. `pauseTopQsAgsl()` 与底部候选 `drawAddPanelCoat()` 改用滚动窗口门控；静止进入编辑页、浏览已添加磁贴/滑块、滚动停稳超过 120ms 后恢复 AGSL 边缘/整面折射与 Qyin。B 模糊中心、系统模糊提交、滑块原生轨道/蓝条、`y=1189` 裁切和横屏边界均不变。
  3. 新增一次性恢复边沿计数 `storageAgslResumeCnt`（诊断名 `AGSL恢/恢`）：滚动暂停 episode 开始后置位 `storageAgslRollPaused`；既有 `addRollSettleRunnable` 在最后一次滚动 140ms 后执行 park 补做与四类 QS 目标 `invalidate()` 前清除该标记并计数一次，使停稳帧立即重绘 AGSL/Qyin。连续滚动通过既有 `removeCallbacks/postDelayed` 合并，不重复计数。
  4. 新一轮 `scheduleEditEnterKicks()` 会话清零 `停折/底停/AGSL恢` 与暂停 episode 标记；进程累计诊断 `停折[...]` 末尾追加 `/恢N`，`进耗[...]` 追加 `AGSL恢N`（仅增量 >0）。
  5. 收纳候选列表滚动中原生旁路、dev-1379 `前滚`、dev-1380 `滚扫跳/滚紧跳/滚补扫`、dev-1381 `编扫跳/编标跳` 与停稳补扫逻辑保持不变；本版只改变 AGSL/Qyin 暂停的时间范围和恢复重绘。
- 明确不做：不修改「折射桌面壁纸」默认值、不新增滚动期挂起实时条带/壁纸源自动切换、不改 root/Shizuku/无障碍帧源与字色判定；不删除 B 模糊或用快照玻璃替代系统模糊；不改主 QS、通知、媒体卡、详情、胶囊盒、横屏 `x=1200` 与竖屏 `y=1189` 边界；未 commit/tag/push、未删旧回溯点。
- 风险与回退：滚动期仍暂停 AGSL/Qyin 以保留 fling 降载，若停稳 140ms 后出现 AGSL/Qyin 未恢复、边缘残留或额外重绘卡顿，按 `回溯点 dev-1382/before-src` 回退到 dev-1381；若静止编辑页恢复 AGSL 后 GPU 负载/发热明显上升，再单独评估滚动期自适应条带方案。
- 版本：`BuildTag.DIAG_BUILD=dev-1382`（1.06.18/vc618）。
- 复测：安装重启 SystemUI/手机 → 进入编辑页但不滚动，确认顶部磁贴/滑块与候选区恢复 AGSL/Qyin；连续快划时允许临时降载，停稳约一帧后折射/光感恢复且无白块/模糊残留；退出再进、横竖屏各看一次；收起通知/控制中心导出完整诊断，回传 `进耗（停折/AGSL恢/底停）`、`停折[...]`、`独帧/帧布/gfx` 与主观滚动流畅度。

### §19.554 dev-1383（vc618）收纳 fling 窗口合并实时条带广播失效，停稳补最后一帧

- 背景：dev-1382 20:45 壁纸关/实时条带开样本仍为约 26.7s 编辑会话 gfx 卡顿 53.14%、`独帧均19ms/卡29.1%`，会话 `前滚43065/玻11528/B11700/光5149/停折10876`；20:50 壁纸开且有真实 fling 的样本为 gfx 卡顿 4.71%、`独编帧均10ms`。代码核对发现 `GlassSnapshot` 每收到一帧实时条带都会在主线程 `notifyViews()`，对所有已 `register(view)` 且 `isShown` 的玻璃宿主执行 `invalidate()`；dev-1379～1382 的滚动旁路、扫描延后和 AGSL 暂停只减少单次绘制内部工作，没有切断条带帧对整棵 QS 玻璃树的失效唤醒。壁纸静态源不会逐帧产生该广播，因此与真机主观改善和计数方向一致。
- 用户确认：按助手推荐方向实施滚动期条带广播抑制实验；本版只处理条带驱动的 QS 失效合并，不改壁纸开关、抓帧来源或默认值。
- 生效口径：
  1. `GlassSnapshot` 新增仅用于实时条带帧的 `stripViewInvalidateFilter` 与 `条收/跳块/跳帧` 只读计数；壁纸帧、无障碍/Shizuku 帧、hostBlur 帧和 `fireReady()` 仍走原 `notifyViews()`，不被本闸门延迟。
  2. `ShadeGlassSkin` 将过滤范围限定为 `isStorageRollRecent()`（缓存的 `tile_edit_scroll_view` 归属仍 attached，且最后滚动回调/识别到的纵向 `onQsScrollTo` 在 120ms 内）。窗口内仅推迟 `qsTileTargets / qsSliderTargets / qsDetailTargets / addPanelTiles / addPanelSaved` 中 QS/编辑玻璃宿主的条带 `invalidate()`；媒体卡、详情外窗口、宿主大胶囊行、胶囊盒和其他注册 View 不命中过滤，继续随条带刷新。
  3. 被跳过期间最新条带 Bitmap、`contentVersion`、原点/缩放和字色采样仍照常更新；本改动只跳过 View 失效，不丢帧、不停止条带接收/转发、不改变 root/Shizuku/无障碍抓帧与字色判定。
  4. 最后一次滚动 140ms 后复用既有 `addRollSettleRunnable`：原有 B blur park 补做与 `qsTileTargets/qsSliderTargets/qsDetailTargets/addPanelTiles` 重绘保持不变；若本滚动 episode 内存在被跳过的条带失效，则计一次 `条补`，使停稳帧读取最新条带并恢复折射/B 模糊坐标。连续滚动仍由既有 remove/postDelayed 合并为一次 settle。
  5. 新编辑会话 `scheduleEditEnterKicks()` 将 `条补` 清零，并以当前 `GlassSnapshot` 累计跳块数作为会话基线；`进耗[...]` 增加 `条收N/条跳N/条补N`（仅增量 >0），全局诊断增加 `条刷[收N/跳块N/跳帧N/补N]`。
- 明确不做：不修改「折射桌面壁纸」开关语义/默认值，不做滚动期自动切换壁纸源，不关闭实时条带或系统 B 模糊，不改 AGSL/Qyin 停稳恢复口径、滑块原生形态、蓝条边界、横屏 `x=1200`、竖屏 `y=1189` 裁切、通知/媒体/详情/胶囊盒逻辑；不把全局 miss 码或 `EditAgslOverBlurDrawable` 诊断识别修正混入本版；未 commit/tag/push、未删旧回溯点。
- 风险与回退：收纳 fling 中 QS 玻璃宿主可能少几次条带驱动重绘（与 dev-1379 滚动降载同属临时窗口），停稳 140ms 必须补刷；若出现停稳后折射冻结、旧帧残影、B 模糊区域错位、顶部磁贴不恢复或退出编辑异常，按 `回溯点 dev-1383/before-src` 回退到 dev-1382。
- 版本：`BuildTag.DIAG_BUILD=dev-1383`（1.06.18/vc618）。
- 复测：安装重启 SystemUI/手机，关闭「折射桌面壁纸」并保持实时条带开启 → 进入收纳/严格编辑页连续快划 10 秒以上，停稳停留 2～3 秒，快速滚回和退出编辑各一次；收起通知/控制中心导出完整诊断，回传 `gfx/进耗（条收/条跳/条补/前滚/停折/AGSL恢）/条刷/独帧/帧布`，并说明滚动流畅度、停稳后是否有折射冻结、残影或模糊错位。

### §19.555 dev-1384（vc618）编辑面板静止期合并重复条带帧，运动/进出场/停稳恢复放行

- 背景：dev-1383 21:14 壁纸开样本约 14.00s 独编会话为 gfx `总2973/卡225(7.57%)/p95=21/p99=36/漏V169`、`光244/B555/玻527`、`条刷[收0]`；21:15 壁纸关/实时条带开且未重启 SystemUI 的约 21.75s 同路径样本为 gfx `总3057/卡962(31.47%)/p95=34/p99=57/漏V840`、`光4256/B1566/玻2048`。dev-1383 滚动闸门已命中（会话 `条收434/条跳39296/条补2`，全局 `条刷[收739/跳块39296/跳帧374/补2]`），但该闸门只在最后滚动 120ms 内生效；编辑面板停留、低速滚动间隙和停稳阶段，近似静态条带仍逐帧唤醒顶部 QS/滑块等玻璃宿主。收纳候选自身 Qyin 仅 `平光144`，总会话 `光4256` 说明主要额外提交位于既有 QS/滑块玻璃路径。两次操作时长、fling 强度和磁贴数不同且未重启，不作为严格 A/B；本版先做可回退的重复帧合并实验。
- 用户确认：按助手提出的 dev-1384 范围实施；不改变「折射桌面壁纸」语义、默认值、抓帧来源、字色判定、系统 B 模糊或 AGSL/Qyin 材质口径。
- 生效口径：
  1. `GlassSnapshot` 新增条带主线程通知帧序号 `stripNotifyFrameCount()`；既有 `stripViewInvalidateFilter` 仍只作用于实时条带帧，壁纸、hostBlur、普通快照和字色帧不受影响。
  2. `ShadeGlassSkin` 的条带策略仅在 `isStoragePanelAgslPauseActive()` 为真（严格编辑 `qsEditMode=true`，或 Flyme 独编 `tile_edit_scroll_view` 面板实际可见）且目标属于 `qsTileTargets / qsSliderTargets / qsDetailTargets / addPanelTiles / addPanelSaved` 时生效；媒体卡、大胶囊行、通知、详情、过渡层、胶囊盒和其他注册 View 不延迟。
  3. 策略分槽：面板外为放行；最后收纳滚动 120ms 内沿用 dev-1383 滚动合并；`GlassSnapshot.sceneStill()==false`（真实背景在动）放行；进编辑会话前 500ms 与每次滚动 settle 后 300ms 为强制放行；其余“面板可见、滚动窗口外、场景静止”的重复条带帧跳过 QS/编辑宿主的 `invalidate()`。
  4. 被合并期间条带 Bitmap、原点/缩放、`contentVersion`、hostBlur 与字色采样仍照常更新；View 自身状态变化、系统布局/动画和既有 settle 显式 `invalidate()` 不经过条带过滤器，仍会立即绘制并读取最新帧。退出编辑面板后面板条件为假，所有条带广播恢复原行为。
  5. `addRollSettleRunnable` 保留原有 B blur park 补做、四类目标显式重绘和 `条补` 判定，并打开 300ms 强制放行窗口；`scheduleEditEnterKicks()` 打开 500ms 强制放行窗口，避免首进/换底/停稳恢复被静态合并延迟。
  6. 诊断：`进耗[...]` 在 `条跳` 后增加 `条静N/条放N`（会话增量 >0 时输出），全局 `条刷[...]` 改为 `收N/跳块N/跳帧N/静帧N/放帧N/补N`。`条静/静帧` 表示存在已显示 QS 目标的静止合并通知帧，`条放/放帧` 表示运动或强制窗口放行帧；`跳块` 仍为按 View 跳过次数，`跳帧` 仍为至少跳过一个 View 的通知帧。
- 明确不做：不做壁纸自适应切换、不关闭实时条带、不降低 root/Shizuku/无障碍抓帧频率、不把静态判定用于字色或壁纸选择；不改滑块形态/蓝条边界、横屏 `x=1200`、竖屏 `y=1189` 裁切、通知/媒体/详情/胶囊盒/游戏守护；不修正全局 B miss 码串台和严格编辑白帧探针识别；未 commit/tag/push、未删旧回溯点。
- 风险与回退：若静态判定漏检小幅动态背景，编辑面板内 QS 玻璃可能少几次条带驱动重绘；但系统 View 自身失效、真实运动 600ms 判定、进出场/settle 强制窗口和退出后面板放行构成兜底。若出现静止画面折射冻结、状态变化不刷新、停稳残影、退出编辑不恢复或滚动流畅度无改善，按 `回溯点 dev-1384/before-src` 回退到 dev-1383。
- 版本：`BuildTag.DIAG_BUILD=dev-1384`（1.06.18/vc618）。
- 复测：安装并重启 SystemUI/手机，关闭「折射桌面壁纸」、保持实时条带开启；进入独编/严格编辑页后先静止 3～5 秒，再连续快划 10 秒以上，停稳 2～3 秒，快速滚回、切换磁贴状态（如可行）并退出编辑。收起通知/控制中心后导出诊断，回传 `gfx/进耗（条收/条跳/条静/条放/条补/光/B/玻/前滚）/条刷/独帧/帧布`，并确认静止、滚动、停稳和退出后无折射冻结、旧帧残影、白块或模糊错位。

### §19.556 dev-1385（vc618）仅修编辑会话诊断冻结与 Flyme 独编独立会话采样

- 背景：dev-1384 21:39 严格编辑样本在 21:42 同一进程再次导出时，`编进1/编帧891/gfx 总3756/卡514(13.68%)/+19145ms 编退` 完全未变，但全局与 `进耗` 的 `条收/条静/条放/条补` 继续增长（`条静` 由 3 增至 607、`条放` 由 30 增至 84、`条补` 由 5 增至 14），且 `独帧` 由 1016 增至 2670。核对代码确认：`editPerfBase` 只在严格编辑进入时建立，退出后 `editPerfDeltaText()` 继续用当前全局值相减；`recordEditSessionFrame()` 未按当前编辑会话门控；`sampleStandalonePanel()` 与 `standaloneEditSummaryText()` 以 `editEnterCnt>0` 直接返回，导致严格编辑退出后的 Flyme 独编页面既无法建立独立基线，也不输出 `独编[...]` 摘要，却继续把全局增量混入严格编辑的 `进耗/独帧`。该混样本不能用于评估静止/滚动性能。
- 用户确认：仅按助手列出的诊断口径修改项实施 dev-1385；不改条带合并、材质、壁纸源、抓帧频率、默认值或页面行为。
- 生效口径：
  1. 严格编辑进入时清空 strict 冻结快照；严格编辑退出时在 `updateQsEditMode` 两个分支先 `freezeStrictSessionSnapshot()`，把 `补/包/玻`、`独帧/均/卡/峰/布`、`进耗[...]`、`进史` 历史文本一次性冻结，退出后的全局增量不再计入；`gfx` 由既有 `requestEditGfxCapture(..., "strict")` 异步完成后写入 `strictFrozenGfx`。
  2. 严格编辑帧统计仅在 `qsEditMode` 或 `standaloneWasShown` 会话内记录；`editEnterDiagText()` 在严格编辑进行中输出实时 `进史/进耗`，退出后输出冻结的 `进史/进耗`，不再随全局计数变化。
  3. Flyme 独编路径不再因 `editEnterCnt>0` 被永久屏蔽：`sampleStandalonePanel()` 仅在 `qsEditMode` 时跳过，并增加严格退出后 `editModeLastTrueAt` 500ms 宽限，避免退出动画残留的 `tile_edit_scroll_view` 误开独编会话。独编首次可见时 `clearSoloFrozenSnapshot()`、重置独编树采样并 `scheduleEditEnterKicks("独编面板")`，复用同一套按键/进入补包、`editPerfBase` 基线和 gfx reset（重置原因区分 `进独编`）；独编隐藏时 `freezeSoloSessionSnapshot()` 冻结 `独帧/独耗/独史`，并 `requestEditGfxCapture("独编隐", "solo")` 把 gfx 写入 `soloFrozenGfx`。
  4. `独编[...]` 摘要不再因 `editEnterCnt>0` 隐藏，除原有 `龄/显/界/采样/越/编树/滚史` 外，增加 `独史[补/包/玻 独帧... gfx[...] +...]独耗[...]`；独编进行中显示实时值，隐藏后显示冻结会话快照。严格编辑进行中仍隐藏独编摘要，避免两套现场同时输出。
  5. 全局 `条刷[...]` 仍保持进程累计值，不改其字段定义；本次只修正会话归属、冻结与独编摘要。`requestEditGfxCapture` 新增槽位参数 `strict/solo/live`，strict/solo 结果不再覆盖实时 `editGfxInfo`。
- 明确不做：不修改条带静态合并策略、滚动窗口、AGSL/Qyin 暂停/恢复、系统 B 模糊、滑块、裁切边界、壁纸/条带开关默认值或宿主注入行为；不修正 `白帧/糊码` 探针口径；未 commit/tag/push、未删旧回溯点。
- 风险与回退：若冻结快照导致严格编辑退出后的 `进史/进耗` 不显示、独编摘要缺失或 gfx 槽位错位，按 `回溯点 dev-1385/before-src` 回退到 dev-1384；该版本不改变运行时绘制，只影响诊断输出。
- 版本：`BuildTag.DIAG_BUILD=dev-1385`（1.06.18/vc618）。
- 复测：安装并重启 SystemUI/手机；① 在严格编辑页静止 3～5 秒后滚动 10 秒、停稳退出，收起通知/控制中心立即导出一次；② 再进入 Flyme 独编页静止 3～5 秒后滚动，再退出并导出一次。检查严格编辑 `进史/进耗` 在导出时应保持不变，独编出现 `独编[...]独史[...]独耗[...] gfx`，且 `条静/条放` 只归属于对应会话。

### §19.557 dev-1386（vc618）编辑面板条带失效过滤扩到语义 QS 宿主，补残漏诊断

- 背景：dev-1385 21:57 完整诊断首次给出干净 Flyme 独编会话（`qsEditMode=false`、`编进0`；`+1ms 进 → +29646ms 独编隐`，冻结后不再增长）：`独帧1286/均12ms/卡92/峰74ms`、`gfx 总4563/卡1030(22.57%)/p50=8/p90=21/p95=32/p99=77`；会话 `条收749/条静176/条放32/条补6/条跳75066`。按 `条收749` 折算，会话 `玻2244≈2.996/帧`、`B1428≈1.906/帧`、`光5172≈6.905/帧`，说明每帧条带仍有约 3 个已注册玻璃宿主通过过滤并被 `invalidate()`；`B分` 中 `媒0/详0`、仅磁贴/滑块有绘制，`B因` 也记录到祖层 `mz_qs_root a=0.00` 的 `QSTileViewImpl` 仍在尝试 B 糊。代码核对：`GlassSnapshot.notifyViews()` 对条带帧仅检查 `v.isShown`，`ShadeGlassSkin.isStripDeferredQsHost()` 只按 `qsTileTargets/qsSliderTargets/qsDetailTargets/addPanelTiles/addPanelSaved` 对象身份命中，未进入这些集合的包裹层、旧宿主或隐藏 QS 磁贴仍逐帧被唤醒。该样本同一操作路径下仍比壁纸开（参考 `独帧均9ms/卡21/峰45`）卡顿，且过滤命中证据与漏网比例吻合。
- 用户确认：按助手列出的 dev-1386 规格项实施；只扩大条带失效过滤到语义 QS 宿主并补诊断，不改采样源、默认值、材质与绘制链路。
- 生效口径：
  1. `isStripDeferredQsHost(v)` 在原有身份集合之外，增加语义归属：`isQsTileClassName(v.javaClass.name) || isQsTileNode(v) || isSliderBarView(v) || storageScrollViewOf(v) != null`；命中即按既有 `stripCoalesceMode()` 的 `1=滚动合并 / 2=真实运动放行 / 3=进出场或 settle 强制放行 / 4=静止合并` 处理，不单独改变 120/140/300/500ms 阈值。
  2. 过滤仍仅在 `isStoragePanelAgslPauseActive()` 为真（严格编辑 `qsEditMode=true` 或 Flyme 独编 `tile_edit_scroll_view` 可见）且处理实时条带帧时生效；壁纸帧、hostBlur 帧、普通快照与字色帧不经过该过滤器。媒体卡、大胶囊行、通知玻璃、详情外窗口、胶囊盒、系统 B 模糊中心和 settle 显式重绘保持原行为，不纳入拦截。
  3. 对面板活跃期仍通过过滤的非目标注册宿主只记账不拦截：累计 `stripResidualPassViews`（会话诊断名 `条余`）并按类名累计前 3 类写入全局 `余类[类×次数]`（200ms 节流更新）；用于确认原约 3 个/帧的漏网 QS 宿主是否归零，同时保留对媒体/通知/大胶囊行等有意放行宿主的可见性。
  4. 全局诊断 `条刷[...]` 在 `/放帧` 后追加 `/余N`，其后输出节流 `余类[...]`；`editPerfValues()` 新增 `"条余"`，因此 `进耗/独耗` 按会话基线输出 `条余N`（增量 >0 时）。
  5. 诊断仍沿用 `独编/独史/独耗/gfx` 的 dev-1385 冻结口径，不修改 `qsEditMode` 识别路径（本机该页面仍走 Flyme 独编）、不新增严格编辑白帧探针修正。
- 明确不做：不切换壁纸源/默认值、不关闭或暂停实时条带抓帧及转发、不改字色判定与根帧源、不修改 AGSL/Qyin 材质口径、滑块形态/蓝条、横屏 `x=1200`、竖屏 `y=1189` 裁切、胶囊盒、通知/媒体/详情玻璃逻辑；未 commit/tag/push、未删旧回溯点。
- 风险与回退：语义匹配可能把某些非编辑页 QS 磁贴/滑块/包裹层也纳入条带延迟失效，但只在编辑/收纳面板可见期生效，面板外与退出后自动恢复原广播；若出现静止/滚动时磁贴玻璃不刷新、停稳后折射冻结、旧帧残影、白块或 B 模糊不恢复，按 `回溯点 dev-1386/before-src` 回退到 dev-1385。
- 版本：`BuildTag.DIAG_BUILD=dev-1386`（1.06.18/vc618）。
- 复测：安装并重启 SystemUI/手机，关闭「折射桌面壁纸」并保持实时条带开启；进入独编编辑页连续快划 10 秒以上、停稳 2～3 秒后退出，收起通知/控制中心导出完整诊断；重点核对 `独耗[条收/条跳/条静/条放/条余/玻/B/光/前滚]`、全局 `条刷[.../余N]` 与 `余类[...]`、`独帧均/卡/峰/布`、`gfx`。预期 `条余` 不再约为 `条收×3`、`玻/B/光` 会话增量明显下降或接近壁纸开水平，且停稳后 AGSL/B/Qyin 正常恢复、无白卡或残影。

### §19.558 dev-1387（vc618）通知背景宿主纳入编辑面板条带延迟失效，退出补刷

- 背景：dev-1386 22:12 独编会话（26.04s）为 `独帧950/均14ms/卡80/峰64ms`、`gfx 总3471/卡1149(33.10%)`，`条收516/条静121/条放18/条跳51700/条余2575`，全局 `余类[NotificationBackgroundVi×2561]`。`条余2575/516≈4.99 个/帧`，说明仍被条带唤醒的已非 QS 磁贴，而是 `NotificationBackgroundView`；同会话 `玻1178/516≈2.28`、`B903/516≈1.75`、`光3240/516≈6.28` 与每帧约 5 个通知背景被 `invalidate()` 同步，且验证了 dev-1386 的 QS 语义扩展未覆盖通知宿主。通知卡在编辑/收纳面板可见期被遮挡或不可见，但其注册 View 仍 `isShown`，每帧条带都会使其失效重绘。
- 用户确认：按助手列出的 dev-1387 规格项实施；只把编辑面板期的通知背景宿主纳入延迟失效并补退出刷新，不改采样源/默认值/材质。
- 生效口径：
  1. 新增 `isStripNotificationHost(v)`：类名包含 `NotificationBackgroundView`、`ExpandableNotificationRow` 或 `NotificationCardView` 的已注册宿主识别为通知玻璃宿主。
  2. `isStripDeferredQsHost(v)` 在原有身份集合与 QS 语义集合之外纳入 `isStripNotificationHost(v)`；判定顺序为身份集合 → 通知宿主 → QS 类名/滑块/收纳容器 → `isQsTileNode`，避免通知宿主每帧走 `resName` 等高成本检查。
  3. 通知宿主只在 `isStoragePanelAgslPauseActive()` 为真且 `stripCoalesceMode()` 为 `1=滚动合并` 或 `4=静止合并` 时跳过实时条带 `invalidate()`；`2=真实运动放行 / 3=进出场或 settle 强制放行 / 面板外` 仍按原逻辑放行；通知内容变化由系统自身 `invalidate()` 触发的绘制不经过条带过滤器，仍立即刷新。
  4. 新增 `GlassSnapshot.invalidateRegisteredViews(selector)`（主线程安全，按选择器对已注册且 `isShown` 的 View 做一次 `invalidate()`，不经过条带过滤）。`onStoragePanelExitRefresh()` 在独编隐藏与严格编辑退出的分支中：清 `storagePanelOpenCacheAt=0`、`storagePanelOpenCache=false`，并仅对 `isStripNotificationHost` 注册宿主补一次失效，避免退出编辑后通知中心立即下拉读到旧条带玻璃。
  5. `条余/余类` 诊断保留；本版预期 `条余` 从约 5 个/帧降到约 0（若仍有非通知残留类会继续在 `余类` 显示）。不修改既有 `条静/条放/条补/独帧/gfx` 口径与 120/140/300/500ms 阈值。
- 明确不做：不改壁纸源开关/默认值、实时条带抓帧与转发、字色判定、玻/AGSL/Qyin 材质、滑块形态/蓝条、横屏 `x=1200`、竖屏 `y=1189` 裁切、媒体卡/大胶囊行/胶囊盒/游戏守护；未 commit/tag/push、未删旧回溯点。
- 风险与回退：若编辑面板可见期有通知卡实际露出而未刷新，可能出现短暂旧帧；由系统失效、`2/3` 放行窗口、面板退出补刷与下一帧条带兜底。若退出编辑后通知中心白卡、玻璃缺失、残影，或 `条余` 归零但 `独帧/gfx` 无改善，按 `回溯点 dev-1387/before-src` 回退到 dev-1386，再查条带纹理上传/RenderThread 层。
- 版本：`BuildTag.DIAG_BUILD=dev-1387`（1.06.18/vc618）。
- 复测：安装并重启 SystemUI/手机，关闭「折射桌面壁纸」并保持实时条带开启；进入独编编辑页连续快划 10 秒以上、停稳 2～3 秒后退出，立即下拉通知中心检查通知玻璃刷新，再收起通知/控制中心导出完整诊断。重点核对 `独耗[条收/条跳/条静/条放/条余/玻/B/光/前滚]`、全局 `条刷[.../余N]` 与 `余类[...]`、`独帧均/卡/峰/布`、`gfx`；预期 `条余≈0`、`余类` 不再出现大量 `NotificationBackgroundVi`，`玻/B/光` 会话增量明显下降，退出编辑后通知卡无旧帧、无白卡或残影。

### §19.559 dev-1388（vc618）残留 ImageView 入过滤 + 编辑面板期宿主侧条带发布挂起

- 背景：dev-1387 22:21 独编会话（21.92s）验证通知背景延迟生效：`余类[ImageView×507]`、`条余508/507≈1.00/帧`，`光` 由 6.28/帧降至 1.99/帧，`白帧1/隙白0`；但 `独帧1014/均14ms/卡105(10.4%)/峰56ms`、`gfx 总2847/卡978(34.35%)/p50=9/p95=32/p99=57`，流畅度未改善；同会话 `玻1356/507≈2.67`、`B801≈1.58`，主线程 `滚预均1769us`、`玻绘均176us`、`B糊均82us` 仍远小于 14ms 帧间隔。判断通知宿主重绘解决的是 Qyin/局部绘制量，剩余帧时间更可能来自实时条带 540x1200 位图每帧发布导致的 RenderThread 纹理上传/GPU 采样与抓帧管线负载；本轮先在宿主侧隔离“位图发布/纹理重上传”变量，不改 root 抓帧源。
- 用户确认：按助手列出的 dev-1388 规格项 1、2 实施；不改壁纸源/默认值、不改抓帧源与材质。
- 生效口径：
  1. `ShadeGlassSkin` 新增弱引用集合 `qsWrappedKnown`：`wrapQsTile()` 成功改底后登记宿主；`isStripDeferredQsHost()` 将 `qsWrappedKnown` 纳入延迟集合，覆盖已还原/脱管但仍在 `GlassSnapshot` 注册的旧 QS 宿主（本轮残留 `ImageView`）。诊断 `余链[类:资源 父=类/资源]` 仍按 200ms 节流记录残留宿主，`条余/余类` 保留。
  2. `GlassSnapshot` 新增 `stripPublishHold` 与 `setStripPublishHold()`：`adoptStrip()` 在挂起期仍读空管道、`stripRx++` 并累计 `stripHeldFrameCnt`，但**不写 `stripBytes` 到 Bitmap、不切换 `strip`、不更新 `stripScale/origin/stripAt/contentVersion`、不调用 `noteSceneMotion/publishHostBlur/notifyViews`**；`stripFresh()` 在挂起期保持当前静态帧可用，释放后 1.5s 内仍视为可用，等下一帧发布替换；`main` 线程仍可继续等待。
  3. `ShadeGlassSkin.updateStripPublishHold()` 依据 `isStoragePanelAgslPauseActive()` 与 `stripCoalesceMode()` 仅在 `1=滚动合并` 或 `4=静止合并` 时挂起；`2=真实运动放行 / 3=进出场或 settle 强制放行 / 面板外` 不挂起。`qsPreDraw` 每帧更新；`scheduleEditEnterKicks()` 设 500ms 强制窗口后调用更新并 560ms 复查；`addRollSettleRunnable` 设 300ms 强制窗口后释放挂起并 360ms 复查；`onStoragePanelExitRefresh()` 移除复查、强制释放挂起并清面板缓存。
  4. 诊断：`GlassSnapshot` 新增 `条持`（挂起丢弃帧数）、`条复`（释放次数）；`editPerfValues()` 追加 `条持/条复`（`进耗/独耗` 增量），全局 `条刷[...]` 在 `/余` 后追加 `/持N/复N`；`余类[...]` 后追加 `余链[...]`（如有残留）。
- 明确不做：不暂停 `WmFrameProbe`/system_server 抓帧与转发、不改 `stripBytes`/管道拷贝频率、不改壁纸源开关/默认值、不改字色判定、AGSL/Qyin 材质、滑块、边界裁切、通知/媒体/大胶囊行/胶囊盒逻辑；未 commit/tag/push、未删旧回溯点。
- 风险与回退：挂起期编辑面板内玻璃采样保持最后一帧，若背景在面板后变化可能出现短暂旧帧；由真实运动/强制窗口/停稳/退出释放与 `stripFresh` 释放宽限兜底。若出现停稳或退出后折射冻结、旧帧残影、白卡、通知不刷新，按 `回溯点 dev-1388/before-src` 回退到 dev-1387；若 `条持` 命中但 `独帧/gfx` 无改善，下一步再单独评估暂停抓帧 demand。
- 版本：`BuildTag.DIAG_BUILD=dev-1388`（1.06.18/vc618）。
- 复测：安装并重启 SystemUI/手机，关闭「折射桌面壁纸」并保持实时条带开启；进入独编编辑页连续快划 10 秒以上、停稳 2～3 秒后退出，收起通知/控制中心导出完整诊断。重点核对 `独耗[条收/条持/条复/条余/玻/B/光/前滚]`、全局 `条刷[.../余/持/复/补]` 与 `余链[...]`、`独帧均/卡/峰/布`、`gfx`；预期 `条余≈0`、`条持` 大量命中、`条复` 随 settle 增加，观察 `独帧/gfx` 是否较 dev-1387 的 `14ms/34.35%` 下降，并确认停稳/退出后无折射冻结、残影或白卡。

### §19.560 dev-1389（vc618）编辑面板期暂停 system_server 条带抓帧 demand（实验项 3）

- 背景：dev-1388 22:33 独编会话（29.747s）验证宿主侧条带发布挂起实现并生效：`条收778/条持755/条余0`（97% 帧丢弃，仅约 23 帧发布）、`余类/余链` 无残留、`条跳53514→386`；`玻1356→1331`（每帧1.34→0.97）、`B801→996`（0.79→0.72）、`光1009→843`（1.00→0.61）；`gfx` 卡顿率 `34.35%→23.71%`（p95 32→26/p99 57→48）、`滚帧` `21ms/卡481/峰472→14ms/卡170/峰153`、会话 `独帧均14→12ms、卡105(10.4%)→97(7.0%)`；但对照 dev-1383 壁纸源/无实时条带（独帧均9ms/卡21/峰45）仍有差距。因宿主几乎不再换图，剩余卡顿主嫌疑是仍在运行的 `WmFrameProbe` root 抓帧 + `glass_strip` 管道读取/转发（540×1200×4≈2.59MB/帧、30ms 间隔，约 85MB/s 多跳拷贝）；本轮只停抓帧源验证因果，不改材质/字色/裁切。
- 另注意：dev-1388 诊断显示 `系统框架窗探针：v=dev-1379`，说明 system_server 的 `WmFrameProbe` 仍是旧代码；本版改到 `WmFrameProbe` 后**必须重启手机（重启 system_server/Zygote）**才能加载新探针，仅重启 SystemUI 不够。
- 生效口径：
  1. `ShadeGlassSkin.updateStripPublishHold()`：编辑/独编面板活跃（`isStoragePanelAgslPauseActive()`）时不再按 mode 细分，整段设置 `GlassSnapshot.stripPublishHold=true`（抓帧停后无新帧，防 `stripFresh` 过期）；面板外/退出为 false。`qsPreDraw`、`scheduleEditEnterKicks`、`addRollSettleRunnable` 仍调用更新；`onStoragePanelExitRefresh()` 显式释放 hold 并推送恢复。
  2. SystemUI → App：`ShadeGlassSkin.syncStripCapturePause(active)` 在面板活跃变化时调用 `CapsuleClockProvider.probe_state` 新角色 `strip_panel`（Bundle `active`），写 App 进程 `GlassSnapshot.editPanelCapturePause`；失败 500ms 重试。`glass_query` 新增返回 `strip_capture_pause`。诊断会话/全局 `条刷` 增加 `/停推N/停败M`（`停推`=成功推送次数，`停败`=失败次数）。
  3. App → system_server：`WmFrameProbe.queryGlassConfig()` 读取 `strip_capture_pause`；缓存 TTL 在 `shadePanelVisible() || stripCapturePause` 时缩短为 200ms，其余仍 1000ms；`captureDemand()` 在算完 `has/shadeGlass` 后若 `stripCapturePause` 直接 `stripState=编辑停抓`、`stripPauseSkipCnt++` 并返回 false（不再选窗/抓 Surface/写管道）；状态由 paused→false 时 `stripResumeCnt++`。诊断 `抓窗=` 追加 `停抓=N 复抓=M`。
  4. 退出顺序：停止 hold 并推 `active=false`；within ~200ms `glass_query` 刷到 false，抓帧恢复（空闲轮询 120ms + 抓帧 ~30ms，总约 0.3s，`stripHoldReleaseAt` 留 1.5s 宽限）；下一帧发布时面板已非活跃，`notifyViews` 正常补一次 QS/通知失效并刷新玻璃。
- 明确不做：不改面板外抓帧间隔/内容/缩放、不关闭实时条带默认值、不改壁纸源默认值、不改字色/AGSL/Qyin/滑块/裁切、不改 `WmFrameProbe` 抓窗/合成算法；未 commit/tag/push、未删旧回溯点。
- 风险与回退：面板活跃期抓帧停 + 宿主发布冻结，编辑页内玻璃采样保持最后一帧（可能旧帧 ~1 秒级），退出后约 0.3s 内刷新；若停抓后出现编辑页白卡/透明度异常/退出后长期不刷新/停抓不复抓，按 `回溯点 dev-1389/before-src` 回退 dev-1388。若宿主侧 `停推` 不增长或 `停败` 增长，先查 `lastUiCtx/Hooks.currentApplication()` 与 provider 调用权限。
- 版本：`BuildTag.DIAG_BUILD=dev-1389`（1.06.18/vc618）。
- 复测：安装 APK 后**重启手机**；确认诊断 `系统框架窗探针：v=dev-1389` 且 `抓窗=` 带 `停抓/复抓`；关闭「折射桌面壁纸」保持实时条带开启；进入独编编辑页连续快划 10 秒以上、停稳 2～3 秒后退出，收起通知/控制中心导出完整诊断。预期：会话期 `条收` 不再增长（仅停抓前/退出后极少数帧）、`系统框架窗探针` 出现 `抓窗=编辑停抓 停抓>0 复抓>=1`、`成` 在编辑期不增长；观察 `独帧/gfx/滚帧` 是否接近 dev-1383 的 `9ms/卡21`，并确认编辑页与退出后玻璃/通知刷新正常。

### §19.561 dev-1390（vc618）编辑页材质统一实验：所有 QS 磁贴+滑块改「系统 B 模糊中心 + 无折射 AGSL 边缘 + Qyin」

- 背景：图一编辑页上半区已添加磁贴/滑块是完整系统模糊 + AGSL 边缘折射 + Qyin（背景文字弯折明显），下半区候选磁贴因 dev-1371/1372 降载口径是「模块 solidTint 纯色圆角底 + Qyin」平涂，用户反馈上下割裂。用户确认：测试编辑页所有 QS 磁贴（含滑块）统一为「中间系统模糊 + 四周停用折射的 AGSL 玻璃材质」，看是否会卡顿；只改编辑页内部材质，页外主 QS/通知/胶囊/媒体卡/大胶囊保持原折射，不统一。
- 生效口径（实验开关 `ShadeGlassSkin.EDIT_PAGE_UNIFIED_MAT_TEST=true`）：
  1. 范围 `isEditPageMaterialHost(host)`：严格编辑 `qsEditMode=true` 下编辑目标（`addPanelSaved`/`addPanelTiles`/`qsTileTargets`/`qsSliderTargets`/`isSliderBarView`/`isAddPanelFlatHost`）；独编 `standaloneWasShown=true` 且面板可见期间（`tile_edit_scroll_view` 后代与 `qsTileTargets`/`qsSliderTargets`/`addPanelTiles`/滑块）；不含页外通知、宿主大胶囊、媒体卡、详情等。
  2. 编辑页 AGSL 停折射但保留玻璃边缘：`draw()` 对 `isEditPageMaterialHost(view)` 传 `ior=1.001f`（`kRaw≈0`，无边缘位移弯折）与 `disp=0f`（无色散），仍保留 `edgeOnly=true` 边缘带、tint、菲涅尔/高光与 Qyin 光感；不改全局折射率/厚度/带宽/清透度滑杆，不改 `GlassGpu` 公式与页外调用。
  3. 候选磁贴统一为 B 模糊 + 无折射 AGSL 边缘：`drawMediaInner` 的 `isAddPanelFlatHost` 纯色分支在实验期跳过，候选走 `frostedB`（`targetB` 对添平面板候选也为 true）→ `drawBNativeBlurCenter`（系统模糊中心，保留 `tile_edit_scroll_view` 视口裁剪与 `parkStorageOverflowBBlur`）+ `draw(host, edgeOnly=true)`（无折射）+ `drawQyinCoat`；严格编辑 `EditAgslOverBlurDrawable` 同样 `addPanelFlat=false`，画原生模糊后走 `drawEditFrostedRim`（无折射）。
  4. 滚动/fling 不切换材质：实验期 `isStorageAgslRollPauseActive()` 恒 false（不暂停 AGSL/Qyin）、`storageRollNativeFastReject()` 恒 false（不做原始底直通）、`isAddPanelScrolling()` 恒 false（不滚直）；候选/上部磁贴/滑块滚动与停稳均同一材质。保留 `isStorageRollRecent()` 对扫描/条带失效合并与离屏 `storageEarlyOutsideReject/storageQuietFastReject` 的既有降载。
  5. 保留 dev-1389：编辑/独编会话期条带发布挂起与 system_server `WmFrameProbe` 停抓/退出复抓不变；滑块 `drawSliderBefore`（B 模糊中心）/`drawSliderAfter`（`drawSliderGlass` 无折射边带）统一为同材质。
  6. 诊断：新增 `编材测[无折N/磁N/滑N/候N/候糊M/败R]` 与 `测末[无折边/整 类名 WxH 磁/滑/候]`；`无折`=编辑页无折射 AGSL 成功绘制次数（按磁贴/滑块/候选分计），`候糊`=候选 B 模糊中心成功次数，`败`=编辑页材质 B/AGSL 失败次数；`editPerfValues()` 追加 `无折/候糊/材败` 进入 `进耗/独耗` 会话增量。原有 `添平/停折/前滚/滚直` 在实验期应≈0。
- 明确不做：不改页外主 QS/通知/媒体卡/详情/宿主大胶囊/胶囊盒的 AGSL 折射与系统模糊；不改 `GlassGpu` 公式、材质档开关默认值、壁纸源/实时条带默认值、字色、滑块原生轨道/蓝条、横屏 `x=1200`、竖屏 `y=1189` 裁切；不改 root/Shizuku 抓帧；未 commit/tag/push、未删旧回溯点。
- 风险与回退：候选磁贴从平涂改为逐块系统 B 模糊 + AGSL 边缘，系统模糊区域数量与 GPU 绘制负载明显上升，可能卡顿、模糊创建失败/回退白底；若出现候选区白块、模糊空洞、滚动明显卡顿或停稳不恢复，按 `回溯点 dev-1390/before-src` 回退 dev-1389。
- 版本：`BuildTag.DIAG_BUILD=dev-1390`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1390.apk`。
- 复测：安装并重启 SystemUI/手机（本版未改 `WmFrameProbe`，但保留 dev-1389 停抓）；关闭「折射桌面壁纸」保持实时条带开；进入独编编辑页先静止 2～3 秒观察顶部已添加磁贴、滑块与底部候选磁贴是否统一为同一紫色玻璃观感（无背景明显弯折），再连续快划 10 秒以上、停稳 2～3 秒、退出；收起通知/控制中心导出完整诊断，回传 `编材测[...]`、`测末[...]`、`进耗/独耗[无折/候糊/材败]`、`独帧/帧布/gfx/滚帧`、`B分/B拒因/添平/停折`，并说明是否卡顿、候选区是否白块/空洞。

### §19.562 dev-1391（vc618）编辑页全量平涂统一：宿主 alpha × solidTint alpha + Qyin 合一次绘制

- 背景：dev-1390 的“系统 B 模糊中心 + 无折射 AGSL 边缘”实验方向被用户改为更彻底统一：编辑页上下都用 dev-1371 的「模块纯色圆角底 + Qyin 光感」材质；用户指出「宿主 alpha × solidTint alpha 上面只叠了一层 Qyin 斜向柔光/高光，滚动时也一样」，要求把底色和 Qyin 做在一起、只替换/绘制一次。
- 生效口径（`ShadeGlassSkin.EDIT_PAGE_FLAT_UNIFIED=true`，`EDIT_PAGE_UNIFIED_MAT_TEST=false` 关闭 dev-1390 无折射实验）：
  1. **范围 `isEditPageFlatHost(host)`**：严格编辑 `qsEditMode=true` 或独编 `standaloneWasShown=true` 期间，命中 `tile_edit_scroll_view` 后代（`isAddPanelFlatHost`）、`addPanelSaved/addPanelTiles`、上部 `qsTileTargets/qsSliderTargets`、滑块 `isSliderBarView` 以及编辑页内 `mediaWraps` 媒体卡；排除宿主大胶囊行、详情玻璃、过渡玻璃与页外主 QS/通知/胶囊。
  2. **统一材质**：编辑页磁贴与滑块不再画系统 B 模糊、不再画 AGSL 边缘/整面折射；统一为 `GlassStyle.solidTint` 底色（alpha = 宿主 alpha × solidTint alpha）+ Qyin 主光（左上→右下斜向白/冷光带）+ Qyin 背光冷光（右下窄冷光）；Qyin 强度 `clarity/100 × 0.6 × 有效底色 alpha`，与旧 `drawAddPanelCoat` 一致。
  3. **单次合成绘制**：新增 `EditFlatQyinGpu`（AGSL RuntimeShader），把 solidTint 底色、主光渐变（8 停靠点）、背光渐变（4 停靠点）按 SRC_OVER 合成，一次 `canvas.drawRoundRect(..., radius, radius, paint)` 输出；`drawAddPanelFlatAuto` 先走单次合成，AGSL 不可用/编译失败/软件 Canvas 时回退旧 `drawAddPanelFlatFill + drawAddPanelCoat` 两段绘制。
  4. **只替换一次、逐帧不改底**：编辑页磁贴沿用既有的一次性背景包装（独编 `MediaGlassDrawable` / 严格编辑 `EditAgslOverBlurDrawable`），进入编辑页时替换一次后每帧只调用统一材质绘制，不再每帧换 Drawable/切背景；`EditAgslOverBlurDrawable` 对编辑页全部命中 `isEditPageFlatHost` 走纯色+Qyin 路径并 park 原生模糊。
  5. **滚动/fling 一致**：`isStorageAgslRollPauseActive()` / `storageRollNativeFastReject()` / `isAddPanelScrolling()` 在平涂统一期均返回 false；编辑页不切系统原底直通、不暂停 Qyin、不切 AGSL，从头到尾同一材质。保留离屏 `storageEarlyOutsideReject/storageQuietFastReject`、扫描/条带降载与 dev-1389 停抓。
  6. **滑块**：`sliderDrawBefore` 在系统蓝条/轨道 onDraw 之前，用同一次合成绘制画纯色圆角底 + Qyin；`sliderDrawAfter` 检测编辑页平涂后直接返回，不再叠 AGSL 边缘/Qyin 二次绘制；蓝条、白轨、滑块原生形态与边界不变。
  7. **诊断**：新增 `编平[合N/回M/磁N/滑N/候N/败N]` 与 `平末[合一/回退+光/无色 类型 类名 WxH]`；`合`=单次 AGSL 合成成功绘制次数（磁/滑/候分计），`回`=AGSL 不可用回退两段次数，`败`=回退后 Qyin 也未画次数；`editPerfValues()` 追加 `平合/平回/平磁/平滑/平候/平败` 进会话 `进耗/独耗`。原 `添平` 同步增长，`编材测/停折/前滚` 在平涂期应≈0。
- 明确不做：不改页外主 QS/通知/媒体卡/详情/宿主大胶囊/胶囊盒的 AGSL 折射与系统模糊；不改 `GlassStyle.solidTint/qyinOn/qyinClarity`、Qyin 渐变颜色/停靠点/角度、圆角、字色；不改滑块蓝条/原生轨道与横屏 `x=1200`、竖屏 `y=1189` 边界；不改 root/Shizuku 抓帧与 dev-1389 停抓；未 commit/tag/push、未删旧回溯点。
- 风险与回退：新 AGSL 若在真机编译失败，`EditFlatQyinGpu` 会标记 failed 并自动回退旧两段绘制（诊断 `回` 增长、`合=0`），外观不变；若编辑页出现纯色块过高/无色、滑块蓝条被盖、候选区白块或滚动卡顿，按 `回溯点 dev-1391/before-src` 回退 dev-1390（并移除新增 `EditFlatQyinGpu.kt`）。
- 版本：`BuildTag.DIAG_BUILD=dev-1391`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1391.apk`。
- 复测：安装并重启 SystemUI/手机（未改 `WmFrameProbe`）；关闭「折射桌面壁纸」保持实时条带开；进入独编编辑页静止观察顶部已添加磁贴、音乐卡、亮度/音量滑块与底部候选磁贴是否统一为同一紫色纯色+斜向光感（无背景弯折、无系统模糊），再连续快划 10 秒以上观察滚动期是否保持同一材质不闪回原白；退出编辑确认页外主 QS/通知玻璃仍为原 AGSL 折射。收起通知/控制中心导出完整诊断，回传 `编平[合/回/磁/滑/候/败]`、`平末`、`进耗/独耗[平合/平回/平磁/平滑/平候/平败]`、`独帧/帧布/gfx/滚帧`、`添平/停折/前滚/编材测`，并说明滚动是否流畅、有无白块/无色或滑块异常。

### §19.563 dev-1392（vc618）收纳滚动期也统一平涂：编辑期放行收纳离屏短路 + 离屏候选预包裹

- 背景：dev-1391 08:48:14 独编诊断显示 `编平[合3708/回0/磁1556/滑182/候1970/败0]`、会话 `平合842/平候481`，但滚动期 `添平[滚扫跳4652/滚紧跳4652/滚补扫22]`、`滚链[park跳5492]`、`收滚/静跳` 仍大量命中；用户截图显示滚动中收纳列表部分候选磁贴仍为系统浅白原底，停稳后才恢复紫色平涂。原因是编辑页平涂虽在 `drawMediaInner` 命中，但滚动前/滚动中仍有两道旧降载把候选磁贴交回系统原底：① `applyQsTrans` 对 `visibleFraction<0.02` 的离屏候选直接跳过包裹，ScrollView 滚动复放其离屏 RenderNode 时仍是系统原底；② `storageEarlyOutsideReject/storageQuietFastReject` 对离屏绘制的收纳后代直接短路交原底，候选在离屏录制 RenderNode 时录下系统原底，滚动进入视口时不会自动重录。用户明确要求「收纳列表滚动时也要统一、不退回」。
- 生效口径（仅 `EDIT_PAGE_FLAT_UNIFIED=true` 且 `qsEditMode || standaloneWasShown` 的编辑/独编面板活跃期，页外不变）：
  1. `storageEarlyOutsideReject(host)`：在 `attachStorageScrollClipListener(sv)` 后，编辑平涂活跃期直接清 `storageOutsideQuietGen[host]` 并返回 false，不判离屏、不 park、不计 `收空`，让离屏收纳后代也走 `drawMediaImpl → drawMediaInner` 平涂分支；`editFlatRollBypassCnt++`。
  2. `storageQuietFastReject(host)`：若该 host 已被标记离屏且编辑平涂活跃，清标记并返回 false，避免滚动中重新绘制被旧代次标记短路回原底；`editFlatRollBypassCnt++`。非编辑/独编期仍按原滚动代次短路。
  3. `applyQsTrans()`：低可见门槛 `visibleFraction(v)<0.02` 处，若编辑平涂活跃且 `isAddPanelFlatHost(v)`（`tile_edit_scroll_view` 后代），不跳过，直接 `wrapQsTile(v, cur)` 预包裹；成功计 `editFlatFarWrapCnt++`、`changed=true`，失败照旧 `noteQsApplyRej`。主 QS 页外低可见目标仍按原规则跳过。这样进入编辑页首次扫描即把收纳列表全部候选（含屏外）包成 `MediaGlassDrawable` 并 `invalidate()`，滚动前/滚动中的 RenderNode 都录制平涂。
  4. 保留 `EDIT_PAGE_FLAT_UNIFIED` 既有材质口径：`宿主 alpha × solidTint alpha + Qyin 主光/背光一次合成`、滑块原生蓝条/轨道、`isAddPanelScrolling/isStorageAgslRollPauseActive/storageRollNativeFastReject` 平涂期恒 false；不恢复系统 B 模糊/AGSL 折射。`sweepEditVisibleTiles` 滚动降载、条带挂起、dev-1389 停抓仍保留，仅靠预包裹 + 放行离屏短路保证滚动不露原底。
  5. 诊断：`编平[...]` 末尾追加 `/滚放${editFlatRollBypassCnt}/远包${editFlatFarWrapCnt}`；`editPerfValues()` 追加 `平滚/平远` 进入会话 `进耗/独耗`。`滚放`=编辑平涂期离屏短路放行次数（含静跳清除），`远包`=离屏候选预包裹成功次数。
- 明确不做：不改页外主 QS/通知/媒体卡/详情/大胶囊/胶囊盒与滑块蓝条/原生轨道/裁切边界；不改 `GlassStyle.solidTint/qyinOn/qyinClarity`、Qyin 渐变、圆角、字色；不改壁纸源/实时条带/`WmFrameProbe` 停抓逻辑；`applyQsTrans` 不在 `qsEditMode=true` 严格编辑分支（入口已有 `if (qsEditMode) continue`）改为全扫，本机独编由本项覆盖；未 commit/tag/push、未删旧回溯点。
- 风险与回退：编辑平涂期离屏候选也执行 `wrapQsTile` 与平涂 `drawMedia`，首帧包裹 30+ 候选可能增加一次性 ~几毫秒开销；之后仅 invalidate/首次录制走平涂，不增加常驻全树扫描。若出现编辑页进入首帧卡顿明显、滚动白块/错位、离屏候选包裹后透明空洞或退出后页外主 QS 残留平涂，按 `回溯点 dev-1392/before-src` 回退 dev-1391（本版未新增文件）。
- 版本：`BuildTag.DIAG_BUILD=dev-1392`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1392.apk`，SHA256 `c56ba949d61e45aeb30efe4e0cae974a43ad83d776bd0aa7f42f44305a4c0919`，大小 1,998,044 字节。
- 复测：安装并重启 SystemUI/手机（未改 `WmFrameProbe`）；关闭「折射桌面壁纸」保持实时条带开；进入独编编辑页先停 2～3 秒确认上下磁贴/滑块均为紫色平涂，再连续上下快划 10 秒以上，确认滚动过程中候选磁贴始终紫色平涂、不再闪回系统浅白，停稳后不突变；退出编辑确认页外主 QS/通知仍为原 AGSL 折射。收起通知/控制中心导出完整诊断，回传 `编平[.../滚放/远包]`、`平末`、`进耗/独耗[平合/平候/平滚/平远]`、`独帧/帧布/gfx/滚帧`、`收滚/添平` 与滚动录屏或抽帧。

### §19.564 dev-1393（vc618）胶囊盒亮灭屏即时响应：亮屏立即归位，息屏进入防烧屏轮换

- 背景：dev-1303 只在 60 秒 `tick` 轮询里发现亮屏并 `resetPoint()`，且 `IslandOverlayService` 仅听亮屏自愈、未监听 `ACTION_SCREEN_OFF`；用户明确要求「息屏时胶囊盒防烧屏，亮屏时胶囊盒归位」，亮屏归位不能延迟到下一拍。
- 生效口径：
  1. `FlowerBurnIn` 在首个花窗目标 `register()` 时用目标 `applicationContext` 动态注册 `ACTION_SCREEN_ON / ACTION_SCREEN_OFF` 广播（API≥33 用 `RECEIVER_NOT_EXPORTED`，旧版兼容注册），在 App 与宿主/SystemUI 进程均生效；最后一个目标 `unregister()` 时注销广播，避免常驻泄漏。
  2. 亮屏（`ACTION_SCREEN_ON` 或首次注册时 `PowerManager.isInteractive==true`）：立即取消位移动画、`point=0`、`curDx=curDy=0`、`resetPoint()` 通知所有已注册花窗回基准位，`pausedReason="亮屏"`、`screenPaused=true`；不再等 60 秒 tick。仍保留 60 秒兜底 tick（只归位/暂停，不移动）。
  3. 息屏（`ACTION_SCREEN_OFF`）：立即清 `screenPaused` 与暂停原因，重置计时并按 60 秒节拍进入既有 8 格点轮换（横 ±8dp、纵 ±2dp、700ms 缓动）；位移幅度、格点顺序、动画时长不变。
  4. 保留：锁屏/夜间（00:00–07:00）花内容层 alpha×0.9、触摸/播放/新通知 3 秒恢复、胶囊盒不透明度 50%–100% 滑杆、位置调整/触摸/面板展开/实况让位/转屏重建暂停与结束约 3 秒恢复；不改玻璃/AGSL/模糊/圆角/窗口位置基线。
  5. 诊断：`FlowerBurnIn.diagText` 在 `实α=.. [降亮=锁/夜]` 后追加 `换屏[亮N/灭M]`（亮/灭屏状态切换计数）；亮屏时 `暂停=亮屏`、`dx=0.0 dy=0.0` 应即时出现。
- 明确不做：不改防烧屏默认开关、幅度、节拍、alpha 规则；不改其它窗口/胶囊/通知/QS；不改 `IslandOverlayService` 亮屏自愈；未 commit/tag/push、未删旧回溯点。
- 风险与回退：动态广播可能收到重复亮灭屏事件，已用 `lastInteractive` 去重；宿主进程若注册失败则仍由 60 秒 tick 兜底（归位最迟 60 秒）。若出现亮屏后花窗仍偏移、息屏后不轮换、重复注册泄漏或异常耗电，按 `回溯点 dev-1393/before-src` 回退 dev-1392。
- 版本：`BuildTag.DIAG_BUILD=dev-1393`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1393.apk`，SHA256 `e5db42eeef089583acdd7e8bb08ac9a2748daea23976db1d65f0b76a7932262f`，大小 2,002,140 字节。
- 复测：安装并重启 SystemUI/手机；亮屏状态看诊断 `防烧屏:` 应为 `暂停=亮屏 dx=0.0 dy=0.0`；息屏等待 ≥60 秒再亮屏，亮屏瞬间应看到胶囊盒立即回到基准位、诊断 `换屏[亮N/灭M]` 切换计数增长且 `dx=0.0 dy=0.0`；再息屏 2～3 分钟确认花窗按 60 秒节拍在 8 格点间移动，锁屏/夜间 alpha 仍生效；同时检查触摸/位置调整暂停与恢复不变。

### §19.565 dev-1394（vc618）取消 Aicy 建议的 LSPosed 推荐应用作用域

- 背景：用户确认最低运行只保留系统界面 + 系统框架（`android`，界面显示 Flyme 系统服务），Aicy 建议仅作可选实况卡探针，要求把 Aicy 建议的「推荐应用」取消。
- 生效口径：
  1. `app/src/main/resources/META-INF/xposed/scope.list` 移除 `com.meizu.suggestion`，只保留 `com.android.systemui` 与 `android`；LSPosed 不再把「Aicy 建议」标为本模块推荐应用。
  2. 保留代码内 `DynamicIslandHook` 的 `com.meizu.suggestion` 只读 `LiveCardProbe/SurfaceLayerProbe` 分支与 App 内可选「Aicy 建议（实况卡本体）」作用域开关：用户手动勾选/开关仍可启用实况卡探针，不删除功能。
  3. 已勾选 Aicy 的旧安装不会因升级自动取消勾选，需用户在 LSPosed 手动取消或在模块页关闭该开关；本次仅取消推荐标记，不改核心作用域、`xposed_scope.xml`、`ScopeBridge.FRAMEWORK=android`。
- 明确不做：不改 Aicy 探针代码、不改实况卡让位逻辑、不改核心系统界面/系统框架作用域；未 commit/tag/push、未删旧回溯点。
- 风险与回退：LSPosed 可能缓存 APK 作用域列表，更新 APK 后需在 LSPosed 重新打开模块页/刷新作用域；若新装后核心作用域消失或 LSPosed 报模块作用域异常，按 `回溯点 dev-1394/before-src/scope.list` 恢复 dev-1393。
- 版本：`BuildTag.DIAG_BUILD=dev-1394`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1394.apk`，SHA256 `105fde31f8b6682664f95b9165b2ad001b56a9dfa81c6b5549df0bff11098ac8`，大小 2,002,140 字节。
- 复测：覆盖安装后到 LSPosed 模块作用域页确认「Aicy 建议」不再带推荐应用标记（已勾选状态需手动取消）；确认系统界面、Flyme 系统服务（android）仍在作用域内，胶囊/通知/防烧屏与系统框架窗探针正常。

### §19.566 dev-1395（vc618）修正系统框架作用域：恢复 `system` 推荐，修正 `ScopeBridge.FRAMEWORK=system`

- 背景：dev-1394 09:49 诊断显示 LSPosed 作用域只有 `android`、`com.android.systemui` 两项时，`系统框架窗探针：没装载`、`条带=无(rx=0)`、`帧源=无`、`底图=无`，AGSL 边缘全部 `缘失/无帧`（`缘退3121`、`色补3689`），只剩系统 B 模糊与紫色 tint，通知中心呈无折射平涂。根因是 LSPosed 3.x 中 `system_server` 的 `onSystemServerStarting` 由 `system`（系统框架）作用域触发，`android`（界面显示 Flyme 系统服务）不触发；dev-1394 将 `android` 留作核心作用域并移除 Aicy 时未保留 `system`，且 `ScopeBridge.FRAMEWORK` 仍写 `"android"`，导致模块诊断与「请求框架作用域」也误认。
- 生效口径：
  1. `app/src/main/resources/META-INF/xposed/scope.list` 改为 `com.android.systemui`、`system` 两项（取消 Aicy 不变，移除误留的 `android` 推荐）；`xposed_scope.xml` 同步为 `com.android.systemui`、`system`。
  2. `ScopeBridge.FRAMEWORK` 由 `"android"` 改为 `"system"`：App 内框架作用域勾选判断/请求入口指向 LSPosed 的「系统框架」。
  3. 不改 `DynamicIslandHook` 的 `onPackageLoaded("android")` 分支，既有手动勾选 `android` 的安装仍可用；不需主动取消用户已勾的 `android`，但必须勾 `system` 才能装载窗探针/实时条带。
- 明确不做：不改 B 模糊/AGSL 绘制逻辑、玻璃材质、通知/QS 布局、防烧屏、Aicy 只读探针代码；未 commit/tag/push、未删旧回溯点。
- 风险与回退：更新 APK 后需在 LSPosed 重新勾选「系统框架（system）」并重启手机/SystemUI 使 `system_server` 重新加载模块；若作用域页不显示系统框架，先刷新 LSPosed 模块页缓存。回退按 `回溯点 dev-1395/before-src` 恢复 dev-1394。
- 版本：`BuildTag.DIAG_BUILD=dev-1395`（1.06.18/vc618）；APK `气泡胶囊 1.06.18 dev-1395.apk`。
- 复测：LSPosed 作用域勾选「系统界面 + 系统框架(system)」并重启手机；展开通知中心后诊断应显示 `系统框架窗探针：... hooks=...`、`条带=有(rx>0)`、`帧源=有`，AGSL `缘失` 不再持续增长；截图应恢复背景折射纹理与系统模糊，不再只呈紫色平涂。若背景本身为均匀浅灰，系统 B 模糊观感仍弱，但折射边缘应可见拉伸纹理。

## §19.567（2027-01-02）正式版 1.06.20（vc620）· dev-1395 基线

- 用户确认 dev-1395 无遗留问题，要求制作发布版，版本号 `1.06.20`。
- 版本：`versionName=1.06.20`、`versionCode=620`；`META-INF/xposed/module.prop` 同步 `version=1.06.20`、`versionCode=620`；`BuildTag.DIAG_BUILD="1.06.20"`。
- 发布说明：`docs/release-notes-1.06.20.md`，汇总 dev-1326～dev-1395：QS 编辑页统一平涂+Qyin、收纳滚动回退修复、编辑期降载、胶囊盒亮灭屏即时响应、未读图标环、横屏圆角与宿主模糊重贴、守护态轻拉 rootPeek、作用域修正为系统界面+系统框架(system)并取消 Aicy 推荐。
- 产物：`气泡胶囊 1.06.20 正式版.apk`，2,002,140 字节，SHA256 `531cee1a55edb7433989efb0365f0301e1249b1099397bb905dab92221ef2a08`；zipalign 4B、apksigner v2/v3 正式证书签名，证书 CN=DynamicIsland / SHA-256 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`；APK 内 versionName=1.06.20 / versionCode=620 且 module.prop 同步；改前备份 `回溯点 1.06.20/`。
- 明确不做：未 commit/tag/push；未生成源码包（用户未下源码包指令）；未清理旧 dev APK/回溯点（用户未下清理指令）。
- 验收：安装后 LSPosed 勾选「系统界面 + 系统框架(system)」并重启手机；诊断应显示 App/宿主构建均为 `1.06.20`，系统框架窗探针正常装载、条带 rx>0、帧源有；通知中心折射、系统 B 模糊、胶囊盒防烧屏与 QS 编辑页统一材质正常。

### 发布回执（2027-01-02）

- release commit：`d03929d`（`release: 1.06.20 (vc620) 正式版（dev-1395 基线）`），已推送 `origin/main`。
- 标签：`v1.06.20-d1395`（annotated），已推送。
- GitHub Release：<https://github.com/wangyuan15/BubbleCapsule-Flyme/releases/tag/v1.06.20-d1395>，标题 `1.06.20 正式版（dev-1395）`，非草稿/非预发布，资产 `1.06.20.apk`（2,002,140 字节，SHA256 `531cee1a55edb7433989efb0365f0301e1249b1099397bb905dab92221ef2a08`）。
- LSPosed / Xposed Modules Repository Release：<https://github.com/Xposed-Modules-Repo/io.github.wangyuan15.bubblecapsule/releases/tag/620-1.06.20>，tag `620-1.06.20`，标题 `1.06.20`，资产 `1.06.20.apk`（同 SHA256）。
- 两个远端资产已下载复核，SHA256 与本地正式 APK 完全一致；未生成源码包、未清理旧 dev 测试产物。
- 发布说明更新：`docs/release-notes-1.06.20.md` 重写为面向用户的功能说明（玻璃材质、编辑页统一、胶囊盒防烧屏/未读图标环、横屏宿主模糊、守护 rootPeek、作用域修正、性能与安装验证），并同步更新 GitHub Release 与 LSPosed 仓库 Release 正文。

### §19.568 dev-1396（1.06.20/vc620）桌面关闭壁纸源时误抓残留应用窗：按前台焦点选窗 + 桌面优先 + 壁纸帧门控

- 背景：用户反馈「折射桌面壁纸」关闭后在桌面折射出其他画面。10:46:35 诊断显示 `壁纸源=false 实时条带=true`、`帧源=条带`、`条带=540x1200(6541ms前 rx=3240)`，但 `目标=takeoutnew`、`目标史=10:46:28:takeoutnew@1080x2400 叠窗0`、`候选窗=launcher:L0...;takeoutnew:L0...`。即关闭壁纸源后系统框架条带抓到残留外卖应用窗 `takeoutnew`，不是桌面；`pickAppWindow()` 只按尺寸/visible/mLayer 选窗并跳过 launcher，且 `pickDesktop()` 只在无应用窗时才走，导致桌面场景被后台残留窗劫持。另 `bitmapUsable()` 对 `wallpaperFrame` 无条件放行、壁纸异步加载完成时未再次校验源开关，存在切源竞态残留。
- 生效口径：
  1. `WmFrameProbe.resolveFocus()` 从 WMS/DisplayContent 读取（RootWindowContainer 顶层 DisplayContent 方法/字段/`mChildren` 扫描三层兜底） `mCurrentFocus`/`mFocusedApp`（含 `mFocusedWindow`、RootWindowContainer 顶层 DisplayContent 兜底），识别当前焦点应用/桌面；通知栏或状态栏获焦时沿用最近一次真实应用/桌面焦点。焦点未知时不猜残留应用窗。
  2. `pickAppWindow()` 仅允许抓当前焦点 Activity/包名对应的应用窗（优先 `mActivityRecord` 身份匹配，再包名匹配，当前焦点窗本身为应用时直接采用），排除非主显示、退出中/销毁中、不可见与不匹配焦点的残留窗；当前台为 launcher/home 时直接返回空，统一走 `pickDesktop()` 壁纸层+启动器层合成；桌面层取不到时不发布旧应用条带。launcher 包名识别兼容 `*launcher*`、`com.android.home`、`*.home`。
  3. 壁纸源关闭后只允许实时条带：`GlassPillDrawable`、`ShadeGlassSkin.buildPlan()` 的位图 fallback 仅在 `wallpaperSourceEnabled=true` 时参与；`GlassSnapshot.finish()` 在处理开始与发布前再次校验 `desktopFrame && !wallpaperSourceEnabled`，防止在途壁纸加载/模糊完成后覆盖切源结果；`bitmapUsable()` 对 `wallpaperFrame` 增加当前源开关校验；`ShadeGlassSkin` 的 hostBlur 失败兜底位图同样受壁纸源门控。
  4. 诊断：`系统框架窗探针` 追加 `焦=<当前焦点>/<app焦点>`、`退桌=N`（走桌面合成次数）、`跳残留=N`（因焦点不匹配/非主显示/退出中跳过候选数）、`缺焦=N`（焦点未知保守不抓次数）；保留 `目标/目标史/候选窗`。
- 明确不做：不改 AGSL/系统模糊/材质/圆角/胶囊外观、不改壁纸开关含义、不新增权限或作用域、不改普通应用窗分辨率与采样比例；未 commit/tag/push、未生成源码包、未清理旧回溯点/旧 APK。
- 风险与回退：WMS 字段在 Flyme 上若取不到，焦点将落入「焦点未知」并保守走桌面合成/不抓，可能暂时无折射但不至于再抓后台残留窗；诊断 `焦=.../app=...` 可确认字段是否命中。若出现应用内条带停在桌面、抓帧失败或新字段异常，按 `回溯点 dev-1396/before-src` 回退 dev-1395 并恢复 `BuildTag`。
- 版本：`BuildTag.DIAG_BUILD=dev-1396`（版本仍 1.06.20/vc620）；APK `气泡胶囊 1.06.20 dev-1396.apk`，2,002,140 字节，SHA256 `f739830c1f11f76669306da4aa75b6e8d6a397aefc8390a99a41510a119cbf44`，zipalign 4B、apksigner v2/v3 正式证书签名。
- 复测：关闭「折射桌面壁纸」，在外卖/聊天等 App 使用后返回桌面，收起再展开通知中心/下拉，诊断应出现 `焦=.../app=...`、`退桌` 增长且 `目标=...` 为桌面/launcher 或 `目标史` 不再出现残留 `takeoutnew`；桌面折射应来自当前桌面内容；切回 App 后应抓当前焦点应用；再次开关壁纸源确认无旧壁纸/旧应用帧残留。

## §19.569（2027-01-02）正式版 1.06.20 重发（dev-1396 基线，版本号不变）

- 用户要求「重新发布正式版，把刚才的撤掉，重新发布版本号不变」：撤销 2027-01-02 上午基于 dev-1395 的 1.06.20 正式发布（GitHub Release/tag `v1.06.20-d1395` 与 LSPosed Release/tag `620-1.06.20`），以 dev-1396 为基线重新制作并发布 1.06.20（versionCode 620）正式版。
- 源码口径：沿用 §19.568 的 `WmFrameProbe` 前台焦点选窗/桌面优先/排除残留窗与 `GlassSnapshot`/`GlassPillDrawable`/`ShadeGlassSkin` 壁纸源门控；仅将 `BuildTag.DIAG_BUILD` 由 `dev-1396` 改为 `1.06.20`，`versionName=1.06.20`、`versionCode=620`、`module.prop` 保持 1.06.20/620。
- 发布说明：更新 `docs/release-notes-1.06.20.md`（同步根目录 `气泡胶囊 1.06.20 发布说明.md` / `气泡胶囊 1.06.20 更新说明.md`），基线改为 dev-1396，补充关闭「折射桌面壁纸」后按前台焦点选窗、桌面优先合成、残留窗排除、切源门控与新诊断字段，并在升级验证中明确须重启手机/重启 Zygote 才能更新 system_server 内探针。
- 产物：`气泡胶囊 1.06.20 正式版.apk`，2,002,140 字节，SHA256 `8c0dc8572b03a132fdf89f89d2aaefbc6646b93ce1e29146a84b48c4668fc81c`；zipalign 4B、apksigner v2/v3 正式证书签名，证书合并 SHA-256 仍为 `58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`；APK 内 versionName=1.06.20 / versionCode=620、module.prop 1.06.20/620、DEX 含构建标记 `1.06.20`。
- 备份：`回溯点 1.06.20-dev-1396/` 保存旧正式版（dev-1395）APK、before/after 源码、旧发布说明与规格；旧 dev-1396 测试 APK/回溯点保留未清理，未生成源码包。
- 复测：安装后重启手机或重启 Zygote，确认诊断 `系统框架窗探针：v=1.06.20 ... 焦=.../app=... 退桌=N 跳残留=N 缺焦=N`；关闭「折射桌面壁纸」，从外卖/微信返回桌面并展开通知中心，折射应来自当前桌面内容且 `目标` 不再为后台残留应用。

### 发布回执（2027-01-02 重发）

- release commit：`ab33050`（`release: 1.06.20 (vc620) 正式版重发（dev-1396 基线）`），已推送 `origin/main`；新标签 `v1.06.20-d1396`（annotated，指向 `ab33050`）已推送。
- 撤下旧发布：已删除 GitHub Release/tag `v1.06.20-d1395` 与 LSPosed Release/tag `620-1.06.20`（旧资产 SHA256 `531cee1a...`），远端标签引用均已确认 404；本地旧标签 `v1.06.20-d1395` 同步删除，旧正式 APK 备份在 `回溯点 1.06.20-dev-1396/旧正式版-1.06.20-dev-1395.apk`。
- GitHub Release：<https://github.com/wangyuan15/BubbleCapsule-Flyme/releases/tag/v1.06.20-d1396>，标题 `1.06.20 正式版（dev-1396）`，非草稿/非预发布，已标记 Latest；资产 `1.06.20.apk`（2,002,140 字节，SHA256 `8c0dc8572b03a132fdf89f89d2aaefbc6646b93ce1e29146a84b48c4668fc81c`）。
- LSPosed / Xposed Modules Repository Release：<https://github.com/Xposed-Modules-Repo/io.github.wangyuan15.bubblecapsule/releases/tag/620-1.06.20>，tag `620-1.06.20`（target `main`），标题 `1.06.20`，非草稿/非预发布，已标记 Latest；资产 `1.06.20.apk`（同字节数、同 SHA256）。
- 两个远端资产均重新下载复核，SHA256 与本地正式 APK 完全一致；两个 Release 正文与 `docs/release-notes-1.06.20.md` 内容一致（仅平台补末尾空行）。未生成源码包、未清理旧 dev 测试产物/旧回溯点。
