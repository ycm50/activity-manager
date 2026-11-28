# 事件数据格式（跨进程契约）

> 唯一的跨进程契约：Hook 侧写（02-hook-side.md）、模块侧读（03-read-path-shizuku.md）。`HookEventCodec`/`HookExtras`/`SensitiveKeys` 是纯 Kotlin 且**同时编进两侧**（框架把模块 dex 载入目标进程），两侧代码永远同版本，兼容风险只来自**磁盘上已有的旧日志**。

## 1. 一行 = 一条事件

```
timestamp|packageName|activityClass[|et=…;a=…;d=…;r=…;c=…;t=…;p=…;x=…]
 └ 第 1 段              └ 第 2 段    └ 第 3 段        └ 可选第 4 段（HookExtras）
```

| 常量 | 值 | 行号 |
|---|---|---|
| `SEPARATOR` | ASCII 竖线，0x7C | `HookEventCodec.kt:73` |
| `MAX_PARTS` | 4（`split(separator, limit = 4)`，第 4 段吃掉剩余全部字符） | `:82`、`:115` |
| `DIRECTORY_NAME` | `activity_monitor` | `:76` |
| `FILE_NAME` | `events.log` | `:79` |
| 行终止 | 单 `\n`（writer 追加 `encode(event) + "\n"`，`HookEventLog.kt:39`） | — |
| 编码 | UTF-8（`toString().toByteArray()`，`HookEventLog.kt:39`） | — |

### 1.1 可直接复制的样例

```
1700000000000|com.example.app|com.example.app.MainActivity
```
（3 段：`onCreate`、无任何可用附加信息。来源 `HookEventCodecTest.kt:21-26`）

```
1700000000000|com.example.app|com.example.app.MainActivity|et=n;a=android.intent.action.VIEW;d=https%3A//example.com/a?b%3Dc%7Cd%3Be;r=com.caller;c=com.caller;t=42;p=com.example.app%3Amain;x=id:7,token:***
```
（4 段全字段：`onNewIntent` + action + 含 `|;=` 的 data + referrer + 调用方 + taskId + 含 `:` 的进程名 + 已打码的 extras 摘要。断言见 `HookEventCodecTest.kt:105-127`）

```
1700000000000|com.example.app|com.example.app.MainActivity|et=n
```
（最小 4 段：只有事件类型，`HookExtrasTest.kt:33-35`）

## 2. 第 4 段：HookExtras

### 2.1 键位与写入顺序

| 键 | 字段 | 转义 | 何时省略 | 依据 |
|---|---|---|---|---|
| `et` | `kind` | 是 | **等于 CREATED(`c`) 时整对省略** | `HookExtras.kt:45-47` |
| `a` | `intentAction` | 是 | 值为 null | `:48` |
| `d` | `intentData`（已 clamp 200） | 是 | null | `:49` |
| `r` | `referrer` | 是 | null | `:50` |
| `c` | `launchedFromPackage` | 是 | null | `:51` |
| `t` | `taskId` | **否**（纯数字） | null | `:52` |
| `p` | `processName` | 是 | null | `:53` |
| `x` | `extrasSummary` | **否**（自身已转义） | null / 空串 | `:56-58` |

分隔：对间 `;`（`PAIR_SEPARATOR`，`HookExtras.kt:26`），键值 `=`（`ASSIGN`，`:27`）。全部省略时 `encode` 返回 `""`，`HookEventCodec.encode` 就不写第 4 段（`:93-97`）——**这正是 3 段/4 段两种形状并存的原因**。

### 2.2 转义规则

`escape`（`HookExtras.kt:134-151`）把 8 个字符换成百分号序列，含 `%` 自身（防双重编码歧义）：

| 字符 | 编码 | 为什么必须 |
|---|---|---|
| `%` | `%25` | 否则解码无法判断哪个 `%` 是转义引导符 |
| 竖线 | `%7C` | 第 4 段内的竖线会污染段切分 |
| `;` | `%3B` | 对分隔符 |
| `=` | `%3D` | 键值分隔符 |
| `\n` / `\r` | `%0A` / `%0D` | 换行会**把一行劈成两行**，直接破坏文件结构 |
| `,` | `%2C` | extras 摘要的对分隔符 |
| `:` | `%3A` | extras 摘要的键值分隔符（所以 URL 里的 `:` 也会被转义） |

`unescape`（`:154-172`）逐字符扫描，能解析的 `%XX` 还原，否则**原样保留**（`"50%"`、`"ok%zz"` 不变，`HookExtrasTest.kt:102-106`）。两侧都有快速返回：`escape` 无歧义字符时原样返回（`:135`），`unescape` 无 `%` 时原样返回（`:155`）。

### 2.3 extras 摘要 `x`

格式 `key:value,key:value`，由 `encodeSummary`/`decodeSummary` 负责（`:107-120`），两侧都 `escape`。解码时畸形项**跳过不报错**（`junk`、空项、缺冒号），见 `HookExtrasTest.kt:116-124`。

