/*
 * Copyright (c) 2026 Contributors to the Eclipse Foundation.
 * Copyright (c) 2010, 2020 Oracle and/or its affiliates. All rights reserved.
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

package org.glassfish.grizzly;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import org.glassfish.grizzly.attributes.AttributeHolder;
import org.glassfish.grizzly.attributes.AttributeStorage;
import org.glassfish.grizzly.compression.zip.GZipDecoder;
import org.glassfish.grizzly.compression.zip.GZipFilter;
import org.glassfish.grizzly.filterchain.BaseFilter;
import org.glassfish.grizzly.filterchain.FilterChainBuilder;
import org.glassfish.grizzly.filterchain.FilterChainContext;
import org.glassfish.grizzly.filterchain.NextAction;
import org.glassfish.grizzly.filterchain.TransportFilter;
import org.glassfish.grizzly.impl.FutureImpl;
import org.glassfish.grizzly.impl.SafeFutureImpl;
import org.glassfish.grizzly.memory.Buffers;
import org.glassfish.grizzly.memory.ByteBufferManager;
import org.glassfish.grizzly.memory.ByteBufferWrapper;
import org.glassfish.grizzly.memory.HeapMemoryManager;
import org.glassfish.grizzly.memory.MemoryManager;
import org.glassfish.grizzly.nio.transport.TCPNIOConnectorHandler;
import org.glassfish.grizzly.nio.transport.TCPNIOTransport;
import org.glassfish.grizzly.nio.transport.TCPNIOTransportBuilder;
import org.glassfish.grizzly.utils.ChunkingFilter;
import org.glassfish.grizzly.utils.DelayFilter;
import org.glassfish.grizzly.utils.EchoFilter;
import org.glassfish.grizzly.utils.StringFilter;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/**
 * Test set for {@link GZipFilter}.
 *
 * @author Alexey Stashok
 */
@RunWith(Parameterized.class)
public class GZipTest {
    private final MemoryManager manager;

    public GZipTest(MemoryManager manager) {
        this.manager = manager;
    }

    @Parameterized.Parameters
    public static Collection<Object[]> getLazySslInit() {
        return Arrays.asList(new Object[][] { { new HeapMemoryManager() }, { new ByteBufferManager() }, });
    }

