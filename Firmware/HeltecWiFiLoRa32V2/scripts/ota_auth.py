# MIT License
# Copyright 2026 Daniel Winks

Import("env")

import json
import pathlib
import re


config_path = pathlib.Path(env["PROJECT_DIR"]) / "include" / "credentials.h"
if not config_path.exists():
    raise RuntimeError("OTA upload requires include/credentials.h")

config_text = config_path.read_text()
match = re.search(r'^\s*#define\s+OTA_PASSWORD\s+("(?:\\.|[^"\\])*")\s*$',
                  config_text, re.MULTILINE)
if not match:
    raise RuntimeError("OTA upload requires OTA_PASSWORD in include/credentials.h")

password = json.loads(match.group(1))
if not password:
    raise RuntimeError("OTA upload password must not be empty")

# The ArduinoOTA endpoint validates this same local-only password.
env.Append(UPLOADERFLAGS=["--auth", password])
