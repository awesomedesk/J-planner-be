#!/bin/bash
# qa-env.sh 모의 검증 (#489). 진짜 Docker·Gradle·서버·DB·Redis를 쓰지 않는다:
# 임시 HOME과 임시 저장소를 만들고, docker·java·curl·lsof와 gradlew를 가짜로 바꿔 끝까지 돌린다.
#   mock-test.sh          모두 (서로 상관없는 묶음 6개를 동시에, 묶음마다 임시 폴더가 따로)
#   mock-test.sh <묶음>   하나만: up test grants purge address failure
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
PARTS="up test grants purge address failure"
if [ $# -eq 0 ]; then
  OUT="$(mktemp -d "${TMPDIR:-/tmp}/qa-env-mock-out.XXXXXX")"
  trap 'rm -rf -- "${OUT:?}"' EXIT
  for part in $PARTS; do "$HERE/mock-test.sh" "$part" > "$OUT/$part" 2>&1 & done
  wait
  passed=0; failed=0
  for part in $PARTS; do
    result="$(sed -n 's/^모의 검증: 통과 \([0-9]*\), 실패 \([0-9]*\)$/\1 \2/p' "$OUT/$part")"
    if [ -z "$result" ]; then echo "[$part] 끝까지 돌지 못했습니다"; result="0 1"; fi # 묶음이 중간에 죽은 것도 실패
    passed=$((passed + ${result% *})); failed=$((failed + ${result#* }))
    grep -v '^모의 검증:' "$OUT/$part" | sed "s/^/[$part] /"
  done
  echo "모의 검증: 통과 $passed, 실패 $failed"
  [ "$failed" -eq 0 ]; exit
fi
case " $PARTS " in *" $1 "*) PART="$1" ;; *) echo "묶음: $PARTS" >&2; exit 2 ;; esac
T="$(mktemp -d "${TMPDIR:-/tmp}/qa-env-mock.XXXXXX")"
trap 'pkill -P $$ 2>/dev/null; rm -rf -- "${T:?}"' EXIT
mkdir -p "$T/bin" "$T/repo/J-planner-BE/ops/qa-env" "$T/repo/j-planner-product"
export MOCK="$T/mock"
BE="$T/repo/J-planner-BE"
GIT=(git -c user.name=mock -c user.email=mock@example.com -c commit.gpgsign=false)

# ---- 가짜 프로그램
cat > "$T/bin/docker" <<'D'
#!/bin/bash
# 컨테이너 하나 = $MOCK/c/<id>/ 폴더 (label, port, image)
printf '%s\n' "$*" >> "$MOCK/docker.log"
case "$1" in
  image) [ ! -e "$MOCK/no-image" ]; exit ;;
  run)
    shift; id="$(openssl rand -hex 32)"; args="$*"
    while [ $# -gt 0 ]; do
      case "$1" in
        --cidfile) cidfile="$2"; shift ;;
        --label) label="${2#*=}"; shift ;;
        -p) inner="${2##*:}"; shift ;;
        -e) env_name="$2"; shift ;;
      esac
      shift
    done
    if [ "$inner" = 6379 ] && [ -e "$MOCK/redis-run-fails" ]; then echo "mock: run failed" >&2; exit 125; fi
    [ -n "${!env_name:-}" ] || { echo "mock: 비밀번호 환경 변수 없음" >&2; exit 1; }
    printf '%s\n' "${!env_name}" >> "$MOCK/passwords"
    mkdir -p "$MOCK/c/$id"; echo "$label" > "$MOCK/c/$id/label"; echo "$inner" > "$MOCK/c/$id/inner"
    case "$args" in *--sysdate-is-now*) touch "$MOCK/c/$id/sysdate" ;; esac
    printf '%s' "$id" > "$cidfile"; echo "$id" ;;
  port)
    inner="$(cat "$MOCK/c/$2/inner")"
    if [ -e "$MOCK/port-$inner" ]; then cat "$MOCK/port-$inner"; else echo "127.0.0.1:5$inner"; fi ;;
  container) # inspect -f FORMAT ID
    [ ! -e "$MOCK/daemon-down" ] || { echo "Cannot connect to the Docker daemon" >&2; exit 1; }
    id="$5"; [ -d "$MOCK/c/$id" ] || { echo "Error response from daemon: No such container: $id" >&2; exit 1; }
    case "$4" in
      *Mounts*) cat "$MOCK/mounts" 2>/dev/null || true ;;
      *) echo "$id $(cat "$MOCK/c/$id/label")" ;;
    esac ;;
  exec)
    if [ "$2" = -i ]; then # 권한 SQL은 표준 입력으로
      [ -d "$MOCK/c/$3" ] || exit 1
      cat >> "$MOCK/grants.sql"; echo "--끝" >> "$MOCK/grants.sql"
      [ ! -e "$MOCK/grant-fails" ] || exit 1
      exit 0
    fi
    [ -d "$MOCK/c/$2" ] || exit 1
    if [ -e "$MOCK/c/$2/sysdate" ]; then # --sysdate-is-now로 켠 MySQL (#512)
      case "$*" in
        *"YEAR(SYSDATE()) < 2000"*) cat "$MOCK/sysdate-option-off" 2>/dev/null || echo 1; exit ;;
        *"CALL jp.purge_old_audit_logs()"*)
          [ ! -e "$MOCK/sysdate-purges" ] || { echo 1; exit 0; }
          echo "ERROR 1644 (45000) at line 1" >&2; exit 1 ;;
        *"GROUP_CONCAT(event"*) cat "$MOCK/sysdate-left" 2>/dev/null || echo "QA_PURGE_KEEP,QA_PURGE_NEW,QA_PURGE_OLD"; exit ;;
      esac
    fi
    case "$*" in
      *"sh jp_app "*)
        case "$*" in
          *"SELECT YEAR(NOW())"*) cat "$MOCK/now-not-spoofed" 2>/dev/null || echo 1 ;;
          *"purge_old_audit_logs(1)"*) echo "ERROR 1318 (42000)" >&2; exit 1 ;;
          *"DROP PROCEDURE"*|*"ALTER PROCEDURE"*) echo "ERROR 1370 (42000)" >&2; exit 1 ;;
          *"CREATE PROCEDURE"*) echo "ERROR 1044 (42000)" >&2; exit 1 ;;
          *"CALL jp.purge_old_audit_logs()"*)
            if [ -e "$MOCK/revoked" ] && [ ! -e "$MOCK/hold-ignored" ]; then echo "ERROR 1370 (42000)" >&2; exit 1; fi
            if [ -e "$MOCK/batch" ]; then rm "$MOCK/batch"; echo 1000; else echo 1; fi
            case "$*" in *"SELECT @@SESSION.time_zone"*) echo "+14:00" ;; esac ;;
          *"UPDATE jp.audit_logs"*|*"DELETE FROM jp.audit_logs"*|*"TRUNCATE"*|*"DROP TABLE"*|*"flyway_schema_history"*)
            [ ! -e "$MOCK/audit-writable" ] || exit 0
            [ ! -e "$MOCK/other-error" ] || { echo "ERROR 2003 (HY000): Can't connect" >&2; exit 1; }
            echo "ERROR 1142 (42000) at line 1: command denied to user 'jp_app'" >&2; exit 1 ;;
          *"DELETE FROM jp.todos"*) [ ! -e "$MOCK/todos-denied" ] || { echo "ERROR 1142 (42000)" >&2; exit 1; } ;;
        esac ;;
      *"FROM information_schema.columns"*) printf 'todos\ttodo_id\t`todo_id`,`title`\nusers\tuser_id\t`user_id`,`email`\n' ;;
      *"installed_by"*) cat "$MOCK/installed" 2>/dev/null || echo "$(find "$HOME/.jp-qa/test/src/src/main/resources/db/migration" -name 'V*.sql' | wc -l | tr -d ' ') 0" ;;
      *processlist*) echo 3 ;;
      *"account_locked"*) cat "$MOCK/unlocked" 2>/dev/null || echo "Y DEFINER" ;;
      *"WITH RECURSIVE"*) touch "$MOCK/batch" ;;
      *"REVOKE EXECUTE"*) touch "$MOCK/revoked" ;;
      *"GRANT EXECUTE"*) rm "$MOCK/revoked" ;;
      *"GROUP_CONCAT(event"*) cat "$MOCK/purge-left" 2>/dev/null || echo "QA_PURGE_KEEP,QA_PURGE_NEW" ;;
      *"COUNT(DISTINCT event)"*) cat "$MOCK/events" 2>/dev/null || echo 3 ;;
      *"FROM jp.users"*) echo 0 ;;
      *"redis-cli ping"*) echo PONG ;;
      *schemata*) cat "$MOCK/databases" 2>/dev/null || echo 0 ;;
      *flyway_schema_history*) echo "13개, 마지막 V13, 실패 0" ;;
      *"SELECT 1"*) echo 1 ;;
    esac ;;
  rm)
    [ "$2 $3" = "-f -v" ] && [ $# -eq 4 ] || exit 1
    [ ! -e "$MOCK/rm-fails" ] || exit 1
    rm -r "$MOCK/c/$4" ;;
  *) echo "mock: 모르는 명령 $*" >&2; exit 1 ;;
