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
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.filterchain.BaseFilter;
import org.glassfish.grizzly.filterchain.FilterChain;
import org.glassfish.grizzly.filterchain.FilterChainContext;
import org.glassfish.grizzly.filterchain.NextAction;
import org.glassfish.grizzly.http.HttpContent;
import org.glassfish.grizzly.http.HttpRequestPacket;
import org.glassfish.grizzly.http.HttpResponsePacket;
import org.glassfish.grizzly.http.Method;
import org.glassfish.grizzly.http.Protocol;
import org.glassfish.grizzly.http.server.HttpHandler;
import org.glassfish.grizzly.http.server.HttpServer;
import org.glassfish.grizzly.http.server.NetworkListener;
import org.glassfish.grizzly.http.server.Request;
import org.glassfish.grizzly.http.server.Response;
import org.glassfish.grizzly.http.server.StaticHttpHandler;
import org.glassfish.grizzly.http.server.filecache.FileCache;
import org.glassfish.grizzly.http.server.filecache.FileCache.CacheType;
import org.glassfish.grizzly.http.server.filecache.FileCacheEntry;
import org.glassfish.grizzly.http.server.filecache.FileCacheProbe;
import org.glassfish.grizzly.memory.Buffers;
import org.glassfish.grizzly.nio.transport.TCPNIOConnectorHandler;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * With sendfile enabled, the files served over cleartext HTTP/2 are sent in DATA frames rather than by a zero-copy file
 * transfer, which used to be written to the connection outside of any frame.
 */
public class Http2SendFileTest extends AbstractHttp2Test {

    private static final byte[] CONTENT = content(100_000);

    private int port;
    private File docRoot;
    private HttpServer httpServer;

    @Before
    public void before() throws Exception {
        port = TestUtils.findAvailableTcpPort();
        docRoot = Files.createTempDirectory("grizzly-http2-sendfile").toFile();
        Files.write(new File(docRoot, "file.txt").toPath(), CONTENT);
    }

    @After
    public void after() {
        if (httpServer != null) {
            httpServer.shutdownNow();
        }
        final File[] files = docRoot.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        docRoot.delete();
    }

    @Test
    public void staticFileIsFramed() throws Exception {
        startServer(false);

        for (int i = 0; i < 3; i++) {
            assertArrayEquals(CONTENT, get(true, "/file.txt"));
        }
    }

    @Test
    public void staticFileIsFramedOnUpgradedConnection() throws Exception {
        startServer(false);

        // the HTTP/1.1 request of an h2c upgrade is answered on HTTP/2 stream 1
        assertArrayEquals(CONTENT, get(false, "/file.txt"));
    }

    @Test
    public void cachedFileIsFramed() throws Exception {
        final List<CacheType> hits = new CopyOnWriteArrayList<>();
        startServer(true, new FileCacheProbe.Adapter() {
            @Override
            public void onEntryHitEvent(final FileCache fileCache, final FileCacheEntry entry) {
                hits.add(entry.type);
            }
        });
        // keep the entries out of memory, so that they are served from the file
        final NetworkListener listener = httpServer.getListener("grizzly");
        listener.getFileCache().setMaxLargeFileCacheSize(0);
        listener.getFileCache().setMaxSmallFileCacheSize(0);

        // the first request adds the file to the cache, the next ones are served from there
        for (int i = 0; i < 3; i++) {
            assertArrayEquals(CONTENT, get(true, "/file.txt"));
        }
        assertEquals(List.of(CacheType.FILE, CacheType.FILE), hits);
    }

    @Test
    public void sendFileIsReportedDisabledForHttp2Only() throws Exception {
        startServer(false);

        assertEquals("false", new String(get(true, "/sendfile-enabled"), StandardCharsets.US_ASCII));

        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            final OutputStream os = socket.getOutputStream();
            os.write("GET /sendfile-enabled HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            os.flush();
            final String response = new String(readAll(socket.getInputStream()), StandardCharsets.US_ASCII);
            assertTrue(response, response.endsWith("\r\n\r\ntrue"));
        }
    }

    @Test
    public void staticFileIsStillSentOverHttp11() throws Exception {
        startServer(false);

        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            final OutputStream os = socket.getOutputStream();
            os.write("GET /file.txt HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            os.flush();
            final byte[] response = readAll(socket.getInputStream());
            final String text = new String(response, StandardCharsets.ISO_8859_1);
            final int bodyStart = text.indexOf("\r\n\r\n") + 4;
            assertTrue(text.substring(0, bodyStart), text.startsWith("HTTP/1.1 200"));
            final byte[] body = new byte[response.length - bodyStart];
            System.arraycopy(response, bodyStart, body, 0, body.length);
            assertArrayEquals(CONTENT, body);
        }
    }

    // -------------------------------------------------------- Private Methods

    private void startServer(final boolean fileCache, final FileCacheProbe... probes) throws Exception {
        httpServer = createServer(null, port, false, fileCache);
        httpServer.getServerConfiguration().getMonitoringConfig().getFileCacheConfig().addProbes(probes);
        httpServer.getListener("grizzly").setSendFileEnabled(true);
        httpServer.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                response.setContentType("text/plain");
                response.getWriter().write(String.valueOf(request.getAttribute(Request.SEND_FILE_ENABLED_ATTR)));
            }
        }, "/sendfile-enabled");
        httpServer.getServerConfiguration().addHttpHandler(new StaticHttpHandler(docRoot.getAbsolutePath()), "/");
        httpServer.start();
    }

    private byte[] get(final boolean priorKnowledge, final String uri) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<HttpResponsePacket> response = new AtomicReference<>();
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        final FilterChain clientChain = createClientFilterChainAsBuilder(false, priorKnowledge, new BaseFilter() {
            @Override
            public NextAction handleRead(final FilterChainContext ctx) throws IOException {
                final HttpContent httpContent = ctx.getMessage();
                final byte[] bytes = new byte[httpContent.getContent().remaining()];
                httpContent.getContent().get(bytes);
                body.write(bytes);
                if (httpContent.isLast()) {
                    response.set((HttpResponsePacket) httpContent.getHttpHeader());
                    latch.countDown();
                }
                return ctx.getStopAction();
            }
        }).build();

        final Connection<?> connection = TCPNIOConnectorHandler.builder(httpServer.getListener("grizzly").getTransport()).processor(clientChain)
                .build().connect("localhost", port).get(10, TimeUnit.SECONDS);
        try {
            final HttpRequestPacket request = HttpRequestPacket.builder().method(Method.GET)
                    .protocol(priorKnowledge ? Protocol.HTTP_2_0 : Protocol.HTTP_1_1).uri(uri).host("localhost:" + port).build();
            connection.write(HttpContent.builder(request).content(Buffers.EMPTY_BUFFER).last(true).build());
            assertTrue("no complete response", latch.await(10, TimeUnit.SECONDS));

            assertNotNull(response.get());
            assertEquals(Protocol.HTTP_2_0, response.get().getProtocol());
            assertEquals(200, response.get().getStatus());
            assertTrue("the connection was broken", connection.isOpen());
            return body.toByteArray();
        } finally {
            connection.closeSilently();
        }
    }

    private static byte[] readAll(final InputStream in) throws IOException {
        final ByteArrayOutputStream bos = new ByteArrayOutputStream();
        in.transferTo(bos);
        return bos.toByteArray();
    }

    private static byte[] content(final int size) {
        final byte[] content = new byte[size];
        for (int i = 0; i < size; i++) {
            content[i] = (byte) ('a' + i % 26);
        }
        return content;
    }
}
