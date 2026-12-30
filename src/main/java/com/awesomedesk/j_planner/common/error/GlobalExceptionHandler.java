package com.awesomedesk.j_planner.common.error;

import com.awesomedesk.j_planner.common.log.ErrorSummary;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.jspecify.annotations.Nullable;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * 모든 오류를 Problem Details(RFC 9457, {@code application/problem+json})로 돌려준다 (D-031).
 *
 * <pre>
 * { "type": "about:blank", "title": "Conflict", "status": 409,
 *   "detail": "같은 이름의 카테고리가 이미 있습니다: 공부", "instance": "/api/v1/categories",
 *   "code": "CATEGORY_NAME_DUPLICATED", "errors": [] }
 * </pre>
 *
 * <ul>
 *   <li>{@link ApiException}: 서비스에서 던진 오류 → 그 {@link ErrorCode}</li>
 *   <li>Spring MVC 오류(필수 파라미터 없음, JSON 형식 오류, 405, 415, 404 등) → 부모 클래스가 만든 ProblemDetail에
 *       {@code code}·{@code errors}를 붙인다</li>
 *   <li>DB 제약 위반(동시 저장 등) → 409 {@code CONFLICT}</li>
 *   <li>그 외 모든 예외 → 500 {@code INTERNAL_ERROR} (내부 정보는 응답에 넣지 않는다. 로그에는 종류·코드·발생 위치만, 메시지는 없음 — US-44)</li>
 * </ul>
 * 규칙: j-planner-product/08-api-design.md 2-6절
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    static final String CODE = "code";
    static final String ERRORS = "errors";
    static final String LOGIN_METHODS = "loginMethods";

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ProblemDetail> handleApiException(ApiException ex, HttpServletRequest request) {
        ErrorCode code = ex.getErrorCode();
        if (code.getStatus().is5xxServerError()) {
            log.error("API error: {} {}", request.getMethod(), route(request), ErrorSummary.safe(ex));
        } else {
            log.debug("API error: {} - {}", code, ex.getMessage());
        }
        ProblemDetail problem = problem(code.getStatus(), code, ex.getMessage(), ex.getErrors(), request.getRequestURI());
        ResponseEntity.BodyBuilder response = ResponseEntity.status(code.getStatus());
        if (ex instanceof TooManyRequestsException tooMany) {
            response.header(HttpHeaders.RETRY_AFTER, String.valueOf(tooMany.getRetryAfterSeconds()));
        }
        if (ex instanceof EmailAlreadyRegisteredException registered) {
            problem.setProperty(LOGIN_METHODS, registered.getLoginMethods());
        }
        return response.body(problem);
    }

    @ExceptionHandler(jakarta.persistence.EntityNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleJpaEntityNotFound(
        jakarta.persistence.EntityNotFoundException ex, HttpServletRequest request) {
        log.debug("Entity not found: {}", ex.getMessage());
        ErrorCode code = ErrorCode.NOT_FOUND;
        ProblemDetail problem = problem(code.getStatus(), code, code.getDefaultDetail(), List.of(), request.getRequestURI());
        return ResponseEntity.status(code.getStatus()).body(problem);
    }

    /** DB 제약 위반(동시에 같은 이름·같은 날 일기 저장 등) → 409 CONFLICT. 오류 원문에는 입력값(이메일 등)이 있어 로그에도 요약만 (#333) */
    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class)
    public ResponseEntity<ProblemDetail> handleDataIntegrityViolation(
        org.springframework.dao.DataIntegrityViolationException ex, HttpServletRequest request) {
        log.warn("Data integrity violation: {} {} - {}", request.getMethod(), route(request), ErrorSummary.of(ex));
        ErrorCode code = ErrorCode.CONFLICT;
        ProblemDetail problem = problem(code.getStatus(), code, code.getDefaultDetail(), List.of(), request.getRequestURI());
        return ResponseEntity.status(code.getStatus()).body(problem);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(Exception ex, HttpServletRequest request) {
        log.error("Unhandled exception: {} {}", request.getMethod(), route(request), ErrorSummary.safe(ex));
        ErrorCode code = ErrorCode.INTERNAL_ERROR;
        ProblemDetail problem = problem(code.getStatus(), code, code.getDefaultDetail(), List.of(), request.getRequestURI());
        return ResponseEntity.status(code.getStatus()).body(problem);
    }

    /** {@code @Valid} 요청 본문 검증 실패 → 400 VALIDATION_FAILED + 필드별 errors */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
        MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<FieldErrorDetail> errors = new ArrayList<>();
        for (FieldError fe : ex.getBindingResult().getFieldErrors()) {
            errors.add(new FieldErrorDetail(fe.getField(), fe.getDefaultMessage()));
        }
        for (ObjectError oe : ex.getBindingResult().getGlobalErrors()) {
            errors.add(new FieldErrorDetail(oe.getObjectName(), oe.getDefaultMessage()));
        }
        ErrorCode code = ErrorCode.VALIDATION_FAILED;
        ProblemDetail problem = problem(status, code, code.getDefaultDetail(), errors, requestUri(request));
        return super.handleExceptionInternal(ex, problem, headers, status, request);
    }

    /** 본문을 읽다가 우리 예외(길이 모르는 본문 1MiB 초과 → 413, US-41)가 난 경우는 그 코드로. 나머지는 400 VALIDATION_FAILED */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
        HttpMessageNotReadableException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        for (Throwable t = ex.getCause(); t != null; t = t.getCause()) {
            if (t instanceof ApiException api) {
                ErrorCode code = api.getErrorCode();
                log.debug("API error while reading body: {}", code);
                return ResponseEntity.status(code.getStatus())
                    .body(problem(code.getStatus(), code, api.getMessage(), api.getErrors(), requestUri(request)));
            }
        }
        return super.handleHttpMessageNotReadable(ex, headers, status, request);
    }

    /**
     * 부모 클래스가 처리하는 Spring MVC 오류 전부가 거쳐 가는 곳.
     * 만들어진 ProblemDetail에 code·errors·instance를 채우고 detail을 한국어로 바꾼다.
     */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
        Exception ex, @Nullable Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response != null && response.getBody() instanceof ProblemDetail problem) {
            Map<String, Object> props = problem.getProperties();
            if (props == null || !props.containsKey(CODE)) {
                ErrorCode code = codeFor(ex, statusCode);
                if (statusCode.is5xxServerError()) {
                    log.error("MVC error: {}", request instanceof ServletWebRequest r ? r.getHttpMethod() + " " + route(r.getRequest()) : "-", ErrorSummary.safe(ex));
                } else {
                    // 본문을 읽다 난 오류(JSON 형식 등)의 메시지에는 본문 조각이 섞인다 — 일기·메모 내용이 로그에 남지 않게 뺀다 (US-44)
                    log.debug("MVC error: {} - {}", ex.getClass().getSimpleName(),
                        ex instanceof HttpMessageNotReadableException ? "(본문 내용 생략)" : ex.getMessage());
                }
                problem.setDetail(detailFor(ex, code));
                problem.setProperty(CODE, code.name());
                problem.setProperty(ERRORS, errorsFor(ex));
            }
            if (problem.getInstance() == null) {
                String uri = requestUri(request);
                if (uri != null) {
                    problem.setInstance(URI.create(uri));
                }
            }
        }
        return response;
    }

    // ------------------------------------------------------------------ helpers

    /** 로그에 적을 경로 — 실제 주소 대신 형식({@code /api/v1/diaries/{date}}). 경로의 값이 남지 않게 */
    private static String route(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern == null ? "(경로 형식 없음)" : pattern.toString();
    }

    private static ErrorCode codeFor(Exception ex, HttpStatusCode status) {
        if (ex instanceof MissingServletRequestParameterException || ex instanceof TypeMismatchException) {
            return ErrorCode.INVALID_QUERY;
        }
        if (status.value() == HttpStatus.NOT_FOUND.value()) {
            return ErrorCode.NOT_FOUND;
        }
        if (status.is5xxServerError()) {
            return ErrorCode.INTERNAL_ERROR;
        }
        if (status.value() == HttpStatus.BAD_REQUEST.value()) {
            return ErrorCode.VALIDATION_FAILED;
        }
        return ErrorCode.UNSUPPORTED_REQUEST;
    }

    private static String detailFor(Exception ex, ErrorCode code) {
        if (ex instanceof HttpMessageNotReadableException) {
            return "요청 본문(JSON)을 읽을 수 없습니다. 형식을 확인하세요.";
        }
        return code.getDefaultDetail();
    }

    private static List<FieldErrorDetail> errorsFor(Exception ex) {
        if (ex instanceof MissingServletRequestParameterException e) {
            return List.of(new FieldErrorDetail(e.getParameterName(), "필수 조회 조건입니다."));
        }
        if (ex instanceof HttpMessageNotReadableException) {
            for (Throwable t = ex.getCause(); t != null; t = t.getCause()) {
                if (t instanceof tools.jackson.core.JacksonException je) {
                    return JsonFieldPath.errors(je);
                }
            }
        }
        if (ex instanceof TypeMismatchException e && e.getPropertyName() != null) {
            return List.of(new FieldErrorDetail(e.getPropertyName(), "형식이 올바르지 않습니다."));
        }
        return List.of();
    }

    private static ProblemDetail problem(HttpStatusCode status, ErrorCode code, String detail,
        List<FieldErrorDetail> errors, @Nullable String instance) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty(CODE, code.name());
        problem.setProperty(ERRORS, errors);
        if (instance != null) {
            problem.setInstance(URI.create(instance));
        }
        return problem;
    }

    @Nullable
    private static String requestUri(WebRequest request) {
        if (request instanceof ServletWebRequest servletRequest) {
            return servletRequest.getRequest().getRequestURI();
        }
        return null;
    }
}