```
x=keyword:周杰伦,redirect:https%3A//x.y/p?q%3D1&r%3D2,password:***
```
（中文原样保留：`escape` 只处理上表那 8 个字符；`=` 转义后 URL 仍是合法的一对。）

### 2.4 长度上限与截断

| 规则 | 值 | 行为 | 依据 |
|---|---|---|---|
| 第 4 段总长 | 512 **字符** | `joinBounded` 逐对累加，**超限的那一对及其后全丢**，绝不截半个值 | `HookExtras.kt:24`、`:122-131` |
| 单次采集的 extra 数 | 5 | 达到即停止遍历 | `ActivityHooker.kt:188`、`:158-171` |
| `intentData` / web referrer | 200 字符 | `clamp` 追加 `…` | `ActivityHooker.kt:191` |
| 单个 extra 值 | 64 字符 | `SensitiveKeys.display` 追加 `…` | `SensitiveKeys.kt:19`、`:50-54` |

键序固定，因此**预算耗尽时最先丢 `x`**，`et`/`a` 一定保留。超限测试断言「行仍可解析、类名完好、总长 < 600」（`HookExtrasTest.kt:76-85`）。

## 3. SensitiveKeys：打码规则

```kotlin
// SensitiveKeys.kt:39-54
fun isSensitive(key: String) = MARKERS.any { key.contains(it, ignoreCase = true) }
fun display(key, value) = if (isSensitive(key)) MASK
    else if (value.length <= MAX_VALUE_LENGTH) value
    else value.substring(0, MAX_VALUE_LENGTH) + "…"   // MASK="***", MAX_VALUE_LENGTH=64
```

`MARKERS`（`:21-36`）：`password, passwd, pwd, token, secret, cookie, session, auth, credential, apikey, api_key, access_key, signature, private`。

| 契约 | 说明 | 依据 |
|---|---|---|
| 子串匹配、大小写不敏感 | `userToken`/`TOKEN`/`PassWord` 全部命中 | `SensitiveKeysTest.kt:15-48` |
| 打码后**不泄漏长度** | 500 字符的 token 也只写 `***` | `SensitiveKeysTest.kt:65-68` |
| 普通键照常写 | `id`/`uid`/`tab`/`type`/`from`/`keyword`/`song_id` 不受影响 | `SensitiveKeysTest.kt:37-42` |
| 只在 extras 摘要上生效 | `display` 的唯一调用点是 `ActivityHooker.kt:173` | — |

⚠️ **坑**：`auth` 会命中 `author`、`private` 会命中 `privateKey`——宁可误打码。反过来，**`intentData` 里的 token、`referrer` 里的凭据不会被脱敏**（打码只在 extras 通道执行）；日志对 shell/Shizuku 可读且长期留存，新增字段时必须自己判断是否要过 `SensitiveKeys`。

## 4. 解析伪代码（可直接照抄实现）

```text
parse(text):
  if text is empty: return []
  for rawLine in text.split('\n'):
      line = rawLine.trim()                     # 前后空白被裁掉，raw 也取裁剪后的值
      if line is empty: continue
      parts = line.split('|', limit = 4)        # limit=4 → parts[3] 含剩余全部内容
      if parts.size < 3: continue               # 2 段/1 段是垃圾
      ts = parts[0].toLongOrNull() ?: continue  # 非数字时间戳整行丢弃
      pkg = parts[1]; cls = parts[2]
      if pkg is empty or cls is empty: continue
      event = HookEvent(ts, pkg, cls)           # kind 默认 CREATED，其余字段 null
      if parts.size == 4: event = applyExtras(event, parts[3])
      emit ParsedHookLine(raw = line, event)    # raw 是去重键
```

`applyExtras(event, field)`（`HookExtras.kt:64-104`）：

```text
for pair in field.split(';'):
    at = pair.indexOf('=')
    if at <= 0: continue                        # 无 '=' 或 '=' 在首位 → 忽略（'=empty' 也忽略）
    key = pair[0..at-1]; raw = pair[at+1..]
    switch key:
      'et' → HookEventKind.fromWire(raw) ?: 保持原值      # 未知 wire 值不报错
      't'  → raw.toIntOrNull() ?: 保持原值
      'a','d','r','c','p' → unescape(raw).ifEmpty { null }  # 空值 = 显式清空为 null
      'x'  → raw.ifEmpty { null }                          # 不再 unescape
      other → 忽略                                          # 前向兼容：新键老读者无害
```

## 5. 兼容策略

