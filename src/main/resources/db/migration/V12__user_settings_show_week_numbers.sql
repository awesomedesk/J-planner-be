-- D-130 (대표님 #448): 달력 주차 표시 선택 — 월간·PC 주간에 같이 적용, 기본 표시.
-- 기존 회원의 행도 DEFAULT 'Y'로 채워져 지금 화면(월간 주차 표시)이 그대로 유지된다.
ALTER TABLE user_settings
    ADD COLUMN `show_week_numbers` VARCHAR(1) NOT NULL DEFAULT 'Y' COMMENT '주차 표시 (D-130)' AFTER `slot_minutes`,
    ADD CONSTRAINT ck_user_settings_show_week_numbers CHECK (`show_week_numbers` IN ('N', 'Y'));
