package com.awesomedesk.j_planner.common.auth;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;

/** 로그인 기록을 로그인부터 최대 30일로 (#333) — 빨강 단계 자리: 아직 아무것도 하지 않는다 */
public class SessionLifetimeFilter implements Filter {

    public SessionLifetimeFilter(Clock clock, Duration maxAge, Duration idle) {
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain) throws IOException, ServletException {
        chain.doFilter(request, response);
    }
}
