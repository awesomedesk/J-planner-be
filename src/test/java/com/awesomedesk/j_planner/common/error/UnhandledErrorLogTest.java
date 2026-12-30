package com.awesomedesk.j_planner.common.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import com.awesomedesk.j_planner.support.CapturedLogs;
import java.sql.SQLException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 처리하지 못한 오류(500)의 로그에 예외 원문이 남지 않는다 (US-44, #333 PO 댓글 8222701738).
 * 합성 값만 쓰고 DB에 붙지 않는다. 원인 찾기에 필요한 종류·코드·발생 위치는 남고 응답(500 INTERNAL_ERROR)은 그대로다.
 */
@AutoConfigureMockMvc(addFilters = false)
@WebMvcTest(controllers = UnhandledErrorLogTest.TestController.class)
@Import(UnhandledErrorLogTest.TestController.class)
class UnhandledErrorLogTest {

    private static final String EMAIL = "kim.synthetic@example.com";
    private static final String BODY = "합성비밀일기";
    private static final String IN_PATH = "synthetic-path-value";

    @Autowired
    MockMvc mvc;

    private CapturedLogs logs;

    @RestController
    static class TestController {

        /** 우리 예외 → Spring DB 예외 → SQLException, 옆에 suppressed까지 — 모든 겹에 값이 있다 */
        @PostMapping("/test/nested/{value}")
        void nested(@PathVariable String value) {
            SQLException db = new SQLException("Incorrect string value: '" + EMAIL + "'", "HY000", 1366);
            db.addSuppressed(new IllegalStateException("닫기 실패 " + BODY));
            IllegalStateException error = new IllegalStateException("저장 실패: " + BODY,
                new UncategorizedSQLException("insert", "INSERT … '" + EMAIL + "'", db));
            error.addSuppressed(new IllegalStateException("정리 실패 " + EMAIL));
            throw error;
        }

        @PostMapping("/test/api-500/{value}")
        void api500(@PathVariable String value) {
            ApiException error = new ApiException(ErrorCode.INTERNAL_ERROR);
            error.initCause(new IllegalStateException(EMAIL));
            throw error;
        }

        @PostMapping("/test/not-writable/{value}")
        void notWritable(@PathVariable String value) {
            throw new HttpMessageNotWritableException("Could not write JSON: " + BODY, new IllegalStateException(EMAIL));
        }

        @PostMapping("/test/integrity/{value}")
        void integrity(@PathVariable String value) {
            throw new DataIntegrityViolationException(EMAIL);
        }

        /** 원인이 서로를 가리켜도 기록이 끝나야 한다 */
        @PostMapping("/test/loop/{value}")
        void loop(@PathVariable String value) {
            IllegalStateException a = new IllegalStateException(EMAIL);
            IllegalArgumentException b = new IllegalArgumentException(BODY, a);
            a.initCause(b);
            throw a;
        }
    }

    @BeforeEach
    void watchLogs() {
        logs = new CapturedLogs();
    }

    @AfterEach
    void stop() {
        logs.close();
    }

    @Test
    @DisplayName("겹친 예외: 어느 겹의 메시지도 없고, 종류·SQLState·오류 번호·발생 위치·경로 형식은 남는다")
    void nested() throws Exception {
        internalError("/test/nested/");

        assertClean();
        assertThat(errorLog()).contains("POST", "/test/nested/{value}", "java.lang.IllegalStateException",
            "UncategorizedSQLException", "java.sql.SQLException", "HY000", "1366", "TestController.nested(UnhandledErrorLogTest.java:");
    }

    @Test
    @DisplayName("서비스가 던진 500: 오류 코드와 원인의 종류·위치만")
    void api500() throws Exception {
        internalError("/test/api-500/");

        assertClean();
        assertThat(errorLog()).contains("/test/api-500/{value}", "INTERNAL_ERROR", "IllegalStateException", "TestController.api500(");
    }

    @Test
    @DisplayName("응답을 만들지 못한 오류(MVC 500): 본문 조각 없이 종류·위치만")
    void notWritable() throws Exception {
        internalError("/test/not-writable/");

        assertClean();
        assertThat(errorLog()).contains("/test/not-writable/{value}", "HttpMessageNotWritableException", "TestController.notWritable(");
    }

    @Test
    @DisplayName("원인이 돌고 도는 예외도 기록하고 500으로 답한다")
    void loop() throws Exception {
        internalError("/test/loop/");

        assertClean();
        assertThat(errorLog()).contains("IllegalStateException", "IllegalArgumentException");
    }

    @Test
    @DisplayName("DB 제약 오류 WARN도 실제 경로 대신 경로 형식을 적는다")
    void integrityUsesPathPattern() throws Exception {
        mvc.perform(post("/test/integrity/" + IN_PATH)).andExpect(status().isConflict());

        assertClean();
        assertThat(logs.of(GlobalExceptionHandler.class, Level.WARN)).contains("POST", "/test/integrity/{value}");
    }

    private void internalError(String path) throws Exception {
        mvc.perform(post(path + IN_PATH))
            .andExpect(status().isInternalServerError())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(content().json("""
                {"title":"Internal Server Error","status":500,"detail":"%s","instance":"%s","code":"INTERNAL_ERROR","errors":[]}
                """.formatted(ErrorCode.INTERNAL_ERROR.getDefaultDetail(), path + IN_PATH)));
    }

    private void assertClean() {
        assertThat(logs.all()).doesNotContain(EMAIL, BODY).doesNotContain(IN_PATH);
    }

    private String errorLog() {
        return logs.of(GlobalExceptionHandler.class, Level.ERROR);
    }
}
