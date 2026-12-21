package arrow.optics.plugin.fir

import arrow.optics.plugin.OpticKind
import arrow.optics.plugin.OpticsClassKind
import arrow.optics.plugin.OpticsNames
import arrow.optics.plugin.OpticsTargetKind
import arrow.optics.plugin.computeTargets
import arrow.optics.plugin.isUsableTopLevelVisibility
import arrow.optics.plugin.lowercaseFirst
import arrow.optics.plugin.memberVisibility
import arrow.optics.plugin.mostRestrictive
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.descriptors.Visibility
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.FirDeprecationInfo
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.getOwnDeprecation
import org.jetbrains.kotlin.fir.declarations.getSealedClassInheritors
import org.jetbrains.kotlin.fir.declarations.primaryConstructorIfAny
import org.jetbrains.kotlin.fir.declarations.processAllDeclarations
import org.jetbrains.kotlin.fir.declarations.resolvePhase
import org.jetbrains.kotlin.fir.declarations.utils.isCompanion
import org.jetbrains.kotlin.fir.declarations.utils.isData
import org.jetbrains.kotlin.fir.declarations.utils.isInlineOrValue
import org.jetbrains.kotlin.fir.declarations.utils.isLocal
import org.jetbrains.kotlin.fir.declarations.utils.visibility
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.expressions.FirAnnotationCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.packageFqName
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.resolve.lookupSuperTypes
import org.jetbrains.kotlin.fir.resolve.providers.firProvider
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.resolve.substitution.substitutorByMap
import org.jetbrains.kotlin.fir.resolve.toClassSymbol
import org.jetbrains.kotlin.fir.resolve.toTypeParameterSymbol
import org.jetbrains.kotlin.fir.scopes.impl.declaredMemberScope
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousInitializerSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirTypeParameterSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.symbols.lazyResolveToPhase
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeDefinitelyNotNullType
import org.jetbrains.kotlin.fir.types.ConeFlexibleType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeStarProjection
import org.jetbrains.kotlin.fir.types.ConeTypeParameterType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.FirUserTypeRef
import org.jetbrains.kotlin.fir.types.ProjectionKind
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.constructType
import org.jetbrains.kotlin.fir.types.contains
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.isNullableAny
import org.jetbrains.kotlin.fir.types.isSomeFunctionType
import org.jetbrains.kotlin.fir.types.type
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.types.Variance

/** A single base-optic focus discovered on the source class, as seen from FIR. */
data class FirFocus(
  val kind: OpticKind,
  val opticName: Name,
  /** The focus type as used for a *monomorphic* parent (field type for a lens, `Sub<*>` for a prism). */
  val focusType: ConeKotlinType?,
  /** For lenses/isos: the source component (constructor parameter / property) name. */
  val componentName: Name? = null,
  /** For prisms: the subclass symbol (used for generic parents, algo §6). */
  val subclass: FirClassSymbol<*>? = null,
  /** For prisms with a generic parent: the subclass's supertype, e.g. `Parent<String, C>`. */
  val refinedSource: ConeKotlinType? = null,
  /**
   * Visibility of the generated companion member: the most restrictive of the constructors,
   * properties and subclasses its body relies on (review 1.1, 2.2). Only meaningful once types are resolved.
   */
  val visibility: Visibility = Visibilities.Public,
  /**
   * The optic may not respect the type arguments (a sealed shared-property lens whose `set` rebuilds a
   * subclass at other arguments, or a prism whose subclass is not fully determined by its supertype),
   * so the optic requires opting into `PotentiallyUnsafeCovariantOptic`.
   */
  val potentiallyUnsafe: Boolean = false,
  /** `@RequiresOptIn` markers of the declaration the optic exposes (property or subclass), propagated to the optic. */
  val optInMarkers: List<ClassId> = emptyList(),
  /** Deprecation of the declaration the optic exposes, propagated to the optic. */
  val deprecation: FirDeprecationInfo? = null,
)

/** Reads `@optics`-annotated FIR class symbols and extracts the foci to generate. */
object FirOpticsExtractor {
  /**
   * The kind of [symbol]. Only reads flags that are available in the raw FIR (explicit modifiers and
   * the declared primary constructor), so it is safe to call before status resolution.
   */
  @OptIn(DirectDeclarationsAccess::class)
  fun classKind(symbol: FirRegularClassSymbol): OpticsClassKind {
    if (symbol.classKind != ClassKind.CLASS && symbol.classKind != ClassKind.INTERFACE) return OpticsClassKind.INELIGIBLE
    // local classes cannot have a companion object
    if (symbol.isLocal) return OpticsClassKind.INELIGIBLE
    return when {
      symbol.isData && symbol.classKind == ClassKind.CLASS -> OpticsClassKind.DATA

      symbol.isInlineOrValue && symbol.classKind == ClassKind.CLASS -> {
        // an iso needs exactly one field (multi-field value classes are ineligible)
        val ctor = symbol.declarationSymbols.filterIsInstance<FirConstructorSymbol>().firstOrNull { it.isPrimary }
        if (ctor?.valueParameterSymbols?.size == 1) OpticsClassKind.VALUE else OpticsClassKind.INELIGIBLE
      }

      symbol.rawStatus.modality == Modality.SEALED -> OpticsClassKind.SEALED

      else -> OpticsClassKind.INELIGIBLE
    }
  }

