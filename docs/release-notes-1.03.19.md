# 气泡胶囊 1.03.19（BubbleCapsule 1.03.19 / vc287）

自 1.03.12 之后的一整批更新，重点是**通话胶囊**与**胶囊补位动画**。

## 新增

- **通话胶囊（并入大胶囊面板）**：来电/通话中作为面板第一行（通话 → 音乐 → 下载 → 消息），
  右侧接听、挂断改为矢量听筒图标；接通后多一颗**免提切换**钮，开启时绿底高亮。
  - 免提三层实现：优先点通话通知自带的「免提/扬声器」Action；否则广播到 Xposed 注入的
    系统上下文里调 `AudioSystem.setForceUse(FOR_COMMUNICATION, FORCE_SPEAKER)`
    （普通应用进程被非 SDK 限制挡住，系统上下文才覆盖得了正在进行的电话）；
    最后再退到 `AudioManager.setCommunicationDevice` / `setSpeakerphoneOn`。
  - 动作用通知自带 Action，不需要任何通话权限。
- 三个新矢量图：`ic_call_answer`、`ic_call_end`、`ic_call_speaker`；圆形按钮 40dp。

## 修复

- **补位动画黑边**：行离场后窗口底边先矮一截、圆角行被裁成直边，看起来像「从黑边里钻出来」。
  现在窗口高度与行的上滑走同一条 190ms `DecelerateInterpolator(1.5f)` 曲线，
  补位起跑点改用一次性的 `OnLayoutChangeListener` 读取重排后的真实 `top`，覆盖三种组合：
  大胶囊×大胶囊、大胶囊×小胶囊、小胶囊×小胶囊。小面板在有行补入/摘除时用「列底部临时占位」
  撑住窗口高度，动画结束再收掉。
- **按挂断崩溃**：圆钮监听里 `setOnClickListener { click(); performClick() }` 会自我递归，
  直到 `StackOverflowError`；已改为只回调一次。
- **来电胶囊不显示**：`musicBlock` 被 `addView` 加了两次触发
  `IllegalStateException: The specified child already has a parent`，建窗失败带崩监听进程；
  已去掉重复添加，并给 `showCall` 包 `runCatching`，异常只写诊断。
- **连续来消息时消息行反复左入闪烁**：行已在场时不再重播入场，改为 90ms 压暗 → 换字 → 110ms 回亮；
  只有「行从无到有」才走 260ms 左入。
- **新消息刚出现就被收走**：整组计时统一成「最后一次内容更新 + 停留时长」，
  并加最小驻留 1.2s、收起可撤销 300ms（退场动画期间来的新消息能撤销这次收起）。
- **一直来消息时面板永不收起**：补上**绝对上限** `max(2×停留时长, 6s)`，到点必收，
  且到上限的那次收起不允许被新消息撤销。

## 其他

- 删除废弃的独立通话窗 `CallIslandView.kt`（462 行），通话识别口径只剩 `CallNotify` 一处。
- 新增 `MODIFY_AUDIO_SETTINGS`（普通权限，安装即授权）。

## 校验

- 包名 `com.example.dynamicislandxposed`，versionCode 287，versionName 1.03.19，minSdk 26 / targetSdk 34。
- 签名证书 SHA-256：`58f60ad70062a29fb4d406a56d55b4c4ca25766813f0f48773ab499a70e9ac28`
- APK SHA-256：`2ada7a7f0ad1f5654aec8a49ab838ec9e52382a340cfcbd38110e3fc275714e0`（3,243,278 字节）
