plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 }
}

dependencies {
    // The app supplies tink-android, which has the same classes; shipping both would clash.
    compileOnly(libs.tink.jvm)
    testImplementation(libs.tink.jvm)

    implementation(libs.bouncycastle)
    api(libs.serialization.json)
    testImplementation(libs.junit)
}
