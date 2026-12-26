package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.modules.BatchModule;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Hold the real pool's eligibility check or binding, without supplying a candidate or changing a predicate answer. */
final class RouteSelectionProbe {
    private final CountDownLatch inspected = new CountDownLatch(1);
    private final CountDownLatch permitSelection = new CountDownLatch(1);
    private final CountDownLatch selected = new CountDownLatch(1);
    private final CountDownLatch permitPreparation = new CountDownLatch(1);
    private final CountDownLatch waiting = new CountDownLatch(1);
    private final AtomicBoolean first = new AtomicBoolean(true);
    private volatile PoolConnectionObserver pauseAt;
    private volatile SelectedPoolTransport chosen;
    private volatile boolean excluded;

    Mailer build(final Supplier<Mailer> build) {
        final BatchModule pool = ModuleLoader.loadBatchModule();
        final BatchModule probe = mock(BatchModule.class, delegatesTo(pool));
        doAnswer(call -> {
            final Predicate<PoolConnectionObserver> eligible = call.getArgument(2);
            final Runnable onWait = call.getArgument(3);
            final var selection = pool.selectTransportCandidates(call.getArgument(0), call.getArgument(1),
                    member -> check(member, eligible), () -> {
                        onWait.run();
                        waiting.countDown();
                    }, call.getArgument(4));
            if (first.getAndSet(false)) {
                chosen = selection.chosen;
                selected.countDown();
                await(permitPreparation, "allow the selected Mailer to begin preparation");
            }
            return selection;
        }).when(probe).selectTransportCandidates(any(), any(), any(), any(), anyLong());
        try (var loader = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            loader.when(ModuleLoader::loadBatchModule).thenReturn(probe);
            return build.get();
        }
    }

    private boolean check(final PoolConnectionObserver member, final Predicate<PoolConnectionObserver> eligible) {
        final boolean allowed = eligible.test(member);
        if (member == pauseAt) {
            excluded = !allowed;
            inspected.countDown();
            await(permitSelection, "allow the pool to finish choosing");
        }
        return allowed;
    }

    void pauseAfterChecking(final Mailer member) {
        pauseAt = ((MailerImpl) member).connectionObserver();
    }

    boolean wasExcluded() {
        await(inspected, "eligibility for the retiring member");
        return excluded;
    }

    SelectedPoolTransport bound() {
        permitSelection.countDown();
        await(selected, "pool selection");
        return chosen;
    }

    void awaitCapacityWait() {
        await(waiting, "pool capacity wait");
    }

    void release() {
        permitSelection.countDown();
        permitPreparation.countDown();
    }
}
