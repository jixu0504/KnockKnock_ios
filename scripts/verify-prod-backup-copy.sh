#!/bin/bash
#
# M2-F-07 正式备份只读副本验证工具
#
# 只接受「复制到仓库外 700 私有工作目录」的 SQLite 副本（db + wal + shm 三件套，
# 或显式 --allow-db-wal-recopy 的 db + wal 复核副本），绝不接受、打开或修改
# artifacts/prod-backup-* 原件（路径含 prod-backup 直接拒绝）。
#
# 所有检查在输出目录下的临时 700 工作目录内进行（从输入副本再复制一份），
# 输入副本仅被只读计算哈希/大小，校验前后哈希必须一致。
#
# 仅使用 macOS 自带：/usr/bin/sqlite3、/usr/bin/shasum、/usr/bin/stat、
# /usr/bin/awk、/usr/bin/sed。证据日志脱敏（不写路径、不写正文、不写密钥）。
#
set -euo pipefail
umask 077

SQLITE3=/usr/bin/sqlite3
SHASUM=/usr/bin/shasum
STAT=/usr/bin/stat
AWK=/usr/bin/awk

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd -P)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd -P)"
MY_UID="$(id -u)"

KEY_TABLES="chat_messages chat_sessions memories memory_items reply_turns impressions moments gift_records knowledge_bases plf_samples"
# M2-B/M2-D 新增表：schema>=36 必须存在；旧版备份（如 schema 35）允许缺失并如实记录。
M2_KEY_TABLES="character_state character_state_events behavior_decisions"

usage() {
  cat <<'EOF'
用法:
  verify-prod-backup-copy.sh --db <副本/rhodes.db> --out <快照.db> --evidence <证据.log> [选项]

必填:
  --db PATH         私有副本的 db 文件；同目录需存在 <db>-wal 与非空 WAL；
                    默认要求同时存在 <db>-shm（三件套）
  --out PATH        单文件快照输出路径（必须不存在，父目录 700 且在仓库外）
  --evidence PATH   脱敏证据日志输出路径（必须不存在，父目录 700 且在仓库外）

选项:
  --second-db PATH  可选第二份复核副本的 db（配合 <db>-wal），仅重建 shm 后
                    对照 user_version / table_count / 关键表行数 / integrity_check
  --allow-db-wal-recopy
                    允许主副本为 db + wal（缺少 shm，复核副本模式）；脚本会在
                    临时工作目录内重建 shm。默认要求 db + wal + shm 三件套
  --expected-user-version N
                    期望的 PRAGMA user_version（默认 39）
  --help            显示本帮助

规则:
  - 任一参数路径含 prod-backup（或解析后位于本仓库内）一律拒绝；
  - 副本目录权限必须为 700、属主为当前用户；文件必须是普通文件（非符号链接）、
    权限 600/400；
  - WAL 必须存在且非空；不是 wal journal_mode、integrity_check 非 ok、关键表
    缺失、checkpoint busy != 0、前后聚合不一致均立即失败；
  - PRAGMA wal_checkpoint(TRUNCATE) 在临时工作副本上执行，生成单文件快照
    （VACUUM INTO）并再次 integrity_check / user_version / 聚合核对；
  - 证据日志只含标签、大小、SHA256、PRAGMA 数值与聚合行数，不含正文、路径、
    API key；脚本绝不修改输入副本，不触碰正式备份，不执行恢复。
EOF
}

fail() {
  if [ "${FAILING:-0}" = "1" ]; then exit 1; fi
  FAILING=1
  log "RESULT=FAIL"
  log "fail_stage=$1"
  echo "FAIL: $1" >&2
  exit 1
}

log() {
  if [ -n "${EVIDENCE:-}" ] && [ -e "$EVIDENCE" ]; then
    printf '%s %s\n' "$(date '+%Y-%m-%dT%H:%M:%S%z')" "$1" >> "$EVIDENCE"
  fi
}

