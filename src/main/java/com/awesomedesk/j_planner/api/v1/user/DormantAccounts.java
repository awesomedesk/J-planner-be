package com.awesomedesk.j_planner.api.v1.user;

import com.awesomedesk.j_planner.api.v1.me.AccountDeletionService;
import com.awesomedesk.j_planner.common.audit.AuditEvent;
import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.log.EmailMasker;
import com.awesomedesk.j_planner.common.log.ErrorSummary;
import com.awesomedesk.j_planner.common.mail.AuthMailer;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 휴면 (US-38, D-061·D-069, 07 11-2). 기준 = 마지막 로그인(없으면 가입 시각).
 * <ol>
 *   <li>1년 되기 30일 전: 안내 메일 한 번 ({@code dormant_notice_sent_at})</li>
 *   <li>1년 지나고 안내 30일 뒤: 휴면 — 이메일·이름과 연결된 구글 이메일(#333)을 {@code dormant_profiles}로 옮기고 원래 칸은 비움, 모든 기기 로그아웃, 남은 메일 링크 무효.
 *       비밀번호·구글 연결(번호 sub)·작성 데이터는 그대로 (다시 로그인해 복원할 때 필요)</li>
 *   <li>휴면 4년 뒤: 탈퇴와 같은 순서로 모두 삭제</li>
 * </ol>
 * 정지(suspended_at)는 건드리지 않는다 — 정지된 회원도 휴면은 진행 (D-069). 복원은 비밀번호·연결된 구글로 로그인했을 때({@link #recordLogin}).
 * 대상을 고른 뒤 바꾸기·지우기 직전에 회원 행을 잠그고 조건을 다시 본다 — 로그인과 겹쳐도 로그인한 회원이 휴면·삭제되지 않게 (PO #7).
 */
@Slf4j
@Component
public class DormantAccounts {

    private static final String LOGIN_PATH = "/login";
    private static final Map<String, String> DORMANT_EXPIRED = Map.of("reason", "DORMANT_EXPIRED");
    private static final String BASE = "COALESCE(last_login_at, created_at)";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final DeviceSessions deviceSessions;
    private final AccountDeletionService deletion;
    private final AuditLogger audit;
    private final AuthMailer mailer;
    private final Clock clock;
    private final String webBaseUrl;

    public DormantAccounts(JdbcTemplate jdbc, TransactionTemplate transaction, DeviceSessions deviceSessions, AccountDeletionService deletion,
                           AuditLogger audit, AuthMailer mailer, Clock clock, @Value("${app.web.base-url}") String webBaseUrl) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.deviceSessions = deviceSessions;
        this.deletion = deletion;
        this.audit = audit;
        this.mailer = mailer;
        this.clock = clock;
        this.webBaseUrl = webBaseUrl.endsWith("/") ? webBaseUrl.substring(0, webBaseUrl.length() - 1) : webBaseUrl;
    }

    /** 매일 04:10 KST — 4년 지난 휴면 삭제 → 휴면 → 안내 순서 */
    @Scheduled(cron = "0 10 4 * * *", zone = "Asia/Seoul")
    public void run() {
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        int deleted = 0;
        for (long userId : dueForDeletion(now)) {
            deleted += deleteDormant(userId, now) ? 1 : 0;
        }
        int dormant = 0;
        for (long userId : dueForDormancy(now)) {
            dormant += toDormant(userId, now) ? 1 : 0;
        }
        int noticed = sendNotices(now);
        if (deleted + dormant + noticed > 0) {
            log.info("휴면 작업: 안내 {}명, 휴면 {}명, 삭제 {}명", noticed, dormant, deleted);
        }
    }

    /**
     * 안내 메일 — 보내기에 성공했을 때만 {@code dormant_notice_sent_at}을 남긴다. 실패하면 다음 날 다시 보낸다 (PO #7 1번).
     * 휴면은 안내를 남긴 날부터 30일 뒤라, 실패한 안내로 휴면이 되지는 않는다.
     */
    private int sendNotices(LocalDateTime now) {
        return sendNotices(jdbc.queryForList("SELECT user_id, email, name, " + BASE + " AS base FROM users"
            + " WHERE status = 'ACTIVE' AND dormant_notice_sent_at IS NULL AND " + BASE + " <= ?", now.minusYears(1).plusDays(30)), now);
    }

    /** 그 회원 한 명에게만 안내 (조건은 매일 작업과 같음) — 로컬 실행 검수용 {@link QaTools} */
    int sendNoticeTo(long userId, LocalDateTime now) {
        return sendNotices(jdbc.queryForList("SELECT user_id, email, name, " + BASE + " AS base FROM users"
            + " WHERE user_id = ? AND status = 'ACTIVE' AND dormant_notice_sent_at IS NULL AND " + BASE + " <= ?", userId, now.minusYears(1).plusDays(30)), now);
    }

    private int sendNotices(List<Map<String, Object>> due, LocalDateTime now) {
        int sent = 0;
        for (Map<String, Object> member : due) {
            long userId = ((Number) member.get("user_id")).longValue();
            String email = (String) member.get("email");
            LocalDateTime dormantAt = ((LocalDateTime) member.get("base")).plusYears(1);
            if (dormantAt.isBefore(now.plusDays(30))) {
                dormantAt = now.plusDays(30); // 안내가 늦었으면 보낸 지 30일 뒤에
            }
            try {
                mailer.sendDormantNotice(email, (String) member.get("name"), dormantAt.toLocalDate(), webBaseUrl + LOGIN_PATH);
            } catch (RuntimeException e) {
                log.error("휴면 안내 메일 실패 — 다음 작업 때 다시 보냄: {}", EmailMasker.mask(email), ErrorSummary.safe(e));
                continue;
            }
            // 보내는 사이 로그인했으면(기준 시각이 바뀜) 남기지 않는다 — 1년을 새로 센다 (PO #7 2차 1번)
            sent += jdbc.update("UPDATE users SET dormant_notice_sent_at = ? WHERE user_id = ? AND status = 'ACTIVE' AND dormant_notice_sent_at IS NULL AND "
                + BASE + " = ?", now, userId, member.get("base"));
        }
        return sent;
    }

    /** 휴면으로 바꿀 회원 (1년 지나고 안내 30일 지남). 바꿀 때 {@link #toDormant}가 조건을 다시 본다 */
    public List<Long> dueForDormancy(LocalDateTime now) {
        return jdbc.queryForList("SELECT user_id FROM users WHERE status = 'ACTIVE' AND " + BASE + " <= ? AND dormant_notice_sent_at <= ?",
            Long.class, now.minusYears(1), now.minusDays(30));
    }

    /**
     * 휴면으로 바꾼다. 회원 행을 잠그고 조건(ACTIVE·1년·안내 30일)을 다시 본 뒤에만 — 그 사이 로그인했으면 false (PO #7 2번).
     * 로그인도 같은 행을 잠그고 기록하므로({@link #recordLogin}) 둘이 겹치면 한쪽이 기다린다.
     */
    public boolean toDormant(long userId, LocalDateTime now) {
        Boolean moved = transaction.execute(status -> {
            List<Long> locked = jdbc.queryForList("SELECT user_id FROM users WHERE user_id = ? AND status = 'ACTIVE' AND " + BASE
                + " <= ? AND dormant_notice_sent_at <= ? FOR UPDATE", Long.class, userId, now.minusYears(1), now.minusDays(30));
            if (locked.isEmpty()) {
                return false;
            }
            jdbc.update("INSERT INTO dormant_profiles (user_id, email, name, google_email, moved_at) SELECT u.user_id, u.email, u.name, i.email_at_link, ?"
                + " FROM users u LEFT JOIN user_identities i ON i.user_id = u.user_id AND i.provider = 'GOOGLE' WHERE u.user_id = ?", now, userId);
            jdbc.update("UPDATE user_identities SET email_at_link = NULL WHERE user_id = ? AND provider = 'GOOGLE'", userId);
            jdbc.update("UPDATE users SET email = NULL, name = NULL, status = 'DORMANT', dormant_at = ?, updated_at = ? WHERE user_id = ?", now, now, userId);
            jdbc.update("DELETE FROM auth_tokens WHERE user_id = ?", userId); // 남은 메일 링크 무효 = 삭제 (#353)
            // 행을 잡고 있는 동안 기기 로그아웃 — 끝난 뒤에 하면 그 사이 복원 로그인한 새 세션까지 끊는다 (PO #7 2차 3번)
            deviceSessions.endAll(userId);
            return true;
        });
        if (!Boolean.TRUE.equals(moved)) {
            return false;
        }
        audit.system(userId, AuditEvent.DORMANT, Map.of());
        return true;
    }

    /** 삭제할 휴면 회원 (휴면 4년 지남). 지울 때 {@link #deleteDormant}가 조건을 다시 본다 */
    public List<Long> dueForDeletion(LocalDateTime now) {
        return jdbc.queryForList("SELECT user_id FROM users WHERE status = 'DORMANT' AND dormant_at <= ?", Long.class, now.minusYears(4));
    }

    /**
     * 휴면 4년 지난 회원을 모두 지운다. 회원 행을 잠그고 아직 DORMANT·4년인지 다시 본 뒤, 같은 트랜잭션에서 탈퇴와 같은 순서로 삭제 —
     * 그 사이 로그인해 복원됐으면 false (PO #7 3번). 감사 기록은 지우기로 정한 뒤에 남긴다.
     */
    public boolean deleteDormant(long userId, LocalDateTime now) {
        Boolean deleted = transaction.execute(status -> {
            List<Long> locked = jdbc.queryForList("SELECT user_id FROM users WHERE user_id = ? AND status = 'DORMANT' AND dormant_at <= ? FOR UPDATE",
                Long.class, userId, now.minusYears(4));
            if (locked.isEmpty()) {
                return false;
            }
            deletion.deleteRows(userId); // 같은 트랜잭션에 들어간다 (TransactionTemplate 기본 REQUIRED)
            deviceSessions.endAll(userId);
            return true;
        });
        if (!Boolean.TRUE.equals(deleted)) {
            return false;
        }
        audit.system(userId, AuditEvent.ACCOUNT_DELETED, DORMANT_EXPIRED);
        return true;
    }

    /**
     * 로그인 성공(비밀번호·연결된 구글 = 재인증)을 기록한다 — 세션을 만들기 <b>전에</b> 부른다. 정지 확인은 부르는 쪽이 먼저 한다 (정지 중이면 복원하지 않음).
     * 회원 행을 잠그고: 휴면이면 이메일·이름·구글 이메일을 돌려놓고, 마지막 로그인 시각을 남기고 휴면 안내 기록을 지운다 (휴면 전환과 겹쳐도 한쪽이 기다림).
     *
     * 비밀번호 확인과 이 기록 사이에 회원이 지워졌으면(휴면 4년 삭제) 아무것도 하지 않고 {@code exists=false} — 부르는 쪽은 세션을 만들지 말고 로그인 실패로 (PO #7 2차 2번).
     */
    public LoginRecord recordLogin(long userId, HttpServletRequest http) {
        return recordLogin(userId, http, () -> true, () -> { });
    }

    /**
     * 위와 같고, 회원 행을 잠근 채 두 가지를 더 한다 (#333). 비밀번호 변경·재설정·이메일 변경·탈퇴도 같은 행을 잠그고 기기를 로그아웃하므로,
     * 그쪽이 먼저면 {@code stillValid}가 알아채고, 이쪽이 먼저면 {@code startSession}이 저장한 세션을 그쪽이 찾아 끝낸다.
     *
     * @param stillValid   잠근 뒤 다시 본 로그인 조건. false면 아무것도 하지 않고 {@code exists=false}
     * @param startSession 기록한 뒤 세션을 만들어 저장하는 일
     */
    public LoginRecord recordLogin(long userId, HttpServletRequest http, BooleanSupplier stillValid, Runnable startSession) {
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        LoginRecord record = transaction.execute(status -> {
            if (jdbc.queryForList("SELECT user_id FROM users WHERE user_id = ? FOR UPDATE", Long.class, userId).isEmpty() || !stillValid.getAsBoolean()) {
                return LoginRecord.GONE;
            }
            MemberEmails.Contact profile = jdbc.query("SELECT email, name FROM dormant_profiles WHERE user_id = ?",
                rs -> rs.next() ? new MemberEmails.Contact(rs.getString("email"), rs.getString("name")) : null, userId);
            if (profile != null) {
                // 분리 보관한 값이 있을 때만 — 예전 코드가 휴면으로 바꾼 회원은 구글 이메일이 제자리에 남아 있다 (#333)
                jdbc.update("UPDATE user_identities i JOIN dormant_profiles d ON d.user_id = i.user_id SET i.email_at_link = d.google_email"
                    + " WHERE i.user_id = ? AND i.provider = 'GOOGLE' AND d.google_email IS NOT NULL", userId);
                jdbc.update("DELETE FROM dormant_profiles WHERE user_id = ?", userId);
                jdbc.update("UPDATE users SET email = ?, name = ?, status = 'ACTIVE', dormant_at = NULL, updated_at = ? WHERE user_id = ?",
                    profile.email(), profile.name(), now, userId);
            }
            jdbc.update("UPDATE users SET last_login_at = ?, dormant_notice_sent_at = NULL WHERE user_id = ?", now, userId);
            startSession.run();
            return new LoginRecord(true, profile);
        });
        if (record.restoredProfile() != null) {
            audit.user(userId, AuditEvent.DORMANT_RESTORED, http, Map.of());
            try {
                mailer.sendDormantRestored(record.restoredProfile().email(), record.restoredProfile().name());
            } catch (RuntimeException e) {
                log.error("휴면 복원 알림 메일 실패: {}", EmailMasker.mask(record.restoredProfile().email()), ErrorSummary.safe(e));
            }
        }
        return record;
    }

    /**
     * 로그인 기록 결과.
     *
     * @param exists          회원이 아직 있고 로그인 조건도 그대로임 (false면 세션을 만들지 않는다)
     * @param restoredProfile 이번에 휴면에서 돌려놓은 이메일·이름 (복원 안 했으면 null)
     */
    public record LoginRecord(boolean exists, MemberEmails.Contact restoredProfile) {

        static final LoginRecord GONE = new LoginRecord(false, null);

        public boolean restored() {
            return restoredProfile != null;
        }
    }
}
