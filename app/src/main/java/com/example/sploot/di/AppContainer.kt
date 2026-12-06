package com.example.sploot.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.sploot.ble.PolarBleClient
import com.example.sploot.ble.PolarDeviceRepository
import com.example.sploot.ble.snoop.MorningCaptureCoordinator
import com.example.sploot.ble.snoop.PolarOfflineRecordingPuller
import com.example.sploot.ble.snoop.ShizukuShellRunner
import com.example.sploot.ble.snoop.SnoopAutoFetcher
import com.example.sploot.ble.snoop.SnoopCaptureStore
import com.example.sploot.data.db.SplootDatabase
import com.example.sploot.data.export.ExportManager
import com.example.sploot.data.repo.RecoveryRepository
import com.example.sploot.data.repo.SessionRepository
import com.example.sploot.tailbridge.Spo2Repository
import com.example.sploot.tailbridge.Spo2SyncCoordinator
import com.example.sploot.tailbridge.TailBridgeClient
import com.example.sploot.ml.EngineRegistry
import com.example.sploot.ml.ModelLoader
import com.example.sploot.ml.SleepStagingEngine
import com.example.sploot.processing.ProcessNightUseCase
import com.example.sploot.processing.RestageAllUseCase
import com.example.sploot.recording.SessionManager
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsPrefs: DataStore<Preferences> by preferencesDataStore(name = "sploot_settings")

/** Manual-DI container owned by the [com.example.sploot.SplootApplication]. */
class AppContainer(val context: Context) {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // ---- persistence ----
    val database: SplootDatabase = SplootDatabase.get(context)
    val sessionRepo = SessionRepository(database)
    val recoveryRepo = RecoveryRepository(database.dailyBaselineDao())
    val spo2Repo = Spo2Repository(database.spo2NightDao())

    // ---- BLE + recording ----
    val polarClient = PolarBleClient(context)
    val deviceRepo = PolarDeviceRepository(context, polarClient, appScope)
    val sessionManager = SessionManager.get(context)

    // ---- ML ----
    private val modelLoader = ModelLoader(
        assets = { name -> runCatching { context.assets.open(name) }.getOrNull() },
        modelDir = File(context.filesDir, "models"),
    )

    val settingsStore = SettingsStore(context)

    /**
     * Builds the currently-selected engine (fresh model load each night).
     * Falls back to the heuristic engine when the selected id has no loadable
     * model (the bundled ONNX files are placeholders; the heuristic engine is
     * the default and needs no model file).
     */
    fun engine(): SleepStagingEngine {
        val id = settingsStore.cachedEngineId
        if (id == EngineRegistry.HEURISTIC) {
            return EngineRegistry.create(EngineRegistry.HEURISTIC, null)
        }
        return try {
            EngineRegistry.create(id, modelLoader.load(id))
        } catch (e: Exception) {
            EngineRegistry.create(EngineRegistry.HEURISTIC, null)
        }
    }

    fun modelInstaller() = modelLoader

    // ---- processing + export ----
    val processNight = ProcessNightUseCase(
        repo = sessionRepo,
        recoveryRepo = recoveryRepo,
        engineProvider = { engine() },
        assets = { name -> runCatching { context.assets.open(name) }.getOrNull() },
    )

    /** Re-stages every stored night with the current engine (Settings action). */
    val restageAll = RestageAllUseCase(
        repo = sessionRepo,
        recoveryRepo = recoveryRepo,
        engineProvider = { engine() },
    )

    // ---- automated btsnoop capture (Phase 12) ----
    val snoopCaptureStore = SnoopCaptureStore(context)
    val snoopAutoFetcher = SnoopAutoFetcher(
        runner = ShizukuShellRunner(),
        cacheFile = File(context.cacheDir, "btsnoop_auto.log"),
    )
    val morningCapture = MorningCaptureCoordinator(
        context = context,
        fetcher = snoopAutoFetcher,
        store = snoopCaptureStore,
        processNight = processNight,
        recoveryRepo = recoveryRepo,
        repo = sessionRepo,
        deviceRepo = deviceRepo,
        puller = PolarOfflineRecordingPuller(polarClient),
    )

    val exportManager = ExportManager(context, sessionRepo)

    // ---- Garmin SpO2 via TailBridge ----
    /** Set once the DataStore settings have been read; null until then. */
    @Volatile var tailBridgeClient: TailBridgeClient? = null
        private set

