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

import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.androidenv.proto.Action as ProtoAction
import com.androidenv.proto.ActionType as ProtoActionType
import com.androidenv.proto.DeviceSignal as ProtoDeviceSignal
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(manifest = Config.NONE)
class ProtoConversionsTest {

  @Test
  fun testProtoActionToCore_touchDown() {
    val protoAction =
      ProtoAction.newBuilder()
        .setActionType(ProtoActionType.ACTION_TYPE_TOUCH_DOWN)
        .setTouchPosition(com.androidenv.proto.Point.newBuilder().setX(0.5f).setY(0.8f))
        .setPointerId(3)
        .build()

    val coreAction: Action = with(ProtoConversions) { protoAction.toCore() }

    assertThat(coreAction.actionType).isEqualTo(ActionType.TOUCH_DOWN)
    val touchPosition = coreAction.touchPosition
    requireNotNull(touchPosition)
    assertThat(touchPosition[0]).isEqualTo(0.5f)
    assertThat(touchPosition[1]).isEqualTo(0.8f)
    assertThat(coreAction.pointerId).isEqualTo(3)
  }

  @Test
  fun testProtoActionToCore_keyEvent() {
    val protoAction =
      ProtoAction.newBuilder()
        .setActionType(ProtoActionType.ACTION_TYPE_KEY_EVENT)
        .setKeycode(42)
        .build()

    val coreAction: Action = with(ProtoConversions) { protoAction.toCore() }

    assertThat(coreAction.actionType).isEqualTo(ActionType.KEY_EVENT)
    assertThat(coreAction.keycode).isEqualTo(42)
    assertThat(coreAction.pointerId).isNull()
  }

  @Test
  fun testProtoActionToCore_setText() {
    val protoAction =
      ProtoAction.newBuilder()
        .setActionType(ProtoActionType.ACTION_TYPE_SET_TEXT)
        .setText("hello world")
        .build()

    val coreAction: Action = with(ProtoConversions) { protoAction.toCore() }

    assertThat(coreAction.actionType).isEqualTo(ActionType.SET_TEXT)
    assertThat(coreAction.text).isEqualTo("hello world")
  }

  @Test
  fun testProtoActionToCore_setSelection() {
    val protoAction =
      ProtoAction.newBuilder()
        .setActionType(ProtoActionType.ACTION_TYPE_SET_SELECTION)
        .setSelectionStart(2)
        .setSelectionEnd(5)
        .build()

    val coreAction: Action = with(ProtoConversions) { protoAction.toCore() }

    assertThat(coreAction.actionType).isEqualTo(ActionType.SET_SELECTION)
    assertThat(coreAction.selectionStart).isEqualTo(2)
    assertThat(coreAction.selectionEnd).isEqualTo(5)
  }

  @Test
  fun testProtoActionToCore_cutCopyPaste() {
    val cutAction = ProtoAction.newBuilder().setActionType(ProtoActionType.ACTION_TYPE_CUT).build()
    val copyAction =
      ProtoAction.newBuilder().setActionType(ProtoActionType.ACTION_TYPE_COPY).build()
    val pasteAction =
      ProtoAction.newBuilder().setActionType(ProtoActionType.ACTION_TYPE_PASTE).build()

    with(ProtoConversions) {
      assertThat(cutAction.toCore().actionType).isEqualTo(ActionType.CUT)
      assertThat(copyAction.toCore().actionType).isEqualTo(ActionType.COPY)
      assertThat(pasteAction.toCore().actionType).isEqualTo(ActionType.PASTE)
    }
  }

  @Test
  fun testProtoSignalToCore() {
    with(ProtoConversions) {
      assertThat(ProtoDeviceSignal.DEVICE_SIGNAL_SCREENSHOT.toCore())
        .isEqualTo(DeviceSignal.SCREENSHOT)
      assertThat(ProtoDeviceSignal.DEVICE_SIGNAL_ACTIVE_PACKAGE.toCore())
        .isEqualTo(DeviceSignal.ACTIVE_PACKAGE)
      assertThat(ProtoDeviceSignal.DEVICE_SIGNAL_BATTERY_POWER.toCore())
        .isEqualTo(DeviceSignal.BATTERY_POWER)
    }
  }

