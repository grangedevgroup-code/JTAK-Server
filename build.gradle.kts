plugins {
    application
}

group = "org.jtak"
version = providers.gradleProperty("jtakVersion").getOrElse("0.1.67")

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
    testImplementation("com.code-intelligence:jazzer-junit:0.30.0")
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
    inputs.property("version", project.version)
    filesMatching("jtak-version.properties") {
        expand("version" to project.version)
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
    useJUnitPlatform()
    maxHeapSize = "1g"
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
