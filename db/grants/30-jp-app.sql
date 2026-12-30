-- 앱 계정 권한 (#499, 07 11-6). root로, BE 마이그레이션 뒤에 실행 (테이블이 있어야 한다).
-- 테이블마다 준다. MySQL 권한은 더해지기만 하므로 jp.* 전체 권한을 주면 audit_logs 제한이 사라진다.
-- 새 테이블을 만드는 마이그레이션에는 여기 한 줄을 더하고 서버에서도 실행한다 (GrantFilesTest가 빠뜨림을 잡는다).
-- 뷰(v_member_*)와 flyway_schema_history는 앱이 쓰지 않아 주지 않는다.

-- 감사 기록: 더하기·읽기만. 고치기(UPDATE)·지우기(DELETE)·비우기(TRUNCATE = DROP)는 거부된다
GRANT SELECT, INSERT ON jp.audit_logs TO 'jp_app'@'%';

-- 작성 데이터 (DELETE: 30일 지난 삭제 데이터 정리, 탈퇴, 휴면 4년 뒤 삭제)
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.categories TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.calendars TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.calendar_details TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.todos TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.ddays TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.diaries TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.memos TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.user_settings TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.sidebar_items TO 'jp_app'@'%';

-- 회원·로그인 (DELETE: 탈퇴, 휴면 복원·삭제, 만료된 임시 가입·링크 정리)
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.users TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.password_credentials TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.pending_signups TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.auth_tokens TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.user_identities TO 'jp_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON jp.dormant_profiles TO 'jp_app'@'%';

-- 확인: 위 줄과 USAGE, (40-audit-purge.sql 뒤라면) PROCEDURE 실행 권한 하나만 보여야 한다. ON `jp`.* 나 ON *.* 줄이 보이면 audit_logs 제한이 듣지 않는다
SHOW GRANTS FOR 'jp_app'@'%';
