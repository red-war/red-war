// The program for Windows, which has several accounts open at the same time. Each game is a process of its own, see native/windows.
import org.gradle.internal.os.OperatingSystem
import java.util.Properties

plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions.jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
}

application {
    mainClass = "com.redwar.desktop.MainKt"
}

dependencies {
    implementation(project(":core"))
    implementation("org.json:json:20240303")
    implementation("com.formdev:flatlaf:3.8")
    implementation("com.formdev:flatlaf-extras:3.8")
    implementation("com.fifesoft:rsyntaxtextarea:4.1.0")
    testImplementation("junit:junit:4.13.2")
}

val programName = "红警多开"
val gameVersion = "${property("gameVersion")}"
val programVersion = "$gameVersion${findProperty("versionSuffix") ?: ""}"

/** Made by native/build.sh. */
val window = file("src/main/window/游戏窗口.exe")

tasks.named<JavaExec>("run") {
    systemProperty("redwar.window", window.path)
}

/** Makes a folder with the program and all that it needs, including Java. It can be put anywhere. */
val packageProgram by tasks.registering(Exec::class) {
    group = "distribution"
    description = "Makes the program for Windows, in build/package"
    val libraries = tasks.installDist.map { it.destinationDir.resolve("lib") }
    val icon = rootProject.file("native/windows/icon.ico")
    val target = layout.buildDirectory.dir("package").get().asFile
    val launcher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(17) }
    inputs.files(libraries, window, icon)
    inputs.property("version", programVersion)
    outputs.dir(target)
    onlyIf { OperatingSystem.current().isWindows }

    // The memory that a flow or a download has needed goes back to the system soon, since the program can stay open for days
    val javaOptions = listOf(
        "-Xms32m", "-Xmx512m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:MinHeapFreeRatio=10", "-XX:MaxHeapFreeRatio=20",
        "-Dfile.encoding=UTF-8", "-Dredwar.version=$programVersion",
    )
    // What jdeps finds in the libraries, along with the cryptography that connections to the game's server need
    val modules = "java.desktop,java.logging,java.prefs,jdk.management,jdk.crypto.ec,jdk.charsets,jdk.unsupported"
    doFirst {
        check(window.isFile) { "There's no ${window.name} yet: native/build.sh windows" }
        delete(target)
        executable = launcher.get().metadata.installationPath.file("bin/jpackage.exe").asFile.path
        args("--type", "app-image", "--dest", target.path, "--name", programName, "--icon", icon.path)
        // It has to be a plain number there
        args("--app-version", gameVersion, "--vendor", "RedWar", "--description", programName)
        args("--input", libraries.get().path, "--main-jar", "desktop.jar", "--main-class", application.mainClass.get())
        args("--add-modules", modules, "--jlink-options", "--strip-debug --no-header-files --no-man-pages --compress=2")
        javaOptions.forEach { args("--java-options", it) }
    }
    doLast {
        copy {
            from(window)
            into(target.resolve(programName))
        }
    }
}

/** Makes a single file that installs the program. Inno Setup 6 can be anywhere if local.properties has its folder as inno.dir. */
tasks.register<Exec>("packageInstaller") {
    group = "distribution"
    description = "Makes the installer of the program for Windows, in build/installer"
    val local = Properties().apply { rootProject.file("local.properties").takeIf { it.isFile }?.reader()?.use(::load) }
    val target = layout.buildDirectory.dir("installer").get().asFile
    inputs.files(packageProgram, "installer")
    inputs.property("version", programVersion)
    outputs.dir(target)
    executable = "${local.getProperty("inno.dir") ?: "C:/Program Files (x86)/Inno Setup 6"}/ISCC.exe"
    args("/Qp", "/DGameVersion=$gameVersion", "/DProgramVersion=$programVersion")
    args("/DProgramFolder=${layout.buildDirectory.dir("package/$programName").get().asFile}", "/O$target", file("installer/setup.iss"))
    doFirst { delete(target) }
}
