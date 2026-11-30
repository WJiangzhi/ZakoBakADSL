// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.script;

import io.github.wjiangzhi.zakobakadsl.diag.Diagnostic;
import io.github.wjiangzhi.zakobakadsl.diag.DiagnosticException;
import io.github.wjiangzhi.zakobakadsl.diag.Pos;
import io.github.wjiangzhi.zakobakadsl.lang.check.Checker;
import io.github.wjiangzhi.zakobakadsl.model.CompiledScript;
import io.github.wjiangzhi.zakobakadsl.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * 脚本目录的发现、装载与首次初始化。
 *
 * <p>自动发现目录下的 {@code *.bsza}；单个脚本失败不会影响其它脚本，
 * 瞬时目录扫描 I/O 异常不会清空已生效的脚本。
 * 首次运行释放 {@code README.md} 与默认模板，已存在的文件绝不覆盖。
 */
public final class ScriptLoader {
    private static final int MAX_DEPTH = 4;
    static final int MAX_SCRIPTS = 256;
    private static final long EMPTY_FINGERPRINT = 1_125_899_906_842_624L;
    private static final String TEMPLATE_ROOT = "/assets/zakobakadsl/automation/";

    @FunctionalInterface
    interface DirectoryWalker {
        Stream<Path> walk(Path directory, int maxDepth) throws IOException;
    }

    private record ScanResult(List<Path> files, Throwable failure) {
        boolean failed() {
            return failure != null;
        }
    }

    private final Path directory;
    private final DirectoryWalker walker;
    private volatile Loaded lastLoaded;

    public ScriptLoader(Path directory) {
        this(directory, Files::walk);
    }

    ScriptLoader(Path directory, DirectoryWalker walker) {
        this.directory = Objects.requireNonNull(directory, "directory");
        this.walker = Objects.requireNonNull(walker, "walker");
    }

    /** 一次装载的结果；{@code fingerprint} 用于判断目录是否需要重新加载。 */
    public record Loaded(List<CompiledScript> scripts, List<Diagnostic> diagnostics, long fingerprint) {
        public Loaded {
            scripts = List.copyOf(scripts);
            diagnostics = List.copyOf(diagnostics);
        }

        public static Loaded empty(long fingerprint) {
            return new Loaded(List.of(), List.of(), fingerprint);
        }
    }

    public Path directory() {
        return directory;
    }

    /** 当前目录指纹，不读取脚本文本。扫描发生 I/O 异常时保留上一次成功指纹以避免误卸载。 */
    public long fingerprint() {
        ScanResult scan = scanScripts(false);
        if (scan.failed()) {
            Loaded previous = lastLoaded;
            return previous != null ? previous.fingerprint() : EMPTY_FINGERPRINT;
        }
        return fingerprint(scan.files());
    }

