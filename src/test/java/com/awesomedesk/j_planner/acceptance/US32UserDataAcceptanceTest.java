package com.awesomedesk.j_planner.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.awesomedesk.j_planner.common.crypto.DataCipher;
import com.awesomedesk.j_planner.common.crypto.NotesEncryptor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * US-32 모든 데이터가 사용자별로 저장되고, 기존 1인 데이터는 admin 계정으로 옮겨진다 (SEC-01·02·03, D-060·D-061).
 * 설계: 07-db-design.md 11절, 08-api-design.md 13-2절.
 * <p>
 * 로그인 API(US-34) 전이라 '로그인'은 요청에 회원을 직접 붙여 흉내 낸다 (기본 admin, {@code as(id)}, {@code anonymous()}).
 * AC4(BE가 DB·API·로그인 유지 방식 제안 → 대표님 결정)는 문서로 끝났다 (12-m5-be-proposal.md, D-061) — 테스트 없음.
 */
@DisplayName("US-32 사용자별 데이터")
class US32UserDataAcceptanceTest extends AcceptanceTest {

    @Autowired
    private DataCipher cipher;

    private static final String WEEK_FROM = "2026-09-20";
    private static final String WEEK_TO = "2026-09-26";

    private long other;

    @BeforeEach
    void createOtherUser() {
        other = createUser("other@test.local");
    }

    // ------------------------------------------------------------------ AC1

