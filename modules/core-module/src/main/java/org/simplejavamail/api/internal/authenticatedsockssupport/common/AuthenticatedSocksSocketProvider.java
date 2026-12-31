package org.simplejavamail.api.internal.authenticatedsockssupport.common;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.Socket;

/**
 * Captured authenticated-proxy choices that wrap an already owned, unconnected plain physical socket without connecting it.
 * TLS sockets are layered after the returned socket completes its plaintext SOCKS exchange.
 */
@FunctionalInterface
@ApiStatus.Internal
public interface AuthenticatedSocksSocketProvider {
    /** Ordinary connections retain their existing cancellation owner. */
    default Socket wrap(Socket unconnectedSocket) throws IOException {
        return wrap(unconnectedSocket, null);
    }

    /**
     * Transfers physical disposal to the returned facade only when wrapping succeeds.
     * If wrapping fails, the caller retains the socket and must close it while preserving the original failure.
     *
     * @param unconnectedSocket a caller-owned plain transport socket; it may already be locally bound
     * @param probe borrowed for this socket's diagnostic check, absent on ordinary sends
     * @return a fresh facade that owns disposal of this exact physical socket
     * @throws IOException if the physical socket cannot be wrapped
     */
    Socket wrap(Socket unconnectedSocket, @Nullable ProbeControl probe) throws IOException;

    /** The inspection owns its stop record. Only the socket knows when a new proxy request would begin. */
    @ApiStatus.Internal
    interface ProbeControl {
        /** Remember an interruption before another callback can clear it. Pending replies and cleanup may finish. */
        boolean observe();

        /** Stop before starting a new setup action if the inspection was interrupted. */
        void requireActiveSetup();

        /** The physical socket's status lookup threw during disposal. The owner still attempts close. */
        default void reportSocketStatusFailure() { }

        /** The physical close threw. This does not establish whether the socket was released. */
        default void reportSocketCloseFailure() { }
    }
}
