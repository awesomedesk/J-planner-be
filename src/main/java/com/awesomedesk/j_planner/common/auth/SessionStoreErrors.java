package com.awesomedesk.j_planner.common.auth;

import com.awesomedesk.j_planner.common.log.ErrorSummary;
import org.aspectj.lang.annotation.AfterThrowing;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 세션 저장소(Redis) 오류의 메시지를 뺀다 (US-44, #333).
 * 세션은 필터와 응답을 쓰는 중에 읽고 저장해서, 실패하면 우리 오류 처리기 밖의 스프링 MVC(WARN)·스프링 시큐리티(ERROR)가 예외를
 * 메시지째 기록하거나 서버로 넘긴다. 저장소에서 나오는 순간 메시지를 뺀 사본(종류·코드·발생 위치)으로 바꾼다.
 * 실패는 삼키지 않고 그대로 던진다.
 */
@Aspect
@Component
@Order(SessionStoreErrors.ORDER)
public class SessionStoreErrors {

    /** 저장소에 거는 것 가운데 가장 바깥 — {@link EndedSessions}에서 난 오류도 거친다 */
    static final int ORDER = 0;

    @AfterThrowing(pointcut = "execution(* org.springframework.session.SessionRepository+.*(..))", throwing = "e")
    public void withoutMessage(RuntimeException e) {
        throw ErrorSummary.safe(e);
    }
}
