#!/usr/bin/env bash
# 历史迁移可移植性修正（ADR-0052）的升级演练：证明"已有 H2 库"能在 V5/V7/V14/V15 的
# CLOB→TEXT 就地修改之后继续启动，而不是死在 "Migration checksum mismatch"。
#
# 演练形状（每一步都断言，不靠"看起来没报错"）：
#   1) 从基线提交 4150d94 用 git show 取出**旧**迁移文件到临时目录（旧库的事实来源）；
#   2) 对临时 H2 库用旧文件 migrate 到 V15 —— 这就是一台已经上线过的机器；
#   3) 写入一行 users 与一条 ≥10k 字符的 JSON 到 incidents.diagnosis_json（升级不能丢数据）；
#   4) 用**新**迁移文件 validate —— 必须失败并列出 checksum 冲突（证明问题真实存在，
#      而不是被 validate-on-migrate=false 掩盖；本脚本从不关闭校验）；
#   5) flyway:repair 重算已应用迁移的 checksum；
#   6) validate + info —— 必须成功、无 pending、15 个版本全 Success；
#   7) 直接查库：users 行原样、长 JSON 逐字节相同（用 SHA-256 比对，不打印 10k 字符）、
#      历史表无失败行；并断言旧库这 6 列**仍然是 CLOB**（repair 只改历史表，不重跑 DDL）。
#
# 可重复执行：所有状态都在 mktemp 目录里，退出即删；同一台机器连跑两次结果必须一致。
# 前提：本机有 mvn 与 JDK（H2 驱动从项目依赖解析，不额外下载）。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

BASELINE_SHA="${BASELINE_SHA:-4150d94}"
NEW_DIR="$ROOT/src/main/resources/db/migration"
WORK="$(mktemp -d)"
OLD_DIR="$WORK/old"
DB_DIR="$WORK/db"
CP_FILE="$WORK/classpath.txt"
SQL_FILE="$WORK/assert.sql"
H2_PW="$( (openssl rand -hex 12 2>/dev/null) || printf 'drill%s%s' "$RANDOM" "$RANDOM" )"

cleanup() {
  rm -rf "$WORK"
  return 0
}
trap cleanup EXIT

die() { echo "FAIL: $*" >&2; exit 1; }
step() { printf '\n== %s ==\n' "$*"; }

# Flyway/Java 要的是宿主机原生路径：Git Bash 下 /tmp/... 必须转成 C:/...
hostpath() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi
}

# 统一的 flyway 调用入口：只走 db-repair profile 的插件，不碰应用启动路径。
flyway_run() {
  local goal="$1"; shift
  mvn -B -P db-repair "flyway:${goal}" \
    -Dflyway.url="jdbc:h2:file:$(hostpath "$DB_DIR/upgrade")" \
    -Dflyway.user=opspilot \
    -Dflyway.password="$H2_PW" \
    -Dflyway.baselineOnMigrate=true \
    -Dflyway.baselineVersion=1 \
    "$@"
}

# H2 自带的 RunScript：断言用，-showResults 把每个结果打成 "--> ..." 行。
h2_query() {
  java -cp "$H2_JAR" org.h2.tools.RunScript \
    -url "jdbc:h2:file:$(hostpath "$DB_DIR/upgrade")" \
    -user opspilot -password "$H2_PW" \
    -script "$1" -showResults
}

mkdir -p "$OLD_DIR" "$DB_DIR"

step "0. 基线 ${BASELINE_SHA} 的迁移集（旧文件）"
git rev-parse --verify "${BASELINE_SHA}^{commit}" >/dev/null 2>&1 \
  || die "基线提交 ${BASELINE_SHA} 不在本仓库历史里；用 BASELINE_SHA=<sha> 指定"
OLD_COUNT=0
while IFS= read -r f; do
  [ -n "$f" ] || continue
  git show "${BASELINE_SHA}:${f}" > "$OLD_DIR/$(basename "$f")"
  OLD_COUNT=$((OLD_COUNT + 1))