  @Test
  fun testCoreSignalToProto() {
    with(ProtoConversions) {
      assertThat(DeviceSignal.SCREENSHOT.toProto())
        .isEqualTo(ProtoDeviceSignal.DEVICE_SIGNAL_SCREENSHOT)
      assertThat(DeviceSignal.ACTIVE_PACKAGE.toProto())
        .isEqualTo(ProtoDeviceSignal.DEVICE_SIGNAL_ACTIVE_PACKAGE)
      assertThat(DeviceSignal.BATTERY_POWER.toProto())
        .isEqualTo(ProtoDeviceSignal.DEVICE_SIGNAL_BATTERY_POWER)
    }
  }

  @Test
  fun testCoreDeviceStateToProto_packsSignalsCorrectly() {
    val dummyBitmap =
      android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
    val screenshotSignal = StreamedSignal(value = dummyBitmap, timestampUs = 1000L, sequenceId = 1L)
    val activePkgSignal =
      StreamedSignal(value = "com.android.chrome", timestampUs = 2000L, sequenceId = 2L)

    val coreState =
      DeviceState(
        screenshot = screenshotSignal,
        accessibilityRoot = StreamedSignal(null, 0L, 0L),
        accessibilityEvents = StreamedSignal(null, 0L, 0L),
        activePackage = activePkgSignal,
        activeActivity = StreamedSignal(null, 0L, 0L),
        systemLogs = StreamedSignal(null, 0L, 0L),
        runningProcesses = StreamedSignal(null, 0L, 0L),
        deviceSettings = StreamedSignal(null, 0L, 0L),
        accelerometer = StreamedSignal(null, 0L, 0L),
        gyroscope = StreamedSignal(null, 0L, 0L),
        magnetometer = StreamedSignal(null, 0L, 0L),
        barometer = StreamedSignal(null, 0L, 0L),
        ambientTemp = StreamedSignal(null, 0L, 0L),
        lightLevel = StreamedSignal(null, 0L, 0L),
        proximity = StreamedSignal(null, 0L, 0L),
        locationGps = StreamedSignal(null, 0L, 0L),
        heartRate = StreamedSignal(null, 0L, 0L),
        audioOutput = StreamedSignal(null, 0L, 0L),
        snapshotTimestampUs = 9999L,
      )

    val protoState = with(ProtoConversions) { coreState.toProto() }

    assertThat(protoState.snapshotTimestampUs).isEqualTo(9999L)
    assertThat(protoState.signalsCount).isEqualTo(3)

    // Verify device settings signal (always present in WIP)
    val protoSettings =
      protoState.signalsList.find { it.type == ProtoDeviceSignal.DEVICE_SIGNAL_DEVICE_SETTINGS }
    assertThat(protoSettings).isNotNull()
    assertThat(protoSettings!!.deviceSettings.entriesMap).containsKey("device_time_ms")

    // Verify screenshot signal with embedded screenshot value over WebSocket
    val protoScreenshot =
      protoState.signalsList.find { it.type == ProtoDeviceSignal.DEVICE_SIGNAL_SCREENSHOT }
    assertThat(protoScreenshot).isNotNull()
    assertThat(protoScreenshot!!.metadata.timestampUs).isEqualTo(1000L)
    assertThat(protoScreenshot.metadata.sequenceId).isEqualTo(1L)
    assertThat(protoScreenshot.hasScreenshot()).isTrue()

    // Verify active package signal (value present)
    val protoPkg =
      protoState.signalsList.find { it.type == ProtoDeviceSignal.DEVICE_SIGNAL_ACTIVE_PACKAGE }
    assertThat(protoPkg).isNotNull()
    assertThat(protoPkg!!.metadata.timestampUs).isEqualTo(2000L)
    assertThat(protoPkg.metadata.sequenceId).isEqualTo(2L)
    assertThat(protoPkg.activePackage).isEqualTo("com.android.chrome")
  }

  private class RecordingNode(private val children: List<AccessibilityNodeInfo>) :
    AccessibilityNodeInfo() {
    var recycled = false
      private set

    override fun getChildCount() = children.size

    override fun getChild(index: Int) = children[index]

    override fun equals(other: Any?) = this === other

    override fun hashCode() = System.identityHashCode(this)

    @Deprecated("Matches AccessibilityNodeInfo.recycle().")
    override fun recycle() {
      recycled = true
    }
  }

