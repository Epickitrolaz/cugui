package com.cugui.app

import android.app.Application
import com.cugui.app.core.protocol.ConnectionManager
import com.cugui.app.core.storage.AppRepository

class CuguiApp : Application() {
    lateinit var repository: AppRepository
        private set
    lateinit var connectionManager: ConnectionManager
        private set

    override fun onCreate() {
        super.onCreate()
        repository = AppRepository(this)
        connectionManager = ConnectionManager(this)
    }
}
