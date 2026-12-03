package arrow.core

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlin.test.Test
import kotlinx.coroutines.test.runTest

class UtilsTest {

  @Test fun stringEscapedHandlesControlAndQuoteCharacters() {
    "plain text 123".escaped() shouldBe "plain text 123"
    "a\nb\rc\td\be\"f'g".escaped() shouldBe """a\nb\rc\td\be\"f\'g"""
  }

  @Test fun constantAlwaysReturnsGivenValue() = runTest {
    checkAll(Arb.int(), Arb.string()) { value, ignored ->
      constant<String, Int>(value)(ignored) shouldBe value
    }
  }

  @Test fun predicateMapNullableReturnsFalseForNullAndDelegatesOtherwise() = runTest {
    val alwaysTrue: Predicate<Int> = { true }
    alwaysTrue.mapNullable()(null).shouldBeFalse()

    val isEven: Predicate<Int> = { it % 2 == 0 }
    val nullableIsEven = isEven.mapNullable()
    nullableIsEven(null).shouldBeFalse()
    nullableIsEven(2).shouldBeTrue()
    nullableIsEven(3).shouldBeFalse()
  }
}
