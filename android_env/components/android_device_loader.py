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

"""Loader function for creating an AndroidDevice instance."""

from collections.abc import Callable
import os
import time
from typing import Any, Final

from absl import logging
from android_env.components import adb_call_parser
from android_env.components import adb_controller
from android_env.components import android_device
from android_env.components import config_classes
from android_env.components import device_connection
from android_env.components import emulator_launcher
from android_env.components import errors
from android_env.components import setup_step_interpreter
from android_env.components import tcp_ports
from android_env.proto import adb_pb2
from android_env.proto import task_pb2
from google.protobuf import text_format
import portpicker

_MAX_TCP_PORT: Final[int] = 65535


def _prepare_emulator_configs(
    config: config_classes.AndroidDeviceConfig,
) -> None:
  """Initializes and expands user paths on emulator and ADB configs."""
  assert config.emulator_launcher is not None
  if config.adb_controller is None:
    config.adb_controller = config_classes.AdbControllerConfig()
  if config.adb_path != 'adb':
    config.adb_controller.adb_path = config.adb_path

  launcher_config = config.emulator_launcher
  launcher_config.android_avd_home = os.path.expanduser(
      launcher_config.android_avd_home
  )
  launcher_config.android_sdk_root = os.path.expanduser(
      launcher_config.android_sdk_root
  )
  launcher_config.emulator_path = os.path.expanduser(
      launcher_config.emulator_path
  )
  config.adb_controller.adb_path = os.path.expanduser(
      config.adb_controller.adb_path
  )


def _resolve_adb_config(
    config: config_classes.AndroidDeviceConfig,
) -> config_classes.AdbControllerConfig:
  """Normalizes and returns the AdbControllerConfig for `config`."""
  if config.adb_controller is None:
    return config_classes.AdbControllerConfig(
        adb_path=config.adb_path,
        device_name=config.serial,
    )
  if config.adb_path != 'adb':
    config.adb_controller.adb_path = config.adb_path
  config.adb_controller.adb_path = os.path.expanduser(
      config.adb_controller.adb_path
  )
  if not config.adb_controller.device_name and config.serial:
    config.adb_controller.device_name = config.serial
  return config.adb_controller


def load_android_device(
    config: config_classes.AndroidDeviceConfig,
) -> android_device.AndroidDevice:
  """Loads an AndroidDevice handle configured according to `config`."""
  on_close_callbacks = []
  on_error_callbacks = []
  config.adb_path = os.path.expanduser(config.adb_path)
  if config.server_apk_path:
    config.server_apk_path = os.path.expanduser(config.server_apk_path)

  if config.emulator_launcher is not None:
    _prepare_emulator_configs(config)
    assert config.adb_controller is not None
    launcher_config = config.emulator_launcher
    tcp_ports.pick_emulator_ports(launcher_config)

    if not config.adb_controller.device_name:
      config.adb_controller.device_name = 'emulator-%d' % (
          launcher_config.adb_port - 1
      )

    launcher = emulator_launcher.EmulatorLauncher(
        config=config.emulator_launcher,
        adb_controller_config=config.adb_controller,
    )
    serial = config.adb_controller.device_name
    adb = adb_controller.AdbController(config.adb_controller)
    adb.init_server()

    launcher.launch_emulator_process()
    try:
      _wait_for_boot(adb)
    except (errors.AdbControllerError, RuntimeError):
      logging.exception('Failed to boot emulator (or aborted).')
      launcher.close()
      raise

    on_close_callbacks.append(launcher.close)

    def dump_logcat_cb(exc_type: Any, exc_value: Any, traceback: Any) -> None:
      del exc_type, exc_value, traceback
      logging.error(
          'Error occurred, dumping logcat to /tmp/androidenv_logcat.txt'
      )
      try:
        logcat = adb.execute_command(['logcat', '-d', '-t', '50000'])
        with open('/tmp/androidenv_logcat.txt', 'wb') as f:
          f.write(logcat)
      except (errors.AdbControllerError, OSError):
        logging.exception('Failed to dump logcat.')

    on_error_callbacks.append(dump_logcat_cb)

    local_port = portpicker.pick_unused_port()
    config.adb_path = config.adb_controller.adb_path
    config.serial = serial
    config.device_connection.websocket_port = local_port
    config.auto_setup = True

  try:
    adb_config = _resolve_adb_config(config)
    adb = adb_controller.AdbController(adb_config)

    parser = adb_call_parser.AdbCallParser(adb)
    if config.auto_setup and config.device_connection.host in (
        'localhost',
        '127.0.0.1',
    ):
      _prep_device(config, parser, on_close_callbacks)
    elif config.device_connection.websocket_port == 0:
      raise ValueError(
          'websocket_port=0 requires auto_setup=True with host'
          " 'localhost' or '127.0.0.1'."
      )

    conn = _connect_to_device(config, adb)
    return android_device.AndroidDevice(
        connection=conn,
        adb_call_parser=parser,
        on_close_callbacks=on_close_callbacks,
        on_error_callbacks=on_error_callbacks,
    )
  except (errors.AdbControllerError, RuntimeError, OSError, ValueError):
    logging.exception('Failed to load android device.')
    for cb in on_close_callbacks:
      cb()
    raise


def _wait_for_boot(
    adb: adb_controller.AdbController, timeout_sec: float = 300.0
) -> None:
  """Waits for the emulator device to finish booting."""
  deadline = time.time() + timeout_sec
  while time.time() < deadline:
    try:
      output = adb.execute_command(['shell', 'getprop', 'sys.boot_completed'])
      if output.strip() == b'1':
        return
    except errors.AdbControllerError:
      pass
    time.sleep(1.0)
  raise RuntimeError('Timed out waiting for emulator boot.')


