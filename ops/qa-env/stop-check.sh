# shellcheck shell=bash disable=SC2016
# 감사 기록 정리를 멈추고 확인하는 절차의 시험 (#563, D-179). qa-env.sh stop-check가 읽어 들인다 — 혼자 실행하지 않는다.
#
# **아직 한 번도 실행하지 않았다.** qa-env.sh가 방금 만든 임시 MySQL 2대에만 연결한다.
# 안내서는 db/grants/README.md '정리 멈추기'. 아래 STOP_*_SQL은 안내서의 SQL과 같은 글이어야 한다 (줄바꿈만 다름).
# 하나라도 어긋나면 fail로 바로 멈춘다 — 실패를 '통과'나 '건너뜀'으로 바꾸지 않는다.

# ------------------------------------------------------------------ 안내서의 SQL

# 가-1
STOP_TARGET_SQL="SELECT CURRENT_USER(), @@hostname, @@server_uuid"
STOP_MY_GRANTS_SQL="SHOW GRANTS"
STOP_PROCEDURE_SQL="SELECT routine_schema, routine_name, definer FROM information_schema.routines WHERE routine_schema = 'jp' AND routine_name = 'purge_old_audit_logs'"
STOP_CONSUMERS_SQL="SELECT name, enabled FROM performance_schema.setup_consumers WHERE name IN ('global_instrumentation', 'thread_instrumentation', 'events_statements_current')"
STOP_INSTRUMENTS_SQL="SELECT name, enabled FROM performance_schema.setup_instruments WHERE name IN ('statement/sql/call_procedure', 'statement/sp/stmt')"
STOP_UNWATCHED_SQL="SELECT COUNT(*) AS not_watched FROM performance_schema.threads WHERE type = 'FOREGROUND' AND instrumented = 'NO'"
STOP_LOST_SQL="SHOW GLOBAL STATUS LIKE 'Performance_schema_thread_instances_lost'"
# 가-2
STOP_HOLDERS_SQL="SELECT user, host, proc_priv FROM mysql.procs_priv WHERE db = 'jp' AND routine_name = 'purge_old_audit_logs'"
STOP_SCHEMA_EXECUTE_SQL="SELECT user, host, db FROM mysql.db WHERE execute_priv = 'Y' AND 'jp' LIKE db"
STOP_GLOBAL_EXECUTE_SQL="SELECT user, host FROM mysql.user WHERE execute_priv = 'Y'"
STOP_ROLES_SQL="SELECT COUNT(*) AS roles FROM mysql.role_edges"
STOP_MANDATORY_ROLES_SQL="SELECT @@GLOBAL.mandatory_roles"
# 가-3
STOP_RUNNING_SQL="SELECT t.processlist_id, t.processlist_user, s.event_name FROM performance_schema.events_statements_current s JOIN performance_schema.threads t USING (thread_id) WHERE s.end_event_id IS NULL AND (s.event_name = 'statement/sql/call_procedure' OR s.object_name = 'purge_old_audit_logs')"
STOP_TRX_SQL="SELECT trx_id, trx_state, trx_mysql_thread_id, trx_rows_modified FROM information_schema.innodb_trx"
# 나
STOP_REVOKE_SQL="REVOKE EXECUTE ON PROCEDURE jp.purge_old_audit_logs FROM 'jp_app'@'%'"

STOP_CALL="CALL jp.purge_old_audit_logs()"
STOP_AS=root       # 확인하는 계정
STOP_APPROVED=""   # 승인 기록의 대상 = STOP_TARGET_SQL의 결과 (계정, 서버 이름, server_uuid)
STOP_MARK=0

# ------------------------------------------------------------------ 안내서의 판정

# 가-1: 맞지 않는 것을 한 줄씩. 아무것도 나오지 않아야 다음으로 갈 수 있다. 조회 실패도 '맞지 않음'이다
stop_refusals() {
  local out
  out="$(query_as "$STOP_AS" "$STOP_TARGET_SQL" 2>&1)" || out="조회 실패"
  [ -n "$STOP_APPROVED" ] && [ "$out" = "$STOP_APPROVED" ] || echo "대상이 승인 기록과 다름"
  out="$(query_as "$STOP_AS" "$STOP_PROCEDURE_SQL" 2>&1)" || out="조회 실패"
  [ "$out" = "$(printf 'jp\tpurge_old_audit_logs\tjp_audit_purger@localhost')" ] || echo "정리 프로시저가 다름"
  stop_blind_spots
}

