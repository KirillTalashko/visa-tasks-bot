plugins {
    kotlin("jvm") version "2.4.10"
    id("com.gradleup.shadow") version "9.2.2" // last line supporting Gradle 8.x; 9.3+ needs Gradle 9
    application
}

group = "com.talashko"
version = "0.1.0"

application {
    mainClass.set("com.talashko.tasks.AppKt")
}

kotlin {
    jvmToolchain(21)
}

repositories {
    mavenCentral()
    maven("https://jitpack.io") // kotlin-telegram-bot is JitPack-only
}

dependencies {
    implementation("io.github.kotlin-telegram-bot.kotlin-telegram-bot:telegram:10.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
    implementation("org.xerial:sqlite-jdbc:3.53.4.0")
    implementation("io.github.oshai:kotlin-logging-jvm:8.0.4")
    implementation("ch.qos.logback:logback-classic:1.5.38")
    // Used only to (de)serialize the conversation answers map to/from JSON.
    // It already ships in the fat jar transitively via the Telegram library;
    // declaring it makes that dependency explicit instead of accidental, and a
    // mature codec beats a hand-rolled JSON parser for arbitrary user input.
    implementation("com.google.code.gson:gson:2.10.1")

    // Google Sheets one-way export (backup mirror). The official client plus
    // service-account auth: heavier than the rest of the tree, but the standard,
    // tested path. Only reached when GOOGLE_SHEET_ID + the key are configured.
    implementation("com.google.apis:google-api-services-sheets:v4-rev20250603-2.0.0")
    implementation("com.google.auth:google-auth-library-oauth2-http:1.48.0")
    implementation("com.google.api-client:google-api-client:2.8.0")
    implementation("com.google.http-client:google-http-client-gson:1.47.0")

    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

// deploy.sh expects build/libs/tasks-bot-all.jar
tasks.shadowJar {
    archiveBaseName.set("tasks-bot")
    archiveVersion.set("")
    // ServiceLoader files (JDBC drivers, SLF4J providers) must be merged, not clobbered
    mergeServiceFiles()
}
