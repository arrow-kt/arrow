package arrow.optics.plugin

import kotlin.test.Test

class PrismTests {

  @Test
  fun `Prism will be generated for sealed class`() {
    """
      |$`package`
      |$imports
      |@optics
      |sealed class PrismSealed(val field: String, val nullable: String?) {
      | data class PrismSealed1(private val a: String?) : PrismSealed("", a)
      | data class PrismSealed2(private val b: String?) : PrismSealed("", b)
      | companion object
      |}
      |val i: Prism<PrismSealed, PrismSealed.PrismSealed1> = PrismSealed.prismSealed1
      """.compilationSucceeds()
  }

  @Test
  fun `Prism will be generated for generic sealed class`() {
    """
      |$`package`
      |$imports
      |@optics
      |sealed class PrismSealed<A,B>(val field: A, val nullable: B?) {
      | data class PrismSealed1(private val a: String?) : PrismSealed<String, String>("", a)
      | data class PrismSealed2<C>(private val b: C?) : PrismSealed<String, C>("", b)
      | companion object
      |}
      |val i: Prism<PrismSealed<String, String>, PrismSealed.PrismSealed1> = PrismSealed.prismSealed1()
      """.compilationSucceeds()
  }

  @Test
  fun `Prism will be generated for sealed class and subclasses having keywords as names`() {
    """
      |$`package`
      |$imports
      |@optics
      |sealed class PrismSealed(val field: String, val nullable: String?) {
      | data class In(private val a: String?) : PrismSealed("", a)
      | data class PrismSealed2(private val b: String?) : PrismSealed("", b)
      | companion object
      |}
      |val i: Prism<PrismSealed, PrismSealed.In> = PrismSealed.`in`
      """.compilationSucceeds()
  }

  @Test
  fun `Prism will be generated for generic sealed class and subclasses having keywords as names`() {
    """
      |$`package`
      |$imports
      |@optics
      |sealed class PrismSealed<A,B>(val field: A, val nullable: B?) {
      | data class In(private val a: String?) : PrismSealed<String, String>("", a)
      | data class PrismSealed2<C>(private val b: C?) : PrismSealed<String, C>("", b)
      | companion object
      |}
      |val i: Prism<PrismSealed<String, String>, PrismSealed.In> = PrismSealed.`in`()
      """.compilationSucceeds()
  }

  @Test
  fun `Prism will be generated without warning for sealed class with only one subclass`() {
    """
      |$`package`
      |$imports
      |@optics
      |sealed class PrismSealed(val field: String, val nullable: String?) {
      | data class PrismSealed1(private val a: String?) : PrismSealed("", a)
      | companion object
      |}
      |val i: Prism<PrismSealed, PrismSealed.PrismSealed1> = PrismSealed.prismSealed1
      """.compilationSucceeds()
  }

  @Test
  fun `Prism will not be generated for sealed class if DSL Target is specified`() {
    """
      |$`package`
      |$imports
      |@optics([OpticsTarget.DSL])
      |sealed class PrismSealed(val field: String, val nullable: String?) {
      | data class PrismSealed1(private val a: String?) : PrismSealed("", a)
      | data class PrismSealed2(private val b: String?) : PrismSealed("", b)
      | companion object
      |}
      |val i: Prism<PrismSealed, PrismSealed.PrismSealed1> = PrismSealed.prismSealed1
      |val r = i != null
      """.compilationFails()
  }

  @Test
  fun `Prism will be generated for top-level subclasses when the package also has a typealias`() {
    """
      |$`package`
      |
      |$imports
      |
      |typealias Alias = String
      |
      |@optics
      |sealed class PrismSealed {
      | companion object
      |}
      |
      |data class PrismSealed1(val a: String?) : PrismSealed()
      |
      |val i: Prism<PrismSealed, PrismSealed1> = PrismSealed.prismSealed1
      """.compilationSucceeds()
  }
}

/**
 * Prisms of generic parents may give a view of a value at other type arguments than those it was
 * built with; those require opting into `PotentiallyUnsafeCovariantOptic`.
 */
class GenericPrismSoundnessTests {
  private val optIn = "Potentially unsafe optic because of a covariant type argument"

