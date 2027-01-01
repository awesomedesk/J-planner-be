package com.awesomedesk.j_planner.common.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import java.io.IOException;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Component;

/**
 * Redis가 답하지 않으면 한 요청에서 한 번만 기다린다 (#333).
 * <p>
 * 세션은 권한 확인·응답 쓰기·요청 끝·오류 주소({@code /error})에서 저마다 Redis를 다시 찾는다. 그래서 장애 때는 한 요청이 여섯 번까지
 * 이어서 기다려, 대기 시간을 2초로 줄여도 FE의 제한 시간 10초를 넘는다. 이 요청에서 이미 기다리다 실패했으면 그 뒤로는 바로 실패시킨다.
 * <ul>
 *   <li>다음 요청은 처음부터 다시 물어본다 — 돌아온 Redis를 바로 쓴다</li>
 *   <li>세션 끝내기({@code deleteById})는 이미 실패한 요청에서도 해 본다: 취소된 로그인의 세션을 남기지 않게 (LoginService)</li>
 *   <li>요청 밖(정기 작업)은 그대로</li>
 * </ul>
 * {@link SessionStoreErrors}가 바깥이라 여기서는 원래 예외의 종류를 본다.
 */
@Aspect
@Component
@Order(SessionStoreErrors.ORDER + 1)
public class RedisWaits {

    private static final String FAILED = RedisWaits.class.getName() + ".failed";
    private static final ThreadLocal<ServletRequest> REQUEST = new ThreadLocal<>();

    /** 세션 필터보다 바깥의 필터. 오류 주소로 다시 부를 때도 같은 요청이라 표시가 이어진다 */
    public static void filter(ServletRequest request, ServletResponse response, FilterChain chain) throws IOException, ServletException {
        ServletRequest outer = REQUEST.get();
        REQUEST.set(request);
        try {
            chain.doFilter(request, response);
        } finally {
            if (outer == null) {
                REQUEST.remove();
            } else {
                REQUEST.set(outer);
            }
        }
    }

    @Around("execution(* org.springframework.session.SessionRepository+.*(..))"
        + " || execution(* com.awesomedesk.j_planner.common.ratelimit.RateLimits.*(..))"
        + " || execution(* com.awesomedesk.j_planner.api.v1.auth.LoginRateLimiter.*(..))")
    public Object waitOnce(ProceedingJoinPoint call) throws Throwable {
        ServletRequest request = REQUEST.get();
        if (request == null) {
            return call.proceed();
        }
        if (request.getAttribute(FAILED) != null && !call.getSignature().getName().equals("deleteById")) {
            throw new QueryTimeoutException("이 요청에서 이미 Redis를 기다리다 실패했습니다.");
        }
        try {
            return call.proceed();
        } catch (QueryTimeoutException | DataAccessResourceFailureException e) { // 답이 없음 · 연결이 안 됨
            request.setAttribute(FAILED, true);
            throw e;
        }
    }
}
