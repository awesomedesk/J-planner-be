package com.awesomedesk.j_planner.common.mail;

import com.awesomedesk.j_planner.common.log.EmailMasker;
import java.time.LocalDate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 가짜 메일 발송: 실제로 보내지 않고 로그에 남긴다 (D-074: 도메인 구입 전까지 로컬은 가짜 발송).
 * 로컬에서 가입을 시험할 때 로그의 링크를 브라우저에 붙여 넣는다.
 * <b>로컬에서만 만든다</b> — 서버의 로그에 링크(토큰)가 남으면 안 된다. 테스트 서버(tst)는 {@link CapturedAuthMailer}, 운영(prd)은 실제 발송 구현이 없으면 켜지지 않는다 (#333).
 */
@Slf4j
@Component
@Profile("local & !tst & !prd")
public class LoggingAuthMailer implements AuthMailer {

    private final String from;

    public LoggingAuthMailer(@Value("${app.mail.from}") String from) {
        this.from = from;
    }

    @Override
    public void sendSignupVerification(String to, String name, String link) {
        log.info("[가짜 메일] 가입 인증 from={} to={} — 링크: {}", from, EmailMasker.mask(to), link);
    }

    @Override
    public void sendPasswordReset(String to, String name, String link) {
        log.info("[가짜 메일] 비밀번호 재설정 from={} to={} — 링크: {}", from, EmailMasker.mask(to), link);
    }

    @Override
    public void sendPasswordChanged(String to, String name) {
        log.info("[가짜 메일] 비밀번호 바뀜 알림 from={} to={}", from, EmailMasker.mask(to));
    }

    @Override
    public void sendGoogleLinked(String to, String name) {
        log.info("[가짜 메일] 구글 연결 알림 from={} to={}", from, EmailMasker.mask(to));
    }

    @Override
    public void sendGoogleUnlinked(String to, String name) {
        log.info("[가짜 메일] 구글 연결 해제 알림 from={} to={}", from, EmailMasker.mask(to));
    }

    @Override
    public void sendEmailChange(String to, String name, String link) {
        log.info("[가짜 메일] 이메일 변경 인증 from={} to={} — 링크: {}", from, EmailMasker.mask(to), link);
    }

    @Override
    public void sendEmailChangeRequested(String to, String name) {
        log.info("[가짜 메일] 이메일 변경 요청 알림 from={} to={}", from, EmailMasker.mask(to));
    }

    @Override
    public void sendAccountDeleted(String to, String name) {
        log.info("[가짜 메일] 탈퇴 완료 알림 from={} to={}", from, EmailMasker.mask(to));
    }

    @Override
    public void sendDormantNotice(String to, String name, LocalDate dormantOn, String link) {
        log.info("[가짜 메일] 휴면 안내 from={} to={} — {}까지 로그인하지 않으면 휴면, 링크: {}", from, EmailMasker.mask(to), dormantOn, link);
    }

    @Override
    public void sendDormantRestored(String to, String name) {
        log.info("[가짜 메일] 휴면 복원 알림 from={} to={}", from, EmailMasker.mask(to));
    }
}