  /** Whether the `arrow-optics` runtime the generated code refers to is on the classpath. */
  fun runtimeAvailable(session: FirSession): Boolean = session.symbolProvider.getClassLikeSymbolByClassId(OpticsNames.PLENS) != null

  /**
   * Whether [symbol] has no companion object but declares a nested classifier named `Companion`, which
   * prevents generating one. Only reads raw FIR, so it is safe to call before status resolution.
   */
  @OptIn(DirectDeclarationsAccess::class)
  fun companionNameTaken(symbol: FirRegularClassSymbol): Boolean = symbol.declarationSymbols.any {
    it is FirClassLikeSymbol<*> && it.name == SpecialNames.DEFAULT_NAME_FOR_COMPANION_OBJECT &&
      !(it is FirRegularClassSymbol && it.isCompanion)
  }

  /**
   * Base optic foci to generate as companion members of [symbol], honouring the requested targets.
   *
   * When [resolveFocusTypes] is `false` the result is a superset used only for *names*. When it is
   * `true`, foci whose names clash with each other are dropped (none of them is generated, review 1.4).
   */
  fun foci(symbol: FirRegularClassSymbol, resolveFocusTypes: Boolean, session: FirSession): List<FirFocus> {
    val all = allFoci(symbol, resolveFocusTypes, session)
    if (!resolveFocusTypes) return all
    val clashing = clashingNames(all)
    val unsafeAllowed = unsafeMarkerAvailable(session)
    return all.filter { it.opticName !in clashing && (unsafeAllowed || !it.potentiallyUnsafe) }
  }

  /**
   * Whether `PotentiallyUnsafeCovariantOptic` is in the classpath (it is missing in older arrow-annotations).
   * Without it, potentially unsafe lenses are not generated, since they could not require an opt-in.
   */
  fun unsafeMarkerAvailable(session: FirSession): Boolean = session.symbolProvider.getClassLikeSymbolByClassId(OpticsNames.POTENTIALLY_UNSAFE_COVARIANT_OPTIC) != null

  /** All foci of [symbol], without removing clashing names. */
  fun allFoci(symbol: FirRegularClassSymbol, resolveFocusTypes: Boolean, session: FirSession): List<FirFocus> {
    val targets = effectiveTargets(symbol)
    val all = when (classKind(symbol)) {
      OpticsClassKind.DATA -> constructorFoci(symbol, session, OpticKind.LENS, resolveFocusTypes)
      OpticsClassKind.VALUE -> constructorFoci(symbol, session, OpticKind.ISO, resolveFocusTypes)
      OpticsClassKind.SEALED -> prismFoci(symbol, session, resolveFocusTypes) + sealedLensFoci(symbol, session, resolveFocusTypes)
      else -> emptyList()
    }
    return all.filter { targetOf(it.kind) in targets }
  }

  /**
   * Names of the members the user declared in [companion] (empty for a generated companion); optics
   * with those names are never generated (review 1.4).
   */
  @OptIn(DirectDeclarationsAccess::class)
  fun userMemberNames(companion: FirClassSymbol<*>?): Set<Name> {
    if (companion == null || keyOf(companion.origin) != null) return emptySet()
    return companion.declarationSymbols
      .filterIsInstance<FirCallableSymbol<*>>()
      .filter { keyOf(it.origin) == null }
      .mapNotNullTo(mutableSetOf()) { it.callableId?.callableName }
  }

  /**
   * Names of the members that [companion] inherits from its supertypes (other than `Any`). A generated
   * optic with one of those names would silently override (or clash with) the inherited member.
   * Requires resolved supertypes, so it must only be called during generation and checking.
   */
  fun inheritedMemberNames(companion: FirClassSymbol<*>?, session: FirSession): Set<Name> {
    if (companion == null || keyOf(companion.origin) != null) return emptySet()
    return lookupSuperTypes(companion, lookupInterfaces = true, deep = true, useSiteSession = session)
      .filter { it.lookupTag.classId != StandardClassIds.Any }
      .mapNotNull { it.lookupTag.toClassSymbol(session) }
      .flatMapTo(mutableSetOf()) { session.declaredMemberScope(it, FirResolvePhase.RAW_FIR).getCallableNames() }
  }

  /** The names a generated optic in [companion] must not take: declared and inherited members. */
  fun takenMemberNames(companion: FirClassSymbol<*>?, session: FirSession): Set<Name> = userMemberNames(companion) + inheritedMemberNames(companion, session)

  /** Names shared by more than one focus. */
  fun clashingNames(foci: List<FirFocus>): Set<Name> = foci.groupingBy { it.opticName }.eachCount().filterValues { it > 1 }.keys

  private fun targetOf(kind: OpticKind): OpticsTargetKind = when (kind) {
    OpticKind.LENS -> OpticsTargetKind.LENS
    OpticKind.ISO -> OpticsTargetKind.ISO
    OpticKind.PRISM -> OpticsTargetKind.PRISM
  }

