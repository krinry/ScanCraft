package com.krinry.scancraft.ui.theme

import android.graphics.Color
import android.os.Build
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat

/**
 * Ensures full-screen Compose [androidx.compose.ui.window.Dialog] windows properly participate
 * in edge-to-edge layout and receive accurate status/navigation bar insets on Android 15+.
 */
@Composable
fun ConfigureEdgeToEdgeDialogWindow() {
    val view = LocalView.current
    val dialogWindow = (view.parent as? DialogWindowProvider)?.window ?: return

    SideEffect {
        WindowCompat.setDecorFitsSystemWindows(dialogWindow, false)
        dialogWindow.clearFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_DIM_BEHIND
        )
        dialogWindow.addFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR or
                WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS
        )
        val attrs = dialogWindow.attributes
        attrs.width = WindowManager.LayoutParams.MATCH_PARENT
        attrs.height = WindowManager.LayoutParams.MATCH_PARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            attrs.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            attrs.fitInsetsTypes = 0
            attrs.fitInsetsSides = 0
        }
        dialogWindow.attributes = attrs
        dialogWindow.statusBarColor = Color.TRANSPARENT
        dialogWindow.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            dialogWindow.isNavigationBarContrastEnforced = false
        }
        ViewCompat.requestApplyInsets(dialogWindow.decorView)
    }
}
