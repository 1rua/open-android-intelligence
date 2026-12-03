#!/usr/bin/env bash
set -euo pipefail

cache=.toolchains/code-quality
python3 -m venv "$cache/venv"
python="$cache/venv/bin/python"
export PIP_CACHE_DIR="$cache/pip-cache"
"$python" -m pip install --disable-pip-version-check -r tools/quality/requirements.txt
if [[ "${1:-}" == --with-tests ]]; then
  # 测试依赖沿用 pyproject.toml 声明，在同一个本地环境中安装。
  test_packages=$("$python" -c 'import tomllib; print(*tomllib.load(open("pyproject.toml", "rb"))["project"]["optional-dependencies"]["dev"], sep="\n")')
  mapfile -t test_dependencies <<< "$test_packages"
  "$python" -m pip install --disable-pip-version-check "${test_dependencies[@]}"
fi

install_jar() {
  local name=$1 digest=$2 url=$3
  local artifact="$cache/$name.jar" download
  if [[ -f "$artifact" ]] && printf '%s  %s\n' "$digest" "$artifact" | sha256sum --status --check; then
    return
  fi
  download=$(mktemp "$cache/$name.XXXXXX")
  curl --fail --silent --show-error --location --retry 2 --output "$download" "$url"
  printf '%s  %s\n' "$digest" "$download" | sha256sum --check
  mv "$download" "$artifact"
}

install_jar detekt-1.23.8 3afe89a11120303c73c9bdda3d8fe558dd9070a6937d27819ddc04b275381245 \
  https://repo.maven.apache.org/maven2/io/gitlab/arturbosch/detekt/detekt-cli/1.23.8/detekt-cli-1.23.8-all.jar
install_jar checkstyle-10.26.1 e41c24433723ba310a30e41da4f449c105ad47cab2ae9e6be5e06606a647dbca \
  https://github.com/checkstyle/checkstyle/releases/download/checkstyle-10.26.1/checkstyle-10.26.1-all.jar