  /**
   * Whether the `@optics.copy` builder `copy(block)` would clash with the data-class `copy` of
   * [symbol]: when the last constructor parameter has a function type, `x.copy { ... }` is applicable
   * to both (an overload ambiguity), and with a single parameter the JVM signatures may even coincide.
   */
  fun copyConflictsWithDataCopy(symbol: FirRegularClassSymbol, session: FirSession): Boolean {
    if (classKind(symbol) != OpticsClassKind.DATA) return false
    val last = symbol.primaryConstructorIfAny(session)?.valueParameterSymbols?.lastOrNull() ?: return false
    return last.resolvedReturnType.fullyExpandedType(session).isSomeFunctionType(session)
  }

  /** Whether the DSL composition extensions should be generated for [symbol]. */
  fun dslEnabled(symbol: FirRegularClassSymbol): Boolean = OpticsTargetKind.DSL in effectiveTargets(symbol)

  /**
   * The foci that get DSL composition helpers. Per algo section 8.4 a sealed type contributes only its
   * prism family - its shared-property lenses (section 5.2) do *not* get DSL variants.
   */
  @OptIn(SymbolInternals::class)
  fun dslFoci(source: FirRegularClassSymbol, resolveFocusTypes: Boolean, session: FirSession): List<FirFocus> {
    val isSealed = classKind(source) == OpticsClassKind.SEALED
    val userNames = if (resolveFocusTypes) takenMemberNames(source.companionObjectSymbol, session) else emptySet()
    return foci(source, resolveFocusTypes, session).filter { !(isSealed && it.kind == OpticKind.LENS) && it.opticName !in userNames }
  }

  /**
   * Visibility of the top-level DSL extensions for [focus], or `null` when they cannot be generated
   * because they would have to be `private` (in a synthetic file) or `protected` (review 1.1).
   * The DSL refers to the base optic through the companion, so the companion's visibility counts too.
   */
  @OptIn(SymbolInternals::class)
  fun dslVisibility(source: FirRegularClassSymbol, focus: FirFocus, session: FirSession): Visibility? {
    val visibility = listOfNotNull(effectiveVisibility(source, session), focus.visibility, source.companionObjectSymbol?.visibility)
      .fold(Visibilities.Public, ::mostRestrictive)
    return visibility.takeIf { isUsableTopLevelVisibility(it) }
  }

  /** The effective target set (algo §2.3): requested ∩ kind-allowed, plus COPY when present. */
  @OptIn(SymbolInternals::class)
  fun effectiveTargets(symbol: FirRegularClassSymbol): Set<OpticsTargetKind> {
    if (symbol.annotations.any { it.checkEvenIfUnresolved(OpticsNames.SERIALIZABLE_ANNOTATION) } && symbol.companionObjectSymbol == null) return emptySet()

    val requested = requestedTargets(symbol)
    val hasCopy = symbol.annotations.any { it.checkEvenIfUnresolved(OpticsNames.OPTICS_COPY_ANNOTATION) }
    return computeTargets(classKind(symbol), requested, hasCopy)
  }

  /** The targets requested in `@optics(targets = [...])`, without `OPTIONAL`. */
  private fun requestedTargets(symbol: FirRegularClassSymbol): Set<OpticsTargetKind> = requestedTargetNames(symbol).mapNotNullTo(mutableSetOf()) {
    when (it) {
      "ISO" -> OpticsTargetKind.ISO
      "LENS" -> OpticsTargetKind.LENS
      "PRISM" -> OpticsTargetKind.PRISM
      "DSL" -> OpticsTargetKind.DSL
      // OPTIONAL is dropped (algo §2.3)
      else -> null
    }
  }

  /** Whether `OpticsTarget.OPTIONAL` is the only target listed, which then means "everything" (algo §2.3). */
  fun listsOnlyOptional(symbol: FirRegularClassSymbol): Boolean = requestedTargetNames(symbol) == setOf("OPTIONAL")

  /** Whether the `targets` of `@optics` explicitly list [target]. */
  fun explicitlyRequests(symbol: FirRegularClassSymbol, target: OpticsTargetKind): Boolean = target.name in requestedTargetNames(symbol)

  /**
   * Parse the `targets` array of `@optics(...)`, collecting the names of the referenced `OpticsTarget` entries.
   *
   * We walk the *raw* annotation argument expressions (only the annotation's class id is forced to
   * resolve) and read the referenced enum-entry names. This is robust to the resolution phase at
   * which generation runs — relying on `resolvedAnnotationsWithArguments.argumentMapping` is not, as
   * the argument mapping may not yet be populated when `getCallableNamesForClass` runs (review §2.6).
   */
  @OptIn(SymbolInternals::class)
  private fun requestedTargetNames(symbol: FirRegularClassSymbol): Set<String> {
    val annotation = symbol.annotations.firstOrNull { it.checkEvenIfUnresolved(OpticsNames.OPTICS_ANNOTATION) }
    if (annotation !is FirAnnotationCall) return emptySet()

    val found = mutableSetOf<String>()
    val collector = object : FirVisitorVoid() {
      override fun visitElement(element: FirElement) {
        element.acceptChildren(this)
      }

      override fun visitPropertyAccessExpression(propertyAccessExpression: FirPropertyAccessExpression) {
        val name = propertyAccessExpression.calleeReference.name.asString()
        if (name in TARGET_NAMES) found += name
        propertyAccessExpression.acceptChildren(this)
      }
    }
    annotation.argumentList.arguments.forEach { it.accept(collector, null) }
    return found
  }

