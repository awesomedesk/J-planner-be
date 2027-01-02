#!/bin/bash
# 격리 검수 환경 켜기·테스트·끄기 (#489). 설명과 사용법은 같은 폴더의 README.md
#
#   qa-env.sh up     전용 MySQL·Redis + BE main 서버 (127.0.0.1:18080)
#   qa-env.sh test   따로 만든 임시 MySQL·Redis에서 전체 테스트와 DB 권한 확인, 끝나면 스스로 지움
#   qa-env.sh stop-check  임시 MySQL 2대에서 감사 기록 정리 중지 확인 시험 (#563), 끝나면 스스로 지움
#   qa-env.sh down   위 셋이 만들어 남아 있는 것만 지움
#
# 지키는 것
#  - 데이터는 컨테이너 메모리(tmpfs)에만. 볼륨 없음. 비밀번호는 실행할 때마다 새로 만들고 파일·화면·명령 인자에 쓰지 않는다
#  - main 커밋을 따로 풀어 그 폴더에서 빌드·실행한다 → 작업 폴더의 .env와 고치던 파일은 읽지 않는다
#  - 자식 프로그램에는 환경 변수를 비우고 필요한 것만 준다 → 셸에 남은 JP_*·SPRING_* 값이 섞이지 않는다
#  - 컨테이너는 만들 때 받은 전체 ID와 표시(label)가 모두 맞을 때만 지운다. 이름 검색·prune은 쓰지 않는다
set -euo pipefail
umask 077

[ -n "${HOME:-}" ] && [ -d "$HOME" ] || { echo "멈춤: HOME이 없습니다" >&2; exit 1; }
SELF="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"
BE="$(cd "$(dirname "$0")/../.." && pwd)"
PRODUCT="$BE/../j-planner-product"
ROOT="$HOME/.jp-qa"
LABEL="com.awesomedesk.jp-qa"
MYSQL_IMAGE="mysql:8.4"
REDIS_IMAGE="redis:8.2-alpine"
SERVER_PORT=18080
MANAGEMENT_PORT=18081
GRANT_SERVER_PORT=18090      # test의 권한 확인 서버 — up과 함께 켤 수 있게 다른 포트
GRANT_MANAGEMENT_PORT=18091
WAIT_SECONDS="${JP_QA_WAIT_SECONDS:-180}"

DIR=""          # 이번 실행의 폴더: $ROOT/up 또는 $ROOT/test
PW=""           # 이번 실행의 비밀번호 (이 셸 안에만)
MYSQL_PORT=""
REDIS_PORT=""
TICKET=""       # 로그인한 가짜 회원의 확인표 (X-JP-Account-Ticket, #539)
DB=mysql        # SQL을 보낼 컨테이너: mysql 또는 mysql-sysdate (check_sysdate_is_now에서만)

say() { printf '%s\n' "$*"; }
fail() { printf '멈춤: %s\n' "$*" >&2; exit 1; }

# ------------------------------------------------------------------ 준비

prepare() { # $1 = up | test (stop-check도 test)
  local cmd
  for cmd in docker git tar java openssl curl lsof; do
    command -v "$cmd" >/dev/null || fail "$cmd 명령이 없습니다"
  done
  java -version 2>&1 | head -1 | grep -q '"25[."]' || fail "java가 25가 아닙니다"
  # 이미지는 내려받지 않는다 — 이미 있는 것만
  docker image inspect "$MYSQL_IMAGE" >/dev/null || fail "$MYSQL_IMAGE 이미지가 없거나 Docker가 꺼져 있습니다"
  docker image inspect "$REDIS_IMAGE" >/dev/null || fail "$REDIS_IMAGE 이미지가 없습니다"
  # 사용자 Gradle 설정이 테스트 주소를 바꿀 수 있으면 시작하지 않는다
  if [ -e "$HOME/.gradle/gradle.properties" ] || [ -d "$HOME/.gradle/init.d" ] || [ -e "$HOME/.gradle/init.gradle" ]; then
    fail "사용자 Gradle 설정(~/.gradle의 gradle.properties·init)이 있습니다. 주소를 바꾸지 않는지 먼저 확인해야 합니다"
  fi

  mkdir -p "$ROOT"
  # 폴더 만들기가 곧 잠금이다: 이미 있으면 켜져 있거나 정리가 덜 끝난 것
  mkdir "$ROOT/$1" 2>/dev/null || fail "$ROOT/$1 이 이미 있습니다. 먼저 'down'을 실행하세요"
  DIR="$ROOT/$1"
  printf '%s\n' "$$" > "$DIR/owner.pid" # 켜는 중·테스트 중에 down이 끼어들지 않게
  RUN_ID="$(openssl rand -hex 8)"
  printf '%s\n' "$RUN_ID" > "$DIR/run-id"
  PW="$(openssl rand -hex 24)"
}

