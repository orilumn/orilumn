import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.tasks.testing.Test
import java.io.File
import java.util.Properties

/**
 * 版本号唯一来源：`gradle.properties` 的 `orilumn.versionName`（app 与 desktopApp 共读）。
 * 见该文件里的说明 —— 三个消费者曾各写一遍字面量，升版漏一处就出半吊子状态。
 */
val appVersionName: String = providers.gradleProperty("orilumn.versionName").get()

/**
 * 签名材料按优先级取两处：
 * 1. 环境变量（CI 从 Secrets 注入，见 `.github/workflows/build-release.yml`）；
 * 2. 仓库根 `keystore/`（已被 `.gitignore` 排除、随项目目录同步到其他开发机）。
 *
 * **debug 与 release 共用这一把钥匙**：装过发布包的设备上可以直接覆盖安装调试包（反之亦然），
 * 不必先卸载（卸载会连书库、阅读进度、分页表一起清掉）。只有两处都没有时才退回本机
 * `~/.android/debug.keystore`，保证新克隆的仓库、无 Secrets 的 CI 仍然能构建。
 */
val localKeystoreFile: File? = rootProject.file("keystore/orilum-release.jks").takeIf { it.isFile }
val localKeystoreCred: File? = rootProject.file("keystore/orilum-release.cred.txt").takeIf { it.isFile }
val hasReleaseSigning: Boolean =
    System.getenv("KEYSTORE_FILE") != null || (localKeystoreFile != null && localKeystoreCred != null)

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "orilumn.reader"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "orilumn.reader"
        minSdk = 24
        targetSdk = 36
        // 0.3.0：自建断行引擎成为生产主路径（`DefaultSideIsUnchangedTest` 钉住），
        // **分页结果与 0.2.2 不兼容** ⇒ minor 而非 patch。
        //
        // 注意：本次改动**不依赖**这个号去作废旧分页表 —— `LAYOUT_VERSION` 已是引擎源码
        // 指纹自动导出（见 common/build.gradle.kts），引擎源码一变旧表自动作废。
        // `versionCode` 在分页缓存这条路上只是「发版时全量作废一次」的兜底（生产额外成本 0），
        // 版本号因此只是**发布标记**，不参与正确性。
        // 0.4.2：字体扫描调度修复（开书不砍在途扫描 + 让位后必能续跑）与字体发现 P0–P2 的发版标记。
        versionCode = 45
        versionName = appVersionName

        // skiko 只发 arm64/x64 .so（无 32 位）：过滤后 32 位设备不再安装，避免运行时缺库崩溃
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    // 签名材料由 GitHub Actions 在运行时从 Secrets 解码注入（不入库）；
    // 本地则读仓库根 `keystore/`（不入库、随项目目录同步），两边用同一把钥匙。
    // 读取环境变量：KEYSTORE_FILE / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD。
    // 两处都没有时 signingConfig 保持为空，debug / release 都回退本机 debug 钥匙以便构建。
    signingConfigs {
        create("release") {
            val envKeystoreFile = System.getenv("KEYSTORE_FILE")
            if (envKeystoreFile != null) {
                storeFile = file(envKeystoreFile)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            } else if (localKeystoreFile != null && localKeystoreCred != null) {
                val cred = Properties().apply { localKeystoreCred.inputStream().use { load(it) } }
                storeFile = localKeystoreFile
                storePassword = cred.getProperty("KEYSTORE_PASSWORD")
                keyAlias = cred.getProperty("KEY_ALIAS")
                keyPassword = cred.getProperty("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // 与 release 同一把钥匙（见文件头注释）：装过发布包的设备能直接覆盖装调试包。
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // CI 注入密钥或本地 keystore/ 就绪时用真实 release 签名；否则回退 debug 签名，避免构建失败。
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            // Robolectric 需要打包 Android 资源/清单以运行真实 android.text.* 实现
            isIncludeAndroidResources = true
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    // Z1/Z2: 阅读器样式单源在 common 的 KMP commonMain/resources（common/androidTarget 的
    // java resources 不会自动进 Android 消费方 classpath），这里把 app 资源目录直接指向
    // common 单源，使运行时与 Robolectric 单测都能从 classloader 读到 css/*。仍是单源——
    // 文件只存在于 common，app 不再有副本。
    sourceSets["main"].resources.srcDir("../common/src/commonMain/resources")

    // Release 变体产物统一命名为 orilumn-<version>-<buildType>.apk（AGP 9 已删旧 applicationVariants API，
    // 改由 Gradle base.archivesName 控制；CI 用 orilumn-*.apk 通配，供本地构建、artifact、Release 附件三处一致使用）。
    //
    // 版本号从 `appVersionName` 取，**不再写字面量** —— 写死过一次，代价是 `versionName`
    // 升到 0.3.0 而这里还在 0.2.2，产出「包内容新号、文件名旧号」的半吊子 APK 且无人报错。
    base {
        archivesName.set("orilumn-$appVersionName")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// skiko-android .so 打包管线：runtime jar（根目录即 .so）解压到 build/generated/skikoJniLibs/<abi>/，
// 注册为 main.jniLibs 源并挂到 merge*JniLibFolders 之前。文件名保持 libskiko-android-<arch>.so
// 原样（skiko Library.load 按此名 dlopen，不改名）。
val skikoNativeArm64 by configurations.creating
val skikoNativeX64 by configurations.creating
val skikoJniDir = layout.buildDirectory.dir("generated/skikoJniLibs")
val unzipSkikoArm64 = tasks.register<Copy>("unzipSkikoArm64") {
    from(skikoNativeArm64.map { zipTree(it) })
    into(skikoJniDir.map { it.dir("arm64-v8a") })
    include("*.so")
}
val unzipSkikoX64 = tasks.register<Copy>("unzipSkikoX64") {
    from(skikoNativeX64.map { zipTree(it) })
    into(skikoJniDir.map { it.dir("x86_64") })
    include("*.so")
}
android.sourceSets["main"].jniLibs.srcDir("$buildDir/generated/skikoJniLibs")
tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("JniLibFolders")) {
        dependsOn(unzipSkikoArm64, unzipSkikoX64)
    }
}

dependencies {
    // KMP 共享逻辑库（纯逻辑，无平台依赖）
    implementation(project(":common"))
    // SkParagraph 排版实现（G 阶段，双引擎开关用；Skia 原生库随 APK 打包）
    implementation(project(":engine-skia"))
    // CMP 共享 UI（H 阶段；S31 起书架经 shared-ui App() 承载，本壳只做薄宿主）
    implementation(project(":shared-ui"))
    // FileKit（mpfilepicker）：壳适配层消费 PlatformFile.readBytes()（shared-ui 经 implementation 声明，
    // 本壳需显式依赖以见其 API）；okio：S30 AppRoot.init(filesDir) 路径注入。
    implementation(libs.mpfilepicker)
    implementation(libs.okio)

    // AndroidX 基础
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.fragment.ktx)

    // Jetpack Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // SQLDelight Android 驱动（阶段 J 数据层；schema/查询在 :common；S34b 起 Room 已整体移除）
    implementation(libs.sqldelight.android.driver)

    // skiko-android .so：AAR 不含 .so（只含 classes.jar），随 runtime jar 分发，
    // 下面 unzipSkiko* 解压进 build 产物 jniLibs 随 APK 打包（不进 git）
    skikoNativeArm64(libs.skiko.android.runtime.arm64)
    skikoNativeX64(libs.skiko.android.runtime.x64)

    // WebView 资源走 https 虚拟域，满足 ES Module / fetch
    implementation(libs.androidx.webkit)

    // 单元测试
    testImplementation(libs.junit)
    // Skia 单测要加载 native：新编号 skiko 主 jar 不再内嵌 dylib（旧 0.9.2 是胖包），
    // engine-skia 只在自己 jvmMain 放了 macOS runtime，:app 单测需显式补（CI/其他 OS 换对应平台件）
    testRuntimeOnly(libs.skiko.awt.runtime.macos)
    // Robolectric：在 JVM 上跑真实 android.text.StaticLayout，验证段间距/行距是否泄漏到段内每行。
    testImplementation(libs.robolectric)
    // kotlinx-coroutines-test：P6 JumpGate 探针的虚拟时钟调度（TestScheduler/StandardTestDispatcher）。
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("androidx.test:core:1.6.1")
}
// WholeBookCancellationProbeTest 间歇性超时（同 JVM 负载敏感：单跑 <1s，全量偶发撞 60s 包络；
// D3a 同代码连跑已证 flaky，非回归，根因挂起追查）。默认门禁排除它，隔离跑另起独立 JVM
//（-PwithQuarantine），门禁不再掷硬币。口径见 docs/调度整改方案.md D3a。
tasks.withType<Test>().configureEach {
    if (name.startsWith("testDebug") && !project.hasProperty("withQuarantine")) {
        filter {
            excludeTestsMatching("orilumn.reader.engine.WholeBookCancellationProbeTest")
        }
    }
}
