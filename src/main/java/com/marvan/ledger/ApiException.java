package com.marvan.ledger;

/** An error that maps directly to an HTTP status and a machine-readable code. */
public final class ApiException extends RuntimeException {
    private final int status;
    private final String code;

    public ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static ApiException badRequest(String message) {
        return new ApiException(400, "invalid_request", message);
    }

    public static ApiException notFound(String message) {
        return new ApiException(404, "not_found", message);
    }

    /** Same Idempotency-Key reused with a different request body. */
    public static ApiException idempotencyConflict() {
        return new ApiException(409, "idempotency_key_reused",
                "This Idempotency-Key was already used with different request parameters.");
    }

    /** Request is well-formed but violates a business rule (e.g. over-refund). */
    public static ApiException unprocessable(String code, String message) {
        return new ApiException(422, code, message);
    }
}
