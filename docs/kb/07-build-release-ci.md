# 07 构建、版本号、签名与发布

> 仅读文件、不跑构建（仓库约定：禁止直接 gradle 编译，默认交给 Android Studio，见 测试列表.md:7）。

## 一、工程拓扑

| 文件 | 职责 / 改动牵连 |
|------|----------------|
| build.gradle.kts:2-5 | 两个 plugin alias + `apply false`；加插件须同步 libs.versions.toml:41-43 |
| settings.gradle.kts:14-23 | `FAIL_ON_PROJECT_REPOS`：模块内再写 `repositories{}` 直接失败（依赖只能写 app/build.gradle.kts:58-77） |
| gradle.properties:9,17,19 | `configuration-cache=true` 等；配置缓存 → 读输入必须 `providers.*` |
| gradle-wrapper.properties:4 / gradle-daemon-jvm.properties:12 | Gradle **9.4.1**；daemon 要 `toolchainVersion=21`，与 CI 的 JDK 17 冲突（§8） |

## 二、gradle/libs.versions.toml 全量

| 条目 | 版本 | 约束（行号） |
|------|------|------------|
| agp `com.android.application` / kotlin `kotlin.plugin.compose` | 9.2.1 / 2.2.10 | :2,:42 / :7,:43；**未声明 `kotlin.android`**，Kotlin 编译由 AGP 9 内建（app/build.gradle.kts:43-44） |
| compose-bom / core-ktx / activity-compose | 2026.02.01 / 1.19.0 / 1.13.0 | :8 / :3 / :6；compose 条目均无版本号，跟随 BOM |
| lifecycle-runtime-ktx、viewmodel-compose、runtime-compose | 2.11.0 | :5,:17-20，三者须同版本 |
| `io.github.libxposed:api` / `:service` | 102.0.0 | :9,:34（`compileOnly`，app:70，**不进 APK**）/ :10,:35（`implementation`，提供 `XposedProvider`） |
| `dev.rikka.shizuku:api` / `:provider` | 12.2.0 | :11,:36-37 |
| junit | 4.13.2 | :12,:39，唯一测试依赖 |
| material-icons-core | 跟随 BOM | :29-32：material3 不传递 icons，`-extended` 弃用且 +20MB，只用 Clear/Search |

铁律：libxposed api 与 service **必须同版本**（编译期签名 vs 运行期 provider，错版在 hook 加载阶段炸），BOM 与 lifecycle 三件套一起动。

## 三、app/build.gradle.kts

| 行 | 内容 / 说明 |
|----|------------|
| :15, :23-25 | `namespace` 与 `applicationId` 同为 `com.activity.manager`；`minSdk=34`、`targetSdk=36`（Android 14/16） |
| :16-20 | `compileSdk { version = release(37) { minorApiLevel = 0 } }`，AGP 9 新 DSL，需 `platforms;android-37` |
| :26-41 | versionCode/Name 取自属性；release 开 minify+shrinkResources+两份 proguard |
| :42-47 | `source/targetCompatibility = 17`；:43-44 注释：AGP 9 由此推导 Kotlin jvmTarget，**只改这一处** |
| :48-55 | `packaging.resources.merges += "META-INF/xposed/*"`（不加则 `module.prop`/`java_init.list` 不进 APK，LSPosed 认不出模块）；`buildFeatures.compose = true`，未开 `buildConfig` → 不可引用 `BuildConfig` |
| :58-77 | 依赖块；**无 `signingConfig`**（全仓 grep 为空）→ 本地 `assembleRelease` 是 unsigned |

### 版本号注入

```kotlin
// app/build.gradle.kts:11-12
val appVersionCode: Int = providers.gradleProperty("appVersionCode").orNull?.toIntOrNull() ?: 1
val appVersionName: String = providers.gradleProperty("appVersionName").orNull ?: "1.0"
```

- 用 `providers.gradleProperty` 而非 `findProperty`：配置缓存下后者不算任务输入，`-P` 变了也不重跑配置（:9-10）。
- `toIntOrNull()` 使 `-PappVersionCode=abc` **静默退回 1**，只表现为"版本号又变回 1"。
- 默认 `1.0 (1)` 是本地唯一预期（测试列表.md:48）。历史事故：versionName 写死 + CI `sed` 改源码，格式一变即静默失效（:6-10、开发经验总结.md:330-339）。

## 四、AndroidManifest.xml

