// Copyright 2026 DeepMind Technologies Limited.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.google.androidenv.core

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.core.content.IntentCompat

/** A Service to project the screen and capture screenshots in the background. */
class ScreenShareService : Service() {

  data class DisplayDimensions(val width: Int = -1, val height: Int = -1, val density: Int = -1)

  /** Immutable snapshot of a captured RGBA frame paired with its dimensions and row stride. */
  class ScreenshotFrame(
    val rgbaBytes: ByteArray,
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val timestampUs: Long,
  )

  private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
  private val projectionLock = Any()
  @Volatile private var mediaProjection: MediaProjectionWrapper? = null
  private var mediaProjectionCallback: MediaProjection.Callback? = null
  private var virtualDisplay: VirtualDisplayWrapper? = null
  @Volatile private var displayDimensions: DisplayDimensions = DisplayDimensions()
  private var imageReader: ImageReader? = null
  private var server: AndroidDeviceEnvWebSocketServer? = null

  private val displayListener =
    object : DisplayManager.DisplayListener {
      override fun onDisplayAdded(displayId: Int) {}

      override fun onDisplayRemoved(displayId: Int) {}

      override fun onDisplayChanged(displayId: Int) {
        if (displayId == Display.DEFAULT_DISPLAY) {
          val dims = readDisplayDimensions()
          val failed =
            synchronized(projectionLock) {
              !resizeVirtualDisplayLocked(dims.width, dims.height, dims.density)
            }
          if (failed) {
            stopProjection()
          }
        }
      }
    }

  lateinit var mediaProjectionManagerWrapper: MediaProjectionManagerWrapper

