import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone

plugins {
    kotlin("jvm") version "2.1.21"
    kotlin("plugin.serialization") version "2.1.21"
    `java-library`
    `maven-publish`
}

group = "io.koaihttp"
version = (findProperty("releaseVersion") as String?)?.removePrefix("v")
    ?: System.getenv("VERSION")?.removePrefix("v")
    ?: "0.1.0"

repositories {
    mavenLocal()
    mavenCentral()
    maven("https://jitpack.io")
    maven {
        name = "GitHubPackages"
        url = uri("https://maven.pkg.github.com/ch8n/kelemetry")
        credentials {
            username = System.getenv("GITHUB_ACTOR") ?: findProperty("gpr.user") as String?
            password = System.getenv("GITHUB_TOKEN") ?: findProperty("gpr.key") as String?
        }
    }
}

kotlin {
    jvmToolchain(17)
}

java {
    withSourcesJar()
}

dependencies {
    // Core HTTP + TLS + HTTP/2 (exposed as api so callers can customize OkHttpClient)
    api("com.squareup.okhttp3:okhttp:4.12.0")

    // Zero-reflection JSON serialization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Coroutines & Flow / callbackFlow
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")

    // Built-in observability logging via Kelemetry (flat Timber-style API)
    api("io.kelemetry:kelemetry-core:0.2.0")

    // Testing & local mock SSE server (kept in test scope so published JAR stays pure)
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("playground") {
    group = "application"
    description = "Runs the KoaiHttp interactive playground (pass --args=\"--mock\" or --args=\"--mock --no-stream\")."
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.koaihttp.playground.PlaygroundMainKt")
    standardInput = System.`in`
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            artifactId = "koaihttp"
            pom {
                name.set("KoaiHttp")
                description.set("Pure Kotlin/JVM OpenAI-compatible HTTP & SSE streaming client built on OkHttp with Kelemetry observability")
                url.set("https://github.com/ch8n/KoaiHttp")
                licenses {
                    license {
                        name.set("Apache-2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0")
                    }
                }
            }
        }
    }
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/ch8n/KoaiHttp")
            credentials {
                username = System.getenv("GITHUB_ACTOR") ?: findProperty("gpr.user") as String?
                password = System.getenv("GITHUB_TOKEN") ?: findProperty("gpr.key") as String?
            }
        }
    }
}

tasks.register("release") {
    group = "publishing"
    description = "Runs tests, updates CHANGELOG.md, tags & pushes v<version>, creates GitHub Release, and logs release event to Kelemetry dashboard."
    dependsOn("test")

    val releaseVersion = project.version.toString()
    val tag = "v$releaseVersion"
    val dashboardUrl = (findProperty("kelemetryUrl") as String?)
        ?: System.getenv("KELEMETRY_URL")
        ?: "http://127.0.0.1:8790"
    val repoRoot = rootDir

    doLast {
        fun exec(vararg cmd: String, allowFailure: Boolean = false): String {
            val proc = ProcessBuilder(*cmd)
                .directory(repoRoot)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val code = proc.waitFor()
            if (code != 0 && !allowFailure) {
                throw GradleException("Command failed ($code): ${cmd.joinToString(" ")}\n$out")
            }
            return out
        }

        // 1. Generate changelog notes since last tag (excluding this tag if re-running)
        val prevTag = exec("git", "tag", "--sort=-creatordate", allowFailure = true)
            .lines()
            .firstOrNull { it.isNotBlank() && it != tag }
        val logRange = if (prevTag != null) "$prevTag..HEAD" else "HEAD"
        val commits = exec("git", "log", logRange, "--pretty=format:- %s (%h)", allowFailure = true)
            .ifBlank { "- Initial release" }

        val dateFmt = SimpleDateFormat("yyyy-MM-dd").apply { timeZone = TimeZone.getTimeZone("UTC") }
        val section = buildString {
            appendLine("## $tag (${dateFmt.format(Date())})")
            appendLine()
            appendLine(commits)
            appendLine()
        }

        // 2. Update CHANGELOG.md
        val changelogFile = File(repoRoot, "CHANGELOG.md")
        val existing = if (changelogFile.exists()) changelogFile.readText() else "# Changelog\n\n"
        if (!existing.contains("## $tag ")) {
            val header = "# Changelog\n\n"
            val rest = existing.removePrefix(header).removePrefix("# Changelog\n")
            changelogFile.writeText(header + section + rest.trimStart() + "\n")
            exec("git", "add", "CHANGELOG.md")
            val hasStaged = exec("git", "diff", "--cached", "--name-only", allowFailure = true).isNotBlank()
            if (hasStaged) {
                exec("git", "commit", "-m", "chore(release): $tag changelog")
                exec("git", "push", "origin", "main")
            }
        }

        // 3. Create / push git tag
        val existingTag = exec("git", "tag", "-l", tag, allowFailure = true)
        if (existingTag.isBlank()) {
            exec("git", "tag", "-a", tag, "-m", "Release $tag")
            exec("git", "push", "origin", tag)
        }

        // 4. Create or update GitHub Release with changelog notes
        val releaseExists = exec("gh", "release", "view", tag, allowFailure = true)
        val notesFile = File.createTempFile("koaihttp-notes-", ".md").apply {
            writeText(section)
            deleteOnExit()
        }
        if (releaseExists.startsWith("release not found", ignoreCase = true) || releaseExists.contains("not found", ignoreCase = true)) {
            exec("gh", "release", "create", tag, "--title", "KoaiHttp $tag", "--notes-file", notesFile.absolutePath)
            logger.lifecycle("Created GitHub Release $tag")
        } else {
            exec("gh", "release", "edit", tag, "--title", "KoaiHttp $tag", "--notes-file", notesFile.absolutePath)
            logger.lifecycle("Updated GitHub Release $tag")
        }

        // 5. Log release telemetry event into live Kelemetry dashboard (best-effort)
        try {
            val escapedNotes = commits.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " | ")
            val payload = """
                {
                  "traceId": "release-$tag",
                  "sessionId": "gradle-release",
                  "type": "CUSTOM",
                  "name": "release:publish koaihttp $tag",
                  "level": "INFO",
                  "status": "OK",
                  "durationMs": 0,
                  "attributes": {
                    "version": "$releaseVersion",
                    "tag": "$tag",
                    "artifact": "io.koaihttp:koaihttp:$releaseVersion",
                    "repo": "ch8n/KoaiHttp",
                    "notes": "$escapedNotes"
                  }
                }
            """.trimIndent()
            val conn = URL("$dashboardUrl/api/events").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(payload.toByteArray()) }
            logger.lifecycle("Logged release $tag to Kelemetry dashboard ($dashboardUrl) -> HTTP ${conn.responseCode}")
        } catch (e: Exception) {
            logger.lifecycle("Skipped dashboard log (not reachable at $dashboardUrl): ${e.message}")
        }
    }
}
