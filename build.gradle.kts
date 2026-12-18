plugins {
    java
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.21"
}

allprojects {
    version = "0.1.0"
    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
    }
}

configure(listOf(project(":nms:v26_1"), project(":nms:v26_3"))) {
    apply(plugin = "java")
    apply(plugin = "io.papermc.paperweight.userdev")
    java.toolchain.languageVersion.set(JavaLanguageVersion.of(25))
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(25)
        options.encoding = "UTF-8"
    }
}

java.toolchain.languageVersion.set(JavaLanguageVersion.of(25))
tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
    options.encoding = "UTF-8"
}

dependencies {
    paperweight.paperDevBundle("26.3.build.175-stable")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.4")
    testRuntimeOnly(project(":nms:v26_3"))
}

tasks.test {
    useJUnitPlatform()
    workingDir = temporaryDir
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("paper-plugin.yml") { expand("version" to project.version) }
}

val versionModules = listOf(":nms:v26_1", ":nms:v26_3")
tasks.jar {
    dependsOn(versionModules.map { "$it:classes" })
    from(versionModules.map { project(it).sourceSets.main.get().output })
}
