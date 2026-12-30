package com.awesomedesk.j_planner.common.log;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 로그용 예외 사본: 메시지는 없고 종류·원인·스택은 원래대로 (#333) */
class ErrorSummaryTest {

    @Test
    @DisplayName("원인 순서와 원래 스택을 그대로 옮기고 메시지·suppressed는 옮기지 않는다. 원래 예외는 바꾸지 않는다")
    void copyKeepsCausesAndStacks() {
        IllegalArgumentException root = new IllegalArgumentException("비밀 1");
        IllegalStateException error = new IllegalStateException("비밀 2", root);
        error.addSuppressed(new RuntimeException("비밀 3"));

        Throwable copy = ErrorSummary.safe(error);

        assertThat(printed(copy)).doesNotContain("비밀").contains("java.lang.IllegalStateException", "Caused by", "java.lang.IllegalArgumentException");
        assertThat(copy.getStackTrace()).isEqualTo(error.getStackTrace());
        assertThat(copy.getCause().getStackTrace()).isEqualTo(root.getStackTrace());
        assertThat(copy.getCause().getCause()).isNull();
        assertThat(error).hasMessage("비밀 2").hasCause(root);
    }

    @Test
    @DisplayName("서로를 원인으로 가리키는 예외에서도 끝난다")
    void causeLoop() {
        IllegalStateException a = new IllegalStateException("비밀 1");
        IllegalArgumentException b = new IllegalArgumentException("비밀 2", a);
        a.initCause(b);

        assertThat(ErrorSummary.of(a)).isEqualTo("IllegalStateException");
        assertThat(printed(ErrorSummary.safe(a))).doesNotContain("비밀").contains("IllegalStateException", "IllegalArgumentException");
    }

    private static String printed(Throwable e) {
        StringWriter out = new StringWriter();
        e.printStackTrace(new PrintWriter(out));
        return out.toString();
    }
}
