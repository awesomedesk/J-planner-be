package com.awesomedesk.j_planner.common.mail;

/** 계정 메일 보내기 실패 (#333) — 빨강 단계 자리 */
public class MailDeliveryException extends RuntimeException {

    private final String type;

    public MailDeliveryException(String type, String message) {
        super(message);
        this.type = type;
    }

    public String type() {
        return type;
    }
}
