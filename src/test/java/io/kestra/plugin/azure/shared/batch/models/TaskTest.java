package io.kestra.plugin.azure.shared.batch.models;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@KestraTest
class TaskTest {
    private static final Map<String, Object> VARIABLES = Map.of("name", "MY_KEY", "value", "{{ name }}");

    @Inject
    RunContextFactory runContextFactory;

    @Test
    void shouldRenderCommandsAndEnvironmentsOnce() throws Exception {
        var task = Task.builder()
            .id("task")
            .commands(Property.ofExpression("[\"echo {{ value }}\"]"))
            .environments(Property.ofExpression("{\"{{ name }}\": \"{{ value }}\"}"))
            .build()
            .to(runContextFactory.of(VARIABLES));

        assertEquals("/bin/sh -c \"echo {{ name }}\"", task.commandLine());
        assertEquals(1, task.environmentSettings().size());
        assertEquals("MY_KEY", task.environmentSettings().getFirst().name());
        assertEquals("{{ name }}", task.environmentSettings().getFirst().value());
    }

    @Test
    void shouldKeepAlreadyRenderedCommandsAndEnvironments() throws Exception {
        var task = Task.builder()
            .id("task")
            .commands(Property.ofValue(List.of("echo {{ name }}")))
            .environments(Property.ofValue(Map.of("MY_KEY", "{{ name }}")))
            .build()
            .to(runContextFactory.of(VARIABLES));

        assertEquals("/bin/sh -c \"echo {{ name }}\"", task.commandLine());
        assertEquals("{{ name }}", task.environmentSettings().getFirst().value());
    }
}
