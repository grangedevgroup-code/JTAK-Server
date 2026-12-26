package org.jtak.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** The direct messages sent on one connection that may not have arrived, because a broken connection looks like a quiet one. */
final class Unconfirmed {
    // A message, and when it was written to the connection, which is null while it waits in the queue.
    private record Sent(String messageUid, Instant writtenAt) {
    }

    private final Map<String, Sent> sent = new LinkedHashMap<>();

    /** Adds a message that is about to be queued and returns false when it was sent here before. */
    synchronized boolean add(String id, String messageUid) {
        return sent.putIfAbsent(id, new Sent(messageUid, null)) == null;
    }

    /** Notes when a message left the queue. */
    synchronized void written(String messageUid, Instant at) {
        sent.replaceAll((id, message) -> message.messageUid().equals(messageUid) && message.writtenAt() == null ? new Sent(messageUid, at) : message);
    }

    synchronized void remove(String id) {
        sent.remove(id);
    }

    /** Removes and returns the messages that were written before this time. */
    List<String> writtenBefore(Instant time) {
        return take(message -> message.writtenAt() != null && message.writtenAt().isBefore(time));
    }

    /** Removes and returns the message that a receipt names, which devices do by the last part of its uid. */
    List<String> named(String messageId) {
        return take(message -> message.messageUid().equals(messageId) || message.messageUid().endsWith("." + messageId));
    }

    private synchronized List<String> take(Predicate<Sent> which) {
        if (sent.isEmpty()) {
            return List.of();
        }
        List<String> taken = new ArrayList<>();
        sent.forEach((id, message) -> {
            if (which.test(message)) {
                taken.add(id);
            }
        });
        taken.forEach(sent::remove);
        return taken;
    }
}
