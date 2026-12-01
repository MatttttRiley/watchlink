package com.philbert.watchlink.ble

import android.content.Context
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Local alarm for a find-phone command. This is not call audio. */
class PhoneRinger(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var ringtone: Ringtone? = null
    private var stopRunnable: Runnable? = null

    fun start(durationSec: Int) {
        main.post {
            stopOnMain()
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(context, uri)?.also { it.play() }
            vibrator()?.let { vibrator ->
                val pattern = longArrayOf(0, 500, 300)
                if (Build.VERSION.SDK_INT >= 26) {
                    vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(pattern, 0)
                }
            }
            val stop = Runnable { stopOnMain() }
            stopRunnable = stop
            main.postDelayed(stop, durationSec.coerceIn(1, 60) * 1000L)
        }
    }

    fun stop() {
        main.post { stopOnMain() }
    }

    private fun stopOnMain() {
        stopRunnable?.let { main.removeCallbacks(it) }
        stopRunnable = null
        ringtone?.stop()
        ringtone = null
        vibrator()?.cancel()
    }

    private fun vibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= 31) {
            val manager = context.getSystemService(VibratorManager::class.java)
            manager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }
}
