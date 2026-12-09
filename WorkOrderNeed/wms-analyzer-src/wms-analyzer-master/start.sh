#!/usr/bin/env bash
# WMS智能分析平台启动脚本：源码直接运行，不编译打包
set -euo pipefail

cd "$(dirname "$0")"

echo
echo "  WMS智能分析平台   http://localhost:8088"
echo "  源码直接运行，不编译打包；按 Ctrl+C 停止服务。"
echo

if ! command -v mvn >/dev/null 2>&1; then
    echo "[错误] 没有找到 mvn 命令：请先安装 Maven 3.6+ 并把它加进 PATH。" >&2
    exit 1
fi

exec mvn spring-boot:run