# main 커밋과 API 명세 커밋을 빈 폴더에 푼다 (.env는 git에 없으므로 따라오지 않는다)
unpack_source() {
  local commit spec
  commit="$(git -C "$BE" rev-parse --verify 'main^{commit}')"
  spec="$(git -C "$PRODUCT" rev-parse --verify 'main^{commit}')"
  mkdir "$DIR/src" "$DIR/spec"
  git -C "$BE" archive --format=tar "$commit" | tar -x -C "$DIR/src"
  git -C "$PRODUCT" show "$spec:08-openapi.yaml" > "$DIR/spec/08-openapi.yaml"
  [ ! -e "$DIR/src/.env" ] || fail "푼 소스에 .env가 있습니다"
  say "BE main ${commit:0:7}, API 명세 ${spec:0:7}"
}

# ------------------------------------------------------------------ 컨테이너

start_containers() {
  # 비밀번호는 값 없이 이름만 넘긴다(-e 이름) — 명령 인자에 보이지 않게
  MYSQL_ROOT_PASSWORD="$PW" docker run -d --pull=never --cidfile "$DIR/mysql.cid" --label "$LABEL=$RUN_ID" \
    --tmpfs /var/lib/mysql:size=1g -p 127.0.0.1::3306 -e MYSQL_ROOT_PASSWORD "$MYSQL_IMAGE" >/dev/null
  # shellcheck disable=SC2016  # $JP_QA_REDIS_PASSWORD는 컨테이너 안에서 풀린다
  JP_QA_REDIS_PASSWORD="$PW" docker run -d --pull=never --cidfile "$DIR/redis.cid" --label "$LABEL=$RUN_ID" \
    --tmpfs /data -p 127.0.0.1::6379 -e JP_QA_REDIS_PASSWORD "$REDIS_IMAGE" \
    sh -c 'exec redis-server --save "" --appendonly no --requirepass "$JP_QA_REDIS_PASSWORD"' >/dev/null

  local kind
  for kind in mysql redis; do verify_container "$kind"; done
  MYSQL_PORT="$(own_port mysql 3306)" || exit 1
  REDIS_PORT="$(own_port redis 6379)" || exit 1

  wait_for "MySQL" mysql_ready
  wait_for "Redis" redis_ready
  local databases
  databases="$(mysql_query "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name NOT IN ('information_schema','mysql','performance_schema','sys')")"
  [ "$databases" = 0 ] || fail "새 MySQL이 비어 있지 않습니다"
  say "전용 MySQL 127.0.0.1:$MYSQL_PORT, Redis 127.0.0.1:$REDIS_PORT (메모리 저장, 빈 DB 확인)"
}

verify_container() { # 방금 만든 것이 우리 것이고 메모리에만 저장하는지
  is_ours "$1" || fail "방금 만든 $1 컨테이너를 확인하지 못했습니다"
  [ -z "$(docker container inspect -f '{{range .Mounts}}{{if ne .Type "tmpfs"}}{{.Type}} {{end}}{{end}}' "$(cid "$1")")" ] \
    || fail "$1 컨테이너에 볼륨이나 폴더가 연결돼 있습니다"
}

# 기록한 컨테이너의 공개 주소. 127.0.0.1의 임의 포트가 아니면 실패 — 공유 DB(3306)·Redis(6379)로 새지 않게
own_port() { # $1 = mysql | redis, $2 = 컨테이너 안 포트
  local address
  address="$(docker port "$(cid "$1")" "$2/tcp")" || fail "$1 주소를 읽지 못했습니다"
  [[ "$address" =~ ^127\.0\.0\.1:([0-9]+)$ ]] || fail "$1 주소가 127.0.0.1 하나가 아닙니다"
  case "${BASH_REMATCH[1]}" in
    3306|6379) fail "$1 포트가 공유 자원의 포트입니다" ;;
  esac
  printf '%s' "${BASH_REMATCH[1]}"
}

mysql_query() {
  # shellcheck disable=SC2016
  docker exec "$(cid "$DB")" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -h127.0.0.1 -uroot -N -B -e "$1"' sh "$1"
}
mysql_ready() { [ "$(mysql_query 'SELECT 1' 2>/dev/null)" = 1 ]; }
redis_ready() {
  # shellcheck disable=SC2016
  [ "$(docker exec "$(cid redis)" sh -c 'REDISCLI_AUTH="$JP_QA_REDIS_PASSWORD" exec redis-cli ping' 2>/dev/null)" = PONG ]
}

wait_for() { # $1 = 이름, $2 = 확인 함수
  local until=$((SECONDS + WAIT_SECONDS))
  until "$2"; do
    [ "$SECONDS" -lt "$until" ] || fail "$1 준비를 ${WAIT_SECONDS}초 안에 확인하지 못했습니다"
    sleep 1
  done
}

# ------------------------------------------------------------------ 지우기

cid() { # 만들 때 Docker가 적어 준 전체 ID
  local id
  id="$(cat "$DIR/$1.cid")"
  [[ "$id" =~ ^[0-9a-f]{64}$ ]] || fail "$DIR/$1.cid 의 ID가 올바르지 않습니다"
  printf '%s' "$id"
}

