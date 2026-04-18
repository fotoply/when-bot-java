package dev.fotoply.discord.service;

import dev.fotoply.discord.store.Poll;
import discord4j.rest.util.Permission;
import discord4j.rest.util.PermissionSet;
import org.springframework.stereotype.Service;

@Service
public class PermissionService {

    public boolean isAdmin(PermissionSet perms) {
        return perms.contains(Permission.ADMINISTRATOR);
    }

    public boolean canManagePoll(Poll poll, String userId, boolean isAdmin) {
        return isAdmin || poll.getCreatorId().equals(userId);
    }
}


