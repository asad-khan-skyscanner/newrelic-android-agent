/*
 * Copyright (c) 2022-present New Relic Corporation. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.newrelic.agent.android.instrumentation.okhttp3;

import java.io.IOException;

import okhttp3.MediaType;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;
import okio.Source;

/**
 * A {@link ResponseBody} wrapper that counts every byte as it is read from the underlying
 * source, without buffering the full payload. Supports payloads of arbitrary size — the
 * counter is a {@code long} (max ~9.2 × 10^18 bytes, ≈ 8.4 × 10^9 GB), so 10 GB payloads
 * are handled without overflow.
 *
 * <p><b>Memory overhead:</b> O(1). Only the first {@code captureLimit} bytes are held in a
 * buffer for optional error-body capture. The rest of the stream passes through without any
 * additional allocation.</p>
 *
 * <p><b>CPU overhead:</b> One {@code long} increment and one bounds-checked buffer copy
 * (bounded by {@code captureLimit}) per {@link okio.Source#read} call — negligible relative
 * to the I/O itself.</p>
 *
 * <p>When {@link #close()} is called, {@link OnCloseCallback#onClose(long, String)} fires
 * exactly once with the final byte count and the (optionally captured) first chunk.</p>
 */
public class CountingResponseBody extends ResponseBody {

    /**
     * Fired exactly once when this body is closed.
     *
     * @param bytesRead     Total bytes read through this body's source. This is the
     *                      decompressed application-layer byte count (OkHttp handles
     *                      transparent gzip decompression before bytes reach this source).
     * @param capturedChunk The first {@code captureLimit} bytes decoded as UTF-8, or an
     *                      empty string if capture was disabled or the body was empty.
     */
    public interface OnCloseCallback {
        void onClose(long bytesRead, String capturedChunk);
    }

    private final ResponseBody delegate;
    private final OnCloseCallback onCloseCallback;
    private final long captureLimit;
    private final Buffer captureBuffer;
    private final BufferedSource countingSource;

    // volatile: safe for single-writer / single-reader across a close() boundary
    private volatile long totalBytesRead = 0;
    private volatile boolean callbackFired = false;

    /**
     * @param delegate        the original {@link ResponseBody} to wrap
     * @param captureLimit    how many bytes to buffer for error-body text capture;
     *                        pass {@code 0} to disable capture entirely
     * @param onCloseCallback notified with the final byte count when the body is closed
     */
    public CountingResponseBody(ResponseBody delegate,
                                long captureLimit,
                                OnCloseCallback onCloseCallback) {
        this.delegate = delegate;
        this.onCloseCallback = onCloseCallback;
        this.captureLimit = captureLimit;
        this.captureBuffer = captureLimit > 0 ? new Buffer() : null;
        this.countingSource = Okio.buffer(new CountingSource(delegate.source()));
    }

    @Override
    public MediaType contentType() {
        return delegate.contentType();
    }

    /**
     * Returns the delegate's content-length header value, which is typically {@code -1} for
     * chunked or gzip-compressed responses. Use {@link #getBytesRead()} after the body is
     * fully consumed for the real count.
     */
    @Override
    public long contentLength() {
        return delegate.contentLength();
    }

    @Override
    public BufferedSource source() {
        return countingSource;
    }

    /**
     * Closes the underlying body and fires the {@link OnCloseCallback} exactly once.
     * Safe to call multiple times; subsequent calls are no-ops for the callback.
     */
    @Override
    public void close() {
        try {
            delegate.close();
        } finally {
            fireCallback();
        }
    }

    /** Returns total bytes read through this body's source so far. */
    public long getBytesRead() {
        return totalBytesRead;
    }

    private void fireCallback() {
        if (callbackFired || onCloseCallback == null) {
            return;
        }
        callbackFired = true;

        String captured = "";
        if (captureBuffer != null && captureBuffer.size() > 0) {
            try {
                // readUtf8() consumes the buffer — fine here since we're done with it.
                captured = captureBuffer.readUtf8();
            } catch (Exception ignored) {
            }
        }
        onCloseCallback.onClose(totalBytesRead, captured);
    }

    // -------------------------------------------------------------------------
    // Inner source — the only place bytes are counted
    // -------------------------------------------------------------------------

    private class CountingSource extends ForwardingSource {

        CountingSource(Source delegate) {
            super(delegate);
        }

        @Override
        public long read(Buffer sink, long byteCount) throws IOException {
            long bytesRead = super.read(sink, byteCount);
            if (bytesRead > 0) {
                totalBytesRead += bytesRead;

                // Optionally copy the just-appended bytes into the capture buffer.
                // The new bytes occupy the tail of sink: offset = sink.size() - bytesRead.
                if (captureBuffer != null && captureBuffer.size() < captureLimit) {
                    long toCopy = Math.min(bytesRead, captureLimit - captureBuffer.size());
                    sink.copyTo(captureBuffer, sink.size() - bytesRead, toCopy);
                }
            }
            return bytesRead;
        }
    }
}