  private val TARGET_NAMES = setOf("ISO", "LENS", "PRISM", "OPTIONAL", "DSL")

  /**
   * LENS foci for abstract properties that are uniform across every (data-class) subclass of a
   * sealed type (algo §5.2).
   *
   * For a generic parent, the property's type is compared with the subclass's constructor parameter
   * after replacing the parent's type parameters with the arguments the subclass gives them in its
   * supertype: `Full<B>(override val value: B) : Box<B>()` and `Str(override val value: String) : Box<String>()`
   * are both uniform with `abstract val value: A` (review #1 §3.2).
   */
  private fun sealedLensFoci(symbol: FirRegularClassSymbol, session: FirSession, resolveFocusTypes: Boolean): List<FirFocus> {
    val abstractProps = mutableListOf<FirPropertySymbol>()
    // Members are only needed at RAW_FIR here. The default (STATUS) breaks in the IDE when resolving lazily.
    // Only names and syntactic modifiers are read early; return types and visibility are resolved on demand only when computing focus types.
    symbol.processAllDeclarations(session, memberRequiredPhase = FirResolvePhase.RAW_FIR) visitor@{
      if (it !is FirPropertySymbol) return@visitor
      if (!it.isAbstractMemberOf(symbol)) return@visitor
      if (it.receiverParameterSymbol != null) return@visitor
      abstractProps.add(it)
    }
    if (abstractProps.isEmpty()) return emptyList()

    val inheritors = symbol.getSealedClassInheritors(session, resolveSupertypes = resolveFocusTypes)

    if (!inheritors.allAreResolved) {
      check(!resolveFocusTypes) { "Supertypes must be resolved to compute focus types of $symbol" }

      // Supertypes aren't resolved yet, so we don't know which subclasses are real. Every abstract property
      // is then a candidate. Generation will run later and re-check with guaranteed resolved types.
      return abstractProps.map { prop ->
        FirFocus(
          kind = OpticKind.LENS,
          opticName = prop.name,
          focusType = null,
          componentName = prop.name,
        )
      }
    }

    val subclasses = inheritors.symbols

    if (subclasses.isEmpty() || subclasses.any { !it.isData }) return emptyList()

    if (!resolveFocusTypes) {
      return abstractProps.mapNotNull { prop ->
        val uniform = subclasses.all { sub ->
          sub.primaryConstructorIfAny(session)?.valueParameterSymbols?.any { it.name == prop.name } == true
        }
        if (!uniform) return@mapNotNull null
        FirFocus(kind = OpticKind.LENS, opticName = prop.name, focusType = null, componentName = prop.name)
      }
    }

    val parentParams = symbol.typeParameterSymbols
    return abstractProps.mapNotNull { prop ->
      val propType = prop.resolvedReturnType
      var potentiallyUnsafe = false
      val uniform = subclasses.all { sub ->
        val ctor = sub.primaryConstructorIfAny(session) ?: return@all false
        val ctorParam = ctor.valueParameterSymbols.firstOrNull { it.name == prop.name } ?: return@all false
        val args = supertypeArguments(sub, symbol, session) ?: return@all false
        val expected = substitutorByMap(parentParams.zip(args).toMap(), session).substituteOrSelf(propType)
        if (!sameType(ctorParam.resolvedReturnType, expected)) return@all false
        if (isPotentiallyUnsafe(propType, parentParams, args, sub, ctor, prop.name, session)) potentiallyUnsafe = true
        true
      }
      if (!uniform) return@mapNotNull null
      FirFocus(
        kind = OpticKind.LENS,
        opticName = prop.name,
        focusType = propType,
        componentName = prop.name,
        // `set` rebuilds every subclass through its constructor and reads its properties
        visibility = memberVisibility(
          listOf(prop.visibility) + subclasses.flatMap { sub ->
            listOfNotNull(sub.primaryConstructorIfAny(session)?.visibility, sub.declaredProperty(prop.name)?.visibility) +
              classChainVisibilities(sub as FirRegularClassSymbol, session)
          },
        ),
        potentiallyUnsafe = potentiallyUnsafe,
        optInMarkers = optInMarkersOf(prop, session),
        deprecation = deprecationOf(prop, session),
      )
    }
  }

  /** The `@RequiresOptIn` markers [symbol] is annotated with. */
  private fun optInMarkersOf(symbol: FirBasedSymbol<*>?, session: FirSession): List<ClassId> = symbol?.resolvedAnnotationClassIds.orEmpty().filter { id ->
    session.symbolProvider.getClassLikeSymbolByClassId(id)?.resolvedAnnotationClassIds?.contains(OpticsNames.REQUIRES_OPT_IN) == true
  }.distinct()

