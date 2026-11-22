package chat.tox.ktox

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Start Tox on boot when [KTox.stayConnected] is true. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED || !KTox.of(context).stayConnected) return
        try {
            context.startForegroundService(Intent(context, ToxService::class.java))
        } catch (_: IllegalStateException) {
            // Android didn't let us start the service. We'll connect when the user opens kTox.
        }
    }
}
