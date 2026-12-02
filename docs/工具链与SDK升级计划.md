# 工具链与 SDK 升级计划（Kotlin 2.4.21 / CMP 1.12.2 列车）

> 目的：为「自有文件资源管理器」准备底座——FileKit 0.17.1 需要 Kotlin 2.4.21 / CMP 1.12.2，
> 同时把 Gradle、AGP、Skiko、compileSdk 一次对齐，避免半吊子版本组合。
> 本文只描述**升级与验证**，不实现文件管理器 UI；UI 留到升级成功后再做。

## 0. 现状与目标

| 项 | 当前 | 目标 | 性质 |
| --- | --- | --- | --- |
| Kotlin / compose compiler | 2.4.10 | 2.4.21 | 编译工具 |
| Compose Multiplatform | 1.11.1 | 1.12.2 | UI 底座 |
| AGP | 9.0.1 | 9.4.1 | 构建工具 |
| Gradle wrapper | 9.1.0 | 9.8.2 | 构建工具 |
| FileKit (`filekit-dialogs-compose`) | 0.15.0 | 0.17.1 | 文件 API 底座 |
| Skiko / Skia | 0.144.6（手写 pin，m144） | 0.150.2（CMP 1.12.2 同列车，m150） | 排版/绘制引擎 |
| Android compileSdk | 36 | 37 | **仅构建要求** |
| Android targetSdk / minSdk | 36 / 24 | 36 / 24 | 不变 |
| Android build-tools | 36.0.0 | 36.0.0 | 不变 |
| Android 构建 JDK | 17 | 17 | 不变 |
| 桌面打包 JDK | JBR 21 | JBR 21 | 不变 |

Skiko 版本不是独立选择：CMP 1.12.2 的依赖声明里带的就是 `org.jetbrains.skiko:skiko:0.150.2`；
版本目录里的 `skiko` 别名只保留一个**与 CMP 对齐**的显式值，避免各模块各自解析出不同 Skia。

## 1. 平台要求变化结论

**设备/系统最低要求不变；只有 Android 的编译门槛变了。**

| 平台 | 最低要求 | 是否变化 | 说明 |
| --- | --- | --- | --- |
| Android 设备 | Android 7.0 / API 24 | 不变 | 来自 Skiko AAR 的 `minSdkVersion="24"`，不是 3D 动画；CMP 官方最低 API 21，项目更严 |
| Android 编译 | compileSdk 37 | **变** | AGP 9.4 支持的最高 API 是 37；CMP 1.12 / Jetpack 1.12 制品按 37 编译 |
| macOS | macOS 13 arm64；JVM x64 继续出包 | 不变 | 桌面是 JVM 应用，不使用 Kotlin/Native 的 `macosX64` target |
| Linux | Ubuntu 20.04 x86-64 / arm64 | 不变 | 本项目仍只发布 x64 的 deb / rpm / AppImage / pkg.tar.zst |
| Windows | Windows 10 x86-64 / arm64 | 不变 | MSI 产物不变 |
| 运行时位宽 | 仅 64 位 | 不变 | Android ABI 仍只有 arm64-v8a / x86_64 |

3D 卷曲现行实现走 Compose 公共画布（`Vertices` / `ImageShader` / `drawVertices`），
**没有 Android API 版本门槛**；早期 AGSL `RuntimeShader` 的 API 33 方案已废弃。

## 2. 主要风险

1. **Skia 144 → 150**：`Image.encodeToData` 的二进制签名由 `(format, int)` 变为 `(format, int, int)`，
   Kotlin 两参调用因默认参数仍可编译，但混用旧增量产物会 `NoSuchMethodError` ⇒ 必须 clean 重建。
2. **3D 卷曲像素基线**：Skia 升级可能改变抗锯齿/渐变/顶点着色结果，curl 相关像素测试可能需重设基线；
   先跑测试，不预先改基线。
3. **分页磁盘表失效口径**：`LAYOUT_VERSION` 目前只指纹引擎源码，不含依赖版本。Skia 换引擎后旧表可能
   被误判有效 ⇒ 本轮把依赖版本纳入指纹，确保升级后旧表一次性作废。
