# 兼容性状态

> 结论先行：VT 0.1 是**可运行原型**。它已经打通“免 root 导入 → 模块加载 → Guest 多 Activity”，
> 在 **NewPipe / Telegram** 上完成真实应用验证；在 **Android 16 arm64 真机**上，**抖音 40.7.0** 可进入推荐流、
> 播放视频并加载 Xposed 模块，**番茄小说 / 红果免费短剧 7.4.1.32** 可自然启动、完成隐私同意并浏览推荐流。
> 但两者打开正文时会收到服务端 `ILLEGAL_ACCESS`（code 110），界面提示“当前版本不安全”，
> 属于服务端防盗版/风控，当前无 root 容器无法可靠绕过；抖音短信登录的验证码页也仍待用真实手机号复测。
> 下表是实测或代码审查后的状态，不是宣传口径。

## 1. 需求对照

| 需求 | 状态 | 证据 / 说明 |
| --- | --- | --- |
| 免 root | ✅ | 全程使用普通应用 UID；无 su、无 Zygisk、无系统镜像修改 |
| 不修改原安装包 | ✅ | 只复制 base/split APK 到私有目录；真机原包不变 |
| 向应用加载 Xposed 模块 | ✅（legacy API） | 示例模块在示例应用与 NewPipe 中均实际命中 Hook；`handleLoadPackage` 早于 `Application.onCreate` |
| 在框架内打开导入的应用 | ✅ | Guest `LoadedApk/Application/Resources/Activity` 真实运行；NewPipe 主界面、抽屉、设置页可导航 |
| 随真机应用更新而更新 | ✅ | 实测示例应用 v1.0→v12.0；复制新 APK、版本记录更新、数据目录与模块选择保留 |
| 轻量化 | ✅ | R8 + ABI 分包 + 资源裁剪后约 **2.8 MB/ABI**（releaseTest），通用包约 4 MB |
| 兼容主流 Android 版本 | ⚠️ | minSdk 28；Android 15 x86_64 模拟器与 **Android 16 arm64 真机（HyperOS）** 均有验证；Android 9–14 未逐一实测 |
| 兼容主流 Xposed 模块 | ⚠️ | 兼容 legacy API 82 的常见反射 Hook；资源替换、新版 libxposed API、模块 prefs 写入不完整 |
| 真实第三方应用 | ✅（主进程） | NewPipe 0.29.1（主界面/设置/Service/模块注入）；Telegram 13.1.0（引导/手机号/代理设置/原生库/权限） |
| 兼容主流应用（抖音/番茄等） | ⚠️ 部分 | 抖音 40.7.0：推荐流/视频/模块/跨进程 Service；红果短剧：首会话推荐流+短剧播放；番茄小说：首会话推荐流/书籍详情+**正文可读**（屏蔽 Metasec 反 Hook 采样后，见 3.6.4）。干净对照确认：官方直装同机正常，而 Guest 首请求即可能被服务端 `ILLEGAL_ACCESS`（110）拒绝并弹盗版 Toast（3.6.5）。红果真机 198****7451 登录已通过且重启持久（3.6.15）；商城 ecom 已修复（3.6.16）；福利/金币与评论输入法已修复（3.6.17）；MuMu 修复版被检测；支付/长稳未验证 |
| 不含游戏 | ✅ | 导入列表过滤 `CATEGORY_GAME` 与系统应用；未做游戏兼容 |

## 2. 已验证矩阵

| 项目 | 结果 |
| --- | --- |
| 设备/系统 | Android 15（API 35）x86_64 模拟器；**Android 16（API 36）arm64 真机（Xiaomi HyperOS）** |
| 框架 ABI | x86_64 模拟器实测；**arm64-v8a 真机实测（抖音/番茄导入）**；armeabi-v7a 构建但未实测 |
| 示例 Guest | `io.vt.sampleapp` v17，4 个 Activity、自定义 Application、Provider/Service/静态 Receiver/原生库/Activity 结果回调 |
| 示例模块 | `io.vt.samplemodule`，legacy `IXposedHookLoadPackage` |
| 实例方法 Hook | ✅ 示例应用 UI 显示 `| hooked=true` |
| 静态方法 Hook | ⚠️ 安装成功，但示例中的短静态方法被 ART 内联，UI 未体现；需要 deopt 调用方 |
| 多 Activity | ✅ 示例应用 `SecondActivity`；NewPipe 设置页、视频设置页 |
| Guest 子进程 Activity | ✅ 示例 v15 `:remote` → `:g1`；独立 Application/模块加载、同数据目录 |
| Guest 跨进程 Service | ✅ 宿主 StubService + Binder 透传；抖音 `KeepPushLaunchService`、`WsChannelService` 实际在 `:g1` 启动/绑定 |
| Android 16 arm64 真机 | ✅ 抖音 40.7.0 导入/推荐流/视频；native Hook 需跳过 near-branch trampoline、MarkVisiblyInitialized、RegisterNative |
| 抖音真机基本可用 | ✅ 匿名推荐流、视频播放、跨进程 Service、Xposed 模块注入（VT MODULE ACTIVE 浮层）；短信登录滑块后的验证码页待真实手机号复测 |
| 番茄小说 | ✅ 启动→隐私同意→书城推荐流→书籍详情→**正文阅读**（全新 Guest 数据 + Metasec 采样屏蔽，实测连续翻页/换书）；风险状态滞留时会被 `当前版本不安全` 整体拦截 |
| 番茄免费短剧（红果） | ✅ 启动→隐私同意→推荐流→短剧播放→切换下一部；`FATAL EXCEPTION`=0；部分子接口（如特定筛选 tab）仍会零星返回 `ILLEGAL_ACCESS` |
| Application 启动时序 | ✅ Guest Application 在首个 Activity 构造前创建，匹配真实进程启动 |
| activity-alias 启动入口 | ✅ 保留 alias 组件语义（应用据此判断闪屏/初始化），实例化时映射到 `targetActivity`（抖音 `splash.SplashActivity`、番茄 `SplashActivity`、Telegram `DefaultIcon`） |
| Activity 结果回调 | ✅ 示例 v17：`startActivityForResult` → `Guest Activity result: req=1001 res=-1`，页面显示 `result-ok`；Guest Activity 不再被替换为宿主 Application |
| 更新 | ✅ 示例应用 v1.0 → v12.0；数据目录与模块作用域保持 |
| 模块作用域 | ✅ 开启/关闭只作用于单个 Guest；NewPipe 与示例应用互不影响 |
| Guest Provider | ✅ 本进程安装 + 本地 Transport 路由，示例 `providerReady=true, queryCount=1` |
| 系统 Provider | ✅ 宿主 attribution 后 Settings/PhoneWindow 正常 |
| Guest Service | ✅ 示例 Service start/bind；NewPipe `PlayerService` 在 `:g0` 内创建 |
| 原生库 | ✅ Guest `System.loadLibrary` 加载 `libsample.so`，JNI 返回 `native-ok` |
| 动态/静态广播 | ✅ 示例 `broadcast count=1..3`、`static receiver=1..2`；仅主进程 Receiver |
| 跨应用广播 | ⚠️ 已注册 action 被包定向，外部应用隐式广播语义受限 |
| 元数据/签名 | ✅ `meta=meta-ok`, `signers=1` |
| 通知渠道 | ✅ Guest `NotificationManager` 重映射到宿主，NewPipe 启动不再因 `createNotificationChannels` 崩溃 |
| Toast | ✅ `Toast$TN` 包名/Context 宿主化 + `INotificationManager$Stub$Proxy.*Toast*` callingPackage 重写；修复 Guest `ToastUtils` 触发的 `SecurityException` 进程崩溃（见 3.6.4） |
| 真机身份一致性 | ⚠️ 已伪造：真实安装 APK/原生库路径、codePath/resourcePath、首次安装/更新时间、进程 cmdline/comm、`getRunningAppProcesses`、`getRunningTasks/getAppTasks`、从 PM/UID 列表中隐藏容器包；仍未伪造：guest dataDir、内核 UID、`/proc/self/maps` 中的容器/Xposed 库 |
| 明文 HTTP | ✅ 宿主允许 cleartext，修复番茄系 CDN `CLEARTEXT communication ... not permitted` |
| 服务端防盗版 | ⚠️ Metasec 的**本地反 Hook 采样**已屏蔽，正文可读；服务端风险状态仍会滞留在部分会话，`ILLEGAL_ACCESS` 无法从本地彻底消除 |
| 运行时权限 | ✅ `requestPermissions` 按宿主真实授权自动回调；撤销宿主通知权限时 NewPipe 收到 DENIED 且不崩溃 |
| PendingIntent | ✅ Guest 创建改用宿主身份；Activity 目标改走占位 Activity |
| MediaSession | ✅ `MediaSessionManager.createSession` 使用宿主上下文，NewPipe PlayerService 初始化成功 |
| JobScheduler | ✅ 镜像到宿主真实调度（StubJobService0/1，同步/异步/周期/取消/查询）；OEM 自启动策略可能拦截进程死亡后的任务冷启动 |
| 前台服务/通知 | ✅ 真实通知展示、点击回跳 Guest、`stopForeground`/停止容器取消；无 AMS 前台服务语义/oom 提升 |
| R8/ABI 分包 | ✅ releaseTest 2.8 MB/ABI，示例应用全链路复测通过 |

## 3. 真实第三方应用：NewPipe 0.29.1

导入 `org.schabi.newpipe`（13 个 Activity、4 个静态 Receiver）后直接启动，依次修复了：

1. **外部存储**：`getExternalCacheDir/FilesDir` 等改为返回 Guest 私有 `external/` 目录，避免
   `StorageManager.getVolumeList` 的包归属校验；
2. **通知渠道**：Guest `NotificationManager` 的所有调用重映射到宿主实例，`createNotificationChannels` 不再抛
   `Package org.schabi.newpipe is not owned by uid ...`；
3. **应用语言**：`LocaleManager.getApplicationLocales/setApplicationLocales` 在 Guest 内返回空 LocaleList / no-op；
4. **PendingIntent**：`getActivity/getActivities/getBroadcast/getService/getForegroundService` 把 Context 换成宿主，
   Intent 内的 Guest 包名改为宿主；对 Activity 目标使用占位 Activity + 原始 Intent；
5. **媒体会话**：`MediaSessionManager.createSession` 前把管理器的 `mContext` 换成宿主，使 SessionManagerService
   的所有权校验通过；
6. **JobScheduler**：Guest 的 `schedule/enqueue` 镜像成宿主 JobScheduler 任务（StubJobService0/1），
   保留 extras、常用约束与周期语义；`cancel/cancelAll/getPendingJob/getAllPendingJobs` 按 Guest 视图映射，
   Guest 停止时取消其全部镜像任务（与 force-stop 一致）。

验证结果：

- NewPipe 主界面、抽屉、Settings、Video and audio 设置页均可正常显示与交互；
- `PlayerService` 创建成功（`Guest service created: org.schabi.newpipe.player.PlayerService`）；
- 示例模块加载并命中：`VT 真实应用 Hook 生效: NewPipe MainActivity.onCreate`；
- 窗口焦点显示为 `org.schabi.newpipe/org.schabi.newpipe.MainActivity`，说明 Guest 的包/窗口身份正常。

已知限制：

- 模拟器未配置 YouTube 可用的网络代理，NewPipe 首页显示 `Network error`；这是环境问题，不是容器崩溃；
- 未验证实际视频播放、前台媒体通知、下载（需要真实网络 + 更长运行时间）；
- NewPipe 主流程未依赖子进程；抖音/番茄的多进程仍未解决。

截图：[newpipe-main.png](screenshots/newpipe-main.png)、[newpipe-drawer.png](screenshots/newpipe-drawer.png)、
[newpipe-settings.png](screenshots/newpipe-settings.png)。

## 3.1 Guest 前台服务通知（示例应用 v14）

示例 Service 调用 `startForeground(7, notification)` 后的验证：

- 通知以宿主包发布：`dumpsys notification` 中 `pkg=io.vt.framework`、
  `tag=vt:io.vt.sampleapp:io.vt.sampleapp.SampleService`、`channel=vt_sample_foreground`；
- 小图标被改写为宿主资源（`Icon(typ=RESOURCE pkg=io.vt.framework ...)`），避免系统从 Guest 包加载失败；
- 标题/文本保留，点击通知通过 PendingIntent 打开 Guest `MainActivity`；
- `stopForeground(true)` + `stopSelf()` 后通知消失，Guest Service 结束；
- 框架“停止”容器时由 `ControlReceiver` 取消所有 Guest 前台通知；
- **限制**：没有 AMS 前台服务登记，无 oom 提升、无 5 秒规则、无真实 Service token；
  媒体播放/下载场景的网络与解码尚未验证。

截图：[guest-foreground.png](screenshots/guest-foreground.png)、[guest-v14.png](screenshots/guest-v14.png)。

## 3.2 Guest 子进程 Activity（示例 v15）

示例应用新增 `RemoteActivity`（`android:process=":remote"`），从主进程启动后的验证：

- 路由日志：`RemoteActivity -> StubStandard1, process=io.vt.sampleapp:remote, slot=1`；
- 系统创建 `io.vt.framework:g1`，其中独立启动 Guest Application、加载 Xposed 模块、建立 GuestSession
  （`slot=1`），并显示 RemoteActivity；主进程 `:g0` 继续存活；
- 页面显示子进程 pid、Application 类名、同一 Guest 数据目录；
- 返回键回到 `:g0` 的 MainActivity；
- 框架“停止”先通过 `finishAndRemoveTask()` 移除该 Guest 的所有占位任务，再向该 Guest 占用的槽发送停止指令，
  属于它的 `:g0–:g3` 进程均退出，不会留下重新占用进程槽的幽灵任务。

限制：最多 4 个进程槽（同一 Guest 主进程 + 最多 3 个子进程）；两个 Guest 同时用满子进程时仍会退回本进程；
跨进程 Service/Provider/Receiver 未做 Binder 桥接。

截图：[guest-remote-process.png](screenshots/guest-remote-process.png)、
[guest-remote-release.png](screenshots/guest-remote-release.png)。

## 3.3 第二个真实应用：Telegram 13.1.0

导入 `org.telegram.messenger.web`（22 个 Activity、14 个 Receiver、68 MB APK、25 MB 原生库）后验证：

- 首次启动失败：启动入口 `org.telegram.messenger.DefaultIcon` 是 **activity-alias**，容器按类名加载失败。
  导入器现在解析 `ActivityInfo.targetActivity`，记录真实入口 `org.telegram.ui.LaunchActivity`；
- 第二次失败：`LaunchActivity` 构造函数访问 `ApplicationLoader.applicationContext` 得到 null。真实 Android 在
  进程启动时先创建 Application，而容器此前在 Activity 构造之后才创建。现在 `performLaunchActivity` before
  阶段显式调用 `LoadedApk.makeApplication()`，Application 早于首个 Activity；
- 修复后启动成功：焦点窗口 `org.telegram.messenger.web/org.telegram.ui.LaunchActivity`，原生库
  `libtmessages.49.so` 正常加载，显示启动引导页与“Start Messaging”；
- 点击 Start Messaging 进入手机号页；Telegram 请求 `READ_PHONE_STATE`/`READ_PHONE_NUMBERS` 时，
  容器按宿主授权返回 DENIED 并回调，应用继续到手机号输入页，无崩溃；
- 右上角菜单可打开 Proxy Settings 页面，UI 与 SharedPreferences 正常；
- 缺失的 `com.google.android.gms.measurement.AppMeasurementReceiver` 静态 Receiver 被跳过并记录日志，
  不影响启动；
- 未验证注册/登录/收发消息（需要真实手机号与可用网络）；Telegram 的 GMS 推送与多进程服务仍未验证。

截图：[telegram-launch.png](screenshots/telegram-launch.png)、
[telegram-phone.png](screenshots/telegram-phone.png)、
[telegram-proxy.png](screenshots/telegram-proxy.png)、
[telegram-release.png](screenshots/telegram-release.png)。

## 3.4 抖音 40.7.0：Android 16 arm64 真机

环境：Xiaomi HyperOS，Android 16（API 36），arm64-v8a；框架 releaseTest + 示例模块。

- 导入：`com.ss.android.ugc.aweme` v40.7.0，**1472 个 Activity、67 个静态 Receiver**；
- 启动：Guest Application `AwemeHostApplication` 在 Activity 前创建；206 个静态 Receiver 注册；
- 界面：进入 `com.ss.android.ugc.aweme.main.MainActivity`，推荐流加载真实视频并播放，点赞/评论/分享数据正常；
  未登录时会弹出登录半屏，可关闭后继续浏览；
- 组件：`KeepPushLaunchService`、`WsChannelService` 等由宿主 StubService 在 `:g1` 启动/绑定，Binder 透传；
- **模块注入**：启用 `io.vt.samplemodule` 后，`handleLoadPackage` 在抖音 Guest 中执行，`MainActivity.onCreate`
  Hook 命中，活动窗口显示 “VT MODULE ACTIVE” 浮层（最终轻量 releaseTest 同样通过）；
- 模块 APK 重装后路径变化时，加载器会通过 PackageManager 获取当前 APK 路径并继续加载；
- 稳定性修复：
  1. `SIGILL` in `ClassLinker::DefineClass` → 关闭 Dobby near-branch trampoline，改用 far trampoline；
  2. 宿主 UI 进程初始化 LSPlant 后 MIUI 资源类解析崩溃 → 宿主进程不再初始化 LSPlant；
  3. `MarkVisiblyInitialized` 内联 Hook 在 Android 16 类初始化时 SIGSEGV → SDK 36 跳过；
  4. WebView JNI 解析 SIGSEGV → SDK 36 跳过 `RegisterNative` 系列 Hook（VT 不提供 Native Hook API）；
  5. 后台线程 `Environment.isExternalStorageEmulated` 崩溃 → Environment/StorageManager 宿主重定向；
  6. `SecurityException`：宿主补充 `ACCESS_NETWORK_STATE` 等普通权限；`getHistoricalProcessExitReasons`
     返回空历史；File 构造器 null 路径兜底；
  7. 进程名/Application 时序/Provider 时序/activity-alias 修复（详见架构文档）。
- **启动入口回归（2026-10-26）**：改用真实 launcher alias `com.ss.android.ugc.aweme.splash.SplashActivity`
  （target=`main.MainActivity`）后，releaseTest 仍正常进入推荐流并显示模块浮层；此前“走 Splash 就 native 崩溃”
  的行为未再复现。
- **短信登录**：容器曾把 `execStartActivity` 的 Guest Activity 上下文替换为宿主 Application，导致
  `onActivityResult` 丢失；滑块验证完成后登录页收不到结果，验证码输入界面不出现。现已保留 Guest Activity
  作为结果接收者，并用示例 v17 验证 `startActivityForResult` 往返正常；抖音登录页可正常打开，滑块后的
  验证码页仍需用真实手机号复测。
- 限制：真机为厂商修改较多的 HyperOS；短信登录验证码页待真实手机号复测，支付、直播、长时间播放与更多模块未验证；不可宣称“抖音完全兼容”。

截图：[douyin-main.png](screenshots/douyin-main.png)、[douyin-feed.png](screenshots/douyin-feed.png)、
[douyin-feed-release.png](screenshots/douyin-feed-release.png)、[douyin-module.png](screenshots/douyin-module.png)、
[douyin-login.png](screenshots/douyin-login.png)。

## 3.5 番茄小说 / 红果免费短剧 7.4.1.32：主流程已跑通

两者使用同一套字节系代码库（`com.dragon.read` / `com.phoenix.read`，版本均为 7.4.1.32）。

- 导入：番茄小说 771 个 Activity、33 个静态 Receiver；红果短剧 787 个 Activity；
- **入口保真**：真实启动组件是 `<activity-alias name="...splash.SplashActivity"
  targetActivity="...main.MainFragmentActivity">`。早期导入器把 alias 改写成目标类，应用因此跳过闪屏初始化，
  出现“主界面能显示但 HTTP/Cronet 未初始化”或 ANR。现在保留 alias 组件写入 Guest Intent，实例化时再映射到
  `targetActivity`，与真实系统行为一致；
- **启动初始化**：补齐字节系 `g4.c(Application)`（RPC）与 `p5.b(Application)`（TTAccount）；
  `MainUIPreviewTask/di5.i0` 中的 HTTP 初始化 `h1.e(Application)` 作为兜底（仅在 `base.http.k.b == false` 时执行），
  回填 TTNet/Cronet provider；
- **Toast 身份**：Cronet 初始化期间应用弹出 Toast，`Toast$TN` 用 `context.getPackageName()` 设置窗口包名，
  系统以 `Package com.xxx not in UID ...` 拒绝并崩溃；现在 TN 的包名与 Context 都用宿主身份；
- 验证结果（Android 16 arm64 真机，debug 与 releaseTest 均复测）：
  - 番茄小说：真实 Splash → 隐私同意 → 书城推荐流，排行榜/封面/搜索热词加载正常；
  - 红果短剧：真实 Splash → “欢迎使用红果免费短剧”隐私弹窗 → 同意 → 推荐短剧流（真实封面、标题、点赞数）
    → 全屏播放正常；
- 仍未验证/未通过：正文接口的服务端防盗版 `ILLEGAL_ACCESS`（见 3.6）、账号登录、支付/充值、
  长时间播放稳定性、声明在其他进程的 Provider/Receiver、DRM 视频。

截图：[fanqie-splash.png](screenshots/fanqie-splash.png)、[fanqie-privacy.png](screenshots/fanqie-privacy.png)、
[fanqie-main.png](screenshots/fanqie-main.png)、[phoenix-privacy.png](screenshots/phoenix-privacy.png)、
[phoenix-feed.png](screenshots/phoenix-feed.png)、[phoenix-play.png](screenshots/phoenix-play.png)。

## 3.6 番茄/红果“当前版本不安全”：服务端防盗版校验（未解决）

打开书本章节或部分正文时，界面显示“当前版本不安全，请到正规应用市场下载”。定位结论：

- 该文案来自 `R.string` `0x7f06130f`，由 `NetReqUtil.assertRspDataOk` 在响应错误码 **110** 时显示；
- 实际异常为 `ErrorCodeException(110, "ILLEGAL_ACCESS")`，构造栈位于 `NetReqUtil.assertRspDataOk`；
- 抓到的正文请求：
  - `https://reading.snssdk.com/reading/reader/full/v?item_id=...&book_id=...`
  - `https://reading.snssdk.com/reading/reader/batch_full/v?...`
