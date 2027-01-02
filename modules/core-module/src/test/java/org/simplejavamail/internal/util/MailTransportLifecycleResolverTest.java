package org.simplejavamail.internal.util;

import jakarta.mail.MessagingException;
import jakarta.mail.NoSuchProviderException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.simplejavamail.MailException;
import org.simplejavamail.api.internal.authenticatedsockssupport.common.AuthenticatedSocksSocketProvider;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.spi.MailTransportLifecycleAdapter;
import org.simplejavamail.internal.util.concurrent.MailSendControl;

import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MailTransportLifecycleResolverTest {

    @Test
    void conflictingProviderAdaptersIdentifyBothImplementations() throws Exception {
        final Session session = mock(Session.class);
        final Provider provider = new Provider(Provider.Type.TRANSPORT, "smtp", "example.SmtpTransport", "test", null);
        final MailTransportLifecycleAdapter first = mock(FirstAdapter.class);
        final MailTransportLifecycleAdapter second = mock(SecondAdapter.class);
        when(session.getProvider("smtp")).thenReturn(provider);
        when(first.supportsProvider(provider)).thenReturn(true);
        when(second.supportsProvider(provider)).thenReturn(true);

        final Throwable failure = catchThrowable(() -> {
            try (MockedStatic<MailProviderDiscovery> ignored = useAdapters(first, second)) {
                MailTransportLifecycleResolver.configureOwnedSession(session);
            }
        });
        assertThat(failure).isInstanceOf(org.simplejavamail.MailException.class)
                .hasMessageContaining(provider.getClassName())
                .hasMessageContaining(first.getClass().getName())
                .hasMessageContaining(second.getClass().getName())
                .hasMessageContaining("Keep only one matching adapter in your dependencies or service registrations");
        verify(first, never()).configureOwnedSession(any(), anyString());
        verify(second, never()).configureOwnedSession(any(), anyString());
    }

    @Test
    void conflictingAbortAdaptersIdentifyBothImplementationsWithoutAborting() {
        final Transport transport = mock(Transport.class);
        final MailTransportLifecycleAdapter first = mock(FirstAdapter.class);
        final MailTransportLifecycleAdapter second = mock(SecondAdapter.class);
        final Runnable firstAbort = mock(Runnable.class);
        final Runnable secondAbort = mock(Runnable.class);
        when(first.createAbortAction(transport)).thenReturn(Optional.of(firstAbort));
        when(second.createAbortAction(transport)).thenReturn(Optional.of(secondAbort));

        final Throwable failure = catchThrowable(() -> {
            try (MockedStatic<MailProviderDiscovery> ignored = useAdapters(first, second)) {
                MailTransportLifecycleResolver.findAbortAction(transport);
            }
        });
        assertThat(failure).isInstanceOf(org.simplejavamail.MailException.class)
                .hasMessageContaining(transport.getClass().getName())
                .hasMessageContaining(first.getClass().getName())
                .hasMessageContaining(second.getClass().getName())
                .hasMessageContaining("Keep only one matching adapter");
        verifyNoInteractions(firstAbort, secondAbort);
    }

    @Test
    void oneMatchingAdapterStillReturnsItsExactAbortAction() {
        final Transport transport = mock(Transport.class);
        final MailTransportLifecycleAdapter unsupported = mock(FirstAdapter.class);
        final MailTransportLifecycleAdapter supported = mock(SecondAdapter.class);
        final Runnable abort = mock(Runnable.class);
        when(unsupported.createAbortAction(transport)).thenReturn(Optional.empty());
        when(supported.createAbortAction(transport)).thenReturn(Optional.of(abort));

        final Optional<Runnable> selected;
        try (MockedStatic<MailProviderDiscovery> ignored = useAdapters(unsupported, supported)) {
            selected = MailTransportLifecycleResolver.findAbortAction(transport);
        }
        assertThat(selected).containsSame(abort);
        verifyNoInteractions(abort);
    }

    @Test
    void unsupportedTimeoutMessagesAgreeAndPresentResetAsTheFallback() throws Exception {
        final Session session = mock(Session.class);
        final Transport transport = mock(Transport.class);
        final ScheduledExecutorService watcher = Executors.newSingleThreadScheduledExecutor();
        when(session.getTransport()).thenReturn(transport);
        try (MailSendControl control = new MailSendControl(Duration.ofMinutes(1), watcher)) {
            final Throwable validationFailure = catchThrowable(() -> {
                try (MockedStatic<MailProviderDiscovery> ignored = useAdapters()) {
                    MailTransportLifecycleResolver.requireAbortSupport(session);
                }
            });
            final Throwable registrationFailure = catchThrowable(() -> {
                try (MockedStatic<MailProviderDiscovery> ignored = useAdapters()) {
                    MailTransportLifecycleResolver.registerAbort(transport, control);
                }
            });

            assertThat(validationFailure).isInstanceOf(org.simplejavamail.MailException.class)
                    .hasMessageStartingWith("Don't configure a total send timeout with transport '")
                    .hasMessageContaining(transport.getClass().getName())
                    .hasMessageContaining("Simple Java Mail can't stop its network calls")
                    .hasMessageContaining("Remove the total timeout from your builder or configuration")
                    .hasMessageContaining("If you can't change the configuration that sets it, call resetMailSendTimeout()");
            assertThat(registrationFailure).isInstanceOf(org.simplejavamail.MailException.class).hasMessage(validationFailure.getMessage());
        } finally {
            watcher.shutdownNow();
        }
    }

    @Test
    void transportLookupFailureRetainsItsCauseAndPointsToProviderConfiguration() throws Exception {
        final Session session = mock(Session.class);
        final NoSuchProviderException failure = new NoSuchProviderException("missing provider");
        when(session.getTransport()).thenThrow(failure);

        assertThatThrownBy(() -> MailTransportLifecycleResolver.requireAbortSupport(session))
                .isInstanceOf(org.simplejavamail.MailException.class).hasCause(failure)
                .hasMessageContaining("Couldn't create or close the Session's transport")
                .hasMessageContaining("Jakarta Mail provider dependency")
                .hasMessageContaining("mail.transport.protocol");
    }

    @Test
    void inspectionCleanupFailureIsNotMisreportedAsTransportCreationFailure() throws Exception {
        final Session session = mock(Session.class);
        final Transport transport = mock(Transport.class);
        final MailTransportLifecycleAdapter adapter = mock(FirstAdapter.class);
        final MessagingException failure = new MessagingException("close failed");
        when(session.getTransport()).thenReturn(transport);
        when(adapter.createAbortAction(transport)).thenReturn(Optional.of(() -> { }));
        doThrow(failure).when(transport).close();

        final Throwable reported = catchThrowable(() -> {
            try (MockedStatic<MailProviderDiscovery> ignored = useAdapters(adapter)) {
                MailTransportLifecycleResolver.requireAbortSupport(session);
            }
        });
        assertThat(reported).isInstanceOf(org.simplejavamail.MailException.class).hasCause(failure)
                .hasMessageContaining("Couldn't create or close the Session's transport");
    }

    @ParameterizedTest
    @ValueSource(strings = {"supports", "configure", "pinSelection", "pinRecheck", "pinDiscovery", "pinSupport", "pinSetup", "preflight", "socks", "setup", "deadline", "dispose"})
    void undeclaredConfigurationFailureCannotEscapeItsOwner(final String stage) throws Exception {
        final var session = mock(Session.class);
        final var transport = mock(Transport.class);
        final var provider = new Provider(Provider.Type.TRANSPORT, "smtp", "example.SmtpTransport", "test", null);
        final var adapter = mock(SocksAdapter.class);
        final var sockets = mock(AuthenticatedSocksSocketProvider.class);
        final var problem = new IOException();
        when(session.getProvider("smtp")).thenReturn(provider);
        when(session.getProperties()).thenReturn(new Properties());
        when(session.getTransport()).thenReturn(transport);
        when(adapter.supportsProvider(provider)).thenReturn(true);
        when(adapter.supportsDirectAuthenticatedSocks(provider)).thenReturn(true);
        when(adapter.createAbortAction(transport)).thenReturn(Optional.of(() -> { }));
        switch (stage) {
            case "pinRecheck":
            case "pinSelection": doAnswer(call -> { throw problem; }).when(session).getProvider("smtp"); break;
            case "pinDiscovery": break; // Simulate deployment code running during service discovery below.
            case "pinSetup": doAnswer(call -> { throw problem; }).when(adapter).configureServerPublicKeyPinning(any(), any(), any()); break;
            case "pinSupport":
            case "supports": doAnswer(call -> { throw problem; }).when(adapter).supportsProvider(provider); break;
            case "configure": doAnswer(call -> { throw problem; }).when(adapter).configureOwnedSession(session, "smtp"); break;
            case "preflight":
            case "socks": doAnswer(call -> { throw problem; }).when(adapter).supportsDirectAuthenticatedSocks(provider); break;
            case "setup": doAnswer(call -> { throw problem; }).when(adapter).configureAuthenticatedSocks(session, "smtp", sockets); break;
            case "deadline": doAnswer(call -> { throw problem; }).when(adapter).createAbortAction(transport); break;
            case "dispose": doAnswer(call -> { throw problem; }).when(transport).close(); break;
            default: throw new AssertionError(stage);
        }
        try (var services = useAdapters(adapter)) {
            if (stage.equals("pinDiscovery")) {
                services.when(() -> MailProviderDiscovery.newProviders(MailTransportLifecycleAdapter.class))
                        .thenAnswer(call -> { throw problem; });
            }
            final Throwable failure = catchThrowable(() -> {
                if (stage.equals("pinRecheck")) {
                    MailTransportLifecycleResolver.configuredProviderClass(session, "smtp");
                } else if (stage.startsWith("pin")) {
                    MailTransportLifecycleResolver.configureServerPublicKeyPinning(session, new Properties(), java.util.Set.of("pin"), new Properties(), false);
                } else if (stage.equals("deadline") || stage.equals("dispose")) {
                    MailTransportLifecycleResolver.requireAbortSupport(session);
                } else if (stage.equals("preflight")) {
                    MailTransportLifecycleResolver.supportsDirectAuthenticatedSocks(session);
                } else if (stage.equals("socks") || stage.equals("setup")) {
                    MailTransportLifecycleResolver.configureAuthenticatedSocks(session, sockets);
                } else {
                    MailTransportLifecycleResolver.configureOwnedSession(session);
                }
            });
            assertThat(failure).isInstanceOf(MailException.class).hasCause(problem);
            assertThat(((MailException) failure).getKind()).isEqualTo(MailFailureKind.CONFIGURATION);
            if (stage.equals("deadline") || stage.equals("dispose")) { verify(transport).close(); }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailedPhysicalAbortCannotBlockOtherStopActions(final boolean alreadyStopped) {
        final var adapter = mock(FirstAdapter.class);
        final var transport = mock(Transport.class);
        final var action = mock(Runnable.class);
        final var later = mock(Runnable.class);
        doAnswer(call -> { throw new Throwable(); }).when(action).run();
        when(adapter.createAbortAction(transport)).thenReturn(Optional.of(action));
        try (var ignored = useAdapters(adapter);
             var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
            if (alreadyStopped) { control.requestCancellation(); }
            try (var registration = MailTransportLifecycleResolver.registerAbort(transport, control)) {
                control.onStop(later);
                control.requestCancellation();
                assertThatThrownBy(control::checkStopped).isInstanceOf(MailSendCancelledException.class);
            }
            verify(action).run();
            verify(later).run();
            verifyNoInteractions(transport);
        }
    }

    @Test
    void aFailedSecondObserverStillDetachesTheFirstOne() {
        final var first = mock(FirstAdapter.class);
        final var second = mock(SecondAdapter.class);
        final var registration = mock(MailTransportLifecycleAdapter.ConnectionProgressRegistration.class);
        final var transport = mock(Transport.class);
        final var progress = mock(org.simplejavamail.api.mailer.spi.MailTransportProgress.class);
        when(first.observeConnectionSetup(transport, progress)).thenReturn(registration);
        doAnswer(call -> { throw new Throwable(); }).when(second).observeConnectionSetup(transport, progress);
        doAnswer(call -> { throw new IOException(); }).when(registration).close();
        assertThat(MailTransportLifecycleResolver.observeConnectionSetup(transport, progress, Arrays.asList(first, second))).isNull();
        verify(registration).close();
        verifyNoInteractions(transport);
    }

    private interface SocksAdapter extends FirstAdapter, AuthenticatedSocksSessionConfiguration { }

    private static MockedStatic<MailProviderDiscovery> useAdapters(final MailTransportLifecycleAdapter... adapters) {
        final MockedStatic<MailProviderDiscovery> services = mockStatic(MailProviderDiscovery.class);
        services.when(() -> MailProviderDiscovery.newProviders(MailTransportLifecycleAdapter.class)).thenReturn(Arrays.asList(adapters));
        return services;
    }

    private interface FirstAdapter extends MailTransportLifecycleAdapter { }

    private interface SecondAdapter extends MailTransportLifecycleAdapter { }
}
