package mobile.racemaster.di

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import mobile.racemaster.BuildConfig
import mobile.racemaster.appupdate.AppUpdateRepository
import mobile.racemaster.battery.BatteryRepository
import mobile.racemaster.beacons.BeaconRepository
import mobile.racemaster.beacons.BeaconScanEngine
import mobile.racemaster.beacons.DxCp27Client
import mobile.racemaster.beacons.RangeSampleLogger
import mobile.racemaster.bibsmode.BibSpeaker
import mobile.racemaster.bibsmode.BibsModeRepository
import mobile.racemaster.ble.BleSubprocessConnection
import mobile.racemaster.closemode.CloseModeRepository
import mobile.racemaster.countmode.CountModeRepository
import mobile.racemaster.data.db.ALL_MIGRATIONS
import mobile.racemaster.data.db.RacemasterDatabase
import mobile.racemaster.localserver.AnnouncedRaceRepository
import mobile.racemaster.localserver.LocalServerRepository
import mobile.racemaster.localserver.WifiWebAppStatusRepository
import mobile.racemaster.mule.MulePullClient
import mobile.racemaster.mule.MuleRepository
import mobile.racemaster.mule.MuleSyncEngine
import mobile.racemaster.peersync.PeerGroupDetector
import mobile.racemaster.peersync.PeerRecordExchange
import mobile.racemaster.peersync.PeerSyncEngine
import mobile.racemaster.peersync.PeerSyncRepository
import mobile.racemaster.platformstatus.BleConnectionLog
import mobile.racemaster.platformstatus.BluetoothStateRepository
import mobile.racemaster.platformstatus.LocationStateRepository
import mobile.racemaster.progress.ProgressRepository
import mobile.racemaster.race.RaceRepository
import mobile.racemaster.serverstatus.ServerStatusRepository
import mobile.racemaster.serversync.MuleSyncClient
import mobile.racemaster.settings.SettingsRepository
import mobile.racemaster.timemode.TimeModeRepository
import mobile.racemaster.util.Beeper
import java.io.File

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "app_settings")

interface AppContainer {
    val raceRepository: RaceRepository
    val timeModeRepository: TimeModeRepository
    val bibsModeRepository: BibsModeRepository
    val settingsRepository: SettingsRepository
    val muleRepository: MuleRepository
    val muleSyncEngine: MuleSyncEngine
    val beaconScanEngine: BeaconScanEngine
    val serverStatusRepository: ServerStatusRepository
    val appUpdateRepository: AppUpdateRepository
    val bluetoothStateRepository: BluetoothStateRepository
    val locationStateRepository: LocationStateRepository
    val batteryRepository: BatteryRepository
    val progressRepository: ProgressRepository
    val bibSpeaker: BibSpeaker
    val beaconRepository: BeaconRepository
    val rangeSampleLogger: RangeSampleLogger
    val closeModeRepository: CloseModeRepository
    val countModeRepository: CountModeRepository
    val peerSyncRepository: PeerSyncRepository
    val peerGroupDetector: PeerGroupDetector
    val peerSyncEngine: PeerSyncEngine
    val peerRecordExchange: PeerRecordExchange
    val bleConnectionLog: BleConnectionLog
    val bleSubprocessConnection: BleSubprocessConnection
    val localServerRepository: LocalServerRepository
    val announcedRaceRepository: AnnouncedRaceRepository
    val wifiWebAppStatusRepository: WifiWebAppStatusRepository
}

class DefaultAppContainer(context: Context) : AppContainer {
    private val database: RacemasterDatabase by lazy {
        Room.databaseBuilder(context, RacemasterDatabase::class.java, "racemaster.db")
            .addMigrations(*ALL_MIGRATIONS)
            .apply {
                // Debug builds only — see ALL_MIGRATIONS: a release build with a missing Migration
                // must fail loudly, not quietly wipe a race.
                if (BuildConfig.DEBUG) fallbackToDestructiveMigration(dropAllTables = true)
            }
            .build()
    }

    override val settingsRepository: SettingsRepository by lazy {
        SettingsRepository(context.dataStore) {
            // Survives an uninstall (stable per phone and signing key), so the default name and id do too.
            android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
        }
    }

    override val bleConnectionLog: BleConnectionLog by lazy {
        BleConnectionLog(context, settingsRepository)
    }

    // bind() right away, not lazily-on-first-use — the first real scan/connect call shouldn't
    // also be the one paying for the initial bindService()/onServiceConnected() round trip (see
    // BleSubprocessConnection's own doc for why this is a bound, not started, Service).
    override val bleSubprocessConnection: BleSubprocessConnection by lazy {
        BleSubprocessConnection(context).also { it.bind() }
    }

    override val raceRepository: RaceRepository by lazy {
        RaceRepository(
            database,
            database.raceDao(),
            database.historyLineDao(),
            database.lineSyncDao(),
            settingsRepository,
        )
    }

    override val timeModeRepository: TimeModeRepository by lazy {
        TimeModeRepository(database, database.raceDao(), database.historyLineDao(), raceRepository)
    }

    override val bibsModeRepository: BibsModeRepository by lazy {
        BibsModeRepository(database, database.raceDao(), database.historyLineDao(), raceRepository)
    }

