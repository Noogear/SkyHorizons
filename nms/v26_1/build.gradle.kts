dependencies {
    paperweight.paperDevBundle("26.1.2.build.74-stable")
    compileOnly(rootProject.sourceSets.main.get().output)
}

tasks.named("compileJava") {
    dependsOn(rootProject.tasks.named("compileJava"))
}
