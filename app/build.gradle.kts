// AGP 9 compiles Kotlin itself -- applying org.jetbrains.kotlin.android on top is rejected.
// Explicit: inside the Gradle Kotlin DSL the `java` extension shadows the java package, so
// java.util.Properties cannot be referenced by its fully qualified name.
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
    jacoco
}

room {
    // Schemas are committed so migrations can be written against a known previous version
    // instead of being guessed at.
    schemaDirectory("$projectDir/schemas")
}

/** Generated, not committed — see [emulatorWstunnelBinary]. */
val EMULATOR_JNILIBS_DIR = "build/generated/emulatorJniLibs"

/** Bumped here and read by both `defaultConfig` and [publishRelease], so they cannot disagree. */
val APP_VERSION_CODE = 14
val APP_VERSION_NAME = "0.7.4"

/**
 * Release signing material, kept out of version control.
 *
 * Absent on a fresh clone, in which case the release build stays unsigned rather than failing —
 * anyone can still build and run debug.
 */
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.github.jaui.wgtun"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.github.jaui.wgtun"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = APP_VERSION_CODE
        versionName = APP_VERSION_NAME
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Upstream wstunnel only publishes an android_arm64 build, and this is the only ABI
        // we ship a binary for. The filter also keeps the WireGuard AAR (phase 2) from
        // dragging in .so files for ABIs we cannot serve anyway.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"

            // Debug builds also carry x86_64 so the app runs on a standard emulator.
            //
            // The reason is wireguard-go: under the emulator's ARM translation libwg-go.so dies
            // with SIGILL in berberis::UndefinedInsnThunk -- an instruction the translator does
            // not implement. Shipping the x86_64 build of the WireGuard libraries sidesteps the
            // translator for them entirely.
            //
            // wstunnel has no x86_64 upstream build, but it does not need one: exec'ing the
            // arm64 binary still goes through binfmt_misc, which does not care about the
            // calling process's architecture. The arm64 binary is therefore copied into the
            // x86_64 folder by the emulatorWstunnelBinary task below.
            ndk {
                abiFilters += "x86_64"
            }
        }
        release {
            // R8 shrinks and obfuscates; without it the DEX keeps every class and method name
            // Compose and androidx bring along, which is most of the APK. The keep rules in
            // proguard-rules.pro exist because wireguard-go is reached through JNI, where a
            // renamed class is a crash at runtime rather than an error at build time.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    // Without this the .so stays compressed inside the APK and is never unpacked to
    // nativeLibraryDir -- which means there is no file for ProcessBuilder to execute.
    // This is the authoritative setting; android:extractNativeLibs in the manifest is
    // redundant and AGP warns about it.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        // The settings screen shows the version, and reading it from BuildConfig keeps it from
        // drifting away from the one Gradle actually built.
        buildConfig = true
    }

    // The Compose UI tests live in src/sharedTest and are compiled into both variants: on the
    // JVM through Robolectric for the fast loop, and as instrumented tests on a real device or
    // emulator. One body of tests, two execution environments.
    sourceSets {
        getByName("test").kotlin.srcDir("src/sharedTest/java")
        getByName("androidTest").kotlin.srcDir("src/sharedTest/java")
        getByName("debug").jniLibs.srcDir(EMULATOR_JNILIBS_DIR)
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true

            // Robolectric loads classes through its own SandboxClassLoader, which produces
            // classes without a source location. JaCoCo skips those by default, so everything
            // tested only under Robolectric reported 0 % while its tests were passing.
            // Excluding jdk.internal.* is required with it: instrumenting those crashes the JVM.
            all {
                it.extensions.configure(JacocoTaskExtension::class) {
                    isIncludeNoLocationClasses = true
                    excludes = listOf("jdk.internal.*")
                }
            }
        }
    }

    buildTypes.getByName("debug") {
        enableUnitTestCoverage = true
    }

    lint {
        // Upstream wstunnel publishes an android_arm64 build only, so there is no x86_64
        // binary to ship. Nothing to act on until we cross-compile it ourselves.
        disable += "ChromeOsAbiSupport"
        warningsAsErrors = false
        abortOnError = true
    }
}

