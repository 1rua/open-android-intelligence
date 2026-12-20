#!/usr/bin/env bash
# 三条下载渠道共用同一个签名与体积检查入口，调用者仅在本步骤注入发行密钥。
set -euo pipefail
cd "$(dirname "$0")/.."
export LC_ALL=C.UTF-8

variant=${1:-}
case "$variant" in
  debug)
    task=:app:assembleFullDebug
    assets=release-assets
    ;;
  release)
    task=:app:assembleFullRelease
    assets=stable-apk-inputs
    : "${OAI_RELEASE_KEYSTORE_BASE64:?正式包需要发行密钥}"
    ;;
  *)
    echo "未知 APK 构建类型 $variant" >&2
    exit 1
    ;;
esac

# 本地调试没有 CI 目录，使用系统生成的私有目录，避免不同构建之间覆盖产物。
runner=${RUNNER_TEMP:-}
if [[ -z "$runner" ]]; then
  runner=$(mktemp -d -t oai-distribution.XXXXXXXX)
fi
runner=$(cd -P -- "$runner" && pwd -P)
output="$runner/$assets"

clear_temporary_store() {
  # 只清空本次创建的副本。沿用原文件描述符，路径被替换时也不会误写用户的文件。
  python3 -c 'import os; os.ftruncate(1, 0); os.fsync(1)' >&9
  exec 9>&-
}

# 发行密钥可供预览和正式渠道共用，未配置密钥时仅调试包可回退至固定签名。
unset OAI_RELEASE_KEYSTORE
if [[ -n "${OAI_RELEASE_KEYSTORE_BASE64:-}" ]]; then
  : "${OAI_RELEASE_STORE_PASSWORD:?缺少密钥库口令}"
  : "${OAI_RELEASE_KEY_ALIAS:?缺少签名别名}"
  : "${OAI_RELEASE_KEY_PASSWORD:?缺少签名口令}"
  root=$(cd ../.. && pwd -P)
  if [[ "$runner" == "$root" || "$runner" == "$root/"* ]]; then
    echo "临时签名目录必须位于仓库之外" >&2
    exit 1
  fi
  umask 077
  store_dir=$(mktemp -d "$runner/oai-release.XXXXXXXX")
  export OAI_RELEASE_KEYSTORE="$store_dir/release.keystore"
  set -C
  exec 9> "$OAI_RELEASE_KEYSTORE"
  set +C
  trap clear_temporary_store EXIT
  trap 'exit 129' HUP
  trap 'exit 130' INT
  trap 'exit 143' TERM
  printf '%s' "$OAI_RELEASE_KEYSTORE_BASE64" | base64 --decode >&9
fi
unset OAI_RELEASE_KEYSTORE_BASE64

./gradlew "$task" -Poai.distributionApk=true --stacktrace 9>&-
source_dir="app/build/outputs/apk/full/$variant"
apk="app-full-$variant.apk"
python3 tools/distribution_apk.py optimize \
  --variant "$variant" \
  --apk "$source_dir/$apk" --output "$output/$apk" 9>&-
cp "$source_dir/output-metadata.json" "$output/"
