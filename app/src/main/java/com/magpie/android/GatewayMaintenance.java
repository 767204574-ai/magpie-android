package com.magpie.android;

import android.content.Context;
import android.os.Looper;

import java.io.IOException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One in-process write-owner for usage/backup/maintenance operations.
 *
 * <p>It also blocks gateway boot while a caller is changing files. Only background threads may
 * acquire it. Closing a write lease restores the gateway only if this lease stopped it.
 */
final class GatewayMaintenance implements AutoCloseable {
    private static final ReentrantLock SERIAL = new ReentrantLock(true);
    private static volatile boolean stoppingWrites;

    private final Context ctx;
    private final boolean stopWrites;
    private final boolean restoreRunning;
    private boolean closed;

    private GatewayMaintenance(Context ctx, boolean stopWrites, boolean restoreRunning) {
        this.ctx = ctx;
        this.stopWrites = stopWrites;
        this.restoreRunning = restoreRunning;
    }

    static boolean isStoppingWrites() {
        return stoppingWrites;
    }

    /**
     * Acquire exclusive modification ownership. stopWrites=true stops and verifies that the
     * gateway is really down before returning; on failure the original state is restored.
     */
    static GatewayMaintenance open(Context context, boolean stopWrites) throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IOException("Maintenance needs a background thread");
        }
        try {
            SERIAL.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for maintenance", e);
        }
        boolean oldStopping = stoppingWrites;
        boolean wasRunning = false;
        try {
            if (stopWrites) {
                stoppingWrites = true;
                GatewayService.suspendForMaintenance(context);
                wasRunning = GatewayService.wasActiveForMaintenance();
                GatewayService.stopForMaintenance(context);
                if (!GatewayService.awaitStoppedForMaintenance(context, 12_000L)) {
                    throw new IOException("Gateway did not stop; no files were changed");
                }
            }
            return new GatewayMaintenance(context.getApplicationContext(), stopWrites, wasRunning);
        } catch (IOException e) {
            if (stopWrites) stoppingWrites = oldStopping;
            if (wasRunning) GatewayService.restoreAfterMaintenance(context);
            SERIAL.unlock();
            throw e;
        } catch (RuntimeException e) {
            if (stopWrites) stoppingWrites = oldStopping;
            if (wasRunning) GatewayService.restoreAfterMaintenance(context);
            SERIAL.unlock();
            throw new IOException("Could not acquire maintenance", e);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            if (stopWrites) stoppingWrites = false;
            if (stopWrites && restoreRunning) GatewayService.restoreAfterMaintenance(ctx);
        } finally {
            SERIAL.unlock();
        }
    }
}
