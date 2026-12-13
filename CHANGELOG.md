## 1.05.16 / vc516（正式版）— 实况让位按通知行重做：两个固定档，缩成胶囊当拍归位

- **让位判据收到一处**：Flyme 实况卡就是通知面板窗（`ty=2040`）里的 `ExpandableNotificationRow`，SystemUI 探针量行底，App 只按行底给档，不再猜窗口高度/遮罩显隐/触摸层。
- **两个固定档**：一张卡 **236px（86dp）**，两张卡 **478px（174dp）**，分界 396px，中间值一律往高档靠，宁可多躲不留半截。
- **收起当拍归位**：见过展开态且行底 ≤290 就立刻回原位，不再等 2040 窗隐藏（原来晚 400~520ms，用户逐帧看到的「卡变胶囊了才回」就是这段）。
- **展开门槛 300**：380 是照自造卡（行底 393）反推的，真机百度地图导航卡只有 337，380 会让真卡永远不算展开、让位恒 0。
- **折叠锁 1.2 秒自到期**：`cardGone` / `cardRowHold` / `onCardRow` 三个读取点共用，修「三分钟没卡、锁永久有效」。
- **行缺失 1200ms 判收起**：有效行到达先清零再判，修「有时好有时不好」。
- 诊断加「让位史 / 卡行史」，每条带来源。
- 完整口径见 `docs/spec-big-capsule-ui-injection.md` §20。

## 1.05.12 / vc512（正式版）— 实况让位改探针驱动，下载链路重做

- **实况让位改由 SystemUI 探针驱动**：`LiveCardProbe` 在 SystemUI 内按帧量 Flyme 实况卡片底边（ty2038），经 `CapsuleClockProvider` 的 `probe_state` binder 直推 App，展开跟手、收起不再等 Flyme 把状态栏窗从 117 落回 84（原来那 0.5 秒）。
- **探针不再量自己**：宿主承接窗是 type=2038、1080 通栏、贴顶，和实况卡片几何一致，dev-509 打开探针驱动后出现 337↔0 每帧互翻的自激振荡；现按窗口 title（`bubblecapsule`）排除自家窗，高度也改为按窗根分别记，不再被另一扇同类型窗覆盖。
- **实况让位限定 Flyme**：非 Flyme ROM 直接不启用，避免白推胶囊。
- **让位去抖**：有高度立刻认（展开跟手），清零要连续 150ms 无更高值才认；横屏/沉浸下 1.5 秒没见到状态栏窗就清状态归零。
- **下载胶囊重做判定**：三级信号（extras / RemoteViews / 文案成组）+ 完成进度守卫；字节级进度（`progressMax>100` 按字节算，修正 int 溢出）；`已下载 X，共 Y` 与 `x/y` 两种写法、两个数字各按自身单位换算；无百分比时用字节反算；ETA 支持分钟/小时；补魅族浏览器包名。
- **下载行只在用户展开时挂回**：新消息、换歌自动弹出不再把收起的下载行一起带出来；点花/胶囊盒会挂回。
- **文案防倒退**：进度刷新时，新文案若只是旧文案的前缀（更短）则保留旧的。
- **暂停的下载不排自动回收**，等用户点继续或通知消失。
- **常驻通知默认不接管**：VPN / 代理 / 前台服务 / `CATEGORY_SERVICE` 这类不会消失的通知不再进胶囊；设置页新增「接管常驻通知」开关。纯速率状态通知（正文只剩 `0 B/s↑ 7.44 KB/s↓`）一律不接管。
- **验证码 / 取件码**：识别后钉住；验证码自动复制到剪贴板（可在设置关闭），取件码不复制；正文显示成「验证码 123456（已复制）」；取件码优先取柜号形态。
- **推送代发名单扩到 56 个**，覆盖各厂商推送服务，BOSS 直聘这类代发通知能显示真实应用。
- **大胶囊消息行不再显示 `×N`** 合并计数。
- 版本日志 `BUILD 版本｜1.05.12 / vc512`。

## 1.04.10 / vc375（正式版）— 单条消息并入大胶囊，花与收起闭环收口

- 从 1.04.01（340）起的累积更新，dev-341～dev-374 全部并入；主线是单条消息、四行大胶囊、小面板和花共用同一套承载、几何、计时、收起与登记。
- 单条消息先走统一大面板，不再因为只有一条就另开宿主 2038；宿主单条收起只收胶囊，不连小面板。
- 大面板 carrier 发布真实矩形，`CarrierState` 同步跨进程几何；零高 carrier 不再当底边，孤儿拆窗注销后不再反复刷清退。
- 音乐 / 下载 / 消息 / 小面板共用同一条停留时间线；大胶囊右出步长 60ms，小面板在最后一颗大胶囊起跑后 60ms 接续；通话未挂断时仍常驻。
- `CapsuleCommandBus` 统一 `CLOSE` / `ACK`，宿主来源不再回声；宿主窗口态和状态栏注入态的收起都会回告 App。
- `FlowerCarrier` 统一 App 花窗、岛窗花、注入花和预览花的登记 / 展示 / 收起；删除 `DockBus.islandOwnsFlower` 第二状态。
- 大胶囊和小胶囊文字对比度按磨砂快照真实亮度采样，浅底转深字，白壁纸不再白字压白底。
- 完整说明见 `docs/release-notes-1.04.10.md`；正式包「气泡胶囊 1.04.10.apk」，versionCode 375。

## dev-374（测374，未发布）— 展示入口统一：花不再由各处自己 dock / hostFlower

- `FlowerCarrier` 增加 `bindIsland()` 和「不带 IslandView」的 `show/hide` 重载：App 进程只认 Service 绑定的那一个岛窗，调用方不再各自传窗、各自判宿主。
- `MediaIslandView` 的收起落花、`dismissFor()`、暂停收窗、音乐重新展开全部改走 `FlowerCarrier.show/hide`；只有「花压在胶囊下面」的垫底绘制仍保留 `DockBus.dock`，因为那是同一扇窗的层序实现，不是用户入口。
- `IslandNotificationListener` 播放态切换、`DockBus.clearMediaDock()` 不再直接 `hostFlower`/`dock`，统一按「有消息或在播 → show；都没有 → hide」。
- `IslandOverlayService` 的 `ACTION_HIDE_ISLAND`、`ACTION_SHOW_FLOWER`、宿主 ACK/心跳（type=9999）、`hostWindows==0` 补花、测试清空、花上滑清空全部收进门面；`onDestroy` 先解绑再 `hideAll`。
- `IslandSystemUiHost` 新增 `closeVisibleHostCarriers()`，两处 `CapsuleCountdown.closeVisible` 共用同一宿主收口，不再各写一套 `island.hide + StatusBarIsland.hide`。
- 底层落地仍保留：`DockBus.dock()` 里的宿主通知、`IslandView.showFlower()/enterFlowerMode()` 的宿主让位、`StatusBarIsland.setBadge()` 的注入绘制，都是门面最终的实现层，避免反向调用 `FlowerCarrier` 造成递归。
- `CHANGELOG.md` / `README.md` 同步到 vc374。

## dev-373（测373，未发布）— 收掉最后几处未统一：预览花、岛窗标记、旧岛窗回落、到点兜底

- 设置页 `previewPlate` 的花现在登记为 `FLOWER/PREVIEW`，和 App 花窗、岛窗花、注入花共用同一张承载表；预览重排/收窗会同步 `FlowerCarrier`，`onDestroy` 和 `hideAll` 也能统一清到它。窗口仍独立（预览不是真实消息），但不再游离在登记表之外。
- 删除 `DockBus.islandOwnsFlower` 这份第二状态：岛窗花是否在屏只认 `FlowerCarrier.isRegistered/isVisible(FLOWER/ISLAND_WINDOW)`；`DockBus`、看门狗、`MediaIslandView` 不再各自维护布尔标记。
- `DockBus.islandFlowerShow` 保留为纯渲染回调，不再兼作状态机；岛窗退出花态后不清回调，只有窗口真正销毁（`cleanupView`）才清，避免「花态退出后再落花没有承载」。
- `APP_LEGACY` 路由补完整：`CapsuleRouter.legacyBigActive()` 单独判定旧岛窗；API 大面板失败时，旧岛窗还在屏就更新旧窗，不再另开宿主 2038；旧窗被禁用时保持 App 承载并留 ROUTE 日志。
- `CapsuleCountdown.closeVisible` 到点兜底改走 `closeVisibleCarriers()`：App API 大面板、旧岛窗展开态、小面板/行面板/INJECT_PANEL 统一收；通话等常驻行仍在时跳过大面板，不把通话行带走。
- 小胶囊/大胶囊文字对比度改为「先按 tint 给一版，窗口挂上后再按磨砂快照的真实背景亮度采样修正」：白壁纸 + 低浓度深色底不再出现白字压白底；浅底转深字，深底保持白字，并加重反差描影。
- `CHANGELOG.md` / `README.md` 同步到 vc373。

## dev-372（测372，未发布）— 横滑暂停真正落地，花状态日志拆开

- 修「音乐行横滑后约 2.2 秒自己弹回来」：`pausedAway` 不再只看 `sessionStatePlaying()`。刚划走时 `pause()` 还是异步的，以前状态仍为 playing，就被误判成用户重新播放。
- 新增 `pausedAwaySawPaused` / `pausedAwayPkg`：必须真的观察过一次非播放态，后面的 playing 才允许解除抑制；划走后 450ms 补一次 `pause()` 并复查，仍未暂停就继续压住自动重建。
- `hide()` 收起时不再把 `DockBus.musicLive` 写成 `sessionStatePlaying()` 的瞬时值；横滑路径下保持 false，避免花被「假在播」留在屏上。
- 花日志拆成 `收花=`（`DockBus.mediaDocked`）与 `在播=`（`DockBus.musicLive`）：`FlowerCarrier`、`syncHostFlower`、花看门狗统一口径，不再把两个状态混成一个「音乐」。
- `CHANGELOG.md` / `README.md` 同步到 vc372。

## dev-371（测371，未发布）— 岛花开始统一承载与 show/hide

- 新增 `FlowerCarrier`：把「App 花窗 / IslandView 岛窗花 / 状态栏注入花」统一登记为 `FLOWER` 承载，`RowWindowRegistry` 里第一次真正出现 `FLOWER` 条目，不再只有打点。
- `CarrierState` 增加花查询：`flowers()`、`flowerFrame()`、`flowerVisible()`；花的真实窗口矩形开始进跨进程承载表。
- `DockBus`、`IslandView`、`StatusBarIsland` 在三处建花/收花时注册、更新、注销；`CarrierState` 的 `CARRIE` 链路能看到花。
- `syncHostFlower()` 的主展示/隐藏改走 `FlowerCarrier.show()` / `FlowerCarrier.hide()`：宿主优先 → 岛窗 → App 花窗的唯一路由仍保持；无消息无音乐时统一收本地两套并通知宿主。
- `onDestroy` 用 `FlowerCarrier.hideAll()` 统一清退本地花承载，`RowWindowRegistry` 兜底仍然保留。
- 视觉、落点、FlowerSlot 几何、点击行为本版不改；设置页预览花仍是独立窗口，下一步再收。
- `CHANGELOG.md` / `README.md` 同步到 vc371。

## dev-370（测370，未发布）— 小面板改为最后一颗大胶囊起跑后 60ms 起跑

- 按用户口径修正 369 的尾随算法：不是等最后一行 230ms 退完，而是最后一颗大胶囊**开始回缩后 60ms**，第一颗小胶囊就开始回缩。
- 延迟公式改为 `(自动退出行数 - 1) × 60ms + 60ms`。
- 3 行时：大胶囊 `0/60/120ms` 起跑，最后一颗 `120ms` 起跑，小面板 `180ms` 起跑。
- 4 行时：`0/60/120/180ms`，小面板 `240ms` 起跑。
- 通话常驻仍不计入自动退出行数；`HIDE 宿主小面板` 的 `exitRows=` / `delay=` 日志保留。
- `CHANGELOG.md` / `README.md` 同步到 vc370。

## dev-369（测369，未发布）— 小面板改为最后一行退完后 60ms 回缩

- 按用户口径重算小面板尾随延迟：不再固定 `3 × EXIT_STEP_MS = 180ms`，改为 `(自动退出行数 - 1) × 60ms + 230ms + 60ms`。
- 3 行时：最后一行在 `120ms` 起跑，`350ms` 退完，小面板 `410ms` 收起；2 行 `350ms`；1 行 `290ms`。
- 通话常驻不计入自动退出行数，不能为了等通话行把已到点的小面板一直挂在屏上。
- `HIDE 宿主小面板` 日志新增 `exitRows=`，可直接对照 `delay=` 验收。
- `CHANGELOG.md` / `README.md` 同步到 vc369。

## dev-368（测368，未发布）— 测试台增加宿主 CLOSE 模拟入口

- 测试台新增「模拟宿主收小」「模拟宿主收全部」两键：先由 App 发 `origin=APP` 的 CLOSE 到真实宿主，让宿主收掉自己那份并回 ACK；再由模块包发 `origin=HOST` 的同一 CLOSE 到 App，专门验收 366 的“宿主来源不回发”分支。
- 这样宿主面板会真的收起，App 侧也能看到 `from=HOST CLOSE` 后是否只回 ACK、是否出现第二轮 App→宿主 CLOSE。
- `CLOSE ALL` 在 App 大面板仍活跃时会按现有路由记 `SKIP ... appBigCarrierActive`，这是预期；要测实际收起，先让大面板/小面板处于可收状态。
- `CHANGELOG.md` / `README.md` 同步到 vc368。

## dev-367（测367，未发布）— 命令总线补发送侧日志，回声可验收

- `CapsuleCommandBus.send()` 增加 `CMD 发送 from=... CLOSE/ACK target=... id=... reason=...` 诊断行；以前只有接收端 `CMD 收到`，日志里只能看到 ACK，无法判断 CLOSE 是谁发的、366 的回声抑制有没有生效。
- 发送侧在真正 `sendBroadcast` 前记录，和接收端共用同一个 `commandId`，可以直接对照 `发送 CLOSE` → `收到 CLOSE` → `发送 ACK` → `收到 ACK` 的完整链路。
- 不改命令语义、不删旧兼容接收端；用于验证宿主来源 `CLOSE SMALL/BIG/ALL` 不再出现 App 回发的第二轮 CLOSE。
- `CHANGELOG.md` / `README.md` 同步到 vc367。

## dev-366（测366，未发布）— 宿主来源 CLOSE 不再回声

- App 处理宿主发来的 `CLOSE SMALL` / `CLOSE BIG` / `CLOSE ALL` 时，`closeSmallCarriers()` / `closeBigCarriers()` 不再把 `panelHide` / `hideCapsule` 回发给宿主；宿主已经执行过自己那一份，只回 ACK。
- `closeSmallCarriers(reason, notifyHost)` 与 `closeBigCarriers(reason, notifyHost)` 新增来源参数；`onCapsuleCommand` 按 `origin != HOST` 决定是否回发，旧 `ACTION_HOST_BIG_CLOSED` 固定按宿主来源处理。
- 大面板收起回调 `DockBus.onBigPanelClosed` 可能晚于 `closeBigCarriers()` 返回，新增 800ms 回声抑制窗；窗内不再补发 `hideCapsule`，避免 230ms 退场回调补出一轮新命令。
- 内部主动收起（大面板本地收起、测试清空）仍默认 `notifyHost=true`，宿主大胶囊/小面板照常一起收；`CLOSE ALL` 的 ACK 路径保留。
- `CHANGELOG.md` / `README.md` 同步到 vc366。

## dev-365（测365，未发布）— 旧岛窗接进统一几何与生命周期判断

- `CarrierState.appBigBottom()` / `appBigWidth()` 增加 `BIG_PANEL / APP_LEGACY` 回落：旧岛窗单独在屏时，宿主小面板也能拿到真实底边/宽度，不再只退回 dp 估算。
- `CapsuleRouter` 新增 `appBigCarrierActive()`：包含 `APP_API` 大面板和 `APP_LEGACY` 旧岛窗；`bigCarrier()`、`CLOSE BIG` 回声判断、宿主大胶囊收起回告都改看这个口径，避免旧岛窗还在屏上时被宿主收起误伤。
- `shouldAppendBigPanel()` 仍只认 `APP_API`：旧岛窗是单条承载，不能把新消息追加成多行；追加能力仍只属于 App 大面板。
- `CHANGELOG.md` / `README.md` 同步到 vc365。

## dev-364（测364，未发布）— 拆窗右出补逐颗日志

- 19:47 日志里 `29.939 右出 rows=0 拆窗=2` / `35.824 右出 rows=0 拆窗=1` 走的是 `CapsuleRowWindow.exitRight()` 拆窗路径，之前这条路径没有逐颗 `EXIT` 日志，所以看不到 60ms 的 0/60 间隔。
- 在 `CapsuleRowWindow.exitRight()` 增加 `EXIT 拆窗右出 延迟=...ms 时长=230ms`：两颗拆窗收起时应看到 `延迟=0ms` / `延迟=60ms`；单颗仍只有 0ms。
- 不改右出时长、不改 60ms 步长，只补可观测性；用于验证 363 的 `0/60/120/180ms` 是否真实下发。
- `CHANGELOG.md` / `README.md` 同步到 vc364。

## dev-363（测363，未发布）— 右出步长 40ms → 60ms

- `CapsuleSwipe.EXIT_STEP_MS` 由 `40L` 调整为 `60L`；整组右出节奏改为 `0/60/120/180ms`，单行右出动画仍是 `230ms`。
- 同步 `CapsuleAnimator`、`CapsuleRowWindow`、`InboxPanelView`、`RowMotion`、`MediaIslandView` 的退场步长注释，避免日志/文档继续写 40ms。
- 小面板延迟收起改为 `3 × 60 = 180ms`，仍在大胶囊三行（音乐 0 / 下载 60 / 消息 120）起跑之后；`hostPanelEpoch` 代际校验保留。
- 左入步长仍为 `90ms`，右出 60ms 后两者仍是不对称节奏：入场一颗颗出现，退场有先后但不拖沓。
- `CHANGELOG.md` / `README.md` 同步到 vc363。

## dev-362（测362，未发布）— 小面板也按整栈从上到下最后收

- 19:37 日志暴露：`59.607 HIDE 宿主小面板` 比 `59.611 音乐 → 59.614 下载 → 59.616 消息` 还早，整栈仍是最底下的小面板先消失。
- `CapsuleCountdown.fire()` 与 `remoteCollapse()` 的动作顺序统一为「音乐 → 下载 → 消息 → 小面板」；小面板 `pa` 从第一位移到最后，和视觉行序一致。
- `IslandOverlayService.requestHostPanelHide(reason)` 在大面板仍 `hasWindow()` 时，把真正 `IslandBridge.panelHide()` 延后 `3 × EXIT_STEP_MS = 120ms`，让大胶囊三行先按 0/40/80ms 起跑；大面板已收（`onBigPanelClosed` 等）时仍立即收，不额外拖。
- 延迟分支带 `hostPanelEpoch` 代际校验：120ms 内新通知重新 `panelShow` 会递增 epoch，旧一代的延迟收起只记 `SKIP 延迟收起已过期`，不会把新面板误收。
- 日志里 `HIDE 宿主小面板` 现在会带 `delay=120ms`；如果只看到 `delay=0ms`，说明走的是大面板已收的立即分支。
- 保留 dev361 的 `CapsuleCommandBus` 与 dev360 的通话/消息入场同 deadline 修复；`CHANGELOG.md` / `README.md` 同步到 vc362。

## dev-361（测361，未发布）— App / SystemUI 统一 close/ack 命令总线

- 新增 `CapsuleCommandBus`：`CLOSE` / `ACK` 两种命令，`target=BIG/SMALL/ALL`，带 `origin`、`reason` 和同一个 `commandId`；App 与 SystemUI 各有唯一的 CLOSE/ACK 命令入口，旧 action 只保留兼容接收。
- `IslandBridge.panelHide()`、`hideCapsule()`、`hostBigClosed()` 三个发送方全部改走命令总线；旧 `ACTION_PANEL_HIDE`、`ACTION_HIDE_CAPSULE`、`ACTION_HOST_BIG_CLOSED` 接收端保留，升级期旧进程发来的裸广播仍能处理。
- App 侧 `IslandOverlayService` 收到 `CLOSE BIG` 时先看 `CapsuleRouter.appBigPanelActive()`，避免宿主单条收起误伤 App 大面板；`CLOSE ALL` 走 `handleHostBigClosed()`，统一收小承载和本地旧大承载。`ACK` 只记账，不再反向触发 close。
- 宿主侧 `DynamicIslandHook` 收到 `CLOSE BIG` 走 `IslandSystemUiHost.hideCapsuleOnly()`，`CLOSE SMALL` 走 `HostInboxPanel.hide()`，`CLOSE ALL` 两者都收；处理完用同一个 `commandId` 回 `ACK`。
- `CapsuleCommandBus` 内置 64 条 `(commandId, command)` 去重和进程间显式包名路由（App→`com.android.systemui`，宿主→本模块包），避免广播回环和重复收起。
- 保留 dev360 的“通话/消息入场不摘音乐 action、按音乐→下载→消息上→下回收”，以及 dev359 的宿主生命周期/真实 carrier；`CHANGELOG.md` / `README.md` 同步到 vc361。

## dev-360（测360，未发布）— 通话/消息入场不再摘掉音乐的同一条 deadline 动作

- 19:10 日志暴露 dev359 的顺序仍不完整：`15.682` 音乐已排 `5000ms`，`15.691` 通话行 `SHOW` 时 `cancelAutoCollapse()` 调 `CapsuleCountdown.hideMusic()` 把音乐 action 摘掉；`15.739` 消息入场又摘一次。到点时只剩下载/消息先收，音乐要等消息退场后 `21.041` 才由「常驻通话不再续音乐」分支补收，日志顺序变成下载→消息→音乐。
- `MediaIslandView.showCall()` 不再无条件 `cancelAutoCollapse()`：通话只挡整块自动收起，不挡音乐自己的停留计时。已有计时用 `showMusicCompanion()` 挂到同一条 deadline；没有计时才补一轮 `showMusic()`，不重置整组。
- `MediaIslandView.showMessage()` 在 `CapsuleCountdown.showMessage()` 重新起 deadline 后，把仍在屏的音乐行重新挂回同一 deadline；`showMessage()` 前的 `cancelAutoCollapse()` 只负责摘旧 action，不再让音乐缺席这一拍。
- 到点 `CapsuleCountdown.fire()` 的实际动作为「音乐→下载→消息」（小面板先让位），三行各自按 0/40/80ms 波次右出；通话行始终保留，挂断后才走 `hideCall()`。
- 保留 dev359 的宿主生命周期、真实 carrier、大小承载统一关闭入口；`CHANGELOG.md` / `README.md` 同步到 vc360。

## dev-359（测359，未发布）— 宿主生命周期接通，大胶囊改为从上至下按统一停留时间回收

- 新增 `IslandBridge.ACTION_HOST_BIG_CLOSED`：宿主窗口态 `IslandView` 收起（5s 到点、上划/横滑、点掉最后一条）和状态栏注入 `StatusBarIsland` 收起/收花时，回告 App。
- App `IslandOverlayService` 收到回告后走 `closeSmallCarriers`，并补 `closeBigCarriers` 收本地旧大承载；若 `CapsuleRouter.appBigPanelActive()` 仍为真则跳过，避免宿主单条收起误伤 App 大面板下的小承载。
- `DockBus.onBigPanelClosed` 现在除收 App 小承载外，也 `IslandBridge.hideCapsule` 收宿主大胶囊：App 大面板 → 宿主大胶囊不再是单向断开。
- `IslandSystemUiHost.hideCapsuleOnly()` 加 `suppressCloseNotify`：App 接管单条时只收宿主胶囊，不能回告 App 再把宿主小面板收掉（避免回声）。
- `StatusBarIsland` 的 `CarrierState` 从 `CarrierFrame(0,0,pill.width,pill.height)` 改为布局后 `getLocationOnScreen` 的真实屏幕矩形；预览/收花/收起一律发 `visible=false`，并在真实 carrier 落表后补 `syncHostPanelGeometry()`。
- `CarrierState.hostBigBottom/hostBigWidth` 增加 `STATUSBAR_INJECTION` 回落；`HostInboxPanel` 和 `IslandSystemUiHost.capsuleBottomPx/capsuleWidthPx` 同步按窗口态优先、注入态回落。
- 保留 dev358 的音乐超时抑制、dev357 的小承载关闭幂等、dev356 的登记表路由；`CHANGELOG.md` / `README.md` 同步到 vc359。
- 大胶囊到点回收改成**同一条停留时间线（当前滑杆 5 秒）、从上至下依次收**：`CapsuleCountdown.fire()` 的动作顺序由「小面板→下载→消息→音乐」改为「小面板→音乐→下载→消息」，正好对应大胶囊面板的行序（音乐在上、下载居中、消息在下）。
- 消息行在屏时不再 `hideMusic()` 把音乐从整组摘出去：`CapsuleCountdown.showMusicCompanion()` 只把音乐动作挂到消息已有的 deadline 上，不重新起计时；到点由同一拍按音乐→下载→消息依次右出，不再出现「消息先走、音乐晚 300ms」。
- 拆窗退场排序由 `sortedByDescending`（自下而上）改为按 `splitOrder` 正序（自上而下）；`exitRowsThenFinish` 的拆窗槽位也按同一顺序排，主窗/拆窗混排时先收最上面的行。
- **电话常驻**：`MediaIslandView.hide()` 原有的 `callShowing && !callEndRequested` 保护继续作为最后一道闸；`collapse(auto)`、`CapsuleCountdown` 到点、`hideMessage("超时")`、`hideMusicOnly`、`hideDownload`、`closeBigCarriers`/`BigCapsulePanelHost.dismissAll()` 都只收非通话行，通话未挂断时面板不整块撤。通话行置顶常驻，其他行仍按统一停留时间由上至下回缩。
- 「大胶囊停留」滑杆（`message_dwell_s`，默认 5 秒）仍是**大小胶囊唯一停留值**：消息、音乐、下载、收纳小面板、宿主大胶囊/状态栏注入都读同一个 `messageDwellMs`/`mediaCollapseMs`；本版新增的同一 deadline 音乐 companion 也不引入第二个时长，改滑杆后整组按新值收。
## dev-358（测358，未发布）— 音乐行整组超时后不再被歌词/进度刷新重建

- 18:49 日志里 `07.469` 音乐行已按整组到点收起，`07.470` 右出，`07.716` 回主窗，但 `08.896` 又出现 `GLASS 音乐行独立窗` / `ENTRY 行窗入场` / `SPLIT 音乐行 y=423`，音乐行自己长了回来，一直留到 `17.149` 通话挂断。
- 原因：`hideMusicOnly()` 自动收行时只把 `musicBlock` 置 `GONE`，没有记住“本轮已超时收过”；播放器的歌词/进度通知和 1.2s 会话刷新继续走 `show()` / `showFromSession()`，里面无条件 `musicBlock?.visibility = View.VISIBLE`，把刚收掉的行又重建出来。
- `MediaIslandView` 新增 `musicRowTimedOut`：`hideMusicOnly(manual=false)` 自动收行后置真；`show()` / `showFromSession()` 在同一首歌的刷新里直接 `SKIP 音乐行｜整组已超时收行，忽略刷新重建`，不再重建行、不再重排高度。
- 解除条件只有三种：换到全新的媒体会话、用户点开（`force`）、暂停→播放（`justStartedPlaying`）。换章/换歌词不再算新播放，不会再把 5 秒收掉的音乐行拉回来。
- 保留 dev357 的小承载关闭幂等和 dev356 的登记表路由；`CHANGELOG.md` / `README.md` 同步到 vc358。

## dev-357（测357，未发布）— 小承载关闭入口幂等，已收过不再重复 HIDE / panelHide

- 18:43:32.401 小面板已经按整组 5 秒收起，32.422 carrier 收起；18:43:42.567 大面板收起时 `closeSmallCarriers("大面板收起")` 又打了一条 `HIDE 小胶囊面板`，其实小面板已不在屏上，也没有小承载登记。
- `closeSmallCarriers()` 增加存活检查：`hostPanelActive`、App 小面板/撤回面板是否有窗、`rowPanel`、登记表 `SMALL_ROW/APP_API`、`INJECT_PANEL/HOST_PANEL`、`INJECT_PANEL/APP_PANEL` 全都没有时，只清 `hostPanelOwner` 计时并记 `SKIP ... 已无小承载`，不再发 `panelHide`。
- 这样大面板收起只在真正还有小承载时才走 `HIDE 小胶囊面板｜统一收起`；整组 5 秒已经收干净的场景不会出现第二次假收起。
- 保持 356 的路由登记表事实和大小承载统一入口不变。

## dev-356（测356，未发布）— 路由看登记表，大小承载统一关闭入口

- `RowWindowRegistry` 新增 `count(role, kind)` / `has(role, kind)`；`CapsuleRouter.appBigPanelActive()` 不再只问 `BigCapsulePanelHost.peek()?.hasWindow()`，改为「登记表有 `BIG_PANEL/APP_API` 且窗口实际存活」。登记表开始承担路由事实，不再只是账本。
- `IslandOverlayService` 新增两个唯一关闭入口：
  - `closeSmallCarriers(reason)`：App 小面板、行面板、`SMALL_ROW`/`INJECT_PANEL` 登记项、宿主小面板、`hostPanelOwner` 计时，一次收完。
  - `closeBigCarriers(reason)`：先 `CapsuleCountdown.cancelAll()`，再收 App 大面板、本地旧岛窗、宿主大胶囊。
- `DockBus.onBigPanelClosed`、测试台“清空数据”、`onDestroy` 都改走这两个入口；测试台不再逐个 `big.dismissAll()`、`island.dismissQuietly()`、`panel.hide()`、`panelHide()`、`hideCapsule()`。
- `onDestroy` 先取消整组计时，再广播收宿主面板/宿主大胶囊，最后登记表兜底清退；避免服务退出时计时器还在回调已经销毁的窗。
- 这样关闭路径只剩两类：小承载 `closeSmallCarriers`、大承载 `closeBigCarriers`；超时/手势/测试/服务销毁都从同一入口进，不再各写一套。

## dev-355（测355，未发布）— 小面板 5 秒收起后不再被迟到的几何报“在屏”，音乐不重复退场

- 18:21:54.530 小面板已经按 5 秒统一收起（`HIDE 宿主小面板｜统一收起 reason=整组到点`），54.548 carrier 也已报 `收起`；但 54.806 / 54.816 又出现 `HOST/INJECT_PANEL 在屏`，屏上会多一帧残影。
- 根因：`HostInboxPanel.updateGeometry()` / `followHostCapsule()` 在收起动画期间仍会执行 `publishCarrier(p, true)`，迟到的 `panelGeom` 把已经 `hiding` 的面板重新报成在屏。现在 `updateGeometry()` 在 `isHiding() || !isShowing()` 时直接返回，`publishCarrier(true)` 也统一拦掉收起中的面板；只有 `show()` 完成后的那一拍允许报在屏。
- 18:21:54.535 音乐行已开始 `EXIT ... 延迟=80ms`，54.837 又出现一次 `HIDE 音乐行｜整组已到点...` 和第二条 `EXIT ... 延迟=0ms`；根因是 `scheduleAutoCollapse()` 在音乐已经进入退场队列后又走了一次 `hideMusicOnly()`。
- `hideMusicOnly()` 增加 `isLeaving(musicBlock)` 幂等判断；`scheduleAutoCollapse()` 只在音乐不在退场队列时才排“整组已到点”的收行。音乐只保留一条 230ms 右出。
- 小面板本身仍是 5 秒到点；这次只修“收起后又被报在屏”和“音乐重复退场”。

## dev-354（测354，未发布）— 小面板/音乐都按 5 秒统一回缩，通话仍是唯一常驻例外

- 18:11:43.040 日志：`TIMER 宿主小面板｜整组计时｜常驻行仍在，等大面板关闭统一收`，随后 `requestHostPanelHide` 因大面板还在窗上直接返回；小面板一直留到 `18:11:53.216` 大面板收起，实际回缩时间约 **15.18s**，不是 5s。
- 18:11:43.345 日志：`PAUSE 大胶囊面板｜常驻行=通话，整块不收，音乐单独计时 5000ms`；音乐又排了一轮，`18:11:48.346` 才收，实际从 38.3 起约 **10s**。这不是“除通话外统一 5s”。
- `IslandOverlayService.requestHostPanelHide()` 不再因大面板 `hasWindow()` 跳过：小面板不是通话胶囊，`panelAction` 5s 到点就发 `panelHide`，大面板提前收起时仍由 `onBigPanelClosed` 提前统一收。
- `CapsuleCountdown` 新增 `lastFireAt` / `firedSinceContent()`：整组 5s 刚点过、之后没有新内容时，`MediaIslandView.scheduleAutoCollapse()` 不再给音乐重新排 5s，直接 `hideMusicOnly("超时（整组已到点）")`；新音乐仍通过 `showMusic()` 的 `markContent()` 获得完整 5s。
- 预期时间链：消息 / 下载 / 音乐 / 小面板统一在首个 deadline 收起；通话继续常驻，直到挂断或用户手动结束。
- `BUILD` 版本日志改为读 `BuildConfig.VERSION_CODE`，后续不再硬编码测号。

## dev-353（测353，未发布）— 时间链统一：小面板底边取真实窗底，收起只跟大面板生命周期

- 17:56:39.669 日志：`宿主小面板 y=780 大高=186dp 底=758`，但同一拍 `记录校验 实测底=934`；下载行已经退出、消息行还在右出，`visibleBottomPx()` 只按 `panelRows()` 算目标底边（758），宿主小面板提前上跳 175px，等 39.725 消息行回主窗才又跳到 604。
- 统一几何口径：`MediaIslandView.visibleBottomPx()` 改为 `max(按行数算出的目标底边, 主窗当前真实底边, 拆窗真实底边)`。`DockBus.liveBigBottomPx`、`CarrierState`、`IslandOverlayService.hostPanelY` 都只读这一条，行退场 230ms 内小面板先停在真实底边，不再先上跳再回落。
- 小面板收起只跟大面板生命周期：`requestHostPanelHide()` 在大面板 `hasWindow()` 时直接返回，不再 1s 轮询；`MediaIslandView.teardown()` 的 `onBigPanelClosed` 统一收 App 小面板/登记表 `SMALL_ROW`/`INJECT_PANEL`/宿主小面板。这样不会出现“通话刚结束、大面板还在右出，小面板先被自己的计时收掉”。
- `MediaIslandView.teardown()` 顺序改为先 `onBigPanelClosed` 再 `onMediaLayoutChanged`，避免 17:56:49.650 的 `y=247 大高=0dp` 先把小面板挪到顶部、2ms 后才 hide 的闪动。
- `GEOM 宿主小面板` 日志补 `记录底` / `实底`，`GEOM 记录校验` 补 `可见底`，下一轮可直接核对三者是否同拍。

## dev-352（测352，未发布）— 统一回收：大面板收起连带收小面板/API 行/宿主面板，下载行进整组计时

- 17:16 日志：大面板到点只出现 `HIDE 大胶囊面板｜原因=hide keepMessage=false`，后面没有 `HIDE 小胶囊面板`；宿主小面板原来只靠 App `panelAction` 的 5 秒计时，单独到点没有统一的“大面板没了就一起收”入口。
- `DockBus` 新增 `onBigPanelClosed`；`MediaIslandView` 的最终 `teardown()` 在 `keepMessage=false` 时回调一次。`IslandOverlayService` 在这里统一：收 App 行面板、按 `RowWindowRegistry.dismissRoles(SMALL_ROW, INJECT_PANEL)` 清退登记表里的小胶囊、给宿主发 `panelHide`、撤掉 `hostPanelOwner` 的 panelAction，并记 `HIDE 小胶囊面板｜大面板收起，统一连带收小面板`。
- `RowWindowRegistry` 新增 `dismissRoles(roles)`：先摘登记再 dismiss，专门给“大面板收起”这种整组清退用，避免某一扇窗没接住 hide 就留在屏上；仍保留各窗自己的动画/模糊收尾。
- `resumeSharedTimerForHost()` 的 `panelAction` 不再在常驻通话时把这次到点直接吞掉：`requestHostPanelHide()` 每秒回看，`holdsAutoCollapse()` 释放后补发 `panelHide`；大面板收起/新面板显示时会取消重试，避免收错新面板。
- 下载行不再自己 `handler.postDelayed`：`armDownloadTimer()` 改走 `CapsuleCountdown.showDownload()`，`disarmDownloadTimer()` 走 `hideDownload()`；`CapsuleCountdown.fire()` 同时摘 `downloadAction`，下载/消息/音乐/面板共用同一条 deadline，后到消息重置整组时下载不会按自己出现时刻先收。
- `MediaIslandView.hide()` 整块收起时补 `CapsuleCountdown.hideDownload(this)`：下载内容可以留存等下次挂回，但它的整组 action 必须当场摘掉，不能留到下一块面板再回调。
- 回收日志新增 `SCHED 下载行｜排整组回收 ...（与消息/音乐/面板同 deadline）`、`HIDE 小胶囊面板｜大面板收起，统一连带收小面板`、`HIDE 宿主小面板｜统一收起 reason=...`，便于下一轮日志直接验证。

## dev-351（测351，未发布）— 小面板几何不抢跑：入场按目标行高、收起按实测底边

- 17:16:52 日志：`宿主小面板 y=429 大高=58dp 底=0`，28ms 后才变 `y=604 大高=122dp 底=582`；小面板先贴在旧高度上，再被顶下去。
- 17:16:54 日志：下载行上滑收走后 `y=428 底=406`，但 `实测底=582`，消息行随后才从 423 重排到 247；小面板先上跳 176px，再等行补位。
- `MediaIslandView.visibleHeightDp()`：收批/入场阶段返回 `max(DockBus 旧高度, panelHeightDp 当前真实行高)`，宿主第一次拿到的就是 122dp，不是上一块的 58dp。
- `IslandOverlayService.hostPanelY()`：App 大面板底边取 `max(CarrierState.appBigBottom, DockBus.liveBigBottomPx)`；carrier 先报目标、窗口还没收上去时，不让小面板提前上跳。
- 不改左入/右出参数：大胶囊 0/90/180/270、小面板 N*90 接续、右出 0/40ms 级联都保持。

## dev-350（测350，未发布）— 常驻通话时宿主面板不再被 panelHide / 补 panelShow lead 日志

- 17:12:26 日志：`TIMER 整组｜常驻行仍在，跳过宿主整组收` 已经生效，但 14ms 后仍出现 `HOST/INJECT_PANEL 收起`，250ms 后才回到 `在屏`。
- 根因不在 `fireRelay`，而在 App 进程 `resumeSharedTimerForHost()` 注册的 `panelAction`：到点先无条件 `IslandBridge.panelHide(this)`，把宿主小面板收掉，之后几何/数据刷新又把它重新推回来。
- 现在 `panelAction` 先查 `BigCapsulePanelHost.peek().holdsAutoCollapse()`；通话常驻时只记 `TIMER 宿主小面板｜常驻行仍在，跳过宿主 panelHide`，不发 `panelHide`。
- 新增 App 侧 `ENTRY 宿主小面板｜panelShow lead=... rows=...` 日志：宿主进程的 `ENTRY 宿主小面板` 不一定回传，先在 App 日志确认 panelShow 带过去的接力值。
- 保留 dev349 的收批补记颗数；大胶囊左入 0/90/180/270、小面板 360/450/540/630 的口径不变。

## dev-349（测349，未发布）— 收批期间补记后到的行，4大4小才真正接在 360ms

- 17:03 日志：`EntryQueue 大胶囊起跑 rows=4 面板接=360ms` 已经对了，但 `宿主小面板` 仍在 05.485 画出，实际小面板行还是按固定 90ms 起跑。
- 根因：4 大是陆续 show 的，最早 `scheduleEnterStart()` 只看到音乐 1 行，`beginBatch(1)` 把收批颗数冻在 1；后面通话/下载/消息接进来只重排了窗口，没有把颗数补进队列。小面板 `panelShow` 在这个空档发出，`panelLeadMs()` 仍是 1*90=90ms。
- `EntryQueue` 新增 `planRows(rowCount)`：收批中（queued）只增不减地补颗数；`MediaIslandView.reconcileSplitSlots()` 每次对账先按拆窗数/可见行数/常驻行规则把真实行数补进队列。
- 这样最早 beginBatch(1) 之后，通话/下载/消息陆续到达会把 1→2→3→4，小面板无论在大胶囊起跑前还是起跑后发出 panelShow，都能拿到 4*90=360ms 的接力点。
- 保留 dev348 的 `ENTRY 宿主小面板｜逐行左入` 日志，便于确认实际 lead。

## dev-348（测348，未发布）— 4大4小接续：小面板第一条接在第 N*90，不再抢跑

- 16:54 日志：大胶囊四行按 0/90/180/270ms 起跑，但 `宿主小面板` 在 53.122 就画出，小面板行只按固定 90ms 起跑，第一行比大胶囊第 2 行还早，整体看起来是「4大4小同时出现」。
- 根因：`EntryQueue.beginBatch()` 起跑前把 `rows` 清成 0，而小面板 `panelShow` 往往早于 `EntryQueue.start` 几毫秒，`hostPanelLeadMs()` 拿到 0，`InboxPanelView` 退回固定 `CASCADE_LEAD_MS=90ms`。
- 现在 `beginBatch(rowCount)` 在收批时就记下这一批颗数（拆窗数/可见行数/常驻行规则取最大）；`panelLeadMs()` 在 queued 阶段以当前时刻为基准返回完整 `N*90ms`；`hostPanelLeadMs()` 收批中也读队列。这样大胶囊第 4 颗 270ms 起跑后，小面板第一行接在 360ms，后续 450/540/630ms，自上而下依次左入。
- `InboxPanelView.animateRowsInFromLeft()` 增加 `ENTRY 宿主小面板｜逐行左入 lead=... 行=... 间隔=90ms` 日志，方便对照。
- 保留 dev347 的「常驻通话时跳过宿主整组收」和 carrier 整块高度。

## dev-347（测347，未发布）— 常驻通话时宿主面板不提前收 / carrier 按全拆窗整块高度

- 16:46:45 日志：`TIMER 整组到点通知宿主一起收` 后宿主小面板立刻 `收起`，但 App 大面板还有通话+音乐，45.381 才 `PAUSE 常驻行=通话，整块不收`。现在 `CapsuleCountdown.fireRelay` 先问 `BigCapsulePanelHost.peek().holdsAutoCollapse()`；通话常驻时只在本进程收消息/下载行，不再通知宿主把面板带走。
- `MediaIslandView.carrierFrame()` 高度改为 `max(p.height, dp(panelHeightDp()))`：全拆窗时主窗高度会收成 0，以前 carrier 只报主窗高度，宿主会收到 `APP 收起 @(100,247)`；现在按整块面板（含拆窗行）报真实底边。
- 保留测346 的「4大→4小接续」测试键；同拍测试仍可用。
- 版本日志 `BUILD 版本｜测347 / dev-347 / vc347`。

## dev-346（测346，未发布）— 新增“4大→4小接续”满载时序

- 测试台新增「4大→4小接续」按钮，对应 `kind=burst_seq`：先让音乐 / 通话 / 下载 / 消息四行大面板起跑，1600ms 后再 seed 4 个应用、16 条联系人行并打开小面板。
- 原「4大+4小同拍」保留，仍用 `kind=burst`，用于对照同拍起跑。
- 接续模式的小面板仍走 `showAppPanelPreferred()`，几何仍读 App 大面板 carrier；音频/通话/下载/消息大面板逻辑不变。
- 版本日志 `BUILD 版本｜测346 / dev-346 / vc346`。

## dev-345（测345，未发布）— 测试台“清空数据”真正收窗

- 测试台“清空数据”以前只 `clearSeed` + `stopMusic` + 清下载，通话、大面板、宿主小面板、App 行面板都还在，于是截图里出现“测试数据已清空”但屏上仍挂着旧胶囊/旧行。
- 新增 `ACTION_TEST_CAPSULE kind=clear` 分支：取消测试通话挂断计时、`CapsuleTest.clearSeed`、`stopMusic`、`big.dismissAll()`、收 App 本地旧岛、收宿主大胶囊、收宿主小面板、收 App 行面板，并同步角标。
- 面板收起走各自的 `hide/dismissAll`，不直接摘窗，仍然保留动画收尾和统一登记表注销。
- 版本日志 `BUILD 版本｜测345 / dev-345 / vc345`。

## dev-344（测344，未发布）— 零尺寸 carrier 不再当作真底边

- 复现：16:19:25 日志出现 `宿主小面板｜补对齐｜y=269 大高=250dp 底=934`，但 App 大面板 carrier 是 `@(100,247)`，即高度还是 0、底边被算成 247，宿主小面板因此贴到了大胶囊顶部。
- `MediaIslandView.publishCarrierState()` 现在只在 `width > 0 && height > 0` 时发布 `visible=true`；建窗第一拍仍保持收起/零帧，不再发“在屏但零高”的假矩形。
- `CarrierState.findBig()` 也只接受有宽高的快照，App/宿主两边的 `*BigBottom()` 不会再把 y 当成底边。
- 单条统一大面板、拆窗注销、左入右出等口径不变。
- 版本日志 `BUILD 版本｜测344 / dev-344 / vc344`。

## dev-343（测343，未发布）— 拆窗注销登记表，停掉孤儿窗刷屏

- `CapsuleRowWindow.dismiss()` 真正撤窗后补 `RowWindowRegistry.unregister(this)`；`finishPendingDismiss()` 同样注销。以前只 `dialog.dismiss()`、不注销，旧拆窗实例永远留在登记表里，每次 `reconcileSplitSlots()` 都被当成孤儿重新“拆”一遍，所以日志里同一条 `REG 清退孤儿窗` 会按 36s/21s/15s/6s 一轮轮刷，`oldestAgeMs` 也一直虚高。
- 这样孤儿窗第一次被清退就真的从表里消失；`splitWins` 只反映当前槽位，不再被历史实例污染。
- `CarrierState` 的 0x0 修复继续保留：App 大面板建窗后发布真实矩形，宿主小面板按真实底边贴。
- 版本日志 `BUILD 版本｜测343 / dev-343 / vc343`。

## dev-342（测342，未发布）— 修正 App 大面板 carrier 0x0

- 修 `MediaIslandView.show()` 的发布时序：`publishCarrierState()` 原来在 `params = p` 之前调用，`carrierFrame()` 因 `params == null` 返回 0x0，宿主一直收到「APP/BIG_PANEL/APP_API 大面板 收起 @(0,0) 0x0」。现在 `params`/`root` 都落好后再发布，第一帧就是真实矩形。
- `syncWindowHeight()` 在高度落定/高度动画结束时补发 carrier：面板加行、拆窗、收起后，宿主小面板能按新底边重新贴，不再只认建窗那一次的假 0。
- 单条消息并统一大面板的路由保持不变：App 大面板优先，宿主 2038 只在 API 失败时兜底。
- 版本日志 `BUILD 版本｜测342 / dev-342 / vc342`。

## dev-341（测341，未发布）— 单条新消息并入统一大面板

- 单条消息不再特例走宿主 2038：`showMessageOnHostFirst()` 改为先走 App 大面板（`MediaIslandView`，单条就是一块只有一行的面板）。只有 App API 建窗失败才回落宿主广播；宿主回执超时再走旧岛窗。单条和音乐/多行现在共用同一套 `CapsuleEntry`、`CapsuleLayoutArbiter`、`CapsuleCountdown`，入场仍是左入、退场仍是右出/入花。
- 统一大面板起来后，如果宿主还挂着一枚旧单条胶囊，App 发 `ACTION_HIDE_CAPSULE` 只收宿主胶囊，**不连宿主小面板一起收**；新增 `IslandSystemUiHost.hideCapsuleOnly()` 和对应广播。
- `CarrierState` 增加 `appBigBottom()` / `appBigWidth()`。App 的 `hostPanelY()` / `hostPanelWidth()` 先贴 App 大面板真实底边和宽度，没有再回退宿主大胶囊；宿主 `HostInboxPanel.resolveY/updateGeometry/followHostCapsule` 也优先读宿主自己的胶囊，宿主无窗时读 App 大面板的 carrier，而不是继续用 dp 猜。
- 宿主收到 App `BIG_PANEL/APP_API` carrier 后调用 `IslandSystemUiHost.syncHostPanelGeometry()`，小面板跟着单条大面板换位；App 收到自己的 carrier 后也会重新调度 `AppRowPanel` 几何。
- 测试台承载文案改为「统一大面板（单条也走同一块），失败回落宿主/旧岛窗」；单条测试不再因为宿主可用就被反向路由成宿主 2038。
- 边界：App API 失败时仍保留宿主 2038 兜底；状态栏注入层仍没有独立窗口矩形；`RowWindowRegistry` 仍是各进程内表，跨进程只同步 carrier 快照。
- 版本日志 `BUILD 版本｜测341 / dev-341 / vc341`。

## dev-340（测340，未发布）— 跨进程 carrier state + 宿主几何接管

- 新增 `CarrierState` / `CarrierSnapshot`：App 与 SystemUI 用 `ACTION_CARRIER_STATE` 同步“谁在屏、实际矩形多少”。按 `role/kind/owner/tag` 分槽保存，不再一进程只有一个 last 值；宿主大胶囊和宿主小面板可以同时存在。
- `IslandBridge` 增加 carrier state 的 action 和 11 个 extras；App 的 `IslandOverlayService`、宿主的 `DynamicIslandHook` 都注册接收，日志落 `CARRIER 跨进程承载 ...`。
- 宿主 `IslandView.show/cleanup/enterFlowerMode` 发布 `BIG_PANEL/HOST_WINDOW` 的真实 `x/y/w/h`；`StatusBarIsland` 发布 `STATUSBAR_INJECTION`；`MediaIslandView` 发布 `BIG_PANEL/APP_API`；`HostInboxPanel` 发布 `INJECT_PANEL/HOST_PANEL` 的矩形。
- 宿主几何接管：`HostInboxPanel.resolveY/updateGeometry` 先读 `IslandSystemUiHost.capsuleBottomPx()` / `capsuleWidthPx()`，App 传来的 `yPx` 只做宿主无窗/花态时的兜底；`IslandView` 换位/高度或宿主大胶囊 show 成功后，`HostInboxPanel.followHostCapsule()` 让面板按真实底边跟过去。
- App 侧 `hostPanelY()` / `hostPanelWidth()` 优先使用 `CarrierState.hostBigBottom()/hostBigWidth()`；`SWEEP 窗清点` 追加 `跨进程[app=[...] host=[...]]`，可以直接看到两边承载。
- 边界：这不是把 `RowWindowRegistry` 合成一张全局表；登记表仍是各进程内表，跨进程只同步 carrier 快照。宿主注入层没有窗口时只报 `STATUSBAR_INJECTION`，几何仍以宿主窗口态为准。
- 版本日志 `BUILD 版本｜测340 / dev-340 / vc340`。

## dev-339（测339，未发布）— 单条大胶囊单独出现不再“闪一下”

- 宿主 `IslandView` 新窗在 `addView` 时先 `alpha=0`，`show()` 里先整窗搬到左侧屏外再落尺寸；以前 `addView` 的 44dp 默认圆会在落点亮一帧，再开始动画，看起来就是“先闪一下才有胶囊”。
- 单条宿主大胶囊入场不再从圆心“涨”出来：改用和 App `MediaIslandView` 同一条 `CapsuleAnimator.bulletIn`（`CapsuleSwipe.ENTER_MS=320ms`、同一条 alpha 曲线、同样从 `targetX - screenWidth` 起跑）。方向仍是左入，不改右入。
- 到点收起不再走 `hide(animateCollapse=false)`：`CapsuleCountdown.closeVisible` 改成带动画收起，5 秒到点不会瞬间摘窗/瞬间入花；退出方向仍按现有右出/入花口径。
- 位置页预览仍保留原来的圆形展开，不受单条消息这条改动影响。
- 边界：这只统一了宿主单条胶囊的入场/退场表现，单条仍是宿主 2038 承载；App/SystemUI 两张登记表还没有跨进程合并。
- 版本日志 `BUILD 版本｜测339 / dev-339 / vc340`。

## dev-338（测338，未发布）— 全面统一管理第一轮：承载登记与路由收口

- `RowWindowRegistry` 从“只记小面板的两套行窗”扩成带角色/承载类型的登记表：`BIG_PANEL` / `BIG_ROW` / `SMALL_ROW` / `INJECT_PANEL`，类型区分 `APP_API` / `APP_LEGACY` / `HOST_WINDOW` / `STATUSBAR_INJECTION` / `HOST_PANEL` / `APP_PANEL`。登记表仍然只记不杀，清退各窗自己收尾。
- 补登记：`CapsuleRowWindow`（大胶囊四行拆窗，之前只有 unregister、没有 register，`orphansOf("大胶囊")` 一直空跑）、`MediaIslandView` 大面板根窗、`StatusBarIsland` 注入层、`IslandView` 宿主/本地旧窗、`InboxPanelView` 的 Dialog 与 `wm.addView` 两种建窗路径。
- `IslandView` 统一登记后，入花态/把花交给注入层时主动注销大面板身份，避免“花已经开着，登记表还显示一枚大面板”。
- 新增 `CapsuleRouter`：先收口“App 大面板已经开着”这一条事实。消息入口和 `showMessageOnHostFirst()` 都先问它；命中就追加到现有大面板，不再另开宿主 2038。宿主可用判断也收到 `CapsuleRouter.hostAvailable()`，服务里几处重复条件不再各写一份。
- 效果：15:13 日志里“大面板开着、新消息仍 host_window 2038”的顺序问题，本轮代码已改为同面板追加；单条无面板仍走宿主，4 条大胶囊仍走 App API，小面板承载顺序不变。
- 边界：登记表仍是进程内表，App 与 SystemUI 各一份；本轮先把每个进程内的账对平，跨进程汇总和宿主几何/入场队列还没并进来。不是“所有窗口已由一个对象统一开关”。
- 版本日志 `BUILD 版本｜测338 / dev-338 / vc340`。

## dev-337（测337，未发布）— 大胶囊底板统一，宿主单条不再写死黑板

- 新增 `GlassStyle.capsulePlate()`：宿主 `IslandView`、App 本地旧窗共用同一块底板，不再让渲染器各自写死 `#0A0A0C`。
- `IslandView` 去掉 `GradientDrawable` 实心黑板：底盘改由 `GlassStyle` 提供，有磨砂开关与快照时走 `GlassPillDrawable`，没有快照时只留薄着色 + 高光，不再是一块 100% 不透明黑。
- `IslandView` 标题/副标题颜色接 `GlassStyle.textColor()` / `subTextColor()`，浅色底自动换深字。
- 日志不再把宿主那扇窗叫 `IslandView(旧)`：改为 `宿主岛窗`；App 旧兜底改为 `本地旧窗`，避免把主路径误认成兜底。
- 花朵底板不再写死黑色（进入花态时本来就置空）。
- 行为与承载顺序不变：单条消息仍走宿主 2038 窗口，4 条大胶囊仍走 App API，小面板仍走宿主 UI 注入。

## dev-336（测336，未发布）— 回执带上“宿主到底用哪条画法”

- `IslandSystemUiHost` 新增 `lastDrawPath` / `lastDrawWindowType`：成功画出来时记 `host_window`（宿主 `IslandView(systemWindow=true)`，20xx 系统窗口）或 `statusbar_injection`（`StatusBarIsland`，9999 注入层）；失败记 `none`，游戏抑制记 `suppressed`。
- `IslandBridge.hostShowAck()` 增加 `drawPath` / `drawWindowType` 两个 extra；`DynamicIslandHook.dispatchToHost()` 在回执时带上。
- App 侧 `HOST_SHOW_ACK` 日志改为 `宿主已画出，停止回落 seq=N 画法=host_window type=2041`，以后不用再猜是宿主窗口还是状态栏注入。
- 不改承载优先级，只补诊断字段。
- 版本日志 `BUILD 版本｜测336 / dev-336 / vc340`。

## dev-335（测335，未发布）— 小面板宿主优先，Flyme 禁旧岛窗兜底

- 小面板入口改为统一 `showAppPanelPreferred()`：UI 注入（宿主 `HostInboxPanel`）优先；宿主 ACK 没画出来先落公开 API（`AppRowPanel`），API 也失败才用 App 整块面板。点花、测试台单层、满载、撤回后重开都走这一条。
- 大胶囊回落链保持 UI 注入 → API；宿主 1200ms 没回执就落 API。API 首次建窗失败会 `BigCapsulePanelHost.reset()` 重建实例再试一次，避免一次失败直接掉到旧岛窗。
- `showMessageOnly()` 遇到 `docked` 但主窗为空时不再直接返回失败，强制重建窗口；这条是单条消息偶尔落旧窗的一个来源。
- 旧岛窗兜底只在非 Flyme 机型保留：`showMessage()`、`renderLocal()`、面板下方旧窗全部加 `RomCompat.isFlyme` 闸门。Flyme 上宿主心跳 ACK 会把旧窗 `dismissQuietly`，这就是“实心胶囊一闪而过”的来源；现在不再让它上屏。
- 宿主应用面板新开一层改用 `showPanelFresh` 重排 5s；`app_rows` 在收到消息后 2s 就被 `TIMER closeVisible` 收掉，是因为继承了上一条消息大胶囊的倒计时，不是面板自身计时。
- 满载测试的 4 条大胶囊仍走 API（宿主只有一颗大胶囊，画不了四行），4 条小胶囊改走宿主优先；单条大胶囊走 UI 注入 → API。
- 版本日志 `BUILD 版本｜测335 / dev-335 / vc340`。

## dev-334（测334，未发布）— 测试台两条断链：下载清不掉、消息测试 API 优先

- 下载行超时默认 `keep=true`（内容留存），面板再展开会 `restoreDownloadIfPending()` 挂回；真实下载靠完成/取消/通知消失的 `keep=false` 结束，但测试台下的是假下载，没有这些事件，所以会一直留存。
- 新增 `MediaIslandView.clearTestDownload()`：只清 key 前缀 `test-dl-` 的测试下载，真实下载不动；`hideDownload(keep=false)` 同时清 `downloadKey` / `downloadOpenAction` / `downloadCancelAction`，避免残留动作。
- 测试台新增「收掉下载」按钮；顶栏「清空数据」也会顺手清测试下载。
- 问题：`testBigMessage()` 直接调 `BigCapsulePanelHost.showMessage()`，失败才调 `showLatestMessageForFlower()`；UI 注入可用时，这条测试反而变成 API 优先、宿主兜底。
- 修复：测试台先判断宿主注入，可用就 `showMessageOnHostFirst()`；没有宿主才 API，API 失败再旧岛窗。和正常通知、点花、面板展开共用同一条链。
- 版本日志 `BUILD 版本｜测334 / dev-334 / vc340`。

## dev-333（测333，未发布）— 取消开关，回落链固定一套

- 设置页删除「大 / 小胶囊走公开 API」开关，改为静态说明；`capsulesUseApi()` 固定返回 true，不再读写旧 SP 键，也不再做迁移。
- 删除旧岛窗开关 `legacyIsland()` 与 `KEY_LEGACY_ISLAND`，旧 `IslandView` 固定作为最后一级兜底，不再出现「没有 API 也没有宿主就直接没有胶囊」。
- 回落链统一为：UI 注入（宿主 `StatusBarIsland`）→ 公开 API（`BigCapsulePanelHost` / 行窗）→ 旧岛窗自绘。三条入口（无面板新消息、点花、面板展开）共用 `showMessageOnHostFirst()`，宿主 1200ms 不回执才往下落。
- 点花路径和 `renderLocal()` 的旧岛窗闸门一并移除；`showBigMessage()` 里「开关关闭」死分支删掉。
- 测试台文案改为「公开 API 面板（App 自绘，固定启用）」「旧岛窗：最终兜底（固定）」。
- 版本日志 `BUILD 版本｜测333 / dev-333 / vc340`。

## dev-332（测332，未发布）— 宿主回执等待 500→1200ms，消掉旧岛窗闪一下

- 14:22 日志：seq=6 在 500ms 到点时没回执，落 API 时又发现公开 API 开关关闭，于是画旧岛窗；19ms 后宿主迟到回执/ACK 又把旧窗撤掉，形成一闪。
- 宿主正常回执 60ms 左右，500ms 对偶发慢一拍太紧；等待上限改 1200ms，迟到场景不再先画旧窗。
- API 开关关闭时，宿主失败后的最后一级仍是旧岛窗；要 API 兜底需在设置里打开「大 / 小胶囊走公开 API」。
- 版本日志 `BUILD 版本｜测332 / dev-332 / vc340`。

## dev-331（测331，未发布）— 宿主优先时面板同步新行与角标

- 面板展开、消息交宿主前，先把 App 侧面板行刷一遍（`showAppLayer` / `showContactLayer`），角标同步 `IslandInbox.size`；避免「宿主胶囊有了，面板还是旧三行」。
- `showToHost` 新增 `badge`，宿主 `IslandSystemUiHost.show` 用它设花/胶囊角标，不再拿宿主自己那份 `IslandInbox` 的数量（宿主只收到过其中几条）。
- 宿主失败落 API 时只补面板让位，不重复刷行，避免新增行动画播两遍。
- 版本日志 `BUILD 版本｜测331 / dev-331 / vc340`。

## dev-330（测330，未发布）— 消息回落顺序：UI 注入 → API → 旧岛窗

- 宿主注入可用时，新消息先交 `StatusBarIsland`（UI 注入）；宿主 500ms 没回 `HOST_SHOW_ACK` 才落 API 大面板，API 也失败才画旧 `IslandView`。
- 新增 `ACTION_HOST_SHOW_ACK` + `EXTRA_HOST_SHOW_SEQ`：宿主只有真的把消息画出来才回执；`dispatchToHost` 不再无条件 ack 当成成功。
- 无面板新消息、点花、面板展开三条入口都按这个顺序；面板展开时宿主失败落 API 后会重新让位（`p.reposition()` / `rowPanel` 几何）。
- 保留 `CapsuleCountdown` 共享计时；宿主/旧岛窗仍不参与 App 的布局仲裁、窗口登记、入场队列（单窗承载）。
- 版本日志 `BUILD 版本｜测330 / dev-330 / vc340`。

## 1.04.01 / vc340（正式版）— 拆窗统一管理收口

- 从 1.03.69（337）起的累积更新，dev-241～dev-329 全部并入；主线是把拆窗后的布局仲裁、窗口登记、入场队列收进同一套管理。
- 大胶囊：四行一行一窗、各行独立磨砂；入场 320ms / 行间 90ms 自上而下，退场 230ms / 40ms 自下而上；手势一律淡出不右出，右出只留给整组自动收起。
- 撤回胶囊：默认开、独立 3 秒、清空与单条左右划都弹、原地淡入淡出。
- 字号：行标题（含注入面板）统一 16sp。
- 注入侧：小面板接入窗口登记与入场 lead；花看门狗认宿主回执，不再每 2.5 秒重复落位。
- 计时：四套共用一个 5000ms；通话常驻不自动收。
- 完整说明见 `docs/release-notes-1.04.01.md`；正式包「气泡胶囊 1.04.01.apk」，versionCode 340。

## dev-329（测329，未发布）— 花看门狗认宿主回执，注入时不再每 2.5 秒重复落位

- 10:53 日志：`RESTOR 花看门狗｜应有花但屏上没有，重新落位` 每 2.5 秒一条，角标 16、花其实由宿主画着（音乐=false，`want` 来自 musicLive）。
- 原因：看门狗只认 App 侧三样（`DockBus.hasOwnWindow` / `islandOwnsFlower` / `island.showsFlower`）；注入后花在 SystemUI 进程，这三样全 false，永远判「屏上没有」。
- 修法：`onScreen` 并入 `IslandPrefs.hostFlowerVisible(this)`（宿主开/收花都会回 `ACTION_HOST_FLOWER_STATE`，`hostInjected` 时有效）。
- 版本日志 `BUILD 版本｜测329 / dev-329 / vc337`。

## dev-328（测328，未发布）— 撤回胶囊改原地淡入淡出，不再右出

- 入场：`showUndo` 末尾 `fadeInUndo()`，root alpha 0→1、230ms，不左入、不位移；重开撤回层（复用旧窗）同样走这条。
- 退场：`hide()` 里 `undoMode` 单独分支 → `fadeOutUndo()`，原地 alpha→0 后再 `hideNow()`，不再走小面板的 `animateRowsOutToRight`。
- `hideNow` / `cancelHideAnimation` 会取消 `undoFadeAnimator` 并复位 `undoMode`，避免动画回调打到已摘的窗上。
- 版本日志 `BUILD 版本｜测328 / dev-328 / vc337`。

## dev-327（测327，未发布）— 注入面板接入 EntryQueue lead：跨进程同一个起跑点

- 之前注入面板在 SystemUI 进程里读自己那份 `EntryQueue`，永远 `running=false`，`panelLeadMs()` 恒 0，级联固定 90ms；大胶囊 4 颗时应等 360ms，实际早飞 270ms。
- `panelShow` 新增 `leadMs` extra；`showAppLayerOnHost` / `showContactLayerOnHost` 用 `hostPanelLeadMs()`（`EntryQueue.running` 时取 `panelLeadMs()`）算好带过去。
- 宿主 `HostInboxPanel` 收到后 `setHostEntryLead(leadMs)`；`InboxPanelView.animateRowsInFromLeft` 的优先级改为「宿主带过来的 lead > 本进程 EntryQueue > 固定 90ms」，用完即清，面板刷新不会复用旧值。
- 诊断日志 `HOSTENTRY 面板级联 lead=… 宿主带=… 行=…`。
- 版本日志 `BUILD 版本｜测327 / dev-327 / vc337`。

## dev-326（测326，未发布）— 注入面板标题也 16sp；复核注入侧撤回三条路径

- `HostInboxPanel` 复用的就是 `InboxPanelView`，而它的 `titleText` / `twoLineTexts` 标题还写死 15sp；改为读 `RowMetrics.TITLE_SP`（16sp），注入后的宿主面板与未注入的 API 面板字号终于同档。
- 复核注入侧撤回：宿主单行删除走 `del_app` / `del_contact` → `showHostUndo`（受「撤回胶囊」开关控制）→ `InboxPanelView.showUndo`，与 App 路径共用同一个 3 秒保护期；清空走 `clearAllMessages` 的 `hostPanelActive` 分支，先 `panelHide` 再决定是否建撤回窗，没有第二条实现。
- 版本日志 `BUILD 版本｜测326 / dev-326 / vc337`。

## dev-325（测325，未发布）— 撤回胶囊加开关；单条左右划也给撤回

- 新设置项「撤回胶囊」（`undo_capsule`，默认开）：关掉后清空/划掉即最终，不再建撤回窗；清空、宿主单行删除、API 单行删除三条路径都受同一个开关控制。
- 单条/单组左右划删除（API 小面板的应用行、联系人行）现在也会弹撤回胶囊：删除前留快照，260ms 后（等被划行的退场跑完）在屏幕正中露 `已移除 N 条消息 / 点这里撤回`，占原面板窗，3 秒独立计时。
- 点撤回走既有 `undoClearAll`：把快照 `restoreAll` 回去、重开当前层（应用层/联系人层），角标和花一起回来；连续划多行只保留最后一次快照，不叠一排撤回胶囊。
- 版本日志 `BUILD 版本｜测325 / dev-325 / vc337`。

## dev-324（测324，未发布）— 撤掉导航槽位：导航走实况，自绘行永远不显示

- 澄清后的口径：导航由 `LiveNavCapsule` 推给 Flyme 系统实况胶囊，自绘大胶囊不画导航行；`MediaIslandView.showNav()` 本来就是空实现（直接 return false），未注入时连实况都没有。
- 所以 dev-323 加的第五个导航 `SplitSlot` 永远建不了窗：已整体回退（槽位、`panelRows`、`visibleRowList`、`hideNav` 的拆窗分支），避免 `panelRows` 里留一条恒假的判断、几何按 5 行算。
- dev-323 的另外两项保留：撤回胶囊保护期独立 3 秒；`Preset` 行标题统一 16sp。
- 版本日志 `BUILD 版本｜测324 / dev-324 / vc337`。

## dev-323（测323，未发布）— 撤回单独 3 秒、导航补拆窗槽位、Preset 标题统一 16sp

- 撤回胶囊保护期从 5000+800ms 宽限改成独立 3 秒：`guardMs=3000`，`undoGuardUntil` 不再额外 +800，到点照旧走「撤回超时」；它仍然不参与整组倒计时（`detachPanelForUndo`）。
- 导航行补上 `SplitSlot`（第五槽，竖排最后）：`buildSplitOrder`/`panelRows`/`visibleRowList` 都纳入 `navRow`，以前它只在单窗顺序里，没有槽位就会和上一行同 y 叠住。上滑/横滑走 `leaveSplitRow` 原地淡出后 `hideNav`，不右出。
- `hideNav` 适配拆窗：已在拆窗里的行不再跑二次 `flyExtraRowOut`（避免多等 230ms 才摘窗），收完 `detachSlot`；「是否整块收」从 `visibleRowList()` 改成 `panelRows()`，其余行全拆走时不会再误收整块。
- `RowMetrics.TITLE_SP` 15→16，`Preset.PANEL` 与 `Preset.CAPSULE` 两档标题统一 16sp（副标题不变）。
- 版本日志 `BUILD 版本｜测323 / dev-323 / vc337`。

## dev-322（测322，未发布）— 淡出后被并入的僵尸退场，当场收尾

- 10:10 日志复现：下载行 00.689 超时右出 → 00.747 手指横滑释放，`leaveSplitRow` 的淡出把 `exitRight` 的 animator 顶掉，第一条 onEnd 不再回来 → 00.984 第二次请求只能「并入当前退场 队列=1」，行钉在屏上（04.226 还能摸到），直到 04.616 第三次划才 `僵尸退场 age=3927ms` 强制收尾，并打出两条重复的「收起完成」。
- 修法一：并入前先看窗的真实透明度（`splitWinOf(row)?.alphaNow()`），已经 ≤0.02 视为「淡出完成、动画没了」，当场跑收尾回调 + 摘窗，不再并队列。
- 修法二：真要并入时挂一条 `EXIT_MS+650ms` 兜底，到点还在 in-flight 就强制收尾（只跑回调、不重启动画），日志 `僵尸退场（并入后超时）`。
- 手势侧行为不变：上滑/横滑仍是原地淡出，只有整组自动收起才右出。

## dev-321（测321，未发布）— 第三步收口：注入面板与小面板都改问队列

- 10:04 日志验收：`ENTRY 队列｜EntryQueue｜大胶囊起跑 rows=4 面板接=360ms 等待=4`，随后小面板 `第1行 起跑=360ms`，与大胶囊 0/90/180/270 接得上，第三步第一块生效。
- `InboxPanelView` 的入场 lead 从「读一次性 `DockBus.panelEntryDelayMs`」改为 `EntryQueue.panelLeadMs()`（>0 用它，否则退回固定 90ms），不再靠谁先写字段。
- `AppRowPanel.enterIn` 的「等大胶囊」判据从 `DockBus.bigCapsuleEnterQueued && !bigCapsuleEntering` 改为 `EntryQueue.queued && !EntryQueue.running`，与小面板/注入面板共用同一状态。
- 入场三处（CapsuleEntry 时间轴、小面板行窗、注入面板 cascade）现在读的是同一份「第几颗、几时起跑」。

## dev-320（测320，未发布）— 第三步开工：入场队列 EntryQueue

- 新增 `EntryQueue`：全 App 只此一本「第几颗、什么时候起跑」的账。`beginBatch()`（收批开始）→ `start(N)`（主窗真起跑，记时刻 + 颗数）→ `stop()`；对外只有 `rowDelayMs(index)=index*90`、`panelLeadMs()=N*90-已过去`、`whenStarted(timeout, cb)`。
- 大胶囊起跑那一刻（`MediaIslandView` 里 `bigCapsuleEntering=true` 同一拍）调 `EntryQueue.start(N)`，`N` 仍是「已建好的拆窗数 / 可见行数」取大。
- `AppRowPanel.waitForBigThenEnter` 从「16ms 轮询 + 700ms 兜底」改成 `EntryQueue.whenStarted(700)` 一次性回调，不再每帧唤醒；等待逻辑与数值（第 N*90）不变。
- `DockBus.bigEnterLeadMs()` 改为直接问队列，三处不再各算一份「还差多少毫秒」。
- 队列起跑会打一条 `ENTRY 队列｜大胶囊起跑 rows=N 面板接=N*90ms 等待=K`，一眼能看出这一波几颗、谁在等。

## dev-319（测319，未发布）— 通话上滑只收行，不挂断

- 口径更新（12-07）：通话胶囊上滑 = 只收起通话行，**不挂断**，也不带走音乐/消息/下载。
- 拆窗通话槽 `up=true` 分支从「`callEndRequested=true; hide(keepMessage=false)`」改为「`hideCall("上滑收起")`」，和左右划走同一条收行路径。
- 副作用修正：以前上滑一下会把整块面板收掉（`hide keepMessage=false`），音乐/消息/下载跟着消失；现在其余行原地不动。

## dev-318（测318，未发布）— 第二步后半：登记表接管孤儿判定

- `RowWindowRegistry` 新增 `orphansOf(owner, alive) / ageMs / tagOf`。
- 大胶囊：`relayoutSplitWindows` 下发完槽位后对账一次——登记着「大胶囊」但槽位里已经没有、且活了超过 3s 的窗，判孤儿并拆，日志 `REG 清退孤儿窗｜tag=… 活得=…ms`。以前这类窗只能等下次整块收起才可能被带走。
- 小面板：`sweepOrphans` 空跑时比对 `登记数 vs liveWindows 数`，不一致报 `REG 对账不一致｜登记=N 活窗=M 明明[…]`；清退仍走原有孤儿判定，不改行为。
- 修 `GLASS 逐行区域失败，退回整窗｜窗还没量出尺寸`：`pumpRowRegions` 在 `closing/exiting` 或窗高≤1px 时直接返回，退场不再把 `regionFailed` 永久钉死（09:51:25 每次整组收都刷一条）。
- `GEOM 记录校验` 同一组数值只记一条（原来一次变更会打两条）。

## dev-317（测317，未发布）— 第二步开工：窗口登记表上线

- 第一步（布局仲裁）验收通过：09:42 日志里 `记录底` 已改成「按行数先行」——33.103 `行数=3 记录底=758 实测底=934`（记录先落到新位置，实测还在旧位置），33.221 实测追平；37.411 `记录底=582 实测底=758` → 37.532 两边都是 582。整段无 OVERLAP。
- 新增 `RowWindowRegistry`：全 App 一张表，建窗登记、拆窗注销，记 owner/tag/出生时间，提供 `summary()`（`大胶囊=4 小面板=4 注入=1`）、`oldestAgeMs()`、`dismissAll()`。
- 接入三套清单：`CapsuleRowWindow.show/dismiss/forceDismiss`、`AppRowPanel.RowWindow.add/dismiss`、`InboxPanelView` 的 Dialog 建/拆。只记不杀，清退仍走各自 dismiss（它们还要撤模糊、还原手势）。
- `SWEEP 窗清点` 行尾追加 `登记[大胶囊=N 小面板=N 注入=N] 最久=Nms`，一眼看出有没有收尾没回来的老窗。
- `IslandOverlayService.onDestroy` 兜底 `dismissAll()`，服务重启不再留透明壳。

## dev-316（测316，未发布）— 记录底边收敛到 syncWindowHeight + 日志自报版本

- 09:38 日志里 `记录底=934 实测底=582 / 大胶囊高=249dp`（下载行、通话行走后各一次）说明只修 `afterExtraRowChanged` 一条路不够：别的调用方（收起、重排、入场）仍会把实测值写回记录。
- 现在 `syncWindowHeight` 内部统一调 `syncBottomRecordByRows()`，记录底边只由「还活着的行数」决定；实测值只用于诊断对照，不再写进 `DockBus`。
- 新增 `GEOM 记录校验｜行数=N 记录底=… 实测底=… 记录高=…dp`，每拍可直接核对两者。
- 服务启动多打一条 `BUILD 版本｜测316 / dev-316 / vc337`：所有测包 versionCode 都是 337，靠这条区分装的是哪一版。

## dev-315（测315，未发布）— 重叠探针只报「停稳」的窗

- 09:36 日志里的 `OVERLAP 159px`（会话层切应用层时 旧行右出、新行左入）和 `27/38px`（补位滑动）都是动画中间态，不是静止重叠；探针把它们全报出来，真正的重叠会被淹。
- `AppRowPanel.RowWindow.update()` 上报前加静稳判定：入场/退场/补位三个动画器都为空、窗已回 x=0、alpha≥0.98、不在碎纸，才参与两两比对。
- 大胶囊侧同理：`relayoutSplitWindows` 下发顺序已按移动方向排序（dev-314），同一轮不会出现「先落进别人位置」的中间帧。

## dev-314（测314，未发布）— 重排下发按移动方向排序，消掉一帧交叠

- 09:32:41 满 6 行时探针报 `OVERLAP 小面板·微信 与 懒人听书 交叠=27px / 与 闲鱼 交叠=38px`——按槽位顺序写窗时，上面那颗先落进新槽，下面那颗还没让开，中间有一帧重叠。
- `relayoutSplitWindows` 下发前先判整体方向：下移（新行插在前面）从最下面那颗开始写，上移从最上面开始写；同一轮里不会再出现「先落进别人位置」的中间态。

## dev-313（测313，未发布）— 记录底边改按行数算，不再等实测

- 09:32 日志：`记录底=934 实测底=758` 在通话横滑后又出现一次（35.007），187ms 后被新消息进来时的那次 sync 才刷成 758；37.531 下载行走后又出现 `记录底=758 实测底=582`。
- 原因不是刷新顺序，而是口径：`syncWindowHeight` 与重排都拿「窗口实测」算底边，实测在行撤走后的头一两百毫秒仍是旧位置；测312 在重排里按 `splitOrder` 数槽，撤走的槽还没清掉，数出来仍是 4 行。
- 新增 `syncBottomRecordByRows()`：按 `panelRows()`（当前还活着的行数）直接算 `bigPanelBottomPx / bigPanelHeightDp`，在 `afterExtraRowChanged` 与重排末尾各调一次，行一撤记录值立刻跟着变，不等动画、不等实测。

## dev-312（测312，未发布）— 重排后即时刷新记录底边

- 09:29 日志确认布局仲裁生效：`槽位重排 423→247 / 599→423 / 775→599` 三条都不带「未生效」，也没有 `LAYOUT 补写放弃`；入场链 0/90/180/270 + 343/432/521/611 完整。
- 修 `GEOM 记录底=934 实测底=758`（差 176px = 一整行）：`afterExtraRowChanged` 是先 `syncWindowHeight()` 再 `relayoutSplitWindows()`，前者实测时行还没挪（消息还在 775），把 934 记下了，之后没人再刷。
- 现在 `relayoutSplitWindows` 下发完槽位后，按「剩余行数 × 行距」立刻重算 `DockBus.bigPanelBottomPx / bigPanelHeightDp`，记录值与实际一致，下一轮让位不会按 4 行算。

## dev-311（测311，未发布）— 布局仲裁第一步：落位写入/回读/补写收进一个入口

### 做了什么
新增 `CapsuleLayoutArbiter`：算坐标的仍归各自（大胶囊按槽位、小面板按 topY+slot），
但**写窗、回读、补写、放弃**统一走它，节奏只有一份：
- 差 ≤2px 视为到位，静默；
- 不对就写一遍，32ms 后复查，最多 3 轮；
- 3 轮还不对记 `LAYOUT 补写放弃 key→target(回读=…) 轮=3 耗时=…ms`；
- 每颗有令牌，窗关掉（`forget`）或目标变了，旧补写自动作废。

### 接线
- 大胶囊：`relayoutSplitWindows` 不再自己 `moveTo + 回读 + 二次校正整轮重排`，
  改成收集 `Item(槽位标签, 目标 y, apply=win.moveTo, read=win.yNow)` 交给仲裁器。
  `槽位重排 第N槽 x → y` 日志保留（只是不再带「未生效」后缀）。
- 小面板：复用行 `moveToAnimated` 落地后 `verifyLater`（190+60ms）；
  新建行入场跑完（320+80ms）也校验一次；关窗时 `forget`。
- `RowWindow.yNow()` 改成读窗口真实 attributes，不再读 `lp.y`
  （lp.y 是“希望值”，拿它当回读永远是对上的，等于没校验）。

### 效果预期
08:49 那种 `423 → 247（回读=423 未生效）` 之后应该出现
`LAYOUT …` 的补写（成功不刷日志，失败才有 `补写放弃`），
或者干脆不再出现「未生效」——写进去就到位了。

### 还没做（第 2、3 步）
窗口登记（registry）、入场队列。布局这层先只统一「写入策略」，
y 的归属仍然是两个 owner 各算各的。

## dev-310（测310，未发布）— 槽位重排加二次校正（治 423 → 247 未生效）

### 08:49 日志复现了
`STACK 音乐行独立窗｜槽位重排 第0槽 423 → 247（回读=423 未生效）`
之后到音乐行收起（29.289）整整 5 秒，一条 `补写生效/补写放弃` 都没有 ——
`moveTo` 内部那条补写压根没进去（目标已等于 lp.y、或 moveAnimator 正在跑同目标时直接 return），
所以这一行就一直停在通话原来的槽位上，上面留一格空。

### 改法（调用方兜底，不依赖内部路径）
`relayoutSplitWindows` 里一旦回读不对：
- 清掉 `slot.lastTargetY`（否则下一轮会在「同目标不重复下发」那步跳过）；
- 32ms 后整轮再排一次，最多 3 轮；
- 每轮记 `槽位重排 二次校正 第N轮`，3 轮还不对记 `二次校正放弃`。
重排本身是幂等的：对上了就不再动。

### 顺带
入场这颗数已经在测309修好：这轮日志里小面板 `起跑=339/428/518/607`，
接在大胶囊 0/90/180/270 之后，链条是 90ms 不断的。

## dev-309（测309，未发布）— 颗数数错：小面板只等了 90ms（应为 N*90）

### 08:46 日志
- 顺序已经对了：大胶囊 43.167 起跑，小面板不再抢在它前面。
- 但小面板第 1 行 `起跑=74ms` —— 应该是 `360ms`（4 颗 × 90）。
- 原因：`DockBus.bigEnterRowCount = visibleRowList().size`。全拆窗下四行都被塞进
  独立窗、`visibility=GONE`，`visibleRowList()` 数出来只有 1，于是 N=1、lead=90。
- 结果：小面板第 1 行和大胶囊第 2 颗同拍起跑（都是 43.257），一路错位 90ms。

### 改法
颗数改成「已经建好的拆窗数」：`maxOf(splitSlots.count { it.win != null }, visibleRowList().size)`。
4 大 4 小应为：0/90/180/270，然后 360/450/540/630。

### 重叠自检结果（测308 首跑）
整段 burst 没有一条 `OVERLAP`，包括 `清扫:收起后退场` 的心跳点。
说明这次没有「空间上真的压住」；测308 探针本身是通的（心跳正常触发）。
`槽位重排 423 → 247 未生效` 这一轮没复现：消息行超时收起时通话还在，
它不用挪槽位；要等「通话先走、消息留下」那一拍才会出现。

## dev-308（测308，未发布）— 加胶囊重叠自检（只观测，不改行为）

### 为什么要它
90ms 流水是「时间」。「`槽位重排 423 → 247（回读=423 未生效）`」是「空间」：
时序全对，行照样会落在别人的槽位上把下面压住。先量，再决定修几何还是上布局仲裁。

### 做了什么
新增 `CapsuleOverlapProbe`：
- 每扇窗落位/改高时报一条 `(owner, key, y, h)`；大胶囊报 `大胶囊·<行标签>`，
  小面板报 `小面板·<item key>`。
- 两两比纵向交叠，超过 6px 记一条
  `OVERLAP 大胶囊·音乐行独立窗｜与 小面板·xxx 交叠=NNpx a=[y h] b=[y h] 触发=落位/清扫`。
- 同一对窗 800ms 内只记一次（诊断环形只有 80 条）；700ms 没再报道的窗视为消失。
- 窗口关闭时主动 forget，避免拿已撤的窗算重叠。
- 心跳点挂在 `AppRowPanel.sweepOrphans` 的空跑分支上（窗静止时也会周期性比一次）。

### 没改
布局、动画、入场时序一律不动 —— 这版只用来看清「到底哪两扇窗在抢同一段 y」。

## dev-307（测307，未发布）— 小面板行长等大胶囊：两条入场链接成一串 90ms 流水

### 08:34 日志：还是下排先走
大胶囊 15.485 起跑（收批 254ms），小面板 15.307 就起跑了 —— 差 178ms，从下往上。
测306 只改了 `CapsuleEntry` 时间轴那条链，但小面板入场根本不走那条链：
它是 `AppRowPanel.ensureWindows()` 各自调 `RowWindow.enterIn(leadMs=entryLead)`，
`entryLead` 来自 `panelEntryDelayMs`，首次展开时读到的还是 0，直接起跑。
所以「统一管理」只统一了时间轴，没统一到行窗自己。

### 改法
- `RowWindow.enterIn` 增加前置闸门：如果 `DockBus.bigCapsuleEnterQueued &&
  !bigCapsuleEntering`，先把这行压到屏外（x=-(窗宽+16dp)、alpha=0），
  16ms 轮询等大胶囊真起跑，最多 700ms 兜底。
- 大胶囊一起跑就取 `DockBus.bigEnterLeadMs()`（= N*90 - 已经过去的时间），
  再 + order*90 起跑。4 大 4 小实际应为 0/90/180/270 + 360/450/540/630。
- 轮询带 token，窗被复用/摘掉立刻失效，不会让旧轮询把新行拽飞。

### 说明
现在两条链是「接力」而不是「同一个调度器」：大胶囊起跑是发令枪，
小面板行听到枪响后按 90ms 接着排。要真做成一个队列（谁先来谁排队、
大胶囊永远优先），得把 `CapsuleEntry`、`AppRowPanel`、`InboxPanelView`
三处的入场都收进一个排程对象，改动面比这一版大，先按接力把顺序修正过来。

## dev-306（测306，未发布）— 修大小胶囊同时入场时「下排抢先」：小面板要等大胶囊真起跑

### 08:30 日志的事实
- 90ms 生效了：大胶囊四颗 0/90/180/270（15.737/.844/.941/16.031），
  小面板四行 0/90/180/270（15.581/.590/.598/.606），组内间隔都是 90。
- 但**两组之间顺序反了**：小面板 15.581 就起跑，大胶囊 15.736 才起跑，
  下排比上排早 155ms —— 整条流水是从下往上的。
- 原因：`CapsuleEntry` 的「大胶囊左入」这步 gap 是 0，`run` 只负责把窗建起来
  （真正起跑要等收批，这次实测 223ms），返回后立刻走下一步；
  而 `bigEntered = mediaShown` 在异步建窗时是 false，`panelEntryDelayMs` 就被算成 0。

### 改法
- `CapsuleEntry.Step` 新增 `waitFor` + `waitTimeoutMs`：一步跑完可以等条件成立再进下一步
  （16ms 轮询，超时 700ms 强制放行，大胶囊建窗失败也不会把面板卡死）。
- 「大胶囊左入」这步等 `DockBus.bigCapsuleEntering || !bigCapsuleEnterQueued`：
  收批期间 queued=true 就等，真起跑（entering=true）才放行下一步。
- `DockBus` 新增 `bigEnterStartedAt` / `bigEnterRowCount` / `bigEnterLeadMs()`：
  大胶囊 N 颗按 0/90/…/(N-1)*90 起跑，小面板第一条接在 **N*90**，
  正好压在最后一颗后面 90ms。
- 面板已在屏上、新增行那条（`AppRowPanel` 的 `bigWait`）也改成同一口径。

预期时序（4 大 4 小）：0/90/180/270 大胶囊，360/450/540/630 小面板。

### 还没动
`STACK 消息行独立窗｜槽位重排 第0槽 423 → 247（回读=423 未生效）`：
`moveTo` 内部有 4 次补写，日志里没看到 `补写成功/补写放弃`，需要下一份完整日志确认
是补写没跑、还是被日志截断了。

## dev-305（测305，未发布）— 入场步长 80→90；修「僵尸退场」导致下载行划不掉

### 入场间隔统一 90ms
`CapsuleEntry.ENTRY_STEP_MS` 80 → 90，`ROW_STAGGER_MS` / `CASCADE_STAGGER_MS` 跟着走。
大小胶囊同时入场时自上而下是一条流水，相邻两枚起跑差 90ms：
大胶囊第 1/2/3/4 颗 = 0/90/180/270ms，大胶囊落定后隔 90ms 轮到小面板第一条，
小面板内部同样 90/180/270。`CASCADE_LEAD_MS` 本来就是 90，这次两边终于对齐。
退场间隔不动，仍是 40ms（刻意不对称：入场要数得清颗数，退场要像一起收走）。

### 修：下载行横滑「划三次都还在」
08:25 日志：三次横滑，每次都是 `HIDE 下载行 原因=横滑收起` 紧跟
`EXIT … 重复退场请求，并入当前退场 队列=7/8/9`，队列一路涨、窗一次没撤。
根因是同一颗 View 被复用，但上一轮退场的 `exitInFlight` 没清干净：
收尾回调（onEnd）在窗被整块 dismiss / 动画被 cancel 时不会回来，
这一行就永久钉在「正在退场」里 —— 窗不撤、行还留在屏上继续吃触摸。

三处兜底：
- `resetRow`（每次 SHOW 复用行时都会走）清掉 `exitInFlight` / `leavingRows` /
  `leavingAfters` / `exitStartedAt`，并 cancel 残留的 `extraOutAnimators`。
- `exitRowUnified` 记录起跑时刻；并入前先算 age，超过 `EXIT_MS + 600ms`
  判定为僵尸退场，强制收尾（把排队的回调跑掉）后重新起跑。
- `startRowExit`：窗已经被手势淡到 ≤0.01 时跳过整窗右出（上一版已加，这版与上述联动）。

## dev-304（测304，未发布）— 手势一律淡出、不接右出；通话/下载横滑只收行

### 新口径（12-07 定）
所有胶囊的左右划 / 上划只做**原地淡出**，不再接「向右飞出整屏」那套位移动画；
右出（230ms + 40ms 错峰）只留给整组自动收起。左右划不再改业务语义：
通话只收行不挂断，下载只收行不取消。

### 改了什么
- 拆窗横滑：`leaveSplitRow(up=false)` 从 `swipeOut`（右飞 230ms）改为 `fadeOut`（原地淡出 230ms）。
- 主窗兜底横滑：`flyRowOutScreen` 换成新的 `fadeRowOutInPlace`（内部复用 `fadeUpRow`，
  上浮距离传 0，所以曲线、时长、窗级同步跟「上滑」那条完全同源），主窗被带着挪过的
  几何/透明度在结束后拉回静止态。
- 通话横滑：去掉 `callEndAction`，只 `hideCall("横滑收起")`。
- 下载横滑：去掉 `downloadCancelAction`，只 `hideDownload("横滑收起", keep = true)`，
  进度和内容留着，下次展开原样挂回。
- `startRowExit`：窗已经被手势淡到 ≤0.01 时**跳过整窗右出**，直接 detach + 补位。
  不然会「看不见了还空转 230ms 才补」。

### 待确认
- 下载行去掉横滑取消后，胶囊内**没有取消入口**了，只能去系统通知里取消。
  如果要保留一个行内取消钮，说一声就加。
- `flyRowOutScreen`、`CapsuleRowWindow.swipeOut`、`downloadCancelAction` 现在是死代码
  （仅剩定义/赋值），没删，等这版验收过了一起清。

## dev-303（测303，未发布）— 补回音乐横滑暂停 + 四类胶囊手势逐项对表

### 补回：音乐岛横滑 = 暂停并关岛

拆窗重构（414490a）漏搬的三行补回来了。主窗时代横滑是「扔掉」语义：
暂停 + `pausedAway=true` + `DockBus.musicLive=false`，现在拆窗回调里同样先做这三步再飞。

另外 `hideMusicOnly` 里 `DockBus.musicLive = sessionStatePlaying()` 有个时序坑：
`pause()` 是异步下发的，这一瞬间会话状态可能还是 playing，采信它会把 `musicLive`
写成 true —— 花立刻重新长出来，看着像「划不掉」。改成 `!pausedAway && sessionStatePlaying()`。

### 四类胶囊手势对照（主窗口径 → 拆窗口径）

| 行 | 横滑 | 上滑 |
|---|---|---|
| 音乐 | 暂停 + 关岛 ✅（本版补） | 只收音乐行，不停 ✅ |
| 通话 | 挂断 + 收行 ✅ | 收起整块**不挂断** ✅ |
| 下载 | 取消下载 + 收行 ✅ | 收起并保留内容 ✅ |
| 消息 | 只删这一条 ✅ | 收起 ✅ |
| 导航 | **无拆窗槽位** ❌ | 同左 |

导航行仍然没有 `SplitSlot`：`navShowing` 时它会留在主窗（0 高锚点）里，和别的
拆窗行同时出现会重叠在 y=247。目前 `AmapLinkNav.bound=false`、导航没数据，没暴露。

### 顺带发现的两处死代码（本版没动）

- `dismiss(..., pauseOnly = true)` 分支：全仓没有调用者，是更早设计的残留。
- 主窗那条「通话上滑」只调 `hide(keepMessage=false)`、没设 `callEndRequested`，
  会被「通话常驻」闸门挡掉。`SPLIT_ALL=true` 下永远走不到，但一旦关掉拆窗就会暴露。

---
验收：划一次音乐岛横滑，期望
1. 歌立刻停；
2. 胶囊右出 230ms；
3. 花不重新长出来（badge 归 0）；
4. 日志多一条 `SWIPE 音乐行｜横滑=暂停并关岛 pausedAway=true`。

## dev-302（测302，未发布）— 「跟手不淡」的真凶：baseAlpha 从来没被写回

08:08 那组日志把问题钉死了。时间上完全正常：

- `36.134 UP` → `36.372 HIDE`：237ms，正好是 `fadeUpOut` 的 230ms
- `38.630 UP` → `38.866 HIDE`：236ms，正好是 `swipeOut` 的 230ms

**动画一直在跑，只是跑在 0→0 上。** 根因在 `CapsuleRowWindow`：

`baseAlpha` 字段只在建窗那一刻赋一次值（`baseAlpha = w.attributes.alpha`），而拆窗是在
**主窗整窗入场之前**建出来的 —— 那时主窗 `p.alpha` 还是 0。`enterIn()` 里算了个
`baseAlphaUsed = alphaOverride`（正确值 1），但这个变量只被传给了 `RowMotion.enter`，
**从来没有写回字段**。于是字段永远停在 0，后续一切跟手都乘 0：

- 跟手：`attr.alpha = baseAlpha(0) × upAlpha(...) = 0` → 第一次 MOVE 窗口就全透明
- 没过门槛回弹：`toAlpha = baseAlpha(0)` → 松手直接把胶囊淡没
- 松手淡出：`fromA` 读到的是已经 0 的窗口 alpha → 230ms 跑了个寂寞

修：`enterIn()` 里把 `baseAlpha` 写回 `baseAlphaUsed`。一行。

顺带两处：

1. **空转的第二次退场**：单行上滑淡到 0 之后，`hide()` 还会再跑一次 230ms 右出
   （0→0，屏上看不见），花要等这 230ms 才重排 —— 就是「没了之后还顿一下」。
   现在 `alphaNow() <= 0.01` 的窗直接摘，不再空跑。
2. **诊断补字段**：`DOWN` 带 `base=` 和 `win=`，`UP` 把 `a=` 提到最前面
   （原来放在行尾，被状态栏按宽度截掉，正好截掉最关键那段）。

---
这一版只要看这两个数：

- `DOWN ... base=1.00 win=1.00` —— 基准对了
- `UP a=0.4x` —— 跟手真的淡到一半了

## dev-301（测301，未发布）— 小面板接上手势层 + 修诊断里会骗人的 alpha 字段

07:56 的诊断里，小面板那行是 `UP dx=-227 dy=-341 moved=true ... a=1.00`，
看着像「滑了 341px 完全没淡」。这一版先把两件事分开：

1. **日志字段印错了层**：`a=` 取的是 `container.alpha`，而 dev-293 已经把透明度口径
   整到窗口上（`setAlpha()` 只写 `lp.alpha`，容器恒 1）。所以那个 1.00 是容器，
   不是屏上看到的窗。现在印 `a=<lp.alpha>/c<container.alpha>`，跟手有没有淡一眼能看出来。
2. 小面板纵向跟手还是最后一份手写比例（`CapsuleSwipe.upAlpha(...)`），
   改成 `RowGesture.followAlpha(false, ...)`：至此四处的跟手比例全部同源。

行为上没有改动：横滑/上滑的手感、门槛、回弹时长都和测300 一致，只是日志能看了。

---
另外这份诊断里两件事和动画无关，但挡着验收：

- `宿主代码=338` / `App=337`，`注入就绪=否`、`宿主画岛=否`、`大胶囊窗=无`
  —— SystemUI 还是旧代码，宿主侧（注入花、点花展开、频谱、导航实况）这一轮依然测不到。
  必须去 Flyme Mod / LSPosed 把「气泡胶囊」关掉再打开，然后重启作用域。
- 07:56:44.738 那条是 `分组右出 第0颗 延迟=0ms`，属于整组收起，不是上滑单行，
  所以它跑的是右出 230ms（正确的），不能当作「音乐岛上滑淡出」的证据。

## dev-300（测300，未发布）— 手势层合并：跟手/门槛/回弹只剩一份

第三层（手势）合并完成。以前同一件事写了三份，各自演化出了偏差：

- 大胶囊拆窗行：`baseAlpha × upAlpha/horizontalAlpha` 写在窗 alpha 上（对的）
- 大胶囊主窗：只淡 `root.alpha`，胶囊壳和磨砂一动不动 —— 同一颗音乐岛拆出去能淡、
  落回主窗就不淡，就是这个
- 小面板 / 注入面板：又各写一遍同样的比例，注入版的退场曲线还是手写的三段直线

新增 `RowGesture` 作为唯一出处：

1. **跟手比例**：`followAlpha(horizontal, density, delta)` —— 上滑 110dp 参照淡到 0.1、
   横滑 160dp 参照淡到 0.5，主窗/拆窗/小面板/注入四处同一份。
2. **窗级跟手**：`followWindow(p, baseX, baseY, baseAlpha, ...)` —— x/y 和 alpha 一起写进
   窗口参数。主窗那条从 `root.alpha` 改成 `p.alpha`，壳和磨砂终于跟着淡。
3. **门槛**：`upReached` / `horizontalReached` 收在一处（44dp / 96dp）。
4. **回弹**：`springWindow(...)` 一份实现（上滑 140ms Decelerate(1.2)、横滑 220ms
   Overshoot(1.1)、带取消保护），拆窗行 `springBack` 和主窗 `springWindowBack` /
   `springWindowFollowBack` 全部改成调它。

顺带修掉两处口径偏差：

- `CapsuleAnimator.springUp` 原来借的是横滑的 `H_SPRING_MS`（220ms）而且没设插值器 ——
  主窗上滑松手比拆窗行慢一档。改成 140ms + Decelerate(1.2)。
- 退场错峰统一到 `EXIT_STEP_MS`（40ms）：`rowsOutRight` 默认值、`exitRowsThenFinish`
  给拆窗行的偏移、小面板整组退场、注入面板 `cascade` 内部写死的 80ms，全部改齐。
  入场仍是 80ms，两档不再互相借。
- 注入面板退场 alpha 换成 `CapsuleAnimator.exitAlpha`（前 30% 不淡 + 二次缓出），
  删掉手写的 1→0.70→0.16→0 两处。
- 跟手淡出的复位收成 `resetFollowAlpha()`：内容层和窗口层一起回，避免「淡到一半回不去」。

---
验收要点（重点看音乐岛）：

1. 音乐岛上滑：**壳和磨砂一起淡**，不再是「内容淡了、玻璃还在」。
2. 音乐岛横滑：同上，划 96dp 松手从当前位置右出。
3. 没过门槛松手：140ms 平滑回位（上滑）/ 220ms 轻微过冲（横滑），不再有一档慢半拍。
4. 四行整组收起：0/40/80/120，自上而下不再出现 80ms 的大间隔。
5. 小面板收起：四行间隔从 80ms 变 40ms，比上一版紧凑一半。

## dev-299（测299，未发布）— 大胶囊行为复查：补三处拆窗后漏接的

把主窗时代的行为逐项对照全拆窗实现，补上三处真缺口：

1. **整组下划跟手**：以前按住任意一行下划，只改自己那扇窗的 y，其余行按槽位留在原地 ——
   四颗胶囊被拖成一串散开的珠子。现在下划交给宿主 `dragBigGroup()` 统一挪主窗 p.y，
   再靠 `relayout(followSplit=true)` 按槽位把每扇拆窗带走；松手未过阈值整组回弹
   （`endBigGroupDrag()`，复用主窗 140ms 回弹曲线）。
2. **设置里的「允许手势」**：`RowWindowCore.show()` 接 `swipeEnabled`，关闭后和主窗一致——
   跟手照旧、但不划走，松手回弹。以前关掉开关拆窗行照样能划走。
3. **消息行副标题不显示**（dev-292 引入）：`RowContent` 的副标题默认 GONE，
   消息行拿它当正文用，漏了显式置 VISIBLE —— 结果只剩联系人名，正文那行永远不出现。

顺带把音乐行点击补上 `!docked` 判断，和主窗 `container` 的 OnClick 口径一致。

---
复查结论（已接入 / 未接入）：

已接入：入场（320ms / 80ms 错峰、0.12→0.72→1 曲线）、退场（230ms + 40ms 错开、收栈重排）、
槽位补位（190ms）、上浮淡出（230ms/28dp）、整组淡出、横滑跟手+淡出、上滑跟手+淡出、
未过阈值回弹（140ms）、点击（四行各自 onTap）、按钮（通话圆钮 / 音乐控制）、
进度条拖动、计时暂停与整组拖动同步、槽位 y 回读重试、窗级真模糊、触摸区。

仍未接入：导航行（`navRow`）没有拆窗槽位，`navShowing` 时若同时有别的拆窗行，
两者都在 y=247 会重叠。目前高德 Link `bound=false`、导航行没数据，暂未暴露，
等要接导航实况时一并补槽位。

## dev-298（测298，未发布）— 修 dev-295 引入的「所有退场被吃掉」

dev-295 的去重判据放错了位置：`leavingRows.add(row)` 写在判据之前，
于是一进 `exitRowUnified` 就已经「在退场中」，同一次退场的第一条请求也被并进队列，
行永远不飞、收尾也永远不来。06:50 日志里四行一条 `整窗右出` 都没有，全是
`重复退场请求，并入当前退场 队列=N`，就是这个。

- 新增 `exitInFlight`（只记「退场动画已起跑」），判据改用它；
  `leavingRows` 恢复它本来的语义（这行不再占槽），横滑/上滑那条路会提前加它，不能当判据。
- `finishExit()` 同时清 `exitInFlight` 与 `leavingRows`。

教训记在这儿：判据集合和状态集合必须分开，否则「先标记再判断」会永远为真。

## dev-297（测297，未发布）— 音乐行独立窗接住点击跳转；四扇行窗日志各自有名

「音乐岛除了入场退场，其它手势/点击/跳转全丢」的根因：
拆窗时 `SplitSlot("音乐行独立窗")` 的 `onTap` 传的是空 lambda `{}`。
主窗时代点音乐岛靠的是主窗 `container.setOnClickListener { launchApp() }`，
全拆窗后音乐行已经不在主窗里，那条永远不会触发 —— 于是点下去只剩一条 TAP 日志，什么也不做。

- 音乐行 `onTap` 改为 `launchApp()`（跳进对应播放器，和原来主窗同一动作）。
- `CapsuleRowWindow` 增加 `label` 构造参数并 override `tagLabel`；
  `attachSlot` 传 `slot.label`。以前四扇行窗全部落回基类默认值「消息行独立窗」，
  日志里根本分不出这条 TOUCH 是音乐、通话、下载还是消息收到的。
- `RowWindowCore.attachTouch` 的 DOWN 分支：`buttonHit` 命中时记
  `DOWN (x,y) 命中按钮→让出`。让出意味着这条手势整条不归这扇窗，
  若按钮其实在别处，事件就静默消失 —— 以后一眼能看出是「被让出去了」而不是「没收到」。

另：诊断里 `宿主代码=338 / App=337`，宿主跑的还是旧代码，
以上改动要等作用域重启后宿主同步到 337 才完整生效。

## dev-296（测296，未发布）— 取消动画前先快照，去掉 ConcurrentModificationException

诊断里的上次崩溃：`main / java.util.ConcurrentModificationException / HashMap$ValueIterator.nextNode`。
来源是「遍历动画表同时 cancel」：`cancel()` 会同步触发 `onEnd`，而 `onEnd` 里补一行、撤一行
都可能往同一张表里写，边遍历边改就是 CME。

- `MediaIslandView` 收起面板时：`extraInAnimators / extraOutAnimators / reflowAnimators`
  一律 `values.toList()` 后再 cancel。
- `AppRowPanel` 对账：`kept.values` 先拷再右出；`any { shredding }` 同样先拷。
- `AppRowPanel.RowWindow.dismiss() / finishShredOnce()`：`shredAnimators` 先拷再 cancel
  （碎纸片互相 cancel 会嵌套回到清表）。

纯稳定性加固，不改任何动画数值。

## dev-295（测295，未发布）— 一行只留一条退场动画，重复请求并入

06:39 日志暴露：下载行先因超时要求退场，1ms 后又因「横滑取消」被要求退场一次：

```
06:39:30.306 EXIT 下载行独立窗 整窗右出 延迟=0ms
06:39:30.307 EXIT 下载行独立窗 整窗右出 延迟=40ms
```

第二条 `exitRight` 会把第一条 cancel 掉，而 `RowMotion` 的取消保护不会回调 `onEnd`，
于是第一条的收尾（收栈 + 重排高度）永远丢了，行可能停在半路。

- `exitRowUnified()`：`leavingRows` 里已有这一行时不再起第二条动画，把 `then` 追加进
  `leavingAfters`，并记 `重复退场请求，并入当前退场 队列=N`。
- 新增 `finishExit(row, then)`：摘行 → 跑本条回调 → 依次跑排队回调；拆窗分支与
  非拆窗分支统一走它，两条路径的收尾不再各写一遍。

## dev-294（测294，未发布）— 槽位 y 补写改成逐帧重试 + 结果日志

06:36 日志里那条兜底第一次被真打中：
`槽位重排 第0槽 423 → 247（回读=423 未生效）`（通话挂断、音乐行要顶上来那一拍）。
当时的补偿只补一次、而且不记结果，补没补上外面看不出来。

- `RowWindowCore.retryMoveY()`：最多补 4 次、逐帧退避（16/32/48/64ms），每次写完回读；
  成功记 `补写生效 y=… 第N次`，四次都吞掉记 `补写放弃 y=… 回读=…`。
- 新增 `moveToken`：每次新的 `moveTo` 自增，旧的补写任务看到令牌变了立刻退出，
  不会把行拖回上一个小区的槽位。

这样「通话挂断 → 底下的行顶上来」这条路径以后在日志里是可判定的，不用靠肉眼。

## dev-293（测293，未发布）— 小面板透明度口径统一到窗口 alpha

最后一块两套实现：小面板的行用容器 alpha（内容淡、玻璃壳不动），
大胶囊的行与拆窗行用窗口 alpha（整窗一起淡）。同一屏上两套口径并存，
而且小面板入场那条路径写的是 `lp.alpha`、退场读的却是 `container.alpha`
（入场期间恒为 1）——入场没跑完就被收起时，透明度会先跳到全不透明再飞出去。

- `RowWindow.setAlpha()`：改只写 `lp.alpha`，容器恒为 1（两处同时非 1 才是 α²）。
- `alphaNow()` 改读 `lp.alpha`；退场 `fromA`、碎纸 `startAlpha`、回转 `fromA` 全部跟着改，
  退场从屏上真实透明度接续。
- 点按归位、按下起手两处补 `update()`（`setAlpha` 不再自动刷新窗口）。
- 日志里的 `a=` 也改读 `alphaNow()`，看到的就是屏上真实值。

大胶囊侧本来就读 `a.alpha`，未改。

## dev-292（测292，未发布）— 渲染层第三步：大胶囊消息行也走 RowContent

`RowContent` 加了 `Preset`：`PANEL`（小面板 58dp 行，图标 22dp / 标题 15sp / 副标题 #99FFFFFF）
与 `CAPSULE`（消息行，图标 32dp 圆底 / 标题 16sp / 副标题 #B3FFFFFF / 内边距 10,7,6,7）。
大胶囊消息行 `buildMessageRow()` 由约 45 行手摆改成一次 `RowContent(Preset.CAPSULE)`，
图标 32dp 由 `capsuleIcon()` 提供。

至此三处行内容（小面板应用行、联系人行、大胶囊消息行）共用同一个实现，
字号/内边距/颜色只在 `RowMetrics` 一处定义。观感与测291 一致。

## dev-291（测291，未发布）— 渲染层第二步：共用行内容 RowContent

小面板的应用行、联系人行原来各自手摆一遍「色条/头像 + 标题 + 副标题 + 尾数」，
和大胶囊的行是两套排版代码。这版新增 `RowContent`（图标 + 标题 + 副标题 + 尾数的共用行 View），
小面板两类行改为调用它，字号/内边距/省略号策略全部读 `RowMetrics`，观感与测290 一致。

- 新增 `RowContent.kt`：`addLeading()` / `setAppIcon()` / `setTitle()` / `setSubtitle()` /
  `setTrailing()` / `setContent()`；副标题为空时整条 GONE，不会把标题顶上去。
- `AppRowPanel.appRow()`：约 15 行 → 一条 `RowContent` 链式调用；`×N` 在只有 1 个会话时仍隐藏。
- `AppRowPanel.contactRow()`：同上；标题仍不加粗（联系人行原样式）。
- 大胶囊的消息行这版没动，等字号口径（15sp / 16sp）定下来再切过去。

## dev-290（测290，未发布）— 行几何收到一份 RowMetrics（渲染层第一步）

- 06:22 日志确认测289 动效层换掉后零变化：小面板四行仍是 0/80/160/240 分四拍、位置 956/1131/1306/1481，退场仍是 `下载 延迟=0ms` → `消息 延迟=40ms` 错开。
- 新文件 `RowMetrics.kt`：行高 58dp、行缝 6dp、左右内边距 10/14dp、图标 24dp、标题 15sp / 副标题 12.5sp、圆角=行高一半。这些数字以前散在两个文件里各写一遍（`MediaIslandView.HEIGHT_DP`、`AppRowPanel.CAPSULE_H`、各处 `textSize` / `setPadding`），改一处忘一处。
- `MediaIslandView.HEIGHT_DP` 与 `AppRowPanel.CAPSULE_H` 都改成引用它；小面板行的字号与内边距同步改读常量。观感不变（值全是原值）。
- 下一步是渲染层真正的合并：抽一个「图标 + 标题 + 副标题」的共用行 View，小面板的 app/联系人行和大胶囊的消息行都用它，面板只决定塞什么内容。

## dev-289（测289，未发布）— 动效层收成一份 RowMotion（统一后端 第三步）

- 新文件 `RowMotion.kt`：入场（320ms、每颗 80ms、Decelerate(1.55)、起点=落点-窗宽-16dp、alpha 走 enterAlpha）和退场（230ms、线性时间、alpha 前 30% 不淡、走 exitAlpha）只在这里定义一次。调用方只负责把算好的 (x, alpha) 写进自己的窗。
- 大胶囊拆窗：`RowWindowCore.enterIn` / `exitRight` 的动画体换成 `RowMotion.enter` / `RowMotion.exit`，写入走 `applyFrame(w, x, alpha)`。
- 小面板行窗：`slideIn` 两个分支（整窗飞入 / 整窗一起动）和 `exitRight` 同样换过去，写入仍是 `lp.x + lp.alpha + container.alpha`（它的透明度口径是容器，保持不变）。
- `RowMotion` 加了取消保护：动画被后一条顶掉时不再回调 onEnd，避免「飞完了」被触发两次（小面板原来各自有一份 `canceled` 标记，现在统一在这里）。
- 行为应当零变化：两边原本的时长、插值器、曲线、起点余量就一致，这次是把它们变成同一份代码，以后调时间轴两个面板一起变。

## dev-288（测288，未发布）— 修槽位重排写入不生效 + 迟到行的 320ms 延迟

- 06:14 日志确认测287 大胶囊换了建窗路径后一切正常（四条 `RowWindowCore realBlur=true`），退场 `延迟=40ms` 第二次生效。
- **修 A**：`41.570 STACK 消息行独立窗 槽位重排 第0槽 423 → 247（回读=423 未生效）`。通话行刚摘窗那一拍系统在重新布局这批窗，`w.attributes = p` 偶尔被吞掉，消息行会永远停在通话的槽位上。`moveTo` 末尾加回读校验：没写进去就下一帧补一次（只补一次）。
- **修 B**：`40.919 行窗入场 LinearLayout 起跑=320ms`。面板早在屏上时来一条新消息，走的是「非整组入场」分支，用的是累积的 `splitEnterSeq`（已经数到 4），一颗孤零零的新行被延后 320ms 才淡进来。改成按批计数：超过 300ms 没建过拆窗就当新一批，序号从 0 开始。
- 这两条都是统一后端过程中露出来的边界，不是新引入的：写入不生效在旧实现里同样存在，只是以前没有回读校验看不见。

## dev-287（测287，未发布）— 大胶囊也切到共用建窗，老实现删除

- 06:12 日志确认测286 小面板走新路径无异常：四行仍是 `realBlur=true cross=true radiusFail=无`，入场 0/80/160/240、位置 956/1131/1306/1481 全对。
- 同一份日志里退场错开第一次真的生效：`下载 EXIT 11.995 延迟=0ms` → `消息 EXIT 12.033 延迟=40ms`（两颗到点相差 38ms，落在 48ms 同一拍里），不再并排飞出。
- 大胶囊的 `show()` 里那段 Dialog 建窗 + 铺玻璃 + 设半径 + 失败回退（约 55 行）换成一次 `openPillWindow` 调用，判据只剩两个前提交进去（主窗实测有效 + 原生模糊开），realBlur 由它回传。老实现彻底删除，两个面板现在只有一份建窗代码。
- 行为应当零变化：同样是「磨砂开 + 跨窗模糊 + 原生模糊」三条全真才走窗级真模糊，半径设不上立刻回退快照玻璃。

## dev-286（测286，未发布）— 小面板建窗接到共用后端（统一后端 第二步）

- 05:59/06:08 两版日志确认测285 零行为变化：入场 0/80/160/240、四次 `整窗右出 延迟=0ms`、通话常驻到自动挂断，全部原样；只有四行 `GLASS` 的载体名从 `CapsuleRowWindow` 变成 `RowWindowCore`。
- `RowWindowCore.openPillWindow(...)`：Dialog 承载 + 胶囊窗背景 + 真实时模糊半径（show 前提早设一次、show 后设一次才算数）+ 半径设失败立刻回退快照玻璃。这是两个面板里最容易走偏的一段，以前各写一遍。
- `AppRowPanel.RowWindow.add()` 改成调用它，约 60 行建窗代码换成一次调用；`BlurProbe` 逐窗实测、`GLASS` 日志、`windowBlur` 状态都保留在面板自己那层。
- 这一版是**只有小面板走新路径、大胶囊仍走原来的建窗代码**：如果小面板的白玻璃/模糊出问题而大胶囊正常，就能直接定位到共用函数，不会两头一起坏。

## dev-285（测285，未发布）— 行窗后端抽成一份（统一后端 第一步）

- 背景：`CapsuleRowWindow`（888 行）和 `AppRowPanel.RowWindow`（约 750 行）在做同一件事 —— 建 Dialog、设窗级真模糊、左入右出、补位、按住跟手。两份实现各自演化，动效常量靠人工对齐，「两个写入方抢同一个 y」这类 bug 就是双实现的结构性后果。
- 本版把大胶囊那份抽成 `RowWindowCore`：建窗、窗级模糊、`enterIn` / `parkOffscreen` / `exitRight` / `fadeUpOut` / `moveTo` / `moveToAnimated` / `setWindowX` / `setAlpha` / 补位曲线 / 触摸全部在这一份里；`CapsuleRowWindow` 退化成一行子类。
- 为小面板接入做参数化：`rowHeightDp`（默认 58dp）/ `rowHeightPxOverride` 决定窗高与圆角；`tagLabel` 决定日志里怎么称呼这扇窗（现在打 `RowWindowCore`，`GLASS/TOUCH/SWIPE/TAP` 四类日志的标签位不变）。
- 行为零变化：圆角、窗高、模糊判定、动效时长与曲线、日志字段全部沿用原值。这一版的意义是把「后端」独立成一份，下一版小面板直接挂上来。

## dev-284（测284，未发布）— 单颗退场不再白等 48ms

- 05:59 日志入场全对了：四扇窗全部 `拆窗待跑 停在屏外`（音乐行不再一个人先飞），`行窗放行 第1/2/3/4颗 起跑=0/80/160/240` 四条齐全，`行窗入场` 顺序 Call→音乐→下载→消息 与序号一一对上。入场段一条 `槽位重排` 都没有。
- 但退场这边露了新毛病：`HIDE 音乐行 07.500` → `EXIT 07.549`，中间 49ms 纯等待。上一版的退场批次不管几颗都先攒 48ms 再放行，而这一拍只有音乐行一颗要走。
- 改成「第一颗立刻走，48ms 内跟上的才错开」：用 `exitWaveAt` / `exitWaveCount` 记一拍，第 0 颗延迟 0，第 1 颗 40ms、第 2 颗 80ms。单颗退场零额外延迟，两颗同时到点仍然分开飞。
- `行窗放行` 日志补上 y 值，下版可以直接核对屏外停留期间槽位有没有被 flush 正确落位（05:59 里音乐建窗时 y=247 和通话同槽，靠 flush 才改成 423，但日志没记）。

## dev-283（测283，未发布）— 重排的两个写入方收成一个

- 05:54 日志里音乐行被连着「重排 第1槽 247 → 423」十几次、下载行同样十几次，全部同一个目标值。不是重排算错，是**两个写入方在抢同一个 y**：`attachSlot` 对已有窗走 `moveToAnimated`，`relayoutSplitWindows` 走 `moveTo`，两边各写一次，谁后写谁生效。
- 收口：`attachSlot` 遇到 `win.selfEntering`（正停屏外等放行）直接返回，位置交给 flush；`relayoutSplitWindows` 同样跳过这类窗。
- 槽位目标加 `lastTargetY` 记忆：同一个目标只下发一次、只记一条日志。以前按 `yNow()` 判「差 > 2px」，而补位动画每帧都让 yNow 变一次，一条重排能记四遍。`detachSlot` 撤窗时清掉这个记忆。
- 重排日志加回读校验：万一真没写进去，会打 `（回读=… 未生效）`，下版不用再猜。
- 修入场漏网：`bigCapsuleEnterQueued` 只有 `scheduleEnterStart` 调过之后才为真，最早到的那颗行赶在这之前建窗，判不出「整组还没入场」，于是一个人先飞完（05:54 的 `FrameLayout 起跑=0ms` 在整窗入场 44.631 之前就飞了）。补几何判据 `mainAtRestX()`：主窗 x 还没在落点上，就一律先停屏外。
- flush 放行时先落一次准确 y 再起跑：屏外这段时间槽位可能已经变了（通话插到音乐前面），不能带着建窗那一刻的旧槽起飞。

## dev-282（测282，未发布）— 收高曲线期间不重排槽位

- 删一行之后窗高走 190ms 曲线，这段时间每帧 reconcile 都会再叫一次 `relayoutSplitWindows()`，每次取到的 `yNow()` 都是上一次 `moveTo` 的中间值，于是同一条消息行被连着「重排」四次：`775 → 599`、`669 → 599`、`617 → 599`、`608 → 599`。实际只有第一次是真空槽，后面三次是拿中间值重新触发的假动作。
- 新增 `heightAnimating` / `relayoutPendingWhileAnimating`：曲线在跑时 `relayoutSplitWindows()` 直接记一笔待办返回；曲线结束（含被 cancel）时补一次，落在终点高度上。
- 动画被打断的重排不会丢：`onAnimationEnd` 和「非动画直接落值」两条出口都会消费待办，且只补一次。单行收起现在只留一条 `槽位重排`。

## dev-281（测281，未发布）— 同拍退场按槽位错开

- 05:12 日志里 `消息 12.302 EXIT` 和 `音乐 12.303 EXIT` 只差 1ms，两颗一起甩出屏右。根因是两行各有各的 5s 计时，恰好同一帧到点，`exitRowUnified` 是立刻起飞，没有错开的机会。
- 新增退场小批次：`exitRowUnified` 不再直接起飞，先把行塞进 `exitQueue` 并立刻标进 `leavingRows`（避免 reconcile 在这段时间里把它又抓回去），48ms 后 `flushRowExits()` 统一按槽位从大到小排序，第 i 颗延迟 `i × EXIT_STEP_MS(40ms)` 起跑。
- `startRowExit(row, delayMs, then)` 承接原逻辑；单颗退场最多多等 48ms，槽位 0 的仍然是原速。
- 退场日志加延迟字段：`整窗右出 延迟=40ms 时长=230ms`，方便一眼看出错开是否生效。

## dev-280（测280，未发布）— 入场序号改在放行那一刻算；最后一行收完不再空等 230ms

测279 的日志里 `音乐行 起跑=0ms` 和 `通话行 起跑=0ms` 两颗同时起跑，`下载=160` `消息=240`
又是对的 —— 因为序号是在**建窗那一刻**算的：音乐先到，当时排第 0 槽；通话随后插到它前面，
通话也拿到第 0 槽，音乐那个 0 已经过时了。

修法：`pendingSplitEnters` 不再存闭包，存 `(窗, 行, 落点)` 三元组；`flush` 时按
**放行那一刻的真实槽位**重排，再从同一个基准依次起跑，并打一条
`ENTRY 行窗放行 第N颗 起跑=…ms 落点=…`。

另外两处：

- 最后一行收完后，主窗只剩 0 高锚点，原来还要飞它 230ms 才 teardown（落花跟着晚 230ms）。
  现在 `visibleRowList()` 与 `splitWins` 都空时直接 `safeTeardown()`。
- `relayoutSplitWindows()` 挪窗时补一条 `STACK 槽位重排 第N槽 old → new`，
  用来确认「音乐/通话同槽 247」这次到底有没有被重排纠正。

MD5 `0951d0fcb4d4acdfe0d7a5f6738521ec`

## dev-279（测279，未发布）— 入场退场收成一套时间轴；通话胶囊不再被任何自动路径收走

### 时间轴（这是现在的唯一口径）

| | 时长 | 间隔 | 顺序 |
|---|---|---|---|
| 入场 | `ENTER_MS = 320ms` | `ENTRY_STEP_MS = 80ms` | 自上而下（通话 → 音乐 → 下载 → 消息） |
| 退场 | `EXIT_MS = 230ms` | `EXIT_STEP_MS = 40ms` | 自下而上（消息 → 下载 → 音乐 → 通话） |

入场的基准是**主窗起跑那一刻**（测276 的 `parkOffscreen + flushPendingSplitEnters`），
不是各自建窗的时刻；序号按槽位算（测278）。退场同理：同一刻起算，按槽位反序错 40ms，
全部飞完才 teardown。间隔不对称是故意的：入场要看清「一颗一颗长出来」，
退场间隔太大就像卡了。

### 退场统一入口 `exitRowUnified()`

以前四种行三种退场：通话/下载走 230ms 行级右出，音乐/消息**直接置 GONE 硬消失**，
整块收的时候又是另一套（主窗飞 + 拆窗瞬摘）。用户看到的就是「有的卡一下、有的没有」。

现在统一：行在独立窗里 → **整扇窗带着玻璃右出 230ms**，结束后交回 `detachSlot`
（撤窗 + 行回栈 + 重算高度）；行还在主窗里 → 走原来那条行级右出。
`hideCall / hideDownload / hideMusicOnly / hideMessage` 四个入口全部改走它。

顺带修掉一个隐患：`exitRowUnified` 不自己 `dismiss()`，而是交回 `detachSlot`——
否则行会变成 parent 为 null 的孤儿，下次显示时挂不回去。

### 通话胶囊不自动收

`hide()` 开头加闸门：**通话在屏且不是「显式结束」来的，一律拒绝收起**，
并记一条 `HIDE 通话常驻，忽略本次自动收起`。所谓显式结束只有三条路：

1. `hideCall()`（挂断 / 通知被撤 / 测试自动挂断）—— 入口置 `callEndRequested = true`；
2. 通话行手动上滑（收起整块但不挂断）；
3. 通话行横滑（挂断）。

其余所有自动路径（计时到点、整组中继、宿主 `closeVisible` 兜底、上游 `hide()`）
在通话在屏时都会被挡回去。`callEndRequested` 在通话行真正落下后复位。

MD5 `6476af76e14392987e629e49c4a11dde`

## dev-278（测278，未发布）— 全拆窗上机后三处收口：槽位重叠、入场顺序、回栈可见性

测277 的日志证明结构本身成立（四扇窗、`拆窗待跑 0/80/160/240`、磨砂盘不再残留），
但暴露三个位置问题：

### 1. `音乐行 y=247` 和 `通话行 y=247` 同槽，423 空着

全拆窗后没有主行占第 0 槽，每扇窗的 y 全靠 `splitOrder` 的序号算。四行分开建窗时，
第二扇拿到的是**上一轮冻住的** `splitOrder`（那时第一扇还没建），于是两扇落在同一槽。

修法：`reconcileSplitSlots()` 结尾统一 `relayoutSplitWindows()`，按当前真实行序重排所有窗的 y。
（原来这个方法只在 `afterExtraRowChanged()` 里调，一次性建多窗的路径压根不走它。）

### 2. 入场顺序按建窗顺序排，不是按槽位顺序

日志里 `音乐行 起跑=0ms` 先飞、`通话行 起跑=80ms` 后飞 —— 因为音乐比通话早建出来 20ms。
观感上就是「下面那颗先动、上面那颗后动」。

修法：序号改成 `splitOrder.indexOf(row)`，按槽位顺序给 0/80/160/240。

### 3. 行回栈后主窗多出一条可见行

`19.560 STACK 消息行 回主窗 可见=true 栈内=2 显隐=1` —— 全拆窗下主窗应该是 0 高锚点，
但 `detachSlot` 里「回栈时该行还在就置 VISIBLE」的老判断让主窗突然长出一条 58dp 的旧行。

修法：全拆窗模式下回栈的行一律 `GONE`（只为复用，不参与显示）。

MD5 `6b0d84c5b97bb5e275d15980f76f1641`

## dev-277（测277，未发布）— 大胶囊改成小面板那套结构：全拆窗，主窗只剩锚点

用户问「大胶囊能不能像小胶囊一样」。答案不只是能，而且现在的坑大半就是「主窗带货」带来的。
这一版把结构换掉，`SPLIT_ALL = true`。

### 结构变化

以前大胶囊是「主窗带货 + 其余拆窗」的混合体：通话（或第一行）留在主窗里，主窗同时兼任
布局锚点、入场动画载体、退场动画载体；其余行另开窗，从主窗 `LayoutParams` 克隆参数。

现在和小面板一致：**所有可见行一律各占一扇 `CapsuleRowWindow`**，`mainRow()` 直接返回 null，
主窗退化成 0 高的布局锚点 —— 只负责 x/y、整块高度上报和让位计算。

拆掉的是这条搬家链：
`音乐让位给通话 → 音乐从主窗搬进独立窗 → 通话挂断 → 音乐再从独立窗搬回主窗`。
以前每一步都是一次「摘窗 + 重建窗 + 重算高度」，磨砂盘残留、空槽、槽位重叠全出在这上面。

### 连带改动

- `reconcileSplitSlots()`：主行为空时不再把第一行拉回主窗（那是旧结构的兜底）。
- `hide()`：全拆窗下主窗没有壳可飞，不再逐个 `detachSlot` 硬摘，改成
  `groupExitSlots` 分组右出 —— 每颗胶囊按槽位顺序错开 40ms 飞走，
  全部结束后才 `teardown`；另加一条「动画没回调就兜底摘窗」的定时器。
- 通话行上滑：以前依赖「通话在主窗里」由主窗接住，现在每颗胶囊自己收手势，
  显式补上「上滑收起整块但不挂断」这条口径。

### 顺带的好处

入场天然就是统一的：四扇窗都走测276 的 `parkOffscreen + flushPendingSplitEnters`，
时间基准是同一刻，0/80/160/240 依次左入不再是特例。

MD5 `5d4cbe8839370254274ca9525dc3822b`

## dev-276（测276，未发布）— 依次左入改成同一个起跑基准；音乐岛超时不再留磨砂盘

测275 上机后两个现象：四颗还是「一起冒出来」而不是依次左入；音乐岛超时收走后屏上留一枚空磨砂盘。

### 1. 依次左入失效：拆窗比主窗先飞完

测275 的日志是连续三条 `ENTRY 行窗入场 … from=-924 → 0`，而起跑时刻分别落在
`31.870 / 32.065 / 32.155`，主窗那条 `整窗入场 fromX=-1080 → 0` 却在 `32.025`、
`收批=153ms`。

也就是说：拆窗在主窗「还停在屏外收批」的那 150ms 里就自己飞完了，时间基准和主窗完全错开。
0/80/160 的序号其实排上了，但排在一个比主窗早 150ms 的基准上 —— 观感就是四颗一起冒出来。

修法：

- `CapsuleRowWindow.parkOffscreen()`：收批期间建出的拆窗先停在屏外（`x = 落点 - 整宽 - 16dp`）
  且 alpha=0，`selfEntering=true`，`syncSplitWindowX` 不会把它提前拖出来。
- `MediaIslandView.pendingSplitEnters`：把这些窗的入场动作攒起来，等主窗真正起跑那一刻
  （`DockBus.bigCapsuleEntering = true` 之后）`flushPendingSplitEnters()` 统一放行。
  于是 通话 0ms / 音乐 80 / 下载 160 / 消息 240 全部以主窗起跑为基准。
- 入场作废时（整块被撤、watchdog 兜底失败、`hide()`）`dropPendingSplitEnters()`，
  免得窗停在屏外隐身挂着。
- `enterIn()` 的日志改成打「真实起跑序号」：以前延迟分支递归进来打的是 0，
  日志里全是 `起跑=0ms`，根本分不出有没有排上。

### 2. 音乐岛走后留磨砂盘

日志：`41.958 HIDE 音乐行 原因=超时`，之后再没有 `STACK 音乐行`，
直到 `47.130` 整块收才看到 `HIDE 音乐行独立窗 随大胶囊面板整块撤窗`。
也就是那枚窗在屏上独自活了 5 秒。

根因在 `reconcileSplitSlots()`：循环开头 `if (isLeaving(row)) return@forEach` 会跳过它，
而 `isLeaving` 把「visibility == GONE」也算作在退场 —— 音乐行是被 `hideMusicOnly()`
直接置 GONE 的，没有退场动画可跑，于是这扇窗谁都不摘。

修法：跳过之前多判一层，**GONE 且不在 `extraOutAnimators` 里**（真的没有动画在跑）的行，
就把它的空壳窗 `detachSlot(returnToStack = true)` 摘掉、行回栈留着复用。
动画中的行仍然按原样等它跑完。

MD5 `8b2704dbb860e5794ed9d6ae68afae52`

## dev-275（测275，未发布）— 四颗大胶囊都真的左入；通话在屏时音乐岛照样按点收

两个用户实测问题，根因都不是动画参数，而是「从主窗克隆的参数」和「常驻行把计时整个挡住」。

### 1. 除音乐岛外三颗胶囊「闪现」

日志里拆窗是这样建起来的：`55.610 SPLIT 下载行 x=-1080` / `55.619 SPLIT 音乐行` /
`55.630 SPLIT 消息行`，而主窗 `55.767 ENTRY 整窗入场 fromX=-1080 → 0`。
也就是**先建拆窗、后起跑整窗入场**：`startEnterAnimation` 已经把主窗 `p.x` 写成屏外
`fromX`，拆窗是从 `p` 克隆 `x/alpha` 建出来的，克隆到 `x=-1080`。

`CapsuleRowWindow.enterIn()` 以前拿 `toX = a.x`（克隆值）当落点，于是这几扇窗是
「从屏外 → 屏外」，320ms 里完全看不见；动画一结束 `syncSplitWindowX()` 把 x 一把
抄成主窗的 0 —— 屏幕上的效果就是**凭空闪现**。音乐岛之所以有动画，是因为它建得晚，
走的是 `bigCapsuleEntering` 那条分支，那条分支恰好先 `setWindowX(finalX)` 再入场。

修法：

- `enterIn()` 新增 `toXOverride`，落点由调用方按布局真值给（`layoutX(snapshot.xDp)`），
  不再信任克隆来的 `p.x`；延迟分支把 `toXOverride` 一并透传。
- `attachSlot()` 统一定义 `groupEntering = bigCapsuleEntering || hasPendingEnter() ||
  bigCapsuleEnterQueued`，覆盖「正在飞 / 已排好还没起跑（收批那 100~200ms）/ 已入场」
  三种时刻，前两种都按 0/80/160 依次左入，落点一律传 `finalX`。
- `splitEnterSeq` 不再每次 reconcile 清零（4 行同拍进来时会各触发一次 reconcile，
  清零就等于 4 扇窗都 seq=0、同帧一起闪进来）；改成「屏上一扇拆窗都没有」才清零。

### 2. 通话 + 音乐同时在场，音乐岛到点不收

`scheduleAutoCollapse()` 在 `blocksAutoCollapse()`（通话常驻）为真时直接 `return`，
音乐连 deadline 都没排；而 `showMusic` 的回调里还写着 `if (!blocksAutoCollapse())
hideMusicOnly(...)` —— 就算早先排过，通话一出现这一枪也永远打不响。结果是通话在屏
期间音乐岛一直挂着，直到整块被手动划走。

修法：

- 常驻行在场时不再整个跳过：`musicRowVisible()` 为真就 `showMusic(...)` 单独计时，
  到点只 `hideMusicOnly("超时")`，通话行原地不动（整块撤窗由 `hideMusicOnly` 内部
  `panelRows().isEmpty()` 判空兜底，本来就带这层保护）。
- 去掉音乐回调里的 `blocksAutoCollapse` 闸门。

### 诊断

`CapsuleRowWindow.enterIn()` 起跑时打一条 `ENTRY 行窗入场 <行> 起跑=0ms from=… → …
时长=320 alpha=… y=…`；常驻行在场时的计时改成 `PAUSE 大胶囊面板 常驻行=通话，整块
不收，音乐单独计时 3000ms`。下一版看这两条就知道四扇窗是不是各自从屏外滑到落点。

MD5 `ffe05b3a4d7d6c33fe3363ad937bb55c`

## dev-274（测274，未发布）— 实况自检：绕开监听器直接看自己发出去的那条

测273 的容错解析上机后 `采用=0` 没变，但缺一条关键证据：到底是「解析不出来」，
还是「通知根本没发在系统里」。这一版补自检，两条路分开看：

- `FlymeLiveCapsule.selfCheck()`：用 `NotificationManager.getActiveNotifications()`
  捞出 id=4101 那条，把 extras 全键（含内层 Bundle 的前 22 字）打出来，并附
  `FlymeLive.parse` 的结论（`drawn` / `capsuleStatus` / 命中的内层键名）。
- 点「发一条实况」后 2s，日志里直接多一条：
  `TEST 实况自测 行数=N ｜ 自检 id=4101 键N：…`

这样一次就能分出三种情况：系统里没这条（渠道被拦）、key 名还是不对、或者解析对了但
监听器把它过滤掉了（那就是 `LiveReserve.refresh` 那条路的判据问题）。

## dev-273（测273，未发布）— 实况解析不再认死键名

`状态栏实况 0 位` 一直修不动的根因可能在键名：参考工程那套 `notification.live.*`
是某版本的写法，Flyme 16 或不同 App 发出来的实况，内层可能平铺在外层、也可能挂在
`notification.live` 里。这一版把 `FlymeLive.parse` 改成容错解析：

- 内层 Bundle：按 `notification.live.capsule / notification.live / android.live.capsule /
  live_capsule` 逐个试；都不中就把「值本身是 Bundle 且带 status/content」的键捞出来用。
- 字段：status / type / content / bgColor / contentColor / remoteView / liveType /
  operation 各有候选键表，`intAny` / `strAny` 取第一个能用的（兼容 String 数字、Number）。
- 判定放宽：`is_live` 为真、或 status==1、或「键名带 live 且有内容」都算实况。
- `lastCapsuleKey`：记下这次命中的内层键名，诊断里能看到当前是哪种布局。

## dev-272（测272，未发布）— 拆窗槽位重叠：两行抢同一个 y

22:17:10 的日志里，四行只占了三槽：

```
SPLIT 下载行独立窗 y=423
SPLIT 音乐行独立窗 y=423   ← 和下载行同一个 y，直接叠住
SPLIT 消息行独立窗 y=775   ← 599 槽空着
```

原因：`splitOrder` 在每轮 reconcile 开头算一次，而一轮里连着加两行时，第二扇窗仍按
那份旧顺序取 index，于是拿到和第一扇相同的槽位。

- 新增 `relayoutSplitWindows()`：按**当前真实行序**（`buildSplitOrder(mainRow())`）重算所有
  拆窗的 y，偏差 >2px 就 `moveTo`，收行/加行后都会跑一次（`afterExtraRowChanged`）。
- `CapsuleRowWindow.yNow()`：读当前窗 y，避免每拍重复移动。
- `STACK 下载行 收起完成` 补 `实测底 / 记录底`，小面板落位那条修复下次能直接验，
  不必依赖 `GEOM`（面板常常在收行同一拍就自动收起了）。

## dev-271（测271，未发布）— 拆窗收行后小面板不下移（空一整行）

测270 实测：`GEOM 大胶囊高=249dp 记录底=934 实测底=758`，小面板还停在 956，
大胶囊底下空出一整行（176px）。原因在 `hostPanelY()` 取了 `max(记录底, 实测底)`：
收掉下载行后实测底已经缩到 758，而记录底还是收行前的 934，max 把面板钉在原地。

- 改成「实测优先，记录值只兜底」：`live > 0` 就用 live，否则退回 `bigPanelBottomPx`。
- `hideDownload()` 的收尾回调补一条 `STACK 下载行 收起完成，重排高度`，
  下次能直接看出收行动画有没有真的跑完（上一版缺这条，日志里看不出回调是否触发）。

## dev-270（测270，未发布）— 回到一行一窗：缝里不糊

用户选了一行一窗。理由也清楚：纯 API 下「缝里不糊」只有每个矩形自己一扇窗能做到
（`Window#setBackgroundBlurRadius` 公开 API，而 `setBlurRegions` 在 App 进程被隐藏 API 拦死）。

- `MediaIslandView.SINGLE_WINDOW = false`：拆窗那条主干（`reconcileSplitSlots` / `attachSlot` /
  `splitYFor` / `CapsuleRowWindow`）原本一直留着，这次直接启用。
- 行距按 `ROW_GAP_REGION_DP`（6dp）走：每扇行窗各自 6dp 缝，缝下面是真背景，不糊。
- `separateLook` 跟着 `SINGLE_WINDOW` 关掉：拆窗下主窗只剩一行，行再叠一层着色就是两层玻璃。

已知代价（用户知情并接受）：多窗合成、入场要逐窗错峰、退场要逐窗收 —— 抖动风险回归，
需要靠日志 `拆窗=N` 盯住。

## dev-269（测269，未发布）— 第 2 步开工：实况高度源（实测 insets）+ 字段全量 dump

「实况让位」原来只有一条口径：条数 × 每条 78dp（猜的）。Flyme 16 上还可能
`FlymeLive.parse` 认不出实况（键名换了），于是 `状态栏实况 0 位`、`胶囊下移 0dp`。

- `LiveReserve.sampleInsets()`：用 `WindowMetrics` 的 statusBars inset 采状态栏实测高度。
  实况胶囊画在状态栏带里，系统会把它顶高 —— 这比「78dp/条」是真值。
- `px()` 改成实测优先：`insets − status_bar_height 基线 > 2px` 就采用实测，
  否则退回条数×设置 dp（读不到时不改变已调好的位置）。
- `heightDiag()`：诊断新增 `实况高度源：insets=… 基线=… 采样=… 采用=…px（来源）`。
- `dumpActive()` + 诊断新增 `实况字段：…`：把带 live 的通知 extras 全键摊开（含内层 Bundle），
  键名变了能一眼看见，不用再猜。
- 测试台新增「发一条实况 / 收掉实况」：不用等外卖导航，自己发一条 Flyme 实况就能量让位。

## dev-268（测268，未发布）— 纯 API 模式下的「四颗分开」：6dp 缝 + 逐行圆角着色

用户明确：现在是 API 方式，不走注入。那就不能指望宿主下发区域。App 进程在
Flyme 16 上拿不到窗口 SurfaceControl（`getRootSurfaceControl()` 返回的不是 SC、
VRI 里只剩 `mSurface`），逐行 SF 区域这条路暂时堵着。

这一版把「分开」从「靠区域切」改成「靠画」：

- 单窗行距固定 6dp（原来 1dp，四行连成一块板）。
- 每行按自己的圆角铺一层薄着色（`blurBacked=true`，真模糊底下只加薄着色 + 高光），
  于是看起来是四枚独立胶囊；整窗那块模糊还在，行缝那一条也会被糊到。
- 区域一旦真的下发成功（`rowRegionsActive=true`），行缝立刻变成「没被糊」，
  无缝升级，不用换一套代码。

## dev-267（测267，未发布）— 按类型捞 SurfaceControl（Flyme 16 字段改名）

测266 的探针把两条路都判死了：`api31=ViewRootImpl`（`View#getRootSurfaceControl()`
在 Flyme 16 上返回的不是 SurfaceControl）、`vriSc=无`（VRI 里只有 `mSurface`）。

那就别按名字找了，按类型找：`BlurSweep.scanSurfaceControl(vri, 3)` 递归遍历对象图
（最多 3 层、用 IdentityHashMap 防环、每个字段单独 runCatching 兜隐藏 API 拒绝），
碰到 `isValid()` 不为 false 的 SurfaceControl 就带回来，并把命中的字段路径
（`ViewRootImpl.mSurfaceControl->`）写进 `lastScProbe`，诊断里能直接看到是从哪捞到的。

## dev-266（测266，未发布）— SC 探针：逐环节记「取不到」到底卡在哪

上一版换成 `getRootSurfaceControl()` 后诊断仍写 `SC 取不到`，但那份诊断是胶囊
收起后抓的（大胶囊面板=无窗口），看不出是新失败还是旧结论残留。这一版把取 SC 的
每一步都记下来，一次就能定位：

- `BlurSweep.lastScProbe`：`attach=true/false`、`api31=成功/null/抛X/低版本`、
  `refl=`、`vri=`、`vriSc=`。
- `RowBlurRegions` 失败串改成 `SC 取不到（attach=true api31=抛NoSuchMethod …）`，
  直接出现在诊断「逐行区域」那一行和 `GLASS` 日志里。

## dev-265（测265，未发布）— 逐行区域换 SC 来源：View#getRootSurfaceControl

测264 的实测结论把原因钉死了：App 进程 `SC 取不到`。诊断里 VRI 能取到，但
`VRI surface 字段=[mSurface]`、`ViewRootImpl SC=无` —— 隐藏 API 把 `mSurfaceControl`
和 `getSurfaceControl()` 都挡了，`mSurface` 又不是 SC。

改用公开 API：`View#getRootSurfaceControl()`（API 31 起公开，不走隐藏 API），
拿到的正是窗口根 surface 的那层 SC，也就是要下发模糊区域的那一层。

- `BlurSweep.surfaceControlOfWindow(view)`：`getRootSurfaceControl()` → 老路子兜底。
- `RowBlurRegions.apply/applyOn` 改用它，不再先卡在 VRI 上。

## dev-264（测264，未发布）— 逐行区域：补状态回执 + 归类修错

测263 的实测行为是「四颗分开真的出来了」（行距自己切到 6dp），但日志里没有
`GLASS 逐行区域生效` —— 说明模式切过去了、回执没打。这一版把回执补齐：

- `applyRowRegionMode()` 改成返回异常字符串，切材质的每一步各自 `runCatching`，
  于是「模式切了但后面某步抛了」也能把原因打出来。
- 成功/失败判定收紧：只要不是 `已下发 N 区`（含 `无根视图`/`VRI 取不到`/`窗还没量出尺寸`）
  一律按失败处理，回退整窗模糊，不再被当成成功。
- `GEOM` 行补 `区域=N/0` 字段，任何时候一眼看出当前是四颗分开还是一条长胶囊。

## dev-263（测263，未发布）— 第 1 步：接入逐行模糊区（四颗分开 / 一条长胶囊自动判定）

单窗把行收进一扇窗之后，整窗只能有一个模糊半径，行间的缝也被一起糊平，看起来永远是
一条长胶囊。这一版把 `setBlurRegions` 真的接上了：

- `pumpRowRegions()` 去掉 `if (true) return` 的死开关，改走 `RowBlurRegions.applyOn(root, rows)`，
  并按「行几何签名」去重 —— 同一次 show 里不再每帧重复下发几十次。
- 下发成功 → `applyRowRegionMode(true)`：窗口级模糊置 0、窗口背景透明、每行自己画胶囊底、
  行距切 6dp，视觉就是 **四颗分开**。
- 下发失败（反射拿不到 SurfaceControl / 方法不在 methods 里）→ `applyRowRegionMode(false)`，
  窗口级模糊还原、行恢复透明、行距回 1dp，仍然是原来的 **一条长胶囊**，只记一条日志不崩。
- 半径上限压到 10dp（行高只有 58dp，全局滑杆给到 44dp 就只剩一团平均色）。

日志关键字：`GLASS 逐行区域生效 / 逐行区域失败，退回整窗`。

## dev-262（测262，未发布）— 通话行上滑能收起了（收起不挂断）

21:26 日志里 `UP CallCapsuleRow mv=1 d=-76,-287 门=264/121 向=竖`：上滑了 287px，早就过了 121px 门槛，
屏幕却纹丝不动 —— 因为「通话/导航行」那一支写死 `springRowBack()`，一律回弹。

口径修正：通话行上滑 = **收起整块胶囊，不挂断**（挂断仍然只有绿色接听/红色挂断钮和横滑）。
导航行没有这个诉求，继续只回弹。

## dev-261（测261，未发布）— 手势日志缩短补时长；通话行退场去重

21:19~21:20 这段日志里，短触被判成滑走的嫌疑有三次（52.538 / 20:02.244 / 20:05.980，都是 100~200ms），
但 `UP … dx=` 后面正好被系统按宽度截断，看不到实际位移，判断不了是误判还是真甩了一下。

1. `UP` 日志改短字段并补按键时长：`UP LinearLayout mv=1 d=dx,dy 门=264/121 向=横 t=104ms`。
   `d` 与 `门` 摆在一起，一眼能看出过没过线；`t` 用来看是不是"100ms 内划穿一整段"。
2. 通话行重复退场：20:03.712 `原因=测试挂断` 与 03.713 `原因=横滑挂断` 同时在跑，
   因为 `callShowing` 要等 230ms 退场动画结束才落 false，两个入口都过了 `if (!callShowing)` 的守卫。
   → `hideCall()` 增加「已经在 `extraOutAnimators` 里就忽略」，第二条只记一行 `（已在退场，忽略）`。

## dev-260（测260，未发布）— 入场日志改打在真起跑那一刻；作废日志去重

21:14 这段日志本身是合格的：`拆窗=0` 全程、`GEOM 顶=915 记录底=893 实测底=893`、下载行 29.009 排 34.017 收（5s）、
消息行 34.069 收、通话 44.015 挂断。但日志读起来像「边飞边长高」：

1. `ENTRY 整窗入场` 原来打在准备阶段（28.980），而收批的 32ms 和随后陆续到齐的行都在它之后
   （29.007~29.012 三次 HEIGHT）。实际起跑时行已经齐了、窗口还在 x=-1080 屏外，只是日志时点误导。
   → 这条日志挪到 `start` 里，等真起跑才打，并补上 `收批=…ms 行=N 窗高=…px`，一眼能看出是不是收齐了才飞的。
2. `ENTRY 入场｜CapsuleEntry｜作废：小面板收起` 每次都成对出现（34.067 与 34.748）：
   小面板收起会回调两次 `onPanelClosed`，第二次时间轴本来就没在跑，也照样记一条作废。
   → `CapsuleEntry` 加 `active` 标记，只有真有待跑的步骤才记作废。

## dev-259（测259，未发布）— 变高不再抽条；单窗重排收敛；横滑判定补日志

21:09 日志暴露三处：

1. **落位后抽条。** 27.683 只有消息一行时入场起跑（320ms，28.003 落位），28.020 测试台又来一波，
   窗高 57 → 117 → 176 → 235dp 连跳三次，全在落位之后。收批只管同一批（32ms 内），
   跨 300ms 的第二波管不到。
   → `syncWindowHeight()` 现在变高也走 190ms Decel(1.5) 曲线（原来只有变矮走曲线），
   入场期 / 退场期 / 窗还透明时仍瞬时，不会边飞边长。
2. **单窗重排空转。** 28.028 / 28.056 / 28.060 连打三次 `单窗重排`。原因是按下标比较：
   stack 里还有 GONE 的行和导航行，索引永远对不上，于是每加一行都把整组行 removeView/addView 一遍。
   → 改成只比「可见行的相对顺序」，顺序本来就对就直接返回。
3. **横滑门槛需要证据。** 47.946 DOWN 消息行 → 48.124 UP，178ms 后就 `原因=横滑` 把消息删了；
   上一轮 21:05 也有 90ms 判成 moved 的例子。现在看不出 dx 到底有没有过 96dp。
   → UP 日志补 `dx / dy / 横门槛 / 竖门槛 / 方向`，下一轮就能判断是真滑还是误判。

## dev-258（测258，未发布）— 入场收批：不再边飞边长

21:05 日志里，单窗结构已经成立（全程 `拆窗=0`，`GEOM 记录底=893 实测底=893`，小面板顶 915，间隙 22px），
但入场这一段是坏的：`ENTRY` 在 22.500 就起跑，而通话行 22.506、下载行 22.510、消息行 22.514 才陆续加进来，
窗高在飞行途中连跳三次（117 → 176 → 235dp）。

- 新增 `scheduleEnterStart()`：起跑前等 `ENTER_BATCH_MS = 32ms` 收批，期间又来一行就重新计时。
  同一批（4 大 4 小同拍、消息 + 音乐一起醒）现在行齐了再一起飞，长高全发生在 x=-1080 的屏外。
- `HEIGHT` 日志去重：同目标值不再重复记（本次日志里 117/117、176/176 这类重复把真正的变化埋掉了）。

未处理（等这一版看观感）：
- 单窗下行间缝是 1dp，四行连成一条长胶囊；要「四颗分开的胶囊」得配 `setBlurRegions` 逐行模糊区，
  否则 6dp 的缝也会被整窗磨砂糊平。

## dev-257（测257，未发布）— 大胶囊改单窗：行不再拆窗

按「先把窗口数减到 1」试一版。核心只动一处：`reconcileSplitSlots()` 在 `SINGLE_WINDOW=true` 时
不再 attach，所有行一律回主窗 `stack`，顺序由 `arrangeSingleWindow()` 摆成 通话→音乐→下载→消息→导航。

- `MediaIslandView.SINGLE_WINDOW = true`：回滚开关。改回 false 就是测256 的一行一窗，代码原样保留。
- 窗高一次算：`syncWindowHeight()` 里 `splitWins` 恒为空 → 走 `stackHeightDp()` 全量高度，
  底边只剩主窗一个来源，`顶 − 实测底 = 198px` 这类差值在结构上不可能再出现。
- 行间缝在单窗下取 `MESSAGE_GAP_DP`(1dp)：整窗一块磨砂，6dp 的缝也会被糊成一条，
  不如直接连成一条长胶囊（和注入路径的样子一致）。
- 手势不用改：主窗手势本来就是按 `resolveRowAt(rawY)` 找行的，
  `rowOwnsWindow()` 只在「屏上只有一行」时整窗跟手，多行时只动被按住那一行 —— 这套逻辑原来就在。
- 诊断新增 `LAYOUT 单窗重排 行=N 顺序=…`，只在顺序真的变了时才打。

已知取舍（这版没解决）：
1. 行不再各自 924px 左入。单窗里行被窗口边界裁，做不到逐行从屏左滑入；
   现在整窗 1080px 一起左入（和「壳与内容一起动」的口径一致），行的 80ms 错峰暂时消失。
   要恢复得走「入场瞬间把窗口临时加宽到屏宽」那条路，等这版抖动验证完再说。
2. 多行时横滑某一行，行是在窗口内平移，飞出会被窗口边界切一下，不再横穿整屏。
3. 每行单独的窗级模糊没有了，现在整窗一块磨砂。`setBlurRegions` 还没接，这是下一步。

## dev-256（测256，未发布）— 拆窗补 80ms 步进；下载行到点就收，通话只管自己常驻

17:34 同拍日志暴露的两条（用户已拍板）：

1. **拆窗零步进。** 整窗入场时，音乐/下载/消息三扇独立窗一直靠逐帧抄主窗 `p.x` 跟随，
   三扇窗同一帧（23.892）一起到位，等于没有 80ms 步进；而同一拍的小面板是 0/80/160/240。
   现在入场期建出来的拆窗改成各窗自己走 320ms 左入（位移=窗宽+16dp，与小面板同口径），
   第 N 扇延后 N×80ms，不再调 `startSplitXSync()`。
   - `CapsuleRowWindow.enterIn(delayMs, alphaOverride)`：新增 `selfEntering` 标记与 alpha 覆盖参数。
     整窗入场时 `show()` 克隆到的 `p.alpha` 是 0，`baseAlpha` 也就是 0，直接淡入等于 0→0
     （有窗没内容），所以由调用方显式传入 `windowBaseAlpha`。
   - `syncSplitWindowX()` / `syncSplitWindowAlpha()` 遇到 `selfEntering` 的窗直接跳过，
     否则仍会被主窗的逐帧同步拍回去。

2. **下载行被通话无限续命。** 原来 `downloadTimer` 到点先判 `blocksAutoCollapse()`，
   通话在就 3 秒后再看，一次通话能把下载行挂十几秒（日志里 23.6 排、40.580 才随整块收）。
   现在按口径：下载行和大胶囊停留同值（5s）到点就 `hideDownload("超时（内容留存）", keep=true)`，
   通话行只保证自己常驻（挂断才收），不再替下载行续命。

## dev-255（测255，未发布）— 冷启动音乐盘不再抢消息的镜

现象（16:55 日志）：消息胶囊（微信 ×5）在屏，11 秒后花突然变「胶囊形态 角标=0」，同一时刻又一次
`ENTRY 整窗入场 fromX=-1080`，紧接着 `SHOW 消息 ×5 音乐=true 高=121dp`（从 57dp 涨到 121dp），
5 秒后整块撤窗。用户看到的是「又被音乐盘重置了」。

根因：日志里 `RESTOR 13 条旧消息` 出现两次（16:55:17 与 16:55:29），说明进程/服务被系统重建过。
重建后 `IslandNotificationListener` 先被叫醒，`onListenerConnected()` → `startSessionWatcher()` 立刻把
「有会话在播」当成新事件，走 `showFromSession()` 新建大胶囊 → 整窗左入。而这一刻服务还没
`onCreate`，`IslandInbox` 还是空的，于是花角标掉成 0、消息组也被这次「入场」整体重置。

改动：
1. `onListenerConnected()` 里先 `IslandInbox.restore(this)`，让队列在监听器醒来的第一刻就是热的
   （`restore()` 自身有内容即返回，重复调用无副作用）。顺带修掉冷启动瞬间花角标显示 0 的问题。
2. `handleActiveSessions()` 的「还没有音乐窗，直接 showFromSession」分支加一道闸：队列里已有消息时
   这一次不抢镜，只记 `音乐盘 冷启动不抢弹` 链路；用户点花展开时仍走 force 通路，播放器照常展开。

效果：重启后队列里有未读消息 → 音乐盘不再自己弹一次盖住消息；队列空的时候音乐照旧自动弹。

## dev-254（测254，未发布）— 大胶囊动画/行为一致性排查 + 手势门槛统一

逐条对着代码核了一遍「大胶囊壳 / 拆窗行 / 小面板行」三条路径的动画与手势：

| 环节 | 大胶囊主窗 | 拆窗行 | 小面板行 | 结论 |
| --- | --- | --- | --- | --- |
| 整块入场 | 320ms Decel(1.55) + 果冻 230ms | 不自播，跟主窗 x 同步 | — | 设计如此 |
| 新增行入场 | rowEnter 320ms，无步进 | enterIn 320ms，N×80ms | 320ms，N×80ms | ⚠ 主窗行不排队 |
| 跟手门槛 | slop×0.5 | 整 slop | 整 slop | ❌ 已改 |
| 让位/补位 | shiftY 190ms Decel(1.5) | moveToAnimated 190ms Decel(1.5) | 190ms | ✅ |
| 上滑收起 | fadeUpRow 28dp / 230ms / α线性 | fadeUpOut 28dp / 230ms | 28dp / 230ms | ✅ |
| 上滑回弹 | springRowBack 140ms Decel(1.2) | 140ms Decel(1.2) | — | ✅ |
| 横滑跟手 | downOffset + horizontalAlpha | 同一组函数 | 同一组函数 | ✅ |
| 横滑门槛 | 96dp | 96dp | 96dp | ✅ |
| 整组右出 | rowsOutRight 230ms，70ms 步进 | exitRight 230ms，排在主行之后 | 230ms，base 70ms + 70ms 步进 | ✅ |
| 自动回收 | 5s（dev253） | 跟随行计时 | 5s | ✅ |
| 视频场景压暗 | 0.30 | 0.30（dev251） | 未跟 | ❌ 待定 |
| 点击 | 开应用 | 开应用 | 开应用 | ✅ |

本次只动第 3 行（明确不一致、且能一行改掉）：

- `attachSwipeDismiss()` 的手势门槛从 `slop×0.5` 改成整 `slop`，和 `CapsuleRowWindow`、
  `AppRowPanel.RowWindow` 完全同一套参数。以前同一组 4 条行里，主窗那行轻轻一碰就进跟手态、
  拆出去的行要拖两倍距离才动，看着像"有的行拖不动"。

留作待定的两条（不改，等口径）：

1. 主窗新增行 `rowEnter` 不带步进（delay=0），拆窗/小面板都按 80ms 排队；同一次刷新里如果一主一拆，
   主窗那行会先到。
2. 视频场景压暗只压大胶囊（主窗 + 拆窗），小面板行不压 —— 同一屏一半深一半浅。

签名同前：SHA-256 `58f60ad7…e9ac28`。MD5 `f9ed03ead461a9d22d82cd4f1afa5e46`。

## dev-253（测253，未发布）— 自动回收时间统一（一个值管大胶囊全部行）

以前同一个弹出现场里有三个节奏：音乐行 3 秒、消息行 5 秒、收纳面板 5 秒，
日志里就是「22.799 音乐行超时飞出，消息行还挂着」。这次收敛成一个值。

统一后的口径（`message_dwell_s`，默认 5 秒，范围 1~20）：

| 行 / 层 | 自动回收 | 到点动作 |
| --- | --- | --- |
| 消息行 | 停留时长 | 整块收起（常驻行在则只收本行） |
| 音乐行 | 停留时长 | 只收音乐行，其余行补位 |
| 下载行 | 停留时长 | 收起但**内容留存**，展开面板原样挂回 |
| 收纳小面板 | 停留时长 | 收起 |
| 通话行 | 不自动收 | 挂断才收 |
| 整组硬顶 | min(最后内容+2×停留, 诞生+20s) | 兜底收起（常驻行在则跳过） |

改动：

- `IslandPrefs.mediaCollapseMs` 不再读 `media_collapse_s`，直接读 `message_dwell_s`；
  旧键保留写入只为兼容宿主/旧版本。
- `CapsuleSwipe.AUTO_COLLAPSE_MS` 3000 → 5000；`DynamicIslandHook` / `IslandOverlayService`
  里两处 `EXTRA_CAPSULE_DURATION` 的 3000L 兜底改成引用它，免得宿主侧比 App 侧早 2 秒收。
- 设置页两个滑杆都改叫「大胶囊停留」，读写同一个键（音乐页 / 通知处理页两处入口、一个值）。
- 下载行补上自己的回收计时 `armDownloadTimer()`：以前 `showDownload` 错调了 `scheduleAutoCollapse()`
  （那是给音乐行排的），所以下载行实际上从来没有回收计时，只有被通话行挡住的现象。
  现在到点 `hideDownload("超时（内容留存）", keep = true)`；常驻行在时每 3 秒复检一次。

签名同前：SHA-256 `58f60ad7…e9ac28`。MD5 `3dd8b85819fa3950f806cbed69b847f6`。

## dev-252（测252，未发布）— 监听器重连不再重放旧通知

16:34 那段：`RESTOR 进程启动恢复 8 条旧消息` 之后 40ms，`STAGE 建窗开始 count=1` +
`SHOW 消息 pkg=com.android.alarmclock` —— 弹的是一条**早就收在队列里**的旧闹钟。

成因：监听器（重新）连上时，系统会为当前所有「活着的」通知回调一遍 `onNotificationPosted`。
这些不是新消息，是重连重放。以前没有任何闸门，于是每次进程重建都会把某条常驻通知当新消息弹一次。

修法（`IslandNotificationListener.isReplayAfterConnect()`，放在 handle 最前面，通话/音乐/导航/消息四条分支之前）：

- `onListenerConnected()` 记 `connectedWallAt`；
- 三条同时成立才判重放：① 在连接后 3 秒窗口内 ② `sbn.postTime` 比连接时刻早 800ms 以上
  ③ `IslandInbox.contains(pkg, title, text)` 已经有它；
- 第三条是关键：断线期间积压、还没进队列的真实消息不会被吞，照常收纳弹窗；
- 命中时只记一行 `重连重放（Ns 前发布，队列里已有），不重弹`，不进队列、不建窗、不动计时。

配套：`IslandInbox.contains()` 按 包名 + 标题/正文 认（进程重启后 `notifKey` 不落盘，只能这样认）。

签名同前：SHA-256 `58f60ad7…e9ac28`。MD5 `d02b9611ad372fd4527fae46fcf20575`。

## dev-251（测251，未发布）— 拆窗 x 跟随不再依赖动画回调 + 面板不再"刚露头就收"

14:24 日志出现两条新指纹：

1. `SPLIT … x=-1080`：拆窗确实是在主窗还在屏外时建的（测250 没白加这条日志）。
   但同一段日志里还有 `ENTRY 入场闸门｜bigCapsuleEntering 超时强制放行` —— 说明入场动画的
   `onEnd`（果冻收尾）没跑到，而测250 的 x 跟随只挂在 `onFrame/onEnd` 上：
   回调一丢，拆窗就永久停在 x=-1080。本次改为**不依赖动画回调**：
   `startSplitXSync()` 起一条 16ms 的循环，入场期每帧抄一次主窗 `p.x`，
   直到 `bigCapsuleEntering` 落下或约 480ms 用完，收尾时补一次 `ENTRY 拆窗对齐 x=… 扇=N`，
   下次日志能直接看到对齐结果。

2. `API 小面板收起（计时）` 出现在面板打开后仅 0.8s（39.06 开 → 39.87 收）：
   `CapsuleCountdown.showPanel()` 用 `panelAction != null` 判断"本轮已排过"，
   可上一轮收尾只 `cancelTimer()` 没清 `panelAction`，于是这一轮拿到的是一条**已过期**的 deadline，
   `had=true` 又跳过了 `restart()`，面板刚上移到位就被带走。改为 `had` 同时要求 `isPending()`，
   计时器不在就以全新一轮起跑。

签名同前：SHA-256 `58f60ad7…e9ac28`。MD5 `749b35b5efc56f6bea95f93d5d87a433`。

## dev-250（测250，未发布）— 拆窗「在屏外」：整组横向位移同步（这才是空带的真因）

截图对上了：顶部只有通话那一行，下面 423 / 599 / 775 三个槽位是空的，日志里 `SPLIT` 却一条不缺 ——
窗建起来了、槽位也算对了，**窗在屏幕外**。

`CapsuleRowWindow.show()` 用 `x = p.x` 克隆主窗参数。整窗入场时主窗 `p.x` 是 `targetX - 屏宽`（≈ -1080）：

- 入场开始前建的拆窗：克隆到静止 x，看着正常，但主窗一开始滑，它就留在原地（壳动、内容不动）；
- 入场途中建的拆窗：克隆到 -900 附近，主窗滑回 0，它**永远停在屏幕左侧之外** ——
  看不见、却照常占槽位、照常参与让位计算，于是顶上只剩 1 行、小面板被压到 956，「中间空一大块」。

改法（整组当一块刚体滑）：

- `CapsuleRowWindow` 新增 `setWindowX(x)` / `windowX()`。
- `MediaIslandView.syncSplitWindowX()`：把主窗当前 `p.x` 抄给所有拆窗。
- 三处驱动：整窗入场首帧（主窗被搬到屏外时把拆窗一起摆过去，避免它们先露一下再被拽走）、
  入场每帧的 `onFrame`（和主窗同一条曲线、同一帧）、入场收尾。
- 建窗时若正在入场，直接 `setWindowX(p.x)` 对齐当前动画位置。
- `SPLIT` 日志加 `x=`，下次一眼能看出这扇窗是不是又在屏外。

顺带：上一版只对了槽位和 alpha，所以日志看着"全对"而屏上仍然空 —— 这次的判据是**截图里那几个 y 上到底有没有东西**。

签名同前：SHA-256 `58f60ad7…e9ac28`。MD5 `8787caa6e87e5e858981208218c66533`。

## dev-249（测249，未发布）— 拆窗槽位顺序冻住（测248 只修了一半）+ 拆窗透明度兜底 + 静音自愈噪声

14:11 那段日志（测248）里 `SPLIT 下载行 y=423` 与 `SPLIT 音乐行 y=423` 依旧重叠，说明测248 那条改法不够：

- 测248 只是把「主行 + rest」。改成按 `panelRows()` 固定顺序排，但**主行本身还是每次调用现算的
  `mainRow()`**。逐槽挂窗时行会被搬出主窗，`musicRowVisible()` 会短暂变 false，
  `mainRow()` 就在音乐 / 下载之间来回翻：先算音乐是主行 → 下载落第 1 槽 y=423；
  下一扇算下载是主行 → 音乐也落第 1 槽 y=423。槽位顺序"看起来"固定了，实际每次重算。

本版把顺序**冻住**：

- 新增 `splitOrder` 快照 + `buildSplitOrder(occupant)`，在 `reconcileSplitSlots()` 开头算一次，
  本轮所有 `attachSlot` / 换位都用同一份，中途谁挂窗都不再改口。
- `splitYFor()` 只查快照；行不在快照里（极端兜底）就排到末尾，绝不回落到第 0/1 槽。
- 已有窗换位分支 `win.setAlpha(p.alpha)` 同样会在入场途中把窗刷成透明，改为入场期一律基值。

透明度兜底：

- 新建拆窗除了入场期给 `windowBaseAlpha`，非入场期若克隆到的 `p.alpha < 0.99` 也拉回基值
  （主窗可能还留着上一次退场的残留透明度）。
- `syncSceneAlpha()` 视频场景压暗时，`splitWins` 一起压 —— 它们是各自独立的窗口，
  不跟主窗 relayout，以前会出现"主窗暗了、下面几行还是亮的"。

日志降噪：

- `selfHealCountdown()` 加 `if (callShowing) return`：通话行常驻时整组本就不回缩（设计如此），
  补排只会被立刻 PAUSE，之前每 2 秒刷一对 `SCHED 音乐计时 / PAUSE 常驻行=通话` 把日志刷满。

签名同前：SHA-256 `58f60ad7…e9ac28`。MD5 `88cb554b7b26186a6d83ff5f355c0732`。

## dev-248（测248，未发布）— 4 大 + 4 小：拆窗槽位不再打架、拆窗不再隐形但占位

14:06 那版日志把「中间空一大块」的两个根因都摆出来了：

1. `SPLIT 下载行独立窗 y=423` 与 `SPLIT 音乐行独立窗 y=423` 两扇窗**同槽重叠**。
   `splitYFor()` 原来用「主行 + 其余行 indexOf」，而 `mainRow()` 会随谁先挂窗而变：
   音乐挂窗时以为下载是主行、下载挂窗时以为音乐是主行，两边都把自己算成第 0 槽之后的第一个，
   都落到第 1 槽 y=423。后挂的那扇把前一张整个盖住，看起来就是少一行。
   改为按 `panelRows()` 的固定顺序（通话 → 音乐 → 下载 → 消息 → 导航，主行强制第 0 槽）算 index，
   槽位不再互相依赖对方的判定结果。

2. 拆出去的独立窗是**透明的**，却还占着位置。
   `CapsuleRowWindow.show()` 里 `alpha = p.alpha` 从主窗参数克隆，整窗入场途中主窗 `p.alpha` 还在 0 附近，
   克隆出来的拆窗就是 `alpha=0`：看不见、但让位和窗高都按它算，于是顶部 4 大 + 底部 4 小之间空出整块。
   新增 `syncSplitWindowAlpha()`：整窗入场收尾（jelly 结束 / 让位放行）时把所有拆窗 alpha 拉回
   `windowBaseAlpha`；`attachSlot()` 在 `bigCapsuleEntering` 期间建出的窗直接给 `windowBaseAlpha`，
   不再等一个永远不会来的回调。

附带：拆窗槽位计算改为只排「没在退场」的行（`isLeaving`），退场中的行不再占槽。

签名同前：SHA-256 `58f60ad7…e9ac28`。MD5 `a0d776ead8d3dcee51c1bb04c785026e`。

# 气泡胶囊 · 变更记录

## dev-247（测247，未发布）— 测试台中间那片空白改成实时链路日志，左上角加「复制 / 清空」

- 测试页中间原来是一块纯留白，现在嵌了一屏**实时链路日志**：`IslandTapDiag.formatTimeline(40)`，700ms 刷一次，内容变了才重绘并自动滚到底，连续重复事件按 `×N` 合并。
- 左上角两个圆角小键：**复制**把最近 80 行链路写进剪贴板（贴到聊天里就是纯文本）；**清空**只清链路日志，不动测试数据。
- 右上角原来的「清空测试数据」改名「清空数据」，避免和日志的「清空」混淆。
- 日志正文用等宽字体，长细节仍按原有口径截断，方便一行一条读。

## dev-246（测246，未发布）— 大胶囊和小面板之间空一大截：让位按"理论行数"算了

- 现象：点「4 大 + 4 小 同拍」后，大胶囊只剩通话一行，小面板却停在 4 行的高度下面，中间空出一条大留白。
- 根因两处：`DockBus.bigPanelHeightDp` 用 `panelHeightDp()`（可见行数的理论高度）而不是屏幕上的真实底边；`hostPanelY()` 又把 dp 估算和实测底边取 `maxOf` —— 估算滞后时反而把面板顶得更低。
- 修：`syncWindowHeight()` 改成「主窗真实底边」与「所有还活着的拆窗底边」取最大值，`bigPanelBottomPx` / `bigPanelHeightDp` 都从它来；`hostPanelY()` 改成实测优先（`byBottom` 有值就只用它，dp 估算只作兜底）。
- `visibleRowList()` 补 `visibility == VISIBLE`：行已经 GONE、业务标记还没落的那一帧，不再把看不见的行算进窗高。
- `detachSlot()` 真摘掉一扇拆窗后 `post` 一次 `syncWindowHeight` + `onMediaLayoutChanged`，小面板立刻跟上，不会留在"这扇窗还在"的旧位置。

## dev-245（测245，未发布）— 横滑通话仍然取消下载：真因是可变 extraTap 被 230ms 后才读

- 测244 的槽位命中是对的（日志 `DOWN row=CallCapsuleRow` 证明按对了行），但松手后仍是 `HIDE 下载行 原因=横滑取消`。
- 真因：`flyRowOutScreen(row, dir) { when (extraTap) { … else -> 下载 } }` 是个 230ms 后才跑的回调，而 `extraTap` 在启动动画的同一帧就被清成 `EXTRA_NONE` —— 回调到点读到 NONE，落进 `else`，把下载当成默认行取消了。
- 修：启动动画前把行类型抓成常量 `val tapNow = extraTap`，回调只看常量；`else` 分支改成不碰任何业务，只记一条 `横滑飞出但没有行类型`，不再默认成下载。
- 复测判据：按通话行横滑过 96dp → 日志应是 `HIDE 通话行 原因=横滑挂断`，下载行必须原样留着。

## dev-244（测244，未发布）— 命中按槽位算（点通话不再删下载）；行缝里的触摸归最近一行；测试通话自动挂断

- 「点通话、删下载」根因：下行命中用每行 View 的 `getLocationOnScreen` 边界，整窗高度从 58dp 拉到 250dp 的那几帧里行的 top/bottom 还是旧值，手指按在通话的视觉位置上命中的是下载行。改成 `resolveRowAt()`：行等高、行距固定、竖排顺序恒定（通话→音乐→下载→消息→导航），按槽位 y 直接算第几行，只把 `translationY` 算进去，完全不信旧 bounds。
- 落在两行之间的缝里时按距离归给最近一行（超过一整行才算没命中）。以前缝里的触摸落到 `row=FrameLayout`，上滑不收起、横滑没反应 —— 就是"有时能滑走、有时滑不动"。离得远时仍归音乐行，保住整窗拖拽手感，但不触发任何附加行业务。
- 测试台电话改成 12 秒自动挂断（满载键 15 秒）：常驻行=通话会把整组自动回缩一直挡住，测后面几种胶囊时全被它卡住。
- 日志文案修正：小面板行的"第N行"改成从 1 数（原来打的是 0 起算的 order，看着像第一行就从 80ms 起跑，其实第 1 行是 0ms）；"位移=窗口内"改成"整窗"，实际动的是窗的 `lp.x`；幽灵手势那条不再写死"上滑"。

## dev-243（测243，未发布）— 胶囊测试台：六种胶囊各一键，外加「4 大 + 4 小同拍」

- 新增「胶囊测试台」页面（设置 → 工具 → 🧪 胶囊测试台），底部七个键：音乐岛胶囊、下载胶囊、新消息大胶囊、电话胶囊、应用小胶囊、联系人小胶囊、4 大 + 4 小 同拍。
- 所有按键都发给 `IslandOverlayService` 的 `ACTION_TEST_CAPSULE`，由服务端调真实渲染器（`MediaIslandView` / `AppRowPanel` / `DockBus`），测的就是线上那套窗和动画，不另造测试窗。
- 音乐岛用模块自己进程里的真 `MediaSession`（假歌名 + 随机歌手 + PLAYING），从 `MediaSessionManager` 取回控制器后走 `showBest`，与真机播放同一条链路；通知使用权没开时自动退回消息胶囊。
- 假数据统一带 `【测】` 前缀，正文是 5 位随机数字；`IslandInbox.removeTagged()` 只清这些，真实通知一条不动（页面右上角「清空测试数据」）。
- 「4 大 + 4 小 同拍」：音乐 / 通话 / 下载 / 消息四行大胶囊进同一扇窗，同时铺 4 个应用 × 每个 4 个联系人，`DockBus.panelEntryDelayMs = 0` 让小面板行与大胶囊同拍起跑，专门验「所有胶囊统一左入」。
- 测试假消息也按标题分人（`IslandMessage.isTest()`）：淘宝、美团这种非聊天包在测试台上也能拆出 4 个联系人胶囊，不影响真实通知的会话归并。

## dev-242（测242，未发布）— 旧岛窗停用收口；拆窗入场错峰；让位时长统一

- 旧岛窗（`IslandView` 那扇实心 #0A0A0C 窗）加总闸 `IslandPrefs.legacyIsland()`（key `legacy_island_window`，默认关）。三条建窗路径全部受它管：`showLatestMessageForFlower()` 的"API 关 + 无宿主"分支、`renderLocal()` 的本地兜底、`showFlower()` 的花兜底。关着时只写一条链路 `已停用，跳过建窗`，不再造窗。
- 删掉没有任何调用方的 `IslandBridge.preview()`（23 行）。预览胶囊早就由大胶囊面板自己画，这个入口是上一版重构留下的死代码。
- 拆出的独立行窗以前同帧硬出现：现在 `CapsuleRowWindow.enterIn(delayMs)` 支持延后起跑，`reconcileSplitSlots()` 每轮从 0 计数，第 N 扇延后 `N × 80ms`，和主窗逐行左入同一个步长。
- `CapsuleRowWindow.moveToAnimated()` 的默认时长从写死的 `190L` 改回 `CapsuleSwipe.Y_SHIFT_MS`（数值一样，但以后调一档就是全局面板、拆窗、旧岛窗一起变）。

## dev-241（测241，未发布）— 下载行上滑不再"淡完再右飞"；exiting 标记不再卡死

- 下载行 / 消息行 / 音乐行上滑过门槛后，`fadeUpRow` 已经把行（独占时整扇窗）淡到 0，随后的 `hide()` 又走了一遍整窗右出 —— 视觉上"先淡没、再有一颗空壳滑走"。三处 onEnd 回调前补 `exitAnimatedBeforeHide = true`。
- `hide()` 的 `if (exiting) return` 会把状态永久锁死：右出动画没回调、而窗已被别的路径摘掉时，兜底那条 `root === view` 判 false，标记永远 true，之后所有 `hide()` 直接被挡（表现：点花不弹、收也收不掉）。现在 `root == null` 时当场清标记，兜底分支也补 `else` 清标记。
- 点花被去重/去抖丢弃时补链路：`点花被去重丢弃（距上次 Xms，阈值 700ms）`、`点花被 280ms 去抖丢弃（距上次 Xms）`。

## dev-240（测240，未发布）— 注入侧问题预检：手势口径先对齐

- 注入胶囊上滑门槛写死 `12dp`（App 侧是 110×0.4≈44dp）：轻碰就收，两套手感完全不同。改 `CapsuleSwipe.upDismissPx`。
- 注入胶囊只跟横向，纵向没有跟手也没有回弹：补 `translationY` 跟手 + `CapsuleSwipe.upAlpha`；过门槛用 `fadeUpRow` 从当前位置上浮淡出，不过门槛 `SPRING_BACK_MS` 回弹。
- `collapseToFlower(alreadyFaded)`：已经淡到 0 的不再"从 1 亮一下再右滑"。

## dev-239（测239，未发布）— 花"消失"：展开动画取消后没复位缩放

- 根因候选（App 纯自绘路线）：`FlowerView.setPill(false)` 只 `revealAnim?.cancel()`，没把 `revealScale` 复位。动画被打断在半路（最小 0.18）后，之后每一帧都按那个比例横向压扁画 —— 窗在、诊断显示"本地花窗=在"，屏上却是极窄一条或看不见。
- 修：`setPill(false)` 取消后把 `revealScale = 1f`；新增 `revealStuck()` / `finishReveal()`。
- `DockBus.ensureFlowerVisible()` 体检追加一项「展开动画卡在半路（花被横向压扁）」，命中就 `finishReveal()` 自愈并写链路。

## dev-238（测238，未发布）— 花体检：窗在但看不见时说清原因

- 新增 `DockBus.ensureFlowerVisible()`，由花看门狗（2.5s）每轮调用：只在"不健康"时写链路，正常不刷屏。
- 判据四项：`isAttachedToWindow` 假 / 窗或视图 alpha < 0.99（顺手修回 1）/ 整朵落在状态栏高度以内（2038 窗在状态栏之下）/ 窗跑到屏外或 `visibility != VISIBLE`。
- 日志形如 `FLOWER 花 花在屏上但看不见：… 位置=(x,y) WxH 角标=… 音乐=… 接管状态栏=…`。

## dev-237（测237，未发布）— 动画统一归口：注入胶囊/控制面板并入同一套

- 新增 `CapsuleAnimator.viewIn / viewOut`：普通 View（画在别人视图树里的胶囊）的统一左入 / 右出，位移 + `enterAlpha`/`exitAlpha`，时长取 `ENTER_MS`/`EXIT_MS`。以后这类胶囊不用再手写曲线。
- 注入胶囊 `StatusBarIsland.show` 改为 `viewIn`；`collapseToFlower` 从「纯 alpha 淡 230ms」改为 `viewOut` 右出 —— 以前只有它原地消失。
- 控制面板 `ControlPanelView.hide` 从「160ms 纯淡出」改为整窗 `bulletOut` 右出 230ms；入场沿用左入（`ENTER_MS` + `enterAlpha`）。
- `InboxPanelView` 让位 190ms 改用 `CapsuleSwipe.Y_SHIFT_MS`；`FlowerView` 展开 240ms 改用新增 `CapsuleSwipe.FLOWER_REVEAL_MS`。
- 归口后：入场一律左入（自身宽 + 16dp 起跑、320ms、`enterAlpha`）；出场一律右出（230ms、线性位移、`exitAlpha` 前 30% 不淡）；纯纵向让位走 `Y_SHIFT_MS`。

## dev-236（测236，未发布）— 右出空壳：音乐行先被清空再滑窗

- 根因：`hideMusicOnly()` 的顺序是 `resetRow(musicBlock)` 清字 + `musicBlock.visibility = GONE`，**之后**才判「整块只剩这一行」→ `hide()`。于是右出那 230ms 滑出去的是已经抹掉内容的壳。
- 现在先判 `musicIsLastRow`（`panelRows()` 只有它），命中就跳过清行/置 GONE，直接 `hide(keepMessage=false)`：窗口带着封面、歌名、副标题一起右出，清理统一留到 `teardown`。新增日志 `HIDE 音乐行 原因=… 唯一行→整窗带内容右出`。

## dev-235（测235，未发布）— 右出摘窗兜底 + 上手就崩的防护

- `hide()` 新增 `exitFallback`：230ms 右出若被别处 cancel（ValueAnimator 不回调 onEnd），`exiting` 会永远停在 true、窗永远不摘，后续所有 hide 都被 `if (exiting) return` 挡掉。现在 `EXIT_MS+240` 兜底强制摘窗，并记 `右出动画未回调，兜底摘窗`。
- `teardown()` 全段包 `runCatching`：抛异常不再带走进程，改成链路里一条 `CRASH 大胶囊 摘窗抛异常 类型: 信息`。
- 已经被上滑淡到 alpha≈0 的窗不再走 230ms「空壳右滑」（看不见的滑），直接摘窗。

## dev-234（测234，未发布）— 右出「先动后淡」，修起步闪一下 + 空壳

- 新 `CapsuleAnimator.exitAlpha(f)`：前 30% 保持全不透明，之后才 1 → 0。以前 f 一有值就开始掉，位移还在起步（前几帧几乎没挪）、颜色已经暗一截，观感就是「先闪一下再滑走」。
- 三处右出统一用这条曲线：`rowsOutRight`（大胶囊逐行）、`CapsuleRowWindow.exitCurve`（拆窗行）、`AppRowPanel.RowWindow.exitRight`（小胶囊行）。
- `CapsuleRowWindow` 右出补 `interpolator = null`（默认 AccelDecel 前 1/4 位移几乎为 0，看着就是"只淡不动"）；小胶囊右出从 `Accelerate(1.15)` 改线性。
- `exitRowsThenFinish` 右出前把主窗各行 `alpha` 拉回 1、translation 归零，避免入场/手势留下的半透明让「壳在滑、字没了」；新增日志 `ENTRY 大胶囊 右出 rows=… alpha=…`。

## dev-233（测233，未发布）— 修复新消息撞入场把大胶囊卡在半路

- 根因：`startEnterAnimation()` 开头无条件 `enterAnimator?.cancel()`。入场途中又来一条消息（`show()` 再走一次入场）时，正在跑的 `bulletIn` 被 cancel，`p.x` 就停在插值到的那一帧，窗永久停在半路 —— 日志里 `整窗入场 fromX=-1080 → 0` 之后再没有任何落位记录。
- 现在：同一扇窗已经有入场在跑就直接返回（记 `已在入场，忽略重复起跑`），不再掐断重来；内容照常刷新，位移继续走完。
- 新增 `enterGuard`：起跑后 `ENTER_MS+200` 检查 `p.x` 是否等于目标，不等就压到最终 x 并记 `入场未到位 x=… 目标=…，兜底落位`。正在拖（`gestureActive`）、正在退场（`exiting/closing`）时不动。
- 手指入场途中按下：退出取消前先记 `入场被手指打断 x=…`。

## dev-232（测232，未发布）— 退场按动作分派：上滑上浮淡出、自动/跳转右出

- 新增 `exitAnimatedBeforeHide`：进 `hide()` 之前退场动画已经演完的路径（逐行右出 `exitRowsThenFinish`、整窗原地淡出 `fadeOutPanel`）不再被 dev-231 的整窗右飞重复播一遍 —— 否则「先淡没、再滑一遍空壳」。
- `fadeOutPanel` 三条提前返回（窗已摘 / 已淡到 0）也补上该标记。
- 分派口径确认：上滑过门槛（110dp×0.4=44dp）→ 上浮 28dp + 淡出 230ms；没过 → 140ms 回弹原位（整窗跟过手就整窗回）。自动回缩、点主体跳应用 → 逐行右出（每行错开 `ENTRY_STEP_MS=80`）。小面板点应用/会话 → `exitRight` 逐行右出，同一节奏。

## dev-231（测231，未发布）— 大胶囊收起补「右出」退场

- `MediaIslandView.hide(keepMessage)` 以前把各行置 GONE 之后直接 `detachWindow(view)`，屏上就是「啪一下没了」。现在整窗（含玻璃背景）用 `CapsuleAnimator.bulletOut` 从当前 x 滑到屏右外，`EXIT_MS=230ms`，到位才摘窗、才落花。
- 新增 `windowExitAnimator`（与行自己的 `exitAnimator` 分开，互不抢字段）与 `@Volatile exiting`；退出期间 `hasWindow()` 一律回答 false，外面按「已经不在」处理，不用等这 230ms。
- `hide()` 开头加 `if (exiting) return`：230ms 内重复收起不会起第二段退出动画。
- 链路新增 `ENTRY 大胶囊 整窗右出 fromX=… → …`。

## dev-230（测230，未发布）— 入场间隔统一成 80ms，大小胶囊一条流水
- **口径**：不管大胶囊、还是小面板里的每一行，相邻两枚的**起跑时间差都是 `CapsuleEntry.ENTRY_STEP_MS = 80ms`**，方向都是左入、时长都用 `ENTER_MS = 320ms`。
- **改掉两种节奏**：以前大胶囊 → 小面板第一条差 320ms（等整段入场跑完），小面板内部才 70ms —— 一大一小两套拍子。现在 `DockBus.panelEntryDelayMs = ENTRY_STEP_MS`，大胶囊落地后只隔一拍就轮到第一条小胶囊。
- **大胶囊内部也依次**：`CapsuleAnimator.rowEnter/rowInX` 增加 `delayMs`；大胶囊里第二条行（消息行）改成晚一个 `ENTRY_STEP_MS` 起跑，不再和音乐行同一帧冒出。
- `CapsuleSwipe.CASCADE_STAGGER_MS` 继续转发 `CapsuleEntry.ENTRY_STEP_MS`，列表侧不用再各写一份。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测230.apk」。

## dev-229（测229，未发布）— 入场时壳和内容必须一起动（玻璃在窗背景，只淡内容就剩空壳）
- **现象**：小面板展开时先出现几个**空胶囊壳**（只剩玻璃圆角、左边一个「…」），内容随后才淡进来。
- **根因**：玻璃不是画在内容上，而是**窗背景**（`w.setBackgroundDrawable(GlassStyle.windowPill(...))`）；而入场淡入只写 `container.alpha`、位移只写 `row.translationX`。于是壳（窗背景）稳稳停在落点、alpha 恒 1，内容才从左边慢慢滑进来 —— 两者天然分离。
- **改法**：入场一律**整窗**动：位移走 `lp.x`、透明度走 `lp.alpha`（整窗，含背景），`container.alpha` 固定 1（避免 α² 发灰），曲线仍是 `CapsuleAnimator.enterAlpha`。
  - 小面板行窗：普通入场与层切换两条都改成整窗 `lp.x + lp.alpha`；
  - 大胶囊整窗：`bulletIn` 增加 `windowAlpha` 参数，走 `p.alpha`；首帧同时把 `p.alpha = 0`、`view.alpha = 1`，不再在落点先留一层空壳；
  - 大胶囊拆出的行窗本来就是 `a.alpha`（整窗），无需改。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测229.apk」。

## dev-228（测228，未发布）— 花窗"看得见点不动"自愈 + 大胶囊建窗分段日志
- **链路判读**：`10:42:36.236 整窗入场` → `36.237 HEIGHT` → `36.238 SHOW 消息` → `36.238 SCHED 调度成功` 之后**整条链路就断了**：既没有 `ENTRY 大胶囊 已入场`，也没有 5 秒后的 `HIDE 音乐行/大胶囊`，说明断点就在「大胶囊建窗 → 入场」这一小段，或进程直接没了。
- **加分段心跳**：`STAGE 大胶囊 建窗开始 hadWindow=… count=… user=…` / `STAGE 大胶囊 建窗返回 ok=…`，并把建窗整段包进 `runCatching`——抛异常时记 `CRASH 大胶囊 建窗抛异常 <类名>: <消息>` 并当作"没起来"回落，不再把整块胶囊盘一起带走。
- **花窗触摸自愈**：看门狗原来只判断"花在不在屏上"，花带 `FLAG_NOT_TOUCHABLE` 躺在屏上时它认为一切正常 → 点什么都没反应（就是"没法点击"）。现在每 2.5s 调一次 `DockBus.ensureFlowerTouchable()`：不在调整页（`adjustMode=false`）却还带着 NOT_TOUCHABLE，就地清掉并记 `FLOWER 花窗不可点：清掉 NOT_TOUCHABLE`。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测228.apk」。

## dev-227（测227，未发布）— 行入场改成「窗口内左入」，消掉屏左那一竖排半截胶囊
- **截图里的现象**：小面板的行还在入场时，屏幕最左缘会出现一竖排半截圆角灰条（每行露出 ≤56px），几行错峰叠起来像残影/脏点。
- **成因**：普通入场走的是**整扇窗**从屏外滑进来（`lp.x: -(窗宽+16dp) → 0`）。窗宽 880、屏宽 1080，滑到一半时窗的右边缘正好停在屏内 56px 处，于是每扇窗都在屏左缘露出 56px 的圆角 + 18% 透明度，错峰一叠就是一竖排。
- **改法**：窗口**不动**，只把行内容推到**窗口左边界外**（`row.translationX = -(窗宽 + 16dp) → 0`），由窗边界自己裁掉。视觉上仍是整条从左滑进来（位移 880px，看得见），但屏左缘不会再有任何露出。层切换那条（`offScreen`）保留整窗从屏外飞入——那是「旧行右出、新行从屏外左入」的专属观感。
- 链路文案跟着改：`方向=左入 位移=窗口内 880px 时长=320ms`。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测227.apk」。

## dev-226（测226，未发布）— 修「首行最后才入场」：起跑延时整轮只读一次
- **链路里的证据**：`第0行 起跑=300ms` / `第1行 起跑=70ms` / `第2行 起跑=140ms` … —— 第 0 行反而最晚，等于从上到下的顺序从第 2 行才开始，最上面那行最后冒出来。
- **成因**：`DockBus.panelEntryDelayMs` 写在每行的 `enterIn` 调用处，`.also { panelEntryDelayMs = 0L }` 读完即清零。于是只有第 0 行拿到 300ms，后面 7 行全是 `0 + order*70`。
- **改法**：延时在 `rebuild()` 开头**整轮读一次**存进 `entryLead`，行内只用它 —— 第 0 行 = `entryLead`、第 i 行 = `entryLead + i*70`，严格从上到下。
- 延时值同时改准：`CapsuleSwipe.ENTER_MS`（320ms，= 大胶囊整窗入场时长），不再多叠一个 `GAP`。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测226.apk」。

## dev-225（测225，未发布）— 消掉大胶囊与小胶囊之间的空拍
- **现象**：点花后大胶囊左入，落定后明显空一拍，小面板的行才开始动。
- **成因**：时间轴是串行的——第一步等 `ENTER_MS + GAP`（360ms）才走第二步，第二步才开始**建**面板；而建 5 扇行窗本身要 ~300ms（链路：对账 14.942 → 挂窗后 15.006），建完行还要等 `leadMs`。所以从大胶囊落定（≈0.32s）到第一行起跑（≈0.66s），中间白等约 340ms。
- **改法**：拆开"建窗"和"起跑"。
  - 时间轴第一步改为**不留间隔**（`gapAfterMs = 0`），小面板的建窗立刻与大胶囊的入场并行开始——此时行都在屏外（`lp.x = -(窗宽+16dp)`、alpha 0），看不见，不会抢戏。
  - 行的左入改用 `DockBus.panelEntryDelayMs`：点花时设成"大胶囊落定时刻" = `ENTER_MS + GAP = 360ms`，行按这个延时起跑，首行 `order=0`，之后每 70ms 一行。
  - 上面**没有**大胶囊内容时（`bigEntered=false`）这个延时直接设 0，面板立刻起跑，不凭空等 360ms。
  - `AppRowPanel`（API 行窗）与 `InboxPanelView`（回落整块面板）两条路都读这个延时，读完即清零，不影响后续普通新增行。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测225.apk」。

## dev-224（测224，未发布）— 入场位移放大到「整条宽度」、时长 260→320ms、入场曲线收成一处
- **为什么以前看不到"左入"**：位移只有 16dp（`rowEnter` 里还 `coerceAtMost(w*0.25f)` 兜了一层），320dp 宽的胶囊在 260ms 里只挪 16dp ≈ 0.06dp/ms；更糟的是入场曲线起点 alpha = 0，前 42%（109ms）几乎全透明 —— 这段位移等于空跑，最后一眼就是"凭空淡入"。**不是时长的问题，是位移太小 + 起点透明。**
- **起点改成窗口左边界外**：位移 = 自身宽度 + 16dp（`CapsuleAnimator.enterFromPx()`）。大胶囊整窗本来就是 `目标 x − 屏宽`，保持不变；行窗 / 小面板行窗 / 注入版列表 / 宿主注入胶囊 / 控制面板全部改成整条宽度起跑，真的"从左边缘滑进来"。
- **时长 260 → 320ms**（`CapsuleSwipe.ENTER_MS`）：位移放大后 260ms 太急（≈1.2dp/ms），320ms 才看得清这一段。
- **入场 alpha 曲线统一**：原来 9 份内联的 `0.12/0.72/1` 曲线（`bulletIn`、`rowInX`、`CapsuleRowWindow.enterCurve`、`AppRowPanel`×2、`InboxPanelView`×3、`StatusBarIsland`、`ControlPanelView`）全部换成 `CapsuleAnimator.enterAlpha(f)`，并把起点从 0 提到 **0.18**（0.18 → 0.62@30% → 0.94@75% → 1），滑入过程始终看得见。
- 链路里 `ENTRY 行入场` 现在带真实位移与时长：`方向=左入 位移=整窗(880+16dp) 时长=320ms`。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测224.apk」。

## dev-223（测223，未发布）— 全部入场统一"左入"（补齐宿主注入胶囊、控制面板）
- 逐处核对了所有入场路径，方向口径统一成**左入 260ms + 同一条 alpha 曲线（0→0.12→0.72→1）**，位移量 `ENTER_FROM_GAP_DP=16dp`、`DecelerateInterpolator(1.55)`：
  - 大胶囊整窗（`MediaIslandView.startEnterAnimation → bulletIn`，起点 = 目标 x − 屏宽）✓ 本来就对；
  - 大胶囊里的音乐行 / 消息行 / 附加行（`CapsuleAnimator.rowEnter`，起点 −16dp）✓；
  - 大胶囊拆出的独立行窗（`CapsuleRowWindow.enterIn`，起点 = 落点 −16dp）✓；
  - 小面板行窗（`AppRowPanel.RowWindow.enterIn`，普通 −16dp / 层切换整窗从屏外左）✓；
  - 注入版小胶囊列表（`InboxPanelView` 两处 −16dp / 层切换整窗）✓。
- **修掉两处不是左入的**：
  1. 宿主注入的大胶囊（`StatusBarIsland.show`）原来是 `alpha 0→1 + scale 0.86→1`，方向感全无 —— 改成 −16dp 左入 + 同一条 alpha 曲线、260ms；位置页连续预览仍然只更新不重播。
  2. 控制面板（`ControlPanelView.show`）原来是整块 alpha 淡入 —— 改成 −16dp 左入 + 同一条曲线。
- 未改、需你确认的一处：旧岛窗（`IslandView.startExpand`，注入回落用的老窗口）是「圆圈铺开成胶囊」的形态动画（宽高从 26dp 圆长到目标宽），没有横向位移。它不是"从某方向进来"而是"花长成胶囊"，强行叠 16dp 左移会和花的落位打架，先留着。
- 出场侧一并核对：`exitRight`（行窗 / 小面板 / API 行窗）、`bulletOut`、`rowsOutRight`、`InboxPanelView` 的 `toX = 屏宽` 全部是**右出**，无反向。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测223.apk」。

## dev-222（测222，未发布）— 入场顺序改成一条流水（大胶囊左入 → 首行紧接着 → 逐行往下）+ 入场链路可查
- **去掉首行预备拍**：小面板首次展开时每一行都挂着 `CASCADE_LEAD_MS=90` 的预备拍，大胶囊落定后还要空等 90ms 第一行才动，看着像"上面停了、下面才补出来"。首次展开改成第一行 `leadMs=0`，大胶囊一到位就紧接着左入，之后按 `ROW_STAGGER_MS=70` 一行一行往下走。
- **方向与顺序进链路**：新增 `ENTRY 大胶囊｜整窗入场 fromX=… → … 方向=左入 让位锁=…`、`ENTRY 行入场｜第N行 y=… 起跑=…ms 方向=左入 位移=…dp`。以前只有 `对账 n=5 新=5`，看出一行到底是左入还是硬出现、是依次还是齐发全靠猜。动画被关掉时会额外注明"（动画已关：直接到位）"。
- 步骤名跟着改：`大胶囊左入` / `小面板逐行左入`（原来写"右入"，方向其实是左入，名字对不上容易误判）。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测222.apk」。

## dev-221（测221，未发布）— 滑杆微调（按下不跳 + 步进键）、入场时间轴统一
- **按下不再跳值**：`IslandSlider` 原文是 `ACTION_DOWN -> update(event.x)` 按手指绝对位置直接算值，0.5dp 一档之后一屏 480 格，手指一碰就窜三五档 —— 这就是"按上去一直跳、对不准"的根。现在按下只记锚点（`anchorX` / `anchorProgress`），手指横移超过 3px 才开始跟手，且跟手走**相对**增量：`步数 = 位移 / 每格像素`，每格至少 3px 才算走一格，抖动被吃掉。点按（没拖动就抬手）仍按绝对位置跳，大范围挪还是点一下到位。
- **四条步进键**：每条滑杆下面挂一行 `−2档 / −1档 / +1档 / +2档`，0.5dp 的项直接显示 `−1dp / −0.5dp / +0.5dp / +1dp`，1dp 的项就是 `−2dp …+2dp`。点一下走一档，按住 420ms 后每 90ms 连发；松手才落盘（`IslandPrefs.save` + `IslandBridge.updateConfig`），和拖动松手同一条管线。宽度百分比没有半档概念，那一条不挂这行。
- **入场时间轴统一**：新增 `CapsuleEntry`——一步一个动作，"这步没内容"返回 false 立刻跳下一步，有内容则等 `GAP_MS=40` 再走下一步；新的入场无条件作废旧的（`cancel`），旧动作不会再落到已关掉的窗上。点花展开收成一条时间轴：**大胶囊右入 → 小面板展开**（从上到下）。`DockBus` 的 `holdPanelYield / deferEnter / bigCapsuleEntering` 三个"谁等谁"标记改为委托 `CapsuleEntry`，并各自带 700ms 超时强制放行，不再出现"回调没回来就永远卡着"。
- **清理互相影响的动画**：列表逐行错峰的间隔原来在 `CapsuleSwipe.CASCADE_STAGGER_MS=70` 与各处各写一份，现在统一由 `CapsuleEntry.ROW_STAGGER_MS` 一个数转发；小面板一收 `DockBus.onPanelClosed` 里先 `CapsuleEntry.cancel()`，作废还没跑完的入场；新消息那条"大胶囊先停在屏外等面板让位"的路，闸门超时由 `CapsuleEntry.onDeferTimeout` 替它放行（以前超时只清标记，没人推窗，胶囊就冻在屏外）。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测221.apk」。

## 1.03.69 / vc337（正式版）— 小胶囊换承载、删除手势重做、动画三档统一
- 正式发布，汇总 1.03.66 之后的全部改动：小胶囊改走公开 API（一行一窗 + 窗口级真模糊，注入保留兜底）、胶囊盘四端统一、去掉长按、左右划删一行 / 下划清空都碎纸（连带磨砂底一起碎）、撤回胶囊材质与小胶囊同源、实况按「位」让位（美团 / 美团外卖 / 百度地图 / 魅族建议卡各占 2 位）并列出占用者、点花之后三条承载统一 16dp 左入。
- 完整发布说明见 `docs/release-notes-1.03.69.md`；测试包「气泡胶囊 1.03.68-测163.apk」与本版同源，版本号升到 1.03.69（337）。

## dev-220（测220，未发布）— 位置页取消预览，直接拖真机上的胶囊盒 / 胶囊
- **取消预览**：删掉位置页那朵「预览花」（`DockBus.previewFlower` / `previewPlate` 的那条路 + 拖之前先把真花收起来的 `hideRealFlowerForPreview`）和「预览胶囊」（走旧岛窗 `IslandView` + `EXTRA_PREVIEW` 的那条路）。原来预览和真机是两扇窗，落点、宽度、材质都可能不一样，"预览在这、真机在那"。
- **胶囊盒**：进页面 `DockBus.beginAdjust()` 直接把**真花**摆到屏上——有消息 / 在播就是原来那朵，什么都没有就临时开一朵当标尺（退出页面收回）；每拖一格 `refreshAdjust() → reflowForReserve()` 按新配置原地重排，直径也会跟着变。调整期间这扇窗加 `FLAG_NOT_TOUCHABLE`，不然它压在页面顶部会吃掉返回键。
- **胶囊**：进页面 `BigCapsulePanelHost.obtain().showAdjustSample()` 把**真正那扇大胶囊**弹出来当标尺（同一条 `MediaIslandView` 承载、同一套几何），示例消息只活在这扇窗里，不写 `IslandInbox`、不接点击、整组计时挂 1 小时；退出页面 `endAdjustSample()` 收掉。
- **拖动能生效的关键**：`MediaIslandView.reflowForConfig()` 以前读 `lastSnapshot`（上一次 show 那一刻的快照），位置页怎么拖这扇窗都不动；现在每次都 `IslandPrefs.load()` 重新读盘，并把 `y / x / 宽` 一起落位。`DockBus` 那条本来就读盘，无需改。
- 页面生命周期：`onStart` 进入调整、`onStop` 退出调整（切走不会把那扇示例胶囊留在屏上），`onDestroy` 再兜一次。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测220.apk」。

## dev-219（测219，未发布）— 胶囊盘位置改成 0.5dp 一档
- 「胶囊盒 → 水平偏移 / 垂直偏移」两条滑杆的刻度单位从 1dp 改成 **0.5dp**：范围不变（水平 ±120dp、垂直 −15～+15dp / +60dp），格数翻倍，拖一半就是 1.5dp、2.5dp。
- 数值徽标按实际档位显示：整档写 `3dp`，半档写 `2.5dp`，不再出现 `2.0dp` 或四舍五入后的假值。
- 存取链路一起改成浮点：`Snapshot.dockXDp/dockYDp` 由 `Int` 改 `Float`；prefs 新增半 dp 键 `dock_x_half` / `dock_y_half`（Int，值=dp×2），旧 `dock_x_dp` / `dock_y_dp` 继续写整 dp 给老注入侧读；读取时新键优先、旧键兜底，用户原来的位置不会丢。
- 跨进程同步加了半 dp extra（`extra_dock_x_half` / `extra_dock_y_half`），读取走 `IslandBridge.dockXExtra/dockYExtra`：有半 dp 用半 dp，没有退回整 dp，且用 `Bundle.get` 取，不会因为两端版本错配（宿主 dex 还是上一版）在 SystemUI 里抛 `ClassCastException`。
- 几何落点统一走 `FlowerSlot.dpF()`（float×density 四舍五入，2.75 密度下 0.5dp=1.375px），App 花窗 / 岛窗 / 位置页预览 / 宿主注入四处同一套。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测219.apk」。

## dev-218（测218，未发布）— 新消息弹出时胶囊盘闪一下（撤花窗误伤）+ 落花链路补齐
- **现象**：新消息送达、大胶囊弹出那一下，顶上那枚胶囊盘（花）闪一下——先消失，约 2 秒后被看门狗补回来（链路里 `08:42:31.604 SHOW 大胶囊面板 消息` → `08:42:33.763 RESTORE 花看门狗 应有花但屏上没有`）。
- **成因**：`IslandView.dismissQuietly()` 无条件 `DockBus.removeOwnWindow()`。它是「撤旧岛窗」的通用出口，可 DockBus 那扇花窗是**独立**的一扇，跟岛窗无关：
  1. 新消息走 `showBigMessage()`，末尾 `if (!island.isFlowerMode()) island.dismissQuietly()` —— 岛窗压根没开的时候照样执行，把屏上活着的花窗连窗撤掉；
  2. 「注入失败回落到 App 花窗」（默认开）那条路，`IslandView.showFlower()` 先 `islandOwnsFlower=false` 再 `dismissQuietly()`，同样撤掉；随后调用方 `DockBus.dock()` 再新开一扇 —— 一撤一开就是肉眼看到的闪。
- **改法**：`dismissQuietly()` 只在 `DockBus.islandOwnsFlower == true`（这朵花确实由岛窗承载）时才清标记并撤 DockBus 窗；`showBigMessage()` 增加 `island.hasWindow()` 前置，旧岛窗没开就不调。
- **链路补齐**：`removeOwnWindow(why)` 一律记一条 `REMOVE 花窗 撤本地花窗 why=…`（抑制让位 / remove() / 设置切换 / 岛窗接管 各自带原因）；`dock()` 四条早退分支与「花已在屏，就地重排」都改走 `recordEvent`（以前是 `record()`，只留最后一句人话，链路里根本看不见），`花窗落位` 同样进链路。以后「该落花没落花」和「花被撤了」一眼可分。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测218.apk」。

## dev-217（测217，未发布）— 落花收口 + 崩溃落盘
- **上滑收起空档**：以前只有 `collapse()` 的 `tail` 里落花（到点自动回缩走那条），手动上滑走的是 `hideMessage("上滑") → hide(keepMessage=false)`，只摘窗不落花，于是要等看门狗 2.5 秒才见花（链路里 `HIDE 消息行 原因=上滑` 与 `RESTORE 花看门狗` 之间那一秒）。
- **改法**：落花收口到 `MediaIslandView.hide()` 末尾，窗口一摘掉就按 `IslandInbox.size / musicLive` 落花；回缩 / 上滑 / 横滑 / 跳转 / 通知被撤五条路径全部覆盖，看门狗退回纯兜底。
- **崩溃落盘**：新增 `CrashLog`，`Thread.setDefaultUncaughtExceptionHandler` 把前 12 行栈写进 prefs（`commit`，不等异步），诊断里多一行 `上次崩溃 @MM-dd HH:mm:ss：…`。分不清「装包重启 / 被系统清理 / 自己崩了」的问题，以后有据可查。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测217.apk」。

## dev-216（测216，未发布）— 时间链路加「复制」
- 「胶囊时间链路」弹窗新增 `复制` 按钮：整段（40 条）进剪贴板，Toast 回显字数；点完自动重开弹窗，接着看。
- 以后对时间不用再长按一段段抠。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测216.apk」。

## dev-215（测215，未发布）— 点花只做一件事：弹胶囊
- **现象**：音乐岛从会话直接展开时，点顶上那枚音乐盘，盘没了、岛也没出来。
- **成因**：`DockBus` 的点击按 `badge>0 && messageTap!=null` / `mediaDocked && mediaTap!=null` 分三支，最后 `else -> remove()`。这套判据看的是「哪条路给变量赋过值」，不是屏幕现状：会话展开那条路既没置 `mediaDocked` 也没挂 `mediaTap`，必然掉进 else。
- **改动**：`DockBus.onTap` 成为唯一入口，服务挂 `openPanelFromFlower()`；点击不再判断形态、不再 `remove()`，也不为弹胶囊收起任何盘。`messageTap` / `mediaTap` 降级成状态位，点击不再读它们。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测215.apk」。

## dev-214（测214，未发布）— 套上华为/荣耀的窗级模糊通道（带开关）
- **背景**：ELZ-AN10（MagicOS 8.0）上 `isCrossWindowBlurEnabled()` 恒 false，于是整套磨砂被门禁挡掉。但那套 ROM 有自研窗模糊：`LayoutParams.FLAG_BLUR_BEHIND`、`blurBehindRadius`、`Window#setBackgroundBlurRadius`、`SurfaceControl.Transaction.setBehindLayerBlurStyle`。
- **新增 `HwBlur.kt`**：识别 HONOR/HUAWEI/EMUI/MAGICOS；`prepare()` 给窗口参数挂模糊标记与半径，`apply()` 在 show 之后设半径，结果写 `lastResult` 供诊断回显。
- **判据改动**：`realBlur = 磨砂开 && (AOSP 跨窗模糊 || 厂商通道)`，华为系以「半径设没设上」为准，不再被 AOSP 开关一票否决。
- **开关**：设置 → 胶囊磨砂 → 「📱 华为/荣耀窗口模糊」（`glass_hw_window_blur`，默认开）。Flyme 上通道判据不成立，开关打开也不做事。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测214.apk」。

## dev-213（测213，未发布）— 音乐岛自动收起后又被轮询弹回来
- **现场**：01:32:31.5 显示 → 32.79 整组到点收起 → 34.0 又起一扇（`GLASS/HEIGHT/ART 封面来源=session`）→ 37.0 再次超时收起，循环。
- **成因**：轮询补显的判据是「没在显示 + 没被手动关掉 + 这一会话没补过」。自动回缩之后前两条恰好都成立，而 `autoShownSession` 只记住了轮询自己补的那一次，回调那条路没记，于是 1.2 秒后准时再弹一枚；这枚是从零重建的，进度与状态自然不对。
- **改动**：`DockBus.noteCapsuleHidden()` 在大胶囊每次收起时记时间戳，轮询侧加 12 秒冷却（`capsuleHiddenRecently`），刚收起的不许补显示。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测213.apk」。

## dev-212（测212，未发布）— 音乐岛展开时音乐盘不再消失
- **成因**：`MediaIslandView.ensureWindow()` 里那句「有消息才落花、否则 `DockBus.remove()`」。只有音乐、队列 0 条时，一展开就把那枚盘摘了，收起才由 `DockBus.dock()` 补回来——中间那段时间顶上什么都没有。
- **改动**：改成只要不是宿主接管就一律先落花（`DockBus.musicLive` 同步置为当前播放态，避免落成圆形消息花）；落花仍在 `attachWindow()` 之前，保证胶囊叠在花上面。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测212.apk」。

## dev-211（测211，未发布）— 大胶囊弹出时花仍被吞（补漏 + 定位埋点）
- **现场**：22:48:39 收起时还落了花（`花窗落位 y=6 角标=16`），22:48:47 新消息 `SHOW 大胶囊面板` 之后，诊断里 `花朵：无 ｜ 本地花窗=关` —— 说明那一次 `DockBus.dock()` 早退了，不是被摘掉。
- **一个确定能修的点**：看门狗以前要求 `!expandedAnywhere()` 才补花，胶囊在屏时它就不管了。花不隐藏之后这条限制不成立，已删——现在胶囊在屏也会把花补回来。
- **定位埋点**：`DockBus.dock()` 的四个早退分支各写一条诊断（`落花跳过：抑制中 / 宿主接管 / 落花交给岛窗 / 落花失败：加窗被拒`），下次贴链路就能直接看出是哪一个把花挡了。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测211.apk」。

## dev-210（测210，未发布）— 花不隐藏，胶囊压在花上面
- **口径**：花是胶囊的入口，胶囊出现时**不撤花**，让胶囊叠在花上面；收胶囊花立刻就在，不再空一拍。
- **改法**：
  - `MediaIslandView.show()` 把花窗的 `dock()` 提到 `attachWindow()` **之前**——同类型窗口（都是 2038）按添加顺序叠，加晚了花就盖在胶囊上。
  - `IslandView.show()` 不再 `DockBus.remove()`，改成先落花再建胶囊窗。
  - `holdFlowerWhileExpanded()` 停用（以前会 `DockBus.setSuppressed(true)` 把花压掉），只留注释说明为什么不再需要。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测210.apk」。

## dev-209（测209，未发布）— 展开胶囊时应用盘跟着留在屏上
- **现象**：点应用盘展开胶囊，盘立刻消失，得等面板收掉才由看门狗补回来；音乐盘展开时却一直在屏上。
- **成因**：`openPanelFromFlower()` 一进「有消息」分支就先 `abandonLocalWindow()`（岛窗 `hide` / 本地花窗摘掉），随后 `holdFlowerWhileExpanded()` 又把 `DockBus` 抑制住不让重建 —— 两下叠加，盘必没。音乐盘画在胶囊自己那一行里，不经过这条路径，所以看起来「保活」。
- **改动**：有消息时不再撤窗口，也不再压 `DockBus`；让位逻辑只保留给「没消息、单纯展开音乐」那一路（音乐岛和花共用同一带位，确实会撞）。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测209.apk」。

## dev-208（测208，未发布）— 移除「重测公开 API 真模糊」
- 设置页「胶囊磨砂」分组里的 `🧪 重测公开 API 真模糊` 一行连同它的点击逻辑整段删掉：这条是排查期给自己看的开关，判定逻辑（`BlurProbe`）与 `nativeBlur` 自动重测仍在，弹出胶囊照旧自动实测一次，只是不再需要手动点。
- 「在屏期间实时补拍」保留不动。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测208.apk」。

## dev-207（测207，未发布）— 「注入失败回落到 App 花窗」打开后点花无反应
- **开关本意**：宿主（SystemUI）画不了花时，改由 App 自己开一扇小悬浮窗画这朵花。代价是它活在 App 进程，会被状态栏压在下面，所以默认关。
- **成因**：开着这个开关时 `IslandView.showFlower()` 直接让位返回 false，花改由 `DockBus.dock()` 画。但那扇窗的点击只认 `DockBus.messageTap`，而 `syncHostFlower()` 这条主路从来没设过它——只有 `ACTION_SHOW_FLOWER` / `ACTION_HIDE_ISLAND` 两条广播支路顺手设过。主路上点花就落进 `handleFlowerTap()` 的 `else -> hide()`。
- **改动**：`syncHostFlower()` 建花前统一挂 `DockBus.messageTap = { openPanelFromFlower() }`（播放器收在花里时同时挂 `mediaTap`）；另两条广播支路原本挂的是老的 `toggleControlPanel()`，一并统一到小胶囊面板，点花的反馈从此一致。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测207.apk」。

## dev-206（测206，未发布）— 有消息没有花、转屏后花消失
- **现象**：装完测205 后诊断显示「收纳队列 16 条 ｜ 花朵：无 ｜ 本地花窗=关 ｜ 岛窗实参=无窗」，屏幕顶部没有胶囊盒。
- **成因**：队列是持久化恢复的，但建花只有两个触发点——「新消息到达」和「音乐收起」。进程被重装/被系统杀掉后重起，两条都不发生，花就一直不存在。
- **改动**：`IslandOverlayService.onCreate()` 末尾补一次 `syncHostFlower()`（500ms 后，大胶囊正在弹时跳过，收起那条路会接上）；新增「花看门狗」每 2.5 秒对一次账——队列有消息或播放器收在花里、但屏上确实没有那朵（本地花窗 / 岛窗承载 / 花态都没在），就在没有展开层、没有预览替身时补建。转屏 / 分屏后被系统收掉窗口也由它兜住。
- **顺带**：抑制态卡死（展开层早就收了，`suppressed` 还是 true）也归看门狗解——以前最长要等 20 秒兜底，表现就是「点一下就再也没回来」。位置页预览期间不参与，避免残影回归。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测206.apk」。

## dev-204（测204，未发布）— 面板一开，花掉下去 15dp
- **现象**：盘心平时 41px（贴状态栏带），展开面板/实况刷新后变 83px，差 41px = 15dp。
- **成因**：`IslandView.repositionForReserve()` 的花态分支把窗口 y 写回 `g.top`，而 `showFlower()` 里是 `g.top - touchExtra/2`（30dp 触条上下各一半）。重排一次就把花整体推下 `touchExtra/2`。展开面板会触发 config/reserve 重排，所以看起来是「面板一开就掉一格」。
- **改动**：`repositionForReserve()` 花态分支补上同一条 `- touchExtra/2`，两条路径算出同一个 y。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测204.apk」。

## dev-203（测203，未发布）— 让位归属：花不动，胶囊让
- **按用户口径纠正**：`LiveReserve`（实况占位）只归「胶囊」，花不参与。
- **改动**：`FlowerSlot.box()` 回退掉上一版并进去的实况让位 —— 花是钉在状态栏带中心那颗，位置只听「胶囊盒」里拖出来的值；`MediaIslandView.restY()` 的音乐行独占分支改为 `FlowerSlot.pillTop() + LiveReserve.px()`，上沿仍与花对齐，但让位自己算。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测203.apk」。

## dev-202（测202，未发布）— 音乐盘在两个高度之间来回跳
- **问题**：同一枚唱片盘，有消息时贴状态栏（盘心 44px），放歌时掉到带子下面（盘心 84px），换承载就跳 15dp。
- **成因一**：两套落位基准。花走「胶囊盒」口径（状态栏带中心 + 垂直偏移），音乐岛 `restY()` 走「胶囊」页的 `yDp`（默认 8dp）—— 一个是盘心、一个是盘顶，26dp 的盘就差 12px。
- **成因二**：只有音乐岛吃 `LiveReserve`（实况占位，默认 10dp/条），花完全不认。有实况卡时岛再往下让 28px，花还在原位。
- **改动**：
  - `FlowerSlot.box()` 把 `LiveReserve.px()` 并进几何（注入侧不加：宿主进程读不到 App 的实况条数，跳过它才是两边一致的那一半），四条承载一起让位。
  - 新增 `FlowerSlot.pillTop()`：算出「盘面上沿」，四类承载窗口高度不同但盘都是窗内居中，统一从这一条边算。
  - `MediaIslandView.restY()`：只有音乐行、没有消息行时，直接返回 `FlowerSlot.pillTop()`，音乐盘与花的上下沿严格重合。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测202.apk」。

## dev-201（测201，未发布）— 预览盘被撑高到热区，和真机差了 44px
- **问题**：位置页拖出来的预览和屏幕上真实那一朵，「一个预览一个真实，两个盘完全不一样」。实测两枚盘面：真机 281×88px（直径 32dp × 2.75，3.2× 高），预览 281×132px（宽对、高多 44px）。
- **成因**：`previewPlate()` 把 `FlowerView` 直接 `addView` 进 WindowManager，窗高又是 `g.h`（热区 48dp = 132px），于是 `FlowerView` 自身尺寸就等于整扇窗，胶囊按 132px 高来画；真机那条路是「FrameLayout 容器 + 花 281×88 居中」，窗高 198px 里花只有 88px。同一个 3.2× 比例，一个 88 一个 132。
- **改动**：预览改为「容器承载」——`FrameLayout` 里放 `FlowerView(visualW × size, Gravity.CENTER)`，容器再按 `g.w × g.h` 加窗；拖动时的原地复用同步更新花体与容器两层 `LayoutParams`。改完预览与真机同尺寸、同落点、同形态。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测201.apk」。

## dev-200（测200，未发布）— 预览和音乐盘终于同形同高
- **问题**：位置页里拖出来的预览和真实那一朵对不上 —— 预览是个透明圆（只有唱片/图标/角标），屏幕上却是一条带封面和音柱的黑胶囊；就算调成同一形态，预览的心也比屏幕上低 15dp。
- **成因一（形态）**：预览的形态判据写成 `pill = mediaDocked && musicLive`，真机 `DockBus.dock()/reflowForReserve()` 只认 `musicLive`。音乐岛在屏时 `mediaDocked` 是 false，于是「正在放歌」被预览判成圆形态。
- **成因二（落点）**：岛窗承载时窗口高 = 热区 + 30dp 透明触条，触条只加在下边、花在窗内居中，花心被固定推低 `30/2 = 15dp`。注入花 66px、本地花窗 66px、位置页预览 66px，只有它 107px。
- **改动**：
  - `DockBus.previewFlower()` 形态改为 `pill = musicLive`，与真机同一条口径。
  - `IslandView.showFlower()` 触条改为上下各 15dp（`params.y = g.top - touchExtra / 2`），三处承载花心统一到同一高度，下方仍留 15dp 可点。
- 版本仍 1.03.69（337），测试包「气泡胶囊 1.03.69-测200.apk」。

## dev-199（测199，未发布）— 位置页残影、API 面板静默失败
- **残影三层**：① 预览窗和真机花窗同时在屏（预览在动、真花不动）；② `previewPlate()` 每次删窗再加窗，等于每次换一块 Surface；③ 每次重建都挂一个 2.5 秒的 `removePreview`，先到的计时会把最新预览一起撤掉。
- **改动**：预览改原地复用（已附着就只改 `LayoutParams` 与 `setBadge/setMediaActive/setPill`）；撤窗计时加 `previewToken` 校验；新增 `hideRealFlowerForPreview()` / `restoreRealFlowerAfterPreview()`，位置页 `previewFlower()` 前收起真花、`onDestroy()` 里收干净再放回。
- **API 面板静默**：`openPanelFromFlower()` 里 `if (showAppLayerApi())` 没有 else，加窗失败就什么都不弹。补回落分支：落到 `InboxPanelView` 整块面板 + `bindSharedTimer()` + `CapsuleCountdown`，日志「API 面板没起来，回落 App 面板」。

## dev-198（测198，未发布）— 播放中展开胶囊，花让位
- **问题**：正在放歌（`mediaDocked = true`）又来消息时展开胶囊，花不消失，和大胶囊叠在屏上。
- **成因**：花有两个留在屏上的理由（`badge > 0`、`mediaDocked`），`setBadge()` 只在两者同时为假时撤窗，`remove()` 又会清掉 `mediaDocked`，两个理由同时成立时没有任何一处让它让位；`abandonLocalWindow()` 只管旧岛窗，管不到 DockBus 那扇花窗。
- **改动**：`DockBus.setSuppressed(on)`（撤窗但保留状态、`lastCtx` 供恢复重建、`dock()` 抑制期只记状态、`hasOwnWindow()` 判归属）；`IslandOverlayService.expandedAnywhere()` + `holdFlowerWhileExpanded()`（180ms 轮询、20 秒兜底），在大胶囊 / 小面板 / API 面板起来后调用，全收干净再按原状态落回。

## dev-197（测197，未发布）— 收起后封面丢失、音柱与音量脱钩
- **封面**：`MediaIslandView.hide()` 里有 `NowArt.clear()`，音乐岛一收起就抹掉封面，花切胶囊形态时左格只剩渐变占位。删除该行，改由「`playing == null`」时清、换歌由 `applyArt` 覆盖、`NowArt.stale(120s)` 兜底。
- **音柱**：App 进程清单无 `RECORD_AUDIO`，`Visualizer(0)` 抓全局输出还需系统签名权限 `CAPTURE_AUDIO_OUTPUT`，恒失败 → 五根柱走固定幅度 sin 节拍，与音量无关。改为「音量表」兜底：`startVolumeMeter()` 每 90ms 读 `STREAM_MUSIC` 当前/最大/静音位，五段包络按比例缩放 + 错峰呼吸，静音整排落底；`silent()` / `diag()` 同步适配。

## dev-196（测196，未发布）— 不接管状态栏时，胶囊盒竖向偏移放宽到 +60dp
- **问题**：不接管状态栏（花由 App 自绘窗画）时，垂直偏移滑杆拖到 15dp 就到顶，花压不到状态栏下面。
- **成因**：±15dp 是给注入窗定的（花必须待在状态栏带子里），但存值（`IslandPrefs` 读/写各 `coerceIn(-15,15)`）、几何（`FlowerSlot.box`）、滑杆（`IslandPositionActivity.dockYMaxDp`）三处写死同一个数，只改滑杆无效。
- **改动**：`FlowerSlot` 新增 `OFFSET_Y_DOWN_DP = 60`，`box()` 增加 `injected` 参数（注入 ±15，App 侧上沿 -15 / 下沿 +60）；`StatusBarIsland` 显式传 `injected = true`；`IslandPrefs` 按宽口径存；`IslandPositionActivity.dockYMaxDp` 改 getter，随 `systemUiHost()` 切换。

## dev-166（测163，未发布）— 点胶囊盒之后三条承载的入场动画统一
- **走查结论**：同一次「点花 → 小面板弹出」，三条承载原本跑三套动画：
  - 大胶囊（`CapsuleAnimator.rowEnter`）：16dp 左入 + 260ms + `Decelerate(1.55)` + alpha 0.12→0.72→1。
  - API 行窗（`AppRowPanel.RowWindow.enterIn`）：上一版起已改推整窗 16dp，同曲线，间距 70ms、领跑 90ms。
  - App UI / 宿主注入（`InboxPanelView.animateRowsInFromLeft`）：**整幅胶囊宽 + 16dp** 从屏外飞入 —— 比大胶囊夸张一大截。
- **改动**：
  - `InboxPanelView.animateRowsInFromLeft()` 起跑距离改为 `-16dp`，曲线/时长/alpha 段保持与本文件原口径一致（`ENTER_MS` + `Decelerate(1.55)`，90ms 领跑、70ms 错峰）。
  - `InboxPanelView.animateBottomRowIn()`（面板在屏时新来一行）由「从下方 54dp 上浮 280ms + 先补列底边占位」改为同一套 **16dp 左入**，和大胶囊新增行、API 新增行完全同一条动画；去掉占位 hack，窗口是 `WRAP_CONTENT`，头几帧 alpha 还在 0.1 以下，裁不到看得见的部分。
  - `AppRowPanel` 层切换（整窗屏外飞入）起点从 `-窗宽` 调成 `-(窗宽 + 16dp)`，与注入版 `-(capsuleWidth() + 16dp)` 对齐；层切换仍按设计整幅飞入，不改成 16dp。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测163.apk」。

## dev-165（测162，未发布）— API 小胶囊入场改为整枚胶囊从上往下依次左入
- **问题**：API 下点胶囊盒弹出小面板时，只有行**内容**在淡入（24dp 轻微滑），玻璃壳早就在终点等着 —— 看上去不像「胶囊飞进来」，和大胶囊的逐行左入对不上。
- **成因**：API 是一行一窗、玻璃挂在窗背景上；`RowWindow.enterIn()` 的普通分支只推 `row.translationX`，`lp.x` 一直是 0，所以壳不动。
- **改动**：普通入场改成推**整扇窗**的 `lp.x`（起点 `-CapsuleSwipe.ENTER_FROM_GAP_DP` = 16dp，与大胶囊 `CapsuleAnimator.rowEnter` 同一起跑距离、同一条曲线 `ENTER_MS` + `Decelerate(1.55)` + 同一段 alpha 曲线），每行按 `order × CASCADE_STAGGER_MS` 错峰，自上而下依次左入；收尾统一回 `lp.x=0`。
- 新增行、层切换（原本就是整窗屏外飞入）、`freezeForGroupDrag` 收口逻辑不变。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测162.apk」。

## dev-164（测161，未发布）— 魅族系统建议实况卡按双位让位
- `com.meizu.suggestion`（魅族系统生成的实况建议卡）加入双行实况包名，一条占 2 个实况位，胶囊按 2× 每条让位高度下移。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测161.apk」。

## dev-163（测160，未发布）— 诊断新增「实况占用」逐条程序与包名
- 诊断页在「实况让位」下面新增一行 **实况占用**：逐条列出此刻占位的 App，格式 `包名（类型 文案前 14 字）×位数`，多条用 `｜` 连起；没有实况写「无实况占用」。
- 数据来源是**现取**不是缓存：新增 `IslandNotificationListener.liveDiagText()`，拿监听器手里的 `activeNotifications` 重跑一遍再出文字；监听器没连着 / 读不到活动通知时降级为缓存值并注明原因。
- `LiveReserve`：`refresh()` 每次都更新占用快照（条数没变也可能换人），新增 `diagText()` / `liveLabel()`（`typeN` + 实况文案前缀）；双行兜底卡片显示为 `常驻在途卡片`，并带 `×2`。
- 「实况让位」那行的单位由「条」改「位」，和让位高度口径一致。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测160.apk」。

## dev-162（测159，未发布）— 美团 / 美团外卖 / 百度地图实况按双位让位
- **口径**：这三个 App 的在途卡片（外卖进度、驾车导航）比普通实况高一行，一条占**两个实况位**，胶囊按 2× 每条让位高度下移；其余实况仍一位一条。
- `LiveReserve`：
  - 新增 `DOUBLE_ROW_PKGS`：`com.sankuai.meituan`、`com.sankuai.meituan.takeoutnew`、`com.baidu.BaiduMap`；`rows` 改为按权重求和（普通 ×1、双行 ×2）。
  - 兜底识别：这三个包即使没按 Flyme 实况 extras 发通知，只要是常驻在途通知（`FLAG_ONGOING_EVENT`）也认成实况卡片；结束撤通知后让位自动收回。
  - `describe()` / 时间线标注 `×2位`；诊断汇总行措辞由「条」改「位」。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测159.apk」。

## dev-161（测158，未发布）— 撤回胶囊底色与小胶囊统一（API / App UI / 注入三档同源）
- **现象**：清空后的「已移除 N 条消息 / 点这里撤回」胶囊和小胶囊不是一个颜色 —— 浅底时撤回发白、正文白字几乎看不见；深底时两者深浅也对不上。
- **成因**：撤回单开了一套「实心救命按钮」材质：`0xF2000000 or 底色`（固定 95% 不透明度）、不走磨砂、不叠快照、不换字色；小胶囊走的是 `GlassStyle.solidTint/snapshotTint`（浓度 25%~60%）+ `GlassPillDrawable`。两条链路算出来的颜色天然不同。
- **改动**：
  - `pillBackground()`：删掉 `undoMode` 的固定 0xF2 分支，一律 `GlassStyle.solidTint()`，圆角/描边不变。
  - `applyPillBackground()`：删掉 `undoMode` 提前 return，撤回行与普通行走**完全同一条材质链路** —— 磨砂关→纯色；宿主注入无真模糊→纯色；真模糊→薄着色；能取样→快照玻璃。
  - 纯色分支补 `GlassStyle.applyTextContrast()`：浅底自动换深字，深底留白字（之前只有玻璃分支才换）。
  - `showUndo()`：建行前先 `panelRealBlur = false`（撤回不要窗级模糊）；`attach()` 之后再压回 false 并 `repaintColumnRows()` 整列重铺，避免 attach 重算把它铺成 blurBacked 薄着色、窗底一撤就看不见；建完文字补一次 `applyTextContrast`。
  - 三档承载（API 面板清空后、App 侧 Dialog、宿主注入）共用同一套换算，颜色随底色/浓度/明度滑杆一起变。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测158.apk」。

## dev-160（测157，未发布）— 碎纸把后面的磨砂背景一起碎掉
- **问题**：API 小胶囊下划碎纸时，只有内容层碎成条往下掉，背后那枚磨砂胶囊纹丝不动 —— 观感就是「view 碎了、背景没碎」。
- **成因**：API 路径的玻璃是画在**窗背景**上的（`GlassStyle.windowPill` 挂在 Dialog window，真模糊时靠 `setBackgroundBlurRadius`），行 View 只有内容；`shredThen` 抓碎片走 `rowBitmap(row)`（`row.draw()`），拿到的自然是纯内容位图，且碎纸期间只把 `row.alpha=0`、窗背景原地不动。
- **改动**：
  - 新增 `capsuleBitmap(view, w, h)`：先按窗上同一套 `GlassStyle.windowPill(..., blurBacked=false, trackSnapshot=false)`（带快照取样、柱面折射、着色、描边）画一层玻璃底，再把行内容叠上去 —— 碎片本身就是一**整枚**胶囊。
  - 碎纸开始即撤窗底：`setBackgroundBlurRadius(0)` + 窗背景透明，屏上不再留一枚不动的空胶囊（顺带把「碎完留空玻璃胶囊」也一起消掉）。
  - `refreshGlass()` 在 `shredding` 期间直接返回，防止材质重铺把窗底又挂回来。
  - 快照治理：面板在屏时 `GlassSnapshot.ensureFresh()`（30s TTL，平时零开销）；真模糊窗也 `register(container)` 进「挖空清单」，避免面板在屏时拍到的快照把自身胶囊拍进去、碎片里出现自己的鬼影；面板收起（`notePanelGone`）后 `refreshAfterHide()` 补一张干净底图。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测157.apk」。

## dev-159（测156，未发布）— 注入 UI 面板补齐窗清扫与碎纸守护（与 API 路径同口径）
- **口径对齐**：API 小胶囊是「一行一窗」，注入/本地面板是「单窗多行」。两条路径的兜底对象不同，这一版把注入侧补到同一强度：
  - **面板窗清扫** `sweepPanelWindows()`：面板自己 `addView` 的容器登记在 `liveWindows`，凡不是当前 `root` 的一律 1px 透明化 + `removeViewImmediate` 强摘，并记 `SWEEP` 诊断（坐标/尺寸/孤儿数）。
  - **attach 前先归位**：`attach()` 开头 `forceDropShred()` + `sweepPanelWindows()`，避免上一轮碎纸卡在「撑满屏」状态把新窗挡住、旧窗留成透明白板。
  - **碎纸超时守护**：单行碎纸、整列碎纸各挂一条 `total+2500ms` 兜底，收尾回调被打断时强制「撤碎片 + 还窗几何 + shredding=false」，不再让 `hide()` 被「碎纸中」永久挡住。
  - **Dialog 摘窗加固**：收起时先 `setBackgroundBlurRadius(0)` + 背景透明再 `dismiss`；成功后再等 400ms 复查 `decor.isAttachedToWindow`，仍挂载就强摘（记「面板表面强摘」）；`dismiss` 抛异常直接强摘。
  - 收起后补一条 `SWEEP 窗清点`（活窗数、remove 失败数）。
- **影响范围**：两份清单各自只装自己创建的窗/容器 —— `AppRowPanel.liveWindows` 只装它自己的 `RowWindow`，`InboxPanelView.liveWindows` 只装它自己的面板容器；大胶囊（`MediaIslandView`/`StatusBarIsland`/`IslandView`）、音乐岛、对方的窗都不在清单里，清扫碰不到。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测156.apk」。

## dev-158（测155，未发布）— 碎纸后空胶囊残影：活窗清单 + 孤儿窗清扫 + 表面强摘
- **现象**：API 小胶囊下划清空、碎纸动画放完，屏上仍留一枚空的磨砂胶囊（实测 880×58dp、与上一行间隔 6dp，尺寸/间距都与面板行完全一致），位置在原来某一行的 y 上。
- **成因**：对账（`rebuild`）遇到「正在碎纸」的旧行会把窗留在屏上等它自己收尾，同时把这行摘出 `items`；一旦这扇窗的收尾回调没回来（对账/守护/数据刷新交叉），它就既不在 `items` 里、也没有任何地方再认得它 —— 屏上只剩窗背景那层玻璃，看起来就是一枚空胶囊。另外 `dismiss()` 只是把移除任务排进队列，真机上出现过「任务排了、表面没摘」。
- **加固**：
  - 新增**活窗清单** `liveWindows`：每扇建成的行窗都登记，摘窗成功即划掉。
  - 新增 `sweepOrphans()`：把「不在 `items` 里」的窗一律摘掉，并在诊断时间线写 `SWEEP` 事件（含 `loc=(x,y) w×h`、孤儿数量、活窗数量）。
  - 清扫时机：下划清空碎纸收尾（守护 +400ms）、对账后（若这一轮有碎纸行）、收起退场后、强制收起、销毁。
  - `dismiss()` 与 `closeShredOverlay()`：`dismiss` 成功后再等 400ms 复查 `decor.isAttachedToWindow`，仍挂载就 `removeViewImmediate` 强摘表面，并记一条「表面残留强摘」诊断。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测155.apk」。

## dev-157（测154，未发布）— 单行左右划改回淡出/飞出删除，不碎纸
- **口径调整**：按真机反馈，单行左右划只要淡出/飞出删除，**不再播碎纸**；下划清空整列仍保留碎纸。
- `AppRowPanel`：横滑动作从 `shredThen`（原地碎纸）改回 `exitRight`（右出 + 透明度曲线淡出），退场结束再摘窗 + 删数据、其余行补位。
- `InboxPanelView`：横滑临界分支从 `shredPill`（撑窗碎纸）改回 `swipeOutPill`（按划动方向飞出淡出），结束摘行 + 补位 + 删数据。
- 单行碎纸相关方法保留给下划清空链路，未删。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测154.apk」。

## dev-156（测153，未发布）— 双小胶囊横滑兜底原因进诊断 + 位图零尺寸兜底
- **现象**：API 小胶囊（AppRowPanel）与注入/本地面板（InboxPanelView）左右划删一行都只淡出/飞出，不播碎纸。两条碎纸入口各有静默兜底：位图拿不到、动画开关关、窗撑不起来、碎片数为 0 时直接退回旧飞出，原因不落诊断，真机上看不出卡在哪一环。
- **改动**：
  - 两个 `rowBitmap()` 在行宽/高为 0 时先按面板宽/胶囊高强制 `measure` 一次再抓图，避免刚入场/刚补位的行因零尺寸直接退化成无动画删除。
  - 碎纸入口每个兜底分支都写一条 `SHRED` 诊断：跳过原因（`disabled` / `bmpNull` 尺寸 / `noRoot` / `noParams` / `alreadyShredding`）、扩窗失败、碎片数=0、实际碎片条数与行尺寸，诊断页时间线可直接对照。
  - 碎片构建出 0 条时不再静默收尾，记诊断后再退回飞出。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测153.apk」。

## dev-155（测152，未发布）— 修 API 小胶囊清空碎纸后窗口/表面残留
- **问题**：API 小胶囊（AppRowPanel）下划清空、整列碎纸结束后，个别行窗的 Dialog SurfaceControl 留在屏上成一块空玻璃板；触发条件主要是碎纸回调被打断/卡住，或对账重建中途把碎纸窗摘出 `items`，收尾只摘 `items` 里还在的窗就漏掉了它。
- **摘窗链路加固**：
  - `shredAllThen` 一开始就把本次碎纸的行窗捕获成固定清单，收尾（正常碎完或守护超时）对清单逐窗 `dismiss`，不再只依赖当时的 `items`；收尾加幂等标记，清空调度不会跑两遍。
  - 加 3.2s 兜底守护：有一行碎纸回调没回来，也强制把这批窗摘掉。
  - 单行碎纸收尾 `finishShredOnce` 改成只跑一次：守护/中断/异常同时触达不会重复回调；碎片构建中途抛异常走 `abortShred` 正常收尾并记诊断，不再让窗悬空。
  - 摘窗前先把窗级模糊半径归零、背景置透明，再 `dismiss`；`dismiss` 因 token 失效抛异常时，回退 `WindowManager.removeViewImmediate(decorView)` 直接摘表面。碎纸覆盖层同样加了这条回退。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测152.apk」。

## dev-154（测151，未发布）— 删除手势统一：去掉长按，左右划删一行 / 下划清空都碎纸
- **去掉长按清空**：`AppRowPanel`、`InboxPanelView` 两处 480ms 长按清空一并删除（`longFired` 状态位与 UP 分支的二次拦截一起清掉）。按住不动和单点太容易混淆，删除只留两种手势。
- **左右划删一行 = 碎纸**：注入 / App 本地面板原本是 `swipeOutPill` 飞出，现改为新增的 `shredPill()` —— 和清空同一条碎纸：窗顶不动、只把面板窗往下撑到屏底，碎片按屏幕坐标画在窗里，被划的那一行先转 INVISIBLE，碎完再摘行 + `reflowRows` 补位 + 删数据。撑不起窗 / 位图拿不到时退回原飞出，保证删得掉。API 面板本来就是单行碎纸，不动。
- **下划清空 = 碎纸**：API 面板原本是 `onClearAll` → 数据清空 → 整组 `exitRight`，现改为 `shredAllThen()` —— 逐窗 `shredThen()`，最后一行报完成才 `forceHide` + 清队列，中途不摘窗（否则碎片跟着窗一起没）。
- **大胶囊未改**：`MediaIslandView` / `StatusBarIsland` 的单行横滑仍是飞出（那是「收起这条消息」，没有面板补位与撤回语义），要一起改成碎纸需另开覆盖层，等拍板。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测151.apk」。

## dev-153（测150，未发布）— 注入兜底胶囊不再画死黑 + 宿主磨砂状态进诊断
- **链路核对（22:52 诊断）**：「公开 API 开关关闭」时，消息大胶囊在 App 侧 `showBigMessage` 直接返回 false，回落旧岛窗，由宿主 `StatusBarIsland.show()` 画；小面板走宿主 `HostInboxPanel`。
- **问题一：兜底大胶囊是写死的 95% 黑板**。`StatusBarIsland` 的 pill 背景硬编码 `#F20A0A0C`，全文件不读 `GlassStyle`；这条注入视图挂不上自己的窗级模糊，黑板直接压在浅色背景上就是「黑胶囊」。改为 `GlassStyle.solidTint(ctx)`（跟底色/明度/浓度走），并按底色明暗重挂文字对比度；描边保留。
- **问题二：宿主面板行到底走纯色还是玻璃，诊断里看不出**。`realBlurState()` 补上 `hostGlassDiag()`（磨砂开关 / 配置收没收到 / 宿主开关 / 浓度 / 底色）；逐行区域补刷回传也带上面板状态，下次复制诊断能直接分清是「配置没同步」还是「探针/跨窗掉了」。
- 保留测149 的行底首帧画死修复（attach 后按确定的真模糊状态重刷整列行底）。版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测150.apk」。

## dev-152（测149，未发布）— 修注入态新消息胶囊发黑：行底按过期的真模糊状态画死
- **现象**：UI 注入路径下的新消息胶囊（左侧蓝竖条 + 应用图标 + 标题/摘要 + ×N）是一整块深灰近黑的板，底下的模糊完全看不见。像素采样内部 ≈RGB(99~113)，正是 `solidTint` 单层纯色（浓度偏高时约 57~60%）盖在白底上的结果。
- **根因**：行底在**建列时**就画好了，而决定用玻璃还是纯色的 `panelRealBlur` 要到 `attach()` 里才第一次算出来。首次建列时它还是 `false` → `applyPillBackground()` 走 `systemWindow && !panelRealBlur` 分支，每行都被画成一整块 `pillBackground()` 纯色板；随后 `attach()` 把真模糊接通、逐行区域也挂上了，但**没有任何地方回头重刷行底**，那块不透明的深板就一直盖在模糊上面。
- **修复**：`attach()` 在 `column = newColumn` 后调用新增的 `repaintColumnRows()`，按已确定的 `panelRealBlur` 把这一列每行重挂一次背景（玻璃的分支会同时重挂文字对比度）。层的切换、普通刷新不受影响。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测149.apk」。

## dev-151（测148，未发布）— 修测147 层切换动画的两个失效点
- **现象一（App API 版只有右出、没有左入）**：点应用进联系人时旧行飞出去了，新行没有左入。
  - 根因一：点按瞬间 `touchActive=true`，`rebuild` 把对账挂进 `pendingRebuild`，但**只存了 specs、没存层切换标记**；320ms 后 `flushPendingRebuild()` 用默认参数重放，层切换退化成普通新增（24dp 轻微滑入）。
  - 根因二：即使当场执行，`enterIn(offScreen)` 的起点用的是 `row.width`——首帧行还没量出来是 0，位移只有 16dp 的缝，看起来等于没动。
  - 修复：层切换标记随 `pendingRebuild` 一起挂起（新增 `pendingLayerSwitch`）；`offScreen` 改为**整窗飞入**——起点 `-lp.width`（窗宽=胶囊宽，首帧完全在屏外），动画 `lp.x` 回到 0，配合透明度曲线，和右出对称。
- **现象二（注入版右出后左入是一层空白模糊、没有内容）**：`present()` 前段给交叉淡变把 `newColumn.alpha` 置 0，层切换分支只动了行、没把列 alpha 放开，行动画跑完整列仍是全透明，只剩窗背景的模糊。
  - 修复：层切换分支先把 `newColumn.alpha = 1f`，再逐行做屏外左入。
- 大胶囊、普通新增行、普通新消息刷新（交叉淡变）均不受影响。版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测148.apk」。

## dev-150（测147，未发布）— 小胶囊应用↔联系人切换：旧行右出、新行左入
- **诉求**：小胶囊里点应用胶囊进联系人胶囊时，旧应用胶囊先向右飞出，新联系人胶囊再从左滑入；只改小胶囊，不动大胶囊。
- **App API 版（AppRowPanel）**：`rebuild` 增加层切换标记；应用层↔联系人层互切时，旧行照旧 `exitRight` 右出，新行 `enterIn` 晚半拍（EXIT_MS/2）从屏外左侧飞入；普通新增/删除行仍走原来的并行补位 + 24dp 轻微滑入。
- **宿主注入版（InboxPanelView）**：`present` 增加层切换判定；层切换时旧列逐行右出飞出、新列晚半拍屏外左入（复用行级右出/左入曲线与 cascade 时序）；普通新消息刷新仍走原交叉淡变，不重播横向进出。
- 时序取轻微叠化（旧行右出约一半新行入场），非完全串行；左入起点与右出飞出对称（屏外）。版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测147.apk」。

## dev-149（测146，未发布）— 诊断页支持复制文字版
- **诉求**：诊断长图只能截图反馈，希望能直接复制/导出文字。
- **改动**：通知诊断对话框正文改为可长按选词的等宽 TextView（ScrollView 包裹）；新增「复制」按钮，一键把整段诊断写入剪贴板，头部带版本号、时间戳和设备型号，Toast 提示字数；复制被系统拦住时可退成长按正文选择。
- 未引入 FileProvider、不改 manifest；本轮不做落盘 txt 分享。版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测146.apk」。

## dev-148（测145，未发布）— 诊断口径分离：探针结论不再被收起后的 nativeBlur 残留盖掉；小面板补探针入口
- **现象**：21:46 探针在 32dp 临时半径下判有效（比=0.12），但收起后再开诊断，材质段仍报「App 侧窗模糊未接通 / View 自绘磨砂」，和探针结论矛盾。
- **根因**：`GlassStyle.nativeBlur` 是进程态，大胶囊 `detachWindow` 时复位成 false；诊断页拿这个残留 false 当「模糊通没接通」的依据，于是收起后误报未接通。持久化的探针结论（`BlurProbe.state/detail`）其实没丢。
- **修复一（诊断分离）**：`GlassStyle.describe()` 改按探针结论 + 系统跨窗模糊总开关表述，不再依赖 `nativeBlur`；诊断页拆成两行——「当前窗材质」按大/小胶囊在屏状态给（无在屏窗 / 在屏真模糊 / 在屏快照兜底），「探针结论」单独列持久化实测结果。不再用收起后的残留值误报。
- **修复二（小面板探针）**：`AppRowPanel` 以前只读全局 `BlurProbe.state` 跟大胶囊结论走，自己的行窗从不量梯度。现在 state=UNKNOWN（还没全局结论）时，建窗后在本扇行窗上跑一次 `BlurProbe.ensure` 实测；判死当场切回快照玻璃。已有 WORKS/BROKEN 结论则沿用，不重复截屏。
- 遗留：32dp 实测有效 ≠ 设置里 8dp 有效；WORKS 落盘后下次建窗仍按设置半径，8dp 档是否糊得住需在 16~24dp 下再看观感。版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测145.apk」。

## dev-147（测144，未发布）— 公开 API 真模糊可重测：加窗口属性诊断 + 临时大半径
- **现象**：设置里重开「胶囊磨砂」不会重测，诊断永远停在「无效 0.91」，大/小胶囊一直是快照玻璃。
- **根因（死锁）**：`BlurProbe.ensure()` 第一行 `if (running || state != UNKNOWN) return`，而 `state` 会落盘到 SharedPreferences；判一次 `BROKEN` 后永远不再测。`MediaIslandView.attachWindow` 又只在 `GlassStyle.nativeBlur` 为真时才调用 `ensure`，`nativeBlur` 的计算里含 `state != BROKEN` —— 两边互相锁死。全工程也没有任何地方调用 `BlurProbe.reset()`。
- **修复一（可重测）**：`ensure()` 增加 `force` 参数；`attachWindow` 的调用条件改成 `nativeBlur || state == UNKNOWN`，即使半径没设上（`radiusOk=false`）也跑一次，至少把窗口属性拿回来。设置页「胶囊磨砂」卡片新增「重测公开 API 真模糊」：`reset()` → 在屏大胶囊临时切 live 薄着色 → 用**至少 32dp** 的临时半径实测（8dp≈22px 分不清「半径太小」和「根本没糊」）→ 回写结论、恢复设置半径、刷新材质。
- **修复二（诊断）**：`BlurProbe` 新增 `lastWindowDiag`，记录 `type / flags / BLUR_BEHIND / blurBehindRadius`；`setBackgroundBlurRadius` 抛的异常不再被 `runCatching` 吞掉，写进 detail 和 `GLASS/模糊实测` 链路。诊断页新增「模糊窗属性」一行。
- 说明：本轮不改默认承载，大/小胶囊仍是 App 进程公开 API；`FLAG_BLUR_BEHIND` 暂不默认加（Flyme 历史上会糊整屏），等这次实测结论再决定是否做 A/B。
- 版本仍 1.03.68（336），测试包「气泡胶囊 1.03.68-测144.apk」。

## dev-146（测143，未发布）— 碎纸改独立覆盖层，原窗背景虚化不再被摘
- **现象**：横滑过删除阈值后，碎纸那一下背景虚化**当场消失**，碎片在纯透明/纯色底上落下。
- **根因**：`shredThen()` 要把行窗往下拉长到屏底（碎片落 170~300dp，不拉长会被窗边界裁掉）；而窗背景就是一枚 58dp 胶囊的玻璃/真模糊，拉长后会变成一条顶到屏底的长玻璃板或长模糊板，所以代码只能先 `setBackgroundBlurRadius(0)` + 背景透明 + `windowBlur=false` —— 材质一摘，碎纸期间自然不糊了。
- **修复（方案 B）**：碎片改画在**独立的全屏透明覆盖 Dialog** 里（`MATCH_PARENT`、`FLAG_NOT_TOUCHABLE / NOT_FOCUSABLE / LAYOUT_IN_SCREEN / NO_LIMITS`、无 dim、`TOP|START`），起点用 `row.getLocationOnScreen()` 的原胶囊屏幕坐标，碎片落出窗边界也不会被裁；**原行窗不再拉长、不再摘材质**，行内容 `alpha=0` 留在原位撑住容器尺寸（摘掉行会让容器塌成 0 高，`windowPill` 的圆角轮廓跟着画不出来），窗还是那枚 58dp 玻璃胶囊，真模糊/快照玻璃继续糊到碎片落完。
- **防残影（dev-26 的坑）**：覆盖窗引用挂在 `RowWindow` 上，碎纸收尾 `removeAllViews()+dismiss()`；`dismiss()`（面板收起/整组到点/外部摘窗）同步销毁；另加 `total+2500ms` 超时守护，动画回调被卡住也会强收；覆盖窗建不起来时回退旧的窗内碎纸路径，保证行删得掉。
- **诊断**：`SHRED` 新增 `覆盖层 loc=(x,y) 行=WxH 窗高保持=N`，另有 `覆盖层守护/超时强制收尾`、`建窗失败` 两条，真机可区分走的是哪条路。
- 版本仍 1.03.68（336）。

## dev-145（测142，未发布）— 小胶囊接真实时的窗口级模糊
- **现象**：小胶囊的背景不随画面实时变，像贴了一张几秒前的旧截图（大胶囊是实时的）。
- **根因**：小面板每行是 `wm.addView(container, lp)` 的裸 overlay 窗，**没有 Window 对象**，而 `Window#setBackgroundBlurRadius`（唯一的公开真模糊入口）只能在 Window 上调用——所以小胶囊从来只能吃 `GlassSnapshot` 的 root `screencap` 快照：TTL 30s、`startLive` 最快 650ms/拍（之后 2.5s）、而且只有**大胶囊在屏时**才启动补拍，小面板单独在屏时干脆不拍。
- **修复**：行窗载体换成 `Dialog`（与大胶囊、拆窗消息行同一条已验证路径），show 前后各设一次 `setBackgroundBlurRadius`，行背景置空、材质统一交给窗背景 `windowPill`：真模糊时只留薄着色 + 高光 + 颗粒，系统每帧自己糊；半径设不上或实测判死时当场回退快照玻璃。
- **窗宽跟着胶囊走**：窗宽从整屏宽改为胶囊宽（复用行也会同步）——窗级模糊的糊区就是整扇窗，还按屏宽建窗会糊出一条横贯全屏的矩形光板。
- **碎纸**：窗要往下拉长到屏底，开始前先摘掉窗级材质（模糊半径归 0 + 背景透明），只让碎片悬空落下，避免拉出一整条长玻璃板。
- **滑杆刷新**：`refreshMaterials()` 从「刷行背景」改为「按当前口径重铺每扇窗的材质」，改亮度/模糊强度即时生效。
- 诊断：每扇行窗挂上时记一条 `GLASS`，含 `realBlur/cross/probe/radiusFail`，真机可直接判有没有走上真模糊。版本仍 1.03.68（336）。

## dev-144（测141，未发布）— 修小胶囊跟着大胶囊下划走出两倍距离
- **现象**：下拉大胶囊时，下方小胶囊下移幅度约为大胶囊的 **2 倍**。
- **根因**：服务端 `hostPanelY()` 取 `liveBigBottomPx()` 实时底边来让位，而 `visibleBottomPx() = p.y + 高`，拖动中 `p.y` 已经含本次下划偏移；geom 让位轮询（120/200ms 一拍）把这条「静止底 + 偏移」算成新的 `topY` 推给面板。`layoutRows()` 据此把每行 `restY` 改写到被抬高的基准，随后 `offsetRows()` 再套一次 `dragOffset`——**基准被抬高一次、偏移又叠一次**，合计约两倍。
- **修复**：外部拖动期间（`dragOffset != 0`）冻结基准：`setGeometry()` 不再采纳被抬高的 `topY/width`；`layoutRows()` 拖动分支不再 `moveTo(target)` 重写 `restY`，只在现有冻结基准上套 `restY + dragOffset`；摘行补位、中途重建同样按冻结基准落位。偏移只由 `dragOffset` 这一条给，不再有第二条让位链路叠加。
- **诊断**：行窗 `report()` 新增 `rest=基准y`，对照 `win=…@x,y` 即可看出基准是否又被抬高（`lp.y - rest` 应恒等于当前偏移）。
- 遗留：注入版 `InboxPanelView`（宿主承载）同一条实时底边让位链路本轮未改，若宿主模式复现两倍距离再按同口径冻结；版本仍 1.03.68（336）。

## dev-143（测140，未发布）— 大胶囊下划带小胶囊：松手同一拍回位
- **现象**：按住大胶囊下划，下方小胶囊跟着下移后**停在下边回不来**（偶尔还会在动画期间干脆不跟）。
- **根因**：`AppRowPanel.offsetRows()` 有三道早退（`groupAnim != null` 等），`releaseRows()` 又要等 210ms 再逐行 `moveToAnimated`；只要那一次回弹被 `groupAnim`/`closingUp`/重建跳过，就再没人把小胶囊拉回基准位——偏移是直接写在 `lp.y` 上的，没有状态可恢复。
- **修复**：外部拖动偏移改成有状态的 `dragOffset`：跟手时随时可改（先停掉正在跑的回弹）、中途重建按它落位；松手一律立刻起一条 `springGroupToRest(H_SPRING_MS=220ms)`，与大胶囊整窗回弹同一条时长和曲线，两块同时落回。
- 版本仍 1.03.68（336）。



> 规则：本文件只追加、不覆盖。每轮改动追加一节；**版本号与内部版本号在用户说「发布」之前保持不变**，
> 只有发布版才 bump（`app/build.gradle.kts` 与 `META-INF/xposed/module.prop` 同步改）。

## dev-142（测139，未发布）— 修小胶囊点不动的真正拦路：行 View 把 DOWN 吃了
- **根因**：`AppRowPanel` 的手势 `OnTouchListener` 挂在整扇窗的 `container` 上，而 dev-140 加的 `restoreTouchable()` 把**行 View** 设成了 `isClickable = true`，又没有给它设 `OnClickListener`。ViewGroup 只把「没被子 View 消费」的事件交给自己 listener —— 行一旦 clickable 就会吃掉 `ACTION_DOWN` 然后什么也不做：没有点按、没有跟手、没有按压反馈，连 `TOUCH` 诊断都不会出现。这就是「胶囊看得见、怎么点都没反应」的最后一层。
- **修复**：`restoreTouchable()` 改为 `row.isClickable = false`；行与容器**都**挂同一个 `onTouch`，事件无论落在胶囊上还是整条带上都进同一套手势。`exitRight()` 的不可触摸标志仍在复位时清掉。
- **诊断**：`挂窗后` 一行新增 `click=行/容器`，可直接确认没有 clickable 子 View 抢事件；UP 增加「raw 全 0 的幽灵事件」兜底，未跟手时按点按处理。
- 版本仍 1.03.68（336）。

## dev-141（测138，未发布）— 胶囊盘统一 + API 小胶囊按注入口径重做
- **小胶囊从测129口径重做**：`AppRowPanel` 不再保留 dev-131 那套「整组纵向状态机」（`verticalGest/verticalSpring/fadingUp/fadeGen/pendingRebuild` 五件套），收敛成一条整组跟手：按下定格每行基准 → 移动整组写同一组目标值 → 松手只走「清空 / 上滑淡出 / 140ms 回弹」三选一；整组动画同一时刻只允许一条，重建期间到达的刷新统一挂起、动画结束后再对账。
- **上下划动画对齐 UI 注入版**：下划阻尼 0.7、72dp 淡到 0.65 并清空；上滑 1:1 跟手、110dp 参照淡到 0.1、44dp 过线后整组上浮 28dp / 230ms 淡出；未过线统一 140ms 回弹。与注入版 `InboxPanelView` 同一条 `CapsuleSwipe` 常量。
- **点按不再被跟手吞掉**：开始时跟手门槛 = 系统 `scaledTouchSlop`；松手按「总位移 < slop」判点按，即使中途跟过一小段也先归位再打开，不再出现「胶囊看得见、按下去没反应」。
- **按住暂停 / 松手重置**：DOWN 调 `CapsuleCountdown.touchDown()` 暂停整组并同步宿主；UP/CANCEL、摘窗、强收都补 `touchUp(dwell)`，整组从满时长重数，避免漏 UP 把计时永久按住。
- **动画并发自检**：整组动画被新动作接管时记一条 `ANIM 整组动画被接管`；UP 诊断新增 `tap=真/假`，可区分「手势吞点按」「窗在屏外」「回调未路由」。
- **胶囊盘图标双向同步**：宿主 `hostFlowerState` 现在随状态回传自己的图标环；App 只有在**自己队列为空**时才采用宿主这份（`FlowerIcons.ringBitmaps`），其余情况仍是 App → 注入覆盖。
- **胶囊盘位置/尺寸统一**：App 侧三处承载（本地花窗 / 岛窗 / 预览）都走 `FlowerSlot`，默认回落改成「App 花窗 + 上下各 12dp 透明边」，花心与注入侧同一落点；岛窗的 `+30dp 触条`（花心低 15dp）降级为可选。
- **新增设置**：外观 → 位置与尺寸 → 「注入失败回落到 App 花窗」；关闭则用岛窗 +30dp 触条。切换后当前这朵花按新承载原地重开。
- **音乐岛音柱静音归零**：`SpectrumTap.silent()` 为真时五根柱直接 0 高度，不再退回节拍动画；只有完全拿不到频谱（无权限/未启动）才走节拍兜底。
- 验证：`compileReleaseKotlin -q` 通过；版本仍 1.03.68（336）；待真机确认点按、上下划、按住暂停与两种回落承载。

## dev-140（测138，未发布）— 修复 API 小胶囊点按被纵向手势吞掉
- **根因**：API 小面板 `AppRowPanel` 的纵向跟手门槛曾压到 2dp（约 5.5px）。普通点按时手指自然漂移超过这个门槛就会被标成 `moved/vertical`；松手时 `endGroupVertical()` 小位移回弹并返回已处理，导致 `onTap()` 被跳过，表现为胶囊可见、按下却不开应用。
- **修复**：API 行窗横/纵手势门槛都恢复为系统 `scaledTouchSlop`；`rebind()`、淡出复活和入场时统一恢复 `clickable` 并清除 `FLAG_NOT_TOUCHABLE`，避免复用行残留不可触摸标志。
- **诊断补强**：UP/CANCEL 记录行窗真实坐标、透明度、窗口 flags 和纵向手势是否已处理，便于区分「手势吞点按」「窗在屏外/不可触摸」「点按回调未路由」。
- 验证：`compileReleaseKotlin` 通过；待 Release 打包、R8/资源收缩、签名与对齐校验通过后发布。

## dev-139（测137，未发布）— API 小胶囊点按慢/点不动
- **根因一：行窗整扇从屏外滑入**。`AppRowPanel.RowWindow.enterIn()` 原来把 `lp.x` 从 `-(rowW+16dp)`（约 -824px）动画到 0，时长 90ms 起步 + 260ms。窗口本体还在屏幕外时，手指点到的就是空桌面；时间链里 `loc=(-824,134)` 就是这一帧。
- **根因二：首次落点从 134px 变 316px 还在补位**。点花瞬间大胶囊还没量完高，API 面板先按 134px 建窗，80ms 后才算出 316px；这 182px 若走 210ms 补位，手指按 316px 时窗还在半路。
- **修复**：行窗 `lp.x` 始终留在最终位置，只给行 View 做 24dp `translationX` 入场，触摸命中区不再飞；诊断加 `tx` 与真实 `container.alpha`。API 面板开头 320ms 的几何修正直接 `setGeometry(..., repositionNow=true)`，不再播补位动画。
- 版本仍 1.03.67（335）；待真机点小胶囊确认 DOWN/UP 立即入链路。

## dev-138（测136，未发布）— 大/小胶囊统一公开 API + 设置菜单清理
- **API 大胶囊并入同一开关**：`IslandPrefs` 新增 `capsulesUseApi()`，大胶囊（`MediaIslandView` 主窗 + `CapsuleRowWindow` 行窗）和小胶囊（`AppRowPanel`）共用 `row_panel_api`；老配置里关着的一次性打开，之后尊重用户手关。
- **大胶囊消息路径接开关**：`showBigMessage()` 在开关关闭时回落旧岛窗/宿主；点花展示最新一条也优先走统一大胶囊 API 路径。
- **删除没用的开关**：移除“接管原生媒体面板”；它只有 UI 和 `KEY_MEDIA_HOST_PANEL` 读取函数，没有任何实际调用点。顺带清掉同样无入口的 `flyme_live_capsule` / `live_media_capsule` 死键。
- **删除重复菜单项**：“打开控制面板”和“黑色控制面板”写的是同一个 `KEY_CONTROL_PANEL`，保留外观页的“黑色控制面板”；“游戏白名单”在首页和通知页重复，通知页那份删除。
- **菜单重新分类**：
  - “小胶囊走公开 API”从“胶囊磨砂”移到“系统与权限 → 胶囊承载”，改名“大 / 小胶囊走公开 API”。
  - “游戏里隐藏整套 / 横屏看视频也隐藏”从“通知与胶囊”移到“游戏与全屏 → 显示规则”，首页分类同步改名。
  - “系统与权限”页删掉与首页重复的“通知使用权 / 悬浮窗权限”，只保留系统注入与生效操作。
- 版本仍 1.03.67（335）；待真机确认开关默认开启、设置页无重复项。

## dev-137（测135，未发布）— API 大胶囊拆出的行窗接入按住暂停
- **上一张检查表漏了 API 大胶囊这一行**：`MediaIslandView` 主行走公开 API 窗，附加行（音乐/通话/下载/消息）会拆到 `CapsuleRowWindow`，同样是一行一窗的公开 API 承载。主行早就接了 `CapsuleCountdown`，但 `CapsuleRowWindow.attachTouch` 只处理位移/点击，DOWN/UP 完全没碰计时，所以按住拆出的消息行/音乐行仍会被整组计时收走。
- **`CapsuleRowWindow` 增加按住回调**：`show()` 新增 `onTouchDown/onTouchUp`，`attachTouch` 在 DOWN 命中行内容且不是按钮时调用，UP/CANCEL 统一解除；`forceDismiss` / 延迟撤窗补一次释放，避免手指没收到 UP 时整组永久暂停。
- **`MediaIslandView` 接线**：`attachSlot()` 把 `capsuleTouchDown()/capsuleTouchUp()` 传给每个拆出的行窗，和主窗走同一个 `CapsuleCountdown`，并继续向宿主同步 DOWN/UP。
- 验证：`compileReleaseKotlin -q` 通过；版本仍 1.03.67（335）；待真机按住音乐岛下方的消息行、通话行、下载行，确认按住期间不缩、松手后从满时长重数。

## dev-136（测134，未发布）— 按住任意小胶囊只保留一把回缩时钟
- **根因**：注入小面板 `HostInboxPanel` 建出的 `InboxPanelView` 没有 `bindSharedTimer()`，`sharedTimer` 一直是 false。它自己排了一把 5 秒 `autoHideRunnable`，同时 App 侧 `resumeSharedTimerForHost()` 又给 `hostPanelOwner` 注册了一把 `CapsuleCountdown`。按住时 DOWN 只移除了宿主本地那把，App 那把仍在倒计时，到点 `panelHide` 把面板收走，于是“按住仍自动回缩”。
- **宿主面板不再自己数**：`HostInboxPanel.show()` 每次显示/刷新前调 `p.bindSharedTimer()`，关闭宿主面板的本地 5 秒自收；`InboxPanelView` 增加 `usesSharedTimer()`（注入面板即使 bind 漏掉也按共享计时处理），DOWN/UP 统一走 `CapsuleCountdown.touchDown()/touchUp()` 并转发给 App。
- **宿主不注册 panelAction**：`InboxPanelView.refreshSharedTimer()` 对 `systemWindow` 直接返回，宿主进程不调用 `CapsuleCountdown.showPanel()`。面板的回缩动作只在 App 侧注册，宿主只负责画和转发 DOWN/UP，避免同一块面板两把闸门。
- **撤回胶囊保持独立**：`showUndo()` 仍 `sharedTimer=false` + 本地 5 秒计时，`undoMode` 下不参与共享暂停，避免撤回层被整组计时提前收走。
- 验证：`compileReleaseKotlin -q` 通过；版本仍 1.03.67（335）；待真机分别按住 App 小面板、API 小面板、注入小面板，确认按住期间不缩、松手后从满时长重数。

## dev-135（测133，未发布）— 宿主逐行模糊区域逐帧跟随
- **根因**：`InboxPanelView` 的宿主逐行区域只在 `relayout()` 发现 `p.y` 变化、或删除动画结束后 120ms 才补下发；单行横滑删除是**高度变、y 不变**，120ms 回调又可能撞上 `swipeAnimating` 被 `rowsMoving()` 挡掉，旧 `setBlurRegions` 矩形就留在被删行位置，形成一块没有内容、只有背景模糊的“影子”。
- **改为 pre-draw 逐帧对齐**：宿主小面板建窗时挂 `ViewTreeObserver.OnPreDrawListener`，每一帧用 `row.getLocationInWindow()` 重新算每行在窗内的矩形；签名（行对象 + left/top/w/h）变化才调 `RowBlurRegions.applyOn`，签名不变不重复反射。入场、退场、横滑、补位、整组拖动、窗口让位全部走这同一条，SurfaceControl 区域始终贴着行。
- **不再先 clear 再等停稳**：`noteRowsMotion()` 和 `HostInboxPanel.pushRowRegions()` 去掉动画开头的 `clearOn`；`setBlurRegions` 是整体替换，新区域直接覆盖旧区域，避免“胶囊还在飞、磨砂先消失”的闪断。只有行列表为空、撤回层、摘窗时才 clear。
- **窗移动不重复刷区域**：区域坐标是窗内坐标，窗口整体移动时 SurfaceControl 和内容一起走；`relayout()` 的 y 变化只 `invalidate` 一帧，不重置签名，避免拖动/让位时每帧反射下发同一组矩形。
- **撤回层隔离**：`showUndo()` 进入实心撤回胶囊时清掉上一层的逐行区域，并让 pre-draw 在 `undoMode` 下跳过重下；`present()` 回到普通层后自动恢复。
- **摘窗兜底**：`hideNow()` 先移除 pre-draw 监听并 `RowBlurRegions.clearOn()`，再摘窗；避免窗口销毁后仍残留 SurfaceControl 区域。
- 验证：`compileReleaseKotlin -q` / `assembleRelease -q` 通过；版本仍 1.03.67（335）；待真机确认单行删除、整行滑出、补位、整组拖动、收起/展开时不再出现无内容的磨砂影子。

## dev-134（测132，未发布）— 撤回恢复后旧计时/分组摘要回灌
- **清空时撤掉宿主面板的整组 action**：`clearAllMessages` 以前只 `panelHide` 收窗并把 `hostPanelActive=false`，但 `CapsuleCountdown` 里 `hostPanelOwner` 的旧 `panelAction` 还在。撤回后 `showContactLayerOnHost` 再挂计时时，`showPanel` 会因 owner 相同判定为“原地刷新”，沿用已经到点的旧 deadline，面板可能刚恢复就又被收走。现在清空时一并 `CapsuleCountdown.hidePanel(hostPanelOwner)`。
- **撤回恢复走 fresh 计时**：`showContactLayerOnHost` 补上 `resumeSharedTimerForHost(fresh = true)`，并让 `resumeSharedTimerForHost` 支持 `showPanelFresh`。撤回后联系人层按一次全新露面重新数满 `messageDwellMs`，不再继承上一轮/清空前的硬顶。
- **跳过聊天分组摘要**：微信清空后常重发一条 `id=0` 的 group summary。监听器原来只把 `isGroupSummary` 写进诊断、没有过滤，摘要会被当成新消息收进队列，撤回恢复后大胶囊自己又弹出来，还会因 `MAX=16` 挤掉刚恢复的最旧一条。现在聊天类摘要一律跳过；其它应用只在同组已有真实子通知时跳过，避免误吞只有摘要的通知。
- **撤回快照 6 秒过期**：`lastClearedAt` 落点后，超过 6 秒的迟到点击不再恢复旧消息，避免撤回胶囊超时后旧快照被二次使用。
- 验证：`compileReleaseKotlin -q` / `assembleRelease -q` 通过；版本仍 1.03.67（335）；待真机确认清空 16 条→点撤回后联系人层完整恢复并停留满 5 秒、不再自己弹大胶囊。

---

## dev-133（测131，未发布）— 黑色消息行 + 宿主面板压叠
- **独立消息窗材质兜底**：`CapsuleRowWindow.show()` 不再无条件把 `GlassStyle.nativeBlur` 当窗级真模糊。新增与主窗同一套判据：磨砂开 + 系统 `isCrossWindowBlurEnabled()` + 主窗 `nativeBlur` 实测有效才走 live tint；否则窗背景直接走 `windowPill(blurBacked=false, trackSnapshot=true)` 快照玻璃。`show()` 后 `setBackgroundBlurRadius` 失败也立即切回快照玻璃，不再留下「只剩 36% 近黑 tint」的黑板。
- **去掉独立窗双层材质**：同一行以前可能同时挂「行快照玻璃 + 窗快照玻璃」，两层黑叠在一起；现在一行窗只由窗背景画一层，只有磨砂整个关闭时才给行纯色底。
- **宿主小面板优先用 App 下发的 y**：`HostInboxPanel.show/updateGeometry` 以前优先用宿主自己的 `BigCapsulePanelHost.visibleBottomPx()`（只看主窗，不含拆出去的消息行），于是把面板顶到拆窗消息行上。现在只要 App 给了有效 `panelGeom y`（按 `DockBus.bigPanelBottomPx` 含全部在屏行算），就一律以 App 的 y 为准，宿主实测底边只做无值兜底。
- **进程恢复不再弹旧黑板**：`IslandOverlayService.onCreate` 的队列恢复预览不再直接走旧 `IslandView(旧)`（实心 `#0A0A0C`，会压在小面板上）。宿主已接管时直接跳过恢复预览；否则优先走统一 `showBigMessage()`，失败才回退旧窗。
- **补 GEOM 诊断**：宿主面板每次让位/补对齐都记 `GEOM`（y、宽、大胶囊高度、记录底边），下一张链路图能直接核对面板有没有跟着拆窗行下移。
- 验证：`compileReleaseKotlin -q` / `assembleRelease -q` 通过；版本仍 1.03.67（335）；待真机确认黑色消息大胶囊与宿主小面板压叠。

---

## dev-132（测130，未发布）— 避让/碰撞收口：API 面板也参与大胶囊让位
- **补 `DockBus.smallPanelShowing`**：`AppRowPanel` 在 `rebuild` / 空层 / 收尾 / 强摘时同步这个标记；此前只有注入面板会写，API 面板开着时大胶囊逻辑以为下方没有小面板，新消息会直接压上来。
- **新消息分支覆盖 API 面板**：`IslandOverlayService` 的“面板开着→先让位再放大胶囊”原来只认 `panel`（InboxPanelView）；现在同时认 `rowApiActive + rowPanel.isShowing()`。新窗口先 `deferEnter`，`AppRowPanel.reposition(animated, onEnd)` 让整组行下移后再 `startDeferredEnter()`；大胶囊落位后再 `refreshApiPanel()` 补新行。
- **让位锁 watchdog 不再硬起跑**：`MediaIslandView` 的 `enterWatchdog` 在 `holdPanelYield && smallPanelShowing` 时 200ms 顺延，不再 420ms 后强行压过小面板；`DockBus.onSmallPanelIdle` 在面板松手/回弹结束时补一次“重新让位→放行”。
- **拆窗底边修正**：`MediaIslandView.visibleBottomPx()` 和 `DockBus.bigPanelBottomPx` 从 `stackHeightDp()`（不含拆出去的消息行）改为 `panelHeightDp()`（含全部在屏行）；`visibleHeightDp()` 的兜底也改用 `panelHeightDp()`。否则音乐+拆窗消息时小面板会按短底边落位，压在消息行上。
- **注入面板同步实测底边**：`InboxPanelView.panelY()` 除 dp 估算外，也取 `max(DockBus.bigPanelBottomPx, liveBigBottomPx)` + 8dp，避免大胶囊拖动/拆窗时注入面板停在旧高度。
- **花朵回位**：`AppRowPanel` 空层/收尾/强摘统一走 `notePanelGone()`，清 `smallPanelShowing` 并触发 `DockBus.onPanelClosed`，避免花朵停在面板让位时的半空位置。
- 验证：`compileReleaseKotlin -q` 通过；未改版本号；待真机确认大胶囊常驻/新消息/拆窗/拖动四类场景下小面板不再压叠。

---

---

## dev-131（未发布）— 小胶囊统一 App 版 + 上下划改注入口径 + 整组计时暂停/重置
- **小胶囊以 App 版（`AppRowPanel`）为统一承载**：多会话应用点按不再先 `hide("点应用")`，而是留在同一块面板上让 `showContacts` 按 key 对账——旧应用行逐个右出、新联系人行逐个左入（`lead=0` + 70ms 错峰），和 App 版换层动画一致；只有「应用下只有 1 个会话、直接开聊天」才先收面板。单会话直达 / 联系人点按仍先 `hide`，避免聊天页上残留面板。
- **上下划按 UI 注入版整组执行**：`AppRowPanel` 的纵向手势从「只动被按的那一行（下划才整组跟）」改成整组跟手。下划 `dy*0.7`、alpha `1-f*0.35`，72dp 震动 + 「松手清空 N 条消息」并锁定清空；上划 `dy` 1:1、alpha 按 `1-(-dy/110dp)*0.9`，44dp 过线后整组上浮 28dp、230ms 淡出再摘窗；未过线整组 140ms 回弹（默认加减速，同 `springPanelBackTo`）。`BigCapsuleGesture` 新增可选 `verticalSlopPx`，小面板传 **2dp**，纵向进入跟手门槛和注入版一致（大胶囊仍用原 slop）；横滑仍只动被按行。
- **同时执行冲突清理**：`touchEnd` 不再无条件 `layoutRows`（以前会和上滑淡出/整组回弹抢 y）；纵向手势不再调 `DockBus.panelGroupRelease`（以前 210ms 后补一次 `moveToAnimated` 会把回弹/淡出拽回）；`fadeAllUpThen` 收尾改 `hide(skipExit=true)`（以前淡完再右出一次）；按住/回弹期间到达的刷新挂 `pendingRebuild`，松手后再对账，且最新 `rebuild` 会作废旧挂起；`rebuild` 遇到正在淡出会先作废该批次（`fadeGen`），避免 230ms 后旧回调把新面板收掉；入场/退场动画取消加 `canceled` 护栏，取消时不再把行拉回 x=0 或重复 `dismiss`；退场行立即设 `FLAG_NOT_TOUCHABLE`，换层时旧行不再和新行一起可点；`finishPendingDismiss` 只处理真正的长按待摘，普通松手不再提前摘掉正在淡出的那一行；`hide/forceHide` 取消回弹时保留拖到位移直接右出；`releaseRows()` 的 210ms 延时回调补上 `verticalGest/verticalSpring/fadingUp` 守卫，避免延时补位把新手势/淡出的 y 拽回基准。
- **计时统一暂停 + 从零重置**：`AppRowPanel` 的 DOWN/UP 收口到 `notifyTouchDown/notifyTouchUp`，面板 hide/forceHide/行被外部摘走时统一 `releaseTouchIfHeld` 解暂停，避免手指没收到 UP 留下 `paused=true`；`CapsuleCountdown.touchUp(duration)` 支持按当前胶囊停留时长重置，并把 `groupStartAt/groupBornAt` 一起归零重算，旧 episode 或 20s 绝对上限不会再削掉重置后的时长；`InboxPanelView` 非共享计时的撤回面板松手也改成满 5s 重置；`MediaIslandView / IslandView / StatusBarIsland` 的 UP 广播补上同一绝对 `deadline`，两个进程不再各数各的。
- **收起/重排补护栏**：`InboxPanelView.hide/forceHide/clearAllWithShred/hideNow` 与 `AppRowPanel.hide/forceHide` 在面板被收起、手指还没收到 UP 时统一补一次 `touchUp(d)`，避免整组计时永久停在暂停态；`AppRowPanel.layoutRows()` 增加 `verticalGest/verticalSpring/fadingUp` 守卫，`showApps/showContacts` 的 `setGeometry(repositionNow=true)` 在回弹/淡出期间不再把行 y 拽回基准；`RowWindow.onSwipeUp` 已无调用，删除。
- **复核/优化**：整组回弹从「每行一个 ValueAnimator」收成一个整组动画；纵向基线/目标用 HashMap 一次算好，逐帧只写 `lp.y + container.alpha`；无挂起对账时不排 320ms 空任务；淡出批次号、入场取消标记、回弹取消清理都做了幂等。
- 待真机确认：① 多会话应用点按后旧行右出、新行左入是否同时进行且无叠字/误点；② 上下划是否整组一起跟手，下划 72dp 震动+提示、松手清空，未过线 140ms 回弹，上滑 44dp 后整组淡出；③ 上滑淡出中按回来、按住时来新消息、回弹中来刷新，是否还会闪回/提前收起/残留空壳；④ 按住小胶囊期间大胶囊/音乐/面板是否全停，松手后是否从满时长重新数（含撤回面板和跨进程宿主胶囊）。

---

## dev-130（测130，未发布）— 胶囊盘统一：App / 注入 / 岛窗 / 预览用同一套
- **图标跨进程同步（空图标不再退化）**：新增 `FlowerIcons` 作为应用图标的唯一来源——App 把收纳队列前 6 个应用的**图标位图本体**（64px，带包名缓存、缺失补系统默认图标）随 `ACTION_CONFIG` / `ACTION_HOST_FLOWER` 广播下发（`IslandBridge.EXTRA_TOP_ICONS`）；宿主存进 `IslandSystemUiHost.lastIcons`，`iconDrawables()` 先用这份图、没有才按包名自查。App 本地花窗与岛窗同样走 `FlowerIcons`。以前宿主重启 SystemUI 或广播未到时会少位、整圈角度重排退回花瓣，现在两边逐个图标同源。
- **落位与尺寸统一（以注入侧为准）**：`FlowerSlot` 重写成唯一盒模型：直径＝`dockDp`、触摸热区＝`max(直径, 48dp)`、窗口＝热区、花在窗口正中；贴孔时热区中心对孔心 + `dockXDp/dockYDp`，不贴孔时以状态栏带中心（读 `status_bar_height`，缺省 30dp）为基准，竖向偏移统一限 ±15dp；位置页那根「胶囊盒垂直偏移」滑杆和 `IslandPrefs` 读写也一起收到 ±15dp（以前 UI 给 -60~300，拖过 ±15 花不动，看着像滑杆坏了）。注入窗、`DockBus` 本地窗、`IslandView` 岛窗、位置页预览四处全部改用它，横屏也不再单独走 `yDp=0`。
- **注入失败兜底必须留触摸余量**：App 侧窗口（2038）永远压在状态栏窗口下面，落在状态栏带子里的那一段收不到触摸，这是 z 序决定的，没有别的绕法。所以注入不可用时保留两处例外：① `DockBus` 本地小花窗四周留 **12dp 透明边**（花仍居中，位置不变），花下面多出 12dp 可点；② `IslandView` 岛窗花态高度 = 热区 **+30dp**，花在窗口里居中，花心比注入侧低 15dp，但下半朵露到状态栏带子外，点得到。两个值提成 `FlowerSlot.FALLBACK_TOUCH_LOCAL_DP / FALLBACK_TOUCH_ISLAND_DP`，注入路径（`extraBelowPx=0`）完全不叠加。
- **音柱判据统一**：`FlowerView.drawBars` 的 live 判据由 `running` 改为 `running && !silent()`，静音时五根不再贴底成点；`SpectrumTap.start()` 先查本进程 RECORD_AUDIO，没有就直接标记「无录音权限，柱身走节拍」并跳过建会话（App 进程永远拿不到全局输出，宿主 SystemUI 有权限照常真 FFT）；真实与节拍柱身 alpha 统一 245，两侧亮度一致。
- **预览对齐真机**：原来 `previewFlower` / `previewPill` 各写一套窗口，现在合并成唯一的 `previewPlate`：真实形态（在播=胶囊）、真实图标、真实队列角标、`FlowerSlot` 盒模型，两处只差「保持多久」。
- **删死实例**：`MediaIslandView` 里固定 26dp、永远 GONE、从不 `setPill/setAppIcons/startSpin` 的 `dockFlower` 及其字段一并删除，避免以后误用。
- 待真机确认：① 应用盘的图标个数、顺序、大小在 App 与注入两侧完全一致（含刚重启 SystemUI / 广播未到的时刻）；② 花在贴孔与不贴孔两种设置下位置、直径一致，切横竖屏不跳位；③ 音柱 App 侧走节拍、注入侧走真实频谱且同一亮度，系统静音时五根不贴底；④ 位置页预览和真机落点/形态一致；⑤ 停用注入/注入失败时，点花的下沿（岛窗是下半朵）能正常弹面板，不再出现「看得见点不动」。

---

## dev-129（测129，未发布）— 修音乐岛收起再展开封面丢失 + 封面来源诊断
- **会话渲染补回 URI 解码**：`renderFromSession` 以前只取 metadata 里的 ALBUM_ART / ART 位图，不解析 ALBUM_ART_URI / ART_URI；番茄畅听这类只给 URI 的播放器，收起→展开走会话路径时首帧拿不到封面。抽出统一的 `artFrom(meta)`（位图 → 位图 → URI 解码 → URI 解码），`sessionArt()` 与会话渲染都走它，和通知路径同一条取数链。
- **元数据回调同步封面缓存**：`onMetadataChanged` 以前直接 `setImageBitmap`，不回写 `artKey` / `NowArt`，回调贴图后缓存与画面脱节；改走 `applyArt`，URI 解码一并补上。
- **封面来源落诊断**：`applyArt` 新增 ART 事件，记录封面来自 session / notif / nowart / icon 哪一路、尺寸与包名；下一轮真机链路图能直接看出是会话空、通知空还是缓存兜底。
- **宿主花陈旧封面重捞**：`NowArt.pullFromSystem` 以前只在缓存为空时自捞，旧图挂着就一直不刷新；放宽为缓存空或超过 120s 陈旧也重捞（捞不到保留旧图，不清空）。
- 待真机确认：① 音乐岛收起成花再点开，封面是否正常回来（不再停在上一首 / 应用图标）；② 链路图 ART 事件里封面来源是哪一路；③ 切歌后花上唱片封面是否跟着更新。

---

## dev-128（测128，未发布）— 大胶囊动画对齐：主窗 / 每行独立窗同一套曲线
- **退场对齐（自动回缩 / 点按跳转）**：`CapsuleRowWindow.exitRight` 由「230ms Accelerate(1.2) + 单段线性淡」改成和 `rowsOutRight` 完全同一条：时间线性、alpha 走 **1→0.7→0.16→0** 三段（再乘窗的基准透明度）；去掉了窗口与 host 两层各写一次 alpha 的 α² 双淡。同一场收起里独立行不再比主窗行先黑。
- **单行横滑对齐**：新增 `CapsuleRowWindow.swipeOut()`，和 `rowSwipeOut` 同一条（230ms Accelerate(1.15) + 三段 alpha × 松手时透明度）。消息 / 音乐 / 通话 / 下载四个独立窗的横滑过线，都改成「窗飞出屏右缘再删」，不再是松手即摘窗的硬切。
- **单行上滑对齐**：`CapsuleRowWindow.fadeUpOut` 由 200ms Decelerate(1.2) 改成 **230ms 默认加减速**（同 `fadeUpRow`），上浮 28dp；消息 / 下载行独立窗上滑也改走这条（以前消息行是直接摘窗、没有任何淡出）。
- **手势跟手对齐**：独立窗横滑 / 上滑的透明度从「只淡 content」改成压在**窗口**这一层（玻璃和内容一起淡），屏上不再留一枚不透明的空壳；透明度还乘上窗的基准值（横屏视频 30% 不会第一帧跳亮）。`follow()` 同步同口径。
- **回弹对齐**：独立窗松手回弹按方向分：横滑 **220ms Overshoot(1.1)**（同 `rowSwipeBack`）、上滑 **140ms Decelerate(1.2)**（同 `springRowBack`），不再一律 190ms Decelerate(1.4)；主窗独占一行时的整窗回弹（`springWindowFollowBack`）同样按方向分。
- **手动收起对齐**：`fadeOutPanel` 现在会让所有独立窗走 `fadeOutWithPanel()` —— 和主窗同一条 230ms Accelerate(1.4) 一起淡；主行已淡到 0 但还有独立窗时不提前收尾，避免「主胶囊没了、余下几枚瞬删」。
- **入场补齐**：新建独立窗走 `enterIn()`（左移 16dp + 0.12→0.72→1 的 alpha，260ms Decel(1.55)），和主窗里 `rowEnter` 同口径；整块胶囊正在入场（`DockBus.bigCapsuleEntering`）时不重播，避免两种位移叠加。
- 退场中的行统一标记 `leavingRows`，reconcile 不会把正在淡出的独立窗重新挂回来；淡出途中按住也不再把窗拉回手势。
- 待真机确认：① 音乐 + 消息同时在屏时上滑收起，主行与独立行是否一起淡完（无先后硬切）；② 消息行独立窗横滑 / 上滑是否有完整飞出 / 上浮；③ 横滑回弹是否有轻微过冲、不硬；④ 新消息行独立窗出现时是否有左入 + 淡入。

---

## dev-127（测127，未发布）— API 单行删除改碎纸 + 删一行不再收起面板 + 诊断文字整理
- **API 删除加碎纸**：新增 `RowWindow.shredThen()`。横滑过线后不再右出，而是把这一行切成 16dp 竖条（6–12 片）往下掉：片间错开 8ms、加速下落 + 横漂 + 旋转、后 38% 淡出。碎片和注入版一样画在**这扇行窗自己**里——窗口只往下长高（顶边/x 不动）并设成不可触摸，所以碎片坐标就是行内坐标，收尾 `removeAllViews` 后不可能有残留。碎片首帧继承横滑时的透明度，不会再「先亮回实心再碎」。
- **删一行不再收起整块面板**：`showAppLayerApi` / `showContactLayerApi` 的 `onSwipeDelete` 去掉了 `hideApiPanel("删除后撤回")` + `showApiUndo`，改成 `left==0 ? afterInboxChanged() : refreshApiPanel()`。碎完 → 摘这一扇窗 → `removeWindow` 把下面几行 `moveToAnimated` 补位，面板继续开着。`showApiUndo` 已删除（不再有调用方）。
- 并发保护：`rebuild` 对账时跳过 `shredding` 的窗（既不重绑也不右出）；`hide/forceHide` 不为碎纸中的行起右出；`removeWindow` 在整组已清空时也会摘窗，碎纸窗不会残留在屏上；面板中途被收起时 `dismiss()` 会补跑 `onEnd`，数据照样删掉。
- **诊断文字整理**：`IslandTapDiag.formatTimeline` 从等宽表格改成一行一条：连续重复事件（事件/对象/绘制/细节全同）合并成一条并标 `×N（最后时刻）`，绘制方换短名（大胶囊 / API行窗 / 注入面板 / 宿主面板 …），细节截 46 字。`formatCompact` 同口径。设置页诊断增加分区标题：队列与胶囊 / 最近链路 / 材质与模糊 / 宿主与注入 / 系统通知。
- 待真机确认：① API 面板横滑删一行是否原地碎纸、下方行是否平滑补位；② 删完面板是否仍在（不会整块收起）；③ 删到最后一行时是否自然收起；④ 链路图里的重复 SHOW/HEIGHT 是否合成 ×N、读起来是否清爽。

---

## dev-126（测126，未发布）— 音柱固定银白 + 小胶囊字号再加大一档
- 真机反馈 ①：音乐胶囊右侧五根音频柱变黑。根因：`FlowerView.drawBars` 按 `GlassStyle.light()` 翻转柱身颜色，浅着色压在深色壁纸上仍是暗玻璃，深灰渐变（`#3A3F45→#24282D→#141619`）贴进黑玻璃里看不见。按方案 1：柱身固定银白渐变（`#F2F4F7→#C8CDD4→#98A0AA`），不再跟着底色翻转；删掉已失效的 `barsDark / setBarsDark`。
- 真机反馈 ②：应用小胶囊字体还是太小。标题 13.5→**15sp**，副标题 11.5→**12.5sp**，条数角标 12→**12.5sp**；API `AppRowPanel` 与注入 `InboxPanelView` 两条路径同口径。行高 58dp 未改，两行文字仍居中单行省略。
- 本包同时包含：dev-124 几何修复（实测底边 + 常驻跟随 + `GEOM` 诊断）、dev-125 新消息大胶囊字号（16/12.5/12）。
- 待真机确认：① 深色壁纸上五根音柱是否银白清晰、不再发黑；② 小胶囊标题/副标题字号是否合适，两行不被裁切；③ 大小胶囊是否还重叠。

---

## dev-125（测125，未发布）— 小胶囊 / 新消息大胶囊字号各加一档（含 dev-124 几何修复）
- 真机要求：小胶囊字体都加大一号，新消息大胶囊字体也加大一号。
- 小胶囊（API `AppRowPanel` 与注入 `InboxPanelView` 两条路径同口径）：标题 12.5→13.5sp，副标题 10.5→11.5sp，条数角标 11→12sp。头像首字母保持 12.5sp 未动。
- 新消息大胶囊行（`buildMessageRow`）：标题 15→16sp、副标题 11.5→12.5sp、条数 11→12sp；新增 `MSG_TITLE_SP/MSG_SUB_SP` 常量。音乐行仍沿用 `CAPSULE_TITLE_SP/CAPSULE_SUB_SP`（15/11.5），未放大。
- 行高 58dp 未改：两行文字（标题+副标题）放得下，标题/副标题仍是单行省略。
- 本包同时包含 dev-124 的几何修复：面板落点改读大胶囊实测底边、面板在屏期间常驻跟随、`GEOM` 诊断。
- 待真机确认：① 小胶囊标题/副标题放大后不被行高裁切、省略号正常；② 消息大胶囊放大后和音乐行并排时不拥挤；③ 顺带回看 dev-124 的重叠是否已消除。

---

## dev-124（测124，未发布）— API 面板落点改读大胶囊实测底边 + 常驻跟随
- 真机反馈：API 路径下大胶囊和小胶囊一直重叠（18:32 截图：音乐大胶囊 + 消息大胶囊 + `微信 [50条]` 小胶囊三层压在一起，设置页「黑色控制面板」被盖住）。
- **根因方向**：API 面板的落点 `hostPanelY()` 一直靠 `DockBus.bigPanelHeightDp` + `DockBus.bigPanelBottomPx` 两个「事件时记下的旧值」估算。这两个值是两扇 `MediaIslandView`（岛本体 + 大胶囊面板）共写的全局量：岛本体 `hide()` 会无条件清零、大胶囊改高/让位/拆窗后也不会立刻回写，面板照旧值落位就会压上去。dp 估算的胶囊顶本身也和窗口真实 y 差十几 dp。
- **落点改用实测底边**：`DockBus` 新增 `liveBigBottomPx`（进程内所有 `MediaIslandView` 在 init 时登记，取各自 `visibleBottomPx()` 的最大值），`hostPanelY()` 取 `max(dp 估算, bigPanelBottomPx + 8dp, 实测底边 + 8dp)`。
- **跟随窗口由 32 拍改常驻**：`scheduleRowPanelGeometry` 原来只盯 32×120ms≈3.8s 就收工，之后大胶囊再长高（新消息、音乐行加入）面板不再跟随。现在面板在屏期间一直盯：前 32 拍 120ms 密跟，之后 200ms 长盯，只有落点真的变了才动窗；`hideApiPanel` 显式取消。
- 新增 `GEOM 小面板` 诊断：每次落点变化记 `顶=… 大胶囊高=… 记录底=… 实测底=…`，用于核对到底哪个来源在生效。
- 待真机确认：① 消息大胶囊 + 音乐行同时在场时，`微信 [50条]` 小胶囊是否稳定落在大胶囊下方 8dp，不再压叠；② 面板开着时来新消息（大胶囊长高），小胶囊是否跟着往下让，而不是被盖住；③ 大胶囊收起后小胶囊是否回抬到原位；④ 诊断里 `实测底` 是否非 0 且和 `记录底` 一致。

---

## dev-123（测123，未发布）— API 面板动画对齐注入版（双 alpha / 整组重播 / 上滑收起）
- 真机反馈：注入的小胶囊动画都对，API 面板（一行一窗）动画全不对。查下来是三处结构性偏差，不是曲线参数问题。
- **双 alpha（α²）**：`enterIn/exitRight/fadeUpOut/springBack/手势` 每帧同时写 `lp.alpha` 和 `container.alpha`，合成时相乘 —— 曲线 0.25 的位置屏上只有 0.06。现在窗口 alpha 恒 1，透明度只走容器；`baseAlpha` 也改读容器。这是「入场像闪一下」「淡出忽然没」的直接原因。
- **每次刷新重播整组入场**：`rebuild()` 原来无条件摘掉全部窗再挂回来，来一条新消息整个面板就重播一遍 90ms 领跑 + 70ms 错峰。改成按 key 原地对账：同 key 只换内容/回调、窗不重挂，位置走补位动画；新 key 单行左入（在屏时 lead=0）；消失的 key 单行右出。新增 `rebind()`、`removeWindow()`，`RowItem.row` 取用改走 `win.row`。
- **上滑收起只淡一行**：原来只有被按的那扇窗 fadeUp，其他行还亮着就集体右出。改成 `fadeAllUpThen{}` 整组一起上浮 28dp 淡出，出完再收，和注入版 `fadePanelUp` 同一条。
- 收起尾帧：摘窗延时由固定 420ms 改为按行数算（`base + (n-1)*70 + 230 + 120`），第 4 行以后不再被半路掐断。
- `forceHostPanel` 关回 false：小面板走注入还是公开 API，重新由「小胶囊走公开 API」开关决定，方便两条路径来回对比。
- 待真机确认：① API 面板入场是否和注入版同样「先暗后亮、逐行错峰」而不是闪一下；② 面板开着时来新消息，是否只多一行、上面的行平滑下移；③ 上滑时是否整组一起上浮淡出；④ 横滑删除后其余行补位是否平滑；⑤ 5 行以上收起时最后一行是否完整飞出。

## dev-122（测122，未发布）— 胶囊小字加深 + 面板模糊半径封顶
- 真机反馈：胶囊副标题（"安装成功""[44条]…"）现在几乎和背景同色，看不清。原因不是文字被糊，而是副标题一直是 60% 白、标题纯白：底色一浅（薄着色 + 浅壁纸），白字的对比度就掉到看不出。
- `GlassStyle.subTextColor`：60% 白 → **92%+ 不透明**（深底 #F0FFFFFF、浅底 #F2101214）；标题浅底用 #FF101014，不再靠 42% 白撑。
- `GlassStyle.applyTextContrast`：描影按底色反色（深底黑影 0x70、浅底白影 0x66），模糊 1.5dp→1.8dp，把字的边缘从玻璃里拎出来；对全部玻璃行生效（小面板、大胶囊、音乐行同口径）。
- `RowBlurRegions`：新增 `PANEL_RADIUS_MAX_DP=10`，面板半径 = min(全局×0.62, 10dp)。当前全局滑杆拉到 44dp，面板行只有 58dp 高，不封顶就只剩一团平均色，文字和胶囊形状全没了。
- 待真机确认：① 副标题是否一眼可读（尤其粉色/浅色壁纸下）；② 描影会不会太重、显脏；③ 面板模糊是否比 44dp 时更有层次（预期约 10dp）；④ 大胶囊小字有没有被连带改得过实。

## dev-121（测121，未发布）— 注入面板调材质：面板独立半径 + 薄着色 + 承载诊断
- 真机结论先记一笔：18:00 那帧 `宿主小面板已画出（SystemUI 进程）`、`逐行区域（3 行）已下发 3 区（成功）`、模糊内容是当前微博正文而非陈旧快照 → 注入侧逐行实时模糊确认可用。
- 像素复核（1080 宽实测）：行 1 底边 474、行 2 顶边 490，间距正好 6dp；区域矩形与胶囊逐像素对齐，**没有**「区域比胶囊大一圈」的问题，上一轮按肉眼判断的溢糊结论作废。
- `RowBlurRegions`：`applyOn` 增加 `radiusScale`；新增 `PANEL_RADIUS_SCALE=0.62`（全局 8dp → 面板 5dp 左右）。半径是逐区第一个 float，面板可单独调，不动全局设置；返回值补「半径/行高/前三区矩形」，直接落在诊断「宿主建窗实测」。
- `GlassStyle`：新增 `panelLiveTint`（在 liveTint 基础上 alpha×0.72），小面板真模糊层比大胶囊更薄，底图透出来；`describe()` 那句误导性的「窗模糊未接通，按行快照兜底」改成标明宿主面板另走逐行区域。
- `InboxPanelView`：真模糊判定拆项落进 `blurWhy`，新增 `realBlurState()` 供宿主回传；真模糊分支改用 `panelLiveTint`。
- `HostInboxPanel.pushRowRegions`：三处下发统一走面板半径系数，回传串里带上 `面板真模糊=…（磨砂/跨窗/探针）`。
- 待真机确认：① 胶囊底下文字是否从「一团灰」回到能看出笔画走向的磨砂；② 与顶部大胶囊的玻璃浓度是否终于一致；③ 诊断「宿主建窗实测」是否出现 `已下发 N 区 … 半径=5.0dp 高=… 区=[l,t,r,b]`；④ 若仍偏糊，`PANEL_RADIUS_SCALE` 往下调（0.5/0.45），偏清则回调 0.7。

## dev-120（测120，未发布）— 小面板临时强制回 SystemUI 注入路径，验实时逐行模糊
- 背景：路线A/B 底图都是 TTL 30s 快照，非实时；大音乐胶囊走系统真模糊拿不到像素。回注入侧验证 SystemUI 进程逐行 `setBlurRegions`（SF 实时算模糊）这条链还通不通。
- 改动：`IslandOverlayService` 加 `forceHostPanel=true` 临时常量与 `useApiPanel()`；四处路由（开花 / 撤回保护期 / 宿主删除撤回 / 清空撤回）从 `rowPanelApi` 开关改为先判强制宿主，宿主不可用时仍按原链回退本地 `InboxPanelView`。公开 API 行窗代码原样保留，未删。
- 链路：App 广播 `PANEL_SHOW` → `DynamicIslandHook` 收 → `HostInboxPanel.show` → 宿主进程 `InboxPanelView(systemWindow=true)` → `RowBlurRegions.applyOn` 逐行 10-float 圆角区域下发；宿主不跑 screencap，真模糊未接通时直接纯色板，不注册快照。
- 待真机确认：① 诊断页「宿主画岛」是否为「是」、逐行区域下发结果（`lastResult`/模糊探针）；② 点花后小胶囊是否由 SystemUI 画出，背景滚动时模糊是否实时跟随（对比快照路径 30s 不刷新）；③ 有没有旧注入版的顶部白带 / 底部黑块；④ 手势、动画、行增删补位是否与 API 版一致；⑤ 注意：宿主侧同样没有公开背光像素通道，实时模糊能验，折射弯折仍插不进去。
- 还原：测完把 `forceHostPanel` 改回 `false`，即恢复「小胶囊走公开 API」开关口径。

## dev-119（测119，未发布）— 路线A：逐列 CPU 重映射折射窄条
- 路线B 的分段仿射被 14dp 模糊抹平，真机看不出弯曲；改上逐像素重映射。
- `GlassSnapshot`：模糊前另存一张同尺寸 `sharp` 副本（已 punchOut 抹自身），折射取样用未糊底图，模糊结果仍走原 `bitmap`。
- `GlassPillDrawable`：按胶囊屏幕矩形在快照坐标系裁条带；逐列套 Demo 同一套 `traceRay`（n=1.45）算源列，水平双线性采样、竖直直通；重映射完再按设置模糊半径给窄条轻糊一遍，保住磨砂观感。窄条位图按「快照身份 + 条带几何」缓存，只在变化时重建，不在 60fps 搬像素。
- 兜底：条带宽/高不足 2px 或 sharp 缺失时，退回整张快照仿射取样；纯色兜底分支不动。
- 待真机确认：① 胶囊底下的文字/色块有没有被逐列拉伸的透镜感（中心鼓、边缘收）；② 条带重映射后有没有错位、鬼影或竖缝；③ 性能：面板在屏滑动/入场时有没有掉帧；④ 强度调 `refrN`（1.45→1.6 加大）。

## dev-118（测118，未发布）— 路线B：分段透镜近似柱面折射
- 需求：按附件「半圆玻璃棒」演示，把折射感搬进胶囊玻璃；先做成本最低的分段仿射近似（路线B），逐像素 CPU 重映射（路线A）留待这版观感不够时再上。
- 做法：快照磨砂分支把胶囊宽切成 12 条竖片，先沿圆角裁切；每片按 Demo 同一套 `traceRay`（n=1.45）算源列位置与数值导数，矩阵单独平移 + 水平缩放，竖直方向不动；片间用同一快照 shader，只换 localMatrix。
- 参数：`sliceCount=12`、`refrN=1.45`、基准 `lensZoom=1.045` 保留；片内缩放夹在 0.85–1.25，避免边缘拉爆。
- 说明：BitmapShader 只支持仿射矩阵，非线性逐列弯曲靠分段拟合；快照本身已模糊，只能看到色块轻微鼓胀，清晰文字拉伸要路线A + 未模糊窄快照。
- 待真机确认：① 中间鼓、边缘收的透镜感是否可见；② 12 片之间有没有拼缝/硬边；③ 折射方向（当前水平拉伸）要不要改成竖直；④ 强度偏大/偏小（调 `refrN` 与 `lensZoom`）。

## dev-117（测117，未发布）— 胶囊玻璃加轻微折射观感
- 需求：胶囊底下的颜色/文字能带一点玻璃折射效果。
- 快照磨砂分支：取样矩阵以胶囊中心为轴做 1.045 倍透镜放大，底下的颜色/文字像被弧面玻璃拢住放大，边缘内容自然往中间收；纯色兜底分支不动。
- 文字：标题/副标题各加一层很淡的投影（1.5dp 模糊、1dp 下移，55% 黑），文字浮在玻璃面上而不是印在底色上。
- 说明：真实逐像素光线弯折在 App 进程做不到（隐藏 API 反射被拦、RenderNode 背光效本机不可用），这版是透镜放大 + 边缘反光的近似观感；强度要再大/再小都只调 `lensZoom` 一个数。
- 待真机确认：① 底下颜色/文字有没有被轻微放大的玻璃感；② 文字投影是否过深；③ 快照不可用（纯色兜底）时观感是否正常。

## dev-116（测116，未发布）— 修上下划不跟手、上下跳动
- 真机反馈：上划/下划不跟手，窗口上下跳动。
- 根因：点花后 `scheduleRowPanelGeometry` 要连跑 32 次 ×120ms 的让位补位，`onMediaLayoutChanged` 也会调 `reposition(animated=true)`；手指按下期间这些补位动画仍在写 `lp.y`，跟手位移每帧被动画拽回基准位，两条写位链路互相打架，观感就是上下跳。
- 改法：对齐旧面板 `touchActive` 守卫——DOWN 记 `touchActive=true` 并记下被按的行；期间 `reposition/layoutRows` 直接跳过，`offsetRows` 不再二次覆盖被按的那行；MOVE 前先 cancel 掉还在跑的补位/让位动画；DOWN 时把 `restY` 对齐到当前窗位，整组联动基准不跑偏。UP/CANCEL 解除守卫，松手后再按最新让位目标补一次位。
- 待真机确认：① 上划/下划窗位紧贴手指、不再回弹跳动；② 松手未过线平滑归位；③ 整组联动行跟随拖动；④ 松手后各槽位对齐大胶囊底边。

## dev-115（测115，未发布）— 把注入小胶囊的手势/动画/效果逐项映射到 API 行窗
- 对照旧 `InboxPanelView.attachPillGestures`（注入面板）补齐 API 行窗此前缺的效果，不再只对齐独立消息窗 `CapsuleRowWindow`。
- 入场级联：每行从「自身宽度 + 16dp」屏外左切进来，晚 90ms 大胶囊先行、每行错峰 70ms，alpha 走 0→0.12→0.72→1 统一曲线（`rowEnter` 口径）。
- 退场级联：收起时大胶囊在上则晚 70ms，每行错峰 70ms 右出；右出 alpha 接手指松开时的当前值，走 1→0.7→0.16→0 的 bullet-out 曲线，不再线性淡出。
- 下划清空：下划 72dp 阈值，到位震动 + 锁定窗顶；划回 0.8 阈值内解除锁定；松手过线出派发再触发清空。长按 480ms 同样一键清空；长按触发后 UP 不再重复当点击/划走处理。
- 下划衰减：旧面板下划透明度 `1 - f*0.35`（越接近清空阈值越淡），API 行窗同步；上滑过线先上浮 28dp + 淡出（`fadePanelUp` 同曲线）再收起，不再一帧消失。
- 手势开关：跟随 `IslandPrefs.mediaSwipe`；关闭时仍可点按，不跟手拖拽。
- 计时同步：DOWN/UP 经 `IslandBridge.capsuleTimer` 通知宿主消息胶囊暂停/重数，UP 带上 `deadlineFor` 同一截止时间；按住期间整组倒计时暂停，松手从零重数。
- 补位：横滑删除后剩余行按 Y_SHIFT_MS 平滑上移补位（旧 `reflowRows` 等效观感）。
- 待真机确认：① 入场逐行左切、退场逐行右出的错峰节奏；② 下划变淡 + 72dp 震动清空；③ 长按清空；④ 上滑上浮淡出；⑤ 横滑过线从当前位置飞出；⑥ 关闭滑动开关后只剩点按。

## dev-114（测114，未发布）— API 行窗手势/动画对齐旧胶囊口径
- 测113 反馈：手势动画都没效果。原因是 `RowWindow` 自写的轻量触摸只记 down/move/up、12dp 阈值，没有接旧独立窗的统一手势状态机，也没有跟手衰减、回弹和右出动画。
- 接入 `BigCapsuleGesture`：DOWN 记录基准窗位与透明度，MOVE 越过 slop 后定死横/竖方向；上滑门槛 44dp、横滑门槛 96dp，分别走 `CapsuleSwipe.upDismissPx/horizontalDismissPx`。
- 跟手映射对齐旧版：横滑 `lp.x` 跟手 + `horizontalAlpha`（160dp 参照，最多淡一半）；上滑 `lp.y` 跟手 + `upAlpha`（110dp 参照，淡到 0.1）；下划 0.7 阻尼并 `DockBus.panelGroupDrag` 联动整组，松手 `panelGroupRelease` 回弹归位。
- 未过阈值：140ms `SPRING_BACK_MS` 回弹到基准位置、透明度补回 1；横滑过阈值从手指带到的位置继续右出（`EXIT_MS`，透明度接当前值走到 0）；上滑过阈值收起整组；点按在出派发后再触发，避免补发 CANCEL。
- 按住任意一行暂停整组倒计时（`CapsuleCountdown.touchDown/touchUp`），松手从零重数；手指未离开时先透明留窗，UP/CANCEL 后再真拆窗。
- 待真机确认：① 横滑跟手变淡、过线飞出；② 上滑跟手淡出、过线收起；③ 没过线回弹归位；④ 点按进层、下划整组联动；⑤ 链路里 TOUCH/SWIPE/TAP 事件是否成对出现。

## dev-113（测113，未发布）— 修「小胶囊闪一下」：行窗建好又被自己拆掉
- 测112 诊断给出决定性一行：`挂窗后 row=880x159 loc=(0,0) vis=false`。宽高已经量出来，但窗口已经不在屏上——说明这一帧里窗被挂上又被摘掉。
- 根因：`showApps/showContacts` 在 `map { buildItem(...) }` 阶段就 `addView`（旧版是 `Dialog.show()`），紧接着 `rebuild()` 无条件 `dismiss()` 掉刚进 `items` 的所有行窗。同一帧「挂上→拆掉」，真机就是闪一下；旧 Dialog 版连一帧都画不出来，所以表现为完全看不见。
- 改法：拆成两段——`RowSpec` 只描述行内容与回调（此时不建窗），`rebuild()` 先摘旧窗、再逐行挂新窗。行窗改为「全屏宽容器 + 行居中」后仍保留。
- 诊断精简：每次重建只回报首行 `挂窗后 row=… loc=… vis=… a=… win=…`，`vis=true / loc.y≈topY` 才算真进屏。
- 材质恢复成 `GlassStyle.applyPillBackground` 行级玻璃（快照未就绪时自动纯色兜底），不再强制不透明深灰。
- 待真机确认：① 小胶囊能稳定停留到计时结束；② 点应用进行、横滑删除、上滑收起；③ 诊断里 `挂窗后` 是否 `vis=true`。

## dev-112（测112，未发布）— WM 行窗套全屏容器 + 纯色兜底 + 挂窗几何诊断
- 测111 真机反馈“小胶囊闪了一下”：链路 `WM n=3 topY=706`，说明 `addView` 成功、计时也在走，但首帧后行内容没稳住。
- 改法：每行不再把裸 `LinearLayout` 直接挂 WM；外层套 `FrameLayout` 全屏宽容器，行子 View 居中，对齐旧 `InboxPanelView` 的 WM 挂窗口径（旧宿主面板也是容器整扇挂、行在容器里居中）。
- 测112 暂时绕开 `GlassPillDrawable` 快照材质，行背景先压一块不透明深灰圆角纯色 + 细描边；这样可以区分到底是“窗/几何挂不住”还是“快照玻璃把行画没”。
- 补挂窗后诊断：`挂窗后 row=宽x高 loc=(x,y) vis=… a=… lp=宽x高@x,y`；若 `addView` 被拒仍记失败原因。
- 补 `layoutInDisplayCutoutMode=ALWAYS`，避免挖孔/边距把行窗裁掉。
- 待真机确认：① 三行深色胶囊是否稳定可见；② 诊断里 row 宽高是否为 880x159、loc.y 是否≈706；③ 若仍只闪一下，把“挂窗后”那行发我。

## dev-111（测111，未发布）— API 行窗改 WindowManager 直挂，绕开 Dialog
- 测110 链路里 `topY` 已经能从 134 变到 348/530，说明几何重排生效，但行窗仍不出图；换 Application Context 也没解决。判断问题在 Dialog 承载本身：Flyme 上 `Dialog.show()` 成功、能记录参数，但独立行窗整扇不渲染。
- 改法：`AppRowPanel` 不再复用 `CapsuleRowWindow`（Dialog 路），内部新增 `RowWindow`，直接 `WindowManager.addView(row, LayoutParams)` 一行一窗；参数口径对齐旧宿主 WM 悬浮窗：`TYPE_APPLICATION_OVERLAY`、`NOT_FOCUSABLE | LAYOUT_IN_SCREEN | LAYOUT_NO_LIMITS | NOT_TOUCH_MODAL`、`fitInsetsTypes=0`、顶中重力。
- 行背景仍走 `GlassStyle.applyPillBackground` 行快照兜底；点按、上滑收起、横滑删除、整组纵向拖动、逐行右出退场、补位动画都在 `RowWindow` 内重接。
- 诊断从 `API 小面板行窗` 改成 `WM n=… topY=… w=… 首行=…`；若 `addView` 被拒，会记 `addView 失败 …`。
- 待真机确认：① 点花后 WM 行窗直接可见；② 点击/横滑/上滑手势正常；③ 若 `addView` 失败，把链路里的失败原因发我。

## dev-110（测110，未发布）— 行窗改用 Application Context
- 测109 仍只看到 `API 小面板行窗 n=4 topY=134`，没有可见胶囊。对照发现音乐岛的 `CapsuleRowWindow` 是用 `applicationContext` 建 Dialog，而 API 面板用的是 `IslandOverlayService` 实例上下文；Flyme 上 Service 上下文建出的行窗能 `show()` 成功、`topY` 正常，但整扇窗不出图。
- 改法：`ensureRowPanel()` 改用 `applicationContext ?: this` 创建 `AppRowPanel`，行窗的 Dialog 与音乐岛同源。
- 保留测108 的行快照兜底（不强制窗级模糊）和测109 的入场期重排。
- 待真机确认：① 点花后能看到小胶囊；② 行窗位置在音乐岛下方；③ 若仍空白，下一步直接改为 `WindowManager.addView` 承载，绕开 Dialog。

## dev-109（测109，未发布）— 大胶囊入场抑制期也重排 API 面板
- 时间链路：点花后 `API 行窗 topY=134`，紧接着 `HEIGHT 大胶囊面板 目标=58dp`。大胶囊入场时 `DockBus.holdPanelYield=true`，旧逻辑把面板自身的重新落位也一起挡掉；等大胶囊落位后又没有新的回调，面板就一直停在 134px（正好在大胶囊下半截），直到 5 秒计时一起收。
- 改法：`DockBus.onMediaLayoutChanged` 里只要 API 面板在屏，就先按 `hostPanelY()` 重排 + 重启几何对齐，不再受 `holdPanelYield` 影响；`placeCapsuleBelowPanel()` 仍只在非抑制期执行，避免把消息胶囊提前顶下去。
- 对齐窗口从 12 次延长到 32 次（80ms 起 / 120ms 间隔，约 3.9 秒），覆盖“点花后音乐岛 1.5~2 秒才展开”的真实时序。
- 待真机确认：① 音乐岛展开后小胶囊能滑到它下面；② 不再出现 topY 停在大胶囊内部、5 秒空白。

## dev-108（测108，未发布）— API 行窗材质退回行快照，先保证可见
- 测107 链路已确认窗建出来了：`API 小面板行窗 n=3 topY=134 w=880 首行=134`，但屏上仍空白。判断是强制走 `Window#setBackgroundBlurRadius` 后，这台 Flyme 没把独立 Dialog 窗的真模糊画出来，窗底变透明；行内又是白字，在浅色页面上看起来就是“什么都没有”。
- 改法：`AppRowPanel.windowBlurUsable()` 先固定 false，行窗改走和音乐岛同一套行快照/纯色兜底（`GlassStyle.applyPillBackground` + `windowPill(blurBacked=false)`），不再让窗底空着。窗承载仍是 App 进程一行一窗，没有退回注入。
- 保留测107 的连续几何对齐（80ms 起 12 次），避免被大胶囊盖住。
- 待真机确认：① 点花后能看到 3 行小胶囊；② 行底色/文字和音乐岛一致；③ 确认可见后再单独验证窗级模糊是否值得打开。

## dev-107（测107，未发布）— 修 API 小面板被大胶囊盖住 / 淡入停在透明
- 真机：点花后面板计时在走（链路有 `API 小面板 收起（计时）`），屏上却没有任何小胶囊。日志显示面板先按大胶囊展开前的高度落位，紧接着音乐岛在 41.443 展开、41.447 高度变 58dp，把面板整块盖住；5 秒后两者一起收，看起来就是“没弹”。
- 修法一：`AppRowPanel` 去掉逐窗 alpha 淡入。每行是独立窗，逐扇窗 alpha 动画在重建/让位时容易留在 0；改为直接 `alpha=1` 亮相，退场仍走逐行右出。
- 修法二：新增 `scheduleRowPanelGeometry()`，像宿主版一样在面板出现后 80ms 起、每 120ms 连续对齐 12 次，按 `hostPanelY()` 把行窗滑到大胶囊底边 + 8dp；大胶囊后续高度变化也会重启这串对齐。
- 新增诊断：`API 小面板行窗 n=… topY=… w=… 首行=…`，下次可直接看到行窗实际落点。
- 待真机确认：① 点花后小胶囊能出现在音乐岛下方；② 音乐岛收起后面板能上移；③ 面板不再出现“计时在走但屏上空白”。

## dev-106（测106，未发布）— 小胶囊改走公开 API：一行一窗
- 目标：把收纳面板从 SystemUI 注入（`HostInboxPanel` + 隐藏 `setBlurRegions`）迁到 App 进程公开接口，每行一扇 `Dialog` 窗，窗背景用 `Window#setBackgroundBlurRadius`。注入路径保留，设置里可切回对照。
- 新增 `AppRowPanel`：按应用层/联系人层建最多 8 行，每行一枚 `CapsuleRowWindow`；行高 58dp、行间 6dp 真缝，窗口圆角 29dp，颜色/浓度/明度继续吃 `GlassStyle`。行内容、图标、头像、计数、点击/横滑删除全部在 App 侧完成。
- `CapsuleRowWindow.show()` 增加 `useWindowBlur` 参数：小面板显式传 `true`，不再依赖大胶囊先 attach 把 `GlassStyle.nativeBlur` 置真；建窗前后各设一次模糊半径。`refreshBackground()` 同步按这个标记选窗口玻璃/行快照。
- 服务接线：新增 `rowPanel` 与 `KEY_ROW_API`（默认开）。开花时若开关开且队列非空，直接 `showAppLayerApi()`；点应用行进入 `showContactLayerApi()`；右滑删除、清空、撤回恢复、新消息让位、整组拖动、`ACTION_CONFIG` 刷材质、`onDestroy` 都已接。关掉开关仍走原宿主注入/本地面板。
- 让位：`AppRowPanel.bottomPx()` 参与 `placeCapsuleBelowPanel()`；大胶囊高度变化时 API 面板按 `hostPanelY()` 重排。整组拖动由 `DockBus.panelGroupDrag/Release` 驱动，所有行跟手，松手回位。
- 已知取舍：撤回胶囊仍由旧 `InboxPanelView` 本地小窗画，删除一行后先收 API 面板再出撤回；API 面板暂未接整组上滑清空与碎纸动画。
- 待真机确认：① 小面板每行独立磨砂、行间不糊成整板；② 点应用/联系人能进对应层，右滑删除与清空正常；③ 面板开着来新消息能跟着大胶囊让位；④ 设置里关掉「小胶囊走公开 API」能回到注入版。

## dev-105（测105，未发布）— 彩色底色压深 + 浓度/明度拆分
- 分析结论：透明感看的是「α 后的合成色和背景差多少」。初始 `#141416` 与深壁纸差小，42% 也像玻璃；彩色 `#F2B705` 在 85%~95% 时合成 (218,167,7)，就是漆。旧代码彩色 alpha 跟亮度滑杆走、最暗端 242（95%），无真模糊时兜底还写死 `0xF2`，两条路都会把彩色做成实心。
- 改法一：七色换深色版（红 `#9E2B27`、黄 `#B38600`、蓝 `#1B5E93`、绿 `#2E7D32`、紫 `#6A3FA0`、白 `#E8E8E4`），保留色相、压掉明度；彩色 alpha 统一由浓度算，范围 25%~60%，不再能到 95%；所有 `0xF2` 纯色兜底改 `GlassStyle.solidTint()`，跟浓度一致。初始档仍固定 0x6B/0x5C，不受影响。
- 改法二：新增「底色浓度」滑杆，只控制 alpha；原「胶囊亮度」改名「底色明度」，只调 HSV 的 V（0.6x~1.4x），不再兼职透明度。宿主新增 `EXTRA_GLASS_DENSITY`，`applyHostConfig` 多收 `density`，大小胶囊同口径。
- 待真机确认：① 彩色底透出壁纸、不再实心；② 浓度 25%/60% 两端差异明显；③ 明度调深/调浅不改变透明度；④ 初始档与之前一致。

## dev-104（测104，未发布）— 底色加「初始」档，回到最早那版透明度
- 真机：红黄蓝绿紫这些彩色底一选上就发实，透明感不如最早那版深色玻璃。原因是彩色只换了 RGB，alpha 仍由亮度滑杆算，彩色在深壁纸上很容易糊成一块实色板。
- 色板最前面加「初始」：RGB 用默认 `#141416`，透明度固定回最早的两个常量——快照层 0x6B（42%）、真模糊层 0x5C（36%），不再跟亮度滑杆走；选其它颜色时自动清掉这个标记。初始圆点也画成半透明，不再用 0xF2 冒充实色。
- 宿主进程读不到 prefs：新增 `EXTRA_GLASS_TINT_ORIGINAL` 随 CONFIG 下发，`applyHostConfig` 多收一个 `tintOriginal`，大小胶囊共用。
- 八档色板在 360dp 上放不下，外层套了横向滚动，圆点缩到 28dp。
- 待真机确认：① 选「初始」后底色恢复成半透明深玻璃；② 大小胶囊透明度一致；③ 色板能横滑到最后一档「白」。

## dev-103（测103，未发布）— 小面板拖动/让位时的磨砂拖影
- 真机：小胶囊拖动、整组下移、补位时，前景在走、背后那块磨砂像被拖着一起跑，留一道影子。逐行模糊区域是贴在 SurfaceControl 上的独立图层，窗顶一变它和前景会差帧；行在窗内横移时更明显，区域完全跟不上行。
- `InboxPanelView` 新增「移动态」：只要窗顶 `p.y` 变化（拖动、回弹、让位、补位、整组拖动都会走 `relayout()`），先 `RowBlurRegions.clearOn()` 把磨砂区域撤掉，停稳 120ms 后再由 `regionWatcher` 按最终位置重下；行横滑/飞出/回弹时同样清区域，动画期间 `rowsMoving()` 为 true，宿主的下发循环和布局监听都跳过，等动画结束再加回来。
- 效果取舍：移动那 100~200ms 面板是纯色着色（不叠磨砂），停稳才恢复，换掉原来「磨砂层被拖着走」的残影。
- 待真机确认：① 上下拖动小面板时没有磨砂影子拖着；② 右滑删除一行时，模糊不跟着行飞；③ 让位/补位停稳后磨砂正常回来。

## dev-102（测102，未发布）— 注入小面板跟随大胶囊让位/补位
- 真机：小面板开着时来新消息，大胶囊压在面板上；大胶囊收起后，面板也不上移。根因是宿主 `HostInboxPanel.resolveY()` 依赖的 `BigCapsulePanelHost` 只存在于 App 进程，SystemUI 里 peek 恒 null；App 只在面板 show 后对齐 1.6 秒，之后大胶囊高度怎么变都不再推。
- App 侧：`DockBus.onMediaLayoutChanged` 里新增 `syncHostPanelGeometry()`——大胶囊出现、长高、拆窗、整块收起（`hide()` 清零 DockBus 高度后也会回调）时，按 `hostPanelY()` 重新算落点并经 `ACTION_PANEL_GEOM` 推给宿主；按上次 y/宽去重，避免重复广播。
- 宿主侧：`InboxPanelView.applyHostGeometry()` 增加 190ms 平滑移动（Decelerate），面板跟着大胶囊入场/收起滑过去，不再硬跳一格。
- 待真机确认：① 面板开着时新消息大胶囊出现，面板下滑让位且不重叠；② 大胶囊收起后，面板自动上移补位；③ 连续两条消息、行数变化时位置跟得上。

## dev-101（测101，未发布）— 注入小面板应用行白字 + 音乐键白笔画
- 真机（12:06，黄底）逐行看：联系人行「星雪天空」字已经深了，但应用行「微信 / 微信·分身 / 软件包安装程序」还是白字。原因在 `fillAppRow`/`fillContactRow`：先 `applyPillBackground()` 再 `addView` 文字，对比度遍历发生在加文字之前，一个 TextView 都找不到；后续也没有再刷。两个填充函数末尾各补一次 `GlassStyle.applyTextContrast(row)`，原地更新路径同样覆盖。
- 音乐行三个控制键仍是白笔画：`MediaIconButton` 原来靠构建后 `setInk()` 刷一次，按钮晚于刷新加入就漏。改成 `onDraw` 每帧按 `GlassStyle.light(context)` 取墨色，浅底深笔画、深底白笔画，不再依赖刷新时序；`FlowerView` 频谱柱同样改为绘制时判断浅底。
- 待真机确认：黄/白底上，注入小面板的应用行标题、副标题、×N 全部深色，音乐行控制键深色。

## dev-100（测100，未发布）— 音乐行浅底配色没生效：刷新顺序错了
- 真机（12:01，黄底）：消息行字已经是深的，音乐行「第1155章…/闫不二」、三个控制键、频谱柱还是白的。查下来配色逻辑没错，是 `MediaIslandView` 构建音乐行时 `refreshRowMaterials()` 调得太早：`titleScroll/subScroll/buttonRow/flower` 都是构建末尾才赋值的字段，第一次刷新时全为 null，深色分支被空安全跳过；只有之后再来一次 `ACTION_CONFIG` 才会补上。用户先选底、后弹胶囊，就永远等不到那次补刷。
- 修法：把 `refreshRowMaterials()` 从构建中段挪到所有字段赋值之后（`docked = false` 之后），首帧就按当前底色把 ScrollingText、控制键墨迹、频谱柱一次刷对。
- 待真机确认：黄/白底上，音乐行标题、副标题、上一首/暂停/下一首、频谱柱全部转深色且清晰。

## dev-99（测99，未发布）— 白底下的文字/图标对比度
- 真机（11:43，白色底）：文字只有消息行走 `GlassStyle.applyTextContrast` 变黑，音乐行标题/副标题还是白的，压在白胶囊上基本看不见。原因：音乐行这两行是 `ScrollingText` 自绘（`textColorInt`），不是 TextView，遍历 TextView 的对比度逻辑根本碰不到它们。`MediaIslandView.refreshRowMaterials()` 里单独给 `titleScroll/subScroll` 设 `GlassStyle.textColor/subTextColor` 并重绘。
- 同一行里还有自绘元素：上一首/播放/下一首是 `MediaIconButton`（白笔画 + `#14FFFFFF` 圆底）、右侧花里的频谱柱是固定银白渐变，白底上同样消失。`MediaIconButton` 加 `setInk()`，`FlowerView` 加 `setBarsDark()`，刷新材质时按 `GlassStyle.light()` 一并切成深色。
- 注意：大胶囊不在 SystemUI 里，是 App 进程自己的悬浮窗（`CapsuleRowWindow`），模糊走公开的 `Window#setBackgroundBlurRadius`；只有小面板宿主是注入 SystemUI 用 `setBlurRegions`。所以这轮改的是 App 侧 `MediaIslandView`/`FlowerView`，与宿主无关。
- 待真机确认：白/黄底上音乐行的歌名、副标题、三个控制键、频谱柱都清晰可读。

## dev-98（测98，未发布）— 面板拖影、让位、删后补位
- 「小胶囊右出有模糊拖影」：逐行模糊区域挂在 SurfaceControl 上，行是 View 自己右出的，区域不会跟着飞。`InboxPanelView` 新增 `onExitStart` 回调，`hide()` 在起动画之前先调它；宿主把它接到 `RowBlurRegions.clearOn(contentRoot())`，行一起飞就先清区域，不再留一块糊在原地。
- 「面板不给新消息大胶囊让位」：App 进程看不到 SystemUI 里的大胶囊，`DockBus.bigPanelHeightDp` 在宿主模式下常年是 0，`hostPanelY()` 只能按「大胶囊高度 0」算，面板就贴在胶囊顶。改为宿主自己算：`MediaIslandView.visibleBottomPx()`（窗 y + 整块 stack 高度），`HostInboxPanel.resolveY()` 优先用它 + 8dp，App 传来的 y 只当兜底；`updateGeometry` 每次也走同一口径。
- 「右划删掉一行后不补位」：宿主原来只发 `del_app/del_contact`，要等 App 回推才重排，中间那格空着。现在 `HostInboxPanel` 里抽了 `bindApps/bindContacts`，删除回调先本地过滤再 `showApps/showContacts`，靠既有的 `updateAppRowsInPlace + reflowRows` 立即上滑补位，App 那边的真实删除随后到达时数据一致、不会再跳。
- 待真机确认：① 面板收起时没有糊影残留；② 新消息大胶囊出现后，面板整块下移让位；③ 右划删一行，下面几行立刻补上来。

## dev-97（测97，未发布）— 白条/黑块回退 + 第五行漏糊
- 测96 真机：颜色终于一致，但 Dialog 自带的 decor 底把「顶上一条白带 + 底部一块黑」带回来了（宿主里 Dialog 的 theme 底盖不住）。撤回改法：宿主面板仍用 `wm.addView` 建窗（无 decor、无主题底），逐行区域改走新增的 `RowBlurRegions.applyOn(rootView, rows)` / `clearOn(rootView)`——区域只需要这一层的 ViewRootImpl 和坐标系，从内容根 View 反查即可，不必依赖 `windowOf()`。App 本地面板继续用 Dialog（`setBackgroundBlurRadius` 需要真 Window）。
- 「第五个胶囊有一小部分透明」：区域只在 show 后 60/240/480ms 校准，面板开着时再来新消息会在 480ms 之后才多出第 5 行，这一行没有机会补下发。校准窗口拉长到 3 秒（25 次 ×120ms），按下发结果去重，行数/位置一变就补，第 5 行不再漏。
- 待真机确认：① 白带和黑块消失；② 面板 5 行时最后一行也整块糊住，不出现半透明缺口。

## dev-96（测96，未发布）— 小面板没有背景模糊：宿主建窗方式把区域通道掐了
- 真机（11:07，紫色底）对比：同一张桌面，新消息大胶囊后面的图标/文字是糊的，小面板后面「TapTap / 微博 / 闲鱼 / 相机」原样清清楚楚，只蒙了一层紫——小面板根本没糊，只是半透明着色。
- 根因：dev-88 把宿主面板从 Dialog 改成 `wm.addView` 建窗。`RowBlurRegions.apply(window, rows)` 的第一步是 `p.windowOf()`，而 `windowOf()` 返回的是 `dialog?.window` —— WM 路径下 dialog 为 null，区域每次都被判成「无窗（悬浮窗承载）」直接 return。日志里那句「已下发 N 区」是 dev-84 还走 Dialog 时的旧记录，之后一直没再真正下发过。
- 修法：宿主面板回到 Dialog 承载（`plainWindow` 只有撤回胶囊才为真）。窗口底仍是 `ColorDrawable(TRANSPARENT)`、不挂 blockOutline、不设 `setBackgroundBlurRadius`，所以不会再出现 dev-87 那块「没有内容的浅色板」；`windowOf()` 重新拿得到 Window，逐行 `setBlurRegions` 才能落到 SurfaceControl 上。
- 待真机确认：小面板每行背后应是真模糊（和大胶囊同一档半径/同一套着色），背后的桌面图标文字不能再清楚透出来。

## dev-95（测95，未发布）— 七档纯色 + 小面板换色不生效修复
- 色板换成七档纯色：红 `#E53935`、黄 `#F2B705`、蓝 `#1E88E5`、绿 `#43A047`、紫 `#8E57C7`、黑 `#141416`、白 `#F2F2F0`；alpha 仍由「胶囊亮度」控制。
- 修「只改了大胶囊、小胶囊没变」：底色在画背景时一次性写死进 `GlassPillDrawable`，小面板行建好之后不会再读 prefs。改为着色走 `tintProvider` 回调，每帧取最新 `snapshotTint/liveTint`；`InboxPanelView.refreshMaterials()` 逐行重挂背景；服务端监听 `ACTION_CONFIG`，配置一变就同时刷大胶囊（`BigCapsulePanelHost.peek()`）和在屏小面板。
- 文字对比度按底色亮度自动切：相对亮度 > 0.62（黄、白）用深字 `#141416`，其余用白字；大胶囊、小面板共用 `GlassStyle.applyTextContrast`。
- 纯色兜底（磨砂没接通 / 宿主无真模糊）也跟着 `tintRgb` 走，不再写死近黑。
- 待真机确认：切色后大小胶囊同时变色；黄/白两档字是深色，红/蓝/绿/紫/黑是白字。

## dev-94（测94，未发布）— 胶囊底色可选色相
- 新增 6 档深色色相：近黑 `#0A0A0C`（默认）、蓝黑 `#0A1626`、墨绿 `#08170F`、酒红 `#1B0A12`、紫黑 `#150A20`、石墨 `#15171B`。只换色相，**透明度仍由「胶囊亮度」统一控制**，不新增第二条滑杆。
- 存储 `GlassStyle.KEY_TINT_RGB`；`snapshotTint/liveTint` 的 RGB 改为读它，alpha 仍走亮度映射。宿主进程读不到 App prefs，所以 `updateConfig` 增加 `EXTRA_GLASS_TINT`，宿主 `applyHostConfig(..., tintRgb)` 一并接收，保证 SystemUI 里画的大胶囊同色。
- 兜底纯色也并入：`GlassStyle` 的无模糊纯色板、`InboxPanelView` 的快照/纯色兜底都改成 `F2 alpha | tintRgb`；小面板原先按层区分的蓝黑/红黑不再作为底色，层级差异留给左侧竖条和蓝色/红色描边。
- 设置页「胶囊磨砂」卡片底部加一行「胶囊底色」色板（30dp 圆点 + 名称，选中白圈），点一下写 prefs 并立即 `updateConfig` 下发给宿主。
- 注意：已在屏的 App 侧胶囊不会即时重绘，换色后下一次弹出/展开生效；宿主那边随配置即时生效。

## dev-93（测93，未发布）— 大小胶囊材质口径对齐 + 再压深一档
- 走查结论（此前确实不一致）：大胶囊是**整窗一层** `GlassStyle.windowPill`，着色走 `liveTint/snapshotTint`，跟着「胶囊亮度」滑杆变；小面板是**逐行一枚** `GlassPillDrawable`，着色写死 `#D9…`（真模糊）/`#A6…`（快照），**完全不吃亮度滑杆**——同一个滑杆位置，两套深浅自然对不上。底色色相也不同：大胶囊 `#F20A0A0C`（近黑），小面板 `#F2121A27`（蓝黑）/`#F2221622`（红黑）。
- 对齐项：`InboxPanelView` 的真模糊/快照两条分支都改用 `GlassStyle.liveTint(context)` / `snapshotTint(context)`，与大小胶囊共用同一套亮度换算；圆角（58dp 行高 → 29dp）、行高、模糊半径（滑杆 dp × 密度）原本就一致，不动。
- 仍保留的差异（有意）：小面板描边用分层色（应用蓝 `#405AC8FA` / 联系人红 `#40FF9FB0`），大胶囊用白色淡描边 `#26FFFFFF`；小面板底色纯色兜底仍是蓝黑/红黑（宿主拿不到真模糊时才用）。
- 再压深一档：快照层最暗 220→238、真模糊层 198→230，上限 245→248，最亮 60→66 / 40→44。深色荷花壁纸上「偏暗」端应基本压住花纹。
- 待真机确认：同一亮度档下，大胶囊与张开的小面板深浅是否一致；「偏暗」端在荷花壁纸上是否读得清。

## dev-92（测92，未发布）— 杂乱壁纸上胶囊底色加深、文字读不清
- 真机（暗色荷花壁纸，08:59）：消息胶囊底色太浅，标题/副标题压在杂乱底色上几乎看不清；滑杆已经拖到头仍不够。原来「亮度 0 档」黑着色 alpha 快照层 174/真模糊层 138，最高档 40/26，封顶 220 —— 深色壁纸下这层压不住背景。
- 调深映射：快照层 dark 174→220、light 40→60；真模糊层 dark 138→198、light 26→40；alpha 上限 220→245。小面板真模糊分支着色 `A6…`→`D9…`（217/255）。滑杆范围仍是 0..100，语义不变：左端「偏暗」= 黑底更厚，右端「偏亮」= 黑底更薄。
- 文字不动：标题纯白、副标题 `#99FFFFFF`。
- 待真机确认：在杂乱/深色壁纸上胶囊行底色是否压得住背景、两行字能否一眼读出；若左端仍不够，下一步把纯色兜底层也加深，或给副标题提一档白度。

## dev-91（测91，未发布）— 撤回胶囊看不清：改成纯色小胶囊
- 测90 真机上撤回胶囊终于出来了（截图 08:46，屏幕正中一条），但整条是「一块模糊灰带」：玻璃底走的是快照磨砂，快照截到的正是它自己刚画出来的两行字，糊回去就成了没有内容的色块；窗本身还挂着 `setBackgroundBlurRadius`/blockOutline，外围多一圈光晕。字也停在入场动画的半透明帧上，几乎读不出来。
- 改法（撤回胶囊从此不参与磨砂体系）：① `undoMode` 提前到建行之前置位，`applyPillBackground` 见 `undoMode` 直接给纯色深底 + 描边，不注册快照、不用 `GlassPillDrawable`；② `attach` 见 `undoMode` 不建 Dialog、不算真模糊，直接 WM 透明窗；复用旧窗时先 `setBackgroundBlurRadius(0)` 并换透明窗底；③ 建完窗取消入场动画、根和所有行强制 alpha=1、位移清零；④ 行宽收窄到 `min(面板宽, 240dp)`，不再铺满整条，文案改为「已移除 N 条消息 / 点这里撤回」。
- 待真机确认：撤回胶囊应是一条深色小胶囊，两行白字清晰，屏幕正中，5 秒内可点。

## dev-90（测90，未发布）— 撤回胶囊：面板实例没建过
- 测89 真机链路证明「清空」走到了终点：`CLICK 宿主面板 event=clear` → `CLICK 清空 层=1 清=1 剩=0`，但屏幕上什么都没有。原因很直接：宿主模式下面板一直由 SystemUI 画，App 这边的 `panel` 从来没被创建，`panel?.showUndo(...)` 的空安全判断把整段撤回落掉了 —— 日志里连一条 `GLASS 小面板` 都没有，说明窗口根本没建。
- 修法：清空路径改成「没有就建」——`panel ?: InboxPanelView(this).also { panel = it }` 再 `showUndo`；单行删除早已走 `showHostUndo` 的同类兜底。
- 顺手在 `showUndo` 入口补一条链路记录 `SHOW 撤回胶囊｜条数/层/已有窗/宿主`，下次真机一看就知道是没建窗还是建了没显出来。

## dev-89（测89，未发布）— 面板压住消息胶囊 + 宿主删除没有撤回胶囊
- 「胶囊叠加」：08:21 链路里 `CLICK 花 打开小胶囊面板` 在 `SPLIT 消息行独立窗 y=310` **之前**，宿主面板的 y 是点击那一刻按「大胶囊只有 58dp」算出来的；随后消息行拆窗落到 y=310、高 159，面板顶还在原地，于是第一行面板压在消息胶囊上。修法两条：① `MediaIslandView.syncWindowHeight` 把整块大胶囊（含拆出去的消息窗）的**实际底边**写进 `DockBus.bigPanelBottomPx`，`hostPanelY()` 取 dp 估算与实测底边+8dp 的较大值；② 新增 `ACTION_PANEL_GEOM`：宿主面板画出后 120ms 起、每 150ms 对齐一次共 10 次，y 变了才下发，宿主 `HostInboxPanel.updateGeometry` → `InboxPanelView.applyHostGeometry` 只挪窗不重建（逐行区域是窗内坐标，跟着窗走）。
- 「没有撤回胶囊」：① 宿主面板的 `del_app / del_contact` 只改队列再重推，宿主路径根本没有撤回逻辑；② `clearAllMessages` 末尾无条件调 `afterHostPanelChange()`，空队列时它走 `afterInboxChanged()` → `panel?.hide()`，把刚弹出来的撤回胶囊自己摘掉了。修法：宿主删除/清空都改用 App 侧 `showUndo`（数据仍在 App，宿主不碰），删前按 pkg/user 或会话留快照，撤回走 `IslandInbox.restoreAll` 合并回去；清空路径先 `panelHide` 收宿主面板，绝不再走 `afterInboxChanged` 摘撤回窗；撤回后若宿主在画花，把面板重新推回宿主并强摘本地窗，不留孤窗。
- 新增 `hostPanelActive` 记录「面板此刻谁在画」：显示成功置位，收到隐藏、清空、宿主 ACK 失败、整组计时到点时清位，删除/清空后决定收谁的面板全靠它。
- 待真机确认：① 点花开面板后，面板整块应在消息胶囊下方，不再压第一条；② 面板里下划删一行 / 清空整层，屏幕正中应出现「已清空 N 条消息 · 点这里撤回」，点它能恢复且面板回到宿主。

## dev-88（测88，未发布）— 音乐岛状态/自弹循环 + 面板首条浅色板
- 音乐岛按钮与实际不符：`updateButtonsState` 只认 `STATE_PLAYING`，而番茄畅听这类流式播放常年报 `STATE_BUFFERING`；`isPlayingNow()` 却把 BUFFERING/CONNECTING 算作在播 —— 于是声音在放、按钮挂 ▶，点一下等于又发一次 play。统一口径：PLAYING/BUFFERING/CONNECTING 都算在播（按钮、`doTransport`、点击时的 effective 判定三处同步）；`refreshButtons` 在 controller 短暂丢失时先按包名重绑，绑不到就保持原图标，不再硬怼回 ▶。
- 音乐岛「一直自动弹出」：轮询兜底每 1.2s 判断「在播 && 没显示 && 没被划走」就补显示一次。胶囊被整组计时收起后条件仍然成立，于是收起→1.2s 后又弹→再收起，形成循环。加会话记忆 `autoShownSession = 包名#sessionToken`：同一会话只兜底补一次，没有在播会话时清空。要给用户重新叫出来的入口是点花。
- 面板第一条浅色空板：定位为 **App 本地面板的残留窗**。`resumeSharedTimerForHost()` 里交棒用的是普通 `hide("交给宿主")`，只要上一轮刚清空过（`undoGuardUntil` 5 秒保护期），hide 被保护挡回、窗不摘；行已经没了，只剩窗级模糊那块底色，正好落在面板第一条位置。新增 `forceHide()`（清保护期 + `hiding=false` + 同步摘窗），交棒前对 `isShowing() || hasWindowLeft()` 一律强摘。
- 宿主面板改走 WM 建窗（不再用 Dialog）：Dialog 的主题底/窗口背景在宿主里没有用途，还会引入额外一层看不见的底；宿主本来就能调 `setBlurRegions`，不需要 Dialog 的 `setBackgroundBlurRadius`。
- 待真机确认：① 播放中按钮应为 ⏸，点一次能暂停；② 收起后不再自己弹回；③ 面板第一条浅色空板消失。

## dev-87（测87，未发布）— 宿主面板：去掉窗级轮廓，区域跟行刷新
- 现象（测86 真机）：点花开面板时，面板第一格位置多出一块**没有内容、只有模糊的浅灰空玻璃板**，把聊天内容盖住；正常那一行（微信[3条]）画在它下面。诊断显示 `宿主小面板 已画出`、逐行区域 `已下发 4 区（成功）`，即区域通道本身是通的。
- 原因（两处叠加）：① 宿主里 `InboxPanelView.attach` 仍给窗口挂了 `GlassStyle.blockOutline` 窗背景 —— 那是「一窗一个凸轮廓」的老路，会糊出一整块没有行着色的玻璃板；宿主要的是逐行 `setBlurRegions`，两者争同一扇窗。② 区域只在 show 那一帧量一次，行在入场/补位动画里还在横移、上下动，区域就停在旧位置，留下"空玻璃"。
- 修法：宿主模式窗口背景固定为 `ColorDrawable(TRANSPARENT)`、不再设 `setBackgroundBlurRadius`；`applyPanelOutline` 在宿主直接跳过（只有 App 本地面板才走 outline）。`HostInboxPanel.pushRowRegions` 改成：先 `RowBlurRegions.clear` 清旧区域 → 下发当前行 → 60/240/480ms 各校准一次 → 再挂 `watchRowLayout` 监听列布局变化持续重下发（新列只挂一次监听，不叠）。
- 效果预期：空玻璃板消失；行增删、补位、入场动画结束后区域都贴着行；行间 6dp 缝隙不应再有糊。
- 待真机确认：面板是否只剩「有内容的那一行玻璃」；行背景是否仍保留亮度/着色（宿主窗不再提供窗级模糊，行材质改由逐行区域提供）。

## dev-86（测86，未发布）— 修 SystemUI 崩溃循环：区域数组必须是 10 个 float
- 事故：测85 装机后 SystemUI 在 4 秒内连崩 4 次（07:37:42 / 45 / 48 / 51，PID 19692→20033→20369→20763），每次都是 `SIGABRT`，abort message 为 `Throwing new exception 'float[] offset=0 length=10 src.length=5' with unexpected pending exception: ArrayIndexOutOfBoundsException`，栈顶是 `SurfaceControl$Transaction.setBlurRegions` ← `BlurSweep.transactionCall` ← `HostBlurProbe.probe`。
- 根因：AOSP `core/jni/android_view_SurfaceControl.cpp#nativeSetBlurRegions` 对**每个区域固定按 10 个 float 读**，顺序为 `[blurRadius, alpha, left, top, right, bottom, cornerTL, cornerTR, cornerBL, cornerBR]`。我们按 5 个 float 传（left/top/right/bottom/圆角），native `GetFloatArrayRegion(..., 10)` 直接越界；这个异常在 JNI 里带 pending exception 抛出，ART 判定为致命 → `abort()` 整个进程，Java 侧 catch 不住。
- 修法：`RowBlurRegions.apply` 与 `HostBlurProbe.probe` 全部改成 10 个 float 一组，半径带 alpha=1、四角圆角分别填；半径从 dp 换成像素（原生吃像素，之前直接喂 14 只有 14px）。`BlurSweep.liveTest / probeHostView` 里两处探针区域同步改。
- 防御：`BlurSweep.transactionCall` 在调 `setBlurRegions` 前逐组校验长度必须 == 10，不合法就返回「区域#n 长度=x（必须是 10）」而不是交 native；`HostBlurProbe` 加代号标记（`bc_blur_probe_<代号>.flag` 写在宿主 filesDir），同一代号跑过一次就不再跑 —— 万一将来探针又把宿主搞崩，重启后不会自动重演崩溃循环。本版代号 `g2-20261203`。
- 待真机确认：SystemUI 不再崩；诊断页「宿主建窗实测」应出现 `regions2=成功`（或明确的失败原因）；宿主面板打开后「逐行区域」应为「已下发 N 区」。

## dev-85（测85，未发布）— 小面板搬进 SystemUI 宿主：逐行 setBlurRegions
- Stage0 探针重做：注入模式下宿主自己没有任何窗口，上一包挂在 `IslandView` 上的探针天然跑不到。改为 `HostBlurProbe` 临时建一扇 1dp 全透明窗（type 依次 2038 / 2017 / 2041，非 2038 补 `token` 与 `setTrustedOverlay()`，`alpha=0`），落窗 420ms 后取 ViewRootImpl→SurfaceControl，依次试 `setBackgroundBlurRadius(14)`、`setBlurRegions(两个 1px 区域)`、清零清场，随即 `removeViewImmediate`。结果走新广播 `ACTION_HOST_BLUR_PROBE` 回传 App 落盘（跨进程 static 读不到）。触发点：`ACTION_PING`、`IslandSystemUiHost.ensure()`，进程内只跑一次。
- 宿主面板本体 `HostInboxPanel`：宿主侧持 `InboxPanelView(app, systemWindow=true)`，行数据由 App 序列化推送（`\u0001` 分隔，应用行 pkg/user/contacts/count/lastText/lastTime，联系人行 contact/count/lastText/lastTime），宿主只负责画、糊、手势，点按 / 滑动删 / 清空一律回传事件，真正跳转与队列仍在 App。
- 协议：`IslandBridge` 新增 `ACTION_PANEL_SHOW / HIDE / EVENT / ACK` 与 `EXTRA_PANEL_LAYER/PKG/USER/ROWS/EVENT/KEY/SHOWN/Y/W`，外加 `panelShow/panelHide/panelEvent/panelAck` 四个发送口；ACK=false 时 App 退回本地面板，保证点花不会没反应。
- 逐行模糊：布局落定与入场动画结束后各推一次 `RowBlurRegions.apply(window, rowViews)`，结果用 `hostBlurProbe` 回传诊断页。
- 宿主读不到 App 配置的老坑：`GlassStyle` 增加 `hostProcess / hostGlassOn / hostGlassReceived / hostRadiusDp / hostBrightness / hostRowRegions` 与 `applyHostConfig(...)`，三个 getter 在宿主已收到配置时直接返回宿主侧值；`updateConfig()` 增补 `EXTRA_GLASS_ON/RADIUS/BRIGHTNESS/ROWS`，`ACTION_CONFIG` 分支读到就落库。宿主尚未收到配置时面板画纯色板（不去注册整屏快照）。
- `InboxPanelView`：新增 `rowViews()`、`windowOf()`、`setHostGeometry(yPx,widthPx)`（宿主模式直接返回覆盖值），宿主窗口类型 2041 → 2038（2041 在 Flyme 被拒，2038 是 IslandView 实证可用型）。
- App 侧接管：`openPanelFromFlower` 先试 `showAppLayerOnHost()`，成功即「面板交给宿主」并 `resumeSharedTimerForHost()`（owner=`hostPanelOwner`，到点 `panelHide`）；`onHostPanelEvent()` 处理 `tap_app/tap_contact/del_app/del_contact/clear/hide`，`afterHostPanelChange()` 按当前层重推或收起。跳转会话、整组到点兜底、清空后都会补一次 `panelHide` / 重推。
- 诊断页新增「宿主建窗实测」与「小面板承载」两行。
- 待真机确认：① 宿主里 Dialog + type 2038 能否落窗（失败有 WM 兜底，再失败 App 退本地面板）；② `RowBlurRegions.apply` 在宿主真实窗口上是否返回「成功」、区域是否贴合行；③ 逐行区域与整块 outline 同时存在时系统取哪套。
- 已知未接：宿主面板的纵向整组拖动、碎纸动画、撤回胶囊、上划清空动画。

## dev-84（测84，未发布）— 宿主迁移 Stage0：窗口 SC 探针
- 目标：把小面板搬进 SystemUI 宿主进程，用 `SurfaceControl.Transaction.setBlurRegions` 逐行下发模糊区域，绕开 App 进程隐藏 API 拦截。
- Stage0 只做能力探针（不搬面板本体）：宿主窗口 addView 成功后，反射取 ViewRootImpl→SurfaceControl，对本进程窗口 SC 试调 `setBackgroundBlurRadius(0)` 与 `setBlurRegions(1px 惰性区域)`，并列出 Transaction 上含 blur/radius 的方法名；结果写入 `BlurSweep.lastLive`，随 `hostDiag` 的「活窗探测」回传到诊断页。
- 只读、不持有 SC、不建窗；1px 区域不可见。App 进程不跑这段（反射本就被拦）。
- 待真机确认：宿主 SC 上两个调用是否「成功」而非 NoSuchMethod/反射拒绝。通过后再进 Stage1（宿主面板壳 + App↔宿主行数据 DTO 协议）。

## dev-83（测83，未发布）
- 自研 View 级近实时背景虚化：不依赖系统窗级模糊，背景仍由 root `screencap` 取，但把自绘链路换成自己的轻量引擎。
- 新增 `SeparableBlur`：横向+纵向两遍可分离滑动窗口平均，替代 StackBlur。旧实现每次抓取要按整图分配 r/g/b 三块大数组；新引擎每遍只走一行/一列的运行和，分配只剩两个 IntArray，半径更大也不涨开销。
- 缩略图宽 320→256，解码和模糊面积一起压下来；在屏补拍节奏加快：前 10 张 ≈0.65s 一张，之后 2.5s 一张。
- 新增「在屏期间实时补拍」开关（`glass_live_frames`，默认开）：关掉就退回「弹一次拍一张」的旧节奏，省快门与 CPU。
- 边界：自绘通道受 root 截屏延迟限制，做不到 60fps 跟手，只能近实时（约 0.65s 一帧）；真正实时仍需系统窗级模糊或宿主进程 `setBlurRegions`。盒式模糊观感比栈式略方正，靠快照降采样 + 叠颗粒压住，需真机 A/B 确认。

## dev-82（测82，未发布）
- 回滚 dev-81 的多矩形 Path：真机证明 `Outline` 只认凸形状，N 个分离圆角矩形会被合成一个外接矩形，结果是「模糊区比胶囊更宽、右边多一条竖带」。
- 改成**胶囊宽的整块轮廓**：横向收到行矩形的最左/最右，纵向覆盖首行到末行，圆角仍是行高一半。模糊区现在和胶囊严丝合缝，不再多糊屏幕边缘。
- 行间 6dp 缝里会透出一层薄玻璃（一整块模糊底），这是单窗方案的物理上限；想让每行完全独立，只能拆窗或在 SystemUI 宿主里用 `SurfaceControl.Transaction.setBlurRegions`（诊断显示宿主进程里这组方法可见）。

## dev-81（测81，未发布）
- 小面板逐行模糊轮廓（实验）：窗背景的 `Outline` 改成用 `Outline.setPath` 塞一个含 N 个圆角矩形的 Path —— 每行一枚，行间那 6dp 缝不再进模糊区。系统底层模糊区域本来就是一组矩形，所以这条路不走隐藏 API。
- 行集合/位置变化时按真实行位重挂轮廓（监听布局 + 首次 post），签名没变就空转，不会反复重算。
- 若真机证明系统只取外接矩形，观感最多退回上一版整块板，不会更差；诊断 `GLASS 小面板` 照常记录承载与真模糊状态。

## dev-80（测80，未发布）
- 小面板（InboxPanel）接入系统窗级真模糊：面板窗优先用 Dialog 承载（和大胶囊同一套 `setBackgroundBlurRadius` 路径），建不起来再退回原来的 WM 悬浮窗。
- 真模糊判定和大胶囊同口径：磨砂开关开 + 跨窗模糊启用 + 探针没判死。命中时面板各行只叠薄着色 + 高光/颗粒，不再注册整屏快照；蓝/红层级色压薄保留，左侧色条不动。
- 窗几何刷新收口到 `relayout()`：Dialog 路径改 `window.attributes`，WM 路径仍走 `updateViewLayout`；摘窗 Dialog 走 `dismiss`。
- 兜底不变：Dialog 起不来 / 模糊没接通时，行背景仍是旧的自绘快照 + 深色层级板。

## dev-79（测79，未发布）
- 模糊实测取样改进：dev-78 在设置页测得「梯度 0.0」，因为胶囊下面本来就是纯白顶栏，没有纹理可比。现在先从清晰帧里在三个候选区（上窄带 / 下窄带 / 中右空档）中挑纹理最丰富的一块，再用**同一块区域**去量糊后帧，避免两次量的不是同一处。
- 无纹理不再当成结论：标明「背景无纹理，看不出差别；换个有内容的页面再弹一次」，不写死有效/无效。每次实测（含取样失败、无纹理、结论）都写进时间链路 `GLASS/模糊实测`；单进程最多试 4 次，避免纯色页反复闪。
- 修无效开销：实测确认系统真模糊可用时，通知到达不再预抓 root 快照（`GlassSnapshot.ensureFresh`），面板收起也不再补拍（`refreshAfterHide`）。此前即便是窗级模糊路径，每条通知都会白起一次 su + 整屏截屏。
- 实测等待从 320ms 提到 420ms：等入场动画落定再拍，避免截到半透明淡入状态。
- 绘制提效：`GlassPillDrawable.onDraw` 不再每帧 new `LinearGradient`/`RectF`（上下渐变、斜向反光、内侧高光、兜底渐变四处全改成按尺寸缓存）。60fps 下每秒省掉上百个临时对象，观感零变化。

## dev-78（测78，未发布）
- 修真机上诊断自相矛盾：`承载原因` 报「模糊半径设置失败 NPE」，同一页却 `nativeBlur=true`。原因有两个：① `show()` 之前 ViewRootImpl 未建，`setBackgroundBlurRadius` 必抛 NPE，这是**预期行为**，却被当成致命失败；② `addCrossWindowBlurEnabledListener` 注册后系统会立刻回调一次 `true`，回调里无条件 `nativeBlur = wantReal`，把刚判出的失败又盖回去。
- `attachWindow` 拆成两次判定：show 前失败只记「前置跳过（预期）」，只有 **show 后**那次失败才算失败；`radiusOk` 只认 show 后的结果。
- 监听回调改为**重算**而非强置：`nativeBlur = 开关开 && 系统跨窗模糊启用 && radiusOk && 实测未判死`。
- 新增 `BlurProbe`：窗级真模糊的**像素实测**。半径设 0 截一张、设回 R 再截一张，比胶囊内部「无前景内容」上下两条 10px 窄带的梯度能量；比值 ≤0.60 判有效，判无效则整体回退快照磨砂。只测一次、结果落盘缓存；背景太平（纯色页）或截屏失败不下结论、下次再测。宿主进程经 `BigCapsulePanelHost.obtain()` 同步读取结论。
- 诊断页新增「模糊实测：有效/无效/未测 ｜ 梯度明细」；`GLASS` 事件不再写死「View 自绘，每行一枚」，改为如实记录当前走的是系统真模糊还是快照兜底。

## dev-77（测77，未发布）
- 虚化通道判定改准：以前 `nativeBlur` 只按「磨砂开关开 + Dialog 建起来」置位，并不代表系统真把背景糊了，诊断页因此出现过 `nativeBlur=true` 却实际走兜底的矛盾。
- attach 时先查 `WindowManager.isCrossWindowBlurEnabled()`：系统跨窗模糊未启用（省电模式 / 视频隧道 / ROM 关闭）时不再把真模糊置成开；半径设置两次都抛致命异常也判为不通。真模糊 = 开关开 + 系统启用 + 半径未失败，三条件同时满足。
- 新增 `GlassStyle.crossBlurEnabled`（系统侧总开关状态），注册 `addCrossWindowBlurEnabledListener`：运行时模糊被关，在屏面板就地回退行快照兜底并补拍快照；重新开则切回系统真模糊、停掉自拍补拍。detach 时反注册。
- 主窗 / 独立窗背景 Drawable 跟随判定：真模糊走薄着色不叠快照，不通时窗背景也走快照取样兜底，避免行透明、窗只剩一层薄黑板。诊断页与材质分层行补打 `crossBlur` 状态。

## dev-76（测76，未发布）
- 修「上滑消息后音乐岛被连带收走」。日志链路：消息上滑 → 旧的点花 session 截止时间没作废，`restart()` 沿用旧 deadline，0.4 秒就到点；到点音乐动作还是 `collapse(auto=true)`（整块撤），`closeVisible` 兜底又整块收一遍。
- `musicAction` 从整块 `collapse` 改成行级 `hideMusicOnly("超时")`：到点只收音乐行，通话/下载/消息还在就留下；真没别的行了才由 `hideMusicOnly` 内部判空撤窗。
- 新增 `CapsuleCountdown.clearSession()`：`hideMessage` / `hideMusicOnly` 开头作废点花那次的整组截止时间，旧 deadline 不再给新动作续命。
- `fire()` 的 `closeVisible` 兜底改为「三方 action 全空时才跑」：动作已经各自收行了，兜底再整块一次会把特意留下的行带走。跨进程同步的 `remoteCollapse` 仍保留 `closeVisible`。

## dev-75（测75，未发布）
- 优先级改成用户口径：**通话 > 音乐 > 下载 / 消息（并列）**。`mainRow()` 取值顺序改为 call → music → download → message；`panelRows()/visibleRowList()` 本来就是通话在前，拆窗 y 也按这个顺序累计。
- 音乐岛新增 `SplitSlot("音乐行独立窗")`：以前它只能待主窗，通话一来自动被顶到第二行是不可能的。现在通话占第一行时音乐整行拆进自己的 `CapsuleRowWindow`（宽度/玻璃/圆角/按钮命中都复用同一套）。
- `hideMusicOnly()` 支持“音乐在拆窗里”：这种情形主窗几何和透明度从没被它带动过，只摘窗、不还原 `p.x/p.y/alpha`，也不跑主窗行动画；另加幂等保护（拆窗上滑是「先淡出再回调」，可能被再叫一次）。
- 修上滑音乐后「整块跟着没一下」：去掉 `p.alpha = 0f` + 140ms 淡入，直接落到 `windowBaseAlpha`，补位统一走 `animateRowReflow`（以前拆窗分支跳过它，拆窗行在 reconcile 里被收回后没有位移过渡）。
- `CapsuleRowWindow` 新增 `moveToAnimated()`（190ms 减速，同主窗收缩曲线）和 `fadeUpOut()`（上浮 28dp 淡出）；`moveTo()` 在“同一目标正在动画”时不再硬落位，否则主窗高度动画每帧 relayout 都会把补位动画打断成瞬移。
- 补位链路诊断：`detachSlot` 记录「回主窗 / 回栈失败(parent=…)」，`syncWindowHeight` 记录「目标高度 / 主窗行数 / 拆窗数」。

## dev-74（测74，未发布）
- 修「音乐岛 + 消息 + 通话三枚同屏，上滑音乐岛，补位动画过后消息看见了、上方空开一个位置」。
- 根因：`mainRow()` 只认 `callShowing / downloadShowing` 这类布尔量，而这两个布尔要到退场动画（230ms）回调才置 false。这段时间里通话行其实已经飞走，却仍被当成主行 → 消息被判定「不是主行」继续留在独立窗，排在第二行；主窗又因为 `splitWins` 非空固定 58dp → 第一行成了一条空玻璃。
- `mainRow()` 改为只认「真的还在屏上」的行：新增 `leavingRows` 标记（`fadeUpRow` 期间打标）+ `extraOutAnimators` 查询，正在退场/已 GONE 的行一律不占主行。
- `splitYFor()` 改用新的 `layoutRows()`（面板顺序排除退场行）；主窗里一行都没剩下时，第一个拆窗行顶到第 0 槽，不再留 58dp 空位。
- `reconcileSplitSlots()` 加兜底 occupant：`mainRow()` 选不出行时把第一枚可布局行收回主窗；退场中的槽位整段跳过，不硬收（否则会把淡出中的行又拉回可见，或让它凭空消失）。
- `syncWindowHeight()`：主窗没有可见行时高度收 0，不再留空壳玻璃。

## dev-73（测73，未发布）
- 来电口径：音乐暂停/恢复交给系统音频焦点，模块不碰播放控制，只保证“通话期间不收音乐岛”。
- `onNotificationRemoved` 媒体分支加闸门：通话在屏时不再因 `pkgPlaying=false` 走 `dismissFor`，暂停态音乐岛留在台上与通话胶囊并排。
- `dismissFor` 从整块 `hide(keepMessage=false)` 改为只收音乐行（`hideMusicOnly`）；只有整块确实空了才撤窗。这是最后一个“整块收”的漏网路径，以前来电暂停 + 播放器撤通知会把通话一起收走。
- `hideCall` 收尾：常驻闸门解除后，音乐岛若还在屏补排一轮回缩计时（挂断后 PLAYING 回调会再排一次，幂等）。

## dev-72（测72，未发布）
- 修多行组合下「整块要不要撤」还停留在双行时代的判断：`hideMessage("超时")` 在通话/下载常驻时本来只收消息行，但函数末尾仍按「有没有音乐」判空，没音乐就直接 `hide(keepMessage=false)`，把刚保住通话又一起带走了。现在按整块面板 `panelRows()` 判空。
- `hideMusicOnly` 同理：音乐收起时不再只判「消息还在不在」，改判整块面板是否还有行，否则一句话就把通话/下载整块收掉。
- `hideCall` / `hideDownload` 收尾判空统一改用 `panelRows()`（先摘拆窗再判，含拆到独立窗的行）。
- 新增 `holdsAutoCollapse()` 公开闸门，供整组计时兜底查询常驻行状态。

## dev-71（测71，未发布）
- 通话行、下载行从主窗 stack 拆成各自独立的 `CapsuleRowWindow`（一行一窗），和消息行同一套槽位机制：主窗只留一行（音乐优先，其次通话/下载/消息），其余在屏行各占一扇窗，不再被同一块整窗灰板罩在一起。
- 槽位泛化：`SplitSlot` 注册表（通话/下载/消息），`mainRow()` 决定主 occupant，`reconcileSplitSlots()` 对齐挂/拆；`attachSlot/detachSlot/splitYFor` 取代原先只服务消息的 `attachMsgWindow/detachMsgWindow/reconcileMsgWindow`。
- 手势搬进各自独立窗：点按打开应用；下载上滑收起 / 横滑取消；通话横滑挂断、上滑只回弹不划走；消息上滑/横滑收起。通话行接听/挂断/免提圆钮保留按钮命中透传（`buttonHit`），不被拆窗手势吃掉。
- `CapsuleRowWindow` 回调泛化：新增 `onSwipeHorizontal`（横滑）与 `buttonHit`；上滑/横滑分别触发，未接上滑动作的行过了上滑门槛也只回弹。
- 退场/让位/材质/撤销全部泛化到多扇拆窗：`exitRowsThenFinish` 各拆窗按错峰 `exitRight`；`visibleRowList` 排除所有拆窗行；让位高度仍按整块面板算；`refreshMaterials` 批量刷各窗背景；`reviveIfCollapsing` 批量 `cancelExit`；整块 `hide` 批量摘窗。
- 音乐收起后重新选主 occupant：剩余通话/下载/消息中第一个回栈当主窗，其余继续拆；不再只认消息。
- 修四枚同屏时拆窗行坐标按原始面板顺序算、和主行叠到一起：主行固定占第 0 槽，其余行按原顺序排在后面累计 y。

## dev-70（测70，未发布）
- 修「自动回缩右出时，排第一个的胶囊有一层壳留在原地」：`rowsOutRight` 以前只推行的 `translationX`，胶囊壳是**窗口背景**，钉在静止位不动，于是内容先飞走、壳后消失；拆到独立窗的消息行是整窗一起飞，所以看着正常。现在 `rowsOutRight` 增加 `syncOf`，独占主窗的行把位移/透明度整份交给窗体（壳和内容一块走），行自身 translation/alpha 归零避免两倍位移。
- 附加行退场（通话/下载/导航结束）同样接 `syncOf`，不再留壳。
- 拆窗消息行排在主窗各行之后按 70ms 错峰起飞（`exitRight(delayMs)`），恢复「音乐先出、消息后出」的先后。
- 退场途中来新消息撤销收起（`reviveIfCollapsing`）：把已经飞出/压到 0 的主窗位置与透明度拉回静止位，并 `CapsuleRowWindow.cancelExit()` 叫回半路的消息窗（以前只复位行，整窗飞出后救回来的岛会在屏外或全透明）。
- 窗体跟手/退场时的窗口透明度改为 `windowBaseAlpha × 行 alpha`，横屏视频 30% 透明档动画第一帧不再跳亮。

## dev-69（测69，未发布）
- 恢复「自动回缩」的逐行右出退场：dev-55 起定时器到点 / 消息超时整块收都走原地淡出，右出只剩给点按跳应用。现在 `collapse(auto=true)` 走 `rowsOutRight` 自上而下错峰右出；手动上滑 / 横滑收起仍保留原地淡出，两段式（先淡后飞）不恢复。
- 拆窗情形下消息独立窗并行右出：新增 `CapsuleRowWindow.exitRight`（窗 x 滑出右缘 + alpha→0 后撤窗），和主窗行级右出并行，两侧都结束再摘窗收花。

## dev-68（测68，未发布）
- 大胶囊两条手势路径并入统一状态机：新增 `BigCapsuleGesture`（DOWN/MOVE/UP 状态、横/竖判定、跟手门槛、划走阈值），主窗 `attachSwipeDismiss` 与消息独立窗 `CapsuleRowWindow.attachTouch` 都喂同一套事件；业务回调（收哪行、点哪个应用、暂停计时）仍留在各自宿主。
- 手势规则收口到 `CapsuleSwipe`：上滑门槛（≈44dp）、横滑临界点（96dp）、横滑淡出（160dp 参照 / 最多半透）、上滑淡出（110dp 参照 / 0.9）、下划阻尼 0.7 各只有一处来源。拆窗原来的 28dp 上滑门槛、48dp 淡出参照已对齐主窗口径。
- 主窗删掉本地留存的门槛/淡别名常量，避免两处各改各的。

## dev-67（测67，未发布）
- 修「音乐岛 + 消息大胶囊同屏时，消息胶囊下划没反应」：消息独立窗的下划分支以前直接 `return` 不跟随。现在下划按主窗同口径 0.7 阻尼跟手，并把整组偏移同步给小面板一起下移（`panelGroupDrag`），松手统一 `panelGroupRelease`。
- 修「按住消息胶囊先上划再回下划，胶囊卡在半空回不到原位」：未过阈值时原来是硬复位，跟手位移/透明度没收干净就会留偏移。改为整窗 190ms 平滑回弹（x/y/窗 alpha/行 alpha 一起回拖拽起点），回弹动画在新 DOWN 时取消；回弹基准取窗初始透明度，不只回 1。
- 设置页「胶囊磨砂」下新增「胶囊亮度」滑杆（0..100，默认 50）：缩放窗底层与快照兜底层的黑着色 alpha，越亮黑越薄；默认档对齐现有 32%/42% 黑，观感不变。配置变更后在屏面板（行背景 + 主窗背景 + 消息独立窗背景）立即重刷。

## dev-66（测66，未发布）
- 修「上滑音乐岛后消息大胶囊看不见、只留一条空位」：上滑收音乐时窗是跟着音乐行一起上浮并淡到 0 的（`rowWindowSync` 整窗跟手），音乐走后消息行虽然回了第一行，窗还停在「被带走」的位移和 0 透明度上。`hideMusicOnly` 现在把窗的 x/y/alpha 拉回静止态。
- 拆窗情形（消息在独立窗）下，回栈后不再让它「从第二行滑上来」（那会先露出只有玻璃没有内容的空壳），改为行直接落第一行后整窗 140ms 淡入，并记 `ALPHA 拆窗消息回第一行` 事件。
- 非拆窗情形仍走原来的补位动画（消息从第二行平滑上滑）。

## dev-65（测65，未发布）
- 修「上滑消息大胶囊，音乐岛被一起带走」：消息独立窗在手指未离屏时被撤窗，系统会把余下手势重新分发成主窗的一个新 DOWN，主窗当成上滑音乐岛处理。现在独立窗在被按住期间只透明不撤窗（等 UP/CANCEL 再撤），并给主窗加 600ms 幽灵手势闸门，吞掉时记 `GUARD` 事件。
- 修「收完留下一个空位」：`hide(keepMessage=false)` 以前从不撤拆出去的消息窗，整块面板收掉后它留在屏上成为一枚不再更新的空壳胶囊。现在 hide 先 `detachMsgWindow`，并记一条 `HIDE 消息行独立窗` 事件。
- 消息独立窗链路日志区分 `UP` / `CANCEL`，并标出「手势被系统中断」；同一轮手势只触发一次 SWIPE 回调，避免二次收起。
- 拆窗触摸链路补记窗被按住状态，便于下一轮核对是否仍有窗在手势中途被移除。

## dev-64（测64，未发布）
- 主窗模糊半径改为 `show()` 附着后再设一次（原只在 show 前设，会话/SurfaceControl 未就绪即抛 NPE、模糊不出帧）；失败原因补上异常类型与 message。
- 修诊断「材质分层」nativeBlur 打印成对象引用（`$GlassStyle.nativeBlur` 缺 `${}`），现在输出真布尔值。
- 消息独立窗挂上和主窗同一套形状触摸区域（IslandTouchRegion），两侧透明区不挡下面应用；独立窗诊断补 type/flags/root 附着状态。
- 主窗 DOWN/UP 写入 TOUCH 链路事件（带行类名/是否消息/是否跟随窗），下一轮真机可判定触摸究竟落在哪扇窗。

## dev-63（测63，未发布）
- 上滑收音乐岛时，消息独立窗不再被主窗拖拽偏移一起带上浮淡出；`relayout` 加 `followSplit` 开关，音乐离场动画与上滑拖拽期间不回写消息窗位置。
- 修消息行从独立窗回栈后被无条件置 GONE：音乐收起、消息仍在时回可见；回栈先 `resetRow` 清旧透明度/位移。
- 收音乐后的补位动画把回栈消息行算进旧槽位（第二行 58+6dp），不再在第一行位置留空槽。
- 诊断页新增「材质分层」：主窗/消息行/独立窗背景类与 live/snap 口径、nativeBlur、半径、消息窗几何；消息独立窗 DOWN/UP 触摸事件入链路，用来核对手势到底落在哪扇窗。

## 1.03.57 / vc325
- 消息停留滑杆上线，音乐行与消息行的回缩时长分开。

## 1.03.58 / vc326
- 新建 `NowArt` 进程内封面缓存；`FlowerView` 增加 pill 形态（`drawPill/drawCover/drawBars`、`widthPxFor` 按 3.2 倍宽）。
- `DockBus`、`IslandView`、`StatusBarIsland` 三处花窗按形态给宽度。

## 1.03.59 / vc327
- 胶囊形态只看「音乐在播」，未读压成封面角标；三处判定统一。
- 设置页加「预览唱片胶囊」入口。

## 1.03.60 / vc328
- 注入层改开独立花窗（2024→2026→2038 回退），解决状态栏窗口表面裁掉胶囊下半截的问题。

## 1.03.61 / vc329
- 注入路径垂直偏移限位 ±15dp，以状态栏带子为中心。
- 展开动画：0.18→1 横向缩放，240ms，从中间向两边。
- 图标环沿用旧公式绕中间唱盘转；胶囊态不画消息数字。

## 1.03.62 / vc330
- 跨进程传封面：`IslandBridge.EXTRA_ALBUM_ART` 带 ≤140px 缩略图，宿主 `readSnapshot` 写宿主侧 `NowArt`。
- 修 `hostFlower` 广播无封面字段时把好图清成空的问题（`hasExtra` 判断）。

## 1.03.63 / vc331
- 形态与播放态解耦：新增 `FlowerView.setPill()`，`isPill` 只认它，杜绝「圆盘 + 数字 + 唱片」混合态。
- App 打开时比对宿主代码号，落后就弹「状态栏里的模块还是旧版」+ 一键重启系统界面。
- 诊断新增注入几何：`注入偏移=Xdp(限±15) 带高/热区顶/花心y/直径/宽`。

## 1.03.64 / vc332
- 修封面传不过去：`scaleArt` 对 HARDWARE 位图先 `copy(ARGB_8888)`（硬件位图写不进 Parcel，会把整条 CONFIG 广播带崩）。
- 每次请宿主开花都附一份当前封面；没图时不带该字段。
- 宿主收到封面后主动 `refreshArt()` 重绘；新增宿主自取兜底 `SpectrumTap` 之外的 `NowArt.pullFromSystem`（MediaSessionManager）。
- 诊断加 `封面=WxH@时间`。

## 1.03.65 / vc333
- 修音乐胶囊不自动回缩：宿主 `IslandView.show()` 不再被听书类 App 的每秒通知刷新无限续命（同一面板刷新不动计时）。
- 宿主面板计时按时长分流：音乐面板用 `mediaCollapseMs`，消息面板用 `messageDwellMs`。
- 宿主诊断加 `岛计时=`。

## 未发布（dev，版本号仍为 1.03.65 / vc333）
- 右格音柱由 4 根假节拍改为 **5 根真实频段能量**：新建 `SpectrumTap`，`Visualizer(0)` 读全局输出 FFT，
  按 60/240/1k/4k/12k 五段取峰值能量，对数压缩 + 快攻慢放平滑。
- 柱色按频段渐变：`#7BE3B8 / #A8E6C9 / #8FD7FF / #B9A8FF / #FF9ECF`。
- 采集起不来时自动退回原节拍动画，不把花画死；诊断新增 `频谱=运行中/起不来：原因`。
- 宿主（SystemUI）与 App 两处都尝试启动，宿主的 system uid 权限更可能成功。

## 未发布（dev-2，版本号仍为 1.03.65 / vc333）
- 真机实测：`Visualizer(0)` 在 SystemUI 里能开、1024 点，但每帧 FFT 恒为 0.00 —— audioserver 按 `RECORD_AUDIO`
  的 appop 判定是否喂数据，SystemUI 没有这条运行时权限，会话能开、数据被静音。
- `SpectrumTap` 加帧计数 + 静音判定：`帧=N 静音=是/否`，连续 30 帧全低于 0.008 即判静音。
- 新增 `IslandBridge.ACTION_SPECTRUM_RESTART`：宿主收到后先 `stop()` 再 `start()`，权限变更后不必重启系统界面。
- App 打开时若诊断读到「静音=是」：用 root 执行 `pm grant com.android.systemui android.permission.RECORD_AUDIO`
  与 `appops set com.android.systemui RECORD_AUDIO allow`，随后广播让宿主重建采集（每版本只自动试一次）。
- 铺设失败时的备选（未落码）：root `app_process` 采集守护进程写私有目录，App 读后转给宿主。

## 未发布（dev-3，版本号仍为 1.03.65 / vc333）
- 定位到「帧在涨、五段恒 0.00」的真因：`OnDataCaptureListener` 回调里的 `samplingRate` 单位是**毫赫兹**，
  48kHz 传进来是 48_000_000。之前直接当 Hz 算 bin 宽，被放大 1000 倍（每 bin 约 43kHz），
  所有 bin 都落在 40–16000Hz 之外，五段自然恒 0 —— 与录音授权无关（`pm grant` 实际是成功的）。
- `analyze()` 先把 rate 归一成 Hz（>200000 视为毫赫兹），并夹到 ≥4000Hz；新增 `sampleRateHz` 供诊断。
- 诊断行加 `采样=xxxxxHz`，一眼确认单位换算对不对。

## 未发布（dev-4，版本号仍为 1.03.65 / vc333）
- 右格音柱改细：柱宽约 0.075×高（≈2.2dp），缝 0.080×高，5 根合计只占槽位约 0.7，两侧留白。
- 配色从「绿→青→蓝紫→粉」改为统一银灰，柱身用竖向渐变 `#F2F4F7 → #C8CDD4 → #98A0AA` 做金属感，不再按频段区分颜色。

## 未发布（dev-5，版本号仍为 1.03.65 / vc333）
- 左格封面圆放大一圈：直径由 0.60×高（≈18dp）改为 0.68×高（≈20.4dp），上下留白 4.8dp；槽位上限同步放到 0.90。

## 未发布（dev-6，版本号仍为 1.03.65 / vc333）
- 胶囊里的唱盘换材质：不再直接铺整张 `record.png`（那张图自己是 `#030306~#12101A` 的一块独立圆片），
  改为「胶囊同款外壳 + 淡唱片」——`#0A0A0C` 实底，唱片图压到 alpha 96 只留纹槽层次，
  盘沿换成胶囊一样的 `#1FFFFFFF` 细边（0.014×高）。视觉上从「贴在带子上的黑胶」变成「胶囊上开的圆窗」。
- 圆形花形态仍走原 `drawRecord`，不受影响。

## 未发布（dev-7，版本号仍为 1.03.65 / vc333）
- 回退 dev-6 唱盘材质改动，唱片恢复原黑胶画法。
- 新增 `WindowBlur`：系统级**背景模糊**（background blur，非 blur behind）。通过反射取视图根
  `SurfaceControl`，`Transaction.setBackgroundBlurRadius` 设半径；只在独立悬浮窗上生效。
- 悬浮窗附着成功后按磨砂强度开背景模糊；摘窗时归零。背景模糊生效后 `GlassPillDrawable` 不再叠
  截图快照，避免双重模糊压死颜色；拿不到根 Surface / 系统未暴露接口时自动退回截图磨砂。
- 诊断新增「窗体模糊」一行（App 侧）与宿主诊断里的 `窗体模糊=` 字段。
- 已知限制：注入进 SystemUI 状态栏的子视图与父窗共享一块 SurfaceControl，不能单独开背景模糊，
  那条路径仍走快照磨砂。

## 未发布（dev-8，版本号仍为 1.03.65 / vc333）
- 大胶囊补上磨砂：问题不在模糊算法，而在开关判断——原来用 `GlassStyle.drawable()`（=开关 + 快照已就绪）
  决定挂不挂磨砂，冷启动那一刻快照还没到手，就直接固化成了纯黑底，之后快照到了也不会再换。
- 改为只看开关：`GlassStyle.enabled()` 为真就用 `GlassPillDrawable`，没快照时它自己画纯色兜底，
  快照就绪后自动重绘成磨砂。消息小胶囊 `InboxPanelView` 同步改成同一口径。
- 大面板每次弹出时补拍一张背景快照（`ensureFresh`），避免用几十分钟前的老图。
- 撤销大面板窗口的系统级背景模糊：窗口是全屏宽 + 上下各 40dp 余量（横向子弹入场要用），
  窗口级模糊只会糊出一整条横贯屏幕的矩形灰带，做不到"沿胶囊形状"。小胶囊窗口≈胶囊本身，那边保留。

## 未发布（dev-9，版本号仍为 1.03.65 / vc333）
- 大面板「先渲染再弹出」：窗口建好后先置 INVISIBLE，等背景快照就绪再播入场动画；
  超时 `GlassStyle.READY_WAIT_MS = 300ms` 仍未就绪，直接按纯色兜底弹出，不堵通知队列。
- `GlassSnapshot` 新增 `onReady` 一次性就绪回调（已就绪立即回调，否则抓到图后统一触发）；
  `unavailable`（root 截屏不可用）不进等待，直接走兜底。

## 未发布（dev-10，版本号仍为 1.03.65 / vc333）
- 核对两处图标尺寸：圆形应用盘 radius=花直径/2×0.98、图标 0.34R（单个 0.56R）；
  胶囊唱盘原来按 discR=0.42×高 算同样的 0.34R。27dp 花 / 30dp 带子下分别是 4.50dp 与 4.28dp，
  相差约 5%，肉眼几乎看不出但确实不是同一口径。
- 胶囊里的图标改为**取圆形应用盘的绝对像素**（`iconSizeOfCircleFlower()`），两边图标同一尺寸；
  环半径仍按 discR − 图标半径 − 0.04R 贴内壁。
- `drawIconRing` 增加 `forcedIconSize` 参数，圆形花形态不传，行为不变。

## 未发布（dev-11，版本号仍为 1.03.65 / vc333）
- 图标尺寸口径修正：dev-10 按 `IslandPrefs` 读花直径，宿主进程读不到模块的偏好，退回默认 26dp，
  算出的图标反而更小，实测依旧不一致。
- 改为按**本视图高度**算（胶囊高度 = 收起的圆形花直径），系数取应用盘「无唱片遮挡」时的 0.50R
  （单个图标 0.56R）。30dp 带子下图标约 20px / 7.3dp，和截图里那圈应用图标同尺寸。

## 未发布（dev-12，版本号仍为 1.03.65 / vc333）
- 唱盘图标系数由 0.50R 收到 **0.44R**（单个图标 0.50R）。30dp 带子下约 17.8px / 6.5dp，
  环上相邻图标留出约 6px 缝，不再贴着挤。

## 未发布（dev-13，版本号仍为 1.03.65 / vc333）
- 唱盘半径 0.42 → **0.45×高**：30dp 带子下直径约 27dp（74px），上下各余 1.5dp。
- 图标旋转半径统一：两种形态都用「图标外缘离盘沿 = 图标尺寸的 12%」，
  即 `ring = R − iconSize/2 − 0.12×iconSize`；替换掉原来按 R 的 4% 取间隙（大 R 时环会偏外）。

## 未发布（dev-14，版本号仍为 1.03.65 / vc333）
- 正常核对两盘直径：圆形应用盘 = 0.98×花直径；胶囊高度本身就等于花直径，而盘半径 0.45 → 直径 0.90×高，
  比应用盘小约 8%。改为 **0.49×高**（= 0.98×花直径），两盘同大；代价是盘沿与胶囊边线只剩约 0.8px。

## 未发布（dev-15，版本号仍为 1.03.65 / vc333）
- 新增 `GameGuard`：**横屏 + 前台是游戏**时整套花/胶囊/面板都不显示。
  判定：`Configuration` 是横屏，且前台包名在 manifest 里带 `CATEGORY_GAME` 或 `FLAG_IS_GAME`。
- 宿主（SystemUI）每 900ms 判一次（内部再节流 700ms）：命中就 `hideAll()`，并让 `show()` /
  `showFlowerIfNeeded()` 直接短路；状态变化时广播 `ACTION_GAME_SUPPRESS` 给 App。
- App 侧收到广播后收起 `island`、收纳面板、大面板（`BigCapsulePanelHost.peek()`）、控制面板；
  `MediaIslandView.ensureWindow` 在隐藏期间不再建窗。
- 取不到前台包名时**不隐藏**（宁可多显示，也不误吞正常通知）。
- 诊断新增「横屏游戏守护：…」一行，含命中原因与前台包名。

## 未发布（dev-16，版本号仍为 1.03.65 / vc333）
- 诊断修正：`GameGuard` 的状态在宿主（SystemUI）进程里算，App 进程读到的永远是「未检测」。
  现在把 `GameGuard.diag()` 并进宿主诊断行（`游戏守护=`），App 那行标注为「App 侧」。
- 守护诊断新增「最近=…」环形记录：保留最近 4 个前台包名，逐个标 `[游戏]/[非游戏]`，
  方便核对到底哪个包没被识别成游戏。

## 未发布（dev-17，版本号仍为 1.03.65 / vc333）
- 横屏判定改用屏幕旋转角（`Display.rotation` 90/270），读不到才退回 `configuration.orientation`：
  SystemUI 的资源方向在切方向瞬间会慢半拍。
- 守护诊断补「上次隐藏=HH:mm:ss（共N次）」：事后看诊断就能确认打在游戏里到底有没有藏过，
  不用再拿「当时是竖屏」的瞬时状态猜。
- 实测包名口径：`com.tencent.tmgp.speedmobile`（QQ飞车手游）已被正确判成 `[游戏]`。

## 未发布（dev-18，版本号仍为 1.03.65 / vc333）
- 游戏白名单：`IslandPrefs.KEY_GAME_WHITELIST`（自定义）+ 内置 `com.lingxigames.zszs`（宗师之上，
  `.cn` 官方包与 `.aligames` 渠道包共用该前缀）。规则口径：精确包名；以 `.` / `*` 结尾按前缀匹配；
  裸包名同时当它自己的前缀（`com.a.b` 覆盖 `com.a.b.*`）。
- 白名单随 `ACTION_CONFIG` 下发（`EXTRA_GAME_WHITELIST`），宿主 `GameGuard.setWhitelist` 落地：
  宿主读不到 App 的 SharedPreferences，只能走广播。
- 守护总开关也一并下发（`EXTRA_GAME_HIDE` → `GameGuard.setEnabled`），关掉后宿主立即停止隐藏。
- 设置 → 通知与胶囊 → 横屏游戏：新增「横屏游戏隐藏整套」开关 + 「游戏白名单」管理（内置条目只读，
  自定义可增删，改完立刻 push 给宿主）。
- 诊断：命中白名单时标记为 `包名[白名单]`，report 里写「（白名单）」。

## 未发布（dev-19，版本号仍为 1.03.65 / vc333）
参照 github.com/1enmon/flymebobo-next 的 `ImmersiveSceneGuard` + `GamePackages` 重做识别链：
- 新增 `GameCatalog`：内置 79 条游戏包名（取自对方 `games.txt` v845，含国际版），离线兜底。
- 新增引擎 Activity 特征判据：主 Activity 类名含 `UnityPlayer / GameActivity / Cocos2dx /
  Unreal / Godot` 即认定游戏。宗师之上这类「不写 appCategory、包名也不在任何名单里」的
  Unity 游戏靠这条接住，不需要人工加包名。
- 识别顺序定为：白名单 → 内置名单 → 系统分类/FLAG_IS_GAME → 引擎特征 → 非游戏；
  判据写进诊断（`包名[分类]` / `[名单]` / `[引擎]` / `[白名单]`），漏判能自己解释自己。
- 退出场景加 1600ms 防抖（进入不延迟）：游戏切广告、播片头、弹权限框时会瞬掉横屏，
  以前每次抖动都会拆窗重建，花和小胶囊闪一下再回来。
- GameObject 前台取的是 `ComponentName`（包名+类名），类名只留尾段进诊断。

## 未发布（dev-20，版本号仍为 1.03.65 / vc333）
- 游戏白名单从「只认手输包名」升级成勾选式菜单：设置 → 通知与胶囊 → 游戏白名单（独立页面）。
  - 列表默认**只列用户应用**，顶部「显示系统程序」开关可放出系统组件；
  - 每行左侧应用图标 + 名称，副标题写清判据：`系统匹配 · 分类/名单/引擎`、`人工勾选`、`已排除`；
  - 系统已认出来的默认打勾；取消勾选即写入排除表 `KEY_GAME_EXCLUDE`，该包以后不再隐藏；
  - 系统没认出来的应用，勾一下即人工加白名单；
  - 顶部计数：系统匹配 N 个 ｜ 人工勾选 M 个 ｜ 已排除 K 个 ｜ 当前列表 X 个;
  - 底部保留「按包名 / 前缀添加」，渠道包仍可用一条前缀兜住。
- 排除表随白名单同一条广播下发：列表里以 `!包名` 表示排除，宿主 `GameGuard.setWhitelist` 自动拆成两个集合，
  免得多开一个 extra；`classify` 里排除优先于白名单和所有自动判据。
- 新增 `GameGuard.auto(...)`：只看 名单 / 分类 / 游戏标记 / 引擎 四路，不看用户勾选，供设置页画勾选框用。

## 未发布（dev-21，版本号仍为 1.03.65 / vc333）
- 游戏白名单提到一级菜单：首页「功能」卡新增「🎮 游戏白名单」入口，通知页那条改成直达入口。
- 修白名单列表空白（dev-20 的坑）：RecyclerView 嵌在 ScrollView 里，计数 133、行数也对，
  但一行都不画（只留一个 420dp 白框）。这一页不需要回收（一百多行），改成普通 LinearLayout
  逐行直出 + 勾选后 `post { render() }` 重建，滚动交给外层 ScrollView。
- 行样式保持：图标 / 名称 / 副标题（`系统匹配·分类|名单|引擎`、`人工勾选`、`已排除`、`未匹配` + 包名）/ 勾选框。
- 加载完成后按 `系统应用在后` + 名称排序，默认只列用户应用。

## 未发布（dev-22，版本号仍为 1.03.65 / vc333）
- 守护判定去掉「必须横屏」这条：宗师之上（`com.lingxigames.zszs.cn.tap`）是竖屏游戏，
  勾了白名单也不隐藏，因为旧逻辑先看方向、竖屏直接放行。现在只看「前台是不是游戏」，
  横屏竖屏一律隐藏；方向仍写进诊断（`竖屏游戏 …` / `横屏游戏 …`）。
- 开关文案跟着改：「横屏游戏隐藏整套」→「游戏里隐藏整套」，副标题写清横屏竖屏都算。
- 实测：宗师之上走的是人工白名单（自动判据没命中：既无 GAME 分类，主 Activity 类名也不带
  Unity/Unreal/Cocos/Godot 特征），说明白名单这条路是必需的。

## 未发布（dev-23，版本号仍为 1.03.65 / vc333）
- 横屏落位改口径：消息大胶囊不再贴 `y = 0`，改为空开一条状态栏的高度
  （`IslandLayout.capsuleYDp` = max(状态栏高度, 34dp)）。34dp = 唱片胶囊 30dp + 4dp 缝，
  保证横屏时唱片盘和消息大胶囊不再叠在一起；唱片胶囊仍留在状态栏那条带子里（横屏状态栏默认不显示）。
  影响 `IslandView` / `InboxPanelView`，`MediaIslandView` 保持 0。
- 新增「横屏看视频也隐藏」：横屏 + 前台是视频应用（B站/爱奇艺/腾讯/优酷/芒果/Netflix/YouTube 等
  12 个包 + `VideoPlayer/Fullscreen` 类名特征）时整套不出现，退出播放恢复。
  开关 `KEY_HIDE_VIDEO` 默认开，随 CONFIG 广播下发（`EXTRA_VIDEO_HIDE` → `GameGuard.setVideoEnabled`）。
- 诊断：判据新增 `[视频]`，report 写「横屏视频 com.xxx → 隐藏（不影响画面）」。

## 未发布（dev-24，版本号仍为 1.03.65 / vc333）
- 横屏消息大胶囊还贴边：`MediaIslandView.restY` 之前只认 `IslandLayout.yDp`（横屏恒 0）。
  改为「窗口里没有音乐行时走 `capsuleYDp`（状态栏/34dp 让位）」，有音乐行时窗口仍顶在 0，
  音乐行占状态栏位置、消息行自然排在它下面，两者不叠。
- 触摸遮蔽过大（横屏截图圈出的左上角死区）：大胶囊窗口原本铺满屏宽（`p.width = screenW()`），
  行从侧面飞入不被裁，但代价是整条 58dp 横带都吃触摸，胶囊两侧的透明区点不动下面的游戏。
  现在：动画开始时窗口临时恢复铺满屏宽，动画停下 620ms 后收窄到「胶囊宽 + 10dp」，
  平时只有可见胶囊那一块吃触摸。`shrinkWindowToContent` 遇到弹入/果冻/退出动画在跑会
  自我延后 260ms 重试，避免把飞行中的行裁掉。
- 竖屏同一扇窗口同样适用（窗口宽度口径一致，不是横屏专用补丁）。

## 未发布（dev-25，版本号仍为 1.03.65 / vc333）
- 修「新消息大胶囊弹出时抖一下」：dev-24 的「窗口空闲收窄到胶囊宽 + 10dp、动画前再放大」
  被整段删除（`scheduleShrinkWindow` / `shrinkWindowToContent` / `growWindow` / `shrinkWindowTask`）。
  根因是每次新消息都要改一次窗口宽度（收窄 → 放大 → 再收窄），宿主要重新分配 surface、
  可见胶囊跟着重新布局，看上去就是弹一下抖一下。窗口宽度恢复为固定铺满屏宽，动画期间也不再变。
- 触摸遮蔽仍按「只让胶囊本身吃触摸」处理，但换成不动窗口尺寸的做法：
  `IslandTouchRegion.attach(container)` 走 `AttachedSurfaceControl#setTouchableRegion`，
  按实际画出来的子 View 形状把可点区域收在胶囊上，两侧透明区透给下面的游戏/应用。
- 两盘应用图标再收一档：`iconSizeOfCircleFlower` 多图标 0.44R → 0.40R（单个保持 0.50R），
  `drawIconRing` 单图标默认系数 0.56R → 0.50R，圆形应用盘与胶囊唱盘像素口径完全对齐。

## 未发布（dev-26，版本号仍为 1.03.65 / vc333）
- 横屏游戏里胶囊两侧仍点不动：只设 `AttachedSurfaceControl#setTouchableRegion` 不顶用 ——
  那条改的是 surface，输入系统认的是窗口的 `InputWindowHandle.touchableRegion`，两者不通。
  补上真正决定触摸路由的那一层：反射挂 `ViewTreeObserver#OnComputeInternalInsetsListener`
  （`InternalInsetsInfo` 在 AOSP 里是 @hide），每帧把 `touchableInsets` 置成 `TOUCHABLE_INSETS_REGION`、
  区域给可见胶囊的矩形；挂上后补一次 `requestLayout`，让 WMS 拿到新区域。
  SystemUI 是平台签名，隐藏 API 对本进程不设限。
- 诊断新增 `触摸区=insets(N)`：N 是回调次数。若看到 `insets(0)` 说明钩子挂上但没被回调，
  若显示 `无` 说明反射没通过 —— 两种情况都能从诊断里直接分辨。

## 未发布（dev-27，版本号仍为 1.03.65 / vc333）
- 应用旋转盘的图标尺寸不再随个数跳档：`iconSizeOfCircleFlower` 与 `drawIconRing` 的兜底系数
  统一成 0.40R，1 个 / 2 个 / 更多个都是同一尺寸（此前单个给 0.50R，切到两个图标会突然变小）。
  环半径公式不变（R − 图标半径 − 12% 图标尺寸），单个图标自然贴到外缘一圈。

## 未发布（dev-28，版本号仍为 1.03.65 / vc333）
- 横屏新消息大胶囊两侧仍点不动（insets/`setTouchableRegion` 两条路都没进输入路由）：
  改成结构上不给死区 —— 窗口宽度不再是 `screenW()`，而是「胶囊宽度 + 两侧各 12dp」
  （`windowWidth = targetWidth + WIN_PAD_DP`）。窗口本身就只有胶囊那么宽，两侧不属于这扇窗，
  触摸天然透给下面的游戏/应用；`FLAG_NOT_TOUCH_MODAL` 管窗口内，尺寸管窗口外，两头都通。
  宽度只跟设置里的胶囊宽度走（`widthPercent`），不随消息条数/文字长度变 → 不会因为改窗宽再抖。
- 行的左入/右出动画改为被窗口边缘裁一刀：观感是从胶囊边缘滑进来，落位与时长不变。
- 竖屏同样生效（同一扇窗口）：状态栏那条带子里胶囊两侧的触摸也透下去了。

## 1.03.66 / vc334（正式版，已发布）
- 对外发布：把 1.03.51 → 1.03.66 的全部改动合成一版（详见下方 dev-1 ~ dev-28 各节），
  版本号/内部版本号 `1.03.66 / vc334`，`app/build.gradle.kts` 与 `META-INF/xposed/module.prop` 已同步。
- 发布说明见 `docs/release-notes-1.03.66.md`；GitHub Release `v1.03.66`，资产 `1.03.66.apk`。

## 未发布（dev-29，版本号仍为 1.03.66 / vc334）
- 下载行/通话行背景没有跟音乐行、消息行走同一套磨砂：原来附加行各自挂了纯色
  `GradientDrawable`（`capsuleBackground`），磨砂开关开着也不换 `GlassPillDrawable`。
  把背景安装器下沉到 `GlassStyle.applyPillBackground(view, radius)`，四行（音乐/消息/下载/通话）
  统一调用；快照没就绪时依旧纯色兜底，就绪后自动换磨砂。

## 未发布（dev-30，版本号 1.03.67 / vc335，发布后开启新一轮）
- 音乐岛「黑壳」：番茄畅听这类通知 extras 常年为空、切歌瞬间会话 metadata 也可能空，
  两路都空时音乐行只剩一块黑底（封面/标题/按键全无）。`render`/`renderFromSession` 加三路兜底：
  封面 会话 → 通知 largeIcon → `NowArt` 缓存；标题空写应用名、副标题空写包名；
  按键为空时拿最后一条通知补一轮。新增 `ensureRowHasContent()`。
- 诊断加音乐行实参：`音乐行= / 字=标题长/副标题长 / 封面= / 键=N / 窗=宽x高@x,y a=alpha`。
- 计时自愈：音乐行还在屏幕上、整组却「运行中 ｜ 没排计时」（消息行先把音乐计时撤掉、
  或收起入口在无窗时清空动作）时，每 2 秒补排一轮 `scheduleAutoCollapse()`，不再永久挂着不收。

## 未发布（dev-31，版本号仍 1.03.67 / vc335）
- 横屏游戏 / 横屏视频里「新消息胶囊照样弹」：大胶囊那条路 `MediaIslandView.ensureWindow()`
  开头就判 `GameGuard.isSuppressed()`，建不出窗；`showBigMessage()` 返回 false 后回落到旧
  `IslandView`（App 的 `renderLocal` 或宿主 `IslandSystemUiHost.show`），这两处当时**没有**任何
  游戏判断，于是新消息仍从左滑入。
- 修法：`IslandView.show()` 与 `IslandSystemUiHost.show()` 在开窗前各加一道
  `if (!preview && GameGuard.isSuppressed()) return false`，消息只入队、不建窗（窗口建起来再被
  `hideAll` 收掉会闪一下）。位置页预览不受影响。退出场景后角标还在，点花即可查看。

## 未发布（dev-32，版本号仍 1.03.67 / vc335）
- 横屏视频里的新消息不再「不弹」：视频场景放开大胶囊建窗，整窗 `alpha=0.30`
  （`VIDEO_ALPHA`），看得见内容又不糊画面。游戏场景维持不弹。
- 区分来源：`GameGuard` 增 `videoLocal/videoExternal`、`isVideoScene()`；
  宿主广播加 `EXTRA_GAME_SUPPRESS_VIDEO`，`setExternal(on, video)` 带上来源。
- 隐藏期间宿主每 10s 补发一次状态（App 进程半路起来也能拿到口径）；App 侧只在
  0→1 那一刻收窗，重复广播不再 hide（否则会把 30% 那条胶囊打死）。
- `syncSceneAlpha()` 每 500ms 对齐一次窗口 alpha；诊断 `大胶囊面板` 行改读窗口 alpha
  并追加 `视频=是/否`。

## 未发布（dev-33，版本号仍 1.03.67 / vc335）
- 实时背景磨砂探路：`WindowBlur` 重写。先查 `isCrossWindowBlurEnabled()` 与
  `ro.surface_flinger.supports_background_blur`，再依次试两条隐藏通路——
  `Transaction#setBackgroundBlurRadius` 反射、`LayoutParams.backgroundBlurRadius` 字段
  + `updateViewLayout`；探测到的 cross/prop/LP字段/TX方法 全写进诊断「窗体模糊」行。
- 大胶囊窗（`MediaIslandView`）挂窗后也调 `WindowBlur.apply`，与旧消息窗同一条路径；
  系统模糊走不通时自动回落快照磨砂。
- 兜底快照软化：缩略宽 216→168，盒模糊 radius 5→7、两遍→三遍；着色层 alpha A6→8C，
  不再把糊出来的层次压死。

## 未发布（dev-34，版本号仍 1.03.67 / vc335）
- 诊断定位：`cross=开｜prop=1｜LP字段=FLAG_BLUR_BEHIND｜TX方法=无` —— Flyme 把
  `Transaction#setBackgroundBlurRadius` 和 `LayoutParams.backgroundBlurRadius` 都收了，
  前两条路在这台机器上结构性不成立。
- 改走 AOSP / SystemUI 音量条的正路：`ViewRootImpl#createBackgroundBlurDrawable()`
  → `setColor(TRANSPARENT)` + `setBlurRadius(px)` + `setCornerRadius(px)`。
  `WindowBlur` 新增 `canBlur/createBlurDrawable/pillBackground`，`pillActive` 标记接通。
- 实时磨砂按「行」挂：`GlassStyle.applyPillBackground` 优先 LayerDrawable（模糊层 + 薄着色层 + 描边），
  实时模糊时着色层 alpha 8C→5C，别把底下糊出来的画面盖成黑板。
- 建窗流程补一拍：四行背景在 `wm.addView` 之后重挂一次（此前 View 未 attach，取不到 ViewRootImpl）。
- 新增诊断事件 `GLASS 胶囊磨砂｜系统模糊=接通/未接通｜<WindowBlur.report>`。

## 未发布（dev-35，版本号仍 1.03.67 / vc335）
- 测34 真机：`系统模糊=未接通`，且 `WindowBlur.apply()` 在 LP 失败处直接 return，
  根本没走到 `createBackgroundBlurDrawable` 那条；同时 `View#getViewRootImpl()`
  在 targetSdk 34 下多半被隐藏 API 拦掉。
- 取 ViewRootImpl 换成不碰隐藏 API 的路：`view.parent`（addView 后父节点就是 ViewRootImpl），
  取不到才退回 `getViewRootImpl()`。
- 新增 `BubbleApp` + `HiddenApi.unlock()`：进程启动时 `VMRuntime.setHiddenApiExemptions(["L"])`，
  给 `createBackgroundBlurDrawable / setBlurRadius / setCornerRadius` 放行；诊断加 `隐藏API=`。
- 失败原因分步上报：无 ViewRootImpl / 无 create 方法 / setColor / setBlurRadius / setCornerRadius
  各自写清异常类与消息，不再只有一句「未接通」。

## 未发布（dev-36，版本号仍 1.03.67 / vc335）
- 测35 真机结论：`ViewRootImpl 无 createBackgroundBlurDrawable (NoSuchMethodException)`，
  且隐藏 API 豁免本身也失败（`VMRuntime.setHiddenApiExemptions` 找不到）。
  这台 Flyme 12 把三条系统模糊接口全摘了，实时系统模糊在本机**结构性不可用**。
- 模糊成员探测：取不到 create 方法时，把 ViewRootImpl 里名字含 blur 的成员和
  `BackgroundBlurDrawable` 的方法一并列进诊断，万一 Flyme 换了名字下一轮可直接接。
- 观感改走「像玻璃」而不是「一块色」：`GlassPillDrawable` 加
  上亮下暗渐变、96px 静态颗粒（约 8%）、内侧 1.2px 顶端高光，模糊画面饱和度 1.18。
- 着色层 8C→6B，快照缩略宽 168→240、盒模糊半径 7→9，TTL 90s→30s；
  大胶囊收起后补拍干净快照（`refreshAfterHide`），避免把上一次胶囊残影糊进磨砂。

## 未发布（dev-37，版本号仍 1.03.67 / vc335）
- 系统模糊第三条路验证：`BlurProbe`。Dialog 有真正的 Window，把窗口类型改成
  `TYPE_APPLICATION_OVERLAY`、主题 `BlurProbeDialog`（floating + translucent + 无 dim），
  再调公开 API `Window#setBackgroundBlurRadius()`——完全不碰隐藏接口。
- 设置 →「胶囊磨砂」新增「试一下实时磨砂」：弹一块 58dp 高、圆角 29dp 的胶囊形状
  实时磨砂，8 秒自动收；结果（show / setBackgroundBlurRadius / cross / 类型）写进诊断，
  诊断页新增「Dialog 实时磨砂：…」一行。
- 验证通过后再把这套 Dialog 窗口换成大胶囊的承载；不通过就继续用快照磨砂。

## 未发布（dev-38，版本号仍 1.03.67 / vc335）
- 系统模糊判死后的兜底：**实时快门**。胶囊在屏期间每 0.8 秒重拍一次屏幕顶部 900px 条带
  （raw + `head -c` 截断，只写约 3.9MB，不写整张 PNG），裁到 240 宽、盒模糊 r9×3 后直接换掉
  磨砂底图，所以底下的画面会跟着动，不再是 30 秒一张的静止快照。
- 自拍遮蔽：截屏里必然有我们自己的胶囊，`GlassSnapshot.liveMask` 记录窗口矩形，
  命中区内用左右两侧像素横向线性插值抹平（反正后面还要重糊），不会把胶囊的残影糊进去。
- 失败自限：连续 3 帧取不到就停，退回「弹一次拍一张」，不空转 su。
- 设置 →「胶囊磨砂」新增「实时背景（每 0.8 秒重拍）」开关（默认开）。
- 诊断新增「实时快门：在跑｜帧=…｜帧耗=…ms｜条带=…｜遮罩=y…」。
- 结论记录：Flyme 12（MEIZU 20 Pro / Android 16）已把系统背景模糊整段删除——
  `ViewRootImpl` 无任何 blur 成员、`BackgroundBlurDrawable` 只剩 Drawable 的 8 个基础方法、
  `Window#setBackgroundBlurRadius` 调用不报错但完全不出效果。实时只能靠自己截屏。

## 未发布（dev-39，版本号仍 1.03.67 / vc335）
- **真·实时磨砂接通**：测37 的 Dialog 探针在壁纸上验证成功——`Window#setBackgroundBlurRadius`
  在 Flyme 12 上确实糊，且跟着底下画面动。于是新增 `BlurPlate`：不改胶囊窗，只在它**下面**
  垫一层同尺寸、同圆角的透明 Dialog 窗，专门负责糊。
- 两个窗都是 `TYPE_APPLICATION_OVERLAY`，按添加顺序叠，所以每次先建磨砂盘再建胶囊窗；
  磨砂盘 `NOT_TOUCHABLE`，不抢任何触摸。
- 磨砂盘每 80ms 对一次位置，取可见行在屏幕上的并集：胶囊拖动、行增减、面板收放都跟得上。
- 真模糊生效时 `GlassPillDrawable` 不再叠快照（避免双重模糊压死颜色），着色层从 42% 降到 24%，
  渐变/颗粒/内高光保留。
- 诊断新增「磨砂盘（Dialog 背景模糊）：在/停 + 位置尺寸」。

## 未发布（dev-40，版本号仍 1.03.67 / vc335）
- **取消第二层磨砂盘，胶囊窗自己带模糊**。上一版的 BlurPlate 是另垫一层 Dialog 镜像窗，
  每 80ms 对齐一次，拖动时跟不上、有拖影；面板多行时并集尺寸也会跳。
  现在大胶囊直接用 `Dialog` 承载：`Window#setBackgroundBlurRadius` 由这扇窗自己调，
  模糊随窗口的位置、宽度、高度原生走，不存在第二层窗。
- 两种承载路径收口到 `attachWindow / relayout / detachWindow`：Dialog 建不起来时
  自动退回原生悬浮窗 + BlurPlate 兜底，不会因为 Dialog 抛异常把胶囊弄丢。
- 窗内实时模糊生效后不再跑截屏快门（`GlassSnapshot.startLive` 自检 `nativeBlur` 直接退出），
  着色层维持 24% 薄透；诊断行改为「胶囊窗模糊：Dialog 窗内实时模糊」。

## 未发布（dev-41，版本号仍 1.03.67 / vc335）
- **模糊这条链整理成一条**。之前同时存在五套机制（反射 Transaction、LayoutParams 字段、
  ViewRootImpl 工厂、截屏快照、截屏实时快门、第二层 Dialog 磨砂盘），互相兜底、也互相干扰。
  现在只留一条：
    · 大胶囊 → Dialog 承载，`Window#setBackgroundBlurRadius` 由窗口自己调（真模糊，跟手）；
    · 行内背景 → `GlassPillDrawable(blurBacked=true)`，只画薄着色 + 渐变 + 颗粒 + 描边；
    · Dialog 建不起来 → 退回原生悬浮窗 + 快照磨砂（`GlassPillDrawable(blurBacked=false)`）；
    · 磨砂开关关着 → 纯色圆角。
- 删除：`WindowBlur.kt`（反射三路全死）、`BlurProbe.kt`（探针已验完）、`BlurPlate.kt`（第二层镜像窗，
  拖影的来源）、`BubbleApp.kt` + `HiddenApi`（隐藏 API 豁免被拦，留着只会误导）、
  `GlassSnapshot` 的实时快门整段（整屏 `screencap` 循环、raw 头解析、自拍遮罩）。
- 删除对应设置项（实时背景开关、试一下实时磨砂）与四条诊断行，只留
  「胶囊窗模糊：开（Dialog 窗口自带实时模糊）／关（退回快照磨砂）」。
- 建窗不再等快照就绪（`READY_WAIT_MS` 与 hold-reveal 一起删）：真模糊是系统现算的，没有可等的东西。

## 未发布（dev-42，版本号仍 1.03.67 / vc335）
- 磨砂盘贴合胶囊轮廓。Dialog 承载时模糊轮廓贴着窗表面走，此前窗为触摸余量（两侧 12dp）
  和飞入/纵向动画留白（上下各 40dp）放大过，模糊把这些留白也糊进去，顶出一块比胶囊大一圈的灰板。
  `WIN_PAD_DP`、`SLACK_DP` 置 0：窗宽高收进胶囊本体，模糊只糊胶囊形状；两侧触摸命中仍由
  IslandTouchRegion 按形状收，不靠窗尺寸留死区。飞入/跟手位移可能被表面边缘裁一刀（已接受）。

## 未发布（dev-43，版本号仍 1.03.67 / vc335）
- 磨砂只留一层：材质从「每行各画一块」提到「整扇窗的背景」。
  · Dialog 承载：窗口背景 = GlassPillDrawable(blurBacked=true)，窗口自己模糊 + 自己画着色/高光/颗粒/描边；
    行全部透明，不再各铺一块底色 —— 消掉「一大块板上又贴一排小胶囊」的双层观感。
  · 悬浮窗兜底：同一块材质换成快照磨砂，仍然只有一层。
  · 行间距 6dp → 1dp：多行连成一条长胶囊，圆角固定 29dp（不再按 h/2 撑成椭圆）。
  · 单行时这块就是胶囊本身，尺寸 = 胶囊本体（上一版已把窗口余量归零）。
- 诊断补两行：「胶囊窗矩形」= 承载方式 + 窗 (x,y) w×h + 可见行实际上下沿（屏幕坐标），
  可据此核对模糊盘与胶囊是否对齐；attachWindow 的异常不再被 runCatching 吞掉，失败原因直接写在诊断里。

## 未发布（dev-44，版本号仍 1.03.67 / vc335）
- 只读模糊能力探测，先把这台机器到底哪条 SC/Window 模糊路径可调摸清，不凭旧结论走死路。
  · 探测结果双路输出：App 侧「通知诊断」里必然打出类能力（Transaction/SC/Window/LayoutParams/
    BackgroundBlurDrawable），有窗时再补 ViewRootImpl→SC 与试调结果；宿主诊断里新增
    「大胶囊窗=…｜模糊探测=…」，接管状态栏时大胶囊活在 SystemUI，只有这条链拿得到它的真 SC。
  · 新增 `BlurSweep.kt`：枚举 Transaction 含 blur/radius 的方法、SurfaceControl 的 blur 方法、
    `Window#setBackgroundBlurRadius` 是否存在、LayoutParams 的 blur 字段、
    BackgroundBlurDrawable 剩余方法清单；反射解析 ViewRootImpl 与 SurfaceControl，
    并试调一次 `Transaction#setBackgroundBlurRadius(sc,0)` 只记成败。
  · `MediaIslandView` 暴露 `sweepRoot()`/`sweepWindow()`；诊断页「胶囊窗矩形」下方逐条列出探测结果。
  · 旧结论（ViewRootImpl 无 blur 成员、SC 无 blur 方法、隐藏 API 被拦）与桌面拍到过真模糊存在矛盾，
    以本机诊断 dump 为准复测。

## 未发布（dev-46，版本号仍 1.03.67 / vc335）
- 逐行圆角模糊区域上线（试跑）：一扇窗里把每行各糊成一枚胶囊，不再是一整块矩形板。
  · 新增 `RowBlurRegions`：按 `decorView` 本地坐标算每行矩形（圆角 = min(w,h)/2），
    反射 `Transaction#setBlurRegions(sc, float[][])` 下发；每区 5 个 float = left,top,right,bottom,radius。
  · 区域模式下窗口不再调 `setBackgroundBlurRadius`（两者叠加会变成「整块板 + 几枚胶囊」）；
    行尾缝从 1dp 放到 6dp，各行才看得出是独立胶囊。
  · 新增设置「每行各自一枚胶囊」（默认开）。下发失败自动退回整窗模糊，不会留下没磨砂的黑板。
  · 每 400ms 重下发一次区域，兜住 relayout、行进出场动画期间的位移；窗销毁即停泵。
- 探测补强：`BlurSweep.signatures()` 打出带参数类型的完整签名；`liveTest()` 在活窗上真调
  `setBackgroundBlurRadius(sc,0)` 与 `setBlurRegions`，结果存 `lastLive` 由宿主诊断带回。
- 结论修正（dev-45 dump）：App 进程里 `Transaction` 看不到 blur 方法，是隐藏 API 策略过滤所致；
  同一台机器在 SystemUI 进程里能列出 `setBackgroundBlurRadius / setBlurRegions / setBezierCornerRadius /
  setClientDrawnCornerRadius / setCornerRadius / setShadowRadius`。此前「SC 路已死」的结论作废。

## 未发布（dev-47，版本号仍 1.03.67 / vc335）
- 修 dev-46 的假失败：`getMethod(name, types)` 在隐藏 API 策略下会直接抛 NoSuchMethodException，
  哪怕 `methods` 里列着这个方法。改成从 `methods` 里按名字挑、按参数个数补位再 `invoke`，
  已拿到的 Method 对象不再被这层拦。`setBackgroundBlurRadius` / `setBlurRegions` 都走这条路。
- 修 `surfaceControlOf` 把 `mSurface`（是 android.view.Surface，不是 SurfaceControl）当 SC 返回，
  dev-46 的「参数类型对不上」有一部分是它造成的；现在只认真 SurfaceControl。
- 宿主诊断补「签名=」，把 Transaction 上 blur 方法的完整参数类型打出来（App 进程那行是空的，
  因为方法在 App 里被过滤，这是预期）。

## 未发布（dev-48，版本号仍 1.03.67 / vc335）
- 诊断补强：面板收起后也能看到上次 Dialog 承载失败的原始原因（「承载原因」行）；
  探测补 ViewRootImpl 上含 surface/control 的字段名清单，定位 SC 到底挂在哪个字段。
- 现状梳理：大胶囊面板跑在模块自己的服务进程里，SystemUI 宿主只注入了花/小胶囊，
  所以宿主诊断里「大胶囊窗=无」是预期；该进程反射被隐藏 API 过滤（Transaction 方法=无），
  区域模糊在当前进程能不能走通，取决于 Dialog 能否承载、SC 能否取到。

## 未发布（dev-49，版本号仍 1.03.67 / vc335）
- 大胶囊开始真拆窗：音乐 + 消息并存时，消息行挂进**自己的一扇 Dialog 窗**，
  两行各自带背景模糊，不再共用一块矩形磨砂板。开关沿用「每行各自一枚胶囊」。
  · 新增 `CapsuleRowWindow`：一行一窗（窗高 = 行高 58dp），横向 x / 透明度跟主窗对齐，
    y = 主窗 y + 行高 + 行尾缝；主窗 y 一动（让位、回弹）就跟着挪。
  · 主窗高度在拆窗时只留 58dp；`DockBus.bigPanelHeightDp` 仍报整组总高，小面板让位不变。
  · 消息行独立窗里：点一下打开应用、上滑收起这一行（其余手势仍归主窗）。
  · 消息收掉时把行还回 stack，下次复用。
- 区域模糊（setBlurRegions）在 App 进程永久停用：拿不到 SurfaceControl，隐藏 API 拦死，
  保留也不会生效；逐行胶囊改走多窗这条路。

## 未发布（dev-50，版本号仍 1.03.67 / vc335）
- 快照磨砂换算法：自写的三遍可分离盒式模糊 → 移植 realTimeBlurView2 的 Stack Blur。
  · 新增 `StackBlur`（Mario Klingemann 的 Stack Blur v1.0，原版 FastBlur 的 Kotlin 移植），
    单遍 O(w×h)，观感比盒式柔和、没有方块接缝；alpha 保留原值，不强行刷成 0xFF。
  · 缩略图宽度 240 → 320：模糊半径要跟设置走，太小的图撑不住大半径。
  · 模糊强度终于接上「模糊半径」滑杆：dp 折算到缩略图坐标系（radiusDp × density × 320 / 屏宽），
    夹在 4~60。以前写死 9px×3 遍，滑杆只影响窗级模糊，对快照那条路完全不生效。

## 未发布（dev-51，版本号仍 1.03.67 / vc335）
- 修胶囊四角露出方形模糊板：窗口背景 Drawable 补 `getOutline()`，把圆角矩形 outline 交回系统，
  背景模糊区域按胶囊弧面裁切（AOSP 约定：模糊区域形状跟随窗口背景 Drawable 的 outline）。
  · 消息行独立窗同样把胶囊 Drawable 落到 Window 背景上（原来只挂在内容 View 上，不算数）。
- 修「消息大胶囊先在、点小花弹音乐岛时两扇窗拼一起」：新增 `reconcileMsgWindow()`，
  在每次算窗高前按音乐/消息可见性对齐拆窗状态——音乐后弹出时消息行这时才拆进自己那扇窗，
  音乐收起时再把消息行收回主窗；不再只在消息刚到时拆一次。

## 未发布（dev-52，版本号仍 1.03.67 / vc335）
- 手势跟随窗体：独占一扇窗的那一行（拆窗后的音乐行 / 消息行）横滑、上滑时连窗体一起跟手，
  背景板不再留在原地只挪文字；没过阈值窗体落回起点，划走才撤窗。
- 消息行独立窗补回完整手势：点按打开应用（带诊断事件）、横滑 / 上滑收起，窗体跟手平移与淡出；
  修音乐岛在时新消息胶囊点按没反应的问题。

## 未发布（dev-53，版本号仍 1.03.67 / vc335）
- 行级动画补齐窗体同步：入场左滑、横滑飞出/回弹、上滑收起、没到阈值回弹这几条原语，
  独占一扇窗的行把每帧位移 / 透明度同步推给所属窗体，窗体和 View 一起移动、一起淡出，
  不再出现「文字飞走、背景板留在原地」。
  · CapsuleAnimator 新增 RowWindowSync 回调；共用主窗的行不挂（窗体不能跟着某一行分家）。
  · CapsuleRowWindow 记下基准 x/y，follow() 按行位移改窗体几何与透明度。

## 未发布（dev-54，版本号仍 1.03.67 / vc335）
- 磨砂材质改回 **View 自绘**，不再请系统糊窗口：窗背景透明，每一行自己画一枚胶囊玻璃。
  · 形状彻底归 View 管：圆角是画出来的，四角不会再被系统按矩形 outline 糊成方板。
  · 同一扇窗里多行各画各的，中间 6dp 的缝天然透明，不再需要拆窗防粘连；
    msgSplitWanted 恒 false，少一扇窗、少一层位置/点击同步。
  · 玻璃质感：快照取样 + 上亮下暗 + 斜向反光 + 3% 颗粒 + 内描边高光。
- 「实时」：面板在屏期间按 1.1s（12 张后降到 4s）重拍背景；
  抓拍前把自己那些行 View 的屏幕矩形按左右邻像素横向抹平（punchOut），
  所以不用隐藏窗口也不会把上一帧的胶囊拍进玻璃里。收起后 420ms 再补一张干净的。
- 顺手修 dev-53 的双倍位移：窗体同步生效时把行自身 translation / alpha 归零，
  位移只走一处（窗带行整体走），飞出／回弹／上滑不再「移两倍」。
- 行级入场改成 16dp 提前量 + 淡入（原来按整行宽从屏外推入，窗只有胶囊宽，
  实际会被裁成「从右端擦进来」）。
- 横滑划走整窗后把窗 x/y/alpha 复位，避免留在窗里的其它行跟着停在屏外。

## 未发布（dev-55，版本号仍 1.03.67 / vc335）
- 大胶囊收起动画统一：上滑手动收起 / 自动回缩只做原地淡出（窗和内容一起 alpha→0），
  不再在淡出后再接一段逐行右出。横向右出只保留给「点主体跳应用」。
- 音乐行 / 消息行收起后，下一帧把窗高强制落回目标高度，兜底高度收缩动画被下一次
  刷新打断时残留的空槽。
- dev-55/56：材质从 View 自绘退回**窗口级系统模糊**（dev-53 路线）——
  窗背景用 GlassPillDrawable(blurBacked=true) 只画 24% 薄着色 + 描边，模糊交给系统；
  行背景置空（`refreshRowMaterials()` 在窗口建好后统一刷），不再「窗一块、行一块」叠两层。
  行窗 CapsuleRowWindow 同步恢复窗模糊；不再启动/补拍 GlassSnapshot 快照。
- dev-55/56：修上滑淡出闪烁——淡出只动窗口 alpha 一层，不再同时乘 view.alpha；
  淡出前停掉快照补拍。手势中被压过的 view.alpha 不强行拉回 1，避免先亮一下。
- dev-57：恢复消息行独立窗拆封——音乐行与消息行并存时消息行单独成窗（dev-53 口径），
  不再连成一块长胶囊；拆出后主窗行列表不再计入消息行，避免主窗底部空一条 58dp 槽。
- dev-57：修横滑飞出后原地空壳——主窗跟着行飞出屏外时，结束回调不再把窗拉回原位
  （行已 GONE，拉回会在原位露出一枚只剩玻璃背景的空壳）；只有共用窗/消息独立窗才复位几何。
- dev-57：修上滑二次淡出——行级淡出已把窗 alpha 带到 0 后，收尾动画不再用基准透明度
  兜底回 1，避免整窗从头再淡一遍。
- dev-58：修音乐岛上滑「二次上划」——跟手时窗已被手指推到上面，松手过阈值后
  不再把窗瞬移回起点再上浮，改为从当前位置接着上浮淡出；淡出起点透明度取屏幕真实值
  （跟手阶段根 alpha 已被压低），不再从 1 重新起淡。收起前先把窗 alpha 归零，
  避免 collapse 再整窗淡一遍。
- dev-58：窗口同步接管时把根 View alpha 归 1，透明度统一由窗口承担，
  防止跟手压低过的 alpha 与窗口 alpha 叠乘导致首帧变暗。
- dev-59：玻璃着色从 24% 黑（0x3D）加深到 32% 黑（0x52）——白底上偏白雾的问题。
- dev-59：修音乐岛上滑「卡在半路」——未过阈值回弹时，窗跟过手却只做行级回弹，
  窗被留在偏移位（再被硬落位顶一次）。改为独占窗走整窗回弹（x/y/alpha 一起平滑归位），
  并给回弹期间加标记，跳过重复的硬落位。
- dev-60：默认模糊半径 24→32dp（32% 黑着色保持不动，只提升底图糊度与玻璃质感）。
- dev-60：消息独立窗（音乐岛在场时拆出的消息行）窗体对齐主窗——LayoutParams 完整沿用
  主窗 type/flags/format/x/边距/透明度，只覆盖高度/y/重力；容器裁剪方式改为和主窗一致
  （圆角交给窗背景 outline，不另套默认矩形裁剪）。
- dev-60：独立窗在 show() 之后再补设一次背景模糊半径，规避第二扇窗附着前设置不生效。
- dev-61：消息行不再拆独立小窗（该窗在真机上吃不到系统背景模糊，只剩薄着色，
  和主窗音乐岛深浅完全对不上；且拆窗后主窗只上报 58dp，小面板顶上来压住消息胶囊）。
  统一回一扇窗，音乐 + 消息 = 同一扇窗里两枚各自完整的胶囊。
- dev-61：玻璃改成「窗只提供形状 + 模糊，颜色由每一行自己画」：窗口背景换成
  只带圆角 outline 的透明 Drawable，行背景统一挂 blurBacked 玻璃（32% 黑 + 上下渐变
  高光 + 斜向反光 + 颗粒 + 1dp 描边）。这样两枚胶囊的深浅/高光由同一套常量算出来。
- dev-61：syncWindowHeight 先对齐拆窗状态再算高度，DockBus.bigPanelHeightDp 改为
  上报全部可见行总高，修「新消息大胶囊和应用小胶囊堆叠」。
- dev-62：修「两个大胶囊被一块椭圆窗口罩住」——窗级模糊只能把整扇窗裁成一块形状，
  一扇窗里放两行时模糊区域就是一整条光板。恢复「一行一窗」，让每扇窗的模糊恰好等于一枚胶囊。
- dev-62：胶囊圆角与模糊滑杆解耦——圆角固定按行高一半（真胶囊），滑杆只管模糊强度；
  滑杆调到 5dp 时不会再出现方角胶囊。
- dev-62：进独立窗/回主窗时强制按窗判定行背景（进独立窗先清空行玻璃），
  消除「行快照玻璃 42% 黑 + 窗玻璃 32% 黑」两层叠色导致的深浅不一致。
- dev-62：new 消息先落独立窗再跑左入，避免动画起跑就被搬窗打断；
  上一版反了顺序，行入场会瞬断。
