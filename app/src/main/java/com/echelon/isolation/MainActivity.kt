package com.echelon.isolation

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.echelon.isolation.ui.EchelonViewModel
import com.echelon.isolation.ui.screens.IsolationDashboardScreen
import com.echelon.isolation.ui.theme.EchelonTheme

class MainActivity : ComponentActivity() {

    private val viewModel: EchelonViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            EchelonTheme(superActuaTrueBlack = settings.superActuaTrueBlack) {
                IsolationDashboardScreen(viewModel = viewModel)
            }
        }
    }
}
