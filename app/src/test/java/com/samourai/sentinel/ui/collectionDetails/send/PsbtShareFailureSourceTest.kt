package com.samourai.sentinel.ui.collectionDetails.send

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PsbtShareFailureSourceTest {

    @Test
    fun `text share launch failure is contained`() {
        val door = sendSource()
            .substringAfter("R.id.menu_share_as_text -> {")
            .substringBefore("R.id.menu_save_as_psbt ->")

        assertTrue(door.contains("startActivity(shareIntent)"))
        assertTrue(door.contains("try {"))
        assertTrue(door.contains("catch (t: Throwable)"))
        assertTrue(door.contains("PSBT text share failed"))
        assertTrue(door.contains("toast(R.string.send_share_failed)"))
    }

    @Test
    fun `binary share launch failure removes the new cache file`() {
        val door = sendSource()
            .substringAfter("private fun shareReviewedPsbt() {")
            .substringBefore("private fun sharePSBTFile()")
        val failure = door.substringAfter("catch (t: Throwable) {")

        assertTrue(door.contains("PsbtShareFiles.create("))
        assertTrue(failure.contains("psbtFile.delete()"))
        assertTrue(failure.contains("PSBT share failed"))
        assertTrue(failure.contains("toast(R.string.send_share_failed)"))
    }

    private fun sendSource(): String {
        val relative = "app/src/main/java/com/samourai/sentinel/ui/collectionDetails/send/SendFragment.kt"
        val file = sequenceOf(
            File(relative),
            File(relative.removePrefix("app/")),
            File("../$relative"),
        ).firstOrNull { it.isFile }
            ?: error("missing $relative")
        return file.readText()
    }
}
