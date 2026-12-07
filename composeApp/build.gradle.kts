import org.gradle.api.tasks.testing.Test
import org.jetbrains.compose.desktop.application.dsl.AotMode
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.composeHotReload)
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation(project(":core"))
            implementation(project(":vfs-api"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.decompose)
            implementation(libs.decompose.compose)
            implementation(libs.koin.core)
            implementation(libs.koin.compose)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
        jvmMain.dependencies {
            implementation(project(":shared"))
            implementation(project(":vfs-archive"))
            implementation(project(":vfs-local"))
            implementation(project(":vfs-smb"))
            implementation(project(":vfs-webdav"))
            implementation(project(":vfs-s3"))
            implementation(libs.kotlinx.coroutinesSwing)
            implementation(libs.sevenzipjbinding)
            implementation(libs.sevenzipjbinding.all.platforms)
            implementation(libs.jewel.ui)
            implementation(libs.jewel.int.ui.standalone)
            implementation(libs.jewel.int.ui.decorated.window)
            implementation(libs.intellij.platform.icons)
            implementation(libs.jna)
            implementation(libs.jna.platform)
            implementation(libs.zoomimage.compose)
            implementation(libs.slf4j.simple)
            implementation(libs.exposed.core)
            implementation(libs.exposed.jdbc)
            implementation(libs.sqlite.jdbc)
        }
        jvmTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.compose.ui.test.junit4)
        }
    }
}

// 排除 IntelliJ 图标组件传递引入的 kotlinx-coroutines 分叉，统一使用标准 org.jetbrains.kotlinx:kotlinx-coroutines 避免类重叠与 ProGuard 告警。
configurations.configureEach {
    exclude(group = "org.jetbrains.intellij.deps.kotlinx")
}

// zoomimage-core 1.7.0 声明了较旧的 Skiko 传递版本（0.150.1），实际运行时已由 Compose 1.13.0 统一解析为 0.156.1；
// 排除该误报检查同时可避免 Gradle 8.14 在 Windows 上写入 problems-report.html 时的并发冲突。
compose {
    dependencyCompatibility {
        exclude("io.github.panpf.zoomimage")
    }
}

// 生产入口的 UI 验收也会读写设置、会话和缓存；所有测试进程必须使用构建目录内的隔离数据。
tasks.withType<Test>().configureEach {
    val testStateRoot = temporaryDir.resolve("application-state")
    environment("APPDATA", testStateRoot.resolve("appdata").absolutePath)
    environment("LOCALAPPDATA", testStateRoot.resolve("localappdata").absolutePath)
    environment("XDG_CONFIG_HOME", testStateRoot.resolve("config").absolutePath)
    environment("XDG_STATE_HOME", testStateRoot.resolve("state").absolutePath)
    environment("XDG_CACHE_HOME", testStateRoot.resolve("cache").absolutePath)
    // Linux 发布环境通常没有用户桌面配置，布局测试需通过真实 XDG 文件提供有界的标准目录。
    doFirst {
        if (System.getProperty("os.name").lowercase().contains("linux")) {
            val directoryNames = mapOf(
                "DESKTOP" to "Desktop",
                "DOCUMENTS" to "Documents",
                "DOWNLOAD" to "Downloads",
                "PICTURES" to "Pictures",
                "MUSIC" to "Music",
                "VIDEOS" to "Videos",
            )
            val userDirectoryConfig = testStateRoot.resolve("config/user-dirs.dirs")
            userDirectoryConfig.parentFile.mkdirs()
            userDirectoryConfig.writeText(
                directoryNames.entries.joinToString("\n", postfix = "\n") { (key, name) ->
                    val directory = testStateRoot.resolve("standard-directories/$name")
                    directory.mkdirs()
                    "XDG_${key}_DIR=\"${directory.absolutePath}\""
                }
            )
        }
    }
}


val appVersion: String = project.property("app.version") as String
// 支持通过 gradle.properties 或命令行 -Papp.jvm.xmx=2048m 手动配置最大堆内存，默认 768m 兼顾大图预览与低常驻内存。
val appJvmXmx: String = (project.findProperty("app.jvm.xmx") as? String)
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: "768m"

