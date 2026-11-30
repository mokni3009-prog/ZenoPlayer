// Top-level build file for Zeno Player.
// v1.0.2: AGP 9.3.1, Kotlin 2.4.21, KSP 2.3.14 (latest — KSP versioning
// is independent of Kotlin since 2.3.0; KSP 2.3.14 supports KGP
// 2.3.20–2.4.x per kotlinlang.org; there is no KSP "2.4.x" release).
plugins {
    id("com.android.application") version "9.3.1" apply false
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
    id("com.google.devtools.ksp") version "2.3.14" apply false
}
