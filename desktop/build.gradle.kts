import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
    id("org.jetbrains.compose") version "1.13.0"
}

group = "app.kumo"
version = "0.1.10"

// Java 21: Gradle runs on Android Studio's JBR 25, but packaging needs a JDK with jpackage (that
// JBR has none): a JetBrains Runtime / any JDK 21 found by Gradle (e.g. ~/.jdks/jbr-21) is used to
// compile, run and bundle into the installers and the portable ZIP.
val jdk = JavaLanguageVersion.of(21)
kotlin { jvmToolchain(21) }

// Pure-JVM code shared with the Android app (Noise handshake, ML-KEM), copied at build time from
// ../app so there is ONE implementation: a protocol change in the phone app reaches the desktop
// at the next build. Only files with no Android imports can be listed here.
val sharedFromAndroid = listOf(
    "com/example/tuio/crypto/Noise.kt",
    "com/example/tuio/crypto/MlKem.kt",
    "com/example/tuio/crypto/Onion.kt",
    "com/example/tuio/crypto/Sha3.kt",
    "com/example/tuio/crypto/SafetyCode.kt",
    "com/example/tuio/link/LinkProtocol.kt",
    "com/example/tuio/data/Mentions.kt",
    "com/example/tuio/data/Locations.kt",
    "com/example/tuio/net/JitterBuffer.kt",
)
val syncShared = tasks.register<Sync>("syncShared") {
    from("../app/src/main/java") { sharedFromAndroid.forEach { include(it) } }
    // The phone's line icons (pure Compose vectors): the same icons on both apps. Its Android
    // Studio preview annotation is dropped (not available on the desktop).
    from("../app/src/main/java") {
        include("com/example/tuio/ui/components/KumoIcons.kt", "com/example/tuio/ui/components/BarIcons.kt")
        filter { line -> if (line.trimStart().startsWith("@androidx.compose.ui.tooling.preview.Preview")) "" else line }
    }
    into(layout.buildDirectory.dir("shared-src"))
}
sourceSets.main { kotlin.srcDir(syncShared) }

