import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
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

// A release has the number of the Android app's. Others are named after the workflow's run, so that
// two downloads can be told apart; 0 is a build by hand.
val release = System.getenv("TUNELY_VERSION").orEmpty()
val testBuild = System.getenv("TUNELY_BUILD") ?: "0"
val appVersion = release.ifEmpty { "test-$testBuild" }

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

// jni/netstack, which gives the VPN protocols that carry packets a proxy. The Android app has it too.
// It needs a C compiler and lwIP, from a submodule. Without them the app is built without those protocols.
val netstackLib = if (mac) "libtunely-netstack.dylib" else "libtunely-netstack.so"
val netstack by tasks.registering {
    val sources = file("../../app/src/main/jni/netstack")
    val lwip = file("../../app/src/main/jni/hev-socks5-tunnel/third-part/lwip/src/core/tcp.c")
    val out = resourcesDir.map { it.file((if (mac) "macos-arm64/" else "linux-x64/") + netstackLib) }
    val java = System.getProperty("java.home")
    // Where it has to work, a build without it is a failed one.
    val required = System.getenv("TUNELY_NETSTACK") != null
    inputs.dir(sources)
    inputs.files(lwip)
    outputs.files(out)
    outputs.upToDateWhen { out.get().asFile.exists() }
    doLast {
        val said = if (!lwip.exists()) "app/src/main/jni/hev-socks5-tunnel is empty. Get it with: git submodule update --init --recursive"
        else {
            val p = ProcessBuilder("/bin/bash", "$sources/build.sh", out.get().asFile.path).redirectErrorStream(true).apply { environment()["JAVA_HOME"] = java }.start()
            val text = p.inputStream.readBytes().decodeToString()
            if (p.waitFor() == 0) return@doLast
            text
        }
        if (required) throw GradleException(said)
        logger.warn("Building without OpenVPN, WireGuard, AnyConnect, IKEv2, L2TP and SSTP. $said")
    }
}

sourceSets.main {
    // The Iran lists are the ones in the Android app.
    resources.srcDir("../../app/src/main/assets")
    // So is what reads Keyhan's licence files.
    kotlin.srcDir("../../app/keyhan/java")
    // And the icons.
    kotlin.srcDir("../../app/shared/java")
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

// For the icons of apps (AppIcons.kt).
val macIcons = "--add-opens=java.desktop/sun.lwawt.macosx=ALL-UNNAMED"

tasks.test {
    if (mac) jvmArgs(macIcons)
    dependsOn(xray, netstack)
    // The saved data is one for a whole program, so each test class gets its own.
    forkEvery = 1
    systemProperty("tunely.xray", resourcesDir.get().file(if (mac) "macos-arm64/xray" else "linux-x64/xray").asFile.path)
    systemProperty("tunely.netstack", resourcesDir.get().file((if (mac) "macos-arm64/" else "linux-x64/") + netstackLib).asFile.path)
    systemProperty("tunely.screens", layout.buildDirectory.dir("screens").get().asFile.path)
    systemProperty("java.awt.headless", "true")
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        // The test of the VPN tells what it saw when it fails.
        showStandardStreams = System.getenv("TUNELY_VPN_TEST") != null
    }
}

compose.desktop.application {
    mainClass = "app.tunely.mac.MainKt"
    jvmArgs("-Dtunely.version=$appVersion", macIcons)
    nativeDistributions {
        packageName = "Tunely"
        // The packager refuses 0.x for a Mac. The real one is put in below.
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

// Keyhan's part, if mac/keyhan was built into mac/keyhan/out: the command, and the small Linux.
val keyhanOut = file("../keyhan/out")
val keyhan by tasks.registering(Sync::class) {
    from(keyhanOut) { include("keyhan-mac", "linux/**") }
    into(resourcesDir.map { it.dir("macos-arm64/keyhan") })
}

tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(xray, keyhan, netstack) }

// The packager drops the permission to run from the files it copies.
tasks.matching { it.name == "createDistributable" }.configureEach {
    val app = layout.buildDirectory.dir("compose/binaries/main/app/Tunely.app")
    val entitlements = file("../keyhan/host/keyhan-mac.entitlements")
    val netstackName = netstackLib
    // macOS takes numbers only.
    val number = release.ifEmpty { "0.0.$testBuild" }
    inputs.property("number", number)
    doLast {
        fun tell(vararg command: String) {
            val p = ProcessBuilder(*command).redirectErrorStream(true).start()
            val said = p.inputStream.readBytes().decodeToString()
            if (p.waitFor() != 0) throw GradleException("${command[0]}: $said")
        }
        fun codesign(vararg args: String) = tell("/usr/bin/codesign", "--force", "--sign", "-", *args)
        for (key in listOf("CFBundleShortVersionString", "CFBundleVersion")) {
            tell("/usr/bin/plutil", "-replace", key, "-string", number, "${app.get().asFile}/Contents/Info.plist")
        }
        // All traffic passes through it, also while its window is closed and macOS would let it nap.
        tell("/usr/bin/plutil", "-replace", "LSAppNapIsDisabled", "-bool", "YES", "${app.get().asFile}/Contents/Info.plist")
        val programs = app.get().asFile.walk().filter { it.isFile && it.name in listOf("xray", "keyhan-mac", netstackName) }.toList()
        if (programs.none { it.name == "xray" }) throw GradleException("Xray is not in the app")
        programs.forEach { it.setExecutable(true, false) }
        // The packager also signs them again, without what lets Keyhan's start its small Linux.
        programs.filter { it.name == "keyhan-mac" }.forEach {
            codesign("--entitlements", entitlements.path, it.path)
        }
        codesign("--preserve-metadata=entitlements,flags,runtime", app.get().asFile.path)
    }
}

// Not the packager's own dmg: for that it signs every program again, and Keyhan's loses its permission.
val dmg by tasks.registering {
    dependsOn("createDistributable")
    val app = layout.buildDirectory.dir("compose/binaries/main/app/Tunely.app")
    val image = layout.buildDirectory.file(if (release.isEmpty()) "dmg/Tunely-$appVersion.dmg" else "dmg/tunely-v$release-mac.dmg")
    val parts = temporaryDir.toPath()
    inputs.dir(app)
    outputs.file(image)
    doLast {
        fun tell(vararg command: String): String? {
            val p = ProcessBuilder(*command).redirectErrorStream(true).start()
            val said = p.inputStream.readBytes().decodeToString()
            return if (p.waitFor() == 0) null else said
        }
        val content = Files.createTempDirectory(parts, "dmg")
        tell("/usr/bin/ditto", app.get().asFile.path, "$content/Tunely.app")?.let { throw GradleException("ditto: $it") }
        Files.createSymbolicLink(content.resolve("Applications"), Path.of("/Applications"))
        val make = arrayOf("/usr/bin/hdiutil", "create", "-ov", "-volname", "Tunely", "-srcfolder", "$content", "-format", "UDZO", image.get().asFile.path)
        // Now and then macOS still looks through the new files, and hdiutil says that they are busy.
        if (tell(*make) != null) {
            Thread.sleep(5_000)
            tell(*make)?.let { throw GradleException("hdiutil: $it") }
        }
    }
}
