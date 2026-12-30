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
            modules(module { single { prefs } })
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
