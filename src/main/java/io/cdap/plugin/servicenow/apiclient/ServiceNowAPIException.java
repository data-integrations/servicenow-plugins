package io.cdap.plugin.servicenow.apiclient;

import com.google.common.base.Strings;
import io.cdap.plugin.servicenow.util.ServiceNowConstants;

import org.apache.http.HttpResponse;
import org.apache.http.HttpStatus;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.oltu.oauth2.common.exception.OAuthSystemException;

import java.net.SocketException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * Custom Exception class for propagating API errors/exceptions back to caller.
 */
public class ServiceNowAPIException extends Exception {

  @Nullable private final HttpResponse httpResponse;
  @Nullable private final Boolean manualRetry;

  private static final Set<Integer> RETRYABLE_CODES = new HashSet<>(Arrays.asList(429,
      HttpStatus.SC_BAD_GATEWAY,
      HttpStatus.SC_SERVICE_UNAVAILABLE,
      HttpStatus.SC_REQUEST_TIMEOUT,
      HttpStatus.SC_GATEWAY_TIMEOUT));

  public ServiceNowAPIException(String message, @Nullable HttpResponse httpResponse) {
    this(message, null, httpResponse, null);
  }

  public ServiceNowAPIException(Throwable t, @Nullable HttpResponse httpResponse) {
    this(t != null ? t.getMessage() : null, t, httpResponse, null);
  }

  public ServiceNowAPIException(String message, Throwable t,
      @Nullable HttpResponse httpResponse) {
    this(message, t, httpResponse, null);
  }

  public ServiceNowAPIException(String message, Throwable t,
      @Nullable HttpResponse httpResponse, boolean manualRetry) {
    this(message, t, httpResponse, Boolean.valueOf(manualRetry));
  }

  private ServiceNowAPIException(String message, Throwable t,
      @Nullable HttpResponse httpResponse, @Nullable Boolean manualRetry) {
    super(message, t);
    this.httpResponse = httpResponse;
    this.manualRetry = manualRetry;
  }

  /**
   * Creates a {@link ServiceNowAPIException} with a prefix combined with the cause message if present,
   * leaving retryability to be determined by {@link #isErrorRetryable()}.
   */
  public static ServiceNowAPIException fromCause(String prefix, @Nullable Throwable cause) {
    String message = formatMessage(prefix, cause != null ? cause.getMessage() : null);
    return new ServiceNowAPIException(message, cause, null, null);
  }

  /**
   * Returns a non-retryable {@link ServiceNowAPIException} preserving message, cause, and HTTP response.
   * Returns {@code cause} directly if it is already a non-retryable {@link ServiceNowAPIException};
   * otherwise creates a non-retryable copy and attaches the original via {@link #addSuppressed}
   * to preserve its stack trace.
   */
  public static ServiceNowAPIException nonRetryable(@Nullable Throwable cause) {
    return nonRetryable(null, cause);
  }

  /**
   * Returns a non-retryable {@link ServiceNowAPIException} with an optional message prefix.
   * Returns {@code cause} directly if it is already a non-retryable {@link ServiceNowAPIException}
   * with the same message; otherwise carries over its cause and HTTP response and attaches the
   * original exception via {@link #addSuppressed} to retain its stack trace.
   */
  public static ServiceNowAPIException nonRetryable(@Nullable String prefix, @Nullable Throwable cause) {
    String detail = cause != null ? cause.getMessage() : null;
    return createNonRetryable(formatMessage(prefix, detail), cause);
  }

  /**
   * Returns a non-retryable {@link ServiceNowAPIException} using {@code cause}'s message when non-empty
   * or {@code defaultMessage} otherwise. Returns {@code cause} directly if it is already a non-retryable
   * {@link ServiceNowAPIException} with the same message; otherwise carries over its cause and HTTP
   * response and attaches the original exception via {@link #addSuppressed}.
   */
  public static ServiceNowAPIException nonRetryableWithDefault(
      String defaultMessage, @Nullable Throwable cause) {
    String detail = cause != null ? cause.getMessage() : null;
    String message = !Strings.isNullOrEmpty(detail) ? detail : defaultMessage;
    return createNonRetryable(message, cause);
  }

  private static ServiceNowAPIException createNonRetryable(
      @Nullable String message, @Nullable Throwable cause) {
    if (cause instanceof ServiceNowAPIException) {
      ServiceNowAPIException source = (ServiceNowAPIException) cause;
      if (!source.isErrorRetryable() && Objects.equals(message, source.getMessage())) {
        return source;
      }
      ServiceNowAPIException result = new ServiceNowAPIException(
          message, source.getCause(), source.getHttpResponse(), Boolean.FALSE);
      result.addSuppressed(source);
      return result;
    }
    return new ServiceNowAPIException(message, cause, null, Boolean.FALSE);
  }

  @Nullable
  private static String formatMessage(@Nullable String prefix, @Nullable String detail) {
    if (Strings.isNullOrEmpty(prefix)) {
      return detail;
    }
    if (Strings.isNullOrEmpty(detail)) {
      return prefix;
    }
    return String.format("%s %s", prefix, detail);
  }

  public String getUnderlyingMessage() {
    if (this.getCause() != null) {
      return this.getCause().getMessage();
    }
    return null;
  }

  @Nullable
  public HttpResponse getHttpResponse() {
    return httpResponse;
  }

  public int getStatusCode() {
    if (httpResponse != null && httpResponse.getStatusLine() != null) {
      return httpResponse.getStatusLine().getStatusCode();
    }
    return 0;
  }

  public boolean isErrorRetryable() {
    if (manualRetry != null) {
      return manualRetry;
    }
    Throwable t = this.getCause();
    return t instanceof OAuthSystemException
        || t instanceof ConnectTimeoutException
        || t instanceof SocketException
        || (this.getMessage() != null
        && this.getMessage().contains(ServiceNowConstants.MAXIMUM_EXECUTION_TIME_EXCEEDED))
        || RETRYABLE_CODES.contains(getStatusCode());
  }
}
