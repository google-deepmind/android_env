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

"""Manages low-level WebSocket connection to the on-device server."""

import threading
import time
from typing import Any

from absl import logging
from android_env.components import config_classes
from android_env.proto import device_env_service_pb2
import websocket

_STATE_TIMEOUT_S = 5.0
_LEGACY_APK_GRACE_S = 1.5


class DeviceConnection:
  """Manages low-level WebSocket connection to the on-device AndroidEnv server."""

  def __init__(self, config: config_classes.DeviceConnectionConfig):
    self._config = config
    self._url = f'ws://{self._config.host}:{self._config.websocket_port}'
    self._ws: Any = None
    self._state_lock = threading.Lock()
    self._state_condition = threading.Condition(self._state_lock)
    self._send_lock = threading.Lock()
    self._latest_state: device_env_service_pb2.DeviceState | None = None
    self._fallback_stream_state: device_env_service_pb2.DeviceState | None = (
        None
    )
    # NOMUTANTS(UOI): Overwritten immediately by connect() -> _reset_session_state_locked().
    self._awaiting_direct_state = False
    self._state_epoch = 0
    self._active_waiters = 0
    self._get_state_in_flight_epoch: int | None = None
    # NOMUTANTS(UOI): Overwritten immediately by connect() -> _reset_session_state_locked().
    self._fallback_only_apk = False
    # NOMUTANTS(UOI): Overwritten immediately by connect() -> _reset_session_state_locked().
    self._seen_get_state_response = False
    self._latest_error: str | None = None
    self._running = False
    self._reader_thread: threading.Thread | None = None
    self.connect()

  def _reset_session_state_locked(
      self,
      *,
      ws: Any = None,
      running: bool = False,
      reset_capabilities: bool = False,
  ) -> Any:
    """Resets session state under _state_condition and returns any prior socket."""
    prev_ws = self._ws
    self._ws = ws
    self._state_epoch += 1
    self._latest_state = None
    self._fallback_stream_state = None
    self._latest_error = None
    self._awaiting_direct_state = False
    self._active_waiters = 0
    self._get_state_in_flight_epoch = None
    self._running = running
    if reset_capabilities:
      self._fallback_only_apk = False
      self._seen_get_state_response = False
    self._state_condition.notify_all()
    return prev_ws

  @staticmethod
  def _close_socket_quietly(ws: Any) -> None:
    if ws is None:
      return
    try:
      ws.close()
    except (websocket.WebSocketException, OSError):
      pass

  def connect(self) -> None:
    """Establishes connection to the on-device WebSocket server."""
    try:
      ws = websocket.create_connection(self._url)
    except (websocket.WebSocketException, OSError) as e:
      raise RuntimeError(
          f'Failed to connect to WebSocket at {self._url}: {e}'
      ) from e

    with self._state_condition:
      prev_ws = self._reset_session_state_locked(
          ws=ws, running=True, reset_capabilities=True
      )
    self._close_socket_quietly(prev_ws)
    self._reader_thread = threading.Thread(
        target=self._receive_loop,
        args=(ws,),
        # NOMUTANTS(UOI): Daemon flag avoids blocking process exit.
        daemon=True,
    )
    self._reader_thread.start()

  def _set_error_locked(self, error_msg: str) -> None:
    """Stores a terminal/protocol error and wakes any blocked state waiters."""
    self._latest_error = error_msg
    self._latest_state = None
    self._fallback_stream_state = None
    self._awaiting_direct_state = False
    self._get_state_in_flight_epoch = None
    self._state_condition.notify_all()

  def _receive_loop(self, ws: Any) -> None:
    """Background loop to continuously read incoming WebSocket messages."""
    while True:
      with self._state_condition:
        if not self._running or self._ws is not ws:
          break
      try:
        resp_bytes = ws.recv()
        if resp_bytes is None:
          continue
        resp = device_env_service_pb2.ServerMessage()
        resp.ParseFromString(resp_bytes)

        with self._state_condition:
          if not self._running or self._ws is not ws:
            break
          if resp.HasField('error'):
            self._set_error_locked(f'Server error: {resp.error.message}')
          elif resp.HasField('state'):
            self._latest_error = None
            if resp.is_get_state_response:
              self._seen_get_state_response = True
              self._fallback_only_apk = False
            if (
                self._awaiting_direct_state
                and not resp.is_get_state_response
                and not self._fallback_only_apk
            ):
              # Skip background stream frames that may have been emitted before
              # an UpdateSubscriptionsRequest took effect on the server, while
              # retaining the latest one as a timeout fallback for older APKs.
              self._fallback_stream_state = resp.state
              if not self._seen_get_state_response:
                # Wake get_device_state() so N-1 APKs only wait a short grace
                # period rather than blocking for the full 5s timeout.
                self._state_condition.notify_all()
            else:
              self._latest_state = resp.state
              self._fallback_stream_state = None
              self._awaiting_direct_state = False
              self._get_state_in_flight_epoch = None
              self._state_condition.notify_all()
          else:
            self._set_error_locked('Server response missing state')
      except (websocket.WebSocketException, OSError, AttributeError) as e:
        logging.warning('WebSocket connection closed or error encountered.')
        with self._state_condition:
          if (
              self._running
              and self._ws is ws
              and self._active_waiters > 0
              and self._latest_state is None
          ):
            self._set_error_locked(f'WebSocket connection closed: {e}')
        break
      except (ValueError, TypeError):
        logging.exception('Error decoding ServerMessage.')

  def close(self) -> None:
    """Closes the WebSocket connection."""
    with self._state_condition:
      ws = self._reset_session_state_locked(ws=None, running=False)
    self._close_socket_quietly(ws)

  def send_message(self, msg: device_env_service_pb2.ClientMessage) -> None:
    """Sends a binary ClientMessage to the on-device server."""
    with self._state_condition:
      ws = self._ws
    if ws is None:
      raise RuntimeError('Not connected')
    with self._send_lock:
      try:
        ws.send_binary(msg.SerializeToString())
      except (websocket.WebSocketException, OSError) as e:
        raise RuntimeError(f'Failed to send WebSocket message: {e}') from e

  def invalidate_state(self) -> None:
    """Drops the cached state so the next read awaits a direct GetState reply."""
    with self._state_condition:
      self._state_epoch += 1
      self._active_waiters = 0
      self._get_state_in_flight_epoch = None
      self._latest_state = None
      self._fallback_stream_state = None
      self._latest_error = None
      self._awaiting_direct_state = True
      self._state_condition.notify_all()

  def _check_terminal_state_locked(
      self,
  ) -> device_env_service_pb2.DeviceState | None:
    """Checks connection status, errors, and cached state under _state_condition."""
    # NOMUTANTS(LCR): _ws and _running transition atomically in _reset_session_state_locked.
    if self._ws is None or not self._running:
      raise RuntimeError('Not connected')
    if self._latest_error is not None:
      raise RuntimeError(self._latest_error)
    return self._latest_state

  def _send_get_state_request(self, send_epoch: int) -> None:
    """Sends a GetStateRequest and clears in-flight state if sending aborts."""
    req = device_env_service_pb2.GetStateRequest()
    msg = device_env_service_pb2.ClientMessage(get_state=req)
    sent = False
    try:
      self.send_message(msg)
      sent = True
    finally:
      if not sent:
        with self._state_condition:
          if self._get_state_in_flight_epoch == send_epoch:
            self._get_state_in_flight_epoch = None
          self._state_condition.notify_all()

  def _wait_for_epoch_locked(
      self,
      wait_epoch: int,
      deadline: float,
      grace_deadline: float | None,
  ) -> tuple[float | None, bool]:
    """Waits under _state_condition for wait_epoch to resolve or time out."""
    while (
        self._latest_state is None
        and self._latest_error is None
        and self._running
        and self._ws is not None
        and self._state_epoch == wait_epoch
        and self._get_state_in_flight_epoch == wait_epoch
    ):
      now = time.monotonic()
      if (
          not self._seen_get_state_response
          and self._fallback_stream_state is not None
      ):
        if grace_deadline is None:
          grace_deadline = min(deadline, now + _LEGACY_APK_GRACE_S)
        if now >= grace_deadline:
          return grace_deadline, True
        wait_timeout = grace_deadline - now
      else:
        if now >= deadline:
          return grace_deadline, True
        wait_timeout = deadline - now
      if not self._state_condition.wait(timeout=wait_timeout):
        return grace_deadline, True
    return grace_deadline, False

  def _promote_fallback_state_locked(
      self,
  ) -> device_env_service_pb2.DeviceState | None:
    """Promotes buffered fallback stream state after terminal status checks."""
    if self._fallback_stream_state is None:
      return None
    if not self._seen_get_state_response:
      self._fallback_only_apk = True
    self._latest_state = self._fallback_stream_state
    self._fallback_stream_state = None
    self._get_state_in_flight_epoch = None
    # NOMUTANTS(SBR): Wakes concurrent waiters immediately when fallback state promotes.
    self._state_condition.notify_all()
    return self._latest_state

  def get_device_state(self) -> device_env_service_pb2.DeviceState:
    """Returns the latest raw device state received from the server."""
    deadline = time.monotonic() + _STATE_TIMEOUT_S
    grace_deadline: float | None = None
    registered_epoch: int | None = None

    try:
      while True:
        send_epoch: int | None = None
        with self._state_condition:
          state = self._check_terminal_state_locked()
          if state is not None:
            return state
          if time.monotonic() >= deadline:
            raise RuntimeError('Timed out waiting for initial device state')
          wait_epoch = self._state_epoch
          if registered_epoch != wait_epoch:
            self._active_waiters += 1
            registered_epoch = wait_epoch
          if self._get_state_in_flight_epoch != wait_epoch:
            self._get_state_in_flight_epoch = wait_epoch
            send_epoch = wait_epoch

        # Perform socket send outside _state_condition to avoid lock contention
        # or deadlock with _receive_loop and invalidate_state().
        if send_epoch is not None:
          self._send_get_state_request(send_epoch)

        with self._state_condition:
          state = self._check_terminal_state_locked()
          if state is not None:
            return state
          if self._state_epoch != wait_epoch:
            grace_deadline = None
            continue
          if self._get_state_in_flight_epoch != wait_epoch:
            continue

          grace_deadline, timed_out = self._wait_for_epoch_locked(
              wait_epoch, deadline, grace_deadline
          )
          if self._state_epoch != wait_epoch:
            grace_deadline = None
            continue
          state = self._check_terminal_state_locked()
          if state is not None:
            return state
          if not timed_out:
            continue
          fallback_state = self._promote_fallback_state_locked()
          if fallback_state is not None:
            return fallback_state
          raise RuntimeError('Timed out waiting for initial device state')
    finally:
      if registered_epoch is not None:
        with self._state_condition:
          if self._state_epoch == registered_epoch:
            self._active_waiters = max(0, self._active_waiters - 1)
            if self._active_waiters == 0:
              self._awaiting_direct_state = False
              if self._get_state_in_flight_epoch == registered_epoch:
                self._get_state_in_flight_epoch = None
