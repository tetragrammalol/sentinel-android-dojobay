package com.samourai.sentinel.ui.tools.sweep

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputLayout
import com.samourai.sentinel.R
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.dsl.module
import org.koin.core.context.stopKoin
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import android.content.Intent
import android.view.ActionMode
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.accessibility.AccessibilityNodeInfo
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.ui.dojo.DojoUtility
import org.junit.Assert.assertNotNull
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h800dp-xxhdpi")
class SweepKeyFieldTest {

    private var controller: ActivityController<HostActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PrefsUtil(app)
        prefs.testnet = false
        startKoin {
            androidContext(app)
            modules(module {
                        single { prefs }
                        single { CollectionRepository() }
                        single { ApiService() }
                        single { SentinelCollectionStore() }
                        single { FeeRepository() }
                        single { ExchangeRateRepository() }
                        single { DojoUtility() }
                    })
        }
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        SweepKeyHolder.clearAll()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `the key field is a hidden password field without suggestions`() {
        val root = launch().requireView()
        val layout = root.findViewById<TextInputLayout>(R.id.textPrivateKey)
        val edit = layout.editText!!

        assertHidden(root)
        assertFalse(edit.isSaveEnabled)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, edit.importantForAutofill)
        assertTrue(edit.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        assertEquals(TextInputLayout.END_ICON_CUSTOM, layout.endIconMode)
        assertFalse(layout.isStartIconVisible)
        assertNull(layout.startIconDrawable)

        val info = EditorInfo()
        edit.onCreateInputConnection(info)
        assertEquals(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            info.inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION),
        )
        assertTrue(info.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        assertTrue(info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
    }

    @Test
    fun `the layout itself declares the password field`() {
        val activity = launch().requireActivity()
        val root = activity.layoutInflater.inflate(R.layout.scan_private_tool, null)
        val edit = root.findViewById<EditText>(R.id.importPasswordInput)
        assertTrue(edit.transformationMethod is PasswordTransformationMethod)
        assertHidden(root)
    }

    @Test
    fun `reveal and hide keep the text and the cursor`() {
        val root = launch().requireView()
        val edit = root.findViewById<EditText>(R.id.importPasswordInput)
        edit.setText(TEST_KEY)
        edit.setSelection(3, 5)
        assertHidden(root)

        toggle(root).performClick()
        ShadowLooper.idleMainLooper()
        assertFalse(edit.transformationMethod is PasswordTransformationMethod)
        assertEquals(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            edit.inputType,
        )
        assertEquals(TEST_KEY, edit.text.toString())
        assertEquals(TEST_KEY, edit.transformationMethod?.getTransformation(edit.text, edit)?.toString() ?: edit.text.toString())
        assertEquals(3, edit.selectionStart)
        assertEquals(5, edit.selectionEnd)
        assertTrue(edit.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)

        toggle(root).performClick()
        ShadowLooper.idleMainLooper()
        assertHidden(root)
        assertEquals(TEST_KEY, edit.text.toString())
        assertEquals(3, edit.selectionStart)
        assertEquals(5, edit.selectionEnd)
    }

    @Test
    fun `paste keeps the key hidden and passes it on`() {
        val fragment = launch()
        val root = fragment.requireView()
        var sent: String? = null
        fragment.setOnPreviewButtonCall { sent = it }
        val clipboard = fragment.requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("test", TEST_KEY))

        root.findViewById<View>(R.id.pastePrivKeyButton).performClick()

        assertEquals(TEST_KEY, root.findViewById<EditText>(R.id.importPasswordInput).text.toString())
        assertHidden(root)
        root.findViewById<View>(R.id.sweepStartBtn).performClick()
        assertEquals(TEST_KEY, sent)
    }

