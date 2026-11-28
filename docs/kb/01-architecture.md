# 01 架构总览：两个进程、一条文件通道

> 面向后续开发的全局地图。子系统的细节见对应文档，本文只讲**边界、数据流与扩展点**。

## 一、这是个什么样的项目

Android Xposed 模块（LibXposed API 102 / LSPosed v2.0+），做三件事：

1. **记录**：Hook 每个作用域内应用的 `Activity.onCreate` 与 `Activity.onNewIntent`，把启动信息落盘；
2. **展示**：把落盘信息读回来，做成可搜索/可过滤/可分组的列表；
3. **干预**：通过 Shizuku/Sui 以 shell 身份 `pm disable` 组件，并对系统关键组件做强制拦截。

一句概括架构：**被 Hook 的进程负责写，模块自己的进程负责读，两者之间只共享文件系统。**

## 二、两个世界（先记住这张表）

| | Hook 侧 | 模块侧 |
|---|---|---|
| 运行在谁的进程里 | 目标应用自己的进程（以目标应用 UID） | 本模块 `com.activity.manager` |
| 能拿到什么 | `Application`/`Activity` 上下文、Intent | Shizuku binder（shell/root）、Compose UI |
| 不能做什么 | 解析不到本模块的 ContentProvider（Android 11+ 包可见性） | 不能直接读别的应用的私有数据（除 `Android/data` 组权限） |
| 入口 | `ActivityHooker`（`META-INF/xposed/java_init.list` 声明） | `MainActivity` → `ActivityMonitorViewModel` |
| 权限模型 | 跟随目标应用 | `Shizuku.newProcess` 以 shell(2000) 执行 `find`/`pm`/`cmd` |

> 这两侧**不能直接调用对方的方法**。任何"我想让 Hook 侧做点什么"的需求，都必须落到文件格式或作用域声明上。

## 三、数据流（从一次点击到屏幕上的一行）

```
[目标应用进程]
  Activity.onCreate / onNewIntent
        ↓ ActivityHooker（Hook）
  HookEvent（HookEventCodec.kt:23）
        ↓ HookEventCodec.encode  →  "epoch|pkg|class"  或  "epoch|pkg|class|extras"
        ↓ HookEventLog 追加写
  /storage/emulated/0/Android/data/<目标包名>/files/activity_monitor/events.log
        ┆  ← 文件系统是唯一的跨进程契约
[本模块进程]
  ActivityMonitorViewModel.refresh()（ui/ActivityMonitorViewModel.kt:130）
        ↓ ModuleScope.packages() 限定只扫作用域内的包（ModuleScope.kt:24）
        ↓ HookEventReader + ShizukuShell.run(argv)（ShizukuShell.kt:29）
  find <每包路径> -maxdepth 1 -name events.log -exec cat {} +   → 文本
        ↓ HookEventCodec.parse（容错：坏行跳过，不抛）
  ParsedHookLine(raw, HookEvent)   ← raw 行文本同时是去重键与 LazyColumn key
        ↓ RecordsRepository（去重 / newestFirst 排序）
  ActivityRecord
        ↓ MonitorFilters（时间窗 / 包过滤 / 排除系统 / 分组）
  MonitorUiState → ActivityMonitorScreen / GroupedList
```

**关键不变量**

- 事件行是**只追加**的日志，读取方不做原地修改；"清空"是删文件，不是删行。
- `ParsedHookLine.raw` 是天然主键：同一行重复读到会被去重，也是列表项的稳定 key
  （用下标当 key 会因"最新在前"导致所有 key 位移，见 `开发经验总结.md` 第九章第 8 条）。
- 解析与渲染都**不得因单行数据异常而整体失败**。

## 四、模块侧分层（按依赖方向）

| 层 | 文件 | 职责 | 纯 JVM 可测 |
|---|---|---|---|
| 格式/契约 | `HookEventCodec` / `HookExtras` / `SensitiveKeys` / `ActivityRecord` | 行的编码解码、敏感值打码、记录模型 | ✅ |
| 通道 | `ShizukuShell` / `ShizukuPermissionController` / `HookEventReader` / `ClearOutcome` / `ShellErrorText` / `HookDirectoryLabel` / `ModuleScope` | 起特权进程、拼 argv、判成败、找日志文件 | ✅（shell 走替身） |
| 领域 | `RecordsRepository` / `MonitorFilters` / `ReportExporter` / `AppInfoResolver` / `SystemPackages` | 去重排序、过滤语义、报告渲染、图标与中文名 | ✅（除 AppInfoResolver 依赖 Context） |
| 干预 | `ComponentDisabler` / `ComponentStateChecker` / `DangerousComponentPolicy` / `DangerousPackages` / `RoleResolver` / `DisableHistory*` | 禁用/恢复、状态回读、危险拦截、历史持久化 | ✅ |
| 展示 | `MainActivity` / `ui/*` | 组合、导航、一次性消息、权限控件 | ❌（无 instrumentation） |
| Hook 侧 | `ActivityHooker` / `HookEventLog` / `App` | 在被 Hook 进程里跑，只能靠真机验证 | ❌ |

