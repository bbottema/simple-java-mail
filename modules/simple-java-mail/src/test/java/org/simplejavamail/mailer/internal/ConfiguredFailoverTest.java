package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Test;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.config.ConfigLoader;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class ConfiguredFailoverTest {

    @Test
    void propertyDefaultsAgreeWithTheJavaPolicyBuilder() {
        final Properties properties = new Properties();
        properties.setProperty("simplejavamail.failover.mailer", "secondary");
        assertThat(ConfiguredFailover.policy(ConfigLoader.builder().withProperties(properties).load()))
                .isEqualTo(FailoverPolicy.builder().build());
    }
}
