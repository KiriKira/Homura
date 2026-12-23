package com.callagent.gateway.ui

import android.Manifest
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.callagent.gateway.MainActivity
import com.callagent.gateway.R
import com.callagent.gateway.data.CredentialStore
import com.callagent.gateway.service.CallLogEntry
import com.callagent.gateway.service.CallLogStore
import com.callagent.gateway.service.RobolectricAndroidKeyStoreProvider
import com.callagent.gateway.service.TestAndroidKeyStoreBacking
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.chip.Chip
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.security.Provider
import java.security.Security

/** Where each page is reached from, where "back" leads, and what it shows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h780dp-port")
class GatewayPagesTest {
    private val app = RuntimeEnvironment.getApplication()
    private var previous: Provider? = null

    @Before
    fun setUp() {
        previous = Security.getProvider("AndroidKeyStore")
        Security.removeProvider("AndroidKeyStore")
        TestAndroidKeyStoreBacking.keys.clear()
        Security.insertProviderAt(RobolectricAndroidKeyStoreProvider(), 1)
        app.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit().clear().commit()
        CallLogStore.clear(app)
        Shadows.shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
            Manifest.permission.READ_PHONE_STATE, Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS)
    }

    @After
    fun tearDown() {
        CallLogStore.clear(app)
        CredentialStore.clear(app)
        app.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit().clear().commit()
        Security.removeProvider("AndroidKeyStore")
        previous?.let { Security.insertProviderAt(it, 1) }
    }

    private fun pair() = CredentialStore.save(app, CredentialStore.Session("00000000-0000-4000-8000-000000000001",
        "https://gateway.example", "access", "2099-01-01T00:00:00Z", "refresh", "2099-02-01T00:00:00Z"))

    private fun open(check: (MainActivity) -> Unit) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            idle()
            check(controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun idle() = Shadows.shadowOf(Looper.getMainLooper()).idle()

    private fun MainActivity.shown(id: Int) = findViewById<View>(id).isShown

    private fun MainActivity.tap(id: Int) { findViewById<View>(id).performClick(); idle() }

    private fun MainActivity.tab(id: Int) { findViewById<BottomNavigationView>(R.id.bottomNavigation).selectedItemId = id; idle() }

    private fun MainActivity.selectedTab() = findViewById<BottomNavigationView>(R.id.bottomNavigation).selectedItemId

    private fun texts(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    private val settingsPages = listOf(R.id.settingsServer to R.id.pageServer, R.id.settingsSims to R.id.pageSims,
        R.id.settingsVoice to R.id.pageVoice, R.id.settingsSms to R.id.pageSms, R.id.settingsBackground to R.id.pageBackground)

    @Test
    fun everySettingsPageOpensFromTheSettingsHomeAndLeadsBackToIt() = open { activity ->
        activity.tab(R.id.navSettings)
        settingsPages.forEach { (entry, page) ->
            activity.tap(entry)
            assertTrue(activity.shown(page))
            assertFalse(activity.shown(R.id.tabConfig))
            assertEquals(R.id.navSettings, activity.selectedTab())
            activity.onBackPressed()
            idle()
            assertTrue(activity.shown(R.id.tabConfig))
            assertFalse(activity.shown(page))
        }
        activity.onBackPressed()
        idle()
        assertTrue(activity.shown(R.id.tabHome))
    }

    @Test
    fun aPageOpenedFromTheStatusPageLeadsBackThere() = open { activity ->
        val tile = generateSequence(activity.findViewById<View>(R.id.tvSimSummary)) { it.parent as? View }.first { it.hasOnClickListeners() }
        tile.performClick()
        idle()
        assertTrue(activity.shown(R.id.pageSims))
        assertEquals(R.id.navSettings, activity.selectedTab())
        activity.findViewById<View>(R.id.pageSims).findViewById<View>(R.id.btnPageBack).performClick()
        idle()
        assertTrue(activity.shown(R.id.tabHome))
        assertEquals(R.id.navHome, activity.selectedTab())
    }

    @Test
    fun tappingSettingsAgainReturnsToTheSettingsHome() = open { activity ->
        activity.tab(R.id.navSettings)
        activity.tap(R.id.settingsVoice)
        activity.tab(R.id.navSettings)
        assertTrue(activity.shown(R.id.tabConfig))
        assertFalse(activity.shown(R.id.pageVoice))
    }

    @Test
    fun anOpenSettingsPageSurvivesRecreation() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller.get().tab(R.id.navSettings)
        controller.get().tap(R.id.settingsBackground)
        controller.recreate()
        idle()
        val restored = controller.get()
        assertTrue(restored.shown(R.id.pageBackground))
        restored.onBackPressed()
        idle()
        assertTrue(restored.shown(R.id.tabConfig))
        controller.pause().stop().destroy()
    }

    @Test
    fun theFormStandsOnTheSettingsHomeUntilPairedAndOnTheServerPageAfterwards() {
        open { activity ->
            activity.tap(R.id.tvHomeStatusPill)
            assertTrue("the status card leads to pairing", activity.shown(R.id.tabConfig))
            assertTrue(activity.shown(R.id.etControlUrl))
            assertEquals("未配对", activity.findViewById<TextView>(R.id.tvControlStatus).text.toString())
        }
        pair()
        open { activity ->
            activity.tab(R.id.navSettings)
            assertFalse(activity.shown(R.id.etControlUrl))
            assertTrue(texts(activity.findViewById(R.id.settingsServer)).any { "gateway.example" in it })
            activity.tap(R.id.settingsServer)
            assertFalse("replacing the pairing is folded away", activity.shown(R.id.etControlUrl))
            activity.tap(R.id.btnControlRepair)
            assertTrue(activity.shown(R.id.etControlUrl))
            val form = activity.findViewById<EditText>(R.id.etControlUrl)
            form.setText("https://typed.example")
            activity.tab(R.id.navHome)
            activity.tab(R.id.navSettings)
            activity.tap(R.id.settingsServer)
            assertSame(form, activity.findViewById<EditText>(R.id.etControlUrl))
            assertEquals("https://typed.example", form.text.toString())
        }
    }

    @Test
    fun recordsAreGroupedFilteredAndNotRedrawnWithoutAChange() {
        val now = System.currentTimeMillis()
        listOf(CallLogEntry("IN", "10001", now, 65), CallLogEntry("IN", "10002", now - 1_000, 0),
            CallLogEntry("OUT", "10003", now - 2_000, 0), CallLogEntry("IN", "10004", now - 3_000, 0, "SMS", "你好", "s1"),
            CallLogEntry("OUT", "10005", now - 4_000, 0, "SMS", "再见", "s2", status = "failed")
        ).forEach { CallLogStore.addEntry(app, it) }
        open { activity ->
            activity.tab(R.id.navTraffic)
            val page = activity.findViewById<View>(R.id.tabTraffic)
            fun numbers() = texts(page).filter { it.startsWith("1000") }
            assertEquals(listOf("10001", "10002", "10003", "10004", "10005"), numbers())
            val lines = texts(page)
            assertTrue(lines.containsAll(listOf("来电 · 01:05", "未接来电", "去电 · 未接通", "你好", "发送失败 · 再见")))
            activity.tap(R.id.btnFilterIncoming)
            assertEquals("messages have a filter of their own", listOf("10001", "10002"), numbers())
            activity.tap(R.id.btnFilterOutgoing)
            assertEquals(listOf("10003"), numbers())
            activity.tap(R.id.btnFilterSms)
            assertEquals(listOf("10004", "10005"), numbers())
            assertTrue(activity.findViewById<Chip>(R.id.btnFilterSms).isChecked)

            val list = MainActivity::class.java.getDeclaredField("trafficList").apply { isAccessible = true }.get(activity) as LinearLayout
            val first = list.getChildAt(1)
            activity.tab(R.id.navHome)
            activity.tab(R.id.navTraffic)
            assertSame(first, list.getChildAt(1))
        }
    }

    /** The emulator supplement measures the same, but only runs when asked for. */
    @Test
    fun everythingThatCanBeTouchedIsLargeEnough() {
        listOf(false, true).forEach { paired ->
            if (paired) pair()
            open { activity ->
                activity.tab(R.id.navSettings)
                val small = targets(activity.findViewById(R.id.tabConfig)).toMutableList()
                settingsPages.forEach { (entry, page) ->
                    activity.tab(R.id.navTraffic)
                    activity.tab(R.id.navSettings)
                    activity.tap(entry)
                    assertTrue(activity.shown(page))
                    val content = activity.findViewById<ViewGroup>(page)
                    assertTrue("a bar and one scroll view", content.getChildAt(1) is android.widget.ScrollView)
                    small += targets(content)
                }
                assertTrue("measured nothing", small.isNotEmpty())
                assertEquals("paired: $paired", emptyList<String>(), small.filter { (_, width, height) -> width < 48 || height < 48 }.map { it.toString() })
            }
        }
    }

    private fun targets(view: View): List<Triple<String, Int, Int>> = if (view.visibility != View.VISIBLE) emptyList() else {
        val own = if (!view.isClickable) emptyList() else {
            val density = view.resources.displayMetrics.density
            val name = "${view.javaClass.simpleName} ${view.contentDescription ?: texts(view).firstOrNull()}"
            listOf(Triple(name, Math.round(view.width / density), Math.round(view.height / density)))
        }
        own + if (view is ViewGroup) (0 until view.childCount).flatMap { targets(view.getChildAt(it)) } else emptyList()
    }

    @Test
    fun theSameDayOfAnotherYearIsAnotherDay() {
        val year = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, -10) }
        CallLogStore.addEntry(app, CallLogEntry("IN", "10001", year.timeInMillis, 5))
        year.add(java.util.Calendar.YEAR, -1)
        CallLogStore.addEntry(app, CallLogEntry("IN", "10002", year.timeInMillis, 5))
        open { activity ->
            activity.tab(R.id.navTraffic)
            val headers = texts(activity.findViewById(R.id.tabTraffic)).filter { it.endsWith("日") }
            assertEquals("$headers", 2, headers.distinct().size)
            assertTrue("$headers", headers.any { it.startsWith("${year.get(java.util.Calendar.YEAR)} 年") })
        }
    }

    @Test
    fun anUnreachableServerIsSaidOnceAndOnTheCard() {
        pair()
        app.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit().putBoolean("autoconnect", true).putBoolean("background_opted_in", true)
            .putBoolean("background_service_running", true).putInt("background_service_pid", android.os.Process.myPid())
            .putString("background_connection_label", "Retrying").putString("background_issue", "Control sync failed; retrying in 30s").commit()
        open { activity ->
            app.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit().putBoolean("background_service_running", true)
                .putInt("background_service_pid", android.os.Process.myPid())
                .putString("background_connection_label", "Retrying").putString("background_issue", "Control sync failed; retrying in 30s").commit()
            MainActivity::class.java.getDeclaredMethod("refreshBackgroundStatus").apply { isAccessible = true }.invoke(activity)
            val home = texts(activity.findViewById(R.id.tabHome))
            assertTrue("$home", "无法连接服务器" in home)
            assertFalse("$home", home.any { it.startsWith("控制服务器同步暂时失败") })
        }
    }

    @Test
    fun aRefreshKeepsTheRowsOnScreen() = open { activity ->
        activity.tab(R.id.navSettings)
        activity.tap(R.id.settingsBackground)
        val rows = listOf(R.id.btnOpenNotificationSettings, R.id.btnOpenBatterySettings, R.id.swBackgroundEnabled)
            .map { activity.findViewById<View>(it) }
        MainActivity::class.java.getDeclaredMethod("refreshBackgroundStatus").apply { isAccessible = true }.invoke(activity)
        assertEquals(rows, listOf(R.id.btnOpenNotificationSettings, R.id.btnOpenBatterySettings, R.id.swBackgroundEnabled)
            .map { activity.findViewById<View>(it) })
    }
}
