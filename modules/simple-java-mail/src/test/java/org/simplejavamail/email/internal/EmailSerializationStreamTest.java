package org.simplejavamail.email.internal;

import org.junit.jupiter.api.Test;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.ValueOrigin;
import org.simplejavamail.config.ConfigLoader;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;

import static org.assertj.core.api.Assertions.assertThat;

class EmailSerializationStreamTest {
    @Test
    void repeatedUnsharedWritesCaptureTheCurrentIdentity() throws Exception {
        final InternalEmail email = draft();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeUnshared(email);
            email.updateId("<new@example.org>");
            output.writeUnshared(email);
        }
        try (ObjectInputStream input = input(bytes)) {
            final Email first = (Email) input.readUnshared();
            final Email second = (Email) input.readUnshared();
            assertThat(first.getId()).isEqualTo("<old@example.org>");
            assertThat(first.getInspection().getId().getOrigin()).isEqualTo(ValueOrigin.CALLER_SUPPLIED);
            assertThat(second.getId()).isEqualTo("<new@example.org>");
            assertThat(second.getInspection().getId().getOrigin()).isEqualTo(ValueOrigin.DERIVED);
            assertThat(second).isNotSameAs(first);
        }
    }

    @Test
    void sharedWritesAfterAnUnsharedWriteStillAliasEachOther() throws Exception {
        final InternalEmail email = draft();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeUnshared(email);
            email.updateId("<new@example.org>");
            output.writeObject(email);
            output.writeObject(email);
        }
        try (ObjectInputStream input = input(bytes)) {
            final Email first = (Email) input.readUnshared();
            final Email second = (Email) input.readObject();
            final Email third = (Email) input.readObject();
            assertThat(first).isNotSameAs(second);
            assertThat(second).isSameAs(third);
            assertThat(second.getId()).isEqualTo("<new@example.org>");
        }
    }

    @Test
    void anUnsharedWriteDoesNotReplaceAnEarlierSharedHandle() throws Exception {
        final InternalEmail email = draft();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeObject(email);
            email.updateId("<new@example.org>");
            output.writeUnshared(email);
            output.writeObject(email);
        }
        try (ObjectInputStream input = input(bytes)) {
            final Email first = (Email) input.readObject();
            final Email second = (Email) input.readUnshared();
            final Email third = (Email) input.readObject();
            assertThat(first).isSameAs(third);
            assertThat(second).isNotSameAs(first);
            assertThat(first.getId()).isEqualTo("<old@example.org>");
            assertThat(second.getId()).isEqualTo("<new@example.org>");
        }
    }

    @Test
    void resetCapturesANewIdentityWithANewHandle() throws Exception {
        final InternalEmail email = draft();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeObject(email);
            email.updateId("<new@example.org>");
            output.reset();
            output.writeObject(email);
        }
        try (ObjectInputStream input = input(bytes)) {
            final Email first = (Email) input.readObject();
            final Email second = (Email) input.readObject();
            assertThat(first).isNotSameAs(second);
            assertThat(first.getId()).isEqualTo("<old@example.org>");
            assertThat(second.getId()).isEqualTo("<new@example.org>");
        }
    }

    @Test
    void anUnsharedSelfReferenceRetainsTheNestedSharedCycle() throws Exception {
        final InternalEmail email = draft();
        email.setUserProvidedEmail(email);
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) { output.writeUnshared(email); }
        try (ObjectInputStream input = input(bytes)) {
            final Email first = (Email) input.readUnshared();
            final Object nested = retainedOriginal(first);
            assertThat(nested).isNotSameAs(first);
            assertThat(retainedOriginal((Email) nested)).isSameAs(nested);
        }
    }

    private static InternalEmail draft() {
        return (InternalEmail) SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().startingBlank()
                .from("sender@example.org").to("recipient@example.org").withPlainText("body")
                .fixingMessageId("<old@example.org>").buildEmail();
    }

    private static Object retainedOriginal(Email email) throws Exception {
        final Field field = InternalEmail.class.getDeclaredField("userProvidedEmail");
        field.setAccessible(true);
        return field.get(email);
    }

    private static ObjectInputStream input(ByteArrayOutputStream bytes) throws Exception {
        return new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    }
}
