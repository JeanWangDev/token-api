#!/usr/bin/env bash
# ============================================================================
# token-api 启动脚本
#   ./start.sh h2        本地内存库（默认），零依赖
#   ./start.sh mysql     本地 MySQL
#   ./start.sh prod      生产（环境变量必须齐全）
#   SERVER_PORT=8081 ./start.sh h2     换端口
# 环境变量从同目录 token.local.env 读取（该文件不入库）
# ============================================================================
set -euo pipefail
cd "$(dirname "$0")"

PROFILE=""
EXTRA_ARGS=()
for arg in "$@"; do
  case "$arg" in
    h2|local)      PROFILE="h2" ;;
    mysql|dev)     PROFILE="mysql" ;;
    prod)          PROFILE="prod" ;;
    *)             EXTRA_ARGS+=("$arg") ;;
  esac
done
PROFILE="${PROFILE:-${SPRING_PROFILES_ACTIVE:-h2}}"
export SPRING_PROFILES_ACTIVE="$PROFILE"

if [ -f "./token.local.env" ]; then
  set -a
  # shellcheck disable=SC1091
  source "./token.local.env"
  set +a
  echo "已加载 ./token.local.env"
fi

# JDK 17（本机无 21，pom 目标为 17）
for candidate in "${JAVA_HOME:-}" /opt/homebrew/opt/openjdk@17 /usr/libexec/java_home; do
  if [ -n "$candidate" ] && [ -x "$candidate/bin/java" ]; then
    export JAVA_HOME="$candidate"
    break
  fi
done
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi

case "$PROFILE" in
  h2)
    DEFAULT_PORT=8080
    echo "环境: h2（内存库，重启即清空）"
    ;;
  mysql)
    DEFAULT_PORT=8080
    echo "环境: mysql"
    missing=()
    for v in TOKEN_DB_USER TOKEN_DB_PASSWORD; do
      [ -z "${!v:-}" ] && missing+=("$v")
    done
    if [ "${#missing[@]}" -gt 0 ]; then
      echo "错误: mysql 缺少环境变量: ${missing[*]}"
      echo "  cp token.local.env.example token.local.env  然后填写"
      exit 1
    fi
    echo "数据库: ${TOKEN_DB_HOST:-127.0.0.1}:${TOKEN_DB_PORT:-3306}/${TOKEN_DB_NAME:-token}"
    ;;
  prod)
    DEFAULT_PORT=8080
    echo "环境: prod"
    missing=()
    for v in TOKEN_DB_HOST TOKEN_DB_USER TOKEN_DB_PASSWORD TOKEN_JWT_SECRET TOKEN_CORS_ORIGINS; do
      [ -z "${!v:-}" ] && missing+=("$v")
    done
    if [ "${#missing[@]}" -gt 0 ]; then
      echo "错误: prod 缺少环境变量: ${missing[*]}"
      echo "本地开发请改用: ./start.sh h2"
      exit 1
    fi
    ;;
  *)
    echo "未知环境: $PROFILE，支持 h2 | mysql | prod"
    exit 1
    ;;
esac

PORT="${SERVER_PORT:-$DEFAULT_PORT}"
if lsof -nP -iTCP:"$PORT" -sTCP:LISTEN >/dev/null 2>&1; then
  echo "错误: 端口 $PORT 已被占用。"
  lsof -nP -iTCP:"$PORT" -sTCP:LISTEN || true
  echo "  1) 先用着旧实例   2) lsof -tiTCP:$PORT -sTCP:LISTEN | xargs kill   3) SERVER_PORT=8081 ./start.sh $PROFILE"
  exit 1
fi

# macOS 上 Clash 常劫持系统代理，后端连库必须直连
BOOT_JVM_ARGS="-Djava.net.useSystemProxies=false -DsocksProxyHost= -Dhttp.proxyHost= -Dhttps.proxyHost="

JAR="target/token-api-0.1.0-SNAPSHOT.jar"
if [ -f "$JAR" ] && [ "${TOKEN_RUN_MODE:-jar}" = "jar" ]; then
  echo "启动: java -jar $JAR --spring.profiles.active=$PROFILE --server.port=$PORT"
  exec java $BOOT_JVM_ARGS -jar "$JAR" \
    --spring.profiles.active="$PROFILE" --server.port="$PORT" "${EXTRA_ARGS[@]:-}"
fi

if [ -x "./mvnw" ]; then MVN=(./mvnw); else MVN=(mvn); fi
echo "启动: ${MVN[*]} spring-boot:run ($PROFILE:$PORT)"
exec "${MVN[@]}" spring-boot:run \
  -Dspring-boot.run.profiles="$PROFILE" \
  -Dspring-boot.run.jvmArguments="$BOOT_JVM_ARGS -Dserver.port=$PORT" \
  "${EXTRA_ARGS[@]:-}"