  @Test
  @Suppress("DEPRECATION")
  fun testCoreDeviceStateToProto_packsAccessibilitySignals() {
    val password =
      AccessibilityNodeInfo.obtain().apply {
        isEditable = true
        isPassword = true
        text = "private input"
        contentDescription = "private description"
      }
    val toggle =
      AccessibilityNodeInfo.obtain().apply {
        className = "android.widget.Switch"
        text = "Notifications"
        contentDescription = "Notification settings"
        isCheckable = true
        isChecked = true
        isClickable = true
        isVisibleToUser = true
      }
    // The two paths to the toggle return distinct handles for the same control.
    val form = RecordingNode(listOf(password, AccessibilityNodeInfo.obtain(toggle)))
    val root = RecordingNode(listOf(form, toggle)).apply { isScrollable = true }
    val event =
      com.google.androidenv.accessibilityforwarder.EventRequest.newBuilder()
        .putEvent("event_type", "TYPE_VIEW_CLICKED")
        .build()

    val coreState =
      DeviceState(
        screenshot = StreamedSignal.empty(),
        accessibilityRoot = StreamedSignal(value = root, timestampUs = 3000L, sequenceId = 3L),
        accessibilityEvents =
          StreamedSignal(value = listOf(event), timestampUs = 4000L, sequenceId = 4L),
        activePackage = StreamedSignal.empty(),
        activeActivity = StreamedSignal.empty(),
        systemLogs = StreamedSignal.empty(),
        runningProcesses = StreamedSignal.empty(),
        deviceSettings = StreamedSignal.empty(),
        accelerometer = StreamedSignal.empty(),
        gyroscope = StreamedSignal.empty(),
        magnetometer = StreamedSignal.empty(),
        barometer = StreamedSignal.empty(),
        ambientTemp = StreamedSignal.empty(),
        lightLevel = StreamedSignal.empty(),
        proximity = StreamedSignal.empty(),
        locationGps = StreamedSignal.empty(),
        heartRate = StreamedSignal.empty(),
        audioOutput = StreamedSignal.empty(),
        snapshotTimestampUs = 9999L,
      )

    val protoState = with(ProtoConversions) { coreState.toProto() }

    assertThat(root.recycled).isFalse()
    assertThat(form.recycled).isTrue()
    val protoTree =
      protoState.signalsList.single {
        it.type == ProtoDeviceSignal.DEVICE_SIGNAL_ACCESSIBILITY_TREE
      }
    assertThat(protoTree.hasAccessibilityForest()).isTrue()
    val nodes = protoTree.accessibilityForest.windowsList.single().tree.nodesList
    assertThat(nodes).hasSize(4)
    assertThat(nodes.map { it.uniqueId }).containsExactly(0, 1, 2, 3).inOrder()
    assertThat(nodes.map { it.depth }).containsExactly(0, 1, 1, 2).inOrder()
    assertThat(nodes[0].childIdsList).containsExactly(1, 2).inOrder()
    assertThat(nodes[0].isScrollable).isTrue()
    assertThat(nodes[1].childIdsList).containsExactly(3, 2).inOrder()
    assertThat(nodes[2].childIdsList).isEmpty()
    assertThat(nodes[2].text).isEqualTo("Notifications")
    assertThat(nodes[2].contentDescription).isEqualTo("Notification settings")
    assertThat(nodes[2].isPassword).isFalse()
    assertThat(nodes[2].isCheckable).isTrue()
    assertThat(nodes[2].isChecked).isTrue()
    assertThat(nodes[2].isClickable).isTrue()
    assertThat(nodes[2].isVisibleToUser).isTrue()
    assertThat(nodes[3].isEditable).isTrue()
    assertThat(nodes[3].isPassword).isTrue()
    assertThat(nodes[3].text).isEmpty()
    assertThat(nodes[3].contentDescription).isEmpty()

    val protoEvents =
      protoState.signalsList.find {
        it.type == ProtoDeviceSignal.DEVICE_SIGNAL_ACCESSIBILITY_EVENTS
      }
    assertThat(protoEvents).isNotNull()
    assertThat(protoEvents!!.hasAccessibilityEvents()).isTrue()
    assertThat(protoEvents.accessibilityEvents.eventsCount).isEqualTo(1)
  }

