// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Designed for inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — ling-ui-design) standalone static web exports.
package com.harmony.qwen4.studio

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
        var html = bundle.indexHtml
            .replace(
                Regex("""<link[^>]+href=["']styles\.css["'][^>]*>""", RegexOption.IGNORE_CASE),
                "<style>\n${bundle.stylesCss}\n</style>",
            )
            .replace(
                Regex("""<script[^>]+src=["']app\.js["'][^>]*>\s*</script>""", RegexOption.IGNORE_CASE),
                "<script>\n${bundle.appJs}\n</script>",
            )

        for ((relPath, bytes) in bundle.assets) {
            val b64 = Base64.getEncoder().encodeToString(bytes)
            val dataUri = "data:image/png;base64,$b64"
            html = html.replace(relPath, dataUri)
        }
        return html
    }
}
