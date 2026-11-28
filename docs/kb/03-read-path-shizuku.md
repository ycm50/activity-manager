# 模块侧读取通道（ShizukuShell / 权限 / HookEventReader）

读回链路一律跑在**模块进程**：`HookEventReader` 调 `ShizukuShell.run(argv)`，以 Shizuku/Sui 的特权身份执行 `find`/`rm`，把各应用目录的 `events.log` cat 回 stdout 再交给 `HookEventCodec.parse`。写侧见 02-hook-side.md，行格式见 06-event-format.md。

## 1. ShizukuShell：命令怎么拼、为什么不用 shell 字符串

```kotlin
// ShizukuShell.kt:27-48
val process = Shizuku.newProcess(argv, null, null)   // :29 不经过 shell
val out = readAsync(process.inputStream); val err = readAsync(process.errorStream)
Result(process.waitFor(), out(), err())              // 先抽干管道，再 waitFor
// catch(Exception) → Result(-1, "", reason) + Log.w(:45)
```

- **argv 数组而非 shell 字符串**：`Shizuku.newProcess(argv, null, null)`（`:29`）。注释明确 `newProcess` **不经过 shell**，参数里的 `;`、`$()`、空格都不会被解释（`:13-15`）；`ComponentDisablerTest` 也把「argv 无 shell 注入」当契约。
- **并发抽干两个管道**：先 `readAsync` 两流，再 `waitFor()`（`:37-42`）。先 `waitFor` 再读会死锁：子进程写满 ~64 KB 管道后阻塞在 `write()` 不退出（`:31-36`），`dumpsys package` 远超该阈值。
- **共享线程池**：`newCachedThreadPool`，线程 `shizuku-stream`、daemon（`:106-108`）。每次新建单线程池 = 每次泄漏 2 线程；`newFixedThreadPool(2)` 在两命令并发时死锁（各需 2 线程，`:100-105`）。
- **异常**：`Log.w` 记录 argv + 原因，返回 `exitCode=-1, stdout="", stderr=reason`（`:43-47`）。早期静默丢异常，导致「没授权」与「真没记录」无法区分。

### 1.1 `Result` 语义：退出码 ≠ 成功

```kotlin
data class Result(val exitCode: Int, val stdout: String, val stderr: String) {  // :22-25
    val isSuccess: Boolean get() = exitCode == 0
    val hasOutput: Boolean get() = stdout.isNotBlank()
}
```

`find` 遍历 `Android/data` 会因别人的沙箱打印 `Permission denied` 并**以 1 退出**，而 stdout 完整正确（真机实测）：

| 场景 | exitCode | stdout | 正确判定 |
|---|---|---|---|
| 正常读到日志 | 0 | 非空 | 成功 |
| 读到日志但遍历有噪声 | **1** | 非空 | **成功**（`HookEventReader.kt:48-52` 仅在 stdout 空时报错） |
| 没有日志文件 | 1 | 空 | 空结果，不算错误 |
| 命令不存在 / 无权限 / binder 异常 | 非 0 或 -1 | 空 | 真错误 |

`isSuccess` **只有** `ComponentDisabler` 用（`ComponentDisabler.kt:86`，额外容忍 `already`）；读路径只看 `hasOutput`。

### 1.2 `unavailableReason()`：三态诊断

| 判定顺序（`ShizukuShell.kt:74-83`） | 返回 |
|---|---|
| `!Shizuku.pingBinder()` | `"未连接 Shizuku/Sui：请先启动 Sui（或 Shizuku）"` |
| `checkSelfPermission() != PERMISSION_GRANTED` | `"尚未授予 Shizuku 权限：请点顶栏按钮授权"` |
| 其余 | null（可用） |
| 抛 `Throwable` | `"Shizuku 不可用：" + message` |

`pingBinder()` 为 false 也覆盖「进程里根本没有 binder」——若 `App` 禁用了 Sui 自动初始化却忘了补 `Sui.init()` 就是这个分支（见 02-hook-side.md §5）。

### 1.3 路径常量

`FIND="/system/bin/find"`、`RM="/system/bin/rm"`（绝对路径，PATH 不保证）、`EXTERNAL_DATA_ROOT="/storage/emulated/0/Android/data"`（显式路径，不依赖 `/sdcard` 软链；`ShizukuShell.kt:89-98`）。`ShizukuShell` 被 `HookEventReader`/`ComponentDisabler`/`ComponentStateChecker`/`RoleResolver` 共用，改 `run()` 的异常语义会同时影响禁用/恢复/状态核对。

## 2. ShizukuPermissionController：三态与 binder 死掉

`enum class ShizukuState { IDLE, REQUESTING, GRANTED }`（`:16`）

| 状态 | 何时进入 | label / hint |
|---|---|---|
| `IDLE` | 初始、binder 不在、未授权、任何失败路径 | `"Shizuku"` + 说明原因的 hint（`:54-59`、`:71-75`） |
| `REQUESTING` | `request()` 期间 | `"Shizuku..."` 或 `"Sui..."`（`:86`、`:131`） |
| `GRANTED` | 回调 `PERMISSION_GRANTED` | `detectPermissionSource()` → `"sui(shell)"`/`"shizuku(root)"`（`:177-188`） |