- 服务端返回 **HTTP 200**，`Content-Length: 51`，JSON 业务码 110、错误字串 `ILLEGAL_ACCESS`；同一设备上**原版应用匿名可正常阅读**，因此不是账号/网络问题，而是容器环境被服务端风控识别；
- 请求携带了真实 `device_id/iid/channel/ROM/分辨率` 等参数，说明基础设备信息并非伪造失败；差异集中在服务端不可见的客户端完整性/风险信号。

已尝试的本地“真机化”修复（可降低普通检测，但不足以通过该服务端校验）：

- `ApplicationInfo.sourceDir/publicSourceDir/splitSourceDirs/nativeLibraryDir` 改为真实安装路径；`Context.getPackageCodePath/getPackageResourcePath` 同步；
- 首次安装/更新时间使用系统真实值；安装器来源读取真实值；
- 进程 `argv0` 与 `/proc/self/comm` 改为 Guest 包名/进程名；`getRunningAppProcesses` 返回 Guest 身份；
- 从 Guest 可见的 PackageManager/UID 包列表中隐藏 `io.vt.framework`；查询宿主包返回 `NameNotFoundException`；
- Toast 窗口宿主化；宿主开启 cleartext，修复 CDN 明文请求被 network security policy 拒绝。

#### 3.6.1 PackageManager 视图自洽性缺陷（2026-10-26 已修复）

上面"隐藏 `io.vt.framework`"这一条，**在修复前实际上从未生效**。
排查方式不是猜测应用怎么检测，而是把 PackageManager 视图当作可证伪的规范，
用示例应用内置的 `PmAudit`（17 项交叉比对断言）逐项对照真机语义。

修复前基线 `PM_AUDIT passed=10 failed=7`，7 处 FAIL 全部对应代码里的确定缺陷：

| 缺陷 | 位置 | 后果 |
| --- | --- | --- |
| `getNameForUid` 未接管 | `GuestRuntime.hookPackageManager` | UID 反查直接返回宿主包名 `io.vt.framework` |
| 已安装列表保留系统原始 Guest 条目 | 同上 | 列表给真实 UID+真实 dataDir，直接查询给宿主 UID+容器 dataDir，**两套值互相矛盾** |
| 宿主包隐藏用 `after` 阶段 `throw` | 同上 + `Hooker.java:152-163` | 异常被 Hooker 吞掉并回滚，隐藏从未生效，宿主包名/APK 路径/签名仍可查 |
| flags 只按 `Int` 解析 | 同上 | API 33+ 的 `PackageInfoFlags` 重载恒为 0，`GET_ACTIVITIES`/`GET_SIGNING_CERTIFICATES` 丢失 |
| `packageInfoFor` 无视 flags 填签名 | `GuestSession` | `getPackageInfo(pkg,0)` 也返回签名，与真机 PMS 语义相反 |
| `ApplicationInfo` 多字段硬编码 | `GuestSession.buildApplicationInfo` | `processName`/`taskAffinity`/`category`/`primaryCpuAbi`/三目录结构与真机不符 |
| `versionCode` 被 `toInt()` 截断 | `GuestSession` | `longVersionCode` 与真机不一致 |

修复后：`PM_AUDIT passed=17 failed=0`，容器模式 / 普通模式 / 真机已卸载应用三种场景结果一致。
完整证据与修复清单见 `docs/TESTING.md` 第 9.7 节。

#### 3.6.2 PackageManager 查询路径盲区（2026-10-26 已修复）

3.6.1 修的是 `ApplicationPackageManager` **实例方法**上的 hook。
复核时用 `dexdump` 反汇编 `framework.jar` 逐个确认查询入口的最终实现路径，
发现**还有一整条路径绕过了所有实例方法 hook**：

```
PackageManager.getPackageInfoAsUserCached(String, long, int)   ← 静态、@hide/BLOCKED
        ↓ PropertyInvalidatedCache.query(...)
PackageManager.getPackageInfoAsUserUncached(...)                ← private static
        ↓ ActivityThread.getPackageManager() → IPackageManager
        ↓ binder 直连 PMS
```

后果有两层：

| 后果 | 说明 |
| --- | --- |
| **启动崩溃** | 目标应用在真机上被卸载后 PMS 返回 null，`LoadedApk.initializeJavaContextClassLoader()` 抛 `Unable to get package info for X; is package not installed?`，Guest 连 Application 都创建不出来 |
| **视图泄漏** | 该路径返回 PMS 真实结果（真实 UID、真实 dataDir），与实例方法返回的容器视图矛盾，应用同时调两条路径即可发现 |

同一轮还修掉 7 处同族缺陷，根因是 `Hooker.java:152-174` 的 AOSP 语义：
`after` 回调里 `param.result = X` **不清除 `throwable`**，
原方法一旦抛过异常，改写结果就会被 `Hooker.invoke()` 末尾的 `throw param.throwable` 丢弃。
涉及 `getActivityInfo`/`getServiceInfo`/`getReceiverInfo`/`getProviderInfo`/
`getResourcesForApplication`/`getLaunchIntentForPackage`/`getInstallerForUid`/
`getInstallerPackageName`/`getApplicationLabel`/已安装列表。

另外还修了：`getActivityInfo` 对不存在的组件也返回合法对象（真机应抛 `NameNotFoundException`）、
`GET_ACTIVITIES` 用懒加载缓存导致组件列表可能为空、`metaData` 未按 flags 语义返回。

#### 3.6.3 `before` 回调不能靠 `throw` 短路（真机实测发现）

`Hooker.invoke()` 对 before 阶段异常的语义是**回滚并放行原方法**
（`Hooker.java:125-137`）：

```java
} catch (Throwable t) {
    param.result = null;
    param.throwable = null;
    param.returnEarly = false;   // ← 取消短路，原方法照常执行
    continue;
}
```

因此在 before 回调里 `throw new NameNotFoundException(...)` 并**不会**让调用方收到该异常：

| 目标应用在真机的状态 | `throw` 的实际后果 |
| --- | --- |
| 未安装 | 原方法也抛 `NameNotFoundException`，结果碰巧正确 |
| **已安装** | 原方法正常返回**真机系统的**组件信息，严格语义完全失效，且与容器视图矛盾 |

正确写法是 `param.setThrowable(ex)`（内部置 `returnEarly = true`，
见 `XC_MethodHook.java:165-169`）；`param.setResult(x)` 同理。
4 处组件 hook 已全部改为 `setThrowable`。

这个问题在模拟器上**测不出来**（模拟器上目标应用通常没装，碰巧走"正确"分支），
是在 Android 16 真机（eb72c928）上从容器自身 `files/logs/xposed.log`
里看到 `beforeHookedMethod failed for ... getActivityInfo` 才定位到的。

修复后审计扩到 **28 项**（新增组件级 + 静态路径 11 项），
容器模式 / 普通模式 / 真机已卸载应用三种场景均 `passed=28 failed=0`，
`FATAL EXCEPTION` 计数 0。Android 15 模拟器与 Android 16 真机均已复跑通过。
完整证据见 `docs/TESTING.md` 第 9.8 节。

需要说明的是：**这些修复消除的是"逻辑破绽"（PM 视图自相矛盾），
不等于突破服务端风控**。服务端仍可从内核 UID、`/proc/self/maps`、
容器 dataDir 路径等运行时痕迹判定环境（见下表）。

#### 3.6.4 启动回归修复 + Metasec 反 Hook 采样屏蔽（2026-10-26 第二批）

本节记录 3.6 之后新增的实测结论，覆盖三个具体问题。

**（1）启动回归：Guest Activity 拉起下一个 Activity 被系统拒绝**

现象：优化 PackageManager 视图后，红果/番茄出现"启动页一闪、直接回桌面"。
日志（真机 HyperOS Android 16）：

```
W ActivityTaskManager: Permission Denial: package=com.phoenix.read
    does not belong to uid=10585
```

用 `dexdump` 反汇编真机 `framework.jar` 确认：
`Instrumentation.execStartActivity` 会把 `who.getOpPackageName()` 作为
`callingPackage` 经 `IActivityTaskManager.startActivity` 发给系统（method@8fe4）。
Guest 的 Context 必须对应用报告 Guest 包名（否则 PM 视图矛盾），
但内核 UID 是宿主，服务端归属校验必然失败，整个 `startActivity` 被丢弃。

修法：在 `IActivityTaskManager$Stub$Proxy` 的 `startActivity*` 上把这些
String 参数改写回宿主包名（只改 binder 参数，不改 Context 视图）。
修复后 `startActivity 路由` 日志与 Activity 栈恢复正常，见
`docs/TESTING.md` 第 9.9 节。

**（2）Toast 崩溃：Guest Toast 触发 NotificationManagerService 归属校验**

番茄/红果在播放失败等场景调用 `ToastUtils.showCommonToastSafely` 时，
`Toast.show()` 把 Guest 包名发给 `INotificationManager.enqueueToast`，
服务端 `checkCallerIsSameApp` 抛 `SecurityException`，**直接杀掉 Guest 进程**：

```
E AndroidRuntime: FATAL EXCEPTION: main
E AndroidRuntime: java.lang.SecurityException: Package com.phoenix.read is not owned by uid 10585
E AndroidRuntime:  at android.app.INotificationManager$Stub$Proxy.enqueueToast
E AndroidRuntime:  at android.widget.Toast.show
E AndroidRuntime:  at com.dragon.read.util.ToastUtils.showCommonToastSafely
```

原 `Toast$TN` 构造参数改写覆盖不到这条路径。
修法：在 `android.app.INotificationManager$Stub$Proxy` 的 `*Toast*` 方法上
改写 callingPackage（与 (1) 同一模式）。修复后实测 Toast 正常弹出、进程不再被杀。

**（3）Metasec 反 Hook 采样：正文被降级签名的直接原因**

关键线索：**全新数据的第一次运行，番茄正文可以正常阅读；运行一段时间/重启后
才出现"当前版本不安全"**。

反编译 `ms.bd.c.r2`（`MSB` 的父类）确认每次网络请求都会调用
`r2.a(context, 2, map)`（2 = URL 访问事件）：

```
if (i19 == 2) {
    if (SwitchManager.a().c(14)) {
        // 按 host 计数：第 4 次起每 10 次取当前线程调用栈，
        // 逐帧比对类名/方法名（反 Hook 特征），命中则记入可疑集合
    }
    return;      // 该分支不参与签名，只有检测副作用
}
// 其余分支：签名/初始化
```

容器所有 Hook 派发都会留下 `de.robv.android.xposed.XC_MethodHook` 栈帧，
采样必然命中；命中后 SecSDK 进入 bypass/降级签名
（抓包可见 `x-argus` 退化为 4 字节、`x-ladon` 3 字节），
服务端对 `reader/full`、`batch_full`、部分 `bookmall` 接口返回 `ILLEGAL_ACCESS`。

修法：只跳过 `i19 == 2` 这条纯检测分支，并把开关 14 置 false；签名路径不动。
实测效果（真机 eb72c928）：

| 场景 | 结果 |
| --- | --- |
| 未屏蔽采样（全新数据） | 番茄阅读器约 5 分钟后被 `当前版本不安全` 拦截 |
| 屏蔽采样（全新数据） | 番茄连续翻页 21/29 页、换书、多轮请求后仍可读；红果推荐流+短剧播放正常 |
| 屏蔽采样 + Toast 修复 | 红果连续播放/切换短剧无崩溃，`FATAL EXCEPTION` = 0 |

**仍存在的限制**：风险状态似乎会在一次会话后滞留（下一次启动可能直接被判风险，
清除 cookie 也无法恢复；清空 Guest 数据可恢复首次会话的可用状态）。
静态复核确认 Java 侧只有 `r2.a` 是反 Hook 采样（已屏蔽），其余 `getStackTrace`
命中点都是日志/异常报告；因此剩余触发更可能来自**原生 SecSDK 的环境采集**
（`/proc/self/maps` 中的宿主 APK/数据路径、内核 UID）或**服务端按 install_id/设备
的短期风险标记**，免 root 容器无法彻底消除。本轮已将宿主 JNI 库改名为
`libappcore.so` 以降低 maps 关键词命中，并在模拟器回归 `PASS=7 FAIL=0`。
**这不是"已完全绕过反盗版"**：部分子接口仍会零星返回 `ILLEGAL_ACCESS`，
账号绑定/长稳未验证。

**（4）真机安装路径优先加载**

`GuestSession` 现在优先用真机安装的 base/split APK 与 `lib/arm64` 目录
（可读时），容器副本仅作回退。这样 DexClassLoader 实际加载路径、
`ApplicationInfo.sourceDir/nativeLibraryDir` 与 PM 视图一致，
减少原生 SDK 的"加载路径 vs PackageManager 视图"矛盾。

仍无法隐藏的关键差异（无 root 的硬限制）：

| 差异 | 原因 | 影响 |
| --- | --- | --- |
| Guest `dataDir`/`filesDir` 在 `/data/user/0/io.vt.framework/...` | 无 root 无法把真实应用数据目录映射给宿主 UID | 路径/完整性检测 |
| 内核 UID 是宿主 UID，不是已安装应用的 UID | 同一进程无法切换 UID | 原生 `getuid()` 与包 UID 不一致 |
| `/proc/self/maps` 含 `libvt_xposed.so` 与容器路径 | LSPlant/容器以宿主 APK 加载 | 原生风控/反 Xposed 扫描 |
| 服务端风险 token | 由字节系 SecSDK 生成，无法从原版进程读取 | 正文接口拒绝 |

结论：**这是客户端环境检测 + 服务端防盗版/风控的组合**。APK 内可读到
`isXposedExist/isXposedExists`、`isVirtual`、`isRoot` 等检测字段；`SecurityUtils.findHookAppName`
会检查已知 Xposed/Magisk 包名（VT 不在其列表内）。
3.6.4 进一步确认：Metasec 还会在**每次网络请求**里采样调用线程栈做反 Hook 判定，
命中后 SecSDK 进入 bypass/降级签名，服务端据此返回 `ILLEGAL_ACCESS`；
该 Java 采样分支已屏蔽，正文即可正常阅读。但服务端风险状态仍可能滞留在某次会话之后
（清除 Guest 数据可恢复首会话可用），这部分无法从本地彻底消除。

#### 3.6.5 干净对照实验与稳定性修复（2026-10-26 第四批，MuMu Android 15）

为排除“设备被前次实验污染 / 旧数据残留”的解释，做了严格对照（同一 MuMu、同一网络、同一时段）：

| 对象 | UID | 数据状态 | 结果 |
| --- | --- | --- | --- |
| 官方直装 7.4.1.32 | u0_a54 | `pm clear` 后全新，连续 3 次强制停止/重启 | 推荐流正常，3 轮均无“当前版本不安全”、无“网络出错” |
| VT Guest | u0_a55 | 先确认主/子进程全部退出，`clear` 后数据目录只有空骨架、无任何文件 | 首个 `bookmall/tab` 请求即返回 110，顶部 Toast + 网络出错页 |

110 响应原文（诊断模块抓取）：`message=ILLEGAL_ACCESS`，带 `logId`，HTTP 200，body 97 字节
（示例 `logId=2026102623020411466C1D37916CB7D7DD`）。客户端链路：
`NetReqUtil.doAfterDeserialization` 计算出 code=110 → `NsBaseNetworkDependImpl.assertIllegalAccess()`
→ `ToastUtils.showCommonToastSafely(R.string.cs9)`；`resources.arsc` 中 `0x7f06130f` 即
“当前版本不安全，请到正规应用市场下载”。因此：

- 不是设备整体被风控：官方版同机正常；
- 不是 Guest 旧数据/残留进程：真正清空后首个请求仍被拒；
- 是容器进程环境（宿主 UID / 容器 dataDir / 原生 maps 等）被 SDK/服务端识别，
  `bookmall/tab` 被 `ILLEGAL_ACCESS` 拒绝；推荐流有时仍显示（不同接口策略不同），
  但盗版 Toast 会在冷启动出现。

**第四批修复的四个可复现缺陷**：

1. **媒体键崩溃**：`ISessionManager.dispatchMediaKeyEvent` 用 Guest 包名校验宿主 UID →
   `IllegalArgumentException` 杀进程（按一次暂停键即可复现）。已在
   `ISessionManager$Stub$Proxy` 的 String 参数上改写为宿主包名
   （`MediaSession attribution hooks installed=14`）。
2. **停止失效**：Guest 把进程名改成目标包名后，AMS 不再按 `:g0/:g1` 路由停止广播
   （实测广播已发，但 Guest 日志无“收到停止”，进程仍活）。`GuestLauncher.stop` 改为
   “广播清理 + 按 PID 直接终止（同一 UID）+ 等待退出”；PID 扫描同时覆盖该槽位登记的
   `:g0/:g1` 宿主进程，防止主进程崩溃后 `:g1` 推送进程残留。实测 `kill guest pid=...`
   后主/子进程全部消失。
3. **停止后清数据竞态**：旧实现 stop 无效时仍删除 dataDir，应用在运行中回写状态；
   现在确认进程退出后再删。实测 `clear` 后 `find data -type f` 为空。
4. **静态接收器崩溃**：`t41.c` 是 Guest 静态 Receiver，系统在宿主 classloader 下实例化 →
   `ClassNotFoundException` → 进程被杀、弹“VT 反复停止”。已在
   `AppComponentFactory.instantiateReceiver` 前用 Guest classloader 接管；类不存在时用
   空接收器丢弃，避免杀进程。回归中 `t41.c` FATAL=0。
5. **Guest ContentProvider 上下文错误（2026-10-26）**：`installProvidersOnce` 传的是
   `app.baseContext`（ContextImpl），而真实 Android 传 Application；抖音的
   `AhaInitializerProvider`/`ECInitializerProvider` 强制转 Application →
   `ClassCastException`，初始化被破坏。改为传 `Application` 后，红果/番茄
   `Guest provider failed=0`；抖音该异常消失，但仍在 Splash 后原生 SIGSEGV。
   签名路径诊断：`CronetUrlRequest.addSecurityFactor` /
   `CronetAppProviderManager.onCallToAddSecurityFactor` Hook 已安装但从未命中，
   字节请求的 x-argus 不在该 Java/Cronet 桥生成，无法用此方式证明降级。
   直接启动 `com.ss.android.ugc.aweme.main.MainActivity` 同样 SIGSEGV，
   排除“仅 Splash 路径”问题；MuMu 上暂无法进一步定位（原生探针未命中）。

**同批目标应用实测（MuMu Android 15，2026-10-26）**：

| 应用 | 官方直装 | VT Guest |
| --- | --- | --- |
| 番茄小说 7.1.9.32 | 未做完整回归（官方版可用） | 书城推荐流、书籍详情、第 1 章正文可读；连续 3 次 PID stop/relaunch 110=0、无崩溃；第 4 次启动出现 1 次 `bookmall/tab` 110（`ILLEGAL_ACCESS`，Toast 一闪而过），之后书城仍可用 → 110 是触发式/环境相关，不是永久首会话 |
| 抖音 36.4.0 | 能正常进入隐私同意页 | `io.vt.framework:g0` 在 Splash 后约 1 秒 **原生 SIGSEGV**（ExitInfo `reason=SIGNALED status=11`），无 Java FATAL；日志有 AppOps 包归属错误。AppOps binder 改写尝试未生效（类/方法签名不匹配），已撤回。真实设备 40.7.0 的旧成功记录仍需在目标版本复测 |

**未解决 / 已排除**：

- 每 Guest 独立 `ANDROID_ID`（随机 SSAID）实验**没有**消除 110，已撤回，不作为正式能力。
- LSPatch 改签在 MuMu 上不可测：原包只有 arm64 原生库，MuMu 用 houdini 转译，
  LSPatch 的 arm64 `liblspatch.so` 无法 hook x86_64 ART（LSPlant 初始化失败、
  `JNI DETECTED ERROR ... nativeLoad`）。已生成与真机版本一致的本地模式包
  （红果/番茄 7.4.1.32，无嵌入模块），见 TESTING 9.10；必须在真实 arm64 设备上验证，
  且改签后服务端是否接受仍未知。
- 原生崩溃探针已加入（`VtNative.installCrashHandler`，写 maps+PC 到
  `files/logs/native-crash.log`）；抖音在 MuMu 上的 SIGSEGV 未写入该文件
  （安装日志 true、文件 0 字节），疑似 houdini 转译层或应用自有信号处理直接终止进程，
  需真机验证探针有效性。
- **设备注册并非缺失**：红果 Guest 的 `shared_prefs/push_multi_process_config.xml`、
  `applog_stats.xml`、`ug_install_settings_pref.xml` 中已有有效 `install_id` 与
  `device_id`（长数字串），说明 110 不是“BDInstall 未注册/空 install_id”导致，
  而是环境/签名风险。
- 免 root 容器无法同时满足“真实 UID / 真实数据目录”；本次对照再次证明这一硬限制。

#### 3.6.6 干净设备 profile + 原生路径虚拟化 A/B（2026-10-27）

旧 MuMu 实例（SM-S9110）的 Guest 身份已被服务端标记。新建 MuMu index=1
（PD2245/vivo，adb 16416）后做了 A/B：

| 配置 | 结果 |
| --- | --- |
| 新 profile + native shim（maps 过滤 + `/proc/self/fd` APK 路径替换） | 红果启动/推荐流 **110=0**，连续 3 次 force-stop 重启仍 0；点“全屏观看”时 `bookmall/tab` 仍 **2×110** + 网络错误 |
| 同 profile 官方直装红果 | 推荐流 + 播放正常 |
| 关闭 shim（`VT_NATIVE_DIAGNOSTICS=false`） | `io.vt.framework:g0` 约 1 秒内原生崩溃，ExitInfo `APP CRASH(NATIVE)` status=6 |

原生 Dobby trace 证据：

- SecSDK 读取 `/proc/self/maps`、枚举 `/proc/self/fd` 并 readlink 到
  `/data/app/.../io.vt.framework.../base.apk` 与容器 guest 路径；
- 未见 `/proc/self/status|cgroup|mountinfo|attr` 读取；
- `getuid` 调用方只有 libart/libbinder/liblog；
- `CronetUrlRequest.addSecurityFactor` / `CronetAppProviderManager.onCallToAddSecurityFactor`
  仍未命中，x-argus 不走该 Java/Cronet 桥。