  /** The deprecation [symbol] declares itself (not inherited from its container). */
  private fun deprecationOf(symbol: FirBasedSymbol<*>?, session: FirSession): FirDeprecationInfo? = symbol?.getOwnDeprecation(session, null)

  /** The arguments that [sub] gives to [parent] in its direct supertype, e.g. `[String, C]` for `Sub<C> : Parent<String, C>`. */
  private fun supertypeArguments(sub: FirClassSymbol<*>, parent: FirRegularClassSymbol, session: FirSession): List<ConeKotlinType>? {
    val supertype = sub.resolvedSuperTypes.map { it.fullyExpandedType(session) }.firstOrNull { it.classId == parent.classId } ?: return null
    return supertype.typeArguments.map { it.type ?: return null }
  }

  /**
   * Whether the `set` of a shared-property lens may not respect the type arguments of [sub].
   *
   * This can only happen when the property mentions a parent type parameter `P` declared with variance
   * (`out` or `in`): a value of [sub] may then be seen at other arguments than those it was built with.
   * It is safe when [sub] simply forwards one of its own type parameters at `P`'s position, and that
   * parameter occurs nowhere else (in other supertype arguments or other constructor parameters).
   * Otherwise (a fixed argument like `Base<String>`, or a forwarded parameter shared with a sibling
   * field like `MutableList<B>`), `set` may build a value whose fields disagree on the argument.
   * The forwarded parameter must also accept every argument of `P`: its bounds must follow from
   * those of `P` (`Sub<B : Number> : Parent<B>` under `Parent<out A>` may be rebuilt as `Sub<String>`),
   * and no other parameter of [sub] may be bounded by it.
   */
  private fun isPotentiallyUnsafe(
    propType: ConeKotlinType,
    parentParams: List<FirTypeParameterSymbol>,
    args: List<ConeKotlinType>,
    sub: FirClassSymbol<*>,
    ctor: FirConstructorSymbol,
    propName: Name,
    session: FirSession,
  ): Boolean = parentParams.withIndex().any { [i, param] ->
    if (param.variance == Variance.INVARIANT || !propType.mentions(param, session)) return@any false
    val arg = args[i]
    val forwarded = (arg as? ConeTypeParameterType)
      ?.takeIf { !it.isMarkedNullable }
      ?.toTypeParameterSymbol(session)
      ?.takeIf { it in sub.typeParameterSymbols }
      ?: return@any true
    args.withIndex().any { [j, other] -> j != i && other.mentions(forwarded, session) } ||
      ctor.valueParameterSymbols.any { it.name != propName && it.resolvedReturnType.mentions(forwarded, session) } ||
      !boundsFollow(forwarded, param, session) ||
      sub.typeParameterSymbols.any { other -> other != forwarded && other.resolvedBounds.any { it.coneType.mentions(forwarded, session) } }
  }

  /**
   * Whether every argument allowed for [parentParam] is also allowed for [forwarded]: each non-trivial
   * bound of [forwarded], written in terms of [parentParam], is one of the bounds of [parentParam].
   */
  private fun boundsFollow(forwarded: FirTypeParameterSymbol, parentParam: FirTypeParameterSymbol, session: FirSession): Boolean {
    val toParent = substitutorByMap(mapOf(forwarded to parentParam.constructType()), session)
    val parentBounds = parentParam.resolvedBounds.map { it.coneType }
    return forwarded.resolvedBounds.map { it.coneType }.filterNot { it.isNullableAny }.all { bound ->
      val expected = toParent.substituteOrSelf(bound)
      parentBounds.any { sameType(it, expected) }
    }
  }

  private fun ConeKotlinType.mentions(param: FirTypeParameterSymbol, session: FirSession): Boolean = contains { (it as? ConeTypeParameterType)?.toTypeParameterSymbol(session) == param }

  /**
   * Whether [this] property is abstract. Interface members without a body are implicitly abstract, but
   * their *raw* modality is `null` until status resolution, so we also recognise them syntactically:
   * this keeps the result independent of the resolution phase (review 2.4).
   */
  @OptIn(SymbolInternals::class)
  private fun FirPropertySymbol.isAbstractMemberOf(owner: FirRegularClassSymbol): Boolean = when (rawStatus.modality) {
    Modality.ABSTRACT -> true

    null ->
      owner.classKind == ClassKind.INTERFACE &&
        fir.initializer == null &&
        fir.delegate == null &&
        fir.getter?.body == null

    else -> false
  }

  @OptIn(DirectDeclarationsAccess::class)
  private fun FirClassSymbol<*>.declaredProperty(name: Name): FirPropertySymbol? = declarationSymbols.filterIsInstance<FirPropertySymbol>().firstOrNull { it.name == name }