# 0 = 우리 것, 1 = 이미 없음. 확인할 수 없거나 표시가 다르면 멈춘다
is_ours() {
  local id out
  id="$(cid "$1")" || exit 1
  if ! out="$(docker container inspect -f "{{.Id}} {{index .Config.Labels \"$LABEL\"}}" "$id" 2>&1)"; then
    case "$out" in
      *"No such container"*) return 1 ;;
    esac
    fail "$1 컨테이너를 조회하지 못했습니다. 지우지 않고 $DIR 을 남깁니다"
  fi
  [ "$out" = "$id $(cat "$DIR/run-id")" ] || fail "$1 컨테이너의 표시가 다릅니다. 지우지 않고 $DIR 을 남깁니다"
}

remove_container() {
  # 파일이 없거나 비었으면 만들어지기 전에 멈춘 것
  [ -s "$DIR/$1.cid" ] || return 0
  if is_ours "$1"; then
    docker rm -f -v "$(cid "$1")" >/dev/null || fail "$1 컨테이너를 지우지 못했습니다. $DIR 을 남깁니다"
    if is_ours "$1"; then fail "$1 컨테이너가 아직 있습니다. $DIR 을 남깁니다"; fi
  fi
}

# 0 = 우리 서버가 살아 있음 (PID가 다른 프로그램에 다시 쓰였으면 아님)
server_alive() {
  local pid
  [ -s "$DIR/server.pid" ] || return 1
  pid="$(cat "$DIR/server.pid")"
  [[ "$pid" =~ ^[0-9]+$ ]] || return 1
  case "$(ps -ww -p "$pid" -o command= 2>/dev/null || true)" in
    *"$DIR/server/app.jar"*) return 0 ;;
  esac
  return 1
}

stop_server() {
  server_alive || return 0
  kill "$(cat "$DIR/server.pid")"
  local until=$((SECONDS + 30))
  while server_alive; do
    [ "$SECONDS" -lt "$until" ] || fail "서버가 30초 안에 꺼지지 않았습니다. $DIR 을 남깁니다"
    sleep 1
  done
}

# 이번 실행이 만든 것 전부. 하나라도 확인하지 못하면 멈추고 기록을 남겨 다시 down 할 수 있게 한다
teardown() {
  case "$DIR" in
    "$ROOT/up"|"$ROOT/test") ;;
    *) fail "지울 폴더가 올바르지 않습니다" ;;
  esac
  [ ! -L "$DIR" ] && [ -f "$DIR/run-id" ] || fail "$DIR 이 이 스크립트가 만든 폴더가 아닙니다"
  stop_server
  remove_container mysql
  remove_container mysql-sysdate
  remove_container mysql-other
  remove_container redis
  rm -rf -- "${DIR:?}"
}

cleanup_on_exit() { # up 실패·중단, test 종료
  local code=$?
  trap - EXIT INT TERM
  [ -n "$DIR" ] || exit "$code"
  keep_results || true
  if ( teardown ); then
    say "정리: 이번에 만든 컨테이너와 임시 폴더를 지웠습니다"
  else
    say "정리가 끝나지 않았습니다. Docker 상태를 확인하고 'down'을 다시 실행하세요" >&2
    [ "$code" -ne 0 ] || code=1
  fi
  exit "$code"
}

# 결과·로그만 남긴다 (DB 내용·비밀번호는 없다)
keep_results() {
  local to f
  to="$ROOT/results/$(date +%Y%m%d-%H%M%S)-$(basename "$DIR")"
  mkdir -p "$to"
  for f in server/server.log test.log src/build/reports/tests/test src/build/test-results/test; do
    if [ -e "$DIR/$f" ]; then cp -R "$DIR/$f" "$to/$(printf '%s' "$f" | sed 's|src/build/||; s|/|-|g')"; fi
  done
  say "결과·로그: $to"
}

# ------------------------------------------------------------------ 자식 프로그램 실행

# 비운 환경에서 이 스크립트의 내부 명령으로 바뀐다(exec) — ( ) 안에서 부른다. 비밀번호는 표준 입력으로만
clean_env() {
  exec env -i HOME="$HOME" PATH="$PATH" LANG="${LANG:-ko_KR.UTF-8}" ${JAVA_HOME:+JAVA_HOME="$JAVA_HOME"} \
    QA_DIR="$DIR" QA_MYSQL_PORT="$MYSQL_PORT" QA_REDIS_PORT="$REDIS_PORT" /bin/bash "$SELF" "$@"
}

connection_env() { # $1 = DB 이름, $2 = DB 계정 (없으면 root)
  local pw
  IFS= read -r pw
  [ -n "$pw" ] && [ -n "$QA_MYSQL_PORT" ] && [ -n "$QA_REDIS_PORT" ] || fail "전용 주소가 없습니다"
  export SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:$QA_MYSQL_PORT/$1?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&useUnicode=true&connectionTimeZone=Asia/Seoul&preserveInstants=false&sessionVariables=time_zone='%2B09:00'"
  export SPRING_DATASOURCE_USERNAME="${2:-root}" SPRING_DATASOURCE_PASSWORD="$pw"
  export SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT="$QA_REDIS_PORT" SPRING_DATA_REDIS_PASSWORD="$pw"
}

