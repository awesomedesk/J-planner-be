package com.awesomedesk.j_planner.common.auth;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import lombok.RequiredArgsConstructor;

/**
 * 로그인 기록(Redis)이 로그인부터 30일을 넘겨 남지 않게 한다 (#333, D-061).
 * <p>
 * Spring Session은 기록을 "마지막 사용 + 미사용 만료(14일)"까지 둔다. 그대로면 29일째에 쓴 기록이 43일까지 남는다.
 * 그래서 세션을 읽을 때 미사용 만료를 min(14일, 로그인 + 30일까지 남은 시간)으로 맞춘다 — 16일째까지는 14일 그대로.
 * 30일이 지난 세션을 401로 끊는 일은 {@link SessionPolicyInterceptor}가 그대로 한다.
 * <ul>
 *   <li>요청을 감싸기만 하고 먼저 세션을 읽지 않는다: 읽으면 마지막 사용 시각이 바뀌어 14일 기준이 달라진다</li>
 *   <li>로그인 시각이 없는 세션(로그인 전 구글 인가·가입 대기 10분)은 건드리지 않는다</li>
 * </ul>
 */
@RequiredArgsConstructor
public class SessionLifetimeFilter implements Filter {

    private final Clock clock;
    private final Duration maxAge;
    private final Duration idle;

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain) throws IOException, ServletException {
        chain.doFilter(request instanceof HttpServletRequest http ? new LimitedSessionRequest(http) : request, response);
    }

    private HttpSession limit(HttpSession session) {
        if (session != null && session.getAttribute(DeviceSessions.LOGIN_AT) instanceof Long loginAt) {
            long left = (loginAt + maxAge.toMillis() - clock.millis()) / 1000;
            // 0·음수는 Spring Session에서 "만료 없음"이라 최소 1초
            int seconds = (int) Math.max(1, Math.min(idle.toSeconds(), left));
            if (session.getMaxInactiveInterval() != seconds) {
                session.setMaxInactiveInterval(seconds);
            }
        }
        return session;
    }

    private class LimitedSessionRequest extends HttpServletRequestWrapper {

        LimitedSessionRequest(HttpServletRequest request) {
            super(request);
        }

        @Override
        public HttpSession getSession() {
            return limit(super.getSession());
        }

        @Override
        public HttpSession getSession(boolean create) {
            return limit(super.getSession(create));
        }
    }
}
