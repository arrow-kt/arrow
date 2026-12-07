@file:OptIn(ExperimentalCompilerApi::class)

package arrow.optics.plugin

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import kotlin.test.Test

/** Every situation in which `@optics` cannot generate what was asked for is reported (review #2, 1.4, 2.3, 3.1). */
class DiagnosticsTests {
  private val ineligible = "Only data classes, value classes with a single field, and sealed classes and interfaces can be annotated with @optics"

  @Test
  fun `plain class is rejected`() {
    """
      |$`package`
      |$imports
      |@optics class Plain(val x: Int) { companion object }
      """.failsWith { ineligible in it }
  }

  @Test
  fun `non-sealed interface is rejected`() {
    """
      |$`package`
      |$imports
      |@optics interface I
      """.failsWith { ineligible in it }
  }

  @Test
  fun `enum class is rejected`() {
    """
      |$`package`
      |$imports
      |@optics enum class E { A, B }
      """.failsWith { ineligible in it }
  }

  @Test
  fun `object is rejected`() {
    """
      |$`package`
      |$imports
      |@optics object O
      """.failsWith { ineligible in it }
  }

  @Test
  fun `data object is rejected`() {
    """
      |$`package`
      |$imports
      |@optics data object D
      """.failsWith { ineligible in it }
  }

  @Test
  fun `aliased annotation is rejected`() {
    """
      |$`package`
      |import arrow.optics.optics as lenses
      |$imports
      |@lenses data class X(val a: Int) { companion object }
      """.failsWith { "import aliases and type aliases are not supported" in it }
  }

  @Test
  fun `aliased copy annotation is rejected`() {
    """
      |$`package`
      |import arrow.optics.optics.copy as builder
      |$imports
      |@optics @builder data class X(val a: Int) { companion object }
      """.failsWith { "import aliases and type aliases are not supported" in it }
  }

  @Test
  fun `fully qualified annotation is accepted`() {
    """
      |$`package`
      |$imports
      |@arrow.optics.optics data class X(val a: Int) { companion object }
      |
      |val r = X.a.get(X(1)) == 1
      """.evals("r" to true)
  }

  @Test
  fun `annotation named Serializable without a companion is reported`() {
    """
      |$`package`
      |$imports
      |annotation class Serializable
      |@Serializable @optics data class X(val a: Int)
      """.failsWith { "annotation named 'Serializable'" in it }
  }

  @Test
  fun `annotation named Serializable with a companion is fine`() {
    """
      |$`package`
      |$imports
      |annotation class Serializable
      |@Serializable @optics data class X(val a: Int) { companion object }
      |
      |val r = X.a.get(X(1)) == 1
      """.evals("r" to true)
  }

  @Test
  fun `DSL target alone generates nothing and warns`() {
    """
      |$`package`
      |$imports
      |@optics([OpticsTarget.DSL]) data class Foo(val x: Int) { companion object }
      """.warnsWith { "No optics will be generated for this class" in it }
  }

  @Test
  fun `PRISM target on a data class warns`() {
    """
      |$`package`
      |$imports
      |@optics([OpticsTarget.PRISM]) data class Foo(val x: Int) { companion object }
      """.warnsWith { "No optics will be generated for this class" in it }
  }

  @Test
  fun `missing arrow-optics runtime is reported`() {
    val compilation = buildCompilation(
      sources = arrayOf(
        SourceFile.kotlin(
          SOURCE_FILENAME,
          """
          package p
          import arrow.optics.optics
          @optics data class X(val a: Int) { companion object }
          """.trimIndent(),
        ),
      ),
    )
    // classpaths are arrow-annotations, arrow-core, arrow-optics, in this order
    compilation.classpaths = compilation.classpaths.dropLast(1)
    val result = compilation.compile()
    result.exitCode shouldBe KotlinCompilation.ExitCode.COMPILATION_ERROR
    result.messages shouldContain "@optics requires the arrow-optics library"
  }

  // ---- name clashes (review #2, 1.4) ---------------------------------------------------

