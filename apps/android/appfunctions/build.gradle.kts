plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.noahwallet.appfunctions"
    compileSdk = 37

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { allWarningsAsErrors.set(true) }
}

dependencies {
    api(libs.appfunctions)
    implementation(libs.kotlinx.coroutines.android)
    ksp(libs.appfunctions.compiler)
    constraints {
        // Align with the version already verified in gradle/verification-metadata.xml (used by :app).
        implementation("androidx.concurrent:concurrent-futures:1.2.0")
    }
}
