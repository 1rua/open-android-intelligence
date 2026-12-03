#!/usr/bin/env bash
set -euo pipefail

linter_python=.toolchains/code-quality/venv/bin/python
if [[ ! -x "$linter_python" ]]; then
  # 说明如何安装项目固定版本的检查工具。
  printf '缺少代码检查工具，请先执行 make quality-tools。\n' >&2
  exit 2
fi
exec "$linter_python" tools/code_quality.py "$@"
