-- 1년 지난 감사 기록(audit_logs)을 지우는 프로시저 (D-144, #508). root로, 30-jp-app.sql 뒤에 실행.
-- 앱 계정(jp_app)은 audit_logs를 직접 지울 수 없고 이 프로시저만 부를 수 있다 → 앱 계정이 새도 1년이 안 된 기록은 지울 수 없다.
-- 다시 실행하면 jp_app에 실행 권한을 다시 준다 — 사고로 멈춰 둔 동안에는 실행하지 않는다 (README '정리 멈추기').

-- 프로시저의 주인: 로그인할 수 없게 잠근 계정. 무작위 비밀번호가 화면에 한 번 나오지만 쓸 일이 없으니 적어 두지 않는다
CREATE USER IF NOT EXISTS 'jp_audit_purger'@'localhost' IDENTIFIED BY RANDOM PASSWORD ACCOUNT LOCK;
GRANT SELECT, DELETE ON jp.audit_logs TO 'jp_audit_purger'@'localhost';

DROP PROCEDURE IF EXISTS jp.purge_old_audit_logs;

DELIMITER //
CREATE DEFINER = 'jp_audit_purger'@'localhost' PROCEDURE jp.purge_old_audit_logs()
    SQL SECURITY DEFINER
    COMMENT '1년 지난 감사 기록을 최대 1000행 지우고 지운 수를 돌려준다. 기간·시각은 받지 않는다'
BEGIN
    DECLARE v_time_zone VARCHAR(64) DEFAULT @@SESSION.time_zone;
    DECLARE v_now DATETIME;
    DECLARE v_cutoff DATETIME;
    DECLARE v_deleted INT;

    -- 접속한 쪽은 SET timestamp로 NOW()를 속일 수 있지만 SYSDATE()는 속일 수 없다.
    -- 단, 서버를 --sysdate-is-now로 켜면 SYSDATE()도 속는다 → 일부러 1970년으로 바꿔 보고 따라오면 지우지 않고 멈춘다
    SET SESSION timestamp = 1;
    SET v_now = SYSDATE();
    SET SESSION timestamp = DEFAULT;
    IF v_now < '2000-01-01' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'purge_old_audit_logs: SYSDATE follows the session timestamp';
    END IF;

    -- created_at은 한국 시간. 접속한 쪽이 시간대를 바꿔 두었어도 한국 시간으로 읽고, 그 연결의 시간대는 되돌린다
    SET SESSION time_zone = '+09:00';
    SET v_now = SYSDATE();
    SET SESSION time_zone = v_time_zone;
    SET v_cutoff = v_now - INTERVAL 1 YEAR;

    DELETE FROM jp.audit_logs WHERE created_at < v_cutoff ORDER BY created_at, audit_id LIMIT 1000;
    SET v_deleted = ROW_COUNT();
    SELECT v_deleted AS deleted;
END//
DELIMITER ;

-- 주인에게도 실행 권한이 있어야 주인 권한으로 돈다
GRANT EXECUTE ON PROCEDURE jp.purge_old_audit_logs TO 'jp_audit_purger'@'localhost';
GRANT EXECUTE ON PROCEDURE jp.purge_old_audit_logs TO 'jp_app'@'%';

-- 확인: account_locked = Y, definer = jp_audit_purger@localhost, security_type = DEFINER
SELECT user, host, account_locked FROM mysql.user WHERE user = 'jp_audit_purger';
SELECT definer, security_type FROM information_schema.routines WHERE routine_schema = 'jp' AND routine_name = 'purge_old_audit_logs';