sha_of() {
  "$SHASUM" -a 256 "$1" | "$AWK" '{print $1}'
}

size_of() {
  "$STAT" -f '%z' "$1"
}

mode_of() {
  "$STAT" -f '%Lp' "$1"
}

owner_of() {
  "$STAT" -f '%u' "$1"
}

reject_forbidden_token() {
  local raw="$1" label="$2"
  case "$raw" in
    *$'\n'*) fail "precheck:${label}_含换行" ;;
  esac
  case "$raw" in
    *prod-backup*|*PROD-BACKUP*) fail "path_rule:${label}_包含禁止的_prod-backup_片段" ;;
  esac
}

# 校验路径的父目录：存在、700、属主当前用户、解析后位于仓库外。
# 输出解析后的目录路径到 stdout；失败立即退出。日志不输出路径。
check_private_parent() {
  local raw="$1" label="$2"
  local dir resolved mode uid
  dir="$(dirname "$raw")"
  [ -d "$dir" ] || fail "precheck:${label}_父目录不存在"
  resolved="$(cd "$dir" && pwd -P)" || fail "precheck:${label}_父目录不可解析"
  case "$resolved" in
    "$REPO_ROOT"|"$REPO_ROOT"/*)
      fail "path_rule:${label}_位于仓库内" ;;
  esac
  mode="$(mode_of "$resolved")"
  uid="$(owner_of "$resolved")"
  [ "$uid" = "$MY_UID" ] || fail "precheck:${label}_目录属主非当前用户"
  [ "$mode" = "700" ] || fail "precheck:${label}_目录权限非700"
  printf '%s' "$resolved"
}

# 校验已存在输入文件：非符号链接、普通文件、属主当前用户、权限 600/400。
check_private_file() {
  local path="$1" label="$2" mode uid
  [ ! -L "$path" ] || fail "precheck:${label}_不得为符号链接"
  [ -f "$path" ] || fail "precheck:${label}_不是普通文件"
  uid="$(owner_of "$path")"
  [ "$uid" = "$MY_UID" ] || fail "precheck:${label}_属主非当前用户"
  mode="$(mode_of "$path")"
  case "$mode" in
    600|400) ;;
    *) fail "precheck:${label}_权限过宽(需600或400)" ;;
  esac
}

# 读取单个标量；失败不泄露 SQLite 原始错误文本（仅记录阶段）。
sqlite_scalar() {
  local db="$1" sql="$2" stage="$3" out
  if ! out=$("$SQLITE3" -batch -bail "$db" "$sql" 2>/dev/null); then
    fail "sqlite:${stage}"
  fi
  printf '%s' "$out"
}

require_ok_integrity() {
  local db="$1" stage="$2" out
  out="$(sqlite_scalar "$db" 'PRAGMA integrity_check;' "$stage")"
  [ "$out" = "ok" ] || fail "integrity_check:${stage}_非ok"
  log "${stage}_integrity_check=ok"
}

table_count_of() {
  local db="$1" stage="$2" out
  out="$(sqlite_scalar "$db" "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%';" "$stage")"
  case "$out" in ''|*[!0-9]*) fail "table_count:${stage}_无效" ;; esac
  printf '%s' "$out"
}

collect_key_counts() {
  local db="$1" stage="$2" t exists c out=""
  for t in $KEY_TABLES; do
    exists="$(sqlite_scalar "$db" "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='$t';" "$stage")"
    [ "$exists" = "1" ] || fail "key_table_missing:${stage}:${t}"
    c="$(sqlite_scalar "$db" "SELECT COUNT(*) FROM \"$t\";" "$stage")"
    case "$c" in ''|*[!0-9]*) fail "key_count_invalid:${stage}:${t}" ;; esac
    out="${out}${t}=${c},"
  done
  for t in $M2_KEY_TABLES; do
    exists="$(sqlite_scalar "$db" "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='$t';" "$stage")"
    if [ "$exists" = "1" ]; then
      c="$(sqlite_scalar "$db" "SELECT COUNT(*) FROM \"$t\";" "$stage")"
      case "$c" in ''|*[!0-9]*) fail "key_count_invalid:${stage}:${t}" ;; esac
      out="${out}${t}=${c},"
    else
      [ "$EXPECTED_UV" -lt 36 ] || fail "key_table_missing:${stage}:${t}"
    fi
  done
  printf '%s' "$out"
}

check_journal_mode_wal() {
  local db="$1" stage="$2" jm
  jm="$(sqlite_scalar "$db" 'PRAGMA journal_mode;' "$stage")"
  [ "$jm" = "wal" ] || fail "journal_mode:${stage}_非wal"
  log "${stage}_journal_mode=wal"
}

WORK_A=""
WORK_B=""
SNAPSHOT_CREATED=0
RESULT_WRITTEN=0

cleanup() {
  local rc=$?
  if [ "$RESULT_WRITTEN" != "1" ] && [ -n "${EVIDENCE:-}" ] && [ -e "$EVIDENCE" ]; then
    if ! "$AWK" '$0 ~ /RESULT=FAIL/ {found=1} END {exit (found ? 0 : 1)}' "$EVIDENCE"; then
      log "RESULT=FAIL"
      log "fail_stage=unexpected_exit_${rc}"
    fi
  fi
  if [ "$RESULT_WRITTEN" != "1" ] && [ "$SNAPSHOT_CREATED" = "1" ] && [ -n "${OUT_PATH:-}" ]; then
    rm -f "$OUT_PATH" "$OUT_PATH-wal" "$OUT_PATH-shm" 2>/dev/null || true
  fi
  [ -n "$WORK_A" ] && rm -rf "$WORK_A" 2>/dev/null || true
  [ -n "$WORK_B" ] && rm -rf "$WORK_B" 2>/dev/null || true
}
trap cleanup EXIT

# ---------- 参数解析 ----------
DB_RAW=""
OUT_RAW=""
EVIDENCE_RAW=""
SECOND_DB_RAW=""
ALLOW_DBWAL=0
EXPECTED_UV="39"

while [ $# -gt 0 ]; do
  case "$1" in
    --help|-h)
      usage
      exit 0 ;;
    --db)
      [ $# -ge 2 ] || { echo "FAIL: --db 缺少参数" >&2; exit 2; }
      DB_RAW="$2"; shift 2 ;;
    --out)
      [ $# -ge 2 ] || { echo "FAIL: --out 缺少参数" >&2; exit 2; }
      OUT_RAW="$2"; shift 2 ;;
    --evidence)
      [ $# -ge 2 ] || { echo "FAIL: --evidence 缺少参数" >&2; exit 2; }
      EVIDENCE_RAW="$2"; shift 2 ;;
    --second-db)
      [ $# -ge 2 ] || { echo "FAIL: --second-db 缺少参数" >&2; exit 2; }
      SECOND_DB_RAW="$2"; shift 2 ;;
    --allow-db-wal-recopy)
      ALLOW_DBWAL=1; shift ;;
    --expected-user-version)
      [ $# -ge 2 ] || { echo "FAIL: --expected-user-version 缺少参数" >&2; exit 2; }
      EXPECTED_UV="$2"; shift 2 ;;
    *)
      echo "FAIL: 未知参数 $1（使用 --help 查看用法）" >&2; exit 2 ;;
  esac
done

[ -n "$DB_RAW" ] || { echo "FAIL: 缺少 --db" >&2; exit 2; }
[ -n "$OUT_RAW" ] || { echo "FAIL: 缺少 --out" >&2; exit 2; }
[ -n "$EVIDENCE_RAW" ] || { echo "FAIL: 缺少 --evidence" >&2; exit 2; }
case "$EXPECTED_UV" in ''|*[!0-9]*) echo "FAIL: --expected-user-version 必须为非负整数" >&2; exit 2 ;; esac

# 先执行路径规则拒绝（不触碰文件、不创建证据文件）
reject_forbidden_token "$DB_RAW" "db"
reject_forbidden_token "$OUT_RAW" "out"
reject_forbidden_token "$EVIDENCE_RAW" "evidence"
if [ -n "$SECOND_DB_RAW" ]; then reject_forbidden_token "$SECOND_DB_RAW" "second_db"; fi

# 输出/证据路径父目录（先校验，再打开证据文件）
OUT_DIR="$(check_private_parent "$OUT_RAW" "out")"
OUT_PATH="${OUT_DIR}/$(basename "$OUT_RAW")"
[ ! -e "$OUT_PATH" ] || fail "precheck:out_目标已存在"
[ ! -L "$OUT_PATH" ] || fail "precheck:out_目标不得为符号链接"

EVIDENCE_DIR="$(check_private_parent "$EVIDENCE_RAW" "evidence")"
EVIDENCE="${EVIDENCE_DIR}/$(basename "$EVIDENCE_RAW")"
[ ! -e "$EVIDENCE" ] || fail "precheck:evidence_目标已存在"
[ "$EVIDENCE" != "$OUT_PATH" ] || fail "precheck:out_与_evidence_路径相同"
[ ! -L "$EVIDENCE" ] || fail "precheck:evidence_目标不得为符号链接"

# 打开脱敏证据日志（600）
( set -o noclobber; : > "$EVIDENCE" ) || fail "precheck:证据日志创建失败"
chmod 600 "$EVIDENCE"
log "tool=M2-F-07-verify-prod-backup-copy"
log "mode=readonly-copy-validation"
log "expected_user_version=${EXPECTED_UV}"

# ---------- 输入副本预检 ----------
DB_DIR="$(check_private_parent "$DB_RAW" "db")"
DB_PATH="${DB_DIR}/$(basename "$DB_RAW")"
WAL_PATH="${DB_PATH}-wal"
SHM_PATH="${DB_PATH}-shm"

check_private_file "$DB_PATH" "db"
check_private_file "$WAL_PATH" "wal"
DB_SIZE="$(size_of "$DB_PATH")"
WAL_SIZE="$(size_of "$WAL_PATH")"
[ "$DB_SIZE" -gt 0 ] || fail "precheck:db_为空"
log "input_db_bytes=${DB_SIZE}"
log "input_wal_bytes=${WAL_SIZE}"
if [ "$WAL_SIZE" -le 0 ]; then
  log "wal_nonempty=no"
  fail "precheck:WAL_为空_备份可能不完整"
fi
log "wal_nonempty=yes"

HAS_SHM=0
if [ -e "$SHM_PATH" ] || [ -L "$SHM_PATH" ]; then
  check_private_file "$SHM_PATH" "shm"
  HAS_SHM=1
  log "input_shm_present=yes"
  log "input_shm_bytes=$(size_of "$SHM_PATH")"
  log "input_mode=trio(db+wal+shm)"
else
  [ "$ALLOW_DBWAL" = "1" ] || fail "precheck:缺少_shm_且未声明_--allow-db-wal-recopy"
  log "input_shm_present=no"
  log "input_mode=db+wal-recopy(shm将重建)"
fi

SECOND_DB_PATH=""
SECOND_WAL_PATH=""
if [ -n "$SECOND_DB_RAW" ]; then
  SECOND_DIR="$(check_private_parent "$SECOND_DB_RAW" "second_db")"
  SECOND_DB_PATH="${SECOND_DIR}/$(basename "$SECOND_DB_RAW")"
  SECOND_WAL_PATH="${SECOND_DB_PATH}-wal"
  check_private_file "$SECOND_DB_PATH" "second_db"
  check_private_file "$SECOND_WAL_PATH" "second_wal"
  SECOND_DB_SIZE="$(size_of "$SECOND_DB_PATH")"
  SECOND_WAL_SIZE="$(size_of "$SECOND_WAL_PATH")"
  [ "$SECOND_DB_SIZE" -gt 0 ] || fail "precheck:second_db_为空"
  [ "$SECOND_WAL_SIZE" -gt 0 ] || fail "precheck:second_wal_为空"
  log "second_copy=db+wal-recopy"
  log "second_db_bytes=${SECOND_DB_SIZE}"
  log "second_wal_bytes=${SECOND_WAL_SIZE}"
fi

# 记录输入哈希（仅只读）
HASH_DB="$(sha_of "$DB_PATH")"
HASH_WAL="$(sha_of "$WAL_PATH")"
HASH_SHM=""
[ "$HAS_SHM" = "1" ] && HASH_SHM="$(sha_of "$SHM_PATH")"
log "input_db_sha256=${HASH_DB}"
log "input_wal_sha256=${HASH_WAL}"
[ -n "$HASH_SHM" ] && log "input_shm_sha256=${HASH_SHM}"

HASH2_DB=""
HASH2_WAL=""
if [ -n "$SECOND_DB_PATH" ]; then
  HASH2_DB="$(sha_of "$SECOND_DB_PATH")"
  HASH2_WAL="$(sha_of "$SECOND_WAL_PATH")"
  log "second_db_sha256=${HASH2_DB}"
  log "second_wal_sha256=${HASH2_WAL}"
fi

# ---------- 在工作目录内制作二次副本（输入副本保持不动） ----------
WORK_A="$(mktemp -d "${OUT_DIR}/.m2f07-work-a.XXXXXX")" || fail "workdir:创建A失败"
chmod 700 "$WORK_A"
WORK_DB="${WORK_A}/work.db"
cp "$DB_PATH" "$WORK_DB" || fail "copy:A_db失败"
cp "$WAL_PATH" "${WORK_DB}-wal" || fail "copy:A_wal失败"
if [ "$HAS_SHM" = "1" ]; then
  cp "$SHM_PATH" "${WORK_DB}-shm" || fail "copy:A_shm失败"
fi
chmod 600 "$WORK_DB" "${WORK_DB}-wal"
[ -e "${WORK_DB}-shm" ] && chmod 600 "${WORK_DB}-shm"

[ "$(sha_of "$WORK_DB")" = "$HASH_DB" ] || fail "copy:A_db_哈希不一致"
[ "$(sha_of "${WORK_DB}-wal")" = "$HASH_WAL" ] || fail "copy:A_wal_哈希不一致"
if [ "$HAS_SHM" = "1" ]; then
  [ "$(sha_of "${WORK_DB}-shm")" = "$HASH_SHM" ] || fail "copy:A_shm_哈希不一致"
fi

# ---------- 校验前快照（只读聚合，不 SELECT 正文列） ----------
check_journal_mode_wal "$WORK_DB" "pre"
UV_PRE="$(sqlite_scalar "$WORK_DB" 'PRAGMA user_version;' 'pre_uv')"
case "$UV_PRE" in ''|*[!0-9]*) fail "user_version:pre_无效" ;; esac
log "pre_user_version=${UV_PRE}"
[ "$UV_PRE" = "$EXPECTED_UV" ] || fail "user_version:pre_与期望(${EXPECTED_UV})不符"

TABLE_COUNT_PRE="$(table_count_of "$WORK_DB" "pre")"
log "pre_table_count=${TABLE_COUNT_PRE}"

require_ok_integrity "$WORK_DB" "pre"

COUNTS_PRE="$(collect_key_counts "$WORK_DB" "pre")"
log "pre_key_row_counts=${COUNTS_PRE}"

# ---------- WAL checkpoint(TRUNCATE) ----------
CKPT_OUT=""
if ! CKPT_OUT="$("$SQLITE3" -batch -bail "$WORK_DB" 'PRAGMA wal_checkpoint(TRUNCATE);' 2>/dev/null)"; then
  fail "checkpoint:执行失败"
fi
CKPT_NORM="$(printf '%s' "$CKPT_OUT" | "$AWK" -F'|' '{gsub(/[ \r\n]/,"",$0); print $0}')"
CKPT_BUSY="$(printf '%s' "$CKPT_NORM" | "$AWK" -F'|' '{print $1}')"
CKPT_LOG="$(printf '%s' "$CKPT_NORM" | "$AWK" -F'|' '{print $2}')"
CKPT_DONE="$(printf '%s' "$CKPT_NORM" | "$AWK" -F'|' '{print $3}')"
case "$CKPT_BUSY" in ''|*[!0-9]*) fail "checkpoint:输出格式异常" ;; esac
[ "$CKPT_BUSY" = "0" ] || fail "checkpoint:busy=${CKPT_BUSY}"
log "wal_checkpoint_busy=${CKPT_BUSY}"
log "wal_checkpoint_log_frames=${CKPT_LOG}"
log "wal_checkpoint_done_frames=${CKPT_DONE}"

WAL_AFTER_CKPT="$(size_of "${WORK_DB}-wal" 2>/dev/null || printf '0')"
log "wal_bytes_after_checkpoint=${WAL_AFTER_CKPT}"
[ "$WAL_AFTER_CKPT" = "0" ] || fail "checkpoint:TRUNCATE后WAL非0字节"

# ---------- checkpoint 后复核 ----------
check_journal_mode_wal "$WORK_DB" "post_ckpt"
UV_POST="$(sqlite_scalar "$WORK_DB" 'PRAGMA user_version;' 'post_ckpt_uv')"
log "post_ckpt_user_version=${UV_POST}"
[ "$UV_POST" = "$UV_PRE" ] || fail "post_ckpt:user_version变化"
TABLE_COUNT_POST="$(table_count_of "$WORK_DB" "post_ckpt")"
log "post_ckpt_table_count=${TABLE_COUNT_POST}"
[ "$TABLE_COUNT_POST" = "$TABLE_COUNT_PRE" ] || fail "post_ckpt:table_count变化"
require_ok_integrity "$WORK_DB" "post_ckpt"
COUNTS_POST="$(collect_key_counts "$WORK_DB" "post_ckpt")"
log "post_ckpt_key_row_counts=${COUNTS_POST}"
[ "$COUNTS_POST" = "$COUNTS_PRE" ] || fail "post_ckpt:关键表行数变化"
log "checkpoint_consistency=ok"

# ---------- 生成单文件快照 ----------
# SQL 单引号转义（' -> ''）
SNAP_SQL_PATH="$(printf '%s' "$OUT_PATH" | /usr/bin/sed "s/'/''/g")"
if ! "$SQLITE3" -batch -bail "$WORK_DB" "VACUUM INTO '${SNAP_SQL_PATH}';" >/dev/null 2>&1; then
  fail "snapshot:VACUUM_INTO失败"
fi
SNAPSHOT_CREATED=1
[ -f "$OUT_PATH" ] || fail "snapshot:未生成文件"
[ ! -L "$OUT_PATH" ] || fail "snapshot:输出为符号链接"
chmod 600 "$OUT_PATH"
[ ! -e "${OUT_PATH}-wal" ] || fail "snapshot:存在意外wal旁文件"
[ ! -e "${OUT_PATH}-shm" ] || fail "snapshot:存在意外shm旁文件"
SNAP_SIZE="$(size_of "$OUT_PATH")"
[ "$SNAP_SIZE" -gt 0 ] || fail "snapshot:为空"
log "snapshot_bytes=${SNAP_SIZE}"
log "snapshot_single_file=yes"

SNAP_UV="$(sqlite_scalar "$OUT_PATH" 'PRAGMA user_version;' 'snapshot_uv')"
log "snapshot_user_version=${SNAP_UV}"
[ "$SNAP_UV" = "$UV_PRE" ] || fail "snapshot:user_version不一致"
SNAP_TABLE_COUNT="$(table_count_of "$OUT_PATH" "snapshot")"
log "snapshot_table_count=${SNAP_TABLE_COUNT}"
[ "$SNAP_TABLE_COUNT" = "$TABLE_COUNT_PRE" ] || fail "snapshot:table_count不一致"
require_ok_integrity "$OUT_PATH" "snapshot"
SNAP_COUNTS="$(collect_key_counts "$OUT_PATH" "snapshot")"
log "snapshot_key_row_counts=${SNAP_COUNTS}"
[ "$SNAP_COUNTS" = "$COUNTS_PRE" ] || fail "snapshot:关键表行数不一致"
SNAP_JM="$(sqlite_scalar "$OUT_PATH" 'PRAGMA journal_mode;' 'snapshot_jm')"
log "snapshot_journal_mode=${SNAP_JM}"
SNAP_HASH="$(sha_of "$OUT_PATH")"
log "snapshot_sha256=${SNAP_HASH}"

# ---------- 可选第二副本（db+wal 重建 shm）对照 ----------
if [ -n "$SECOND_DB_PATH" ]; then
  WORK_B="$(mktemp -d "${OUT_DIR}/.m2f07-work-b.XXXXXX")" || fail "workdir:创建B失败"
  chmod 700 "$WORK_B"
  WORK_B_DB="${WORK_B}/work.db"
  cp "$SECOND_DB_PATH" "$WORK_B_DB" || fail "copy:B_db失败"
  cp "$SECOND_WAL_PATH" "${WORK_B_DB}-wal" || fail "copy:B_wal失败"
  chmod 600 "$WORK_B_DB" "${WORK_B_DB}-wal"
  [ "$(sha_of "$WORK_B_DB")" = "$HASH2_DB" ] || fail "copy:B_db_哈希不一致"
  [ "$(sha_of "${WORK_B_DB}-wal")" = "$HASH2_WAL" ] || fail "copy:B_wal_哈希不一致"
  log "second_shm_rebuilt=by_sqlite_open"

  UV_B="$(sqlite_scalar "$WORK_B_DB" 'PRAGMA user_version;' 'second_uv')"
  log "second_user_version=${UV_B}"
  [ "$UV_B" = "$UV_PRE" ] || fail "second:user_version不一致"
  TC_B="$(table_count_of "$WORK_B_DB" "second")"
  log "second_table_count=${TC_B}"
  [ "$TC_B" = "$TABLE_COUNT_PRE" ] || fail "second:table_count不一致"
  require_ok_integrity "$WORK_B_DB" "second"
  COUNTS_B="$(collect_key_counts "$WORK_B_DB" "second")"
  log "second_key_row_counts=${COUNTS_B}"
  [ "$COUNTS_B" = "$COUNTS_PRE" ] || fail "second:关键表行数不一致"
  log "second_copy_match=yes"
fi

# ---------- 输入原件（私有副本）哈希不变校验 ----------
[ "$(sha_of "$DB_PATH")" = "$HASH_DB" ] || fail "input_unchanged:db哈希变化"
[ "$(sha_of "$WAL_PATH")" = "$HASH_WAL" ] || fail "input_unchanged:wal哈希变化"
if [ "$HAS_SHM" = "1" ]; then
  [ "$(sha_of "$SHM_PATH")" = "$HASH_SHM" ] || fail "input_unchanged:shm哈希变化"
fi
if [ -n "$SECOND_DB_PATH" ]; then
  [ "$(sha_of "$SECOND_DB_PATH")" = "$HASH2_DB" ] || fail "input_unchanged:second_db哈希变化"
  [ "$(sha_of "$SECOND_WAL_PATH")" = "$HASH2_WAL" ] || fail "input_unchanged:second_wal哈希变化"
fi
log "input_hashes_unchanged=yes"

log "RESULT=PASS"
RESULT_WRITTEN=1
echo "PASS: 只读副本校验通过；单文件快照与脱敏证据日志已生成（未触碰正式备份，未执行恢复）。"
exit 0
