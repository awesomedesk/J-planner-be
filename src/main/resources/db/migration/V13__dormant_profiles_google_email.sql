-- ============================================================
-- V13: 휴면 회원의 구글 이메일도 분리 보관 (#333, D-061)
-- 설계 문서: j-planner-product/07-db-design.md 11-2 (dormant_profiles, user_identities)
-- ============================================================

-- 휴면이면 user_identities.email_at_link(내 계정 화면 표시용)를 여기로 옮기고 그 칸은 비운다. 로그인하면 돌려놓는다.
-- 구글 번호(provider_subject)는 휴면 회원이 구글로 다시 로그인할 때 찾는 값이라 제자리에 둔다.
-- 찾기·유일 검사에는 쓰지 않으므로 인덱스가 없다. 어드민 계정(jp_admin)은 칸 단위 권한이라 이 칸을 읽을 수 없다.
--
-- 실행 단위: ① 칸 더하기는 MySQL이 그 자리에서 커밋한다 (되돌아가지 않음).
--           ② 복사 + ③ 비우기 + Flyway 이력 행은 한 트랜잭션이다 (Flyway가 커밋). 커밋 전에 끊기면 셋 다 취소되고 칸만 남는다.
-- 그래서 처음부터 다시 돌려도 되게 만들었다: 칸이 있으면 ①은 건너뛰고, ②③은 아직 안 옮긴 값만 다룬다.
-- 이력에 실패 행(success = 0)이 남았으면 flyway repair 뒤에, 없으면 그냥 다시 시작한다. 칸을 지우지 않는다 (V13RecoveryTest).

-- ① ALGORITHM=INSTANT: 테이블을 다시 쓰지 않는다. 그렇게 못 하면 오래 잠그는 대신 바로 실패한다
SET @add_google_email = IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema = DATABASE() AND table_name = 'dormant_profiles' AND column_name = 'google_email') = 0,
    'ALTER TABLE dormant_profiles ADD COLUMN `google_email` VARCHAR(254) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT ''휴면 전 연결된 구글 이메일 (소문자, 표시용)'' AFTER `name`, ALGORITHM=INSTANT',
    'DO 0');
PREPARE add_google_email FROM @add_google_email;
EXECUTE add_google_email;
DEALLOCATE PREPARE add_google_email;

-- ② 이미 휴면인 회원의 값 복사 — 원래 칸이 빈 행은 건드리지 않는다 (이미 옮긴 값을 NULL로 덮어쓰지 않게)
UPDATE dormant_profiles d
    JOIN user_identities i ON i.user_id = d.user_id AND i.provider = 'GOOGLE'
SET d.google_email = i.email_at_link
WHERE i.email_at_link IS NOT NULL;

-- ③ 똑같이 복사된 것이 확인된 행만 원래 칸을 비운다
UPDATE user_identities i
    JOIN dormant_profiles d ON d.user_id = i.user_id
SET i.email_at_link = NULL
WHERE i.provider = 'GOOGLE' AND i.email_at_link = d.google_email;
