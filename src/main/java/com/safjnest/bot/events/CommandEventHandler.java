package com.safjnest.bot.events;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;

import com.jagrosh.jdautilities.command.Command;
import com.jagrosh.jdautilities.command.CommandEvent;
import com.jagrosh.jdautilities.command.CommandListener;
import com.jagrosh.jdautilities.command.SlashCommand;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.safjnest.lol.queue.Router;
import com.safjnest.observability.Observability;

import io.micrometer.core.instrument.Timer;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.hooks.EventListener;

public class CommandEventHandler implements CommandListener, EventListener {
    private static final Logger LOG = LoggerFactory.getLogger("beebot.discord.commands");
    private static final List<String> OUTCOMES = List.of("completed", "rejected", "error");
    private static final ScopedValue<Execution> CURRENT = ScopedValue.newInstance();

    private final EventListener dispatcher;

    public CommandEventHandler(EventListener dispatcher, List<Command> prefix, List<SlashCommand> slash,
            boolean builtinHelp) {
        this.dispatcher = dispatcher;
        if (Observability.enabled()) {
            if (builtinHelp)
                register("help", "prefix");
            for (Command command : prefix)
                registerPrefix(command, command.getName());
            for (SlashCommand command : slash) {
                if (command.getChildren().length == 0)
                    register(command.getName(), "slash");
                for (SlashCommand child : command.getChildren()) {
                    String group = child.getSubcommandGroup() == null ? "" : child.getSubcommandGroup().getName() + " ";
                    register(command.getName() + " " + group + child.getName(), "slash");
                }
            }
        }
    }

    @Override
    public void onEvent(GenericEvent event) {
        if (!(event instanceof MessageReceivedEvent) && !(event instanceof SlashCommandInteractionEvent)) {
            dispatcher.onEvent(event);
            return;
        }

        Execution execution = new Execution();
        ScopedValue.where(CURRENT, execution).run(() -> {
            try {
                dispatcher.onEvent(event);
                finish("completed", null);
            } catch (RuntimeException | Error failure) {
                finish("error", failure);
                throw failure;
            } finally {
                if (execution.scope != null)
                    execution.scope.close();
                if (execution.span != null)
                    execution.span.end();
            }
        });
    }

    @Override
    public void onCommand(CommandEvent event, Command command) {
        boolean guild = event.getEvent().isFromGuild();
        begin(command == null ? "help" : prefixName(command, event.getArgs()), "prefix", event.getAuthor().getId(),
            guild ? event.getGuild().getId() : null);
        if (command != null && guild)
            Functions.updateCommandStatitics(event, command);
    }

    @Override
    public void onSlashCommand(SlashCommandEvent event, SlashCommand command) {
        begin(event.getFullCommandName(), "slash", event.getUser().getId(),
            event.isFromGuild() ? event.getGuild().getId() : null);
    }

    @Override
    public void onTerminatedCommand(CommandEvent event, Command command) {
        finish("rejected", null);
    }

    @Override
    public void onTerminatedSlashCommand(SlashCommandEvent event, SlashCommand command) {
        finish("rejected", null);
    }

    @Override
    public void onCommandException(CommandEvent event, Command command, Throwable failure) {
        finish("error", failure);
        CommandListener.super.onCommandException(event, command, failure);
    }

    @Override
    public void onSlashCommandException(SlashCommandEvent event, SlashCommand command, Throwable failure) {
        finish("error", failure);
        CommandListener.super.onSlashCommandException(event, command, failure);
    }

    private static void begin(String command, String kind, String user, String guild) {
        Execution execution = CURRENT.get();
        execution.command = command;
        execution.kind = kind;
        execution.user = user;
        execution.guild = guild;
        execution.start = System.nanoTime();
        try {
            execution.span = GlobalOpenTelemetry.getTracer("beebot.discord")
                .spanBuilder("discord " + command).setAttribute("discord.command", command)
                .setAttribute("discord.kind", kind).startSpan();
            execution.scope = Context.current().with(execution.span).with(Router.FIRST_JOB, execution.firstJob).makeCurrent();
        } catch (RuntimeException | LinkageError ignored) {
            // Keep the command available when tracing fails.
        }
    }

    private static void finish(String outcome, Throwable failure) {
        Execution execution = CURRENT.get();
        if (execution.command == null || execution.finished)
            return;

        execution.finished = true;
        long duration = System.nanoTime() - execution.start;
        try {
            if (Observability.enabled())
                timer(execution.command, execution.kind, outcome).record(duration, TimeUnit.NANOSECONDS);
            if (execution.span != null) {
                execution.span.setAttribute("discord.outcome", outcome);
                if (failure != null)
                    execution.span.setStatus(StatusCode.ERROR).setAttribute("error.type", failure.getClass().getName());
            }
            LoggingEventBuilder log = LOG.atInfo().addKeyValue("event", "discord.command.completed")
                .addKeyValue("command", execution.command).addKeyValue("kind", execution.kind)
                .addKeyValue("outcome", outcome).addKeyValue("duration_ms", TimeUnit.NANOSECONDS.toMillis(duration))
                .addKeyValue("user_id", execution.user);
            if (execution.guild != null)
                log.addKeyValue("guild_id", execution.guild);
            Span span = Span.current();
            if (span.getSpanContext().isValid())
                log.addKeyValue("traceId", span.getSpanContext().getTraceId());
            long pid = execution.firstJob.get();
            if (pid != 0)
                log.addKeyValue("firstJobPid", pid);
            if (failure != null)
                log.addKeyValue("error_type", failure.getClass().getName());
            log.log("discord command completed");
        } catch (RuntimeException | LinkageError ignored) {
            // Observability must not change command results.
        }
    }

    private static void registerPrefix(Command command, String name) {
        register(name, "prefix");
        for (Command child : command.getChildren())
            registerPrefix(child, name + " " + child.getName());
    }

    private static String prefixName(Command command, String args) {
        if (!args.isEmpty() && command.getChildren().length != 0) {
            String[] parts = args.split("\\s+", 2);
            for (Command child : command.getChildren())
                if (child.isCommandFor(parts[0]))
                    return command.getName() + " " + prefixName(child, parts.length == 1 ? "" : parts[1]);
        }
        return command.getName();
    }

    private static void register(String name, String kind) {
        for (String outcome : OUTCOMES)
            timer(name, kind, outcome);
    }

    private static Timer timer(String name, String kind, String outcome) {
        return Observability.registry().timer("beebot.discord.command.duration", "command", name, "kind", kind, "outcome", outcome);
    }

    private static final class Execution {
        private final AtomicLong firstJob = new AtomicLong();
        private String command;
        private String kind;
        private String user;
        private String guild;
        private long start;
        private boolean finished;
        private Span span;
        private Scope scope;
    }
}