/**
 * Copies the arm64 wstunnel binary into a generated x86_64 jniLibs folder for debug builds.
 *
 * Generated rather than committed: it is byte-for-byte the file already in the repository, and
 * a second 10 MB copy under version control buys nothing.
 */
val emulatorWstunnelBinary = tasks.register<Copy>("emulatorWstunnelBinary") {
    description = "Stages the arm64 wstunnel binary for x86_64 debug builds (emulator support)."
    from(layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/libwstunnel.so"))
    into(layout.projectDirectory.dir("$EMULATOR_JNILIBS_DIR/x86_64"))
}

tasks.matching { it.name == "mergeDebugJniLibFolders" }.configureEach {
    dependsOn(emulatorWstunnelBinary)
}

/**
 * Puts the signed release APK where Syncthing picks it up: `./gradlew :app:publishRelease`.
 *
 * `dist/` is a send-only Syncthing folder shared with the phone, so a file appearing there is on
 * the device seconds later. One file per build, named `wg-tun-<version>-<short hash>-arm64.apk` —
 * the hash is what makes an APK traceable to the code inside it, and a second copy under a
 * version-only name would be the same bytes with the traceability stripped off.
 *
 * Refuses to run on a dirty working tree. Building before committing produces a file name that
 * points at a commit which does not contain the build — the failure mode this task exists to make
 * impossible, because it is invisible afterwards.
 */
val gitShortHash = providers.exec {
    commandLine("git", "rev-parse", "--short", "HEAD")
}.standardOutput.asText.map { it.trim() }

val gitIsDirty = providers.exec {
    commandLine("git", "status", "--porcelain")
}.standardOutput.asText.map { it.isNotBlank() }

/** The full SHA, for pinning a release to the commit it was built from. */
val gitHeadSha = providers.exec {
    commandLine("git", "rev-parse", "HEAD")
}.standardOutput.asText.map { it.trim() }

/**
 * Whether HEAD exists on a remote. A release pinned to a commit that was never pushed points
 * at something nobody but this machine can fetch, which defeats the point of the pinning.
 */
val gitHeadIsPushed = providers.exec {
    commandLine("git", "branch", "--remotes", "--contains", "HEAD")
}.standardOutput.asText.map { it.contains("origin/") }

tasks.register<Copy>("publishRelease") {
    group = "distribution"
    description = "Copies the signed release APK into dist/, ready for Syncthing."
    dependsOn("assembleRelease")

    // Locals, not the script-level vals directly: a lambda referencing those captures the whole
    // script object, which the configuration cache cannot serialise.
    val version = APP_VERSION_NAME
    val hash = gitShortHash
    val dirty = gitIsDirty

    from(layout.buildDirectory.file("outputs/apk/release/app-release.apk"))
    into(rootProject.layout.projectDirectory.dir("dist"))
    rename { "wg-tun-$version-${hash.get()}-arm64.apk" }

    doFirst {
        check(!dirty.get()) {
            "The working tree is dirty. Commit first, or the hash in the file name will name a " +
                "commit that does not contain this build."
        }
    }
    doLast {
        logger.lifecycle("dist/wg-tun-$version-${hash.get()}-arm64.apk")
    }
}

/**
 * Uploads the published APK to the release webservice: `./gradlew :app:uploadRelease`.
 *
 * Credentials come from `wgtun-upload.properties` in the project root, gitignored the same way
 * `keystore.properties` is — a token in a build file is a token in the history.
 *
 * ```
 * uploadUrl=https://wgtun-releases-....a.run.app
 * uploadToken=...
 * ```
 *
 * Absent on a fresh clone, in which case the task says so and stops rather than failing somewhere
 * inside an HTTP call.
 */
val uploadPropertiesFile = rootProject.file("wgtun-upload.properties")
val uploadProperties = Properties().apply {
    if (uploadPropertiesFile.exists()) {
        uploadPropertiesFile.inputStream().use { load(it) }
    }
}

tasks.register("uploadRelease") {
    group = "distribution"
    description = "Uploads the release APK to the wg-tun release webservice."
    dependsOn("publishRelease")

    val version = APP_VERSION_NAME
    val versionCode = APP_VERSION_CODE
    val hash = gitShortHash
    val distDir = rootProject.layout.projectDirectory.dir("dist")
    val url = uploadProperties.getProperty("uploadUrl")?.trimEnd('/')
    val token = uploadProperties.getProperty("uploadToken")?.trim()
    // Local, like everywhere else here: a lambda that reads a script-level val captures the
    // whole script object, which the configuration cache cannot serialise.
    val credentialsName = uploadPropertiesFile.name

    doLast {
        require(!url.isNullOrBlank() && !token.isNullOrBlank()) {
            "Missing $credentialsName. Create it in the project root with " +
                "uploadUrl and uploadToken — gcloud_build.bat prints both."
        }

        val name = "wg-tun-$version-${hash.get()}-arm64.apk"
        val apk = distDir.file(name).asFile
        require(apk.exists()) { "Not built yet: ${apk.path}" }

        // Multipart by hand rather than a client library: one POST does not justify a
        // dependency, and the boundary is the only fiddly part.
        val boundary = "----wgtun${System.currentTimeMillis()}"
        val body = ByteArrayOutputStream().apply {
            fun line(s: String) = write("$s\r\n".toByteArray())
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"versionCode\"")
            line("")
            line("$versionCode")
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"apk\"; filename=\"$name\"")
            line("Content-Type: application/vnd.android.package-archive")
            line("")
            write(apk.readBytes())
            write("\r\n--$boundary--\r\n".toByteArray())
        }.toByteArray()

        val connection = (URI("$url/upload").toURL().openConnection()
            as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connectTimeout = 30_000
            readTimeout = 300_000
        }
        connection.outputStream.use { it.write(body) }

        val code = connection.responseCode
        val reply = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        check(code in 200..299) { "Upload failed with HTTP $code: $reply" }

        logger.lifecycle("Uploaded $name")
        logger.lifecycle("$url/current")
    }
}