结论：
- 干净设备 profile 解决启动/推荐流；**shim 是启动必需**（关闭即原生崩溃）；
- `bookmall/tab` 的 110 是另一层信号，最可能来自宿主 UID / host APK 签名 /
  dataDir 或服务端 device risk；免 root 容器仍无法完全消除；
- 官方直装在同 profile 播放正常，说明不是 MuMu profile 整体被拒，而是 Guest 环境在敏感接口被识别。

#### 3.6.7 MuMu/houdini 对新版目标应用 native 的边界（2026-10-27）

- 番茄 7.4.1.32 在干净 MuMu profile 上（PD2245）无论 native maps/fd shim 开关，
  均出现原生崩溃循环：ExitInfo `EXIT_SELF status=139` / `APP CRASH(NATIVE) status=11`；
  崩溃栈落在 ART `Runtime::Abort`/栈转储与 `libappcore.so`。已把 maps 过滤限定为
  Guest 原生调用方（`libhoudini`/metasec/应用库），ART/framework 的 maps 读取不再被替换，
  仍不能救 7.4.1.32；旧版 7.1.9.32 可读。
- 抖音 36.4.0 容器版同样在 MuMu 上原生 SIGSEGV；官方直装可到隐私页。
- **2026-10-29 更正**：MuMu 当时残留了全局代理 `127.0.0.1:8080`（无监听进程）。
  清理代理并重启后，抖音 36.4.0 Guest 可进入推荐流、播放并上滑切换，主进程无 SIGSEGV；
  `:push` 子进程仍会栈溢出（见 3.6.14）。本节的“MuMu native 硬阻塞”结论受该环境因素干扰，
  不能作为最终结论；后续网络兼容性测试必须先确认全局代理为空。
- 结论：MuMu 只能验证红果的启动/推荐流（干净 profile + shim，110=0），
  番茄 7.4.1.32 与抖音必须在真实 arm64 设备验证；按应用启用 native 诊断
  （红果保留，番茄/抖音关闭）已落地。
- 进一步 A/B：只保留 maps 过滤、关闭 `/proc/self/fd` APK 路径替换时红果无法启动；
  按调用方限定 maps（ART/framework 跳过）会让红果 `EXIT_SELF status=139`，
  已回退为全量 maps 过滤。maps 与 fd 路径替换都是红果启动必需。
- 干净实例经过多次重装/清数据/A-B 后出现启动不稳定（VT-SAFEMODE/EXIT_SELF），
  需要重启实例或新建 clone；最佳已确认数据仍是干净 profile + 全量 shim 下
  红果 feed 110=0、3 次 force-stop 重启 0，bookmall/play 2×110。

### 同类项目对照

| 项目 | 无 root | 不改原 APK | 在真实 UID/数据目录运行 | 强对抗应用结果 |
| --- | --- | --- | --- | --- |
| VirtualXposed / VirtualApp | ✅ | ✅ | ❌ 宿主 UID + IO 重定向 | 常见虚拟环境检测/风控 |
| 太极免 root / 应用转生 | ✅ | ⚠️ 部分依赖转生/虚拟环境 | ❌ | 强校验应用仍可能拒绝 |
| LSPatch | ✅ | ❌ 重打包并重签名 | ✅ 真实 UID/数据目录 | 签名校验类应用可能拒绝 |
| LSPosed（root） | ❌ | ✅ | ✅ | 最可靠，但不是免 root |
| VT（本项目） | ✅ | ✅ | ❌ 宿主 UID + 容器 dataDir | 干净数据首请求即可能被 110 拒绝并弹盗版 Toast（3.6.5）；官方直装同机正常 |