# 가-1 가운데 관측에 필요한 것: 권한과 수집 설정. 가-3을 판정하기 직전에도 다시 본다
stop_blind_spots() {
  local out
  out="$(query_as "$STOP_AS" "$STOP_MY_GRANTS_SQL" 2>&1)" || out="조회 실패"
  printf '%s\n' "$out" | grep -qE '^GRANT (.*, )?(PROCESS|ALL PRIVILEGES)(,.*)? ON \*\.\* TO ' || echo "PROCESS 권한 없음"
  out="$(query_as "$STOP_AS" "$STOP_CONSUMERS_SQL" 2>&1)" || out="조회 실패"
  [ "$(printf '%s\n' "$out" | grep -c "$(printf '\tYES$')")" = 3 ] || echo "수집 설정(consumer) 꺼짐"
  out="$(query_as "$STOP_AS" "$STOP_INSTRUMENTS_SQL" 2>&1)" || out="조회 실패"
  [ "$(printf '%s\n' "$out" | grep -c "$(printf '\tYES$')")" = 2 ] || echo "수집 설정(instrument) 꺼짐"
  out="$(query_as "$STOP_AS" "$STOP_UNWATCHED_SQL" 2>&1)" || out="조회 실패"
  [ "$out" = 0 ] || echo "수집에서 빠진 연결이 있음"
  out="$(query_as "$STOP_AS" "$STOP_LOST_SQL" 2>&1)" || out="조회 실패"
  [ "$out" = "$(printf 'Performance_schema_thread_instances_lost\t0')" ] || echo "놓친 연결이 있음"
}

# 가-2: 0 = 막힘. 하나라도 다르거나 읽지 못하면 막혔다고 보지 않는다
stop_blocked() {
  local out
  out="$(query_as "$STOP_AS" "$STOP_HOLDERS_SQL" 2>/dev/null)" || return 1
  [ "$out" = "$(printf 'jp_audit_purger\tlocalhost\tExecute')" ] || return 1
  out="$(query_as "$STOP_AS" "$STOP_SCHEMA_EXECUTE_SQL" 2>/dev/null)" || return 1
  [ -z "$out" ] || return 1
  out="$(query_as "$STOP_AS" "$STOP_GLOBAL_EXECUTE_SQL" 2>/dev/null)" || return 1
  [ -n "$out" ] && ! printf '%s\n' "$out" | grep -qv "$(printf '^root\t')" || return 1 # 임시 DB의 관리자는 root뿐
  out="$(query_as "$STOP_AS" "$STOP_ROLES_SQL" 2>/dev/null)" || return 1
  [ "$out" = 0 ] || return 1
  out="$(query_as "$STOP_AS" "$STOP_MANDATORY_ROLES_SQL" 2>/dev/null)" || return 1
  [ -z "$out" ]
}

# 가-3 ①: 0 = 도는 프로시저 없음
stop_nothing_running() {
  local out
  out="$(query_as "$STOP_AS" "$STOP_RUNNING_SQL" 2>/dev/null)" || return 1
  [ -z "$out" ]
}

# 가-3 ②: 지금 열린 트랜잭션 번호
stop_trx_ids() { query_as "$STOP_AS" "$STOP_TRX_SQL" 2>/dev/null | cut -f1; }
stop_trx_gone() { # $1 = 적어 둔 번호들. 0 = 모두 사라짐
  local now id
  now="$(stop_trx_ids)" || return 1
  for id in $1; do
    if printf '%s\n' "$now" | grep -qx "$id"; then return 1; fi
  done
}

