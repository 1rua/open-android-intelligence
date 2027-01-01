#!/usr/bin/env bash
set -euo pipefail

toolchains=${OAI_TOOLCHAINS_ROOT:-"$PWD/.toolchains"}
[[ "$toolchains" = /* ]] || toolchains="$PWD/$toolchains"
local_tools=$toolchains
# 关联工作树与模拟器验收共用工具目录和 Gradle 锁，显式指定的目录优先。
if [[ -z ${OAI_TOOLCHAINS_ROOT:-} && -f .git ]] && command -v python3 >/dev/null; then
  toolchains=$(python3 tools/e2e/core/project_paths.py)
fi

# 显式配置的相对路径以仓库根目录为基准，进入 Android 子目录后仍然有效。
for toolchain_var in JAVA_HOME ANDROID_HOME ANDROID_SDK_ROOT; do
  toolchain_value=${!toolchain_var:-}
  if [[ -n "$toolchain_value" && "$toolchain_value" != /* ]]; then
    export "$toolchain_var=$PWD/$toolchain_value"
  fi
done

# 仅复用已安装的环境，开发者显式选择的 JDK、SDK 和 Gradle 缓存优先。
if [[ -z ${JAVA_HOME:-} ]]; then
  for jdk in "$local_tools"/jdk-21-extract/* "$toolchains"/jdk-21-extract/*; do
    if [[ -x "$jdk/bin/javac" ]]; then
      export JAVA_HOME="$jdk"
      break
    fi
  done
fi
if [[ -z ${ANDROID_HOME:-} && -z ${ANDROID_SDK_ROOT:-} ]]; then
  for root in "$local_tools" "$toolchains"; do
    if [[ -d "$root/android-sdk" ]]; then
      export ANDROID_HOME="$root/android-sdk"
      break
    fi
  done
fi
if [[ -f .nvmrc && "$(uname -sm)" = "Linux x86_64" ]]; then
  for root in "$local_tools" "$toolchains"; do
    node_bin="$root/node-v$(<.nvmrc)-linux-x64/bin"
    if [[ -x "$node_bin/node" ]]; then
      export PATH="$node_bin:$PATH"
      break
    fi
  done
fi

show_development_status() {
  local hook branch commit changes java sdk
  branch=$(git branch --show-current)
  commit=$(git rev-parse --short HEAD)
  changes=$(git --no-optional-locks status --porcelain --no-renames --untracked-files=all -z | tr -cd '\000' | wc -c)
  hook=$(git rev-parse --git-path hooks/pre-commit)
  if [[ "$hook" -ef .githooks/pre-commit && -x "$hook" ]]; then
    hook=已启用
  elif [[ -f "$hook" && -x "$hook" ]]; then
    hook='自定义，需核对是否调用仓库检查'
  else
    hook='未启用仓库检查（make hooks）'
  fi
  java=$("${JAVA_HOME:+$JAVA_HOME/bin/}javac" -version 2>/dev/null || echo '缺少 JDK')
  sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
  if [[ -f apps/android/local.properties ]]; then sdk=本地配置
  elif [[ -d "$sdk" ]]; then sdk=目录存在
  else sdk=未发现; fi
  printf '%s %s | 变更 %d | 提交钩子 %s\n' "${branch:-HEAD}" "$commit" "$changes" "$hook"
  printf 'Node %s | %s | Android SDK %s\n' "$(node --version 2>/dev/null || echo '未发现')" "$java" "$sdk"
  show_agent_acceptance_status
}

check_agent_python_dependencies() {
  local python=python3 name minimum
  local -n unavailable="$1"
  if [[ -x .venv/remote-e2e/bin/python && -z ${VIRTUAL_ENV:-} ]]; then
    python=.venv/remote-e2e/bin/python
  fi
  if command -v "$python" >/dev/null; then
    # 最低版本沿用项目声明，核对时不加载用户安装的包。
    if ! minimum=$("$python" -I -S - 2>/dev/null <<'PY'
import re
import sys
import tomllib

with open("pyproject.toml", "rb") as settings:
    requirement = tomllib.load(settings)["project"]["requires-python"]
match = re.fullmatch(r"\s*>=\s*(\d+\.\d+(?:\.\d+)?)\s*", requirement)
if match is None:
    sys.exit(1)
minimum = tuple(map(int, match[1].split(".")))
if sys.version_info[:len(minimum)] < minimum:
    print(f">={match[1]}")
PY
    ); then
      unavailable+=("Python 版本（需满足 pyproject.toml）")
    elif [[ -n $minimum ]]; then
      unavailable+=("Python $minimum")
    fi
    for name in uiautomator2 PIL; do
      "$python" -c 'import importlib.util, sys; sys.exit(importlib.util.find_spec(sys.argv[1]) is None)' "$name" 2>/dev/null ||
        unavailable+=("${name/PIL/Pillow}")
    done
  else
    unavailable+=(python3)
  fi
}

show_agent_acceptance_status() {
  # 只看本机前置条件。不要连接设备、启动助手、读取凭据或输出实际配置值。
  local sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}} name
  local -a missing=()
  check_agent_python_dependencies missing
  # 设备驱动固定使用选定 SDK 内的 adb，不能让 PATH 中其他版本冒充。
  [[ -n $sdk && -f $sdk/platform-tools/adb && -x $sdk/platform-tools/adb ]] || missing+=(adb)
  command -v ffprobe >/dev/null || missing+=(ffprobe)
  for name in OAI_E2E_HOST_PLUGIN OAI_E2E_DSH_MANIFEST; do
    [[ -f ${!name:-} && -r ${!name:-} ]] || missing+=("$name")
  done
  if (( ${#missing[@]} )); then
    printf '真实会话验收 | 待准备 %s | 见 TEST_INFRA.md\n' "${missing[*]}"
  else
    printf '真实会话验收 | 本地依赖已找到，设备及服务未探测\n'
  fi
}

check_test_filters() {
  local argument tasks=0 filters=0
  while (( $# )); do
    argument=$1
    shift
    case "$argument" in
      --tests=*) filters=1 ;;
      --tests|--exclude-task|-x)
        if [[ $argument = --tests ]]; then filters=1; fi
        shift || break
        ;;
      test|*:test|test*UnitTest|*:test*UnitTest) tasks=$((tasks + 1)) ;;
    esac
  done
  if (( filters && tasks > 1 )); then
    printf '使用 --tests 时请分开运行各测试任务，避免误筛其他模块或变体。\n' >&2
    return 2
  fi
}

level=$1
shift
if [[ $level = status ]]; then
  show_development_status
  exit 0
fi
if [[ $level = gradle ]]; then
  check_test_filters "$@"
  cd apps/android
  if command -v flock >/dev/null; then
    mkdir -p "$toolchains"
    # 先尝试立即获取锁。仅在竞争时提示排队，其他加锁错误直接返回。
    exec {gradle_lock_fd}>>"$toolchains/android-gradle-validation.lock"
    flock -n "$gradle_lock_fd" || {
      lock_status=$?
      if (( lock_status != 1 )); then exit "$lock_status"; fi
      printf '共享 Gradle 锁正被占用，等待释放。\n' >&2
      flock "$gradle_lock_fd"
    }
    printf '已获得共享 Gradle 锁，开始运行 Android 任务。\n' >&2
    # 锁留在当前脚本中，防止 Gradle 的后台进程继承。
    ./gradlew "$@" {gradle_lock_fd}>&-
    exit
  fi
  exec ./gradlew "$@"
fi

python=python3
for root in "$local_tools" "$toolchains"; do
  candidate="$root/code-quality/venv/bin/python"
  if [[ -x "$candidate" ]] && "$candidate" -c 'import pytest, yaml' 2>/dev/null; then
    python=$candidate
    break
  fi
done
exec "$python" tools/smart-test.py --level "$level" "$@"
