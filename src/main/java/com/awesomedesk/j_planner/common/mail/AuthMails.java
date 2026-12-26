package com.awesomedesk.j_planner.common.mail;

import java.time.LocalDate;

/** 계정 메일 10종의 문안 (#333, D-138) — 빨강 단계 자리 */
public final class AuthMails {

    private AuthMails() {
    }

    public static AuthMail signupVerification(String to, String name, String link) {
        return todo(to);
    }

    public static AuthMail passwordReset(String to, String name, String link) {
        return todo(to);
    }

    public static AuthMail passwordChanged(String to, String name) {
        return todo(to);
    }

    public static AuthMail googleLinked(String to, String name) {
        return todo(to);
    }

    public static AuthMail googleUnlinked(String to, String name) {
        return todo(to);
    }

    public static AuthMail emailChange(String to, String name, String link) {
        return todo(to);
    }

    public static AuthMail emailChangeRequested(String to, String name) {
        return todo(to);
    }

    public static AuthMail accountDeleted(String to, String name) {
        return todo(to);
    }

    public static AuthMail dormantNotice(String to, String name, LocalDate dormantOn, String link) {
        return todo(to);
    }

    public static AuthMail dormantRestored(String to, String name) {
        return todo(to);
    }

    private static AuthMail todo(String to) {
        return new AuthMail(to, "", "");
    }
}