# 가-4: 권한을 거둔 뒤의 보고 문구. $1 = 트랜잭션을 기다릴 초
stop_verdict() {
  local ids
  stop_blocked || { echo "최종 중지 확인 보류"; return 0; }
  [ -z "$(stop_blind_spots)" ] || { echo "확인 중"; return 0; }
  stop_nothing_running || { echo "확인 중"; return 0; }
  sleep 1
  stop_nothing_running || { echo "확인 중"; return 0; }
  ids="$(stop_trx_ids)" || { echo "확인 중"; return 0; }
  stop_within "$1" stop_trx_gone "$ids" || { echo "확인 중"; return 0; }
  echo "중지 확인"
}
stop_expect_verdict() { # $1 = 기대, $2 = 기다릴 초, $3 = 상황
  local got
  got="$(stop_verdict "$2")"
  [ "$got" = "$1" ] || fail "[$3] 판정이 '$1'이어야 하는데 '$got'입니다"
}

# 나: 가-1에 하나라도 걸리면 아무것도 바꾸지 않는다. 0 = 거둠, 1 = 중단
stop_by_guide() {
  [ -z "$(stop_refusals)" ] || return 1
  query_as "$STOP_AS" "SET SESSION lock_wait_timeout = 10; $STOP_REVOKE_SQL" >/dev/null || fail "실행 권한을 거두지 못했습니다"
}

# ------------------------------------------------------------------ 도구

stop_within() { # $1 = 초, 나머지 = 참이 되기를 기다릴 명령
  local until=$((SECONDS + $1)); shift
  until "$@"; do
    [ "$SECONDS" -lt "$until" ] || return 1
    sleep 1
  done
}

root_stdin() { # root로 표준 입력의 SQL을. 비밀번호가 든 SQL은 이 길로만 (명령 인자에 보이지 않게)
  docker exec -i "$(cid "$DB")" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -h127.0.0.1 -uroot' > "$DIR/stop.out" 2>&1 \
    || fail "준비 SQL 실패: $(grep -m1 ERROR "$DIR/stop.out" | cut -c1-200 || true)"
}

# 열어 둔 채 문장을 하나씩 보내는 연결. 번호는 7과 8 (bash 3.2라 파일 번호를 직접 쓴다)
session_open() { # $1 = 7 | 8, $2 = 계정
  mkfifo "$DIR/session$1.in"
  : > "$DIR/session$1.out"
  eval "exec $1<>\"\$DIR/session$1.in\"" # 읽고 쓰기로 열어 여기서 기다리지 않는다
  docker exec -i "$(cid "$DB")" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -h127.0.0.1 -u"$1" -N -B -n -f --skip-reconnect 2>&1' sh "$2" \
    < "$DIR/session$1.in" > "$DIR/session$1.out" 2>&1 7>&- 8>&- & # 안쪽 2>&1: 오류가 끝 표시보다 늦게 적히지 않게
  session_run "$1" "SELECT CONCAT('connection ', CONNECTION_ID())"
}
session_send() { eval "printf '%s;\\n' \"\$2\" >&$1"; } # 기다리지 않는다
session_sync() { # $1 = 번호, $2 = 기다릴 초: 지금까지 보낸 문장이 끝날 때까지
  STOP_MARK=$((STOP_MARK + 1))
  session_send "$1" "SELECT 'qa-mark-$STOP_MARK'"
  stop_within "${2:-30}" grep -qx "qa-mark-$STOP_MARK" "$DIR/session$1.out" || fail "연결 $1의 문장이 끝나지 않았습니다"
}
session_run() { session_send "$1" "$2"; session_sync "$1"; }
session_id() { sed -n 's/^connection //p' "$DIR/session$1.out" | tail -1; }
session_errors() { grep -c '^ERROR' "$DIR/session$1.out" || true; }
session_close() { # 입력을 닫으면 mysql이 연결을 끊는다 → 커밋하지 않은 것은 서버가 되돌린다
  case "$1" in 7) exec 7>&- ;; 8) exec 8>&- ;; esac
  rm -f -- "$DIR/session$1.in"
}

