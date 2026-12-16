package dev.wasmdroid.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import android.os.Build
import android.os.Process
import dev.wasmdroid.app.R
import dev.wasmdroid.app.engine.SQLITE_RELEASE
import dev.wasmdroid.app.engine.SQLITE_DIGEST

internal data class AndroidRunEvidence(
    val reference: String,
    val digest: String,
    val command: String,
    val abi: String,
    val setup: String,
    val androidVersion: String,
)

// Recorded on the physical arm64 Sony in docs/verification (2026-11-16 and 2026-11-29).
internal val androidRunEvidence = listOf(
    AndroidRunEvidence(SQLITE_RELEASE, SQLITE_DIGEST, "sqlite3", "arm64-v8a",
        "Offline SQL queries in memory and on a writable volume at /data, network disabled.", "15"),
    AndroidRunEvidence("wasmer.io/wasmer-examples/php-wcgi-starter@0.2.3",
        "sha256:40f3307aaea37adf56bc6eaf1d77bb212f4b5fcf094f19c0a9ad4505fd959b25",
        "php", "arm64-v8a", "Loopback WCGI with the bundled PHP page, plus GET and form POST to a read-only script volume.", "15"),
    AndroidRunEvidence("wasmer.io/python/python@3.13.20",
        "sha256:a9fa8202f1bf6a4eca8d31ee5f2b1970c8f45af5c5520cc954d28a133333d8e7",
        "python", "arm64-v8a", "Python -c with the bundled CPU benchmark, Cranelift.", "15"),
    AndroidRunEvidence("wasmer.io/wasmer/static-web-server@2.44.0",
        "sha256:1e84109da307837d8160d23a77c36403ab44f7ec0c592b1cfe4a5bd79c968e08",
        "static-web-server", "arm64-v8a", "Loopback HTTP at 127.0.0.1:8080 with a read-only document root at /public.", "15"),
)

internal fun processAbi(): String? =
    (if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS).firstOrNull()

internal fun testedConfiguration(reference: String, digest: String?, commands: Collection<String>, abi: String?): AndroidRunEvidence? =
    androidRunEvidence.firstOrNull { it.reference == reference && it.digest == digest && it.command in commands && it.abi == abi }

internal fun testedRegistryMatch(query: String): String? {
    val term = query.trim().replace(' ', '-').removePrefix("wasmer.io/")
    if (term.equals("sqlite3", ignoreCase = true)) return SQLITE_RELEASE
    return androidRunEvidence.map { it.reference }.firstOrNull { reference ->
        val release = reference.removePrefix("wasmer.io/")
        val packageName = release.substringBefore('@')
        term.equals(packageName.substringAfter('/'), ignoreCase = true) ||
            term.equals(packageName, ignoreCase = true) ||
            term.equals(release, ignoreCase = true)
    }
}

@Composable
internal fun AndroidTestedLabel(reference: String, digest: String?, commands: Collection<String>) {
    testedConfiguration(reference, digest, commands, processAbi())?.let { evidence ->
        Text(
            text = stringResource(R.string.registry_tested_on_android, evidence.abi, evidence.command, evidence.setup, evidence.androidVersion),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}