    public Loaded load() {
        try {
            Files.createDirectories(directory);
        } catch (IOException failure) {
            String reason = describeFailure(failure);
            Log.error("Unable to create the automation directory " + directory + ": " + reason, failure);
            Diagnostic diagnostic = Diagnostic.of(directory.toString(), Pos.NONE, Diagnostic.Kind.RESOURCE,
                "Unable to create the automation directory: " + reason);
            report(diagnostic);
            Loaded previous = lastLoaded;
            if (previous != null) {
                return new Loaded(previous.scripts(), List.of(diagnostic), previous.fingerprint());
            }
            return new Loaded(List.of(), List.of(diagnostic), 0L);
        }
        releaseTemplates();

        ScanResult scan = scanScripts(true);
        if (scan.failed()) {
            Diagnostic diagnostic = Diagnostic.of(directory.toString(), Pos.NONE, Diagnostic.Kind.RESOURCE,
                "Unable to scan the automation directory: " + describeFailure(scan.failure()));
            report(diagnostic);
            Loaded previous = lastLoaded;
            if (previous != null) {
                return new Loaded(previous.scripts(), List.of(diagnostic), previous.fingerprint());
            }
            return new Loaded(List.of(), List.of(diagnostic), EMPTY_FINGERPRINT);
        }

        List<Path> files = scan.files();
        List<CompiledScript> scripts = new ArrayList<>(files.size());
        List<Diagnostic> diagnostics = new ArrayList<>();
        for (Path file : files) {
            String id = idOf(file);
            try {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                Checker.Result result = ScriptCompiler.compile(id, file, source);
                scripts.add(result.script());
                for (Diagnostic diagnostic : result.diagnostics()) {
                    diagnostics.add(diagnostic);
                    report(diagnostic);
                }
            } catch (CharacterCodingException invalidEncoding) {
                Diagnostic diagnostic = Diagnostic.of(id, Pos.NONE, Diagnostic.Kind.RESOURCE,
                    "Unable to read the script (save the file as UTF-8): " + describeFailure(invalidEncoding));
                diagnostics.add(diagnostic);
                report(diagnostic);
            } catch (IOException unreadable) {
                Diagnostic diagnostic = Diagnostic.of(id, Pos.NONE, Diagnostic.Kind.RESOURCE,
                    "Unable to read the script: " + describeFailure(unreadable));
                diagnostics.add(diagnostic);
                report(diagnostic);
            } catch (DiagnosticException rejected) {
                diagnostics.add(rejected.diagnostic());
                report(rejected.diagnostic());
            } catch (RuntimeException | LinkageError unexpected) {
                Diagnostic diagnostic = Diagnostic.of(id, Pos.NONE, Diagnostic.Kind.RESOURCE,
                    "Unexpected failure while loading the script: " + describeFailure(unexpected));
                diagnostics.add(diagnostic);
                report(diagnostic);
            }
        }
        Loaded loaded = new Loaded(scripts, diagnostics, fingerprint(files));
        lastLoaded = loaded;
        return loaded;
    }

    /** 目录指纹：相对路径、大小与修改时间。用于热重载判断，不读取文件内容。 */
    private long fingerprint(List<Path> files) {
        long hash = EMPTY_FINGERPRINT;
        for (Path file : files) {
            hash = hash * 31 + idOf(file).hashCode();
            try {
                hash = hash * 31 + Files.size(file);
                hash = hash * 31 + Files.getLastModifiedTime(file).toMillis();
            } catch (IOException ignored) {
                hash = hash * 31 + 7;
            }
        }
        return hash;
    }

    private ScanResult scanScripts(boolean warnOnOverflow) {
        if (Files.notExists(directory)) {
            return new ScanResult(List.of(), null);
        }
        try (Stream<Path> stream = walker.walk(directory, MAX_DEPTH)) {
            List<Path> matched = stream
                .filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".bsza"))
                .sorted(Comparator.comparing(this::idOf))
                .toList();
            if (matched.size() > MAX_SCRIPTS) {
                if (warnOnOverflow) {
                    Log.warn("Found {0} automation scripts in {1}; only the first {2} scripts will be loaded",
                        matched.size(), directory, MAX_SCRIPTS);
                }
                return new ScanResult(matched.subList(0, MAX_SCRIPTS), null);
            }
            return new ScanResult(matched, null);
        } catch (IOException | UncheckedIOException failure) {
            Throwable cause = failure instanceof UncheckedIOException unchecked && unchecked.getCause() != null
                ? unchecked.getCause()
                : failure;
            Log.error("Unable to scan the automation directory " + directory + ": " + describeFailure(cause), cause);
            return new ScanResult(List.of(), cause);
        }
    }

    private String idOf(Path file) {
        return directory.relativize(file).toString().replace('\\', '/');
    }

    private static String describeFailure(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return failure.getClass().getSimpleName() + ": " + message;
    }

    /** 首次运行时释放使用说明与默认模板；已存在的文件保持不变。 */
    private void releaseTemplates() {
        release("README.md");
        release("default.bsza.example");
    }

    private void release(String name) {
        Path target = directory.resolve(name);
        if (Files.exists(target)) return;
        String resource = TEMPLATE_ROOT + name;
        try (InputStream in = ScriptLoader.class.getResourceAsStream(resource)) {
            if (in == null) {
                Log.warn("Bundled automation template is missing: " + resource);
                return;
            }
            Path parent = target.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            Log.info("Released the default automation file {0}", target);
        } catch (IOException failure) {
            Log.warn("Unable to release the default automation file {0}: {1}", target,
                describeFailure(failure));
        }
    }

    private void report(Diagnostic diagnostic) {
        // 规范要求的三行格式；宿主的日志通道会把它压成一行。
        Log.error(diagnostic.format());
    }
}