  /**
   * Structural type equality for the §5.2 uniformity check: classifier (or type parameter), nullability,
   * and (recursively) the type arguments together with their projection kind, so e.g. `List<String>` and
   * `List<Int>` are *not* considered uniform.
   */
  private fun sameType(a: ConeKotlinType, b: ConeKotlinType): Boolean {
    if (a.isMarkedNullable != b.isMarkedNullable) return false
    if (a is ConeTypeParameterType || b is ConeTypeParameterType) {
      return a is ConeTypeParameterType && b is ConeTypeParameterType && a.lookupTag == b.lookupTag
    }
    if (a is ConeDefinitelyNotNullType || b is ConeDefinitelyNotNullType) {
      return a is ConeDefinitelyNotNullType && b is ConeDefinitelyNotNullType && sameType(a.original, b.original)
    }
    if (a.classId != b.classId) return false
    val aArgs = a.typeArguments
    val bArgs = b.typeArguments
    if (aArgs.size != bArgs.size) return false
    return aArgs.indices.all { i ->
      val at = aArgs[i].type
      val bt = bArgs[i].type
      if (at == null || bt == null) {
        aArgs[i].kind == bArgs[i].kind // star projections
      } else {
        aArgs[i].kind == bArgs[i].kind && sameType(at, bt)
      }
    }
  }

  /**
   * The most-restrictive visibility of [symbol] and all of its enclosing classifiers (algo §3.3).
   * Used for the top-level DSL extensions.
   */
  fun effectiveVisibility(symbol: FirRegularClassSymbol, session: FirSession): Visibility = classChainVisibilities(symbol, session).fold(Visibilities.Public, ::mostRestrictive)

  /** The visibilities of [symbol] and all of its enclosing classifiers. */
  private fun classChainVisibilities(symbol: FirRegularClassSymbol, session: FirSession): List<Visibility> = buildList {
    add(symbol.visibility)
    var outerId = symbol.classId.outerClassId
    while (outerId != null) {
      val outer = session.symbolProvider.getClassLikeSymbolByClassId(outerId) as? FirRegularClassSymbol
      if (outer != null) add(outer.visibility)
      outerId = outerId.outerClassId
    }
  }

  /** Whether the sealed type [symbol] has any (direct) subclass. Requires resolved supertypes. */
  fun hasSealedInheritors(symbol: FirRegularClassSymbol, session: FirSession): Boolean = symbol.getSealedClassInheritors(session, resolveSupertypes = true).symbols.isNotEmpty()

  /** One PRISM focus per direct sealed subclass (algo §6). */
  private fun prismFoci(symbol: FirRegularClassSymbol, session: FirSession, resolveFocusTypes: Boolean): List<FirFocus> {
    val inheritors = symbol.getSealedClassInheritors(session, resolveSupertypes = resolveFocusTypes)

    if (resolveFocusTypes) {
      check(inheritors.allAreResolved) { "Supertypes must be resolved to compute focus types of $symbol" }
    }

    return inheritors.symbols.map { sub -> prismFocus(symbol, sub, resolveFocusTypes, session) }
  }

  private fun prismFocus(symbol: FirRegularClassSymbol, sub: FirClassSymbol<*>, resolveFocusTypes: Boolean, session: FirSession): FirFocus {
    if (!resolveFocusTypes) {
      return FirFocus(kind = OpticKind.PRISM, opticName = lowercaseFirst(sub.classId.shortClassName), focusType = null, subclass = sub)
    }
    // The subclass's (direct) supertype that mentions the sealed parent, e.g. `Parent<String, C>`.
    val refinedSource = sub.resolvedSuperTypes.map { it.fullyExpandedType(session) }.firstOrNull { it.classId == symbol.classId }
    return FirFocus(
      kind = OpticKind.PRISM,
      opticName = lowercaseFirst(sub.classId.shortClassName),
      focusType = sub.constructType(Array(sub.typeParameterSymbols.size) { ConeStarProjection }, false),
      subclass = sub,
      refinedSource = refinedSource,
      // the prism mentions the subclass in its type
      visibility = if (sub is FirRegularClassSymbol) memberVisibility(classChainVisibilities(sub, session)) else Visibilities.Public,
      potentiallyUnsafe = isPotentiallyUnsafePrism(symbol, sub, refinedSource, session),
      optInMarkers = optInMarkersOf(sub, session),
      deprecation = deprecationOf(sub, session),
    )
  }

  /**
   * Whether the prism `fun <Bs> sub(): Prism<Parent<args(Bs)>, Sub<Bs>>` of a generic parent may view a
   * value at other type arguments than those it was built with. A value `Sub<Cs>` matched by the prism
   * is a `Parent<args(Cs)>`, which must be a subtype of `Parent<args(Bs)>`. This should imply
   * `Sub<Cs> <: Sub<Bs>`, so each parameter `B` of the subclass must be *determined* by the parent:
   *
   * * `B` occurs (not nullable) in the argument of an *invariant* parameter of the parent, which pins
   *   it exactly: `Sub<B> : Parent<B>` or `Sub<B> : Parent<List<B>>` under `Parent<A>`;
   * * or the argument of a parameter of the parent declared `out` (`in`) is exactly `B`, and `B` itself
   *   is covariant (contravariant) in `Sub`: `Content<out D> : LCE<D>` under `LCE<out D>`.
   *
   * Otherwise, the subclass parameter is unconstrained, e.g. a phantom `Sub<A, X> : Parent<A>`, or an
   * invariant `Sub<A>(val xs: MutableList<A>) : Parent<A>` under `Parent<out A>`, whose prism gives a
   * `Sub<Any>` view of a `Sub<Int>`.
   */
  private fun isPotentiallyUnsafePrism(parent: FirRegularClassSymbol, sub: FirClassSymbol<*>, refinedSource: ConeKotlinType?, session: FirSession): Boolean {
    val parentParams = parent.typeParameterSymbols
    if (parentParams.isEmpty() || sub.typeParameterSymbols.isEmpty()) return false
    val args = refinedSource?.typeArguments ?: return false
    return sub.typeParameterSymbols.any { b ->
      val determined = parentParams.indices.any { i ->
        val arg = args.getOrNull(i)?.type ?: return@any false
        val parentVariance = parentParams[i].variance
        when {
          parentVariance == Variance.INVARIANT -> arg.pins(b, session)
          !arg.isExactly(b, session) -> false
          else -> when (effectiveVariance(b, sub, session)) {
            Variance.INVARIANT -> false
            Variance.OUT_VARIANCE -> parentVariance == Variance.OUT_VARIANCE
            Variance.IN_VARIANCE -> parentVariance == Variance.IN_VARIANCE
          }
        }
      }
      !determined
    }
  }

