package org.simplejavamail.api.email.config;

import org.junit.jupiter.api.Test;
import org.simplejavamail.api.email.EmailStartingBuilder;

import static org.assertj.core.api.Assertions.assertThat;

class OpenPgpConfigCompanionTest {

    @Test
    void signingHashResetUsesTheCentralDefaultWithoutChangingTheKey() {
        assertThat(EmailStartingBuilder.DEFAULT_OPENPGP_SIGNING_HASH_ALGORITHM).isEqualTo(OpenPgpSigningConfig.HashAlgorithm.SHA256);
        final OpenPgpSigningConfig.OpenPgpSigningConfigBuilder builder = OpenPgpSigningConfig.builder().secretKeyRing(new byte[]{1})
                .signingKeyId(42).hashAlgorithm(OpenPgpSigningConfig.HashAlgorithm.SHA512);
        final OpenPgpSigningConfig original = builder.build();

        assertThat(builder.resetHashAlgorithm()).isSameAs(builder);
        final OpenPgpSigningConfig reset = builder.resetHashAlgorithm().build();

        assertThat(reset.getHashAlgorithm()).isEqualTo(EmailStartingBuilder.DEFAULT_OPENPGP_SIGNING_HASH_ALGORITHM);
        assertThat(reset.getSigningKeyId()).isEqualTo(42L);
        assertThat(original.getHashAlgorithm()).isEqualTo(OpenPgpSigningConfig.HashAlgorithm.SHA512);
        assertThat(OpenPgpSigningConfig.builder().secretKeyRing(new byte[]{1}).build().getHashAlgorithm()).isEqualTo(reset.getHashAlgorithm());
    }
}