// The phone app's icon (made by tools/make-icons.ps1): window and tray icon from the classpath.
tasks.processResources {
    from(layout.projectDirectory.file("icons/kumo.png")) { into("icons") }
    // Kumo's wallpapers: the same files as the phone app, not duplicated in git.
    from(layout.projectDirectory.dir("../app/src/main/res/drawable-nodpi")) { include("wall_*.webp"); into("wallpapers") }
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    // Same crypto libraries as the phone app.
    implementation("com.google.crypto.tink:tink:1.24.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    // Tor itself comes from the Tor Expert Bundle (see extractTor), driven by the same control
    // library as the phone app (jtorctl).
    implementation("info.guardianproject:jtorctl:0.4.5.7")
    // QR shown to the phone when linking (same encoder as the phone app).
    implementation("com.google.zxing:core:3.5.4")
    // Windows DPAPI for the master key of the local files (see SecretVault).
    implementation("net.java.dev.jna:jna-platform:5.19.1")
    // Message store of the desktop account: SQLite with SQLCipher encryption (as on the phone).
    implementation("io.github.willena:sqlite-jdbc:3.53.4.0")
    // JSON of the peer protocol frames (the phone uses Android's org.json: same library).
    // 20260719 or later: CVE-2026-59171 (CPU exhaustion parsing long numbers); Kumo parses JSON
    // from the Noise handshake, before it knows who is on the other side.
    implementation("org.json:json:20261213")
    // Images received by the desktop account are decoded ONLY with this pure-Java (memory-safe)
    // decoder, never with the native ones (Skia, libjpeg): a crafted image can't corrupt memory.
    implementation("org.apache.commons:commons-imaging:1.0.0-alpha6")
    // Voice notes (AAC in MP4) are decoded ONLY with this pure-Java (memory-safe) code, never with
    // native codecs; see account/VoicePlayer.kt for the limits.
    implementation("org.jcodec:jcodec:0.2.5")
    // Voice notes recorded here: Opus (pure-Java port of libopus) in Ogg, written by our own code.
    // Its decoder plays them back (and Ogg Opus notes from others) with the same memory-safety rule.
    implementation("io.github.jaredmdobson:concentus:1.0.2")
    // Security floors for libraries that come in transitively.
    constraints {
        // From commons-imaging: CVE-2025-48924 (commons-lang3 < 3.18), plus commons-io fixes.
        implementation("org.apache.commons:commons-lang3:3.22.0") { because("CVE-2025-48924") }
        implementation("commons-io:commons-io:2.22.0")
    }
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    // Clicks and hover on composables, offscreen (no window).
    @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
    testImplementation(compose.uiTest)
}

// Tor and the pluggable-transport client lyrebird (obfs4, Snowflake, webtunnel, meek) from the Tor
// Project's Tor Expert Bundle: the same tor that ships in Tor Browser, updated with each of its
// releases (security fixes reach Kumo by bumping torBundleVersion and the hashes below; kmp-tor's
// builds lagged months behind). The SHA-256 of each bundle is pinned here, copied from
// sha256sums-signed-build.txt of the same release after checking its GPG signature (Tor Browser
// Developers, EF6E 286D DA85 EA2A 4BA7 DE68 4E2C 6E87 9329 8290). A download that doesn't match
// stops the build. Only the bundle of the OS being built is fetched (packages are built per OS).
val torBundleVersion = "16.0.4"
val torBundles = mapOf(
    "windows-x64" to ("windows-x86_64" to "a604c095282582fb7a466a47c945715f0ea148cbe8bbfe71a070970c702dbbd9"),
    "linux-x64" to ("linux-x86_64" to "a5ac5838df392c793e98170ff86b4de01d85e9ac11a6471e5c8b6b60c83fc6c7"),
    "linux-arm64" to ("linux-aarch64" to "e0d3c391e5e94a9052e2a88c3d37548923b6f4a1b6011645d399a0ee7932ce98"),
    "macos-x64" to ("macos-x86_64" to "ef8d2b4e251b4649816caccac4b1006c0b44aa1d61ee7f08f3e10bb7724a6fd0"),
    "macos-arm64" to ("macos-aarch64" to "cad68d130daeaa24a10a6dd3c42174f5c20cbc0a91e84a9e0a88422fafebf0c8"),
)
val buildTarget: String = run {
    val os = System.getProperty("os.name").lowercase()
    val arch = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x64"
    (if (os.startsWith("windows")) "windows" else if (os.contains("mac")) "macos" else "linux") + "-" + arch
}
val torBundle = torBundles.getValue(buildTarget)
val torBundleFile = layout.buildDirectory.file("tor-bundle/tor-expert-bundle-${torBundle.first}-$torBundleVersion.tar.gz")
val downloadTorBundle = tasks.register("downloadTorBundle") {
    val target = torBundleFile
    val sha = torBundle.second
    val url = "https://dist.torproject.org/torbrowser/$torBundleVersion/tor-expert-bundle-${torBundle.first}-$torBundleVersion.tar.gz"
    inputs.property("sha256", sha)
    outputs.file(target)
    doLast {
        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
            return md.digest().joinToString("") { b -> "%02x".format(b) }
        }
        val f = target.get().asFile
        if (f.isFile && sha256(f) == sha) return@doLast
        f.parentFile.mkdirs()
        val tmp = File(f.parentFile, f.name + ".part")
        URI(url).toURL().openStream().use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
        val got = sha256(tmp)
        if (got != sha) { tmp.delete(); throw GradleException("Tor Expert Bundle: SHA-256 $got does not match the pinned $sha") }
        f.delete(); check(tmp.renameTo(f))
    }
}
// FFmpeg, to play videos: built HERE from the official source tarball by tools/ffmpeg/build.sh with
// only the MP4 demuxer and the decoders Kumo needs (no network, no files, no external libraries),
// and always run in a sandbox (src/main/kotlin/app/kumo/desktop/media/Sandbox.kt). The tarball's
// SHA-256 is pinned after checking its GPG signature (FFmpeg release signing key,
// FCF9 86EA 15E6 E293 A564 4F10 B432 2F04 D676 58D8); a download that doesn't match stops the build.
// Security fixes reach Kumo by bumping ffmpegVersion and the hash. Windows is cross-compiled in the
// Debian image pinned below (Docker needed); Linux builds natively (gcc, make, nasm: the Linux
// Docker build installs them). No decoder on macOS yet: videos can only be saved there.
val ffmpegVersion = "9.1"
val ffmpegSha = "1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433"
val ffmpegImage = "debian@sha256:353279db7fe205451ab3aaf24621c31ce51c344b72fc8a1e9e8003dc03833747"
val ffmpegTarball = layout.buildDirectory.file("ffmpeg-src/ffmpeg-$ffmpegVersion.tar.xz")
val downloadFfmpegSource = tasks.register("downloadFfmpegSource") {
    val target = ffmpegTarball
    val sha = ffmpegSha
    val url = "https://ffmpeg.org/releases/ffmpeg-$ffmpegVersion.tar.xz"
    inputs.property("sha256", sha)
    outputs.file(target)
    doLast {
        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
            return md.digest().joinToString("") { b -> "%02x".format(b) }
        }
        val f = target.get().asFile
        if (f.isFile && sha256(f) == sha) return@doLast
        f.parentFile.mkdirs()
        val tmp = File(f.parentFile, f.name + ".part")
        URI(url).toURL().openStream().use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
        val got = sha256(tmp)
        if (got != sha) { tmp.delete(); throw GradleException("FFmpeg source: SHA-256 $got does not match the pinned $sha") }
        f.delete(); check(tmp.renameTo(f))
    }
}
// x264, the H.264 encoder of this computer's camera in video calls (kumo-vcam, built with FFmpeg by
// build.sh): Debian's original source tarball, SHA-256 pinned after checking it against Debian's
// .dsc (x264_0.165.3223+git20250910.0480cb0-1.dsc), itself verified with gpgv against
// debian-keyring (signed by Sebastian Ramacher, an uploader of the package). GPLv2 or later.
val x264File = "x264_0.165.3223+git20250910.0480cb0.orig.tar.xz"
val x264Sha = "de68ca43d0c6e09baeb86a38ed5cde86b0a84a21d6babcc569804201dc9df133"
val x264Tarball = layout.buildDirectory.file("ffmpeg-src/$x264File")
val downloadX264Source = tasks.register("downloadX264Source") {
    val target = x264Tarball
    val sha = x264Sha
    val url = "https://deb.debian.org/debian/pool/main/x/x264/" + x264File.replace("+", "%2B")
    inputs.property("sha256", sha)
    outputs.file(target)
    doLast {
        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
            return md.digest().joinToString("") { b -> "%02x".format(b) }
        }
        val f = target.get().asFile
        if (f.isFile && sha256(f) == sha) return@doLast
        f.parentFile.mkdirs()
        val tmp = File(f.parentFile, f.name + ".part")
        URI(url).toURL().openStream().use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
        val got = sha256(tmp)
        if (got != sha) { tmp.delete(); throw GradleException("x264 source: SHA-256 $got does not match the pinned $sha") }
        f.delete(); check(tmp.renameTo(f))
    }
}
val ffmpegOut = layout.buildDirectory.dir("ffmpeg/$buildTarget")
val buildFfmpeg = tasks.register("buildFfmpeg") {
    dependsOn(downloadFfmpegSource, downloadX264Source)
    val tools = layout.projectDirectory.dir("tools/ffmpeg")
    val out = ffmpegOut
    val tarball = ffmpegTarball
    val x264 = x264Tarball
    val image = ffmpegImage
    val target = buildTarget
    inputs.file(tarball)
    inputs.file(x264)
    inputs.dir(tools)
    inputs.property("image", image)
    inputs.property("target", target)
    outputs.dir(out)
    doLast {
        // Rebuilt only when what goes into it changes (not when this script is edited, which makes
        // Gradle rerun the task): the key of the last build is kept next to the program.
        val key = MessageDigest.getInstance("SHA-256").run {
            update("$ffmpegSha|$x264Sha|$image|$target".toByteArray())
            tools.asFile.listFiles()!!.sortedBy { it.name }.forEach { update(it.name.toByteArray()); update(it.readBytes()) }
            digest().joinToString("") { b -> "%02x".format(b) }
        }
        val finalDir = out.get().asFile
        val keyFile = File(finalDir, "build.key")
        if (keyFile.isFile && keyFile.readText() == key) return@doLast
        val src = tarball.get().asFile
        if (target.startsWith("macos")) {
            finalDir.deleteRecursively(); finalDir.mkdirs()
            logger.warn("No FFmpeg build for $target: videos can only be saved"); return@doLast
        }
        // Built into a new folder: the previous program stays until the new one is complete.
        val dir = File(finalDir.parentFile, finalDir.name + ".new").apply { deleteRecursively(); mkdirs() }
        val cmd = if (target.startsWith("windows")) listOf(
            "docker", "run", "--rm",
            "-v", "${tools.asFile.absolutePath}:/tools:ro", "-v", "${src.parentFile.absolutePath}:/src:ro", "-v", "${dir.absolutePath}:/out",
            image, "bash", "-c", "sed 's/\\r$//' /tools/docker.sh > /tmp/d.sh && bash /tmp/d.sh $target ${src.name} '${x264.get().asFile.name}'",
        ) else listOf("bash", "-c", "sed 's/\\r$//' '${tools.file("build.sh").asFile.absolutePath}' > '$temporaryDir/build.sh' && bash '$temporaryDir/build.sh' $target '${src.absolutePath}' '${dir.absolutePath}' '${x264.get().asFile.absolutePath}' '${tools.asFile.absolutePath}'")
        logger.lifecycle("Building FFmpeg $ffmpegVersion for $target (a few minutes, once)")
        val p = ProcessBuilder(cmd).inheritIO().start()
        if (p.waitFor() != 0) throw GradleException("FFmpeg build failed (Windows: is Docker running?)")
        val suffix = if (target.startsWith("windows")) ".exe" else ""
        for (name in listOf("ffmpeg", "kumo-vdec", "kumo-vcam")) {
            val exe = File(dir, name + suffix)
            if (!exe.isFile) throw GradleException("FFmpeg build produced no $exe")
        }
        File(dir, "build.key").writeText(key)
        finalDir.deleteRecursively()
        check(dir.renameTo(finalDir)) { "can't move $dir to $finalDir" }
    }
}

