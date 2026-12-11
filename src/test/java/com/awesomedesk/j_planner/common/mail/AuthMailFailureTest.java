package com.awesomedesk.j_planner.common.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awesomedesk.j_planner.common.metrics.MailMetricsAspect;
import com.awesomedesk.j_planner.common.metrics.SecurityMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;

/**
 * 메일 보내기 실패 처리 (#333 M3·M7, 08 13절 '메일 실패', SEC-15·#398): 실제 발송 구현(업체 미정)이 어떤 예외를 던져도
 * 부르는 쪽(9곳)이 로그에 남기는 예외에 <b>받는 주소·메일 링크(토큰)·이름이 들어가지 않는다</b>. 응답·흐름은 그대로(부르는 쪽이 RuntimeException을 잡음).
 * DB·Redis·스프링 컨텍스트 없이 AOP 프록시만으로 확인한다.
 */
class AuthMailFailureTest {

    private static final String TO = "kim.real@example.com";
    private static final String LINK = "https://jp.example.com/password/reset?token=Abc123SecretTokenValue";
    private static final String NAME = "김실명";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    /** 업체 SDK·SMTP 예외처럼 메시지와 원인에 받는 주소·링크·이름을 담아 던지는 가짜 발송 */
    private AuthMailer leakingMailer(RuntimeException failure) {
        AuthMailer target = (AuthMailer) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {AuthMailer.class},
            (proxy, method, args) -> {
                throw failure;
            });
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.addAspect(new MailMetricsAspect(new SecurityMetrics(registry)));
        return factory.getProxy();
    }

    private static String logged(Throwable e) {
        StringWriter out = new StringWriter();
        e.printStackTrace(new PrintWriter(out)); // log.error("…", e)가 남기는 것과 같은 내용 (메시지·원인 사슬·suppressed)
        return out.toString();
    }

    @Test
    @DisplayName("발송 예외의 메시지·원인에 받는 주소·링크·이름이 있어도, 부르는 쪽에 오는 예외(로그에 남는 것)에는 없다 — 종류와 원인 클래스 이름만")
    void failureCarriesNoAddressLinkOrName() {
        RuntimeException vendor = new IllegalStateException("550 rejected <" + TO + "> body: " + NAME + " " + LINK,
            new RuntimeException("Invalid Addresses: " + TO));
        vendor.addSuppressed(new RuntimeException("retry for " + TO));
        AuthMailer mailer = leakingMailer(vendor);

        assertThatThrownBy(() -> mailer.sendPasswordReset(TO, NAME, LINK))
            .isInstanceOf(MailDeliveryException.class)
            .satisfies(e -> {
                String text = logged(e);
                assertThat(text).doesNotContain(TO).doesNotContain("kim.real").doesNotContain("Abc123SecretTokenValue")
                    .doesNotContain(NAME).doesNotContain("550 rejected");
                assertThat(e.getMessage()).contains("RESET").contains("IllegalStateException");
                assertThat(((MailDeliveryException) e).type()).isEqualTo("RESET");
            });
    }

    @Test
    @DisplayName("10종 모두: 실패는 RuntimeException으로 와서 부르는 쪽 try/catch가 잡고(흐름 그대로), 지표는 그 종류의 FAILED로 센다")
    void everyMailFailsSafelyAndIsCounted() {
        AuthMailer mailer = leakingMailer(new IllegalStateException("to " + TO + " link " + LINK));
        Map<String, Consumer<AuthMailer>> calls = allTen();
        for (Map.Entry<String, Consumer<AuthMailer>> call : calls.entrySet()) {
            assertThatThrownBy(() -> call.getValue().accept(mailer))
                .as(call.getKey())
                .isInstanceOf(RuntimeException.class)
                .satisfies(e -> assertThat(logged(e)).as(call.getKey()).doesNotContain(TO).doesNotContain("token="));
        }
        assertThat(failed("SIGNUP")).isEqualTo(1);
        assertThat(failed("RESET")).isEqualTo(1);
        assertThat(failed("EMAIL_CHANGE")).isEqualTo(1);
        assertThat(failed("NOTICE")).isEqualTo(7);
    }

    @Test
    @DisplayName("JVM 오류(Error)는 바꾸지 않고 그대로 — 부르는 쪽이 잡지 않는다 (메모리 부족 등을 삼키지 않음)")
    void errorsPassThroughUnchanged() {
        AuthMailer target = (AuthMailer) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {AuthMailer.class},
            (proxy, method, args) -> {
                throw new StackOverflowError("deep");
            });
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.addAspect(new MailMetricsAspect(new SecurityMetrics(registry)));
        AuthMailer mailer = factory.getProxy();

        assertThatThrownBy(() -> mailer.sendAccountDeleted(TO, NAME)).isInstanceOf(StackOverflowError.class);
        assertThat(failed("NOTICE")).isEqualTo(1);
    }

    @Test
    @DisplayName("메일 종류는 10종(AuthMailer의 send 메서드) — 새 종류를 더하면 이 시험·지표 종류·RecordingMailer를 같이 고친다")
    void tenMailTypes() {
        String[] sends = Arrays.stream(AuthMailer.class.getDeclaredMethods()).map(Method::getName).filter(n -> n.startsWith("send")).sorted()
            .toArray(String[]::new);
        assertThat(sends).containsExactlyElementsOf(allTen().keySet());
    }

    private double failed(String type) {
        return registry.counter("jp.auth.mail", "type", type, "result", "FAILED").count();
    }

    private static Map<String, Consumer<AuthMailer>> allTen() {
        Map<String, Consumer<AuthMailer>> calls = new TreeMap<>();
        calls.put("sendAccountDeleted", m -> m.sendAccountDeleted(TO, NAME));
        calls.put("sendDormantNotice", m -> m.sendDormantNotice(TO, NAME, LocalDate.of(2027, 1, 31), LINK));
        calls.put("sendDormantRestored", m -> m.sendDormantRestored(TO, NAME));
        calls.put("sendEmailChange", m -> m.sendEmailChange(TO, NAME, LINK));
        calls.put("sendEmailChangeRequested", m -> m.sendEmailChangeRequested(TO, NAME));
        calls.put("sendGoogleLinked", m -> m.sendGoogleLinked(TO, NAME));
        calls.put("sendGoogleUnlinked", m -> m.sendGoogleUnlinked(TO, NAME));
        calls.put("sendPasswordChanged", m -> m.sendPasswordChanged(TO, NAME));
        calls.put("sendPasswordReset", m -> m.sendPasswordReset(TO, NAME, LINK));
        calls.put("sendSignupVerification", m -> m.sendSignupVerification(TO, NAME, LINK));
        return calls;
    }
}
