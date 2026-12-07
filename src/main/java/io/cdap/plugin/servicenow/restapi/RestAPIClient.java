/*
 * Copyright © 2020 Cask Data, Inc.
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

package io.cdap.plugin.servicenow.restapi;

import com.github.rholder.retry.Attempt;
import com.github.rholder.retry.BlockStrategies;
import com.github.rholder.retry.BlockStrategy;
import com.github.rholder.retry.RetryException;
import com.github.rholder.retry.Retryer;
import com.github.rholder.retry.RetryerBuilder;
import com.github.rholder.retry.StopStrategies;
import com.github.rholder.retry.WaitStrategies;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import io.cdap.plugin.servicenow.apiclient.ServiceNowAPIException;
import io.cdap.plugin.servicenow.util.ServiceNowConstants;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.oltu.oauth2.client.OAuthClient;
import org.apache.oltu.oauth2.client.URLConnectionClient;
import org.apache.oltu.oauth2.client.request.OAuthClientRequest;
import org.apache.oltu.oauth2.client.response.OAuthJSONAccessTokenResponse;
import org.apache.oltu.oauth2.common.OAuth;
import org.apache.oltu.oauth2.common.exception.OAuthProblemException;
import org.apache.oltu.oauth2.common.exception.OAuthSystemException;
import org.apache.oltu.oauth2.common.message.types.GrantType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.SocketException;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;

/**
 * An abstract class to call Rest API.
 */
public abstract class RestAPIClient {
  private static final Logger LOG = LoggerFactory.getLogger(RestAPIClient.class);

  /* Connect Timout in ms for establishing the conenction with the server */
  private static final int DEFAULT_CONNECT_TIMEOUT_MS = 120000;

  /* Read Timeout in ms for waiting for data after the connection is established */
  private static final int DEFAULT_READ_TIMEOUT_MS = 300000;

  private static final RequestConfig requestConfig = RequestConfig.custom()
    .setConnectTimeout(DEFAULT_CONNECT_TIMEOUT_MS)
    .setSocketTimeout(DEFAULT_READ_TIMEOUT_MS)
    .build();

  /* Optional proxy through which all the API calls are routed. */
  private final String proxyUrl;
  private final String proxyUsername;
  private final String proxyPassword;

  protected RestAPIClient() {
    this(null, null, null);
  }

  protected RestAPIClient(@Nullable String proxyUrl, @Nullable String proxyUsername, @Nullable String proxyPassword) {
    this.proxyUrl = proxyUrl;
    this.proxyUsername = proxyUsername;
    this.proxyPassword = proxyPassword;
  }

  /**
   * Builds an {@link HttpClientBuilder} pre-configured with the default request timeouts and, when a proxy is
   * configured, the proxy host along with its credentials. All ServiceNow API calls go through the resulting client
   * so that, if a proxy is set, traffic is routed to the proxy first and then to the ServiceNow instance.
   *
   * @return an HttpClientBuilder configured with timeouts and optional proxy settings.
   */
  protected HttpClientBuilder getHttpClientBuilder() {
    HttpClientBuilder httpClientBuilder = HttpClientBuilder.create().setDefaultRequestConfig(requestConfig);
    if (!Strings.isNullOrEmpty(proxyUrl)) {
      HttpHost proxyHost = HttpHost.create(proxyUrl);
      if (!Strings.isNullOrEmpty(proxyUsername) && !Strings.isNullOrEmpty(proxyPassword)) {
        CredentialsProvider credentialsProvider = new BasicCredentialsProvider();
        credentialsProvider.setCredentials(new AuthScope(proxyHost),
                                           new UsernamePasswordCredentials(proxyUsername, proxyPassword));
        httpClientBuilder.setDefaultCredentialsProvider(credentialsProvider);
      }
      httpClientBuilder.setProxy(proxyHost);
    }
    return httpClientBuilder;
  }

  /**
   * Executes the Rest API request and returns the response.
   *
   * @param request the Rest API request
   * @return an instance of RestAPIResponse object.
   */
  public RestAPIResponse executeGet(RestAPIRequest request) throws IOException {
    HttpGet httpGet = new HttpGet(request.getUrl());
    request.getHeaders().entrySet().forEach(e -> httpGet.addHeader(e.getKey(), e.getValue()));

    try (CloseableHttpClient httpClient = getHttpClientBuilder().build()) {
      try (CloseableHttpResponse httpResponse = httpClient.execute(httpGet)) {
        return RestAPIResponse.parse(httpResponse, request.getResponseHeaders());
      }
    } catch (ConnectTimeoutException | SocketException e) {
      ServiceNowAPIException exception = new ServiceNowAPIException(e, null);
      return new RestAPIResponse(Collections.emptyMap(), null, exception);
    }
  }

  /**
   * Executes the Rest API request and returns the response with retries.
   *
   * @param request the Rest API request.
   * @return an instance of RestAPIResponse object.
   * @throws ServiceNowAPIException
   */
  public RestAPIResponse executeGetWithRetries(RestAPIRequest request)
      throws ServiceNowAPIException {
    Callable<RestAPIResponse> callable = () -> executeGet(request);
    return handleExecution(getRetryer(), callable);
  }

