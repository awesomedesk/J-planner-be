package com.awesomedesk.j_planner.common.metrics;

import com.awesomedesk.j_planner.common.mail.MailDeliveryException;
import lombok.RequiredArgsConstructor;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

/**
 * 계정 메일 보내기마다 {@code jp_auth_mail_total{type, result}}를 센다 (US-41). 보내는 쪽 코드(try/catch)는 그대로 — 예외는 다시 던진다.
 * 실패(RuntimeException)는 {@link MailDeliveryException}(종류·원인 클래스 이름만)으로 바꿔 던진다 — 받는 주소·링크(토큰)가 부르는 쪽 로그에 남지 않게 (#333, SEC-15).
 * Error는 바꾸지 않는다.
 * type: 가입 인증 SIGNUP, 비밀번호 재설정 RESET, 새 이메일 인증 EMAIL_CHANGE, 나머지 알림(비밀번호 바뀜·구글 연결·휴면 안내 …) NOTICE.
 */
@Aspect
@Component
@RequiredArgsConstructor
public class MailMetricsAspect {

    private final SecurityMetrics metrics;

    @Around("execution(* com.awesomedesk.j_planner.common.mail.AuthMailer+.send*(..))")
    public Object count(ProceedingJoinPoint joinPoint) throws Throwable {
        String type = type(joinPoint.getSignature().getName());
        try {
            Object result = joinPoint.proceed();
            metrics.mail(type, "SENT");
            return result;
        } catch (MailDeliveryException e) {
            metrics.mail(type, "FAILED");
            throw e;
        } catch (RuntimeException e) {
            metrics.mail(type, "FAILED");
            throw new MailDeliveryException(type, e.getClass());
        } catch (Throwable e) {
            metrics.mail(type, "FAILED");
            throw e;
        }
    }

    static String type(String method) {
        return switch (method) {
            case "sendSignupVerification" -> "SIGNUP";
            case "sendPasswordReset" -> "RESET";
            case "sendEmailChange" -> "EMAIL_CHANGE";
            default -> "NOTICE";
        };
    }
}
