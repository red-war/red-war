// Everything about flows, accounts and the files of the game that doesn't depend on the platform
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions.jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
}

dependencies {
    // Android comes with it, the others have to add it
    compileOnly("org.json:json:20240303")
    // For flows. The newer versions need more of Java than old versions of Android have.
    implementation("org.snakeyaml:snakeyaml-engine:2.10")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
