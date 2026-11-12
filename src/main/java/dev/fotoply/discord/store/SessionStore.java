package dev.fotoply.discord.store;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * In-progress /when setups. A setup lives in an ephemeral message in one channel, so sessions are
 * keyed by user and channel: the same user running /when in two channels gets two independent setups.
 * Abandoned setups are never cleared explicitly, so sessions expire after {@link #SESSION_TTL} idle.
 */
@Component
public class SessionStore {

    static final Duration SESSION_TTL = Duration.ofHours(1);

    private final Map<Key, Session> sessions = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public SessionStore() {
        this(System::currentTimeMillis);
    }

    SessionStore(LongSupplier clock) {
        this.clock = clock;
    }

    public Session getOrCreate(String userId, String channelId) {
        long now = clock.getAsLong();
        evictExpired(now);
        Session session = sessions.computeIfAbsent(new Key(userId, channelId), _ -> new Session());
        session.lastTouchedMs = now;
        return session;
    }

    public Session get(String userId, String channelId) {
        long now = clock.getAsLong();
        Key key = new Key(userId, channelId);
        Session session = sessions.get(key);
        if (session == null) {
            return null;
        }
        if (isExpired(session, now)) {
            sessions.remove(key, session);
            return null;
        }
        session.lastTouchedMs = now;
        return session;
    }

    public void clear(String userId, String channelId) {
        sessions.remove(new Key(userId, channelId));
    }

    int size() {
        return sessions.size();
    }

    private void evictExpired(long now) {
        sessions.values().removeIf(session -> isExpired(session, now));
    }

    private static boolean isExpired(Session session, long now) {
        return now - session.lastTouchedMs >= SESSION_TTL.toMillis();
    }

    private record Key(String userId, String channelId) {
    }

    public static final class Session {
        private final Set<String> roleIds = new LinkedHashSet<>();
        private String firstDate;
        private int firstDateStartIndex;
        private boolean weekendsOnly;
        private volatile long lastTouchedMs;

        public String getFirstDate() {
            return firstDate;
        }

        public void setFirstDate(String firstDate) {
            this.firstDate = firstDate;
        }

        public Set<String> getRoleIds() {
            return roleIds;
        }

        public void setRoleIds(Iterable<String> ids) {
            roleIds.clear();
            for (String id : ids) {
                if (id != null && !id.isBlank()) {
                    roleIds.add(id);
                }
            }
        }

        /** Whether the date pickers and the resulting poll only offer Fridays, Saturdays and Sundays. */
        public boolean isWeekendsOnly() {
            return weekendsOnly;
        }

        public void setWeekendsOnly(boolean weekendsOnly) {
            this.weekendsOnly = weekendsOnly;
        }

        public int getFirstDateStartIndex() {
            return firstDateStartIndex;
        }

        public void setFirstDateStartIndex(int firstDateStartIndex) {
            this.firstDateStartIndex = Math.max(0, firstDateStartIndex);
        }
    }
}
