package arrow.core

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlin.test.Test
import kotlinx.coroutines.test.runTest

class NonEmptyCollectionTest {

  private class SimpleNonEmptyCollection<out E>(
    private val backing: List<E>,
  ) : NonEmptyCollection<E> {
    init {
      require(backing.isNotEmpty())
    }

    override val size: Int
      get() = backing.size

    override fun contains(element: @UnsafeVariance E): Boolean = backing.contains(element)

    override fun containsAll(elements: Collection<@UnsafeVariance E>): Boolean =
      backing.containsAll(elements)

    override fun iterator(): Iterator<E> = backing.iterator()

    override val head: E
      get() = backing.first()

    override fun plus(element: @UnsafeVariance E): NonEmptyCollection<E> =
      SimpleNonEmptyCollection(backing + element)

    override fun plus(elements: Iterable<@UnsafeVariance E>): NonEmptyCollection<E> =
      SimpleNonEmptyCollection(backing + elements)

    override fun lastOrNull(): E = backing.last()
  }

  @Test fun defaultOperationsMatchCollectionSemantics() = runTest {
    checkAll(Arb.list(Arb.int(-10..10), 1..20)) { items ->
      val nec: NonEmptyCollection<Int> = SimpleNonEmptyCollection(items)
      nec.isEmpty().shouldBeFalse()
      nec.firstOrNull() shouldBe items.first()
      nec.toNonEmptyList() shouldBe items.toNonEmptyListOrThrow()
      nec.toNonEmptySet() shouldBe items.toNonEmptySetOrThrow()
      nec.distinct() shouldBe items.distinct().toNonEmptyListOrThrow()
      nec.distinctBy { it % 3 } shouldBe items.distinctBy { it % 3 }.toNonEmptyListOrThrow()
      nec.map { it * 2 } shouldBe items.map { it * 2 }.toNonEmptyListOrThrow()
      nec.mapIndexed { index, value -> index to value } shouldBe
        items.mapIndexed { index, value -> index to value }.toNonEmptyListOrThrow()
      nec.flatMap { SimpleNonEmptyCollection(listOf(it, it + 1)) } shouldBe
        items.flatMap { listOf(it, it + 1) }.toNonEmptyListOrThrow()
    }
  }

  @Test fun defaultZipMatchesCollectionZip() = runTest {
    checkAll(Arb.list(Arb.int(), 1..15), Arb.list(Arb.int(), 1..15)) { left, right ->
      val leftNec: NonEmptyCollection<Int> = SimpleNonEmptyCollection(left)
      val rightNec: NonEmptyCollection<Int> = SimpleNonEmptyCollection(right)
      leftNec.zip(rightNec) shouldBe left.zip(right).toNonEmptyListOrThrow()
    }
  }
}