  @Test
  fun `prism and shared-property lens with the same name are reported`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface E {
      |  val id: String
      |  data class Id(override val id: String) : E
      |  data class Other(override val id: String) : E
      |  companion object
      |}
      """.failsWith { "Several optics would be named 'id'; none of them is generated" in it }
  }

  @Test
  fun `subclasses with the same simple name are reported`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface S { companion object }
      |class A { data class Leaf(val v: Int) : S }
      |class B { data class Leaf(val v: Int) : S }
      """.failsWith { "Several optics would be named 'leaf'" in it }
  }

  @Test
  fun `user companion member with the same name wins, with a warning`() {
    """
      |$`package`
      |$imports
      |@optics data class U(val x: Int, val y: Int) { companion object { val x = 5 } }
      """.warnsWith { "The optic 'x' is not generated because the companion object already declares a member with that name" in it }
  }

  @Test
  fun `user companion member with the same name wins`() {
    """
      |$`package`
      |$imports
      |@optics data class U(val x: Int, val y: Int) { companion object { val x = 5 } }
      |
      |val r = U.x == 5 && U.y.get(U(1, 2)) == 2 && Lens.id<U>().y.get(U(1, 2)) == 2
      """.evals("r" to true)
  }

  @Test
  fun `local class is rejected`() {
    """
      |$`package`
      |$imports
      |fun f(): Int {
      |  @optics data class L(val a: Int)
      |  return L(1).a
      |}
      """.failsWith { "@optics cannot be used on local classes" in it && "DSL extensions" !in it }
  }

  @Test
  fun `copy annotation without optics warns`() {
    """
      |$`package`
      |$imports
      |@optics.copy data class C(val a: Int) { companion object }
      """.warnsWith { "@optics.copy has no effect without @optics" in it }
  }

  @Test
  fun `nested class named Companion is reported`() {
    """
      |$`package`
      |$imports
      |@optics data class X(val a: Int) { class Companion }
      """.failsWith { "a nested declaration is already called 'Companion'" in it && "Conflicting declarations" !in it }
  }

  @Test
  fun `nested class named Companion with an explicit named companion is fine`() {
    """
      |$`package`
      |$imports
      |@optics data class X(val a: Int) {
      |  class Companion
      |  companion object Optics
      |}
      |val r = X.a.get(X(1)) == 1
      """.evals("r" to true)
  }

  @Test
  fun `OPTIONAL target alone warns and generates everything`() {
    """
      |$`package`
      |$imports
      |@optics([OpticsTarget.OPTIONAL]) data class X(val a: Int?) { companion object }
      |@optics data class Y(val x: X) { companion object }
      |val l: Lens<Y, Int?> = Y.x.a
      """.warnsWith { "OpticsTarget.OPTIONAL generates nothing by itself" in it }
  }

  @Test
  fun `OPTIONAL target with others does not warn`() {
    """
      |$`package`
      |$imports
      |@optics([OpticsTarget.LENS, OpticsTarget.OPTIONAL]) data class X(val a: Int?) { companion object }
      |val l: Lens<X, Int?> = X.a
      """.warnsWith { "OpticsTarget.OPTIONAL" !in it }
  }

  @Test
  fun `sealed type without subclasses warns`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface Z { companion object }
      """.warnsWith { "This sealed type has no subclasses" in it }
  }

  @Test
  fun `explicit LENS target on a sealed type without shared properties warns`() {
    """
      |$`package`
      |$imports
      |@optics([OpticsTarget.LENS]) sealed interface S {
      |  val x: Int
      |  data class A(override val x: Int) : S
      |  data class B(val y: Int) : S { override val x: Int get() = y }
      |  companion object
      |}
      """.warnsWith { "No lens is generated for this sealed type" in it }
  }

  @Test
  fun `default targets on a sealed type without shared properties do not warn`() {
    """
      |$`package`
      |$imports
      |@optics sealed interface S {
      |  data class A(val x: Int) : S
      |  companion object
      |}
      """.warnsWith { "No lens is generated" !in it }
  }

  @Test
  fun `inherited abstract properties do not get a lens`() {
    """
      |$`package`
      |$imports
      |interface HasId { val id: String }
      |@optics sealed interface S : HasId {
      |  data class A(override val id: String) : S
      |  companion object
      |}
      |val l = S.id
      """.failsWith { "Unresolved reference 'id'" in it }
  }

  // ---- members inherited by the companion ----------------------------------------------

  @Test
  fun `companion inheriting an open member with the same name warns`() {
    """
      |$`package`
      |$imports
      |open class Base { open val name: String = "base" }
      |@optics data class X(val name: String, val n: Int) { companion object : Base() }
      """.warnsWith { "The optic 'name' is not generated because the companion object already declares a member with that name" in it }
  }

  @Test
  fun `companion inheriting an open member keeps it`() {
    """
      |$`package`
      |$imports
      |open class Base { open val name: String = "base" }
      |@optics data class X(val name: String, val n: Int) { companion object : Base() }
      |val r = (X as Base).name == "base" && X.n.get(X("x", 1)) == 1
      """.evals("r" to true)
  }

  @Test
  fun `companion inheriting a final member keeps it`() {
    """
      |$`package`
      |$imports
      |open class Base { val name: String = "base" }
      |@optics data class X(val name: String) { companion object : Base() }
      |@optics data class Y(val x: X) { companion object }
      |val r = X.name == "base"
      """.evals("r" to true)
  }

  @Test
  fun `companion inheriting an interface member keeps it`() {
    """
      |$`package`
      |$imports
      |interface Named { val name: String get() = "iface" }
      |@optics data class X(val name: String) { companion object : Named }
      |val r = (X as Named).name == "iface"
      """.evals("r" to true)
  }

  @Test
  fun `companion inheriting a member with the name of a prism keeps it`() {
    """
      |$`package`
      |$imports
      |interface Named { fun circle(): String = "iface" }
      |@optics sealed interface Shape<out A> {
      |  data class Circle<out A>(val r: A) : Shape<A>
      |  data class Square<out A>(val side: A) : Shape<A>
      |  companion object : Named
      |}
      |val r = Shape.circle() == "iface" && Shape.square<Int>().getOrNull(Shape.Square(1)) == Shape.Square(1)
      """.evals("r" to true)
  }

  @Test
  fun `companion inheriting from Any only keeps every optic`() {
    """
      |$`package`
      |$imports
      |@optics data class X(val toString: String) { companion object }
      |val r = X.toString.get(X("a")) == "a"
      """.evals("r" to true)
  }
}
