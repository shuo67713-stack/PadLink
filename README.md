# PadLink v3.2.0 — 双安卓平板苹果式无缝跨屏键鼠（零投屏）

**不共享屏幕、不传视频流、不要接收器、不要电脑、免 Root**：两台平板各自显示自己的原生大屏，一套蓝牙键鼠通过 5GHz 局域网/热点无缝划过屏幕边缘直控另一台平板（延迟 1~3ms）。

## 一、v3.2 核心特性
1. **苹果“通用控制”式边缘无缝划屏（零投屏、主控不黑屏）**：
   - 主控连线后退回桌面正常看视频、笔记、网页；
   - 鼠标划过右侧（或左侧）边缘自动对齐垂直高度进入被控平板，主控屏幕依然完整可见；
   - **四角防误触保护区**（主控上下 `24dp`、被控返回边上下 `12dp`）+ **双向拖拽防误跳**（按住鼠标左键拖拽选区撞边绝不误切屏）；
   - 触发条宽度：主控 `3dp`、被控返回条 `5dp`（最小 `6px`），与 README 旧版 72dp 描述不同，已按 v3.1 实际代码更新；
   - 往回划边、手指轻点主控屏或按 `Ctrl + Alt + Q` / `Ctrl + Alt + Space` 立即切回；远控时按 `Ctrl + Alt + V` 一键同步剪贴板。
2. **硬核键鼠与内核级可靠性（融合开源最佳实践）**：
   - **防输入法抢键**：根视图 `dispatchKeyEventPreIme` 拦截物理键盘，避免搜狗/ColorOS/Gboard 吞掉原始键码，并支持 >6 键溢出的 6KRO 队列。
   - **16-bit 相对鼠标 + 完整 `/dev/uhid` 事件排空**：后台守护线程应答内核 `GET_REPORT`/`SET_REPORT` 防止驱动阻塞，支持高速甩鼠与多模蓝牙鼠（兼容带摇杆标志位的鼠标/键盘套触控板）。
   - **ColorOS 防冻结 + 自愈重连**：被控端 1×1 透明悬浮保活提升进程优先级防墓碑冻结；串行化 Shizuku Provider 规避并发竞态；5 秒 Shizuku 绑定自愈重试；6.5 秒心跳看门狗与外设拔出自动全键释放，杜绝卡键。
   - **无障碍零依赖**：仅复用 Shizuku，不申请 `AccessibilityService`，降低被银行/反诈风控拦截的概率。
3. **离线扫码直连（零 GMS 依赖）**：
   - 被控端启动后生成包含全部本机局域网/热点 IP 的二维码，主控端一扫秒连，Wi-Fi 抖动自动重连。
4. **v3.0 无线扩展桌面（独立入口，与键鼠模式互斥）**：
   - 主控扫码连接第二屏（证书指纹固定 + 一次性随机口令 + TLS，`PLD3` 协议），视频与光标拆为两条独立连接避免队头阻塞；
   - 支持多档等比分辨率、HEVC 优先/AVC 兼容、三档画质（默认「高刷均衡」）、沉浸式点对点全屏与矢量光标；
   - 支持从应用列表打开/移入任务，以及优先迁移 ColorOS 悬浮小窗的任务甩屏。
5. **v3.1 去蓝线与苹果式无缝跨屏重构**：
   - 彻底移除捕获窗口的蓝色边线与首次自动弹窗；`DeskCapture` 三级透明捕获（3dp 窄边 → 原地升级全屏悬浮 → 透明 Activity 回退）；
   - 入场内缩 + 120ms 防回弹 + 推进阈值返回 + 拖拽锁定 + DPI/灵敏度/自然滚轮 + 触控板双指滚动。
6. **v3.2 全局热键与一键甩屏**：
   - 通过 Shizuku UID 2000 内纯 Kotlin `Os.open/Os.pipe/Os.poll/Os.read` 直读 `/dev/input/event*`（零进程、零 JNI、零无障碍），仅打开键盘节点并按能力位过滤；
   - 全局快捷键 `Ctrl + Alt + →/←` 将主屏应用或小窗甩到第二屏，`Ctrl + Alt + M` 一键来回；`DeskActivity` 也提供「一键甩入/甩回」按钮；
   - 捕获态仍维护修饰键状态但屏蔽重复派发；断连蓝牙键盘自动清修饰键；连续打开失败 3 次后 15s 退避自愈；
   - 部分 ROM 封锁 `/dev/input` 时自动退回扩展页按钮操作。

## 二、3 步上手
1. **拉直连网络**：一台平板开 5GHz 热点，另一台连热点（或同连 5GHz Wi-Fi）。
2. **两台平板都开启顶部「悬浮窗权限」**（用于边缘隐形感应条与被控端防冻结保活）。
3. **被控端**开 Shizuku → 点「启动被控端」展示二维码；**主控端**点「扫码直连」扫一下即可回桌面正常使用，鼠标直接划边跨屏。

## 三、ColorOS（OPPO / 一加）避坑
- 如遇 Shizuku 绑定或 UHID 启动报错，在被控平板 `开发者选项` 底部打开 **「禁止权限监控」**（新版中文如被隐藏，临时切系统语言到 English，打开最底部 `Disable system optimization` 后再切回中文，状态会保留）。
- 全局热键依赖 `/dev/input` 读权限；若 ROM 拦截，扩展页的「一键甩入/甩回」按钮仍可用。

## 四、构建与测试
- 环境：JDK 17、Android SDK（compileSdk/targetSdk 35、minSdk 28）、Gradle 8.10.2。
- **CI**：`.github/workflows/build.yml` 在 push / PR 到 `main`/`master` 时运行 `gradle :app:testDebugUnitTest :app:assembleDebug`，并上传 `PadLink-debug-apk`（`app/build/outputs/apk/debug/app-debug.apk`）。
- **本地构建**：仓库目前只有 `gradle/wrapper/gradle-wrapper.properties`，**没有 `gradlew` 与 wrapper jar**；CI 通过 `gradle/actions/setup-gradle` 提供 Gradle，本地请用 Android Studio 或已安装的 Gradle 8.10.2 执行：
  ```sh
  gradle :app:testDebugUnitTest :app:assembleDebug
  ```
  不要直接执行不存在的 `./gradlew`。
- **单元测试**：`app/src/test/java/com/padlink/app/` 下 `SessionIoTest`、`ProtocolAndHidTest`、`DeskWireTest`；纯 JVM 逻辑不依赖 Android 设备，执行 `gradle :app:testDebugUnitTest` 即可。
