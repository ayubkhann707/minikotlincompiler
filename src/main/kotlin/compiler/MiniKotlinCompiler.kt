package org.example.compiler

import MiniKotlinBaseVisitor
import MiniKotlinParser

class MiniKotlinCompiler : MiniKotlinBaseVisitor<String>() {

    private var nextArgId = 0
    private fun nextArg() = "arg${nextArgId++}"
    private val variableReplacements = mutableMapOf<String, String>()

    fun compile(program: MiniKotlinParser.ProgramContext, className: String = "MiniProgram"): String {
        nextArgId = 0
        val functions = visit(program)
        return """
            public class $className {
                $functions
            }
        """.trimIndent()
    }

    override fun visitProgram(ctx: MiniKotlinParser.ProgramContext): String {
        return ctx.functionDeclaration().joinToString("\n\n") { visit(it) }
    }

    override fun visitFunctionDeclaration(ctx: MiniKotlinParser.FunctionDeclarationContext): String {
        variableReplacements.clear()
        val name = ctx.IDENTIFIER().text
        val paramsList = ctx.parameterList()?.parameter() ?: emptyList()
        val javaParams = paramsList.joinToString(", ") {
            "${visitType(it.type())} _${it.IDENTIFIER().text}_param"
        }
        val returnType = visitType(ctx.type())

        val paramInits = paramsList.joinToString("\n") {
            val pName = it.IDENTIFIER().text
            val pType = visitType(it.type())
            variableReplacements[pName] = "$pName[0]"
            "$pType[] $pName = new $pType[]{ _${pName}_param };"
        }

        val javaParamsStr = if (javaParams.isNotEmpty()) "$javaParams, " else ""

        val body = visitBlock(ctx.block(), "__continuation.accept(null); return;")

        val method = """
            public static void $name(${javaParamsStr}Continuation<$returnType> __continuation) {
                $paramInits
                $body
            }
        """.trimIndent()

        return if (name == "main") {
            """
                $method

                public static void main(String[] args) {
                    main((arg0) -> { });
                }
            """.trimIndent()
        } else {
            method
        }
    }

    override fun visitType(ctx: MiniKotlinParser.TypeContext): String {
        return when (ctx.text) {
            "Int" -> "Integer"
            "Boolean" -> "Boolean"
            "String" -> "String"
            "Unit" -> "Void"
            else -> "Object"
        }
    }

    private fun visitBlock(ctx: MiniKotlinParser.BlockContext, continuation: String): String {
        val oldReplacements = variableReplacements.toMap()
        val result = translateStatements(ctx.statement(), continuation)
        variableReplacements.clear()
        variableReplacements.putAll(oldReplacements)
        return result
    }

    private fun translateStatements(statements: List<MiniKotlinParser.StatementContext>, terminalContinuation: String): String {
        if (statements.isEmpty()) {
            return terminalContinuation
        }
        val first = statements[0]
        val rest = statements.drop(1)

        if (first.returnStatement() != null) {
            val returnExpr = first.returnStatement().expression()
            return if (returnExpr != null) {
                translateExpression(returnExpr) { value ->
                    "__continuation.accept($value); return;"
                }
            } else {
                "__continuation.accept(null); return;"
            }
        }

        val nextCode = { _: String -> translateStatements(rest, terminalContinuation) }

        return when {
            first.variableDeclaration() != null -> {
                val decl = first.variableDeclaration()
                val name = decl.IDENTIFIER().text
                val type = visitType(decl.type())
                translateExpression(decl.expression()) { value ->
                    variableReplacements[name] = "$name[0]"
                    "$type[] $name = new $type[]{ $value };\n" + nextCode("")
                }
            }
            first.variableAssignment() != null -> {
                val assign = first.variableAssignment()
                val name = assign.IDENTIFIER().text
                val target = variableReplacements[name] ?: name
                translateExpression(assign.expression()) { value ->
                    "$target = $value;\n" + nextCode("")
                }
            }
            first.ifStatement() != null -> {
                val ifStmt = first.ifStatement()
                translateExpression(ifStmt.expression()) { cond ->
                    val thenBlock = visitBlock(ifStmt.block(0), nextCode(""))
                    val elseBlock = if (ifStmt.block().size > 1) {
                        visitBlock(ifStmt.block(1), nextCode(""))
                    } else {
                        nextCode("")
                    }
                    "if ($cond) {\n$thenBlock\n} else {\n$elseBlock\n}"
                }
            }
            first.whileStatement() != null -> {
                val whileStmt = first.whileStatement()
                """
                new Object() {
                    void run() {
                        ${translateExpression(whileStmt.expression()) { cond ->
                            """
                            if ($cond) {
                                ${visitBlock(whileStmt.block(), "run();")}
                            } else {
                                ${nextCode("")}
                            }
                            """.trimIndent()
                        }}
                    }
                }.run();
                """.trimIndent()
            }
            first.expression() != null -> {
                translateExpression(first.expression()) { nextCode("") }
            }
            else -> nextCode("")
        }
    }

