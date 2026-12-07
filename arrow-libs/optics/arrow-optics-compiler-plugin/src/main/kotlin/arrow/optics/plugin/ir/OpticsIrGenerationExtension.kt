package arrow.optics.plugin.ir

import arrow.optics.plugin.DslKind
import arrow.optics.plugin.OpticKind
import arrow.optics.plugin.OpticsNames
import arrow.optics.plugin.fir.OpticsCompanionGenerator
import arrow.optics.plugin.fir.OpticsCopyGenerator
import arrow.optics.plugin.fir.OpticsDslGenerator
import org.jetbrains.kotlin.GeneratedDeclarationKey
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.compiler.plugin.devkit.finderForBuiltins as finderForBuiltinsDevKit
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irBranch
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irCallConstructor
import org.jetbrains.kotlin.ir.builders.irElseBranch
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetObjectValue
import org.jetbrains.kotlin.ir.builders.irImplicitCast
import org.jetbrains.kotlin.ir.builders.irIs
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irWhen
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrTypeParameter
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrClassifierSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.classifierOrNull
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.types.starProjectedType
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.companionObject
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.parentAsClass
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.ir.util.substitute
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

class OpticsIrGenerationExtension : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    val symbols = OpticsIrSymbols(pluginContext)
    moduleFragment.acceptChildrenVoid(OpticsBodyGenerator(pluginContext, symbols))
  }
}

/**
 * Resolved references to the `arrow.optics` API used inside generated bodies.
 *
 * Everything is resolved lazily: the symbols are only looked up the first time a generated optic
 * body is actually built, so applying the plugin to a module that does not depend on `arrow-optics`
 * (and therefore generates nothing) never forces resolution and never crashes (review §2.5).
 * Overloads are picked by their parameter types (review 3.1).
 */
class OpticsIrSymbols(private val ctx: IrPluginContext) {
  private val function1 get() = ctx.irBuiltIns.functionN(1).symbol
  private val function2 get() = ctx.irBuiltIns.functionN(2).symbol

  fun IrPluginContext.findFunctions(callableId: CallableId): Collection<IrSimpleFunctionSymbol> =
    finderForBuiltinsDevKit.findFunctions(callableId)

  fun IrPluginContext.findClass(classId: ClassId): IrClassSymbol? =
    finderForBuiltinsDevKit.findClass(classId)

  /** `PLens.Companion.invoke(get: (S) -> A, set: (S, B) -> T)`. */
  val lensInvoke: IrSimpleFunctionSymbol by lazy {
    ctx.findFunctions(OpticsNames.LENS_INVOKE).singleOrNull { it.regularParameterClassifiers() == listOf(function1, function2) }
      ?: missing(OpticsNames.LENS_INVOKE.toString())
  }

  /** `PIso.Companion.invoke(get: (S) -> A, reverseGet: (B) -> T)`. */
  val isoInvoke: IrSimpleFunctionSymbol by lazy {
    ctx.findFunctions(OpticsNames.ISO_INVOKE).singleOrNull { it.regularParameterClassifiers() == listOf(function1, function1) }
      ?: missing(OpticsNames.ISO_INVOKE.toString())
  }

  /** `PPrism.Companion.instanceOf<A, reified B : A>()`. */
  val prismInstanceOf: IrSimpleFunctionSymbol by lazy {
    ctx.findFunctions(OpticsNames.PRISM_INSTANCE_OF).singleOrNull {
      it.regularParameterClassifiers().isEmpty() && it.owner.typeParameters.size == 2 && it.owner.typeParameters[1].isReified
    } ?: missing(OpticsNames.PRISM_INSTANCE_OF.toString())
  }

  val pprismCompanion: IrClassSymbol by lazy { findClass(OpticsNames.PPRISM_COMPANION) }
  val plensCompanion: IrClassSymbol by lazy { findClass(OpticsNames.PLENS_COMPANION) }
  val pisoCompanion: IrClassSymbol by lazy { findClass(OpticsNames.PISO_COMPANION) }

  /** For each optic poly-interface, its `plus` composition operator (keyed by the receiver class). */
  val polyPlus: Map<IrClassSymbol, IrSimpleFunctionSymbol> by lazy {
    DslKind.entries.associate { kind ->
      val cls = findClass(OpticsNames.polyClassFor(kind))
      // `operator fun <C, D> plus(other: PSame<in A, out B, out C, in D>): PSame<S, T, C, D>`
      val plus = ctx.findFunctions(OpticsNames.plusFor(kind)).singleOrNull { it.regularParameterClassifiers() == listOf(cls) }
        ?: missing(OpticsNames.plusFor(kind).toString())
      cls to plus
    }
  }

