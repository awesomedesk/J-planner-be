package com.awesomedesk.j_planner.common.mail;

/**
 * 보낼 계정 메일 하나 — 글자만 있는 메일(text/plain, UTF-8, D-138). 문안은 {@link AuthMails}가 만든다.
 *
 * @param to      받는 주소 하나
 * @param subject 제목 (이름·이메일·링크 없음)
 * @param text    본문 (줄바꿈은 \n)
 */
public record AuthMail(String to, String subject, String text) {

    /** 받는 주소·이름·링크(토큰)가 로그에 남지 않게 제목만 (SEC-15) */
    @Override
    public String toString() {
        return "AuthMail[subject=" + subject + "]";
    }
}
