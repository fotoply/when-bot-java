# When Bot

A Discord bot for figuring out when everyone is free.

Someone runs `/when`, picks a date range, and the bot posts a poll where each
person marks the days they're available. The poll message keeps itself up to
date as votes come in, shows who hasn't answered yet, and can nudge people with
reminders until everyone has responded.

**Note:** Agentic coding tools (AI / LLMs) were heavily used when creating this, as an exploration into agentic coding.
I have reviewed all the code myself as a professional developer.

## Commands

| Command   | What it does                                                   |
|-----------|----------------------------------------------------------------|
| `/when`   | Create a new availability poll for a range of dates            |
| `/config` | Channel settings: default role, reminders, ready notifications, weekends only |

Most commands except `/when` are are limited to people with the `Administrate` permission.

## Setup

1. Create an application at the [Discord Developer Portal](https://discord.com/developers/applications),
   add a bot to it, and copy the bot token.
2. Invite the bot to your server with permission to read and send messages,
   attach files, and use slash commands.
3. Copy `.env.example` to `.env` and fill in your token.

## Running

Requires Java 25 or newer.

```
./gradlew bootRun
```

To build a runnable jar instead:

```
./gradlew bootJar
java -jar build/libs/when-bot.jar
```

Polls are stored in `data/when.db`, which is created automatically on first run.

