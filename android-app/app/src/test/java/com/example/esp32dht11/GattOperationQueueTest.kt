package com.example.esp32dht11

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GattOperationQueueTest {

  @Test
  fun dispatchesStrictlyOneOperationAtATimeInFifoOrder() {
    val dispatched = mutableListOf<String>()
    val queue = GattOperationQueue<String>(dispatch = { op ->
      dispatched.add(op)
      true
    })
    val gen = queue.currentGeneration()

    assertTrue(queue.enqueue("mtu"))
    assertTrue(queue.enqueue("cccd-temp"))
    assertTrue(queue.enqueue("read-temp"))

    assertEquals(listOf("mtu"), dispatched)
    assertTrue(queue.isBusy())
    assertEquals(2, queue.pendingCount())

    queue.onOperationCompleted(gen)
    assertEquals(listOf("mtu", "cccd-temp"), dispatched)
    assertEquals(1, queue.pendingCount())

    queue.onOperationCompleted(gen)
    assertEquals(listOf("mtu", "cccd-temp", "read-temp"), dispatched)
    assertEquals(0, queue.pendingCount())
    assertTrue(queue.isBusy())

    queue.onOperationCompleted(gen)
    assertFalse(queue.isBusy())
  }

  @Test
  fun autoAdvancesIterativelyWhenDispatchFailsOrThrows() {
    val attempted = mutableListOf<String>()
    val queue = GattOperationQueue<String>(dispatch = { op ->
      attempted.add(op)
      when (op) {
        "fail-false" -> false
        "fail-throw" -> throw SecurityException("Permission revoked")
        else -> true
      }
    })
    val gen = queue.currentGeneration()

    queue.enqueue("first")
    queue.enqueue("fail-false")
    queue.enqueue("fail-throw")
    queue.enqueue("last")

    assertEquals(listOf("first"), attempted)
    queue.onOperationCompleted(gen)
    assertEquals(listOf("first", "fail-false", "fail-throw", "last"), attempted)
    assertTrue(queue.isBusy())

    queue.onOperationCompleted(gen)
    assertFalse(queue.isBusy())
  }

  @Test
  fun clearAndInvalidateDropsPendingOpsAndIgnoresStaleCallbacks() {
    val dispatched = mutableListOf<String>()
    val queue = GattOperationQueue<String>(dispatch = { op ->
      dispatched.add(op)
      true
    })
    val oldGen = queue.currentGeneration()

    queue.enqueue("old-1")
    queue.enqueue("old-2")
    assertEquals(listOf("old-1"), dispatched)

    // Simulate disconnect
    val newGen = queue.clearAndInvalidate()
    assertTrue(newGen > oldGen)
    assertFalse(queue.isBusy())
    assertEquals(0, queue.pendingCount())

    // Start new session
    queue.enqueue("new-1")
    queue.enqueue("new-2")
    assertEquals(listOf("old-1", "new-1"), dispatched)

    // Late callback from old GATT session must NOT advance the new session
    queue.onOperationCompleted(oldGen)
    assertEquals(listOf("old-1", "new-1"), dispatched)
    assertEquals(1, queue.pendingCount())

    // Current session completion advances properly
    queue.onOperationCompleted(newGen)
    assertEquals(listOf("old-1", "new-1", "new-2"), dispatched)
  }

  @Test
  fun timeoutRecoversHungOperationWithoutAffectingNewerOps() {
    val dispatched = mutableListOf<String>()
    val startedPairs = mutableListOf<Pair<Long, Long>>()
    val queue = GattOperationQueue<String>(
        onOpStarted = { gen, opId -> startedPairs.add(gen to opId) },
        dispatch = { op ->
          dispatched.add(op)
          true
        }
    )

    queue.enqueue("hung-op")
    queue.enqueue("next-op")
    assertEquals(listOf("hung-op"), dispatched)
    val (gen1, opId1) = startedPairs.last()

    // Wrong opId must not time out active op
    assertFalse(queue.onOperationTimedOut(gen1, opId1 + 99))
    assertEquals(listOf("hung-op"), dispatched)

    // Exact (gen1, opId1) timeout advances to next-op
    assertTrue(queue.onOperationTimedOut(gen1, opId1))
    assertEquals(listOf("hung-op", "next-op"), dispatched)

    // Re-firing stale timeout after advancement is ignored
    assertFalse(queue.onOperationTimedOut(gen1, opId1))
  }

  @Test
  fun enforcesMaxQueueCapacity() {
    val queue = GattOperationQueue<Int>(maxQueueSize = 2, dispatch = { true })
    assertTrue(queue.enqueue(1)) // in-flight
    assertTrue(queue.enqueue(2)) // queued 1
    assertTrue(queue.enqueue(3)) // queued 2 (at maxQueueSize)
    assertFalse(queue.enqueue(4)) // rejected
  }

  @Test
  fun concurrentEnqueueAndCompleteNeverDropsOrDuplicatesOps() {
    val completed = CopyOnWriteArrayList<Int>()
    val active = AtomicInteger(0)
    val maxConcurrent = AtomicInteger(0)
    lateinit var queue: GattOperationQueue<Int>
    val executor = Executors.newFixedThreadPool(4)
    val totalOps = 40
    val latch = CountDownLatch(totalOps)

    queue = GattOperationQueue(maxQueueSize = 64, dispatch = { op ->
      val cur = active.incrementAndGet()
      maxConcurrent.updateAndGet { prev -> maxOf(prev, cur) }
      executor.submit {
        try {
          completed.add(op)
        } finally {
          active.decrementAndGet()
          latch.countDown()
          queue.onOperationCompleted(queue.currentGeneration())
        }
      }
      true
    })

    for (i in 1..totalOps) {
      assertTrue(queue.enqueue(i))
    }

    assertTrue(latch.await(5, TimeUnit.SECONDS))
    executor.shutdownNow()
    assertEquals(1, maxConcurrent.get())
    assertEquals((1..totalOps).toList(), completed)
  }
}
