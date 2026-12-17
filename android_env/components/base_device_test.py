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

"""Unit tests for base_device.BaseDevice."""

from unittest import mock

from absl.testing import absltest
from android_env.components import base_device
from android_env.components import device_connection
from android_env.proto import device_env_service_pb2
import cv2
import numpy as np


class BaseDeviceTest(absltest.TestCase):

  def setUp(self):
    super().setUp()
    self._mock_conn = mock.create_autospec(
        device_connection.DeviceConnection, instance=True
    )
    self._mock_conn.get_device_state.return_value = (
        device_env_service_pb2.DeviceState()
    )

  def test_get_state_decodes_screenshot(self):
    img = np.zeros((10, 10, 3), dtype=np.uint8)
    img[2:4, 2:4] = [0, 255, 0]
    ok, encoded = cv2.imencode('.png', img)
    self.assertTrue(ok)

    state = device_env_service_pb2.DeviceState()
    sig = state.signals.add(
        type=device_env_service_pb2.DEVICE_SIGNAL_SCREENSHOT
    )
    sig.screenshot.encoded_bytes = encoded.tobytes()
    self._mock_conn.get_device_state.return_value = state

    dev_state = base_device.BaseDevice(self._mock_conn).get_state()
    decoded = dev_state.signals[0].screenshot.decoded
    pixels = np.frombuffer(decoded.raw_pixels, dtype=np.uint8).reshape(
        (decoded.height, decoded.width, 3)
    )
    np.testing.assert_array_equal(pixels, cv2.cvtColor(img, cv2.COLOR_BGR2RGB))

  def test_send_action_wraps_action_in_client_message(self):
    device = base_device.BaseDevice(self._mock_conn)
    action = device_env_service_pb2.Action(
        action_type=device_env_service_pb2.ACTION_TYPE_TOUCH_DOWN
    )
    device.send_action(action)

    self._mock_conn.send_message.assert_called_once()
    sent = self._mock_conn.send_message.call_args[0][0]
    self.assertEqual(sent.inject_action.action, action)

  def test_update_subscriptions_sends_active_signals(self):
    device = base_device.BaseDevice(self._mock_conn)
    signals = {device_env_service_pb2.DEVICE_SIGNAL_SCREENSHOT}
    device.update_subscriptions(signals)

    self._mock_conn.send_message.assert_called_once()
    sent = self._mock_conn.send_message.call_args[0][0]
    self.assertCountEqual(sent.update_subscriptions.active_signals, signals)

  def test_context_manager_runs_error_and_close_callbacks(self):
    on_close, on_error = mock.MagicMock(), mock.MagicMock()
    with self.assertRaises(RuntimeError):
      with base_device.BaseDevice(self._mock_conn, [on_close], [on_error]):
        raise RuntimeError('boom')

    on_error.assert_called_once()
    on_close.assert_called_once()
    self._mock_conn.close.assert_called_once()


if __name__ == '__main__':
  absltest.main()