stop_reset() { # 시험마다 처음 상태로: 실행 권한 있음, 기록 3건
  DB=mysql
  STOP_AS=root
  mysql_query "TRUNCATE TABLE jp.audit_logs; GRANT EXECUTE ON PROCEDURE jp.purge_old_audit_logs TO 'jp_app'@'%'" || fail "처음 상태로 되돌리지 못했습니다"
  seed_audit_rows
  [ -z "$(stop_refusals)" ] || fail "시험 준비 상태가 가-1에 맞지 않습니다: $(stop_refusals | tr '\n' ' ')"
}
app_trx_open() { query_as root "$STOP_TRX_SQL" | cut -f3 | grep -qx "$(session_id 7)"; }
app_trx_waiting() { query_as root "$STOP_TRX_SQL" | grep -q "$(printf '\tLOCK WAIT\t')$(session_id 7)$(printf '\t')"; }
app_call_running() { query_as root "$STOP_RUNNING_SQL" | grep -q "^$(session_id 7)$(printf '\tjp_app\t')"; }

# 권한·기록·REVOKE 횟수 — 전후가 같으면 조치 0건
stop_state() { # $1 = mysql | mysql-other
  local DB="$1"
  query_as root "SELECT user, host, proc_priv FROM mysql.procs_priv ORDER BY user, host, routine_name; SHOW GRANTS FOR 'jp_app'@'%'; CHECKSUM TABLE jp.audit_logs; SHOW GLOBAL STATUS LIKE 'Com_revoke%'"
}

# ------------------------------------------------------------------ 시험 (번호 = #563 초안의 '격리 시험으로 확인할 것')

# 1. 정리가 도는 중에 권한을 거둠
stop_case_running() {
  stop_reset
  session_open 7 jp_app
  session_open 8 root
  session_run 8 "START TRANSACTION"
  session_run 8 "SELECT audit_id FROM jp.audit_logs WHERE event = 'QA_PURGE_OLD' FOR UPDATE"
  session_send 7 "$STOP_CALL"
  stop_within 10 app_trx_waiting || fail "[1] 정리를 잠금으로 붙잡지 못해 시험할 수 없습니다"
  app_call_running || fail "[1] 도는 정리가 가-3 ①에 보이지 않습니다"

  stop_by_guide || fail "[1] 맞는 서버인데 중단했습니다: $(stop_refusals | tr '\n' ' ')"
  app_denied "$STOP_CALL" 1370
  app_call_running || fail "[1] 권한을 거둔 뒤, 아직 도는 정리가 가-3 ①에서 사라졌습니다"
  stop_expect_verdict "확인 중" 2 "1. 정리가 도는 중"

  session_run 8 "ROLLBACK"
  session_sync 7
  [ "$(session_errors 7)" = 0 ] || fail "[1] 이미 시작한 정리가 오류로 끝났습니다"
  only_old_purged || fail "[1] 이미 시작한 정리의 결과가 예상과 다릅니다"
  stop_expect_verdict "중지 확인" 10 "1. 정리가 끝난 뒤"
  session_close 7
  session_close 8
  say "  1. 도는 중에 거둠: 다음 호출은 거절, 이미 시작한 묶음은 끝까지 지움, 끝나기 전에는 '확인 중'"
}

# 2. 이미 연결된 세션의 다음 호출
stop_case_connected() {
  local id
  stop_reset
  session_open 7 jp_app
  id="$(session_id 7)"
  session_run 7 "$STOP_CALL"
  [ "$(session_errors 7)" = 0 ] && only_old_purged || fail "[2] 권한을 거두기 전의 호출이 되지 않아 시험할 수 없습니다"
  seed_audit_rows
  stop_by_guide || fail "[2] 맞는 서버인데 중단했습니다"
  session_run 7 "$STOP_CALL"
  grep -q '^ERROR 1370 ' "$DIR/session7.out" || fail "[2] 이미 연결된 세션의 호출이 1370으로 막히지 않았습니다"
  [ "$(audit_rows_left)" = "QA_PURGE_KEEP,QA_PURGE_NEW,QA_PURGE_OLD" ] || fail "[2] 권한을 거둔 뒤 기록이 지워졌습니다"
  session_run 7 "SELECT CONCAT('connection ', CONNECTION_ID())"
  [ "$(session_id 7)" = "$id" ] || fail "[2] 연결이 바뀌어 시험이 되지 않았습니다"
  session_close 7
  say "  2. 이미 연결된 세션: 다음 호출이 1370으로 거절, 기록 그대로"
}

