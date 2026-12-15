/*
 * Copyright (c) 2026 Contributors to the Eclipse Foundation. All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v. 2.0, which is available at
 * http://www.eclipse.org/legal/epl-2.0.
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the
 * Eclipse Public License v. 2.0 are satisfied: GNU General Public License,
 * version 2 with the GNU Classpath Exception, which is available at
 * https://www.gnu.org/software/classpath/license.html.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-2.0 WITH Classpath-exception-2.0
 */

package org.glassfish.grizzly.http2;

import static org.glassfish.grizzly.http2.RawHttp2.ACK;
import static org.glassfish.grizzly.http2.RawHttp2.DATA;
import static org.glassfish.grizzly.http2.RawHttp2.END_HEADERS;
import static org.glassfish.grizzly.http2.RawHttp2.END_STREAM;
import static org.glassfish.grizzly.http2.RawHttp2.GOAWAY;
import static org.glassfish.grizzly.http2.RawHttp2.HEADERS;
import static org.glassfish.grizzly.http2.RawHttp2.RST_STREAM;
import static org.glassfish.grizzly.http2.RawHttp2.SETTINGS;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import org.glassfish.grizzly.Buffer;
import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.filterchain.FilterChain;
import org.glassfish.grizzly.http.CompressionConfig;
import org.glassfish.grizzly.http.CompressionConfig.CompressionMode;
import org.glassfish.grizzly.http.ContentEncoding;
import org.glassfish.grizzly.http.HttpHeader;
import org.glassfish.grizzly.http.HttpProbe;
import org.glassfish.grizzly.http.server.HttpHandler;
import org.glassfish.grizzly.http.server.HttpServer;
import org.glassfish.grizzly.http.server.NetworkListener;
import org.glassfish.grizzly.http.server.Request;
import org.glassfish.grizzly.http.server.Response;
import org.glassfish.grizzly.memory.ByteBufferManager;
import org.glassfish.grizzly.memory.MemoryManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Verifies the HTTP/2 request content is decompressed according to the listener's {@link CompressionConfig}, as the
 * HTTP/1.1 one is.
 */
public class Http2DecompressionTest extends AbstractHttp2Test {

    // random letters, which compress to about 60%: the gzip data (about 12 KB) takes several DATA frames, and the echoed
    // body still fits in the initial flow-control window
    private static final byte[] BODY = randomBody(20_000, 2264);
    private static final byte[] GZIPPED_BODY = gzip(BODY);
    private static final byte[] OTHER_BODY = randomBody(15_000, 2265);
    private static final byte[] GZIPPED_OTHER_BODY = gzip(OTHER_BODY);
    // the gzip header, then data which isn't deflate data
    private static final byte[] CORRUPT_GZIP = corruptGzip();

    private static final String PROTOCOL_HEADER = "x-request-protocol";
    private static final String CONTENT_ENCODING_HEADER = "x-request-content-encoding";
    private static final String TRAILER_HEADER = "x-request-trailer";
    private static final String READ_ERROR_HEADER = "x-request-read-error";

    private int port;
    private HttpServer server;
    private MemoryManager<?> memoryManager;

    @Before
    public void before() throws Exception {
        memoryManager = new ByteBufferManager();
        startServer(true);
    }

