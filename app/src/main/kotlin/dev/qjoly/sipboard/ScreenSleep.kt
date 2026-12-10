package dev.qjoly.sipboard

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import dev.qjoly.sipboard.connectors.HomeAssistant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import java.time.LocalTime

/** Lets the panel lock the screen: `adb shell dpm set-active-admin dev.qjoly.sipboard/dev.qjoly.sipboard.ScreenAdmin`. */
class ScreenAdmin : DeviceAdminReceiver()

/** Applies [Settings.screenOff] from the service, since the activity is stopped while the screen is off. */
object ScreenSleep {
    private val active = MutableStateFlow(System.currentTimeMillis())
    private val _dimmed = MutableStateFlow(false)

    /** Without the device admin the screen cannot be turned off: the activity draws black at minimum brightness instead. */
    val dimmed: StateFlow<Boolean> = _dimmed

    private var sleptByUs = false

    /** A touch, or the screen turned on by hand: stay on for the rule's idle time. */
    fun touch() {
        active.value = System.currentTimeMillis()
    }

    fun start(ctx: Context, scope: CoroutineScope) = scope.launch {
        val power = ctx.getSystemService(PowerManager::class.java)
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(ctx, ScreenAdmin::class.java)
        val ticks = flow {
            while (true) {
                emit(Unit)
                delay(15_000)
            }
        }
        combine(PanelSettings.settings, HomeAssistant.states, active, ticks) { settings, states, lastActive, _ ->
            val rule = settings.screenOff ?: return@combine false
            val want = wantOff(rule, states[rule.entity], LocalTime.now()) ?: return@combine null
            want && System.currentTimeMillis() - lastActive > rule.idleSeconds * 1000L
        }.collect { off ->
            when {
                off == null -> Unit
                off -> {
                    sleptByUs = true
                    if (dpm.isAdminActive(admin)) {
                        if (power.isInteractive) dpm.lockNow()
                    } else {
                        _dimmed.value = true
                    }
                }
                else -> {
                    _dimmed.value = false
                    if (sleptByUs && !power.isInteractive) wake(power)
                    sleptByUs = false
                }
            }
        }
    }

    @Suppress("DEPRECATION") // The only way to turn the screen on from a service.
    private fun wake(power: PowerManager) {
        power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "sipboard:wake")
            .acquire(3_000)
    }
}

/** True inside the window while the entity is off, false otherwise, null while its state is unknown. */
internal fun wantOff(rule: ScreenOff, state: String?, now: LocalTime): Boolean? {
    val from = parseTime(rule.from) ?: return false
    val until = parseTime(rule.until) ?: return false
    val inside = if (from <= until) now >= from && now < until else now >= from || now < until
    if (!inside) return false
    return when (state) {
        null, "unknown", "unavailable" -> null
        else -> state != "on"
    }
}

private fun parseTime(text: String): LocalTime? = runCatching { LocalTime.parse(text.padStart(5, '0')) }.getOrNull()
