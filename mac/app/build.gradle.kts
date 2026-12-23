import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipInputStream

// Tunely for the Mac: a window on top of :core. It also runs on Linux, for its tests.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.desktop)
}

val mac = System.getProperty("os.name").startsWith("Mac")

// Xray-core's own program, the version that the Android app has as a library (app/build.gradle.kts).
// Bump the version and the hashes together; Xray publishes them next to each file (.dgst).
val xrayVersion = "v26.11.9"
val xrayZip = if (mac) "Xray-macos-arm64-v8a.zip" else "Xray-linux-64.zip"
val xraySha256 = if (mac) "233f0c66681cd0726f81a6b2b6ed6a5710869e312047b522e46ed53035bebd26" else "b651f7e1d9966ee2c1b1ee1bf8b52c72771824d3065dce96bbc8bcc19ed95f82"
val resourcesDir = layout.buildDirectory.dir("system")

val xray by tasks.registering {
    val out = resourcesDir.map { it.dir(if (mac) "macos-arm64" else "linux-x64") }
    val url = "https://github.com/XTLS/Xray-core/releases/download/$xrayVersion/$xrayZip"
    val sha = xraySha256
    inputs.property("sha256", sha)
    outputs.dir(out)
    doLast {
        val zip = URI(url).toURL().openStream().use { it.readBytes() }
        val got = MessageDigest.getInstance("SHA-256").digest(zip).joinToString("") { "%02x".format(it) }
        if (got != sha) throw GradleException("$url checksum mismatch: expected $sha, got $got")
        ZipInputStream(zip.inputStream()).use { z ->
            generateSequence { z.nextEntry }.filter { it.name == "xray" || it.name == "LICENSE" }.forEach { e ->
                val f = out.get().file(if (e.name == "xray") "xray" else "xray-LICENSE").asFile
                f.outputStream().use { z.copyTo(it) }
                if (e.name == "xray") f.setExecutable(true)
            }
        }
    }
}

sourceSets.main {
    // The Iran lists are the ones in the Android app.
    resources.srcDir("../../app/src/main/assets")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)

    testImplementation(libs.junit)
}

tasks.test {
    dependsOn(xray)
    // The saved data is one for a whole program, so each test class gets its own.
    forkEvery = 1
    systemProperty("tunely.xray", resourcesDir.get().file(if (mac) "macos-arm64/xray" else "linux-x64/xray").asFile.path)
    systemProperty("tunely.screens", layout.buildDirectory.dir("screens").get().asFile.path)
    systemProperty("java.awt.headless", "true")
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

compose.desktop.application {
    mainClass = "app.tunely.mac.MainKt"
    nativeDistributions {
        targetFormats(TargetFormat.Dmg)
        packageName = "Tunely"
        packageVersion = "1.0.0"
        appResourcesRootDir.set(resourcesDir)
        // What the code reaches by name, which the packager can't see: elliptic curves for TLS, and names.
        modules("jdk.crypto.ec", "java.naming", "jdk.unsupported")
        macOS {
            bundleID = "app.tunely.mac"
            iconFile.set(file("icon.icns"))
            minimumSystemVersion = "13.0"
        }
    }
}

tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(xray) }

// The packager drops the permission to run from the files it copies.
tasks.matching { it.name == "createDistributable" }.configureEach {
    val app = layout.buildDirectory.dir("compose/binaries/main/app")
    doLast {
        val programs = app.get().asFile.walk().filter { it.isFile && it.name == "xray" }.toList()
        if (programs.isEmpty()) throw GradleException("Xray is not in the app")
        programs.forEach { it.setExecutable(true, false) }
    }
}