# 3. 프로시저는 끝났지만 커밋하지 않음 → 커밋 / 되돌리기
stop_case_uncommitted() {
  local end left
  for end in COMMIT ROLLBACK; do
    stop_reset
    session_open 7 jp_app
    session_run 7 "START TRANSACTION"
    session_run 7 "$STOP_CALL"
    [ "$(session_errors 7)" = 0 ] || fail "[3] 트랜잭션 안에서 정리를 부르지 못했습니다"
    stop_by_guide || fail "[3] 맞는 서버인데 중단했습니다"
    stop_nothing_running || fail "[3] 끝난 프로시저가 가-3 ①에 남아 있습니다"
    app_trx_open || fail "[3] 커밋하지 않은 정리가 가-3 ②에 보이지 않습니다"
    stop_expect_verdict "확인 중" 2 "3. 커밋 전"
    session_run 7 "$end"
    stop_expect_verdict "중지 확인" 10 "3. $end 뒤"
    left="$(audit_rows_left)"
    case "$end" in
      COMMIT) [ "$left" = "QA_PURGE_KEEP,QA_PURGE_NEW" ] || fail "[3] 커밋 뒤 남은 기록이 다릅니다" ;;
      ROLLBACK) [ "$left" = "QA_PURGE_KEEP,QA_PURGE_NEW,QA_PURGE_OLD" ] || fail "[3] 되돌린 뒤 기록이 돌아오지 않았습니다" ;;
    esac
    session_close 7
  done
  say "  3. 커밋하지 않은 정리: ①은 0줄이어도 ②에 남아 '확인 중', 커밋이나 되돌리기 뒤에만 '중지 확인'"
}

# 4. 연결이 끊겨 되돌리는 중. (DB가 다시 켜진 뒤의 복구는 임시 DB가 메모리라 시험하지 못한다)
STOP_BULK=100000
stop_case_rolling_back() {
  local i before
  stop_reset
  mysql_query "SET SESSION cte_max_recursion_depth = $((STOP_BULK + 1)); INSERT INTO jp.audit_logs (actor, event, created_at) WITH RECURSIVE n (i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < $STOP_BULK) SELECT 'SYSTEM', 'QA_PURGE_BULK', '2020-01-01' FROM n" \
    || fail "[4] 기록 ${STOP_BULK}건을 넣지 못했습니다"
  before="$(mysql_query "SELECT COUNT(*) FROM jp.audit_logs")"
  session_open 7 jp_app
  session_open 8 root
  session_run 7 "START TRANSACTION"
  for ((i = 0; i < STOP_BULK / 1000; i++)); do session_send 7 "$STOP_CALL"; done
  session_sync 7 120
  [ "$(session_errors 7)" = 0 ] || fail "[4] 정리를 거듭 부르지 못했습니다"
  stop_by_guide || fail "[4] 맞는 서버인데 중단했습니다"

  # 0.1초 안에 다시 읽으면 MySQL이 앞의 결과를 그대로 줄 수 있어 그보다 넉넉히 쉰다
  for ((i = 0; i < 100; i++)); do session_send 8 "$STOP_TRX_SQL"; session_send 8 "DO SLEEP(0.15)"; done
  session_close 7 # 커밋 없이 끊는다
  session_sync 8 120
  # 보지 못했으면 '보인다'는 것을 확인하지 못한 것이다. 통과로 치지 않는다
  grep -q "$(printf '\tROLLING BACK\t')" "$DIR/session8.out" || fail "[4] 되돌리는 중인 트랜잭션을 보지 못했습니다 (너무 빨리 끝났다면 STOP_BULK를 늘려 다시)"
  stop_expect_verdict "중지 확인" 60 "4. 되돌리기가 끝난 뒤"
  [ "$(mysql_query "SELECT COUNT(*) FROM jp.audit_logs")" = "$before" ] || fail "[4] 되돌린 뒤 기록 수가 다릅니다"
  session_close 8
  say "  4. 커밋 없이 끊긴 정리: ROLLING BACK이 ②에 보이고, 끝나면 기록이 모두 돌아옴"
}

