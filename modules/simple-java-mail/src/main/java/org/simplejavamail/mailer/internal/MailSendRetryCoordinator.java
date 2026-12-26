package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.MailFailureKind;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/** Bounded retry admission. Timers only signal; one lazily started dispatcher hands existing operations back to their configured executor. */
final class MailSendRetryCoordinator implements AutoCloseable {

	private enum State { RESERVED, READY, DISPATCHED, WITHDRAWN, RELEASED }

	private final int capacity;
	private final ScheduledThreadPoolExecutor timers;
	private final ThreadFactory dispatcherThreads;
	private int permitsInUse;
	private final ArrayDeque<Ticket> ready = new ArrayDeque<>();
	private Thread dispatcher;
	@Nullable private CompletableFuture<Void> startup;
	private boolean closed;

	MailSendRetryCoordinator(final int capacity,
			final ScheduledThreadPoolExecutor timers, final ThreadFactory dispatcherThreads) {
		this.capacity = capacity;
		this.timers = timers;
		this.dispatcherThreads = dispatcherThreads;
	}

	Ticket reserve(final MailSendOperation<?> operation, final Duration delay) {
		final Ticket ticket = new Ticket(operation, delay);
		final CompletableFuture<Void> readyToDispatch;
		final boolean start;
		synchronized (this) {
			if (closed || permitsInUse >= capacity) {
				throw new MailerException(MailFailureKind.CAPACITY,
						"The Mailer's automatic-retry waiting capacity is full, so this email was not submitted again. "
						+ "Reduce concurrent sends or increase withWaitingCapacity(...) on the initiating Mailer's retry policy; "
						+ "the last SMTP refusal is retained.", null);
			}
			permitsInUse++;
			start = startup == null;
			if (start) {
				startup = new CompletableFuture<>();
			}
			readyToDispatch = startup;
		}
		try {
			if (start) {
				final Thread worker = dispatcherThreads.newThread(this::dispatch);
				worker.start();
				synchronized (this) {
					dispatcher = worker;
				}
				readyToDispatch.complete(null);
			} else {
				readyToDispatch.join();
			}
			return ticket;
		} catch (RuntimeException | Error unavailableThread) {
			ticket.close();
			if (start) {
				synchronized (this) {
					startup = null;
				}
				readyToDispatch.completeExceptionally(unavailableThread);
			}
			throw unavailableThread;
		}
	}

	private void dispatch() {
		Ticket ticket;
		while ((ticket = awaitReadyTicket()) != null) {
			ticket.operation.resume(ticket);
		}
	}

	@Nullable
	private synchronized Ticket awaitReadyTicket() {
		while (ready.isEmpty() && !closed) {
			try {
				wait();
			} catch (InterruptedException interrupted) {
				if (closed) { return null; }
				// An unrelated interruption does not discard live retry tickets.
			}
		}
		if (closed) {
			return null;
		}
		final Ticket ticket = ready.removeFirst();
		ticket.state = State.DISPATCHED;
		return ticket;
	}

	@Override
	public void close() {
		final Thread worker;
		synchronized (this) {
			closed = true;
			notifyAll();
			worker = dispatcher;
		}
		if (worker != null && worker != Thread.currentThread()) { worker.interrupt(); }
	}

	/** Owns one pending slot through delay, dispatcher admission and executor queueing, until actual execution or retirement. */
	final class Ticket implements AutoCloseable {
		private final MailSendOperation<?> operation;
		private final long parkedAt = System.nanoTime();
		private final long delayNanos;
		@Nullable private ScheduledFuture<?> alarm;
		private State state = State.RESERVED;

		private Ticket(final MailSendOperation<?> operation, final Duration delay) {
			this.operation = operation;
			this.delayNanos = delay.toNanos();
		}

		/** Waiting starts when the send parks. It can compete for admission only after its previous turn returns. */
		void activate() {
			operation.withinParticipants(this::arm);
		}

		private void arm() {
			synchronized (MailSendRetryCoordinator.this) {
				if (state != State.RESERVED) { return; }
			}
			try {
				final long remaining = delayNanos - (System.nanoTime() - parkedAt);
				final ScheduledFuture<?> scheduled = timers.schedule(this::signalReady, Math.max(0, remaining), TimeUnit.NANOSECONDS);
				synchronized (MailSendRetryCoordinator.this) {
					if (state == State.RESERVED) {
						alarm = scheduled;
						return;
					}
				}
				scheduled.cancel(false);
			} catch (RuntimeException | Error unavailableTimer) {
				final MailerException explanation = new MailerException(MailFailureKind.CAPACITY,
						"Couldn't schedule this email's retry timer. No further submission was started.", null);
				explanation.addSuppressed(unavailableTimer);
				operation.retryTimerRejected(this, explanation);
			}
		}

		private void signalReady() {
			synchronized (MailSendRetryCoordinator.this) {
				if (state == State.RESERVED) {
					state = State.READY;
					ready.addLast(this);
					MailSendRetryCoordinator.this.notifyAll();
				}
			}
		}

		/** Withdraw immediately, but keep the permit until the completion worker picks up the report. */
		void withdraw() {
			retire(State.WITHDRAWN);
		}

		@Override
		public void close() {
			retire(State.RELEASED);
		}

		private void retire(final State ending) {
			final ScheduledFuture<?> cancel;
			synchronized (MailSendRetryCoordinator.this) {
				if (state == State.RELEASED || state == ending) {
					return;
				}
				if (state == State.READY) {
					ready.remove(this);
				}
				if (ending == State.RELEASED) {
					permitsInUse--;
				}
				state = ending;
				cancel = alarm;
				alarm = null;
			}
			// The timer may already be running. Its reply must see the finished decision.
			if (cancel != null) {
				cancel.cancel(false);
			}
		}
	}
}
