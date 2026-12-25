/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.helidon.http.media.multipart;

import java.io.IOException;
import java.io.InputStream;

/**
 * Bounded reusable buffer over the multipart input stream.
 */
final class MultiPartInput {
    private final InputStream stream;
    private final byte[] buffer;
    private final EofHandler eofHandler;
    private int position;
    private int limit;
    private boolean eof;

    MultiPartInput(InputStream stream, int bufferSize, EofHandler eofHandler) {
        this.stream = stream;
        this.buffer = new byte[bufferSize];
        this.eofHandler = eofHandler;
    }

    /**
     * Ensure at least {@code needed} bytes are buffered.
     *
     * @param needed number of bytes to have available from the current position
     * @return whether enough bytes are available
     * @throws IOException in case of stream read or EOF handler failure
     */
    boolean ensure(int needed) throws IOException {
        if (needed > buffer.length) {
            throw new IllegalArgumentException("Requested " + needed + " bytes from a " + buffer.length + " byte buffer");
        }
        if (limit - position >= needed) {
            return true;
        }
        if (position > 0) {
            int remaining = limit - position;
            if (remaining > 0) {
                System.arraycopy(buffer, position, buffer, 0, remaining);
            }
            position = 0;
            limit = remaining;
        }
        while (limit < needed && !eof) {
            int read = stream.read(buffer, limit, buffer.length - limit);
            if (read == -1) {
                eof = true;
                eofHandler.eof();
                break;
            }
            if (read > 0) {
                limit += read;
            }
        }
        return limit >= needed;
    }

    byte[] buffer() {
        return buffer;
    }

    int position() {
        return position;
    }

    void position(int position) {
        this.position = position;
    }

    int limit() {
        return limit;
    }

    int available() {
        return limit - position;
    }

    interface EofHandler {
        void eof() throws IOException;
    }
}