run_server() {
  connection_env jp_qa
  export SPRING_PROFILES_ACTIVE=local JP_ADMIN_EMAIL=qa-admin@example.com JP_WEB_BASE_URL=http://localhost:3000
  export SERVER_ADDRESS=127.0.0.1 SERVER_PORT="$SERVER_PORT"
  export MANAGEMENT_SERVER_ADDRESS=127.0.0.1 JP_MANAGEMENT_PORT="$MANAGEMENT_PORT"
  cd "$QA_DIR/server" # .env와 logs/는 실행한 폴더 기준이다
  exec java -jar "$1" < /dev/null
}

# 권한 확인용 서버 (#507). 배포 순서 그대로: jp_migrate로 켜면 마이그레이션, jp_app으로 켜면 Flyway 없이
run_grant_server() { # $1 = jar, $2 = jp_migrate | jp_app
  connection_env jp "$2"
  SPRING_DATASOURCE_URL="${SPRING_DATASOURCE_URL/createDatabaseIfNotExist=true&/}" # jp_app에는 스키마를 만들 권한이 없다
  [ "$2" = jp_migrate ] || export SPRING_FLYWAY_ENABLED=false
  export APP_AUTH_HIBP_ENABLED=false # 외부 서비스에 묻지 않는다
  if [ "$2" = jp_app ]; then # 앱의 정리 작업이 실제로 프로시저를 부르는지 — 05:10을 기다리지 않고 2초마다
    export APP_RETENTION_AUDIT_LOGS_ENABLED=true APP_RETENTION_AUDIT_LOGS_CRON='*/2 * * * * *'
  fi
  export SPRING_PROFILES_ACTIVE=local JP_ADMIN_EMAIL=qa-admin@example.com JP_WEB_BASE_URL=http://localhost:3000
  export SERVER_ADDRESS=127.0.0.1 SERVER_PORT="$GRANT_SERVER_PORT"
  export MANAGEMENT_SERVER_ADDRESS=127.0.0.1 JP_MANAGEMENT_PORT="$GRANT_MANAGEMENT_PORT"
  cd "$QA_DIR/server"
  exec java -jar "$1" < /dev/null
}

run_gradle_test() {
  connection_env jp_test
  cd "$QA_DIR/src"
  exec ./gradlew test --offline --no-daemon --continue "-PopenapiSpec=$QA_DIR/spec/08-openapi.yaml" < /dev/null
}

run_gradle_jar() {
  cd "$QA_DIR/src"
  exec ./gradlew bootJar --offline --no-daemon "-PopenapiSpec=$QA_DIR/spec/08-openapi.yaml" < /dev/null
}

# ------------------------------------------------------------------ DB 권한 확인 (#507) — 이 스크립트가 만든 임시 MySQL에만

# 권한 SQL 파일 하나를 root로 실행. 비밀번호 자리표시자는 이번 실행의 값으로 채워 표준 입력으로만 넘긴다
apply_grants() { # $1 = db/grants의 파일 이름
  local sql app='${JP_APP_DB_PASSWORD}' migrate='${JP_MIGRATE_DB_PASSWORD}'
  is_ours "$DB" || fail "권한을 적용할 임시 MySQL이 없습니다"
  sql="$(cat "$DIR/src/db/grants/$1")" || fail "권한 파일 $1 이 없습니다"
  sql="${sql//"$app"/$PW}"
  sql="${sql//"$migrate"/$PW}"
  # shellcheck disable=SC2016
  printf '%s\n' "$sql" | docker exec -i "$(cid "$DB")" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -h127.0.0.1 -uroot' > "$DIR/grants.out" 2>&1 \
    || fail "권한 SQL $1 실행 실패: $(grep -m1 ERROR "$DIR/grants.out" | cut -c1-200 || true)"
}

query_as() { # $1 = 계정, $2 = SQL
  # shellcheck disable=SC2016
  docker exec "$(cid "$DB")" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -h127.0.0.1 -u"$1" -N -B -e "$2"' sh "$1" "$2"
}

# 정해진 오류 번호(기본 1142 = 권한 없음)로 막혀야 한다. 다른 오류로 실패한 것은 막힌 것으로 치지 않는다
app_denied() { # $1 = SQL, $2 = 오류 번호
  local out
  if out="$(query_as jp_app "$1" 2>&1)"; then fail "jp_app에게 막혀야 하는데 됐습니다: $1"; fi
  case "$out" in
    *"ERROR ${2:-1142} "*) ;;
    *) fail "권한이 아닌 다른 이유로 실패했습니다: $1" ;;
  esac
}

app_allowed() {
  query_as jp_app "$1" >/dev/null 2>&1 || fail "jp_app이 할 수 있어야 하는데 막혔습니다: $1"
}