  @Test
  fun testCoreDeviceStateToProto_withScreenShareServiceSettings_omitsUnmeasuredDimensions() {
    var controller: ServiceController<ScreenShareService>? = null
    try {
      controller = Robolectric.buildService(ScreenShareService::class.java).create()
      val service = controller.get()
      val coreState =
        DeviceState(
          screenshot = StreamedSignal.empty(),
          accessibilityRoot = StreamedSignal.empty(),
          accessibilityEvents = StreamedSignal.empty(),
          activePackage = StreamedSignal.empty(),
          activeActivity = StreamedSignal.empty(),
          systemLogs = StreamedSignal.empty(),
          runningProcesses = StreamedSignal.empty(),
          deviceSettings = StreamedSignal.empty(),
          accelerometer = StreamedSignal.empty(),
          gyroscope = StreamedSignal.empty(),
          magnetometer = StreamedSignal.empty(),
          barometer = StreamedSignal.empty(),
          ambientTemp = StreamedSignal.empty(),
          lightLevel = StreamedSignal.empty(),
          proximity = StreamedSignal.empty(),
          locationGps = StreamedSignal.empty(),
          heartRate = StreamedSignal.empty(),
          audioOutput = StreamedSignal.empty(),
          snapshotTimestampUs = 9999L,
        )

      val protoState = with(ProtoConversions) { coreState.toProto() }

      val protoSettings =
        protoState.signalsList.find { it.type == ProtoDeviceSignal.DEVICE_SIGNAL_DEVICE_SETTINGS }
      assertThat(protoSettings).isNotNull()
      val entries = protoSettings!!.deviceSettings.entriesMap
      assertThat(entries).containsKey("device_time_ms")
      assertThat(entries).doesNotContainKey("video_codec")
      assertThat(entries).doesNotContainKey("video_width")
      assertThat(entries).doesNotContainKey("video_height")
      assertThat(entries).doesNotContainKey("display_width")
      assertThat(entries).doesNotContainKey("display_height")
      assertThat(entries).doesNotContainKey("display_density")

      // Asymmetric non-positive width or height with positive density must omit all projection
      // fields.
      for (asymmetricDims in
        listOf(
          ScreenShareService.DisplayDimensions(width = 1080, height = 0, density = 420),
          ScreenShareService.DisplayDimensions(width = 0, height = 2424, density = 420),
        )) {
        service.setDisplayDimensionsForTesting(asymmetricDims)
        val asymmetricEntries =
          with(ProtoConversions) { coreState.toProto() }
            .signalsList
            .find { it.type == ProtoDeviceSignal.DEVICE_SIGNAL_DEVICE_SETTINGS }!!
            .deviceSettings
            .entriesMap
        assertThat(asymmetricEntries).doesNotContainKey("display_width")
        assertThat(asymmetricEntries).doesNotContainKey("display_height")
        assertThat(asymmetricEntries).doesNotContainKey("display_density")
      }

      // Populate positive dimensions with zero density and verify display_density is omitted.
      service.setDisplayDimensionsForTesting(
        ScreenShareService.DisplayDimensions(width = 1080, height = 2424, density = 0)
      )

      val noDensityProto = with(ProtoConversions) { coreState.toProto() }
      val noDensityEntries =
        noDensityProto.signalsList
          .find { it.type == ProtoDeviceSignal.DEVICE_SIGNAL_DEVICE_SETTINGS }!!
          .deviceSettings
          .entriesMap
      assertThat(noDensityEntries["display_width"]).isEqualTo("1080")
      assertThat(noDensityEntries["display_height"]).isEqualTo("2424")
      assertThat(noDensityEntries).doesNotContainKey("display_density")

      // Populate display density and verify all three projection metrics are reported.
      service.setDisplayDimensionsForTesting(
        ScreenShareService.DisplayDimensions(width = 1080, height = 2424, density = 420)
      )

      val measuredProto = with(ProtoConversions) { coreState.toProto() }
      val measuredSettings =
        measuredProto.signalsList.find {
          it.type == ProtoDeviceSignal.DEVICE_SIGNAL_DEVICE_SETTINGS
        }!!
      val measuredEntries = measuredSettings.deviceSettings.entriesMap
      assertThat(measuredEntries["display_width"]).isEqualTo("1080")
      assertThat(measuredEntries["display_height"]).isEqualTo("2424")
      assertThat(measuredEntries["display_density"]).isEqualTo("420")
    } finally {
      controller?.destroy()
    }
  }

