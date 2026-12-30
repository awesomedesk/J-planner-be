-- Flyway 계정 권한 (#499). root로, 첫 마이그레이션 전에 실행. jp 스키마가 있어야 한다.
-- 테이블·뷰를 만들고 바꾸고, 데이터를 옮기고, flyway_schema_history를 쓴다. audit_logs도 고칠 수 있는 계정이라 배포할 때만 쓴다.
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES, CREATE VIEW, SHOW VIEW ON jp.* TO 'jp_migrate'@'%';
