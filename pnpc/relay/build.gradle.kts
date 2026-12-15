import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

application {
    mainClass.set("pnpc.relay.MainKt")
}

dependencies {
    testImplementation(project(":core"))
    testImplementation("junit:junit:4.13.2")
}

// A single runnable jar: java -jar pnpc-relay-1.0.0.jar
tasks.register<Jar>("relayJar") {
    archiveFileName.set("pnpc-relay-1.0.0.jar")
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
    manifest { attributes["Main-Class"] = "pnpc.relay.MainKt" }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({ configurations.runtimeClasspath.get().filter { it.name.endsWith(".jar") }.map { zipTree(it) } })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/versions/**/module-info.class", "module-info.class")
}
