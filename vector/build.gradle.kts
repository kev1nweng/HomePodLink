import java.util.Properties

plugins { id("com.android.application") }
// App 和模块必须用同一个密钥签名，否则模块会拒绝 App 的请求。
val keystore = rootProject.file("keystore.properties").takeIf { it.exists() }
    ?.let { file -> Properties().apply { file.inputStream().use(::load) } }

android {
    namespace = "io.github.kev1nweng.homepodlink.vector"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    enableKotlin = false
    defaultConfig {
        applicationId = "io.github.kev1nweng.homepodlink.vector"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }
    keystore?.let { k ->
        signingConfigs.create("release") {
            storeFile = rootProject.file(k.getProperty("storeFile"))
            storePassword = k.getProperty("storePassword")
            keyAlias = k.getProperty("keyAlias")
            keyPassword = k.getProperty("keyPassword")
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("release")
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies { compileOnly("io.github.libxposed:api:102.0.0") }
