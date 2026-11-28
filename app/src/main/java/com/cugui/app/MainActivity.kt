package com.cugui.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.cugui.app.core.logging.EmulationLogService
import com.cugui.app.ui.screens.MainScreen
import com.cugui.app.ui.theme.CuguiTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as CuguiApp
        if (app.repository.settings.value.backgroundLogging) {
            runCatching { EmulationLogService.start(this) }
        }
        setContent {
            val settings by app.repository.settings.collectAsState()
            CuguiTheme(
                themePreference = settings.theme,
                dynamicColor = settings.dynamicColor
            ) {
                MainScreen(
                    connectionManager = app.connectionManager,
                    repository = app.repository
                )
            }
        }
    }
}
