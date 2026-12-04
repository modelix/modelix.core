package org.modelix

import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

const val MODELIX_JDK_VERSION = 17
val MODELIX_JVM_TARGET = JvmTarget.JVM_17

// MPS 2025.1 bundles the Kotlin stdlib 2.1, and the plugins run with the stdlib bundled with MPS.
val MODELIX_KOTLIN_API_VERSION = KotlinVersion.KOTLIN_2_1
