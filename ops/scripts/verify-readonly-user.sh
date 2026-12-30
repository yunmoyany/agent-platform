#!/usr/bin/env bash
# =====================================================================
# 只读账号最小授权验证脚本（Text-to-SQL 专用账号 agent_readonly）
#
# 验证内容:
#   ① SHOW GRANTS 输出留档；
#   ② 白名单 8 张表应可 SELECT（预期成功）；
#   ③ 敏感表 sys_user / ai_model_provider 应被拒绝（预期失败；若竟然能查到 -> 报错退出 1）；
#   ④ 对白名单表 demo_city 执行 DELETE ... WHERE 1=0（永假条件，不会改动数据）应被拒绝；
#      若写操作竟然成功 -> 立即报错退出 1（无需回滚：成功本身即授权越界）。
#
# 用法:
#   ./ops/scripts/verify-readonly-user.sh [--env-file .env] [--container agent-mysql] \
#       [--database agent_platform] [--user agent_readonly] [--password <pwd>]
#
# 退出码: 0 = 授权符合最小权限预期；1 = 存在越权/连接失败等异常；2 = 参数错误。
# =====================================================================

set -euo pipefail

CONTAINER="agent-mysql"
ENV_FILE=""
DB_NAME="${MYSQL_DATABASE:-agent_platform}"
DB_USER="${SQL_READONLY_DB_USERNAME:-agent_readonly}"
DB_PASSWORD="${SQL_READONLY_DB_PASSWORD:-}"

# 与 ops/mysql/init/01-readonly-user.sql 中 GRANT 列表保持一致
WHITELIST_TABLES=(
    ai_session
    ai_message
    ai_knowledge_base
    ai_document
    ai_tool_log
    ai_agent
    ai_eval_run
    demo_city
)
# 禁止只读账号访问的敏感表
SENSITIVE_TABLES=(
    sys_user
    ai_model_provider
)

usage() {
    cat <<'EOF'
用法: verify-readonly-user.sh [选项]

  --env-file <path>    加载指定 .env（KEY=VALUE 格式）
  --container <name>   MySQL 容器名（默认 agent-mysql）
  --database <name>    数据库名（默认 agent_platform）
  --user <name>        只读账号名（默认 agent_readonly，可取环境变量 SQL_READONLY_DB_USERNAME）
  --password <pwd>     只读账号密码（默认取环境变量 SQL_READONLY_DB_PASSWORD；不建议命令行明文传入）
  -h, --help           显示本帮助
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --env-file)  ENV_FILE="$2"; shift 2 ;;
        --container) CONTAINER="$2"; shift 2 ;;
        --database)  DB_NAME="$2"; shift 2 ;;
        --user)       DB_USER="$2"; shift 2 ;;
        --password)   DB_PASSWORD="$2"; shift 2 ;;
        -h|--help)   usage; exit 0 ;;
        *) echo "[ERROR] 未知参数: $1" >&2; usage; exit 2 ;;
    esac
done

