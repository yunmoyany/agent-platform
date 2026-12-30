#!/usr/bin/env bash
# =====================================================================
# verify-readonly-user.sh 失败分支自检测试（mock 隔离，不连真实 MySQL / Docker）
#
# 背景: 脚本在 `set -euo pipefail` 下用命令替换采集 SQL 输出；若查询非零退出
#       直接触发 set -e 提前中断，"预期被拒绝"的敏感表/写操作断言根本走不到
#       PASS/FAIL 分支。本测试用 mock docker 子进程复现"预期被拒绝"场景，
#       断言脚本不会提前退出、且最终给出全部断言通过的结论。
#
# 运行: bash ops/scripts/tests/verify-readonly-user.test.sh
# 退出码: 0 = 断言全部通过；1 = 任一断言失败。
# =====================================================================

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../../.." && pwd)"
TARGET="$ROOT/ops/scripts/verify-readonly-user.sh"

WORK="$(mktemp -d -t agent_readonly_test_XXXXXX)"
trap 'rm -rf "$WORK"' EXIT

MOCK_BIN="$WORK/bin"
mkdir -p "$MOCK_BIN"

# ---------- mock docker 子进程 ----------
# inspect -> 容器运行中；cp -> 0；exec -> 按 SQL 内容返回退出码：
#   敏感表 / DELETE 预期被拒绝 -> 1；白名单 SELECT -> 0；清理命令 -> 0
cat > "$MOCK_BIN/docker" <<'MOCK'
#!/usr/bin/env bash
if [[ "${1:-}" == "inspect" ]]; then echo true; exit 0; fi
if [[ "${1:-}" == "cp" ]]; then exit 0; fi
if [[ "${1:-}" == "exec" ]]; then
  sql="${*:-}"
  case "$sql" in
    *sys_user*|*ai_model_provider*|*DELETE*) exit 1 ;;
    *) exit 0 ;;
  esac
fi
exit 0
MOCK
chmod +x "$MOCK_BIN/docker"

# ---------- 执行被测脚本（PATH 前置 mock，不接触真实 docker/mysql） ----------
export PATH="$MOCK_BIN:$PATH"
export SQL_READONLY_DB_PASSWORD="mock-readonly-pwd"

OUT="$WORK/output.log"
set +e
bash "$TARGET" --container agent-mysql --database agent_platform > "$OUT" 2>&1
RC=$?
set -e

echo "----- verify-readonly-user.sh 输出 -----"
cat "$OUT"
echo "----------------------------------------"

fail=0
check() {
    local label="$1" pattern="$2"
    if grep -qE "$pattern" "$OUT"; then
        echo "[PASS] $label"
    else
        echo "[FAIL] $label（未命中: $pattern）"
        fail=1
    fi
}

if [[ "$RC" -eq 0 ]]; then
    echo "[PASS] 脚本退出码 0（未在预期被拒绝的断言处提前中断）"
else
    echo "[FAIL] 脚本退出码 $RC（预期 0；疑似 set -e 提前中断）"
    fail=1
fi

check "敏感表访问断言记录为已拒绝" '\[PASS\] SELECT sys_user\s+->\s+已拒绝'
check "写操作断言记录为已拒绝"     '\[PASS\] DELETE demo_city\s+->\s+已拒绝'
check "汇总结果全部断言通过"       '\[RESULT\] 全部断言通过'

if [[ "$fail" -ne 0 ]]; then
    echo "[RESULT] 自测失败。"
    exit 1
fi
echo "[RESULT] 自测通过。"
exit 0