  // COPY builder support.
  val copyClass: IrClassSymbol by lazy { findClass(OpticsNames.COPY) }

  /** `fun <A> A.copy(f: Copy<A>.() -> Unit): A`. */
  val arrowOpticsCopy: IrSimpleFunctionSymbol by lazy {
    ctx.findFunctions(OpticsNames.ARROW_OPTICS_COPY).singleOrNull { fn ->
      val receiver = fn.owner.parameters.singleOrNull { it.kind == IrParameterKind.ExtensionReceiver }
      receiver?.type?.classifierOrNull is IrTypeParameterSymbol && fn.regularParameterClassifiers() == listOf(function1)
    } ?: missing(OpticsNames.ARROW_OPTICS_COPY.toString())
  }

  private fun findClass(classId: ClassId): IrClassSymbol = ctx.findClass(classId) ?: missing(classId.asString())

  private fun IrSimpleFunctionSymbol.regularParameterClassifiers(): List<IrClassifierSymbol?> = owner.parameters.filter { it.kind == IrParameterKind.Regular }.map { it.type.classifierOrNull }

  // The FIR side does not generate anything without arrow-optics in the classpath, so this means an
  // incompatible arrow-optics version.
  private fun missing(what: String): Nothing = error("Arrow Optics plugin: cannot find '$what' in arrow-optics; is the arrow-optics version compatible with the plugin?")
}

