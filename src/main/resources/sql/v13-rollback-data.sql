-- V13 되돌리기 (데이터만, #333). V13을 모르는 예전 코드(680512a까지)로 되돌리기 "전에" 돌린다.
-- 순서: ① 서버를 모두 멈춘다 ② 이 SQL ③ 마지막 SELECT 두 값이 모두 0인지 확인 ④ 예전 코드를 켠다.
-- 이걸 빼먹고 예전 코드를 켜면, 그 코드로 복원한 회원의 구글 이메일은 사라진다 (백업에서만 찾을 수 있음).
-- google_email 칸과 Flyway V13 이력은 그대로 둔다 — 예전 코드는 둘 다 무시한다. 두 번 돌려도 같다.
-- 쓰는 DB를 먼저 고른다 (예: USE jp;). 운영 DB는 대표님 승인 뒤에만.
START TRANSACTION;

UPDATE user_identities i
    JOIN dormant_profiles d ON d.user_id = i.user_id
SET i.email_at_link = d.google_email
WHERE i.provider = 'GOOGLE' AND d.google_email IS NOT NULL AND i.email_at_link IS NULL;

UPDATE dormant_profiles d
    JOIN user_identities i ON i.user_id = d.user_id AND i.provider = 'GOOGLE'
SET d.google_email = NULL
WHERE d.google_email = i.email_at_link;

COMMIT;

SELECT (SELECT COUNT(*) FROM dormant_profiles WHERE google_email IS NOT NULL) AS not_returned,
       (SELECT COUNT(*) FROM dormant_profiles d JOIN user_identities i ON i.user_id = d.user_id AND i.provider = 'GOOGLE'
        WHERE d.google_email IS NOT NULL AND i.email_at_link <> d.google_email) AS different_values;