参考：
[VirtualXposed](https://github.com/android-hacker/VirtualXposed)、
[VirtualApp](https://github.com/asLody/VirtualApp)、
[LSPatch](https://github.com/LSPosed/LSPatch)、
[LSPosed](https://github.com/LSPosed/LSPosed)。

**结论：三条约束（免 root / 不改 APK / 真实进程环境）无法同时满足。** 若必须让番茄/红果正文通过校验，
必须放宽一条：使用官方应用（不改包、不必 root，但无模块），使用 LSPosed（真实进程/UID/数据目录，
但需 root），或使用 LSPatch/转生（免 root，但修改 APK 与签名）。VT 不会伪造内容授权、签名或 DRM；
需要对强对抗应用注入模块时，推荐的工程方向是 **可选 root + LSPosed 桥接**，而不是继续在容器里堆反检测。

### 3.6.8 2026-10-27 控制命令竞态 / RPC 签名 / 110 Toast 抑制（新增实测）

- **同名官方进程混淆（已修）**：官方 `com.phoenix.read` 与 Guest 进程名相同，旧的
  `ui_guest_running` 只按包名匹配，会把官方进程当成 Guest（实测两者同时存在于 u0_a52/u0_a51）。
  `ui.sh` 现在用 `run-as io.vt.framework id -un` 得到宿主 UID，按 `ps -A -o USER,PID,NAME`
  同时匹配 UID 与进程名；红果 smoke 启动前会 `am force-stop com.phoenix.read` 停掉官方进程。
- **控制命令竞态（已修）**：`stop` 启动的 `DebugControlActivity` 正在 finish 时，紧随的 `launch`
  intent 会被投递到该实例后丢弃（日志只有一次 START，Guest 不启动）。修复：
  `DebugControlActivity` 延迟 900 ms finish 并允许 `onNewIntent` 取消；测试脚本
  `ui_guest_launch/stop/clear` 前等待控制 Activity 从 `dumpsys activity activities` 消失，
  Guest 进程 4 s 未出现时重试一次。修复后 smoke 13/14 通过（feed/播放/下滑/停止重启）。
- **bookmall 走 RPC/TTNet，不是普通 OkHttp**：`reading.snssdk.com/reading/bookapi/bookmall/tab/v`
  由 `com.bytedance.rpc.transport.ttnet` 发送；普通接口 `NetworkParams.tryAddSecurityFactor`
  能生成 `X-Ladon/X-Khronos/X-Argus/X-Gorgon/X-Helios/X-Medusa`（日志 `VT-SIG`）。
  Hook `CronetUrlRequest.addSecurityFactor`、`CronetAppProviderManager`、
  `AbsCronetDependAdapter` 均未命中 RPC 书城请求。
- **请求头对比（只读日志 `VT-HDR`/`VT-OK3`）**：RPC bookmall 在 Retrofit 构建期携带
  `Accept/X-Xs-From-Web/X-SS-REQ-TICKET/x-reading-request/x-vc-bdturing-sdk-version/
  Authorization/Openid/sdk-version/passport-sdk-version`，**未见 Cookie 与 X-Argus/X-Medusa**；
  普通 OkHttp 请求由 `OkHttp3SecurityFactorInterceptor` 补安全头。RPC 可能由 TTNet 原生层后置签名，
  不能仅凭构建期头部判定缺头；在 build 阶段补头实测只会让 110 变成 raw=-1，已撤回。
- **X-Argus 8 字符不是降级证据**：成功返回的 `privacy/setting/query` 同样是
  `X-Argus=8:p4vfag==`、`X-Medusa` 约 1.2 KB，说明短 X-Argus 是该版本的正常值，
  长签名在 X-Medusa；110 不能归因于 X-Argus 被降级。尝试在 Retrofit
  `Request.Builder.build()` 为 bookapi 补同一套安全头后，110 仍存在或变成传输层 `raw=-1`
  （`code=987654321/-1000`），无法证明补签有效；该改写已撤回，不把“添加安全头”当作已修复方案。
- **AppOps 归属 Hook 回退**：新增 44 个 `AppOpsManager` 参数改写后，Guest 启动在
  `GuestSession.initialize` 抛 `AbstractMethodError: AbstractCollection.size()`（连续两次），
  已整段移除；AppOps `SecurityException` 日志仍存在但不阻断主流程。
- **110 客户端提示抑制（兼容性兜底，非服务端修复）**：模块 Hook
  `ToastUtils.showCommonToast[Safely](int)` 与 `Toast.show()` 的文本，并跳过
  `NsBaseNetworkDependImpl.assertIllegalAccess()`（返回 void，原始实现会触发盗版提示/安全模式）。
  仅拦 `0x7f06130f`（`string/cs9`）或含“不安全/安全校验失败”的文本；日志
  `VT-TOAST suppressed` / `assertIllegalAccess skipped`。实测：播放页可正常打开并出画面，
  首启/重启不再出现“当前版本不安全”；`bookmall/tab` 仍 6×110 且“书城”内容可能缺失。
  这是避免误报提示的兼容层，不伪造授权/签名/DRM。
- **番茄 7.4.1.32 当前复测（2026-10-27）**：Guest 成功进入主界面（与官方同机一致，
  `MainFragmentActivity` + `:push` 子进程），书城 ranking 正常加载；匿名主界面上点书卡/分类/
  完整榜单/领取按钮在 Guest 上未跳转，官方同坐标点书卡也不跳转，因此不能直接归因于容器输入丢失；
  可能是匿名态入口、点击坐标或页面行为，需人工/登录态验证；阅读正文与登录态未验证。
- **番茄正文/交互实测（2026-10-27）**：`input tap` 过快时自定义书卡无响应；改用
  `input motionevent DOWN/UP`（约 0.3 s）可打开详情/`ReaderActivity`。官方同书按“下一章”
  能加载第 1 章正文；Guest 按“下一章”触发 `reading/reader/batch_full/v` 110
  `ILLEGAL_ACCESS`，正文不出现，且屏幕中央/上方实际显示“当前版本不安全，请到正规应用市场下载”。
  模块原先只拦 Toast，可见文本仍出现在 Reader 自定义 UI；新增 `TextView.setText` 文本级抑制后，
  日志 `VT-TEXT suppressed` 生效，最新一轮章节测试已无可见“当前版本不安全”。
  `assertIllegalAccess skipped` 已跳过客户端断言；但正文内容仍因 110 不可用。
  另把红果的原生 maps/fd shim 临时启用到番茄：main 仍可进，但章节请求卡在加载占位、
  无 110 返回，说明 shim 破坏了番茄网络路径；已撤回（番茄仅保留无 shim 配置）。
- **抖音容器 vs 官方（2026-10-27 模拟器复测）**：官方 36.4.0 在 MuMu 约 75 s 进入
  隐私弹窗+主界面（进程存活）；容器 Guest g0 仍在 1–2 s 内 SIGSEGV（`SEGV_ACCERR` 匿名执行内存）。
  已逐项 A/B：禁用示例模块、禁用 identity Hook、移除 `Process.myProcessName` native Hook、
  移走 v8/vmsdk/整个 plugins 目录、伪造 `ContextImpl.getDataDir`、对抖音改用 `PathClassLoader`——
  全部仍崩溃（dataDir 伪造还会立即 Java 崩溃）。官方 36.4.0 在 MuMu 接受隐私后进入视频 feed，
  可正常播放，确认模拟器本身可跑抖音。结论：容器 LSPlant/虚拟化环境与抖音 native 反篡改冲突，
  MuMu 上无可验证的容器侧修复。另抓 Metasec `SwitchManager`：抖音实际方法是
  `LIZLLL(I)Z`（不是红果/番茄的 `c`），已 Hook 成功但崩溃前**没有 switch 调用**，
  排除 switch 14。进一步验证旧版 30.0.0（签名与官方一致、MD5 校验通过）：
  容器 Guest g0 **同样 SIGSEGV**，说明反篡改与版本无关，是容器/LSPlant 环境冲突。
  **模拟器上抖音用官方（无模块）可全功能使用，带模块需真机**。
- **登录链路实测（2026-10-27）**：红果 Guest 的 `LoginActivity`/一键登录/协议弹窗均正常；
  点“同意并登录”会启动**官方抖音**的 `com.ss.android.ugc.aweme.account.business.login.DYLoginActivity`
  （手机号/密码/扫码）。无已登录抖音账号时 Guest `LoginActivity` 停在“登录中...”，
  再停官方抖音后界面恢复但无 token。官方 `TokenObjectProvider` 与
  `AuthTokenMultiProcessSharedProvider` 在 36.4.0 manifest 中均 `exported=false`，
  跨 UID 直读 token 不可行；登录只能依赖官方 `DYLoginActivity` 的 ActivityResult。
  需真实抖音账号登录后才能验证结果是否回到 Guest、以及正文 110 是否随账号态消失。
  番茄登录同属抖音账号体系，未复测。
- **官方同机匿名 A/B（2026-10-27）**：官方红果“听书”页正常加载书单/评分，官方番茄
  第 1 章正文正常，官方抖音 feed 正常；容器同机同网络下 bookmall/`reader/full` 110、
  抖音 g0 SIGSEGV。说明 110 是**容器环境特征**，不是账号或整机风控；登录不一定能消除，
  登录链路还受官方账号 Provider `exported=false` 限制。
- **红果旧版 6.9.9.32 容器测试（2026-10-27）**：从豌豆荚获取、MD5/证书与官方一致；清数据首启
  首个 `bookmall/tab/v` 返回 100103（通过），点“小说”页后同接口仍 110
  `ILLEGAL_ACCESS`。旧版不能稳定绕过，已恢复官方 7.4.1.32 与 Guest 记录。
  说明 110 是**逐请求/环境触发**，不是单一版本问题；版本回退不是可靠方案。
- **番茄 7.1.9.32 当前 profile 测试（2026-10-27）**：旧实例曾可读；当前干净 profile 上
  bookmall/书城仍 110，说明旧实例可读是**profile/身份特定**，不是版本能力。已恢复官方
  7.4.1.32 与 Guest 记录。版本回退（红果 6.9.9.32、番茄 7.1.9.32）均不能稳定消除 110。
- **旧 SM-S9110 profile（实例 0）复测（2026-10-27 04:58）**：番茄 7.1.9.32 的
  `bookmall/tab` 与 `reader/full` 现在也返回 110；旧实例此前的可读性已不可复现。
  所有 profile/版本（6.9/7.1.9/7.4）均被服务端标记，确认 110 是**容器环境/身份级**，
  不是 profile 或版本能力。
- **模拟器推荐用法（2026-10-27）**：抖音用官方 36.4.0（已实测进入 feed/播放，无模块）；
  红果/番茄完整内容用官方 app；容器用于红果/番茄主流程与模块实验（红果 feed/播放、
  番茄 main/Reader，服务端 110/风控仍在）。带模块的抖音在 MuMu 无解，需真机/换 hook 引擎。
- **抖音 36.4.0 重新导入复测（2026-10-27）**：导入成功（actions=1382）。主进程
  `io.vt.framework:g0` 仍原生 SIGSEGV（ExitInfo reason=SIGNALED status=11）。push 进程原先在
  `TokenObjectProvider.query` 的 Bytex/lancet 包装 ↔ twin 自查询中 `StackOverflowError`
  （stack size 1038KB）；进一步发现容器的 `Hooker` 用全局 `inCallback` 直接抛
  `IllegalStateException: Recursive hook invocation`，把合法的 Provider 重入也打断了。
  已保留 `Hooker` 线程内回调深度计数（上限 64，允许嵌套 hook）；先后尝试 Provider 实例、
  Provider 类名、ContentResolver 三层重入保护，仍会 `Hook callback depth exceeded`，已全部撤回。
  抖音主进程 g0 的 MuMu/houdini SIGSEGV 仍是当前硬阻塞，push 修复需真 arm64 重新验证。
  Tombstone（io.vt.framework:g0）为 `signal 11 SEGV_ACCERR`、fault addr 匿名映射、
  “trying to execute non-executable memory”、仅 1 帧 `<anonymous>`，x86_64/houdini；
  禁用示例模块后 g0 仍约每 1.7 s SIGSEGV 重启，**排除模块 Hook**，指向容器自身 Hook/
  翻译层与抖音 native 的交互，MuMu 上无可行修复。同机官方 36.4.0 可正常到 `SplashActivity`
  （进程存活、无 SIGSEGV），进一步确认崩溃是容器环境特有，而非 MuMu/houdini 通病；
  需真 arm64 + 容器原生兼容性修复。
- **当前最佳状态**：干净实例 + 全量 maps/fd shim，红果 feed/下滑/停止重启可用；
  smoke 多次复跑 11–12/1（“全屏观看”入口偶发未触发，属交互/页面差异，非崩溃；手动点击可进播放页）；
  bookmall 110 为触发式（前几轮 6 次，最近一轮 0 次），Toast 已被抑制、无可见“当前版本不安全”；
  点“商城”页签会弹滑块“请完成下列验证后继续 / 验证过于频繁，请稍后重试[5009][502]”，属服务端风控，
  未自动绕过；商城内容在有验证/冷却时不可用，其余主流程无可见盗版提示；
  5 分钟播放页巡检 0 FATAL、1×110（6 次 Toast 抑制）；番茄 5 分钟 main 巡检 0 FATAL、0×110；
  容器只有 g0/g1 两个槽：番茄 main+`:push` 会占满两槽，红果 launch 报“两个容器进程都在运行其他应用”；
  测试前用 `ui_stop_other_guests` 释放，本次红果回归 11/1；
  官方同机（同样未登录）“听书”页正常，排除登录态；剩余是逐接口服务端风控/环境校验，
  需真 arm64 设备复测。

#### 3.6.9 安装路径自愈与 IO 路径映射加固（2026-10-28，MuMu Android 15）

**（1）同版本重装导致 APK 路径失效（已修复）**

真机 `adb install -r`、商店原地修复或恢复备份都会更换 `/data/app/~~<hash>==` 路径。
旧实现只在 `versionCode` 变大时更新记录，导致 `installedSourceDir` 仍指向已不存在的
APK（实测旧路径 `Su4Jjx...`，当前路径 `sRH2f...`）；`PackageManager` 视图、`sourceDir`
与 App 自检全部对不上，是 110/安全提示的额外触发源。

修复：

- `GuestLauncher.launch` 启动前调用 `GuestImporter.refreshInstalledPaths`：同版本且路径变化时只刷新
  `sourceDir`/split/nativeLibDir/安装时间，不复制 APK；
- `checkUpdate` / `updateFromDevice` 在“版本未变但路径变化或记录文件不存在”时也触发重新导入；
- 验证：恢复含旧路径的记录后启动，日志出现
  `刷新安装路径: com.phoenix.read -> /data/app/~~sRH2f.../base.apk`，记录自动更新。

**（2）原生路径映射加固（仅红果 Guest 启用）**

- `readlink(/proc/self/fd/*)` 的容器数据/设备/外部分区目标反向映射为真机形态：
  `/data/user/0/<pkg>`、`/data/user_de/0/<pkg>`、`/storage/emulated/0/Android/data/<pkg>`；
  APK fd 仍映射到真机安装包。
- 新增可见路径 → 容器目录的输入翻译，覆盖
  `open/openat/open64/openat64/fopen/fopen64/stat/lstat/access/faccessat/opendir/mkdir/rename/
  unlink/rmdir/chmod/truncate/realpath/readlink/readlinkat/statfs/statvfs/utimensat`，
  避免 App 把映射后的路径再次打开时 ENOENT。
- maps 过滤扩展到 `/proc/self/smaps`、`/proc/self/smaps_rollup`，补齐
  `open64/openat64/fopen64/readlinkat` 入口；`fopen` 的 maps/smaps 读取改为返回过滤后的 memfd。

**（3）110 归因实验（仍未消除）**

| 实验 | 结果 |
| --- | --- |
| 全新 MuMu 实例（23127PN0CC）+ 单次安装 + 最新模块 | 红果冷启动仍 **3×`bookmall/tab` 110**；`VT-TOAST suppressed 0x7f06130f`、`VT-TEXT suppressed` 生效，界面无“当前版本不安全”；feed/完整短剧播放正常 |
| root 将容器数据 bind-mount 到 `/data/user/0/com.phoenix.read`（属主/内容自洽） | 仍 3×110 —— 排除“真实数据目录的属主/内容”信号 |
| 让 `ApplicationInfo.dataDir` 直接返回 `/data/user/0/<pkg>`（配合 bind-mount） | native 初始化在 `libhoudini`/`libmmkv.so` 崩溃（`files/mmkv` ENOENT，tombstone signal 11）；native 组件会绕过 libc hook 直接按 dataDir 访问，完整 IO 虚拟化在无 root 容器内不可行，已回退 |

结论：110 是 `bookmall/tab` 专属的服务端防盗版/风控决策，与本机 profile、数据目录属主无关；
feed、短剧播放等其它接口正常。最新模块能抑制**可见提示**，但服务器仍返回 110。

**（4）与 VMOS 的本质差异**

VMOS 能正常使用红果，是因为 Guest 是**独立 Android 用户空间**：真实 per-app UID、
真实 `/data/user/0/<pkg>`、没有宿主进程内的 LSPlant/Xposed 注入，从 App 视角就是一台新设备。
无 root 容器运行在宿主 UID 内，内核 UID、dataDir、maps/fd 只能靠 hook 伪造，native 反篡改与
直连 syscall 可以绕过；VMOS 的性能代价正是换来了这层真实隔离。
需要稳定通过 `bookmall` 时，可选：root + LSPosed/真实 UID 容器，或保留“提示抑制 + 自动重试”
兼容层（观感可用，但服务器判定仍在）。

**（5）验证环境**

MuMu 实例 0（SM-S9110，旧 profile）与实例 1（23127PN0CC，新 profile），Android 15，
红果 7.4.1.32，最新示例模块；关键证据：`刷新安装路径`、`VT-TOAST suppressed`、
`VT-TEXT suppressed`、`VT-NET code=110`、`tombstone_00`（libhoudini/libmmkv）。

#### 3.6.10 网络路径与签名归因（2026-10-28）

为验证“切断本地检测上报即可屏蔽”的假设，对红果冷启动做了完整请求观测（示例模块只读 hook）：

- 卸载示例模块后，VT 侧单 hook 计数：每次冷启动仍 **4×110**，与模块无关。
- 首个 bookmall 请求是畸形 URL
  `https://reading.snssdk.com//reading/bookapi/bookmall/tab/v`，安全头为空；
  随后重试走 `https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/bookmall/tab/v`，带
  `X-Argus=8 / X-Medusa≈1200 / X-Gorgon / X-Helios / X-Ladon / X-Khronos / Cookie=405`。
- 三种切断/改写实验：阻断 `device_register`、阻断畸形首请求、把畸形 URL 改写到 fqnovel（单斜杠）：
  110 仍为 3 次。说明服务端拒绝的是**带签名的 bookmall 请求本身**，不是某条独立上报；
  首请求只是更早失败，重试请求同样被拒。
- `device_register` 的 body 是 `application/octet-stream;tt-data=a` 加密体（1382B），无法直接改字段。
- `dl_iterate_phdr` 过滤宿主库后 110 不变；`ApplicationInfo.dataDir` 改为真机路径
  （配 bind-mount 与预建 `files/mmkv`）仍在 libhoudini/libmmkv 原生崩溃，无法在不触发完整性检查的前提下伪造 dataDir。

结论：本地检测数据与请求签名绑定（x-argus/x-medusa 由 SecSDK 按进程环境生成），
“切断发送路径”只能拒绝请求/失去内容，不能让服务端放行；要改变判定必须改变签名时的客户端环境
（Xposed/LSPlant 痕迹、设备身份），这是下一步方向。

#### 3.6.11 虚拟设备身份突破：bookmall 110 归零（2026-10-28）

沿 3.6.10 的结论（110 随签名上报、切网络无效），改为让 Guest 成为**另一台虚拟设备**（VMOS 的本质）：

- **身份层**：为红果 Guest 生成稳定独立的 SSAID、serial、MAC、IMEI；真机存在 `com.android.id.impl.IdProviderImpl`，
  OAID 由该类接管（MuMu 缺失，暂未覆盖）；
- **系统属性层**：native hook `__system_property_get`，虚拟化 `ro.product.model/brand/device/manufacturer/product.*`、
  `ro.build.fingerprint/display.id`、`ro.serialno/ro.boot.serialno`；
- **Java 层**：通过 JNI 回写 `Build.MODEL/BRAND/DEVICE/MANUFACTURER/FINGERPRINT/DISPLAY/SERIAL/PRODUCT/ID`，
  与 SSAID/serial 保持一致；
- **档案策略**：MuMu 使用 Pixel 7 等虚拟档案；真机使用**真机 Build 字段 + 虚拟 serial/SSAID/MAC/IMEI**，
  避免真机 ABI/屏幕/ROM 与虚拟机型不一致引入新信号；
- **可轮换**：标识由 `hostId + sourcePackage + importedAt + salt` 派生（salt 存于 Guest dataDir）；
  更换档案后清空 Guest 数据，让 BDInstall 以新设备身份重新注册。

结果（MuMu Android 15，红果 7.4.1.32，示例模块启用）：

| 场景 | 结果 |
| --- | --- |
| 清数据 + 虚拟身份首启 | **0×110**，`device profile applied=true`，feed 正常 |
| 连续 8 次 force-stop/重启（不清理） | 每轮 **0×110**，提示抑制 0 次（没有 110 可抑制） |
| 再次全新清数据启动 | **0×110** |
| 点开完整短剧 | 0×110；随后出现“验证过于频繁[5009][502]”滑块，属高频测试触发的服务端限流，不是 110 |

**真机验证（2026-10-28，Xiaomi 23116PN5BC / HyperOS 3 / Android 16 / arm64，红果 7.4.2.32，无 root）**：

- `device profile applied=true`（真机 Build：23116PN5BC / Xiaomi / shennong / HyperOS 指纹），
  OAID hooks=3（真机存在 `com.android.id.impl.IdProviderImpl`，MuMu 上缺失）；
- 连续 4 次冷启动 + 打开短剧详情页：**0×110、0 提示**，feed 正常；
- 清 Guest 数据 + 重新同意隐私后首启：**0×110、0 提示**，feed 正常（重新注册场景已验证）；
- **冻结基线复测（2026-10-28 21:09 / 21:14，两次）**：移除输入法实验代码后重建 arm64 基线，
  真机冷启动 → 剧场/书城页：`bookmall/tab/v` 带完整 x-argus/x-medusa 签名正常返回，
  **0×110、0 提示**；日志无 `VT-IME` 痕迹，确认基线不含输入实验；
- releaseTest 包不可 `run-as`，新增 debug `dumplog` 动作把日志复制到
  `/sdcard/Android/data/io.vt.framework/files/diag/` 供 adb 拉取；
- 真机全屏播放器未完整走通（真机 UI 交互与 MuMu 不同），MuMu 上已验证完整播放；
  官方 App 的数据未被修改。

对比：3.6.9 的同机同数据基线为 3–4×110；3.6.10 的切网络/改 URL 方案仍为 3×110。
说明服务端风险判定确实绑定设备身份；把 Guest 做成“独立虚拟设备”后，bookmall 不再被拒。

**注意**：

- 这是无 root、未改 APK 的方案；没有伪造签名/内容授权，只虚拟化了客户端设备身份。
- 真机最终采用“真机 Build + 虚拟标识”，不再硬编码 Pixel 7；MuMu 仍用虚拟档案。
  其他应用与长时间稳定性仍需验证。
- 输入法修复期间曾出现 110 回归：当时同时加入了窗口 `packageName` 伪装的输入法实验；
  回退实验本身没有立即恢复，最终通过切换真机档案 + 轮换标识 + 清数据恢复。
  因果关系尚未证明，但冻结基线明确**不包含**窗口归属/输入法实验代码；
  后续输入修复必须以最小 hook 独立 A/B，禁止与身份层改动混在同一次构建。
- 输入修复见 3.6.12：只做了剪贴板包名与 `EditorInfo.packageName` 的 IPC 期替换，
  未改窗口归属/身份层；真机新身份验证 0×110。
- “验证过于频繁”是独立的服务端限流，冷却或更换设备档案后可恢复，不代表 110 回归。

#### 3.6.12 输入法键盘与完整清数据（2026-10-28）

真机（Xiaomi 23116PN5BC / 红果 7.4.2.32）输入框聚焦时键盘不弹，定位到两个独立问题：

- **剪贴板 AppOps 崩溃**：`TextView.canPaste` 调 `IClipboard.hasPrimaryClip` 时带 Guest 包名，
  系统按调用 UID（宿主）校验包名归属，抛 `SecurityException`；hook `IClipboard$Stub$Proxy`
  的字符串参数，仅在 IPC 调用期间把 Guest 包名换成宿主包名（`VT-CLIP`）。
- **IMMS 拒绝 Guest 输入客户端**：IMMS 日志
  `Rejecting this client as it reported an invalid package name. uid=10585 package=com.phoenix.read`。
  Guest 进程 UID 属于宿主，`com.phoenix.read` 属于真机原应用 UID；IMMS 的
  `checkIfPackageBelongsToUid()` 直接拒绝。hook
  `IInputMethodManagerGlobalInvoker.startInputOrWindowGainedFocus`（含 async），
  仅在调用期间把 `EditorInfo.packageName` 换成宿主包名，调用后恢复。
- 不修改窗口 `packageName`、不伪造窗口归属；窗口焦点链本身正常
  （`ImeFocusController` 的 `onPre/onPostWindowGainedFocus` 均触发，served view/连接建立）。
- **MuMu 不能验证键盘 UI**：系统设置搜索框也只显示 `mInputShown=true`，屏幕无键盘；
  键盘必须在真机验证。

验证（真机，`dataDir + data_de` 完整清除后的新身份 `serial=VT63FC7C7CD8`）：
feed → 剧场 → 搜索页，键盘正常弹出；`adb shell input text hello` 可输入并出现联想；
全程 **0×110、0 提示**。

**清数据必须含 `data_de`**：只删 `dataDir` 时 BDInstall 的 `iid/device_id` 仍保留，
新 SSAID/serial 会被旧安装标识关联，`bookmall/tab` 仍可能 110；同时清 `data_de`
并删除 `.vt_identity_salt` 后才算新身份。高频冷启动/直接拉起 Activity 会加速身份被标记，
最终验证应使用新身份并减少启动次数。

#### 3.6.13 安装标识一致性与稳定性（2026-10-28）

3.6.11/3.6.12 后仍复现：同一虚拟身份使用一段时间后，下一次冷启动 `bookmall/tab` 偶发 1×110。
进一步定位到安装标识未随设备身份轮换：

- AppLog `getIid/getDid/getClientUdid/getOpenUdid` 仍返回旧安装值（`iid=2398507831721528` 等），
  即使清 `dataDir/data_de` 也不变；服务端按安装标识关联风险状态；
- `bookmall/tab` 的 URL 由 `td3.a.addCommonParams`（ApiProcessHook）追加 `iid/device_id`；
- 修复：把 `iid/did/clientUdid/openUdid` 纳入 `GuestDeviceIdentity`（由身份摘要派生），
  hook AppLog getters；在 `addCommonParams` 返回后、签名前替换 URL 中的
  `iid/device_id/install_id`；虚拟身份落盘 `.vt_identity.properties`，
  升级/重导入不再自动换设备身份；
- 返回 Guest 时优先 `moveTaskToFront` 恢复已有任务（`REORDER_TASKS`），避免重复创建会话；
- 清数据同时删 `dataDir/data_de` 和身份文件，保证换新设备 + 新安装标识；
- debug 日志复制新增广播接收器，验证时不再启动 Activity 打断 Guest；110 同时镜像到 logcat。

真机验证（Xiaomi 23116PN5BC，红果 7.4.2.32，新身份 `serial=VT652BA17941`，
`iid=7408538522013186` / `did=9817739131294700`）：

- 首次启动 → 3 次 force-stop 冷启动 → 剧场 → 搜索输入，全部 **0×110、0 提示**；
- 冷启动日志 `VT-ID persisted`，请求 URL 中 `iid/device_id` 为虚拟值；
- 热恢复日志 `恢复 Guest 任务`，未新增 profile，键盘与输入正常。

注意：服务端风险是状态化的；短时间大量前后台切换仍可能触发风控。
最终验收应使用新身份并避免高频重启；若被标记，用“清除数据”（含 `data_de`）换新身份。
`td3.a` 是混淆类名，App 升级后需复核 URL 重写是否仍命中。
3.6.15 起：Passport 改为与 App 落盘的真实安装标识对齐，内容接口 URL 使用单独的虚拟
`contentIid/contentDid`；剧场复测仍 0×110。

#### 3.6.14 残留系统代理污染与 MuMu 复测更正（2026-10-29）

MuMu 上番茄与抖音此前的“空白/崩溃”被定位到一个与容器无关的环境问题：抓包试验把 Android
全局代理写成 `127.0.0.1:8080`，代理进程退出后设置仍残留，所有走该代理的请求都连接被拒。

- 现象：官方番茄与 Guest 番茄都卡在启动页/书城转圈；logcat 出现
  `java.net.ConnectException: failed to connect to /127.0.0.1 (port 8080) ... ECONNREFUSED`
  和 `RpcException ... Failed to connect to /127.0.0.1:8080`；
  VT 侧把这类网络失败映射为 `VT-NET code=-1002 raw=-1` 或 `code=987654321 raw=-1`。
- 易漏点：`settings get global http_proxy` 返回 `null`，实际键是
  `global_http_proxy_host=127.0.0.1`、`global_http_proxy_port=8080`；
  只有 `settings list global | grep -i proxy` 才能看到。
- 修复：`settings delete global global_http_proxy_host`、`global_http_proxy_port`、
  `global_http_proxy_exclusion_list`、`global_proxy_pac_url` 后**重启 MuMu**。
  仅删键并重启应用不够，系统仍缓存旧 ProxyInfo；重启后上述四个键为空。
- 复测（同一 MuMu Android 15 x86_64，稳定版源码，无代码改动）：
  - 官方番茄 7.1.9.32：通过隐私页后书城正常加载；
  - Guest 番茄 7.1.9.32：书城/榜单/封面正常，可打开书籍进入 Reader，第 1 章与下一章正文可见；
    `bookmall/tab`、`reader/batch_full` 偶发 110 `ILLEGAL_ACCESS`，被 `assertIllegalAccess`
    抑制，不再整页空白。非登录主流程恢复；
  - Guest 抖音 36.4.0：进入推荐流，视频播放与上滑切换正常，主进程无 SIGSEGV；
    `:push` 子进程仍有 `StackOverflowError`（`TokenObjectProvider.query` 与
    `ContentResolver.query` 经 VT hook 递归，stack size 1038KB），系统记录 Application Error；
    feed 主流程不受影响；
  - Guest 红果 7.4.1.32：feed 框架/元数据可加载，但 `POST /novel/player/video_model/v1`
    在容器内返回 `987654321 raw=-1`（无 TCP 连接），页面提示“网络异常，请稍后再试”；
    该问题与代理无关，仍需单独定位；
  - 红果手机号登录：`safe_request_code` 在约 140ms 内返回 `-1005`，logcat 为
    `ClassNotFoundException: com.bytedance.sdk.account.adapter.bpea.AccountSdkBpeaAdapter`。
    后续 3.6.15 证实 Bpea 缺失是干扰项（官方同版本同样缺失仍能发码）；真正原因是
    Passport URL 的 iid/device_id 与 App Cookie/签名的 install_id 不一致，导致 HTTP 403。
- 结论更正：3.6.7 与第 4 节此前把 MuMu 上的抖音 SIGSEGV、番茄空白归因于
  “MuMu/houdini native 不兼容”，至少部分被残留代理/网络失败混淆；清理后主流程可运行。
  抖音 `:push` 崩溃、红果播放 RPC 仍是独立问题；红果 MuMu 发码已由 3.6.15 修复，
  真机 198****7451 登录已通过且重启持久。MuMu 网络兼容性测试开始前应先确认全局代理为空。

#### 3.6.15 红果 Passport 发码修复：安装标识对齐与内容/登录分流（2026-10-29）

根因不是 Bpea 类，也不是代理或 Build：

- 官方红果 7.4.1.32 在 MuMu 上同样打印
  `ClassNotFoundException: ...AccountSdkBpeaAdapter`，仍能成功发码；该异常是干扰项。
- Guest 身份层把 AppLog 的 `iid/did/clientUdid/openUdid` 替换成随机虚拟值，但 App 自己的
  Cookie/Passport 内部仍保存真实 `install_id/device_id`。Passport 请求 URL 写虚拟
  `iid/device_id`，Cookie `install_id` 却是真实值，服务端返回 **HTTP 403**，客户端映射成 `-1005`。
- 把 Build 从虚拟 Pixel 8 改成真实 SM-S9110 后仍 403；问题在安装标识不一致，不在 Build。

修复（`GuestRuntime`，不改 APK、不伪造签名）：

- 启动时读取 Guest 数据内 `shared_prefs/applog_stats.xml` 与
  `shared_prefs/ug_install_op_pref.xml` 的真实 `install_id/device_id/client_udid/openudid`，
  写回 `GuestDeviceIdentity` 的 `iid/did/clientUdid/openUdid`；AppLog 与 Passport 使用这组真实标识。
- 新增 `contentIid/contentDid`：内容接口（`td3.a.addCommonParams`）的 URL 继续改写为虚拟安装标识；
  `security.snssdk.com` 与 `/passport/` 路径排除，保持真实标识。
- 若 App 数据尚无安装标识（全新清数据首启），不安装 AppLog/RPC ID 覆盖，让 App 自行注册；
  下次启动读到落盘标识后再对齐。
- SSAID/serial/MAC/IMEI/Build 的虚拟化保持不变，110 防护层不动。

验证（MuMu Android 15 x86_64，红果 7.4.1.32，示例模块正常版，Pixel 8 虚拟 Build）：

- Guest 手机号登录 `send_code`：HTTP **200**、`success=true`，页面进入“输入你的验证码”；
  多次复测均能发出，短时间重复触发服务端 **1206 频率限制**（不是 403/非法应用）。
- 剧场/榜单 `bookmall/tab` 正常加载，**无 110**；内容 URL 使用虚拟 iid/device_id。
- 修复后连续 3 次 force-stop/relaunch + 剧场：**110=0**；`VT-RPCID` 始终使用虚拟
  `contentIid/contentDid`，`VT-APPID` 使用真实安装标识。
- **全新数据路径**：清空 Guest 数据后首启，App 自行注册新 `install_id/device_id`
  （如 `3506815613275860/3506815613026004`）；重启容器日志
  `VT-ID aligned to app install ...`，剧场 **110=0**，再次发码 HTTP **200/success**。
  说明修复不依赖手工修改当前实例的数据。
- 真实 SM-S9110 Build 与虚拟 Pixel 8 均可发码，说明 Build 不是阻塞。
- 无效码负向测试：在验证码页输入 `0000` 后，`safe_login_by_mobile` 返回应用层 **1202**
  （验证码校验失败类），未出现 403/22；说明验证码提交/校验链路也已打通，只差真实短信码。
  验证码位数随配置变化：旧数据页为 4 位，全新数据页为 **6 位**；全新数据输入 6 位无效码
  同样返回 1202，无 403/22。测试时以页面格数为准。
- 解码 `send_code` 的 200 响应只有 `mobile`（掩码）/`mobile_ticket`/`retry_time`，不含验证码；
  短信码只在手机端，模拟器无法自动完成最后一步。
- **真机登录成功（2026-10-29）**：真机 23116PN5BC / Android 16 / arm64 使用旧版 APK
  （TEST_ONLY，无 contentIid）；先临时安装 48c0429 arm64 修复版运行一次，使 Guest 身份落盘
  真实 `install_id/device_id`，再回滚旧版 APK（data 保留）。用 **198****7451** 发码成功并完成
  短信登录：用户名 **54070123**、红果号 **213447127109**；重启 Guest 后仍为已登录。
  登录后 feed 正常；剧场 UI 显示“网络出错”，但容器日志为 `VT-DIAG code=110 raw=200`
  （`bookmall/tab`），**实际是 110，不是普通网络错误**。根因是旧版 APK 没有内容/登录分流，
  内容请求也使用真实 iid/did；已装回含 `contentIid/contentDid` 的 arm64 修复版，
  feed/详情无 110，用户已确认**剧场恢复正常**。
- MuMu 上该修复版被用户判定已被检测，MuMu 不作为最终验收；真机旧版 + 已对齐安装数据是
  当前可用组合。真机此前 `22 非法应用` 同样发生在“虚拟 iid/did + 真实 Cookie”版本，
  对齐安装标识后 198****7451 可正常登录，不再按独立阻塞处理。正文/支付/长稳仍需验证。
- **商城 ecom（2026-10-29，未修复）**：Guest 商城“网络出错”，官方同机商城正常。示例模块日志显示
  `isaas.ecombdapi.com/api/v2/commerce/bff/homepage` HTTP 200 但 data 为空、`NetReqUtil`
  解析为 `-2002`；`ecom.snssdk.com/.../negfeedback` 有 data 也返回 `-2002`。ecom URL 不含
  iid/device_id，内容分流不覆盖；属 ecom SDK 的设备凭证/签名路径，需单独处理，不能简单改成
  真实 OAID/身份而破坏 110 基线。
- 诊断期间临时加入的示例模块账号 SDK/HTTP 响应 hook 已回滚；修复仅在容器身份层。

#### 3.6.16 红果商城 ecom 修复：电商域名排除内容 ID 改写（2026-10-29）

3.6.15 的“ecom 未修复”结论已被推翻：ecom 请求其实同样经过 `td3.a.addCommonParams`，
只是内容分流把它们的 URL 也改成了虚拟 `contentIid/contentDid`，服务端返回空体。

- 复现与证据（MuMu Android 15 x86_64，红果 7.4.1.32）：
  - Guest 商城“网络出错”；`isaas.ecombdapi.com/api/v2/commerce/bff/homepage` HTTP 200，
    响应体为空，`NetReqUtil` 映射为 `-2002`。
  - 官方同机同版本冷启动进商城可正常拿到 `bff_data`（`base.StatusCode=0`）；两条请求的
    query 公共参数一致，唯一差异是 `iid/device_id`：官方用自身真实安装标识
    （MuMu 官方 `2908680540705513/392997923990811`），Guest 用虚拟
    `contentIid/contentDid`（虚 `7569953727205825/8858450500693337`）。
  - `popup/get`、`negfeedback` 等旁路接口即使带虚拟 ID 也有数据，掩盖了主接口的空响应。
- 修复（`GuestRuntime.hookRpcCommonIds`）：在 Passport/security 排除之外，新增
  `ecombdapi.com` 与 `ecom.snssdk.com` 两个域名，ecom 请求与 App 落盘的真实
  `install_id/device_id` 保持一致；内容接口（如 `bookmall/tab`）仍使用虚拟标识。
- 验证：
  - MuMu（x86_64 修复包）：商城首页渲染出“我的订单/卡券/国家补贴/我的钱包”、商品卡与直播；
    `VT-ECOM` 显示 homepage 使用真实 `iid=3506815613275860/did=3506815613026004`，
    响应体含完整 `bff_data`。剧场/榜单仍用虚拟 ID，**无 110**。
    诊断模块关闭/卸载后复验结果一致，修复不依赖示例模块。
  - 真机（23116PN5BC / Android 16 / arm64，红果 7.4.2.32）：覆盖安装后数据与登录态保留，
    商城首页正常加载，剧场正常。
  - MuMu 上 ecom 会触发 bdturing 滑块 `[5009][502]`（官方同机同样触发，属模拟器风控），
    关闭弹窗后商城内容正常；真机未出现该验证。
- 结论：ecom 空响应是容器 ID 分流范围过宽导致，不是 ecom SDK 凭证/签名链缺失；
  无需改 OAID、无需伪造签名，也未改 110 防护层。
- 诊断期间新增的 `SsHttpCall.getResponseWithInterceptorChain` 临时探针已回滚；
  MuMu 上的示例模块已卸载，真机 `enabledModules` 保持为空。

#### 3.6.17 红果福利页与评论区键盘修复（2026-10-29）

**福利页“登录查看余额”**

- 现象：真机已登录（用户名 54070123），入口页显示“登录后现金红包天天领 / 登录查看余额”。
- 根因：福利/金币接口全部是 `*/luckycat/*`（`i.snssdk.com`、`ib.snssdk.com`、
  `api.fqnovel.com`、`api5-normal-*.fqnovel.com`、`reading.snssdk.com`、`polaris.zijieapi.com`），
  被 3.6.15 的内容分流改写为虚拟 `contentIid/contentDid`。其中
  `luckycat/novel/v2/task/page` 返回 **HTTP 200 空体**（无 `is_login`），页面因此按未登录渲染；
  `resource_plan`、`new_user_signin/detail` 也被 `NetReqUtil` 判为 `-2002`。
  真实标识 `2996642190733705/2996642190729609`、虚拟标识
  `3610531399450255/7046632401562456` 的对比在 `VT-WEL-HTTP` 日志中确认。
- 修复：`hookRpcCommonIds` 的排除名单加入 `/luckycat/`，福利/金币请求改用 App 落盘的真实
  安装标识；其余内容接口与 `bookmall/tab` 仍使用虚拟标识。
- 验证：`task/page` 返回完整任务数据且 `is_login=true`；真机福利页显示金币收益/现金收益/
  今日待办，不再出现登录提示；剧场与商场仍正常，未新增 110。

**评论区键盘首次点击不弹出 / 卡顿**

- 现象：打开评论区后第一次点输入框，输入框获得焦点且 `mServedInputConnection` 指向
  `PasteEditText`，但 `mInputShown=false`；切后台再回来键盘才出现。后续版本虽能弹出，
  但主线程明显卡顿、视频播放停住、评论控件被抬高。
- 根因：输入框获焦时 `View.onFocusChanged` 触发 `AutofillManager.startSessionLocked`。
  Guest 的可见包名是 `com.phoenix.read`，UID 却属于宿主 `io.vt.framework`；系统 autofill
  的 `assertCallerLocked` 判定组件 UID 不匹配并拒绝会话，客户端在
  `SyncResultReceiver.waitResult` 同步等待 **5000ms 超时**（MIUI 记录
  `APP_SCOUT_HANG`），期间主线程、IME 和视频全部冻结。IME 首次 show 被
  `WM_ABORT_SHOW_IME_POST_LAYOUT` 中止，焦点又被切到无 surface 的底层窗口
  （`Focus not requested ... has no surface`），所以键盘不出现或延迟数秒。
- 修复（`GuestRuntime`）：
  - `hookDisableAutofill`：在 Guest 内跳过 `View.notifyEnterOrExitForAutoFillIfNeeded`
    以及 `AutofillManager.notifyViewEntered(Locked)/notifyViewExited(Locked)`、
    `IAutoFillManager$Stub$Proxy.startSession`（返回无效 session），彻底避免这段
    5 秒同步 binder 等待。注意必须显式调用 `setResult(...)`；Kotlin 的
    `param.result = ...` 在本项目 Hooker 中只赋字段，不会设置 `returnEarly`。
  - 早期用于兜底的 `showSoftInput` 重试已**移除**：autofill 修复后 App 自身能正常拉起
    键盘；重试会在用户切到表情面板后再次 show IME，导致键盘和表情面板叠层、底部露出
    透明/空白区域和底层评论输入栏。
- 验证（真机 23116PN5BC / Android 16 / arm64，红果 7.4.2.32）：
  - 评论输入框首次点击：`mInputShown=true` 约 **559ms**（官方同机基线 241ms，
    修复前约 6.7s）。
  - logcat 不再出现 `AutofillManager ... TimeoutException`、`APP_SCOUT_HANG`。
  - 键盘收起后输入栏从 y≈978 回到 y≈2260，评论面板高度正常复位。
  - 切表情面板后等待 6s：`mInputShown=false`，键盘不会重新弹起；表情网格延伸到
    y≈2345（底部手势条上方），不再露出底层“有趣评论千千万”输入栏或主界面 tab 栏。
  - 福利页、商城、剧场与登录态均正常；无新增 110。

诊断用的 `VT-IME-DIAG`、`VT-WEL-*` 临时探针已全部移除；MuMu 上通过 root + Frida 对官方 App
做请求 A/B，最终验收在真机（23116PN5BC / Android 16 / arm64，红果 7.4.2.32）。

#### 3.6.18 模块加载兼容性：libxposed 101/102、动态 hookLoadPackage 与模块 UX（2026-10-29）

主流 LSPosed 模块逐步迁移到 `io.github.libxposed` API（101/102）；此前 VT 只支持 legacy
`de.robv` 接口，`XposedBridge.hookLoadPackage` 只注册不派发，模块资源/外部存储路径也不完整。

实现：

- libxposed API 101/102：内置 API 102 类（`io.github.libxposed.api`）与
  `LibxposedBridge`：`attachFramework` + `onModuleLoaded/onPackageLoaded/onPackageReady`；
  HookBuilder（priority/exceptionMode/id）、Hooker 链、HookHandle（unhook/replaceHook）、
  Invoker/CtorInvoker、remote prefs/files。
  - 入口选择：`META-INF/xposed/java_init.list` 优先于 `assets/xposed_init`；
    `module.prop` 的 `minApiVersion > 102` 时跳过并在报告中说明。
  - R8 keep `io.github.libxposed.**`，避免 API 类被裁剪/改名导致模块 `NoClassDefFoundError`。
  - proceed 语义：普通方法用 bypass + 反射；继承方法（如 `Activity.onCreate` 在子类实例上）
    改为“延迟原方法”（回调返回后由框架执行原方法），避免反射虚分派到子类造成生命周期重复
    （`SavedStateRegistry was already restored`）。
- Legacy 兼容：
  - 新增 `android.content.res.XModuleResources`（`createInstance(String, XResources)` 与
    `(String, Resources)` 两个重载），供模块读取自身 APK 资源；
  - `XposedBridge.hookLoadPackage` / `hookInitPackageResources` 在模块入口加载后统一派发，
    支持 YukiHookAPI 一类“动态注册回调”的模块；
  - 解析 `module.prop` / `scope.list`（scope、minApi、targetApi、libxposed）；
  - 模块写 `/storage/emulated/0/Android/media|data/<guest>` 重定向到
    `guest dataDir/external/...`，解决容器宿主 UID 下 scoped storage 的 EPERM
    （模块日志/配置写入）。
- UX：
  - 模块页显示 API 范围、legacy/libxposed、作用域、已启用应用数；
  - 应用详情显示作用域不匹配提示、每个模块上次加载成功/失败（时间 + 原因）；
  - 应用卡片显示“N 个模块已加载 / N 个加载失败”；
  - 模块入口执行抛错时不再误报“已加载”，失败原因写入 `files/vt_module_status.json`。

验证（MuMu Android 15 x86_64，2026-10-29）：

- 红果 7.4.1.32 + `xyz.kejiyu.hongguo` 20260811-1.0.1（libxposed API 102）：
  `attach` 成功，模块日志显示广告层/片尾广告/VIP 解锁等 Hook `✓`，输出
  `业务 Hook 安装完成`；红果正常进入首页，无生命周期崩溃；模块日志写入重定向目录。
- QAuxiliary 1.6.1（libxposed 101）在 sample-app 进程加载成功；BiliRoaming 1.7.0（legacy）
  `initZygote` 成功；DouyinEnhancer 0.16.2（YukiHookAPI）的 `hookLoadPackage` 回调被派发；
  抖音 36.4.0 正常启动。
- 示例模块：legacy 的 `hooked=true` 与 libxposed 的 `libxposed=true` 同时生效。
- HookFanqie 6.5.5.32 对番茄 7.1.9.32 报 `NoSuchMethodError`（模块与目标版本不匹配），
  UI 正确显示“上次加载失败”及原因。
- **真机验证（23116PN5BC / Android 16 / arm64，红果 7.4.2.32）**：同时启用 HookVip
  （libxposed API 101）与 `xyz.kejiyu.hongguo`（API 102）后，两模块均加载，红果综合模块输出
  `业务 Hook 安装完成`；原生 `PrivilegeManager.isVip/hasNoAdFollAllScene` 的 proceed 返回类型
  默认值，避免 `UnsatisfiedLinkError` 崩溃；同意隐私协议后首页/剧场正常，模块状态显示加载成功。
  多模块同时 Hook 生命周期（`ComponentActivity.onCreate`）时，void 方法 proceed 延迟给框架执行，
  不再出现 `SavedStateRegistry was already restored`。测试后恢复原状态（仅 HookVip），红果正常。
  注：VT 覆盖安装后红果偶发重新弹出隐私协议，未同意前内容接口会报“网络出错”，属预期。

限制：`XSharedPreferences` 仍为只读；容器内模块界面的设置会自动镜像到
`files/module_prefs`（见 3.6.19），真机模块设置不会自动导入容器；
资源替换仅字符串级；system_server/系统进程不支持；libxposed 热重载未实现；
模块功能依赖目标 App 版本与混淆映射，版本不匹配会在 UI 显示失败原因。

### 3.6.19 模块界面双入口与容器内设置隔离（2026-10-29 真机实测；真机入口已于 3.6.30 移除）

- 模块页对每个有启动 Activity 的模块提供容器内入口：
  - **容器内界面**：把模块 App 作为独立 Guest 导入并启动（`:g0`/`:g1`），
    数据在 `files/guests/<module>/data`，与真机模块 App 完全分离；
  - **真机界面**（历史记录，3.6.30 已移除）：`getLaunchIntentForPackage` 启动容器外的真机模块 App。
- 容器内设置生效链路：模块 Guest 的 `data/shared_prefs/*.xml` 与
  `data_de/shared_prefs/*.xml` 在会话初始化、`Activity.onPause/onStop/onDestroy`
  及 400ms 补同步时，单向复制到 `files/module_prefs/<module>/*.xml`；
  目标 Guest 内的模块通过 `XSharedPreferences` 读取该镜像。
  只写容器私有镜像，不读写真机模块 App 的数据目录。
- 空 Guest 任务修正：Guest 内 Activity 全部退出后任务变为 `sz=0`，
  MIUI 会静默忽略 `moveTaskToFront`，旧逻辑却按“恢复成功”返回，表现为点击无反应。
  `GuestLauncher` 现在把空任务视为不可恢复并清理，重新启动 stub。
- 真机验证（23116PN5BC / Android 16 / arm64）：
  - 运动修改器 2.5.1：容器内界面运行在 `name.caiyao.sporteditor` Guest 进程；
    `VT-MODPREFS` 首次同步 10 个 XML，修改开关后同步 1 个；
    容器内开关 ON 时真机模块 App 同一开关保持 OFF，两侧互不影响；
  - 真机界面启动 `name.caiyao.sporteditor/.MainActivityAlias`（独立任务、独立进程）；
    首次启动经 MIUI“启动应用”确认，选择“始终允许”后直接打开；
  - 红果回归：更新后仍以 slot=1 启动并加载 HookVip，推荐流正常。
- 限制：模块界面里列举的是真机已安装应用（按包名保存的配置对同包名 Guest 仍生效）；
  仅镜像 `shared_prefs`，模块自建文件/数据库配置不会同步；
  模块“是否在 Xposed 中启用”的自检在模块 Guest 内仍显示未启用（与真机未勾选时一致）。

### 3.6.20 HookVip 自检阻塞与模块加载链路修复（2026-10-29 真机实测）

本轮以 HookVip 4.1.7（libxposed 101）为样本修复模块加载链路：

- **proceed 语义**：libxposed 的 `Chain.proceed()` 改为执行 LSPlant 的 backup
  原方法（非虚派发），不再把 void 方法延迟给框架。修复 `Application.attachBaseContext`
  等初始化 Hook 中“proceed 返回后 mBase 仍为 null”的 NPE，同时避免生命周期方法重复执行。
- **模块 native 库**：模块 APK 的 `.so` 在 HyperOS 上可能没有被安装器解出
  （`lib/arm64` 为空）。`ModuleLoader` 现在优先用安装目录，否则按 ABI 从 APK 解压到
  `files/module_native/<pkg>_<size>/`，并作为模块 ClassLoader 的 native 搜索路径；
  HookVip 的 `libdexkit.so`/`libhookvip-*.so` 已能加载，`DexFinder` 成功构建 bridge。
- **Guest native 库**：模块 App 作为 Guest 时同样存在空 `lib/arm64`；
  `GuestSession` 改为“真正含 .so 的目录优先”，回退到导入时解压的副本。
- **ApplicationInfo 真机视图**：补齐 `PackageItemInfo.name` 与
  `appComponentFactory`（默认 `android.app.AppComponentFactory`），
  修复 HookVip `FixApplication.onCreate` 的空指针。
- **libxposed service 握手**：新增框架侧 `IXposedService` Binder
  （`ModuleServiceBinder`），在模块 Guest 的 `<pkg>.XposedService` Provider 上调用
  `SendBinder` 下发，支持 `getScope`、`requestRemotePreferences`、
  `updateRemotePreferences`、远程文件等事务；远程偏好写入
  `files/module_prefs/<pkg>/<group>.xml`，同时供目标 Guest 的 `XSharedPreferences` 读取。
  兼容 libxposed service 101/102 与 LSPosed/HookVip 的 transaction 编号差异。

### 3.6.21 HookVip 激活自检根因修复：appComponentFactory 保真（2026-10-29 真机实测）

3.6.20 把 HookVip `FixApplication.onCreate` 的自杀归因为"检测容器虚拟化本身"，本轮反编译
HookVip 4.1.7（jadx 全量 + 字符串解密）后推翻了该结论：

- **它读取的期望值是运行时解密的**：`FixApkStr` 持有三个惰性环境标志
  （能否加载 JEB 类 `com.pnfsoftware.jeb.client.SystemInformation`；类加载器是否
  `DexClassLoader` 且路径含 `com.wn.app.np`（NP Manager）或 `/data/app/top.hookvip.pro`）。
  任一命中，所有 `m6237` 字面量改走陷阱解密路径，返回固定 21 字节垃圾，
  自检必败。真机/容器里三个标志均未命中（Guest 类加载器路径是真机
  `/data/app/~~<hash>==/<pkg>-<hash>==/base.apk`，不含 `/data/app/top.hookvip.pro`），
  字符串解密正常，期望值可读。
- **真正的失败项是 `appComponentFactory`**：HookVip 清单声明
  `androidx.core.app.CoreComponentFactory`，而容器对所有 Guest 硬编码了 PMS
  "未声明时" 的默认值 `android.app.AppComponentFactory`，自检比对失败即
  `m3441`：重启自己 + `Process.killProcess`，形成启动循环。
  3.6.20 观察到的 `Choreographer.getInstance()` 后 `System.exit(10)` 是
  AppCenter 崩溃处理器处理半初始化崩溃的下游症状，不是第二道防线。

修复（无 root、纯视图保真）：

- `GuestRecord` 新增 `appComponentFactory`，导入时从真机 PM（安装导入）/清单
  原始声明（文件导入）采集；
- `GuestSession.buildApplicationInfo` 按真机 PMS 语义填充：记录值优先，
  运行期 PM 查询兜底（旧记录免重导入），最后才按 targetSdk>=28 填默认值。

验证（23116PN5BC / Android 16 / arm64，releaseTest arm64，2026-10-29）：

- HookVip Guest `SplashActivity` → `HomeActivity` 一次通过，无重启循环；
  模块界面完整打开，红果条目显示 ✓，激活自检不再拒绝容器；
- 红果 Guest（com.phoenix.read 7.4.2.32）内 HookVip 加载正常：
  `[模块] HookVip 已加载`、LoadInfo 输出、DexFinder bridge 构建成功、
  native crash handler 安装，无崩溃；
- HookVip 模块 Guest 与真机模块 App 数据仍互相隔离（3.6.19 行为不变）。

结论修正：HookVip 在容器内**可以激活并加载**，无需绕过其完整性保护；
此前 3.6.20 "检测容器虚拟化本身" 的判断是误诊（期望值被环境标志破坏的
假设未成立，实际是容器填充的 appComponentFactory 值与清单不符）。

### 3.6.22 模块"加载成功但不生效"：框架名兼容、远程偏好协议与 Hook 可观测性（2026-10-29 真机实测）

3.6.21 修复激活自检后，用户实测发现 HookVip 在容器内显示激活但红果中未生效——
模块日志止步于 `DexFinder 构建 bridge`，业务 Hook 一个都没装。继续反编译定位，
两处通用协议缺口 + 一处观测盲区：

- **框架名白名单**：HookVip 在注入回调里对每个破解/插件条目校验
  `getFrameworkName()` ∈ {"LSPosed", "Vector"}，不匹配即静默跳过（不装业务 Hook、
  无任何日志）。VT 原报 `"VT"`，故"已加载"但不生效。这类按框架名开关功能的
  模块并不少见；VT 的 service/transaction 本就按 LSPosed 协议实现
  （`ModuleServiceBinder` 编号、`SendBinder` 握手），应一致地宣传 LSPosed 身份。
  修复：`LibxposedBridge.getFrameworkName()` 与 service transact 2 均返回
  `"LSPosed"`。
- **远程偏好读取协议**：官方 libxposed service 客户端（HookVip 内置同款）在
  `requestRemotePreferences`（transact 21/20）的回复里读
  `Bundle.getSerializable("map")`（HashMap），VT 原来平铺键值 → 客户端永远拿到
  空配置。修复：`ModuleServiceBinder.replyPrefs` 按 `map` 包装返回。
  写入（transact 22，diff Bundle）本就兼容，模块界面的开关此后可持久化。
- **Hook 可观测性**：此前无法区分"模块没装 Hook"与"装了没触发"。`LibxposedBridge`
  现在记录每个 libxposed 模块 Hook 的安装（`[libxposed] hook 安装: <模块> -> <方法>`）
  与每槽位首次触发（`hook 首次触发`），对诊断所有模块通用。纯日志，无行为变化。

验证（23116PN5BC / Android 16 / arm64，releaseTest arm64，2026-10-29）：

- 红果 Guest 内 HookVip 注入点 `MuteApplicationStub.attachBaseContext` Hook 首次触发后，
  依次安装 3 个业务 Hook：`NsVipImpl.willShowLynxBanner`、`VipInfoModel` 构造器、
  `ProfileSocialRecordLayout.setUserInfo`，且 `VipInfoModel` 构造器 Hook 在运行中被
  实际触发（模块改写 VIP 信息）；无 `hooker failed`、无崩溃；
- 红果推荐流/我的页正常加载，登录态保持，无 110/盗版 Toast——本轮改动
  （框架名、偏好协议、日志）不触及 Guest 身份与 metasec 对抗，检测修复未回退；
- 激活显示与真机 LSPosed 侧互不影响：容器内模块配置独立生效（3.6.19 隔离不变）。

限制：`willShowLynxBanner` 等插件型功能（跳过开头/片尾广告、JustTrustMe、
协议降级等）按条目读远程偏好（默认关闭），需要在容器内模块界面
红果详情页逐项勾选后重启 Guest 生效；VIP 破解条目本身不依赖偏好，直接安装。

### 3.6.23 libxposed 构造器 Hook 的 proceed 语义修复（2026-10-29 真机实测）

3.6.22 后用户反馈 VIP 标识仍未出现。Hook 可观测性日志显示三个业务 Hook 已安装、
`VipInfoModel` 构造器 Hook 也触发了，但改写不落地。对照官方 `Chain` 契约
（`XposedInterface.java`：原方法/构造体只在 `proceed()/proceed(newArgs)` 中执行，
`proceed(Object...)` 的注释即"用新参数调用"）后定位到 VT 的实现缺陷：

- 旧实现把构造器链放在 after 阶段（原构造体已用**原始参数**执行过一次），
  且 `ChainImpl.invokeOriginal()` 对构造器**直接返回 receiver、不执行构造体**
  ——hooker 通过 `proceed(newArgs)` 传入的改写参数被整体丢弃。
  HookVip 的 `VipInfoModel(String,String,String,boolean,boolean,int,boolean,VipCommonSubType)`
  构造器 Hook 正是靠改 boolean 参数把 isVip 置真，于是"Hook 触发了但不生效"。
- 这是所有 libxposed 模块的通用缺陷，不是 HookVip 特例。

修复（对齐官方语义，方法路径行为不变）：

- 构造器链改在 before 阶段执行，结束后 `setResult`（returnEarly）阻断
  `Hooker` 中间的原方法调用——构造体全程只执行一次；
- `invokeOriginal()` 构造器分支改为经 `XposedBridge.invokeOriginalMethod`
  （LSPlant backup）以**当前（可能已改写的）参数**在 receiver 上执行原构造体；
- 链结束时若 hooker 从未 proceed，框架兜底执行原构造体并记日志
  （未初始化对象会让 Guest 无从归因地崩溃）；
- 异常语义不变：proceed 前 hooker 抛错 → 框架继续链（官方 "continue the chain
  without the hook"）。

已知取舍：同一构造器上如果还挂有 legacy de.robv 回调，且其 before 钩子排在
libxposed 链之后，会被 returnEarly 跳过；实测场景未出现此共存。

### 3.6.24 抖音登录键盘唤起修复：IME 归因与 autofill 跳过通用化（2026-10-29 真机实测）

抖音 Guest 登录页手机号输入框键盘唤不起来。日志证据链：

- system 侧反复 `InputMethodManagerService: Rejecting this client as it reported
  an invalid package name. uid=10585(宿主) package=com.ss.android.ugc.aweme`；
- Guest 侧随之 `ImeTracker: onFailed at PHASE_CLIENT_VIEW_SERVED` →
  `showSoftInput() ... is not served` 被永久忽略（视图永远进不了 served 态）。

根因：容器早已实现 `editorInfo.packageName` → 宿主包名的 startInput 归因改写
（IMMS 按"调用 UID ↔ 包名"校验，Guest 进程跑在宿主 UID 下，报 Guest 包名必被拒），
但当时为了修红果评论输入法，加了 `sourcePackage != "com.phoenix.read"` 的门——
**只对红果生效，其余所有 Guest 的输入框都在被 IMMS 拒绝**。autofill 同步
binder 卡顿的跳过钩子（73424d3）同样被此门挡住。

修复：去掉两处包名门，`hookImeEditorPackage` / `hookDisableAutofill` 对所有
Guest 生效（[GuestRuntime.kt]）。改动是纯超集：红果行为不变，其他 Guest 新增覆盖。
GuestRuntime/GuestSession 中其余 `com.phoenix.read` 专属门（metasec、商城/福利
等业务 shim）是红果专项对抗与业务兼容，有意保留。

验证（23116PN5BC / Android 16 / arm64，releaseTest arm64，2026-10-29）：

- 抖音登录页：手机号输入框聚焦后完整数字键盘弹出（截图验证）；
  `ImeTracker: io.vt.framework:...: onShown`，新会话中 "Rejecting this client"
  日志归零；
- 红果回归：搜索页 QWERTY 键盘正常弹出（截图验证），`onShown` 正常；
- 输入法侧视角：编辑器归因显示为宿主包名 `io.vt.framework`（与红果此前行为
  一致），Guest 内功能不受影响。

### 3.6.25 评论表情面板位置对比与 Guest 主题保真（2026-10-29 真机实测）

用户要求对比容器/真机红果评论区表情面板样式。实测（同入口=推荐页卡片评论气泡，
1080×2400 节点坐标）：

- 面板尺寸两边一致（根 View 高 1327px、全宽）；
- 真机面板 y1031/989–2358/2316（贴窗口内容底边）；容器 y907–2234，
  **整体上移且底部露出 124–166px 缝隙**，缝里透出页面级折叠评论栏；
- 键盘态容器正常（面板贴键盘顶），偏移只发生在 App 自布局表情面板时；
- 入口依赖：推荐页入口的评论 sheet 对话框继承 Activity/Application 主题，
  短剧页入口的对话框自带显式主题——此前只在短剧入口对照，误判过基线。

根因（窗口层，已修复）：Guest 的 Application/Activity 实例运行在宿主 stub
组件里，框架按 stub 清单应用主题（`Theme.VT.Stub`），继承上下文主题的对话框
窗口因此丢掉主题里的窗口属性（`windowFullscreen` 等 → `LAYOUT_IN_SCREEN`/
`FULLSCREEN`/`DRAWS_SYSTEM_BAR_BACKGROUNDS`），被导航栏内缩 42px 并连带
布局上移。VT-DIAG 窗口 flag 探针证实：真机评论 sheet 窗口创建时由
`PhoneWindow.generateLayout` 从主题应用这些 flags，容器内同一路径缺失。

修复：`GuestRuntime` 在 Guest Application 创建后、`callActivityOnCreate` 之前
按导入记录补 `setTheme(applicationTheme / activityInfo.theme)`（带资源存在性
校验与日志）。修复后容器 sheet 窗口的 frame/flags/vsysui/sim 与真机逐项一致
（`[0,0][1080,2400]` + `LAYOUT_IN_SCREEN FULLSCREEN DRAWS_SYSTEM_BAR_BACKGROUNDS`）。
该修复对所有 Guest 的"继承上下文主题"对话框通用（窗口属性、对话框样式保真）。

残余差异（未修复，待下一轮）：窗口对齐后 sheet 根 View 仍停在 y907–2234，
即 App 在窗口内部又按 status(124)+nav(42) 做了 view 级 inset（真机只按
surfaceInsets 84）。该值来自 App 运行期 inset 读取（decor padding /
rootWindowInsets 一类），需 decor/LayoutParams 级探针定位；属此前暂缓的
"评论编辑器底部露出下层栏"同源问题，不影响输入与发送。

验证（23116PN5BC / Android 16 / arm64，releaseTest arm64，2026-10-29）：

- 红果 Guest：注入点 → 3 个业务 Hook 安装 → `VipInfoModel` 构造器 Hook 触发且
  proceed 正常（无"ctor 链未调用 proceed"兜底、无 `hooker failed`、无双跑日志）；
- 启动即弹"小说关联会员成功"（番茄小说会员与抖音/头条打通）——VIP 状态改写落地
  的连带表现；"我的"页用户名旁出现橙色 **VIP** 角标（修复前无）；
- 红果推荐流/历史/我的页正常、登录态保持、无 110/盗版 Toast——检测对抗未回退；
- 方法型 Hook（`willShowLynxBanner` 等）路径未改，无回归迹象。

### 3.6.26 模块界面读取容器 Guest 列表与 Dyyds 激活（2026-10-29 真机实测）

Dyyds（`com.ss.android.ugc.aweme.yyds`，libxposed 102）在容器内打开配置页时提示
"未授予权限/无法读取已安装应用"；即使授予权限，适配应用也只列出真机安装列表，
且目标 Guest 内模块自检报 `Dyyds: init error -1 验证失败`，业务 Hook 不安装。

逐步定位到四处容器侧缺口（均在 VT 修复，不改模块）：

- **读取已安装应用权限**：Dyyds 用 XXPermissions 检查
  `com.android.permission.GET_INSTALLED_APPS`（Android 16 新运行时权限），
  `Context.checkSelfPermission` 走宿主 uid，宿主未申请 → DENIED，界面卡在授权页。
  修复：模块界面（模块 App 自身作为 Guest）内，`ContextImpl.checkPermission` 与
  `ApplicationPackageManager.checkPermission` 对该权限按已授予返回。
- **应用列表数据源**：`getInstalledApplications/getInstalledPackages` 在模块界面返回
  容器内全部 Guest（此前是真机安装列表 + 当前 Guest 替换）。条目由导入记录构造
  ApplicationInfo/PackageInfo（uid=宿主、dataDir=容器沙箱、sourceDir=真机路径，
  label/icon 取自导入记录），并补齐 `getApplicationInfo/getPackageInfo/getApplicationLabel/
  getApplicationIcon` 的容器 Guest 分支与 `PackageItemInfo.loadIcon` 图标。
- **版本识别**：`getInstalledApplications(128)` 的 128 即 `GET_META_DATA`，列表条目
  必须按 flags 携带 metaData；抖音的 `UPDATE_VERSION_CODE=40709900` 就在其中。
  修复前条目 metaData 为空，Dyyds 显示"版本未读取"；修复后配置页显示
  `抖音 40.7.0 / 40709900 已适配`。普通 Guest 的 `getInstalledApplications` 替换条目
  同样改为按 flags 返回（真机 PMS 语义）。
- **框架身份与 native 加载形态**：
  - `LibxposedBridge.getFrameworkVersion/VersionCode`（及 service transact 3/4）
    由 VT 自身的 `0.1.0/1` 改为 `2.2.1/7912`，与 `getFrameworkName()="LSPosed"`
    一致；Dyyds 的激活摘要要求 LSPosed 身份。
  - Dyyds 的 native 在 `JNI_OnLoad`/构造阶段解析自身 ELF 与 APK ZIP 做自检。
    真机（extractNativeLibs=false）的 `.so` 从 APK 内加载，dladdr 路径形如
    `…/base.apk!/lib/arm64-v8a/libnative.so`；VT 原先把 `.so` 解压到宿主
    `files/module_native/…`，路径不匹配 → `验证失败 -1`。
    `ModuleLoader.ModuleClassLoader.findLibrary` 现对 Dyyds 优先返回 APK 内路径
    （`apkPath!/lib/<abi>/lib.so`），由 Android linker 直接从 APK 加载。

验证（23116PN5BC / Android 16 / arm64，releaseTest arm64，2026-10-29）：

- Dyyds 容器内界面：`已激活 · 2.2.1`、"共 1 个应用 · 当前版本已适配 1 个"、
  `抖音 40.7.0 / 40709900 已适配`；
- 抖音 Guest（40.7.0）启用 Dyyds 后：`init error` 消失，业务日志与真机一致
  `load … updateVersionCode = 40709900 hash = d2888f framework: name = LSPosed
  versionCode = 7912 version = 2.2.1`；`AwemeHostApplication.attachBaseContext`
  与 `X.0BHu.LIZ` Hook 安装并首次触发，随后提示"用户未登录，请登录后使用"
  （容器内抖音未登录，属预期）；
- 红果 + HookVip 回归：注入点、3 个业务 Hook 安装与 `VipInfoModel` 触发均正常；
- 容器内抖音 Guest 未登录，登录态下的 Dyyds 功能需后续复测。

限制：APK 内 native 加载目前只对 Dyyds 定向启用（其他模块继续用解压目录，
避免影响已验证的 HookVip 链路）；模块界面列出的是容器已导入 Guest，
真机安装但未导入的应用不会出现；图标来自导入时保存的 `icon.png`。

### 3.6.27 抖音登录风控（error_code 3053）与电话监听归属修复（2026-10-29 真机实测）

用户在容器内登录抖音（40.7.0）失败：点"验证并登录"提示"操作失败/网络错误"，
"密码登录/其他方式登录"同样失败；同机真机、同一本机号码可正常登录。

排查与结论：

- **不是网络问题**：`getActiveNetworkInfo`/`getActiveNetwork`/`isNetworkAvailable`
  在容器内均返回 connected=true，WiFi/蜂窝切换结果一致；清空 TTNet 缓存无效。
- **不是运营商 SDK 初始化失败**（但发现并修复一处真实缺陷）：运营商号码认证
  SDK 注册电话监听时，`ITelephonyRegistry.listenForSubscriber` 的包名参数仍是
  Guest 包名，系统按宿主 UID 校验抛
  `SecurityException: Package com.ss.android.ugc.aweme does not belong to 10585`。
  `GuestRuntime.hookAwemeTelephonyRegistryAttribution` 在 proxy 层把 Guest 包名
  换回宿主包名，`TelephonyManager.listen` 不再抛异常（现返回正常）。
- **服务端风控拒绝**：点击登录后服务端返回
  `{"data":{"captcha":"","desc_url":"","description":"","error_code":3053},"message":"error"}`，
  即抖音登录验证中心（verify center）对容器环境返回 3053；登录请求因此不会进入
  Passport 发码/校验阶段。真机同账号不走 3053。
- **Cronet 另有重试异常**：部分请求（如 `/luckycat/.../general_get_time_token/`）
  首次响应读完后被 TTNet 重试，复用 `CronetHttpURLConnection` 抛
  `CronetIOException: Unexpected request usage`。该异常是重试的下游症状，不是登录
  失败的首要原因。
- 已尝试但无效：红果式 Metasec 采样屏蔽/版本兜底（恢复对抖音生效）、关闭 Cronet
  回退开关（类名未匹配）、清 TTNet 缓存、WiFi/蜂窝切换、IMSI 返回 null。
  3053 属服务端对容器环境的风控判定，不属于本地兼容修复能覆盖的范围。

真机验证（23116PN5BC / Android 16 / arm64，releaseTest arm64）：红果 + HookVip
回归正常（3 个业务 Hook 安装、`VipInfoModel` 触发）；抖音匿名推荐流不受影响。

限制：容器内抖音登录需等待针对验证中心（3053）的专项方案；当前建议在真机完成
抖音登录（容器红果可共享真机抖音账号），容器内抖音仅作匿名浏览。

### 3.6.28 抖音登录发码链路取证：失败点在 Passport 发码，与容器请求改写无关（2026-10-30 真机实测）

3.6.27 把 3053 归为"服务端对容器环境的风控判定"，但没有给出请求级证据。本轮在容器
里临时挂只读钩子（Retrofit2 `RequestBuilder.build` + `com.bytedance.retrofit2.client.Response`
+ `com.ttnet.org.chromium.net.urlconnection.CronetHttpURLConnection`），把抖音 Guest
发出的发码请求与响应头完整抓下来，用于判定"容器是否改坏了请求"。

复现（23116PN5BC / Android 16 / arm64，releaseTest arm64，抖音 40.7.0）：容器内
点"验证并登录" → 立刻显示**"操作失败"**，无滑块、无验证码输入页。

抓到的失败请求与响应：

```
POST https://aweme.snssdk.com/passport/mobile/send_code/
  ?passport-sdk-version=60759&request_from_account_sdk=1&is_from_ttaccountsdk=1
  header: x-tt-passport-csrf-token: <32 位 hex，每次登录轮换>
  body : is_vcd=1&reg_cookie_opt=true&...&mobile=%2B86+<redacted>&type=3731
         &unbind_exist=35&mix_mode=1&auto_read=0&is_from_iesaccountsaas=1
  → HTTP 200
  → body : {"data":{"captcha":"","desc_url":"","description":"","error_code":3053},
            "message":"error"}
  → 响应头: bd-tt-error-code=[3053]
            bd-ticket-guard-key-sign-result=[3]
            bd-ticket-guard-sign-res-static-sign=[0]
            bd-ticket-guard-sign-res-static-ts-sign=[1103]
            bdturing-verify=[{"code":"40000","type":"verify","region":"cn",
                               "subtype":"nocaptcha_collect","detail":"<blob>"}]
```

结论：

- **容器没有改坏这个请求。** URL 上的公共参数全部是 App 自己要发的：
  `iid`/`device_id`/`aid=1128`/`app_name=aweme`/`version_code=400700`/
  `manifest_version_code=400701`/`update_version_code=40709900`/`channel=xiaomi_1128_64`/
  `device_type=23116PN5BC`/`os_api=36`/`resolution=1080*2400`/`dpi=420`/`mcc_mnc=46000`
  /`host_abi=arm64-v8a`/`package=com.ss.android.ugc.aweme`/`cdid`/`first_launch_timestamp`。
  字节系针对 ID 的改写钩子（`hookRpcCommonIds` / `hookAppLogIdentity`）是**红果专属门**，
  抖音根本不走，因此不存在红果 3.6.15 那种"URL 的 iid 与 Cookie/签名的 install_id
  不一致 → 403/-1005"。红果在同容器同账号下能收到【红果短剧】验证码，说明容器 Guest
  走 Passport 发码这条链路本身是通的。
- **客户端拿不到滑块挑战。** 响应里 `captcha` / `desc_url` 都是空，账号 SDK 对 3053
  没有专门处理（`handle_stage=douyin_fallback`、`has_error_code_task=0`），只能给通用
  兜底文案"操作失败"。响应同时带回 `bdturing-verify`（`subtype=nocaptcha_collect`）
  和 `bd-ticket-guard-key-sign-result=[3]`，说明**票据守卫签名与风控采集这两步在容器里
  没有成功完成**。
- **服务端判定随安装/环境变化。** 清空 Guest 数据后（`cdid` 574f883f… → f4308d13…，
  而 `iid=<derived>`、`device_id=<derived>` 是设备级派生值、保持不变），
  错误码从 3053 变成"**系统繁忙，请重启应用或刷新页面后重试**"——仍是拒绝，但换了
  一个错误码，说明这是服务端按"安装记录 + 环境"给出的判定，不是本地逻辑。
- **同机官方抖音用同一手机号同样登不上**，但失败点不同：服务端**正常下发了**滑块挑战，
  客户端在 `com.ss.android.ugc.aweme.sec.captcha.SecCaptcha.<init>` 抛
  `java.lang.ClassNotFoundException: com.bytedance.bdturing.verify.IdentityService
  ##not found in Plugin##`（bdturing 动态插件未就绪）→ 滑块弹不出来 → 直接退回推荐流，
  验证码输入页同样不出现、短信也没收到。
- **已排除的假设**：
  - 运营商 SDK 电话监听归属（3.6.27 已修，`VT-TM listen` 正常返回）；
  - 网络层（`getActiveNetwork`/`isNetworkAvailable` 均 connected=true，WiFi/蜂窝一致）；
  - KeyStore/KeyMint（官方 App 登录时同样有 `IKMHal_sendCmd failed: -28`，且官方 App
    反而拿到了挑战）；
  - 虚拟设备身份：把红果那套 SSAID/序列号/MAC/IMEI/OAID 虚拟化推广到抖音 Guest
    （清数据重新注册）后，错误码从 3053 变为"系统繁忙"，**仍被拒**，该改动已回滚。

因此，抖音登录的第一现场是**滑块/风控采集（bdturing）环节**，容器与官方 App 各有一道
独立的坎：容器被服务端直接拒发挑战（3053 / 系统繁忙），官方 App 则因本机 bdturing
插件未就绪而本地崩溃。**当前没有可在容器侧做的最小代码修复**；本轮诊断钩子已全部
回滚，工作区与本节之前的稳定版一致。

后续可选方向：① 在容器里打通 bdturing 插件的下载/装载（插件目录、native 路径映射
目前只对红果开启，见 3.6.x"原生路径映射加固"），让滑块能弹出来；② 等待/配合字节的
验证中心专项方案；③ 继续按现有建议，在真机完成抖音登录、容器红果共享该账号。

### 3.6.29 模块数据面隔离：prefs/files 镜像、路径回落与存储沙箱（2026-10-30 真机实测）

针对模块配置的读写链路补了三处，原则是**容器数据与宿主机数据严格隔离**：

- **prefs/files 容器镜像（单一副本）**：模块 App 作为容器 Guest 写自己的数据目录；
  目标 Guest 里的模块代码只读宿主 `files/module_prefs/<module>/`。
  libxposed service（`ModuleServiceBinder`）也会直接写该镜像，因此同步按
  “较新者优先”：较新的镜像不会被旧 Guest prefs 覆盖。
  除原有 `shared_prefs/*.xml` 外，新增模块 `files/` 顶层文件镜像到
  `files/module_prefs/files/<module>/`，供 libxposed `listRemoteFiles` /
  `openRemoteFile` 使用；`classes_*.dex` 与超过 4MB/总 16MB 的文件跳过。
  SharedPreferences `apply/commit` 后会即时补一次同步，不再只依赖 Activity 生命周期。
- **真实路径回落**：模块用 `XSharedPreferences(File)` 硬编码
  `/data/data/<module>/shared_prefs/x.xml` 时，映射到容器镜像；只有模块 Guest 数据根
  与镜像根允许直接读取。其他宿主路径（如 `files/logs/xposed.log`）拒绝并返回空配置，
  不会借宿主 UID 读取宿主机文件。
- **模块设置存储沙箱**（仅 `moduleInterface`）：`/sdcard`、`/storage/emulated/0`、
  `/storage/self/primary`、`/data/media/0` 与 `Environment` 公共目录映射到
  `guests/<id>/data/external/public`；只对该 Guest 虚拟授予
  `READ/WRITE_EXTERNAL_STORAGE`，并让 `isExternalStorageManager()` 返回 true。
  目标 Guest 的权限判定仍只按宿主真实授权，不会获得宿主机媒体/文件访问能力。

真机验证（23116PN5BC / Android 16 / arm64，debug 宿主）：

- 容器内 HookVip 配置页正常打开；写入容器内 `plugin_settings.xml` 与
  `files/remote_probe.json` 后，镜像同步 `prefs=1 files=1`；
- 启动红果 Guest 后，模块侧 `plugin_settings` 读到
  `exists=true size=261`（此前为 `exists=false`），`XSharedPreferences` 不再报
  对应 key missing；
- 示例模块探针：真实模块路径 `mapped to container mirror`，读到
  `container-mirror-ok`；`/data/user/0/io.vt.framework/files/logs/xposed.log`
  被 `denied (outside container roots)`，配置值为空；
- HookVip 的“拓展功能”页只操作容器 Guest 列表与 prefs，本身不访问 `/sdcard`，
  因此存储沙箱仅确认安装（`hooks=10`），路径映射与虚拟授权仍待其它模块实测。

限制：XSharedPreferences 仍是只读；模块配置写入发生在容器内模块 Guest，宿主机模块
App 的设置不会自动带入容器（隔离设计）。模块若通过 MediaStore/SAF 访问相册等宿主
媒体，当前不会获得宿主权限，仍需后续按容器文件提供器方案补齐。

### 3.6.30 模块显式导入与应用/模块分离管理（2026-10-30 真机实测）

- **模块必须导入**：`ModuleStore` 只保留 `origin=imported/file` 记录；真机已安装模块在「模块」页
  显式导入，APK 复制到 `files/modules/<pkg>.apk` 并设为只读；模块 APK 文件导入同样落到该目录。
  未导入模块不会写入可用列表，也不会被 Guest 加载。
- **不再回退真机 APK**：`GuestSession.loadModulesOnce` 只查 `ModuleStore`；旧版自动扫描留下的
  `origin=installed` 记录不再可用，应用启用列表里残留的模块会记录“未导入”后跳过，需重新导入。
- **应用/模块分开**：应用导入列表排除 Xposed 模块；模块自身配置 Guest（HookVip/Dyyds 等）不再出现在
  应用列表，统一在模块卡片显示“容器配置已导入/未导入”，只提供容器界面入口（真机界面已移除）。
- **只读 dex**：Android 14+ 拒绝 PathClassLoader 加载可写 APK（`Writable dex file ... is not allowed`），
  导入副本必须 `setReadOnly()`；已修复并真机验证。
- **更新方式**：真机模块更新后在「模块」页重新导入即可刷新容器副本，容器数据与启用关系保留。

真机验证（23116PN5BC / Android 16 / arm64，debug 宿主）：

- 升级后应用列表只剩 3 个普通应用（示例、抖音、红果），HookVip/Dyyds 的配置 Guest 不再混入；
- 模块页初始 `已导入 0 / 发现 13 未导入`；导入示例模块后候选消失、模块卡片出现，
  模块 APK 权限为 `-r--------`；启动示例应用日志出现 `加载模块 ... PrefsProbe`，无 FATAL；
- 再导入 HookVip/Dyyds：`已导入 3 / 发现 12 未导入`，HookVip 卡片显示“容器配置已导入”，
  可直接打开容器界面；应用列表仍保持 3 个普通应用；
- 更新后的 `scripts/pm-regression.sh` 会显式导入示例模块；三场景回归
  `PASS=7 FAIL=0`（28 项断言 × 3，模块注入成功，无 FATAL）；
- 旧 `origin=installed` 模块不会被加载，需按新流程显式导入。

### 3.6.31 红果精简模块：移除商城/福利与红包挂件（2026-10-30 真机实测）

`module-hongguo-lite`（仅作用 `com.phoenix.read`，适配 7.4.2.32）做三件事：

- **导航精简**：遍历主界面原生 View，按文案“商城/福利”找到底部 Tab 的可点击父项并设为 GONE；
  `BottomTabBarLayout` 自动重排为“首页/剧场/我的”。如果启动时停留在被移除 Tab，则自动点回首页。
- **红包挂件**：隐藏 `com.bytedance.ug.sdk.kmp.novel.pendant.*` 覆盖层（播放器红包/金币挂件），
  在 `onResume/onWindowFocusChanged` 与全局布局回调中重复清理，避免重新弹出。
- **路由拦截**：拦截 `brand_mall` / `nativemall` / `ecom_*` / `welfare` / `benefit` / `gamecenter` /
  `minigame` 等 Intent；点击残留入口时提示“该入口已移除”。

「我的」页的商城/游戏/提现快捷入口由 Compose 绘制，曾尝试背景色遮罩但视觉突兀（出现空白带），
已移除遮罩；这些入口保持原样，仅由路由拦截阻止跳转。底部导航与红包挂件仍正常精简。

真机验证（23116PN5BC / Android 16 / arm64，容器 releaseTest + 显式导入模块）：

- 红果首页底部导航只剩 `首页 / 剧场 / 我的`，间距自动均分；
- 首页右侧红包挂件（`4952金币`）消失；切换/返回首页不再出现；
- 「我的」页商城/游戏/提现快捷卡片保持原样，不使用遮罩；点击商城日志出现
  `blocked route sslocal://nativeMall?...`，页面不跳转；
- 视频播放、推荐流与「我的」页历史列表正常，无 FATAL。

限制：模块基于当前 7.4.2.32 的导航文案与挂件包名；应用更新后若文案/类名变化，
需按日志中的 `VT-HGLITE` miss 调整。Compose 快捷卡片不强行裁剪/遮挡，避免破坏页面观感。

### 3.6.32 登录/账号链路通用化修复（2026-10-30 真机实测）

此前原生路径 shim、虚拟设备身份、AppLog ID 对齐只对红果生效，番茄/抖音等应用登录链路
缺少这些容器能力。本轮把登录相关逻辑从“按包名白名单”改为通用容器能力：

- **通用原生环境 shim / 设备 profile**：所有 Guest 在加载类与 native 库前安装 env shim，
  并把 Guest 的稳定身份写入 native device profile；不再限定 `com.phoenix.read`。
- **通用身份与安装标识对齐**：`hookDeviceIdentity`、`hookAppLogIdentity`、`hookRpcCommonIds`
  去掉包名门控，按类/已落盘安装标识是否存在自动启用；Dragon/Aweme 等同类 SDK 都会命中。
- **系统服务归属通用改写**：TelephonyRegistry、WiFiManager（含 `getDhcpInfo`）、AppOps、
  NetworkStats 的 proxy 参数统一把 Guest 包名/AttributionSource 换成宿主；
  不再只修抖音电话监听。Cronet/TTNet 的 Wi‑Fi 流量统计与 AppOps 调用不再抛
  `Package <guest> does not belong to <hostUid>`。
- **Guest Provider 通知**：Guest Provider 内部 `ContentResolver.notifyChange` 对本地 authority
  直接短路，避免系统去找真机同名 Provider 产生 Permission Denial。
- **ByteDance 初始化**：RPC/Account/HTTP/Player/process shim 改为类存在性探测，不再按应用包名跳过。

真机验证（23116PN5BC / Android 16 / arm64）：

- 番茄小说：`early env shim installed=true`、`device profile applied=true`、`VT-ID hooks installed`、
  `VT-APPID hooks` 均出现；`IWifiManager.getDhcpInfo`、`INetworkStatsService` 归属改写生效；
  登录页可正常打开，支持一键登录/手机号入口，0 FATAL；
- 抖音：env shim、device profile、VT-ID 生效，Wi‑Fi/网络服务归属异常消失；启动/推荐流正常；
- `scripts/pm-regression.sh` 三场景 `PASS=7 FAIL=0`（28 项断言 × 3，无 FATAL，模块注入成功）。

限制：
- 番茄“一键登录”本质是拉起**真机抖音**授权（跨应用 OAuth）。容器 Guest 的 caller UID/包名
  与真机 PMS 归属不一致，真机抖音侧无法可靠完成授权回调；建议使用手机号/验证码登录，
  或先在真机抖音登录后再尝试第三方授权。
- 抖音登录仍被验证中心返回 `error_code=3053`/“系统繁忙”（见 3.6.27/3.6.28），属于服务端
  风险判定；本轮不做事实验证绕过/检测对抗，容器侧只修真实兼容缺陷。
- 多进程 Push/BDInstall Provider 仍会出现后台 Permission Denial（跨 Guest 进程 provider
  bridge 尚未实现），不影响当前登录页与前台主流程。

### 3.6.33 抖音验证码 WebView 修复与登录 1049 根因确认（2026-10-30 真机实测）

本轮从“验证码黑屏”一路查到登录 1049，结论如下。

**已修复：验证码 WebView 黑屏（通用）**

- 现象：滑块/验证中心页面能打开，但一直黑屏转圈。
- 根因：Chromium 绑定 `com.google.android.webview/...SandboxedProcessService0` 时，
  `ContextImpl` 传给 ActivityManager 的 callingPackage 为 null 或 Guest 包名；AMS 抛
  `SecurityException: BIND_EXTERNAL_SERVICE failed, calling package not owned by UID`，
  bind 直接返回 false。验证中心 WebView 因此没有渲染进程。
- 修复：hook `IActivityManager$Stub$Proxy` 的 `bind*` 方法，把倒数第二个参数
  （callingPackage，null 或 Guest 包名）改写为宿主包名。与 Guest 无关的普通 bind 不受影响。
- 验证：滑块拼图正常渲染并可提交，之后能收到短信验证码。

**已修复：Guest 进程名（通用）**

- 容器原先只改 `/proc/self/cmdline`，`/proc/self/comm`、`/proc/self/status Name` 仍是
  `vt.framework:g0`，任何原生风控都能读到容器痕迹。
- 新增 `VtNative.setProcessName`（`prctl(PR_SET_NAME)`），Guest 启动后 comm 为
  `com.ss.android.`（15 字符截断，与真机主进程形态一致）；adb 读 `/proc/<pid>/comm` 验证。
- 同一轮确认 Guest 的 `/proc/self/maps` 已映射真实安装 APK 路径
  `/data/app/.../com.ss.android.ugc.aweme.../base.apk`。

**未解决：短信登录返回 1049，根因是 TEE attestation 包名**

- 40.9.0、账号绑定号码、无模块、清空 Guest 数据后仍返回：
  `error_code=1049`，`description=当前应用版本过低或经非官方渠道下载…`。
- 用户已在宿主机同版本、同账号、启用模块的情况下正常登录，排除了版本、号码、
  模块、新设备策略、APK 签名/渠道/安装来源、合成 SSAID/序列号等假设。
- 只读 hook `java.security.KeyStore` 抓到登录页初始化 ticket-guard 的密钥访问：
  `bd_ticket_guard_key_attestation`、`bdms_alias`（5 级链）、`bdms_alias_cp1/cp2`
  （`setAttestationChallenge`）。解码证书 DER 后，attestation 扩展
  （OID 1.3.6.1.4.1.11129.2.1.17）内的 `attestationApplicationId` 是 **`io.vt.framework`**。
- 即 Android Key Attestation 由 TEE/keystore2 按调用者 UID 写入，容器只能得到宿主包名。
  服务端校验 ticket-guard/bdms 时判定密钥不属于 `com.ss.android.ugc.aweme`，返回 1049。
  这不是 Java 层字段能改的：私钥不可导出，伪造证书链过不了 Google/OEM 根校验，
  请求签名也对不上。
- 结论：**无 root 容器无法通过该校验**。要真正解决只能让抖音运行在真实 UID
  （root/系统级虚拟化），属于本项目边界之外；抖音登录继续在宿主机完成。

**收尾**

- 已移除本轮的临时诊断（Cronet tee、请求头/证书抓取、1049 钩子、`vt_login_trace` 开关），
  保留 bind 归属修复与 comm 修复；Douyin 专用的设备身份对齐实验已回滚。
- 已恢复 releaseTest arm64 并重新安装；Dyyds 模块恢复启用。
- 回归：`scripts/pm-regression.sh` `PASS=7 FAIL=0`；红果 Guest 启动正常、0 FATAL；
  抖音 Guest（40.9.0 + Dyyds）启动正常、0 FATAL。

### 3.6.34 真机身份一致性：物理真机使用宿主真实设备值（2026-10-30 真机实测）

容器原来的 `GuestIdentity` 给每个 Guest 派生 SSAID、`VT...` 序列号、随机 IMEI/MAC/OAID，
在真机上属于明显合成特征。本轮把**设备级标识**改为宿主真实值，**安装级标识仍按 Guest 隔离**：

- 物理真机（`Build.MODEL != SM-S9110`）：
  - SSAID：宿主 `Settings.Secure` 的真实值；
  - 序列号：`Build.getSerial()` 可读则用真实值，否则 `unknown`（与无权限普通应用一致，
    不再返回 `VT...`）；
  - IMEI/MEID：真实值可读则用，否则 null；IMSI/SimSerial 仍为空；
  - MAC：真实 `WifiInfo` 值（Android 10+ 通常为 `02:00:00:00:00:00`）；
  - OAID/VAID/AAID：尝试读取真机 MSA provider（最多等 1s），读取不到则为空，
    不再生成随机 UUID；
  - model/brand/fingerprint/display 继续使用真机 Build。
- **安装级 ID**（iid/did/clientUdid/openUdid）仍由 Guest salt 派生并与 AppLog 落盘值对齐，
  不跨 Guest 共享；设备级一致、安装级隔离。
- 已有 Guest 的旧身份文件在下一次启动时自动升级（保留 iid/did，只替换设备级字段）；
  `DebugControlActivity` 增加 `resetid` 动作，可强制删除身份文件重建。
- 模拟器（MuMu，`SM-S9110`）继续使用虚拟 profile，不暴露模拟器宿主值。

真机验证（23116PN5BC / Android 16 / arm64）：

- 红果旧身份自动升级：`VT-ID upgraded to host identity ssaid=… serial=unknown
  mac=02:00:00:00:00:00 imei= oaid=`；首页推荐流正常、无 110、0 FATAL；
- 抖音 Guest 新身份：`VT-ID realDevice emulator=false ssaid=… serial=null imei=null
  mac=02:00:00:00:00:00 oaid=null`，登录页/启动 0 FATAL；
- `scripts/pm-regression.sh` `PASS=7 FAIL=0`；恢复 releaseTest 后红果/抖音启动 0 FATAL。

限制：OAID/VAID/AAID 在部分机型上无法从 MSA provider 同步读取，会返回空；这不影响
设备级 SSAID/序列号/IMEI/MAC 的一致性。本机实测 `com.mdid.msa` 未安装、
`persist.sys.identifierid.supported` 为空、`com.bun.msa.action.bindto.service` 无服务，
真实应用同样拿不到 MSA OAID，容器返回空与真机一致。TEE attestation 仍是抖音登录 1049 的硬边界
（见 3.6.33），身份一致性不能改变密钥 attestation 的包名归属。

### 3.6.35 启动性能测量与低风险优化（2026-10-30 真机实测）

针对“红果启动前几秒明显卡顿”，在 releaseTest / 23116PN5BC / Android 16 arm64 上
做冷启动测量（force-stop 宿主后经 `DebugControl launch` 启动，取 `Displayed` 与
`Choreographer Skipped`）：

| 场景 | 首帧 Displayed | 主要掉帧 |
| --- | --- | --- |
| 官方红果直装 | 1.772s | 100 / 31 / 72 帧 |
| 容器红果，无模块 | 1.278–1.383s | 33–54 / 39–40 帧 |
| 容器红果，仅红果精简 | 1.471s | 45 / 40 帧 |
| 容器红果，仅 HookVip | 1.762s | 66 帧（单次采样） |
| 容器红果，HookVip+红果精简 | 2.093–2.259s | 97 / 117 / 50 帧（波动大） |

阶段拆解（无模块冷启动）：Guest 进程 bootstrap 后约 54ms 完成容器 Hook 安装，
env shim 再 +38ms，Application 约 659ms 就绪，Splash 660ms，Main 845ms，首帧 1.38s；
之后 0.7–0.8s 的停顿来自应用自身初始化（官方同样存在）。容器侧较大单笔开销：
`attribution-guarded service guards installed=149` 约 46ms、env shim 约 38ms、
33 个静态 Receiver 安装约 18ms。

结论与处理：

- **容器本身不是主要瓶颈**：无模块时容器首帧反而比官方直装快约 0.4s；
  官方红果自身也会出现 100/31/72 帧掉帧，属于应用启动/内容初始化。
- **模块是容器侧最大增量**：HookVip 约 +0.4s，红果精简约 +0.1s，两者叠加可到 +0.8s；
  HookVip 的耗时发生在其自身 hook 回调/初始化，容器无法在不改变模块语义的前提下移走。
  追求最快启动时建议关闭重型模块。
- 已落地的低风险优化：
  - 模块配置页专用的 `checkPermission` 虚拟授权钩子改为只在 `moduleInterface` Guest
    的会话初始化时安装；普通 Guest 的 runtime permission shim 从 8 个降到 4 个，
    减少 `checkPermission` 热路径开销（模块界面已实测正常，`Module permission shims=4`）。
  - `XposedLog` 改为复用 BufferedWriter（逐行 flush），避免启动期每条日志 open/close。
  - 对 File 构造器兜底钩子做了 A/B（开 1.253s / 关 1.278s，差异在噪声内），保留原行为。
- 未做：延迟模块加载/把 HookVip 移到首帧后。HookVip 依赖 `attachBaseContext` 早期 Hook，
  延后会破坏其功能；如后续要提供“极速启动”模式，需要逐模块声明可延迟并明确告警。

回归：`scripts/pm-regression.sh` PASS=7 FAIL=0；HookVip 模块界面正常打开；
恢复 releaseTest 后红果、抖音启动均 0 FATAL。

### 3.6.36 多进程 Guest Provider 调查与槽位清理修复（2026-10-30 真机实测）

目标是消除子进程打开主进程 Provider 时的 `Permission Denial`（PushMultiProcessSharedProvider、
BDInstallProvider、AuthToken 等声明在主进程，但 `:push/:smp` 等子进程会直接查系统 PMS）。

- 现状澄清：容器的 Provider 安装过滤器原本就把主进程 Provider **在每个 Guest 进程本地实例化**；
  sample `RemoteActivity`（`:g1`）查询主 Provider 已能返回 `provider-ok`。因此失败主要出现在
  **早期/类名 authority 探测**（如 `com.ss.android.common.util.MultiProcessSharedProvider`、
  `PluginPackageManagerProvider`）和 Provider 尚未就绪的窗口，而不是所有跨进程访问。
- 已保留的改进：
  - **槽位 PID 清理**：Guest 会话登记 `slot_N_pid`；`GuestLauncher.stop` 按登记 PID + 进程名兜底
    kill（跳过宿主主进程），并只在进程确实退出后释放槽位。修复了旧 Guest 会话占用槽位、
    下一次 Stub1 启动被“进程已承载 … 拒绝切换”阻断的问题。
  - **Provider 类名 alias 本地路由**：`transportForAuthority` 支持“Provider 类名 -> authority”
    的本地映射，覆盖部分 SDK 用类名当 authority 的探测。
  - 验证：红果停止后立即启动 sample，`RemoteActivity` 正常打开（`:g1`，0 FATAL）；
    releaseTest `PMS PASS=7/0`。
- 宿主 Provider 桥原型（已回退）：主 Guest 发布 transport、宿主 `find` 验证通过
  （`Guest providers published: 35`，`bridge find ... binder=true`），但子进程通过桥拿到的是
  `BinderProxy`；`ActivityThread.acquireProvider` 需要 `IContentProvider` 接口对象，
  Android 16 运行时无法通过 app/boot classloader 加载 `android.content.IContentProvider$Stub`
  做 `asInterface`，`IContentProvider` 包装失败后回落到系统并被拒。该桥不保留。
- 当前限制：主进程 Provider 在子进程是**独立实例**（非共享单例），对依赖共享内存状态的
  Provider 语义不完整；类名 authority 的早期探测仍可能在 Provider 就绪前被系统拒绝；
  真正的共享 Provider 需要框架级 `IContentProvider` 代理/让 Provider 只运行在主进程，暂未实现。
- 处理：桥、sample 探针已回退；保留槽位 PID 清理与类名 alias；releaseTest 恢复，
  红果/抖音 0 FATAL。

### 3.6.37 子进程静态 Receiver 按声明进程安装（2026-10-30 真机实测）

- 旧行为：`installStaticReceiversOnce` 只处理主进程声明的 Receiver，声明在 `:remote/:push/:smp`
  等子进程的 Receiver 被跳过；同时主进程 Receiver 会在每个 Guest 进程重复注册。
- 现在按清单声明进程安装：主进程声明只在主 Guest 进程注册；子进程声明只在对应子进程注册
  （短形式 `:remote` 会归一化为完整进程名）。与 Android 语义一致。
- 未运行子进程：主 Guest 发送广播命中子进程声明的 action 时，启动对应槽位的
  `BroadcastRelayService`，初始化子进程并注册静态 Receiver 后**直接分发**原广播
  （不再依赖系统广播队列把进程拉起）。
- 验证：sample App 同时声明主进程 `SampleStaticReceiver` 和 `:remote` 进程
  `SampleRemoteReceiver`；冷启动 sample（不打开 RemoteActivity）后：
  `Broadcast relay: io.vt.sampleapp.REMOTE_STATIC -> io.vt.sampleapp:remote slot=1`、
  :g1 安装 `SampleRemoteReceiver`，`remote static receiver pid=… action=…`；
  主进程安装 1 个、`:remote` 安装 1 个，无重复。
- 限制：Relay 路径只覆盖**静态 Receiver**，且由容器直接调用 `onReceive`，不经过系统
  广播队列/权限/有序广播语义；动态注册的 Receiver、外部广播以及无空槽位时仍走原路径或丢失。
  releaseTest `PMS PASS=7/0`；红果、抖音 0 FATAL。

### 3.6.38 启动卡顿同机归因与精简模块优化（2026-10-30 真机实测）

在同一台真机（23116PN5BC / Android 16）用 `atrace`（gfx/view/sched）+ `Displayed` 对
红果冷启动做 A/B，全部为 force-stop 后冷启动：

| 场景 | Displayed | 首帧后最长 doFrame | 组成 |
| --- | --- | --- | --- |
| 官方红果直装 | 1.682s | 300ms | layout 189ms（RV OnLayout 186ms） |
| 容器，无模块 | 1.035–1.383s | 248ms | layout 182ms |
| 容器，仅红果精简 | 1.083–1.334s | 313–335ms | layout 约 200ms |
| 容器，HookVip+红果精简 | 1.792–1.912s | 415ms | layout 328ms |

结论：容器基线（无模块）与官方直装相当甚至更快；**首屏后明显掉帧主要来自模块 Hook
回调**，其中 HookVip 占大头（+150ms 级 doFrame），红果精简约 +35–90ms；容器本身不是
卡顿主因。模块 Hook 必须早于应用初始化安装，延后加载会破坏模块语义（3.6.35）。

已落地优化：

- **红果精简 Scrubber 节流**：旧实现把 `scrub()` 直接挂在 `OnGlobalLayoutListener` 上，
  启动期每次全局布局都遍历整棵视图树；现在全局布局只做调度，实际遍历 250ms 节流、
  连续 6 次无命中后降频到 1s，并跳过非 VISIBLE 子树。真机日志
  `VT-HGLITE scrubber settled walks=15 cost=7ms`（优化前无计数，遍历发生在布局回调内）。
  商城/福利/游戏 tab 与红包挂件仍能移除（`hidden tabs=2` / `pendant=1`）。
- **移除常驻诊断 Hook**：删除 `NetReqUtil.doAfterDeserialization` 的 110 观测器
  （每个网络响应都反射调用 `analyseCode`）和 Metasec Map/featureHash 只读转储；
  保留功能性 shim（URL 事件采样屏蔽、检测开关 14）。`installBytedanceDiagnostics`
  仍只在 `files/vt_net_trace` 存在时启用。
- **Hook 分发热路径**：`Hooker.callback` 原先每次被 Hook 调用都新建 `ArrayList` 拷贝
  并按 priority 排序（每次还新建 Comparator），非静态 backup 还无条件多分配一个参数
  数组。现在回调在注册时按 priority 有序插入，单回调走无分配快路径，仅多回调时才
  做数组快照；backup 参数数组按需构造。所有模块（含 HookVip）的每次 Hook 回调都受益。
  优化后红果双模块冷启动三次首屏最长 doFrame 为 428/395/204ms（优化前单次 415ms，
  样本波动大，未观察到回退）；PMS 三场景回归 PASS=7/0，模块注入正常。
- 抖音 `:push` 的 Provider 递归栈溢出本轮尝试复现：40.9.0 双模块运行约 110s 内未
  拉起 `:push` 进程、无 `StackOverflowError`/FATAL，暂无法定位，保留为未复现项。
- 静态 Receiver 安装（约 14ms）和 attribution guard（约 46ms）仍在首帧前，属必要语义，
  未移动。

回归：红果（双模块）启动 0 FATAL，`[模块] HookVip/红果精简 已加载`，tab/挂件移除正常；
releaseTest 保持安装。

### 3.6.39 JobScheduler 真实调度（2026-10-30 真机实测）

旧行为是 `schedule/enqueue/cancel/查询` 全部返回成功空值，WorkManager 能初始化但任务永不执行。
现在把 Guest 任务镜像为宿主 JobScheduler 任务：

- 新增 `StubJobService0/1`（分别位于 `:g0/:g1`，`BIND_JOB_SERVICE`）。Guest 调
  `JobScheduler.schedule` 时，`JobMirror` 用新的宿主 jobId 构造宿主 JobInfo，service 指向
  当前 Guest 槽位的 StubJobService；原始 JobInfo（含 extras）与 Guest id、组件、进程
  记录在 `files/vt_jobs/<hostId>/`。Guest 的 extras 原样保留，不混入容器元数据。
- 复制常用语义：网络/充电/空闲/电量/存储约束、周期 interval/flex、min latency/
  override deadline、backoff、persisted、importantWhileForeground、prefetch、extras。
  API 31+ 还会复制 expedited/user-initiated/priority/transient extras/required
  NetworkRequest/网络字节估算/traceTag，API 24+ 复制 trigger-content URI 与延迟；单项
  复制失败时回退普通任务（不阻断调度）。仍未复制 ClipData grant flags、namespace，
  `JobParameters.getJobInfo()` 仍返回宿主视图。
- 任务启动时 StubJobService 用 `ensureSession + ensureApplication` 初始化 Guest，
  再实例化 Guest JobService（复用 Guest Service 的 attach/onCreate 链路）。Guest 看到的
  `params.getJobId()` 会还原成原始 job id；Guest 调 `jobFinished(params, wantsReschedule)`
  时由容器转发到 StubJobService 的真实框架回调，周期任务按框架语义保留。
- `cancel/cancelAll/getPendingJob/getAllPendingJobs/getStartedJobs` 均按 Guest 视图映射；
  Guest 停止时取消该 Guest 的全部镜像任务（与真机 force-stop 一致，避免后台把 Guest 拉起）。

真机验证（sample `JobTestActivity` + `SampleJobService`）：

- 同步任务：`onStartJob id=4242 token=hello`（原始 id/extras 正确），宿主任务执行后
  `get-job-state` 变为 unknown；
- 异步任务（onStartJob 返回 true、500ms 后 jobFinished）：`VTJOB start host=… guest=4246`，
  完成后宿主任务同样清理；
- 取消：Guest 侧 `getPendingJob` 立即为 null，宿主不存在该任务；
- 周期任务：完成后宿主仍为 `waiting`，Guest 停止时被取消；
- 高级任务：expedited + priority + 网络估算 + transient extras 的 4248 正常调度并执行，
  `onStartJob id=4248 token=advanced transient=x`；trigger-content 的 4249 为 `waiting`，
  Guest 停止时被取消；
- Guest 停止：`VTJOB cancel guest=… host=…` 清理全部任务（含历史遗留镜像），状态变 unknown；
- PMS 三场景回归 PASS=7/0；红果（HookVip+红果精简）启动 0 FATAL。

限制（如实记录）：

- **OEM 自启动拦截**：宿主进程被系统杀死/清后台后，`cmd jobscheduler run -f` 触发
  StubJobService 时 HyperOS 记录 `AutoStartManagerService: MIUILOG- Reject service …
  StubJobService0`，任务被系统丢弃。官方应用同样受该策略约束；需要在系统设置里给
  “VT 框架”开启自启动，容器无法绕过。
- JobService 运行在当前 Guest 槽位进程（`:g0/:g1`），而不是 Guest 清单里声明的任意
  子进程；并发任务数受两个槽位限制。
- `JobParameters.getJobInfo()`、namespace、expedited 配额等未虚拟化，属已知近似。

### 3.6.40 ActivityManager 任务视图虚拟化（2026-10-30 真机实测）

sample 探针发现两个问题：

- `getRunningTasks` 直接把宿主 stub 任务和容器调试页暴露给 Guest：
  `base=io.vt.framework/.stub.StubStandard0`、`base=io.vt.framework/.DebugControlActivity`；
- `getAppTasks()` 直接抛
  `SecurityException: Permission Denial: package=io.vt.sampleapp does not belong to uid=10585`
  （Guest 包名不属于宿主 UID，AMS 在归属校验阶段就拒绝）。

修复：

- Guest Activity 在 `onCreate/onResume` 记录 `taskId`（GuestSession.guestTaskIds）与当前
  Activity 类；`getRunningTasks` 只保留 taskId 属于 Guest（或 baseIntent 带当前 Guest id）
  的任务，并把 `baseActivity/topActivity`、`baseIntent.component` 改写为 Guest 组件，
  清除 baseIntent 里的容器 extras（`vt.guest.id/class`）。
- `getAppTasks` 改为用宿主身份查询（`Hooker.beginBypass` 避免递归），按 Guest taskId
  过滤并改写后再返回；`AppTask.getTaskInfo()` 也做同样改写，避免后续读取再次泄漏。
- `getRunningServices` 之前为空（容器 Service 是本地实例，不产生 AMS service 记录）；现在
  过滤宿主 stub 服务并按 Guest 本地实例补 `RunningServiceInfo`（service/pid/uid/process/
  foreground），实测返回 `io.vt.sampleapp/.SampleService`。

验证（sample MainActivity 探针）：

- 修复前 `tasks=[StubStandard0, DebugControlActivity]`、`appTasks` 抛 SecurityException；
- 修复后 `tasks=[base=io.vt.sampleapp/.MainActivity|top=io.vt.sampleapp/.MainActivity]`、
  `appTasks=[io.vt.sampleapp/.MainActivity]`、`services=[io.vt.sampleapp/.SampleService]`，
  宿主任务/stub 服务不可见；
- 宿主侧 `GuestLauncher` 的任务恢复路径不受影响（无 Guest 会话时钩子直接放行），
  实测 `恢复 Guest 任务: task=…` 正常；
- PMS 三场景 PASS=7/0；红果双模块启动 0 FATAL。

### 3.6.41 四个进程槽与跨进程槽位注册表（2026-10-30 真机实测）

- 槽位从 2 个扩到 4 个（`:g0–:g3`），新增对应 stub Activity/Service/Receiver/JobService 类和清单项。
- 旧槽位分配依赖 `vt_slots` SharedPreferences；不同 Guest 进程各自缓存，导致并发分配看不到对方的槽，
  实测会把同一 Guest 主进程再次启动到新槽。新增 `SlotRegistry`：每槽一个文件登记 Guest/进程/pid，
  `/proc/<pid>/status` 校验存活，`createNewFile()` 原子预留；先复用“同 Guest + 同进程”，再分配空闲槽。
- 子进程 Service/Activity 按声明进程分配槽位；静态广播 Relay 也使用同一注册表，槽被其他 Guest 占用时改选空闲槽。
- 真机验证：sample 连续启动两次都复用 slot0（只有一个主进程）；`:remote` 的 Relay 选 slot1 并直接分发；
  同时运行 sample 与红果时，红果主进程、`:push`、`:downloader` 分到其余槽；停止 sample 只回收自己的槽，
  红果继续运行；停止红果后全部槽清空。PMS 三场景 PASS=7/0。
- 限制：槽号不保证连续；槽文件预留 60s 超时，异常退出后最多占用一分钟；JobScheduler 任务按服务声明进程选槽，
  4 槽全忙时仍退回当前进程本地执行。

## 4. 目标应用阻塞项

### 抖音（`com.ss.android.ugc.aweme`）

- **已验证基本流程**：Android 16 arm64 真机可导入、经真实 Splash alias 进入推荐流、播放视频，
  Push/WsChannel Service 可启动，模块 Hook 可显示浮层；
- **仍阻塞**：短信登录验证码提交后服务端返回 `error_code=1049`（ticket-guard/bdms 的 TEE
  attestation 包名为宿主 `io.vt.framework`，见 3.6.33，无 root 不可解）；发码阶段还可能被
  验证中心返回 3053/"系统繁忙"（见 3.6.27/3.6.28）；反调试/完整性校验、长时间稳定性未处理；
- **验证码 WebView**：沙箱子进程绑定归属已修复，滑块可正常渲染（3.6.33）。
- **多进程**：Activity 与部分 Service 已支持，进程槽扩到 4 个（`:g0–:g3`，见 3.6.41）；
  跨进程 Provider/Receiver 的 Binder 桥接仍未完成。
- **跨应用广播**：Guest 内部动态/静态 Receiver 已支持；已注册 action 的广播定向宿主包，外部隐式广播语义受限。
- **静态 Receiver 进程**：按清单声明进程安装（主进程仅主进程，`:remote/:push` 等在对应子进程）；
  未运行子进程的静态广播由 RelayService 拉起并直接分发；仅覆盖静态 Receiver（3.6.37）。
- **签名/完整性/反容器**：字节系风控、Native 反调试、包完整性校验未处理。
- **前台服务/通知、JobScheduler**：通知已可真实展示与取消；JobScheduler 已镜像真实调度（见 3.6.39），
  但 AMS 前台服务语义（oom 提升、5 秒规则）未实现；MIUI 自启动策略会拦截 Guest 进程死亡后的任务冷启动。
- **Native/ABI**：抖音几乎全 arm64；MuMu（Android 15）上用 houdini 转译可运行官方版。
  2026-10-29 清理残留全局代理并重启后，容器版 36.4.0 可进入推荐流、播放并上滑切换，
  主进程无 SIGSEGV；`:push` 子进程仍因 `TokenObjectProvider.query` 与 `ContentResolver.query`
  经 VT hook 递归而栈溢出（系统记录 Application Error）。2026-10-30 真机 40.9.0 双模块
  复测约 110s 未拉起 `:push`、无栈溢出/崩溃，暂列为未复现；此前“Splash 后原生 SIGSEGV”
  的结论受代理污染影响，需在干净代理环境复测；真实设备 40.7.0 仍需在目标版本复测，
  x86_64 模拟器不能作为最终结论。

### 番茄小说（`com.dragon.read`）/ 番茄免费短剧（`com.phoenix.read`）

- 启动、隐私同意、推荐流、短剧播放、番茄正文阅读均已实测跑通（见 3.6.4）；
- **2026-10-29 代理污染更正**：MuMu 残留 `127.0.0.1:8080` 全局代理时，官方与 Guest 番茄都会
  卡启动页/书城空白；清除代理并重启后，Guest 7.1.9.32 书城、详情、Reader 第 1 章与下一章恢复，
  偶发 `ILLEGAL_ACCESS` 仍存在但被抑制（见 3.6.14）。红果播放 RPC（987654321）与
  手机号登录（-1005，Bpea 类不可见）仍为独立问题。
- **MuMu 容器实测（2026-10-26）**：番茄 7.1.9.32 书城/详情/第 1 章正文可读；连续 3 次
  PID stop/relaunch 110=0，第 4 次启动出现 1 次 `bookmall/tab` `ILLEGAL_ACCESS`（Toast 一闪）。
  说明服务端拒绝是触发式/环境相关，不能承诺“永不弹提示”；
- **剩余阻塞：服务端风险状态**——一次会话后 install_id/设备维度可能被标记，
  下一次启动会被 `当前版本不安全` 拦截；清空 Guest 数据（含 `data_de` 与身份 salt）
  可恢复首会话可用状态；
  清除 cookie 实测**不能**恢复，说明不只是 cookie 层状态；
- 红果手机号发码已在 MuMu 修复，真机 198****7451 已完成短信登录且重启持久（3.6.15）；
  登录后的正文/支付、长时间稳定性、子进程 Provider/Receiver、DRM/版权视频仍未验证；
- 这两款应用大量使用 Tinker/MuteApplication、Lego 启动任务与多进程，版本升级后需重新回归；
  Metasec 采样与开关 ID 属实现细节，应用升级后可能变化，需要重新回归。

> 在补齐 P0 能力并在真实 arm64 设备上完成兼容性测试前，本项目不会声称这些应用“完全可用”。

## 5. 模块兼容性

| 模块能力 | 状态 |
| --- | --- |
| `assets/xposed_init` / `META-INF/xposed/java_init.list` | ✅ |
| `IXposedHookLoadPackage` | ✅（示例、NewPipe、抖音） |
| 目标应用模块注入 | ✅ 抖音 `MainActivity.onCreate` + 可见浮层 |
| `IXposedHookZygoteInit.initZygote` | ✅（进程级，非系统级） |
| `XposedHelpers.findAndHookMethod` / 反射工具 | ✅（API 82 复制实现） |
| 实例方法 Hook | ✅（示例应用、NewPipe 均验证） |
| 静态方法 Hook | ✅机制可用；被内联的调用方需 deopt |
| 构造方法 Hook | ✅ NewPipe `MainActivity.<init>` 实测命中（模块在 Activity 实例化前加载） |
| `IXposedHookInitPackageResources` / `XResources` 替换 | ⚠️ 仅字符串级有限实现 |
| `XSharedPreferences` | ✅ 只读；容器模块设置自动镜像 prefs+files；真实模块路径回落到镜像，宿主路径拒绝（3.6.29） |
| libxposed remote prefs / files | ✅ `getRemotePreferences` / `listRemoteFiles` / `openRemoteFile` 读容器镜像（3.6.29） |
| 模块设置外部存储 | ⚠️ `/sdcard` 映射到容器沙箱并虚拟授予 legacy 存储权限；HookVip/Dyyds 配置页未触发，待更多模块实测（3.6.29） |
| 新版 libxposed API（`io.github.libxposed`） | ✅ API 101/102（QAuxiliary、hongguo、Dyyds、HookVip；见 3.6.18） |
| 登录 / 账号 SDK | ✅ 通用 env shim、设备身份、AppLog ID、Wi‑Fi/AppOps/电话归属、验证码 WebView；抖音短信登录 1049 属 TEE attestation 包名限制，无法无 root 绕过（3.6.32/3.6.33） |
| 模块导入 | ✅ 已安装模块/模块 APK 显式导入；未导入不加载；模块组件只读（3.6.30） |
| 模块自身设置 Activity | ✅ 仅容器内独立 Guest（真机界面入口已移除），设置互不影响（3.6.19/3.6.30） |
| Native Hook / JNI 模块 | ❌ 未提供 API |

## 6. Android / ABI

| Android | 状态 |
| --- | --- |
| 9 / 10 / 11 | 代码目标范围；未逐一实测 |
| 12 / 13 / 14 | 代码目标范围；未逐一实测 |
| 15 | ✅ 模拟器实测 |
| 16 | ✅ arm64 真机（HyperOS）：抖音、番茄小说、红果短剧的导入/启动/主流程 + 模块注入；需使用 Android 16 专用 Hook 配置 |
| 17 | ❌ 未验证；LSPlant 源码声称支持到 17 |

ABI：构建 `arm64-v8a`、`armeabi-v7a`、`x86_64`；x86_64 模拟器与 arm64 真机均有端到端验证，
armeabi-v7a 未实测。

## 7. 2026-10-27 宿主 UID A/B 与 Metasec 采集诊断

### 7.1 宿主 UID/包名/dataDir 不是 110 根因

为排除“宿主身份被服务端标记”，临时在 debug 构建加 `applicationIdSuffix = ".alt"`，
生成 `io.vt.framework.alt`（新 UID u0_a52、dataDir `/data/user/0/io.vt.framework.alt`），
与主容器共存并导入番茄 7.4.1.32。

- Guest 能正常进 main，`reading/bookapi/bookmall/tab/v` 响应 `code=110 ILLEGAL_ACCESS`，
  日志仍有 `VT-NET assertIllegalAccess skipped`，与主容器表现一致。
- 结论：**110 与宿主包名、UID、dataDir 无关**，是 Guest 运行环境/身份级信号。
- 已回滚 `applicationIdSuffix`（`app/build.gradle.kts` 的 debug 为空块），卸载 alt 容器；
  Manifest 中 StubActivity 的 `${applicationId}.guestN` taskAffinity 参数化保留（主容器值不变）。

### 7.2 签名形态与 bypass 头的定性

- `x-metasec-bypass-mssdk=1` 由应用自身 `vz3.a` 添加：仅当 `NsCommonDepend.IMPL.getSecHeader()`
  返回非空时才追加，属于正常“应用自签名”路径，**不是 SDK 降级标志**。
- 红果/番茄请求的 `X-Argus=8:<4 字节 base64>`（如 `8:X8Lfag==`）是模拟器上的常态短值；
  此前成功的 privacy 请求同样如此，**不能作为降级或 110 的证据**。
- 签名链：`NsCommonDependImpl.getSecHeader` → `MSManagerUtils.get` → `f3.getFeatureHash`
  → native `ms.bd.c.k3.a(33554438, …)`（`libmetasec_ml.so`）。
- Guest 进程 maps 中没有 `lsplant`/`dobby`/`xposed` 库名，容器 Hook 框架库已隐藏。

### 7.3 Metasec 采集 CCE：已修但不是 110 根因

红果 Guest logcat 出现：

```
Key SS_VERSION_NAME expected String but value was a java.lang.Integer.
java.lang.ClassCastException: java.lang.Integer cannot be cast to java.lang.String
  at android.os.BaseBundle.getString
  at ms.bd.c.j3.d
  at ms.bd.c.d3.a
  at ms.bd.c.k3.b
  at ms.bd.c.k3.a(Native Method)
  at ms.bd.c.g3.a / ms.bd.c.g3.run
```

`BaseBundle.getString` 内部捕获 CCE 后返回默认值 `<null>`，采集不中断，只是 versionName 缺失。

已实现 `GuestRuntime.hookMetasecBundleVersion`：Hook `android.os.BaseBundle.getString`，
仅当 key 为 `SS_VERSION_NAME` 且取到的值不是 String 时，返回 Guest 记录的 `versionName`。

- 实测 `metasec version-name shim installed=2`，X-Argus 形态与 bookmall 110 均无变化。
- 结论：该 CCE 是采集噪声，**不是 110 根因**；签名/环境判定仍在 native 或服务端。
- 不得把此 shim 宣传为“110 已修复”。

### 7.4 Metasec 初始化与签名路径诊断（2026-10-27）

在容器中加入只读观测后，红果 7.4.1.32 / MuMu 实测：

- `MSManagerUtils.init` → `result=true`，Metasec 初始化成功，排除“初始化失败→降级”。
- `SS_VERSION_NAME` shim 命中（`was=Integer` → `7.4.1.32`），但 X-Argus 形态与 110 均无变化。
- `ms.bd.c.f3.getFeatureHash` 的 Hook 已安装但**从未被调用**；红果的 X-Argus/X-Medusa
  来自 TTNet `NetworkParams.tryAddSecurityFactor` 路径，而不是应用的
  `NsCommonDependImpl.getSecHeader`。后续排查应聚焦 TTNet/native 签名。
- Guest 内 maps shim 确认生效：`native-trace.log` 记录
  `maps filtered /proc/self/maps bytes=519057->475436`，`trace hook getuid/fopen/stat/access/...=0`。
  从 adb 外部读 `/proc/<pid>/maps` 不经过 Guest shim，因此不能据此判断泄漏。
- 新可疑信号：Guest 内 `getExternalFilesDir` 返回容器真实路径
  `/data/user/0/io.vt.framework/files/guests/com.phoenix.read/data/external/...`，
  真机应为 `/storage/emulated/0/Android/data/com.phoenix.read/files`；
  native `getuid()` 返回宿主 UID（u0_a51 / 10051）。

待验证方案：向 app 暴露“真机视图”的 external/data 路径，并在 native
`open/openat/fopen` 中把假路径重写回容器路径；风险是 IO 重定向不完整会卡加载
（番茄 7.1.9 的 maps/fd shim 先例）。

### 7.5 现状与下一步

- 红果/番茄容器仍 `bookmall`/正文 110；抖音容器的 MuMu SIGSEGV 结论已被 3.6.14 更正
  （残留代理清理后可进 feed/播放，`:push` 子进程仍栈溢出）。
- 110 已排除：版本、profile、宿主 UID/包名/dataDir、assertIllegalAccess、STUB 槽位、
  模块开关、Metasec 初始化失败、`getFeatureHash` 路径、`SS_VERSION_NAME` 采集异常。
- 下一步：TTNet/native 签名与 Metasec 风险上报字段；或外部路径“真机视图 + IO 重定向”；
  或对比官方同机 Metasec 上报（当前无 frida/真机），或验证账号态。
- 不得把现有 shim 宣传为“110 已修复”。

### 7.6 模块关闭 A/B 与红果当前状态（2026-10-27）

- 关闭 `sample-module` 后重启红果 7.4.1.32：首页显示“网络出错，请点击重试”，
  底部“首页/剧场/商城/福利/我的”正常；恢复模块后仍是同样错误。
- 模块恢复后 VT-SIG 正常（`X-Argus=8:T8Tfag==`，X-Medusa≈1.2KB），说明签名链路仍在工作。
- 结论：**首页/书城加载失败与 sample-module Hook 无关**，110 是容器环境级的服务端判定。
- 状态修正：红果容器当前首页内容也不可用（不仅书城/正文），不能沿用“主流程稳定”的旧结论；
  之前 smoke 通过可能依赖缓存或不同接口时机，需要重新以冷启动为准。

### 7.7 Hook 变量 A/B：110 与容器 Hook 实现无关（2026-10-27）

在红果 7.4.1.32 冷启动下依次关闭两类 Hook：

1. 关闭容器对 Metasec 自身方法的 Hook（`ms.bd.c.r2.a` URL 事件、
   `SwitchManager.c(14)`、`BaseBundle.getString` / `MSManagerUtils.init` / `f3.getFeatureHash` 观测）
   → `bookmall/tab/v` 仍 `code=110`。
2. 关闭 native shim（`installEnvShim` / crash handler / native trace，即 Dobby 对
   `open/openat/fopen/stat/access/opendir/getuid/system/popen` 的 inline hook 与 maps 过滤）
   → 冷启动后 `bookmall/tab/v` 仍 `code=110`（确认新进程没有 `env shim installed` 日志）。

结论：110 与「Hook Metasec 自身方法」和「Dobby inline hook」均无关。
剩余最可能的面是 **LSPlant 对系统 API（PackageManager/Context/Process/ActivityThread）的 Java Hook
被 Metasec 交叉验证/检测**，或 Metasec 上报的环境风险字段本身。两者都无法通过简单开关验证：
系统 API Hook 是容器虚拟化的基础，去掉即无法运行。

A/B 结束后已恢复基线代码（shim、Metasec shim、观测 Hook 全部恢复）并重新构建安装。

### 7.8 dataDir 真机视图：首页恢复但冷启动卡死（2026-10-27，已回滚）

单变量改动：仅将 `GuestSession.buildApplicationInfo` 中
`ApplicationInfo.dataDir` / `deviceProtectedDataDir` 改为真机路径
（`/data/user/0/<guest>`、`/data/user_de/0/<guest>`），
**不改 Context 的文件 API**（getFilesDir 等仍返回容器真实路径）。

红果 7.4.1.32 冷启动实测：

- 通知权限弹窗关闭后，首页“推荐”流正常加载（短剧封面、点赞/收藏数、简介），
  不再出现此前冷启动的“网络出错，请点击重试”。
- 日志中没有新进程的 `VT-NET code=110`（最后一条仍是改动前的 05:23 旧进程）。
- 对比：改动前同一冷启动流程首页为空/网络错误；改动后首页内容正常。

推断：Metasec 可能通过 `ApplicationInfo.dataDir` 的容器路径
（`/data/user/0/io.vt.framework/files/guests/...`）识别虚拟化环境，是 110 的候选信号。

**复验结果（同日）**：第二次冷启动卡死——Guest Application 在 05:27:26 创建后
不再有 Activity/请求日志，界面持续黑屏。说明应用（tinker/stub 或 SDK）会用
`applicationInfo.dataDir` 拼真实文件路径，指向不存在的 `/data/user/0/com.phoenix.read` 后启动阻塞。

处理：已回滚为 `record.dataDir`（容器真实路径）并重新构建安装。
结论：dataDir 路径值得继续研究，但**必须配合完整的文件 IO 重定向**
（把 `/data/user/0/<guest>` 的读写映射回容器目录）后才能对应用暴露真机视图；
单独改 `ApplicationInfo.dataDir` 不可用。首轮的首页恢复也不排除缓存/时序因素，不能作为 110 已消除的证据。
