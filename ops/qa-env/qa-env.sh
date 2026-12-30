#!/bin/bash
# 격리 검수 환경 켜기·테스트·끄기 (#489). 설명과 사용법은 같은 폴더의 README.md
#
#   qa-env.sh up     전용 MySQL·Redis + BE main 서버 (127.0.0.1:18080)
#   qa-env.sh test   따로 만든 임시 MySQL·Redis에서 전체 테스트, 끝나면 스스로 지움
#   qa-env.sh down   위 둘이 만들어 남아 있는 것만 지움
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
WAIT_SECONDS="${JP_QA_WAIT_SECONDS:-180}"

DIR=""          # 이번 실행의 폴더: $ROOT/up 또는 $ROOT/test
PW=""           # 이번 실행의 비밀번호 (이 셸 안에만)
MYSQL_PORT=""
REDIS_PORT=""

say() { printf '%s\n' "$*"; }
fail() { printf '멈춤: %s\n' "$*" >&2; exit 1; }

# ------------------------------------------------------------------ 준비

prepare() { # $1 = up | test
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
  for kind in mysql redis; do
    is_ours "$kind" || fail "방금 만든 $kind 컨테이너를 확인하지 못했습니다"
    [ -z "$(docker container inspect -f '{{range .Mounts}}{{if ne .Type "tmpfs"}}{{.Type}} {{end}}{{end}}' "$(cid "$kind")")" ] \
      || fail "$kind 컨테이너에 볼륨이나 폴더가 연결돼 있습니다"
  done
  MYSQL_PORT="$(own_port mysql 3306)" || exit 1
  REDIS_PORT="$(own_port redis 6379)" || exit 1

  wait_for "MySQL" mysql_ready
  wait_for "Redis" redis_ready
  local databases
  databases="$(mysql_query "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name NOT IN ('information_schema','mysql','performance_schema','sys')")"
  [ "$databases" = 0 ] || fail "새 MySQL이 비어 있지 않습니다"
  say "전용 MySQL 127.0.0.1:$MYSQL_PORT, Redis 127.0.0.1:$REDIS_PORT (메모리 저장, 빈 DB 확인)"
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
  docker exec "$(cid mysql)" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -h127.0.0.1 -uroot -N -B -e "$1"' sh "$1"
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

connection_env() { # $1 = DB 이름
  local pw
  IFS= read -r pw
  [ -n "$pw" ] && [ -n "$QA_MYSQL_PORT" ] && [ -n "$QA_REDIS_PORT" ] || fail "전용 주소가 없습니다"
  export SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:$QA_MYSQL_PORT/$1?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&useUnicode=true&connectionTimeZone=Asia/Seoul&preserveInstants=false&sessionVariables=time_zone='%2B09:00'"
  export SPRING_DATASOURCE_USERNAME=root SPRING_DATASOURCE_PASSWORD="$pw"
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

run_gradle_test() {
  connection_env jp_test
  cd "$QA_DIR/src"
  exec ./gradlew test --offline --no-daemon --continue "-PopenapiSpec=$QA_DIR/spec/08-openapi.yaml" < /dev/null
}

run_gradle_jar() {
  cd "$QA_DIR/src"
  exec ./gradlew bootJar --offline --no-daemon "-PopenapiSpec=$QA_DIR/spec/08-openapi.yaml" < /dev/null
}

# ------------------------------------------------------------------ 명령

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
  local jars=("$DIR"/src/build/libs/*-SNAPSHOT.jar)
  [ "${#jars[@]}" -eq 1 ] && [ -f "${jars[0]}" ] || fail "실행할 jar 하나를 찾지 못했습니다"
  mv "${jars[0]}" "$DIR/server/app.jar"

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
  trap cleanup_on_exit EXIT
  trap 'exit 130' INT TERM
  prepare test
  unpack_source
  start_containers
  say "전체 테스트 중"
  local code=0
  printf '%s\n' "$PW" | ( clean_env __test ) > "$DIR/test.log" 2>&1 || code=$?
  grep -E 'BUILD (SUCCESSFUL|FAILED)|tests completed' "$DIR/test.log" || true
  [ "$code" -eq 0 ] || fail "테스트 실패 (test.log 확인)"
  say "전체 테스트 통과"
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
  down) down ;;
  __server) run_server "$2" ;;
  __test) run_gradle_test ;;
  __jar) run_gradle_jar ;;
  *) sed -n '2,6p' "$0"; exit 2 ;;
esac
