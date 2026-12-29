package com.neurobridge.mcp;

import com.google.gson.Gson;
import com.neurobridge.api.ApiFailure;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.BiConsumer;
import java.util.function.ToIntFunction;

/** Shared typed JSON persistence for versioned collect and smelt procedure run records. */
final class ProcedureStore<T> {
    @FunctionalInterface
    interface Reader {
        String read(Path file) throws IOException;
    }

    @FunctionalInterface
    interface Writer {
        void write(Path file, String json) throws IOException;
    }

    private static final Gson GSON = new Gson();

    private final Class<T> type;
    private final int supportedVersion;
    private final ToIntFunction<T> version;
    private final String notFoundMessage;
    private final Reader reader;
    private final Writer writer;
    private final BiConsumer<String, IOException> errorReporter;

    ProcedureStore(Class<T> type, int supportedVersion, ToIntFunction<T> version, String notFoundMessage) {
        this(type, supportedVersion, version, notFoundMessage, WorldMemoryFiles::read, WorldMemoryFiles::write,
                LocalWorldMemory::logFailure);
    }

    ProcedureStore(Class<T> type, int supportedVersion, ToIntFunction<T> version, String notFoundMessage,
                   Reader reader, Writer writer, BiConsumer<String, IOException> errorReporter) {
        this.type = type;
        this.supportedVersion = supportedVersion;
        this.version = version;
        this.notFoundMessage = notFoundMessage;
        this.reader = reader;
        this.writer = writer;
        this.errorReporter = errorReporter;
    }

    T read(Path file) {
        try {
            String json = reader.read(file);
            if (json == null) return null;
            T run = GSON.fromJson(json, type);
            if (run == null || version.applyAsInt(run) != supportedVersion) {
                throw new ApiFailure("unsupported_procedure_version", "Unsupported saved procedure version");
            }
            return run;
        } catch (IOException e) {
            throw LocalWorldMemory.failure(file.getFileName().toString(), e, errorReporter);
        }
    }

    T require(Path file) {
        T run = read(file);
        if (run == null) throw new ApiFailure("run_not_found", notFoundMessage);
        return run;
    }

    void write(Path file, T run) {
        try {
            writer.write(file, GSON.toJson(run));
        } catch (IOException e) {
            throw LocalWorldMemory.failure(file.getFileName().toString(), e, errorReporter);
        }
    }
}