# 권한만 보는 문장(바꾸는 행 0개)으로 모든 서비스 테이블을 훑고, 감사 기록은 진짜 행으로 확인한다
check_app_privileges() {
  local tables table id columns count=0
  # 계산 열(GENERATED)은 INSERT에 쓸 수 없어 뺀다. 첫 칸 = 고쳐 볼 열
  tables="$(mysql_query "SET SESSION group_concat_max_len = 100000; SELECT c.table_name, SUBSTRING_INDEX(GROUP_CONCAT(c.column_name ORDER BY c.ordinal_position), ',', 1), GROUP_CONCAT(CONCAT('\`', c.column_name, '\`') ORDER BY c.ordinal_position) FROM information_schema.columns c JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name WHERE c.table_schema = 'jp' AND t.table_type = 'BASE TABLE' AND c.generation_expression = '' AND c.table_name NOT IN ('audit_logs', 'flyway_schema_history') GROUP BY c.table_name")"
  while IFS=$'\t' read -r table id columns; do
    [ -n "$columns" ] || fail "테이블 목록을 읽지 못했습니다"
    app_allowed "SELECT 1 FROM jp.$table LIMIT 0"
    app_allowed "INSERT INTO jp.$table ($columns) SELECT $columns FROM jp.$table WHERE 1 = 0"
    app_allowed "UPDATE jp.$table SET $id = $id WHERE 1 = 0"
    app_allowed "DELETE FROM jp.$table WHERE 1 = 0"
    count=$((count + 1))
  done <<< "$tables"

  app_allowed "INSERT INTO jp.audit_logs (actor, event) VALUES ('SYSTEM', 'QA_GRANT_CHECK')"
  app_allowed "SELECT event FROM jp.audit_logs WHERE event = 'QA_GRANT_CHECK'"
  app_denied "UPDATE jp.audit_logs SET event = 'CHANGED' WHERE event = 'QA_GRANT_CHECK'"
  app_denied "DELETE FROM jp.audit_logs WHERE event = 'QA_GRANT_CHECK'"
  app_denied "TRUNCATE TABLE jp.audit_logs"
  app_denied "DROP TABLE jp.audit_logs"
  app_denied "SELECT 1 FROM jp.flyway_schema_history LIMIT 0"
  say "  jp_app: 테이블 ${count}개 읽기·쓰기·지우기 됨, audit_logs는 추가·조회만 됨 (수정·삭제·비우기 거부)"
}

# ---- 1년 지난 감사 기록 정리 (D-144, #508)

# 방금 것, 1년에서 1시간 모자란 것(남아야 함), 1년을 1시간 넘긴 것(지워져야 함) 한 행씩
seed_audit_rows() {
  mysql_query "SET SESSION time_zone = '+09:00'; DELETE FROM jp.audit_logs WHERE event LIKE 'QA_PURGE%'; INSERT INTO jp.audit_logs (actor, event, created_at) VALUES ('SYSTEM', 'QA_PURGE_NEW', SYSDATE()), ('SYSTEM', 'QA_PURGE_KEEP', SYSDATE() - INTERVAL 1 YEAR + INTERVAL 1 HOUR), ('SYSTEM', 'QA_PURGE_OLD', SYSDATE() - INTERVAL 1 YEAR - INTERVAL 1 HOUR)" \
    || fail "시험용 감사 기록을 넣지 못했습니다"
}
audit_rows_left() { mysql_query "SELECT GROUP_CONCAT(event ORDER BY event) FROM jp.audit_logs WHERE event LIKE 'QA_PURGE%'"; }
only_old_purged() { [ "$(audit_rows_left)" = "QA_PURGE_KEEP,QA_PURGE_NEW" ]; }

