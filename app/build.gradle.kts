import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Tag builds (v1.2.3) get versionCode 1002003 so each new tag installs over the old one.
// Other builds count as version 0 and are never offered as updates.
val tagVersionCode = System.getenv("TUNELY_VERSION_CODE")?.toIntOrNull()
val tagVersionName = System.getenv("TUNELY_VERSION_NAME")
val shortSha = System.getenv("GITHUB_SHA")?.take(7) ?: "local"

// Xray-core for Android (AndroidLibXrayLite, LGPL-3.0), built by gomobile. It is ~60 MB, so it is
// downloaded once into app/libs instead of being committed. Bump the tag and the hash together.
val xrayLibTag = "v26.11.9"
val xrayLibSha256 = "cdfef146218233a31a8b52c8b1016557730d3b63fc121d4c84cacea50e669155"
val xrayLib = file("libs/libv2ray.aar")

// Keyhan's own libraries (property of Payam Pardaz) and the reader for its licence files. Without
// this folder the app builds and runs as usual, only without Keyhan.
val keyhanDir = file("keyhan")
val hasKeyhan = file("keyhan/jniLibs/arm64-v8a/libcore-api.so").exists()

fun sha256(f: File): String =
    MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

if (!xrayLib.exists() || sha256(xrayLib) != xrayLibSha256) {
    val url = "https://github.com/2dust/AndroidLibXrayLite/releases/download/$xrayLibTag/libv2ray.aar"
    logger.lifecycle("Downloading $url")
    xrayLib.parentFile.mkdirs()
    val tmp = File(xrayLib.path + ".part")
    URI(url).toURL().openStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
    val got = sha256(tmp)
    if (got != xrayLibSha256) {
        tmp.delete()
        throw GradleException("libv2ray.aar checksum mismatch: expected $xrayLibSha256, got $got")
    }
    tmp.renameTo(xrayLib)
}

android {
    namespace = "app.tunely"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.tunely"
        minSdk = 26
        targetSdk = 36
        versionCode = tagVersionCode ?: 1
        versionName = tagVersionName ?: "0.0.0-$shortSha"
        buildConfigField("boolean", "KEYHAN", hasKeyhan.toString())

        ndk {
            // 32-bit x86 is left out: only old emulators use it, and each ABI adds ~30 MB of Xray.
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            ndkBuild {
                // hev-socks5-tunnel registers its natives on app.tunely.vpn.TProxy.
                arguments += listOf(
                    "APP_CFLAGS+=-DPKGNAME=app/tunely/vpn -DCLSNAME=TProxy -O2 -ffile-prefix-map=${rootDir}=.",
                    "APP_SUPPORT_FLEXIBLE_PAGE_SIZES=true",
                )
                targets += listOf("hev-socks5-tunnel", "tunely-netstack")
            }
        }
    }

    externalNativeBuild {
        ndkBuild {
            path = file("src/main/jni/Android.mk")
        }
    }

    // What the Mac app shows as well.
    sourceSets.getByName("main").java.srcDir("shared/java")
    if (hasKeyhan) sourceSets.getByName("main") {
        jniLibs.srcDir(keyhanDir.resolve("jniLibs"))
        java.srcDir(keyhanDir.resolve("java"))
    }

    signingConfigs {
        // A fixed debug key, so test builds from CI update each other instead of conflicting.
        getByName("debug") {
            val ks = file("debug.keystore")
            if (ks.exists()) {
                storeFile = ks
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        create("release") {
            val ks = file("release.keystore")
            if (ks.exists()) {
                storeFile = ks
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (file("release.keystore").exists()) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        // Xray's geoip/geosite files (~27 MB). Not needed until routing rules use them.
        ignoreAssetsPatterns += listOf("!geoip*.dat", "!geosite*.dat")
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/**/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
            )
        }
    }

    // ScreensTest runs the app itself, with its manifest and resources, and leaves pictures of it.
    testOptions.unitTests {
        isIncludeAndroidResources = true
        all {
            it.systemProperty("tunely.screens", layout.buildDirectory.dir("screens").get().asFile.path)
            // Robolectric fetches Android itself while the tests run. Maven Central often refuses GitHub's
            // machines ("429 Too Many Requests"), so it asks Google's copy of it.
            it.systemProperty("robolectric.dependency.repo.id", "google-maven-central")
            it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.icons)
    implementation(libs.androidx.compose.tooling.preview)
    debugImplementation(libs.androidx.compose.tooling)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.work)
    implementation(libs.kotlinx.coroutines.android)
    implementation(files("libs/libv2ray.aar"))

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test)
}
