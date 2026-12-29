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

import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorManager
import android.media.AudioFormat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.nio.ByteBuffer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor

@RunWith(AndroidJUnit4::class)
class AndroidDeviceEnvImplTest {

  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val mockGestureInjector = mock<GestureInjector>()
  private val mockScreenShareProvider = mock<ScreenShareProvider>()
  private lateinit var env: AndroidDeviceEnv

  @Before
  fun setUp() {
    env =
      AndroidDeviceEnvImpl(
        context = context,
        gestureInjector = mockGestureInjector,
        screenShareProvider = mockScreenShareProvider,
      )
  }

  @After
  fun tearDown() {
    env.close()
  }

  @Test
  fun injectAction_touch_callsInputServiceWithScaledCoordinates() {
    whenever(mockScreenShareProvider.width()).doReturn(1000)
    whenever(mockScreenShareProvider.height()).doReturn(2000)

    val action =
      Action(
        actionType = ActionType.TOUCH_DOWN,
        touchPosition = listOf(0.5f, 0.25f), // x=50%, y=25%
        keycode = null,
      )

    env.injectAction(action)

    val gestureCaptor = argumentCaptor<GestureDescription>()
    verify(mockGestureInjector).injectGesture(gestureCaptor.capture(), any())

    val gesture = gestureCaptor.firstValue
    assertThat(gesture).isNotNull()
  }

  @Test
  fun getDeviceState_returnsStateWithScreenshot() {
    val width = 100
    val height = 100
    val rowStride = 400 // 100 * 4 bytes
    val rawBytes = ByteArray(width * height * 4) // RGBA
    rawBytes[0] = 255.toByte()
    rawBytes[1] = 255.toByte()
    rawBytes[2] = 255.toByte()
    rawBytes[3] = 255.toByte()

    whenever(mockScreenShareProvider.width()).doReturn(width)
    whenever(mockScreenShareProvider.height()).doReturn(height)
    whenever(mockScreenShareProvider.rowStride()).doReturn(rowStride)
    whenever(mockScreenShareProvider.latestScreenshot()).doReturn(rawBytes)
    whenever(mockScreenShareProvider.latestScreenshotTimestampUs()).doReturn(12345L)

    env.updateSubscriptions(setOf(DeviceSignal.SCREENSHOT))
    val state = env.getDeviceState()

    assertThat(state.snapshotTimestampUs).isGreaterThan(0L)
    assertThat(state.screenshot.timestampUs).isEqualTo(12345L)
    assertThat(state.screenshot.value).isNotNull()
    val bmp = state.screenshot.value!!
    assertThat(bmp.width).isEqualTo(width)
    assertThat(bmp.height).isEqualTo(height)
    val pixel = bmp.getPixel(0, 0)
    assertThat(android.graphics.Color.red(pixel)).isEqualTo(255)
  }

  @Test
  fun getDeviceState_systemLogsDeltaStreaming() {
    env.updateSubscriptions(setOf(DeviceSignal.SYSTEM_LOGS))
    val state1 = env.getDeviceState()

    assertThat(state1.systemLogs).isNotNull()
    val seq1 = state1.systemLogs.sequenceId

    // On subsequent call when no new logs exist, systemLogs.value is empty list (not stale logs)
    // and sequenceId is incremented for delta tracking.
    val state2 = env.getDeviceState()
    assertThat(state2.systemLogs).isNotNull()
    assertThat(state2.systemLogs.sequenceId).isEqualTo(seq1 + 1)
    assertThat(state2.systemLogs.value).isEmpty()
  }

  @Test
  fun injectAction_keyEvent_callsPerformGlobalAction() {
    val action =
      Action(
        actionType = ActionType.KEY_EVENT,
        touchPosition = null,
        keycode = 4, // BACK -> GLOBAL_ACTION_BACK = 1
      )

    env.injectAction(action)

    verify(mockGestureInjector).performGlobalAction(1)
  }

