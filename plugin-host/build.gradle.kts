plugins {
    java
}

group = "org.jtak"
version = rootProject.version

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

val protobufVersion = "4.36.2"

val protoc: Configuration = configurations.create("protoc")

fun protocClassifier(): String {
    val os = System.getProperty("os.name").lowercase()
    val arm = System.getProperty("os.arch").lowercase().let { it == "aarch64" || it == "arm64" }
    return when {
        os.contains("win") -> "windows-x86_64"
        os.contains("mac") -> if (arm) "osx-aarch_64" else "osx-x86_64"
        else -> if (arm) "linux-aarch_64" else "linux-x86_64"
    }
}

dependencies {
    implementation(project(":"))
    implementation("com.google.protobuf:protobuf-java:$protobufVersion")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.0")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.23.0")
    implementation("org.yaml:snakeyaml:2.7")
    implementation("org.dom4j:dom4j:2.2.0")
    implementation("org.locationtech.jts:jts-core:1.20.0")
    implementation("com.googlecode.json-simple:json-simple:1.1.1") {
        exclude(group = "junit")
    }
    implementation("org.slf4j:slf4j-api:2.0.20")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.20")
    protoc("com.google.protobuf:protoc:$protobufVersion:${protocClassifier()}@exe")
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val protoDir = layout.projectDirectory.dir("src/main/proto")
val generatedDir = layout.buildDirectory.dir("generated/proto")

val generateProto = tasks.register<Exec>("generateProto") {
    inputs.dir(protoDir)
    inputs.files(protoc)
    outputs.dir(generatedDir)
    doFirst {
        val exe = protoc.singleFile
        exe.setExecutable(true)
        val out = generatedDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        val files = protoDir.asFile.listFiles { f -> f.name.endsWith(".proto") }!!.map { it.absolutePath }.sorted()
        commandLine(listOf(exe.absolutePath, "--proto_path=${protoDir.asFile.absolutePath}", "--java_out=${out.absolutePath}") + files)
    }
}

sourceSets.main {
    java.srcDir(generatedDir)
}

tasks.compileJava {
    dependsOn(generateProto)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 21
}

tasks.jar {
    archiveFileName = "jtak-plugin-host.jar"
    manifest {
        attributes(
            "Main-Class" to "org.jtak.pluginhost.Launcher",
            "Implementation-Version" to project.version,
        )
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    dependsOn(configurations.runtimeClasspath)
    from({
        configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) }
    }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/MANIFEST.MF", "module-info.class", "META-INF/versions/*/module-info.class")
    }
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "1g"
    systemProperty("org.slf4j.simpleLogger.log.org.jtak.pluginhost", "debug")
    providers.gradleProperty("officialSdk").orNull?.let { systemProperty("jtak.officialSdk", it) }
}
