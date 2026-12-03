/*
 * Copyright (c) 2026 Contributors to the Eclipse Foundation.
 * Copyright (c) 2008, 2020 Oracle and/or its affiliates. All rights reserved.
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

package org.glassfish.grizzly.nio;

import java.io.IOException;
import java.net.SocketAddress;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.glassfish.grizzly.AbstractWriter;
import org.glassfish.grizzly.CloseReason;
import org.glassfish.grizzly.CompletionHandler;
import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.Context;
import org.glassfish.grizzly.Grizzly;
import org.glassfish.grizzly.IOEvent;
import org.glassfish.grizzly.WriteHandler;
import org.glassfish.grizzly.WriteResult;
import org.glassfish.grizzly.asyncqueue.AsyncQueueWriter;
import org.glassfish.grizzly.asyncqueue.AsyncWriteQueueRecord;
import org.glassfish.grizzly.asyncqueue.MessageCloner;
import org.glassfish.grizzly.asyncqueue.PushBackHandler;
import org.glassfish.grizzly.asyncqueue.RecordWriteResult;
import org.glassfish.grizzly.asyncqueue.TaskQueue;
import org.glassfish.grizzly.asyncqueue.WritableMessage;

/**
 * The {@link AsyncQueueWriter} implementation, based on the Java NIO
 *
 * @author Alexey Stashok
 * @author Ryan Lubke
 * @author Gustav Trede
 */
@SuppressWarnings({ "unchecked", "deprecation" })
public abstract class AbstractNIOAsyncQueueWriter extends AbstractWriter<SocketAddress> implements AsyncQueueWriter<SocketAddress> {

    private final static Logger LOGGER = Grizzly.logger(AbstractNIOAsyncQueueWriter.class);

    /**
     * Pending bytes from which writes held back by a corked connection are written without waiting for the uncork, unless
     * the connection's max async write queue size is lower, see {@link NIOConnection#corkWrites()}.
     */
    static final int MAX_CORKED_BYTES = 64 * 1024;

    protected final NIOTransport transport;

    protected volatile int maxPendingBytes = AUTO_SIZE;

    protected volatile int maxWriteReentrants = 10;

    private volatile boolean isAllowDirectWrite = true;

    private volatile int pendingBytesHardLimitMultiplier = AUTO_SIZE;

    public AbstractNIOAsyncQueueWriter(NIOTransport transport) {
        this.transport = transport;
    }

    /**
     * {@inheritDoc}
     */
    @Deprecated
    @Override
    public boolean canWrite(final Connection<SocketAddress> connection, final int size) {
        return canWrite(connection);
    }

    @Override
    public boolean canWrite(final Connection<SocketAddress> connection) {
        final NIOConnection nioConnection = (NIOConnection) connection;
        final int connectionMaxPendingBytes = nioConnection.getMaxAsyncWriteQueueSize();

        if (!nioConnection.isOpen()) {
            return false;
        }

        if (connectionMaxPendingBytes < 0) {
            return true;
        }

        final TaskQueue<AsyncWriteQueueRecord> connectionQueue = nioConnection.getAsyncWriteQueue();
        final int size = connectionQueue.spaceInBytes();

        if (size == 0 || size < connectionMaxPendingBytes) {
            return true;
        }

        if (nioConnection.heldWritesState == NIOConnection.HELD && nioConnection.isWritesCorked()) {
            // the caller would wait for writes it holds back itself: write them now
            flushHeldWrites(nioConnection);
            final int sizeAfterFlush = connectionQueue.spaceInBytes();
            // the flush may have closed the connection
            return nioConnection.isOpen() && (sizeAfterFlush == 0 || sizeAfterFlush < connectionMaxPendingBytes);
        }

        return false;
    }

    /**
     * {@inheritDoc}
     */
    @Deprecated
    @Override
    public void notifyWritePossible(final Connection<SocketAddress> connection, final WriteHandler writeHandler, final int size) {
        notifyWritePossible(connection, writeHandler);
    }

    @Override
    public void notifyWritePossible(final Connection<SocketAddress> connection, final WriteHandler writeHandler) {
        final NIOConnection nioConnection = (NIOConnection) connection;
        if (rejectIfClosed(nioConnection, writeHandler)) {
            return;
        }
        if (nioConnection.isWritesCorked()) {
            // the caller would wait for writes it holds back itself: write them now
            flushHeldWrites(nioConnection);
            // the flush may have closed the connection (a graceful close held behind the writes, a failing handler)
            if (rejectIfClosed(nioConnection, writeHandler)) {
                return;
            }
        }
        nioConnection.getAsyncWriteQueue().notifyWritePossible(writeHandler);
    }

