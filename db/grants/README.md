# 서비스 DB 계정·권한 (#499, 설계 07 11-6)

**아직 어떤 DB에도 적용하지 않았다.** Flyway에 넣지 않는다 — 환경마다 계정이 다르다. 운영 적용은 대표님 승인 뒤, 서버를 만들 때 root로 한다.
목적: 앱 계정이 뚫려도 보안 감사 기록(`audit_logs`)을 고치거나 지우지 못하게 한다.

## 실행 순서

1. `10-accounts.sql` — `jp_app`(앱), `jp_migrate`(Flyway) 만들기. 비밀번호 자리표시자는 비밀 저장소 값으로 바꾼다 (예: `envsubst < 10-accounts.sql | mysql -uroot -p`). 실제 값을 저장소에 쓰지 않는다
2. `20-jp-migrate.sql` — 마이그레이션 전에
3. BE를 `JP_DB_USERNAME=jp_migrate`로 한 번 켜서 마이그레이션하고 끈다. 이때는 아직 `jp_app`으로 켤 수 없다 (테이블 권한이 없어서 시작에 실패한다)
4. `30-jp-app.sql` — 테이블이 생긴 뒤에. 끝의 `SHOW GRANTS` 결과를 확인
5. `40-audit-purge.sql` — 1년 지난 감사 기록을 지우는 프로시저 (아래). `jp_app`에는 실행 권한만 준다
6. BE를 `JP_DB_USERNAME=jp_app`, `SPRING_FLYWAY_ENABLED=false`로 켠다

이미 쓰던 계정을 바꾸는 경우: 예전 계정에 `jp.*` 전체 권한이 있으면 그 계정으로는 제한이 듣지 않는다. BE를 `jp_app`으로 바꾼 뒤 예전 계정을 정리한다.
예전 계정이 회원 현황 뷰(V9)를 만들었으면 뷰의 DEFINER라서, 계정을 지우기 전에 뷰를 `jp_migrate`로 다시 만들어야 한다.

## Flyway 계정 나누기

BE는 켜질 때 마이그레이션을 실행한다. `jp_app`에는 테이블 변경 권한이 없으므로 계정을 따로 준다.

- **권장**: 배포할 때만 위 3번처럼 `jp_migrate`로 한 번 켰다가 끄고, 평소에는 `jp_app` + `SPRING_FLYWAY_ENABLED=false`로 켠다. 새 테이블이 있으면 그 사이에 4번을 다시 실행한다. 마이그레이션을 빠뜨려도 앱이 알려 주지 않으니 배포 순서에 넣는다
- 다른 방법: `jp_app`으로 켜면서 `SPRING_FLYWAY_USER=jp_migrate`, `SPRING_FLYWAY_PASSWORD=…`를 함께 준다. 새 테이블이 없는 배포에서만 된다. 앱 서버의 환경 변수가 새면 `jp_migrate`도 새어 `audit_logs`를 지울 수 있다

## 막히지 않는 작업

| 작업 | 지우는 테이블 |
|---|---|
| 탈퇴, 휴면 4년 뒤 삭제 (`AccountDeletionService`) | 작성 데이터 전부, 로그인 정보, `dormant_profiles`, `users` |
| 휴면·복원 (`DormantAccounts`) | `dormant_profiles` |
| 30일 지난 삭제 데이터 정리 (`DeletedContentPurger`) | 일정·Todo·D-Day·일기·메모·카테고리 |
| 만료된 임시 가입·링크 정리 | `pending_signups`, `auth_tokens` |

모두 `30-jp-app.sql`에서 DELETE를 가진다. `audit_logs`에는 이 작업들도 기록을 더하기만 한다.

- `GrantFilesTest`가 마이그레이션의 모든 테이블이 `30-jp-app.sql`에 있는지, 소스가 `audit_logs`에 INSERT·SELECT만 하는지 파일로 확인한다. 실제 MySQL에서 거부되는지는 `ops/qa-env/qa-env.sh test`가 임시 DB로 확인한다 — **아직 실행하지 않았다** (승인 대기)
- 앱 계정은 가짜 감사 기록을 더할 수는 있다. DB 관리자(root)와 `jp_migrate`는 이 제한의 대상이 아니다