// tor (with its shared libraries on Linux), its GeoIP files, lyrebird and lyrebird's license text,
// flattened into the app resources of this OS: found at runtime through compose.application.resources.dir
// (tests: the kumo.native.dir system property). Nothing else of the bundle is shipped.
val torNativeDir = layout.buildDirectory.dir("app-resources/$buildTarget")
val extractTor = tasks.register<Sync>("extractTor") {
    dependsOn(downloadTorBundle)
    from(tarTree(resources.gzip(torBundleFile))) {
        include(
            "tor/tor", "tor/tor.exe", "tor/*.so*", "tor/*.dylib",
            "tor/pluggable_transports/lyrebird*", "data/geoip", "data/geoip6", "docs/lyrebird.txt",
        )
        eachFile {
            relativePath = RelativePath(true, if (name == "lyrebird.txt") "lyrebird-LICENSE.txt" else name)
            // The programs must be executable in the packages: in /opt/kumo (root-owned) the app
            // can't fix the mode itself, and without it Tor never starts on Linux.
            if (name == "tor" || name == "lyrebird") permissions { unix("rwxr-xr-x") }
        }
    }
    // The video decoder and the video call programs (see buildFfmpeg), next to tor.
    from(buildFfmpeg) {
        include("ffmpeg", "ffmpeg.exe", "kumo-vdec", "kumo-vdec.exe", "kumo-vcam", "kumo-vcam.exe")
        eachFile { if (!name.endsWith(".exe")) permissions { unix("rwxr-xr-x") } }
    }
    includeEmptyDirs = false
    into(torNativeDir)
}
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(extractTor) }
// Tests that start a real Tor use the same binaries as the packages.
tasks.withType<Test>().configureEach {
    dependsOn(extractTor)
    systemProperty("kumo.native.dir", torNativeDir.get().asFile.absolutePath)
}

