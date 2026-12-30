import java.net.URI
import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) { FileInputStream(keystorePropsFile).use { load(it) } }
}

android {
    ndkVersion = "27.2.12479018"
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    namespace = "com.sensorlab.android"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.sensorlab.android"
        minSdk = 26
        targetSdk = 37
        versionCode = 27
        versionName = "2.0.0-beta1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        fun httpsEndpoint(property: String): String {
            val value = providers.gradleProperty(property).orElse("").get().trim()
            if (value.isNotEmpty()) {
                val endpoint = URI(value)
                require(endpoint.scheme == "https" && endpoint.host != null &&
                    endpoint.userInfo == null && endpoint.query == null && endpoint.fragment == null &&
                    value.none { it == '"' || it == '\\' }) {
                    "$property must be an HTTPS URL"
                }
            }
            return value
        }
        buildConfigField("String", "ACCOUNT_API_BASE", "\"${httpsEndpoint("sensorlab.accountApiBase")}\"")
        buildConfigField("String", "UPDATE_MANIFEST_URL", "\"${httpsEndpoint("sensorlab.updateManifestUrl")}\"")
    }

    /**
     * 双发行（edition）：
     * - offline：清单不含任何网络权限，账号 / 云能力关闭（隐私敏感、离网场景），LAN_ENABLED=false；
     * - online ：仅此 flavor 声明 INTERNET / ACCESS_NETWORK_STATE，启用账号登录、在线授权校验与
     *            B 通道局域网传输（LAN_ENABLED=true，前台服务类型 dataSync）。
     * applicationId / versionCode / versionName 保持一致，仅 versionName 带发行后缀。
     */
    flavorDimensions += "edition"
    productFlavors {
        create("offline") {
            dimension = "edition"
            versionNameSuffix = "-offline"
            buildConfigField("Boolean", "ACCOUNT_ENABLED", "false")
            // B 通道局域网传输需要网络/前台服务权限，离线版完全关闭，绝不启动任何 socket。
            buildConfigField("Boolean", "LAN_ENABLED", "false")
        }
        create("online") {
            dimension = "edition"
            versionNameSuffix = "-online"
            buildConfigField("Boolean", "ACCOUNT_ENABLED", "true")
            buildConfigField("Boolean", "LAN_ENABLED", "true")
        }
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        // ACCOUNT_ENABLED / ACCOUNT_API_BASE are flavor-scoped BuildConfig fields.
        buildConfig = true
    }
    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
        }
    }
    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
