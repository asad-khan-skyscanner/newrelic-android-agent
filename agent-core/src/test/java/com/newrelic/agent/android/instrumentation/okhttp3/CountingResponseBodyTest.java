/*
 * Copyright (c) 2022-present New Relic Corporation. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.newrelic.agent.android.instrumentation.okhttp3;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.MediaType;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.Okio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for {@link CountingResponseBody}.
 *
 * <p>These tests exercise the counting body in isolation — no OkHttp network activity.
 * All bodies are constructed from in-memory byte arrays so tests run entirely on the JVM
 * with no I/O dependencies.</p>
 */
public class CountingResponseBodyTest {

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** Returns a deterministic payload of {@code size} ASCII bytes (a–z cycling). */
    private static byte[] asciiBytes(int size) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) {
            b[i] = (byte) ('a' + (i % 26));
        }
        return b;
    }

    /** Wraps {@code data} in a ResponseBody whose {@code contentLength()} returns {@code -1}
     *  (simulating a chunked or gzip-compressed response with no declared length). */
    private static ResponseBody unknownLengthBody(final byte[] data) {
        return new ResponseBody() {
            @Override public MediaType contentType() { return JSON; }
            @Override public long contentLength()    { return -1; }
            @Override public BufferedSource source() {
                return Okio.buffer(Okio.source(new ByteArrayInputStream(data)));
            }
        };
    }

    /** Wraps {@code data} in a ResponseBody whose {@code contentLength()} returns the exact size. */
    private static ResponseBody knownLengthBody(final byte[] data) {
        return new ResponseBody() {
            @Override public MediaType contentType() { return JSON; }
            @Override public long contentLength()    { return data.length; }
            @Override public BufferedSource source() {
                return Okio.buffer(Okio.source(new ByteArrayInputStream(data)));
            }
        };
    }

    /** Reads every byte from {@code body}, then closes it. */
    private static void consumeAndClose(CountingResponseBody body) throws IOException {
        body.source().readByteArray();
        body.close();
    }

    // -------------------------------------------------------------------------
    // Byte counting — correctness
    // -------------------------------------------------------------------------

    @Test
    public void countsBytesForSmallBody() throws IOException {
        byte[] payload = asciiBytes(42);
        AtomicLong reported = new AtomicLong(-1);

        CountingResponseBody body = new CountingResponseBody(
                unknownLengthBody(payload), 0,
                (bytesRead, chunk) -> reported.set(bytesRead));

        consumeAndClose(body);

        assertEquals("small body: byte count must match payload size", 42L, reported.get());
    }

    @Test
    public void countsBytesForLargeBody() throws IOException {
        byte[] payload = asciiBytes(100 * 1024);  // 100 KB
        AtomicLong reported = new AtomicLong(-1);

        CountingResponseBody body = new CountingResponseBody(
                unknownLengthBody(payload), 0,
                (bytesRead, chunk) -> reported.set(bytesRead));

        consumeAndClose(body);

        assertEquals("large body (100 KB): byte count must match payload size",
                100 * 1024L, reported.get());
    }

    @Test
    public void countsBytesForEmptyBody() throws IOException {
        AtomicLong reported = new AtomicLong(-1);

        CountingResponseBody body = new CountingResponseBody(
                unknownLengthBody(new byte[0]), 0,
                (bytesRead, chunk) -> reported.set(bytesRead));

        consumeAndClose(body);

        assertEquals("empty body: byte count must be 0", 0L, reported.get());
    }

    @Test
    public void getBytesReadReflectsCurrentProgressBeforeClose() throws IOException {
        byte[] payload = asciiBytes(1024);

        CountingResponseBody body = new CountingResponseBody(
                unknownLengthBody(payload), 0, (b, c) -> {});

        // Trigger at least one read from the underlying CountingSource.
        // Note: okio's outer BufferedSource may pre-fetch a full internal segment (up to 8192
        // bytes), so the counter can advance to the full payload size on the very first call.
        // We only assert that getBytesRead() is strictly positive and within the payload range.
        body.source().read(new Buffer(), 256);

        long mid = body.getBytesRead();
        assertTrue("mid-stream count must be > 0 after at least one read", mid > 0);
        assertTrue("mid-stream count must not exceed the payload size",
                mid <= payload.length);

        // After consuming the rest the final count must equal the full payload size.
        consumeAndClose(body);
        assertEquals("final count must equal payload size", 1024L, body.getBytesRead());
    }

    // -------------------------------------------------------------------------
    // Callback idempotency
    // -------------------------------------------------------------------------

    @Test
    public void callbackFiresExactlyOnceOnDoubleClose() throws IOException {
        AtomicInteger callCount = new AtomicInteger(0);

        CountingResponseBody body = new CountingResponseBody(
                unknownLengthBody(asciiBytes(10)), 0,
                (bytesRead, chunk) -> callCount.incrementAndGet());

        body.source().readByteArray();
        body.close();
        body.close();   // second close must not fire the callback again

        assertEquals("callback must fire exactly once regardless of close() call count",
                1, callCount.get());
    }

    @Test
    public void callbackReportsCorrectCountOnFirstCloseAfterPartialRead() throws IOException {
        // Close without consuming everything — bytes actually read are still reported.
        // okio's outer BufferedSource pre-fetches in segments (up to 8192 bytes), so the
        // counter may reflect more bytes than the single read(sink, 200) requested.
        // We only assert that the callback fires with a non-negative count within the payload.
        byte[] payload = asciiBytes(500);
        AtomicLong reported = new AtomicLong(-1);

        CountingResponseBody body = new CountingResponseBody(
                unknownLengthBody(payload), 0,
                (bytesRead, chunk) -> reported.set(bytesRead));

        body.source().read(new Buffer(), 200);
        body.close();   // close before exhausting the stream

        assertTrue("reported count must be >= 0", reported.get() >= 0);
        assertTrue("reported count must not exceed the payload size",
                reported.get() <= payload.length);
    }

    // -------------------------------------------------------------------------
    // Capture buffer — disabled path
    // -------------------------------------------------------------------------

    @Test
    public void captureDisabledWhenLimitIsZero() throws IOException {
        AtomicReference<String> capturedRef = new AtomicReference<>(null);

        CountingResponseBody body = new CountingResponseBody(
                unknownLengthBody(asciiBytes(100)), 0,
                (bytesRead, chunk) -> capturedRef.set(chunk));

        consumeAndClose(body);

        assertEquals("capturedChunk must be empty string when captureLimit=0", "",
                capturedRef.get());
    }

    // -------------------------------------------------------------------------
    // Capture buffer — enabled path
    // -------------------------------------------------------------------------

    @Test
    public void captureBufferHoldsFirstNBytesOfBody() throws IOException {
        // Use a payload where the first 10 bytes are predictable ASCII.
        byte[] prefix = "ABCDEFGHIJ".getBytes(StandardCharsets.UTF_8);
        byte[] rest   = asciiBytes(100);
        byte[] payload = new byte[prefix.length + rest.length];
        System.arraycopy(prefix, 0, payload, 0, prefix.length);
        System.arraycopy(rest,   0, payload, prefix.length, rest.length);

        AtomicReference<String> capturedRef = new AtomicReference<>();

        CountingResponseBody body = new CountingResponseBody(
                unknownLengthBody(payload), 10 /* captureLimit */,
                (bytesRead, chunk) -> capturedRef.set(chunk));

        consumeAndClose(body);

        assertEquals("capturedChunk must contain exactly the first 10 bytes",
                "ABCDEFGHIJ", capturedRef.get());
    }

    @Test
    public void captureBufferNeverExceedsCaptureLimit() throws IOException {
        byte[] payload = asciiBytes(50 * 1024);  // 50 KB
        final long captureLimit = 4096L;
        AtomicReference<String> capturedRef = new AtomicReference<>();

        CountingResponseBody body = new CountingResponseBody(
                unknownLengthBody(payload), captureLimit,
                (bytesRead, chunk) -> capturedRef.set(chunk));

        consumeAndClose(body);

        assertNotNull("capturedChunk must not be null when captureLimit > 0", capturedRef.get());
        assertTrue(
                "capturedChunk length must not exceed captureLimit (" + captureLimit + " chars)",
                capturedRef.get().length() <= captureLimit);
    }

    @Test
    public void captureBufferHandlesBodySmallerThanLimit() throws IOException {
        String content = "short response";
        byte[] payload = content.getBytes(StandardCharsets.UTF_8);
        AtomicReference<String> capturedRef = new AtomicReference<>();

        CountingResponseBody body = new CountingResponseBody(
                unknownLengthBody(payload), 4096 /* captureLimit */,
                (bytesRead, chunk) -> capturedRef.set(chunk));

        consumeAndClose(body);

        assertEquals("entire short body should be captured when it is smaller than captureLimit",
                content, capturedRef.get());
    }

    @Test
    public void byteCountAndCaptureAreBothCorrectSimultaneously() throws IOException {
        String content = "Hello, New Relic!";
        byte[] payload = content.getBytes(StandardCharsets.UTF_8);
        AtomicLong reportedBytes = new AtomicLong(-1);
        AtomicReference<String> capturedRef = new AtomicReference<>();

        CountingResponseBody body = new CountingResponseBody(
                unknownLengthBody(payload), 4096,
                (bytesRead, chunk) -> {
                    reportedBytes.set(bytesRead);
                    capturedRef.set(chunk);
                });

        consumeAndClose(body);

        assertEquals("byte count must match payload length", payload.length, reportedBytes.get());
        assertEquals("captured chunk must match full payload (within capture limit)", content,
                capturedRef.get());
    }

    // -------------------------------------------------------------------------
    // Delegation — contentType / contentLength
    // -------------------------------------------------------------------------

    @Test
    public void contentTypeDelegatesToWrappedBody() {
        CountingResponseBody counting = new CountingResponseBody(
                unknownLengthBody(asciiBytes(1)), 0, (b, c) -> {});

        assertEquals("contentType() must delegate to the wrapped body", JSON,
                counting.contentType());
    }

    @Test
    public void contentLengthReturnsMinusOneForUnknownLengthBody() {
        CountingResponseBody counting = new CountingResponseBody(
                unknownLengthBody(asciiBytes(1)), 0, (b, c) -> {});

        assertEquals("contentLength() must return -1 for unknown-length body", -1L,
                counting.contentLength());
    }

    @Test
    public void contentLengthDelegatesForKnownLengthBody() {
        CountingResponseBody counting = new CountingResponseBody(
                knownLengthBody(asciiBytes(123)), 0, (b, c) -> {});

        assertEquals("contentLength() must delegate the known length from the wrapped body",
                123L, counting.contentLength());
    }
}
