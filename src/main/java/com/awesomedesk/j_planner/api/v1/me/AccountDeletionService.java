package com.awesomedesk.j_planner.api.v1.me;

import com.awesomedesk.j_planner.common.audit.AuditEvent;
import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.auth.Reauthentication;
import com.awesomedesk.j_planner.common.log.EmailMasker;
import com.awesomedesk.j_planner.common.log.ErrorSummary;
import com.awesomedesk.j_planner.common.mail.AuthMailer;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 탈퇴 {@code DELETE /me} (US-37 AC2, D-060: 즉시 삭제, 07 11-2: soft delete 없음·CASCADE 없음).
 * 재인증 5분(403) → 감사 기록 ACCOUNT_DELETED(회원 행을 지우기 전에, user_id만) → 모든 기기 로그아웃
 * → 작성 데이터·로그인 정보·회원 행 삭제(한 트랜잭션, FK 순서)와 그 사이 로그인한 기기 로그아웃 → 탈퇴 완료 메일 → 204.
 * 남는 것: audit_logs(user_id 숫자만, 1년 보관). 백업에서 지워지는 주기는 처리방침(US-39·44).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccountDeletionService {

    /** 지우는 순서 — 자식 → 부모 (calendar_details는 calendars를 거쳐서) */
    private static final String[] BY_USER = {
        "todos", "calendars", "ddays", "diaries", "memos", "sidebar_items", "user_settings", "categories",
        "password_credentials", "auth_tokens", "user_identities", "dormant_profiles"
    };

    private final JdbcTemplate jdbc;
    private final Reauthentication reauthentication;
    private final DeviceSessions deviceSessions;
    private final AuditLogger audit;
    private final AuthMailer mailer;
    private final TransactionTemplate transaction;

    public void delete(long userId, HttpServletRequest http) {
        reauthentication.require(http);
        Map<String, Object> member = jdbc.queryForMap("SELECT email, name FROM users WHERE user_id = ?", userId);
        audit.user(userId, AuditEvent.ACCOUNT_DELETED, http, Map.of());
        deviceSessions.endAll(userId, http);
        transaction.executeWithoutResult(status -> {
            deleteRows(userId);
            // 위 로그아웃과 회원 행 잠금 사이에 로그인한 기기 — 잠근 뒤로는 로그인이 기다렸다가 401이 된다 (#333)
            deviceSessions.endAll(userId);
        });
        String email = (String) member.get("email");
        if (email != null) {
            try {
                mailer.sendAccountDeleted(email, (String) member.get("name"));
            } catch (RuntimeException e) {
                log.error("탈퇴 완료 메일 실패: {}", EmailMasker.mask(email), ErrorSummary.safe(e));
            }
        }
    }

    /** 회원의 작성 데이터·로그인 정보·회원 행을 지운다 (한 트랜잭션, FK 순서). 탈퇴와 휴면 4년 뒤 삭제(US-38)가 같이 쓴다 — 새 회원별 테이블은 BY_USER에 */
    public void deleteRows(long userId) {
        transaction.executeWithoutResult(status -> {
            // 작성 데이터를 쓰는 요청(MemberLock.holdForWrite)과 같이 회원 행부터 잠근다 — 끝에서 잠그면 외래 키로 그 행을 잡은 추가와 서로 기다린다 (#333)
            jdbc.queryForList("SELECT user_id FROM users WHERE user_id = ? FOR UPDATE", Long.class, userId);
            // 그다음은 설정 저장(SettingsService.update)과 같이 사이드바보다 설정 행을 먼저 — 사이드바부터 지우면 겹친 저장과 서로 기다려 한쪽이 취소된다 (#333)
            jdbc.queryForList("SELECT user_id FROM user_settings WHERE user_id = ? FOR UPDATE", Long.class, userId);
            jdbc.update("DELETE FROM calendar_details WHERE calendar_id IN (SELECT calendar_id FROM calendars WHERE user_id = ?)", userId);
            for (String table : BY_USER) {
                jdbc.update("DELETE FROM " + table + " WHERE user_id = ?", userId);
            }
            jdbc.update("DELETE FROM users WHERE user_id = ?", userId);
        });
    }
}
