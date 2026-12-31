package org.simplejavamail.mailer.internal;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Set;
import java.util.function.Predicate;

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

    /** Called under the target's lifecycle lock. Only read captured participants and volatile state. Never acquire a second lifecycle lock. */
    synchronized Wait reserve(final MailSendOperations target, final MailSendOperations.Owners callers) {
        final Wait wait = new Wait(target, callers);
        if (wouldTakeLastWorker(wait)) {
            throw new IllegalStateException("Shutdown depends on asynchronous work on the current worker's executor. "
                    + "Waiting here would leave no worker to finish it. Call closeAsync() and return from the callback "
                    + "before waiting for shutdown on an independent thread.");
        }
        if (wouldWaitForCaller(target, callers)) {
            throw new IllegalStateException("This Mailer is waiting for the current operation to finish. "
                    + "Call closeAsync() and return from the callback before waiting on an independent thread.");
        }
        waiting.add(wait);
        return wait;
    }

    // An independent synchronous caller can still finish. But if it is itself
    // waiting for queued work, every worker waiting for that caller is tied up too.
    private boolean wouldTakeLastWorker(final Wait candidate) {
        if (waiting.size() + 1 < workerLimit) {
            return false;
        }
        final Set<Wait> remaining = new HashSet<>(waiting);
        remaining.add(candidate);
        final ArrayDeque<Wait> blocked = new ArrayDeque<>();
        findBlocked(remaining, blocked, MailSendOperations::needsBorrowedWorker);
        // A callback during shutdown launch can nest another close on this same thread.
        final Set<Thread> workers = Collections.newSetFromMap(new IdentityHashMap<>());
        while (!blocked.isEmpty()) {
            final Wait next = blocked.remove();
            workers.add(next.worker);
            if (workers.size() >= workerLimit) {
                return true;
            }
            findBlocked(remaining, blocked, next.callers::contains);
        }
        return false;
    }

    private static void findBlocked(final Set<Wait> remaining, final ArrayDeque<Wait> blocked,
            final Predicate<MailSendOperations> dependsOnWorker) {
        for (Iterator<Wait> iterator = remaining.iterator(); iterator.hasNext();) {
            final Wait wait = iterator.next();
            if (dependsOnWorker.test(wait.target)) {
                blocked.add(wait);
                iterator.remove();
            }
        }
    }

    // A spare worker cannot finish an observer that has already started. Follow only
    // calls currently blocked on this executor, including nested synchronous callers.
    private boolean wouldWaitForCaller(final MailSendOperations target, final MailSendOperations.Owners callers) {
        if (waiting.isEmpty()) {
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
        private final Thread worker = Thread.currentThread();
        private final MailSendOperations target;
        private final MailSendOperations.Owners callers;

        private Wait(final MailSendOperations target, final MailSendOperations.Owners callers) {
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
