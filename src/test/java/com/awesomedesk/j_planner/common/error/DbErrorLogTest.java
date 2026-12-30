package com.awesomedesk.j_planner.common.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLWarning;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import javax.xml.parsers.DocumentBuilderFactory;
import org.hibernate.engine.jdbc.spi.SqlExceptionHelper;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * DB 제약 오류의 원문에는 입력값이 들어 있다 ({@code Duplicate entry '<이메일>' for key …}) — 어떤 로그에도 남기지 않는다 (#333, PO 댓글 8222516331).
 * 합성 값만 쓰고 DB에 붙지 않는다. 응답(409 CONFLICT)은 그대로다.
 */
@AutoConfigureMockMvc(addFilters = false)
@WebMvcTest(controllers = DbErrorLogTest.TestController.class)
@Import(DbErrorLogTest.TestController.class)
class DbErrorLogTest {

    private static final String EMAIL = "kim.synthetic@example.com";
    /** 값 안에 키 이름처럼 보이는 글자를 넣어도 그 부분을 키로 잘못 읽지 않는지 */
    private static final String NAME = "비밀모임' for key 'synthetic_value";

    @Autowired
    MockMvc mvc;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private Level rootLevel;

    @RestController
    static class TestController {

        /** JdbcTemplate 경로 — 같은 이메일 두 요청이 동시에 가입을 끝냄 */
        @PostMapping("/test/jdbc-duplicate")
        void jdbcDuplicate() {
            SQLException db = duplicate(EMAIL, "users.uk_users_email");
            throw new DuplicateKeyException("PreparedStatementCallback; SQL [INSERT INTO users …]; " + db.getMessage(), db);
        }

        /** JPA 경로 — Hibernate 예외가 한 겹 더 있다 */
        @PostMapping("/test/jpa-duplicate")
        void jpaDuplicate() {
            SQLException db = duplicate(NAME, "categories.uk_categories_active_name");
            throw new DataIntegrityViolationException("could not execute statement [" + db.getMessage() + "]",
                new ConstraintViolationException("could not execute statement [" + db.getMessage() + "]", db, "uk"));
        }

        /** 중복이 아닌 오류 — 문구 모양을 모르니 끝이 키 이름처럼 생겨도 옮기지 않는다 */
        @PostMapping("/test/other-integrity")
        void otherIntegrity() {
            SQLException db = new SQLException("Incorrect value: 'x' for key '" + "SyntheticSecret" + "'", "22001", 1406);
            throw new DataIntegrityViolationException(db.getMessage(), db);
        }

        /** DB 오류 원인이 없는 경우 */
        @PostMapping("/test/no-sql-cause")
        void noSqlCause() {
            throw new DataIntegrityViolationException("Duplicate entry '" + EMAIL + "' for key 'users.uk_users_email'");
        }
    }

    private static SQLException duplicate(String value, String key) {
        return new SQLIntegrityConstraintViolationException("Duplicate entry '" + value + "' for key '" + key + "'", "23000", 1062);
    }

    @BeforeEach
    void watchLogs() {
        rootLevel = root.getLevel();
        root.setLevel(Level.TRACE); // 어느 환경보다 자세히 켜도 남지 않는지
        logs.start();
        root.addAppender(logs);
    }

    @AfterEach
    void stop() {
        root.detachAppender(logs);
        root.setLevel(rootLevel);
    }

    @Test
    @DisplayName("이메일 중복(JDBC): 로그에 이메일이 없고, 원인 찾기에 필요한 방법·경로·예외 종류·오류 번호·키 이름은 남는다")
    void jdbcDuplicate() throws Exception {
        conflict("/test/jdbc-duplicate");

        assertThat(logged()).doesNotContain(EMAIL, "kim.synthetic", "Duplicate entry");
        assertThat(integrityWarn()).contains("POST", "/test/jdbc-duplicate", "DuplicateKeyException", "23000", "1062", "users.uk_users_email");
    }

    @Test
    @DisplayName("카테고리 이름 중복(JPA): 로그에 이름이 없다 — 값에 키처럼 보이는 글자가 있어도 진짜 키 이름만")
    void jpaDuplicate() throws Exception {
        conflict("/test/jpa-duplicate");

        assertThat(logged()).doesNotContain("비밀모임", "synthetic_value", "Duplicate entry");
        assertThat(integrityWarn()).contains("DataIntegrityViolationException", "1062", "categories.uk_categories_active_name");
    }

    @Test
    @DisplayName("중복이 아닌 제약 오류: 오류 번호만 남고 문구는 옮기지 않는다")
    void otherIntegrity() throws Exception {
        conflict("/test/other-integrity");

        assertThat(logged()).doesNotContain("SyntheticSecret", "Incorrect value");
        assertThat(integrityWarn()).contains("22001", "1406");
    }

    @Test
    @DisplayName("SQL 원인이 없는 제약 오류: 예외 종류만 남는다")
    void noSqlCause() throws Exception {
        conflict("/test/no-sql-cause");

        assertThat(logged()).doesNotContain(EMAIL, "Duplicate entry");
        assertThat(integrityWarn()).contains("DataIntegrityViolationException");
    }

    @Test
    @DisplayName("Hibernate가 스스로 찍는 SQL 오류·경고 원문도 남지 않는다")
    void hibernateDoesNotLogTheMessage() {
        SqlExceptionHelper hibernate = new SqlExceptionHelper(true);
        hibernate.logExceptions(duplicate(EMAIL, "users.uk_users_email"), "could not execute statement");
        hibernate.walkWarnings(new SQLWarning("Truncated incorrect value: '" + EMAIL + "'", "01000", 1292), SqlExceptionHelper.STANDARD_WARNING_HANDLER);

        assertThat(logged()).doesNotContain(EMAIL);
    }

    @Test
    @DisplayName("Hibernate SQL 오류·경고 로거는 모든 프로필에서 꺼져 있고, 프로필별 설정이 다시 켜지 않는다")
    void hibernateLoggersAreOffInEveryProfile() throws Exception {
        NodeList loggers = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(new ClassPathResource("logback-spring.xml").getInputStream()).getElementsByTagName("logger");
        List<String> found = new ArrayList<>();
        for (int i = 0; i < loggers.getLength(); i++) {
            Element logger = (Element) loggers.item(i);
            if (List.of("org.hibernate.orm.jdbc.error", "org.hibernate.orm.jdbc.warn").contains(logger.getAttribute("name"))) {
                found.add(logger.getParentNode().getNodeName() + " " + logger.getAttribute("name") + " " + logger.getAttribute("level"));
            }
        }
        assertThat(found).containsExactlyInAnyOrder(
            "configuration org.hibernate.orm.jdbc.error off", "configuration org.hibernate.orm.jdbc.warn off");
    }

    /** 응답 계약은 그대로: 409 CONFLICT + 고정 문구 */
    private void conflict(String path) throws Exception {
        mvc.perform(post(path))
            .andExpect(status().isConflict())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(content().json("""
                {"title":"Conflict","status":409,"detail":"%s","instance":"%s","code":"CONFLICT","errors":[]}
                """.formatted(ErrorCode.CONFLICT.getDefaultDetail(), path)));
    }

    private String integrityWarn() {
        List<ILoggingEvent> events = logs.list.stream()
            .filter(e -> e.getLoggerName().equals(GlobalExceptionHandler.class.getName()) && e.getLevel() == Level.WARN).toList();
        assertThat(events).hasSize(1);
        return events.getFirst().getFormattedMessage();
    }

    private String logged() {
        return logs.list.stream()
            .map(e -> e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(e.getThrowableProxy())))
            .collect(Collectors.joining("\n"));
    }
}
