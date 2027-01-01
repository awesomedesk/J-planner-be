package com.awesomedesk.j_planner.common.auth;

import com.awesomedesk.j_planner.config.SessionConfig;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.data.redis.RedisIndexedSessionRepository;
import org.springframework.stereotype.Component;

/**
 * 한 번 끝낸 세션은 늦게 끝난 요청이 다시 만들지 못한다 (08 13-1, #333).
 * <p>
 * Spring Session은 끝낸 세션의 본문을 5분 더 두고, 요청이 끝날 때는 세션이 아직 있는지 보지 않고 바뀐 값만 쓴다. 그래서 그 사이 끝낸 세션의
 * 본문이 14일 더 남거나, 로그인 16일 뒤부터는 로그인까지 되살아났다.
 * <ul>
 *   <li>끝낼 때 본문까지 바로 지운다 (어드민의 모든 기기 로그아웃도 본문을 지운다, 07 11-6-1)</li>
 *   <li>저장한 <b>뒤에</b> 본문에 만든 시각이 있는지 본다. 만든 시각은 세션을 처음 저장할 때만 쓰므로, 없으면 이미 끝낸 세션이다 → 방금 쓴 것을 지운다.
 *       저장 전에 보면 확인과 저장 사이에 끝낸 세션을 놓친다</li>
 *   <li>쓰고 지우는 사이에 읽혀도 로그인되지 않는다 — 만든 시각이 없는 본문은 없는 세션으로 읽는다 ({@code SessionConfig})</li>
 * </ul>
 * 로그인을 끝내는 길(기기 로그아웃·비밀번호·이메일·탈퇴·휴면·11번째 기기)이 모두 저장소를 거치므로 여기 한 곳에서 막는다.
 * {@link SessionStoreErrors}가 바깥이라 여기서 나는 Redis 오류의 메시지도 빠진다.
 */
@Aspect
@Component
@Order(SessionStoreErrors.ORDER + 2)
public class EndedSessions {

    /** Spring Session 본문(hash)의 만든 시각 칸 */
    public static final String CREATION_TIME = "creationTime";

    @Around("execution(* org.springframework.session.data.redis.RedisIndexedSessionRepository.deleteById(String)) && args(id)")
    public Object deleteBody(ProceedingJoinPoint call, String id) throws Throwable {
        Object result = call.proceed();
        redis(call).delete(List.of(body(id), expires(id)));
        return result;
    }

    @Around("execution(* org.springframework.session.data.redis.RedisIndexedSessionRepository.save(..)) && args(session)")
    public Object keepEnded(ProceedingJoinPoint call, Session session) throws Throwable {
        Object result = call.proceed();
        RedisOperations<String, Object> redis = redis(call);
        String id = session.getId();
        if (!redis.opsForHash().hasKey(body(id), CREATION_TIME)) {
            redis.delete(List.of(body(id), expires(id)));
            redis.opsForSet().remove(expirations(session), "expires:" + id);
            Object principal = session.getAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME);
            if (principal != null) {
                redis.opsForSet().remove(SessionConfig.NAMESPACE + ":index:" + FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME + ":" + principal, id);
            }
        }
        return result;
    }

    private static RedisOperations<String, Object> redis(ProceedingJoinPoint call) {
        return ((RedisIndexedSessionRepository) call.getTarget()).getSessionRedisOperations();
    }

    private static String body(String id) {
        return SessionConfig.NAMESPACE + ":sessions:" + id;
    }

    private static String expires(String id) {
        return SessionConfig.NAMESPACE + ":sessions:expires:" + id;
    }

    /** 만료 예정표에서 이 세션이 들어간 칸 — 만료 시각의 다음 분 */
    private static String expirations(Session session) {
        Instant expiresAt = session.getLastAccessedTime().plus(session.getMaxInactiveInterval());
        return SessionConfig.NAMESPACE + ":expirations:" + expiresAt.plus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MINUTES).toEpochMilli();
    }
}
