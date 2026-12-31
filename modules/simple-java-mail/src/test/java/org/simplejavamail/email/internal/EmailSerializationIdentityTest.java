package org.simplejavamail.email.internal;

import org.junit.jupiter.api.Test;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.ValueAvailability;
import org.simplejavamail.api.email.ValueOrigin;
import org.simplejavamail.config.ConfigLoader;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.management.ManagementFactory;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

class EmailSerializationIdentityTest {
    @Test
    void aSnapshotDuringIdPublicationKeepsTheGeneratedIdAndItsInspectionTogether() throws Exception {
        final EmailDuringPublication original = new EmailDuringPublication();
        assertThat(original.getId()).isNull();

        original.updateId("<sent@example.org>");
        final Email restored = original.snapshot.get(10, TimeUnit.SECONDS);

        assertThat(restored.getInspection().getId().getOrigin()).isEqualTo(ValueOrigin.DERIVED);
        assertThat(restored.getInspection().getId().getAvailability()).isEqualTo(ValueAvailability.PRESENT);
        assertThat(restored.getId()).isEqualTo("<sent@example.org>");
    }

    private static final class EmailDuringPublication extends InternalEmail {
        private static final long serialVersionUID = 1L;
        private transient FutureTask<Email> snapshot;

        private EmailDuringPublication() {
            super(SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().startingBlank()
                    .from("sender@example.org").to("recipient@example.org").fixingMessageId(null));
        }

        @Override
        protected void recordGeneratedMessageId() {
            super.recordGeneratedMessageId();
            // The real update holds the identity monitor here. Inspection has changed and the ID assignment is next.
            snapshot = new FutureTask<>(this::roundTrip);
            final Thread serializer = new Thread(snapshot, "serialize-during-id-update");
            serializer.setDaemon(true);
            serializer.start();
            awaitSnapshotOrContentionWithWriter(serializer);
        }

        private void awaitSnapshotOrContentionWithWriter(final Thread serializer) {
            final var threads = ManagementFactory.getThreadMXBean();
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!snapshot.isDone()) {
                final var info = threads.getThreadInfo(serializer.getId(), 1);
                if (info != null && info.getThreadState() == Thread.State.BLOCKED
                        && info.getLockOwnerId() == Thread.currentThread().getId()
                        && info.getStackTrace().length == 1
                        && info.getStackTrace()[0].getClassName().equals(Email.class.getName())) {
                    return;
                }
                if (System.nanoTime() - deadline >= 0) {
                    throw new AssertionError("Serializer neither finished nor reached the ID writer");
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
        }

        private Email roundTrip() throws Exception {
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
                output.writeObject(this);
            }
            try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                return (Email) input.readObject();
            }
        }
    }
}
