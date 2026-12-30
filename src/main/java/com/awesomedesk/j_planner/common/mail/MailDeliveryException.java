package com.awesomedesk.j_planner.common.mail;

import com.awesomedesk.j_planner.common.log.LogSafe;

/**
 * 계정 메일 보내기 실패 (#333). 발송 구현이 던진 예외를 {@link com.awesomedesk.j_planner.common.metrics.MailMetricsAspect}가 이것으로 바꾼다.
 * <b>메일 종류와 원래 예외의 클래스 이름만</b> 담는다 — 원래 예외(메시지·원인)는 붙이지 않는다.
 * 업체 SDK·SMTP 예외 메시지에는 받는 주소나 본문(링크 = 토큰)이 들어갈 수 있고, 부르는 쪽 9곳이 {@code log.error("…", e)}로 남기기 때문 (SEC-15, #398).
 * 자세한 원인은 발송 구현이 직접, 주소를 가리고 남긴다.
 */
public class MailDeliveryException extends RuntimeException implements LogSafe {

    private final String type;
    private final String cause;

    public MailDeliveryException(String type, Class<?> cause) {
        super("계정 메일 보내기 실패 type=" + type + " cause=" + cause.getSimpleName(), null, false, true);
        this.type = type;
        this.cause = cause.getSimpleName();
    }

    @Override
    public String logDetail() {
        return "type=" + type + " cause=" + cause;
    }

    /** SIGNUP / RESET / EMAIL_CHANGE / NOTICE (지표 jp_auth_mail_total의 type과 같음) */
    public String type() {
        return type;
    }
}
