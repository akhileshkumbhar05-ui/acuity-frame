import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.acuityframe.app"
    compileSdk = 35
    androidResources.noCompress += "tflite"

    defaultConfig {
        applicationId = "com.acuityframe.app"
        minSdk = 26
        targetSdk = 35
        versionCode = providers.gradleProperty("acuityVersionCode").map(String::toInt).getOrElse(2)
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val depthModelUrl = "https://github.com/isl-org/MiDaS/releases/download/v2_1/model_opt.tflite"
val depthModelSha256 = "93d871071edff1218973ce25ee27ce95ccd20450c70a55e1b89efa3f5a772cdd"
val depthAssets = layout.buildDirectory.dir("generated/depthAssets")
val downloadDepthModel = tasks.register("downloadDepthModel") {
    val destination = depthAssets.map { it.file("midas-v2.1-small.tflite") }
    inputs.properties(mapOf("url" to depthModelUrl, "sha256" to depthModelSha256))
    outputs.file(destination)
    doLast {
        val model = destination.get().asFile
        model.parentFile.mkdirs()
        val pending = model.resolveSibling("${model.name}.download")
        val expectedBytes = 66_338_288L
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val connection = URI(depthModelUrl).toURL().openConnection().apply {
                connectTimeout = 20_000
                readTimeout = 30_000
            }
            val received = connection.getInputStream().use { input ->
                pending.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var count = 0L
                    while (true) {
                        val length = input.read(buffer)
                        if (length < 0) break
                        count += length
                        check(count <= expectedBytes) { "MiDaS model exceeded its expected size" }
                        digest.update(buffer, 0, length)
                        output.write(buffer, 0, length)
                    }
                    count
                }
            }
            check(received == expectedBytes && digest.digest().joinToString("") { "%02x".format(it) } == depthModelSha256) {
                "MiDaS model failed its pinned size or SHA-256 check"
            }
            Files.move(
                pending.toPath(),
                model.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            pending.delete()
        }
    }
}
android.sourceSets.named("main") { assets.srcDir(depthAssets) }
tasks.named("preBuild") { dependsOn(downloadDepthModel) }

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val cameraX = "1.4.2"
    implementation("androidx.activity:activity:1.9.3")
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    implementation("androidx.camera:camera-video:$cameraX")
    implementation("com.google.ai.edge.litert:litert:1.4.2")
    implementation("com.google.ar:core:1.48.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")

    testImplementation("junit:junit:4.13.2")
}
