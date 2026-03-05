package com.pipcam.server

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.util.Range
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

class CameraStreamService : android.app.Service() {

    companion object {
        private const val TAG = "CameraStreamService"
        private const val CHANNEL_ID = "pipcam_channel"
        private const val NOTIFICATION_ID = 1
        const val FRAME_WIDTH = 640
        const val FRAME_HEIGHT = 480
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

        // Intent actions for notification buttons
        const val ACTION_TOGGLE_CAMERA = "com.pipcam.TOGGLE_CAMERA"
        const val ACTION_TOGGLE_MIC = "com.pipcam.TOGGLE_MIC"
        const val ACTION_SWITCH_CAMERA = "com.pipcam.SWITCH_CAMERA"
    }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var audioThread: HandlerThread? = null
    private var audioHandler: Handler? = null
    private val cameraOpenCloseLock = Semaphore(1)

    private var audioRecord: AudioRecord? = null
    private var isAudioRecording = false

    private var mjpegServer: MjpegServer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // State
    private var isCameraEnabled = true
    private var isMicEnabled = true
    private var isUsingFrontCamera = false

    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_TOGGLE_CAMERA -> toggleCamera()
                ACTION_TOGGLE_MIC -> toggleMic()
                ACTION_SWITCH_CAMERA -> switchCamera()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireWakeLock()
        startForeground(NOTIFICATION_ID, buildNotification())
        ContextCompat.registerReceiver(
            this,
            controlReceiver,
            IntentFilter().apply {
                addAction(ACTION_TOGGLE_CAMERA)
                addAction(ACTION_TOGGLE_MIC)
                addAction(ACTION_SWITCH_CAMERA)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        startBackgroundThread()
        startServer()
        openCamera()
        startAudioCapture()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        unregisterReceiver(controlReceiver)
        stopAudioCapture()
        closeCamera()
        stopBackgroundThread()
        mjpegServer?.stop()
        wakeLock?.release()
        super.onDestroy()
    }

    // --- Controls ---

    private fun toggleCamera() {
        isCameraEnabled = !isCameraEnabled
        if (isCameraEnabled) {
            openCamera()
        } else {
            closeCamera()
            mjpegServer?.pushBlackFrame()
        }
        updateNotification()
    }

    private fun toggleMic() {
        isMicEnabled = !isMicEnabled
        if (isMicEnabled) {
            startAudioCapture()
        } else {
            stopAudioCapture()
        }
        updateNotification()
    }

    private fun switchCamera() {
        isUsingFrontCamera = !isUsingFrontCamera
        closeCamera()
        openCamera()
        updateNotification()
    }

    // --- Notification ---

    private fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun makePendingIntent(action: String): PendingIntent {
        val intent = Intent(action)
        return PendingIntent.getBroadcast(
            this, action.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(): Notification {
        val cameraLabel = if (isCameraEnabled) "📷 Cam ON" else "📷 Cam OFF"
        val micLabel = if (isMicEnabled) "🎤 Mic ON" else "🎤 Mic OFF"
        val switchLabel = if (isUsingFrontCamera) "🔄 Front" else "🔄 Back"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PiPCam Streaming")
            .setContentText("Port 4747 | ${if (isCameraEnabled) "Camera ON" else "Camera OFF"} | ${if (isMicEnabled) "Mic ON" else "Mic OFF"}")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .addAction(0, cameraLabel, makePendingIntent(ACTION_TOGGLE_CAMERA))
            .addAction(0, micLabel, makePendingIntent(ACTION_TOGGLE_MIC))
            .addAction(0, switchLabel, makePendingIntent(ACTION_SWITCH_CAMERA))
            .build()
    }

    // --- Server ---

    private fun startServer() {
        mjpegServer = MjpegServer(4747)
        mjpegServer?.start()
    }

    // --- Threads ---

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("CameraBackground").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
        audioThread = HandlerThread("AudioBackground").also { it.start() }
        audioHandler = Handler(audioThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        backgroundThread?.join()
        backgroundThread = null
        backgroundHandler = null
        audioThread?.quitSafely()
        audioThread?.join()
        audioThread = null
        audioHandler = null
    }

    // --- Camera ---

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val facing = if (isUsingFrontCamera)
                CameraCharacteristics.LENS_FACING_FRONT
            else
                CameraCharacteristics.LENS_FACING_BACK

            val cameraId = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == facing
            } ?: manager.cameraIdList.firstOrNull() ?: return

            if (!cameraOpenCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) return

            imageReader = ImageReader.newInstance(
                FRAME_WIDTH, FRAME_HEIGHT, ImageFormat.JPEG, 3
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        mjpegServer?.pushFrame(bytes)
                    } finally {
                        image.close()
                    }
                }, backgroundHandler)
            }

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraOpenCloseLock.release()
                    cameraDevice = camera
                    createCaptureSession()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    cameraOpenCloseLock.release()
                    camera.close()
                    cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    cameraOpenCloseLock.release()
                    camera.close()
                    cameraDevice = null
                }
            }, backgroundHandler)

        } catch (e: Exception) {
            Log.e(TAG, "Failed to open camera", e)
        }
    }

    private fun createCaptureSession() {
        try {
            val surface = imageReader!!.surface
            cameraDevice?.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        val request = cameraDevice!!.createCaptureRequest(
                            CameraDevice.TEMPLATE_PREVIEW
                        ).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                                Range(25, 25))
                        }.build()
                        session.setRepeatingRequest(request, null, backgroundHandler)
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Capture session config failed")
                    }
                },
                backgroundHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create capture session", e)
        }
    }

    private fun closeCamera() {
        try {
            cameraOpenCloseLock.acquire()
            captureSession?.close(); captureSession = null
            cameraDevice?.close(); cameraDevice = null
            imageReader?.close(); imageReader = null
        } catch (e: Exception) {
            Log.e(TAG, "Error closing camera", e)
        } finally {
            cameraOpenCloseLock.release()
        }
    }

    // --- Audio ---

    @SuppressLint("MissingPermission")
    private fun startAudioCapture() {
        if (isAudioRecording) return
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        val bufferSize = maxOf(minBuffer, 4096)
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, bufferSize
        )
        isAudioRecording = true
        audioRecord?.startRecording()
        audioHandler?.post {
            val buffer = ByteArray(bufferSize)
            while (isAudioRecording) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: -1
                if (read > 0) mjpegServer?.pushAudio(buffer, read)
            }
        }
    }

    private fun stopAudioCapture() {
        isAudioRecording = false
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null
    }

    // --- Wake lock ---

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PiPCam::StreamLock")
        wakeLock?.acquire()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "PiPCam Stream",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Camera and microphone streaming service"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }
}