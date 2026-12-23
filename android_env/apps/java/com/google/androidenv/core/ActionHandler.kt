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

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.icu.text.BreakIterator
import android.os.Bundle
import android.text.InputFilter
import android.text.SpannedString
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Handles touch gestures, key events, and accessibility actions for AndroidEnv.
 *
 * Note on WebContents / Chrome HTML inputs: Native Android View text controls (e.g. EditText, URL
 * bar) fully support text manipulation via ACTION_SET_TEXT, ACTION_SET_SELECTION, and clipboard
 * actions. WebContents rendered inside Chrome / WebViews use Chromium's virtual DOM accessibility
 * tree, which may not consistently receive or process AccessibilityNodeInfo text actions across all
 * web pages.
 */
class ActionHandler(private val gestureInjector: GestureInjector) {

  private val gestureLock = Any()
  private var latestStrokeDescription: GestureDescription.StrokeDescription? = null
  private var isTouching: Boolean = false
  private var latestX: Float = 0f
  private var latestY: Float = 0f

  fun injectAction(action: Action, width: Int, height: Int) {
    try {
      if (action.actionType == ActionType.KEY_EVENT) {
        action.keycode?.let { keycode ->
          when (keycode) {
            android.view.KeyEvent.KEYCODE_BACK -> {
              gestureInjector.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            }
            android.view.KeyEvent.KEYCODE_HOME -> {
              gestureInjector.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            }
            KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_FORWARD_DEL ->
              getTextTarget()?.let { editText(it, "", keycode) }
            android.view.KeyEvent.KEYCODE_ENTER -> {
              val targetNode = getTargetNode()
              if (targetNode != null) {
                var handled = false
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                  handled =
                    targetNode.performAction(
                      AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                    )
                }
                if (!handled) {
                  targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
              }
            }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
              val node = getTextTarget(selectionOnly = true) ?: return
              val text = getActualNodeText(node)
              val start = node.textSelectionStart
              val end = node.textSelectionEnd
              val left = keycode == KeyEvent.KEYCODE_DPAD_LEFT
              val cursor =
                when {
                  start !in 0..text.length -> start.coerceIn(0, text.length)
                  end in 0..text.length && start != end ->
                    if (left) minOf(start, end) else maxOf(start, end)
                  else -> adjacentOffset(text, start, backward = left)
                }
              setSelection(node, cursor)
            }
            KeyEvent.KEYCODE_MOVE_HOME ->
              getTextTarget(selectionOnly = true)?.let { setSelection(it, 0) }
            KeyEvent.KEYCODE_MOVE_END ->
              getTextTarget(selectionOnly = true)?.let {
                setSelection(it, getActualNodeText(it).length)
              }
            android.view.KeyEvent.KEYCODE_PAGE_UP -> {
              val targetNode = getTargetNode()
              targetNode?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            }
            android.view.KeyEvent.KEYCODE_PAGE_DOWN -> {
              val targetNode = getTargetNode()
              targetNode?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            else -> {
              Log.w(TAG, "Keycode $keycode injection not supported on-device without root.")
            }
          }
        }
      } else if (action.actionType == ActionType.SET_TEXT) {
        action.text?.let { textToSet ->
          val targetNode = getTextTarget()
          if (targetNode != null) {
            editText(targetNode, textToSet)
          } else {
            Log.w(TAG, "Could not find active focus node for SET_TEXT action.")
          }
        }
      } else if (action.actionType == ActionType.SET_SELECTION) {
        val targetNode = getTextTarget(selectionOnly = true)
        if (targetNode != null) {
          val textLen = getActualNodeText(targetNode).length
          val selStart = action.selectionStart ?: 0
          val rawEnd = action.selectionEnd ?: selStart
          val selEnd = if (rawEnd < 0) textLen else rawEnd.coerceAtMost(textLen)
          setSelection(targetNode, selStart, selEnd)
        }
      } else if (
        action.actionType == ActionType.CUT ||
          action.actionType == ActionType.COPY ||
          action.actionType == ActionType.PASTE
      ) {
        val targetNode = getTargetNode()
        if (targetNode != null) {
          val a11yAction =
            when (action.actionType) {
              ActionType.CUT -> AccessibilityNodeInfo.ACTION_CUT
              ActionType.COPY -> AccessibilityNodeInfo.ACTION_COPY
              else -> AccessibilityNodeInfo.ACTION_PASTE
            }
          targetNode.performAction(a11yAction)
        }
      } else {
        // Touch action
        val gesture = buildGesture(action, width, height)
        if (gesture != null) {
          gestureInjector.injectGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
              override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.i(TAG, "Gesture completed successfully")
              }

              override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Gesture cancelled")
              }
            },
          )
        }
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to inject action: ${e.message}", e)
    }
  }

  private fun adjacentOffset(text: String, offset: Int, backward: Boolean): Int {
    val boundaries = BreakIterator.getCharacterInstance().apply { setText(text) }
    val next = if (backward) boundaries.preceding(offset) else boundaries.following(offset)
    return if (next == BreakIterator.DONE) offset else next
  }

  private fun editText(node: AccessibilityNodeInfo, input: String, deleteKey: Int? = null) {
    val text = getActualNodeText(node)
    val anchor = node.textSelectionStart
    val focus = node.textSelectionEnd
    var start = if (deleteKey == KeyEvent.KEYCODE_FORWARD_DEL) 0 else text.length
    var end = start
    // An unfocused fallback field can report (0, 0) even before the user places a cursor.
    val wasFocused = node.isFocused
    val hasDefaultCursor = !wasFocused && anchor == 0 && focus == 0
    if (!hasDefaultCursor && anchor >= 0 && focus >= 0) {
      start = minOf(anchor, focus, text.length)
      end = maxOf(anchor, focus).coerceAtMost(text.length)
    }

    // Selection offsets count UTF-16 units and can fall inside a surrogate pair.
    fun splitsPair(index: Int) =
      index in 1 until text.length && Character.isSurrogatePair(text[index - 1], text[index])
    if (splitsPair(start) || splitsPair(end)) {
      Log.w(TAG, "Ignoring text edit because selection ($start, $end) splits a surrogate pair.")
      return
    }

    if (start == end) {
      when (deleteKey) {
        KeyEvent.KEYCODE_DEL -> start = adjacentOffset(text, start, backward = true)
        KeyEvent.KEYCODE_FORWARD_DEL -> end = adjacentOffset(text, end, backward = false)
      }
    }

    // Skip partial rewrites of password fields so mask characters are not written as text.
    if (node.isPassword && (start > 0 || end < text.length)) return

    // ACTION_SET_TEXT replaces the whole field. Limit the insertion to preserve its suffix.
    val limit = node.maxTextLength
    val inserted =
      if (limit >= 0) {
        InputFilter.LengthFilter(limit)
          .filter(input, 0, input.length, SpannedString(text), start, end) ?: input
      } else {
        input
      }
    // An empty replacement deletes the selection in EditText. Keep a selected password intact when
    // the length limit rejects a non-empty replacement.
    if (inserted.isEmpty() && (start == end || (input.isNotEmpty() && node.isPassword))) return

    val updated = text.replaceRange(start, end, inserted)
    // A field can lower its limit while it still contains a longer value.
    if (limit >= 0 && updated.length > limit) return
    val textArgs =
      Bundle().apply {
        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
      }
    if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, textArgs)) return

    // ACTION_SET_TEXT leaves the cursor at the end, including any separators the app adds.
    if (end == text.length || !node.refresh()) return
    if (!node.isEditable || (wasFocused && !node.isFocused)) return
    val actual = getActualNodeText(node)
    var cursor = start + inserted.length
    // Unchanged text can mean an asynchronous web edit or a rejected insertion.
    if (actual == text && splitsPair(cursor)) return
    if (actual != updated && actual != text) {
      // Preserve the logical position when the field regroups digits with spaces.
      if (actual.filterNot(Char::isWhitespace) != updated.filterNot(Char::isWhitespace)) return
      var remaining = updated.take(cursor).count { !it.isWhitespace() }
      cursor = 0
      while (remaining > 0) {
        if (!actual[cursor].isWhitespace()) remaining--
        cursor++
      }
    }
    setSelection(node, cursor)
  }

  private fun setSelection(node: AccessibilityNodeInfo, start: Int, end: Int = start) {
    // Distinguish an explicit move to the start from an unfocused field's default (0, 0).
    if (start == 0 && end == 0 && !node.isFocused) {
      node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }
    val selectionArgs =
      Bundle().apply {
        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
      }
    node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectionArgs)
  }

  private fun buildGesture(action: Action, width: Int, height: Int): GestureDescription? {
    synchronized(gestureLock) {
      val pos = action.touchPosition ?: return null
      if (pos.size < 2) return null
      val x = pos[0] * width
      val y = pos[1] * height

      val builder = GestureDescription.Builder()
      val segmentDuration: Long = 20
      val path = Path()

      when (action.actionType) {
        ActionType.TOUCH_DOWN -> {
          path.moveTo(x, y)
          path.lineTo(x, y)
          val stroke = GestureDescription.StrokeDescription(path, 0, segmentDuration, true)
          builder.addStroke(stroke)
          latestStrokeDescription = stroke
          isTouching = true
        }
        ActionType.TOUCH_MOVE -> {
          if (isTouching && latestStrokeDescription != null) {
            path.moveTo(latestX, latestY)
            path.lineTo(x, y)
            val stroke = latestStrokeDescription!!.continueStroke(path, 0, segmentDuration, true)
            builder.addStroke(stroke)
            latestStrokeDescription = stroke
          } else {
            path.moveTo(x, y)
            val stroke = GestureDescription.StrokeDescription(path, 0, segmentDuration, true)
            builder.addStroke(stroke)
            latestStrokeDescription = stroke
            isTouching = true
          }
        }
        ActionType.TOUCH_UP -> {
          if (isTouching && latestStrokeDescription != null) {
            path.moveTo(latestX, latestY)
            path.lineTo(x, y)
            val stroke = latestStrokeDescription!!.continueStroke(path, 0, segmentDuration, false)
            builder.addStroke(stroke)
          }
          latestStrokeDescription = null
          isTouching = false
        }
        else -> return null
      }
      latestX = x
      latestY = y
      if (path.isEmpty) return null
      return builder.build()
    }
  }

  private fun getActiveRootNode(): AccessibilityNodeInfo? {
    return gestureInjector.getRootNode()
      ?: try {
        InputService.getInstance().getRootNode()
      } catch (e: Exception) {
        null
      }
  }

  private fun getAllRootNodes(): List<AccessibilityNodeInfo> {
    val roots = gestureInjector.getRootNodes()
    if (roots.isNotEmpty()) return roots
    val singleRoot = gestureInjector.getRootNode()
    if (singleRoot != null) return listOf(singleRoot)
    return try {
      InputService.getInstance().getRootNodes()
    } catch (e: Exception) {
      emptyList()
    }
  }

  private fun getTextTarget(selectionOnly: Boolean = false): AccessibilityNodeInfo? {
    var target = getTargetNode() ?: return null
    if (!target.isEditable) {
      if (!target.refresh()) return null
      if (
        selectionOnly &&
          target.isFocused &&
          AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION in target.actionList
      ) {
        return target
      }
      // A focused WebView can host a virtual editor. A focused button must not redirect input.
      target =
        if (target.isFocused || target.isAccessibilityFocused) {
          findFocusedEditableNode(target) ?: return null
        } else {
          val roots = (listOfNotNull(getActiveRootNode()) + getAllRootNodes()).distinct()
          roots.firstNotNullOfOrNull { findFocusedEditableNode(it) }
            ?: roots.firstNotNullOfOrNull { findAnyEditableNode(it) }
            ?: return null
        }
    }
    // Do not overwrite a stale value or treat a field that lost focus as an unfocused fallback.
    val wasFocused = target.isFocused
    if (!target.refresh() || !target.isEditable || (wasFocused && !target.isFocused)) return null
    return target
  }

  private fun getTargetNode(): AccessibilityNodeInfo? {
    return findTargetNodeFromRoots(getActiveRootNode(), getAllRootNodes())
  }

  companion object {
    private const val TAG = "ActionHandler"

    private fun findTargetNodeFromRoots(
      activeRoot: AccessibilityNodeInfo?,
      allRoots: List<AccessibilityNodeInfo>,
    ): AccessibilityNodeInfo? {
      // 1. Try input focus in active window first (e.g. Chrome URL bar or native EditText)
      val activeInputFocused = activeRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
      if (activeInputFocused != null) return activeInputFocused

      // 2. Try accessibility focus in active window
      val activeA11yFocused = activeRoot?.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
      if (
        activeA11yFocused != null && (activeA11yFocused.isEditable || activeA11yFocused.isFocused)
      ) {
        return activeA11yFocused
      }

      // 3. Try input focus across all windows
      for (root in allRoots) {
        val inputFocused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (inputFocused != null) return inputFocused
      }

      // 4. Try accessibility focus across all windows
      for (root in allRoots) {
        val a11yFocused = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        if (a11yFocused != null && (a11yFocused.isEditable || a11yFocused.isFocused)) {
          return a11yFocused
        }
      }

      // 5. Search for a node that is explicitly focused AND editable (e.g. focused HTML input)
      for (root in allRoots) {
        val focusedEditable = findFocusedEditableNode(root)
        if (focusedEditable != null) return focusedEditable
      }

      // 6. Search for any editable node in all roots
      for (root in allRoots) {
        val editable = findAnyEditableNode(root)
        if (editable != null) return editable
      }

      return activeRoot ?: allRoots.firstOrNull()
    }

    private fun findFocusedEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
      if (node == null) return null
      if (node.isEditable && (node.isFocused || node.isAccessibilityFocused)) {
        return node
      }
      for (i in 0 until node.childCount) {
        val found = findFocusedEditableNode(node.getChild(i))
        if (found != null) return found
      }
      return null
    }

    private fun findAnyEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
      if (node == null) return null
      if (node.isEditable) {
        return node
      }
      for (i in 0 until node.childCount) {
        val found = findAnyEditableNode(node.getChild(i))
        if (found != null) return found
      }
      return null
    }

    private fun getActualNodeText(node: AccessibilityNodeInfo): String =
      if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
  }
}