  private RestAPIResponse handleExecution(
      Retryer<RestAPIResponse> retryer, Callable<RestAPIResponse> callable)
      throws ServiceNowAPIException {
    try {
      RestAPIResponse response = retryer.call(callable);
      // Execution is successful
      if (response.hasException()) {
        // Execution is successful and returned non retryable error
        throw response.getException();
      }
      return response;
    } catch (RetryException e) {
      // Execution successful, returned retryable error and retries exhausted
      Attempt<?> apiResponseAttempt = e.getLastFailedAttempt();
      if (apiResponseAttempt.hasException()) {
        // last attempt has execution failure
        throw new ServiceNowAPIException(apiResponseAttempt.getExceptionCause(), null);
      } else {
        // last execution attempt was successful but has an error response
        // if execution is successful, it's expected to have a exception in response object
        RestAPIResponse response = (RestAPIResponse) apiResponseAttempt.getResult();
        throw response.getException();
      }
    } catch (ExecutionException e) {
      // Execution failed with error
      throw new ServiceNowAPIException(e, null);
    }
  }

  @VisibleForTesting
  protected Retryer<RestAPIResponse> getRetryer() {
    return getRetryer(BlockStrategies.threadSleepStrategy());
  }

  @VisibleForTesting
  protected Retryer<RestAPIResponse> getRetryer(BlockStrategy blockStrategy) {
    return RetryerBuilder.<RestAPIResponse>newBuilder()
        .retryIfResult(
            restAPIResponse ->
                restAPIResponse.hasException() && restAPIResponse.getException().isErrorRetryable())
        .withWaitStrategy(
            WaitStrategies.join(
                // Exponential backoff: 1000ms * 2^attempt (2s, 4s, 8s, 16s), capped at WAIT_TIME (120s)
                WaitStrategies.exponentialWait(
                    1000L,
                    ServiceNowConstants.WAIT_TIME,
                    TimeUnit.MILLISECONDS),
                // Random jitter between 0 ms and 1000 ms (1 second)
                WaitStrategies.randomWait(1000L, TimeUnit.MILLISECONDS)))
        .withBlockStrategy(blockStrategy)
        .withStopStrategy(
            StopStrategies.stopAfterAttempt(ServiceNowConstants.MAX_NUMBER_OF_RETRY_ATTEMPTS))
        .build();
  }

  /**
   * Executes the Rest API request and returns the response.
   *
   * @param request the Rest API request
   * @return an instance of RestAPIResponse object.
   */
  public RestAPIResponse executePost(RestAPIRequest request) throws IOException {
    HttpPost httpPost = new HttpPost(request.getUrl());
    request.getHeaders().entrySet().forEach(e -> httpPost.addHeader(e.getKey(), e.getValue()));
    httpPost.setEntity(request.getEntity());

    // We're retrying all transport exceptions while executing the HTTP POST method and the generic transport
    // exceptions in HttpClient are represented by the standard java.io.IOException class
    // https://hc.apache.org/httpclient-legacy/exception-handling.html
    try (CloseableHttpClient httpClient = getHttpClientBuilder().build()) {
      try (CloseableHttpResponse httpResponse = httpClient.execute(httpPost)) {
        return RestAPIResponse.parse(httpResponse, request.getResponseHeaders());
      }
    }
  }
  /**
   * Generates access token and returns the same.
   *
   * @param restApiEndpoint The rest API endpoint for ServiceNow
   * @param clientId The Client Id for ServiceNow
   * @param clientSecret The Client Secret for ServiceNow
   * @param user the user id for ServiceNow
   * @param password The password for ServiceNow
   * @return The access token
   * @throws OAuthSystemException
   * @throws OAuthProblemException
   */
  protected String generateAccessToken(String restApiEndpoint, String clientId, String clientSecret, String user,
                                       String password) throws OAuthSystemException, OAuthProblemException {
    String token = "NO-VALUE";

    // When a proxy is configured, route the OAuth token request through the same proxy-aware HTTP client as the rest
    // of the ServiceNow API calls. Otherwise, keep using the default URLConnectionClient for backward compatibility.
    org.apache.oltu.oauth2.client.HttpClient oltuHttpClient = Strings.isNullOrEmpty(proxyUrl)
      ? new URLConnectionClient() : new ProxyOltuHttpClient(getHttpClientBuilder());
    OAuthClient client = new OAuthClient(oltuHttpClient);
    OAuthClientRequest request = OAuthClientRequest.tokenLocation(restApiEndpoint)
      .setGrantType(GrantType.PASSWORD)
      .setClientId(clientId)
      .setClientSecret(clientSecret)
      .setUsername(user)
      .setPassword(password)
      .buildBodyMessage();

    token = client.accessToken(request, OAuth.HttpMethod.POST, OAuthJSONAccessTokenResponse.class).getAccessToken();
    return token;
  }
}