esac
D
cat > "$T/bin/java" <<'D'
#!/bin/bash
[ "$1" = -version ] && { echo 'openjdk version "25.0.5" 2026-10-20' >&2; exit 0; }
dir="$(dirname "$2")/../../../mock"; [ ! -e "$dir/server-dies" ] || exit 1 # 켜졌다는 흔적(.cwd)을 남기기 전에 죽는다
case "$SPRING_DATASOURCE_USERNAME" in root) name=server ;; *) name="server.$SPRING_DATASOURCE_USERNAME" ;; esac
env > "$dir/$name.env"; pwd > "$dir/$name.cwd"
mkdir -p logs; echo 'mock 링크: http://localhost:3000/signup/verify?token=mock-mail-token' > logs/fake-mail.log
trap 'exit 0' TERM
while :; do sleep 0.2; done
D
cat > "$T/bin/curl" <<'D'
#!/bin/bash
# 켜졌는지 확인(health)과, 가입·로그인·탈퇴 요청(-w가 있음)
printf '%s\n' "$*" >> "$MOCK/curl.log"
url="${!#}"
case "$url" in */health) ls "$MOCK"/server*.cwd >/dev/null 2>&1; exit ;; esac
while [ $# -gt 0 ]; do case "$1" in -c) jar="$2" ;; -X) method="$2" ;; -o) out="$2" ;; -H) case "$2" in @*) headers="${2#@}" ;; esac ;; esac; shift; done
printf '127.0.0.1\tFALSE\t/\tTRUE\t0\t__Host-XSRF-TOKEN\tmock-csrf\n' > "$jar"
[ "$method" = GET ] || { cat; echo; } >> "$MOCK/bodies"
[ ! -e "$MOCK/api-fails" ] || { printf 500; exit 0; }
# 진짜 서버처럼: 로그인이 필요한 API는 확인표가 없으면 428 (#539)
case "$method $url" in
  "GET "*"/me") printf '{"email":"qa@example.com","accountTicket":"%s"}' "$(cat "$MOCK/no-ticket" 2>/dev/null || echo mock-ticket)" > "$out"; printf 200; exit 0 ;;
  *"/memos"|*"/me"|*"/me/reauth")
    if [ ! -e "$MOCK/ticket-optional" ] && ! grep -qx 'X-JP-Account-Ticket: mock-ticket' "$headers"; then printf 428; exit 0; fi ;;
