package org.simplejavamail.email.internal;

import org.junit.jupiter.api.Test;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.config.ConfigLoader;

import java.io.IOException;
import java.io.ObjectOutput;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.ObjectStreamField;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Makes the explicit PutField list fail if a persistent field is added, omitted, mistyped or sourced incorrectly. */
class EmailSerializationFieldCoverageTest {
    @Test
    void everyPersistentFieldWritesItsOwnNondefaultValueOutsideTheIdentityLock() throws Exception {
        final Email email = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().startingBlank().buildEmail();
        final ObjectStreamField[] descriptors = ObjectStreamClass.lookup(Email.class).getFields();
        final Map<String, Object> expected = new LinkedHashMap<>();
        for (ObjectStreamField descriptor : descriptors) {
            final Field field = Email.class.getDeclaredField(descriptor.getName());
            field.setAccessible(true);
            final Object value = sentinel(field);
            field.set(email, value);
            expected.put(field.getName(), value);
        }
        final Field lockField = Email.class.getDeclaredField("identityLock");
        lockField.setAccessible(true);
        assertFields(email, descriptors, expected, lockField.get(email));
        // Distinguish the primitive boolean sources too, including a mistaken swap of two true fields.
        for (ObjectStreamField descriptor : descriptors) {
            if (descriptor.getType() == boolean.class) {
                final Field field = Email.class.getDeclaredField(descriptor.getName());
                field.setAccessible(true);
                field.setBoolean(email, false);
                expected.put(field.getName(), Boolean.FALSE);
                assertFields(email, descriptors, expected, lockField.get(email));
                field.setBoolean(email, true);
                expected.put(field.getName(), Boolean.TRUE);
            }
        }
    }

    private static void assertFields(Email email, ObjectStreamField[] descriptors, Map<String, Object> expected,
            Object lock) throws Exception {
        final RecordingOutput output = new RecordingOutput(lock);
        final Method serializer = Email.class.getDeclaredMethod("writeObject", ObjectOutputStream.class);
        serializer.setAccessible(true);
        serializer.invoke(email, output);

        assertThat(output.fields.values.keySet()).containsExactlyInAnyOrderElementsOf(expected.keySet());
        for (ObjectStreamField descriptor : descriptors) {
            assertThat(output.fields.values.get(descriptor.getName())).as(descriptor.getName())
                    .isSameAs(expected.get(descriptor.getName()));
            assertThat(output.fields.types.get(descriptor.getName())).as("wire type of " + descriptor.getName())
                    .isEqualTo(descriptor.isPrimitive() ? descriptor.getType() : Object.class);
        }
        assertThat(output.wroteFields).isTrue();
        assertThat(output.trailingWrites).isEqualTo(1);
    }

    @SuppressWarnings("removal")
    private static Object sentinel(Field field) {
        final Class<?> type = field.getType();
        if (type == boolean.class) return Boolean.TRUE;
        if (type == int.class) return Integer.valueOf(73);
        if (type == String.class) return new String("sentinel-" + field.getName());
        if (type == Boolean.class) return new Boolean(true);
        // These sentinels only exercise field selection; they never become a valid Email or enter a real stream.
        return mock(type);
    }

    private static final class RecordingOutput extends ObjectOutputStream {
        private final Object lock;
        private final RecordingFields fields;
        private boolean wroteFields;
        private int trailingWrites;

        private RecordingOutput(Object lock) throws IOException {
            super();
            this.lock = lock;
            this.fields = new RecordingFields(lock);
        }
        @Override public PutField putFields() {
            assertThat(Thread.holdsLock(lock)).isFalse();
            return fields;
        }
        @Override public void writeFields() {
            assertThat(Thread.holdsLock(lock)).isFalse();
            wroteFields = true;
        }
        @Override protected void writeObjectOverride(Object value) {
            assertThat(Thread.holdsLock(lock)).isFalse();
            trailingWrites++;
        }
    }

    private static final class RecordingFields extends ObjectOutputStream.PutField {
        private final Object lock;
        private final Map<String, Object> values = new LinkedHashMap<>();
        private final Map<String, Class<?>> types = new LinkedHashMap<>();
        private RecordingFields(Object lock) { this.lock = lock; }
        private void record(String name, Object value, Class<?> type) {
            assertThat(Thread.holdsLock(lock)).as("callback for " + name).isFalse();
            assertThat(values).doesNotContainKey(name);
            values.put(name, value);
            types.put(name, type);
        }
        @Override public void put(String name, boolean value) { record(name, value, boolean.class); }
        @Override public void put(String name, byte value) { record(name, value, byte.class); }
        @Override public void put(String name, char value) { record(name, value, char.class); }
        @Override public void put(String name, short value) { record(name, value, short.class); }
        @Override public void put(String name, int value) { record(name, value, int.class); }
        @Override public void put(String name, long value) { record(name, value, long.class); }
        @Override public void put(String name, float value) { record(name, value, float.class); }
        @Override public void put(String name, double value) { record(name, value, double.class); }
        @Override public void put(String name, Object value) { record(name, value, Object.class); }
        @Override public void write(ObjectOutput output) { throw new AssertionError("Use writeFields"); }
    }
}
