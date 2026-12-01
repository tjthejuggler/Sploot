package com.example.sploot

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.sploot.di.AppContainer
import com.example.sploot.tailbridge.Spo2SyncCoordinator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device end-to-end check of the Garmin SpO2 pipeline against the LIVE
 * TailBridge: persists the bridge settings through the real SettingsStore
 * (DataStore), runs the real sync coordinator, and asserts last night's
 * curve landed in Room. Run explicitly:
 *   ./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.example.sploot.Spo2LiveSyncTest
 */
@RunWith(AndroidJUnit4::class)
class Spo2LiveSyncTest {

    @Test
    fun lastNightSyncsFromTheLiveBridge() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = AppContainer(context)

        // 1. Real settings path — DataStore writes its own well-formed file.
        container.settingsStore.setTailBridge(BRIDGE_URL, BuildConfig.TEST_BRIDGE_KEY)
        container.settingsStore.setSpo2AutoSync(true)
        container.settingsStore.warmCache()
        assertEquals(BRIDGE_URL, container.settingsStore.cachedTailBridgeUrl)
        container.refreshTailBridgeClient()
        assertNotNull("client should be configured", container.tailBridgeClient)

        // 2. Real sync — discovery + fetch of the missing night.
        val outcome = container.spo2Sync.sync(force = true)
        assertTrue("outcome was $outcome", outcome is Spo2SyncCoordinator.Outcome.Synced)

        // 3. The curve is in Room and is last night's.
        val date = Spo2SyncCoordinator.todayLabel()
        val night = container.spo2Repo.byDate(date)
        assertNotNull("no spo2_nights row for $date", night)
        assertTrue("samples=${night!!.samples.size}", night.samples.size > 100)
        assertTrue("avg=${night.avg}", night.avg in 85.0..100.0)
        assertTrue("lowest=${night.lowest}", night.lowest in 70..100)

        // 4. A second sync is a no-op (nothing missing) — never re-fetches.
        val again = container.spo2Sync.sync(force = false)
        assertEquals(Spo2SyncCoordinator.Outcome.UpToDate, again)
    }

    companion object {
        private const val BRIDGE_URL = "http://twain:8001"
    }
}
