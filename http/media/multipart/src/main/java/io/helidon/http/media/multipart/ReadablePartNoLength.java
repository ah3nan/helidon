/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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
import java.io.UncheckedIOException;
import java.util.Objects;

import io.helidon.common.GenericType;
import io.helidon.common.buffers.Bytes;
import io.helidon.http.Headers;
import io.helidon.http.WritableHeaders;
import io.helidon.http.media.EntityReader;
import io.helidon.http.media.EntityReaderContext;
import io.helidon.http.media.MediaContext;

class ReadablePartNoLength extends ReadablePartAbstract {
    private static final EntityReader<byte[]> BYTE_ARRAY_READER = new ByteArrayReader();

    private final MediaContext context;
    private final EntityReaderContext readerContext;
    private final MultiPartImpl owner;
    private final MultiPartInput input;
    private final byte[] boundary;
    private final byte[] endBoundary;

    private PartInputStream inputStream;

    ReadablePartNoLength(MediaContext context,
                         WritableHeaders<?> headers,
                         MultiPartImpl owner,
                         MultiPartInput input,
                         byte[] boundary,
                         byte[] endBoundary,
                         int index,
                         EntityReaderContext readerContext) {
        super(headers, index);
        this.context = context;
        this.readerContext = readerContext;
        this.owner = owner;
        this.input = input;
        this.boundary = boundary;
        this.endBoundary = endBoundary;
    }

    @Override
    public PartInputStream inputStream() {
        if (inputStream == null) {
            this.inputStream = new PartInputStream(owner, input, boundary, endBoundary);
            return inputStream;
        }
        throw new IllegalStateException("Cannot request input stream more than once");
    }

    @Override
    public <T> T as(Class<T> type) {
        if (byte[].class.equals(type)) {
            return (T) asBytes();
        }
        return as(GenericType.create(type));
    }

    @Override
    public <T> T as(GenericType<T> type) {
        EntityReader<T> reader = context.reader(type, partHeaders());
        if (readerContext == null) {
            return reader.read(type, inputStream(), partHeaders());
        }
        return readerContext.read(reader, type, inputStream(), partHeaders());
    }

    private byte[] asBytes() {
        GenericType<byte[]> type = GenericType.create(byte[].class);
        if (readerContext == null) {
            return BYTE_ARRAY_READER.read(type, inputStream(), partHeaders());
        }
        return readerContext.read(BYTE_ARRAY_READER, type, inputStream(), partHeaders());
    }

    @Override
    public void consume() {
        if (inputStream == null) {
            inputStream = inputStream();
        }
        inputStream.finish();
    }

    @Override
    public boolean consumed() {
        if (inputStream == null) {
            inputStream = inputStream();
        }
        return inputStream.consumed();
    }

    @Override
    protected void finish() {
        if (inputStream == null) {
            inputStream = inputStream();
        }
        inputStream.finish();
    }

    private static class PartInputStream extends InputStream {
        private final MultiPartImpl owner;
        private final MultiPartInput input;
        private final byte[] boundary;
        private final byte[] endBoundary;
        private final int minPatternLength;
        private final int lookahead;
        private final byte[] oneByte = new byte[1];

        private boolean finished;
        private boolean atStart = true;
        private byte[] skipBuffer;

        PartInputStream(MultiPartImpl owner,
                        MultiPartInput input,
                        byte[] boundary,
                        byte[] endBoundary) {
            this.owner = owner;
            this.input = input;
            this.boundary = boundary;
            this.endBoundary = endBoundary;
            this.minPatternLength = boundary.length + 4;
            this.lookahead = endBoundary.length + 4;
        }

        @Override
        public int read() {
            int read = read(oneByte, 0, 1);
            return read < 0 ? -1 : oneByte[0] & 0xFF;
        }

        @Override
        public int read(byte[] b) {
            return read(b, 0, b.length);
        }

