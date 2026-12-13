package com.callagent.gateway

import android.app.Application
import android.content.Context
import android.media.AudioManager
import com.callagent.gateway.BuildConfig
import android.os.StrictMode
import android.util.Log

class GatewayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Allow network on main thread — this is a headless gateway service,
        // not a UI app.  GSM callbacks arrive on the main thread and need to
        // trigger short UDP sends (SIP INVITE / BYE).
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder().permitAll().build()
        )
        Log.i("GatewayApp", "SIP-GSM Gateway v${BuildConfig.VERSION_NAME} started")
        // Settings live in device-protected storage so the gateway can run
        // before the first unlock; carry over what an older build left in CE.
        Storage.migrate(this)
        recoverA10Audio(this)
    }
}

internal fun recoverA10Audio(context: Context) {
    // A killed process can miss the normal RTP teardown. Only repair
    // the flag that a previous session on this exact firmware owned.
    if (A10Bridge.matches(android.os.Build.MODEL, android.os.Build.DEVICE,
            android.os.Build.HARDWARE, android.os.Build.DISPLAY)) {
        val prefs = Storage.prefs(context, A10Bridge.PREFS)
        if (prefs.contains(A10Media.ORIGINAL) && !a10Media(context).recover()) {
            Log.e("GatewayApp", "A10 media recovery pending")
        }
        if (prefs.getBoolean(A10Bridge.PENDING, false)) {
            try {
                val am = context.getSystemService(AudioManager::class.java)
                am.setParameters(A10Bridge.KEY + "=false")
                if (am.getParameters(A10Bridge.KEY) == A10Bridge.KEY + "=false") {
                    prefs.edit().remove(A10Bridge.PENDING).commit()
                }
            } catch (e: Exception) { Log.e("GatewayApp", "A10 audio recovery failed", e) }
        }
    }
}

internal fun a10Media(context: Context): A10Media {
    val am = context.getSystemService(AudioManager::class.java)
    val stream = AudioManager.STREAM_MUSIC
    val prefs = Storage.prefs(context, A10Bridge.PREFS)
    val key = A10Media.ORIGINAL
    return A10Media(
        { am.getStreamMaxVolume(stream) },
        { am.getStreamVolume(stream) },
        { level -> am.setStreamVolume(stream, level, 0) },
        { if (prefs.contains(key)) prefs.getInt(key, -1) else null },
        { value ->
            val ok = if (value == null) prefs.edit().remove(key).commit()
                     else prefs.edit().putInt(key, value).commit()
            if (ok) Log.i("A10Media", if (value == null) "Media restored to ${am.getStreamVolume(stream)}"
                                    else "Saved media level $value")
            ok
        })
}