// Third-party notices shipped in every package (app resources, "common" = all OSes, so also in the
// portable ZIP): legal/THIRD_PARTY_NOTICES.txt lists each library on the runtime classpath with
// the license its POM declares (parent POMs followed), legal/libs/ holds the license and notice
// files the jars carry, and legal/NATIVE_COMPONENTS.txt (hand-written) covers what has no POM:
// Tor and its libraries, lyrebird, the Java runtime, Skia. legal/licenses/ has the full texts the
// jars don't carry (committed, from upstream) plus those of Tor, OpenSSL, libevent, zlib and
// lyrebird taken from the hash-pinned Tor Expert Bundle. Generated, so it follows the dependencies.
val thirdPartyNotices = tasks.register("thirdPartyNotices") {
    dependsOn(downloadTorBundle, extractTor, buildFfmpeg)
    val torDir = torNativeDir
    val ffDir = ffmpegOut
    inputs.dir(ffDir)
    val runtime = configurations.runtimeClasspath.get()
    val native = layout.projectDirectory.file("legal/NATIVE_COMPONENTS.txt")
    val texts = layout.projectDirectory.dir("legal/licenses")
    val jdkHome = javaToolchains.launcherFor { languageVersion.set(jdk) }.get().metadata.installationPath.asFile
    val out = layout.buildDirectory.dir("app-resources/common/legal")
    inputs.files(runtime)
    inputs.file(native)
    inputs.dir(texts)
    inputs.file(torBundleFile)
    outputs.dir(out)
    doLast {
        val dir = out.get().asFile
        dir.deleteRecursively()
        File(dir, "libs").mkdirs()
        copy { from(texts); into(File(dir, "licenses")) }
        copy {
            from(tarTree(resources.gzip(torBundleFile))) {
                include("docs/tor.txt", "docs/openssl.txt", "docs/libevent.txt", "docs/zlib.txt", "docs/lyrebird.txt")
                eachFile { relativePath = RelativePath(true, name.substringBefore('.') + "-LICENSE.txt") }
            }
            includeEmptyDirs = false
            into(File(dir, "licenses"))
        }
        copy { from(ffDir) { include("ffmpeg-LICENSE.md", "ffmpeg-COPYING.LGPLv2.1.txt", "x264-COPYING.txt") }; into(File(dir, "licenses")) }
        val hasFfmpeg = File(ffDir.get().asFile, "ffmpeg-LICENSE.md").isFile
        val xml = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        fun pom(g: String, m: String, v: String): org.w3c.dom.Element? = runCatching {
            val f = configurations.detachedConfiguration(dependencies.create("$g:$m:$v@pom")).apply { isTransitive = false }.singleFile
            xml.newDocumentBuilder().parse(f).documentElement
        }.getOrNull()
        fun child(e: org.w3c.dom.Element, name: String): org.w3c.dom.Element? {
            val n = e.childNodes
            for (i in 0 until n.length) { val c = n.item(i); if (c is org.w3c.dom.Element && c.tagName == name) return c }
            return null
        }
        // Licenses of a POM, else of its parents (up to 5 levels).
        fun licenses(g: String, m: String, v: String): List<String> {
            var p = pom(g, m, v)
            repeat(5) {
                val root = p ?: return emptyList()
                val ls = child(root, "licenses")?.getElementsByTagName("license")
                if (ls != null && ls.length > 0) return (0 until ls.length).map { i ->
                    val l = ls.item(i) as org.w3c.dom.Element
                    listOfNotNull(child(l, "name")?.textContent?.trim(), child(l, "url")?.textContent?.trim()?.let { "<$it>" }).joinToString(" ")
                }
                val parent = child(root, "parent") ?: return emptyList()
                p = pom(child(parent, "groupId")!!.textContent.trim(), child(parent, "artifactId")!!.textContent.trim(), child(parent, "version")!!.textContent.trim())
            }
            return emptyList()
        }
        val noticeFile = Regex("""(?i)^(META-INF/)?[^/]*(LICEN[CS]E|NOTICE|COPYING)[^/]*$""")
        val sb = StringBuilder()
        sb.append("Kumo for computers ${project.version} - third-party components\n")
        sb.append("=".repeat(60)).append("\n\n")
        sb.append("Java libraries included in this package, with the license each one declares.\n")
        sb.append("The license and notice files they carry are in the libs folder next to this file.\n")
        sb.append("Native components (Tor, lyrebird, the Java runtime, Skia): NATIVE_COMPONENTS.txt.\n\n")
        var missing = 0
        for (a in runtime.incoming.artifacts.artifacts.sortedBy { it.id.componentIdentifier.displayName }) {
            val id = a.id.componentIdentifier as? ModuleComponentIdentifier ?: continue
            val ls = licenses(id.group, id.module, id.version)
            if (ls.isEmpty()) missing++
            sb.append("${id.group}:${id.module}:${id.version}\n")
            sb.append(if (ls.isEmpty()) "    (no license in the POM: see libs/)\n" else ls.joinToString("") { "    $it\n" })
            ZipFile(a.file).use { z ->
                for (e in z.entries()) {
                    if (e.isDirectory || !noticeFile.matches(e.name)) continue
                    val target = File(dir, "libs/${id.module}-${id.version}/${e.name.substringAfterLast('/')}")
                    target.parentFile.mkdirs()
                    z.getInputStream(e).use { i -> target.outputStream().use { o -> i.copyTo(o) } }
                }
            }
        }
        File(dir, "THIRD_PARTY_NOTICES.txt").writeText(sb.toString())
        // Versions filled in from what is actually packaged: the tor binary says its own version
        // (built for this OS, so it runs here), the runtime comes from the release file of the JDK
        // jlink runs on (differs per OS build).
        val torExe = File(torDir.get().asFile, if (buildTarget.startsWith("windows")) "tor.exe" else "tor")
        val torOut = ProcessBuilder(torExe.absolutePath, "--version").redirectErrorStream(true)
            .also { pb -> if (!buildTarget.startsWith("windows")) pb.environment()["LD_LIBRARY_PATH"] = torExe.parentFile.absolutePath }
            .start().let { p -> p.inputStream.bufferedReader().readText().also { check(p.waitFor() == 0) { "tor --version failed: $it" } } }
        val torVersion = Regex("""Tor version (\d+\.\d+\.\d+\.\d+)""").find(torOut)?.groupValues?.get(1)
            ?: throw GradleException("tor --version: $torOut")
        val torLibs = Regex("""with (Libevent [^,]+), (OpenSSL [^,]+), (Zlib [^,]+)""").find(torOut)?.groupValues?.drop(1)?.joinToString(", ").orEmpty()
        val torGpl = torOut.contains("GNU General Public License")
        val rel = File(jdkHome, "release").readLines().mapNotNull { l ->
            l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].trim('"') }
        }.toMap()
        val implementor = rel["IMPLEMENTOR"] ?: "OpenJDK"
        val runtimeVersion = rel["JAVA_RUNTIME_VERSION"] ?: rel["JAVA_VERSION"] ?: "?"
        val source = when {
            implementor.contains("JetBrains") -> "https://github.com/JetBrains/JetBrainsRuntime (tag jbr-release-${rel["JAVA_VERSION"]}${runtimeVersion.substringAfterLast('-')})"
            implementor.contains("Adoptium") -> "https://github.com/adoptium/jdk21u (tag jdk-$runtimeVersion)"
            else -> "the OpenJDK sources published by $implementor for version $runtimeVersion"
        }
        File(dir, "NATIVE_COMPONENTS.txt").writeText(native.asFile.readText()
            .replace("{{TOR_VERSION}}", torVersion)
            .replace("{{TOR_BUNDLE}}", torBundleVersion)
            .replace("{{TOR_LIBS}}", torLibs.ifEmpty { "see licenses" })
            .replace("{{TOR_GPL}}", if (torGpl) "This build of tor is covered by the GNU General Public License v3 (tor --version\n    says so): it is built with tor's GPL-licensed optional code enabled. Kumo is GPLv3 too.\n" else "")
            .replace("{{FFMPEG}}", if (!hasFfmpeg) "" else
                "FFmpeg $ffmpegVersion (video decoder, ffmpeg program; run only inside a sandbox)\n" +
                "    The FFmpeg developers - LGPL 2.1 or later - licenses/ffmpeg-LICENSE.md,\n" +
                "    licenses/ffmpeg-COPYING.LGPLv2.1.txt. Built by Kumo from the unmodified source code\n" +
                "    https://ffmpeg.org/releases/ffmpeg-$ffmpegVersion.tar.xz (SHA-256 $ffmpegSha)\n" +
                "    with the script tools/ffmpeg/build.sh of Kumo's source (only the MP4 demuxer, the H.264,\n" +
                "    H.265, MPEG-4, AAC, Opus, MP3 and AMR decoders; no GPL or non-free parts; on Windows\n" +
                "    the build configuration also turns off CommandLineToArgvW, nothing else).\n" +
                "    Its libraries (H.264 decoder, swscale, swresample, avutil) are also linked into\n" +
                "    kumo-vdec, Kumo's decoder of the video in calls (also run only inside the sandbox).\n" +
                "    Kumo's source: https://github.com/Lilhiath/Kumo\n\n" +
                "x264 (H.264 encoder of the camera in video calls, linked into kumo-vcam)\n" +
                "    x264 project - GPL 2.0 or later - licenses/x264-COPYING.txt. Built by Kumo from the\n" +
                "    unmodified source https://deb.debian.org/debian/pool/main/x/x264/$x264File\n" +
                "    (SHA-256 $x264Sha) with tools/ffmpeg/build.sh. kumo-vcam is therefore under the GPL,\n" +
                "    like Kumo (GPLv3).\n\n")
            .replace("{{JAVA_RUNTIME}}", "$implementor, Java $runtimeVersion")
            .replace("{{JAVA_SOURCE}}", source))
        logger.lifecycle("Third-party notices: ${runtime.incoming.artifacts.artifacts.size} artifacts, $missing without a POM license")
    }
}
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(thirdPartyNotices) }
// The Compose plugin doesn't track the prepared app resources as an input of the app image: a
// changed notice or lyrebird left the package UP-TO-DATE with the old files. Declared here.
tasks.matching { it.name == "createDistributableImpl" }.configureEach {
    inputs.dir(layout.buildDirectory.dir("compose/tmp/prepareAppResources")).withPropertyName("kumoAppResources")
}