compose.desktop {
    application {
        mainClass = "com.oruke.onyx.MainKt"
        jvmArgs(
            "-Xms32m",
            "-Xmx$appJvmXmx",
            "-Xss512k",
            "-XX:CICompilerCount=2",
            "-XX:ReservedCodeCacheSize=96m",
            "-XX:HeapBaseMinAddress=4g",
            "-XX:+UseShenandoahGC",
            "-XX:+UnlockExperimentalVMOptions",
            "-XX:ShenandoahUncommitDelay=15000",
            "-XX:ShenandoahGuaranteedGCInterval=60000",
            "-XX:+UseStringDeduplication",
        )

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb, TargetFormat.Rpm)
            // Exposed/SQLite 通过反射加载 JDBC（java.sql）；
            // Jewel DecoratedWindow 全屏标题栏（TitleBarMeasurePolicy -> MacUtil -> UnsafeAccessing）依赖 sun.misc.Unsafe（jdk.unsupported）；
            // Ktor、jcifs-ng 与 BouncyCastle 分别在运行期使用 java.management、java.security.jgss 与 java.naming；
            // jlink 静态扫描无法自动补齐这些模块，因此显式纳入打包运行时，防止打包版全屏或协议访问抛出 NoClassDefFoundError。
            modules(
                "java.sql",
                "jdk.unsupported",
                "java.management",
                "java.security.jgss",
                "java.naming",
            )
            packageName = "Onyx"
            packageVersion = appVersion
            // Windows 任务管理器「进程」页签直接展示 PE FileDescription（由 jpackage --description 写入），
            // 因此 Windows 打包固定使用应用名 "Onyx"，避免显示冗长英文描述。
            val isWindowsBuild = providers.systemProperty("os.name")
                .map { name -> name.lowercase().contains("win") }
                .getOrElse(false)
            description = if (isWindowsBuild) "Onyx" else "Professional dual-pane file manager"
            vendor = "oruke"

            windows {
                iconFile.set(project.file("src/jvmMain/resources/onyx.ico"))
                menuGroup = "Onyx"
                shortcut = true
                dirChooser = true
                perUserInstall = true
            }

            linux {
                iconFile.set(project.file("src/commonMain/composeResources/drawable/onyx_logo.png"))
                shortcut = true
            }
        }
        buildTypes.release {
            // 桌面端大量依赖 JNA、7-Zip-JBinding、SQLite JDBC 的 JNI 回调以及 Koin / Exposed / kotlinx.serialization 反射；
            // 关闭 ProGuard 裁剪避免误删 native 反向调用方法，同时保留 Compose 1.13.0 的 AppCDS、JRE 字体裁剪与 Skottie 精简收益。
            proguard {
                isEnabled.set(false)
                configurationFiles.from(project.file("compose-desktop.pro"))
            }
            // Compose Multiplatform 1.13.0 桌面端 AppCDS 构建期预训练归档：
            // 在构建期运行一次隔离训练生成 JRE classes.jsa 与应用 app.jsa 并随安装包分发，
            // 既避免 AppCdsAuto 在首启与 closeToTray 模式下长期触发 DynamicDump 导致冷启动退化，又兼容只读安装目录与 JBR 21。
            aot {
                mode = AotMode.AppCdsPrebuild
            }
        }
    }
}

// 生成 BuildConfig.kt，供运行时读取版本号（兼容 Configuration Cache）
val generateBuildConfig by tasks.registering {
    val outputDir = layout.buildDirectory.dir("generated/buildconfig/com/oruke/onyx")
    val version = appVersion // 在配置阶段捕获值，避免序列化 script 对象
    outputs.dir(outputDir)
    inputs.property("appVersion", version)
    doLast {
        val dir = outputDir.get().asFile
        dir.mkdirs()
        dir.resolve("BuildConfig.kt").writeText(
            buildString {
                appendLine("package com.oruke.onyx")
                appendLine()
                appendLine("object BuildConfig {")
                appendLine("    const val VERSION = \"$version\"")
                appendLine("}")
            }
        )
    }
}

kotlin.sourceSets.named("jvmMain") {
    kotlin.srcDir(generateBuildConfig.map { layout.buildDirectory.dir("generated/buildconfig") })
}

tasks.named("compileKotlinJvm") {
    dependsOn(generateBuildConfig)
}
