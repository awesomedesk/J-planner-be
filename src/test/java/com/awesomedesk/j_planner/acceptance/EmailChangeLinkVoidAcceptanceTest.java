package com.awesomedesk.j_planner.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 뺏긴 계정을 주인이 되찾으면 뺏은 사람이 신청해 둔 이메일 변경 링크는 쓸 수 없다 (US-37·44, #499).
 * 정지·해제는 어드민이 users에 쓰는 SQL(j-planner-admin MemberRepository)과 같은 칸을 바꿔 흉내 낸다.
 */
@DisplayName("비밀번호 변경·재설정·정지 때 이메일 변경 링크 막기 (#499)")
class EmailChangeLinkVoidAcceptanceTest extends BrowserAcceptanceTest {

    private static final String KIM = "kim@test.local";
    private static final String NEW_EMAIL = "attacker@test.local";
    private static final String PW = "member-password-123";
    private static final String NEW_PW = "brand-new-password-678";

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private DeviceSessions deviceSessions;

    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private long kim;
    private long lee;

    @BeforeEach
    void setUp() {
        kim = createUser(KIM);
        setPassword(kim, PW);
        lee = createUser("lee@test.local");
        setPassword(lee, PW);
    }

    @AfterEach
    void stop() {
        executor.shutdownNow();
    }

    @Test
    @DisplayName("비밀번호를 바꾸면 그 회원의 이메일 변경 링크만 무효 — 다른 회원의 링크는 그대로")
    void passwordChangeVoidsLink() throws Exception {
        String link = requestLink(KIM, NEW_EMAIL);
        String leeLink = requestLink("lee@test.local", "lee2@test.local");
        changePassword(reauthed(KIM)).andExpect(status().isNoContent());

        verifyLink(link).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("TOKEN_INVALID"));
        assertThat(email(kim)).isEqualTo(KIM);
        verifyLink(leeLink).andExpect(status().isNoContent());
    }

    @Test
    @DisplayName("비밀번호를 재설정하면 이메일 변경 링크도 무효")
    void passwordResetVoidsLink() throws Exception {
        String link = requestLink(KIM, NEW_EMAIL);
        Browser b = browser("198.51.100.81").withCsrf();
        b.postJson("/api/v1/auth/password/forgot", "{\"email\":\"" + KIM + "\"}").andExpect(status().isAccepted());
        b.postJson("/api/v1/auth/password/reset", "{\"token\":\"" + token(KIM, "RESET") + "\",\"newPassword\":\"" + NEW_PW + "\"}")
            .andExpect(status().isNoContent());

        verifyLink(link).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("TOKEN_INVALID"));
        assertThat(email(kim)).isEqualTo(KIM);
    }

    @Test
    @DisplayName("정지된 회원의 링크는 TOKEN_INVALID이고 이메일은 그대로 — 정지를 푼 뒤 같은 링크를 다시 눌러도 안 된다")
    void suspendedMemberLink() throws Exception {
        String link = requestLink(KIM, NEW_EMAIL);
        clock.advance(Duration.ofMinutes(1));
        suspend();
        verifyLink(link).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("TOKEN_INVALID"));
        clock.advance(Duration.ofMinutes(1));
        unsuspend();
        verifyLink(link).andExpect(status().isBadRequest());
        assertThat(email(kim)).isEqualTo(KIM);
    }

    @Test
    @DisplayName("정지 중에 누르지 않았어도 정지를 풀면 예전 링크는 되살아나지 않는다 — 풀린 뒤 새로 신청한 링크는 된다")
    void unsuspendDoesNotReviveLink() throws Exception {
        String link = requestLink(KIM, NEW_EMAIL);
        clock.advance(Duration.ofMinutes(1));
        suspend();
        clock.advance(Duration.ofMinutes(1));
        unsuspend();
        verifyLink(link).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("TOKEN_INVALID"));
        assertThat(email(kim)).isEqualTo(KIM);

        verifyLink(requestLink(KIM, "new.kim@test.local")).andExpect(status().isNoContent());
        assertThat(email(kim)).isEqualTo("new.kim@test.local");
    }

    @Test
    @DisplayName("겹침(실제 잠금 대기): 비밀번호 변경과 링크 누르기가 동시에 와도 — 변경이 먼저면 링크는 400, 링크가 먼저면 둘 다 되고 교착 없음")
    void changeAndVerifyTogether() throws Exception {
        String link = requestLink(KIM, NEW_EMAIL);
        Browser owner = reauthed(KIM);
        Future<Integer>[] both = whileMemberLocked(
            () -> changePassword(owner).andReturn().getResponse().getStatus(),
            () -> verifyLink(link).andReturn().getResponse().getStatus());

        assertThat(both[0].get(10, TimeUnit.SECONDS)).isEqualTo(204);
        int verified = both[1].get(10, TimeUnit.SECONDS);
        assertThat(verified).isIn(204, 400);
        assertThat(email(kim)).isEqualTo(verified == 204 ? NEW_EMAIL : KIM);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auth_tokens WHERE user_id = ?", Integer.class, kim)).isZero();
    }

    @Test
    @DisplayName("겹침: 비밀번호 변경이 끝나기를 기다리던 다른 기기의 이메일 변경 신청은 401 — 로그아웃된 기기가 새 링크를 만들지 못한다")
    void requestFromEndedSession() throws Exception {
        Browser attacker = reauthed(KIM);
        Future<Integer> request = transaction.execute(status -> {
            lock();
            Future<Integer> waiting = executor.submit(() -> requestEmail(attacker, NEW_EMAIL).andReturn().getResponse().getStatus());
            assertWaiting(waiting);
            deviceSessions.endAll(kim); // 비밀번호 변경이 잠근 채로 하는 일
            return waiting;
        });
        assertThat(request.get(10, TimeUnit.SECONDS)).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auth_tokens WHERE user_id = ?", Integer.class, kim)).isZero();
        assertThat(mailer.sentTo(NEW_EMAIL, "EMAIL_CHANGE")).isEmpty();
    }

    // ------------------------------------------------------------------ 도우미

    private interface Call {
        int status() throws Exception;
    }

    @SuppressWarnings("unchecked")
    private Future<Integer>[] whileMemberLocked(Call first, Call second) {
        return transaction.execute(status -> {
            lock();
            Future<Integer>[] calls = new Future[] {executor.submit(first::status), executor.submit(second::status)};
            assertWaiting(calls[0]);
            assertWaiting(calls[1]);
            return calls;
        });
    }

    private void lock() {
        jdbc.queryForList("SELECT user_id FROM users WHERE user_id = ? FOR UPDATE", kim);
    }

    private static void assertWaiting(Future<?> call) {
        assertThatThrownBy(() -> call.get(700, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
    }

    private Browser reauthed(String email) throws Exception {
        Browser b = loggedIn(email, PW, "198.51.100.80");
        b.postJson("/api/v1/me/reauth", "{\"password\":\"" + PW + "\"}").andExpect(status().isNoContent());
        return b;
    }

    private String requestLink(String email, String newEmail) throws Exception {
        requestEmail(reauthed(email), newEmail).andExpect(status().isAccepted());
        return token(newEmail, "EMAIL_CHANGE");
    }

    private ResultActions requestEmail(Browser b, String newEmail) throws Exception {
        return b.perform(put("/api/v1/me/email").contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + newEmail + "\"}"));
    }

    private ResultActions changePassword(Browser b) throws Exception {
        return b.perform(put("/api/v1/me/password").contentType(MediaType.APPLICATION_JSON).content("{\"newPassword\":\"" + NEW_PW + "\"}"));
    }

    private ResultActions verifyLink(String token) throws Exception {
        return browser("198.51.100.82").withCsrf().postJson("/api/v1/me/email/verify", "{\"token\":\"" + token + "\"}");
    }

    private String token(String to, String type) {
        String link = mailer.sentTo(to, type).getLast().link();
        return link.substring(link.indexOf("token=") + 6);
    }

    private String email(long userId) {
        return jdbc.queryForObject("SELECT email FROM users WHERE user_id = ?", String.class, userId);
    }

    private void suspend() {
        jdbc.update("UPDATE users SET suspended_at = ?, updated_at = ? WHERE user_id = ? AND suspended_at IS NULL", now(), now(), kim);
    }

    private void unsuspend() {
        jdbc.update("UPDATE users SET suspended_at = NULL, updated_at = ? WHERE user_id = ? AND suspended_at IS NOT NULL", now(), kim);
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock).withNano(0);
    }
}
