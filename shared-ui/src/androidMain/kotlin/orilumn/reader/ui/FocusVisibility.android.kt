package orilumn.reader.ui

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration

@Composable
actual fun hasPhysicalKeyboard(): Boolean =
    LocalConfiguration.current.keyboard != Configuration.KEYBOARD_NOKEYS
