package com.awesomedesk.j_planner.api.v1.auth.google;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Duration;
import lombok.RequiredArgsConstructor;

/**
 * 구글 연결·재인증의 시작 허용 (08 13-9, D-171). 페이지 이동에는 확인표 헤더를 붙일 수 없어서, 이동 직전 {@code POST /me/google/start}가 확인표를
 * 확인한 뒤 이 로그인 세션에 허용을 남기고 이동 요청이 그것을 쓴다. 1분 안에, 그 용도로, 한 번만.
 * 계정을 바꾸면 세션이 새로 만들어져 허용도 사라지므로 이전 회원의 화면에서 바뀐 회원에 구글을 연결할 수 없다.
 */
@RequiredArgsConstructor
public class GoogleStarts {

    static final Duration VALID_FOR = Duration.ofMinutes(1);
    /** 세션 속성: "용도:허용한 시각(밀리초)" */
    private static final String ALLOWED = "jp.googleStart";
    /** 요청 속성: 이 이동 요청에서 이미 쓴 결과 (필터 → MeController) */
    private static final String USED = GoogleStarts.class.getName() + ".used";

    private final Clock clock;
    /** false = 허용이 없어도 시작 (FE가 확인표를 쓰기 전까지의 로컬·tst) */
    private final boolean required;

    public void allowConnect(HttpServletRequest request) {
        allow(request, GoogleFlow.Purpose.CONNECT);
    }

    public void allowReauth(HttpServletRequest request) {
        allow(request, GoogleFlow.Purpose.REAUTH);
    }

    private void allow(HttpServletRequest request, GoogleFlow.Purpose purpose) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.setAttribute(ALLOWED, purpose + ":" + clock.millis());
        }
    }

    public boolean useConnect(HttpServletRequest request) {
        return use(request, GoogleFlow.Purpose.CONNECT);
    }

    public boolean useReauth(HttpServletRequest request) {
        return use(request, GoogleFlow.Purpose.REAUTH);
    }

    /** 허용을 쓴다 — 맞지 않아도 지운다. 같은 요청에서 다시 부르면 처음 결과 그대로 */
    private boolean use(HttpServletRequest request, GoogleFlow.Purpose purpose) {
        if (request.getAttribute(USED) instanceof Boolean before) {
            return before;
        }
        boolean allowed = take(request, purpose) || !required;
        request.setAttribute(USED, allowed);
        return allowed;
    }

    private boolean take(HttpServletRequest request, GoogleFlow.Purpose purpose) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(ALLOWED) instanceof String value)) {
            return false;
        }
        session.removeAttribute(ALLOWED);
        int colon = value.indexOf(':');
        long age = clock.millis() - Long.parseLong(value.substring(colon + 1));
        return value.substring(0, colon).equals(purpose.name()) && age >= 0 && age <= VALID_FOR.toMillis();
    }
}
