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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.glassfish.grizzly.EmptyCompletionHandler;
import org.glassfish.grizzly.WriteHandler;
import org.glassfish.grizzly.WriteResult;
import org.glassfish.grizzly.filterchain.BaseFilter;
import org.glassfish.grizzly.filterchain.Filter;
import org.glassfish.grizzly.filterchain.FilterChainBuilder;
import org.glassfish.grizzly.filterchain.FilterChainContext;
import org.glassfish.grizzly.filterchain.NextAction;
import org.glassfish.grizzly.http.HttpContent;
import org.glassfish.grizzly.http.HttpHeader;
import org.glassfish.grizzly.http.HttpRequestPacket;
import org.glassfish.grizzly.http.HttpResponsePacket;
import org.glassfish.grizzly.http.server.AddOn;
import org.glassfish.grizzly.http.server.HttpHandler;
import org.glassfish.grizzly.http.server.HttpServer;
import org.glassfish.grizzly.http.server.HttpServerProbe;
import org.glassfish.grizzly.http.server.NetworkListener;
import org.glassfish.grizzly.http.server.Request;
import org.glassfish.grizzly.http.server.Response;
import org.glassfish.grizzly.http.server.http2.PushBuilder;
import org.glassfish.grizzly.memory.Buffers;
import org.junit.After;
import org.junit.Test;

/**
 * Tests the mitigation of HTTP/2 Rapid Reset (CVE-2023-44487): a client that opens streams and resets them right away
 * must not make the server do more request processing than {@code maxConcurrentStreams} allows.
 */
public class Http2RapidResetTest extends AbstractHttp2Test {

    private static final int PORT = 18907;
    private static final int MAX_CONCURRENT_STREAMS = 2;
    private static final int FLOOD_SIZE = 400;
    private static final int PACED_FLOOD_SIZE = 150;
    private static final int HANDLER_DURATION_MILLIS = 150;
    private static final int RESET_BUDGET = 50;

    private HttpServer httpServer;
    private ExecutorService http2Executor;
    private int maxConcurrentStreams = MAX_CONCURRENT_STREAMS;
    private int resetBudget = RESET_BUDGET;
    private boolean holdSlot = true;
    private boolean singleWorkerThread;
    private HttpServerProbe probe;

    @After
    public void tearDown() {
        if (httpServer != null) {
            httpServer.shutdownNow();
        }
        if (http2Executor != null) {
            http2Executor.shutdownNow();
        }
    }

    /**
     * The reset of a stream must not make the thread reading the connection wait for the application: here the application
     * holds a lock while it resumes the response, and its CompletionHandler needs the same lock.
     */
    @Test
    public void testResetDoesNotBlockTheConnectionOnALockOfTheApplication() throws Exception {
        final Object applicationLock = new Object();
        final CountDownLatch locked = new CountDownLatch(1);
        final CountDownLatch reset = new CountDownLatch(1);
        final CountDownLatch resumed = new CountDownLatch(1);
        final AtomicBoolean first = new AtomicBoolean(true);
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                if (!first.compareAndSet(true, false)) {
                    response.getWriter().write("ok");
                    return;
                }
                response.suspend(0, TimeUnit.MILLISECONDS, new EmptyCompletionHandler<Response>() {
                    @Override
                    public void cancelled() {
                        synchronized (applicationLock) {
                            first.set(false);
                        }
                    }
                });
                final Thread thread = new Thread(() -> {
                    synchronized (applicationLock) {
                        locked.countDown();
                        try {
                            reset.await(10, TimeUnit.SECONDS);
                            response.resume();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    resumed.countDown();
                });
                thread.setDaemon(true);
                thread.start();
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int suspended = client.sendRequest(true);
            client.flush();
            assertTrue("the request was not suspended", locked.await(5, TimeUnit.SECONDS));

            client.sendRstStream(suspended, RawHttp2Client.ERROR_CANCEL);
            client.flush();
            // give the server the time to process the reset
            Thread.sleep(500);
            reset.countDown();
            assertTrue("the application can't resume the response", resumed.await(5, TimeUnit.SECONDS));

            final int next = client.sendRequest(true);
            client.flush();
            assertTrue("the connection is blocked", client.awaitResponse(next, 5000));
        }
    }

    /**
     * The attack as it is usually mounted: the streams are reset before the server has had the time to do anything with
     * them. Most of the requests are dropped from the queue without ever reaching the handler, but whatever does reach it
     * must not exceed the limit, and the connection is told to calm down.
     */
    @Test
    public void testResetFloodDoesNotExceedMaxConcurrentStreams() throws Exception {
        final SlowHandler handler = new SlowHandler();
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            flood(client, true);

            // Let the handlers, which the server has dispatched (or queued), run.
            Thread.sleep(1500);

            assertEnhanceYourCalm(client);
        }

        assertWithinLimit(handler);
    }

    /**
     * The same, but each stream is reset only after its handler has started, so the requests aren't dropped from the queue
     * and it is only the held slots that keep the number of running handlers within the limit.
     */
    @Test
    public void testResetFloodAfterDispatchDoesNotExceedMaxConcurrentStreams() throws Exception {
        final SlowHandler handler = new SlowHandler();
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            floodPaced(client, true, handler);
            Thread.sleep(1500);

            assertEnhanceYourCalm(client);
        }

