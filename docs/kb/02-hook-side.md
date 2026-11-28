# Hook 侧（运行在被 Hook 应用进程内的代码）

## 0. 边界

`ActivityHooker`/`HookEventLog` 跑在每个被作用的应用进程（框架每进程建一个模块实例，身份=目标应用 UID），只能写**该应用自己**的外部私有目录；`HookEventCodec`/`HookExtras`/`SensitiveKeys` 是两侧共用的纯 Kotlin；`App`/`ModuleScope` 在模块自身进程学习作用域、初始化 Sui。Hook 侧只做三件事：决定要不要 hook → 拦截两个生命周期点 → 往
`/storage/emulated/0/Android/data/<该应用包名>/files/activity_monitor/events.log` 追加一行（`HookEventLog.kt:20-22`、`HookEventCodec.kt:76-79`）。读回见 03-read-path-shizuku.md，行格式见 06-event-format.md。

## 1. 加载入口：META-INF/xposed

```
module.prop:1-4        java_init.list:1
minApiVersion=102      com.activity.manager.ActivityHooker
targetApiVersion=102
staticScope=false
autoHotReload=true
```

- `minApiVersion/targetApiVersion=102`：低版本框架不加载；升级 LibXposed API 必须同步这四行与 `libs.versions.toml:9-10`。
- `staticScope=false`：动态作用域，用户须手动勾选应用；作用域靠 `XposedService.getScope()` 运行时学习（`App.kt:34-42`）。
- `java_init.list`：框架据此实例化入口类，类被混淆后必须同步改写。

R8 两条硬约束（`proguard-rules.pro:3-8`）：`-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule { public <init>(); }` 保证入口仍继承框架基类，`-adaptresourcefilecontents META-INF/xposed/java_init.list` 保证 list 里的类名跟着改写；缺任一条 release 包「装得上但从不加载」。`build.gradle.kts:48-52` 的 `packaging.resources.merges` 保住该目录；`libxposed.api` 是 `compileOnly`（`:70`），框架类由宿主提供。

## 2. ActivityHooker

### 2.1 入口点

| 回调 | 行号 | 行为 |
|---|---|---|
| `onModuleLoaded` | `ActivityHooker.kt:47-49` | 只打一行日志，证明模块进了该进程 |
| `onPackageReady` | `:51-91` | 真正的 hook 安装点，每进程一次 |

采集在私有方法里：`record`(`:98-124`)、`describeReferrer`(`:132-143`)、`describeExtras`(`:152-179`)、`clamp`。

### 2.2 过滤与幂等

```kotlin
val myPkg = moduleApplicationInfo.packageName                    // :55
if (pkg == myPkg || pkg == "system" || pkg == "android") return  // :56
synchronized(this) { if (activityHooked) return }                // :58-59
```

`activityHooked`（`:44-45`）是 `@Volatile` 布尔：目标是**框架类** `android.app.Activity`，重复 hook 会让每次启动写两行、时间戳不同，而去重只合并**字节完全相同**的行（`HookEventReader.kt:145-146`），重复行会作为真重复留下。框架每进程一个实例，per-instance 布尔足够。
⚠️ 副作用：每进程只安装**一次** hook 集合；以后要 hook 第二个类，必须把它改成「已安装类集合」，否则永不安装。

### 2.3 两个 hook 点

```kotlin
// ActivityHooker.kt:66-83（省略判空）
hook(activityClass.getDeclaredMethod("onCreate", bundleClass)).intercept { chain ->
    record(chain.thisObject as Activity, HookEventKind.CREATED, (chain.thisObject as Activity).intent)
    chain.proceed()
}
hook(activityClass.getDeclaredMethod("onNewIntent", intentClass)).intercept { chain ->
    record(chain.thisObject as Activity, HookEventKind.NEW_INTENT, chain.args.firstOrNull() as? Intent)
    chain.proceed()
}
```

- **onCreate** 的 intent 取自 `activity.intent`（先 record 后 proceed，字段已由框架填好）。
- **onNewIntent** 是 `protected`，必须 `getDeclaredMethod`（`getMethod` 找不到）；这条 hook 不可省：`singleTop/singleTask/singleInstance` 复用实例时**只**回调它，只 hook onCreate 时这类应用第二次打开一条都不记（`:15-18`）。

### 2.4 record()：字段来源与护栏

