-- D-154 (#536): 시간표의 작은 칸에도 Todo 체크칸을 표시할지 — 기본 표시.
-- 기존 회원의 행도 DEFAULT 'Y'로 채워져 지금 화면(작은 체크칸 표시)이 그대로 유지된다.
-- BE를 되돌려도 이 칸은 지우지 않는다: 기본값이 있어 예전 코드도 되고, 회원이 고른 값이 남는다.
ALTER TABLE user_settings
    ADD COLUMN `show_small_todo_checkboxes` VARCHAR(1) NOT NULL DEFAULT 'Y' COMMENT '작은 시간표 칸의 Todo 체크칸 표시 (D-154)' AFTER `show_week_numbers`,
    ADD CONSTRAINT ck_user_settings_show_small_todo_checkboxes CHECK (`show_small_todo_checkboxes` IN ('N', 'Y'));
