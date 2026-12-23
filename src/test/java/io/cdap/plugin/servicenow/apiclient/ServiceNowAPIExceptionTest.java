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

import org.apache.http.HttpResponse;
import org.apache.http.StatusLine;
import org.apache.oltu.oauth2.common.exception.OAuthProblemException;
import org.apache.oltu.oauth2.common.exception.OAuthSystemException;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.io.IOException;

/**
 * Unit tests for {@link ServiceNowAPIException} factory helpers.
 */
public class ServiceNowAPIExceptionTest {

  private static HttpResponse mockHttpResponse(int statusCode) {
    HttpResponse response = Mockito.mock(HttpResponse.class);
    StatusLine statusLine = Mockito.mock(StatusLine.class);
    Mockito.when(statusLine.getStatusCode()).thenReturn(statusCode);
    Mockito.when(response.getStatusLine()).thenReturn(statusLine);
    return response;
  }

  @Test
  public void testNonRetryable_fromServiceNowAPIException_preservesFieldsAndSuppressedTrace() {
    HttpResponse response = mockHttpResponse(429);
    ServiceNowAPIException source = new ServiceNowAPIException("Too Many Requests", response);
    Assert.assertTrue(source.isErrorRetryable());

    ServiceNowAPIException result = ServiceNowAPIException.nonRetryable(source);

    Assert.assertEquals("Too Many Requests", result.getMessage());
    Assert.assertNull(result.getCause());
    Assert.assertSame(response, result.getHttpResponse());
    Assert.assertEquals(429, result.getStatusCode());
    Assert.assertFalse(result.isErrorRetryable());
    Assert.assertEquals(1, result.getSuppressed().length);
    Assert.assertSame(source, result.getSuppressed()[0]);
  }

  @Test
  public void testNonRetryable_withPrefix_combinesMessageAndPreservesSuppressedTrace() {
    HttpResponse response = mockHttpResponse(503);
    IOException rootCause = new IOException("upstream down");
    ServiceNowAPIException source = new ServiceNowAPIException("Service Unavailable", rootCause, response);

    ServiceNowAPIException result =
        ServiceNowAPIException.nonRetryable("Data Recovery failed for batch 0 to 100.", source);

    Assert.assertEquals("Data Recovery failed for batch 0 to 100. Service Unavailable", result.getMessage());
    Assert.assertSame(rootCause, result.getCause());
    Assert.assertSame(response, result.getHttpResponse());
    Assert.assertFalse(result.isErrorRetryable());
    Assert.assertEquals(1, result.getSuppressed().length);
    Assert.assertSame(source, result.getSuppressed()[0]);
  }

  @Test
  public void testNonRetryable_withPrefixAndEmptySourceMessage_usesPrefixOnly() {
    ServiceNowAPIException source = new ServiceNowAPIException((String) null, mockHttpResponse(502));

    ServiceNowAPIException result =
        ServiceNowAPIException.nonRetryable("Data Recovery failed for batch 0 to 100.", source);

    Assert.assertEquals("Data Recovery failed for batch 0 to 100.", result.getMessage());
    Assert.assertEquals(502, result.getStatusCode());
    Assert.assertFalse(result.isErrorRetryable());
    Assert.assertEquals(1, result.getSuppressed().length);
    Assert.assertSame(source, result.getSuppressed()[0]);
  }

  @Test
  public void testNonRetryable_fromPlainThrowableAndNull() {
    IOException ioEx = new IOException("Connection reset");
    ServiceNowAPIException prefixed =
        ServiceNowAPIException.nonRetryable("Error while connecting to ServiceNow.", ioEx);
    Assert.assertEquals("Error while connecting to ServiceNow. Connection reset", prefixed.getMessage());
    Assert.assertSame(ioEx, prefixed.getCause());
    Assert.assertFalse(prefixed.isErrorRetryable());
    Assert.assertEquals(0, prefixed.getSuppressed().length);

    ServiceNowAPIException fromNull = ServiceNowAPIException.nonRetryable("Fallback prefix.", null);
    Assert.assertEquals("Fallback prefix.", fromNull.getMessage());
    Assert.assertNull(fromNull.getCause());
    Assert.assertFalse(fromNull.isErrorRetryable());
  }

