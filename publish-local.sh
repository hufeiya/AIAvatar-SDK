#!/usr/bin/env bash
set -euo pipefail

# 将三个核心 SDK 模块发布到本机 Maven 仓库（~/.m2/repository），供下游应用
#（如 SoulLink）零网络、高频联调消费。不构建 :app / :xrapp。
sdk_dir=$(cd -- "$(dirname -- "$0")" && pwd)
cd "$sdk_dir"

./gradlew \
    :corelib:publishToMavenLocal \
    :avatar-ai-adapter:publishToMavenLocal \
    :avatar-orchestrator:publishToMavenLocal \
    "$@"

version=$(awk -F= '/^SDK_VERSION=/{print $2}' gradle.properties | tr -d '\r')
group=$(awk -F= '/^SDK_GROUP=/{print $2}' gradle.properties | tr -d '\r')
printf 'Published %s:{corelib,avatar-ai-adapter,avatar-orchestrator}:%s to ~/.m2/repository\n' \
    "$group" "$version"
