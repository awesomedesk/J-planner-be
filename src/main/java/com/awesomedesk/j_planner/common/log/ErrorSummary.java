package com.awesomedesk.j_planner.common.log;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 로그에 적을 예외 요약 — <b>메시지는 옮기지 않는다</b>. DB 오류의 메시지에는 입력값이 그대로 들어 있고
 * ({@code Duplicate entry '<이메일>' for key 'users.…'}), 우리·라이브러리 예외 메시지에도 이름·주소·본문 조각이 섞일 수 있다 (US-44, #333).
 * <ul>
 *   <li>{@link #of}: 한 줄 — {@code DuplicateKeyException (SQLState 23000, 오류 1062, 키 users.uk_users_email)}</li>
 *   <li>{@link #safe}: 발생 위치까지 필요할 때 {@code log.error("…", ErrorSummary.safe(e))} — 원인마다 요약과 스택, 메시지는 없음.
 *       스프링이 잡아서 스스로 기록하는 자리에는 {@code throw ErrorSummary.safe(e)}로 바꿔 던진다</li>
 * </ul>
 */
public final class ErrorSummary {

    private static final int MYSQL_DUPLICATE_ENTRY = 1062;
    /** 원인을 따라가는 깊이. 서로를 원인으로 가리키는 예외에서도 끝나게 */
    private static final int MAX_CAUSES = 20;
    /** 중복 오류 문구의 맨 끝 — 앞쪽 값에 같은 모양이 들어 있어도 끝의 것이 DB가 적은 진짜 키 이름이다 */
    private static final Pattern KEY_AT_END = Pattern.compile("' for key '([A-Za-z0-9_.]{1,130})'$");

    private ErrorSummary() {
    }

    /** 예외 종류 + 안전한 코드 (없으면 원인 중 SQLException의 코드) */
    public static String of(Throwable error) {
        if (error instanceof LoggedError copy) {
            return copy.getMessage();
        }
        String type = error.getClass().getSimpleName();
        if (error instanceof LogSafe) {
            return withDetail(type, error);
        }
        for (Throwable t : causes(error)) {
            if (t instanceof SQLException) {
                return withDetail(type, t);
            }
        }
        return type;
    }

    /** 메시지를 뺀 사본: 원인마다 클래스 이름·안전한 코드·원래 스택. suppressed는 옮기지 않는다 */
    public static RuntimeException safe(Throwable error) {
        if (error instanceof LoggedError already) {
            return already;
        }
        LoggedError copy = null;
        for (Throwable t : causes(error).reversed()) {
            copy = new LoggedError(withDetail(t.getClass().getName(), t), t.getStackTrace(), copy);
        }
        return copy;
    }

    private static List<Throwable> causes(Throwable error) {
        List<Throwable> causes = new ArrayList<>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = error; t != null && causes.size() < MAX_CAUSES && seen.add(t); t = t.getCause()) {
            causes.add(t);
        }
        return causes;
    }

    private static String withDetail(String type, Throwable error) {
        if (error instanceof LogSafe safe) {
            return type + " (" + safe.logDetail() + ")";
        }
        if (error instanceof SQLException sql) {
            String key = duplicatedKey(sql);
            return type + " (SQLState " + sql.getSQLState() + ", 오류 " + sql.getErrorCode() + (key == null ? "" : ", 키 " + key) + ")";
        }
        return type;
    }

    private static String duplicatedKey(SQLException sql) {
        if (sql.getErrorCode() != MYSQL_DUPLICATE_ENTRY || sql.getMessage() == null) {
            return null;
        }
        Matcher key = KEY_AT_END.matcher(sql.getMessage());
        return key.find() ? key.group(1) : null;
    }
}
