package com.awesomedesk.j_planner.common.mail;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * 계정 메일 문안 10종 (#333, D-138, product 35-mail-copy.md 1·2·4절). DB·Redis·스프링 없이, 실제 메일을 보내지 않는다.
 * 문안을 바꿀 때는 35 문서와 이 시험을 함께 고친다.
 */
class AuthMailsTest {

    private static final String TO = "kim@example.com";
    private static final String NAME = "김하나";
    private static final String TOKEN = "Abc123SecretTokenValue";
    private static final String LINK = "https://jp.example.com/path?token=" + TOKEN;
    private static final LocalDate DORMANT_ON = LocalDate.of(2027, 1, 5);

    /** 문안 하나: 이름을 받아 메일을 만드는 방법 + 35 문서의 제목(접두어 뒤)·본문 줄 */
    record Copy(String mail, Function<String, AuthMail> compose, String subject, List<String> body) {

        boolean hasLink() {
            return body.contains(LINK);
        }

        @Override
        public String toString() {
            return mail;
        }
    }

    static List<Copy> copies() {
        return List.of(
            new Copy("signupVerification", name -> AuthMails.signupVerification(TO, name, LINK), "이메일을 인증해 주세요", List.of(
                "아래 링크를 열고 [인증 끝내기]를 누르면 가입이 완료돼요.",
                LINK,
                "링크는 가입을 신청한 때부터 24시간 동안 한 번만 쓸 수 있어요.",
                "가입한 적이 없다면 이 메일을 무시해 주세요. 인증하지 않으면 계정이 만들어지지 않아요.")),
            new Copy("passwordReset", name -> AuthMails.passwordReset(TO, name, LINK), "비밀번호를 다시 정해 주세요", List.of(
                "아래 링크에서 새 비밀번호를 정할 수 있어요.",
                LINK,
                "링크는 30분 동안 한 번만 쓸 수 있어요. 메일을 여러 번 받았다면 가장 최근 링크만 쓸 수 있어요.",
                "요청한 적이 없다면 이 메일을 무시해 주세요. 비밀번호는 바뀌지 않아요.")),
            new Copy("passwordChanged", name -> AuthMails.passwordChanged(TO, name), "비밀번호가 바뀌었어요", List.of(
                "계정의 비밀번호가 바뀌었어요.",
                "직접 바꾸지 않았다면 로그인 화면의 '비밀번호 찾기'로 바로 새 비밀번호를 정해 주세요.")),
            new Copy("googleLinked", name -> AuthMails.googleLinked(TO, name), "구글 계정이 연결됐어요", List.of(
                "이제 구글 계정으로도 로그인할 수 있어요.",
                "직접 연결하지 않았다면 비밀번호를 바꾸고 내 계정에서 구글 연결을 해제해 주세요.")),
            new Copy("googleUnlinked", name -> AuthMails.googleUnlinked(TO, name), "구글 연결이 해제됐어요", List.of(
                "이제 구글 계정으로는 로그인할 수 없어요. 이메일과 비밀번호로 로그인해 주세요.",
                "직접 해제하지 않았다면 비밀번호를 바꿔 주세요.")),
            new Copy("emailChange", name -> AuthMails.emailChange(TO, name, LINK), "새 이메일을 인증해 주세요", List.of(
                "아래 링크를 열고 [이메일 변경 인증하기]를 누르면 로그인 이메일이 이 주소로 바뀌어요. 모든 기기에서 로그아웃되니 새 이메일로 다시 로그인해 주세요.",
                LINK,
                "링크는 24시간 동안 한 번만 쓸 수 있어요.",
                "요청한 적이 없다면 이 메일을 무시해 주세요. 인증하지 않으면 이메일은 바뀌지 않아요.")),
            new Copy("emailChangeRequested", name -> AuthMails.emailChangeRequested(TO, name), "이메일 변경 요청이 있었어요", List.of(
                "계정의 이메일을 다른 주소로 바꾸려는 요청이 있었어요. 새 주소에서 인증하기 전까지는 지금 이메일을 그대로 써요.",
                "직접 요청하지 않았다면 바로 비밀번호를 바꿔 주세요.")),
            new Copy("accountDeleted", name -> AuthMails.accountDeleted(TO, name), "탈퇴가 끝났어요", List.of(
                "회원 정보와 작성한 내용이 삭제됐고, 되살릴 수 없어요.",
                "그동안 이용해 주셔서 고마워요.")),
            new Copy("dormantNotice", name -> AuthMails.dormantNotice(TO, name, DORMANT_ON, LINK), "곧 휴면 계정으로 바뀌어요", List.of(
                "오랫동안 로그인하지 않아 2027년 1월 5일까지 로그인하지 않으면 휴면 계정으로 바뀌어요.",
                "계속 쓰려면 아래 링크에서 로그인해 주세요.",
                LINK,
                "휴면으로 바뀌어도 로그인하면 다시 쓸 수 있어요. 휴면이 된 뒤 4년이 지나면 계정과 작성한 내용이 삭제돼요.")),
            new Copy("dormantRestored", name -> AuthMails.dormantRestored(TO, name), "휴면에서 돌아왔어요", List.of(
                "로그인해서 휴면 상태가 풀렸어요. 전에 쓰던 내용을 그대로 볼 수 있어요.",
                "직접 로그인하지 않았다면 바로 비밀번호를 바꿔 주세요.")));
    }

    /** 가입 인증만 이름을 쓰지 않는다 — 남의 주소로 가입하며 이름 칸에 넣은 광고가 전달되지 않게 (35 문서 1절) */
    private static String greeting(Copy copy, String name) {
        return "signupVerification".equals(copy.mail()) ? "안녕하세요." : name + "님, 안녕하세요.";
    }

    /** 첫 줄 + 빈 줄 + 본문 + 빈 줄 + 끝맺음 */
    private static String expected(String greeting, List<String> body) {
        return greeting + "\n\n" + String.join("\n", body) + "\n\n이 메일은 보내기 전용이에요.\nJ's Planner\n";
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("copies")
    @DisplayName("제목·본문이 35 문서와 같다: 접두어, '{이름}님, 안녕하세요.', 본문, 공통 끝맺음")
    void matchesApprovedCopy(Copy copy) {
        AuthMail mail = copy.compose().apply(NAME);
        assertThat(mail.to()).isEqualTo(TO);
        assertThat(mail.subject()).isEqualTo("[J's Planner] " + copy.subject());
        assertThat(mail.text()).isEqualTo(expected(greeting(copy, NAME), copy.body()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("copies")
    @DisplayName("링크는 4종에만 한 줄로 한 번, 토큰은 그 줄에만. 제목에 이름·이메일·링크 없음, 본문에 받는 주소 없음")
    void linkOnlyOnItsOwnLine(Copy copy) {
        AuthMail mail = copy.compose().apply(NAME);
        assertThat(mail.text().lines().filter(line -> line.contains(TOKEN) || line.contains("://")).toList())
            .isEqualTo(copy.hasLink() ? List.of(LINK) : List.of());
        assertThat(mail.subject()).doesNotContain(NAME, TO, TOKEN, "://");
        assertThat(mail.text()).doesNotContain(TO);
    }

    @Test
    @DisplayName("링크가 있는 것은 가입 인증·비밀번호 재설정·새 이메일 인증·휴면 안내 4종")
    void fourMailsHaveLink() {
        assertThat(copies().stream().filter(c -> c.compose().apply(NAME).text().contains(LINK)).map(Copy::mail))
            .containsExactlyInAnyOrder("signupVerification", "passwordReset", "emailChange", "dormantNotice");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("copies")
    @DisplayName("이름의 줄바꿈·제어 문자·글자 방향 문자는 빈칸 — 줄이 새로 끼어들지 않고 제목은 그대로")
    void nameCannotAddLines(Copy copy) {
        AuthMail normal = copy.compose().apply(NAME);
        for (String separator : List.of("\n", "\r\n", "\r", "\t", "\0", "\u000B", "\f", "\u001B", "\u007F", "\u0085", "\u2028", "\u2029", "\u202E", "\u2066")) {
            AuthMail mail = copy.compose().apply("김" + separator + "Bcc: x@example.com");
            assertThat(mail.subject()).isEqualTo(normal.subject());
            assertThat(mail.text()).isEqualTo(expected(greeting(copy, "김 Bcc: x@example.com"), copy.body()));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("copies")
    @DisplayName("이름의 HTML·매우 긴 글자·이모지는 글자 그대로 첫 줄에만 (글자만 있는 메일이라 이스케이프하지 않음)")
    void htmlAndLongNamesStayInFirstLine(Copy copy) {
        for (String name : List.of("<b>굵게</b><img src=x onerror=alert(1)>", "가".repeat(5000), "👨‍👩‍👧 가족", "%s {link} $1 \\n")) {
            AuthMail mail = copy.compose().apply(name);
            assertThat(mail.subject()).isEqualTo("[J's Planner] " + copy.subject());
            assertThat(mail.text()).isEqualTo(expected(greeting(copy, name), copy.body()));
        }
    }

    @Test
    @DisplayName("가입 인증 메일에는 이름 칸에 적은 것이 어디에도 나오지 않는다 (광고·링크 전달 방지)")
    void signupMailNeverCarriesName() {
        String ad = "공짜 https://ad.example.com 클릭";
        assertThat(AuthMails.signupVerification(TO, ad, LINK)).isEqualTo(AuthMails.signupVerification(TO, NAME, LINK));
        assertThat(AuthMails.signupVerification(TO, ad, LINK).text()).startsWith("안녕하세요.\n").doesNotContain("ad.example.com", "공짜");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("copies")
    @DisplayName("이름이 없거나 빈칸·제어 문자뿐이면 '안녕하세요.' (null님이 나가지 않게)")
    void missingName(Copy copy) {
        for (String name : new String[] {null, "", "  ", "\r\n\t"}) {
            assertThat(copy.compose().apply(name).text()).isEqualTo(expected("안녕하세요.", copy.body()));
        }
    }

    @Test
    @DisplayName("AuthMailer 10종마다 같은 이름의 문안이 있다 (send + 이름, 받는 값도 같음)")
    void everyMailerMethodHasCopy() {
        Map<String, List<Class<?>>> mailer = new LinkedHashMap<>();
        for (Method m : AuthMailer.class.getDeclaredMethods()) {
            if (m.getName().startsWith("send")) {
                mailer.put(Character.toLowerCase(m.getName().charAt(4)) + m.getName().substring(5), List.of(m.getParameterTypes()));
            }
        }
        Map<String, List<Class<?>>> mails = new LinkedHashMap<>();
        Arrays.stream(AuthMails.class.getDeclaredMethods()).filter(m -> Modifier.isPublic(m.getModifiers()))
            .forEach(m -> mails.put(m.getName(), List.of(m.getParameterTypes())));
        assertThat(mails).hasSize(10).containsExactlyInAnyOrderEntriesOf(mailer);
        assertThat(copies().stream().map(Copy::mail)).containsExactlyInAnyOrderElementsOf(mails.keySet());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("copies")
    @DisplayName("로그에 찍혀도 받는 주소·이름·링크가 나오지 않는다 (SEC-15)")
    void toStringHidesPersonalData(Copy copy) {
        AuthMail mail = copy.compose().apply(NAME);
        assertThat(mail.toString()).contains(mail.subject()).doesNotContain(TO, NAME, TOKEN);
    }
}
