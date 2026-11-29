package dev.wasmdroid.app.ui

import dev.wasmdroid.app.engine.selectableRunner

import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

internal fun parseRegistryReleaseDate(value: Any?): Instant? {
    if (value !is String || value.getOrNull(4) != '-') return null
    return try {
        // Android 9's ISO instant parser accepts UTC but rejects numeric offsets.
        OffsetDateTime.parse(value).toInstant()
    } catch (_: DateTimeParseException) {
        null
    }
}

internal fun orderRegistryResults(
    rows: List<RegistrySearchRow>,
    order: RegistrySearchOrder,
    abi: String? = processAbi(),
): List<RegistrySearchRow> {
    val testedFirst = compareByDescending<RegistrySearchRow> {
        !it.incompatible && testedConfiguration(it.reference, it.digest, it.commandRunners.filterValues(::selectableRunner).keys, abi) != null
    }
    val comparator = when (order) {
        RegistrySearchOrder.Registry -> testedFirst
        RegistrySearchOrder.NewestRelease -> testedFirst.thenByDescending { it.releasedAt }
    }
    // Equal dates keep their original Wasmer order across the loaded pages.
    return rows.sortedWith(comparator)
}
