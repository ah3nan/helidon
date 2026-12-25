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
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.function.Supplier;

import io.helidon.common.buffers.DataReader;
import io.helidon.http.Http1HeadersParser;
import io.helidon.http.HttpException;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.media.EntityReaderContext;
import io.helidon.http.media.MediaContext;

class MultiPartImpl extends MultiPart {
    private static final int BUFFER_SIZE = 2048;
    private static final int MAX_HEADER_BLOCK = 2048;
    private static final int INITIAL_HEADER_BLOCK = 256;

    private final MediaContext context;
    private final EntityReaderContext readerContext;
    private final InputStream stream;
    private final MultiPartInput input;
    private final byte[] boundaryToken;
    private final byte[] endBoundaryToken;
    private final byte[] lineBuffer;
    private final int maxNewLine;
    private ReadablePartNoLength next;
    private ReadablePartNoLength inProgress;
    private boolean finished;
    private boolean streamClosed;
    private int index;

    MultiPartImpl(MediaContext context, String boundary, InputStream stream) {
        this(context, boundary, stream, null);
    }

    MultiPartImpl(MediaContext context, String boundary, InputStream stream, EntityReaderContext readerContext) {
        this.context = context;
        this.readerContext = readerContext;
        this.stream = stream;
        String boundaryLine = "--" + boundary;
        this.boundaryToken = boundaryLine.getBytes(StandardCharsets.US_ASCII);
        this.endBoundaryToken = (boundaryLine + "--").getBytes(StandardCharsets.US_ASCII);
        this.maxNewLine = boundaryLine.length() + 6;
        this.lineBuffer = new byte[maxNewLine];
        this.input = new MultiPartInput(stream,
                                        Math.max(BUFFER_SIZE, endBoundaryToken.length + 64),
                                        this::closeStream);
    }

    @Override
    public boolean hasNext() {
        if (finished) {
            return false;
        }
        try {
            return readNext();
        } catch (IOException e) {
            var failure = new UncheckedIOException(e);
            finishOnFailure(failure);
            throw failure;
        } catch (RuntimeException | Error e) {
            finishOnFailure(e);
            throw e;
        }
    }

    @Override
    public ReadablePart next() {
        if (hasNext()) {
            inProgress = next;
            next = null;
            return inProgress;
        } else {
            throw new NoSuchElementException("No more parts");
        }
    }

    @Override
    public void close() {
        try {
            finish();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to close multipart message", e);
        }
    }

    boolean ensureInput(int needed) {
        try {
            return input.ensure(needed);
        } catch (IOException e) {
            throw failure(e);
        }
    }

    UncheckedIOException failure(IOException e) {
        var failure = new UncheckedIOException(e);
        finishOnFailure(failure);
        return failure;
    }

    DataReader.InsufficientDataAvailableException incomplete() {
        var failure = new DataReader.InsufficientDataAvailableException();
        finishOnFailure(failure);
        return failure;
    }

    private boolean readNext() throws IOException {
        if (next != null) {
            return true;
        }
        if (inProgress != null) {
            inProgress.finish();
            inProgress = null;
        }
        skipOptionalCrlf();
        int newLine = readBoundaryLine();
        if (newLine == maxNewLine) {
            finish();
            return false;
        }
        if (equalsToken(lineBuffer, newLine, boundaryToken)) {
            if (index == MultiPartSupport.DEFAULT_MAX_PARTS) {
                throw new HttpException("Maximum multipart part count exceeded", Status.REQUEST_ENTITY_TOO_LARGE_413);
            }
            WritableHeaders<?> headers = readHeaders();
            next = new ReadablePartNoLength(context,
                                            headers,
                                            this,
                                            input,
                                            boundaryToken,
                                            endBoundaryToken,
                                            index++,
                                            readerContext);
            return true;
        }
        finish();
        return false;
    }

    private void skipOptionalCrlf() {
        if (!ensureInput(1)) {
            throw incomplete();
        }
        int pos = input.position();
        if (input.buffer()[pos] != '\r') {
            return;
        }
        if (!ensureInput(2)) {
            throw incomplete();
        }
        pos = input.position();
        if (input.buffer()[pos + 1] == '\n') {
            input.position(pos + 2);
        }
    }

    private int readBoundaryLine() {
        int length = 0;
        byte[] buffer = input.buffer();
        while (true) {
            if (!ensureInput(1)) {
                throw incomplete();
            }
            int pos = input.position();
            byte b = buffer[pos];
            if (b == '\r') {
                if (!ensureInput(2)) {
                    throw incomplete();
                }
                pos = input.position();
                if (buffer[pos + 1] == '\n') {
                    input.position(pos + 2);
                    return length;
                }
                if (length == maxNewLine) {
                    return maxNewLine;
                }
                lineBuffer[length++] = b;
                input.position(pos + 1);
            } else {
                if (length == maxNewLine) {
                    return maxNewLine;
                }
                lineBuffer[length++] = b;
                input.position(pos + 1);
            }
        }
    }

    private WritableHeaders<?> readHeaders() {
        byte[] headerBytes = new byte[INITIAL_HEADER_BLOCK];
        int length = 0;
        int state = 0;
        byte[] buffer = input.buffer();
        while (true) {
            if (!ensureInput(1)) {
                throw incomplete();
            }
            byte b = buffer[input.position()];
            input.position(input.position() + 1);
            if (length == headerBytes.length) {
                if (length >= MAX_HEADER_BLOCK) {
                    throw new IllegalStateException("Header size exceeded");
                }
                headerBytes = Arrays.copyOf(headerBytes, Math.min(MAX_HEADER_BLOCK, headerBytes.length * 2));
            }
            headerBytes[length++] = b;
            if (length == 2 && headerBytes[0] == '\r' && headerBytes[1] == '\n') {
                break;
            }
            state = switch (state) {
                case 0 -> b == '\r' ? 1 : 0;
                case 1 -> b == '\n' ? 2 : (b == '\r' ? 1 : 0);
                case 2 -> b == '\r' ? 3 : 0;
                case 3 -> b == '\n' ? 4 : (b == '\r' ? 1 : 0);
                default -> state;
            };
            if (state == 4) {
                break;
            }
        }
        DataReader reader = DataReader.create(new SingleChunkSupplier(headerBytes));
        return Http1HeadersParser.readHeaders(reader, 1024, true);
    }

    private static boolean equalsToken(byte[] buffer, int length, byte[] token) {
        if (length != token.length) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (buffer[i] != token[i]) {
                return false;
            }
        }
        return true;
    }

    private void finish() throws IOException {
        finished = true;
        next = null;
        inProgress = null;
        closeStream();
    }

    private void closeStream() throws IOException {
        if (!streamClosed) {
            streamClosed = true;
            stream.close();
        }
    }

    private void finishOnFailure(Throwable failure) {
        try {
            finish();
        } catch (IOException | RuntimeException | Error e) {
            failure.addSuppressed(e);
        }
    }

    private static final class SingleChunkSupplier implements Supplier<byte[]> {
        private byte[] bytes;

        private SingleChunkSupplier(byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public byte[] get() {
            byte[] result = bytes;
            bytes = null;
            return result;
        }
    }
}