## 1년 지난 감사 기록 정리 (D-144, #508)

BE가 매일 05:10(한국 시간)에 프로시저 `jp.purge_old_audit_logs`를 부른다. 한 번에 1,000행, 하루 최대 5만 행. **기본은 꺼짐**이고 운영에서 켜는 일은 대표님 승인을 받는다.

- 기간(1년)과 시각은 프로시저 안에 있다. 부르는 쪽은 아무 값도 넘기지 못하고, 연결의 시각(`SET timestamp`)이나 시간대를 바꿔도 DB 서버의 실제 시각을 쓴다
- MySQL을 `--sysdate-is-now` 옵션으로 켜면 시각을 속일 수 있게 되므로 쓰지 않는다. 켜져 있으면 프로시저가 지우지 않고 멈추게 했다
- 주인 계정 `jp_audit_purger`는 잠겨 있어 로그인할 수 없다

### 켜기

1. `40-audit-purge.sql`을 실행하고 끝의 확인 결과를 본다
2. `JP_AUDIT_LOG_PURGE_ENABLED=true`, `JP_AUDIT_LOG_PURGE_DRY_RUN=true`로 BE를 켜고, 05:10 뒤 로그의 대상 개수를 본다
3. 개수가 맞으면 `JP_AUDIT_LOG_PURGE_DRY_RUN`을 빼고 다시 켠다

### 정리 멈추기 (사고 조사)

