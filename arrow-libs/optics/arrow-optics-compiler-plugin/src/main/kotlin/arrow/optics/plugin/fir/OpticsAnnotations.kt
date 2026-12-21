package arrow.optics.plugin.fir

import arrow.optics.plugin.OpticsNames
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirCallableDeclaration
import org.jetbrains.kotlin.fir.declarations.FirDeprecationInfo
import org.jetbrains.kotlin.fir.declarations.getDeprecationsProviderFromAnnotations
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.expressions.builder.buildAnnotation
import org.jetbrains.kotlin.fir.expressions.builder.buildAnnotationArgumentMapping
import org.jetbrains.kotlin.fir.expressions.builder.buildEnumEntryDeserializedAccessExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.impl.FirEmptyAnnotationArgumentMapping
import org.jetbrains.kotlin.fir.toFirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.types.ConstantValueKind

/**
 * Give a generated optic the requirements of the declaration it exposes, so that using the optic is
 * no more permissive than using that declaration directly: its `@RequiresOptIn` markers, its
 * deprecation and, for optics that may not respect type arguments, `PotentiallyUnsafeCovariantOptic`.
 */
fun FirCallableDeclaration.propagateRequirementsOf(focus: FirFocus, session: FirSession) {
  val extra = buildList {
    if (focus.potentiallyUnsafe) add(markerAnnotation(OpticsNames.POTENTIALLY_UNSAFE_COVARIANT_OPTIC))
    focus.optInMarkers.forEach { add(markerAnnotation(it)) }
    focus.deprecation?.let { add(deprecatedAnnotation(it, session)) }
  }
  if (extra.isEmpty()) return
  replaceAnnotations(annotations + extra)
  if (focus.deprecation != null) {
    // generated declarations do not go through the phase that computes deprecations from annotations
    replaceDeprecationsProvider(annotations.getDeprecationsProviderFromAnnotations(session, fromJava = false))
  }
}

private fun markerAnnotation(classId: ClassId): FirAnnotation = buildAnnotation {
  annotationTypeRef = classId.constructClassLikeType().toFirResolvedTypeRef()
  argumentMapping = FirEmptyAnnotationArgumentMapping
}

/** `@Deprecated(message, level = ...)` with the same message and level as [deprecation]. */
private fun deprecatedAnnotation(deprecation: FirDeprecationInfo, session: FirSession): FirAnnotation = buildAnnotation {
  annotationTypeRef = OpticsNames.DEPRECATED.constructClassLikeType().toFirResolvedTypeRef()
  argumentMapping = buildAnnotationArgumentMapping {
    mapping[Name.identifier("message")] = buildLiteralExpression(
      source = null,
      kind = ConstantValueKind.String,
      value = deprecation.getMessage(session) ?: "",
      setType = true,
    )
    mapping[Name.identifier("level")] = buildEnumEntryDeserializedAccessExpression {
      enumClassId = OpticsNames.DEPRECATION_LEVEL
      enumEntryName = Name.identifier(deprecation.deprecationLevel.name)
    }
  }
}
