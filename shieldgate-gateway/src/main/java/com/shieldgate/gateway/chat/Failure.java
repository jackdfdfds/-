package com.shieldgate.gateway.chat;

/** Only constant, non-sensitive error codes cross the HTTP boundary. */
public final class Failure extends RuntimeException {
    private final int status;

    public Failure(int status, String code) {
        super(code, null, false, false);
        this.status = status;
    }

    public int status() {
        return status;
    }

    public static Failure denied() {
        return new Failure(403, "tool_denied");
    }

    public static Failure upstream() {
        return new Failure(502, "invalid_model_stream");
    }
}