    @Test
    fun `scan keeps the key hidden and passes it on`() {
        val fragment = launch()
        val root = fragment.requireView()
        var sent: String? = null
        fragment.setOnPreviewButtonCall { sent = it }

        fragment.parentFragmentManager.setFragmentResult(
            "sweep_scan_privkey",
            Bundle().apply { putString(ScanPrivKeyFragment.RESULT_TEXT, TEST_KEY) },
        )
        ShadowLooper.idleMainLooper()

        assertEquals(TEST_KEY, root.findViewById<EditText>(R.id.importPasswordInput).text.toString())
        assertHidden(root)
        root.findViewById<View>(R.id.sweepStartBtn).performClick()
        assertEquals(TEST_KEY, sent)
    }

    @Test
    fun `a prefilled key starts hidden and is hidden again after revealing and recreating`() {
        SweepKeyHolder.put("field-test", TEST_KEY)
        val fragment = launch(prefilled = true)
        val root = fragment.requireView()
        val edit = root.findViewById<EditText>(R.id.importPasswordInput)
        assertEquals(TEST_KEY, edit.text.toString())
        assertHidden(root)

        toggle(root).performClick()
        assertFalse(edit.transformationMethod is PasswordTransformationMethod)

        val fm = fragment.parentFragmentManager
        fm.beginTransaction().detach(fragment).commitNow()
        fm.beginTransaction().attach(fragment).commitNow()
        ShadowLooper.idleMainLooper()
        assertHidden(fragment.requireView())
        assertEquals(TEST_KEY, fragment.requireView().findViewById<EditText>(R.id.importPasswordInput).text.toString())
    }

    @Test
    fun pauseHidesRevealedKeyAndKeepsTextAndCursor() {
        val root = launch().requireView()
        val edit = root.findViewById<EditText>(R.id.importPasswordInput)
        edit.setText(TEST_KEY)
        assertPauseHides(root, edit)
    }

    @Test
    fun toolsSweepSheetHidesRevealedKeyOnPause() {
        val (root, edit) = launchSheet(SweepPrivKeyFragment())
        edit.setText(TEST_KEY)
        assertPauseHides(root, edit)
    }

    @Test
    fun prefilledSecureSweepSheetHidesRevealedKeyOnPause() {
        val (root, edit) = launchSheet(SweepPrivKeyFragment(TEST_KEY, true))
        assertEquals(TEST_KEY, edit.text.toString())
        assertPauseHides(root, edit)
    }

    @Test
    fun pausingHiddenKeyLeavesItHiddenAndKeepsCursor() {
        val root = launch().requireView()
        val edit = root.findViewById<EditText>(R.id.importPasswordInput)
        edit.setText(TEST_KEY)
        edit.setSelection(4)

        controller!!.pause().stop().restart().start().resume()
        ShadowLooper.idleMainLooper()

        assertHidden(root)
        assertEquals(TEST_KEY, edit.text.toString())
        assertEquals(4, edit.selectionStart)
    }