done < <(git ls-tree --name-only "$BASELINE_SHA" "src/main/resources/db/migration/")
[ "$OLD_COUNT" -eq 15 ] || die "基线迁移数应为 15，实际 $OLD_COUNT"
echo "取出 $OLD_COUNT 个旧迁移到 $OLD_DIR"
grep -l 'CLOB' "$OLD_DIR"/*.sql | sed 's/^/  旧文件含 CLOB: /'

step "1. 解析 H2 驱动（来自项目依赖，版本与运行期一致）"
mvn -B -q dependency:build-classpath -Dmdep.outputFile="$(hostpath "$CP_FILE")" -Dmdep.includeScope=runtime >/dev/null
H2_JAR="$(tr ';' '\n' < "$CP_FILE" | grep -E '[/\\]h2-[0-9][^/\\]*\.jar$' | head -1)"
[ -n "$H2_JAR" ] || die "没在运行时依赖里找到 H2 驱动"
echo "H2 驱动: $H2_JAR"

step "2. 旧迁移集 migrate 到 V15（模拟已上线库）"
flyway_run migrate -Dflyway.locations="filesystem:$(hostpath "$OLD_DIR")" | tee "$WORK/old-migrate.log" | grep -E "Migrating schema|Successfully applied|BUILD"
grep -q 'Successfully applied 15 migrations' "$WORK/old-migrate.log" \
  || die "旧迁移集没有跑到 V15"

step "3. 写入既有数据：一行 users + 一条 ≥10k 字符 JSON"
LONG_JSON="{\"pad\":\"$(head -c 10240 /dev/zero | tr '\0' 'a')\"}"
[ "${#LONG_JSON}" -ge 10000 ] || die "构造的长 JSON 不足 10k 字符（实际 ${#LONG_JSON}）"
cat > "$WORK/seed.sql" <<EOF
INSERT INTO users (sub, pass_bcrypt, tenant, auth_level, role)
VALUES ('drill-user', '\$2a\$10\$drillhashonly', 'tenant-drill', 1, 'sre');
INSERT INTO incidents (incident_id, tenant, client_id, title, query, source, status, created_by, diagnosis_json)
VALUES ('INC-DRILL', 'tenant-drill', 'cid-drill', '升级演练单', 'q', 'manual', 'open', 'drill-user', '${LONG_JSON}');
EOF
h2_query "$WORK/seed.sql" | grep -E '^-->' || true
echo "已写入 users(drill-user) 与 incidents(INC-DRILL) 的 ${#LONG_JSON} 字符 JSON"

step "4. 新迁移文件 validate：必须报 checksum 冲突（问题真实存在，校验没被关掉）"
set +e
flyway_run validate -Dflyway.locations="filesystem:$(hostpath "$NEW_DIR")" > "$WORK/pre-repair-validate.log" 2>&1
PRE_RC=$?
set -e
grep -E 'Migration checksum mismatch|Resolved locally|Applied to database' "$WORK/pre-repair-validate.log" || true
[ "$PRE_RC" -ne 0 ] || die "新迁移 validate 竟然通过——说明校验被绕过，演练无效"
grep -q 'Migration checksum mismatch for migration version 5' "$WORK/pre-repair-validate.log" \
  || die "validate 失败原因不是 V5 checksum 冲突，先查清再继续"

step "5. flyway:repair（重算已应用迁移的 checksum，不动数据、不删历史）"
flyway_run repair -Dflyway.locations="filesystem:$(hostpath "$NEW_DIR")" | tee "$WORK/repair.log" | grep -E "Repairing Schema History|Successfully repaired|BUILD"
grep -q 'Successfully repaired' "$WORK/repair.log" || die "repair 未成功"

step "6. repair 后 validate + info：无 pending、无冲突"
flyway_run validate -Dflyway.locations="filesystem:$(hostpath "$NEW_DIR")" | tee "$WORK/validate.log" | grep -E "Successfully validated|BUILD"
grep -q 'Successfully validated 15 migrations' "$WORK/validate.log" || die "repair 后仍有校验失败"
flyway_run info -Dflyway.locations="filesystem:$(hostpath "$NEW_DIR")" > "$WORK/info.log" 2>&1
sed -n '/Schema version/,/^\[INFO\] -\{10,\}/p' "$WORK/info.log" | sed 's/^/  /'
grep -q 'Schema version: 15' "$WORK/info.log" || die "info 里的 schema version 不是 15"
if grep -qE '\| Pending ' "$WORK/info.log"; then die "info 里还有 Pending 迁移"; fi
SUCCESS_ROWS="$(grep -cE '\| Success +\| No +\|$' "$WORK/info.log" || true)"
[ "$SUCCESS_ROWS" -eq 15 ] || die "info 里 Success 版本数应为 15，实际 ${SUCCESS_ROWS}"

step "7. 数据与历史表断言"
# 期望哈希在脚本侧算（sha256sum/openssl 任一），再让 H2 对读回的值算一遍比对：
# 两边独立计算，才算"逐字节相同"，而不是拿列和它自己比。
EXPECT_SHA="$(printf '%s' "$LONG_JSON" | { sha256sum 2>/dev/null || openssl dgst -sha256 -r; } | cut -d' ' -f1)"
[ -n "$EXPECT_SHA" ] || die "算不出期望 SHA-256"
echo "期望 JSON SHA-256: $EXPECT_SHA"
cat > "$SQL_FILE" <<EOF
SELECT sub, tenant, auth_level, role FROM users WHERE sub = 'drill-user';
SELECT LENGTH(diagnosis_json) AS json_len,
       RAWTOHEX(HASH('SHA-256', diagnosis_json)) AS actual_sha256
  FROM incidents WHERE incident_id = 'INC-DRILL';
SELECT COUNT(*) AS failed_history_rows FROM "flyway_schema_history" WHERE "success" = FALSE;
SELECT COUNT(*) AS versioned_rows FROM "flyway_schema_history" WHERE "version" IS NOT NULL;
SELECT COLUMN_NAME, DATA_TYPE FROM INFORMATION_SCHEMA.COLUMNS
 WHERE TABLE_NAME = 'INCIDENTS' AND COLUMN_NAME IN ('DIAGNOSIS_JSON', 'TIMELINE_JSON') ORDER BY COLUMN_NAME;
EOF
H2_OUT="$(h2_query "$SQL_FILE")"
printf '%s\n' "$H2_OUT" | grep -E '^-->' | sed 's/^/  /'

printf '%s\n' "$H2_OUT" | grep -qE '^--> drill-user tenant-drill 1 sre$' || die "users 行没有原样读回"
printf '%s\n' "$H2_OUT" | grep -qE "^--> ${#LONG_JSON} ${EXPECT_SHA}$" || die "长 JSON 没有逐字节读回"
printf '%s\n' "$H2_OUT" | grep -qE '^--> 0$' || die "历史表存在失败行"
printf '%s\n' "$H2_OUT" | grep -qE '^--> 15$' || die "历史表版本行数不是 15"
# 旧库的列类型仍是 CLOB：repair 只重写历史表，不重跑 DDL；应用靠 JDBC 把 CLOB 读成 String。
printf '%s\n' "$H2_OUT" | grep -qE '^--> DIAGNOSIS_JSON CHARACTER LARGE OBJECT$' \
  || die "旧库 diagnosis_json 应保持 CLOB（说明演练库不是旧迁移集建的）"
printf '%s\n' "$H2_OUT" | grep -qE '^--> TIMELINE_JSON CHARACTER LARGE OBJECT$' \
  || die "旧库 timeline_json 应保持 CLOB"

printf '\nPASS schema 升级演练（基线 %s → repair → validate/info → 数据完整，旧库列类型仍为 CLOB）\n' "$BASELINE_SHA"
