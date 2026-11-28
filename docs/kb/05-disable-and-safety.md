# 05 组件禁用/恢复与系统关键组件守卫

> 「点 Act/Pkg → pm 执行 → 历史落盘 → 状态回读」全链路 + 两层守卫。UI 见 `04-*.md`，Shizuku 通道见 `01-architecture.md`。

## 一、参与文件

`ComponentDisabler.kt`（argv :104-112、执行、判成功）、`DisableHistory(.Store).kt`（历史模型+行编解码 :57-101 / prefs）、`DangerousComponentPolicy.kt`（BLOCK/WARN/SAFE 纯函数，角色由调用方注入 :39）、`DangerousPackages.kt`（静态名单 :53-110 + `RiskLevel`）、`RoleResolver.kt`（探测角色，解析 :84）、`ComponentStateChecker.kt`（`parse` :133、`parseDisabledPackages` :118）、`SystemPackages.kt`（`isLikelySystem` :37）。除 `DisableHistoryStore` 外均有 JVM 单测。

## 二、一次「禁用」的时序

1. **点击** `Act`/`Pkg`（`selectionMode` 时不渲染防误触：`ActivityMonitorScreen.kt:551-568`）→ `MainActivity.kt:96` → `viewModel::disablePackage`。
2. **立项** `request()`（`ActivityMonitorViewModel.kt:251`）：取角色（:253，缓存 :338-339，特权命令只跑一次）→ 每个目标 `plan()`（:341-365）：读 `FLAG_SYSTEM`/`FLAG_PERSISTENT`（:347-353，不可见时启发式兜底）→ `classify`（:355-363）。
3. **BLOCK 分流**：全拒 → 只 emit 原因、不弹窗（:261-268）；部分拒 → 记日志后 `pending = PendingDisable(plans)`（:270-273）。blocked 项保留，专为弹窗明示（`MonitorUiState.kt:63-74`）。
4. **确认**：`DisableConfirmationDialog` 只列 allowed 前 6 项 + "已自动跳过 N 项系统关键组件"（`ActivityMonitorScreen.kt:598-655`）。
5. **执行** `confirmPending()`（:278）：对 `pending.allowed` **串行**，有 activityClass 走 `disableActivity`，否则 `disablePackage`（:287-292）。
6. **命令**：先过 `refuseIfProtected`（`ComponentDisabler.kt:26,37`）→ `["pm","disable","--user","0",pkg]` 或 `[...,"pkg/cls"]`（:104-108）→ `shell.run` → `Shizuku.newProcess`（`ShizukuShell.kt:29`，stdout/stderr 与 `waitFor` 并发抽干 :37-42）。
7. **判定**：`exitCode==0` **或** 输出含 `already`（`ComponentDisabler.kt:86`）——"already disabled" 即目标状态已达成。
8. **落盘**：仅 Success 才 `record()`（`ActivityMonitorViewModel.kt:296-300`）→ id=max+1（`DisableHistoryStore.kt:31`）、顶掉同目标未恢复旧记录（:45-47）、倒序截断 500（:50）、整体重写（:128-130）。Failure/Refused 不写。
9. **回读不自动发生**：历史页「更新」（`DisableHistoryScreen.kt:85-90`）→ `syncHistory`（:376）：一次 `disabledPackages()`（:399）+ 逐条 `check`（:405）；DISABLED→未恢复、ENABLED/MISSING→已恢复、UNKNOWN→保留原值（:406-411），末尾 `markSynced()`（:419）。

## 三、守卫做在两层

| 层 | 位置 | 输入 | 失败时 |
|---|---|---|---|
| UI/引擎层（主） | `plan`→`classify`（`ActivityMonitorViewModel.kt:355`） | 静态表 + 动态角色 + 两个 flag | 拒绝提示，不执行 |
| 执行层（兜底） | `refuseIfProtected`（`ComponentDisabler.kt:54-60`） | **仅**静态表 BLOCK（:55-56） | 返回 `Refused`，一条 `pm` 都不跑 |

- 第二层看不到动态角色（第三方桌面/安装器只能靠第一层）；两层都不拦 WARN——WARN 即"弹窗确认后可执行"。
- **恢复不受任何守卫**（`ComponentDisabler.kt:51-52,69`）：已坏的东西必须永远能放回，给 restore 加守卫即造砖。
- `Input.activityClass` 被 `classify` **完全忽略**（`DangerousComponentPolicy.kt:25-31` 声明、:39-84 从不读取）：禁安装器一个 Activity 与禁整包同级（`DangerousComponentPolicyTest.kt:31-38`）。