  @Test
  fun testCoreDeviceStateToProto_packsBatteryPowerSignal() {
    val metrics =
      BatteryPowerMetrics(
        levelPercent = 90,
        currentNowUa = 300_000L,
        voltageMv = 4100,
        powerMw = 1230.0,
        temperatureCelsius = 27.0f,
        status = "CHARGING",
        pluggedSource = "USB",
        chargeCounterUah = 2_800_000L,
        thermalStatus = 1,
        energyCounterNwh = 12_000_000_000L,
      )

    val coreState =
      DeviceState(
        screenshot = StreamedSignal.empty(),
        accessibilityRoot = StreamedSignal.empty(),
        accessibilityEvents = StreamedSignal.empty(),
        activePackage = StreamedSignal.empty(),
        activeActivity = StreamedSignal.empty(),
        systemLogs = StreamedSignal.empty(),
        runningProcesses = StreamedSignal.empty(),
        deviceSettings = StreamedSignal.empty(),
        accelerometer = StreamedSignal.empty(),
        gyroscope = StreamedSignal.empty(),
        magnetometer = StreamedSignal.empty(),
        barometer = StreamedSignal.empty(),
        ambientTemp = StreamedSignal.empty(),
        lightLevel = StreamedSignal.empty(),
        proximity = StreamedSignal.empty(),
        locationGps = StreamedSignal.empty(),
        heartRate = StreamedSignal.empty(),
        audioOutput = StreamedSignal.empty(),
        batteryPower = StreamedSignal(value = metrics, timestampUs = 5000L, sequenceId = 5L),
        snapshotTimestampUs = 9999L,
      )

    val protoState = with(ProtoConversions) { coreState.toProto() }

    val protoBattery =
      protoState.signalsList.find { it.type == ProtoDeviceSignal.DEVICE_SIGNAL_BATTERY_POWER }
    assertThat(protoBattery).isNotNull()
    assertThat(protoBattery!!.metadata.timestampUs).isEqualTo(5000L)
    assertThat(protoBattery.metadata.sequenceId).isEqualTo(5L)
    assertThat(protoBattery.hasBatteryPower()).isTrue()
    assertThat(protoBattery.batteryPower.levelPercent).isEqualTo(90)
    assertThat(protoBattery.batteryPower.energyCounterNwh).isEqualTo(12_000_000_000L)
  }

  @Test
  fun testProtoActionToCore_touchUpMoveAndUnspecifiedFallback() {
    val touchUp =
      ProtoAction.newBuilder().setActionType(ProtoActionType.ACTION_TYPE_TOUCH_UP).build()
    val touchMove =
      ProtoAction.newBuilder()
        .setActionType(ProtoActionType.ACTION_TYPE_TOUCH_MOVE)
        .setTouchPosition(com.androidenv.proto.Point.newBuilder().setX(0.25f).setY(0.75f))
        .build()
    val unspecified =
      ProtoAction.newBuilder().setActionType(ProtoActionType.ACTION_TYPE_UNSPECIFIED).build()

    with(ProtoConversions) {
      val coreUp = touchUp.toCore()
      assertThat(coreUp.actionType).isEqualTo(ActionType.TOUCH_UP)
      assertThat(coreUp.touchPosition).isNull()

      val coreMove = touchMove.toCore()
      assertThat(coreMove.actionType).isEqualTo(ActionType.TOUCH_MOVE)
      assertThat(coreMove.touchPosition).containsExactly(0.25f, 0.75f).inOrder()

      val coreFallback = unspecified.toCore()
      assertThat(coreFallback.actionType).isEqualTo(ActionType.KEY_EVENT)
      assertThat(coreFallback.touchPosition).isNull()
      assertThat(coreFallback.keycode).isNull()
      assertThat(coreFallback.pointerId).isNull()
      assertThat(coreFallback.text).isNull()
      assertThat(coreFallback.selectionStart).isNull()
      assertThat(coreFallback.selectionEnd).isNull()
    }
  }