| 行 | 声明 / 要点 |
|----|------------|
| :5-10 | `WRITE_EXTERNAL_STORAGE`(max28)、`READ_EXTERNAL_STORAGE`(max32)、`POST_NOTIFICATIONS` |
| :22-66 | `<queries>` 41 个包，**故意不申请 `QUERY_ALL_PACKAGES`**（:13-17）：表外包照常被 hook/可禁用，只降级为包名+首字母；整段换成 `QUERY_ALL_PACKAGES` 即全量覆盖，Kotlin 零改动（AppInfoResolver.kt:16-21） |
| :90-102 | `XposedProvider`（`authorities=${applicationId}.XposedService`，`exported=true`）、`ShizukuProvider`（`INTERACT_ACROSS_USERS_FULL`，`multiprocess=false`，与 App.kt 的 `Sui.init` 联动） |

系统包中文名放 `DangerousPackages`（DangerousPackages.kt:124），不要塞 `<queries>`。

## 五、proguard-rules.pro

```proguard
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule { public <init>(); }  # :3-5
-adaptresourcefilecontents META-INF/xposed/java_init.list   # :8
-keep class io.github.libxposed.api.** { *; }   # :11
-keep class io.github.libxposed.service.** { *; }  # :12
-dontwarn io.github.libxposed.annotation.**     # :13
```

- 第 1 条按**结构**匹配（不写类名），入口类改名也不失配；`public <init>();` 保住反射用的无参构造。
- `allowobfuscation` 允许改类名，故 `java_init.list`（仅一行 `com.activity.manager.ActivityHooker`）必须靠 `-adaptresourcefilecontents` 同步改写；删掉 → 框架按旧名找不到入口，hook **静默失效**。
- api 是 compileOnly、service 是 implementation（app:70-71），两者都 keep。已验证：`dexdump` 见类名变 `Lj1;` 仍继承 `XposedModule`（开发经验总结.md:220）。

## 六、cert/my.jks 与 .gitignore 顺序

已入库（`git ls-files cert` → `cert/my.jks`，2612 B）；PKCS12、别名 `key0`、store 与 key 同口令 `123456`（keytool 实测；README.md:91-95）。公开是**有意**的：自签名、非分发凭证，CI 无需签名 Secret（README.md:97-99；release.yml:167-170）。但必须固定——只允许同签名覆盖安装，换密钥=老用户卸载丢数据。


```
*.jks           # .gitignore:23
*.keystore      # :24
!cert/my.jks    # :25 ← 必须在后；写反则取反完全失效
```
排查：`git check-ignore -v cert/my.jks` 应无输出、退出码 1；命中 `*.jks` 即顺序反了（开发经验总结.md:209-213）。

## 七、.github/workflows/release.yml

手动 `workflow_dispatch`（:20-26，输入 `note`），权限 `contents: write`（:28-29）。

| # | 步骤(行) | 产物 | 失败点 |
|---|----------|------|--------|
| 1 | Checkout `fetch-depth: 0` (:38-41) → 算版本 (:44-79) | 全量 tag；`version`/`versionCode` | depth=1 读不到 tag（→1.0.0）；tag 非 `X.Y.Z` → exit 1（:57-62） |
| 2 | JDK 17 (:82-86) + Verify SDK (:91-116) | 写 `$GITHUB_ENV`，尽力装 `platforms;android-37`+`build-tools;37.0.0` | SDK 目录不存在 → exit 1；sdkmanager 缺失只 `::warning`（:110） |
| 3 | Aliyun 镜像 init 脚本 (:125-165) + Verify keystore (:171-180) | `init-ci.gradle` | keystore 缺失/口令错 → exit 1 |
| 4 | `assembleRelease` (:188-194) → zipalign/apksigner (:197-247) → `gh release create` (:250-273) | `app-release-signed.apk` + Release | 找不到 APK → exit 1；同名 tag 已存在则失败（无 `--clobber`） |

```bash
LATEST_TAG=$(git tag --sort=-version:refname | head -n1)   # :47
TAG="${LATEST_TAG#v}"; IFS='.' read -r MAJOR MINOR PATCH <<< "$TAG"  # :54-55
PATCH=$((PATCH + 1)); [ "$PATCH" -ge 10 ] && { PATCH=0; MINOR=$((MINOR + 1)); }  # :64-69
VERSION_CODE=$((MAJOR * 10000 + MINOR * 100 + PATCH))     # :75
```

① 进位是十进制（0.0.9 → 0.1.0），不是 semver 的 0.0.10；② `gh release create` 建**不带 v** 的 tag（:269），只有标题带 `v`（:263-266）；③ MINOR/PATCH >99 时 versionCode 公式串味。