    @Test
    fun keyFieldNeverExportsItsTextInEitherState() {
        val root = launch().requireView()
        val edit = root.findViewById<EditText>(R.id.importPasswordInput)
        val activity = controller!!.get()
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        for (revealed in listOf(false, true)) {
            if (revealed) toggle(root).performClick()
            ShadowLooper.idleMainLooper()
            assertEquals(revealed, edit.transformationMethod !is PasswordTransformationMethod)
            edit.setText(TEST_KEY)
            edit.requestFocus()
            edit.selectAll()
            clipboard.setPrimaryClip(ClipData.newPlainText("test", "unchanged"))

            for (id in listOf(android.R.id.copy, android.R.id.cut, android.R.id.shareText, android.R.id.textAssist)) {
                assertFalse(edit.onTextContextMenuItem(id))
                val connection = edit.onCreateInputConnection(EditorInfo())!!
                assertFalse(connection.performContextMenuAction(id))
            }

            val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
            for (key in listOf(KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_INSERT)) {
                assertTrue(edit.onKeyShortcut(key, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, key, 0, ctrl)))
                assertTrue(edit.onKeyDown(key, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, key, 0, ctrl)))
                edit.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, key, 0, ctrl))
                edit.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_UP, key, 0, ctrl))
            }
            for (key in listOf(KeyEvent.KEYCODE_COPY, KeyEvent.KEYCODE_CUT)) {
                edit.onKeyDown(key, KeyEvent(KeyEvent.ACTION_DOWN, key))
                edit.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
            }
            val shift = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
            assertTrue(edit.onKeyDown(
                KeyEvent.KEYCODE_FORWARD_DEL,
                KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_FORWARD_DEL, 0, shift),
            ))

            val info = edit.createAccessibilityNodeInfo()
            val actions = info.actionList.map { it.id }
            assertFalse(AccessibilityNodeInfo.ACTION_COPY in actions)
            assertFalse(AccessibilityNodeInfo.ACTION_CUT in actions)
            assertFalse(edit.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
            assertFalse(edit.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CUT, null))

            assertEquals("unchanged", clipboard.primaryClip!!.getItemAt(0).text.toString())
            assertEquals(TEST_KEY, edit.text.toString())
            assertNull(shadowOf(activity).nextStartedActivity)
        }
    }

    @Test
    fun keyFieldMenuOffersPasteWithoutExportActionsInEitherState() {
        val root = launch().requireView()
        val edit = root.findViewById<EditText>(R.id.importPasswordInput)
        edit.setText(TEST_KEY)

        for (revealed in listOf(false, true)) {
            if (revealed) toggle(root).performClick()
            val clicked = mutableListOf<Int>()
            val callback = object : ActionMode.Callback2() {
                override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                    addAllActions(menu)
                    return true
                }

                override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                    menu.clear()
                    addAllActions(menu)
                    return true
                }

                override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                    clicked.add(item.itemId)
                    return true
                }

                override fun onDestroyActionMode(mode: ActionMode) {}
            }
            for (floating in listOf(true, false)) {
                val mode = if (floating) {
                    edit.startActionMode(callback, ActionMode.TYPE_FLOATING)
                } else {
                    edit.startActionMode(callback)
                }
                assertNotNull(mode)
                assertMenuOnlySafe(mode!!.menu)
                mode.invalidate()
                assertMenuOnlySafe(mode.menu)

                mode.finish()
            }
            assertTrue(clicked.isEmpty())
        }
    }

    @Test
    fun pasteIntoKeyFieldWorksInEitherState() {
        val root = launch().requireView()
        val edit = root.findViewById<EditText>(R.id.importPasswordInput)
        val clipboard = root.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        for (revealed in listOf(false, true)) {
            if (revealed) toggle(root).performClick()
            clipboard.setPrimaryClip(ClipData.newPlainText("test", TEST_KEY))
            edit.requestFocus()

            for (id in listOf(android.R.id.paste, android.R.id.pasteAsPlainText)) {
                edit.setText("")
                edit.setSelection(0)
                assertTrue(edit.onTextContextMenuItem(id))
                assertEquals(TEST_KEY, edit.text.toString())
            }

            edit.setText("")
            edit.setSelection(0)
            val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
            assertTrue(edit.onKeyShortcut(
                KeyEvent.KEYCODE_V,
                KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 0, ctrl),
            ))
            assertEquals(TEST_KEY, edit.text.toString())

            edit.setText("")
            edit.setSelection(0)
            assertTrue(edit.onCreateInputConnection(EditorInfo())!!.performContextMenuAction(android.R.id.paste))
            assertEquals(TEST_KEY, edit.text.toString())
            assertEquals(revealed, edit.transformationMethod !is PasswordTransformationMethod)
        }
    }

    private fun addAllActions(menu: Menu) {
        for (id in listOf(
            android.R.id.cut,
            android.R.id.copy,
            android.R.id.shareText,
            android.R.id.textAssist,
            android.R.id.paste,
            android.R.id.pasteAsPlainText,
            android.R.id.selectAll,
        )) {
            menu.add(Menu.NONE, id, Menu.NONE, id.toString())
        }
        menu.add(Menu.NONE, Menu.NONE, Menu.NONE, "Process")
            .setIntent(Intent(Intent.ACTION_PROCESS_TEXT))
    }

    private fun assertMenuOnlySafe(menu: Menu) {
        val ids = (0 until menu.size()).map { menu.getItem(it).itemId }.toSet()
        assertEquals(
            setOf(android.R.id.paste, android.R.id.pasteAsPlainText, android.R.id.selectAll),
            ids,
        )
    }

    private fun assertPauseHides(root: View, edit: EditText) {
        edit.requestFocus()
        edit.setSelection(3, 7)
        toggle(root).performClick()
        ShadowLooper.idleMainLooper()
        assertFalse(edit.transformationMethod is PasswordTransformationMethod)
        assertEquals(root.context.getString(R.string.password_hide), toggle(root).contentDescription.toString())

        val c = controller!!
        c.pause()
        ShadowLooper.idleMainLooper()
        assertHidden(root)
        assertEquals(root.context.getString(R.string.password_show), toggle(root).contentDescription.toString())
        assertEquals(TEST_KEY, edit.text.toString())
        assertEquals(3, edit.selectionStart)
        assertEquals(7, edit.selectionEnd)

        c.stop()
        c.restart().start().resume()
        ShadowLooper.idleMainLooper()
        assertHidden(root)
        assertEquals(TEST_KEY, edit.text.toString())
        assertEquals(3, edit.selectionStart)
        assertEquals(7, edit.selectionEnd)

        toggle(root).performClick()
        ShadowLooper.idleMainLooper()
        assertFalse(edit.transformationMethod is PasswordTransformationMethod)
        assertEquals(root.context.getString(R.string.password_hide), toggle(root).contentDescription.toString())
    }

    private fun launchSheet(sheet: SweepPrivKeyFragment): Pair<View, EditText> {
        val c = Robolectric.buildActivity(HostActivity::class.java)
        controller = c
        c.get().setTheme(R.style.AppThemeV3)
        val activity = c.setup().get()
        sheet.showNow(activity.supportFragmentManager, "sweep")
        ShadowLooper.idleMainLooper()
        val page = sheet.childFragmentManager.findFragmentByTag("f0") as SweepKeyEntryFragment
        val root = page.requireView()
        return root to root.findViewById(R.id.importPasswordInput)
    }

    private fun assertHidden(root: View) {
        val edit = root.findViewById<EditText>(R.id.importPasswordInput)
        assertEquals(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            edit.inputType,
        )
        assertTrue(edit.transformationMethod is PasswordTransformationMethod)
        if (edit.text.isNotEmpty()) {
            val displayed = edit.transformationMethod.getTransformation(edit.text, edit).toString()
            assertFalse(displayed.contains(edit.text.toString()))
        }
    }

    private fun toggle(root: View): View {
        val descriptions = listOf(
            root.context.getString(R.string.password_show),
            root.context.getString(R.string.password_hide),
        )
        fun find(view: View): View? {
            if (view.contentDescription?.toString() in descriptions && view.isClickable) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    find(view.getChildAt(i))?.let { return it }
                }
            }
            return null
        }
        return find(root.findViewById(R.id.textPrivateKey)) ?: error("reveal toggle not found")
    }

    private fun launch(prefilled: Boolean = false): SweepKeyEntryFragment {
        val c = Robolectric.buildActivity(HostActivity::class.java)
        controller = c
        c.get().setTheme(R.style.AppThemeV3)
        val activity = c.setup().get()
        val fragment = SweepKeyEntryFragment()
        if (prefilled) {
            fragment.arguments = Bundle().apply { putString(ARG_SESSION, "field-test") }
        }
        activity.supportFragmentManager.beginTransaction()
            .add(HostActivity.CONTAINER_ID, fragment, "sweep_entry")
            .commitNow()
        ShadowLooper.idleMainLooper()
        return fragment
    }

    class HostActivity : AppCompatActivity() {
        companion object {
            const val CONTAINER_ID = 0x5EED0447
        }

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContentView(FrameLayout(this).apply {
                id = CONTAINER_ID
                setBackgroundColor(Color.rgb(30, 30, 30))
            })
        }
    }

    companion object {
        private const val TEST_KEY = "1111111111111111111111111111111111111111111111111111111111111111"
    }
}
