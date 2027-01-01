package com.awesomedesk.j_planner.api.v1.user;

import com.awesomedesk.j_planner.common.error.ApiException;
import com.awesomedesk.j_planner.common.error.ErrorCode;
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

    /**
     * 회원의 작성 데이터를 추가·수정·삭제·이동하기 전에, 트랜잭션의 <b>맨 처음</b>에 부른다 (#333). 회원 행을 공유로 잠근다 — 쓰는 요청끼리는 기다리지 않는다.
     * 탈퇴(AccountDeletionService.deleteRows)도 회원 행부터 잠그므로 늦은 쪽이 아무것도 잡지 않은 채 여기서 기다린다.
     * 부르지 않으면 외래 키 검사나 여러 행 수정이 탈퇴와 다른 순서로 잠가 서로 기다리거나(교착, 500), 이미 지운 행을 고치려다 500이 된다.
     *
     * @throws ApiException 로그인 확인을 지난 사이 탈퇴해 회원이 없으면 401 UNAUTHENTICATED
     */
    public void holdForWrite(long userId) {
        if (jdbc.queryForList("SELECT user_id FROM users WHERE user_id = ? FOR SHARE", Long.class, userId).isEmpty()) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
    }

    /** @param updatedAt 이름·이메일 변경, 휴면 복원, 어드민의 정지·해제(07 11-6) 때 바뀐다 */
    public record State(boolean suspended, LocalDateTime updatedAt) {
    }
}
