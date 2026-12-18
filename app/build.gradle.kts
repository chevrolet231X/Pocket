import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

// phpMyAdmin: binary PHP statis (31,8 MB) dan arsip phpMyAdmin tidak
// di-commit ke repo. Gradle mengunduhnya saat build dari URL resmi
// yang dipin versinya, memverifikasi SHA-256, lalu menaruhnya di
// folder generated yang ikut dipaketkan ke APK.
//
// Task-nya kelas abstrak dengan input/output terdeklarasi, bukan
// doLast yang menangkap variabel/fungsi script dan memanggil
// project.* saat eksekusi: gradle.properties mengaktifkan
// configuration cache, dan pola lama itu tidak kompatibel.
@DisableCachingByDefault(because = "Mengunduh dari jaringan; hasil diverifikasi SHA-256")
abstract class DownloadPhpMyAdminRuntimeTask : DefaultTask() {
  @get:Input
  abstract val phpArchiveUrl: Property<String>

  @get:Input
  abstract val phpArchiveSha256: Property<String>

  @get:Input
  abstract val phpBinarySha256: Property<String>

  @get:Input
  abstract val phpMyAdminAssetUrl: Property<String>

  @get:Input
  abstract val phpMyAdminAssetSha256: Property<String>

  @get:OutputFile
  abstract val libPhp: RegularFileProperty

  @get:OutputFile
  abstract val phpMyAdminAsset: RegularFileProperty

  @TaskAction
  fun run() {
    downloadVerified(
      phpMyAdminAssetUrl.get(),
      phpMyAdminAssetSha256.get(),
      phpMyAdminAsset.get().asFile,
    )
    val libPhpFile = libPhp.get().asFile
    if (!libPhpFile.isFile || sha256Of(libPhpFile) != phpBinarySha256.get()) {
      // libPhp = <genDir>/jniLibs/arm64-v8a/libphp.so
      val genDir = libPhpFile.parentFile.parentFile.parentFile
      val archive = File(genDir, "php-8.3.32-cli-linux-aarch64.tar.gz")
      downloadVerified(phpArchiveUrl.get(), phpArchiveSha256.get(), archive)
      extractPhpBinary(archive, libPhpFile)
      check(sha256Of(libPhpFile) == phpBinarySha256.get()) {
        "SHA-256 binary php tidak cocok"
      }
      libPhpFile.setExecutable(true, false)
    }
  }

