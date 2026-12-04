#!/usr/bin/env bash
set -euo pipefail

python=.toolchains/code-quality/venv/bin/python
if [[ ! -x "$python" ]] || ! "$python" -c 'import pytest, yaml' 2>/dev/null; then
  python=python3
fi
level=$1
shift
exec "$python" tools/smart-test.py --level "$level" "$@"
