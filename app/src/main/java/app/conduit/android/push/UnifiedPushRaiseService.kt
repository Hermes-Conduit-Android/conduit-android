package app.conduit.android.push

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/** Exported UnifiedPush AND_3 service allowing distributors to bind during Doze. */
class UnifiedPushRaiseService : Service() {
    private val binder = Binder()
    override fun onBind(intent: Intent?): IBinder = binder
}
