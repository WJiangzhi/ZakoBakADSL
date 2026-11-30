// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.script;

import io.github.wjiangzhi.zakobakadsl.diag.Diagnostic;
import io.github.wjiangzhi.zakobakadsl.diag.DiagnosticException;
import io.github.wjiangzhi.zakobakadsl.lang.Lexer;
import io.github.wjiangzhi.zakobakadsl.lang.Parser;
import io.github.wjiangzhi.zakobakadsl.lang.Token;
import io.github.wjiangzhi.zakobakadsl.lang.ast.Nodes;
import io.github.wjiangzhi.zakobakadsl.lang.check.Checker;
import io.github.wjiangzhi.zakobakadsl.model.CompiledScript;

import java.nio.file.Path;
import java.util.List;

/**
 * 编译流水线：源码 → 词法 → 语法 → 语义检查。
 *
 * <p>不生成字节码，也不引用任何脚本运行时：AST 直接由解释器求值，
 * 加载阶段完成全部静态校验，运行期只做纯粹的条件判断。
 */
public final class ScriptCompiler {
    private ScriptCompiler() {}

    /**
     * 编译一个脚本。
     *
     * @throws DiagnosticException 词法或语法错误；语义问题以返回值中的诊断表示
     */
    public static Checker.Result compile(String id, Path file, String source) {
        List<Token> tokens = new Lexer(id, source).tokenize();
        Nodes.Program program = new Parser(id, tokens).parseProgram();
        return new Checker(id, file).check(program);
    }

    /** 只有一个整体结果时使用该便捷方法：任何诊断都被视为编译失败。 */
    public static CompiledScript compileOrThrow(String id, Path file, String source) {
        Checker.Result result = compile(id, file, source);
        if (!result.diagnostics().isEmpty()) {
            Diagnostic first = result.diagnostics().get(0);
            throw new DiagnosticException(first);
        }
        return result.script();
    }

}
