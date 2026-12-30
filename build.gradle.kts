// Android Sensor Lab - root build file.
// Versions are pinned to the toolchain already verified by 00_EnvironmentTest.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
