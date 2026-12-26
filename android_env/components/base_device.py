# coding=utf-8
# Copyright 2026 DeepMind Technologies Limited.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""OS-agnostic base handle to a device running a DeviceEnv server."""

from collections.abc import Callable, Sequence
import time
from typing import Any, Self

from absl import logging
from android_env.components import device_connection
from android_env.proto import device_env_service_pb2
import cv2
import numpy as np


class BaseDevice:
  """OS-agnostic base handle to a device running a DeviceEnv server."""

  def __init__(
      self,
      connection: device_connection.DeviceConnection,
      on_close_callbacks: Sequence[Callable[[], None]] | None = None,
      on_error_callbacks: (
          Sequence[Callable[[Any, Any, Any], None]] | None
      ) = None,
  ):
    """Initializes the BaseDevice handle.

    Args:
      connection: Low-level WebSocket transport connection to the device server.
      on_close_callbacks: Callbacks executed when close() is called.
      on_error_callbacks: Callbacks executed when exiting context manager with
        an error.
    """
    self._connection = connection
    self._on_close_callbacks = list(on_close_callbacks or [])
    self._on_error_callbacks = list(on_error_callbacks or [])
    self._clock_offset_ms = 0
    self._sync_clock()

  def invalidate_state(self) -> None:
    """Drops cached device state so the next get_state() awaits fresh state."""
    self._connection.invalidate_state()

  def get_state(self) -> device_env_service_pb2.DeviceState:
    """Returns the latest device state snapshot from the server."""
    state = self._connection.get_device_state()
    self._decode_screenshot_signals(state)
    return state

  def send_action(self, action: device_env_service_pb2.Action) -> None:
    """Sends an input action (touch, pointer, key, text) to the device."""
    msg = device_env_service_pb2.ClientMessage(
        inject_action=device_env_service_pb2.InjectActionRequest(action=action)
    )
    self._connection.send_message(msg)

  def update_subscriptions(
      self, active_signals: set[device_env_service_pb2.DeviceSignal]
  ) -> None:
    """Updates the set of active telemetry signals streamed by the device."""
    req = device_env_service_pb2.UpdateSubscriptionsRequest()
    req.active_signals.extend(active_signals)
    self._connection.send_message(
        device_env_service_pb2.ClientMessage(update_subscriptions=req)
    )
    # Drop any pre-subscription snapshot (e.g. from clock sync) so the next
    # get_state() call awaits a direct reply for the updated subscription set.
    self._connection.invalidate_state()

  def close(self) -> None:
    """Closes the WebSocket connection and runs all cleanup callbacks."""
    logging.info('Closing %s...', type(self).__name__)
    self._connection.close()
    for cb in self._on_close_callbacks:
      cb()

  def __enter__(self) -> Self:
    return self

  def __exit__(self, exc_type: Any, exc_value: Any, traceback: Any) -> None:
    if exc_type is not None:
      for cb in self._on_error_callbacks:
        cb(exc_type, exc_value, traceback)
    self.close()

  def _has_encoded_screenshot(
      self, signal: device_env_service_pb2.StreamedSignal
  ) -> bool:
    """Checks whether a signal carries compressed screenshot bytes to decode.

    Why: Keeps `_decode_screenshot_signals` free of compound inline conditions.

    Args:
      signal: Candidate StreamedSignal from a DeviceState snapshot.

    Returns:
      True if the signal is a screenshot containing non-empty encoded bytes.
    """
    return bool(
        signal.type == device_env_service_pb2.DEVICE_SIGNAL_SCREENSHOT
        and signal.HasField('screenshot')
        and signal.screenshot.encoded_bytes
    )

  def _decode_screenshot_signals(
      self, state: device_env_service_pb2.DeviceState
  ) -> None:
    """Decodes compressed screenshot bytes into RGB pixels in place.

    Why: Servers stream JPEG/PNG bytes for low bandwidth; callers need RGB.

    Args:
      state: DeviceState whose screenshot signal is decoded in place.
    """
    for signal in state.signals:
      if self._has_encoded_screenshot(signal):
        img_arr = np.frombuffer(signal.screenshot.encoded_bytes, dtype=np.uint8)
        frame = cv2.imdecode(img_arr, cv2.IMREAD_COLOR)
        if frame is not None:
          rgb_frame = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
          h, w, _ = rgb_frame.shape
          signal.screenshot.decoded.raw_pixels = rgb_frame.tobytes()
          signal.screenshot.decoded.width = w
          signal.screenshot.decoded.height = h
        break

  def _sync_clock(self) -> None:
    """Estimates the wall-clock offset between host and device via RTT.

    Why: Host and device clocks drift independently, so latency calculations
    require an initial offset estimate from `device_time_ms` settings.
    """
    request_start_ms = time.time_ns() // 1_000_000
    try:
      state = self._connection.get_device_state()
    except (RuntimeError, ValueError) as e:
      logging.warning('Clock sync skipped: %s', e)
      return

    round_trip_ms = (time.time_ns() // 1_000_000) - request_start_ms
    device_time_str = self._get_device_settings(state).get('device_time_ms')
    if device_time_str:
      self._clock_offset_ms = int(device_time_str) - (
          request_start_ms + round_trip_ms // 2
      )
      logging.info(
          'Clock sync: RTT=%dms, offset=%dms',
          round_trip_ms,
          self._clock_offset_ms,
      )

  def _get_device_settings(
      self, state: device_env_service_pb2.DeviceState
  ) -> dict[str, str]:
    """Extracts the key-value settings map from a DeviceState snapshot.

    Why: Centralizes lookup of `DEVICE_SIGNAL_DEVICE_SETTINGS` entries such as
    `device_time_ms` for clock synchronization.

    Args:
      state: DeviceState protobuf to inspect.

    Returns:
      Dictionary of setting keys to string values, or empty dict if absent.
    """
    for signal in state.signals:
      if signal.type == device_env_service_pb2.DEVICE_SIGNAL_DEVICE_SETTINGS:
        return dict(signal.device_settings.entries)
    return {}
