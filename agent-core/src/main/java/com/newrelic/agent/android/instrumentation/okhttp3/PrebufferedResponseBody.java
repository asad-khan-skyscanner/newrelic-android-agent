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

public class PrebufferedResponseBody extends ResponseBody {
    private final ResponseBody impl;
    private final BufferedSource source;
    private final long contentLength;

    public PrebufferedResponseBody(ResponseBody impl) {
        BufferedSource source = impl.source();

        if (impl.contentLength() == -1) {
            final Buffer buffer = new Buffer();
            try {
                source.readAll(buffer);
                source = buffer;
            } catch (IOException e) {
                e.printStackTrace();
            }
        }

        this.impl = impl;
        this.source = source;
        this.contentLength = impl.contentLength() >= 0 ? impl.contentLength() : source.buffer().size();
    }

    @Override
    public MediaType contentType() {
        return impl.contentType();
    }

    @Override
    public long contentLength() {
        // this.contentLength is computed in the constructor as either the impl's declared
        // length (when >= 0) or source.buffer().size() after fully buffering the body.
        // Return it directly so callers always receive the accurate byte count instead of -1.
        return contentLength;
    }
    @Override
    public BufferedSource source() {
        return source;
    }

    @Override
    public void close() {
        impl.close();
    }
}