check_audit_purge() {
  local call="CALL jp.purge_old_audit_logs()" future="SET timestamp = UNIX_TIMESTAMP() + 315360000" trick deleted
  [ "$(mysql_query "SELECT CONCAT(u.account_locked, ' ', r.security_type) FROM mysql.user u JOIN information_schema.routines r ON r.definer = CONCAT(u.user, '@', u.host) WHERE r.routine_schema = 'jp' AND r.routine_name = 'purge_old_audit_logs'")" = "Y DEFINER" ] \
    || fail "정리 프로시저의 주인이 잠긴 계정이 아닙니다"
  # 속이기가 진짜로 먹는 조건인지 먼저 본다 — 아니면 아래 시험이 아무것도 증명하지 못한다
  [ "$(query_as jp_app "$future; SELECT YEAR(NOW()) > YEAR(SYSDATE()) + 5")" = 1 ] || fail "SET timestamp로 NOW()가 바뀌지 않아 시각 속이기를 시험할 수 없습니다"

  # 10년 뒤인 척, 1970년인 척, 시간대를 양쪽 끝으로, 둘 다
  for trick in "" "$future; " "SET timestamp = 1; " "SET time_zone = '+14:00'; " "SET time_zone = '-13:59'; " "$future, time_zone = '+14:00'; "; do
    seed_audit_rows
    deleted="$(query_as jp_app "$trick$call" 2>&1)" || fail "정리 프로시저 실행 실패 [${trick}]: $(printf '%s' "$deleted" | cut -c1-200)"
    [ "$deleted" = 1 ] || fail "정리 프로시저가 1행이 아니라 '$deleted'행을 지웠습니다 [${trick}]"
    only_old_purged || fail "정리 뒤 남은 기록이 다릅니다 (1년이 안 된 기록이 지워졌거나 지난 기록이 남음) [${trick}]"
  done
  [ "$(query_as jp_app "SET time_zone = '+14:00'; $call; SELECT @@SESSION.time_zone" | tail -1)" = "+14:00" ] || fail "정리 프로시저가 연결의 시간대를 되돌리지 않았습니다"

  app_denied "CALL jp.purge_old_audit_logs(1)" 1318
  app_denied "ALTER PROCEDURE jp.purge_old_audit_logs SQL SECURITY INVOKER" 1370
  app_denied "DROP PROCEDURE jp.purge_old_audit_logs" 1370
  app_denied "CREATE PROCEDURE jp.qa_other() SELECT 1" 1044
  app_denied "DELETE FROM jp.audit_logs WHERE created_at < '2000-01-01'"

  mysql_query "SET SESSION cte_max_recursion_depth = 2000; INSERT INTO jp.audit_logs (actor, event, created_at) WITH RECURSIVE n (i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 1001) SELECT 'SYSTEM', 'QA_PURGE_OLD', '2020-01-01' FROM n" \
    || fail "시험용 감사 기록 1001행을 넣지 못했습니다"
  [ "$(query_as jp_app "$call")" = 1000 ] && [ "$(query_as jp_app "$call")" = 1 ] || fail "정리 프로시저가 1000행씩 지우지 않습니다"

  # 사고 때 멈추기 → 다시 켜기 (db/grants/README.md)
  mysql_query "REVOKE EXECUTE ON PROCEDURE jp.purge_old_audit_logs FROM 'jp_app'@'%'" || fail "실행 권한을 거두지 못했습니다"
  app_denied "$call" 1370
  mysql_query "GRANT EXECUTE ON PROCEDURE jp.purge_old_audit_logs TO 'jp_app'@'%'" || fail "실행 권한을 돌려주지 못했습니다"
  app_allowed "$call"
  say "  정리 프로시저: 시각·시간대를 속여도 1년 지난 것만 지우고 최근 기록은 남음, 권한을 거두면 멈춤"
}

# SYSDATE()까지 속일 수 있게 켠 MySQL에서는 프로시저가 지우지 않고 멈춰야 한다 (#512). 포트를 열지 않고 확인이 끝나면 바로 지운다
check_sysdate_is_now() {
  local call="CALL jp.purge_old_audit_logs()" trick
  MYSQL_ROOT_PASSWORD="$PW" docker run -d --pull=never --cidfile "$DIR/mysql-sysdate.cid" --label "$LABEL=$RUN_ID" \
    --tmpfs /var/lib/mysql:size=1g -e MYSQL_ROOT_PASSWORD "$MYSQL_IMAGE" --sysdate-is-now >/dev/null
  verify_container mysql-sysdate
  DB=mysql-sysdate
  wait_for "sysdate-is-now MySQL" mysql_ready
  # 프로시저가 쓰는 칸만 있는 표
  mysql_query "CREATE DATABASE jp; CREATE TABLE jp.audit_logs (audit_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, actor VARCHAR(10) NOT NULL, event VARCHAR(30) NOT NULL, created_at DATETIME NOT NULL)" \
    || fail "sysdate-is-now 시험용 표를 만들지 못했습니다"
  apply_grants 10-accounts.sql
  apply_grants 40-audit-purge.sql
  [ "$(query_as jp_app "SET timestamp = 1; SELECT YEAR(SYSDATE()) < 2000")" = 1 ] || fail "--sysdate-is-now가 켜지지 않아 시험할 수 없습니다"
  seed_audit_rows
  for trick in "" "SET timestamp = UNIX_TIMESTAMP() + 315360000; "; do
    app_denied "$trick$call" 1644 # 프로시저가 스스로 멈춘 오류
  done
  [ "$(audit_rows_left)" = "QA_PURGE_KEEP,QA_PURGE_NEW,QA_PURGE_OLD" ] || fail "sysdate-is-now로 켠 MySQL에서 감사 기록이 지워졌습니다"
  DB=mysql
  remove_container mysql-sysdate
  rm -f -- "$DIR/mysql-sysdate.cid"
  say "  sysdate-is-now로 켠 MySQL: 지우지 않고 멈춤"
}

start_grant_server() { # $1 = 계정
  rm -f -- "$DIR/server.pid"
  ( clean_env __grant_server "$DIR/server/app.jar" "$1" ) < <(printf '%s\n' "$PW") >> "$DIR/server/server.log" 2>&1 &
  printf '%s\n' "$!" > "$DIR/server.pid"
  wait_for "$1 서버" server_ready
  [ "$(mysql_query "SELECT COUNT(*) FROM information_schema.processlist WHERE user = '$1'")" -gt 0 ] || fail "서버가 $1 계정으로 연결하지 않았습니다"
}

