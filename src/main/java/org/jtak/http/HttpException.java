package org.jtak.http;

/** An error that becomes an HTTP status response. */
public final class HttpException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    public final int status;

    public HttpException(int status, String message) {
        super(message);
        this.status = status;
    }
}
