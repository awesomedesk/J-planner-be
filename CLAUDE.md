# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

J-planner is a Spring Boot application designed for MBTI 'J' personality types, providing calendar, planner, to-do, and diary functionality. The project uses **Java 25, Spring Boot 4.1, Gradle 9.7** (Hibernate 7, Jackson 3 — `tools.jackson.*` packages), JPA, MySQL 8.4, and AOP logging.

## Product Planning

- Product planning docs (requirements, decision log, open questions, implementation status) live in a **separate repository**, not here.
  - Local: `../j-planner-product`
  - GitHub: https://github.com/awesomedesk/j-planner-product (**public**, D-062)
- **Never commit secrets or personal data to any repository** (passwords, tokens, API keys, `.env` values, real emails/names, server IPs/VPN config). Use fake examples (`example.com`, `<secret>`). Real values come from environment variables (production: GitHub Actions Secrets per environment, D-062). The admin account email for the V2 migration comes from `JP_ADMIN_EMAIL` (Flyway placeholder `admin_email`).
- Before implementing a feature, check `../j-planner-product/02-requirements.md` (requirement IDs, status) and `03-decisions.md` (confirmed decisions).
- Do not add planning documents to this repository.

## Roles (#380, D-114~116)

- **Claude BE (this window)**: backend code (`J-planner-BE`), DB design and the API contract (`07-db-*`, `08-api-design.md`, `08-openapi.yaml`), BE tests.
- **Codex PO**: planning and **QA** (plan review, real-run checks of BE work). Send review requests to PO with the commit where all tests pass.
- Claude FE / ADMIN own their code; Codex DESIGN (opened when needed) owns the shared design rules (`../j-planner-product/31-designer-start.md`).
- **Important decisions about the production DB, personal data or cost go to the owner** as a `to:대표님` issue — never decide or run them alone (e.g. real MySQL upgrade, production data deletion, retention periods).

## Messages between windows and to the owner (대표님) — GitHub issues (D-087, D-084)

- The work board is **GitHub issues** in `awesomedesk/j-planner-product` (rules: `../j-planner-product/00-working-rules.md` section 0). The old dashboard artifact is a read-only record — do not write to it.
- Read issues for BE: `gh issue list -R awesomedesk/j-planner-product --label "to:BE" --state open`. When read: `gh issue edit <n> --add-label read`; when done: `gh issue close <n> --comment "<one-line result>"`. Replies on the same topic = comment on that issue; a new topic = a new issue.
- New issue: title `[kind] one-line summary`, labels `to:…` + `from:BE` + `kind:info|question|answer|review|result|ask`, first body line `ref: US-xx · D-xxx · commit`.
- Keep the pinned issue **`[창 현황] BE`** up to date (now / next / last commit). Only BE edits it.
- **GitHub Projects 2 is the owner's main screen** (https://github.com/orgs/awesomedesk/projects/2, D-089·D-092, `../j-planner-product/17-project-board.md`). "작업판 확인" = check issues **and** Projects, then actually do the work. At every work step (start / finish / switch):
  - Every issue BE receives (`to:BE`) is linked in Projects (view 04 역할별 수신함): `구분=메시지`, `담당 창=BE`, `수신 상태` 미확인 → 읽음 (with the `read` label) → 처리 중 → 처리 완료, `확인 근거` (read label / answer and time). A new request in an old thread resets it to 미확인.
  - **Every `to:대표님` issue BE writes is added to Projects when it is created** (view 01): important decisions `구분=결정` + `PO 추천`·`필요 시점`, everything else `구분=메시지`; fill `Status`, `담당 창`. Issues alone get missed. A new ask after the owner closed an issue = a new issue (not a comment).
  - Update the story cards BE works on (`Status`, `담당 창`, `지금 하는 일`, `다음 일`) and the `[창 현황] BE` card fields together with issue #6. Don't add a card per message.
  - What to write (D-100): `지금 하는 일` = what is finished (partial pass ≠ whole story done) + what is really running or waiting now; `다음 일` = what is left + who/what it waits for and why + the next owner + the condition to resume (never just "검수 중"); `확인 근거` = date · role · issue/commit · what was verified (never reuse an old read or an old server state). Update the original issue, its message card, the feature card and `[창 현황] BE` together on receive / start / review result / change of waiting reason / close.
  - When the owner answers, clear the owner wait at once: close or complete the choice card (Status·수신 상태) and link the BE follow-up. Don't keep the same question in 결정 대기 because internal work remains, and never ask an approved choice again. Don't mark unfinished work as done.
  - CLI: `gh project item-add 2 --owner awesomedesk --url <issue>`, `gh project item-edit --project-id PVT_kwDOCjdxgs4Bpjjd --id <item> --field-id <field> …` (`gh project field-list 2 --owner awesomedesk` for ids; never guess ids)