// The JDK bundled into the packages is the Java runtime the users run: release packages must have
// the latest Java security update (Oracle Critical Patch Update of October 2026 = 21.0.13). Raise
// this with every quarterly CPU (January, April, July, October). The app image alone only warns,
// so tests on the packaged runtime still work with an older local JDK.
val minJavaRuntime = "21.0.13"
fun checkPackagingJdk(fail: Boolean) {
    val home = javaToolchains.launcherFor { languageVersion.set(jdk) }.get().metadata.installationPath.asFile
    val v = File(home, "release").readLines().firstOrNull { it.startsWith("JAVA_VERSION=") }
        ?.substringAfter('=')?.trim('"') ?: "0"
    fun parts(s: String) = s.split('.', '_', '+', '-').map { it.toIntOrNull() ?: 0 }.let { it + List(4) { 0 } }.take(4)
    val old = parts(v).zip(parts(minJavaRuntime)).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a < b } ?: false
    if (!old) return
    val msg = "The JDK used for packaging ($home) is Java $v, older than $minJavaRuntime (latest Java security update): " +
        "update it (JetBrains Runtime 21 / the Temurin image digest in tools/linux-docker) before building packages for users."
    if (fail) throw GradleException(msg) else logger.warn("WARNING: $msg")
}
tasks.matching { it.name == "createDistributableImpl" }.configureEach {
    doFirst { checkPackagingJdk(fail = false) }
    // A tor or lyrebird without the executable bit in the app image = no Tor for the users (in
    // /opt/kumo, root-owned, the app can't fix it). The Compose plugin's copy of the app resources
    // drops the mode, so it is set here, on the image the .deb and the .tar.gz are made from.
    doLast {
        if (System.getProperty("os.name").startsWith("Windows")) return@doLast
        val app = layout.buildDirectory.dir("compose/binaries/main/app").get().asFile
        val names = setOf("tor", "lyrebird") + if (buildTarget.startsWith("linux")) setOf("ffmpeg", "kumo-vdec", "kumo-vcam") else emptySet()
        val progs = app.walkTopDown().filter { it.isFile && it.parentFile.name == "resources" && it.name in names }.toList()
        progs.forEach { it.setExecutable(true, false) }
        if (progs.size != names.size || progs.any { !it.canExecute() }) throw GradleException("$names missing or not executable in the app image: $progs")
    }
}
tasks.matching { it.name in setOf("packageMsi", "packageDeb", "packagePortableZip", "packagePortableTar") }
    .configureEach { doFirst { checkPackagingJdk(fail = true) } }

// The SQLCipher jar carries native binaries for every OS and CPU: each package
// keeps only those of the OS being built. Less to download, and no foreign native code shipped.
// Only entries under the native folders are dropped; a signed jar would stop the build (editing it
// would break the signature) instead of being silently rewritten.
abstract class StripForeignNatives : TransformAction<StripForeignNatives.Params> {
    interface Params : TransformParameters {
        /** Native folder prefix of a library -> the one subfolder to keep. */
        @get:Input val keep: MapProperty<String, String>
    }