esac
case "$method $url" in
  *"/signup") printf 202 ;;
  *"/login") printf 200 ;;
  *"/memos"|*"/signup/verify") printf 201 ;;
  *) printf 204 ;;
esac
D
printf '#!/bin/bash\n[ -e "$MOCK/port-busy" ]\n' > "$T/bin/lsof"
printf '#!/bin/bash\nexec /bin/sleep 0.05\n' > "$T/bin/sleep" # 기다리는 간격만 줄인다 (제한 시간은 그대로)
cat > "$BE/gradlew" <<'D'
#!/bin/bash
mock="$HOME/mock"
env > "$mock/gradle.$1.env"; pwd > "$mock/gradle.$1.cwd"; printf '%s\n' "$*" > "$mock/gradle.$1.args"
ls -a > "$mock/gradle.$1.ls"
case "$1" in
  bootJar) mkdir -p build/libs; echo jar > build/libs/app-1.0-SNAPSHOT.jar ;;
  test)
    mkdir -p build/reports/tests/test build/test-results/test; echo ok > build/reports/tests/test/index.html
    [ ! -e "$mock/test-slow" ] || { touch "$mock/test-started"; /bin/sleep 3; }
    if [ -e "$mock/test-fails" ]; then echo "BUILD FAILED"; exit 1; fi
    echo "BUILD SUCCESSFUL" ;;
