import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import org.jetbrains.kotlin.com.intellij.openapi.editor.Document;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.com.intellij.openapi.util.text.StringUtil;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.lexer.KtTokens;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtConstantExpression;
import org.jetbrains.kotlin.psi.KtExpression;
import org.jetbrains.kotlin.psi.KtLambdaExpression;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;
import org.jetbrains.kotlin.psi.KtPsiFactory;
import org.jetbrains.kotlin.psi.KtPsiUtil;
import org.jetbrains.kotlin.psi.KtQualifiedExpression;
import org.jetbrains.kotlin.psi.KtStringTemplateExpression;
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid;
import org.jetbrains.kotlin.psi.KtUnaryExpression;

class KotlinFallbacks {
    private static final Set<String> EMPTY_FACTORIES = Set.of("emptyList", "emptyMap", "emptySet");

    public static void main(String[] paths) throws IOException {
        var lifetime = Disposer.newDisposable();
        try {
            // 使用 Detekt 已携带的编译器语法树，无需编译项目或加载项目依赖。
            var environment = KotlinCoreEnvironment.createForProduction(
                lifetime, new CompilerConfiguration(), EnvironmentConfigFiles.JVM_CONFIG_FILES
            );
            var factory = new KtPsiFactory(environment.getProject(), false);
            for (int index = 0; index < paths.length; index++) {
                inspect(factory, Path.of(paths[index]), index);
            }
        } finally {
            Disposer.dispose(lifetime);
        }
    }

    private static void inspect(KtPsiFactory factory, Path path, int index) throws IOException {
        // 统一换行供解析器计算行号，不修改源码快照。
        var source = StringUtil.convertLineSeparators(Files.readString(path));
        var file = factory.createFile(path.getFileName().toString(), source);
        var document = file.getViewProvider().getDocument();
        file.accept(new KtTreeVisitorVoid() {
            @Override
            public void visitQualifiedExpression(KtQualifiedExpression expression) {
                reportFallback(expression, document, index);
                super.visitQualifiedExpression(expression);
            }
        });
    }

    private static void reportFallback(KtQualifiedExpression expression, Document document, int index) {
        var call = expression.getSelectorExpression();
        if (!(call instanceof KtCallExpression fallback)) {
            return;
        }
        if (!usesPlainDefault(fallback) || !isUnhandledResult(expression.getReceiverExpression())) {
            return;
        }
        // 文件按入参顺序编号，避免诊断分隔符与路径中的字符冲突。
        int start = document.getLineNumber(fallback.getTextOffset()) + 1;
        int end = document.getLineNumber(fallback.getTextRange().getEndOffset() - 1) + 1;
        System.out.printf("%d %d %d%n", index, start, end);
    }

    private static boolean isUnhandledResult(KtExpression expression) {
        var receiver = KtPsiUtil.deparenthesize(expression);
        if (receiver instanceof KtCallExpression call) {
            return callName(call).equals("runCatching");
        }
        if (!(receiver instanceof KtQualifiedExpression qualified)
            || !(qualified.getSelectorExpression() instanceof KtCallExpression call)) {
            return false;
        }
        // 仅沿 Kotlin Result 保留原有失败的调用继续检查。
        return switch (callName(call)) {
            case "runCatching" -> true;
            case "map", "onSuccess" -> isUnhandledResult(qualified.getReceiverExpression());
            case "onFailure" -> hasEmptyCallback(call) && isUnhandledResult(qualified.getReceiverExpression());
            default -> false;
        };
    }

    private static boolean hasEmptyCallback(KtCallExpression call) {
        if (!(singleArgument(call) instanceof KtLambdaExpression lambda)) {
            return false;
        }
        var body = lambda.getBodyExpression();
        return body != null && body.getStatements().isEmpty();
    }

    private static boolean usesPlainDefault(KtCallExpression call) {
        return switch (callName(call)) {
            case "getOrDefault" -> isPlainDefault(singleArgument(call));
            case "getOrElse" -> lambdaReturnsPlainDefault(singleArgument(call));
            default -> false;
        };
    }

    private static KtExpression singleArgument(KtCallExpression call) {
        var arguments = call.getValueArguments();
        return arguments.size() == 1 ? KtPsiUtil.deparenthesize(arguments.get(0).getArgumentExpression()) : null;
    }

    private static boolean lambdaReturnsPlainDefault(KtExpression callback) {
        if (!(callback instanceof KtLambdaExpression lambda) || lambda.getBodyExpression() == null) {
            return false;
        }
        // 仅检查只有一个表达式的兜底，保留日志、重抛和显式失败结果。
        var statements = lambda.getBodyExpression().getStatements();
        return statements.size() == 1 && isPlainDefault(statements.get(0));
    }

    private static boolean isPlainDefault(KtExpression expression) {
        var value = KtPsiUtil.deparenthesize(expression);
        return value instanceof KtConstantExpression
            || value instanceof KtStringTemplateExpression text && text.getEntries().length == 0
            || value instanceof KtUnaryExpression unary && isSignedNumber(unary)
            || value instanceof KtCallExpression call && isEmptyFactory(call);
    }

    private static boolean isEmptyFactory(KtCallExpression call) {
        return EMPTY_FACTORIES.contains(callName(call)) && call.getValueArguments().isEmpty();
    }

    private static boolean isSignedNumber(KtUnaryExpression expression) {
        var operator = expression.getOperationToken();
        return (operator == KtTokens.PLUS || operator == KtTokens.MINUS)
            && expression.getBaseExpression() instanceof KtConstantExpression;
    }

    private static String callName(KtCallExpression call) {
        return call.getCalleeExpression() instanceof KtNameReferenceExpression name ? name.getReferencedName() : "";
    }
}
