#!/usr/bin/env bash
# WMS智能分析平台（jar 启动）。Windows 用同目录的 start-jar.bat。
set -e

cd "$(dirname "$0")"

echo
echo "  WMS智能分析平台（jar 启动）   http://localhost:8088"
echo "  按 Ctrl+C 停止服务。"
echo

if ! command -v java >/dev/null 2>&1; then
    echo "[错误] 没有找到 java 命令：请先安装 JDK 8 或以上，并把它加进 PATH。"
    exit 1
fi

# 优先用同目录下的 wms-analyzer.jar；没有就取同目录第一个 *.jar
APP_JAR=""
if [ -f "wms-analyzer.jar" ]; then
    APP_JAR="wms-analyzer.jar"
else
    for f in *.jar; do
        [ -f "$f" ] || continue
        APP_JAR="$f"
        break
    done
fi

if [ -z "$APP_JAR" ]; then
    echo "[错误] 本目录没有找到 jar 包，请把 wms-analyzer.jar 和本脚本放在同一个目录里。"
    exit 1
fi

echo "  jar  ：$(pwd)/$APP_JAR"
echo "  数据 ：$(pwd)/data  （H2 库 / 代码镜像 / 用户空间，删掉等于恢复出厂设置）"

# 便携内核：本目录有 harness/ 时（由 scripts/make-portable-harness.ps1 组装、
# mvn -Pportable 复制进来），把内核要用的 node 与 dsh 指到包内 —— 机器上就不用装 Node 了。
# 用户自己在命令行上指定了 app.dsh.* 就让他说话，别拿包内的去盖（不去依赖 Spring 对重复
# 命令行参数的取舍规则，行为是确定的）。
USER_KERNEL=0
case " $* " in
    *" --app.dsh."*) USER_KERNEL=1 ;;
esac

HARNESS_ARGS=()
HARNESS_NODE="$(pwd)/harness/node/node"
HARNESS_DSH="$(pwd)/harness/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js"
if [ "$USER_KERNEL" = "1" ]; then
    echo "  内核 ：按命令行上指定的 app.dsh.* 走，本包自带的 harness/ 不参与"
elif [ -x "$HARNESS_NODE" ] && [ -f "$HARNESS_DSH" ]; then
    HARNESS_ARGS=("--app.dsh.node-path=$HARNESS_NODE" "--app.dsh.entry=$HARNESS_DSH")
    echo "  内核 ：便携 Node + dsh（本包自带）"
else
    echo "  内核 ：未随包提供 —— 分析功能需要机器上已装 Node 24+ 和一份 dsh 包（见 README）"
fi
echo

# 需要调内存时先设环境变量，例如： export JAVA_OPTS=-Xmx2g
exec java $JAVA_OPTS -jar "$APP_JAR" "$@" "${HARNESS_ARGS[@]}"
