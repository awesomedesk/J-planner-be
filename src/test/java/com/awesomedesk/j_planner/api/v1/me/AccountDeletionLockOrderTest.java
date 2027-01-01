package com.awesomedesk.j_planner.api.v1.me;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.auth.Reauthentication;
import com.awesomedesk.j_planner.common.mail.AuthMailer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 탈퇴·휴면 4년 삭제가 잠그는 순서 (#333). DB 없음 — 실제 잠금은 SettingsWithdrawalOverlapAcceptanceTest */
class AccountDeletionLockOrderTest {

    @Test
    @DisplayName("설정 저장과 같게 설정 행을 맨 먼저 잠그고, 지우는 순서는 그대로 사이드바 → 설정 → … → 회원")
    void settingsFirst() {
        List<String> sql = new ArrayList<>();
        JdbcTemplate jdbc = mock(JdbcTemplate.class, call -> {
            sql.add(call.getArgument(0));
            Class<?> type = call.getMethod().getReturnType();
            return type == int.class ? 1 : type == List.class ? List.of() : null;
        });

        new AccountDeletionService(jdbc, mock(Reauthentication.class), mock(DeviceSessions.class), mock(AuditLogger.class), mock(AuthMailer.class),
            new TransactionTemplate(mock(PlatformTransactionManager.class))).deleteRows(7);

        assertThat(sql.getFirst()).contains("FROM user_settings").endsWith("FOR UPDATE");
        assertThat(sql).containsSubsequence("DELETE FROM sidebar_items WHERE user_id = ?", "DELETE FROM user_settings WHERE user_id = ?",
            "DELETE FROM users WHERE user_id = ?");
    }
}
