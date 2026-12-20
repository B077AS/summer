package io.github.b077as.summer.http;

/**
 * Every registered HTTP status code (IANA registry, RFC 9110 names) with its standard reason phrase.
 * The engine, the web layer and the error handling all use this one table, so a code and its text can never disagree.
 *
 * <pre>{@code
 * response.status(Status.NOT_FOUND);
 * Status.NOT_FOUND.code();      // 404
 * Status.NOT_FOUND.reason();    // "Not Found"
 * Status.NOT_FOUND.line();      // "404 Not Found"
 * Status.of(418);               // IM_A_TEAPOT
 * Status.of(299);               // null: unregistered codes are legal on the wire, just not in this table
 * }</pre>
 */
public enum Status {
    // 1xx informational
    CONTINUE(100, "Continue"),
    SWITCHING_PROTOCOLS(101, "Switching Protocols"),
    PROCESSING(102, "Processing"),
    EARLY_HINTS(103, "Early Hints"),

    // 2xx success
    OK(200, "OK"),
    CREATED(201, "Created"),
    ACCEPTED(202, "Accepted"),
    NON_AUTHORITATIVE_INFORMATION(203, "Non-Authoritative Information"),
    NO_CONTENT(204, "No Content"),
    RESET_CONTENT(205, "Reset Content"),
    PARTIAL_CONTENT(206, "Partial Content"),
    MULTI_STATUS(207, "Multi-Status"),
    ALREADY_REPORTED(208, "Already Reported"),
    IM_USED(226, "IM Used"),

    // 3xx redirection
    MULTIPLE_CHOICES(300, "Multiple Choices"),
    MOVED_PERMANENTLY(301, "Moved Permanently"),
    FOUND(302, "Found"),
    SEE_OTHER(303, "See Other"),
    NOT_MODIFIED(304, "Not Modified"),
    USE_PROXY(305, "Use Proxy"),
    TEMPORARY_REDIRECT(307, "Temporary Redirect"),
    PERMANENT_REDIRECT(308, "Permanent Redirect"),

    // 4xx client error
    BAD_REQUEST(400, "Bad Request"),
    UNAUTHORIZED(401, "Unauthorized"),
    PAYMENT_REQUIRED(402, "Payment Required"),
    FORBIDDEN(403, "Forbidden"),
    NOT_FOUND(404, "Not Found"),
    METHOD_NOT_ALLOWED(405, "Method Not Allowed"),
    NOT_ACCEPTABLE(406, "Not Acceptable"),
    PROXY_AUTHENTICATION_REQUIRED(407, "Proxy Authentication Required"),
    REQUEST_TIMEOUT(408, "Request Timeout"),
    CONFLICT(409, "Conflict"),
    GONE(410, "Gone"),
    LENGTH_REQUIRED(411, "Length Required"),
    PRECONDITION_FAILED(412, "Precondition Failed"),
    CONTENT_TOO_LARGE(413, "Content Too Large"),
    URI_TOO_LONG(414, "URI Too Long"),
    UNSUPPORTED_MEDIA_TYPE(415, "Unsupported Media Type"),
    RANGE_NOT_SATISFIABLE(416, "Range Not Satisfiable"),
    EXPECTATION_FAILED(417, "Expectation Failed"),
    IM_A_TEAPOT(418, "I'm a teapot"),
    MISDIRECTED_REQUEST(421, "Misdirected Request"),
    UNPROCESSABLE_CONTENT(422, "Unprocessable Content"),
    LOCKED(423, "Locked"),
    FAILED_DEPENDENCY(424, "Failed Dependency"),
    TOO_EARLY(425, "Too Early"),
    UPGRADE_REQUIRED(426, "Upgrade Required"),
    PRECONDITION_REQUIRED(428, "Precondition Required"),
    TOO_MANY_REQUESTS(429, "Too Many Requests"),
    REQUEST_HEADER_FIELDS_TOO_LARGE(431, "Request Header Fields Too Large"),
    UNAVAILABLE_FOR_LEGAL_REASONS(451, "Unavailable For Legal Reasons"),

    // 5xx server error
    INTERNAL_SERVER_ERROR(500, "Internal Server Error"),
    NOT_IMPLEMENTED(501, "Not Implemented"),
    BAD_GATEWAY(502, "Bad Gateway"),
    SERVICE_UNAVAILABLE(503, "Service Unavailable"),
    GATEWAY_TIMEOUT(504, "Gateway Timeout"),
    HTTP_VERSION_NOT_SUPPORTED(505, "HTTP Version Not Supported"),
    VARIANT_ALSO_NEGOTIATES(506, "Variant Also Negotiates"),
    INSUFFICIENT_STORAGE(507, "Insufficient Storage"),
    LOOP_DETECTED(508, "Loop Detected"),
    NOT_EXTENDED(510, "Not Extended"),
    NETWORK_AUTHENTICATION_REQUIRED(511, "Network Authentication Required");

    /** The five classes of status code. */
    public enum Category { INFORMATIONAL, SUCCESS, REDIRECTION, CLIENT_ERROR, SERVER_ERROR }

    private static final Status[] BY_CODE = new Status[600];
    static {
        for (Status s : values()) {
            if (BY_CODE[s.code] != null) throw new IllegalStateException("duplicate status code " + s.code);
            BY_CODE[s.code] = s;
        }
    }

    private final int code;
    private final String reason;

    Status(int code, String reason) { this.code = code; this.reason = reason; }

    public int code() { return code; }
    /** The standard reason phrase, e.g. {@code "Not Found"}. */
    public String reason() { return reason; }
    /** Code and phrase, e.g. {@code "404 Not Found"}: what belongs in a log line or an error message. */
    public String line() { return code + " " + reason; }

    public Category category() {
        return switch (code / 100) {
            case 1 -> Category.INFORMATIONAL;
            case 2 -> Category.SUCCESS;
            case 3 -> Category.REDIRECTION;
            case 4 -> Category.CLIENT_ERROR;
            default -> Category.SERVER_ERROR;
        };
    }

    public boolean isInformational() { return code < 200; }
    public boolean isSuccess() { return code >= 200 && code < 300; }
    public boolean isRedirect() { return code >= 300 && code < 400; }
    public boolean isClientError() { return code >= 400 && code < 500; }
    public boolean isServerError() { return code >= 500; }
    public boolean isError() { return code >= 400; }

    /** False for the codes that must not carry a body: 1xx, 204, 304. */
    public boolean allowsBody() { return code >= 200 && code != 204 && code != 304; }

    /** The registered status for this code, or null (unregistered codes such as 299 are legal on the wire, just not named here). */
    public static Status of(int code) { return code >= 100 && code < 600 ? BY_CODE[code] : null; }

    /** Like {@link #of} but throws for an unregistered code. */
    public static Status require(int code) {
        Status s = of(code);
        if (s == null) throw new IllegalArgumentException("not a registered HTTP status code: " + code);
        return s;
    }

    /** Reason phrase for any code; unregistered codes get a neutral text (clients ignore the phrase anyway). */
    public static String reasonOf(int code) {
        Status s = of(code);
        return s != null ? s.reason : (code / 100 == 2 ? "Success" : code / 100 == 3 ? "Redirect" : code / 100 == 4 ? "Client Error" : "Server Error");
    }

    @Override public String toString() { return line(); }
}
