package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.modules.BatchModule;

import java.util.function.Supplier;

import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/** Interpose at the membership read for this Mailer alone, leaving the real pool and every other caller intact. */
final class ObservedPool {
    private ObservedPool() { }

    static MailerImpl build(final Runnable inspect, final Supplier<Mailer> build) {
        final BatchModule actual = ModuleLoader.loadBatchModule();
        final BatchModule observed = mock(BatchModule.class, delegatesTo(actual));
        doAnswer(call -> {
            inspect.run();
            return actual.poolMembers(call.getArgument(0));
        }).when(observed).poolMembers(any());
        try (var loader = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            loader.when(ModuleLoader::loadBatchModule).thenReturn(observed);
            return (MailerImpl) build.get();
        }
    }
}