## 四、判定顺序（先命中先返回，`DangerousComponentPolicy.kt:39-84`）

| # | 条件 | 结果 | 行 |
|---|---|---|---|
| 1 | 表条目 level==BLOCK | BLOCK | :43-47 |
| 2 | `pkg in roles.home` | BLOCK（无主屏幕） | :49-51 |
| 3 | `pkg in roles.installer` | BLOCK（装/卸 APK 能力丧失） | :53-58 |
| 4-6 | `roles.ime`/`sms`/`dialer` | WARN | :60-68 |
| 7 | 表条目 level==WARN | WARN | :70-74 |
| 8 | `isPersistent` | WARN | :76-78 |
| 9 | `isSystemApp` | WARN | :79-81 |
| 10 | 其它 | SAFE，`reason=null` | :83 |

可推：动态 IME 高于表 WARN；`isPersistent` 高于 `isSystemApp`；表 WARN 永不覆盖动态 BLOCK。

## 五、DangerousPackages 名单（`DangerousPackages.kt:53-110`）

BLOCK：安装器（`com.android.packageinstaller` 及 google/miui/oplus/huawei 变体）、权限控制（`com.android.permissioncontroller` +GMS）、SystemUI / Settings / `providers.settings`、`providers.media(.module)` / `providers.downloads`、`android` / `com.android.shell` / `phone` / `telecom` / `server.telecom`、WebView、桌面（`launcher(3)`、`nexuslauncher`、`miui.home`、`oplus.launcher` 等）。WARN：GMS/GSF、联系人、短信、DocumentsUI、MTP、证书安装器、应用商店。

**宁可误拒不可误禁**：`RiskLevel.BLOCK` 注释写明**故意没有 override 出口**（:11-21），判错就改表、不加逃生门；名单是 Kotlin 字面量而非 asset——asset 会缺失/被 shrinker 剥掉且失败**静默**，被 `levelOf` 引用的对象 R8 必留（:33-44）；代价不对称——误判 SAFE 可能变砖，误判 BLOCK 只是烦人（`DangerousComponentPolicyTest.kt:9-13`）。一致性由测试强制：包名唯一、`reason`/`displayName` 非空（同文件 :118-127）。

## 六、RoleResolver：三条探测命令

命令用**绝对路径**（PATH 不可靠 :44-45）：home = `cmd role get-role-holders android.app.role.HOME` **并集** `cmd package resolve-activity --brief --user 0 -a MAIN -c HOME`（:33, :54-58）；installer = `cmd package resolve-activity --brief --user 0 -a VIEW -d file:///storage/emulated/0/a.apk -t application/vnd.android.package-archive`（:66-71）；ime = `settings get secure default_input_method`（:73-74）；sms/dialer = `cmd role get-role-holders android.app.role.SMS / .DIALER`（:51-52）。

真机坑（:15-19，测试 `RoleResolverTest.kt:59-68`）：查安装器**必须**带 `-d <data uri>`，否则 Android 16 返回 `No activity found`；`settings get secure sms_default_application` 在该机返回 `null`，故短信/拨号改走 `cmd role`。`parsePackageSet`（:84-90）：丢空行、丢含 `=` 的行（`priority=0 …`）、按 `/` 截包名、要求含 `.` 且无空白（顺带滤掉 `null`/`No activity found`）。

## 七、历史记录

制表符分字段、换行分记录、6 列：`id` `target`(`p`/`a`) `packageName` `activityClass` `disabledAt` `restored`(`1`/`0`)（`DisableHistory.kt:57-101`）。无需转义（包名/类名不含 tab/newline，:53-55）。容错：字段数≠6、id/时间非数字、target 未知、`ACTIVITY` 缺 class → **整行丢弃**不抛异常（:80-101；`DisableHistoryCodecTest.kt:46-61`）。**改 `FIELD_COUNT`(:61) 等于清空老数据**，必须同步写迁移分支。`component` 派生属性给出 `pm` 要的 `pkg/cls` 或裸包名（:29-34）。

持久化（`DisableHistoryStore.kt`）：prefs `activity_monitor_history`（:141），键 `disable_history`（:142）/`last_sync_at`（:143），上限 500（:144），读改写全 `synchronized(this)`。`record` 追加并顶掉同目标未恢复旧记录（:24-53）；`markRestored`/`updateStates`（:55-62 / :72-80）；`clearRestored` 删已恢复并返回数量（:83-89）；`markSynced`/`lastSyncedAt`/`clearSyncMark` 是一次性同步令牌（:97-115）；`pending` 待恢复且 **oldest first**（与 `all()` 倒序相反，:118-122）。

