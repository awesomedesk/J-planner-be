package com.awesomedesk.j_planner.common.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.awesomedesk.j_planner.common.metrics.MailMetricsAspect;
import com.awesomedesk.j_planner.common.metrics.SecurityMetrics;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 테스트 서버(tst)의 계정 메일 (#333, PO 댓글 8222362343): 콘솔에 링크를 남기지 않고 시험용 메일함(Mailpit HTTP API)으로만 보낸다.
 * DB·Redis·실제 메일함 없이 합성 값과 127.0.0.1의 가짜 메일함으로 확인한다.
 */
class CapturedAuthMailerTest {

    private static final String TO = "kim.synthetic@example.com";
    private static final String NAME = "김합성";
    private static final String TOKEN = "SyntheticTokenValue123";
    private static final String LINK = "https://jp.example.com/password/reset?token=" + TOKEN;
    private static final LocalDate DORMANT_ON = LocalDate.of(2027, 1, 5);
    private static final String URL = "app.mail.capture-url=";

    private final JsonMapper json = JsonMapper.builder().build();
    private final List<String> received = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private Level rootLevel;
    private HttpServer mailbox;
    private volatile int status = 200;

    @BeforeEach
    void startMailboxAndWatchLogs() throws IOException {
        mailbox = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        mailbox.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            paths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            received.add(body);
            exchange.getResponseHeaders().add("Location", "/elsewhere");
            byte[] answer = (status == 200 ? "{\"ID\":\"x\"}" : "rejected " + body).getBytes(StandardCharsets.UTF_8); // 실패 답에 받은 내용을 되돌려 준다
            exchange.sendResponseHeaders(status, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        mailbox.start();
        rootLevel = root.getLevel();
        root.setLevel(Level.TRACE); // tst보다 자세히 켜도 남지 않는지
        logs.start();
        root.addAppender(logs);
    }

    @AfterEach
    void stop() {
        root.detachAppender(logs);
        root.setLevel(rootLevel);
        mailbox.stop(0);
    }

    // ------------------------------------------------------------------ 보내기

    @Test
    @DisplayName("tst: 10종 모두 AuthMails 문안(D-138) 그대로 메일함 API로 간다 — 콘솔 등 어떤 로그에도 토큰·주소·이름이 없다")
    void allTenGoToMailboxOnly() {
        tst(URL + url()).run(context -> {
            AuthMailer mailer = context.getBean(AuthMailer.class);
            sends().values().forEach(send -> send.accept(mailer));

            assertThat(paths).hasSize(10).containsOnly("POST /api/v1/send");
            List<AuthMail> expected = List.copyOf(expected());
            for (int i = 0; i < expected.size(); i++) {
                JsonNode mail = json.readTree(received.get(i));
                assertThat(mail.at("/From/Email").asString()).isEqualTo("no-reply@example.com");
                assertThat(mail.at("/To")).hasSize(1);
                assertThat(mail.at("/To/0/Email").asString()).isEqualTo(TO);
                assertThat(mail.at("/Subject").asString()).isEqualTo(expected.get(i).subject());
                assertThat(mail.at("/Text").asString()).isEqualTo(expected.get(i).text());
                assertThat(mail.has("HTML")).isFalse();
            }
        });
        assertNothingLeaked();
    }

    @ParameterizedTest(name = "응답 {0}")
    @ValueSource(ints = {302, 307, 400, 401, 500})
    @DisplayName("tst: 메일함이 거절하거나 다른 곳으로 넘기면 실패로 끝난다 — 따라가지 않고, 콘솔로 대신 남기지 않고, 예외·로그에 토큰·주소가 없다")
    void refusedByMailbox(int refused) {
        status = refused;
        tst(URL + url()).run(context -> assertFailsQuietly(context.getBean(AuthMailer.class)));
        assertThat(paths).containsExactly("POST /api/v1/send");
        assertNothingLeaked();
    }

    @Test
    @DisplayName("tst: 메일함이 꺼져 있어도 실패로 끝난다 — 콘솔로 대신 남기지 않는다")
    void mailboxDown() {
        String url = url();
        mailbox.stop(0);
        tst(URL + url).run(context -> assertFailsQuietly(context.getBean(AuthMailer.class)));
        assertNothingLeaked();
    }

    // ------------------------------------------------------------------ 설정이 없으면 켜지지 않는다

    @Test
    @DisplayName("tst: 실제 application-tst.yml에서 JP_MAIL_CAPTURE_URL을 빠뜨리면 서버가 켜지지 않는다 (기본값 없음)")
    void missingUrlStopsStartup() {
        tst().withInitializer(context -> {
            try {
                new YamlPropertySourceLoader().load("tst", new ClassPathResource("profile/application-tst.yml"))
                    .forEach(context.getEnvironment().getPropertySources()::addLast);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }).run(context -> assertThat(context).hasFailed().getFailure().rootCause().hasMessageContaining("JP_MAIL_CAPTURE_URL"));
    }

    @ParameterizedTest(name = "[{0}]")
    @ValueSource(strings = {"", "   ", "mailpit:8025", "ftp://mailpit:8025", "http://", "http://user:secret@mailpit:8025", "http://mailpit:8025/?a=b",
        "https://smtp.example.com", "http://mail.example.com:8025", "http://8.8.8.8:8025", "http://[2001:4860:4860::8888]:8025"})
    @DisplayName("tst: 주소가 비었거나 틀렸거나 바깥 주소면 켜지지 않는다 — 오류 문구에 넣은 값은 적지 않는다")
    void unsafeUrlStopsStartup(String url) {
        tst(URL + url).run(context -> {
            assertThat(context).hasFailed().getFailure().rootCause().hasMessageContaining("JP_MAIL_CAPTURE_URL");
            assertThat(context.getStartupFailure().toString()).doesNotContain("secret");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://mailpit:8025", "http://localhost:8025/", "http://127.0.0.1:8025", "http://10.0.0.3:8025", "http://192.168.0.5:8025", "https://172.16.0.4", "http://[::1]:8025"})
    @DisplayName("tst: 서버 안·사설망 주소는 된다")
    void privateUrlStarts(String url) {
        tst(URL + url).run(context -> assertThat(context).hasNotFailed().hasSingleBean(CapturedAuthMailer.class));
    }

    // ------------------------------------------------------------------ 환경별 구현

    @Test
    @DisplayName("tst에는 로그로 남기는 가짜 발송이 없다 — local을 함께 켜도 없다")
    void noLoggingMailerInTst() {
        for (String profiles : List.of("tst", "tst,local", "local,tst")) {
            runner(profiles).withPropertyValues(URL + url()).run(context ->
                assertThat(context).hasNotFailed().hasSingleBean(AuthMailer.class).doesNotHaveBean(LoggingAuthMailer.class));
        }
    }

    @Test
    @DisplayName("local은 그대로: 가짜 발송이 링크를 LoggingAuthMailer 로거(콘솔·logs/fake-mail.log)에 남긴다")
    void localKeepsFakeMailLog() {
        runner("local").run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AuthMailer.class).hasSingleBean(LoggingAuthMailer.class);
            context.getBean(AuthMailer.class).sendPasswordReset(TO, NAME, LINK);
        });
        assertThat(logs.list).anyMatch(e -> e.getLoggerName().equals(LoggingAuthMailer.class.getName()) && e.getFormattedMessage().contains(LINK));
        assertThat(received).isEmpty();
    }

    @ParameterizedTest(name = "[{0}]")
    @ValueSource(strings = {"prd", "prd,tst", "prd,local", "dev", ""})
    @DisplayName("prd·모르는 프로필에는 어느 구현도 없어 켜지지 않는다 (시험용 메일함으로도 보내지 않음)")
    void noMailerElsewhere(String profiles) {
        runner(profiles).withPropertyValues(URL + url()).run(context -> assertThat(context).hasFailed());
    }

    // ------------------------------------------------------------------ 준비

    @Configuration
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    static class Beans {

        @Bean
        JsonMapper jsonMapper() {
            return JsonMapper.builder().build();
        }

        @Bean
        MailMetricsAspect mailMetricsAspect() {
            return new MailMetricsAspect(new SecurityMetrics(new SimpleMeterRegistry()));
        }

        /** 가입·재설정 서비스처럼 메일 발송이 꼭 있어야 하는 쪽 */
        @Bean
        Object needsMailer(AuthMailer mailer) {
            return new Object();
        }
    }

    private static ApplicationContextRunner runner(String profiles) {
        return new ApplicationContextRunner().withUserConfiguration(Beans.class, LoggingAuthMailer.class, CapturedAuthMailer.class)
            .withPropertyValues("spring.profiles.active=" + profiles, "app.mail.from=no-reply@example.com");
    }

    private static ApplicationContextRunner tst(String... properties) {
        return runner("tst").withPropertyValues(properties);
    }

    private String url() {
        return "http://127.0.0.1:" + mailbox.getAddress().getPort();
    }

    private static void assertFailsQuietly(AuthMailer mailer) {
        assertThatThrownBy(() -> mailer.sendPasswordReset(TO, NAME, LINK)).isInstanceOf(MailDeliveryException.class)
            .satisfies(e -> {
                assertThat(e.getMessage()).doesNotContain(TOKEN).doesNotContain(TO);
                LoggerFactory.getLogger("caller").error("메일 실패", e); // 부르는 쪽이 남기는 모양
            });
    }

    private void assertNothingLeaked() {
        assertThat(logs.list).as("검사가 로그를 실제로 보고 있음").isNotEmpty();
        assertThat(logs.list).allSatisfy(e -> {
            String line = e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(e.getThrowableProxy()));
            assertThat(line).doesNotContain(TOKEN).doesNotContain(TO).doesNotContain("kim.synthetic").doesNotContain(NAME);
        });
    }

    private static Map<String, Consumer<AuthMailer>> sends() {
        Map<String, Consumer<AuthMailer>> sends = new LinkedHashMap<>();
        sends.put("signup", m -> m.sendSignupVerification(TO, NAME, LINK));
        sends.put("reset", m -> m.sendPasswordReset(TO, NAME, LINK));
        sends.put("changed", m -> m.sendPasswordChanged(TO, NAME));
        sends.put("linked", m -> m.sendGoogleLinked(TO, NAME));
        sends.put("unlinked", m -> m.sendGoogleUnlinked(TO, NAME));
        sends.put("emailChange", m -> m.sendEmailChange(TO, NAME, LINK));
        sends.put("emailChangeRequested", m -> m.sendEmailChangeRequested(TO, NAME));
        sends.put("deleted", m -> m.sendAccountDeleted(TO, NAME));
        sends.put("dormantNotice", m -> m.sendDormantNotice(TO, NAME, DORMANT_ON, LINK));
        sends.put("dormantRestored", m -> m.sendDormantRestored(TO, NAME));
        return sends;
    }

    private static List<AuthMail> expected() {
        return List.of(AuthMails.signupVerification(TO, NAME, LINK), AuthMails.passwordReset(TO, NAME, LINK), AuthMails.passwordChanged(TO, NAME),
            AuthMails.googleLinked(TO, NAME), AuthMails.googleUnlinked(TO, NAME), AuthMails.emailChange(TO, NAME, LINK),
            AuthMails.emailChangeRequested(TO, NAME), AuthMails.accountDeleted(TO, NAME), AuthMails.dormantNotice(TO, NAME, DORMANT_ON, LINK),
            AuthMails.dormantRestored(TO, NAME));
    }
}
