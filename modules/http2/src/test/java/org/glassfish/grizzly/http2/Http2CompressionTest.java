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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import org.glassfish.grizzly.Buffer;
import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.filterchain.BaseFilter;
import org.glassfish.grizzly.filterchain.FilterChain;
import org.glassfish.grizzly.filterchain.FilterChainBuilder;
import org.glassfish.grizzly.filterchain.FilterChainContext;
import org.glassfish.grizzly.filterchain.NextAction;
import org.glassfish.grizzly.filterchain.TransportFilter;
import org.glassfish.grizzly.http.CompressionConfig.CompressionMode;
import org.glassfish.grizzly.http.ContentEncoding;
import org.glassfish.grizzly.http.HttpClientFilter;
import org.glassfish.grizzly.http.HttpContent;
import org.glassfish.grizzly.http.HttpHeader;
import org.glassfish.grizzly.http.HttpProbe;
import org.glassfish.grizzly.http.HttpRequestPacket;
import org.glassfish.grizzly.http.HttpResponsePacket;
import org.glassfish.grizzly.http.HttpTrailer;
import org.glassfish.grizzly.http.Method;
import org.glassfish.grizzly.http.ParsingResult;
import org.glassfish.grizzly.http.Protocol;
import org.glassfish.grizzly.http.server.HttpHandler;
import org.glassfish.grizzly.http.server.HttpServer;
import org.glassfish.grizzly.http.server.NetworkListener;
import org.glassfish.grizzly.http.server.Request;
import org.glassfish.grizzly.http.server.Response;
import org.glassfish.grizzly.http.server.StaticHttpHandler;
import org.glassfish.grizzly.http.util.Header;
import org.glassfish.grizzly.memory.Buffers;
import org.glassfish.grizzly.nio.transport.TCPNIOConnectorHandler;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Verifies the HTTP/2 responses are compressed according to the listener's compression configuration, as the HTTP/1.1
 * ones are (GitHub issue #2264).
 */
public class Http2CompressionTest extends AbstractHttp2Test {

    private static final byte[] LARGE_BODY = body(200_000);
    private static final byte[] SMALL_BODY = body(100);
    // exactly the initial connection window
    private static final byte[] WINDOW_BODY = body(65_535);
    private static final byte[] FAILING_WRITE = body(7);
    // random letters, written with writes larger than the output buffer, which hand the caller's byte[] down
    // (wrapped, not copied): the deflater output of some of the writes then is a single (non composite) buffer
    private static final byte[] RANDOM_BODY = randomBody(200 * 16384);

    private int port;
    private HttpServer httpServer;
    private Connection<?> connection;
    private ClientHandler clientHandler;
    private File cachedFile;

    @Before
    public void before() throws Exception {
        port = TestUtils.findAvailableTcpPort();

        cachedFile = File.createTempFile("grizzly-http2-compression", ".txt");
        cachedFile.deleteOnExit();
        Files.write(cachedFile.toPath(), LARGE_BODY);

        httpServer = createServer(null, port, false, true);
        final NetworkListener listener = httpServer.getListener("grizzly");
        listener.getKeepAlive().setIdleTimeoutInSeconds(-1);
        listener.getCompressionConfig().setCompressionMode(CompressionMode.ON);
        listener.getCompressionConfig().setCompressionMinSize(1024);
        listener.getFileCache().getCompressionConfig().setCompressionMode(CompressionMode.FORCE);

        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                writeInChunks(response, LARGE_BODY, 8192, false);
            }
        }, "/large");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                writeInChunks(response, LARGE_BODY, 1000, true);
            }
        }, "/flushed");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                // the minimum size applies to the responses of a known length, as for HTTP/1.1
                response.setContentLength(SMALL_BODY.length);
                response.getOutputStream().write(SMALL_BODY);
            }
        }, "/small");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                response.setHeader(Header.ContentEncoding, "br");
                response.getOutputStream().write(LARGE_BODY);
            }
        }, "/encoded");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
            }
        }, "/empty");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                response.setTrailers(() -> Map.of("checksum", "abc"));
                writeInChunks(response, LARGE_BODY, 8192, false);
            }
        }, "/trailers");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                writeInChunks(response, RANDOM_BODY, 16384, false);
            }
        }, "/large-writes");
        httpServer.getServerConfiguration().addHttpHandler(new StaticHttpHandler() {
            @Override
            protected void onMissingResource(final Request request, final Response response) throws Exception {
                response.setContentType("text/plain");
                addToFileCache(request, response, cachedFile);
                // differs from the file, so that the responses served from the cache can be told apart
                response.getOutputStream().write(SMALL_BODY);
            }
        }, "/cached");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                response.setContentLength(LARGE_BODY.length);
                if (Method.GET.equals(request.getMethod())) {
                    response.getOutputStream().write(LARGE_BODY);
                }
            }
        }, "/head");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                response.setContentLength(LARGE_BODY.length);
                if (Method.GET.equals(request.getMethod())) {
                    response.getOutputStream().write(LARGE_BODY);
                } else {
                    // commits the headers ahead of the (empty) content
                    response.flush();
                }
            }
        }, "/head-flushed");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                response.getOutputStream().write(LARGE_BODY);
            }
        }, "/failing");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                response.getOutputStream().write(WINDOW_BODY);
                response.flush();
                // the last write, which the encoding fails on
                response.getOutputStream().write(FAILING_WRITE);
            }
        }, "/failing-window");
        httpServer.start();

        final FilterChain serverChain = httpServer.getListener("grizzly").getFilterChain();
        final Http2ServerFilter http2ServerFilter = (Http2ServerFilter) serverChain.get(serverChain.indexOfType(Http2ServerFilter.class));
        http2ServerFilter.addContentEncoding(new FailingContentEncoding());

        clientHandler = new ClientHandler();
        connection = connect(true, clientHandler);
    }

    @After
    public void after() {
        if (cachedFile != null) {
            cachedFile.delete();
        }
        if (connection != null) {
            connection.closeSilently();
        }
        if (httpServer != null) {
            httpServer.shutdownNow();
        }
    }

    @Test
    public void largeResponseIsCompressed() throws Exception {
        final Result result = get("/large", "gzip");

        assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
        assertNull(result.response.getHeader(Header.ContentLength));
        // actually compressed, not just gzip framed (stored blocks would be larger than the body): the repetitive body
        // compresses to well below a tenth, while the exact size depends on the deflater and the write chunks
        assertTrue("compressed body expected, got " + result.body.length + " bytes", result.body.length < LARGE_BODY.length / 10);
        assertArrayEquals(LARGE_BODY, gunzip(result.body));
    }

    @Test
    public void contentEncodingIsReportedToTheProbes() throws Exception {
        // the probes of the HTTP codec filter, as for HTTP/1.1
        final AtomicInteger[] events = addContentEncodingProbe();

        final Result result = get("/large", "gzip");

        assertArrayEquals(LARGE_BODY, gunzip(result.body));
        assertContentEncodingEvents(events);
    }

    @Test
    public void http11ContentEncodingIsStillReportedToTheProbes() throws Exception {
        // the encoding code HTTP/1.1 shares with HTTP/2
        final AtomicInteger[] events = addContentEncodingProbe();

        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            final OutputStream os = socket.getOutputStream();
            os.write(("GET /large HTTP/1.1\r\nHost: localhost:" + port + "\r\nAccept-Encoding: gzip\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            os.flush();

            final ByteArrayOutputStream bos = new ByteArrayOutputStream();
            socket.getInputStream().transferTo(bos);
            final String response = bos.toString(StandardCharsets.ISO_8859_1);
            final String head = response.substring(0, response.indexOf("\r\n\r\n")).toLowerCase();

            assertTrue(head, head.startsWith("http/1.1 200"));
            assertTrue(head, head.contains("content-encoding: gzip"));
        }
        assertContentEncodingEvents(events);
    }

    /**
     * @return the counters of the content encoding events and of their result events
     */
    private AtomicInteger[] addContentEncodingProbe() {
        final AtomicInteger encodings = new AtomicInteger();
        final AtomicInteger results = new AtomicInteger();
        final FilterChain serverChain = httpServer.getListener("grizzly").getFilterChain();
        final org.glassfish.grizzly.http.HttpServerFilter codecFilter = (org.glassfish.grizzly.http.HttpServerFilter) serverChain
                .get(serverChain.indexOfType(org.glassfish.grizzly.http.HttpServerFilter.class));
        codecFilter.getMonitoringConfig().addProbes(new HttpProbe.Adapter() {
            @Override
            public void onContentEncodingSerializeEvent(Connection connection, HttpHeader header, Buffer buffer, ContentEncoding contentEncoding) {
                if ("gzip".equals(contentEncoding.getName())) {
                    encodings.incrementAndGet();
                }
            }

            @Override
            public void onContentEncodingSerializeResultEvent(Connection connection, HttpHeader header, Buffer result, ContentEncoding contentEncoding) {
                if ("gzip".equals(contentEncoding.getName())) {
                    results.incrementAndGet();
                }
            }
        });
        return new AtomicInteger[] { encodings, results };
    }

    private static void assertContentEncodingEvents(final AtomicInteger[] events) {
        final int encodings = events[0].get();
        final int results = events[1].get();
        // an event per chunk of the output buffer, along with a result event for those which produce output
        assertTrue(String.valueOf(encodings), encodings > 1);
        assertTrue(results + " of " + encodings, results > 0 && results <= encodings);
    }

    @Test
    public void upgradedResponseIsCompressed() throws Exception {
        // the response to the HTTP/1.1 request of an h2c upgrade is sent on HTTP/2 stream 1
        final ClientHandler upgradeHandler = new ClientHandler();
        final Connection<?> upgraded = connect(false, upgradeHandler);
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            final Result result = upgradeHandler.expect("/large", latch);
            final HttpRequestPacket request = HttpRequestPacket.builder().method(Method.GET).protocol(Protocol.HTTP_1_1).uri("/large")
                    .host("localhost:" + port).header(Header.AcceptEncoding, "gzip").build();
            upgraded.write(HttpContent.builder(request).content(Buffers.EMPTY_BUFFER).last(true).build());
            assertTrue(latch.await(10, TimeUnit.SECONDS));

            assertEquals(Protocol.HTTP_2_0, result.response.getProtocol());
            assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
            assertArrayEquals(LARGE_BODY, gunzip(result.body));
        } finally {
            upgraded.closeSilently();
        }
    }

    @Test
    public void largeWritesAreCompressed() throws Exception {
        // the deflater emits a small block now and then, which used to be replaced by the (consumed) uncompressed
        // write when the DATA frame was cloned for the output queue
        final Result result = get("/large-writes", "gzip");

        assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(RANDOM_BODY, gunzip(result.body));
    }

    @Test
    public void responseIsCompressedWithinSmallFlowControlWindow() throws Exception {
        // the encoded DATA has to be queued and split to fit the client's window
        final ClientHandler smallWindowHandler = new ClientHandler();
        final FilterChain clientChain = FilterChainBuilder.stateless().add(new TransportFilter()).add(rawContentHttpClientFilter())
                .add(new Http2ClientFilter(Http2Configuration.builder().priorKnowledge(true).initialWindowSize(1024).build()))
                .add(smallWindowHandler).build();
        final Connection<?> smallWindow = TCPNIOConnectorHandler.builder(httpServer.getListener("grizzly").getTransport()).processor(clientChain)
                .build().connect("localhost", port).get(10, TimeUnit.SECONDS);
        try {
            final CountDownLatch latch = new CountDownLatch(2);
            final Result random = smallWindowHandler.expect("/large-writes", latch);
            final Result large = smallWindowHandler.expect("/large", latch);
            smallWindow.write(request("/large-writes", "gzip"));
            smallWindow.write(request("/large", "gzip"));
            assertTrue(latch.await(30, TimeUnit.SECONDS));

            assertEquals("gzip", random.response.getHeader(Header.ContentEncoding));
            assertArrayEquals(RANDOM_BODY, gunzip(random.body));
            assertEquals("gzip", large.response.getHeader(Header.ContentEncoding));
            assertArrayEquals(LARGE_BODY, gunzip(large.body));
        } finally {
            smallWindow.closeSilently();
        }
    }

    @Test
    public void flushedResponseIsCompressed() throws Exception {
        // the small flushed writes keep the gzip encoder buffering, so some of them have nothing to send
        final Result result = get("/flushed", "gzip");

        assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(LARGE_BODY, gunzip(result.body));
    }

    @Test
    public void responseWithTrailersIsCompressed() throws Exception {
        final Result result = get("/trailers", "gzip");

        assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(LARGE_BODY, gunzip(result.body));
        assertNotNull(result.trailer);
        assertEquals("abc", result.trailer.getHeader("checksum"));
    }

    @Test
    public void concurrentStreamsAreCompressedIndependently() throws Exception {
        final int streams = 8;
        final Result[] results = new Result[streams];
        final CountDownLatch latch = new CountDownLatch(streams);
        for (int i = 0; i < streams; i++) {
            results[i] = clientHandler.expect("/large?n=" + i, latch);
        }
        for (int i = 0; i < streams; i++) {
            connection.write(request("/large?n=" + i, "gzip"));
        }
        assertTrue(latch.await(30, TimeUnit.SECONDS));

        for (Result result : results) {
            assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
            assertArrayEquals(LARGE_BODY, gunzip(result.body));
        }
    }

    @Test
    public void preCompressedCachedFileIsNotCompressedAgain() throws Exception {
        // the first request adds the file to the cache
        assertArrayEquals(SMALL_BODY, get("/cached", null).body);

        final Result compressed = get("/cached", "gzip");
        assertEquals("gzip", compressed.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(LARGE_BODY, gunzip(compressed.body));

        final Result plain = get("/cached", null);
        assertNull(plain.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(LARGE_BODY, plain.body);
    }

    @Test
    public void responseIsNotCompressedWithoutAcceptEncoding() throws Exception {
        final Result result = get("/large", null);

        assertNull(result.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(LARGE_BODY, result.body);
    }

    @Test
    public void responseBelowMinSizeIsNotCompressed() throws Exception {
        final Result result = get("/small", "gzip");

        assertNull(result.response.getHeader(Header.ContentEncoding));
        assertEquals(String.valueOf(SMALL_BODY.length), result.response.getHeader(Header.ContentLength));
        assertArrayEquals(SMALL_BODY, result.body);
    }

    @Test
    public void alreadyEncodedResponseIsNotCompressedAgain() throws Exception {
        final Result result = get("/encoded", "gzip, br");

        assertEquals("br", result.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(LARGE_BODY, result.body);
    }

    @Test
    public void emptyResponseIsNotCompressed() throws Exception {
        final Result result = get("/empty", "gzip");

        assertEquals(200, result.response.getStatus());
        assertNull(result.response.getHeader(Header.ContentEncoding));
        assertEquals(0, result.body.length);
    }

    @Test
    public void headResponseHasTheHeadersOfGetWithoutContent() throws Exception {
        for (String uri : new String[] { "/head", "/head-flushed" }) {
            final Result get = get(uri, "gzip");
            final Result head = send(Method.HEAD, uri, "gzip");

            // the headers of the GET response (RFC 9110, section 9.3.2)
            assertEquals(uri, 200, head.response.getStatus());
            assertEquals(uri, "gzip", get.response.getHeader(Header.ContentEncoding));
            assertEquals(uri, "gzip", head.response.getHeader(Header.ContentEncoding));
            assertNull(uri, get.response.getHeader(Header.ContentLength));
            assertNull(uri, head.response.getHeader(Header.ContentLength));
            assertArrayEquals(uri, LARGE_BODY, gunzip(get.body));
            // no content, which the encoding would produce out of an empty one, e.g. the gzip header and trailer
            assertEquals(uri, 0, head.body.length);
        }
    }

    @Test
    public void streamIsResetWhenContentEncodingFails() throws Exception {
        // a raw HTTP/2 client, as the RST_STREAM is what the test is about
        try (RawClient client = new RawClient(port, 65535)) {
            client.get(1, "/failing");

            Frame frame;
            while ((frame = client.read()).type != RawClient.RST_STREAM || frame.streamId != 1) {
                // no DATA, which would be malformed without HEADERS ahead of it (RFC 9113, section 8.1)
                assertFalse("DATA on stream 1", frame.type == RawClient.DATA && frame.streamId == 1);
            }
            assertEquals(RawClient.INTERNAL_ERROR, ByteBuffer.wrap(frame.payload).getInt());

            // the connection is still usable, and the stream gets nothing more
            client.ping();
            while ((frame = client.read()).type != RawClient.PING) {
                assertNotEquals("frame of type " + frame.type + " on stream 1", 1, frame.streamId);
            }
        }
    }

    @Test
    public void streamIsResetWithoutConnectionWindowLeft() throws Exception {
        // the data takes the whole connection window, and the client never updates it: flow control applies to DATA
        // only (RFC 9113, section 6.9), so the RST_STREAM must not wait for a WINDOW_UPDATE
        try (RawClient client = new RawClient(port, 1 << 20)) {
            client.get(1, "/failing-window");

            int dataBytes = 0;
            Frame frame;
            while ((frame = client.read()).type != RawClient.RST_STREAM || frame.streamId != 1) {
                if (frame.type == RawClient.DATA && frame.streamId == 1) {
                    dataBytes += frame.payload.length;
                }
            }
            assertEquals(RawClient.INTERNAL_ERROR, ByteBuffer.wrap(frame.payload).getInt());
            // the DATA still waiting in the connection's write queue may come after the RST_STREAM
            assertTrue(String.valueOf(dataBytes), dataBytes <= WINDOW_BODY.length);
        }
    }

    @Test
    public void http10ResponseIsStillNotCompressed() throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            final OutputStream os = socket.getOutputStream();
            os.write("GET /large HTTP/1.0\r\nAccept-Encoding: gzip\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            os.flush();

            final ByteArrayOutputStream bos = new ByteArrayOutputStream();
            socket.getInputStream().transferTo(bos);
            final String response = bos.toString(StandardCharsets.ISO_8859_1);
            final String head = response.substring(0, response.indexOf("\r\n\r\n")).toLowerCase();

            assertTrue(head, head.startsWith("http/1.1 200"));
            assertFalse(head, head.contains("content-encoding"));
        }
    }

    // -------------------------------------------------------- Private Methods

    private Connection<?> connect(final boolean priorKnowledge, final ClientHandler handler) throws Exception {
        final FilterChainBuilder builder = createClientFilterChainAsBuilder(false, priorKnowledge, handler);
        builder.set(builder.indexOfType(HttpClientFilter.class), rawContentHttpClientFilter());
        final FilterChain clientChain = builder.build();
        return TCPNIOConnectorHandler.builder(httpServer.getListener("grizzly").getTransport()).processor(clientChain).build()
                .connect("localhost", port).get(10, TimeUnit.SECONDS);
    }

    /**
     * @return a client HTTP codec filter without content encodings, so the client gets the content the way the server
     * has sent it
     */
    private static HttpClientFilter rawContentHttpClientFilter() {
        final HttpClientFilter httpClientFilter = new HttpClientFilter();
        for (final ContentEncoding contentEncoding : httpClientFilter.getContentEncodings()) {
            httpClientFilter.removeContentEncoding(contentEncoding);
        }
        return httpClientFilter;
    }

    private Result get(final String uri, final String acceptEncoding) throws Exception {
        return send(Method.GET, uri, acceptEncoding);
    }

    private Result send(final Method method, final String uri, final String acceptEncoding) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final Result result = clientHandler.expect(uri, latch);
        connection.write(request(method, uri, acceptEncoding));
        assertTrue(latch.await(10, TimeUnit.SECONDS));
        assertNotNull(result.response);
        return result;
    }

    private HttpContent request(final String uri, final String acceptEncoding) {
        return request(Method.GET, uri, acceptEncoding);
    }

    private HttpContent request(final Method method, final String uri, final String acceptEncoding) {
        final int queryIdx = uri.indexOf('?');
        final HttpRequestPacket.Builder builder = HttpRequestPacket.builder().method(method).protocol(Protocol.HTTP_2_0)
                .uri(queryIdx == -1 ? uri : uri.substring(0, queryIdx)).host("localhost:" + port);
        if (queryIdx != -1) {
            builder.query(uri.substring(queryIdx + 1));
        }
        if (acceptEncoding != null) {
            builder.header(Header.AcceptEncoding, acceptEncoding);
        }
        return HttpContent.builder(builder.build()).content(Buffers.EMPTY_BUFFER).last(true).build();
    }

    private static void writeInChunks(final Response response, final byte[] body, final int chunkSize, final boolean flush) throws IOException {
        final OutputStream os = response.getOutputStream();
        for (int offset = 0; offset < body.length; offset += chunkSize) {
            os.write(body, offset, Math.min(chunkSize, body.length - offset));
            if (flush) {
                os.flush();
            }
        }
    }

    private static byte[] body(final int size) {
        final byte[] pattern = "the quick brown fox jumps over the lazy dog ".getBytes(StandardCharsets.US_ASCII);
        final byte[] body = new byte[size];
        for (int i = 0; i < size; i++) {
            body[i] = pattern[i % pattern.length];
        }
        return body;
    }

    private static byte[] randomBody(final int size) {
        final Random random = new Random(26);
        final byte[] body = new byte[size];
        for (int i = 0; i < size; i++) {
            body[i] = (byte) ('a' + random.nextInt(26));
        }
        return body;
    }

    private static byte[] gunzip(final byte[] compressed) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return in.readAllBytes();
        }
    }

    /**
     * Fails to encode the responses to /failing, and the last write of the responses to /failing-window (passing the
     * earlier writes through), as a misbehaving custom encoding would.
     */
    private static final class FailingContentEncoding implements ContentEncoding {
        @Override
        public String getName() {
            return "failing";
        }

        @Override
        public String[] getAliases() {
            return new String[] { "failing" };
        }

        @Override
        public boolean wantDecode(final HttpHeader header) {
            return false;
        }

        @Override
        public boolean wantEncode(final HttpHeader header) {
            return ((HttpResponsePacket) header).getRequest().getRequestURI().startsWith("/failing");
        }

        @Override
        public ParsingResult decode(final Connection connection, final HttpContent httpContent) {
            throw new UnsupportedOperationException();
        }

        @Override
        public HttpContent encode(final Connection connection, final HttpContent httpContent) {
            final String uri = ((HttpResponsePacket) httpContent.getHttpHeader()).getRequest().getRequestURI();
            if ("/failing".equals(uri) || httpContent.getContent().remaining() == FAILING_WRITE.length) {
                throw new IllegalStateException("encoding failure");
            }
            return httpContent;
        }
    }

    private static final class Frame {
        private final int type;
        private final int streamId;
        private final byte[] payload;

        private Frame(final int type, final int streamId, final byte[] payload) {
            this.type = type;
            this.streamId = streamId;
            this.payload = payload;
        }
    }

    /**
     * A minimal prior-knowledge HTTP/2 client, which sees the frames as they are.
     */
    private static final class RawClient implements AutoCloseable {
        private static final int DATA = 0x0;
        private static final int HEADERS = 0x1;
        private static final int RST_STREAM = 0x3;
        private static final int SETTINGS = 0x4;
        private static final int PING = 0x6;
        private static final int FLAG_ACK = 0x1;
        private static final int INTERNAL_ERROR = 0x2;

        private final int port;
        private final Socket socket;
        private final OutputStream out;
        private final DataInputStream in;

        RawClient(final int port, final int initialWindowSize) throws IOException {
            this.port = port;
            socket = new Socket("localhost", port);
            socket.setSoTimeout(10_000);
            out = socket.getOutputStream();
            in = new DataInputStream(socket.getInputStream());
            out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            // SETTINGS_INITIAL_WINDOW_SIZE, which doesn't apply to the connection window
            write(SETTINGS, 0, 0, ByteBuffer.allocate(6).putShort((short) 0x4).putInt(initialWindowSize).array());
        }

        void get(final int streamId, final String path) throws IOException {
            final ByteArrayOutputStream headerBlock = new ByteArrayOutputStream();
            literalHeader(headerBlock, ":method", "GET");
            literalHeader(headerBlock, ":scheme", "http");
            literalHeader(headerBlock, ":path", path);
            literalHeader(headerBlock, ":authority", "localhost:" + port);
            write(HEADERS, 0x4 | 0x1, streamId, headerBlock.toByteArray()); // END_HEADERS | END_STREAM
        }

        void ping() throws IOException {
            write(PING, 0, 0, new byte[8]);
        }

        /**
         * Reads the next frame, acknowledging the SETTINGS and leaving out the acknowledgements.
         */
        Frame read() throws IOException {
            while (true) {
                final int length = in.readUnsignedShort() << 8 | in.readUnsignedByte();
                final int type = in.readUnsignedByte();
                final int flags = in.readUnsignedByte();
                final int streamId = in.readInt() & 0x7FFFFFFF;
                final byte[] payload = new byte[length];
                in.readFully(payload);
                if (type == SETTINGS && (flags & FLAG_ACK) == 0) {
                    write(SETTINGS, FLAG_ACK, 0, new byte[0]);
                } else if ((type != SETTINGS && type != PING) || (flags & FLAG_ACK) != 0) {
                    return new Frame(type, streamId, payload);
                }
            }
        }

        private void write(final int type, final int flags, final int streamId, final byte[] payload) throws IOException {
            final ByteBuffer header = ByteBuffer.allocate(9);
            header.put((byte) (payload.length >>> 16)).put((byte) (payload.length >>> 8)).put((byte) payload.length);
            header.put((byte) type).put((byte) flags).putInt(streamId);
            out.write(header.array());
            out.write(payload);
            out.flush();
        }

        private static void literalHeader(final ByteArrayOutputStream headerBlock, final String name, final String value) {
            // literal header field without indexing, new name, no Huffman coding (RFC 7541, section 6.2.2)
            headerBlock.write(0);
            for (String s : new String[] { name, value }) {
                final byte[] bytes = s.getBytes(StandardCharsets.US_ASCII);
                headerBlock.write(bytes.length);
                headerBlock.write(bytes, 0, bytes.length);
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static final class Result {
        private final ByteArrayOutputStream bodyStream = new ByteArrayOutputStream();
        private volatile HttpResponsePacket response;
        private volatile byte[] body;
        private volatile HttpTrailer trailer;
    }

    private static final class ClientHandler extends BaseFilter {
        private final Map<String, Result> results = new ConcurrentHashMap<>();
        private final Map<String, CountDownLatch> latches = new ConcurrentHashMap<>();

        Result expect(final String uri, final CountDownLatch latch) {
            final Result result = new Result();
            results.put(uri, result);
            latches.put(uri, latch);
            return result;
        }

        @Override
        public NextAction handleRead(final FilterChainContext ctx) throws IOException {
            final HttpContent httpContent = ctx.getMessage();
            final HttpResponsePacket response = (HttpResponsePacket) httpContent.getHttpHeader();
            final HttpRequestPacket request = response.getRequest();
            final String query = request.getQueryString();
            final String uri = query == null ? request.getRequestURI() : request.getRequestURI() + '?' + query;

            final Result result = results.get(uri);
            synchronized (result) {
                final byte[] bytes = new byte[httpContent.getContent().remaining()];
                httpContent.getContent().get(bytes);
                result.bodyStream.write(bytes);
                if (HttpTrailer.isTrailer(httpContent)) {
                    result.trailer = (HttpTrailer) httpContent;
                }
                if (httpContent.isLast()) {
                    result.body = result.bodyStream.toByteArray();
                    result.response = response;
                    latches.get(uri).countDown();
                }
            }
            return ctx.getStopAction();
        }
    }
}