> 约定：**能写成不依赖 Android 类型的纯函数，就一定写**。13 个 JVM 单测类覆盖的全是这一层
> （见 `08-tests.md`）；Hook 侧与 UI 层则只能靠真机验证（见 `测试列表.md`）。

## 五、线程模型

- 所有特权命令都走 `ShizukuShell.run()`，内部 `withContext(Dispatchers.IO)`，**stdout/stderr 并发读取**
  （`ShizukuShell.kt:37`），共享一个 cached 线程池 `STREAM_POOL`（`ShizukuShell.kt:106`）。
  - 为什么不能读完再 `waitFor()`：子进程写满 ~64 KB 管道缓冲会阻塞，永远不退出。
  - 为什么不能 `newFixedThreadPool(2)`：一条命令要同时读两个流，两条命令并发即死锁。
- UI 侧一切命令通过 ViewModel 的协程串联；界面只读 `MonitorUiState`。
- 一次性提示走 `ActivityMonitorViewModel.messages`（`ui/ActivityMonitorViewModel.kt` 的事件流），
  由 `MainActivity.kt:54` 的 `LaunchedEffect` 收成 Toast —— **ViewModel 不持有 Activity**。

## 六、扩展点：改什么、影响谁

### 已落地的三条新链路（改这些功能时从这里入手）

| 功能 | 核心文件 | 要点 |
|---|---|---|
| 本地历史归档 | `RecordArchive`（纯合并策略）+ `RecordStore`（文件读写）+ `VM.refresh()` | 归档存的是**原始日志行**，与在线读同一格式、同一解析器；`清空` 只有在磁盘删除确认成功后才连同归档一起清 |
| 诊断面板 | `HookErrorCodec` + `HookErrorLog`（hook 侧写）+ `HookEventReader.readErrors/listLogPackages` + `Diagnostics`（纯分类）+ `DiagnosticsDialog` | 区分「没启动 / hook 没装上 / 写盘被拒」；两次特权往返，挂在 ⓘ 按钮按需触发 |
| 敏感 URI | `SensitiveUri`（纯函数） | `intentData` 与 web `referrer` 与 extras 一样在**写盘前**打码；`android-app://` 形式本身只取包名 |

| 想做的事 | 主改文件 | 连带必改 | 验证方式 |
|---|---|---|---|
| 事件多带一个字段 | `HookExtras`（编码）+ `HookEvent` | `HookEventCodec` 解析、`ActivityRecord`、`HookExtrasTest`/`HookEventCodecTest`、UI 副标题 | JVM 单测 + 真机 |
| 多 hook 一个系统回调 | `ActivityHooker` | `HookEventKind` 加枚举值（wire 字符串） | 真机 logcat |
| 换一种读回方式（不用 `find`） | `HookEventReader` | `ClearOutcome`（清空逻辑）、`ShellErrorText`（噪声判定） | JVM 单测 + 真机 |
| 新增筛选项 | `MonitorFilters` + `MonitorFilter` | `ActivityMonitorScreen.FilterBar`、`ActivityMonitorViewModel` 的 action、`MonitorFiltersTest` | JVM 单测 |
| 新增危险包/规则 | `DangerousPackages` / `DangerousComponentPolicy` | `DangerousComponentPolicyTest`、UI 文案 | JVM 单测 |
| 新增特权命令 | `ShizukuShell` 的 argv 常量 | 调用方（`ComponentDisabler`/`ComponentStateChecker`/`RoleResolver`） | JVM 单测（argv 断言） |
| 改包名 / 版本号 / SDK | 见 `07-build-release-ci.md` | — | 构建 |

## 七、读这套文档的顺序

1. 先读本文，建立"两个世界 + 一条文件通道"的心智模型；
2. 做 Hook / 数据格式 → `02-hook-side.md` + `06-event-format.md`；
3. 做读取通道 / 权限 → `03-read-path-shizuku.md`；
4. 做界面/交互 → `04-ui-and-state.md`；
5. 做禁用与守卫 → `05-disable-and-safety.md`；
6. 出包/发版/跑测试 → `07-build-release-ci.md` + `08-tests.md`。
