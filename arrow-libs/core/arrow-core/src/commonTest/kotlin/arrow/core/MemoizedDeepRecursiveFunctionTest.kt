package arrow.core

import arrow.platform.stackSafeIteration
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlin.test.Test

class MemoizedDeepRecursiveFunctionTest {

  @Test fun memoizesRecursiveComputationsOncePerKey() {
    val calls = mutableMapOf<Int, Int>()
    val fibonacci = MemoizedDeepRecursiveFunction<Int, Long> { n ->
      calls[n] = (calls[n] ?: 0) + 1
      when (n) {
        0 -> 0L
        1 -> 1L
        else -> callRecursive(n - 1) + callRecursive(n - 2)
      }
    }

    fibonacci(40) shouldBe 102_334_155L
    fibonacci(40) shouldBe 102_334_155L
    (0..40).forEach { n -> calls[n] shouldBe 1 }
  }

  @Test fun atomicMemoizationCacheRetainsFirstValue() {
    val cache = AtomicMemoizationCache<String, Int>()
    cache.get("a").shouldBeNull()
    cache.set("a", 1) shouldBe 1
    cache.get("a") shouldBe 1
    cache.set("a", 2) shouldBe 1
    cache.get("a") shouldBe 1
  }

  @Test fun stackSafeWithCustomMemoizationCache() {
    val backing = mutableMapOf<Int, Int>()
    val customCache =
      object : MemoizationCache<Int, Int> {
        override fun get(key: Int): Int? = backing[key]

        override fun set(key: Int, value: Int): Int = backing.getOrPut(key) { value }
      }
    val depth = stackSafeIteration()
    val countDown =
      MemoizedDeepRecursiveFunction(customCache) { n: Int ->
        if (n <= 0) 0 else 1 + callRecursive(n - 1)
      }

    countDown(depth) shouldBe depth
    backing.size shouldBe depth + 1
  }
}