  @Test
  fun testDeviceSignalRoundTrip_coversAllSignalsAndUnspecified() {
    val expected =
      mapOf(
        DeviceSignal.SCREENSHOT to ProtoDeviceSignal.DEVICE_SIGNAL_SCREENSHOT,
        DeviceSignal.ACCESSIBILITY_TREE to ProtoDeviceSignal.DEVICE_SIGNAL_ACCESSIBILITY_TREE,
        DeviceSignal.ACCESSIBILITY_EVENTS to ProtoDeviceSignal.DEVICE_SIGNAL_ACCESSIBILITY_EVENTS,
        DeviceSignal.ACTIVE_PACKAGE to ProtoDeviceSignal.DEVICE_SIGNAL_ACTIVE_PACKAGE,
        DeviceSignal.ACTIVE_ACTIVITY to ProtoDeviceSignal.DEVICE_SIGNAL_ACTIVE_ACTIVITY,
        DeviceSignal.SYSTEM_LOGS to ProtoDeviceSignal.DEVICE_SIGNAL_SYSTEM_LOGS,
        DeviceSignal.RUNNING_PROCESSES to ProtoDeviceSignal.DEVICE_SIGNAL_RUNNING_PROCESSES,
        DeviceSignal.DEVICE_SETTINGS to ProtoDeviceSignal.DEVICE_SIGNAL_DEVICE_SETTINGS,
        DeviceSignal.SENSOR_ACCELEROMETER to ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_ACCELEROMETER,
        DeviceSignal.SENSOR_GYROSCOPE to ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_GYROSCOPE,
        DeviceSignal.SENSOR_MAGNETOMETER to ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_MAGNETOMETER,
        DeviceSignal.SENSOR_BAROMETER to ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_BAROMETER,
        DeviceSignal.SENSOR_AMBIENT_TEMP to ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_AMBIENT_TEMP,
        DeviceSignal.SENSOR_LIGHT to ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_LIGHT,
        DeviceSignal.SENSOR_PROXIMITY to ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_PROXIMITY,
        DeviceSignal.SENSOR_HEART_RATE to ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_HEART_RATE,
        DeviceSignal.LOCATION_GPS to ProtoDeviceSignal.DEVICE_SIGNAL_LOCATION_GPS,
        DeviceSignal.AUDIO_OUTPUT to ProtoDeviceSignal.DEVICE_SIGNAL_AUDIO_OUTPUT,
        DeviceSignal.BATTERY_POWER to ProtoDeviceSignal.DEVICE_SIGNAL_BATTERY_POWER,
      )

    with(ProtoConversions) {
      assertThat(DeviceSignal.values().associateWith { it.toProto() })
        .containsExactlyEntriesIn(expected)
      assertThat(expected.values.associateWith { it.toCore() })
        .containsExactlyEntriesIn(expected.entries.associate { (core, proto) -> proto to core })
      assertThat(ProtoDeviceSignal.DEVICE_SIGNAL_UNSPECIFIED.toCore()).isNull()
    }
  }

