package chat.tox.ktox

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Handles the Hang up and Decline buttons in call notifications. */
class CallReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        KTox
            .of(context)
            .profiles.caller
            ?.hangUp()
    }
}