    @Test
    @DisplayName("AC1: 새 회원도 자기 기본 데이터(미지정 카테고리·설정·사이드바 4개)를 갖는다")
    void newUserHasOwnDefaults() throws Exception {
        mvc.perform(get("/api/v1/categories").with(as(other)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].name").value("미지정"))
            .andExpect(jsonPath("$[0].isDefault").value(true))
            .andExpect(jsonPath("$[0].id").value((int) defaultCategoryId(other)));

        mvc.perform(get("/api/v1/settings").with(as(other)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.weekStartDay").value("SUN"))
            .andExpect(jsonPath("$.darkMode").value(false))
            .andExpect(jsonPath("$.sidebarItems.length()").value(4))
            .andExpect(jsonPath("$.sidebarItems[0].type").value("TODO"));
    }

    @Test
    @DisplayName("AC1: 유일 규칙(카테고리 이름·일기 날짜·설정 1행)은 사용자별이다")
    void uniqueRulesArePerUser() throws Exception {
        createCategory("공부");
        send(post("/api/v1/categories"), "{\"name\":\"공부\"}", as(other)).andExpect(status().isCreated());

        putJson("/api/v1/diaries/" + TODAY, "{\"content\":\"admin 일기\"}").andExpect(status().isCreated());
        send(put("/api/v1/diaries/" + TODAY), "{\"content\":\"다른 회원 일기\"}", as(other)).andExpect(status().isCreated());
        getJson("/api/v1/diaries/" + TODAY).andExpect(jsonPath("$.content").value("admin 일기"));

        send(patch("/api/v1/settings"), "{\"darkMode\":true}", as(other)).andExpect(jsonPath("$.darkMode").value(true));
        getJson("/api/v1/settings").andExpect(jsonPath("$.darkMode").value(false));
    }

    // ------------------------------------------------------------------ AC2

    @Test
    @DisplayName("AC2: 목록 조회는 로그인한 사람의 데이터만 돌려준다")
    void listsShowOnlyMyData() throws Exception {
        AdminData a = createAdminData();
        completeAdminTodoToday(a.todo());

        assertEmpty(other, "/api/v1/schedules?from=" + WEEK_FROM + "&to=" + WEEK_TO);
        assertEmpty(other, "/api/v1/todos?date=" + TODAY);
        assertEmpty(other, "/api/v1/todos?from=" + WEEK_FROM + "&to=" + WEEK_TO);
        assertEmpty(other, "/api/v1/todos?completedOn=" + TODAY);
        assertEmpty(other, "/api/v1/ddays");
        assertEmpty(other, "/api/v1/dday-marks?from=" + WEEK_FROM + "&to=" + WEEK_TO);
        assertEmpty(other, "/api/v1/diaries?from=" + WEEK_FROM + "&to=" + WEEK_TO);
        assertEmpty(other, "/api/v1/memos");
        mvc.perform(get("/api/v1/categories").with(as(other)))
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].scheduleCount").value(0))
            .andExpect(jsonPath("$[0].todoCount").value(0));

        // admin은 그대로 보인다
        assertThat(ids(getJson("/api/v1/schedules?from=" + WEEK_FROM + "&to=" + WEEK_TO))).containsExactly((int) a.schedule());
        assertThat(ids(getJson("/api/v1/memos"))).containsExactly((int) a.memo());
    }

    @Test
    @DisplayName("AC2: 다른 계정의 id로 읽기·수정·삭제·순서 이동을 하면 404이고, 원래 데이터는 그대로다")
    void otherUsersIdsAreNotFound() throws Exception {
        AdminData a = createAdminData();

        Map<String, Long> ids = Map.of("categories", a.category(), "schedules", a.schedule(), "todos", a.todo(),
            "ddays", a.dday(), "memos", a.memo());
        for (String endpoint : NOT_FOUND_ENDPOINTS) {
            String[] methodAndPath = endpoint.split(" ");
            String path = methodAndPath[1];
            String url = path.replace("{id}", String.valueOf(ids.get(path.split("/")[1]))).replace("{date}", TODAY);
            String body = methodAndPath[0].equals("PUT") ? "{\"afterId\":null}" : "{\"title\":\"바꿈\",\"name\":\"바꿈\"}";
            ResultActions result = send(new Endpoint(HttpMethod.valueOf(methodAndPath[0]), path, url).request(), body, as(other));
            assertThat(result.andReturn().getResponse().getStatus()).as(endpoint).isEqualTo(404);
            result.andExpect(jsonPath("$.code").value("NOT_FOUND"));
        }

        // admin 데이터는 그대로
        getJson("/api/v1/schedules/" + a.schedule()).andExpect(status().isOk()).andExpect(jsonPath("$.title").value("회의"));
        getJson("/api/v1/todos/" + a.todo()).andExpect(status().isOk()).andExpect(jsonPath("$.title").value("보고서"));
        getJson("/api/v1/ddays/" + a.dday()).andExpect(status().isOk()).andExpect(jsonPath("$.title").value("시험"));
        getJson("/api/v1/memos/" + a.memo()).andExpect(status().isOk()).andExpect(jsonPath("$.title").value("장보기"));
        getJson("/api/v1/diaries/" + TODAY).andExpect(status().isOk()).andExpect(jsonPath("$.content").value("admin 일기"));
        assertThat((List<String>) read(getJson("/api/v1/categories"), "$[*].name")).containsExactly("미지정", "공부");
    }

    @Test
    @DisplayName("AC2: 다른 계정의 카테고리를 일정·Todo에 넣거나, 다른 계정의 항목 뒤로 옮기면 400이다")
    void otherUsersReferencesAreRejected() throws Exception {
        AdminData a = createAdminData();

        send(post("/api/v1/schedules"), "{\"title\":\"남의 카테고리\",\"allDay\":false,\"start\":\"2026-09-25T10:00:00\","
            + "\"end\":\"2026-09-25T11:00:00\",\"categoryId\":" + a.category() + "}", as(other))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.errors[0].field").value("categoryId"));
        send(post("/api/v1/todos"), "{\"title\":\"남의 카테고리\",\"type\":\"DAY\",\"startDate\":\"" + TODAY + "\",\"endDate\":\""
            + TODAY + "\",\"categoryId\":" + a.category() + "}", as(other))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.errors[0].field").value("categoryId"));

        long myTodo = idOf(send(post("/api/v1/todos"), "{\"title\":\"내 Todo\",\"type\":\"DAY\",\"startDate\":\"" + TODAY
            + "\",\"endDate\":\"" + TODAY + "\"}", as(other)));
        send(put("/api/v1/todos/" + myTodo + "/position"), "{\"afterId\":" + a.todo() + "}", as(other))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.errors[0].field").value("afterId"));
    }

    @Test
    @DisplayName("AC2: 요청 본문의 userId는 받지 않는다 — 항상 로그인한 사람의 데이터로 저장된다")
    void userIdInBodyIsIgnored() throws Exception {
        send(post("/api/v1/memos"), "{\"title\":\"몰래\",\"content\":\"admin 것으로?\",\"userId\":" + ADMIN_ID + "}", as(other))
            .andExpect(status().isCreated());

        assertThat(ids(getJson("/api/v1/memos"))).isEmpty();
        assertThat(ids(mvc.perform(get("/api/v1/memos").with(as(other))))).hasSize(1);
    }

    @Test
    @DisplayName("AC2: 로그인하지 않으면 모든 데이터 API가 401 UNAUTHENTICATED다")
    void anonymousIsUnauthorized() throws Exception {
        for (Endpoint e : DATA_ENDPOINTS) {
            send(e.request(), "{}", anonymous())
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }
        getJson("/api/v1/health").andExpect(status().isOk()); // 상태 확인은 로그인 없이
        mvc.perform(get("/api/v1/health").with(anonymous())).andExpect(status().isOk());
    }

    @Test
    @DisplayName("AC2: 위 401 검사는 명세(08-openapi.yaml)의 모든 데이터 API를 빠짐없이 덮는다")
    void endpointListCoversSpec() throws Exception {
        Set<String> tested = new TreeSet<>();
        DATA_ENDPOINTS.forEach(e -> tested.add(e.method() + " " + e.path()));
        assertThat(tested).isEqualTo(specDataOperations());
    }

    @Test
    @DisplayName("AC2: 위 404 검사는 명세(08-openapi.yaml)의 경로 변수가 있는 데이터 API를 빠짐없이 덮는다 (제외: 아래 NOT_FOUND_EXCLUDED)")
    void notFoundListCoversSpec() throws Exception {
        Set<String> withPathVariable = new TreeSet<>();
        specDataOperations().stream().filter(op -> op.contains("{")).forEach(withPathVariable::add);
        assertThat(withPathVariable).as("제외 목록은 명세에 있는 API만").containsAll(NOT_FOUND_EXCLUDED.keySet());
        withPathVariable.removeAll(NOT_FOUND_EXCLUDED.keySet());
        assertThat(new TreeSet<>(NOT_FOUND_ENDPOINTS)).isEqualTo(withPathVariable);
    }

    // ------------------------------------------------------------------ AC3

    @Test
    @DisplayName("AC3: 마이그레이션이 admin 계정(설정한 이메일, 일반 회원)을 만들고 기존 데이터를 모두 연결한다")
    void migrationMovesExistingDataToAdmin(@Value("${spring.datasource.url}") String url,
                                           @Value("${spring.datasource.username}") String username,
                                           @Value("${spring.datasource.password}") String password) {
        String migrationUrl = url.replaceFirst("/jp_test\\?", "/jp_test_migration?");
        assertThat(migrationUrl).contains("jp_test_migration");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(migrationUrl, username, password);
        JdbcTemplate db = new JdbcTemplate(dataSource);
        Flyway v1 = flyway(dataSource, "1");
        v1.clean();
        v1.migrate();

        // V1 시절(1인 사용) 데이터
        long category = insertV1Data(db);

        flyway(dataSource, "latest").migrate();

        Map<String, Object> admin = db.queryForMap("SELECT user_id, email, name, status FROM users");
        assertThat(admin).containsEntry("email", "owner@test.local").containsEntry("status", "ACTIVE");
        long adminId = ((Number) admin.get("user_id")).longValue();
        for (String table : List.of("categories", "calendars", "todos", "ddays", "diaries", "memos", "user_settings", "sidebar_items")) {
            assertThat(db.queryForList("SELECT DISTINCT user_id FROM " + table, Long.class))
                .as(table).containsExactly(adminId);
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM categories", Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT category_id FROM todos", Long.class)).isEqualTo(category);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM sidebar_items", Integer.class)).isEqualTo(4);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM users", Integer.class)).isEqualTo(1);
        // US-41: 암호화 전 원문은 원문 칸에 그대로, 암호문 칸은 비어 있다 → 켤 때 작업(NotesEncryptor)이 옮긴다 (전체 경로, PO #317)
        assertThat(db.queryForMap("SELECT content, content_enc FROM diaries")).containsEntry("content", "일기").containsEntry("content_enc", null);
        assertThat(new NotesEncryptor(db, cipher).encryptPlaintext()).isEqualTo(2);
        assertThat(db.queryForObject("SELECT content FROM diaries", String.class)).isNull();
        assertThat(cipher.decrypt(db.queryForObject("SELECT content_enc FROM diaries", byte[].class))).isEqualTo("일기");
        assertThat(db.queryForMap("SELECT title, content FROM memos")).containsEntry("title", null).containsEntry("content", null);
        assertThat(cipher.decrypt(db.queryForObject("SELECT title_enc FROM memos", byte[].class))).isEqualTo("장보기");
        assertThat(cipher.decrypt(db.queryForObject("SELECT content_enc FROM memos", byte[].class))).isEqualTo("우유");
    }

    @Test
    @DisplayName("US-41: 처음 설계(옛 V8·V10)가 이미 적용된 DB(공유 로컬 jp, 2026-11-01)도 V11이 원문 칸·암호문 칸으로 옮긴다 — 암호문·원문 표시·손상값을 각각 제자리로, 손상값은 암호문 칸에 그대로 (PO #317)")
    void v11MovesOldEncryptionLayout(@Value("${spring.datasource.url}") String url,
                                     @Value("${spring.datasource.username}") String username,
                                     @Value("${spring.datasource.password}") String password) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url.replaceFirst("/jp_test\\?", "/jp_test_migration?"), username, password);
        JdbcTemplate db = new JdbcTemplate(dataSource);
        Flyway v1 = flyway(dataSource, "1");
        v1.clean();
        v1.migrate();
        insertV1Data(db); // 일기 '일기', 메모 '장보기'/'우유'
        flyway(dataSource, "10").migrate();
        long admin = db.queryForObject("SELECT user_id FROM users", Long.class);

        // 처음 설계의 앱(a80ba63)이 남긴 상태: content 칸에 암호문(키 버전 1) 또는 원문 표시(0x00) 또는 손상값
        byte[] corrupt = {2, 9, 9};
        db.update("INSERT INTO diaries (user_id, diary_date, content) VALUES (?, '2026-09-26', ?)", admin, cipher.encrypt("암호 일기"));
        db.update("INSERT INTO diaries (user_id, diary_date, content) VALUES (?, '2026-09-27', ?)", admin, corrupt);
        db.update("INSERT INTO memos (user_id, title, content) VALUES (?, ?, ?)", admin, cipher.encrypt("암호 제목"), marked("원문 내용"));

        flyway(dataSource, "latest").migrate();

        assertThat(db.queryForMap("SELECT content, content_enc FROM diaries WHERE diary_date = '2026-09-25'"))
            .containsEntry("content", "일기").containsEntry("content_enc", null);
        Map<String, Object> sealed = db.queryForMap("SELECT content, content_enc FROM diaries WHERE diary_date = '2026-09-26'");
        assertThat(sealed.get("content")).isNull();
        assertThat(cipher.decrypt((byte[]) sealed.get("content_enc"))).isEqualTo("암호 일기");
        assertThat(db.queryForMap("SELECT content, content_enc FROM diaries WHERE diary_date = '2026-09-27'"))
            .containsEntry("content", null).containsEntry("content_enc", corrupt);
        Map<String, Object> memo = db.queryForMap("SELECT title, title_enc, content, content_enc FROM memos WHERE title_enc IS NOT NULL OR title IS NULL");
        assertThat(memo).containsEntry("title", null).containsEntry("content", "원문 내용").containsEntry("content_enc", null);
        assertThat(cipher.decrypt((byte[]) memo.get("title_enc"))).isEqualTo("암호 제목");
        assertThat(db.queryForMap("SELECT title, content FROM memos WHERE title = '장보기'")).containsEntry("content", "우유");

        // 켤 때 작업: 원문 칸만 옮기고 손상값은 그대로
        assertThat(new NotesEncryptor(db, cipher).encryptPlaintext()).isEqualTo(3);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM diaries WHERE content IS NOT NULL", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM memos WHERE title IS NOT NULL OR content IS NOT NULL", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT content_enc FROM diaries WHERE diary_date = '2026-09-27'", byte[].class)).isEqualTo(corrupt);
    }

    @Test
    @DisplayName("D-130: V12가 기존 회원의 설정 행에 주차 표시 '켬'(Y)을 채우고 다른 설정은 그대로 둔다. 새 회원 행도 기본 Y, Y·N 말고는 거부")
    void v12AddsShowWeekNumbers(@Value("${spring.datasource.url}") String url,
                                @Value("${spring.datasource.username}") String username,
                                @Value("${spring.datasource.password}") String password) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url.replaceFirst("/jp_test\\?", "/jp_test_migration?"), username, password);
        JdbcTemplate db = new JdbcTemplate(dataSource);
        Flyway v1 = flyway(dataSource, "1");
        v1.clean();
        v1.migrate();
        flyway(dataSource, "11").migrate();
        long admin = db.queryForObject("SELECT user_id FROM users", Long.class);
        db.update("UPDATE user_settings SET dark_mode = 'Y', week_start_day = 'MON' WHERE user_id = ?", admin);

        flyway(dataSource, "latest").migrate();

        assertThat(db.queryForMap("SELECT show_week_numbers, dark_mode, week_start_day FROM user_settings WHERE user_id = ?", admin))
            .containsEntry("show_week_numbers", "Y").containsEntry("dark_mode", "Y").containsEntry("week_start_day", "MON");
        db.update("INSERT INTO users (email, name, status) VALUES ('new@test.local', '새 회원', 'ACTIVE')");
        long member = db.queryForObject("SELECT user_id FROM users WHERE email = 'new@test.local'", Long.class);
        db.update("INSERT INTO user_settings (user_id) VALUES (?)", member);
        assertThat(db.queryForObject("SELECT show_week_numbers FROM user_settings WHERE user_id = ?", String.class, member)).isEqualTo("Y");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> db.update("UPDATE user_settings SET show_week_numbers = 'X' WHERE user_id = ?", member))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
    }

    @Test
    @DisplayName("D-154: V14가 기존 회원의 설정 행에 작은 Todo 체크칸 '표시'(Y)를 채우고 다른 설정은 그대로 둔다. 새 회원 행도 기본 Y, Y·N 말고는 거부")
    void v14AddsShowSmallTodoCheckboxes(@Value("${spring.datasource.url}") String url,
                                        @Value("${spring.datasource.username}") String username,
                                        @Value("${spring.datasource.password}") String password) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url.replaceFirst("/jp_test\\?", "/jp_test_migration?"), username, password);
        JdbcTemplate db = new JdbcTemplate(dataSource);
        Flyway v13 = flyway(dataSource, "13");
        v13.clean();
        v13.migrate();
        long admin = db.queryForObject("SELECT user_id FROM users", Long.class);
        db.update("UPDATE user_settings SET week_start_day = 'MON', start_view = 'WEEK', time_format = '12H', slot_minutes = 30, show_week_numbers = 'N',"
            + " dark_mode = 'Y', color_theme = 'GRAY', sidebar_open = 'N', updated_at = '2026-09-01 10:00:00' WHERE user_id = ?", admin);
        Map<String, Object> before = db.queryForMap("SELECT * FROM user_settings WHERE user_id = ?", admin);

        flyway(dataSource, "latest").migrate();

        Map<String, Object> after = db.queryForMap("SELECT * FROM user_settings WHERE user_id = ?", admin);
        assertThat(after).containsAllEntriesOf(before).containsEntry("show_small_todo_checkboxes", "Y").hasSize(before.size() + 1);
        long member = newMemberWithSettings(db);
        assertThat(db.queryForObject("SELECT show_small_todo_checkboxes FROM user_settings WHERE user_id = ?", String.class, member)).isEqualTo("Y");
        assertThatThrownBy(() -> db.update("UPDATE user_settings SET show_small_todo_checkboxes = 'X' WHERE user_id = ?", member))
            .isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("D-154: BE만 V14 이전으로 되돌려도 된다 — V14를 모르는 Flyway가 그대로 켜지고, 예전 코드의 가입·설정 저장 SQL이 되며 회원이 고른 '숨김'은 남는다")
    void codeBeforeV14WorksOnV14Database(@Value("${spring.datasource.url}") String url,
                                         @Value("${spring.datasource.username}") String username,
                                         @Value("${spring.datasource.password}") String password,
                                         @TempDir Path oldMigrations) throws IOException {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url.replaceFirst("/jp_test\\?", "/jp_test_migration?"), username, password);
        JdbcTemplate db = new JdbcTemplate(dataSource);
        Flyway latest = flyway(dataSource, "latest");
        latest.clean();
        latest.migrate();
        long admin = db.queryForObject("SELECT user_id FROM users", Long.class);
        db.update("UPDATE user_settings SET show_small_todo_checkboxes = 'N' WHERE user_id = ?", admin);

        // 예전 jar에는 V14 파일이 없다
        for (Resource file : new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*.sql")) {
            if (Integer.parseInt(file.getFilename().substring(1, file.getFilename().indexOf("__"))) < 14) {
                Files.write(oldMigrations.resolve(file.getFilename()), file.getContentAsByteArray());
            }
        }
        Flyway old = Flyway.configure().dataSource(dataSource).locations("filesystem:" + oldMigrations)
            .placeholders(Map.of("admin_email", "Owner@Test.local")).load();
        assertThat(old.migrate().migrationsExecuted).isZero();

        db.update("UPDATE user_settings SET color_theme = 'GRAY', dark_mode = 'Y', show_week_numbers = 'N', sidebar_open = 'N', slot_minutes = 30,"
            + " start_view = 'WEEK', time_format = '12H', updated_at = '2026-09-25 09:00:00', week_start_day = 'MON' WHERE user_id = ?", admin);
        assertThat(db.queryForMap("SELECT show_small_todo_checkboxes, week_start_day FROM user_settings WHERE user_id = ?", admin))
            .containsEntry("show_small_todo_checkboxes", "N").containsEntry("week_start_day", "MON");
        assertThat(db.queryForObject("SELECT show_small_todo_checkboxes FROM user_settings WHERE user_id = ?", String.class, newMemberWithSettings(db)))
            .isEqualTo("Y");
    }

    /** UserDataInitializer와 같은 SQL — 회원번호만 넣는다 */
    private static long newMemberWithSettings(JdbcTemplate db) {
        db.update("INSERT INTO users (email, name, status) VALUES ('new@test.local', '새 회원', 'ACTIVE')");
        long member = db.queryForObject("SELECT user_id FROM users WHERE email = 'new@test.local'", Long.class);
        db.update("INSERT INTO user_settings (user_id) VALUES (?)", member);
        return member;
    }

    @Test
    @DisplayName("#333: V13이 이미 휴면인 회원의 구글 이메일을 dormant_profiles로 옮긴다 — 활성 회원·구글 없는 휴면 회원·이메일·이름·옮긴 시각은 그대로. 예전 코드의 휴면 전환 SQL도 그대로 된다")
    void v13MovesDormantGoogleEmail(@Value("${spring.datasource.url}") String url,
                                    @Value("${spring.datasource.username}") String username,
                                    @Value("${spring.datasource.password}") String password) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url.replaceFirst("/jp_test\\?", "/jp_test_migration?"), username, password);
        JdbcTemplate db = new JdbcTemplate(dataSource);
        Flyway v1 = flyway(dataSource, "1");
        v1.clean();
        v1.migrate();
        flyway(dataSource, "12").migrate();
        db.update("INSERT INTO users (user_id, email, name, status, dormant_at) VALUES (101, NULL, NULL, 'DORMANT', '2026-01-02 04:10:00'),"
            + " (102, NULL, NULL, 'DORMANT', '2026-01-02 04:10:00'), (103, 'active@test.local', '활성', 'ACTIVE', NULL)");
        db.update("INSERT INTO dormant_profiles (user_id, email, name, moved_at) VALUES (101, 'a@test.local', '가', '2026-01-02 04:10:00'),"
            + " (102, 'b@test.local', '나', '2026-01-02 04:10:00')");
        db.update("INSERT INTO user_identities (user_id, provider, provider_subject, email_at_link, linked_at) VALUES"
            + " (101, 'GOOGLE', 'sub-101', 'a@gmail.com', '2025-01-01 00:00:00'), (103, 'GOOGLE', 'sub-103', 'active@gmail.com', '2025-01-01 00:00:00')");

        flyway(dataSource, "latest").migrate();

        assertThat(db.queryForList("SELECT CONCAT_WS('|', user_id, email, name, moved_at, COALESCE(google_email, '-')) FROM dormant_profiles ORDER BY user_id", String.class))
            .containsExactly("101|a@test.local|가|2026-01-02 04:10:00|a@gmail.com", "102|b@test.local|나|2026-01-02 04:10:00|-");
        assertThat(db.queryForList("SELECT CONCAT_WS('|', user_id, provider_subject, COALESCE(email_at_link, '-'), linked_at) FROM user_identities ORDER BY user_id", String.class))
            .containsExactly("101|sub-101|-|2025-01-01 00:00:00", "103|sub-103|active@gmail.com|2025-01-01 00:00:00");

        // 예전 코드(V13 전)의 휴면 전환 SQL — 새 칸을 몰라도 실패하지 않는다
        assertThat(db.update("INSERT INTO dormant_profiles (user_id, email, name, moved_at) SELECT user_id, email, name, NOW() FROM users WHERE user_id = 103")).isEqualTo(1);
    }

    /** 처음 설계 V10의 원문 표시(첫 바이트 0) + UTF-8 */
    private static byte[] marked(String text) {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        byte[] marked = new byte[utf8.length + 1];
        System.arraycopy(utf8, 0, marked, 1, utf8.length);
        return marked;
    }

    // ------------------------------------------------------------------ 준비

    /** 남의 id·날짜로 부르면 404여야 하는 API (명세와 같은지 notFoundListCoversSpec이 확인). {id}는 첫 경로 조각별 admin 데이터, {date}는 TODAY */
    private static final List<String> NOT_FOUND_ENDPOINTS = List.of(
        "PATCH /categories/{id}", "DELETE /categories/{id}", "PUT /categories/{id}/position",
        "GET /schedules/{id}", "PATCH /schedules/{id}", "DELETE /schedules/{id}",
        "GET /todos/{id}", "PATCH /todos/{id}", "DELETE /todos/{id}", "PUT /todos/{id}/position",
        "GET /ddays/{id}", "PATCH /ddays/{id}", "DELETE /ddays/{id}", "PUT /ddays/{id}/position",
        "GET /memos/{id}", "PATCH /memos/{id}", "DELETE /memos/{id}",
        "GET /diaries/{date}", "DELETE /diaries/{date}");

    /**
     * 경로 변수가 있지만 404 검사에서 빼는 데이터 API와 이유.
     * /me/**(남의 기기 id 404는 US37MyAccountAcceptanceTest AC1)·/auth/**·/health는 specDataOperations가 이미 뺀다.
     */
    private static final Map<String, String> NOT_FOUND_EXCLUDED = Map.of(
        "PUT /diaries/{date}", "날짜별 쓰기(upsert)라 남의 날짜가 없다 — 같은 날짜로 써도 자기 일기가 생긴다 (uniqueRulesArePerUser)");

    /** 로그인이 필요한 데이터 API 전부 (명세와 같은지 endpointListCoversSpec이 확인) */
    private static final List<Endpoint> DATA_ENDPOINTS = List.of(
        new Endpoint(HttpMethod.GET, "/categories", "/categories"),
        new Endpoint(HttpMethod.POST, "/categories", "/categories"),
        new Endpoint(HttpMethod.PATCH, "/categories/{id}", "/categories/1"),
        new Endpoint(HttpMethod.DELETE, "/categories/{id}", "/categories/1"),
        new Endpoint(HttpMethod.PUT, "/categories/{id}/position", "/categories/1/position"),
        new Endpoint(HttpMethod.GET, "/schedules", "/schedules?from=" + WEEK_FROM + "&to=" + WEEK_TO),
        new Endpoint(HttpMethod.POST, "/schedules", "/schedules"),
        new Endpoint(HttpMethod.GET, "/schedules/{id}", "/schedules/1"),
        new Endpoint(HttpMethod.PATCH, "/schedules/{id}", "/schedules/1"),
        new Endpoint(HttpMethod.DELETE, "/schedules/{id}", "/schedules/1"),
        new Endpoint(HttpMethod.GET, "/todos", "/todos?date=" + TODAY),
        new Endpoint(HttpMethod.POST, "/todos", "/todos"),
        new Endpoint(HttpMethod.GET, "/todos/{id}", "/todos/1"),
        new Endpoint(HttpMethod.PATCH, "/todos/{id}", "/todos/1"),
        new Endpoint(HttpMethod.DELETE, "/todos/{id}", "/todos/1"),
        new Endpoint(HttpMethod.PUT, "/todos/{id}/position", "/todos/1/position"),
        new Endpoint(HttpMethod.GET, "/ddays", "/ddays"),
        new Endpoint(HttpMethod.POST, "/ddays", "/ddays"),
        new Endpoint(HttpMethod.GET, "/ddays/{id}", "/ddays/1"),
        new Endpoint(HttpMethod.PATCH, "/ddays/{id}", "/ddays/1"),
        new Endpoint(HttpMethod.DELETE, "/ddays/{id}", "/ddays/1"),
        new Endpoint(HttpMethod.PUT, "/ddays/{id}/position", "/ddays/1/position"),
        new Endpoint(HttpMethod.GET, "/dday-marks", "/dday-marks?from=" + WEEK_FROM + "&to=" + WEEK_TO),
        new Endpoint(HttpMethod.GET, "/diaries", "/diaries?from=" + WEEK_FROM + "&to=" + WEEK_TO),
        new Endpoint(HttpMethod.GET, "/diaries/{date}", "/diaries/" + TODAY),
        new Endpoint(HttpMethod.PUT, "/diaries/{date}", "/diaries/" + TODAY),
        new Endpoint(HttpMethod.DELETE, "/diaries/{date}", "/diaries/" + TODAY),
        new Endpoint(HttpMethod.GET, "/memos", "/memos"),
        new Endpoint(HttpMethod.POST, "/memos", "/memos"),
        new Endpoint(HttpMethod.GET, "/memos/{id}", "/memos/1"),
        new Endpoint(HttpMethod.PATCH, "/memos/{id}", "/memos/1"),
        new Endpoint(HttpMethod.DELETE, "/memos/{id}", "/memos/1"),
        new Endpoint(HttpMethod.GET, "/settings", "/settings"),
        new Endpoint(HttpMethod.PATCH, "/settings", "/settings"));

    private record Endpoint(HttpMethod method, String path, String url) {
        MockHttpServletRequestBuilder request() {
            return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(method, "/api/v1" + url);
        }
    }

    /** 명세의 데이터 API ("GET /todos" …). 상태 확인·인증(/auth)·내 계정(/me)은 뺀다 */
    private static Set<String> specDataOperations() throws Exception {
        String spec;
        try (InputStream in = new ClassPathResource("static/openapi.yaml").getInputStream()) {
            spec = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String paths = spec.substring(spec.indexOf("\npaths:"), spec.indexOf("\ncomponents:"));
        Set<String> result = new TreeSet<>();
        String current = null;
        Matcher m = Pattern.compile("(?m)^  (/\\S+):$|^    (get|post|put|patch|delete):$").matcher(paths);
        while (m.find()) {
            if (m.group(1) != null) {
                current = m.group(1);
            } else if (!isPublicOrAccount(current)) {
                result.add(m.group(2).toUpperCase() + " " + current);
            }
        }
        return result;
    }

    private static boolean isPublicOrAccount(String path) {
        return path.equals("/health") || path.startsWith("/auth/") || path.equals("/me") || path.startsWith("/me/");
    }

    private ResultActions send(MockHttpServletRequestBuilder request, String json, RequestPostProcessor user) throws Exception {
        return mvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(json).with(user));
    }

    private void assertEmpty(long userId, String url) throws Exception {
        mvc.perform(get(url).with(as(userId)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(0));
    }

    private record AdminData(long category, long schedule, long todo, long dday, long memo) {
    }

    private AdminData createAdminData() throws Exception {
        long category = createCategory("공부");
        long schedule = createSchedule("회의", "2026-09-25T10:00:00", "2026-09-25T11:00:00", category);
        long todo = createTodo("{\"title\":\"보고서\",\"type\":\"DAY\",\"startDate\":\"" + TODAY + "\",\"endDate\":\"" + TODAY
            + "\",\"categoryId\":" + category + "}");
        long dday = idOf(postJson("/api/v1/ddays", "{\"title\":\"시험\",\"targetDate\":\"2026-09-26\",\"countType\":\"COUNTDOWN\","
            + "\"display\":{\"lastDays\":{\"enabled\":true,\"days\":7}}}"));
        long memo = idOf(postJson("/api/v1/memos", "{\"title\":\"장보기\",\"content\":\"우유\"}"));
        putJson("/api/v1/diaries/" + TODAY, "{\"content\":\"admin 일기\"}").andExpect(status().isCreated());
        return new AdminData(category, schedule, todo, dday, memo);
    }

    private void completeAdminTodoToday(long todo) throws Exception {
        patchJson("/api/v1/todos/" + todo, "{\"completed\":true}").andExpect(status().isOk());
    }

    private static Flyway flyway(DriverManagerDataSource dataSource, String target) {
        return Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .placeholders(Map.of("admin_email", "Owner@Test.local"))
            .cleanDisabled(false)
            .target(target)
            .load();
    }

    /** V1 테이블 모양 그대로 넣는다 (user_id 없음). 기본 데이터(미지정·설정·사이드바)는 V1이 넣었다 */
    private static long insertV1Data(JdbcTemplate db) {
        db.update("INSERT INTO categories (name, color, sort_order) VALUES ('공부', '#2F62A8', 1)");
        long category = db.queryForObject("SELECT category_id FROM categories WHERE name = '공부'", Long.class);
        db.update("INSERT INTO calendars (category_id, title, start_date_time, end_date_time) VALUES (?, '회의', '2026-09-25 10:00:00', '2026-09-25 11:00:00')", category);
        db.update("INSERT INTO todos (category_id, title, start_date, end_date) VALUES (?, '보고서', '2026-09-25', '2026-09-25')", category);
        db.update("INSERT INTO ddays (title, target_date) VALUES ('시험', '2026-10-01')");
        db.update("INSERT INTO diaries (diary_date, content) VALUES ('2026-09-25', '일기')");
        db.update("INSERT INTO memos (title, content) VALUES ('장보기', '우유')");
        return category;
    }

}