esac
D
chmod +x "$T/bin/"* "$BE/gradlew"
cp "$HERE/qa-env.sh" "$BE/ops/qa-env/"
mkdir -p "$BE/db" "$BE/src/main/resources/db"
cp -R "$HERE/../../db/grants" "$BE/db/"
cp -R "$HERE/../../src/main/resources/db/migration" "$BE/src/main/resources/db/"
printf '.env\n' > "$BE/.gitignore"
( cd "$BE" && git init -q -b main && "${GIT[@]}" add -A && "${GIT[@]}" commit -qm mock )
( cd "$T/repo/j-planner-product" && git init -q -b main && echo 'openapi: 3.1.0' > 08-openapi.yaml && "${GIT[@]}" add -A && "${GIT[@]}" commit -qm mock )
echo 'JP_DB_PASSWORD=must-not-be-read' > "$BE/.env"
MOCK="$T/mock"

# ---- 도우미
passed=0; failed=0
check() { # $1 = 설명, 나머지 = 참이어야 하는 명령
  local what="$1"; shift
  if "$@"; then passed=$((passed + 1)); else failed=$((failed + 1)); echo "실패: $what"; sed 's/^/    /' "$T/out"; fi
}
not() { ! "$@"; }
fresh() { rm -rf "$T/.jp-qa" "$T/.gradle" "$MOCK"; mkdir -p "$MOCK/c"; }
qa() { # 셸에 공유 자원 값이 남아 있는 상황을 흉내 낸다
  env HOME="$T" PATH="$T/bin:$PATH" MOCK="$MOCK" JP_QA_WAIT_SECONDS=3 JP_DB_PASSWORD=leaked JP_TEST_DB_URL=jdbc:mysql://127.0.0.1:3306/jp_test \
    SPRING_DATA_REDIS_PORT=6379 SPRING_APPLICATION_JSON='{"a":1}' "$BE/ops/qa-env/qa-env.sh" "$@" > "$T/out" 2>&1
}
containers() { ls "$MOCK/c" | wc -l | tr -d ' '; }
count_is() { [ "$(containers)" = "$1" ]; }
no_password_in() { # 새 비밀번호가 화면·docker 인자·남은 파일에 없다
  local pw
  while read -r pw; do if grep -rqF -- "$pw" "$@"; then return 1; fi; done < "$MOCK/passwords"
}
only_own_docker_calls() { not grep -qE 'mysql_db|jp-redis|prune|--filter|--name|(^| )ps( |$)|volume|:3306->|-v [^ ]*:' "$MOCK/docker.log"; }

