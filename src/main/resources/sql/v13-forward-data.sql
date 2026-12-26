-- V13 다시 올리기 (데이터만, #333). v13-rollback-data.sql로 되돌렸다가 새 코드를 다시 올릴 때,
-- 또는 V13 적용 뒤 예전 코드가 휴면으로 바꾼 회원이 있을 때 돌린다. V13은 이미 적용으로 기록돼 Flyway가 다시 돌리지 않는다.
-- 순서: ① 서버를 모두 멈춘다 ② 이 SQL ③ 마지막 SELECT가 0인지 확인 ④ 새 코드를 켠다. 두 번 돌려도 같다 (V13의 ②③과 같은 문장).
-- 쓰는 DB를 먼저 고른다 (예: USE jp;). 운영 DB는 대표님 승인 뒤에만.
START TRANSACTION;

UPDATE dormant_profiles d
    JOIN user_identities i ON i.user_id = d.user_id AND i.provider = 'GOOGLE'
SET d.google_email = i.email_at_link
WHERE i.email_at_link IS NOT NULL;

UPDATE user_identities i
    JOIN dormant_profiles d ON d.user_id = i.user_id
SET i.email_at_link = NULL
WHERE i.provider = 'GOOGLE' AND i.email_at_link = d.google_email;

COMMIT;

SELECT COUNT(*) AS not_separated
FROM dormant_profiles d JOIN user_identities i ON i.user_id = d.user_id AND i.provider = 'GOOGLE'
WHERE i.email_at_link IS NOT NULL;
