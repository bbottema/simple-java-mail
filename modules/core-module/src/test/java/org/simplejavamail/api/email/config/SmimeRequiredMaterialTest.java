package org.simplejavamail.api.email.config;

import org.junit.jupiter.api.Test;
import org.simplejavamail.api.mailer.config.Pkcs12Config;

import java.security.cert.X509Certificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class SmimeRequiredMaterialTest {
    @Test
    void signingMaterialChoicesRemainAtomicAndDetachCompletedValues() {
        final SmimeSigningConfig.SmimeSigningConfigBuilder builder = SmimeSigningConfig.builder()
                .signatureAlgorithm("SHA384withRSA");
        assertThatThrownBy(() -> builder.pkcs12Config((Pkcs12Config) null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("pkcs12Config is required");
        assertThat(builder.getPkcs12Config()).isNull();
        assertThat(builder.getSignatureAlgorithm()).isEqualTo("SHA384withRSA");

        final Pkcs12Config original = store((byte) 1);
        final SmimeSigningConfig completed = builder.pkcs12Config(original).build();
        assertThatThrownBy(() -> builder.pkcs12Config((Pkcs12Config) null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("pkcs12Config is required");
        assertThat(builder.getPkcs12Config()).isSameAs(original);
        assertThat(builder.getSignatureAlgorithm()).isEqualTo("SHA384withRSA");
        assertThat(builder.build().getPkcs12Config()).isSameAs(original);
        assertThat(completed.getPkcs12Config()).isSameAs(original);
        assertThat(completed.getSignatureAlgorithm()).isEqualTo("SHA384withRSA");

        final Pkcs12Config replacement = store((byte) 2);
        assertThat(builder.pkcs12Config(replacement)).isSameAs(builder);
        assertThat(builder.getPkcs12Config()).isSameAs(replacement);
        assertThat(builder.getSignatureAlgorithm()).isEqualTo("SHA384withRSA");
        assertThat(builder.build().getPkcs12Config()).isSameAs(replacement);
        assertThat(completed.getPkcs12Config()).isSameAs(original);
    }

    @Test
    void encryptionMaterialChoicesRemainAtomicAndDetachCompletedValues() {
        final SmimeEncryptionConfig.SmimeEncryptionConfigBuilder builder = SmimeEncryptionConfig.builder()
                .keyEncapsulationAlgorithm("RSA_OAEP_SHA256").cipherAlgorithm("AES256_CBC");
        assertThatThrownBy(() -> builder.x509Certificate((X509Certificate) null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("x509Certificate is required");
        assertThat(builder.getX509Certificate()).isNull();
        assertThat(builder.getKeyEncapsulationAlgorithm()).isEqualTo("RSA_OAEP_SHA256");
        assertThat(builder.getCipherAlgorithm()).isEqualTo("AES256_CBC");

        final X509Certificate original = mock(X509Certificate.class);
        final SmimeEncryptionConfig completed = builder.x509Certificate(original).build();
        assertThatThrownBy(() -> builder.x509Certificate((X509Certificate) null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("x509Certificate is required");
        assertThat(builder.getX509Certificate()).isSameAs(original);
        assertThat(builder.getKeyEncapsulationAlgorithm()).isEqualTo("RSA_OAEP_SHA256");
        assertThat(builder.getCipherAlgorithm()).isEqualTo("AES256_CBC");
        assertThat(builder.build().getX509Certificate()).isSameAs(original);
        assertThat(completed.getX509Certificate()).isSameAs(original);
        verifyNoInteractions(original);

        final X509Certificate replacement = mock(X509Certificate.class);
        assertThat(builder.x509Certificate(replacement)).isSameAs(builder);
        assertThat(builder.getX509Certificate()).isSameAs(replacement);
        assertThat(builder.getKeyEncapsulationAlgorithm()).isEqualTo("RSA_OAEP_SHA256");
        assertThat(builder.getCipherAlgorithm()).isEqualTo("AES256_CBC");
        assertThat(builder.build().getX509Certificate()).isSameAs(replacement);
        assertThat(completed.getX509Certificate()).isSameAs(original);
        verifyNoInteractions(original, replacement);
    }

    @Test
    void optionalAlgorithmNullsStillLeaveSelectionToTheModule() {
        final Pkcs12Config material = store((byte) 1);
        final X509Certificate certificate = mock(X509Certificate.class);
        final SmimeSigningConfig signing = SmimeSigningConfig.builder().pkcs12Config(material)
                .signatureAlgorithm("SHA384withRSA").signatureAlgorithm(null).build();
        final SmimeEncryptionConfig encryption = SmimeEncryptionConfig.builder().x509Certificate(certificate)
                .keyEncapsulationAlgorithm("RSA_OAEP_SHA256").cipherAlgorithm("AES256_CBC")
                .keyEncapsulationAlgorithm(null).cipherAlgorithm(null).build();

        assertThat(signing.getPkcs12Config()).isSameAs(material);
        assertThat(signing.getSignatureAlgorithm()).isNull();
        assertThat(encryption.getX509Certificate()).isSameAs(certificate);
        assertThat(encryption.getKeyEncapsulationAlgorithm()).isNull();
        assertThat(encryption.getCipherAlgorithm()).isNull();
        verifyNoInteractions(certificate);
    }

    @Test
    void incompleteBuildersContinueRejectingMissingMaterialAtConstruction() {
        assertThatThrownBy(() -> SmimeSigningConfig.builder().build()).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> SmimeEncryptionConfig.builder().build()).isInstanceOf(NullPointerException.class);
    }

    private static Pkcs12Config store(final byte marker) {
        // A synthetic, unparsed store proves that configuration still performs no S/MIME cryptography.
        return Pkcs12Config.builder().pkcs12Store(new byte[] {marker}).storePassword("store")
                .keyAlias("mail").keyPassword("key").build();
    }
}
