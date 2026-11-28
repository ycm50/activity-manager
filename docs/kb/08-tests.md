# 08 测试体系

> 仓库约定：**禁止直接 gradle 编译**，默认交 Android Studio；用户明确允许时才用 `gradlew`（测试列表.md:7）。平时只测改动部分，用户说「全局测试」才按 测试列表.md 全表执行。

## 一、格局：只有一层 JVM 单测

| 事实 | 依据 |
|------|------|
| **无 `app/src/androidTest`**，无 instrumentation / Robolectric / Mockito / coroutines-test | 全仓 glob 为空；app/build.gradle.kts:76 仅 `testImplementation(libs.junit)` |
| 13 个测试类、**121 个 `@Test`** | 11/11/6/6/8/6/19/6/12/8/11/11/6（顺序同下表） |
| 测试 import 只有 `org.junit.*` + `java.time.Instant` + `java.util.TimeZone`，零 `import android.*` | 全仓 grep |

由此产生**隐式契约**：能进单测的逻辑必须「无 Android 类型 + 外部事实靠参数/谓词注入」。源码痕迹：`MonitorFilters.apply(..., isSystemPackage: (String)->Boolean)`（MonitorFilters.kt:69）、`DangerousComponentPolicy.Input` 由调用方查好 roles/flags（DangerousComponentPolicy.kt:25-31）、`ComponentStateChecker.parse(dump, entry)` 只吃字符串（ComponentStateChecker.kt:133）。**改这些签名会连带改测试**；新逻辑照此形态写才可测。

## 二、13 个测试类

