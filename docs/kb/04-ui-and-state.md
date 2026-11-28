# 04 UI 与状态层

## 1. 文件与职责

| 文件 | 职责 |
|---|---|
| `MainActivity.kt` | 单 Activity 壳：导航 / 持有权限控制器 / 消息转 Toast |
| `ui/ActivityMonitorViewModel.kt` | 全部状态 + 所有特权操作（跨旋转存活） |
| `ui/MonitorUiState.kt` | 屏幕快照，含 `MonitorFilter` 派生快照与 `PendingDisable` |
| `ui/ActivityMonitorScreen.kt` / `ui/DisableHistoryScreen.kt` | 纯渲染 + 事件上抛，不持有业务状态 |
| `MonitorFilters.kt` / `RecordsRepository.kt` | 过滤分组 / 排序与报告，无 Android 类型，可 JVM 测 |

采集侧（Hook 写盘、Shizuku 读盘、权限）见 02-hook-side.md、03-read-path-shizuku.md，禁用策略见 05-disable-and-safety.md；本文从 `HookEventReader` 返回之后讲起。

## 2. 从「读到日志行」到「屏幕上出现一条记录」

1. `init` 直接调 `refresh()`（`ActivityMonitorViewModel.kt:75-79`）——打开读一次，之后靠手动 FAB。
2. `refresh()` 在 `viewModelScope` 里先 `copy(loading = true)`（`:130-132`），顶栏出现 18dp 转圈（`ActivityMonitorScreen.kt:156-164`）。
3. `reader.readScoped()`：先 `shell.unavailableReason()` 短路返回 `ReadResult(emptyList(), reason)`（`HookEventReader.kt:28-32`）；否则拼 `find … -exec cat` 交 `shell.run`（内部 `Dispatchers.IO`，`ShizukuShell.kt:27`）。只有 `!hasOutput && error.isNotEmpty()` 才算失败（`:48-51`）：退出码 1 但 stdout 有数据即成功。
4. `HookEventCodec.parse` 逐行 `split('|', limit = 4)`，少于 3 段或时间戳非数字跳过（`HookEventCodec.kt:106-126`）；`dedupe` 用 `distinctBy { it.raw }` + `sortedByDescending { timestamp }`（`HookEventReader.kt:145-146`）。
5. `toRecords` 令 `key = line.raw`（`:154-171`）——**key 是原始日志行，不是下标**。
6. 回 VM：`state = state.copy(records = …, errorMessage = result.error, loading = false)`（`ActivityMonitorViewModel.kt:134-138`）；`state` 是 `mutableStateOf`（`:64-70`），写入即触发重组。
7. Compose 三级派生：`now = remember(ui.records, ui.timeWindow)` → `visible = remember(ui.records, ui.filter, now) { MonitorFilters.apply(...) }` → `groups = remember(visible, ui.groupByPackage)`（`ActivityMonitorScreen.kt:110-116`）。
8. `LazyColumn` 以 `it.key` 为 item key（`:297-303`）；每行 `appInfo(pkg)`（`ActivityMonitorViewModel.kt:124`）走 `AppInfoResolver` 的 256 项 LRU（`AppInfoResolver.kt:39-44`），查不到包显示包名 + 首字母头像（`ActivityMonitorScreen.kt:572-595`）。

## 3. MainActivity

`by viewModels()` 取 VM（`MainActivity.kt:37`）；`refreshStatus()` 只查不弹（`:44-46`）；`showHistory` 切换两屏（`:49,65-107`）；`messages.collect` 转 Toast（`:54-62`）；`copyToClipboard`（`:112-116`）。**隐式契约**：VM 不持有 Activity，Toast 只能由 composition 收集 `messages` 产生（`:52-53`）；`showHistory` 用 `remember` 而非 `rememberSaveable`（`:49`），历史页旋转会退回监控页。

## 4. ActivityMonitorScreen：区块与交互