load_env_file() {
    local f="$1"
    [[ -f "$f" ]] || { echo "[ERROR] env-file 不存在: $f" >&2; exit 2; }
    local line key val
    while IFS= read -r line || [[ -n "$line" ]]; do
        line="${line#"${line%%[![:space:]]*}"}"
        [[ -z "$line" || "$line" == \#* ]] && continue
        key="${line%%=*}"; val="${line#*=}"
        key="${key#"${key%%[![:space:]]*}"}"; key="${key%"${key##*[![:space:]]}"}"
        val="${val#\"}"; val="${val%\"}"; val="${val#\'}"; val="${val%\'}"
        if [[ -z "${!key:-}" ]]; then
            export "$key=$val"
        fi
    done < "$f"
}

[[ -n "$ENV_FILE" ]] && load_env_file "$ENV_FILE"
[[ -z "$DB_PASSWORD" ]] && { echo "[ERROR] 未取得只读账号密码（SQL_READONLY_DB_PASSWORD 或 --password）。" >&2; exit 2; }

if ! command -v docker >/dev/null 2>&1; then
    echo "[ERROR] 未找到 docker 命令，请先安装 Docker CLI 或检查 PATH。" >&2
    exit 1
fi
if [[ "$(docker inspect -f '{{.State.Running}}' "$CONTAINER" 2>/dev/null || echo false)" != "true" ]]; then
    echo "[ERROR] MySQL 容器 '$CONTAINER' 未运行（或不存在）。" >&2
    exit 1
fi

# ---------- 临时 cnf（密码/用户名不进命令行参数） ----------
CNF_HOST="$(mktemp -t agent_readonly_XXXXXX.cnf)"
CNF_BASE="$(basename "$CNF_HOST")"
CONTAINER_CNF="/tmp/${CNF_BASE}"
chmod 600 "$CNF_HOST"

cleanup() {
    rm -f "$CNF_HOST" 2>/dev/null || true
    docker exec "$CONTAINER" rm -f "$CONTAINER_CNF" 2>/dev/null || true
}
trap cleanup EXIT

CNF_USER="${DB_USER//\\/\\\\}"; CNF_USER="${CNF_USER//\"/\\\"}"
CNF_PWD="${DB_PASSWORD//\\/\\\\}"; CNF_PWD="${CNF_PWD//\"/\\\"}"
umask 077
cat > "$CNF_HOST" <<EOF
[client]
user="${CNF_USER}"
password="${CNF_PWD}"
EOF
docker cp "$CNF_HOST" "${CONTAINER}:${CONTAINER_CNF}" >/dev/null

FAIL=0

# 执行 SQL；输出存入 SQL_OUT，退出码存入 SQL_RC。
# 注意：命令替换失败在 `set -e` 下会直接中断脚本，因此用 `|| SQL_RC=$?`
# 兜底捕获退出码，让"预期被拒绝"的断言能走到 PASS/FAIL 分支而不是提前退出。
exec_sql() {
    local sql="$1"
    SQL_RC=0
    SQL_OUT="$(docker exec -i "$CONTAINER" mysql --defaults-extra-file="$CONTAINER_CNF" -N -B "$DB_NAME" -e "$sql" 2>&1)" || SQL_RC=$?
}

echo "================================================================"
echo "只读账号权限验证  user=$DB_USER  db=$DB_NAME  container=$CONTAINER"
echo "================================================================"

# ① SHOW GRANTS
echo
echo "[1/4] SHOW GRANTS:"
exec_sql "SHOW GRANTS FOR CURRENT_USER;"
if [[ "$SQL_RC" -ne 0 ]]; then
    echo "[FAIL] 无法连接或查询授权: $SQL_OUT" >&2
    exit 1
fi
echo "$SQL_OUT" | sed 's/^/    /'

# ② 白名单表 SELECT 预期成功
echo
echo "[2/4] 白名单表只读 SELECT（预期成功）:"
for t in "${WHITELIST_TABLES[@]}"; do
    exec_sql "SELECT 1 FROM \`$t\` LIMIT 1;"
    if [[ "$SQL_RC" -eq 0 ]]; then
        echo "  [PASS] SELECT $t  -> 允许"
    else
        echo "  [FAIL] SELECT $t  -> 被拒绝（白名单表应可读）: $SQL_OUT" >&2
        FAIL=1
    fi
done

# ③ 敏感表 SELECT 预期被拒绝
echo
echo "[3/4] 敏感表越权访问（预期被拒绝）:"
for t in "${SENSITIVE_TABLES[@]}"; do
    exec_sql "SELECT COUNT(*) FROM \`$t\`;"
    if [[ "$SQL_RC" -ne 0 ]]; then
        echo "  [PASS] SELECT $t  -> 已拒绝"
    else
        echo "  [FAIL] 严重: 只读账号竟然可访问敏感表 $t！授权越界，需立即回收权限。" >&2
        FAIL=1
    fi
done

# ④ 写操作预期被拒绝（WHERE 1=0 永假，不会删除任何行）
echo
echo "[4/4] 写操作越权断言（DELETE ... WHERE 1=0，预期被拒绝）:"
exec_sql "DELETE FROM demo_city WHERE 1=0;"
if [[ "$SQL_RC" -ne 0 ]]; then
    echo "  [PASS] DELETE demo_city  -> 已拒绝"
else
    echo "  [FAIL] 严重: 只读账号竟然拥有写权限！需立即回收。" >&2
    FAIL=1
fi

echo
if [[ "$FAIL" -eq 0 ]]; then
    echo "[RESULT] 全部断言通过：只读账号符合最小授权预期。"
    exit 0
else
    echo "[RESULT] 存在不符合预期的授权项，请检查 ops/mysql/provision-readonly-user.sql 与账号实际 GRANT。" >&2
    exit 1
fi
