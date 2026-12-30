package com.awesomedesk.j_planner.common.log;

import com.awesomedesk.j_planner.common.error.ApiException;
import java.sql.SQLException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 로그에 적을 예외 요약 — <b>메시지는 옮기지 않는다</b>. DB 제약 오류의 메시지에는 입력값이 그대로 들어 있고
 * ({@code Duplicate entry '<이메일>' for key 'users.…'}), {@link ApiException} 메시지에는 카테고리 이름이 들어가기도 한다 (#333).
 * <pre>
 * DuplicateKeyException (SQLState 23000, 오류 1062, 키 users.uk_users_email)
 * ApiException (CATEGORY_NAME_DUPLICATED)
 * IllegalStateException
 * </pre>
 */
public final class ErrorSummary {

    private static final int MYSQL_DUPLICATE_ENTRY = 1062;
    /** 중복 오류 문구의 맨 끝 — 앞쪽 값에 같은 모양이 들어 있어도 끝의 것이 DB가 적은 진짜 키 이름이다 */
    private static final Pattern KEY_AT_END = Pattern.compile("' for key '([A-Za-z0-9_.]{1,130})'$");

    private ErrorSummary() {
    }

    public static String of(Throwable error) {
        String type = error.getClass().getSimpleName();
        if (error instanceof ApiException api) {
            return type + " (" + api.getErrorCode() + ")";
        }
        SQLException sql = sqlCause(error);
        if (sql == null) {
            return type;
        }
        String key = duplicatedKey(sql);
        return type + " (SQLState " + sql.getSQLState() + ", 오류 " + sql.getErrorCode() + (key == null ? "" : ", 키 " + key) + ")";
    }

    private static SQLException sqlCause(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) {
                return sql;
            }
        }
        return null;
    }

    private static String duplicatedKey(SQLException sql) {
        if (sql.getErrorCode() != MYSQL_DUPLICATE_ENTRY || sql.getMessage() == null) {
            return null;
        }
        Matcher key = KEY_AT_END.matcher(sql.getMessage());
        return key.find() ? key.group(1) : null;
    }
}
