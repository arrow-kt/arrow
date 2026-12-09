package arrow.core

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.util.SortedMap
import java.util.TreeMap
import kotlin.test.Test

class JvmCoreUtilsTest {

  @Test fun concurrentMapMemoizationCacheRetainsFirstValue() {
    val cache = ConcurrentMapMemoizationCache<String, Int>()
    cache.get("k").shouldBeNull()
    cache.set("k", 10) shouldBe 10
    cache.get("k") shouldBe 10
    cache.set("k", 20) shouldBe 10
    cache.get("k") shouldBe 10
  }

  @Test fun concurrentMapMemoizationCacheWithMemoizedDeepRecursiveFunction() {
    var computations = 0
    val cache = ConcurrentMapMemoizationCache<Int, Int>()
    val doubled =
      MemoizedDeepRecursiveFunction(cache) { n: Int ->
        computations++
        n * 2
      }

    doubled(7) shouldBe 14
    doubled(7) shouldBe 14
    computations shouldBe 1
  }

  @Test fun sortedMapFoldLeftAccumulatesEntriesInOrder() {
    val empty: SortedMap<Int, String> = TreeMap()
    empty.foldLeft(TreeMap<Int, Int>()) { acc, [k, v] ->
      acc.apply { put(k, v.length) }
    } shouldBe emptyMap()

    val source: SortedMap<Int, String> = TreeMap(mapOf(3 to "ccc", 1 to "a", 2 to "bb"))
    val visitedKeys = mutableListOf<Int>()
    val folded =
      source.foldLeft(TreeMap<Int, Int>()) { acc, [k, v] ->
        visitedKeys.add(k)
        acc.apply { put(k, v.length) }
      }

    visitedKeys shouldBe listOf(1, 2, 3)
    folded shouldBe mapOf(1 to 1, 2 to 2, 3 to 3)
  }
}