    /**
     * A composite input, such as content gathered from several reads or frames, is inflated as a whole, with parts of
     * several {@link Buffer} implementations (heap, direct, read-only, part of a larger array), wherever the gzip header,
     * the end of the deflate data and the gzip trailer fall.
     */
    @Test
    public void testDecodeCompositeInput() throws Exception {
        final byte[] data = new byte[50_000];
        final Random random = new Random(1);
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) ('a' + random.nextInt(26));
        }
        final ByteArrayOutputStream gzipped = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gzipped)) {
            out.write(data);
        }
        final byte[] gzip = gzipped.toByteArray();

        for (final int partSize : new int[] { gzip.length / 3, 4096, 333, 7, 3 }) {
            Buffer input = null;
            final List<byte[]> partBytes = new ArrayList<>();
            final List<Buffer> parts = new ArrayList<>();
            for (int start = 0; start < gzip.length; start += partSize) {
                final byte[] bytes = Arrays.copyOfRange(gzip, start, Math.min(start + partSize, gzip.length));
                final Buffer part = wrap(bytes, parts.size());
                partBytes.add(bytes);
                parts.add(part);
                input = Buffers.appendBuffers(manager, input, part);
            }

            final AttributeHolder attributes = Grizzly.DEFAULT_ATTRIBUTE_BUILDER.createUnsafeAttributeHolder();
            final AttributeStorage storage = () -> attributes;
            final GZipDecoder decoder = new GZipDecoder();
            decoder.setMemoryManager(manager);
            final TransformationResult<Buffer, Buffer> result = decoder.transform(storage, input);

            final String message = "parts of " + partSize + " bytes";
            assertEquals(message, TransformationResult.Status.COMPLETE, result.getStatus());
            final Buffer decoded = result.getMessage();
            final byte[] decodedBytes = new byte[decoded.remaining()];
            decoded.get(decodedBytes);
            assertArrayEquals(message, data, decodedBytes);
            // the gzip trailer has been read as well
            assertFalse(message, input.hasRemaining());
            // and the parts are left as they were
            for (int i = 0; i < parts.size(); i++) {
                final Buffer part = parts.get(i);
                final byte[] bytes = new byte[part.remaining()];
                part.get(bytes);
                assertArrayEquals(message + ", part " + i, partBytes.get(i), bytes);
            }
        }
    }

    /**
     * Wraps a part of a composite input into one of several {@link Buffer} implementations, in turn.
     */
    private Buffer wrap(final byte[] part, final int partIndex) {
        switch (partIndex % 4) {
        case 0: {
            final Buffer buffer = manager.allocate(part.length);
            buffer.put(part);
            buffer.flip();
            return buffer;
        }
        case 1: {
            final ByteBuffer direct = ByteBuffer.allocateDirect(part.length);
            direct.put(part).flip();
            return new ByteBufferWrapper(direct);
        }
        case 2:
            // read-only: no accessible array
            return new ByteBufferWrapper(ByteBuffer.wrap(part).asReadOnlyBuffer());
        default: {
            // a part of a larger array
            final byte[] array = new byte[part.length + 10];
            System.arraycopy(part, 0, array, 5, part.length);
            return Buffers.wrap(manager, array, 5, part.length);
        }
        }
    }

    @Test
    public void testSimpleEcho() throws Exception {
        doTest("Hello world");
    }

    @Test
    public void test10Echoes() throws Exception {
        String[] array = new String[10];
        for (int i = 0; i < array.length; i++) {
            array[i] = "Hello world #" + i;
        }

        doTest(array);
    }

    @Test
    public void testLargeEcho() throws Exception {
        final int len = 1024 * 256;
        StringBuilder sb = new StringBuilder(len);
        String a = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ1234567890";
        int totalLen = a.length() - 1;
        Random r = new Random(System.currentTimeMillis());
        for (int i = 0; i < len; i++) {
            sb.append(a.charAt(r.nextInt(totalLen)));
        }
        doTest(sb.toString());
    }

    @Test
    public void testChunkedEcho() throws Exception {
        doTest(true, "Hello world");
    }

    @Test
    public void testChunked10Echoes() throws Exception {
        String[] array = new String[10];
        for (int i = 0; i < array.length; i++) {
            array[i] = "Hello world #" + i;
        }

        doTest(true, array);
    }

    void doTest(String... messages) throws Exception {
        doTest(false, messages);
    }

    void doTest(boolean applyChunking, String... messages) throws Exception {
        final int port = TestUtils.findAvailableTcpPort();
        Connection connection = null;

        FilterChainBuilder serverChainBuilder = FilterChainBuilder.stateless();
        serverChainBuilder.add(new TransportFilter());
        if (applyChunking) {
            serverChainBuilder.add(new ChunkingFilter(2));
            serverChainBuilder.add(new DelayFilter(50, 50));
        }

        serverChainBuilder.add(new GZipFilter());
        serverChainBuilder.add(new StringFilter());
        serverChainBuilder.add(new EchoFilter());

        TCPNIOTransport transport = TCPNIOTransportBuilder.newInstance().build();
        transport.setProcessor(serverChainBuilder.build());
        transport.setMemoryManager(manager);
        transport.getAsyncQueueIO().getWriter().setMaxPendingBytesPerConnection(-1);

        try {
            transport.bind(port);
            transport.start();

            FutureImpl<Boolean> completeFuture = SafeFutureImpl.create();
            FilterChainBuilder clientChainBuilder = FilterChainBuilder.stateless();
            clientChainBuilder.add(new TransportFilter());
            clientChainBuilder.add(new GZipFilter());
            clientChainBuilder.add(new StringFilter());
            clientChainBuilder.add(new ClientEchoCheckFilter(completeFuture, messages));

            SocketConnectorHandler connectorHandler = TCPNIOConnectorHandler.builder(transport).processor(clientChainBuilder.build()).build();

            Future<Connection> future = connectorHandler.connect("localhost", port);

            connection = future.get(10, TimeUnit.SECONDS);
            assertTrue(connection != null);

            assertTrue(completeFuture.get(120, TimeUnit.SECONDS));
        } finally {
            if (connection != null) {
                connection.closeSilently();
            }

            transport.shutdownNow();
        }
    }

    private static final class ClientEchoCheckFilter extends BaseFilter {
        private final String[] messages;
        private final FutureImpl<Boolean> future;

        private final AtomicInteger idx = new AtomicInteger();

        public ClientEchoCheckFilter(FutureImpl<Boolean> future, String... messages) {
            this.messages = messages;
            this.future = future;
        }

        @Override
        public NextAction handleConnect(FilterChainContext ctx) throws IOException {
            ctx.write(messages[idx.get()]);
            return ctx.getStopAction();
        }

        @Override
        public NextAction handleRead(FilterChainContext ctx) throws IOException {
            final String echoedMessage = ctx.getMessage();
            final int currentIdx = idx.getAndIncrement();
            final String messageToCompare = messages[currentIdx];
            if (messageToCompare.equals(echoedMessage)) {
                if (currentIdx >= messages.length - 1) {
                    future.result(true);
                } else {
                    ctx.write(messages[currentIdx + 1]);
                }
            } else {
                future.failure(
                        new IllegalStateException("Message #" + currentIdx + " is incorrect. Expected: " + messageToCompare + " received: " + echoedMessage));
            }

            return ctx.getStopAction();
        }

        @Override
        public void exceptionOccurred(FilterChainContext ctx, Throwable error) {
            if (!future.isDone()) {
                future.failure(error);
            }
        }

        @Override
        public NextAction handleClose(FilterChainContext ctx) throws IOException {
            if (!future.isDone()) {
                future.failure(new EOFException("handleClose was called"));
            }

            return ctx.getStopAction();
        }
    }
}
