plugins {
    application
}

group = "org.jtak"
version = providers.gradleProperty("jtakVersion")
    .orElse(providers.fileContents(layout.projectDirectory.file("VERSION")).asText.map { it.trim() })
    .get()

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val fuzz: SourceSet = sourceSets.create("fuzz") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}

dependencies {
    "fuzzImplementation"(platform("org.junit:junit-bom:6.1.3"))
    "fuzzImplementation"("org.junit.jupiter:junit-jupiter")
    "fuzzImplementation"("com.code-intelligence:jazzer-junit:0.30.0")
    "fuzzRuntimeOnly"("org.junit.platform:junit-platform-launcher")
}

tasks.register<Test>("fuzzTest") {
    description = "Runs the fuzz targets over their saved inputs, or fuzzes one target when JAZZER_FUZZ is set."
    group = "verification"
    testClassesDirs = fuzz.output.classesDirs
    classpath = fuzz.runtimeClasspath
    useJUnitPlatform()
    maxHeapSize = "1g"
}

application {
    mainClass = "org.jtak.Main"
    applicationName = "jtak"
}

tasks.startScripts {
    enabled = false
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 21
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial", "-Werror"))
}

tasks.processResources {
    val jtakVersion = project.version.toString()
    inputs.property("version", jtakVersion)
    filesMatching("jtak-version.properties") {
        expand("version" to jtakVersion)
    }
}

tasks.jar {
    archiveFileName = "jtak-server.jar"
    manifest {
        attributes(
            "Main-Class" to "org.jtak.Main",
            "Implementation-Version" to project.version,
        )
    }
}

tasks.test {
    useJUnitPlatform {
        excludeTags("load")
    }
    maxHeapSize = "1g"
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
    // CI spreads the test classes over several computers, each of which runs one part, such as 2/3.
    System.getenv("JTAK_TEST_PART")?.let { chosen ->
        val (part, parts) = chosen.split("/").map(String::toInt)
        inputs.property("part", chosen)
        exclude { !it.isDirectory && it.name.substringBefore('.').substringBefore('$').hashCode().mod(parts) != part - 1 }
    }
    systemProperty("junit.jupiter.execution.timeout.default", "3 m")
    systemProperty("junit.jupiter.execution.timeout.thread.mode.default", "SEPARATE_THREAD")
    systemProperty("junit.jupiter.execution.timeout.threaddump.enabled", "true")
    testLogging {
        if (System.getenv("CI") != null) {
            events("started", "failed", "standard_error")
        } else {
            events("failed")
        }
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

tasks.register<Test>("loadTest") {
    description = "Runs the load test: -Djtak.load.clients and -Djtak.load.seconds set its size."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("load")
    }
    maxHeapSize = "4g"
    for (name in listOf("jtak.load.clients", "jtak.load.seconds")) {
        System.getProperty(name)?.let { systemProperty(name, it) }
    }
    testLogging {
        showStandardStreams = true
    }
}
