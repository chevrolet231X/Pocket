import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import File
import java.net.URI
import java.security.MessageDigest

// phpMyAdmin: binary PHP statis (31,8 MB) dan arsip phpMyAdmin tidak
// di-commit ke repo. Gradle mengunduhnya saat build dari URL resmi
// yang dipin versinya, memverifikasi SHA-256, lalu menaruhnya di
// folder generated yang ikut dipaketkan ke APK.
val phpMyAdminGenDir = layout.buildDirectory.dir("generated/phpmyadmin")
val phpArchiveUrl =
  "https://dl.static-php.dev/static-php-cli/bulk/php-8.3.32-cli-linux-aarch64.tar.gz"
val phpArchiveSha256 =
  "4c29858ecfa30d93e854d17494f422b593afa6da8ec80ae979191e69604dc955"
val phpBinarySha256 =
  "fb6c16b09aac80f90d2ff450c00ad278bac172129ed61073bce6cd365277aae3"
val phpMyAdminAssetUrl =
  "https://files.phpmyadmin.net/phpMyAdmin/5.2.3/phpMyAdmin-5.2.3-english.tar.xz"
val phpMyAdminAssetSha256 =
  "6bc0a920df4397b6b25a088428697ccb7514b8f19eb02def5f193dd8f8256f57"

fun sha256Of(file: File): String {
  val digest = MessageDigest.getInstance("SHA-256")
  file.inputStream().use { input ->
    val buffer = ByteArray(64 * 1024)
    while (true) {
      val read = input.read(buffer)
      if (read <= 0) break
      digest.update(buffer, 0, read)
    }
  }
  return digest.digest().joinToString("") { "%02x".format(it) }
}

fun downloadVerified(url: String, sha256: String, dest: File) {
  if (dest.isFile && sha256Of(dest) == sha256) return
  dest.parentFile.mkdirs()
  val tmp = File(dest.parentFile, dest.name + ".download")
  URI(url).toURL().openStream().use { input ->
    tmp.outputStream().use { output -> input.copyTo(output) }
  }
  val actual = sha256Of(tmp)
  check(actual == sha256) {
    "SHA-256 tidak cocok untuk $url: dapat $actual, harusnya $sha256"
  }
  if (dest.exists()) dest.delete()
  check(tmp.renameTo(dest)) { "Gagal memindahkan hasil unduhan ke $dest" }
}

val downloadPhpMyAdminRuntime = tasks.register("downloadPhpMyAdminRuntime") {
  description = "Unduh PHP statis + phpMyAdmin (terverifikasi SHA-256) untuk dipaketkan ke APK"
  val genDir = phpMyAdminGenDir.get().asFile
  val libPhp = File(genDir, "jniLibs/arm64-v8a/libphp.so")
  val asset = File(genDir, "assets/phpmyadmin.tar.xz")
  outputs.files(libPhp, asset)
  doLast {
    downloadVerified(phpMyAdminAssetUrl, phpMyAdminAssetSha256, asset)
    if (!libPhp.isFile || sha256Of(libPhp) != phpBinarySha256) {
      val archive = File(genDir, "php-8.3.32-cli-linux-aarch64.tar.gz")
      downloadVerified(phpArchiveUrl, phpArchiveSha256, archive)
      val extractDir = File(genDir, "php-extract")
      extractDir.deleteRecursively()
      extractDir.mkdirs()
      project.copy {
        from(project.tarTree(project.resources.gzip(archive)))
        into(extractDir)
      }
      val php = File(extractDir, "php")
      check(php.isFile) { "Binary php tidak ditemukan di arsip $archive" }
      check(sha256Of(php) == phpBinarySha256) { "SHA-256 binary php tidak cocok" }
      libPhp.parentFile.mkdirs()
      php.copyTo(libPhp, overwrite = true)
      libPhp.setExecutable(true, false)
    }
  }
}

// preBuild dibuat AGP belakangan; configureEach aman dievaluasi sekarang.
tasks.configureEach {
  if (name == "preBuild") dependsOn(downloadPhpMyAdminRuntime)
}

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.pocketsamp"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.aistudio.pocketsamp.vqmzrk"
    minSdk = 24
    targetSdk = 36
    versionCode = 3
    versionName = "1.2"

    ndk {
      abiFilters += listOf("arm64-v8a", "armeabi-v7a")
    }

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
  packaging {
    jniLibs {
      useLegacyPackaging = true
    }
  }
  androidResources {
    // Arsip runtime sudah terkompresi XZ; jangan dikompresi ulang oleh AAPT
    // supaya aset tersimpan apa adanya dan bisa diverifikasi checker.
    noCompress += listOf("xz")
  }
  sourceSets {
    getByName("main") {
      // Hasil unduhan task downloadPhpMyAdminRuntime: libphp.so + aset phpmyadmin.tar.xz
      jniLibs.srcDir(phpMyAdminGenDir.get().dir("jniLibs").asFile)
      assets.srcDir(phpMyAdminGenDir.get().dir("assets").asFile)
    }
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.navigation.compose)
  // implementation(libs.androidx.room.ktx)
  // implementation(libs.androidx.room.runtime)
  // implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // implementation(libs.firebase.firestore)
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  // implementation(libs.logging.interceptor)
  // implementation(libs.moshi.kotlin)
  // implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
  implementation(libs.commons.compress)
  implementation(libs.tukaani.xz)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  // "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}
