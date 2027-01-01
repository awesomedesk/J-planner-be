package com.awesomedesk.j_planner.api.v1.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awesomedesk.j_planner.api.v1.me.MeService;
import com.awesomedesk.j_planner.api.v1.user.DormantAccounts;
import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.net.ClientIp;
import java.sql.ResultSet;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 로그인 기록(DB)이 취소되면 먼저 저장한 세션(Redis)도 끝낸다 (#333). DB·Redis 없음 */
class LoginRollbackTest {

    private static final long USER = 7;

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PasswordCredentials credentials = mock(PasswordCredentials.class);
    private final PasswordVerifier verifier = mock(PasswordVerifier.class);
    private final DeviceSessions sessions = mock(DeviceSessions.class);
    private final DormantAccounts dormant = mock(DormantAccounts.class);
    private final LoginService service = new LoginService(jdbc, mock(ClientIp.class), credentials, verifier, mock(LoginRateLimiter.class), sessions,
        mock(AuditLogger.class), mock(MeService.class), dormant);
    private final MockHttpServletRequest http = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @BeforeEach
    void passwordIsRight() {
        ResultSet row = mock(ResultSet.class, call -> call.getMethod().getReturnType() == long.class ? (Object) USER : false);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
            .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0)));
        when(credentials.findHash(USER)).thenReturn("hash");
        when(verifier.matches(any(), any())).thenReturn(true);
    }

    @Test
    @DisplayName("세션을 저장한 뒤 DB 커밋이 실패하면 그 세션을 끝내고 오류를 그대로 올린다")
    void commitFails() {
        QueryTimeoutException failure = new QueryTimeoutException("커밋 실패");
        when(dormant.recordLogin(anyLong(), any(), any(), any())).thenAnswer(call -> {
            call.<Runnable>getArgument(3).run();
            throw failure;
        });

        assertThat(catchThrowable(this::login)).isSameAs(failure);
        verify(sessions).start(eq(USER), any(), any());
        verify(sessions).end(http);
    }

    @Test
    @DisplayName("세션을 만들기 전에 실패하면 이 브라우저의 기존 로그인은 건드리지 않는다")
    void failsBeforeSession() {
        QueryTimeoutException failure = new QueryTimeoutException("잠금 대기 시간 초과");
        when(dormant.recordLogin(anyLong(), any(), any(), any())).thenThrow(failure);

        assertThat(catchThrowable(this::login)).isSameAs(failure);
        verify(sessions, never()).end(any());
    }

    private void login() {
        service.login(new LoginRequest("member@test.local", "password"), http, response);
    }
}