    private static boolean rejectIfClosed(final Connection<?> connection, final WriteHandler writeHandler) {
        if (connection.isOpen()) {
            return false;
        }
        if (writeHandler != null) {
            final CloseReason reason = connection.getCloseReason();
            writeHandler.onError(new IOException("Connection is closed", reason != null ? reason.getCause() : null));
        }
        return true;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void setMaxPendingBytesPerConnection(final int maxPendingBytes) {
        this.maxPendingBytes = maxPendingBytes < AUTO_SIZE ? AUTO_SIZE : maxPendingBytes;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int getMaxPendingBytesPerConnection() {
        return maxPendingBytes;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void setPendingBytesHardLimitMultiplier(final int multiplier) {
        this.pendingBytesHardLimitMultiplier = multiplier > 0 ? multiplier : AUTO_SIZE;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int getPendingBytesHardLimitMultiplier() {
        return pendingBytesHardLimitMultiplier;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean isAllowDirectWrite() {
        return isAllowDirectWrite;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void setAllowDirectWrite(final boolean isAllowDirectWrite) {
        this.isAllowDirectWrite = isAllowDirectWrite;
    }

    @Override
    public void write(final Connection<SocketAddress> connection, final SocketAddress dstAddress, final WritableMessage message,
            final CompletionHandler<WriteResult<WritableMessage, SocketAddress>> completionHandler, final MessageCloner<WritableMessage> cloner) {
        write(connection, dstAddress, message, completionHandler, null, cloner);
    }

    @Override
    @Deprecated
    public void write(final Connection<SocketAddress> connection, SocketAddress dstAddress, final WritableMessage message,
            final CompletionHandler<WriteResult<WritableMessage, SocketAddress>> completionHandler, final PushBackHandler pushBackHandler) {
        write(connection, dstAddress, message, completionHandler, pushBackHandler, null);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Deprecated
    public void write(final Connection<SocketAddress> connection, final SocketAddress dstAddress, final WritableMessage message,
            final CompletionHandler<WriteResult<WritableMessage, SocketAddress>> completionHandler, final PushBackHandler pushBackHandler,
            final MessageCloner<WritableMessage> cloner) {

        final NIOConnection nioConnection = (NIOConnection) connection;

        // create and initialize the write queue record
        final AsyncWriteQueueRecord queueRecord = createRecord(nioConnection, message, completionHandler, dstAddress, pushBackHandler,
                !message.hasRemaining() || message.isExternal());

        if (nioConnection == null) {
            queueRecord.notifyFailure(new IOException("Connection is null"));
            return;
        }

        if (!nioConnection.isOpen()) {
            onWriteFailure(nioConnection, queueRecord, nioConnection.getCloseReason().getCause());
            return;
        }

        // Get connection async write queue
        final TaskQueue<AsyncWriteQueueRecord> writeTaskQueue = nioConnection.getAsyncWriteQueue();

        // For empty buffer reserve 1 byte space
        final int bytesToReserve = (int) queueRecord.getBytesToReserve();

        final int pendingBytes = writeTaskQueue.reserveSpace(bytesToReserve);
        final boolean isCurrent = pendingBytes == bytesToReserve;

        final boolean isLogFine = LOGGER.isLoggable(Level.FINEST);

        final int maxPendingBytes = nioConnection.getMaxAsyncWriteQueueSize();
        final long hardLimit = (long) maxPendingBytes * nioConnection.getAsyncWriteQueueSizeHardLimitMultiplier();
        // A writer that found canWrite() true had the queue below maxPendingBytes, so its record is accepted whatever
        // its size. Only a writer that keeps adding to a queue that is already full runs into the hard limit.
        final int pendingBytesBefore = pendingBytes - bytesToReserve;
        if (maxPendingBytes >= 0 && hardLimit >= 0 && pendingBytesBefore >= maxPendingBytes && pendingBytes > hardLimit) {
            if (isLogFine) {
                doFineLog(
                        "Asynchronous write queue hard limit exceeded. connection={0}, record={1}, directWrite={2}, size={3}, isUncountable={4}, bytesToReserve={5}, pendingBytes={6}, maxPendingBytes={7}, hardLimit={8}",
                        nioConnection, queueRecord, isCurrent, queueRecord.remaining(), queueRecord.isUncountable(),
                        bytesToReserve, pendingBytes, maxPendingBytes, hardLimit);
            }
            writeTaskQueue.releaseSpace(bytesToReserve);
            // In the case of a graceful close, a trick involving writing Buffers#EMPTY_BUFFER is used.
            // However, there is no need to allow additional writes in situations where an overflow occurs during the write operation.
            onWriteFailure(nioConnection, queueRecord, false,
                           new IOException("Asynchronous write queue limit exceeded for connection"));
            return;
        }

        if (isLogFine) {
            doFineLog(
                    "AsyncQueueWriter.write connection={0}, record={1}, " + "directWrite={2}, size={3}, isUncountable={4}, "
                            + "bytesToReserve={5}, pendingBytes={6}, hardLimit={7}",
                    nioConnection, queueRecord, isCurrent, queueRecord.remaining(), queueRecord.isUncountable(), bytesToReserve, pendingBytes, hardLimit);
        }

        final Reentrant reentrants = Reentrant.getWriteReentrant();

        try {
            if (!reentrants.inc()) {
                // Max number of reentrants is reached

                queueRecord.setMessage(cloneRecordIfNeeded(nioConnection, cloner, message));

                if (isCurrent) { // current but can't write because of maxReentrants limit
                    writeTaskQueue.setCurrentElement(queueRecord);
                    nioConnection.simulateIOEvent(IOEvent.WRITE);
                } else {
                    writeTaskQueue.offer(queueRecord);
                }

                return;
            }

            if (nioConnection.isWritesCorked()) {
                // Corked by this thread: queue without writing and without asking for OP_WRITE, see
                // NIOConnection#corkWrites(). A record that becomes the head of the queue marks it HELD: processAsync()
                // leaves the queue alone until this thread writes it, together with the records of any thread queued
                // behind it, in flushHeldWrites().
                queueRecord.setMessage(cloneRecordIfNeeded(nioConnection, cloner, message));
                if (isCurrent) {
                    // fails if processAsync() of a WRITE event is still running: then it writes the record, as one that
                    // found the queue empty returns EXPECTING_MORE (WRITE interest stays enabled) and runs again
                    NIOConnection.heldWritesStateUpdater.compareAndSet(nioConnection, NIOConnection.NONE_HELD, NIOConnection.HELD);
                    writeTaskQueue.setCurrentElement(queueRecord);
                } else {
                    writeTaskQueue.offer(queueRecord);
                }

                if (pendingBytes >= (maxPendingBytes < 0 ? MAX_CORKED_BYTES : Math.min(MAX_CORKED_BYTES, maxPendingBytes))) {
                    flushHeldWrites(nioConnection);
                }
                return;
            }

            if (isCurrent && isAllowDirectWrite) {

                // If we can write directly - do it w/o creating queue record (simple)
                final RecordWriteResult writeResult = write0(nioConnection, queueRecord);
                final int bytesToRelease = (int) writeResult.bytesToReleaseAfterLastWrite();

                final boolean isFinished = queueRecord.isFinished();

                final int pendingBytesAfterRelease = writeTaskQueue.releaseSpaceAndNotify(bytesToRelease);

                final boolean isQueueEmpty = pendingBytesAfterRelease == 0;

                if (isLogFine) {
                    doFineLog(
                            "AsyncQueueWriter.write directWrite connection={0}, record={1}, " + "isFinished={2}, remaining={3}, isUncountable={4}, "
                                    + "bytesToRelease={5}, pendingBytesAfterRelease={6}",
                            nioConnection, queueRecord, isFinished, queueRecord.remaining(), queueRecord.isUncountable(), bytesToRelease,
                            pendingBytesAfterRelease);
                }

                if (isFinished) {
                    queueRecord.notifyCompleteAndRecycle();
                    if (!isQueueEmpty) {
                        nioConnection.simulateIOEvent(IOEvent.WRITE);
                    }
                    return;
                }
            }

            queueRecord.setMessage(cloneRecordIfNeeded(nioConnection, cloner, message));

            if (isLogFine) {
                doFineLog("AsyncQueueWriter.write queuing connection={0}, record={1}, " + "size={2}, isUncountable={3}", nioConnection, queueRecord,
                        queueRecord.remaining(), queueRecord.isUncountable());
            }

            if (isCurrent) { // current but not finished.
                writeTaskQueue.setCurrentElement(queueRecord);
                onReadyToWrite(nioConnection);
            } else {
                writeTaskQueue.offer(queueRecord);
            }
        } catch (IOException e) {
            if (isLogFine) {
                LOGGER.log(Level.FINEST, "AsyncQueueWriter.write exception. connection=" + nioConnection + " record=" + queueRecord, e);
            }

            onWriteFailure(nioConnection, queueRecord, e);
        } finally {
            reentrants.dec();
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public AsyncResult processAsync(final Context context) {
        final boolean isLogFine = LOGGER.isLoggable(Level.FINEST);
        final NIOConnection nioConnection = (NIOConnection) context.getConnection();
        if (!nioConnection.isOpen()) {
            return AsyncResult.COMPLETE;
        }

        if (!NIOConnection.heldWritesStateUpdater.compareAndSet(nioConnection, NIOConnection.NONE_HELD, NIOConnection.WRITING)) {
            // the queue holds writes back for the thread that corked the connection; it writes them itself, and asks for
            // OP_WRITE if anything is left: don't enable it again from here
            context.setManualIOEventControl();
            return AsyncResult.COMPLETE;
        }

        final TaskQueue<AsyncWriteQueueRecord> writeTaskQueue = nioConnection.getAsyncWriteQueue();

        int bytesReleased = 0;

        boolean done = true;

        AsyncWriteQueueRecord queueRecord = null;
        try {
            // Keep record handling in sync with the drain loop in flushHeldWrites().
            while ((queueRecord = aggregate(writeTaskQueue)) != null) {
                if (isLogFine) {
                    doFineLog("AsyncQueueWriter.processAsync beforeWrite " + "connection={0} record={1}", nioConnection, queueRecord);
                }

                final RecordWriteResult writeResult = write0(nioConnection, queueRecord);
                final int bytesToRelease = (int) writeResult.bytesToReleaseAfterLastWrite();

                done = queueRecord.isFinished();

                bytesReleased += bytesToRelease;

                if (isLogFine) {
                    doFineLog("AsyncQueueWriter.processAsync written " + "connection={0}, written={1}, done={2}, " + "bytesToRelease={3}, bytesReleased={4}",
                            nioConnection, writeResult.lastWrittenBytes(), done, bytesToRelease, bytesReleased);
                }

                if (done) {
                    finishQueueRecord(nioConnection, queueRecord);
                } else { // if there is still some data in current message
                    queueRecord.notifyIncomplete();
                    writeTaskQueue.setCurrentElement(queueRecord);
                    if (isLogFine) {
                        doFineLog("AsyncQueueWriter.processAsync onReadyToWrite " + "connection={0} peekRecord={1}", nioConnection, queueRecord);
                    }

                    // If connection is closed - this will fail,
                    // and onWriteFailure called properly
                    break;
                }
            }

            nioConnection.heldWritesState = NIOConnection.NONE_HELD;

            boolean isComplete = false;

            // Notify completed records' handlers (if any)
            if (bytesReleased > 0) {
                // Is here a chance that queue becomes empty?
                // If yes - we need to switch to manual io event processing
                // mode to *disable WRITE interest for SameThreadStrategy*,
                // so we don't have either neverending WRITE events processing
                // or stuck, when other thread tried to add data to the queue.
                if (done && !context.isManualIOEventControl() && writeTaskQueue.spaceInBytes() - bytesReleased <= 0) {
                    if (isLogFine) {
                        doFineLog("AsyncQueueWriter.processAsync setManualIOEventControl " + "connection={0}", nioConnection);
                    }

                    context.setManualIOEventControl();
                }

                isComplete = writeTaskQueue.releaseSpace(bytesReleased) == 0;
            }

            if (isLogFine) {
                doFineLog("AsyncQueueWriter.processAsync exit " + "connection={0}, done={1}, isComplete={2}, " + "bytesReleased={3}, queueSize={4}",
                        nioConnection, done, isComplete, bytesReleased, writeTaskQueue.size());
            }

            final AsyncResult result = !done ? AsyncResult.INCOMPLETE : !isComplete ? AsyncResult.EXPECTING_MORE : AsyncResult.COMPLETE;

            if (bytesReleased > 0) {
                // Finish the context processing (enable OP_WRITE if needed),
                // so following notification calls will not block the async write
                // queue write process
                context.complete(result.toProcessorResult());

                writeTaskQueue.doNotify();

                return AsyncResult.TERMINATE;
            }

            return result;
        } catch (IOException e) {
            if (isLogFine) {
                LOGGER.log(Level.FINEST, "AsyncQueueWriter.processAsync " + "exception connection=" + nioConnection + " peekRecord=" + queueRecord, e);
            }
            nioConnection.heldWritesState = NIOConnection.NONE_HELD;
            onWriteFailure(nioConnection, queueRecord, e);
        } catch (RuntimeException | Error e) {
            nioConnection.heldWritesState = NIOConnection.NONE_HELD;
            throw e;
        }

        return AsyncResult.COMPLETE;
    }

    /**
     * Writes the records held back for the thread that corked the connection (see {@link NIOConnection#corkWrites()}),
     * and the records of any thread queued behind them, on the calling thread. What can't be written now is left to
     * {@link #processAsync(Context)}.
     */
    final void flushHeldWrites(final NIOConnection nioConnection) {
        if (!NIOConnection.heldWritesStateUpdater.compareAndSet(nioConnection, NIOConnection.HELD, NIOConnection.DRAINING)) {
            return; // nothing held, or a completion handler writes while the held records are being written
        }

        final TaskQueue<AsyncWriteQueueRecord> writeTaskQueue = nioConnection.getAsyncWriteQueue();
        // Keeps the queue from becoming empty while it's drained here, so no other thread writes directly meanwhile and
        // the written bytes can be released record by record (completion handlers asking canWrite() see what's left,
        // plus this one byte). Records written by completion handlers are queued behind.
        writeTaskQueue.reserveSpace(1);
        boolean failed = false;
        AsyncWriteQueueRecord queueRecord = null;
        try {
            // Keep record handling in sync with the drain loop in processAsync().
            while ((queueRecord = aggregate(writeTaskQueue)) != null) {
                final RecordWriteResult writeResult;
                try {
                    writeResult = write0(nioConnection, queueRecord);
                } catch (RuntimeException | Error e) {
                    // the completion handlers of aggregated records run in write0(); the connection is closed, see below
                    LOGGER.log(Level.WARNING, "Writing the held records failed", e);
                    failed = true;
                    failHeldRecords(nioConnection, queueRecord, e);
                    break;
                }
                writeTaskQueue.releaseSpace((int) writeResult.bytesToReleaseAfterLastWrite());

                if (!queueRecord.isFinished()) {
                    try {
                        queueRecord.notifyIncomplete();
                    } catch (RuntimeException | Error e) {
                        LOGGER.log(Level.WARNING, "Completion handler of a write failed", e);
                        failed = true;
                        // the current element, so that the close fails it
                        writeTaskQueue.setCurrentElement(queueRecord);
                        nioConnection.terminateSilently();
                        break;
                    }
                    writeTaskQueue.setCurrentElement(queueRecord);
                    break;
                }

                try {
                    finishQueueRecord(nioConnection, queueRecord);
                } catch (RuntimeException | Error e) {
                    // Don't fail the caller (e.g. a write, canWrite(), the end of a READ run) for a completion handler.
                    // As when it runs in a filter chain, the connection is closed: its state may be broken.
                    LOGGER.log(Level.WARNING, "Completion handler of a write failed", e);
                    failed = true;
                    nioConnection.terminateSilently();
                    break;
                }
            }
        } catch (IOException e) {
            failed = true;
            // not gracefully: the close would be queued behind records nobody writes any more
            failHeldRecords(nioConnection, queueRecord, e);
        } finally {
            nioConnection.heldWritesState = NIOConnection.NONE_HELD;
            // an incomplete record, or records queued meanwhile, are written as usual, unless the drain failed: then the close fails them
            if (writeTaskQueue.releaseSpace(1) > 0 && !failed) {
                try {
                    onReadyToWrite(nioConnection);
                } catch (IOException | RuntimeException e) {
                    LOGGER.log(Level.FINE, "Could not register for OP_WRITE", e);
                    nioConnection.terminateSilently();
                }
            }
            writeTaskQueue.doNotify();
        }
    }

    /**
     * Fails the record and terminates the connection, without failing the caller for a completion handler.
     */
    private static void failHeldRecords(final NIOConnection nioConnection, final AsyncWriteQueueRecord queueRecord, final Throwable cause) {
        try {
            onWriteFailure(nioConnection, queueRecord, false, cause);
        } catch (RuntimeException | Error e) {
            LOGGER.log(Level.WARNING, "Completion handler of a write failed", e);
        }
    }

    private static void finishQueueRecord(final NIOConnection nioConnection, final AsyncWriteQueueRecord queueRecord) {
        final boolean isLogFine = LOGGER.isLoggable(Level.FINEST);

        if (isLogFine) {
            doFineLog("AsyncQueueWriter.processAsync finished " + "connection={0} record={1}", nioConnection, queueRecord);
        }

        if (queueRecord != null) {
            queueRecord.notifyCompleteAndRecycle();
        }

        if (isLogFine) {
            doFineLog("AsyncQueueWriter.processAsync finishQueueRecord " + "connection={0} queueRecord={1}", nioConnection, queueRecord);
        }
    }

    private static WritableMessage cloneRecordIfNeeded(final Connection connection, final MessageCloner<WritableMessage> cloner,
            final WritableMessage message) {

        if (LOGGER.isLoggable(Level.FINEST)) {
            LOGGER.log(Level.FINEST, "AsyncQueueWriter.write clone. connection={0} cloner={1} size={2}",
                    new Object[] { connection, cloner, message.remaining() });
        }

        return cloner == null ? message : cloner.clone(connection, message);
    }

    protected AsyncWriteQueueRecord createRecord(final Connection connection, final WritableMessage message,
            final CompletionHandler<WriteResult<WritableMessage, SocketAddress>> completionHandler, final SocketAddress dstAddress,
            final PushBackHandler pushBackHandler, final boolean isUncountable) {
        return AsyncWriteQueueRecord.create(connection, message, completionHandler, dstAddress, pushBackHandler, isUncountable);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public final boolean isReady(final Connection connection) {
        final TaskQueue connectionQueue = ((NIOConnection) connection).getAsyncWriteQueue();

        return connectionQueue != null && !connectionQueue.isEmpty();
    }

    private static void doFineLog(final String msg, final Object... params) {
        LOGGER.log(Level.FINEST, msg, params);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void onClose(final Connection connection) {
        final NIOConnection nioConnection = (NIOConnection) connection;
        final TaskQueue<AsyncWriteQueueRecord> writeQueue = nioConnection.getAsyncWriteQueue();
        writeQueue.onClose(nioConnection.getCloseReason().getCause());
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public final void close() {
    }

    protected static void onWriteFailure(final Connection connection, final AsyncWriteQueueRecord failedRecord, final Throwable e) {
        onWriteFailure(connection, failedRecord, true, e);
    }

    protected static void onWriteFailure(final Connection connection, final AsyncWriteQueueRecord failedRecord,
                                         final boolean graceful, final Throwable e) {
        try {
            failedRecord.notifyFailure(e);
        } finally {
            if (graceful) {
                connection.closeSilently();
            } else {
                connection.terminateSilently();
            }
        }
    }

    protected abstract RecordWriteResult write0(NIOConnection connection, AsyncWriteQueueRecord queueRecord) throws IOException;

    /**
     * Returns the number of bytes of the connection's write queue to release after {@code written} bytes of the record
     * have been written. An uncountable record (e.g. a {@link org.glassfish.grizzly.FileChunk}) reserved
     * {@link AsyncWriteQueueRecord#UNCOUNTABLE_RECORD_SPACE_VALUE} bytes whatever its size, so it releases them once it's
     * finished and nothing before.
     */
    protected static long bytesToReleaseAfterWrite(final AsyncWriteQueueRecord queueRecord, final long written) {
        if (queueRecord.isUncountable()) {
            return queueRecord.isFinished() ? AsyncWriteQueueRecord.UNCOUNTABLE_RECORD_SPACE_VALUE : 0;
        }

        return written;
    }

    protected abstract void onReadyToWrite(NIOConnection connection) throws IOException;

    /**
     * Aggregates records in a queue to be written as one chunk.
     */
    protected AsyncWriteQueueRecord aggregate(final TaskQueue<AsyncWriteQueueRecord> connectionQueue) {
        return connectionQueue.poll();
    }
}