/**
 * Zips R8's mapping file for the release: it goes out alongside the APK.
 *
 * Without it a stack trace from a minified build names `kh2.a()` and nothing else. The raw file
 * is ~40 MB of text and compresses to a fraction of that, which is the only reason to zip it.
 *
 * Lands in `build/`, not `dist/` — `dist/` is the Syncthing folder to the phone, which has no use
 * for a symbol table.
 */
val packageReleaseMapping = tasks.register<Zip>("packageReleaseMapping") {
    group = "distribution"
    description = "Zips the R8 mapping file for the current release."
    dependsOn("assembleRelease")

    val version = APP_VERSION_NAME

    from(layout.buildDirectory.file("outputs/mapping/release/mapping.txt"))
    destinationDirectory.set(layout.buildDirectory.dir("outputs/mapping/release"))
    archiveFileName.set(gitShortHash.map { "wg-tun-$version-$it-mapping.zip" })
}

/**
 * Publishes the built APK as a GitHub release: `./gradlew :app:releaseToGithub`.
 *
 * Driven through the `gh` CLI rather than the REST API by hand. Its token lives in the OS
 * keyring, so unlike [uploadRelease] this needs no credentials file in the project — there is
 * nothing here that could be committed by accident. The signing key is not involved either:
 * `assembleRelease` has already signed the APK locally, and only the finished file goes out.
 *
 * The release is pinned to the exact commit that produced it (`--target`) and the asset keeps
 * the short hash in its name, so an APK in someone's hands maps back to source, and a commit
 * maps forward to the build. Obtainium selects the asset by regex, so no second copy under a
 * version-only name is needed — the same reasoning as in [publishRelease].
 *
 * Re-running for a version that already has a release replaces the assets instead of failing:
 * rebuilding the same version is a correction, and a correction should not need a new version
 * number to be publishable.
 *
 * Two assets go out: the APK, and R8's mapping file from [packageReleaseMapping]. Since the
 * release build is minified, a stack trace without that file is unreadable — and it has to be
 * the one from this exact build, because the next build renames everything differently.
 */
