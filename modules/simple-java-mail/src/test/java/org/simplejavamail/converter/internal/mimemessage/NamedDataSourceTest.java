package org.simplejavamail.converter.internal.mimemessage;

import jakarta.activation.DataSource;
import org.junit.jupiter.api.Test;
import org.simplejavamail.internal.util.NamedDataSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NamedDataSourceTest {

    @Test
    void renamesTheSourceAndDelegatesItsContentWithoutReplacingTheStreams() throws IOException {
        final DataSource dataSource = mock(DataSource.class);
        final var input = new ByteArrayInputStream(new byte[0]);
        final var output = new ByteArrayOutputStream();
        when(dataSource.getInputStream()).thenReturn(input);
        when(dataSource.getOutputStream()).thenReturn(output);
        when(dataSource.getContentType()).thenReturn("");

        final DataSource testDataSource = new NamedDataSource("newName", dataSource);
        assertThat(testDataSource.getName()).isEqualTo("newName");
        verifyNoInteractions(dataSource);

        final var borrowedInput = testDataSource.getInputStream();
        verify(dataSource).getInputStream();
        assertThat(borrowedInput).isSameAs(input);

        final var borrowedOutput = testDataSource.getOutputStream();
        verify(dataSource).getOutputStream();
        assertThat(borrowedOutput).isSameAs(output);

        final String mediaType = testDataSource.getContentType();
        verify(dataSource).getContentType();
        assertThat(mediaType).isEqualTo("application/octet-stream");
    }
}