  @Test
  fun testCoreDeviceStateToProto_packsTelemetrySensorsAndAudio() {
    val coreState =
      DeviceState(
        screenshot = StreamedSignal.empty(),
        accessibilityRoot = StreamedSignal.empty(),
        activePackage = StreamedSignal.empty(),
        activeActivity = StreamedSignal("com.example.MainActivity", 101L, 1L),
        systemLogs = StreamedSignal(listOf("line1", "line2"), 102L, 2L),
        runningProcesses = StreamedSignal(listOf("proc.a", "proc.b"), 103L, 3L),
        deviceSettings = StreamedSignal(mapOf("brightness" to "80"), 104L, 4L),
        accelerometer = StreamedSignal(listOf(1f, 2f, 3f), 105L, 5L),
        gyroscope = StreamedSignal(listOf(0.1f, 0.2f, 0.3f), 106L, 6L),
        magnetometer = StreamedSignal(listOf(4f, 5f, 6f), 107L, 7L),
        barometer = StreamedSignal(1013.25f, 108L, 8L),
        ambientTemp = StreamedSignal(22.5f, 109L, 9L),
        lightLevel = StreamedSignal(350f, 110L, 10L),
        proximity = StreamedSignal(5f, 111L, 11L),
        locationGps = StreamedSignal(GpsCoordinates(37.42, -122.08, 12.5), 112L, 12L),
        heartRate = StreamedSignal(72f, 113L, 13L),
        audioOutput =
          StreamedSignal(AudioFrame(byteArrayOf(1, 2, 3), 48000, 1, "pcm16"), 114L, 14L),
        snapshotTimestampUs = 9999L,
        orientation = 1,
      )

    val protoState = with(ProtoConversions) { coreState.toProto() }
    val byType = protoState.signalsList.associateBy { it.type }

    assertThat(protoState.orientation).isEqualTo(1)
    assertThat(protoState.signalsCount).isEqualTo(14)
    assertThat(byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_ACTIVE_ACTIVITY).activeActivity)
      .isEqualTo("com.example.MainActivity")
    assertThat(byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_SYSTEM_LOGS).systemLogs.valuesList)
      .containsExactly("line1", "line2")
      .inOrder()
    assertThat(
        byType
          .getValue(ProtoDeviceSignal.DEVICE_SIGNAL_RUNNING_PROCESSES)
          .runningProcesses
          .valuesList
      )
      .containsExactly("proc.a", "proc.b")
      .inOrder()
    val settings = byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_DEVICE_SETTINGS)
    assertThat(settings.metadata.timestampUs).isEqualTo(104L)
    assertThat(settings.deviceSettings.entriesMap).containsEntry("brightness", "80")
    assertThat(settings.deviceSettings.entriesMap).containsKey("device_time_ms")
    assertThat(
        byType
          .getValue(ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_ACCELEROMETER)
          .accelerometer
          .valuesList
      )
      .containsExactly(1f, 2f, 3f)
      .inOrder()
    assertThat(
        byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_GYROSCOPE).gyroscope.valuesList
      )
      .containsExactly(0.1f, 0.2f, 0.3f)
      .inOrder()
    assertThat(
        byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_MAGNETOMETER).magnetometer.valuesList
      )
      .containsExactly(4f, 5f, 6f)
      .inOrder()
    assertThat(byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_BAROMETER).barometer)
      .isEqualTo(1013.25f)
    assertThat(byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_AMBIENT_TEMP).ambientTemp)
      .isEqualTo(22.5f)
    assertThat(byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_LIGHT).lightLevel)
      .isEqualTo(350f)
    assertThat(byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_PROXIMITY).proximity)
      .isEqualTo(5f)
    val gps = byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_LOCATION_GPS).locationGps
    assertThat(gps.latitude).isEqualTo(37.42)
    assertThat(gps.longitude).isEqualTo(-122.08)
    assertThat(gps.altitude).isEqualTo(12.5)
    assertThat(byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_SENSOR_HEART_RATE).heartRate)
      .isEqualTo(72f)
    val audio = byType.getValue(ProtoDeviceSignal.DEVICE_SIGNAL_AUDIO_OUTPUT).audioOutput
    assertThat(audio.rawBytes.toByteArray()).isEqualTo(byteArrayOf(1, 2, 3))
    assertThat(audio.sampleRateHz).isEqualTo(48000)
    assertThat(audio.channelCount).isEqualTo(1)
    assertThat(audio.hasSampleFormat()).isTrue()
    assertThat(audio.sampleFormat).isEqualTo("pcm16")

    val noFormatAudioState =
      coreState.copy(
        audioOutput = StreamedSignal(AudioFrame(byteArrayOf(9), 16000, 1, null), 115L, 15L)
      )
    val noFormatAudio =
      with(ProtoConversions) { noFormatAudioState.toProto() }
        .signalsList
        .single { it.type == ProtoDeviceSignal.DEVICE_SIGNAL_AUDIO_OUTPUT }
        .audioOutput
    assertThat(noFormatAudio.hasSampleFormat()).isFalse()
  }
}
