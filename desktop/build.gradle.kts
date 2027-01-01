import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("org.jetbrains.kotlin.jvm") version libs.versions.kotlin.get()
    alias(libs.plugins.kotlin.compose)
    id("org.jetbrains.compose") version "1.13.0"
}

val phone = file("../android/app/src/main")
val phoneCode = "com/alayshoo/nuo"

/**
 * What the phone app shares with this one, compiled from where it lives: the
 * calendar, the notes, how both are synced, and how a chat works and reads
 * (with the finance types a proposal's review is written against). A few Android calls in there
 * are answered by the stand-ins in src/main/kotlin/shims.
 */
val shared = listOf(
    "ui/calendar/*", "ui/notes/*", "ui/docs/*", "ui/links/*", "ui/parcels/*", "ui/components/*", "ui/theme/*",
    "ui/finance/SyncBadge.kt", "ui/finance/Cards.kt", "ui/chat/Pills.kt", "ui/chat/Markdown.kt",
    "server/DeviceApi.kt", "server/LedgerSync.kt", "server/Problems.kt", "server/Sealed.kt", "server/SecureLink.kt",
    "server/CalendarCopy.kt", "server/CalendarJson.kt", "server/CalendarSeal.kt", "server/CalendarStore.kt",
    "server/OfflineCalendar.kt", "server/OfflineNotes.kt", "server/NotesStore.kt",
    "server/Docs.kt", "server/DocsStore.kt",
    "server/Chats.kt", "server/Chat.kt", "server/ChatCache.kt", "server/Agent.kt", "server/Bubbles.kt",
    "ui/chat/ChatModel.kt", "ui/chat/ChatNuo.kt", "ui/chat/ChartModel.kt", "ui/chat/ChoiceModel.kt", "ui/chat/Choices.kt",
    "ui/chat/Markdown.kt", "ui/chat/Reveal.kt", "ui/chat/Steps.kt", "ui/chat/Proposals.kt", "ui/chat/Times.kt", "ui/chat/Learned.kt", "ui/chat/Commands.kt", "ui/chat/Details.kt",
    "ui/nuo/*", "finance/*",
    "update/Release.kt",
)
val phoneOnly = listOf("ui/docs/DocsTab.kt", "ui/calendar/Sheets.kt", "ui/calendar/EventIntents.kt", "ui/theme/HealthColors.kt", "ui/components/Clipboard.kt")

/** `R`, as the shared code names drawables and fonts: a number for each, and the file it stands for. */
abstract class Resources : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val res: DirectoryProperty
    @get:OutputDirectory
    abstract val code: DirectoryProperty

    @TaskAction
    fun write() {
        var next = 1
        val names = mutableListOf<String>()
        val kinds = listOf("drawable", "font").joinToString("\n") { kind ->
            val files = res.get().dir(kind).asFile.listFiles()!!.sortedBy { it.name }
            files.joinToString("\n", "    object $kind {\n", "\n    }") { f ->
                names += "$kind/${f.name}"
                "        const val ${f.nameWithoutExtension} = ${next++}"
            }
        }
        val out = code.get().file("com/alayshoo/nuo/R.kt").asFile
        out.parentFile.mkdirs()
        out.writeText(
            "package com.alayshoo.nuo\n\nobject R {\n$kinds\n\n" +
                names.chunked(100).joinToString(" + ", "    private val files = ", "\n") { l -> l.joinToString(", ", "listOf(", ")") { "\"$it\"" } } +
                "    fun file(id: Int): String = files[id - 1]\n}\n",
        )
    }
}

val generateR = tasks.register<Resources>("generateResources") {
    res = phone.resolve("res")
    code = layout.buildDirectory.dir("generated/r")
}

kotlin {
    jvmToolchain(21)
    sourceSets.main {
        kotlin.srcDir(phone.resolve("java"))
        kotlin.srcDir(generateR)
        // Everything here, and of the phone's only what's shared.
        val from = phone.resolve("java").path
        val keep = shared
        val leave = phoneOnly
        kotlin.exclude { e ->
            !e.isDirectory && e.file.path.startsWith(from) && e.path.removePrefix("$phoneCode/").let { p ->
                p in leave || keep.none { it == p || it.endsWith("/*") && p.substringBeforeLast('/') == it.removeSuffix("/*") }
            }
        }
    }
}

sourceSets.main {
    resources.srcDir(phone.resolve("res"))
    resources.include("drawable/*", "font/*", "icon.png")
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.13.0")
    implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation(libs.okhttp)
    // Post-quantum TLS to the server.
    implementation(libs.bouncycastle)
    implementation(libs.bouncycastle.tls)
    implementation(libs.kotlinx.serialization.json)
    implementation("net.java.dev.jna:jna-platform:5.19.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation(compose.desktop.uiTestJUnit4)
}

tasks.test {
    systemProperty("nuo.shots", layout.buildDirectory.dir("shots").get().asFile.path)
    // A real nuo-server, for the tests that need one (see ServerTest).
    System.getenv("NUO_E2E_URL")?.let { environment("NUO_E2E_URL", it) }
}

compose.desktop {
    application {
        mainClass = "com.alayshoo.nuo.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "Nuo"
            // Windows only replaces an installed version with a higher one: CI passes its run number.
            packageVersion = "1.0.${System.getenv("NUO_BUILD_NUMBER")?.toIntOrNull() ?: 0}"
            description = "Nuo's calendar and notes"
            vendor = "Nuo"
            modules("java.instrument", "java.management", "jdk.unsupported", "jdk.crypto.ec", "java.naming")
            windows {
                iconFile = file("icons/nuo.ico")
                perUserInstall = true
                menu = true
                menuGroup = "Nuo"
                shortcut = true
                // The same for every version, so one installs over the last.
                upgradeUuid = "7d3a2c0e-6b1f-4f7e-9a55-2f0c7c1be0d4"
            }
        }
    }
}