  /** Whether [this] is exactly the (non-nullable) type parameter [param]. */
  private fun ConeKotlinType.isExactly(param: FirTypeParameterSymbol, session: FirSession): Boolean = this is ConeTypeParameterType && !isMarkedNullable && toTypeParameterSymbol(session) == param

  /**
   * Whether type equality with [this] determines [param]: it occurs as a non-nullable type parameter
   * type, possibly nested in class type arguments (`B`, `List<B>`, but not `B?` or `B & Any`).
   */
  private fun ConeKotlinType.pins(param: FirTypeParameterSymbol, session: FirSession): Boolean = when (this) {
    is ConeTypeParameterType -> isExactly(param, session)
    is ConeClassLikeType -> typeArguments.any { it.type?.pins(param, session) == true }
    else -> false
  }

  /**
   * The variance [param] has in [owner]: the declared one, or `out` when it could have been declared
   * `out` (it only occurs in covariant positions of the constructor properties and supertypes, and
   * [owner] declares no other member), which is the usual shape of `data class Ok<A>(val value: A)`.
   */
  @OptIn(DirectDeclarationsAccess::class)
  private fun effectiveVariance(param: FirTypeParameterSymbol, owner: FirClassSymbol<*>, session: FirSession): Variance {
    if (param.variance != Variance.INVARIANT) return param.variance
    val ctor = owner.primaryConstructorIfAny(session) ?: return Variance.INVARIANT
    val ctorProperties = ctor.valueParameterSymbols.map { it.name }.toSet()
    val members = owner.declarationSymbols.filter { it.origin == FirDeclarationOrigin.Source && it !is FirConstructorSymbol && it !is FirClassLikeSymbol<*> && it !is FirAnonymousInitializerSymbol }
    val onlyCtorProperties = members.all { it is FirPropertySymbol && it.name in ctorProperties }
    if (!onlyCtorProperties) return Variance.INVARIANT
    val covariant = members.all { prop ->
      prop as FirPropertySymbol
      prop.visibility == Visibilities.Private || (!prop.isVar && prop.resolvedReturnType.occursOnlyWith(param, Polarity.OUT, session))
    } && owner.resolvedSuperTypes.all { it.occursOnlyWith(param, Polarity.OUT, session) }
    return if (covariant) Variance.OUT_VARIANCE else Variance.INVARIANT
  }

  private enum class Polarity {
    OUT,
    IN,
    INVARIANT,
    ;

    fun flip(): Polarity = when (this) {
      OUT -> IN
      IN -> OUT
      INVARIANT -> INVARIANT
    }
  }

  /** Whether every occurrence of [param] in [this] type, itself at [polarity], is covariant. */
  private fun ConeKotlinType.occursOnlyWith(param: FirTypeParameterSymbol, polarity: Polarity, session: FirSession): Boolean = when (this) {
    is ConeTypeParameterType -> toTypeParameterSymbol(session) != param || polarity == Polarity.OUT
    is ConeDefinitelyNotNullType -> original.occursOnlyWith(param, polarity, session)
    is ConeFlexibleType -> lowerBound.occursOnlyWith(param, polarity, session) && upperBound.occursOnlyWith(param, polarity, session)
    is ConeClassLikeType -> {
      val expanded = fullyExpandedType(session)
      val declared = expanded.lookupTag.toClassSymbol(session)?.typeParameterSymbols
      expanded.typeArguments.withIndex().all { [i, argument] ->
        val type = argument.type ?: return@all true // star projection
        val variance = when (argument.kind) {
          ProjectionKind.OUT -> Variance.OUT_VARIANCE
          ProjectionKind.IN -> Variance.IN_VARIANCE
          else -> declared?.getOrNull(i)?.variance ?: Variance.INVARIANT
        }
        val argumentPolarity = when (variance) {
          Variance.OUT_VARIANCE -> polarity
          Variance.IN_VARIANCE -> polarity.flip()
          Variance.INVARIANT -> Polarity.INVARIANT
        }
        type.occursOnlyWith(param, argumentPolarity, session)
      }
    }
    else -> !mentions(param, session)
  }