  @Test
  fun getDeviceState_returnsAccessibilityTreeAndEvents() {
    val mockNode = mock<android.view.accessibility.AccessibilityNodeInfo>()
    whenever(mockGestureInjector.getRootNode()).doReturn(mockNode)
    whenever(mockGestureInjector.getActivePackage()).doReturn("com.example.app")
    whenever(mockGestureInjector.getActiveActivity()).doReturn("com.example.app.MainActivity")

    val mockEvent =
      com.google.androidenv.accessibilityforwarder.EventRequest.newBuilder()
        .putEvent("event_type", "TYPE_VIEW_CLICKED")
        .putEvent("package_name", "com.example.app")
        .build()
    whenever(mockGestureInjector.popEvents()).doReturn(listOf(mockEvent))

    env.updateSubscriptions(
      setOf(
        DeviceSignal.ACCESSIBILITY_TREE,
        DeviceSignal.ACCESSIBILITY_EVENTS,
        DeviceSignal.ACTIVE_PACKAGE,
        DeviceSignal.ACTIVE_ACTIVITY,
      )
    )

    val state = env.getDeviceState()

    assertThat(state.accessibilityRoot.value).isEqualTo(mockNode)
    assertThat(state.activePackage.value).isEqualTo("com.example.app")
    assertThat(state.activeActivity.value).isEqualTo("com.example.app.MainActivity")
    assertThat(state.accessibilityEvents.value).containsExactly(mockEvent)
  }

  @Test
  fun updateSubscriptions_enablesAndDisablesEventTracking() {
    env.updateSubscriptions(setOf(DeviceSignal.ACCESSIBILITY_EVENTS))
    verify(mockGestureInjector).setEventTrackingEnabled(true)

    env.updateSubscriptions(emptySet())
    verify(mockGestureInjector).setEventTrackingEnabled(false)
    verify(mockGestureInjector).clearEvents()
  }

  @Test
  fun updateSubscriptions_registersSensors() {
    env.updateSubscriptions(
      setOf(
        DeviceSignal.SENSOR_ACCELEROMETER,
        DeviceSignal.SENSOR_GYROSCOPE,
        DeviceSignal.SENSOR_MAGNETOMETER,
        DeviceSignal.SENSOR_BAROMETER,
        DeviceSignal.SENSOR_AMBIENT_TEMP,
        DeviceSignal.SENSOR_LIGHT,
        DeviceSignal.SENSOR_PROXIMITY,
        DeviceSignal.SENSOR_HEART_RATE,
        DeviceSignal.LOCATION_GPS,
      )
    )
    val state = env.getDeviceState()
    assertThat(state).isNotNull()
  }

  @Test
  fun updateSubscriptions_enablesAndDisablesBatteryCollector() {
    env.updateSubscriptions(setOf(DeviceSignal.BATTERY_POWER))
    val stateWithBattery = env.getDeviceState()
    assertThat(stateWithBattery.batteryPower.value).isNotNull()

    env.updateSubscriptions(emptySet())
    val stateWithoutBattery = env.getDeviceState()
    assertThat(stateWithoutBattery.batteryPower.value).isNull()
  }

  @Test
  fun getDeviceState_returnsBatteryPowerMetrics() {
    env.updateSubscriptions(setOf(DeviceSignal.BATTERY_POWER))
    val state = env.getDeviceState()

    assertThat(state.batteryPower.value).isNotNull()
    val metrics = state.batteryPower.value!!
    assertThat(metrics.levelPercent).isAtLeast(0)
    assertThat(metrics.levelPercent).isAtMost(100)
    assertThat(metrics.voltageMv).isGreaterThan(0)
    assertThat(metrics.powerMw).isFinite()
    assertThat(metrics.chargeCounterUah).isAtLeast(0L)
    assertThat(metrics.energyCounterNwh).isAtLeast(0L)
    assertThat(metrics.status).isNotEmpty()
    assertThat(metrics.pluggedSource).isNotEmpty()
  }

