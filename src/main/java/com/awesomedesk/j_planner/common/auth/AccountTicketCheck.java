package com.awesomedesk.j_planner.common.auth;

import com.awesomedesk.j_planner.common.error.ApiException;
import com.awesomedesk.j_planner.common.error.ErrorCode;
import com.awesomedesk.j_planner.common.metrics.SecurityMetrics;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 다른 탭에서 계정이 바뀐 화면의 요청을 막는다 (08 13-9, D-153·171). 요청의 확인표({@link AccountTickets})와 지금 로그인한 회원이 다르면
 * 컨트롤러에 가기 전에 409, 없거나 읽을 수 없으면 428 — 자료를 읽거나 저장하지 않고, 바뀐 회원의 요청 횟수·감사 기록도 남기지 않는다.
 * <ul>
 *   <li>로그인이 필요한 API는 <b>기본으로 확인한다</b>. {@code /auth/**}·{@code /health}는 WebConfig가 빼고, 나머지 예외는 {@link #NOT_CHECKED}뿐</li>
 *   <li>{@code app.account-ticket.required=false}(FE가 확인표를 붙이기 전까지의 로컬·tst)면 <b>없는</b> 요청만 통과시키고 센다</li>
 * </ul>
 * 이 클래스 자체는 인터셉터가 아니다 (WebMvcTest에 끌려 들어가지 않게, {@code RequestLimits}와 같음).
 */
@Component
public class AccountTicketCheck {

    public static final String HEADER = "X-JP-Account-Ticket";

    /** 확인표를 받는 곳, 로그인 없이 쓰는 메일 링크, 헤더를 붙일 수 없는 구글 이동(GoogleStarts가 대신) */
    private static final Set<String> NOT_CHECKED = Set.of("GET /api/v1/me", "POST /api/v1/me/email/verify",
        "GET /api/v1/me/identities/google/connect", "GET /api/v1/me/reauth/google");
    /** 확인이 목적인 API — 필수가 아닐 때도 확인표가 있어야 한다 */
    private static final Set<String> ALWAYS_REQUIRED = Set.of("GET /api/v1/me/account-check", "POST /api/v1/me/google/start");

    private final AccountTickets tickets;
    private final SecurityMetrics metrics;
    private final boolean required;

    public AccountTicketCheck(AccountTickets tickets, SecurityMetrics metrics, @Value("${app.account-ticket.required:true}") boolean required) {
        this.tickets = tickets;
        this.metrics = metrics;
        this.required = required;
        metrics.accountTicketRequired(required);
    }

    public HandlerInterceptor interceptor() {
        return new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                check(request);
                return true;
            }
        };
    }

    private void check(HttpServletRequest request) {
        String api = request.getMethod() + " " + request.getRequestURI().substring(request.getContextPath().length());
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (NOT_CHECKED.contains(api) || auth == null || !(auth.getPrincipal() instanceof AuthUser user)) {
            return;
        }
        String ticket = request.getHeader(HEADER);
        if (ticket == null) {
            metrics.accountTicketRejected("MISSING");
            if (required || ALWAYS_REQUIRED.contains(api)) {
                throw new ApiException(ErrorCode.CLIENT_UPDATE_REQUIRED);
            }
            return;
        }
        switch (tickets.check(user.userId(), ticket)) {
            case MATCH -> { }
            case CHANGED -> {
                metrics.accountTicketRejected("CHANGED");
                throw new ApiException(ErrorCode.ACCOUNT_CHANGED);
            }
            case UNREADABLE -> {
                metrics.accountTicketRejected("UNREADABLE");
                throw new ApiException(ErrorCode.CLIENT_UPDATE_REQUIRED);
            }
        }
    }
}
