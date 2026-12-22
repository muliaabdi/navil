package com.bandnav.android

import android.app.Application
import com.bandnav.android.service.BandPreferences
import com.bandnav.android.service.MiBandBleManager
import com.bandnav.android.service.MiBandSppClient
import com.bandnav.android.service.NavigationRepository
import org.osmdroid.config.Configuration

class BandNavApplication : Application() {
    lateinit var preferences: BandPreferences
        private set

    lateinit var navigationRepository: NavigationRepository
        private set

    lateinit var bleManager: MiBandBleManager
        private set

    lateinit var sppClient: MiBandSppClient
        private set

    override fun onCreate() {
        super.onCreate()
        Configuration.getInstance().userAgentValue = "$packageName/0.1.0"
        preferences = BandPreferences(this)
        navigationRepository = NavigationRepository(this)
        bleManager = MiBandBleManager(this)
        sppClient = MiBandSppClient(this)
    }
}