# 본문은 표준 입력, CSRF 토큰과 확인표는 파일로 — 명령 인자에 비밀번호·토큰이 보이지 않게. 응답 본문은 http-body에. -q: 사용자 .curlrc를 읽지 않는다
http() { # $1 = 메서드, $2 = 경로, $3 = 기대하는 상태 코드, $4 = 본문
  local code
  printf 'X-XSRF-TOKEN: %s\n' "$(awk '$6 == "__Host-XSRF-TOKEN" { print $7 }' "$DIR/cookies" 2>/dev/null)" > "$DIR/headers"
  [ -z "$TICKET" ] || printf 'X-JP-Account-Ticket: %s\n' "$TICKET" >> "$DIR/headers"
  code="$(printf '%s' "${4:-}" | curl -q -sS --noproxy '*' --max-time 20 -o "$DIR/http-body" -w '%{http_code}' -b "$DIR/cookies" -c "$DIR/cookies" \
    -H "@$DIR/headers" -H 'Content-Type: application/json' -X "$1" --data-binary @- "http://127.0.0.1:$SERVER_PORT/api/v1$2")" \
    || fail "$1 $2 요청을 보내지 못했습니다"
  [ "$code" = "$3" ] || fail "$1 $2 응답이 $code 입니다 ($3 이어야 함)"
}
write() { http GET /auth/csrf 204; http "$@"; } # 로그인하면 CSRF 토큰이 바뀌므로 매번 새로 받는다

# 앱으로 가입 → 인증 → 로그인 → 확인표 → 메모 → 재인증 → 탈퇴 (가짜 회원)
check_app_flow() {
  local email=qa-grant@example.com password token
  password="$(openssl rand -hex 16)"
  : > "$DIR/cookies"
  write POST /auth/signup 202 "{\"email\":\"$email\",\"password\":\"$password\",\"name\":\"QA\",\"ageOver14\":true}"
  token="$(sed -n 's/.*\/signup\/verify?token=\([A-Za-z0-9_-]*\).*/\1/p' "$DIR/server/logs/fake-mail.log" | tail -1)"
  [ -n "$token" ] || fail "가짜 메일에서 가입 인증 링크를 찾지 못했습니다"
  write POST /auth/signup/verify 201 "{\"token\":\"$token\"}"
  write POST /auth/login 200 "{\"email\":\"$email\",\"password\":\"$password\"}"
  write POST /memos 428 '{"title":"QA","content":"QA"}' # 로컬 기본 설정에서 확인표가 없으면 막힌다 (#539)
  http GET /me 200
  TICKET="$(sed -n 's/.*"accountTicket":"\([A-Za-z0-9_-]*\)".*/\1/p' "$DIR/http-body")"
  [ -n "$TICKET" ] || fail "GET /me에서 확인표를 받지 못했습니다"
  write POST /memos 201 '{"title":"QA","content":"QA"}'
  write POST /me/reauth 204 "{\"password\":\"$password\"}"
  write DELETE /me 204
  [ "$(mysql_query "SELECT COUNT(*) FROM jp.users WHERE email = '$email'")" = 0 ] || fail "탈퇴한 회원이 남아 있습니다"
  [ "$(mysql_query "SELECT COUNT(DISTINCT event) FROM jp.audit_logs WHERE event IN ('SIGNUP_COMPLETED', 'LOGIN', 'ACCOUNT_DELETED')")" = 3 ] \
    || fail "가입·로그인·탈퇴 감사 기록이 빠졌습니다"
  say "  앱을 jp_app으로: 가입·로그인·메모·탈퇴 됨, 확인표 없는 저장은 428, 감사 기록 남음"
}

# db/grants/README.md의 배포 순서를 그대로 밟는다
check_grants() {
  local files
  say "DB 권한 확인 중"
  SERVER_PORT="$GRANT_SERVER_PORT"
  mkdir "$DIR/server"
  ( clean_env __jar ) > "$DIR/server/server.log" 2>&1 || fail "빌드 실패"
  take_jar
  mysql_query "CREATE DATABASE jp CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci" || fail "jp 스키마를 만들지 못했습니다"
  apply_grants 10-accounts.sql
  apply_grants 20-jp-migrate.sql
  start_grant_server jp_migrate
  stop_server
  files="$(find "$DIR/src/src/main/resources/db/migration" -name 'V*.sql' | wc -l | tr -d ' ')"
  # 성공한 것이 파일 수와 같고, 실패하거나 다른 계정이 한 것이 없어야 한다
  [ "$(mysql_query "SELECT CONCAT(COALESCE(SUM(success = 1 AND installed_by = 'jp_migrate'), 0), ' ', COALESCE(SUM(success = 0 OR installed_by <> 'jp_migrate'), 0)) FROM jp.flyway_schema_history WHERE version IS NOT NULL")" = "$files 0" ] \
    || fail "jp_migrate로 마이그레이션이 끝까지 되지 않았습니다"
  say "  jp_migrate: 마이그레이션 ${files}개 됨"
  apply_grants 30-jp-app.sql
  check_app_privileges
  apply_grants 40-audit-purge.sql
  check_audit_purge
  check_sysdate_is_now
  start_grant_server jp_app
  check_app_flow
  seed_audit_rows
  wait_for "앱의 감사 기록 정리" only_old_purged
  say "  앱의 정리 작업: 1년 지난 기록만 지움"
  stop_server
  say "DB 권한 확인 통과"
}

