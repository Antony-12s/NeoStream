package com.neostream.app.updater

/** Minimal semantic version (major.minor.patch) parsed from tags such as "v1.0.10" or "1.2". */
data class SemVer(val major: Int, val minor: Int, val patch: Int) : Comparable<SemVer> {

    override fun compareTo(other: SemVer): Int =
        compareValuesBy(this, other, SemVer::major, SemVer::minor, SemVer::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val PATTERN = Regex("""(\d+)\.(\d+)(?:\.(\d+))?""")

        /** Strips a leading "v"/"V" (and any prefix like "NeoStream-v") and parses numeric parts. */
        fun parse(raw: String?): SemVer? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            val match = PATTERN.find(text) ?: return null
            val (maj, min, pat) = match.destructured
            return runCatching {
                SemVer(maj.toInt(), min.toInt(), pat.ifEmpty { "0" }.toInt())
            }.getOrNull()
        }

        /** True when [candidate] is strictly newer than [current]; false if either is unparsable. */
        fun isNewer(candidate: String?, current: String?): Boolean {
            val a = parse(candidate) ?: return false
            val b = parse(current) ?: return false
            return a > b
        }
    }
}
