package dev.qjoly.sipboard

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.qjoly.sipboard.ui.PanelScreen
import dev.qjoly.sipboard.ui.PanelTheme
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    // Android 8 brings the bars back once another app or a system dialog has had the screen.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() = WindowCompat.getInsetsController(window, window.decorView).run {
        hide(WindowInsetsCompat.Type.systemBars())
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Back over the lock screen once the panel turns the screen on again.
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(true) else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        hideSystemBars()
        PanelSettings.init(this)
        PanelPages.init(this)
        ContextCompat.startForegroundService(this, Intent(this, PanelService::class.java))
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(PanelSettings.settings, ScreenSleep.dimmed) { s, dimmed -> if (dimmed) 0f else s.brightness }
                    .collect { level ->
                        window.attributes = window.attributes.apply {
                            screenBrightness = level ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                        }
                    }
            }
        }
        setContent {
            PanelTheme {
                val dimmed by ScreenSleep.dimmed.collectAsStateWithLifecycle()
                Box(
                    Modifier.fillMaxSize().pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(pass = PointerEventPass.Initial, requireUnconsumed = false)
                            ScreenSleep.touch()
                        }
                    },
                ) {
                    PanelScreen()
                    // Swallows the touch that wakes it, so it does not also press what lies under.
                    if (dimmed) {
                        Box(
                            Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) {
                                awaitEachGesture { awaitFirstDown().consume() }
                            },
                        )
                    }
                }
            }
        }
    }
}