| 区块 | 行为 | 来源 |
|---|---|---|
| 顶栏（普通） | 标题 / 权限胶囊 / 导出 / 历史 | `ActivityMonitorScreen.kt:149-188` |
| 顶栏（选择态） | `已选 N`、取消、全选、禁用 | `:121-147` |
| 搜索框 | 每次输入 `onQueryChange`，无防抖但只改内存 | `:217-224` |
| FilterBar | 时间窗 3 chip + 非系统 + 分组 | `:337-371` |
| 提示条 / 计数 | `errorMessage ?: statusHint`；`N activities (filtered from M)` | `:117,236-259` |
| 空态 | 有搜索词 / 读取中 / 有提示 / 默认 四种文案 | `:261-273` |
| FAB | 刷新 + 清空，选择态整体隐藏 | `:191-207` |
| 普通列表 | 点击复制类名，长按进多选 | `:284-320` |
| 分组列表 | 组头点击展开，**长按 = 按包全选** | `:394-401,429-467` |
| 行内 Act/Pkg | 选择态下隐藏，避免误触 | `:550-568` |
| 确认弹窗 | 最多列 6 项 + 被拒数量 | `:597-655,662` |

- **全选只作用于当前可见（过滤后）列表**：`onSelectAll(visible.map { it.key })`（`:131`）；按包全选是**追加**（`state.selected + keys`，`ActivityMonitorViewModel.kt:212-215`）。
- 行副标题按需拼 `新 Intent · ← caller · action`（`:534-547`）；`FIVE_MINUTES` 有枚举值却没有 chip（`:353`）。

## 5. ViewModel：每个 action 的数据流

| 方法 | 数据流 | 位置 |
|---|---|---|
| `setQuery/setTimeWindow/toggleExcludeSystem/toggleGrouping/toggleExpanded` | 纯 `copy`，无 IO | `ActivityMonitorViewModel.kt:83-104` |
| `togglePackageFilter / clearFilters` | **已接线**：FilterBar 的「包」chip 打开 `PackageFilterDialog`，`清除` 走 `clearFilters` | `:138-161` |
| `refresh` | 见 §2 | `:130-140` |
| `clearRecords` | `reader.clearAll()` → **先**清空 `records` → 按 `count/isComplete` 组消息，目录名经 `HookDirectoryLabel.of` 缩写 | `:142-168` |
| `export` | `exporter.export(newestFirst(state.records))`，**全量、忽略筛选** | `:170-182` |
| `beginSelection/toggleSelected/exitSelection/selectAll/selectPackage` | 纯集合增删，置 `selectionMode` 并合并 key | `:186-215` |
| `disablePackage / disableActivity` → `request` | 转 `List<Pair<String,String?>>` → `roles()`（进程内缓存）→ `plan()` → 全 BLOCK 直接报原因，否则 `pending = PendingDisable(plans)` | `:225-275` |
| `disableSelected` | 用全量 `records` 反查 key；空则提示「已不在列表中」 | `:234-249` |
| `confirmPending` | 逐条禁用，成功即 `historyStore.record`，末尾清选择 + 重读历史 | `:278-332` |
| `syncHistory` | 见 §9 | `:376-436` |
| `restore / restoreAll` | 串行恢复 → `markRestored` → 刷新列表 | `:438-487` |
| `clearRestored` | 无 `lastSyncedAt` 直接拒绝；成功后 `clearSyncMark()` 一次性消费 | `:496-510` |

## 6. 协程 / 线程 / 生命周期 / 旋转 / 节流

- 所有异步都在 `viewModelScope`（`:131,143,171,252,282,377,458,502`）：旋转不取消，Activity 真正销毁才取消；阻塞 IO 下沉在 `ShizukuShell.run` 与 `ReportExporter.export`（`ReportExporter.kt:33`）。授权弹窗协程在 `activity.lifecycleScope`，5s 超时转 Sui（`ShizukuPermissionController.kt:106,147,196`）。
- **已加节流**：`refresh()` 入口有 `if (state.loading) return`，在途刷新直接忽略（连点 FAB 不会再并发多条 `find`）。仍**没有** debounce：搜索只是纯内存过滤，不需要。
- 搜索无防抖但不做 IO；无筛选条件时 `MonitorFilters.apply` 直接返回入参（`MonitorFilters.kt:75-79`）。
- 旋转后保留 `records/query/selected/pending/history/busy/synced`（`MonitorUiState.kt:9-15`）；不保留 `showHistory`（`MainActivity.kt:49`）。