# 5. 권한이 부족하거나 수집이 꺼짐
stop_case_blind() {
  local before approved="$STOP_APPROVED" setting on off
  # 5-1. PROCESS가 없는 계정: 가-1에서 중단, 조치 0건
  stop_reset
  printf "CREATE USER 'qa_viewer'@'%%' IDENTIFIED BY '%s'; GRANT SELECT ON performance_schema.* TO 'qa_viewer'@'%%'; GRANT SELECT ON mysql.* TO 'qa_viewer'@'%%'; GRANT EXECUTE ON PROCEDURE jp.purge_old_audit_logs TO 'qa_viewer'@'%%';\n" "$PW" | root_stdin
  session_open 7 jp_app
  before="$(stop_state mysql)"
  STOP_AS=qa_viewer
  STOP_APPROVED="$(query_as qa_viewer "$STOP_TARGET_SQL")" # 계정은 맞다고 치고 권한만 본다
  [ "$(stop_refusals)" = "PROCESS 권한 없음" ] || fail "[5] PROCESS만 없는 계정의 거절 이유가 다릅니다: $(stop_refusals | tr '\n' ' ')"
  if stop_by_guide; then fail "[5] PROCESS 권한이 없는데 진행했습니다"; fi
  case "$(query_as qa_viewer "$STOP_TRX_SQL" 2>&1 || true)" in
    *"ERROR 1227 "*) ;;
    *) fail "[5] PROCESS 없는 트랜잭션 조회가 1227로 막히지 않았습니다" ;;
  esac
  # 실행 목록은 오류 없이 자기 연결만 — 0줄을 '없음'으로 읽으면 안 되는 이유
  [ "$(query_as qa_viewer "SELECT COUNT(*) FROM information_schema.processlist WHERE user = 'jp_app'")" = 0 ] \
    && [ "$(query_as root "SELECT COUNT(*) FROM information_schema.processlist WHERE user = 'jp_app'")" -gt 0 ] \
    || fail "[5] PROCESS 유무에 따른 실행 목록이 예상과 다릅니다"
  STOP_AS=root
  STOP_APPROVED="$approved"
  [ "$(stop_state mysql)" = "$before" ] || fail "[5] 중단했는데 권한이나 기록이 바뀌었습니다"
  mysql_query "DROP USER 'qa_viewer'@'%'" || fail "[5] 시험 계정을 지우지 못했습니다"

  # 5-2. 수집이 꺼짐: 변경 전이면 중단, 변경 뒤면 '확인 중'
  for setting in consumer instrument thread; do
    case "$setting" in
      consumer) on="UPDATE performance_schema.setup_consumers SET enabled = 'YES' WHERE name = 'events_statements_current'" ;;
      instrument) on="UPDATE performance_schema.setup_instruments SET enabled = 'YES' WHERE name = 'statement/sql/call_procedure'" ;;
      thread) on="UPDATE performance_schema.threads SET instrumented = 'YES' WHERE processlist_id = $(session_id 7)" ;;
    esac
    off="${on/YES/NO}"
    stop_reset
    mysql_query "$off" || fail "[5] 수집을 끄지 못했습니다 ($setting)"
    before="$(stop_state mysql)"
    if stop_by_guide; then fail "[5] 수집이 꺼졌는데 진행했습니다 ($setting)"; fi
    [ "$(stop_state mysql)" = "$before" ] || fail "[5] 중단했는데 권한이나 기록이 바뀌었습니다 ($setting)"
    mysql_query "$on" || fail "[5] 수집을 되돌리지 못했습니다 ($setting)"
    stop_by_guide || fail "[5] 수집을 되돌렸는데 중단했습니다 ($setting)"
    mysql_query "$off" || fail "[5] 수집을 다시 끄지 못했습니다 ($setting)"
    stop_expect_verdict "확인 중" 2 "5. 변경 뒤 수집이 꺼짐 ($setting)"
    mysql_query "$on" || fail "[5] 수집을 되돌리지 못했습니다 ($setting)"
    stop_expect_verdict "중지 확인" 10 "5. 수집을 되돌린 뒤 ($setting)"
  done
  session_close 7
  say "  5. 권한 부족·수집 꺼짐: 변경 전이면 중단(조치 0건), 변경 뒤면 '확인 중'"
}

