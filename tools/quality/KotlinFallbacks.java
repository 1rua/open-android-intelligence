import io.gitlab.arturbosch.detekt.core.config.YamlConfig;
import io.gitlab.arturbosch.detekt.rules.complexity.LongMethod;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import org.jetbrains.kotlin.com.intellij.openapi.editor.Document;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange;
import org.jetbrains.kotlin.com.intellij.openapi.util.text.StringUtil;
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement;
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.lexer.KtTokens;
import org.jetbrains.kotlin.psi.KtAnnotationEntry;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtConstantExpression;
import org.jetbrains.kotlin.psi.KtExpression;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtLambdaExpression;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;
import org.jetbrains.kotlin.psi.KtPsiFactory;
import org.jetbrains.kotlin.psi.KtPsiUtil;
import org.jetbrains.kotlin.psi.KtQualifiedExpression;
import org.jetbrains.kotlin.psi.KtStringTemplateExpression;
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid;
import org.jetbrains.kotlin.psi.KtTypeReference;
import org.jetbrains.kotlin.psi.KtUnaryExpression;
import org.jetbrains.kotlin.resolve.BindingContext;

class KotlinFallbacks {
    private static final Set<String> EMPTY_FACTORIES = Set.of("emptyList", "emptyMap", "emptySet");
    private static final Set<String> SUPPRESSION_ANNOTATIONS = Set.of("Suppress", "SuppressWarnings");

    public static void main(String[] args) throws IOException {
        var paths = new String(System.in.readAllBytes(), StandardCharsets.UTF_8).split("\0");
        int threshold = Integer.parseInt(args[0]);
        var prepared = Path.of(args[1]);
        var config = new YamlConfig(Map.of("LongMethod", Map.of("active", true, "threshold", threshold)), "complexity");
        var lengthRule = new LongMethod(config);
        var lifetime = Disposer.newDisposable();
        try {
            // 使用 Detekt 已携带的编译器语法树，无需编译项目或加载项目依赖。
            var environment = KotlinCoreEnvironment.createForProduction(
                lifetime, new CompilerConfiguration(), EnvironmentConfigFiles.JVM_CONFIG_FILES
            );
            var factory = new KtPsiFactory(environment.getProject(), false);
            for (int index = 0; index < paths.length; index++) {
                inspect(factory, lengthRule, Path.of(paths[index]), prepared, index);
            }
        } finally {
            Disposer.dispose(lifetime);
        }
    }

    private static void inspect(KtPsiFactory factory, LongMethod lengthRule, Path path, Path prepared, int index)
        throws IOException {
        // 统一换行供解析器计算行号，不修改源码快照。
        var source = StringUtil.convertLineSeparators(Files.readString(path));
        var file = factory.createFile(path.getFileName().toString(), source);
        if (reportSyntax(file, index)) {
            return;
        }
        var detektFile = source.contains("Suppress") ? withoutSuppressions(factory, file) : file;
        var destination = prepared.resolve(path);
        Files.createDirectories(destination.getParent());
        if (detektFile == file) {
            Files.copy(path, destination);
        } else {
            Files.writeString(destination, detektFile.getText());
        }
        reportLength(lengthRule, detektFile, index);
        if (source.contains("getOrDefault") || source.contains("getOrElse")) {
            reportFallbacks(file, index);
        }
    }

    private static void reportFallbacks(KtFile file, int index) {
        var document = file.getViewProvider().getDocument();
        file.accept(new KtTreeVisitorVoid() {
            @Override
            public void visitQualifiedExpression(KtQualifiedExpression expression) {
                reportFallback(expression, document, index);
                super.visitQualifiedExpression(expression);
            }
        });
    }

    private static boolean reportSyntax(KtFile file, int index) {
        var document = file.getViewProvider().getDocument();
        var errors = PsiTreeUtil.findChildrenOfType(file, PsiErrorElement.class);
        for (var error : errors) {
            int line = document.getLineNumber(error.getTextOffset()) + 1;
            report(index, "syntax", line, 0, error.getErrorDescription());
        }
        return !errors.isEmpty();
    }

    private static void reportLength(LongMethod rule, KtFile file, int index) {
        rule.visitFile(file, BindingContext.EMPTY, null);
        for (var finding : rule.getFindings()) {
            int line = finding.getEntity().getLocation().getSource().getLine();
            report(index, finding.getId(), line, 0, finding.getMessage());
        }
    }

    private static KtFile withoutSuppressions(KtPsiFactory factory, KtFile file) {
        var ranges = PsiTreeUtil.findChildrenOfType(file, KtAnnotationEntry.class).stream()
            .map(KtAnnotationEntry::getTypeReference)
            .filter(type -> type != null && SUPPRESSION_ANNOTATIONS.contains(type.getText()))
            .map(KtTypeReference::getTextRange)
            .sorted(Comparator.comparingInt(TextRange::getStartOffset).reversed())
            .toList();
        if (ranges.isEmpty()) {
            return file;
        }
        var source = new StringBuilder(file.getText());
        // Detekt 1.23.8 按注解名原文判断豁免。反引号保留 Kotlin 引用、参数和行号。
        for (var range : ranges) {
            source.insert(range.getEndOffset(), '`').insert(range.getStartOffset(), '`');
        }
        return factory.createFile(file.getName(), source.toString());
    }

    private static void report(int index, String rule, int start, int end, String message) {
        // 文件按入参顺序编号，路径中的字符不进入诊断分隔协议。
        var text = StringUtil.convertLineSeparators(message).replace('\n', ' ');
        System.out.printf("%d\t%s\t%d\t%d\t%s%n", index, rule, start, end, text);
    }

    private static void reportFallback(KtQualifiedExpression expression, Document document, int index) {
        var call = expression.getSelectorExpression();
        if (!(call instanceof KtCallExpression fallback)) {
            return;
        }
        if (!usesPlainDefault(fallback) || !isUnhandledResult(expression.getReceiverExpression())) {
            return;
        }
        int start = document.getLineNumber(fallback.getTextOffset()) + 1;
        int end = document.getLineNumber(fallback.getTextRange().getEndOffset() - 1) + 1;
        report(index, "silent-except", start, end, "异常结果直接转换为默认值会丢失失败原因");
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
