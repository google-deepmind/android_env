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

"""Frame processing functions for AndroidEnv Playground."""

import io
import numpy as np
from PIL import Image


def process_frame(pixels: np.ndarray) -> bytes:
  """Encodes display-oriented RGB pixels to JPEG bytes."""
  img = Image.fromarray(pixels)
  output = io.BytesIO()
  img.save(output, format='JPEG')
  return output.getvalue()