| 测试类 (#Test) | 被测 API | 关键断言 / 暴露的契约 |
|---------------|---------|---------------------|
| `HookEventCodecTest` (11) | `encode/parse`（HookEventCodec.kt:84,106）、`DIRECTORY_NAME`/`FILE_NAME`(:76,79)、`MAX_PARTS=4`(:82) | 3 列旧行仍解析为 `CREATED`；`split(limit=4)` 使第 4 列永不吞进类名；写入侧 sanitize 把竖线/换行换成 `_`；半写行被忽略不抛异常；`activity_monitor`/`events.log` 与真机布局、Shizuku `find -name` 共用，改名即失效 |
| `HookExtrasTest` (11) | `encode/apply/encodeSummary/decodeSummary/escape/unescape`（HookExtras.kt:42,64,107,113,134,154）、`MAX_FIELD_LENGTH=512`(:24) | create 事件不写第 4 列（`""`）、NEW_INTENT 至少 `et=n`；超长整对丢弃（`joinBounded` :122-131）而非切在 value 中间；taskId 必须数字；坏键值退化为 null；`extrasSummary` 原样写入**不再二次转义**（:56-58） |
| `SensitiveKeysTest` (6) | `isSensitive/display`（SensitiveKeys.kt:39,48）、`MASK`(:16)、`MAX_VALUE_LENGTH=64`(:19) | 子串 + 大小写不敏感（`TOKEN`/`PassWord` 命中，`song_id` 不命中），新词往 `MARKERS`(:21-36) 加；敏感值恒为 `***` 不泄露长度，非敏感值截断为 64+省略号 |
| `ClearOutcomeTest` (6) | `paths/errorOf`（ClearOutcome.kt:19,32）、`HookEventReader.ClearResult`(:132-139) | 只认以 `activity_monitor` 结尾的行并 distinct；`find:`+No such file/Permission denied 是噪声，`rm: ... not permitted` 要保留；`isComplete = remaining.isEmpty() && error == null`，`count` 只数已删 |
| `ShellErrorTextTest` (8) | `isTraversalNoise/meaningful`（ShellErrorText.kt:25,39） | 只过滤 `find:` 前缀 + `NOISE_MARKERS`(:19-22)；`find: unknown predicate` 属真实错误；`dumpsys: not found` 永不当噪声；全噪声塌缩为空串 |
| `ComponentDisablerTest` (6) | `disablePackageArgs`(:104)/`disableActivityArgs`(:107)/`restoreArgs`(:111) | argv 严格 `[pm, disable, --user, 0, target]`；`; rm -rf /data` 整段留在一个元素；`args[1]=="default-state"` 且 `!contains("enable")`；无元素是 `sh`/`-c` |
| `ComponentStateCheckerTest` (19) | `parse`(:133)、`parseDisabledPackages`(:118)、`CheckResult`(:23-25) | 数值 0,1→ENABLED、2,3,4→DISABLED、其余 UNKNOWN；`disabled-user`/`default` 语义；`enabled=x,`/`enabled=x)` 去尾标点(:211-222)；组件 override 在独立 `disabledComponents:` 块(:153-169)；包被禁覆盖组件 override(:141-147)；`.MainActivity` 也能匹配全限定名(:196-201)；MISSING/UNKNOWN 绝不猜；UNKNOWN 必须带 reason |
| `DisableHistoryCodecTest` (6) | `encode/decode`（DisableHistory.kt:63,75）、`FIELD_COUNT=6`(:61) | 6 种坏行（字段不足/id 非数字/未知 target/ACTIVITY 缺 class/空行/垃圾）全部跳过；`restored` 用 `1/0`(:71,99)；`component` 是 `包名/类名` 直接喂 pm |
| `DangerousComponentPolicyTest` (12) | `classify`（DangerousComponentPolicy.kt:39）、`DangerousPackages.all/levelOf/entryOf`(:116-121) | 优先级即测试顺序(:43-83)：表 BLOCK→桌面→安装器→IME/SMS/Dialer WARN→表 WARN→常驻→系统→SAFE；Activity 级请求对受保护包同样 BLOCK；动态角色补静态表盲区（第三方桌面/安装器）；`theMaintainedTableIsConsistent` 校验无重复包名与空 reason——**新增表条目自动被覆盖** |
| `RoleResolverTest` (8) | `parsePackageSet`(:84)、`installerArgs`(:66)、`roleArgs`(:51)、`imeArgs`(:73) | fixture 为真机原样输出；`resolve-activity` 的 `priority=...` 行靠"含等号即丢"(:87)；安装器必须带 `-d file://...`+APK MIME；短信/拨号走 `cmd role`（`settings get secure` 在该机返回 null）；`null`/`No activity found` 得空集（靠"必须含点" :89） |
| `MonitorFiltersTest` (11) | `apply/groupByPackage/packagesOf`（MonitorFilters.kt:65,104,113）、`TimeWindow.since/startOfDay`(:19,27) | 空过滤必须 `assertSame` 返回同一实例（长列表每次重组都跑）；窗口 `>= since` 含边界(:82)；`今天`用 `TimeZone.getDefault()` 现算，跨时区成立；系统判定由 lambda 注入；分组保首次出现序、`packagesOf` distinct+sorted |
| `RecordsRepositoryTest` (11) | `filterRecords`(:29)/`newestFirst`(:24)/`formatReport`(:35) | `newestFirst` 是 `sortedByDescending` 而非 `asReversed`，幂等且忽略入参顺序（导出反序 bug 的护栏）；报告断言固定 `TimeZone.setDefault(UTC)` 并在 finally 还原(:85-106)；fixture 用 `id*1000L`——报告只打到秒，1/2/3 ms 会全渲染成 00:00:00(:11-13) |
| `HookDirectoryLabelTest` (6) | `HookDirectoryLabel.of`（HookDirectoryLabel.kt:21）、`MARKER="/files/"`(:13) | `.../files/activity_monitor` → `<pkg>/activity_monitor`，结果不含 `storage`/`Android`；形状异常退化为最后两段，绝不返回空串（清空确认 toast 要显示） |

## 三、JVM 单测与真机验证的分工

| 层 | 覆盖 | 通过标准 |
|----|------|---------|
| JVM | 纯解析/编解码/argv/过滤/报告/策略表 | 0 failure / 0 error（测试列表.md:35） |
| 构建产物 | APK 存在、版本默认 `1.0 (1)`、`-P` 注入后 aapt 正确、`adb install -r` 可覆盖 | 测试列表.md:39-51 |
| 真机功能 14 项 | onNewIntent 补记、extras 打码、启动来源、图标中文名、时间窗、排除系统、分组、多选、按包全选、批量确认、旋转保持、导出顺序、清空复核、线程不增长 | 测试列表.md:54-74 |
| 危险守卫 | `tmpscripts\guard-verify.ps1 -Phase snapshot`/`verify`，`RESULT: PASS`，意外禁用自动 `pm default-state` 回滚 | 测试列表.md:77-94 |
| 回归 7 项 | 无权限、无 Shizuku、更新、恢复、清除已恢复、导出、搜索无结果 | 测试列表.md:97-107 |

无法进单测的原因明确：`ShizukuShell.run` 直连 `Shizuku.newProcess`（ShizukuShell.kt:29）、`App.kt` 做 `Sui.init`、`ReportExporter` 走 MediaStore、Compose 依赖重组——只能真机验。

## 四、测试列表.md 维护规则

- 平时**只测改动部分**；只有用户说「全局测试/全量测试」才按全表执行（:3）。
- **只有用户说「更新测试列表」时才修改该文件**（:4），并随 commit 入库。
- `本轮状态` 列（修改/新增/未改（回归））是人工执行范围提示（:21-33），非自动化标记。
- 探针脚本一律放 `tmpscripts/`（已 gitignore，.gitignore:37），不污染工程（:9）。

## 五、可直接复制的命令

```powershell
.\gradlew.bat :app:testDebugUnitTest --console=plain                      # 全量
.\gradlew.bat :app:testDebugUnitTest --tests "*.HookEventCodecTest" --console=plain
.\gradlew.bat :app:testDebugUnitTest --tests "*.ComponentStateCheckerTest" --tests "*.MonitorFiltersTest" --console=plain
.\gradlew.bat :app:testDebugUnitTest --tests "*.HookEventCodecTest.partialTrailingLineIsIgnored" --console=plain
.\gradlew.bat :app:assembleDebug --console=plain
.\gradlew.bat -PappVersionCode=10004 -PappVersionName=1.0.4 assembleDebug --console=plain
adb install -r app\build\outputs\apk\debug\app-debug.apk
.\tmpscripts\guard-verify.ps1 -Phase snapshot   # 之后在 App 内尝试禁用危险组件
.\tmpscripts\guard-verify.ps1 -Phase verify
```

## 六、新增功能该在哪加测试

| 新增内容 | 落点 | 做法 |
|---------|------|------|
| 日志字段/编码格式 | `HookEventCodecTest` + `HookExtrasTest` | 先保证 3 列旧行兼容，再往 `HookExtras` 加 `KEY_*`(:32-39) 并补 round-trip 与 `MAX_FIELD_LENGTH` 截断 |
| shell 命令 | argv 抽成 `companion object` 纯函数（照 `ComponentDisabler`），新建 `XxxArgsTest` | 断言五元组结构、无 `sh`/`-c`、参数整段不分词 |
| 输出解析（dumpsys/pm/…） | 新建 `XxxParserTest`，函数放 `companion object` 且只吃 `String` | fixture 用真机原样输出；坏输入必须 UNKNOWN/跳过而非抛异常 |
| 过滤维度 | `MonitorFiltersTest` | `MonitorFilter` 加字段 + `apply` 加条件，别破坏"空过滤返回同一实例"的 `assertSame` |
| 危险包/风险策略 | `DangerousComponentPolicyTest` | 加表项即被 `theMaintainedTableIsConsistent` 覆盖；新角色走 `RoleResolver.Roles` 注入 |
| Compose/PackageManager/SharedPreferences | **不进单测** | 先抽出纯函数再测；剩余行为写进 测试列表.md §三/§四（用户要求更新时才动） |

现成注入点：`ComponentDisabler(shell)`(ComponentDisabler.kt:16)、`ComponentStateChecker(shell)`(:15)、`HookEventReader(shell)`(HookEventReader.kt:16)、`RoleResolver(shell)`(RoleResolver.kt:21)。但 `ShizukuShell` 是**具体类不是接口**且 `run` 为 `suspend`——要 fake 需先抽接口并引入 `kotlinx-coroutines-test`（当前依赖里没有，libs.versions.toml:39 只有 junit）。

## 七、本轮新增的测试类

| 测试类 | 覆盖的隐式契约 |
|---|---|
| `SensitiveUriTest` | 只对**敏感参数名**打码，非敏感值、参数顺序、scheme/authority/path 一字不动；`?flag` 无值不处理；null/空串原样返回；query 与 fragment 都处理 |
| `HookErrorCodecTest` | 三列格式；reason 截断到 120 字符加省略号；reason 里的 `|`/`\n` 被清洗因此**一行进一行出**；坏行整行丢弃 |
| `RecordArchiveTest` | 合并按行文本去重、按行内时间戳倒序、超上限**丢最旧**；不可解析行永不入库；无新增且未超限时**返回原列表引用**（刷新热路径不重建） |
| `DiagnosticsTest` | "静默包"=无日志+无记录+无错误；只有错误的包不算静默；作用域未知要单独标记（不能当成"全部静默"）；作用域外的证据包也要出现；每包错误按新→旧 |
| `ActivityRecordKindTest` | 冷启动 `kindLabel == null`（否则每行都长徽标）；`RESUMED`/`NEW_INTENT` 有文案；`caller` 优先 `launchedFromPackage`，空白串要落到 `referrer` |
| `FilterPanelStateTest` | 空 query 显示全部候选包；query 大小写不敏感；`hasFilters` 只看收敛条件（`archived` 不算）；`packages = emptySet()` 必须等于"不限" |

另在既有测试里补了三条：`HookEventCodecTest` 的 `et=r` 往返、未知 wire 值回落 `CREATED`、
以及 `resumedKindRoundTripsWithoutBreakingOlderReaders` 断言第三列仍是类名。

> 当前全量：**158 个 `@Test`**，`:app:testDebugUnitTest` 全绿。

交叉主题：版本号与发布流程见 07-build-release-ci.md。
