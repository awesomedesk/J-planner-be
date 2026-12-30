-- 서비스 DB 계정 (07 11-6, #499). root로 실행. 비밀번호는 자리표시자 — 실행할 때 비밀 저장소 값으로 바꾼다.
-- 호스트 '%'는 예시. 운영에서는 BE 서버 주소로 좁히고, 아래 파일들의 호스트도 똑같이 바꾼다.
-- IF NOT EXISTS라서 이미 있는 계정의 비밀번호와 권한은 바뀌지 않는다.

-- 앱: 서비스 테이블 읽기·쓰기, audit_logs는 INSERT·SELECT만 (30-jp-app.sql)
CREATE USER IF NOT EXISTS 'jp_app'@'%' IDENTIFIED BY '${JP_APP_DB_PASSWORD}';

-- Flyway: 테이블 변경, 배포할 때만 (20-jp-migrate.sql). 회원 현황 뷰(V9)의 DEFINER가 되므로 나중에 지우면 뷰가 멈춘다
CREATE USER IF NOT EXISTS 'jp_migrate'@'%' IDENTIFIED BY '${JP_MIGRATE_DB_PASSWORD}';
