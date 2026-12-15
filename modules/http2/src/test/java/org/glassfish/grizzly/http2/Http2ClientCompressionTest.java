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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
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
import org.glassfish.grizzly.http.EncodingFilter;
import org.glassfish.grizzly.http.GZipContentEncoding;
import org.glassfish.grizzly.http.HttpClientFilter;
import org.glassfish.grizzly.http.HttpContent;
import org.glassfish.grizzly.http.HttpHeader;
import org.glassfish.grizzly.http.HttpProbe;
import org.glassfish.grizzly.http.HttpRequestPacket;
import org.glassfish.grizzly.http.HttpResponsePacket;
import org.glassfish.grizzly.http.HttpTrailer;
import org.glassfish.grizzly.http.Method;
import org.glassfish.grizzly.http.Protocol;
import org.glassfish.grizzly.http.server.HttpHandler;
import org.glassfish.grizzly.http.server.HttpServer;
import org.glassfish.grizzly.http.server.NetworkListener;
import org.glassfish.grizzly.http.server.Request;
import org.glassfish.grizzly.http.server.Response;
import org.glassfish.grizzly.http.util.Header;
import org.glassfish.grizzly.memory.Buffers;
import org.glassfish.grizzly.memory.MemoryManager;
import org.glassfish.grizzly.nio.transport.TCPNIOConnectorHandler;
import org.glassfish.grizzly.utils.Charsets;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The HTTP/2 client applies the content encodings of the {@link HttpClientFilter} of its filter chain, the way the
 * HTTP/1.1 client does: by default the gzip and lzma responses are decoded, and the request content is encoded by the
 * encodings whose {@link EncodingFilter} wants it.
 */
public class Http2ClientCompressionTest extends AbstractHttp2Test {

    private static final byte[] BODY = body(20_000);

    private static final String REQUEST_CONTENT_ENCODING_HEADER = "x-request-content-encoding";
    private static final String REQUEST_CONTENT_LENGTH_HEADER = "x-request-content-length";

    private int port;
    private HttpServer httpServer;
    private Connection<?> connection;

