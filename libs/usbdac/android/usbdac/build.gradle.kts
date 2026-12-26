import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("com.android.library")
}

android {
    namespace = "dev.usbdac"
    compileSdk = 37
    ndkVersion = "30.0.16248370"

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // R8 must keep the JNI surface of libusbdac.so: the native code looks
        // these classes and methods up by name.
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // Pure-logic tests may reach android.util.Log; return defaults instead of throwing.
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    // Every public declaration states its visibility and type, and is documented.
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // Keep the published metadata readable by consumers on an older Kotlin.
        languageVersion.set(KotlinVersion.KOTLIN_2_2)
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
    }
}

dependencies {
    compileOnly("androidx.annotation:annotation:1.9.1")
    // StateFlow, SharedFlow and Flow are part of the public API.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    // The JVM has no org.json; Android supplies it at runtime.
    testImplementation("org.json:json:20260814")
}
