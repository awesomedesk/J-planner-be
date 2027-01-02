package com.awesomedesk.j_planner.common.auth;

import static com.awesomedesk.j_planner.common.auth.AccountTickets.Result.CHANGED;
import static com.awesomedesk.j_planner.common.auth.AccountTickets.Result.MATCH;
import static com.awesomedesk.j_planner.common.auth.AccountTickets.Result.UNREADABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.util.Base64;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 확인표 만들기·대조 (08 13-9, #539) */
class AccountTicketsTest {

    private static final String KEY = key(1);
    private static final String NEXT_KEY = key(2);

    private final AccountTickets tickets = new AccountTickets(KEY, true);

    private static String key(int fill) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, (byte) fill);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Test
    @DisplayName("같은 회원이면 언제 받은 확인표든 맞고, 받을 때마다 다르다. 주소에 쓸 수 있는 글자 64자")
    void sameMember() {
        String first = tickets.issue(7);
        String second = tickets.issue(7);

        assertThat(first).isNotEqualTo(second).matches("[A-Za-z0-9_-]{64}");
        assertThat(tickets.check(7, first)).isEqualTo(MATCH);
        assertThat(tickets.check(7, second)).isEqualTo(MATCH);
    }

    @Test
    @DisplayName("다른 회원의 확인표는 '바뀜'")
    void otherMember() {
        assertThat(tickets.check(8, tickets.issue(7))).isEqualTo(CHANGED);
        assertThat(tickets.check(-7, tickets.issue(7))).isEqualTo(CHANGED);
    }

    @Test
    @DisplayName("없음·길이 틀림·다른 글자·한 글자만 바뀐 값·다른 키는 모두 '읽을 수 없음' — 다른 회원으로 단정하지 않는다")
    void unreadable() {
        String ticket = tickets.issue(7);

        for (String value : new String[] {null, "", " ", "abc", ticket + "A", ticket.substring(1), "!".repeat(64), "가".repeat(64), "A".repeat(64)}) {
            assertThat(tickets.check(7, value)).as(String.valueOf(value)).isEqualTo(UNREADABLE);
        }
        assertThat(IntStream.range(0, 64).mapToObj(i -> tickets.check(7, changed(ticket, i)))).containsOnly(UNREADABLE);
        assertThat(new AccountTickets(NEXT_KEY, true).check(7, ticket)).isEqualTo(UNREADABLE);
    }

    private static String changed(String ticket, int at) {
        return ticket.substring(0, at) + (ticket.charAt(at) == 'A' ? 'B' : 'A') + ticket.substring(at + 1);
    }

    @Test
    @DisplayName("키 교체: 쉼표로 적은 이전 키도 인정하고, 새 확인표는 첫 번째 키로 만든다")
    void keyRotation() {
        AccountTickets rotated = new AccountTickets(NEXT_KEY + ", " + KEY, true);

        assertThat(rotated.check(7, tickets.issue(7))).isEqualTo(MATCH);
        assertThat(rotated.check(8, tickets.issue(7))).isEqualTo(CHANGED);
        assertThat(new AccountTickets(NEXT_KEY, true).check(7, rotated.issue(7))).isEqualTo(MATCH);
        assertThat(tickets.check(7, rotated.issue(7))).isEqualTo(UNREADABLE);
    }

    @Test
    @DisplayName("키가 비면 켤 때마다 무작위(로컬), 짧거나 base64가 아니면 켜지지 않고 오류에 키 값이 없다")
    void keys() {
        AccountTickets random = new AccountTickets(" ", true);
        assertThat(random.check(7, random.issue(7))).isEqualTo(MATCH);
        assertThat(new AccountTickets("", true).check(7, random.issue(7))).isEqualTo(UNREADABLE);

        for (String bad : new String[] {"c2hvcnQ=", "not base64!", KEY + ",c2hvcnQ=", KEY + ","}) {
            assertThatIllegalStateException().isThrownBy(() -> new AccountTickets(bad, true))
                .satisfies(e -> assertThat(e.toString() + e.getCause()).doesNotContain("c2hvcnQ", "not base64", KEY));
        }
    }
}
