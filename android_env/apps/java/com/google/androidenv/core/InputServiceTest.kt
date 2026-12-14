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
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowAccessibilityService

@RunWith(AndroidJUnit4::class)
class InputServiceTest {

  private lateinit var serviceController: ServiceController<InputService>
  private lateinit var service: InputService
  private lateinit var shadowService: ShadowAccessibilityService

  @Before
  fun setUp() {
    serviceController = Robolectric.buildService(InputService::class.java)
    service = serviceController.create().get()
    shadowService = shadowOf(service)
  }

  @After
  fun tearDown() {
    serviceController.destroy()
    // Clean up singleton
    val field = InputService::class.java.getDeclaredField("instance")
    field.isAccessible = true
    field.set(null, null)

    // Clean up companion variables
    val activePackageField = InputService::class.java.getDeclaredField("activePackage")
    activePackageField.isAccessible = true
    activePackageField.set(null, "")

    val activeActivityField = InputService::class.java.getDeclaredField("activeActivity")
    activeActivityField.isAccessible = true
    activeActivityField.set(null, "")
  }

  @Test
  fun onCreate_setsSingletonInstance() {
    assertThat(InputService.getInstance()).isEqualTo(service)
  }

  @Test
  fun injectGesture_dispatchesGestureToSystem() {
    val path =
      Path().apply {
        moveTo(100f, 200f)
        lineTo(300f, 400f)
      }
    val stroke = GestureDescription.StrokeDescription(path, 0, 100)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()

    service.injectGesture(gesture)

    val dispatched = shadowService.gesturesDispatched
    assertThat(dispatched).hasSize(1)
    val dispatchedGesture = dispatched[0].description()
    assertThat(dispatchedGesture.strokeCount).isEqualTo(1)

    val dispatchedStroke = dispatchedGesture.getStroke(0)
    assertThat(dispatchedStroke.duration).isEqualTo(100)
  }

  @Test
  fun getRootNode_returnsRootFromActiveWindow() {
    val rootNode =
      AccessibilityNodeInfo().apply {
        packageName = "com.test.package"
        className = "android.widget.FrameLayout"
      }

    // Direct setup using shadow
    shadowService.setRootInActiveWindow(rootNode)

    val root = service.getRootNode()
    assertThat(root).isNotNull()
    assertThat(root?.packageName).isEqualTo("com.test.package")
    assertThat(root?.className).isEqualTo("android.widget.FrameLayout")
  }

  @Test
  fun onAccessibilityEvent_windowStateChanged_updatesActivePackageAndActivity() {
    val event =
      AccessibilityEvent().apply {
        eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        packageName = "com.example.app"
        className = "com.example.app.MainActivity"
      }

    service.onAccessibilityEvent(event)

    assertThat(InputService.activePackage).isEqualTo("com.example.app")
    assertThat(InputService.activeActivity).isEqualTo("com.example.app.MainActivity")
  }

  @Test
  fun onAccessibilityEvent_systemOverlays_preserveAppPackageAndAutoAcceptProjection() {
    service.onAccessibilityEvent(
      AccessibilityEvent().apply {
        eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        packageName = "com.tpcstld.twozerogame"
        className = "com.tpcstld.twozerogame.MainActivity"
      }
    )

    // System UI and framework window state events must not clobber the active app.
    for ((sysPkg, sysCls) in
      listOf(
        "com.android.systemui" to "com.android.systemui.statusbar.StatusBar",
        "android" to "com.android.internal.app.ResolverActivity",
      )) {
      service.onAccessibilityEvent(
        AccessibilityEvent().apply {
          eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
          packageName = sysPkg
          className = sysCls
        }
      )
      assertThat(InputService.activePackage).isEqualTo("com.tpcstld.twozerogame")
      assertThat(InputService.activeActivity).isEqualTo("com.tpcstld.twozerogame.MainActivity")
    }

    // MediaProjection permission dialog on com.android.systemui still auto-clicks "Start now"
    // without overwriting activePackage / activeActivity.
    val startNowBtn = mock<AccessibilityNodeInfo>()
    whenever(startNowBtn.isClickable).doReturn(true)
    whenever(startNowBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)).doReturn(true)
    val dialogRoot = mock<AccessibilityNodeInfo>()
    whenever(dialogRoot.findAccessibilityNodeInfosByText("Start now")).doReturn(listOf(startNowBtn))
    shadowService.setRootInActiveWindow(dialogRoot)

    service.onAccessibilityEvent(
      AccessibilityEvent().apply {
        eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        packageName = "com.android.systemui"
        className = "com.android.systemui.media.MediaProjectionPermissionActivity"
      }
    )

