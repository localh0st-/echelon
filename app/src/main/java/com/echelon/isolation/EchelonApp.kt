package com.echelon.isolation

import android.app.Application
import com.echelon.isolation.pipeline.IsolationCoordinator

class EchelonApp : Application() {

    lateinit var coordinator: IsolationCoordinator
        private set

    override fun onCreate() {
        super.onCreate()
        coordinator = IsolationCoordinator(applicationContext)
    }

    override fun onTerminate() {
        super.onTerminate()
        if (::coordinator.isInitialized) {
            coordinator.release()
        }
    }
}
