package com.awesomedesk.j_planner.api.v1.user;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 회원 행 잠금 (#499). 비밀번호·메일 링크를 바꾸는 작업은 트랜잭션 안에서 이것을 <b>auth_tokens보다 먼저</b> 부른다 —
 * 같은 회원의 작업이 한 줄로 서고, 잠그는 순서가 같아 교착이 없다. 로그인·휴면(DormantAccounts)도 같은 행을 잠근다.
 */
@Component
@RequiredArgsConstructor
public class MemberLock {

    private final JdbcTemplate jdbc;

    /** 트랜잭션이 끝날 때까지 회원 행을 잠근다. 회원이 없으면 null */
    public State lock(long userId) {
        List<Map<String, Object>> found = jdbc.queryForList("SELECT suspended_at, updated_at FROM users WHERE user_id = ? FOR UPDATE", userId);
        return found.isEmpty() ? null
            : new State(found.getFirst().get("suspended_at") != null, (LocalDateTime) found.getFirst().get("updated_at"));
    }

    /** @param updatedAt 이름·이메일 변경, 휴면 복원, 어드민의 정지·해제(07 11-6) 때 바뀐다 */
    public record State(boolean suspended, LocalDateTime updatedAt) {
    }
}