    val spo2Sync = Spo2SyncCoordinator(
        clientProvider = { tailBridgeClient },
        repo = spo2Repo,
        settings = settingsStore,
        clock = { System.currentTimeMillis() },
    )

    fun sessionsRoot(): File = File(context.filesDir, "sessions")

    /** Builds the bridge client from the saved settings (call after [SettingsStore.warmCache]). */
    fun refreshTailBridgeClient() {
        tailBridgeClient = settingsStore.cachedTailBridgeUrl.trim().takeIf { it.isNotEmpty() }?.let {
            TailBridgeClient(it, settingsStore.cachedTailBridgeKey)
        }
    }
}

/** Engine selection persisted in DataStore ("sploot-ibi-cnn" default). */
class SettingsStore(private val context: Context) {

    private val key = stringPreferencesKey("staging_engine")

    val engineId: Flow<String> = context.settingsPrefs.data.map {
        // Default to the raw-IBI network (validated vs sleep² at κ 0.736).
        // A stored legacy value (heuristic/seq/gbdt) still wins until changed.
        it[key] ?: EngineRegistry.IBI
    }

    @Volatile var cachedEngineId: String = EngineRegistry.IBI
        private set

    /** True once the 2026-12-06 contiguous-pair rMSSD summary backfill has run. */
    private val summariesBackfilledKey = booleanPreferencesKey("summaries_rmssd_backfilled_v1")
    val summariesBackfilled: Flow<Boolean> = context.settingsPrefs.data.map { it[summariesBackfilledKey] ?: false }

    suspend fun markSummariesBackfilled() {
        context.settingsPrefs.edit { it[summariesBackfilledKey] = true }
    }

    suspend fun warmCache() {
        cachedEngineId = engineId.first()
        cachedTailBridgeUrl = tailBridgeUrl.first()
        cachedTailBridgeKey = tailBridgeKey.first()
    }

    suspend fun setEngineId(id: String) {
        require(id in EngineRegistry.ALL) { "unknown engine id $id" }
        context.settingsPrefs.edit { it[key] = id }
        cachedEngineId = id
    }

    // ---- TailBridge (Garmin SpO2) ----
    private val bridgeUrlKey = stringPreferencesKey("tailbridge_url")
    private val bridgeKeyKey = stringPreferencesKey("tailbridge_key")
    private val spo2AutoKey = booleanPreferencesKey("spo2_auto_sync")
    private val spo2LastSyncKey = longPreferencesKey("spo2_last_sync_ms")
    private val spo2LastResultKey = stringPreferencesKey("spo2_last_result")

    val tailBridgeUrl: Flow<String> = context.settingsPrefs.data.map { it[bridgeUrlKey] ?: "" }
    val tailBridgeKey: Flow<String> = context.settingsPrefs.data.map { it[bridgeKeyKey] ?: "" }

    /** Auto-pull each night's SpO2 curve when the bridge is reachable. Default on. */
    val spo2AutoSync: Flow<Boolean> = context.settingsPrefs.data.map { it[spo2AutoKey] ?: true }

    /** Wall-clock of the last successful sync (epoch ms), 0 when never. */
    val spo2LastSyncMs: Flow<Long> = context.settingsPrefs.data.map { it[spo2LastSyncKey] ?: 0L }

    /** Human-readable outcome of the last sync attempt, shown in Settings. */
    val spo2LastResult: Flow<String> = context.settingsPrefs.data.map { it[spo2LastResultKey] ?: "" }

    @Volatile var cachedTailBridgeUrl: String = ""
        private set
    @Volatile var cachedTailBridgeKey: String = ""
        private set

    suspend fun setTailBridge(url: String, key: String) {
        context.settingsPrefs.edit {
            it[bridgeUrlKey] = url.trim()
            it[bridgeKeyKey] = key.trim()
        }
        cachedTailBridgeUrl = url.trim()
        cachedTailBridgeKey = key.trim()
    }

    suspend fun setSpo2AutoSync(enabled: Boolean) {
        context.settingsPrefs.edit { it[spo2AutoKey] = enabled }
    }

    suspend fun recordSpo2Sync(result: String, success: Boolean) {
        context.settingsPrefs.edit {
            it[spo2LastResultKey] = result
            if (success) it[spo2LastSyncKey] = System.currentTimeMillis()
        }
    }
}