# ------------------------------------------------------------------ 명령

take_jar() { # 빌드한 jar 하나를 $DIR/server/app.jar로
  local jars=("$DIR"/src/build/libs/*-SNAPSHOT.jar)
  [ "${#jars[@]}" -eq 1 ] && [ -f "${jars[0]}" ] || fail "실행할 jar 하나를 찾지 못했습니다"
  mv "${jars[0]}" "$DIR/server/app.jar"
}

port_free() {
  if lsof -nP -iTCP:"$1" -sTCP:LISTEN >/dev/null 2>&1; then fail "포트 $1 을 다른 프로그램이 쓰고 있습니다"; fi
}

server_ready() {
  server_alive || fail "서버가 켜지다 멈췄습니다. 아래 결과 폴더의 server.log를 보세요"
  curl -fsS -o /dev/null --max-time 3 "http://127.0.0.1:$SERVER_PORT/api/v1/health" 2>/dev/null
}

up() {
  port_free "$SERVER_PORT"
  port_free "$MANAGEMENT_PORT"
  trap cleanup_on_exit EXIT
  trap 'exit 130' INT TERM
  prepare up
  unpack_source
  mkdir "$DIR/server"
  say "서버 빌드 중"
  ( clean_env __jar ) > "$DIR/server/server.log" 2>&1 || fail "빌드 실패"
  take_jar

  start_containers
  # exec로만 이어지므로 $!가 서버(java)의 PID다. jar 경로를 인자로도 넘겨 어느 단계에서든 우리 서버인지 알아본다
  trap '' HUP
  ( clean_env __server "$DIR/server/app.jar" ) < <(printf '%s\n' "$PW") >> "$DIR/server/server.log" 2>&1 &
  printf '%s\n' "$!" > "$DIR/server.pid"
  wait_for "서버" server_ready
  local applied
  applied="$(mysql_query "SELECT CONCAT(COUNT(*), '개, 마지막 V', MAX(CAST(version AS UNSIGNED)), ', 실패 ', SUM(success = 0)) FROM jp_qa.flyway_schema_history")"
  trap - EXIT INT TERM
  rm -f -- "$DIR/owner.pid"
  say "마이그레이션: $applied"
  say ""
  say "켜졌습니다."
  say "  BE        http://127.0.0.1:$SERVER_PORT"
  say "  FE 실행   API_PROXY_TARGET=http://127.0.0.1:$SERVER_PORT npm run dev   (j-planner-fe에서, 3000번이 비어 있을 때)"
  say "  가짜 메일 $DIR/server/logs/fake-mail.log"
  say "  서버 로그 $DIR/server/server.log"
  say "  끄기      $SELF down"
}

run_test() {
  port_free "$GRANT_SERVER_PORT"
  port_free "$GRANT_MANAGEMENT_PORT"
  trap cleanup_on_exit EXIT
  trap 'exit 130' INT TERM
  prepare test
  unpack_source
  start_containers
  say "전체 테스트 중"
  local code=0
  printf '%s\n' "$PW" | ( clean_env __test ) > "$DIR/test.log" 2>&1 || code=$?
  grep -E 'BUILD (SUCCESSFUL|FAILED)|tests completed' "$DIR/test.log" || true
  if [ "$code" -eq 0 ]; then say "전체 테스트 통과"; else say "전체 테스트 실패 (test.log 확인)"; fi
  check_grants
  [ "$code" -eq 0 ] || fail "전체 테스트가 실패했습니다"
}

down() {
  local kind found=0
  for kind in up test; do
    [ -e "$ROOT/$kind" ] || continue
    found=1
    DIR="$ROOT/$kind"
    if [ -s "$DIR/owner.pid" ] && kill -0 "$(cat "$DIR/owner.pid")" 2>/dev/null; then
      fail "'$kind'가 아직 실행 중입니다. 멈추려면 그 창에서 Ctrl+C를 누르세요 (스스로 정리합니다)"
    fi
    ( teardown ) || exit 1
    say "$kind: 만든 컨테이너와 임시 폴더를 지웠습니다"
  done
  [ "$found" -eq 1 ] || say "지울 것이 없습니다"
}

case "${1:-}" in
  up) up ;;
  test) run_test ;;
  stop-check)
    # shellcheck source=ops/qa-env/stop-check.sh
    . "$(dirname "$SELF")/stop-check.sh"
    run_stop_check ;;
  down) down ;;
  __server) run_server "$2" ;;
  __grant_server) run_grant_server "$2" "$3" ;;
  __test) run_gradle_test ;;
  __jar) run_gradle_jar ;;
  *) sed -n '2,7p' "$0"; exit 2 ;;
esac
