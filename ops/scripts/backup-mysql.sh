#!/usr/bin/env bash
# =====================================================================
# MySQL 逻辑备份脚本（agent_platform）
#
# 用法:
#   ./ops/scripts/backup-mysql.sh [--env-file .env] [--container agent-mysql] \
#       [--database agent_platform] [--retention-days 14] [--backup-dir ./backups]
#
# 安全设计:
#   1. set -euo pipefail：任何命令失败立即退出，不继续后续步骤。
#   2. 密码不进入命令行参数（避免 `ps` / 进程列表泄露，也避免
#      "Using a password on the command line interface" 警告）：密码写入
#      权限 600 的临时 cnf（[client] password=...），由 --defaults-extra-file 读取，
#      EXIT 时 trap 强制清理宿主机与容器内临时文件。
#   3. 仅做逻辑备份（mysqldump），不触碰数据卷、不删除任何业务数据；
#      过期备份清理只匹配本脚本生成的 `${DB_NAME}_*.sql.gz` 命名模式。
#   4. 备份产物落盘后校验非空（< 1KB 视为异常并非零退出）并做 gzip 完整性校验。
#
# 适配: Linux / Git Bash（Windows）；MySQL 8.0 官方镜像容器。
# =====================================================================

set -euo pipefail

# ---------- 默认参数 ----------
CONTAINER="agent-mysql"
ENV_FILE=""
DB_NAME="${MYSQL_DATABASE:-agent_platform}"
RETENTION_DAYS=14
BACKUP_DIR="$(pwd)/backups"

usage() {
    cat <<'EOF'
用法: backup-mysql.sh [选项]

  --env-file <path>         加载指定 .env（KEY=VALUE 格式）；变量优先级：环境变量 > env-file
  --container <name>       MySQL 容器名（默认 agent-mysql，与 docker-compose.yml 一致）
  --database <name>         数据库名（默认 agent_platform）
  --retention-days <N>      保留最近 N 天备份（默认 14）；超过保留期的本脚本产物才会被清理
  --backup-dir <dir>        备份输出目录（默认 ./backups）
  -h, --help                显示本帮助
EOF
}

# ---------- 参数解析 ----------
while [[ $# -gt 0 ]]; do
    case "$1" in
        --env-file)       ENV_FILE="$2"; shift 2 ;;
        --container)      CONTAINER="$2"; shift 2 ;;
        --database)       DB_NAME="$2"; shift 2 ;;
        --retention-days) RETENTION_DAYS="$2"; shift 2 ;;
        --backup-dir)     BACKUP_DIR="$2"; shift 2 ;;
        -h|--help)        usage; exit 0 ;;
        *) echo "[ERROR] 未知参数: $1" >&2; usage; exit 1 ;;
    esac
done

