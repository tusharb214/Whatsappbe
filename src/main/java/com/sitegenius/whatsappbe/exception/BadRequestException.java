package com.sitegenius.whatsappbe.exception;

/**
 * Thrown when the client sends invalid input.
 * Handled by GlobalExceptionHandler and returned as HTTP 400.
 */
public class BadRequestException extends RuntimeException {

    public BadRequestException(String message) {
        super(message);
    }

    public BadRequestException(String message, Throwable cause) {
        super(message, cause);
    }
}