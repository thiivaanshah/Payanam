//  SPDX-FileCopyrightText: 2026 Aravinth-Earth
//  SPDX-License-Identifier: AGPL-3.0-or-later
// Fork-only module: Cave sync engine (docs/sync/DESIGN.md). Plain JVM, so Android and desktop share it.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.truth)
    // The real Payanam DDL (generated from the Room export) and the desktop JDBC driver.
    testImplementation(project(":core:database-jvm"))
    testImplementation(libs.sqlcipher.jvm.jdbc)
    testRuntimeOnly(
        when (rootProject.extra["payanamNativePlatform"] as String) {
            "linux-x64" -> libs.sqlcipher.jvm.linux.x64
            "windows-x64" -> libs.sqlcipher.jvm.windows.x64
            else -> error("Unhandled native platform")
        },
    )
}
