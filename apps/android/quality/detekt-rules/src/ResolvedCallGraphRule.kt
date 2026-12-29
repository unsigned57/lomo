package com.lomo.detektrules

import dev.detekt.api.Config
import dev.detekt.api.RequiresAnalysisApi
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.resolution.KaCallableMemberCall
import org.jetbrains.kotlin.analysis.api.resolution.KaExplicitReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedClassSymbol
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.KtWhileExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Resolves each production call once for UI ownership and cross-module reachability. */
@OptIn(KaExperimentalApi::class)
internal class ResolvedCallGraphRule(config: Config) :
    LomoBaseRule(
        config,
        "Validate UI entry points and collect resolved calls for cross-module reachability.",
    ),
    RequiresAnalysisApi {
    private val edges = sortedSetOf<Pair<String, String>>(compareBy({ it.first }, { it.second }))
    private val references = sortedSetOf<Pair<String, String>>(compareBy({ it.first }, { it.second }))
    private val invokedParameters = sortedSetOf<String>()
    private val arguments = linkedSetOf<Triple<String, String, String>>()
    private val roots = sortedSetOf<String>()
    private val declarations = sortedSetOf<String>()
    private val classes = sortedSetOf<String>()

    override fun visitKtFile(file: KtFile) {
        if (!file.isProductionSource()) return
        edges.clear()
        references.clear()
        invokedParameters.clear()
        arguments.clear()
        roots.clear()
        declarations.clear()
        classes.clear()
        super.visitKtFile(file)
        val outputRoot = System.getenv("LOMO_SYMBOL_FACTS_DIR") ?: return
        val path = Path.of(file.path())
        val digest = sha256(Files.readAllBytes(path))
        val output = Path.of(outputRoot, sha256(file.path().toByteArray()) + ".json")
        Files.createDirectories(output.parent)
        val callbacks = arguments.joinToString(",") { (from, parameter, target) ->
            strings(listOf(from, parameter, target))
        }
        Files.writeString(
            output,
            """
            {
              "schema_version":4, "path":${quoted(file.path())}, "source_digest":${quoted(digest)},
              "declarations":${strings(declarations)}, "classes":${strings(classes)}, "roots":${strings(roots)},
              "edges":${pairs(edges)}, "references":${pairs(references)},
              "invoked_parameters":${strings(invokedParameters)}, "arguments":[$callbacks]
            }
            """.trimIndent(),
        )
        writeGeneratedDeclarations(file, Path.of(outputRoot))
    }

    /**
     * A class identity is an entry-point *candidate* only when the platform itself can
     * instantiate or dispatch to it — never a member identity. A subtype of a framework
     * host type (activity, service, receiver, worker, view model, widget, view,
     * fragment, provider) is platform-instantiable, so the rule emits it as a root;
     * the contract then demands instantiation evidence (manifest registration, a
     * construction edge, or a factory reference handed to a consumer) before the
     * candidate counts as an entry point. A declared subtype alone is declaration, not
     * instantiation.
     */
    override fun visitClassOrObject(classOrObject: KtClassOrObject) {
        super.visitClassOrObject(classOrObject)
        val fqn = classOrObject.fqName?.asString() ?: return
        classes.add(fqn)
        analyze(classOrObject) {
            val symbol = classOrObject.symbol as? KaNamedClassSymbol ?: return@analyze
            if (PLATFORM_HOST_SUPERTYPES.none { symbol.defaultType.isSubtypeOf(it) }) return@analyze
            // A concrete Android entry can inherit all its dispatch logic from a shared base.
            for (base in symbol.superTypes) {
                val parent = base.expandedSymbol?.classId?.asSingleFqName()?.asString() ?: continue
                if (parent.startsWith("com.lomo.")) edges.add(fqn to parent)
            }
            if (!classOrObject.hasModifier(KtTokens.ABSTRACT_KEYWORD) &&
                !classOrObject.hasModifier(KtTokens.SEALED_KEYWORD)
            ) {
                roots.add(fqn)
            }
        }
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        val id = identity(function)
        declarations.add(id)
        analyze(function) {
            function.symbol.allOverriddenSymbols.forEach { overridden ->
                val base = symbolIdentity(overridden) ?: return@forEach
                edges.add(base to id)
            }
        }
        holderIdentity(function)?.let { holder -> edges.add(holder to id) }
    }

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        if (property.isLocal) return
        val id = identity(property)
        declarations.add(id)
        holderIdentity(property)?.let { holder -> edges.add(holder to id) }
    }

    // Prune before descending so neither calls nor factory references in a dead branch
    // can make a platform entry point reachable. Unknown conditions retain both paths.
    override fun visitIfExpression(expression: KtIfExpression) {
        when (expression.condition?.evaluateBooleanConstant()) {
            true -> expression.then?.accept(this)
            false -> expression.`else`?.accept(this)
            null -> super.visitIfExpression(expression)
        }
    }

    override fun visitWhileExpression(expression: KtWhileExpression) {
        if (expression.condition?.evaluateBooleanConstant() != false) super.visitWhileExpression(expression)
    }

    override fun visitWhenExpression(expression: KtWhenExpression) {
        if (expression.subjectExpression != null) {
            super.visitWhenExpression(expression)
            return
        }
        for (entry in expression.entries) {
            val constant = entry.singleBooleanCondition()
            if (constant != false) entry.accept(this)
            if (constant == true || entry.isElse) break
        }
    }

    override fun visitBinaryExpression(expression: KtBinaryExpression) {
        val skipsRight = when (expression.operationToken) {
            KtTokens.ANDAND -> expression.left?.evaluateBooleanConstant() == false
            KtTokens.OROR -> expression.left?.evaluateBooleanConstant() == true
            else -> false
        }
        if (!skipsRight) super.visitBinaryExpression(expression)
    }

    override fun visitBlockExpression(expression: KtBlockExpression) {
        for (statement in expression.statements) {
            statement.accept(this)
            if (statement.isUnconditionalJump()) break
        }
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        record(expression)
    }

    override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
        super.visitSimpleNameExpression(expression)
        record(expression)
    }

    /** Only an invoked parameter can turn a function reference into a call. Constructors remain DI evidence. */
    override fun visitCallableReferenceExpression(expression: KtCallableReferenceExpression) {
        super.visitCallableReferenceExpression(expression)
        val argument = expression.getStrictParentOfType<KtValueArgument>() ?: return
        if (argument.getArgumentExpression() != expression) return
        val caller = enclosingIdentity(expression) ?: return
        analyze(expression) {
            val symbol = expression.resolveToCall()?.successfulCallOrNull<KaCallableMemberCall<*, *>>()
                ?.partiallyAppliedSymbol?.symbol ?: return@analyze
            val target = symbolIdentity(symbol) ?: return@analyze
            references.add(caller to target)
            if (symbol is KaConstructorSymbol) return@analyze
            val parent = argument.getStrictParentOfType<KtCallExpression>() ?: return@analyze
            val call = parent.resolveToCall()?.successfulCallOrNull<KaFunctionCall<*>>() ?: return@analyze
            val parameter = call.valueArgumentMapping[expression]?.symbol?.psi as? KtParameter ?: return@analyze
            arguments.add(Triple(caller, parameter.key(), target))
        }
    }

    private fun KtParameter.key(): String = "${containingKtFile.path()}#$textOffset"

    private fun record(expression: KtExpression) {
        val from = enclosingIdentity(expression) ?: return
        val target = analyze(expression) {
            val resolved = expression.resolveToCall()?.successfulCallOrNull<KaCallableMemberCall<*, *>>()
                ?.partiallyAppliedSymbol ?: return@analyze null
            if (expression is KtCallExpression && resolved.symbol.callableId?.callableName?.asString() == "invoke") {
                val receiver = (resolved.dispatchReceiver as? KaExplicitReceiverValue)?.expression
                val name = receiver as? KtNameReferenceExpression
                val parameter = name?.mainReference?.resolveToSymbol()?.psi as? KtParameter
                if (parameter != null &&
                    parameter.ownerFunction == expression.getStrictParentOfType<KtNamedFunction>()
                ) {
                    invokedParameters.add(parameter.key())
                }
            }
            symbolIdentity(resolved.symbol)
        } ?: return
        edges.add(from to target)
        if (expression is KtCallExpression) {
            val message = uiBoundaryViolation(from, target)
            if (message != null) reportElement(expression, message)
        }
    }

    private fun enclosingIdentity(element: org.jetbrains.kotlin.psi.KtElement): String? {
        val declaration = generateSequence(element.parent) { it.parent }
            .filterIsInstance<KtCallableDeclaration>()
            .firstOrNull { it is KtNamedFunction || (it is KtProperty && !it.isLocal) }
        return declaration?.let(::identity)
            ?: element.getStrictParentOfType<KtClassOrObject>()?.fqName?.asString()
    }

    /**
     * The node a callable is reachable through. Members of a named holder class edge to
     * the class identity (reachable while the holder is constructed); local and
     * anonymous declarations and members of anonymous objects edge to their enclosing
     * callable — the construction site itself. Top-level declarations have no holder.
     */
    private fun holderIdentity(declaration: KtCallableDeclaration): String? {
        val owner = declaration.getStrictParentOfType<KtClassOrObject>()
        val ownerFqn = if (declaration.parent is KtClassBody) owner?.fqName?.asString() else null
        return ownerFqn ?: enclosingIdentity(declaration)
    }

    private fun identity(declaration: KtCallableDeclaration): String = analyze(declaration) {
        val symbol = when (declaration) {
            is KtNamedFunction -> declaration.symbol
            is KtProperty -> declaration.symbol
            else -> null
        }
        symbol?.let(::symbolIdentity) ?: "${declaration.containingKtFile.path()}#${declaration.textOffset}"
    }

    private fun symbolIdentity(symbol: KaCallableSymbol): String? = if (symbol is KaConstructorSymbol) {
        symbol.containingClassId?.asSingleFqName()?.asString()
    } else {
        symbol.callableId?.asSingleFqName()?.asString()
    }

    private fun writeGeneratedDeclarations(file: KtFile, directory: Path) {
        val generatedSource = System.getenv("LOMO_BINDINGS_SOURCE") ?: return
        val destination = directory.resolve("generated.json")
        if (Files.exists(destination)) return
        val source = Path.of(generatedSource)
        val parsed = KtPsiFactory(file.project).createFile(Files.readString(source))
        val declarations = buildSet {
            parsed.collectDescendantsOfType<KtNamedFunction>()
                .filter { !it.hasModifier(KtTokens.PRIVATE_KEYWORD) }
                .mapNotNullTo(this) { it.fqName?.asString() }
            parsed.collectDescendantsOfType<KtClassOrObject>()
                .filter { !it.hasModifier(KtTokens.PRIVATE_KEYWORD) }
                .mapNotNullTo(this) { it.fqName?.asString() }
        }.toSortedSet()
        Files.writeString(
            destination,
            """{"schema_version":4,"path":${quoted(
                source.toString(),
            )},"source_digest":${quoted(
                sha256(Files.readAllBytes(source)),
            )},"declarations":${strings(declarations)}}""",
        )
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance(
        "SHA-256",
    ).digest(bytes).joinToString("") { "%02x".format(it) }
    private fun pairs(values: Collection<Pair<String, String>>): String =
        values.joinToString(",", "[", "]") { (from, to) -> strings(listOf(from, to)) }

    private fun strings(values: Collection<String>): String = values.joinToString(",", "[", "]", transform = ::quoted)
    private fun quoted(value: String): String = buildString {
        append('"')
        value.forEach { char ->
            when (char) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char < ' ') append("\\u%04x".format(char.code)) else append(char)
            }
        }
        append('"')
    }

    private companion object {
        /**
         * Framework types the platform itself instantiates or dispatches to. A holder
         * that resolves (transitively) to one of these is a graph entry point; anything
         * else must be constructed by reachable production code before its members count
         * as consumers. Deliberately excludes `AutoCloseable`, `Comparable`, function
         * types and other generic override bases.
         */
        val PLATFORM_HOST_SUPERTYPES = listOf(
            ClassId.fromString("android/app/Activity"),
            ClassId.fromString("android/app/Application"),
            ClassId.fromString("android/app/Service"),
            ClassId.fromString("android/content/BroadcastReceiver"),
            ClassId.fromString("android/content/ContentProvider"),
            ClassId.fromString("android/view/View"),
            ClassId.fromString("androidx/fragment/app/Fragment"),
            ClassId.fromString("androidx/work/ListenableWorker"),
            ClassId.fromString("androidx/lifecycle/ViewModel"),
            ClassId.fromString("androidx/glance/appwidget/GlanceAppWidget"),
        )
    }
}

private val sharedControls = setOf(
    "IconButton",
    "FilledIconButton",
    "FilledTonalIconButton",
    "OutlinedIconButton",
    "Button",
    "ElevatedButton",
    "FilledTonalButton",
    "OutlinedButton",
    "TextButton",
    "ModalBottomSheet",
)

private val motionFactories = setOf("tween", "spring", "SpringSpec", "keyframes")

private fun uiBoundaryViolation(caller: String, callee: String): String? {
    if (!callee.startsWith("androidx.compose.")) return null
    val name = callee.substringAfterLast('.')
    return when {
        name in sharedControls && callee == "androidx.compose.material3.$name" &&
            caller != "com.lomo.ui.component.common.Lomo$name" ->
            "Use a shared Lomo control for $name so pressed shapes and sheet behavior stay consistent."

        name in motionFactories && callee == "androidx.compose.animation.core.$name" &&
            !caller.startsWith("com.lomo.ui.theme.") &&
            caller != "com.lomo.ui.component.common.shimmerBrush" &&
            caller != "com.lomo.ui.component.common.SkeletonMemoItem" ->
            "Use the Lomo motion scheme instead of $name outside the theme and infinite shimmer."

        else -> null
    }
}