if [ "$PART" = up ]; then
# ---- up → down
fresh
check "up 성공" qa up
SERVER="$(cat "$T/.jp-qa/up/server.pid" 2>/dev/null || echo 0)"
check "컨테이너 2개" count_is 2
check "서버가 떠 있음" kill -0 "$SERVER"
check "FE 안내" grep -q 'API_PROXY_TARGET=http://127.0.0.1:18080 npm run dev' "$T/out"
check "안내한 가짜 메일 파일이 실제로 있음" test -s "$T/.jp-qa/up/server/logs/fake-mail.log"
check "서버 DB는 전용 포트" grep -q '^SPRING_DATASOURCE_URL=jdbc:mysql://127.0.0.1:53306/jp_qa?' "$MOCK/server.env"
check "서버 Redis는 전용 포트" grep -qx 'SPRING_DATA_REDIS_PORT=56379' "$MOCK/server.env"
check "서버는 127.0.0.1에만" grep -qx 'SERVER_ADDRESS=127.0.0.1' "$MOCK/server.env"
check "셸에 남은 값이 섞이지 않음" not grep -qE 'leaked|:3306/|SPRING_APPLICATION_JSON|JP_TEST_DB_URL' "$MOCK/server.env"
check "서버 실행 폴더에 .env 없음" test ! -e "$(cat "$MOCK/server.cwd")/.env"
check "서버 실행 폴더는 전용 폴더" grep -q '/\.jp-qa/up/server$' "$MOCK/server.cwd"
check "비밀번호가 화면·인자·파일에 없음" no_password_in "$T/out" "$MOCK/docker.log" "$T/.jp-qa"
check "두 번째 up은 멈춤" not qa up
check "두 번째 up이 첫 번째를 건드리지 않음" count_is 2
check "up이 켜져 있어도 test는 따로 성공" qa test
check "test 뒤 up 컨테이너는 그대로" count_is 2
check "test 뒤 서버도 그대로" kill -0 "$SERVER"
mkdir "$MOCK/c/other"; echo other > "$MOCK/c/other/label"
check "down 성공" qa down
check "우리 것만 지움" test "$(ls "$MOCK/c")" = other
check "서버 꺼짐" not kill -0 "$SERVER" 2>/dev/null
check "임시 폴더 지움" test ! -e "$T/.jp-qa/up"
check "공유 자원·이름 검색·볼륨 명령 없음" only_own_docker_calls
check "다시 down 해도 문제 없음" qa down
fi

if [ "$PART" = test ]; then
# ---- test
fresh
check "test 성공" qa test
check "컨테이너 남지 않음" count_is 0
check "임시 폴더 남지 않음" test ! -e "$T/.jp-qa/test"
check "결과 남음" test -n "$(ls "$T"/.jp-qa/results/*-test/reports-tests-test/index.html 2>/dev/null)"
check "테스트 DB는 전용 포트" grep -q '^SPRING_DATASOURCE_URL=jdbc:mysql://127.0.0.1:53306/jp_test?' "$MOCK/gradle.test.env"
check "테스트 Redis는 전용 포트" grep -qx 'SPRING_DATA_REDIS_PORT=56379' "$MOCK/gradle.test.env"
check "셸에 남은 값이 섞이지 않음" not grep -qE 'leaked|:3306/|SPRING_APPLICATION_JSON|JP_TEST_DB_URL' "$MOCK/gradle.test.env"
check "테스트 폴더에 .env 없음" not grep -qx '.env' "$MOCK/gradle.test.ls"
check "작업 폴더가 아닌 전용 폴더에서 실행" grep -q '/\.jp-qa/test/src$' "$MOCK/gradle.test.cwd"
check "비밀번호가 화면·인자·결과에 없음" no_password_in "$T/out" "$MOCK/docker.log" "$T/.jp-qa"

