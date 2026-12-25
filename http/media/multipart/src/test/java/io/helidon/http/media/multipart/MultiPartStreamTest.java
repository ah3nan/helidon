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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import io.helidon.config.Config;
import io.helidon.http.HeaderNames;
import io.helidon.http.Headers;
import io.helidon.http.WritableHeaders;
import io.helidon.http.media.MediaContext;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MultiPartStreamTest {
    private static final String BOUNDARY = "stream-boundary";
    private static final String FIRST_PART = "A".repeat(2048);
    private static final String SECOND_PART = "B".repeat(3072);
    private static final String ENTITY = "--" + BOUNDARY + "\r\n"
            + "Content-Disposition: form-data; name=first\r\n\r\n" + FIRST_PART + "\r\n"
            + "--" + BOUNDARY + "\r\n"
            + "Content-Disposition: form-data; name=second\r\n\r\n" + SECOND_PART + "\r\n"
            + "--" + BOUNDARY + "--\r\n";
    private static final Headers HEADERS = WritableHeaders.create()
            .set(HeaderNames.CONTENT_TYPE, "multipart/form-data; boundary=" + BOUNDARY);
    private static final MediaContext CONTEXT = MediaContext.builder()
            .mediaSupportsDiscoverServices(false)
            .addMediaSupport(MultiPartSupport.create(Config.empty()))
            .build();

    @Test
    void compressedRequestRemainsReadableUntilIterationCompletes() throws IOException {
        try (InputStream stream = compressedStream()) {
            MultiPart parts = CONTEXT.reader(MultiPart.GENERIC_TYPE, HEADERS)
                    .read(MultiPart.GENERIC_TYPE, stream, HEADERS);
            assertParts(parts);
            assertThrows(IOException.class, stream::read);
        }
    }

    @Test
    void compressedResponseRemainsReadableUntilIterationCompletes() throws IOException {
        try (InputStream stream = compressedStream()) {
            Headers requestHeaders = WritableHeaders.create();
            MultiPart parts = CONTEXT.reader(MultiPart.GENERIC_TYPE, requestHeaders, HEADERS)
                    .read(MultiPart.GENERIC_TYPE, stream, requestHeaders, HEADERS);
            assertParts(parts);
            assertThrows(IOException.class, stream::read);
        }
    }

    @Test
    void emptyMultipartClosesItsInput() {
        var stream = new TrackingInputStream("--" + BOUNDARY + "--\r\n");
        MultiPart parts = new MultiPartImpl(CONTEXT, BOUNDARY, stream);
        assertThat(parts.hasNext(), is(false));
        assertThat(parts.hasNext(), is(false));
        assertThat(stream.closeCount, is(1));
    }

    @Test
    void partReadFailureClosesItsInputAndPreservesTheFailure() throws IOException {
        String largeEntity = "--" + BOUNDARY + "\r\n"
                + "Content-Disposition: form-data; name=first\r\n\r\n"
                + "A".repeat(16 * 1024)
                + "\r\n--" + BOUNDARY + "--\r\n";
        var stream = new TrackingInputStream(largeEntity);
        MultiPart parts = new MultiPartImpl(CONTEXT, BOUNDARY, stream);
        InputStream part = parts.next().inputStream();
        IOException failure = new IOException("read failed");
        IOException closeFailure = new IOException("close failed");
        stream.readFailure = failure;
        stream.closeFailure = closeFailure;

        UncheckedIOException thrown = assertThrows(UncheckedIOException.class,
                                                  () -> part.transferTo(OutputStream.nullOutputStream()));
        assertThat(thrown.getCause(), sameInstance(failure));
        assertThat(thrown.getSuppressed().length, is(1));
        assertThat(thrown.getSuppressed()[0], sameInstance(closeFailure));
        assertThat(stream.closeCount, is(1));
        assertThat(parts.hasNext(), is(false));
    }

    @Test
    void terminalCloseFailureIsReportedOnlyOnce() {
        var stream = new TrackingInputStream("--" + BOUNDARY + "--\r\n");
        IOException failure = new IOException("close failed");
        stream.closeFailure = failure;
        MultiPart parts = new MultiPartImpl(CONTEXT, BOUNDARY, stream);

        UncheckedIOException thrown = assertThrows(UncheckedIOException.class, parts::hasNext);
        assertThat(thrown.getCause(), sameInstance(failure));
        assertThat(parts.hasNext(), is(false));
        assertThat(stream.closeCount, is(1));
    }

    @Test
    void readsLargePartAcrossBufferBoundariesAndPreservesCrlfContent() throws IOException {
        byte[] content = new byte[20_123];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ('a' + (i % 26));
        }
        // Include CRLF sequences and boundary-like text that is not a complete delimiter line.
        byte[] middle = "\r\n--stream-boundary-not-a-delimiter\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(middle, 0, content, 4_000, middle.length);
        byte[] payload = new byte[("--" + BOUNDARY + "\r\n"
                + "Content-Disposition: form-data; name=large\r\n\r\n").length()
                + content.length
                + ("\r\n--" + BOUNDARY + "--\r\n").length()];
        var prefix = ("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=large\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        var suffix = ("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(prefix, 0, payload, 0, prefix.length);
        System.arraycopy(content, 0, payload, prefix.length, content.length);
        System.arraycopy(suffix, 0, payload, prefix.length + content.length, suffix.length);
        var throttled = new ByteArrayInputStream(payload) {
            @Override
            public int read(byte[] bytes, int offset, int length) {
                return super.read(bytes, offset, Math.min(length, 37));
            }
        };
        MultiPart parts = new MultiPartImpl(CONTEXT, BOUNDARY, throttled);
        assertThat(parts.hasNext(), is(true));
        try (InputStream part = parts.next().inputStream()) {
            assertThat(part.readAllBytes(), is(content));
        }
        assertThat(parts.hasNext(), is(false));
    }

    @Test
    void partStreamCloseDrainsOnlyCurrentPartAcrossBuffers() throws IOException {
        byte[] content = new byte[12_000];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ('A' + (i % 26));
        }
        byte[] payload = new byte[("--" + BOUNDARY + "\r\n"
                + "Content-Disposition: form-data; name=first\r\n\r\n").length()
                + content.length
                + ("\r\n--" + BOUNDARY + "\r\n"
                + "Content-Disposition: form-data; name=second\r\n\r\n"
                + "second\r\n--" + BOUNDARY + "--\r\n").length()];
        var prefix = ("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=first\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        var suffix = ("\r\n--" + BOUNDARY + "\r\n"
                + "Content-Disposition: form-data; name=second\r\n\r\n"
                + "second\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(prefix, 0, payload, 0, prefix.length);
        System.arraycopy(content, 0, payload, prefix.length, content.length);
        System.arraycopy(suffix, 0, payload, prefix.length + content.length, suffix.length);
        MultiPart parts = new MultiPartImpl(CONTEXT, BOUNDARY, new ByteArrayInputStream(payload));
        try (InputStream first = parts.next().inputStream()) {
            assertThat(first.read(), is((int) content[0]));
        }
        assertThat(parts.hasNext(), is(true));
        try (InputStream second = parts.next().inputStream()) {
            assertThat(new String(second.readAllBytes(), StandardCharsets.US_ASCII), is("second"));
        }
        assertThat(parts.hasNext(), is(false));
    }

    @Test
    void materializesPartsAsStringAndBytes() {
        MultiPart parts = new MultiPartImpl(CONTEXT, BOUNDARY, new ByteArrayInputStream(ENTITY.getBytes(StandardCharsets.US_ASCII)));
        assertThat(parts.next().as(String.class), is(FIRST_PART));
        assertThat(parts.next().as(byte[].class), is(SECOND_PART.getBytes(StandardCharsets.US_ASCII)));
        assertThat(parts.hasNext(), is(false));
    }

    private static void assertParts(MultiPart parts) throws IOException {
        assertThat(parts.hasNext(), is(true));
        try (InputStream part = parts.next().inputStream()) {
            assertThat(new String(part.readAllBytes(), StandardCharsets.US_ASCII), is(FIRST_PART));
        }
        assertThat(parts.hasNext(), is(true));
        try (InputStream part = parts.next().inputStream()) {
            assertThat(new String(part.readAllBytes(), StandardCharsets.US_ASCII), is(SECOND_PART));
        }
        assertThat(parts.hasNext(), is(false));
        assertThat(parts.hasNext(), is(false));
    }

    private static InputStream compressedStream() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new GZIPOutputStream(bytes)) {
            output.write(ENTITY.getBytes(StandardCharsets.US_ASCII));
        }
        return new GZIPInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    }

    private static final class TrackingInputStream extends InputStream {
        private final ByteArrayInputStream delegate;
        private IOException readFailure;
        private IOException closeFailure;
        private int closeCount;

        private TrackingInputStream(String entity) {
            delegate = new ByteArrayInputStream(entity.getBytes(StandardCharsets.US_ASCII));
        }

        @Override
        public int read() throws IOException {
            if (readFailure != null) {
                throw readFailure;
            }
            return delegate.read();
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (readFailure != null) {
                throw readFailure;
            }
            return delegate.read(bytes, offset, length);
        }

        @Override
        public void close() throws IOException {
            closeCount++;
            delegate.close();
            if (closeFailure != null) {
                throw closeFailure;
            }
        }
    }
}
