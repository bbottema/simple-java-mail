package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;

import java.util.Properties;

/** Direct storage and provider-visible values are distinct, especially when a non-string entry hides an inherited String. */
final class SessionPropertyObservation<T> {
    private final boolean directEntry;
    @Nullable private final Object directValue;
    @Nullable private final T providerValue;

    private SessionPropertyObservation(final boolean directEntry, @Nullable final Object directValue, @Nullable final T providerValue) {
        this.directEntry = directEntry;
        this.directValue = directValue;
        this.providerValue = providerValue;
    }

    static SessionPropertyObservation<String> readString(final Properties properties, final String key) {
        return new SessionPropertyObservation<>(properties.containsKey(key), properties.get(key), properties.getProperty(key));
    }

    static SessionPropertyObservation<Object> readValue(final Properties properties, final String key) {
        return new SessionPropertyObservation<>(properties.containsKey(key), properties.get(key), ConnectionPropertyValues.visibleValue(properties, key));
    }

    boolean hasDirectEntry() { return directEntry; }
    @Nullable Object directValueOrNull() { return directValue; }
    @Nullable T providerValueOrNull() { return providerValue; }

    static Properties snapshot(final Properties source) {
        return snapshot(source, SessionPropertyReader.DIRECT);
    }

    static Properties snapshot(final Properties source, final SessionPropertyReader reader) {
        final Properties inheritedView = (Properties) reader.read(source::clone);
        if (inheritedView == source) {
            throw new IllegalArgumentException("The Session properties must supply an independent copy to inspect inherited settings.");
        }
        final Properties inherited = new Properties();
        final Properties snapshot = new Properties(inherited);
        // Take the direct entries from the same copy. Inherited lookups may call back into the owner.
        reader.run(() -> snapshot.putAll(inheritedView));
        // Clearing the clone's entries exposes inherited Strings without calling a user-defined clear/putAll implementation.
        final var entries = reader.read(inheritedView::entrySet);
        reader.run(entries::clear);
        // Each getter on the clone may run different application code and consume the previous interrupt.
        final var names = reader.read(inheritedView::stringPropertyNames);
        reader.run(() -> names.forEach(key -> {
            final String value = reader.read(() -> inheritedView.getProperty(key));
            inherited.setProperty(key, value);
        }));
        return snapshot;
    }
}