    @Before
    public void before() throws Exception {
        port = TestUtils.findAvailableTcpPort();
        httpServer = createServer(null, port, false);
        final NetworkListener listener = httpServer.getListener("grizzly");
        listener.getKeepAlive().setIdleTimeoutInSeconds(-1);
        listener.getCompressionConfig().setCompressionMode(CompressionMode.ON);
        listener.getCompressionConfig().setCompressionMinSize(1);
        listener.getCompressionConfig().setDecompressionEnabled(true);

        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                if (Method.HEAD.equals(request.getMethod())) {
                    // commits the headers ahead of the (empty) content, so they don't end the stream
                    response.flush();
                } else {
                    response.getOutputStream().write(BODY);
                }
            }
        }, "/text");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                response.setContentType("text/plain");
                response.setTrailers(() -> Map.of("checksum", "abc"));
                response.getOutputStream().write(BODY);
            }
        }, "/trailers");
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                // no content, so the headers end the stream
                response.setHeader(Header.ContentEncoding, "gzip");
            }
        }, "/no-content");
        // echoes the request content as the server application reads it, along with what it sees of the request
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(Request request, Response response) throws Exception {
                final byte[] read = readAll(request.getInputStream());
                response.setContentType("application/octet-stream");
                response.setHeader(REQUEST_CONTENT_ENCODING_HEADER, String.valueOf(request.getHeader(Header.ContentEncoding)));
                response.setHeader(REQUEST_CONTENT_LENGTH_HEADER, String.valueOf(request.getContentLengthLong()));
                response.getOutputStream().write(read);
            }
        }, "/echo");
        httpServer.start();
    }

    @After
    public void after() {
        if (connection != null) {
            connection.closeSilently();
        }
        if (httpServer != null) {
            httpServer.shutdownNow();
        }
    }

    @Test
    public void responseIsDecompressed() throws Exception {
        final Result result = send(connect(true, new HttpClientFilter()), get("/text", Protocol.HTTP_2_0));

        assertEquals(Protocol.HTTP_2_0, result.response.getProtocol());
        // the header is kept by default, as for HTTP/1.1
        assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(BODY, result.body);
    }

    @Test
    public void http11ResponseIsDecompressedTheSameWay() throws Exception {
        final ClientHandler handler = new ClientHandler();
        final FilterChain clientChain = FilterChainBuilder.stateless().add(new TransportFilter()).add(new HttpClientFilter()).add(handler).build();
        final Result result = send(connect(clientChain, handler), get("/text", Protocol.HTTP_1_1));

        assertEquals(Protocol.HTTP_1_1, result.response.getProtocol());
        assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(BODY, result.body);
    }

    @Test
    public void upgradedResponseIsDecompressed() throws Exception {
        // the response to the HTTP/1.1 request of an h2c upgrade comes on HTTP/2 stream 1
        final Result result = send(connect(false, new HttpClientFilter()), get("/text", Protocol.HTTP_1_1));

        assertEquals(Protocol.HTTP_2_0, result.response.getProtocol());
        assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(BODY, result.body);
    }

    @Test
    public void handledContentEncodingHeaderIsRemoved() throws Exception {
        final HttpClientFilter httpClientFilter = new HttpClientFilter();
        httpClientFilter.setRemoveHandledContentEncodingHeaders(true);
        final Result result = send(connect(true, httpClientFilter), get("/text", Protocol.HTTP_2_0));

        assertNull(result.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(BODY, result.body);
    }

    @Test
    public void responseWithTrailersIsDecompressedWithoutTheHandledContentEncodingHeader() throws Exception {
        // removing the Content-Encoding header moves the last header into its place: the trailers are still told apart
        final HttpClientFilter httpClientFilter = new HttpClientFilter();
        httpClientFilter.setRemoveHandledContentEncodingHeaders(true);
        final Result result = send(connect(true, httpClientFilter), get("/trailers", Protocol.HTTP_2_0));

        assertNull(result.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(BODY, result.body);
        assertNotNull(result.trailer);
        assertEquals("abc", result.trailer.getHeader("checksum"));
    }

    @Test
    public void headResponseIsNotDecoded() throws Exception {
        final HttpClientFilter httpClientFilter = new HttpClientFilter();
        httpClientFilter.setRemoveHandledContentEncodingHeaders(true);
        final HttpContent head = request(Method.HEAD, "/text", Protocol.HTTP_2_0, "gzip", Buffers.EMPTY_BUFFER, -1);
        final Result result = send(connect(true, httpClientFilter), head);

        // a HEAD response has no content, so its Content-Encoding header names no coding the client has decoded, as for
        // HTTP/1.1
        assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
        assertEquals(0, result.body.length);
    }

    @Test
    public void responseWithoutContentIsNotDecoded() throws Exception {
        final HttpClientFilter httpClientFilter = new HttpClientFilter();
        httpClientFilter.setRemoveHandledContentEncodingHeaders(true);
        final Result result = send(connect(true, httpClientFilter), get("/no-content", Protocol.HTTP_2_0));

        assertEquals(200, result.response.getStatus());
        // the headers have ended the stream: no content, so no coding the client has decoded
        assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
        assertEquals(0, result.body.length);
    }

    @Test
    public void responseIsNotDecompressedWithoutContentEncodings() throws Exception {
        final Result result = send(connect(true, httpClientFilterWithout()), get("/text", Protocol.HTTP_2_0));

        assertEquals("gzip", result.response.getHeader(Header.ContentEncoding));
        assertArrayEquals(BODY, gunzip(result.body));
    }

    @Test
    public void contentDecodingIsReportedToTheProbes() throws Exception {
        final HttpClientFilter httpClientFilter = new HttpClientFilter();
        final AtomicInteger[] events = addContentEncodingProbe(httpClientFilter);
        final Result result = send(connect(true, httpClientFilter), get("/text", Protocol.HTTP_2_0));

        assertArrayEquals(BODY, result.body);
        assertTrue("content decoding events: " + events[0], events[0].get() > 0);
        assertTrue("content decoding result events: " + events[1], events[1].get() > 0);
    }

    @Test
    public void requestIsCompressed() throws Exception {
        final HttpClientFilter httpClientFilter = httpClientFilterWithout();
        httpClientFilter.addContentEncoding(requestGZipContentEncoding());
        final AtomicInteger[] events = addContentEncodingProbe(httpClientFilter);
        // the length of the content as given, which the encoded content doesn't have
        final HttpContent post = request(Method.POST, "/echo", Protocol.HTTP_2_0, null, Buffers.wrap(MemoryManager.DEFAULT_MEMORY_MANAGER, BODY), BODY.length);
        final Result result = send(connect(true, httpClientFilter), post);

        assertEquals("gzip", result.response.getHeader(REQUEST_CONTENT_ENCODING_HEADER));
        assertEquals("-1", result.response.getHeader(REQUEST_CONTENT_LENGTH_HEADER));
        // decompressed by the server
        assertArrayEquals(BODY, result.body);
        assertTrue("content encoding events: " + events[2], events[2].get() > 0);
        assertTrue("content encoding result events: " + events[3], events[3].get() > 0);
    }

    @Test
    public void requestIsCompressedOnUpgradedConnection() throws Exception {
        // after the h2c upgrade, the client preface goes through the HTTP codec filter, which must leave it as is
        final HttpClientFilter httpClientFilter = httpClientFilterWithout();
        httpClientFilter.addContentEncoding(requestGZipContentEncoding());
        final Connection<?> upgraded = connect(false, httpClientFilter);
        assertEquals(Protocol.HTTP_2_0, send(upgraded, get("/text", Protocol.HTTP_1_1)).response.getProtocol());

        final HttpContent post = request(Method.POST, "/echo", Protocol.HTTP_2_0, null, Buffers.wrap(MemoryManager.DEFAULT_MEMORY_MANAGER, BODY), -1);
        final Result result = send(upgraded, post);

        assertEquals(Protocol.HTTP_2_0, result.response.getProtocol());
        assertEquals("gzip", result.response.getHeader(REQUEST_CONTENT_ENCODING_HEADER));
        assertArrayEquals(BODY, result.body);
    }

    @Test
    public void eachConnectionUsesTheHttpCodecFilterOfItsFilterChain() throws Exception {
        // one HTTP/2 filter in two filter chains, whose HTTP codec filters differ
        final Http2ClientFilter http2ClientFilter = new Http2ClientFilter(Http2Configuration.builder().priorKnowledge(true).build());
        final HttpClientFilter removing = new HttpClientFilter();
        removing.setRemoveHandledContentEncodingHeaders(true);
        final Connection<?>[] connections = new Connection<?>[2];
        final HttpClientFilter[] httpClientFilters = { new HttpClientFilter(), removing };
        try {
            for (int i = 0; i < 2; i++) {
                final ClientHandler handler = new ClientHandler();
                final FilterChain clientChain = FilterChainBuilder.stateless().add(new TransportFilter()).add(httpClientFilters[i]).add(http2ClientFilter)
                        .add(handler).build();
                connections[i] = connect(clientChain, handler);
            }

            final Result kept = send(connections[0], get("/text", Protocol.HTTP_2_0));
            final Result removed = send(connections[1], get("/text", Protocol.HTTP_2_0));

            assertEquals("gzip", kept.response.getHeader(Header.ContentEncoding));
            assertNull(removed.response.getHeader(Header.ContentEncoding));
            assertArrayEquals(BODY, kept.body);
            assertArrayEquals(BODY, removed.body);
        } finally {
            for (Connection<?> c : connections) {
                if (c != null) {
                    c.closeSilently();
                }
            }
        }
    }

    @Test
    public void requestWithoutContentIsNotEncoded() throws Exception {
        final HttpClientFilter httpClientFilter = httpClientFilterWithout();
        httpClientFilter.addContentEncoding(requestGZipContentEncoding());
        final Result result = send(connect(true, httpClientFilter), request(Method.DELETE, "/echo", Protocol.HTTP_2_0, null, Buffers.EMPTY_BUFFER, -1));

        assertEquals("null", result.response.getHeader(REQUEST_CONTENT_ENCODING_HEADER));
        assertEquals(0, result.body.length);
    }

    // --------------------------------------------------------------------------------------------------- helpers

    private Connection<?> connect(final boolean priorKnowledge, final HttpClientFilter httpClientFilter) throws Exception {
        final ClientHandler handler = new ClientHandler();
        final FilterChainBuilder builder = createClientFilterChainAsBuilder(false, priorKnowledge, handler);
        builder.set(builder.indexOfType(HttpClientFilter.class), httpClientFilter);
        return connect(builder.build(), handler);
    }

    private Connection<?> connect(final FilterChain clientChain, final ClientHandler handler) throws Exception {
        connection = TCPNIOConnectorHandler.builder(httpServer.getListener("grizzly").getTransport()).processor(clientChain).build()
                .connect("localhost", port).get(10, TimeUnit.SECONDS);
        connection.getAttributes().setAttribute(ClientHandler.class.getName(), handler);
        return connection;
    }

    private static Result send(final Connection<?> connection, final HttpContent request) throws Exception {
        final ClientHandler handler = (ClientHandler) connection.getAttributes().getAttribute(ClientHandler.class.getName());
        final CountDownLatch latch = new CountDownLatch(1);
        final Result result = handler.expect(((HttpRequestPacket) request.getHttpHeader()).getRequestURI(), latch);
        connection.write(request);
        assertTrue("response received", latch.await(10, TimeUnit.SECONDS));
        return result;
    }

    private HttpContent get(final String uri, final Protocol protocol) {
        return request(Method.GET, uri, protocol, "gzip", Buffers.EMPTY_BUFFER, -1);
    }

    private HttpContent request(final Method method, final String uri, final Protocol protocol, final String acceptEncoding, final Buffer content,
            final long contentLength) {
        final HttpRequestPacket.Builder builder = HttpRequestPacket.builder().method(method).protocol(protocol).uri(uri).host("localhost:" + port);
        if (acceptEncoding != null) {
            builder.header(Header.AcceptEncoding, acceptEncoding);
        }
        if (contentLength != -1) {
            builder.contentLength(contentLength);
        }
        return HttpContent.builder(builder.build()).content(content).last(true).build();
    }

    /**
     * @return a client HTTP codec filter without content encodings, so the client gets the content the way the server
     * has sent it
     */
    private static HttpClientFilter httpClientFilterWithout() {
        final HttpClientFilter httpClientFilter = new HttpClientFilter();
        for (final ContentEncoding contentEncoding : httpClientFilter.getContentEncodings()) {
            httpClientFilter.removeContentEncoding(contentEncoding);
        }
        return httpClientFilter;
    }

    /**
     * @return a gzip encoding, which encodes the content of the requests other than GET, and decodes the response
     * content; it would encode the client preface, the PRI request, if it was given the chance
     */
    private static GZipContentEncoding requestGZipContentEncoding() {
        return new GZipContentEncoding(GZipContentEncoding.DEFAULT_IN_BUFFER_SIZE, GZipContentEncoding.DEFAULT_OUT_BUFFER_SIZE, new EncodingFilter() {
            @Override
            public boolean applyEncoding(final HttpHeader httpPacket) {
                // not GET, as the HTTP/1.1 codec would encode the empty content of the HTTP/1.1 upgrade request
                return httpPacket.isRequest() && !Method.GET.equals(((HttpRequestPacket) httpPacket).getMethod());
            }

            @Override
            public boolean applyDecoding(final HttpHeader httpPacket) {
                return !httpPacket.isRequest();
            }
        });
    }

    /**
     * @return the counters of the gzip decoding, decoding result, encoding and encoding result events
     */
    private static AtomicInteger[] addContentEncodingProbe(final HttpClientFilter httpClientFilter) {
        final AtomicInteger[] events = { new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), new AtomicInteger() };
        httpClientFilter.getMonitoringConfig().addProbes(new HttpProbe.Adapter() {
            @Override
            public void onContentEncodingParseEvent(Connection connection, HttpHeader header, Buffer buffer, ContentEncoding contentEncoding) {
                count(events[0], contentEncoding);
            }

            @Override
            public void onContentEncodingParseResultEvent(Connection connection, HttpHeader header, Buffer result, ContentEncoding contentEncoding) {
                count(events[1], contentEncoding);
            }

            @Override
            public void onContentEncodingSerializeEvent(Connection connection, HttpHeader header, Buffer buffer, ContentEncoding contentEncoding) {
                count(events[2], contentEncoding);
            }

            @Override
            public void onContentEncodingSerializeResultEvent(Connection connection, HttpHeader header, Buffer result, ContentEncoding contentEncoding) {
                count(events[3], contentEncoding);
            }

            private void count(final AtomicInteger counter, final ContentEncoding contentEncoding) {
                if ("gzip".equals(contentEncoding.getName())) {
                    counter.incrementAndGet();
                }
            }
        });
        return events;
    }

    private static byte[] body(final int size) {
        final StringBuilder sb = new StringBuilder(size);
        while (sb.length() < size) {
            sb.append("The HTTP/2 client decodes the content the HTTP/1.1 client decodes. ");
        }
        return sb.substring(0, size).getBytes(Charsets.ASCII_CHARSET);
    }

    private static byte[] gunzip(final byte[] compressed) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return readAll(in);
        }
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
            final String uri = response.getRequest().getRequestURI();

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