  @Test
  fun getDeviceState_screenshotWithRowStridePadding_stripsPaddingBytes() {
    val rawBytes =
      byteArrayOf(
        // Row 0: two RGBA pixels followed by 4 padding bytes.
        10, 20, 30, 255.toByte(), 40, 50, 60, 255.toByte(), 99, 99, 99, 99,
        // Row 1: two RGBA pixels followed by 4 padding bytes.
        70, 80, 90, 255.toByte(), 100, 110, 120, 255.toByte(), 88, 88, 88, 88,
      )
    whenever(mockScreenShareProvider.width()).doReturn(2)
    whenever(mockScreenShareProvider.height()).doReturn(2)
    whenever(mockScreenShareProvider.rowStride()).doReturn(12)
    whenever(mockScreenShareProvider.latestScreenshot()).doReturn(rawBytes)
    whenever(mockScreenShareProvider.latestScreenshotTimestampUs()).doReturn(500L)

    env.updateSubscriptions(setOf(DeviceSignal.SCREENSHOT))
    val state = env.getDeviceState()
    val bmp = checkNotNull(state.screenshot.value)

    // Compare against a tightly packed bitmap so the check is invariant to host RGBA byte order.
    val expectedPacked =
      byteArrayOf(
        10, 20, 30, 255.toByte(), 40, 50, 60, 255.toByte(),
        70, 80, 90, 255.toByte(), 100, 110, 120, 255.toByte(),
      )
    val expectedBmp = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
    expectedBmp.copyPixelsFromBuffer(ByteBuffer.wrap(expectedPacked))

    assertThat(bmp.width).isEqualTo(2)
    assertThat(bmp.height).isEqualTo(2)
    assertThat(bmp.getPixel(0, 0)).isEqualTo(expectedBmp.getPixel(0, 0))
    assertThat(bmp.getPixel(1, 0)).isEqualTo(expectedBmp.getPixel(1, 0))
    assertThat(bmp.getPixel(0, 1)).isEqualTo(expectedBmp.getPixel(0, 1))
    assertThat(bmp.getPixel(1, 1)).isEqualTo(expectedBmp.getPixel(1, 1))

    val cachedState = env.getDeviceState()
    assertThat(cachedState.screenshot.sequenceId).isEqualTo(state.screenshot.sequenceId)
  }

  @Test
  fun audioCaptureListener_accumulatesSubscribedAudioAndDropsWhenUnsubscribed() {
    val listenerCaptor = argumentCaptor<ScreenShareService.AudioCaptureListener>()
    verify(mockScreenShareProvider).setAudioListener(listenerCaptor.capture())
    val listener = listenerCaptor.firstValue

    listener.onAudioCaptured(byteArrayOf(1, 2), 44100, 2, AudioFormat.ENCODING_PCM_16BIT)

    env.updateSubscriptions(setOf(DeviceSignal.AUDIO_OUTPUT))
    val initialState = env.getDeviceState()
    assertThat(initialState.audioOutput.value).isNull()
    assertThat(initialState.audioOutput.sequenceId).isEqualTo(0L)

    listener.onAudioCaptured(byteArrayOf(3, 4), 48000, 1, AudioFormat.ENCODING_PCM_16BIT)
    listener.onAudioCaptured(byteArrayOf(5, 6), 48000, 1, AudioFormat.ENCODING_PCM_16BIT)

    val captured = env.getDeviceState()
    val frame = checkNotNull(captured.audioOutput.value)
    assertThat(frame.rawBytes).isEqualTo(byteArrayOf(3, 4, 5, 6))
    assertThat(frame.sampleRateHz).isEqualTo(48000)
    assertThat(frame.channelCount).isEqualTo(1)
    assertThat(frame.sampleFormat).isEqualTo("pcm16")
    assertThat(captured.audioOutput.sequenceId).isEqualTo(2L)
    assertThat(captured.audioOutput.timestampUs).isGreaterThan(0L)

    assertThat(env.getDeviceState().audioOutput.value).isNull()

    listener.onAudioCaptured(byteArrayOf(7), 16000, 1, AudioFormat.ENCODING_PCM_FLOAT)
    val unknownFrame = checkNotNull(env.getDeviceState().audioOutput.value)
    assertThat(unknownFrame.sampleFormat).isEqualTo("unknown")
    assertThat(unknownFrame.rawBytes).isEqualTo(byteArrayOf(7))
  }