# ---- test 안의 DB 권한 확인 (#507)
line() { grep -n -m1 -- "$1" "$2" | cut -d: -f1; }
before() { local a b; a="$(line "$1" "$3")"; b="$(line "$2" "$3")"; [ -n "$a" ] && [ -n "$b" ] && [ "$a" -lt "$b" ]; }
check "권한 확인 통과를 알림" grep -q 'DB 권한 확인 통과' "$T/out"
check "권한 SQL 4개, 이어서 sysdate-is-now MySQL에 2개" test "$(grep -c -- '^--끝' "$MOCK/grants.sql")" = 6
check "정리 프로시저는 jp_app 권한 뒤에" before "ON jp.audit_logs TO 'jp_app'" "PROCEDURE jp.purge_old" "$MOCK/grants.sql"
check "계정 → jp_migrate → jp_app 순서" before "CREATE USER IF NOT EXISTS 'jp_app'" "TO 'jp_migrate'" "$MOCK/grants.sql"
check "jp_app 권한은 마지막" before "TO 'jp_migrate'" "TO 'jp_app'" "$MOCK/grants.sql"
check "비밀번호 자리표시자를 모두 채움" not grep -q '^[^-].*\${' "$MOCK/grants.sql"
check "마이그레이션은 jp_migrate로 전용 DB에" grep -q '^SPRING_DATASOURCE_URL=jdbc:mysql://127.0.0.1:53306/jp?' "$MOCK/server.jp_migrate.env"
check "jp_migrate로 켤 때 Flyway 실행" not grep -q '^SPRING_FLYWAY_ENABLED=false' "$MOCK/server.jp_migrate.env"
check "앱은 jp_app으로, Flyway 없이" grep -qx 'SPRING_FLYWAY_ENABLED=false' "$MOCK/server.jp_app.env"
check "앱 Redis는 전용 포트" grep -qx 'SPRING_DATA_REDIS_PORT=56379' "$MOCK/server.jp_app.env"
check "유출 비밀번호 확인(외부)을 끔" grep -qx 'APP_AUTH_HIBP_ENABLED=false' "$MOCK/server.jp_app.env"
check "up과 다른 포트" grep -qx 'SERVER_PORT=18090' "$MOCK/server.jp_app.env"
check "셸에 남은 값이 섞이지 않음 (권한 확인 서버)" not grep -qE 'leaked|:3306/|SPRING_APPLICATION_JSON|JP_TEST_DB_URL' "$MOCK/server.jp_app.env" "$MOCK/server.jp_migrate.env"
for sql in 'UPDATE jp.audit_logs' 'DELETE FROM jp.audit_logs' 'TRUNCATE TABLE jp.audit_logs' 'DROP TABLE jp.audit_logs' \
  'INSERT INTO jp.audit_logs' 'INSERT INTO jp.todos' 'UPDATE jp.todos' 'DELETE FROM jp.users'; do
  check "jp_app으로 해 봄: $sql" grep -q "sh jp_app .*$sql" "$MOCK/docker.log"
done
for path in /auth/signup /auth/signup/verify /auth/login /memos /me/reauth /me; do
  check "앱으로 해 봄: $path" grep -q "http://127.0.0.1:18090/api/v1$path\$" "$MOCK/curl.log"
done
for sql in "SET timestamp = UNIX_TIMESTAMP() + 315360000; CALL" "SET timestamp = 1; CALL" "SET time_zone = '+14:00'; CALL" "SET time_zone = '-13:59'; CALL" \
  "SET timestamp = UNIX_TIMESTAMP() + 315360000, time_zone = '+14:00'; CALL" 'DROP PROCEDURE' 'ALTER PROCEDURE' 'purge_old_audit_logs(1)'; do
  check "시각 속이기·바꾸기 시도: $sql" grep -qF -- "$sql" "$MOCK/docker.log"
