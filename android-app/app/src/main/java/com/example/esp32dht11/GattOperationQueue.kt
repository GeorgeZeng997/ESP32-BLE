package com.example.esp32dht11

import java.util.ArrayDeque

/**
 * Thread-safe FIFO operation queue for Android BluetoothGatt calls.
 *
 * Guarantees:
 * - Strictly one in-flight operation at a time.
 * - Never invokes [dispatch] while holding the internal lock (prevents Binder IPC deadlocks).
 * - Uses iterative draining on dispatch failure/exception (prevents recursion/stack overflow).
 * - Tracks monotonically increasing [generation] IDs so stale callbacks or timeouts from a
 *   closed/replaced GATT connection are ignored.
 */
class GattOperationQueue<T>(
    private val maxQueueSize: Int = 64,
    private val onOpStarted: (generation: Long, opId: Long) -> Unit = { _, _ -> },
    private val onOpCleared: () -> Unit = {},
    private val dispatch: (T) -> Boolean
) {
  init {
    require(maxQueueSize >= 1) { "maxQueueSize must be >= 1" }
  }

  private data class PendingOp<T>(val id: Long, val payload: T)

  private val lock = Any()
  private val queue = ArrayDeque<PendingOp<T>>()
  private var busy = false
  private var activeGeneration = 0L
  private var activeOpId = 0L
  private var nextOpId = 0L

  fun currentGeneration(): Long = synchronized(lock) { activeGeneration }

  fun pendingCount(): Int = synchronized(lock) { queue.size }

  fun isBusy(): Boolean = synchronized(lock) { busy }

  /**
   * Enqueues [op] under the current connection generation.
   * Returns false if the queue is at capacity.
   */
  fun enqueue(op: T): Boolean {
    val toDispatch: Pair<Long, PendingOp<T>>?
    synchronized(lock) {
      if (queue.size >= maxQueueSize) {
        return false
      }
      val wrapped = PendingOp(++nextOpId, op)
      if (!busy) {
        busy = true
        activeOpId = wrapped.id
        toDispatch = activeGeneration to wrapped
      } else {
        queue.addLast(wrapped)
        toDispatch = null
      }
    }
    if (toDispatch != null) {
      drainFrom(toDispatch.first, toDispatch.second)
    }
    return true
  }

  /**
   * Marks the current in-flight operation complete if [generation] matches the active session,
   * then dispatches the next queued operation if any.
   */
  fun onOperationCompleted(generation: Long) {
    val next: Pair<Long, PendingOp<T>>?
    synchronized(lock) {
      if (generation != activeGeneration || !busy) {
        return
      }
      val polled = queue.pollFirst()
      if (polled != null) {
        activeOpId = polled.id
        next = activeGeneration to polled
      } else {
        busy = false
        activeOpId = 0L
        next = null
      }
    }
    onOpCleared()
    if (next != null) {
      drainFrom(next.first, next.second)
    }
  }

  /**
   * Recovers from a missing BluetoothGatt callback if and only if the exact
   * ([generation], [opId]) pair is still in-flight.
   */
  fun onOperationTimedOut(generation: Long, opId: Long): Boolean {
    val next: Pair<Long, PendingOp<T>>?
    synchronized(lock) {
      if (generation != activeGeneration || !busy || activeOpId != opId) {
        return false
      }
      val polled = queue.pollFirst()
      if (polled != null) {
        activeOpId = polled.id
        next = activeGeneration to polled
      } else {
        busy = false
        activeOpId = 0L
        next = null
      }
    }
    onOpCleared()
    if (next != null) {
      drainFrom(next.first, next.second)
    }
    return true
  }

  /**
   * Clears all pending operations and invalidates the current generation so late callbacks
   * from a disconnected GATT session cannot corrupt a new session.
   */
  fun clearAndInvalidate(): Long {
    val newGen: Long
    synchronized(lock) {
      queue.clear()
      busy = false
      activeOpId = 0L
      activeGeneration++
      newGen = activeGeneration
    }
    onOpCleared()
    return newGen
  }

  private fun drainFrom(initialGeneration: Long, firstOp: PendingOp<T>) {
    var currentGen = initialGeneration
    var currentOp: PendingOp<T>? = firstOp

    while (true) {
      val op = currentOp ?: return
      onOpStarted(currentGen, op.id)
      val started = runCatching { dispatch(op.payload) }.getOrDefault(false)
      if (started) {
        return
      }

      // Dispatch failed synchronously: advance iteratively without recursion.
      val nextPair: Pair<Long, PendingOp<T>>?
      synchronized(lock) {
        if (currentGen != activeGeneration || !busy || activeOpId != op.id) {
          nextPair = null
        } else {
          val polled = queue.pollFirst()
          if (polled != null) {
            activeOpId = polled.id
            nextPair = activeGeneration to polled
          } else {
            busy = false
            activeOpId = 0L
            nextPair = null
          }
        }
      }
      onOpCleared()
      if (nextPair == null) {
        return
      }
      currentGen = nextPair.first
      currentOp = nextPair.second
    }
  }
}