    private val muleSyncClient: MuleSyncClient by lazy { MuleSyncClient() }

    // Dependency-free leaf object — see its own doc for why neither MuleRepository nor
    // LocalServerRepository/LocalHttpServer can depend on the other directly.
    override val announcedRaceRepository: AnnouncedRaceRepository by lazy { AnnouncedRaceRepository() }

    override val wifiWebAppStatusRepository: WifiWebAppStatusRepository by lazy { WifiWebAppStatusRepository() }

    override val muleRepository: MuleRepository by lazy {
        MuleRepository(
            database.pulledRecordDao(), settingsRepository,
            MulePullClient(bleConnectionLog, bluetoothStateRepository, bleSubprocessConnection), muleSyncClient,
            raceRepository, database.knownDeviceDao(), bluetoothStateRepository, announcedRaceRepository,
        )
    }

    override val muleSyncEngine: MuleSyncEngine by lazy {
        MuleSyncEngine(
            muleRepository, bluetoothStateRepository, raceRepository, timeModeRepository, bibsModeRepository,
            countModeRepository, closeModeRepository, settingsRepository, progressRepository,
            bleConnectionLog,
        )
    }

    override val peerGroupDetector: PeerGroupDetector by lazy {
        PeerGroupDetector(peerSyncRepository)
    }

    override val peerRecordExchange: PeerRecordExchange by lazy {
        PeerRecordExchange(raceRepository, peerSyncRepository)
    }

    override val peerSyncEngine: PeerSyncEngine by lazy {
        PeerSyncEngine(muleRepository, raceRepository, settingsRepository, peerGroupDetector, peerSyncRepository, bluetoothStateRepository, bleConnectionLog, peerRecordExchange)
    }

    override val beaconScanEngine: BeaconScanEngine by lazy {
        BeaconScanEngine(
            muleRepository, progressRepository, settingsRepository, raceRepository, bibsModeRepository, bibSpeaker,
            Beeper(context), bluetoothStateRepository, bleConnectionLog,
        )
    }

    override val serverStatusRepository: ServerStatusRepository by lazy {
        ServerStatusRepository(muleSyncClient)
    }

    override val appUpdateRepository: AppUpdateRepository by lazy {
        AppUpdateRepository(
            muleSyncClient, settingsRepository, CoroutineScope(SupervisorJob() + Dispatchers.Default),
            File(context.cacheDir, "updates"), BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, BuildConfig.DEBUG,
        )
    }

    override val bluetoothStateRepository: BluetoothStateRepository by lazy {
        BluetoothStateRepository(context)
    }

    override val locationStateRepository: LocationStateRepository by lazy {
        LocationStateRepository(context)
    }

    override val batteryRepository: BatteryRepository by lazy {
        BatteryRepository(context)
    }

    override val progressRepository: ProgressRepository by lazy {
        ProgressRepository(muleSyncClient, database.progressDao(), database.targetedProgressDao())
    }

    override val bibSpeaker: BibSpeaker by lazy { BibSpeaker(context) }

    /** Constructs, on a background thread, the heavy lazily-built objects the first screen and the sync services would otherwise
     *  build on the main thread — the HTTP client and the Mule/peer sync object graph. Measured on mighty-bunting (Android 9,
     *  2026-12-14): building them inside the first frame and the services' onCreate was ~25% of a ~14 s cold start whose single
     *  worst stall (~9 s) once made LocalServerService miss Android's 10 s startForeground() deadline and crash the app. The
     *  `by lazy` delegates are synchronized, so a main-thread caller that gets there first simply waits for (or does) the same
     *  work it did before; nothing here is main-thread-affine (no Handler/Looper in these classes). Not warmed: bibSpeaker
     *  (TextToSpeech binds through the main thread, see RacemasterApplication) and the beacon engine that holds it. */
    fun warmUpInBackground() {
        Thread({
            try {
                muleSyncClient.warmUp()
                serverStatusRepository
                muleRepository
                muleSyncEngine
                peerSyncEngine
                runBlocking {
                    progressRepository.purgeViaTargets()
                    muleRepository.purgeViaLeftovers()
                }
            } catch (e: Throwable) {
                Log.w("DefaultAppContainer", "background warm-up failed; the main thread will build these on first use", e)
            }
        }, "container-warmup").start()
    }

    override val beaconRepository: BeaconRepository by lazy { BeaconRepository(DxCp27Client()) }

    override val rangeSampleLogger: RangeSampleLogger by lazy { RangeSampleLogger(context) }

    override val closeModeRepository: CloseModeRepository by lazy {
        CloseModeRepository(database, database.raceDao(), database.historyLineDao())
    }

    override val countModeRepository: CountModeRepository by lazy {
        CountModeRepository(database, database.raceDao(), database.historyLineDao())
    }

    override val peerSyncRepository: PeerSyncRepository by lazy {
        PeerSyncRepository(database.peerSeenRecordDao())
    }

    override val localServerRepository: LocalServerRepository by lazy {
        LocalServerRepository(
            context, settingsRepository, raceRepository, muleRepository, progressRepository, announcedRaceRepository,
            wifiWebAppStatusRepository, bluetoothStateRepository.dataTransfers,
        )
    }
}