        @Override
        public int read(byte[] target, int offset, int length) {
            Objects.requireNonNull(target, "target");
            Objects.checkFromIndexSize(offset, length, target.length);
            if (length == 0) {
                return 0;
            }
            int total = 0;
            while (total < length) {
                if (finished) {
                    return total == 0 ? -1 : total;
                }
                if (atStart) {
                    atStart = false;
                    if (boundaryAtStart()) {
                        finished = true;
                        return total == 0 ? -1 : total;
                    }
                }
                if (!owner.ensureInput(lookahead)) {
                    int match = findDelimiterInRange(input.position(), input.limit());
                    if (match < 0) {
                        if (total > 0) {
                            return total;
                        }
                        throw owner.incomplete();
                    }
                    int contentEnd = match;
                    int pos = input.position();
                    int copy = Math.min(length - total, contentEnd - pos);
                    if (copy > 0) {
                        System.arraycopy(input.buffer(), pos, target, offset + total, copy);
                        input.position(pos + copy);
                        total += copy;
                    }
                    if (input.position() == contentEnd) {
                        input.position(match + 2);
                        finished = true;
                        return total == 0 ? -1 : total;
                    }
                    return total;
                }

                int pos = input.position();
                int limit = input.limit();
                int searchEnd = limit - lookahead + 1;
                int match = findDelimiterInRange(pos, searchEnd);
                if (match >= 0) {
                    int contentLength = match - pos;
                    if (contentLength == 0) {
                        input.position(match + 2);
                        finished = true;
                        return total == 0 ? -1 : total;
                    }
                    int copy = Math.min(length - total, contentLength);
                    System.arraycopy(input.buffer(), pos, target, offset + total, copy);
                    input.position(pos + copy);
                    total += copy;
                    if (input.position() == match) {
                        input.position(match + 2);
                        finished = true;
                    }
                    if (total == length || finished) {
                        return total;
                    }
                } else {
                    int copy = Math.min(length - total, searchEnd - pos);
                    System.arraycopy(input.buffer(), pos, target, offset + total, copy);
                    input.position(pos + copy);
                    total += copy;
                    if (total == length) {
                        return total;
                    }
                }
            }
            return total;
        }

        @Override
        public long skip(long n) {
            if (n <= 0) {
                return 0;
            }
            if (skipBuffer == null) {
                skipBuffer = new byte[(int) Math.min(n, 1024)];
            }
            long skipped = 0;
            while (skipped < n) {
                int read = read(skipBuffer, 0, (int) Math.min(skipBuffer.length, n - skipped));
                if (read <= 0) {
                    break;
                }
                skipped += read;
            }
            return skipped;
        }

        @Override
        public int available() {
            return input.available();
        }

        @Override
        public void close() {
            finish();
        }

        private boolean boundaryAtStart() {
            if (owner.ensureInput(boundary.length + 2) && matchesLineToken(boundary)) {
                return true;
            }
            return owner.ensureInput(endBoundary.length + 2) && matchesLineToken(endBoundary);
        }

        private boolean matchesLineToken(byte[] token) {
            byte[] buffer = input.buffer();
            int pos = input.position();
            int limit = input.limit();
            if (limit - pos < token.length + 2) {
                return false;
            }
            for (int i = 0; i < token.length; i++) {
                if (buffer[pos + i] != token[i]) {
                    return false;
                }
            }
            return buffer[pos + token.length] == '\r' && buffer[pos + token.length + 1] == '\n';
        }

        private int findDelimiterInRange(int from, int toExclusive) {
            byte[] buffer = input.buffer();
            int limit = input.limit();
            int to = Math.min(toExclusive, limit - 1);
            int index = from;
            while (index < to) {
                int cr = Bytes.firstIndexOf(buffer, index, to, Bytes.CR_BYTE);
                if (cr < 0) {
                    return -1;
                }
                if (buffer[cr + 1] == '\n'
                        && (isTokenAt(cr + 2, limit, boundary) || isTokenAt(cr + 2, limit, endBoundary))) {
                    return cr;
                }
                index = cr + 1;
            }
            return -1;
        }

        private boolean isTokenAt(int tokenStart, int limit, byte[] token) {
            byte[] buffer = input.buffer();
            int tokenEnd = tokenStart + token.length;
            if (tokenEnd + 2 > limit) {
                return false;
            }
            if (buffer[tokenEnd] != '\r' || buffer[tokenEnd + 1] != '\n') {
                return false;
            }
            for (int i = 0; i < token.length; i++) {
                if (buffer[tokenStart + i] != token[i]) {
                    return false;
                }
            }
            return true;
        }

        private boolean consumed() {
            return finished;
        }

        void finish() {
            while (!finished) {
                if (atStart) {
                    atStart = false;
                    if (boundaryAtStart()) {
                        finished = true;
                        return;
                    }
                }
                if (!owner.ensureInput(lookahead)) {
                    int match = findDelimiterInRange(input.position(), input.limit());
                    if (match < 0) {
                        throw owner.incomplete();
                    }
                    input.position(match + 2);
                    finished = true;
                    return;
                }
                int pos = input.position();
                int limit = input.limit();
                int searchEnd = limit - lookahead + 1;
                int match = findDelimiterInRange(pos, searchEnd);
                if (match >= 0) {
                    input.position(match + 2);
                    finished = true;
                    return;
                }
                input.position(searchEnd);
            }
        }
    }

    private static final class ByteArrayReader implements EntityReader<byte[]> {
        @Override
        public byte[] read(GenericType<byte[]> type, InputStream stream, Headers headers) {
            try (stream) {
                return stream.readAllBytes();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public byte[] read(GenericType<byte[]> type,
                           InputStream stream,
                           Headers requestHeaders,
                           Headers responseHeaders) {
            return read(type, stream, requestHeaders);
        }
    }
}
