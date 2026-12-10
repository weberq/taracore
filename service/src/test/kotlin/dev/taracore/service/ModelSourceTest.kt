package dev.taracore.service

import dev.taracore.service.model.ModelSourceParser
import dev.taracore.service.model.ParsedModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelSourceTest {

    private fun ok(url: String) =
        (ModelSourceParser.parse(url) as ParsedModel.Ok).source

    private fun rejected(url: String) =
        (ModelSourceParser.parse(url) as ParsedModel.Rejected).reason

    // The whole point of the feature: people paste what is in the address bar, and
    // on Hugging Face that is the file viewer, not the file.
    @Test
    fun `a blob link is rewritten to a download link`() {
        val s = ok("https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/blob/main/Qwen3.5-2B-Q4_K_M.gguf")
        assertEquals(
            "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf",
            s.downloadUrl,
        )
        assertEquals("unsloth/Qwen3.5-2B-GGUF", s.huggingFaceRepo)
    }

    @Test
    fun `a resolve link is left alone`() {
        val url = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf"
        assertEquals(url, ok(url).downloadUrl)
    }

    @Test
    fun `a branch other than main is preserved`() {
        val s = ok("https://huggingface.co/acme/thing-GGUF/blob/v2/model-Q4_K_M.gguf")
        assertEquals("https://huggingface.co/acme/thing-GGUF/resolve/v2/model-Q4_K_M.gguf", s.downloadUrl)
    }

    @Test
    fun `a direct link from anywhere else is accepted as-is`() {
        val url = "https://example.org/models/my-model.gguf"
        val s = ok(url)
        assertEquals(url, s.downloadUrl)
        assertNull(s.huggingFaceRepo)
    }

    @Test
    fun `query strings do not confuse the file name`() {
        val s = ok("https://example.org/d/my-model.gguf?token=abc&x=1")
        assertEquals("my-model.gguf", s.fileName)
        // The URL itself keeps the query: it may well be what authorises the fetch.
        assertTrue(s.downloadUrl.endsWith("?token=abc&x=1"))
    }

    @Test
    fun `plain http is refused`() {
        assertTrue(rejected("http://example.org/m.gguf").contains("https"))
    }

    @Test
    fun `a link that is not a gguf is refused`() {
        assertTrue(rejected("https://huggingface.co/unsloth/Qwen3.5-2B-GGUF").contains("GGUF"))
        assertTrue(rejected("https://example.org/model.safetensors").contains("GGUF"))
    }

    @Test
    fun `empty input is refused`() {
        assertTrue(rejected("   ").isNotEmpty())
    }

    @Test
    fun `surrounding whitespace is tolerated`() {
        // Pasting from a browser or a chat message picks up newlines routinely.
        val s = ok("  https://example.org/m.gguf\n")
        assertEquals("https://example.org/m.gguf", s.downloadUrl)
    }

    @Test
    fun `an ordinary name slugs predictably`() {
        assertEquals("qwen3.5-2b-q4_k_m", ModelSourceParser.slug("Qwen3.5-2B-Q4_K_M"))
    }

    /**
     * The id is concatenated into a path as `<id>.gguf`, so what matters is not the
     * exact text but that nothing can escape the models directory, and that the
     * result is still a usable file name. Asserted as properties: a literal
     * expectation here would pin the cosmetics and miss the point.
     */
    @Test
    fun `ids are safe as file names`() {
        val hostile = listOf(
            "a/../b", "../../etc/passwd", "///", "..", ".", "",
            "C:\\windows\\system32", "model\u0000.gguf", "a\nb",
        )
        for (input in hostile) {
            val slug = ModelSourceParser.slug(input)
            assertTrue("blank slug for '$input'", slug.isNotBlank())
            assertTrue("separator survived in '$slug'", slug.none { it == '/' || it == '\\' })
            assertTrue("'..' survived in '$slug'", !slug.contains(".."))
            assertTrue("traversal slug for '$input'", slug != "." && slug != "..")
        }
    }

    @Test
    fun `a clashing id gets a suffix rather than overwriting`() {
        val taken = setOf("model", "model-2")
        assertEquals("model-3", ModelSourceParser.uniqueId("model", taken))
        assertEquals("other", ModelSourceParser.uniqueId("other", taken))
    }

    @Test
    fun `the suggested name is readable`() {
        assertEquals("Qwen3.5 2B Q4 K M", ok("https://e.org/Qwen3.5-2B-Q4_K_M.gguf").suggestedName)
    }
}
