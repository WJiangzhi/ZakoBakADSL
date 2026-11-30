// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.testing;

import io.github.wjiangzhi.zakobakadsl.config.AdslConfig;
import io.github.wjiangzhi.zakobakadsl.diag.Diagnostic;
import io.github.wjiangzhi.zakobakadsl.diag.DiagnosticException;
import io.github.wjiangzhi.zakobakadsl.lang.check.Checker;
import io.github.wjiangzhi.zakobakadsl.model.CompiledScript;
import io.github.wjiangzhi.zakobakadsl.script.ScriptCompiler;

import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 测试共用的编译与配置构造。 */
public final class Fixtures {
    private Fixtures() {}

    public static Checker.Result compile(String source) {
        return ScriptCompiler.compile("test.bsza", Path.of("test.bsza"), source);
    }

    /** 编译并返回全部诊断；语法错误也折算成诊断返回。 */
    public static List<Diagnostic> diagnostics(String source) {
        try {
            return ScriptCompiler.compile("test.bsza", Path.of("test.bsza"), source).diagnostics();
        } catch (DiagnosticException rejected) {
            return List.of(rejected.diagnostic());
        }
    }

    public static CompiledScript script(String source) {
        Checker.Result result = diagnosticsOf(source);
        assertTrue(result.diagnostics().isEmpty(), () -> "expected a clean compile, got " + result.diagnostics());
        return result.script();
    }

    private static Checker.Result diagnosticsOf(String source) {
        try {
            return ScriptCompiler.compile("test.bsza", Path.of("test.bsza"), source);
        } catch (DiagnosticException rejected) {
            throw new AssertionError("unexpected syntax error: " + rejected.diagnostic().format(), rejected);
        }
    }

    public static AdslConfig config(ZoneId zone, Path home) {
        return new AdslConfig(true, zone, home, home.resolve("config.yml"), home.resolve("automation"),
            home.resolve("state.txt"), 500, true, "", "", "world", 8, 60, true, false, false, 5, "");
    }

    public static AdslConfig withGuard(AdslConfig base, int maxTriggers, int windowSeconds) {
        return new AdslConfig(base.enabled(), base.zone(), base.home(), base.configFile(), base.directory(),
            base.stateFile(), base.tickMillis(), base.catchUp(), base.messagePrefix(), base.repository(),
            base.source(), maxTriggers, windowSeconds, base.guardSuspend(), base.persistenceEnabled(),
            base.hotReload(), base.hotReloadSeconds(), base.slpFallback());
    }

    public static AdslConfig withPersistence(AdslConfig base, boolean persistenceEnabled) {
        return new AdslConfig(base.enabled(), base.zone(), base.home(), base.configFile(), base.directory(),
            base.stateFile(), base.tickMillis(), base.catchUp(), base.messagePrefix(), base.repository(),
            base.source(), base.guardMaxTriggers(), base.guardWindowSeconds(), base.guardSuspend(),
            persistenceEnabled, base.hotReload(), base.hotReloadSeconds(), base.slpFallback());
    }
}