| 方向 | 结论 | 依据 |
|---|---|---|
| 旧日志 → 新读者 | **保证**：3 段行解析为 `CREATED` + 全 null | `HookEventCodecTest.kt:137-147` |
| 新日志 → 旧读者（extras 之前） | **不保证**：旧版把「第 2 个竖线之后全部」当类名，第 4 段被吞进 class | `HookExtras.kt:5-13` |
| 第 4 段新键 / 未知 `et` 值 → 当前读者 | 未知键忽略；未知 `et` 回退 `CREATED` | `HookExtras.kt:81-91`、`HookExtrasTest.kt:61-67` |
| 写侧脏数据 | 包名/类名里的竖线与 `\n`/`\r` 被 `sanitize` 成 `_`，行不会碎裂 | `HookEventCodec.kt:128-131`、`HookEventCodecTest.kt:76-87` |
| 半行（写到一半被读） | 丢弃，不影响其它行 | `HookEventCodec.kt:100-109` |
| 重复行 | 读侧按 `raw` 去重（完全相同才合并） | `HookEventReader.kt:145-146` |

## 6. ActivityRecord：UI 侧模型与派生字段

`ActivityRecord`（`ActivityRecord.kt:14-43`）是解析结果到界面的唯一映射，字段与 `HookEvent` 一一对应，另有：

| 成员 | 语义 | 依据 |
|---|---|---|
| `key` | **原始日志行**（不是列表下标）。下标会让新事件到达时全部 key 位移，导致滚动跳动/动画错乱 | `:5-12`、`:15` |
| `toDisplayString()` | `"<pkg> / <简单类名>"` | `:28` |
| `isNewIntent` | `kind == NEW_INTENT`，UI 显示为「新 Intent」标签 | `:31`、`ActivityMonitorScreen.kt:535` |
| `caller` | `launchedFromPackage` 非空则用它，否则回退 `referrer`；两者都空则 null | `:40-42` |

`caller` 的回退顺序是刻意的：API 36+ 的 `launchedFromPackage` 常为 null（身份不共享），`referrer` 反而更可靠（`:33-39`）。映射在 `HookEventReader.toRecords`（`:154-171`），UI 副标题顺序是「新 Intent · ← 调用方 · action 短名」（`ActivityMonitorScreen.kt:534-538`）。

## 7. 加一个新字段：两边要动的代码

1. `HookEventCodec.HookEvent` 加属性（`:23-46`）——它是两侧共享的数据类，加在这里即同时生效。
2. `ActivityHooker.record` 填值（`:104-120`），新采集逻辑放在 `describe*` 系列私有方法里并**自行 `runCatching`**；需要截断就加常量（参照 `:188`、`:191`）。
3. `HookExtras`：加 `KEY_*` 常量（`:31-39`）→ 在 `encode` 里按位置插入 `pairs += …`（`:45-58`，位置决定预算耗尽时的丢弃顺序）→ 在 `apply` 的 `when` 加分支并补 `var`/`copy`（`:64-104`）。**新键必须是短的 ASCII，且不能含 `;=`**。
4. 测试：`HookExtrasTest.everyFieldRoundTrips`（`:38-59`，逐字段往返）与 `HookEventCodecTest.newIntentEventRoundTripsWithEveryExtraColumn`（`:105-127`）都要把新字段加进去，否则契约无人守。
5. `ActivityRecord` 加同名字段（`:14-27`）+ `HookEventReader.toRecords` 补一行映射（`:154-171`）。
6. UI：`ActivityMonitorScreen` 副标题（`:534-538`）或详情；若参与搜索，看 `MonitorFilters.matches`（`MonitorFilters.kt:91-93`）；若要进导出报告，改 `RecordsRepository.formatReport`（`RecordsRepository.kt:35-48`）。

### 事件类型取值（`et`）

| wire | 枚举 | 含义 | 何时写 |
|---|---|---|---|
| （缺省） | `CREATED` | `onCreate` 冷启动 | 默认值，因此不写 `et` 列 |
| `n` | `NEW_INTENT` | `onNewIntent`，实例被复用 | singleTop/singleTask 二次拉起 |
| `r` | `RESUMED` | `onResume`，回到前台 | 新建实例的首次 resume 被抑制，只记后续回到前台 |

未知 wire 值（未来新增的类型被旧版读到）由 `HookEventKind.fromWire` 返回 null，`apply` 保持
`CREATED` 并保留其余字段——**新增类型不会让旧版读崩，也不会丢记录**，由
`HookEventCodecTest.unknownKindFallsBackToCreated` 钉住。

**新增类型的完整改动清单**：`HookEventKind` 加枚举（选一个未被占用的 wire 字符）→
`ActivityHooker` 加 hook → `ActivityRecord.kindLabel` 加显示文案 → `HookEventCodecTest` 加往返用例。

**旧日志可读性**：新字段一律默认为 `null`/`0` 并在 `encode` 里「值为 null 就省略」，则旧行解析出来就是默认值——不要为新字段写「缺省即视为某语义」的推断逻辑，否则历史数据会被赋予错误含义。反之，若删字段，只需删 `encode`/`apply` 两处；旧行里的多余键会被 `apply` 的 `other → 忽略` 分支安全吞掉。
