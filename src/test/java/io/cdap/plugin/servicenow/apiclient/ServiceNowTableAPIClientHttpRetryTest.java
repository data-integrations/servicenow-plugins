/*
 * Copyright © 2026 Cask Data, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */

package io.cdap.plugin.servicenow.apiclient;

import com.github.rholder.retry.Retryer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.cdap.plugin.servicenow.connector.ServiceNowConnectorConfig;
import io.cdap.plugin.servicenow.restapi.RestAPIResponse;
import io.cdap.plugin.servicenow.util.ServiceNowConstants;
import io.cdap.plugin.servicenow.util.SourceValueType;
import org.apache.http.HttpHeaders;
import org.apache.http.HttpStatus;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hermetic HTTP integration tests verifying that {@link ServiceNowTableAPIClientImpl#fetchTableRecordsRetryableMode}
 * exercises real outbound HTTP requests through Apache {@code CloseableHttpClient} without nested retry amplification.
 */
public class ServiceNowTableAPIClientHttpRetryTest {

  private static final String TABLE_NAME = "incident";
  private static final String TABLE_PATH = "/api/now/table/" + TABLE_NAME;
  private static final String OAUTH_PATH = "/oauth_token.do";
  private static final String ACCESS_TOKEN = "test-access-token";
  private static final String OAUTH_SUCCESS_BODY =
      "{\"access_token\":\"" + ACCESS_TOKEN + "\",\"token_type\":\"Bearer\",\"expires_in\":1800}";
  private static final String RATE_LIMIT_BODY =
      "{\"error\":{\"message\":\"Too Many Requests\",\"detail\":\"Rate limit exceeded\"},\"status\":\"failure\"}";
  private static final String SERVER_ERROR_BODY =
      "{\"error\":{\"message\":\"Internal Server Error\",\"detail\":\"Server failure\"},\"status\":\"failure\"}";
  private static final String SERVICE_UNAVAILABLE_BODY =
      "{\"error\":{\"message\":\"Service Unavailable\",\"detail\":\"Try again later\"},\"status\":\"failure\"}";
  private static final String MAX_EXECUTION_TIME_EXCEEDED_BODY =
      "{\"error\":{\"message\":\"Transaction cancelled: maximum execution time exceeded\"},"
          + "\"status\":\"failure\"}";
  private static final long MAX_JITTER_MS = 1000L;

  private HttpServer server;
  private String baseUrl;
  private AtomicInteger oauthRequestCount;
  private AtomicInteger tableRequestCount;
  private List<String> observedAuthHeaders;

  @Before
  public void setUp() throws IOException {
    oauthRequestCount = new AtomicInteger(0);
    tableRequestCount = new AtomicInteger(0);
    observedAuthHeaders = new CopyOnWriteArrayList<>();

    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(OAUTH_PATH, exchange -> {
      oauthRequestCount.incrementAndGet();
      drainRequestBody(exchange);
      sendJsonResponse(exchange, HttpStatus.SC_OK, OAUTH_SUCCESS_BODY);
    });
    server.setExecutor(null);
    server.start();

    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @After
  public void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  private ServiceNowTableAPIClientImpl createClient(List<Long> recordedSleepTimesMs) {
    ServiceNowConnectorConfig conf = new ServiceNowConnectorConfig(
        "test-client-id", "test-client-secret", baseUrl, "test-user", "test-password");
    return new ServiceNowTableAPIClientImpl(conf, true) {
      @Override
      protected Retryer<RestAPIResponse> getRetryer() {
        return getRetryer(recordedSleepTimesMs::add);
      }
    };
  }

  private static void drainRequestBody(HttpExchange exchange) throws IOException {
    try (InputStream is = exchange.getRequestBody()) {
      byte[] buffer = new byte[1024];
      while (is.read(buffer) != -1) {
        // Consume full request body before writing response.
      }
    }
  }

  private static void sendJsonResponse(HttpExchange exchange, int statusCode, String body) throws IOException {
    try {
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
      exchange.sendResponseHeaders(statusCode, bytes.length);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(bytes);
      }
    } finally {
      exchange.close();
    }
  }

  private static void assertSleepInRange(long actualSleepMs, long expectedBaseMs) {
    Assert.assertTrue(
        String.format("Expected sleep time in [%d, %d] ms, got: %d ms",
            expectedBaseMs, expectedBaseMs + MAX_JITTER_MS, actualSleepMs),
        actualSleepMs >= expectedBaseMs && actualSleepMs <= expectedBaseMs + MAX_JITTER_MS);
  }

  @Test
  public void fetchTableRecordsRetryableMode_persistentHttp429_stopsAtMaxAttempts() {
    server.createContext(TABLE_PATH, exchange -> {
      tableRequestCount.incrementAndGet();
      observedAuthHeaders.add(exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION));
      drainRequestBody(exchange);
      sendJsonResponse(exchange, 429, RATE_LIMIT_BODY);
    });
    List<Long> recordedSleepTimesMs = new CopyOnWriteArrayList<>();
    ServiceNowTableAPIClientImpl client = createClient(recordedSleepTimesMs);

    ServiceNowAPIException thrown = null;
    try {
      client.fetchTableRecordsRetryableMode(TABLE_NAME, SourceValueType.SHOW_ACTUAL_VALUE, null, 0, 100);
    } catch (ServiceNowAPIException e) {
      thrown = e;
    }

    Assert.assertNotNull("Expected ServiceNowAPIException when HTTP 429 retries are exhausted", thrown);
    Assert.assertEquals("Data Recovery failed for batch 0 to 100.", thrown.getMessage());
    Assert.assertFalse(thrown.isErrorRetryable());
    Assert.assertTrue(thrown.getCause() instanceof ServiceNowAPIException);
    ServiceNowAPIException underlying = (ServiceNowAPIException) thrown.getCause();
    Assert.assertEquals(429, underlying.getStatusCode());
    Assert.assertTrue(underlying.isErrorRetryable());
    Assert.assertEquals(1, oauthRequestCount.get());
    Assert.assertEquals(ServiceNowConstants.MAX_NUMBER_OF_RETRY_ATTEMPTS, tableRequestCount.get());
    Assert.assertEquals(
        Collections.nCopies(ServiceNowConstants.MAX_NUMBER_OF_RETRY_ATTEMPTS, "Bearer " + ACCESS_TOKEN),
        observedAuthHeaders);
    Assert.assertEquals(ServiceNowConstants.MAX_NUMBER_OF_RETRY_ATTEMPTS - 1, recordedSleepTimesMs.size());
    assertSleepInRange(recordedSleepTimesMs.get(0), 2000L);
    assertSleepInRange(recordedSleepTimesMs.get(1), 4000L);
    assertSleepInRange(recordedSleepTimesMs.get(2), 8000L);
    assertSleepInRange(recordedSleepTimesMs.get(3), 16000L);
  }

  @Test
  public void fetchTableRecordsRetryableMode_transientHttp429ThenOk_retriesAndReturnsRecords()
      throws ServiceNowAPIException {
    String successBody = "{\"result\":[{\"sys_id\":\"1\",\"number\":\"INC0001\"}]}";
    server.createContext(TABLE_PATH, exchange -> {
      int attempt = tableRequestCount.incrementAndGet();
      drainRequestBody(exchange);
      if (attempt <= 2) {
        sendJsonResponse(exchange, 429, RATE_LIMIT_BODY);
      } else {
        sendJsonResponse(exchange, HttpStatus.SC_OK, successBody);
      }
    });
    List<Long> recordedSleepTimesMs = new CopyOnWriteArrayList<>();
    ServiceNowTableAPIClientImpl client = createClient(recordedSleepTimesMs);

    List<Map<String, String>> results =
        client.fetchTableRecordsRetryableMode(TABLE_NAME, SourceValueType.SHOW_ACTUAL_VALUE, null, 0, 100);

    Assert.assertEquals(1, results.size());
    Assert.assertEquals("INC0001", results.get(0).get("number"));
    Assert.assertEquals(1, oauthRequestCount.get());
    Assert.assertEquals(3, tableRequestCount.get());
    Assert.assertEquals(2, recordedSleepTimesMs.size());
  }

  @Test
  public void fetchTableRecordsRetryableMode_persistentHttp503_stopsAtMaxAttempts() {
    server.createContext(TABLE_PATH, exchange -> {
      tableRequestCount.incrementAndGet();
      drainRequestBody(exchange);
      sendJsonResponse(exchange, HttpStatus.SC_SERVICE_UNAVAILABLE, SERVICE_UNAVAILABLE_BODY);
    });
    List<Long> recordedSleepTimesMs = new CopyOnWriteArrayList<>();
    ServiceNowTableAPIClientImpl client = createClient(recordedSleepTimesMs);

    ServiceNowAPIException thrown = null;
    try {
      client.fetchTableRecordsRetryableMode(TABLE_NAME, SourceValueType.SHOW_ACTUAL_VALUE, null, 100, 50);
    } catch (ServiceNowAPIException e) {
      thrown = e;
    }

    Assert.assertNotNull("Expected ServiceNowAPIException when HTTP 503 retries are exhausted", thrown);
    Assert.assertEquals("Data Recovery failed for batch 100 to 150.", thrown.getMessage());
    Assert.assertFalse(thrown.isErrorRetryable());
    Assert.assertTrue(thrown.getCause() instanceof ServiceNowAPIException);
    ServiceNowAPIException underlying = (ServiceNowAPIException) thrown.getCause();
    Assert.assertEquals(HttpStatus.SC_SERVICE_UNAVAILABLE, underlying.getStatusCode());
    Assert.assertTrue(underlying.isErrorRetryable());
    Assert.assertEquals(1, oauthRequestCount.get());
    Assert.assertEquals(ServiceNowConstants.MAX_NUMBER_OF_RETRY_ATTEMPTS, tableRequestCount.get());
    Assert.assertEquals(ServiceNowConstants.MAX_NUMBER_OF_RETRY_ATTEMPTS - 1, recordedSleepTimesMs.size());
  }

  @Test
  public void fetchTableRecordsRetryableMode_http200MaxExecutionTimeExceeded_stopsAtMaxAttempts() {
    server.createContext(TABLE_PATH, exchange -> {
      tableRequestCount.incrementAndGet();
      drainRequestBody(exchange);
      sendJsonResponse(exchange, HttpStatus.SC_OK, MAX_EXECUTION_TIME_EXCEEDED_BODY);
    });
    List<Long> recordedSleepTimesMs = new CopyOnWriteArrayList<>();
    ServiceNowTableAPIClientImpl client = createClient(recordedSleepTimesMs);

    ServiceNowAPIException thrown = null;
    try {
      client.fetchTableRecordsRetryableMode(TABLE_NAME, SourceValueType.SHOW_ACTUAL_VALUE, null, 0, 100);
    } catch (ServiceNowAPIException e) {
      thrown = e;
    }

    Assert.assertNotNull("Expected ServiceNowAPIException when max execution time retries are exhausted", thrown);
    Assert.assertEquals("Data Recovery failed for batch 0 to 100.", thrown.getMessage());
    Assert.assertFalse(thrown.isErrorRetryable());
    Assert.assertTrue(thrown.getCause() instanceof ServiceNowAPIException);
    ServiceNowAPIException underlying = (ServiceNowAPIException) thrown.getCause();
    Assert.assertEquals(HttpStatus.SC_OK, underlying.getStatusCode());
    Assert.assertTrue(underlying.isErrorRetryable());
    Assert.assertTrue(underlying.getMessage().contains(ServiceNowConstants.MAXIMUM_EXECUTION_TIME_EXCEEDED));
    Assert.assertEquals(1, oauthRequestCount.get());
    Assert.assertEquals(ServiceNowConstants.MAX_NUMBER_OF_RETRY_ATTEMPTS, tableRequestCount.get());
    Assert.assertEquals(ServiceNowConstants.MAX_NUMBER_OF_RETRY_ATTEMPTS - 1, recordedSleepTimesMs.size());
  }

  @Test
  public void fetchTableRecordsRetryableMode_http500_failsImmediatelyWithoutRetry() {
    server.createContext(TABLE_PATH, exchange -> {
      tableRequestCount.incrementAndGet();
      drainRequestBody(exchange);
      sendJsonResponse(exchange, HttpStatus.SC_INTERNAL_SERVER_ERROR, SERVER_ERROR_BODY);
    });
    List<Long> recordedSleepTimesMs = new CopyOnWriteArrayList<>();
    ServiceNowTableAPIClientImpl client = createClient(recordedSleepTimesMs);

    ServiceNowAPIException thrown = null;
    try {
      client.fetchTableRecordsRetryableMode(TABLE_NAME, SourceValueType.SHOW_ACTUAL_VALUE, null, 0, 100);
    } catch (ServiceNowAPIException e) {
      thrown = e;
    }

    Assert.assertNotNull("Expected ServiceNowAPIException on HTTP 500", thrown);
    Assert.assertEquals("Data Recovery failed for batch 0 to 100.", thrown.getMessage());
    Assert.assertFalse(thrown.isErrorRetryable());
    Assert.assertTrue(thrown.getCause() instanceof ServiceNowAPIException);
    ServiceNowAPIException underlying = (ServiceNowAPIException) thrown.getCause();
    Assert.assertEquals(HttpStatus.SC_INTERNAL_SERVER_ERROR, underlying.getStatusCode());
    Assert.assertFalse(underlying.isErrorRetryable());
    Assert.assertEquals(1, oauthRequestCount.get());
    Assert.assertEquals(1, tableRequestCount.get());
    Assert.assertTrue(recordedSleepTimesMs.isEmpty());
  }
}
