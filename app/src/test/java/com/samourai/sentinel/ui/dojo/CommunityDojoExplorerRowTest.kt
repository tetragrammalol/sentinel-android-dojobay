package com.samourai.sentinel.ui.dojo

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.data.txfacts.TxFactsResolver
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The community list row as the real adapter binds it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class CommunityDojoExplorerRowTest {

    private val context = ContextThemeWrapper(
        ApplicationProvider.getApplicationContext<Application>(), R.style.AppThemeV3,
    )
    private val code = "PM8TJUJHkfdjkb5g5XaJuvnC63rUz7LXHnVqsnCd17dhDRupn9gW3QrgJJdNNGxsR4LSe4kFBMwarLbJVRQur9ZQfY4rtTHWWgdjLeE1svskeNoCEoum"
    private val ownOnion = "http://rnyttli" + "a".repeat(45) + "xbcd.onion"

    private fun listing(id: String, name: String, explorer: String?, version: String? = "1.29.2") = CheckedDojo(
        CommunityDojoNode(
            id = id,
            name = name,
            status = "active",
            jurisdiction = "Singapore",
            country = "SG",
            version = version,
            payload = CommunityDojoPayload(
                pairing = Pairing(url = "http://" + "a".repeat(56) + ".onion/v2"),
                explorer = explorer?.let { Explorer(type = "explorer.btc_rpc_explorer", url = it) },
            ),
        ),
        DojoBaySignatures.NodeCheck.Verified(code, "{}", versionDrift = false),
    )

    @Test
    fun recycledRowHidesExplorerWhenNextListingHasNoOnionExplorer() {
        val items = listOf(
            listing("1", "Own explorer", ownOnion),
            listing("2", "Clearnet explorer", "https://explorer.example"),
            listing("3", "Shared explorer", "http://" + TxFactsResolver.MEMPOOL_ONION_HOST),
            listing("4", "No explorer", null, version = "1.29\u202e2"),
        )
        val adapter = CommunityDojoAdapter(onSelect = {}, onCopy = {})
        adapter.submitList(items)
        val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)

        adapter.onBindViewHolder(holder, 0)
        assertEquals("v1.29.2 • Singapore • online", holder.subtitle.text.toString())
        assertEquals(View.VISIBLE, holder.explorer.visibility)
        assertEquals("Explorer: rnyttli…xbcd.onion", holder.explorer.text.toString())
        val column = holder.subtitle.parent as ViewGroup
        assertEquals(column.indexOfChild(holder.subtitle) + 1, column.indexOfChild(holder.explorer))

        adapter.onBindViewHolder(holder, 1)
        assertEquals(View.GONE, holder.explorer.visibility)
        assertEquals("", holder.explorer.text.toString())

        adapter.onBindViewHolder(holder, 2)
        assertEquals(View.VISIBLE, holder.explorer.visibility)
        assertEquals("Explorer: mempool.space (mempool…r6ad.onion)", holder.explorer.text.toString())

        adapter.onBindViewHolder(holder, 3)
        assertEquals(View.GONE, holder.explorer.visibility)
        assertEquals("", holder.explorer.text.toString())
        assertEquals("Singapore • online", holder.subtitle.text.toString())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rowsWithVersionRenderTheirExplorerLine() {
        val items = listOf(
            listing("1", "Community Dojo", ownOnion),
            listing("2", "Another Dojo", "http://" + TxFactsResolver.MEMPOOL_ONION_HOST),
            listing("3", "Dojo without an onion explorer", null),
        )
        val adapter = CommunityDojoAdapter(onSelect = {}, onCopy = {})
        adapter.submitList(items)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(24, 24, 24))
        }
        for (i in items.indices) {
            val holder = adapter.onCreateViewHolder(list, 0)
            adapter.onBindViewHolder(holder, i)
            list.addView(holder.itemView)
        }
        val width = (360 * context.resources.displayMetrics.density).toInt()
        list.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        list.layout(0, 0, width, list.measuredHeight)
        assertEquals(width, list.width)
        for (i in 0..1) {
            val explorer = list.getChildAt(i).findViewById<TextView>(R.id.communityDojoExplorer)
            assertEquals(1, explorer.lineCount)
        }
        val dir = System.getenv("DOJO_733_SHOTS_DIR") ?: return
        val out = File(dir).apply { mkdirs() }
        fun save(height: Int, name: String) {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(24, 24, 24))
            list.draw(canvas)
            File(out, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        save(list.height, "community-dojo-list.png")
        save(list.getChildAt(0).height, "community-dojo-row.png")
    }
}