    private fun translateExpression(ctx: MiniKotlinParser.ExpressionContext, continuation: (String) -> String): String {
        return when (ctx) {
            is MiniKotlinParser.PrimaryExprContext -> translatePrimary(ctx.primary(), continuation)
            is MiniKotlinParser.FunctionCallExprContext -> {
                val name = ctx.IDENTIFIER().text
                val args = ctx.argumentList()?.expression() ?: emptyList()
                translateExpressions(args) { argValues ->
                    val argStr = argValues.joinToString(", ")
                    val resVar = nextArg()
                    val nextCode = continuation(resVar)
                    if (name == "println") {
                        "Prelude.println($argStr, ($resVar) -> {\n$nextCode\n});"
                    } else {
                        val callArgs = if (argStr.isNotEmpty()) "$argStr, " else ""
                        "$name(${callArgs}($resVar) -> {\n$nextCode\n});"
                    }
                }
            }
            is MiniKotlinParser.AddSubExprContext -> {
                translateExpression(ctx.expression(0)) { left ->
                    translateExpression(ctx.expression(1)) { right ->
                        continuation("($left ${ctx.getChild(1).text} $right)")
                    }
                }
            }
            is MiniKotlinParser.MulDivExprContext -> {
                translateExpression(ctx.expression(0)) { left ->
                    translateExpression(ctx.expression(1)) { right ->
                        continuation("($left ${ctx.getChild(1).text} $right)")
                    }
                }
            }
            is MiniKotlinParser.ComparisonExprContext -> {
                translateExpression(ctx.expression(0)) { left ->
                    translateExpression(ctx.expression(1)) { right ->
                        continuation("($left ${ctx.getChild(1).text} $right)")
                    }
                }
            }
            is MiniKotlinParser.EqualityExprContext -> {
                translateExpression(ctx.expression(0)) { left ->
                    translateExpression(ctx.expression(1)) { right ->
                        val op = ctx.getChild(1).text
                        if (op == "==") {
                            continuation("java.util.Objects.equals($left, $right)")
                        } else {
                            continuation("!java.util.Objects.equals($left, $right)")
                        }
                    }
                }
            }
            is MiniKotlinParser.AndExprContext -> {
                translateExpression(ctx.expression(0)) { left ->
                    val resVar = nextArg()
                    "if ($left) {\n" +
                        translateExpression(ctx.expression(1)) { right ->
                            continuation(right)
                        } +
                    "\n} else {\n" +
                        continuation("false") +
                    "\n}"
                }
            }
            is MiniKotlinParser.OrExprContext -> {
                translateExpression(ctx.expression(0)) { left ->
                    "if ($left) {\n" +
                        continuation("true") +
                    "\n} else {\n" +
                        translateExpression(ctx.expression(1)) { right ->
                            continuation(right)
                        } +
                    "\n}"
                }
            }
            is MiniKotlinParser.NotExprContext -> {
                translateExpression(ctx.expression()) { valStr ->
                    continuation("!($valStr)")
                }
            }
            else -> continuation(ctx.text)
        }
    }

    private fun translatePrimary(ctx: MiniKotlinParser.PrimaryContext, continuation: (String) -> String): String {
        return when (ctx) {
            is MiniKotlinParser.ParenExprContext -> translateExpression(ctx.expression(), continuation)
            is MiniKotlinParser.IdentifierExprContext -> continuation(variableReplacements[ctx.text] ?: ctx.text)
            else -> continuation(ctx.text)
        }
    }

    private fun translateExpressions(expressions: List<MiniKotlinParser.ExpressionContext>, continuation: (List<String>) -> String): String {
        if (expressions.isEmpty()) {
            return continuation(emptyList())
        }
        val first = expressions[0]
        val rest = expressions.drop(1)
        return translateExpression(first) { firstVal ->
            translateExpressions(rest) { restVals ->
                continuation(listOf(firstVal) + restVals)
            }
        }
    }
}
