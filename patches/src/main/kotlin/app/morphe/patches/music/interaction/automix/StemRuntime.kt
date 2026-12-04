/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.interaction.automix

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.listApkEntries
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml
import app.morphe.util.inputStreamFromBundledResource

private val ONNX_RUNTIME_LIBRARIES = listOf("libonnxruntime.so", "libonnxruntime4j_jni.so")
private val ONNX_RUNTIME_ABIS = setOf("arm64-v8a", "x86_64")

/**
 * Copies the ONNX Runtime native libraries into the APK for the AutoMix stem separation.
 * The Java API is part of the music extension and loads them with System.loadLibrary.
 */
internal fun installStemRuntime() {
    val apkAbis = listApkEntries("lib/").mapNotNull { path ->
        val parts = path.split('/')
        if (parts.size == 3 && parts[0] == "lib" && parts[2].endsWith(".so")) parts[1] else null
    }.toSet()
    val abis = apkAbis.intersect(ONNX_RUNTIME_ABIS)
    if (abis.isEmpty()) throw PatchException("Stem separation needs an arm64-v8a or x86_64 APK")

    // Resolve all inputs before changing the APK.
    val payloads = abis.flatMap { abi ->
        ONNX_RUNTIME_LIBRARIES.map { name ->
            val bytes = inputStreamFromBundledResource("automix/onnxruntime", "$abi/$name")
                ?.use { it.readBytes() }
                ?: throw PatchException("Missing ONNX Runtime library $abi/$name in the patch bundle")
            "lib/$abi/$name" to bytes
        }
    }

    payloads.forEach { (path, bytes) ->
        resourceFile(path, copy = false).apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
    }

    resourceXml("AndroidManifest.xml").use { manifest ->
        // Copied as APK files, extraction lets System.loadLibrary find them even if compressed.
        manifest.elements("application").first().setAttribute("android:extractNativeLibs", "true")
    }
}
