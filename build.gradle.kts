import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.bundling.Zip

plugins {
    kotlin("multiplatform") version "2.1.20"
    kotlin("plugin.serialization") version "2.1.20"
    id("com.android.library") version "8.7.3"
    `maven-publish`
}

group = "com.yume"
version = "0.2.1"

kotlin {
    androidTarget {
        publishLibraryVariants("release")
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        val jvmAndroidMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                implementation("org.jmdns:jmdns:3.5.12")
            }
        }
        jvmMain.get().dependsOn(jvmAndroidMain)
        androidMain.get().dependsOn(jvmAndroidMain)

        commonMain.dependencies {
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
        }

        jvmMain.dependencies {
            implementation("org.xerial:sqlite-jdbc:3.54.1.0")
            implementation("io.ktor:ktor-server-core-jvm:3.1.1")
            implementation("io.ktor:ktor-server-netty-jvm:3.1.1")
            implementation("io.ktor:ktor-server-content-negotiation-jvm:3.1.1")
            implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:3.1.1")
            implementation("io.ktor:ktor-server-websockets-jvm:3.1.1")
        }

        androidMain.dependencies {
            implementation("org.nanohttpd:nanohttpd:2.3.1")
        }

        androidInstrumentedTest.dependencies {
            implementation(kotlin("test"))
            implementation("androidx.test:runner:1.6.2")
            implementation("androidx.test.ext:junit:1.2.1")
        }
    }
}

val releaseMavenDirectory = layout.buildDirectory.dir("release-maven")

publishing {
    repositories {
        maven {
            name = "releaseBundle"
            url = uri(releaseMavenDirectory)
        }
    }
}

tasks.register<Zip>("releaseMavenZip") {
    group = "build"
    dependsOn("publishAllPublicationsToReleaseBundleRepository")
    from(releaseMavenDirectory)
    archiveBaseName.set("yumeCore-maven")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.register<JavaExec>("runHost") {
    group = "application"
    dependsOn("jvmJar")
    classpath = files(tasks.named("jvmJar")) + configurations["jvmRuntimeClasspath"]
    mainClass.set("com.yume.core.host.MainKt")
    if (System.getProperty("os.name").startsWith("Windows")) {
        jvmArgs("-Djava.net.preferIPv4Stack=true")
    }
}

tasks.register<Jar>("hostJar") {
    group = "build"
    dependsOn("jvmJar")
    archiveFileName.set("yumeCoreHost.jar")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes["Main-Class"] = "com.yume.core.host.MainKt"
    }
    from(kotlin.jvm().compilations.getByName("main").output.allOutputs)
    from(configurations["jvmRuntimeClasspath"].map { if (it.isDirectory) it else zipTree(it) })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}

android {
    namespace = "com.yume.core"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