def _get_core_apk_from_runfiles() -> str:
  """Returns the path to the bundled `android_env_server.apk`, if available."""

  apk_relpath = os.path.join(
      'apps',
      'java',
      'com',
      'google',
      'androidenv',
      'core',
      'android_env_server.apk',
  )
  candidates = [
      os.path.normpath(
          os.path.join(
              os.path.dirname(os.path.abspath(__file__)), '..', apk_relpath
          )
      )
  ]
  runfiles_dir = os.environ.get('RUNFILES_DIR')
  if runfiles_dir:
    candidates.append(
        os.path.join(runfiles_dir, '_main', 'android_env', apk_relpath)
    )
    candidates.append(os.path.join(runfiles_dir, 'android_env', apk_relpath))

  for candidate in candidates:
    if os.path.exists(candidate):
      return candidate
  return ''


def _resolve_server_apk_path(
    config: config_classes.AndroidDeviceConfig,
) -> str:
  """Resolves the path to `android_env_server.apk`."""
  if config.server_apk_path:
    apk_path = os.path.expanduser(config.server_apk_path)
    if not os.path.exists(apk_path):
      raise FileNotFoundError(
          f'Configured server_apk_path does not exist: {apk_path}'
      )
    return apk_path
  return _get_core_apk_from_runfiles()


def _get_prep_steps_path() -> str:
  """Returns the path to the default `device_prep_steps.textproto`."""
  return os.path.join(
      os.path.dirname(os.path.abspath(__file__)), 'device_prep_steps.textproto'
  )


def _prep_device(
    config: config_classes.AndroidDeviceConfig,
    parser: adb_call_parser.AdbCallParser,
    on_close_callbacks: list[Callable[[], None]],
) -> None:
  """Executes default setup steps on the device."""
  textproto_path = _get_prep_steps_path()
  with open(textproto_path, 'r') as f:
    text_content = f.read()

  task = task_pb2.Task()
  text_format.Parse(text_content, task)
  steps = list(task.setup_steps)

  apk_path = _resolve_server_apk_path(config)
  if apk_path:
    steps.insert(
        1,
        task_pb2.SetupStep(
            adb_request=adb_pb2.AdbRequest(
                install_apk=adb_pb2.AdbRequest.InstallApk(
                    filesystem=adb_pb2.AdbRequest.InstallApk.Filesystem(
                        path=apk_path
                    )
                )
            )
        ),
    )

  local_port = config.device_connection.websocket_port
  if not 0 <= local_port <= _MAX_TCP_PORT:
    raise ValueError(
        f'websocket_port must be in [0, {_MAX_TCP_PORT}]. Got: {local_port}.'
    )
  dynamic_port = local_port == 0
  if dynamic_port:
    local_port = portpicker.pick_unused_port()
  forward_ws_step = task_pb2.SetupStep(
      adb_request=adb_pb2.AdbRequest(
          port_forward=adb_pb2.AdbRequest.PortForwardRequest(
              local_port=local_port, remote_port=8000
          )
      )
  )
  steps.append(forward_ws_step)

  interpreter = setup_step_interpreter.SetupStepInterpreter(parser)
  interpreter.interpret(steps)

  if dynamic_port:
    config.device_connection.websocket_port = local_port
    removed = False

    def _remove_port_forward() -> None:
      nonlocal removed
      if removed:
        return
      removed = True
      if config.device_connection.websocket_port == local_port:
        config.device_connection.websocket_port = 0
      try:
        response = parser.parse(
            adb_pb2.AdbRequest(
                port_forward=adb_pb2.AdbRequest.PortForwardRequest(
                    local_port=-local_port
                )
            )
        )
      except (errors.AdbControllerError, OSError):
        logging.exception('Failed to remove ADB forward tcp:%d.', local_port)
      else:
        if response.status != adb_pb2.AdbResponse.Status.OK:
          logging.warning(
              'Failed to remove ADB forward tcp:%d (status=%s): %s',
              local_port,
              response.status,
              response.error_message,
          )

    on_close_callbacks.append(_remove_port_forward)


def _connect_to_device(
    config: config_classes.AndroidDeviceConfig,
    adb: adb_controller.AdbController,
    max_retries: int = 3,
    retry_timeout_sec: float = 5.0,
    poll_interval_sec: float = 0.5,
) -> device_connection.DeviceConnection:
  """Establishes WebSocket connection to device with retries."""
  for attempt in range(max_retries):
    try:
      deadline = time.time() + retry_timeout_sec
      while True:
        try:
          return device_connection.DeviceConnection(config.device_connection)
        except (errors.AdbControllerError, RuntimeError, OSError):
          if time.time() >= deadline:
            raise
          time.sleep(poll_interval_sec)
    except (errors.AdbControllerError, RuntimeError, OSError) as e:
      logging.warning(
          'Attempt %d/%d failed to connect: %s', attempt + 1, max_retries, e
      )
      if attempt == max_retries - 1:
        raise
      if config.auto_setup and config.device_connection.host in (
          'localhost',
          '127.0.0.1',
      ):
        try:
          adb.execute_command([
              'shell',
              'am',
              'start',
              '-W',
              '-n',
              'com.google.androidenv.core/.MainActivity',
              '--es',
              'COMMAND',
              'START_SERVER',
          ])
        except errors.AdbControllerError:
          pass
  raise RuntimeError('Failed to connect to on-device server.')