> **임시 DB에서 검증함, 운영 미확인 (#563).** 2027-01-02에 `ops/qa-env/qa-env.sh stop-check` 8가지가 통과했다. 운영 DB의 계정·설정·복제 구성은 확인하지 않았다.
> 지정 담당자와 접속 방법, 운영 권한 변경 승인이 정해질 때까지 D-179의 긴급 중지는 쓸 수 없고, 매번 사전 승인을 받는다.

순서는 가-1 → 나 → 가-2 → 가-3 → 가-4. "가"는 조회만 하고, 바꾸는 명령은 "나"에 하나뿐이다. 권한을 거둔 **뒤에** 가-2와 가-3을 봐야 그 사이 새 정리가 시작되지 않는다.
지표와 알림으로는 중지를 확인하지 않는다. 실제 서버 이름과 조회 결과는 비공개 기록지에만 적는다.

#### 가-1. 서버·대상·접속 권한 확인 (조회만)

```sql
SELECT CURRENT_USER(), @@hostname, @@server_uuid;
SHOW GRANTS;
SELECT routine_schema, routine_name, definer FROM information_schema.routines
 WHERE routine_schema = 'jp' AND routine_name = 'purge_old_audit_logs';
SELECT name, enabled FROM performance_schema.setup_consumers
 WHERE name IN ('global_instrumentation', 'thread_instrumentation', 'events_statements_current');
SELECT name, enabled FROM performance_schema.setup_instruments
 WHERE name IN ('statement/sql/call_procedure', 'statement/sp/stmt');
SELECT COUNT(*) AS not_watched FROM performance_schema.threads
 WHERE type = 'FOREGROUND' AND instrumented = 'NO';
SHOW GLOBAL STATUS LIKE 'Performance_schema_thread_instances_lost';
```

아래가 모두 맞아야 다음으로 간다. **하나라도 다르거나 모르면 여기서 중단한다. 아무것도 바꾸지 않고 대표님께 바로 보고한다.**

- 서버 이름과 `server_uuid`가 승인 기록과 같다
- 접속 계정이 승인된 계정이고 `PROCESS` 권한이 있다
- 정리 프로시저가 한 줄 나오고 주인이 `jp_audit_purger@localhost`다
- 수집 설정 다섯 줄이 모두 `YES`이고, 마지막 두 값은 0이다

#### 나. 권한 변경 (사전 승인 필요)

**D-179만으로는 실행할 수 없다.** 실행 전에 비공개 기록지에 아래가 모두 있어야 한다. 하나라도 없거나 불명확하면 실행하지 않고 바로 보고한다.

- 대표님의 권한 변경 승인과 승인 시각
- 지정 담당자와 접속 계정
- 대상 서버(이름과 `server_uuid`)와 대상 명령
- 격리 시험 통과 기록
- 방금 본 가-1의 결과가 모두 맞음

```sql
-- 승인된 경우에만. 가-1을 본 바로 그 접속에서 실행
REVOKE EXECUTE ON PROCEDURE jp.purge_old_audit_logs FROM 'jp_app'@'%';
```

- BE를 다시 켜지 않아도 된다. 끝난 시각과 결과를 적고 가-2로 간다. 오류가 나면 다른 명령을 시도하지 않고 보고한다
- 멈춰 둔 동안 `40-audit-purge.sql`을 다시 실행하지 않는다 (실행 권한이 되살아난다)
- 다음에 BE를 켤 때 `JP_AUDIT_LOG_PURGE_ENABLED=false`로 바꾼다. 그 전까지는 매일 실패 지표가 1씩 는다
- 실행 권한을 되돌리거나 정리를 다시 켜는 일은 이 승인에 들어 있지 않다

#### 가-2. 다음 실행이 막혔는지 (조회만)

```sql
SELECT user, host, proc_priv FROM mysql.procs_priv
 WHERE db = 'jp' AND routine_name = 'purge_old_audit_logs';
SELECT user, host, db FROM mysql.db WHERE execute_priv = 'Y' AND 'jp' LIKE db;
SELECT user, host FROM mysql.user WHERE execute_priv = 'Y';
SELECT COUNT(*) AS roles FROM mysql.role_edges;
SELECT @@GLOBAL.mandatory_roles;
```

**막힘** = 다섯 가지가 모두 맞을 때

- 첫 결과에는 잠긴 주인 계정 `jp_audit_purger`만 남는다
- 둘째 결과는 0줄이다 (`jp` 전체에 준 실행 권한이 없다)
- 셋째 결과에는 DB 관리자 계정만 있다
- 역할이 0개다. 역할로 받은 권한은 이미 연결된 세션에 남아 있을 수 있다
- `mandatory_roles`가 비어 있다. 모든 계정에 자동으로 붙는 이 역할은 `mysql.role_edges`에 나오지 않는다

`SHOW GRANTS FOR 'jp_app'@'%'` 하나로는 다른 계정이나 역할로 부르는 길을 볼 수 없다.
**막힘을 확인하지 못하면 최종 중지 확인을 보류한다.** 새 정리가 시작될 수 있어 가-3이 0줄이어도 종료로 볼 수 없다.

#### 가-3. 이미 시작한 정리가 끝났는지 (조회만)

가-2에서 막힘을 확인한 뒤에만 판정한다. 직전에 가-1의 권한과 수집 설정을 다시 본다.

① 도는 프로시저가 없는지. 몇 초 간격으로 두 번 모두 0줄이어야 한다.

```sql
SELECT t.processlist_id, t.processlist_user, s.event_name
  FROM performance_schema.events_statements_current s
  JOIN performance_schema.threads t USING (thread_id)
 WHERE s.end_event_id IS NULL
   AND (s.event_name = 'statement/sql/call_procedure' OR s.object_name = 'purge_old_audit_logs');
```

② 그 전에 열린 트랜잭션이 모두 끝났는지. ①이 0줄이 된 뒤에 본다.

```sql
SELECT trx_id, trx_state, trx_mysql_thread_id, trx_rows_modified
  FROM information_schema.innodb_trx;
```

첫 결과의 `trx_id`를 적고 **그 번호가 모두 사라질 때까지** 몇 초마다 다시 본다. 나중에 생긴 번호는 정리 작업이 아니라서 기다리지 않는다.

**종료** = 가-2가 막힘이고, ①이 두 번 모두 0줄이고, ②에서 적은 번호가 모두 사라짐

- `ROLLING BACK`은 아직 끝난 것이 아니다. 연결 번호가 0이어도 마찬가지다
- 시작 시각으로 비교하지 않는다. `trx_started`는 서버 운영체제의 시간대라 한국 시간과 다를 수 있다
- 실행 목록에서 `CALL`을 글자로 찾지 않는다. 프로시저 안에서는 `DELETE`처럼 다른 문장이 보일 수 있다
- 실행 중인 SQL 원문은 조회하거나 옮기지 않는다. 회원 정보가 들어 있을 수 있다
- 강제 종료(`KILL`)는 이 절차에 없다. 다른 회원 작업을 끊을 수 있어 따로 승인받는다

#### 가-4. 기록하고 보고하기

| 다음 실행 (가-2) | 시작한 정리 (가-3) | 보고 |
|---|---|---|
| 막힘 | 종료 | 자동 정리 중지 확인 |
| 막힘 | 끝나지 않음·알 수 없음 | 다음 실행은 막힘. 실행 중인 정리는 **확인 중** |
| 막히지 않음·알 수 없음 | 판정하지 않음 | **최종 중지 확인 보류.** 바로 보고 |

"종료"는 더 지워지지 않는다는 뜻이다. 멈추기 전에 지워진 기록이 없다는 뜻은 아니다.

#### 확인할 수 없는 경우

권한을 바꾸기 전이면 중단하고 보고한다. 바꾼 뒤라면 "확인 중"으로 보고한다. **0줄이라고 종료로 보지 않는다.**

| 조건 | 이유 |
|---|---|
| `PROCESS` 권한이 없음 | 트랜잭션 조회가 거절된다. 실행 목록은 **오류 없이 자기 연결만** 보여 준다 |
| 수집 설정이 꺼졌거나 빠진 연결이 있음 | 정리가 돌고 있어도 가-3 ①에 나오지 않는다 |
| 트랜잭션 목록이 잘렸다는 경고가 나옴 | 일부만 보인다 |
| 다른 서버나 복제본에 접속함 | 정리가 도는 곳이 아닐 수 있다 |
| DB에 접속할 수 없음, BE만 꺼짐 | BE가 꺼져도 DB에서 시작한 작업은 계속될 수 있다 |
| DB가 다시 켜짐 | 이전 실행 기록이 없다. 가-1부터 다시 보고, 되돌리는 중인 트랜잭션도 기다린다 |
| 적은 트랜잭션이 사라지지 않음 | 정리 작업인지 이 조회만으로는 알 수 없다. 계속 기다리며 보고한다 |

### 다시 켜기

1. 조사가 끝났고 필요한 기록을 따로 보관했는지 확인한다. 켜면 밀린 기록이 지워지고 되돌릴 수 없다
2. root로 `GRANT EXECUTE ON PROCEDURE jp.purge_old_audit_logs TO 'jp_app'@'%';`
3. 위 '켜기' 2번부터 (개수만 세기 → 켜기)

### 지표와 알림 이름

| 지표 (Prometheus 이름) | 뜻 |
|---|---|
| `jp_retention_active{job="audit-logs"}` | 1 = 켜져 있고 실제로 지움, 0 = 꺼짐 또는 개수만 세기. 앱이 켜질 때 바로 나온다 |
| `jp_retention_failures_total{job="audit-logs"}` | 실패한 횟수 |
| `jp_retention_oldest_row_timestamp_seconds{table="audit_logs"}` | 가장 오래된 기록의 시각 (0 = 기록 없음 또는 아직 돌지 않음) |
| `jp_retention_oldest_overdue_age_seconds{table="audit_logs"}` | 1년을 넘긴 뒤 얼마나 밀렸는지 |
| `jp_retention_overdue_rows{table="audit_logs"}`, `jp_retention_deleted_total{table="audit_logs"}` | 남은 대상, 지운 수 |
| `jp_retention_last_success{job="audit-logs"}` | 마지막으로 성공한 시각 (0 = 아직 없음·꺼짐) |

알림 규칙 이름(만드는 일은 ADMIN): `JpAuditLogPurgeFailed`(실패가 늘어남), `JpAuditLogPurgeOverdue`(3일 넘게 밀림). 꺼져 있거나 개수만 세는 서버는 `jp_retention_active`로 뺀다.
`job`은 Prometheus가 수집 이름으로 쓰는 태그라, 수집한 뒤에는 위 `job="audit-logs"`가 `exported_job="audit-logs"`로 보인다. ADMIN 규칙이 여기에 맞춰져 있으니 태그 이름을 바꾸지 않는다 (#512).
