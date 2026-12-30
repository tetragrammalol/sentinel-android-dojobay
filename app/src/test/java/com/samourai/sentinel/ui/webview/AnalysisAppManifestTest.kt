package com.samourai.sentinel.ui.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #904: Android 11+ hides other apps from Sentinel. The manifest asks to
 * see the analysis app and no other. Without the entry the app would
 * always look uninstalled, which no Robolectric test would notice.
 */
class AnalysisAppManifestTest {

    private val android = "http://schemas.android.com/apk/res/android"

    private val manifest: File =
        listOf("app/src/main/AndroidManifest.xml", "src/main/AndroidManifest.xml")
            .map { File(it) }
            .first { it.isFile }

    @Test
    fun `the manifest can see the analysis app and nothing else`() {
        val document = DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(manifest)
        val queries = document.getElementsByTagName("queries")
        val seen = (0 until queries.length).flatMap { index ->
            val entries = queries.item(index).childNodes
            (0 until entries.length).mapNotNull { entries.item(it) as? Element }
        }
        assertEquals(
            listOf("package" to AnalysisApp.PACKAGE),
            seen.map { it.tagName to it.getAttributeNS(android, "name") },
        )
        assertEquals("exposed.ami.app", AnalysisApp.PACKAGE)
        assertFalse(manifest.readText().contains("QUERY_ALL_PACKAGES"))
    }
}