done
check "앱의 정리 작업을 켜서 확인" grep -qx 'APP_RETENTION_AUDIT_LOGS_ENABLED=true' "$MOCK/server.jp_app.env"
check "--sysdate-is-now 확인을 알림" grep -q 'sysdate-is-now로 켠 MySQL' "$T/out"
check "--sysdate-is-now MySQL은 포트를 열지 않음" not grep -qE '^run .* -p .*--sysdate-is-now' "$MOCK/docker.log"
check "--sysdate-is-now MySQL도 메모리에만" grep -qE '^run .*--tmpfs /var/lib/mysql.*--sysdate-is-now' "$MOCK/docker.log"
check "정리 확인을 알림" grep -q '최근 기록은 남음' "$T/out"
check "메일의 토큰으로 인증" grep -q '"token":"mock-mail-token"' "$MOCK/bodies"
check "회원 비밀번호·토큰이 명령 인자에 없음" not grep -qE 'password|mock-mail-token|mock-csrf|mock-ticket' "$MOCK/curl.log"

fresh; qa up; SERVER="$(cat "$T/.jp-qa/up/server.pid")"
check "up이 켜져 있어도 권한 확인까지 통과" qa test
check "권한 확인 뒤 up 서버는 그대로" kill -0 "$SERVER"
qa down
fi

grants_stop() { # $1 = 상황 파일, $2 = 내용, $3 = 설명
  fresh; printf '%s\n' "$2" > "$MOCK/$1"
  check "$3: 실패로 끝남" not qa test
  check "$3: 통과라고 하지 않음" not grep -q 'DB 권한 확인 통과' "$T/out"
  check "$3: 정리됨" count_is 0
  check "$3: 서버도 꺼짐" not pgrep -f "$T/.jp-qa/test/server/app.jar"
}
if [ "$PART" = grants ]; then
grants_stop audit-writable 1 "jp_app이 audit_logs를 고칠 수 있음"
grants_stop other-error 1 "권한이 아닌 다른 오류로 막힘"
grants_stop todos-denied 1 "다른 테이블을 지울 수 없음"
grants_stop grant-fails 1 "권한 SQL 실패"
grants_stop installed "12 0" "마이그레이션이 덜 됨"
grants_stop events 2 "감사 기록이 빠짐"
grants_stop api-fails 1 "가입 요청 실패"
grants_stop ticket-optional 1 "확인표 없이 저장됨"
grants_stop no-ticket "" "GET /me가 확인표를 주지 않음"
fi

if [ "$PART" = purge ]; then
grants_stop purge-left "QA_PURGE_NEW" "1년이 안 된 기록이 지워짐"
grants_stop purge-left "QA_PURGE_KEEP,QA_PURGE_NEW,QA_PURGE_OLD" "1년 지난 기록이 안 지워짐"
grants_stop now-not-spoofed 0 "시각 속이기가 시험에서 걸리지 않음"
grants_stop hold-ignored 1 "권한을 거둬도 정리가 됨"
grants_stop sysdate-purges 1 "sysdate-is-now인데 지움"
grants_stop sysdate-left "QA_PURGE_KEEP" "sysdate-is-now에서 기록이 사라짐"
grants_stop sysdate-option-off 0 "sysdate-is-now가 켜지지 않음"
grants_stop unlocked "N DEFINER" "프로시저 주인이 잠기지 않음"
fi

if [ "$PART" = grants ]; then
fresh; touch "$MOCK/test-fails"
check "테스트 실패면 실패로 끝남" not qa test
check "실패해도 컨테이너 정리" count_is 0
check "전체 테스트가 실패해도 권한 확인은 해 봄" grep -q 'DB 권한 확인 통과' "$T/out"
check "실패 로그 남음" test -n "$(ls "$T"/.jp-qa/results/*-test/test.log 2>/dev/null)"
fi

if [ "$PART" = address ]; then
# ---- 시작 전에 멈춤: 주소가 전용이 아님
for bad in 127.0.0.1:3306 127.0.0.1:6379 0.0.0.0:53306 $'127.0.0.1:53306\n[::1]:53306' ''; do
  fresh; printf '%s\n' "$bad" > "$MOCK/port-3306"
  check "주소 '$bad' 이면 멈춤" not qa test
  check "주소 '$bad': 테스트 시작 안 함" test ! -e "$MOCK/gradle.test.env"
  check "주소 '$bad': 정리됨" count_is 0