    @get:InputArtifact abstract val input: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val jar = input.get().asFile
        val keep = parameters.keep.get()
        val names = ZipFile(jar).use { z -> z.entries().asSequence().map { it.name }.toList() }
        if (names.none { n -> keep.keys.any { n.startsWith(it) } }) { outputs.file(input); return }
        if (names.any { Regex("""META-INF/[^/]+\.(SF|RSA|DSA|EC)""").matches(it) }) throw GradleException("${jar.name} is signed: can't strip its natives")
        val out = outputs.file(jar.nameWithoutExtension + "-stripped.jar")
        var kept = 0
        ZipFile(jar).use { z ->
            ZipOutputStream(out.outputStream()).use { zo ->
                for (e in z.entries()) {
                    val prefix = keep.keys.firstOrNull { e.name.startsWith(it) }
                    if (prefix != null && !e.isDirectory) {
                        if (!e.name.startsWith(prefix + keep.getValue(prefix))) continue
                        kept++
                    }
                    zo.putNextEntry(ZipEntry(e.name).apply { time = e.time })
                    z.getInputStream(e).use { it.copyTo(zo) }
                    zo.closeEntry()
                }
            }
        }
        if (kept == 0) throw GradleException("${jar.name}: no native binary left for this OS")
    }
}
val nativeKeep: Map<String, String> = run {
    val sqlite = when (buildTarget) {
        "windows-x64" -> "Windows/x86_64/"
        "linux-x64" -> "Linux/x86_64/"
        "linux-arm64" -> "Linux/aarch64/"
        "macos-x64" -> "Mac/x86_64/"
        else -> "Mac/aarch64/"
    }
    mapOf("org/sqlite/native/" to sqlite)
}
val nativesStripped = Attribute.of("app.kumo.nativesStripped", Boolean::class.javaObjectType)
dependencies {
    attributesSchema { attribute(nativesStripped) }
    artifactTypes.getByName("jar") { attributes.attribute(nativesStripped, false) }
    registerTransform(StripForeignNatives::class) {
        from.attribute(nativesStripped, false).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
        to.attribute(nativesStripped, true).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
        parameters { keep.set(nativeKeep) }
    }
}
// Tests too: they prove the binaries of this OS are still there.
configurations.runtimeClasspath { attributes.attribute(nativesStripped, true) }
configurations.testRuntimeClasspath { attributes.attribute(nativesStripped, true) }

val kumoModules = listOf(
    "java.compiler", "java.instrument", "java.naming", "java.sql", "jdk.unsupported",
    "jdk.localedata", "jdk.accessibility", "jdk.crypto.ec",
)
// Date and number formats only for the phone app's languages (all of jdk.localedata is +27 MB);
// others fall back to the neutral format.
val includeLocales = "--include-locales=it,en,de,fr,es,pt"
tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask>().configureEach {
    freeArgs.add(includeLocales)
}

// The packaged runtime has no java executable: this builds one with exactly the modules listed in
// the package's runtime/release and runs the whole test suite on it, so a module missing at
// runtime (loaded by reflection, invisible to jdeps) fails here and not on a user's computer.
val trimmedRuntimeDir = layout.buildDirectory.dir("trimmed-runtime")
// Used only by the tests themselves (ProxyTest serves a PAC script with the JDK's HTTP server),
// never by Kumo: added to the test image, not to the package.
val testOnlyModules = listOf("jdk.httpserver")
val jlinkTrimmedRuntime = tasks.register("jlinkTrimmedRuntime") {
    dependsOn("createDistributable")
    val out = trimmedRuntimeDir
    val dist = layout.buildDirectory.dir("compose/binaries/main/app")
    val jdkHome = javaToolchains.launcherFor { languageVersion.set(jdk) }.get().metadata.installationPath.asFile
    outputs.dir(out)
    doLast {
        val release = dist.get().asFile.walkTopDown().first { it.name == "release" && it.parentFile.name == "runtime" }
        val mods = Regex("""MODULES="([^"]*)"""").find(release.readText())!!.groupValues[1].split(Regex("\\s+")).filter { it.isNotBlank() }
        val target = out.get().asFile
        target.deleteRecursively()
        val jlink = File(jdkHome, "bin/jlink" + if (System.getProperty("os.name").startsWith("Windows")) ".exe" else "")
        val p = ProcessBuilder(jlink.absolutePath, "--add-modules", (mods + testOnlyModules).joinToString(","), includeLocales, "--output", target.absolutePath)
            .inheritIO().start()
        check(p.waitFor() == 0) { "jlink failed" }
        logger.lifecycle("Trimmed runtime: ${mods.size} modules")
    }
}
tasks.register<Test>("testTrimmedRuntime") {
    group = "verification"
    dependsOn(jlinkTrimmedRuntime)
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    executable = trimmedRuntimeDir.get().file("bin/java" + if (System.getProperty("os.name").startsWith("Windows")) ".exe" else "").asFile.absolutePath
    javaLauncher.set(null as JavaLauncher?)
}

compose.desktop {
    application {
        mainClass = "app.kumo.desktop.MainKt"
        javaHome = javaToolchains.launcherFor { languageVersion.set(jdk) }.get().metadata.installationPath.asFile.absolutePath
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)
            packageName = "Kumo"
            packageVersion = "0.1.10"
            // Shown as the publisher in Windows' list of installed apps (otherwise "Unknown").
            vendor = "Kumo"
            // Only the Java modules Kumo uses (the plugin adds java.base/desktop/logging), not the
            // whole JDK. From jdeps (suggestRuntimeModules) plus what jdeps can't see: localedata
            // (dates in the user's language), accessibility (screen readers), crypto.ec (JCA EC).
            // A new library may need more: run suggestRuntimeModules and the testTrimmedRuntime task.
            modules(*kumoModules.toTypedArray())
            // tor, its GeoIP files and lyrebird (see extractTor); found at runtime through
            // the compose.application.resources.dir system property.
            appResourcesRootDir.set(layout.buildDirectory.dir("app-resources"))
            windows {
                // Installed for the current user only (%LOCALAPPDATA%): no admin rights needed.
                iconFile.set(layout.projectDirectory.file("icons/kumo.ico"))
                perUserInstall = true
                dirChooser = true
                shortcut = true
                menuGroup = "Kumo"
                // Fixed: later MSIs upgrade this installation instead of adding a second one.
                upgradeUuid = "3f6c2b1e-8d4a-4c7e-9b25-6a1d0e7f4c93"
            }
            linux {
                packageName = "kumo"
                iconFile.set(layout.projectDirectory.file("icons/kumo.png"))
                // The project's contact address (not a personal one): shown as the .deb Maintainer.
                debMaintainer = "kumo.app@protonmail.com"
                shortcut = true
                menuGroup = "Network"
                appCategory = "net"
            }
        }
    }
}

