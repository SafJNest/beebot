package com.github.topi314.lavasrc.ytdlp;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.sedmelluq.discord.lavaplayer.tools.JsonBrowser;

// LavaSrc 4.8.3 uses these two package-private hooks for both metadata and playback.
public class BoundedYtdlpSource extends YtdlpAudioSourceManager {
    private static final int MAX_PROCESSES = 3;
    private static final int SLOT_WAIT_SECONDS = 10;
    private static final int TIMEOUT_SECONDS = 30;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int MAX_ERROR_BYTES = 16 * 1024;

    public enum Reason {
        BUSY, CANCELLED, NOT_STARTED, TIMEOUT, PROXY, RATE_LIMITED, OUTPUT_TOO_LARGE, INVALID_OUTPUT, EXIT_ERROR
    }

    // Carries only the reason, because yt-dlp output can contain signed URLs.
    public static final class Failure extends RuntimeException {
        private final Reason reason;

        private Failure(Reason reason) {
            super("yt-dlp " + reason);
            this.reason = reason;
        }

        public Reason getReason() {
            return reason;
        }
    }

    private final Semaphore slots = new Semaphore(MAX_PROCESSES);

    public BoundedYtdlpSource(String path) {
        super(path, 10, 25, 100, null, null);
    }

    @Override
    Process getProcess(List<String> args) {
        List<String> command = new ArrayList<>();
        command.add(getPath());
        command.addAll(args);
        command.add(command.size() - 1, "--");

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().keySet().removeIf(key -> key.equalsIgnoreCase("no_proxy"));

        try {
            if (!slots.tryAcquire(SLOT_WAIT_SECONDS, TimeUnit.SECONDS))
                throw new Failure(Reason.BUSY);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new Failure(Reason.CANCELLED);
        }

        try {
            return builder.start();
        } catch (IOException | RuntimeException failure) {
            slots.release();
            throw new Failure(Reason.NOT_STARTED);
        }
    }

    @Override
    JsonBrowser getProcessJsonOutput(Process process) {
        FutureTask<byte[]> output = new FutureTask<>(() -> readOutput(process));
        FutureTask<String> errors = new FutureTask<>(() -> readErrors(process));

        try {
            Thread.startVirtualThread(output);
            Thread.startVirtualThread(errors);

            byte[] data = output.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (process.exitValue() != 0)
                throw new Failure(exitReason(errors.get(1, TimeUnit.SECONDS)));

            return JsonBrowser.parse(new ByteArrayInputStream(data));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new Failure(Reason.CANCELLED);
        } catch (TimeoutException failure) {
            throw new Failure(Reason.TIMEOUT);
        } catch (ExecutionException failure) {
            throw failure.getCause() instanceof Failure known ? known : new Failure(Reason.EXIT_ERROR);
        } catch (IOException failure) {
            throw new Failure(Reason.INVALID_OUTPUT);
        } finally {
            try {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
                output.cancel(true);
                errors.cancel(true);
            } finally {
                slots.release();
            }
        }
    }

    private static byte[] readOutput(Process process) throws IOException, InterruptedException {
        try (InputStream stream = process.getInputStream()) {
            byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES)
                throw new Failure(Reason.OUTPUT_TOO_LARGE);

            process.waitFor();
            return bytes;
        }
    }

    private static String readErrors(Process process) throws IOException {
        try (InputStream stream = process.getErrorStream()) {
            byte[] bytes = stream.readNBytes(MAX_ERROR_BYTES);
            stream.transferTo(OutputStream.nullOutputStream());
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static Reason exitReason(String errors) {
        String text = errors.toLowerCase(Locale.ROOT);
        if (text.contains("proxy") || text.contains("tunnel connection failed"))
            return Reason.PROXY;
        if (text.contains("http error 429") || text.contains("not a bot"))
            return Reason.RATE_LIMITED;

        return Reason.EXIT_ERROR;
    }
}
