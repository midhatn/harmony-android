// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Designed for inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — ling-ui-design) standalone static web exports.
package com.harmony.qwen4.studio

import com.harmony.qwen4.ui.ArtifactExtractor
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class WebUiProjectBundle(
    val title: String,
    val isRtlArabic: Boolean,
    val indexHtml: String,
    val stylesCss: String,
    val appJs: String,
    val assets: Map<String, ByteArray> = emptyMap(), // e.g., "assets/hero.png" -> PNG bytes
)

/**
 * Zero-dependency pure-Kotlin `.zip` exporter packaging `index.html`, `styles.css`, `app.js`, and
 * `assets/<slot>.png` with strict relative-path traversal guards, plus an in-memory data-URI inliner
 * for Harmony's sandboxed WebView (`allowFileAccess = false`).
 */
object WebProjectZipExporter {

    fun exportToZipBytes(bundle: WebUiProjectBundle): ByteArray {
        val entries = linkedMapOf<String, ByteArray>()
        entries["index.html"] = bundle.indexHtml.toByteArray(Charsets.UTF_8)
        entries["styles.css"] = bundle.stylesCss.toByteArray(Charsets.UTF_8)
        entries["app.js"] = bundle.appJs.toByteArray(Charsets.UTF_8)

        for ((rawPath, bytes) in bundle.assets) {
            val safeRel = SlideSceneDom.validateSafeRelativeAssetPath(rawPath, "web asset '$rawPath'")
            entries[safeRel] = bytes
        }

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    fun exportToZipFile(bundle: WebUiProjectBundle, outFile: File): File {
        val bytes = exportToZipBytes(bundle)
        outFile.parentFile?.mkdirs()
        outFile.writeBytes(bytes)
        return outFile
    }

    /**
     * Builds a self-contained single-document HTML preview string inlining `styles.css`, `app.js`,
     * and every `assets/<slot>.png` as `data:image/png;base64,...` so Harmony's sandboxed WebView
     * (`allowFileAccess = false`, `allowContentAccess = false`) renders all real cropped assets
     * cleanly with zero disk file-access permissions!
     */
    fun buildSandboxedWebViewPreviewHtml(bundle: WebUiProjectBundle): String {
        // Use lambda replacement overloads everywhere so `\` and `$` (e.g., `<\/script`, `${x}`, `$1`)
        // are emitted verbatim instead of being stripped/interpreted by Matcher.appendReplacement().
        val safeCss = CLOSE_STYLE_TAG_RE.replace(bundle.stylesCss) { "<\\/style" }
        val safeJs = CLOSE_SCRIPT_TAG_RE.replace(bundle.appJs) { "<\\/script" }
        var html = STYLES_LINK_RE.replace(bundle.indexHtml) {
            "<style>\n$safeCss\n</style>"
        }
        html = APP_SCRIPT_RE.replace(html) {
            "<script>\n$safeJs\n</script>"
        }

        for ((relPath, bytes) in bundle.assets.entries.sortedByDescending { it.key.length }) {
            val cleanRel = relPath.removePrefix("./")
            val mimeType = mimeTypeForAssetPath(cleanRel)
            val b64 = Base64.getEncoder().encodeToString(bytes)
            val dataUri = "data:$mimeType;base64,$b64"
            // Anchored quote / CSS url(...) replacement (#374): never corrupts longer sibling
            // filenames (e.g. `assets/a.png` inside `assets/a.png.bak` or `other/assets/a.png`)
            // and preserves exact per-extension MIME types using a lambda replacement overload.
            val anchoredRe = Regex(
                """(["'(]\s*)(?:\./)?${Regex.escape(cleanRel)}(?=\s*["')])""",
            )
            html = anchoredRe.replace(html) { m -> "${m.groupValues[1]}$dataUri" }
        }
        if (!html.contains(ArtifactExtractor.STRICT_OFFLINE_CSP)) {
            html = ArtifactExtractor.injectStrictOfflineCsp(html)
        }
        return html
    }

    internal fun mimeTypeForAssetPath(relPath: String): String {
        val ext = relPath.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        return when (ext) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            "ico" -> "image/x-icon"
            "avif" -> "image/avif"
            "bmp" -> "image/bmp"
            "woff2" -> "font/woff2"
            "woff" -> "font/woff"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "css" -> "text/css"
            "js", "mjs" -> "application/javascript"
            "json" -> "application/json"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    private val STYLES_LINK_RE = Regex("""<link[^>]+href=["'](?:\./)?styles\.css["'][^>]*>""", RegexOption.IGNORE_CASE)
    private val APP_SCRIPT_RE = Regex("""<script[^>]+src=["'](?:\./)?app\.js["'][^>]*>\s*</script>""", RegexOption.IGNORE_CASE)
    private val CLOSE_STYLE_TAG_RE = Regex("""</style""", RegexOption.IGNORE_CASE)
    private val CLOSE_SCRIPT_TAG_RE = Regex("""</script""", RegexOption.IGNORE_CASE)
}