  /** One focus per primary-constructor value parameter (LENS for data, ISO for value classes). */
  private fun constructorFoci(symbol: FirRegularClassSymbol, session: FirSession, kind: OpticKind, resolveFocusTypes: Boolean): List<FirFocus> {
    val ctor = symbol.primaryConstructorIfAny(session) ?: return emptyList()
    return ctor.valueParameterSymbols.map { param: FirValueParameterSymbol ->
      if (!resolveFocusTypes) return@map FirFocus(kind = kind, opticName = param.name, focusType = null, componentName = param.name)
      val property = symbol.declaredProperty(param.name)
      FirFocus(
        kind = kind,
        opticName = param.name,
        focusType = param.resolvedReturnType,
        componentName = param.name,
        // `get` reads the property, `set`/`reverseGet` call the constructor
        visibility = memberVisibility(listOfNotNull(ctor.visibility, property?.visibility)),
        optInMarkers = optInMarkersOf(property, session),
        deprecation = deprecationOf(property, session),
      )
    }
  }

  /**
   * The *direct* subclasses of this sealed class.
   *
   * If [resolveSupertypes] is `false`, we do not inspect supertypes, because we might be in an earlier phase where this
   * information is not available yet (and it is unsafe to do so). Instead, every class in the package is a candidate, and,
   * if there are any, the returned [SealedInheritors.allAreResolved] will be `false`. Attempting to resolve supertypes
   * _during_ the `SUPER_TYPES` phase could deadlock the IDE, for example.
   *
   * During generation, [resolveSupertypes] should be `true`. We then use the inheritors computed by the compiler itself
   * (phase `SEALED_CLASS_INHERITORS`), falling back to inspecting the direct supertypes of the classes in the package
   * if that phase has not been reached. The returned [SealedInheritors.allAreResolved] _should_ be `true`.
   */
  @OptIn(DirectDeclarationsAccess::class, SymbolInternals::class)
  private fun FirRegularClassSymbol.getSealedClassInheritors(session: FirSession, resolveSupertypes: Boolean): SealedInheritors {
    if (this.rawStatus.modality != Modality.SEALED) return SealedInheritors.Empty

    if (resolveSupertypes) {
      lazyResolveToPhase(FirResolvePhase.SEALED_CLASS_INHERITORS)
      if (fir.resolvePhase >= FirResolvePhase.SEALED_CLASS_INHERITORS) {
        val symbols = fir.getSealedClassInheritors(session).mapNotNullTo(linkedSetOf()) {
          session.symbolProvider.getClassLikeSymbolByClassId(it) as? FirClassSymbol<*>
        }
        return SealedInheritors(symbols, allAreResolved = true)
      }
    }

    val thePackage = this.packageFqName()
    val classNames = session.firProvider.getClassNamesInPackage(thePackage)

    val worklist = ArrayDeque(
      classNames.map { session.symbolProvider.getClassLikeSymbolByClassId(ClassId(thePackage, it)) },
    )

    var allAreResolved = true

    val symbols = buildSet {
      while (worklist.isNotEmpty()) {
        val current = worklist.removeFirst() as? FirClassSymbol<*> ?: continue

        if (current != this@getSealedClassInheritors) {
          if (resolveSupertypes) {
            current.lazyResolveToPhase(FirResolvePhase.SUPER_TYPES)

            if (current.fir.superTypeRefs.all { it is FirResolvedTypeRef }) {
              val direct = current.resolvedSuperTypes.any { it.fullyExpandedType(session).classId == this@getSealedClassInheritors.classId }
              if (direct) add(current)
            } else {
              allAreResolved = false
              add(current)
            }
          } else {
            allAreResolved = false
            add(current)
          }
        }

        for (symbol in current.declarationSymbols) {
          if (symbol is FirClassLikeSymbol<*>) worklist.add(symbol)
        }
      }
    }

    return SealedInheritors(symbols, allAreResolved)
  }
}

fun FirAnnotation.checkEvenIfUnresolved(classId: ClassId): Boolean = when (val ref = annotationTypeRef) {
  is FirResolvedTypeRef -> ref.coneType.classId == classId
  is FirUserTypeRef -> ref.isWrittenAs(classId)
  else -> false
}

/**
 * Whether [this] user type is written with the class names of [classId] (possibly qualified), as
 * opposed to an import alias or a type alias.
 */
fun FirUserTypeRef.isWrittenAs(classId: ClassId): Boolean {
  var current: ClassId? = classId
  var position = qualifier.size - 1
  while (current != null) {
    if (position < 0) return false
    if (qualifier[position].name != current.shortClassName) return false

    current = current.outerClassId
    position--
  }
  return true
}

/**
 * The subclasses of a sealed class. When [allAreResolved] is `false`, some supertypes weren't resolved
 * yet and [symbols] is a superset: it also has every class whose supertypes we couldn't check.
 */
private class SealedInheritors(val symbols: Set<FirClassSymbol<*>>, val allAreResolved: Boolean) {
  companion object {
    val Empty = SealedInheritors(emptySet(), allAreResolved = true)
  }
}