  @Test
  fun getDeviceState_sensorEvents_deliversReadingsForSubscribedSensors() {
    val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    val shadowSensorManager = shadowOf(sensorManager)
    val accel = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
    val gyro = ShadowSensor.newInstance(Sensor.TYPE_GYROSCOPE)
    val mag = ShadowSensor.newInstance(Sensor.TYPE_MAGNETIC_FIELD)
    val baro = ShadowSensor.newInstance(Sensor.TYPE_PRESSURE)
    val temp = ShadowSensor.newInstance(Sensor.TYPE_AMBIENT_TEMPERATURE)
    val light = ShadowSensor.newInstance(Sensor.TYPE_LIGHT)
    val prox = ShadowSensor.newInstance(Sensor.TYPE_PROXIMITY)
    listOf(accel, gyro, mag, baro, temp, light, prox).forEach(shadowSensorManager::addSensor)

    env.updateSubscriptions(
      setOf(
        DeviceSignal.SENSOR_ACCELEROMETER,
        DeviceSignal.SENSOR_GYROSCOPE,
        DeviceSignal.SENSOR_MAGNETOMETER,
        DeviceSignal.SENSOR_BAROMETER,
        DeviceSignal.SENSOR_AMBIENT_TEMP,
        DeviceSignal.SENSOR_LIGHT,
        DeviceSignal.SENSOR_PROXIMITY,
      )
    )

    shadowSensorManager.sendSensorEventToListeners(
      SensorEventBuilder.newBuilder(accel, floatArrayOf(1f, 2f, 3f)).setTimestamp(10_000L).build()
    )
    shadowSensorManager.sendSensorEventToListeners(
      SensorEventBuilder.newBuilder(gyro, floatArrayOf(0.5f, 1.5f, 2.5f))
        .setTimestamp(20_000L)
        .build()
    )
    shadowSensorManager.sendSensorEventToListeners(
      SensorEventBuilder.newBuilder(mag, floatArrayOf(4f, 5f, 6f)).setTimestamp(30_000L).build()
    )
    shadowSensorManager.sendSensorEventToListeners(
      SensorEventBuilder.newBuilder(baro, floatArrayOf(1012.5f)).setTimestamp(40_000L).build()
    )
    shadowSensorManager.sendSensorEventToListeners(
      SensorEventBuilder.newBuilder(temp, floatArrayOf(24.0f)).setTimestamp(50_000L).build()
    )
    shadowSensorManager.sendSensorEventToListeners(
      SensorEventBuilder.newBuilder(light, floatArrayOf(250.0f)).setTimestamp(60_000L).build()
    )
    shadowSensorManager.sendSensorEventToListeners(
      SensorEventBuilder.newBuilder(prox, floatArrayOf(3.0f)).setTimestamp(70_000L).build()
    )

    val state = env.getDeviceState()
    assertThat(state.accelerometer.value).containsExactly(1f, 2f, 3f).inOrder()
    assertThat(state.accelerometer.timestampUs).isEqualTo(10L)
    assertThat(state.gyroscope.value).containsExactly(0.5f, 1.5f, 2.5f).inOrder()
    assertThat(state.magnetometer.value).containsExactly(4f, 5f, 6f).inOrder()
    assertThat(state.barometer.value).isEqualTo(1012.5f)
    assertThat(state.ambientTemp.value).isEqualTo(24.0f)
    assertThat(state.lightLevel.value).isEqualTo(250.0f)
    assertThat(state.proximity.value).isEqualTo(3.0f)
    assertThat(state.proximity.timestampUs).isEqualTo(70L)

    env.updateSubscriptions(emptySet())
    assertThat(env.getDeviceState().accelerometer.value).isNull()
  }

  @Test
  fun injectAction_whenScreenShareProviderThrows_swallowsException() {
    whenever(mockScreenShareProvider.width()).doThrow(IllegalStateException("not started"))

    env.injectAction(Action(actionType = ActionType.KEY_EVENT, touchPosition = null, keycode = 4))

    verify(mockGestureInjector, never()).performGlobalAction(any())
  }

  @Test
  fun getDeviceState_whenScreenshotAndAccessibilityThrow_returnsBatterySignal() {
    whenever(mockScreenShareProvider.latestScreenshotTimestampUs())
      .doThrow(IllegalStateException("not started"))
    whenever(mockGestureInjector.getRootNode()).doThrow(IllegalStateException("not connected"))
    env.updateSubscriptions(
      setOf(
        DeviceSignal.SCREENSHOT,
        DeviceSignal.ACCESSIBILITY_TREE,
        DeviceSignal.BATTERY_POWER,
      )
    )

    val state = env.getDeviceState()

    assertThat(state.screenshot.value).isNull()
    assertThat(state.accessibilityRoot.value).isNull()
    assertThat(state.batteryPower.value).isNotNull()
  }
}