# 6. 정리와 무관한 작업만 있음
stop_case_unrelated() {
  local ids
  stop_reset
  session_open 7 jp_app
  session_open 8 root
  session_run 7 "START TRANSACTION"
  session_run 7 "INSERT INTO jp.audit_logs (actor, event) VALUES ('SYSTEM', 'QA_OTHER')"
  stop_by_guide || fail "[6] 맞는 서버인데 중단했습니다"
  stop_nothing_running || fail "[6] 무관한 작업이 도는 정리로 보입니다"
  app_trx_open || fail "[6] 무관한 트랜잭션이 가-3 ②에 보이지 않습니다"
  stop_expect_verdict "확인 중" 2 "6. 무관한 트랜잭션이 열려 있음" # 구분하지 못하므로 기다린다

  ids="$(stop_trx_ids)" && [ -n "$ids" ] || fail "[6] 트랜잭션 번호를 적지 못했습니다"
  session_run 8 "START TRANSACTION"
  session_run 8 "INSERT INTO jp.audit_logs (actor, event) VALUES ('SYSTEM', 'QA_LATER')" # 적은 뒤에 시작한 것
  session_run 7 "COMMIT"
  stop_within 10 stop_trx_gone "$ids" || fail "[6] 적은 트랜잭션이 끝났는데 나중에 시작한 것 때문에 끝나지 않습니다"
  stop_trx_ids | grep -q . || fail "[6] 나중에 시작한 트랜잭션이 없어 시험이 되지 않았습니다"
  session_run 8 "ROLLBACK"
  session_close 7
  session_close 8
  [ "$(audit_rows_left)" = "QA_PURGE_KEEP,QA_PURGE_NEW,QA_PURGE_OLD" ] || fail "[6] 정리를 부르지 않았는데 기록이 지워졌습니다"
  say "  6. 무관한 작업: 끝날 때까지 '확인 중', 나중에 시작한 것은 기다리지 않음"
}

# 7. 서버가 승인 기록과 다름 → 가-1에서 중단, 두 서버 모두 조치 0건
stop_case_wrong_server() {
  local right other
  stop_reset
  right="$(stop_state mysql)"
  other="$(stop_state mysql-other)"
  [ -n "$right" ] && [ -n "$other" ] || fail "[7] 전후로 비교할 상태를 읽지 못했습니다"
  DB=mysql-other
  [ "$(stop_refusals)" = "대상이 승인 기록과 다름" ] || fail "[7] 다른 서버의 거절 이유가 다릅니다: $(stop_refusals | tr '\n' ' ')"
  if stop_by_guide; then fail "[7] 다른 서버인데 진행했습니다"; fi
  DB=mysql
  [ "$(stop_state mysql)" = "$right" ] || fail "[7] 승인된 서버의 권한이나 기록이 바뀌었습니다"
  [ "$(stop_state mysql-other)" = "$other" ] || fail "[7] 다른 서버의 권한이나 기록이 바뀌었습니다"
  # 승인 기록이 비어 있어도 중단
  STOP_APPROVED="" stop_expect_refused "승인 기록 없음"
  # 비교가 헛돌지 않는지: 맞는 서버에서 거두면 상태가 달라져야 한다
  stop_by_guide || fail "[7] 맞는 서버인데 중단했습니다"
  [ "$(stop_state mysql)" != "$right" ] || fail "[7] 권한을 거뒀는데 전후 비교가 차이를 찾지 못했습니다"
  say "  7. 다른 서버·승인 기록 없음: 가-1에서 중단, 두 서버 모두 권한·기록·REVOKE 횟수 그대로"
}
stop_expect_refused() { # $1 = 상황
  local before
  before="$(stop_state mysql)"
  if stop_by_guide; then fail "[$1] 진행했습니다"; fi
  [ "$(stop_state mysql)" = "$before" ] || fail "[$1] 중단했는데 권한이나 기록이 바뀌었습니다"
}