tasks.register("releaseToGithub") {
    group = "distribution"
    description = "Publishes the release APK and its R8 mapping as a GitHub release."
    // Inherits the dirty-tree check: a file name that points at the wrong commit would be
    // baked into a public release here, where it is far harder to take back.
    dependsOn("publishRelease", packageReleaseMapping)

    // Locals rather than the script-level vals, for the configuration cache. Same as above.
    val version = APP_VERSION_NAME
    val hash = gitShortHash
    val head = gitHeadSha
    val pushed = gitHeadIsPushed
    val distDir = rootProject.layout.projectDirectory.dir("dist")
    val mappingZip = packageReleaseMapping.flatMap { it.archiveFile }

    doLast {
        val tag = "v$version"
        val name = "wg-tun-$version-${hash.get()}-arm64.apk"
        val apk = distDir.file(name).asFile
        val mapping = mappingZip.get().asFile
        require(apk.exists()) { "Not built yet: ${apk.path}" }
        require(mapping.exists()) { "Not built yet: ${mapping.path}" }
        check(pushed.get()) {
            "HEAD is not on any remote. Push first — a release pinned to an unpushed commit " +
                "names something nobody else can fetch."
        }

        // ProcessBuilder rather than a Gradle exec API: this runs at execution time and stays
        // out of the way of the configuration cache, the same trade-off uploadRelease makes by
        // opening its own connection instead of pulling in an HTTP client.
        fun gh(vararg args: String): Pair<Int, String> {
            val process = ProcessBuilder(listOf("gh", *args))
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            return process.waitFor() to output
        }

        val (exists, _) = gh("release", "view", tag, "--json", "tagName")
        val (code, reply) = if (exists == 0) {
            gh("release", "upload", tag, apk.path, mapping.path, "--clobber")
        } else {
            gh(
                "release", "create", tag, apk.path, mapping.path,
                "--title", "wg-tun $version",
                "--target", head.get(),
                "--generate-notes",
            )
        }
        check(code == 0) {
            "gh failed with exit $code: $reply\n" +
                "Is the GitHub CLI installed and authenticated? Check with: gh auth status"
        }

        logger.lifecycle(if (exists == 0) "Replaced the asset on $tag" else "Created release $tag")
        logger.lifecycle(reply.lines().last { it.isNotBlank() })
    }
}

/**
 * Coverage of the JVM tests: `./gradlew :app:jacocoTestReport`.
 *
 * Generated code and UI scaffolding are excluded, because counting Room's generated DAO
 * implementation or Compose's synthetic lambdas would inflate the number without saying
 * anything about how well the app is tested.
 */
tasks.register<JacocoReport>("jacocoTestReport") {
    dependsOn("testDebugUnitTest")
    group = "verification"
    description = "Coverage report for the JVM unit tests."

    reports {
        xml.required.set(true)
        html.required.set(true)
    }

    val excludes = listOf(
        "**/R.class", "**/R$*.class", "**/BuildConfig.*", "**/Manifest*.*",
        // Room, Compose and Kotlin all emit classes nobody wrote.
        "**/*_Impl*.*", "**/*_Factory.*", "**/ComposableSingletons*.*",
        "**/*\$\$serializer.*", "**/*Kt\$*.*",
        // Theme is declarative colour tables; a coverage number for it is noise.
        "**/ui/Theme*.*",
    )

    // AGP 9 compiles Kotlin itself and writes to built_in_kotlinc, not the tmp/kotlin-classes
    // path that every JaCoCo recipe still names. Pointing at the old one yields an empty report
    // that looks like a build success.
    classDirectories.setFrom(
        files(
            fileTree(layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")) {
                exclude(excludes)
            },
            fileTree(layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes")) {
                exclude(excludes)
            },
        )
    )
    sourceDirectories.setFrom(files("src/main/java"))
    executionData.setFrom(
        fileTree(layout.buildDirectory) { include("**/testDebugUnitTest.exec") }
    )
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // Declared now so phase 2 does not start with a dependency-resolution surprise.
    implementation(libs.wireguard.tunnel)

    // QR codes: the scanner activity plus the encoder behind the "show this profile" dialog.
    implementation(libs.zxing.android.embedded)

    // BiometricPrompt guards the export paths -- and is the reason MainActivity has to be a
    // FragmentActivity rather than a bare ComponentActivity.
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.biometric)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)

    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)

    // Supplies the empty activity that createComposeRule() hosts the composable in.
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}