  @Test
  public void testNonRetryableWithDefault_usesExistingMessageOrFallback() {
    HttpResponse response = mockHttpResponse(502);
    ServiceNowAPIException withMsg = new ServiceNowAPIException("Existing detail", response);
    ServiceNowAPIException kept = ServiceNowAPIException.nonRetryableWithDefault("Default msg", withMsg);
    Assert.assertEquals("Existing detail", kept.getMessage());
    Assert.assertSame(response, kept.getHttpResponse());
    Assert.assertFalse(kept.isErrorRetryable());
    Assert.assertEquals(1, kept.getSuppressed().length);
    Assert.assertSame(withMsg, kept.getSuppressed()[0]);

    ServiceNowAPIException emptyMsg = new ServiceNowAPIException("", response);
    ServiceNowAPIException defaulted = ServiceNowAPIException.nonRetryableWithDefault("Default msg", emptyMsg);
    Assert.assertEquals("Default msg", defaulted.getMessage());
    Assert.assertSame(response, defaulted.getHttpResponse());
    Assert.assertFalse(defaulted.isErrorRetryable());
    Assert.assertEquals(1, defaulted.getSuppressed().length);
    Assert.assertSame(emptyMsg, defaulted.getSuppressed()[0]);
  }

  @Test
  public void testFromCause_preservesAutomaticRetryability() {
    OAuthSystemException sysEx = new OAuthSystemException("Transient failure");
    ServiceNowAPIException retryable =
        ServiceNowAPIException.fromCause("An error occurred while authenticating.", sysEx);
    Assert.assertEquals("An error occurred while authenticating. Transient failure", retryable.getMessage());
    Assert.assertSame(sysEx, retryable.getCause());
    Assert.assertTrue(retryable.isErrorRetryable());

    OAuthProblemException problemEx = OAuthProblemException.error("invalid_grant", "Bad creds");
    ServiceNowAPIException nonRetryable =
        ServiceNowAPIException.fromCause("An error occurred while authenticating.", problemEx);
    Assert.assertEquals(
        "An error occurred while authenticating. " + problemEx.getMessage(),
        nonRetryable.getMessage());
    Assert.assertSame(problemEx, nonRetryable.getCause());
    Assert.assertFalse(nonRetryable.isErrorRetryable());
  }

  @Test
  public void testNonRetryable_alreadyNonRetryableExplicitly_returnsSameInstance() {
    IOException rootCause = new IOException("Connection refused");
    ServiceNowAPIException source =
        new ServiceNowAPIException("Error while connecting to ServiceNow. Connection refused", rootCause, null, false);

    ServiceNowAPIException result = ServiceNowAPIException.nonRetryable(source);

    Assert.assertSame(source, result);
    Assert.assertEquals(0, result.getSuppressed().length);
  }

  @Test
  public void testNonRetryableWithDefault_alreadyNonRetryableImplicitly_returnsSameInstance() {
    OAuthProblemException problemEx = OAuthProblemException.error("invalid_grant", "Bad creds");
    ServiceNowAPIException source =
        ServiceNowAPIException.fromCause("An error occurred while authenticating.", problemEx);

    ServiceNowAPIException result =
        ServiceNowAPIException.nonRetryableWithDefault("An error occurred while authenticating.", source);

    Assert.assertSame(source, result);
    Assert.assertFalse(result.isErrorRetryable());
    Assert.assertEquals(0, result.getSuppressed().length);
  }

  @Test
  public void testNonRetryable_alreadyNonRetryableWithDifferentMessage_createsNewWithSuppressed() {
    HttpResponse response = mockHttpResponse(500);
    ServiceNowAPIException source = new ServiceNowAPIException("Internal Server Error", response);

    ServiceNowAPIException result =
        ServiceNowAPIException.nonRetryable("Data Recovery failed for batch 0 to 100.", source);

    Assert.assertNotSame(source, result);
    Assert.assertEquals("Data Recovery failed for batch 0 to 100. Internal Server Error", result.getMessage());
    Assert.assertEquals(500, result.getStatusCode());
    Assert.assertFalse(result.isErrorRetryable());
    Assert.assertEquals(1, result.getSuppressed().length);
    Assert.assertSame(source, result.getSuppressed()[0]);
  }
}
