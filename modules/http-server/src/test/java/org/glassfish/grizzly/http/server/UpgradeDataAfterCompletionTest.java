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

package org.glassfish.grizzly.http.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.glassfish.grizzly.ReadHandler;
import org.glassfish.grizzly.filterchain.BaseFilter;
import org.glassfish.grizzly.filterchain.FilterChainContext;
import org.glassfish.grizzly.filterchain.NextAction;
import org.glassfish.grizzly.http.HttpContent;
import org.glassfish.grizzly.http.io.NIOInputStream;
import org.glassfish.grizzly.strategies.WorkerThreadIOStrategy;
import org.junit.Test;

/**
 * Data read from an upgraded connection must not be dispatched as a new HTTP request when it reaches the
 * {@link HttpServerFilter} only while the upgraded request is being completed by another thread.
 * <p>
 * This happens e.g. with WebSockets over the Servlet upgrade: the application closes the session from its own thread,
 * which resumes the suspended response, while a worker is still delivering a frame read from the connection. The
 * completion removes the request in progress before it recycles the request: the frame used to be dispatched as a new
 * HTTP request on the same request packet, which the completing thread then reset under it.
 */
public class UpgradeDataAfterCompletionTest {

    private static final long TIMEOUT_SECONDS = 5;

    @Test
    public void lateUpgradeDataIsNotDispatchedAsANewRequest() throws Exception {
        final AtomicInteger services = new AtomicInteger();
        final CountDownLatch dataRead = new CountDownLatch(1);
        final CountDownLatch completing = new CountDownLatch(1);
        final CountDownLatch dataHandled = new CountDownLatch(1);

        final HttpServer server = new HttpServer();
        final NetworkListener listener = new NetworkListener("upgrade-data-after-completion", "127.0.0.1", 0);
        server.addListener(listener);
        listener.getTransport().setIOStrategy(WorkerThreadIOStrategy.getInstance());
        // a busy worker: data read from the upgraded connection reaches the HttpServerFilter only while the request completes
        listener.registerAddOn((networkListener, builder) -> builder.add(builder.indexOfType(HttpServerFilter.class), new BaseFilter() {
            @Override
            public NextAction handleRead(final FilterChainContext ctx) throws IOException {
                final Object message = ctx.getMessage();
                if (message instanceof HttpContent && ((HttpContent) message).getHttpHeader().isUpgrade()
                        && ((HttpContent) message).getContent().hasRemaining()) {
                    // notified once the HttpServerFilter has handled the data, i.e. after a wrongly dispatched request has been served
                    ctx.addCompletionListener(c -> dataHandled.countDown());
                    dataRead.countDown();
                    await(completing);
                }
                return ctx.getInvokeAction();
            }
        }));
        final RequestExecutorProvider sameThread = new RequestExecutorProvider.SameThreadProvider();
        server.getServerConfiguration().addHttpHandler(new HttpHandler() {
            @Override
            public RequestExecutorProvider getRequestExecutorProvider() {
                return sameThread;
            }

            @Override
            public void service(final Request request, final Response response) throws Exception {
                if (services.incrementAndGet() > 1) {
                    // the data of the upgraded connection, wrongly dispatched as a new HTTP request
                    return;
                }
                // the upgrade: suspend and switch protocols
                response.suspend();
                response.setStatus(101);
                response.setHeader("Upgrade", "websocket");
                response.setHeader("Connection", "Upgrade");
                response.flush();
                // runs during the completion, after the request in progress has been removed and before the recycle:
                // the HttpServerFilter handles the data in between
                request.addAfterServiceListener(r -> {
                    completing.countDown();
                    await(dataHandled);
                });
                // keep reading the upgraded connection, like a WebSocket implementation does
                final NIOInputStream in = request.getNIOInputStream();
                in.notifyAvailable(new ReadHandler() {
                    @Override
                    public void onDataAvailable() throws Exception {
                        final byte[] buffer = new byte[256];
                        while (in.isReady() && in.read(buffer) > 0) {
                            // consume
                        }
                        in.notifyAvailable(this);
                    }

                    @Override
                    public void onAllDataRead() {
                    }

                    @Override
                    public void onError(final Throwable t) {
                    }
                });
                // the application closes the session from its own thread once the data has been read
                new Thread(() -> {
                    await(dataRead);
                    response.resume();
                }, "application").start();
            }
        }, "/");
        server.start();
        try (Socket socket = new Socket("127.0.0.1", listener.getPort())) {
            socket.setSoTimeout((int) TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            final OutputStream out = socket.getOutputStream();
            final InputStream in = socket.getInputStream();
            out.write(("GET / HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertTrue("101 Switching Protocols expected", in.read() != -1);
            // a WebSocket text frame
            out.write(new byte[] {(byte) 0x81, (byte) 0x84, 1, 2, 3, 4, 1, 2, 3, 4});
            out.flush();
            assertTrue("the data has been handled by the HttpServerFilter", dataHandled.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            server.shutdownNow();
        }
        assertEquals("the data of the upgraded connection must not be dispatched as a new HTTP request", 1, services.get());
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
