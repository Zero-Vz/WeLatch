plugins { id("com.android.library") }

android {
    namespace = "com.silentguard.recallguard"
    compileSdk = 35

    defaultConfig { minSdk = 27 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets {
        getByName("main") {
            java.setSrcDirs(listOf("java"))
            assets.setSrcDirs(listOf("assets"))
        }
    }
}

dependencies {
    // Pine provides an Xposed-compatible Java API and supplies the ART hook backend.
    implementation("top.canyie.pine:core:0.3.0")
    implementation("top.canyie.pine:xposed:0.3.0")
}