## 7. MonitorUiState

`filter` 是 `get()` 派生属性，每次访问新建 `MonitorFilter`（`MonitorUiState.kt:44-45`），但为 `data class`，`remember` 的 key 比较走 `equals`；`selectedCount` 同理（`:47`）。`PendingDisable` 保留 `blocked` 而不静默丢弃，弹窗才能报「跳过 N 项」（`:63-74`）。`UiMessage(text, long)` 是唯一一次性消息载体（`:76-82`）。

## 8. MonitorFilters：时间窗与过滤语义

| 规则 | 语义 | 位置 |
|---|---|---|
| `TimeWindow.since` | ALL=null；FIVE_MINUTES/ONE_HOUR=now−Δ；TODAY=`startOfDay`（设备时区日历日，**不是**最近 24h） | `MonitorFilters.kt:19-36` |
| `apply` | 五条件 **AND**：`timestamp >= since`（含边界）、query、packages、prefix、excludeSystem | `:81-88` |
| 空筛选快路 | 无条件下返回同一实例（`assertSame` 锁定） | `:75-79`、`MonitorFiltersTest.kt:36-39` |
| `matches` / `matchesPrefix` | 包名或类名子串（忽略大小写）/ 全限定名或简单名 `startsWith` | `:91-98` |
| `groupByPackage` | `LinkedHashMap` 首现顺序（输入最新在前 → 最近启动的包最前），组内保持原序 | `:104-110`、`MonitorFiltersTest.kt:126-138` |
| `packagesOf / activitiesOf` | distinct + sorted，供未接线的多选面板 | `:113-118` |

`excludeSystem` 的系统判定由调用方注入谓词（生产为 `SystemPackages.isLikelySystem`：前缀表 + `DangerousPackages` + 精确名，`SystemPackages.kt:37-42`），测试注入 lambda——**过滤规则里不出现 `PackageManager`**。

## 9. RecordsRepository 与历史页

`newestFirst` **排序而非反转**，幂等、容忍 0/1 元素（`RecordsRepository.kt:24-27`）；旧的 `asReversed()` 让导出文件最旧在前。`formatReport` 输出三行表头 + `序号. [时间] 包名` + `Activity: 类名`（`:35-48`），空列表仍有合法表头（`RecordsRepositoryTest.kt:109-113`）。`filterRecords` 只按 query，UI 已不用（`:29-33`）。

`DisableHistoryScreen`：状态文本四态（进度 / 空 / 统计 +「先点更新」提醒，`DisableHistoryScreen.kt:112-124`）；「更新」常驻、「全部恢复」仅当有待恢复、「清除已恢复」仅当有已恢复，`busy` 时全禁用（`:85-100`）；列表 key=`it.id`（`:139`）、`BackHandler` 对齐返回键（`:63`）。`syncHistory` 先 `disabledPackages()` 批量取，只有 Activity 级才逐条 `dumpsys`（`ActivityMonitorViewModel.kt:399`）；`MISSING` 视为已恢复，`UNKNOWN` 保留原状态并逐条列名（`:406-411`）。

## 10. ui/theme

`LspoTheme`：Android 12+ 且 `dynamicColor` 为真时用 `dynamicLight/DarkColorScheme(context)`，否则退回固定 Purple 调色板（`Theme.kt:37-51`）；`Typography` 只覆盖 `bodyLarge`（`Type.kt:10-17`）。改配色只动 theme；但 `FilterChip` 标签写死 `fontSize = 11.sp`（`ActivityMonitorScreen.kt:357,363,368`）。

## 11. remember / derivedStateOf 约定（踩过坑）

**硬规则：来自普通参数的派生值一律 `remember(依赖…)`，禁止裸 `remember { derivedStateOf { … } }`。**

历史 bug：`val visible by remember { derivedStateOf { filterRecords(records, query) } }` —— `records` 是函数参数而非 `State`，`derivedStateOf` 追踪不到，闭包永久捕获首次的空列表：日志确认 `bytes=84` 已读到数据，界面却永远 0 条（`开发经验总结.md:130-157`）。现行写法 `ActivityMonitorScreen.kt:107-116`，注释即写明「unkeyed remember would capture the initial empty list」。

