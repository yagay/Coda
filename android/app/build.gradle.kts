plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

abstract class GeneratePluginPreload : DefaultTask() {
    @get:InputFile
    abstract val swiftSource: RegularFileProperty

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun generate() {
        val swift = swiftSource.get().asFile.readText().replace("\r\n", "\n")
        val start = "static let script = #\"\"\"\n"
        val end = "\n\"\"\"#"
        check(start in swift && end in swift)
        assets.file("coda-plugin-preload.js").get().asFile.apply {
            parentFile.mkdirs()
            writeText(swift.substringAfter(start).substringBefore(end))
        }
    }
}

val generatePluginPreload by tasks.registering(GeneratePluginPreload::class) {
    swiftSource.set(rootProject.layout.projectDirectory.file("../Sources/Coda/Core/Plugins/PluginHostPreload.swift"))
    assets.set(layout.buildDirectory.dir("generated/codaPluginPreload"))
}

androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(generatePluginPreload, GeneratePluginPreload::assets)
}
android {
    namespace = "com.yagay.ycoda"
    ndkVersion = "27.2.12479018"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    compileSdk {
        version = release(37) { minorApiLevel = 0 }
    }
    defaultConfig {
        applicationId = "com.yagay.ycoda"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        externalNativeBuild {
            cmake { arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON" }
        }
    }
    buildFeatures { compose = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.media3:media3-exoplayer:1.6.1")
    implementation("androidx.media3:media3-session:1.6.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.84")
    implementation("com.google.zxing:core:3.5.4")
    implementation("androidx.webkit:webkit:1.15.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