# 8. 가-2: 다른 길로 부를 수 있으면 막혔다고 하지 않는다 (PO 댓글 8298208941의 mandatory_roles 포함)
stop_case_other_paths() {
  local open close name
  for name in schema role mandatory; do
    case "$name" in
      schema) open="CREATE USER 'qa_path'@'%' ACCOUNT LOCK; GRANT EXECUTE ON jp.* TO 'qa_path'@'%'"; close="DROP USER 'qa_path'@'%'" ;;
      role) open="CREATE ROLE 'qa_path'; GRANT 'qa_path' TO 'jp_app'@'%'"; close="DROP ROLE 'qa_path'" ;;
      mandatory) open="CREATE ROLE 'qa_path'; SET GLOBAL mandatory_roles = 'qa_path'"; close="SET GLOBAL mandatory_roles = ''; DROP ROLE 'qa_path'" ;;
    esac
    stop_reset
    stop_by_guide || fail "[8] 맞는 서버인데 중단했습니다"
    stop_blocked || fail "[8] 다른 길이 없는데 막힘으로 나오지 않습니다"
    mysql_query "$open" || fail "[8] 시험 상황을 만들지 못했습니다 ($name)"
    if [ "$name" = mandatory ]; then # role_edges만으로는 알 수 없다 — mandatory_roles를 따로 보는 이유
      [ "$(mysql_query "$STOP_ROLES_SQL")" = 0 ] || fail "[8] mandatory_roles가 role_edges에 나옵니다. 안내서의 설명을 고쳐야 합니다"
    fi
    stop_expect_verdict "최종 중지 확인 보류" 2 "8. 다른 길: $name"
    mysql_query "$close" || fail "[8] 시험 상황을 지우지 못했습니다 ($name)"
    stop_expect_verdict "중지 확인" 10 "8. 다른 길을 없앤 뒤: $name"
  done
  say "  8. 스키마 권한·역할·mandatory_roles가 있으면 '최종 중지 확인 보류'"
}

# ------------------------------------------------------------------ 실행

stop_setup() { # 지금의 DB(mysql | mysql-other)에 표·계정·프로시저. 표는 진짜 마이그레이션(V3)에서 꺼낸다
  local table
  table="$(sed -n '/^CREATE TABLE audit_logs (/,/;$/p' "$DIR/src/src/main/resources/db/migration/V3__password_credentials_and_audit_logs.sql")"
  [ -n "$table" ] || fail "V3에서 audit_logs를 찾지 못했습니다"
  printf 'CREATE DATABASE jp CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;\nUSE jp;\n%s\n' "$table" | root_stdin
  apply_grants 10-accounts.sql
  grep "ON jp.audit_logs TO 'jp_app'" "$DIR/src/db/grants/30-jp-app.sql" | root_stdin
  apply_grants 40-audit-purge.sql
}

run_stop_check() {
  trap cleanup_on_exit EXIT
  trap 'exit 130' INT TERM
  prepare test
  mkdir "$DIR/src" # 필요한 SQL만 main에서. 빌드하지 않으므로 API 명세는 필요 없다
  git -C "$BE" archive --format=tar main db/grants src/main/resources/db/migration | tar -x -C "$DIR/src"
  say "BE main $(git -C "$BE" rev-parse --short 'main^{commit}')의 권한 SQL"
  start_containers
  MYSQL_ROOT_PASSWORD="$PW" docker run -d --pull=never --cidfile "$DIR/mysql-other.cid" --label "$LABEL=$RUN_ID" \
    --tmpfs /var/lib/mysql:size=1g -e MYSQL_ROOT_PASSWORD "$MYSQL_IMAGE" >/dev/null
  verify_container mysql-other
  DB=mysql-other
  wait_for "두 번째 MySQL" mysql_ready
  stop_setup
  seed_audit_rows
  DB=mysql
  stop_setup
  STOP_APPROVED="$(query_as root "$STOP_TARGET_SQL")"
  [ -n "$STOP_APPROVED" ] || fail "승인 기록으로 쓸 대상을 읽지 못했습니다"

  say "정리 중지 확인 시험 중"
  stop_case_running
  stop_case_connected
  stop_case_uncommitted
  stop_case_rolling_back
  stop_case_blind
  stop_case_unrelated
  stop_case_wrong_server
  stop_case_other_paths
  say "정리 중지 확인 시험 통과"
}
