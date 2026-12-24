package com.sidis.airportservice.exceptions;

import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import com.sidis.airportservice.infrastructure.resilience.TransientReadFailure;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler({CallNotPermittedException.class, BulkheadFullException.class,
            ResourceAccessException.class, HttpServerErrorException.class})
    public ResponseEntity<ErrorDetails> handleUnavailable(HttpServletRequest request) {
        return buildError(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                "A required service is temporarily unavailable.", request.getRequestURI(), null);
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ErrorDetails> handleNotFound(ResourceNotFoundException ex,
                                                       HttpServletRequest request) {
        return buildError(
                HttpStatus.NOT_FOUND,
                "Not Found",
                ex.getMessage(),
                request.getRequestURI(),
                null
        );
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorDetails> handleValidation(MethodArgumentNotValidException ex,
                                                         HttpServletRequest request) {

        List<String> errors = ex.getBindingResult()
                .getFieldErrors()
                .stream()
                .map(e -> e.getField() + ": " + e.getDefaultMessage())
                .toList();

        return buildError(
                HttpStatus.BAD_REQUEST,
                "Validation Failed",
                "Invalid input data",
                request.getRequestURI(),
                errors
        );
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorDetails> handleBadJson(HttpMessageNotReadableException ex,
                                                      HttpServletRequest request) {
        return buildError(
                HttpStatus.BAD_REQUEST,
                "Malformed JSON",
                "Request body is invalid",
                request.getRequestURI(),
                null
        );
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorDetails> handleIllegalArgument(IllegalArgumentException ex,
                                                              HttpServletRequest request) {
        return buildError(
                HttpStatus.BAD_REQUEST,
                "Bad Request",
                ex.getMessage(),
                request.getRequestURI(),
                null
        );
    }

    @ExceptionHandler(DomainException.class)
    public ResponseEntity<ErrorDetails> handleDomain(DomainException ex,
                                                     HttpServletRequest request) {
        return buildError(
                HttpStatus.CONFLICT,
                "Conflict",
                ex.getMessage(),
                request.getRequestURI(),
                null
        );
    }

    // @PreAuthorize recusado (role sem acesso ao endpoint): 403 e não 500
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ErrorDetails> handleAccessDenied(AccessDeniedException ex,
                                                           HttpServletRequest request) {
        return buildError(
                HttpStatus.FORBIDDEN,
                "Forbidden",
                "Access Denied",
                request.getRequestURI(),
                null
        );
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorDetails> handleOther(Exception ex,
                                                    HttpServletRequest request) {

        if (TransientReadFailure.isBodyTimeout(ex)) {
            return handleUnavailable(request);
        }
        ex.printStackTrace();

        return buildError(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "Internal Server Error",
                ex.getMessage(),
                request.getRequestURI(),
                null
        );
    }
    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    public ResponseEntity<ErrorDetails> handleOptimisticLocking(
            ObjectOptimisticLockingFailureException ex,
            HttpServletRequest request) {
        return buildError(
                HttpStatus.CONFLICT,
                "Conflict",
                "Concurrent modification detected. Please retry the operation.",
                request.getRequestURI(),
                null
        );
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ErrorDetails> handleIllegalState(
            IllegalStateException ex,
            HttpServletRequest request) {
        if (TransientReadFailure.isMissingInstance(ex)) {
            return handleUnavailable(request);
        }
        return buildError(
                HttpStatus.CONFLICT,
                "Conflict",
                ex.getMessage(),
                request.getRequestURI(),
                null
        );
    }
    private ResponseEntity<ErrorDetails> buildError(
            HttpStatus status,
            String error,
            String message,
            String path,
            List<String> validationErrors) {

        return new ResponseEntity<>(
                new ErrorDetails(
                        java.time.LocalDateTime.now(),
                        status.value(),
                        error,
                        message,
                        path,
                        validationErrors
                ),
                status
        );
    }
}