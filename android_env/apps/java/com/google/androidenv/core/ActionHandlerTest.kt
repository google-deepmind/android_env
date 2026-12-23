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
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@RunWith(androidx.test.ext.junit.runners.AndroidJUnit4::class)
class ActionHandlerTest {

  private val mockGestureInjector = mock<GestureInjector>()
  private lateinit var handler: ActionHandler

  @Before
  fun setUp() {
    handler = ActionHandler(mockGestureInjector)
  }

  @Test
  fun injectAction_touch_callsInputServiceWithScaledCoordinates() {
    val action =
      Action(
        actionType = ActionType.TOUCH_DOWN,
        touchPosition = listOf(0.5f, 0.25f),
        keycode = null,
      )

    handler.injectAction(action, 1000, 2000)

    val gestureCaptor = argumentCaptor<GestureDescription>()
    verify(mockGestureInjector).injectGesture(gestureCaptor.capture(), any())

    val gesture = gestureCaptor.firstValue
    assertThat(gesture).isNotNull()
  }

  @Test
  fun injectAction_keyEvent_callsPerformGlobalAction() {
    val action =
      Action(
        actionType = ActionType.KEY_EVENT,
        touchPosition = null,
        keycode = 4, // BACK -> GLOBAL_ACTION_BACK = 1
      )

    handler.injectAction(action, 1000, 2000)

    verify(mockGestureInjector).performGlobalAction(1)
  }