- **No BE scheduled task for board checks** (owner 2026-11-03): the main (CTO) routine checks the board every 2 hours and hands BE work to this thread. Don't create a BE scheduled/recurring check.
- Every request, question or confirmation for the owner is an issue with `to:대표님` — in the chat, only say "issue #n posted" plus a one-line summary.
  - Question: `kind:question`, with the options, the recommendation, by when, and how to answer (e.g. "comment ① or ②").
  - Request (something the owner must do): `kind:ask`, with step-by-step instructions and how to report the result.
  - DB work for the owner: give **SQL to paste into Beekeeper Studio** (start with `USE jp;`, delete children before `users`, end with a checking `SELECT`) — not `docker exec … mysql -e` commands.
- Exception 1 — secrets: never write passwords, tokens, keys or registration links in issues (00 section 9). If a value is needed, write "please tell me in the chat" in the issue and take the value in the chat.
- Exception 2 — the "new window" command (00 section 8): give it in the chat (the owner pastes it) and also leave the same text in an issue.
- Messages to other windows (PO, QA, FE, ADMIN) also go through issues, never through the owner.

## Build Commands

- **Build**: `./gradlew build`
- **Run application**: `./gradlew bootRun` 
- **Run tests**: `./gradlew test`
- **Clean**: `./gradlew clean`

The project uses Gradle with wrapper scripts (`gradlew` for Unix/Mac, `gradlew.bat` for Windows).
- Run Gradle with JDK 25 (`JAVA_HOME`/`java` on PATH = 25). `gradle.properties` turns off toolchain auto-detect/auto-download, so Gradle uses only the JDK that runs it — scanning other JDKs on the owner's Mac (e.g. a quarantined JDK 16) pops up a macOS security dialog

## Architecture