// Portable version: the same app, unpacked, with an empty KumoData folder next to Kumo.exe. Its
// presence switches the app to portable mode (data in that folder, passphrase instead of the OS
// key store): unzip anywhere, even without admin rights, or on a USB stick.
val packagePortableZip = tasks.register<Zip>("packagePortableZip") {
    group = "distribution"
    dependsOn("createDistributable")
    archiveFileName.set("Kumo-portable-${project.version}-${System.getProperty("os.name").substringBefore(' ').lowercase()}.zip")
    destinationDirectory.set(layout.buildDirectory.dir("portable"))
    from(layout.buildDirectory.dir("compose/binaries/main/app"))
    from(layout.projectDirectory.file("portable/LEGGIMI.txt")) { into("Kumo/KumoData") }
}
// Same portable app for Linux as .tar.gz: keeps the executable bits of bin/Kumo and lyrebird.
val packagePortableTar = tasks.register<Tar>("packagePortableTar") {
    group = "distribution"
    dependsOn("createDistributable")
    compression = Compression.GZIP
    archiveFileName.set("Kumo-portable-${project.version}-${System.getProperty("os.name").substringBefore(' ').lowercase()}.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("portable"))
    from(layout.buildDirectory.dir("compose/binaries/main/app")) {
        // Explicit: the modes on disk don't always reach the archive (tor came out 644).
        filesMatching(listOf("*/bin/*", "*/lib/app/resources/tor", "*/lib/app/resources/lyrebird", "*/lib/app/resources/ffmpeg", "*/lib/runtime/bin/*", "*/lib/runtime/lib/jspawnhelper")) {
            permissions { unix("rwxr-xr-x") }
        }
    }
    from(layout.projectDirectory.file("portable/LEGGIMI.txt")) { into("Kumo/KumoData") }
}
// .deb: the OS key store is reached through secret-tool (SecretVault), and the video decoder runs
// in bubblewrap (media/Sandbox.kt): neither is a jpackage-detected library, so the package declares them. packaging/linux replaces jpackage's postinst/prerm, whose
// xdg-desktop-menu call failed the whole install on systems without a menu (servers, WSL).
tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>()
    .matching { it.name.endsWith("Deb") }
    .configureEach {
        val res = layout.projectDirectory.dir("packaging/linux")
        inputs.dir(res)
        // No space after the comma: Compose writes these to an args file where a space splits the value.
        freeArgs.addAll("--linux-package-deps", "libsecret-tools,bubblewrap", "--resource-dir", res.asFile.absolutePath)
    }

// MSI in Kumo's style: the WiX UI pictures (packaging/windows, made by tools/make-installer-images.ps1)
// replace the default red WiX artwork. jpackage takes a main.wxs from --resource-dir: it is copied
// from the packaging JDK's own jpackage (so it always matches that version) and gets only Kumo's
// lines; if its layout changes the build stops instead of shipping a different setup.
// Kumo's lines:
// - the pictures;
// - the product language from the text set (packaging/windows/l10n, see localizeMsi);
// - updating a running Kumo: before anything is removed, close-kumo.ps1 asks it to quit and waits
//   (Instance.kt); at the end `Kumo.exe --after-update` reopens it, only if it was open. Both
//   ignore failures: at worst Windows asks to close Kumo, as before.
val msiResources = tasks.register("msiResources") {
    val art = layout.projectDirectory.dir("packaging/windows")
    val out = layout.buildDirectory.dir("msi-resources")
    inputs.dir(art)
    outputs.dir(out)
    doLast {
        val home = javaToolchains.launcherFor { languageVersion.set(jdk) }.get().metadata.installationPath.asFile
        val dir = out.get().asFile.apply { deleteRecursively(); mkdirs() }
        val tmp = File(temporaryDir, "jimage").apply { deleteRecursively() }
        providers.exec {
            commandLine(File(home, "bin/jimage.exe").absolutePath, "extract", "--dir", tmp.absolutePath,
                "--include", "regex:.*/jdk/jpackage/internal/resources/main\\.wxs", File(home, "lib/modules").absolutePath)
        }.result.get().assertNormalExitValue()
        val original = tmp.walkTopDown().single { it.name == "main.wxs" }.readText()
        val anchor = "<UIRef Id=\"JpUI\"/>"
        val sequence = "<RemoveExistingProducts Before=\"CostInitialize\"/>"
        val language = "Language=\"\$(var.JpProductLanguage)\""
        for (a in listOf(anchor, sequence, language)) {
            check(original.contains(a)) { "jpackage's main.wxs changed (no $a): check the MSI customization" }
        }
        fun bmp(name: String) = art.file(name).asFile.absolutePath.replace('\\', '/')
        fun xml(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
        val script = art.file("close-kumo.ps1").asFile.readLines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }.joinToString(" ")
        check(script.none { it in "[]\"" }) { "close-kumo.ps1: no square brackets or double quotes (MSI formatting)" }
        val closeCmd = "\"[System64Folder]WindowsPowerShell\\v1.0\\powershell.exe\" -NoProfile -NonInteractive " +
            "-ExecutionPolicy Bypass -Command \"$script\""
        dir.resolve("main.wxs").writeText(original
            .replace(language, "Language=\"!(loc.KumoLanguage)\"")
            .replace(anchor, anchor +
                "\n    <WixVariable Id=\"WixUIBannerBmp\" Value=\"${bmp("banner.bmp")}\"/>" +
                "\n    <WixVariable Id=\"WixUIDialogBmp\" Value=\"${bmp("dialog.bmp")}\"/>" +
                // A property, not a SetProperty action: its Target column holds at most 255 characters.
                // WixQuietExec formats it ([System64Folder]) and runs it without a console window.
                "\n    <Property Id=\"WixQuietExecCmdLine\" Value=\"${xml(closeCmd)}\"/>" +
                "\n    <CustomAction Id=\"KumoCloseRunning\" BinaryKey=\"WixCA\" DllEntry=\"WixQuietExec\" Execute=\"immediate\" Return=\"ignore\"/>" +
                "\n    <CustomAction Id=\"KumoReopen\" Directory=\"INSTALLDIR\" ExeCommand=\"&quot;[INSTALLDIR]Kumo.exe&quot; --after-update\" Execute=\"immediate\" Return=\"asyncNoWait\"/>")
            .replace(sequence, sequence +
                "\n      <Custom Action=\"KumoCloseRunning\" Before=\"RemoveExistingProducts\"/>" +
                "\n      <Custom Action=\"KumoReopen\" After=\"InstallFinalize\">NOT (REMOVE~=\"ALL\")</Custom>"))
        // Overrides jpackage's English texts (same file name), with KumoLanguage.
        art.file("l10n/en-us.wxl").asFile.copyTo(dir.resolve("MsiInstallerStrings_en.wxl"))
    }
}
// jpackage's work folder is kept: localizeMsi links its objects again in the other languages.
val msiWork = layout.buildDirectory.dir("msi-work")
tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>()
    .matching { it.name.endsWith("Msi") }
    .configureEach {
        dependsOn(msiResources)
        inputs.dir(layout.buildDirectory.dir("msi-resources"))
        val jp = msiWork.get().dir("jpackage").asFile
        doFirst { jp.deleteRecursively() }
        freeArgs.addAll(
            "--resource-dir", layout.buildDirectory.dir("msi-resources").get().asFile.absolutePath,
            "--temp", jp.absolutePath,
            // "Apps" in Windows Settings: link to the project site.
            "--about-url", "https://kumo-messenger.netlify.app",
        )
        finalizedBy("localizeMsi")
    }

// One MSI in the app's six languages. jpackage links it in English; its objects are linked again
// with each other text set (packaging/windows/l10n; WiX brings its own dialogs' translations),
// torch turns each difference into a language transform, and embed-transforms.ps1 stores the
// transforms inside the English MSI. When the MSI is opened, Windows applies the user's language
// by itself; other languages get English.
val msiLanguages = linkedMapOf("it-it" to 1040, "es-es" to 3082, "fr-fr" to 1036, "de-de" to 1031, "pt-br" to 1046)
tasks.register("localizeMsi") {
    group = "distribution"
    val l10n = layout.projectDirectory.dir("packaging/windows/l10n")
    val embed = layout.projectDirectory.file("packaging/windows/embed-transforms.ps1")
    val wix = layout.buildDirectory.dir("wix311")
    val msiDir = layout.buildDirectory.dir("compose/binaries/main/msi")
    val version = project.version.toString()
    onlyIf { System.getProperty("os.name").startsWith("Windows") }
    doLast {
        val work = msiWork.get().asFile
        val jp = File(work, "jpackage")
        val config = File(jp, "config")
        val image = File(jp, "images/win-msi.image/Kumo")
        val objects = File(jp, "wixobj").listFiles { f -> f.name.endsWith(".wixobj") }.orEmpty().map { it.absolutePath }.sorted()
        check(objects.isNotEmpty() && image.isDirectory) { "No jpackage work folder in $jp: run packageMsi" }
        val out = File(work, "l10n").apply { deleteRecursively(); mkdirs() }
        val cab = File(work, "cab").apply { deleteRecursively(); mkdirs() }
        fun run(cmd: List<String>, dir: File) {
            val p = ProcessBuilder(cmd).directory(dir).redirectErrorStream(true).start()
            val log = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { "${File(cmd[0]).name} failed:\n$log" }
        }
        // The same options as jpackage's own light run; the cabinet is compressed once and reused.
        fun link(culture: String, wxl: List<File>, msi: File) = run(listOf(
            wix.get().file("light.exe").asFile.absolutePath, "-nologo", "-spdb",
            "-ext", "WixUtilExtension", "-ext", "WixUIExtension", "-b", config.absolutePath,
            "-sice:ICE27", "-sice:ICE91", "-cultures:$culture", "-cc", cab.absolutePath, "-reusecab",
            "-out", msi.absolutePath,
        ) + wxl.flatMap { listOf("-loc", it.absolutePath) } + objects, image)
        val english = File(config, "MsiInstallerStrings_en.wxl")
        val base = File(out, "en-us.msi")
        link("en-us", listOf(english), base)
        val transforms = msiLanguages.map { (culture, lcid) ->
            val msi = File(out, "$culture.msi")
            // Each text set is complete: WiX 3 doesn't allow a fallback culture with the same ids.
            link(culture, listOf(l10n.file("$culture.wxl").asFile), msi)
            val mst = File(out, "$culture.mst")
            run(listOf(wix.get().file("torch.exe").asFile.absolutePath, "-nologo", "-t", "language",
                base.absolutePath, msi.absolutePath, "-out", mst.absolutePath), out)
            "$lcid=${mst.absolutePath}"
        }
        run(listOf("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", embed.asFile.absolutePath,
            "-Msi", base.absolutePath, "-Platform", "x64", "-BaseLanguage", "1033", "-Transforms", transforms.joinToString(";")), out)
        val target = msiDir.get().file("Kumo-$version.msi").asFile
        base.copyTo(target, overwrite = true)
        logger.lifecycle("MSI in English + ${msiLanguages.keys.joinToString()}: $target")
    }
}
