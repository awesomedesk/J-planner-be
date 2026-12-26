-- ============================================================
-- V13: 휴면 회원의 구글 이메일도 분리 보관 (#333, D-061)
-- 설계 문서: j-planner-product/07-db-design.md 11-2 (dormant_profiles, user_identities)
-- ============================================================

-- 휴면이면 user_identities.email_at_link(내 계정 화면 표시용)를 여기로 옮기고 그 칸은 비운다. 로그인하면 돌려놓는다.
-- 구글 번호(provider_subject)는 휴면 회원이 구글로 다시 로그인할 때 찾는 값이라 제자리에 둔다.
-- 찾기·유일 검사에는 쓰지 않으므로 인덱스가 없다. 어드민 계정(jp_admin)은 칸 단위 권한이라 이 칸을 읽을 수 없다.
ALTER TABLE dormant_profiles
    ADD COLUMN `google_email` VARCHAR(254) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '휴면 전 연결된 구글 이메일 (소문자, 표시용)' AFTER `name`;

-- 이미 휴면인 회원의 값 옮기기: 복사한 뒤 원래 칸을 비운다 (한 트랜잭션)
UPDATE dormant_profiles d
    JOIN user_identities i ON i.user_id = d.user_id AND i.provider = 'GOOGLE'
SET d.google_email = i.email_at_link;

UPDATE user_identities i
    JOIN dormant_profiles d ON d.user_id = i.user_id
SET i.email_at_link = NULL
WHERE i.provider = 'GOOGLE';
