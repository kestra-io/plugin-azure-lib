package io.kestra.plugin.azure.shared.batch.job;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.startsWith;

class LogLineOutputStreamTest {
    @Test
    void shouldSplitOnEveryKindOfLineEnding() {
        assertThat(linesOf("unix\nwindows\r\nprogress\r\n\nlast"), contains("unix", "windows", "progress", "", "last"));
    }

    @Test
    void shouldKeepALineOfExactlyTheMaximumLength() {
        assertThat(linesOf("a".repeat(10) + "\nnext\n"), contains("a".repeat(10), "next"));
    }

    @Test
    void shouldDropTheRestOfALineThatIsTooLong() {
        assertThat(linesOf("a".repeat(35) + "\nnext\n"), contains("a".repeat(10), "The previous line was cut at 10 bytes.", "next"));
    }

    @Test
    void shouldNotPassOnTheStartOfAnOutputLineThatIsTooLong() {
        assertThat(linesOf("::{\"encryptedOutputs\":\"secret\"}::\nnext\n"), contains(startsWith("A '::{...}::' line longer than 10 bytes was ignored."), startsWith("next")));
    }

    private static List<String> linesOf(String log) {
        List<String> lines = new ArrayList<>();
        try (var stream = new LogLineOutputStream(10, lines::add)) {
            stream.write(log.getBytes(StandardCharsets.UTF_8), 0, log.getBytes(StandardCharsets.UTF_8).length);
        }
        return lines;
    }
}
