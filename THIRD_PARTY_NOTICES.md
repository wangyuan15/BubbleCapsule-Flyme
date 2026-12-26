# 第三方许可与致谢

本仓库源码以 **MIT License** 发布（见根目录 `LICENSE`）。下列组件在编译期被引用，
下列上游项目在窗口层级、通知反射、实况协议、动画交互等方面被参考；按各自许可在此声明。

## 一、编译期 / 随包分发的组件

### AndroidX（Apache License 2.0）

| 构件 | 版本 |
|---|---|
| androidx.core:core-ktx | 1.13.1 |
| androidx.appcompat:appcompat | 1.7.0 |
| androidx.recyclerview:recyclerview | 1.3.2 |

- 出处：[Android Jetpack / AndroidX](https://developer.android.com/jetpack/androidx)
- 许可全文：[Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0)

### libxposed API（API 102）

- 文件：`app/libs/libxposed-api-api102.jar`，`compileOnly`（仅编译期引用接口声明，不随运行期链接分发）。
- 出处：LSPosed 生态的 `io.github.libxposed:api`；运行时接口由用户设备上的 LSPosed 或兼容框架提供。
- 入口实现见 `IslandXposedEntry.kt`。

### 经典 Xposed API（legacy stub，当前未使用）

- 文件：`app/libs/api-82.jar`。
- 出处：rovo89 Xposed 框架的经典接口声明（`de.robv.android.xposed`）。
- 当前源码已不再 import 该包；此 jar 仅作为历史遗留保留，未参与编译产物的运行期依赖。

## 二、参考与借鉴的上游项目

除第一部分的接口 stub 外，本仓库没有整体搬运上游源码文件；下列项目提供了窗口层级、
通知反射、实况协议字段、手势与动画语言上的思路或对照，相关实现均按本仓库结构独立编写。

| 项目 | 许可 | 参考内容 |
|---|---|---|
| [1enmon/flymebobo-next](https://github.com/1enmon/flymebobo-next) | GPL-3.0 | SystemUI 作用域入口、通知收集 hook、RemoteViews 点击意图反射、推送副本去重、Freeform 小窗参数、通知撤回手法对照 |
| [1enmon/flymebobo（煤气泡）](https://github.com/1enmon/flymebobo) | GPL-3.0 | SystemUI 作用域与只读收纳思路来源；其 README 另提及 Flyme 灵动岛 `dev.shiyi.flymeisland`（作者拾忆） |
| [rikumi/flyme-mod](https://github.com/rikumi/flyme-mod) | MIT | 把视图 addView 进状态栏 View 树、按包名分发 hook 的思路 |
| [shenymo/FlymeStatusBarSizer](https://github.com/shenymo/FlymeStatusBarSizer) | MIT | 悬浮窗类型重试、`token=Binder()`、`setTrustedOverlay()`、挖孔避让等窗口做法对照 |
| [sisjxj/FlymeIsland](https://github.com/sisjxj/FlymeIsland) | GPL-3.0 | Flyme 私有小窗必须由 SystemUI 进程发起的权限对照 |
| [NymphQAQ/mback-for-coloros](https://github.com/NymphQAQ/mback-for-coloros) | 未声明许可（默认保留所有权利） | 设置页菜单的按压反馈、错峰出现与轻量动效语言参考；未复制其代码 |
| [xuanshenikun/flycaps](https://github.com/xuanshenikun/xuanshenikun-flycaps) | 未声明许可 | Flyme 实况通知子 Bundle 字段协议（`protocol.md`）逐字段对照 |
| [EX3124/ClassicPanel](https://github.com/EX3124/ClassicPanel) | 未声明许可 | Flyme 状态栏 / 控制中心视图结构对照 |
| [Qyin24/qyin-liquid-glass](https://github.com/Qyin24/qyin-liquid-glass) | Android 部分 MIT；其余 GPL-3.0 | dev-1036 仅参考其 `assets/android/` 的液态玻璃光学与指尖光晕思路：定向主高光、背光侧次级反光、清透度（clarity）和 `glint` 跟随触点；按本仓库结构用 Kotlin 独立重写，未复制其 Java 源码，也未引入 GPL 的 Skill/文档/脚本 |
| HyperCar（`refs/hypercar`，本地参考副本，未入库） | GPL-3.0 | 车载导航结构化取数与通知文案分析备忘；未引用其源码 |

### 关于 GPL 项目的说明

上表中 flymebobo-next、flymebobo、FlymeIsland、HyperCar 为 GPL-3.0 项目。本模块对它们的使用
仅限于思路、反射手法、协议字段与结构上的对照，未复制其受 GPL 保护的源码；本仓库自身代码以 MIT
发布。如果后续发现有代码片段直接来自上述 GPL 项目，应在对应文件头标注出处并重新评估许可证兼容性。

### Qyin Liquid Glass MIT 声明

> Qyin Liquid Glass — Android assets (`assets/android/`), Copyright (c) 2026 Qyin24, SPDX-License-Identifier: MIT.
>
> MIT 许可允许使用、复制、修改、合并、发布、分发、再许可及销售软件副本，前提是在所有副本或重要部分中保留版权声明与许可声明。本仓库仅参考其 Android 光学/交互思路并独立实现，完整许可见 <https://github.com/Qyin24/qyin-liquid-glass/blob/main/LICENSE-MIT>；该仓库其余内容按其 GPL-3.0 许可处理，本仓库未复制。

## 三、致谢

感谢 Flyme 生态下所有把系统界面拆出来研究的开发者；感谢 AndroidX 与 LSPosed 生态提供的基础组件，
感谢各位上游作者在通知收纳、胶囊形态、实况协议与导航呈现上留下的公开资料。