    verify(startNowBtn).performAction(AccessibilityNodeInfo.ACTION_CLICK)
    assertThat(InputService.activePackage).isEqualTo("com.tpcstld.twozerogame")
    assertThat(InputService.activeActivity).isEqualTo("com.tpcstld.twozerogame.MainActivity")
  }

  @Test
  fun resolveActivePackage_prefersFocusedAppWindowAndFallsBackCleanly() {
    service.onAccessibilityEvent(
      AccessibilityEvent().apply {
        eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        packageName = "com.tpcstld.twozerogame"
        className = "com.tpcstld.twozerogame.MainActivity"
      }
    )

    val injector = SystemGestureInjector()

    fun buildWindow(
      type: Int,
      pkg: String?,
      active: Boolean = false,
      focused: Boolean = false,
    ): AccessibilityWindowInfo {
      @Suppress("DEPRECATION") val win = AccessibilityWindowInfo.obtain()
      val shadowWin = shadowOf(win)
      shadowWin.setType(type)
      shadowWin.setActive(active)
      shadowWin.setFocused(focused)
      if (pkg != null) {
        shadowWin.setRoot(AccessibilityNodeInfo().apply { packageName = pkg })
      }
      return win
    }

    // 1. Active/focused TYPE_APPLICATION window wins over systemui, background app, and stale
    // activePackage.
    shadowService.setWindows(
      listOf(
        buildWindow(AccessibilityWindowInfo.TYPE_SYSTEM, "com.android.systemui", active = true),
        buildWindow(AccessibilityWindowInfo.TYPE_APPLICATION, "com.background.app"),
        buildWindow(
          AccessibilityWindowInfo.TYPE_APPLICATION,
          "name.boyle.chris.sgtpuzzles",
          focused = true,
        ),
      )
    )
    assertThat(injector.getActivePackage()).isEqualTo("name.boyle.chris.sgtpuzzles")

    // 2. Non-focused TYPE_APPLICATION window is used when systemui temporarily holds window focus.
    shadowService.setWindows(
      listOf(
        buildWindow(AccessibilityWindowInfo.TYPE_SYSTEM, "com.android.systemui", active = true),
        buildWindow(AccessibilityWindowInfo.TYPE_APPLICATION, "name.boyle.chris.sgtpuzzles"),
      )
    )
    assertThat(injector.getActivePackage()).isEqualTo("name.boyle.chris.sgtpuzzles")

    // 3. Falls back to rootInActiveWindow when windows only contain ignored system packages.
    shadowService.setWindows(
      listOf(buildWindow(AccessibilityWindowInfo.TYPE_APPLICATION, "android", active = true))
    )
    shadowService.setRootInActiveWindow(
      AccessibilityNodeInfo().apply { packageName = "com.calculator.live" }
    )
    assertThat(injector.getActivePackage()).isEqualTo("com.calculator.live")

    // 4. Falls back to activePackage when rootInActiveWindow is com.android.systemui or unbound.
    shadowService.setWindows(emptyList())
    shadowService.setRootInActiveWindow(
      AccessibilityNodeInfo().apply { packageName = "com.android.systemui" }
    )
    assertThat(injector.getActivePackage()).isEqualTo("com.tpcstld.twozerogame")

    val instanceField = InputService::class.java.getDeclaredField("instance")
    instanceField.isAccessible = true
    instanceField.set(null, null)
    assertThat(injector.getActivePackage()).isEqualTo("com.tpcstld.twozerogame")
  }

  @Test
  fun onAccessibilityEvent_windowStateChanged_nullPackageUpdatesActiveActivityOnly() {
    service.onAccessibilityEvent(
      AccessibilityEvent().apply {
        eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        packageName = "com.tpcstld.twozerogame"
        className = "com.tpcstld.twozerogame.MainActivity"
      }
    )

    service.onAccessibilityEvent(
      AccessibilityEvent().apply {
        eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        packageName = null
        className = "com.tpcstld.twozerogame.SettingsActivity"
      }
    )

    assertThat(InputService.activePackage).isEqualTo("com.tpcstld.twozerogame")
    assertThat(InputService.activeActivity).isEqualTo("com.tpcstld.twozerogame.SettingsActivity")
  }

  @Test
  fun resolveActivePackage_recoversFromWindowAccessExceptions() {
    val throwingRoot = mock<AccessibilityNodeInfo>()
    whenever(throwingRoot.packageName).doThrow(RuntimeException("stale window"))
    @Suppress("DEPRECATION") val staleWindow = AccessibilityWindowInfo.obtain()
    val shadowStale = shadowOf(staleWindow)
    shadowStale.setType(AccessibilityWindowInfo.TYPE_APPLICATION)
    shadowStale.setRoot(throwingRoot)

    @Suppress("DEPRECATION") val validWindow = AccessibilityWindowInfo.obtain()
    val shadowValid = shadowOf(validWindow)
    shadowValid.setType(AccessibilityWindowInfo.TYPE_APPLICATION)
    shadowValid.setFocused(true)
    shadowValid.setRoot(
      AccessibilityNodeInfo().apply { packageName = "name.boyle.chris.sgtpuzzles" }
    )

    shadowService.setWindows(listOf(staleWindow, validWindow))
    assertThat(service.resolveActivePackage()).isEqualTo("name.boyle.chris.sgtpuzzles")
  }

  @Test
  fun onServiceConnected_setsSingletonInstance() {
    val field = InputService::class.java.getDeclaredField("instance")
    field.isAccessible = true
    field.set(null, null)

    val method = InputService::class.java.getDeclaredMethod("onServiceConnected")
    method.isAccessible = true
    method.invoke(service)

    assertThat(InputService.getInstance()).isEqualTo(service)
  }

  @Test
  fun onInterrupt_doesNothing() {
    service.onInterrupt()
  }

  @Test(expected = IllegalStateException::class)
  @Suppress("CheckReturnValue")
  fun getInstance_notConnected_throwsException() {
    val field = InputService::class.java.getDeclaredField("instance")
    field.isAccessible = true
    field.set(null, null)

    InputService.getInstance()
  }

  @Test
  fun onAccessibilityEvent_whenTrackingEnabled_buffersEvent() {
    service.isEventTrackingEnabled = true
    val event =
      AccessibilityEvent().apply {
        eventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        packageName = "com.test.app"
        className = "android.widget.Button"
        eventTime = 12345L
      }

    service.onAccessibilityEvent(event)

    val events = service.popEvents()
    assertThat(events).hasSize(1)
    assertThat(events[0].eventMap["event_type"]).contains("TYPE_VIEW_CLICKED")
    assertThat(events[0].eventMap["package_name"]).isEqualTo("com.test.app")
    assertThat(events[0].eventMap["class_name"]).isEqualTo("android.widget.Button")

    // Buffer cleared after popEvents
    assertThat(service.popEvents()).isEmpty()
  }

  @Test
  fun onAccessibilityEvent_whenTrackingDisabled_doesNotBufferEvent() {
    service.isEventTrackingEnabled = false
    val event =
      AccessibilityEvent().apply {
        eventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        packageName = "com.test.app"
        className = "android.widget.Button"
        eventTime = 12345L
      }

    service.onAccessibilityEvent(event)

    val events = service.popEvents()
    assertThat(events).isEmpty()
  }

  @Test
  fun clearEvents_clearsBufferedEvents() {
    service.isEventTrackingEnabled = true
    val event =
      AccessibilityEvent().apply {
        eventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        packageName = "com.test.app"
        className = "android.widget.Button"
      }
    service.onAccessibilityEvent(event)

    service.clearEvents()
    assertThat(service.popEvents()).isEmpty()
  }

  @Test
  fun systemGestureInjector_allMethods_whenBoundAndUnbound() {
    val injector = SystemGestureInjector()

    // 1. When bound
    assertThat(injector.getRootNode()).isNull()
    assertThat(injector.getActivePackage()).isEqualTo("")
    assertThat(injector.getActiveActivity()).isEqualTo("")
    assertThat(injector.performGlobalAction(1)).isTrue()
    try {
      val stroke =
        GestureDescription.StrokeDescription(
          android.graphics.Path().apply { lineTo(10f, 10f) },
          0L,
          100L,
        )
      val gesture = GestureDescription.Builder().addStroke(stroke).build()
      injector.injectGesture(gesture, null)
    } catch (e: Exception) {
      // Ignored if service.dispatchGesture fails in unit test environment
    }
    injector.setEventTrackingEnabled(true)
    val event =
      AccessibilityEvent().apply {
        eventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        packageName = "com.test.app"
        className = "android.widget.Button"
      }
    service.onAccessibilityEvent(event)

    val events = injector.popEvents()
    assertThat(events).hasSize(1)

    injector.setEventTrackingEnabled(true)
    service.onAccessibilityEvent(event)
    injector.clearEvents()
    assertThat(injector.popEvents()).isEmpty()

    // 2. When unbound (test catch blocks)
    val field = InputService::class.java.getDeclaredField("instance")
    field.isAccessible = true
    field.set(null, null)

    assertThat(injector.popEvents()).isEmpty()
    injector.setEventTrackingEnabled(true)
    injector.clearEvents()
  }
}
