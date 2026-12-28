package dev.utubo.notifypill

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class MacroCommandReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_NOTIFY = "np.notify"
        const val ACTION_CALL = "np.call"
        const val ACTION_CUSTOM = "np.custom"

        const val EXTRA_PATTERN = "pattern"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val cmd = resolveCommand(intent) ?: return

        Log.d("NotifyPill", "Queued cmd: $cmd")
        BleManager.enqueueCommand(context.applicationContext, cmd)
    }

    private fun resolveCommand(intent: Intent): String? = when (intent.action) {
        ACTION_NOTIFY -> "1"
        ACTION_CALL -> "2"
        ACTION_CUSTOM -> {
            val rawPattern = intent.getStringExtra(EXTRA_PATTERN)?.trim()
            normalizeCustomPattern(rawPattern)
        }
        else -> {
            Log.w("NotifyPill", "Ignored unsupported action: ${intent.action}")
            null
        }
    }

    private fun normalizeCustomPattern(raw: String?): String? {
        if (raw.isNullOrBlank()) {
            Log.w("NotifyPill", "Missing pattern extra for $ACTION_CUSTOM")
            return null
        }

        val body = raw.removePrefix("P:").removePrefix("p:").trim()
        val tokens = body.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null

        val valid = tokens.all { token ->
            token.toIntOrNull()?.let { it in 0..5000 } == true
        }
        if (!valid) {
            Log.w("NotifyPill", "Invalid pattern values: $raw")
            return null
        }

        return "P:${tokens.joinToString(",")}"
    }
}