# 서비스 DB 계정·권한 (#499, 설계 07 11-6)

**아직 어떤 DB에도 적용하지 않았다.** Flyway에 넣지 않는다 — 환경마다 계정이 다르다. 운영 적용은 대표님 승인 뒤, 서버를 만들 때 root로 한다.
목적: 앱 계정이 뚫려도 보안 감사 기록(`audit_logs`)을 고치거나 지우지 못하게 한다.

## 실행 순서

1. `10-accounts.sql` — `jp_app`(앱), `jp_migrate`(Flyway) 만들기. 비밀번호 자리표시자는 비밀 저장소 값으로 바꾼다 (예: `envsubst < 10-accounts.sql | mysql -uroot -p`). 실제 값을 저장소에 쓰지 않는다
2. `20-jp-migrate.sql` — 마이그레이션 전에
3. BE를 `JP_DB_USERNAME=jp_migrate`로 한 번 켜서 마이그레이션하고 끈다. 이때는 아직 `jp_app`으로 켤 수 없다 (테이블 권한이 없어서 시작에 실패한다)
4. `30-jp-app.sql` — 테이블이 생긴 뒤에. 끝의 `SHOW GRANTS` 결과를 확인
5. BE를 `JP_DB_USERNAME=jp_app`, `SPRING_FLYWAY_ENABLED=false`로 켠다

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
- `audit_logs`를 1년 뒤 지우는 작업은 아직 없다. 만들 때는 `jp_app`이 아닌 별도 계정이 필요하다
- 앱 계정은 가짜 감사 기록을 더할 수는 있다. DB 관리자(root)와 `jp_migrate`는 이 제한의 대상이 아니다