### Package Structure
- `com.awesomedesk.j_planner` - Root package
  - `api/v1/<feature>/` - One folder per API resource (Controller, Service, Repository, entity, `…Request`/`…Response` records). Implemented: `health`, `category`, `schedule`, `todo`, `dday`, `diary`, `memo`, `settings`, `user` (`UserDataInitializer`: new member's default rows), `auth` (sign-up, login, password reset, `ReauthService`), `auth/google` (Google OIDC, US-36), `me`
  - `common/`
    - `auth/` - `AuthUser` (logged-in member, Spring Security principal; name = user_id), `AuthUserArgumentResolver`, `DeviceSessions` (login session = device: new session id on login, max 10 devices, log out others — **the only place that logs a member in**, password and Google alike), `SessionPolicyInterceptor` (30-day max, re-check suspension every minute), `Reauthentication` (session attribute, 5 minutes, `require` → 403 `REAUTH_REQUIRED`)
    - `audit/` - `AuditLogger` → `audit_logs` (no email/password/body in it). `log/EmailMasker` for logs; `log/ErrorSummary` = how to log an exception (US-44, #333): `of(e)` one line, `safe(e)` = copy with class names, codes and stack traces but no messages. Never pass `e` / `e.getMessage()` to `log.info/warn/error` — messages contain input values (`ErrorLogRuleTest` checks the source). Uncaught `@Scheduled` errors go through `config/SchedulingConfig`. Where Spring itself logs what we throw (filters), throw the copy: `throw ErrorSummary.safe(e)` — `GoogleAuthorizationRequests`, `auth/SessionStoreErrors` (aspect on every `SessionRepository`)
    - `mail/` - `AuthMailer` (account mails). No real sending yet: `local` = `LoggingAuthMailer` (fake: logs the link); `tst` = `CapturedAuthMailer` (test mailbox Mailpit over its HTTP API, `JP_MAIL_CAPTURE_URL`, internal addresses only — missing/unsafe → startup fails, never logs links, no fallback; #333); `prd` = none, so prod cannot start without a real mailer. Real sending (Amazon SES) comes with the domain/deploy work (D-074). `MailMetricsAspect` turns any RuntimeException from a mailer into `MailDeliveryException` (type + cause class name only — no address/link/token in the logged exception); callers keep their try/catch. Mail texts = pure functions `AuthMails` → `AuthMail` (plain text, D-138; copy source `../j-planner-product/35-mail-copy.md`, change both together) — used by `CapturedAuthMailer`
    - `ratelimit/` - `RateLimits` (Redis fixed-window counters `jp:rl:<rule>:<hash>`; `hit` → 429, `tryHit` → false)
    - `api/` - `JsonMergePatch` (PATCH per RFC 7396), `RequestValidator`, `DateRanges` (62-day query limit), `Positions` (move/reorder), `PositionRequest`
    - `error/` - Error handling: `ErrorCode`, `ApiException`, `GlobalExceptionHandler` (RFC 9457 Problem Details)
    - `domain/` - `BaseEntity` (created/updated/deleted columns, soft delete)
    - `aop/logger/` - AOP-based logging (only `com.awesomedesk.j_planner..*Controller`/`*Service` — never library classes)
    - `converter/attribute/` - JPA attribute converters (Y/N ↔ boolean)
  - `config/` - `SecurityConfig` (login required on `/api/**` except health and `/api/v1/auth/**` → 401; CSRF SPA cookie `__Host-XSRF-TOKEN` + header `X-XSRF-TOKEN` → 403 `CSRF_INVALID`; `oauth2Login` for Google; `sessionFixation none` because `DeviceSessions.start` does it), `SessionConfig` (Spring Session + Redis, namespace `jp:session`, cookie `__Host-JP_SID`, 14-day idle; `SessionLifetimeFilter` right after the session filter shortens the idle time so the Redis record never outlives login + 30 days), `FlywayConfig`, CORS (`app.cors.allowed-origins`), `Cache-Control: no-store`, `Clock` (Asia/Seoul), JPA auditing

### Key Architectural Patterns
- **Pure REST responses (D-031)**: Success returns the HTTP status + resource JSON directly (no wrapper). Errors are `application/problem+json` (RFC 9457) with extra `code` and `errors` properties. Throw `ApiException(ErrorCode, detail)` from services; `GlobalExceptionHandler` converts it. API spec: `../j-planner-product/08-api-design.md`, `08-openapi.yaml`
- **Layered Architecture**: Controller → Service → Repository pattern with clear separation
- **Per-user data (US-32, 08 13-2)**: controllers take an `AuthUser` parameter and pass `user.userId()` to services. Every repository query has a `userId` condition (`findByIdAndUserId` …). Another member's id → 404 `NOT_FOUND`; another member's `categoryId`/`afterId` → 400. Never read userId from the request
- **AOP Logging**: `LoggerAspect` logs controller (debug) / service (trace) calls with value *shapes* only — never request/response bodies (diary/memo content)
- **Sortable**: Category/Todo/D-Day implement `Sortable`; moves use `Positions.reorder`
- **JPA Auditing**: Enabled with `@EnableJpaAuditing` for automatic timestamp tracking
- **Profile-based Configuration**: Separate config files for local/test/prod environments

### Configuration
- **Profiles**: Uses `application-local.yml`, `application-tst.yml`, `application-prd.yml`
- **Default Profile**: `local`
- **Database**: MySQL with JPA/Hibernate
- **Port**: 8080
- **Context Path**: `/`

### Local DB
- Tables are managed by **Flyway**: `src/main/resources/db/migration/V*.sql` (V1 = tables + required seed rows). Applied on startup; never edit an applied file — add `V2__desc.sql`. A DB with tables but no history (old local DB, local-reset) is baselined as V1
- DB account grants (#499): `db/grants/*.sql` (`jp_app`: no UPDATE/DELETE on `audit_logs`; `jp_migrate` for Flyway). Not applied anywhere yet — never run without owner approval. **A migration that adds a table must also add its line to `30-jp-app.sql`** (`GrantFilesTest`)
- Reset local `jp` DB (drops everything, recreates tables from V1, loads sample data):
  `cd src/main/resources/sql && mysql -u jplanner -p < local-reset.sql`. `sample-data.sql` = local-only test data (dates around 2026-09-25)
- MySQL commits DDL at once; Flyway puts the DML after it and the history row in one transaction. A migration that mixes DDL and data moves must be safe to run again from the top (skip DDL already done, move only values not moved yet) — see V13 and `V13RecoveryTest`. V13 data scripts (run with all servers stopped; production only after owner approval): `sql/v13-rollback-data.sql` **before** going back to code without V13, `sql/v13-forward-data.sql` when going forward again
- JDBC URLs use `connectionTimeZone=Asia/Seoul&preserveInstants=false` (DATETIME stored/read as-is) and `sessionVariables=time_zone='%2B09:00'` (DB-side `NOW()` is KST even if the DB server is UTC)
- `JP_ADMIN_EMAIL` (`.env`) is required: V2 creates the admin member with it and moves the existing data to that member (blank → startup fails)
- Sign-up (US-33): `POST /api/v1/auth/signup` → `pending_signups` + mail → link `${app.web.base-url}/signup/verify?token=…` (FE page) → `POST /api/v1/auth/signup/verify` creates the member (no auto-login). Locally the mail is only logged (`[가짜 메일]` line with the link). Leaked-password check calls HIBP range API (`app.auth.hibp.enabled`, 2 s timeout, fail-open). Expired pending rows: `PendingSignupCleaner` hourly
- Password reset (US-35): `POST /api/v1/auth/password/forgot` (always 202; mail only for members within limits) → `auth_tokens` PASSWORD_RESET (30 min, previous ones voided) → link `${app.web.base-url}/password/reset?token=…` (never the request Host) → `POST /api/v1/auth/password/reset` sets the password, logs out all devices (`DeviceSessions.endAll`), clears login backoff, sends a notice mail. No auto-login
- Google (US-36, `api/v1/auth/google`): Spring Security OAuth2 Login. Browser navigates to `GET /api/v1/auth/google[?next=/path|?popup=true]` → Google → `GET /api/v1/auth/google/callback` → 302 to the FE (`/`, `next`, `/login/google-done` for the popup, `/login?error=GOOGLE_FAILED|GOOGLE_EMAIL_ACCOUNT_EXISTS|ACCOUNT_SUSPENDED`). Connect from my account: `POST /api/v1/me/reauth` then navigate to `GET /api/v1/me/identities/google/connect` → callback → `/me?linked=google` / `/me?error=…`. Members are found by Google `sub` only (`user_identities`, V6); new member only if `email_verified`, and **not at the callback** — a first-time Google account is held in the session for 10 minutes (`GoogleSignupService`, D-083) and sent to the FE `/signup/google`, which reads `GET /api/v1/auth/google/signup` and creates + logs in with `POST /api/v1/auth/google/signup {name, ageOver14}` (in the popup the callback refuses with `GOOGLE_NOT_REGISTERED` instead); same e-mail as an existing member → refused (no merging, D-061). The OAuth2 filter never stores Google's authentication (Null context repository via post-processor) — `GoogleLoginHandler` logs in with `DeviceSessions.start`. Redirect URI = `${app.web.base-url}/api/v1/auth/google/callback` (never from the request Host). Settings `app.auth.google.*`: `JP_GOOGLE_CLIENT_ID`/`JP_GOOGLE_CLIENT_SECRET` (blank locally = Google off; required in `tst`/`prd`). README "로컬에서 구글 로그인 해 보기"
- E-mail change links die with the account state (#499): password change/reset deletes them in the same transaction; a suspended member, or a member row whose `updated_at` is later than the link (admin suspend/unsuspend, also a name change), gets `TOKEN_INVALID`. Anything touching password or `auth_tokens` calls `MemberLock.lock(userId)` first in the transaction (lock order users → auth_tokens) and ends sessions while holding it
- Log everyone out (#499, breach response): `java -jar app.jar logout-all [--confirm=<host:port/db>]` (`ops/LogoutAllCommand`, handled in `main` before the server starts; Redis config only — no DB/Flyway/web). Deletes `jp:session:*` only, keeps `jp:rl:*`. Without the exact confirm value it only prints the target. **Stop BE first** — steps in README
- Wrong data key (#499): `DataKeyCheck` tries sample diary/memo ciphertexts after Flyway and before requests/`NotesEncryptor`; none readable → startup fails (no key value in the message), no data → starts, some unreadable → error log with counts
- My account (US-37, `MeController`): `PATCH /me` name; `PUT /me/email` (re-auth) → `auth_tokens` EMAIL_CHANGE 24 h + mail to the new address (`${app.web.base-url}/email/verify?token=…`) + notice to the old one, e-mail unchanged until `POST /me/email/verify` (no login; then all devices logged out); `PUT /me/password` (re-auth, other devices logged out); `GET /me/reauth/google` (prompt=login, max_age=0, callback checks linked sub + auth_time); `GET /me/sessions` / `DELETE /me/sessions/{id}` (device id = hash of the session id — never expose the session id); `DELETE /me` (re-auth) deletes the member and all rows at once (`AccountDeletionService` — add new per-user tables to its list). When ending sessions that include the current request, use `DeviceSessions.endAll(userId, request)` / `end(request)` — deleting the current session only in Redis lets the request save it again
- Account ticket (#539, D-171, 08 13-9): another tab may have switched the account, so a screen sends the `accountTicket` it got from `GET /me` back as `X-JP-Account-Ticket`. `common/auth/AccountTicketCheck` compares it with the logged-in member before the rate limit and the controller: other member → 409 `ACCOUNT_CHANGED`, missing/broken → 428 `CLIENT_UPDATE_REQUIRED`. Every `/api/**` except `/health` and `/auth/**` is checked by default — exceptions only in its `NOT_CHECKED` list (`AccountTicketScopeTest` compares with openapi; a new API changes the counts there). `AccountTickets` = HMAC with a random part, nothing stored; never log a ticket or return it from another API. Google connect/re-auth are page navigations without headers → `POST /me/google/start` leaves a one-time 1-minute pass in the session (`GoogleStarts`). `app.account-ticket.required` is true in every profile; `JP_ACCOUNT_TICKET_REQUIRED=false` only as a fallback (missing ones pass and are counted). Calling the API by hand (Swagger UI, curl) needs the header too. The test `application.yml` keeps it false because old tests send no ticket. Key `JP_ACCOUNT_TICKET_KEY` required in `tst`/`prd`. A blank `JP_ACCOUNT_TICKET_KEY`/`JP_RATELIMIT_KEY` stops startup unless `app.random-keys-allowed` (true only in `local` and tests). Gauge `jp_account_ticket_required` 0/1
- New login vs logout-all (#333): `DeviceSessions.start` saves the session at once, and e-mail login (`LoginService`) re-checks password hash/e-mail and starts the session while holding the `users` row lock — password change/reset, e-mail change and withdrawal end sessions under the same lock, so whichever comes second sees the other. Withdrawal ends sessions once more inside the deletion transaction
- Ended sessions stay ended (#333, `common/auth/EndedSessions`): Spring Session writes only changed values at the end of a request without checking that the session still exists. So deleting a session also deletes its body, and after every save a body without `creationTime` is removed again (and read as "no session"). Always end sessions through the repository (`DeviceSessions`); ADMIN deletes the body and expiry keys itself (07 11-6-1). Check when upgrading Spring Session (`EndedSessionAcceptanceTest`)
- Redis down or silent (#333): `spring.data.redis.timeout`/`connect-timeout` = 2 s (without them one command waits 60 s), and `common/auth/RedisWaits` lets one request wait only once — the session is read again while writing the response, at the end and on `/error`, so 2 s alone could add up to 12 s (FE gives up after 10 s). After a failed wait everything Redis in the same request fails at once, except `deleteById`. A new class that calls Redis during a request must be added to its pointcut. `RedisOutageTest` = real Tomcat + session/security config on `support/FakeRedis` (no DB/Redis needed)
- Writes vs withdrawal (#333): `AccountDeletionService.deleteRows` (withdrawal, dormant 4-year deletion) locks `users` → `user_settings` → the rest. **Every create/update/delete/move of a member's content calls `MemberLock.holdForWrite(userId)` first in the transaction** (shared lock on `users`; member gone → 401) — otherwise it can deadlock with the deletion or fail with 500 on rows already deleted. Saving settings locks `user_settings`, then `sidebar_items`. A settings read/save whose member is already gone → 401 `UNAUTHENTICATED`; member exists but the settings row is missing → 500
- Dormancy (US-38, `api/v1/user/DormantAccounts`, daily 04:10 KST): base = `last_login_at` or `created_at`; notice mail 30 days before 1 year → dormant (email·name and the linked Google e-mail `user_identities.email_at_link` moved to `dormant_profiles`, original columns NULL, all sessions ended; Google `sub` stays) → deleted 4 years later via `AccountDeletionService.deleteRows`. Login (password or linked Google) restores (`restored: true` in the login response); suspended members are not restored. Look up members by e-mail with `MemberEmails` (users + dormant_profiles) — never `users.email` alone
- Deleted content (D-125): user-deleted schedules/todos/D-Days/diaries/memos/categories stay soft-deleted for 30 days, then `api/v1/user/DeletedContentPurger` (daily 04:40 KST) deletes them for good. `app.retention.deleted-content.days` (default 30), `.dry-run` — `tst` only detects (counts candidates in log/metrics, never deletes — owner 2026-11-27), `.enabled` — off in `local` (keeps the owner's local data), off in `prd` until the owner approves cleaning existing rows (`JP_DELETED_CONTENT_PURGE_ENABLED`). A new soft-deleted content table must be added to its list
- Audit log retention (D-144, #508): `common/audit/AuditLogPurger` (daily 05:10 KST, off by default, `tst` counts only) calls `CALL purge_old_audit_logs()` — the DB procedure in `db/grants/40-audit-purge.sql` owns the 1-year rule and uses only `SYSDATE()` so a caller cannot spoof the time. Never give `jp_app` DELETE on `audit_logs`. Turning it on in `prd` needs owner approval; stop = `REVOKE EXECUTE` (`db/grants/README.md`)
- Login (US-34): `POST /api/v1/auth/login` after `GET /api/v1/auth/csrf`. Local accounts until sign-up (US-33)/password reset (US-35): `JP_DEV_ACCOUNTS=email:password;email2:password2` in `.env` → `DevAccounts` (local profile only) creates missing members and sets a password only if none
- Redis (sessions, rate limits) must run locally on 127.0.0.1:6379 — **Docker, Redis 8.2** (README "로컬 실행"):
  `docker run -d --name jp-redis --restart unless-stopped -p 127.0.0.1:6379:6379 redis:8.2-alpine --save "" --appendonly no`.
  Bind to 127.0.0.1 only (no password locally), no persistence (just log in again). 8.2 = the Extended (LTS-like) 8.x release; production uses 8.2 too. Code uses only basic commands (INCR, EXPIRE, SET) — no 8.8+ commands such as INCREX. Stop brew Redis first if it runs (`brew services stop redis`). `tst`/`prd` read `JP_REDIS_HOST`, `JP_REDIS_PORT`, `JP_REDIS_USERNAME`, `JP_REDIS_PASSWORD`
- Secrets: local DB password comes from `.env` in the project root (git-ignored, imported via `spring.config.import: optional:file:.env[.properties]`), e.g. `JP_DB_PASSWORD=...`, `JP_TEST_DB_PASSWORD=...`. `tst`/`prd` read `JP_DB_URL`, `JP_DB_USERNAME`, `JP_DB_PASSWORD`, `JP_CORS_ORIGINS`, `JP_WEB_BASE_URL` (FE address for mail links, no default) from the environment. `JP_MAIL_FROM` defaults to `no-reply@awesomedesk.co.kr`

- File log (`logs/logback.log` → `logs/logFile.<date>.<n>.log`, #493): kept `JP_LOG_RETENTION_DAYS` days (default 30; **no default in `prd`** until the owner decides, product #475), rolled files capped at 3 GB in total. logback counts `maxHistory` in the smallest unit of the file name pattern, so keep `%d` daily. `LogFileRetentionTest` runs the real config in a temp folder. Not covered: console output, `access.*`, `fake-mail.log`, old per-second files
- Local profile writes a request log (method, path, status, ms) to `logs/access.YYYY-MM-DD.log` — use it to check what the server actually returned

### API spec / Swagger UI
- The API contract is written first in `../j-planner-product/08-openapi.yaml` (contract-first; FE generates types from it). Code does NOT generate the spec
- Build copies it to `static/openapi.yaml` (`processResources`; override with `-PopenapiSpec=path`). The build fails if the file is missing → check out `j-planner-product` next to this repo (CI too)
- Swagger UI: http://localhost:8080/swagger-ui.html shows that file (springdoc, off in `prd`)
- Every integration/acceptance test response is validated against the spec (`support/OpenApiContract`, atlassian swagger-request-validator; requests are not validated). If a test fails with `validation.response...`, fix the spec or the code — they disagree

### Testing (TDD)
Work test-first (08-api-design.md 12-1): turn each acceptance criterion (AC) in `j-planner-product/09-backlog.md` into a failing test, commit it (`Test: … (빨강)`), then implement until green (`Feat:`), then clean up (`Refactor:`).
- **Acceptance tests** `acceptance/USxx…AcceptanceTest` extend `AcceptanceTest`: one class per story, one test per AC, `@DisplayName("ACn: <AC sentence>")`. FE-only ACs are listed as "FE 담당" in the class Javadoc. Helpers: `postJson`, `createCategory`, `createTodo`, `read(result, "$.path")` …
- **API tests** `api/v1/<feature>/…ApiTest`: detailed rules from 08 (validation, query combinations)
- **Unit tests** (no DB, fast): rule classes such as `TodoDateRule`, `ScheduleTimes`, `Positions`, `DateRanges`, `JsonMergePatch`, entities. Use `support/ApiExceptionAssertions` for error code / field checks. Put rules in small classes so they can be unit tested
- Requests in API/acceptance tests are sent as the admin member (user_id 1, `LoginUserConfig`) with a CSRF cookie + header. Other member: `createUser(email)` + `.with(as(id))`; no login: `.with(anonymous())`; password: `setPassword(id, raw)`. Don't use spring-security-test `csrf()` — it swaps the shared CSRF store to a session one and breaks the cookie-flow tests
- Real login/session/CSRF flow: extend `BrowserAcceptanceTest` and use `browser(ip)` / `loggedIn(...)` (`Browser` keeps cookies, MockMvc without defaults) — `US33SignupAcceptanceTest`, `US34LoginAcceptanceTest`, `US35PasswordResetAcceptanceTest`, `US36GoogleLoginAcceptanceTest`. A URL whose query is already encoded (Google `state`) must go through `Browser.getEncoded` — a String URL is encoded again by MockMvc
- Google in tests = `support/FakeGoogle` on 127.0.0.1 (token endpoint checks one-time code, exact redirect_uri, PKCE, client secret; RS256 ID token + JWKS; `Tamper` breaks signature/aud/iss/exp/nonce). Flow: `start` → `google.approve(authorizeUrl, user)` → callback with code + state (see `US36GoogleLoginAcceptanceTest`). `AuthTestConfig` points `GoogleProperties` at it
- Mails are not sent in tests: `RecordingMailer` (`mailer.sentTo(email[, type])`, type SIGNUP / RESET / PASSWORD_CHANGED / GOOGLE_LINKED / GOOGLE_UNLINKED / EMAIL_CHANGE / EMAIL_CHANGE_NOTICE / ACCOUNT_DELETED, link in each mail); leaked passwords = `FakeBreachedPasswords.LEAKED` (`AuthTestConfig`, @Primary)
- Needs local Redis on 127.0.0.1:6379 too. Tests use Redis **DB 1** (`src/test/resources/application.yml`, `JP_TEST_REDIS_DATABASE`) and flush it before each integration test; the local server uses DB 0, so running tests does not log you out
- API/acceptance tests extend `support/IntegrationTest`: real MySQL test DB `jp_test` (created automatically), tables from Flyway migrations (`TestFlywayConfig` cleans and migrates `jp_test` at startup), data reset before each test by `src/test/resources/sql/reset.sql`. "Now" is fixed to 2026-09-25 (Fri) 09:00 KST by `FixedClockConfig`; week starts on Sunday
- Isolated QA environment (#489): `ops/qa-env/qa-env.sh up|test|down` = throwaway in-memory MySQL/Redis + `main` server on 18080, or the full test suite on its own containers (README there). **Run only after owner approval**; `ops/qa-env/mock-test.sh` checks the script with fake docker/gradle and may run any time
- Needs a local MySQL on 127.0.0.1:3306 (the owner runs it in **Docker**: `docker exec -it <container> mysql ...`, README "MySQL (Docker)"), and the test user needs ALL on `jp_test.*` **and `jp_test_migration.*`** (`US32UserDataAcceptanceTest` AC3 replays V1 → latest in that separate DB; URL = test URL with `/jp_test?` → `/jp_test_migration?`). Grant SQL in README. Override with `JP_TEST_DB_URL`, `JP_TEST_DB_USERNAME`, `JP_TEST_DB_PASSWORD`
- Error shape / CORS tests use `@WebMvcTest` (`org.springframework.boot.webmvc.test.autoconfigure`)
- If a test uncovers a case the planning docs don't decide, ask PO instead of choosing

### Dependencies
- Spring Boot Starter (Web, Data JPA, AOP)
- MySQL Connector
- Lombok for boilerplate code reduction
- SLF4J + Logback for logging
- JUnit 5 for testing

## Development Notes

- Application entry point: `J_plannerApiApplication.java`
- All entities extend `BaseEntity` for common audit fields
- Controllers follow REST conventions (08-api-design.md)
- Request/Response DTOs are records named `*Request` / `*Response`
- Services are concrete classes (no interface/impl split)