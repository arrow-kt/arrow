package arrow.optics.plugin

import org.jetbrains.kotlin.config.LanguageFeature
import org.jetbrains.kotlin.config.LanguageVersion
import kotlin.test.Test

/** The `@optics.copy` builder beyond data classes, and its interactions with the data-class `copy`. */
class CopyBuilderTests {
  @Test
  fun `copy builder on a sealed interface`() {
    """
      |$`package`
      |$imports
      |@optics @optics.copy sealed interface S {
      |  val n: Int
      |  data class A(override val n: Int) : S
      |  data class B(override val n: Int, val m: Int) : S
      |  companion object
      |}
      |val s: S = S.B(1, 2)
      |val r = s.copy { S.n set 3 } == S.B(3, 2)
      """.evals("r" to true, contextParameters = true)
  }

  @Test
  fun `copy builder on a value class`() {
    """
      |$`package`
      |$imports
      |@optics @optics.copy @JvmInline value class V(val n: Int) { companion object }
      |val r = V(1).copy { V.n set 2 } == V(2)
      """.evals("r" to true, contextParameters = true)
  }

  @Test
  fun `copy builder with a named companion`() {
    """
      |$`package`
      |$imports
      |@optics @optics.copy data class X(val a: Int, val b: String) { companion object Optics }
      |val r = X(1, "x").copy { a set 3 } == X(3, "x")
      """.evals("r" to true, contextParameters = true)
  }

  @Test
  fun `generic class falls back to the copy extension of arrow-optics`() {
    """
      |$`package`
      |$imports
      |@optics @optics.copy data class C<T>(val a: T) { companion object }
      |val r = C(1).copy { C.a<Int>() set 2 } == C(2)
      """.evals("r" to true, contextParameters = true)
  }

  @Test
  fun `copy builder is not generated when the last parameter is a three-argument function`() {
    """
      |$`package`
      |$imports
      |@optics @optics.copy data class F(val f: (Int, Int, Int) -> Unit) { companion object }
      |val r = F { _, _, _ -> }.copy(f = { _, _, _ -> })
      """.warnsWith(contextParameters = true) {
      "The @optics.copy builder is not generated because it would conflict with the data class 'copy'" in it
    }
  }

  @Test
  fun `copy with a trailing lambda keeps calling the data-class copy`() {
    """
      |$`package`
      |$imports
      |@optics @optics.copy data class G(val n: Int, val f: (Int) -> Int) { companion object }
      |val r = G(1) { it }.copy { it * 2 }.f(3) == 6
      """.evals("r" to true, contextParameters = true)
  }

  @Test
  fun `copy builder is generated when only an earlier parameter is a function`() {
    """
      |$`package`
      |$imports
      |@optics @optics.copy data class G(val f: (Int) -> Int, val n: Int) { companion object }
      |val r = G({ it }, 1).copy { G.n set 2 }.n == 2
      """.evals("r" to true, contextParameters = true)
  }

  private val contextParametersByDefault: Boolean =
    LanguageFeature.ContextParameters.sinceVersion?.let { it <= LanguageVersion.LATEST_STABLE } == true

  @Test
  fun `copy builder requires context parameters`() {
    val code = """
      |$`package`
      |$imports
      |@optics @optics.copy data class P(val n: Int) { companion object }
      |val r = P.n.get(P(1)) == 1
      """
    if (contextParametersByDefault) {
      code.evals("r" to true)
    } else {
      code.failsWith { "@optics.copy generates a builder that uses context parameters" in it }
    }
  }

  @Test
  fun `copy builder works when context parameters are enabled`() {
    """
      |$`package`
      |$imports
      |@optics @optics.copy data class P(val n: Int) { companion object }
      |val r = P(1).copy { n set 2 } == P(2)
      """.evals("r" to true, contextParameters = true)
  }
}
