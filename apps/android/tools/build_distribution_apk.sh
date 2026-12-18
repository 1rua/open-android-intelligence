#!/usr/bin/env bash
# 三条下载渠道共用同一个签名与体积检查入口，调用者仅在本步骤注入发行密钥。
set -euo pipefail
cd "$(dirname "$0")/.."
export LC_ALL=C.UTF-8
export OAI_BUNDLED_PLUGINS_DIR="$RUNNER_TEMP/signed-plugins"

variant=$1
case "$variant" in
  debug)
    task=:app:assembleFullDebug
    output="$RUNNER_TEMP/release-assets"
    ;;
  release)
    task=:app:assembleFullRelease
    output="$RUNNER_TEMP/stable-apk-inputs"
    test -n "$OAI_RELEASE_KEYSTORE_BASE64"
    ;;
  *)
    echo "未知 APK 构建类型 $variant" >&2
    exit 1
    ;;
esac

# 发行密钥可供预览和正式渠道共用，未配置密钥时仅调试包可回退至固定签名。
unset OAI_RELEASE_KEYSTORE
if [[ -n "$OAI_RELEASE_KEYSTORE_BASE64" ]]; then
  test -n "$OAI_RELEASE_STORE_PASSWORD"
  test -n "$OAI_RELEASE_KEY_ALIAS"
  test -n "$OAI_RELEASE_KEY_PASSWORD"
  umask 077
  mkdir -p ../../.worktrees/trash
  OAI_RELEASE_KEYSTORE=$(mktemp "$RUNNER_TEMP/oai-release.keystore.XXXXXXXX")
  export OAI_RELEASE_KEYSTORE
  trap 'mv "$OAI_RELEASE_KEYSTORE" ../../.worktrees/trash/' EXIT
  printf '%s' "$OAI_RELEASE_KEYSTORE_BASE64" | base64 --decode > "$OAI_RELEASE_KEYSTORE"
fi
unset OAI_RELEASE_KEYSTORE_BASE64

./gradlew "$task" -Poai.distributionApk=true -Poai.requireBundledPlugins=true --stacktrace
source_dir="app/build/outputs/apk/full/$variant"
apk="app-full-$variant.apk"
python3 tools/distribution_apk.py optimize \
  --variant "$variant" --plugins "$OAI_BUNDLED_PLUGINS_DIR" \
  --apk "$source_dir/$apk" --output "$output/$apk"
cp "$source_dir/output-metadata.json" "$output/"
