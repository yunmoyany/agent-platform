#!/usr/bin/env bash
# =====================================================================
# MySQL 恢复脚本（agent_platform）—— 高危操作，双重确认防误覆盖
#
# 用法:
#   ./ops/scripts/restore-mysql.sh --file ./backups/agent_platform_YYYYmmdd_HHMMSS.sql.gz --confirm \
#       [--env-file .env] [--container agent-mysql] [--database agent_platform]
#
# 安全设计:
#   1. 必须同时提供 --file 与 --confirm 才会真正执行；缺少任一参数仅打印计划并以退出码 2 退出，
#      绝不触碰生产库。
#   2. 恢复前强烈建议先跑一次 backup-mysql.sh 留存现状快照（脚本会打印风险提示）。
#   3. 密码同样通过 600 权限临时 cnf 传递，不进命令行参数，EXIT 时 trap 清理。
#   4. 输入为 gzip 备份流：gunzip -c 管道进 docker exec -i mysql 客户端，不落宿主机临时 SQL。
#
# 注意: 恢复会覆盖目标库当前数据；请确认备份来源、库名与环境一致后再执行。
# =====================================================================

set -euo pipefail

CONTAINER="agent-mysql"
ENV_FILE=""
DB_NAME="${MYSQL_DATABASE:-agent_platform}"
BACKUP_FILE=""
CONFIRM=0

usage() {
    cat <<'EOF'
用法: restore-mysql.sh --file <path.sql.gz> --confirm [选项]

  --file <path>           要恢复的 .sql.gz 备份文件（必填）
  --confirm               二次确认开关；不加该参数只打印操作计划，退出码 2
  --env-file <path>       加载指定 .env（KEY=VALUE 格式）
  --container <name>      MySQL 容器名（默认 agent-mysql）
  --database <name>       目标数据库名（默认 agent_platform）
  -h, --help              显示本帮助

示例:
  ./ops/scripts/restore-mysql.sh --file ./backups/agent_platform_20260101_030000.sql.gz --confirm
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --env-file)   ENV_FILE="$2"; shift 2 ;;
        --container)  CONTAINER="$2"; shift 2 ;;
        --database)   DB_NAME="$2"; shift 2 ;;
        --file)       BACKUP_FILE="$2"; shift 2 ;;
        --confirm)    CONFIRM=1; shift ;;
        -h|--help)    usage; exit 0 ;;
        *) echo "[ERROR] 未知参数: $1" >&2; usage; exit 1 ;;
    esac
done

load_env_file() {
    local f="$1"
    [[ -f "$f" ]] || { echo "[ERROR] env-file 不存在: $f" >&2; exit 1; }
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

PLAN=(
    "目标容器:   $CONTAINER"
    "目标数据库: $DB_NAME"
    "备份文件:   ${BACKUP_FILE:-<未指定>}"
    "恢复方式:   gunzip -c 备份流 | docker exec -i mysql 客户端"
)

# ---------- 缺少 --file 或 --confirm: 只打印计划，退出码 2 ----------
if [[ -z "$BACKUP_FILE" || "$CONFIRM" -ne 1 ]]; then
    echo "[WARN] 未提供 --file 或未加 --confirm，以下为将要执行的操作计划（未做任何修改）:"
    printf '  - %s\n' "${PLAN[@]}"
    echo
    echo "[WARN] 本操作会覆盖目标库当前数据。正式执行请追加 --confirm，并建议先运行 backup-mysql.sh 备份现状。"
    exit 2
fi

[[ -n "$ENV_FILE" ]] && load_env_file "$ENV_FILE"
MYSQL_ROOT_PASSWORD="${MYSQL_ROOT_PASSWORD:-}"
if [[ -z "$MYSQL_ROOT_PASSWORD" ]]; then
    echo "[ERROR] 未取得 MYSQL_ROOT_PASSWORD：请通过环境变量或 --env-file 提供。" >&2
    exit 1
fi

if [[ ! -f "$BACKUP_FILE" ]]; then
    echo "[ERROR] 备份文件不存在: $BACKUP_FILE" >&2
    exit 1
fi
if [[ "${BACKUP_FILE}" != *.sql.gz ]]; then
    echo "[ERROR] 备份文件扩展名应为 .sql.gz: $BACKUP_FILE" >&2
    exit 1
fi
if ! gzip -t "$BACKUP_FILE" 2>/dev/null; then
    echo "[ERROR] gzip 完整性校验失败，备份文件可能已损坏: $BACKUP_FILE" >&2
    exit 1
fi

if ! command -v docker >/dev/null 2>&1; then
    echo "[ERROR] 未找到 docker 命令，请先安装 Docker CLI 或检查 PATH。" >&2
    exit 1
fi
if [[ "$(docker inspect -f '{{.State.Running}}' "$CONTAINER" 2>/dev/null || echo false)" != "true" ]]; then
    echo "[ERROR] MySQL 容器 '$CONTAINER' 未运行（或不存在）。" >&2
    exit 1
fi

echo "[WARN] 即将把 $BACKUP_FILE 恢复到 $CONTAINER / $DB_NAME，目标库现有数据将被覆盖！"
echo "[INFO] 如未备份现状，请先 Ctrl+C 中止并执行 ops/scripts/backup-mysql.sh。"
sleep 3

# ---------- 临时 cnf ----------
CNF_HOST="$(mktemp -t agent_restore_XXXXXX.cnf)"
CNF_BASE="$(basename "$CNF_HOST")"
CONTAINER_CNF="/tmp/${CNF_BASE}"
chmod 600 "$CNF_HOST"

cleanup() {
    rm -f "$CNF_HOST" 2>/dev/null || true
    docker exec "$CONTAINER" rm -f "$CONTAINER_CNF" 2>/dev/null || true
}
trap cleanup EXIT

CNF_PWD="${MYSQL_ROOT_PASSWORD//\\/\\\\}"
CNF_PWD="${CNF_PWD//\"/\\\"}"
umask 077
cat > "$CNF_HOST" <<EOF
[client]
password="${CNF_PWD}"
EOF
docker cp "$CNF_HOST" "${CONTAINER}:${CONTAINER_CNF}" >/dev/null

echo "[INFO] 开始恢复..."
# 备份由 mysqldump --databases 生成，内含 CREATE DATABASE / USE 语句，
# 这里直接把整段 SQL 流交给 mysql 客户端即可。
gunzip -c "$BACKUP_FILE" \
    | docker exec -i "$CONTAINER" mysql --defaults-extra-file="$CONTAINER_CNF"

echo "[DONE] 恢复完成。"
echo "[NEXT] 请执行以下核对: "
echo "  1. 重启后端使连接池/缓存状态刷新: docker compose restart backend"
echo "  2. 检查 Flyway 迁移版本与业务表数据是否符合预期（后端启动日志中 Flyway migrate 记录）。"
echo "  3. 访问 http://<host>:8083/api/health 确认 MySQL / Redis / Qdrant 状态 UP。"
