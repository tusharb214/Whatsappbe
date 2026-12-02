package com.sitegenius.whatsappbe.exception;

/**
 * Thrown when a requested resource does not exist
 * (or does not belong to the caller's organization).
 * Handled by GlobalExceptionHandler and returned as HTTP 404.
 */
public class ResourceNotFoundException extends RuntimeException {

    public ResourceNotFoundException(String message) {
        super(message);
    }

    public ResourceNotFoundException(String resource, Object id) {
        super(resource + " not found: " + id);
    }
}