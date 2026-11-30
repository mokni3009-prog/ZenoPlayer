// Top-level build file for Zeno Player.
// v1.0.2 (P-023 — MASTER-REPORT §2.2): AGP 9.5.3, KSP 2.3.14,
// Gradle 9.9.3 (same as Zeno TV v1.0.6). AGP 9.3.1 is superseded.
// AGP 9 BUILT-IN KOTLIN (fix for failed CI run 46458566267):
// since AGP 9.0 applying `org.jetbrains.kotlin.android` is an
// ERROR ("no longer required for Kotlin support since AGP 9.0") —
// the plugin line (Kotlin 2.4.21 pin) is REMOVED from here and
// from app/build.gradle.kts, and the `kotlinOptions {}` block is
// removed too (KGP DSL, does not exist under built-in Kotlin;
// AGP derives the JVM target from compileOptions). The Kotlin
// version is now whatever KGP AGP 9.3.1 embeds (KSP 2.3.14
// supports KGP 2.3.20–2.4.x per kotlinlang.org; KGP 2.4.20–2.4.21
// is the tested range for AGP ≤ 9.3.1). KSP itself stays.
plugins {
    id("com.android.application") version "9.5.3" apply false
    id("com.google.devtools.ksp") version "2.3.14" apply false
}
