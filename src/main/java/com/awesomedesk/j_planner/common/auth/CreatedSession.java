package com.awesomedesk.j_planner.common.auth;

import java.util.function.Supplier;
import org.aspectj.lang.annotation.AfterReturning;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.annotation.Order;
import org.springframework.session.Session;
import org.springframework.stereotype.Component;

/**
 * {@code request.getSession(true)}가 저장소에 만든 세션을 꺼낸다 (#333).
 * 서블릿의 {@code HttpSession}으로는 요청이 끝나기 전에 저장할 수 없어서, 로그인이 세션을 바로 저장할 때 쓴다 ({@link DeviceSessions#start}).
 */
@Aspect
@Component
@Order(SessionStoreErrors.ORDER + 2)
public class CreatedSession {

    private final ThreadLocal<Session[]> wanted = new ThreadLocal<>();

    /** {@code create}가 이 스레드에서 만든 세션. 만들지 않았으면 예외 */
    Session from(Supplier<?> create) {
        Session[] created = new Session[1];
        wanted.set(created);
        try {
            create.get();
        } finally {
            wanted.remove();
        }
        if (created[0] == null) {
            throw new IllegalStateException("세션 저장소에서 새 세션을 만들지 않았습니다");
        }
        return created[0];
    }

    @AfterReturning(pointcut = "execution(* org.springframework.session.SessionRepository+.createSession())", returning = "session")
    public void remember(Session session) {
        Session[] created = wanted.get();
        if (created != null) {
            created[0] = session;
        }
    }
}
