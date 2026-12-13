plugins {
    kotlin("jvm")
    application
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

application { mainClass.set("com.hongguotv.desktop.DesktopBridgeMainKt") }

tasks.register<Jar>("fatJar") {
    archiveFileName.set("desktop-bridge-all.jar")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes["Main-Class"] = application.mainClass.get()
        attributes["Multi-Release"] = "true"
    }
    from(sourceSets.main.get().output)
    val runtime = configurations.runtimeClasspath.get()
    dependsOn(runtime)
    from({ runtime.map { if (it.isDirectory) it else zipTree(it) } }) {
        // 依赖重打包后原签名失效，同一 fat JAR 只保留自己的 manifest。
        exclude("META-INF/MANIFEST.MF", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA", "META-INF/*.EC")
    }
}
