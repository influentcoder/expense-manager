buildscript {
    // AGP bundles its own Kotlin; pin it to the version the Compose compiler plugin uses.
    dependencies { classpath(libs.kotlin.gradle) }
}
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
}