    private void startServer(final boolean decompressionEnabled) throws IOException {
        port = TestUtils.findAvailableTcpPort();
        server = createServer(null, port, false);
        final NetworkListener listener = server.getListener("grizzly");
        listener.getKeepAlive().setIdleTimeoutInSeconds(-1);
        // the content encodings are only registered when the compression isn't off, and they copy the configuration
        listener.getCompressionConfig().setCompressionMode(CompressionMode.ON);
        listener.getCompressionConfig().setDecompressionEnabled(decompressionEnabled);
        // echoes the request content as the application reads it, along with what it sees of the request
        server.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                byte[] read;
                try {
                    read = readAll(request.getInputStream());
                    // the trailers are available once the whole content has been read
                    response.setHeader(TRAILER_HEADER, String.valueOf(request.getTrailers().get("x-checksum")));
                } catch (Exception e) {
                    response.setHeader(READ_ERROR_HEADER, String.valueOf(e));
                    read = new byte[0];
                }
                response.setContentType("application/octet-stream");
                response.setHeader(PROTOCOL_HEADER, request.getProtocol().getProtocolString());
                response.setHeader(CONTENT_ENCODING_HEADER, String.valueOf(request.getHeader("content-encoding")));
                response.setContentLength(read.length);
                response.getOutputStream().write(read);
            }
        }, "/echo");
        server.start();
    }

    @After
    public void after() {
        if (server != null) {
            server.shutdownNow();
        }
    }

    @Test
    public void http11RequestBodyIsDecompressed() throws Exception {
        final Result result = http11Post("gzip", GZIPPED_BODY);

        assertEquals("request protocol", "HTTP/1.1", result.headers.get(PROTOCOL_HEADER));
        assertBody(BODY, GZIPPED_BODY, result.body);
    }

    @Test
    public void requestBodyIsDecompressed() throws Exception {
        // the gzip data comes in two DATA frames, split in the middle of the deflate stream; the server may decode them
        // one by one or together, depending on how it reads them
        final Result result = http2Post("gzip", split(GZIPPED_BODY, GZIPPED_BODY.length / 2 + 1));

        assertEquals("request protocol", "HTTP/2.0", result.headers.get(PROTOCOL_HEADER));
        assertBody(BODY, GZIPPED_BODY, result.body);
    }

    @Test
    public void upgradedRequestBodyIsDecompressed() throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10000);
            final OutputStream out = socket.getOutputStream();
            // HTTP2-Settings: SETTINGS_MAX_CONCURRENT_STREAMS = 100
            out.write(("POST /echo HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\n"
                    + "HTTP2-Settings: AAMAAABk\r\nContent-Type: application/octet-stream\r\nContent-Encoding: gzip\r\n"
                    + "Content-Length: " + GZIPPED_BODY.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(GZIPPED_BODY);
            out.flush();

            final InputStream in = socket.getInputStream();
            final String head = readHttp11Head(in);
            assertEquals("status line", "HTTP/1.1 101 Switching Protocols", head.substring(0, head.indexOf("\r\n")));
            out.write(RawHttp2.PREFACE);
            RawHttp2.writeFrame(out, SETTINGS, 0, 0, new byte[0]);
            out.flush();

            final Result result = readHttp2Responses(in, out, new RawHttp2.BlockDecoder(memoryManager), 1).get(1);
            assertEquals("response status", "200", result.status);
            assertEquals("request protocol", "HTTP/2.0", result.headers.get(PROTOCOL_HEADER));
            assertBody(BODY, GZIPPED_BODY, result.body);
        }
    }

    @Test
    public void requestBodyInManyDataFramesIsDecompressed() throws Exception {
        // the decoding goes on across the frames, which the application may read one by one or several at once
        final Result result = http2Post("gzip", split(GZIPPED_BODY, 100));

        assertBody(BODY, GZIPPED_BODY, result.body);
    }

    @Test
    public void concurrentStreamsAreDecompressedIndependently() throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            final InputStream in = socket.getInputStream();
            final OutputStream out = startHttp2(socket);
            final RawHttp2.IndexingEncoder encoder = new RawHttp2.IndexingEncoder(memoryManager);

            RawHttp2.writeFrame(out, HEADERS, END_HEADERS, 1, postHeaders(encoder, "gzip", GZIPPED_BODY.length).flush());
            RawHttp2.writeFrame(out, HEADERS, END_HEADERS, 3, postHeaders(encoder, "gzip", GZIPPED_OTHER_BODY.length).flush());
            // the DATA frames of both streams interleaved
            final byte[][] frames1 = split(GZIPPED_BODY, 1000);
            final byte[][] frames3 = split(GZIPPED_OTHER_BODY, 1000);
            for (int i = 0; i < Math.max(frames1.length, frames3.length); i++) {
                if (i < frames1.length) {
                    RawHttp2.writeFrame(out, DATA, i == frames1.length - 1 ? END_STREAM : 0, 1, frames1[i]);
                }
                if (i < frames3.length) {
                    RawHttp2.writeFrame(out, DATA, i == frames3.length - 1 ? END_STREAM : 0, 3, frames3[i]);
                }
            }
            out.flush();

            final Map<Integer, Result> results = readHttp2Responses(in, out, new RawHttp2.BlockDecoder(memoryManager), 1, 3);
            assertBody(BODY, GZIPPED_BODY, results.get(1).body);
            assertBody(OTHER_BODY, GZIPPED_OTHER_BODY, results.get(3).body);
        }
    }

    @Test
    public void requestWithTrailersIsDecompressed() throws Exception {
        final Result result = http2PostWithTrailer();

        assertBody(BODY, GZIPPED_BODY, result.body);
        assertEquals("request trailer", "abc", result.headers.get(TRAILER_HEADER));
    }

    @Test
    public void requestWithTrailersIsDecompressedWithoutTheHandledContentEncodingHeader() throws Exception {
        // removing the header must not move the trailers into the headers
        getCodecFilter().setRemoveHandledContentEncodingHeaders(true);

        final Result result = http2PostWithTrailer();

        assertBody(BODY, GZIPPED_BODY, result.body);
        assertEquals("request trailer", "abc", result.headers.get(TRAILER_HEADER));
        assertEquals("null", result.headers.get(CONTENT_ENCODING_HEADER));
    }

    @Test
    public void requestBodySplitInTheGzipHeaderAndTrailerIsDecompressed() throws Exception {
        // the first frame is shorter than the gzip header, and the last one than the gzip trailer: when the server
        // decodes them apart, the decoding is left with a remainder, which is kept for the next content of the stream
        final byte[][] frames = new byte[][] { Arrays.copyOfRange(GZIPPED_BODY, 0, 5), Arrays.copyOfRange(GZIPPED_BODY, 5, GZIPPED_BODY.length - 4),
                Arrays.copyOfRange(GZIPPED_BODY, GZIPPED_BODY.length - 4, GZIPPED_BODY.length) };

        final Result result = http2Post("gzip", frames);

        assertBody(BODY, GZIPPED_BODY, result.body);
    }

    @Test
    public void contentDecodingIsReportedToTheProbes() throws Exception {
        // the probes of the HTTP codec filter, as for HTTP/1.1
        final AtomicInteger[] events = addContentDecodingProbe();

        final Result result = http2Post("gzip", split(GZIPPED_BODY, 4000));

        assertBody(BODY, GZIPPED_BODY, result.body);
        assertContentDecodingEvents(events);
    }

    @Test
    public void http11ContentDecodingIsStillReportedToTheProbes() throws Exception {
        // the decoding code HTTP/1.1 shares with HTTP/2
        final AtomicInteger[] events = addContentDecodingProbe();

        final Result result = http11Post("gzip", GZIPPED_BODY);

        assertBody(BODY, GZIPPED_BODY, result.body);
        assertContentDecodingEvents(events);
    }

    @Test
    public void contentEncodingHeaderIsKeptByDefault() throws Exception {
        // as for HTTP/1.1, unless the codec filter removes the handled content encoding headers
        assertEquals("gzip", http11Post("gzip", GZIPPED_BODY).headers.get(CONTENT_ENCODING_HEADER));
        assertEquals("gzip", http2Post("gzip", split(GZIPPED_BODY, 4000)).headers.get(CONTENT_ENCODING_HEADER));
    }

    @Test
    public void handledContentEncodingHeaderIsRemoved() throws Exception {
        getCodecFilter().setRemoveHandledContentEncodingHeaders(true);

        final Result http11Result = http11Post("gzip", GZIPPED_BODY);
        final Result result = http2Post("gzip", split(GZIPPED_BODY, 4000));

        assertEquals("null", http11Result.headers.get(CONTENT_ENCODING_HEADER));
        assertEquals("null", result.headers.get(CONTENT_ENCODING_HEADER));
        assertBody(BODY, GZIPPED_BODY, result.body);
    }

    @Test
    public void requestBodyIsNotDecompressedWhenDecompressionIsDisabled() throws Exception {
        server.shutdownNow();
        startServer(false);

        assertArrayEquals(GZIPPED_BODY, http11Post("gzip", GZIPPED_BODY).body);
        assertArrayEquals(GZIPPED_BODY, http2Post("gzip", split(GZIPPED_BODY, 4000)).body);
    }

    @Test
    public void requestBodyWithUnknownContentEncodingIsNotDecompressed() throws Exception {
        assertArrayEquals(GZIPPED_BODY, http11Post("br", GZIPPED_BODY).body);
        assertArrayEquals(GZIPPED_BODY, http2Post("br", split(GZIPPED_BODY, 4000)).body);
    }

    @Test
    public void requestWithoutContentIsServed() throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            final InputStream in = socket.getInputStream();
            final OutputStream out = startHttp2(socket);
            final RawHttp2.IndexingEncoder encoder = new RawHttp2.IndexingEncoder(memoryManager);

            RawHttp2.writeFrame(out, HEADERS, END_HEADERS | END_STREAM, 1, postHeaders(encoder, "gzip", 0).flush());
            out.flush();

            final Result result = readHttp2Responses(in, out, new RawHttp2.BlockDecoder(memoryManager), 1).get(1);
            assertEquals("response status", "200", result.status);
            assertEquals("echoed content", 0, result.body.length);
        }
    }

    @Test
    public void corruptContentFailsTheReadOnly() throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            final InputStream in = socket.getInputStream();
            final OutputStream out = startHttp2(socket);
            final RawHttp2.IndexingEncoder encoder = new RawHttp2.IndexingEncoder(memoryManager);
            final RawHttp2.BlockDecoder decoder = new RawHttp2.BlockDecoder(memoryManager);

            // the stream stays open: the decoding fails before the end of the content
            final byte[][] frames = split(CORRUPT_GZIP, 100);
            RawHttp2.writeFrame(out, HEADERS, END_HEADERS, 1, postHeaders(encoder, "gzip", CORRUPT_GZIP.length).flush());
            for (int i = 0; i < frames.length - 1; i++) {
                RawHttp2.writeFrame(out, DATA, 0, 1, frames[i]);
            }
            out.flush();

            final Result failed = readHttp2Responses(in, out, decoder, 1).get(1);
            final String readError = failed.headers.get(READ_ERROR_HEADER);
            assertTrue("the application's read fails: " + failed.status + " " + failed.headers, readError != null && readError.contains("decode"));

            // the rest of the content is discarded, and the connection goes on serving the other streams
            RawHttp2.writeFrame(out, DATA, END_STREAM, 1, frames[frames.length - 1]);
            RawHttp2.writeFrame(out, HEADERS, END_HEADERS, 3, postHeaders(encoder, "gzip", GZIPPED_BODY.length).flush());
            RawHttp2.writeFrame(out, DATA, END_STREAM, 3, GZIPPED_BODY);
            out.flush();
            assertBody(BODY, GZIPPED_BODY, readHttp2Responses(in, out, decoder, 3).get(3).body);
        }
    }

    // --------------------------------------------------------------------------------------------------- helpers

    private Result http11Post(final String contentEncoding, final byte[] content) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10000);
            final OutputStream out = socket.getOutputStream();
            out.write(("POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/octet-stream\r\nContent-Encoding: "
                    + contentEncoding + "\r\nContent-Length: " + content.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(content);
            out.flush();

            final InputStream in = socket.getInputStream();
            final String head = readHttp11Head(in);
            final String[] lines = head.split("\r\n");
            assertEquals("status line", "HTTP/1.1 200 OK", lines[0]);
            final Result result = new Result();
            result.status = "200";
            for (int i = 1; i < lines.length; i++) {
                final int colon = lines[i].indexOf(':');
                result.headers.put(lines[i].substring(0, colon).trim().toLowerCase(), lines[i].substring(colon + 1).trim());
            }
            result.body = new byte[Integer.parseInt(result.headers.get("content-length"))];
            new DataInputStream(in).readFully(result.body);
            return result;
        }
    }

    private Result http2Post(final String contentEncoding, final byte[][] dataFrames) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            final InputStream in = socket.getInputStream();
            final OutputStream out = startHttp2(socket);
            final RawHttp2.IndexingEncoder encoder = new RawHttp2.IndexingEncoder(memoryManager);

            int length = 0;
            for (byte[] frame : dataFrames) {
                length += frame.length;
            }
            RawHttp2.writeFrame(out, HEADERS, END_HEADERS, 1, postHeaders(encoder, contentEncoding, length).flush());
            for (int i = 0; i < dataFrames.length; i++) {
                RawHttp2.writeFrame(out, DATA, i == dataFrames.length - 1 ? END_STREAM : 0, 1, dataFrames[i]);
            }
            out.flush();

            final Result result = readHttp2Responses(in, out, new RawHttp2.BlockDecoder(memoryManager), 1).get(1);
            assertEquals("response status", "200", result.status);
            return result;
        }
    }

    private Result http2PostWithTrailer() throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            final InputStream in = socket.getInputStream();
            final OutputStream out = startHttp2(socket);
            final RawHttp2.IndexingEncoder encoder = new RawHttp2.IndexingEncoder(memoryManager);

            // without a content-length, which would end the content before the trailers
            RawHttp2.writeFrame(out, HEADERS, END_HEADERS, 1, postHeaders(encoder, "gzip", -1).flush());
            for (byte[] frame : split(GZIPPED_BODY, 4000)) {
                RawHttp2.writeFrame(out, DATA, 0, 1, frame);
            }
            RawHttp2.writeFrame(out, HEADERS, END_HEADERS | END_STREAM, 1, encoder.add("x-checksum", "abc").flush());
            out.flush();

            final Result result = readHttp2Responses(in, out, new RawHttp2.BlockDecoder(memoryManager), 1).get(1);
            assertEquals("response status", "200", result.status);
            return result;
        }
    }

    private static OutputStream startHttp2(final Socket socket) throws IOException {
        socket.setSoTimeout(10000);
        final OutputStream out = socket.getOutputStream();
        out.write(RawHttp2.PREFACE);
        RawHttp2.writeFrame(out, SETTINGS, 0, 0, new byte[0]);
        return out;
    }

    /**
     * @param contentLength the content-length, or <code>-1</code> to leave it out
     */
    private static RawHttp2.IndexingEncoder postHeaders(final RawHttp2.IndexingEncoder encoder, final String contentEncoding,
            final int contentLength) {
        encoder.add(":method", "POST").add(":scheme", "http").add(":path", "/echo").add(":authority", "localhost")
                .add("content-type", "application/octet-stream").add("content-encoding", contentEncoding);
        return contentLength < 0 ? encoder : encoder.add("content-length", String.valueOf(contentLength));
    }

    /**
     * Reads the frames of the responses of the given streams up to their ends, acknowledging the server SETTINGS.
     */
    private static Map<Integer, Result> readHttp2Responses(final InputStream in, final OutputStream out, final RawHttp2.BlockDecoder decoder,
            final int... streamIds) throws IOException {
        final Map<Integer, Result> results = new HashMap<>();
        for (int streamId : streamIds) {
            results.put(streamId, new Result());
        }
        int open = streamIds.length;
        while (open > 0) {
            final RawHttp2.Frame frame = RawHttp2.readFrame(in);
            if (frame.type == SETTINGS && (frame.flags & ACK) == 0) {
                RawHttp2.writeFrame(out, SETTINGS, ACK, 0, new byte[0]);
                continue;
            }
            if (frame.type == GOAWAY) {
                throw new AssertionError("GOAWAY received: " + frame);
            }
            final Result result = results.get(frame.streamId);
            if (frame.type == HEADERS) {
                // every header block is decoded, in order, to keep the HPACK state
                final Map<String, String> fields = decoder.decode(frame.payload);
                if (result != null && result.status == null) {
                    result.status = fields.get(":status");
                    result.headers.putAll(fields);
                }
            }
            if (result == null) {
                continue;
            }
            if (frame.type == RST_STREAM) {
                throw new AssertionError("stream " + frame.streamId + " was reset: " + frame);
            }
            if (frame.type == DATA) {
                result.content.write(frame.payload);
            }
            if (frame.isEndStream()) {
                result.body = result.content.toByteArray();
                open--;
            }
        }
        return results;
    }

    private org.glassfish.grizzly.http.HttpServerFilter getCodecFilter() {
        final FilterChain serverChain = server.getListener("grizzly").getFilterChain();
        return (org.glassfish.grizzly.http.HttpServerFilter) serverChain.get(serverChain.indexOfType(org.glassfish.grizzly.http.HttpServerFilter.class));
    }

    /**
     * @return the counters of the content decoding events and of their result events
     */
    private AtomicInteger[] addContentDecodingProbe() {
        final AtomicInteger decodings = new AtomicInteger();
        final AtomicInteger results = new AtomicInteger();
        getCodecFilter().getMonitoringConfig().addProbes(new HttpProbe.Adapter() {
            @Override
            public void onContentEncodingParseEvent(Connection connection, HttpHeader header, Buffer buffer, ContentEncoding contentEncoding) {
                if ("gzip".equals(contentEncoding.getName())) {
                    decodings.incrementAndGet();
                }
            }

            @Override
            public void onContentEncodingParseResultEvent(Connection connection, HttpHeader header, Buffer result, ContentEncoding contentEncoding) {
                if ("gzip".equals(contentEncoding.getName())) {
                    results.incrementAndGet();
                }
            }
        });
        return new AtomicInteger[] { decodings, results };
    }

    private static void assertContentDecodingEvents(final AtomicInteger[] events) {
        assertTrue("content decoding events: " + events[0], events[0].get() > 0);
        assertTrue("content decoding result events: " + events[1], events[1].get() > 0);
    }

    private static void assertBody(final byte[] expected, final byte[] gzipped, final byte[] echoed) {
        if (Arrays.equals(gzipped, echoed)) {
            throw new AssertionError("the application read the gzip content as is (" + echoed.length + " bytes) instead of the "
                    + expected.length + " decompressed bytes");
        }
        assertArrayEquals("the request content the application read", expected, echoed);
    }

    private static byte[][] split(final byte[] data, final int frameSize) {
        final byte[][] frames = new byte[(data.length + frameSize - 1) / frameSize][];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = Arrays.copyOfRange(data, i * frameSize, Math.min(data.length, (i + 1) * frameSize));
        }
        return frames;
    }

    private static String readHttp11Head(final InputStream in) throws IOException {
        final StringBuilder head = new StringBuilder();
        while (head.length() < 4 || !head.substring(head.length() - 4).equals("\r\n\r\n")) {
            final int b = in.read();
            if (b == -1) {
                throw new IOException("connection closed in the response head: " + head);
            }
            head.append((char) b);
        }
        return head.toString();
    }

    private static byte[] readAll(final InputStream in) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static byte[] randomBody(final int size, final long seed) {
        final Random random = new Random(seed);
        final byte[] body = new byte[size];
        for (int i = 0; i < size; i++) {
            body[i] = (byte) ('a' + random.nextInt(26));
        }
        return body;
    }

    private static byte[] gzip(final byte[] data) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(data);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static byte[] corruptGzip() {
        final byte[] corrupt = Arrays.copyOf(gzip(BODY), 1000);
        // a reserved deflate block type right after the gzip header
        Arrays.fill(corrupt, 10, corrupt.length, (byte) 0xFF);
        return corrupt;
    }

    private static final class Result {
        private final Map<String, String> headers = new HashMap<>();
        private final ByteArrayOutputStream content = new ByteArrayOutputStream();
        private String status;
        private byte[] body;
    }
}