单条恢复 `restore`（`ActivityMonitorViewModel.kt:438`）、全部恢复走 `pending()`（:443），均串行、仅成功者才 `markRestored`（:452-487）。「清除已恢复」须先「更新」，且清完立刻 `clearSyncMark()`（:496-507）——历史是用户唯一"我改过什么"的凭证，不能拿旧 flag 删。

## 八、恢复为何用 `default-state`

`restoreArgs` = `["pm","default-state","--user","0",component]`（`ComponentDisabler.kt:111-112`），注释与测试双钉（:62-68；`ComponentDisablerTest.kt:32-43` 断言不含 `enable`）：`disable` 写的是 override，`default-state` **清除 override** 回到 manifest 默认，才语义互逆；`enable` 写"强制启用"，会把系统/ROM 有意禁用的组件打开。别为"补偿失败"改成先 `enable` 再 `default-state`。

## 九、状态回读

快慢分层（`ComponentStateChecker.kt:52-93`）：`pm list packages -d` 一次命令拿全设备被禁包名（:53，剥 `package:` 前缀 :118-124），包级条目直接查集合（:65-68）；Activity 条目才跑 `dumpsys package <pkg>`（:70）。`parse`（:133-151）：空 dump→UNKNOWN；含 `Unable to find package`/`Unknown package`→MISSING；Activity 先看包级（包禁则组件必禁 :145），再读 `disabledComponents:`/`enabledComponents:` 覆盖块（:170-187），无块退回包级；包级取首个 `enabled=`（:204-209），剥尾部分隔符（:211-222）后映射：0/1→ENABLED、2/3/4→DISABLED、其它 UNKNOWN；符号 `default`→ENABLED、`disabled*`→DISABLED（:235-252）。

历史坑：组件 override 不印在组件行旁，Android 16 组件行没有 `enabled=`，早期实现把已禁用 Activity 读成 enabled，「更新」于是删掉用户还要恢复的条目（:153-169）。`matchesComponent`（:196-201）兼容相对类名 `.MainActivity`，且**不能**只比简单类名（会撞别的包）。

## 十、命令在哪些情况下静默失败

| 情况 | 表现 | 兜底 |
|---|---|---|
| Shizuku 未启动/未授权 | 异常被吞成 `Result(-1,"",reason)`（`ShizukuShell.kt:43-47`） | `confirmPending` **未**先查 `unavailableReason()`（对比 `syncHistory` :378-381），用户只见"失败：…" |
| 包/组件不存在 | 部分 ROM 的 `pm disable` 仍返回 0 | 记成功；「更新」判 MISSING→已恢复（:409） |
| 已是目标状态 | 非零退出但含 `already` | 视为成功（`ComponentDisabler.kt:86`） |
| `pm list packages -d` 空输出 | `hasOutput` 假 → `null`（:53-54），"没有禁用包"被当成命令失败 | 退化为每条一次 `dumpsys`，设备干净时最慢 |
| `pm`/`dumpsys` 只用裸名 | `pm` :98、`dumpsys` `ShizukuShell.kt:95` 依赖 PATH（`cmd`/`settings` 是绝对路径） | 失败以 Failure 暴露，不误报成功 |
| dump 不可解析 | UNKNOWN + 原因（:87-91），保留旧 flag | 提示里逐条列出（:413-415, :428-433） |
| 角色探测全失败 | 集合为空，守卫**静默降级**为只剩静态表 | 无提示；第三方桌面/安装器此时无保护 |

## 十一、新增规则改哪里

- **静态规则**：仅在 `DangerousPackages.kt:53-110` 加 `block(...)`/`warn(...)`。连带影响 `refuseIfProtected`（BLOCK 自动获得第二层拦截，`ComponentDisabler.kt:55`）、`SystemPackages.isLikelySystem`（:39）、`AppInfoResolver` 中文名（:47）。跑 `theMaintainedTableIsConsistent`。
- **动态规则**：`RoleResolver.Roles` 加字段（:24-30）→ `resolve()` 加探测（:32-38）→ 新增 `xxxArgs()`（仿 :66-71，别漏 `-d` 这类必需参数）→ 在 `classify` 插 `if (pkg in roles.xxx)`；**插入位置即优先级**（见第四节）。补 `RoleResolverTest` 解析用例与等级断言。
- **禁用后自动回读**：在 `confirmPending` 收尾前（`ActivityMonitorViewModel.kt:312`）调 `syncHistory()`，但需先把 `history` 刷成 `historyStore.all()`（它读 `state.history`）。
- **「更新」提速**：同包多 Activity 会重复 `dumpsys`，可在 `syncHistory` 循环（:401-416）外按包名缓存。