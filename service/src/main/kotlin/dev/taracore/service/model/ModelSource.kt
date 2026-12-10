package dev.taracore.service.model

/**
 * A model the user asked for by hand, once we have made sense of what they typed.
 *
 * Kept apart from the networking so the awkward part -- working out what a pasted
 * link actually means -- can be tested without a server.
 */
data class ModelSource(
    /** The URL to actually fetch, which is not always the one that was pasted. */
    val downloadUrl: String,
    val fileName: String,
    /** Registry id, derived from the file name and unique within the registry. */
    val id: String,
    /** A readable name, offered to the user as the default in the add dialog. */
    val suggestedName: String,
    /** The `owner/repo` this came from, when it came from Hugging Face. */
    val huggingFaceRepo: String? = null,
)

sealed interface ParsedModel {
    data class Ok(val source: ModelSource) : ParsedModel
    /** [reason] is shown to the user, so it says what to do, not what went wrong. */
    data class Rejected(val reason: String) : ParsedModel
}

/**
 * Turns whatever the user pasted into something downloadable.
 *
 * People paste the address bar, which on Hugging Face is a `/blob/` link to the file
 * *viewer* -- fetching that gives an HTML page, which then lands on disk as a .gguf
 * and fails to load with something unhelpful about a bad magic number. Rewriting it
 * to `/resolve/` is the single thing that makes "paste the link" actually work.
 */
object ModelSourceParser {

    /** `https://huggingface.co/<owner>/<repo>/blob|resolve/<ref>/<path>` */
    private val HUGGING_FACE = Regex(
        """^https://(?:www\.)?huggingface\.co/([^/\s]+/[^/\s]+)/(blob|resolve)/([^/\s]+)/(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private const val GGUF = ".gguf"

    fun parse(raw: String): ParsedModel {
        val input = raw.trim()
        if (input.isEmpty()) return ParsedModel.Rejected("Paste a link to a .gguf file.")

        if (input.startsWith("http://", ignoreCase = true)) {
            // Not pedantry: this is a multi-gigabyte binary that gets mapped straight
            // into the engine's address space, and over plaintext anything on the path
            // can replace it. There is no digest to catch that for a hand-added model.
            return ParsedModel.Rejected("Use an https:// link. Plain http is not secure enough for a model file.")
        }
        if (!input.startsWith("https://", ignoreCase = true)) {
            return ParsedModel.Rejected("That does not look like a link. Paste the https:// address of a .gguf file.")
        }

        val hf = HUGGING_FACE.find(input)
        val downloadUrl = if (hf != null) {
            val (repo, _, ref, path) = hf.destructured
            "https://huggingface.co/$repo/resolve/$ref/$path"
        } else {
            input
        }

        val fileName = fileNameOf(downloadUrl)
            ?: return ParsedModel.Rejected("That link has no file name on the end of it.")

        if (!fileName.endsWith(GGUF, ignoreCase = true)) {
            return ParsedModel.Rejected(
                "That is not a .gguf file. Tara Core runs GGUF models; on Hugging Face, " +
                    "open the Files tab and pick the .gguf you want."
            )
        }

        val stem = fileName.dropLast(GGUF.length)
        if (stem.isBlank()) return ParsedModel.Rejected("That link has no file name on the end of it.")

        return ParsedModel.Ok(
            ModelSource(
                downloadUrl = downloadUrl,
                fileName = fileName,
                id = slug(stem),
                suggestedName = prettyName(stem),
                huggingFaceRepo = hf?.destructured?.component1(),
            )
        )
    }

    /** The last path segment, with any query string or fragment taken off. */
    private fun fileNameOf(url: String): String? {
        val withoutFragment = url.substringBefore('#').substringBefore('?')
        val name = withoutFragment.trimEnd('/').substringAfterLast('/')
        return name.ifBlank { null }
    }

    /**
     * A registry id: lowercase, and safe both as a primary key and as a file name,
     * because the downloaded file is named `<id>.gguf`.
     */
    fun slug(text: String): String {
        val cleaned = text.lowercase()
            .map { if (it.isLetterOrDigit() || it == '.' || it == '_' || it == '-') it else '-' }
            .joinToString("")
            // Runs of dots collapse so no `..` can survive anywhere in the name. A
            // separator alone already makes traversal impossible, but the id is
            // concatenated into a path and this costs nothing.
            .replace(Regex("\\.{2,}"), ".")
            .replace(Regex("-{2,}"), "-")
            .trim('-', '.', '_')
        return cleaned.ifBlank { "model" }
    }

    /** Separators back to spaces, so `Qwen3.5-2B-Q4_K_M` reads as a name. */
    private fun prettyName(stem: String): String =
        stem.replace('_', ' ').replace('-', ' ').replace(Regex("\\s{2,}"), " ").trim()

    /**
     * [base], or `base-2`, `base-3`... until it is not in [taken].
     *
     * Two quantisations of one model share a stem often enough that this matters, and
     * silently overwriting the first download would be the worst way to handle it.
     */
    fun uniqueId(base: String, taken: Set<String>): String {
        if (base !in taken) return base
        var n = 2
        while ("$base-$n" in taken) n++
        return "$base-$n"
    }
}

/** What came of trying to add a model by hand. */
sealed interface AddModelResult {
    /**
     * [verified] is false when the host offered no digest to pin. The model will
     * still download; nothing will check it afterwards, and the user is told so.
     */
    data class Added(val id: String, val displayName: String, val verified: Boolean) : AddModelResult

    data class AlreadyPresent(val id: String, val displayName: String) : AddModelResult

    data class Rejected(val reason: String) : AddModelResult
}