private class OpticsBodyGenerator(
  private val ctx: IrPluginContext,
  private val symbols: OpticsIrSymbols,
) : IrVisitorVoid() {

  override fun visitElement(element: IrElement) {
    element.acceptChildrenVoid(this)
  }

  override fun visitProperty(declaration: IrProperty) {
    val getter = declaration.getter
    val key = keyOf(declaration.origin)
    if (getter != null && key != null) {
      // The getter gets a real body, so it must not be treated as a default accessor (the JVM backend
      // replaces calls to private default getters with field accesses, and there is no field).
      if (key == OpticsDslGenerator.Key || opticKindOf(key) != null) getter.origin = declaration.origin
      val kind = opticKindOf(key)
      when {
        kind != null -> {
          check(declaration.backingField == null) { "Generated optic ${declaration.name} must not have a backing field" }
          buildOpticBody(getter, kind, declaration.name)
        }

        key == OpticsDslGenerator.Key -> {
          check(declaration.backingField == null) { "Generated optic ${declaration.name} must not have a backing field" }
          buildDslBody(getter, declaration.name)
        }
      }
    }
    super.visitProperty(declaration)
  }

  override fun visitSimpleFunction(declaration: IrSimpleFunction) {
    if (declaration.correspondingPropertySymbol == null) {
      val key = keyOf(declaration.origin)
      val kind = key?.let(::opticKindOf)
      when {
        kind != null -> if (declaration.body == null) buildOpticBody(declaration, kind, declaration.name)

        // Generic sources get their DSL composition helpers as functions (see OpticsDslGenerator).
        key == OpticsDslGenerator.Key -> if (declaration.body == null) buildDslBody(declaration, declaration.name)

        // The copy member is created with a placeholder body (see OpticsCopyGenerator), so overwrite it.
        key == OpticsCopyGenerator.Key -> buildCopyBody(declaration)
      }
    }
    super.visitSimpleFunction(declaration)
  }

  private fun opticKindOf(key: GeneratedDeclarationKey): OpticKind? = when (key) {
    OpticsCompanionGenerator.LensKey -> OpticKind.LENS
    OpticsCompanionGenerator.IsoKey -> OpticKind.ISO
    OpticsCompanionGenerator.PrismKey -> OpticKind.PRISM
    else -> null
  }

  /** `{ this.copy { block(this, Source.Companion, this@copy) } }` for a generated `@optics.copy` member. */
  private fun buildCopyBody(copyFn: IrSimpleFunction) {
    val receiver = copyFn.parameters.first { it.kind == IrParameterKind.DispatchReceiver }
    val blockParam = copyFn.parameters.first { it.kind == IrParameterKind.Regular }
    val sourceType = receiver.type
    val source = sourceType.classOrNull?.owner ?: error("Arrow Optics plugin: the receiver of the generated copy is not a class")
    val companion = source.companionObject() ?: error("Arrow Optics plugin: no companion object in ${source.name} for the generated copy")
    val copyType = symbols.copyClass.typeWith(sourceType)
    val unit = ctx.irBuiltIns.unitType
    val function3Invoke = ctx.irBuiltIns.functionN(3).functions.first { it.name.asString() == "invoke" }.symbol

    copyFn.body = DeclarationIrBuilder(ctx, copyFn.symbol).irBlockBody {
      val lambda = ctx.buildLambda(copyFn, listOf(copyType), unit) { [copyReceiver] ->
        val invoke = irCall(function3Invoke, unit)
        invoke.setDispatch(irGet(blockParam))
        invoke.setRegular(0, irGet(copyReceiver))
        invoke.setRegular(1, irGetObjectValue(companion.defaultType, companion.symbol))
        invoke.setRegular(2, irGet(receiver))
        +invoke
      }
      val call = irCall(symbols.arrowOpticsCopy, sourceType, listOf(sourceType))
      call.setExtension(irGet(receiver))
      call.setRegular(0, lambda)
      +irReturn(call)
    }
  }

  private fun keyOf(origin: IrDeclarationOrigin): GeneratedDeclarationKey? = (origin as? IrDeclarationOrigin.GeneratedByPlugin)?.pluginKey

  /** Fill in the body of a generated companion optic ([opticFn] is the property getter or the standalone function). */
  private fun buildOpticBody(opticFn: IrSimpleFunction, kind: OpticKind, opticName: Name) {
    val source = opticFn.parentAsClass.parentAsClass
    val rt = opticFn.returnType as IrSimpleType
    val sourceType = rt.arguments[0].typeOrNull ?: error("Optic $opticName has a star-projected source type")
    val focusType = rt.arguments[2].typeOrNull ?: error("Optic $opticName has a star-projected focus type")
    val ctorTypeArgs = opticFn.typeParameters.map { it.defaultType }

    opticFn.body = DeclarationIrBuilder(ctx, opticFn.symbol).irBlockBody {
      val expr = when (kind) {
        OpticKind.LENS -> buildLens(opticFn, source, sourceType, focusType, opticName, ctorTypeArgs)
        OpticKind.ISO -> buildIso(opticFn, source, sourceType, focusType, opticName, ctorTypeArgs)
        OpticKind.PRISM -> buildPrism(sourceType, focusType, opticFn.returnType)
      }
      +irReturn(expr)
    }
  }

  /**
   * `this + Source.focus` for a generated DSL composition extension. [opticFn] is the property getter
   * (monomorphic source, whose base optic is a companion *property*) or the standalone function
   * (generic source, whose base optic is a companion *function* taking the source's type arguments).
   */
  private fun buildDslBody(opticFn: IrSimpleFunction, focusName: Name) {
    val receiver = opticFn.parameters.first { it.kind == IrParameterKind.ExtensionReceiver }
    val receiverType = receiver.type as IrSimpleType
    val outerClass = receiverType.classOrNull ?: dslError(focusName, "its receiver is not an optic")
    val plus = symbols.polyPlus[outerClass] ?: dslError(focusName, "there is no composition for ${outerClass.owner.name}")
    val sourceType = receiverType.arguments[2].typeOrNull ?: dslError(focusName, "its source type is star-projected")
    val source = sourceType.classOrNull?.owner ?: dslError(focusName, "its source is not a class")
    val focusType = (opticFn.returnType as IrSimpleType).arguments[2].typeOrNull ?: dslError(focusName, "its focus type is star-projected")
    val companion = source.companionObject() ?: dslError(focusName, "${source.name} has no companion object")

    // The base optic is a companion *property* for a monomorphic source and a companion *function*
    // (taking the source's type arguments) for a generic one. Detect which by looking it up, rather
    // than by the DSL helper's own type-parameter count: a prism helper for a non-generic subclass of
    // a *generic* sealed parent has only `__S` yet its base optic is still a function.
    // Only generated optics are considered, never a user member with the same name.
    val baseSymbol: IrSimpleFunctionSymbol
    val baseReturn: IrType
    val baseTypeArgs: List<IrType>
    val baseGetter = companion.properties.firstOrNull { it.name == focusName && isGeneratedOptic(it.origin) }?.getter
    if (baseGetter != null) {
      baseSymbol = baseGetter.symbol
      baseReturn = baseGetter.returnType
      baseTypeArgs = emptyList()
    } else {
      val baseFn = companion.functions.firstOrNull { it.name == focusName && isGeneratedOptic(it.origin) }
        ?: error("Arrow Optics plugin: no generated base optic '$focusName' in ${companion.name}")
      baseSymbol = baseFn.symbol
      baseReturn = (baseFn.returnType.classOrNull ?: dslError(focusName, "the base optic does not return an optic")).typeWith(sourceType, sourceType, focusType, focusType)
      baseTypeArgs = opticFn.typeParameters.dropLast(1).map { it.defaultType }
    }

    opticFn.body = DeclarationIrBuilder(ctx, opticFn.symbol).irBlockBody {
      val base = irCall(baseSymbol, baseReturn, baseTypeArgs)
      base.setDispatch(irGetObjectValue(companion.defaultType, companion.symbol))
      val composed = irCall(plus, opticFn.returnType, listOf(focusType, focusType))
      composed.setDispatch(irGet(receiver))
      composed.setRegular(0, base)
      +irReturn(composed)
    }
  }

  private fun dslError(focusName: Name, reason: String): Nothing = error("Arrow Optics plugin: cannot build the DSL extension '$focusName': $reason")

  private fun isGeneratedOptic(origin: IrDeclarationOrigin): Boolean = keyOf(origin) in OpticsCompanionGenerator.opticKeys

  private fun IrBuilderWithScope.buildPrism(
    sourceType: IrType,
    focusType: IrType,
    returnType: IrType,
  ): IrExpression {
    val call = irCall(symbols.prismInstanceOf, returnType, listOf(sourceType, focusType))
    call.setDispatch(irGetObjectValue(symbols.pprismCompanion.owner.defaultType, symbols.pprismCompanion))
    return call
  }

  private fun IrBuilderWithScope.buildLens(
    opticFn: IrSimpleFunction,
    source: IrClass,
    sourceType: IrType,
    focusType: IrType,
    fieldName: Name,
    ctorTypeArgs: List<IrType>,
  ): IrExpression {
    val getLambda = ctx.buildLambda(opticFn, listOf(sourceType), focusType) { [s] ->
      +irReturn(readComponent(source, fieldName, focusType, irGet(s)))
    }
    val setLambda = ctx.buildLambda(opticFn, listOf(sourceType, focusType), sourceType) { [s, v] ->
      val body = if (source.modality == Modality.SEALED) {
        sealedSet(source, sourceType, fieldName, s, v)
      } else {
        reconstruct(source, ctorTypeArgs, sourceType, { irGet(s) }, fieldName) { irGet(v) }
      }
      +irReturn(body)
    }
    val call = irCall(symbols.lensInvoke, opticFn.returnType, listOf(sourceType, sourceType, focusType, focusType))
    call.setDispatch(irGetObjectValue(symbols.plensCompanion.owner.defaultType, symbols.plensCompanion))
    call.setRegular(0, getLambda)
    call.setRegular(1, setLambda)
    return call
  }

  /**
   * `when (s) { is Sub1 -> Sub1(prop = v, ...); ... }` over a sealed hierarchy. A generic subclass is
   * tested as `Sub<*>` and rebuilt with the type arguments given by [subclassTypeArguments].
   */
  private fun IrBuilderWithScope.sealedSet(
    source: IrClass,
    sourceType: IrType,
    fieldName: Name,
    instance: IrValueParameter,
    value: IrValueParameter,
  ): IrExpression {
    val branches = source.sealedSubclasses.map { subSymbol ->
      val sub = subSymbol.owner
      val subTypeArgs = subclassTypeArguments(sub, source, sourceType)
      val subType = subSymbol.typeWith(subTypeArgs)
      irBranch(
        irIs(irGet(instance), subSymbol.starProjectedType),
        // A fresh `instance as Sub` is built for every field read, so no IR node is shared.
        reconstruct(sub, subTypeArgs, subType, { irImplicitCast(irGet(instance), subType) }, fieldName) { irGet(value) },
      )
    } + irElseBranch(irCall(ctx.irBuiltIns.noWhenBranchMatchedExceptionSymbol))
    return irWhen(sourceType, branches)
  }

  /**
   * Type arguments to rebuild [sub] at, when the parent is used at [sourceType]. A type parameter of
   * [sub] that it forwards to the parent (`Full<B> : Box<B>`) takes the corresponding argument of
   * [sourceType]; the others are not determined by the parent, so they are erased to their upper bounds.
   */
  private fun subclassTypeArguments(sub: IrClass, parent: IrClass, sourceType: IrType): List<IrType> {
    val supertype = sub.superTypes.firstOrNull { it.classOrNull == parent.symbol } as? IrSimpleType
    val sourceArguments = (sourceType as? IrSimpleType)?.arguments.orEmpty()
    val forwarded = mutableMapOf<IrTypeParameterSymbol, IrType>()
    supertype?.arguments?.forEachIndexed { i, argument ->
      val type = argument.typeOrNull ?: return@forEachIndexed
      val parameter = type.classifierOrNull as? IrTypeParameterSymbol ?: return@forEachIndexed
      val actual = sourceArguments.getOrNull(i)?.typeOrNull ?: return@forEachIndexed
      if (parameter.owner.parent == sub && !type.isMarkedNullable()) forwarded.putIfAbsent(parameter, actual)
    }
    return sub.typeParameters.map { forwarded[it.symbol] ?: erasedArgument(it) }
  }

  /** The erasure of [typeParameter]: its first upper bound, star-projected, or `Any?`. */
  private fun erasedArgument(typeParameter: IrTypeParameter, seen: Set<IrTypeParameter> = emptySet()): IrType {
    val bound = typeParameter.superTypes.firstOrNull() ?: return ctx.irBuiltIns.anyNType
    val erased = when (val classifier = bound.classifierOrNull) {
      is IrClassSymbol -> classifier.starProjectedType
      is IrTypeParameterSymbol -> if (classifier.owner in seen) ctx.irBuiltIns.anyNType else erasedArgument(classifier.owner, seen + typeParameter)
      else -> ctx.irBuiltIns.anyNType
    }
    return if (bound.isMarkedNullable()) erased.makeNullable() else erased
  }

  private fun IrBuilderWithScope.buildIso(
    opticFn: IrSimpleFunction,
    source: IrClass,
    sourceType: IrType,
    focusType: IrType,
    fieldName: Name,
    ctorTypeArgs: List<IrType>,
  ): IrExpression {
    val getLambda = ctx.buildLambda(opticFn, listOf(sourceType), focusType) { [s] ->
      +irReturn(readComponent(source, fieldName, focusType, irGet(s)))
    }
    val reverseGetLambda = ctx.buildLambda(opticFn, listOf(focusType), sourceType) { [v] ->
      +irReturn(reconstruct(source, ctorTypeArgs, sourceType, { irGet(v) }, fieldName) { irGet(v) })
    }
    val call = irCall(symbols.isoInvoke, opticFn.returnType, listOf(sourceType, sourceType, focusType, focusType))
    call.setDispatch(irGetObjectValue(symbols.pisoCompanion.owner.defaultType, symbols.pisoCompanion))
    call.setRegular(0, getLambda)
    call.setRegular(1, reverseGetLambda)
    return call
  }

  /** `instance.field` via the property getter; [instance] must produce a fresh expression. */
  private fun IrBuilderWithScope.readComponent(
    source: IrClass,
    fieldName: Name,
    focusType: IrType,
    instance: IrExpression,
  ): IrExpression {
    // skip member extension properties with the same name (`val Int.id`), they are not components
    val getter = source.properties.firstOrNull { it.name == fieldName && it.getter?.parameters?.none { p -> p.kind == IrParameterKind.ExtensionReceiver } != false }?.getter
      ?: error("Arrow Optics plugin: no property '$fieldName' with a getter in ${source.name}")
    val call = irCall(getter.symbol, focusType)
    call.setDispatch(instance)
    return call
  }

  /**
   * Reconstruct [source] via its primary constructor, replacing [overrideName] with [overrideValue].
   * [typeArgs] are the type arguments of the constructed class and [resultType] the resulting type;
   * the types of the sibling components are substituted accordingly (review 1.2).
   * [instance] and [overrideValue] are *factories* that must produce a fresh IR node on every call, so
   * that reading several sibling components never shares the same IR node (which would break IR
   * invariants — see review §2.1).
   */
  private fun IrBuilderWithScope.reconstruct(
    source: IrClass,
    typeArgs: List<IrType>,
    resultType: IrType,
    instance: () -> IrExpression,
    overrideName: Name,
    overrideValue: () -> IrExpression,
  ): IrExpression {
    val ctor = source.primaryConstructor ?: error("Arrow Optics plugin: ${source.name} has no primary constructor")
    val substitution = source.typeParameters.map { it.symbol }.zip(typeArgs).toMap()
    val call = irCallConstructor(ctor.symbol, typeArgs)
    call.type = resultType
    ctor.parameters.filter { it.kind == IrParameterKind.Regular }.forEach { param ->
      val arg = if (param.name == overrideName) {
        overrideValue()
      } else {
        readComponent(source, param.name, param.type.substitute(substitution), instance())
      }
      call.arguments[param] = arg
    }
    return call
  }
}