  private fun sha256Of(file: File): String {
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

  private fun downloadVerified(url: String, sha256: String, dest: File) {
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

  // Arsip PHP yang dipin SHA-256-nya berisi tepat satu entri ustar
  // bernama "php", jadi ekstraksinya cukup membaca header tar
  // pertama dan menyalin isinya; tidak perlu project.tarTree yang
  // dilarang configuration cache saat task dieksekusi.
  private fun extractPhpBinary(archive: File, dest: File) {
    GZIPInputStream(archive.inputStream()).use { input ->
      val header = ByteArray(512)
      check(readFully(input, header) == header.size) { "Arsip php kosong: $archive" }
      val name = String(header, 0, 100, Charsets.UTF_8).trim('\u0000', ' ')
      check(name == "php") { "Entri pertama arsip php bukan 'php': '$name'" }
      val sizeText = String(header, 124, 12, Charsets.UTF_8).trim('\u0000', ' ')
      val size = sizeText.toLong(8)
      dest.parentFile.mkdirs()
      val tmp = File(dest.parentFile, dest.name + ".extract")
      tmp.outputStream().use { output ->
        val buffer = ByteArray(64 * 1024)
        var remaining = size
        while (remaining > 0) {
          val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
          check(read > 0) { "Arsip php terpotong di tengah binary" }
          output.write(buffer, 0, read)
          remaining -= read
        }
      }
      if (dest.exists()) dest.delete()
      check(tmp.renameTo(dest)) { "Gagal memindahkan binary php ke $dest" }
    }
  }

  private fun readFully(input: GZIPInputStream, buffer: ByteArray): Int {
    var total = 0
    while (total < buffer.size) {
      val read = input.read(buffer, total, buffer.size - total)
      if (read <= 0) break
      total += read
    }
    return total
  }
}

// Supervisor ptrace PHP (app/src/main/cpp/php_supervisor.c) harus
// berupa executable PIE sungguhan (entry _start dari
// crtbegin_dynamic), bukan shared library: target SHARED CMake
// memakai crtbegin_so tanpa _start, sehingga binary-nya mati
// SIGILL (exit 132) saat dieksekusi langsung — terbukti di
// perangkat 2026-12-18. Karena itu dikompilasi langsung dengan
// clang NDK sebagai executable ke folder jniLibs generated yang
// sama dengan libphp.so.
@DisableCachingByDefault(because = "Kompilasi native kecil, selalu dari sumber")
abstract class CompilePhpSupervisorTask : DefaultTask() {
  @get:org.gradle.api.tasks.InputFile
  abstract val sourceFile: RegularFileProperty

  @get:Input
  abstract val sdkDir: Property<String>

  @get:OutputFile
  abstract val outputFile: RegularFileProperty

  @TaskAction
  fun run() {
    val ndkDir = File(sdkDir.get(), "ndk")
    val clang = ndkDir.listFiles()
      ?.filter { it.isDirectory }
      ?.sortedByDescending { it.name }
      ?.firstNotNullOfOrNull { version ->
        File(
          version,
          "toolchains/llvm/prebuilt/linux-x86_64/bin/" +
            "aarch64-linux-android24-clang",
        ).takeIf { it.isFile }
      }
      ?: error("clang NDK aarch64 tidak ditemukan di $ndkDir")
    val out = outputFile.get().asFile
    out.parentFile.mkdirs()
    val process = ProcessBuilder(
      clang.absolutePath,
      "-O2",
      "-fPIE",
      "-pie",
      "-Wl,-z,max-page-size=16384",
      "-s",
      "-o", out.absolutePath,
      sourceFile.get().asFile.absolutePath,
    ).redirectErrorStream(true).start()
    val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
    check(process.waitFor() == 0) {
      "Kompilasi supervisor PHP gagal:\n$output"
    }
    check(out.isFile && out.length() > 0) {
      "Hasil kompilasi supervisor PHP kosong: $out"
    }
  }
}

val phpMyAdminGenDir = layout.buildDirectory.dir("generated/phpmyadmin")

val downloadPhpMyAdminRuntime =
  tasks.register<DownloadPhpMyAdminRuntimeTask>("downloadPhpMyAdminRuntime") {
    description =
      "Unduh PHP statis + phpMyAdmin (terverifikasi SHA-256) untuk dipaketkan ke APK"
    phpArchiveUrl.set(
      "https://dl.static-php.dev/static-php-cli/bulk/php-8.3.32-cli-linux-aarch64.tar.gz"
    )
    phpArchiveSha256.set(
      "4c29858ecfa30d93e854d17494f422b593afa6da8ec80ae979191e69604dc955"
    )
    phpBinarySha256.set(
      "fb6c16b09aac80f90d2ff450c00ad278bac172129ed61073bce6cd365277aae3"
    )
    phpMyAdminAssetUrl.set(
      "https://files.phpmyadmin.net/phpMyAdmin/5.2.3/phpMyAdmin-5.2.3-english.tar.xz"
    )
    phpMyAdminAssetSha256.set(
      "6bc0a920df4397b6b25a088428697ccb7514b8f19eb02def5f193dd8f8256f57"
    )
    libPhp.set(
      layout.buildDirectory.file("generated/phpmyadmin/jniLibs/arm64-v8a/libphp.so")
    )
    phpMyAdminAsset.set(
      layout.buildDirectory.file("generated/phpmyadmin/assets/phpmyadmin.tar.xz")
    )
  }

val compilePhpSupervisor =
  tasks.register<CompilePhpSupervisorTask>("compilePhpSupervisor") {
    description = "Kompilasi supervisor ptrace PHP (executable PIE arm64)"
    sourceFile.set(layout.projectDirectory.file("src/main/cpp/php_supervisor.c"))
    sdkDir.set(
      providers.environmentVariable("ANDROID_HOME")
        .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
        .orElse("/usr/local/lib/android/sdk")
    )
    outputFile.set(
      layout.buildDirectory.file(
        "generated/phpmyadmin/jniLibs/arm64-v8a/libphpsupervisor.so"
      )
    )
  }

// preBuild dibuat AGP belakangan; configureEach aman dievaluasi sekarang.
tasks.configureEach {
  if (name == "preBuild") {
    dependsOn(downloadPhpMyAdminRuntime)
    dependsOn(compilePhpSupervisor)
  }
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
