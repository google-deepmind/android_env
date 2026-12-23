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

"""Tests for device_connection, verifying pure WebSocket transport."""

import queue
import threading
from unittest import mock

from absl.testing import absltest
from android_env.components import config_classes
from android_env.components import device_connection
from android_env.proto import device_env_service_pb2
import websocket


class DeviceConnectionTest(absltest.TestCase):

  def setUp(self):
    super().setUp()
    self._mock_ws_create = mock.patch.object(
        websocket, 'create_connection', autospec=True
    ).start()
    self._mock_ws = self._mock_ws_create.return_value
    self._set_mock_state_response()

  def tearDown(self):
    mock.patch.stopall()
    super().tearDown()

  def _set_mock_state_response(self):
    msg = device_env_service_pb2.ServerMessage()
    sig = msg.state.signals.add()
    sig.type = device_env_service_pb2.DEVICE_SIGNAL_ACTIVE_PACKAGE
    sig.active_package = 'com.example.app'
    self._mock_ws.recv.return_value = msg.SerializeToString()

  def test_init_success(self):
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)

    self._mock_ws_create.assert_called_once_with('ws://localhost:8000')
    conn.close()

  def test_init_failure_raises_error(self):
    self._mock_ws_create.side_effect = websocket.WebSocketException(
        'WS Connection failed'
    )

    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    with self.assertRaises(RuntimeError) as context:
      device_connection.DeviceConnection(config=config)

    self.assertIn('Failed to connect to WebSocket', str(context.exception))

  def test_send_message(self):
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self._mock_ws.send_binary.reset_mock()

    msg = device_env_service_pb2.ClientMessage()
    msg.get_state.SetInParent()
    conn.send_message(msg)

    self._mock_ws.send_binary.assert_called_once_with(msg.SerializeToString())
    conn.close()

  def test_get_device_state(self):
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    state = conn.get_device_state()

    self.assertLen(state.signals, 1)
    self.assertEqual(
        state.signals[0].type,
        device_env_service_pb2.DEVICE_SIGNAL_ACTIVE_PACKAGE,
    )
    conn.close()

  def test_get_device_state_sends_request_when_state_is_none(self):
    self._mock_ws.recv.side_effect = websocket.WebSocketException('No state')

    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self._mock_ws.send_binary.reset_mock()

    def mock_send_binary(data):
      sent_msg = device_env_service_pb2.ClientMessage()
      sent_msg.ParseFromString(data)
      self.assertTrue(sent_msg.HasField('get_state'))
      state = device_env_service_pb2.DeviceState()
      sig = state.signals.add()
      sig.type = device_env_service_pb2.DEVICE_SIGNAL_ACTIVE_PACKAGE
      sig.active_package = 'com.test.app'
      conn._latest_state = state

    self._mock_ws.send_binary.side_effect = mock_send_binary

    state = conn.get_device_state()

    self.assertEqual(state.signals[0].active_package, 'com.test.app')
    self._mock_ws.send_binary.assert_called_once()
    conn.close()

  def test_invalidate_state_requests_fresh_state(self):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)

    initial_msg = device_env_service_pb2.ServerMessage()
    initial_msg.state.signals.add().active_package = 'com.stale.app'
    incoming.put(initial_msg.SerializeToString())
    self.assertEqual(
        conn.get_device_state().signals[0].active_package, 'com.stale.app'
    )
    self._mock_ws.send_binary.reset_mock()

    def mock_send_binary(data):
      sent_msg = device_env_service_pb2.ClientMessage()
      sent_msg.ParseFromString(data)
      self.assertTrue(sent_msg.HasField('get_state'))
      fresh_reply = device_env_service_pb2.ServerMessage()
      fresh_reply.state.signals.add().active_package = 'com.fresh.app'
      fresh_reply.is_get_state_response = True
      incoming.put(fresh_reply.SerializeToString())

    self._mock_ws.send_binary.side_effect = mock_send_binary

    conn.invalidate_state()
    state = conn.get_device_state()

    self.assertEqual(state.signals[0].active_package, 'com.fresh.app')
    self._mock_ws.send_binary.assert_called_once()
    incoming.put(websocket.WebSocketException('Done'))
    conn.close()

  def test_invalidate_state_skips_inflight_broadcast_until_get_state_reply(
      self,
  ):
    incoming = queue.Queue()
    recv_calls = 0
    awaiting_next_recv_after_stale = threading.Event()

    def mock_recv():
      nonlocal recv_calls
      recv_calls += 1
      # Once _receive_loop has processed initial_msg (call 1) and stale_broadcast
      # (call 2), call 3 signals that stale_broadcast did not satisfy the waiter.
      if recv_calls == 3:
        awaiting_next_recv_after_stale.set()
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming.put, websocket.WebSocketException('Done'))

    # Initial stream frame populates cached state before subscription change.
    initial_msg = device_env_service_pb2.ServerMessage()
    initial_msg.state.signals.add().active_package = 'com.pre_sub.app'
    incoming.put(initial_msg.SerializeToString())
    self.assertEqual(
        conn.get_device_state().signals[0].active_package, 'com.pre_sub.app'
    )

    self._mock_ws.send_binary.reset_mock()

    pusher_waited: list[bool] = []

    def push_direct_after_stale_processed():
      ok = awaiting_next_recv_after_stale.wait(timeout=2.0)
      pusher_waited.append(ok)
      if not ok:
        return
      direct_reply = device_env_service_pb2.ServerMessage()
      direct_reply.state.signals.add().active_package = 'com.post_sub.fresh'
      direct_reply.is_get_state_response = True
      incoming.put(direct_reply.SerializeToString())

    pusher = threading.Thread(
        target=push_direct_after_stale_processed, daemon=True
    )

    def mock_send_binary(data):
      sent_msg = device_env_service_pb2.ClientMessage()
      sent_msg.ParseFromString(data)
      # Simulate an already-in-flight 30 FPS broadcast frame arriving BEFORE the
      # server's direct GetStateRequest response.
      stale_broadcast = device_env_service_pb2.ServerMessage()
      stale_broadcast.state.signals.add().active_package = 'com.inflight.stale'
      stale_broadcast.is_get_state_response = False
      incoming.put(stale_broadcast.SerializeToString())
      pusher.start()

    self._mock_ws.send_binary.side_effect = mock_send_binary

    conn.invalidate_state()
    state = conn.get_device_state()
    pusher.join(timeout=2.0)

    self.assertFalse(pusher.is_alive())
    self.assertEqual(pusher_waited, [True])
    self.assertEqual(state.signals[0].active_package, 'com.post_sub.fresh')

  def test_get_device_state_raises_server_error(self):
    msg = device_env_service_pb2.ServerMessage()
    msg.error.message = 'Internal server error'
    self._mock_ws.recv.return_value = msg.SerializeToString()

    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)

    with self.assertRaisesRegex(
        RuntimeError, 'Server error: Internal server error'
    ):
      conn.get_device_state()

    conn.close()

  def test_get_device_state_raises_when_missing_state_or_error(self):
    msg = device_env_service_pb2.ServerMessage()
    self._mock_ws.recv.return_value = msg.SerializeToString()

    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)

    with self.assertRaisesRegex(RuntimeError, 'Server response missing state'):
      conn.get_device_state()

    conn.close()

  def test_get_device_state_timeout_clears_inflight_epoch_for_retry(self):
    incoming = queue.Queue()
    self._mock_ws.recv.side_effect = lambda: incoming.get(timeout=5.0)

    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)

    def mock_wait(*args, **kwargs):
      del args, kwargs
      return False

    conn.invalidate_state()
    with mock.patch.object(
        conn._state_condition, 'wait', side_effect=mock_wait
    ):
      with self.assertRaisesRegex(
          RuntimeError, 'Timed out waiting for initial device state'
      ):
        conn.get_device_state()
      self.assertFalse(conn._awaiting_direct_state)
      self.assertIsNone(conn._get_state_in_flight_epoch)

    # Verify a subsequent get_device_state() after timeout sends a fresh GetStateRequest.
    self._mock_ws.send_binary.reset_mock()

    def reply_on_send(data):
      sent_msg = device_env_service_pb2.ClientMessage()
      sent_msg.ParseFromString(data)
      if sent_msg.HasField('get_state'):
        resp = device_env_service_pb2.ServerMessage()
        resp.state.signals.add().active_package = 'com.retry.ok'
        resp.is_get_state_response = True
        incoming.put(resp.SerializeToString())

    self._mock_ws.send_binary.side_effect = reply_on_send
    state = conn.get_device_state()
    self.assertEqual(state.signals[0].active_package, 'com.retry.ok')
    self._mock_ws.send_binary.assert_called_once()
    incoming.put(websocket.WebSocketException('Done'))
    conn.close()

  def test_legacy_apk_without_direct_flag_switches_to_fast_fallback(self):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self._mock_ws.send_binary.reset_mock()

    conn.invalidate_state()
    legacy_msg_1 = device_env_service_pb2.ServerMessage()
    legacy_msg_1.state.signals.add().active_package = 'com.legacy.v1'
    incoming.put(legacy_msg_1.SerializeToString())

    fake_now = [100.0]
    orig_wait = conn._state_condition.wait

    def fake_wait(timeout=None):
      if conn._fallback_stream_state is None:
        return orig_wait(timeout=2.0)
      fake_now[0] += timeout or 0.0
      return True

    # Should promote after the ~1.5s grace window without blocking 5s.
    with (
        mock.patch.object(
            device_connection.time, 'monotonic', side_effect=lambda: fake_now[0]
        ),
        mock.patch.object(conn._state_condition, 'wait', side_effect=fake_wait),
    ):
      first_state = conn.get_device_state()
    self.assertEqual(first_state.signals[0].active_package, 'com.legacy.v1')
    self.assertTrue(conn._fallback_only_apk)

    # Subsequent invalidations wake immediately on incoming stream frames.
    conn.invalidate_state()
    legacy_msg_2 = device_env_service_pb2.ServerMessage()
    legacy_msg_2.state.signals.add().active_package = 'com.legacy.v2'
    incoming.put(legacy_msg_2.SerializeToString())
    second_state = conn.get_device_state()
    self.assertEqual(second_state.signals[0].active_package, 'com.legacy.v2')

    incoming.put(websocket.WebSocketException('Done'))
    conn.close()

  def test_close_wakes_blocked_get_device_state(self):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming.put, websocket.WebSocketException('Done'))
    get_state_sent = threading.Event()
    self._mock_ws.send_binary.side_effect = lambda _: get_state_sent.set()

    errors: list[Exception] = []

    def reader_caller():
      try:
        conn.get_device_state()
      except RuntimeError as exc:
        errors.append(exc)

    waiter_entered_wait = threading.Event()
    orig_wait = conn._state_condition.wait

    def spy_wait(timeout=None):
      if conn._active_waiters == 1:
        waiter_entered_wait.set()
      return orig_wait(timeout=timeout)

    with mock.patch.object(conn._state_condition, 'wait', side_effect=spy_wait):
      waiter = threading.Thread(target=reader_caller, daemon=True)
      waiter.start()
      self.assertTrue(get_state_sent.wait(timeout=2.0))
      self.assertTrue(waiter_entered_wait.wait(timeout=2.0))
      conn.close()
      waiter.join(timeout=2.0)
    self.assertFalse(waiter.is_alive())
    self.assertLen(errors, 1)
    self.assertIn('Not connected', str(errors[0]))

  def test_disconnect_during_get_device_state_wakes_caller(self):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming.put, websocket.WebSocketException('Done'))
    get_state_sent = threading.Event()
    self._mock_ws.send_binary.side_effect = lambda _: get_state_sent.set()

    errors: list[Exception] = []

    def reader_caller():
      try:
        conn.get_device_state()
      except RuntimeError as exc:
        errors.append(exc)

    waiter = threading.Thread(target=reader_caller, daemon=True)
    waiter.start()
    self.assertTrue(get_state_sent.wait(timeout=2.0))
    # Ensure waiter has entered _state_condition.wait() before dropping recv.
    with conn._state_condition:
      self.assertTrue(
          conn._state_condition.wait_for(
              lambda: conn._active_waiters == 1, timeout=2.0
          )
      )
    incoming.put(websocket.WebSocketException('dropped'))
    waiter.join(timeout=2.0)
    self.assertFalse(waiter.is_alive())
    self.assertLen(errors, 1)
    self.assertIn('WebSocket connection closed', str(errors[0]))

  def test_concurrent_invalidate_and_coalesced_get_device_state(self):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming.put, websocket.WebSocketException('Done'))
    self._mock_ws.send_binary.reset_mock()

    first_send_entered = threading.Event()
    allow_first_send = threading.Event()
    first_send_unblocked: list[bool] = []
    send_count = 0

    def mock_send_binary(data):
      nonlocal send_count
      del data
      send_count += 1
      if send_count == 1:
        first_send_entered.set()
        first_send_unblocked.append(allow_first_send.wait(timeout=2.0))
      else:
        reply = device_env_service_pb2.ServerMessage()
        reply.state.signals.add().active_package = 'com.epoch2.fresh'
        reply.is_get_state_response = True
        incoming.put(reply.SerializeToString())

    self._mock_ws.send_binary.side_effect = mock_send_binary

    results: list[str] = []

    def caller():
      results.append(conn.get_device_state().signals[0].active_package)

    t1 = threading.Thread(target=caller, daemon=True)
    t1.start()
    self.assertTrue(first_send_entered.wait(timeout=2.0))

    # Concurrent invalidate while t1 is outside _state_condition sending epoch 1
    # bumps epoch to 2 and clears in-flight state; two epoch-2 callers coalesce.
    conn.invalidate_state()
    allow_first_send.set()
    t2 = threading.Thread(target=caller, daemon=True)
    t2.start()
    t1.join(timeout=2.0)
    t2.join(timeout=2.0)

    self.assertFalse(t1.is_alive())
    self.assertFalse(t2.is_alive())
    self.assertEqual(first_send_unblocked, [True])
    self.assertEqual(results, ['com.epoch2.fresh', 'com.epoch2.fresh'])
    self.assertEqual(send_count, 2)

  def test_close_with_buffered_fallback_frame_raises_not_connected(self):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming.put, websocket.WebSocketException('Done'))
    conn.invalidate_state()

    stream_msg = device_env_service_pb2.ServerMessage()
    stream_msg.state.signals.add().active_package = 'com.stale.fallback'
    stream_msg.is_get_state_response = False
    incoming.put(stream_msg.SerializeToString())
    with conn._state_condition:
      self.assertTrue(
          conn._state_condition.wait_for(
              lambda: conn._fallback_stream_state is not None, timeout=2.0
          )
      )

    errors: list[RuntimeError] = []

    def reader_caller():
      try:
        conn.get_device_state()
      except RuntimeError as exc:
        errors.append(exc)

    waiter_entered_wait = threading.Event()
    orig_wait = conn._state_condition.wait

    def spy_wait(timeout=None):
      if conn._active_waiters == 1:
        waiter_entered_wait.set()
      return orig_wait(timeout=timeout)

    with mock.patch.object(conn._state_condition, 'wait', side_effect=spy_wait):
      waiter = threading.Thread(target=reader_caller, daemon=True)
      waiter.start()
      self.assertTrue(waiter_entered_wait.wait(timeout=2.0))
      conn.close()
      waiter.join(timeout=2.0)

    self.assertFalse(waiter.is_alive())
    self.assertLen(errors, 1)
    self.assertIn('Not connected', str(errors[0]))
    self.assertIsNone(conn._fallback_stream_state)
    self.assertFalse(conn._fallback_only_apk)

  def test_coalesced_waiter_re_elects_sender_when_leader_send_fails(self):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming.put, websocket.WebSocketException('Done'))
    self._mock_ws.send_binary.reset_mock()

    leader_in_send = threading.Event()
    release_leader_send = threading.Event()
    release_ok: list[bool] = []
    send_count = 0

    def mock_send_binary(data):
      nonlocal send_count
      del data
      send_count += 1
      if send_count == 1:
        leader_in_send.set()
        release_ok.append(release_leader_send.wait(timeout=2.0))
        raise websocket.WebSocketException('leader send failed')
      reply = device_env_service_pb2.ServerMessage()
      reply.state.signals.add().active_package = 'com.follower.recovered'
      reply.is_get_state_response = True
      incoming.put(reply.SerializeToString())

    self._mock_ws.send_binary.side_effect = mock_send_binary

    leader_errors: list[RuntimeError] = []
    follower_results: list[str] = []

    def leader_caller():
      try:
        conn.get_device_state()
      except RuntimeError as exc:
        leader_errors.append(exc)

    def follower_caller():
      follower_results.append(conn.get_device_state().signals[0].active_package)

    follower_entered_wait = threading.Event()
    orig_wait = conn._state_condition.wait

    def spy_wait(timeout=None):
      if conn._active_waiters == 2:
        follower_entered_wait.set()
      return orig_wait(timeout=timeout)

    with mock.patch.object(conn._state_condition, 'wait', side_effect=spy_wait):
      leader = threading.Thread(target=leader_caller, daemon=True)
      leader.start()
      self.assertTrue(leader_in_send.wait(timeout=2.0))

      follower = threading.Thread(target=follower_caller, daemon=True)
      follower.start()
      self.assertTrue(follower_entered_wait.wait(timeout=2.0))
      release_leader_send.set()

      leader.join(timeout=2.0)
      follower.join(timeout=2.0)

    self.assertFalse(leader.is_alive())
    self.assertFalse(follower.is_alive())
    self.assertEqual(release_ok, [True])
    self.assertLen(leader_errors, 1)
    self.assertIn('Failed to send WebSocket message', str(leader_errors[0]))
    self.assertEqual(follower_results, ['com.follower.recovered'])
    self.assertEqual(send_count, 2)

  def test_disconnect_during_send_message_wakes_caller(self):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming.put, websocket.WebSocketException('Done'))

    send_entered = threading.Event()
    release_send = threading.Event()
    release_ok: list[bool] = []

    def mock_send_binary(data):
      del data
      send_entered.set()
      release_ok.append(release_send.wait(timeout=2.0))

    self._mock_ws.send_binary.side_effect = mock_send_binary

    errors: list[RuntimeError] = []

    def caller():
      try:
        conn.get_device_state()
      except RuntimeError as exc:
        errors.append(exc)

    waiter = threading.Thread(target=caller, daemon=True)
    waiter.start()
    self.assertTrue(send_entered.wait(timeout=2.0))

    incoming.put(websocket.WebSocketException('dropped during send'))
    with conn._state_condition:
      self.assertTrue(
          conn._state_condition.wait_for(
              lambda: conn._latest_error is not None, timeout=2.0
          )
      )
    release_send.set()
    waiter.join(timeout=2.0)

    self.assertFalse(waiter.is_alive())
    self.assertEqual(release_ok, [True])
    self.assertLen(errors, 1)
    self.assertIn('WebSocket connection closed', str(errors[0]))

  def test_close_then_connect_resets_capabilities_and_ignores_stale_reader(
      self,
  ):
    incoming_1 = queue.Queue()
    incoming_2 = queue.Queue()

    ws1 = mock.MagicMock()
    ws2 = mock.MagicMock()

    def recv_from(q):
      item = q.get()
      if isinstance(item, Exception):
        raise item
      return item

    ws1.recv.side_effect = lambda: recv_from(incoming_1)
    ws2.recv.side_effect = lambda: recv_from(incoming_2)
    self._mock_ws_create.side_effect = [ws1, ws2]

    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming_1.put, websocket.WebSocketException('Done1'))
    self.addCleanup(incoming_2.put, websocket.WebSocketException('Done2'))

    direct_msg = device_env_service_pb2.ServerMessage()
    direct_msg.state.signals.add().active_package = 'com.session1.v1'
    direct_msg.is_get_state_response = True
    incoming_1.put(direct_msg.SerializeToString())
    self.assertEqual(
        conn.get_device_state().signals[0].active_package, 'com.session1.v1'
    )
    self.assertTrue(conn._seen_get_state_response)

    conn.close()
    conn.connect()
    self.assertFalse(conn._seen_get_state_response)
    self.assertFalse(conn._fallback_only_apk)

    # A delayed frame or error arriving on the old socket must not affect ws2.
    stale_err = device_env_service_pb2.ServerMessage()
    stale_err.error.message = 'stale ws1 error'
    incoming_1.put(stale_err.SerializeToString())
    incoming_1.put(websocket.WebSocketException('Done1'))

    fresh_msg = device_env_service_pb2.ServerMessage()
    fresh_msg.state.signals.add().active_package = 'com.session2.v1'
    fresh_msg.is_get_state_response = False
    incoming_2.put(fresh_msg.SerializeToString())
    self.assertEqual(
        conn.get_device_state().signals[0].active_package, 'com.session2.v1'
    )

  def test_transient_timeout_on_new_apk_keeps_direct_filtering(self):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self._mock_ws.send_binary.reset_mock()

    # Observe at least one direct get_state reply first.
    conn.invalidate_state()
    direct_msg = device_env_service_pb2.ServerMessage()
    direct_msg.state.signals.add().active_package = 'com.new.v1'
    direct_msg.is_get_state_response = True
    incoming.put(direct_msg.SerializeToString())
    self.assertEqual(
        conn.get_device_state().signals[0].active_package, 'com.new.v1'
    )
    self.assertTrue(conn._seen_get_state_response)

    # Simulate a transient timeout where only a stream frame arrived:
    # direct-reply filtering must remain enabled.
    conn.invalidate_state()
    stream_msg = device_env_service_pb2.ServerMessage()
    stream_msg.state.signals.add().active_package = 'com.new.stream_fallback'
    stream_msg.is_get_state_response = False
    incoming.put(stream_msg.SerializeToString())
    with conn._state_condition:
      self.assertTrue(
          conn._state_condition.wait_for(
              lambda: conn._fallback_stream_state is not None, timeout=2.0
          )
      )
    orig_wait = conn._state_condition.wait
    with mock.patch.object(
        conn._state_condition,
        'wait',
        side_effect=lambda timeout=None: orig_wait(timeout=0.05),
    ):
      fallback_state = conn.get_device_state()
    self.assertEqual(
        fallback_state.signals[0].active_package, 'com.new.stream_fallback'
    )
    self.assertFalse(conn._fallback_only_apk)

    incoming.put(websocket.WebSocketException('Done'))
    conn.close()

  def test_send_message_wraps_transport_errors_as_runtime_error(self):
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self._mock_ws.send_binary.side_effect = websocket.WebSocketException(
        'broken pipe'
    )
    with self.assertRaisesRegex(RuntimeError, 'Failed to send WebSocket'):
      conn.send_message(device_env_service_pb2.ClientMessage())
    conn.close()

  def test_not_connected_raises_error(self):
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    conn.close()
    self._mock_ws.close.assert_called_once()

    with mock.patch.object(
        device_connection.time,
        'monotonic',
        side_effect=[100.0, 110.0],
    ):
      with self.assertRaisesRegex(RuntimeError, 'Not connected'):
        conn.get_device_state()

    with self.assertRaisesRegex(RuntimeError, 'Not connected'):
      conn.send_message(device_env_service_pb2.ClientMessage())

  def test_reconnect_without_prior_close_closes_previous_socket(self):
    incoming_1 = queue.Queue()
    incoming_2 = queue.Queue()
    ws1 = mock.MagicMock()
    ws2 = mock.MagicMock()

    def recv_from(q):
      item = q.get()
      if isinstance(item, Exception):
        raise item
      return item

    ws1.recv.side_effect = lambda: recv_from(incoming_1)
    ws2.recv.side_effect = lambda: recv_from(incoming_2)
    ws1.close.side_effect = lambda: incoming_1.put(
        websocket.WebSocketException('closed')
    )
    self._mock_ws_create.side_effect = [ws1, ws2]

    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming_1.put, websocket.WebSocketException('Done1'))
    self.addCleanup(incoming_2.put, websocket.WebSocketException('Done2'))

    conn.connect()
    ws1.close.assert_called_once()
    msg2 = device_env_service_pb2.ServerMessage()
    msg2.state.signals.add().active_package = 'com.reconnected.app'
    incoming_2.put(msg2.SerializeToString())
    self.assertEqual(
        conn.get_device_state().signals[0].active_package,
        'com.reconnected.app',
    )

  def test_get_device_state_deadline_expired_in_wait_raises(self):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming.put, websocket.WebSocketException('Done'))

    conn.invalidate_state()
    msg_before_deadline = device_env_service_pb2.ServerMessage()
    msg_before_deadline.state.signals.add().active_package = (
        'com.before.deadline'
    )
    msg_before_deadline.is_get_state_response = True
    self._mock_ws.send_binary.side_effect = lambda _data: incoming.put(
        msg_before_deadline.SerializeToString()
    )
    with mock.patch.object(
        device_connection.time,
        'monotonic',
        side_effect=[100.0, 104.5, 104.5, 104.5],
    ):
      self.assertEqual(
          conn.get_device_state().signals[0].active_package,
          'com.before.deadline',
      )
    self._mock_ws.send_binary.side_effect = None
    self._mock_ws.send_binary.reset_mock()

    conn.invalidate_state()
    with (
        mock.patch.object(
            device_connection.time,
            'monotonic',
            side_effect=[100.0, 100.1, 105.5],
        ),
        mock.patch.object(
            conn._state_condition,
            'wait',
            side_effect=AssertionError('should not wait past deadline'),
        ),
    ):
      with self.assertRaisesRegex(
          RuntimeError, 'Timed out waiting for initial device state'
      ):
        conn.get_device_state()
    self._mock_ws.send_binary.assert_called_once()

    # Timeout cleanup must reset awaiting state so a later stream frame works.
    self._mock_ws.send_binary.reset_mock()
    stream_msg = device_env_service_pb2.ServerMessage()
    stream_msg.state.signals.add().active_package = 'com.after.timeout'
    stream_msg.is_get_state_response = False
    incoming.put(stream_msg.SerializeToString())
    with conn._state_condition:
      self.assertTrue(
          conn._state_condition.wait_for(
              lambda: conn._latest_state is not None, timeout=2.0
          )
      )
    self.assertEqual(
        conn.get_device_state().signals[0].active_package, 'com.after.timeout'
    )
    self._mock_ws.send_binary.assert_not_called()

  def test_get_device_state_retries_when_inflight_epoch_cleared_during_send(
      self,
  ):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming.put, websocket.WebSocketException('Done'))

    calls = [0]

    def mock_send_binary(unused_data):
      calls[0] += 1
      if calls[0] == 1:
        with conn._state_condition:
          conn._get_state_in_flight_epoch = None
        return
      msg = device_env_service_pb2.ServerMessage()
      msg.state.signals.add().active_package = 'com.retried.app'
      msg.is_get_state_response = True
      incoming.put(msg.SerializeToString())

    self._mock_ws.send_binary.side_effect = mock_send_binary

    state = conn.get_device_state()
    self.assertEqual(state.signals[0].active_package, 'com.retried.app')
    self.assertEqual(calls[0], 2)

  def test_error_then_stream_state_recovers_without_blocking(self):
    incoming = queue.Queue()

    def mock_recv():
      item = incoming.get()
      if isinstance(item, Exception):
        raise item
      return item

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming.put, websocket.WebSocketException('Done'))

    err_msg = device_env_service_pb2.ServerMessage()
    err_msg.error.message = 'transient backend error'
    incoming.put(err_msg.SerializeToString())
    with self.assertRaisesRegex(RuntimeError, 'transient backend error'):
      conn.get_device_state()

    self._mock_ws.send_binary.reset_mock()
    stream_msg = device_env_service_pb2.ServerMessage()
    stream_msg.state.signals.add().active_package = 'com.recovered.stream'
    stream_msg.is_get_state_response = False
    incoming.put(stream_msg.SerializeToString())
    with conn._state_condition:
      self.assertTrue(
          conn._state_condition.wait_for(
              lambda: conn._latest_state is not None, timeout=2.0
          )
      )
    self.assertEqual(
        conn.get_device_state().signals[0].active_package,
        'com.recovered.stream',
    )
    self._mock_ws.send_binary.assert_not_called()

    # An error arriving right after invalidate_state() (with no waiter) must
    # also clear _awaiting_direct_state so a subsequent stream frame delivers.
    conn.invalidate_state()
    incoming.put(err_msg.SerializeToString())
    with conn._state_condition:
      self.assertTrue(
          conn._state_condition.wait_for(
              lambda: conn._latest_error is not None, timeout=2.0
          )
      )
    recovered = device_env_service_pb2.ServerMessage()
    recovered.state.signals.add().active_package = (
        'com.recovered.after_invalidate'
    )
    recovered.is_get_state_response = False
    incoming.put(recovered.SerializeToString())
    with conn._state_condition:
      self.assertTrue(
          conn._state_condition.wait_for(
              lambda: conn._latest_state is not None, timeout=2.0
          )
      )
    self.assertEqual(
        conn.get_device_state().signals[0].active_package,
        'com.recovered.after_invalidate',
    )
    self._mock_ws.send_binary.assert_not_called()

  def test_receive_loop_stops_after_none_when_closed(self):
    recv_entered = threading.Event()
    allow_return = threading.Event()
    recv_count = [0]

    def mock_recv():
      recv_count[0] += 1
      recv_entered.set()
      allow_return.wait(timeout=2.0)
      return None

    self._mock_ws.recv.side_effect = mock_recv
    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.assertTrue(recv_entered.wait(timeout=2.0))
    reader_thread = conn._reader_thread
    self.assertIsNotNone(reader_thread)
    assert reader_thread is not None
    conn.close()
    allow_return.set()
    reader_thread.join(timeout=2.0)

    self.assertFalse(reader_thread.is_alive())
    self.assertEqual(recv_count[0], 1)

    # Line 122 guard: if _running flips False while _ws is still bound, a decoded
    # frame from recv() must break out before mutating _latest_state.
    stop_msg = device_env_service_pb2.ServerMessage()
    stop_msg.state.signals.add().active_package = 'com.after.stop_flag'
    stop_msg.is_get_state_response = True
    stopped_ws = mock.MagicMock()

    def recv_after_stop():
      with conn._state_condition:
        conn._running = False
      return stop_msg.SerializeToString()

    stopped_ws.recv.side_effect = recv_after_stop
    with conn._state_condition:
      conn._ws = stopped_ws
      conn._running = True
      conn._latest_state = None
      conn._latest_error = None
    conn._receive_loop(stopped_ws)
    with conn._state_condition:
      self.assertIsNone(conn._latest_state)
      conn._ws = None

  def test_connect_during_in_flight_send_preserves_new_session_waiter(self):
    incoming_1 = queue.Queue()
    incoming_2 = queue.Queue()
    ws1 = mock.MagicMock()
    ws2 = mock.MagicMock()

    def recv_from(q):
      item = q.get()
      if isinstance(item, Exception):
        raise item
      return item

    ws1.recv.side_effect = lambda: recv_from(incoming_1)
    ws2.recv.side_effect = lambda: recv_from(incoming_2)
    ws1.close.side_effect = lambda: incoming_1.put(
        websocket.WebSocketException('closed')
    )
    self._mock_ws_create.side_effect = [ws1, ws2]

    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming_1.put, websocket.WebSocketException('Done1'))
    self.addCleanup(incoming_2.put, websocket.WebSocketException('Done2'))

    ws1_send_entered = threading.Event()
    release_ws1_send = threading.Event()

    def ws1_send(unused_data):
      ws1_send_entered.set()
      release_ws1_send.wait(timeout=2.0)
      raise websocket.WebSocketException('stale ws1')

    ws1.send_binary.side_effect = ws1_send

    waiter1_errors: list[Exception] = []

    def run_waiter1():
      try:
        conn.get_device_state()
      except RuntimeError as exc:
        waiter1_errors.append(exc)

    waiter1 = threading.Thread(target=run_waiter1, daemon=True)
    waiter1.start()
    self.assertTrue(ws1_send_entered.wait(timeout=2.0))

    conn.connect()

    # Waiter 2 enters get_device_state on ws2 before waiter 1 exits finally.
    ws2_send_entered = threading.Event()
    release_ws2_send = threading.Event()

    def ws2_send(unused_data):
      ws2_send_entered.set()
      release_ws2_send.wait(timeout=2.0)

    ws2.send_binary.side_effect = ws2_send

    waiter2_results: list[str] = []

    def run_waiter2():
      waiter2_results.append(conn.get_device_state().signals[0].active_package)

    waiter2 = threading.Thread(target=run_waiter2, daemon=True)
    waiter2.start()
    self.assertTrue(ws2_send_entered.wait(timeout=2.0))

    # Releasing waiter 1 must not clobber waiter 2's active epoch or in-flight flag.
    release_ws1_send.set()
    waiter1.join(timeout=2.0)
    self.assertFalse(waiter1.is_alive())
    self.assertEqual(conn._active_waiters, 1)
    self.assertIsNotNone(conn._get_state_in_flight_epoch)

    release_ws2_send.set()
    msg2 = device_env_service_pb2.ServerMessage()
    msg2.state.signals.add().active_package = 'com.ws2.ok'
    msg2.is_get_state_response = True
    incoming_2.put(msg2.SerializeToString())
    waiter2.join(timeout=2.0)

    self.assertFalse(waiter2.is_alive())
    self.assertEqual(waiter2_results, ['com.ws2.ok'])

  def test_connect_clears_awaiting_direct_state_for_new_session(self):
    incoming_1 = queue.Queue()
    incoming_2 = queue.Queue()
    ws1 = mock.MagicMock()
    ws2 = mock.MagicMock()

    def recv_from(q):
      item = q.get()
      if isinstance(item, Exception):
        raise item
      return item

    ws1.recv.side_effect = lambda: recv_from(incoming_1)
    ws2.recv.side_effect = lambda: recv_from(incoming_2)
    ws1.close.side_effect = lambda: incoming_1.put(
        websocket.WebSocketException('closed')
    )
    self._mock_ws_create.side_effect = [ws1, ws2]

    config = config_classes.DeviceConnectionConfig(
        host='localhost', websocket_port=8000
    )
    conn = device_connection.DeviceConnection(config=config)
    self.addCleanup(conn.close)
    self.addCleanup(incoming_1.put, websocket.WebSocketException('Done1'))
    self.addCleanup(incoming_2.put, websocket.WebSocketException('Done2'))

    conn.invalidate_state()
    self.assertTrue(conn._awaiting_direct_state)

    conn.connect()
    self.assertFalse(conn._awaiting_direct_state)

    # Periodic stream broadcasts on the new session must deliver directly
    # without being buffered as fallback frames while awaiting a stale reply.
    stream_msg = device_env_service_pb2.ServerMessage()
    stream_msg.state.signals.add().active_package = 'com.stream.reconnect'
    incoming_2.put(stream_msg.SerializeToString())

    with conn._state_condition:
      self.assertTrue(
          conn._state_condition.wait_for(
              lambda: conn._latest_state is not None, timeout=2.0
          )
      )

    state = conn.get_device_state()
    self.assertEqual(state.signals[0].active_package, 'com.stream.reconnect')
    ws2.send_binary.assert_not_called()


if __name__ == '__main__':
  absltest.main()
