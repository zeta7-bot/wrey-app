package dev.wrey.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.wrey.app.ui.HomeScreen
import dev.wrey.app.ui.ModuleScreen
import dev.wrey.app.ui.SettingsScreen
import dev.wrey.app.ui.WreyTheme

sealed interface Screen {
    data object Home : Screen
    data object Settings : Screen
    data class Module(val moduleId: String) : Screen
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WreyTheme {
                var screen by remember { mutableStateOf<Screen>(Screen.Home) }

                when (val current = screen) {
                    is Screen.Home -> HomeScreen(
                        onOpenModule = { screen = Screen.Module(it) },
                        onOpenSettings = { screen = Screen.Settings },
                    )
                    is Screen.Settings -> SettingsScreen(onBack = { screen = Screen.Home })
                    is Screen.Module -> ModuleScreen(moduleId = current.moduleId, onBack = { screen = Screen.Home })
                }
            }
        }
    }
}
