plugins {
    application
}

group = "org.jtak"
version = providers.gradleProperty("jtakVersion").getOrElse("0.1.28")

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
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
