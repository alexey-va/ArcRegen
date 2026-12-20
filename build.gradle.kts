plugins {
    kotlin("jvm") version "2.3.0"
    id("com.gradleup.shadow") version "9.3.0"
}

group = "ru.ruscrafting"
version = "0.6.17"
description = "Regenerate inactive wilderness chunks using the original terrain generator"

repositories {
    mavenCentral()
    maven("https://maven.playpro.com/") { content { includeGroup("net.coreprotect") } }
    maven("https://repo.rus-crafting.ru/grocermc/") { content { includeGroup("ru.ruscrafting.arc") } }
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://jitpack.io") { content { includeGroup("com.github.angeschossen") } }
    maven("https://maven.enginehub.org/repo/")
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }
kotlin { jvmToolchain(25) }

dependencies {
    implementation(kotlin("stdlib"))
    implementation("ru.ruscrafting.arc:arc-core:2.7.93")
    implementation("ru.ruscrafting.arc:arc-core-logging:2.7.93")
    implementation("ru.ruscrafting.arc:arc-core-paper:2.7.93")
    compileOnly("ru.ruscrafting.arc:arc-core-paper-api:2.7.93")
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    compileOnly("com.github.angeschossen:LandsAPI:7.25.4")
    compileOnly("com.sk89q.worldguard:worldguard-bukkit:7.0.16")
    compileOnly("com.sk89q.worldedit:worldedit-bukkit:7.3.18")
    compileOnly("net.coreprotect:coreprotect:23.2")
    testImplementation("net.coreprotect:coreprotect:23.2")
    testImplementation("io.kotest:kotest-runner-junit5:6.0.7")
    testImplementation("io.kotest:kotest-assertions-core:6.0.7")
    testImplementation("com.github.angeschossen:LandsAPI:7.25.4")
    testImplementation("io.mockk:mockk:1.14.7")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-testing:2.7.93")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-api:2.7.93")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    jvmArgs("-Djdk.attach.allowAttachSelf=true", "-XX:+EnableDynamicAgentLoading")
    maxParallelForks = 1
}
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
tasks.processResources {
    inputs.property("pluginVersion", project.version.toString())
    filesMatching("plugin.yml") { expand("version" to project.version) }
}
tasks.jar { archiveClassifier.set("plain") }
tasks.shadowJar {
    archiveClassifier.set("")
    mergeServiceFiles()
    exclude("ru/arc/paper/api/**")
    exclude("ru/arc/paper/sql/PaperSqlServiceProvider*.class")
    exclude("ru/arc/paper/sql/SharedPaperSqlService*.class")
    exclude("ru/arc/paper/redis/PaperRedisServiceProvider*.class")
    exclude("ru/arc/paper/redis/SharedPaperRedisService*.class")
    exclude("ru/arc/paper/metrics/PaperArcMetricsProvider*.class")
    exclude("ru/arc/paper/packet/PaperVisualPacketRuntime*.class")
    exclude("ru/arc/paper/display/PaperDisplayPassengerServiceProvider*.class")
    exclude("ru/arc/paper/runtime/PaperNativeCleanupServiceProvider*.class")
    exclude("ru/arc/paper/scene/PaperSceneObservationServiceProvider*.class")
    exclude("ru/arc/paper/scene/PaperSceneEntityInfoServiceProvider*.class")
    exclude("ru/arc/paper/schematics/**")
    exclude("org/bukkit/**", "io/papermc/**", "net/kyori/adventure/**", "org/slf4j/**")
}
tasks.assemble { dependsOn(tasks.shadowJar) }

// Keep the probe out of the production artifact and load the exact shadow JAR under test.
val paperProbeJar by tasks.registering(Jar::class) {
    archiveFileName.set("ArcRegenContainerProbe.jar")
    destinationDirectory.set(layout.buildDirectory.dir("paper-test"))
    from(sourceSets.test.get().output.classesDirs) { include("ru/arc/regen/PaperContainerProbe*.class") }
    from("src/test/paper/paper-plugin.yml")
}
tasks.register<Sync>("preparePaperProbe") {
    from(paperProbeJar, tasks.shadowJar, layout.buildDirectory.file("paper-e2e/ArcCore.jar"))
    into(layout.buildDirectory.dir("paper-test/plugins"))
}