# ---------- 加载 env-file（若指定） ----------
load_env_file() {
    local f="$1"
    [[ -f "$f" ]] || { echo "[ERROR] env-file 不存在: $f" >&2; exit 1; }
    # 仅解析 KEY=VALUE（忽略注释/空行），不 eval 整份文件
    local line key val
    while IFS= read -r line || [[ -n "$line" ]]; do
        line="${line#"${line%%[![:space:]]*}"}"   # 去前导空白
        [[ -z "$line" || "$line" == \#* ]] && continue
        key="${line%%=*}"
        val="${line#*=}"
        key="${key#"${key%%[![:space:]]*}"}"; key="${key%"${key##*[![:space:]]}"}"
        val="${val#\"}"; val="${val%\"}"; val="${val#\'}"; val="${val%\'}"
        # 已有同名环境变量则不覆盖（环境变量优先）
        if [[ -z "${!key:-}" ]]; then
            export "$key=$val"
        fi
    done < "$f"
}

[[ -n "$ENV_FILE" ]] && load_env_file "$ENV_FILE"

# ---------- 必备凭证 ----------
MYSQL_ROOT_PASSWORD="${MYSQL_ROOT_PASSWORD:-}"
if [[ -z "$MYSQL_ROOT_PASSWORD" ]]; then
    echo "[ERROR] 未取得 MYSQL_ROOT_PASSWORD：请通过环境变量或 --env-file 提供。" >&2
    exit 1
fi

# ---------- 前置检查: docker 与容器状态 ----------
if ! command -v docker >/dev/null 2>&1; then
    echo "[ERROR] 未找到 docker 命令，请先安装 Docker CLI 或检查 PATH。" >&2
    exit 1
fi

if [[ "$(docker inspect -f '{{.State.Running}}' "$CONTAINER" 2>/dev/null || echo false)" != "true" ]]; then
    echo "[ERROR] MySQL 容器 '$CONTAINER' 未运行（或不存在），请先用 docker compose up -d mysql 启动。" >&2
    exit 1
fi

mkdir -p "$BACKUP_DIR"
BACKUP_DIR="$(cd "$BACKUP_DIR" && pwd)"

TIMESTAMP="$(date +%Y%m%d_%H%M%S)"
BACKUP_NAME="${DB_NAME}_${TIMESTAMP}.sql.gz"
BACKUP_PATH="${BACKUP_DIR}/${BACKUP_NAME}"

# ---------- 临时 cnf（密码不落命令行） ----------
CNF_HOST="$(mktemp -t agent_dump_XXXXXX.cnf)"
CNF_BASE="$(basename "$CNF_HOST")"
CONTAINER_CNF="/tmp/${CNF_BASE}"
chmod 600 "$CNF_HOST"

cleanup() {
    rm -f "$CNF_HOST" 2>/dev/null || true
    # 容器内临时文件尽力清理；容器已退出时忽略错误
    docker exec "$CONTAINER" rm -f "$CONTAINER_CNF" 2>/dev/null || true
}
trap cleanup EXIT

# 写入 cnf；密码值整体加双引号，cnf 中反斜杠/双引号做转义
CNF_PWD="${MYSQL_ROOT_PASSWORD//\\/\\\\}"
CNF_PWD="${CNF_PWD//\"/\\\"}"
umask 077
cat > "$CNF_HOST" <<EOF
[client]
password="${CNF_PWD}"
EOF

# 把 cnf 复制进容器（mysqldump 运行于容器内，只能读到容器内路径）
docker cp "$CNF_HOST" "${CONTAINER}:${CONTAINER_CNF}" >/dev/null

# ---------- 执行备份 ----------
# --single-transaction: InnoDB 一致性快照，不锁表；
# --routines/--triggers: 保留存储过程/触发器；
# --set-gtid-purged=OFF: 不写入 SET @@GLOBAL.gtid_purged=...，避免在新实例
#   恢复时触发 GTID 重置报错（ER_CANT_SET_GTID_PURGED）；纯逻辑备份无需携带复制 GTID。
echo "[INFO] 开始备份数据库 '$DB_NAME' -> $BACKUP_PATH"
set -o pipefail
docker exec "$CONTAINER" mysqldump \
    --defaults-extra-file="$CONTAINER_CNF" \
    --single-transaction \
    --routines \
    --triggers \
    --set-gtid-purged=OFF \
    --databases "$DB_NAME" \
    | gzip -c > "$BACKUP_PATH"

# ---------- 备份校验 ----------
if [[ ! -s "$BACKUP_PATH" ]]; then
    echo "[ERROR] 备份文件为空: $BACKUP_PATH" >&2
    rm -f "$BACKUP_PATH"
    exit 1
fi

SIZE_BYTES="$(stat -c '%s' "$BACKUP_PATH" 2>/dev/null || stat -f '%z' "$BACKUP_PATH")"
if [[ "$SIZE_BYTES" -lt 1024 ]]; then
    echo "[ERROR] 备份文件仅 ${SIZE_BYTES} 字节（<1KB），疑似异常，已中止并保留文件待查: $BACKUP_PATH" >&2
    exit 1
fi

if ! gzip -t "$BACKUP_PATH" 2>/dev/null; then
    echo "[ERROR] gzip 完整性校验失败: $BACKUP_PATH" >&2
    exit 1
fi

echo "[INFO] 备份完成: $BACKUP_PATH (${SIZE_BYTES} 字节)"

# ---------- 过期备份清理（仅匹配本脚本产物，先列清单再删） ----------
echo "[INFO] 清理 ${RETENTION_DAYS} 天前的旧备份..."
mapfile -t STALE < <(find "$BACKUP_DIR" -maxdepth 1 -type f -name "${DB_NAME}_*.sql.gz" -mtime "+${RETENTION_DAYS}" | sort)
if [[ ${#STALE[@]} -gt 0 ]]; then
    echo "[INFO] 待删除过期备份:"
    f=""
    for f in "${STALE[@]}"; do
        echo "  - $f"
        rm -f "$f"
    done
else
    echo "[INFO] 无过期备份需要清理。"
fi

echo "[DONE] 备份流程结束。"
