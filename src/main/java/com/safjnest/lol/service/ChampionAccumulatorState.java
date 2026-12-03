package com.safjnest.lol.service;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import org.bson.Document;
import org.bson.types.Binary;

final class ChampionAccumulatorState {

    private static final int PART_BYTES = 1024 * 1024;

    @FunctionalInterface
    interface Writer {
        void write(DataOutputStream output) throws IOException;
    }

    @FunctionalInterface
    interface Reader<T> {
        T read(DataInputStream input) throws IOException;
    }

    @FunctionalInterface
    interface ValueWriter<T> {
        void write(DataOutputStream output, T value) throws IOException;
    }

    private static final class Chunks extends OutputStream {
        private final List<Document> parts = new ArrayList<>();
        private byte[] buffer = new byte[8192];
        private int size;

        @Override
        public void write(int value) {
            ensureCapacity(size + 1);
            buffer[size++] = (byte) value;
            if (size == PART_BYTES)
                finishPart();
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            while (length > 0) {
                int count = Math.min(length, PART_BYTES - size);
                ensureCapacity(size + count);
                System.arraycopy(bytes, offset, buffer, size, count);
                size += count;
                offset += count;
                length -= count;
                if (size == PART_BYTES)
                    finishPart();
            }
        }

        private void finishPart() {
            if (size == 0)
                return;
            parts.add(new Document("bytes", new Binary(Arrays.copyOf(buffer, size))));
            size = 0;
        }

        private void ensureCapacity(int required) {
            if (required > buffer.length)
                buffer = Arrays.copyOf(buffer, Math.min(PART_BYTES, Math.max(required, buffer.length * 2)));
        }
    }

    private ChampionAccumulatorState() {}

    static List<Document> write(Writer writer) {
        Chunks chunks = new Chunks();
        try (DataOutputStream output = new DataOutputStream(new GZIPOutputStream(chunks, 8192))) {
            writer.write(output);
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not encode champion accumulator state", failure);
        }
        chunks.finishPart();
        return chunks.parts;
    }

    static <T> T read(List<Document> parts, Reader<T> reader) {
        if (parts == null || parts.isEmpty())
            return null;

        List<ByteArrayInputStream> streams = new ArrayList<>(parts.size());
        for (Document part : parts) {
            if (!(part.get("bytes") instanceof Binary bytes))
                return null;
            streams.add(new ByteArrayInputStream(bytes.getData()));
        }
        try (DataInputStream input = new DataInputStream(new GZIPInputStream(
                new SequenceInputStream(Collections.enumeration(streams)), 8192))) {
            T value = reader.read(input);
            return input.read() == -1 ? value : null;
        } catch (IOException | IllegalArgumentException failure) {
            return null;
        }
    }

    static int count(DataInputStream input) throws IOException {
        int value = input.readInt();
        if (value < 0)
            throw new IOException("Invalid champion matrix count");
        return value;
    }

    static void writeInts(DataOutputStream output, List<Integer> values) throws IOException {
        output.writeInt(values.size());
        for (int value : values)
            output.writeInt(value);
    }

    static List<Integer> readInts(DataInputStream input) throws IOException {
        List<Integer> result = new ArrayList<>();
        for (int remaining = count(input); remaining > 0; remaining--)
            result.add(input.readInt());
        return List.copyOf(result);
    }
}
