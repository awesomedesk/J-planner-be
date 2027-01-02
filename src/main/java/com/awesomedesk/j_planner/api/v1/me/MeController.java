package com.awesomedesk.j_planner.api.v1.me;

import com.awesomedesk.j_planner.api.v1.auth.EmailChangeService;
import com.awesomedesk.j_planner.api.v1.auth.EmailRequest;
import com.awesomedesk.j_planner.api.v1.auth.PasswordChangeService;
import com.awesomedesk.j_planner.api.v1.auth.ReauthService;
import com.awesomedesk.j_planner.api.v1.auth.TokenRequest;
import com.awesomedesk.j_planner.api.v1.auth.google.GoogleAccounts;
import com.awesomedesk.j_planner.api.v1.auth.google.GoogleStarts;
import com.awesomedesk.j_planner.common.audit.AuditEvent;
import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.AuthUser;
import com.awesomedesk.j_planner.common.auth.AccountTickets;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.error.ApiException;
import com.awesomedesk.j_planner.common.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 내 계정 API (로그인 필요). 명세: 08-api-design.md 13-4.
 * US-34: 내 정보, 다른 기기 모두 로그아웃. US-36: 재인증(비밀번호), 연결된 구글 목록·연결 시작·해제.
 * US-37: 이름·이메일·비밀번호 변경, 구글 재인증, 로그인 기기 목록·원격 로그아웃, 탈퇴
 */
@RestController
@RequestMapping("/api/v1/me")
public class MeController {

    private final MeService meService;
    private final DeviceSessions deviceSessions;
    private final AuditLogger audit;
    private final ReauthService reauthService;
    private final GoogleAccounts googleAccounts;
    private final EmailChangeService emailChangeService;
    private final PasswordChangeService passwordChangeService;
    private final AccountDeletionService accountDeletionService;
    private final AccountTickets accountTickets;
    private final GoogleStarts googleStarts;
    private final String webBaseUrl;

    public MeController(MeService meService, DeviceSessions deviceSessions, AuditLogger audit, ReauthService reauthService,
                        GoogleAccounts googleAccounts, EmailChangeService emailChangeService, PasswordChangeService passwordChangeService,
                        AccountDeletionService accountDeletionService, AccountTickets accountTickets, GoogleStarts googleStarts,
                        @Value("${app.web.base-url}") String webBaseUrl) {
        this.meService = meService;
        this.deviceSessions = deviceSessions;
        this.audit = audit;
        this.reauthService = reauthService;
        this.googleAccounts = googleAccounts;
        this.emailChangeService = emailChangeService;
        this.passwordChangeService = passwordChangeService;
        this.accountDeletionService = accountDeletionService;
        this.accountTickets = accountTickets;
        this.googleStarts = googleStarts;
        this.webBaseUrl = webBaseUrl.endsWith("/") ? webBaseUrl.substring(0, webBaseUrl.length() - 1) : webBaseUrl;
    }

    /** 내 정보 + 확인표(이 화면을 연 회원, 08 13-9) */
    @GetMapping
    public MyAccountResponse get(AuthUser user) {
        return MyAccountResponse.of(meService.get(user.userId()), accountTickets.issue(user.userId()));
    }

    /** 이 화면을 연 회원이 지금 로그인한 회원인지만 답한다 — 확인은 AccountTicketCheck가 끝냈다 (다르면 409, 알 수 없으면 428) */
    @GetMapping("/account-check")
    public ResponseEntity<Void> checkAccount(AuthUser user) {
        return ResponseEntity.noContent().build();
    }

    /** 구글 연결·재인증으로 이동하기 직전: 확인표가 맞으면 이 로그인에서 1분 안에 한 번 시작할 수 있다 ({@link GoogleStarts}) */
    @PostMapping("/google/start")
    public ResponseEntity<Void> allowGoogleStart(AuthUser user, @RequestBody GoogleStartRequest request, HttpServletRequest http) {
        switch (request.purpose()) {
            case "CONNECT" -> googleStarts.allowConnect(http);
            case "REAUTH" -> googleStarts.allowReauth(http);
            case null, default -> throw ApiException.validation("purpose", "CONNECT 또는 REAUTH로 보내 주세요.");
        }
        return ResponseEntity.noContent().build();
    }

    /** 이 기기 빼고 모두 로그아웃 (US-34 AC2 '모든 기기'. 이어서 POST /auth/logout 하면 전부) */
    @DeleteMapping("/sessions")
    public ResponseEntity<Void> logoutOthers(AuthUser user, HttpServletRequest request) {
        String current = request.getSession(false) == null ? "" : request.getSession(false).getId();
        int ended = deviceSessions.endOthers(user.userId(), current);
        audit.user(user.userId(), AuditEvent.LOGOUT_OTHERS, request, Map.of("count", String.valueOf(ended)));
        return ResponseEntity.noContent().build();
    }

    /** 비밀번호로 재인증 → 이 기기에서 5분 동안 민감 작업 가능 (US-36 구글 연결·해제, US-37) */
    @PostMapping("/reauth")
    public ResponseEntity<Void> reauth(AuthUser user, @RequestBody PasswordRequest request, HttpServletRequest http) {
        reauthService.reauth(user.userId(), request.password(), http);
        return ResponseEntity.noContent().build();
    }

