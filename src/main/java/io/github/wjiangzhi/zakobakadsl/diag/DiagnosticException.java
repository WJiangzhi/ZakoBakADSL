// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.diag;

/**
 * 编译阶段的可报告错误。词法、语法、类型检查与注册校验统一抛出该异常，
 * 由装载器捕获并转换为 {@link Diagnostic}，单个脚本失败不影响其它脚本。
 */
public final class DiagnosticException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final transient Diagnostic diagnostic;

    public DiagnosticException(Diagnostic diagnostic) {
        super(diagnostic.message());
        this.diagnostic = diagnostic;
    }

    public DiagnosticException(String file, Pos pos, Diagnostic.Kind kind, String message) {
        this(Diagnostic.of(file, pos, kind, message));
    }

    public Diagnostic diagnostic() {
        return diagnostic;
    }
}