`record`（`:98-124`）跑在宿主**主线程**启动路径上，每个可能抛异常的调用都单独 `runCatching`。字段来源（失败一律 null，不抛）：`packageName`←`activity.applicationContext.packageName`，context 为 null 直接 return、**整条事件丢弃**（`:100`）；`activityClass`←`activity.javaClass.name`；`intentAction`←`intent?.action`（不截断，action 名天然短）；`intentData`←`intent?.dataString`+`clamp(200)`；`referrer`←`describeReferrer(activity.referrer)`，`android-app` scheme 只留 host（即包名）、其余原样截断（`:132-143`）；`launchedFromPackage`←`activity.launchedFromPackage`，空串视同 null（`:113-115`）；`taskId`←`activity.taskId`；`processName`←`Application.getProcessName()`（静态，无需 context）；`extrasSummary`←`describeExtras(intent)`。

`launchedFromPackage` 为 null 是**正常答案**：API 36 起只有结果式启动 / 同 uid / 调用方 `setShareIdentityEnabled(true)` 才共享身份（`HookEventCodec.kt:34-40`）。稳定的是 `referrer`（见 06 的 `caller` 派生规则）。

### 2.5 错误处理

| 位置 | 失败时 | 后果 |
|---|---|---|
| `onPackageReady` 外层 catch | `log(WARN,…)`，`activityHooked` 保持 false（`:87-89`） | 该进程静默无记录，宿主不受影响 |
| `record` 外层 `catch (_: Throwable)` | 完全吞掉（`:121-123`） | 事件丢失，无重试无日志 |
| `HookEventLog.append` | 返回 false，**调用方不消费返回值** | 事件静默丢弃 |

原则：**宁可丢记录，不可弄崩宿主**。代价是 hook 侧几乎不可观测——排查只能靠 logcat 的 `TAG="ActivityMonitor"`（`:185`），LSPosed 把模块日志归到 `LSPosedFramework` 标签。

## 3. HookEventLog：写哪、凭什么能写

```kotlin
// HookEventLog.kt:20-22
private val logFile: File? = context.getExternalFilesDir(null)?.let { dir ->
    File(File(dir, HookEventCodec.DIRECTORY_NAME), HookEventCodec.FILE_NAME)
}
```

- **写哪个目录**：`<该应用自己的 external files>/activity_monitor/events.log`（`HookEventLog.kt:20-22`）。
- **凭什么能写**：应用**始终**可写自己的外部私有目录；Android 11+ 禁止的是写**别的包**的 `Android/data/<别的包>/`（`HookEventLog.kt:11-13`、`ActivityHooker.kt:26-28`）。
- **为什么不用 ContentProvider**：包可见性让被 hook 进程解析不到模块 authority，真机报 `Failed to find provider info`；文件不受该限制（`HookEventCodec.kt:51-59`）。
- **写入语义**：`synchronized(this)` + `FileOutputStream(target, true)` + 单次 `write(line+"\n")` + `flush`；`mkdirs()` 失败即 false；只 catch `IOException`/`SecurityException`，其余冒到 `record` 外层（`HookEventLog.kt:30-47`）。

锁只在**单进程内**有效；跨进程安全靠「每包只写自己那份文件」，同一应用多进程写同一文件时依赖 `O_APPEND` 单次小写入（注释原文 "atomic enough for single-line writes"，无文件锁，`:36-37`）。文件**永不截断**，只有 UI 的「清空」会 `rm -rf` 整个目录（见 03）。

## 4. HookExtras：收集 → 打码 → 编码

```
describeExtras(intent)                     ActivityHooker.kt:152-179
  intent?.extras ?: return null             :153
  最多 MAX_EXTRA_FIELDS=5 个标量            :158-171   其余（含 Parcelable/Serializable）continue
  SensitiveKeys.display(key,value)          :173       ← 打码/截断在此
  HookExtras.encodeSummary(parts)           :175       → "k:v,k:v"
HookExtras.encode(event)                    HookExtras.kt:42-61    ← 拼第 4 列
  KEY_EXTRAS("x") 原样拼接，不再二次转义     :56-58
```

Parcelable / Serializable 故意跳过：读它们会执行任意应用代码，值在日志里也无意义（`:145-150`）。

| 常量 | 值 | 作用域 | 依据 |
|---|---|---|---|
| `HookExtras.MAX_FIELD_LENGTH` | 512（**字符**非字节） | 整个第 4 列 | `HookExtras.kt:24`、`joinBounded:122-131` |
| `ActivityHooker.MAX_EXTRA_FIELDS` | 5 | 采集的 extra 个数 | `:188` |
| `ActivityHooker.MAX_DATA_LENGTH` | 200 | `intentData`、web referrer | `:191` |
| `SensitiveKeys.MAX_VALUE_LENGTH` / `MASK` | 64 / `***` | 单个非敏感值 / 敏感值 | `SensitiveKeys.kt:19`、`:16` |