    /** 연결된 로그인 수단 (구글 0~1개) */
    @GetMapping("/identities")
    public List<IdentityResponse> identities(AuthUser user) {
        return googleAccounts.list(user.userId()).stream().map(IdentityResponse::from).toList();
    }

    /**
     * 구글 연결 시작. 보통은 Spring Security 필터가 구글로 302를 보내 여기까지 오지 않는다 (GoogleAuthorizationRequests).
     * 여기에 왔다 = 시작할 수 없음 → 시작 허용(POST /me/google/start)이 없음 → /me?error=GOOGLE_FAILED,
     * 409 IDENTITY_ALREADY_CONNECTED / 403 REAUTH_REQUIRED, 모두 아니면 구글 설정이 없음 → /me?error=GOOGLE_FAILED
     */
    @GetMapping("/identities/google/connect")
    public ResponseEntity<Void> connectGoogle(AuthUser user, HttpServletRequest http) {
        if (googleStarts.useConnect(http)) {
            googleAccounts.checkConnect(user.userId(), http);
        }
        return googleFailed();
    }

    /** 구글 연결 해제 → 204 + 알림 메일. 없으면 404, 마지막 로그인 수단이면 409 LAST_IDENTITY, 재인증 5분 지나면 403 */
    @DeleteMapping("/identities/google")
    public ResponseEntity<Void> disconnectGoogle(AuthUser user, HttpServletRequest http) {
        googleAccounts.disconnect(user.userId(), http);
        return ResponseEntity.noContent().build();
    }

    /** 이름 변경 (재인증 없이) */
    @PatchMapping
    public MeResponse update(AuthUser user, @RequestBody MeUpdateRequest request) {
        return meService.updateName(user.userId(), request.name());
    }

    /** 이메일 변경 요청 (재인증) → 202, 새 주소로 인증 링크 + 기존 주소 알림. 인증 전까지 이메일 그대로 */
    @PutMapping("/email")
    public ResponseEntity<Void> changeEmail(AuthUser user, @RequestBody EmailRequest request, HttpServletRequest http) {
        emailChangeService.request(user.userId(), request.email(), http);
        return ResponseEntity.accepted().build();
    }

    /** 새 이메일 인증 (로그인 없이, SecurityConfig) → 204, 이메일 바뀜 + 모든 기기 로그아웃 */
    @PostMapping("/email/verify")
    public ResponseEntity<Void> verifyEmail(@RequestBody TokenRequest request, HttpServletRequest http) {
        emailChangeService.verify(request, http);
        return ResponseEntity.noContent().build();
    }

    /** 비밀번호 변경·추가 (재인증) → 204, 다른 기기 로그아웃 + 알림 메일 */
    @PutMapping("/password")
    public ResponseEntity<Void> changePassword(AuthUser user, @RequestBody NewPasswordRequest request, HttpServletRequest http) {
        passwordChangeService.change(user.userId(), request.newPassword(), http);
        return ResponseEntity.noContent().build();
    }

    /**
     * 구글 재인증 시작. 보통은 Spring Security 필터가 구글로 302를 보내 여기까지 오지 않는다.
     * 여기에 왔다 = 시작 허용이 없음(/me?error=GOOGLE_FAILED), 구글이 연결돼 있지 않음(404) 또는 구글 설정이 없음(/me?error=GOOGLE_FAILED)
     */
    @GetMapping("/reauth/google")
    public ResponseEntity<Void> reauthGoogle(AuthUser user, HttpServletRequest http) {
        if (googleStarts.useReauth(http)) {
            googleAccounts.checkReauth(user.userId());
        }
        return googleFailed();
    }

    private ResponseEntity<Void> googleFailed() {
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(webBaseUrl + "/me?error=GOOGLE_FAILED")).build();
    }

    /** 로그인 기기 목록 (최근에 쓴 기기부터) */
    @GetMapping("/sessions")
    public List<DeviceSessionResponse> sessions(AuthUser user, HttpServletRequest http) {
        return deviceSessions.list(user.userId(), http).stream().map(DeviceSessionResponse::from).toList();
    }

    /** 그 기기 로그아웃. 내 기기가 아니거나 없으면 404 */
    @DeleteMapping("/sessions/{sessionId}")
    public ResponseEntity<Void> logoutDevice(AuthUser user, @PathVariable String sessionId, HttpServletRequest http) {
        if (!deviceSessions.endOne(user.userId(), sessionId, http)) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
        audit.user(user.userId(), AuditEvent.LOGOUT_OTHERS, http, Map.of("count", "1"));
        return ResponseEntity.noContent().build();
    }

    /** 탈퇴 (재인증) → 204, 모든 기기 로그아웃 + 데이터 즉시 삭제 */
    @DeleteMapping
    public ResponseEntity<Void> delete(AuthUser user, HttpServletRequest http) {
        accountDeletionService.delete(user.userId(), http);
        return ResponseEntity.noContent().build();
    }
}
