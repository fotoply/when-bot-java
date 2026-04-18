package dev.fotoply.discord.store;

import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class SessionStore {

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    public Session getOrCreate(String userId) {
        return sessions.computeIfAbsent(userId, _ -> new Session());
    }

    public Session get(String userId) {
        return sessions.get(userId);
    }

    public void clear(String userId) {
        sessions.remove(userId);
    }

    public static final class Session {
        private final Set<String> roleIds = new LinkedHashSet<>();
        private String firstDate;
        private int firstDateStartIndex;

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

        public int getFirstDateStartIndex() {
            return firstDateStartIndex;
        }

        public void setFirstDateStartIndex(int firstDateStartIndex) {
            this.firstDateStartIndex = Math.max(0, firstDateStartIndex);
        }
    }
}