  internal var imageReaderFactory: (Int, Int) -> ImageReader = { width, height ->
    ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, /* maxImages= */ 2)
  }

  private var audioRecord: AudioRecord? = null
  private var audioThread: Thread? = null
  @Volatile private var isRecording = false

  @Volatile private var latestFrame: ScreenshotFrame? = null

  @Volatile var activeVideoMime: String? = null
  @Volatile var activeVideoWidth: Int = -1
  @Volatile var activeVideoHeight: Int = -1

  interface ScreenCaptureListener {
    fun onFrameCaptured(
      rgbaBytes: ByteArray,
      width: Int,
      height: Int,
      rowStride: Int,
      timestampUs: Long,
    )
  }

  @Volatile var frameListener: ScreenCaptureListener? = null

  interface AudioCaptureListener {
    fun onAudioCaptured(
      rawBytes: ByteArray,
      sampleRateHz: Int,
      channelCount: Int,
      sampleFormat: Int,
    )
  }

  override fun onBind(intent: Intent): IBinder? = null

  override fun onCreate() {
    Log.i(TAG, "ScreenShareService::onCreate()")
    instance = this
    if (!::mediaProjectionManagerWrapper.isInitialized) {
      mediaProjectionManagerWrapper =
        RealMediaProjectionManagerWrapper(
          getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        )
    }
  }

  override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
    Log.i(TAG, "onStartCommand()")

    val action = intent.getStringExtra("ACTION")
    if (action == "START") {
      Log.i(TAG, "Starting MediaProjection")
      val notification = getNotification(this)
      startForeground(notification.first, notification.second)

      val data: Intent? = IntentCompat.getParcelableExtra(intent, "DATA", Intent::class.java)
      val resultCode = intent.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED)
      startProjection(data, resultCode)
      startWebSocketServer()
    } else if (action == "STOP") {
      Log.i(TAG, "Stopping MediaProjection")
      stopWebSocketServer()
      stopProjection()
      stopSelf()
    } else {
      stopSelf()
    }

    return START_NOT_STICKY
  }

  fun latestFrame(): ScreenshotFrame? = latestFrame

  fun latestScreenshot(): ByteArray? = latestFrame?.rgbaBytes

  fun latestScreenshotTimestampUs(): Long = latestFrame?.timestampUs ?: 0L

  fun getMediaProjection(): MediaProjectionWrapper? = mediaProjection

  fun displayDimensions(): DisplayDimensions = displayDimensions

  internal fun setDisplayDimensionsForTesting(dims: DisplayDimensions) {
    displayDimensions = dims
  }

  fun width(): Int = displayDimensions.width

  fun height(): Int = displayDimensions.height

  fun density(): Int = displayDimensions.density

  fun rowStride(): Int = latestFrame?.rowStride ?: -1

  private fun readDisplayDimensions(): DisplayDimensions {
    val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    val metrics = DisplayMetrics()
    wm?.defaultDisplay?.getRealMetrics(metrics)

    val density =
      if (metrics.densityDpi > 0) metrics.densityDpi
      else Resources.getSystem().displayMetrics.densityDpi
    val width =
      if (metrics.widthPixels > 0) metrics.widthPixels
      else Resources.getSystem().displayMetrics.widthPixels
    val height =
      if (metrics.heightPixels > 0) metrics.heightPixels
      else Resources.getSystem().displayMetrics.heightPixels
    return DisplayDimensions(width = width, height = height, density = density)
  }

  private fun startProjection(data: Intent?, resultCode: Int) {
    if (data == null) return
    val proj: MediaProjectionWrapper
    val callback: MediaProjection.Callback
    synchronized(projectionLock) {
      if (mediaProjection != null) return
      proj = mediaProjectionManagerWrapper.getMediaProjection(resultCode, data) ?: return
      mediaProjection = proj
      displayDimensions = readDisplayDimensions()
      callback =
        object : MediaProjection.Callback() {
          override fun onStop() {
            synchronized(projectionLock) {
              if (mediaProjection !== proj) return
              Log.i(TAG, "MediaProjection stopped")
              releaseProjectionResourcesLocked()
              stopAudioRecordingInternal()
              mediaProjectionCallback = null
              mediaProjection = null
            }
          }

          override fun onCapturedContentResize(width: Int, height: Int) {
            val failed =
              synchronized(projectionLock) {
                if (mediaProjection !== proj) return
                !resizeVirtualDisplayLocked(width, height, displayDimensions.density)
              }
            if (failed) {
              stopProjection()
            }
          }
        }
      mediaProjectionCallback = callback
      proj.registerCallback(callback, handler = mainHandler)
      createVirtualDisplayLocked()
      registerDisplayListener()
    }
    if (android.os.Build.VERSION.SDK_INT >= 29) {
      startAudioRecording(proj)
    }
  }

  private fun stopProjection() {
    isRecording = false
    audioThread?.interrupt()
    stopAudioRecordingInternal()
    val projToStop: MediaProjectionWrapper?
    val callbackToUnregister: MediaProjection.Callback?
    synchronized(projectionLock) {
      releaseProjectionResourcesLocked()
      projToStop = mediaProjection
      callbackToUnregister = mediaProjectionCallback
      mediaProjection = null
      mediaProjectionCallback = null
    }
    if (projToStop != null) {
      try {
        if (callbackToUnregister != null) {
          runCleanup("unregister media projection callback") {
            projToStop.unregisterCallback(callbackToUnregister)
          }
        }
      } finally {
        runCleanup("stop media projection") { projToStop.stop() }
      }
    }
  }

  private fun runCleanup(action: String, block: () -> Unit) {
    try {
      block()
    } catch (e: RuntimeException) {
      Log.w(TAG, "Failed to $action", e)
    }
  }

  private fun registerDisplayListener() {
    val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
    dm.registerDisplayListener(displayListener, mainHandler)
  }

  private fun unregisterDisplayListener() {
    val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
    dm.unregisterDisplayListener(displayListener)
  }

  private fun releaseProjectionResourcesLocked() {
    val vd = virtualDisplay
    val reader = imageReader
    virtualDisplay = null
    imageReader = null
    latestFrame = null
    runCleanup("unregister display listener") { unregisterDisplayListener() }
    runCleanup("clear image reader listener") { reader?.setOnImageAvailableListener(null, null) }
    runCleanup("detach virtual display surface") { vd?.setSurface(null) }
    runCleanup("release virtual display") { vd?.release() }
    runCleanup("close image reader") { reader?.close() }
  }

  /** Returns false if resizing failed and the projection should be stopped. */
  private fun resizeVirtualDisplayLocked(width: Int, height: Int, density: Int): Boolean {
    if (width <= 0 || height <= 0 || density <= 0) return true
    val vd = virtualDisplay ?: return true
    val newDims = DisplayDimensions(width = width, height = height, density = density)
    if (newDims == displayDimensions) return true
    Log.i(TAG, "Resizing virtual display: $displayDimensions -> $newDims")
    var newReader: ImageReader? = null
    try {
      newReader = imageReaderFactory(newDims.width, newDims.height)
      newReader.setOnImageAvailableListener(onImageAvailableListener, mainHandler)
      vd.setSurface(null)
      vd.resize(newDims.width, newDims.height, newDims.density)
      vd.setSurface(newReader.surface)
    } catch (e: RuntimeException) {
      runCleanup("clear image reader listener") {
        newReader?.setOnImageAvailableListener(null, null)
      }
      runCleanup("close image reader") { newReader?.close() }
      Log.w(TAG, "Failed to resize virtual display to $newDims; stopping projection", e)
      return false
    }
    val oldReader = imageReader
    imageReader = newReader
    displayDimensions = newDims
    latestFrame = null
    runCleanup("clear image reader listener") { oldReader?.setOnImageAvailableListener(null, null) }
    runCleanup("close image reader") { oldReader?.close() }
    return true
  }

  @RequiresApi(29)
  private fun startAudioRecording(proj: MediaProjectionWrapper) {
    if (isRecording) return
    isRecording = true
    audioThread =
      Thread {
          val config =
            AudioPlaybackCaptureConfiguration.Builder(proj.getActualMediaProjection())
              .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
              .addMatchingUsage(AudioAttributes.USAGE_GAME)
              .build()

          val sampleRate = 44100
          val channelConfig = AudioFormat.CHANNEL_IN_STEREO
          val audioFormat = AudioFormat.ENCODING_PCM_16BIT
          val bufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)

          if (bufferSize == AudioRecord.ERROR_BAD_VALUE || bufferSize == AudioRecord.ERROR) {
            Log.e(TAG, "Invalid buffer size: $bufferSize")
            return@Thread
          }

          try {
            val record =
              AudioRecord.Builder()
                .setAudioFormat(
                  AudioFormat.Builder()
                    .setEncoding(audioFormat)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelConfig)
                    .build()
                )
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(bufferSize)
                .build()

            audioRecord = record
            record.startRecording()
            Log.i(TAG, "Audio recording started.")

            val audioBuffer = ByteArray(bufferSize)
            while (isRecording && !Thread.currentThread().isInterrupted) {
              val read = record.read(audioBuffer, 0, bufferSize)
              if (read > 0) {
                val data = audioBuffer.copyOf(read)
                audioListener?.onAudioCaptured(data, sampleRate, 2, audioFormat)
              } else if (read < 0) {
                Log.e(TAG, "Error reading audio data: $read")
                break
              }
            }
          } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException starting audio recording", e)
          } catch (e: Exception) {
            Log.e(TAG, "Exception in audio recording thread", e)
          } finally {
            stopAudioRecordingInternal()
          }
        }
        .apply { start() }
  }

  private fun stopAudioRecordingInternal() {
    isRecording = false
    try {
      audioRecord?.stop()
    } catch (e: Exception) {
      // Ignore
    }
    try {
      audioRecord?.release()
    } catch (e: Exception) {
      // Ignore
    }
    audioRecord = null
    Log.i(TAG, "Audio recording stopped.")
  }

  private fun createVirtualDisplayLocked() {
    val dims = displayDimensions
    val reader = imageReaderFactory(dims.width, dims.height)
    val flags =
      DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
    try {
      reader.setOnImageAvailableListener(onImageAvailableListener, mainHandler)
      virtualDisplay =
        mediaProjection?.createVirtualDisplay(
          "androidenv_screen",
          dims.width,
          dims.height,
          dims.density,
          flags,
          reader.surface,
          null,
          null,
        )
    } catch (e: RuntimeException) {
      runCleanup("clear image reader listener") { reader.setOnImageAvailableListener(null, null) }
      runCleanup("close image reader") { reader.close() }
      throw e
    }
    imageReader = reader
  }

  private val onImageAvailableListener = ImageReader.OnImageAvailableListener { reader ->
    val image: Image = reader?.acquireLatestImage() ?: return@OnImageAvailableListener
    try {
      val plane = image.planes[0]
      val stride = plane.rowStride
      val buffer = plane.buffer
      val bytes = ByteArray(buffer.capacity())
      buffer.get(bytes)
      val timestampUs = System.nanoTime() / 1000
      val frame =
        synchronized(projectionLock) {
          if (reader !== imageReader) return@OnImageAvailableListener
          val dims = displayDimensions
          val width = if (image.width > 0) image.width else dims.width
          val height = if (image.height > 0) image.height else dims.height
          ScreenshotFrame(bytes, width, height, stride, timestampUs).also { latestFrame = it }
        }
      frameListener?.onFrameCaptured(
        frame.rgbaBytes,
        frame.width,
        frame.height,
        frame.rowStride,
        frame.timestampUs,
      )
    } finally {
      image.close()
    }
  }

  private fun getNotification(context: Context): Pair<Int, Notification> {
    createNotificationChannel(context)
    val notification = createNotification(context)
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    manager.notify(NOTIFICATION_ID, notification)
    return Pair(NOTIFICATION_ID, notification)
  }

  private fun createNotificationChannel(context: Context) {
    val channel =
      NotificationChannel(
        NOTIFICATION_CHANNEL_ID,
        NOTIFICATION_CHANNEL_NAME,
        NotificationManager.IMPORTANCE_LOW,
      )
    channel.lockscreenVisibility = Notification.VISIBILITY_PRIVATE
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    manager.createNotificationChannel(channel)
  }

  private fun createNotification(context: Context): Notification {
    val builder = Notification.Builder(context, NOTIFICATION_CHANNEL_ID)
    // Use system drawable to avoid custom resource dependency
    builder.setSmallIcon(android.R.drawable.ic_menu_camera)
    builder.setContentTitle("AndroidEnv")
    builder.setContentText("Screen Recording Active")
    builder.setOngoing(true)
    builder.setCategory(Notification.CATEGORY_SERVICE)
    builder.setShowWhen(true)
    return builder.build()
  }

  fun isServerRunning(): Boolean = server != null

  private fun startWebSocketServer() {
    if (server != null) return
    try {
      Log.i(TAG, "Starting WebSocket server on port 8000...")
      val env = AndroidDeviceEnvImpl(applicationContext)
      val srv = AndroidDeviceEnvWebSocketServer(env, 8000)
      srv.start()
      server = srv
      Log.i(TAG, "WebSocket server started successfully.")
    } catch (e: Exception) {
      Log.e(TAG, "Failed to start WebSocket server", e)
    }
  }

  private fun stopWebSocketServer() {
    Log.i(TAG, "Stopping WebSocket server...")
    server?.stop()
    server = null
    Log.i(TAG, "WebSocket server stopped.")
  }

  override fun onDestroy() {
    Log.i(TAG, "ScreenShareService::onDestroy()")
    super.onDestroy()
    stopWebSocketServer()
    stopProjection()
    instance = null
  }

  companion object {
    private const val TAG = "ScreenShareService"
    private const val NOTIFICATION_ID = 492459162
    private const val NOTIFICATION_CHANNEL_ID = "com.androidenv"
    private const val NOTIFICATION_CHANNEL_NAME = "com.androidenv"

    @Volatile private var instance: ScreenShareService? = null

    @Volatile
    var audioListener: AudioCaptureListener? = null
      set(value) {
        field = value
        Log.i("ScreenShareService", "audioListener set to $value")
      }

    fun getInstance(): ScreenShareService {
      return instance ?: throw IllegalStateException("ScreenShareService not started.")
    }
  }
}