- `refreshStatus()` **只查不弹**（`:47-76`），由 `MainActivity.onCreate` 调用（`MainActivity.kt:46`）；授权只能由顶栏按钮触发。
- 授权两段式：`requestPermission(REQUEST_CODE=1001)` + `addRequestPermissionResultListener`，`withTimeout(5000L)` 超时转 Sui（`:90-117`）；`requestPermission` 抛异常（无 binder）也立刻转 Sui（`:99-104`）。
- **binder 死掉怎么办**：本控制器**没有** `DeathRecipient`/`addBinderDeadListener`，靠每次 `pingBinder()`（`refreshStatus`）和 `ShizukuShell.unavailableReason()`（每次读取、每次历史更新前）重新探测；中途死亡时 UI 不会自动变红，要等下一次刷新才看到 `"未连接 Shizuku/Sui"`。补死亡监听是明确扩展点。
- 协程跑在 `activity.lifecycleScope`（`:106`、`:147`），随 Activity 销毁取消（早期用 `MainScope()` 泄漏）。控制器无单元测试，唯一调用点是 `MainActivity.kt:44-46`。
- ⚠️ `requestViaSui()` 里的 `Sui.init()` 只表示"能初始化"，授权仍走同一个 `Shizuku.requestPermission`（`:119-146`）。

## 3. HookEventReader：find 命令、路径、错误上抛

### 3.1 两条 find

```
# 作用域已知（常规）           HookEventReader.kt:56-62
find <logPathFor(pkg1)> <logPathFor(pkg2)> … -maxdepth 1 -type f -name events.log -exec cat {} +
# 作用域未知（回退）           HookEventReader.kt:65-72
find /storage/emulated/0/Android/data -maxdepth 5 -type f -path */activity_monitor/events.log -exec cat {} +
```

- `scopedArgs` 每包一条**显式文件路径**（`ModuleScope.logPathFor`）。`cat` 输出是**纯文本拼接、无文件名分隔符**，解析完全依赖每行的 `timestamp|pkg|class` 结构。
- 回退只在 `ModuleScope.packages()` 为空时用（`:34-35`），代价是一次完整 `Android/data` 遍历（数百包、约 300 ms+，`ModuleScope.kt:5-8`）。两个 argv 构造函数都是 `public` 纯函数，改语法优先改它们。

### 3.2 ReadResult 与错误上抛

`data class ReadResult(val parsed: List<ParsedHookLine>, val error: String?)`（`:24-26`）：

| 情况 | 返回 |
|---|---|
| 权限不可用 | `ReadResult(emptyList(), unavailableReason())`，**跑命令之前**就返回（`:29-32`） |
| stdout 空 + 非噪声 stderr | `ReadResult(emptyList(), error)`（`:49-51`） |
| 其它（含 exitCode=1 但有 stdout） | `ReadResult(dedupe(parse(stdout)), null)`（`:52`） |

每次读取打一行 `readScoped scope=… rc=… bytes=… err=…`（`:37-42`，`err` 截 200 字符）。这是排查「读不到」的第一现场：拿 `bytes` 与文件真实大小对比即可区分「没读到」与「读到了但解析失败」。

`dedupe`（`:145-146`）= `distinctBy { it.raw }` + `sortedByDescending { timestamp }`；去重键是**整行原文**，同一秒的两个不同事件不会互吞，多进程写出的完全相同行会合并。`toRecords`（`:154-171`）里 `key = line.raw`（用下标作 key 曾导致列表跳位，`ActivityRecord.kt:5-12`）。

### 3.3 clearAll：收集 → 删除 → 复核

```kotlin
// HookEventReader.kt:90-107
val found = ClearOutcome.paths(shell.run(findDirectoriesArgs()).stdout)  // -type d -name activity_monitor -print
if (found.isEmpty()) return ClearResult(emptyList(), emptyList(), ClearOutcome.errorOf(…stderr))
shell.run(removeArgs(found))                                             // rm -rf <p1> <p2> …
val remaining = ClearOutcome.paths(shell.run(findDirectoriesArgs()).stdout)
```

- 删**整个 `activity_monitor` 目录**而非仅 `events.log`（`:75-78`），否则每个被 hook 过的应用都留空壳目录；且**故意不按作用域**（`:80-82`）——包移出作用域后仍留孤儿日志，而「清空」的语义是全清。
- 收集与复核用**同一条 argv**，"已清除"严格等于"这条命令不再列出它"。`ClearResult(directories, remaining, error)`（`:132-139`）：`count=directories.size`，`isComplete = remaining.isEmpty() && error == null`。
- ⚠️ `removeArgs` 把所有路径塞进**一条** `rm`（`:125-129`），极多路径时可能超 `ARG_MAX`；当前不分批，属未实测风险。

## 4. ClearOutcome + ShellErrorText：噪声与失败判定

