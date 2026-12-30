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

1. root로 실행 권한을 거둔다. BE를 다시 켜지 않아도 되고, 앱이 뚫려도 되돌릴 수 없다
   ```sql
   REVOKE EXECUTE ON PROCEDURE jp.purge_old_audit_logs FROM 'jp_app'@'%';
   ```
2. `SHOW GRANTS FOR 'jp_app'@'%';`에 `PROCEDURE` 줄이 없는지 본다
3. 다음에 BE를 켤 때 `JP_AUDIT_LOG_PURGE_ENABLED=false`로 바꾼다. 그 전까지는 매일 실패 지표가 1씩 는다
4. 멈춰 둔 동안 `40-audit-purge.sql`을 다시 실행하지 않는다 (실행 권한이 되살아난다)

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