  @Test
  fun `phantom type parameter requires opt-in`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface T<out A> {
      |  data class S<A, X>(val a: A, val x: X) : T<A>
      |  companion object
      |}
      |val t: T<Int> = T.S(1, 2)
      |val s = T.s<Int, String>().getOrNull(t)
      """.failsWith { optIn in it }
  }

  @Test
  fun `invariant subclass of a covariant parent requires opt-in`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface Parent<out A> {
      |  data class Sub<A>(val xs: MutableList<A>) : Parent<A>
      |  companion object
      |}
      |val p: Parent<Any> = Parent.Sub(mutableListOf(1))
      |val s = Parent.sub<Any>().getOrNull(p)
      """.failsWith { optIn in it }
  }

  @Test
  fun `the DSL of an unsafe prism also requires opt-in`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface Parent<out A> {
      |  data class Sub<A>(val xs: MutableList<A>) : Parent<A>
      |  companion object
      |}
      |@optics data class W(val p: Parent<Int>) { companion object }
      |val l = W.p.sub<Int, W>()
      """.failsWith { optIn in it }
  }

  @Test
  fun `subclass with a var of the parameter type requires opt-in`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface Parent<out A> {
      |  data class Sub<A>(var a: A) : Parent<A>
      |  companion object
      |}
      |val s = Parent.sub<Int>()
      """.failsWith { optIn in it }
  }

  @Test
  fun `subclass declaring other members requires opt-in`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface Parent<out A> {
      |  data class Sub<A>(val a: A) : Parent<A> {
      |    fun accept(other: A): Boolean = other == a
      |  }
      |  companion object
      |}
      |val s = Parent.sub<Int>()
      """.failsWith { optIn in it }
  }

  @Test
  fun `unsafe prism works with opt-in`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface Parent<out A> {
      |  data class Sub<A>(val xs: MutableList<A>) : Parent<A>
      |  companion object
      |}
      |@OptIn(PotentiallyUnsafeCovariantOptic::class)
      |val r = Parent.sub<Int>().getOrNull(Parent.Sub(mutableListOf(1)))?.xs == listOf(1)
      """.evals("r" to true)
  }

  @Test
  fun `covariant subclass of a covariant parent is safe`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface Parent<out A> {
      |  data class Sub<out A>(val a: A) : Parent<A>
      |  companion object
      |}
      |val r = Parent.sub<Int>().getOrNull(Parent.Sub(1)) == Parent.Sub(1)
      """.evals("r" to true)
  }

  @Test
  fun `subclass that could be declared covariant is safe`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface Result<out A> {
      |  data class Ok<A>(val value: A, private var cache: Int = 0) : Result<A>
      |  data class Err(val message: String) : Result<Nothing>
      |  companion object
      |}
      |val r = Result.ok<Int>().getOrNull(Result.Ok(1)) == Result.Ok(1) &&
      |  Result.err().getOrNull(Result.Err("e")) == Result.Err("e")
      """.evals("r" to true)
  }

  @Test
  fun `subclass of an invariant parent is safe, even through nested arguments`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface Parent<A> {
      |  data class Sub<A>(val xs: MutableList<A>) : Parent<A>
      |  data class Many<B>(val ys: List<B>) : Parent<List<B>>
      |  companion object
      |}
      |val r = Parent.sub<Int>().getOrNull(Parent.Sub(mutableListOf(1))) == Parent.Sub(mutableListOf(1)) &&
      |  Parent.many<Int>().getOrNull(Parent.Many(listOf(1))) == Parent.Many(listOf(1))
      """.evals("r" to true)
  }

  @Test
  fun `nullable argument of an invariant parent does not determine the subclass`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface Parent<A> {
      |  data class Sub<B>(val b: B) : Parent<B?>
      |  companion object
      |}
      |val s = Parent.sub<Int>()
      """.failsWith { optIn in it }
  }

  @Test
  fun `prism of a non-generic parent is always safe`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface S {
      |  data class G<T>(val xs: MutableList<T>) : S
      |  companion object
      |}
      |val r = S.g.getOrNull(S.G(mutableListOf(1))) == S.G(mutableListOf(1))
      """.evals("r" to true)
  }
}