4. **SDK 37 环境**：本机 SDK 包名为 `platforms;android-37.0`（目录 `platforms/android-37.0`）；
   CI 当前无显式 SDK 安装步骤，需补上。
5. **FileKit API**：0.17.1 的 `PlatformFile` / `dialogs.FileKitType` / `rememberFilePickerLauncher`
   包路径与 0.15 基本一致，但需编译验证；compose launcher 不需要 `FileKit.init`。

## 3. 分步骤实施与提交边界

每一步完成后构建/测试，再单独提交；提交信息以 `chore/toolchain:` 开头。

### 步骤 0：计划文档（本步）

- 新增本文；CHANGELOG 记一句。
- 验证：文档可读，无代码改动。

### 步骤 1：版本列车

- 改 `gradle/libs.versions.toml`：Kotlin / CMP / AGP / FileKit / Skiko 版本。
- 改 `gradle/wrapper/gradle-wrapper.properties`：Gradle 9.8.2。
- 改 `app`、`common`、`shared-ui`、`engine-skia` 的 `compileSdk = 37`；
  `gradle.properties` 的 `android.suppressUnsupportedCompileSdk` 同步为 37。
- 验证：`./gradlew help`。

### 步骤 2：CI 与本地 SDK 说明

- `.github/workflows/build-release.yml` Android job 增加 SDK37 安装步骤，显式安装
  `platforms;android-37.0`（API 37 起包名带小版本号）。
- 验证：工作流语法可读；本地 `sdkmanager` 已安装 Platform 37。

### 步骤 3：分页缓存指纹纳入依赖版本

- 根 `build.gradle.kts` 的 `generateLayoutGeometryStamp` 加入稳定的依赖版本串
  （Kotlin / CMP / AGP / Gradle / Skiko / FileKit / Compose BOM），并更新生成物说明。
- 验证：`./gradlew :generateLayoutGeometryStamp`，确认指纹变化。

### 步骤 4：源码与 ABI 兼容

- clean 全量编译，修 Skiko 字体回退 API / FileKit API / K2 严格性带来的编译错误（如有）。
- 不预先改像素基线；先跑测试看实际差异。
- 已对照升级前基线提交：`CurlGeometryTest` 的 5 条左半边倾斜断言在基线同样是失败的，属存量问题；
  本轮工具链升级不修改卷曲几何行为，也不改这些断言。

### 步骤 5：全量验证与收口

- 依次跑：
  - `./gradlew clean`
  - `./gradlew :common:jvmTest :shared-ui:jvmTest :engine-skia:jvmTest :desktopApp:test :app:testDebugUnitTest`
  - `./gradlew :app:assembleDebug`
  - `./gradlew :desktopApp:createDistributable`（本机 OS 对应格式）
- 3D 卷曲像素测试单独复核；确有渲染差异时重设基线，并在 CHANGELOG 说明。
- 发版前按 AGENTS 规则 bump `versionCode` / `orilumn.versionName` / README 下载链接；本轮升级不 bump 版本。

**本轮结果**：`clean` 后全量编译、Android APK 与桌面可分发目录均产出成功；
除步骤 4 记录的 5 条存量卷曲断言外，其余测试通过（含 3D 卷曲渲染测试）。
并行跑多模块测试时桌面表格测试出现过一次偶发失败，单独重跑与再次全量均通过，未改测试或业务代码。
本机 Gradle 默认使用 Android Studio 自带的 JBR，里面没有 `jpackage`，
桌面打包改用本机带该工具的 JDK 验证；项目的 JVM 目标仍是 17，CI 桌面产物仍用 JBR 21。

## 4. 回滚

每步独立提交，回滚按提交粒度执行：
- 版本列车回退到 Kotlin 2.4.10 / CMP 1.11.1 / AGP 9.0.1 / Gradle 9.1.0 / FileKit 0.15.0 / Skiko 0.144.6；
- compileSdk 回 36；指纹改动可单独回退；
- 已生成的旧分页表由 `LAYOUT_VERSION` 变化自动作废，无需手工清理。
