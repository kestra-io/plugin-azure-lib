package io.kestra.plugin.azure.shared.batch.job;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

import io.kestra.core.models.tasks.runners.AbstractLogConsumer;
import io.kestra.core.runners.RunContext;

/**
 * Splits the log written to it into lines, without ever holding more than {@code maxLineBytes} of it, as a script can
 * write without ever ending the line. The rest of a line that is too long is dropped.
 */
public class LogLineOutputStream extends OutputStream {
    public static final int DEFAULT_MAX_LINE_BYTES = 10 * 1024 * 1024;

    private final int maxLineBytes;
    private final Consumer<String> lineConsumer;
    private final Consumer<String> cutLineConsumer;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private boolean skipRestOfLine = false;
    private boolean afterCarriageReturn = false;

    /** Passes on the start of a line that is too long, followed by a message, except for a {@code ::{...}::} one which is only reported. */
    public LogLineOutputStream(int maxLineBytes, Consumer<String> lineConsumer) {
        this(maxLineBytes, lineConsumer, start ->
        {
            // It may carry encrypted outputs that can no longer be redacted.
            if (start.startsWith("::{")) {
                lineConsumer.accept("A '::{...}::' line longer than " + maxLineBytes + " bytes was ignored. Write large outputs to a file and declare it in 'outputFiles'.");
            } else {
                lineConsumer.accept(start);
                lineConsumer.accept("The previous line was cut at " + maxLineBytes + " bytes.");
            }
        });
    }

    /** @param cutLineConsumer receives the start of each line that is too long, instead of {@code lineConsumer} */
    public LogLineOutputStream(int maxLineBytes, Consumer<String> lineConsumer, Consumer<String> cutLineConsumer) {
        this.maxLineBytes = maxLineBytes;
        this.lineConsumer = lineConsumer;
        this.cutLineConsumer = cutLineConsumer;
    }

    /** @return the {@code kestra.tasks.logs.max-line-length} of the server, to count in bytes, or 10 MiB when its version does not have it */
    public static int maxLineBytes(RunContext runContext) {
        try {
            // Called by reflection, as the core of the server may be older than this setting.
            return (int) AbstractLogConsumer.class.getMethod("maxLineLength", RunContext.class).invoke(null, runContext);
        } catch (ReflectiveOperationException e) {
            return DEFAULT_MAX_LINE_BYTES;
        }
    }

    @Override
    public void write(int b) {
        boolean endsCrLf = afterCarriageReturn && b == '\n';
        afterCarriageReturn = b == '\r';
        if (endsCrLf) {
            return;
        }
        if (b == '\n' || b == '\r') {
            if (!skipRestOfLine) {
                send(lineConsumer);
            }
            skipRestOfLine = false;
            return;
        }
        if (skipRestOfLine) {
            return;
        }
        if (line.size() == maxLineBytes) {
            skipRestOfLine = true;
            send(cutLineConsumer);
            return;
        }
        line.write(b);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) {
        for (int i = offset; i < offset + length; i++) {
            write(bytes[i]);
        }
    }

    /** Passes on the last line when nothing ended it. */
    @Override
    public void close() {
        if (line.size() > 0) {
            send(lineConsumer);
        }
    }

    private void send(Consumer<String> consumer) {
        String text = line.toString(StandardCharsets.UTF_8);
        line.reset();
        consumer.accept(text);
    }
}
