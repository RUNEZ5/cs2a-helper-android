package ru.cs2a.helper

import android.app.Activity
import android.content.res.Configuration
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w320dp-h480dp-mdpi")
class ScreenRegressionTest {
    private fun layout(resource: Int, height: Int): View {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val config = Configuration(activity.resources.configuration).apply { fontScale = 2f }
        val context = ContextThemeWrapper(activity.createConfigurationContext(config), R.style.Theme_Cs2a)
        val root = LayoutInflater.from(context).inflate(resource, null)
        root.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        return root
    }

    @Test fun loginKeepsWebViewUsableWithLargeFontAndKeyboard() {
        val root = layout(R.layout.activity_login, 240)
        val webView = root.findViewById<View>(R.id.webView)
        assertNotNull(webView)
        assertEquals(0, webView.layoutParams.height)
        assertTrue(webView.layoutParams is android.widget.LinearLayout.LayoutParams)
        assertTrue((webView.layoutParams as android.widget.LinearLayout.LayoutParams).weight > 0f)
        assertNotNull(root.findViewById<View>(R.id.doneBtn))
        assertNotNull(root.findViewById<View>(R.id.logoutBrowserBtn))
    }

    @Test fun pageTitleHasFullWidthAndNavigationRemainsReachable() {
        val root = layout(R.layout.activity_main, 480)
        assertTrue(root.findViewById<View>(R.id.pageTitle).width >= 280)
        val nav = root.findViewById<View>(R.id.bottomNavContainer)
        assertTrue(nav.height >= 48)
        assertTrue(nav.bottom <= root.height)
    }

    @Test fun settingsRowsAllowMultilineText() {
        val row = layout(R.layout.settings_option, 140) as TextView
        row.text = "Настройки уведомлений приложения"
        assertTrue(row.maxLines <= 0 || row.maxLines > 1)
        assertEquals(-1, row.layoutParams.width)
        assertEquals(-2, row.layoutParams.height)
    }

    @Test fun panelReferencesFollowReplacementContentView() {
        // Avoid license/network side effects: exercise the Activity's view binding directly.
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.Theme_Cs2a)
        activity.setContentView(R.layout.activity_main)
        val getter = MainActivity::class.java.getDeclaredMethod("getPanels").apply { isAccessible = true }
        val oldPanels = getter.invoke(activity) as Map<*, *>
        val showTab = MainActivity::class.java.getDeclaredMethod("showTab", String::class.java).apply { isAccessible = true }
        showTab.invoke(activity, "status")
        val license = MainActivity::class.java.getDeclaredMethod("showLicenseScreen", String::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        license.invoke(activity, "Лицензия отозвана", false)
        activity.setContentView(R.layout.activity_main)
        val newPanels = getter.invoke(activity) as Map<*, *>
        assertNotSame(oldPanels["status"], newPanels["status"])
        assertSame(activity.findViewById<View>(R.id.panelStatus), newPanels["status"])
        showTab.invoke(activity, "status")
        assertEquals(View.VISIBLE, (newPanels["status"] as View).visibility)
        assertEquals(View.GONE, (newPanels["about"] as View).visibility)
        showTab.invoke(activity, "about")
        assertEquals(View.GONE, (newPanels["status"] as View).visibility)
        assertEquals(View.VISIBLE, (newPanels["about"] as View).visibility)
    }
}
