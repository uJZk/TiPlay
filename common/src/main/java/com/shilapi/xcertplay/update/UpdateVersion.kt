package com.shilapi.xcertplay.update

/** Semantic version precedence; build metadata does not affect update ordering. */
internal object UpdateVersion {
    private const val MAX_VERSION_LENGTH = 512
    private val VERSION = Regex(
        "^v?(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)" +
            "(?:-([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*))?" +
            "(?:\\+([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*))?$",
    )

    private data class Version(val core: List<String>, val prerelease: List<String>)

    private fun version(value: String): Version? {
        if (value.length > MAX_VERSION_LENGTH) return null
        val match = VERSION.matchEntire(value) ?: return null
        val pre = match.groupValues[4].takeIf { it.isNotEmpty() }?.split('.') ?: emptyList()
        if (pre.any { it.length > 1 && it[0] == '0' && it.all { char -> char in '0'..'9' } }) return null
        return Version(match.groupValues.subList(1, 4), pre)
    }

    /** Legacy numeric projection; null also covers values outside Kotlin's Int range. */
    internal fun parse(value: String): Triple<Int, Int, Int>? {
        val fields = version(value)?.core ?: return null
        return Triple(fields[0].toIntOrNull() ?: return null, fields[1].toIntOrNull() ?: return null,
            fields[2].toIntOrNull() ?: return null)
    }

    internal fun isPrerelease(value: String): Boolean = version(value)?.prerelease?.isNotEmpty() == true

    /** Null indicates either input is not a supported semantic version. */
    internal fun compare(left: String, right: String): Int? {
        val a = version(left) ?: return null
        val b = version(right) ?: return null
        for (i in 0..2) {
            val result = numericCompare(a.core[i], b.core[i])
            if (result != 0) return result
        }
        if (a.prerelease.isEmpty() || b.prerelease.isEmpty()) {
            return when {
                a.prerelease.isEmpty() && b.prerelease.isEmpty() -> 0
                a.prerelease.isEmpty() -> 1
                else -> -1
            }
        }
        for (i in 0 until minOf(a.prerelease.size, b.prerelease.size)) {
            val x = a.prerelease[i]
            val y = b.prerelease[i]
            val xNumeric = x.all { it in '0'..'9' }
            val yNumeric = y.all { it in '0'..'9' }
            val result = when {
                xNumeric && yNumeric -> numericCompare(x, y)
                xNumeric -> -1
                yNumeric -> 1
                else -> x.compareTo(y)
            }
            if (result != 0) return result
        }
        return a.prerelease.size.compareTo(b.prerelease.size)
    }

    private fun numericCompare(a: String, b: String): Int =
        a.length.compareTo(b.length).takeIf { it != 0 } ?: a.compareTo(b)

    internal fun isNewer(remote: String, installed: String): Boolean {
        if (version(remote) == null) return false
        return compare(remote, installed)?.let { it > 0 } ?: true
    }
}
