package mobile.racemaster.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import mobile.racemaster.data.battery.BatteryRepository
import mobile.racemaster.data.beacon.BeaconRepository
import mobile.racemaster.data.beacon.BeaconScanEngine
import mobile.racemaster.data.beacon.DxCp27Client
import mobile.racemaster.data.beacon.RangeSampleLogger
import mobile.racemaster.data.ble.BleSubprocessConnection
import mobile.racemaster.BuildConfig
import mobile.racemaster.data.db.ALL_MIGRATIONS
import mobile.racemaster.data.db.RacemasterDatabase
import mobile.racemaster.data.localserver.AnnouncedRaceRepository
import mobile.racemaster.data.localserver.LocalServerRepository
import mobile.racemaster.data.localserver.WifiWebAppStatusRepository
import mobile.racemaster.data.mule.BleConnectionLog
import mobile.racemaster.data.mule.BluetoothStateRepository
import mobile.racemaster.data.mule.LocationStateRepository
import mobile.racemaster.data.mule.MulePullClient
import mobile.racemaster.data.mule.MuleRepository
import mobile.racemaster.data.mule.MuleSyncClient
import mobile.racemaster.data.mule.MuleSyncEngine
import mobile.racemaster.data.mule.ProgressRepository
import mobile.racemaster.data.mule.ServerStatusRepository
import mobile.racemaster.data.peersync.PeerGroupDetector
import mobile.racemaster.data.peersync.PeerSyncEngine
import mobile.racemaster.data.peersync.PeerSyncRepository
import mobile.racemaster.data.repository.BibsModeRepository
import mobile.racemaster.data.repository.CloseModeRepository
import mobile.racemaster.data.repository.CountModeRepository
import mobile.racemaster.data.repository.RaceRepository
import mobile.racemaster.data.repository.TimeModeRepository
import mobile.racemaster.data.settings.SettingsRepository
import mobile.racemaster.util.Beeper
import mobile.racemaster.util.BibSpeaker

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
        SettingsRepository(context.dataStore)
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

    override val peerSyncEngine: PeerSyncEngine by lazy {
        PeerSyncEngine(muleRepository, raceRepository, settingsRepository, peerGroupDetector, peerSyncRepository, bluetoothStateRepository, bleConnectionLog, countModeRepository)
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
            wifiWebAppStatusRepository,
        )
    }
}