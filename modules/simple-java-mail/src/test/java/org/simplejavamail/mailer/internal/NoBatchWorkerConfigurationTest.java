package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.moduleloader.ModuleLoader;

import java.util.Map;
import java.time.Duration;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

class NoBatchWorkerConfigurationTest {
    @Test
    void noBatchWorkerFallbackIsIndependentOfKeepAliveChoices() throws Exception {
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, Mockito.CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            final SimpleJavaMail unconfigured = factory(Map.of());
            try (Mailer mailer = unconfigured.mailerBuilder().withSMTPServer("localhost", 25).buildMailer();
                 Mailer fromProperties = factory(Map.of("simplejavamail.defaults.poolsize.keepalivetime", "7"))
                    .mailerBuilder().withSMTPServer("localhost", 25).buildMailer();
                 Mailer explicit = unconfigured.mailerBuilder().withSMTPServer("localhost", 25)
                         .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withKeepAliveTime(Duration.ofMillis(11)).build()).buildMailer()) {
                assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getWorkerLimit()).isOne();
                try (var reserved = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                    assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isOne();
                    assertThatThrownBy(mailer.capacity()::hasPoolCapacity).isInstanceOf(IllegalStateException.class);
                }
                final ThreadPoolExecutor inheritedExecutor = (ThreadPoolExecutor) fromProperties.getOperationalConfig().getExecutorService();
                final ThreadPoolExecutor explicitExecutor = (ThreadPoolExecutor) explicit.getOperationalConfig().getExecutorService();
                assertThat(inheritedExecutor.getMaximumPoolSize()).isOne();
                assertThat(inheritedExecutor.getKeepAliveTime(TimeUnit.MILLISECONDS)).isEqualTo(7);
                assertThat(inheritedExecutor.allowsCoreThreadTimeOut()).isTrue();
                assertThat(explicitExecutor.getMaximumPoolSize()).isOne();
                assertThat(explicitExecutor.getKeepAliveTime(TimeUnit.MILLISECONDS)).isEqualTo(11);
            }
        }
    }

    @Test
    void explicitWorkerCountIsHonoredWithoutPooling() throws Exception {
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, Mockito.CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            try (Mailer mailer = factory(Map.of()).mailerBuilder().withSMTPServer("localhost", 25)
                    .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(3).withQueueCapacity(0).build()).buildMailer()) {
                final ThreadPoolExecutor executor = (ThreadPoolExecutor) mailer.getOperationalConfig().getExecutorService();
                assertThat(executor.getMaximumPoolSize()).isEqualTo(3);
                assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getWorkerLimit()).isEqualTo(3);
                final var pooled = mailer.capacity().listener().onAdmissionGrantedWhenPoolHasRoom(grant -> PullResult.WAIT_FOR_WORK);
                assertThatThrownBy(pooled::register).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("batch module");
            }
        }
    }

    @Test
    void capturedWorkerCountIsHonoredWithoutPooling() throws Exception {
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, Mockito.CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            try (Mailer mailer = factory(Map.of("simplejavamail.defaults.poolsize", "2")).mailerBuilder()
                    .withSMTPServer("localhost", 25).buildMailer()) {
                assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getWorkerLimit()).isEqualTo(2);
            }
        }
    }

    private static SimpleJavaMail factory(final Map<String, String> properties) {
        return SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(properties).load());
    }
}
