# BubbleCapsule — 气泡胶囊

**An LSPosed module for Flyme.** 把 Flyme / 小米 HyperOS 那种「顶部胶囊」形态做进通知、音乐、下载、通话和导航实况里的 Android 模块。
同时具备两条运行路径：

- **App 自绘悬浮窗**：只靠通知使用权 + 悬浮窗权限，不注入系统，标准 Android 部分可直接跑；
- **LSPosed 注入 SystemUI**：在已 Root / LSPosed 的 Flyme 上接管状态栏宿主窗口、私有实况协议与导航取数。

> 当前版本：1.05.12（vc512）｜包名 `io.github.wangyuan15.bubblecapsule`｜minSdk 26 / targetSdk 34

## 功能

- **通知收纳**：按应用归组进队，花形停靠图标上显示未读数，点花轮播；点击胶囊按通知 PendingIntent 跳回原应用。
- **音乐胶囊**：MediaSession 全局监听，封面 / 标题 / 副标题 / 播放控制；可自动弹出、可手势下滑收起、可滑动切换曲目。
- **下载 / 通话胶囊**：进度与计时同步，上滑收起，不进小胶囊堆叠；通话行置顶，接听/挂断为听筒图标，接通后可切免提。
- **导航实况**：高德 Link 取数 + 转向图标探测；同一应用只留最新一条；实况状态栏让位。
- **设置两级面板**：一级分组卡片 → 二级页，整页横幅左右推移；滑杆、开关、诊断弹窗均自绘。
- **诊断**：通知监听状态、胶囊归属应用（完整名字 + 包名 + 分身 user）、窗口树、事件链路、顶部结构抓帧。

## 目录结构

```
app/src/main/java/com/example/dynamicislandxposed/
├── MainActivity / IslandPositionActivity   设置面板与位置调整页
├── IslandOverlayService                     悬浮窗总服务
├── DockBus                                  本地兜底花窗（消息 / 音乐停靠）
├── IslandView / MediaIslandView            消息胶囊窗 / 音乐胶囊窗
├── BigCapsulePanelHost                      大胶囊面板宿主
├── IslandNotificationListener               通知使用权监听（不依赖 Xposed）
├── IslandInbox / IslandPrefs                收纳队列与配置持久化
├── LiveNavCapsule / LiveMediaCapsule        导航 / 音乐实况胶囊
├── AmapLinkNav / AmapIconProbe              高德 Link 绑定与转向图标探测
├── DynamicIslandHook / IslandXposedEntry    LSPosed 入口与 SystemUI hook
├── IslandSystemUiHost / IslandBridge       宿主窗口与跨进程桥接
├── RomCompat / RootShell / IslandTapDiag     ROM 适配 / root 命令 / 诊断记录
├── Ui / IslandSlider / FlowerView          自绘控件（配色、滑杆、花朵）
└── docs/                                    历史取数分析备忘
```

## 构建

环境要求：

- JDK 17
- Android SDK 34（build-tools 34.0.0）
- Gradle 8.7（可用系统 Gradle 或补一份 `gradle-wrapper`）

```bash
# 1. 写本机 SDK 路径（不入库）
echo "sdk.dir=/path/to/android-sdk" > local.properties

# 2. 只校验编译
gradle --no-daemon compileReleaseKotlin

# 3. 出未签名包
gradle --no-daemon clean assembleRelease
# 产物：app/build/outputs/apk/release/app-release-unsigned.apk
```

签名证书不随源码分发：请自行生成 keystore，再用 apksigner 或 `gradle signingConfig` 配置；
`module.prop` 的 `version` / `versionCode` 必须与 `app/build.gradle.kts` 一致，preBuild 会校验。

## 安装与授权

1. 安装 APK；LSPosed 用户在管理器里启用模块、作用域勾选 SystemUI（Flyme），重启作用域。
2. 授予 **通知使用权**：设置 → 通知与控制中心 → 通知使用权。
3. 授予 **悬浮窗（显示在其他应用上层）** 权限。
4. 进「应用接管」勾选要收纳的应用；默认只接管微信。

## 已知限制

- 未 Root / 无 LSPosed 的 ROM（含多数 HyperOS / MIUI）上，状态栏宿主窗口、私有实况协议、导航 Link 取数对不上，只能用 App 自绘悬浮窗部分。
- 悬浮窗做不了真背景模糊；委托推送的通知在部分 Flyme 版本上可能撤不掉。
- 高德 payload 不直接给图标本体，转向图标靠命中探测，命中率因版本而异。

## 说明

本仓库不含历史 APK、签名证书、`local.properties` 与构建缓存；`refs/` 下克隆来的参考工程未收录。

## License

MIT License，见 [LICENSE](LICENSE)。

## 致谢与第三方声明

编译期依赖、参考项目及其许可证见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

特别感谢：`1enmon/flymebobo-next`、`rikumi/flyme-mod`、`shenymo/FlymeStatusBarSizer`、
`sisjxj/FlymeIsland`、`NymphQAQ/mback-for-coloros`、`xuanshenikun/flycaps` 协议文档与 HyperCar
在窗口层级、通知反射、实况协议和动画交互上的公开参考；基础组件来自 AndroidX 与 libxposed API。
