// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.script;

import io.github.wjiangzhi.zakobakadsl.diag.Diagnostic;
import io.github.wjiangzhi.zakobakadsl.util.Log;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScriptLoaderTest {
    @TempDir
    Path home;

    private Path scriptDirectory() {
        return home.resolve("automation");
    }

    private void write(String name, String content) throws IOException {
        Path file = scriptDirectory().resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    @Test
    void releasesTemplatesOnFirstRunWithoutStartingTasks() {
        ScriptLoader.Loaded loaded = new ScriptLoader(scriptDirectory()).load();

        assertTrue(Files.exists(scriptDirectory().resolve("README.md")));
        assertTrue(Files.exists(scriptDirectory().resolve("default.bsza.example")));
        assertTrue(loaded.diagnostics().isEmpty());
        assertTrue(loaded.scripts().isEmpty(), "the example must not be loaded as a script");
    }

    @Test
    void neverOverwritesExistingFiles() throws IOException {
        Files.createDirectories(scriptDirectory());
        Files.writeString(scriptDirectory().resolve("README.md"), "custom readme");

        new ScriptLoader(scriptDirectory()).load();

        assertEquals("custom readme", Files.readString(scriptDirectory().resolve("README.md")));
    }

    @Test
    void rejectsUnwrappedTopLevelSchedulesWhenLoading() throws IOException {
        write("unwrapped.bsza", "cron(\"0 0 4 * * *\") -> { backupJob.commit() }");
        var loaded = new ScriptLoader(scriptDirectory()).load();
        assertEquals(1, loaded.diagnostics().size());
        assertTrue(loaded.diagnostics().get(0).message().contains("inside main"));
        assertFalse(loaded.scripts().stream().anyMatch(script -> script.blockCount() > 0));
    }

    @Test
    void bundledReferenceExamplesCompile() throws IOException {
        try (var stream = ScriptLoaderTest.class.getResourceAsStream("/assets/zakobakadsl/automation/README.md")) {
            assertTrue(stream != null);
            String content = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            var examples = java.util.regex.Pattern.compile("(?s)```bsza\\s*\\R(.*?)```").matcher(content);
            int count = 0;
            while (examples.find()) {
                count++;
                var result = ScriptCompiler.compile("reference.bsza", Path.of("reference.bsza"), examples.group(1));
                assertTrue(result.diagnostics().isEmpty(), () -> result.diagnostics().toString());
            }
            assertTrue(count > 0);
        }
    }

    @Test
    void keepsValidScriptsWhenAnotherOneFails() throws IOException {
        write("good.bsza", "main { cron { \"0 0 4 * * *\" } -> backupJob.commit(now) }");
        write("broken.bsza", "main { cron { \"0 0 4 * * *\" } -> backupJob.start(now) }");
        write("nested/ok.bsza", "lifecycle(day) { cond { empty } -> backupJob.commit(now) }");

        ScriptLoader.Loaded loaded = new ScriptLoader(scriptDirectory()).load();

        long valid = loaded.scripts().stream().filter(script -> script.blockCount() > 0).count();
        assertEquals(2, valid);
        assertEquals(1, loaded.diagnostics().size());
        Diagnostic diagnostic = loaded.diagnostics().get(0);
        assertEquals("broken.bsza", diagnostic.file());
        assertTrue(diagnostic.format().contains("Unknown method"));
    }

    @Test
    void reportsSyntaxErrorsWithPositions() throws IOException {
        write("syntax.bsza", "main { cron { \"0 0 4 * * *\" } - backupJob.commit(now) }");
        ScriptLoader.Loaded loaded = new ScriptLoader(scriptDirectory()).load();
        assertEquals(1, loaded.diagnostics().size());
        assertTrue(loaded.diagnostics().get(0).pos().line() > 0);
        assertTrue(loaded.diagnostics().get(0).message().contains("'->'"));
    }

    @Test
    void ignoresFilesWithoutTheScriptExtension() throws IOException {
        write("notes.txt", "not a script");
        ScriptLoader.Loaded loaded = new ScriptLoader(scriptDirectory()).load();
        assertTrue(loaded.diagnostics().isEmpty());
    }

    @Test
    void movingScriptBetweenSubdirectoriesChangesFingerprint() throws IOException {
        write("one/same.bsza", "main { interval(1h) -> backupJob.commit() }");
        var loader = new ScriptLoader(scriptDirectory());
        long before = loader.load().fingerprint();
        Path original = scriptDirectory().resolve("one/same.bsza");
        FileTime modified = Files.getLastModifiedTime(original);
        Path moved = scriptDirectory().resolve("two/same.bsza");
        Files.createDirectories(moved.getParent());
        Files.move(original, moved);
        Files.setLastModifiedTime(moved, modified);
        assertNotEquals(before, loader.fingerprint());
    }

    @Test
    void fingerprintChangesWhenTheDirectoryChanges() throws IOException {
        write("a.bsza", "main { cron { \"0 0 4 * * *\" } -> backupJob.commit(now) }");
        ScriptLoader loader = new ScriptLoader(scriptDirectory());
        long first = loader.load().fingerprint();

        assertEquals(first, loader.load().fingerprint());

        write("b.bsza", "main { cron { \"0 0 5 * * *\" } -> backupJob.commit(now) }");
        assertNotEquals(first, loader.load().fingerprint());

        Files.setLastModifiedTime(scriptDirectory().resolve("b.bsza"),
            FileTime.from(Instant.parse("2030-01-01T00:00:00Z")));
        assertNotEquals(first, loader.fingerprint());
    }

    @Test
    void emptyDirectoryProducesNoScriptsBeyondTheTemplate() {
        ScriptLoader.Loaded loaded = new ScriptLoader(scriptDirectory()).load();
        assertFalse(loaded.scripts().stream().anyMatch(script -> script.blockCount() > 0));
    }

    @Test
    void preservesActiveScriptsOnTransientScanFailuresIncludingUncheckedIo() throws IOException {
        write("active.bsza", "main { interval(1h) -> backupJob.commit() }");
        AtomicBoolean failIo = new AtomicBoolean(false);
        AtomicBoolean failUnchecked = new AtomicBoolean(false);
        ScriptLoader loader = new ScriptLoader(scriptDirectory(), (dir, depth) -> {
            if (failIo.get()) throw new IOException("disk temporarily busy");
            if (failUnchecked.get()) {
                return Files.walk(dir, depth).peek(p -> {
                    throw new UncheckedIOException(new IOException("subdir read error"));
                });
            }
            return Files.walk(dir, depth);
        });

        ScriptLoader.Loaded initial = loader.load();
        assertEquals(1, initial.scripts().size());
        long goodFingerprint = initial.fingerprint();

        failIo.set(true);
        assertEquals(goodFingerprint, loader.fingerprint(), "transient IOException must keep previous fingerprint");
        ScriptLoader.Loaded duringIoFailure = loader.load();
        assertEquals(1, duringIoFailure.scripts().size(), "active scripts must not be wiped on IOException");
        assertEquals(goodFingerprint, duringIoFailure.fingerprint());
        assertTrue(duringIoFailure.diagnostics().get(0).message().contains("disk temporarily busy"));

        failIo.set(false);
        failUnchecked.set(true);
        assertEquals(goodFingerprint, loader.fingerprint(), "UncheckedIOException must be caught");
        ScriptLoader.Loaded duringUncheckedFailure = loader.load();
        assertEquals(1, duringUncheckedFailure.scripts().size(), "active scripts must not be wiped on UncheckedIOException");
        assertTrue(duringUncheckedFailure.diagnostics().get(0).message().contains("subdir read error"));
    }

    @Test
    void reportsUtf8HintForMalformedEncoding() throws IOException {
        Path badFile = scriptDirectory().resolve("gbk.bsza");
        Files.createDirectories(badFile.getParent());
        Files.write(badFile, new byte[]{(byte) 0xFF, (byte) 0xFE, 0x00});

        ScriptLoader.Loaded loaded = new ScriptLoader(scriptDirectory()).load();
        assertEquals(1, loaded.diagnostics().size());
        Diagnostic diagnostic = loaded.diagnostics().get(0);
        assertEquals(Diagnostic.Kind.RESOURCE, diagnostic.kind());
        assertTrue(diagnostic.message().contains("UTF-8"), () -> "expected UTF-8 hint in: " + diagnostic.message());
    }

    @Test
    void warnsWhenScriptsExceedMaximumAndUsesLocaleRootExtensionMatching() throws IOException {
        Locale previous = Locale.getDefault();
        List<String> warnings = new ArrayList<>();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            Log.setHostSink((level, text) -> {
                if ("WARN".equals(level)) warnings.add(text);
            });
            for (int i = 0; i < ScriptLoader.MAX_SCRIPTS + 2; i++) {
                String ext = (i % 2 == 0) ? ".BSZA" : ".bsza";
                write("s%03d%s".formatted(i, ext), "main { interval(1h) -> backupJob.commit() }");
            }
            ScriptLoader.Loaded loaded = new ScriptLoader(scriptDirectory()).load();
            assertEquals(ScriptLoader.MAX_SCRIPTS, loaded.scripts().size());
            assertTrue(warnings.stream().anyMatch(msg -> msg.contains("256")),
                () -> "expected warning about MAX_SCRIPTS, got: " + warnings);
        } finally {
            Log.setHostSink(null);
            Locale.setDefault(previous);
        }
    }
}