配套约定：`SimpleDateFormat` 用 `remember { }` 建一次、`remember(timestamp)` 只算一次（`ActivityMonitorScreen.kt:481-482`）；列表 key 用业务标识（`it.key` `:302`、组头 `group:+pkg` `:394`、历史 `it.id`），下标做 key 会滚动跳动、diff 失效（`开发经验总结.md:325-328`）。

## 11.5 筛选面板与诊断（本轮新增）

| 交互 | 入口 | 状态 | 说明 |
|---|---|---|---|
| 按包筛选 | FilterBar「包 N」chip → `PackageFilterDialog` | `MonitorUiState.filterPanel` / `packages` | 候选包与 Activity 列表在**打开面板时**算一次（`openFilterPanel`），打字只过滤 `visiblePackages` |
| Activity 前缀 | 面板下半部分点一行 | `activityPrefix` | 再点一次取消 |
| 清除筛选 | 有筛选时 FilterBar 出现「清除」 | `clearFilters()` | 同时关闭面板 |
| 5 分钟窗口 | FilterBar 第二个 chip | `TimeWindow.FIVE_MINUTES` | 枚举与 `since()` 早已实现，只是没出 chip |
| 诊断 | 顶栏 ⓘ | `diagnostics` / `diagnosticsLoading` | 两次特权往返，按需触发；结果 `Diagnostics.Report` |
| 本地历史标记 | 计数行 | `archived` / `archiveSize` | 归档条数多于在线条数时显示「含本地历史 N」 |

> `MonitorUiState.hasFilters` 只看**收敛条件**（query/时间窗/包/前缀/排除系统），
> `archived`、`archiveSize` 不算筛选——否则一开历史就会误显示「清除」。

## 12. 扩展点：改哪里

**新增筛选项**（如「只看新 Intent」）四处一起改：① `MonitorFilter` 加字段并**带默认值**（`MonitorFilters.kt:40-49`），否则测试里多处构造点全要动；② `MonitorFilters.apply` 的短路条件与 `filter {}` 各加一条（`:75-87`）并补测试；③ `MonitorUiState` 加字段并在 `filter` getter 透传（`MonitorUiState.kt:16-45`）；④ VM 加 `toggleXxx()`（照 `:91-93`）+ `MainActivity` 传参（`MainActivity.kt:92-93`）+ Screen 形参与 `FilterBar` chip（`ActivityMonitorScreen.kt:91,226-233,337-371`）。

**新增列表字段**（如把 `extrasSummary` 上屏）三处：① `ActivityRecord` 加字段后**必须**在 `HookEventReader.toRecords` 映射（`HookEventReader.kt:154-171`），漏改则永远是默认值；② `ActivityItem` 的 `listOfNotNull(...)` 追加一项（`ActivityMonitorScreen.kt:534-538`），注意 `maxLines = 1` 会截断；③ 要进报告则改 `RecordsRepository.formatReport`（`RecordsRepository.kt:41-46`）+ `RecordsRepositoryTest.kt:84-107`。

## 13. 已知隐式契约与坑

1. `emit` 是 `tryEmit` + `extraBufferCapacity = 8`、无 replay（`ActivityMonitorViewModel.kt:72-73,512-514`）：Activity 不可见时消息丢失。
2. `clearRecords` **已改为诚实清空**：先执行删除，只有 `result.isComplete` 时才清列表并清归档；
   部分失败时保留列表并如实报告残留目录数（原实现先清 UI，失败后界面假空）。
3. 导出与批量禁用都基于全量 `state.records` 而非 `visible`（`:172`、`:240-242`）：搜索词不影响导出内容与选中解析。
4. 刷新后旧 key 可能失效，`disableSelected` 走「已不在列表中，请刷新后再试」（`:244-247`），而非禁用错对象。
5. `remember` 依赖 `List` 结构相等，内容相同的两次刷新不移动 `now`（`ActivityMonitorScreen.kt:110`）。
6. `ActivityItem` 是 public `fun`（`:471`），可复用但需自带 `AppInfo`；`selectionMode` 为真时 Act/Pkg 整体消失（`:551`）。
7. `MonitorFilter` 必须保持 `data class`，塞入非值字段会让 `remember` key 永不相等。