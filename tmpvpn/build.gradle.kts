plugins { alias(libs.plugins.android.application) }
android {
    namespace = "tmp.vpn"
    compileSdk = 36
    defaultConfig { applicationId = "tmp.vpn"; minSdk = 26; targetSdk = 34; versionCode = 1; versionName = "1" }
}
