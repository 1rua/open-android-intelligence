#!/usr/bin/env bash
set -euo pipefail

# GitHub Runner 使用官方分发地址，沿用 Wrapper 锁定的 Gradle 版本。
sed -i 's#mirrors\.cloud\.tencent\.com/gradle/#services.gradle.org/distributions/#' gradle/wrapper/gradle-wrapper.properties