  private fun focusedNode(
    text: String,
    start: Int,
    end: Int = start,
    maxLength: Int = -1,
    isPassword: Boolean = false,
  ): AccessibilityNodeInfo {
    var value: CharSequence? = text
    val node =
      mock<AccessibilityNodeInfo> { target ->
        on { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } doReturn target
        on { isFocused } doReturn true
        on { isEditable } doReturn true
        on { this.isPassword } doReturn isPassword
        on { this.text }.thenAnswer { value }
        on { refresh() } doReturn true
        on { textSelectionStart } doReturn start
        on { textSelectionEnd } doReturn end
        on { maxTextLength } doReturn maxLength
        on { performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any()) }.thenAnswer {
          value =
            it.getArgument<Bundle>(1)
              .getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
          true
        }
      }
    mockGestureInjector.stub { on { getRootNode() } doReturn node }
    return node
  }

  private fun insert(text: String) =
    Action(ActionType.SET_TEXT, touchPosition = null, keycode = null, text = text)

  private fun key(code: Int) = Action(ActionType.KEY_EVENT, touchPosition = null, keycode = code)

  private fun select(start: Int?, end: Int? = null) =
    Action(
      ActionType.SET_SELECTION,
      touchPosition = null,
      keycode = null,
      selectionStart = start,
      selectionEnd = end,
    )

  private fun assertEdit(node: AccessibilityNodeInfo, action: Action, text: String, cursor: Int?) {
    handler.injectAction(action, 1000, 2000)

    val textArgs = argumentCaptor<Bundle>()
    verify(node).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), textArgs.capture())
    val actual =
      textArgs.firstValue.getCharSequence(
        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE
      )
    assertThat(actual).isEqualTo(text)
    if (cursor == null) {
      // ACTION_SET_TEXT puts the cursor after any formatting applied by the field.
      verify(node, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_SELECTION), any())
    } else {
      assertCursor(node, cursor)
    }
  }

  private fun assertCursor(node: AccessibilityNodeInfo, cursor: Int) {
    assertSelection(node, cursor, cursor)
  }

  private fun assertSelection(node: AccessibilityNodeInfo, start: Int, end: Int) {
    val selection = argumentCaptor<Bundle>()
    verify(node).performAction(eq(AccessibilityNodeInfo.ACTION_SET_SELECTION), selection.capture())
    val args = selection.firstValue
    assertThat(args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, -1))
      .isEqualTo(start)
    assertThat(args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, -1))
      .isEqualTo(end)
  }

  private fun assertNoEdit(node: AccessibilityNodeInfo, action: Action) {
    handler.injectAction(action, 1000, 2000)

    verify(node, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
    verify(node, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_SELECTION), any())
  }

  @Test
  fun injectAction_selectableReadOnlyField_allowsCursorMovementButNotEdits() {
    val node = focusedNode("abc", 1)
    node.stub {
      on { isEditable } doReturn false
      on { actionList } doReturn listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION)
    }

    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_RIGHT), 1000, 2000)
    assertCursor(node, 2)
    handler.injectAction(insert("X"), 1000, 2000)
    verify(node, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
  }

  @Test
  fun injectAction_targetLosesFocusOnRefresh_doesNotOverwritePreviousField() {
    val node = focusedNode("abc", 1)
    node.stub { on { isFocused }.thenReturn(true, false) }

    assertNoEdit(node, insert("X"))
  }

  @Test
  fun injectAction_targetStopsBeingEditableOnRefresh_doesNotEdit() {
    val node = focusedNode("abc", 1)
    node.stub { on { isEditable }.thenReturn(true, false) }

    assertNoEdit(node, insert("X"))
  }

  @Test
  fun injectAction_setSelection_focusesUnfocusedEditableAtZero() {
    val node = unfocusedNode("hello")
    handler.injectAction(select(0, 0), 1000, 2000)
    verify(node).performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    assertSelection(node, 0, 0)

    val nonZero = unfocusedNode("hello")
    handler.injectAction(select(2, 2), 1000, 2000)
    verify(nonZero, never()).performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    assertSelection(nonZero, 2, 2)

    val rangeFromZero = unfocusedNode("hello")
    handler.injectAction(select(0, 2), 1000, 2000)
    verify(rangeFromZero, never()).performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    assertSelection(rangeFromZero, 0, 2)
  }

  @Test
  fun injectAction_setSelection_resolvesNegativeAndOmittedEnd() {
    val toEnd = focusedNode("hello", 0)
    handler.injectAction(select(1, -1), 1000, 2000)
    assertSelection(toEnd, 1, 5)

    val collapsed = focusedNode("hello", 0)
    handler.injectAction(select(2), 1000, 2000)
    assertSelection(collapsed, 2, 2)
  }

  @Test
  fun injectAction_setSelection_allowsFocusedReadOnlySelectableOnly() {
    val readOnly = focusedNode("abc", 0)
    readOnly.stub {
      on { isEditable } doReturn false
      on { actionList } doReturn listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION)
    }
    handler.injectAction(select(0, 2), 1000, 2000)
    assertSelection(readOnly, 0, 2)
    verify(readOnly, never()).performAction(AccessibilityNodeInfo.ACTION_FOCUS)

    val plain = focusedNode("abc", 0)
    plain.stub {
      on { isEditable } doReturn false
      on { actionList } doReturn emptyList()
    }
    handler.injectAction(select(0, 2), 1000, 2000)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_RIGHT), 1000, 2000)
    verify(plain, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_SELECTION), any())

    val unfocusedReadOnly = focusedNode("abc", 0)
    unfocusedReadOnly.stub {
      on { isFocused } doReturn false
      on { isEditable } doReturn false
      on { actionList } doReturn listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION)
    }
    assertNoEdit(unfocusedReadOnly, select(0, 2))
  }

  @Test
  fun injectAction_moveEnd_movesCursorToTextLength() {
    val node = focusedNode("hello", 1)
    handler.injectAction(key(KeyEvent.KEYCODE_MOVE_END), 1000, 2000)
    assertCursor(node, 5)
  }

  @Test
  fun injectAction_setText_appendsToExistingNodeText() {
    assertEdit(focusedNode("hello ", -1), insert("world"), "hello world", cursor = null)
  }

  @Test
  fun injectAction_editAtEnd_leavesCursorAtFormattedEnd() {
    assertEdit(focusedNode("555", 3), insert("1"), "5551", cursor = null)
    assertEdit(focusedNode("555-1234", 4, 8), insert("9"), "555-9", cursor = null)
  }

  private fun unfocusedNode(text: String) =
    focusedNode(text, 0).stub {
      on { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } doReturn null
      on { isFocused } doReturn false
    }

  @Test
  fun injectAction_homeOnUnfocusedField_establishesExplicitCursor() {
    val node = unfocusedNode("hello")
    handler.injectAction(key(KeyEvent.KEYCODE_MOVE_HOME), 1000, 2000)
    verify(node).performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    assertCursor(node, 0)
  }

  @Test
  fun injectAction_unfocusedEditableWithDefaultCursor_editsAtEnd() {
    assertEdit(unfocusedNode("hello"), insert("X"), "helloX", cursor = null)
    assertEdit(unfocusedNode("hello"), key(KeyEvent.KEYCODE_DEL), "hell", cursor = null)

    val explicit =
      unfocusedNode("hello").stub {
        on { textSelectionStart } doReturn 2
        on { textSelectionEnd } doReturn 2
      }
    assertEdit(explicit, insert("X"), "heXllo", cursor = 3)
  }

  private fun fieldNextToButton(
    text: String,
    buttonFocused: Boolean,
    accessibilityFocused: Boolean = false,
    buttonRefreshed: Boolean = true,
  ): AccessibilityNodeInfo {
    val field = unfocusedNode(text)
    val button =
      mock<AccessibilityNodeInfo> {
        on { refresh() } doReturn buttonRefreshed
        on { isFocused } doReturn buttonFocused
        on { isAccessibilityFocused } doReturn accessibilityFocused
      }
    val root =
      mock<AccessibilityNodeInfo> {
        on { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } doReturn button
        on { childCount } doReturn 2
        on { getChild(0) } doReturn button
        on { getChild(1) } doReturn field
      }
    mockGestureInjector.stub { on { getRootNode() } doReturn root }
    return field
  }

  @Test
  fun injectAction_staleButtonFocus_fallsBackToEditableField() {
    assertEdit(fieldNextToButton("abc", buttonFocused = false), insert("X"), "abcX", cursor = null)
  }

  @Test
  fun injectAction_staleButtonFocus_prefersFocusedEditableOverUnfocused() {
    val unfocused = unfocusedNode("abc")
    val focused = focusedNode("xyz", 1)
    val button =
      mock<AccessibilityNodeInfo> {
        on { refresh() } doReturn true
        on { isFocused } doReturn false
      }
    val root =
      mock<AccessibilityNodeInfo> {
        on { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } doReturn button
        on { childCount } doReturn 3
        on { getChild(0) } doReturn button
        on { getChild(1) } doReturn unfocused
        on { getChild(2) } doReturn focused
      }
    mockGestureInjector.stub { on { getRootNode() } doReturn root }
    assertEdit(focused, insert("Q"), "xQyz", cursor = 2)
    verify(unfocused, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
  }

  private fun windowRoot(
    vararg children: AccessibilityNodeInfo,
    focused: AccessibilityNodeInfo? = null,
  ): AccessibilityNodeInfo = mock {
    on { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } doReturn focused
    on { childCount } doReturn children.size
    children.forEachIndexed { index, child -> on { getChild(index) } doReturn child }
  }

  @Test
  fun injectAction_staleButtonFocus_fallsBackAcrossWindowsWhenActiveRootLacksEditable() {
    for (activeIsKeyboard in listOf(false, true)) {
      val field = unfocusedNode("abc")
      val button = mock<AccessibilityNodeInfo> { on { refresh() } doReturn true }
      val keyboardRoot = windowRoot()
      val appRoot = windowRoot(button, field, focused = button)
      mockGestureInjector.stub {
        on { getRootNode() } doReturn (if (activeIsKeyboard) keyboardRoot else null)
        on { getRootNodes() } doReturn listOf(keyboardRoot, appRoot)
      }
      assertEdit(field, insert("X"), "abcX", cursor = null)
    }

    val button = mock<AccessibilityNodeInfo> { on { refresh() } doReturn true }
    val emptyRoot = windowRoot()
    val buttonOnlyRoot = windowRoot(button, focused = button)
    mockGestureInjector.stub {
      on { getRootNode() } doReturn null
      on { getRootNodes() } doReturn listOf(emptyRoot, buttonOnlyRoot)
    }
    assertNoEdit(button, insert("X"))
  }

  @Test
  fun injectAction_staleButtonFocus_prefersFocusedEditableInOtherWindowOverUnfocusedActive() {
    val activeUnfocused = unfocusedNode("abc")
    val otherFocused = focusedNode("xyz", 1)
    val button = mock<AccessibilityNodeInfo> { on { refresh() } doReturn true }
    val activeRoot = windowRoot(activeUnfocused)
    val otherRoot = windowRoot(button, otherFocused, focused = button)
    mockGestureInjector.stub {
      on { getRootNode() } doReturn activeRoot
      on { getRootNodes() } doReturn listOf(activeRoot, otherRoot)
    }
    assertEdit(otherFocused, insert("Q"), "xQyz", cursor = 2)
    verify(activeUnfocused, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
  }

  @Test
  fun injectAction_staleButtonFocus_checksActiveRootBeforeOtherWindows() {
    val otherFocused = focusedNode("abc", 1)
    val activeFocused = focusedNode("xyz", 1)
    val button1 = mock<AccessibilityNodeInfo> { on { refresh() } doReturn true }
    val otherRoot1 = windowRoot(button1, otherFocused, focused = button1)
    val activeRoot1 = windowRoot(activeFocused)
    mockGestureInjector.stub {
      on { getRootNode() } doReturn activeRoot1
      on { getRootNodes() } doReturn listOf(otherRoot1, activeRoot1)
    }
    assertEdit(activeFocused, insert("Q"), "xQyz", cursor = 2)
    verify(otherFocused, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())

    val otherUnfocused = unfocusedNode("abc")
    val activeUnfocused = unfocusedNode("xyz")
    val button2 = mock<AccessibilityNodeInfo> { on { refresh() } doReturn true }
    val otherRoot2 = windowRoot(button2, otherUnfocused, focused = button2)
    val activeRoot2 = windowRoot(activeUnfocused)
    mockGestureInjector.stub {
      on { getRootNode() } doReturn activeRoot2
      on { getRootNodes() } doReturn listOf(otherRoot2, activeRoot2)
    }
    assertEdit(activeUnfocused, insert("Q"), "xyzQ", cursor = null)
    verify(otherUnfocused, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
  }

  @Test
  fun injectAction_focusedButton_doesNotEditAnotherField() {
    assertNoEdit(fieldNextToButton("abc", buttonFocused = true), insert("X"))
  }

  @Test
  fun injectAction_accessibilityFocusedButton_doesNotEditAnotherField() {
    assertNoEdit(
      fieldNextToButton("abc", buttonFocused = false, accessibilityFocused = true),
      insert("X"),
    )
  }

  @Test
  fun injectAction_obsoleteNonEditableFocus_doesNotEditAnotherField() {
    assertNoEdit(
      fieldNextToButton("abc", buttonFocused = false, buttonRefreshed = false),
      insert("X"),
    )
  }

  @Test
  fun injectAction_focusedContainer_editsFocusedChild() {
    val field = focusedNode("abc", 1)
    val container =
      mock<AccessibilityNodeInfo> { host ->
        on { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } doReturn host
        on { refresh() } doReturn true
        on { isFocused } doReturn true
        on { childCount } doReturn 1
        on { getChild(0) } doReturn field
      }
    mockGestureInjector.stub { on { getRootNode() } doReturn container }
    assertEdit(field, insert("X"), "aXbc", cursor = 2)
  }

  @Test
  fun injectAction_arrowKeys_skipSurrogatePair() {
    val after = focusedNode("A😀B", 3)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_LEFT), 1000, 2000)
    assertCursor(after, 1)

    val before = focusedNode("A😀B", 1)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_RIGHT), 1000, 2000)
    assertCursor(before, 3)
  }

  @Test
  fun injectAction_arrowKeys_collapseSelectionToEdge() {
    val right = focusedNode("abcd", 1, 4)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_RIGHT), 1000, 2000)
    assertCursor(right, 4)

    val left = focusedNode("abcd", 1, 4)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_LEFT), 1000, 2000)
    assertCursor(left, 1)

    val reversedLeft = focusedNode("abcd", 4, 1)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_LEFT), 1000, 2000)
    assertCursor(reversedLeft, 1)

    val reversedRight = focusedNode("abcd", 4, 1)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_RIGHT), 1000, 2000)
    assertCursor(reversedRight, 4)

    val halfInvalid = focusedNode("abcd", 1, -1)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_RIGHT), 1000, 2000)
    assertCursor(halfInvalid, 2)
  }

  @Test
  fun injectAction_arrowKeys_boundInvalidOffsets() {
    val unknownRight = focusedNode("ab", -1)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_RIGHT), 1000, 2000)
    assertCursor(unknownRight, 0)

    val unknownLeft = focusedNode("ab", -1)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_LEFT), 1000, 2000)
    assertCursor(unknownLeft, 0)

    val pastEndLeft = focusedNode("ab", 3)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_LEFT), 1000, 2000)
    assertCursor(pastEndLeft, 2)

    val pastEndRight = focusedNode("ab", 3)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_RIGHT), 1000, 2000)
    assertCursor(pastEndRight, 2)
  }

  @Test
  fun injectAction_arrowKeys_stayAtTextBounds() {
    val atStart = focusedNode("ab", 0)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_LEFT), 1000, 2000)
    assertCursor(atStart, 0)

    val atEnd = focusedNode("ab", 2)
    handler.injectAction(key(KeyEvent.KEYCODE_DPAD_RIGHT), 1000, 2000)
    assertCursor(atEnd, 2)
  }

  @Test
  fun injectAction_setText_insertsAtCursorAndAdvancesCursor() {
    assertEdit(focusedNode("hello", 0), insert("X"), "Xhello", cursor = 1)
    assertEdit(focusedNode("hello", 2), insert("XY"), "heXYllo", cursor = 4)
    assertEdit(focusedNode("hello", 2), insert(" "), "he llo", cursor = 3)
    assertEdit(focusedNode("A😀B", 1), insert("X"), "AX😀B", cursor = 2)
    assertNoEdit(focusedNode("hello", 2), insert(""))
  }

  @Test
  fun injectAction_setText_clampsOutOfBoundsAndHalfUndefinedSelection() {
    assertEdit(focusedNode("hi", 10, 10), insert("X"), "hiX", cursor = null)
    assertEdit(focusedNode("hi", 1, -1), insert("X"), "hiX", cursor = null)
    assertEdit(focusedNode("hi", -1, 1), insert("X"), "hiX", cursor = null)
  }

  @Test
  fun injectAction_setText_replacesSelectedRangeIncludingReversedSelection() {
    assertEdit(focusedNode("hello", 4, 1), insert("a"), "hao", cursor = 2)
    assertEdit(focusedNode("hello", 1, 4), insert(""), "ho", cursor = 1)
  }

  @Test
  fun injectAction_setText_fullField_preservesTextAndCursor() {
    assertNoEdit(focusedNode("abcd", 2, maxLength = 4), insert("X"))
    assertNoEdit(focusedNode("abcde", 2, maxLength = 4), insert("X"))
    assertNoEdit(focusedNode("", 0, maxLength = 0), insert("X"))
  }

  @Test
  fun injectAction_reducedLimit_doesNotTruncateUnselectedSuffix() {
    assertNoEdit(focusedNode("abcdef", 1, 2, maxLength = 4), insert(""))
    assertNoEdit(focusedNode("ab", 0, 1, maxLength = 0), insert(""))
    assertEdit(focusedNode("ab", 0, 2, maxLength = 0), insert("X"), "", cursor = null)
    assertEdit(
      focusedNode("abcdef", 1, 3, maxLength = 4),
      key(KeyEvent.KEYCODE_DEL),
      "adef",
      cursor = 1,
    )
  }

  @Test
  fun injectAction_middleInsertion_tracksRegroupedSpaces() {
    val node = focusedNode("1234 5678", 4)
    node.stub { on { text }.thenReturn("1234 5678", "1234 9567 8") }
    assertEdit(node, insert("9"), "12349 5678", cursor = 6)
  }

  @Test
  fun injectAction_setText_readsFreshTextAndCursorBeforeEachEdit() {
    var fresh = false
    val node = focusedNode("abc", 3)
    node.stub {
      on { refresh() }.thenAnswer {
        fresh = true
        true
      }
      on { text }.thenAnswer { if (fresh) "abcd" else "abc" }
      on { textSelectionStart }.thenAnswer { if (fresh) 4 else 3 }
      on { textSelectionEnd }.thenAnswer { if (fresh) 4 else 3 }
    }
    assertEdit(node, insert("e"), "abcde", cursor = null)
  }

  @Test
  fun injectAction_middleInsertion_setsCursorWhenViewStillReportsOldText() {
    val node = focusedNode("hello", 2)
    node.stub { on { text } doReturn "hello" }
    assertEdit(node, insert("X"), "heXllo", cursor = 3)
  }

  @Test
  fun injectAction_rejectedInsertion_doesNotMoveCursorInsideEmoji() {
    val node = focusedNode("A😀B", 1)
    node.stub { on { text } doReturn "A😀B" }

    handler.injectAction(insert("X"), 1000, 2000)

    verify(node).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
    verify(node, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_SELECTION), any())
  }

  @Test
  fun injectAction_middleInsertion_doesNotGuessCursorIfFieldRewritesText() {
    val node = focusedNode("12", 1)
    node.stub { on { text }.thenReturn("12", "1-X2") }
    handler.injectAction(insert("X"), 1000, 2000)
    verify(node).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
    verify(node, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_SELECTION), any())
  }

  @Test
  fun injectAction_middleInsertion_obsoleteNode_doesNotSetSelection() {
    val node = focusedNode("ab", 1)
    node.stub { on { refresh() }.thenReturn(true, false) }

    handler.injectAction(insert("X"), 1000, 2000)

    verify(node).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
    verify(node, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_SELECTION), any())
  }

  @Test
  fun injectAction_middleEdit_targetLosesFocusAfterSetText_doesNotRefocusOrSelect() {
    var focused = true
    val node = focusedNode("abc", 0, 1)
    node.stub {
      on { isFocused }.thenAnswer { focused }
      doAnswer {
          focused = false
          true
        }
        .on { performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any()) }
    }

    handler.injectAction(insert(""), 1000, 2000)

    verify(node).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
    verify(node, never()).performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    verify(node, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_SELECTION), any())
  }

  @Test
  fun injectAction_middleEdit_targetStopsBeingEditableAfterSetText_doesNotSelect() {
    var editable = true
    val node = focusedNode("abc", 1)
    node.stub {
      on { isEditable }.thenAnswer { editable }
      doAnswer {
          editable = false
          true
        }
        .on { performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any()) }
    }

    handler.injectAction(insert("X"), 1000, 2000)

    verify(node).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
    verify(node, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_SELECTION), any())
  }

  @Test
  fun injectAction_setText_obsoleteNode_doesNotOverwriteField() {
    val node = focusedNode("abc", 3)
    node.stub { on { refresh() } doReturn false }
    assertNoEdit(node, insert("e"))
  }

  @Test
  fun injectAction_setText_limitsOnlyTheReplacement() {
    assertEdit(focusedNode("abc", 2, maxLength = 4), insert("XY"), "abXc", cursor = 3)
    assertEdit(focusedNode("abcd", 1, 3, maxLength = 4), insert("XYZ"), "aXYd", cursor = 3)
  }

  @Test
  fun injectAction_setText_doesNotSplitSurrogatePairsAtLengthLimit() {
    assertNoEdit(focusedNode("abc", 2, maxLength = 4), insert("😀"))
    assertEdit(focusedNode("abcd", 1, 2, maxLength = 4), insert("😀"), "acd", cursor = 1)
    assertEdit(focusedNode("ab", 1, maxLength = 4), insert("X😀"), "aXb", cursor = 2)
    assertEdit(focusedNode("ab", 1, maxLength = 4), insert("😀"), "a😀b", cursor = 3)
  }

  @Test
  fun injectAction_rejectedReplacement_deletesSelectionWhenResultFits() {
    assertEdit(focusedNode("abcd", 0, 1, maxLength = 4), insert("😀"), "bcd", cursor = 0)
    assertEdit(focusedNode("abcd", 3, 4, maxLength = 4), insert("😀"), "abc", cursor = null)
    assertEdit(focusedNode("abcd", 2, 1, maxLength = 4), insert("😀"), "acd", cursor = 1)
    assertEdit(focusedNode("abcde", 1, 2, maxLength = 4), insert("😀"), "acde", cursor = 1)
    assertNoEdit(focusedNode("abcdef", 1, 2, maxLength = 4), insert("😀"))
  }

  @Test
  fun injectAction_passwordField_skipsPartialMaskRewrites() {
    assertNoEdit(focusedNode("••••", 4, isPassword = true), insert("d"))
    assertNoEdit(focusedNode("••••", 0, isPassword = true), insert("X"))
    assertNoEdit(focusedNode("••••", 4, isPassword = true), key(KeyEvent.KEYCODE_DEL))
    assertNoEdit(focusedNode("••••", 0, isPassword = true), key(KeyEvent.KEYCODE_FORWARD_DEL))
    assertNoEdit(focusedNode("••••", 1, 2, isPassword = true), insert(""))
    assertNoEdit(focusedNode("••••", 1, 2, maxLength = 4, isPassword = true), insert("XY"))
    assertNoEdit(focusedNode("••••", 1, 2, maxLength = 4, isPassword = true), insert("😀"))
    assertNoEdit(focusedNode("••••", 0, 2, isPassword = true), insert("X"))
  }

  @Test
  fun injectAction_passwordField_allowsEmptyAndFullFieldEditsUnlessRejected() {
    assertEdit(focusedNode("", 0, isPassword = true), insert("abc"), "abc", cursor = null)
    assertEdit(focusedNode("••••", 0, 4, isPassword = true), insert("xy"), "xy", cursor = null)
    assertEdit(focusedNode("••••", 0, 4, isPassword = true), insert(""), "", cursor = null)
    assertEdit(
      focusedNode("••••", 0, 4, isPassword = true),
      key(KeyEvent.KEYCODE_DEL),
      "",
      cursor = null,
    )
    assertEdit(
      focusedNode("•", 1, isPassword = true),
      key(KeyEvent.KEYCODE_DEL),
      "",
      cursor = null,
    )
    assertNoEdit(focusedNode("••••", 0, 4, maxLength = 1, isPassword = true), insert("😀"))
  }

  @Test
  fun injectAction_setText_whenSetTextFails_doesNotUpdateSelection() {
    val node = focusedNode("hello", 2)
    node.stub {
      doReturn(false).on { performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any()) }
    }

    handler.injectAction(insert("X"), 1000, 2000)

    verify(node).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
    verify(node, never()).performAction(eq(AccessibilityNodeInfo.ACTION_SET_SELECTION), any())
  }

  @Test
  fun injectAction_setText_ignoresHintText() {
    val node = focusedNode("Search or type URL", -1)
    whenever(node.hintText).doReturn("Search or type URL")
    whenever(node.isShowingHintText).doReturn(true)

    assertEdit(node, insert("g"), "g", cursor = null)
  }

  @Test
  fun injectAction_setText_appendsToInputMatchingHint() {
    val node = focusedNode("Search", 6)
    whenever(node.hintText).doReturn("Search")
    whenever(node.isShowingHintText).doReturn(false)

    assertEdit(node, insert(" Google"), "Search Google", cursor = null)
  }

  @Test
  fun injectAction_keyEvent_del_removesLastChar() {
    assertEdit(focusedNode("hello", -1), key(KeyEvent.KEYCODE_DEL), "hell", cursor = null)
  }

  @Test
  fun injectAction_keyEvent_delAtStartOfField_isNoOp() {
    assertNoEdit(focusedNode("hello", 0), key(KeyEvent.KEYCODE_DEL))
    assertNoEdit(focusedNode("", -1), key(KeyEvent.KEYCODE_DEL))
  }

  @Test
  fun injectAction_keyEvent_delAtMiddleCursor_deletesBeforeCursorAndUpdatesSelection() {
    assertEdit(focusedNode("abcde", 3), key(KeyEvent.KEYCODE_DEL), "abde", cursor = 2)
    assertEdit(focusedNode("A😀B", 3), key(KeyEvent.KEYCODE_DEL), "AB", cursor = 1)
  }

  @Test
  fun injectAction_delete_removesWholeEmojiCluster() {
    assertEdit(focusedNode("A👍🏽B", 5), key(KeyEvent.KEYCODE_DEL), "AB", cursor = 1)
    assertEdit(focusedNode("A🇺🇸B", 1), key(KeyEvent.KEYCODE_FORWARD_DEL), "AB", cursor = 1)
  }

  @Test
  fun injectAction_keyEvent_forwardDelAtEndOfField_isNoOp() {
    assertNoEdit(focusedNode("hello", 5), key(KeyEvent.KEYCODE_FORWARD_DEL))
    assertNoEdit(focusedNode("", -1), key(KeyEvent.KEYCODE_FORWARD_DEL))
  }

  @Test
  fun injectAction_keyEvent_forwardDelAtMiddleAndUndefinedSelection() {
    assertEdit(focusedNode("abcde", 2), key(KeyEvent.KEYCODE_FORWARD_DEL), "abde", cursor = 2)
    assertEdit(focusedNode("hello", -1), key(KeyEvent.KEYCODE_FORWARD_DEL), "ello", cursor = 0)
    assertEdit(focusedNode("A😀B", 1), key(KeyEvent.KEYCODE_FORWARD_DEL), "AB", cursor = 1)
  }

  @Test
  fun injectAction_keyEvent_delWithReversedSelection_deletesSelectedRange() {
    assertEdit(focusedNode("hello", 4, 1), key(KeyEvent.KEYCODE_DEL), "ho", cursor = 1)
    assertEdit(focusedNode("A😀B", 1, 3), key(KeyEvent.KEYCODE_FORWARD_DEL), "AB", cursor = 1)
  }

  @Test
  fun injectAction_selectionSplitsSurrogatePair_doesNotCorruptText() {
    assertNoEdit(focusedNode("😀B", 1), insert("X"))
    assertNoEdit(focusedNode("A😀B", 2), insert("X"))
    assertNoEdit(focusedNode("A😀B", 2, 4), insert("X"))
    assertNoEdit(focusedNode("A😀B", 1, 2), key(KeyEvent.KEYCODE_DEL))
  }

  @Test
  fun injectAction_setText_targetsEditableHtmlNodeInChrome() {
    val mockRoot = mock<AccessibilityNodeInfo>()
    val mockHtmlInput = mock<AccessibilityNodeInfo>()
    whenever(mockRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).doReturn(null)
    whenever(mockRoot.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)).doReturn(null)
    whenever(mockRoot.childCount).doReturn(1)
    whenever(mockRoot.getChild(0)).doReturn(mockHtmlInput)
    mockHtmlInput.stub { on { refresh() } doReturn true }
    whenever(mockHtmlInput.isEditable).doReturn(true)
    whenever(mockHtmlInput.text).doReturn("test")
    whenever(mockHtmlInput.textSelectionStart).doReturn(-1)
    whenever(mockHtmlInput.textSelectionEnd).doReturn(-1)
    whenever(mockHtmlInput.maxTextLength).doReturn(-1)
    whenever(mockGestureInjector.getRootNode()).doReturn(mockRoot)

    val action =
      Action(actionType = ActionType.SET_TEXT, touchPosition = null, keycode = null, text = "ing")

    handler.injectAction(action, 1000, 2000)

    val argsCaptor = argumentCaptor<android.os.Bundle>()
    verify(mockHtmlInput)
      .performAction(
        org.mockito.kotlin.eq(AccessibilityNodeInfo.ACTION_SET_TEXT),
        argsCaptor.capture(),
      )
    val charSeq =
      argsCaptor.firstValue.getCharSequence(
        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE
      )
    assertThat(charSeq.toString()).isEqualTo("testing")
  }

  @Test
  fun injectAction_setText_findsEditableNodeInMultiWindowAppWhenKeyboardIsUp() {
    val keyboardRoot = mock<AccessibilityNodeInfo>()
    whenever(keyboardRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).doReturn(null)
    whenever(keyboardRoot.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)).doReturn(null)

    val chromeAppRoot = mock<AccessibilityNodeInfo>()
    val htmlInputNode = mock<AccessibilityNodeInfo>()
    whenever(chromeAppRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).doReturn(null)
    whenever(chromeAppRoot.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)).doReturn(null)
    whenever(chromeAppRoot.childCount).doReturn(1)
    whenever(chromeAppRoot.getChild(0)).doReturn(htmlInputNode)
    htmlInputNode.stub { on { refresh() } doReturn true }
    whenever(htmlInputNode.isEditable).doReturn(true)
    whenever(htmlInputNode.text).doReturn("google")
    whenever(htmlInputNode.textSelectionStart).doReturn(-1)
    whenever(htmlInputNode.textSelectionEnd).doReturn(-1)
    whenever(htmlInputNode.maxTextLength).doReturn(-1)

    whenever(mockGestureInjector.getRootNodes()).doReturn(listOf(keyboardRoot, chromeAppRoot))

    val action =
      Action(actionType = ActionType.SET_TEXT, touchPosition = null, keycode = null, text = ".com")

    handler.injectAction(action, 1000, 2000)

    val argsCaptor = argumentCaptor<android.os.Bundle>()
    verify(htmlInputNode)
      .performAction(
        org.mockito.kotlin.eq(AccessibilityNodeInfo.ACTION_SET_TEXT),
        argsCaptor.capture(),
      )
    val charSeq =
      argsCaptor.firstValue.getCharSequence(
        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE
      )
    assertThat(charSeq.toString()).isEqualTo("google.com")
  }
}
