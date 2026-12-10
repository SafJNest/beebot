package com.safjnest.bot.events;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

import com.jagrosh.jdautilities.command.Command;
import com.jagrosh.jdautilities.command.CommandEvent;
import com.jagrosh.jdautilities.command.CommandListener;

import com.jagrosh.jdautilities.command.SlashCommand;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.safjnest.observability.Observability;

public class CommandEventHandler implements CommandListener {
    private final Map<Object, Long> starts = Collections.synchronizedMap(new WeakHashMap<>());

    @Override
    public void onCommand(CommandEvent event, Command command) {
        Functions.updateCommandStatitics(event, command);
        if (Observability.enabled())
            starts.put(event, System.nanoTime());
    }

    @Override
    public void onSlashCommand(SlashCommandEvent event, SlashCommand command) {
        if (Observability.enabled())
            starts.put(event, System.nanoTime());
    }

    @Override
    public void onCompletedCommand(CommandEvent event, Command command) {
        finish(event, command == null ? "help" : command.getName(), "prefix", "completed");
    }

    @Override
    public void onTerminatedCommand(CommandEvent event, Command command) {
        finish(event, command.getName(), "prefix", "rejected");
    }

    @Override
    public void onCommandException(CommandEvent event, Command command, Throwable failure) {
        try {
            finish(event, command.getName(), "prefix", "error");
        } finally {
            CommandListener.super.onCommandException(event, command, failure);
        }
    }

    @Override
    public void onCompletedSlashCommand(SlashCommandEvent event, SlashCommand command) {
        finish(event, event.getFullCommandName(), "slash", "completed");
    }

    @Override
    public void onTerminatedSlashCommand(SlashCommandEvent event, SlashCommand command) {
        finish(event, event.getFullCommandName(), "slash", "rejected");
    }

    @Override
    public void onSlashCommandException(SlashCommandEvent event, SlashCommand command, Throwable failure) {
        try {
            finish(event, event.getFullCommandName(), "slash", "error");
        } finally {
            CommandListener.super.onSlashCommandException(event, command, failure);
        }
    }

    private void finish(Object event, String command, String kind, String outcome) {
        Long start = starts.remove(event);
        if (start != null)
            Observability.registry().timer("beebot.discord.command.duration", "command", command, "kind", kind,
                "outcome", outcome).record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
    }
}
