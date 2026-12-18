dependencies {
    paperweight.paperDevBundle("26.3.build.175-stable")
    compileOnly(rootProject.sourceSets.main.get().output)
}

tasks.named("compileJava") {
    dependsOn(rootProject.tasks.named("compileJava"))
}