        assertTrue("service() was never entered", handler.peak.get() > 0);
        assertWithinLimit(handler);
    }

    @Test
    public void testResetFloodAfterDispatchWithoutEndStreamDoesNotExceedMaxConcurrentStreams() throws Exception {
        final SlowHandler handler = new SlowHandler();
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            floodPaced(client, false, handler);
            Thread.sleep(1500);

            assertEnhanceYourCalm(client);
        }

        assertTrue("service() was never entered", handler.peak.get() > 0);
        assertWithinLimit(handler);
    }

    @Test
    public void testResetFloodAfterDispatchWithHttp2ExecutorDoesNotExceedMaxConcurrentStreams() throws Exception {
        final SlowHandler handler = new SlowHandler();
        http2Executor = Executors.newCachedThreadPool();
        startServer(handler, http2Executor, null);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            floodPaced(client, true, handler);
            Thread.sleep(1500);

            assertEnhanceYourCalm(client);
        }

        assertTrue("service() was never entered", handler.peak.get() > 0);
        assertWithinLimit(handler);
    }

    @Test
    public void testSlotIsReleasedWhenHandlerThrows() throws Exception {
        final SlowHandler handler = new SlowHandler();
        handler.fail = true;
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            // Fill all the slots with requests which are being served, and reset them.
            for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++) {
                final int streamId = client.sendRequest(true);
                client.flush();
                assertTrue("the request did not reach the handler", awaitAtLeast(handler.calls, i + 1));
                client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
                client.flush();
            }
            Thread.sleep(HANDLER_DURATION_MILLIS * 4);

            final int streamId = client.sendRequest(true);
            client.flush();
            assertTrue("a slot of a reset stream, whose handler threw, was not released", client.awaitResponse(streamId, 5000));
        }
    }

    @Test
    public void testSlotIsReleasedWhenRequestIsRejectedBeforeHandler() throws Exception {
        final SlowHandler handler = new SlowHandler();
        final RejectingFilter rejectingFilter = new RejectingFilter();
        http2Executor = Executors.newCachedThreadPool();
        startServer(handler, http2Executor, rejectingFilter);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            // Fill all the slots with requests which the filter is holding, and reset them.
            for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++) {
                final int streamId = client.sendRequest(true);
                client.flush();
                assertTrue("the request did not reach the filter", awaitAtLeast(rejectingFilter.seen, i + 1));
                client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
                client.flush();
            }
            assertTrue("the filter has not dropped the requests", awaitAtLeast(rejectingFilter.rejected, MAX_CONCURRENT_STREAMS));
            Thread.sleep(100);

            rejectingFilter.reject.set(false);
            final int streamId = client.sendRequest(true);
            client.flush();
            assertTrue("a slot of a reset stream, whose request was rejected before the handler, was not released",
                    client.awaitResponse(streamId, 5000));
        }
    }

    @Test
    public void testWindowUpdateWithZeroDeltaClosesTheStreamLocally() throws Exception {
        final BlockingHandler handler = new BlockingHandler(1);
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int streamId = client.sendRequest(false);
            client.flush();
            assertTrue("the request did not reach the handler", handler.entered.await(5, TimeUnit.SECONDS));
            final Http2Stream stream = handler.stream;
            assertNotNull(stream);

            // RFC 9113, section 6.9: a stream error. The server resets the stream, so the peer takes it for closed.
            client.sendWindowUpdate(streamId, 0);
            client.flush();
            awaitServerReset(client, streamId, RawHttp2Client.ERROR_PROTOCOL_ERROR);

            // The handler is still blocked, the stream must be closed regardless, and no longer be counted as a stream of
            // the session (the closed stream's entry in the session's map is cleaned up lazily, that's how it always was).
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((stream.isOpen() || !stream.isDeregistered) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertFalse("the server reset the stream, but kept it open", stream.isOpen());
            assertTrue("the server reset the stream, but kept it registered", stream.isDeregistered);
        } finally {
            handler.release.countDown();
        }
    }

    @Test
    public void testQueuedRequestsOfResetStreamsNeverReachTheHandler() throws Exception {
        singleWorkerThread = true;
        maxConcurrentStreams = 100;
        final BlockingHandler handler = new BlockingHandler(1);
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            // The only worker thread is busy with this one...
            client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the handler", handler.entered.await(5, TimeUnit.SECONDS));

            // ... so these wait in the queue, and are cancelled there.
            for (int i = 0; i < 20; i++) {
                final int streamId = client.sendRequest(true);
                client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
            }
            client.flush();
            Thread.sleep(500);

            handler.release.countDown();
            Thread.sleep(1000);
        } finally {
            handler.release.countDown();
        }

        assertEquals("service() was called for requests that had been cancelled while they were queued", 1, handler.calls.get());
    }

    @Test
    public void testQueuedRequestsOfClosedConnectionNeverReachTheHandler() throws Exception {
        singleWorkerThread = true;
        maxConcurrentStreams = 100;
        final BlockingHandler handler = new BlockingHandler(1);
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the handler", handler.entered.await(5, TimeUnit.SECONDS));

            for (int i = 0; i < 20; i++) {
                client.sendRequest(true);
            }
            client.flush();
            Thread.sleep(500);

            // the connection goes away, e.g. closed by the server after it has told the client to calm down
        }
        Thread.sleep(500);
        try {
            handler.release.countDown();
            Thread.sleep(1000);
        } finally {
            handler.release.countDown();
        }

        assertEquals("service() was called for requests of a connection that had been closed while they were queued", 1, handler.calls.get());
    }

    @Test
    public void testRequestsQueuedInHttp2ExecutorAreNotDispatchedAfterReset() throws Exception {
        maxConcurrentStreams = 100;
        http2Executor = Executors.newSingleThreadExecutor();
        final BlockingFilter blockingFilter = new BlockingFilter();
        startServer(new SlowHandler(), http2Executor, blockingFilter);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the filter", blockingFilter.entered.await(5, TimeUnit.SECONDS));

            for (int i = 0; i < 20; i++) {
                final int streamId = client.sendRequest(true);
                client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
            }
            client.flush();
            Thread.sleep(500);

            blockingFilter.release.countDown();
            Thread.sleep(1000);
        } finally {
            blockingFilter.release.countDown();
        }

        assertEquals("requests that had been cancelled while they were queued were dispatched", 1, blockingFilter.calls.get());
    }

    @Test
    public void testSlotHoldingCanBeSwitchedOff() throws Exception {
        holdSlot = false;
        resetBudget = -1;
        final SlowHandler handler = new SlowHandler();
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            floodPaced(client, true, handler);
            Thread.sleep(1500);
        }

        assertTrue("with the slots not held, the handler concurrency should not be bounded by the limit of " + MAX_CONCURRENT_STREAMS
                + ", the opt-out has no effect (peak " + handler.peak.get() + ")", handler.peak.get() > MAX_CONCURRENT_STREAMS);
    }

    @Test
    public void testResetBudgetCanBeSwitchedOff() throws Exception {
        resetBudget = -1;
        final SlowHandler handler = new SlowHandler();
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            flood(client, true);
            Thread.sleep(1500);

            assertEquals("the connection was told to calm down although the budget is off", -1, client.getGoAwayErrorCode());
            assertFalse(client.isClosedByServer());
        }
        assertTrue("up to " + handler.peak.get() + " service() calls ran at the same time, the limit is " + MAX_CONCURRENT_STREAMS,
                handler.peak.get() <= MAX_CONCURRENT_STREAMS);
    }

    @Test
    public void testCancellationsWithinTheBudgetAreNotPenalized() throws Exception {
        final SlowHandler handler = new SlowHandler();
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            // What a browser does when the user navigates away: a few requests cancelled while they are being served.
            for (int i = 0; i < 5; i++) {
                final int streamId = client.sendRequest(true);
                client.flush();
                Thread.sleep(20);
                client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
                client.flush();
                Thread.sleep(HANDLER_DURATION_MILLIS + 50);
            }

            assertEquals("the connection was told to calm down", -1, client.getGoAwayErrorCode());
            assertFalse(client.isClosedByServer());

            final int streamId = client.sendRequest(true);
            client.flush();
            assertTrue("a request after the cancellations got no response", client.awaitResponse(streamId, 5000));
            assertEquals(-1, client.getGoAwayErrorCode());
        }
    }

    /**
     * A well-behaved client takes a stream it has reset for closed, and may open a new one in its place right away
     * (RFC 9113, section 5.1.2), while the server is still busy with the request of the reset stream. The new stream must
     * neither be refused, nor charged to the reset budget: its request waits until the server is done with the old one.
     */
    @Test
    public void testStreamsOpenedInPlaceOfResetOnesWaitInsteadOfBeingRefused() throws Exception {
        // the two cancellations fit into the budget, two refusals on top of them would not
        resetBudget = MAX_CONCURRENT_STREAMS + 1;
        final BlockingHandler handler = new BlockingHandler(MAX_CONCURRENT_STREAMS);
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++) {
                client.sendRequest(true);
            }
            client.flush();
            assertTrue("the requests did not reach the handler", handler.entered.await(5, TimeUnit.SECONDS));

            // The user navigates away: both requests are cancelled while they are being served...
            for (int streamId = 1; streamId < 2 * MAX_CONCURRENT_STREAMS; streamId += 2) {
                client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
            }
            // ... and the next page is requested.
            final int[] next = new int[MAX_CONCURRENT_STREAMS];
            for (int i = 0; i < next.length; i++) {
                next[i] = client.sendRequest(true);
            }
            client.flush();
            Thread.sleep(500);

            assertEquals("a stream opened in place of a reset one was refused", 0, client.getServerResetCount());
            assertEquals("the requests in progress exceeded the limit", MAX_CONCURRENT_STREAMS, handler.calls.get());

            handler.release.countDown();
            for (final int streamId : next) {
                assertTrue("no response for stream " + streamId, client.awaitResponse(streamId, 5000));
            }
            assertEquals("the connection was told to calm down", -1, client.getGoAwayErrorCode());
            assertFalse(client.isClosedByServer());
        } finally {
            handler.release.countDown();
        }
    }

    /**
     * The same with the requests waiting for their turn reset as well: they are dropped without reaching the handler.
     */
    @Test
    public void testWaitingRequestsOfResetStreamsNeverReachTheHandler() throws Exception {
        maxConcurrentStreams = 1;
        final BlockingHandler handler = new BlockingHandler(1);
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int first = client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the handler", handler.entered.await(5, TimeUnit.SECONDS));
            client.sendRstStream(first, RawHttp2Client.ERROR_CANCEL);

            final int waiting = client.sendRequest(true);
            client.sendRstStream(waiting, RawHttp2Client.ERROR_CANCEL);
            final int last = client.sendRequest(true);
            client.flush();
            Thread.sleep(300);

            handler.release.countDown();
            assertTrue("no response for the request after the reset ones", client.awaitResponse(last, 5000));
            assertFalse("a response for a stream reset while its request was waiting", client.awaitResponse(waiting, 200));
        } finally {
            handler.release.countDown();
        }

        assertEquals("service() was called for a request reset while it was waiting", 2, handler.calls.get());
    }

    /**
     * The request objects are pooled: once the request of a stream has been recycled, it may already belong to another
     * stream, even of another connection. A stream which is closed late, e.g. along with its connection, must not mark
     * it cancelled, or the other stream's request would be dropped without being served.
     */
    @Test
    public void testClosingFinishedStreamDoesNotCancelItsRecycledRequest() throws Exception {
        final BlockingHandler handler = new BlockingHandler(1);
        handler.release.countDown();
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int streamId = client.sendRequest(true);
            client.flush();
            assertTrue("no response", client.awaitResponse(streamId, 5000));
        }

        final Http2Stream stream = handler.stream;
        assertNotNull(stream);
        final HttpHeader request = stream.getRequest();
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (Http2Stream.getStreamFor(request) != null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals("the request was not recycled", null, Http2Stream.getStreamFor(request));

        // what the connection close listener, or a GOAWAY, does with every stream still in the session's map
        stream.closedRemotely();

        assertFalse("a stream marked a request cancelled after it had been recycled", request.getProcessingState().isCancelled());
    }

    /**
     * A suspended request (long poll, server-sent events, an async handler) has no thread working on it. When the client
     * resets its stream, the request has to stop counting toward the requests in progress. Otherwise every cancelled long poll would take a slot of the connection
     * for good, and once all of them were taken, new requests would wait forever.
     */
    @Test
    public void testResetOfSuspendedRequestReleasesItsSlot() throws Exception {
        maxConcurrentStreams = 1;
        final SuspendingHandler handler = new SuspendingHandler();
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int suspended = client.sendRequest(true);
            client.flush();
            assertTrue("the request was not suspended", handler.suspended.await(5, TimeUnit.SECONDS));

            client.sendRstStream(suspended, RawHttp2Client.ERROR_CANCEL);
            client.flush();

            final int next = client.sendRequest(true);
            client.flush();
            assertTrue("no response for a request after the reset of a suspended one, its slot was not released", client.awaitResponse(next, 5000));
            assertEquals("the connection was told to calm down", -1, client.getGoAwayErrorCode());
        }
    }

    /**
     * The peer considers a stream closed as soon as it has reset it, so the server has to as well, even if it has closed
     * the stream on its side already and the end of the response is only waiting for flow-control window, which the peer
     * is never going to open for a reset stream. Otherwise each such stream would take a slot of the concurrent streams
     * limit for good, and the connection would end up refusing every new stream.
     */
    @Test
    public void testResetOfResponseHeldByFlowControlClosesTheStream() throws Exception {
        resetBudget = -1;
        final FastHandler handler = new FastHandler();
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT, 0)) {
            for (int i = 0; i < 3 * MAX_CONCURRENT_STREAMS; i++) {
                final int streamId = client.sendRequest(true);
                client.flush();
                assertTrue("request " + (i + 1) + " did not reach the handler", awaitAtLeast(handler.served, i + 1));
                Thread.sleep(50);
                client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
                client.flush();
            }
            assertEquals("a stream was refused", 0, client.getServerResetCount());
        }
    }

    /**
     * Once the connection is told to calm down, a request which is still waiting for its turn must not be passed to the
     * handler any more, neither while the GOAWAY is being written, nor once the connection has been closed.
     */
    @Test
    public void testWaitingRequestsAreDroppedWhenTheConnectionIsToldToCalmDown() throws Exception {
        resetBudget = 1;
        final BlockingHandler handler = new BlockingHandler(MAX_CONCURRENT_STREAMS);
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int first = client.sendRequest(true);
            client.sendRequest(true);
            client.flush();
            assertTrue("the requests did not reach the handler", handler.entered.await(5, TimeUnit.SECONDS));

            // The first request goes on counting after its stream has been reset (which uses up the budget), so the next
            // one waits for its turn, its stream open.
            client.sendRstStream(first, RawHttp2Client.ERROR_CANCEL);
            client.sendRequest(true);
            client.flush();
            Thread.sleep(300);
            assertEquals("the connection was told to calm down too early", -1, client.getGoAwayErrorCode());

            // Over the advertised limit: refused, which exceeds the budget.
            client.sendRequest(true);
            client.flush();

            assertEnhanceYourCalm(client);
        } finally {
            handler.release.countDown();
        }

        Thread.sleep(500);
        assertEquals("service() was called for a request which was waiting when the connection was told to calm down", MAX_CONCURRENT_STREAMS,
                handler.calls.get());
    }

    /**
     * Pushed requests are processed by the server like any other request, and the client may decline (reset) pushed
     * streams for free, which frees their slot of the concurrent streams limit right away. Unless the pushed requests
     * count toward the requests in progress, a client which declines every push makes the server process any number of
     * them at the same time.
     */
    @Test
    public void testPushedRequestsCountTowardTheRequestsInProgress() throws Exception {
        final ConcurrencyPushingHandler handler = new ConcurrencyPushingHandler(4);
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int streamId = client.sendRequest(true);
            client.flush();
            for (int i = 0; i < handler.pushes; i++) {
                final int promised = client.awaitPushPromise(5000);
                assertTrue("no PUSH_PROMISE", promised > 0);
                client.sendRstStream(promised, RawHttp2Client.ERROR_CANCEL);
                client.flush();
            }
            assertTrue("no response for stream " + streamId, client.awaitComplete(streamId, 5000));
            Thread.sleep(HANDLER_DURATION_MILLIS * 2);

            assertTrue("up to " + handler.peak.get() + " service() calls ran at the same time, the limit is " + MAX_CONCURRENT_STREAMS,
                    handler.peak.get() <= MAX_CONCURRENT_STREAMS);
            assertEquals("the connection was told to calm down", -1, client.getGoAwayErrorCode());
        }
    }

    /**
     * Pushed streams count toward the client's SETTINGS_MAX_CONCURRENT_STREAMS, not the server's (RFC 9113, section
     * 5.1.2). A client which never has more of its own streams open than the server has advertised must not be refused,
     * let alone charged and told to calm down, because the server has pushed streams of its own.
     */
    @Test
    public void testPushedStreamsDoNotCountTowardTheClientsConcurrentStreams() throws Exception {
        resetBudget = 1;
        startServer(new SlowPushingHandler());

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int first = client.sendRequest(true);
            client.flush();
            assertTrue("no PUSH_PROMISE", client.awaitPushPromise(5000) > 0);

            // MAX_CONCURRENT_STREAMS of the client's own streams are open from now on, while the pushed stream is too
            final int second = client.sendRequest(true);
            client.flush();
            assertTrue("no response for stream " + first, client.awaitComplete(first, 5000));
            assertTrue("no response for stream " + second, client.awaitComplete(second, 5000));

            assertEquals("the server reset a stream within the limit", 0, client.getServerResetCount());
            assertEquals("the connection was told to calm down", -1, client.getGoAwayErrorCode());
        }
    }

    /**
     * A pushed request takes a slot of the requests in progress before it is handed to the thread pool. If the pool
     * rejects it, nothing is ever going to process it, so the slot has to be released (and the promised stream reset),
     * otherwise every rejected push lowers the concurrency of the connection for good.
     */
    @Test
    public void testRejectedPushReleasesItsSlot() throws Exception {
        maxConcurrentStreams = 3;
        // execute() (requests of the client) works, submit() (pushed requests) is rejected
        http2Executor = new ThreadPoolExecutor(4, 4, 1, TimeUnit.MINUTES, new LinkedBlockingQueue<Runnable>()) {
            @Override
            public Future<?> submit(final Runnable task) {
                throw new RejectedExecutionException("saturated");
            }
        };
        final PushOnceThenConcurrencyHandler handler = new PushOnceThenConcurrencyHandler(2);
        startServer(handler, http2Executor, null);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            for (int i = 0; i < handler.pushes; i++) {
                final int streamId = client.sendRequest(true);
                client.flush();
                final int promised = client.awaitPushPromise(5000);
                assertTrue("no PUSH_PROMISE", promised > 0);
                assertTrue("no response for stream " + streamId, client.awaitComplete(streamId, 5000));
                awaitServerReset(client, promised, RawHttp2Client.ERROR_REFUSED_STREAM);
            }

            // nothing is in progress any more, so two requests run at the same time
            final int first = client.sendRequest(true);
            final int second = client.sendRequest(true);
            client.flush();
            assertTrue("no response for stream " + first, client.awaitComplete(first, 5000));
            assertTrue("no response for stream " + second, client.awaitComplete(second, 5000));

            assertEquals("service() calls which ran at the same time", 2, handler.peak.get());
            assertEquals("the connection was told to calm down", -1, client.getGoAwayErrorCode());
        }
    }

    /**
     * The same when it is the server that resets the stream, because of a frame the client was not allowed to send on it:
     * the closing of the stream cancels the suspended request, which has to release its slot no matter which of the two
     * comes first.
     */
    @Test
    public void testSuspendedRequestReleasesItsSlotWhenThePeersErrorClosesItsStream() throws Exception {
        maxConcurrentStreams = 1;
        final SuspendingHandler handler = new SuspendingHandler();
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int suspended = client.sendRequest(true);
            client.flush();
            assertTrue("the request was not suspended", handler.suspended.await(5, TimeUnit.SECONDS));

            // DATA after END_STREAM
            client.sendData(suspended, new byte[16], false);
            client.flush();
            awaitServerReset(client, suspended, RawHttp2Client.ERROR_STREAM_CLOSED);
            assertTrue("the suspended request was not cancelled when its stream was closed", handler.cancelled.await(5, TimeUnit.SECONDS));

            final int next = client.sendRequest(true);
            client.flush();
            assertTrue("no response for a request after a suspended one, its slot was not released", client.awaitResponse(next, 5000));
        }
    }

    /**
     * A request waiting for its turn is dropped as well if it is the server that resets its stream.
     */
    @Test
    public void testWaitingRequestOfStreamResetByTheServerNeverReachesTheHandler() throws Exception {
        maxConcurrentStreams = 1;
        final BlockingHandler handler = new BlockingHandler(1);
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int first = client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the handler", handler.entered.await(5, TimeUnit.SECONDS));
            client.sendRstStream(first, RawHttp2Client.ERROR_CANCEL);

            final int waiting = client.sendRequest(true);
            client.sendWindowUpdate(waiting, 0);
            client.flush();
            awaitServerReset(client, waiting, RawHttp2Client.ERROR_PROTOCOL_ERROR);

            final int last = client.sendRequest(true);
            client.flush();
            Thread.sleep(300);
            handler.release.countDown();
            assertTrue("no response for the request after the reset ones", client.awaitResponse(last, 5000));
        } finally {
            handler.release.countDown();
        }

        assertEquals("service() was called for a request reset while it was waiting", 2, handler.calls.get());
    }

    /**
     * A filter may answer a request on its own and stop the chain, so that neither the response is completed by the HTTP
     * server filter, nor the request recycled. The request is over nevertheless once its stream is closed.
     */
    @Test
    public void testSlotIsReleasedWhenFilterAnswersTheRequest() throws Exception {
        startServer(new FastHandler(), null, new AnsweringFilter(false));
        assertRequestsAreAnswered(3 * MAX_CONCURRENT_STREAMS);
    }

    /**
     * The same with the chain being stopped before the answer is written by another thread.
     */
    @Test
    public void testSlotIsReleasedWhenFilterAnswersTheRequestLater() throws Exception {
        startServer(new FastHandler(), null, new AnsweringFilter(true));
        assertRequestsAreAnswered(3 * MAX_CONCURRENT_STREAMS);
    }

    @Test
    public void testSlotIsReleasedWhenFilterFails() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        startServer(new FastHandler(), null, new BaseFilter() {
            @Override
            public NextAction handleRead(final FilterChainContext ctx) throws IOException {
                if (calls.incrementAndGet() <= MAX_CONCURRENT_STREAMS) {
                    throw new IOException("filter failure expected by the test");
                }
                return ctx.getInvokeAction();
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++) {
                client.sendRequest(true);
                client.flush();
                assertTrue("the request did not reach the filter", awaitAtLeast(calls, i + 1));
            }
            for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++) {
                final int streamId = client.sendRequest(true);
                client.flush();
                assertTrue("no response for stream " + streamId + ", the slot of a failed request was not released",
                        client.awaitComplete(streamId, 5000));
            }
        }
    }

    /**
     * A suspended request which has timed out is not listening for its stream being closed any more. If the application
     * hasn't answered it, the reset of its stream has to end it nevertheless.
     */
    @Test
    public void testResetOfTimedOutSuspendedRequestReleasesItsSlot() throws Exception {
        maxConcurrentStreams = 1;
        final CountDownLatch timedOut = new CountDownLatch(1);
        final AtomicBoolean first = new AtomicBoolean(true);
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                if (first.compareAndSet(true, false)) {
                    response.suspend(200, TimeUnit.MILLISECONDS, new EmptyCompletionHandler<Response>() {
                        @Override
                        public void cancelled() {
                            timedOut.countDown();
                        }
                    });
                    return;
                }
                response.getWriter().write("ok");
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int suspended = client.sendRequest(true);
            client.flush();
            assertTrue("the suspended request did not time out", timedOut.await(10, TimeUnit.SECONDS));
            client.sendRstStream(suspended, RawHttp2Client.ERROR_CANCEL);

            final int next = client.sendRequest(true);
            client.flush();
            assertTrue("no response for a request after the reset of a timed out one, its slot was not released",
                    client.awaitComplete(next, 5000));
        }
    }

    /**
     * Resetting the stream of a suspended request cancels the request, but that doesn't stop the handler: the request
     * counts until service() has returned, even if the application resumes it when it learns about the cancellation.
     */
    @Test
    public void testSuspendedRequestCountsUntilServiceReturns() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger current = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                peak.accumulateAndGet(current.incrementAndGet(), Math::max);
                try {
                    final boolean resumeOnCancel = calls.incrementAndGet() % 2 == 0;
                    response.suspend(0, TimeUnit.MILLISECONDS, new EmptyCompletionHandler<Response>() {
                        @Override
                        public void cancelled() {
                            if (resumeOnCancel) {
                                response.resume();
                            }
                        }
                    });
                    Thread.sleep(HANDLER_DURATION_MILLIS * 2);
                } finally {
                    current.decrementAndGet();
                }
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            for (int i = 0; i < 10; i++) {
                final int before = calls.get();
                final int streamId = client.sendRequest(true);
                client.flush();
                // also the requests which had to wait are reset only once they are being served
                assertTrue("request " + (i + 1) + " did not reach the handler, a slot was not released", awaitAtLeast(calls, before + 1));
                Thread.sleep(20);
                client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
                client.flush();
            }
            assertTrue("up to " + peak.get() + " service() calls ran at the same time, the limit is " + MAX_CONCURRENT_STREAMS,
                    peak.get() <= MAX_CONCURRENT_STREAMS);
        }
    }

    /**
     * A handler which is still running when the connection is closed: the shutdown waits for it, but no longer than that.
     */
    @Test
    public void testGracefulShutdownWaitsForHandlerOfClosedConnection() throws Exception {
        final BlockingHandler handler = new BlockingHandler(1);
        startServer(handler);
        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            client.sendRequest(true);
            client.flush();
            assertTrue("the request did not reach the handler", handler.entered.await(5, TimeUnit.SECONDS));
        }
        Thread.sleep(300);
        final Future<HttpServer> shutdown = httpServer.shutdown(30, TimeUnit.SECONDS);
        try {
            Thread.sleep(500);
            assertFalse("the shutdown did not wait for the handler", shutdown.isDone());
        } finally {
            handler.release.countDown();
        }
        shutdown.get(10, TimeUnit.SECONDS);
    }

    /**
     * The connection is closed as soon as the client has sent GOAWAY, by the thread which reads it, while other threads may
     * just be finishing their responses: they must not wait for each other.
     */
    @Test
    public void testGoAwayWhileResponsesAreFinishedDoesNotDeadlock() throws Exception {
        maxConcurrentStreams = 100;
        startServer(new FastHandler());

        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        final AtomicInteger connections = new AtomicInteger();
        final Thread[] clients = new Thread[4];
        for (int i = 0; i < clients.length; i++) {
            clients[i] = new Thread(() -> {
                while (System.nanoTime() < end) {
                    try (RawHttp2Client client = new RawHttp2Client(PORT)) {
                        for (int j = 0; j < 20; j++) {
                            client.sendRequest(true);
                        }
                        client.flush();
                        // so that it arrives at a different moment each time
                        Thread.sleep(0, ThreadLocalRandom.current().nextInt(900_000));
                        client.sendGoAway();
                        client.flush();
                        connections.incrementAndGet();
                        Thread.sleep(3);
                    } catch (IOException e) {
                        // closed by the server
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
            clients[i].setDaemon(true);
            clients[i].start();
        }

        final ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        long[] deadlocked;
        do {
            Thread.sleep(50);
            deadlocked = threads.findDeadlockedThreads();
        } while (deadlocked == null && System.nanoTime() < end);

        assertTrue("deadlock: " + (deadlocked == null ? "" : Arrays.toString(threads.getThreadInfo(deadlocked, true, true))), deadlocked == null);
        assertTrue("too few connections: " + connections, connections.get() > 100);
    }

    /**
     * The response of a request may just be written when the client closes the connection. It can't be sent any more, but the
     * request is finished nevertheless: a graceful shutdown must not wait for it.
     */
    @Test
    public void testGracefulShutdownAfterConnectionsClosedDuringResponses() throws Exception {
        maxConcurrentStreams = 100;
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                Thread.sleep(0, ThreadLocalRandom.current().nextInt(900_000));
                response.getWriter().write("ok");
            }
        });

        final Thread[] clients = new Thread[4];
        for (int i = 0; i < clients.length; i++) {
            clients[i] = new Thread(() -> {
                for (int n = 0; n < 200; n++) {
                    try (RawHttp2Client client = new RawHttp2Client(PORT)) {
                        for (int j = 0; j < 10; j++) {
                            client.sendRequest(true);
                        }
                        client.flush();
                        // so that it is closed at a different moment each time
                        Thread.sleep(ThreadLocalRandom.current().nextInt(3), ThreadLocalRandom.current().nextInt(900_000));
                    } catch (IOException e) {
                        // closed by the server
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
            clients[i].setDaemon(true);
            clients[i].start();
        }
        for (final Thread client : clients) {
            client.join(20_000);
            assertFalse("a client is stuck", client.isAlive());
        }

        // times out way before the grace period is over
        httpServer.shutdown(30, TimeUnit.SECONDS).get(10, TimeUnit.SECONDS);
    }

    /**
     * A handler waiting for the connection window must not go on waiting once the client has closed the connection.
     */
    @Test
    public void testClosedConnectionWakesHandlerWaitingForTheConnectionWindow() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch failed = new CountDownLatch(1);
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                entered.countDown();
                try {
                    for (int i = 0; i < 64; i++) {
                        response.getOutputStream().write(new byte[16384]);
                        response.getOutputStream().flush();
                    }
                } catch (IOException e) {
                    failed.countDown();
                    throw e;
                }
            }
        });
        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            // the stream window is large enough, the connection window isn't
            client.sendWindowUpdate(client.sendRequest(true), 2_000_000);
            client.flush();
            assertTrue("the request did not reach the handler", entered.await(5, TimeUnit.SECONDS));
            assertFalse("the handler did not wait for the connection window", failed.await(500, TimeUnit.MILLISECONDS));
        }
        assertTrue("the handler is still waiting", failed.await(5, TimeUnit.SECONDS));
    }

    /**
     * The same if there is no other worker thread left, which could wake it.
     */
    @Test
    public void testClosedConnectionWakesHandlerOccupyingTheOnlyWorkerThread() throws Exception {
        singleWorkerThread = true;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                entered.countDown();
                try {
                    for (int i = 0; i < 64; i++) {
                        response.getOutputStream().write(new byte[16384]);
                        response.getOutputStream().flush();
                    }
                } finally {
                    finished.countDown();
                }
            }
        });
        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            client.sendWindowUpdate(client.sendRequest(true), 2_000_000);
            client.flush();
            assertTrue("the request did not reach the handler", entered.await(5, TimeUnit.SECONDS));
            assertFalse("the handler did not wait for the connection window", finished.await(500, TimeUnit.MILLISECONDS));
        }
        assertTrue("the handler is still waiting", finished.await(5, TimeUnit.SECONDS));
    }

    /**
     * The data waits for the window of the stream, but the handler for the connection's queue, which is full.
     */
    @Test
    public void testClosedConnectionNotifiesCompletionHandlerOfQueuedStreamDataBeforeRequestIsResumed() throws Exception {
        assertNotifiedBeforeRequestIsRecycled(Callback.COMPLETION_HANDLER, false, true);
    }

    /**
     * A request which is waiting for its turn when a graceful shutdown starts has been accepted before, so it has to be
     * served like the ones being processed already, instead of being answered with 503.
     */
    @Test
    public void testWaitingRequestIsServedDuringGracefulShutdown() throws Exception {
        maxConcurrentStreams = 1;
        final BlockingHandler handler = new BlockingHandler(1);
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int first = client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the handler", handler.entered.await(5, TimeUnit.SECONDS));
            client.sendRstStream(first, RawHttp2Client.ERROR_CANCEL);
            final int waiting = client.sendRequest(true);
            client.flush();
            Thread.sleep(300);

            final Future<HttpServer> shutdown = httpServer.shutdown(30, TimeUnit.SECONDS);
            Thread.sleep(300);
            handler.release.countDown();

            assertTrue("no response for the waiting request", client.awaitComplete(waiting, 5000));
            assertEquals("the waiting request was answered without being served", 2, handler.calls.get());
            shutdown.get(10, TimeUnit.SECONDS);
        } finally {
            handler.release.countDown();
        }
    }

    /**
     * The shutdown also has to wait for the handler of such a request if its stream is reset in the meantime.
     */
    @Test
    public void testGracefulShutdownWaitsForServiceOfFormerlyWaitingRequest() throws Exception {
        maxConcurrentStreams = 1;
        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch releaseFirst = new CountDownLatch(1);
        final CountDownLatch releaseSecond = new CountDownLatch(1);
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                (calls.incrementAndGet() == 1 ? releaseFirst : releaseSecond).await(30, TimeUnit.SECONDS);
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int first = client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the handler", awaitAtLeast(calls, 1));
            client.sendRstStream(first, RawHttp2Client.ERROR_CANCEL);
            final int waiting = client.sendRequest(true);
            client.flush();
            Thread.sleep(300);

            final Future<HttpServer> shutdown = httpServer.shutdown(30, TimeUnit.SECONDS);
            Thread.sleep(300);
            releaseFirst.countDown();
            assertTrue("the waiting request did not reach the handler", awaitAtLeast(calls, 2));
            client.sendRstStream(waiting, RawHttp2Client.ERROR_CANCEL);
            client.flush();

            Thread.sleep(500);
            assertFalse("the shutdown did not wait for service() to return", shutdown.isDone());
            releaseSecond.countDown();
            shutdown.get(10, TimeUnit.SECONDS);
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
        }
    }

    /**
     * The reset of a stream tells the application that its suspended request is cancelled. If the application fails to
     * handle that, it must neither affect the other requests of the connection, nor keep the slot of the request.
     */
    @Test
    public void testFailingCancellationDoesNotCloseTheConnection() throws Exception {
        maxConcurrentStreams = 1;
        startServer(new CancellationHandler(0, () -> {
            throw new IllegalStateException("expected by the test");
        }));
        assertNextRequestIsAnsweredAfterReset(0);
    }

    /**
     * The same if the request had timed out before its stream was reset.
     */
    @Test
    public void testFailingCancellationOnTimeoutReleasesTheSlot() throws Exception {
        maxConcurrentStreams = 1;
        final CountDownLatch timedOut = new CountDownLatch(1);
        startServer(new CancellationHandler(100, () -> {
            timedOut.countDown();
            throw new IllegalStateException("expected by the test");
        }));
        assertNextRequestIsAnsweredAfterReset(1500);
        assertEquals("the request did not time out", 0, timedOut.getCount());
    }

    /**
     * The requests of a connection which is told to go away are dropped from the queue of the worker pool, while their
     * streams stay open until the GOAWAY has been written. The client must not get a response for them until then: it would
     * take a request for served although the handler has never seen it.
     */
    @Test
    public void testRequestsDroppedFromTheQueueAreNotAnswered() throws Exception {
        singleWorkerThread = true;
        maxConcurrentStreams = 100;
        final BlockingHandler handler = new BlockingHandler(1);
        startServer(handler);

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int first = client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the handler", handler.entered.await(5, TimeUnit.SECONDS));
            final int[] queued = new int[5];
            for (int i = 0; i < queued.length; i++) {
                queued[i] = client.sendRequest(true);
            }
            client.flush();
            Thread.sleep(300);

            // what happens before the GOAWAY is written
            handler.stream.getHttp2Session().abandonRequests();
            handler.release.countDown();

            assertTrue("no response for the request which was being served", client.awaitComplete(first, 5000));
            Thread.sleep(500);
            assertEquals("service() was called for dropped requests", 1, handler.calls.get());
            for (final int streamId : queued) {
                assertFalse("got a response for a request the handler has never seen", client.awaitResponse(streamId, 0));
            }
        } finally {
            handler.release.countDown();
        }
    }

    /**
     * The same if it is the handler which ends the processing, by failing after it has suspended the request.
     */
    @Test
    public void testHandlerFailingDuringCancellationCompletesTheRequestOnce() throws Exception {
        maxConcurrentStreams = 1;
        final AtomicInteger completions = new AtomicInteger();
        final CountDownLatch completing = new CountDownLatch(1);
        final CancellationHandler handler = new CancellationHandler(0, () -> { });
        final AtomicBoolean firstCall = new AtomicBoolean(true);
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                final boolean isFirst = firstCall.compareAndSet(true, false);
                handler.service(request, response);
                if (isFirst) {
                    completing.await(5, TimeUnit.SECONDS);
                    throw new IllegalStateException("expected by the test");
                }
            }
        }, null, new BaseFilter() {
            private final AtomicBoolean first = new AtomicBoolean(true);

            @Override
            public NextAction handleRead(final FilterChainContext ctx) throws IOException {
                if (first.compareAndSet(true, false)) {
                    ctx.addCompletionListener(new FilterChainContext.CompletionListener() {
                        @Override
                        public void onComplete(final FilterChainContext context) {
                            completions.incrementAndGet();
                            completing.countDown();
                            try {
                                Thread.sleep(500);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    });
                }
                return ctx.getInvokeAction();
            }
        });

        assertNextRequestIsAnsweredAfterReset(0);
        assertEquals("the processing of the request was completed more than once", 1, completions.get());
    }

    /**
     * A handler may have to wait for the flow-control window of the connection to write its response. If its stream is
     * reset, it must stop waiting: the client may never open that window, and all the requests of the connection would have
     * to wait for the slot of the reset one.
     */
    @Test
    public void testResetWakesHandlerWaitingForTheConnectionWindow() throws Exception {
        assertResetFreesBlockedHandlers(64 * 65536);
    }

    /**
     * The same if the response has been written completely, and waits to be sent.
     */
    @Test
    public void testResetWakesResponseWaitingForTheConnectionWindowToFinish() throws Exception {
        assertResetFreesBlockedHandlers(100);
    }

    /**
     * A response without a body doesn't need the connection window: its request must not hold its slot until an unread
     * response to another one lets the window open.
     */
    @Test
    public void testResponsesWithoutBodyDoNotWaitForTheConnectionWindow() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                if (calls.incrementAndGet() == 1) {
                    response.getOutputStream().write(new byte[64 * 65536]);
                } else {
                    response.setStatus(204);
                }
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the handler", awaitAtLeast(calls, 1));
            Thread.sleep(200);
            fillConnectionQueue(client);

            for (int i = 0; i < 5 * MAX_CONCURRENT_STREAMS; i++) {
                final int streamId = client.sendRequest(true);
                client.flush();
                assertTrue("no response for request " + (i + 2), client.awaitComplete(streamId, 5000));
            }
        }
    }

    /**
     * The same for a response with a body which has been sent completely, before the response to another request filled the
     * connection's queue.
     */
    @Test
    public void testResponseSentBeforeDoesNotWaitForTheConnectionWindow() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch finish = new CountDownLatch(1);
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                switch (calls.incrementAndGet()) {
                case 1:
                    response.getOutputStream().write(new byte[10]);
                    response.flush();
                    finish.await(10, TimeUnit.SECONDS);
                    break;
                case 2:
                    response.getOutputStream().write(new byte[64 * 65536]);
                    break;
                default:
                    response.setStatus(204);
                }
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int sent = client.sendRequest(true);
            client.flush();
            assertTrue("no response for the first request", client.awaitResponse(sent, 5000));
            final int unread = client.sendRequest(true);
            client.flush();
            assertTrue("the second request did not reach the handler", awaitAtLeast(calls, 2));
            Thread.sleep(200);
            fillConnectionQueue(client, unread);

            finish.countDown();
            assertTrue("the first response is incomplete", client.awaitComplete(sent, 5000));
            final int next = client.sendRequest(true);
            client.flush();
            assertTrue("a request whose response has been sent still holds its slot", client.awaitComplete(next, 5000));
        }
    }

    /**
     * The same if the response has to wait for the connection window at first, and is sent while its handler is waiting: the
     * response to yet another request fills the connection's queue again.
     */
    @Test
    public void testResponseSentWhileWaitingReleasesItsSlot() throws Exception {
        maxConcurrentStreams = 3;
        final int length = 400_000;
        final AtomicInteger calls = new AtomicInteger();
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                final int call = calls.incrementAndGet();
                if (call > 3) {
                    response.setStatus(204);
                } else {
                    response.getOutputStream().write(new byte[call == 2 ? 100 : length]);
                }
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int[] streamIds = new int[3];
            for (int i = 0; i < 3; i++) {
                streamIds[i] = client.sendRequest(true);
                client.flush();
                assertTrue("request " + (i + 1) + " did not reach the handler", awaitAtLeast(calls, i + 1));
                Thread.sleep(200);
                if (i != 1) {
                    fillConnectionQueue(client, streamIds[i]);
                }
            }

            // enough for the first two responses, but not for the third one
            client.sendWindowUpdate(0, length + 100 - 65535 + 1000);
            client.flush();
            assertTrue("the first response is incomplete", client.awaitComplete(streamIds[0], 5000));
            assertTrue("the second response is incomplete", client.awaitComplete(streamIds[1], 5000));

            for (int i = 0; i < 4; i++) {
                final int next = client.sendRequest(true);
                client.flush();
                assertTrue("a request whose response has been sent still holds its slot", client.awaitComplete(next, 5000));
            }
        }
    }

    /**
     * Discarding the data of a reset stream takes place on the thread which reads the connection. It must not take long,
     * however many small pieces are waiting to be sent.
     */
    @Test
    public void testResetOfStreamWithManyQueuedWritesDoesNotStallTheConnection() throws Exception {
        maxConcurrentStreams = 10;
        final int writes = 30_000;
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger written = new AtomicInteger();
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                final int call = calls.incrementAndGet();
                if (call == 1) {
                    // uses up the connection window
                    response.getOutputStream().write(new byte[65535]);
                } else if (call <= 3) {
                    for (int i = 0; i < writes; i++) {
                        response.getOutputStream().write(1);
                        response.flush();
                        written.incrementAndGet();
                    }
                } else {
                    response.setStatus(204);
                }
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            int streamId = client.sendRequest(true);
            client.flush();
            assertTrue("the first response is incomplete", client.awaitComplete(streamId, 5000));
            for (int i = 1; i <= 2; i++) {
                streamId = client.sendRequest(true);
                client.flush();
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (written.get() < i * writes && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertEquals("the pieces were not queued", i * writes, written.get());
            }

            client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
            final int next = client.sendRequest(true);
            client.flush();
            assertTrue("the reset stalled the connection", client.awaitComplete(next, 2000));
        }
    }

    /**
     * A stream is closed once the end of its response is queued, and closed streams are forgotten from time to time. One
     * whose handler still waits for the connection window must not be, or a reset would not reach the handler any more.
     */
    @Test
    public void testResetWakesHandlerOfClosedStreamAfterManyRequests() throws Exception {
        maxConcurrentStreams = 3;
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger bodyLength = new AtomicInteger(64 * 65536);
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                final int length = bodyLength.get();
                calls.incrementAndGet();
                if (length == 0) {
                    response.setStatus(204);
                } else {
                    response.getOutputStream().write(new byte[length]);
                }
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the handler", awaitAtLeast(calls, 1));
            Thread.sleep(200);
            fillConnectionQueue(client);

            bodyLength.set(100);
            final int waiting = client.sendRequest(true);
            client.flush();
            assertTrue("the second request did not reach the handler", awaitAtLeast(calls, 2));
            Thread.sleep(200);

            bodyLength.set(0);
            for (int i = 0; i < 200; i++) {
                final int streamId = client.sendRequest(true);
                client.flush();
                assertTrue("no response for request " + (i + 3), client.awaitComplete(streamId, 5000));
            }

            client.sendRstStream(waiting, RawHttp2Client.ERROR_CANCEL);
            client.flush();
            Thread.sleep(200);

            // takes the last slot, unless the reset request has given its one back
            bodyLength.set(100);
            client.sendRequest(true);
            client.flush();
            assertTrue("the request after the reset did not reach the handler", awaitAtLeast(calls, 203));
            Thread.sleep(200);

            bodyLength.set(0);
            final int next = client.sendRequest(true);
            client.flush();
            assertTrue("the reset request still holds its slot", client.awaitComplete(next, 5000));
        }
    }

    /**
     * The same for a response which is written without blocking.
     */
    @Test
    public void testResetNotifiesWriteHandlerWaitingForTheConnectionWindow() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch failed = new CountDownLatch(1);
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                if (calls.incrementAndGet() == 1) {
                    response.getOutputStream().write(new byte[64 * 65536]);
                    return;
                }
                response.suspend();
                response.getNIOOutputStream().notifyCanWrite(new WriteHandler() {
                    @Override
                    public void onWritePossible() {
                    }

                    @Override
                    public void onError(final Throwable t) {
                        failed.countDown();
                    }
                });
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            client.sendRequest(true);
            client.flush();
            Thread.sleep(300);
            fillConnectionQueue(client);
            final int waiting = client.sendRequest(true);
            client.flush();
            assertTrue("the request did not reach the handler", awaitAtLeast(calls, 2));
            Thread.sleep(200);
            assertEquals("the handler does not have to wait", 1, failed.getCount());
            client.sendRstStream(waiting, RawHttp2Client.ERROR_CANCEL);
            client.flush();
            assertTrue("the WriteHandler was not notified about the reset", failed.await(5, TimeUnit.SECONDS));
        }
    }

    // -------------------------------------------------------- Private Methods

    /**
     * Closes a connection with two requests. The callback which is called first is slow, so that there is a lot of time for
     * the other request to be finished before its own callback is called.
     *
     * @param callback how the requests learn about their data
     * @param isBlocking whether the requests are blocked in a write, or else suspended and resumed by a {@link WriteHandler}
     * @param fillConnectionQueue whether the first request fills the connection's queue, and the data of the second one
     * stays in the queue of its stream
     */
    private void assertNotifiedBeforeRequestIsRecycled(final Callback callback, final boolean isBlocking,
            final boolean fillConnectionQueue) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger notified = new AtomicInteger();
        final AtomicInteger intact = new AtomicInteger();
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                final boolean isFirst = calls.get() == 0;
                final FilterChainContext context = request.getContext();
                final EmptyCompletionHandler<Object> handler = new EmptyCompletionHandler<Object>() {
                    @Override
                    public void failed(final Throwable t) {
                        completed(null);
                    }

                    @Override
                    public void completed(final Object ignored) {
                        if (request.getContext() == context && response.getRequest() == request) {
                            intact.incrementAndGet();
                        }
                        if (notified.incrementAndGet() == 1) {
                            awaitUninterruptibly(new CountDownLatch(1), 500);
                        }
                    }
                };
                if (!isBlocking) {
                    response.suspend();
                }
                final int length = fillConnectionQueue && !isFirst ? 65536 + 10000 : 4 * 65536;
                final HttpContent content = HttpContent.builder(response.getResponse())
                        .content(Buffers.wrap(null, new byte[length])).build();
                if (callback == Callback.FLUSH_HANDLER) {
                    context.write(content);
                    context.flush(handler);
                } else {
                    context.write(content, new EmptyCompletionHandler<WriteResult>() {
                        @Override
                        public void failed(final Throwable t) {
                            handler.failed(t);
                        }
                    });
                }
                calls.incrementAndGet();
                if (isBlocking) {
                    response.getOutputStream().write(new byte[65536]);
                    response.getOutputStream().flush();
                } else {
                    response.getNIOOutputStream().notifyCanWrite(new WriteHandler() {
                        @Override
                        public void onWritePossible() {
                        }

                        @Override
                        public void onError(final Throwable t) {
                            response.resume();
                        }
                    });
                }
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int first = client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the handler", awaitAtLeast(calls, 1));
            if (fillConnectionQueue) {
                fillConnectionQueue(client, first);
            }
            client.sendRequest(true);
            client.flush();
            assertTrue("the second request did not reach the handler", awaitAtLeast(calls, 2));
            Thread.sleep(200);
            assertEquals("a callback was called too early", 0, notified.get());
        }
        assertTrue("the callbacks were not called", awaitAtLeast(notified, 2));
        assertEquals("requests which had not been recycled when their callback was called", 2, intact.get());
    }

    private enum Callback {
        COMPLETION_HANDLER, WRITE_HANDLER, FLUSH_HANDLER
    }

    private static void awaitUninterruptibly(final CountDownLatch latch) {
        awaitUninterruptibly(latch, 30_000);
    }

    private static void awaitUninterruptibly(final CountDownLatch latch, final long timeoutMillis) {
        try {
            latch.await(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Lets the client's first response use up the window of the connection, and resets requests whose responses have to
     * wait for it.
     *
     * @param length the length of the responses to the requests which are reset
     */
    private void assertResetFreesBlockedHandlers(final int length) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicBoolean isEmpty = new AtomicBoolean();
        startServer(new HttpHandler() {
            @Override
            public void service(final Request request, final Response response) throws Exception {
                final int call = calls.incrementAndGet();
                if (isEmpty.get()) {
                    response.setStatus(204);
                } else if (call == 1) {
                    response.getOutputStream().write(new byte[64 * 65536]);
                } else {
                    // in pieces which fit into the stream's own queue: it is the connection's queue which is full
                    for (int remaining = length; remaining > 0; remaining -= 65536) {
                        response.getOutputStream().write(new byte[Math.min(remaining, 65536)]);
                    }
                }
            }
        });

        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            client.sendRequest(true);
            client.flush();
            assertTrue("the first request did not reach the handler", awaitAtLeast(calls, 1));
            Thread.sleep(300);
            fillConnectionQueue(client);

            for (int i = 0; i < 2 * MAX_CONCURRENT_STREAMS; i++) {
                final int streamId = client.sendRequest(true);
                client.flush();
                assertTrue("request " + (i + 2) + " has to wait for one whose stream has been reset", awaitAtLeast(calls, i + 2));
                Thread.sleep(200);
                client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
                client.flush();
            }

            isEmpty.set(true);
            final int next = client.sendRequest(true);
            client.flush();
            assertTrue("no response for the request after the resets", client.awaitComplete(next, 5000));
        }
    }

    /**
     * Opens the window of the stream (the first one by default), but not that of the connection: its data moves on to the connection's queue.
     */
    private static void fillConnectionQueue(final RawHttp2Client client) throws Exception {
        fillConnectionQueue(client, 1);
    }

    private static void fillConnectionQueue(final RawHttp2Client client, final int streamId) throws Exception {
        client.sendWindowUpdate(streamId, 1 << 20);
        client.flush();
        Thread.sleep(200);
    }

    /**
     * Resets the stream of a request, which is suspended by a {@link CancellationHandler}, and expects the next request on
     * the same connection to be answered.
     */
    private static void assertNextRequestIsAnsweredAfterReset(final long resetDelayMillis) throws Exception {
        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            final int suspended = client.sendRequest(true);
            client.flush();
            Thread.sleep(200 + resetDelayMillis);
            client.sendRstStream(suspended, RawHttp2Client.ERROR_CANCEL);
            final int next = client.sendRequest(true);
            client.flush();
            final boolean isAnswered = client.awaitComplete(next, 5000);
            assertFalse("the reset of a stream closed the connection", client.isClosedByServer());
            assertTrue("no response for the request after the reset", isAnswered);
        }
    }

    private static void assertRequestsAreAnswered(final int count) throws Exception {
        try (RawHttp2Client client = new RawHttp2Client(PORT)) {
            for (int i = 0; i < count; i++) {
                final int streamId = client.sendRequest(true);
                client.flush();
                assertTrue("no response for request " + (i + 1) + ", the slot of an answered one was not released", client.awaitComplete(streamId, 5000));
            }
        }
    }

    private void startServer(final HttpHandler handler) throws Exception {
        startServer(handler, null, null);
    }

    /**
     * @param http2Executor the executor for the HTTP/2 filter to dispatch requests to, or {@code null} for the default
     * configuration, where the requests are dispatched on the connection's read thread
     * @param filterBeforeHandler a filter to be put between the HTTP/2 filter and the HTTP server filter, may be
     * {@code null}
     */
    private void startServer(final HttpHandler handler, final ExecutorService http2Executor, final Filter filterBeforeHandler) throws Exception {
        httpServer = HttpServer.createSimpleServer(null, PORT);
        final NetworkListener listener = httpServer.getListener("grizzly");
        listener.setSendFileEnabled(false);
        listener.getKeepAlive().setIdleTimeoutInSeconds(-1);
        if (singleWorkerThread) {
            // Requests wait in the queue of the worker pool for as long as its only thread is busy.
            listener.getTransport().getWorkerThreadPoolConfig().setCorePoolSize(1).setMaxPoolSize(1);
        }

        final Http2Configuration.Http2ConfigurationBuilder configuration = Http2Configuration.builder().disableCipherCheck(true)
                .maxConcurrentStreams(maxConcurrentStreams).maxResetBurst(resetBudget).maxResetsPerSecond(0)
                .holdSlotUntilProcessingComplete(holdSlot);
        if (http2Executor != null) {
            configuration.executorService(http2Executor);
        }
        http2Addon = new Http2AddOn(configuration.build());
        listener.registerAddOn(http2Addon);

        if (filterBeforeHandler != null) {
            listener.registerAddOn(new AddOn() {
                @Override
                public void setup(final NetworkListener networkListener, final FilterChainBuilder builder) {
                    builder.add(builder.indexOfType(org.glassfish.grizzly.http.server.HttpServerFilter.class), filterBeforeHandler);
                }
            });
        }

        if (probe != null) {
            httpServer.getServerConfiguration().getMonitoringConfig().getWebServerConfig().addProbes(probe);
        }
        httpServer.getServerConfiguration().addHttpHandler(handler, "/");
        httpServer.start();
    }

    private static void assertWithinLimit(final SlowHandler handler) {
        assertTrue("up to " + handler.peak.get() + " service() calls ran at the same time, the limit is " + MAX_CONCURRENT_STREAMS,
                handler.peak.get() <= MAX_CONCURRENT_STREAMS);
    }

    private static boolean awaitAtLeast(final AtomicInteger counter, final int expected) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (counter.get() < expected && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        return counter.get() >= expected;
    }

    /**
     * Like {@link #flood}, but every stream is reset only after the handler has started serving its request, or after
     * a moment if it doesn't (the stream has been refused). Stops early if the server closes the connection.
     */
    private static void floodPaced(final RawHttp2Client client, final boolean endStream, final SlowHandler handler) throws InterruptedException {
        try {
            for (int i = 0; i < PACED_FLOOD_SIZE && !client.isClosedByServer() && client.getGoAwayErrorCode() == -1; i++) {
                final int callsBefore = handler.calls.get();
                final int streamId = client.sendRequest(endStream);
                client.flush();
                final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25);
                while (handler.calls.get() == callsBefore && System.nanoTime() < deadline) {
                    Thread.sleep(1);
                }
                client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
                client.flush();
            }
        } catch (IOException e) {
            // the server has closed the connection
        }
    }

    private static void awaitServerReset(final RawHttp2Client client, final int streamId, final int errorCode) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (client.getServerResetCode(streamId) == -1 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals("RST_STREAM error code the server sent for stream " + streamId, errorCode, client.getServerResetCode(streamId));
    }

    private static void assertEnhanceYourCalm(final RawHttp2Client client) throws InterruptedException {
        assertTrue("the server did not send GOAWAY", client.awaitGoAway(5000));
        assertEquals("GOAWAY error code", RawHttp2Client.ERROR_ENHANCE_YOUR_CALM, client.getGoAwayErrorCode());
        assertTrue("the server did not close the connection", client.awaitClosed(5000));
    }

    /**
     * Opens {@link #FLOOD_SIZE} streams, each one followed by RST_STREAM right away. Stops early if the server closes
     * the connection.
     */
    private static void flood(final RawHttp2Client client, final boolean endStream) {
        try {
            for (int i = 0; i < FLOOD_SIZE; i++) {
                final int streamId = client.sendRequest(endStream);
                client.sendRstStream(streamId, RawHttp2Client.ERROR_CANCEL);
            }
            client.flush();
        } catch (IOException e) {
            // the server has closed the connection
        }
    }

    /**
     * Pushes {@code /pushed} along with each of the first {@code pushes} responses; takes a while over every later
     * response, recording how many service() calls run at the same time.
     */
    private static final class PushOnceThenConcurrencyHandler extends HttpHandler {
        final int pushes;
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger current = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();

        PushOnceThenConcurrencyHandler(final int pushes) {
            this.pushes = pushes;
        }

        @Override
        public void service(final Request request, final Response response) throws Exception {
            if (calls.incrementAndGet() <= pushes) {
                request.newPushBuilder().path("/pushed").push();
            } else {
                peak.accumulateAndGet(current.incrementAndGet(), Math::max);
                try {
                    Thread.sleep(500);
                } finally {
                    current.decrementAndGet();
                }
            }
            response.setContentType("text/plain");
            response.getWriter().write("ok");
        }
    }

    /**
     * Suspends the first request without a timeout, as a long poll would, and answers the others right away.
     */
    private static final class SuspendingHandler extends HttpHandler {
        final CountDownLatch suspended = new CountDownLatch(1);
        final CountDownLatch cancelled = new CountDownLatch(1);
        private final AtomicBoolean first = new AtomicBoolean(true);

        @Override
        public void service(final Request request, final Response response) throws Exception {
            if (first.compareAndSet(true, false)) {
                response.suspend(0, TimeUnit.MILLISECONDS, new EmptyCompletionHandler<Response>() {
                    @Override
                    public void cancelled() {
                        cancelled.countDown();
                    }
                });
                suspended.countDown();
                return;
            }
            response.setContentType("text/plain");
            response.getWriter().write("ok");
        }
    }

    /**
     * Suspends the first request, runs the given code when it is cancelled, and answers the others right away.
     */
    private static final class CancellationHandler extends HttpHandler {
        private final long timeoutMillis;
        private final Runnable onCancelled;
        private final AtomicBoolean first = new AtomicBoolean(true);

        CancellationHandler(final long timeoutMillis, final Runnable onCancelled) {
            this.timeoutMillis = timeoutMillis;
            this.onCancelled = onCancelled;
        }

        @Override
        public void service(final Request request, final Response response) throws Exception {
            if (first.compareAndSet(true, false)) {
                response.suspend(timeoutMillis, TimeUnit.MILLISECONDS, new EmptyCompletionHandler<Response>() {
                    @Override
                    public void cancelled() {
                        onCancelled.run();
                    }
                });
                return;
            }
            response.getWriter().write("ok");
        }
    }

    /**
     * Answers right away with a body which doesn't fit into a zero flow-control window.
     */
    private static final class FastHandler extends HttpHandler {
        final AtomicInteger served = new AtomicInteger();

        @Override
        public void service(final Request request, final Response response) throws Exception {
            try {
                response.setContentType("text/plain");
                response.getWriter().write("a response body");
            } finally {
                served.incrementAndGet();
            }
        }
    }

    /**
     * Pushes {@code /pushed} along with the response to any other path, and takes a while over every response, pushed
     * or not, so that the pushed stream and the client's streams are open at the same time.
     */
    private static final class SlowPushingHandler extends HttpHandler {

        @Override
        public void service(final Request request, final Response response) throws Exception {
            if (!"/pushed".equals(request.getRequestURI())) {
                final PushBuilder pushBuilder = request.newPushBuilder();
                if (pushBuilder == null) {
                    throw new IllegalStateException("push is not enabled");
                }
                pushBuilder.path("/pushed").push();
            }
            Thread.sleep(500);
            response.setContentType("text/plain");
            response.getWriter().write("ok");
        }
    }

    /**
     * Pushes {@code /pushed} a number of times, a little apart, along with the response to any other path, and records
     * how many service() calls, pushed or not, run at the same time.
     */
    private static final class ConcurrencyPushingHandler extends HttpHandler {
        final int pushes;
        final AtomicInteger current = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();

        ConcurrencyPushingHandler(final int pushes) {
            this.pushes = pushes;
        }

        @Override
        public void service(final Request request, final Response response) throws Exception {
            peak.accumulateAndGet(current.incrementAndGet(), Math::max);
            try {
                if (!"/pushed".equals(request.getRequestURI())) {
                    for (int i = 0; i < pushes; i++) {
                        final PushBuilder pushBuilder = request.newPushBuilder();
                        if (pushBuilder == null) {
                            throw new IllegalStateException("push is not enabled");
                        }
                        pushBuilder.path("/pushed").push();
                        // gives the client the time to decline the push, which frees the stream's slot
                        Thread.sleep(50);
                    }
                }
                Thread.sleep(HANDLER_DURATION_MILLIS * 2);
                response.setContentType("text/plain");
                response.getWriter().write("ok");
            } finally {
                current.decrementAndGet();
            }
        }
    }

    private static final class BlockingHandler extends HttpHandler {
        final CountDownLatch entered;
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        volatile Http2Stream stream;

        BlockingHandler(final int expectedRequests) {
            entered = new CountDownLatch(expectedRequests);
        }

        @Override
        public void service(final Request request, final Response response) throws Exception {
            calls.incrementAndGet();
            stream = (Http2Stream) request.getAttribute(Http2Stream.HTTP2_STREAM_ATTRIBUTE);
            entered.countDown();
            release.await(30, TimeUnit.SECONDS);
            response.setContentType("text/plain");
            response.getWriter().write("ok");
        }
    }

    private static final class SlowHandler extends HttpHandler {
        final AtomicInteger current = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean fail;

        @Override
        public void service(final Request request, final Response response) throws Exception {
            calls.incrementAndGet();
            peak.accumulateAndGet(current.incrementAndGet(), Math::max);
            try {
                Thread.sleep(HANDLER_DURATION_MILLIS);
                if (fail) {
                    throw new IllegalStateException("handler failure expected by the test");
                }
                response.setContentType("text/plain");
                response.getWriter().write("ok");
            } finally {
                current.decrementAndGet();
            }
        }
    }

    /**
     * Holds each request for a while like a slow filter would, then drops it without a response: the request is
     * recycled and never reaches the handler.
     */
    private static final class RejectingFilter extends BaseFilter {
        final AtomicBoolean reject = new AtomicBoolean(true);
        final AtomicInteger seen = new AtomicInteger();
        final AtomicInteger rejected = new AtomicInteger();

        @Override
        public NextAction handleRead(final FilterChainContext ctx) throws IOException {
            if (!reject.get()) {
                return ctx.getInvokeAction();
            }
            seen.incrementAndGet();
            final HttpContent content = ctx.getMessage();
            final HttpHeader request = content.getHttpHeader();
            // The request is recycled only after the filter chain has returned, as whoever drops it would do.
            final Thread dropper = new Thread(() -> {
                try {
                    Thread.sleep(HANDLER_DURATION_MILLIS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                request.recycle();
                rejected.incrementAndGet();
            });
            dropper.setDaemon(true);
            dropper.start();
            return ctx.getStopAction();
        }
    }

    /**
     * Answers every request itself, on the current or on another thread, and stops the chain.
     */
    private static final class AnsweringFilter extends BaseFilter {
        private final boolean later;

        AnsweringFilter(final boolean later) {
            this.later = later;
        }

        @Override
        public NextAction handleRead(final FilterChainContext ctx) throws IOException {
            final HttpResponsePacket response = ((HttpRequestPacket) ((HttpContent) ctx.getMessage()).getHttpHeader()).getResponse();
            response.setStatus(200);
            final HttpContent answer = HttpContent.builder(response).content(Buffers.wrap(null, "ok")).last(true).build();
            if (later) {
                final FilterChainContext copy = ctx.copy();
                final Thread writer = new Thread(() -> {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    copy.write(answer);
                });
                writer.setDaemon(true);
                writer.start();
            } else {
                ctx.write(answer);
            }
            return ctx.getStopAction();
        }
    }

    /**
     * Blocks the first request, and with it the only thread of the executor the HTTP/2 filter dispatches to.
     */
    private static final class BlockingFilter extends BaseFilter {
        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public NextAction handleRead(final FilterChainContext ctx) throws IOException {
            calls.incrementAndGet();
            entered.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ctx.getInvokeAction();
        }
    }
}
