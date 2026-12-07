package arrow.optics.plugin

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import io.kotest.matchers.shouldBe
import kotlin.test.Test

/** Kotlin shapes that work today; these tests keep it that way. */
class RegressionTests {
  // ---- sealed hierarchies ------------------------------------------------------------------

  @Test
  fun `prism for a value class implementing a sealed interface`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface S { companion object }
      |@JvmInline value class V(val x: Int) : S
      |data class D(val y: Int) : S
      |val r = listOf(S.v.getOrNull(V(1)), S.v.getOrNull(D(1)), S.d.getOrNull(D(2))).toString()
      """.evals("r" to "[V(x=1), null, D(y=2)]")
  }

  @Test
  fun `prism for an enum implementing a sealed interface`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface S { companion object }
      |enum class E : S { One, Two }
      |data class D(val y: Int) : S
      |val r = S.e.getOrNull(E.Two) == E.Two && S.e.getOrNull(D(1)) == null && S.d.reverseGet(D(1)) == D(1)
      """.evals("r" to true)
  }

  @Test
  fun `prism for a subclass written through a type alias of the parent`() {
    """
      |$`package`
      |$imports
      |@optics sealed class Parent<A> { companion object }
      |typealias IntParent = Parent<Int>
      |data class Sub(val n: Int) : IntParent()
      |val r = Parent.sub().getOrNull(Sub(1)) == Sub(1)
      """.evals("r" to true)
  }

  @Test
  fun `shared lens with a type alias in one subclass`() {
    """
      |$`package`
      |$imports
      |typealias Name = String
      |@optics sealed interface S {
      |  val name: Name
      |  data class A(override val name: Name) : S
      |  data class B(override val name: String, val n: Int) : S
      |  companion object
      |}
      |val r = S.name.get(S.A("x")) + S.name.set(S.B("x", 1), "y")
      """.evals("r" to "xB(name=y, n=1)")
  }

  @Test
  fun `prism for a subclass fixing the parent argument to Nothing`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface Parent<out A> {
      |  data object Empty : Parent<Nothing>
      |  data class Full<out A>(val a: A) : Parent<A>
      |  companion object
      |}
      |val p: Parent<Int> = Parent.Empty
      |val r = Parent.empty().getOrNull(Parent.Empty) == Parent.Empty &&
      |  Parent.full<Int>().getOrNull(p) == null &&
      |  Parent.full<Int>().getOrNull(Parent.Full(1)) == Parent.Full(1)
      """.evals("r" to true)
  }

  @Test
  fun `prisms for subclasses with non-ASCII and backticked names`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface S {
      |  data object Ärger : S
      |  data class `Some Case`(val n: Int) : S
      |  companion object
      |}
      |val r = S.ärger.getOrNull(S.Ärger) == S.Ärger && S.`some Case`.getOrNull(S.`Some Case`(1)) == S.`Some Case`(1)
      """.evals("r" to true)
  }

  @Test
  fun `recursive data types`() {
    """
      |$`package`
      |$imports
      |@optics data class Tree(val value: Int, val children: List<Tree>) { companion object }
      |val t = Tree(1, listOf(Tree(2, emptyList()), Tree(3, emptyList())))
      |val r = Tree.children.every.value.modify(t) { it * 10 } == Tree(1, listOf(Tree(20, emptyList()), Tree(30, emptyList())))
      """.evals("r" to true)
  }

  // ---- validation in constructors ----------------------------------------------------------

  @Test
  fun `lens set runs the validation in init blocks`() {
    """
      |$`package`
      |$imports
      |@optics data class Positive(val n: Int) {
      |  init { require(n > 0) { "not positive" } }
      |  companion object
      |}
      |val r = runCatching { Positive.n.set(Positive(1), -1) }.exceptionOrNull()?.message
      """.evals("r" to "not positive")
  }

  @Test
  fun `iso reverseGet runs the validation in init blocks`() {
    """
      |$`package`
      |$imports
      |@optics @JvmInline value class Positive(val n: Int) {
      |  init { require(n > 0) { "not positive" } }
      |  companion object
      |}
      |val r = runCatching { Positive.n.reverseGet(-1) }.exceptionOrNull()?.message
      """.evals("r" to "not positive")
  }

  @Test
  fun `iso over a value class with a private constructor is private`() {
    """
      |$`package`
      |$imports
      |@optics @JvmInline value class Id private constructor(val n: Int) {
      |  companion object { fun of(n: Int) = Id(n) }
      |}
      |val r = Id.n.reverseGet(1)
      """.failsWith { "private" in it }
  }

  @Test
  fun `iso over a value class with a private constructor is usable inside the class`() {
    """
      |$`package`
      |$imports
      |@optics @JvmInline value class Id private constructor(val n: Int) {
      |  fun next(): Id = Id.n.modify(this) { it + 1 }
      |  companion object { fun of(n: Int) = Id(n) }
      |}
      |val r = Id.of(1).next() == Id.of(2)
      """.evals("r" to true)
  }

  // ---- packages, names and targets ---------------------------------------------------------

  @Test
  fun `classes in the root package`() {
    """
      |$imports
      |@optics data class A(val b: B) { companion object }
      |@optics data class B(val n: Int) { companion object }
      |val r = A.b.n.get(A(B(3)))
      """.evals("r" to 3)
  }

  @Test
  fun `two classes in one file sharing a field name`() {
    """
      |$`package`
      |$imports
      |@optics data class A(val n: Int) { companion object }
      |@optics data class B(val n: String) { companion object }
      |@optics data class W(val a: A, val b: B) { companion object }
      |val w = W(A(1), B("x"))
      |val r = W.a.n.get(w).toString() + W.b.n.get(w)
      """.evals("r" to "1x")
  }

  @Test
  fun `user companion function with the JVM name of a lens getter`() {
    """
      |$`package`
      |$imports
      |@optics data class X(val name: String) { companion object { fun getName(): String = "user" } }
      |val r = X.getName() + X.name.get(X("x"))
      """.evals("r" to "userx")
  }

  @Test
  fun `explicitly empty targets generate everything`() {
    """
      |$`package`
      |$imports
      |@optics(targets = []) data class X(val a: Int) { companion object }
      |@optics data class Y(val x: X) { companion object }
      |val r = X.a.get(X(1)) + Y.x.a.get(Y(X(2)))
      """.evals("r" to 3)
  }

  @Test
  fun `explicit API mode`() {
    val source = SourceFile.kotlin(
      SOURCE_FILENAME,
      """
      package p
      import arrow.optics.*
      @optics public data class X(public val a: Int) { public companion object }
      @optics public sealed interface S { public data class A(val n: Int) : S; public companion object }
      @optics @JvmInline public value class V(public val n: Int) { public companion object }
      @optics public data class W(public val x: X, public val s: S, public val v: V) { public companion object }
      public val r: Int = W.x.a.get(W(X(1), S.A(1), V(1)))
      """.trimIndent(),
    )
    val compilation = buildCompilation(sources = arrayOf(source))
    compilation.kotlincArguments += "-Xexplicit-api=strict"
    val result = compilation.compile()
    result.exitCode.shouldBe(KotlinCompilation.ExitCode.OK, result.messages)
  }
}
