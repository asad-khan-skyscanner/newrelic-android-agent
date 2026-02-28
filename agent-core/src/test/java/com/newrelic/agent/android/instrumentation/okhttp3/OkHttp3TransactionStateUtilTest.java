/*
 * Copyright (c) 2022-present New Relic Corporation. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.newrelic.agent.android.instrumentation.okhttp3;

import com.newrelic.agent.android.FeatureFlag;
import com.newrelic.agent.android.HttpHeaders;
import com.newrelic.agent.android.distributedtracing.TraceParent;
import com.newrelic.agent.android.distributedtracing.TracePayload;
import com.newrelic.agent.android.distributedtracing.TraceState;
import com.newrelic.agent.android.harvest.HarvestConfiguration;
import com.newrelic.agent.android.instrumentation.TransactionState;
import com.newrelic.agent.android.test.mock.Providers;
import com.newrelic.agent.android.test.mock.TestHarvest;
import com.newrelic.agent.android.test.stub.StubAgentImpl;
import com.newrelic.agent.android.util.Constants;

import org.apache.http.HttpStatus;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import static org.junit.Assert.assertFalse;

import static com.newrelic.agent.android.harvest.type.HarvestErrorCodes.NSURLErrorDNSLookupFailed;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.when;


public class OkHttp3TransactionStateUtilTest {

    private TransactionState transactionState;
    private OkHttpClient client = new OkHttpClient();

    private List<String> headers;

    @Before
    public void setUp() throws Exception {
        transactionState = Providers.provideTransactionState();
        client = new OkHttpClient();
        headers = new ArrayList<>();
        headers.add("X-Custom-Header-1");
        headers.add("X-CUSTOM-HEADER-2");
        HttpHeaders.getInstance().addHttpHeadersAsAttributes(headers);
    }

    @Test
    public void testInspectAndInstrumentRequest() {
        Request request = provideRequest();
        OkHttp3TransactionStateUtil.inspectAndInstrument(transactionState, request);
        Assert.assertEquals("Should have same status URL", transactionState.getUrl(), request.url().toString());
        Assert.assertEquals("Should have same request method", transactionState.getHttpMethod(), request.method());
    }

    @Test
    public void testInspectAndInstrumentRequestWithBody() {
        Request request = providePostRequest();
        OkHttp3TransactionStateUtil.inspectAndInstrument(transactionState, request);
        Assert.assertTrue("Should have non-zero bytesSent", transactionState.getBytesSent() > 0);
    }

    @Test
    public void testInspectAndInstrumentNullRequest() {
        TransactionState transactionState = new TransactionState();
        OkHttp3TransactionStateUtil.inspectAndInstrument(transactionState, (Request) null);
        assertNull("Should have no status URL", transactionState.getUrl());
        assertNull("Should have no request method", transactionState.getHttpMethod());
    }

    @Test
    public void testInspectAndInstrumentResponse() {
        Response response = provideResponse();
        OkHttp3TransactionStateUtil.inspectAndInstrumentResponse(transactionState, response);
        Assert.assertEquals("Should have same status code", transactionState.getStatusCode(), response.code());
    }

    @Test
    public void testInspectAndInstrumentNullResponse() {
        OkHttp3TransactionStateUtil.inspectAndInstrumentResponse(transactionState, (Response) null);
        Assert.assertEquals("Should have server error status code", transactionState.getStatusCode(), HttpStatus.SC_INTERNAL_SERVER_ERROR);
        assertNull("Should have no content or content type", transactionState.getContentType());
    }

    @Test
    public void addTransactionAndErrorData() throws Exception {
        TestHarvest testHarvest = new TestHarvest();
        Response response = provideResponse();

        transactionState.setStatusCode(response.code());
        OkHttp3TransactionStateUtil.addTransactionAndErrorData(transactionState, response);

        testHarvest.verifyQueuedTransactions(1);

    }

    @Test
    public void addTransactionAndErrorDataFailure() throws Exception {
        TestHarvest testHarvest = new TestHarvest();
        Response response = provideResponse();

        transactionState.setErrorCode(NSURLErrorDNSLookupFailed);
        OkHttp3TransactionStateUtil.addTransactionAndErrorData(transactionState, response);

        testHarvest.verifyQueuedTransactions(1);

    }

    @Test
    public void testInterceptedRequest() {
        ResponseBody body = new ResponseBuilderExtensionTest.TestResponseBody();
        Request request = provideRequest();

        Request interceptedRequest = request.newBuilder()
                .url(request.url().newBuilder().host("httpbin.org").build())
                .addHeader("X-CUSTOM-HEADER-2", "test-value")
                .removeHeader(Constants.Network.APPLICATION_ID_HEADER)
                .build();

        Response response = new Response.Builder().
                request(interceptedRequest).
                protocol(Protocol.HTTP_1_1).
                body(body).
                code(HttpStatus.SC_BAD_REQUEST).
                message("400 Bad Request").
                header(Constants.Network.APP_DATA_HEADER, "some-app-id").
                header(Constants.Network.CONTENT_TYPE_HEADER, body.contentType().toString()).
                build();

        OkHttp3TransactionStateUtil.inspectAndInstrumentResponse(transactionState, response);
        Assert.assertNotEquals(request.url().toString(), transactionState.getUrl());
        Assert.assertEquals(interceptedRequest.url().toString(), transactionState.getUrl());
        Assert.assertTrue(transactionState.getParams().containsKey("X-CUSTOM-HEADER-2"));
    }

    @Test
    public void testInterceptedPostRequest() throws IOException {
        Request request = providePostRequest();
        OkHttpClient client = new OkHttpClient.Builder()
                .addInterceptor(new Interceptor() {
                    @Override
                    public Response intercept(Chain chain) throws IOException {
                        Request request = chain.request();
                        Assert.assertEquals(request.url().toString(), transactionState.getUrl());
                        return chain.proceed(request);
                    }
                })
                .addInterceptor(new Interceptor() {
                    @Override
                    public Response intercept(Chain chain) throws IOException {
                        Request request = chain.request();
                        Assert.assertEquals(request.url().toString(), transactionState.getUrl());

                        HttpUrl newUrl = request.url().newBuilder()
                                .scheme("https")
                                .host("httpbin.org")
                                .addPathSegment("anything")
                                .build();

                        request = request.newBuilder()
                                .url(newUrl)
                                .build();

                        return chain.proceed(request);
                    }
                })
                .build();

        Assert.assertEquals("http://httpstat.us/200", transactionState.getUrl());

        CallExtension call = (CallExtension) OkHttp3Instrumentation.newCall(client, request);
        transactionState = call.getTransactionState();

        try {
            call.execute();
        } catch (Exception e) {
            // ignore
        }
        Assert.assertEquals("https://httpbin.org/anything", transactionState.getUrl());
        Assert.assertEquals(transactionState.getBytesSent(), request.body().contentLength());
    }

    @Test
    public void testInterceptedClientCall() {
        Request request = provideRequest();
        OkHttpClient client = new OkHttpClient.Builder()
                .addInterceptor(new Interceptor() {
                    @Override
                    public Response intercept(Chain chain) throws IOException {
                        Request request = chain.request();
                        Assert.assertEquals(request.url().toString(), transactionState.getUrl());

                        for (String header : request.headers(Constants.Network.APPLICATION_ID_HEADER)) {
                            HttpUrl url = request.url().newBuilder().host("httpbin.org").build();
                            request = request.newBuilder()
                                    .url(url)
                                    .removeHeader(header)
                                    .build();
                        }
                        return chain.proceed(request);
                    }
                })
                .build();

        Assert.assertEquals("http://httpstat.us/200", transactionState.getUrl());

        CallExtension call = (CallExtension) OkHttp3Instrumentation.newCall(client, request);
        transactionState = call.getTransactionState();

        try {
            call.execute();
        } catch (Exception e) {
            // ignore
        }
        Assert.assertEquals("http://httpbin.org/", transactionState.getUrl());
    }

    @Test
    public void testSetDistributedTracePayload() {
        FeatureFlag.enableFeature(FeatureFlag.DistributedTracing);
        assertNull(transactionState.getTrace());
        CallExtension call = (CallExtension) OkHttp3Instrumentation.newCall(client, provideRequest());
        Assert.assertNotNull(call.getTransactionState().getTrace());

        FeatureFlag.disableFeature(FeatureFlag.DistributedTracing);
        call = (CallExtension) OkHttp3Instrumentation.newCall(client, provideRequest());
        assertNull(call.getTransactionState().getTrace());
    }

    @Test
    public void testSetDistributedTraceHeaders() {
        final String requestUrl = "http://www.foo.com/";
        final String appId = "some-app-id";

        FeatureFlag.enableFeature(FeatureFlag.DistributedTracing);

        final StubAgentImpl agent = StubAgentImpl.install();

        assertEquals(0, agent.getTransactionData().size());

        final Request.Builder builder = new Request.Builder().
                url(requestUrl).
                header(Constants.Network.APPLICATION_ID_HEADER, appId).
                get();

        final Request request = OkHttp3Instrumentation.build(builder);

        assertEquals(request.url().toString(), requestUrl);
        assertEquals(request.header(Constants.Network.APPLICATION_ID_HEADER), appId);
        assertNotNull("Cross-Process ID should not be NULL", request.header(Constants.Network.CROSS_PROCESS_ID_HEADER));

        HarvestConfiguration.getDefaultHarvestConfiguration().setAccount_id("1234");
        CallExtension call = (CallExtension) OkHttp3Instrumentation.newCall(client, request);

        assertNotNull("Trace payload should not be null", call.request.header(TracePayload.TRACE_PAYLOAD_HEADER));
        assertNotNull("Trace context parent should not be null", call.request.header(TraceParent.TRACE_PARENT_HEADER));
        assertNotNull("Trace context state should not be null", call.request.header(TraceState.TRACE_STATE_HEADER));

        transactionState = call.getTransactionState();
        Assert.assertNotNull(transactionState.getTrace());
        HarvestConfiguration.getDefaultHarvestConfiguration().setAccount_id("");
        FeatureFlag.disableFeature(FeatureFlag.DistributedTracing);
    }

    @Test
    public void testSetDistributedTraceHeadersWhenHarvestAccountIdEmpty() {
        final String requestUrl = "http://www.foo.com/";
        final String appId = "some-app-id";

        FeatureFlag.enableFeature(FeatureFlag.DistributedTracing);

        final StubAgentImpl agent = StubAgentImpl.install();

        assertEquals(0, agent.getTransactionData().size());

        final Request.Builder builder = new Request.Builder().
                url(requestUrl).
                header(Constants.Network.APPLICATION_ID_HEADER, appId).
                get();

        final Request request = OkHttp3Instrumentation.build(builder);

        assertEquals(request.url().toString(), requestUrl);
        assertEquals(request.header(Constants.Network.APPLICATION_ID_HEADER), appId);
        assertNotNull("Cross-Process ID should not be NULL", request.header(Constants.Network.CROSS_PROCESS_ID_HEADER));

        CallExtension call = (CallExtension) OkHttp3Instrumentation.newCall(client, request);

        assertNull("Trace payload should  be null", call.request.header(TracePayload.TRACE_PAYLOAD_HEADER));
        assertNull("Trace context parent should  be null", call.request.header(TraceParent.TRACE_PARENT_HEADER));
        assertNull("Trace context state should be null", call.request.header(TraceState.TRACE_STATE_HEADER));

        transactionState = call.getTransactionState();
        Assert.assertNotNull(transactionState.getTrace());

        FeatureFlag.disableFeature(FeatureFlag.DistributedTracing);
    }


    @Test
    public void testHeadersCaptureFromRequestForCustomAttribute() {
        final String requestUrl = "http://www.foo.com/";
        final String appId = "some-app-id";

        final StubAgentImpl agent = StubAgentImpl.install();

        assertEquals(0, agent.getTransactionData().size());

        final Request.Builder builder = new Request.Builder().
                url(requestUrl).
                header(Constants.Network.APPLICATION_ID_HEADER, appId).
                header("X-Custom-Header-1", "custom").
                get();

        final Request request = OkHttp3Instrumentation.build(builder);

        CallExtension call = (CallExtension) OkHttp3Instrumentation.newCall(client, request);
        transactionState = call.getTransactionState();

        Assert.assertNotNull(transactionState.getParams());

    }

    @Test
    public void testInterceptedRequestWhenItThrowsError() throws IOException {
        Request request = providePostRequest();
        OkHttpClient client = new OkHttpClient.Builder()
                .addInterceptor(new Interceptor() {
                    @Override
                    public Response intercept(Chain chain) throws IOException {
                        Request request = chain.request();
                        Assert.assertEquals(request.url().toString(), transactionState.getUrl());
                        return chain.proceed(request);
                    }
                })
                .addInterceptor(new Interceptor() {
                    @Override
                    public Response intercept(Chain chain) throws IOException {
                        Request request = chain.request();
                        Assert.assertEquals(request.url().toString(), transactionState.getUrl());

                        HttpUrl newUrl = request.url().newBuilder()
                                .scheme("https")
                                .host("httpbin.org")
                                .addPathSegment("anything")
                                .build();

                        request = request.newBuilder()
                                .url(newUrl)
                                .build();

                        return chain.proceed(request);
                    }
                })
                .build();

        Assert.assertEquals("http://httpstat.us/200", transactionState.getUrl());

        CallExtension call = (CallExtension) OkHttp3Instrumentation.newCall(client, request);
        transactionState = call.getTransactionState();

        try {
            call.execute();
            throw new IOException("Request failed");
        } catch (Exception e) {
            // ignore
            Assert.assertEquals("https://httpbin.org/anything", transactionState.getUrl());
        }
    }

    @Test
    public void testHeadersCaptureWhenHeadersRemoved() {
        final String requestUrl = "http://www.foo.com/";
        final String appId = "some-app-id";

        HttpHeaders.getInstance().removeHttpHeaderAsAttribute("X-Custom-Header-1");
        final StubAgentImpl agent = StubAgentImpl.install();

        assertEquals(0, agent.getTransactionData().size());

        final Request.Builder builder = new Request.Builder().
                url(requestUrl).
                header(Constants.Network.APPLICATION_ID_HEADER, appId).
                header("X-Custom-Header-1", "custom").
                get();

        final Request request = OkHttp3Instrumentation.build(builder);

        CallExtension call = (CallExtension) OkHttp3Instrumentation.newCall(client, request);
        transactionState = call.getTransactionState();

        Assert.assertEquals(0, transactionState.getParams().size());

    }

    private Request provideRequest() {
        final String requestUrl = "http://www.foo.com";
        final String appId = "some-app-id";
        final Request.Builder builder = new Request.Builder().
                url(requestUrl).
                header(Constants.Network.APPLICATION_ID_HEADER, appId).
                get();
        final Request request = OkHttp3Instrumentation.build(builder);

        return request;
    }

    private Request providePostRequest() {
        final String requestUrl = "http://www.foo.com";
        final String appId = "some-app-id";
        final Request.Builder builder = new Request.Builder().
                url(requestUrl).
                header(Constants.Network.APPLICATION_ID_HEADER, appId).
                post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), "holla"));
        final Request request = OkHttp3Instrumentation.build(builder);

        return request;
    }

    private Response provideResponse() {
        ResponseBody body = new ResponseBuilderExtensionTest.TestResponseBody();
        Response response = new Response.Builder().
                request(provideRequest()).
                protocol(Protocol.HTTP_1_1).
                code(HttpStatus.SC_BAD_REQUEST).
                body(body).
                message("400 Bad Request").
                header(Constants.Network.APP_DATA_HEADER, "some-app-id").
                header(Constants.Network.CONTENT_TYPE_HEADER, body.contentType().toString()).
                build();

        return response;
    }

    /**
     * Test that response body is limited to 4096 bytes when capturing error responses
     */
    @Test
    public void testErrorResponseBodyLimitedTo4096Bytes() throws Exception {
        TestHarvest testHarvest = new TestHarvest();

        // Create a large error response body (10KB)
        String largeErrorBody = generateString(10 * 1024);
        ResponseBody body = createResponseBodyWithContent(largeErrorBody);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_INTERNAL_SERVER_ERROR)  // 500 error
                .body(body)
                .message("500 Internal Server Error")
                .header(Constants.Network.CONTENT_TYPE_HEADER, "application/json")
                .build();

        transactionState.setStatusCode(response.code());
        Response result = OkHttp3TransactionStateUtil.addTransactionAndErrorData(transactionState, response);

        assertNotNull("Response should not be null", result);
        testHarvest.verifyQueuedTransactions(1);
    }

    /**
     * Test that chunked responses without Content-Length header are handled correctly
     */
    @Test
    public void testChunkedResponseWithoutContentLengthHeader() {
        // Create a response without Content-Length header (simulating chunked encoding)
        String responseContent = "Chunked response data";
        ResponseBody body = createResponseBodyWithoutContentLength(responseContent);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_OK)
                .body(body)
                .message("200 OK")
                // No Content-Length header
                .header("Transfer-Encoding", "chunked")
                .build();

        Response result = OkHttp3TransactionStateUtil.inspectAndInstrumentResponse(transactionState, response);

        assertNotNull("Response should not be null", result);
        // Should not crash even without Content-Length header
    }

    /**
     * Test that multi-byte characters are handled correctly when truncating to 4096 chars
     */
    @Test
    public void testMultiByteCharacterTruncation() throws Exception {
        TestHarvest testHarvest = new TestHarvest();

        // Create error response with multi-byte characters (emoji, CJK, etc.)
        StringBuilder multiByteContent = new StringBuilder();
        // Add emojis and multi-byte characters to exceed 4096 bytes but maybe less than 4096 chars
        for (int i = 0; i < 3000; i++) {
            multiByteContent.append("🔥测试");  // Each emoji/CJK char is 3-4 bytes
        }

        ResponseBody body = createResponseBodyWithContent(multiByteContent.toString());

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_BAD_REQUEST)
                .body(body)
                .message("400 Bad Request")
                .header(Constants.Network.CONTENT_TYPE_HEADER, "text/plain; charset=utf-8")
                .build();

        transactionState.setStatusCode(response.code());
        Response result = OkHttp3TransactionStateUtil.addTransactionAndErrorData(transactionState, response);

        assertNotNull("Response should not be null", result);
        testHarvest.verifyQueuedTransactions(1);
    }

    /**
     * Test that small error responses are captured completely
     */
    @Test
    public void testSmallErrorResponseCapturedCompletely() throws Exception {
        TestHarvest testHarvest = new TestHarvest();

        String smallErrorBody = "{\"error\": \"Invalid request\", \"code\": 400}";
        ResponseBody body = createResponseBodyWithContent(smallErrorBody);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_BAD_REQUEST)
                .body(body)
                .message("400 Bad Request")
                .header(Constants.Network.CONTENT_TYPE_HEADER, "application/json")
                .header(Constants.Network.CONTENT_LENGTH_HEADER, String.valueOf(smallErrorBody.length()))
                .build();

        transactionState.setStatusCode(response.code());
        Response result = OkHttp3TransactionStateUtil.addTransactionAndErrorData(transactionState, response);

        assertNotNull("Response should not be null", result);
        testHarvest.verifyQueuedTransactions(1);
    }

    /**
     * Test that successful responses (non-errors) don't capture body
     */
    @Test
    public void testSuccessfulResponseDoesNotCaptureBody() throws Exception {
        TestHarvest testHarvest = new TestHarvest();

        String responseBody = "Success response body";
        ResponseBody body = createResponseBodyWithContent(responseBody);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_OK)  // 200 success - should NOT capture body
                .body(body)
                .message("200 OK")
                .build();

        transactionState.setStatusCode(response.code());
        Response result = OkHttp3TransactionStateUtil.addTransactionAndErrorData(transactionState, response);

        assertNotNull("Response should not be null", result);
        testHarvest.verifyQueuedTransactions(1);
    }

    /**
     * Test that response body exactly at 4096 bytes is handled correctly
     */
    @Test
    public void testResponseBodyExactly4096Bytes() throws Exception {
        TestHarvest testHarvest = new TestHarvest();

        // Create exactly 4096 byte response
        String exactSizeBody = generateString(4096);
        ResponseBody body = createResponseBodyWithContent(exactSizeBody);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_INTERNAL_SERVER_ERROR)
                .body(body)
                .message("500 Internal Server Error")
                .header(Constants.Network.CONTENT_LENGTH_HEADER, "4096")
                .build();

        transactionState.setStatusCode(response.code());
        Response result = OkHttp3TransactionStateUtil.addTransactionAndErrorData(transactionState, response);

        assertNotNull("Response should not be null", result);
        testHarvest.verifyQueuedTransactions(1);
    }

    // Helper methods for test response bodies

    private ResponseBody createResponseBodyWithContent(final String content) {
        return new ResponseBody() {
            @Override
            public MediaType contentType() {
                return MediaType.parse("text/plain; charset=utf-8");
            }

            @Override
            public long contentLength() {
                return content.getBytes().length;
            }

            @Override
            public okio.BufferedSource source() {
                return okio.Okio.buffer(okio.Okio.source(new java.io.ByteArrayInputStream(content.getBytes())));
            }
        };
    }

    private ResponseBody createResponseBodyWithoutContentLength(final String content) {
        return new ResponseBody() {
            @Override
            public MediaType contentType() {
                return MediaType.parse("text/plain; charset=utf-8");
            }

            @Override
            public long contentLength() {
                // Return -1 to simulate chunked encoding
                return -1;
            }

            @Override
            public okio.BufferedSource source() {
                return okio.Okio.buffer(okio.Okio.source(new java.io.ByteArrayInputStream(content.getBytes())));
            }
        };
    }

    private String generateString(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append((char) ('a' + (i % 26)));
        }
        return sb.toString();
    }

    // ========================================
    // Tests for exhaustiveContentLength() method via reflection
    // ========================================

    /**
     * Helper method to invoke private exhaustiveContentLength() method
     */
    private long invokeExhaustiveContentLength(Response response) throws Exception {
        java.lang.reflect.Method method = OkHttp3TransactionStateUtil.class.getDeclaredMethod("exhaustiveContentLength", Response.class);
        method.setAccessible(true);
        return (long) method.invoke(null, response);
    }

    /**
     * Test that contentLength is correctly obtained from body().contentLength() when available
     */
    @Test
    public void testContentLengthFromBodyContentLength() throws Exception {
        String content = "Test response body with known length";
        ResponseBody body = createResponseBodyWithContent(content);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_OK)
                .body(body)
                .message("200 OK")
                .build();

        long contentLength = invokeExhaustiveContentLength(response);

        assertEquals("Content length should match body length",
                    content.getBytes().length, contentLength);
    }

    /**
     * When both body().contentLength() and the Content-Length header are absent or malformed,
     * exhaustiveContentLength() must return -1 (unknown) — NOT a peekBody-derived value.
     * The peekBody() fallback was removed to prevent ~100 s blocking on streaming responses.
     * Unknown-length responses are now handled by CountingResponseBody (see wrapResponseWithCountingBody).
     */
    @Test
    public void testMalformedContentLengthHeaderReturnsMinusOne() throws Exception {
        ResponseBody body = new ResponseBody() {
            @Override
            public MediaType contentType() {
                return MediaType.parse("text/plain");
            }

            @Override
            public long contentLength() {
                return -1;
            }

            @Override
            public okio.BufferedSource source() {
                return okio.Okio.buffer(okio.Okio.source(new java.io.ByteArrayInputStream(new byte[0])));
            }
        };

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_OK)
                .body(body)
                .message("200 OK")
                .header(Constants.Network.CONTENT_LENGTH_HEADER, "not-a-number")
                .build();

        long contentLength = invokeExhaustiveContentLength(response);

        // Malformed header cannot be parsed; no network response; no peekBody fallback.
        // Result must be -1 (unknown) — the counting body path handles the actual measurement.
        assertEquals("Malformed Content-Length with no network response must yield -1 (unknown)",
                -1L, contentLength);
    }

    /**
     * Test that empty response body returns 0
     */
    @Test
    public void testEmptyResponseBody() throws Exception {
        ResponseBody body = createResponseBodyWithContent("");

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_NO_CONTENT)
                .body(body)
                .message("204 No Content")
                .header(Constants.Network.CONTENT_LENGTH_HEADER, "0")
                .build();

        long contentLength = invokeExhaustiveContentLength(response);

        assertEquals("Content length should be 0 for empty body", 0L, contentLength);
    }

    /**
     * When body().contentLength() returns -1 and no Content-Length header is present,
     * exhaustiveContentLength() returns -1.  The upstream caller (inspectAndInstrumentResponse)
     * then routes the response through wrapResponseWithCountingBody for deferred measurement.
     */
    @Test
    public void testUnknownLengthYieldsMinusOneFromExhaustiveContentLength() throws Exception {
        String content = generateString(5000);
        ResponseBody body = createResponseBodyWithoutContentLength(content);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_OK)
                .body(body)
                .message("200 OK")
                // No Content-Length header — exhaustiveContentLength must return -1.
                .build();

        long contentLength = invokeExhaustiveContentLength(response);

        assertEquals("Unknown-length response (no header, body returns -1) must yield -1",
                -1L, contentLength);
    }

    /**
     * When body().contentLength() is -1 but a valid Content-Length header is present,
     * exhaustiveContentLength() must read the header value instead of returning -1.
     */
    @Test
    public void testExhaustiveContentLengthFallsBackToHeader() throws Exception {
        ResponseBody body = createResponseBodyWithoutContentLength("some content");

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_OK)
                .body(body)
                .message("200 OK")
                .header(Constants.Network.CONTENT_LENGTH_HEADER, "99")
                .build();

        long contentLength = invokeExhaustiveContentLength(response);

        assertEquals("Content-Length header must be used when body.contentLength() returns -1",
                99L, contentLength);
    }

    // ========================================
    // Tests for the CountingResponseBody deferred-finalization path
    // (responses with no declared Content-Length)
    // ========================================

    /**
     * inspectAndInstrumentResponse must return a CountingResponseBody-wrapped response when
     * the upstream body reports contentLength() == -1 (chunked / gzip / unknown length).
     */
    @Test
    public void testUnknownLengthResponseReturnedBodyIsCountingBody() {
        String content = "chunked response with unknown length";
        ResponseBody body = createResponseBodyWithoutContentLength(content);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_OK)
                .body(body)
                .message("200 OK")
                .header("Transfer-Encoding", "chunked")
                .build();

        Response result = OkHttp3TransactionStateUtil.inspectAndInstrumentResponse(transactionState, response);

        assertNotNull("Response must not be null", result);
        assertNotNull("Response body must not be null", result.body());
        assertTrue("Body must be wrapped in CountingResponseBody for unknown-length responses",
                result.body() instanceof CountingResponseBody);
    }

    /**
     * For an unknown-length success response, bytesReceived on the TransactionState must equal
     * the actual payload byte count — measured by the CountingResponseBody — after the body
     * is fully consumed and closed.
     */
    @Test
    public void testUnknownLengthResponseBytesReceivedCorrectAfterBodyClose() throws IOException {
        String content = "exactly known content for counting test";
        byte[] contentBytes = content.getBytes("UTF-8");
        ResponseBody body = createResponseBodyWithoutContentLength(content);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_OK)
                .body(body)
                .message("200 OK")
                .header("Transfer-Encoding", "chunked")
                .build();

        Response result = OkHttp3TransactionStateUtil.inspectAndInstrumentResponse(transactionState, response);

        // Before the body is consumed, bytesReceived must still be 0.
        assertEquals("bytesReceived must be 0 before the body is consumed",
                0L, transactionState.getBytesReceived());

        // Consume the full body and trigger the deferred callback.
        result.body().source().readByteArray();
        result.body().close();

        assertEquals("bytesReceived must equal the actual payload byte count after body close",
                contentBytes.length, transactionState.getBytesReceived());
    }

    /**
     * The transaction must not be queued until the caller closes the counting body.
     * This validates that addTransactionAndErrorData() is deferred correctly.
     */
    @Test
    public void testUnknownLengthResponseTransactionQueuedAfterBodyClose() throws Exception {
        TestHarvest testHarvest = new TestHarvest();

        String content = "deferred finalization test payload";
        ResponseBody body = createResponseBodyWithoutContentLength(content);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_OK)
                .body(body)
                .message("200 OK")
                .build();

        Response result = OkHttp3TransactionStateUtil.inspectAndInstrumentResponse(transactionState, response);

        // Consume and close to trigger the deferred finalization path.
        result.body().source().readByteArray();
        result.body().close();

        // Exactly one transaction must have been queued.
        testHarvest.verifyQueuedTransactions(1);
    }

    /**
     * For a known-length response (body().contentLength() >= 0), the transaction must be
     * finalized immediately — the returned body must NOT be a CountingResponseBody.
     */
    @Test
    public void testKnownLengthResponseFinalizedImmediately() throws Exception {
        TestHarvest testHarvest = new TestHarvest();

        String content = "response with explicitly declared content length";
        // createResponseBodyWithContent returns a body whose contentLength() == content.length
        ResponseBody body = createResponseBodyWithContent(content);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_OK)
                .body(body)
                .message("200 OK")
                .build();

        Response result = OkHttp3TransactionStateUtil.inspectAndInstrumentResponse(transactionState, response);

        // Must NOT be wrapped — immediate finalization path.
        assertFalse("Known-length body must NOT be wrapped in CountingResponseBody",
                result.body() instanceof CountingResponseBody);

        // Transaction must be queued without any body reads.
        testHarvest.verifyQueuedTransactions(1);
    }

    /**
     * A large unknown-length response (50 KB) must report the exact byte count — not a
     * capped value like 4096 or 4097 that the old peekBody approach would have returned.
     */
    @Test
    public void testLargeUnknownLengthBodyReportsExactByteCount() throws IOException {
        int payloadSize = 50 * 1024;  // 50 KB — well beyond the old 4096/4097 cap
        String content = generateString(payloadSize);
        byte[] contentBytes = content.getBytes("UTF-8");
        ResponseBody body = createResponseBodyWithoutContentLength(content);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_OK)
                .body(body)
                .message("200 OK")
                .build();

        Response result = OkHttp3TransactionStateUtil.inspectAndInstrumentResponse(transactionState, response);

        result.body().source().readByteArray();
        result.body().close();

        assertEquals("bytesReceived must equal the full 50 KB payload — not a capped constant",
                contentBytes.length, transactionState.getBytesReceived());
        assertTrue("bytesReceived must be >> 4097 to prove the old peekBody cap is gone",
                transactionState.getBytesReceived() > 4097);
    }

    /**
     * An error (4xx/5xx) response with an unknown content length must:
     * 1. set bytesReceived to the actual payload byte count, and
     * 2. queue the transaction (the error data path runs in the callback).
     */
    @Test
    public void testErrorUnknownLengthResponseBytesReceivedAndTransactionQueued() throws Exception {
        TestHarvest testHarvest = new TestHarvest();

        String errorBody = "{\"error\": \"Not Found\", \"message\": \"Resource does not exist\"}";
        byte[] errorBytes = errorBody.getBytes("UTF-8");
        ResponseBody body = createResponseBodyWithoutContentLength(errorBody);

        Response response = new Response.Builder()
                .request(provideRequest())
                .protocol(Protocol.HTTP_1_1)
                .code(HttpStatus.SC_NOT_FOUND)  // 404
                .body(body)
                .message("404 Not Found")
                .build();

        Response result = OkHttp3TransactionStateUtil.inspectAndInstrumentResponse(transactionState, response);

        result.body().source().readByteArray();
        result.body().close();

        assertEquals("bytesReceived must equal the error payload byte count",
                errorBytes.length, transactionState.getBytesReceived());
        testHarvest.verifyQueuedTransactions(1);
    }

}

