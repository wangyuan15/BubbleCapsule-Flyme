# 参考：高德导航结构化取数（HyperCar LinkSDK 路线）

仓库：https://github.com/fw867/hypercar ｜ 本地副本 `refs/hypercar`
关键文档：`docs/NAVIGATION.md`、`docs/MAP-PROVIDERS.md`
关键代码：`app/src/main/java/io/github/hypercar/navigation/`（AmapLinkProbe / AmapLinkNavigation / LinkEnvelope / LinkPayload / NavigationCue）

HyperCar 本身是手机→CarPlay 车机投屏，但它的导航取数链路对我们价值最大：**不用 Xposed 注入、不用 root，普通 App 直接 bindService 拿高德结构化导航数据**，真机已验证（作者 594–599 版本时在本机跑通，收到左转 38 米、右转 22 米等真实更新）。

## 为什么这条路比 FlymeArk 好

| | FlymeArk | HyperCar |
|---|---|---|
| 取数方式 | 注入高德进程 hook 内部类/TextView/TTS | bindService 官方 Link SDK AIDL |
| 稳定性 | 类名随版本漂移，高德升级易废 | 服务接口 + 自描述 JSON，韧性高 |
| 数据完整度 | 转向/距离靠文本网拼 | maneuverID、段距离、剩余全程、剩余时间、当前/下一路名、车道 |
| 权限 | LSPosed 作用域 + 注入 | 只需「关联启动」+ 地图已启动 |
| 合法性 | 改机注入 | 官方文档接口（AIoT Link SDK） |

官方接口文档：https://lbs.amap.com/api/aiot-sdk/guide/strong-ties/amaplinkclient-api

## 协议实现要点（可直接照抄）

### 1. 绑定

```kotlin
Intent("com.autonavi.minimap.service.NAVIGATION_SERVICE").setComponent(
    ComponentName("com.autonavi.minimap",
        "com.amap.bundle.wearable.connect.glass.AmapLinkService"))
context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
```

- 控制接口描述符：`com.amap.linksdk.aidldefine.ILinkSdkControl`
- 回调接口描述符：`com.amap.linksdk.aidldefine.ILinkSdkCallback`
- transact code：1=authenticate，2=发命令，3=registerListener（写回调 Binder），4=unregister
- authenticate 返回 JSON：`status=success`，`data.token`（后续查询用，不要落日志）
- 回调 code：1=`onAmapCallback(String)`，2=`onAmapCallbackWithFd(String metadata, ParcelFileDescriptor fd)`
  - **真实 AIDL 布局是「字符串 metadata + FD」**，早期版本漏读字符串导致大包截断（实测收到 160620 字符大包）
  - 回调里要校验 `Binder.getCallingUid() == 高德 uid`，否则丢弃

### 2. 解封装（`LinkEnvelope`）

原始字符串可能是 JSON `{encrypted:true, content:"..."}`，否则是 base64：

```
[int idSize][id][int keySize][key][12字节 nonce][AES-GCM 密文]
AES/GCM/NoPadding，AAD=id，tag 128
→ 明文 JSON，若只有 {"data":"..."} 则取内层
```

key 随消息自带（不是授权凭证），解完立即 `key.fill(0)`。

### 3. 大包分片（`LinkPayload`）

明文可能是 `begin_transfer / chunk_data / end_transfer` 三种 JSON，按 transferId 组块（上限 4MiB、128 片、10s 超时），也可直接走 FD 读流。

### 4. 业务解析（bizType=113）

外层 `{bizType:113, datas:[{type, data}]}`，`datas` 可能是对象、JSON 字符串、URL 编码串，用 `LinkJson.objectValue` 逐层剥。

- **type 4 引导**：`curManeuverID`、`segmentRemainDist`（到本段末距离，米）、`nextRouteName`、`curRouteName`、`routeRemainDist`（到终点，米）、`routeRemainTime`（秒）
  - `segmentRemainDist` 才是「前方多少米转弯」，`routeRemainDist` 不能当转向倒计时
- **type 14 车道**：`laneCount`、`backLane[]`（可行动作）、`frontLane[]`（推荐动作），255=不推荐；按高德 LaneAction 编码
- **type 5 转向变化**：`maneuverID`，新方向先到时不沿用上个路口距离/路名
- **type 100/200 结束**：200 带 `isArrived`；手动退出也会发 200
- **type 7 导航模式**、type 3 路线事件、type 18 模式，只做诊断
- 注册成功后可用 authToken 发 `cmd=7 / cmd=5` 请求一次关键引导刷新与结构查询

### 5. maneuverID → 转向