done
fresh; printf 'volume ' > "$MOCK/mounts"
check "볼륨이 붙었으면 멈춤" not qa test
check "볼륨: 테스트 시작 안 함" test ! -e "$MOCK/gradle.test.env"
fresh; echo 1 > "$MOCK/databases"
check "DB가 비어 있지 않으면 멈춤" not qa up
check "빈 DB 아님: 서버 시작 안 함" test ! -e "$MOCK/server.env"
check "빈 DB 아님: 정리됨" count_is 0
fresh; touch "$MOCK/no-image"
check "이미지가 없으면 멈춤 (내려받지 않음)" not qa up
check "이미지 없음: 만든 것 없음" test ! -e "$T/.jp-qa"
fresh; mkdir -p "$T/.gradle"; touch "$T/.gradle/gradle.properties"
check "사용자 Gradle 설정이 있으면 멈춤" not qa test
fresh; touch "$MOCK/port-busy"
check "18080이 쓰이고 있으면 멈춤" not qa up
fi

if [ "$PART" = failure ]; then
# ---- 중간 실패와 정리 실패
fresh; touch "$MOCK/redis-run-fails"
check "Redis를 못 만들면 멈춤" not qa up
check "먼저 만든 MySQL도 정리" count_is 0
fresh; touch "$MOCK/server-dies"
check "서버가 죽으면 멈춤" not qa up
check "서버 실패: 정리" count_is 0
check "서버 실패: 로그 남음" test -n "$(ls "$T"/.jp-qa/results/*-up/server-server.log 2>/dev/null)"

fresh; qa up; SERVER="$(cat "$T/.jp-qa/up/server.pid")"; touch "$MOCK/rm-fails"
check "지우기 실패면 실패로 끝남" not qa down
check "지우기 실패: 기록 유지" test -s "$T/.jp-qa/up/mysql.cid"
rm "$MOCK/rm-fails"
check "다시 down 하면 끝까지 정리" qa down
check "다시 down: 남은 것 없음" count_is 0

fresh; qa up; touch "$MOCK/daemon-down"
check "Docker 조회 실패를 '없음'으로 보지 않음" not qa down
check "조회 실패: 기록 유지" test -s "$T/.jp-qa/up/mysql.cid"
rm "$MOCK/daemon-down"
ID="$(cat "$T/.jp-qa/up/mysql.cid")"; mv "$MOCK/c/$ID/label" "$MOCK/label"; echo someone-else > "$MOCK/c/$ID/label"
check "표시가 다른 컨테이너는 지우지 않음" not qa down
check "표시 다름: 그대로 있음" test -d "$MOCK/c/$ID"
mv "$MOCK/label" "$MOCK/c/$ID/label"
rm -r "${MOCK:?}/c/$ID"
check "이미 없어진 컨테이너가 있어도 나머지를 정리" qa down
check "나머지 정리" count_is 0

fresh; touch "$MOCK/test-slow"
qa test & RUNNING=$!
for _ in $(seq 100); do [ -e "$MOCK/test-started" ] && break; /bin/sleep 0.1; done
check "테스트 도는 중 down은 멈춤" not env HOME="$T" PATH="$T/bin:$PATH" MOCK="$MOCK" "$BE/ops/qa-env/qa-env.sh" down 2>/dev/null
check "도는 중: 컨테이너 그대로" count_is 2
kill -TERM "$(cat "$T/.jp-qa/test/owner.pid")"
wait "$RUNNING"
check "중단하면 스스로 정리" count_is 0
check "중단: 임시 폴더 없음" test ! -e "$T/.jp-qa/test"

fresh; touch "$MOCK/server-dies"
check "권한 확인 서버가 죽으면 멈춤" not qa test
check "권한 확인 서버 실패: 정리" count_is 0
fi

echo "모의 검증: 통과 $passed, 실패 $failed"
[ "$failed" -eq 0 ]
