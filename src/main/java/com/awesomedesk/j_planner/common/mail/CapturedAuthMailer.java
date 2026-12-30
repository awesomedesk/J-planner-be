package com.awesomedesk.j_planner.common.mail;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 테스트 서버(tst)의 계정 메일: 이 앱은 시험용 메일함(Mailpit)에만 넣는다 (#333). 문안은 {@link AuthMails}(D-138) 그대로.
 * 메일 링크(토큰)는 콘솔에 남기지 않는다. 메일함이 없거나 거절해도 콘솔·다른 메일로 대신하지 않고 실패로 끝낸다.
 * <ul>
 *   <li>주소는 {@code JP_MAIL_CAPTURE_URL} (예 {@code http://mailpit:8025}). 없거나, 서버 안·사설망 주소가 아니면 서버가 켜지지 않는다</li>
 *   <li>Mailpit HTTP API {@code POST /api/v1/send}를 쓴다. <b>HTTP로 넣는 것만으로 외부 전달이 막히지는 않는다</b> — 메일함이 받은 메일을
 *       relay·forward하면 밖으로 나간다. 메일함의 relay·forward를 끄고 메일함에서 바깥으로 나가는 네트워크를 막아 두는 것이 전제이며,
 *       이 코드는 그 설정을 확인하지 못한다 (배포 전에 따로 확인)</li>
 *   <li>프록시 설정과 리다이렉트를 따르지 않는다 — 받은 주소 말고 다른 곳으로 링크가 가지 않게</li>
 * </ul>
 */
@Slf4j
@Component
@Profile("tst & !prd")
public class CapturedAuthMailer implements AuthMailer {

    private static final String SEND_PATH = "/api/v1/send";
    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    private final JsonMapper json;
    private final URI endpoint;
    private final String from;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build();

    public CapturedAuthMailer(JsonMapper json, @Value("${app.mail.capture-url}") String url, @Value("${app.mail.from}") String from) {
        this.json = json;
        this.endpoint = endpoint(url);
        this.from = from;
    }

    @Override
    public void sendSignupVerification(String to, String name, String link) {
        capture(AuthMails.signupVerification(to, name, link));
    }

    @Override
    public void sendPasswordReset(String to, String name, String link) {
        capture(AuthMails.passwordReset(to, name, link));
    }

    @Override
    public void sendPasswordChanged(String to, String name) {
        capture(AuthMails.passwordChanged(to, name));
    }

    @Override
    public void sendGoogleLinked(String to, String name) {
        capture(AuthMails.googleLinked(to, name));
    }

    @Override
    public void sendGoogleUnlinked(String to, String name) {
        capture(AuthMails.googleUnlinked(to, name));
    }

    @Override
    public void sendEmailChange(String to, String name, String link) {
        capture(AuthMails.emailChange(to, name, link));
    }

    @Override
    public void sendEmailChangeRequested(String to, String name) {
        capture(AuthMails.emailChangeRequested(to, name));
    }

    @Override
    public void sendAccountDeleted(String to, String name) {
        capture(AuthMails.accountDeleted(to, name));
    }

    @Override
    public void sendDormantNotice(String to, String name, LocalDate dormantOn, String link) {
        capture(AuthMails.dormantNotice(to, name, dormantOn, link));
    }

    @Override
    public void sendDormantRestored(String to, String name) {
        capture(AuthMails.dormantRestored(to, name));
    }

    /** 로그·예외에는 상태 코드와 예외 종류만 — 메일함의 답에는 보낸 본문(링크)이 섞여 올 수 있다 */
    private void capture(AuthMail mail) {
        HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(TIMEOUT).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of(
                "From", Map.of("Email", from),
                "To", List.of(Map.of("Email", mail.to())),
                "Subject", mail.subject(),
                "Text", mail.text())))).build();
        int status;
        try {
            status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException e) {
            throw failed(e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failed(e.getClass().getSimpleName());
        }
        if (status != 200) {
            throw failed("HTTP " + status);
        }
    }

    private static IllegalStateException failed(String reason) {
        log.warn("시험용 메일함에 넣지 못함: {}", reason);
        return new IllegalStateException("시험용 메일함에 넣지 못함: " + reason);
    }

    private static URI endpoint(String url) {
        URI uri;
        try {
            uri = URI.create(url.strip());
        } catch (IllegalArgumentException e) {
            throw invalid(); // 원인을 붙이지 않는다 — 메시지에 넣은 값이 들어 있다
        }
        boolean http = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
        String path = uri.getRawPath();
        if (!http || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
            || !(path == null || path.isEmpty() || path.equals("/")) || !internal(uri.getHost())) {
            throw invalid();
        }
        return uri.resolve(SEND_PATH);
    }

    /** 점 없는 이름(같은 서버의 컨테이너 이름·localhost)이거나 루프백·사설 IP */
    private static boolean internal(String host) {
        if (host == null) {
            return false;
        }
        if (host.matches("[A-Za-z0-9-]*[A-Za-z][A-Za-z0-9-]*")) {
            return true;
        }
        try {
            InetAddress address = InetAddress.ofLiteral(host);
            return address.isLoopbackAddress() || address.isSiteLocalAddress();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("JP_MAIL_CAPTURE_URL(app.mail.capture-url)이 비었거나 쓸 수 없는 주소입니다. 서버 안이나 사설망의 시험용 메일함 주소를 넣으세요 (예: http://mailpit:8025).");
    }
}