**不用 android-actions/setup-android**：:88-90 写明它曾在第 5 步 "Setup Android SDK" 直接失败、后续全 skipped、16 秒结束。改为校验 runner 自带 SDK（`ANDROID_HOME`→`ANDROID_SDK_ROOT`→`/usr/local/lib/android/sdk`），仅在存在 `sdkmanager` 时补装（:102-111）。

```bash
BUILD_TOOLS=$(ls -1d "$SDK"/build-tools/* | sort -V | tail -n1)   # :208 取最高版本
"${BUILD_TOOLS}/zipalign" -p -v 4 "$UNSIGNED_APK" "$ALIGNED_APK"   # :227
"$APKSIGNER" sign --ks cert/my.jks --ks-pass "pass:$PW" --ks-key-alias key0 \
  --key-pass "pass:$PW" --out "$SIGNED_APK" "$ALIGNED_APK"        # :233-239
"$APKSIGNER" verify --print-certs "$SIGNED_APK" | head -n 5 || exit 1  # :242-245
```

- **坑 1 产物位置不定**：用 `find app -name 'app-release*.apk' ! -name '*-aligned.apk' ! -name '*-signed.apk'` 而非写死路径——AGP 9 有时出到 `app/release/`、有时 `app/build/outputs/apk/release/`（:212-215）。
- **坑 2 verify 退出码被管道吃掉**：`verify … | head -5 || exit 1` 的 `$?` 是 `head` 的，脚本没 `set -o pipefail`，**坏签名会照常发版**；要真正把关须 `verify … > f || exit 1` 再打印。

## 八、三个必答

### ① 命令

```bash
./gradlew assembleDebug        # Android Studio 亦可；仓库约定禁止直接 gradle 编译
./gradlew :app:testDebugUnitTest --console=plain
./gradlew -PappVersionCode=10004 -PappVersionName=1.0.4 assembleDebug   # 验证注入
aapt dump badging app/build/outputs/apk/debug/app-debug.apk | head -1
./gradlew assembleRelease      # unsigned；补齐需 zipalign+apksigner（§7）
# 发布：GitHub → Actions → "Release Build" → Run workflow（可填 note）
```

### ② 改动清单

| 目标 | 必改 | 不必改 |
|------|------|--------|
| 版本号 | 本地默认 1.0/1；CI 由 tag 推导（release.yml:44-79）；临时用 `-P` | app:11-12 默认值（改它即绕过 CI 唯一来源） |
| 包名 | app:15 namespace + :23 applicationId；`com/activity/manager/` 整体重命名；README.md:127-138 | AndroidManifest（`${applicationId}`）、module.prop（无包名） |
| compileSdk / Java | app:16-20 + release.yml:106 的 sdkmanager 目标 + `local.properties`；Java 只改 app:45-46 | targetSdk/minSdk（:24-25 独立）；不需 kotlinOptions |
| 签名密钥 | cert/my.jks、.gitignore:25、release.yml:200-201 口令/别名、README.md:91-95 | 代价：老用户须卸载 |

### ③ 其余坑

- **daemon JVM**：`gradle-daemon-jvm.properties:12` 要 21、CI 只装 17（release.yml:82-86）；Gradle 按 :2-11 的 foojay URL 现取 21，网络一收紧就卡在 daemon 启动前。
- **shrinkResources**："按字符串取资源"可能被裁；`DangerousPackages` 写成 Kotlin 数据而非 asset，正是怕被裁后**静默失去保护**（DangerousPackages.kt:33-40）。

## 本机构建（实测）

`local.properties` **不在仓库里**（已 gitignore），本机需要自己写一行：

```properties
sdk.dir=A:\\AndroidSDK
```

- SDK 装在 `A:\AndroidSDK`，其中 `platforms` 里有 `android-37.0`/`android-37.1`，满足
  `compileSdk { release(37) }`。
- Gradle wrapper 需要 **JVM 21**（`gradle/gradle-daemon-jvm.properties: toolchainVersion=21`），
  而本机 `JAVA_HOME` 默认是 17，所以要显式覆盖：
  ```powershell
  $env:JAVA_HOME='A:\jdk-21.0.12.1+1'
  .\gradlew.bat :app:testDebugUnitTest --console=plain
  ```
- 首次运行 wrapper 会去 `services.gradle.org` 下载 9.4.1（约 138 MB）。国内直连会 10 秒超时，
  需要走代理：`Invoke-WebRequest -Proxy http://127.0.0.1:10808` 下到
  `%USERPROFILE%\.gradle\wrapper\dists\gradle-9.4.1-bin\<hash>\gradle-9.4.1-bin.zip` 后即可离线。

交叉主题：hook 入口与生命周期见 04；测试执行见 08-tests.md。