```kotlin
// ShellErrorText.kt:25-32
val t = line.trim()
if (t.isEmpty() || !t.startsWith("find:")) return false        // 非 find 前缀一律不当噪声
return NOISE_MARKERS.any { t.contains(it, ignoreCase = true) }  // "No such file or directory" / "Permission denied"
```

- `find: /…/com.x/files: No such file or directory` → 噪声（`ShellErrorTextTest.kt:16-21`）
- `find: /…/cache: Permission denied` → 噪声（`:24-30`）
- `find: unknown predicate \`-bogus'` → **真错误**，无噪声关键字（`:33-37`）
- `dumpsys: not found` / 裸 `Permission denied` → **真错误**，不以 `find:` 开头（`:40-43`）

`meaningful(stderr)`（`:39-43`）滤掉噪声与空行后 `\n` 连接并 `trim()`，全噪声 → 空串。`ClearOutcome.paths(stdout)`（`ClearOutcome.kt:19-24`）= 逐行 `trim` → 非空 → `endsWith("activity_monitor")` → `distinct()`，只按后缀过滤（`find` 只会列真实路径）；`errorOf`（`:32-33`）= `meaningful(...).ifEmpty { null }`。
⚠️ 同一规则被 `ComponentStateChecker` 复用（`ComponentStateChecker.kt:74`）——改 `NOISE_MARKERS` 会同时影响「历史更新」的失败判定。

## 5. HookDirectoryLabel

`.../Android/data/<pkg>/files/activity_monitor` → `<pkg>/activity_monitor`：以 `MARKER="/files/"`（`HookDirectoryLabel.kt:13`）为切点，前缀最后一段作包名、后缀整体作尾部，任一为空则回退到路径最后两段（`/only/` → `only`），`:21-31`。唯一调用方是「清空」后的 Toast（`ActivityMonitorViewModel.kt:157`），**只影响可读性**，不参与删除判定；契约见 `HookDirectoryLabelTest.kt`。

## 6. 诊断读取（readErrors / listLogPackages）

「某个应用一条记录都没有」原来是不可判的：没启动、hook 没装上、写盘被拒，三种情况在界面上
长得一模一样。现在读取通道多出两条**只读、按需**的命令：

| 方法 | argv | 用途 |
|---|---|---|
| `HookEventReader.listLogPackages()` | `find <EXTERNAL_DATA_ROOT> -maxdepth 5 -type d -name activity_monitor -print` | 哪些包真的存在日志目录（只有"存在"，不读内容） |
| `HookEventReader.readErrors()` | 同 `readScoped`，但 `-name` 换成 `error.log` | 把 hook 侧失败原因读回来 |

- 两者都复用 `scopedArgs`/`fullTraversalArgs` 的**双策略**（作用域已知就逐包显式路径，
  未知则全量遍历），因此作用域里被移除、但磁盘上还有日志的包也能被列出来。
- `readErrors()` 只在 `unavailableReason() == null` 时才执行，否则返回空列表而不是抛异常——
  诊断本身不能成为新的错误源。
- `HookEventReader.packageOfLogPath(path)` 从 `…/Android/data/<pkg>/files/activity_monitor`
  反解包名，是纯函数，有测试。
- 结果交给 `Diagnostics.build(scope, logPackages, recordCounts, errors)` 归类（纯逻辑），
  UI 只负责展示；`Diagnostics.Report.silent` 即"作用域内、无日志、无记录、无错误"的包。

> 代价：打开诊断面板 = 两次特权往返（列目录 + 读 error.log）。所以它挂在工具栏的 ⓘ 按钮上
> **按需触发**，而不是每次 refresh 都跑。

## 7. 扩展点 / 坑速查

| 要做什么 | 改哪 | 连带影响 |
|---|---|---|
| 加一种读取目标 | 新增 argv 构造函数，复用 `shell.run` | 别改 `run()` 语义，否则禁用/恢复一起受影响 |
| 日志量变大 | 保持 `-exec cat {} +` | 改成 `-exec cat {} \;` 会每文件起一进程，几百包时明显变慢 |
| 增量读（只读新行） | 需新的字节偏移状态，当前是**全量 cat** | 全量读取是大列表下主要慢点 |
| binder 死亡要立刻反映 | 补 `addBinderDeadListener` | 现在只有 `refreshStatus()` 和每次 `unavailableReason()` 重新探测 |
| 不 root 的设备 | 读只需 shell 的 `ext_data_rw` 组 | `rm -rf` 别的应用目录仍需权限 |

1. **绝不用 `exitCode` 当读成功判据**，只看 `hasOutput`（`HookEventReader.kt:48-52`）。
2. **不要给 `find` 加 `2>/dev/null`**：过滤在 Kotlin 侧做，保留 stderr 才能在 `rc/bytes/err` 日志里看到真实故障。
3. **可并发跑命令**：`STREAM_POOL` 为 cached 池，每条命令占 2 线程。
4. **`ReadResult.error` 直接进 UI**（`ActivityMonitorScreen.kt:117` 的 `notice = ui.errorMessage ?: statusHint`），文案会被用户看到。