`joinBounded` 是**整对丢弃**，绝不截半个 value；键序固定 `et→a→d→r→c→t→p→x`（`HookExtras.kt:45-58`），预算耗尽时最先丢 `x`，kind/action 必留。各键含义与样例见 06-event-format.md。

## 5. App.kt 中与 Hook 相关的部分

- `ModuleScope`（`ModuleScope.kt:10-32`）活在**模块进程**：`App` 用 `XposedServiceHelper` 监听服务，`onServiceBind`→`ModuleScope.update(service.scope)`，`onServiceDied`→`clear()`（`App.kt:34-47`）。
- `logPathFor(pkg)`（`ModuleScope.kt:29-31`）是路径**唯一拼装点**，复用 `ShizukuShell.EXTERNAL_DATA_ROOT` 与 `HookEventCodec` 常量；改目录名只需改常量，读写同时生效，但**旧日志立刻读不到**。
- `App.attachBaseContext` 先 `ShizukuProvider.disableAutomaticSuiInitialization()`（`App.kt:15`），所以必须在 `onCreate` 自己 `rikka.sui.Sui.init(packageName)`（`:26`）。漏了它 `checkSelfPermission()` 永远 denied，表现是「有日志文件但界面永远 0 条」。
- `ModuleScope.isKnown()` 目前**无调用方**（`ModuleScope.kt:26`）；读侧直接用 `packages().isEmpty()`（见 03）。

## 5.5 onResume hook 与失败可观测性（本轮新增）

### 三个 hook 各自的布尔

原实现只有一个 `activityHooked` 布尔，它一旦置 true，后续任何 hook 都会被跳过——加第二个
hook 类会**永不安装**且无任何提示。现在拆成：

| 标志 | 覆盖 | 失败后果 |
|---|---|---|
| `activityHooked` | `onCreate` + `onNewIntent` | 该进程完全无记录（原有行为） |
| `resumeHooked` | `onResume` | 只少"回到前台"事件，冷启动记录不受影响；失败走 `reportFailure` |

### create/resume 去重

`onCreate` 之后必然紧跟同一个实例的 `onResume`。`lastCreated` 记住刚记过的实例，
`onActivityResumed` 用**引用比较**（`===`）认出来就丢弃这一次 resume 并把 `lastCreated` 清空：
冷启动只产生一行，而从后台回来（同一实例、但相隔很久的重入）仍会被记为 `RESUMED`。
用类名比较会把「同一 Activity 的第二次启动」也吞掉，所以必须比实例。

### 失败写盘

`HookErrorLog` 把失败写进同目录的 `error.log`（`HookErrorCodec` 编解码，纯函数有测试）：

| 触发点 | 记录的 reason |
|---|---|
| `onResume` hook 安装失败 | `hook onResume: <message>` |
| `events.log` 写入被拒（`append` 返回 false） | `events.log write rejected` |
| `record()` 外层异常 | `record <wire>: <message>` |

写入**不能**反过来拖累宿主：`reportFailure` 自己整个包在 try/catch 里，且没有 context 时直接返回。
模块侧用 `HookEventReader.readErrors()` 读回，见 `03-read-path-shizuku.md`。

## 6. 扩展点与坑

| 要做什么 | 改哪 | 连带影响 |
|---|---|---|
| 增加 hook 点（如 `onResume`） | `onPackageReady` 再加 `hook(...).intercept{}`，并把 `activityHooked` 改成集合 | 记录量按生命周期次数放大，UI 无去重维度会爆列表 |
| 增加事件类型 | `HookEventKind` 加枚举 + 单字符 `wire`（`HookEventCodec.kt:4-20`） | `encode` 自动写 `et=`；旧读者 `fromWire` 返回 null 回退 CREATED；UI 标签需同步 |
| 增加采集字段 | checklist 见 06-event-format.md §7 | 消耗 512 字符预算，可能挤掉 `x` |

1. **`intercept` 里不许重活**：它在宿主主线程启动路径上，注释要求 "must never throw or block noticeably"（`:93-97`）。
2. **`activity.intent` 可能为 null**，`record` 用 `intent?` 兜住，字段缺失不是 bug。
3. **`chain.proceed()` 必须调用**；当前放在 `record` 之后，若挪到之前需真机复验 `activity.intent` 是否已填充。
4. **`activityHooked`/`eventLog` 都是 `@Volatile` + 双重检查**（`:101-103`），别删 `synchronized`。
5. **写盘失败静默**（`append` 返回值无人消费，`:104-120`）：排查「某应用一条记录都没有」时先看它的 `Android/data/<pkg>/files/activity_monitor/` 是否存在。