2 左转、3 右转、4 左前方、5 右前方、6 左后、7 右后、8 掉头、9 直行、11 进环岛、12 出环岛、19 掉头、20 顺行。未知 ID 不画箭头。

### 6. 生命周期

- 绑定失败重试：最多 8 次，间隔 2s 起线性增长至 15s；注册成功清零；真正启动地图时重置预算
- 15 秒没有 type 4 更新 → 视为旧提示失效（清箭头）
- 结束态（type 100/200）优先于旧的通知；到达后再收尾 2 秒内的迟到样本要丢掉
- 旧绑定的回调不能写入新连接（每次绑定一个 generation token）
- 地图进程重启 / force-stop 会断连，需有界重绑；退出时注销 + 解绑 + 关掉待处理 FD

## 对我们模块的落地方式

- 主体跑在我们自己的 App 进程（就是通知监听服务所在进程），不需要 Xposed 注入、不需要 SystemUI 作用域。
- 新增 `AmapLinkNav.kt`：绑定/解封装/解析三件事照抄思路，产出一个 `NavSnapshot(maneuver, segmentMeters, remainDist, remainSec, curRoad, nextRoad, lanes, state)`。
- `IslandNotificationListener` 导航分支改为**结构化优先、通知兜底**：Link 有 state=1 的快照就用它算「预计 HH:mm 到达 / 距目的地 5.7km · 9分钟」，没有再退回现有 `NavNotify` 正则。
- ETA 用 `now + routeRemainTime` 换算成本地时间，比通知里的「预计 21:35 到达」更稳。
- 转向指令可放到第二行前缀：`右转 · 距目的地 5.7km · 9分钟`（或第一行 `右转 300 米`、第二行 `预计 21:35 · 剩 5.7km`，具体排版待定）。
- 需要「关联启动」权限（Flyme 后台拉起高德服务）；地图没启动过时绑定会失败，按有界重试等下一次导航启动。

## 百度地图的边界（HyperCar 也没有做到）

- HyperCar 只用百度做**投屏画面来源**：`com.baidu.BaiduMap/com.baidu.hicar.HiCarWelcomeScreen`，UCAR action/category + screenMode=1；没有任何导航数据解析。
- 文档明确写「检查过高德 17.02.0.2010、百度 22.1.20 接口不能证明具备通用读写能力」。
- 百度侧唯一结构化线索是 CarLife SDK 的 HUD 消息 `0x10030`（action/nextTurn/roadName/totalDistance/remainDistance/turnIconData），但有渠道白名单 + `isSubSubscribeHud` 门闸，且要在 CarLife/CarWith 会话里才发，不适合我们这种独立模块。
- 结论：百度继续走通知正则（现有 `NavNotify`），短期内没有可用的免注入结构化出口。

## 风险

- Link SDK 服务对「关联启动」敏感，Flyme 上可能被限制；需要真机验证 bind 是否 bypass 限制。
- 高德若关闭兼容客户端策略，authenticate 可能被拒（策略开关在服务端/本地配置，会随版本变）。
- 解密与分片逻辑照抄要注意不记录 token/道路原文，避免日志泄露。
- 高版本 Android 的 bindService 参数与手写 Parcel 变体不一致，必须用标准 `ServiceConnection` + `transact(code, request, reply, 0)`。

## 附：SKIT.FlurlHttpClient.Baidu 为什么不能用

`https://github.com/fudiwei/DotNetCore.SKIT.FlurlHttpClient.Baidu` 是 .NET 的 HTTP SDK，
封装的是百度**开放平台 Web 服务 API**（百度地图开放平台的地点检索/地理编码/路线规划，以及智能小程序、翻译、云推送）。
特征是：

- 服务端 REST 调用，必须有 AK/SK，按 QPS 计费，跑在服务器不是手机上；
- 只能「你给起点终点，它算一条静态路线」——拿不到手机上百度地图**正在进行的那次导航**的状态（当前转向、已走/剩余、偏航、实时路况）；
- 语言栈是 C#/.NET，和本模块的 Kotlin/Android 完全不通。

所以它在胶囊里没有用武之地：我们缺的不是「怎么算路线」，而是「百度地图 App 里那次导航现在到哪了」。
要用这条，除非改成我们自己做导航（自己定位、自己重算路线、自己播报），那是另一个产品，不是通知胶囊。

百度侧可行的方向仍是：① 通知文案 + RemoteViews 正则（现状）；② 真机上 dump 百度地图的 exported 组件，
看它有没有类似高德 Link 的导航 AIDL（目前无任何公开资料，hypercar/FlymeArk 都没碰过）；
③ CarLife/CarWith 的 0x10030 HUD 消息（有渠道门闸，不适合独立模块）。
