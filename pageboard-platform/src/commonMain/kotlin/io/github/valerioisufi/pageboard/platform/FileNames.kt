package io.github.valerioisufi.pageboard.platform

/**
 * The names of the files the applications propose (the exports of the notes, the recordings of
 * the lectures), valid on every system they run on: Windows, macOS, Linux, Android and iOS (see
 * `docs/plans/reliability-fixes.md`).
 */
public object FileNames {
    /**
     * [name] (without its extension) as a file name valid everywhere: the characters a system
     * forbids (`/ \ : * ? " < > |`) and the control characters replaced by `_`, the spaces around
     * it and the dots at its end left out (Windows drops them), the names Windows reserves for its
     * devices (`CON`, `NUL`, `COM1`… with any extension) followed by `_`, and at most
     * [MAX_LENGTH] characters. [fallback] when nothing is left.
     */
    public fun sanitize(name: String, fallback: String = "Untitled"): String {
        val replaced = name.map { if (it in FORBIDDEN || it.code < 0x20 || it.code == 0x7f) '_' else it }.joinToString("")
        var clean = replaced.trim().trimEnd('.', ' ')
        if (clean.length > MAX_LENGTH) clean = clean.take(MAX_LENGTH).trimEnd('.', ' ')
        if (clean.isEmpty()) return fallback
        val stem = clean.substringBefore('.').trimEnd(' ')
        return if (stem.uppercase() in RESERVED) "${stem}_${clean.substring(stem.length)}" else clean
    }

    /** The longest name [sanitize] gives, leaving room for an extension and a number within the 255 of the systems. */
    public const val MAX_LENGTH: Int = 200

    /** The characters one of the systems forbids in a name. */
    private const val FORBIDDEN = "/\\:*?\"<>|"

    /** The names of the devices of Windows, refused as names of files whatever their extension. */
    private val RESERVED: Set<String> = buildSet {
        addAll(listOf("CON", "PRN", "AUX", "NUL"))
        for (i in 0..9) {
            add("COM$i")
            add("LPT$i")
        }
        addAll(listOf("COM¹", "COM²", "COM³", "LPT¹", "LPT²", "LPT³"))
    }
}
