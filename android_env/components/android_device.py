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

"""First-class ergonomic handle to an Android device or emulator."""

from collections.abc import Callable, Sequence
from typing import Any

from android_env.components import adb_call_parser as adb_parser
from android_env.components import base_device
from android_env.components import device_connection
from android_env.components import errors
from android_env.proto import adb_pb2


class AndroidDevice(base_device.BaseDevice):
  """Ergonomic handle to an Android device running the Core on-device server."""

  def __init__(
      self,
      connection: device_connection.DeviceConnection,
      adb_call_parser: adb_parser.AdbCallParser | None = None,
      on_close_callbacks: Sequence[Callable[[], None]] | None = None,
      on_error_callbacks: (
          Sequence[Callable[[Any, Any, Any], None]] | None
      ) = None,
  ):
    """Initializes the AndroidDevice handle.

    Args:
      connection: Low-level WebSocket transport connection to the device.
      adb_call_parser: Optional AdbCallParser instance for ADB calls.
      on_close_callbacks: Callbacks executed when close() is called.
      on_error_callbacks: Callbacks executed when exiting context manager with
        an error.
    """
    super().__init__(
        connection=connection,
        on_close_callbacks=on_close_callbacks,
        on_error_callbacks=on_error_callbacks,
    )
    self._adb_call_parser = adb_call_parser

  def execute_adb_call(self, call: adb_pb2.AdbRequest) -> adb_pb2.AdbResponse:
    """Executes an AdbRequest using the device's AdbCallParser."""
    if self._adb_call_parser is None:
      raise errors.AdbControllerError('ADB is not configured for this device.')
    return self._adb_call_parser.parse(call)
