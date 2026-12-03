package com.rodada.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast

/** Copia música capturable a la bocina mientras el Y12 conserva la salida Bluetooth. */
class LocalAudioRelay : Service() {
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var player: AudioTrack? = null
    @Volatile private var projection: MediaProjection? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val token = intent?.getParcelableExtra(EXTRA_TOKEN, Intent::class.java)
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        if (active || token == null || resultCode == 0) {
            if (!active) stopSelf()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.relay_permission_title), NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(NOTIFICATION_ID, Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle(getString(R.string.relay_notification))
            .setOngoing(true)
            .build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        active = true
        Thread({ relay(resultCode, token) }, "RodadaAudioLocal").start()
        return START_NOT_STICKY
    }

    private fun relay(resultCode: Int, token: Intent) {
        try {
            val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, token)
                ?: error("Sin permiso de captura")
            projection = p
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, Handler(Looper.getMainLooper()))

            val manager = getSystemService(AudioManager::class.java)
            val speaker = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?: error("Sin bocina disponible")
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(p)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .excludeUid(applicationInfo.uid)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val inputSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(BUFFER_BYTES)
            val input = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(captureConfig)
                .setAudioFormat(format)
                .setBufferSizeInBytes(inputSize)
                .build()
            recorder = input
            if (input.state != AudioRecord.STATE_INITIALIZED) error("No inicia captura")

            val outputSize = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(BUFFER_BYTES)
            val output = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build())
                .setBufferSizeInBytes(outputSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            player = output
            if (output.state != AudioTrack.STATE_INITIALIZED || !output.setPreferredDevice(speaker)) {
                error("No se pudo seleccionar la bocina")
            }
            output.play()
            input.startRecording()
            val bytes = ByteArray(BUFFER_BYTES)
            var routeChecked = false
            while (active) {
                val count = input.read(bytes, 0, bytes.size)
                if (count < 0) error("Falló captura: $count")
                if (count == 0) continue
                var offset = 0
                while (offset < count && active) {
                    val written = output.write(bytes, offset, count - offset)
                    if (written <= 0) error("Falló reproducción: $written")
                    offset += written
                }
                if (!routeChecked && output.routedDevice != null) {
                    if (output.routedDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                        error("La salida local no es la bocina")
                    }
                    routeChecked = true
                }
            }
        } catch (e: Exception) {
            if (active) {
                Log.e(TAG, "Puente local falló", e)
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(this, R.string.relay_failed, Toast.LENGTH_LONG).show()
                }
            }
        } finally {
            stopSelf()
        }
    }

    override fun onDestroy() {
        active = false
        try { recorder?.stop() } catch (_: Exception) { }
        try { player?.stop() } catch (_: Exception) { }
        recorder?.release()
        player?.release()
        projection?.stop()
        recorder = null
        player = null
        projection = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_TOKEN = "projection_token"
        @Volatile var active = false
            private set
        private const val TAG = "RodadaAudioLocal"
        private const val CHANNEL = "rodada_audio_local"
        private const val NOTIFICATION_ID = 44
        private const val SAMPLE_RATE = 48_000
        private const val BUFFER_BYTES = 8_192
    }
}
