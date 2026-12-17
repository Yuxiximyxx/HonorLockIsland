import java.util.zip.ZipFile
plugins {
    alias(libs.plugins.agp.app)
    alias(libs.plugins.composeCompiler)
}
val releaseKeystore = System.getenv("LOCKISLAND_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let { file(it) }
    ?: file("signing/lockisland.jks")
android {
    namespace = "io.github.yuxiximyxx.lockisland"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.yuxiximyxx.lockisland"
        minSdk = 34
        targetSdk = 35
        versionCode = 16
        versionName = "0.6.0"
    }
    signingConfigs {
        create("release") {
            storeFile = releaseKeystore
            storePassword = System.getenv("LOCKISLAND_STORE_PASSWORD") ?: "lockisland2026"
            keyAlias = System.getenv("LOCKISLAND_KEY_ALIAS") ?: "lockisland"
            keyPassword = System.getenv("LOCKISLAND_KEY_PASSWORD") ?: "lockisland2026"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (releaseKeystore.exists()) signingConfigs.getByName("release")
                else signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    dependenciesInfo.includeInApk = false
    java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
    kotlin { jvmToolchain(21) }
    buildFeatures { buildConfig = true; compose = true }
    lint { abortOnError = false; checkReleaseBuilds = false }
    tasks.withType<com.android.build.gradle.internal.tasks.CheckAarMetadataTask>().configureEach { enabled = false }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}"; excludes += "kotlin/**" } }
}
val verifyXposedModule = tasks.register("verifyXposedModule") {
    val apkDirectory = layout.buildDirectory.dir("outputs/apk")
    doLast {
        val dir = apkDirectory.get().asFile
        val apks = if (dir.exists()) dir.walkTopDown().filter { it.isFile && it.extension == "apk" }.toList() else emptyList()
        for (apk in apks) ZipFile(apk).use { zip ->
            check(zip.getEntry("assets/xposed_init") != null) { "缺少 assets/xposed_init" }
        }
    }
}
tasks.matching { it.name.startsWith("assemble") }.configureEach { finalizedBy(verifyXposedModule) }
configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin" && requested.name.startsWith("kotlin-stdlib")) useVersion("2.4.10")
    }
}
dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    compileOnly("de.robv.android.xposed:api:82")
    implementation(platform("androidx.compose:compose-bom:2026.05.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("top.yukonga.miuix.kmp:miuix:0.8.8")
    implementation("top.yukonga.miuix.kmp:miuix-icons:0.8.8")
}
