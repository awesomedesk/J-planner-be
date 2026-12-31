package com.awesomedesk.j_planner.common.mail;

import java.time.LocalDate;
import java.util.regex.Pattern;

/**
 * 계정 메일 10종의 문안 (#333, D-138). 문안의 기준은 product {@code 35-mail-copy.md} — 문서와 함께 고친다.
 * 발송 업체와 상관없는 순수 함수: 값을 받아 {@link AuthMail}만 만들고 보내지 않는다. 메서드 이름 = {@link AuthMailer}의 {@code send…}에서 send를 뺀 것.
 * <ul>
 *   <li>가입 인증 메일에는 이름을 쓰지 않는다: 아직 주인이 확인되지 않은 주소라, 이름 칸에 적은 광고·링크가 남에게 전달될 수 있다</li>
 *   <li>글자만 있는 메일이라 HTML 이스케이프를 하지 않는다. HTML 메일을 더하면 이름을 이스케이프해야 한다</li>
 *   <li>이름은 첫 줄에만, 링크는 한 줄에 링크만. 제목에는 이름·이메일·링크를 넣지 않는다</li>
 * </ul>
 */
public final class AuthMails {

    private static final String SUBJECT_PREFIX = "[J's Planner] ";
    private static final String CLOSING = """
        이 메일은 보내기 전용이에요.
        J's Planner
        """;

    /** 줄바꿈·제어 문자(Cc), 줄·문단 구분(U+2028·2029), 글자 방향을 바꾸는 문자. 이모지를 잇는 ZWJ는 남긴다 */
    private static final Pattern UNSAFE_IN_NAME = Pattern.compile("[\\p{Cc}\\u2028\\u2029\\u202A-\\u202E\\u2066-\\u2069]+");

    private AuthMails() {
    }

    /** @param name 쓰지 않는다 (위 설명). {@link AuthMailer}와 모양을 맞추려고 받는다 */
    public static AuthMail signupVerification(String to, String name, String link) {
        return mail(to, null, "이메일을 인증해 주세요",
            "아래 링크를 열고 [인증 끝내기]를 누르면 가입이 완료돼요.",
            link,
            "링크는 가입을 신청한 때부터 24시간 동안 한 번만 쓸 수 있어요.",
            "가입한 적이 없다면 이 메일을 무시해 주세요. 인증하지 않으면 계정이 만들어지지 않아요.");
    }

    public static AuthMail passwordReset(String to, String name, String link) {
        return mail(to, name, "비밀번호를 다시 정해 주세요",
            "아래 링크에서 새 비밀번호를 정할 수 있어요.",
            link,
            "링크는 30분 동안 한 번만 쓸 수 있어요. 메일을 여러 번 받았다면 가장 최근 링크만 쓸 수 있어요.",
            "요청한 적이 없다면 이 메일을 무시해 주세요. 비밀번호는 바뀌지 않아요.");
    }

    public static AuthMail passwordChanged(String to, String name) {
        return mail(to, name, "비밀번호가 바뀌었어요",
            "계정의 비밀번호가 바뀌었어요.",
            "직접 바꾸지 않았다면 로그인 화면의 '비밀번호 찾기'로 바로 새 비밀번호를 정해 주세요.");
    }

    public static AuthMail googleLinked(String to, String name) {
        return mail(to, name, "구글 계정이 연결됐어요",
            "이제 구글 계정으로도 로그인할 수 있어요.",
            "직접 연결하지 않았다면 비밀번호를 바꾸고 내 계정에서 구글 연결을 해제해 주세요.");
    }

    public static AuthMail googleUnlinked(String to, String name) {
        return mail(to, name, "구글 연결이 해제됐어요",
            "이제 구글 계정으로는 로그인할 수 없어요. 이메일과 비밀번호로 로그인해 주세요.",
            "직접 해제하지 않았다면 비밀번호를 바꿔 주세요.");
    }

    public static AuthMail emailChange(String to, String name, String link) {
        return mail(to, name, "새 이메일을 인증해 주세요",
            "아래 링크를 열고 [이메일 변경 인증하기]를 누르면 로그인 이메일이 이 주소로 바뀌어요. 모든 기기에서 로그아웃되니 새 이메일로 다시 로그인해 주세요.",
            link,
            "링크는 24시간 동안 한 번만 쓸 수 있어요.",
            "요청한 적이 없다면 이 메일을 무시해 주세요. 인증하지 않으면 이메일은 바뀌지 않아요.");
    }

    /** 기존 주소로 보낸다 — 새 이메일 주소는 적지 않는다 */
    public static AuthMail emailChangeRequested(String to, String name) {
        return mail(to, name, "이메일 변경 요청이 있었어요",
            "계정의 이메일을 다른 주소로 바꾸려는 요청이 있었어요. 새 주소에서 인증하기 전까지는 지금 이메일을 그대로 써요.",
            "직접 요청하지 않았다면 바로 비밀번호를 바꿔 주세요.");
    }

    /** 문의 메일이 정해지면 '직접 탈퇴하지 않았다면 …' 안내를 더한다 — 운영 공개 전 필수 (35 문서 2절) */
    public static AuthMail accountDeleted(String to, String name) {
        return mail(to, name, "탈퇴가 끝났어요",
            "회원 정보와 작성한 내용이 삭제됐고, 되살릴 수 없어요.",
            "그동안 이용해 주셔서 고마워요.");
    }

    public static AuthMail dormantNotice(String to, String name, LocalDate dormantOn, String link) {
        return mail(to, name, "곧 휴면 계정으로 바뀌어요",
            "오랫동안 로그인하지 않아 " + korean(dormantOn) + "까지 로그인하지 않으면 휴면 계정으로 바뀌어요.",
            "계속 쓰려면 아래 링크에서 로그인해 주세요.",
            link,
            "휴면으로 바뀌어도 로그인하면 다시 쓸 수 있어요. 휴면이 된 뒤 4년이 지나면 계정과 작성한 내용이 삭제돼요.");
    }

    public static AuthMail dormantRestored(String to, String name) {
        return mail(to, name, "휴면에서 돌아왔어요",
            "로그인해서 휴면 상태가 풀렸어요. 전에 쓰던 내용을 그대로 볼 수 있어요.",
            "직접 로그인하지 않았다면 바로 비밀번호를 바꿔 주세요.");
    }

    private static AuthMail mail(String to, String name, String subject, String... body) {
        return new AuthMail(to, SUBJECT_PREFIX + subject, greeting(name) + "\n\n" + String.join("\n", body) + "\n\n" + CLOSING);
    }

    private static String greeting(String name) {
        String safe = name == null ? "" : UNSAFE_IN_NAME.matcher(name).replaceAll(" ").strip();
        return safe.isEmpty() ? "안녕하세요." : safe + "님, 안녕하세요.";
    }

    /** 2027년 1월 5일 */
    private static String korean(LocalDate date) {
        return date.getYear() + "년 " + date.getMonthValue() + "월 " + date.getDayOfMonth() + "일";
    }
}
