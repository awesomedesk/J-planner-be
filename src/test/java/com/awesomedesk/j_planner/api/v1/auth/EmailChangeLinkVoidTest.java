package com.awesomedesk.j_planner.api.v1.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awesomedesk.j_planner.api.v1.user.MemberLock;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.error.ApiException;
import com.awesomedesk.j_planner.common.error.ErrorCode;
import java.lang.reflect.Constructor;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 비밀번호 변경·재설정·정지 때 이메일 변경 링크 막기의 순서와 트랜잭션 (#499, DB 없이 가짜 객체).
 * 실제 MySQL 잠금·HTTP 흐름은 {@code EmailChangeLinkVoidAcceptanceTest}가 확인한다.
 */
class EmailChangeLinkVoidTest {

    private static final long USER = 7;
    private static final LocalDateTime REQUESTED = LocalDateTime.of(2026, 9, 25, 8, 0);
    private static final String DELETE_TOKENS = "DELETE FROM auth_tokens WHERE user_id = ? AND purpose = ?";

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final DeviceSessions sessions = mock(DeviceSessions.class);
    private final Map<String, Object> member = new HashMap<>();

    @BeforeEach
    void rows() {
        member.put("suspended_at", null);
        member.put("updated_at", REQUESTED);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenAnswer(call -> call.<String>getArgument(0).contains("FROM users")
            ? List.of(member)
            : List.of(Map.of("user_id", USER, "new_email", "new@example.com", "created_at", REQUESTED)));
        when(jdbc.queryForList(anyString(), eq(Long.class), any(Object[].class))).thenReturn(List.of(USER));
        when(jdbc.queryForMap(anyString(), any(Object[].class))).thenReturn(new HashMap<>());
    }

    @Test
    @DisplayName("비밀번호 변경: 회원 행을 잠그고 → 이메일 변경 링크 삭제 → 다른 기기 로그아웃 → 커밋")
    void passwordChange() {
        create(PasswordChangeService.class).change(USER, "brand-new-password-678", new MockHttpServletRequest());

        InOrder order = inOrder(jdbc, sessions, transactions);
        order.verify(jdbc, atLeastOnce()).queryForList(contains("FOR UPDATE"), any(Object[].class));
        order.verify(jdbc).update(DELETE_TOKENS, USER, "EMAIL_CHANGE");
        order.verify(sessions).endOthers(eq(USER), anyString());
        order.verify(transactions).commit(any());
    }

    @Test
    @DisplayName("비밀번호 재설정: 회원 행을 토큰보다 먼저 잠그고, 이메일 변경 링크도 지우고, 모든 기기 로그아웃까지 한 트랜잭션")
    void passwordReset() {
        create(PasswordResetTokens.class).useAndSetPassword(new byte[32], "hash", REQUESTED);

        InOrder order = inOrder(jdbc, sessions, transactions);
        order.verify(jdbc, atLeastOnce()).queryForList(contains("FROM users"), any(Object[].class));
        order.verify(jdbc).update(DELETE_TOKENS, USER, "EMAIL_CHANGE");
        order.verify(sessions).endAll(USER);
        order.verify(transactions).commit(any());
    }

    @Test
    @DisplayName("정지된 회원의 링크: TOKEN_INVALID, 이메일은 그대로, 링크는 지운다")
    void suspended() {
        member.put("suspended_at", REQUESTED.plusHours(1));
        member.put("updated_at", REQUESTED.plusHours(1));
        assertRefused();
    }

    @Test
    @DisplayName("정지했다가 푼 회원의 예전 링크: 링크를 만든 뒤 회원 행이 바뀌었으므로(updated_at) TOKEN_INVALID")
    void unsuspended() {
        member.put("updated_at", REQUESTED.plusHours(2));
        assertRefused();
    }

    @Test
    @DisplayName("정지된 적 없는 회원의 링크는 그대로 된다")
    void normal() {
        create(EmailChangeService.class).verify(new TokenRequest("some-token"), new MockHttpServletRequest());
        verify(jdbc).update(contains("UPDATE users SET email"), eq("new@example.com"), any(), eq(USER));
    }

    private void assertRefused() {
        assertThatThrownBy(() -> create(EmailChangeService.class).verify(new TokenRequest("some-token"), new MockHttpServletRequest()))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.TOKEN_INVALID));
        verify(jdbc, never()).update(contains("UPDATE users"), any(Object[].class));
        verify(jdbc).update(DELETE_TOKENS, USER, "EMAIL_CHANGE");
        verify(transactions).commit(any());
        verify(sessions, never()).endAll(anyLong(), any());
    }

    /** 생성자에 필요한 것 중 이 테스트가 보는 것만 진짜로, 나머지는 가짜로 채운다 */
    @SuppressWarnings("unchecked")
    private <T> T create(Class<T> type) {
        Constructor<?> constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        Object[] args = Arrays.stream(constructor.getParameterTypes()).map(parameter -> {
            if (parameter == JdbcTemplate.class) {
                return jdbc;
            } else if (parameter == MemberLock.class) {
                return new MemberLock(jdbc);
            } else if (parameter == DeviceSessions.class) {
                return sessions;
            } else if (parameter == TransactionTemplate.class) {
                return new TransactionTemplate(transactions);
            } else if (parameter == Clock.class) {
                return Clock.fixed(Instant.parse("2026-09-25T00:00:00Z"), ZoneId.of("Asia/Seoul"));
            } else if (parameter == String.class) {
                return "http://localhost:3000";
            }
            return mock(parameter);
        }).toArray();
        try {
            return (T) constructor.newInstance(args);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
