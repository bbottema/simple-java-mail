package org.simplejavamail.mailer.internal;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Coordinates blocking close calls on one built-in executor. B and C may borrow A's
 * workers without knowing each other. Keep one worker able to run queued work and
 * never let a chain of waiting observers come back to one of its own callers.
 */
final class WorkerCloseWaits {
    private final int workerLimit;
    private final Set<Wait> waiting = new HashSet<>();

    WorkerCloseWaits(final int workerLimit) {
        this.workerLimit = workerLimit;
    }

    /** Called under the target's lifecycle lock. Only examine snapshots and never call back into a Mailer. */
    synchronized Wait reserve(final MailSendOperations target, final List<MailSendOperations> callers) {
        if (waiting.size() >= workerLimit - 1) {
            throw new IllegalStateException("This Mailer has asynchronous work on the current worker's executor. "
                    + "Waiting here would leave no worker to finish it. Call closeAsync() and return from the callback "
                    + "before waiting for shutdown on an independent thread.");
        }
        if (wouldWaitForCaller(target, callers)) {
            throw new IllegalStateException("This Mailer is waiting for the current operation to finish. "
                    + "Call closeAsync() and return from the callback before waiting on an independent thread.");
        }
        final Wait wait = new Wait(target, callers);
        waiting.add(wait);
        return wait;
    }

    // A spare worker cannot finish an observer that has already started. Follow only
    // calls currently blocked on this executor, including nested synchronous callers.
    private boolean wouldWaitForCaller(final MailSendOperations target, final List<MailSendOperations> callers) {
        if (waiting.isEmpty() || callers.isEmpty()) {
            return false;
        }
        final ArrayDeque<MailSendOperations> pending = new ArrayDeque<>();
        final Set<MailSendOperations> visited = new HashSet<>();
        pending.add(target);
        while (!pending.isEmpty()) {
            final MailSendOperations next = pending.remove();
            if (callers.contains(next)) {
                return true;
            }
            if (visited.add(next)) {
                for (Wait wait : waiting) {
                    if (wait.callers.contains(next)) {
                        pending.add(wait.target);
                    }
                }
            }
        }
        return false;
    }

    /** One entry per call, even when two workers join the same shutdown. */
    final class Wait implements AutoCloseable {
        private final MailSendOperations target;
        private final List<MailSendOperations> callers;

        private Wait(final MailSendOperations target, final List<MailSendOperations> callers) {
            this.target = target;
            this.callers = callers;
        }

        @Override
        public void close() {
            synchronized (WorkerCloseWaits.this) {
                waiting.remove(this);
            }
        }
    }
}
